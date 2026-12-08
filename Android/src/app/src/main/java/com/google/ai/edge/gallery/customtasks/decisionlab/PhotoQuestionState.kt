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

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject

/**
 * User-added Choice / Score questions that ride along with the Photo Check rules in the same photo
 * pass. Yes/No questions are photo rules and live in the Photo Check view model instead.
 */
class PhotoQuestionState {
  var questions: List<DecisionQuestionSpec> by mutableStateOf(emptyList())
    private set

  private var nextQuestionCounter = 1

  /** Adds [spec], or replaces the question with the same id. A blank id gets a new `photo_q_N`. */
  fun upsert(spec: DecisionQuestionSpec) {
    val withId = if (spec.id.isBlank()) spec.copy(id = "photo_q_${nextQuestionCounter++}") else spec
    questions =
      if (questions.any { it.id == withId.id }) {
        questions.map { if (it.id == withId.id) withId else it }
      } else {
        questions + withId
      }
  }

  fun remove(questionId: String) {
    questions = questions.filterNot { it.id == questionId }
  }

  fun setEnabled(questionId: String, enabled: Boolean) {
    questions = questions.map { if (it.id == questionId) it.copy(enabled = enabled) else it }
  }

  fun clear() {
    questions = emptyList()
  }

  companion object {
    /** Keeps the user's questions across configuration changes and process death. */
    val Saver: Saver<PhotoQuestionState, String> =
      Saver(save = { it.encode() }, restore = { decode(it) })

    private fun PhotoQuestionState.encode(): String {
      val arr = JSONArray()
      for (q in questions) {
        val options = JSONArray()
        for (o in q.options) {
          options.put(
            JSONObject().put("key", o.key).put("description", o.description).put("label", o.label)
          )
        }
        val obj =
          JSONObject()
            .put("id", q.id)
            .put("label", q.label)
            .put("type", q.type.name)
            .put("prompt", q.prompt)
            .put("positive", q.positiveDescription)
            .put("negative", q.negativeDescription)
            .put("enabled", q.enabled)
            .put("options", options)
        q.normalizePrior?.let { obj.put("normalize_prior", it) }
        arr.put(obj)
      }
      return JSONObject().put("next", nextQuestionCounter).put("questions", arr).toString()
    }

    private fun decode(raw: String): PhotoQuestionState? =
      runCatching {
          val root = JSONObject(raw)
          val arr = root.optJSONArray("questions") ?: JSONArray()
          val restored =
            (0 until arr.length()).map { i ->
              val q = arr.getJSONObject(i)
              val opts = q.optJSONArray("options") ?: JSONArray()
              DecisionQuestionSpec(
                id = q.getString("id"),
                label = q.optString("label"),
                type = DecisionQuestionType.valueOf(q.getString("type")),
                prompt = q.optString("prompt"),
                options =
                  (0 until opts.length()).map { j ->
                    val o = opts.getJSONObject(j)
                    DecisionOptionSpec(
                      key = o.getString("key"),
                      description = o.optString("description"),
                      label = o.optString("label"),
                    )
                  },
                enabled = q.optBoolean("enabled", true),
                normalizePrior =
                  if (q.has("normalize_prior")) q.optBoolean("normalize_prior") else null,
                positiveDescription = q.optString("positive"),
                negativeDescription = q.optString("negative"),
              )
            }
          PhotoQuestionState().apply {
            questions = restored
            nextQuestionCounter = root.optInt("next", restored.size + 1)
          }
        }
        .getOrNull()
  }
}
