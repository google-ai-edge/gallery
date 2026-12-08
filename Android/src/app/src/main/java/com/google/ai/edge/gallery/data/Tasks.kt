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

package com.google.ai.edge.gallery.data

import androidx.annotation.StringRes
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.graphics.vector.ImageVector
import com.google.ai.edge.gallery.R

/**
 * Data class for a task displayed on the home screen
 *
 * Tasks are grouped into categories (see [category] field), which correspond to the tabs on the
 * home screen. The tab bar is hidden if only one category exists. Each task can have a list of
 * associated models (see [Model]], which are shown when the task is selected.
 *
 * To register a custom task, see [com.google.ai.edge.gallery.customtasks.common.CustomTask].
 */
data class Task(
  /**
   * The id of the task.
   *
   * The ids in [BuiltInTaskId] are reserved for built-in tasks.
   */
  val id: String,

  /** The label of the task, for display purpose. */
  val label: String,

  /**
   * The category of the task.
   *
   * We've pre-defined several categories in [Category]. Feel free to create your own category.
   */
  val category: CategoryInfo,

  /** Icon to be shown in the task tile. */
  val icon: ImageVector? = null,

  /** Vector resource id for the icon. This precedes the icon if both are set. */
  val iconVectorResourceId: Int? = null,

  /**
   * Description of the task.
   *
   * Will be shown at the top of the task screen.
   */
  val description: String,

  /** Shorter description (within 6 words) of the task. */
  val shortDescription: String = "",

  /**
   * (optional)
   *
   * Documentation url for the task.
   *
   * Will be shown below the description on the task screen.
   */
  val docUrl: String = "",

  /**
   * (optional)
   *
   * Source code url for the model-related functions.
   *
   * Will be shown below the description on the task screen.
   */
  val sourceCodeUrl: String = "",

  /** List of models for the task. */
  val models: MutableList<Model>,

  /**
   * List of model names for the task.
   *
   * If this field is non-empty, the task will try to find the models with the matching names from
   * the allowlist
   */
  val modelNames: List<String> = listOf(),

  /**
   * Whether to handel model config changes in task's screen itself. The default behavior is to
   * automatically re-initialize the model.
   */
  val handleModelConfigChangesInTask: Boolean = false,

  /** Whether the task is experimental. */
  val experimental: Boolean = false,

  /** Whether the task should have a "new" badge on home screen. */
  val newFeature: Boolean = false,

  /** Whether to use theme color instead of the task tint color. */
  val useThemeColor: Boolean = false,

  /** The default system prompt for this task. */
  val defaultSystemPrompt: String = "",

  /** Whether this task uses vision/image input when the selected model also supports image. */
  val supportImage: Boolean = false,

  /** Whether this task uses audio input when the selected model also supports audio. */
  val supportAudio: Boolean = false,

  /** Whether this task supports multi-turn context compaction. */
  val supportContextCompact: Boolean = false,

  // The following fields are only used for built-in tasks. Can ignore if you are creating your own
  // custom tasks.
  //

  /** Placeholder text for the name of the agent shown above chat messages. */
  @StringRes val agentNameRes: Int = R.string.chat_generic_agent_name,

  /** Placeholder text for the text input field. */
  @StringRes val textInputPlaceHolderRes: Int = R.string.chat_textinput_placeholder,

  // The following fields are managed by the app. Don't need to set manually.
  //

  var index: Int = -1,
  val updateTrigger: MutableState<Long> = mutableLongStateOf(0),
) {
  fun allowCapability(capability: ModelCapability, model: Model): Boolean {
    return model.allowCapability(capability = capability, taskId = id)
  }

  /** Whether vision is enabled for the given [model] in this task. */
  fun isVisionEnabled(model: Model): Boolean = supportImage && model.supportImage

  /** Whether audio is enabled for the given [model] in this task. */
  fun isAudioEnabled(model: Model): Boolean = supportAudio && model.supportAudio

  /**
   * Whether context compaction is supported for the given [model] in this task.
   *
   * Requires the task to support multi-turn context compaction ([supportContextCompact]), a
   * non-AICore model (`!model.isAiCore`), and the global feature flag.
   */
  fun isContextCompactSupported(model: Model): Boolean =
    supportContextCompact && !model.isAiCore && Config.isContextCompactEnabled()

  /** Whether this task supports speech input (ASR) in its audio settings. */
  val supportsSpeechInput: Boolean
    get() = id in speechInputTaskIds

  /** Whether this task supports read-aloud (TTS) in its audio settings. */
  val supportsReadAloud: Boolean
    get() = id in readAloudTaskIds

  /** Whether the Audio configuration tab is shown for this task. */
  val supportsAudioConfig: Boolean
    get() = supportsSpeechInput || supportsReadAloud

  /** Whether the "Show live transcription" toggle is shown in this task's Audio tab. */
  val supportsLiveTranscriptionToggle: Boolean
    get() =
      supportsSpeechInput &&
        id != BuiltInTaskId.LLM_XR_LANGUAGE_TEACHER

  /** Whether the "Auto-play TTS" toggle is shown in this task's Audio tab. */
  val supportsAutoPlayTts: Boolean
    get() =
      supportsReadAloud &&
        id != BuiltInTaskId.LLM_XR_LANGUAGE_TEACHER

  /**
   * Whether the ASR and TTS language selectors are shown in this task's Audio tab.
   *
   * XR Language Teacher chooses its native and target languages on its own lesson screen, so its
   * Audio tab hides the ASR and TTS language dropdowns.
   */
  val showsAudioLanguageSelectors: Boolean
    get() = id != BuiltInTaskId.LLM_XR_LANGUAGE_TEACHER

  /**
   * Whether the one-time Audio Config onboarding tooltip is shown for this task.
   *
   * Shown on AI Chat, Ask Image, Audio Scribe, and Agent Skills.
   */
  val supportsAudioConfigOnboarding: Boolean
    get() = id in audioConfigOnboardingTaskIds
}

