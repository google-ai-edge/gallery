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

package com.google.ai.edge.gallery.customtasks.decisionlab

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.AltRoute
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.ai.edge.gallery.GalleryAnalytics
import com.google.ai.edge.gallery.GalleryEvent
import com.google.ai.edge.gallery.InferenceMetricsParam
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.common.HardwareUtils
import com.google.ai.edge.gallery.common.logErrorToFirebase
import com.google.ai.edge.gallery.common.metrics.InferenceStatus
import com.google.ai.edge.gallery.customtasks.common.CustomTask
import com.google.ai.edge.gallery.customtasks.common.CustomTaskData
import com.google.ai.edge.gallery.customtasks.photocheck.AndroidAssetPhotoSampleLoader
import com.google.ai.edge.gallery.customtasks.photocheck.MediaPipePhotoBackgroundSegmenter
import com.google.ai.edge.gallery.customtasks.photocheck.PhotoCheckRunner
import com.google.ai.edge.gallery.customtasks.photocheck.PhotoCheckViewModel
import com.google.ai.edge.gallery.customtasks.photocheck.SharedPrefsPhotoCheckCustomStore
import com.google.ai.edge.gallery.data.Accelerator
import com.google.ai.edge.gallery.data.BuiltInTaskId
import com.google.ai.edge.gallery.data.Category
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.RuntimeType
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.di.DefaultDispatcher
import com.google.ai.edge.gallery.ui.common.onboarding.OnboardingViewModel
import com.google.ai.edge.litertlm.Contents
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * AI Edge Gallery showcase task for the Decision API, demonstrating single-pass Boolean, Choice,
 * and Score evaluation with calibrated probabilities.
 *
 * The same demos run on two engines, chosen by the selected model: the ML Kit GenAI Decision API
 * for the AICore decision model ([AiCoreDecisionLabRunner]), and MediaPipe's `DecisionMaker` for
 * downloaded EmbeddingGemma-2 model files ([MediaPipeDecisionLabRunner]).
 *
 * @param defaultDispatcher dispatcher on which the AICore engine is prepared. It is injected rather
 *   than hardcoded so that tests can run that preparation on a test dispatcher.
 */
