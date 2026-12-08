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

@file:Suppress("KotlinArray")

package com.google.ai.edge.gallery.customtasks.photocheck

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.core.content.edit
import kotlin.math.min
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/** Calibrated compliance status derived from `P(pass)` thresholds for a photo requirement. */
@Immutable
enum class PhotoComplianceStatus {
  PASS,
  BORDERLINE,
  NEEDS_FIX,
  SKIPPED,
  PENDING;

  companion object {
    const val PASS_THRESHOLD = 0.50f
    const val BORDERLINE_THRESHOLD = 0.38f

    fun fromProbability(probability: Float): PhotoComplianceStatus {
      return when {
        probability >= PASS_THRESHOLD -> PASS
        probability >= BORDERLINE_THRESHOLD -> BORDERLINE
        else -> NEEDS_FIX
      }
    }
  }
}

/**
 * A single choice option prototype within a [PhotoRequirementRule].
 *
 * Using descriptive option keys (e.g. `pass_frontal`, `fail_cropped`, `pass_requirement_met`)
 * activates the classification prototype prompt template in MediaPipe's
 * `EmbeddingQuestionCompiler`.
 */
@Immutable
data class PhotoRuleOption(val key: String, val description: String, val displayReason: String = "")

/**
 * A single plain-English photo compliance requirement evaluated as a MediaPipe Decision API
 * `Choice` question with 2 or more contrasting visual prototypes.
 *
 * The first option in [options] represents the passing visual state, and subsequent options
 * represent one or more concrete visual failure modes.
 */
@Immutable
data class PhotoRequirementRule(
  val id: String,
  val label: String,
  val statement: String,
  val positiveAnchor: String,
  val negativeAnchor: String,
  val enabled: Boolean = true,
  val isCustom: Boolean = false,
  val normalizePrior: Boolean = false,
  val options: List<PhotoRuleOption> =
    listOf(
      PhotoRuleOption(key = PhotoCheckSchemaCodec.PASS_OPTION_KEY, description = positiveAnchor),
      PhotoRuleOption(key = PhotoCheckSchemaCodec.FAIL_OPTION_KEY, description = negativeAnchor),
    ),
  @StringRes val labelResId: Int = 0,
)

/** A curated domain pack of photo compliance rules plus an optional overall readiness rubric. */
@Immutable
data class PhotoRulePack(
  val id: String,
  val label: String,
  val domainContext: String,
  val readinessPrompt: String,
  val readinessRubric: Map<String, String>,
  val rules: List<PhotoRequirementRule>,
  val defaultSampleId: String,
  val description: String = "",
  val isUserSaved: Boolean = false,
  @StringRes val labelResId: Int = 0,
  @StringRes val descriptionResId: Int = 0,
)

/** Metadata for a bundled 1-tap test photo stored under `assets/photocheck/`. */
@Immutable
data class PhotoSampleItem(
  val id: String,
  val label: String,
  val assetPath: String,
  val subtitle: String = "",
  @StringRes val labelResId: Int = 0,
  @StringRes val subtitleResId: Int = 0,
)

/** Quick suggestion chip for adding a custom plain-English photo rule with tailored anchors. */
@Immutable
data class QuickRequirementIdea(
  val label: String,
  val statement: String,
  val positiveAnchor: String,
  val negativeAnchor: String,
  @StringRes val labelResId: Int = 0,
)

/** Local persistence contract for user-saved custom requirements and presets in Photo Check. */
interface PhotoCheckCustomStore {
  fun loadSavedRules(): List<QuickRequirementIdea>

  fun saveRules(rules: List<QuickRequirementIdea>)

  fun loadSavedPacks(): List<PhotoRulePack>

  fun savePacks(packs: List<PhotoRulePack>)
}

/** In-memory store used by unit and screenshot tests. */
class InMemoryPhotoCheckCustomStore(
  initialRules: List<QuickRequirementIdea> = emptyList(),
  initialPacks: List<PhotoRulePack> = emptyList(),
) : PhotoCheckCustomStore {
  private var savedRules: List<QuickRequirementIdea> = initialRules
  private var savedPacks: List<PhotoRulePack> = initialPacks

  override fun loadSavedRules(): List<QuickRequirementIdea> = savedRules

  override fun saveRules(rules: List<QuickRequirementIdea>) {
    savedRules = rules
  }

  override fun loadSavedPacks(): List<PhotoRulePack> = savedPacks

  override fun savePacks(packs: List<PhotoRulePack>) {
    savedPacks = packs
  }
}

