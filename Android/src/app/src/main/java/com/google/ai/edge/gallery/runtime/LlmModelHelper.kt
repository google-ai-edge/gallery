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

package com.google.ai.edge.gallery.runtime

import android.content.Context
import android.graphics.Bitmap
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.ToolProvider
import kotlinx.coroutines.CoroutineScope

typealias ResultListener =
  (partialResult: String, done: Boolean, partialThinkingResult: String?) -> Unit

typealias CleanUpListener = () -> Unit

/**
 * Key in the `extraContext` of [LlmModelHelper.runInference] that caps the number of tokens
 * generated for that call. The value is a positive integer string. It overrides the model's
 * configured max output tokens for runtimes that support it, and is ignored by the others.
 */
const val EXTRA_CONTEXT_MAX_OUTPUT_TOKENS = "max_output_tokens"

/**
 * Key in the `extraContext` of [LlmModelHelper.runInference] that opts the call into a multi-turn
 * vision session when set to "true". Runtimes that keep no conversation state of their own (e.g.
 * AICore) then prepend the system instruction from the last initialize/reset call to the prompt and
 * attach the most recent image to later text-only turns. Other runtimes ignore it.
 */
const val EXTRA_CONTEXT_MULTI_TURN_VISION_SESSION = "multi_turn_vision_session"

/**
 * Abstraction over a model instance's active conversation for inspecting token usage and sending
 * synchronous messages (e.g., for context compaction).
 */
interface LlmConversationInstance {
  /** Returns the current token count in the active conversation's KV cache. */
  fun getTokenCount(): Int

  /**
   * Sends a synchronous prompt to the active conversation and returns the generated [Message].
   *
   * @param prompt The prompt text to send.
   * @param maxOutputTokens Optional cap on the number of output tokens generated for this message.
   */
  fun sendMessage(prompt: String, maxOutputTokens: Int? = null): Message
}

/**
 * Base interface for all LLM runtimes. It defines the foundational operations needed to initialize,
 * manage conversations, execute inferences, and clean up resources for different Large Language
 * Model backends.
 */
interface LlmModelHelper {
  /**
   * Initializes the LLM runtime with the specified configuration.
   *
   * @param context the application context.
   * @param model the model to be initialized.
   * @param taskId the task id where the model is being used.
   * @param supportImage whether to support image input.
   * @param supportAudio whether to support audio input.
   * @param onDone callback invoked once when initialization completes, with an empty string on
   *   success or an error message on failure.
   * @param systemInstruction instruction provided to guide the model's behavior.
   * @param tools tools available for the model to use.
   * @param enableConversationConstrainedDecoding whether to enable constrained decoding for
   *   conversations.
   * @param initialMessages messages used to seed initial conversation history on initialization.
   * @param coroutineScope optional coroutine scope for async execution.
   */
  fun initialize(
    context: Context,
    model: Model,
    taskId: String,
    supportImage: Boolean,
    supportAudio: Boolean,
    onDone: (String) -> Unit,
    systemInstruction: Contents? = null,
    tools: List<ToolProvider> = listOf(),
    enableConversationConstrainedDecoding: Boolean = false,
    initialMessages: List<Message> = listOf(),
    coroutineScope: CoroutineScope? = null,
    enableResponseFormat: Boolean = false,
  )

  /**
   * Atomically ensures the model runtime is loaded and has an active conversation configured with
   * the given parameters.
   *
   * On cold start (`model.instance == null`), loads the runtime engine and creates the initial
   * conversation before marking [model] initialized, so callers never observe a loaded runtime
   * without a conversation. If cancelled mid-load, releases any partially created native resources,
   * resets initialization state, and rethrows [kotlinx.coroutines.CancellationException].
   *
   * On warm start (`model.instance != null`), reuses the loaded runtime and recreates the
   * conversation via [resetConversationOrThrow].
   *
   * Suspends until preparation finishes.
   *
   * @param context the application context.
   * @param model the model to prepare.
   * @param taskId the task id where the model is being used.
   * @param supportImage whether to support image input.
   * @param supportAudio whether to support audio input.
   * @param systemInstruction optional system instruction to guide the model's behavior.
   * @param tools tools available for the model to use.
   * @param enableConversationConstrainedDecoding whether to enable constrained decoding for tools.
   * @param initialMessages messages used to seed initial conversation history.
   * @param enableResponseFormat whether the conversation accepts a per-message response format
   *   (`responseJsonSchema` in [runInference]).
   * @param onProgress invoked with human-readable progress updates (e.g. download progress) while
   *   the model is loading. Not invoked for the final result.
   * @return null if the model and conversation were prepared successfully, or an error message
   *   otherwise.
   * @throws kotlinx.coroutines.CancellationException if preparation is cancelled, either by the
   *   caller or by [cleanUp].
   */
  suspend fun prepareConversation(
    context: Context,
    model: Model,
    taskId: String,
    supportImage: Boolean,
    supportAudio: Boolean,
    systemInstruction: Contents? = null,
    tools: List<ToolProvider> = emptyList(),
    enableConversationConstrainedDecoding: Boolean = false,
    initialMessages: List<Message> = emptyList(),
    enableResponseFormat: Boolean = false,
    onProgress: (String) -> Unit = {},
  ): String?

