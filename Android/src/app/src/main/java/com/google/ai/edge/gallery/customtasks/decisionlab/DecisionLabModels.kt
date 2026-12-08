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

import java.util.Locale
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Supported Decision API question primitives (`YesNo`, `Choice`, `Score`). */
enum class DecisionQuestionType(val wireType: String, val displayLabel: String) {
  YES_NO(wireType = "yes_no", displayLabel = "Yes / No"),
  CHOICE(wireType = "choice", displayLabel = "Choice"),
  SCORE(wireType = "score", displayLabel = "Score (1–5)");

  companion object {
    fun fromWireType(wire: String): DecisionQuestionType {
      return entries.firstOrNull { it.wireType == wire } ?: CHOICE
    }
  }
}

/** A single prototype anchor `(key, description)` used by `Choice` or `Score` questions. */
data class DecisionOptionSpec(val key: String, val description: String, val label: String = "") {
  /** Human-readable label shown in UI rows and probability breakdowns. */
  val displayLabel: String
    get() = label.ifBlank { description.ifBlank { key } }
}

/** A single Decision API question evaluated in the multi-question schema pass. */
data class DecisionQuestionSpec(
  val id: String,
  val label: String,
  val type: DecisionQuestionType,
  val prompt: String,
  val options: List<DecisionOptionSpec> = emptyList(),
  val enabled: Boolean = true,
  val isCustom: Boolean = false,
  val normalizePrior: Boolean? = null,
  val positiveDescription: String = "",
  val negativeDescription: String = "",
)

/** A single bar in a calibrated probability breakdown. */
data class DecisionProbabilityBar(val label: String, val probability: Float, val isWinner: Boolean)

/** Calibrated evaluation output for one `DecisionQuestionSpec`. */
data class DecisionQuestionResult(
  val questionId: String,
  val type: DecisionQuestionType,
  val selectedKey: String,
  val primaryBadge: String,
  val expectedScore: Float? = null,
  val confidence: Float,
  val probabilities: List<DecisionProbabilityBar>,
)

/** Safe JSON schema builder and parser using `org.json.JSONObject` (no string interpolation). */
object DecisionLabSchemaCodec {
  const val MAX_DOMAIN_CONTEXT_CHARS = 300
  const val MAX_INPUT_TEXT_CHARS = 2000
  const val MAX_QUESTIONS = 10
  const val MAX_LABEL_CHARS = 48
  const val MAX_PROMPT_CHARS = 160
  const val MAX_OPTION_KEY_CHARS = 32
  const val MAX_OPTION_DESC_CHARS = 160
  const val MAX_OPTIONS_PER_QUESTION = 8
  const val MIN_MULTI_OPTION_COUNT = 2
  const val MAX_CHOICE_OPTIONS = 26
  const val MAX_SCORE_LEVELS = 10