/** SharedPreferences-backed store persisting user-saved custom photo requirements and presets. */
class SharedPrefsPhotoCheckCustomStore(context: Context) : PhotoCheckCustomStore {
  private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  override fun loadSavedRules(): List<QuickRequirementIdea> {
    val raw = prefs.getString(KEY_SAVED_RULES, null).orEmpty()
    return PhotoCheckSchemaCodec.deserializeSavedRules(raw)
  }

  override fun saveRules(rules: List<QuickRequirementIdea>) {
    prefs.edit { putString(KEY_SAVED_RULES, PhotoCheckSchemaCodec.serializeSavedRules(rules)) }
  }

  override fun loadSavedPacks(): List<PhotoRulePack> {
    val raw = prefs.getString(KEY_SAVED_PACKS, null).orEmpty()
    return PhotoCheckSchemaCodec.deserializeSavedPacks(raw)
  }

  override fun savePacks(packs: List<PhotoRulePack>) {
    prefs.edit { putString(KEY_SAVED_PACKS, PhotoCheckSchemaCodec.serializeSavedPacks(packs)) }
  }

  companion object {
    private const val PREFS_NAME = "photocheck_saved_custom_v1"
    private const val KEY_SAVED_RULES = "saved_custom_rules"
    private const val KEY_SAVED_PACKS = "saved_custom_packs"
  }
}

/**
 * Immutable wrapper for in-memory compressed JPEG bytes keyed by [id] so Compose state comparisons
 * stay O(1) and avoid raw `ByteArray` reference inequality pitfalls.
 */
@Immutable
class PhotoPayload(val id: String, val label: String, val jpegBytes: ByteArray) {
  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is PhotoPayload) return false
    return id == other.id && label == other.label
  }

  override fun hashCode(): Int = 31 * id.hashCode() + label.hashCode()
}

/** Calibrated output for one [PhotoRequirementRule]. */
@Immutable
data class PhotoRuleEvaluation(
  val ruleId: String,
  val probabilityPass: Float,
  val confidence: Float,
  val status: PhotoComplianceStatus,
  val matchedReason: String = "",
)

/** Aggregate readiness and per-rule compliance parsed from a single multimodal evaluation pass. */
@Immutable
data class PhotoEvaluationSummary(
  val passedCount: Int,
  val activeCount: Int,
  val expectedReadinessScore: Float,
  val readinessPercent: Int,
  val ruleEvaluations: Map<String, PhotoRuleEvaluation>,
)

/**
 * Sharpness and inter-frame motion-stability metrics for a portrait frame, used to prevent blurry
 * or camera-shaken frames from passing or auto-snapping in Photo ID Capture.
 */
@Immutable
data class PhotoFrameQualityReport(
  val top10Laplacian: Float,
  val acutance: Float,
  val combinedSharpness: Float,
  val motionDelta: Float,
  val isSharp: Boolean,
  val isSteady: Boolean,
  val luma32: FloatArray? = null,
) {
  /** True when the portrait frame is both sharply focused and free of camera shake. */
  val isCrispAndSteady: Boolean
    get() = isSharp && isSteady

  /** Composite quality ranking score used to pick the sharpest frame across an auto-snap streak. */
  val qualityRankScore: Float
    get() = combinedSharpness - (motionDelta * 3.0f)

  companion object {
    const val MIN_SHARP_ACUTANCE = 1.24f
    const val MIN_SHARP_TOP10_LAPLACIAN = 34.0f
    const val MIN_SHARP_COMBINED = 48.0f
    const val MIN_MOVING_ACUTANCE = 1.34f
    const val MIN_MOVING_TOP10_LAPLACIAN = 42.0f
    const val MIN_MOVING_COMBINED = 60.0f
    const val MOTION_SENSITIVE_THRESHOLD = 8.0f
    const val MAX_STEADY_MOTION_DELTA = 17.2f

    val SYNTHETIC_CRISP_STEADY =
      PhotoFrameQualityReport(
        top10Laplacian = 110.0f,
        acutance = 1.80f,
        combinedSharpness = 198.0f,
        motionDelta = 0.0f,
        isSharp = true,
        isSteady = true,
        luma32 = null,
      )
  }
}

