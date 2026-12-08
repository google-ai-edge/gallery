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

package com.google.ai.edge.gallery.customtasks.photocheck

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoMode
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.Cameraswitch
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Collections
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.ui.common.LiveCameraView
import com.google.ai.edge.gallery.ui.common.saveBitmapToMediaStore
import com.google.ai.edge.gallery.ui.theme.customColors
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Stateful entry-point composable for the Photo Requirement Check showcase screen. */
@Composable
fun PhotoCheckScreen(
  viewModel: PhotoCheckViewModel,
  modifier: Modifier = Modifier,
  bottomPadding: Dp = 0.dp,
  // Optional host hooks (Decision Lab): content above / below the rule cards, and a custom editor
  // for tapping a rule card instead of the built-in rule sheet.
  rulesHeader: (@Composable () -> Unit)? = null,
  rulesFooter: (@Composable () -> Unit)? = null,
  onEditRuleOverride: ((String) -> Unit)? = null,
  stageHeight: Dp = 420.dp,
  extraDecisionTiles: List<DecisionTileData> = emptyList(),
  contentTopPadding: Dp = 8.dp,
  header: (@Composable () -> Unit)? = null,
) {
  var useBackCamera by rememberSaveable { mutableStateOf(false) }
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val context = LocalContext.current
  val copiedToastText = stringResource(R.string.photocheck_copied_toast)
  val capturedLabel = stringResource(R.string.photocheck_captured_photo_badge)
  val photoInputActions = rememberPhotoInputActions(viewModel)
  val savePhotoAction = rememberSavePhotoToGalleryAction(viewModel)

  PhotoCheckContent(
    uiState = uiState,
    bottomPadding = bottomPadding,
    onSelectSample = viewModel::selectSample,
    onToggleLiveCamera = {
      if (uiState.isLiveCameraActive) {
        viewModel.setLiveCameraActive(false)
      } else {
        photoInputActions.onStartLiveCamera()
      }
    },
    onToggleAutoSnap = viewModel::setAutoSnapEnabled,
    onSnapLiveNow = { viewModel.snapLiveCameraNow(capturedLabel) },
    onTakePhotoClick = photoInputActions.onTakePhoto,
    onClearPhoto = {
      viewModel.setLiveCameraActive(false)
      viewModel.clearPhoto()
    },
    onPickPhotoClick = photoInputActions.onPickPhoto,
    onSavePhotoClick = savePhotoAction,
    onToggleRule = viewModel::toggleRule,
    onOpenEditRule = onEditRuleOverride ?: viewModel::openEditRuleSheet,
    onDismissRuleSheet = viewModel::dismissRuleSheet,
    onApplyQuickIdea = viewModel::applyQuickIdea,
    onDraftLabelChanged = viewModel::updateDraftLabel,
    onDraftStatementChanged = viewModel::updateDraftStatement,
    onDraftSaveToLibraryChanged = viewModel::updateDraftSaveToLibrary,
    onDeleteSavedCustomRule = viewModel::deleteSavedCustomRule,
    onSaveDraftRule = viewModel::saveDraftRule,
    onRemoveRule = viewModel::removeRule,
    onSetJsonSheetVisible = viewModel::setJsonSheetVisible,
    onCopyJson = { payload ->
      val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
      clipboard?.setPrimaryClip(ClipData.newPlainText("PhotoCheckJson", payload))
      Toast.makeText(context, copiedToastText, Toast.LENGTH_SHORT).show()
    },
    liveCameraPreview = { PhotoCheckLiveCameraPreview(viewModel, useBackCamera = useBackCamera) },
    rulesHeader = rulesHeader,
    rulesFooter = rulesFooter,
    stageHeight = stageHeight,
    extraDecisionTiles = extraDecisionTiles,
    onSwitchCamera = {
      viewModel.resetLiveCameraForLensSwitch()
      useBackCamera = !useBackCamera
    },
    contentTopPadding = contentTopPadding,
    header = header,
    modifier = modifier,
  )
}

/** Saves the active photo to the device gallery and shows a toast with the outcome. */
@Composable
private fun rememberSavePhotoToGalleryAction(viewModel: PhotoCheckViewModel): () -> Unit {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val savedPhotoToastText = stringResource(R.string.photocheck_saved_to_gallery_toast)
  val savePhotoErrorToastText = stringResource(R.string.photocheck_save_to_gallery_error_toast)
  return {
    val jpegBytes = viewModel.uiState.value.activePhoto?.jpegBytes
    if (jpegBytes != null) {
      scope.launch {
        val saved =
          withContext(Dispatchers.IO) {
            val bitmap = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
            try {
              bitmap != null &&
                context.saveBitmapToMediaStore(
                  bitmap = bitmap,
                  fileName = "photo_id_${System.currentTimeMillis()}.png",
                )
            } finally {
              bitmap?.recycle()
            }
          }
        Toast.makeText(
            context,
            if (saved) savedPhotoToastText else savePhotoErrorToastText,
            Toast.LENGTH_SHORT,
          )
          .show()
      }
    }
  }
}

/**
 * Live camera preview that feeds motion samples (camera-shake / blur guards) and throttled frames
 * (auto-snap) to [viewModel].
 */
