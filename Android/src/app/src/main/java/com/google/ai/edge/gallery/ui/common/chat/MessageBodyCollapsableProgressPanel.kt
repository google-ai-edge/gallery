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

package com.google.ai.edge.gallery.ui.common.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Article
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.tools.ProgressPanelStatus
import com.google.ai.edge.gallery.tools.ToolProgressStepTitle
import com.google.ai.edge.gallery.tools.ToolProgressTitle

private const val MAX_DESCRIPTION_LINES = 5

/**
 * A Composable function that displays a rounded rectangle panel with a title and a collapsable
 * section.
 */
@Composable
fun MessageBodyCollapsableProgressPanel(message: ChatMessageCollapsableProgressPanel) {
  var isExpanded by remember { mutableStateOf(false) }
  var showLogsViewer by remember { mutableStateOf(false) }
  val statusDescription =
    stringResource(
      when (message.status) {
        ProgressPanelStatus.IN_PROGRESS -> R.string.cd_progress_panel_in_progress
        ProgressPanelStatus.COMPLETED -> R.string.cd_progress_panel_completed
        ProgressPanelStatus.FAILED -> R.string.cd_progress_panel_failed
        ProgressPanelStatus.CANCELLED -> R.string.cd_progress_panel_cancelled
      }
    )

  val displayTitle = message.progressTitle?.localizedTitle(message.status) ?: message.title

  Column(
    modifier =
      Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)
        .semantics { stateDescription = statusDescription }
        .clickable { isExpanded = !isExpanded }
        .fillMaxWidth()
  ) {
    // Header Row: Contains the title and the expand/collapse button
    Row(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Row(
        modifier = Modifier.weight(1f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        // Leading status indicator on the left.
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(24.dp)) {
          when (message.status) {
            ProgressPanelStatus.IN_PROGRESS ->
              CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            ProgressPanelStatus.COMPLETED ->
              Icon(
                imageVector =
                  when (message.completedIcon) {
                    ProgressPanelIcon.CHECK -> Icons.Rounded.Check
                    ProgressPanelIcon.SKILL -> ImageVector.vectorResource(R.drawable.skill)
                  },
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = LocalContentColor.current,
              )
            ProgressPanelStatus.FAILED ->
              Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = MaterialTheme.colorScheme.error,
              )
            ProgressPanelStatus.CANCELLED ->
              Icon(
                imageVector = Icons.Rounded.Cancel,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
              )
          }
        }

        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
          // Title.
          AnimatedContent(
            targetState = displayTitle,
            transitionSpec = {
              slideInVertically { it } + fadeIn() togetherWith
                slideOutVertically { -it } + fadeOut()
            },
          ) { curTitle ->
            Text(text = curTitle, style = MaterialTheme.typography.labelLarge)
          }
        }
      }

      // Expand/Collapse Button on the right side
      Icon(
        imageVector =
          if (isExpanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
        contentDescription =
          stringResource(if (isExpanded) R.string.cd_collapse_icon else R.string.cd_expand_icon),
      )
    }

    // Collapsable Content: Shown only when isExpanded is true
    AnimatedVisibility(
      visible = isExpanded,
      enter = expandVertically(),
      exit = shrinkVertically(),
    ) {
      Column(
        modifier =
          Modifier.padding(horizontal = 16.dp)
            .padding(
              bottom =
                if (message.logMessages.isEmpty()) {
                  12.dp
                } else {
                  8.dp
                }
            ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        for (item in message.items) {
          Row(
            modifier =
              Modifier.clip(shape = RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(12.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            // A colored dot.
            Box(
              modifier =
                Modifier.size(12.dp)
                  .clip(shape = CircleShape)
                  .background(MaterialTheme.colorScheme.secondaryContainer)
            )
            Column() {
              // Title.
              Text(
                item.progressStepTitle?.localizedTitle() ?: item.title,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(bottom = 2.dp),
              )

              // Description.
              if (item.description.isNotEmpty()) {
                val density = LocalDensity.current
                val maxHeight =
                  with(density) {
                    (MaterialTheme.typography.labelMedium.lineHeight * MAX_DESCRIPTION_LINES).toDp()
                  }
                Text(
                  item.description,
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  modifier =
                    Modifier.heightIn(max = maxHeight).verticalScroll(rememberScrollState()),
                )
              }
            }
          }
        }

        if (message.logMessages.isNotEmpty()) {
          Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.BottomEnd) {
            AssistChip(
              onClick = { showLogsViewer = true },
              label = { Text(stringResource(R.string.view_console_logs)) },
              leadingIcon = {
                Icon(
                  Icons.AutoMirrored.Outlined.Article,
                  contentDescription = null,
                  Modifier.size(AssistChipDefaults.IconSize),
                  tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              },
            )
          }
        }
      }
    }
  }

  if (showLogsViewer) {
    LogsViewer(logs = message.logMessages, onDismissRequest = { showLogsViewer = false })
  }
}

@Composable
private fun ToolProgressTitle.localizedTitle(status: ProgressPanelStatus): String =
  when (this) {
    is ToolProgressTitle.LoadSkill ->
      stringResource(
        when (status) {
          ProgressPanelStatus.IN_PROGRESS -> R.string.tool_progress_loading_skill
          ProgressPanelStatus.COMPLETED -> R.string.tool_progress_loaded_skill
          ProgressPanelStatus.FAILED -> R.string.tool_progress_failed_load_skill
          ProgressPanelStatus.CANCELLED -> R.string.tool_progress_stopped_loading_skill
        },
        skillName,
      )
    is ToolProgressTitle.CallJsScript ->
      stringResource(
        when (status) {
          ProgressPanelStatus.IN_PROGRESS -> R.string.tool_progress_calling_js_script
          ProgressPanelStatus.COMPLETED -> R.string.tool_progress_called_js_script
          ProgressPanelStatus.FAILED -> R.string.tool_progress_failed_call_js_script
          ProgressPanelStatus.CANCELLED -> R.string.tool_progress_stopped_calling_js_script
        },
        scriptPath,
      )
    is ToolProgressTitle.CallSkillFailed ->
      stringResource(R.string.tool_progress_failed_call_skill, skillName)
    is ToolProgressTitle.SkillPermissionDenied ->
      stringResource(R.string.tool_progress_permission_denied_skill, skillName)
    is ToolProgressTitle.ExecuteIntent ->
      stringResource(
        when (status) {
          ProgressPanelStatus.IN_PROGRESS -> R.string.tool_progress_executing_intent
          ProgressPanelStatus.COMPLETED -> R.string.tool_progress_executed_intent
          ProgressPanelStatus.FAILED -> R.string.tool_progress_failed_execute_intent
          ProgressPanelStatus.CANCELLED -> R.string.tool_progress_stopped_executing_intent
        },
        intent,
      )
    is ToolProgressTitle.IntentPermissionDenied ->
      stringResource(R.string.tool_progress_permission_denied_intent, intent)
    is ToolProgressTitle.CallMcpTool ->
      stringResource(
        when (status) {
          ProgressPanelStatus.IN_PROGRESS -> R.string.tool_progress_calling_mcp_tool
          ProgressPanelStatus.COMPLETED -> R.string.tool_progress_called_mcp_tool
          ProgressPanelStatus.FAILED -> R.string.tool_progress_failed_call_mcp_tool
          ProgressPanelStatus.CANCELLED -> R.string.tool_progress_stopped_calling_mcp_tool
        },
        toolName,
      )
    is ToolProgressTitle.McpToolSucceeded ->
      stringResource(R.string.tool_progress_succeeded_calling_mcp_tool, toolName)
    is ToolProgressTitle.McpPermissionDenied ->
      stringResource(R.string.tool_progress_permission_denied_mcp_tool, toolName)
    is ToolProgressTitle.Literal -> formatEnglish(status)
  }

@Composable
private fun ToolProgressStepTitle.localizedTitle(): String =
  when (this) {
    is ToolProgressStepTitle.LoadSkill ->
      stringResource(R.string.tool_progress_step_load_skill, skillName)
    is ToolProgressStepTitle.CallJsScript ->
      stringResource(R.string.tool_progress_step_call_js_script, scriptPath)
    is ToolProgressStepTitle.CallJsScriptFailed ->
      stringResource(R.string.tool_progress_step_call_js_script_failed, scriptPath)
    is ToolProgressStepTitle.ExecuteIntent ->
      stringResource(R.string.tool_progress_step_execute_intent, intent)
    is ToolProgressStepTitle.ExecuteIntentFailed ->
      stringResource(R.string.tool_progress_step_execute_intent_failed, intent)
    ToolProgressStepTitle.IntentResult -> stringResource(R.string.tool_progress_step_result)
    is ToolProgressStepTitle.CallMcpTool ->
      stringResource(R.string.tool_progress_step_call_mcp_tool, toolName)
    is ToolProgressStepTitle.CallMcpToolSucceeded ->
      stringResource(R.string.tool_progress_step_call_mcp_tool_succeeded, toolName)
    is ToolProgressStepTitle.CallMcpToolFailed ->
      stringResource(R.string.tool_progress_step_call_mcp_tool_failed, toolName)
    is ToolProgressStepTitle.Literal -> formatEnglish()
  }
