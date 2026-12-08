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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.customtasks.photocheck.DecisionTileData
import java.util.Locale
import kotlin.math.roundToInt

/** One probability bar in the details sheet. */
internal data class DecisionBar(val label: String, val probability: Float, val isSelected: Boolean)

/** Content of the decision details sheet (progressive disclosure for one question). */
internal data class DecisionDetails(
  val question: String,
  /** Null before a run ("Not run yet"). */
  val answer: String?,
  /** 0..1 certainty of the answer, used for the Very sure / Leaning / Unsure label. */
  val certainty: Float?,
  val bars: List<DecisionBar>,
  val enabled: Boolean,
  /** Shown under "Not run yet" before a run (e.g. "Add a photo to check it"). */
  val emptyHint: String? = null,
  /**
   * Optional matched reason caption shown when a photo rule needs attention (e.g. camera shake).
   */
  val reasonHint: String? = null,
  /** Low / high ends of a Score scale, shown under its levels. */
  val scaleLabels: Pair<String, String>? = null,
)

/** "Very sure" (>= 85%), "Leaning" (>= 65%), otherwise "Unsure". */
@Composable
internal fun certaintyLabel(certainty: Float): String =
  stringResource(
    when {
      certainty >= 0.85f -> R.string.decision_lab_certainty_very_sure
      certainty >= 0.65f -> R.string.decision_lab_certainty_leaning
      else -> R.string.decision_lab_certainty_unsure
    }
  )

/**
 * Details bottom sheet for one decision: full question, the answer with its certainty label, the
 * probability breakdown, then Include, Delete and Edit (opens the question editor).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun DecisionDetailsSheet(
  details: DecisionDetails,
  canDelete: Boolean,
  onEdit: () -> Unit,
  onSetEnabled: (Boolean) -> Unit,
  onDelete: () -> Unit,
  onDismiss: () -> Unit,
) {
  val sheetState =
    rememberBottomSheetState(
      initialValue = SheetValue.Hidden,
      enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
  var enabled by remember(details) { mutableStateOf(details.enabled) }
  ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
    Column(
      modifier =
        Modifier.fillMaxWidth()
          .navigationBarsPadding()
          .verticalScroll(rememberScrollState())
          .padding(start = 24.dp, end = 24.dp, bottom = 24.dp)
          .testTag("decision_details_sheet"),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
        text = details.question,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface,
      )
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(
          text = details.answer ?: stringResource(R.string.decision_lab_not_run_yet),
          style = MaterialTheme.typography.titleSmall,
          color =
            if (details.answer != null) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (details.answer != null && details.certainty != null) {
          Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Text(
              text = certaintyLabel(details.certainty),
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
          }
        }
      }
      when {
        details.answer == null && details.emptyHint != null -> {
          Text(
            text = details.emptyHint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        details.answer != null && !details.reasonHint.isNullOrBlank() -> {
          Text(
            text = details.reasonHint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
      if (details.bars.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          for (bar in details.bars) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Text(
                text = bar.label,
                style = MaterialTheme.typography.labelMedium,
                color =
                  if (bar.isSelected) MaterialTheme.colorScheme.primary
                  else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.width(96.dp),
              )
              Box(
                modifier =
                  Modifier.weight(1f)
                    .height(8.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
              ) {
                if (details.answer != null) {
                  Box(
                    modifier =
                      Modifier.fillMaxHeight()
                        .fillMaxWidth(bar.probability.coerceIn(0.02f, 1f))
                        .clip(CircleShape)
                        .background(
                          if (bar.isSelected) MaterialTheme.colorScheme.primary
                          else MaterialTheme.colorScheme.primary.copy(alpha = 0.38f)
                        )
                  )
                }
              }
              Text(
                text =
                  stringResource(
                    R.string.decision_lab_details_pct_format,
                    (bar.probability.coerceIn(0f, 1f) * 100f).roundToInt(),
                  ),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
            }
          }
          details.scaleLabels?.let { (low, high) ->
            Row(modifier = Modifier.fillMaxWidth()) {
              Text(
                text = low,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
              )
              Text(
                text = high,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
      }
      Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = stringResource(R.string.decision_lab_include_in_evaluation),
            style = MaterialTheme.typography.bodyLarge,
          )
          Text(
            text = stringResource(R.string.question_include_helper),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Switch(
          checked = enabled,
          onCheckedChange = {
            enabled = it
            onSetEnabled(it)
          },
          modifier = Modifier.testTag("decision_details_include"),
        )
      }
      Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (canDelete) {
          TextButton(
            onClick = onDelete,
            colors =
              ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.testTag("decision_details_delete"),
          ) {
            Text(stringResource(R.string.decision_lab_delete_action))
          }
        }
        Spacer(modifier = Modifier.weight(1f))
        FilledTonalButton(
          onClick = onEdit,
          contentPadding = ButtonDefaults.ExtraSmallContentPadding,
          modifier =
            Modifier.heightIn(min = ButtonDefaults.ExtraSmallContainerHeight)
              .testTag("decision_details_edit"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Edit,
            contentDescription = null,
            modifier = Modifier.size(ButtonDefaults.ExtraSmallIconSize),
          )
          Spacer(modifier = Modifier.width(4.dp))
          Text(stringResource(R.string.decision_lab_edit_action))
        }
      }
    }
  }
}

/** Resolves a schema option/rubric key back to its user-facing option label. */
internal fun DecisionQuestionSpec.displayLabelForKey(key: String): String {
  val sanitized = DecisionLabSchemaCodec.sanitizeIdentifier(key)
  val match = options.find {
    it.key == key || DecisionLabSchemaCodec.sanitizeIdentifier(it.key) == sanitized
  }
  return match?.displayLabel ?: DecisionLabSchemaCodec.humanizeKey(key)
}

