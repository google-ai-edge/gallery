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

import com.google.ai.edge.gallery.proto.Skill

/** Lifecycle state of a tool progress panel. */
enum class ProgressPanelStatus {
  IN_PROGRESS,
  COMPLETED,
  FAILED,
  CANCELLED,
}

/**
 * Structured tool invocation metadata attached to a [ToolProgressEvent].
 *
 * @property toolName Canonical tool name (for example, `"load_skill"`, `"run_js"`,
 *   `"perform_action"`, or `"run_mcp_tool"`).
 * @property args Ordered map of key argument names to their values.
 */
data class ToolCallInfo(val toolName: String, val args: Map<String, Any?> = emptyMap()) {
  /**
   * Formats this invocation as a canonical call signature (e.g. `load_skill(skillName: "wiki")`).
   */
  fun formatSignature(): String {
    val formattedArgs =
      args.entries.joinToString(", ") { (key, value) ->
        val renderedValue =
          when (value) {
            is String -> "\"$value\""
            else -> value.toString()
          }
        "$key: $renderedValue"
      }
    return "$toolName($formattedArgs)"
  }
}

/**
 * Semantic title descriptor emitted by a tool so the UI layer can resolve localized strings for
 * each [ProgressPanelStatus] without coupling tool implementations to Android resources.
 */
sealed interface ToolProgressTitle {
  /** Fallback English label for headless traces, evaluation logs, and non-UI consumers. */
  fun formatEnglish(status: ProgressPanelStatus): String

  /** Lifecycle titles for loading a skill via `load_skill`. */
  data class LoadSkill(val skillName: String) : ToolProgressTitle {
    override fun formatEnglish(status: ProgressPanelStatus): String =
      when (status) {
        ProgressPanelStatus.IN_PROGRESS -> "Loading skill \"$skillName\""
        ProgressPanelStatus.COMPLETED -> "Loaded skill \"$skillName\""
        ProgressPanelStatus.FAILED -> "Failed to load skill \"$skillName\""
        ProgressPanelStatus.CANCELLED -> "Stopped loading skill \"$skillName\""
      }
  }

  /** Lifecycle titles for running a skill JS script via `run_js`. */
  data class CallJsScript(val scriptPath: String) : ToolProgressTitle {
    override fun formatEnglish(status: ProgressPanelStatus): String =
      when (status) {
        ProgressPanelStatus.IN_PROGRESS -> "Calling JS script \"$scriptPath\""
        ProgressPanelStatus.COMPLETED -> "Called JS script \"$scriptPath\""
        ProgressPanelStatus.FAILED -> "Failed to call JS script \"$scriptPath\""
        ProgressPanelStatus.CANCELLED -> "Stopped calling JS script \"$scriptPath\""
      }
  }

  /** Terminal failure title when a requested skill cannot be resolved for JS execution. */
  data class CallSkillFailed(val skillName: String) : ToolProgressTitle {
    override fun formatEnglish(status: ProgressPanelStatus): String =
      "Failed to call skill \"$skillName\""
  }

  /** Terminal failure title when the user denies sensitive-data permission for a skill. */
  data class SkillPermissionDenied(val skillName: String) : ToolProgressTitle {
    override fun formatEnglish(status: ProgressPanelStatus): String =
      "Permission denied for skill \"$skillName\""
  }

  /** Lifecycle titles for executing an Android intent via `perform_action`. */
  data class ExecuteIntent(val intent: String) : ToolProgressTitle {
    override fun formatEnglish(status: ProgressPanelStatus): String =
      when (status) {
        ProgressPanelStatus.IN_PROGRESS -> "Executing intent \"$intent\""
        ProgressPanelStatus.COMPLETED -> "Executed intent \"$intent\""
        ProgressPanelStatus.FAILED -> "Failed to execute intent \"$intent\""
        ProgressPanelStatus.CANCELLED -> "Stopped executing intent \"$intent\""
      }
  }

  /** Terminal failure title when the user denies permission for an Android intent. */
  data class IntentPermissionDenied(val intent: String) : ToolProgressTitle {
    override fun formatEnglish(status: ProgressPanelStatus): String =
      "Permission denied for intent \"$intent\""
  }

