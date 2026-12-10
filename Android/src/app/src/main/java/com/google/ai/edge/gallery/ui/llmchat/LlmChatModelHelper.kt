/*
 * Copyright 2025 Google LLC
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

package com.google.ai.edge.gallery.ui.llmchat

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.ai.edge.gallery.common.ImageUtils
import com.google.ai.edge.gallery.common.cleanUpMediapipeTaskErrorMessage
import com.google.ai.edge.gallery.common.metrics.InferenceStatus
import com.google.ai.edge.gallery.common.metrics.MetricsTracker
import com.google.ai.edge.gallery.common.metrics.asSession
import com.google.ai.edge.gallery.data.Accelerator
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.DEFAULT_MAX_TOKEN
import com.google.ai.edge.gallery.data.DEFAULT_TEMPERATURE
import com.google.ai.edge.gallery.data.DEFAULT_TOPK
import com.google.ai.edge.gallery.data.DEFAULT_TOPP
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelCapability
import com.google.ai.edge.gallery.data.THOUGHT_CHANNEL
import com.google.ai.edge.gallery.data.markInitializationFailed
import com.google.ai.edge.gallery.data.markInitializationStarted
import com.google.ai.edge.gallery.data.markInitialized
import com.google.ai.edge.gallery.data.resetInitialization
import com.google.ai.edge.gallery.data.supportModelBenchmark
import com.google.ai.edge.gallery.runtime.CleanUpListener
import com.google.ai.edge.gallery.runtime.EXTRA_CONTEXT_MAX_OUTPUT_TOKENS
import com.google.ai.edge.gallery.runtime.LlmConversationInstance
import com.google.ai.edge.gallery.runtime.LlmModelHelper
import com.google.ai.edge.gallery.runtime.ResultListener
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ToolProvider
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "AGLlmChatModelHelper"
private const val EXTRA_CONTEXT_EPHEMERAL_INFERENCE = "aicore_ephemeral_inference"

/**
 * Holds the runtime state for an initialized LiteRT-LM model.
 *
 * @param engine The underlying LiteRT-LM [Engine] managing model weights and hardware acceleration.
 * @param conversation The active [Conversation] session handling prompt history and token
 *   generation, or null after a failed [LlmChatModelHelper.resetConversation].
 * @param metricsTracker Optional [MetricsTracker] collecting per-turn latency, throughput, memory,
 *   and battery telemetry. Null when the instance is handed in from an external cache (e.g. a
 *   shared agent conversation manager), because the engine initialization for that path runs
 *   outside [LlmChatModelHelper.initialize] and so is not measured. Tracks nothing when the model
 *   does not support benchmark telemetry.
 */
data class LlmModelInstance(
  val engine: Engine,
  @Volatile var conversation: Conversation?,
  val metricsTracker: MetricsTracker? = null,
) : LlmConversationInstance {
  val activeEphemeralConversations: MutableSet<Conversation> =
    Collections.synchronizedSet(mutableSetOf())
  internal val pendingEphemeralCloses: MutableSet<CountDownLatch> = ConcurrentHashMap.newKeySet()

  /**
   * Returns the active [conversation].
   *
   * @throws IllegalStateException if no conversation has been created yet.
   */
  fun requireConversation(): Conversation =
    checkNotNull(conversation) { "No active conversation. Call resetConversation() first." }

  override fun getTokenCount(): Int = conversation?.getTokenCount() ?: 0

  override fun sendMessage(prompt: String, maxOutputTokens: Int?): Message =
    requireConversation().sendMessage(prompt, maxOutputToken = maxOutputTokens)
}

object LlmChatModelHelper : LlmModelHelper {
  // Indexed by model name.
  private val cleanUpListeners = ConcurrentHashMap<String, CleanUpListener>()

