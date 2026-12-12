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

package com.google.ai.edge.gallery.services.asr

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.google.ai.edge.gallery.data.supplementary.SpeechServicesVersion
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "AGSystemSpeechAsr"

/**
 * Controls how [SystemSpeechAsrService] configures Android [SpeechRecognizer] session lifetimes.
 */
enum class SystemSpeechSessionMode {
  /**
   * Continuous manual-stop dictation using
   * [RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS] up to the 5-minute
   * ([SystemSpeechAsrService.CONTINUOUS_SEGMENT_MAX_LENGTH_MS]) segment ceiling, automatically
   * rolling over into a fresh segment if the recognizer ends a segment or reports silence before
   * [AsrService.stopRecording] or [AsrService.cancelRecording].
   */
  CONTINUOUS_SEGMENTED_MIN_LENGTH,

  /**
   * Continuous manual-stop dictation using [RecognizerIntent.EXTRA_AUDIO_SOURCE] streamed from a
   * raw 16 kHz mono PCM16 [ParcelFileDescriptor] pipe until closed on [AsrService.stopRecording] or
   * [AsrService.cancelRecording].
   */
  CONTINUOUS_AUDIO_SOURCE_PIPE,

  /**
   * Single-utterance dictation using
   * [RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS] that finishes
   * automatically once silence is detected. Retained as an opt-in mode for callers desiring silence
   * auto-stop.
   */
  SILENCE_TIMEOUT;

  val isContinuous: Boolean
    get() = this != SILENCE_TIMEOUT
}

/**
 * Snapshot of on-device language packs reported by Android's built-in Speech Recognition service
 * (`com.google.android.tts`).
 *
 * On API 33+, populated via [SpeechRecognizer.checkRecognitionSupport]. On API 31–32, when
 * `com.google.android.tts` is available, falls back to the device default locale with
 * [supportsOnDeviceDownloads] set to `false`.
 */
data class SystemSpeechLanguageSupport(
  val installedOnDeviceLanguages: List<String> = emptyList(),
  val pendingOnDeviceLanguages: List<String> = emptyList(),
  val supportedOnDeviceLanguages: List<String> = emptyList(),
  val isServiceAvailable: Boolean = true,
  val supportsOnDeviceDownloads: Boolean = false,
) {
  /** All distinct on-device locale tags known to the recognizer, installed languages first. */
  val allOnDeviceLanguages: List<String>
    get() =
      (installedOnDeviceLanguages + pendingOnDeviceLanguages + supportedOnDeviceLanguages)
        .filter { it.isNotBlank() }
        .distinctBy { it.replace('_', '-').lowercase(Locale.ROOT) }
}

/** Progress and terminal events emitted while downloading an Android OS ASR language pack. */
sealed interface SystemSpeechLanguageDownloadEvent {
  data class Progress(val percent: Int) : SystemSpeechLanguageDownloadEvent

  data object Scheduled : SystemSpeechLanguageDownloadEvent

  data object Success : SystemSpeechLanguageDownloadEvent

  data object Cancelled : SystemSpeechLanguageDownloadEvent

  data class Error(val errorCode: Int, val message: String? = null) :
    SystemSpeechLanguageDownloadEvent
}

/**
 * [AsrService] implementation backed by Android's platform [SpeechRecognizer]
 * (`AsrEngineType.SYSTEM_DEFAULT`).
 *
 * Defaults to [SystemSpeechSessionMode.CONTINUOUS_SEGMENTED_MIN_LENGTH] so speaking pauses never
 * terminate dictation prematurely before [stopRecording] or [cancelRecording] is invoked, while
 * retaining [SystemSpeechSessionMode.CONTINUOUS_AUDIO_SOURCE_PIPE] and opt-in
 * [SystemSpeechSessionMode.SILENCE_TIMEOUT] for callers that need them.
 *
 * All [SpeechRecognizer] calls are dispatched onto [mainDispatcher] as required by the Android
 * framework.
 */
