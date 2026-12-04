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

package com.google.ai.edge.gallery.customtasks.agentchat

import com.google.ai.edge.gallery.agent.AgentChatExecutor
import com.google.ai.edge.gallery.agent.AgentRuntimeExecutor
import com.google.ai.edge.gallery.agent.sessions.LlmSessionManager
import com.google.ai.edge.gallery.data.DataStoreRepository
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.SystemPromptRepository
import com.google.ai.edge.gallery.di.IoDispatcher
import com.google.ai.edge.gallery.proto.ChatSessionProto
import com.google.ai.edge.gallery.proto.Skill
import com.google.ai.edge.gallery.skills.ConversationSkillsProvider
import com.google.ai.edge.gallery.skills.SkillSessionSelection
import com.google.ai.edge.gallery.skills.SlashSkillMatcher
import com.google.ai.edge.gallery.tools.ToolAction
import com.google.ai.edge.gallery.ui.llmchat.LlmChatViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.StateFlow

@HiltViewModel
class AgentChatViewModel
@Inject
constructor(
  systemPromptRepository: SystemPromptRepository,
  @AgentChatExecutor runtimeExecutor: AgentRuntimeExecutor,
  llmSessionManager: LlmSessionManager,
  dataStoreRepository: DataStoreRepository?,
  val conversationSkillsProvider: ConversationSkillsProvider,
  @IoDispatcher ioDispatcher: CoroutineDispatcher,
) :
  LlmChatViewModel(
    systemPromptRepository = systemPromptRepository,
    runtimeExecutor = runtimeExecutor,
    llmSessionManager = llmSessionManager,
    dataStoreRepository = dataStoreRepository,
    ioDispatcher = ioDispatcher,
  ) {

  private var agentBaseSystemPromptTemplate: String? = null
  private var agentToolsPrompt: String = ""
  private var agentActionChannel: SendChannel<ToolAction>? = null

  /**
   * Normalized skill names pinned for the active conversation, or `null` when delegating directly
   * to global skill defaults.
   */
  val sessionSkillNames: StateFlow<Set<String>?> = conversationSkillsProvider.sessionSkillNames

  /**
   * Updates the active conversation's pinned skill names, or clears the session override when
   * `null`.
   */
  fun setSessionSkillNames(skillNames: Collection<String>?) {
    conversationSkillsProvider.setSessionSkillNames(skillNames)
  }

  /**
   * Returns whether [skill] is effectively enabled for the active conversation, consulting
   * [sessionSkillNames] when pinned and otherwise falling back to global [Skill.getSelected].
   */
  fun isSkillEnabled(
    skill: Skill,
    sessionSkillNames: Set<String>? = conversationSkillsProvider.sessionSkillNames.value,
  ): Boolean {
    return SkillSessionSelection.isSkillEnabled(skill, sessionSkillNames)
  }

  /**
   * Reconciles the pinned session skill snapshot after the user dismisses the skills sheet with
   * changes. Clears the session override when the effective enabled skills match global defaults;
   * otherwise preserves the confirmed non-default snapshot across the subsequent reset.
   *
   * @return `true` if the session snapshot differs from global defaults and should be preserved
   *   across the reset.
   */
  fun reconcileSessionSkillsAfterSheetDismiss(allSkills: List<Skill>): Boolean {
    val pinned = conversationSkillsProvider.sessionSkillNames.value ?: return false
    val globalEnabledKeys = SkillSessionSelection.sessionKeys(allSkills.filter { it.selected })
    val effectiveEnabledKeys =
      SkillSessionSelection.sessionKeys(
        allSkills.filter { SkillSessionSelection.isSkillEnabled(it, pinned) }
      )
    if (effectiveEnabledKeys == globalEnabledKeys) {
      conversationSkillsProvider.clearSessionSkills()
      return false
    }
    if (effectiveEnabledKeys != pinned) {
      conversationSkillsProvider.setSessionSkillNames(effectiveEnabledKeys)
    }
    return true
  }

  /**
   * Returns the subset of [skills] effectively enabled for the active conversation, optionally
   * unioned with any skills slash-referenced in [includingSlashInput] (for synchronous analytics
   * logging before [generateResponse] finishes activating them).
   */
  fun effectiveEnabledSkills(
    skills: List<Skill>,
    includingSlashInput: String? = null,
    sessionSkillNames: Set<String>? = conversationSkillsProvider.sessionSkillNames.value,
  ): List<Skill> {
    val slashSelectedKeys =
      if (!includingSlashInput.isNullOrEmpty()) {
        SlashSkillMatcher.selectedSkills(input = includingSlashInput, skills = skills).mapTo(
          hashSetOf()
        ) {
          ConversationSkillsProvider.sessionKey(it.name)
        }
      } else {
        emptySet()
      }
    return skills.filter { skill ->
      isSkillEnabled(skill, sessionSkillNames) ||
        ConversationSkillsProvider.sessionKey(skill.name) in slashSelectedKeys
    }
  }

  /** Updates Agent Skills session configuration used when rebuilding the runtime prompt. */
  fun configureAgentSession(
    baseSystemPrompt: String,
    toolsPrompt: String = "",
    actionChannel: SendChannel<ToolAction>? = null,
  ) {
    agentBaseSystemPromptTemplate = baseSystemPrompt
    agentToolsPrompt = toolsPrompt
    agentActionChannel = actionChannel
  }

  /** Clears conversation-scoped slash skill activations and restores global defaults. */
  fun resetConversationSkills() {
    clearConversationState()
  }

  override fun clearConversationState(model: Model?) {
    conversationSkillsProvider.clearSessionSkills()
  }

  override fun restoreConversationState(session: ChatSessionProto, model: Model) {
    if (session.hasEnabledSkills()) {
      conversationSkillsProvider.setSessionSkillNames(session.enabledSkills.skillNamesList)
    } else {
      conversationSkillsProvider.clearSessionSkills()
    }
  }

  override suspend fun sessionEnabledSkillNames(): List<String>? {
    val pinnedKeys = conversationSkillsProvider.sessionSkillNames.value
    if (pinnedKeys != null) {
      val allSkills = conversationSkillsProvider.getAllSkills()
      if (allSkills.isEmpty()) {
        return pinnedKeys.toList()
      }
      return allSkills.mapNotNull { skill ->
        skill.name.takeIf { ConversationSkillsProvider.sessionKey(it) in pinnedKeys }
      }
    }
    if (conversationSkillsProvider.getAllSkills().isEmpty()) {
      return null
    }
    return conversationSkillsProvider.getAvailableSkills().map { it.name }
  }

  override fun defaultActionChannel(): SendChannel<ToolAction>? = agentActionChannel

  override fun defaultEnableConversationConstrainedDecoding(): Boolean = true

  override suspend fun normalizeInputForRequest(input: String): String {
    if (input.isEmpty()) {
      return input
    }
    return SlashSkillMatcher.normalizeSkillSlashes(
      input = input,
      skills = conversationSkillsProvider.getAllSkills(),
    )
  }

  override suspend fun prepareRuntimeForRequest(model: Model, input: String): Boolean {
    if (input.isEmpty()) {
      return false
    }
    val allSkills = conversationSkillsProvider.getAllSkills()
    if (allSkills.isEmpty()) {
      return false
    }
    val selectedSkills = SlashSkillMatcher.selectedSkills(input = input, skills = allSkills)
    if (selectedSkills.isEmpty()) {
      return false
    }
    return conversationSkillsProvider.activateSkills(selectedSkills.map { it.name })
  }

  override fun onRuntimeResetSucceeded(model: Model) {
    conversationSkillsProvider.commitPendingActivation()
  }

  override fun onRuntimeResetFailed(model: Model) {
    conversationSkillsProvider.rollbackPendingActivation()
  }

  override suspend fun resolveSystemInstructionForReset(
    model: Model,
    baseSystemInstruction: String?,
  ): String? {
    val rawTemplate =
      agentBaseSystemPromptTemplate
        ?: baseSystemInstruction?.takeIf { it.isNotEmpty() }
        ?: return null
    return formatAgentSystemInstructions(
      baseSystemPrompt = rawTemplate,
      availableSkills = conversationSkillsProvider.getAvailableSkills(),
      toolsPrompt = agentToolsPrompt,
    )
  }

  override fun onCleared() {
    clearConversationState()
  }
}