@Composable
private fun PhotoCheckLiveCameraPreview(
  viewModel: PhotoCheckViewModel,
  modifier: Modifier = Modifier,
  useBackCamera: Boolean = false,
) {
  val autoSnappedLabel = stringResource(R.string.photocheck_auto_snapped_badge)
  val lastLiveFrameEvalMs = remember { AtomicLong(0L) }
  val lastLiveMotionSampleMs = remember { AtomicLong(0L) }
  LiveCameraView(
    cameraSelector =
      if (useBackCamera) CameraSelector.DEFAULT_BACK_CAMERA
      else CameraSelector.DEFAULT_FRONT_CAMERA,
    preferredSize = 1080,
    onBitmap = { bitmap, imageProxy ->
      try {
        val nowMs = System.currentTimeMillis()
        val prevMotionMs = lastLiveMotionSampleMs.get()
        if (
          nowMs - prevMotionMs >= 80L && lastLiveMotionSampleMs.compareAndSet(prevMotionMs, nowMs)
        ) {
          val luma32 = PhotoBitmapTranscoder.extractSquareLuma32(bitmap)
          if (luma32 != null) {
            viewModel.onLiveCameraMotionSample(luma32, nowMs)
          }
        }
        val prevMs = lastLiveFrameEvalMs.get()
        if (
          !viewModel.uiState.value.isEvaluating &&
            nowMs - prevMs >= 200L &&
            lastLiveFrameEvalMs.compareAndSet(prevMs, nowMs)
        ) {
          val jpegBytes = PhotoBitmapTranscoder.liveCameraBitmapToJpegBytes(bitmap)
          viewModel.onLiveCameraFrame(jpegBytes, autoSnappedLabel)
        }
      } catch (_: Throwable) {
        // Ignore transient frame encoding failures during live preview.
      } finally {
        imageProxy.close()
      }
    },
    modifier = modifier.fillMaxSize(),
  )
}

/** Live-camera, take-photo, and pick-photo actions that feed a [PhotoCheckViewModel]. */
internal class PhotoInputActions(
  val onStartLiveCamera: () -> Unit,
  val onTakePhoto: () -> Unit,
  val onPickPhoto: () -> Unit,
)

internal fun createPendingCameraCaptureFile(cacheDir: File, previousPath: String?): File {
  previousPath?.let { File(it).delete() }
  val imagesDir = File(cacheDir, "images").apply { mkdirs() }
  return File(imagesDir, "photocheck_capture_${System.currentTimeMillis()}.jpg")
}

internal fun consumeCapturedCameraPhoto(
  context: Context,
  capturedFile: File?,
  success: Boolean,
  transcoder: (Context, Uri) -> ByteArray = PhotoBitmapTranscoder::uriToSquareJpegBytes,
): ByteArray? {
  if (capturedFile == null) return null
  if (!success) {
    capturedFile.delete()
    return null
  }
  return try {
    transcoder(context, Uri.fromFile(capturedFile))
  } finally {
    capturedFile.delete()
  }
}

/**
 * Remembers camera (with permission request) and photo picker launchers that transcode the chosen
 * image in memory and hand it to [viewModel].
 */
@Composable
internal fun rememberPhotoInputActions(
  viewModel: PhotoCheckViewModel,
  ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  captureUriProvider: (Context, File) -> Uri = { ctx, file ->
    FileProvider.getUriForFile(ctx, "${ctx.packageName}.provider", file)
  },
): PhotoInputActions {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val cameraLabel = stringResource(R.string.photocheck_captured_photo_badge)
  val uploadedLabel = stringResource(R.string.photocheck_uploaded_photo_badge)
  val photoInputErrorFallback = stringResource(R.string.photocheck_photo_input_error)
  var pendingCameraPhotoPath by rememberSaveable { mutableStateOf<String?>(null) }

  val cameraLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
      val capturedFile = pendingCameraPhotoPath?.let(::File)
      pendingCameraPhotoPath = null
      scope.launch {
        try {
          val bytes =
            withContext(ioDispatcher) { consumeCapturedCameraPhoto(context, capturedFile, success) }
          if (bytes != null) {
            viewModel.setUserPhoto(cameraLabel, bytes, segmentBackgroundToWhite = true)
          }
        } catch (ce: CancellationException) {
          throw ce
        } catch (t: Throwable) {
          viewModel.reportPhotoInputError(t.message ?: photoInputErrorFallback)
        }
      }
    }

  fun launchFullResCameraCapture() {
    try {
      val tempFile = createPendingCameraCaptureFile(context.cacheDir, pendingCameraPhotoPath)
      val photoUri = captureUriProvider(context, tempFile)
      pendingCameraPhotoPath = tempFile.absolutePath
      cameraLauncher.launch(photoUri)
    } catch (t: Throwable) {
      pendingCameraPhotoPath = null
      viewModel.reportPhotoInputError(t.message ?: photoInputErrorFallback)
    }
  }

  val cameraPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
      if (isGranted) {
        viewModel.setCameraPermissionDeniedHint(false)
        launchFullResCameraCapture()
      } else {
        viewModel.setCameraPermissionDeniedHint(true)
      }
    }

  val liveCameraPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
      if (isGranted) {
        viewModel.setCameraPermissionDeniedHint(false)
        viewModel.setLiveCameraActive(true)
      } else {
        viewModel.setCameraPermissionDeniedHint(true)
      }
    }

  val photoPickerLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
      if (uri != null) {
        scope.launch {
          try {
            val bytes =
              withContext(ioDispatcher) { PhotoBitmapTranscoder.uriToJpegBytes(context, uri) }
            viewModel.setUserPhoto(uploadedLabel, bytes)
          } catch (ce: CancellationException) {
            throw ce
          } catch (t: Throwable) {
            viewModel.reportPhotoInputError(t.message ?: photoInputErrorFallback)
          }
        }
      }
    }

  return PhotoInputActions(
    onStartLiveCamera = {
      val hasCameraPermission =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
          PackageManager.PERMISSION_GRANTED
      if (hasCameraPermission) {
        viewModel.setCameraPermissionDeniedHint(false)
        viewModel.setLiveCameraActive(true)
      } else {
        liveCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
      }
    },
    onTakePhoto = {
      if (viewModel.uiState.value.isLiveCameraActive) {
        viewModel.setLiveCameraActive(false)
      }
      val hasCameraPermission =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
          PackageManager.PERMISSION_GRANTED
      if (hasCameraPermission) {
        viewModel.setCameraPermissionDeniedHint(false)
        launchFullResCameraCapture()
      } else {
        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
      }
    },
    onPickPhoto = {
      photoPickerLauncher.launch(
        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
      )
    },
  )
}

