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
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [SkillsProvider] decorator that layers an optional per-conversation enabled skill snapshot (for
 * `/<skill-name>` activations and restored chat sessions) on top of a base [SkillsProvider] without
 * mutating global skill selection state.
 */
class ConversationSkillsProvider(private val baseProvider: SkillsProvider) : SkillsProvider {

  private sealed interface PendingRollback {
    data object RestoreNull : PendingRollback

    data class Restore(val skillNames: Set<String>) : PendingRollback
  }

  private val stateLock = Any()
  private val _sessionSkillNames = MutableStateFlow<Set<String>?>(null)

  /**
   * Canonical skill keys ([sessionKey]) pinned for the active conversation, or `null` when the
   * conversation delegates directly to global [baseProvider] defaults.
   */
  val sessionSkillNames: StateFlow<Set<String>?> = _sessionSkillNames.asStateFlow()

  private var pendingRollback: PendingRollback? = null

  /**
   * Pins the active conversation to the exact set of canonical [skillNames], or clears the
   * conversation override when `null`.
   */
  fun setSessionSkillNames(skillNames: Collection<String>?) {
    val updated =
      skillNames?.mapNotNullTo(linkedSetOf()) { name ->
        sessionKey(name).takeIf { it.isNotEmpty() }
      }
    synchronized(stateLock) {
      pendingRollback = null
      _sessionSkillNames.value = updated
    }
  }

  /**
   * Activates [skillNames] for the current conversation without modifying persisted selection
   * state. When no snapshot is pinned yet, the current global defaults are captured alongside
   * [skillNames] so the session snapshot stays consistent across turns and restores.
   *
   * @return `true` if at least one newly canonical skill key was added to the active set.
   */
  suspend fun activateSkills(skillNames: Collection<String>): Boolean {
    if (skillNames.isEmpty()) {
      return false
    }
    val keysToAdd = skillNames.mapNotNull { name -> sessionKey(name).takeIf { it.isNotEmpty() } }
    if (keysToAdd.isEmpty()) {
      return false
    }

    var cachedGlobalKeys: Set<String>? = null
    while (true) {
      if (_sessionSkillNames.value == null && cachedGlobalKeys == null) {
        cachedGlobalKeys =
          baseProvider.getAvailableSkills().mapNotNullTo(linkedSetOf()) { skill ->
            sessionKey(skill.name).takeIf { it.isNotEmpty() }
          }
      }

      synchronized(stateLock) {
        val currentSnapshot = _sessionSkillNames.value
        if (currentSnapshot == null && cachedGlobalKeys == null) {
          // A concurrent clear transitioned the snapshot to null before globals were fetched.
          return@synchronized
        }
        val currentKeys = currentSnapshot ?: cachedGlobalKeys.orEmpty()
        val updatedKeys =
          buildSet(currentKeys.size + keysToAdd.size) {
            addAll(currentKeys)
            addAll(keysToAdd)
          }
        if (updatedKeys.size == currentKeys.size) {
          return false
        }
        if (pendingRollback == null) {
          pendingRollback =
            if (currentSnapshot == null) {
              PendingRollback.RestoreNull
            } else {
              PendingRollback.Restore(currentSnapshot)
            }
        }
        _sessionSkillNames.value = updatedKeys
        return true
      }
    }
  }

  /** Commits any pending slash-activated skill overrides after a runtime reset succeeds. */
  fun commitPendingActivation() {
    synchronized(stateLock) { pendingRollback = null }
  }

  /** Rolls back pending slash-activated skill overrides if a runtime reset fails or cancels. */
  fun rollbackPendingActivation() {
    synchronized(stateLock) {
      val rollback = pendingRollback
      pendingRollback = null
      when (rollback) {
        null -> Unit
        PendingRollback.RestoreNull -> _sessionSkillNames.value = null
        is PendingRollback.Restore -> _sessionSkillNames.value = rollback.skillNames
      }
    }
  }

  /** Clears the conversation-scoped skill snapshot, restoring global defaults. */
  fun clearSessionSkills() {
    synchronized(stateLock) {
      pendingRollback = null
      _sessionSkillNames.value = null
    }
  }

  /** Returns whether a conversation-scoped skill snapshot is currently pinned. */
  val hasSessionSkillSnapshot: Boolean
    get() = _sessionSkillNames.value != null

  override suspend fun loadSkills(defaultDisabledSkills: Set<String>) {
    baseProvider.loadSkills(defaultDisabledSkills)
  }

  override suspend fun getAvailableSkills(): List<Skill> {
    val pinnedKeys = _sessionSkillNames.value ?: return baseProvider.getAvailableSkills()
    if (pinnedKeys.isEmpty()) {
      return emptyList()
    }

    return baseProvider.getAllSkills().mapNotNull { skill ->
      if (sessionKey(skill.name) in pinnedKeys) {
        if (skill.selected) skill else skill.toBuilder().setSelected(true).build()
      } else {
        null
      }
    }
  }

  override suspend fun getAllSkills(): List<Skill> = baseProvider.getAllSkills()

  override suspend fun loadSkill(skillName: String): Skill? {
    val pinnedKeys = _sessionSkillNames.value
    if (pinnedKeys != null) {
      if (pinnedKeys.isEmpty()) {
        return null
      }
      val allSkills = baseProvider.getAllSkills()
      val targetKey = sessionKey(skillName)
      val exactMatch = allSkills.firstOrNull { sessionKey(it.name) == targetKey }
      if (exactMatch != null) {
        return if (targetKey in pinnedKeys) exactMatch else null
      }
      val normalizedTarget = SlashSkillMatcher.normalizedName(skillName)
      if (normalizedTarget.isEmpty()) {
        return null
      }
      return allSkills.firstOrNull { skill ->
        sessionKey(skill.name) in pinnedKeys &&
          SlashSkillMatcher.normalizedName(skill.name) == normalizedTarget
      }
    }
    return baseProvider.loadSkill(skillName)
  }

  override suspend fun loadSkillIncludingDisabled(skillName: String): Skill? {
    return baseProvider.loadSkillIncludingDisabled(skillName = skillName)
  }

  companion object {
    /**
     * Canonical case-insensitive key for per-session skill snapshots that keeps `-` and `_`
     * distinct so similarly named built-in and custom skills never alias.
     */
    fun sessionKey(name: String): String = name.trim().lowercase(Locale.ROOT)
  }
}
