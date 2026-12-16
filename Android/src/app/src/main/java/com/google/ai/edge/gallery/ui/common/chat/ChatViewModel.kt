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

package com.google.ai.edge.gallery.ui.common.chat

import android.os.Bundle
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.ai.edge.gallery.GalleryEvent
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.agent.AgentRuntimeExecutor
import com.google.ai.edge.gallery.agent.sessions.ContextCompactionAlgorithm
import com.google.ai.edge.gallery.agent.sessions.ContextCompactionOutcome
import com.google.ai.edge.gallery.agent.sessions.ContextCompactionSource
import com.google.ai.edge.gallery.agent.sessions.LlmSessionManager
import com.google.ai.edge.gallery.agent.sessions.generateSessionId
import com.google.ai.edge.gallery.common.metrics.InferenceMetrics
import com.google.ai.edge.gallery.common.processLlmResponse
import com.google.ai.edge.gallery.data.Config
import com.google.ai.edge.gallery.data.DataStoreRepository
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.firebaseAnalytics
import com.google.ai.edge.gallery.proto.ChatSessionProto
import com.google.ai.edge.gallery.tools.ProgressPanelStatus
import com.google.ai.edge.gallery.tools.ToolProgressEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "AGChatViewModel"

enum class ContextCompactionStatus {
  IDLE,
  TOKEN_LIMIT_REACHED,
  COMPACTING,
}

/** Source that triggered context compaction. */
enum class ContextCompactionTriggerType(val value: String) {
  AUTO("auto"),
  MANUAL("manual"),
}

/** Source UI surface where automatic context compaction was updated. */
enum class AutoCompactionEnableSource(val value: String) {
  BANNER("banner"),
  SETTINGS("settings"),
}

/**
 * Returns the Firebase Analytics parameters of the [GalleryEvent.CONTEXT_COMPRESSION] event logged
 * when context compaction of [model] succeeds with [outcome].
 *
 * The `chat_char_count` and `compacted_char_count` parameters are only included when the
 * [ContextCompactionOutcome.sizes] are available.
 */
@VisibleForTesting
internal fun contextCompressionEventParams(
  taskId: String,
  model: Model,
  triggerType: ContextCompactionTriggerType,
  outcome: ContextCompactionOutcome,
): Bundle =
  Bundle().apply {
    putString("capability_name", taskId)
    putString("model_id", model.name)
    putString("model_version", model.downloadInfo.version)
    putString("trigger_type", triggerType.value)
    putString("compaction_algorithm", outcome.algorithm.value)
    putString("compaction_reason", outcome.source.value)
    outcome.sizes?.let { sizes ->
      putInt("chat_char_count", sizes.chatCharCount)
      putInt("compacted_char_count", sizes.compactedCharCount)
    }
  }

data class ChatUiState(
  /** Indicates whether the runtime is currently processing a message. */
  val inProgress: Boolean = false,

  /** Indicates whether the session is being reset. */
  val isResettingSession: Boolean = false,

  /**
   * Indicates whether the model is preparing (before outputting any result and after initializing).
   */
  val preparing: Boolean = false,

  /** A map of model names to lists of chat messages. */
  val messagesByModel: Map<String, MutableList<ChatMessage>> = mapOf(),

  /** A map of model names to the currently streaming chat message. */
  val streamingMessagesByModel: Map<String, ChatMessage> = mapOf(),

  /** A map of model names to their context compaction status. */
  val contextCompactionStatusByModel: Map<String, ContextCompactionStatus> = mapOf(),

  /** A map of task IDs to whether auto-compaction is enabled by default for that task. */
  val autoCompactByTask: Map<String, Boolean> = mapOf(),

  /** Whether the live inference metrics banner is visible for the current task. */
  val showLiveMetrics: Boolean = false,

  /**
   * Whether the one-time expandable discovery pill label prompting the user to try live inference
   * metrics is currently shown on the toggle button.
   */
  val showLiveMetricsPrompt: Boolean = false,

)

/**
 * ViewModel responsible for managing the chat UI state and handling chat-related operations.
 *
 * @property runtimeExecutor Optional [AgentRuntimeExecutor] to delegate inference.
 * @property llmSessionManager [LlmSessionManager] to delegate session management and persistence.
 * @property dataStoreRepository Optional [DataStoreRepository] for reading and persisting
 *   task-level settings.
 * @property ioDispatcher Coroutine dispatcher for background DataStore I/O.
 */