  @Suppress("GlobalCoroutineDispatchers", "AndroidLintDispatcherUsage")
  internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO
  internal var metricsTrackerFactory:
    (
      context: Context, model: Model, taskId: String, dispatcher: CoroutineDispatcher,
    ) -> MetricsTracker =
    { context, model, taskId, dispatcher ->
      MetricsTracker.create(
        context = context,
        model = model,
        taskId = taskId,
        ioDispatcher = dispatcher,
      )
    }

  override fun initialize(
    context: Context,
    model: Model,
    taskId: String,
    supportImage: Boolean,
    supportAudio: Boolean,
    onDone: (String) -> Unit,
    systemInstruction: Contents?,
    tools: List<ToolProvider>,
    enableConversationConstrainedDecoding: Boolean,
    initialMessages: List<Message>,
    coroutineScope: CoroutineScope?,
    enableResponseFormat: Boolean,
  ) {
    if (model.instance != null) {
      Log.d(TAG, "Model '${model.name}' already initialized in LlmChatModelHelper. Skipping.")
      model.markInitialized()
      onDone("")
      return
    }
    val error =
      loadEngine(
        context = context,
        model = model,
        taskId = taskId,
        supportImage = supportImage,
        supportAudio = supportAudio,
      ) { engine ->
        createConversation(
          engine = engine,
          model = model,
          systemInstruction = systemInstruction,
          tools = tools,
          enableConversationConstrainedDecoding = enableConversationConstrainedDecoding,
          initialMessages = initialMessages,
          enableResponseFormat = enableResponseFormat,
        )
      }
    onDone(error ?: "")
  }

  override suspend fun prepareConversation(
    context: Context,
    model: Model,
    taskId: String,
    supportImage: Boolean,
    supportAudio: Boolean,
    systemInstruction: Contents?,
    tools: List<ToolProvider>,
    enableConversationConstrainedDecoding: Boolean,
    initialMessages: List<Message>,
    enableResponseFormat: Boolean,
    onProgress: (String) -> Unit,
  ): String? {
    val committedInstanceRef = AtomicReference<LlmModelInstance?>(null)
    return try {
      withContext(ioDispatcher) {
        val existingInstance = model.instance as? LlmModelInstance
        if (existingInstance != null) {
          Log.d(
            TAG,
            "Model '${model.name}' already loaded in LlmChatModelHelper; resetting conversation.",
          )
          return@withContext try {
            resetConversationOrThrow(
              model = model,
              supportImage = supportImage,
              supportAudio = supportAudio,
              systemInstruction = systemInstruction,
              tools = tools,
              enableConversationConstrainedDecoding = enableConversationConstrainedDecoding,
              initialMessages = initialMessages,
              enableResponseFormat = enableResponseFormat,
            )
            model.markInitialized()
            null
          } catch (e: CancellationException) {
            if (existingInstance.conversation == null) {
              try {
                tearDownInstance(existingInstance)
              } finally {
                model.resetInitialization()
              }
            }
            throw e
          } catch (e: Exception) {
            Log.e(TAG, "Failed to reset conversation for model '${model.name}'", e)
            // Warm-start reset closed the previous conversation and failed to create a new one,
            // leaving the engine without a conversation. Tear it down and mark initialization
            // failed so `Initialized => conversation != null` holds on both cold and warm paths.
            val errorMsg =
              cleanUpMediapipeTaskErrorMessage(e.message ?: "Failed to reset conversation.")
            try {
              tearDownInstance(existingInstance)
            } finally {
              model.markInitializationFailed(errorMsg)
            }
            errorMsg
          } catch (t: Throwable) {
            Log.e(TAG, "Failed to reset conversation for model '${model.name}'", t)
            try {
              tearDownInstance(existingInstance)
            } finally {
              model.markInitializationFailed(t)
            }
            throw t
          }
        }
        val callerContext = currentCoroutineContext()
        loadEngine(
          context = context,
          model = model,
          taskId = taskId,
          supportImage = supportImage,
          supportAudio = supportAudio,
          isActive = { callerContext.isActive },
          onInstanceCommitted = { committedInstanceRef.set(it) },
        ) { engine ->
          createConversation(
            engine = engine,
            model = model,
            systemInstruction = systemInstruction,
            tools = tools,
            enableConversationConstrainedDecoding = enableConversationConstrainedDecoding,
            initialMessages = initialMessages,
            enableResponseFormat = enableResponseFormat,
          )
        }
      }
    } catch (e: CancellationException) {
      // Cancellation can arrive between `model.markInitialized(instance)` and `withContext`
      // returning to the caller. If this call committed the active instance, tear it down cleanly.
      val committedInstance = committedInstanceRef.get()
      if (committedInstance != null && model.instance === committedInstance) {
        withContext(NonCancellable + ioDispatcher) {
          if (model.instance === committedInstance) {
            tearDownInstance(committedInstance)
            model.resetInitialization()
          }
        }
      }
      throw e
    }
  }