  /**
   * Builds a canonical MediaPipe `DecisionMaker` JSON schema from `domainContext` and `questions`.
   */
  fun buildRequestJson(domainContext: String, questions: List<DecisionQuestionSpec>): String {
    val root = JSONObject()
    val trimmedDomain = domainContext.trim().take(MAX_DOMAIN_CONTEXT_CHARS)
    if (trimmedDomain.isNotEmpty()) {
      root.put("domain_context", trimmedDomain)
    }

    val questionsObj = JSONObject()
    val enabledQuestions = questions.filter { it.enabled }.take(MAX_QUESTIONS)
    for (q in enabledQuestions) {
      val qObj = JSONObject()
      qObj.put("type", q.type.wireType)
      qObj.put("prompt", q.prompt.trim().take(MAX_PROMPT_CHARS))
      if (q.normalizePrior != null) {
        qObj.put("normalize_prior", q.normalizePrior)
      }
      when (q.type) {
        DecisionQuestionType.YES_NO -> {
          val yesDesc =
            (if (q.options.size >= 2) q.options[0].description else q.positiveDescription)
              .trim()
              .take(MAX_OPTION_DESC_CHARS)
          val noDesc =
            (if (q.options.size >= 2) q.options[1].description else q.negativeDescription)
              .trim()
              .take(MAX_OPTION_DESC_CHARS)
          if (yesDesc.isNotEmpty()) {
            qObj.put("yes_description", yesDesc)
          }
          if (noDesc.isNotEmpty()) {
            qObj.put("no_description", noDesc)
          }
        }
        DecisionQuestionType.CHOICE -> {
          val choicesArr = JSONArray()
          val seenKeys = mutableSetOf<String>()
          val boundedOptions = q.options.take(MAX_CHOICE_OPTIONS)
          for ((index, opt) in boundedOptions.withIndex()) {
            val optKey = uniqueOptionKey(opt.key, index, seenKeys)
            val optObj = JSONObject()
            optObj.put("key", optKey)
            optObj.put("description", opt.description.trim().take(MAX_OPTION_DESC_CHARS))
            choicesArr.put(optObj)
          }
          qObj.put("choices", choicesArr)
        }
        DecisionQuestionType.SCORE -> {
          val rubricArr = JSONArray()
          val boundedOptions = q.options.take(MAX_SCORE_LEVELS)
          for (opt in boundedOptions) {
            val optObj = JSONObject()
            optObj.put("key", opt.key.trim().take(MAX_OPTION_KEY_CHARS))
            optObj.put("description", opt.description.trim().take(MAX_OPTION_DESC_CHARS))
            rubricArr.put(optObj)
          }
          qObj.put("rubric", rubricArr)
        }
      }
      questionsObj.put(sanitizeIdentifier(q.id), qObj)
    }
    root.put("questions", questionsObj)
    return root.toString(2)
  }

  /**
   * Parses the calibrated `DecisionMaker` JSON response against the active `questions`.
   *
   * Supports both the flat wire format (`{"results": {"q_id": {"type": "yes_no", ...}}}`) and the
   * nested variant (`{"answers": {"q_id": {"yes_no_result": {...}}}}`).
   */
  fun parseResultsJson(
    responseJson: String,
    questions: List<DecisionQuestionSpec>,
  ): Map<String, DecisionQuestionResult> {
    if (responseJson.isBlank()) {
      return emptyMap()
    }
    val root = JSONObject(responseJson)
    val resultsContainer = root.optJSONObject("results") ?: root.optJSONObject("answers") ?: root

    val parsed = LinkedHashMap<String, DecisionQuestionResult>()
    for (q in questions) {
      if (!q.enabled) continue
      val key = sanitizeIdentifier(q.id)
      val rObj =
        resultsContainer.optJSONObject(key) ?: resultsContainer.optJSONObject(q.id) ?: continue
      val result = parseSingleQuestionResult(q, rObj)
      if (result != null) {
        parsed[q.id] = result
      }
    }
    return parsed
  }

