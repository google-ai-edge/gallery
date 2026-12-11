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

import com.google.ai.edge.gallery.proto.Skill
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * Canonical identity, origin normalization, and secret-key helpers for Agent Skills.
 *
 * Keeps secrets bound to both per-install skill identity and skill origin so look-alike names,
 * reinstalls, or skills from different origins cannot access another skill's saved secret.
 */
object SkillIdentity {
  private const val LEGACY_SKILL_SECRET_KEY_PREFIX = "skill___"
  private const val SKILL_SECRET_KEY_PREFIX_V2 = "skill_v2___"
  private const val HTTP_DEFAULT_PORT = 80
  private const val HTTPS_DEFAULT_PORT = 443

  /**
   * Returns the canonical normalized skill identifier used to detect look-alike name collisions and
   * resolve skills deterministically across case, whitespace, Unicode, and separator differences.
   */
  fun canonicalName(skillName: String): String = SlashSkillMatcher.normalizedName(skillName)

  /**
   * Returns the legacy secret storage key previously keyed only by raw [skillName].
   *
   * Used strictly for one-time upgrade migration and secret cleanup on delete; runtime secret
   * lookups must always use [secretKey].
   */
  fun legacySecretKey(skillName: String): String = "$LEGACY_SKILL_SECRET_KEY_PREFIX$skillName"

  /**
   * Returns the DataStore secret key for [skill], bound to both its per-installation ID and its
   * origin.
   */
  fun secretKey(skill: Skill): String {
    val installPart =
      skill.effectiveInstallId().ifEmpty { "unassigned:${skill.name.length}:${skill.name}" }
    val originPart = skill.origin()
    val payload = "${installPart.length}:$installPart|${originPart.length}:$originPart"
    return "$SKILL_SECRET_KEY_PREFIX_V2${sha256Hex(payload)}"
  }

  /**
   * Computes the canonical origin identifier for [skill], binding stored secrets to where the skill
   * came from (built-in APK asset, remote URL, or local import directory).
   */
  fun origin(skill: Skill): String {
    if (skill.builtIn) {
      val assetPath = skill.importDirName.trim().trim('/')
      val identifier = assetPath.ifEmpty { skill.canonicalId() }
      return "builtin:$identifier"
    }
    if (skill.skillUrl.isNotEmpty()) {
      return "remote:${normalizeRemoteOrigin(skill.skillUrl)}"
    }
    if (skill.importDirName.isNotEmpty()) {
      return "local:${skill.importDirName.trim().trim('/')}"
    }
    return "unknown"
  }

  private fun normalizeRemoteOrigin(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    val uri = runCatching { URI(trimmed) }.getOrNull()
    val scheme = uri?.scheme?.lowercase(Locale.ROOT)
    val host = uri?.host?.lowercase(Locale.ROOT)
    if (scheme.isNullOrEmpty() || host.isNullOrEmpty()) {
      return trimmed.trimEnd('/')
    }
    val port = uri.port
    val includePort =
      port != -1 &&
        !((scheme == "http" && port == HTTP_DEFAULT_PORT) ||
          (scheme == "https" && port == HTTPS_DEFAULT_PORT))
    val portPart = if (includePort) ":$port" else ""
    val pathPart = uri.rawPath?.trimEnd('/').orEmpty()
    return "$scheme://$host$portPart$pathPart"
  }

  private fun sha256Hex(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val bytes = digest.digest(value.toByteArray(StandardCharsets.UTF_8))
    return bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
  }
}

/** Returns the canonical normalized identifier for this [Skill]. */
fun Skill.canonicalId(): String = SkillIdentity.canonicalName(name)

/**
 * Returns the effective per-installation identifier for this [Skill]. Built-in skills derive a
 * stable identifier from their signed APK asset path; custom skills use their assigned [installId].
 */
fun Skill.effectiveInstallId(): String {
  if (installId.isNotEmpty()) {
    return installId
  }
  if (builtIn) {
    val assetPath = importDirName.trim().trim('/')
    val suffix = assetPath.ifEmpty { canonicalId() }
    return "builtin:$suffix"
  }
  return ""
}

/**
 * Computes the canonical origin identifier for this [Skill], binding stored secrets to where the
 * skill came from (built-in APK asset, remote URL, or local import directory).
 */
fun Skill.origin(): String = SkillIdentity.origin(this)

/** Returns the DataStore secret key bound to this [Skill]'s per-installation ID and origin. */
fun Skill.secretKey(): String = SkillIdentity.secretKey(this)