/** Stateless UI composable for Photo Requirement Check, directly testable in screenshot tests. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhotoCheckContent(
  uiState: PhotoCheckUiState,
  modifier: Modifier = Modifier,
  bottomPadding: Dp = 0.dp,
  onSelectSample: (String) -> Unit = {},
  onToggleLiveCamera: () -> Unit = {},
  onToggleAutoSnap: (Boolean) -> Unit = {},
  onSnapLiveNow: () -> Unit = {},
  onTakePhotoClick: () -> Unit = {},
  onClearPhoto: () -> Unit = {},
  onPickPhotoClick: () -> Unit = {},
  onSavePhotoClick: () -> Unit = {},
  onToggleRule: (String, Boolean) -> Unit = { _, _ -> },
  onOpenEditRule: (String) -> Unit = {},
  onDismissRuleSheet: () -> Unit = {},
  onApplyQuickIdea: (QuickRequirementIdea) -> Unit = {},
  onDraftLabelChanged: (String) -> Unit = {},
  onDraftStatementChanged: (String) -> Unit = {},
  onDraftSaveToLibraryChanged: (Boolean) -> Unit = {},
  onDeleteSavedCustomRule: (String) -> Unit = {},
  onSaveDraftRule: () -> Unit = {},
  onRemoveRule: (String) -> Unit = {},
  onSetJsonSheetVisible: (Boolean) -> Unit = {},
  onCopyJson: (String) -> Unit = {},
  liveCameraPreview: @Composable () -> Unit = {},
  rulesHeader: (@Composable () -> Unit)? = null,
  rulesFooter: (@Composable () -> Unit)? = null,
  stageHeight: Dp = 420.dp,
  extraDecisionTiles: List<DecisionTileData> = emptyList(),
  onSwitchCamera: (() -> Unit)? = null,
  contentTopPadding: Dp = 8.dp,
  header: (@Composable () -> Unit)? = null,
) {
  val scrollState = rememberScrollState()
  var isSampleSheetOpen by rememberSaveable { mutableStateOf(false) }
  val editingRule = uiState.editingRuleId?.let { id -> uiState.rules.find { it.id == id } }

  Column(
    modifier =
      modifier
        .fillMaxSize()
        .background(MaterialTheme.colorScheme.background)
        .verticalScroll(scrollState)
        .padding(
          start = 16.dp,
          end = 16.dp,
          top = contentTopPadding,
          bottom = bottomPadding + 20.dp,
        ),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    header?.invoke()
    HeroPhotoStageCard(
      activePhoto = uiState.activePhoto,
      cameraDeniedHint = uiState.cameraPermissionDeniedHint,
      isLiveCameraActive = uiState.isLiveCameraActive,
      isAutoSnapEnabled = uiState.autoSnapEnabled,
      autoSnappedBannerVisible = uiState.autoSnappedBannerVisible,
      rules = uiState.rules,
      evaluationSummary = uiState.evaluationSummary,
      onToggleLiveCamera = onToggleLiveCamera,
      onToggleAutoSnap = onToggleAutoSnap,
      onSnapLiveNow = onSnapLiveNow,
      onTakePhotoClick = onTakePhotoClick,
      onClear = onClearPhoto,
      onPickPhotoClick = onPickPhotoClick,
      onSavePhotoClick = onSavePhotoClick,
      onOpenSampleSheet = { isSampleSheetOpen = true },
      onEditRule = onOpenEditRule,
      liveCameraPreview = liveCameraPreview,
      rulesHeader = rulesHeader,
      rulesFooter = rulesFooter,
      stageHeight = stageHeight,
      extraDecisionTiles = extraDecisionTiles,
      onSwitchCamera = onSwitchCamera,
    )

    if (!uiState.errorMessage.isNullOrBlank()) {
      Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.customColors.errorContainerColor,
        modifier = Modifier.fillMaxWidth(),
      ) {
        Text(
          text = uiState.errorMessage,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.customColors.errorTextColor,
          modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
      }
    }
  }

  if (isSampleSheetOpen) {
    val sampleSheetState =
      rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
      )
    ModalBottomSheet(
      onDismissRequest = { isSampleSheetOpen = false },
      sheetState = sampleSheetState,
    ) {
      SamplePhotoPickerSheetContent(
        samples = uiState.samples,
        sampleThumbnails = uiState.sampleThumbnails,
        selectedSampleId = uiState.selectedSampleId,
        onSelectSample = { sampleId ->
          isSampleSheetOpen = false
          onSelectSample(sampleId)
        },
      )
    }
  }

  if (uiState.isRuleEditorVisible) {
    RuleEditorBottomSheet(
      editingRule = editingRule,
      canRemoveRule = uiState.rules.size > 1,
      draftLabel = uiState.draftRuleLabel,
      draftStatement = uiState.draftRuleStatement,
      draftSaveToLibrary = uiState.draftSaveToLibrary,
      savedCustomRules = uiState.savedCustomRules,
      quickIdeas = uiState.quickIdeas,
      onToggleEnabled = { enabled ->
        if (editingRule != null) {
          onToggleRule(editingRule.id, enabled)
        }
      },
      onApplyQuickIdea = onApplyQuickIdea,
      onDeleteSavedCustomRule = onDeleteSavedCustomRule,
      onLabelChanged = onDraftLabelChanged,
      onStatementChanged = onDraftStatementChanged,
      onSaveToLibraryChanged = onDraftSaveToLibraryChanged,
      onRemove = {
        if (editingRule != null) {
          onRemoveRule(editingRule.id)
          onDismissRuleSheet()
        }
      },
      onSave = onSaveDraftRule,
      onDismiss = onDismissRuleSheet,
    )
  }

  if (uiState.isJsonSheetVisible) {
    PhotoCheckJsonBottomSheet(
      requestJson = uiState.lastRequestJson,
      responseJson = uiState.lastResponseJson,
      onCopyJson = onCopyJson,
      onDismiss = { onSetJsonSheetVisible(false) },
    )
  }
}

/**
 * Photo stage: a large photo area (live viewfinder, still photo, or empty state) with a source row
 * (`Live` / `Photo` / `Upload` / `Sample`) below it, followed by full-width check rows.
 *
 * While live camera is active the viewfinder shows a `LIVE` pill, an `Auto-capture` toggle, a round
 * shutter, and a switch-camera button. After a camera photo, `Retake` and `Save` appear. `Clear`
 * returns to the empty state.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HeroPhotoStageCard(
  activePhoto: PhotoPayload?,
  cameraDeniedHint: Boolean,
  isLiveCameraActive: Boolean = false,
  isAutoSnapEnabled: Boolean = true,
  autoSnappedBannerVisible: Boolean = false,
  rules: List<PhotoRequirementRule> = emptyList(),
  evaluationSummary: PhotoEvaluationSummary? = null,
  onToggleLiveCamera: () -> Unit = {},
  onToggleAutoSnap: (Boolean) -> Unit = {},
  onSnapLiveNow: () -> Unit = {},
  onTakePhotoClick: () -> Unit,
  onPickPhotoClick: () -> Unit,
  onSavePhotoClick: () -> Unit = {},
  onOpenSampleSheet: () -> Unit,
  onEditRule: (String) -> Unit = {},
  liveCameraPreview: @Composable () -> Unit = {},
  rulesHeader: (@Composable () -> Unit)? = null,
  rulesFooter: (@Composable () -> Unit)? = null,
  onClear: () -> Unit = {},
  stageHeight: Dp = 420.dp,
  extraDecisionTiles: List<DecisionTileData> = emptyList(),
  onSwitchCamera: (() -> Unit)? = null,
) {
  val activeBitmap: ImageBitmap? =
    remember(activePhoto?.id) { activePhoto?.jpegBytes?.let(::decodeImageBitmapOrNull) }
  val isCameraPhoto =
    !isLiveCameraActive &&
      activePhoto != null &&
      (autoSnappedBannerVisible ||
        activePhoto.id.startsWith("auto_snap_") ||
        activePhoto.id.startsWith("live_snap_"))
  val hasContent = isLiveCameraActive || activePhoto != null

  Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
    // Photo area + source buttons grouped in one surfaceContainer card.
    Surface(
      shape = RoundedCornerShape(16.dp),
      color = MaterialTheme.colorScheme.surfaceContainer,
      modifier = Modifier.fillMaxWidth(),
    ) {
      Column(
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        val isSquareStage =
          isLiveCameraActive ||
            (activeBitmap != null && abs(activeBitmap.width - activeBitmap.height) <= 2)
        BoxWithConstraints(
          modifier = Modifier.fillMaxWidth(),
          contentAlignment = Alignment.Center,
        ) {
          val stageModifier =
            if (isSquareStage) {
              Modifier.size(minOf(maxWidth, stageHeight))
            } else {
              Modifier.fillMaxWidth().height(stageHeight)
            }
          Box(
            modifier =
              stageModifier
                .clip(RoundedCornerShape(12.dp))
                .background(
                  if (isLiveCameraActive) Color.Black
                  else MaterialTheme.colorScheme.surfaceContainerHighest
                ),
            contentAlignment = Alignment.Center,
          ) {
            when {
              isLiveCameraActive -> {
                liveCameraPreview()
                PassportLiveAlignmentOverlay(summary = evaluationSummary)
              }
              activeBitmap != null -> {
                // Box sized to the fitted photo so overlays (Clear) stay inside the photo bounds.
                val photoAspect =
                  activeBitmap.width.toFloat() / activeBitmap.height.coerceAtLeast(1).toFloat()
                Box(
                  modifier = Modifier.aspectRatio(photoAspect, matchHeightConstraintsFirst = true)
                ) {
                  Image(
                    bitmap = activeBitmap,
                    contentDescription = stringResource(R.string.photocheck_photo_preview_cd),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                  )
                  PhotoClearPill(onClear = onClear, modifier = Modifier.align(Alignment.TopEnd))
                }
              }
              else -> {
                Column(
                  horizontalAlignment = Alignment.CenterHorizontally,
                  verticalArrangement = Arrangement.spacedBy(4.dp),
                  modifier = Modifier.padding(24.dp),
                ) {
                  Icon(
                    imageVector = Icons.Outlined.Image,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp),
                  )
                  Text(
                    text = stringResource(R.string.photocheck_empty_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                  )
                  Text(
                    text = stringResource(R.string.photocheck_empty_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                  )
                }
              }
            }

            // Top-left: LIVE (camera) or the auto-captured banner.
            when {
              isLiveCameraActive -> {
                Surface(
                  shape = CircleShape,
                  color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.92f),
                  modifier = Modifier.align(Alignment.TopStart).padding(12.dp),
                ) {
                  Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                  ) {
                    Box(
                      modifier =
                        Modifier.size(8.dp)
                          .clip(CircleShape)
                          .background(MaterialTheme.colorScheme.error)
                    )
                    Text(
                      text = stringResource(R.string.photocheck_live_badge),
                      style = MaterialTheme.typography.labelMedium,
                      color = MaterialTheme.colorScheme.onSurface,
                      maxLines = 1,
                    )
                  }
                }
              }
              autoSnappedBannerVisible && activePhoto != null -> {
                Surface(
                  shape = CircleShape,
                  color = MaterialTheme.customColors.successColor,
                  modifier = Modifier.align(Alignment.TopStart).padding(12.dp),
                ) {
                  Text(
                    text = stringResource(R.string.photocheck_auto_captured_pill),
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                  )
                }
              }
            }

            // Top-right in camera mode: Auto-capture toggle (on by default when the camera opens).
            if (isLiveCameraActive) {
              LaunchedEffect(Unit) { onToggleAutoSnap(true) }
              val autoCd =
                stringResource(
                  if (isAutoSnapEnabled) R.string.photocheck_auto_capture_on_cd
                  else R.string.photocheck_auto_capture_off_cd
                )
              Surface(
                shape = CircleShape,
                color =
                  if (isAutoSnapEnabled) MaterialTheme.colorScheme.secondaryContainer
                  else Color.Black.copy(alpha = 0.6f),
                modifier =
                  Modifier.align(Alignment.TopEnd)
                    .padding(12.dp)
                    .clip(CircleShape)
                    .toggleable(
                      value = isAutoSnapEnabled,
                      role = Role.Switch,
                      onValueChange = onToggleAutoSnap,
                    )
                    .semantics { contentDescription = autoCd }
                    .testTag("photocheck_autosnap_toggle"),
              ) {
                Row(
                  modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                  Icon(
                    imageVector =
                      if (isAutoSnapEnabled) Icons.Outlined.Check else Icons.Outlined.AutoMode,
                    contentDescription = null,
                    tint =
                      if (isAutoSnapEnabled) MaterialTheme.colorScheme.onSecondaryContainer
                      else Color.White,
                    modifier = Modifier.size(18.dp),
                  )
                  Text(
                    text = stringResource(R.string.photocheck_auto_capture_chip),
                    style = MaterialTheme.typography.labelLarge,
                    color =
                      if (isAutoSnapEnabled) MaterialTheme.colorScheme.onSecondaryContainer
                      else Color.White,
                  )
                }
              }
            }

            // Fallback Clear pill when a photo payload could not be decoded into a bitmap.
            if (hasContent && !isLiveCameraActive && activeBitmap == null) {
              PhotoClearPill(onClear = onClear, modifier = Modifier.align(Alignment.TopEnd))
            }

            when {
              isLiveCameraActive -> {
                // Camera bottom bar: auto-capture caption, shutter (center), switch camera (right).
                Column(
                  modifier =
                    Modifier.align(Alignment.BottomCenter)
                      .fillMaxWidth()
                      .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                  horizontalAlignment = Alignment.CenterHorizontally,
                  verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                  if (isAutoSnapEnabled) {
                    Surface(
                      shape = CircleShape,
                      color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.8f),
                    ) {
                      Text(
                        text = stringResource(R.string.photocheck_auto_capture_caption),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.inverseOnSurface,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                      )
                    }
                  }
                  Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                  ) {
                    Spacer(modifier = Modifier.width(56.dp))
                    val shutterCd = stringResource(R.string.photocheck_shutter_cd)
                    Box(
                      modifier =
                        Modifier.size(64.dp)
                          .clip(CircleShape)
                          .border(width = 4.dp, color = Color.White, shape = CircleShape)
                          .clickable(role = Role.Button, onClick = onSnapLiveNow)
                          .semantics { contentDescription = shutterCd }
                          .testTag("photocheck_snap_now_btn"),
                      contentAlignment = Alignment.Center,
                    ) {
                      Box(modifier = Modifier.size(50.dp).clip(CircleShape).background(Color.White))
                    }
                    Box(modifier = Modifier.width(56.dp), contentAlignment = Alignment.TopCenter) {
                      val switchCd = stringResource(R.string.photocheck_switch_camera_cd)
                      Box(
                        modifier =
                          Modifier.size(48.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.6f))
                            .clickable(
                              enabled = onSwitchCamera != null,
                              role = Role.Button,
                              onClick = { onSwitchCamera?.invoke() },
                            )
                            .semantics { contentDescription = switchCd }
                            .testTag("photocheck_switch_camera_btn"),
                        contentAlignment = Alignment.Center,
                      ) {
                        Icon(
                          imageVector = Icons.Outlined.Cameraswitch,
                          contentDescription = null,
                          tint = Color.White,
                        )
                      }
                    }
                  }
                }
              }
              isCameraPhoto -> {
                // After a camera photo: Retake (primary action) and Save (secondary).
                FilledTonalButton(
                  onClick = onToggleLiveCamera,
                  contentPadding = ButtonDefaults.SmallContentPadding,
                  modifier =
                    Modifier.align(Alignment.BottomCenter)
                      .padding(bottom = 16.dp)
                      .testTag("photocheck_retake_overlay_btn"),
                ) {
                  Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(ButtonDefaults.SmallIconSize),
                  )
                  Spacer(modifier = Modifier.width(8.dp))
                  Text(stringResource(R.string.photocheck_retake_button))
                }
                FilledTonalIconButton(
                  onClick = onSavePhotoClick,
                  modifier =
                    Modifier.align(Alignment.BottomEnd)
                      .padding(end = 12.dp, bottom = 12.dp)
                      .testTag("photocheck_save_photo_btn"),
                ) {
                  Icon(
                    imageVector = Icons.Outlined.Download,
                    contentDescription = stringResource(R.string.photocheck_save_to_gallery_cd),
                  )
                }
              }
            }
          }
        }

        // Source row: Live (Stop while live) | Photo | Upload | Sample. 40dp buttons; touch targets
        // come from Compose's minimum touch-target hit testing instead of 48dp layout padding.
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
          BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            // Show icons only when each button has room for icon + label at the current font scale.
            val buttonWidth = (maxWidth - SOURCE_ROW_GAP * 3) / 4
            val showIcons =
              buttonWidth >=
                SOURCE_BUTTON_ICON_ROOM + SOURCE_BUTTON_LABEL_ROOM * LocalDensity.current.fontScale
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(SOURCE_ROW_GAP),
            ) {
              PhotoSourceButton(
                icon =
                  if (isLiveCameraActive) Icons.Outlined.StopCircle else Icons.Outlined.Videocam,
                label =
                  stringResource(
                    if (isLiveCameraActive) R.string.photocheck_stop_short_button
                    else R.string.photocheck_live_short_button
                  ),
                onClick = onToggleLiveCamera,
                testTag = "photocheck_live_camera_btn",
                showIcon = showIcons,
                active = isLiveCameraActive,
                modifier = Modifier.weight(1f),
              )
              PhotoSourceButton(
                icon = Icons.Outlined.CameraAlt,
                label = stringResource(R.string.photocheck_photo_short_button),
                onClick = onTakePhotoClick,
                testTag = "photocheck_take_photo_btn",
                showIcon = showIcons,
                modifier = Modifier.weight(1f),
              )
              PhotoSourceButton(
                icon = Icons.Outlined.FileUpload,
                label = stringResource(R.string.photocheck_upload_short_button),
                onClick = onPickPhotoClick,
                testTag = "photocheck_pick_photo_btn",
                showIcon = showIcons,
                modifier = Modifier.weight(1f),
              )
              PhotoSourceButton(
                icon = Icons.Outlined.Collections,
                label = stringResource(R.string.photocheck_sample_short_button),
                onClick = onOpenSampleSheet,
                testTag = "photocheck_open_samples_btn",
                showIcon = showIcons,
                modifier = Modifier.weight(1f),
              )
            }
          }
        }
      }
    }
    rulesHeader?.invoke()
    DecisionTiles(
      tiles =
        rules.map { rule ->
          photoRuleTileData(
            rule = rule,
            evaluation = evaluationSummary?.ruleEvaluations?.get(rule.id),
            onClick = { onEditRule(rule.id) },
          )
        } + extraDecisionTiles
    )

    rulesFooter?.invoke()
    if (cameraDeniedHint) {
      Text(
        text = stringResource(R.string.photocheck_camera_denied_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
private fun PassportLiveAlignmentOverlay(summary: PhotoEvaluationSummary?) {
  val allPassed =
    summary != null && summary.activeCount > 0 && summary.passedCount == summary.activeCount
  val guideColor =
    if (allPassed) {
      MaterialTheme.customColors.successColor.copy(alpha = 0.88f)
    } else {
      Color.White.copy(alpha = 0.72f)
    }

  Canvas(modifier = Modifier.fillMaxSize()) {
    val ovalWidth = size.width * 0.44f
    val ovalHeight = size.height * 0.54f
    val left = (size.width - ovalWidth) / 2f
    val top = size.height * 0.13f
    drawOval(
      color = guideColor,
      topLeft = Offset(left, top),
      size = Size(ovalWidth, ovalHeight),
      style =
        Stroke(
          width = 2.5.dp.toPx(),
          pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f), 0f),
        ),
    )
  }
}

/** Bottom sheet content listing the bundled sample photos. */
@Composable
private fun SamplePhotoPickerSheetContent(
  samples: List<PhotoSampleItem>,
  sampleThumbnails: Map<String, PhotoPayload>,
  selectedSampleId: String?,
  onSelectSample: (String) -> Unit,
) {
  Column(
    modifier =
      Modifier.fillMaxWidth()
        .navigationBarsPadding()
        .verticalScroll(rememberScrollState())
        .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Text(
      text = stringResource(R.string.photocheck_sample_sheet_title),
      style = MaterialTheme.typography.titleMedium,
      fontWeight = FontWeight.Bold,
      modifier = Modifier.padding(bottom = 4.dp),
    )

    for (sample in samples) {
      val isSelected = sample.id == selectedSampleId
      val thumbPayload = sampleThumbnails[sample.id]
      val thumbBitmap =
        remember(thumbPayload?.id) { thumbPayload?.jpegBytes?.let(::decodeImageBitmapOrNull) }
      val displayLabel =
        if (sample.labelResId != 0) stringResource(sample.labelResId) else sample.label
      val displaySubtitle =
        if (sample.subtitleResId != 0) stringResource(sample.subtitleResId) else sample.subtitle
      val sampleCd = stringResource(R.string.photocheck_sample_thumb_cd, displayLabel)

      Surface(
        shape = RoundedCornerShape(14.dp),
        color =
          if (isSelected) {
            MaterialTheme.colorScheme.secondaryContainer
          } else {
            MaterialTheme.colorScheme.surfaceContainerLow
          },
        modifier =
          Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable { onSelectSample(sample.id) }
            .semantics { contentDescription = sampleCd }
            .testTag("photocheck_sample_${sample.id}"),
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          Box(
            modifier =
              Modifier.size(54.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .then(
                  // Selection indicator only; unselected thumbnails have no stroke.
                  if (isSelected) {
                    Modifier.border(
                      width = 2.dp,
                      color = MaterialTheme.colorScheme.primary,
                      shape = RoundedCornerShape(10.dp),
                    )
                  } else {
                    Modifier
                  }
                ),
            contentAlignment = Alignment.Center,
          ) {
            if (thumbBitmap != null) {
              Image(
                bitmap = thumbBitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
              )
            } else {
              Icon(
                imageVector = Icons.Outlined.Image,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
              )
            }
          }

          Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
              text = displayLabel,
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.SemiBold,
              color =
                if (isSelected) {
                  MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                  MaterialTheme.colorScheme.onSurface
                },
            )
            if (displaySubtitle.isNotBlank()) {
              Text(
                text = displaySubtitle,
                style = MaterialTheme.typography.bodySmall,
                color =
                  if (isSelected) {
                    MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.82f)
                  } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                  },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }

          if (isSelected) {
            Icon(
              imageVector = Icons.Outlined.Check,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onSecondaryContainer,
              modifier = Modifier.size(20.dp),
            )
          }
        }
      }
    }
  }
}

