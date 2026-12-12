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

package com.google.ai.edge.gallery.customtasks.xrlanguageteacher.models

import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelSelectionConfig
import com.google.ai.edge.gallery.data.ModelSelectionSection
import com.google.ai.edge.gallery.data.ModelSelectionTarget
import com.google.ai.edge.gallery.data.ModelType
import com.google.ai.edge.gallery.data.SpeechLanguageOverlap
import com.google.ai.edge.gallery.services.asr.AsrModelIdentifier
import com.google.ai.edge.gallery.services.asr.AsrModelRegistry
import com.google.ai.edge.gallery.services.tts.TtsModelIdentifier

/** Id of the XR Language Teacher's main model section. */
const val XLT_MAIN_MODEL_SECTION_ID = "main"

/** Id of the XR Language Teacher's speech recognition section. */
const val XLT_ASR_MODEL_SECTION_ID = "asr"

/** Id of the XR Language Teacher's text-to-speech section. */
const val XLT_TTS_MODEL_SECTION_ID = "tts"

/**
 * Whether [model] is a speech recognition model XR Language Teacher can use. Built-in Android
 * Speech Recognition is offered alongside multilingual supplementary models; single-language models
 * are never offered.
 */
internal fun isXrLanguageTeacherAsrModel(model: Model): Boolean {
  if (model.modelType != ModelType.ASR) {
    return false
  }
  if (AsrModelIdentifier.isSystemEngine(model.modelId)) {
    return true
  }
  val languages = AsrModelRegistry.supportedLanguages(model)
  return languages.isEmpty() || languages.size > 1
}

/**
 * Whether [model] is a text-to-speech model XR Language Teacher can use. Built-in Android System
 * TTS is offered alongside multilingual supplementary models so the user can choose on-device OS
 * voices when at least two XR Language Teacher languages are installed; single-language models are
 * never offered.
 */
internal fun isXrLanguageTeacherTtsModel(model: Model): Boolean {
  if (model.modelType != ModelType.TTS) {
    return false
  }
  val engineId = model.ttsProfile?.engineModelId?.ifEmpty { null } ?: model.name
  if (TtsModelIdentifier.isSystemEngine(engineId)) {
    return true
  }
  val languages = model.ttsProfile?.languages.orEmpty()
  return languages.isEmpty() || languages.size > 1
}

/**
 * The XR Language Teacher's model selection screen: one main model, one speech recognition model
 * and one text-to-speech model. Device gating is already applied by the model manager, which drops
 * the models this device can't run.
 */
val XR_LANGUAGE_TEACHER_MODEL_SELECTION_CONFIG =
  ModelSelectionConfig(
    sections =
      listOf(
        ModelSelectionSection(
          id = XLT_MAIN_MODEL_SECTION_ID,
          titleResId = R.string.model_selection_main_models_title,
          availableCountResId = R.plurals.model_selection_main_models_available,
          selectedCountResId = R.plurals.model_selection_main_models_selected,
          selectedShortCountResId = R.plurals.model_selection_main_models_selected_short,
          emptyMessageResId = R.string.model_selection_no_main_models,
          target = ModelSelectionTarget.MAIN_MODEL,
          infoResId = R.string.xrteacher_model_selection_main_info,
        ),
        ModelSelectionSection(
          id = XLT_ASR_MODEL_SECTION_ID,
          titleResId = R.string.model_selection_asr_models_title,
          availableCountResId = R.plurals.model_selection_asr_models_available,
          selectedCountResId = R.plurals.model_selection_asr_models_selected,
          selectedShortCountResId = R.plurals.model_selection_asr_models_selected_short,
          emptyMessageResId = R.string.model_selection_no_asr_models,
          target = ModelSelectionTarget.ASR_MODEL,
          infoResId = R.string.xrteacher_model_selection_asr_info,
          modelFilter = ::isXrLanguageTeacherAsrModel,
        ),
        ModelSelectionSection(
          id = XLT_TTS_MODEL_SECTION_ID,
          titleResId = R.string.model_selection_tts_models_title,
          availableCountResId = R.plurals.model_selection_tts_models_available,
          selectedCountResId = R.plurals.model_selection_tts_models_selected,
          selectedShortCountResId = R.plurals.model_selection_tts_models_selected_short,
          emptyMessageResId = R.string.model_selection_no_tts_models,
          target = ModelSelectionTarget.TTS_MODEL,
          infoResId = R.string.xrteacher_model_selection_tts_info,
          modelFilter = ::isXrLanguageTeacherTtsModel,
        ),
      ),
    hideSystemSpeechDefaults = false,
    speechLanguageOverlap = ::xrLanguageTeacherSpeechLanguageOverlap,
    minSystemSpeechLanguages = 2,
    installedTaskLanguageCount = ::xrLanguageTeacherInstalledLanguageCount,
  )

/**
 * Counts how many distinct XR Language Teacher languages are represented by [localeTags].
 *
 * Regional variants of the same language (e.g. `en-US` and `en-GB`) count once so a built-in OS
 * speech engine with only English variants cannot pass the 2-language gate.
 */
internal fun xrLanguageTeacherInstalledLanguageCount(localeTags: Collection<String>): Int =
  mapEngineLocalesToLanguages(localeTags).size

/**
 * Which of the teacher's languages work as the native language with the speech recognition and
 * text-to-speech models that support [asrLanguageTags] and [ttsLanguageTags]: those both models
 * support ([TeacherLanguageOptions.native]). Languages the teacher doesn't offer are left out.
 */
internal fun xrLanguageTeacherSpeechLanguageOverlap(
  asrLanguageTags: List<String>,
  ttsLanguageTags: List<String>,
): SpeechLanguageOverlap {
  val shared = TeacherLanguageOptions.fromLocaleTags(asrLanguageTags, ttsLanguageTags).native
  return SpeechLanguageOverlap(shared = shared.map { it.toLocale().toLanguageTag() })
}