/** Immutable UI state for [PhotoCheckScreen]. */
@Immutable
data class PhotoCheckUiState(
  val rulePacks: List<PhotoRulePack> = emptyList(),
  val selectedPackId: String = "",
  val samples: List<PhotoSampleItem> = emptyList(),
  val selectedSampleId: String? = null,
  val sampleThumbnails: Map<String, PhotoPayload> = emptyMap(),
  val activePhoto: PhotoPayload? = null,
  val domainContext: String = "",
  val readinessPrompt: String = "",
  val readinessRubric: Map<String, String> = emptyMap(),
  val rules: List<PhotoRequirementRule> = emptyList(),
  val isEvaluating: Boolean = false,
  val evalLatencyMs: Long? = null,
  val activeDelegateLabel: String = "GPU",
  val evaluationSummary: PhotoEvaluationSummary? = null,
  val evaluatedPhotoId: String? = null,
  val evaluatedRequestJson: String? = null,
  val lastRequestJson: String = "",
  val lastResponseJson: String = "",
  val switchNoticeLabel: String? = null,
  val baselineRequestJson: String? = null,
  val isPrewarming: Boolean = false,
  /** Time of the last manual prewarm (combined Decision Lab developer tools). */
  val prewarmLatencyMs: Long? = null,
  val isJsonSheetVisible: Boolean = false,
  val isRuleEditorVisible: Boolean = false,
  val editingRuleId: String? = null,
  val draftRuleLabel: String = "",
  val draftRuleStatement: String = "",
  val draftPositiveAnchor: String? = null,
  val draftNegativeAnchor: String? = null,
  val draftSaveToLibrary: Boolean = true,
  val savedCustomRules: List<QuickRequirementIdea> = emptyList(),
  val quickIdeas: List<QuickRequirementIdea> = emptyList(),
  val isSavePackSheetVisible: Boolean = false,
  val draftPackName: String = "",
  val hasUnsavedPackChanges: Boolean = false,
  val isLiveCameraActive: Boolean = false,
  val autoSnapEnabled: Boolean = true,
  val autoSnappedBannerVisible: Boolean = false,
  val cameraPermissionDeniedHint: Boolean = false,
  val errorMessage: String? = null,
) {
  /** True when the photo or question schema has changed since the currently displayed result. */
  val isResultStale: Boolean
    get() =
      evaluationSummary != null &&
        (activePhoto?.id != evaluatedPhotoId || lastRequestJson != evaluatedRequestJson)
}

/**
 * Safe JSON schema builder and parser for multimodal photo compliance using `org.json.JSONObject`
 * (zero string concatenation) with strict length and count bounds.
 */
object PhotoCheckSchemaCodec {
  const val MAX_RULES = 10
  const val MAX_LABEL_CHARS = 48
  const val MAX_STATEMENT_CHARS = 160
  const val MAX_ANCHOR_CHARS = 240
  const val CROSS_MODAL_BINARY_TEMP = 0.018
  const val CROSS_MODAL_RUBRIC_TEMP = 0.022
  const val OVERALL_READINESS_KEY = "overall_readiness"
  const val SUBJECT_PRESENT_KEY = "subject_present"
  const val SUBJECT_PRESENT_THRESHOLD = 0.40f
  const val DEFAULT_NO_FACE_REASON = "No face detected in frame"
  const val PASS_OPTION_KEY = "pass_requirement_met"
  const val FAIL_OPTION_KEY = "fail_requirement_not_met"
  private const val SUBJECT_PASS_KEY = "pass_person"
  private const val LEGACY_SUBJECT_PASS_KEY = "pass_human_face"
  private val SUBJECT_FAIL_KEYS =
    listOf("fail_empty_scene", "fail_object_animal", "fail_text_graphic", "fail_hand_only")
  private const val LEGACY_PASS_OPTION_KEY = "option_a"
  private const val LEGACY_FAIL_OPTION_KEY = "option_b"
  private val NEGATION_PREFIX_REGEX =
    Regex("^(?:no|not|without|zero|free\\s+of)\\s+(.+)$", RegexOption.IGNORE_CASE)

  /** Generates contrasting visual scene anchors for a user-typed plain-English requirement. */
  fun buildAnchorsForStatement(statement: String): Pair<String, String> {
    val clean = statement.trim().take(MAX_STATEMENT_CHARS).trimEnd('.', '!')
    val negMatch = NEGATION_PREFIX_REGEX.find(clean)
    if (negMatch != null) {
      val forbiddenFeature = negMatch.groupValues[1].trim()
      val positive = "Clean portrait or scene with bare natural unobstructed appearance."
      val negative = "Photograph clearly showing $forbiddenFeature visible in the frame."
      return positive.take(MAX_ANCHOR_CHARS) to negative.take(MAX_ANCHOR_CHARS)
    }
    val positive = "Photograph clearly showing $clean."
    val negative = "Unrelated or opposite scene lacking that visual attribute."
    return positive.take(MAX_ANCHOR_CHARS) to negative.take(MAX_ANCHOR_CHARS)
  }

