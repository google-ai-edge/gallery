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

@file:Suppress("KotlinArray")

package com.google.ai.edge.gallery.customtasks.photocheck

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Pure [ViewModel] driving the Photo Requirement Check showcase.
 *
 * Holds zero Android `Context` references; bundled sample JPEGs and multimodal [DecisionMaker]
 * execution are injected via [PhotoSampleLoader] and [PhotoCheckRunner].
 */
class PhotoCheckViewModel(
  private val runner: PhotoCheckRunner,
  private val sampleLoader: PhotoSampleLoader,
  private val customStore: PhotoCheckCustomStore = InMemoryPhotoCheckCustomStore(),
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val autoSnapRequiredStreak: Int = DEFAULT_AUTO_SNAP_REQUIRED_STREAK,
  private val autoSnapMinRuleProbability: Float = DEFAULT_AUTO_SNAP_MIN_RULE_PROBABILITY,
  private val clockMs: () -> Long = System::currentTimeMillis,
  /**
   * When true (the standalone Photo Check tile), picking a photo, use case or rule re-evaluates
   * immediately. The combined Decision Lab passes false so results only appear after Evaluate.
   */
  private val autoEvaluate: Boolean = true,
  /**
   * Whether the default sample photo should be evaluated immediately during `init`. The combined
   * Decision Lab starts on the AI Dino Run tab and passes `false` so background photo evaluation
   * does not contend with Dino initialization and only runs once the Photo ID tab is opened.
   */
  private val evaluateInitialPhotoOnInit: Boolean = true,
  /**
   * When true (the combined Decision Lab), the screen starts with no use case and no photo, and
   * choosing a use case keeps the current photo instead of switching to the pack's sample.
   */
  private val startWithoutUseCase: Boolean = false,
  /**
   * Whether the default pack's sample photo is shown on open. The combined Decision Lab passes
   * `false` so Photo Check opens empty and the user picks Live / Photo / Upload / Sample first.
   */
  private val preloadDefaultSample: Boolean = true,
  private val cameraShakeReason: String = PhotoCheckSchemaCodec.DEFAULT_CAMERA_SHAKE_REASON,
  private val blurryFrameReason: String = PhotoCheckSchemaCodec.DEFAULT_BLURRY_FRAME_REASON,
  private val frameQualityEvaluator: (ByteArray, FloatArray?, Float) -> PhotoFrameQualityReport =
    PhotoFrameQualityEvaluator::evaluateJpeg,
  private val backgroundSegmenter: PhotoBackgroundSegmenter = PhotoBackgroundSegmenter { it },
  private val ownsBackgroundSegmenter: Boolean = true,
) : ViewModel() {

  private val builtInPacks: List<PhotoRulePack> = PhotoCheckRulePacks.allPacks()
  private val customIdCounter = AtomicInteger(1)
  private val userPhotoCounter = AtomicInteger(1)
  private val savedPackCounter = AtomicInteger(1)
  private val consecutiveAutoSnapPassCount = AtomicInteger(0)
  private val interEvalShakeDetected = AtomicBoolean(false)
  private var activeEvalJob: Job? = null
  private var activeSegmentationJob: Job? = null
  @Volatile private var pendingInitialEvaluation: Boolean = evaluateInitialPhotoOnInit
  @Volatile private var latestLiveFrameBytes: ByteArray? = null
  @Volatile private var latestCrispLiveFrameBytes: ByteArray? = null
  @Volatile private var latestCrispLiveFrameMs: Long = 0L
  @Volatile private var previousMotionSampleLuma32: FloatArray? = null
  @Volatile private var previousEvalLuma32: FloatArray? = null
  @Volatile private var recentPeakMotionDelta: Float = 0f
  @Volatile private var bestStreakFrameBytes: ByteArray? = null
  @Volatile private var bestStreakSummary: PhotoEvaluationSummary? = null
  @Volatile private var bestStreakResponseJson: String = ""
  @Volatile private var bestStreakQualityScore: Float = Float.NEGATIVE_INFINITY

  /**
   * Hook to extend the request schema right before evaluation. The combined Decision Lab uses it to
   * add its Choice and Score photo questions to the same single pass.
   */
  var schemaAugmenter: (String) -> String = { it }

  private val _uiState: MutableStateFlow<PhotoCheckUiState>
  val uiState: StateFlow<PhotoCheckUiState>

  init {
    val savedPacks = customStore.loadSavedPacks()
    val savedRules = customStore.loadSavedRules()
    val maxPersistedCustomId =
      savedPacks
        .asSequence()
        .flatMap { it.rules.asSequence() }
        .mapNotNull { it.id.removePrefix(CUSTOM_RULE_ID_PREFIX).toIntOrNull() }
        .maxOrNull() ?: 0
    customIdCounter.set(maxOf(1, maxPersistedCustomId + 1))
    val packs = savedPacks + builtInPacks
    val samples = PhotoCheckRulePacks.allSamples()
    val defaultPack = builtInPacks.first()
    val initialReqJson =
      PhotoCheckSchemaCodec.buildMultimodalSchemaJson(
        domainContext = defaultPack.domainContext,
        readinessPrompt = defaultPack.readinessPrompt,
        readinessRubric = defaultPack.readinessRubric,
        rules = defaultPack.rules,
      )
    _uiState =
      MutableStateFlow(
        PhotoCheckUiState(
          rulePacks = packs,
          selectedPackId = defaultPack.id,
          samples = samples,
          selectedSampleId = if (preloadDefaultSample) defaultPack.defaultSampleId else null,
          domainContext = defaultPack.domainContext,
          readinessPrompt = defaultPack.readinessPrompt,
          readinessRubric = defaultPack.readinessRubric,
          rules = defaultPack.rules,
          activeDelegateLabel = runner.activeDelegateLabel,
          lastRequestJson = initialReqJson,
          savedCustomRules = savedRules,
          quickIdeas = PhotoCheckRulePacks.quickIdeas(),
        )
      )
    if (startWithoutUseCase) {
      _uiState.value =
        PhotoCheckUiState(
          rulePacks = packs,
          selectedPackId = "",
          samples = samples,
          selectedSampleId = null,
          activeDelegateLabel = runner.activeDelegateLabel,
          savedCustomRules = savedRules,
          quickIdeas = PhotoCheckRulePacks.quickIdeas(),
        )
    }
    uiState = _uiState.asStateFlow()
    loadSamplesAndEvaluateDefault(samples, defaultPack.defaultSampleId)
  }

  private fun loadSamplesAndEvaluateDefault(
    samples: List<PhotoSampleItem>,
    defaultSampleId: String,
  ) {
    viewModelScope.launch {
      try {
        if (!startWithoutUseCase && preloadDefaultSample) {
          val defaultSample = samples.find { it.id == defaultSampleId } ?: samples.firstOrNull()
          if (defaultSample != null) {
            val defaultBytes =
              withContext(ioDispatcher) { sampleLoader.loadSampleJpeg(defaultSample.assetPath) }
            val defaultPayload =
              PhotoPayload(
                id = defaultSample.id,
                label = defaultSample.label,
                jpegBytes = defaultBytes,
              )
            _uiState.update { state ->
              state.copy(
                sampleThumbnails = state.sampleThumbnails + (defaultSample.id to defaultPayload),
                selectedSampleId = defaultPayload.id,
                activePhoto = defaultPayload,
              )
            }
            if (autoEvaluate && pendingInitialEvaluation) {
              pendingInitialEvaluation = false
              evaluateCurrentPhoto()
            }
          }
        }

        val loaded =
          withContext(ioDispatcher) {
            val map = LinkedHashMap<String, PhotoPayload>()
            for (sample in samples) {
              val bytes = sampleLoader.loadSampleJpeg(sample.assetPath)
              map[sample.id] = PhotoPayload(id = sample.id, label = sample.label, jpegBytes = bytes)
            }
            map
          }
        if (startWithoutUseCase || !preloadDefaultSample) {
          _uiState.update { state -> state.copy(sampleThumbnails = loaded) }
          return@launch
        }
        _uiState.update { state ->
          val currentSelectedId = state.selectedSampleId ?: defaultSampleId
          val active = state.activePhoto ?: loaded[currentSelectedId] ?: loaded.values.firstOrNull()
          state.copy(
            sampleThumbnails = loaded,
            selectedSampleId = active?.id ?: state.selectedSampleId,
            activePhoto = active,
          )
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (t: Throwable) {
        Log.w(TAG, "Failed to load sample photos: ${t.message}")
        _uiState.update { it.copy(errorMessage = t.message ?: "Unable to load sample photos.") }
      }
    }
  }

  /** Switches the active domain requirement pack and runs single-pass multimodal evaluation. */
  fun selectPack(packId: String) {
    val foundPack = _uiState.value.rulePacks.find { it.id == packId } ?: return
    // In the combined Decision Lab, Custom starts with no questions.
    val pack =
      if (startWithoutUseCase && foundPack.id == PhotoCheckRulePacks.PACK_CUSTOM) {
        // Create your own (photo) has no built-in questions, readiness score or context.
        foundPack.copy(
          rules = emptyList(),
          readinessRubric = emptyMap(),
          readinessPrompt = "",
          domainContext = "",
        )
      } else {
        foundPack
      }
    val currentState = _uiState.value
    // If the user is currently viewing a bundled sample (rather than a camera/library photo),
    // automatically select the sample photo tailored to showcase this domain pack.
    val hadRun = currentState.evaluationSummary != null || currentState.switchNoticeLabel != null
    val isSwitch =
      currentState.selectedPackId.isNotEmpty() && currentState.selectedPackId != pack.id
    // Combined Decision Lab: fill in the scenario's paired sample photo unless the user's own photo
    // is showing (kept). Custom has no pair and goes back to the empty state.
    val hasUserPhoto = currentState.activePhoto != null && currentState.selectedSampleId == null
    // Picking Create your own from no scenario (e.g. the first added question) keeps the photo.
    val clearsPhoto =
      startWithoutUseCase &&
        !hasUserPhoto &&
        pack.id == PhotoCheckRulePacks.PACK_CUSTOM &&
        currentState.selectedPackId.isNotEmpty()
    val nextSampleId =
      when {
        startWithoutUseCase -> {
          when {
            hasUserPhoto || clearsPhoto -> null
            // Create your own keeps whatever photo is showing; it has no paired sample.
            pack.id == PhotoCheckRulePacks.PACK_CUSTOM -> currentState.selectedSampleId
            else -> pack.defaultSampleId
          }
        }
        currentState.selectedSampleId != null || currentState.activePhoto == null -> {
          pack.defaultSampleId
        }
        else -> {
          null
        }
      }
    val nextPhoto =
      when {
        clearsPhoto -> {
          null
        }
        nextSampleId != null -> {
          currentState.sampleThumbnails[nextSampleId] ?: currentState.activePhoto
        }
        else -> {
          currentState.activePhoto
        }
      }
    if (nextPhoto?.id != currentState.activePhoto?.id) {
      activeSegmentationJob?.cancel()
    }
    val schemaJson =
      PhotoCheckSchemaCodec.buildMultimodalSchemaJson(
        domainContext = pack.domainContext,
        readinessPrompt = pack.readinessPrompt,
        readinessRubric = pack.readinessRubric,
        rules = pack.rules,
      )
    _uiState.update {
      it.copy(
        selectedPackId = pack.id,
        selectedSampleId = nextSampleId,
        activePhoto = nextPhoto,
        domainContext = pack.domainContext,
        readinessPrompt = pack.readinessPrompt,
        readinessRubric = pack.readinessRubric,
        rules = pack.rules,
        evaluationSummary = null,
        lastRequestJson = schemaJson,
        baselineRequestJson = schemaJson,
        lastResponseJson = "",
        isSavePackSheetVisible = false,
        hasUnsavedPackChanges = false,
        errorMessage = null,
        evaluatedPhotoId = null,
        evaluatedRequestJson = null,
        switchNoticeLabel = if (hadRun && isSwitch) pack.label else null,
      )
    }
    if (nextPhoto != null && autoEvaluate) {
      evaluateCurrentPhoto()
    }
  }

  /** Selects one of the bundled 1-tap test photos and immediately evaluates it. */
  fun selectSample(sampleId: String) {
    activeSegmentationJob?.cancel()
    consecutiveAutoSnapPassCount.set(0)
    val state = _uiState.value
    val existing = state.sampleThumbnails[sampleId]
    if (existing != null) {
      _uiState.update {
        it.copy(
          selectedSampleId = sampleId,
          activePhoto = existing,
          isLiveCameraActive = false,
          autoSnappedBannerVisible = false,
          cameraPermissionDeniedHint = false,
          errorMessage = null,
        )
      }
      evaluateIfAuto()
      return
    }

    val sampleMeta = state.samples.find { it.id == sampleId } ?: return
    viewModelScope.launch {
      try {
        val bytes = withContext(ioDispatcher) { sampleLoader.loadSampleJpeg(sampleMeta.assetPath) }
        val payload = PhotoPayload(id = sampleMeta.id, label = sampleMeta.label, jpegBytes = bytes)
        _uiState.update { current ->
          current.copy(
            sampleThumbnails = current.sampleThumbnails + (sampleId to payload),
            selectedSampleId = sampleId,
            activePhoto = payload,
            isLiveCameraActive = false,
            autoSnappedBannerVisible = false,
            cameraPermissionDeniedHint = false,
            errorMessage = null,
          )
        }
        evaluateIfAuto()
      } catch (ce: CancellationException) {
        throw ce
      } catch (t: Throwable) {
        _uiState.update { it.copy(errorMessage = t.message ?: "Failed to open sample photo.") }
      }
    }
  }

  /** Sets an in-memory user-captured or picked JPEG and evaluates compliance immediately. */
  fun setUserPhoto(
    sourceLabel: String,
    jpegBytes: ByteArray,
    segmentBackgroundToWhite: Boolean = false,
  ) {
    if (jpegBytes.isEmpty()) return
    activeSegmentationJob?.cancel()
    consecutiveAutoSnapPassCount.set(0)
    val id = "user_photo_${userPhotoCounter.getAndIncrement()}"
    val initialPayload = PhotoPayload(id = id, label = sourceLabel, jpegBytes = jpegBytes)
    _uiState.update {
      it.copy(
        selectedSampleId = null,
        activePhoto = initialPayload,
        isLiveCameraActive = false,
        autoSnappedBannerVisible = false,
        cameraPermissionDeniedHint = false,
        errorMessage = null,
      )
    }
    if (!segmentBackgroundToWhite) {
      evaluateIfAuto()
      return
    }
    launchWhiteBackgroundSegmentationAndEvaluate(
      photoId = id,
      label = sourceLabel,
      rawBytes = jpegBytes,
      forceEvaluate = false,
    )
  }

  private suspend fun segmentBytesToWhiteBackgroundSafely(rawBytes: ByteArray): ByteArray =
    try {
      withContext(ioDispatcher) { backgroundSegmenter.segmentToWhiteBackground(rawBytes) }
    } catch (ce: CancellationException) {
      throw ce
    } catch (_: Throwable) {
      rawBytes
    }

  private fun launchWhiteBackgroundSegmentationAndEvaluate(
    photoId: String,
    label: String,
    rawBytes: ByteArray,
    forceEvaluate: Boolean,
    onlyReplaceIfChanged: Boolean = false,
  ) {
    activeSegmentationJob?.cancel()
    activeSegmentationJob = viewModelScope.launch {
      val segmentedBytes = segmentBytesToWhiteBackgroundSafely(rawBytes)
      if (onlyReplaceIfChanged && segmentedBytes.contentEquals(rawBytes)) {
        return@launch
      }
      val segmentedId = "${photoId}_white_bg"
      _uiState.update { current ->
        if (current.activePhoto?.id == photoId) {
          current.copy(
            activePhoto = PhotoPayload(id = segmentedId, label = label, jpegBytes = segmentedBytes)
          )
        } else {
          current
        }
      }
      if (_uiState.value.activePhoto?.id == segmentedId) {
        if (forceEvaluate) evaluateCurrentPhoto() else evaluateIfAuto()
      }
    }
  }

  /** Toggles live camera compliance streaming mode on or off. */
  fun setLiveCameraActive(active: Boolean) {
    if (!active && !_uiState.value.isLiveCameraActive) return
    activeSegmentationJob?.cancel()
    resetLiveCameraStreakAndMotion()
    if (!active) {
      activeEvalJob?.cancel()
      _uiState.update { it.copy(isEvaluating = false) }
    }
    _uiState.update {
      it.copy(
        isLiveCameraActive = active,
        autoSnappedBannerVisible = false,
        cameraPermissionDeniedHint = false,
        errorMessage = null,
      )
    }
    if (active) {
      viewModelScope.launch { runCatching { backgroundSegmenter.prewarm() } }
    } else if (_uiState.value.activePhoto != null && autoEvaluate) {
      evaluateCurrentPhoto()
    }
  }

  /** Toggles automatic photo capture when all active requirements evaluate to PASS. */
  fun setAutoSnapEnabled(enabled: Boolean) {
    resetAutoSnapStreak()
    _uiState.update { it.copy(autoSnapEnabled = enabled) }
  }

  /** Dismisses the celebratory banner shown after a live camera auto-snap. */
  fun dismissAutoSnappedBanner() {
    _uiState.update { it.copy(autoSnappedBannerVisible = false) }
  }

  /**
   * Records an `80 ms` live camera `32x32` luma motion sample so camera shake occurring even while
   * an evaluation is in flight immediately resets the auto-snap streak.
   */
  fun onLiveCameraMotionSample(luma32: FloatArray, timestampMs: Long = clockMs()) {
    val prev = previousMotionSampleLuma32
    previousMotionSampleLuma32 = luma32
    if (prev == null) return
    val delta = PhotoFrameQualityEvaluator.computeMotionDelta(luma32, prev)
    if (delta > PhotoFrameQualityReport.MAX_STEADY_MOTION_DELTA) {
      interEvalShakeDetected.set(true)
      recentPeakMotionDelta = maxOf(recentPeakMotionDelta, delta)
      resetAutoSnapStreak()
    } else {
      recentPeakMotionDelta = maxOf(delta, recentPeakMotionDelta * 0.55f)
      if (recentPeakMotionDelta <= PhotoFrameQualityReport.MAX_STEADY_MOTION_DELTA) {
        interEvalShakeDetected.set(false)
      }
    }
  }

  private fun resetAutoSnapStreak() {
    consecutiveAutoSnapPassCount.set(0)
    bestStreakFrameBytes = null
    bestStreakSummary = null
    bestStreakResponseJson = ""
    bestStreakQualityScore = Float.NEGATIVE_INFINITY
  }

  /**
   * Clears buffered live frames, motion baselines, and any in-flight evaluation when flipping
   * between front and back cameras so a subsequent shutter tap or evaluation cannot capture a frame
   * from the previous lens.
   */
  fun resetLiveCameraForLensSwitch() {
    activeEvalJob?.cancel()
    resetLiveCameraStreakAndMotion()
    _uiState.update { it.copy(isEvaluating = false) }
  }

  private fun resetLiveCameraStreakAndMotion() {
    resetAutoSnapStreak()
    interEvalShakeDetected.set(false)
    previousMotionSampleLuma32 = null
    previousEvalLuma32 = null
    recentPeakMotionDelta = 0f
    latestLiveFrameBytes = null
    latestCrispLiveFrameBytes = null
    latestCrispLiveFrameMs = 0L
  }

  /**
   * Manually snaps the most recent crisp live camera frame into the active photo stage, runs
   * MediaPipe segmentation to turn the background into plain white (`#FFFFFF`), and evaluates it.
   */
  fun snapLiveCameraNow(capturedLabel: String) {
    val now = clockMs()
    val crispCandidate = latestCrispLiveFrameBytes?.takeIf {
      it.isNotEmpty() && now - latestCrispLiveFrameMs <= CRISP_FRAME_RETENTION_MS
    }
    val bytes = crispCandidate ?: latestLiveFrameBytes ?: return
    if (bytes.isEmpty()) return
    resetLiveCameraStreakAndMotion()
    activeEvalJob?.cancel()
    val id = "live_snap_${userPhotoCounter.getAndIncrement()}"
    val initialPayload = PhotoPayload(id = id, label = capturedLabel, jpegBytes = bytes)
    _uiState.update {
      it.copy(
        selectedSampleId = null,
        activePhoto = initialPayload,
        isLiveCameraActive = false,
        isEvaluating = false,
        autoSnappedBannerVisible = false,
        errorMessage = null,
      )
    }
    launchWhiteBackgroundSegmentationAndEvaluate(
      photoId = id,
      label = capturedLabel,
      rawBytes = bytes,
      forceEvaluate = true,
    )
  }

  /**
   * Evaluates a live camera frame without queueing frames while an evaluation is already in flight.
   *
   * When [PhotoCheckUiState.autoSnapEnabled] is `true`, the frame is crisp and steady, and every
   * active rule passes (`passedCount == activeCount`), automatically locks the sharpest passing
   * frame from the streak into [PhotoCheckUiState.activePhoto] and exits live camera mode.
   */
  fun onLiveCameraFrame(jpegBytes: ByteArray, autoSnappedLabel: String) {
    if (jpegBytes.isEmpty()) return
    latestLiveFrameBytes = jpegBytes
    val snapshot = _uiState.value
    if (!snapshot.isLiveCameraActive || snapshot.isEvaluating) return

    val rulesSnapshot = snapshot.rules
    val schemaJson =
      PhotoCheckSchemaCodec.buildMultimodalSchemaJson(
          domainContext = snapshot.domainContext,
          readinessPrompt = snapshot.readinessPrompt,
          readinessRubric = snapshot.readinessRubric,
          rules = rulesSnapshot,
        )
        .let(schemaAugmenter)

    activeEvalJob = viewModelScope.launch {
      _uiState.update {
        it.copy(isEvaluating = true, lastRequestJson = schemaJson, errorMessage = null)
      }
      try {
        val (responseJson, elapsedMs, quality) =
          withContext(ioDispatcher) {
            val shakeBefore = interEvalShakeDetected.getAndSet(false)
            val externalPeakBefore =
              if (
                shakeBefore &&
                  recentPeakMotionDelta > PhotoFrameQualityReport.MAX_STEADY_MOTION_DELTA
              ) {
                recentPeakMotionDelta
              } else {
                0f
              }
            val referenceLuma32 = previousMotionSampleLuma32 ?: previousEvalLuma32
            val preQuality = frameQualityEvaluator(jpegBytes, referenceLuma32, externalPeakBefore)
            if (preQuality.luma32 != null) {
              previousEvalLuma32 = preQuality.luma32
            }
            if (!preQuality.isSteady) {
              recentPeakMotionDelta = maxOf(recentPeakMotionDelta, preQuality.motionDelta)
            } else {
              recentPeakMotionDelta *= 0.55f
            }

            val startNs = System.nanoTime()
            val raw = runner.evaluateImage(jpegBytes, schemaJson)
            val durationMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)

            val shakeDuringInference = interEvalShakeDetected.getAndSet(false)
            val finalQuality =
              if (
                shakeDuringInference &&
                  recentPeakMotionDelta > PhotoFrameQualityReport.MAX_STEADY_MOTION_DELTA &&
                  preQuality.isSteady
              ) {
                preQuality.copy(
                  motionDelta = maxOf(preQuality.motionDelta, recentPeakMotionDelta),
                  isSteady = false,
                )
              } else {
                preQuality
              }
            Triple(raw, durationMs, finalQuality)
          }
        if (quality.isCrispAndSteady) {
          latestCrispLiveFrameBytes = jpegBytes
          latestCrispLiveFrameMs = clockMs()
        }
        val rawSummary = PhotoCheckSchemaCodec.parseComplianceJson(responseJson, rulesSnapshot)
        val summary =
          PhotoCheckSchemaCodec.applyFrameQualityGuard(
            summary = rawSummary,
            rules = rulesSnapshot,
            quality = quality,
            cameraShakeReason = cameraShakeReason,
            blurryFrameReason = blurryFrameReason,
          )
        val prettyJson = JSONObjectPrettyPrinter.prettyPrint(responseJson)
        val requiredStreak = autoSnapRequiredStreak.coerceAtLeast(1)
        val eligibleForAutoSnap =
          quality.isCrispAndSteady && isFrameEligibleForAutoSnap(summary, rulesSnapshot)
        var autoSnappedCandidate: Pair<String, ByteArray>? = null
        _uiState.update { current ->
          if (!current.isLiveCameraActive) {
            resetAutoSnapStreak()
            current.copy(isEvaluating = false)
          } else {
            val nextStreak =
              if (current.autoSnapEnabled && eligibleForAutoSnap) {
                if (
                  bestStreakFrameBytes == null || quality.qualityRankScore >= bestStreakQualityScore
                ) {
                  bestStreakQualityScore = quality.qualityRankScore
                  bestStreakFrameBytes = jpegBytes
                  bestStreakSummary = summary
                  bestStreakResponseJson = prettyJson
                }
                consecutiveAutoSnapPassCount.incrementAndGet()
              } else {
                resetAutoSnapStreak()
                0
              }
            if (current.autoSnapEnabled && nextStreak >= requiredStreak) {
              val snappedBytes = bestStreakFrameBytes ?: jpegBytes
              val snappedSummary = bestStreakSummary ?: summary
              val snappedJson = bestStreakResponseJson.ifEmpty { prettyJson }
              resetAutoSnapStreak()
              val snappedId = "auto_snap_${userPhotoCounter.getAndIncrement()}"
              autoSnappedCandidate = snappedId to snappedBytes
              val snappedPayload =
                PhotoPayload(id = snappedId, label = autoSnappedLabel, jpegBytes = snappedBytes)
              current.copy(
                isLiveCameraActive = false,
                autoSnappedBannerVisible = true,
                selectedSampleId = null,
                activePhoto = snappedPayload,
                isEvaluating = false,
                evalLatencyMs = elapsedMs,
                activeDelegateLabel = runner.activeDelegateLabel,
                evaluationSummary = snappedSummary,
                lastResponseJson = snappedJson,
                errorMessage = null,
                evaluatedPhotoId = snappedId,
                evaluatedRequestJson = schemaJson,
              )
            } else {
              current.copy(
                isEvaluating = false,
                evalLatencyMs = elapsedMs,
                activeDelegateLabel = runner.activeDelegateLabel,
                evaluationSummary = summary,
                lastResponseJson = prettyJson,
                errorMessage = null,
              )
            }
          }
        }
        val snapped = autoSnappedCandidate
        if (snapped != null) {
          val (snappedId, snappedBytes) = snapped
          launchWhiteBackgroundSegmentationAndEvaluate(
            photoId = snappedId,
            label = autoSnappedLabel,
            rawBytes = snappedBytes,
            forceEvaluate = true,
            onlyReplaceIfChanged = true,
          )
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (t: Throwable) {
        Log.w(TAG, "Live camera frame evaluation failed: ${t.message}")
        _uiState.update { it.copy(isEvaluating = false) }
      }
    }
  }

  private fun isFrameEligibleForAutoSnap(
    summary: PhotoEvaluationSummary,
    rules: List<PhotoRequirementRule>,
  ): Boolean {
    if (summary.activeCount <= 0 || summary.passedCount != summary.activeCount) {
      return false
    }
    for (rule in rules) {
      if (!rule.enabled) continue
      val eval = summary.ruleEvaluations[rule.id] ?: return false
      if (
        eval.status != PhotoComplianceStatus.PASS ||
          eval.probabilityPass < autoSnapMinRuleProbability
      ) {
        return false
      }
    }
    return true
  }

  /** Removes the active photo and its results, returning the input to the empty state. */
  fun clearPhoto() {
    activeSegmentationJob?.cancel()
    activeEvalJob?.cancel()
    resetLiveCameraStreakAndMotion()
    _uiState.update {
      it.copy(
        activePhoto = null,
        selectedSampleId = null,
        isEvaluating = false,
        autoSnappedBannerVisible = false,
        evalLatencyMs = null,
        evaluationSummary = null,
        evaluatedPhotoId = null,
        evaluatedRequestJson = null,
        lastResponseJson = "",
        cameraPermissionDeniedHint = false,
        errorMessage = null,
      )
    }
  }

  /**
   * Deselects the pack (combined Decision Lab): clears its questions, results and banners, and the
   * paired sample photo. A photo the user uploaded or took is kept.
   */
  fun clearPack() {
    activeSegmentationJob?.cancel()
    activeEvalJob?.cancel()
    var clearedPhoto = false
    _uiState.update { s ->
      val keepPhoto = s.activePhoto != null && s.selectedSampleId == null
      clearedPhoto = !keepPhoto
      s.copy(
        selectedPackId = "",
        domainContext = "",
        readinessPrompt = "",
        readinessRubric = emptyMap(),
        rules = emptyList(),
        selectedSampleId = null,
        activePhoto = if (keepPhoto) s.activePhoto else null,
        isEvaluating = false,
        autoSnappedBannerVisible = if (keepPhoto) s.autoSnappedBannerVisible else false,
        evalLatencyMs = null,
        evaluationSummary = null,
        evaluatedPhotoId = null,
        evaluatedRequestJson = null,
        lastRequestJson = "",
        lastResponseJson = "",
        switchNoticeLabel = null,
        baselineRequestJson = null,
        hasUnsavedPackChanges = false,
        errorMessage = null,
      )
    }
    if (clearedPhoto) {
      resetLiveCameraStreakAndMotion()
    }
  }

  /** Hides the error banner. */
  fun dismissError() {
    _uiState.update { it.copy(errorMessage = null) }
  }

  /** Edits the pack's domain context (sent with every question). */
  fun updateDomainContext(newContext: String) {
    _uiState.update { state ->
      val bounded = newContext.take(PhotoCheckSchemaCodec.MAX_ANCHOR_CHARS)
      state.copy(
        domainContext = bounded,
        lastRequestJson =
          PhotoCheckSchemaCodec.buildMultimodalSchemaJson(
            domainContext = bounded,
            readinessPrompt = state.readinessPrompt,
            readinessRubric = state.readinessRubric,
            rules = state.rules,
          ),
        hasUnsavedPackChanges = true,
      )
    }
  }

  /** Pre-computes option embeddings so the next Evaluate is faster (developer tools). */
  fun prewarm() {
    val snapshot = _uiState.value
    val schemaJson =
      PhotoCheckSchemaCodec.buildMultimodalSchemaJson(
          domainContext = snapshot.domainContext,
          readinessPrompt = snapshot.readinessPrompt,
          readinessRubric = snapshot.readinessRubric,
          rules = snapshot.rules,
        )
        .let(schemaAugmenter)
    viewModelScope.launch {
      _uiState.update { it.copy(isPrewarming = true, errorMessage = null) }
      try {
        val startNs = System.nanoTime()
        withContext(ioDispatcher) { runner.prewarm(schemaJson) }
        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
        _uiState.update { it.copy(isPrewarming = false, prewarmLatencyMs = elapsedMs) }
      } catch (ce: CancellationException) {
        throw ce
      } catch (t: Throwable) {
        _uiState.update {
          it.copy(isPrewarming = false, errorMessage = t.message ?: "Prewarm failed.")
        }
      }
    }
  }

  /** Reports an image load error (e.g., unsupported MIME type or unreadable URI). */
  fun reportPhotoInputError(message: String) {
    _uiState.update { it.copy(errorMessage = message.take(160)) }
  }

  /** Updates visibility of the camera permission fallback notice. */
  fun setCameraPermissionDeniedHint(visible: Boolean) {
    _uiState.update { it.copy(cameraPermissionDeniedHint = visible) }
  }

  /** Toggles an individual requirement rule on or off and re-evaluates the active photo. */
  fun toggleRule(ruleId: String, enabled: Boolean) {
    _uiState.update { state ->
      val updatedRules =
        state.rules.map { rule -> if (rule.id == ruleId) rule.copy(enabled = enabled) else rule }
      val nextSchema =
        PhotoCheckSchemaCodec.buildMultimodalSchemaJson(
          domainContext = state.domainContext,
          readinessPrompt = state.readinessPrompt,
          readinessRubric = state.readinessRubric,
          rules = updatedRules,
        )
      state.copy(
        rules = updatedRules,
        lastRequestJson = nextSchema,
        hasUnsavedPackChanges = true,
        errorMessage = null,
      )
    }
    evaluateIfAuto()
  }

  /** Opens the modal sheet to add a new plain-English photo requirement. */
  fun openAddRuleSheet() {
    if (_uiState.value.rules.size >= PhotoCheckSchemaCodec.MAX_RULES) return
    _uiState.update {
      it.copy(
        isRuleEditorVisible = true,
        editingRuleId = null,
        draftRuleLabel = "",
        draftRuleStatement = "",
        draftPositiveAnchor = null,
        draftNegativeAnchor = null,
        draftSaveToLibrary = true,
      )
    }
  }

  /** Opens the modal sheet to edit an existing requirement's label or statement. */
  fun openEditRuleSheet(ruleId: String) {
    val target = _uiState.value.rules.find { it.id == ruleId } ?: return
    _uiState.update {
      it.copy(
        isRuleEditorVisible = true,
        editingRuleId = target.id,
        draftRuleLabel = target.label,
        draftRuleStatement = target.statement,
        draftPositiveAnchor = null,
        draftNegativeAnchor = null,
        draftSaveToLibrary = target.isCustom,
      )
    }
  }

  /** Closes the add/edit requirement modal sheet without saving. */
  fun dismissRuleSheet() {
    _uiState.update {
      it.copy(
        isRuleEditorVisible = false,
        editingRuleId = null,
        draftPositiveAnchor = null,
        draftNegativeAnchor = null,
      )
    }
  }

  /** Populates draft fields from a 1-tap quick suggestion or saved custom requirement chip. */
  fun applyQuickIdea(idea: QuickRequirementIdea) {
    _uiState.update {
      it.copy(
        draftRuleLabel = idea.label.take(PhotoCheckSchemaCodec.MAX_LABEL_CHARS),
        draftRuleStatement = idea.statement.take(PhotoCheckSchemaCodec.MAX_STATEMENT_CHARS),
        draftPositiveAnchor = idea.positiveAnchor,
        draftNegativeAnchor = idea.negativeAnchor,
      )
    }
  }

  fun updateDraftLabel(label: String) {
    _uiState.update { it.copy(draftRuleLabel = label.take(PhotoCheckSchemaCodec.MAX_LABEL_CHARS)) }
  }

  fun updateDraftStatement(statement: String) {
    _uiState.update {
      it.copy(
        draftRuleStatement = statement.take(PhotoCheckSchemaCodec.MAX_STATEMENT_CHARS),
        draftPositiveAnchor = null,
        draftNegativeAnchor = null,
      )
    }
  }

  fun updateDraftSaveToLibrary(saveToLibrary: Boolean) {
    _uiState.update { it.copy(draftSaveToLibrary = saveToLibrary) }
  }

  /** Deletes a user-saved reusable custom requirement from local storage. */
  fun deleteSavedCustomRule(label: String) {
    val current = _uiState.value.savedCustomRules
    val remaining = current.filterNot { it.label.equals(label, ignoreCase = true) }
    if (remaining.size == current.size) return
    customStore.saveRules(remaining)
    _uiState.update { it.copy(savedCustomRules = remaining) }
  }

  /** Saves the added or edited requirement rule and re-evaluates the current photo immediately. */
  fun saveDraftRule() {
    val state = _uiState.value
    val cleanStatement =
      state.draftRuleStatement.trim().take(PhotoCheckSchemaCodec.MAX_STATEMENT_CHARS)
    if (cleanStatement.isEmpty()) return

    val derivedLabel =
      state.draftRuleLabel
        .trim()
        .ifEmpty { cleanStatement }
        .take(PhotoCheckSchemaCodec.MAX_LABEL_CHARS)
    val (autoPos, autoNeg) = PhotoCheckSchemaCodec.buildAnchorsForStatement(cleanStatement)
    val posAnchor = state.draftPositiveAnchor ?: autoPos
    val negAnchor = state.draftNegativeAnchor ?: autoNeg

    val updatedRules =
      if (state.editingRuleId != null) {
        state.rules.map { existing ->
          if (existing.id == state.editingRuleId) {
            val changedAnchors =
              cleanStatement != existing.statement ||
                posAnchor != existing.positiveAnchor ||
                negAnchor != existing.negativeAnchor
            existing.copy(
              label = derivedLabel,
              statement = cleanStatement,
              positiveAnchor = posAnchor,
              negativeAnchor = negAnchor,
              enabled = true,
              labelResId =
                if (derivedLabel != existing.label || cleanStatement != existing.statement) {
                  0
                } else {
                  existing.labelResId
                },
              options =
                if (changedAnchors) {
                  listOf(
                    PhotoRuleOption(
                      key = PhotoCheckSchemaCodec.PASS_OPTION_KEY,
                      description = posAnchor,
                    ),
                    PhotoRuleOption(
                      key = PhotoCheckSchemaCodec.FAIL_OPTION_KEY,
                      description = negAnchor,
                    ),
                  )
                } else {
                  existing.options
                },
            )
          } else {
            existing
          }
        }
      } else {
        if (state.rules.size >= PhotoCheckSchemaCodec.MAX_RULES) return
        val newRule =
          PhotoRequirementRule(
            id = "$CUSTOM_RULE_ID_PREFIX${customIdCounter.getAndIncrement()}",
            label = derivedLabel,
            statement = cleanStatement,
            positiveAnchor = posAnchor,
            negativeAnchor = negAnchor,
            enabled = true,
            isCustom = true,
          )
        state.rules + newRule
      }

    val nextSavedRules =
      if (state.draftSaveToLibrary) {
        val savedIdea =
          QuickRequirementIdea(
            label = derivedLabel,
            statement = cleanStatement,
            positiveAnchor = posAnchor,
            negativeAnchor = negAnchor,
          )
        val merged =
          (listOf(savedIdea) +
              state.savedCustomRules.filterNot {
                it.label.equals(derivedLabel, ignoreCase = true) ||
                  it.statement.equals(cleanStatement, ignoreCase = true)
              })
            .take(PhotoCheckSchemaCodec.MAX_SAVED_CUSTOM_RULES)
        customStore.saveRules(merged)
        merged
      } else {
        state.savedCustomRules
      }

    val nextSchema =
      PhotoCheckSchemaCodec.buildMultimodalSchemaJson(
        domainContext = state.domainContext,
        readinessPrompt = state.readinessPrompt,
        readinessRubric = state.readinessRubric,
        rules = updatedRules,
      )
    _uiState.update {
      it.copy(
        rules = updatedRules,
        savedCustomRules = nextSavedRules,
        isRuleEditorVisible = false,
        editingRuleId = null,
        draftPositiveAnchor = null,
        draftNegativeAnchor = null,
        hasUnsavedPackChanges = true,
        lastRequestJson = nextSchema,
        errorMessage = null,
      )
    }
    evaluateIfAuto()
  }

  /** Removes a requirement rule (keeping at least 1 rule) and re-evaluates. */
  fun removeRule(ruleId: String) {
    val state = _uiState.value
    if (state.rules.size <= 1 && !startWithoutUseCase) return
    val updatedRules = state.rules.filterNot { it.id == ruleId }
    val nextSchema =
      PhotoCheckSchemaCodec.buildMultimodalSchemaJson(
        domainContext = state.domainContext,
        readinessPrompt = state.readinessPrompt,
        readinessRubric = state.readinessRubric,
        rules = updatedRules,
      )
    _uiState.update {
      it.copy(
        rules = updatedRules,
        lastRequestJson = nextSchema,
        hasUnsavedPackChanges = true,
        errorMessage = null,
      )
    }
    evaluateIfAuto()
  }

  /**
   * Adds or replaces a requirement written as a Boolean question in the Decision Lab question
   * editor. Blank "true when" / "false when" descriptions fall back to generated anchors.
   */
  fun upsertQuestionRule(
    ruleId: String?,
    statement: String,
    positiveAnchor: String,
    negativeAnchor: String,
    enabled: Boolean? = null,
  ) {
    val state = _uiState.value
    val cleanStatement = statement.trim().take(PhotoCheckSchemaCodec.MAX_STATEMENT_CHARS)
    if (cleanStatement.isEmpty()) return
    val (autoPos, autoNeg) = PhotoCheckSchemaCodec.buildAnchorsForStatement(cleanStatement)
    val pos = positiveAnchor.trim().take(PhotoCheckSchemaCodec.MAX_ANCHOR_CHARS).ifEmpty { autoPos }
    val neg = negativeAnchor.trim().take(PhotoCheckSchemaCodec.MAX_ANCHOR_CHARS).ifEmpty { autoNeg }
    val label = cleanStatement.take(PhotoCheckSchemaCodec.MAX_LABEL_CHARS)
    val existing =
      if (ruleId != null) {
        state.rules.find { it.id == ruleId } ?: return
      } else {
        null
      }
    val updatedRules =
      if (existing != null) {
        val changedAnchors =
          cleanStatement != existing.statement ||
            pos != existing.positiveAnchor ||
            neg != existing.negativeAnchor
        state.rules.map {
          if (it.id == existing.id) {
            it.copy(
              label = label,
              statement = cleanStatement,
              positiveAnchor = pos,
              negativeAnchor = neg,
              enabled = enabled ?: it.enabled,
              // An edited built-in rule shows its new wording instead of the localized label.
              labelResId = if (cleanStatement != existing.statement) 0 else it.labelResId,
              options =
                if (changedAnchors) {
                  listOf(
                    PhotoRuleOption(key = PhotoCheckSchemaCodec.PASS_OPTION_KEY, description = pos),
                    PhotoRuleOption(key = PhotoCheckSchemaCodec.FAIL_OPTION_KEY, description = neg),
                  )
                } else {
                  it.options
                },
            )
          } else {
            it
          }
        }
      } else {
        if (state.rules.size >= PhotoCheckSchemaCodec.MAX_RULES) return
        state.rules +
          PhotoRequirementRule(
            id = "$CUSTOM_RULE_ID_PREFIX${customIdCounter.getAndIncrement()}",
            label = label,
            statement = cleanStatement,
            positiveAnchor = pos,
            negativeAnchor = neg,
            enabled = enabled ?: true,
            isCustom = true,
          )
      }
    val nextSchema =
      PhotoCheckSchemaCodec.buildMultimodalSchemaJson(
        domainContext = state.domainContext,
        readinessPrompt = state.readinessPrompt,
        readinessRubric = state.readinessRubric,
        rules = updatedRules,
      )
    _uiState.update {
      it.copy(
        rules = updatedRules,
        lastRequestJson = nextSchema,
        hasUnsavedPackChanges = true,
        errorMessage = null,
      )
    }
    evaluateIfAuto()
  }

  /** Opens the modal sheet to save the active requirement checklist as a custom preset. */
  fun openSavePackSheet() {
    val state = _uiState.value
    val activePack = state.rulePacks.find { it.id == state.selectedPackId }
    val initialName = if (activePack != null && activePack.isUserSaved) activePack.label else ""
    _uiState.update { it.copy(isSavePackSheetVisible = true, draftPackName = initialName) }
  }

  /** Closes the save custom preset modal sheet without saving. */
  fun dismissSavePackSheet() {
    _uiState.update { it.copy(isSavePackSheetVisible = false) }
  }

  fun updateDraftPackName(name: String) {
    _uiState.update { it.copy(draftPackName = name.take(PhotoCheckSchemaCodec.MAX_LABEL_CHARS)) }
  }

  /** Saves the active requirement checklist as a persistent custom preset on-device. */
  fun saveCurrentPackAsPreset(): Boolean {
    val state = _uiState.value
    val cleanName = state.draftPackName.trim().take(PhotoCheckSchemaCodec.MAX_LABEL_CHARS)
    if (cleanName.isEmpty() || state.rules.isEmpty()) return false

    val currentSaved = state.rulePacks.filter { it.isUserSaved }
    val activePack = state.rulePacks.find { it.id == state.selectedPackId }
    val existingSameName = currentSaved.find { it.label.equals(cleanName, ignoreCase = true) }
    val targetId =
      when {
        activePack != null &&
          activePack.isUserSaved &&
          activePack.label.equals(cleanName, ignoreCase = true) -> activePack.id
        existingSameName != null -> existingSameName.id
        else -> "saved_pack_${clockMs()}_${savedPackCounter.getAndIncrement()}"
      }

    val savedPack =
      PhotoRulePack(
        id = targetId,
        label = cleanName,
        domainContext = state.domainContext,
        readinessPrompt = state.readinessPrompt,
        readinessRubric = state.readinessRubric,
        rules = state.rules,
        defaultSampleId = state.selectedSampleId ?: PhotoCheckRulePacks.SAMPLE_COMPLIANT_1,
        isUserSaved = true,
      )

    val updatedSaved =
      (listOf(savedPack) + currentSaved.filterNot { it.id == targetId }).take(
        PhotoCheckSchemaCodec.MAX_SAVED_PACKS
      )
    customStore.savePacks(updatedSaved)

    _uiState.update {
      it.copy(
        rulePacks = updatedSaved + builtInPacks,
        selectedPackId = savedPack.id,
        isSavePackSheetVisible = false,
        draftPackName = "",
        baselineRequestJson =
          PhotoCheckSchemaCodec.buildMultimodalSchemaJson(
            domainContext = it.domainContext,
            readinessPrompt = it.readinessPrompt,
            readinessRubric = it.readinessRubric,
            rules = it.rules,
          ),
        hasUnsavedPackChanges = false,
        errorMessage = null,
      )
    }
    return true
  }

  /** Deletes a user-saved custom preset and falls back to Passport / ID if active. */
  fun deleteSavedPack(packId: String) {
    val current = _uiState.value
    val remainingSaved = current.rulePacks.filter { it.isUserSaved && it.id != packId }
    if (remainingSaved.size == current.rulePacks.count { it.isUserSaved }) return
    customStore.savePacks(remainingSaved)
    val nextPacks = remainingSaved + builtInPacks
    val wasSelected = current.selectedPackId == packId
    _uiState.update { it.copy(rulePacks = nextPacks) }
    if (wasSelected) {
      val fallback = builtInPacks.firstOrNull() ?: nextPacks.firstOrNull()
      if (fallback != null) {
        selectPack(fallback.id)
      }
    }
  }

  /** Toggles the raw JSON schema & calibrated output inspector bottom sheet. */
  fun setJsonSheetVisible(visible: Boolean) {
    _uiState.update { it.copy(isJsonSheetVisible = visible) }
  }

  private fun evaluateIfAuto() {
    if (autoEvaluate) {
      evaluateCurrentPhoto()
    }
  }

  /**
   * Ensures the active static photo has been evaluated when entering the Photo ID Capture tab. If
   * the initial sample is still loading from assets, marks [pendingInitialEvaluation] so evaluation
   * starts as soon as loading completes.
   */
  fun ensureEvaluated() {
    pendingInitialEvaluation = true
    val state = _uiState.value
    if (
      autoEvaluate &&
        !state.isLiveCameraActive &&
        state.activePhoto != null &&
        !state.isEvaluating &&
        (state.evaluationSummary == null || state.errorMessage != null)
    ) {
      pendingInitialEvaluation = false
      evaluateCurrentPhoto()
    }
  }

  /** Evaluates the active photo against all enabled rules + readiness rubric in 1 forward pass. */
  fun evaluateCurrentPhoto() {
    val snapshot = _uiState.value
    val photo = snapshot.activePhoto ?: return
    val rulesSnapshot = snapshot.rules
    val schemaJson =
      PhotoCheckSchemaCodec.buildMultimodalSchemaJson(
          domainContext = snapshot.domainContext,
          readinessPrompt = snapshot.readinessPrompt,
          readinessRubric = snapshot.readinessRubric,
          rules = rulesSnapshot,
        )
        .let(schemaAugmenter)

    activeEvalJob?.cancel()
    activeEvalJob = viewModelScope.launch {
      _uiState.update {
        it.copy(isEvaluating = true, lastRequestJson = schemaJson, errorMessage = null)
      }
      try {
        val (responseJson, elapsedMs, quality) =
          withContext(ioDispatcher) {
            val staticQuality = frameQualityEvaluator(photo.jpegBytes, null, 0f)
            val startNs = System.nanoTime()
            val raw = runner.evaluateImage(photo.jpegBytes, schemaJson)
            val durationMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            Triple(raw, durationMs, staticQuality)
          }
        val rawSummary = PhotoCheckSchemaCodec.parseComplianceJson(responseJson, rulesSnapshot)
        val summary =
          PhotoCheckSchemaCodec.applyFrameQualityGuard(
            summary = rawSummary,
            rules = rulesSnapshot,
            quality = quality,
            cameraShakeReason = cameraShakeReason,
            blurryFrameReason = blurryFrameReason,
          )
        _uiState.update { current ->
          current.copy(
            isEvaluating = false,
            evalLatencyMs = elapsedMs,
            activeDelegateLabel = runner.activeDelegateLabel,
            evaluationSummary = summary,
            lastResponseJson = JSONObjectPrettyPrinter.prettyPrint(responseJson),
            errorMessage = null,
            evaluatedPhotoId = photo.id,
            evaluatedRequestJson = schemaJson,
            switchNoticeLabel = null,
          )
        }
      } catch (ce: CancellationException) {
        _uiState.update { it.copy(isEvaluating = false) }
        throw ce
      } catch (t: Throwable) {
        Log.w(TAG, "Photo compliance evaluation failed: ${t.message}")
        _uiState.update {
          it.copy(isEvaluating = false, errorMessage = t.message ?: "Photo evaluation failed.")
        }
      }
    }
  }

  /** Cancels active evaluation jobs when leaving composition. */
  fun close() {
    activeSegmentationJob?.cancel()
    activeEvalJob?.cancel()
    if (ownsBackgroundSegmenter) {
      backgroundSegmenter.close()
    }
    _uiState.update { it.copy(isLiveCameraActive = false, isEvaluating = false) }
  }

  override fun onCleared() {
    activeSegmentationJob?.cancel()
    activeEvalJob?.cancel()
    if (ownsBackgroundSegmenter) {
      backgroundSegmenter.close()
    }
  }

  companion object {
    private const val TAG = "AGPhotoCheckVM"
    const val DEFAULT_AUTO_SNAP_REQUIRED_STREAK = 2
    const val DEFAULT_AUTO_SNAP_MIN_RULE_PROBABILITY = 0.50f
    private const val CRISP_FRAME_RETENTION_MS = 1500L
    private const val CUSTOM_RULE_ID_PREFIX = "custom_rule_"
  }
}

private object JSONObjectPrettyPrinter {
  fun prettyPrint(rawJson: String): String {
    return try {
      JSONObject(rawJson).toString(2)
    } catch (_: Exception) {
      rawJson
    }
  }
}