  private sealed interface LoadState {
    /** Engine/conversation creation is in flight and no terminal status has been published. */
    data object InProgress : LoadState

    /** [Model.markInitialized] succeeded and ownership transferred to [Model.instance]. */
    data object Committed : LoadState

    /** Uncommitted load exited via cancellation or handled exception; status already published. */
    data object TerminalUncommitted : LoadState

    /** Uncommitted load aborted via a non-Exception [Throwable]; resources must close first. */
    data class FatalFailure(val error: Throwable) : LoadState
  }

  /**
   * Creates and initializes the LiteRT-LM engine and its initial conversation for [model], then
   * atomically marks [model] initialized with the new [LlmModelInstance].
   *
   * If [isActive] becomes false before [model] is marked initialized, closes any created native
   * resources, resets initialization state, and throws [CancellationException].
   *
   * @return null if the engine and conversation loaded successfully, or an error message otherwise.
   */
  @OptIn(ExperimentalApi::class) // opt-in experimental flags
  private fun loadEngine(
    context: Context,
    model: Model,
    taskId: String,
    supportImage: Boolean,
    supportAudio: Boolean,
    isActive: () -> Boolean = { true },
    onInstanceCommitted: (LlmModelInstance) -> Unit = {},
    createInitialConversation: (Engine) -> Conversation,
  ): String? {
    fun throwIfCancelled() {
      if (!isActive()) {
        throw CancellationException("Model preparation cancelled for '${model.name}'.")
      }
    }

    throwIfCancelled()
    model.markInitializationStarted()
    var metricsTracker: MetricsTracker? = null
    var initializedEngine: Engine? = null
    var createdConversation: Conversation? = null
    var loadState: LoadState = LoadState.InProgress
    try {
      // Prepare options.
      val maxTokens =
        model.getIntConfigValue(key = ConfigKeys.MAX_TOKENS, defaultValue = DEFAULT_MAX_TOKEN)
      val visionBackend =
        when (model.currentVisionAccelerator) {
          Accelerator.CPU -> Backend.CPU()
          Accelerator.GPU -> Backend.GPU()
          Accelerator.NPU ->
            Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
          Accelerator.TPU ->
            Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
          else -> Backend.GPU()
        }
      val shouldEnableImage = supportImage
      val shouldEnableAudio = supportAudio
      val preferredBackend =
        when (model.currentAccelerator ?: Accelerator.GPU) {
          Accelerator.CPU -> Backend.CPU()
          Accelerator.GPU -> Backend.GPU()
          Accelerator.NPU ->
            Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
          Accelerator.TPU ->
            Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
        }
      Log.d(TAG, "Preferred backend: $preferredBackend")

      val modelPath = model.getPath(context = context)
      val engineConfig =
        EngineConfig(
          modelPath = modelPath,
          backend = preferredBackend,
          visionBackend =
            if (shouldEnableImage) visionBackend else null, // must be GPU for Gemma 3n
          audioBackend = if (shouldEnableAudio) Backend.CPU() else null, // must be CPU for Gemma 3n
          maxNumTokens = maxTokens,
          cacheDir =
            if (modelPath.startsWith("/data/local/tmp"))
              context.getExternalFilesDir(null)?.absolutePath
            else null,
        )

      throwIfCancelled()

      var supportsSpeculativeDecoding = false
      // Check if the model file supports speculative decoding and visual token budget selection.
      try {
        ModelInfo.from(model.getPath(context)).use { modelInfo ->
          if (modelInfo is ModelInfo.Llm) {
            supportsSpeculativeDecoding = modelInfo.hasSpeculativeDecodingSupport()
          }
        }
      } catch (e: Exception) {
        // Ignore exceptions and assume not supported.
      }
      var speculativeDecoding = false
      // Check if the model supports speculative decoding for the given task type and if the
      // speculative decoding is enabled in the settings.
      if (
        supportsSpeculativeDecoding &&
          model.allowCapability(capability = ModelCapability.SPECULATIVE_DECODING, taskId = taskId)
      ) {
        speculativeDecoding =
          model.getBooleanConfigValue(
            key = ConfigKeys.ENABLE_SPECULATIVE_DECODING,
            defaultValue = false,
          )
      }

      throwIfCancelled()

      val tracker = metricsTrackerFactory(context, model, taskId, ioDispatcher)
      metricsTracker = tracker

      // Create an instance of LiteRT LM engine and conversation.
      val enableBenchmark = false
      ExperimentalFlags.enableBenchmark = enableBenchmark
      ExperimentalFlags.enableSpeculativeDecoding = speculativeDecoding
      Log.d(TAG, "Speculative decoding enabled: $speculativeDecoding")
      val engine = Engine(engineConfig)
      try {
        engine.initialize()
      } finally {
        ExperimentalFlags.enableSpeculativeDecoding = false
        ExperimentalFlags.enableBenchmark = false
      }
      initializedEngine = engine

      throwIfCancelled()

      val conversation = createInitialConversation(engine)
      createdConversation = conversation

      throwIfCancelled()

      val instance =
        LlmModelInstance(engine = engine, conversation = conversation, metricsTracker = tracker)
      model.markInitialized(instance)
      onInstanceCommitted(instance)
      loadState = LoadState.Committed
      if (!isActive()) {
        if (model.instance === instance) {
          tearDownInstance(instance)
          model.resetInitialization()
        }
        throwIfCancelled()
      }
      try {
        tracker.onModelInitialized()
      } catch (e: Exception) {
        Log.w(
          TAG,
          "Failed to notify metrics tracker of model initialization for '${model.name}'",
          e,
        )
      }
      return null
    } catch (e: CancellationException) {
      if (loadState != LoadState.Committed) {
        model.resetInitialization()
        loadState = LoadState.TerminalUncommitted
      }
      throw e
    } catch (e: Exception) {
      val errorMsg = cleanUpMediapipeTaskErrorMessage(e.message ?: "Unknown error")
      if (loadState != LoadState.Committed) {
        model.markInitializationFailed(errorMsg)
        loadState = LoadState.TerminalUncommitted
        try {
          metricsTracker?.onModelInitialized()
        } catch (metricsException: Exception) {
          Log.w(
            TAG,
            "Failed to notify metrics tracker of initialization failure for '${model.name}'",
            metricsException,
          )
        }
      }
      return errorMsg
    } catch (t: Throwable) {
      if (loadState != LoadState.Committed) {
        loadState = LoadState.FatalFailure(t)
      }
      throw t
    } finally {
      if (loadState != LoadState.Committed) {
        try {
          closeQuietly(createdConversation, "uncommitted conversation")
          closeQuietly(initializedEngine, "uncommitted engine")
          try {
            metricsTracker?.close()
          } catch (e: Exception) {
            Log.w(TAG, "Failed to close metrics tracker: ${e.message}", e)
          }
        } finally {
          when (val state = loadState) {
            is LoadState.FatalFailure -> model.markInitializationFailed(state.error)
            LoadState.InProgress -> {
              if (model.initStatusFlow.value is Model.InitializationStatus.Initializing) {
                model.resetInitialization()
              }
            }
            LoadState.Committed,
            LoadState.TerminalUncommitted -> Unit
          }
        }
      }
    }
  }

