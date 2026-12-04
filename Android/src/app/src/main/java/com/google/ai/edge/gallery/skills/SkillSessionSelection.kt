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

package com.google.ai.edge.gallery.skills

import com.google.ai.edge.gallery.proto.Skill

/** Metadata-insensitive fingerprint of an effectively enabled skill for sheet-dismiss diffing. */
data class EffectiveSkillEntry(
  val sessionKey: String,
  val name: String,
  val description: String,
  val instructions: String,
)

/** Updated tracking state produced by [SkillSessionSelection.syncAddedSkills]. */
data class SyncAddedSkillsResult(
  val knownSkillNames: Set<String>,
  val sessionSkillNames: Set<String>?,
)

/**
 * Shared pure helpers for evaluating and syncing per-session skill selections across
 * `AgentChatViewModel`, `SkillManagerViewModel`, and `SkillManagerBottomSheet`.
 */
object SkillSessionSelection {

  /**
   * Returns whether [skill] is effectively enabled, consulting [sessionSkillNames] when pinned and
   * otherwise falling back to global [Skill.getSelected].
   */
  fun isSkillEnabled(skill: Skill, sessionSkillNames: Set<String>?): Boolean {
    if (sessionSkillNames != null) {
      return ConversationSkillsProvider.sessionKey(skill.name) in sessionSkillNames
    }
    return skill.selected
  }

  /**
   * Returns the non-empty canonical session keys ([ConversationSkillsProvider.sessionKey]) for
   * [skills].
   */
  fun sessionKeys(skills: Iterable<Skill>): Set<String> {
    return skills.mapNotNullTo(linkedSetOf()) { skill ->
      ConversationSkillsProvider.sessionKey(skill.name).takeIf { it.isNotEmpty() }
    }
  }

  /**
   * Adds newly created enabled custom skills (not present in [knownSkillNames]) into a pinned
   * [sessionSkillNames] snapshot so they appear enabled immediately in the sheet.
   */
  fun syncAddedSkills(
    currentSkills: List<Skill>,
    knownSkillNames: Set<String>,
    sessionSkillNames: Set<String>?,
  ): SyncAddedSkillsResult {
    val updatedKnown = sessionKeys(currentSkills)
    if (sessionSkillNames == null) {
      return SyncAddedSkillsResult(knownSkillNames = updatedKnown, sessionSkillNames = null)
    }
    val addedCustomKeys = currentSkills.mapNotNull { skill ->
      val key = ConversationSkillsProvider.sessionKey(skill.name)
      if (!skill.builtIn && skill.selected && key.isNotEmpty() && key !in knownSkillNames) {
        key
      } else {
        null
      }
    }
    val updatedSession =
      if (addedCustomKeys.isEmpty()) sessionSkillNames else sessionSkillNames + addedCustomKeys
    return SyncAddedSkillsResult(knownSkillNames = updatedKnown, sessionSkillNames = updatedSession)
  }

  /**
   * Builds a signature of effectively enabled skills ignoring global preference metadata so
   * toggling a session-enabled skill off and back on does not trigger an unnecessary reset.
   */
  fun effectiveSkillsSignature(
    skills: Iterable<Skill>,
    sessionSkillNames: Set<String>?,
  ): List<EffectiveSkillEntry> {
    return skills
      .asSequence()
      .filter { isSkillEnabled(it, sessionSkillNames) }
      .map { skill ->
        EffectiveSkillEntry(
          sessionKey = ConversationSkillsProvider.sessionKey(skill.name),
          name = skill.name,
          description = skill.description,
          instructions = skill.instructions,
        )
      }
      .toList()
  }
}
