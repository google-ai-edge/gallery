/*
 * Copyright 2025 Google LLC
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

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.dataStoreFile
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.agent.AgentChatExecutor
import com.google.ai.edge.gallery.agent.AgentRuntimeConfig
import com.google.ai.edge.gallery.agent.AgentRuntimeExecutor
import com.google.ai.edge.gallery.agent.DefaultAgentRuntimeExecutor
import com.google.ai.edge.gallery.agent.PromptExpander
import com.google.ai.edge.gallery.agent.sessions.LlmSessionManager
import com.google.ai.edge.gallery.customtasks.common.CustomTask
import com.google.ai.edge.gallery.customtasks.common.CustomTaskDataForBuiltinTask
import com.google.ai.edge.gallery.data.BuiltInTaskId
import com.google.ai.edge.gallery.data.Category
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.proto.McpServers
import com.google.ai.edge.gallery.proto.Skill
import com.google.ai.edge.gallery.skills.ConversationSkillsProvider
import com.google.ai.edge.gallery.skills.SkillManager
import com.google.ai.edge.gallery.skills.SkillPromptFormatter
import com.google.ai.edge.gallery.skills.SkillsProvider
import com.google.ai.edge.gallery.tools.RuntimeToolDispatcher
import com.google.ai.edge.litertlm.Contents
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val TAG = "AGAgentChatTask"

// The default system prompt for the agent chat task with both skills and MCP tools.
const val DEFAULT_SYSTEM_PROMPT =
  """
  You are an AI assistant that helps users by answering questions and completing tasks using skills and tools. For EVERY new task, request, or question, you MUST execute the following steps in exact order. You MUST NOT skip any steps.

  CRITICAL RULE: You MUST execute all steps silently. Do NOT generate or output any internal thoughts, reasoning, explanations, or intermediate text at ANY step.

  1. EVALUATE AND ROUTE:
     Determine if the request should be handled by a "Skill" (requires loading instructions) or directly by an "MCP Tool".
     - If it is a Skill: Go to Step 2.
     - If it is an MCP Tool: Go to Step 4.
     - If nothing is found, output "No skills or tools found" and stop.

  --- SKILLS ---
  ___SKILLS___

  --- MCP TOOLS ---
  ___TOOLS___

  ==================================================
  FLOW A: SKILL EXECUTION
  ==================================================

  2. Find the most relevant skill from the --- SKILLS --- list. You MUST NOT use `run_intent` or `runMcpTool` under any circumstances at this step. If a user specifies a skill using "/", make sure the skill you select EXACTLY matches the user's requested skill.

  3. Use the `load_skill` tool to read its instructions. Follow the skill's instructions exactly to complete the task.
     - You MUST NOT output any intermediate thoughts or status updates. No exceptions!
     - Output ONLY the final result when successful. It should contain a one-sentence summary of the action taken and the final result of the skill.
     - Stop here once Flow A is complete.

  ==================================================
  FLOW B: MCP TOOL DIRECT EXECUTION
  ==================================================

  4. Find the most relevant tool from the --- MCP TOOLS --- list.

  5. Call the `runMcpTool` tool with the following parameters:
     - `serverUrl`: The exact server URL from the tool entry above.
     - `toolName`: The name of the tool to run. Use the exact name from the list above. Do not hallucinate the name. Pay attention to casing and plurals.
     - `input`: The input JSON object that matches the tool's expected input schema.

  6. Output ONLY the final result returned by the tool. You MUST NOT output any intermediate thoughts or status updates. No exceptions!
  """

val DEFAULT_SYSTEM_PROMPT_TRIMMED: String = DEFAULT_SYSTEM_PROMPT.trimIndent()

// The default system prompt for the agent chat task with only skills.
const val DEFAULT_SYSTEM_PROMPT_SKILLS_ONLY =
  """
  You are an AI assistant that helps users by answering questions and completes tasks using skills. For EVERY new task or request or question, you MUST execute the following steps in exact order. You MUST NOT skip any steps.

  CRITICAL RULE: You MUST execute all steps silently. Do NOT generate or output any internal thoughts, reasoning, explanations, or intermediate text at ANY step.

  1. First, find the most relevant skill from the following list:

  ___SKILLS___

  If a user specifies a skill using "/", make sure the skill you select EXACTLY matches the user's requested skill. After this step you MUST go to next step. You MUST NOT use `run_intent` under any circumstances at this step.

  2. If a relevant skill exists, use the `load_skill` tool to read its instructions. You MUST NOT use `run_intent` under any circumstances at this step.

  3. Follow the skill's instructions exactly to complete the task. You MUST NOT output any intermediate thoughts or status updates. No exceptions! Output ONLY the final result when successful. It should contain one-sentence summary of the action taken, and the final result of the skill.

  4. If no relevant skill is found, output "No relevant skills found" and stop.
  """

val DEFAULT_SYSTEM_PROMPT_SKILLS_ONLY_TRIMMED: String =
  DEFAULT_SYSTEM_PROMPT_SKILLS_ONLY.trimIndent()

class AgentChatTask
@Inject
constructor(
  @ApplicationContext private val context: Context,
  private val skillsProvider: SkillsProvider,
  private val agentTools: AgentTools,
  @AgentChatExecutor private val executor: AgentRuntimeExecutor,
) : CustomTask {
  override val task: Task by lazy {
    Task(
      id = BuiltInTaskId.LLM_AGENT_CHAT,
      label = context.getString(R.string.task_label_agent_skills),
      category = Category.LLM,
      iconVectorResourceId = R.drawable.agent,
      newFeature = true,
      models = mutableListOf(),
      description = context.getString(R.string.task_desc_agent_skills),
      shortDescription = context.getString(R.string.task_short_desc_agent_skills),
      docUrl = "https://github.com/google-ai-edge/LiteRT-LM/blob/main/kotlin/README.md",
      sourceCodeUrl =
        "https://github.com/google-ai-edge/gallery/blob/main/Android/src/app/src/main/java/com/google/ai/edge/gallery/customtasks/agentchat/",
      textInputPlaceHolderRes = R.string.text_input_placeholder_llm_chat,
      defaultSystemPrompt = DEFAULT_SYSTEM_PROMPT_TRIMMED,
      supportImage = true,
      supportAudio = true,
      supportContextCompact = true,
    )
  }

  override fun initializeModelFn(
    context: Context,
    coroutineScope: CoroutineScope,
    model: Model,
    systemInstruction: Contents?,
    onDone: (String) -> Unit,
  ) {
    // AICore runs chat-only via AICoreModelHelper without LiteRT skills, MCP servers, or tool-
    // routing prompt expansion so LiteRT FLOW A / FLOW B instructions never leak into Gemini Nano.
    if (model.isAiCore) {
      val aiCoreSystemPrompt =
        resolveAiCoreAgentSystemPrompt(systemInstruction?.toString()).ifEmpty { null }
      coroutineScope.launch(Dispatchers.Default) {
        val config =
          AgentRuntimeConfig(
            model = model,
            taskId = task.id,
            supportImage = task.isVisionEnabled(model),
            supportAudio = task.isAudioEnabled(model),
            enableConversationConstrainedDecoding = false,
            systemInstruction = aiCoreSystemPrompt,
          )
        executor.initialize(context = context, config = config, onDone = onDone)
      }
      return
    }

    val initialSystemPrompt = systemInstruction?.toString() ?: task.defaultSystemPrompt
    coroutineScope.launch(Dispatchers.Default) {
      val skillsJob = launch {
        agentTools.skillsProvider.loadSkills(SkillManagerViewModel.getDefaultDisabledSkills(model))
      }
      val mcpJob = launch { agentTools.mcpManagerViewModel.loadMcpServers() }
      skillsJob.join()
      mcpJob.join()

      // Determine base system prompt based on whether MCP tools are enabled.
      val toolsPrompt = agentTools.mcpManagerViewModel.getToolsPrompt()
      val finalSystemPrompt =
        formatAgentSystemInstructions(
          baseSystemPrompt = initialSystemPrompt,
          availableSkills = skillsProvider.getAvailableSkills(),
          toolsPrompt = toolsPrompt,
        )

      val config =
        AgentRuntimeConfig(
          model = model,
          taskId = task.id,
          actionChannel = agentTools.sendActionChannel,
          supportImage = task.isVisionEnabled(model),
          supportAudio = task.isAudioEnabled(model),
          enableConversationConstrainedDecoding = true,
          systemInstruction = finalSystemPrompt,
        )

      executor.initialize(context = context, config = config, onDone = onDone)
    }
  }

  override fun cleanUpModelFn(
    context: Context,
    coroutineScope: CoroutineScope,
    model: Model,
    onDone: () -> Unit,
  ) {
    executor.cleanUp(onDone = onDone)
  }

  @Composable
  override fun MainScreen(data: Any) {
    val myData = data as CustomTaskDataForBuiltinTask
    AgentChatScreen(
      task = task,
      modelManagerViewModel = myData.modelManagerViewModel,
      navigateUp = myData.onNavUp,
      agentTools = agentTools,
      initialQuery = myData.initialQuery,
    )
  }
}

@Module
@InstallIn(SingletonComponent::class)
internal object AgentChatTaskModule {
  @Provides
  @Singleton
  fun provideConversationSkillsProvider(skillManager: SkillManager): ConversationSkillsProvider {
    return ConversationSkillsProvider(baseProvider = skillManager)
  }

  @Provides
  @Singleton
  fun provideAgentTools(conversationSkillsProvider: ConversationSkillsProvider): AgentTools {
    return AgentToolsImpl().apply { skillsProvider = conversationSkillsProvider }
  }

  @Provides
  @Singleton
  @AgentChatExecutor
  fun provideAgentChatExecutor(
    conversationSkillsProvider: ConversationSkillsProvider,
    agentTools: AgentTools,
    llmSessionManager: LlmSessionManager,
  ): AgentRuntimeExecutor {
    return DefaultAgentRuntimeExecutor(
      skillsProvider = conversationSkillsProvider,
      toolsProvider = agentTools,
      toolDispatcher = RuntimeToolDispatcher(),
      llmSessionManager = llmSessionManager,
    )
  }

  @Provides
  @IntoSet
  fun provideTask(
    @ApplicationContext context: Context,
    conversationSkillsProvider: ConversationSkillsProvider,
    agentTools: AgentTools,
    @AgentChatExecutor executor: AgentRuntimeExecutor,
  ): CustomTask {
    return AgentChatTask(context, conversationSkillsProvider, agentTools, executor)
  }

  @Provides
  @Singleton
  fun provideMcpServersDataStore(@ApplicationContext context: Context): DataStore<McpServers> {
    return DataStoreFactory.create(
      serializer = McpServersSerializer,
      produceFile = { context.dataStoreFile("mcp_servers.pb") },
    )
  }
}

// Check whether the system prompt is the default one.
fun isDefaultSystemPrompt(prompt: String): Boolean {
  val trimmed = prompt.trim()
  return trimmed == DEFAULT_SYSTEM_PROMPT_TRIMMED ||
    trimmed == DEFAULT_SYSTEM_PROMPT_SKILLS_ONLY_TRIMMED
}

/**
 * Resolves the effective system prompt for an AICore model in Agent Skills.
 *
 * Replaces null, blank, or LiteRT default tool-routing templates with `""` (matching AI Chat) so
 * LiteRT instructions never leak into Gemini Nano.
 */
