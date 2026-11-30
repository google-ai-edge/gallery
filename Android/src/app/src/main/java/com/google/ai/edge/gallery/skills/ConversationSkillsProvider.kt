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
import java.util.concurrent.atomic.AtomicReference

/**
 * [SkillsProvider] decorator that layers conversation-scoped slash-activated skill names on top of
 * a base [SkillsProvider] without mutating global skill selection state.
 */
class ConversationSkillsProvider(private val baseProvider: SkillsProvider) : SkillsProvider {

  private val activatedSkillNames = AtomicReference<Set<String>>(emptySet())

  /**
   * Activates [skillNames] for the current conversation without modifying persisted selection
   * state.
   *
   * @return `true` if at least one newly normalized skill name was added.
   */
  fun activateSkills(skillNames: List<String>): Boolean = activateNewSkills(skillNames).isNotEmpty()

  /**
   * Atomically activates any normalized names in [skillNames] that are not yet activated, returning
   * the set of newly added normalized names so callers can roll them back on failure.
   */
  fun activateNewSkills(skillNames: List<String>): Set<String> {
    if (skillNames.isEmpty()) {
      return emptySet()
    }
    val normalizedToAdd = skillNames.mapNotNull { name ->
      SlashSkillMatcher.normalizedName(name).takeIf { it.isNotEmpty() }
    }
    if (normalizedToAdd.isEmpty()) {
      return emptySet()
    }
    while (true) {
      val current = activatedSkillNames.get()
      val added = buildSet {
        for (normalized in normalizedToAdd) {
          if (normalized !in current) {
            add(normalized)
          }
        }
      }
      if (added.isEmpty()) {
        return emptySet()
      }
      val updated =
        buildSet(current.size + added.size) {
          addAll(current)
          addAll(added)
        }
      if (activatedSkillNames.compareAndSet(current, updated)) {
        return added
      }
    }
  }

  /** Deactivates the given normalized or raw [skillNames] (for example after a failed reset). */
  fun deactivateSkills(skillNames: Collection<String>) {
    if (skillNames.isEmpty()) {
      return
    }
    val normalizedToRemove =
      skillNames.mapNotNullTo(mutableSetOf()) { name ->
        SlashSkillMatcher.normalizedName(name).takeIf { it.isNotEmpty() }
      }
    if (normalizedToRemove.isEmpty()) {
      return
    }
    activatedSkillNames.updateAndGet { current ->
      if (current.none { it in normalizedToRemove }) {
        current
      } else {
        buildSet {
          for (existing in current) {
            if (existing !in normalizedToRemove) {
              add(existing)
            }
          }
        }
      }
    }
  }

  /** Clears all conversation-scoped skill activations, restoring global defaults. */
  fun clearActivatedSkills() {
    activatedSkillNames.set(emptySet())
  }

  /** Returns whether any conversation-scoped skills are currently activated. */
  val hasActivatedSkills: Boolean
    get() = activatedSkillNames.get().isNotEmpty()

  override suspend fun loadSkills(defaultDisabledSkills: Set<String>) {
    baseProvider.loadSkills(defaultDisabledSkills)
  }

  override suspend fun getAvailableSkills(): List<Skill> {
    val globallyEnabled = baseProvider.getAvailableSkills()
    val extraNames = activatedSkillNames.get()
    if (extraNames.isEmpty()) {
      return globallyEnabled
    }

    val seenNormalizedNames =
      globallyEnabled.mapTo(mutableSetOf()) { SlashSkillMatcher.normalizedName(it.name) }
    val merged = globallyEnabled.toMutableList()
    val allSkillsByNormalizedName =
      baseProvider.getAllSkills().associateBy { SlashSkillMatcher.normalizedName(it.name) }

    for (extraName in extraNames) {
      if (extraName !in seenNormalizedNames) {
        val extraSkill =
          allSkillsByNormalizedName[extraName]
            ?: baseProvider.loadSkillIncludingDisabled(skillName = extraName)
        if (extraSkill != null && seenNormalizedNames.add(extraName)) {
          merged.add(extraSkill)
        }
      }
    }
    return merged
  }

  override suspend fun getAllSkills(): List<Skill> = baseProvider.getAllSkills()

  override suspend fun loadSkill(skillName: String): Skill? {
    baseProvider.loadSkill(skillName)?.let {
      return it
    }
    val normalizedTarget = SlashSkillMatcher.normalizedName(skillName)
    if (normalizedTarget !in activatedSkillNames.get()) {
      return null
    }
    return baseProvider.loadSkillIncludingDisabled(skillName = skillName)
  }

  override suspend fun loadSkillIncludingDisabled(skillName: String): Skill? {
    return baseProvider.loadSkillIncludingDisabled(skillName = skillName)
  }
}
