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

import com.google.mlkit.genai.decision.BooleanQuestion
import com.google.mlkit.genai.decision.BooleanResult
import com.google.mlkit.genai.decision.ChoiceQuestion
import com.google.mlkit.genai.decision.ChoiceResult
import com.google.mlkit.genai.decision.DecisionResponse
import com.google.mlkit.genai.decision.Question
import com.google.mlkit.genai.decision.ScoreQuestion
import com.google.mlkit.genai.decision.ScoreResult
import kotlin.math.roundToLong
import org.json.JSONArray
import org.json.JSONObject

/**
 * A Decision Lab JSON schema translated into the questions of the ML Kit GenAI Decision API.
 *
 * @property questions The ML Kit questions, in the order they appear in the JSON schema.
 * @property scoreLevelKeys For each score question id, the rubric keys of its levels from the
 *   lowest to the highest level (for example `"1".."5"`). ML Kit identifies a level only by its
 *   index, so these keys are kept to name the levels again in the JSON response.
 * @property choiceOptionKeys For each choice question id whose option descriptions were promoted to
 *   clean prompt labels, maps the prompt label back to the original JSON wire key (for example
 *   `"pass_open"`).
 */
internal data class AiCoreDecisionSchema(
  val questions: List<Question>,
  val scoreLevelKeys: Map<String, List<String>>,
  val choiceOptionKeys: Map<String, Map<String, String>> = emptyMap(),
)

/**
 * Bridges the JSON contract of the Decision Lab demos and the typed ML Kit GenAI Decision API.
 *
 * The Decision Lab screens (Text, Photo ID Check and AI Dino Run) were written against MediaPipe's
 * `DecisionMaker`, which takes a JSON schema of questions and returns a JSON document of results.
 * Translating at this boundary lets the same screens and parsers run on ML Kit unchanged.
 *
 * Some schema fields have no ML Kit counterpart:
 * - `domain_context` is prepended to the text of every question, because ML Kit has no field for
 *   instructions that are shared by all questions.
 * - `normalize_prior` and `temperature` are ignored, because calibration is owned by AICore.
 *
 * The built-in demo questions are also reworded for Gemini Nano (see [AiCoreDecisionPrompts]).
 * [toRequestJson] applies all of this to a schema and returns the request in the same JSON format,
 * which is what the screens show as the request.
 */
internal object AiCoreDecisionAdapter {
  /**
   * Question text used when the schema has neither a prompt nor a domain context. ML Kit rejects
   * blank questions, while MediaPipe accepts them (the AI Dino Run vision schema relies on that).
   */
  const val DEFAULT_QUESTION_TEXT = "Which option best describes the input?"

  /** Spaces per indentation level of the request JSON, which is shown in the app. */
  private const val REQUEST_JSON_INDENT_SPACES = 2

  /** Number of decimal places kept for the probabilities written to the JSON response. */
  private const val PROBABILITY_ROUNDING_SCALE = 10_000.0

  /**
   * Translates a Decision Lab JSON schema into ML Kit questions, field by field.
   *
   * It rewords nothing: [toRequestJson] prepares the schema that is translated here, so that the
   * request shown in the app and the questions that are sent say the same.
   *
   * @throws IllegalArgumentException if the schema has no questions, uses an unknown question type,
   *   or a question violates an ML Kit limit (for example a choice with a single option).
   * @throws org.json.JSONException if [schemaJson] is not a JSON object.
   */
  fun parseSchema(schemaJson: String): AiCoreDecisionSchema {
    val root = JSONObject(schemaJson)
    val domainContext = root.optString("domain_context").trim()
    val questionsObject = root.optJSONObject("questions")
    require(questionsObject != null && questionsObject.length() > 0) {
      "The decision schema has no questions."
    }

    val questions = mutableListOf<Question>()
    val scoreLevelKeys = LinkedHashMap<String, List<String>>()
    val choiceOptionKeys = LinkedHashMap<String, Map<String, String>>()
    for (questionId in questionsObject.keys()) {
      val questionObject = questionsObject.optJSONObject(questionId) ?: continue
      val questionText = buildQuestionText(domainContext, questionObject.optString("prompt"))
      val wireType = questionObject.optString("type")
      when (questionTypeOf(wireType)) {
        DecisionQuestionType.YES_NO ->
          questions.add(
            BooleanQuestion(
              id = questionId,
              question = questionText,
              trueDescription = questionObject.optNonBlankString("yes_description"),
              falseDescription = questionObject.optNonBlankString("no_description"),
            )
          )
        DecisionQuestionType.CHOICE -> {
          val choices = parseKeyedDescriptions(questionObject.optJSONArray("choices"))
          val (mlKitOptions, labelToKey) = toChoiceOptions(choices)
          if (labelToKey.isNotEmpty()) {
            choiceOptionKeys[questionId] = labelToKey
          }
          questions.add(ChoiceQuestion(questionId, questionText, mlKitOptions))
        }
        DecisionQuestionType.SCORE -> {
          val rubric = parseKeyedDescriptions(questionObject.optJSONArray("rubric"))
          scoreLevelKeys[questionId] = rubric.map { it.key }
          questions.add(
            ScoreQuestion(
              questionId,
              questionText,
              // ML Kit requires a description for every level; fall back to the level's key.
              rubric.map { ScoreQuestion.Level(it.description.ifBlank { it.key }) },
            )
          )
        }
        null ->
          throw IllegalArgumentException(
            "Unsupported decision question type '$wireType' for question '$questionId'."
          )
      }
    }
    return AiCoreDecisionSchema(questions, scoreLevelKeys, choiceOptionKeys)
  }