  /**
   * Builds a single-pass MediaPipe `DecisionMaker` JSON schema combining all enabled visual
   * requirement rules (and an optional `1..5` `Score` readiness rubric when configured).
   *
   * Matches the MediaPipe `id_photo` sample schema structure: each rule is compiled as a `choice`
   * question with `prompt = rule.statement`, `normalize_prior = rule.normalizePrior`, and
   * descriptive option keys (`pass_*` vs one or more concrete `fail_*` prototypes) using
   * `DecisionMaker`'s calibrated default temperature.
   */
  fun buildMultimodalSchemaJson(
    domainContext: String,
    readinessPrompt: String,
    readinessRubric: Map<String, String>,
    rules: List<PhotoRequirementRule>,
  ): String {
    val root = JSONObject()
    val trimmedDomain = domainContext.trim().take(MAX_ANCHOR_CHARS)
    if (trimmedDomain.isNotEmpty()) {
      root.put("domain_context", trimmedDomain)
    }

    val questionsObj = JSONObject()
    val enabledRules = rules.filter { it.enabled }.take(MAX_RULES)
    if (enabledRules.isNotEmpty()) {
      val subjObj = JSONObject()
      subjObj.put("type", "choice")
      subjObj.put("prompt", "What is the main subject shown in the image?")
      subjObj.put("normalize_prior", false)
      val subjChoices = JSONArray()
      subjChoices.put(
        JSONObject()
          .put("key", SUBJECT_PASS_KEY)
          .put(
            "description",
            "A human person, man, woman, portrait, selfie, headshot, or person standing outdoors or indoors, with or without glasses, sunglasses, hat, cap, or mask.",
          )
      )
      subjChoices.put(
        JSONObject()
          .put("key", "fail_empty_scene")
          .put(
            "description",
            "An empty room, plain blank wall, ceiling, floor, couch, desk, or empty furniture.",
          )
      )
      subjChoices.put(
        JSONObject()
          .put("key", "fail_object_animal")
          .put(
            "description",
            "A cat, dog, bird, animal, burger, food item, or everyday inanimate object.",
          )
      )
      subjChoices.put(
        JSONObject()
          .put("key", "fail_text_graphic")
          .put(
            "description",
            "Text typography, printed letters, title slide, sign, or document page.",
          )
      )
      subjChoices.put(
        JSONObject()
          .put("key", "fail_hand_only")
          .put("description", "An isolated close-up of a hand, fingers, fist, or thumb gesture.")
      )
      subjObj.put("choices", subjChoices)
      questionsObj.put(SUBJECT_PRESENT_KEY, subjObj)
    }
    for (rule in enabledRules) {
      val qObj = JSONObject()
      qObj.put("type", "choice")
      qObj.put("prompt", rule.statement.trim().take(MAX_STATEMENT_CHARS))
      qObj.put("normalize_prior", rule.normalizePrior)
      val ruleOptions =
        rule.options.ifEmpty {
          listOf(
            PhotoRuleOption(key = PASS_OPTION_KEY, description = rule.positiveAnchor),
            PhotoRuleOption(key = FAIL_OPTION_KEY, description = rule.negativeAnchor),
          )
        }
      val choicesArr = JSONArray()
      for (opt in ruleOptions) {
        choicesArr.put(
          JSONObject()
            .put("key", opt.key.trim().take(MAX_LABEL_CHARS))
            .put("description", opt.description.trim().take(MAX_ANCHOR_CHARS))
        )
      }
      qObj.put("choices", choicesArr)
      questionsObj.put(rule.id, qObj)
    }

    if (readinessRubric.isNotEmpty()) {
      val scoreObj = JSONObject()
      scoreObj.put("type", "score")
      scoreObj.put("prompt", readinessPrompt.trim().take(MAX_STATEMENT_CHARS))
      val rubricArr = JSONArray()
      for ((level, desc) in readinessRubric) {
        rubricArr.put(
          JSONObject()
            .put("key", level.trim())
            .put("description", desc.trim().take(MAX_ANCHOR_CHARS))
        )
      }
      scoreObj.put("rubric", rubricArr)
      questionsObj.put(OVERALL_READINESS_KEY, scoreObj)
    }

    root.put("questions", questionsObj)
    return root.toString(2)
  }

