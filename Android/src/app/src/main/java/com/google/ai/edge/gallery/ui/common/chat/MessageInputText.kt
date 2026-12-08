/*
 * Copyright 2025 Google LLC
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

package com.google.ai.edge.gallery.ui.common.chat

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.camera.core.CameraControl
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FlipCameraAndroid
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Photo
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.common.AudioClip
import com.google.ai.edge.gallery.common.TextFile
import com.google.ai.edge.gallery.common.convertWavToMonoWithMaxSeconds
import com.google.ai.edge.gallery.common.decodeSampledBitmapFromUri
import com.google.ai.edge.gallery.common.openSafeInputStream
import com.google.ai.edge.gallery.common.rotateBitmap
import com.google.ai.edge.gallery.data.MAX_AUDIO_CLIP_COUNT
import com.google.ai.edge.gallery.data.MAX_IMAGE_COUNT
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.SAMPLE_RATE
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.proto.Skill
import com.google.ai.edge.gallery.skills.SlashSkillMatcher
import com.google.ai.edge.gallery.ui.common.PermissionAccessKind
import com.google.ai.edge.gallery.ui.common.PermissionAccessTracker
import com.google.ai.edge.gallery.ui.common.PermissionDeniedDialog
import com.google.ai.edge.gallery.ui.common.SandboxedPdf
import com.google.ai.edge.gallery.ui.common.SendButton
import com.google.ai.edge.gallery.ui.common.asr.ChatAsrDictationPanel
import com.google.ai.edge.gallery.ui.common.asr.ChatAsrDictationUiState
import com.google.ai.edge.gallery.ui.common.asr.rememberChatAsrDictationActions
import com.google.ai.edge.gallery.ui.common.humanReadableSize
import com.google.ai.edge.gallery.ui.theme.bodyLargeNarrow
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "AGMessageInputText"
private const val LIVE_METRICS_PROMPT_SCROLL_TIMEOUT_MS = 600L

/** The content shown in the input bar. */
private enum class InputMode {
  TEXT,
  AUDIO_RECORDER,
  ASR_DICTATION,
}

