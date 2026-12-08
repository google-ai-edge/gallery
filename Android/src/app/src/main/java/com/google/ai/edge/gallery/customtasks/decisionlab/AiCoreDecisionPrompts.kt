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

import com.google.ai.edge.gallery.customtasks.photocheck.PhotoCheckRulePacks
import com.google.ai.edge.gallery.customtasks.photocheck.PhotoRequirementRule

/**
 * The prompt and the options of a choice question, reworded for Gemini Nano while keeping the JSON
 * wire keys of the options.
 */
internal data class TailoredChoiceSpec(val prompt: String, val options: List<DecisionOptionSpec>)

/**
 * The wording that the Decision Lab demos send to Gemini Nano (AICore) in place of their MediaPipe
 * wording.
 *
 * The built-in Photo ID Check rules and the vision question of AI Dino Run are worded for
 * MediaPipe's `EmbeddingGemma-2` encoder, which compares the input with short descriptions. Gemini
 * Nano answers a question instead, so it gets a direct visual question with the same answer keys.
 *
 * [AiCoreDecisionAdapter.toRequestJson] applies this wording. Its result is the request JSON that
 * the screens show, so the rewording is visible in the app.
 */
internal object AiCoreDecisionPrompts {
  /**
   * Returns the reworded prompt and options of the choice question [questionId], or `null` if the
   * question is sent as it is written in the schema.
   *
   * @param prompt the prompt of the question in the schema. The vision question of AI Dino Run is
   *   recognized by its blank prompt; the text question has a prompt and is sent as written.
   * @param choiceKeys the keys of the question's choices, in order. A question is only reworded
   *   when these are the keys of the built-in question, so a custom rule that reuses a built-in id
   *   keeps its own wording.
   */
  fun tailoredChoiceFor(
    questionId: String,
    prompt: String,
    choiceKeys: List<String>,
  ): TailoredChoiceSpec? {
    val isDinoVisionQuestion =
      questionId == DINO_ACTION_QUESTION_ID &&
        prompt.isBlank() &&
        choiceKeys == DINO_VISION_VQA_SPEC.options.map { it.key }
    if (isDinoVisionQuestion) {
      return DINO_VISION_VQA_SPEC
    }
    // Every reworded option keeps the key of the option that it rewords, because the app reads the
    // result of a rule by the keys of its rule pack.
    return PHOTO_CHECK_VQA_PROMPTS[questionId]?.takeIf { spec ->
      choiceKeys == spec.options.map { it.key }
    }
  }

  /**
   * VQA-style prompts and choice descriptions derived from [PhotoCheckRulePacks] for Gemini Nano
   * (AICore), for the built-in Photo ID Check rules.
   *
   * Rewriting each rule as a direct visual question with `"Yes, ..."` / `"No, ..."` option text
   * while preserving the exact `pass_*` / `fail_*` wire keys keeps `PhotoCheckSchemaCodec` and all
   * UI thresholds identical across engines without duplicating rule definitions.
   */
  private val PHOTO_CHECK_VQA_PROMPTS: Map<String, TailoredChoiceSpec> by lazy {
    PhotoCheckRulePacks.allPacks()
      .flatMap { it.rules }
      .associate { rule -> rule.id to toVqaChoiceSpec(rule) }
  }

  /**
   * Converts a [PhotoRequirementRule] into a VQA-style [TailoredChoiceSpec].
   *
   * A statement that is not already a question is wrapped into one, and every option description is
   * prefixed with `"Yes, "` or `"No, "` depending on whether its key marks a pass.
   *
   * It is `internal` rather than `private` only so that tests can call it with a rule of their own:
   * every built-in rule that reaches the generic wording below is already phrased as a question, so
   * the wrapping cannot be reached through [AiCoreDecisionAdapter.toRequestJson].
   */
  internal fun toVqaChoiceSpec(rule: PhotoRequirementRule): TailoredChoiceSpec {
    VQA_RULE_OVERRIDES[rule.id]?.let {
      return it
    }
    val trimmedStatement = rule.statement.trim()
    val prompt =
      if (trimmedStatement.endsWith("?")) {
        trimmedStatement
      } else {
        "Does the photo satisfy: $trimmedStatement?"
      }
    val options =
      rule.options.map { option ->
        val prefix = if (option.key.startsWith("pass_")) "Yes" else "No"
        val body = option.description.trim().ifBlank { option.displayReason.trim() }
        val normalizedBody = body.replaceFirstChar { it.lowercaseChar() }
        DecisionOptionSpec(option.key, "$prefix, $normalizedBody")
      }
    return TailoredChoiceSpec(prompt = prompt, options = options)
  }

  private const val DINO_ACTION_QUESTION_ID = "dino_action"

