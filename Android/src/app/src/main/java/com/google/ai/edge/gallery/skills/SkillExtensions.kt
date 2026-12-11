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

package com.google.ai.edge.gallery.skills

import android.net.Uri
import android.util.Log
import com.google.ai.edge.gallery.common.extractHttpsOrigin
import com.google.ai.edge.gallery.common.getLocalSkillUrlBase
import com.google.ai.edge.gallery.common.isLocalAppAssetHost
import com.google.ai.edge.gallery.proto.Skill
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

private const val TAG = "AGSkillExtensions"
private const val MAX_PERCENT_DECODE_PASSES = 5

const val SKILL_INSTRUCTIONS_TEMPLATE = "---\nname: %s\ndescription: %s\n---\n\n%s"

fun Skill.getSkillContent(): String {
  return SKILL_INSTRUCTIONS_TEMPLATE.format(name, description, instructions)
}

/** Formats descriptions of selected skills for inclusion in prompt placeholders. */
fun formatSelectedSkills(skills: List<Skill>): String {
  return SkillPromptFormatter.formatAvailableSkills(skills.filter { it.selected })
}

/** Formats skill metadata for system prompt placeholders. */
object SkillPromptFormatter {
  /**
   * Formats skill metadata for prompt injection in deterministic case-insensitive name order
   * without re-filtering [Skill.selected].
   */
  fun formatAvailableSkills(skills: List<Skill>): String {
    return skills
      .sortedWith(
        compareBy(String.CASE_INSENSITIVE_ORDER) { skill: Skill -> skill.name }.thenBy { it.name }
      )
      .joinToString("\n\n") { skill ->
        "- Skill name: \"${skill.name}\"\n- Description: ${skill.description}"
      }
  }
}

/**
 * Validates and lexically normalizes a relative path within a skill directory (such as `scriptName`
 * under `scripts/` or an asset path under `assets/`).
 *
 * Rejects empty/blank paths, absolute paths, dot segments (`.` / `..`), backslashes, URL query,
 * fragment, or scheme delimiters (`?`, `#`, `:`), control characters, and percent-encoded
 * equivalents (including multi-encoded payloads) without issuing blocking filesystem I/O. Returns a
 * `/`-separated decoded relative path, or `null` if invalid.
 */
private fun normalizeRelativeSkillPath(rawPath: String): String? {
  val trimmed = rawPath.trim()
  if (trimmed.isEmpty()) return null

  var current = trimmed
  for (pass in 0..MAX_PERCENT_DECODE_PASSES) {
    if (!hasSafeRelativePathStructure(current)) {
      return null
    }
    if ('%' !in current) {
      break
    }
    if (pass == MAX_PERCENT_DECODE_PASSES) {
      return null
    }
    current = decodePercentStrict(current) ?: return null
  }

  return current
}

private fun encodeRelativeSkillPath(normalizedPath: String): String {
  return normalizedPath.split('/').joinToString("/") { segment -> Uri.encode(segment) }
}

private fun sanitizeRelativeSkillPath(rawPath: String): String? {
  return normalizeRelativeSkillPath(rawPath)?.let(::encodeRelativeSkillPath)
}

private fun hasSafeRelativePathStructure(path: String): Boolean {
  if (path.isEmpty() || path.startsWith("/") || path.endsWith("/")) return false
  for (ch in path) {
    if (ch.code < 0x20 || ch.code == 0x7F || ch == '\\' || ch == '?' || ch == '#' || ch == ':') {
      return false
    }
  }
  val segments = path.split('/')
  return segments.isNotEmpty() && segments.none { it.isEmpty() || it == "." || it == ".." }
}

/**
 * Decodes RFC 3986 `%XX` sequences without converting `+` to space. Returns `null` on malformed
 * percent escapes.
 */
