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

import android.content.Context
import android.util.Log
import com.google.ai.edge.gallery.intents.IntentAction
import com.google.ai.edge.gallery.intents.IntentActionResult
import com.google.ai.edge.gallery.intents.IntentHandler
import com.google.ai.edge.gallery.skills.SkillsProvider
import com.google.ai.edge.litertlm.Tool
import com.google.ai.edge.litertlm.ToolParam
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

private const val TAG = "AGRunIntentTool"
private val SKILL_NAME_SEPARATOR_REGEX = Regex("[\\s_]+")

class RunIntentTool(private val context: Context, private val skillsProvider: SkillsProvider) :
  ToolDefinition {
  override val alwaysAllow: Boolean = false
  @Volatile override var executionContext: ToolExecutionContext? = null

  /** Run an Android intent */
  @Tool(
    description =
      "Run an Android intent. It is used to interact with the app to perform certain actions."
  )
  fun runIntent(
    @ToolParam(description = "The intent to run.") intent: String,
    @ToolParam(
      description = "A JSON string containing the parameter values required for the intent."
    )
    parameters: String,
  ): Map<String, String> {
    val turnExecutionContext = executionContext
    return runBlocking(Dispatchers.Default) {
      val intentAction = IntentAction.from(intent)
      if (intentAction == null) {
        Log.w(TAG, "Intent not found: '$intent'")
        return@runBlocking MissingEntityFallback.resolveError(
          skillsProvider = skillsProvider,
          name = intent,
          entityType = "Intent",
        )
      }
      val toolCall = ToolCallInfo(toolName = "perform_action", args = mapOf("action" to intent))
      if (!isIntentEnabled(intentAction)) {
        Log.w(TAG, "Intent '$intent' is not enabled by any active built-in skill")
        turnExecutionContext?.reportProgress(
          ToolProgressEvent.failed(
            progressTitle = ToolProgressTitle.ExecuteIntent(intent),
            progressStepTitle = ToolProgressStepTitle.ExecuteIntentFailed(intent),
            addItemDescription = "Intent \"$intent\" is not enabled",
            toolCall = toolCall,
          )
        )
        return@runBlocking mapOf(
          "error" to "Intent \"$intent\" is not enabled",
          "status" to "failed",
        )
      }
      val sensitiveDataType = intentAction.sensitiveDataType()
      val readAllowed =
        sensitiveDataType == null ||
          turnExecutionContext?.requestSensitiveRead(type = sensitiveDataType, details = parameters)
            ?: false
      if (!readAllowed) {
        Log.w(TAG, "User did not allow intent '$intent' to read $sensitiveDataType data")
        turnExecutionContext?.reportProgress(
          ToolProgressEvent.failed(
            progressTitle = ToolProgressTitle.IntentPermissionDenied(intent),
            toolCall = toolCall,
          )
        )
        return@runBlocking mapOf("error" to "Permission denied by user", "status" to "failed")
      }
      val actionAllowed =
        !intentAction.requiresExecutionConsent() ||
          turnExecutionContext?.requestActionExecution(actionName = intent, parameters = parameters)
            ?: false
      if (!actionAllowed) {
        Log.w(TAG, "User did not allow intent '$intent'")
        turnExecutionContext?.reportProgress(
          ToolProgressEvent.failed(
            progressTitle = ToolProgressTitle.IntentPermissionDenied(intent),
            toolCall = toolCall,
          )
        )
        return@runBlocking mapOf("error" to "Permission denied by user", "status" to "failed")
      }
      Log.d(TAG, "Run intent. Intent: '$intent', parameters: '$parameters'")
      val intentProgressTitle = ToolProgressTitle.ExecuteIntent(intent)
      turnExecutionContext?.reportProgress(
        ToolProgressEvent.inProgress(
          progressTitle = intentProgressTitle,
          progressStepTitle = ToolProgressStepTitle.ExecuteIntent(intent),
          addItemDescription = "Parameters: $parameters",
          toolCall = toolCall,
        )
      )
      val res =
        try {
          IntentHandler.handleAction(context, intent, parameters) { permission ->
            val permissionAction = RequestPermissionToolAction(permission = permission)
            turnExecutionContext?.actionChannel?.send(permissionAction)
            permissionAction.result.await()
          }
        } catch (e: CancellationException) {
          turnExecutionContext?.reportProgress(
            ToolProgressEvent.cancelled(progressTitle = intentProgressTitle, toolCall = toolCall)
          )
          throw e
        } catch (e: Exception) {
          val errorMessage = e.message ?: "Unknown error"
          Log.e(TAG, "Error executing intent \"$intent\"", e)
          turnExecutionContext?.reportProgress(
            ToolProgressEvent.failed(
              progressTitle = intentProgressTitle,
              progressStepTitle = ToolProgressStepTitle.ExecuteIntentFailed(intent),
              addItemDescription = errorMessage,
              toolCall = toolCall,
            )
          )
          return@runBlocking mapOf("status" to "failed", "error" to errorMessage)
        }
      return@runBlocking when (res) {
        is IntentActionResult.Success -> {
          turnExecutionContext?.reportProgress(
            ToolProgressEvent.completed(progressTitle = intentProgressTitle, toolCall = toolCall)
          )
          mapOf("action" to intent, "parameters" to parameters, "result" to res.result)
        }
        is IntentActionResult.Failure -> {
          turnExecutionContext?.reportProgress(
            ToolProgressEvent.failed(
              progressTitle = intentProgressTitle,
              progressStepTitle = ToolProgressStepTitle.IntentResult,
              addItemDescription = res.error,
              toolCall = toolCall,
            )
          )
          mapOf("status" to "failed", "error" to res.error)
        }
      }
    }
  }

  private suspend fun isIntentEnabled(intentAction: IntentAction): Boolean {
    val expectedSkillNames = intentAction.enablingSkillNames()
    return skillsProvider.getAvailableSkills().any { skill ->
      skill.builtIn &&
        skill.name.trim().lowercase(Locale.ROOT).replace(SKILL_NAME_SEPARATOR_REGEX, "-") in
          expectedSkillNames
    }
  }
}

