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

package com.google.ai.edge.gallery.ui.common.modelitem

import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.data.MODEL_INFO_ICON_SIZE
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDownloadFailureReason
import com.google.ai.edge.gallery.data.ModelDownloadStatus
import com.google.ai.edge.gallery.data.ModelDownloadStatusType
import com.google.ai.edge.gallery.data.ModelType
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.ui.common.ClickableLink
import com.google.ai.edge.gallery.ui.common.humanReadableSize
import com.google.ai.edge.gallery.ui.theme.customColors
import com.google.ai.edge.gallery.ui.theme.labelSmallNarrow

/**
 * Composable function to display the model name and its download status information.
 *
 * This function renders the model's name and its current download status, including:
 * - Model name.
 * - Failure message (if download failed).
 * - Downloaded size, and why it paused, for a paused download.
 * - "Unzipping..." status for unzipping processes.
 * - Model size for successful downloads.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun ModelNameAndStatus(
  model: Model,
  task: Task?,
  downloadStatus: ModelDownloadStatus?,
  isExpanded: Boolean,
  modifier: Modifier = Modifier,
  showModelSizeAndDownloadProgressLabel: Boolean = true,
  showBestOverallBadge: Boolean = false,
  showLearnMore: Boolean = true,
  collapsedSubtitle: String? = null,
  statusContent: (@Composable () -> Unit)? = null,
) {
  var showUpdateDialog by remember { mutableStateOf(false) }

  Column(modifier = modifier) {
    // Show "best overall" only for the first model if it is indeed the best for this task, or when
    // the caller marks a model without a task (e.g. a supplementary model) as best.
    val isBestForTask =
      task != null && model.bestForTaskIds.contains(task.id) && task.models[0] == model
    if (isBestForTask || showBestOverallBadge) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(bottom = 6.dp),
      ) {
        Icon(
          Icons.Filled.Star,
          tint = Color(0xFFFCC934),
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Text(
          stringResource(R.string.best_overall),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.alpha(0.6f),
        )
      }
    }

    // Show "Update available" info message label if the model is updatable.
    // Tap to show the detailed update info in a dialog.
    if (downloadStatus?.isUpdatable == true) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier =
          Modifier.padding(bottom = 10.dp)
            .then(
              if (model.downloadInfo.updateInfo.isNotEmpty()) {
                Modifier.clickable(role = Role.Button) { showUpdateDialog = true }
              } else {
                Modifier
              }
            ),
      ) {
        Icon(
          Icons.Filled.Info,
          tint = MaterialTheme.colorScheme.primary,
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Text(
          stringResource(R.string.update_available),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }

    if (showUpdateDialog) {
      AlertDialog(
        onDismissRequest = { showUpdateDialog = false },
        title = { Text(stringResource(R.string.about_this_update)) },
        text = { Text(model.downloadInfo.updateInfo) },
        confirmButton = {
          TextButton(onClick = { showUpdateDialog = false }) {
            Text(stringResource(android.R.string.ok))
          }
        },
      )
    }

    // Model name and optional ASR/TTS modality badge. The badge lines up with the name's first
    // line, also when the name wraps onto more lines.
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      modifier = Modifier.padding(end = 64.dp),
    ) {
      Text(
        model.displayName.ifEmpty { model.name },
        // Collapsed cards wrap long model names onto a second line instead of cutting out their
        // middle.
        maxLines = if (isExpanded) Int.MAX_VALUE else 2,
        overflow = if (isExpanded) TextOverflow.Clip else TextOverflow.Ellipsis,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.weight(1f, fill = false).alignByBaseline(),
      )
      when (model.modelType) {
        ModelType.ASR -> {
          Box(
            modifier =
              Modifier.alignByBaseline()
                .background(
                  color = MaterialTheme.colorScheme.secondaryContainer,
                  shape = RoundedCornerShape(6.dp),
                )
                .padding(horizontal = 6.dp, vertical = 2.dp)
          ) {
            Text(
              text = stringResource(R.string.model_tag_asr),
              style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
              color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
          }
        }
        ModelType.TTS -> {
          Box(
            modifier =
              Modifier.alignByBaseline()
                .background(
                  color = MaterialTheme.colorScheme.tertiaryContainer,
                  shape = RoundedCornerShape(6.dp),
                )
                .padding(horizontal = 6.dp, vertical = 2.dp)
          ) {
            Text(
              text = stringResource(R.string.model_tag_tts),
              style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
              color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
          }
        }
        else -> {}
      }
    }

    // Status icon + size + download progress details, unless the caller provides its own status.
    if (statusContent != null) {
      Box(modifier = Modifier.padding(top = 4.dp)) { statusContent() }
    }
    val showStatusForNonDownloadable =
      downloadStatus?.status == ModelDownloadStatusType.UNAVAILABLE ||
        downloadStatus?.status == ModelDownloadStatusType.FAILED ||
        downloadStatus?.status == ModelDownloadStatusType.IN_PROGRESS
    if (
      statusContent == null &&
        !model.autoDownloadsOnStartup &&
        showModelSizeAndDownloadProgressLabel &&
        (model.supportsTopLevelDownload || showStatusForNonDownloadable)
    ) {
      ModelStatusDetails(
        model = model,
        task = task,
        downloadStatus = downloadStatus,
        isExpanded = isExpanded,
        modifier = Modifier.padding(top = 4.dp),
      )
    }

    // Learn more url or collapsed subtitle.
    if (showLearnMore && !model.downloadInfo.imported && model.learnMoreUrl.isNotEmpty()) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        Icon(
          Icons.AutoMirrored.Outlined.OpenInNew,
          tint = MaterialTheme.customColors.modelInfoIconColor,
          contentDescription = null,
          modifier = Modifier.size(MODEL_INFO_ICON_SIZE).offset(y = 1.dp),
        )
        ClickableLink(
          model.learnMoreUrl,
          linkText = stringResource(R.string.learn_more),
          textAlign = TextAlign.Left,
        )
      }
    } else if (!showLearnMore && !collapsedSubtitle.isNullOrEmpty()) {
      Text(
        text = collapsedSubtitle,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp),
      )
    }
  }
}

@Composable
fun ModelStatusDetails(
  model: Model,
  task: Task?,
  downloadStatus: ModelDownloadStatus?,
  isExpanded: Boolean,
  modifier: Modifier = Modifier,
) {
  val inProgress = downloadStatus?.status == ModelDownloadStatusType.IN_PROGRESS
  val isPartiallyDownloaded = downloadStatus?.status == ModelDownloadStatusType.PARTIALLY_DOWNLOADED
  // A paused download that the user can resume or discard.
  val isPaused = downloadStatus?.isPaused(model) == true

  Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier) {
    // Status icon.
    StatusIcon(
      task = task,
      model = model,
      downloadStatus = downloadStatus,
      modifier = Modifier.padding(end = 4.dp),
    )

    // Failure or queued/stalled status message.
    if (downloadStatus != null && downloadStatus.status == ModelDownloadStatusType.FAILED) {
      val isQueued = downloadStatus.isQueuedDownloadStatus()
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
          failedDownloadStatusText(downloadStatus),
          color =
            if (isQueued) {
              MaterialTheme.colorScheme.onSurfaceVariant
            } else {
              MaterialTheme.colorScheme.error
            },
          style = labelSmallNarrow,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
    // Status label
    else {
      var sizeLabel = model.downloadInfo.totalBytes.humanReadableSize()
      if (model.downloadInfo.localRelativeDirPathOverride.isNotEmpty()) {
        sizeLabel = "{ext_files_dir}/${model.downloadInfo.localRelativeDirPathOverride}"
      }

      // Populate the status label.
      if (downloadStatus != null) {
        when {
          // For a paused model, show {receivedSize} of {totalSize} downloaded · {reason}
          isPaused -> {
            sizeLabel = pausedDownloadStatusLabel(model = model, downloadStatus = downloadStatus)
          }
          // For in-progress model, show {receivedSize} / {totalSize} - {rate} - {remainingTime}
          inProgress || isPartiallyDownloaded -> {
            val totalSize =
              downloadStatus.totalBytes.takeIf { it > 0L } ?: model.downloadInfo.totalBytes
            if (
              (!model.downloadsViaRepository && downloadStatus.totalBytes <= 0L) ||
                (totalSize <= 0L && downloadStatus.receivedBytes <= 0L)
            ) {
              sizeLabel = stringResource(R.string.cd_downloading_icon)
            } else {
              val receivedLabel =
                downloadStatus.receivedBytes.humanReadableSize(extraDecimalForGbAndAbove = true)
              sizeLabel =
                if (totalSize > 0L) {
                  "$receivedLabel of ${totalSize.humanReadableSize()}"
                } else {
                  stringResource(R.string.model_download_unknown_total_status, receivedLabel)
                }
              if (downloadStatus.bytesPerSecond > 0) {
                sizeLabel = "$sizeLabel · ${downloadStatus.bytesPerSecond.humanReadableSize()} / s"
                // if (downloadStatus.remainingMs >= 0) {
                //   sizeLabel =
                //     "$sizeLabel\n${downloadStatus.remainingMs.formatToHourMinSecond()} left"
                // }
              }
            }
          }
          // Status for unzipping.
          downloadStatus.status == ModelDownloadStatusType.UNZIPPING -> {
            sizeLabel = "Unzipping..."
          }
          // Status for unavailable model.
          downloadStatus.status == ModelDownloadStatusType.UNAVAILABLE -> {
            sizeLabel = stringResource(R.string.model_unavailable_status)
          }
        }
      }

      Column(
        horizontalAlignment = if (isExpanded) Alignment.CenterHorizontally else Alignment.Start
      ) {
        for ((index, line) in sizeLabel.split("\n").withIndex()) {
          Text(
            line,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            // The reason a download paused can make its label long.
            maxLines = if (isPaused) 2 else 1,
            style =
              MaterialTheme.typography.bodyMedium.copy(
                // This stops numbers from "jumping around" when being updated.
                fontFeatureSettings = "tnum"
              ),
            overflow = if (isPaused) TextOverflow.Ellipsis else TextOverflow.Visible,
            modifier = Modifier.offset(y = if (index == 0) 0.dp else (-1).dp),
          )
        }
      }
    }
  }
}

/**
 * Returns the status label of [model]'s paused download: how much of it is downloaded, followed by
 * why it paused when that's known, e.g. "1.20 GB of 3.66 GB downloaded · Connection lost".
 */
