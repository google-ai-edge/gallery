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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.customtasks.photocheck.PhotoCheckSchemaCodec
import com.google.ai.edge.gallery.customtasks.photocheck.PhotoCheckScreen
import com.google.ai.edge.gallery.customtasks.photocheck.PhotoCheckViewModel
import com.google.ai.edge.gallery.customtasks.photocheck.PhotoComplianceStatus
import com.google.ai.edge.gallery.customtasks.photocheck.PhotoRequirementRule
import com.google.ai.edge.gallery.customtasks.photocheck.PhotoRuleEvaluation
import org.json.JSONObject

/** Photo stage height in Decision Lab, sized to keep the photo and initial decisions visible. */
internal val PHOTO_STAGE_HEIGHT = 380.dp

/** Total questions (rules + Choice / Score) a photo check can hold. */
private const val MAX_PHOTO_QUESTIONS = 8

/**
 * Photo Check in Decision Lab: the Photo ID screen (large photo stage + dense decisions list) with
 * a "Decisions" header, a details sheet per decision, and an add / edit question sheet. User-added
 * Choice / Score questions ride along in the same single-pass photo evaluation.
 */
@Composable
internal fun PhotoCheckCurrentHost(
  photoViewModel: PhotoCheckViewModel,
  photoQuestionState: PhotoQuestionState,
  bottomPadding: Dp,
  modifier: Modifier = Modifier,
  onOpenJson: () -> Unit = { photoViewModel.setJsonSheetVisible(true) },
  header: (@Composable () -> Unit)? = null,
) {
  val photoState by photoViewModel.uiState.collectAsStateWithLifecycle()
  // null = closed; existing == null = new question.
  var editorTarget by remember { mutableStateOf<PhotoEditorTarget?>(null) }
  // Decision whose details sheet is open (progressive disclosure before editing).
  var detailsTarget by remember { mutableStateOf<PhotoEditorTarget?>(null) }

  // Keep Choice / Score photo questions merged into Photo Check requests when hosted standalone.
  // DecisionLabScreen owns resetting schemaAugmenter on screen exit so tab switches preserve it.
  SideEffect {
    photoViewModel.schemaAugmenter = { base ->
      mergePhotoQuestionsIntoSchema(base, photoQuestionState.questions.filter { it.enabled })
    }
  }

  fun reevaluateIfPhotoLoaded() {
    if (photoViewModel.uiState.value.activePhoto != null) {
      photoViewModel.evaluateCurrentPhoto()
    }
  }

  val photoQuestions = photoQuestionState.questions
  val totalQuestions = photoState.rules.size + photoQuestions.size
  val photoQuestionResults: Map<String, DecisionQuestionResult> =
    remember(photoState.lastResponseJson, photoState.evaluationSummary, photoQuestions) {
      val response = photoState.lastResponseJson
      val enabled = photoQuestions.filter { it.enabled }
      if (photoState.evaluationSummary == null || response.isBlank() || enabled.isEmpty()) {
        emptyMap()
      } else {
        runCatching { DecisionLabSchemaCodec.parseResultsJson(response, enabled) }
          .getOrDefault(emptyMap())
      }
    }

  PhotoCheckScreen(
    viewModel = photoViewModel,
    bottomPadding = bottomPadding,
    modifier = modifier,
    rulesHeader = {
      val summary = photoState.evaluationSummary
      DecisionsHeader(
        onOpenJson = onOpenJson,
        summary =
          summary
            ?.takeIf { it.activeCount > 0 }
            ?.let {
              stringResource(R.string.decision_lab_photo_met_format, it.passedCount, it.activeCount)
            },
        latencyMs = photoState.evalLatencyMs,
        backendLabel = photoState.activeDelegateLabel,
        helper = stringResource(R.string.decision_lab_photo_check_helper),
      )
    },
    header = header,
    stageHeight = PHOTO_STAGE_HEIGHT,
    contentTopPadding = 0.dp,
    extraDecisionTiles =
      photoQuestions.map { spec ->
        questionTileData(
          spec = spec,
          result = photoQuestionResults[spec.id],
          onClick = { detailsTarget = PhotoEditorTarget(spec, ruleId = null) },
        )
      },
    rulesFooter = {
      Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (totalQuestions < MAX_PHOTO_QUESTIONS) {
          AssistChip(
            onClick = { editorTarget = PhotoEditorTarget(null, ruleId = null) },
            label = { Text(stringResource(R.string.decision_lab_add_question)) },
            leadingIcon = {
              Icon(
                imageVector = Icons.Outlined.Add,
                contentDescription = null,
                modifier = Modifier.size(AssistChipDefaults.IconSize),
              )
            },
            modifier = Modifier.testTag("photo_check_add_question"),
          )
        }
      }
    },
    onEditRuleOverride = { ruleId ->
      photoState.rules
        .find { it.id == ruleId }
        ?.let { rule -> detailsTarget = PhotoEditorTarget(rule.toQuestionSpec(), ruleId = rule.id) }
    },
  )

  detailsTarget?.let { target ->
    val existing = target.existing ?: return@let
    val emptyHint =
      if (photoState.activePhoto == null) stringResource(R.string.decision_lab_add_photo_hint)
      else null
    val liveRule = target.ruleId?.let { id -> photoState.rules.find { it.id == id } }
    val liveQuestion =
      if (target.ruleId == null) photoQuestions.find { it.id == existing.id } else null
    val details =
      if (target.ruleId != null) {
        val evaluation = photoState.evaluationSummary?.ruleEvaluations?.get(target.ruleId)
        photoRuleDetails(
          liveRule?.toQuestionSpec() ?: existing,
          liveRule?.enabled ?: existing.enabled,
          evaluation,
          emptyHint,
        )
      } else {
        val current = liveQuestion ?: existing
        questionDetails(current, photoQuestionResults[existing.id], emptyHint)
      }
    val canDeleteTarget =
      if (target.ruleId != null) photoState.rules.size > 1 else totalQuestions > 1
    DecisionDetailsSheet(
      details = details,
      canDelete = canDeleteTarget,
      onEdit = {
        val refreshedSpec = liveRule?.toQuestionSpec() ?: liveQuestion ?: existing
        detailsTarget = null
        editorTarget = target.copy(existing = refreshedSpec)
      },
      onSetEnabled = { enabled ->
        if (target.ruleId != null) {
          photoViewModel.toggleRule(target.ruleId, enabled)
        } else {
          photoQuestionState.setEnabled(existing.id, enabled)
          reevaluateIfPhotoLoaded()
        }
      },
      onDelete = {
        if (target.ruleId != null) {
          photoViewModel.removeRule(target.ruleId)
        } else {
          photoQuestionState.remove(existing.id)
          reevaluateIfPhotoLoaded()
        }
        detailsTarget = null
      },
      onDismiss = { detailsTarget = null },
    )
  }

  editorTarget?.let { target ->
    val canRemoveTarget =
      if (target.ruleId != null) photoState.rules.size > 1 else totalQuestions > 1
    QuestionEditorSheet(
      existing = target.existing,
      canRemove = canRemoveTarget,
      onSave = { spec ->
        if (spec.type == DecisionQuestionType.YES_NO) {
          // Yes/No photo questions are photo rules (Pass / Borderline / Needs fix).
          photoViewModel.upsertQuestionRule(
            ruleId = target.ruleId,
            statement = spec.prompt,
            positiveAnchor = spec.positiveDescription,
            negativeAnchor = spec.negativeDescription,
            enabled = spec.enabled,
          )
        } else {
          photoQuestionState.upsert(spec)
          reevaluateIfPhotoLoaded()
        }
        editorTarget = null
      },
      onRemove = {
        val existing = target.existing
        when {
          target.ruleId != null -> {
            photoViewModel.removeRule(target.ruleId)
          }
          existing != null -> {
            photoQuestionState.remove(existing.id)
            reevaluateIfPhotoLoaded()
          }
        }
        editorTarget = null
      },
      onDismiss = { editorTarget = null },
    )
  }
}

