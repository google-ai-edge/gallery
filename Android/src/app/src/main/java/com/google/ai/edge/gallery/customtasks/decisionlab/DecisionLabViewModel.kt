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

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.ai.edge.gallery.customtasks.photocheck.PhotoCheckRunner
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Immutable UI state for the Decision Lab task. */
data class DecisionLabUiState(
  val selectedPresetId: String = "dino_vision",
  val domainContext: String = "",
  val inputText: String = "",
  val questions: List<DecisionQuestionSpec> = emptyList(),
  val results: Map<String, DecisionQuestionResult> = emptyMap(),
  val isEvaluating: Boolean = false,
  val evalLatencyMs: Long? = null,
  val activeDelegateLabel: String = "GPU",
  val isQuestionsExpanded: Boolean = false,
  val lastRequestJson: String = "",
  val lastResponseJson: String = "",
  val errorMessage: String? = null,
)

/** ViewModel managing state and single-pass schema evaluations for the Decision Lab task. */
class DecisionLabViewModel(
  runner: DecisionLabRunner? = null,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
  private val clockMs: () -> Long = { System.currentTimeMillis() },
) : ViewModel() {

  @Volatile private var activeRunner: DecisionLabRunner? = runner
  private var activeEvalJob: Job? = null

  private val _uiState =
    MutableStateFlow(DecisionLabUiState(activeDelegateLabel = runner?.activeDelegateLabel ?: "GPU"))

  val uiState: StateFlow<DecisionLabUiState> = _uiState.asStateFlow()

  /**
   * Attaches or swaps the underlying `DecisionLabRunner` when the task initializes or cleans up.
   */
  fun setRunner(newRunner: DecisionLabRunner?) {
    activeRunner = newRunner
    if (newRunner != null) {
      _uiState.update { it.copy(activeDelegateLabel = newRunner.activeDelegateLabel) }
      if (_uiState.value.inputText.isNotBlank() && _uiState.value.questions.any { it.enabled }) {
        evaluateNow()
      }
    }
  }

  /** Updates the optional `domain_context` string. */
  fun updateDomainContext(newContext: String) {
    val bounded = newContext.take(DecisionLabSchemaCodec.MAX_DOMAIN_CONTEXT_CHARS)
    _uiState.update { state ->
      val reqJson = DecisionLabSchemaCodec.buildRequestJson(bounded, state.questions)
      state.copy(domainContext = bounded, lastRequestJson = reqJson, errorMessage = null)
    }
  }

  /** Updates the free-form text evaluated against the active question schema. */
  fun updateInputText(newText: String) {
    val bounded = newText.take(DecisionLabSchemaCodec.MAX_INPUT_TEXT_CHARS)
    _uiState.update { state -> state.copy(inputText = bounded, errorMessage = null) }
  }

  /** Sets the active list of questions and rebuilds the request schema JSON. */
  fun setQuestions(newQuestions: List<DecisionQuestionSpec>) {
    val bounded = newQuestions.take(DecisionLabSchemaCodec.MAX_QUESTIONS)
    _uiState.update { state ->
      val reqJson = DecisionLabSchemaCodec.buildRequestJson(state.domainContext, bounded)
      state.copy(questions = bounded, lastRequestJson = reqJson, errorMessage = null)
    }
  }

  /** Toggles an individual question on or off and re-evaluates. */
  fun toggleQuestionEnabled(questionId: String, enabled: Boolean) {
    _uiState.update { state ->
      val updated =
        state.questions.map { q -> if (q.id == questionId) q.copy(enabled = enabled) else q }
      val reqJson = DecisionLabSchemaCodec.buildRequestJson(state.domainContext, updated)
      state.copy(questions = updated, lastRequestJson = reqJson, errorMessage = null)
    }
    evaluateNow()
  }

  /** Toggles the secondary view mode flag. */
  fun setQuestionsExpanded(expanded: Boolean) {
    _uiState.update { it.copy(isQuestionsExpanded = expanded) }
  }

  /** Runs a single-pass `DecisionMaker.evaluateJson` call for all enabled questions. */
  fun evaluateNow() {
    val snapshot = _uiState.value
    val currentRunner = activeRunner ?: return
    val enabledQuestions = snapshot.questions.filter { it.enabled }
    val trimmedInput = snapshot.inputText.trim()
    if (trimmedInput.isEmpty() || enabledQuestions.isEmpty()) {
      _uiState.update {
        it.copy(
          isEvaluating = false,
          results = emptyMap(),
          lastResponseJson = "",
          errorMessage = null,
        )
      }
      return
    }

    val schemaJson =
      DecisionLabSchemaCodec.buildRequestJson(snapshot.domainContext, snapshot.questions)

    activeEvalJob?.cancel()
    activeEvalJob = viewModelScope.launch {
      // What is shown as the request is what the engine sends, which is the schema itself unless
      // the engine rewords it.
      val sentRequestJson = DecisionRequestRewriter.requestJsonAsSent(currentRunner, schemaJson)
      _uiState.update {
        it.copy(isEvaluating = true, lastRequestJson = sentRequestJson, errorMessage = null)
      }
      try {
        val startMs = clockMs()
        val rawResponse =
          withContext(ioDispatcher) {
            currentRunner.evaluate(inputText = trimmedInput, schemaJson = schemaJson)
          }
        val elapsedMs = (clockMs() - startMs).coerceAtLeast(1L)
        val parsedResults =
          withContext(ioDispatcher) {
            DecisionLabSchemaCodec.parseResultsJson(
              responseJson = rawResponse,
              questions = snapshot.questions,
            )
          }
        val prettyResponse =
          withContext(ioDispatcher) { DecisionLabSchemaCodec.prettyPrintJson(rawResponse) }
        // The request is asked for again now that the engine has answered. An engine that was
        // still being created when the evaluation started could not say then how it rewords the
        // request, so the schema itself was shown until now.
        val answeredRequestJson =
          DecisionRequestRewriter.requestJsonAsSent(currentRunner, schemaJson)

        _uiState.update { state ->
          state.copy(
            isEvaluating = false,
            evalLatencyMs = elapsedMs,
            activeDelegateLabel = currentRunner.activeDelegateLabel,
            results = parsedResults,
            lastRequestJson = answeredRequestJson,
            lastResponseJson = prettyResponse,
            errorMessage = null,
          )
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        _uiState.update { state ->
          state.copy(
            isEvaluating = false,
            errorMessage = e.message ?: "Decision evaluation failed.",
          )
        }
      }
    }
  }

  /** Prewarms the active Dino Run JSON schema and optional vision frame on [ioDispatcher]. */
  internal suspend fun prewarmDinoSchema(
    modality: DinoStateModality,
    textRunner: DecisionLabRunner?,
    visionRunner: PhotoCheckRunner?,
    visionSceneCache: MutableMap<DinoSceneState, ByteArray>,
  ) =
    withContext(ioDispatcher) {
      val activeSchema =
        if (modality == DinoStateModality.VISION) {
          DINO_VISION_SCHEMA_JSON
        } else {
          DINO_TEXT_SCHEMA_JSON
        }
      runCatching {
          (textRunner ?: activeRunner)?.prewarm(activeSchema) ?: visionRunner?.prewarm(activeSchema)
        }
        .onFailure { if (it is CancellationException) throw it }
      val resolvedVisionRunner = visionRunner ?: (activeRunner as? PhotoCheckRunner)
      if (modality == DinoStateModality.VISION && resolvedVisionRunner != null) {
        val warmupBytes =
          synchronized(visionSceneCache) {
            visionSceneCache.getOrPut(DinoSceneState.CLEAR) {
              renderVisionSceneTgaBytes(DinoSceneState.CLEAR)
            }
          }
        runCatching {
            val unused = resolvedVisionRunner.evaluateImage(warmupBytes, DINO_VISION_SCHEMA_JSON)
          }
          .onFailure { if (it is CancellationException) throw it }
      }
    }

  /** Evaluates a single AI Dino Run step on [ioDispatcher], rethrowing [CancellationException]. */
  internal suspend fun evaluateDinoStep(
    modality: DinoStateModality,
    sceneSnapshot: DinoSceneState,
    promptSnapshot: String,
    obstaclesSnapshot: List<DinoObstacleInstance>,
    trackSnapshot: DinoRunnerTrackState,
    textRunner: DecisionLabRunner?,
    visionRunner: PhotoCheckRunner?,
  ): String {
    val resolvedTextRunner = textRunner ?: activeRunner
    val resolvedVisionRunner = visionRunner ?: (activeRunner as? PhotoCheckRunner)
    return when {
      modality == DinoStateModality.VISION && resolvedVisionRunner != null -> {
        withContext(ioDispatcher) {
          val tgaBytes =
            renderVisionSceneTgaBytes(
              sceneState = sceneSnapshot,
              obstacles = obstaclesSnapshot,
              trackState = trackSnapshot,
            )
          resolvedVisionRunner.evaluateImage(tgaBytes, DINO_VISION_SCHEMA_JSON)
        }
      }
      resolvedTextRunner != null -> {
        withContext(ioDispatcher) {
          resolvedTextRunner.evaluate(promptSnapshot, DINO_TEXT_SCHEMA_JSON)
        }
      }
      else -> {
        """{"results":{"dino_action":{"type":"choice","selected_key":"wait","confidence":0.0,"probabilities":{"jump":0.0,"duck":0.0,"sprint":0.0,"wait":0.0}}}}"""
      }
    }
  }

  /** Cancels active evaluation jobs when leaving composition. */
  fun close() {
    onClearedInternal()
  }

  internal fun onClearedInternal() {
    activeEvalJob?.cancel()
    activeRunner = null
  }

  override fun onCleared() {
    onClearedInternal()
  }
}
