---
name: mobile-actions
description: >-
  Extend Gallery Mobile Actions with new FunctionGemma tools: ActionType,
  @Tool-annotated MobileActionsTools, ViewModel performAction, optional system
  prompt updates. Use when adding offline device controls or custom function
  calling in the Android app.
---

# Mobile Actions function calling

Canonical guide: `Function_Calling_Guide.md`. Existing tools live under
`Android/src/app/src/main/java/com/google/ai/edge/gallery/customtasks/mobileactions/`
(`Actions.kt`, `MobileActionsTools.kt`, `MobileActionsViewModel.kt`,
`MobileActionsTask.kt`).

Built-in tools today include flashlight on/off, create contact, send email,
show location on map, open Wi‑Fi settings, and create calendar event.

## 1. Define the action

In `Actions.kt`, add an `ActionType` enum value and an `Action` subclass with
`FunctionCallDetails(functionName = "...", parameters = ...)`.

## 2. Expose the tool to the model

In `MobileActionsTools.kt`, add a method on the `Toolset` with `@Tool` /
`@ToolParam` descriptions the model will see. Call `onFunctionCalled(...)`
with your `Action`, then return a small result map (e.g.
`mapOf("result" to "success")`).

## 3. Implement device logic

In `MobileActionsViewModel.kt` `performAction`, handle the new action type
(Intents, `CameraManager`, etc.) and return a user-visible status string.

## 4. Optional system prompt

If the tool needs clock, locale, or device state, extend `getSystemPrompt()`
in `MobileActionsTask.kt`.

## 5. Build

```bash
cd Android/src/
./gradlew installDebug
```

## Safety

Mobile Actions can change device state (contacts, email drafts, calendar).
Confirm destructive or privacy-sensitive tools with the user before enabling
them in demos. Keep `@Tool` descriptions accurate so the model does not
over-call.
