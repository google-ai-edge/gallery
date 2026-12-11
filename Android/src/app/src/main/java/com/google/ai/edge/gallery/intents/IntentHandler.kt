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
package com.google.ai.edge.gallery.intents

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import android.util.Log
import androidx.core.content.ContextCompat.checkSelfPermission
import androidx.core.net.toUri
import com.google.ai.edge.gallery.notifications.NotificationScheduleManagerEntryPoint
import com.google.ai.edge.gallery.proto.scheduledNotification
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonClass
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.Moshi
import dagger.hilt.android.EntryPointAccessors
import java.io.IOException
import java.text.SimpleDateFormat
import java.time.Clock
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

@JsonClass(generateAdapter = true)
data class SendEmailParams(
  val extra_email: String,
  val extra_subject: String,
  val extra_text: String,
)

@JsonClass(generateAdapter = true)
data class SendSmsParams(val phone_number: String, val sms_body: String)

@JsonClass(generateAdapter = true)
data class CreateCalendarEventParams(
  val title: String,
  val description: String,
  val begin_time: String,
  val end_time: String,
)

@JsonClass(generateAdapter = true) data class ReadCalendarEventsParams(val date: String)

@JsonClass(generateAdapter = true)
data class CalendarEventDto(
  val title: String,
  val description: String,
  val begin_time: String,
  val end_time: String,
)

@JsonClass(generateAdapter = true)
data class ReadCalendarEventsResponse(val events: List<CalendarEventDto>)

enum class IntentAction(val action: String) {
  SEND_EMAIL("send_email"),
  SEND_SMS("send_sms"),
  CREATE_CALENDAR_EVENT("create_calendar_event"),
  READ_CALENDAR_EVENTS("read_calendar_events"),
  GET_CURRENT_DATE_AND_TIME("get_current_date_and_time"),
  SCHEDULE_NOTIFICATION("schedule_notification");

  companion object {
    fun from(action: String): IntentAction? = entries.find { it.action == action }
  }
}

internal sealed interface ScheduleTiming {
  data object Daily : ScheduleTiming

  data class OneTime(val date: LocalDate) : ScheduleTiming
}

private fun formatDateTime(date: LocalDate, hour: Int, minute: Int): String =
  String.format(
    Locale.US,
    "%04d-%02d-%02d %02d:%02d",
    date.year,
    date.monthValue,
    date.dayOfMonth,
    hour,
    minute,
  )

internal data class ScheduleNotificationRequest(
  val title: String,
  val message: String,
  val hour: Int,
  val minute: Int,
  val timing: ScheduleTiming,
  val deeplink: String? = null,
  val taskId: String? = null,
  val modelName: String? = null,
) {
  fun scheduledForDescription(): String =
    when (val resolvedTiming = timing) {
      ScheduleTiming.Daily -> String.format(Locale.US, "daily at %02d:%02d", hour, minute)
      is ScheduleTiming.OneTime -> formatDateTime(resolvedTiming.date, hour, minute)
    }
}

private const val INVALID_SCHEDULE_JSON_OBJECT_ERROR =
  "invalid JSON object (expected an object containing title, message, and either offset_minutes " +
    "or hour 0-23 and minute 0-59)."
private const val MISSING_SCHEDULE_REQUIRED_PARAMS_ERROR =
  "missing required parameters (title, message, and either offset_minutes or hour 0-23 and " +
    "minute 0-59)."

private data class RawScheduleNotificationParams(
  val title: String? = null,
  val message: String? = null,
  val hour: Int? = null,
  val minute: Int? = null,
  val deeplink: String? = null,
  val taskId: String? = null,
  val modelName: String? = null,
  val year: Int? = null,
  val month: Int? = null,
  val day: Int? = null,
  val offsetMinutes: Long? = null,
  val offsetDays: Long? = null,
  val weekday: String? = null,
  val repeatDaily: Boolean? = null,
)