  /**
   * Parses calibrated `DecisionMaker` JSON output into a [PhotoEvaluationSummary].
   *
   * For multi-option rules (such as `eyes_open` or `no_glasses`), computes pairwise binary pass
   * probability against the strongest failure prototype: `binaryPassProb = pPass / (pPass +
   * bestFailProb)`, matching the MediaPipe `id_photo` sample.
   */
  fun parseComplianceJson(
    responseJson: String,
    rules: List<PhotoRequirementRule>,
  ): PhotoEvaluationSummary {
    val root = JSONObject(responseJson)
    val resultsObj = root.optJSONObject("results") ?: root.optJSONObject("answers") ?: JSONObject()

    val evaluations = LinkedHashMap<String, PhotoRuleEvaluation>()
    var passedCount = 0
    var activeCount = 0
    var probabilitySum = 0f

    val subjectPresentProb =
      resultsObj.optJSONObject(SUBJECT_PRESENT_KEY)?.let { subjObj ->
        val probs = subjObj.optJSONObject("probabilities")
        if (probs != null) {
          val pPass =
            when {
              probs.has(SUBJECT_PASS_KEY) -> probs.optDouble(SUBJECT_PASS_KEY, 0.0)
              probs.has(LEGACY_SUBJECT_PASS_KEY) -> probs.optDouble(LEGACY_SUBJECT_PASS_KEY, 0.0)
              probs.has(PASS_OPTION_KEY) -> probs.optDouble(PASS_OPTION_KEY, 0.0)
              else -> subjObj.optDouble("probability", 1.0)
            }
          var bestFail = 0.0
          for (fk in SUBJECT_FAIL_KEYS) {
            if (probs.has(fk)) {
              bestFail = maxOf(bestFail, probs.optDouble(fk, 0.0))
            }
          }
          if (bestFail == 0.0 && probs.has(FAIL_OPTION_KEY)) {
            bestFail = probs.optDouble(FAIL_OPTION_KEY, 0.0)
          }
          val ratio = if (pPass + bestFail > 0.0) pPass / (pPass + bestFail) else pPass
          ratio.toFloat().coerceIn(0f, 1f)
        } else {
          subjObj.optDouble("probability", 1.0).toFloat().coerceIn(0f, 1f)
        }
      }
    val isNoFaceScene = subjectPresentProb != null && subjectPresentProb < SUBJECT_PRESENT_THRESHOLD

    for (rule in rules) {
      if (!rule.enabled) {
        evaluations[rule.id] =
          PhotoRuleEvaluation(
            ruleId = rule.id,
            probabilityPass = 0f,
            confidence = 0f,
            status = PhotoComplianceStatus.SKIPPED,
          )
        continue
      }

      activeCount++
      val rObj = resultsObj.optJSONObject(rule.id)
      if (rObj == null) {
        evaluations[rule.id] =
          PhotoRuleEvaluation(
            ruleId = rule.id,
            probabilityPass = 0f,
            confidence = 0f,
            status = PhotoComplianceStatus.PENDING,
          )
        continue
      }

      val ruleOptions =
        rule.options.ifEmpty {
          listOf(
            PhotoRuleOption(key = PASS_OPTION_KEY, description = rule.positiveAnchor),
            PhotoRuleOption(key = FAIL_OPTION_KEY, description = rule.negativeAnchor),
          )
        }
      val passOption = ruleOptions.first()
      val failOptions = ruleOptions.drop(1)
      val probsObj = rObj.optJSONObject("probabilities")

      val binaryPassProb: Float
      var matchedFailReason = ""
      if (probsObj != null) {
        val pPass =
          when {
            probsObj.has(passOption.key) -> probsObj.optDouble(passOption.key, 0.0)
            probsObj.has(PASS_OPTION_KEY) -> probsObj.optDouble(PASS_OPTION_KEY, 0.0)
            probsObj.has(LEGACY_PASS_OPTION_KEY) -> probsObj.optDouble(LEGACY_PASS_OPTION_KEY, 0.0)
            probsObj.has("pass") -> probsObj.optDouble("pass", 0.0)
            else -> rObj.optDouble("probability", 0.0)
          }
        var bestFailProb = -1.0
        for (failOpt in failOptions) {
          if (probsObj.has(failOpt.key)) {
            val pFail = probsObj.optDouble(failOpt.key, 0.0)
            if (pFail >= bestFailProb) {
              bestFailProb = pFail
              matchedFailReason = failOpt.displayReason
            }
          }
        }
        if (bestFailProb < 0.0) {
          bestFailProb =
            when {
              probsObj.has(FAIL_OPTION_KEY) -> probsObj.optDouble(FAIL_OPTION_KEY, 0.0)
              probsObj.has(LEGACY_FAIL_OPTION_KEY) ->
                probsObj.optDouble(LEGACY_FAIL_OPTION_KEY, 0.0)
              probsObj.has("fail") -> probsObj.optDouble("fail", 0.0)
              else -> 0.0
            }
          matchedFailReason = failOptions.firstOrNull()?.displayReason.orEmpty()
        }
        val ratio =
          if (pPass + bestFailProb > 0.0) {
            pPass / (pPass + bestFailProb)
          } else {
            pPass
          }
        binaryPassProb = ratio.toFloat().coerceIn(0f, 1f)
      } else {
        binaryPassProb = rObj.optDouble("probability", 0.0).toFloat().coerceIn(0f, 1f)
        matchedFailReason = failOptions.firstOrNull()?.displayReason.orEmpty()
      }

      val effectiveProb =
        if (isNoFaceScene) {
          minOf(binaryPassProb, subjectPresentProb ?: 1f)
        } else {
          binaryPassProb
        }
      val conf = rObj.optDouble("confidence", effectiveProb.toDouble()).toFloat().coerceIn(0f, 1f)
      val status =
        if (isNoFaceScene) {
          PhotoComplianceStatus.NEEDS_FIX
        } else {
          PhotoComplianceStatus.fromProbability(effectiveProb)
        }
      if (status == PhotoComplianceStatus.PASS) {
        passedCount++
      }
      val matchedReason =
        when {
          isNoFaceScene -> DEFAULT_NO_FACE_REASON
          status == PhotoComplianceStatus.PASS -> passOption.displayReason
          else -> matchedFailReason
        }
      probabilitySum += effectiveProb
      evaluations[rule.id] =
        PhotoRuleEvaluation(
          ruleId = rule.id,
          probabilityPass = effectiveProb,
          confidence = conf,
          status = status,
          matchedReason = matchedReason,
        )
    }

    val scoreObj = resultsObj.optJSONObject(OVERALL_READINESS_KEY)
    val passRatio =
      if (activeCount > 0) {
        (passedCount.toFloat() / activeCount.toFloat()).coerceIn(0f, 1f)
      } else {
        0f
      }
    val expectedScore =
      scoreObj
        ?.optDouble("expected_score", (1f + 4f * passRatio).toDouble())
        ?.toFloat()
        ?.coerceIn(1f, 5f) ?: (1f + 4f * passRatio).coerceIn(1f, 5f)
    val normalizedRubricReadiness = ((expectedScore - 1f) / 4f).coerceIn(0f, 1f)

    val combinedReadiness =
      if (activeCount > 0) {
        if (scoreObj != null) {
          val meanRuleProb = (probabilitySum / activeCount.toFloat()).coerceIn(0f, 1f)
          (0.65f * meanRuleProb + 0.35f * normalizedRubricReadiness).coerceIn(0f, 1f)
        } else {
          passRatio
        }
      } else {
        normalizedRubricReadiness
      }

    return PhotoEvaluationSummary(
      passedCount = passedCount,
      activeCount = activeCount,
      expectedReadinessScore = expectedScore,
      readinessPercent = (combinedReadiness * 100f).roundToInt().coerceIn(0, 100),
      ruleEvaluations = evaluations,
    )
  }