class SystemSpeechAsrService(
  private val context: Context,
  private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val sessionMode: SystemSpeechSessionMode =
    SystemSpeechSessionMode.CONTINUOUS_SEGMENTED_MIN_LENGTH,
  private val recognitionServiceResolver: (Context) -> ComponentName? =
    GoogleRecognitionServiceResolver::resolve,
  private val speechRecognizerFactory: (Context, ComponentName) -> SpeechRecognizer =
    SpeechRecognizer::createSpeechRecognizer,
  private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
  private val defaultLocaleTagProvider: () -> String = { Locale.getDefault().toLanguageTag() },
  private val recognitionSupportChecker:
    (suspend (ComponentName, Intent) -> SystemSpeechLanguageSupport)? =
    null,
  private val modelDownloadTrigger:
    ((ComponentName, Intent) -> Flow<SystemSpeechLanguageDownloadEvent>)? =
    null,
  private val downloadActivityLauncher: ((Intent) -> Boolean)? = null,
  private val downloadPollIntervalMs: Long = DOWNLOAD_POLL_INTERVAL_MS,
  private val downloadPollMaxAttempts: Int = DOWNLOAD_POLL_MAX_ATTEMPTS,
  private val downloadCancelGracePolls: Int = DOWNLOAD_CANCEL_GRACE_POLLS,
  private val triggerDownloadInitialTimeoutMs: Long = TRIGGER_DOWNLOAD_INITIAL_TIMEOUT_MS,
) : AsrService {

  override val engineType: AsrEngineType = AsrEngineType.SYSTEM_DEFAULT

  private class ActiveAudioStream(
    val readEnd: ParcelFileDescriptor,
    val writeEnd: ParcelFileDescriptor? = null,
    val audioRecord: AudioRecord? = null,
  ) {
    @Volatile var aborted: Boolean = false
    var pumpJob: Job? = null
  }

  private var speechRecognizer: SpeechRecognizer? = null
  private var api33DownloadRecognizer: SpeechRecognizer? = null
  private val mainScope = CoroutineScope(SupervisorJob() + mainDispatcher)
  private val ioScope = CoroutineScope(SupervisorJob() + ioDispatcher)
  private var preparedConfig: AsrPreparationConfig = AsrPreparationConfig()
  private val usesSegmentedSession: Boolean
    get() = sdkIntProvider() >= Build.VERSION_CODES.TIRAMISU

  private val activeAudioStream = AtomicReference<ActiveAudioStream?>(null)

  @Volatile private var activeProducerScope: ProducerScope<String>? = null
  @Volatile private var activeFinishSession: (() -> Unit)? = null
  @Volatile private var activeSessionFinished: CompletableDeferred<Unit>? = null
  @Volatile private var isStopping: Boolean = false
  @Volatile private var isCancelled: Boolean = false

  @Volatile private var _unavailabilityReason: AsrUnavailabilityReason? = null
  override val unavailabilityReason: AsrUnavailabilityReason?
    get() = _unavailabilityReason

  private val _status = MutableStateFlow<AsrServiceStatus>(AsrServiceStatus.Unknown)
  override val status: StateFlow<AsrServiceStatus> = _status.asStateFlow()

  private val _currentAmplitude = MutableStateFlow(0f)
  override val currentAmplitude: StateFlow<Float> = _currentAmplitude.asStateFlow()

  private val _languageSupport = MutableStateFlow<SystemSpeechLanguageSupport?>(null)

  /** Latest on-device language pack snapshot queried from `com.google.android.tts`, or `null`. */
  val languageSupport: StateFlow<SystemSpeechLanguageSupport?> = _languageSupport.asStateFlow()

  override val activeModel: AsrModelMetadata = AsrModelRegistry.systemDefaultModel()

  override val availableModels: List<AsrModelMetadata> = listOf(activeModel)

  override suspend fun checkStatus(): AsrServiceStatus =
    withContext(mainDispatcher) {
      val component = recognitionServiceResolver(context)
      val newStatus =
        if (component != null) {
          _unavailabilityReason = null
          AsrServiceStatus.Ready
        } else {
          _unavailabilityReason = AsrUnavailabilityReason.SPEECH_SERVICES_OUTDATED_OR_MISSING
          AsrServiceStatus.Unavailable
        }
      _status.value = newStatus
      newStatus
    }

  internal fun buildLanguageSupportIntent(languageCode: String? = null): Intent =
    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
      putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
      putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
      if (!languageCode.isNullOrBlank()) {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageCode)
      }
    }

  /**
   * Queries on-device language pack availability from the pinned `com.google.android.tts`
   * recognition service.
   *
   * On API 33+, uses [SpeechRecognizer.checkRecognitionSupport] with `EXTRA_PREFER_OFFLINE = true`.
   * On API 31–32, falls back to `[Locale.getDefault().toLanguageTag()]` when
   * `com.google.android.tts` is installed and enabled.
   */
  suspend fun queryOnDeviceLanguageSupport(
    forceRefresh: Boolean = false
  ): SystemSpeechLanguageSupport {
    if (!forceRefresh) {
      _languageSupport.value?.let {
        return it
      }
    }
    val component = withContext(mainDispatcher) { recognitionServiceResolver(context) }
    if (component == null) {
      _unavailabilityReason = AsrUnavailabilityReason.SPEECH_SERVICES_OUTDATED_OR_MISSING
      _status.value = AsrServiceStatus.Unavailable
      return SystemSpeechLanguageSupport(
          isServiceAvailable = false,
          supportsOnDeviceDownloads = false,
        )
        .also { _languageSupport.value = it }
    }
    _unavailabilityReason = null
    if (
      _status.value is AsrServiceStatus.Unknown || _status.value is AsrServiceStatus.Unavailable
    ) {
      _status.value = AsrServiceStatus.Ready
    }
    if (sdkIntProvider() < Build.VERSION_CODES.TIRAMISU) {
      val fallbackLocale = defaultLocaleTagProvider().takeIf { it.isNotBlank() }
      return SystemSpeechLanguageSupport(
          installedOnDeviceLanguages = listOfNotNull(fallbackLocale),
          isServiceAvailable = true,
          supportsOnDeviceDownloads = false,
        )
        .also { _languageSupport.value = it }
    }

    val intent = buildLanguageSupportIntent()
    val customChecker = recognitionSupportChecker
    val queriedSupport: SystemSpeechLanguageSupport? =
      when {
        customChecker != null ->
          try {
            customChecker(component, intent)
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            Log.w(TAG, "Custom recognition support check failed", e)
            null
          }
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
          checkRecognitionSupportApi33(component, intent)
        else ->
          SystemSpeechLanguageSupport(isServiceAvailable = true, supportsOnDeviceDownloads = false)
      }
    if (queriedSupport != null) {
      _languageSupport.value = queriedSupport
      return queriedSupport
    }
    return _languageSupport.value?.takeIf { it.isServiceAvailable }
      ?: SystemSpeechLanguageSupport(isServiceAvailable = true, supportsOnDeviceDownloads = false)
  }

  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  private suspend fun checkRecognitionSupportApi33(
    component: ComponentName,
    intent: Intent,
  ): SystemSpeechLanguageSupport? =
    withContext(mainDispatcher) {
      var tempRecognizer: SpeechRecognizer? = null
      try {
        val recognizer = speechRecognizerFactory(context, component)
        tempRecognizer = recognizer
        val executor = ContextCompat.getMainExecutor(context)
        withTimeoutOrNull(RECOGNITION_SUPPORT_TIMEOUT_MS) {
          suspendCancellableCoroutine<SystemSpeechLanguageSupport?> { continuation ->
            val callback =
              object : RecognitionSupportCallback {
                override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                  if (continuation.isActive) {
                    continuation.resume(
                      SystemSpeechLanguageSupport(
                        installedOnDeviceLanguages =
                          recognitionSupport.installedOnDeviceLanguages.distinct(),
                        pendingOnDeviceLanguages =
                          recognitionSupport.pendingOnDeviceLanguages.distinct(),
                        supportedOnDeviceLanguages =
                          recognitionSupport.supportedOnDeviceLanguages.distinct(),
                        isServiceAvailable = true,
                        supportsOnDeviceDownloads = true,
                      )
                    )
                  }
                }

                override fun onError(error: Int) {
                  Log.w(TAG, "checkRecognitionSupport failed with error code $error")
                  if (continuation.isActive) {
                    continuation.resume(null)
                  }
                }
              }
            recognizer.checkRecognitionSupport(intent, executor, callback)
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.w(TAG, "Failed to query on-device recognition support", e)
        null
      } finally {
        runCatching { tempRecognizer?.destroy() }
      }
    }

  internal fun buildDownloadLanguageActivityIntent(languageCode: String): Intent =
    Intent(ACTION_DOWNLOAD_LANGUAGE).apply {
      setPackage(SpeechServicesVersion.PACKAGE_NAME)
      putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageCode)
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

  private fun launchDownloadLanguageActivity(intent: Intent): Boolean {
    val packageManager = context.packageManager
    val resolved =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0L))
      } else {
        @Suppress("DEPRECATION") packageManager.resolveActivity(intent, 0)
      }
    val activityInfo = resolved?.activityInfo ?: return false
    if (
      activityInfo.packageName != SpeechServicesVersion.PACKAGE_NAME ||
        !activityInfo.enabled ||
        !activityInfo.exported
    ) {
      return false
    }
    return try {
      context.startActivity(intent)
      true
    } catch (e: Exception) {
      Log.w(TAG, "Failed to launch Speech Services download activity", e)
      false
    }
  }

  /**
   * Triggers an on-device language pack download for [languageCode] via `com.google.android.tts` on
   * API 33+, reporting progress/completion events.
   *
   * When `com.google.android.tts` exports its language-download confirmation activity
   * ([ACTION_DOWNLOAD_LANGUAGE]), launches it directly from this app's foreground process and polls
   * [queryOnDeviceLanguageSupport] until the pack installs or the prompt is cancelled. Direct
   * launch avoids Android 15+ background activity launch (BAL) restrictions that block
   * `com.google.android.tts` from showing its confirmation dialog from a bound
   * `RecognitionService`.
   *
   * Otherwise falls back to [SpeechRecognizer.triggerModelDownload] (with a [ModelDownloadListener]
   * and initial-response timeout on API 34+, or fire-and-forget on API 33).
   */
  fun triggerLanguagePackDownload(languageCode: String): Flow<SystemSpeechLanguageDownloadEvent> =
    callbackFlow {
      val component = withContext(mainDispatcher) { recognitionServiceResolver(context) }
      if (component == null) {
        _unavailabilityReason = AsrUnavailabilityReason.SPEECH_SERVICES_OUTDATED_OR_MISSING
        _status.value = AsrServiceStatus.Unavailable
        val unused =
          trySend(
            SystemSpeechLanguageDownloadEvent.Error(
              errorCode = SpeechRecognizer.ERROR_CLIENT,
              message = "Speech Services by Google is unavailable",
            )
          )
        close()
        return@callbackFlow
      }
      val sdkInt = sdkIntProvider()
      if (sdkInt < Build.VERSION_CODES.TIRAMISU) {
        val unused =
          trySend(
            SystemSpeechLanguageDownloadEvent.Error(
              errorCode = SpeechRecognizer.ERROR_CLIENT,
              message = "On-device model download requires Android 13 or higher",
            )
          )
        close()
        return@callbackFlow
      }

      val intent = buildLanguageSupportIntent(languageCode)
      val customTrigger = modelDownloadTrigger
      if (customTrigger != null) {
        customTrigger(component, intent).collect { event ->
          updateLanguageSupportForDownloadEvent(languageCode, event)
          val unused = trySend(event)
        }
        close()
        return@callbackFlow
      }

      val downloadActivityIntent = buildDownloadLanguageActivityIntent(languageCode)
      val launchedDownloadActivity =
        withContext(mainDispatcher) {
          val launcher = downloadActivityLauncher ?: ::launchDownloadLanguageActivity
          runCatching { launcher(downloadActivityIntent) }.getOrDefault(false)
        }
      if (launchedDownloadActivity) {
        val terminalEvent = pollLanguagePackDownloadCompletion(languageCode)
        updateLanguageSupportForDownloadEvent(languageCode, terminalEvent)
        val unused = trySend(terminalEvent)
        close()
        return@callbackFlow
      }

      var tempRecognizer: SpeechRecognizer? = null
      var initialTimeoutJob: Job? = null
      val receivedFirstEvent = AtomicBoolean(false)
      withContext(mainDispatcher) {
        try {
          when {
            sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
              Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
              val recognizer = speechRecognizerFactory(context, component)
              tempRecognizer = recognizer
              initialTimeoutJob =
                this@callbackFlow.launch {
                  delay(triggerDownloadInitialTimeoutMs)
                  if (receivedFirstEvent.compareAndSet(false, true)) {
                    Log.w(
                      TAG,
                      "Timed out waiting for initial triggerModelDownload callback for $languageCode",
                    )
                    val unused =
                      trySend(
                        SystemSpeechLanguageDownloadEvent.Error(
                          errorCode = SpeechRecognizer.ERROR_CLIENT,
                          message = "Timed out starting language pack download",
                        )
                      )
                    close()
                  }
                }
              triggerModelDownloadApi34(
                recognizer = recognizer,
                intent = intent,
                languageCode = languageCode,
                onEvent = { event ->
                  receivedFirstEvent.set(true)
                  initialTimeoutJob?.cancel()
                  updateLanguageSupportForDownloadEvent(languageCode, event)
                  val unused = trySend(event)
                },
                onTerminal = {
                  initialTimeoutJob?.cancel()
                  close()
                },
              )
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
              // Keep the API 33 recognizer alive across ServiceConnection bind/dispatch;
              // destroying it immediately after triggerModelDownload(Intent) drops queued
              // mPendingTasks before onServiceConnected(). It is destroyed on release().
              val recognizer =
                api33DownloadRecognizer
                  ?: speechRecognizerFactory(context, component).also {
                    api33DownloadRecognizer = it
                  }
              triggerModelDownloadApi33(recognizer, intent)
              val scheduled = SystemSpeechLanguageDownloadEvent.Scheduled
              updateLanguageSupportForDownloadEvent(languageCode, scheduled)
              val unused = trySend(scheduled)
              close()
            }
            else -> {
              val unused =
                trySend(
                  SystemSpeechLanguageDownloadEvent.Error(
                    errorCode = SpeechRecognizer.ERROR_CLIENT,
                    message = "On-device model download requires Android 13 or higher",
                  )
                )
              close()
            }
          }
        } catch (e: CancellationException) {
          initialTimeoutJob?.cancel()
          val recognizerToDestroy = tempRecognizer
          tempRecognizer = null
          runCatching { recognizerToDestroy?.destroy() }
          throw e
        } catch (e: Exception) {
          initialTimeoutJob?.cancel()
          Log.w(TAG, "Failed to trigger model download for $languageCode", e)
          val unused =
            trySend(
              SystemSpeechLanguageDownloadEvent.Error(
                errorCode = SpeechRecognizer.ERROR_CLIENT,
                message = e.message,
              )
            )
          close()
        }
      }

      awaitClose {
        initialTimeoutJob?.cancel()
        val recognizerToDestroy = tempRecognizer
        tempRecognizer = null
        if (recognizerToDestroy != null) {
          mainScope.launch { runCatching { recognizerToDestroy.destroy() } }
        }
      }
    }

  private suspend fun pollLanguagePackDownloadCompletion(
    languageCode: String
  ): SystemSpeechLanguageDownloadEvent {
    var sawPending = false
    var pollsWithoutProgress = 0
    for (attempt in 1..downloadPollMaxAttempts) {
      delay(downloadPollIntervalMs)
      val support = queryOnDeviceLanguageSupport(forceRefresh = true)
      if (!support.isServiceAvailable) {
        return SystemSpeechLanguageDownloadEvent.Error(
          errorCode = SpeechRecognizer.ERROR_CLIENT,
          message = "Speech Services by Google is unavailable",
        )
      }
      if (matchesAnyExactLanguageTag(languageCode, support.installedOnDeviceLanguages)) {
        return SystemSpeechLanguageDownloadEvent.Success
      }
      if (matchesAnyExactLanguageTag(languageCode, support.pendingOnDeviceLanguages)) {
        sawPending = true
        pollsWithoutProgress = 0
      } else {
        pollsWithoutProgress++
        if (!sawPending && pollsWithoutProgress >= downloadCancelGracePolls) {
          return SystemSpeechLanguageDownloadEvent.Cancelled
        }
        if (sawPending && pollsWithoutProgress >= DOWNLOAD_POST_PENDING_GRACE_POLLS) {
          return SystemSpeechLanguageDownloadEvent.Cancelled
        }
      }
    }
    return if (sawPending) {
      SystemSpeechLanguageDownloadEvent.Scheduled
    } else {
      SystemSpeechLanguageDownloadEvent.Cancelled
    }
  }

  @RequiresApi(Build.VERSION_CODES.TIRAMISU)
  private fun triggerModelDownloadApi33(recognizer: SpeechRecognizer, intent: Intent) {
    recognizer.triggerModelDownload(intent)
  }

  @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
  private fun triggerModelDownloadApi34(
    recognizer: SpeechRecognizer,
    intent: Intent,
    languageCode: String,
    onEvent: (SystemSpeechLanguageDownloadEvent) -> Unit,
    onTerminal: () -> Unit,
  ) {
    val executor = ContextCompat.getMainExecutor(context)
    val listener =
      object : ModelDownloadListener {
        override fun onProgress(completedPercent: Int) {
          onEvent(SystemSpeechLanguageDownloadEvent.Progress(completedPercent.coerceIn(0, 100)))
        }

        override fun onSuccess() {
          onEvent(SystemSpeechLanguageDownloadEvent.Success)
          onTerminal()
        }

        override fun onScheduled() {
          onEvent(SystemSpeechLanguageDownloadEvent.Scheduled)
          onTerminal()
        }

        override fun onError(error: Int) {
          Log.w(TAG, "triggerModelDownload failed for $languageCode with error code $error")
          onEvent(SystemSpeechLanguageDownloadEvent.Error(errorCode = error))
          onTerminal()
        }
      }
    recognizer.triggerModelDownload(intent, executor, listener)
  }

  private fun updateLanguageSupportForDownloadEvent(
    languageCode: String,
    event: SystemSpeechLanguageDownloadEvent,
  ) {
    _languageSupport.update { current ->
      if (current == null) return@update null
      when (event) {
        is SystemSpeechLanguageDownloadEvent.Success -> {
          val installed =
            if (matchesAnyExactLanguageTag(languageCode, current.installedOnDeviceLanguages)) {
              current.installedOnDeviceLanguages
            } else {
              current.installedOnDeviceLanguages + languageCode
            }
          val pending =
            current.pendingOnDeviceLanguages.filterNot { matchesExactLanguageTag(languageCode, it) }
          val supported =
            current.supportedOnDeviceLanguages.filterNot {
              matchesExactLanguageTag(languageCode, it)
            }
          current.copy(
            installedOnDeviceLanguages = installed,
            pendingOnDeviceLanguages = pending,
            supportedOnDeviceLanguages = supported,
          )
        }
        is SystemSpeechLanguageDownloadEvent.Scheduled -> {
          if (
            !matchesAnyExactLanguageTag(languageCode, current.installedOnDeviceLanguages) &&
              !matchesAnyExactLanguageTag(languageCode, current.pendingOnDeviceLanguages)
          ) {
            current.copy(
              pendingOnDeviceLanguages = current.pendingOnDeviceLanguages + languageCode,
              supportedOnDeviceLanguages =
                current.supportedOnDeviceLanguages.filterNot {
                  matchesExactLanguageTag(languageCode, it)
                },
            )
          } else {
            current
          }
        }
        is SystemSpeechLanguageDownloadEvent.Progress,
        is SystemSpeechLanguageDownloadEvent.Cancelled,
        is SystemSpeechLanguageDownloadEvent.Error -> current
      }
    }
  }

  override suspend fun checkLanguageStatus(languageCode: String): AsrServiceStatus {
    val support = queryOnDeviceLanguageSupport()
    if (!support.isServiceAvailable) {
      return AsrServiceStatus.Unavailable
    }
    return when {
      matchesAnyLanguageTag(languageCode, support.installedOnDeviceLanguages) ->
        AsrServiceStatus.Ready
      matchesAnyLanguageTag(languageCode, support.pendingOnDeviceLanguages) ->
        AsrServiceStatus.Downloading(progress = 0f)
      matchesAnyLanguageTag(languageCode, support.supportedOnDeviceLanguages) ->
        AsrServiceStatus.NotDownloaded
      else -> AsrServiceStatus.Unavailable
    }
  }

  override fun downloadLanguage(languageCode: String): Flow<AsrServiceStatus> =
    triggerLanguagePackDownload(languageCode).map { event ->
      when (event) {
        is SystemSpeechLanguageDownloadEvent.Progress -> {
          val percent = event.percent.coerceIn(0, 100)
          AsrServiceStatus.Downloading(progress = percent / 100f)
        }
        is SystemSpeechLanguageDownloadEvent.Scheduled,
        is SystemSpeechLanguageDownloadEvent.Cancelled -> AsrServiceStatus.NotDownloaded
        is SystemSpeechLanguageDownloadEvent.Success -> AsrServiceStatus.Ready
        is SystemSpeechLanguageDownloadEvent.Error -> AsrServiceStatus.Failed
      }
    }

  override suspend fun prepare(config: AsrPreparationConfig) {
    preparedConfig = config
    val currentStatus = checkStatus()
    if (currentStatus is AsrServiceStatus.Unavailable) {
      throw AsrServiceError.HardwareNotSupported()
    }
  }

  // API 33 RecognizerIntent extras below are guarded by `usesSegmentedSession` (API 33+); Android
  // Lint's InlinedApi check does not trace through the helper property.
  @SuppressLint("InlinedApi")
  internal fun buildRecognizerIntent(
    options: AsrRecordingOptions,
    audioSourcePfd: ParcelFileDescriptor? = null,
  ): Intent =
    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
      putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
      putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, options.showInterimResults)
      putExtra(RecognizerIntent.EXTRA_LANGUAGE, preparedConfig.languageCode)
      // Pinned to Speech Services by Google (com.google.android.tts), which treats
      // EXTRA_PREFER_OFFLINE = true as strictly on-device SODA rather than a hint. We do not use
      // SpeechRecognizer.createOnDeviceSpeechRecognizer() because it binds to the OEM-configured
      // default service and cannot be pinned to com.google.android.tts.
      putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)

      when {
        usesSegmentedSession && audioSourcePfd != null -> {
          putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
          putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, audioSourcePfd)
          putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
          putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, AUDIO_SOURCE_SAMPLE_RATE_HZ)
          putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, AUDIO_SOURCE_CHANNEL_COUNT)
        }
        sessionMode == SystemSpeechSessionMode.SILENCE_TIMEOUT -> {
          putExtra(
            RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
            DEFAULT_COMPLETE_SILENCE_LENGTH_MS,
          )
          putExtra(
            RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
            DEFAULT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MS,
          )
          putExtra(
            RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
            DEFAULT_MINIMUM_SPEECH_LENGTH_MS,
          )
          if (usesSegmentedSession) {
            putExtra(
              RecognizerIntent.EXTRA_SEGMENTED_SESSION,
              RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
            )
          }
        }
        else -> {
          putExtra(
            RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
            CONTINUOUS_SEGMENT_MAX_LENGTH_MS,
          )
          if (usesSegmentedSession) {
            putExtra(
              RecognizerIntent.EXTRA_SEGMENTED_SESSION,
              RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
            )
          }
        }
      }
    }

  @SuppressLint("MissingPermission")
  private fun openAudioStreamIfConfigured(options: AsrRecordingOptions): ActiveAudioStream? {
    closeAudioStreamImmediately()
    if (!usesSegmentedSession) return null
    options.externalAudioSource?.invoke()?.let { externalReadPfd ->
      val stream = ActiveAudioStream(readEnd = externalReadPfd)
      activeAudioStream.set(stream)
      return stream
    }
    if (sessionMode != SystemSpeechSessionMode.CONTINUOUS_AUDIO_SOURCE_PIPE) {
      return null
    }
    val minBufferSize =
      AudioRecord.getMinBufferSize(
        AUDIO_SOURCE_SAMPLE_RATE_HZ,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
      )
    if (minBufferSize <= 0) {
      Log.w(TAG, "Invalid AudioRecord min buffer size ($minBufferSize) for pipe mode")
      return null
    }
    var record: AudioRecord? = null
    var pipe: Array<ParcelFileDescriptor>? = null
    try {
      val audioRecord =
        AudioRecord.Builder()
          .setContext(context)
          .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
          .setAudioFormat(
            AudioFormat.Builder()
              .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
              .setSampleRate(AUDIO_SOURCE_SAMPLE_RATE_HZ)
              .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
              .build()
          )
          .setBufferSizeInBytes(maxOf(minBufferSize, AUDIO_PIPE_CHUNK_BYTES * 8))
          .build()
      record = audioRecord
      check(audioRecord.state == AudioRecord.STATE_INITIALIZED) {
        "AudioRecord failed to initialize for pipe mode"
      }
      pipe = ParcelFileDescriptor.createPipe()
      audioRecord.startRecording()
      check(audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
        "AudioRecord failed to start recording (state=${audioRecord.recordingState})"
      }
    } catch (e: Exception) {
      Log.w(TAG, "Failed to start internal PCM pipe capture; falling back to recognizer mic", e)
      runCatching { record?.release() }
      pipe?.forEach { fd -> runCatching { fd.close() } }
      return null
    }
    val startedRecord = record ?: return null
    val (readEnd, writeEnd) = pipe ?: return null
    val stream =
      ActiveAudioStream(readEnd = readEnd, writeEnd = writeEnd, audioRecord = startedRecord)
    activeAudioStream.set(stream)
    stream.pumpJob = ioScope.launch { pumpAudioRecordToPipe(stream) }
    return stream
  }

  private suspend fun pumpAudioRecordToPipe(stream: ActiveAudioStream) {
    val record = stream.audioRecord ?: return
    val writeEnd = stream.writeEnd ?: return
    val buffer = ByteArray(AUDIO_PIPE_CHUNK_BYTES)
    try {
      ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { output ->
        while (!stream.aborted && currentCoroutineContext().isActive) {
          val read = record.read(buffer, 0, buffer.size)
          if (read <= 0) {
            if (read < 0) {
              Log.w(TAG, "AudioRecord pipe read error: $read")
            }
            break
          }
          output.write(buffer, 0, read)
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: IOException) {
      // Downstream SpeechRecognizer closed its read end; nothing further to write.
    } catch (e: Exception) {
      Log.w(TAG, "AudioRecord pipe pump error", e)
    } finally {
      runCatching { record.stop() }
      runCatching { record.release() }
      runCatching { writeEnd.close() }
    }
  }

  private suspend fun flushWriteSideOfAudioStream() {
    val stream = activeAudioStream.get() ?: return
    runCatching { stream.audioRecord?.stop() }
    withTimeoutOrNull(AUDIO_FLUSH_TIMEOUT_MS) { stream.pumpJob?.join() }
    stream.aborted = true
    stream.pumpJob?.cancel()
    runCatching { stream.writeEnd?.close() }
  }

  private fun closeAudioStreamImmediately(
    stream: ActiveAudioStream? = activeAudioStream.getAndSet(null)
  ) {
    stream ?: return
    stream.aborted = true
    val hadPumpJob = stream.pumpJob != null
    stream.pumpJob?.cancel()
    runCatching { stream.audioRecord?.stop() }
    if (!hadPumpJob) {
      runCatching { stream.audioRecord?.release() }
    }
    runCatching { stream.writeEnd?.close() }
    runCatching { stream.readEnd.close() }
  }

  override fun startRecording(options: AsrRecordingOptions): Flow<String> = callbackFlow {
    val hasPermission =
      ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
    if (!hasPermission) {
      _status.value = AsrServiceStatus.Failed
      close(AsrServiceError.AudioPermissionDenied())
      return@callbackFlow
    }

    activeProducerScope = this
    val sessionFinished = CompletableDeferred<Unit>()
    activeSessionFinished = sessionFinished
    isStopping = false
    isCancelled = false
    val finalizedSegments = StringBuilder()
    var latestPartialSegment = ""
    var autoRestartCount = 0

    fun appendSegment(rawSegment: String): String {
      latestPartialSegment = ""
      val segment = rawSegment.trim()
      if (segment.isNotEmpty()) {
        if (finalizedSegments.isNotEmpty() && !finalizedSegments.endsWith(" ")) {
          finalizedSegments.append(' ')
        }
        finalizedSegments.append(segment)
      }
      return finalizedSegments.toString().trim()
    }

    /**
     * Promotes any trailing uncommitted partial hypothesis (when not cancelled), emits the
     * cumulative transcript, closes any active audio stream descriptors, and completes cleanly.
     */
    fun finishSession() {
      if (sessionFinished.isCompleted) return
      if (!isCancelled && latestPartialSegment.isNotEmpty()) {
        val unused = appendSegment(latestPartialSegment)
      }
      _currentAmplitude.value = 0f
      val cumulative = finalizedSegments.toString().trim()
      if (!isCancelled && cumulative.isNotEmpty()) {
        val unused = trySend(cumulative)
      }
      closeAudioStreamImmediately()
      _status.value = AsrServiceStatus.Ready
      sessionFinished.complete(Unit)
      close()
    }
    activeFinishSession = ::finishSession

    fun failSessionSpeechServicesMissing() {
      _unavailabilityReason = AsrUnavailabilityReason.SPEECH_SERVICES_OUTDATED_OR_MISSING
      _currentAmplitude.value = 0f
      closeAudioStreamImmediately()
      _status.value = AsrServiceStatus.Unavailable
      sessionFinished.complete(Unit)
      close(AsrServiceError.HardwareNotSupported())
    }

    val needsAudioStream =
      usesSegmentedSession &&
        (options.externalAudioSource != null ||
          sessionMode == SystemSpeechSessionMode.CONTINUOUS_AUDIO_SOURCE_PIPE)
    val sessionAudioStream =
      if (needsAudioStream) {
        withContext(ioDispatcher) { openAudioStreamIfConfigured(options) }
      } else {
        closeAudioStreamImmediately()
        null
      }
    val hasAudioSourcePipe = sessionAudioStream != null
    val sessionIntent = buildRecognizerIntent(options, audioSourcePfd = sessionAudioStream?.readEnd)
    var sessionRecognizer: SpeechRecognizer? = null

    /**
     * Continues dictation across recognizer segment boundaries or natural speech pauses when
     * operating in continuous mode (or below API 33), up to [MAX_AUTO_RESTARTS].
     *
     * Returns `false` without restarting when the caller explicitly requested stop/cancel, when
     * running in [SystemSpeechSessionMode.SILENCE_TIMEOUT] on API 33+, or when [MAX_AUTO_RESTARTS]
     * is reached.
     */
    fun tryAutoRestart(): Boolean {
      if (isStopping || isCancelled || autoRestartCount >= MAX_AUTO_RESTARTS) {
        return false
      }
      if (!sessionMode.isContinuous && usesSegmentedSession) {
        return false
      }
      val recognizer = sessionRecognizer?.takeIf { speechRecognizer === it } ?: return false
      if (latestPartialSegment.isNotEmpty()) {
        val cumulative = appendSegment(latestPartialSegment)
        if (cumulative.isNotEmpty()) {
          val unused = trySend(cumulative)
        }
      }
      autoRestartCount++
      _currentAmplitude.value = 0f
      _status.value = AsrServiceStatus.Recognizing
      return runCatching { recognizer.startListening(sessionIntent) }
        .onFailure { Log.w(TAG, "Failed to restart SpeechRecognizer", it) }
        .isSuccess
    }

    withContext(mainDispatcher) {
      try {
        val existingRecognizer = speechRecognizer
        val wasReusedRecognizer = existingRecognizer != null
        var sawReadyForSpeech = false
        var retriedReusedBusyError = false

        val recognitionListener =
          object : RecognitionListener {
            private val listener: RecognitionListener = this

            override fun onReadyForSpeech(params: Bundle?) {
              sawReadyForSpeech = true
              if (!isStopping && !isCancelled) {
                _status.value = AsrServiceStatus.Recognizing
              }
            }

            override fun onBeginningOfSpeech() {}

            override fun onRmsChanged(rmsdB: Float) {
              _currentAmplitude.value = AsrAmplitudeNormalizer.normalizeSystemSpeechRmsDb(rmsdB)
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
              if (isStopping || isCancelled) {
                _status.value = AsrServiceStatus.Processing
              }
              _currentAmplitude.value = 0f
            }

            override fun onError(error: Int) {
              val isSilenceError =
                error == SpeechRecognizer.ERROR_NO_MATCH ||
                  error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
              if (isSilenceError && !hasAudioSourcePipe && tryAutoRestart()) {
                return
              }
              val isTransientBusyError =
                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                  error == SpeechRecognizer.ERROR_CLIENT
              if (
                wasReusedRecognizer &&
                  !sawReadyForSpeech &&
                  !retriedReusedBusyError &&
                  !isStopping &&
                  !isCancelled &&
                  isTransientBusyError
              ) {
                retriedReusedBusyError = true
                val stale = sessionRecognizer
                speechRecognizer = null
                sessionRecognizer = null
                this@callbackFlow.launch(mainDispatcher) {
                  runCatching { stale?.destroy() }
                  delay(STARTUP_BUSY_RETRY_DELAY_MS)
                  if (isCancelled || activeProducerScope !== this@callbackFlow) {
                    return@launch
                  }
                  if (isStopping) {
                    finishSession()
                    return@launch
                  }
                  val retryComponent = recognitionServiceResolver(context)
                  if (retryComponent == null) {
                    failSessionSpeechServicesMissing()
                    return@launch
                  }
                  runCatching {
                      speechRecognizerFactory(context, retryComponent).also { fresh ->
                        fresh.setRecognitionListener(listener)
                        sessionRecognizer = fresh
                        speechRecognizer = fresh
                        _status.value = AsrServiceStatus.Recognizing
                        fresh.startListening(sessionIntent)
                      }
                    }
                    .onFailure { retryErr ->
                      Log.w(TAG, "Failed to retry SpeechRecognizer after busy state", retryErr)
                      _currentAmplitude.value = 0f
                      closeAudioStreamImmediately()
                      _status.value = AsrServiceStatus.Failed
                      sessionFinished.complete(Unit)
                      close(AsrServiceError.RecognizerBusy())
                    }
                }
                return
              }
              val stoppedCleanlyByCaller =
                isStopping &&
                  !isCancelled &&
                  (isSilenceError || error == SpeechRecognizer.ERROR_CLIENT)
              if (
                stoppedCleanlyByCaller ||
                  (isSilenceError &&
                    (finalizedSegments.isNotEmpty() ||
                      (!isCancelled && latestPartialSegment.isNotEmpty())))
              ) {
                finishSession()
                return
              }
              Log.w(TAG, "SpeechRecognizer error code: $error")
              val mappedError =
                when (error) {
                  SpeechRecognizer.ERROR_AUDIO -> AsrServiceError.AudioRecordingFailed()
                  SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    AsrServiceError.AudioPermissionDenied()
                  SpeechRecognizer.ERROR_NETWORK,
                  SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                  SpeechRecognizer.ERROR_SERVER -> AsrServiceError.NetworkError()
                  SpeechRecognizer.ERROR_NO_MATCH,
                  SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> AsrServiceError.NoSpeechDetected()
                  SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                  SpeechRecognizer.ERROR_CLIENT -> AsrServiceError.RecognizerBusy()
                  else -> AsrServiceError.Unknown("SpeechRecognizer error ($error)")
                }
              _currentAmplitude.value = 0f
              closeAudioStreamImmediately()
              _status.value = AsrServiceStatus.Failed
              sessionFinished.complete(Unit)
              close(mappedError)
            }

            override fun onSegmentResults(segmentResults: Bundle) {
              val matches = segmentResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
              val cumulative = appendSegment(matches?.firstOrNull().orEmpty())
              if (cumulative.isNotEmpty()) {
                val unused = trySend(cumulative)
              }
            }

            override fun onEndOfSegmentedSession() {
              if (hasAudioSourcePipe || !tryAutoRestart()) {
                finishSession()
              }
            }

            override fun onResults(results: Bundle?) {
              val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
              val cumulative = appendSegment(matches?.firstOrNull().orEmpty())
              if (!hasAudioSourcePipe && tryAutoRestart()) {
                if (cumulative.isNotEmpty()) {
                  val unused = trySend(cumulative)
                }
              } else {
                finishSession()
              }
            }

            override fun onPartialResults(partialResults: Bundle?) {
              val stableText =
                partialResults
                  ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                  ?.firstOrNull()
                  ?.trim()
                  .orEmpty()
              val unstableText =
                partialResults
                  ?.getStringArrayList(EXTRA_UNSTABLE_TEXT)
                  ?.firstOrNull()
                  ?.trim()
                  .orEmpty()
              val partialText =
                when {
                  stableText.isEmpty() -> unstableText
                  unstableText.isEmpty() -> stableText
                  else -> "$stableText $unstableText"
                }
              if (partialText.isEmpty()) return
              latestPartialSegment = partialText
              if (!options.showInterimResults) return
              val prefix =
                if (finalizedSegments.isNotEmpty() && !finalizedSegments.endsWith(" ")) {
                  "$finalizedSegments "
                } else {
                  finalizedSegments.toString()
                }
              val unused = trySend(prefix + partialText)
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
          }

        val recognizer =
          (existingRecognizer
              ?: run {
                val component = recognitionServiceResolver(context)
                if (component == null) {
                  failSessionSpeechServicesMissing()
                  return@withContext
                }
                speechRecognizerFactory(context, component)
              })
            .apply { setRecognitionListener(recognitionListener) }
        sessionRecognizer = recognizer
        speechRecognizer = recognizer

        _status.value = AsrServiceStatus.Recognizing
        recognizer.startListening(sessionIntent)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Failed to start SystemSpeechAsrService", e)
        _currentAmplitude.value = 0f
        closeAudioStreamImmediately()
        _status.value = AsrServiceStatus.Failed
        sessionFinished.complete(Unit)
        close(AsrServiceError.Unknown(e.message ?: "Failed to start SpeechRecognizer", e))
      }
    }

    awaitClose {
      isCancelled = true
      sessionFinished.complete(Unit)
      closeAudioStreamImmediately()
      if (activeProducerScope === this) {
        activeProducerScope = null
        activeFinishSession = null
        activeSessionFinished = null
      }
      _currentAmplitude.value = 0f
      val recognizerToCancel = sessionRecognizer
      mainScope.launch {
        runCatching { recognizerToCancel?.cancel() }
        if (speechRecognizer === recognizerToCancel) {
          if (
            _status.value == AsrServiceStatus.Recognizing ||
              _status.value == AsrServiceStatus.Processing
          ) {
            _status.value = AsrServiceStatus.Ready
          }
        }
      }
    }
  }

  /**
   * Marks the session as stopping, flushes any upstream audio pipe, asks the recognizer to finish
   * the active session, and suspends up to [STOP_RECOGNITION_TIMEOUT_MS] for the final decoded
   * result.
   */
  override suspend fun stopRecording() {
    isStopping = true
    flushWriteSideOfAudioStream()
    val sessionFinished =
      withContext(mainDispatcher) {
        _currentAmplitude.value = 0f
        val session = activeProducerScope
        val deferred = activeSessionFinished
        if (session == null || deferred == null) {
          closeAudioStreamImmediately()
          if (
            _status.value == AsrServiceStatus.Recognizing ||
              _status.value == AsrServiceStatus.Processing
          ) {
            _status.value = AsrServiceStatus.Ready
          }
          return@withContext null
        }
        _status.value = AsrServiceStatus.Processing
        runCatching { speechRecognizer?.stopListening() }
          .onFailure {
            Log.w(TAG, "Failed to stop SpeechRecognizer", it)
            activeFinishSession?.invoke() ?: session.close()
            return@withContext null
          }
        deferred
      } ?: return

    val completedInTime = withTimeoutOrNull(STOP_RECOGNITION_TIMEOUT_MS) { sessionFinished.await() }
    if (completedInTime == null) {
      withContext(mainDispatcher) { activeFinishSession?.invoke() }
    }
  }

  override suspend fun cancelRecording() {
    withContext(mainDispatcher) {
      isCancelled = true
      _currentAmplitude.value = 0f
      closeAudioStreamImmediately()
      activeSessionFinished?.complete(Unit)
      activeSessionFinished = null
      activeFinishSession = null
      runCatching { speechRecognizer?.cancel() }
      activeProducerScope?.close()
      activeProducerScope = null
      _status.value = AsrServiceStatus.Ready
    }
  }

  override fun release() {
    isCancelled = true
    _currentAmplitude.value = 0f
    closeAudioStreamImmediately()
    ioScope.coroutineContext.cancelChildren()
    mainScope.coroutineContext.cancelChildren()
    activeSessionFinished?.complete(Unit)
    activeSessionFinished = null
    activeFinishSession = null
    activeProducerScope?.close()
    activeProducerScope = null
    mainScope.launch {
      runCatching { speechRecognizer?.destroy() }
      speechRecognizer = null
      runCatching { api33DownloadRecognizer?.destroy() }
      api33DownloadRecognizer = null
      _status.value = AsrServiceStatus.Ready
    }
  }

  companion object {
    internal const val STOP_RECOGNITION_TIMEOUT_MS = 2_000L
    internal const val RECOGNITION_SUPPORT_TIMEOUT_MS = 5_000L
    internal const val AUDIO_FLUSH_TIMEOUT_MS = 1_000L
    internal const val STARTUP_BUSY_RETRY_DELAY_MS = 120L
    internal const val EXTRA_UNSTABLE_TEXT = "android.speech.extra.UNSTABLE_TEXT"
    internal const val ACTION_DOWNLOAD_LANGUAGE = "com.google.recognition.action.DOWNLOAD_LANGUAGE"
    internal const val DOWNLOAD_POLL_INTERVAL_MS = 1_500L
    internal const val DOWNLOAD_POLL_MAX_ATTEMPTS = 60
    internal const val DOWNLOAD_CANCEL_GRACE_POLLS = 10
    internal const val DOWNLOAD_POST_PENDING_GRACE_POLLS = 2
    internal const val TRIGGER_DOWNLOAD_INITIAL_TIMEOUT_MS = 15_000L

    /**
     * Exact normalized BCP-47 tag match used for per-pack status lookup and list updates so
     * regional packs of the same language (e.g. `en-US` vs. `en-GB`) stay distinct.
     */
    fun matchesExactLanguageTag(requested: String, candidate: String): Boolean {
      val normalizedRequested = requested.trim().replace('_', '-').lowercase(Locale.ROOT)
      val normalizedCandidate = candidate.trim().replace('_', '-').lowercase(Locale.ROOT)
      return normalizedRequested.isNotEmpty() && normalizedRequested == normalizedCandidate
    }

    fun matchesAnyExactLanguageTag(requested: String, candidates: Collection<String>): Boolean =
      candidates.any {
        matchesExactLanguageTag(requested, it)
      }

    fun matchesLanguageTag(requested: String, candidate: String): Boolean {
      val normalizedRequested = requested.trim().replace('_', '-').lowercase(Locale.ROOT)
      val normalizedCandidate = candidate.trim().replace('_', '-').lowercase(Locale.ROOT)
      if (normalizedRequested.isEmpty() || normalizedCandidate.isEmpty()) return false
      if (normalizedRequested == normalizedCandidate) return true
      val reqLocale = Locale.forLanguageTag(normalizedRequested)
      val candLocale = Locale.forLanguageTag(normalizedCandidate)
      val reqLang = canonicalPrimaryLanguage(reqLocale.language)
      val candLang = canonicalPrimaryLanguage(candLocale.language)
      if (reqLang.isEmpty() || reqLang != candLang) return false
      if (reqLang == "zh") {
        val reqScript = effectiveChineseScript(normalizedRequested, reqLocale)
        val candScript = effectiveChineseScript(normalizedCandidate, candLocale)
        if (reqScript.isNotEmpty() && candScript.isNotEmpty()) {
          return reqScript == candScript
        }
      }
      return true
    }

    fun matchesAnyLanguageTag(requested: String, candidates: Collection<String>): Boolean =
      candidates.any {
        matchesLanguageTag(requested, it)
      }

    private fun canonicalPrimaryLanguage(language: String): String =
      when (language.lowercase(Locale.ROOT)) {
        "cmn" -> "zh"
        "in" -> "id"
        "iw" -> "he"
        else -> language.lowercase(Locale.ROOT)
      }

    private fun effectiveChineseScript(normalizedTag: String, locale: Locale): String {
      if (locale.script.isNotEmpty()) return locale.script.lowercase(Locale.ROOT)
      return when (locale.country.uppercase(Locale.ROOT)) {
        "TW",
        "HK",
        "MO" -> "hant"
        "CN",
        "SG" -> "hans"
        else ->
          when {
            "hant" in normalizedTag -> "hant"
            "hans" in normalizedTag -> "hans"
            else -> ""
          }
      }
    }

    /**
     * 5-minute ceiling per continuous segmented session segment on API 33+, passed as an [Int]
     * extra.
     */
    internal const val CONTINUOUS_SEGMENT_MAX_LENGTH_MS = 300_000

    /** Audio pipe parameters matching Android [SpeechRecognizer] PCM16 expectations. */
    internal const val AUDIO_SOURCE_SAMPLE_RATE_HZ = 16_000
    internal const val AUDIO_SOURCE_CHANNEL_COUNT = 1
    internal const val AUDIO_PIPE_CHUNK_BYTES = 640

    /**
     * Maximum number of automatic recognizer segment restarts per session before finishing cleanly.
     */
    internal const val MAX_AUTO_RESTARTS = 20

    /**
     * Silence detection thresholds used only when [SystemSpeechSessionMode.SILENCE_TIMEOUT] is
     * selected.
     */
    internal const val DEFAULT_COMPLETE_SILENCE_LENGTH_MS = 3_000
    internal const val DEFAULT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MS = 2_000
    internal const val DEFAULT_MINIMUM_SPEECH_LENGTH_MS = 3_000
  }
}
