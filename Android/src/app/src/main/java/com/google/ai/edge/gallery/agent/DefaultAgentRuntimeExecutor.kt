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
import android.util.Log
import com.google.ai.edge.gallery.agent.sessions.LlmSessionManager
import com.google.ai.edge.gallery.agent.sessions.SessionConfig
import com.google.ai.edge.gallery.agent.sessions.generateSessionId
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.skills.SkillsProvider
import com.google.ai.edge.gallery.tools.SensitiveDataGuard
import com.google.ai.edge.gallery.tools.ToolDispatcher
import com.google.ai.edge.gallery.tools.ToolExecutionContext
import com.google.ai.edge.gallery.tools.ToolsProvider
import com.google.ai.edge.litertlm.Contents
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

private const val TAG = "AGDefaultAgentRuntimeExecutor"

/**
 * Default implementation of [AgentRuntimeExecutor] that binds [ToolExecutionContext] onto
 * [ToolDispatcher], delegates single-turn generation to [LlmSessionManager.generateResponse], and
 * adapts its callbacks into a cold [Flow] of [AgentEvent]s.
 *
 * Does not implement an outer agent loop; multi-step tool-calling loops only occur when supported
 * natively by the underlying model runtime.
 *
 * This implementation is thread-safe and lock-free. Internal session state such as the active model
 * and tool execution context is encapsulated within an immutable structure managed by an atomic
 * reference. This allows lifecycle operations ([initialize], [executeStream], [interrupt], and
 * [cleanUp]) to be invoked safely across concurrent threads or coroutines without contention, race
 * conditions, or deadlocks.
 *
 * @property skillsProvider Provider for retrieving active skills.
 * @property toolsProvider Provider for retrieving available tools.
 * @property toolDispatcher Dispatcher for executing tool calls.
 * @property llmSessionManager Manager for orchestrating LLM session lifecycle and persistence.
 */
