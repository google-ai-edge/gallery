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
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "AGLlmChatModelHelper"
private const val EXTRA_CONTEXT_EPHEMERAL_INFERENCE = "aicore_ephemeral_inference"

/**
 * Holds the runtime state for an initialized LiteRT-LM model.
 *
 * @param engine The underlying LiteRT-LM [Engine] managing model weights and hardware acceleration.
 * @param conversation The active [Conversation] session handling prompt history and token
 *   generation, or null when the engine is loaded but no conversation has been created yet (after
 *   [LlmChatModelHelper.loadModel], or after a failed [LlmChatModelHelper.resetConversation]).
 * @param metricsTracker Optional [MetricsTracker] collecting per-turn latency, throughput, memory,
 *   and battery telemetry. Null when the instance is handed in from an external cache (e.g. a
 *   shared agent conversation manager), because the engine initialization for that path runs
 *   outside [LlmChatModelHelper.initialize] and so is not measured. Tracks nothing when the model
 *   does not support benchmark telemetry.
 */
data class LlmModelInstance(
  val engine: Engine,
  var conversation: Conversation?,
  val metricsTracker: MetricsTracker? = null,
) : LlmConversationInstance {
  val activeEphemeralConversations: MutableSet<Conversation> =
    Collections.synchronizedSet(mutableSetOf())

  /** Serializes cancelling and closing conversations; a cancel racing a close crashes natively. */
  val conversationLock = Any()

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
  private val cleanUpListeners: MutableMap<String, CleanUpListener> = mutableMapOf()

  @Suppress("GlobalCoroutineDispatchers", "AndroidLintDispatcherUsage")
  internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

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

  override suspend fun loadModel(
    context: Context,
    model: Model,
    taskId: String,
    supportImage: Boolean,
    supportAudio: Boolean,
    onProgress: (String) -> Unit,
  ): String? =
    withContext(ioDispatcher) {
      if (model.instance != null) {
        Log.d(TAG, "Model '${model.name}' already loaded in LlmChatModelHelper. Skipping.")
        model.markInitialized()
        return@withContext null
      }
      loadEngine(
        context = context,
        model = model,
        taskId = taskId,
        supportImage = supportImage,
        supportAudio = supportAudio,
        createInitialConversation = null,
      )
    }

  /**
   * Creates and initializes the LiteRT-LM engine for [model], then marks the model initialized with
   * a new [LlmModelInstance].
   *
   * @param createInitialConversation creates the conversation stored on the new instance, or null
   *   to load the engine without a conversation.
   * @return null if the engine loaded successfully, or an error message otherwise.
   */
  @OptIn(ExperimentalApi::class) // opt-in experimental flags
  private fun loadEngine(
    context: Context,
    model: Model,
    taskId: String,
    supportImage: Boolean,
    supportAudio: Boolean,
    createInitialConversation: ((Engine) -> Conversation)?,
  ): String? {
    model.markInitializationStarted()
    // Prepare options.
    val maxTokens =
      model.getIntConfigValue(key = ConfigKeys.MAX_TOKENS, defaultValue = DEFAULT_MAX_TOKEN)
    val visionBackend =
      when (model.currentVisionAccelerator) {
        Accelerator.CPU -> Backend.CPU()
        Accelerator.GPU -> Backend.GPU()
        Accelerator.NPU -> Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
        Accelerator.TPU -> Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
        else -> Backend.GPU()
      }
    val shouldEnableImage = supportImage
    val shouldEnableAudio = supportAudio
    val preferredBackend =
      when (model.currentAccelerator ?: Accelerator.GPU) {
        Accelerator.CPU -> Backend.CPU()
        Accelerator.GPU -> Backend.GPU()
        Accelerator.NPU -> Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
        Accelerator.TPU -> Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
      }
    Log.d(TAG, "Preferred backend: $preferredBackend")

    val modelPath = model.getPath(context = context)
    val engineConfig =
      EngineConfig(
        modelPath = modelPath,
        backend = preferredBackend,
        visionBackend = if (shouldEnableImage) visionBackend else null, // must be GPU for Gemma 3n
        audioBackend = if (shouldEnableAudio) Backend.CPU() else null, // must be CPU for Gemma 3n
        maxNumTokens = maxTokens,
        cacheDir =
          if (modelPath.startsWith("/data/local/tmp"))
            context.getExternalFilesDir(null)?.absolutePath
          else null,
      )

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
    val metricsTracker =
      MetricsTracker.create(
        context = context,
        model = model,
        taskId = taskId,
        ioDispatcher = ioDispatcher,
      )
    // Create an instance of LiteRT LM engine and conversation.
    try {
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

      val conversation =
        try {
          createInitialConversation?.invoke(engine)
        } catch (e: Exception) {
          try {
            engine.close()
          } catch (_: Exception) {}
          throw e
        }
      model.markInitialized(
        LlmModelInstance(
          engine = engine,
          conversation = conversation,
          metricsTracker = metricsTracker,
        )
      )
    } catch (e: Exception) {
      val errorMsg = cleanUpMediapipeTaskErrorMessage(e.message ?: "Unknown error")
      model.markInitializationFailed(errorMsg)
      metricsTracker.onModelInitialized()
      return errorMsg
    }
    metricsTracker.onModelInitialized()
    return null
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
      synchronized(instance.conversationLock) {
        // Cancel first: close() waits for any in-flight generation while holding the lock.
        instance.conversation?.let { conversation ->
          try {
            conversation.cancelProcess()
          } catch (e: Exception) {
            Log.w(TAG, "Failed to cancel previous conversation: ${e.message}")
          }
          conversation.close()
        }
      }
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
  override fun cleanUp(model: Model, onDone: () -> Unit) {
    if (model.instance == null) {
      return
    }

    val instance = model.instance as LlmModelInstance

    val snapshotEphemerals = instance.activeEphemeralConversations.toList()
    instance.activeEphemeralConversations.clear()
    synchronized(instance.conversationLock) {
      for (ephemeral in snapshotEphemerals) {
        try {
          ephemeral.cancelProcess()
        } catch (e: Exception) {
          Log.w(TAG, "Failed to cancel ephemeral conversation during cleanup: ${e.message}")
        }
        try {
          ephemeral.close()
        } catch (e: Exception) {
          Log.w(TAG, "Failed to close ephemeral conversation during cleanup: ${e.message}")
        }
      }

      try {
        instance.conversation?.cancelProcess()
      } catch (e: Exception) {
        Log.w(TAG, "Failed to cancel the conversation: ${e.message}")
      }
      try {
        instance.conversation?.close()
      } catch (e: Exception) {
        Log.e(TAG, "Failed to close the conversation: ${e.message}")
      }
    }

    try {
      instance.engine.close()
    } catch (e: Exception) {
      Log.e(TAG, "Failed to close the engine: ${e.message}")
    }

    instance.metricsTracker?.resetSession()
    instance.metricsTracker?.close()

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
    synchronized(instance.conversationLock) {
      try {
        // Signal the native engine to cancel first. The engine's worker thread will finalize
        // `TimeDecodeTurnEnd()` in `BenchmarkInfo` and then invoke
        // `MessageCallback.onError(CancellationException)`, which calls
        // `metricsTracker.cancelTurn()` at the exact point when engine benchmark and KV-cache token
        // counts are ready.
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

    // Set listener.
    if (!cleanUpListeners.containsKey(model.name)) {
      cleanUpListeners[model.name] = cleanUpListener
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
    var scopeCompletionHandle: DisposableHandle? = null
    fun closeEphemeralConversationOnce() {
      if (!isEphemeral || !ephemeralClosed.compareAndSet(false, true)) return
      scopeCompletionHandle?.dispose()
      scopeCompletionHandle = null
      instance.activeEphemeralConversations.remove(conversation)
      // Offload native Conversation.close() onto ioDispatcher so MessageCallback threads never
      // self-join their own native LiteRT-LM worker thread.
      CoroutineScope(ioDispatcher).launch {
        try {
          synchronized(instance.conversationLock) { conversation.close() }
        } catch (e: Exception) {
          Log.w(TAG, "Failed to close ephemeral conversation: ${e.message}", e)
        }
      }
    }

    if (isEphemeral) {
      instance.activeEphemeralConversations.add(conversation)
      scopeCompletionHandle =
        coroutineScope?.coroutineContext?.get(Job)?.invokeOnCompletion { cause ->
          if (cause != null) {
            try {
              synchronized(instance.conversationLock) { conversation.cancelProcess() }
            } catch (e: Exception) {
              Log.w(TAG, "Failed to cancel ephemeral conversation on scope cancellation", e)
            }
          }
        }
    }

    // Step 1: Start the turn before processing the input, so its latency includes the input
    // processing the user waits for.
    if (!isEphemeral) {
      instance.metricsTracker?.startTurn(conversation.asSession())
    }
    try {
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
    } catch (e: Exception) {
      if (isEphemeral) {
        closeEphemeralConversationOnce()
      } else {
        // No engine callback follows a failure before the message is sent, so end the turn here.
        val unused =
          instance.metricsTracker?.endTurn(
            statusCode = InferenceStatus.Code.ERROR,
            errorMessage = e.message ?: "Unknown error",
          )
      }
      throw e
    }
  }
}
