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

package com.google.ai.edge.gallery.runtime.aicore

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import com.google.ai.edge.gallery.common.cleanUpMediapipeTaskErrorMessage
import com.google.ai.edge.gallery.data.AICoreModelPreference
import com.google.ai.edge.gallery.data.AICoreModelReleaseStage
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.DEFAULT_MAX_OUTPUT_TOKEN
import com.google.ai.edge.gallery.data.DEFAULT_TEMPERATURE
import com.google.ai.edge.gallery.data.DEFAULT_TOPK
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.markInitializationFailed
import com.google.ai.edge.gallery.data.markInitializationStarted
import com.google.ai.edge.gallery.data.markInitialized
import com.google.ai.edge.gallery.data.resetInitialization
import com.google.ai.edge.gallery.runtime.CleanUpListener
import com.google.ai.edge.gallery.runtime.EXTRA_CONTEXT_MAX_OUTPUT_TOKENS
import com.google.ai.edge.gallery.runtime.EXTRA_CONTEXT_MULTI_TURN_VISION_SESSION
import com.google.ai.edge.gallery.runtime.LlmModelHelper
import com.google.ai.edge.gallery.runtime.ResultListener
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.Role
import com.google.ai.edge.litertlm.ToolProvider
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.SystemInstruction
import com.google.mlkit.genai.prompt.content
import com.google.mlkit.genai.prompt.generateTypedContentRequest
import com.google.mlkit.genai.prompt.generationConfig
import com.google.mlkit.genai.prompt.modelConfig
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "AICoreModelHelper"

/** Implemented by `@Generable` schema classes to serialize their decoded result as JSON. */
fun interface AICoreGenerableResponse {
  fun toJsonString(): String
}

const val EXTRA_CONTEXT_AICORE_GENERABLE_CLASS = "aicore_generable_class"
const val EXTRA_CONTEXT_EPHEMERAL_INFERENCE = "aicore_ephemeral_inference"

data class AICoreChatMessage(val isUser: Boolean, val text: String)

data class AICoreModelInstance(
  val generativeModel: GenerativeModel,
  val chatHistory: MutableList<AICoreChatMessage> = CopyOnWriteArrayList(),
  @Volatile var inferenceJob: Job? = null,
  // The task's system prompt. It is sent with every non-ephemeral request because the ML Kit API is
  // stateless, so nothing persists between turns unless the app re-sends it.
  @Volatile var systemInstructionText: String? = null,
  // Private copies of the images attached to the latest image-bearing turn of a multi-turn vision
  // session. Re-sent with later text-only turns because the ML Kit API is stateless.
  @Volatile var activeSessionImages: List<Bitmap> = emptyList(),
  // Whether the last runInference call opted in with EXTRA_CONTEXT_MULTI_TURN_VISION_SESSION,
  // which keeps the latest images attached to follow-up text-only turns.
  @Volatile var multiTurnVisionSession: Boolean = false,
  val fallbackScope: CoroutineScope =
    CoroutineScope(SupervisorJob() + AICoreModelHelper.defaultDispatcher),
)

object AICoreModelHelper : LlmModelHelper {

  private val cleanUpListeners = ConcurrentHashMap<String, CleanUpListener>()
  private val initJobs = ConcurrentHashMap<String, Job>()
  private val downloadJobs = ConcurrentHashMap<String, Job>()