open class DefaultAgentRuntimeExecutor(
  val skillsProvider: SkillsProvider,
  val toolsProvider: ToolsProvider,
  val toolDispatcher: ToolDispatcher,
  val llmSessionManager: LlmSessionManager,
) : AgentRuntimeExecutor {

  /** Active session state for the current conversation. */
  private data class ActiveSession(
    val sessionId: String,
    val sessionConfig: SessionConfig,
    val toolExecutionContext: ToolExecutionContext,
  )

  /** Lifecycle state held atomically to avoid races between active sessions and async cleanup. */
  private sealed interface ExecutorState {
    data class Active(val session: ActiveSession) : ExecutorState

    class CleaningUp(val model: Model) : ExecutorState
  }

  /** Atomic reference to the current executor lifecycle state. */
  private val state = AtomicReference<ExecutorState?>(null)

  private fun currentActiveSession(): ActiveSession? =
    (state.get() as? ExecutorState.Active)?.session

  override val activeSessionId: String?
    get() = llmSessionManager.activeSessionId

  /**
   * Creates the [ToolExecutionContext] for the conversation [sessionId] that is being (re)created.
   *
   * Re-creating the active conversation (e.g. after a stopped response or a system prompt change)
   * keeps its [SensitiveDataGuard], because the seeded history still holds whatever sensitive data
   * was read. A different conversation gets a new guard; if it is seeded with history of unknown
   * origin (e.g. a restored conversation), that history is treated as possibly holding sensitive
   * data.
   *
   * Some callers re-create the conversation without an action channel; the previous one is kept
   * then, so that tools can still show progress and ask the user for permission.
   */
  private fun toolExecutionContextFor(
    sessionId: String,
    config: AgentRuntimeConfig,
  ): ToolExecutionContext {
    val previous = currentActiveSession()
    val previousContext = previous?.toolExecutionContext
    val isSameConversation = previous?.sessionId == sessionId
    return ToolExecutionContext(
      taskId = config.taskId,
      actionChannel = config.actionChannel ?: previousContext?.actionChannel,
      sensitiveDataGuard =
        previousContext?.sensitiveDataGuard?.takeIf { isSameConversation }
          ?: SensitiveDataGuard(hasSensitiveDataInContext = config.initialMessages.isNotEmpty()),
    )
  }

  override suspend fun initialize(
    context: Context,
    config: AgentRuntimeConfig,
    onDone: (String) -> Unit,
  ) {
    val effectiveSessionId =
      config.sessionId.ifEmpty { llmSessionManager.activeSessionId ?: generateSessionId() }
    val effectiveSystemInstruction =
      if (!config.systemInstruction.isNullOrEmpty()) Contents.of(config.systemInstruction) else null
    val executionContext = toolExecutionContextFor(sessionId = effectiveSessionId, config = config)

    val isAiCore = config.model.isAiCore
    val sessionConfig =
      SessionConfig(
        model = config.model,
        taskId = config.taskId,
        supportImage = config.supportImage,
        supportAudio = config.supportAudio,
        systemInstruction = effectiveSystemInstruction,
        tools = if (isAiCore) emptyList() else toolsProvider.getLiteRtToolProviders(),
        enableConversationConstrainedDecoding = config.enableConversationConstrainedDecoding,
      )

    state.set(
      ExecutorState.Active(
        ActiveSession(
          sessionId = effectiveSessionId,
          sessionConfig = sessionConfig,
          toolExecutionContext = executionContext,
        )
      )
    )

    // AICore runs chat-only through AICoreModelHelper; skip LiteRT tool bindings so tool wrappers
    // and their lazy dependencies are not initialized or attached.
    if (!isAiCore) {
      toolDispatcher.setupExecutionContext(
        tools = toolsProvider.getAvailableTools(),
        context = executionContext,
      )
    }

    // Atomically prepare the model runtime and initial conversation under the session manager's
    // per-model lock so concurrent callers cannot observe a loaded engine without a conversation.
    val initError =
      try {
        llmSessionManager.initializeSession(
          context = context,
          sessionId = effectiveSessionId,
          config = sessionConfig,
          initialMessages = config.initialMessages,
          enableConversationConstrainedDecoding = config.enableConversationConstrainedDecoding,
          onProgress = { progress -> Log.d(TAG, "Model '${config.model.name}': $progress") },
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Failed to initialize session $effectiveSessionId", e)
        onDone(e.message ?: "Failed to initialize session.")
        return
      }
    if (initError != null) {
      Log.e(TAG, "Failed to prepare model '${config.model.name}': $initError")
      onDone(initError)
      return
    }
    onDone("")
  }

  private fun ProducerScope<AgentEvent>.emitEvent(event: AgentEvent) {
    trySend(event).onFailure { Log.w(TAG, "Failed to emit event: $event", it) }
  }

  override fun executeStream(
    context: AgentExecutionContext,
    request: AgentRequest,
  ): Flow<AgentEvent> = callbackFlow {
    emitEvent(AgentEvent.LoopInitiated(request = request))

    val session =
      currentActiveSession() ?: error("Model not initialized in DefaultAgentRuntimeExecutor")
    val curModel = session.sessionConfig.model

    if (!curModel.isAiCore) {
      toolDispatcher.setupExecutionContext(
        tools = toolsProvider.getAvailableTools(),
        context = session.toolExecutionContext,
      )
    }

    val images = request.attachments.filterIsInstance<Attachment.ImageBitmap>().map { it.bitmap }
    val audioClips =
      request.attachments.filterIsInstance<Attachment.AudioBytes>().map { it.audioBytes }

    val finalResponse = StringBuilder()
    val extraContext =
      (request.metadata[AgentRequest.LITERTLM_EXTRA_CONTEXT] as? Map<*, *>)
        ?.entries
        ?.mapNotNull { (k, v) -> if (k is String && v is String) k to v else null }
        ?.toMap() ?: emptyMap()
    val sessionId =
      (request.metadata[AgentRequest.SESSION_ID] as? String)
        ?: llmSessionManager.activeSessionId
        ?: error("No active session in LlmSessionManager")

    val resultListener = { partialResult: String, done: Boolean, partialThinking: String? ->
      if (!partialResult.startsWith("<ctrl")) {
        if (partialResult.isNotEmpty() || !partialThinking.isNullOrEmpty() || done) {
          emitEvent(
            AgentEvent.StreamToken(token = partialResult, thinking = partialThinking, done = done)
          )
        }
        if (partialResult.isNotEmpty()) {
          finalResponse.append(partialResult)
        }
      }
      if (done) {
        emitEvent(AgentEvent.LoopTerminated(finalResponse = finalResponse.toString()))
        close()
      }
    }

    val cleanUpListener = {
      emitEvent(AgentEvent.LoopCancelled)
      close()
      Unit
    }

    val onError = { errorMsg: String ->
      Log.e(TAG, "Error in AgentLoop inference: $errorMsg")
      emitEvent(AgentEvent.Error(errorMessage = errorMsg))
      close()
      Unit
    }

    llmSessionManager.generateResponse(
      sessionId = sessionId,
      model = curModel,
      input = request.query,
      resultListener = resultListener,
      cleanUpListener = cleanUpListener,
      onError = onError,
      images = images,
      audioClips = audioClips,
      extraContext = extraContext,
    )

    awaitClose {
      // Clean up when flow collection is cancelled
    }
  }

  override suspend fun execute(
    context: AgentExecutionContext,
    request: AgentRequest,
  ): AgentResponse {
    var finalOutput = ""
    var isSuccess = true

    executeStream(context, request).collect { event ->
      when (event) {
        is AgentEvent.LoopTerminated -> {
          finalOutput = event.finalResponse
        }
        is AgentEvent.Error -> {
          isSuccess = false
          finalOutput = event.errorMessage
        }
        else -> {}
      }
    }
    return AgentResponse(output = finalOutput, isSuccessful = isSuccess)
  }

  override fun interrupt() {
    val session = currentActiveSession() ?: return
    val curModel = session.sessionConfig.model
    val sessionId = llmSessionManager.activeSessionId ?: return
    Log.d(TAG, "Interrupting session $sessionId for model: ${curModel.name}")
    llmSessionManager.stopResponse(sessionId = sessionId, model = curModel)
  }

  override suspend fun resetSession(config: AgentRuntimeConfig) {
    val effectiveSessionId =
      config.sessionId.ifEmpty { llmSessionManager.activeSessionId ?: generateSessionId() }
    val executionContext = toolExecutionContextFor(sessionId = effectiveSessionId, config = config)

    val effectiveSystemInstruction =
      if (!config.systemInstruction.isNullOrEmpty()) Contents.of(config.systemInstruction) else null
    val isAiCore = config.model.isAiCore
    val sessionConfig =
      SessionConfig(
        model = config.model,
        taskId = config.taskId,
        supportImage = config.supportImage,
        supportAudio = config.supportAudio,
        systemInstruction = effectiveSystemInstruction,
        tools = if (isAiCore) emptyList() else toolsProvider.getLiteRtToolProviders(),
        enableConversationConstrainedDecoding = config.enableConversationConstrainedDecoding,
      )

    state.set(
      ExecutorState.Active(
        ActiveSession(
          sessionId = effectiveSessionId,
          sessionConfig = sessionConfig,
          toolExecutionContext = executionContext,
        )
      )
    )

    if (!isAiCore) {
      toolDispatcher.setupExecutionContext(
        tools = toolsProvider.getAvailableTools(),
        context = executionContext,
      )
    }

    llmSessionManager.resetSession(
      sessionId = effectiveSessionId,
      config = sessionConfig,
      initialMessages = config.initialMessages,
      enableConversationConstrainedDecoding = config.enableConversationConstrainedDecoding,
    )
  }

  override fun cleanUp(onDone: () -> Unit) {
    while (true) {
      when (val current = state.get()) {
        null -> {
          onDone()
          return
        }
        is ExecutorState.Active -> {
          val model = current.session.sessionConfig.model
          val cleaningUp = ExecutorState.CleaningUp(model)
          if (state.compareAndSet(current, cleaningUp)) {
            try {
              llmSessionManager.cleanUpModel(model = model) {
                state.compareAndSet(cleaningUp, null)
                onDone()
              }
            } catch (t: Throwable) {
              state.compareAndSet(cleaningUp, null)
              throw t
            }
            return
          }
        }
        is ExecutorState.CleaningUp -> {
          llmSessionManager.cleanUpModel(model = current.model, onDone = onDone)
          return
        }
      }
    }
  }
}