  private fun closeQuietly(resource: AutoCloseable?, label: String) {
    if (resource == null) {
      return
    }
    try {
      resource.close()
    } catch (e: Exception) {
      Log.w(TAG, "Failed to close $label: ${e.message}", e)
    }
  }

  override fun resetConversation(
    model: Model,
    supportImage: Boolean,
    supportAudio: Boolean,
    systemInstruction: Contents?,
    tools: List<ToolProvider>,
    enableConversationConstrainedDecoding: Boolean,
    initialMessages: List<Message>,
    enableResponseFormat: Boolean,
  ) {
    if (model.instance == null) {
      return
    }
    try {
      resetConversationOrThrow(
        model = model,
        supportImage = supportImage,
        supportAudio = supportAudio,
        systemInstruction = systemInstruction,
        tools = tools,
        enableConversationConstrainedDecoding = enableConversationConstrainedDecoding,
        initialMessages = initialMessages,
        enableResponseFormat = enableResponseFormat,
      )
    } catch (e: Exception) {
      Log.e(TAG, "Failed to reset conversation", e)
    }
  }

  override fun resetConversationOrThrow(
    model: Model,
    supportImage: Boolean,
    supportAudio: Boolean,
    systemInstruction: Contents?,
    tools: List<ToolProvider>,
    enableConversationConstrainedDecoding: Boolean,
    initialMessages: List<Message>,
    enableResponseFormat: Boolean,
  ) {
    Log.d(TAG, "Resetting conversation for model '${model.name}'")
    val instance =
      checkNotNull(model.instance as? LlmModelInstance) { "Model '${model.name}' is not loaded." }
    try {
      instance.conversation?.close()
    } catch (e: Exception) {
      Log.w(TAG, "Failed to close previous conversation: ${e.message}", e)
    }
    // Drop the closed conversation so that a failure below leaves no conversation rather than a
    // closed one.
    instance.conversation = null
    Log.d(TAG, "Enable image: $supportImage, enable audio: $supportAudio")
    Log.d(TAG, "Enable response format: $enableResponseFormat")

    instance.conversation =
      createConversation(
        engine = instance.engine,
        model = model,
        systemInstruction = systemInstruction,
        tools = tools,
        enableConversationConstrainedDecoding = enableConversationConstrainedDecoding,
        initialMessages = initialMessages,
        enableResponseFormat = enableResponseFormat,
      )
    // The replacement conversation starts on an empty KV cache, so per-session token accounting
    // and sensor histories are rewound to match. This also clears a turn left active by closing
    // the old conversation mid-flight.
    instance.metricsTracker?.resetSession()
    Log.d(TAG, "Resetting done")
  }

