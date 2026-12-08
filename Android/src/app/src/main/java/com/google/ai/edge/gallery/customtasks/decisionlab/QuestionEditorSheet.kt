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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.maxLengthTrim
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.google.ai.edge.gallery.R
import java.util.Locale

/**
 * Lightweight add / edit question sheet (type, question, optional Yes/No meanings, options or
 * levels) used by Photo Check. Blank Yes/No meanings are returned as-is so each caller can fill its
 * own defaults.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QuestionEditorSheet(
  existing: DecisionQuestionSpec?,
  canRemove: Boolean,
  onSave: (DecisionQuestionSpec) -> Unit,
  onRemove: () -> Unit,
  onDismiss: () -> Unit,
) {
  val sheetState =
    rememberBottomSheetState(
      initialValue = SheetValue.Hidden,
      enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
  var type by
    rememberSaveable(existing?.id) { mutableStateOf(existing?.type ?: DecisionQuestionType.YES_NO) }
  val promptState =
    rememberSaveable(existing?.id, saver = TextFieldState.Saver) {
      TextFieldState(initialText = existing?.prompt.orEmpty())
    }
  val yesWhenState =
    rememberSaveable(existing?.id, saver = TextFieldState.Saver) {
      TextFieldState(initialText = existing?.positiveDescription.orEmpty())
    }
  val noWhenState =
    rememberSaveable(existing?.id, saver = TextFieldState.Saver) {
      TextFieldState(initialText = existing?.negativeDescription.orEmpty())
    }
  val optionsState =
    rememberSaveable(existing?.id, saver = TextFieldState.Saver) {
      TextFieldState(
        initialText = existing?.options?.joinToString("\n") { it.displayLabel }.orEmpty()
      )
    }
  val prompt = promptState.text.toString()
  val yesWhen = yesWhenState.text.toString()
  val noWhen = noWhenState.text.toString()
  val optionsText = optionsState.text.toString()
  var enabled by rememberSaveable(existing?.id) { mutableStateOf(existing?.enabled ?: true) }
  val optionNames = optionsText.lines().map { it.trim() }.filter { it.isNotEmpty() }
  val minOptions = DecisionLabSchemaCodec.MIN_MULTI_OPTION_COUNT
  val canSave =
    prompt.isNotBlank() && (type == DecisionQuestionType.YES_NO || optionNames.size >= minOptions)

  ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
    Column(
      modifier =
        Modifier.fillMaxWidth()
          .navigationBarsPadding()
          .verticalScroll(rememberScrollState())
          .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
        text =
          stringResource(
            if (existing != null) R.string.decision_lab_question_edit_question_title
            else R.string.decision_lab_add_question
          ),
        style = MaterialTheme.typography.titleLarge,
      )
      if (existing == null) {
        Column(
          modifier = Modifier.selectableGroup(),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          for (option in DecisionQuestionType.entries) {
            val selected = type == option
            Surface(
              shape = RoundedCornerShape(12.dp),
              color =
                if (selected) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surfaceContainerHigh,
              modifier =
                Modifier.fillMaxWidth()
                  .clip(RoundedCornerShape(12.dp))
                  .selectable(selected = selected, role = Role.RadioButton) { type = option }
                  .testTag("question_type_${option.name.lowercase(Locale.ROOT)}"),
            ) {
              Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(
                  text =
                    stringResource(
                      when (option) {
                        DecisionQuestionType.YES_NO -> R.string.decision_lab_question_type_boolean
                        DecisionQuestionType.CHOICE -> R.string.decision_lab_question_type_choice
                        DecisionQuestionType.SCORE -> R.string.decision_lab_question_type_score
                      }
                    ),
                  style = MaterialTheme.typography.titleSmall,
                  color =
                    if (selected) MaterialTheme.colorScheme.onSecondaryContainer
                    else MaterialTheme.colorScheme.onSurface,
                )
                Text(
                  text =
                    stringResource(
                      when (option) {
                        DecisionQuestionType.YES_NO -> R.string.question_type_boolean_desc
                        DecisionQuestionType.CHOICE -> R.string.question_type_choice_desc
                        DecisionQuestionType.SCORE -> R.string.question_type_score_desc
                      }
                    ),
                  style = MaterialTheme.typography.bodySmall,
                  color =
                    if (selected) MaterialTheme.colorScheme.onSecondaryContainer
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
        }
      }
      OutlinedTextField(
        state = promptState,
        inputTransformation =
          InputTransformation.maxLengthTrim(DecisionLabSchemaCodec.MAX_PROMPT_CHARS),
        label = { Text(stringResource(R.string.decision_lab_question_prompt_label)) },
        supportingText = { Text(stringResource(R.string.question_prompt_helper)) },
        lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 2),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().testTag("text_check_editor_prompt"),
      )
      if (type == DecisionQuestionType.YES_NO) {
        OutlinedTextField(
          state = yesWhenState,
          inputTransformation =
            InputTransformation.maxLengthTrim(DecisionLabSchemaCodec.MAX_OPTION_DESC_CHARS),
          label = { Text(stringResource(R.string.decision_lab_question_yes_when_label)) },
          lineLimits = TextFieldLineLimits.SingleLine,
          shape = RoundedCornerShape(12.dp),
          modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
          state = noWhenState,
          inputTransformation =
            InputTransformation.maxLengthTrim(DecisionLabSchemaCodec.MAX_OPTION_DESC_CHARS),
          label = { Text(stringResource(R.string.decision_lab_question_no_when_label)) },
          lineLimits = TextFieldLineLimits.SingleLine,
          shape = RoundedCornerShape(12.dp),
          supportingText = { Text(stringResource(R.string.question_meanings_helper)) },
          modifier = Modifier.fillMaxWidth(),
        )
      } else {
        OutlinedTextField(
          state = optionsState,
          label = {
            Text(
              stringResource(
                if (type == DecisionQuestionType.SCORE) R.string.decision_lab_question_levels_label
                else R.string.decision_lab_question_options_label
              )
            )
          },
          supportingText = {
            Text(
              stringResource(
                if (type == DecisionQuestionType.SCORE) R.string.question_levels_helper
                else R.string.question_options_helper
              )
            )
          },
          lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 3),
          shape = RoundedCornerShape(12.dp),
          modifier = Modifier.fillMaxWidth().testTag("text_check_editor_options"),
        )
      }
      if (existing != null) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(
            text = stringResource(R.string.decision_lab_include_in_evaluation),
            style = MaterialTheme.typography.bodyLarge,
          )
          Switch(
            checked = enabled,
            onCheckedChange = { enabled = it },
            modifier = Modifier.testTag("text_check_editor_include"),
          )
        }
        Text(
          text = stringResource(R.string.question_include_helper),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      val disabledReason =
        when {
          prompt.isBlank() -> stringResource(R.string.decision_lab_editor_reason_question)
          type == DecisionQuestionType.CHOICE && optionNames.size < minOptions ->
            stringResource(R.string.decision_lab_editor_reason_options, minOptions)
          type == DecisionQuestionType.SCORE && optionNames.size < minOptions ->
            stringResource(R.string.decision_lab_editor_reason_levels, minOptions)
          else -> null
        }
      if (disabledReason != null) {
        Text(
          text = disabledReason,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.align(Alignment.End),
        )
      }
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        if (existing != null && canRemove) {
          TextButton(
            onClick = onRemove,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
          ) {
            Text(stringResource(R.string.decision_lab_delete_action))
          }
        } else {
          Spacer(modifier = Modifier.width(1.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
          TextButton(onClick = onDismiss, modifier = Modifier.testTag("text_check_editor_cancel")) {
            Text(stringResource(R.string.decision_lab_cancel_button))
          }
          Spacer(modifier = Modifier.width(8.dp))
          Button(
            onClick = {
              val cleanPrompt = prompt.trim()
              val label =
                if (existing != null && existing.prompt.trim() == cleanPrompt) existing.label
                else cleanPrompt.take(DecisionLabSchemaCodec.MAX_LABEL_CHARS)
              val spec =
                when (type) {
                  DecisionQuestionType.YES_NO ->
                    DecisionQuestionSpec(
                      id = existing?.id.orEmpty(),
                      label = label,
                      type = type,
                      prompt = cleanPrompt,
                      enabled = enabled,
                      positiveDescription = yesWhen.trim(),
                      negativeDescription = noWhen.trim(),
                    )
                  DecisionQuestionType.CHOICE -> {
                    val usedKeys = mutableSetOf<String>()
                    DecisionQuestionSpec(
                      id = existing?.id.orEmpty(),
                      label = label,
                      type = type,
                      prompt = cleanPrompt,
                      options =
                        optionNames.take(DecisionLabSchemaCodec.MAX_CHOICE_OPTIONS).mapIndexed {
                          index,
                          name ->
                          val key = DecisionLabSchemaCodec.uniqueOptionKey(name, index, usedKeys)
                          DecisionOptionSpec(key = key, description = name, label = name)
                        },
                      enabled = enabled,
                      normalizePrior = true,
                    )
                  }
                  DecisionQuestionType.SCORE ->
                    DecisionQuestionSpec(
                      id = existing?.id.orEmpty(),
                      label = label,
                      type = type,
                      prompt = cleanPrompt,
                      options =
                        optionNames.take(DecisionLabSchemaCodec.MAX_SCORE_LEVELS).mapIndexed {
                          index,
                          name ->
                          DecisionOptionSpec(key = "${index + 1}", description = name, label = name)
                        },
                      enabled = enabled,
                    )
                }
              onSave(spec)
            },
            enabled = canSave,
            modifier = Modifier.testTag("text_check_editor_save"),
          ) {
            Text(stringResource(R.string.decision_lab_editor_save))
          }
        }
      }
    }
  }
}