/**
 * Composable function to display a text input field for composing chat messages.
 *
 * This function renders a row containing a text field for message input and a send button. It
 * handles message composition, input validation, and sending messages.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessageInputText(
  task: Task,
  selectedModel: Model,
  curMessage: String,
  isResettingSession: Boolean,
  inProgress: Boolean,
  imageCount: Int,
  audioClipMessageCount: Int,
  skillCount: Int = 0,
  mcpCount: Int = 0,
  modelInitializing: Boolean,
  @StringRes textFieldPlaceHolderRes: Int,
  onValueChanged: (String) -> Unit,
  onSendMessage: (List<ChatMessage>) -> Unit,
  modelPreparing: Boolean = false,
  onOpenPromptTemplatesClicked: () -> Unit = {},
  onStopButtonClicked: () -> Unit = {},
  onSetAudioRecorderVisible: (visible: Boolean) -> Unit = {},
  onAmplitudeChanged: (Int) -> Unit,
  onSkillsClicked: () -> Unit = {},
  onMcpClicked: () -> Unit = {},
  onPickedImagesChanged: (List<Bitmap>) -> Unit = {},
  onPickedAudioClipsChanged: (List<AudioClip>) -> Unit = {},
  showPromptTemplatesInMenu: Boolean = false,
  showSkillsPicker: Boolean = false,
  showMcpPicker: Boolean = false,
  showLiveMetricsToggle: Boolean = false,
  isLiveMetricsVisible: Boolean = false,
  showLiveMetricsPrompt: Boolean = false,
  onDismissLiveMetricsPrompt: () -> Unit = {},
  onToggleLiveMetrics: () -> Unit = {},
  showImagePicker: Boolean = false,
  showAudioPicker: Boolean = false,
  showTextFilePicker: Boolean = false,
  showStopButtonWhenInProgress: Boolean = false,
  isContextLimitReached: Boolean = false,
  onImageLimitExceeded: () -> Unit = {},
  onImagesIgnored: () -> Unit = {},
  onModelNotSupportImage: () -> Unit = {},
  onModelNotSupportAudio: () -> Unit = {},
  textInputHistory: List<String> = emptyList(),
  onPromoteTextInputHistoryItem: (String) -> Unit = {},
  onDeleteTextInputHistoryItem: (String) -> Unit = {},
  onClearTextInputHistory: () -> Unit = {},
  asrDictationUiState: ChatAsrDictationUiState? = null,
  onStartAsrDictation:
    ((onEndedBySession: (transcript: String, failed: Boolean) -> Unit) -> Unit)? =
    null,
  onFinishAsrDictation: ((onTranscript: (String) -> Unit) -> Unit)? = null,
  onSendAsrDictation: ((onTranscript: (String) -> Unit) -> Unit)? = onFinishAsrDictation,
  onCancelAsrDictation: (() -> Unit)? = null,
  onAsrDictationError: () -> Unit = {},
  availableSkills: List<Skill> = emptyList(),
  slashSkillOverlayState: SlashSkillOverlayState? = null,
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val scope = rememberCoroutineScope()
  var showAddContentMenu by remember { mutableStateOf(false) }
  var showTextInputHistorySheet by remember { mutableStateOf(false) }
  var showCameraCaptureBottomSheet by remember { mutableStateOf(false) }
  @Suppress("DEPRECATION")
  val cameraCaptureSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  var showAudioRecorder by remember { mutableStateOf(false) }
  @Suppress("DEPRECATION")
  val audioRecorderSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  var pickedImages by remember { mutableStateOf<List<Bitmap>>(emptyList()) }
  var pickedAudioClips by remember { mutableStateOf<List<AudioClip>>(emptyList()) }
  var pickedTextFiles by remember { mutableStateOf<List<TextFile>>(emptyList()) }
  var hasFrontCamera by remember { mutableStateOf(false) }
  val sensorObserver = remember { SensorObserver(context) }

  val updatePickedTextFiles: (List<TextFile>) -> Unit = { textFilesList ->
    pickedTextFiles = textFilesList
  }

  val updatePickedImages: (List<Bitmap>) -> Unit = { bitmaps ->
    // Each model declares how many images one chat may carry (see Model.maxImageCount). A model
    // capped below the app-wide maximum gets the explanatory banner when the user exceeds it;
    // otherwise the generic "some images ignored" notice is enough.
    val limit = selectedModel.maxImageCount
    val hasModelSpecificLimit = limit < MAX_IMAGE_COUNT
    val maxAllowedForThisMessage = (limit - imageCount).coerceAtLeast(0)

    val combinedSize = pickedImages.size + bitmaps.size
    val withinLimit = combinedSize <= maxAllowedForThisMessage

    pickedImages =
      if (withinLimit) {
        pickedImages + bitmaps
      } else {
        if (hasModelSpecificLimit) {
          scope.launch(Dispatchers.Main) { onImageLimitExceeded() }
        } else {
          scope.launch(Dispatchers.Main) { onImagesIgnored() }
        }
        (pickedImages + bitmaps).take(maxAllowedForThisMessage)
      }
  }

  val updatePickedAudioClips: (List<AudioClip>) -> Unit = { audioDataList ->
    val maxAllowedForThisMessage = (MAX_AUDIO_CLIP_COUNT - audioClipMessageCount).coerceAtLeast(0)

    val combinedSize = pickedAudioClips.size + audioDataList.size
    val withinLimit = combinedSize <= maxAllowedForThisMessage

    pickedAudioClips =
      if (withinLimit) {
        pickedAudioClips + audioDataList
      } else {
        (pickedAudioClips + audioDataList).take(maxAllowedForThisMessage)
      }
  }

  LaunchedEffect(Unit) { checkFrontCamera(context = context, callback = { hasFrontCamera = it }) }

  LaunchedEffect(pickedImages) { onPickedImagesChanged(pickedImages) }

  LaunchedEffect(pickedAudioClips) { onPickedAudioClipsChanged(pickedAudioClips) }

  var deniedPermissionKind by remember { mutableStateOf<PermissionAccessKind?>(null) }

  // Permission request when taking picture.
  val takePicturePermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
      permissionGranted ->
      PermissionAccessTracker.onPermissionResult(
        context,
        Manifest.permission.CAMERA,
        permissionGranted,
      )
      showAddContentMenu = false
      if (permissionGranted) {
        showCameraCaptureBottomSheet = true
      } else {
        deniedPermissionKind = PermissionAccessKind.CAMERA
      }
    }

  val handleClickRecordAudioClip = {
    showAddContentMenu = false
    showAudioRecorder = true
    onSetAudioRecorderVisible(true)
  }

  // Permission request when recording audio clips.
  val recordAudioClipsPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
      permissionGranted ->
      PermissionAccessTracker.onPermissionResult(
        context,
        Manifest.permission.RECORD_AUDIO,
        permissionGranted,
      )
      if (permissionGranted) {
        handleClickRecordAudioClip()
      } else {
        showAddContentMenu = false
        deniedPermissionKind = PermissionAccessKind.MICROPHONE
      }
    }

  deniedPermissionKind?.let { kind ->
    PermissionDeniedDialog(kind = kind, onDismiss = { deniedPermissionKind = null })
  }

  val asrDictationActions =
    rememberChatAsrDictationActions(
      asrDictationUiState = asrDictationUiState,
      curMessage = curMessage,
      onValueChanged = onValueChanged,
      onSendTranscriptMessage = { mergedText ->
        onSendMessage(
          createMessagesToSend(
            pickedImages = pickedImages,
            audioClips = pickedAudioClips,
            textFiles = pickedTextFiles,
            text = mergedText,
            availableSkills = availableSkills,
          )
        )
        pickedImages = emptyList()
        pickedAudioClips = emptyList()
        pickedTextFiles = emptyList()
      },
      onStartAsrDictation = onStartAsrDictation,
      onFinishAsrDictation = onFinishAsrDictation,
      onSendAsrDictation = onSendAsrDictation,
      onCancelAsrDictation = onCancelAsrDictation,
      onAsrDictationError = onAsrDictationError,
    )

  // Registers a photo picker activity launcher in single-select mode.
  val pickMedia =
    rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
      // Callback is invoked after the user selects media items or closes the
      // photo picker.
      if (uris.isNotEmpty()) {
        scope.launch(Dispatchers.IO) {
          handleImagesSelected(
            context = context,
            uris = uris,
            onImagesSelected = { bitmaps -> updatePickedImages(bitmaps) },
          )
        }
      }
    }

  val pickWav =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
      if (result.resultCode == Activity.RESULT_OK) {
        result.data?.data?.let { uri ->
          Log.d(TAG, "Picked wav file: $uri")
          scope.launch(Dispatchers.IO) {
            handleAudioWavSelected(
              context = context,
              uri = uri,
              onAudioSelected = { audioClip ->
                updatePickedAudioClips(
                  listOf(
                    AudioClip(audioData = audioClip.audioData, sampleRate = audioClip.sampleRate)
                  )
                )
              },
            )
          }
        }
      } else {
        Log.d(TAG, "Wav picking cancelled.")
      }
    }

  val pickTextFile =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
      if (result.resultCode == Activity.RESULT_OK) {
        val uris = mutableListOf<Uri>()
        result.data?.clipData?.let { clipData ->
          for (i in 0 until clipData.itemCount) {
            uris.add(clipData.getItemAt(i).uri)
          }
        } ?: result.data?.data?.let { uri -> uris.add(uri) }
        if (uris.isNotEmpty()) {
          scope.launch(Dispatchers.IO) {
            handleTextFilesSelected(
              context = context,
              uris = uris,
              onTextFilesSelected = { textFiles ->
                scope.launch(Dispatchers.Main) {
                  updatePickedTextFiles(pickedTextFiles + textFiles)
                }
              },
            )
          }
        }
      } else {
        Log.d(TAG, "Text file picking cancelled.")
      }
    }

  DisposableEffect(lifecycleOwner) {
    lifecycleOwner.lifecycle.addObserver(sensorObserver)
    onDispose { lifecycleOwner.lifecycle.removeObserver(sensorObserver) }
  }

  Column {
    // A preview panel for the selected images, audio clips, and text files.
    if (
      pickedImages.isNotEmpty() || pickedAudioClips.isNotEmpty() || pickedTextFiles.isNotEmpty()
    ) {
      Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
      ) {
        Spacer(modifier = Modifier.width(16.dp))

        for (image in pickedImages) {
          Box(contentAlignment = Alignment.TopEnd) {
            Image(
              bitmap = image.asImageBitmap(),
              contentDescription = stringResource(R.string.cd_image_thumbnail),
              modifier =
                Modifier.height(80.dp)
                  .shadow(2.dp, shape = RoundedCornerShape(8.dp))
                  .clip(RoundedCornerShape(8.dp))
                  .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(8.dp)),
            )
            MediaPanelCloseButton { pickedImages = pickedImages.filter { image != it } }
          }
        }

        for ((index, audioClip) in pickedAudioClips.withIndex()) {
          Box(contentAlignment = Alignment.TopEnd) {
            Box(
              modifier =
                Modifier.shadow(2.dp, shape = RoundedCornerShape(8.dp))
                  .clip(RoundedCornerShape(8.dp))
                  .background(MaterialTheme.colorScheme.surface)
                  .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(8.dp))
            ) {
              AudioPlaybackPanel(
                audioData = audioClip.audioData,
                sampleRate = audioClip.sampleRate,
                isRecording = false,
                modifier = Modifier.padding(end = 16.dp),
              )
            }
            MediaPanelCloseButton {
              pickedAudioClips = pickedAudioClips.filterIndexed { curIndex, curAudioData ->
                curIndex != index
              }
            }
          }
        }

        for ((index, textFile) in pickedTextFiles.withIndex()) {
          key(textFile.localPath ?: textFile.name) {
            Box(contentAlignment = Alignment.TopEnd) {
              Box(
                modifier =
                  Modifier.shadow(2.dp, shape = RoundedCornerShape(8.dp))
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
              ) {
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp),
                  modifier = Modifier.padding(end = 16.dp),
                ) {
                  Icon(
                    if (isPdfFile(name = textFile.name, path = textFile.localPath)) {
                      Icons.Rounded.PictureAsPdf
                    } else {
                      Icons.AutoMirrored.Rounded.Article
                    },
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp),
                  )
                  Column {
                    Text(
                      text = textFile.name,
                      style = MaterialTheme.typography.labelMedium,
                      maxLines = 1,
                      overflow = TextOverflow.Ellipsis,
                      modifier = Modifier.widthIn(max = 140.dp),
                    )
                    FileSubtitle(
                      sizeString = textFile.sizeString,
                      hasText = textFile.content.isNotBlank(),
                      color =
                        if (textFile.content.isNotBlank()) {
                          MaterialTheme.colorScheme.outline
                        } else {
                          MaterialTheme.colorScheme.error
                        },
                    )
                  }
                }
              }
              MediaPanelCloseButton {
                pickedTextFiles = pickedTextFiles.filterIndexed { curIndex, _ -> curIndex != index }
                // The pending copy is only needed once the file is sent, so delete it when
                // unstaged.
                textFile.localPath?.let { path ->
                  scope.launch(Dispatchers.IO) { File(path).delete() }
                }
              }
            }
          }
        }

        Spacer(modifier = Modifier.width(16.dp))
      }
    }

    val inputMode =
      when {
        showAudioRecorder -> InputMode.AUDIO_RECORDER
        asrDictationActions.uiState.isDictating -> InputMode.ASR_DICTATION
        else -> InputMode.TEXT
      }
    val slashMatchResult =
      remember(curMessage, availableSkills) {
        if (availableSkills.isEmpty()) {
          null
        } else {
          SlashSkillMatcher.match(input = curMessage, skills = availableSkills)
        }
      }
    val recognizedSkillNames =
      remember(availableSkills) {
        availableSkills.mapTo(mutableSetOf()) { SlashSkillMatcher.normalizedName(it.name) }
      }
    val textFieldState = rememberTextFieldState(initialText = curMessage)
    val currentCurMessage by rememberUpdatedState(curMessage)
    val currentOnValueChanged by rememberUpdatedState(onValueChanged)
    LaunchedEffect(curMessage) {
      if (textFieldState.text.toString() != curMessage) {
        textFieldState.setTextAndPlaceCursorAtEnd(curMessage)
      }
    }
    LaunchedEffect(textFieldState) {
      snapshotFlow { textFieldState.text.toString() }
        .collect { newText ->
          if (newText != currentCurMessage) {
            currentOnValueChanged(newText)
          }
        }
    }

    val matchedSlashSkills = slashMatchResult?.matchedSkills.orEmpty()
    val overlayState = slashSkillOverlayState ?: LocalSlashSkillOverlayState.current
    val shouldShowSlashSuggestions = inputMode == InputMode.TEXT && matchedSlashSkills.isNotEmpty()
    val onSelectSlashSkill =
      remember(textFieldState) {
        { skill: Skill ->
          val updatedMessage =
            SlashSkillMatcher.applyingSelection(skill = skill, input = currentCurMessage)
          textFieldState.setTextAndPlaceCursorAtEnd(updatedMessage)
          currentOnValueChanged(updatedMessage)
        }
      }
    SideEffect {
      if (overlayState != null) {
        overlayState.request =
          if (shouldShowSlashSuggestions) {
            SlashSkillOverlayRequest(
              skills = matchedSlashSkills,
              query = slashMatchResult?.query?.query.orEmpty(),
              onSelect = onSelectSlashSkill,
            )
          } else {
            null
          }
      }
    }
    DisposableEffect(overlayState) {
      onDispose {
        overlayState?.request = null
        overlayState?.anchorCoordinates = null
      }
    }

    Box(contentAlignment = Alignment.Center, modifier = Modifier.heightIn(min = 76.dp)) {
      AnimatedContent(targetState = inputMode) { curInputMode ->
        when (curInputMode) {
          // Input
          InputMode.TEXT ->
            Column(
              modifier =
                Modifier.padding(horizontal = 12.dp)
                  .padding(vertical = 8.dp)
                  .onGloballyPositioned { overlayState?.anchorCoordinates = it }
                  .background(
                    MaterialTheme.colorScheme.surfaceContainerLow,
                    RoundedCornerShape(16.dp),
                  )
            ) {
              // First row: text field for input.
              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                // Text field.
                val cdPromptInput = stringResource(R.string.cd_prompt_input_text_field)
                val inputEnabled = !isResettingSession && !modelInitializing
                val interactionSource = remember { MutableInteractionSource() }
                val textFieldScrollState = rememberScrollState()
                var textLayoutResult by remember { mutableStateOf<TextLayoutResult?>(null) }
                val pillFillColor = MaterialTheme.colorScheme.primaryContainer
                val currentFieldText = textFieldState.text.toString()
                val recognizedSkillRanges =
                  remember(currentFieldText, recognizedSkillNames) {
                    SlashSkillMatcher.recognizedTokenRanges(
                      input = currentFieldText,
                      skillNames = recognizedSkillNames,
                    )
                  }
                val outputTransformation =
                  if (recognizedSkillNames.isEmpty()) {
                    null
                  } else {
                    SlashSkillOutputTransformation(
                      skillNames = recognizedSkillNames,
                      pillTextColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                  }
                val lineLimits =
                  TextFieldLineLimits.MultiLine(minHeightInLines = 1, maxHeightInLines = 3)
                val textFieldColors =
                  TextFieldDefaults.colors(
                    unfocusedContainerColor = Color.Transparent,
                    focusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    disabledIndicatorColor = Color.Transparent,
                    disabledContainerColor = Color.Transparent,
                  )
                val textFieldDecorator =
                  TextFieldDefaults.decorator(
                    state = textFieldState,
                    enabled = inputEnabled,
                    lineLimits = lineLimits,
                    outputTransformation = outputTransformation,
                    interactionSource = interactionSource,
                    placeholder = { Text(stringResource(textFieldPlaceHolderRes)) },
                    colors = textFieldColors,
                    container = {},
                  )
                BasicTextField(
                  state = textFieldState,
                  lineLimits = lineLimits,
                  scrollState = textFieldScrollState,
                  outputTransformation = outputTransformation,
                  enabled = inputEnabled,
                  textStyle =
                    bodyLargeNarrow.copy(
                      color =
                        if (inputEnabled) {
                          MaterialTheme.colorScheme.onSurface
                        } else {
                          MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        }
                    ),
                  cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                  interactionSource = interactionSource,
                  onTextLayout = { getResult -> textLayoutResult = getResult() },
                  modifier = Modifier.weight(1f).semantics { contentDescription = cdPromptInput },
                  decorator = { innerTextField ->
                    textFieldDecorator.Decoration {
                      Box(
                        modifier =
                          Modifier.drawBehind {
                            val layout = textLayoutResult ?: return@drawBehind
                            drawSlashSkillPills(
                              layout = layout,
                              input = currentFieldText,
                              recognizedRanges = recognizedSkillRanges,
                              pillFillColor = pillFillColor,
                              verticalScrollOffsetPx = textFieldScrollState.value.toFloat(),
                            )
                          }
                      ) {
                        innerTextField()
                      }
                    }
                  },
                )
                Spacer(modifier = Modifier.width(4.dp))
              }

              // Second row: buttons to add extra content, and the action button.
              val toolbarScrollState = rememberScrollState()
              val enableLiveMetricsToggle = !inProgress && !isResettingSession && !modelInitializing
              val showPromptLabel =
                showLiveMetricsToggle && showLiveMetricsPrompt && enableLiveMetricsToggle
              LaunchedEffect(showPromptLabel) {
                if (showPromptLabel) {
                  // Follow toolbarScrollState.maxValue across layout frames as AnimatedVisibility
                  // expands the prompt pill at the trailing end of the toolbar.
                  withTimeoutOrNull(LIVE_METRICS_PROMPT_SCROLL_TIMEOUT_MS) {
                    snapshotFlow { toolbarScrollState.maxValue }
                      .collect { maxValue ->
                        if (maxValue > 0) {
                          toolbarScrollState.scrollTo(maxValue)
                        }
                      }
                  }
                }
              }
              Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).offset(y = (-8).dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
              ) {
                Row(
                  modifier = Modifier.weight(1f).horizontalScroll(toolbarScrollState),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                  // A plus button to show a popup menu to add stuff to the chat.
                  Box() {
                    val enableAddButton = !inProgress && !isResettingSession && !modelInitializing
                    IconButton(
                      enabled = enableAddButton,
                      onClick = { showAddContentMenu = true },
                      colors =
                        IconButtonDefaults.iconButtonColors(
                          contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                          disabledContentColor =
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                        ),
                    ) {
                      Icon(
                        Icons.Outlined.Add,
                        contentDescription = stringResource(R.string.cd_add_content_icon),
                        modifier = Modifier.size(24.dp),
                      )
                    }

                    DropdownMenu(
                      expanded = showAddContentMenu,
                      onDismissRequest = { showAddContentMenu = false },
                    ) {
                      if (showImagePicker) {
                        // Models capped below the app-wide maximum keep the menu items enabled at
                        // their limit so that tapping one explains the limit (banner) instead of
                        // silently greying out; at the app-wide maximum the items are disabled.
                        val attachedImageCount = imageCount + pickedImages.size
                        val isImageLimitExceededForModel =
                          selectedModel.maxImageCount < MAX_IMAGE_COUNT &&
                            attachedImageCount >= selectedModel.maxImageCount
                        val enableAddImageMenuItems = attachedImageCount < MAX_IMAGE_COUNT
                        val isImageSupported = selectedModel.supportImage
                        val imageItemColors =
                          MenuDefaults.itemColors(
                            textColor =
                              if (isImageSupported) Color.Unspecified
                              else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                            leadingIconColor =
                              if (isImageSupported) Color.Unspecified
                              else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                          )
                        // Take a picture.
                        DropdownMenuItem(
                          text = {
                            Row(
                              verticalAlignment = Alignment.CenterVertically,
                              horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                              Icon(Icons.Rounded.PhotoCamera, contentDescription = null)
                              Text(stringResource(R.string.take_a_picture))
                            }
                          },
                          enabled = enableAddImageMenuItems,
                          colors = imageItemColors,
                          onClick = {
                            if (!isImageSupported) {
                              onModelNotSupportImage()
                              showAddContentMenu = false
                              return@DropdownMenuItem
                            }
                            if (isImageLimitExceededForModel) {
                              onImageLimitExceeded()
                              showAddContentMenu = false
                              return@DropdownMenuItem
                            }
                            // Check permission
                            when {
                              PermissionAccessTracker.isPermissionGranted(
                                context,
                                PermissionAccessKind.CAMERA,
                              ) -> {
                                showAddContentMenu = false
                                showCameraCaptureBottomSheet = true
                              }
                              PermissionAccessTracker.isPermissionDenied(
                                context,
                                PermissionAccessKind.CAMERA,
                              ) -> {
                                showAddContentMenu = false
                                deniedPermissionKind = PermissionAccessKind.CAMERA
                              }
                              else -> {
                                takePicturePermissionLauncher.launch(Manifest.permission.CAMERA)
                              }
                            }
                          },
                        )

                        // Pick an image from album.
                        DropdownMenuItem(
                          text = {
                            Row(
                              verticalAlignment = Alignment.CenterVertically,
                              horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                              Icon(Icons.Rounded.Photo, contentDescription = null)
                              Text(stringResource(R.string.pick_from_album))
                            }
                          },
                          enabled = enableAddImageMenuItems,
                          colors = imageItemColors,
                          onClick = {
                            if (!isImageSupported) {
                              onModelNotSupportImage()
                              showAddContentMenu = false
                              return@DropdownMenuItem
                            }
                            if (isImageLimitExceededForModel) {
                              onImageLimitExceeded()
                              showAddContentMenu = false
                              return@DropdownMenuItem
                            }
                            // Launch the photo picker and let the user choose only images.
                            pickMedia.launch(
                              PickVisualMediaRequest(
                                ActivityResultContracts.PickVisualMedia.ImageOnly
                              )
                            )
                            showAddContentMenu = false
                          },
                        )
                      }

                      // Audio related menu items.
                      if (showAudioPicker) {
                        val enableRecordAudioClipMenuItems =
                          (audioClipMessageCount + pickedAudioClips.size) < MAX_AUDIO_CLIP_COUNT
                        val isAudioSupported = selectedModel.supportAudio
                        val audioItemColors =
                          MenuDefaults.itemColors(
                            textColor =
                              if (isAudioSupported) Color.Unspecified
                              else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                            leadingIconColor =
                              if (isAudioSupported) Color.Unspecified
                              else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                          )
                        DropdownMenuItem(
                          text = {
                            Row(
                              verticalAlignment = Alignment.CenterVertically,
                              horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                              Icon(Icons.Rounded.Mic, contentDescription = null)
                              Text(stringResource(R.string.media_picker_record_audio))
                            }
                          },
                          enabled = enableRecordAudioClipMenuItems,
                          colors = audioItemColors,
                          onClick = {
                            if (!isAudioSupported) {
                              onModelNotSupportAudio()
                              showAddContentMenu = false
                              return@DropdownMenuItem
                            }
                            // Check permission
                            when {
                              PermissionAccessTracker.isPermissionGranted(
                                context,
                                PermissionAccessKind.MICROPHONE,
                              ) -> {
                                handleClickRecordAudioClip()
                              }
                              PermissionAccessTracker.isPermissionDenied(
                                context,
                                PermissionAccessKind.MICROPHONE,
                              ) -> {
                                showAddContentMenu = false
                                deniedPermissionKind = PermissionAccessKind.MICROPHONE
                              }
                              else -> {
                                recordAudioClipsPermissionLauncher.launch(
                                  Manifest.permission.RECORD_AUDIO
                                )
                              }
                            }
                          },
                        )

                        DropdownMenuItem(
                          text = {
                            Row(
                              verticalAlignment = Alignment.CenterVertically,
                              horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                              Icon(Icons.Rounded.AudioFile, contentDescription = null)
                              Text(stringResource(R.string.media_picker_pick_wav))
                            }
                          },
                          enabled = enableRecordAudioClipMenuItems,
                          colors = audioItemColors,
                          onClick = {
                            if (!isAudioSupported) {
                              onModelNotSupportAudio()
                              showAddContentMenu = false
                              return@DropdownMenuItem
                            }
                            showAddContentMenu = false

                            // Show file picker.
                            val intent =
                              Intent(Intent.ACTION_GET_CONTENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "audio/*"

                                // Provide a list of more specific MIME types to filter for.
                                val mimeTypes = arrayOf("audio/wav", "audio/x-wav")
                                putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)

                                // Single select.
                                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
                                  .addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                                  .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                              }
                            pickWav.launch(intent)
                          },
                        )
                      }

                      if (showTextFilePicker) {
                        DropdownMenuItem(
                          text = {
                            Row(
                              verticalAlignment = Alignment.CenterVertically,
                              horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                              Icon(Icons.AutoMirrored.Rounded.Article, contentDescription = null)
                              Text(stringResource(R.string.media_picker_import_text_file))
                            }
                          },
                          onClick = {
                            showAddContentMenu = false

                            // Show file picker for text, markdown, and PDF files.
                            val intent =
                              Intent(Intent.ACTION_GET_CONTENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "*/*"
                                val mimeTypes =
                                  arrayOf(
                                    "text/plain",
                                    "text/markdown",
                                    "text/x-markdown",
                                    "application/pdf",
                                    "text/*",
                                    "application/octet-stream",
                                  )
                                putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
                                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                                  .addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                                  .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                              }
                            pickTextFile.launch(intent)
                          },
                        )
                      }
                      // Prompt history.
                      DropdownMenuItem(
                        text = {
                          Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                          ) {
                            Icon(Icons.Rounded.History, contentDescription = null)
                            Text(stringResource(R.string.input_history))
                          }
                        },
                        onClick = {
                          showAddContentMenu = false
                          showTextInputHistorySheet = true
                        },
                      )
                    }
                  }

                  // Skills.
                  if (showSkillsPicker) {
                    OutlinedButton(
                      onClick = onSkillsClicked,
                      enabled = !inProgress && !isResettingSession && !modelInitializing,
                      contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                      val skillsLabel = stringResource(R.string.skills)
                      Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(skillsLabel)
                        Spacer(modifier = Modifier.width(4.dp))
                        Box(
                          contentAlignment = Alignment.Center,
                          modifier =
                            Modifier.background(
                                MaterialTheme.colorScheme.surfaceContainer,
                                shape = CircleShape,
                              )
                              .height(18.dp)
                              .widthIn(min = 18.dp),
                        ) {
                          Text(
                            text = skillCount.toString(),
                            style = MaterialTheme.typography.labelSmall,
                          )
                        }
                      }
                    }
                  }

                  // MCP.
                  if (showMcpPicker) {
                    OutlinedButton(
                      onClick = onMcpClicked,
                      enabled = !inProgress && !isResettingSession && !modelInitializing,
                      contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                      val mcpLabel = stringResource(R.string.mcp)
                      Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(mcpLabel)
                        Spacer(modifier = Modifier.width(4.dp))
                        Box(
                          contentAlignment = Alignment.Center,
                          modifier =
                            Modifier.background(
                                MaterialTheme.colorScheme.surfaceContainer,
                                shape = CircleShape,
                              )
                              .height(18.dp)
                              .widthIn(min = 18.dp),
                        ) {
                          Text(
                            text = mcpCount.toString(),
                            style = MaterialTheme.typography.labelSmall,
                          )
                        }
                      }
                    }
                  }

                  // Live metrics toggle.
                  if (showLiveMetricsToggle) {
                    LiveMetricsToggleButton(
                      checked = isLiveMetricsVisible,
                      enabled = enableLiveMetricsToggle,
                      showPromptLabel = showPromptLabel,
                      onToggle = {
                        onDismissLiveMetricsPrompt()
                        onToggleLiveMetrics()
                      },
                    )
                  }
                }

                // Voice input (speech-to-text) button.
                if (onStartAsrDictation != null && !(inProgress && showStopButtonWhenInProgress)) {
                  IconButton(
                    enabled =
                      !inProgress &&
                        !isResettingSession &&
                        !modelInitializing &&
                        !isContextLimitReached,
                    onClick = asrDictationActions.onStartDictation,
                  ) {
                    Icon(
                      Icons.Rounded.Mic,
                      contentDescription = stringResource(R.string.asr_dictation_start_desc),
                      tint =
                        if (asrDictationActions.isMicPermissionDenied) {
                          LocalContentColor.current.copy(alpha = 0.38f)
                        } else {
                          LocalContentColor.current
                        },
                    )
                  }
                }

                // Stop button.
                if (inProgress && showStopButtonWhenInProgress) {
                  if (!modelInitializing && !modelPreparing) {
                    IconButton(
                      onClick = onStopButtonClicked,
                      colors =
                        IconButtonDefaults.iconButtonColors(
                          containerColor = MaterialTheme.colorScheme.secondaryContainer
                        ),
                    ) {
                      Icon(
                        Icons.Rounded.Stop,
                        contentDescription = stringResource(R.string.cd_stop_icon),
                        tint = MaterialTheme.colorScheme.primary,
                      )
                    }
                  }
                }
                // Send button.
                else {
                  SendButton(
                    enabled =
                      !inProgress &&
                        !isResettingSession &&
                        !isContextLimitReached &&
                        (curMessage.isNotEmpty() ||
                          pickedAudioClips.isNotEmpty() ||
                          pickedTextFiles.isNotEmpty()),
                    onClick = {
                      var message = curMessage.trim()
                      onSendMessage(
                        createMessagesToSend(
                          pickedImages = pickedImages,
                          audioClips = pickedAudioClips,
                          textFiles = pickedTextFiles,
                          text = message,
                          availableSkills = availableSkills,
                        )
                      )
                      pickedImages = emptyList()
                      pickedAudioClips = emptyList()
                      pickedTextFiles = emptyList()
                    },
                  )
                }
              }
            }

          // Audio recorder.
          InputMode.AUDIO_RECORDER ->
            AudioRecorderPanel(
              task = task,
              onSendAudioClip = { audioData ->
                scope.launch {
                  updatePickedAudioClips(
                    listOf(AudioClip(audioData = audioData, sampleRate = SAMPLE_RATE))
                  )
                  audioRecorderSheetState.hide()
                  showAudioRecorder = false
                  onSetAudioRecorderVisible(false)
                }
              },
              onAmplitudeChanged = onAmplitudeChanged,
              onClose = {
                showAudioRecorder = false
                onSetAudioRecorderVisible(false)
              },
            )

          // Voice input.
          InputMode.ASR_DICTATION ->
            ChatAsrDictationPanel(
              uiState = asrDictationActions.uiState,
              onCancel = asrDictationActions.onCancelDictation,
              onStop = asrDictationActions.onStopDictation,
              onSend = asrDictationActions.onSendDictation,
            )
        }
      }
    }
  }

  // A bottom sheet to show the text input history to pick from.
  if (showTextInputHistorySheet) {
    TextInputHistorySheet(
      history = textInputHistory,
      onDismissed = { showTextInputHistorySheet = false },
      onHistoryItemClicked = { item ->
        onSendMessage(
          createMessagesToSend(
            pickedImages = pickedImages,
            audioClips = pickedAudioClips,
            textFiles = pickedTextFiles,
            text = item,
            availableSkills = availableSkills,
          )
        )
        pickedImages = emptyList()
        pickedAudioClips = emptyList()
        pickedTextFiles = emptyList()
        onPromoteTextInputHistoryItem(item)
      },
      onHistoryItemDeleted = onDeleteTextInputHistoryItem,
      onHistoryItemsDeleteAll = onClearTextInputHistory,
    )
  }

  if (showCameraCaptureBottomSheet) {
    ModalBottomSheet(
      sheetState = cameraCaptureSheetState,
      onDismissRequest = { showCameraCaptureBottomSheet = false },
    ) {
      val lifecycleOwner = LocalLifecycleOwner.current
      val previewUseCase = remember { Preview.Builder().build() }
      val imageCaptureUseCase = remember {
        // Try to limit the image size.
        val preferredSize = Size(512, 512)
        val resolutionStrategy =
          ResolutionStrategy(
            preferredSize,
            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
          )
        val resolutionSelector =
          ResolutionSelector.Builder()
            .setResolutionStrategy(resolutionStrategy)
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .build()

        ImageCapture.Builder().setResolutionSelector(resolutionSelector).build()
      }
      var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
      var cameraControl by remember { mutableStateOf<CameraControl?>(null) }
      val localContext = LocalContext.current
      var cameraSide by remember { mutableIntStateOf(CameraSelector.LENS_FACING_BACK) }
      val executor = remember { Executors.newSingleThreadExecutor() }

      fun rebindCameraProvider() {
        cameraProvider?.let { cameraProvider ->
          val cameraSelector = CameraSelector.Builder().requireLensFacing(cameraSide).build()
          try {
            cameraProvider.unbindAll()
            val camera =
              cameraProvider.bindToLifecycle(
                lifecycleOwner = lifecycleOwner,
                cameraSelector = cameraSelector,
                previewUseCase,
                imageCaptureUseCase,
              )
            cameraControl = camera.cameraControl
          } catch (e: Exception) {
            Log.d(TAG, "Failed to bind camera", e)
          }
        }
      }

      LaunchedEffect(Unit) {
        cameraProvider = ProcessCameraProvider.awaitInstance(localContext)
        rebindCameraProvider()
      }

      LaunchedEffect(cameraSide) { rebindCameraProvider() }

      DisposableEffect(Unit) { // Or key on lifecycleOwner if it makes more sense
        onDispose {
          cameraProvider?.unbindAll() // Unbind all use cases from the camera provider
          if (!executor.isShutdown) {
            executor.shutdown() // Shut down the executor service
          }
        }
      }

      Box(modifier = Modifier.fillMaxSize()) {
        // PreviewView for the camera feed.
        AndroidView(
          modifier = Modifier.fillMaxSize(),
          factory = { ctx ->
            PreviewView(ctx).also {
              previewUseCase.surfaceProvider = it.surfaceProvider
              rebindCameraProvider()
            }
          },
        )

        // Close button.
        IconButton(
          onClick = {
            scope.launch {
              cameraCaptureSheetState.hide()
              showCameraCaptureBottomSheet = false
            }
          },
          colors =
            IconButtonDefaults.iconButtonColors(
              containerColor = MaterialTheme.colorScheme.surfaceVariant
            ),
          modifier = Modifier.offset(x = (-8).dp, y = 8.dp).align(Alignment.TopEnd),
        ) {
          Icon(
            Icons.Rounded.Close,
            contentDescription = stringResource(R.string.cd_close_icon),
            tint = MaterialTheme.colorScheme.primary,
          )
        }

        // Button that triggers the image capture process
        IconButton(
          colors =
            IconButtonDefaults.iconButtonColors(containerColor = MaterialTheme.colorScheme.primary),
          modifier =
            Modifier.align(Alignment.BottomCenter)
              .padding(bottom = 32.dp)
              .size(size = 64.dp)
              .border(width = 2.dp, color = MaterialTheme.colorScheme.onPrimary, CircleShape),
          onClick = {
            val callback =
              object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                  try {
                    var bitmap = image.toBitmap()
                    val rotation = sensorObserver.currentRotation + image.imageInfo.rotationDegrees
                    bitmap =
                      if (rotation != 0) {
                        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                      } else bitmap
                    bitmap = resizeBitmap(originalBitmap = bitmap)
                    updatePickedImages(listOf(bitmap))
                  } catch (e: Exception) {
                    Log.e(TAG, "Failed to process image", e)
                  } finally {
                    image.close()
                    scope.launch {
                      cameraCaptureSheetState.hide()
                      showCameraCaptureBottomSheet = false
                    }
                  }
                }
              }
            imageCaptureUseCase.takePicture(executor, callback)
          },
        ) {
          Icon(
            Icons.Rounded.PhotoCamera,
            contentDescription = stringResource(R.string.cd_camera_shutter_icon),
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(36.dp),
          )
        }

        // Button that toggles the front and back camera.
        if (hasFrontCamera) {
          IconButton(
            colors =
              IconButtonDefaults.iconButtonColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer
              ),
            modifier =
              Modifier.align(Alignment.BottomEnd).padding(bottom = 40.dp, end = 32.dp).size(48.dp),
            onClick = {
              cameraSide =
                when (cameraSide) {
                  CameraSelector.LENS_FACING_BACK -> CameraSelector.LENS_FACING_FRONT
                  else -> CameraSelector.LENS_FACING_BACK
                }
            },
          ) {
            Icon(
              Icons.Rounded.FlipCameraAndroid,
              contentDescription = stringResource(R.string.cd_toggle_front_back_camera_icon),
              tint = MaterialTheme.colorScheme.onSecondaryContainer,
              modifier = Modifier.size(24.dp),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun MediaPanelCloseButton(onClicked: () -> Unit) {
  Box(
    modifier =
      Modifier.offset(x = 10.dp, y = (-10).dp)
        .clip(CircleShape)
        .background(MaterialTheme.colorScheme.surface)
        .border((1.5).dp, MaterialTheme.colorScheme.outline, CircleShape)
        .clickable { onClicked() }
  ) {
    Icon(
      Icons.Rounded.Close,
      contentDescription = stringResource(R.string.cd_delete_icon),
      modifier = Modifier.padding(3.dp).size(16.dp),
    )
  }
}

private fun handleImagesSelected(
  context: Context,
  uris: List<Uri>,
  onImagesSelected: (List<Bitmap>) -> Unit,
) {
  val images: MutableList<Bitmap> = mutableListOf()
  for (uri in uris) {
    val bitmap: Bitmap? =
      try {
        val inputStream = openSafeInputStream(context, uri)
        if (inputStream != null) {
          // Read the EXIF metadata from the picture and rotate it correctly.
          val exif = ExifInterface(inputStream)
          val orientation =
            exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
          // You MUST close the first input stream before opening another one on the same URI.
          inputStream.close()

          // The let block will now return the rotated bitmap
          decodeSampledBitmapFromUri(context, uri, 1024, 1024)?.let { originalBitmap ->
            rotateBitmap(bitmap = originalBitmap, orientation = orientation)
          }
        } else {
          null
        }
      } catch (e: Exception) {
        e.printStackTrace()
        null
      }
    if (bitmap != null) {
      images.add(bitmap)
    }
  }
  if (images.isNotEmpty()) {
    onImagesSelected(images)
  }
}

private fun handleAudioWavSelected(
  context: Context,
  uri: Uri,
  onAudioSelected: (AudioClip) -> Unit,
) {
  convertWavToMonoWithMaxSeconds(context = context, stereoUri = uri)?.let { audioClip ->
    onAudioSelected(audioClip)
  }
}

/**
 * Resizes a given Bitmap to fit within a square of a specified size, while maintaining its original
 * aspect ratio.
 */
private fun resizeBitmap(originalBitmap: Bitmap, size: Int = 1024): Bitmap {
  val originalWidth = originalBitmap.width
  val originalHeight = originalBitmap.height

  // Return the original bitmap if it's already within the specified size.
  if (originalWidth <= size && originalHeight <= size) {
    return originalBitmap
  }

  val aspectRatio: Float = originalWidth.toFloat() / originalHeight.toFloat()
  val newWidth: Int
  val newHeight: Int

  if (aspectRatio > 1) {
    // Landscape or square orientation
    newWidth = size
    newHeight = (size / aspectRatio).toInt()
  } else {
    // Portrait orientation
    newHeight = size
    newWidth = (size * aspectRatio).toInt()
  }

  Log.d(TAG, "Resizing image from $originalWidth x $originalHeight to $newWidth x $newHeight")

  // Create a new scaled bitmap using the calculated dimensions
  return originalBitmap.scale(newWidth, newHeight)
}

private fun checkFrontCamera(context: Context, callback: (Boolean) -> Unit) {
  val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
  cameraProviderFuture.addListener(
    {
      val cameraProvider = cameraProviderFuture.get()
      try {
        // Attempt to select the default front camera
        val hasFront = cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
        callback(hasFront)
      } catch (e: Exception) {
        e.printStackTrace()
        callback(false)
      }
    },
    ContextCompat.getMainExecutor(context),
  )
}

private fun createMessagesToSend(
  pickedImages: List<Bitmap>,
  audioClips: List<AudioClip>,
  textFiles: List<TextFile> = listOf(),
  text: String,
  availableSkills: List<Skill> = emptyList(),
): List<ChatMessage> {
  val messages: MutableList<ChatMessage> = mutableListOf()

  // Add image message.
  if (pickedImages.isNotEmpty()) {
    // Cap the number of image messages.
    var curPickedImages = pickedImages.toList()
    if (curPickedImages.size > MAX_IMAGE_COUNT) {
      curPickedImages = curPickedImages.subList(fromIndex = 0, toIndex = MAX_IMAGE_COUNT)
    }
    messages.add(
      ChatMessageImage(
        bitmaps = curPickedImages,
        imageBitMaps = curPickedImages.map { it.asImageBitmap() },
        side = ChatSide.USER,
      )
    )
  }

  // Add audio messages.
  var audioMessages: MutableList<ChatMessageAudioClip> = mutableListOf()
  if (audioClips.isNotEmpty()) {
    for (audioClip in audioClips) {
      audioMessages.add(
        ChatMessageAudioClip(
          audioData = audioClip.audioData,
          sampleRate = audioClip.sampleRate,
          side = ChatSide.USER,
        )
      )
    }
  }
  // Cap the number of audio messages.
  if (audioMessages.size > MAX_AUDIO_CLIP_COUNT) {
    audioMessages = audioMessages.subList(fromIndex = 0, toIndex = MAX_AUDIO_CLIP_COUNT)
  }
  messages.addAll(audioMessages)

  // Add file messages.
  for (textFile in textFiles) {
    messages.add(
      ChatMessageFile(
        name = textFile.name,
        content = textFile.content,
        sizeString = textFile.sizeString,
        uri = textFile.uri,
        side = ChatSide.USER,
        localPath = textFile.localPath,
      )
    )
  }

  if (text.isNotEmpty()) {
    val normalizedText = SlashSkillMatcher.normalizeSkillSlashes(text, availableSkills)
    messages.add(ChatMessageText(content = normalizedText, side = ChatSide.USER))
  }

  return messages
}

private suspend fun handleTextFilesSelected(
  context: Context,
  uris: List<Uri>,
  onTextFilesSelected: (List<TextFile>) -> Unit,
) {
  val textFiles: MutableList<TextFile> = mutableListOf()
  for (uri in uris) {
    try {
      var displayName: String? = null
      var fileSize: Long = -1L

      if (uri.scheme == "content") {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
          if (cursor.moveToFirst()) {
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIndex != -1) {
              displayName = cursor.getString(nameIndex)
            }
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            // The size column can be NULL for stream-based providers, in which case the size of the
            // local copy is used instead.
            if (sizeIndex != -1 && !cursor.isNull(sizeIndex)) {
              fileSize = cursor.getLong(sizeIndex)
            }
          }
        }
      }

      if (displayName.isNullOrBlank()) {
        displayName = uri.lastPathSegment?.substringAfterLast('/') ?: "file.txt"
      }

      val mimeType = if (uri.scheme == "content") context.contentResolver.getType(uri) else null
      val isPdf = (mimeType == "application/pdf") || displayName.endsWith(".pdf", ignoreCase = true)

      // Keep an app-private copy of the file so it can be reopened later (e.g. from chat history)
      // after the temporary read permission for the picked uri is gone.
      val localFile =
        copyToLocalAttachmentFile(
          context = context,
          uri = uri,
          extension =
            if (isPdf) "pdf" else displayName.substringAfterLast('.', missingDelimiterValue = ""),
        )
      if (localFile == null) {
        Log.e(TAG, "Failed to copy picked file from uri $uri")
        continue
      }

      // PDFs are attached even when no text can be extracted (e.g. scanned PDFs, or devices that
      // do not support text extraction), so their pages can still be viewed and the model can tell
      // the user that it cannot read them. See formatAttachedFilePrompt.
      val content =
        if (isPdf) {
          SandboxedPdf.extractText(context, localFile).orEmpty().also {
            if (it.isEmpty()) {
              Log.w(TAG, "No readable text extracted from PDF: $displayName")
            }
          }
        } else {
          localFile.readText(Charsets.UTF_8)
        }

      if (isPdf || content.isNotBlank()) {
        if (fileSize < 0) {
          fileSize = localFile.length()
        }
        val sizeString = fileSize.humanReadableSize(si = false)
        textFiles.add(
          TextFile(
            name = displayName,
            content = content,
            sizeString = sizeString,
            uri = uri,
            localPath = localFile.absolutePath,
          )
        )
      } else {
        localFile.delete()
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "Error reading text file from uri $uri", e)
    }
  }
  if (textFiles.isNotEmpty()) {
    onTextFilesSelected(textFiles)
  }
}

/**
 * Copies the content behind [uri] into a pending attachment file with the given [extension] in the
 * app's cache dir. Returns the copied file, or null if the uri could not be opened.
 */
private fun copyToLocalAttachmentFile(context: Context, uri: Uri, extension: String): File? {
  val inputStream = openSafeInputStream(context, uri) ?: return null
  val safeExtension = extension.filter { it.isLetterOrDigit() }.take(8)
  val fileName =
    "attachment_pending_${UUID.randomUUID()}" +
      if (safeExtension.isEmpty()) "" else ".$safeExtension"
  val file = File(context.cacheDir, fileName)
  inputStream.use { input -> file.outputStream().use { output -> input.copyTo(output) } }
  return file
}

/**
 * A private class that acts as a LifecycleObserver to monitor sensor events for a device's
 * orientation, specifically using the accelerometer.
 *
 * This observer registers for accelerometer events in `onResume` and unregisters in `onPause` to
 * conserve battery and resources. It calculates the device's rotation (0, 90, 180, -90) by checking
 * if the acceleration on the X or Y axis exceeds a threshold of 7.0 m/s^2, which corresponds to
 * gravity's pull when the device is held in a cardinal direction. A 'dead zone' is used to prevent
 * the rotation from "chattering" when the device is held at an angle between the cardinal
 * directions.
 */
private class SensorObserver(context: Context) : DefaultLifecycleObserver, SensorEventListener {
  private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
  private val accelerometer: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

  var currentRotation = 0

  override fun onResume(owner: LifecycleOwner) {
    super.onResume(owner)
    accelerometer?.let {
      sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
    }
  }

  override fun onPause(owner: LifecycleOwner) {
    super.onPause(owner)
    sensorManager.unregisterListener(this)
  }

  override fun onSensorChanged(event: SensorEvent?) {
    if (event?.sensor?.type == Sensor.TYPE_ACCELEROMETER) {
      val x = event.values[0]
      val y = event.values[1]

      // When the phone is on its side, gravity acts primarily along the x-axis.
      // When the phone is upright, gravity acts primarily along the y-axis.
      val newOrientation =
        when {
          x < -7.0 -> 90
          x > 7.0 -> -90
          y < -7.0 -> 180
          y > 7.0 -> 0
          else -> currentRotation // Keep the last known orientation
        }

      if (newOrientation != currentRotation) {
        currentRotation = newOrientation
      }
    }
  }

  override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