  @OptIn(ExperimentalApi::class) // opt-in experimental flags
  private fun createConversation(
    engine: Engine,
    model: Model,
    systemInstruction: Contents?,
    tools: List<ToolProvider>,
    enableConversationConstrainedDecoding: Boolean,
    initialMessages: List<Message>,
    enableResponseFormat: Boolean,
  ): Conversation {
    val topK = model.getIntConfigValue(key = ConfigKeys.TOPK, defaultValue = DEFAULT_TOPK)
    val topP = model.getFloatConfigValue(key = ConfigKeys.TOPP, defaultValue = DEFAULT_TOPP)
    val temperature =
      model.getFloatConfigValue(key = ConfigKeys.TEMPERATURE, defaultValue = DEFAULT_TEMPERATURE)
    val accelerator = model.currentAccelerator ?: Accelerator.GPU
    val samplerConfig =
      if (accelerator == Accelerator.NPU || accelerator == Accelerator.TPU) {
        null
      } else {
        SamplerConfig(
          topK = topK,
          topP = topP.toDouble(),
          temperature = temperature.toDouble(),
        )
      }
    ExperimentalFlags.enableConversationConstrainedDecoding = enableConversationConstrainedDecoding
    return try {
      engine.createConversation(
        ConversationConfig(
          samplerConfig = samplerConfig,
          systemInstruction = systemInstruction,
          tools = tools,
          initialMessages = initialMessages,
        )
      )
    } finally {
      ExperimentalFlags.enableConversationConstrainedDecoding = false
    }
  }