/** Bottom sheet for adding or editing a plain-English photo requirement. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun RuleEditorBottomSheet(
  editingRule: PhotoRequirementRule?,
  canRemoveRule: Boolean,
  draftLabel: String,
  draftStatement: String,
  draftSaveToLibrary: Boolean,
  savedCustomRules: List<QuickRequirementIdea>,
  quickIdeas: List<QuickRequirementIdea>,
  onToggleEnabled: (Boolean) -> Unit,
  onApplyQuickIdea: (QuickRequirementIdea) -> Unit,
  onDeleteSavedCustomRule: (String) -> Unit,
  onLabelChanged: (String) -> Unit,
  onStatementChanged: (String) -> Unit,
  onSaveToLibraryChanged: (Boolean) -> Unit,
  onRemove: () -> Unit,
  onSave: () -> Unit,
  onDismiss: () -> Unit,
) {
  val isEditing = editingRule != null
  val sheetState =
    rememberBottomSheetState(
      initialValue = SheetValue.Hidden,
      enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
  ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
    Column(
      modifier =
        Modifier.fillMaxWidth()
          .navigationBarsPadding()
          .verticalScroll(rememberScrollState())
          .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
        text =
          stringResource(
            if (isEditing) R.string.photocheck_edit_sheet_title
            else R.string.photocheck_add_sheet_title
          ),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
      )

      if (editingRule != null) {
        Surface(
          shape = RoundedCornerShape(14.dp),
          color = MaterialTheme.colorScheme.surfaceContainerLow,
          modifier = Modifier.fillMaxWidth(),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = stringResource(R.string.photocheck_rule_enabled_label),
              style = MaterialTheme.typography.bodyMedium,
              fontWeight = FontWeight.Medium,
            )
            Switch(
              checked = editingRule.enabled,
              onCheckedChange = onToggleEnabled,
              modifier = Modifier.testTag("photocheck_rule_switch_${editingRule.id}"),
            )
          }
        }
      }

      if (!isEditing && savedCustomRules.isNotEmpty()) {
        Text(
          text = stringResource(R.string.photocheck_saved_rules_label),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.primary,
          fontWeight = FontWeight.SemiBold,
        )
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          savedCustomRules.forEachIndexed { idx, saved ->
            val deleteCd = stringResource(R.string.photocheck_delete_saved_rule_cd, saved.label)
            InputChip(
              selected = false,
              onClick = { onApplyQuickIdea(saved) },
              label = { Text(text = saved.label) },
              trailingIcon = {
                Icon(
                  imageVector = Icons.Outlined.Close,
                  contentDescription = deleteCd,
                  modifier =
                    Modifier.size(16.dp)
                      .clip(CircleShape)
                      .clickable { onDeleteSavedCustomRule(saved.label) }
                      .testTag("photocheck_delete_saved_rule_$idx"),
                )
              },
              modifier = Modifier.testTag("photocheck_saved_rule_$idx"),
            )
          }
        }
      }

      if (!isEditing && quickIdeas.isNotEmpty()) {
        Text(
          text = stringResource(R.string.photocheck_quick_suggestions_label),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          quickIdeas.forEachIndexed { idx, idea ->
            val ideaLabel =
              if (idea.labelResId != 0) stringResource(idea.labelResId) else idea.label
            AssistChip(
              onClick = { onApplyQuickIdea(idea) },
              label = { Text(text = ideaLabel) },
              modifier = Modifier.testTag("photocheck_quick_idea_$idx"),
            )
          }
        }
      }

      PhotoCheckInputField(
        value = draftLabel,
        onValueChange = onLabelChanged,
        label = { Text(stringResource(R.string.photocheck_rule_label_field)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().testTag("photocheck_draft_label_input"),
      )

      PhotoCheckInputField(
        value = draftStatement,
        onValueChange = onStatementChanged,
        label = { Text(stringResource(R.string.photocheck_rule_statement_field)) },
        placeholder = { Text(stringResource(R.string.photocheck_rule_statement_placeholder)) },
        minLines = 2,
        maxLines = 3,
        modifier = Modifier.fillMaxWidth().testTag("photocheck_draft_statement_input"),
      )

      Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(
            text = stringResource(R.string.photocheck_save_rule_to_library_label),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
          )
          Switch(
            checked = draftSaveToLibrary,
            onCheckedChange = onSaveToLibraryChanged,
            modifier = Modifier.testTag("photocheck_save_to_library_switch"),
          )
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        if (editingRule != null && canRemoveRule) {
          TextButton(
            onClick = onRemove,
            colors =
              ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.testTag("photocheck_remove_${editingRule.id}"),
          ) {
            Text(text = stringResource(R.string.photocheck_remove_rule_button))
          }
        } else {
          Spacer(modifier = Modifier.width(1.dp))
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
          TextButton(onClick = onDismiss) {
            Text(text = stringResource(R.string.photocheck_cancel_button))
          }
          Spacer(modifier = Modifier.width(8.dp))
          Button(
            onClick = onSave,
            enabled = draftStatement.isNotBlank(),
            modifier = Modifier.testTag("photocheck_save_rule_btn"),
          ) {
            Text(text = stringResource(R.string.photocheck_save_rule_button))
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhotoCheckJsonBottomSheet(
  requestJson: String,
  responseJson: String,
  onCopyJson: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  val sheetState =
    rememberBottomSheetState(
      initialValue = SheetValue.Hidden,
      enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
  val requestLabel = stringResource(R.string.photocheck_json_request_label)
  val responseLabel = stringResource(R.string.photocheck_json_response_label)
  ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
    Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp)) {
      JsonSheetHeader(
        title = stringResource(R.string.photocheck_json_sheet_title),
        onCopy = {
          val combined = buildString {
            append("// ").append(requestLabel).append('\n')
            append(requestJson)
            append("\n\n// ").append(responseLabel).append('\n')
            append(responseJson.ifBlank { "{}" })
          }
          onCopyJson(combined)
        },
        modifier = Modifier.padding(bottom = 12.dp),
      )

      HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

      Column(
        modifier =
          Modifier.fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(top = 12.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Text(
          text = requestLabel,
          style = MaterialTheme.typography.labelMedium,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colorScheme.primary,
        )
        Surface(
          shape = RoundedCornerShape(12.dp),
          color = MaterialTheme.colorScheme.surfaceContainerHighest,
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text(
            text = requestJson,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(12.dp),
          )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

        Text(
          text = responseLabel,
          style = MaterialTheme.typography.labelMedium,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colorScheme.primary,
        )
        Surface(
          shape = RoundedCornerShape(12.dp),
          color = MaterialTheme.colorScheme.surfaceContainerHighest,
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text(
            text = responseJson.ifBlank { stringResource(R.string.photocheck_json_no_response) },
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(12.dp),
          )
        }
      }
    }
  }
}

private fun decodeImageBitmapOrNull(jpegBytes: ByteArray): ImageBitmap? {
  return try {
    BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)?.asImageBitmap()
  } catch (_: Exception) {
    null
  }
}

@Suppress("DEPRECATION")
@Composable
private fun PhotoCheckInputField(
  value: String,
  onValueChange: (String) -> Unit,
  label: @Composable () -> Unit,
  modifier: Modifier = Modifier,
  placeholder: (@Composable () -> Unit)? = null,
  singleLine: Boolean = false,
  minLines: Int = 1,
  maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
) {
  OutlinedTextField(
    value = value,
    onValueChange = onValueChange,
    label = label,
    placeholder = placeholder,
    singleLine = singleLine,
    minLines = minLines,
    maxLines = maxLines,
    shape = RoundedCornerShape(12.dp),
    modifier = modifier,
  )
}

private val SOURCE_ROW_GAP = 6.dp
/** Button padding (2 x 4dp) + 18dp icon + 4dp gap. */
private val SOURCE_BUTTON_ICON_ROOM = 30.dp
/** Room for the longest short label ("Upload" / "Sample") in labelMedium at font scale 1. */
private val SOURCE_BUTTON_LABEL_ROOM = 46.dp

