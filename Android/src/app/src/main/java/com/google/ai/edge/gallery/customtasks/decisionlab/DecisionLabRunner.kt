/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.ai.edge.gallery.customtasks.decisionlab

import android.content.Context
import android.util.Log
import com.google.ai.edge.gallery.common.HardwareUtils
import com.google.ai.edge.gallery.customtasks.photocheck.MediaPipePhotoCheckRunner
import com.google.ai.edge.gallery.customtasks.photocheck.PhotoCheckRunner
import com.google.ai.edge.gallery.data.Accelerator
import com.google.mediapipe.tasks.decision.DecisionContext
import com.google.mediapipe.tasks.decision.DecisionMaker
import com.google.mediapipe.tasks.decision.DecisionMakerDelegate
import com.google.mediapipe.tasks.decision.DecisionMakerOptions
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Abstraction over MediaPipe's [DecisionMaker] so [DecisionLabViewModel] stays free of Android
 * [Context] and native JNI handles in unit and screenshot tests.
 */
interface DecisionLabRunner : AutoCloseable {
  /** Human-readable hardware delegate label (`"GPU"` or `"CPU"`). */
  val activeDelegateLabel: String

  /** Whether this runner has been closed and can no longer execute evaluations. */
  val isClosed: Boolean
    get() = false

  /** Compiles and caches option/rubric embeddings for [schemaJson]. */
  suspend fun prewarm(schemaJson: String)

  /** Evaluates [inputText] against [schemaJson] and returns the raw calibrated JSON payload. */
  suspend fun evaluate(inputText: String, schemaJson: String): String
}

/**
 * Implemented by a runner whose engine does not send the schema JSON to its model as it is.
 *
 * MediaPipe's [DecisionMaker] takes the schema JSON itself, so the screens can show that schema as
 * the request. An engine that rewords the schema or leaves parts of it out implements this
 * interface, so that the screens show the request that its model really gets.
 */
interface DecisionRequestRewriter {
  /**
   * Returns the request that is sent to the model when [schemaJson] is evaluated, in the JSON
   * format of the schema.
   */
  fun requestJsonFor(schemaJson: String): String

  companion object {
    /**
     * Returns the request that [runner] sends for [schemaJson]: the rewritten request if [runner]
     * is a [DecisionRequestRewriter], and [schemaJson] itself for every other runner.
     */
    fun requestJsonAsSent(runner: Any?, schemaJson: String): String =
      (runner as? DecisionRequestRewriter)?.requestJsonFor(schemaJson) ?: schemaJson
  }
}

/**
 * Thread-safe MediaPipe [DecisionMaker] wrapper guarded by a coroutine [Mutex] so native JNI
 * prewarm, evaluation, and teardown never race.
 *
 * The same [DecisionMaker] serves both text ([DecisionLabRunner]) and photo ([PhotoCheckRunner])
 * evaluation, so the combined Decision Lab loads EmbeddingGemma-2 only once.
 */