  @OptIn(ExperimentalApi::class) // opt-in experimental flags
  private fun tearDownInstance(instance: LlmModelInstance) {
    val snapshotEphemerals = instance.activeEphemeralConversations.toList()
    instance.activeEphemeralConversations.clear()
    for (ephemeral in snapshotEphemerals) {
      try {
        ephemeral.cancelProcess()
      } catch (e: Exception) {
        Log.w(TAG, "Failed to cancel ephemeral conversation during cleanup: ${e.message}")
      }
      closeQuietly(ephemeral, "ephemeral conversation")
    }
    closeQuietly(instance.conversation, "conversation")
    instance.conversation = null
    // Wait for any in-flight async ephemeral Conversation.close() calls to finish before
    // destroying the parent Engine, preventing native use-after-free in EngineAdvancedImpl.
    drainPendingEphemeralCloses(instance)
    closeQuietly(instance.engine, "engine")

    try {
      instance.metricsTracker?.resetSession()
    } catch (e: Exception) {
      Log.w(TAG, "Failed to reset metrics tracker session during cleanup: ${e.message}", e)
    }
    try {
      instance.metricsTracker?.close()
    } catch (e: Exception) {
      Log.w(TAG, "Failed to close metrics tracker during cleanup: ${e.message}", e)
    }
  }

  private fun drainPendingEphemeralCloses(instance: LlmModelInstance) {
    while (true) {
      val pending = instance.pendingEphemeralCloses.toList()
      if (pending.isEmpty()) {
        return
      }
      for (latch in pending) {
        try {
          latch.await()
        } catch (_: InterruptedException) {
          Thread.currentThread().interrupt()
          return
        }
      }
    }
  }

  @OptIn(ExperimentalApi::class) // opt-in experimental flags
  override fun cleanUp(model: Model, onDone: () -> Unit) {
    val instance = model.instance as? LlmModelInstance
    if (instance != null) {
      tearDownInstance(instance)
    }

    val onCleanUp = cleanUpListeners.remove(model.name)
    if (onCleanUp != null) {
      onCleanUp()
    }
    model.resetInitialization()

    onDone()
    Log.d(TAG, "Clean up done.")
  }

  override fun stopResponse(model: Model) {
    val instance = model.instance as? LlmModelInstance ?: return
    try {
      // Signal the native engine to cancel first. The engine's worker thread will finalize
      // `TimeDecodeTurnEnd()` in `BenchmarkInfo` and then invoke
      // `MessageCallback.onError(CancellationException)`, which calls `metricsTracker.cancelTurn()`
      // at the exact point when engine benchmark and KV-cache token counts are ready.
      instance.conversation?.cancelProcess()
    } catch (e: Exception) {
      Log.w(TAG, "Failed to cancel conversation process", e)
      val unused = instance.metricsTracker?.cancelTurn()
    }
    for (ephemeral in instance.activeEphemeralConversations.toList()) {
      try {
        ephemeral.cancelProcess()
      } catch (e: Exception) {
        Log.w(TAG, "Failed to cancel ephemeral conversation process", e)
      }
    }
  }

