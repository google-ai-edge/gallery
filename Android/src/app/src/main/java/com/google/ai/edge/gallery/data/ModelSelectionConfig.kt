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

package com.google.ai.edge.gallery.data

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

/**
 * What a [ModelSelectionSection] picks, which decides where its candidates come from and where the
 * choice is saved when the task launches.
 */
enum class ModelSelectionTarget {
  /** The model the task runs. Candidates are the task's own (non-imported) models. */
  MAIN_MODEL,

  /** The speech recognition model. Candidates are supplementary models. */
  ASR_MODEL,

  /** The text-to-speech model. Candidates are supplementary models. */
  TTS_MODEL,
}

/**
 * One section of a sectioned model selection screen.
 *
 * @property id Stable identifier of the section, unique within its [ModelSelectionConfig].
 * @property titleResId Section header, for example "Main models".
 * @property availableCountResId Plural shown in the screen header, for example "4 main models". It
 *   takes the number of models the section offers as its only argument.
 * @property selectedCountResId Plural shown in the summary sheet, for example "1 main model
 *   selected". It takes the number of selected models as its only argument.
 * @property selectedShortCountResId Short plural joined with the other sections' in the collapsed
 *   summary sheet, for example "1 main" in "Selected: 1 main, 1 ASR, and 0 TTS". It takes the
 *   number of selected models as its only argument.
 * @property emptyMessageResId Message shown when the device has no candidate for this section.
 * @property target What the section picks. See [ModelSelectionTarget].
 * @property infoResId Optional explanation of what the section's model does in the task, shown in a
 *   tooltip next to the section header.
 * @property modelFilter Keeps only the candidates that belong to this section.
 * @property requiredCount How many models must be selected before the task can launch.
 */
data class ModelSelectionSection(
  val id: String,
  @StringRes val titleResId: Int,
  @PluralsRes val availableCountResId: Int,
  @PluralsRes val selectedCountResId: Int,
  @PluralsRes val selectedShortCountResId: Int,
  @StringRes val emptyMessageResId: Int,
  val target: ModelSelectionTarget,
  @StringRes val infoResId: Int? = null,
  val modelFilter: (Model) -> Boolean = { true },
  val requiredCount: Int = 1,
)

/**
 * Describes a task's sectioned model selection screen, shown in place of the regular model list.
 *
 * @property sections The sections, in display order.
 * @property hideSystemSpeechDefaults Whether to hide the System speech recognition and
 *   text-to-speech defaults from the task's settings.
 * @property speechLanguageOverlap For tasks that need their speech recognition and text-to-speech
 *   models to share a language: compares the BCP-47 tags each selected speech model supports (an
 *   empty list means a model doesn't restrict its languages). When set, the screen's summary sheet
 *   says which languages are shared, and disables Try it with an error when they share none. `null`
 *   for tasks that don't need this.
 * @property minSystemSpeechLanguages Minimum number of task-supported languages that a built-in
 *   Android system speech engine (ASR or TTS) must have installed on-device before the task can
 *   launch. `0` disables this check.
 * @property installedTaskLanguageCount Optional mapper returning how many distinct task-supported
 *   languages are represented by the given installed BCP-47 locale tags. When null, the count of
 *   distinct non-blank locale tags is used.
 */
data class ModelSelectionConfig(
  val sections: List<ModelSelectionSection>,
  val hideSystemSpeechDefaults: Boolean = false,
  val speechLanguageOverlap:
    ((asrLanguageTags: List<String>, ttsLanguageTags: List<String>) -> SpeechLanguageOverlap)? =
    null,
  val minSystemSpeechLanguages: Int = 0,
  val installedTaskLanguageCount: ((Collection<String>) -> Int)? = null,
)

/** Blocking problem detected between the selected speech models on the model selection screen. */
enum class SpeechLanguageOverlapIssue {
  /** The selected ASR and TTS models share no supported languages. */
  NO_SHARED_LANGUAGES,

  /** Built-in Android Speech Recognition has fewer installed on-device languages than required. */
  SYSTEM_ASR_INSUFFICIENT_LANGUAGES,

  /** Built-in Android TTS has fewer installed offline voice languages than required. */
  SYSTEM_TTS_INSUFFICIENT_LANGUAGES,
}

/**
 * How the languages of the selected speech recognition and text-to-speech models overlap.
 *
 * @property shared BCP-47 tags of the languages both models support.
 * @property issue Blocking issue preventing launch, or `null` when compatible. Defaults to
 *   [SpeechLanguageOverlapIssue.NO_SHARED_LANGUAGES] when [shared] is empty.
 * @property requiredSystemLanguages Minimum installed on-device languages required when [issue] is
 *   [SpeechLanguageOverlapIssue.SYSTEM_ASR_INSUFFICIENT_LANGUAGES] or
 *   [SpeechLanguageOverlapIssue.SYSTEM_TTS_INSUFFICIENT_LANGUAGES], or `0` otherwise.
 */
data class SpeechLanguageOverlap(
  val shared: List<String>,
  val issue: SpeechLanguageOverlapIssue? =
    if (shared.isEmpty()) SpeechLanguageOverlapIssue.NO_SHARED_LANGUAGES else null,
  val requiredSystemLanguages: Int = 0,
) {
  val isBlocking: Boolean
    get() = issue != null || shared.isEmpty()
}