/** "Clear" pill at the top-end of the photo (8dp inset). */
@Composable
private fun PhotoClearPill(onClear: () -> Unit, modifier: Modifier = Modifier) {
  Surface(
    shape = CircleShape,
    color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.85f),
    modifier = modifier.padding(8.dp),
  ) {
    TextButton(onClick = onClear, modifier = Modifier.testTag("photocheck_clear_btn")) {
      Text(stringResource(R.string.decision_lab_clear_photo))
    }
  }
}

/** One compact photo source button (Live / Photo / Upload / Sample); Stop uses errorContainer. */
@Composable
private fun PhotoSourceButton(
  icon: ImageVector,
  label: String,
  onClick: () -> Unit,
  testTag: String,
  modifier: Modifier = Modifier,
  active: Boolean = false,
  showIcon: Boolean = true,
) {
  val content: @Composable RowScope.() -> Unit = {
    if (showIcon) {
      Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(18.dp))
      Spacer(modifier = Modifier.width(4.dp))
    }
    Text(text = label, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
  }
  val buttonModifier =
    modifier.heightIn(min = 40.dp).semantics { selected = active }.testTag(testTag)
  val padding = PaddingValues(horizontal = 4.dp)
  if (active) {
    Button(
      onClick = onClick,
      contentPadding = padding,
      colors =
        ButtonDefaults.buttonColors(
          containerColor = MaterialTheme.colorScheme.errorContainer,
          contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
      modifier = buttonModifier,
      content = content,
    )
  } else {
    OutlinedButton(
      onClick = onClick,
      contentPadding = padding,
      modifier = buttonModifier,
      content = content,
    )
  }
}

/**
 * Header row of a JSON bottom sheet: the title (`titleMedium`, takes the free width) and a standard
 * tonal "Copy JSON" button that never wraps or squishes its label.
 */
@Composable
fun JsonSheetHeader(title: String, onCopy: () -> Unit, modifier: Modifier = Modifier) {
  Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Text(
      text = title,
      style = MaterialTheme.typography.titleMedium,
      color = MaterialTheme.colorScheme.onSurface,
      modifier = Modifier.weight(1f).padding(end = 12.dp),
    )
    FilledTonalButton(
      onClick = onCopy,
      modifier = Modifier.heightIn(min = 40.dp).testTag("json_sheet_copy_btn"),
    ) {
      Icon(
        imageVector = Icons.Outlined.ContentCopy,
        contentDescription = null,
        modifier = Modifier.size(18.dp),
      )
      Spacer(modifier = Modifier.width(8.dp))
      Text(text = stringResource(R.string.photocheck_copy_json), maxLines = 1, softWrap = false)
    }
  }
}