private class ScheduleJsonFormatException(override val message: String, cause: Throwable? = null) :
  RuntimeException(message, cause)

private object RawScheduleNotificationParamsAdapter : JsonAdapter<RawScheduleNotificationParams>() {
  private fun readStrictString(reader: JsonReader, field: String): String {
    if (reader.peek() != JsonReader.Token.STRING) {
      throw ScheduleJsonFormatException("invalid '$field': expected a string.")
    }
    return reader.nextString()
  }

  private fun readOptionalStrictString(reader: JsonReader, field: String): String? =
    when (reader.peek()) {
      JsonReader.Token.NULL -> {
        reader.nextNull<Unit>()
        null
      }
      JsonReader.Token.STRING -> reader.nextString()
      else -> throw ScheduleJsonFormatException("invalid '$field': expected a string.")
    }

  private fun readOptionalStrictInt(reader: JsonReader, field: String): Int? =
    when (reader.peek()) {
      JsonReader.Token.NULL -> {
        reader.nextNull<Unit>()
        null
      }
      JsonReader.Token.NUMBER ->
        try {
          reader.nextInt()
        } catch (e: JsonDataException) {
          throw ScheduleJsonFormatException(
            "invalid '$field': expected an unquoted JSON integer (no quotes).",
            e,
          )
        }
      else ->
        throw ScheduleJsonFormatException(
          "invalid '$field': expected an unquoted JSON integer (no quotes)."
        )
    }

  private fun readOptionalStrictLong(reader: JsonReader, field: String): Long? =
    when (reader.peek()) {
      JsonReader.Token.NULL -> {
        reader.nextNull<Unit>()
        null
      }
      JsonReader.Token.NUMBER ->
        try {
          reader.nextLong()
        } catch (e: JsonDataException) {
          throw ScheduleJsonFormatException(
            "invalid '$field': expected an unquoted JSON integer (no quotes).",
            e,
          )
        }
      else ->
        throw ScheduleJsonFormatException(
          "invalid '$field': expected an unquoted JSON integer (no quotes)."
        )
    }

  private fun readOptionalStrictBoolean(reader: JsonReader, field: String): Boolean? =
    when (reader.peek()) {
      JsonReader.Token.NULL -> {
        reader.nextNull<Unit>()
        null
      }
      JsonReader.Token.BOOLEAN -> reader.nextBoolean()
      else -> throw ScheduleJsonFormatException("invalid '$field': expected a boolean.")
    }

  override fun fromJson(reader: JsonReader): RawScheduleNotificationParams {
    if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
      throw ScheduleJsonFormatException(INVALID_SCHEDULE_JSON_OBJECT_ERROR)
    }
    var title: String? = null
    var message: String? = null
    var hour: Int? = null
    var minute: Int? = null
    var deeplink: String? = null
    var taskId: String? = null
    var modelName: String? = null
    var year: Int? = null
    var month: Int? = null
    var day: Int? = null
    var offsetMinutes: Long? = null
    var offsetDays: Long? = null
    var weekday: String? = null
    var repeatDaily: Boolean? = null

    reader.beginObject()
    while (reader.hasNext()) {
      when (reader.nextName()) {
        "title" -> title = readStrictString(reader, "title")
        "message" -> message = readStrictString(reader, "message")
        "hour" -> hour = readOptionalStrictInt(reader, "hour")
        "minute" -> minute = readOptionalStrictInt(reader, "minute")
        "deeplink" -> deeplink = readOptionalStrictString(reader, "deeplink")
        "task_id" -> taskId = readOptionalStrictString(reader, "task_id")
        "model_name" -> modelName = readOptionalStrictString(reader, "model_name")
        "year" -> year = readOptionalStrictInt(reader, "year")
        "month" -> month = readOptionalStrictInt(reader, "month")
        "day" -> day = readOptionalStrictInt(reader, "day")
        "offset_minutes" -> offsetMinutes = readOptionalStrictLong(reader, "offset_minutes")
        "offset_days" -> offsetDays = readOptionalStrictLong(reader, "offset_days")
        "weekday" -> weekday = readOptionalStrictString(reader, "weekday")
        "repeat_daily" -> repeatDaily = readOptionalStrictBoolean(reader, "repeat_daily")
        else -> reader.skipValue()
      }
    }
    reader.endObject()

