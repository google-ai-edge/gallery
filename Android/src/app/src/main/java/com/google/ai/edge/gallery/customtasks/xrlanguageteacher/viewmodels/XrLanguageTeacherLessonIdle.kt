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

package com.google.ai.edge.gallery.customtasks.xrlanguageteacher.viewmodels

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Counts lesson background work from when it starts until it finishes unwinding, so callers can
 * wait until none is left (see [awaitLessonIdle]).
 *
 * A launched coroutine counts until it completes (after `finally` blocks and any blocking native
 * calls finish unwinding), even after it is cancelled or its job field is nulled out. Work started
 * before the current unit finishes increments the count before the current unit decrements it, so
 * the count never drops to zero across handoffs.
 */
internal class XrLanguageTeacherPendingWork {
  private val activeCount = MutableStateFlow(0)

  val isIdle: Boolean
    get() = activeCount.value == 0

  /** Acquires a ref-counted handle that keeps [isIdle] false until [PendingWorkHandle.finish]. */
  fun acquire(): PendingWorkHandle {
    begin()
    return PendingWorkHandle(this)
  }

  /** Runs [block] while keeping [isIdle] false until [block] returns. */
  inline fun <T> track(block: () -> T): T {
    begin()
    try {
      return block()
    } finally {
      end()
    }
  }

  /**
   * Launches a coroutine on [scope] that counts from before [launch] returns until the job
   * completes (including unwinding after cancellation, or immediately if [scope] is already
   * cancelled).
   */
  fun launch(
    scope: CoroutineScope,
    context: CoroutineContext = EmptyCoroutineContext,
    block: suspend CoroutineScope.() -> Unit,
  ): Job {
    begin()
    val job =
      try {
        scope.launch(context, block = block)
      } catch (t: Throwable) {
        end()
        throw t
      }
    job.invokeOnCompletion { end() }
    return job
  }

  /** Suspends without polling until no counted work remains. */
  suspend fun awaitIdle() {
    activeCount.first { it == 0 }
  }

  internal fun begin() {
    activeCount.update { it + 1 }
  }

  internal fun end() {
    activeCount.update { count ->
      check(count > 0) { "XrLanguageTeacherPendingWork.end() called without matching begin()" }
      count - 1
    }
  }
}

/** Idempotent handle for async non-coroutine work tracked by [XrLanguageTeacherPendingWork]. */
internal class PendingWorkHandle(private val work: XrLanguageTeacherPendingWork) {
  private val finished = AtomicBoolean(false)

  fun finish() {
    if (finished.compareAndSet(false, true)) {
      work.end()
    }
  }
}

/**
 * Suspends until the lesson has no background work left: no engine preparation, conversation
 * prewarm, Pass 1, Pass 2, TTS playback or stop, or thinking filler synthesis, including the filler
 * synthesis that the end of each of these schedules.
 *
 * For callers that drive a lesson without the screen, like tests and the on-device eval, which need
 * the app to be idle before they measure a turn. It only waits: it never starts or cancels work.
 *
 * Doesn't wait for an ASR recording, which only ends when the caller stops it, or for a greeting
 * that waits for the speech engines (a greeting that plays is waited for as TTS playback). After
 * `cancelActiveLessonTurn` or `resetLessonSession`, the Pass 1 / Pass 2 pending-work handles are
 * released as soon as `stopResponse()` returns (because LiteRT-LM doesn't invoke `cleanUpListener`
 * on stop), so `awaitLessonIdle()` does not wait for LiteRT-LM's native decode thread to finish
 * unwinding after a stop or reset. Work that never ends, like a model that never finishes, keeps it
 * waiting, so callers that need a bound wrap it in `withTimeout`.
 */
suspend fun XrLanguageTeacherViewModel.awaitLessonIdle() {
  pendingWork.awaitIdle()
}

/** Whether the lesson has no background work left (see [awaitLessonIdle]). */
internal fun XrLanguageTeacherViewModel.isLessonIdle(): Boolean = pendingWork.isIdle

/**
 * Runs [block], a callback that ends a lesson stage, such as the end of Pass 1 or Pass 2. Those
 * callbacks can run on the inference engine's own thread, and clear a busy flag before they
 * schedule the work that follows it, so [awaitLessonIdle] waits until they return.
 */
internal inline fun <T> XrLanguageTeacherViewModel.runLessonCallback(block: () -> T): T =
  pendingWork.track(block)