  /**
   * Returns the request that is sent to Gemini Nano for the Decision Lab schema [schemaJson], in
   * the same JSON format.
   *
   * [parseSchema] translates the returned JSON field by field, so the screens show it as the
   * request. It differs from [schemaJson] in three ways:
   * - A built-in Photo ID Check rule and the vision question of AI Dino Run get the prompt and the
   *   options of [AiCoreDecisionPrompts].
   * - A question without a prompt gets [DEFAULT_QUESTION_TEXT], unless the schema has a domain
   *   context.
   * - Fields that are not sent, such as `temperature` and `normalize_prior`, are left out.
   *
   * Two parts of the returned JSON reach the model in another form: `domain_context` is sent as the
   * start of every question, and the `key` of a choice stays in the app when every choice of the
   * question has a description of its own (the model then sees the description as the option).
   *
   * Applying this function to its own result returns that result unchanged.
   *
   * @throws IllegalArgumentException if the schema has no questions or uses an unknown question
   *   type.
   * @throws org.json.JSONException if [schemaJson] is not a JSON object.
   */
  fun toRequestJson(schemaJson: String): String {
    val root = JSONObject(schemaJson)
    val domainContext = root.optString("domain_context").trim()
    val questionsObject = root.optJSONObject("questions")
    require(questionsObject != null && questionsObject.length() > 0) {
      "The decision schema has no questions."
    }

    val hasDomainContext = domainContext.isNotEmpty()
    val requestQuestions = JSONObject()
    for (questionId in questionsObject.keys()) {
      val questionObject = questionsObject.optJSONObject(questionId) ?: continue
      requestQuestions.put(
        questionId,
        toRequestQuestion(questionId, questionObject, hasDomainContext),
      )
    }
    val request = JSONObject()
    if (hasDomainContext) {
      request.put("domain_context", domainContext)
    }
    return request.put("questions", requestQuestions).toString(REQUEST_JSON_INDENT_SPACES)
  }

  /**
   * Returns the question [questionId] as it is sent: only the fields that [parseSchema] reads, with
   * the wording of [AiCoreDecisionPrompts] where it applies.
   */
  private fun toRequestQuestion(
    questionId: String,
    question: JSONObject,
    hasDomainContext: Boolean,
  ): JSONObject {
    val wireType = question.optString("type")
    val prompt = question.optString("prompt").trim()
    val request = JSONObject().put("type", wireType)
    when (questionTypeOf(wireType)) {
      DecisionQuestionType.YES_NO -> {
        request.put("prompt", promptToSend(prompt, hasDomainContext))
        val yesDescription = question.optNonBlankString("yes_description")
        if (yesDescription != null) {
          request.put("yes_description", yesDescription)
        }
        val noDescription = question.optNonBlankString("no_description")
        if (noDescription != null) {
          request.put("no_description", noDescription)
        }
      }
      DecisionQuestionType.CHOICE -> {
        val choices = parseKeyedDescriptions(question.optJSONArray("choices"))
        val tailored =
          AiCoreDecisionPrompts.tailoredChoiceFor(questionId, prompt, choices.map { it.key })
        request.put("prompt", promptToSend(tailored?.prompt ?: prompt, hasDomainContext))
        request.put("choices", keyedDescriptionsToJson(tailored?.options ?: choices))
      }
      DecisionQuestionType.SCORE -> {
        // ML Kit requires a description for every level; a level without one is sent as its key.
        val rubric =
          parseKeyedDescriptions(question.optJSONArray("rubric")).map {
            DecisionOptionSpec(it.key, it.description.ifBlank { it.key })
          }
        request.put("prompt", promptToSend(prompt, hasDomainContext))
        request.put("rubric", keyedDescriptionsToJson(rubric))
      }
      null ->
        throw IllegalArgumentException(
          "Unsupported decision question type '$wireType' for question '$questionId'."
        )
    }
    return request
  }