    return RawScheduleNotificationParams(
      title = title,
      message = message,
      hour = hour,
      minute = minute,
      deeplink = deeplink,
      taskId = taskId,
      modelName = modelName,
      year = year,
      month = month,
      day = day,
      offsetMinutes = offsetMinutes,
      offsetDays = offsetDays,
      weekday = weekday,
      repeatDaily = repeatDaily,
    )
  }

  override fun toJson(writer: JsonWriter, value: RawScheduleNotificationParams?) {
    throw UnsupportedOperationException("Serialization of RawScheduleNotificationParams is unused")
  }
}

sealed interface IntentActionResult {
  data class Success(val result: String) : IntentActionResult

  data class Failure(val error: String) : IntentActionResult
}

internal sealed interface ScheduleNotificationParseResult {
  data class Valid(val request: ScheduleNotificationRequest) : ScheduleNotificationParseResult

  data class Invalid(val error: String) : ScheduleNotificationParseResult
}

object IntentHandler {
  private const val TAG = "AGIntentHandler"
  private val SUPPORTED_YEARS = 2000..9999
  // Coarse bounds (~8,200 years) checked before date/instant arithmetic so extreme 64-bit offsets
  // fail fast ahead of the exact SUPPORTED_YEARS check.
  private const val MAX_GREGORIAN_OFFSET_DAYS = 3_000_000L
  private const val MAX_GREGORIAN_OFFSET_MINUTES = 4_300_000_000L
  private val CURRENT_DATE_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss EEEE zzz", Locale.US)
      .withChronology(IsoChronology.INSTANCE)
  private val moshi: Moshi = Moshi.Builder().build()

  private fun invalidSchedule(
    reason: String,
    retryHint: String? = null,
  ): ScheduleNotificationParseResult.Invalid {
    val suffix = if (retryHint != null) " $retryHint" else "."
    return ScheduleNotificationParseResult.Invalid(
      "Notification NOT scheduled: $reason Do NOT output any text; immediately retry " +
        "run_intent(intent='schedule_notification', ...)$suffix"
    )
  }

  /**
   * Formats the current time from [clock] using ISO/Gregorian chronology and [Locale.US] as
   * `yyyy-MM-dd'T'HH:mm:ss EEEE zzz` (matching iOS `PerformActionTool.formatCurrentDateAndTime`).
   */
  internal fun formatCurrentDateAndTime(clock: Clock = Clock.systemDefaultZone()): String =
    ZonedDateTime.now(clock).format(CURRENT_DATE_TIME_FORMATTER)

