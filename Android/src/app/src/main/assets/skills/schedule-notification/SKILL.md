---
name: schedule-notification
description: Schedule a notification for a specific date or repeating daily.
---

# Schedule Notification

## Instructions

To schedule a notification, you must follow these exact steps:
1. Call the `run_intent` tool with `intent` as `get_current_date_and_time` and `parameters` as `{}` only when you need the current year for a calendar date without a year (e.g., "May 15"); skip it for relative durations (`offset_minutes`), day/week offsets (`offset_days`), weekdays (`weekday`), explicit dates with a year, or daily reminders (`repeat_daily: true`). Never write out calculations or intermediate text before calling the tool.
2. Call the `run_intent` tool with `intent` as `schedule_notification` and `parameters` as a JSON string with the following fields:
   - title: the title of the notification. String.
   - message: the message content of the notification. String.
   - hour: the hour of the day (0-23) for the notification (required unless using `offset_minutes`). Integer.
   - minute: the minute of the hour (0-59) for the notification (required unless using `offset_minutes`). Integer.
   - repeat_daily: `true` if the notification should repeat daily at this time, `false` for a one-time notification. Boolean.
   - For a one-time notification (`repeat_daily` is `false`), include **only ONE** of the following (and omit all of them when `repeat_daily` is `true`):
      - weekday: target day of the week for the next occurrence (`"monday"`, `"tuesday"`, `"wednesday"`, `"thursday"`, `"friday"`, `"saturday"`, or `"sunday"`). String.
      - offset_days: non-negative integer days from today for day/week offsets (e.g., `0` for "today at 5pm", `1` for tomorrow, `7` for 1 week, `21` for 3 weeks). Integer.
      - year, month, day: explicit 4-digit year, month (1-12), and day (1-31) as unquoted JSON integers (e.g., `"year": 2026, "month": 12, "day": 25`), included together for explicit calendar dates (e.g., "December 25, 2026", "May 15").
      - offset_minutes: positive integer minutes from now for relative hour/minute durations (e.g., `30` for "in 30 minutes", `120` for "in 2 hours"); when using `offset_minutes`, omit `hour` and `minute`. Integer.
   - task_id: (optional) the task ID for the target page (e.g., "llm_agent_chat"). String.
   - model_name: (optional) the model name for the target page (e.g., "Gemma-4-E4B-it"). String.
   - deeplink: (optional) the full deeplink URI to open when the notification is tapped. String.
