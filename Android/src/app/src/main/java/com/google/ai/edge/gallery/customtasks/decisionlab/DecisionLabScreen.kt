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

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.FastForward
import androidx.compose.material.icons.outlined.Forest
import androidx.compose.material.icons.outlined.Park
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.customtasks.photocheck.JsonSheetHeader
import com.google.ai.edge.gallery.customtasks.photocheck.PhotoCheckRunner
import com.google.ai.edge.gallery.customtasks.photocheck.PhotoCheckViewModel
import com.google.ai.edge.gallery.ui.common.onboarding.OnboardingViewModel
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Top-level experience tab inside Decision Lab. */
enum class DecisionLabExperienceTab {
  DINO_GAME,
  PHOTO_ID_CHECK,
}

/**
 * Top-level Decision Lab screen presenting AI Dino Run and Photo Check, powered by the shared
 * on-device Decision API runner (MediaPipe `DecisionMaker` or ML Kit GenAI / AICore).
 */
@Composable
fun DecisionLabScreen(
  viewModel: DecisionLabViewModel,
  bottomPadding: Dp,
  modifier: Modifier = Modifier,
  photoViewModel: PhotoCheckViewModel? = null,
  runner: DecisionLabRunner? = null,
  modelSupportsImage: Boolean = true,
  isInitializing: Boolean = false,
  photoQuestionState: PhotoQuestionState? = null,
  onboardingViewModel: OnboardingViewModel? = null,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val effectiveDelegateLabel =
    uiState.activeDelegateLabel.ifBlank { runner?.activeDelegateLabel.orEmpty() }
  val effectivePhotoQuestionState =
    photoQuestionState
      ?: rememberSaveable(saver = PhotoQuestionState.Saver) { PhotoQuestionState() }
  // Bind schemaAugmenter to DecisionLabScreen lifetime so in-flight photo loads or background
  // segmentation completing after switching to AI Dino Run still include Choice / Score questions.
  DisposableEffect(photoViewModel, effectivePhotoQuestionState) {
    if (photoViewModel != null) {
      photoViewModel.schemaAugmenter = { base ->
        mergePhotoQuestionsIntoSchema(
          base,
          effectivePhotoQuestionState.questions.filter { it.enabled },
        )
      }
    }
    onDispose { photoViewModel?.schemaAugmenter = { it } }
  }
  var selectedTab by rememberSaveable { mutableStateOf(DecisionLabExperienceTab.DINO_GAME) }
  var showDinoJsonSheet by rememberSaveable { mutableStateOf(false) }
  var showSentPhotoRequestSheet by rememberSaveable { mutableStateOf(false) }

  // One-time rich tooltip (scrim + cutout) introducing the two tabs on first open.
  val tabTooltipSeenFlow =
    remember(onboardingViewModel) {
      onboardingViewModel?.isVisitedFlow(DECISION_LAB_TAB_TOOLTIP_FEATURE_ID)
    }
  val isTabTooltipSeen =
    if (tabTooltipSeenFlow != null) {
      tabTooltipSeenFlow.collectAsStateWithLifecycle(initialValue = true).value
    } else {
      true
    }
  var tabSwitcherBounds by remember { mutableStateOf<Rect?>(null) }
  var showTabTooltip by remember { mutableStateOf(false) }
  val hasTabSwitcherBounds = tabSwitcherBounds != null
  LaunchedEffect(isTabTooltipSeen, hasTabSwitcherBounds) {
    showTabTooltip = false
    if (!isTabTooltipSeen && hasTabSwitcherBounds) {
      delay(TAB_TOOLTIP_START_DELAY_MS)
      showTabTooltip = true
    }
  }

  // One-time "Tap the track to drop obstacles" hint in AI Dino Run.
  val tapHintSeenFlow =
    remember(onboardingViewModel) {
      onboardingViewModel?.isVisitedFlow(DINO_TAP_TRACK_HINT_FEATURE_ID)
    }
  val isTapHintSeen =
    if (tapHintSeenFlow != null) {
      tapHintSeenFlow.collectAsStateWithLifecycle(initialValue = true).value
    } else {
      true
    }

  val showsPhoto = selectedTab == DecisionLabExperienceTab.PHOTO_ID_CHECK && photoViewModel != null
  LaunchedEffect(showsPhoto, isInitializing, photoViewModel) {
    if (showsPhoto) {
      photoViewModel.ensureEvaluated()
    }
  }

  val tabs: List<Pair<DecisionLabExperienceTab, String>> =
    listOf(
      DecisionLabExperienceTab.DINO_GAME to stringResource(R.string.decision_lab_tab_dino_run),
      DecisionLabExperienceTab.PHOTO_ID_CHECK to
        stringResource(R.string.decision_lab_tab_photo_check),
    )

  // The tabs are the first item of each tab's scrolling content, at the same position in both.
  val contentHeader: @Composable () -> Unit = {
    Box(modifier = Modifier.fullBleedHorizontal(16.dp)) {
      DecisionLabExperienceTabBar(
        tabs = tabs,
        selectedTab = selectedTab,
        onSelectTab = { tab ->
          if (tab != selectedTab) {
            photoViewModel?.setLiveCameraActive(false)
            photoViewModel?.setJsonSheetVisible(false)
            // Each JSON sheet belongs to one experience, so a sheet left open must not stay on top
            // of the other experience or reopen when returning.
            showDinoJsonSheet = false
            showSentPhotoRequestSheet = false
          }
          selectedTab = tab
        },
        onSwitcherBoundsChanged = { tabSwitcherBounds = it },
      )
    }
  }

  Column(modifier = modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
    val contentModifier = Modifier.weight(1f)
    if (showsPhoto) {
      PhotoCheckCurrentHost(
        photoViewModel = photoViewModel,
        photoQuestionState = effectivePhotoQuestionState,
        bottomPadding = bottomPadding,
        onOpenJson = {
          // Photo Check has its own JSON sheet for raw schemas. When the active engine rewrites the
          // request (e.g. AICore VQA rewording) or un-evaluated extra questions augment it, open
          // the Decision Lab sheet so the inspected JSON matches what is sent to the model.
          val rawSchema = photoViewModel.uiState.value.lastRequestJson
          val augmentedSchema = photoViewModel.schemaAugmenter(rawSchema)
          if (DecisionRequestRewriter.requestJsonAsSent(runner, augmentedSchema) != rawSchema) {
            showSentPhotoRequestSheet = true
          } else {
            photoViewModel.setJsonSheetVisible(true)
          }
        },
        header = contentHeader,
        modifier = contentModifier,
      )
    } else {
      DinoGameScreen(
        textRunner = runner,
        visionRunner = runner as? PhotoCheckRunner,
        modelSupportsVision = modelSupportsImage,
        activeDelegateLabel = effectiveDelegateLabel,
        bottomPadding = bottomPadding,
        viewModel = viewModel,
        isInitializing = isInitializing,
        externalShowJsonSheet = showDinoJsonSheet,
        onOpenExternalJsonSheet = { showDinoJsonSheet = true },
        onDismissExternalJsonSheet = { showDinoJsonSheet = false },
        isTapHintSeen = isTapHintSeen,
        onTapHintSeen = { onboardingViewModel?.markVisited(DINO_TAP_TRACK_HINT_FEATURE_ID) },
        header = contentHeader,
        modifier = contentModifier,
      )
    }
  }

  if (showSentPhotoRequestSheet && photoViewModel != null) {
    // Follow Photo Check state while open so newly evaluated photos update the sheet live.
    val photoState by photoViewModel.uiState.collectAsStateWithLifecycle()
    val extraQuestions = effectivePhotoQuestionState.questions
    val sentRequestJson =
      remember(runner, photoState.lastRequestJson, extraQuestions) {
        val augmented = photoViewModel.schemaAugmenter(photoState.lastRequestJson)
        DecisionRequestRewriter.requestJsonAsSent(runner, augmented)
      }
    DecisionJsonBottomSheet(
      title = stringResource(R.string.photocheck_json_sheet_title),
      requestJson = sentRequestJson,
      responseJson = photoState.lastResponseJson,
      onDismiss = { showSentPhotoRequestSheet = false },
    )
  }

  val tooltipAnchor = tabSwitcherBounds
  if (showTabTooltip && tooltipAnchor != null) {
    DecisionLabTabSpotlightTooltip(
      anchorBounds = tooltipAnchor,
      title = stringResource(R.string.decision_lab_tab_tooltip_title),
      body = stringResource(R.string.decision_lab_tab_tooltip_body_photo_check),
      onDismiss = {
        showTabTooltip = false
        onboardingViewModel?.markVisited(DECISION_LAB_TAB_TOOLTIP_FEATURE_ID)
      },
    )
  }
}

