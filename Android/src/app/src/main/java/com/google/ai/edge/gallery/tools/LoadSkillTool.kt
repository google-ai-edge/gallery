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

import android.util.Log
import com.google.ai.edge.gallery.skills.SkillsProvider
import com.google.ai.edge.gallery.skills.getSkillContent
import com.google.ai.edge.litertlm.Tool
import com.google.ai.edge.litertlm.ToolParam
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

private const val TAG = "AGLoadSkillTool"

class LoadSkillTool(private val skillsProvider: SkillsProvider) : ToolDefinition {
  override val alwaysAllow: Boolean = true
  @Volatile override var executionContext: ToolExecutionContext? = null

  /** Loads skill. */
  @Tool(description = "Loads a skill.")
  fun loadSkill(
    @ToolParam(description = "The name of the skill to load.") skillName: String
  ): Map<String, String> {
    val turnExecutionContext = executionContext
    return runBlocking(Dispatchers.Default) {
      val skill = skillsProvider.loadSkill(skillName)
      val skillContent = skill?.getSkillContent() ?: "Skill not found"
      val toolCall = ToolCallInfo(toolName = "load_skill", args = mapOf("skillName" to skillName))
      Log.d(TAG, "load skill. Skill content:\n$skillContent")
      if (skill != null) {
        turnExecutionContext?.reportProgress(
          ToolProgressEvent.completed(
            progressTitle = ToolProgressTitle.LoadSkill(skill.name),
            progressStepTitle = ToolProgressStepTitle.LoadSkill(skill.name),
            addItemDescription = "Description: ${skill.description}",
            skill = skill,
            toolCall = toolCall,
          )
        )
      } else {
        turnExecutionContext?.reportProgress(
          ToolProgressEvent.failed(
            progressTitle = ToolProgressTitle.LoadSkill(skillName),
            toolCall = toolCall,
          )
        )
      }

      mapOf("skill_name" to (skill?.name ?: skillName), "skill_instructions" to skillContent)
    }
  }
}