  internal var defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
  internal var generativeModelProvider: (Model) -> GenerativeModel = ::getGenerativeModel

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
    val scope = coroutineScope ?: CoroutineScope(defaultDispatcher + SupervisorJob())
    val systemInstructionText = systemInstruction?.toString()?.takeIf { it.isNotBlank() }
    initJobs.remove(model.name)?.cancel()
    model.markInitializationStarted()
    val createdInstanceRef = AtomicReference<AICoreModelInstance?>(null)
    val job =
      scope.launch(start = CoroutineStart.LAZY) {
        val currentJob = coroutineContext[Job]
        try {
          val result =
            initializeModelInstance(
              context = context,
              model = model,
              initialMessages = initialMessages,
              systemInstructionText = systemInstructionText,
              onProgress = { progress -> Log.d(TAG, "Model '${model.name}': $progress") },
              onInstanceAssigned = { createdInstanceRef.set(it) },
            )
          currentCoroutineContext().ensureActive()
          if (currentJob != null) {
            initJobs.remove(model.name, currentJob)
          }
          when (result) {
            InitResult.Success -> onDone("")
            is InitResult.Failure -> onDone(result.error)
          }
        } catch (e: CancellationException) {
          Log.i(TAG, "Initialization was cancelled for model '${model.name}'.")
          rollbackFailedInitialization(
            model = model,
            trackedJob = currentJob,
            createdInstance = createdInstanceRef.get(),
            failure = null,
          )
          throw e
        } catch (t: Throwable) {
          rollbackFailedInitialization(
            model = model,
            trackedJob = currentJob,
            createdInstance = createdInstanceRef.get(),
            failure = t,
          )
          throw t
        } finally {
          if (currentJob != null) {
            initJobs.remove(model.name, currentJob)
          }
        }
      }
    initJobs[model.name] = job
    job.invokeOnCompletion { cause ->
      val ownedEntry = initJobs.remove(model.name, job)
      if (
        cause is CancellationException &&
          ownedEntry &&
          model.initStatusFlow.value is Model.InitializationStatus.Initializing
      ) {
        model.resetInitialization()
      }
    }
    job.start()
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
    currentCoroutineContext().ensureActive()
    val existingInstance = model.instance as? AICoreModelInstance
    if (existingInstance != null) {
      Log.d(
        TAG,
        "Model '${model.name}' already loaded in AICoreModelHelper; resetting conversation.",
      )
      return try {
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
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Failed to reset conversation for model '${model.name}'", e)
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
    val systemInstructionText = systemInstruction?.toString()?.takeIf { it.isNotBlank() }
    initJobs.remove(model.name)?.cancel()
    model.markInitializationStarted()
    // Run as a tracked child so that cleanUp() can cancel an in-flight load. Catching outside
    // coroutineScope guarantees `job` is joined before we inspect or tear down any instance it may
    // have committed right as cancellation arrived.
    val createdInstanceRef = AtomicReference<AICoreModelInstance?>(null)
    var trackedJob: Job? = null
    val result =
      try {
        coroutineScope {
          val job =
            async(defaultDispatcher, start = CoroutineStart.LAZY) {
              initializeModelInstance(
                context = context,
                model = model,
                initialMessages = initialMessages,
                systemInstructionText = systemInstructionText,
                onProgress = onProgress,
                onInstanceAssigned = { createdInstanceRef.set(it) },
              )
            }
          trackedJob = job
          initJobs[model.name] = job
          job.start()
          job.await()
        }
      } catch (e: CancellationException) {
        rollbackFailedInitialization(
          model = model,
          trackedJob = trackedJob,
          createdInstance = createdInstanceRef.get(),
          failure = null,
        )
        throw e
      } catch (t: Throwable) {
        rollbackFailedInitialization(
          model = model,
          trackedJob = trackedJob,
          createdInstance = createdInstanceRef.get(),
          failure = t,
        )
        throw t
      } finally {
        trackedJob?.let { initJobs.remove(model.name, it) }
      }
    return when (result) {
      InitResult.Success -> null
      is InitResult.Failure -> result.error
    }
  }

  /**
   * Tears down any instance assigned by a cancelled or failed initialization and resets or fails
   * [model]'s initialization status when this attempt still owns the active instance or `initJobs`
   * entry. Pass `failure = null` for cancellation (resets to `Idle`), or the thrown [Throwable] to
   * mark initialization failed.
   */
  private suspend fun rollbackFailedInitialization(
    model: Model,
    trackedJob: Job?,
    createdInstance: AICoreModelInstance?,
    failure: Throwable?,
  ) {
    val ownedEntry = trackedJob == null || initJobs.remove(model.name, trackedJob)
    fun updateModelStatus() {
      if (failure == null) {
        model.resetInitialization()
      } else {
        model.markInitializationFailed(failure)
      }
    }
    when {
      createdInstance != null -> {
        withContext(NonCancellable) {
          try {
            tearDownInstance(createdInstance)
          } finally {
            if (model.instance === createdInstance) {
              updateModelStatus()
            }
          }
        }
      }
      ownedEntry && model.initStatusFlow.value is Model.InitializationStatus.Initializing -> {
        updateModelStatus()
      }
    }
  }

  /** Final result of [initializeModelInstance]. */
  private sealed interface InitResult {
    /** [Model.instance] was set. */
    data object Success : InitResult

    data class Failure(val error: String) : InitResult
  }

  /**
   * Checks AICore availability for [model], downloading it if needed, and sets [Model.instance] on
   * success. The generative model is closed unless it ends up owned by [Model.instance], including
   * when cancelled.
   *
   * @param onProgress invoked with download progress updates.
   * @throws CancellationException if cancelled.
   */
  private suspend fun initializeModelInstance(
    context: Context,
    model: Model,
    initialMessages: List<Message>,
    systemInstructionText: String?,
    onProgress: (String) -> Unit,
    onInstanceAssigned: (AICoreModelInstance) -> Unit = {},
  ): InitResult {
    val generativeModel = generativeModelProvider(model)
    var assignedToModelInstance = false
    suspend fun assignModelInstance() {
      generativeModel.warmup()
      updateTokenLimit(model, generativeModel)
      currentCoroutineContext().ensureActive()
      val newInstance =
        createModelInstance(
          generativeModel = generativeModel,
          initialMessages = initialMessages,
          systemInstructionText = systemInstructionText,
        )
      model.markInitialized(newInstance)
      onInstanceAssigned(newInstance)
      assignedToModelInstance = true
    }

    val result =
      try {
        val status = generativeModel.checkStatus()
        when (status) {
          FeatureStatus.AVAILABLE -> {
            assignModelInstance()
            InitResult.Success
          }
          FeatureStatus.DOWNLOADABLE,
          FeatureStatus.DOWNLOADING -> {
            val finalStatus =
              generativeModel
                .download()
                .onEach { downloadStatus ->
                  when (downloadStatus) {
                    is DownloadStatus.DownloadStarted ->
                      onProgress("Downloading (${downloadStatus.bytesToDownload} bytes)")
                    is DownloadStatus.DownloadProgress ->
                      onProgress("Downloading (${downloadStatus.totalBytesDownloaded} bytes)")
                    else -> {}
                  }
                }
                .firstOrNull {
                  it is DownloadStatus.DownloadFailed || it is DownloadStatus.DownloadCompleted
                }
            when (finalStatus) {
              is DownloadStatus.DownloadCompleted -> {
                assignModelInstance()
                InitResult.Success
              }
              is DownloadStatus.DownloadFailed ->
                InitResult.Failure("Download failed: ${finalStatus.e.message}")
              else -> InitResult.Failure("Download of '${model.name}' ended without completing.")
            }
          }
          FeatureStatus.UNAVAILABLE -> {
            logAICoreAccessDetails(context)
            InitResult.Failure("Feature is unavailable on this device.")
          }
          else -> InitResult.Failure("Unknown feature status: $status")
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Initialization failed", e)
        InitResult.Failure(cleanUpMediapipeTaskErrorMessage(e.message ?: "Unknown error"))
      } finally {
        if (!assignedToModelInstance) {
          generativeModel.close()
        }
      }
    if (result is InitResult.Failure) {
      model.markInitializationFailed(result.error)
    }
    return result
  }

  private fun createModelInstance(
    generativeModel: GenerativeModel,
    initialMessages: List<Message>,
    systemInstructionText: String?,
  ): AICoreModelInstance =
    AICoreModelInstance(
      generativeModel = generativeModel,
      chatHistory =
        CopyOnWriteArrayList(
          initialMessages.map { msg ->
            AICoreChatMessage(isUser = (msg.role == Role.USER), text = msg.contents.toString())
          }
        ),
      systemInstructionText = systemInstructionText,
    )

  fun downloadModel(
    context: Context,
    coroutineScope: CoroutineScope? = null,
    model: Model,
    onProgress: (Long, Long) -> Unit,
    onDone: () -> Unit,
    onError: (String) -> Unit,
  ) {
    val generativeModel = generativeModelProvider(model)
    val scope = coroutineScope ?: CoroutineScope(defaultDispatcher + SupervisorJob())

    downloadJobs.remove(model.name)?.cancel()
    val closed = AtomicBoolean(false)
    val job = scope.launch {
      try {
        val status = generativeModel.checkStatus()
        when (status) {
          FeatureStatus.AVAILABLE -> {
            onDone()
          }
          FeatureStatus.DOWNLOADABLE,
          FeatureStatus.DOWNLOADING -> {
            var totalBytesToDownload = model.downloadInfo.sizeInBytes
            generativeModel.download().collect { downloadStatus ->
              when (downloadStatus) {
                is DownloadStatus.DownloadStarted -> {
                  totalBytesToDownload = downloadStatus.bytesToDownload
                  onProgress(0L, totalBytesToDownload)
                }
                is DownloadStatus.DownloadProgress -> {
                  onProgress(downloadStatus.totalBytesDownloaded, totalBytesToDownload)
                }
                is DownloadStatus.DownloadFailed -> {
                  onError(downloadStatus.e.message ?: "Unknown download error")
                }
                is DownloadStatus.DownloadCompleted -> {
                  onDone()
                }
              }
            }
          }
          FeatureStatus.UNAVAILABLE -> {
            logAICoreAccessDetails(context)
            onError("AICore model is unavailable on this device.")
          }
          else -> {
            onError("Unknown feature status: $status")
          }
        }
      } catch (e: CancellationException) {
        Log.i(TAG, "Download was cancelled for model '${model.name}'.")
      } catch (e: Exception) {
        Log.e(TAG, "Download failed", e)
        onError(cleanUpMediapipeTaskErrorMessage(e.message ?: "Unknown error"))
      } finally {
        if (closed.compareAndSet(false, true)) {
          generativeModel.close()
        }
      }
    }
    downloadJobs[model.name] = job
    job.invokeOnCompletion {
      downloadJobs.remove(model.name, job)
      if (closed.compareAndSet(false, true)) {
        generativeModel.close()
      }
    }
  }

  suspend fun isModelDownloaded(model: Model): Boolean {
    val generativeModel = generativeModelProvider(model)

    return try {
      generativeModel.checkStatus() == FeatureStatus.AVAILABLE
    } catch (e: Exception) {
      Log.e(TAG, "Failed to check AICore model status", e)
      false
    } finally {
      generativeModel.close()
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
    // AICore does not support response formats, so this is ignored.
    enableResponseFormat: Boolean,
  ) {
    if (model.instance !is AICoreModelInstance) {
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
    // AICore does not support response formats, so this is ignored.
    enableResponseFormat: Boolean,
  ) {
    Log.d(TAG, "Resetting conversation for model '${model.name}'")
    val instance =
      checkNotNull(model.instance as? AICoreModelInstance) {
        "Model '${model.name}' is not loaded."
      }
    // Cancellation is cooperative, so the session images are recycled only once the cancelled job
    // has actually finished with them.
    val previousJob = instance.inferenceJob
    previousJob?.cancel()
    instance.inferenceJob = null
    retireActiveSessionImages(instance, afterJob = previousJob)
    instance.systemInstructionText = systemInstruction?.toString()?.takeIf { it.isNotBlank() }
    val initialChatMessages = initialMessages.map { msg ->
      AICoreChatMessage(isUser = (msg.role == Role.USER), text = msg.contents.toString())
    }
    instance.chatHistory.clear()
    instance.chatHistory.addAll(initialChatMessages)
    Log.d(TAG, "Resetting done")
  }

  private fun tearDownInstance(
    instance: AICoreModelInstance,
    previousJob: Job? = instance.inferenceJob,
  ) {
    try {
      previousJob?.cancel()
      instance.inferenceJob = null
      instance.fallbackScope.cancel()
      retireActiveSessionImages(instance, afterJob = previousJob)
      instance.generativeModel.close()
    } catch (e: Exception) {
      Log.e(TAG, "Failed to close the engine: ${e.message}")
    }
  }

  override fun cleanUp(model: Model, onDone: () -> Unit) {
    initJobs.remove(model.name)?.cancel()
    downloadJobs.remove(model.name)?.cancel()

    val instance = model.instance as? AICoreModelInstance
    val previousJob = instance?.inferenceJob
    val hadActiveJob = previousJob != null && !previousJob.isCompleted
    if (instance != null) {
      tearDownInstance(instance, previousJob = previousJob)
    }

    val onCleanUp = cleanUpListeners.remove(model.name)
    // When an in-flight inferenceJob was just cancelled, let its invokeOnCompletion deliver
    // guardedCleanUpListener() strictly after the job terminates.
    if (!hadActiveJob && onCleanUp != null) {
      onCleanUp()
    }
    model.resetInitialization()

    // Mitigation of OOM relies on the JVM GC now that references are cleared.
    onDone()
    Log.d(TAG, "Clean up done.")
  }

  override fun stopResponse(model: Model) {
    val instance = model.instance as? AICoreModelInstance ?: return
    instance.inferenceJob?.cancel()
  }

  override suspend fun countTokens(model: Model, text: String): Int? {
    val instance = model.instance as? AICoreModelInstance ?: return null
    return countPromptTokens(instance = instance, prompt = text, systemInstructionText = null)
  }

  override suspend fun countInputTokens(model: Model, input: String): Int? {
    val instance = model.instance as? AICoreModelInstance ?: return null
    // Count exactly what runInference would send: the system prompt plus the formatted history.
    return countPromptTokens(
      instance = instance,
      prompt = formatChatPrompt(chatHistory = instance.chatHistory.toList(), input = input),
      systemInstructionText = instance.systemInstructionText,
    )
  }

  private suspend fun countPromptTokens(
    instance: AICoreModelInstance,
    prompt: String,
    systemInstructionText: String?,
  ): Int? =
    try {
      val request =
        buildGenerateContentRequest(
          historyText = "",
          currentTurnText = prompt,
          systemInstructionText = systemInstructionText,
          images = emptyList(),
        )
      instance.generativeModel.countTokens(request).totalTokens
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.w(TAG, "Failed to count tokens", e)
      null
    }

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
    // AICore does not support response formats, so this is ignored.
    responseJsonSchema: String?,
  ) {
    val instance = model.instance as? AICoreModelInstance
    if (instance == null) {
      onError("AICore model instance is not initialized.")
      return
    }
    val scope = coroutineScope ?: instance.fallbackScope

    val isEphemeral = extraContext[EXTRA_CONTEXT_EPHEMERAL_INFERENCE]?.toBoolean() == true
    if (!isEphemeral) {
      instance.multiTurnVisionSession =
        extraContext[EXTRA_CONTEXT_MULTI_TURN_VISION_SESSION]?.toBoolean() == true
    }
    // Ephemeral requests are self-contained side queries (e.g. a one-off classification), so they
    // are sent verbatim without the conversation history or the task's system prompt. Every
    // regular chat turn carries both, since the ML Kit API keeps no state between calls. The
    // history and the current turn are kept as separate parts so the images can be placed between
    // them (see buildGenerateContentRequest).
    val historyText =
      if (isEphemeral) "" else formatChatHistory(chatHistory = instance.chatHistory.toList())
    val currentTurnText = if (isEphemeral) input else formatCurrentTurn(input)
    val systemInstructionText = if (isEphemeral) null else instance.systemInstructionText

    val temperature =
      // Clamp the temperature to the range of [0.0, 1.0] in accordance with the ML Kit API.
      model
        .getFloatConfigValue(key = ConfigKeys.TEMPERATURE, defaultValue = DEFAULT_TEMPERATURE)
        .coerceIn(0.0f, 1.0f)
    val topK = model.getIntConfigValue(key = ConfigKeys.TOPK, defaultValue = DEFAULT_TOPK)
    val generableClassName = extraContext[EXTRA_CONTEXT_AICORE_GENERABLE_CLASS]
    val rawMaxOutputTokens =
      extraContext[EXTRA_CONTEXT_MAX_OUTPUT_TOKENS]?.toIntOrNull()?.takeIf { it > 0 }
        ?: model.getIntConfigValue(
          key = ConfigKeys.MAX_OUTPUT_TOKENS,
          defaultValue = DEFAULT_MAX_OUTPUT_TOKEN,
        )
    // AICore's native LLM features enforce max_decode_steps = 4096; cap requests using structured
    // output (or default allowlist 8192) when no explicit override was passed so AICore does not
    // reject the request.
    val maxOutputTokens =
      if (
        !generableClassName.isNullOrBlank() || extraContext[EXTRA_CONTEXT_MAX_OUTPUT_TOKENS] == null
      ) {
        rawMaxOutputTokens.coerceAtMost(4096)
      } else {
        rawMaxOutputTokens
      }

    // The previous turn may still be building or streaming its request when the next one arrives
    // (e.g. stop, then re-send immediately). cancel() only signals it, so any bitmaps it still
    // references are released only once that job has actually completed; see sessionImages().
    val previousJob = instance.inferenceJob
    val requestImages =
      if (isEphemeral || !instance.multiTurnVisionSession) {
        images
      } else {
        sessionImages(instance, images, previousJob)
      }

    previousJob?.cancel()
    val turnTerminated = AtomicBoolean(false)
    val guardedCleanUpListener: CleanUpListener = {
      if (turnTerminated.compareAndSet(false, true)) {
        cleanUpListener()
      }
    }
    val tryClaimTerminalDelivery: () -> Boolean = {
      turnTerminated.compareAndSet(false, true).also { claimed ->
        if (claimed) {
          cleanUpListeners.remove(model.name, guardedCleanUpListener)
        }
      }
    }
    val job =
      scope.launch(start = CoroutineStart.LAZY) {
        executeRunInference(
          instance = instance,
          historyText = historyText,
          currentTurnText = currentTurnText,
          systemInstructionText = systemInstructionText,
          temperature = temperature,
          topK = topK,
          maxOutputTokens = maxOutputTokens,
          images = requestImages,
          input = input,
          generableClassName = generableClassName,
          isEphemeral = isEphemeral,
          resultListener = resultListener,
          tryClaimTerminalDelivery = tryClaimTerminalDelivery,
          onError = onError,
        )
      }
    cleanUpListeners[model.name] = guardedCleanUpListener
    // Notify terminal callback at most once and strictly after inferenceJob terminates (including
    // when cancelled before entering executeRunInference's try block or aborted by a non-Exception
    // Throwable such as an Error).
    job.invokeOnCompletion { cause ->
      cleanUpListeners.remove(model.name, guardedCleanUpListener)
      when (cause) {
        null -> Unit
        is CancellationException -> guardedCleanUpListener()
        else -> {
          if (tryClaimTerminalDelivery()) {
            onError("Error: ${cause.message ?: cause::class.simpleName}")
          }
        }
      }
    }
    instance.inferenceJob = job
    job.start()
  }

  /**
   * Returns the images to send in a multi-turn vision session. The images of the latest
   * image-bearing turn stay attached to later text-only turns so follow-up questions keep the
   * visual context (the ML Kit API is stateless). Private copies are kept so the caller may recycle
   * its bitmaps.
   *
   * When a new image-bearing turn replaces the previous session images, their copies are detached
   * from [instance] right away but recycled only after [previousJob] (the inference that may still
   * be using them) has completed.
   */
  private fun sessionImages(
    instance: AICoreModelInstance,
    images: List<Bitmap>,
    previousJob: Job?,
  ): List<Bitmap> {
    val newImages = images.filter { !it.isRecycled }
    if (newImages.isEmpty()) {
      return instance.activeSessionImages.filter { !it.isRecycled }
    }
    retireActiveSessionImages(instance, afterJob = previousJob)
    val copies = newImages.mapNotNull { it.copy(Bitmap.Config.ARGB_8888, false) }
    instance.activeSessionImages = copies
    return copies
  }

  /**
   * Detaches the private session image copies from [instance] and recycles them once [afterJob] has
   * completed (immediately when there is no such job or it is already done). Cancelling a job is
   * cooperative and does not wait for it, so an in-flight request could otherwise still read
   * bitmaps that have just been recycled.
   */
  private fun retireActiveSessionImages(instance: AICoreModelInstance, afterJob: Job?) {
    val retired = instance.activeSessionImages
    instance.activeSessionImages = emptyList()
    if (retired.isEmpty()) {
      return
    }
    if (afterJob == null) {
      recycleBitmaps(retired)
    } else {
      // invokeOnCompletion runs the handler right away if the job has already completed.
      afterJob.invokeOnCompletion { recycleBitmaps(retired) }
    }
  }

  private fun recycleBitmaps(bitmaps: List<Bitmap>) {
    for (bitmap in bitmaps) {
      if (!bitmap.isRecycled) {
        bitmap.recycle()
      }
    }
  }

  private suspend fun executeRunInference(
    instance: AICoreModelInstance,
    historyText: String,
    currentTurnText: String,
    systemInstructionText: String?,
    temperature: Float,
    topK: Int,
    maxOutputTokens: Int,
    images: List<Bitmap>,
    input: String,
    generableClassName: String? = null,
    isEphemeral: Boolean = false,
    resultListener: ResultListener,
    tryClaimTerminalDelivery: () -> Boolean,
    onError: (message: String) -> Unit,
  ) {
    try {
      val request =
        buildGenerateContentRequest(
          historyText = historyText,
          currentTurnText = currentTurnText,
          systemInstructionText = systemInstructionText,
          images = images,
        ) {
          this.temperature = temperature
          this.topK = topK
          this.maxOutputTokens = maxOutputTokens
        }

      if (!generableClassName.isNullOrBlank()) {
        val generableKClass =
          Class.forName(generableClassName, true, Thread.currentThread().contextClassLoader).kotlin
        val typedResponse = generateTypedContent(instance.generativeModel, request, generableKClass)
        val jsonOutput =
          (typedResponse as? AICoreGenerableResponse)?.toJsonString()
            ?: typedResponse?.toString().orEmpty()
        if (!isEphemeral) {
          instance.chatHistory.add(AICoreChatMessage(isUser = true, text = input))
          instance.chatHistory.add(AICoreChatMessage(isUser = false, text = jsonOutput))
        }
        if (tryClaimTerminalDelivery()) {
          resultListener(jsonOutput, true, null)
        }
        return
      }

      val flow = instance.generativeModel.generateContentStream(request)

      var fullResponse = ""
      var finalChunk = ""
      var doneEmitted = false
      flow.collect { response ->
        val candidate = response.candidates.firstOrNull()
        val text = candidate?.text ?: ""

        fullResponse += text
        val isDone = candidate?.finishReason != null

        if (isDone) {
          doneEmitted = true
          finalChunk = text
        } else {
          resultListener(text, false, null)
        }
      }
      if (!isEphemeral) {
        instance.chatHistory.add(AICoreChatMessage(isUser = true, text = input))
        instance.chatHistory.add(AICoreChatMessage(isUser = false, text = fullResponse))
      }
      if (tryClaimTerminalDelivery()) {
        resultListener(if (doneEmitted) finalChunk else "", true, null)
      }
    } catch (e: CancellationException) {
      Log.i(TAG, "The inference is cancelled.")
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "onError", e)
      if (tryClaimTerminalDelivery()) {
        onError("Error: ${e.message}")
      }
    }
  }

  private suspend fun <T : Any> generateTypedContent(
    generativeModel: GenerativeModel,
    request: GenerateContentRequest,
    generableKClass: KClass<T>,
  ): T? =
    generativeModel
      .generateContent(generateTypedContentRequest(request, generableKClass))
      .candidates
      .firstOrNull()
      ?.response

  // Update the token limit of the model based on the value from AICore.
  private suspend fun updateTokenLimit(model: Model, generativeModel: GenerativeModel) {
    val tokenLimit =
      try {
        generativeModel.getTokenLimit()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        -1
      }
    if (tokenLimit > 0) {
      val configMap = model.configValues.toMutableMap()
      configMap[ConfigKeys.MAX_TOKENS.label] = tokenLimit.toString()
      model.configValues = configMap
    }
  }

  // Get the generative model from AICore based on the model config.
  internal fun getGenerativeModel(model: Model) =
    Generation.getClient(generationConfig { modelConfig = model.toAICoreModelConfig() })

  internal fun Model.toAICoreModelConfig() = modelConfig {
    releaseStage =
      if (backendSpec.aicoreReleaseStage == AICoreModelReleaseStage.PREVIEW) {
        ModelReleaseStage.PREVIEW
      } else {
        ModelReleaseStage.STABLE
      }
    preference =
      if (backendSpec.aicorePreference == AICoreModelPreference.FULL) {
        ModelPreference.FULL
      } else {
        ModelPreference.FAST
      }
  }

  private fun logAICoreAccessDetails(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
      Log.w(
        TAG,
        "AICore is not accessible: Android version is ${Build.VERSION.SDK_INT}. It requires at least Android T (API 33).",
      )
      return
    }

    val allowedPackages =
      setOf(
        "com.google.ai.edge.gallery",
        "com.google.ai.edge.gallery.internal",
        "com.google.ai.edge.gallery.dev",
      )
    val packageName = context.packageName
    if (packageName !in allowedPackages) {
      Log.w(
        TAG,
        "AICore is not accessible: Package name '$packageName' is not allowlisted in AICore. " +
          "Allowed package names: $allowedPackages",
      )
    }

    val isInstalled =
      try {
        context.packageManager.getPackageInfo("com.google.android.aicore", 0)
        true
      } catch (e: PackageManager.NameNotFoundException) {
        false
      }
    if (!isInstalled) {
      Log.w(
        TAG,
        "AICore is not accessible: com.google.android.aicore is not installed on this device.",
      )
    }
  }

  /**
   * Builds the ML Kit request for a single call.
   *
   * The system prompt travels in the request's dedicated [SystemInstruction] field rather than
   * being inlined into the prompt text. ML Kit turns that field into a real `SYSTEM` role turn in
   * the model's chat template, which Gemma follows far more reliably than a "system:" line buried
   * inside the user message. The ML Kit API is stateless, so the caller must pass the system prompt
   * on every turn that should honor it.
   */
  private fun buildGenerateContentRequest(
    historyText: String,
    currentTurnText: String,
    systemInstructionText: String?,
    images: List<Bitmap>,
    configure: GenerateContentRequest.Builder.() -> Unit = {},
  ): GenerateContentRequest {
    // Part order matters because the model reads them sequentially: the replayed history comes
    // first, then the images, then the current turn. Putting the images directly before the
    // current turn ties them to the question being asked; placed ahead of the whole transcript
    // the model attributes them to the first (already answered) turn and replies that no image
    // was provided. The ML Kit Prompt API accepts up to 10 images per request; the chat UI
    // enforces each model's cap (Model.maxImageCount).
    val builder =
      GenerateContentRequest.builder(
        content {
          if (historyText.isNotEmpty()) {
            text(historyText)
          }
          for (image in images) {
            image(image)
          }
          text(currentTurnText)
        }
      )
    if (!systemInstructionText.isNullOrBlank()) {
      builder.systemInstruction = SystemInstruction(systemInstructionText)
    }
    builder.configure()
    return builder.build()
  }

  /**
   * Formats the replayed conversation so far (prior turns) as a single role-tagged text block.
   * Empty when the conversation has no history. The system prompt is deliberately not part of this
   * text; see [buildGenerateContentRequest].
   */
  internal fun formatChatHistory(chatHistory: List<AICoreChatMessage>): String = buildString {
    for (message in chatHistory) {
      val role = if (message.isUser) "user" else "model"
      append(role).append(": ").append(message.text).append("\n")
    }
  }

  /** Formats the current user turn, ending with an open `model:` turn for the model to complete. */
  internal fun formatCurrentTurn(input: String): String = "user: $input\nmodel: "

  /** The complete chat prompt: [formatChatHistory] followed by [formatCurrentTurn]. */
  internal fun formatChatPrompt(chatHistory: List<AICoreChatMessage>, input: String): String =
    formatChatHistory(chatHistory) + formatCurrentTurn(input)
}
