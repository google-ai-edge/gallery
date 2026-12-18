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

package com.google.ai.edge.gallery.ui.common.modelitem

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.UnfoldLess
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.data.MODEL_INFO_ICON_SIZE
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDownloadStatus
import com.google.ai.edge.gallery.data.ModelDownloadStatusType
import com.google.ai.edge.gallery.data.RuntimeType
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.ui.common.MarkdownText
import com.google.ai.edge.gallery.ui.common.ProvideTrackableUriHandler
import com.google.ai.edge.gallery.ui.common.tos.TosViewModel
import com.google.ai.edge.gallery.ui.modelmanager.LanguagePackStatusControl
import com.google.ai.edge.gallery.ui.modelmanager.LanguagePackUiStatus
import com.google.ai.edge.gallery.ui.modelmanager.ModelManagerViewModel
import com.google.ai.edge.gallery.ui.modelmanager.languagePackStatusText
import com.google.ai.edge.gallery.ui.theme.customColors
import java.util.Locale

/**
 * A selectable model card for screens where the user picks one model per section.
 *
 * It reuses the regular model card's anatomy: [ModelNameAndStatus] (the "Best overall" badge, name,
 * status icon and size, download progress and failure message, and "Learn more"), the expand
 * chevron, the model description, the AICore access or unavailability panels, and
 * [DownloadModelPanel] (`canShowTryIt = false`) when [modelManagerViewModel] is provided. When
 * expanded, it also shows the model's optional components targeted at [task]
 * ([OptionalComponentsPanel]). Selection and expansion are hoisted so the screen can drive them.
 *
 * @param task The task the model is offered for, used for the "Best overall" badge and to pick the
 *   optional components to show. `null` for supplementary models.
 * @param selectable Whether the model can be picked. Unselectable models always show the panel that
 *   explains why.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun ModelRadioItem(
  model: Model,
  task: Task?,
  downloadStatus: ModelDownloadStatus?,
  selected: Boolean,
  selectable: Boolean,
  expanded: Boolean,
  onSelected: () -> Unit,
  onExpandedChange: (Boolean) -> Unit,
  modifier: Modifier = Modifier,
  isMemoryLow: Boolean = false,
  onMemoryLowClick: () -> Unit = {},
  supportedLanguages: List<String> = emptyList(),
  languagePackStatuses: Map<String, LanguagePackUiStatus> = emptyMap(),
  onDownloadLanguagePack: ((String) -> Unit)? = null,
  onOpenInstallVoiceData: (() -> Unit)? = null,
  modelManagerViewModel: ModelManagerViewModel? = null,
  tosViewModel: TosViewModel? = null,
) {
  val unavailability = downloadStatus?.unavailability
  val showUnavailabilityPanel =
    downloadStatus?.status == ModelDownloadStatusType.UNAVAILABLE && unavailability != null
  val showAICoreAccessPanel =
    model.isAiCore && downloadStatus?.status == ModelDownloadStatusType.FAILED
  val canShowDownloadPanel =
    !isMemoryLow &&
      selectable &&
      !model.autoDownloadsOnStartup &&
      model.downloadInfo.localRelativeDirPathOverride.isEmpty() &&
      (!model.isSupplementary || model.supportsTopLevelDownload) &&
      (downloadStatus?.status != ModelDownloadStatusType.SUCCEEDED || downloadStatus.isUpdatable)
  val interactionModifier =
    if (isMemoryLow && !selectable) {
      Modifier.clickable(onClick = onMemoryLowClick)
    } else {
      Modifier.selectable(
        selected = selected,
        enabled = selectable,
        role = Role.RadioButton,
        onClick = onSelected,
      )
    }

  Box(
    modifier =
      modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(size = 12.dp))
        .background(color = MaterialTheme.customColors.taskCardBgColor)
        .then(interactionModifier)
  ) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Box(contentAlignment = Alignment.CenterStart) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          RadioButton(
            selected = selected,
            // The whole card is the selectable element.
            onClick = null,
            enabled = selectable,
            modifier = Modifier.padding(end = 12.dp),
          )
          ModelNameAndStatus(
            model = model,
            task = task,
            downloadStatus = downloadStatus,
            isExpanded = expanded,
            modifier = Modifier.weight(1f),
            showLearnMore = expanded,
            collapsedSubtitle =
              when {
                expanded -> null
                languagePackStatuses.isNotEmpty() -> {
                  val installedCount =
                    languagePackStatuses.values.count { it == LanguagePackUiStatus.Installed }
                  pluralStringResource(
                    R.plurals.supplementary_status_languages_installed,
                    installedCount,
                    installedCount,
                    supportedLanguages.size,
                  )
                }
                supportedLanguages.isNotEmpty() ->
                  pluralStringResource(
                    R.plurals.model_selection_languages_supported_count,
                    supportedLanguages.size,
                    supportedLanguages.size,
                  )
                else -> null
              },
            statusContent =
              when {
                isMemoryLow -> {
                  {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                      Icon(
                        Icons.Rounded.Error,
                        tint = MaterialTheme.customColors.modelInfoIconColor,
                        contentDescription = stringResource(R.string.cd_unavailable_icon),
                        modifier = Modifier.padding(end = 4.dp).size(MODEL_INFO_ICON_SIZE),
                      )
                      Text(
                        stringResource(R.string.not_available),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        style = MaterialTheme.typography.bodyMedium,
                        overflow = TextOverflow.Visible,
                      )
                    }
                  }
                }
                model.backendSpec.runtimeType == RuntimeType.ANDROID_SYSTEM &&
                  downloadStatus?.status == ModelDownloadStatusType.SUCCEEDED -> {
                  {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                      Icon(
                        Icons.Rounded.CheckCircle,
                        tint = MaterialTheme.colorScheme.primary,
                        contentDescription = null,
                        modifier = Modifier.padding(end = 4.dp).size(MODEL_INFO_ICON_SIZE),
                      )
                      Text(
                        stringResource(R.string.model_status_ready_builtin),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        style = MaterialTheme.typography.bodyMedium,
                        overflow = TextOverflow.Visible,
                      )
                    }
                  }
                }
                else -> null
              },
          )
        }
        // Button to expand/collapse the description at the right.
        IconButton(
          onClick = { onExpandedChange(!expanded) },
          modifier = Modifier.align(Alignment.TopEnd).offset(x = 12.dp, y = (-12).dp),
        ) {
          Icon(
            if (expanded) Icons.Rounded.UnfoldLess else Icons.Rounded.UnfoldMore,
            contentDescription =
              stringResource(if (expanded) R.string.cd_collapse_icon else R.string.cd_expand_icon),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.alpha(0.6f),
          )
        }
      }

      if (
        (!canShowDownloadPanel || modelManagerViewModel == null) &&
          downloadStatus?.status == ModelDownloadStatusType.IN_PROGRESS
      ) {
        val progress = calculateDownloadProgress(downloadStatus = downloadStatus)
        if (progress > 0f) {
          LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        } else {
          LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
      }

      // Show the description when expanded.
      AnimatedVisibility(visible = expanded && model.info.isNotEmpty()) {
        // Track clicks on links embedded in the allowlist-provided model description.
        ProvideTrackableUriHandler {
          MarkdownText(
            model.info,
            smallFontSize = true,
            textColor = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
          )
        }
      }

      AnimatedVisibility(
        visible = expanded && (supportedLanguages.isNotEmpty() || onOpenInstallVoiceData != null)
      ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          if (supportedLanguages.isNotEmpty()) {
            SupportedLanguagesSection(
              modelName = model.name,
              supportedLanguages = supportedLanguages,
              languagePackStatuses = languagePackStatuses,
              onDownloadLanguagePack = onDownloadLanguagePack,
              modifier = Modifier.padding(top = 4.dp),
            )
          }
          if (onOpenInstallVoiceData != null) {
            OutlinedButton(onClick = onOpenInstallVoiceData) {
              Text(text = stringResource(R.string.tts_config_install_voice_button))
            }
          }
        }
      }

      // Explain why the model can't be used.
      val showPanel = expanded || !selectable
      when {
        showPanel && unavailability != null && showUnavailabilityPanel ->
          ModelUnavailabilityPanel(
            unavailability = unavailability,
            fallbackGuideUrl = model.learnMoreUrl,
          )
        showPanel && showAICoreAccessPanel -> AICoreAccessPanel()
      }

      if (canShowDownloadPanel && modelManagerViewModel != null) {
        SharedTransitionLayout {
          AnimatedContent(expanded) { targetIsExpanded ->
            DownloadModelPanel(
              task = task,
              model = model,
              downloadStatus = downloadStatus?.status,
              downloadProgress = calculateDownloadProgress(downloadStatus = downloadStatus),
              animatedVisibilityScope = this@AnimatedContent,
              sharedTransitionScope = this@SharedTransitionLayout,
              modifier =
                Modifier.fillMaxWidth().padding(top = if (targetIsExpanded) 4.dp else 0.dp),
              modelManagerViewModel = modelManagerViewModel,
              isExpanded = targetIsExpanded,
              onTryItClicked = {},
              tosViewModel = tosViewModel,
              isUpdatable = downloadStatus?.isUpdatable == true,
              canShowTryIt = false,
            )
          }
        }
      }

      // The model's optional components for this task (for example a task's reference documents),
      // like on the regular model card. Only components targeted at [task] show, so a shared model
      // doesn't show another task's files. Supplementary models get their own section on the
      // selection screen, so the supplementary models panel isn't repeated here.
      if (
        expanded &&
          task != null &&
          modelManagerViewModel != null &&
          model.downloadInfo.hasOptionalComponents(task.id) &&
          (model.downloadsViaRepository ||
            downloadStatus?.status == ModelDownloadStatusType.SUCCEEDED)
      ) {
        OptionalComponentsPanel(
          model = model,
          task = task,
          modelManagerViewModel = modelManagerViewModel,
          downloadStatus = downloadStatus?.status,
          cardColor = MaterialTheme.colorScheme.surfaceContainer,
        )
      }
    }
  }
}

@Composable
private fun SupportedLanguagesSection(
  modelName: String,
  supportedLanguages: List<String>,
  modifier: Modifier = Modifier,
  languagePackStatuses: Map<String, LanguagePackUiStatus> = emptyMap(),
  onDownloadLanguagePack: ((String) -> Unit)? = null,
) {
  var isExpanded by rememberSaveable(modelName) { mutableStateOf(false) }

  Column(
    modifier =
      modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(12.dp))
        .background(MaterialTheme.colorScheme.surfaceContainer)
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      modifier =
        Modifier.fillMaxWidth()
          .clickable { isExpanded = !isExpanded }
          .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
      Text(
        text = stringResource(R.string.model_selection_supported_languages_title),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface,
      )
      Spacer(modifier = Modifier.width(8.dp))
      Text(
        text =
          stringResource(R.string.model_selection_section_count_format, supportedLanguages.size),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Spacer(modifier = Modifier.weight(1f))
      Icon(
        imageVector = Icons.Rounded.ArrowDropDown,
        contentDescription =
          stringResource(if (isExpanded) R.string.cd_collapse_icon else R.string.cd_expand_icon),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.rotate(if (isExpanded) 180f else 0f),
      )
    }

    AnimatedVisibility(
      visible = isExpanded,
      enter = fadeIn() + expandVertically(),
      exit = fadeOut() + shrinkVertically(),
    ) {
      Column(modifier = Modifier.fillMaxWidth()) {
        HorizontalDivider(
          modifier = Modifier.padding(horizontal = 14.dp),
          color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        )
        Column(
          modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
          verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
          for (languageCode in supportedLanguages) {
            val displayName =
              remember(languageCode) {
                Locale.forLanguageTag(languageCode).displayName.ifEmpty { languageCode }
              }
            val packStatus = languagePackStatuses[languageCode]
            if (packStatus != null && onDownloadLanguagePack != null) {
              val statusSubtitle =
                languagePackStatusText(packStatus)
                  ?: when (packStatus) {
                    LanguagePackUiStatus.Installed ->
                      stringResource(R.string.tts_language_pack_installed)
                    LanguagePackUiStatus.Downloadable ->
                      stringResource(R.string.model_status_not_downloaded)
                    is LanguagePackUiStatus.Downloading ->
                      stringResource(R.string.supplementary_status_downloading_background)
                    LanguagePackUiStatus.Checking ->
                      stringResource(R.string.supplementary_status_checking)
                    LanguagePackUiStatus.Failed,
                    LanguagePackUiStatus.Unavailable -> null
                  }
              Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
              ) {
                Column(modifier = Modifier.weight(1f)) {
                  Text(
                    text = displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                  )
                  if (statusSubtitle != null) {
                    Text(
                      text = statusSubtitle,
                      style = MaterialTheme.typography.bodySmall,
                      color =
                        if (packStatus == LanguagePackUiStatus.Failed) {
                          MaterialTheme.colorScheme.error
                        } else {
                          MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                  }
                }
                LanguagePackStatusControl(
                  status = packStatus,
                  languageDisplayName = displayName,
                  onDownload = { onDownloadLanguagePack(languageCode) },
                  showInstalledBadge = true,
                )
              }
            } else {
              Text(
                text = displayName,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
              )
            }
          }
        }
      }
    }
  }
}