  private fun parseSingleQuestionResult(
    spec: DecisionQuestionSpec,
    rObj: JSONObject,
  ): DecisionQuestionResult? {
    return when (spec.type) {
      DecisionQuestionType.YES_NO -> {
        val inner = rObj.optJSONObject("yes_no_result") ?: rObj
        val isYes =
          if (inner.has("answer")) {
            inner.optBoolean("answer", false)
          } else {
            inner.optString("selected_key", "").equals("yes", ignoreCase = true)
          }
        val probsObj = inner.optJSONObject("probabilities")
        val pYes: Float
        val pNo: Float
        if (probsObj != null) {
          pYes = probsObj.optDouble("yes", if (isYes) 1.0 else 0.0).toFloat().coerceIn(0f, 1f)
          pNo = probsObj.optDouble("no", (1.0f - pYes).toDouble()).toFloat().coerceIn(0f, 1f)
        } else {
          val rawProb = inner.optDouble("probability", 0.5).toFloat().coerceIn(0f, 1f)
          pYes = if (isYes) rawProb else (1f - rawProb)
          pNo = 1f - pYes
        }
        val winnerProb = if (isYes) pYes else pNo
        val conf = inner.optDouble("confidence", winnerProb.toDouble()).toFloat().coerceIn(0f, 1f)
        val pct = (winnerProb * 100f).roundToInt()
        val winnerLabel = if (isYes) "YES" else "NO"
        DecisionQuestionResult(
          questionId = spec.id,
          type = DecisionQuestionType.YES_NO,
          selectedKey = if (isYes) "yes" else "no",
          primaryBadge = "$winnerLabel · $pct%",
          expectedScore = null,
          confidence = conf,
          probabilities =
            listOf(
              DecisionProbabilityBar(label = "yes", probability = pYes, isWinner = isYes),
              DecisionProbabilityBar(label = "no", probability = pNo, isWinner = !isYes),
            ),
        )
      }

      DecisionQuestionType.CHOICE -> {
        val inner = rObj.optJSONObject("choice_result") ?: rObj
        val probsObj = inner.optJSONObject("probabilities")
        val rawSelected = inner.optString("selected_key", "")
        val bars = mutableListOf<DecisionProbabilityBar>()
        var bestKey = rawSelected
        var bestProb = -1f

        if (probsObj != null) {
          val orderedKeys =
            if (spec.options.isNotEmpty()) {
              val seenKeys = mutableSetOf<String>()
              spec.options.take(MAX_CHOICE_OPTIONS).mapIndexed { index, opt ->
                uniqueOptionKey(opt.key, index, seenKeys)
              }
            } else {
              val iter = probsObj.keys()
              val kList = mutableListOf<String>()
              while (iter.hasNext()) kList.add(iter.next())
              kList
            }
          for (k in orderedKeys) {
            val p = probsObj.optDouble(k, 0.0).toFloat().coerceIn(0f, 1f)
            if (p > bestProb) {
              bestProb = p
              if (rawSelected.isEmpty()) bestKey = k
            }
          }
          if (bestKey.isEmpty() && orderedKeys.isNotEmpty()) {
            bestKey = orderedKeys.first()
          }
          for (k in orderedKeys) {
            val p = probsObj.optDouble(k, 0.0).toFloat().coerceIn(0f, 1f)
            bars.add(DecisionProbabilityBar(label = k, probability = p, isWinner = (k == bestKey)))
          }
        } else {
          val fallbackProb = inner.optDouble("probability", 1.0).toFloat().coerceIn(0f, 1f)
          bestProb = fallbackProb
          if (bestKey.isNotEmpty()) {
            bars.add(
              DecisionProbabilityBar(label = bestKey, probability = fallbackProb, isWinner = true)
            )
          }
        }

        val winnerBar = bars.firstOrNull { it.isWinner } ?: bars.maxByOrNull { it.probability }
        val winnerProb = (winnerBar?.probability ?: bestProb.coerceAtLeast(0f)).coerceIn(0f, 1f)
        val conf = inner.optDouble("confidence", winnerProb.toDouble()).toFloat().coerceIn(0f, 1f)
        val pct = (winnerProb * 100f).roundToInt()
        DecisionQuestionResult(
          questionId = spec.id,
          type = DecisionQuestionType.CHOICE,
          selectedKey = bestKey,
          primaryBadge = "$bestKey · $pct%",
          expectedScore = null,
          confidence = conf,
          probabilities = bars,
        )
      }

      DecisionQuestionType.SCORE -> {
        val inner = rObj.optJSONObject("score_result") ?: rObj
        val numericLevels = spec.options.mapNotNull { it.key.trim().toFloatOrNull() }
        val minScore = numericLevels.minOrNull() ?: 1f
        val maxScore =
          numericLevels.maxOrNull()?.takeIf { it > minScore }
            ?: if (spec.options.isNotEmpty()) spec.options.size.coerceAtLeast(2).toFloat() else 5f
        val expected =
          inner
            .optDouble("expected_score", ((minScore + maxScore) / 2f).toDouble())
            .toFloat()
            .coerceIn(minScore, maxScore)
        val selectedKey =
          inner.optString("selected_key", "").ifEmpty {
            inner.optInt("best_level", expected.roundToInt()).toString()
          }
        val conf = inner.optDouble("confidence", 0.5).toFloat().coerceIn(0f, 1f)
        val bars = mutableListOf<DecisionProbabilityBar>()
        val probsObj = inner.optJSONObject("probabilities")
        val probsArr = inner.optJSONArray("probabilities")
        when {
          probsObj != null -> {
            val keys =
              if (spec.options.isNotEmpty()) {
                spec.options.map { it.key.trim() }
              } else {
                listOf("1", "2", "3", "4", "5")
              }
            for (k in keys) {
              val p = probsObj.optDouble(k, 0.0).toFloat().coerceIn(0f, 1f)
              bars.add(
                DecisionProbabilityBar(label = k, probability = p, isWinner = (k == selectedKey))
              )
            }
          }
          probsArr != null -> {
            for (i in 0 until probsArr.length()) {
              val levelKey =
                spec.options.getOrNull(i)?.key?.trim().orEmpty().ifEmpty { (i + 1).toString() }
              val p = probsArr.optDouble(i, 0.0).toFloat().coerceIn(0f, 1f)
              bars.add(
                DecisionProbabilityBar(
                  label = levelKey,
                  probability = p,
                  isWinner = (levelKey == selectedKey),
                )
              )
            }
          }
        }
        val formattedScore = String.format(Locale.US, "%.1f / %.0f", expected, maxScore)
        DecisionQuestionResult(
          questionId = spec.id,
          type = DecisionQuestionType.SCORE,
          selectedKey = selectedKey,
          primaryBadge = formattedScore,
          expectedScore = expected,
          confidence = conf,
          probabilities = bars,
        )
      }
    }
  }

