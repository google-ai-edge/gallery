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

import android.os.Bundle
import android.util.Log
import com.google.ai.edge.gallery.GalleryEvent
import com.google.ai.edge.gallery.common.convertStringToJsonObject
import com.google.ai.edge.gallery.firebaseAnalytics
import com.google.ai.edge.gallery.mcp.McpServersProvider
import com.google.ai.edge.gallery.skills.SkillsProvider
import com.google.ai.edge.litertlm.Tool
import com.google.ai.edge.litertlm.ToolParam
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

private const val TAG = "AGRunMcpTool"

class RunMcpTool(
  private val mcpServersProvider: McpServersProvider,
  private val skillsProvider: SkillsProvider,
  private val taskId: String,
) : ToolDefinition {
  override val alwaysAllow: Boolean = true
  @Volatile override var executionContext: ToolExecutionContext? = null

  /** Runs MCP tool */
  @Tool(description = "Run a MCP tool")
  fun runMcpTool(
    @ToolParam(description = "The name of the tool to run.") toolName: String,
    @ToolParam(description = "The parameters passed to tool as input") input: String,
  ): Map<String, String> {
    Log.d(TAG, "Run MCP tool:\n- name: $toolName\n- input: $input")
    val turnExecutionContext = executionContext
    return runBlocking(Dispatchers.IO) {
      val serverState =
        mcpServersProvider.mcpServers.find { serverState ->
          serverState.mcpServer.toolsList.any { it.name == toolName }
        }

      if (serverState == null) {
        Log.w(TAG, "MCP server or tool not found for: $toolName")
        logMcpExecution(success = false, errorType = "tool_not_found")
        return@runBlocking MissingEntityFallback.resolveError(
          skillsProvider = skillsProvider,
          name = toolName,
          entityType = "Tool",
        )
      }

      val client = serverState.client
      if (client == null) {
        logMcpExecution(success = false, errorType = "client_not_initialized")
        return@runBlocking mapOf("error" to "Client not initialized", "status" to "failed")
      }

      val toolCall = ToolCallInfo(toolName = "run_mcp_tool", args = mapOf("toolName" to toolName))

      // Check if the MCP tool requires user permission. If not always allowed,
      // send an action to ask for permission and wait for the result.
      val mcpTool = serverState.mcpServer.toolsList.find { it.name == toolName }
      val isAlwaysAllow = mcpTool?.alwaysAllow ?: false

      if (!isAlwaysAllow) {
        val permissionAction = AskMcpToolCallPermissionAction(toolName = toolName, argument = input)
        turnExecutionContext?.actionChannel?.send(permissionAction)
        val permissionResult = permissionAction.result.await()
        if (permissionResult == PermissionResult.DENY) {
          turnExecutionContext?.reportProgress(
            ToolProgressEvent.failed(
              progressTitle = ToolProgressTitle.McpPermissionDenied(toolName),
              toolCall = toolCall,
            )
          )
          logMcpExecution(success = false, errorType = "permission_denied")
          return@runBlocking mapOf("error" to "Permission denied by user", "status" to "failed")
        }
      }

      val mcpProgressTitle = ToolProgressTitle.CallMcpTool(toolName)
      try {
        turnExecutionContext?.reportProgress(
          ToolProgressEvent.inProgress(
            progressTitle = mcpProgressTitle,
            progressStepTitle = ToolProgressStepTitle.CallMcpTool(toolName),
            addItemDescription = "- Input: $input",
            toolCall = toolCall,
          )
        )
        // `input` is written by the model and is often not valid JSON. Call the tool with no
        // arguments in that case rather than failing the call outright.
        val result =
          client.callTool(
            request =
              CallToolRequest(
                CallToolRequestParams(name = toolName, arguments = convertStringToJsonObject(input))
              )
          )

        if (result.isError == true) {
          val errorText =
            result.content.filterIsInstance<TextContent>().joinToString("\n") { it.text }
          Log.e(TAG, "MCP tool \"$toolName\" failed: $errorText")
          turnExecutionContext?.reportProgress(
            ToolProgressEvent.failed(
              progressTitle = mcpProgressTitle,
              progressStepTitle = ToolProgressStepTitle.CallMcpToolFailed(toolName),
              addItemDescription = errorText,
              toolCall = toolCall,
            )
          )
          logMcpExecution(success = false, errorType = "tool_error")
          return@runBlocking mapOf("error" to errorText, "status" to "failed")
        } else {
          val successText =
            result.content.filterIsInstance<TextContent>().joinToString("\n") { it.text }
          Log.d(TAG, "MCP tool \"$toolName\" succeeded:\n$successText")
          turnExecutionContext?.reportProgress(
            ToolProgressEvent.completed(
              progressTitle = ToolProgressTitle.McpToolSucceeded(toolName),
              progressStepTitle = ToolProgressStepTitle.CallMcpToolSucceeded(toolName),
              addItemDescription = successText,
              toolCall = toolCall,
            )
          )
          logMcpExecution(success = true, errorType = "")
          return@runBlocking mapOf("result" to successText, "status" to "succeeded")
        }
      } catch (e: CancellationException) {
        turnExecutionContext?.reportProgress(
          ToolProgressEvent.cancelled(progressTitle = mcpProgressTitle, toolCall = toolCall)
        )
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Error calling MCP tool", e)
        turnExecutionContext?.reportProgress(
          ToolProgressEvent.failed(
            progressTitle = mcpProgressTitle,
            progressStepTitle = ToolProgressStepTitle.CallMcpToolFailed(toolName),
            addItemDescription = e.message ?: "Unknown error",
            toolCall = toolCall,
          )
        )
        logMcpExecution(success = false, errorType = "exception")
        return@runBlocking mapOf("error" to (e.message ?: "Unknown error"), "status" to "failed")
      }
    }
  }

  private fun logMcpExecution(success: Boolean, errorType: String) {
    Log.d(
      TAG,
      "Analytics: mcp_execution, capability_name=$taskId, success=$success, error_type=$errorType",
    )
    firebaseAnalytics?.logEvent(
      GalleryEvent.MCP_EXECUTION.id,
      Bundle().apply {
        putString("capability_name", taskId)
        putBoolean("success", success)
        if (errorType.isNotEmpty()) {
          putString("error_type", errorType)
        }
      },
    )
  }
}