object BuiltInTaskId {
  const val LLM_CHAT = "llm_chat"
  /** The "Test it" task for testing user-imported OSS models in a multi-turn chat conversation. */
  const val LLM_TEST = "llm_test"
  const val LLM_PROMPT_LAB = "llm_prompt_lab"
  const val LLM_ASK_IMAGE = "llm_ask_image"
  const val LLM_ASK_AUDIO = "llm_ask_audio"
  const val LLM_MOBILE_ACTIONS = "llm_mobile_actions"
  const val LLM_TINY_GARDEN = "llm_tiny_garden"
  const val MP_SCRAPBOOK = "mp_scrapbook"
  const val LLM_AGENT_CHAT = "llm_agent_chat"
  const val SMART_ALBUM = "smart_album"
  const val VIDEO_MOMENT_FINDER = "video_moment_finder"
  const val DECISION_LAB = "decision_lab"
  const val LLM_XR_LANGUAGE_TEACHER = "llm_xr_language_teacher"
}

private val allLegacyTaskIds: Set<String> =
  setOf(
    BuiltInTaskId.LLM_CHAT,
    BuiltInTaskId.LLM_TEST,
    BuiltInTaskId.LLM_PROMPT_LAB,
    BuiltInTaskId.LLM_ASK_IMAGE,
    BuiltInTaskId.LLM_ASK_AUDIO,
    BuiltInTaskId.LLM_AGENT_CHAT,
  )

private val speechInputTaskIds: Set<String> =
  setOf(
    BuiltInTaskId.LLM_CHAT,
    BuiltInTaskId.LLM_ASK_IMAGE,
    BuiltInTaskId.LLM_ASK_AUDIO,
    BuiltInTaskId.LLM_XR_LANGUAGE_TEACHER,
    BuiltInTaskId.LLM_AGENT_CHAT,
    BuiltInTaskId.LLM_TEST,
    BuiltInTaskId.LLM_TINY_GARDEN,
    BuiltInTaskId.LLM_MOBILE_ACTIONS,
  )

private val readAloudTaskIds: Set<String> =
  setOf(
    BuiltInTaskId.LLM_CHAT,
    BuiltInTaskId.LLM_ASK_IMAGE,
    BuiltInTaskId.LLM_ASK_AUDIO,
    BuiltInTaskId.LLM_XR_LANGUAGE_TEACHER,
    BuiltInTaskId.LLM_AGENT_CHAT,
  )

private val audioConfigOnboardingTaskIds: Set<String> =
  setOf(
    BuiltInTaskId.LLM_CHAT,
    BuiltInTaskId.LLM_ASK_IMAGE,
    BuiltInTaskId.LLM_ASK_AUDIO,
    BuiltInTaskId.LLM_AGENT_CHAT,
  )

fun isLegacyTasks(id: String): Boolean {
  return allLegacyTaskIds.contains(id)
}