  const val MAX_SAVED_CUSTOM_RULES = 24
  const val MAX_SAVED_PACKS = 20

  fun serializeSavedRules(rules: List<QuickRequirementIdea>): String {
    val arr = JSONArray()
    for (rule in rules.take(MAX_SAVED_CUSTOM_RULES)) {
      arr.put(
        JSONObject()
          .put("label", rule.label.take(MAX_LABEL_CHARS))
          .put("statement", rule.statement.take(MAX_STATEMENT_CHARS))
          .put("positiveAnchor", rule.positiveAnchor.take(MAX_ANCHOR_CHARS))
          .put("negativeAnchor", rule.negativeAnchor.take(MAX_ANCHOR_CHARS))
      )
    }
    return arr.toString()
  }

  fun deserializeSavedRules(rawJson: String): List<QuickRequirementIdea> {
    if (rawJson.isBlank()) return emptyList()
    return runCatching {
        val arr = JSONArray(rawJson)
        val out = mutableListOf<QuickRequirementIdea>()
        for (i in 0 until arr.length().coerceAtMost(MAX_SAVED_CUSTOM_RULES)) {
          val obj = arr.optJSONObject(i) ?: continue
          val statement = obj.optString("statement").trim().take(MAX_STATEMENT_CHARS)
          if (statement.isEmpty()) continue
          val label = obj.optString("label").trim().ifEmpty { statement }.take(MAX_LABEL_CHARS)
          val (autoPos, autoNeg) = buildAnchorsForStatement(statement)
          val pos =
            obj.optString("positiveAnchor").trim().ifEmpty { autoPos }.take(MAX_ANCHOR_CHARS)
          val neg =
            obj.optString("negativeAnchor").trim().ifEmpty { autoNeg }.take(MAX_ANCHOR_CHARS)
          out.add(QuickRequirementIdea(label, statement, pos, neg))
        }
        out
      }
      .getOrDefault(emptyList())
  }