  /** Lifecycle titles for invoking an MCP tool via `run_mcp_tool`. */
  data class CallMcpTool(val toolName: String) : ToolProgressTitle {
    override fun formatEnglish(status: ProgressPanelStatus): String =
      when (status) {
        ProgressPanelStatus.IN_PROGRESS -> "Calling MCP tool \"$toolName\""
        ProgressPanelStatus.COMPLETED -> "Called MCP tool \"$toolName\""
        ProgressPanelStatus.FAILED -> "Failed to call MCP tool \"$toolName\""
        ProgressPanelStatus.CANCELLED -> "Stopped calling MCP tool \"$toolName\""
      }
  }

  /** Terminal success title emitted after an MCP tool call returns a successful result. */
  data class McpToolSucceeded(val toolName: String) : ToolProgressTitle {
    override fun formatEnglish(status: ProgressPanelStatus): String =
      "Succeeded calling MCP tool \"$toolName\""
  }

  /** Terminal failure title when the user denies permission for an MCP tool. */
  data class McpPermissionDenied(val toolName: String) : ToolProgressTitle {
    override fun formatEnglish(status: ProgressPanelStatus): String =
      "Permission denied for MCP tool \"$toolName\""
  }

  /** Literal non-localized titles for custom panels and synthetic unit tests. */
  data class Literal(
    val inProgressTitle: String,
    val completedTitle: String = inProgressTitle,
    val failedTitle: String = inProgressTitle,
    val cancelledTitle: String = inProgressTitle,
  ) : ToolProgressTitle {
    override fun formatEnglish(status: ProgressPanelStatus): String =
      when (status) {
        ProgressPanelStatus.IN_PROGRESS -> inProgressTitle
        ProgressPanelStatus.COMPLETED -> completedTitle
        ProgressPanelStatus.FAILED -> failedTitle
        ProgressPanelStatus.CANCELLED -> cancelledTitle
      }
  }
}

/**
 * Semantic step-entry title descriptor for an expandable row inside a tool progress panel, allowing
 * the UI layer to localize step labels without coupling tools to Android resources.
 */
sealed interface ToolProgressStepTitle {
  /** Fallback English label for headless traces, evaluation logs, and non-UI consumers. */
  fun formatEnglish(): String

  /** Step label for loading a skill. */
  data class LoadSkill(val skillName: String) : ToolProgressStepTitle {
    override fun formatEnglish(): String = "Load \"$skillName\""
  }

  /** Step label for invoking a JS skill script. */
  data class CallJsScript(val scriptPath: String) : ToolProgressStepTitle {
    override fun formatEnglish(): String = "Call JS script: \"$scriptPath\""
  }

  /** Step label for a failed JS skill script invocation. */
  data class CallJsScriptFailed(val scriptPath: String) : ToolProgressStepTitle {
    override fun formatEnglish(): String = "Call JS script \"$scriptPath\" failed"
  }

  /** Step label for executing an Android intent. */
  data class ExecuteIntent(val intent: String) : ToolProgressStepTitle {
    override fun formatEnglish(): String = "Execute intent \"$intent\""
  }

  /** Step label for a failed Android intent execution. */
  data class ExecuteIntentFailed(val intent: String) : ToolProgressStepTitle {
    override fun formatEnglish(): String = "Execute intent \"$intent\" failed"
  }

  /** Step label for a failed intent handler result payload. */
  data object IntentResult : ToolProgressStepTitle {
    override fun formatEnglish(): String = "Result"
  }

  /** Step label for calling an MCP tool. */
  data class CallMcpTool(val toolName: String) : ToolProgressStepTitle {
    override fun formatEnglish(): String = "Call MCP tool: \"$toolName\""
  }

  /** Step label for a succeeded MCP tool call. */
  data class CallMcpToolSucceeded(val toolName: String) : ToolProgressStepTitle {
    override fun formatEnglish(): String = "Call MCP tool \"$toolName\" succeeded"
  }

  /** Step label for a failed MCP tool call. */
  data class CallMcpToolFailed(val toolName: String) : ToolProgressStepTitle {
    override fun formatEnglish(): String = "Call MCP tool \"$toolName\" failed"
  }

  /** Literal non-localized step label for custom panels and synthetic unit tests. */
  data class Literal(val text: String) : ToolProgressStepTitle {
    override fun formatEnglish(): String = text
  }
}

