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

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Update
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDownloadStatusType
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.ui.common.DownloadAndTryButton
import com.google.ai.edge.gallery.ui.common.tos.TosViewModel
import com.google.ai.edge.gallery.ui.modelmanager.ModelManagerViewModel

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun DownloadModelPanel(
  model: Model,
  task: Task?,
  modelManagerViewModel: ModelManagerViewModel,
  downloadStatus: ModelDownloadStatusType?,
  downloadProgress: Float,
  isExpanded: Boolean,
  sharedTransitionScope: SharedTransitionScope,
  animatedVisibilityScope: AnimatedVisibilityScope,
  onTryItClicked: () -> Unit,
  modifier: Modifier = Modifier,
  onBenchmarkClicked: (() -> Unit)? = null,
  showBenchmarkActionButton: Boolean = false,
  tosViewModel: TosViewModel? = null,
  downloadButtonBackgroundColor: Color = MaterialTheme.colorScheme.surfaceContainer,
  isUpdatable: Boolean = false,
  canShowTryIt: Boolean = true,
) {
  with(sharedTransitionScope) {
    Row(
      modifier = modifier,
      horizontalArrangement = Arrangement.End,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      fun isDownloadButtonEnabled(downloadStatus: ModelDownloadStatusType?, model: Model): Boolean {
        if (downloadStatus == ModelDownloadStatusType.UNAVAILABLE) {
          return false
        }
        val downloadFailed = downloadStatus == ModelDownloadStatusType.FAILED
        return !downloadFailed || model.isLiteRtLm
      }

      val downloadSucceeded = downloadStatus == ModelDownloadStatusType.SUCCEEDED
      if (showBenchmarkActionButton && downloadSucceeded && model.isLlm) {
        val expandBenchmarkButton = isExpanded && !isUpdatable
        // Benchmark button.
        var buttonModifier: Modifier = Modifier.height(42.dp)
        if (expandBenchmarkButton) {
          buttonModifier = buttonModifier.weight(1f)
        }
        Button(
          modifier =
            Modifier.sharedElement(
                sharedContentState = rememberSharedContentState(key = "benchmark_button"),
                animatedVisibilityScope = animatedVisibilityScope,
              )
              .then(buttonModifier),
          colors =
            ButtonDefaults.buttonColors(
              containerColor = MaterialTheme.colorScheme.secondaryContainer
            ),
          contentPadding = PaddingValues(horizontal = 12.dp),
          onClick = { onBenchmarkClicked?.invoke() },
        ) {
          val textColor = MaterialTheme.colorScheme.onSecondaryContainer
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Icon(Icons.Rounded.BarChart, contentDescription = null, tint = textColor)

            if (expandBenchmarkButton) {
              Text(
                stringResource(R.string.benchmark),
                color = textColor,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                autoSize =
                  TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = 16.sp, stepSize = 1.sp),
              )
            }
          }
        }

        Spacer(modifier = Modifier.width(8.dp))
      }

      // Display an update button if the model is updatable.
      if (isUpdatable) {
        var buttonModifier: Modifier = Modifier.height(42.dp)
        if (isExpanded) {
          buttonModifier = buttonModifier.weight(1f)
        }
        Button(
          modifier =
            Modifier.sharedElement(
                sharedContentState =
                  rememberSharedContentState(key = "update_button_${model.name}"),
                animatedVisibilityScope = animatedVisibilityScope,
              )
              .then(buttonModifier),
          colors =
            ButtonDefaults.buttonColors(
              containerColor = MaterialTheme.colorScheme.secondaryContainer
            ),
          contentPadding = PaddingValues(horizontal = 12.dp),
          onClick = {
            modelManagerViewModel.downloadModelAfterMobileDataCheck(task, model)
          },
        ) {
          val textColor = MaterialTheme.colorScheme.onSecondaryContainer
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Icon(Icons.Outlined.Update, contentDescription = null, tint = textColor)

            if (isExpanded) {
              Text(
                stringResource(R.string.update),
                color = textColor,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                autoSize =
                  TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = 16.sp, stepSize = 1.sp),
              )
            }
          }
        }

        Spacer(modifier = Modifier.width(8.dp))
      }

      // Supplementary models on system-managed runtimes have no top-level download.
      val canDownloadTopLevel =
        !downloadSucceeded && (!model.isSupplementary || model.supportsTopLevelDownload)
      if (canDownloadTopLevel || canShowTryIt) {
        DownloadAndTryButton(
          task = task,
          model = model,
          downloadStatus = downloadStatus,
          downloadProgress = downloadProgress,
          enabled = isDownloadButtonEnabled(downloadStatus, model),
          modelManagerViewModel = modelManagerViewModel,
          onClicked = onTryItClicked,
          compact = !isExpanded,
          canShowTryIt = canShowTryIt,
          modifier =
            Modifier.sharedElement(
              sharedContentState =
                rememberSharedContentState(key = "download_button_${model.name}"),
              animatedVisibilityScope = animatedVisibilityScope,
            ),
          modifierWhenExpanded = Modifier.weight(1f),
          tosViewModel = tosViewModel ?: hiltViewModel(),
          downloadButtonBackgroundColor = downloadButtonBackgroundColor,
        )
      }
    }
  }
}