/** Tile / row for one user-added Photo Choice or Score question and its result. */
@Composable
internal fun questionTileData(
  spec: DecisionQuestionSpec,
  result: DecisionQuestionResult?,
  onClick: () -> Unit,
): DecisionTileData {
  val colors = MaterialTheme.colorScheme
  val text = spec.label.ifBlank { spec.prompt }
  if (!spec.enabled || result == null) {
    val label =
      stringResource(
        if (!spec.enabled) R.string.photocheck_status_skipped else R.string.decision_lab_not_run
      )
    return DecisionTileData(
      id = spec.id,
      text = text,
      statusIcon = null,
      accentColor = colors.onSurfaceVariant,
      shortResult = label,
      longResult = label,
      resultIsChip = false,
      containerColor = if (spec.enabled) colors.surfaceContainerHigh else colors.surfaceContainer,
      enabled = spec.enabled,
      onClick = onClick,
    )
  }
  val isScore = spec.type == DecisionQuestionType.SCORE
  val selectedLabel = spec.displayLabelForKey(result.selectedKey)
  val badge =
    if (isScore) {
      selectedLabel.ifBlank {
        result.expectedScore?.let { String.format(Locale.getDefault(), "%.1f", it) }
          ?: DecisionLabSchemaCodec.humanizeKey(result.selectedKey)
      }
    } else {
      stringResource(
        R.string.decision_lab_question_badge_choice_format,
        selectedLabel,
        choiceBadgeProbabilityPercent(result),
      )
    }
  return DecisionTileData(
    id = spec.id,
    text = text,
    statusIcon = if (isScore) Icons.Filled.BarChart else Icons.Filled.RadioButtonChecked,
    accentColor = colors.onSurface,
    shortResult = badge,
    longResult = badge,
    resultIsChip = true,
    containerColor = colors.surfaceContainerHigh,
    enabled = true,
    onClick = onClick,
  )
}

/** Integer percentage (0–100) shown on a Choice question's row badge, matching its Details bar. */
internal fun choiceBadgeProbabilityPercent(result: DecisionQuestionResult): Int {
  val selectedProbability =
    (result.probabilities.firstOrNull { it.isWinner }?.probability
        ?: result.probabilities.maxOfOrNull { it.probability }
        ?: result.confidence)
      .coerceIn(0f, 1f)
  return (selectedProbability * 100f).roundToInt()
}

/** Details for one user-added Photo Choice or Score question and its result. */
internal fun questionDetails(
  spec: DecisionQuestionSpec,
  result: DecisionQuestionResult?,
  emptyHint: String? = null,
): DecisionDetails {
  val scale =
    if (spec.type == DecisionQuestionType.SCORE && spec.options.size >= 2) {
      spec.options.first().displayLabel to spec.options.last().displayLabel
    } else {
      null
    }
  if (result == null) {
    return DecisionDetails(
      question = spec.prompt,
      answer = null,
      certainty = null,
      bars = spec.options.map { DecisionBar(it.displayLabel, 0f, false) },
      enabled = spec.enabled,
      emptyHint = emptyHint,
      scaleLabels = scale,
    )
  }
  val rawBars =
    if (spec.type == DecisionQuestionType.CHOICE) {
      result.probabilities.sortedWith(
        compareByDescending<DecisionProbabilityBar> { it.probability }.thenBy { it.label }
      )
    } else {
      result.probabilities
    }
  return DecisionDetails(
    question = spec.prompt,
    answer = spec.displayLabelForKey(result.selectedKey),
    certainty = result.confidence.coerceIn(0f, 1f),
    bars =
      rawBars.map { DecisionBar(spec.displayLabelForKey(it.label), it.probability, it.isWinner) },
    enabled = spec.enabled,
    scaleLabels = scale,
  )
}
