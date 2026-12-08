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

package com.google.ai.edge.gallery.customtasks.photocheck

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.ui.theme.customColors
import kotlin.math.roundToInt

/** One decision (a question and its result) shown as a dense list row. */
data class DecisionTileData(
  val id: String,
  val text: String,
  /** Null before a run: no icon is shown until results arrive. */
  val statusIcon: ImageVector?,
  val accentColor: Color,
  /** Compact result label, e.g. "86%" or "Not run". */
  val shortResult: String,
  /** Full list row result label, e.g. "Pass · 86%" or "Not run". */
  val longResult: String,
  /** False for "Not run" / "Skipped": shown as plain text instead of a tinted chip. */
  val resultIsChip: Boolean,
  /** Container tint associated with this decision's status. */
  val containerColor: Color,
  val enabled: Boolean = true,
  val onClick: () -> Unit,
)

/** Renders decisions as one grouped `surfaceContainer` card with light dividers, one row each. */
@Composable
fun DecisionTiles(tiles: List<DecisionTileData>, modifier: Modifier = Modifier) {
  if (tiles.isEmpty()) return
  Surface(
    shape = RoundedCornerShape(12.dp),
    color = MaterialTheme.colorScheme.surfaceContainer,
    modifier = modifier.fillMaxWidth(),
  ) {
    Column {
      tiles.forEachIndexed { index, tile ->
        if (index > 0) {
          HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        }
        DecisionListRow(tile)
      }
    }
  }
}

@Composable
private fun StatusIconSlot(tile: DecisionTileData) {
  Box(modifier = Modifier.size(20.dp)) {
    if (tile.statusIcon != null) {
      Icon(
        imageVector = tile.statusIcon,
        contentDescription = null,
        tint = tile.accentColor,
        modifier = Modifier.fillMaxSize(),
      )
    }
  }
}

@Composable
private fun DecisionText(tile: DecisionTileData, modifier: Modifier) {
  Text(
    text = tile.text,
    style = MaterialTheme.typography.bodyMedium,
    color =
      if (tile.enabled) MaterialTheme.colorScheme.onSurface
      else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
    maxLines = 2,
    overflow = TextOverflow.Ellipsis,
    modifier = modifier,
  )
}

@Composable
private fun DecisionResult(tile: DecisionTileData, text: String) {
  if (tile.resultIsChip) {
    Surface(shape = RoundedCornerShape(8.dp), color = tile.accentColor.copy(alpha = 0.12f)) {
      Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = tile.accentColor,
        maxLines = 1,
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
      )
    }
  } else {
    Text(
      text = text,
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      maxLines = 1,
    )
  }
}

/** Dense list row: status icon · question · result chip. Min 48dp touch height. */
@Composable
private fun DecisionListRow(tile: DecisionTileData) {
  Row(
    modifier =
      Modifier.fillMaxWidth()
        .heightIn(min = 48.dp)
        .clickable(onClick = tile.onClick)
        .padding(horizontal = 12.dp, vertical = 6.dp)
        .testTag("decision_tile_${tile.id}"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    if (tile.statusIcon != null) StatusIconSlot(tile)
    DecisionText(tile, Modifier.weight(1f))
    DecisionResult(tile, tile.longResult)
  }
}

/** Builds a [DecisionTileData] row for one photo rule from its evaluation. */
@Composable
fun photoRuleTileData(
  rule: PhotoRequirementRule,
  evaluation: PhotoRuleEvaluation?,
  onClick: () -> Unit,
): DecisionTileData {
  val label = if (rule.labelResId != 0) stringResource(rule.labelResId) else rule.label
  val status =
    when {
      !rule.enabled -> PhotoComplianceStatus.SKIPPED
      evaluation != null -> evaluation.status
      else -> PhotoComplianceStatus.PENDING
    }
  val pct = ((evaluation?.probabilityPass ?: 0f) * 100f).roundToInt().coerceIn(0, 100)
  val pctText = stringResource(R.string.photocheck_inset_pct_format, pct)
  val custom = MaterialTheme.customColors
  val colors = MaterialTheme.colorScheme
  fun result(
    icon: ImageVector,
    accent: Color,
    container: Color,
    longResult: String,
  ): DecisionTileData =
    DecisionTileData(
      id = rule.id,
      text = label,
      statusIcon = icon,
      accentColor = accent,
      shortResult = pctText,
      longResult = longResult,
      resultIsChip = true,
      containerColor = container,
      enabled = true,
      onClick = onClick,
    )
  return when (status) {
    PhotoComplianceStatus.PASS ->
      result(
        Icons.Filled.CheckCircle,
        custom.successColor,
        custom.successColor.copy(alpha = 0.12f),
        stringResource(R.string.photocheck_status_pct_pass, pct),
      )
    PhotoComplianceStatus.BORDERLINE ->
      result(
        Icons.Filled.Warning,
        custom.warningTextColor,
        custom.warningContainerColor.copy(alpha = 0.65f),
        stringResource(R.string.photocheck_status_pct_borderline, pct),
      )
    PhotoComplianceStatus.NEEDS_FIX ->
      result(
        Icons.Filled.Error,
        custom.errorTextColor,
        custom.errorContainerColor.copy(alpha = 0.65f),
        stringResource(R.string.photocheck_status_pct_fail, pct),
      )
    PhotoComplianceStatus.SKIPPED -> {
      val skipped = stringResource(R.string.photocheck_status_skipped)
      DecisionTileData(
        id = rule.id,
        text = label,
        statusIcon = null,
        accentColor = colors.onSurfaceVariant,
        shortResult = skipped,
        longResult = skipped,
        resultIsChip = false,
        containerColor = colors.surfaceContainer,
        enabled = false,
        onClick = onClick,
      )
    }
    PhotoComplianceStatus.PENDING -> {
      val notRun = stringResource(R.string.decision_lab_not_run)
      DecisionTileData(
        id = rule.id,
        text = label,
        statusIcon = null,
        accentColor = colors.onSurfaceVariant,
        shortResult = notRun,
        longResult = notRun,
        resultIsChip = false,
        containerColor = colors.surfaceContainerHigh,
        enabled = true,
        onClick = onClick,
      )
    }
  }
}
