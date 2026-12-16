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
import android.os.Build
import android.util.Log
import androidx.lifecycle.viewModelScope
import com.google.ai.edge.gallery.agent.AgentEvent
import com.google.ai.edge.gallery.agent.AgentExecutionContext
import com.google.ai.edge.gallery.agent.AgentRequest
import com.google.ai.edge.gallery.agent.AgentRuntimeConfig
import com.google.ai.edge.gallery.agent.AgentRuntimeExecutor
import com.google.ai.edge.gallery.agent.AiChatExecutor
import com.google.ai.edge.gallery.agent.Attachment
import com.google.ai.edge.gallery.agent.sessions.ContextCompactionSource
import com.google.ai.edge.gallery.agent.sessions.LlmSessionManager
import com.google.ai.edge.gallery.agent.sessions.formatAttachedFilePrompt
import com.google.ai.edge.gallery.agent.sessions.generateSessionId
import com.google.ai.edge.gallery.common.SystemPromptHelper
import com.google.ai.edge.gallery.common.metrics.InferenceMetrics
import com.google.ai.edge.gallery.common.metrics.MetricsTracker
import com.google.ai.edge.gallery.data.Config
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.DataStoreRepository
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.SystemPromptRepository
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.data.awaitInitialization
import com.google.ai.edge.gallery.di.IoDispatcher
import com.google.ai.edge.gallery.proto.ChatSessionProto
import com.google.ai.edge.gallery.tools.ProgressPanelStatus
import com.google.ai.edge.gallery.tools.ToolAction
import com.google.ai.edge.gallery.ui.common.chat.ChatMessage
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageAudioClip
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageError
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageFile
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageImage
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageInfo
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageLoading
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageMapper
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageText
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageThinking
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageType
import com.google.ai.edge.gallery.ui.common.chat.ChatMessageWarning
import com.google.ai.edge.gallery.ui.common.chat.ChatSide
import com.google.ai.edge.gallery.ui.common.chat.ChatViewModel
import com.google.ai.edge.gallery.ui.common.chat.ContextCompactionStatus
import com.google.ai.edge.gallery.ui.common.chat.ContextCompactionTriggerType
import com.google.ai.edge.gallery.ui.common.chat.ProgressPanelIcon
import com.google.ai.edge.gallery.ui.common.chat.convertToLitertMessage
import com.google.ai.edge.gallery.ui.modelmanager.ModelManagerViewModel
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.Message
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

private const val TAG = "AGLlmChatViewModel"

