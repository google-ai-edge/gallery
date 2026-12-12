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

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.data.supplementary.SpeechServicesVersion
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "AGPlatformTtsEngine"

/**
 * [TtsService] backed by Speech Services by Google (`com.google.android.tts`) via the Android
 * platform `TextToSpeech` engine, enforcing strictly offline, already-installed voices.
 *
 * The engine binds exclusively to [SpeechServicesVersion.PACKAGE_NAME] (`com.google.android.tts`)
 * when installed and enabled so Android never routes speech through a third-party or OEM TTS app,
 * pins an installed offline [Voice] on every utterance (including `"System Default"`), and refuses
 * to synthesize when no installed offline voice exists for the requested locale so Speech Services
 * never falls back to cloud network synthesis. The platform renders the audio itself, so
 * [synthesize] returns [TtsOutput.DirectPlayback].
 *
 * The platform API reports progress through a single process-wide [UtteranceProgressListener], so
 * per-utterance callbacks are kept in [ConcurrentHashMap]s keyed by utterance id and evicted by
 * `cleanUp`. Every terminal path — completion, error, an interrupted utterance, and collector
 * cancellation — must run `cleanUp`, otherwise the callbacks leak and [status] stays
 * [TtsServiceStatus.Synthesizing] forever.
 */
class PlatformTtsEngine
internal constructor(
  private val context: Context,
  private val isGoogleTtsAvailable: (Context) -> Boolean =
    OfflinePlatformTtsHelper::isGoogleTtsServiceAvailable,
  private val ttsFactory: ((Context, TextToSpeech.OnInitListener, String) -> TextToSpeech)? = null,
) : TtsService {

  constructor(context: Context) : this(context = context, ttsFactory = null)

  private val _status = MutableStateFlow<TtsServiceStatus>(TtsServiceStatus.Ready)
  override val status: StateFlow<TtsServiceStatus> = _status.asStateFlow()

  override val availableModels: List<TtsModelMetadata>
    get() {
      val snapshot =
        cachedCapabilities
          ?: run {
            refreshCachedVoicesAndLanguages()
            cachedCapabilities
          }
      val locales = snapshot?.languages.orEmpty()
      val voices =
        snapshot?.voices?.ifEmpty { listOf(TtsSettingsRepository.DEFAULT_SYSTEM_VOICE) }
          ?: listOf(TtsSettingsRepository.DEFAULT_SYSTEM_VOICE)
      return listOf(
        TtsModelMetadata(
          modelId = TtsModelIdentifier.ANDROID_NATIVE,
          displayName = "Android Native TTS",
          engineType = TtsEngineType.ANDROID_NATIVE,
          supportedLanguages = locales,
          availableVoices = voices,
          voiceDescriptions = snapshot?.voiceDescriptions.orEmpty(),
          voiceLocales = snapshot?.voiceLocales.orEmpty(),
        )
      )
    }

  override val servedModelIds: Set<String> =
    setOf(
      TtsModelIdentifier.ANDROID_SYSTEM,
      TtsModelIdentifier.ANDROID_NATIVE,
      TtsModelIdentifier.ANDROID_NATIVE_TTS,
      TtsModelIdentifier.LEGACY_ANDROID_NATIVE,
    )

  /** Whether Speech Services by Google (`com.google.android.tts`) is installed and enabled. */
  override val isSystemServiceAvailable: Boolean
    get() = isGoogleTtsAvailable(context.applicationContext)

  /**
   * Whether offline voice capabilities have been resolved (either via [TextToSpeech.getVoices] or
   * because `com.google.android.tts` is unavailable).
   */
  override fun hasResolvedOfflineCapabilities(): Boolean =
    cachedCapabilities != null || !isGoogleTtsAvailable(context.applicationContext)

  /**
   * Returns distinct BCP-47 locale tags that have at least one strictly installed offline [Voice]
   * (filtered by [OfflinePlatformTtsHelper.isSelectableOfflineVoice]). Network-only locales from
   * `TextToSpeech.availableLanguages` are excluded.
   */
  override fun installedOfflineLanguageTags(): List<String> {
    if (!isGoogleTtsAvailable(context.applicationContext)) return emptyList()
    val snapshot =
      cachedCapabilities
        ?: run {
          refreshCachedVoicesAndLanguages()
          cachedCapabilities
        }
    return snapshot?.voiceLocales?.values?.distinct().orEmpty()
  }

  /**
   * Returns strictly installed offline voice BCP-47 locale tags.
   *
   * Reuses the live bound [TextToSpeech] instance when already initialized (or waits for early init
   * if in flight); otherwise binds a short-lived probe [TextToSpeech] with a timeout and shuts it
   * down in `finally` so callers like `ON_RESUME` never leak a permanently bound service when
   * another TTS engine is active or after [destroy].
   */
  override suspend fun queryInstalledOfflineLanguageTags(forceRefresh: Boolean): List<String> =
    initMutex.withLock {
      if (!isGoogleTtsAvailable(context.applicationContext)) {
        cachedCapabilities = null
        return@withLock emptyList()
      }
      var existing = tts
      if (existing != null && !isInitialized) {
        val unused = withTimeoutOrNull(TTS_BIND_TIMEOUT_MS) { initDeferred.await() }
        existing = tts
      }
      if (isInitialized && existing != null) {
        if (!forceRefresh && cachedCapabilities != null) {
          return@withLock cachedCapabilities?.voiceLocales?.values?.distinct().orEmpty()
        }
        if (tryRefreshCachedVoicesAndLanguages(existing)) {
          return@withLock cachedCapabilities?.voiceLocales?.values?.distinct().orEmpty()
        }
        // Existing Binder returned null voices (e.g. Speech Services restarted or updated): rebind
        // so subsequent synthesis and capability queries use a live connection.
        Log.w(TAG, "Platform TTS Binder returned null voices on refresh; rebinding")
        runCatching { existing.shutdown() }
        tts = null
        isInitialized = false
        isPrepared = false
        activeOfflineVoice = null
        activeLocale = null
        try {
          val rebound = bindNewTtsWithTimeout()
          tts = rebound
          rebound.setOnUtteranceProgressListener(globalListener)
          refreshCachedVoicesAndLanguages(rebound)
          isInitialized = true
          _status.value = TtsServiceStatus.Ready
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Log.w(TAG, "Failed to rebind PlatformTtsEngine after stale Binder", e)
        }
        return@withLock cachedCapabilities?.voiceLocales?.values?.distinct().orEmpty()
      }
      if (!forceRefresh && cachedCapabilities != null) {
        return@withLock cachedCapabilities?.voiceLocales?.values?.distinct().orEmpty()
      }
      var probe: TextToSpeech? = null
      try {
        probe = bindNewTtsWithTimeout()
        refreshCachedVoicesAndLanguages(probe)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.w(TAG, "Failed to probe PlatformTtsEngine offline voices", e)
      } finally {
        runCatching { probe?.shutdown() }
      }
      cachedCapabilities?.voiceLocales?.values?.distinct().orEmpty()
    }

  override suspend fun checkModelAvailability(modelId: String): TtsModelAvailability =
    if (isGoogleTtsAvailable(context.applicationContext)) {
      TtsModelAvailability.Downloaded
    } else {
      TtsModelAvailability.Unavailable(
        reason = TtsUnavailabilityReason.SPEECH_SERVICES_OUTDATED_OR_MISSING,
        guideUrl = SpeechServicesVersion.PLAY_STORE_URL,
      )
    }

  override fun downloadModel(modelId: String, expectedTotalBytes: Long): Flow<TtsDownloadProgress> =
    flowOf(
      TtsDownloadProgress(downloadedBytes = expectedTotalBytes, totalBytes = expectedTotalBytes)
    )

  override suspend fun deleteModel(modelId: String) {}

  private data class CachedCapabilities(
    val languages: List<String>,
    val voices: List<String>,
    val voiceDescriptions: Map<String, String>,
    val voiceLocales: Map<String, String>,
  )

  @Volatile private var tts: TextToSpeech? = null
  @Volatile private var cachedCapabilities: CachedCapabilities? = null
  @Volatile private var activeOfflineVoice: Voice? = null
  @Volatile private var activeLocale: Locale? = null

  private fun refreshCachedVoicesAndLanguages(instance: TextToSpeech? = tts) {
    val unused = tryRefreshCachedVoicesAndLanguages(instance)
  }

  private fun tryRefreshCachedVoicesAndLanguages(instance: TextToSpeech? = tts): Boolean {
    val activeInstance = instance ?: return false
    return try {
      val rawVoices = activeInstance.voices ?: return false
      val availableLanguages =
        activeInstance.availableLanguages
          ?.mapNotNull { locale ->
            locale.toLanguageTag().takeIf { tag ->
              tag.isNotEmpty() &&
                !tag.equals(UNDETERMINED_LOCALE_TAG, ignoreCase = true) &&
                !tag.isPseudoLocale()
            }
          }
          .orEmpty()
      val selectableVoices =
        rawVoices
          .filter(::isSelectableSystemVoice)
          .distinctBy { it.name }
          .sortedWith(
            compareBy(
              { it.locale?.toLanguageTag().orEmpty().lowercase(Locale.ROOT) },
              { it.name.lowercase(Locale.ROOT) },
            )
          )
      val voiceList = mutableListOf(TtsSettingsRepository.DEFAULT_SYSTEM_VOICE)
      voiceList.addAll(selectableVoices.map { it.name })
      val voiceLocales =
        selectableVoices
          .mapNotNull { voice ->
            val tag = voice.locale?.toLanguageTag().orEmpty()
            if (tag.isNotEmpty()) voice.name to tag else null
          }
          .toMap()
      val voiceDescriptions = buildSystemVoiceDescriptions(context, selectableVoices)
      val languages = (availableLanguages + voiceLocales.values).distinct()
      cachedCapabilities =
        CachedCapabilities(
          languages = languages,
          voices = voiceList,
          voiceDescriptions = voiceDescriptions,
          voiceLocales = voiceLocales,
        )
      true
    } catch (e: Exception) {
      Log.w(TAG, "Failed to cache platform TTS voices/languages", e)
      false
    }
  }

  @Volatile private var isInitialized = false
  @Volatile private var isPrepared = false
  private val initMutex = Mutex()
  private val speakMutex = Mutex()
  private val initDeferred = CompletableDeferred<Boolean>()

  private val activeCallbacks = ConcurrentHashMap<String, (TtsPlaybackEvent) -> Unit>()
  private val activeErrors = ConcurrentHashMap<String, (Throwable) -> Unit>()
  private val activeCompletions = ConcurrentHashMap<String, () -> Unit>()

  @Volatile private var isPaused = false
  @Volatile private var currentText: String? = null
  @Volatile private var currentUtteranceId: String? = null

  private val globalListener =
    object : UtteranceProgressListener() {
      override fun onStart(utteranceId: String?) {
        utteranceId?.let { activeCallbacks[it]?.invoke(TtsPlaybackEvent.PLAYBACK_STARTED) }
      }

      override fun onDone(utteranceId: String?) {
        utteranceId?.let { id ->
          activeCallbacks[id]?.invoke(TtsPlaybackEvent.PLAYBACK_COMPLETED)
          activeCompletions[id]?.invoke()
          cleanUp(id)
        }
      }

      override fun onError(utteranceId: String?, errorCode: Int) {
        utteranceId?.let { id ->
          if (isPaused) return
          activeErrors[id]?.invoke(RuntimeException("TTS playback error: $errorCode"))
          cleanUp(id)
        }
      }

      @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
      override fun onError(utteranceId: String?) {
        utteranceId?.let { id ->
          if (isPaused) return
          activeErrors[id]?.invoke(RuntimeException("TTS playback error"))
          cleanUp(id)
        }
      }

      /**
       * Invoked when an utterance is stopped before it finished, either by `TextToSpeech.stop()` or
       * by a `QUEUE_FLUSH` from a newer utterance. Neither `onDone` nor `onError` fires in that
       * case, so this is the only chance to terminate the flow and release the callbacks.
       */
      override fun onStop(utteranceId: String?, interrupted: Boolean) {
        utteranceId?.let { id ->
          if (isPaused) {
            // Playback was paused mid-utterance. Keep callbackFlow open for resume().
            return
          }
          activeCompletions[id]?.invoke()
          cleanUp(id)
        }
      }
    }

  private fun googleTtsUnavailableError(): TtsServiceError.EngineUnavailable =
    TtsServiceError.EngineUnavailable(
      "Speech Services by Google (${SpeechServicesVersion.PACKAGE_NAME}) is not installed or" +
        " enabled."
    )

  private fun createTextToSpeech(listener: TextToSpeech.OnInitListener): TextToSpeech =
    ttsFactory?.invoke(context.applicationContext, listener, SpeechServicesVersion.PACKAGE_NAME)
      ?: TextToSpeech(context.applicationContext, listener, SpeechServicesVersion.PACKAGE_NAME)

  private fun safeGetVoices(ttsInstance: TextToSpeech): Set<Voice> =
    try {
      ttsInstance.voices.orEmpty()
    } catch (e: Exception) {
      Log.w(TAG, "Failed to query platform TTS voices", e)
      emptySet()
    }

  init {
    if (!isGoogleTtsAvailable(context.applicationContext)) {
      initDeferred.complete(false)
      _status.value = TtsServiceStatus.Failed(googleTtsUnavailableError())
      Log.w(
        TAG,
        "Early platform TTS init skipped: ${SpeechServicesVersion.PACKAGE_NAME} unavailable",
      )
    } else {
      try {
        val initLock = Any()
        var createdInstance: TextToSpeech? = null
        var syncStatus: Int? = null
        fun completeEarlyInit(instance: TextToSpeech, status: Int) {
          if (status == TextToSpeech.SUCCESS) {
            tts = instance
            instance.setOnUtteranceProgressListener(globalListener)
            refreshCachedVoicesAndLanguages(instance)
            isInitialized = true
            _status.value = TtsServiceStatus.Ready
            initDeferred.complete(true)
          } else {
            initDeferred.complete(false)
          }
        }
        val instance = createTextToSpeech { status ->
          val bound =
            synchronized(initLock) {
              val current = createdInstance
              if (current == null) {
                syncStatus = status
              }
              current
            }
          if (bound != null) {
            completeEarlyInit(bound, status)
          }
        }
        tts = instance
        instance.setOnUtteranceProgressListener(globalListener)
        val pendingStatus =
          synchronized(initLock) {
            createdInstance = instance
            syncStatus
          }
        pendingStatus?.let { status -> completeEarlyInit(instance, status) }
      } catch (e: Exception) {
        initDeferred.complete(false)
        _status.value = TtsServiceStatus.Failed(e)
        Log.w(TAG, "Early platform TTS init failed: ${e.message}")
      }
    }
  }

  /**
   * Releases the callbacks registered for [utteranceId] and restores [status] once no utterance is
   * outstanding.
   *
   * Idempotent: removing an absent key from a [ConcurrentHashMap] is a no-op, so it is safe for
   * several terminal paths to race here.
   */
  private fun cleanUp(utteranceId: String) {
    activeCallbacks.remove(utteranceId)
    activeErrors.remove(utteranceId)
    activeCompletions.remove(utteranceId)
    if (activeCallbacks.isEmpty()) {
      _status.value = TtsServiceStatus.Ready
    }
  }

  /**
   * Binds a new [TextToSpeech] instance with a synchronized handshake and [timeoutMs] ceiling,
   * shutting down the created instance on failure, cancellation, timeout, or late callback.
   */
  private suspend fun bindNewTtsWithTimeout(timeoutMs: Long = TTS_BIND_TIMEOUT_MS): TextToSpeech {
    val bound =
      withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine<TextToSpeech> { continuation ->
          val bindLock = Any()
          var ttsInstance: TextToSpeech? = null
          var syncInitStatus: Int? = null
          var completed = false
          fun finishBind(instance: TextToSpeech, status: Int) {
            val shouldResume =
              synchronized(bindLock) {
                if (completed) {
                  false
                } else {
                  completed = true
                  true
                }
              }
            if (!shouldResume) {
              runCatching { instance.shutdown() }
              return
            }
            when {
              status == TextToSpeech.SUCCESS && continuation.isActive ->
                continuation.resume(instance)
              continuation.isActive -> {
                runCatching { instance.shutdown() }
                continuation.resumeWithException(
                  RuntimeException("Failed to initialize Android TextToSpeech")
                )
              }
              else -> runCatching { instance.shutdown() }
            }
          }
          val createdTts = createTextToSpeech { status ->
            val instance =
              synchronized(bindLock) {
                val current = ttsInstance
                if (current == null) {
                  syncInitStatus = status
                }
                current
              }
            if (instance != null) {
              finishBind(instance, status)
            }
          }
          val pendingStatus =
            synchronized(bindLock) {
              ttsInstance = createdTts
              syncInitStatus
            }
          pendingStatus?.let { status -> finishBind(createdTts, status) }
          continuation.invokeOnCancellation {
            val shouldShutdown =
              synchronized(bindLock) {
                if (completed) {
                  false
                } else {
                  completed = true
                  true
                }
              }
            if (shouldShutdown) {
              runCatching { createdTts.shutdown() }
            }
          }
        }
      }
    return bound ?: throw RuntimeException("Timed out initializing Android TextToSpeech")
  }

  /**
   * Ensures a live, initialized [TextToSpeech] instance is bound to [tts], waiting for early init
   * when in flight or creating a fresh binding if [tts] is `null` (for example after [destroy]).
   * Must be called while holding [initMutex].
   */
  private suspend fun ensureTtsBoundLocked(): TextToSpeech {
    val existing = tts
    if (isInitialized && existing != null) {
      return existing
    }
    if (existing != null && !isInitialized) {
      val unused = withTimeoutOrNull(TTS_BIND_TIMEOUT_MS) { initDeferred.await() }
      val initializedExisting = tts
      if (isInitialized && initializedExisting != null) {
        return initializedExisting
      }
    }

    tts?.shutdown()
    tts = null

    val bound = bindNewTtsWithTimeout()
    bound.setOnUtteranceProgressListener(globalListener)
    isInitialized = true
    tts = bound
    refreshCachedVoicesAndLanguages(bound)
    return bound
  }

  override suspend fun prepare(config: TtsConfig) = initMutex.withLock {
    if (!isGoogleTtsAvailable(context.applicationContext)) {
      cancel()
      tts?.shutdown()
      tts = null
      activeOfflineVoice = null
      activeLocale = null
      cachedCapabilities = null
      isInitialized = false
      isPrepared = false
      val error = googleTtsUnavailableError()
      _status.value = TtsServiceStatus.Failed(error)
      Log.w(TAG, "Cannot prepare PlatformTtsEngine: ${error.message}")
      throw error
    }

    if (isInitialized && tts != null) {
      speakMutex.withLock {
        if (activeCallbacks.isEmpty()) {
          val unused = applyConfig(config)
        }
      }
      isPrepared = true
      if (activeCallbacks.isEmpty()) {
        _status.value = TtsServiceStatus.Ready
      }
      return@withLock
    }

    _status.value = TtsServiceStatus.Initializing
    try {
      val unused = ensureTtsBoundLocked()
      speakMutex.withLock {
        if (activeCallbacks.isEmpty()) {
          val unused = applyConfig(config)
        }
      }
      isPrepared = true
      if (activeCallbacks.isEmpty()) {
        _status.value = TtsServiceStatus.Ready
      }
    } catch (e: CancellationException) {
      _status.value =
        if (isPrepared && tts != null) TtsServiceStatus.Ready else TtsServiceStatus.Downloaded
      throw e
    } catch (e: Exception) {
      isPrepared = false
      _status.value = TtsServiceStatus.Failed(e)
      Log.e(TAG, "Failed to prepare PlatformTtsEngine", e)
      throw e
    }
  }

  private sealed interface OfflineVoicePinResult {
    data class Pinned(val voice: Voice) : OfflineVoicePinResult

    data class NotInstalled(val languageTag: String) : OfflineVoicePinResult

    data class PinFailed(val voiceName: String, val errorCode: Int) : OfflineVoicePinResult
  }

  private fun pinOfflineVoice(ttsInstance: TextToSpeech, voice: Voice): OfflineVoicePinResult {
    val result = ttsInstance.setVoice(voice)
    if (result != TextToSpeech.SUCCESS) {
      activeOfflineVoice = null
      Log.w(TAG, "Failed to pin offline platform TTS voice '${voice.name}' (result=$result)")
      return OfflineVoicePinResult.PinFailed(voiceName = voice.name, errorCode = result)
    }
    activeOfflineVoice = voice
    return OfflineVoicePinResult.Pinned(voice)
  }

  private fun applyConfig(config: TtsConfig): OfflineVoicePinResult {
    val requestedLocale =
      config.languageCode?.takeIf { it.isNotBlank() }?.let(Locale::forLanguageTag)
        ?: Locale.getDefault()
    val requestedTag =
      config.languageCode?.takeIf { it.isNotBlank() } ?: requestedLocale.toLanguageTag()
    val ttsInstance = tts ?: return OfflineVoicePinResult.NotInstalled(requestedTag)
    activeLocale = requestedLocale

    val matchedVoice =
      OfflinePlatformTtsHelper.resolveOfflineVoice(
        voices = safeGetVoices(ttsInstance),
        requestedLocale = requestedLocale,
        requestedVoiceId = config.voiceId,
      )
    val pinResult =
      if (matchedVoice != null) {
        pinOfflineVoice(ttsInstance, matchedVoice)
      } else {
        activeOfflineVoice = null
        Log.w(
          TAG,
          "No installed offline voice found for locale ${requestedLocale.toLanguageTag()}" +
            " (voiceId=${config.voiceId})",
        )
        OfflineVoicePinResult.NotInstalled(requestedTag)
      }

    config.speed?.let { ttsInstance.setSpeechRate(it) }
    config.pitch?.let { ttsInstance.setPitch(it) }
    return pinResult
  }

  override fun synthesize(text: String, config: TtsConfig?): TtsOutput {
    val ttsInstance = tts
    if (!isPrepared || ttsInstance == null) {
      val modelId = config?.modelId ?: TtsModelIdentifier.ANDROID_SYSTEM
      return TtsOutput.DirectPlayback(
        callbackFlow {
          close(
            TtsServiceError.EngineUnavailable(
              "Android platform TTS ($modelId) has not been prepared; call prepare() before" +
                " synthesize()"
            )
          )
        }
      )
    }

    val requestedQueueMode = config?.queueMode ?: TtsQueueMode.FLUSH
    val androidQueueMode =
      when (requestedQueueMode) {
        TtsQueueMode.FLUSH -> TextToSpeech.QUEUE_FLUSH
        TtsQueueMode.ADD -> TextToSpeech.QUEUE_ADD
      }

    val flow = callbackFlow {
      _status.value = TtsServiceStatus.Synthesizing
      currentText = text
      isPaused = false

      if (requestedQueueMode == TtsQueueMode.FLUSH) {
        val flushedIds = activeCompletions.keys.toList()
        for (id in flushedIds) {
          activeCompletions[id]?.invoke()
          cleanUp(id)
        }
      }

      val utteranceId = UUID.randomUUID().toString()
      currentUtteranceId = utteranceId

      var finishedOrStopped = false
      activeCallbacks[utteranceId] = { event ->
        val unused = trySend(event)
      }
      activeErrors[utteranceId] = { error ->
        finishedOrStopped = true
        close(error)
      }
      activeCompletions[utteranceId] = {
        finishedOrStopped = true
        close()
      }

      val params = OfflinePlatformTtsHelper.createEmbeddedSynthesisParams(utteranceId)

      var voiceError: TtsServiceError? = null
      val result = speakMutex.withLock {
        val pinResult =
          if (config != null) {
            applyConfig(config)
          } else {
            val currentPinned = activeOfflineVoice
            if (currentPinned != null) {
              OfflineVoicePinResult.Pinned(currentPinned)
            } else {
              val targetLocale = activeLocale ?: Locale.getDefault()
              val matched =
                OfflinePlatformTtsHelper.resolveOfflineVoice(
                  voices = safeGetVoices(ttsInstance),
                  requestedLocale = targetLocale,
                  requestedVoiceId = null,
                )
              if (matched != null) {
                pinOfflineVoice(ttsInstance, matched)
              } else {
                OfflineVoicePinResult.NotInstalled(targetLocale.toLanguageTag())
              }
            }
          }
        when (pinResult) {
          is OfflineVoicePinResult.Pinned ->
            ttsInstance.speak(text, androidQueueMode, params, utteranceId)
          is OfflineVoicePinResult.NotInstalled -> {
            Log.w(
              TAG,
              "Refusing platform TTS synthesis for '${pinResult.languageTag}': no installed" +
                " offline voice available",
            )
            voiceError = TtsServiceError.VoiceNotInstalledYet(pinResult.languageTag)
            null
          }
          is OfflineVoicePinResult.PinFailed -> {
            voiceError =
              TtsServiceError.SynthesisFailed(
                msg = "Failed to pin offline platform TTS voice '${pinResult.voiceName}'",
                errorCode = pinResult.errorCode,
              )
            null
          }
        }
      }
      val pinError = voiceError
      when {
        pinError != null -> {
          finishedOrStopped = true
          close(pinError)
          cleanUp(utteranceId)
        }
        result == TextToSpeech.ERROR -> {
          finishedOrStopped = true
          close(RuntimeException("Failed to start speaking"))
          cleanUp(utteranceId)
        }
      }

      awaitClose {
        // The collector went away: release this utterance's callbacks and halt the engine only if
        // no other queued utterances remain active and stop()/completion has not already run.
        cleanUp(utteranceId)
        if (!isPaused && !finishedOrStopped && activeCallbacks.isEmpty()) {
          ttsInstance.stop()
        }
        if (currentUtteranceId == utteranceId) {
          currentUtteranceId = null
          currentText = null
          isPaused = false
        }
      }
    }

    return TtsOutput.DirectPlayback(flow)
  }

  override fun pause() {
    isPaused = true
    tts?.stop()
    if (isPrepared && tts != null) {
      _status.value = TtsServiceStatus.Ready
    }
  }

  override fun resume() {
    if (!isPaused) return
    isPaused = false
    val textToResume = currentText ?: return
    val ttsInstance = tts ?: return
    val oldId = currentUtteranceId
    val newId = UUID.randomUUID().toString()
    currentUtteranceId = newId

    if (oldId != null) {
      activeCallbacks.remove(oldId)?.let { activeCallbacks[newId] = it }
      activeErrors.remove(oldId)?.let { activeErrors[newId] = it }
      activeCompletions.remove(oldId)?.let { activeCompletions[newId] = it }
    }

    if (activeOfflineVoice == null) {
      val languageTag = (activeLocale ?: Locale.getDefault()).toLanguageTag()
      Log.w(
        TAG,
        "Refusing platform TTS resume for '$languageTag': no installed offline voice pinned",
      )
      activeErrors[newId]?.invoke(TtsServiceError.VoiceNotInstalledYet(languageTag))
      cleanUp(newId)
      return
    }

    _status.value = TtsServiceStatus.Synthesizing
    val params = OfflinePlatformTtsHelper.createEmbeddedSynthesisParams(newId)
    val result = ttsInstance.speak(textToResume, TextToSpeech.QUEUE_FLUSH, params, newId)
    if (result == TextToSpeech.ERROR) {
      activeErrors[newId]?.invoke(RuntimeException("Failed to resume speaking"))
      cleanUp(newId)
    }
  }

  override fun stop() {
    isPaused = false
    currentText = null
    currentUtteranceId = null
    tts?.stop()
    val pendingCompletions = activeCompletions.values.toList()
    activeCallbacks.clear()
    activeErrors.clear()
    activeCompletions.clear()
    for (completion in pendingCompletions) {
      completion.invoke()
    }
    if (isPrepared && tts != null) {
      _status.value = TtsServiceStatus.Ready
    }
  }

  override fun cancel() {
    stop()
  }

  override fun destroy() {
    cancel()
    tts?.shutdown()
    tts = null
    cachedCapabilities = null
    activeOfflineVoice = null
    activeLocale = null
    isInitialized = false
    isPrepared = false
    _status.value = TtsServiceStatus.Downloaded
  }

  internal companion object {
    private const val UNDETERMINED_LOCALE_TAG = "und"

    /**
     * Returns whether [voice] is an installed, offline, user-selectable platform system voice
     * (excluding network voices, uninstalled voice packs, synthetic `<locale>-language` aliases, ML
     * Kit / VoiceLM Star voices surfaced through Speech Services, and testing pseudo-locales).
     */
    internal fun isSelectableSystemVoice(voice: Voice): Boolean =
      OfflinePlatformTtsHelper.isSelectableOfflineVoice(voice)

    internal fun isMlKitOrVoiceLmInternalVoice(voiceName: String): Boolean =
      OfflinePlatformTtsHelper.isMlKitOrVoiceLmInternalVoice(voiceName)

    /**
     * Formats localized display labels (e.g., `"Voice 1"`) for [voices], numbering voices
     * sequentially starting at 1 within each BCP-47 locale in the iteration order of [voices].
     */
    internal fun buildSystemVoiceDescriptions(
      context: Context,
      voices: List<Voice>,
    ): Map<String, String> {
      val descriptions = LinkedHashMap<String, String>(voices.size)
      val groupedByLocale = voices.groupBy {
        it.locale?.toLanguageTag().orEmpty().lowercase(Locale.ROOT)
      }
      for ((_, localeVoices) in groupedByLocale) {
        for ((index, voice) in localeVoices.withIndex()) {
          descriptions[voice.name] =
            context.getString(R.string.tts_system_voice_numbered_format, index + 1)
        }
      }
      return descriptions
    }

    private const val TTS_BIND_TIMEOUT_MS = 2_000L
  }
}