  /**
   * Returns the prompt to send for a question: [prompt] itself, or [DEFAULT_QUESTION_TEXT] when the
   * question would otherwise have no text at all, which ML Kit rejects.
   */
  private fun promptToSend(prompt: String, hasDomainContext: Boolean): String =
    if (prompt.isEmpty() && !hasDomainContext) DEFAULT_QUESTION_TEXT else prompt

  /** Writes [entries] as a JSON array of `{"key": ..., "description": ...}` objects. */
  private fun keyedDescriptionsToJson(entries: List<DecisionOptionSpec>): JSONArray {
    val array = JSONArray()
    for (entry in entries) {
      array.put(JSONObject().put("key", entry.key).put("description", entry.description))
    }
    return array
  }

  /**
   * Writes [response] in the flat MediaPipe result format that the Decision Lab parsers read:
   * `{"results": {"<question id>": {"type": ..., "selected_key": ..., "probabilities": {...}}}}`.
   *
   * Questions of [schema] without a result in [response] are left out, which the parsers treat as a
   * pending question.
   */
  fun toResponseJson(schema: AiCoreDecisionSchema, response: DecisionResponse): String {
    val results = JSONObject()
    for (question in schema.questions) {
      val resultObject =
        when (question) {
          is BooleanQuestion -> response.booleanResult(question.id)?.let(::booleanResultToJson)
          is ChoiceQuestion ->
            response.choiceResult(question.id)?.let { result ->
              choiceResultToJson(result, schema.choiceOptionKeys[question.id].orEmpty())
            }
          is ScoreQuestion ->
            response.scoreResult(question.id)?.let { result ->
              scoreResultToJson(result, schema.scoreLevelKeys[question.id].orEmpty())
            }
        // A question without a result is left out of the response.
        } ?: continue
      results.put(question.id, resultObject)
    }
    return JSONObject().put("results", results).toString()
  }

  /**
   * Returns the question type that a schema calls [wireType], or `null` if there is none. Every
   * type has a wire name of its own, so at most one type matches.
   */
  private fun questionTypeOf(wireType: String): DecisionQuestionType? =
    DecisionQuestionType.entries.singleOrNull { it.wireType == wireType }

  /** Joins the shared [domainContext] and the question's own [prompt] into one question text. */
  private fun buildQuestionText(domainContext: String, prompt: String): String {
    val text = listOf(domainContext, prompt.trim()).filter { it.isNotEmpty() }.joinToString(" ")
    return text.ifEmpty { DEFAULT_QUESTION_TEXT }
  }

  /**
   * Builds ML Kit [ChoiceQuestion.Option] entries from [options].
   *
   * When every option has a unique, non-blank description, the description itself is used as the
   * option's prompt label (with `description = null`) so internal snake_case wire keys such as
   * `pass_open` or `fail_cropped` are not leaked into Gemini Nano's prompt. A reverse map from
   * prompt label to wire key is returned so [choiceResultToJson] restores the expected wire keys.
   */
  private fun toChoiceOptions(
    options: List<DecisionOptionSpec>
  ): Pair<List<ChoiceQuestion.Option>, Map<String, String>> {
    val allHaveUniqueDescriptions =
      options.isNotEmpty() &&
        options.all { it.description.isNotBlank() } &&
        options.map { it.description }.toSet().size == options.size
    if (allHaveUniqueDescriptions) {
      val mlKitOptions = options.map { ChoiceQuestion.Option(it.description, null) }
      val labelToKey = options.associate { it.description to it.key }
      return mlKitOptions to labelToKey
    }
    val mlKitOptions = options.map { option ->
      ChoiceQuestion.Option(option.key, option.description.ifBlank { null })
    }
    return mlKitOptions to emptyMap()
  }

  /** Reads a JSON array of `{"key": ..., "description": ...}` objects, skipping blank keys. */
  private fun parseKeyedDescriptions(array: JSONArray?): List<DecisionOptionSpec> {
    if (array == null) return emptyList()
    val entries = mutableListOf<DecisionOptionSpec>()
    for (index in 0 until array.length()) {
      val entry = array.optJSONObject(index) ?: continue
      val key = entry.optString("key").trim()
      if (key.isEmpty()) continue
      entries.add(DecisionOptionSpec(key, entry.optString("description").trim()))
    }
    return entries
  }

