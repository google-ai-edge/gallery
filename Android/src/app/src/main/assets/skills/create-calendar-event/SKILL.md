---
name: create-calendar-event
description: Create a calendar event.
---

# Create calendar event

## Instructions
To schedule an event, you must follow these exact steps:
1. First, call the `run_intent` tool with `intent` as `get_current_date_and_time` and `parameters` as `{}` to get the user's local date, time, and the current day of the week.
2. Silently calculate the exact target date and time from today's date and day of the week (rolling over to the next month or year if needed) without writing out your calculation.
3. Once you have calculated the correct dates, call the `run_intent` tool with the following exact parameters:
    - `intent`: create_calendar_event
    - `parameters`: A JSON string with the following fields:
        - `title`: the title of the event. String.
        - `description`: the description of the event. String.
        - `begin_time`: the start time of the event in YYYY-MM-DDTHH:MM:SS format. String.
        - `end_time`: the end time of the event in YYYY-MM-DDTHH:MM:SS format. String.
