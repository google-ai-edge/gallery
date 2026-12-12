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

package com.google.ai.edge.gallery.services.tts

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.util.Log
import com.google.ai.edge.gallery.data.supplementary.SpeechServicesVersion
import java.util.Locale
import java.util.UUID

private const val TAG = "AGOfflinePlatformTts"

/**
 * Shared helper for pinning Android `TextToSpeech` exclusively to Speech Services by Google
 * (`com.google.android.tts`) and enforcing strictly offline, already-installed voices.
 *
 * Prevents Android `TextToSpeech` from binding to third-party or OEM TTS engines and from silently
 * falling back to cloud network synthesis when an offline voice pack is missing.
 */
object OfflinePlatformTtsHelper {
  /** Package name of Speech Services by Google (`com.google.android.tts`). */
  const val GOOGLE_TTS_PACKAGE: String = SpeechServicesVersion.PACKAGE_NAME

  private const val FEATURE_LEGACY_SET_LANGUAGE_VOICE = "legacySetLanguageVoice"
  private const val LEGACY_LANGUAGE_VOICE_SUFFIX = "-language"
  private const val UNDETERMINED_LOCALE_TAG = "und"

  /**
   * Returns whether Speech Services by Google (`com.google.android.tts`) is installed, enabled, and
   * advertises an enabled [TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE].
   */
  // Declared in AndroidManifest.xml (<queries> for INTENT_ACTION_TTS_SERVICE /
  // com.google.android.tts).
  @SuppressLint("QueryPermissionsNeeded")
  fun isGoogleTtsServiceAvailable(context: Context): Boolean {
    val packageManager = context.packageManager
    val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
    val resolveInfos =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0L))
      } else {
        @Suppress("DEPRECATION") packageManager.queryIntentServices(intent, 0)
      }
    for (resolveInfo in resolveInfos) {
      val serviceInfo = resolveInfo.serviceInfo ?: continue
      val serviceName = serviceInfo.name
      if (
        serviceInfo.packageName == GOOGLE_TTS_PACKAGE &&
          !serviceName.isNullOrEmpty() &&
          serviceInfo.enabled &&
          serviceInfo.applicationInfo?.enabled != false
      ) {
        return true
      }
    }
    Log.w(TAG, "No enabled TTS_SERVICE found in $GOOGLE_TTS_PACKAGE")
    return false
  }

  /**
   * Creates a [TextToSpeech] instance explicitly pinned to [GOOGLE_TTS_PACKAGE], or returns `null`
   * when Speech Services by Google is absent or disabled so Android never binds to a third-party or
   * OEM TTS engine.
   */
  fun createPinnedGoogleTextToSpeech(
    context: Context,
    listener: TextToSpeech.OnInitListener,
  ): TextToSpeech? =
    createPinnedGoogleTextToSpeech(
      context = context,
      listener = listener,
      isGoogleTtsAvailable = ::isGoogleTtsServiceAvailable,
      ttsFactory = { ctx, initListener, enginePackage ->
        TextToSpeech(ctx, initListener, enginePackage)
      },
    )

  internal fun createPinnedGoogleTextToSpeech(
    context: Context,
    listener: TextToSpeech.OnInitListener,
    isGoogleTtsAvailable: (Context) -> Boolean,
    ttsFactory: (Context, TextToSpeech.OnInitListener, String) -> TextToSpeech,
  ): TextToSpeech? {
    val appContext = context.applicationContext
    if (!isGoogleTtsAvailable(appContext)) {
      return null
    }
    return ttsFactory(appContext, listener, GOOGLE_TTS_PACKAGE)
  }

  /**
   * Returns whether [voice] is an installed, offline, user-selectable platform system voice
   * (excluding network voices, uninstalled voice packs, synthetic `<locale>-language` aliases, ML
   * Kit / VoiceLM Star voices surfaced through Speech Services, and testing pseudo-locales).
   */
  fun isSelectableOfflineVoice(voice: Voice): Boolean {
    if (voice.isNetworkConnectionRequired) return false
    val name = voice.name?.trim().orEmpty()
    if (name.isEmpty()) return false
    val features = voice.features.orEmpty()
    if (TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED in features) return false
    if (FEATURE_LEGACY_SET_LANGUAGE_VOICE in features) return false
    if (name.endsWith(LEGACY_LANGUAGE_VOICE_SUFFIX, ignoreCase = true)) return false
    if (isMlKitOrVoiceLmInternalVoice(name)) return false
    val localeTag = voice.locale?.toLanguageTag().orEmpty()
    if (
      localeTag.isEmpty() ||
        localeTag.equals(UNDETERMINED_LOCALE_TAG, ignoreCase = true) ||
        localeTag.isPseudoLocale()
    ) {
      return false
    }
    return true
  }

  /** Returns whether [voiceName] belongs to ML Kit or VoiceLM internal Star/GX voice catalogs. */
  fun isMlKitOrVoiceLmInternalVoice(voiceName: String): Boolean =
    voiceName.contains("-x-star", ignoreCase = true) ||
      voiceName.contains("-x-gx", ignoreCase = true) ||
      containsStarVoiceCode(voiceName)

  /**
   * Resolves the installed offline [Voice] from [voices] for [requestedLocale] and optional
   * [requestedVoiceId].
   *
   * - When [requestedVoiceId] is an explicit voice ID (non-blank and not
   *   [TtsSettingsRepository.DEFAULT_SYSTEM_VOICE]), returns the exact matching voice only if it
   *   passes [isSelectableOfflineVoice]; otherwise returns `null`.
   * - When [requestedVoiceId] is `null`, blank, or [TtsSettingsRepository.DEFAULT_SYSTEM_VOICE],
   *   selects the best installed offline voice matching [requestedLocale]: exact BCP-47 locale
   *   match preferred, then same language+country, then same language, preferring non-high-latency
   *   voices with normal/high quality. Returns `null` if no installed offline voice matches the
   *   requested language.
   */
  fun resolveOfflineVoice(
    voices: Collection<Voice>,
    requestedLocale: Locale,
    requestedVoiceId: String? = null,
  ): Voice? {
    val selectableVoices = voices.filter(::isSelectableOfflineVoice)
    if (selectableVoices.isEmpty()) return null

    if (
      !requestedVoiceId.isNullOrBlank() &&
        requestedVoiceId != TtsSettingsRepository.DEFAULT_SYSTEM_VOICE
    ) {
      return selectableVoices.firstOrNull { it.name == requestedVoiceId }
    }

    val requestedLanguage = requestedLocale.language
    if (requestedLanguage.isEmpty()) return null
    val requestedTag = requestedLocale.toLanguageTag()
    val requestedCountry = requestedLocale.country

    val languageMatches = selectableVoices.filter { voice ->
      voice.locale?.language?.equals(requestedLanguage, ignoreCase = true) == true
    }
    if (languageMatches.isEmpty()) return null

    return languageMatches.minWithOrNull(
      compareBy<Voice>(
        { voice ->
          val voiceLocale = voice.locale
          when {
            voiceLocale?.toLanguageTag().equals(requestedTag, ignoreCase = true) -> 0
            requestedCountry.isNotEmpty() &&
              voiceLocale?.country.equals(requestedCountry, ignoreCase = true) -> 1
            else -> 2
          }
        },
        { voice -> if (voice.latency >= Voice.LATENCY_HIGH) 1 else 0 },
        { voice -> if (voice.quality >= Voice.QUALITY_NORMAL) 0 else 1 },
        { voice -> -voice.quality },
        { voice -> voice.latency },
        { voice -> voice.name.lowercase(Locale.ROOT) },
      )
    )
  }

  /**
   * Builds utterance parameters enforcing embedded (offline) synthesis alongside
   * [TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID].
   */
  // Defense-in-depth alongside pinning an offline Voice so Speech Services stays embedded-only.
  @Suppress("DEPRECATION")
  fun createEmbeddedSynthesisParams(utteranceId: String): Bundle =
    Bundle().apply {
      putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
      putString(TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS, "true")
    }

  /**
   * Speaks [text] in [locale] on [tts] after explicitly pinning an installed offline [Voice] and
   * setting [TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS] = `"true"`.
   *
   * Returns `true` if synthesis was queued successfully, or `false` without calling
   * [TextToSpeech.speak] when [tts] is `null` or no installed offline voice exists for [locale].
   */
  fun speakOffline(
    tts: TextToSpeech?,
    text: String,
    locale: Locale,
    queueMode: Int = TextToSpeech.QUEUE_FLUSH,
    utteranceId: String = UUID.randomUUID().toString(),
  ): Boolean {
    if (tts == null) return false
    val voices =
      try {
        tts.voices.orEmpty()
      } catch (e: Exception) {
        Log.w(TAG, "Failed to query platform TTS voices for ${locale.toLanguageTag()}", e)
        emptySet()
      }
    val offlineVoice = resolveOfflineVoice(voices = voices, requestedLocale = locale)
    if (offlineVoice == null) {
      Log.w(
        TAG,
        "Refusing platform TTS playback for '${locale.toLanguageTag()}': no installed offline" +
          " voice available",
      )
      return false
    }
    val setVoiceResult = tts.setVoice(offlineVoice)
    if (setVoiceResult != TextToSpeech.SUCCESS) {
      Log.w(
        TAG,
        "Refusing platform TTS playback for '${locale.toLanguageTag()}': setVoice(" +
          "'${offlineVoice.name}') failed with $setVoiceResult",
      )
      return false
    }
    return tts.speak(text, queueMode, createEmbeddedSynthesisParams(utteranceId), utteranceId) ==
      TextToSpeech.SUCCESS
  }
}
