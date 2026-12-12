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

import com.google.ai.edge.litertlm.ToolSet
import kotlinx.coroutines.channels.SendChannel

/**
 * Execution context injected into [ToolDefinition] before each loop turn. Responsible for
 * publishing causally ordered tool progress updates and interactive permission/UI prompts from
 * running tools.
 *
 * @property taskId Identifies the specific Gallery feature or task executing the tool.
 * @property sensitiveDataGuard Consent state for sensitive user data, scoped to the conversation
 *   this context was created for. It is stateful and compared by identity, so copies of this
 *   context share the same consent. Deliberately has no default: every new context must decide
 *   whether it continues an existing conversation's consent or starts a new one.
 * @property actionChannel Channel used by tools to emit interactive UI side-effect and permission
 *   requests that await a response via [kotlinx.coroutines.CompletableDeferred].
 * @property onProgress Optional synchronous callback wired by the active runtime stream to emit
 *   causally ordered [ToolProgressEvent]s ahead of subsequent model output or terminal events.
 */
data class ToolExecutionContext(
  val taskId: String,
  val sensitiveDataGuard: SensitiveDataGuard,
  val actionChannel: SendChannel<ToolAction>? = null,
  val onProgress: ((ToolProgressEvent) -> Unit)? = null,
) {
  /**
   * Returns whether a tool may read [type] data with the model-supplied [details], asking the user
   * on [actionChannel] if needed. See [SensitiveDataGuard.requestRead].
   */
  suspend fun requestSensitiveRead(type: SensitiveDataType, details: String): Boolean =
    sensitiveDataGuard.requestRead(type = type, details = details, actionChannel = actionChannel)

  /**
   * Returns whether [scriptName] of a skill may run with [data], asking the user on [actionChannel]
   * if needed. See [SensitiveDataGuard.requestSkillRun].
   */
  suspend fun requestSkillRun(
    skillName: String,
    isBuiltIn: Boolean,
    scriptName: String,
    data: String,
    requireSecret: Boolean = false,
  ): Boolean =
    sensitiveDataGuard.requestSkillRun(
      skillName = skillName,
      isBuiltIn = isBuiltIn,
      scriptName = scriptName,
      data = data,
      actionChannel = actionChannel,
      requireSecret = requireSecret,
    )

  /**
   * Returns whether a side-effecting action [actionName] may execute with [parameters], asking the
   * user on [actionChannel] per call. See [SensitiveDataGuard.requestActionExecution].
   */
  suspend fun requestActionExecution(actionName: String, parameters: String): Boolean =
    sensitiveDataGuard.requestActionExecution(
      actionName = actionName,
      parameters = parameters,
      actionChannel = actionChannel,
    )

  /** Publishes a causally ordered [ToolProgressEvent] to the active agent stream, if attached. */
  fun reportProgress(event: ToolProgressEvent) {
    onProgress?.invoke(event)
  }
}

/**
 * ToolDefinition interface extending LiteRT-LM's [ToolSet]. It represents a single tool. All
 * implementations annotate concrete tool methods with [@Tool] and parameters with [@ToolParam].
 */
interface ToolDefinition : ToolSet {
  /** Whether the tool is always allowed to run. */
  val alwaysAllow: Boolean
  /** Execution context for the current tool turn. */
  var executionContext: ToolExecutionContext?

  /**
   * Attaches and binds the live mobile runtime execution context to this tool instance for the
   * duration of the current agent turn.
   */
  fun onAttach(context: ToolExecutionContext) {
    this.executionContext = context
  }
}