  /** Pretty-prints a raw JSON string with 2-space indentation, or returns it unchanged on error. */
  fun prettyPrintJson(rawJson: String): String {
    if (rawJson.isBlank()) return ""
    return try {
      JSONObject(rawJson).toString(2)
    } catch (_: JSONException) {
      rawJson
    }
  }

  /**
   * Returns a sanitized choice option key capped at [MAX_OPTION_KEY_CHARS] and unique in
   * [seenKeys].
   */
  fun uniqueOptionKey(rawKey: String, index: Int, seenKeys: MutableSet<String>): String {
    val base = sanitizeIdentifier(rawKey).take(MAX_OPTION_KEY_CHARS)
    if (seenKeys.add(base)) return base
    var suffixIndex = index + 1
    while (true) {
      val suffix = "_$suffixIndex"
      val prefixLen = (MAX_OPTION_KEY_CHARS - suffix.length).coerceAtLeast(1)
      val candidate = "${base.take(prefixLen)}$suffix"
      if (seenKeys.add(candidate)) return candidate
      suffixIndex++
    }
  }

  /** Normalizes user-provided keys into snake_case identifiers. */
  fun sanitizeIdentifier(raw: String): String {
    val cleaned = raw.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9_]+"), "_").trim('_')
    return cleaned.ifEmpty { "item" }
  }

  /** Formats snake_case or kebab-case schema keys into readable labels. */
  fun humanizeKey(rawKey: String): String {
    val words =
      rawKey.trim().replace('_', ' ').replace('-', ' ').split(Regex("\\s+")).filter {
        it.isNotBlank()
      }
    if (words.isEmpty()) return rawKey.trim()
    return words
      .mapIndexed { index, word ->
        if (index == 0) word.replaceFirstChar { it.titlecase(Locale.US) }
        else word.lowercase(Locale.US)
      }
      .joinToString(" ")
  }
}