/**
 * Stateless entry point used by [DecisionLabScreenshotTest] to capture the Decision Lab top
 * experience switcher and AI Dino Run experience in light and dark themes.
 */
@Composable
fun DecisionLabContent(
  uiState: DecisionLabUiState,
  modifier: Modifier = Modifier,
  bottomPadding: Dp = 0.dp,
) {
  val initialPlayMode =
    if (uiState.isQuestionsExpanded) {
      DinoPlayMode.SIDE_BY_SIDE
    } else {
      DinoPlayMode.TAP_OBSTACLES
    }
  val initialModality =
    if (uiState.selectedPresetId.isEmpty()) {
      DinoStateModality.VISION
    } else {
      DinoStateModality.TEXT
    }

  Column(modifier = modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
    DecisionLabExperienceTabBar(
      tabs =
        listOf(
          DecisionLabExperienceTab.DINO_GAME to stringResource(R.string.decision_lab_tab_dino_run),
          DecisionLabExperienceTab.PHOTO_ID_CHECK to
            stringResource(R.string.decision_lab_tab_photo_check),
        ),
      selectedTab = DecisionLabExperienceTab.DINO_GAME,
      onSelectTab = {},
    )
    DinoGameScreen(
      textRunner = null,
      visionRunner = null,
      modelSupportsVision = true,
      activeDelegateLabel = uiState.activeDelegateLabel,
      bottomPadding = bottomPadding,
      initialPlayMode = initialPlayMode,
      initialModality = initialModality,
      isStaticPreview = true,
      modifier = Modifier.weight(1f),
    )
  }
}

@Composable
internal fun DecisionLabExperienceTabBar(
  tabs: List<Pair<DecisionLabExperienceTab, String>>,
  selectedTab: DecisionLabExperienceTab,
  onSelectTab: (DecisionLabExperienceTab) -> Unit,
  modifier: Modifier = Modifier,
  onSwitcherBoundsChanged: ((Rect) -> Unit)? = null,
) {
  // Sliding pill switcher as the experience tabs, directly on the page background.
  Column(modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
    DecisionLabPillSwitcher(
      labels = tabs.map { it.second },
      selectedIndex = tabs.indexOfFirst { it.first == selectedTab }.coerceAtLeast(0),
      onSelect = { index -> onSelectTab(tabs[index].first) },
      testTags = tabs.map { "decision_lab_tab_${it.first.name.lowercase(Locale.ROOT)}" },
      modifier =
        if (onSwitcherBoundsChanged != null) {
          Modifier.onGloballyPositioned { coordinates ->
            onSwitcherBoundsChanged(coordinates.boundsInWindow())
          }
        } else {
          Modifier
        },
    )
  }
}