class DecisionLabTask
@Inject
constructor(
  @ApplicationContext private val context: Context,
  @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
) : CustomTask {

  override val task: Task =
    Task(
      id = BuiltInTaskId.DECISION_LAB,
      label = context.getString(R.string.task_name_decision_lab),
      category = Category.LLM,
      icon = Icons.AutoMirrored.Outlined.AltRoute,
      description = context.getString(R.string.task_desc_decision_lab),
      shortDescription = context.getString(R.string.task_short_desc_decision_lab),
      docUrl = "https://ai.google.dev/edge/mediapipe/solutions/decision/decision_maker",
      sourceCodeUrl =
        "https://github.com/google-ai-edge/gallery/tree/main/Android/src/app/src/main/java/com/google/ai/edge/gallery/customtasks/decisionlab",
      models = mutableListOf(),
      modelNames =
        listOf(
          "EmbeddingGemma-2 TPU",
          "EmbeddingGemma-2 NPU",
          "EmbeddingGemma-2",
          "Gemma 4 E2B (Gemini Nano via AICore)",
        ),
      supportImage = true,
      newFeature = true,
      useThemeColor = true,
    )

  /**
   * Creates the runner for a model that is served by the ML Kit GenAI Decision API.
   *
   * It is a replaceable property only so that tests can supply a runner of their own: the real one
   * connects to AICore, which does not exist off device.
   */
  internal var createAiCoreRunner: suspend (Model) -> DecisionLabRunner = { model ->
    AiCoreDecisionLabRunner.create(context, model)
  }

  /**
   * Creates the runner for a downloaded model file using MediaPipe's `DecisionMaker`.
   *
   * Replaceable only so tests can exercise MediaPipe initialization without native JNI libraries or
   * model files on disk.
   */
  @VisibleForTesting
  internal var createMediaPipeRunner: (Context, Model, Accelerator) -> DecisionLabRunner =
    { runnerContext, model, preferredAccelerator ->
      MediaPipeDecisionLabRunner.create(
        context = runnerContext,
        modelPath = model.getPath(runnerContext),
        preferredAccelerator = preferredAccelerator,
      )
    }

  /**
   * Monotonic clock used to measure initialization duration for `model_initialize` telemetry.
   *
   * Replaceable only so tests can verify deterministic durations without waiting on the wall clock.
   */
  @VisibleForTesting internal var timeSource: TimeSource = TimeSource.Monotonic

  override fun initializeModelFn(
    context: Context,
    coroutineScope: CoroutineScope,
    model: Model,
    systemInstruction: Contents?,
    onDone: (String) -> Unit,
  ) {
    // A clean-up requested from here on targets the engine created below, so forget older
    // requests and release the previous engine before creating a new one.
    model.cleanUpAfterInit = false
    closeCurrentInstance(model)
    val initStartMark = timeSource.markNow()
    if (model.usesAiCoreDecisionApi) {
      // Preparing the ML Kit Decision API suspends (AICore status check, download and warm-up),
      // so it runs in a coroutine instead of blocking this thread like the MediaPipe engine
      // creation below. If the scope is cancelled the runner is never published and
      // AiCoreDecisionLabRunner.create closes its client.
      coroutineScope.launch(defaultDispatcher) {
        try {
          publishRunner(
            model = model,
            runner = createAiCoreRunner(model),
            initDuration = initStartMark.elapsedNow(),
            onDone = onDone,
          )
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          reportInitializationFailure(
            model = model,
            error = e,
            accelerator = AiCoreDecisionLabRunner.AICORE_DELEGATE_LABEL,
            initDuration = initStartMark.elapsedNow(),
            onDone = onDone,
          )
        }
      }
      return
    }
    var preferredAccelerator: Accelerator? = null
    try {
      val resolvedAccelerator = resolvePreferredAccelerator(model)
      preferredAccelerator = resolvedAccelerator
      val runner = createMediaPipeRunner(context, model, resolvedAccelerator)
      publishRunner(
        model = model,
        runner = runner,
        initDuration = initStartMark.elapsedNow(),
        onDone = onDone,
      )
    } catch (e: Throwable) {
      reportInitializationFailure(
        model = model,
        error = e,
        accelerator = preferredAccelerator?.label.orEmpty(),
        initDuration = initStartMark.elapsedNow(),
        onDone = onDone,
      )
    }
  }

  /**
   * Detaches and closes the engine that [model] currently holds, before a new one is created.
   *
   * A model without an engine is left untouched. Clearing its instance would also reset its status
   * from "initializing" to idle, and the model manager relies on that status while the AICore
   * engine is being prepared: to ask for a clean-up once the preparation is done, and to not start
   * a second preparation next to the first one.
   */
  private fun closeCurrentInstance(model: Model) {
    val existing = model.instance ?: return
    model.instance = null
    if (existing is AutoCloseable) {
      runCatching { existing.close() }
    }
  }

  /**
   * Hands a freshly created [runner] to [model], emits `model_initialize` telemetry, and reports
   * success through [onDone].
   *
   * If a clean-up was requested while the runner was being created, the runner is closed instead
   * without emitting `model_initialize` telemetry and the model is left without an instance, which
   * the model manager reads as "not initialized".
   */
  private fun publishRunner(
    model: Model,
    runner: DecisionLabRunner,
    initDuration: Duration,
    onDone: (String) -> Unit,
  ) {
    if (model.cleanUpAfterInit) {
      model.cleanUpAfterInit = false
      runCatching { runner.close() }
      model.instance = null
      onDone("")
      return
    }
    model.instance = runner
    logModelInitialize(
      model = model,
      accelerator = runner.activeDelegateLabel,
      status = InferenceStatus.Code.SUCCESS,
      initDuration = initDuration,
    )
    onDone("")
  }

  /** Logs a failed engine initialization and reports its message through [onDone]. */
  private fun reportInitializationFailure(
    model: Model,
    error: Throwable,
    accelerator: String,
    initDuration: Duration,
    onDone: (String) -> Unit,
  ) {
    val cleanUpRequested = model.cleanUpAfterInit
    model.cleanUpAfterInit = false
    Log.e(TAG, "Failed to initialize Decision Lab engine", error)
    logErrorToFirebase(GalleryEvent.GENERATE_ACTION, "decisionlab_model_init_error", error.message)
    if (!cleanUpRequested) {
      logModelInitialize(
        model = model,
        accelerator = accelerator,
        status = InferenceStatus.Code.ERROR,
        initDuration = initDuration,
      )
    }
    onDone(error.message ?: "Failed to initialize Decision API engine")
  }

  /**
   * Emits a `model_initialize` Firebase Analytics event and matching `Analytics:` debug log for
   * Decision Lab engine initialization, reusing [GalleryEvent.MODEL_INITIALIZE],
   * [InferenceMetricsParam] keys, and [InferenceStatus.Code] values.
   */
  private fun logModelInitialize(
    model: Model,
    accelerator: String,
    status: InferenceStatus.Code,
    initDuration: Duration,
  ) {
    val initDurationMs = initDuration.inWholeMilliseconds
    val modelVersion = model.downloadInfo.version
    val stringParams =
      buildMap<String, String> {
        put(InferenceMetricsParam.CAPABILITY_NAME.key, BuiltInTaskId.DECISION_LAB)
        put(InferenceMetricsParam.MODEL_ID.key, model.name)
        if (modelVersion.isNotEmpty()) {
          put(InferenceMetricsParam.MODEL_VERSION.key, modelVersion)
        }
        if (accelerator.isNotEmpty()) {
          put(InferenceMetricsParam.ACCELERATOR.key, accelerator)
        }
        put(InferenceMetricsParam.STATUS.key, status.name)
      }
    val params =
      Bundle().apply {
        for ((key, value) in stringParams) {
          putString(key, value)
        }
        putLong(InferenceMetricsParam.INIT_DURATION_MS.key, initDurationMs)
      }
    val logParams =
      (stringParams.entries.map { (key, value) -> "$key=$value" } +
          "${InferenceMetricsParam.INIT_DURATION_MS.key}=$initDurationMs")
        .joinToString(", ")
    Log.d(TAG, "Analytics: ${GalleryEvent.MODEL_INITIALIZE.id}, $logParams")
    try {
      GalleryAnalytics.logGalleryEvent(GalleryEvent.MODEL_INITIALIZE.id, params)
    } catch (e: Exception) {
      Log.w(TAG, "Failed to log model initialization to Firebase Analytics", e)
    }
  }

  override fun cleanUpModelFn(
    context: Context,
    coroutineScope: CoroutineScope,
    model: Model,
    onDone: () -> Unit,
  ) {
    model.cleanUpAfterInit = false
    val instance = model.instance
    model.instance = null
    onDone()
    if (instance is AutoCloseable) {
      try {
        instance.close()
      } catch (e: Exception) {
        Log.w(TAG, "Error closing DecisionLabRunner: ${e.message}")
      }
    }
  }

  @Composable
  override fun MainScreen(data: Any) {
    val customData = data as CustomTaskData
    val modelManagerState by customData.modelManagerViewModel.uiState.collectAsStateWithLifecycle()
    val selectedModel =
      task.models.find { it.name == modelManagerState.selectedModel.name }
        ?: task.models.firstOrNull()
        ?: modelManagerState.selectedModel

    val initStatus by selectedModel.initStatusFlow.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    var isLifecycleResumed by
      remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
      }
    DisposableEffect(lifecycleOwner) {
      val observer = LifecycleEventObserver { _, _ ->
        isLifecycleResumed =
          lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
      }
      lifecycleOwner.lifecycle.addObserver(observer)
      onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(selectedModel, initStatus, isLifecycleResumed) {
      if (!isLifecycleResumed) return@LaunchedEffect
      selectedModel.cleanUpAfterInit = false
      val activeRunner = (selectedModel.instance as? DecisionLabRunner)?.takeIf { !it.isClosed }
      when {
        initStatus is Model.InitializationStatus.Idle -> {
          customData.modelManagerViewModel.initializeModel(
            context,
            task = task,
            model = selectedModel,
          )
        }
        initStatus is Model.InitializationStatus.Initialized && activeRunner == null -> {
          customData.modelManagerViewModel.initializeModel(
            context,
            task = task,
            model = selectedModel,
            force = true,
          )
        }
      }
    }

    if (initStatus is Model.InitializationStatus.Failed) {
      Box(modifier = Modifier.fillMaxSize().padding(bottom = customData.bottomPadding))
      return
    }

    // AICore chooses its own hardware, so an ML Kit model has no accelerator setting to show.
    val preferredDelegateLabel =
      if (selectedModel.usesAiCoreDecisionApi) {
        AiCoreDecisionLabRunner.AICORE_DELEGATE_LABEL
      } else {
        resolvePreferredAccelerator(selectedModel).label
      }
    val deferredRunner =
      remember(selectedModel, preferredDelegateLabel) {
        DeferredDecisionLabRunner(
          model = selectedModel,
          preferredDelegateLabel = preferredDelegateLabel,
        )
      }
    val viewModel = remember(deferredRunner) { DecisionLabViewModel(runner = deferredRunner) }
    // Photo ID Check and AI Dino Run share the same DecisionMaker instance.
    val sampleLoader = remember(context) { AndroidAssetPhotoSampleLoader(context) }
    val photoStore = remember(context) { SharedPrefsPhotoCheckCustomStore(context) }
    val backgroundSegmenter = remember(context) { MediaPipePhotoBackgroundSegmenter(context) }
    val photoViewModel =
      remember(deferredRunner, sampleLoader, photoStore, backgroundSegmenter) {
        PhotoCheckViewModel(
          runner = deferredRunner,
          sampleLoader = sampleLoader,
          customStore = photoStore,
          autoEvaluate = true,
          evaluateInitialPhotoOnInit = false,
          startWithoutUseCase = false,
          preloadDefaultSample = false,
          cameraShakeReason = context.getString(R.string.photocheck_reason_camera_shake),
          blurryFrameReason = context.getString(R.string.photocheck_reason_blurry_frame),
          backgroundSegmenter = backgroundSegmenter,
          ownsBackgroundSegmenter = false,
        )
      }
    val photoQuestionState =
      rememberSaveable(saver = PhotoQuestionState.Saver) { PhotoQuestionState() }
    val onboardingViewModel: OnboardingViewModel = hiltViewModel()
    DisposableEffect(backgroundSegmenter) { onDispose { backgroundSegmenter.close() } }
    DisposableEffect(deferredRunner, viewModel, photoViewModel) {
      onDispose {
        deferredRunner.close()
        viewModel.close()
        photoViewModel.close()
      }
    }
    val isInitializing =
      initStatus is Model.InitializationStatus.Idle ||
        initStatus is Model.InitializationStatus.Initializing
    DecisionLabScreen(
      viewModel = viewModel,
      photoViewModel = photoViewModel,
      runner = deferredRunner,
      bottomPadding = customData.bottomPadding,
      modelSupportsImage = selectedModel.supportsImageDecisions,
      isInitializing = isInitializing,
      photoQuestionState = photoQuestionState,
      onboardingViewModel = onboardingViewModel,
    )
  }

  private fun resolvePreferredAccelerator(model: Model): Accelerator {
    val configured =
      Accelerator.fromLabel(model.configValues[ConfigKeys.ACCELERATOR.label]?.toString().orEmpty())
    if (configured != null) return configured
    val accelerator = model.backendSpec.defaultAccelerator
    return if (accelerator == Accelerator.GPU && HardwareUtils.isOldMaliGpu()) {
      Accelerator.CPU
    } else {
      accelerator ?: Accelerator.GPU
    }
  }

  companion object {
    private const val TAG = "AGDecisionLabTask"
    const val EMBEDDING_GEMMA_2_MODEL_NAME = "EmbeddingGemma-2"
  }
}