private fun decodePercentStrict(input: String): String? {
  val out = ByteArrayOutputStream(input.length)
  var i = 0
  while (i < input.length) {
    val ch = input[i]
    if (ch == '%') {
      if (i + 2 >= input.length) return null
      val hi = Character.digit(input[i + 1], 16)
      val lo = Character.digit(input[i + 2], 16)
      if (hi == -1 || lo == -1) return null
      out.write((hi shl 4) or lo)
      i += 3
    } else {
      val bytes = ch.toString().toByteArray(StandardCharsets.UTF_8)
      out.write(bytes)
      i++
    }
  }
  return out.toString(StandardCharsets.UTF_8.name())
}

private fun Skill.resolveBaseUrl(): String? {
  if (importDirName.isNotEmpty()) {
    val normalizedImportDir = normalizeRelativeSkillPath(importDirName) ?: return null
    val localUrlBase = getLocalSkillUrlBase(normalizedImportDir) ?: return null
    val encodedImportDir = encodeRelativeSkillPath(normalizedImportDir)
    return "$localUrlBase/$encodedImportDir"
  }
  if (skillUrl.isNotEmpty()) {
    return skillUrl.trimEnd('/')
  }
  return null
}

fun Skill.getJsSkillUrl(scriptName: String): String? {
  val safeScriptPath = sanitizeRelativeSkillPath(scriptName)
  if (safeScriptPath == null) {
    Log.w(TAG, "Rejected unsafe skill scriptName for skill \"$name\"")
    return null
  }
  val baseUrl = resolveBaseUrl() ?: return null
  return "$baseUrl/scripts/$safeScriptPath"
}

fun Skill.getJsSkillWebviewUrl(url: String): String {
  val trimmedUrl = url.trim()
  if (
    trimmedUrl.startsWith("http://", ignoreCase = true) ||
      trimmedUrl.startsWith("https://", ignoreCase = true)
  ) {
    if (trimmedUrl.any { ch -> ch == '\\' || ch.code < 0x20 || ch.code == 0x7F }) {
      Log.w(TAG, "Rejected webview URL with backslash or control character for skill \"$name\"")
      return ""
    }
    val parsedUri = Uri.parse(trimmedUrl)
    if (parsedUri.userInfo != null || parsedUri.host.isNullOrEmpty()) {
      Log.w(TAG, "Rejected malformed or user-info webview URL for skill \"$name\"")
      return ""
    }
    if (isLocalAppAssetHost(parsedUri.host)) {
      val normalizedImportDir =
        if (importDirName.isNotEmpty()) normalizeRelativeSkillPath(importDirName) else null
      val expectedOrigin = normalizedImportDir?.let { getLocalSkillUrlBase(it) }
      val actualOrigin = extractHttpsOrigin(trimmedUrl)
      val decodedPath = parsedUri.path?.removePrefix("/") ?: ""
      val normalizedPath = normalizeRelativeSkillPath(decodedPath)
      if (
        normalizedImportDir == null ||
          expectedOrigin == null ||
          actualOrigin != expectedOrigin ||
          normalizedPath == null ||
          !normalizedPath.startsWith("$normalizedImportDir/")
      ) {
        Log.w(TAG, "Rejected cross-skill local webview URL for skill \"$name\"")
        return ""
      }
    }
    return trimmedUrl
  }
  val suffixStart = trimmedUrl.indexOfFirst { it == '?' || it == '#' }
  val relativePart = if (suffixStart >= 0) trimmedUrl.substring(0, suffixStart) else trimmedUrl
  val suffix = if (suffixStart >= 0) trimmedUrl.substring(suffixStart) else ""
  val safeAssetPath = sanitizeRelativeSkillPath(relativePart)
  if (safeAssetPath == null) {
    Log.w(TAG, "Rejected unsafe skill webview asset path for skill \"$name\"")
    return ""
  }
  if (importDirName.isEmpty() && skillUrl.isEmpty()) {
    return trimmedUrl
  }
  val baseUrl = resolveBaseUrl()
  if (baseUrl == null) {
    Log.w(TAG, "Rejected webview URL for skill \"$name\" with invalid importDirName")
    return ""
  }
  return "$baseUrl/assets/$safeAssetPath$suffix"
}