class MediaPipeDecisionLabRunner
private constructor(
  private val decisionMaker: DecisionMaker,
  override val activeDelegateLabel: String,
) : DecisionLabRunner, PhotoCheckRunner {

  private val mutex = Mutex()
  private val state = AtomicInteger(STATE_IDLE)

  override val isClosed: Boolean
    get() = state.get() >= STATE_CLOSE_PENDING

  private inline fun <T> withActiveEngine(block: () -> T): T {
    while (true) {
      val cur = state.get()
      check(cur < STATE_CLOSE_PENDING) { "Decision engine has already been closed." }
      if (state.compareAndSet(cur, STATE_ACTIVE)) break
    }
    try {
      return block()
    } finally {
      if (!state.compareAndSet(STATE_ACTIVE, STATE_IDLE)) {
        if (state.compareAndSet(STATE_CLOSE_PENDING, STATE_CLOSED)) {
          closeEngineNow()
        }
      }
    }
  }

  private fun closeEngineNow() {
    try {
      synchronized(MediaPipePhotoCheckRunner.nativeEngineLock) { decisionMaker.close() }
    } catch (e: Exception) {
      Log.w(TAG, "Error closing DecisionMaker: ${e.message}")
    }
  }

  override suspend fun prewarm(schemaJson: String) {
    mutex.withLock { withActiveEngine { decisionMaker.prewarmJson(schemaJson) } }
  }

  override suspend fun evaluate(inputText: String, schemaJson: String): String {
    return mutex.withLock {
      val boundedText = inputText.take(DecisionLabSchemaCodec.MAX_INPUT_TEXT_CHARS)
      withActiveEngine {
        decisionMaker.evaluateJson(DecisionContext(text = boundedText), schemaJson)
      }
    }
  }

  override suspend fun evaluateImage(jpegBytes: ByteArray, schemaJson: String): String {
    require(
      jpegBytes.isNotEmpty() && jpegBytes.size <= MediaPipePhotoCheckRunner.MAX_EVAL_IMAGE_BYTES
    ) {
      "Compressed photo payload must be non-empty and within 4 MB."
    }
    return mutex.withLock {
      withActiveEngine {
        decisionMaker.evaluateJson(DecisionContext(text = "", imageBytes = jpegBytes), schemaJson)
      }
    }
  }

  override fun close() {
    while (true) {
      when (state.get()) {
        STATE_CLOSE_PENDING,
        STATE_CLOSED -> return
        STATE_IDLE -> {
          if (state.compareAndSet(STATE_IDLE, STATE_CLOSED)) {
            closeEngineNow()
            return
          }
        }
        STATE_ACTIVE -> {
          if (state.compareAndSet(STATE_ACTIVE, STATE_CLOSE_PENDING)) {
            return
          }
        }
      }
    }
  }

  companion object {
    private const val TAG = "AGDecisionLabRunner"
    private const val DEFAULT_MAX_NUM_TOKENS = 256
    private const val STATE_IDLE = 0
    private const val STATE_ACTIVE = 1
    private const val STATE_CLOSE_PENDING = 2
    private const val STATE_CLOSED = 3

    fun create(
      context: Context,
      modelPath: String,
      preferredAccelerator: Accelerator?,
    ): MediaPipeDecisionLabRunner {
      val appContext = context.applicationContext
      val requestedDelegate =
        when (preferredAccelerator) {
          Accelerator.TPU,
          Accelerator.NPU -> DecisionMakerDelegate.NPU
          Accelerator.CPU -> DecisionMakerDelegate.CPU
          Accelerator.GPU -> DecisionMakerDelegate.GPU
          else ->
            if (HardwareUtils.isOldMaliGpu()) {
              DecisionMakerDelegate.CPU
            } else {
              DecisionMakerDelegate.GPU
            }
        }

      synchronized(MediaPipePhotoCheckRunner.nativeEngineLock) {
        if (requestedDelegate == DecisionMakerDelegate.NPU) {
          try {
            val npuOptions =
              DecisionMakerOptions.builder()
                .setModelPath(modelPath)
                .setMaxNumTokens(DEFAULT_MAX_NUM_TOKENS)
                .setDelegate(DecisionMakerDelegate.NPU)
                .build()
            val npuMaker = DecisionMaker.createFromOptions(appContext, npuOptions)
            val label =
              if (preferredAccelerator == Accelerator.TPU) {
                Accelerator.TPU.label
              } else {
                Accelerator.NPU.label
              }
            return MediaPipeDecisionLabRunner(npuMaker, activeDelegateLabel = label)
          } catch (npuError: Throwable) {
            Log.w(TAG, "NPU DecisionMaker init failed, retrying on GPU/CPU: ${npuError.message}")
          }
        }

        if (
          requestedDelegate == DecisionMakerDelegate.GPU ||
            requestedDelegate == DecisionMakerDelegate.NPU
        ) {
          try {
            val gpuOptions =
              DecisionMakerOptions.builder()
                .setModelPath(modelPath)
                .setMaxNumTokens(DEFAULT_MAX_NUM_TOKENS)
                .setDelegate(DecisionMakerDelegate.GPU)
                .build()
            val gpuMaker = DecisionMaker.createFromOptions(appContext, gpuOptions)
            return MediaPipeDecisionLabRunner(gpuMaker, activeDelegateLabel = Accelerator.GPU.label)
          } catch (gpuError: Throwable) {
            Log.w(TAG, "GPU DecisionMaker init failed, retrying on CPU: ${gpuError.message}")
          }
        }

        val cpuOptions =
          DecisionMakerOptions.builder()
            .setModelPath(modelPath)
            .setMaxNumTokens(DEFAULT_MAX_NUM_TOKENS)
            .setDelegate(DecisionMakerDelegate.CPU)
            .build()
        val cpuMaker = DecisionMaker.createFromOptions(appContext, cpuOptions)
        return MediaPipeDecisionLabRunner(cpuMaker, activeDelegateLabel = Accelerator.CPU.label)
      }
    }
  }
}