/**
 * Immutable structured progress update emitted by a running tool into the causally ordered agent
 * event stream.
 *
 * Construct instances via [inProgress], [completed], [failed], or [cancelled] so in-progress
 * updates always declare explicit lifecycle transition titles and terminal updates never pass
 * terminal copy into an in-progress title field.
 *
 * @property progressTitle Semantic title descriptor resolved by the UI layer for localization.
 * @property status Current lifecycle state reported by this event.
 * @property addItemTitle Optional title for an expandable step entry appended to the panel.
 * @property addItemDescription Optional multi-line details shown under [addItemTitle].
 * @property skill Optional [Skill] metadata associated with this progress event.
 * @property toolCall Optional structured tool invocation metadata for tracing and evaluation.
 */
@ConsistentCopyVisibility
data class ToolProgressEvent
private constructor(
  val progressTitle: ToolProgressTitle,
  val status: ProgressPanelStatus,
  val progressStepTitle: ToolProgressStepTitle? = null,
  val addItemDescription: String = "",
  val skill: Skill? = null,
  val toolCall: ToolCallInfo? = null,
) {
  /** English title for an expandable step entry appended to the panel, or empty if none. */
  val addItemTitle: String
    get() = progressStepTitle?.formatEnglish() ?: ""

  /** English title shown while [status] is [ProgressPanelStatus.IN_PROGRESS]. */
  val inProgressTitle: String
    get() = progressTitle.formatEnglish(ProgressPanelStatus.IN_PROGRESS)

  /** English title shown when [status] transitions to [ProgressPanelStatus.COMPLETED]. */
  val completedTitle: String
    get() = progressTitle.formatEnglish(ProgressPanelStatus.COMPLETED)

  /** English title shown when [status] transitions to [ProgressPanelStatus.FAILED]. */
  val failedTitle: String
    get() = progressTitle.formatEnglish(ProgressPanelStatus.FAILED)

  /** English title shown when [status] transitions to [ProgressPanelStatus.CANCELLED]. */
  val cancelledTitle: String
    get() = progressTitle.formatEnglish(ProgressPanelStatus.CANCELLED)

  /** Resolves the English title declared for [targetStatus]. */
  fun titleFor(targetStatus: ProgressPanelStatus = status): String =
    progressTitle.formatEnglish(targetStatus)

  companion object {
    private fun stepTitleOrNull(addItemTitle: String): ToolProgressStepTitle? =
      addItemTitle.takeIf { it.isNotEmpty() }?.let(ToolProgressStepTitle::Literal)

    private fun terminal(
      status: ProgressPanelStatus,
      progressTitle: ToolProgressTitle,
      progressStepTitle: ToolProgressStepTitle?,
      addItemDescription: String,
      skill: Skill?,
      toolCall: ToolCallInfo?,
    ): ToolProgressEvent =
      ToolProgressEvent(
        progressTitle = progressTitle,
        status = status,
        progressStepTitle = progressStepTitle,
        addItemDescription = addItemDescription,
        skill = skill,
        toolCall = toolCall,
      )

    private fun terminal(
      status: ProgressPanelStatus,
      title: String,
      addItemTitle: String,
      addItemDescription: String,
      skill: Skill?,
      toolCall: ToolCallInfo?,
    ): ToolProgressEvent =
      terminal(
        status = status,
        progressTitle = ToolProgressTitle.Literal(title),
        progressStepTitle = stepTitleOrNull(addItemTitle),
        addItemDescription = addItemDescription,
        skill = skill,
        toolCall = toolCall,
      )

    /** Creates an active ([ProgressPanelStatus.IN_PROGRESS]) event with a semantic title. */
    fun inProgress(
      progressTitle: ToolProgressTitle,
      progressStepTitle: ToolProgressStepTitle? = null,
      addItemDescription: String = "",
      skill: Skill? = null,
      toolCall: ToolCallInfo? = null,
    ): ToolProgressEvent =
      ToolProgressEvent(
        progressTitle = progressTitle,
        status = ProgressPanelStatus.IN_PROGRESS,
        progressStepTitle = progressStepTitle,
        addItemDescription = addItemDescription,
        skill = skill,
        toolCall = toolCall,
      )

    /** Creates an active ([ProgressPanelStatus.IN_PROGRESS]) progress event with literal titles. */
    fun inProgress(
      inProgressTitle: String,
      completedTitle: String,
      failedTitle: String,
      cancelledTitle: String,
      addItemTitle: String = "",
      addItemDescription: String = "",
      skill: Skill? = null,
      toolCall: ToolCallInfo? = null,
    ): ToolProgressEvent =
      inProgress(
        progressTitle =
          ToolProgressTitle.Literal(
            inProgressTitle = inProgressTitle,
            completedTitle = completedTitle,
            failedTitle = failedTitle,
            cancelledTitle = cancelledTitle,
          ),
        progressStepTitle = stepTitleOrNull(addItemTitle),
        addItemDescription = addItemDescription,
        skill = skill,
        toolCall = toolCall,
      )

    /** Creates a terminal [ProgressPanelStatus.COMPLETED] event with a semantic title. */
    fun completed(
      progressTitle: ToolProgressTitle,
      progressStepTitle: ToolProgressStepTitle? = null,
      addItemDescription: String = "",
      skill: Skill? = null,
      toolCall: ToolCallInfo? = null,
    ): ToolProgressEvent =
      terminal(
        status = ProgressPanelStatus.COMPLETED,
        progressTitle = progressTitle,
        progressStepTitle = progressStepTitle,
        addItemDescription = addItemDescription,
        skill = skill,
        toolCall = toolCall,
      )

    /** Creates a terminal [ProgressPanelStatus.COMPLETED] event with a literal title. */
    fun completed(
      title: String,
      addItemTitle: String = "",
      addItemDescription: String = "",
      skill: Skill? = null,
      toolCall: ToolCallInfo? = null,
    ): ToolProgressEvent =
      terminal(
        status = ProgressPanelStatus.COMPLETED,
        title = title,
        addItemTitle = addItemTitle,
        addItemDescription = addItemDescription,
        skill = skill,
        toolCall = toolCall,
      )

    /** Creates a terminal [ProgressPanelStatus.FAILED] event with a semantic title. */
    fun failed(
      progressTitle: ToolProgressTitle,
      progressStepTitle: ToolProgressStepTitle? = null,
      addItemDescription: String = "",
      skill: Skill? = null,
      toolCall: ToolCallInfo? = null,
    ): ToolProgressEvent =
      terminal(
        status = ProgressPanelStatus.FAILED,
        progressTitle = progressTitle,
        progressStepTitle = progressStepTitle,
        addItemDescription = addItemDescription,
        skill = skill,
        toolCall = toolCall,
      )

    /** Creates a terminal [ProgressPanelStatus.FAILED] event with a literal title. */
    fun failed(
      title: String,
      addItemTitle: String = "",
      addItemDescription: String = "",
      skill: Skill? = null,
      toolCall: ToolCallInfo? = null,
    ): ToolProgressEvent =
      terminal(
        status = ProgressPanelStatus.FAILED,
        title = title,
        addItemTitle = addItemTitle,
        addItemDescription = addItemDescription,
        skill = skill,
        toolCall = toolCall,
      )

    /** Creates a terminal [ProgressPanelStatus.CANCELLED] event with a semantic title. */
    fun cancelled(
      progressTitle: ToolProgressTitle,
      progressStepTitle: ToolProgressStepTitle? = null,
      addItemDescription: String = "",
      skill: Skill? = null,
      toolCall: ToolCallInfo? = null,
    ): ToolProgressEvent =
      terminal(
        status = ProgressPanelStatus.CANCELLED,
        progressTitle = progressTitle,
        progressStepTitle = progressStepTitle,
        addItemDescription = addItemDescription,
        skill = skill,
        toolCall = toolCall,
      )

    /** Creates a terminal [ProgressPanelStatus.CANCELLED] event with a literal title. */
    fun cancelled(
      title: String,
      addItemTitle: String = "",
      addItemDescription: String = "",
      skill: Skill? = null,
      toolCall: ToolCallInfo? = null,
    ): ToolProgressEvent =
      terminal(
        status = ProgressPanelStatus.CANCELLED,
        title = title,
        addItemTitle = addItemTitle,
        addItemDescription = addItemDescription,
        skill = skill,
        toolCall = toolCall,
      )
  }
}