@Composable
internal fun DinoGameScreen(
  textRunner: DecisionLabRunner?,
  visionRunner: PhotoCheckRunner?,
  modelSupportsVision: Boolean,
  activeDelegateLabel: String,
  bottomPadding: Dp,
  modifier: Modifier = Modifier,
  viewModel: DecisionLabViewModel? = null,
  initialPlayMode: DinoPlayMode = DinoPlayMode.TAP_OBSTACLES,
  initialModality: DinoStateModality = DinoStateModality.TEXT,
  isStaticPreview: Boolean = false,
  isInitializing: Boolean = false,
  externalShowJsonSheet: Boolean = false,
  onOpenExternalJsonSheet: (() -> Unit)? = null,
  onDismissExternalJsonSheet: () -> Unit = {},
  isTapHintSeen: Boolean = true,
  onTapHintSeen: () -> Unit = {},
  header: (@Composable () -> Unit)? = null,
) {
  val lifecycleOwner = LocalLifecycleOwner.current
  var isLifecycleActive by
    remember(lifecycleOwner, isStaticPreview) {
      mutableStateOf(
        isStaticPreview || lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
      )
    }
  if (!isStaticPreview) {
    DisposableEffect(lifecycleOwner) {
      val observer = LifecycleEventObserver { _, event ->
        isLifecycleActive = event.targetState.isAtLeast(Lifecycle.State.RESUMED)
      }
      lifecycleOwner.lifecycle.addObserver(observer)
      onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
  }
  var playMode by rememberSaveable { mutableStateOf(initialPlayMode) }
  var modality by rememberSaveable { mutableStateOf(initialModality) }
  // The game never autoplays: it idles on the static first frame until the user taps Play.
  var isRunning by rememberSaveable { mutableStateOf(false) }
  var hasStarted by rememberSaveable { mutableStateOf(false) }
  val hasLiveRunner = textRunner != null || visionRunner != null
  val expectsModelWarmup =
    !isStaticPreview && (isInitializing || hasLiveRunner || viewModel != null)
  var isPrewarmingDino by remember { mutableStateOf(expectsModelWarmup) }
  var isDinoWarmupComplete by remember { mutableStateOf(!expectsModelWarmup) }
  var warmupProgress by remember { mutableFloatStateOf(if (isStaticPreview) 1f else 0.15f) }
  val isModelLoadingOrPrewarming =
    !isStaticPreview && (isInitializing || isPrewarmingDino || !isDinoWarmupComplete)
  val isGameActive = isRunning && isLifecycleActive && !isModelLoadingOrPrewarming

  val obstacles = remember {
    mutableStateListOf<DinoObstacleInstance>().apply {
      addAll(initialDinoObstacles(isStaticPreview = isStaticPreview, startId = 1L))
    }
  }
  var nextObstacleId by remember { mutableLongStateOf(4L) }
  var autoSpawnCooldown by remember { mutableFloatStateOf(1.1f) }
  var distanceAccumAi by remember { mutableFloatStateOf(0f) }
  var distanceAccumPlayer by remember { mutableFloatStateOf(0f) }

  var aiTrack by remember {
    mutableStateOf(
      if (isStaticPreview) {
        DinoRunnerTrackState(
          dinoY = 0f,
          velocityY = 0f,
          isSprinting = true,
          score = 42,
          bestScore = 128,
          clearedCount = 2,
          hitCount = 0,
        )
      } else {
        DinoRunnerTrackState()
      }
    )
  }
  var playerTrack by remember {
    mutableStateOf(
      if (isStaticPreview) {
        DinoRunnerTrackState(
          dinoY = 0f,
          score = 38,
          bestScore = 110,
          clearedCount = 2,
          hitCount = 0,
        )
      } else {
        DinoRunnerTrackState()
      }
    )
  }

  var aiAction by remember {
    mutableStateOf(if (isStaticPreview) DinoAction.SPRINT else DinoAction.WAIT)
  }
  var activeDisplayAction by remember {
    mutableStateOf(if (isStaticPreview) DinoAction.SPRINT else DinoAction.WAIT)
  }
  var evalLatencyMs by remember { mutableLongStateOf(if (isStaticPreview) 14L else 0L) }
  var currentSceneState by remember { mutableStateOf(DinoSceneState.NEAR_CACTUS) }
  var currentPromptText by remember {
    mutableStateOf(describeDinoSceneText(DinoSceneState.NEAR_CACTUS, DinoObstacleKind.LARGE_CACTUS))
  }
  val actionProbabilities = remember {
    mutableStateMapOf(
      DinoAction.JUMP to 0.96f,
      DinoAction.WAIT to 0.02f,
      DinoAction.SPRINT to 0.01f,
      DinoAction.DUCK to 0.01f,
    )
  }
  var lastRequestJson by
    remember(textRunner, visionRunner, initialModality) {
      val initialSchema =
        if (initialModality == DinoStateModality.VISION) {
          DINO_VISION_SCHEMA_JSON
        } else {
          DINO_TEXT_SCHEMA_JSON
        }
      mutableStateOf(
        DecisionRequestRewriter.requestJsonAsSent(textRunner ?: visionRunner, initialSchema)
      )
    }
  var lastResponseJson by remember {
    mutableStateOf(
      """{"results":{"dino_action":{"type":"choice","selected_key":"jump","confidence":0.96,"probabilities":{"jump":0.96,"wait":0.02,"sprint":0.01,"duck":0.01}}}}"""
    )
  }
  var showJsonSheet by rememberSaveable { mutableStateOf(false) }

  // Lazily synthesized 768x192 TGA scene frames only when Vision modality is active.
  val visionSceneCache = remember { HashMap<DinoSceneState, ByteArray>() }

  fun spawnObstacle(kind: DinoObstacleKind, customX: Float? = null) {
    val spawnX =
      computeDinoObstacleSpawnX(obstacles = obstacles, kind = kind, customX = customX) ?: return
    obstacles.add(
      DinoObstacleInstance(
        id = nextObstacleId++,
        kind = kind,
        x = spawnX,
        spawnAge = if (isGameActive) 0f else 1f,
      )
    )
  }

  fun resetGame() {
    val fresh = initialDinoObstacles(isStaticPreview = false, startId = nextObstacleId)
    nextObstacleId += fresh.size
    obstacles.clear()
    obstacles.addAll(fresh)
    aiTrack = DinoRunnerTrackState()
    playerTrack = DinoRunnerTrackState()
    distanceAccumAi = 0f
    distanceAccumPlayer = 0f
    autoSpawnCooldown = 0.72f
  }

  // One-time "Tap the track to drop obstacles" hint after the first Play in Tap mode; dismissed by
  // the first obstacle tap or after a few seconds.
  var showTapHint by remember { mutableStateOf(false) }
  LaunchedEffect(hasStarted, playMode, isTapHintSeen) {
    if (hasStarted && playMode == DinoPlayMode.TAP_OBSTACLES && !isTapHintSeen) {
      showTapHint = true
      delay(TAP_HINT_AUTO_DISMISS_MS)
      showTapHint = false
      onTapHintSeen()
    } else {
      showTapHint = false
    }
  }
  fun dismissTapHint() {
    if (showTapHint) {
      showTapHint = false
      onTapHintSeen()
    }
  }

  // Switching play mode resets to the idle Play state instead of auto-starting the new mode.
  fun selectPlayMode(mode: DinoPlayMode) {
    if (playMode != mode) {
      playMode = mode
      resetGame()
      isRunning = false
      hasStarted = false
    }
  }

  // 60 FPS physics loop delegated to DinoRunnerEngine.
  LaunchedEffect(isGameActive, playMode, isStaticPreview) {
    if (isStaticPreview || !isGameActive) return@LaunchedEffect
    var lastFrameNanos = withFrameNanos { it }
    while (isActive && isGameActive) {
      val nowNanos = withFrameNanos { it }
      val dt = ((nowNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
      lastFrameNanos = nowNanos

      val frameUpdate =
        stepDinoSimulationFrame(
          dt = dt,
          playMode = playMode,
          obstacles = obstacles,
          nextObstacleId = nextObstacleId,
          autoSpawnCooldown = autoSpawnCooldown,
          aiTrack = aiTrack,
          playerTrack = playerTrack,
          distanceAccumAi = distanceAccumAi,
          distanceAccumPlayer = distanceAccumPlayer,
          aiAction = aiAction,
          hasActiveModelRunner = textRunner != null || visionRunner != null,
        )
      obstacles.clear()
      obstacles.addAll(frameUpdate.obstacles)
      nextObstacleId = frameUpdate.nextObstacleId
      autoSpawnCooldown = frameUpdate.autoSpawnCooldown
      aiTrack = frameUpdate.aiTrack
      playerTrack = frameUpdate.playerTrack
      distanceAccumAi = frameUpdate.distanceAccumAi
      distanceAccumPlayer = frameUpdate.distanceAccumPlayer
      currentSceneState = frameUpdate.currentSceneState
      currentPromptText = frameUpdate.currentPromptText
      activeDisplayAction = frameUpdate.activeDisplayAction
    }
  }

  // Asynchronous Decision API pre-warming + evaluation loop.
  LaunchedEffect(
    isLifecycleActive,
    modality,
    textRunner,
    visionRunner,
    viewModel,
    isStaticPreview,
    isInitializing,
  ) {
    if (isStaticPreview || !isLifecycleActive) return@LaunchedEffect
    if (isInitializing || (!hasLiveRunner && viewModel != null)) {
      isPrewarmingDino = true
      isDinoWarmupComplete = false
      warmupProgress = 0.22f
      return@LaunchedEffect
    }
    suspend fun evaluateCurrentDinoSceneOnce() {
      val sceneSnapshot = currentSceneState
      val promptSnapshot = currentPromptText
      val obstaclesSnapshot = obstacles.toList()
      val trackSnapshot = aiTrack
      val startMs = System.currentTimeMillis()
      val schemaJson =
        if (modality == DinoStateModality.VISION) {
          DINO_VISION_SCHEMA_JSON
        } else {
          DINO_TEXT_SCHEMA_JSON
        }
      // Show the request as the active engine sends it: MediaPipe sends the schema itself, while
      // AICore gets a reworded vision question.
      lastRequestJson =
        DecisionRequestRewriter.requestJsonAsSent(textRunner ?: visionRunner, schemaJson)
      val rawResponse =
        when {
          viewModel != null -> {
            viewModel.evaluateDinoStep(
              modality = modality,
              sceneSnapshot = sceneSnapshot,
              promptSnapshot = promptSnapshot,
              obstaclesSnapshot = obstaclesSnapshot,
              trackSnapshot = trackSnapshot,
              textRunner = textRunner,
              visionRunner = visionRunner,
            )
          }
          modality == DinoStateModality.VISION && visionRunner != null -> {
            withContext(Dispatchers.Default) {
              val tgaBytes =
                renderVisionSceneTgaBytes(
                  sceneState = sceneSnapshot,
                  obstacles = obstaclesSnapshot,
                  trackState = trackSnapshot,
                )
              visionRunner.evaluateImage(tgaBytes, DINO_VISION_SCHEMA_JSON)
            }
          }
          textRunner != null -> {
            withContext(Dispatchers.Default) {
              textRunner.evaluate(promptSnapshot, DINO_TEXT_SCHEMA_JSON)
            }
          }
          else -> {
            """{"results":{"dino_action":{"type":"choice","selected_key":"wait","confidence":0.0,"probabilities":{"jump":0.0,"duck":0.0,"sprint":0.0,"wait":0.0}}}}"""
          }
        }
      val elapsedMs = max(1L, System.currentTimeMillis() - startMs)
      lastResponseJson = rawResponse
      evalLatencyMs = elapsedMs
      parseDinoDecisionResponse(
        responseJson = rawResponse,
        onParsed = { chosen, _, probs ->
          aiAction = chosen
          for ((k, v) in probs) {
            actionProbabilities[k] = v
          }
        },
      )
    }

    if (hasLiveRunner) {
      isPrewarmingDino = true
      isDinoWarmupComplete = false
      warmupProgress = 0.48f
      try {
        if (viewModel != null) {
          viewModel.prewarmDinoSchema(
            modality = modality,
            textRunner = textRunner,
            visionRunner = visionRunner,
            visionSceneCache = visionSceneCache,
          )
        } else {
          withContext(Dispatchers.Default) {
            val activeSchema =
              if (modality == DinoStateModality.VISION) {
                DINO_VISION_SCHEMA_JSON
              } else {
                DINO_TEXT_SCHEMA_JSON
              }
            runCatching { textRunner?.prewarm(activeSchema) ?: visionRunner?.prewarm(activeSchema) }
            if (modality == DinoStateModality.VISION && visionRunner != null) {
              val warmupBytes =
                synchronized(visionSceneCache) {
                  visionSceneCache.getOrPut(DinoSceneState.CLEAR) {
                    renderVisionSceneTgaBytes(DinoSceneState.CLEAR)
                  }
                }
              runCatching {
                val unused = visionRunner.evaluateImage(warmupBytes, DINO_VISION_SCHEMA_JSON)
              }
            }
          }
        }
        warmupProgress = 0.82f
        runCatching { evaluateCurrentDinoSceneOnce() }
        warmupProgress = 1f
      } catch (e: CancellationException) {
        throw e
      } finally {
        isDinoWarmupComplete = true
        isPrewarmingDino = false
      }
    } else {
      warmupProgress = 1f
      isDinoWarmupComplete = true
      isPrewarmingDino = false
    }
    while (isActive && isLifecycleActive) {
      val isModelLoadingOrPrewarmingNow =
        !isStaticPreview && (isInitializing || isPrewarmingDino || !isDinoWarmupComplete)
      val isGameActiveNow = isRunning && isLifecycleActive && !isModelLoadingOrPrewarmingNow
      if (!isGameActiveNow) {
        delay(80L)
        continue
      }
      try {
        evaluateCurrentDinoSceneOnce()
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        aiAction = DinoAction.WAIT
      }
      delay(if (modality == DinoStateModality.VISION) 12L else 15L)
    }
  }

  Column(
    modifier =
      modifier
        .fillMaxSize()
        .verticalScroll(rememberScrollState())
        .padding(start = 16.dp, end = 16.dp, top = 0.dp, bottom = maxOf(bottomPadding, 16.dp)),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    header?.invoke()
    // Per-frame game state (tracks, obstacles) is read only inside the screen lambda and the
    // canvas, so the device chrome (title row, panel, bezel, buttons) does not recompose every
    // frame.
    val isDuckActive by remember {
      derivedStateOf {
        playerTrack.isDucking || playerTrack.isHoldingDuck || playerTrack.duckTimerSec > 0f
      }
    }
    val isSprintActive by remember {
      derivedStateOf {
        playerTrack.isSprinting || playerTrack.isHoldingSprint || playerTrack.sprintTimerSec > 0f
      }
    }
    val startGame = {
      hasStarted = true
      isRunning = true
    }
    val jumpLabel = stringResource(R.string.dino_game_control_jump)
    val duckLabel = stringResource(R.string.dino_game_control_duck)
    val sprintLabel = stringResource(R.string.dino_game_control_sprint)
    val cactusLabel = stringResource(R.string.dino_game_spawn_cactus_small)
    val clusterLabel = stringResource(R.string.dino_game_spawn_cactus_group)
    val droneLabel = stringResource(R.string.dino_game_spawn_bird_low)
    val actions =
      remember(
        playMode,
        isDuckActive,
        isSprintActive,
        jumpLabel,
        duckLabel,
        sprintLabel,
        cactusLabel,
        clusterLabel,
        droneLabel,
      ) {
        if (playMode == DinoPlayMode.SIDE_BY_SIDE) {
          listOf(
            DinoRoundAction(
              label = jumpLabel,
              icon = Icons.Outlined.ArrowUpward,
              testTag = "dino_handheld_jump",
              onClick = { playerTrack = onPlayerJump(playerTrack) },
              // Hold for a higher jump (player lane only).
              onPress = { playerTrack = onPlayerJumpPress(playerTrack) },
              onRelease = { playerTrack = onPlayerJumpRelease(playerTrack) },
            ),
            DinoRoundAction(
              label = duckLabel,
              icon = Icons.Outlined.ArrowDownward,
              testTag = "dino_handheld_duck",
              onClick = {
                playerTrack =
                  if (isDuckActive) onPlayerDuckRelease(playerTrack)
                  else onPlayerDuckPress(playerTrack)
              },
              onPress = { playerTrack = onPlayerDuckPress(playerTrack) },
              onRelease = { playerTrack = onPlayerDuckRelease(playerTrack) },
              isActive = isDuckActive,
            ),
            DinoRoundAction(
              label = sprintLabel,
              icon = Icons.Outlined.FastForward,
              testTag = "dino_handheld_sprint",
              onClick = {
                playerTrack =
                  if (isSprintActive) onPlayerSprintRelease(playerTrack)
                  else onPlayerSprintPress(playerTrack)
              },
              onPress = { playerTrack = onPlayerSprintPress(playerTrack) },
              onRelease = { playerTrack = onPlayerSprintRelease(playerTrack) },
              isActive = isSprintActive,
            ),
          )
        } else {
          listOf(
            DinoRoundAction(
              label = cactusLabel,
              icon = Icons.Outlined.Park,
              testTag = "dino_handheld_spawn_cactus",
              onClick = {
                val cactusKind =
                  if (nextObstacleId % 3L == 0L) DinoObstacleKind.LARGE_CACTUS
                  else DinoObstacleKind.SMALL_CACTUS
                dismissTapHint()
                spawnObstacle(cactusKind)
              },
            ),
            DinoRoundAction(
              label = clusterLabel,
              icon = Icons.Outlined.Forest,
              testTag = "dino_handheld_spawn_cluster",
              onClick = {
                dismissTapHint()
                spawnObstacle(DinoObstacleKind.CACTUS_GROUP)
              },
            ),
            DinoRoundAction(
              label = droneLabel,
              icon = DroneIcon,
              testTag = "dino_handheld_spawn_drone",
              onClick = {
                dismissTapHint()
                spawnObstacle(DinoObstacleKind.LOW_BIRD)
              },
            ),
          )
        }
      }
    val aiPlaysLabel = stringResource(R.string.dino_game_mode_ai_plays)
    val youVsAiLabel = stringResource(R.string.dino_game_mode_you_vs_ai)
    val textInputLabel = stringResource(R.string.dino_game_input_text_short)
    val visionInputLabel = stringResource(R.string.dino_game_input_vision_short)
    val visionSizeSuffix = stringResource(R.string.dino_game_vision_size_suffix)
    val visionUnavailableReason = stringResource(R.string.dino_game_vision_unavailable_reason)
    val modeOptions =
      remember(playMode, aiPlaysLabel, youVsAiLabel) {
        listOf(
          DinoPillOption(
            label = aiPlaysLabel,
            selected = playMode == DinoPlayMode.TAP_OBSTACLES,
            onSelect = { selectPlayMode(DinoPlayMode.TAP_OBSTACLES) },
            testTag = "dino_handheld_mode_obstacles",
          ),
          DinoPillOption(
            label = youVsAiLabel,
            selected = playMode == DinoPlayMode.SIDE_BY_SIDE,
            onSelect = { selectPlayMode(DinoPlayMode.SIDE_BY_SIDE) },
            testTag = "dino_handheld_mode_vs_ai",
          ),
        )
      }
    val inputOptions =
      remember(
        modality,
        modelSupportsVision,
        textInputLabel,
        visionInputLabel,
        visionSizeSuffix,
        visionUnavailableReason,
      ) {
        listOf(
          DinoPillOption(
            label = textInputLabel,
            selected = modality == DinoStateModality.TEXT,
            onSelect = { modality = DinoStateModality.TEXT },
            testTag = "dino_handheld_input_text",
          ),
          DinoPillOption(
            label = visionInputLabel,
            selected = modality == DinoStateModality.VISION,
            onSelect = { modality = DinoStateModality.VISION },
            enabled = modelSupportsVision,
            disabledReason = visionUnavailableReason,
            testTag = "dino_handheld_input_vision",
            suffix = visionSizeSuffix,
          ),
        )
      }
    val onTogglePause = remember { { if (!hasStarted) startGame() else isRunning = !isRunning } }
    val onReset = remember { { resetGame() } }
    val isAiCoreLane = activeDelegateLabel == AiCoreDecisionLabRunner.AICORE_DELEGATE_LABEL
    DinoHandheldBody(
      isLedActive = isGameActive,
      isRunning = isRunning,
      hasStarted = hasStarted,
      onTogglePause = onTogglePause,
      onReset = onReset,
      screenHint =
        stringResource(
          if (playMode == DinoPlayMode.TAP_OBSTACLES) R.string.dino_game_tap_track_hint
          else R.string.dino_game_side_by_side_hint
        ),
      modeOptions = modeOptions,
      inputOptions = inputOptions,
      actions = actions,
    ) {
      Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(
          modifier = Modifier.fillMaxWidth(),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          DinoTrackLaneCanvas(
            laneTitle =
              when {
                evalLatencyMs > 0L && isAiCoreLane ->
                  stringResource(R.string.dino_game_ai_lane_latency_format_aicore, evalLatencyMs)
                evalLatencyMs > 0L ->
                  stringResource(R.string.dino_game_ai_lane_latency_format, evalLatencyMs)
                isAiCoreLane -> stringResource(R.string.dino_game_ai_lane_label_aicore)
                else -> stringResource(R.string.dino_game_ai_lane_label)
              },
            actionBadge = dinoActionLabel(activeDisplayAction),
            dinoColor = Color(0xFF0D9488),
            trackState = aiTrack,
            obstacles = obstacles,
            height = if (playMode == DinoPlayMode.SIDE_BY_SIDE) 116.dp else 160.dp,
            onTapTrack = { tapFractionX ->
              if (playMode == DinoPlayMode.TAP_OBSTACLES) {
                val customX = tapFractionX * DINO_TRACK_WIDTH
                val nextKind =
                  DinoObstacleKind.entries[
                      (nextObstacleId.toInt()).mod(DinoObstacleKind.entries.size)]
                dismissTapHint()
                spawnObstacle(nextKind, customX = customX)
              }
            },
          )
          if (playMode == DinoPlayMode.SIDE_BY_SIDE) {
            DinoTrackLaneCanvas(
              laneTitle = stringResource(R.string.dino_game_player_lane_label),
              actionBadge =
                when {
                  playerTrack.dinoY > 1f -> stringResource(R.string.dino_game_action_jump)
                  playerTrack.isDucking -> stringResource(R.string.dino_game_action_duck)
                  playerTrack.isSprinting -> stringResource(R.string.dino_game_action_sprint)
                  else -> stringResource(R.string.dino_game_action_wait)
                },
              dinoColor = Color(0xFF2563EB),
              trackState = playerTrack,
              obstacles = obstacles,
              height = 116.dp,
              onTapTrack = {
                if (playerTrack.dinoY <= 0.5f) {
                  val launchVy =
                    if (playerTrack.isSprinting) DINO_CLUSTER_JUMP_VELOCITY else DINO_JUMP_VELOCITY
                  playerTrack = playerTrack.copy(velocityY = launchVy, isDucking = false)
                }
              },
            )
          }
        }
        // Not started or paused: dim the screen with the Play button on top.
        if ((!isRunning || isModelLoadingOrPrewarming) && !isStaticPreview) {
          Box(modifier = Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.45f)))
        }
        // Pre-warming (initial load or after switching Text / Vision): spinner, percentage and
        // progress bar over the dimmed screen.
        if (isModelLoadingOrPrewarming && !isStaticPreview) {
          val animatedWarmup by
            animateFloatAsState(
              targetValue = warmupProgress.coerceIn(0.08f, 1f),
              animationSpec = tween(durationMillis = 220),
              label = "dinoHandheldWarmup",
            )
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().testTag("dino_prewarm_overlay"),
          ) {
            CircularProgressIndicator(color = Color.White)
            Text(
              text =
                stringResource(
                  R.string.dino_game_prewarming_pct_format,
                  (animatedWarmup * 100f).roundToInt(),
                ),
              style = MaterialTheme.typography.labelLarge,
              color = Color.White,
            )
            LinearProgressIndicator(
              progress = { animatedWarmup },
              color = Color.White,
              trackColor = Color.White.copy(alpha = 0.3f),
              modifier = Modifier.fillMaxWidth(0.6f),
            )
          }
        }
        if (!isRunning && !isStaticPreview && !isModelLoadingOrPrewarming) {
          Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Button(
              onClick = { if (!hasStarted) startGame() else isRunning = true },
              modifier = Modifier.testTag("dino_game_play_btn"),
            ) {
              Icon(
                imageVector = Icons.Filled.PlayArrow,
                contentDescription = null,
                modifier = Modifier.size(ButtonDefaults.IconSize),
              )
              Spacer(modifier = Modifier.width(ButtonDefaults.IconSpacing))
              Text(text = stringResource(R.string.dino_game_play))
            }
            Text(
              text =
                stringResource(
                  if (hasStarted) R.string.dino_game_paused_caption
                  else R.string.dino_game_press_play_caption
                ),
              style =
                dinoMonoTextStyle(MaterialTheme.typography.labelSmall).copy(letterSpacing = 1.5.sp),
              color = Color.White.copy(alpha = 0.8f),
              modifier = Modifier.clearAndSetSemantics {},
            )
          }
        }
        if (showTapHint) {
          Surface(
            shape = RoundedCornerShape(4.dp),
            color = MaterialTheme.colorScheme.inverseSurface,
            modifier =
              Modifier.align(Alignment.BottomCenter)
                .padding(bottom = 8.dp)
                .testTag("dino_game_tap_track_hint"),
          ) {
            Text(
              text = stringResource(R.string.dino_game_tap_track_onboarding_hint),
              style = dinoHintTextStyle(),
              color = MaterialTheme.colorScheme.inverseOnSurface,
              modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
          }
        }
      }
    }
    DinoHandheldTelemetryCard(
      title = stringResource(R.string.dino_game_ai_decision_header),
      subtitle =
        if (modality == DinoStateModality.VISION) {
          stringResource(R.string.dino_game_vision_preview_label)
        } else {
          currentPromptText
        },
      latencyLabel = latencyBackendLabel(evalLatencyMs, activeDelegateLabel),
      isBusy = isInitializing || isPrewarmingDino,
      rows =
        DinoAction.entries.map { action ->
          DinoTelemetryRow(
            label = dinoActionLabel(action),
            probability = (actionProbabilities[action] ?: 0f).coerceIn(0f, 1f),
            isWinner = action == aiAction,
          )
        },
      onOpenJson = {
        if (onOpenExternalJsonSheet != null) {
          onOpenExternalJsonSheet()
        } else {
          showJsonSheet = true
        }
      },
      visionPreview =
        if (modality == DinoStateModality.VISION) {
          {
            DinoVisionScenePreviewCanvas(
              sceneState = currentSceneState,
              obstacles = obstacles,
              trackState = aiTrack,
              modifier = Modifier.fillMaxWidth().height(82.dp).clip(RoundedCornerShape(12.dp)),
            )
          }
        } else {
          null
        },
    )
  }

  if (showJsonSheet || externalShowJsonSheet) {
    DecisionJsonBottomSheet(
      title = stringResource(R.string.decision_lab_json_sheet_title),
      requestJson = lastRequestJson,
      responseJson = lastResponseJson,
      onDismiss = {
        showJsonSheet = false
        onDismissExternalJsonSheet()
      },
    )
  }
}