  fun serializeSavedPacks(packs: List<PhotoRulePack>): String {
    val arr = JSONArray()
    for (pack in packs.take(MAX_SAVED_PACKS)) {
      val pObj =
        JSONObject()
          .put("id", pack.id.take(MAX_LABEL_CHARS))
          .put("label", pack.label.take(MAX_LABEL_CHARS))
          .put("domainContext", pack.domainContext.take(MAX_ANCHOR_CHARS))
          .put("readinessPrompt", pack.readinessPrompt.take(MAX_STATEMENT_CHARS))
          .put("defaultSampleId", pack.defaultSampleId.take(MAX_LABEL_CHARS))

      val rubricObj = JSONObject()
      for ((k, v) in pack.readinessRubric) {
        rubricObj.put(k.take(12), v.take(MAX_ANCHOR_CHARS))
      }
      pObj.put("readinessRubric", rubricObj)

      val rulesArr = JSONArray()
      for (r in pack.rules.take(MAX_RULES)) {
        val optionsArr = JSONArray()
        for (opt in r.options) {
          optionsArr.put(
            JSONObject()
              .put("key", opt.key.take(MAX_LABEL_CHARS))
              .put("description", opt.description.take(MAX_ANCHOR_CHARS))
              .put("displayReason", opt.displayReason.take(MAX_LABEL_CHARS))
          )
        }
        rulesArr.put(
          JSONObject()
            .put("id", r.id.take(MAX_LABEL_CHARS))
            .put("label", r.label.take(MAX_LABEL_CHARS))
            .put("statement", r.statement.take(MAX_STATEMENT_CHARS))
            .put("positiveAnchor", r.positiveAnchor.take(MAX_ANCHOR_CHARS))
            .put("negativeAnchor", r.negativeAnchor.take(MAX_ANCHOR_CHARS))
            .put("enabled", r.enabled)
            .put("isCustom", r.isCustom)
            .put("normalizePrior", r.normalizePrior)
            .put("options", optionsArr)
        )
      }
      pObj.put("rules", rulesArr)
      arr.put(pObj)
    }
    return arr.toString()
  }

  fun deserializeSavedPacks(rawJson: String): List<PhotoRulePack> {
    if (rawJson.isBlank()) return emptyList()
    return runCatching {
        val arr = JSONArray(rawJson)
        val out = mutableListOf<PhotoRulePack>()
        for (i in 0 until arr.length().coerceAtMost(MAX_SAVED_PACKS)) {
          val pObj = arr.optJSONObject(i) ?: continue
          val id = pObj.optString("id").trim().take(MAX_LABEL_CHARS)
          val label = pObj.optString("label").trim().take(MAX_LABEL_CHARS)
          if (id.isEmpty() || label.isEmpty()) continue

          val rubricMap = LinkedHashMap<String, String>()
          val rubricObj = pObj.optJSONObject("readinessRubric")
          if (rubricObj != null) {
            val keys = rubricObj.keys()
            while (keys.hasNext()) {
              val k = keys.next()
              rubricMap[k] = rubricObj.optString(k).trim().take(MAX_ANCHOR_CHARS)
            }
          }

          val rules = mutableListOf<PhotoRequirementRule>()
          val rulesArr = pObj.optJSONArray("rules")
          if (rulesArr != null) {
            for (rIdx in 0 until rulesArr.length().coerceAtMost(MAX_RULES)) {
              val rObj = rulesArr.optJSONObject(rIdx) ?: continue
              val rId = rObj.optString("id").trim().ifEmpty { "rule_${rIdx + 1}" }
              val statement = rObj.optString("statement").trim().take(MAX_STATEMENT_CHARS)
              if (statement.isEmpty()) continue
              val rLabel =
                rObj.optString("label").trim().ifEmpty { statement }.take(MAX_LABEL_CHARS)
              val (autoPos, autoNeg) = buildAnchorsForStatement(statement)
              val pos = rObj.optString("positiveAnchor").trim().ifEmpty { autoPos }
              val neg = rObj.optString("negativeAnchor").trim().ifEmpty { autoNeg }
              val parsedOptions = mutableListOf<PhotoRuleOption>()
              val optionsArr = rObj.optJSONArray("options")
              if (optionsArr != null) {
                for (oIdx in 0 until optionsArr.length()) {
                  val oObj = optionsArr.optJSONObject(oIdx) ?: continue
                  val oKey = oObj.optString("key").trim().take(MAX_LABEL_CHARS)
                  val oDesc = oObj.optString("description").trim().take(MAX_ANCHOR_CHARS)
                  if (oKey.isNotEmpty() && oDesc.isNotEmpty()) {
                    parsedOptions.add(
                      PhotoRuleOption(
                        key = oKey,
                        description = oDesc,
                        displayReason = oObj.optString("displayReason").trim().take(MAX_LABEL_CHARS),
                      )
                    )
                  }
                }
              }
              val effectiveOptions = parsedOptions.ifEmpty {
                listOf(
                  PhotoRuleOption(key = PASS_OPTION_KEY, description = pos),
                  PhotoRuleOption(key = FAIL_OPTION_KEY, description = neg),
                )
              }
              rules.add(
                PhotoRequirementRule(
                  id = rId,
                  label = rLabel,
                  statement = statement,
                  positiveAnchor = pos,
                  negativeAnchor = neg,
                  enabled = rObj.optBoolean("enabled", true),
                  isCustom = rObj.optBoolean("isCustom", false),
                  normalizePrior = rObj.optBoolean("normalizePrior", false),
                  options = effectiveOptions,
                )
              )
            }
          }

          if (rules.isNotEmpty()) {
            out.add(
              PhotoRulePack(
                id = id,
                label = label,
                domainContext = pObj.optString("domainContext").trim().take(MAX_ANCHOR_CHARS),
                readinessPrompt =
                  pObj.optString("readinessPrompt").trim().take(MAX_STATEMENT_CHARS),
                readinessRubric = rubricMap,
                rules = rules,
                defaultSampleId =
                  pObj.optString("defaultSampleId").trim().ifEmpty {
                    PhotoCheckRulePacks.SAMPLE_COMPLIANT_1
                  },
                isUserSaved = true,
              )
            )
          }
        }
        out
      }
      .getOrDefault(emptyList())
  }

