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

package com.google.ai.edge.gallery.tools

import com.google.ai.edge.gallery.skills.SkillsProvider

/**
 * Resolves fallback error payloads when a tool or intent invocation misses its registry, hinting
 * `load_skill` if the requested name matches an allowed skill.
 */
object MissingEntityFallback {
  /**
   * Guards against missing entities (tools or intents) by checking whether [name] resolves to an
   * allowed skill in [skillsProvider]. Returns a failure response with an actionable `load_skill`
   * hint naming the canonical skill when found.
   */
  suspend fun resolveError(
    skillsProvider: SkillsProvider,
    name: String,
    entityType: String,
  ): Map<String, String> {
    val skill = skillsProvider.loadSkill(name)
    val error =
      if (skill != null) {
        "$entityType not found. Use load_skill(skill_name=\"${skill.name}\") instead."
      } else {
        "Tool not found"
      }
    return mapOf("error" to error, "status" to "failed")
  }
}