  /**
   * Parses and validates `schedule_notification` JSON parameters using strict Moshi [JsonReader]
   * token checks and `java.time` ISO/Gregorian calendar validation.
   */
  internal fun parseScheduleNotificationParameters(
    parameters: String,
    clock: Clock = Clock.systemDefaultZone(),
  ): ScheduleNotificationParseResult {
    val params =
      try {
        RawScheduleNotificationParamsAdapter.fromJson(parameters)
      } catch (e: ScheduleJsonFormatException) {
        return invalidSchedule(e.message)
      } catch (e: IOException) {
        Log.d(TAG, "Failed to parse schedule_notification JSON", e)
        return invalidSchedule(INVALID_SCHEDULE_JSON_OBJECT_ERROR)
      } catch (e: JsonDataException) {
        Log.d(TAG, "Malformed schedule_notification JSON", e)
        return invalidSchedule(INVALID_SCHEDULE_JSON_OBJECT_ERROR)
      } ?: return invalidSchedule(INVALID_SCHEDULE_JSON_OBJECT_ERROR)

    val rawTitle = params.title
    val rawMessage = params.message
    if (rawTitle == null || rawMessage == null) {
      return invalidSchedule(MISSING_SCHEDULE_REQUIRED_PARAMS_ERROR)
    }

    val title = rawTitle.trim()
    val message = rawMessage.trim()
    if (title.isEmpty() || message.isEmpty()) {
      return invalidSchedule(
        "title and message must be non-empty strings.",
        retryHint = "with a non-empty title and message.",
      )
    }

    val deeplink = params.deeplink?.trim()?.takeIf { it.isNotEmpty() }
    val taskId = params.taskId?.trim()?.takeIf { it.isNotEmpty() }
    val modelName = params.modelName?.trim()?.takeIf { it.isNotEmpty() }

    val offsetMinutes = params.offsetMinutes
    if (offsetMinutes != null) {
      return resolveOffsetMinutesSchedule(
        params = params,
        offsetMinutes = offsetMinutes,
        title = title,
        message = message,
        deeplink = deeplink,
        taskId = taskId,
        modelName = modelName,
        clock = clock,
      )
    }

    val hour = params.hour
    val minute = params.minute
    if (hour == null || minute == null) {
      return invalidSchedule(MISSING_SCHEDULE_REQUIRED_PARAMS_ERROR)
    }

    if (hour !in 0..23 || minute !in 0..59) {
      return invalidSchedule(
        "invalid time $hour:$minute (hour must be 0-23 and minute must be 0-59).",
        retryHint = "with a valid 24-hour time.",
      )
    }

    val hasExplicitDateField = params.year != null || params.month != null || params.day != null
    if (params.repeatDaily == true) {
      if (params.offsetDays != null || params.weekday != null || hasExplicitDateField) {
        return invalidSchedule(
          "repeat_daily: true cannot be combined with offset_days, weekday, or year/month/day; " +
            "omit date fields for a daily repeating notification, or set repeat_daily: false " +
            "for a one-time notification."
        )
      }
      return ScheduleNotificationParseResult.Valid(
        ScheduleNotificationRequest(
          title = title,
          message = message,
          hour = hour,
          minute = minute,
          timing = ScheduleTiming.Daily,
          deeplink = deeplink,
          taskId = taskId,
          modelName = modelName,
        )
      )
    }

    val nowLocal = ZonedDateTime.now(clock).toLocalDateTime().truncatedTo(ChronoUnit.MINUTES)
    val nowDate = nowLocal.toLocalDate()
    val targetTime = LocalTime.of(hour, minute)

    val offsetDays = params.offsetDays
    val rawWeekday = params.weekday
    val specifiedDateModes =
      (if (offsetDays != null) 1 else 0) +
        (if (rawWeekday != null) 1 else 0) +
        (if (hasExplicitDateField) 1 else 0)
    if (specifiedDateModes > 1) {
      return invalidSchedule(
        "specify only ONE date mode (not multiple): send ONLY offset_days, OR ONLY weekday, OR " +
          "ONLY year/month/day, and omit all other date fields."
      )
    }

    val resolvedDate =
      when {
        offsetDays != null -> {
          if (offsetDays < 0L) {
            return invalidSchedule(
              "invalid offset_days $offsetDays (must be a non-negative integer)."
            )
          }
          if (offsetDays > MAX_GREGORIAN_OFFSET_DAYS) {
            return invalidSchedule(
              "offset_days $offsetDays resolves outside supported years 2000-9999."
            )
          }
          val targetDate = nowDate.plusDays(offsetDays)
          if (targetDate.year !in SUPPORTED_YEARS) {
            return invalidSchedule(
              "offset_days $offsetDays resolves outside supported years 2000-9999."
            )
          }
          targetDate
        }
        rawWeekday != null -> {
          val targetDayOfWeek =
            parseDayOfWeek(rawWeekday)
              ?: return invalidSchedule(
                "invalid weekday '$rawWeekday' (must be one of: monday, tuesday, wednesday, " +
                  "thursday, friday, saturday, sunday)."
              )
          val adjuster =
            if (targetTime <= nowLocal.toLocalTime()) {
              TemporalAdjusters.next(targetDayOfWeek)
            } else {
              TemporalAdjusters.nextOrSame(targetDayOfWeek)
            }
          val targetDate = nowDate.with(adjuster)
          if (targetDate.year !in SUPPORTED_YEARS) {
            return invalidSchedule("unable to resolve weekday '$rawWeekday'.")
          }
          targetDate
        }
        else -> {
          val explicitYear = params.year
          val explicitMonth = params.month
          val explicitDay = params.day
          if (explicitYear == null || explicitMonth == null || explicitDay == null) {
            return invalidSchedule(
              "one-time notifications require either offset_days (integer >= 0), weekday " +
                "('monday'..'sunday'), OR all three of year, month, and day (or set " +
                "repeat_daily: true for a daily repeating notification)."
            )
          }

          if (explicitYear !in SUPPORTED_YEARS) {
            return invalidSchedule(
              "invalid year $explicitYear (must be a 4-digit year between 2000 and 9999).",
              retryHint = "with a valid 4-digit year.",
            )
          }

          try {
            LocalDate.of(explicitYear, explicitMonth, explicitDay)
          } catch (_: DateTimeException) {
            return invalidSchedule(
              "invalid calendar date $explicitYear-$explicitMonth-$explicitDay.",
              retryHint = "with a valid Gregorian year, month, and day.",
            )
          }
        }
      }

    val scheduledDateTime = LocalDateTime.of(resolvedDate, targetTime)
    if (!scheduledDateTime.isAfter(nowLocal)) {
      val scheduledStr = formatDateTime(resolvedDate, hour, minute)
      val currentStr = formatDateTime(nowDate, nowLocal.hour, nowLocal.minute)
      return invalidSchedule(
        "scheduled time $scheduledStr is in the past (current local time is $currentStr).",
        retryHint = "with a future date and time.",
      )
    }

    return ScheduleNotificationParseResult.Valid(
      ScheduleNotificationRequest(
        title = title,
        message = message,
        hour = hour,
        minute = minute,
        timing = ScheduleTiming.OneTime(resolvedDate),
        deeplink = deeplink,
        taskId = taskId,
        modelName = modelName,
      )
    )
  }