  /**
   * Resets the conversation context for the specified model.
   *
   * @param model the model whose conversation context needs to be reset.
   * @param supportImage whether to preserve support for image input.
   * @param supportAudio whether to preserve support for audio input.
   * @param systemInstruction new system instruction to guide the model's behavior after reset.
   * @param tools new or updated tools available for the model.
   * @param enableConversationConstrainedDecoding whether to enable constrained decoding.
   * @param initialMessages messages used to reinitialize conversation history on reset.
   * @param enableResponseFormat whether the new conversation accepts a per-message response format
   *   (`responseJsonSchema` in [runInference]). Unlike [enableConversationConstrainedDecoding],
   *   which constrains tool calls, this constrains the whole reply. Runtimes without support ignore
   *   it.
   */
  fun resetConversation(
    model: Model,
    supportImage: Boolean = false,
    supportAudio: Boolean = false,
    systemInstruction: Contents? = null,
    tools: List<ToolProvider> = listOf(),
    enableConversationConstrainedDecoding: Boolean = false,
    initialMessages: List<Message> = listOf(),
    enableResponseFormat: Boolean = false,
  )

  /**
   * Like [resetConversation], but throws if the conversation cannot be created instead of leaving
   * the model without a usable conversation.
   *
   * Takes the same parameters as [resetConversation].
   *
   * @throws IllegalStateException if [model] is not loaded.
   * @throws Exception any error raised while creating the conversation.
   */
  fun resetConversationOrThrow(
    model: Model,
    supportImage: Boolean = false,
    supportAudio: Boolean = false,
    systemInstruction: Contents? = null,
    tools: List<ToolProvider> = listOf(),
    enableConversationConstrainedDecoding: Boolean = false,
    initialMessages: List<Message> = listOf(),
    enableResponseFormat: Boolean = false,
  )

  /**
   * Cleans up resources occupied by the model.
   *
   * @param model the model whose resources should be cleaned up.
   * @param onDone callback invoked when clean up completes.
   */
  fun cleanUp(model: Model, onDone: () -> Unit)

  /**
   * Runs an inference pass on the specified model.
   *
   * @param model the model to run inference on.
   * @param input the input text for inference.
   * @param resultListener callback invoked with partial inference results.
   * @param cleanUpListener callback invoked to trigger necessary cleanup.
   * @param onError callback invoked if an error occurs during inference.
   * @param images optional list of images provided as input context.
   * @param audioClips optional list of audio clips provided as input context.
   * @param coroutineScope optional coroutine scope for async inference execution.
   * @param extraContext optional extra context for inference (e.g. "enable_thinking").
   * @param responseJsonSchema optional JSON Schema that the whole reply must match (constrained
   *   decoding). It only applies when the active conversation was reset with `enableResponseFormat
   *   = true`, and runtimes without support ignore it.
   */
  fun runInference(
    model: Model,
    input: String,
    resultListener: ResultListener,
    cleanUpListener: CleanUpListener,
    onError: (message: String) -> Unit = {},
    images: List<Bitmap> = listOf(),
    audioClips: List<ByteArray> = listOf(),
    coroutineScope: CoroutineScope? = null,
    extraContext: Map<String, String> = emptyMap(),
    responseJsonSchema: String? = null,
  )

  /**
   * Stops the ongoing response generation for the model.
   *
   * @param model the ongoing model response to be stopped.
   */
  fun stopResponse(model: Model)

  /**
   * Counts the tokens in [text] using the model's tokenizer.
   *
   * @param model the initialized model whose tokenizer is used.
   * @param text the raw text to count.
   * @return the token count, or null if the runtime doesn't support counting or counting failed.
   */
  suspend fun countTokens(model: Model, text: String): Int? = null

  /**
   * Counts the tokens the model would prefill if [input] were passed to [runInference] now. Unlike
   * [countTokens], this includes the current conversation history and any prompt template the
   * runtime applies. Images and audio are not counted.
   *
   * @param model the initialized model whose conversation state and tokenizer are used.
   * @param input the text input that would be passed to [runInference].
   * @return the token count, or null if the runtime doesn't support counting or counting failed.
   */
  suspend fun countInputTokens(model: Model, input: String): Int? = null
}
