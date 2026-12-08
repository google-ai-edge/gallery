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

package com.google.ai.edge.gallery.customtasks.decisionlab

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.ai.edge.gallery.R

/** Material 3 Expressive XS tonal "{ } JSON" button opening a demo's request / response JSON. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun DecisionLabJsonButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
  FilledTonalButton(
    onClick = onClick,
    contentPadding = ButtonDefaults.ExtraSmallContentPadding,
    modifier =
      modifier.heightIn(min = ButtonDefaults.ExtraSmallContainerHeight).testTag("decision_lab_json"),
  ) {
    Icon(
      imageVector = Icons.Outlined.Code,
      contentDescription = null,
      modifier = Modifier.size(ButtonDefaults.ExtraSmallIconSize),
    )
    Spacer(modifier = Modifier.width(4.dp))
    Text(
      text = stringResource(R.string.decision_lab_json_button),
      style = MaterialTheme.typography.labelMedium,
    )
  }
}

/**
 * Non-interactive neutral grey pill (e.g. "84 ms · GPU"): one tone up from its parent surface,
 * `onSurfaceVariant` text.
 */
@Composable
internal fun NeutralInfoChip(
  text: String,
  modifier: Modifier = Modifier,
  containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
) {
  Surface(shape = CircleShape, color = containerColor, modifier = modifier) {
    Text(
      text = text,
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      maxLines = 1,
      modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
    )
  }
}

/**
 * Compact "Decisions" results header for Photo Check: title + XS JSON button, helper line, and
 * after a run the summary (left) with a neutral latency / backend chip (right). Rows rely on
 * Compose's minimum touch target hit-testing instead of 48dp layout padding to keep the header
 * dense.
 */
@Composable
internal fun DecisionsHeader(
  onOpenJson: () -> Unit,
  summary: String?,
  latencyMs: Long?,
  backendLabel: String,
  helper: String,
  modifier: Modifier = Modifier,
) {
  val latencyText = latencyBackendLabel(latencyMs, backendLabel)
  CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
          text = stringResource(R.string.decision_lab_decisions_header),
          style = MaterialTheme.typography.titleMedium,
          color = MaterialTheme.colorScheme.onSurface,
          modifier = Modifier.weight(1f),
        )
        DecisionLabJsonButton(onClick = onOpenJson)
      }
      Spacer(modifier = Modifier.height(4.dp))
      Text(
        text = helper,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      if (summary != null) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          Text(
            text = summary,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
          )
          if (latencyText.isNotBlank()) {
            NeutralInfoChip(text = latencyText)
          }
        }
      }
    }
  }
}

/** Formats `"84 ms · GPU"`, `"84 ms"` when no backend label is available, or just the backend. */
@Composable
internal fun latencyBackendLabel(latencyMs: Long?, backendLabel: String): String =
  when {
    latencyMs != null && latencyMs > 0L && backendLabel.isNotBlank() ->
      stringResource(R.string.decision_lab_latency_backend_format, latencyMs, backendLabel)
    latencyMs != null && latencyMs > 0L ->
      stringResource(R.string.dino_game_latency_ms_format, latencyMs)
    else -> backendLabel
  }