@Composable
fun pausedDownloadStatusLabel(model: Model, downloadStatus: ModelDownloadStatus): String {
  val totalBytes = downloadStatus.totalBytes.takeIf { it > 0L } ?: model.downloadInfo.totalBytes
  val receivedSize =
    downloadStatus.receivedBytes.humanReadableSize(extraDecimalForGbAndAbove = true)
  if (totalBytes <= 0L) {
    return if (downloadStatus.errorMessage.isEmpty()) {
      stringResource(R.string.model_download_unknown_total_status, receivedSize)
    } else {
      stringResource(
        R.string.model_download_paused_unknown_total_status_with_reason,
        receivedSize,
        downloadStatus.errorMessage,
      )
    }
  }
  val totalSize = totalBytes.humanReadableSize()
  return if (downloadStatus.errorMessage.isEmpty()) {
    stringResource(R.string.model_download_paused_status, receivedSize, totalSize)
  } else {
    stringResource(
      R.string.model_download_paused_status_with_reason,
      receivedSize,
      totalSize,
      downloadStatus.errorMessage,
    )
  }
}

/**
 * Whether this [ModelDownloadStatus] represents a system-queued or stalled speech download rather
 * than a hard failure (for example, waiting for Wi-Fi on mobile data).
 */
internal fun ModelDownloadStatus.isQueuedDownloadStatus(): Boolean =
  status == ModelDownloadStatusType.FAILED &&
failureReason == ModelDownloadFailureReason.STALLED

/**
 * Returns the status line for a [ModelDownloadStatusType.FAILED] download, mapping queued/stalled
 * reasons to localized queued text instead of raw internal stall messages.
 */
@Composable
internal fun failedDownloadStatusText(
  downloadStatus: ModelDownloadStatus,
  fallbackText: String = stringResource(R.string.model_download_failed_status),
): String =
  when (downloadStatus.failureReason) {
    ModelDownloadFailureReason.STALLED -> stringResource(R.string.supplementary_status_queued)
    else -> downloadStatus.errorMessage.ifEmpty { fallbackText }
  }