/**
 * Bottom sheet that shows the request and response of the last decision as JSON, sharing the
 * standard [JsonSheetHeader] copy control.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DecisionJsonBottomSheet(
  title: String,
  requestJson: String,
  responseJson: String,
  onDismiss: () -> Unit,
) {
  val context = LocalContext.current
  val sheetState =
    rememberBottomSheetState(
      initialValue = SheetValue.Hidden,
      enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
  val copiedToastText = stringResource(R.string.photocheck_copied_toast)
  val requestLabel = stringResource(R.string.photocheck_json_request_label)
  val responseLabel = stringResource(R.string.photocheck_json_response_label)
  ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
    Column(
      modifier =
        Modifier.fillMaxWidth()
          .navigationBarsPadding()
          .padding(horizontal = 20.dp, vertical = 12.dp)
          .verticalScroll(rememberScrollState()),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      JsonSheetHeader(
        title = title,
        onCopy = {
          val combined = buildString {
            append("// ").append(requestLabel).append('\n').append(requestJson)
            append("\n\n// ").append(responseLabel).append('\n')
            append(responseJson.ifBlank { "{}" })
          }
          val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
          clipboard?.setPrimaryClip(ClipData.newPlainText(requestLabel, combined))
          Toast.makeText(context, copiedToastText, Toast.LENGTH_SHORT).show()
        },
      )
      DinoJsonPayloadSection(title = requestLabel, json = requestJson)
      DinoJsonPayloadSection(
        title = responseLabel,
        json = responseJson.ifBlank { stringResource(R.string.photocheck_json_no_response) },
      )
      Spacer(modifier = Modifier.height(12.dp))
    }
  }
}

@Composable
internal fun Modifier.holdableControlGesture(onPress: () -> Unit, onRelease: () -> Unit): Modifier {
  val haptics = LocalHapticFeedback.current
  val currentOnPress by rememberUpdatedState(onPress)
  val currentOnRelease by rememberUpdatedState(onRelease)
  DisposableEffect(Unit) { onDispose { currentOnRelease() } }
  return this.pointerInput(Unit) {
    awaitEachGesture {
      val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
      val pointerId = down.id
      down.consume()
      haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
      currentOnPress()
      try {
        while (true) {
          val event = awaitPointerEvent(PointerEventPass.Initial)
          val pointerChange = event.changes.firstOrNull { it.id == pointerId }
          if (pointerChange == null || !pointerChange.pressed) {
            pointerChange?.consume()
            break
          }
          pointerChange.consume()
        }
      } finally {
        currentOnRelease()
      }
    }
  }
}

@Composable
private fun DinoJsonPayloadSection(title: String, json: String) {
  Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text(
      text = title,
      style = MaterialTheme.typography.labelLarge,
      color = MaterialTheme.colorScheme.primary,
    )
    Surface(
      shape = RoundedCornerShape(10.dp),
      color = MaterialTheme.colorScheme.surfaceContainerHighest,
      modifier = Modifier.fillMaxWidth(),
    ) {
      Text(
        text = json,
        style =
          MaterialTheme.typography.bodySmall.copy(
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
          ),
        modifier = Modifier.padding(10.dp),
      )
    }
  }
}

@Composable
private fun dinoActionLabel(action: DinoAction): String =
  when (action) {
    DinoAction.JUMP -> stringResource(R.string.dino_game_action_jump)
    DinoAction.DUCK -> stringResource(R.string.dino_game_action_duck)
    DinoAction.SPRINT -> stringResource(R.string.dino_game_action_sprint)
    DinoAction.WAIT -> stringResource(R.string.dino_game_action_wait)
  }

/** Onboarding DataStore key for the one-time Decision Lab tab-switcher tooltip. */
private const val DECISION_LAB_TAB_TOOLTIP_FEATURE_ID =
  "decision_lab_head_tab_tooltip_v3_photo_check"