  private fun resolveOffsetMinutesSchedule(
    params: RawScheduleNotificationParams,
    offsetMinutes: Long,
    title: String,
    message: String,
    deeplink: String?,
    taskId: String?,
    modelName: String?,
    clock: Clock,
  ): ScheduleNotificationParseResult {
    if (params.repeatDaily == true) {
      return invalidSchedule(
        "repeat_daily: true cannot be combined with offset_minutes, offset_days, weekday, or " +
          "year/month/day; omit date/offset fields for a daily repeating notification, or set " +
          "repeat_daily: false for a one-time notification."
      )
    }
    val hasConflictingFields =
      params.hour != null ||
        params.minute != null ||
        params.offsetDays != null ||
        params.weekday != null ||
        params.year != null ||
        params.month != null ||
        params.day != null
    if (hasConflictingFields) {
      return invalidSchedule(
        "offset_minutes cannot be combined with hour, minute, offset_days, weekday, or " +
          "year/month/day; use either offset_minutes alone or hour/minute with a date mode."
      )
    }
    if (offsetMinutes <= 0L) {
      return invalidSchedule(
        "invalid offset_minutes $offsetMinutes (must be a positive integer > 0)."
      )
    }
    if (offsetMinutes > MAX_GREGORIAN_OFFSET_MINUTES) {
      return invalidSchedule(
        "offset_minutes $offsetMinutes resolves outside supported years 2000-9999."
      )
    }
    // Resolve the exact future instant in the local zone. Note that NotificationScheduleManager
    // stores and schedules local wall-clock (year, month, day, hour, minute) fields without a UTC
    // offset, so a target landing in the second occurrence of a DST fall-back repeated hour
    // resolves to that wall-clock hour/minute.
    val nowZoned = ZonedDateTime.now(clock)
    val targetDateTime =
      nowZoned.toInstant().plus(offsetMinutes, ChronoUnit.MINUTES).atZone(nowZoned.zone)
    if (targetDateTime.year !in SUPPORTED_YEARS) {
      return invalidSchedule(
        "offset_minutes $offsetMinutes resolves outside supported years 2000-9999."
      )
    }
    return ScheduleNotificationParseResult.Valid(
      ScheduleNotificationRequest(
        title = title,
        message = message,
        hour = targetDateTime.hour,
        minute = targetDateTime.minute,
        timing = ScheduleTiming.OneTime(targetDateTime.toLocalDate()),
        deeplink = deeplink,
        taskId = taskId,
        modelName = modelName,
      )
    )
  }