/**
 * Whether this model runs on the ML Kit GenAI Decision API (AICore) rather than on a downloaded
 * model file with MediaPipe's `DecisionMaker`.
 */
private val Model.usesAiCoreDecisionApi: Boolean
  get() = backendSpec.runtimeType == RuntimeType.AICORE

/**
 * Whether this model can decide on images, which the Photo ID Check and the vision mode of AI Dino
 * Run need.
 *
 * Image decisions need a multimodal decision model: EmbeddingGemma 2 on MediaPipe, or the AICore
 * decision model, whose ML Kit API accepts image states.
 */
internal val Model.supportsImageDecisions: Boolean
  get() = name.startsWith(DecisionLabTask.EMBEDDING_GEMMA_2_MODEL_NAME) || usesAiCoreDecisionApi

/**
 * Non-blocking [DecisionLabRunner] & [PhotoCheckRunner] adapter that allows the Decision Lab UI to
 * render immediately while [DecisionMaker] initializes and prewarms on a background thread.
 */
internal class DeferredDecisionLabRunner(
  private val model: Model = Model(name = DecisionLabTask.EMBEDDING_GEMMA_2_MODEL_NAME),
  private val preferredDelegateLabel: String = "GPU",
) : DecisionLabRunner, PhotoCheckRunner, DecisionRequestRewriter {

  private val closedFlow = MutableStateFlow(false)

  override val activeDelegateLabel: String
    get() =
      (model.instance as? DecisionLabRunner)?.takeIf { !it.isClosed }?.activeDelegateLabel
        ?: preferredDelegateLabel

  override val isClosed: Boolean
    get() = closedFlow.value

  /**
   * Asks the engine of [model] how it sends [schemaJson]. While the engine is still being created
   * nothing has been sent yet, so the schema itself is returned.
   */
  override fun requestJsonFor(schemaJson: String): String =
    DecisionRequestRewriter.requestJsonAsSent(model.instance, schemaJson)

  private suspend fun awaitRunner(): DecisionLabRunner {
    if (closedFlow.value) {
      throw CancellationException("Decision Lab runner is closed.")
    }
    val immediate = (model.instance as? DecisionLabRunner)?.takeIf { !it.isClosed }
    if (immediate != null) return immediate
    combine(model.initStatusFlow, closedFlow) { status, isClosed -> status to isClosed }
      .first { (status, isClosed) ->
        isClosed ||
          (status is Model.InitializationStatus.Initialized &&
            (model.instance as? DecisionLabRunner)?.isClosed == false) ||
          status is Model.InitializationStatus.Failed
      }
    if (closedFlow.value) {
      throw CancellationException("Decision Lab runner is closed.")
    }
    return (model.instance as? DecisionLabRunner)?.takeIf { !it.isClosed }
      ?: throw IllegalStateException("Decision API engine failed to initialize.")
  }

  override suspend fun prewarm(schemaJson: String) {
    awaitRunner().prewarm(schemaJson)
  }

  override suspend fun evaluate(inputText: String, schemaJson: String): String {
    return awaitRunner().evaluate(inputText, schemaJson)
  }

  override suspend fun evaluateImage(jpegBytes: ByteArray, schemaJson: String): String {
    val resolved = awaitRunner()
    val photoRunner =
      resolved as? PhotoCheckRunner
        ?: throw IllegalStateException(
          "Selected model does not support multimodal image decisions."
        )
    return photoRunner.evaluateImage(jpegBytes, schemaJson)
  }

  override fun close() {
    closedFlow.value = true
  }
}