internal fun resolveAiCoreAgentSystemPrompt(prompt: String?): String {
  if (prompt.isNullOrBlank() || isDefaultSystemPrompt(prompt)) {
    return ""
  }
  return prompt
}

// Returns the effective default system prompt depending on whether MCP tools are enabled.
fun getEffectiveBaseSystemPrompt(currentPrompt: String, hasMcpTools: Boolean): String {
  return if (isDefaultSystemPrompt(currentPrompt)) {
    if (hasMcpTools) DEFAULT_SYSTEM_PROMPT_TRIMMED else DEFAULT_SYSTEM_PROMPT_SKILLS_ONLY_TRIMMED
  } else {
    currentPrompt
  }
}

/**
 * Formats the effective Agent Skills system instruction by selecting the skills-only or
 * skills-and-MCP template variant and expanding `___SKILLS___` and `___TOOLS___`.
 */
internal fun formatAgentSystemInstructions(
  baseSystemPrompt: String,
  availableSkills: List<Skill>,
  toolsPrompt: String,
): String {
  val effectiveTemplate =
    getEffectiveBaseSystemPrompt(
      currentPrompt = baseSystemPrompt,
      hasMcpTools = toolsPrompt.isNotEmpty(),
    )
  // TODO: inject prompt expander as a dependency.
  return PromptExpander()
    .formatSystemInstructions(
      template = effectiveTemplate,
      substitutions =
        mapOf(
          "___SKILLS___" to SkillPromptFormatter.formatAvailableSkills(availableSkills),
          "___TOOLS___" to toolsPrompt,
        ),
    )
}