  const val DEFAULT_CAMERA_SHAKE_REASON = "Camera shake — hold steady"
  const val DEFAULT_BLURRY_FRAME_REASON = "Blurry — hold phone steady"

  /**
   * Enforces pixel-level sharpness and inter-frame motion stability on [summary] so blurry or
   * camera-shaken frames do not falsely pass compliance.
   */
  fun applyFrameQualityGuard(
    summary: PhotoEvaluationSummary,
    rules: List<PhotoRequirementRule>,
    quality: PhotoFrameQualityReport,
    cameraShakeReason: String = DEFAULT_CAMERA_SHAKE_REASON,
    blurryFrameReason: String = DEFAULT_BLURRY_FRAME_REASON,
  ): PhotoEvaluationSummary {
    if (quality.isCrispAndSteady) return summary
    val enabledRules = rules.filter { it.enabled }
    if (enabledRules.isEmpty()) return summary

    val updatedEvals = LinkedHashMap(summary.ruleEvaluations)
    if (!quality.isSteady) {
      val targetId =
        enabledRules.firstOrNull { it.id == "shoulders_visible" }?.id ?: enabledRules.first().id
      val prev = updatedEvals[targetId]
      if (prev != null && prev.status != PhotoComplianceStatus.SKIPPED) {
        updatedEvals[targetId] =
          prev.copy(
            probabilityPass = min(prev.probabilityPass, 0.24f),
            status = PhotoComplianceStatus.NEEDS_FIX,
            matchedReason = cameraShakeReason,
          )
      }
    }
    if (!quality.isSharp) {
      val targetId =
        enabledRules.firstOrNull { it.id == "eyes_open" }?.id
          ?: enabledRules.lastOrNull()?.id
          ?: enabledRules.first().id
      val prev = updatedEvals[targetId]
      if (prev != null && prev.status != PhotoComplianceStatus.SKIPPED) {
        updatedEvals[targetId] =
          prev.copy(
            probabilityPass = min(prev.probabilityPass, 0.22f),
            status = PhotoComplianceStatus.NEEDS_FIX,
            matchedReason = blurryFrameReason,
          )
      }
    }

    val newPassedCount = enabledRules.count { rule ->
      updatedEvals[rule.id]?.status == PhotoComplianceStatus.PASS
    }
    val activeCount = enabledRules.size
    val newReadinessPercent =
      if (activeCount > 0) {
        min(
          summary.readinessPercent,
          ((newPassedCount.toFloat() / activeCount.toFloat()) * 100f).roundToInt(),
        )
      } else {
        0
      }
    return summary.copy(
      passedCount = newPassedCount,
      readinessPercent = newReadinessPercent,
      ruleEvaluations = updatedEvals,
    )
  }
}
