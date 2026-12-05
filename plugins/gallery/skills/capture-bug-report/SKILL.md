---
name: capture-bug-report
description: >-
  Capture Android bug reports for Google AI Edge Gallery (on-device Developer
  options Full report, or adb bugreport / pull from /bugreports/). Use when
  filing bugs, reproducing crashes, or gathering logcat/dumpstate for
  maintainers.
---

# Capture Gallery Android bug reports

Canonical guide: `Bug_Reporting_Guide.md` (Android only). File issues with the
repo templates under `.github/ISSUE_TEMPLATE/`.

## On device (recommended)

1. Enable Developer options: Settings → About phone → tap **Build number** 7
   times.
2. Reproduce the bug, then immediately Settings → Developer options →
   **Take bug report** → **Full report**.
3. When the "Bug report captured" notification appears, share the `.zip`
   (Drive link or attach to the GitHub issue).

## Via adb

```bash
adb bugreport ./gallery-bugreport
# or with multiple devices:
adb devices
adb -s <serial> bugreport
```

List / pull older on-device reports:

```bash
adb shell ls /bugreports/
adb pull /bugreports/<bug_report_filename.zip>
```

## What maintainers need

Inside the zip, prioritize `bugreport-*.txt` (logcat, dumpstate, dumpsys).
Describe app version (`versionName` in `Android/src/app/build.gradle.kts`),
device/OS, model name, and steps to reproduce in the issue body.

## Related troubleshooting

- Hugging Face / model download failures → see `build-android-app` (OAuth
  placeholders).
- MCP tool failures → see `gallery-mcp-servers` (model choice, tool count,
  `/mcp` URL path).
- Skill JS failures → Skill Manager debug panel; MIME/hosting notes in
  `create-gallery-skill`.