  /**
   * VQA-style prompt and choice descriptions for AI Dino Run's Vision schema.
   *
   * [DINO_VISION_SCHEMA_JSON] leaves `prompt` blank and describes raw colors/shapes for MediaPipe's
   * contrastive `EmbeddingGemma-2` encoder (including `"Empty road with pale mountains..."` for
   * `sprint`, which matches the background of every frame and causes Gemini Nano to pick `sprint`
   * even when an obstacle is present). Rewriting it as a direct VQA question about obstacles ahead
   * of the green dinosaur on the left lets AICore distinguish cacti, flying drones, and clear road.
   */
  private val DINO_VISION_VQA_SPEC =
    TailoredChoiceSpec(
      prompt =
        "Look to the right of the green dinosaur on the road. What obstacle is in front of it?",
      options =
        listOf(
          DecisionOptionSpec("jump", "An orange cactus obstacle standing on the ground."),
          DecisionOptionSpec(
            "duck",
            "A blue and red flying obstacle floating in the air above the ground.",
          ),
          DecisionOptionSpec(
            "sprint",
            "No obstacle at all, only an empty road with mountains and clouds.",
          ),
          DecisionOptionSpec("wait", "An obstacle very far away near the far right edge."),
        ),
    )

  /**
   * VQA-specific phrasing for rules whose [PhotoCheckRulePacks] embedding prototypes are too narrow
   * (for example, failing to catch extreme close-ups where shoulders are cropped out).
   */
  private val VQA_RULE_OVERRIDES: Map<String, TailoredChoiceSpec> =
    mapOf(
      "full_face" to
        TailoredChoiceSpec(
          prompt =
            "Are both the top of the person's head and their shirt below the chin clearly visible without being cropped?",
          options =
            listOf(
              DecisionOptionSpec(
                "pass_frontal",
                "Yes, the full head, hair, chin, and shirt below the chin are all clearly visible inside the frame.",
              ),
              DecisionOptionSpec(
                "fail_cropped",
                "No, the face is zoomed in too close or part of the head, hair, chin, or shirt is cropped off.",
              ),
            ),
        ),
      "shoulders_visible" to
        TailoredChoiceSpec(
          prompt =
            "Is the person facing straight at the camera with an upright, level head and neck or shirt collar visible?",
          options =
            listOf(
              DecisionOptionSpec(
                "pass_shoulders",
                "Yes, the person is facing straight ahead with a level head and their neck, collar, or shoulders visible.",
              ),
              DecisionOptionSpec(
                "fail_angled_selfie",
                "No, the head is tilted diagonally to one side.",
              ),
              DecisionOptionSpec(
                "fail_chin_up",
                "No, the camera is angled sharply from below with the chin raised.",
              ),
              DecisionOptionSpec("fail_turned_away", "No, the head is turned sideways in profile."),
              DecisionOptionSpec(
                "fail_bottom_cutoff",
                "No, the face is pushed down and cut off near the bottom edge with empty wall above.",
              ),
            ),
        ),
      "eyes_open" to
        TailoredChoiceSpec(
          prompt =
            "Are the person's eyes clearly visible up close, open, and looking straight at the camera?",
          options =
            listOf(
              DecisionOptionSpec(
                "pass_open",
                "Yes, both eyes are clearly visible up close, open, and looking straight at the camera.",
              ),
              DecisionOptionSpec(
                "fail_looking_away",
                "No, the person is too far away to see their eyes clearly, or is looking away.",
              ),
              DecisionOptionSpec("fail_closed", "No, the person's eyes are closed or blinking."),
              DecisionOptionSpec(
                "fail_sunglasses",
                "No, dark or tinted sunglasses hide the person's eyes.",
              ),
            ),
        ),
      "no_glasses" to
        // The statement of the built-in rule asks whether the face is "natural and bare around the
        // eyes", and its options describe a face and eyeglass rims. Gemini Nano could not decide
        // between "bare" and "eyeglasses" for a portrait without glasses.
        // It is asked directly whether the person wears glasses, and which kind.
        TailoredChoiceSpec(
          prompt = "Is the person wearing eyeglasses or sunglasses?",
          options =
            listOf(
              DecisionOptionSpec("pass_bare_eyes", "No, the person is not wearing any glasses."),
              DecisionOptionSpec(
                "fail_eyeglasses",
                "Yes, the person is wearing eyeglasses with clear lenses.",
              ),
              DecisionOptionSpec(
                "fail_sunglasses",
                "Yes, the person is wearing dark or tinted sunglasses.",
              ),
            ),
        ),
      "occupancy_70_percent" to
        // The reworded question has the two answers of the built-in rule, a good distance and "too
        // far", and no answer for a photo that is too close. The app shows the reason of the rule
        // pack for a failure key, and the rule pack has no reason for "too close": a close-up
        // option would have to use the "too far" key and would be shown with that reason.
        //
        // Gemini Nano therefore rates a close-up of a face as a good distance. Rewording the pass
        // answer did not change that on a Pixel 10. A close-up still fails the check as a whole,
        // through the `full_face` and `shoulders_visible` rules, with a reason that fits it.
        TailoredChoiceSpec(
          prompt = "Which framing best describes this photo?",
          options =
            listOf(
              DecisionOptionSpec(
                "pass_70_pct",
                "Chest-up ID portrait showing the full head, both shoulders, and space above the head.",
              ),
              DecisionOptionSpec(
                "fail_too_small",
                "Person standing far away in a wide street or full-body shot.",
              ),
            ),
        ),
    )
}