abstract class ChatViewModel(
  open val runtimeExecutor: AgentRuntimeExecutor? = null,
  val llmSessionManager: LlmSessionManager,
  open val dataStoreRepository: DataStoreRepository? = null,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
  /** The identifier for the current active chat session. */
  open var currentSessionId: String
    get() =
      llmSessionManager.activeSessionId
        ?: error("Cannot get currentSessionId: No active session found in LlmSessionManager")
    set(value) {
      llmSessionManager.activeSessionId = value
    }

  /** The current task ID for the session. */
  protected var currentTaskId: String = ""

  private val _uiState = MutableStateFlow(createUiState())
  val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

  /** Real-time inference metrics stream for the currently observed model. */
  open val liveMetrics: StateFlow<InferenceMetrics?> =
    MutableStateFlow<InferenceMetrics?>(null).asStateFlow()

  /**
   * Attaches [liveMetrics] observation to the given [model] across its initialization lifecycle.
   */
  open fun observeLiveMetrics(model: Model) {}

  /**
   * Synchronizes the current live metrics visibility toggle state to the active model's metrics
   * tracker.
   */
  protected open fun syncLiveMetricsVisibility(model: Model?, enabled: Boolean) {}

  internal val liveMetricsVisibilityManager by lazy {
    LiveMetricsVisibilityManager(
      uiState = _uiState,
      dataStoreRepository = dataStoreRepository,
      scope = viewModelScope,
      ioDispatcher = ioDispatcher,
      onSyncVisibility = ::syncLiveMetricsVisibility,
    )
  }

  /**
   * Loads the persisted live metrics visibility setting for [taskId] into the UI state and
   * synchronizes the active metrics tracker.
   *
   * @param taskId The identifier of the task whose setting should be loaded.
   */
  suspend fun loadLiveMetricsVisibility(taskId: String) {
    if (taskId.isNotEmpty()) {
      currentTaskId = taskId
    }
    liveMetricsVisibilityManager.loadVisibility(taskId)
  }

  /**
   * Toggles the visibility of the live inference metrics banner for [taskId], persists the
   * preference, updates the active metrics tracker, and logs the action to Firebase Analytics.
   */
  fun toggleLiveMetrics(taskId: String, model: Model) {
    if (taskId.isNotEmpty()) {
      currentTaskId = taskId
    }
    liveMetricsVisibilityManager.toggle(taskId, model)
  }

  /**
   * Shows the once-per-task expandable discovery pill label on the live metrics toggle button if
   * the user has not viewed it for [taskId] before and the live metrics banner is currently
   * collapsed.
   */
  suspend fun maybeShowLiveMetricsPrompt(taskId: String) {
    if (taskId.isNotEmpty()) {
      currentTaskId = taskId
    }
    liveMetricsVisibilityManager.maybeShowPrompt(taskId)
  }

  /** Dismisses the live metrics discovery pill prompt if currently visible. */
  fun dismissLiveMetricsPrompt() {
    liveMetricsVisibilityManager.dismissPrompt()
  }

  private var compactionJob: Job? = null

  /** Cancels any in-flight context compaction coroutine. */
  protected fun cancelCompaction() {
    compactionJob?.cancel()
    compactionJob = null
  }

  val historySessions: StateFlow<List<ChatSessionProto>> =
    llmSessionManager.chatSessions.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = emptyList(),
    )

  /**
   * Atomically transforms [model]'s message list in [_uiState]. Returning `null` from [transform]
   * leaves [_uiState] unchanged.
   */
  private inline fun updateMessages(
    model: Model,
    createIfMissing: Boolean = false,
    transform: (List<ChatMessage>) -> MutableList<ChatMessage>?,
  ) {
    val unused = tryUpdateMessages(model, createIfMissing, transform)
  }

  private inline fun tryUpdateMessages(
    model: Model,
    createIfMissing: Boolean = false,
    transform: (List<ChatMessage>) -> MutableList<ChatMessage>?,
  ): Boolean {
    var updated = false
    _uiState.update { state ->
      val currentMessages =
        state.messagesByModel[model.name]
          ?: if (createIfMissing) {
            emptyList()
          } else {
            updated = false
            return@update state
          }
      val newMessages = transform(currentMessages)
      if (newMessages == null) {
        updated = false
        return@update state
      }
      updated = true
      state.copy(messagesByModel = state.messagesByModel + (model.name to newMessages))
    }
    return updated
  }

  fun addMessage(model: Model, message: ChatMessage) {
    updateMessages(model, createIfMissing = true) { currentMessages ->
      val newMessages = currentMessages.toMutableList()
      // Remove prompt template message if it is the current last message.
      if (newMessages.isNotEmpty() && newMessages.last().type == ChatMessageType.PROMPT_TEMPLATES) {
        newMessages.removeAt(newMessages.size - 1)
      }
      newMessages.add(message)
      newMessages
    }
  }

  fun insertMessageAfter(model: Model, anchorMessage: ChatMessage, messageToAdd: ChatMessage) {
    updateMessages(model) { currentMessages ->
      val anchorIndex = currentMessages.indexOf(anchorMessage)
      if (anchorIndex == -1) {
        return@updateMessages null
      }
      currentMessages.toMutableList().apply { add(anchorIndex + 1, messageToAdd) }
    }
  }

  fun removeMessageAt(model: Model, index: Int) {
    updateMessages(model) { currentMessages ->
      if (index !in currentMessages.indices) {
        return@updateMessages null
      }
      currentMessages.toMutableList().apply { removeAt(index) }
    }
  }

  fun removeLastMessage(model: Model) {
    updateMessages(model) { currentMessages ->
      if (currentMessages.isEmpty()) {
        return@updateMessages null
      }
      currentMessages.toMutableList().apply { removeAt(lastIndex) }
    }
  }

  /**
   * Atomically removes the trailing message for [model] if it is a [ChatMessageLoading]
   * placeholder.
   *
   * @return `true` if a trailing loading message was removed, `false` otherwise.
   */
  fun removeTrailingLoadingMessage(model: Model): Boolean =
    tryUpdateMessages(model) { currentMessages ->
      if (currentMessages.lastOrNull() !is ChatMessageLoading) {
        return@tryUpdateMessages null
      }
      currentMessages.toMutableList().apply { removeAt(lastIndex) }
    }

  /**
   * Atomically marks the trailing message for [model] as no longer in progress if it is an active
   * [ChatMessageThinking].
   */
  fun finalizeActiveThinkingMessage(model: Model) {
    updateMessages(model) { currentMessages ->
      val lastMessage = currentMessages.lastOrNull() as? ChatMessageThinking
      if (lastMessage == null || !lastMessage.inProgress) {
        return@updateMessages null
      }
      currentMessages.toMutableList().apply {
        this[lastIndex] =
          ChatMessageThinking(
            content = lastMessage.content,
            inProgress = false,
            side = lastMessage.side,
            accelerator = lastMessage.accelerator,
            hideSenderLabel = lastMessage.hideSenderLabel,
          )
      }
    }
  }

  fun clearAllMessages(model: Model) {
    cancelCompaction()
    _uiState.update { state ->
      state.copy(
        messagesByModel = state.messagesByModel + (model.name to mutableListOf()),
        contextCompactionStatusByModel =
          state.contextCompactionStatusByModel + (model.name to ContextCompactionStatus.IDLE),
      )
    }
  }

  /** Hook invoked after clearing [prevModel]'s UI state during a model switch. */
  protected open fun onModelSwitchReset(prevModel: Model) {}

  /**
   * Starts a fresh chat session when switching from [prevModel] to a different [curModel].
   *
   * Rotates [currentSessionId] so subsequent turns on [curModel] persist to a separate session
   * (leaving [prevModel]'s saved history intact in persistent storage), cancels any in-flight
   * context compaction, clears [prevModel]'s in-memory UI state, and notifies subclasses via
   * [onModelSwitchReset]. No-op when [prevModel] and [curModel] share the same name.
   */
  open fun resetStateForModelSwitch(prevModel: Model, curModel: Model) {
    if (prevModel.name == curModel.name) {
      return
    }
    cancelCompaction()
    currentSessionId = generateSessionId()
    _uiState.update { state ->
      state.copy(
        messagesByModel = state.messagesByModel - prevModel.name,
        streamingMessagesByModel = state.streamingMessagesByModel - prevModel.name,
        contextCompactionStatusByModel = state.contextCompactionStatusByModel - prevModel.name,
      )
    }
    onModelSwitchReset(prevModel)
  }

  /**
   * Updates whether automatic context compaction is enabled for the given [taskId] in both
   * [DataStoreRepository] and the UI state.
   *
   * When [compactIfLimitReached] is `true`, transitioning [enabled] from `false` to `true` will
   * also trigger automatic context compaction if [model] is provided, idle, and the active session
   * has reached its token limit.
   *
   * @param taskId The identifier of the task for which to update the auto-compaction setting.
   * @param enabled Whether automatic context compaction should be enabled.
   * @param model Optional active [Model] to evaluate and compact if the token limit is reached.
   * @param compactIfLimitReached Whether to immediately trigger compaction if the token limit is
   *   already reached when enabling auto-compaction.
   * @param source The [AutoCompactionEnableSource] indicating where the setting was updated.
   */
  fun setAutoCompact(
    taskId: String,
    enabled: Boolean,
    model: Model? = null,
    compactIfLimitReached: Boolean = false,
    source: AutoCompactionEnableSource = AutoCompactionEnableSource.SETTINGS,
  ) {
    val wasEnabled = isAutoCompactEnabled(taskId)
    dataStoreRepository?.saveAutoContextCompact(taskId, enabled)
    _uiState.update { state ->
      state.copy(autoCompactByTask = state.autoCompactByTask + (taskId to enabled))
    }
    if (!wasEnabled && enabled && model != null) {
      Log.d(
        TAG,
        "Analytics: auto_compaction_enable, capability_name=$taskId, model_id=${model.name}, model_version=${model.downloadInfo.version}, entry_point=${source.value}",
      )
      firebaseAnalytics?.logEvent(
        GalleryEvent.AUTO_COMPACTION_ENABLE.id,
        Bundle().apply {
          putString("capability_name", taskId)
          putString("model_id", model.name)
          putString("model_version", model.downloadInfo.version)
          putString("entry_point", source.value)
        },
      )
    }
    if (
      !wasEnabled &&
        enabled &&
        compactIfLimitReached &&
        model != null &&
        !model.initializing &&
        !_uiState.value.inProgress &&
        !_uiState.value.isResettingSession &&
        getContextCompactionStatus(model) != ContextCompactionStatus.COMPACTING
    ) {
      val sessionId = llmSessionManager.activeSessionId
      if (sessionId != null && llmSessionManager.isTokenLimitReached(sessionId, model)) {
        compactContext(
          model = model,
          taskId = taskId,
          triggerType = ContextCompactionTriggerType.AUTO,
        )
      }
    }
  }

  /**
   * Asynchronously loads the persisted automatic context compaction setting for [taskId] into the
   * UI state if not already cached.
   *
   * @param taskId The identifier of the task whose setting should be loaded.
   */
  fun loadAutoCompact(taskId: String) {
    if (taskId.isEmpty()) {
      return
    }
    currentTaskId = taskId
    if (_uiState.value.autoCompactByTask.containsKey(taskId)) {
      return
    }
    val repo = dataStoreRepository ?: return
    viewModelScope.launch(Dispatchers.IO) {
      if (_uiState.value.autoCompactByTask.containsKey(taskId)) {
        return@launch
      }
      val enabled = repo.readAutoContextCompact(taskId)
      _uiState.update { state ->
        if (state.autoCompactByTask.containsKey(taskId)) {
          state
        } else {
          state.copy(autoCompactByTask = state.autoCompactByTask + (taskId to enabled))
        }
      }
    }
  }

  /**
   * Returns whether automatic context compaction is enabled for the given [taskId].
   *
   * Checks the UI state cache first; if absent, reads the persisted setting from
   * [DataStoreRepository] (`false` by default) and caches it in the UI state.
   *
   * @param taskId The identifier of the task to check.
   * @return `true` if automatic context compaction is enabled for [taskId], `false` otherwise.
   */
  fun isAutoCompactEnabled(taskId: String): Boolean {
    _uiState.value.autoCompactByTask[taskId]?.let {
      return it
    }
    val repo = dataStoreRepository ?: return false
    val enabled = repo.readAutoContextCompact(taskId)
    _uiState.update { state ->
      if (state.autoCompactByTask.containsKey(taskId)) {
        state
      } else {
        state.copy(autoCompactByTask = state.autoCompactByTask + (taskId to enabled))
      }
    }
    return _uiState.value.autoCompactByTask[taskId] ?: enabled
  }

  /**
   * Updates the [ContextCompactionStatus] for the given [model] in the UI state.
   *
   * @param model The model whose compaction status is being updated.
   * @param status The new [ContextCompactionStatus] to set.
   */
  fun setContextCompactionStatus(model: Model, status: ContextCompactionStatus) {
    _uiState.update { state ->
      state.copy(
        contextCompactionStatusByModel =
          state.contextCompactionStatusByModel + (model.name to status)
      )
    }
  }

  /**
   * Returns the current [ContextCompactionStatus] for the given [model], defaulting to
   * [ContextCompactionStatus.IDLE] if no status has been recorded.
   *
   * @param model The model whose compaction status to retrieve.
   * @return The current [ContextCompactionStatus] for [model].
   */
  fun getContextCompactionStatus(model: Model): ContextCompactionStatus {
    return _uiState.value.contextCompactionStatusByModel[model.name] ?: ContextCompactionStatus.IDLE
  }

  /**
   * Triggers context compaction for the active chat session on the given [model].
   *
   * Updates the model's [ContextCompactionStatus] in the UI state while compaction runs
   * asynchronously, logs analytics when compaction succeeds, and invokes [onSuccess] or [onError]
   * based on the outcome.
   *
   * @param model The model whose session context should be compacted.
   * @param taskId The identifier of the task or capability associated with the chat session.
   * @param triggerType The [ContextCompactionTriggerType] indicating what initiated compaction.
   * @param source The [ContextCompactionSource] describing why compaction was triggered.
   * @param onSuccess Callback invoked when context compaction completes and compacts the session.
   * @param onError Callback invoked if context compaction fails.
   */
  open fun compactContext(
    model: Model,
    taskId: String = "",
    triggerType: ContextCompactionTriggerType =
      if (isAutoCompactEnabled(taskId)) {
        ContextCompactionTriggerType.AUTO
      } else {
        ContextCompactionTriggerType.MANUAL
      },
    source: ContextCompactionSource = ContextCompactionSource.TOKEN_LIMIT,
    onSuccess: () -> Unit = {},
    onError: () -> Unit = {},
  ) {
    val unused =
      startCompactionJob(
        model = model,
        taskId = taskId,
        triggerType = triggerType,
        source = source,
        onSuccess = onSuccess,
        onError = onError,
      )
  }

  /**
   * Suspends while executing context compaction for the active chat session on the given [model].
   *
   * Launches compaction in a dedicated [compactionJob] so that calling [cancelCompaction] cancels
   * only the compaction work and not the caller's coroutine (e.g., an active generation loop).
   */
  protected open suspend fun executeCompactContext(
    model: Model,
    taskId: String = "",
    triggerType: ContextCompactionTriggerType =
      if (isAutoCompactEnabled(taskId)) {
        ContextCompactionTriggerType.AUTO
      } else {
        ContextCompactionTriggerType.MANUAL
      },
    source: ContextCompactionSource = ContextCompactionSource.TOKEN_LIMIT,
    dividerIndex: Int? = null,
    onSuccess: () -> Unit = {},
    onError: () -> Unit = {},
  ) {
    val job =
      startCompactionJob(
        model = model,
        taskId = taskId,
        triggerType = triggerType,
        source = source,
        dividerIndex = dividerIndex,
        onSuccess = onSuccess,
        onError = onError,
      ) ?: return
    try {
      job.join()
    } catch (e: CancellationException) {
      job.cancel()
      throw e
    }
  }

  private fun startCompactionJob(
    model: Model,
    taskId: String,
    triggerType: ContextCompactionTriggerType,
    source: ContextCompactionSource,
    dividerIndex: Int? = null,
    onSuccess: () -> Unit,
    onError: () -> Unit,
  ): Job? {
    if (!Config.isContextCompactEnabled()) {
      return null
    }
    cancelCompaction()
    val job = viewModelScope.launch {
      runCompaction(
        model = model,
        taskId = taskId,
        triggerType = triggerType,
        source = source,
        dividerIndex = dividerIndex,
        onSuccess = onSuccess,
        onError = onError,
      )
    }
    compactionJob = job
    return job
  }

  private suspend fun runCompaction(
    model: Model,
    taskId: String,
    triggerType: ContextCompactionTriggerType,
    source: ContextCompactionSource,
    dividerIndex: Int? = null,
    onSuccess: () -> Unit,
    onError: () -> Unit,
  ) {
    var compactionStarted = false
    // Shows the compaction progress once compaction actually begins, so that checks that end up
    // not compacting anything (e.g. right after a session is restored) leave the UI untouched.
    val onCompactionStart = {
      if (!compactionStarted) {
        compactionStarted = true
        setContextCompactionStatus(model, ContextCompactionStatus.COMPACTING)
      }
    }
    var compactionFailed = false
    val thisJob = compactionJob
    var sessionId: String? = null
    try {
      val resolvedSessionId = currentSessionId.also { sessionId = it }
      // Automatic compaction after a turn, the manual "Compress & Continue" banner action, and
      // truncation after a session load all compact only once a token threshold is reached.
      val outcome =
        llmSessionManager.compactContextWithOutcome(
          sessionId = resolvedSessionId,
          model = model,
          onCompactionStart = onCompactionStart,
          onCompactionFailed = { compactionFailed = true },
          force = false,
          source = source,
        )
      if (outcome != null) {
        Log.d(
          TAG,
          "Context compacted for session $resolvedSessionId on model ${model.name} (algorithm=${outcome.algorithm.value}, source=${outcome.source.value})",
        )
        Log.d(
          TAG,
          "Analytics: context_compression, capability_name=$taskId, model_id=${model.name}, model_version=${model.downloadInfo.version}, trigger_type=${triggerType.value}, compaction_algorithm=${outcome.algorithm.value}, compaction_reason=${outcome.source.value}, chat_char_count=${outcome.sizes?.chatCharCount}, compacted_char_count=${outcome.sizes?.compactedCharCount}",
        )
        firebaseAnalytics?.logEvent(
          GalleryEvent.CONTEXT_COMPRESSION.id,
          contextCompressionEventParams(
            taskId = taskId,
            model = model,
            triggerType = triggerType,
            outcome = outcome,
          ),
        )
        insertContextCompactedDivider(
          model = model,
          index = dividerIndex,
          algorithm = outcome.algorithm,
        )
        setContextCompactionStatus(model, ContextCompactionStatus.IDLE)
        onSuccess()
      } else if (compactionFailed) {
        Log.w(
          TAG,
          "Context compaction failed for session $resolvedSessionId on model ${model.name}",
        )
        setContextCompactionStatus(model, ContextCompactionStatus.IDLE)
        onError()
      } else {
        Log.d(
          TAG,
          "Context compaction did not occur for session $resolvedSessionId on model ${model.name}",
        )
        setContextCompactionStatus(model, ContextCompactionStatus.IDLE)
      }
    } catch (e: CancellationException) {
      if (getContextCompactionStatus(model) == ContextCompactionStatus.COMPACTING) {
        setContextCompactionStatus(model, ContextCompactionStatus.IDLE)
      }
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "Failed to compact context for session $sessionId", e)
      setContextCompactionStatus(model, ContextCompactionStatus.IDLE)
      onError()
    } finally {
      if (compactionJob === thisJob) {
        compactionJob = null
      }
    }
  }

  /**
   * Returns optional per-session enabled skill names to persist when saving the current session for
   * [model], or `null` for tasks or models that do not track per-session skills.
   */
  protected open suspend fun sessionEnabledSkillNames(model: Model? = null): List<String>? = null

  /**
   * Snapshots and persists the current in-memory messages for [model] to the active session history
   * if non-empty.
   */
  protected suspend fun persistCurrentSession(
    model: Model,
    taskId: String,
    sessionId: String = currentSessionId,
  ) {
    val currentMessages = _uiState.value.messagesByModel[model.name]?.toList().orEmpty()
    if (currentMessages.isNotEmpty()) {
      try {
        val enabledSkillNames = sessionEnabledSkillNames(model)
        val protoMessages =
          ChatMessageMapper.serializeMessages(currentMessages, sessionId, llmSessionManager)
        llmSessionManager.saveSessionHistory(
          sessionId = sessionId,
          messages = protoMessages,
          originalModel = model.name,
          taskId = taskId,
          enabledSkillNames = enabledSkillNames,
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.w(TAG, "Failed to persist session history for session $sessionId", e)
      }
    }
  }

  private fun insertContextCompactedDivider(
    model: Model,
    index: Int?,
    algorithm: ContextCompactionAlgorithm,
  ) {
    val divider =
      ChatMessageDivider(
        textResId = R.string.context_compressed_success,
        compactionAlgorithm = algorithm,
      )
    if (index == null) {
      addMessage(model = model, message = divider)
      return
    }
    updateMessages(model, createIfMissing = true) { currentMessages ->
      val newMessages = currentMessages.toMutableList()
      newMessages.add(index.coerceIn(0, newMessages.size), divider)
      newMessages
    }
  }

  /**
   * Sets the restored messages for a model atomically in the UI state.
   *
   * @param model The model associated with the messages.
   * @param messages The list of restored domain messages.
   */
  fun setRestoredMessages(model: Model, messages: List<ChatMessage>) {
    _uiState.update { state ->
      state.copy(
        messagesByModel = state.messagesByModel + (model.name to messages.toMutableList()),
      )
    }
  }

  fun getLastMessage(model: Model): ChatMessage? {
    return (_uiState.value.messagesByModel[model.name] ?: listOf()).lastOrNull()
  }

  fun getLastMessageWithType(model: Model, type: ChatMessageType): ChatMessage? {
    return (_uiState.value.messagesByModel[model.name] ?: listOf()).lastOrNull { it.type == type }
  }

  fun getLastMessageWithTypeAndSide(
    model: Model,
    type: ChatMessageType,
    side: ChatSide,
  ): ChatMessage? {
    return (_uiState.value.messagesByModel[model.name] ?: listOf()).lastOrNull {
      it.type == type && it.side == side
    }
  }

  fun updateLastThinkingMessageContentIncrementally(model: Model, partialContent: String) {
    updateMessages(model) { currentMessages ->
      val lastMessage =
        currentMessages.lastOrNull() as? ChatMessageThinking ?: return@updateMessages null
      val newContent = processLlmResponse(response = "${lastMessage.content}${partialContent}")
      val newLastMessage =
        ChatMessageThinking(
          content = newContent,
          inProgress = lastMessage.inProgress,
          side = lastMessage.side,
          hideSenderLabel = lastMessage.hideSenderLabel,
          accelerator = lastMessage.accelerator,
        )
      currentMessages.toMutableList().apply { this[lastIndex] = newLastMessage }
    }
  }

  fun updateLastTextMessageContentIncrementally(
    model: Model,
    partialContent: String,
    latencyMs: Float,
  ) {
    updateMessages(model) { currentMessages ->
      val lastMessage =
        currentMessages.lastOrNull() as? ChatMessageText ?: return@updateMessages null
      val newContent = processLlmResponse(response = "${lastMessage.content}${partialContent}")
      val newLastMessage =
        ChatMessageText(
          content = newContent,
          side = lastMessage.side,
          latencyMs = latencyMs,
          accelerator = lastMessage.accelerator,
          hideSenderLabel = lastMessage.hideSenderLabel,
          id = lastMessage.id,
        )
      currentMessages.toMutableList().apply { this[lastIndex] = newLastMessage }
    }
  }

  fun updateLastTextMessageLlmBenchmarkResult(
    model: Model,
    llmBenchmarkResult: ChatMessageBenchmarkLlmResult,
  ) {
    updateMessages(model) { currentMessages ->
      val lastMessage =
        currentMessages.lastOrNull() as? ChatMessageText ?: return@updateMessages null
      val updatedMessage =
        lastMessage.clone().apply { this.llmBenchmarkResult = llmBenchmarkResult }
      currentMessages.toMutableList().apply { this[lastIndex] = updatedMessage }
    }
  }

  fun replaceLastMessage(model: Model, message: ChatMessage, type: ChatMessageType) {
    updateMessages(model) { currentMessages ->
      val index = currentMessages.indexOfLast { it.type == type }
      if (index < 0) {
        return@updateMessages null
      }
      currentMessages.toMutableList().apply { this[index] = message }
    }
  }

  fun replaceMessage(model: Model, index: Int, message: ChatMessage) {
    updateMessages(model) { currentMessages ->
      if (index !in currentMessages.indices) {
        return@updateMessages null
      }
      currentMessages.toMutableList().apply { this[index] = message }
    }
  }

  fun updateStreamingMessage(model: Model, message: ChatMessage) {
    _uiState.update { state ->
      state.copy(
        streamingMessagesByModel = state.streamingMessagesByModel + (model.name to message)
      )
    }
  }

  /**
   * Applies a structured [ToolProgressEvent] to [model]'s message list atomically.
   *
   * Replaces a trailing [ChatMessageLoading] placeholder, merges into the trailing
   * [ChatMessageCollapsableProgressPanel] only when it is still [ProgressPanelStatus.IN_PROGRESS],
   * and appends a new panel otherwise so intervening thinking/text bubbles or finalized panels keep
   * exact multi-step chronology.
   */
  fun applyToolProgress(
    model: Model,
    event: ToolProgressEvent,
    completedIcon: ProgressPanelIcon = ProgressPanelIcon.CHECK,
    shouldApply: () -> Boolean = { true },
  ): String? {
    val accelerator = model.currentAccelerator?.name ?: ""
    var appliedPanelId: String? = null
    updateMessages(model, createIfMissing = true) { currentMessages ->
      if (!shouldApply()) {
        appliedPanelId = null
        return@updateMessages null
      }
      val newMessages = currentMessages.toMutableList()

      if (newMessages.lastOrNull() is ChatMessageLoading) {
        newMessages.removeAt(newMessages.size - 1)
      }

      val trailingPanel = newMessages.lastOrNull() as? ChatMessageCollapsableProgressPanel
      if (trailingPanel != null && trailingPanel.status == ProgressPanelStatus.IN_PROGRESS) {
        val updatedPanel = trailingPanel.withProgress(event = event, accelerator = accelerator)
        appliedPanelId = updatedPanel.id
        newMessages[newMessages.size - 1] = updatedPanel
      } else {
        val hideSenderLabel = newMessages.lastOrNull()?.side == ChatSide.AGENT
        val newPanel =
          ChatMessageCollapsableProgressPanel.fromToolProgress(
            event = event,
            accelerator = accelerator,
            completedIcon = completedIcon,
            hideSenderLabel = hideSenderLabel,
          )
        appliedPanelId = newPanel.id
        newMessages.add(newPanel)
      }

      newMessages
    }
    return appliedPanelId
  }

  /**
   * Transitions any active ([ProgressPanelStatus.IN_PROGRESS])
   * [ChatMessageCollapsableProgressPanel] for [model] (or only the panel matching [panelId] when
   * specified) to [terminalStatus], applying its pre-declared terminal title.
   *
   * Already-finalized panels are left untouched.
   */
  fun finalizeActiveProgressPanels(
    model: Model,
    terminalStatus: ProgressPanelStatus,
    panelId: String? = null,
  ) {
    require(terminalStatus != ProgressPanelStatus.IN_PROGRESS) {
      "terminalStatus must be a terminal ProgressPanelStatus"
    }
    updateMessages(model) { currentMessages ->
      if (
        currentMessages.none {
          it is ChatMessageCollapsableProgressPanel &&
            it.inProgress &&
            (panelId == null || it.id == panelId)
        }
      ) {
        return@updateMessages null
      }
      currentMessages
        .map { message ->
          if (
            message is ChatMessageCollapsableProgressPanel &&
              message.inProgress &&
              (panelId == null || message.id == panelId)
          ) {
            message.finalized(terminalStatus)
          } else {
            message
          }
        }
        .toMutableList()
    }
  }

  fun addLogMessageToLastCollapsableProgressPanel(model: Model, logMessage: LogMessage) {
    updateMessages(model) { currentMessages ->
      val lastCollapsableIndex = currentMessages.indexOfLast {
        it is ChatMessageCollapsableProgressPanel
      }
      if (lastCollapsableIndex == -1) {
        return@updateMessages null
      }
      val lastMessage = currentMessages[lastCollapsableIndex] as ChatMessageCollapsableProgressPanel
      currentMessages.toMutableList().apply {
        this[lastCollapsableIndex] = lastMessage.withLogMessage(logMessage)
      }
    }
  }

  fun setInProgress(inProgress: Boolean) {
    _uiState.update { it.copy(inProgress = inProgress) }
  }

  fun setIsResettingSession(isResettingSession: Boolean) {
    _uiState.update { it.copy(isResettingSession = isResettingSession) }
  }

  fun setPreparing(preparing: Boolean) {
    _uiState.update { it.copy(preparing = preparing) }
  }

  fun addConfigChangedMessage(
    oldConfigValues: Map<String, Any>,
    newConfigValues: Map<String, Any>,
    model: Model,
  ) {
    Log.d(TAG, "Adding config changed message. Old: ${oldConfigValues}, new: $newConfigValues")
    val message =
      ChatMessageConfigValuesChange(
        model = model,
        oldValues = oldConfigValues,
        newValues = newConfigValues,
      )
    addMessage(message = message, model = model)
  }

  fun getMessageIndex(model: Model, message: ChatMessage): Int {
    return (_uiState.value.messagesByModel[model.name] ?: listOf()).indexOf(message)
  }

  private fun createUiState(): ChatUiState {
    return ChatUiState()
  }

  /**
   * Saves the current chat session to the data store.
   *
   * Extracts the first text message to use as the title, converts message models to protos, and
   * updates the persistent storage.
   *
   * @param sessionId Unique identifier for the session.
   * @param messages List of messages to save.
   * @param originalModel The model active when the session was created.
   * @param taskId The task associated with this session.
   * @param enabledSkillNames Optional per-session enabled skill names snapshot; when `null`,
   *   defaults to [sessionEnabledSkillNames].
   */
  fun saveSession(
    sessionId: String,
    messages: List<ChatMessage>,
    originalModel: String,
    taskId: String,
    enabledSkillNames: List<String>? = null,
  ) {
    val messagesSnapshot = messages.toList()
    viewModelScope.launch(Dispatchers.IO) {
      val protoMessages =
        ChatMessageMapper.serializeMessages(messagesSnapshot, sessionId, llmSessionManager)
      val resolvedEnabledSkillNames = enabledSkillNames ?: sessionEnabledSkillNames()
      llmSessionManager.saveSessionHistory(
        sessionId = sessionId,
        messages = protoMessages,
        originalModel = originalModel,
        taskId = taskId,
        enabledSkillNames = resolvedEnabledSkillNames,
      )
    }
  }

  /**
   * Deletes a chat session from persistent storage by its ID.
   *
   * @param sessionId The ID of the session to delete.
   */
  fun deleteSession(sessionId: String) {
    viewModelScope.launch(Dispatchers.IO) { llmSessionManager.deleteSession(sessionId) }
  }

  /** Clears all saved chat sessions from persistent storage. */
  fun clearAllSessions() {
    viewModelScope.launch(Dispatchers.IO) { llmSessionManager.clearAllSessions() }
  }
}