private data class PhotoEditorTarget(val existing: DecisionQuestionSpec?, val ruleId: String?)

private fun PhotoRequirementRule.toQuestionSpec(): DecisionQuestionSpec =
  DecisionQuestionSpec(
    id = id,
    label = label,
    type = DecisionQuestionType.YES_NO,
    prompt = statement,
    enabled = enabled,
    positiveDescription = positiveAnchor,
    negativeDescription = negativeAnchor,
  )

/**
 * Adds Decision Lab Choice and Score [extraQuestions] to a Photo Check request so a single pass
 * answers them along with the photo requirements. Uses the cross-modal temperatures Photo Check
 * uses for image-to-text matching. Idempotent: re-merging replaces the same keys.
 */
internal fun mergePhotoQuestionsIntoSchema(
  baseJson: String,
  extraQuestions: List<DecisionQuestionSpec>,
): String {
  if (extraQuestions.isEmpty() || baseJson.isBlank()) return baseJson
  return runCatching {
      val root = JSONObject(baseJson)
      val questions =
        root.optJSONObject("questions") ?: JSONObject().also { root.put("questions", it) }
      val extra =
        JSONObject(DecisionLabSchemaCodec.buildRequestJson("", extraQuestions))
          .optJSONObject("questions") ?: JSONObject()
      val keys = extra.keys()
      while (keys.hasNext()) {
        val key = keys.next()
        val question = extra.getJSONObject(key)
        if (question.optString("type") == "choice" && !question.has("normalize_prior")) {
          question.put("normalize_prior", true)
        }
        if (!question.has("temperature")) {
          question.put(
            "temperature",
            if (question.optString("type") == "score") {
              PhotoCheckSchemaCodec.CROSS_MODAL_RUBRIC_TEMP
            } else {
              PhotoCheckSchemaCodec.CROSS_MODAL_BINARY_TEMP
            },
          )
        }
        questions.put(key, question)
      }
      root.toString(2)
    }
    .getOrDefault(baseJson)
}

