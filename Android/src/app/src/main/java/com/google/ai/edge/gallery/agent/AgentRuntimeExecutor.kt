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

package com.google.ai.edge.gallery.agent

import android.content.Context
import kotlinx.coroutines.flow.Flow

/**
 * Turn-execution facade for running model inference turns with session state and tool context.
 *
 * [AgentRuntimeExecutor] coordinates model and session initialization, tool execution context
 * setup, single-turn inference delegation, [AgentEvent] streaming, interruption, and resource
 * cleanup. Despite legacy `Loop*` event names on [AgentEvent], this interface does not implement an
 * outer ReAct or multi-step agent loop itself; each [executeStream] or [execute] call delegates a
 * single turn to the session manager, and any multi-step tool-calling loop during generation is
 * driven by the underlying model runtime (for example, LiteRT-LM's `Conversation` invoking
 * registered `ToolProvider` callbacks).
 *
 * ### Lifecycle
 * 1. **Initialization:** Call [initialize] with the target [Context] and [AgentRuntimeConfig] to
 *    configure the model engine, prompt context, system instructions, and tool dispatchers prior to
 *    execution.
 * 2. **Execution:** Use [executeStream] for real-time reactive event streaming (tokens and turn
 *    lifecycle events), or [execute] for a suspending call that collects the stream and returns the
 *    final [AgentResponse].
 * 3. **Interruption:** Call [interrupt] at any time to stop ongoing response generation on the
 *    active session.
 * 4. **Cleanup:** Call [cleanUp] when the executor or session is no longer needed to release model
 *    weights and system resources.
 *
 * **Thread Safety:** All implementations of [AgentRuntimeExecutor] MUST be thread-safe. Methods
 * such as [initialize], [execute], [executeStream], [interrupt], and [cleanUp] may be invoked from
 * different threads or coroutine dispatchers concurrently, and implementations must protect
 * internal state against concurrent access and race conditions.
 */
interface AgentRuntimeExecutor {
  /**
   * The unique identifier of the currently active conversation session, or null if uninitialized.
   */
  val activeSessionId: String?
    get() = null

  /**
   * Initializes the underlying model engine, tool dispatcher, and prompt context for an agent
   * session.
   *
   * Must be called before invoking [execute] or [executeStream]. This sets up the target model,
   * configures tool execution contexts, and initializes the LLM engine with system instructions and
   * decoding parameters.
   *
   * @param context the Android application or component [Context] used for loading model assets and
   *   native runtimes
   * @param config the [AgentRuntimeConfig] containing model details, task ID, tool channels,
   *   decoding settings, and system instructions
   * @param onDone callback invoked upon initialization completion, receiving an empty string on
   *   success or an error message description on failure
   */
  suspend fun initialize(
    context: Context,
    config: AgentRuntimeConfig,
    onDone: (errorMsg: String) -> Unit,
  )

  /**
   * Executes a single turn on the active session, streaming turn lifecycle events and generated
   * tokens.
   *
   * Returns a cold [Flow] that emits [AgentEvent]s as the turn progresses.
   *
   * Flow collection can be cancelled to abort downstream processing.
   *
   * @param context the [AgentExecutionContext] containing metadata and operational state for this
   *   execution turn
   * @param request the [AgentRequest] containing the task objective, optional attachments, and
   *   request metadata
   * @return a [Flow] emitting [AgentEvent]s describing the turn lifecycle and generated outputs
   */
  fun executeStream(context: AgentExecutionContext, request: AgentRequest): Flow<AgentEvent>

  /**
   * Executes a single turn to completion and returns the consolidated terminal response.
   *
   * This is a suspending convenience wrapper over [executeStream] that collects all streamed events
   * until the turn completes or encounters an error, returning a consolidated [AgentResponse].
   *
   * @param context the [AgentExecutionContext] containing metadata and operational state for this
   *   execution turn
   * @param request the [AgentRequest] containing the task objective, optional attachments, and
   *   request metadata
   * @return an [AgentResponse] containing the aggregated output string and an execution success
   *   indicator
   */
  suspend fun execute(context: AgentExecutionContext, request: AgentRequest): AgentResponse

  /**
   * Signals the active session to stop ongoing response generation.
   *
   * Safe to call from any thread while [execute] or [executeStream] is actively running.
   */
  fun interrupt()

  /**
   * Resets the active session with updated operational configuration and conversation history.
   *
   * @param config the updated [AgentRuntimeConfig] containing model details, task ID, tool
   *   channels, decoding settings, system instructions, and initial messages
   */
  suspend fun resetSession(config: AgentRuntimeConfig)

  /**
   * Releases resources associated with the initialized model engine and execution context.
   *
   * Should be invoked when the executor is being destroyed or reset to ensure model weights, native
   * buffers, and context handles are freed from memory.
   *
   * @param onDone callback invoked once resource teardown is completed
   */
  fun cleanUp(onDone: () -> Unit = {})
}
