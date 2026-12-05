---
name: build-android-app
description: >-
  Configure Hugging Face OAuth placeholders and build/install the Google AI
  Edge Gallery Android app with Gradle. Use when cloning the repo, setting up
  a local Android Studio build, fixing model-download auth, or running
  installDebug on a connected device.
---

# Build the Gallery Android app

References: `DEVELOPMENT.md`, `Function_Calling_Guide.md`,
`Android/src/app/src/main/java/com/google/ai/edge/gallery/common/ProjectConfig.kt`,
`Android/src/app/build.gradle.kts`.

## Prerequisites

- Android Studio with an Android 12+ (API 31+) device or emulator
- A [Hugging Face OAuth app](https://huggingface.co/docs/hub/oauth#creating-an-oauth-app)
  so model download works

## Configure Hugging Face auth

1. Create a Hugging Face developer application and note its **Client ID** and
   **Redirect URL**.
2. In `Android/src/app/src/main/java/com/google/ai/edge/gallery/common/ProjectConfig.kt`,
   replace:
   - `clientId` — Hugging Face client id
   - `redirectUri` — registered redirect URI (scheme must match Gradle)
3. In `Android/src/app/build.gradle.kts`, set
   `manifestPlaceholders["appAuthRedirectScheme"]` to the **scheme** of that
   redirect URL (not the full URI).

Do not commit real client secrets into public forks; keep placeholders local
or use private config when contributing upstream.

## Build and install

From the Gradle project root:

```bash
cd Android/src/
./gradlew installDebug
```

Gradle downloads dependencies, compiles the app, and installs the debug APK.
The launcher name is **Edge Gallery**.

Open the project in Android Studio via `Android/src/` if you prefer the IDE
run configuration.

## After install

- End users without Play access can also install APKs from
  [GitHub Releases](https://github.com/google-ai-edge/gallery/releases/latest).
- Product docs and install notes for corporate devices live in the
  [project wiki](https://github.com/google-ai-edge/gallery/wiki).
- OSS code contributions are currently paused per `CONTRIBUTING.md`; still use
  this skill for local experiments and private forks.

## Common failures

| Symptom | Check |
| --- | --- |
| Model download / HF login fails | `clientId`, `redirectUri`, and `appAuthRedirectScheme` match the HF app |
| Redirect mismatch | Scheme in Gradle equals the scheme of `redirectUri` in `ProjectConfig.kt` |
| Gradle sync errors | Open `Android/src/` (not the repo root) as the Android project |