@OptIn(ExperimentalApi::class)
open class LlmChatViewModelBase(
  private val systemPromptRepository: SystemPromptRepository? = null,
  private val modelFeedbackRepository: Any? = null,
  override val runtimeExecutor: AgentRuntimeExecutor,
  llmSessionManager: LlmSessionManager,
  dataStoreRepository: DataStoreRepository? = null,
  ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ChatViewModel(runtimeExecutor, llmSessionManager, dataStoreRepository, ioDispatcher) {
  private val _uiSystemPrompt = MutableStateFlow("")
  val uiSystemPrompt: StateFlow<String> = _uiSystemPrompt.asStateFlow()
  private val _liveMetrics = MutableStateFlow<InferenceMetrics?>(null)
  override val liveMetrics: StateFlow<InferenceMetrics?> = _liveMetrics.asStateFlow()
  private var liveMetricsJob: Job? = null
  private var observedLiveMetricsModel: Model? = null
  // Map to track if the session was stopped by the model for a given model name.
  private val sessionStoppedByModel = ConcurrentHashMap<String, Boolean>()
  // Per-turn stop flag keyed by model name so stopResponse/resetSession only marks that turn
  // stopped without being cleared by a subsequent reset or newer turn.
  private val activeTurnStoppedByModel = ConcurrentHashMap<String, AtomicBoolean>()
  private val sessionResetOptionsByModel = mutableMapOf<String, SessionResetOptions>()
  // Active session transition job to ensure transitions (restore, new session, reset) do not race.
  private var sessionTransitionJob: Job? = null

  private data class SessionResetOptions(
    val taskId: String,
    val actionChannel: SendChannel<ToolAction>?,
    val supportImage: Boolean,
    val supportAudio: Boolean,
    val enableConversationConstrainedDecoding: Boolean,
  )

  private fun Model.InitializationStatus.llmMetricsTracker(): MetricsTracker? =
    ((this as? Model.InitializationStatus.Initialized)?.instance as? LlmModelInstance)
      ?.metricsTracker

  /**
   * Reactively observes the live [InferenceMetrics] stream of [model] across its initialization and
   * session lifecycle, updating [liveMetrics] as snapshots are emitted.
   */
  override fun observeLiveMetrics(model: Model) {
    if (model.isAiCore) {
      observedLiveMetricsModel = model
      liveMetricsJob?.cancel()
      _liveMetrics.value = null
      return
    }
    if (observedLiveMetricsModel === model && liveMetricsJob?.isActive == true) {
      if (currentTaskId.isNotEmpty()) {
        syncLiveMetricsVisibility(model = model, enabled = uiState.value.showLiveMetrics)
      }
      return
    }
    observedLiveMetricsModel = model
    liveMetricsJob?.cancel()
    _liveMetrics.value = null
    liveMetricsJob = viewModelScope.launch {
      model.initStatusFlow
        .onEach { status ->
          if (currentTaskId.isNotEmpty()) {
            status.llmMetricsTracker()?.updateLiveMetrics(enabled = uiState.value.showLiveMetrics)
          }
        }
        .flatMapLatest { status -> status.llmMetricsTracker()?.liveMetrics ?: flowOf(null) }
        .collect { metrics -> _liveMetrics.value = metrics }
    }
  }

  override fun syncLiveMetricsVisibility(model: Model?, enabled: Boolean) {
    val targetModel = model ?: observedLiveMetricsModel ?: return
    targetModel.initStatusFlow.value.llmMetricsTracker()?.updateLiveMetrics(enabled = enabled)
  }

  /**
   * Sets the system prompt in the UI.
   *
   * This method updates the UI system prompt without saving it to the repository or resetting the
   * session. It is primarily used for initializing the UI system prompt.
   *
   * @param systemPrompt The new system prompt to set in the UI.
   */
  fun setUISystemPrompt(systemPrompt: String) {
    _uiSystemPrompt.value = systemPrompt
  }

  /**
   * Loads the system prompt for the given [task] from the repository.
   *
   * @param task The task to load the system prompt for.
   */
  fun loadSystemPrompt(task: Task) {
    currentTaskId = task.id
    loadAutoCompact(task.id)
    viewModelScope.launch {
      val effectivePrompt =
        SystemPromptHelper.getEffectiveSystemPrompt(systemPromptRepository, task)
      _uiSystemPrompt.value = effectivePrompt
    }
  }

  /**
   * Applies a system prompt change to the given [task] and [model].
   *
   * This method updates the UI system prompt, saves the new prompt to the repository, and resets
   * the session with the new prompt.
   *
   * @param task The task to apply the system prompt change to.
   * @param model The model to apply the system prompt change to.
   * @param newPrompt The new system prompt to apply.
   * @param systemPromptUpdatedMessage The message to add to the chat after the system prompt is
   *   updated.
   */
  fun applySystemPromptChange(
    task: Task,
    model: Model,
    newPrompt: String,
    systemPromptUpdatedMessage: String,
  ) {
    _uiSystemPrompt.value = newPrompt
    viewModelScope.launch {
      systemPromptRepository?.updateSystemPrompt(task.id, newPrompt)
      resetSession(
        task = task,
        model = model,
        systemInstruction = newPrompt,
        supportImage = model.supportImage,
        supportAudio = model.supportAudio,
        onDone = { addMessage(model, ChatMessageInfo(content = systemPromptUpdatedMessage)) },
      )
    }
  }

  open fun generateResponse(
    model: Model,
    input: String,
    images: List<Bitmap> = listOf(),
    audioMessages: List<ChatMessageAudioClip> = listOf(),
    files: List<ChatMessageFile> = listOf(),
    onFirstToken: (Model) -> Unit = {},
    onDone: () -> Unit = {},
    onError: (String) -> Unit,
    allowThinking: Boolean = false,
  ) {
    observeLiveMetrics(model)
    val accelerator = model.currentAccelerator?.name ?: ""
    val turnStopped = AtomicBoolean(false)
    activeTurnStoppedByModel.put(model.name, turnStopped)?.set(true)
    viewModelScope.launch(defaultDispatcher) {
      fun isCurrentTurn(): Boolean = activeTurnStoppedByModel[model.name] === turnStopped

      fun finalizeActiveProgress(defaultTerminalStatus: ProgressPanelStatus) {
        val terminalStatus =
          if (turnStopped.get()) {
            ProgressPanelStatus.CANCELLED
          } else {
            defaultTerminalStatus
          }
        finalizeActiveProgressPanels(model = model, terminalStatus = terminalStatus)
      }

      try {
        if (turnStopped.get() || !isCurrentTurn()) {
          return@launch
        }
        setInProgress(true)
        setPreparing(true)

        val normalizedInput = normalizeInputForRequest(model = model, input = input)
        val needsRuntimeReset = prepareRuntimeForRequest(model = model, input = normalizedInput)
        val wasStopped = sessionStoppedByModel[model.name] == true
        if (wasStopped || needsRuntimeReset) {
          sessionStoppedByModel[model.name] = false
          // The messages of the current turn (its attached files followed by its text, if any) have
          // already been added to the chat, but they are sent with this request rather than seeded.
          val currentTurnMessageCount = files.size + (if (normalizedInput.isNotEmpty()) 1 else 0)
          val currentMessages = uiState.value.messagesByModel[model.name] ?: emptyList()
          val isSeededMessage: (ChatMessage) -> Boolean = {
            it is ChatMessageText || it is ChatMessageFile
          }
          val seededMessageCount =
            if (currentTurnMessageCount > 0) {
              val seededIndices =
                currentMessages.indices.filter { isSeededMessage(currentMessages[it]) }
              if (seededIndices.size >= currentTurnMessageCount) {
                seededIndices[seededIndices.size - currentTurnMessageCount]
              } else {
                seededIndices.firstOrNull() ?: currentMessages.size
              }
            } else {
              currentMessages.size
            }
          // Step back over the pending turn's media messages, appended before files/text in
          // createMessagesToSend (image -> audio -> files -> text).
          var turnStartIndex = seededMessageCount
          var remainingAudio = audioMessages.size
          while (
            remainingAudio > 0 &&
              turnStartIndex > 0 &&
              currentMessages[turnStartIndex - 1] is ChatMessageAudioClip
          ) {
            turnStartIndex--
            remainingAudio--
          }
          if (
            images.isNotEmpty() &&
              turnStartIndex > 0 &&
              currentMessages[turnStartIndex - 1] is ChatMessageImage
          ) {
            turnStartIndex--
          }
          val initialMessages =
            currentMessages.take(turnStartIndex).filter(isSeededMessage).mapNotNull {
              convertToLitertMessage(it)
            }
          val resetOptions = sessionResetOptionsByModel[model.name]
          try {
            val systemInstruction =
              resolveSystemInstructionForReset(
                model = model,
                baseSystemInstruction = _uiSystemPrompt.value.ifEmpty { null },
              )
            val config =
              AgentRuntimeConfig(
                sessionId = currentSessionId,
                model = model,
                taskId = resetOptions?.taskId ?: currentTaskId,
                actionChannel = resetOptions?.actionChannel ?: defaultActionChannel(model),
                supportImage = resetOptions?.supportImage ?: model.supportImage,
                supportAudio = resetOptions?.supportAudio ?: model.supportAudio,
                enableConversationConstrainedDecoding =
                  resetOptions?.enableConversationConstrainedDecoding
                    ?: defaultEnableConversationConstrainedDecoding(model),
                systemInstruction = systemInstruction,
                initialMessages = initialMessages,
              )
            runtimeExecutor.resetSession(config = config)
          } catch (e: CancellationException) {
            onRuntimeResetFailed(model)
            throw e
          } catch (e: Exception) {
            onRuntimeResetFailed(model)
            Log.e(TAG, "Failed to reset session after stop: ${e.message}", e)
            if (isCurrentTurn()) {
              setInProgress(false)
              setPreparing(false)
            }
            if (!turnStopped.get()) {
              onError(e.message ?: "Failed to reset the conversation.")
            }
            return@launch
          }
          onRuntimeResetSucceeded(model)
          if (initialMessages.isNotEmpty()) {
            if (wasStopped) {
              // The stopped turn was never persisted, so persist the in-memory history first. Runs
              // before the loading message is added so that a compaction divider does not follow
              // it.
              persistCurrentSession(model = model, taskId = currentTaskId)
            }
            compactSeededHistoryIfNeeded(
              model = model,
              taskId = currentTaskId,
              dividerIndex = turnStartIndex,
            )
          }
        }

        if (turnStopped.get() || !isCurrentTurn()) {
          return@launch
        }

        // Loading.
        addMessage(model = model, message = ChatMessageLoading(accelerator = accelerator))

        val attachments = mutableListOf<Attachment>()
        for (image in images) {
          attachments.add(Attachment.ImageBitmap(image))
        }
        for (audioMessage in audioMessages) {
          attachments.add(Attachment.AudioBytes(audioMessage.genByteArrayForWav()))
        }

        val fileAttachmentsContext =
          files.joinToString("\n\n") { file -> formatAttachedFilePrompt(file.name, file.content) }
        val finalQuery =
          when {
            fileAttachmentsContext.isNotEmpty() && normalizedInput.isNotBlank() ->
              "$normalizedInput\n\n$fileAttachmentsContext"
            fileAttachmentsContext.isNotEmpty() -> fileAttachmentsContext
            else -> normalizedInput
          }

        val enableThinking =
          allowThinking &&
            model.getBooleanConfigValue(key = ConfigKeys.ENABLE_THINKING, defaultValue = false)
        val extraContext = if (enableThinking) mapOf("enable_thinking" to "true") else emptyMap()
        val metadata =
          buildMap<String, Any> {
            put(AgentRequest.SESSION_ID, currentSessionId)
            if (extraContext.isNotEmpty()) {
              put(AgentRequest.LITERTLM_EXTRA_CONTEXT, extraContext)
            }
          }

        val request =
          AgentRequest(query = finalQuery, attachments = attachments, metadata = metadata)

        val executionContext = AgentExecutionContext()

        var firstRun = true
        val start = System.currentTimeMillis()

        // Run inference.
        try {
          runtimeExecutor.executeStream(context = executionContext, request = request).collect {
            event ->
            when (event) {
              is AgentEvent.LoopInitiated -> {}
              is AgentEvent.ToolProgress -> {
                if (turnStopped.get() || !isCurrentTurn()) {
                  return@collect
                }
                setPreparing(false)
                finalizeActiveThinkingMessage(model = model)
                val appliedPanelId =
                  applyToolProgress(
                    model = model,
                    event = event.progress,
                    completedIcon = defaultProgressPanelIcon(),
                    shouldApply = { !turnStopped.get() && isCurrentTurn() },
                  )
                if (appliedPanelId != null && turnStopped.get()) {
                  finalizeActiveProgressPanels(
                    model = model,
                    terminalStatus = ProgressPanelStatus.CANCELLED,
                    panelId = appliedPanelId,
                  )
                }
              }
              is AgentEvent.StreamToken -> {
                if (!isCurrentTurn()) {
                  return@collect
                }
                finalizeActiveProgress(ProgressPanelStatus.COMPLETED)
                if (turnStopped.get()) {
                  val unused = removeTrailingLoadingMessage(model = model)
                  return@collect
                }
                // Remove the trailing "loading" message if present.
                // This will only be done once.
                val wasLoading = removeTrailingLoadingMessage(model = model)

                val thinkingText = event.thinking
                val isThinking = !thinkingText.isNullOrEmpty()
                var currentLastMessage = getLastMessage(model = model)

                // If thinking is enabled, add a thinking message.
                if (isThinking) {
                  if (currentLastMessage?.type != ChatMessageType.THINKING) {
                    addMessage(
                      model = model,
                      message =
                        ChatMessageThinking(
                          content = "",
                          inProgress = true,
                          side = ChatSide.AGENT,
                          accelerator = accelerator,
                          hideSenderLabel =
                            currentLastMessage?.type == ChatMessageType.COLLAPSABLE_PROGRESS_PANEL,
                        ),
                    )
                  }
                  updateLastThinkingMessageContentIncrementally(
                    model = model,
                    partialContent = thinkingText,
                  )
                } else {
                  finalizeActiveThinkingMessage(model = model)
                  currentLastMessage = getLastMessage(model = model)
                  if (
                    currentLastMessage?.type != ChatMessageType.TEXT ||
                      currentLastMessage.side != ChatSide.AGENT
                  ) {
                    // Add an empty message that will receive streaming results.
                    addMessage(
                      model = model,
                      message =
                        ChatMessageText(
                          content = "",
                          side = ChatSide.AGENT,
                          accelerator = accelerator,
                          hideSenderLabel =
                            currentLastMessage?.type ==
                              ChatMessageType.COLLAPSABLE_PROGRESS_PANEL ||
                              currentLastMessage?.type == ChatMessageType.THINKING,
                        ),
                    )
                  }

                  // Incrementally update the streamed partial results.
                  val latencyMs: Long = if (event.done) System.currentTimeMillis() - start else -1
                  if (event.token.isNotEmpty() || wasLoading || event.done) {
                    updateLastTextMessageContentIncrementally(
                      model = model,
                      partialContent = event.token,
                      latencyMs = latencyMs.toFloat(),
                    )
                  }
                }

                if (firstRun) {
                  firstRun = false
                  setPreparing(false)
                  onFirstToken(model)
                }
              }
              is AgentEvent.LoopTerminated -> {
                if (isCurrentTurn()) {
                  finalizeActiveProgress(ProgressPanelStatus.COMPLETED)
                  finalizeActiveThinkingMessage(model = model)
                  setPreparing(false)
                }
                if (turnStopped.get()) {
                  if (isCurrentTurn()) {
                    setInProgress(false)
                  }
                  onDone()
                  return@collect
                }
                try {
                  persistCurrentSession(model = model, taskId = currentTaskId)
                  val isLimitReached =
                    llmSessionManager.isTokenLimitReached(currentSessionId, model)
                  when {
                    isLimitReached &&
                      isAutoCompactEnabled(currentTaskId) &&
                      Config.isContextCompactEnabled() -> {
                      executeCompactContext(
                        model = model,
                        taskId = currentTaskId,
                        triggerType = ContextCompactionTriggerType.AUTO,
                      )
                    }
                    isLimitReached -> {
                      setContextCompactionStatus(model, ContextCompactionStatus.TOKEN_LIMIT_REACHED)
                    }
                  }
                } finally {
                  if (isCurrentTurn()) {
                    setInProgress(false)
                  }
                }
                onDone()
              }
              is AgentEvent.Error -> {
                Log.e(TAG, "Error occurred while running inference: ${event.errorMessage}")
                if (isCurrentTurn()) {
                  finishTurn(
                    model = model,
                    terminalStatus = ProgressPanelStatus.FAILED,
                    turnStopped = turnStopped.get(),
                  )
                }
                if (!turnStopped.get()) {
                  onError(event.errorMessage)
                }
              }
              is AgentEvent.LoopCancelled -> {
                if (isCurrentTurn()) {
                  finishTurn(
                    model = model,
                    terminalStatus = ProgressPanelStatus.CANCELLED,
                    turnStopped = turnStopped.get(),
                  )
                }
              }
            }
          }
        } catch (e: CancellationException) {
          if (isCurrentTurn()) {
            finishTurn(
              model = model,
              terminalStatus = ProgressPanelStatus.CANCELLED,
              turnStopped = turnStopped.get(),
            )
          }
          throw e
        }
      } finally {
        if (activeTurnStoppedByModel.remove(model.name, turnStopped)) {
          finishTurn(
            model = model,
            terminalStatus = ProgressPanelStatus.FAILED,
            turnStopped = turnStopped.get(),
          )
        }
      }
    }
  }

  private fun finishTurn(model: Model, terminalStatus: ProgressPanelStatus, turnStopped: Boolean) {
    val resolvedStatus = if (turnStopped) ProgressPanelStatus.CANCELLED else terminalStatus
    finalizeActiveProgressPanels(model = model, terminalStatus = resolvedStatus)
    finalizeActiveThinkingMessage(model = model)
    val unused = removeTrailingLoadingMessage(model = model)
    if (!turnStopped && getContextCompactionStatus(model) == ContextCompactionStatus.COMPACTING) {
      setContextCompactionStatus(model, ContextCompactionStatus.IDLE)
    }
    setInProgress(false)
    setPreparing(false)
  }

  fun stopResponse(model: Model) {
    Log.d(TAG, "Stopping response for model ${model.name}...")
    activeTurnStoppedByModel[model.name]?.set(true)
    cancelCompaction()
    if (getContextCompactionStatus(model) == ContextCompactionStatus.COMPACTING) {
      setContextCompactionStatus(model, ContextCompactionStatus.IDLE)
    }
    val unused = removeTrailingLoadingMessage(model = model)
    finalizeActiveProgressPanels(model = model, terminalStatus = ProgressPanelStatus.CANCELLED)
    finalizeActiveThinkingMessage(model = model)
    sessionStoppedByModel[model.name] = true
    setInProgress(false)
    setPreparing(false)
    runtimeExecutor.interrupt()
    Log.d(TAG, "Done stopping response")
  }

  fun resetSession(
    task: Task,
    model: Model,
    systemInstruction: String? = null,
    actionChannel: SendChannel<ToolAction>? = null,
    supportImage: Boolean = false,
    supportAudio: Boolean = false,
    onDone: () -> Unit = {},
    enableConversationConstrainedDecoding: Boolean = false,
    initialMessages: List<Message> = listOf(),
    clearHistory: Boolean = true,
    clearConversationState: Boolean = clearHistory,
  ) {
    currentTaskId = task.id
    loadAutoCompact(task.id)
    sessionTransitionJob?.cancel()
    sessionTransitionJob =
      viewModelScope.launch(Dispatchers.Default) {
        executeResetSession(
          task = task,
          model = model,
          systemInstruction = systemInstruction,
          actionChannel = actionChannel,
          supportImage = supportImage,
          supportAudio = supportAudio,
          onDone = onDone,
          enableConversationConstrainedDecoding = enableConversationConstrainedDecoding,
          initialMessages = initialMessages,
          clearHistory = clearHistory,
          clearConversationState = clearConversationState,
        )
      }
  }

  /** Normalizes [input] before runtime preparation and model execution. */
  protected open suspend fun normalizeInputForRequest(model: Model, input: String): String = input

  /**
   * Hook invoked before sending [input] so subclasses can prepare conversation runtime state and
   * request a session reset before inference begins.
   */
  protected open suspend fun prepareRuntimeForRequest(model: Model, input: String): Boolean = false

  /**
   * Hook invoked when resetting the session inside [generateResponse] to resolve the effective
   * system instruction.
   */
  protected open suspend fun resolveSystemInstructionForReset(
    model: Model,
    baseSystemInstruction: String?,
  ): String? = baseSystemInstruction?.ifEmpty { null }

  /** Hook invoked when resetting the session inside [generateResponse] succeeds. */
  protected open fun onRuntimeResetSucceeded(model: Model) {}

  /** Hook invoked when resetting the session inside [generateResponse] throws or is cancelled. */
  protected open fun onRuntimeResetFailed(model: Model) {}

  /** Hook invoked when starting a new conversation or restoring a persisted session. */
  protected open fun clearConversationState(model: Model? = null) {}

  override fun onModelSwitchReset(prevModel: Model) {
    activeTurnStoppedByModel.remove(prevModel.name)?.set(true)
    sessionStoppedByModel.remove(prevModel.name)
    clearConversationState(prevModel)
  }

  /**
   * Restores subclass-owned per-conversation state when loading [session] into [model]. Defaults to
   * clearing any previous conversation state.
   */
  open fun restoreConversationState(session: ChatSessionProto, model: Model) {
    clearConversationState(model)
  }

  /** Hook providing the default [ToolAction] channel before a session reset is recorded. */
  protected open fun defaultActionChannel(model: Model): SendChannel<ToolAction>? = null

  /** Hook providing whether constrained decoding should be enabled by default before reset. */
  protected open fun defaultEnableConversationConstrainedDecoding(model: Model): Boolean = false

  /** Hook providing the completed icon for tool progress panels created by this ViewModel. */
  protected open fun defaultProgressPanelIcon(): ProgressPanelIcon = ProgressPanelIcon.CHECK

  private suspend fun executeResetSession(
    task: Task,
    model: Model,
    systemInstruction: String? = null,
    actionChannel: SendChannel<ToolAction>? = null,
    supportImage: Boolean = false,
    supportAudio: Boolean = false,
    onDone: () -> Unit = {},
    enableConversationConstrainedDecoding: Boolean = false,
    initialMessages: List<Message> = listOf(),
    clearHistory: Boolean = true,
    clearConversationState: Boolean = clearHistory,
  ) {
    setIsResettingSession(true)
    try {
      sessionResetOptionsByModel[model.name] =
        SessionResetOptions(
          taskId = task.id,
          actionChannel = actionChannel,
          supportImage = supportImage,
          supportAudio = supportAudio,
          enableConversationConstrainedDecoding = enableConversationConstrainedDecoding,
        )
      if (clearConversationState) {
        clearConversationState(model)
      }
      if (clearHistory) {
        currentSessionId = generateSessionId()
        clearAllMessages(model = model)
      }
      stopResponse(model = model)
      sessionStoppedByModel[model.name] = false

      val config =
        AgentRuntimeConfig(
          sessionId = currentSessionId,
          model = model,
          taskId = task.id,
          actionChannel = actionChannel,
          supportImage = supportImage,
          supportAudio = supportAudio,
          enableConversationConstrainedDecoding = enableConversationConstrainedDecoding,
          systemInstruction = systemInstruction,
          initialMessages = initialMessages,
        )
      runtimeExecutor.resetSession(config = config)
      if (!clearHistory && initialMessages.isNotEmpty()) {
        // The seeded history comes from the persisted session (e.g. a restored session), so it is
        // not persisted again here; that would only bump the session's timestamp.
        compactSeededHistoryIfNeeded(model = model, taskId = task.id)
      }

      setIsResettingSession(false)
      onDone()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "Failed to reset session: ${e.message}", e)
      setIsResettingSession(false)
    }
  }

  /**
   * Truncates the history that the conversation of [model] was just reset with if it no longer fits
   * the context window, appending the context compressed divider if it does.
   *
   * The reset conversation is only prefilled with its history together with the next turn, so the
   * compactor estimates the token usage from the persisted session; any history that is not
   * persisted yet must be persisted before calling this.
   */
  private suspend fun compactSeededHistoryIfNeeded(
    model: Model,
    taskId: String,
    dividerIndex: Int? = null,
  ) {
    executeCompactContext(
      model = model,
      taskId = taskId,
      triggerType = ContextCompactionTriggerType.AUTO,
      source = ContextCompactionSource.CHAT_HISTORY,
      dividerIndex = dividerIndex,
    )
  }

  /**
   * Restores a saved chat session from persistent storage into the UI state and model runtime.
   *
   * @param session The protobuf representation of the session to restore.
   * @param task The task associated with this session.
   * @param model The active model to restore into.
   * @param systemInstruction Optional system instruction prompt to apply.
   * @param supportImage Whether image input is supported.
   * @param supportAudio Whether audio input is supported.
   * @param onDone Callback invoked when restoration is complete.
   */
  open fun restoreSession(
    session: ChatSessionProto,
    task: Task,
    model: Model,
    systemInstruction: String? = null,
    supportImage: Boolean = false,
    supportAudio: Boolean = false,
    onDone: () -> Unit = {},
  ) {
    currentTaskId = task.id
    loadAutoCompact(task.id)
    sessionTransitionJob?.cancel()
    sessionTransitionJob =
      viewModelScope.launch(Dispatchers.Default) {
        setIsResettingSession(true)
        stopResponse(model = model)

        try {
          val messages = ChatMessageMapper.deserializeProtoMessages(session.messagesList)
          ensureActive()

          restoreConversationState(session = session, model = model)
          currentSessionId = session.sessionId
          setRestoredMessages(model = model, messages = messages)

          val resolvedSystemInstruction =
            resolveSystemInstructionForReset(
              model = model,
              baseSystemInstruction = systemInstruction ?: _uiSystemPrompt.value.ifEmpty { null },
            )
          val litertMessages = messages.mapNotNull { convertToLitertMessage(it) }
          executeResetSession(
            task = task,
            model = model,
            systemInstruction = resolvedSystemInstruction,
            supportImage = supportImage,
            supportAudio = supportAudio,
            initialMessages = litertMessages,
            clearHistory = false,
            onDone = onDone,
          )
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Log.e(TAG, "Failed to restore session: ${e.message}", e)
          setIsResettingSession(false)
        }
      }
  }

  /**
   * Starts a new empty chat session, resetting both UI state and model runtime.
   *
   * @param task The task associated with the new session.
   * @param model The active model for the new session.
   * @param systemInstruction Optional system instruction prompt to apply.
   * @param supportImage Whether image input is supported.
   * @param supportAudio Whether audio input is supported.
   * @param onDone Callback invoked when creation is complete.
   */
  open fun startNewSession(
    task: Task,
    model: Model,
    systemInstruction: String? = null,
    supportImage: Boolean = false,
    supportAudio: Boolean = false,
    onDone: () -> Unit = {},
  ) {
    currentTaskId = task.id
    resetSession(
      task = task,
      model = model,
      systemInstruction = systemInstruction ?: _uiSystemPrompt.value.ifEmpty { null },
      supportImage = supportImage,
      supportAudio = supportAudio,
      initialMessages = emptyList(),
      clearHistory = true,
      onDone = onDone,
    )
  }

  fun runAgain(
    model: Model,
    message: ChatMessageText,
    onError: (String) -> Unit,
    allowThinking: Boolean = false,
  ) {
    viewModelScope.launch(Dispatchers.Default) {
      // Wait for model to be initialized.
      if (model.instance == null) {
        try {
          model.awaitInitialization()
        } catch (e: Exception) {
          onError("Model initialization failed: ${e.message}")
          return@launch
        }
      }
      if (model.instance == null) {
        onError("Model not initialized.")
        return@launch
      }

      // Clone the clicked message and add it.
      addMessage(model = model, message = message.clone())

      // Run inference.
      generateResponse(
        model = model,
        input = message.content,
        onError = onError,
        allowThinking = allowThinking,
      )
    }
  }

  fun handleError(
    context: Context,
    task: Task,
    model: Model,
    modelManagerViewModel: ModelManagerViewModel,
    errorMessage: String,
  ) {
    // Remove the "loading" message.
    val unused = removeTrailingLoadingMessage(model = model)

    // Show error message.
    addMessage(model = model, message = ChatMessageError(content = errorMessage))

    // Clean up and re-initialize.
    viewModelScope.launch(Dispatchers.Default) {
      modelManagerViewModel.cleanupModel(
        context = context,
        task = task,
        model = model,
        onDone = {
          modelManagerViewModel.initializeModel(
            context = context,
            task = task,
            model = model,
            onDone = {
              // Add a warning message for re-initializing the session.
              addMessage(
                model = model,
                message = ChatMessageWarning(content = "Session re-initialized"),
              )
            },
            onError = {
              addMessage(
                model = model,
                message =
                  ChatMessageError(
                    content = "Failed to re-initialize session, please restart the app"
                  ),
              )
            },
          )
        },
      )
    }
  }
}