/**
 * Returns the kind of sensitive user data this intent reads back into the conversation, or null if
 * it reads none. Deliberately exhaustive so that every new intent is classified.
 */
private fun IntentAction.sensitiveDataType(): SensitiveDataType? =
  when (this) {
    IntentAction.READ_CALENDAR_EVENTS -> SensitiveDataType.CALENDAR
    // These hand off to a system screen that the user completes, or return no user data.
    IntentAction.SEND_EMAIL,
    IntentAction.SEND_SMS,
    IntentAction.CREATE_CALENDAR_EVENT,
    IntentAction.GET_CURRENT_DATE_AND_TIME,
    IntentAction.SCHEDULE_NOTIFICATION -> null
  }

/**
 * Returns whether this intent requires explicit per-call user confirmation before executing.
 * Deliberately exhaustive so that every new intent is classified.
 */
private fun IntentAction.requiresExecutionConsent(): Boolean =
  when (this) {
    IntentAction.SEND_EMAIL,
    IntentAction.SEND_SMS,
    IntentAction.CREATE_CALENDAR_EVENT,
    IntentAction.SCHEDULE_NOTIFICATION -> true
    // READ_CALENDAR_EVENTS is already gated by sensitiveDataType(); GET_CURRENT_DATE_AND_TIME only
    // returns the local clock.
    IntentAction.READ_CALENDAR_EVENTS,
    IntentAction.GET_CURRENT_DATE_AND_TIME -> false
  }

/**
 * Returns the normalized built-in skill names authorized to invoke this intent. Only built-in
 * skills can enable system intents so untrusted imported skills cannot unlock disabled intents.
 */
private fun IntentAction.enablingSkillNames(): Set<String> =
  when (this) {
    IntentAction.SEND_EMAIL -> setOf("send-email")
    IntentAction.SEND_SMS -> setOf("send-sms")
    IntentAction.CREATE_CALENDAR_EVENT -> setOf("create-calendar-event")
    IntentAction.READ_CALENDAR_EVENTS -> setOf("read-calendar-events")
    IntentAction.SCHEDULE_NOTIFICATION -> setOf("schedule-notification", "learn-something-new")
    IntentAction.GET_CURRENT_DATE_AND_TIME ->
      setOf(
        "create-calendar-event",
        "read-calendar-events",
        "schedule-notification",
        "learn-something-new",
      )
  }
