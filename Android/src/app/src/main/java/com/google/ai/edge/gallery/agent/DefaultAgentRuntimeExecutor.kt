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
import com.google.ai.edge.gallery.runtime.runtimeHelper
import com.google.ai.edge.gallery.skills.SkillsProvider
import com.google.ai.edge.gallery.tools.SensitiveDataGuard
import com.google.ai.edge.gallery.tools.ToolDispatcher
import com.google.ai.edge.gallery.tools.ToolExecutionContext
import com.google.ai.edge.gallery.tools.ToolsProvider
import com.google.ai.edge.litertlm.Contents
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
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
 * This implementation is thread-safe. Active session state is encapsulated in an immutable
 * [ActiveSession] managed via an [AtomicReference], while turn-scoped tool attachment and terminal
 * stream closure are coordinated under dedicated lightweight synchronization guards
 * (`toolAttachLock` and `streamLock`) so concurrent lifecycle calls ([initialize], [executeStream],
 * [interrupt], and [cleanUp]) cannot leak callbacks or drop causal progress events.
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

  /** Atomic reference to the active session. */
  private val activeSession = AtomicReference<ActiveSession?>(null)

  /** Serializes tool context attachment/detachment across turns and initialization. */
  private val toolAttachLock = Any()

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
   * then, so that tools can still issue interactive permission and JS execution requests.
   */
  private fun toolExecutionContextFor(
    sessionId: String,
    config: AgentRuntimeConfig,
  ): ToolExecutionContext {
    val previous = activeSession.get()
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

    activeSession.set(
      ActiveSession(
        sessionId = effectiveSessionId,
        sessionConfig = sessionConfig,
        toolExecutionContext = executionContext,
      )
    )

    // AICore runs chat-only through AICoreModelHelper; skip LiteRT tool bindings so tool wrappers
    // and their lazy dependencies are not initialized or attached.
    if (!isAiCore) {
      synchronized(toolAttachLock) {
        toolDispatcher.setupExecutionContext(
          tools = toolsProvider.getAvailableTools(),
          context = executionContext,
        )
      }
    }

    // Load the runtime without a conversation, then create the conversation exactly once through
    // the session manager so that it owns the session config from the start.
    val loadError =
      config.model.runtimeHelper.loadModel(
        context = context,
        model = config.model,
        taskId = config.taskId,
        supportImage = config.supportImage,
        supportAudio = config.supportAudio,
        onProgress = onDone,
      )
    if (loadError != null) {
      Log.e(TAG, "Failed to load model '${config.model.name}': $loadError")
      onDone(loadError)
      return
    }

    try {
      llmSessionManager.resetSession(
        sessionId = effectiveSessionId,
        config = sessionConfig,
        initialMessages = config.initialMessages,
        enableConversationConstrainedDecoding = config.enableConversationConstrainedDecoding,
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "Failed to create the conversation for session $effectiveSessionId", e)
      onDone(e.message ?: "Failed to create the conversation.")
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
  ): Flow<AgentEvent> =
    callbackFlow {
        emitEvent(AgentEvent.LoopInitiated(request = request))

        val session =
          activeSession.get() ?: error("Model not initialized in DefaultAgentRuntimeExecutor")
        val curModel = session.sessionConfig.model
        val sessionId =
          (request.metadata[AgentRequest.SESSION_ID] as? String)
            ?: llmSessionManager.activeSessionId
            ?: error("No active session in LlmSessionManager")

        val images =
          request.attachments.filterIsInstance<Attachment.ImageBitmap>().map { it.bitmap }
        val audioClips =
          request.attachments.filterIsInstance<Attachment.AudioBytes>().map { it.audioBytes }
        val extraContext =
          (request.metadata[AgentRequest.LITERTLM_EXTRA_CONTEXT] as? Map<*, *>)
            ?.entries
            ?.mapNotNull { (k, v) -> if (k is String && v is String) k to v else null }
            ?.toMap() ?: emptyMap()

        val streamLock = Any()
        var streamOpen = true
        val turnToolContext =
          session.toolExecutionContext.copy(
            onProgress = { progress ->
              synchronized(streamLock) {
                if (streamOpen) {
                  emitEvent(AgentEvent.ToolProgress(progress = progress))
                }
              }
            }
          )
        val tools = if (curModel.isAiCore) emptyList() else toolsProvider.getAvailableTools()

        fun detachTools() {
          synchronized(streamLock) { streamOpen = false }
          if (tools.isEmpty()) return
          synchronized(toolAttachLock) {
            for (tool in tools) {
              if (tool.executionContext === turnToolContext) {
                tool.onAttach(session.toolExecutionContext)
              }
            }
          }
        }

        try {
          if (!curModel.isAiCore) {
            synchronized(toolAttachLock) {
              toolDispatcher.setupExecutionContext(tools = tools, context = turnToolContext)
            }
          }

          val finalResponse = StringBuilder()

          val resultListener = { partialResult: String, done: Boolean, partialThinking: String? ->
            synchronized(streamLock) {
              if (streamOpen) {
                if (!partialResult.startsWith("<ctrl")) {
                  if (partialResult.isNotEmpty() || !partialThinking.isNullOrEmpty() || done) {
                    emitEvent(
                      AgentEvent.StreamToken(
                        token = partialResult,
                        thinking = partialThinking,
                        done = done,
                      )
                    )
                  }
                  if (partialResult.isNotEmpty()) {
                    finalResponse.append(partialResult)
                  }
                }
                if (done) {
                  streamOpen = false
                  emitEvent(AgentEvent.LoopTerminated(finalResponse = finalResponse.toString()))
                  close()
                }
              }
            }
          }

          val cleanUpListener = {
            synchronized(streamLock) {
              if (streamOpen) {
                streamOpen = false
                emitEvent(AgentEvent.LoopCancelled)
                close()
              }
            }
          }

          val onError = { errorMsg: String ->
            Log.e(TAG, "Error in AgentLoop inference: $errorMsg")
            synchronized(streamLock) {
              if (streamOpen) {
                streamOpen = false
                emitEvent(AgentEvent.Error(errorMessage = errorMsg))
                close()
              }
            }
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

          awaitClose { detachTools() }
        } finally {
          detachTools()
        }
      }
      .buffer(Channel.UNLIMITED)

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
    val session = activeSession.get() ?: return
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

    activeSession.set(
      ActiveSession(
        sessionId = effectiveSessionId,
        sessionConfig = sessionConfig,
        toolExecutionContext = executionContext,
      )
    )

    if (!isAiCore) {
      synchronized(toolAttachLock) {
        toolDispatcher.setupExecutionContext(
          tools = toolsProvider.getAvailableTools(),
          context = executionContext,
        )
      }
    }

    llmSessionManager.resetSession(
      sessionId = effectiveSessionId,
      config = sessionConfig,
      initialMessages = config.initialMessages,
      enableConversationConstrainedDecoding = config.enableConversationConstrainedDecoding,
    )
  }

  override fun cleanUp(onDone: () -> Unit) {
    val session = activeSession.getAndSet(null)
    if (session == null) {
      onDone()
      return
    }
    session.sessionConfig.model.runtimeHelper.cleanUp(
      model = session.sessionConfig.model,
      onDone = onDone,
    )
  }
}