@HiltViewModel
open class LlmChatViewModel
@Inject
constructor(
  systemPromptRepository: SystemPromptRepository,
  @AiChatExecutor runtimeExecutor: AgentRuntimeExecutor,
  llmSessionManager: LlmSessionManager,
  dataStoreRepository: DataStoreRepository? = null,
  @IoDispatcher ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) :
LlmChatViewModelBase(systemPromptRepository, null, runtimeExecutor,
llmSessionManager, dataStoreRepository, ioDispatcher)

@HiltViewModel
class LlmAskImageViewModel
@Inject
constructor(
  systemPromptRepository: SystemPromptRepository,
  @AiChatExecutor runtimeExecutor: AgentRuntimeExecutor,
  llmSessionManager: LlmSessionManager,
  dataStoreRepository: DataStoreRepository? = null,
  @IoDispatcher ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) :
LlmChatViewModelBase(systemPromptRepository, null, runtimeExecutor,
llmSessionManager, dataStoreRepository, ioDispatcher)

@HiltViewModel
class LlmAskAudioViewModel
@Inject
constructor(
  systemPromptRepository: SystemPromptRepository,
  @AiChatExecutor runtimeExecutor: AgentRuntimeExecutor,
  llmSessionManager: LlmSessionManager,
  dataStoreRepository: DataStoreRepository? = null,
  @IoDispatcher ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) :
LlmChatViewModelBase(systemPromptRepository, null, runtimeExecutor,
llmSessionManager, dataStoreRepository, ioDispatcher)
