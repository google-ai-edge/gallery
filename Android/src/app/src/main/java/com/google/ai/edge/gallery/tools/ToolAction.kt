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

import com.squareup.moshi.JsonClass
import kotlinx.coroutines.CompletableDeferred

/** Enumerates the types of interactive action requests produced by running tool definitions. */
enum class ToolActionName() {
  CALL_JS_SKILL,
  ASK_INFO,
  REQUEST_PERMISSION,
  ASK_MCP_TOOL_CALL_PERMISSION,
  ASK_SENSITIVE_DATA_PERMISSION,
}

/**
 * Base class for dynamic side-effect, communication, and authorization actions emitted by a running
 * tool into [ToolExecutionContext.actionChannel].
 *
 * @property name Identifies the category of this tool action.
 */
open class ToolAction(val name: ToolActionName)

/**
 * Emitted when a tool executes an external JavaScript skill script inside an embedded JS/WebView
 * runtime.
 *
 * @property url The URL or local asset path of the target JavaScript skill script.
 * @property data A JSON-formatted input string passed into the script execution.
 * @property secret An optional secret (e.g., API token) injected into the script if required.
 * @property skillName The canonical name of the skill being executed, or empty when callers fall
 *   back to deriving the skill name from [url].
 * @property result Completed with the raw JSON result string produced by the JS execution.
 */
class CallJsToolAction(
  val url: String,
  val data: String,
  val secret: String = "",
  val skillName: String = "",
  val result: CompletableDeferred<String> = CompletableDeferred(),
) : ToolAction(name = ToolActionName.CALL_JS_SKILL) {}

/**
 * Emitted to display an interactive dialog prompting the user for required text information (such
 * as an API token or parameter).
 *
 * @property dialogTitle The header text displayed on the prompt dialog.
 * @property fieldLabel The descriptive label telling the user what information must be entered.
 * @property result Completed with the text value entered by the user.
 */
class AskInfoToolAction(
  val dialogTitle: String,
  val fieldLabel: String,
  val result: CompletableDeferred<String> = CompletableDeferred(),
) : ToolAction(name = ToolActionName.ASK_INFO)

/**
 * Emitted to request an Android system permission (e.g., calendar or camera access) required by a
 * tool or intent.
 *
 * @property permission The Android permission string (e.g., `Manifest.permission.READ_CALENDAR`).
 * @property result Completed with true if the user granted the permission, false if denied.
 */
class RequestPermissionToolAction(
  val permission: String,
  val result: CompletableDeferred<Boolean> = CompletableDeferred(),
) : ToolAction(name = ToolActionName.REQUEST_PERMISSION)

/** Represents the result of a permission request in [AskMcpToolCallPermissionAction]. */
enum class PermissionResult {
  DENY,
  ALLOW_ONCE,
  ALWAYS_ALLOW,
}

/** The user's decision on an [AskSensitiveDataPermissionAction]. */
enum class SensitiveDataDecision {
  DENY,
  ALLOW_ONCE,
  /** Allow without asking again for the rest of the current conversation. */
  ALLOW_FOR_CONVERSATION,
}

/** Categories of permission-gated user data that a tool can read into the conversation. */
enum class SensitiveDataType {
  CALENDAR
}

/** A decision that an [AskSensitiveDataPermissionAction] asks the user to make. */
sealed interface SensitiveDataRequest {
  /**
   * A tool is about to read [type] data from the device into the conversation.
   *
   * @property details The model-supplied parameters of the read (e.g. the date to read).
   */
  data class Read(val type: SensitiveDataType, val details: String) : SensitiveDataRequest

  /**
   * A third-party skill's script is about to run while sensitive data may be in the conversation.
   *
   * @property skillName The name of the skill.
   * @property scriptName The model-chosen script file to load, which the skill also receives.
   * @property data The model-supplied data passed to the script.
   */
  data class ShareWithSkill(val skillName: String, val scriptName: String, val data: String) :
    SensitiveDataRequest

  /**
   * A third-party or secret-requiring skill script is about to run.
   *
   * @property skillName The name of the skill.
   * @property scriptName The model-chosen script file to load.
   * @property data The model-supplied data passed to the script.
   */
  data class RunSkill(val skillName: String, val scriptName: String, val data: String) :
    SensitiveDataRequest

  /**
   * A side-effecting system action / Android intent is about to run on the model's behalf.
   *
   * @property actionName The intent or action name (e.g. `send_email`, `schedule_notification`).
   * @property parameters The model-supplied JSON parameters for the action.
   */
  data class RunAction(val actionName: String, val parameters: String) : SensitiveDataRequest
}

/**
 * Emitted to ask the user before sensitive user data is accessed on the model's behalf. Unlike
 * [RequestPermissionToolAction], which asks once for an Android runtime permission, this is asked
 * per conversation so that a prompt-injected model cannot read the data silently.
 *
 * @property request What the user is asked to allow.
 * @property result Completed with the user's decision.
 */
class AskSensitiveDataPermissionAction(
  val request: SensitiveDataRequest,
  val result: CompletableDeferred<SensitiveDataDecision> = CompletableDeferred(),
) : ToolAction(name = ToolActionName.ASK_SENSITIVE_DATA_PERMISSION)

/**
 * Emitted to request user permission for a specific Model Context Protocol (MCP) tool invocation.
 *
 * @property serverUrl The URL of the MCP server hosting the tool about to be executed.
 * @property toolName The name of the MCP tool about to be executed.
 * @property argument The JSON string of arguments to be passed to the MCP tool.
 * @property result Completed with the user's decision ([PermissionResult]).
 */
class AskMcpToolCallPermissionAction(
  val serverUrl: String,
  val toolName: String,
  val argument: String,
  val result: CompletableDeferred<PermissionResult> = CompletableDeferred(),
) : ToolAction(name = ToolActionName.ASK_MCP_TOOL_CALL_PERMISSION)

/**
 * Parsed JSON data returned from a JavaScript skill execution (`[CallJsToolAction]`).
 *
 * @property result The textual response or return value produced by the script.
 * @property error An error message if the JavaScript execution threw an exception or failed.
 * @property image An optional image side-effect returned by the script.
 * @property webview An optional embedded web view side-effect returned by the script.
 */
@JsonClass(generateAdapter = true)
data class CallJsSkillResult(
  val result: String?,
  val error: String?,
  val image: CallJsSkillResultImage?,
  val webview: CallJsSkillResultWebview?,
)

/** Represents an image side-effect returned by a JavaScript skill, encoded as a [base64] string. */
@JsonClass(generateAdapter = true) data class CallJsSkillResultImage(val base64: String?)

/**
 * Represents an embedded web view side-effect returned by a JavaScript skill to be rendered inside
 * the chat flow.
 */
@JsonClass(generateAdapter = true)
data class CallJsSkillResultWebview(
  val url: String?,
  val iframe: Boolean?,
  // width/height.
  //
  // In the app the webview always takes the full width of the screen. This value is used to
  // calculate the height of the webview. Default is 4:3.
  val aspectRatio: Float?,
)