/** Onboarding DataStore key for the one-time "Tap the track to drop obstacles" hint. */
private const val DINO_TAP_TRACK_HINT_FEATURE_ID = "decision_lab_dino_tap_track_hint_v1"
private const val TAP_HINT_AUTO_DISMISS_MS = 5_000L
private const val TAB_TOOLTIP_START_DELAY_MS = 400L

private object WindowOriginPositionProvider : PopupPositionProvider {
  override fun calculatePosition(
    anchorBounds: IntRect,
    windowSize: IntSize,
    layoutDirection: LayoutDirection,
    popupContentSize: IntSize,
  ): IntOffset = IntOffset.Zero
}

/**
 * Full-screen scrim with a rounded cutout around the tab switcher ([anchorBounds], window
 * coordinates) and a rich tooltip card placed below it (or above when it doesn't fit), at least
 * 16dp from the screen edges. "Got it", Back, or a tap on the scrim dismisses it.
 */
@Composable
private fun DecisionLabTabSpotlightTooltip(
  anchorBounds: Rect,
  title: String,
  body: String,
  onDismiss: () -> Unit,
) {
  val density = LocalDensity.current
  val padPx = with(density) { 4.dp.toPx() }
  // The segmented-button switcher is pill-shaped; grow the radius with the cutout padding.
  val radiusPx = anchorBounds.height / 2 + padPx
  val cardSpacingPx = with(density) { 12.dp.roundToPx() }
  val marginPx = with(density) { 16.dp.roundToPx() }
  val scrimColor = Color.Black.copy(alpha = 0.4f)

  Popup(
    popupPositionProvider = WindowOriginPositionProvider,
    onDismissRequest = onDismiss,
    properties =
      PopupProperties(
        focusable = true,
        dismissOnBackPress = true,
        dismissOnClickOutside = false,
        clippingEnabled = false,
      ),
  ) {
    Box(
      modifier =
        Modifier.fillMaxSize()
          .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
          .drawBehind {
            drawRect(color = scrimColor)
            drawRoundRect(
              color = Color.Black,
              topLeft = Offset(anchorBounds.left - padPx, anchorBounds.top - padPx),
              size = Size(anchorBounds.width + 2 * padPx, anchorBounds.height + 2 * padPx),
              cornerRadius = CornerRadius(radiusPx),
              blendMode = BlendMode.Clear,
            )
          }
          .pointerInput(Unit) { detectTapGestures { onDismiss() } }
          .semantics { paneTitle = title }
          .testTag("decision_lab_tab_tooltip_scrim")
    ) {
      Layout(
        content = { DecisionLabTabTooltipCard(title = title, body = body, onGotIt = onDismiss) },
        modifier = Modifier.fillMaxSize(),
      ) { measurables, constraints ->
        val maxCardWidth = (constraints.maxWidth - 2 * marginPx).coerceAtLeast(0)
        val placeable =
          measurables
            .first()
            .measure(constraints.copy(minWidth = 0, maxWidth = maxCardWidth, minHeight = 0))
        val idealLeft = anchorBounds.center.x.roundToInt() - placeable.width / 2
        val maxLeft = (constraints.maxWidth - marginPx - placeable.width).coerceAtLeast(marginPx)
        val cardLeft = idealLeft.coerceIn(marginPx, maxLeft)
        val maxTop = (constraints.maxHeight - marginPx - placeable.height).coerceAtLeast(marginPx)
        val below = (anchorBounds.bottom + padPx).roundToInt() + cardSpacingPx
        val above = (anchorBounds.top - padPx).roundToInt() - cardSpacingPx - placeable.height
        val cardTop =
          when {
            below <= maxTop -> below
            above >= marginPx -> above
            else -> maxTop
          }
        layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(cardLeft, cardTop) }
      }
    }
  }
}

@Composable
private fun DecisionLabTabTooltipCard(title: String, body: String, onGotIt: () -> Unit) {
  Surface(
    modifier = Modifier.widthIn(max = 312.dp).testTag("decision_lab_tab_tooltip_card"),
    shape = RoundedCornerShape(12.dp),
    color = MaterialTheme.colorScheme.surfaceContainer,
    shadowElevation = 3.dp,
  ) {
    Column(modifier = Modifier.padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 4.dp)) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(end = 8.dp),
      )
      Spacer(modifier = Modifier.height(4.dp))
      Text(
        text = body,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(end = 8.dp),
      )
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = onGotIt, modifier = Modifier.testTag("decision_lab_tab_tooltip_ok")) {
          Text(stringResource(R.string.decision_lab_tab_tooltip_got_it))
        }
      }
    }
  }
}