  private fun booleanResultToJson(result: BooleanResult): JSONObject {
    val probabilities =
      JSONObject()
        .put("yes", roundProbability(result.probabilityTrue))
        .put("no", roundProbability(1f - result.probabilityTrue))
    return JSONObject()
      .put("type", DecisionQuestionType.YES_NO.wireType)
      .put("answer", result.value)
      .put("selected_key", if (result.value) "yes" else "no")
      .put("confidence", roundProbability(result.confidence))
      .put("probabilities", probabilities)
  }

  private fun choiceResultToJson(
    result: ChoiceResult,
    labelToKey: Map<String, String>,
  ): JSONObject {
    val totals = LinkedHashMap<String, Double>()
    for ((label, probability) in result.probabilities) {
      val key = labelToKey[label] ?: label
      totals[key] = (totals[key] ?: 0.0) + probability
    }
    val probabilities = JSONObject()
    for ((key, total) in totals) {
      probabilities.put(key, roundProbability(total.toFloat()))
    }
    val selectedKey = labelToKey[result.selectedLabel] ?: result.selectedLabel
    return JSONObject()
      .put("type", DecisionQuestionType.CHOICE.wireType)
      .put("selected_key", selectedKey)
      .put("confidence", roundProbability(result.confidence))
      .put("probabilities", probabilities)
  }

  /**
   * Writes a score result on the scale of the schema's rubric keys.
   *
   * @param levelKeys the rubric keys of the question's levels, from lowest to highest. When a level
   *   has no key (which only happens if the result does not match the schema), its 1-based position
   *   is used instead.
   */
  private fun scoreResultToJson(result: ScoreResult, levelKeys: List<String>): JSONObject {
    val keys =
      result.probabilities.indices.map { level -> levelKeys.getOrNull(level) ?: "${level + 1}" }
    val probabilities = JSONObject()
    for ((level, probability) in result.probabilities.withIndex()) {
      probabilities.put(keys[level], roundProbability(probability))
    }
    return JSONObject()
      .put("type", DecisionQuestionType.SCORE.wireType)
      .put(
        "selected_key",
        keys.getOrNull(result.mostLikelyLevel) ?: "${result.mostLikelyLevel + 1}",
      )
      .put("expected_score", expectedScoreOnRubricScale(result, keys))
      .put("confidence", roundProbability(result.confidence))
      .put("probabilities", probabilities)
  }

  /**
   * Returns the expected score on the scale of the rubric keys.
   *
   * ML Kit reports [ScoreResult.score] as the probability-weighted average of the 0-based level
   * indices, while the Decision Lab screens expect the average of the rubric keys (`1..5`). When
   * every key is a number the average is recomputed from those numbers, so that rubrics that do not
   * start at 1 or are not evenly spaced are still scored correctly. Otherwise the levels are
   * treated as `1..K`, which is the ML Kit score shifted by one.
   */
  private fun expectedScoreOnRubricScale(result: ScoreResult, levelKeys: List<String>): Double {
    var weightedSum = 0.0
    var totalProbability = 0.0
    for ((level, probability) in result.probabilities.withIndex()) {
      // The keys can only be averaged when every level has a key and that key is a number. As soon
      // as one level has neither, the levels are treated as `1..K` and the ML Kit score is used.
      val levelValue = levelKeys.getOrNull(level)?.toDoubleOrNull() ?: return result.score + 1.0
      weightedSum += probability * levelValue
      totalProbability += probability
    }
    // Without any probability mass there is nothing to average, so use the ML Kit score.
    return if (totalProbability > 0.0) weightedSum / totalProbability else result.score + 1.0
  }

  /**
   * Rounds a probability to four decimals so the JSON shown in the app stays readable (a `Float` of
   * `0.95` would otherwise be printed as `0.949999988079071`). `NaN`, which `JSONObject` refuses to
   * store, is written as `0`.
   */
  private fun roundProbability(probability: Float): Double {
    if (probability.isNaN()) return 0.0
    return (probability * PROBABILITY_ROUNDING_SCALE).roundToLong() / PROBABILITY_ROUNDING_SCALE
  }

  /** Returns the trimmed string stored under [name], or `null` if it is missing or blank. */
  private fun JSONObject.optNonBlankString(name: String): String? =
    optString(name).trim().ifEmpty { null }
}