  @OptIn(ExperimentalApi::class) // opt-in experimental flags
  override fun runInference(
    model: Model,
    input: String,
    resultListener: ResultListener,
    cleanUpListener: CleanUpListener,
    onError: (message: String) -> Unit,
    images: List<Bitmap>,
    audioClips: List<ByteArray>,
    coroutineScope: CoroutineScope?,
    extraContext: Map<String, String>,
    responseJsonSchema: String?,
  ) {
    val instance = model.instance as? LlmModelInstance
    if (instance == null) {
      onError("LlmModelInstance is not initialized.")
      return
    }

    val isEphemeral = extraContext[EXTRA_CONTEXT_EPHEMERAL_INFERENCE] == "true"
    val conversation =
      if (isEphemeral) {
        val accelerator = model.currentAccelerator ?: Accelerator.GPU
        val topK = model.getIntConfigValue(key = ConfigKeys.TOPK, defaultValue = DEFAULT_TOPK)
        val topP = model.getFloatConfigValue(key = ConfigKeys.TOPP, defaultValue = DEFAULT_TOPP)
        val temperature =
          model.getFloatConfigValue(
            key = ConfigKeys.TEMPERATURE,
            defaultValue = DEFAULT_TEMPERATURE,
          )
        instance.engine.createConversation(
          ConversationConfig(
            samplerConfig =
              if (accelerator == Accelerator.NPU || accelerator == Accelerator.TPU) {
                null
              } else {
                SamplerConfig(
                  topK = topK,
                  topP = topP.toDouble(),
                  temperature = temperature.toDouble(),
                )
              },
          )
        )
      } else {
        instance.conversation
          ?: run {
            onError("No active conversation. Reset the conversation before running inference.")
            return
          }
      }

    val ephemeralClosed = AtomicBoolean(false)
    val scopeCompletionHandle = AtomicReference<DisposableHandle?>(null)
    fun closeEphemeralConversationOnce() {
      if (!isEphemeral || !ephemeralClosed.compareAndSet(false, true)) return
      scopeCompletionHandle.getAndSet(null)?.dispose()
      // Register closeLatch before removing conversation from activeEphemeralConversations so
      // tearDownInstance() cannot slip between removal and registration and destroy the parent
      // Engine before Conversation.close() returns.
      val closeLatch = CountDownLatch(1)
      instance.pendingEphemeralCloses.add(closeLatch)
      try {
        instance.activeEphemeralConversations.remove(conversation)
        // Offload native Conversation.close() onto ioDispatcher so MessageCallback threads never
        // self-join their own native LiteRT-LM worker thread.
        CoroutineScope(ioDispatcher).launch {
          try {
            conversation.close()
          } catch (e: Exception) {
            Log.w(TAG, "Failed to close ephemeral conversation: ${e.message}", e)
          } finally {
            closeLatch.countDown()
            instance.pendingEphemeralCloses.remove(closeLatch)
          }
        }
      } catch (t: Throwable) {
        closeLatch.countDown()
        instance.pendingEphemeralCloses.remove(closeLatch)
        throw t
      }
    }

    // Step 1: Start the turn before processing the input, so its latency includes the input
    // processing the user waits for.
    if (!isEphemeral) {
      instance.metricsTracker?.startTurn(conversation.asSession())
    }
    var dispatched = false
    try {
      if (isEphemeral) {
        instance.activeEphemeralConversations.add(conversation)
        scopeCompletionHandle.set(
          coroutineScope?.coroutineContext?.get(Job)?.invokeOnCompletion { cause ->
            if (cause != null) {
              try {
                conversation.cancelProcess()
              } catch (e: Exception) {
                Log.w(TAG, "Failed to cancel ephemeral conversation on scope cancellation", e)
              }
            }
          }
        )
      }
      // Register listener only after conversation resolution and inside try/finally so early
      // errors or throws never leak an entry in cleanUpListeners.
      if (!isEphemeral) {
        cleanUpListeners[model.name] = cleanUpListener
      } else {
        cleanUpListeners.putIfAbsent(model.name, cleanUpListener)
      }
      // Step 2: Assemble multimodal prompt attachments (images, audio clips, and text).
      val contents = mutableListOf<Content>()
      for (image in images) {
        contents.add(Content.ImageBytes(ImageUtils.encodeTga(image)))
      }
      for (audioClip in audioClips) {
        contents.add(Content.AudioBytes(audioClip))
      }
      // Add text after images/audio to ensure proper autoregressive token sequencing.
      if (input.trim().isNotEmpty()) {
        contents.add(Content.Text(input))
      }

      // Step 3: Configure extra runtime parameters (such as thinking reasoning mode).
      val enableThinking = extraContext["enable_thinking"] == "true"
      val finalExtraContext: Map<String, Any> = extraContext + ("enable_thinking" to enableThinking)
      // Caps the reply length when the caller sets EXTRA_CONTEXT_MAX_OUTPUT_TOKENS. Without the
      // cap, a constrained reply whose schema allows unlimited whitespace can decode until the KV
      // cache is full.
      val maxOutputTokens =
        extraContext[EXTRA_CONTEXT_MAX_OUTPUT_TOKENS]?.toIntOrNull()?.takeIf { it > 0 }

      // Step 4: Dispatch asynchronous streaming inference to the native LiteRT-LM engine.
      conversation.sendMessageAsync(
        Contents.of(contents),
        object : MessageCallback {
          override fun onMessage(message: Message) {
            val text = message.toString()
            val thinking = message.channels[THOUGHT_CHANNEL]
            // Record streaming token to lock TTFT on first token and update live metrics.
            if (!isEphemeral) {
              instance.metricsTracker?.onNewToken(tokenText = text, thinkingText = thinking)
            }
            resultListener(text, false, thinking)
          }

          override fun onDone() {
            cleanUpListeners.remove(model.name, cleanUpListener)
            if (isEphemeral) {
              closeEphemeralConversationOnce()
            } else {
              // Finalize turn metrics with SUCCESS status.
              val unused =
                instance.metricsTracker?.endTurn(
                  statusCode = InferenceStatus.Code.SUCCESS,
                  errorMessage = null,
                )
            }
            resultListener("", true, null)
          }

          override fun onError(throwable: Throwable) {
            cleanUpListeners.remove(model.name, cleanUpListener)
            closeEphemeralConversationOnce()
            if (throwable is CancellationException) {
              // Native cancellation via cancelProcess() completed on the worker thread; finalize
              // cancelled-turn metrics now that engine benchmark and token counts are ready.
              Log.i(TAG, "The inference is cancelled.")
              if (!isEphemeral) {
                val unused = instance.metricsTracker?.cancelTurn()
              }
              resultListener("", true, null)
            } else {
              // Engine error or crash: record ERROR status with error message.
              Log.e(TAG, "onError", throwable)
              if (!isEphemeral) {
                val unused =
                  instance.metricsTracker?.endTurn(
                    statusCode = InferenceStatus.Code.ERROR,
                    errorMessage = throwable.message ?: "Unknown error",
                  )
              }
              onError("Error: ${throwable.message}")
            }
          }
        },
        finalExtraContext,
        maxOutputToken = maxOutputTokens,
      )
      dispatched = true
    } catch (t: Throwable) {
      if (!isEphemeral) {
        // No engine callback follows a failure before the message is sent, so end the turn here.
        val unused =
          instance.metricsTracker?.endTurn(
            statusCode = InferenceStatus.Code.ERROR,
            errorMessage = t.message ?: t::class.simpleName ?: "Unknown error",
          )
      }
      throw t
    } finally {
      if (!dispatched) {
        try {
          if (isEphemeral) {
            closeEphemeralConversationOnce()
          }
        } finally {
          cleanUpListeners.remove(model.name, cleanUpListener)
        }
      }
    }
  }
}