/** Details for one photo rule: Pass / Borderline / Needs fix with its probability breakdown. */
@Composable
private fun photoRuleDetails(
  spec: DecisionQuestionSpec,
  enabled: Boolean,
  evaluation: PhotoRuleEvaluation?,
  emptyHint: String?,
): DecisionDetails {
  val pass = stringResource(R.string.photocheck_status_pass)
  val fail = stringResource(R.string.photocheck_status_needs_fix)
  if (evaluation == null) {
    // Not run yet: Pass / Needs fix with empty bars.
    return DecisionDetails(
      question = spec.prompt,
      answer = null,
      certainty = null,
      bars = listOf(DecisionBar(pass, 0f, false), DecisionBar(fail, 0f, false)),
      enabled = enabled,
      emptyHint = emptyHint,
    )
  }
  val p = evaluation.probabilityPass.coerceIn(0f, 1f)
  val answer =
    stringResource(
      when (evaluation.status) {
        PhotoComplianceStatus.PASS -> R.string.photocheck_status_pass
        PhotoComplianceStatus.BORDERLINE -> R.string.photocheck_status_borderline
        PhotoComplianceStatus.NEEDS_FIX -> R.string.photocheck_status_needs_fix
        PhotoComplianceStatus.SKIPPED -> R.string.photocheck_status_skipped
        PhotoComplianceStatus.PENDING -> R.string.decision_lab_not_run
      }
    )
  val reasonHint =
    if (evaluation.status != PhotoComplianceStatus.PASS && evaluation.matchedReason.isNotBlank()) {
      evaluation.matchedReason
    } else {
      null
    }
  return DecisionDetails(
    question = spec.prompt,
    answer = answer,
    certainty = maxOf(p, 1f - p),
    bars = listOf(DecisionBar(pass, p, p >= 0.5f), DecisionBar(fail, 1f - p, p < 0.5f)),
    enabled = enabled,
    reasonHint = reasonHint,
  )
}