  internal fun buildScheduleNotificationDeeplink(request: ScheduleNotificationRequest): String {
    if (request.deeplink != null) {
      return request.deeplink
    }
    val builder = Uri.Builder().scheme("com.google.ai.edge.gallery")
    when {
      request.taskId != null && request.modelName != null ->
        builder.authority("model").appendPath(request.taskId).appendPath(request.modelName)
      request.taskId != null -> builder.authority(request.taskId).appendPath("")
      else -> builder.authority("llm_agent_chat").appendPath("")
    }
    return builder.appendQueryParameter("query", request.message).build().toString()
  }

  private fun parseDayOfWeek(raw: String): DayOfWeek? =
    when (raw.trim().lowercase(Locale.US)) {
      "sunday" -> DayOfWeek.SUNDAY
      "monday" -> DayOfWeek.MONDAY
      "tuesday" -> DayOfWeek.TUESDAY
      "wednesday" -> DayOfWeek.WEDNESDAY
      "thursday" -> DayOfWeek.THURSDAY
      "friday" -> DayOfWeek.FRIDAY
      "saturday" -> DayOfWeek.SATURDAY
      else -> null
    }

  suspend fun handleAction(
    context: Context,
    action: String,
    parameters: String,
    // requestPermission is a suspend function that takes a permission string and returns true if
    // the permission is granted, false otherwise.
    requestPermission: suspend (String) -> Boolean,
  ): IntentActionResult {
    return when (IntentAction.from(action)) {
      IntentAction.SEND_EMAIL -> {
        try {
          val jsonAdapter = moshi.adapter(SendEmailParams::class.java)
          val params = jsonAdapter.fromJson(parameters)
          if (params != null) {
            val intent =
              Intent(Intent.ACTION_SEND).apply {
                data = "mailto:".toUri()
                type = "text/plain"
                putExtra(Intent.EXTRA_EMAIL, arrayOf(params.extra_email))
                putExtra(Intent.EXTRA_SUBJECT, params.extra_subject)
                putExtra(Intent.EXTRA_TEXT, params.extra_text)
              }
            context.startActivity(intent)
            IntentActionResult.Success("succeeded")
          } else {
            Log.e(TAG, "Failed to parse send_email parameters: $parameters")
            IntentActionResult.Failure("Failed to parse send_email parameters.")
          }
        } catch (e: Exception) {
          Log.e(TAG, "Failed to parse send_email parameters: $parameters", e)
          IntentActionResult.Failure("Failed to send email: ${e.message ?: "invalid parameters"}")
        }
      }
      IntentAction.SEND_SMS -> {
        try {
          val jsonAdapter = moshi.adapter(SendSmsParams::class.java)
          val params = jsonAdapter.fromJson(parameters)
          if (params != null) {
            val uri = "smsto:${params.phone_number}".toUri()
            val intent = Intent(Intent.ACTION_SENDTO, uri)
            intent.putExtra("sms_body", params.sms_body)
            context.startActivity(intent)
            IntentActionResult.Success("succeeded")
          } else {
            Log.e(TAG, "Failed to parse send_sms parameters: $parameters")
            IntentActionResult.Failure("Failed to parse send_sms parameters.")
          }
        } catch (e: Exception) {
          Log.e(TAG, "Failed to parse send_sms parameters: $parameters", e)
          IntentActionResult.Failure("Failed to send SMS: ${e.message ?: "invalid parameters"}")
        }
      }
      IntentAction.CREATE_CALENDAR_EVENT -> {
        try {
          val jsonAdapter = moshi.adapter(CreateCalendarEventParams::class.java)
          val params = jsonAdapter.fromJson(parameters)
          if (params != null) {
            val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault())
            val beginTimeMillis = format.parse(params.begin_time)?.time ?: 0L
            val endTimeMillis = format.parse(params.end_time)?.time ?: 0L
            val intent =
              Intent(Intent.ACTION_INSERT).apply {
                data = Events.CONTENT_URI
                putExtra(Events.TITLE, params.title)
                putExtra(Events.DESCRIPTION, params.description)
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, beginTimeMillis)
                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endTimeMillis)
              }
            context.startActivity(intent)
            IntentActionResult.Success("succeeded")
          } else {
            Log.e(TAG, "Failed to parse create_calendar_event parameters: $parameters")
            IntentActionResult.Failure("Failed to parse create_calendar_event parameters.")
          }
        } catch (e: Exception) {
          Log.e(TAG, "Failed to parse create_calendar_event parameters: $parameters", e)
          IntentActionResult.Failure(
            "Failed to create calendar event: ${e.message ?: "invalid parameters"}"
          )
        }
      }
      IntentAction.READ_CALENDAR_EVENTS -> {
        readCalendarEvents(context, parameters, requestPermission)
      }
      IntentAction.GET_CURRENT_DATE_AND_TIME -> {
        val currentDateAndTime = formatCurrentDateAndTime()
        Log.d(
          TAG,
          "get_current_date_and_time via handleAction. Current date and time: $currentDateAndTime",
        )
        IntentActionResult.Success(currentDateAndTime)
      }
      IntentAction.SCHEDULE_NOTIFICATION -> {
        scheduleNotification(context, parameters)
      }
      null -> IntentActionResult.Failure("Unknown intent action: $action")
    }
  }

  suspend fun readCalendarEvents(
    context: Context,
    parameters: String,
    requestPermission: suspend (String) -> Boolean,
  ): IntentActionResult {
    if (
      checkSelfPermission(context, Manifest.permission.READ_CALENDAR) !=
        PackageManager.PERMISSION_GRANTED
    ) {
      val granted = requestPermission(Manifest.permission.READ_CALENDAR)
      if (!granted) {
        Log.e(TAG, "READ_CALENDAR permission denied by user")
        return IntentActionResult.Failure("READ_CALENDAR permission denied by user")
      }
    }

    try {
      val jsonAdapter = moshi.adapter(ReadCalendarEventsParams::class.java)
      val params = jsonAdapter.fromJson(parameters)
      if (params != null) {
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        val dateObj = format.parse(params.date)
        if (dateObj != null) {
          val cal =
            Calendar.getInstance().apply {
              timeInMillis = dateObj.time
              set(Calendar.HOUR_OF_DAY, 0)
              set(Calendar.MINUTE, 0)
              set(Calendar.SECOND, 0)
              set(Calendar.MILLISECOND, 0)
            }
          val startOfDayMillis = cal.timeInMillis

          cal.apply {
            add(Calendar.DAY_OF_MONTH, 1)
            add(Calendar.MILLISECOND, -1)
          }
          val endOfDayMillis = cal.timeInMillis

          val projection =
            arrayOf(Instances.TITLE, Instances.DESCRIPTION, Instances.BEGIN, Instances.END)

          val builder = Instances.CONTENT_URI.buildUpon()
          ContentUris.appendId(builder, startOfDayMillis)
          ContentUris.appendId(builder, endOfDayMillis)

          val cursor =
            context.contentResolver.query(
              builder.build(),
              projection,
              null,
              null,
              "${Instances.BEGIN} ASC",
            )

          val eventsList = mutableListOf<CalendarEventDto>()
          cursor?.use { c ->
            val titleIdx = c.getColumnIndex(Instances.TITLE)
            val descIdx = c.getColumnIndex(Instances.DESCRIPTION)
            val startIdx = c.getColumnIndex(Instances.BEGIN)
            val endIdx = c.getColumnIndex(Instances.END)
            val timeFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault())
            while (c.moveToNext()) {
              val title = if (titleIdx >= 0) c.getString(titleIdx) ?: "" else ""
              val desc = if (descIdx >= 0) c.getString(descIdx) ?: "" else ""
              val start = if (startIdx >= 0) c.getLong(startIdx) else 0L
              val end = if (endIdx >= 0) c.getLong(endIdx) else 0L
              eventsList.add(
                CalendarEventDto(
                  title = title,
                  description = desc,
                  begin_time = if (start > 0) timeFormat.format(Date(start)) else "",
                  end_time = if (end > 0) timeFormat.format(Date(end)) else "",
                )
              )
            }
          }
          val responseAdapter = moshi.adapter(ReadCalendarEventsResponse::class.java)
          return IntentActionResult.Success(
            responseAdapter.toJson(ReadCalendarEventsResponse(eventsList))
          )
        } else {
          Log.e(TAG, "Failed to parse read_calendar_events date: ${params.date}")
          return IntentActionResult.Failure(
            "Failed to parse read_calendar_events date: ${params.date}"
          )
        }
      } else {
        Log.e(TAG, "Failed to parse read_calendar_events parameters: $parameters")
        return IntentActionResult.Failure("Failed to parse read_calendar_events parameters.")
      }
    } catch (e: Exception) {
      Log.e(TAG, "Failed to read calendar events: $parameters", e)
      return IntentActionResult.Failure(
        "Failed to read calendar events: ${e.message ?: "unknown error"}"
      )
    }
  }

  fun scheduleNotification(context: Context, parameters: String): IntentActionResult {
    val request =
      when (val parsed = parseScheduleNotificationParameters(parameters)) {
        is ScheduleNotificationParseResult.Valid -> parsed.request
        is ScheduleNotificationParseResult.Invalid -> {
          Log.e(TAG, "Invalid schedule_notification parameters: ${parsed.error}")
          return IntentActionResult.Failure(parsed.error)
        }
      }

    try {
      val resolvedDeeplink = buildScheduleNotificationDeeplink(request)
      Log.d(TAG, "Setting notification deeplink to: $resolvedDeeplink")
      val notificationProto = scheduledNotification {
        id = UUID.randomUUID().toString()
        title = request.title
        message = request.message
        hour = request.hour
        minute = request.minute
        channelId = "agent_skill_tasks_channel"
        channelName = "Agent Skill Task"
        deeplink = resolvedDeeplink
        when (val timing = request.timing) {
          ScheduleTiming.Daily -> repeatDaily = true
          is ScheduleTiming.OneTime -> {
            year = timing.date.year
            month = timing.date.monthValue
            day = timing.date.dayOfMonth
            repeatDaily = false
          }
        }
      }

      val entryPoint =
        EntryPointAccessors.fromApplication(
          context.applicationContext,
          NotificationScheduleManagerEntryPoint::class.java,
        )
      val success = entryPoint.notificationScheduleManager().scheduleNotification(notificationProto)
      if (!success) {
        return IntentActionResult.Failure("Failed to schedule notification.")
      }
      return IntentActionResult.Success(
        "succeeded (scheduled for ${request.scheduledForDescription()})"
      )
    } catch (e: Exception) {
      Log.e(TAG, "Failed to schedule notification", e)
      return IntentActionResult.Failure("Failed to schedule notification.")
    }
  }
}
