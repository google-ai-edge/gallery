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

package com.google.ai.edge.gallery.ui.common

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfoUnavailableException
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.ai.edge.gallery.R
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private const val TAG = "AGLiveCameraView"
private const val FOCUS_AUTO_CANCEL_DURATION_SECONDS = 5L

/** How [LiveCameraView] processes the frames of the continuous camera stream. */
sealed interface LiveCameraFrameMode {
  /**
   * CPU path: CameraX [ImageAnalysis] delivers each frame, which is converted to an upright
   * [Bitmap] for `onBitmap` and drawn as the preview.
   */
  data object Cpu : LiveCameraFrameMode

  /**
   * GPU path: the CameraX [Preview] renders the frames to a surface, with no per-frame CPU work,
   * and `onBitmap` is not called. While paused with `skipFramesWhilePaused`, the frames go to a
   * surface that drops them on the CPU instead, which rebinds the camera on each switch.
   *
   * @property surfaceProvider Provides the surface for the frames, e.g. one that passes them to an
   *   OpenGL pipeline. When `null`, they are shown by a hardware [PreviewView]. Pass the same
   *   instance across recompositions, as a new one rebinds the camera.
   */
  data class Gpu(val surfaceProvider: Preview.SurfaceProvider? = null) : LiveCameraFrameMode
}

/**
 * Displays a live camera feed and delivers its frames to [onBitmap] or, in
 * [LiveCameraFrameMode.Gpu], to a surface, with optional support for taking high-resolution still
 * photos on demand and focusing on specific normalized coordinates.
 *
 * @param modifier [Modifier] applied to the preview container when [renderPreview] is `true`.
 * @param onBitmap Called for each frame from the continuous camera stream in
 *   [LiveCameraFrameMode.Cpu]. The caller must call `imageProxy.close()` when done processing the
 *   frame.
 * @param preferredSize Target resolution (in pixels) for the continuous camera stream delivered to
 *   [onBitmap] (e.g., `1080` for 1080p).
 * @param photoCapturePreferredSize Optional target resolution (in pixels) for still photo captures
 *   (e.g., `3840` for 4K). Useful for capturing high-res photos while keeping the continuous camera
 *   stream ([onBitmap]) at a lower resolution. When `null`, still photo capture is disabled.
 * @param onPhotoCaptureProviderChanged Provides a suspend function that can be called to capture a
 *   single high-res photo at [photoCapturePreferredSize], or `null` when photo capture is disabled
 *   or the camera is not active.
 * @param onFocusPointControllerChanged Provides a function that focuses and meters the camera on a
 *   point, normalized to `[0, 1]` on the upright camera frame (top-left origin), or cancels that
 *   when passed `null`. Provides `null` when the camera is not active.
 * @param outputImageFormat Pixel format of the raw [ImageProxy] passed to [onBitmap] (the [Bitmap]
 *   passed to [onBitmap] and returned by the photo capture function is always `ARGB_8888`).
 * @param renderPreview Whether to draw the camera preview on screen. Set to `false` if you render
 *   the preview yourself (for example, on a custom OpenGL surface). Has no effect in
 *   [LiveCameraFrameMode.Gpu] with a surface provider, which renders the frames.
 * @param cameraSelector Which camera to use (e.g., front or back camera).
 * @param isPaused When `true`, freezes the on-screen preview (and skips frame decoding if
 *   [skipFramesWhilePaused] is also `true`).
 * @param onError Optional callback invoked if the camera fails to start.
 * @param fallBackToAvailableCamera When `true`, falls back to another available camera if
 *   [cameraSelector] is not available on the device.
 * @param skipFramesWhilePaused When `true` and [isPaused] is `true`, drops incoming camera frames
 *   immediately without decoding them into bitmaps. In [LiveCameraFrameMode.Gpu], the frames then
 *   bypass the surface provider and the preview entirely, so they never wait on GPU work. Use this
 *   while other GPU work (e.g. LLM inference) runs, since some camera drivers stop delivering
 *   frames when a GPU consumer holds their buffers for seconds. Each switch rebinds the camera,
 *   which interrupts the stream for about a second.
 * @param frameMode Whether frames are processed on the CPU or stay on the GPU.
 */
@Composable
fun LiveCameraView(
  modifier: Modifier = Modifier,
  onBitmap: (Bitmap, ImageProxy) -> Unit = { _, imageProxy -> imageProxy.close() },
  preferredSize: Int = 500,
  photoCapturePreferredSize: Int? = null,
  onPhotoCaptureProviderChanged: ((suspend () -> Bitmap?)?) -> Unit = {},
  onFocusPointControllerChanged: (((Offset?) -> Unit)?) -> Unit = {},
  @ImageAnalysis.OutputImageFormat
  outputImageFormat: Int = ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888,
  renderPreview: Boolean = true,
  cameraSelector: CameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA,
  isPaused: Boolean = false,
  onError: (() -> Unit)? = null,
  fallBackToAvailableCamera: Boolean = false,
  skipFramesWhilePaused: Boolean = false,
  frameMode: LiveCameraFrameMode = LiveCameraFrameMode.Cpu,
  onPermissionDeniedChanged: (Boolean) -> Unit = {},
  permissionDeniedContent: (@Composable () -> Unit)? = null,
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val flowTrackerVersion by PermissionAccessTracker.observeStateVersion(context).collectAsState()
  val snapshotTrackerVersion = PermissionAccessTracker.currentStateVersion(context)
  var isPermissionGranted by remember {
    mutableStateOf(
      PermissionAccessTracker.isPermissionGranted(context, PermissionAccessKind.CAMERA)
    )
  }
  var isPermissionDenied by remember {
    mutableStateOf(
      !PermissionAccessTracker.isPermissionGranted(context, PermissionAccessKind.CAMERA) &&
        !PermissionAccessTracker.shouldRequestRuntimePermission(
          context,
          PermissionAccessKind.CAMERA,
        )
    )
  }
  val frameSurfaceProvider = (frameMode as? LiveCameraFrameMode.Gpu)?.surfaceProvider
  val useHardwarePreview =
    renderPreview &&
      frameMode is LiveCameraFrameMode.Gpu &&
      frameSurfaceProvider == null &&
      !isPermissionDenied
  val previewView =
    remember(context, useHardwarePreview) {
      if (useHardwarePreview) {
        PreviewView(context).apply {
          // Use TextureView (COMPATIBLE) rather than SurfaceView (PERFORMANCE) so a sibling
          // SurfaceView hidden with alpha(0f) cannot occlude the live camera preview in the
          // sub-window layer.
          implementationMode = PreviewView.ImplementationMode.COMPATIBLE
          scaleType = PreviewView.ScaleType.FILL_CENTER
        }
      } else {
        null
      }
    }
  val previewSurfaceProvider =
    selectPreviewSurfaceProvider(
      frameMode = frameMode,
      isPaused = isPaused,
      skipFramesWhilePaused = skipFramesWhilePaused,
      hardwarePreviewSurfaceProvider = previewView?.surfaceProvider,
    )
  var imageBitmap by remember { mutableStateOf<ImageBitmap?>(null) }
  var cameraProvider: ProcessCameraProvider? by remember { mutableStateOf(null) }
  var isPermissionRequestInFlight by remember { mutableStateOf(false) }
  var hasAttemptedPermissionRequest by remember { mutableStateOf(false) }
  val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
  // The photo capture function of the currently bound camera, or null if there is none.
  var photoCaptureProvider by remember { mutableStateOf<(suspend () -> Bitmap?)?>(null) }
  // The focus point controller of the currently bound camera, or null if there is none.
  var focusPointController by remember { mutableStateOf<((Offset?) -> Unit)?>(null) }

  val currentOnBitmap by rememberUpdatedState(onBitmap)
  val currentOnPhotoCaptureProviderChanged by rememberUpdatedState(onPhotoCaptureProviderChanged)
  val currentOnFocusPointControllerChanged by rememberUpdatedState(onFocusPointControllerChanged)
  val currentIsPaused by rememberUpdatedState(isPaused)
  val currentRenderPreview by rememberUpdatedState(renderPreview)
  val currentSkipFramesWhilePaused by rememberUpdatedState(skipFramesWhilePaused)
  val currentOnError by rememberUpdatedState(onError)
  val currentOnPermissionDeniedChanged by rememberUpdatedState(onPermissionDeniedChanged)

  LaunchedEffect(isPermissionDenied) { currentOnPermissionDeniedChanged(isPermissionDenied) }

  LaunchedEffect(renderPreview, frameMode) {
    if (!renderPreview || frameMode != LiveCameraFrameMode.Cpu) {
      imageBitmap = null
    }
  }

  // Reports the provider whenever it changes, and also to a new callback instance passed in by a
  // recomposition, which would otherwise never learn about an already bound camera.
  LaunchedEffect(photoCaptureProvider, onPhotoCaptureProviderChanged) {
    onPhotoCaptureProviderChanged(photoCaptureProvider)
  }
  LaunchedEffect(focusPointController, onFocusPointControllerChanged) {
    onFocusPointControllerChanged(focusPointController)
  }

  val onBitmapFn: (Bitmap, ImageProxy) -> Unit = { bitmap, imageProxy ->
    if (currentRenderPreview && !currentIsPaused) {
      imageBitmap = bitmap.asImageBitmap()
    }
    currentOnBitmap(bitmap, imageProxy)
  }

  suspend fun bindCamera() {
    cameraProvider =
      startCamera(
        context = context,
        lifecycleOwner = lifecycleOwner,
        cameraExecutor = cameraExecutor,
        onBitmap = onBitmapFn,
        preferredSize = preferredSize,
        photoCapturePreferredSize = photoCapturePreferredSize,
        onPhotoCaptureProviderChanged = { photoCaptureProvider = it },
        onFocusPointControllerChanged = { focusPointController = it },
        outputImageFormat = outputImageFormat,
        cameraSelector = cameraSelector,
        fallBackToAvailableCamera = fallBackToAvailableCamera,
        enableImageAnalysis = frameMode == LiveCameraFrameMode.Cpu,
        previewSurfaceProvider = previewSurfaceProvider,
        shouldSkipFrame = { currentSkipFramesWhilePaused && currentIsPaused },
        onError = currentOnError,
      )
  }

  fun unbindCameraForDeniedPermission() {
    photoCaptureProvider = null
    focusPointController = null
    cameraProvider?.unbindAll()
    cameraProvider = null
    imageBitmap = null
    isPermissionGranted = false
    isPermissionDenied = true
  }

  fun syncCameraPermissionState() {
    when {
      PermissionAccessTracker.isPermissionGranted(context, PermissionAccessKind.CAMERA) -> {
        isPermissionDenied = false
        isPermissionGranted = true
      }
      !PermissionAccessTracker.shouldRequestRuntimePermission(
        context,
        PermissionAccessKind.CAMERA,
      ) -> {
        unbindCameraForDeniedPermission()
      }
      isPermissionGranted -> {
        // Permission was revoked or switched to "Ask every time" outside the app; unbind and
        // reset so the effect requests permission again.
        photoCaptureProvider = null
        focusPointController = null
        cameraProvider?.unbindAll()
        cameraProvider = null
        imageBitmap = null
        isPermissionGranted = false
        hasAttemptedPermissionRequest = false
      }
    }
  }

  val liveCameraPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
      permissionGranted ->
      if (isPermissionRequestInFlight) {
        isPermissionRequestInFlight = false
        PermissionAccessTracker.onPermissionRequestFinished()
      }
      PermissionAccessTracker.onPermissionResult(
        context,
        Manifest.permission.CAMERA,
        permissionGranted,
      )
      val effectiveGranted =
        permissionGranted &&
          PermissionAccessTracker.isPermissionGranted(context, PermissionAccessKind.CAMERA)
      isPermissionDenied = !effectiveGranted
      isPermissionGranted = effectiveGranted
    }

  val isAnyPermissionRequestInFlight = PermissionAccessTracker.isPermissionRequestInFlight()

  LaunchedEffect(
    isPermissionGranted,
    isPermissionDenied,
    hasAttemptedPermissionRequest,
    isAnyPermissionRequestInFlight,
  ) {
    when {
      PermissionAccessTracker.isPermissionGranted(context, PermissionAccessKind.CAMERA) -> {
        isPermissionDenied = false
        isPermissionGranted = true
      }
      !PermissionAccessTracker.shouldRequestRuntimePermission(
        context,
        PermissionAccessKind.CAMERA,
      ) || hasAttemptedPermissionRequest -> {
        if (!isPermissionRequestInFlight) {
          unbindCameraForDeniedPermission()
        }
      }
      !isPermissionRequestInFlight && !isAnyPermissionRequestInFlight -> {
        isPermissionRequestInFlight = true
        hasAttemptedPermissionRequest = true
        PermissionAccessTracker.onPermissionRequestStarted()
        try {
          liveCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        } catch (e: RuntimeException) {
          isPermissionRequestInFlight = false
          PermissionAccessTracker.onPermissionRequestFinished()
          throw e
        }
      }
    }
  }

  LaunchedEffect(
    cameraSelector,
    preferredSize,
    photoCapturePreferredSize,
    outputImageFormat,
    fallBackToAvailableCamera,
    frameMode,
    previewView,
    previewSurfaceProvider,
    isPermissionGranted,
  ) {
    if (
      isPermissionGranted &&
        PermissionAccessTracker.isPermissionGranted(context, PermissionAccessKind.CAMERA)
    ) {
      bindCamera()
    }
  }

  LaunchedEffect(flowTrackerVersion, snapshotTrackerVersion) { syncCameraPermissionState() }

  LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
    syncCameraPermissionState()
    // Returning from Settings after clearing a session denial (e.g. switching to "Ask every time")
    // resets the local denial so the permission effect requests CAMERA once on resume.
    if (
      isPermissionDenied &&
        PermissionAccessTracker.shouldRequestRuntimePermission(context, PermissionAccessKind.CAMERA)
    ) {
      isPermissionDenied = false
      hasAttemptedPermissionRequest = false
    }
  }

  DisposableEffect(Unit) {
    onDispose {
      if (isPermissionRequestInFlight) {
        isPermissionRequestInFlight = false
        PermissionAccessTracker.onPermissionRequestFinished()
      }
      // Effects no longer run after disposal, so the callback is told directly.
      currentOnPhotoCaptureProviderChanged(null)
      currentOnFocusPointControllerChanged(null)
      cameraProvider?.unbindAll()
      cameraExecutor.shutdown()
    }
  }

  // Camera live view.
  if (renderPreview) {
    Box(modifier = modifier.background(Color.Black)) {
      if (previewView != null) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
      } else {
        val ib = imageBitmap
        if (ib != null) {
          Canvas(modifier = Modifier.fillMaxSize()) {
            val bitmapWidth = ib.width.toFloat()
            val bitmapHeight = ib.height.toFloat()
            val canvasWidth = size.width
            val canvasHeight = size.height

            // Calculate the scale to fill the canvas while maintaining aspect ratio
            val scale: Float =
              if (bitmapWidth / bitmapHeight > canvasWidth / canvasHeight) {
                canvasHeight / bitmapHeight
              } else {
                canvasWidth / bitmapWidth
              }

            // Calculate the source rectangle (what to draw from the bitmap)
            val srcLeft = (bitmapWidth - canvasWidth / scale) / 2
            val srcTop = (bitmapHeight - canvasHeight / scale) / 2
            val srcRight = srcLeft + canvasWidth / scale
            val srcBottom = srcTop + canvasHeight / scale
            val srcRect = Rect(srcLeft, srcTop, srcRight, srcBottom)

            // The destination rectangle is the entire canvas
            val dstRect = Rect(0f, 0f, canvasWidth, canvasHeight)

            // Draw the bitmap with the calculated source and destination rectangles
            drawImage(
              image = ib,
              srcOffset = IntOffset(srcRect.topLeft.x.toInt(), srcRect.topLeft.y.toInt()),
              srcSize = IntSize(srcRect.width.toInt(), srcRect.height.toInt()),
              dstOffset = IntOffset(dstRect.topLeft.x.toInt(), dstRect.topLeft.y.toInt()),
              dstSize = IntSize(dstRect.width.toInt(), dstRect.height.toInt()),
            )
          }
        }
      }
      if (isPermissionDenied) {
        permissionDeniedContent?.invoke()
      }
    }
  }
}

/**
 * Asynchronously initializes and binds the camera's [ImageAnalysis] stream and optional
 * high-resolution [ImageCapture] use case to [lifecycleOwner].
 */
private suspend fun startCamera(
  context: Context,
  lifecycleOwner: LifecycleOwner,
  cameraExecutor: Executor,
  onBitmap: (Bitmap, ImageProxy) -> Unit,
  preferredSize: Int,
  photoCapturePreferredSize: Int?,
  onPhotoCaptureProviderChanged: ((suspend () -> Bitmap?)?) -> Unit,
  onFocusPointControllerChanged: (((Offset?) -> Unit)?) -> Unit,
  @ImageAnalysis.OutputImageFormat outputImageFormat: Int,
  cameraSelector: CameraSelector,
  fallBackToAvailableCamera: Boolean,
  enableImageAnalysis: Boolean,
  previewSurfaceProvider: Preview.SurfaceProvider?,
  shouldSkipFrame: () -> Boolean,
  onError: (() -> Unit)? = null,
): ProcessCameraProvider {
  val cameraProvider = ProcessCameraProvider.awaitInstance(context)

  val effectiveCameraSelector =
    if (fallBackToAvailableCamera) {
      resolveAvailableCameraSelector(cameraProvider, cameraSelector)
    } else {
      cameraSelector
    }

  val frameRotationDegrees = AtomicInteger(0)

  val preview = previewSurfaceProvider?.let { surfaceProvider ->
    Preview.Builder().setResolutionSelector(buildResolutionSelector(preferredSize)).build().also {
      it.surfaceProvider = surfaceProvider
    }
  }

  val imageAnalysis =
    if (enableImageAnalysis) {
      ImageAnalysis.Builder()
        .setResolutionSelector(buildResolutionSelector(preferredSize))
        .setOutputImageFormat(outputImageFormat)
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .build()
        .also {
          it.setAnalyzer(cameraExecutor) { imageProxy ->
            frameRotationDegrees.set(imageProxy.imageInfo.rotationDegrees)
            // When paused (e.g. during LLM inference), avoid any bitmap decoding or CPU overhead.
            if (shouldSkipFrame()) {
              imageProxy.close()
              return@setAnalyzer
            }

            val bitmap = imageProxyToUprightBitmapOrNull(imageProxy, effectiveCameraSelector)
            if (bitmap == null) {
              // An unclosed ImageProxy would stall the camera stream.
              imageProxy.close()
              return@setAnalyzer
            }
            // The caller is responsible for calling `.close()` on imageProxy when done processing.
            onBitmap(bitmap, imageProxy)
          }
        }
    } else {
      null
    }

  val imageCapture = photoCapturePreferredSize?.let { size ->
    ImageCapture.Builder()
      .setResolutionSelector(buildResolutionSelector(size))
      .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
      .build()
  }

  try {
    cameraProvider.unbindAll()
    val useCases = listOfNotNull(preview, imageAnalysis, imageCapture).toTypedArray()
    val camera = cameraProvider.bindToLifecycle(lifecycleOwner, effectiveCameraSelector, *useCases)
    val targetRotation = imageAnalysis?.targetRotation ?: preview?.targetRotation ?: 0
    // The rotation of the frames, as ImageAnalysis reports it, until the first frame arrives.
    frameRotationDegrees.set(camera.cameraInfo.getSensorRotationDegrees(targetRotation))
    onPhotoCaptureProviderChanged(
      imageCapture?.let { capture ->
        { capturePhoto(capture, cameraExecutor, effectiveCameraSelector) }
      }
    )
    val meteringUseCase: UseCase? = imageAnalysis ?: preview
    onFocusPointControllerChanged { uprightPoint ->
      updateCameraFocusPoint(
        camera = camera,
        meteringUseCase = meteringUseCase,
        uprightPoint = uprightPoint,
        rotationDegrees = frameRotationDegrees.get(),
        effectiveCameraSelector = effectiveCameraSelector,
      )
    }
  } catch (exc: Exception) {
    // unbindAll() above may already have unbound the previously bound camera.
    onPhotoCaptureProviderChanged(null)
    onFocusPointControllerChanged(null)
    Log.e(TAG, "Failed to start camera", exc)
    Toast.makeText(context, R.string.camera_init_failed, Toast.LENGTH_LONG).show()
    onError?.invoke()
  }
  return cameraProvider
}

/**
 * Focuses and meters the camera on [uprightPoint], normalized on the upright camera frame, or
 * cancels focus and metering if it is `null`.
 */
private fun updateCameraFocusPoint(
  camera: Camera,
  meteringUseCase: UseCase?,
  uprightPoint: Offset?,
  rotationDegrees: Int,
  effectiveCameraSelector: CameraSelector,
) {
  if (uprightPoint == null) {
    val unused = camera.cameraControl.cancelFocusAndMetering()
    return
  }
  val isFrontCamera = effectiveCameraSelector == CameraSelector.DEFAULT_FRONT_CAMERA
  val sensorPoint =
    uprightToSensorNormalizedPoint(
      uprightPoint = uprightPoint,
      rotationDegrees = rotationDegrees,
      isFrontCamera = isFrontCamera,
    )
  val meteringPointFactory =
    try {
      if (meteringUseCase != null) {
        SurfaceOrientedMeteringPointFactory(1f, 1f, meteringUseCase)
      } else {
        SurfaceOrientedMeteringPointFactory(1f, 1f)
      }
    } catch (e: IllegalStateException) {
      SurfaceOrientedMeteringPointFactory(1f, 1f)
    }
  val meteringPoint = meteringPointFactory.createPoint(sensorPoint.x, sensorPoint.y)
  val action =
    FocusMeteringAction.Builder(meteringPoint)
      .setAutoCancelDuration(FOCUS_AUTO_CANCEL_DURATION_SECONDS, TimeUnit.SECONDS)
      .build()
  val unused = camera.cameraControl.startFocusAndMetering(action)
}

/**
 * Converts a normalized point on the upright bitmap produced by [imageProxyToUprightBitmap] to
 * normalized sensor coordinates.
 */
@VisibleForTesting
internal fun uprightToSensorNormalizedPoint(
  uprightPoint: Offset,
  rotationDegrees: Int,
  isFrontCamera: Boolean,
): Offset {
  val clampedX = uprightPoint.x.coerceIn(0f, 1f)
  val clampedY = uprightPoint.y.coerceIn(0f, 1f)
  // Undo the horizontal mirror applied after rotation for the front camera.
  val rotatedX = if (isFrontCamera) 1f - clampedX else clampedX
  val rotatedY = clampedY
  // Undo the clockwise rotation by rotationDegrees.
  return when (rotationDegrees) {
    90 -> Offset(rotatedY, 1f - rotatedX)
    180 -> Offset(1f - rotatedX, 1f - rotatedY)
    270 -> Offset(1f - rotatedY, rotatedX)
    else -> Offset(rotatedX, rotatedY)
  }
}

/**
 * Builds a [ResolutionSelector] targeting a square bounding box of `preferredSize x preferredSize`,
 * preferring the closest supported camera resolution at or below that bound before falling back to
 * higher resolutions.
 *
 * The aspect ratio is pinned to 4:3 (where the camera supports it) so that [ImageAnalysis] and
 * [ImageCapture] cover the same field of view even though they use different resolutions. Without
 * it, each use case could settle on a different aspect ratio for its size bound.
 */
private fun buildResolutionSelector(preferredSize: Int): ResolutionSelector =
  ResolutionSelector.Builder()
    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
    .setResolutionStrategy(
      ResolutionStrategy(
        Size(preferredSize, preferredSize),
        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
      )
    )
    .build()

/**
 * Takes a single in-memory picture using [imageCapture] and decodes it into an upright [Bitmap],
 * returning `null` if capture or decoding fails.
 */
private suspend fun capturePhoto(
  imageCapture: ImageCapture,
  cameraExecutor: Executor,
  effectiveCameraSelector: CameraSelector,
): Bitmap? {
  val image = awaitCapturedImage(imageCapture, cameraExecutor) ?: return null
  return try {
    // Decoding a high-res photo is slow, so it must not run on cameraExecutor, where it would
    // hold up the frames of the continuous camera stream.
    withContext(Dispatchers.Default) {
      ensureActive()
      val bitmap = imageProxyToUprightBitmapOrNull(image, effectiveCameraSelector)
      // Nobody receives the bitmap if the caller was cancelled in the meantime.
      if (!isActive) bitmap?.recycle()
      bitmap
    }
  } finally {
    image.close()
  }
}

/**
 * Takes a single in-memory picture using [imageCapture], returning `null` if the capture fails. The
 * caller must close the returned [ImageProxy].
 */
private suspend fun awaitCapturedImage(
  imageCapture: ImageCapture,
  cameraExecutor: Executor,
): ImageProxy? = suspendCancellableCoroutine { continuation ->
  fun onCaptureNotStarted(e: RuntimeException) {
    Log.w(TAG, "High-res image capture could not be started", e)
    continuation.resume(null) { _, _, _ -> }
  }
  try {
    imageCapture.takePicture(
      cameraExecutor,
      object : ImageCapture.OnImageCapturedCallback() {
        override fun onCaptureSuccess(image: ImageProxy) {
          // Closes the image if the caller was cancelled and so never receives it.
          continuation.resume(image) { _, undelivered, _ -> undelivered?.close() }
        }

        override fun onError(exception: ImageCaptureException) {
          Log.w(TAG, "High-res image capture failed", exception)
          continuation.resume(null) { _, _, _ -> }
        }
      },
    )
  } catch (e: IllegalStateException) {
    // The use case is no longer bound to a camera.
    onCaptureNotStarted(e)
  } catch (e: RejectedExecutionException) {
    // cameraExecutor has already been shut down.
    onCaptureNotStarted(e)
  }
}

/**
 * Converts [imageProxy] to an upright [Bitmap] like [imageProxyToUprightBitmap], returning `null`
 * if the image cannot be converted.
 */
private fun imageProxyToUprightBitmapOrNull(
  imageProxy: ImageProxy,
  effectiveCameraSelector: CameraSelector,
): Bitmap? =
  try {
    imageProxyToUprightBitmap(imageProxy, effectiveCameraSelector)
  } catch (e: IllegalArgumentException) {
    // ImageProxy.toBitmap() does not support the image format.
    Log.e(TAG, "Failed to convert camera image to a bitmap", e)
    null
  } catch (e: UnsupportedOperationException) {
    // ImageProxy.toBitmap() failed to convert the image.
    Log.e(TAG, "Failed to convert camera image to a bitmap", e)
    null
  }

/**
 * Converts [imageProxy] to a [Bitmap], applying [ImageProxy.getImageInfo] rotation degrees so the
 * returned image is upright and mirroring horizontally when using the front camera.
 */
private fun imageProxyToUprightBitmap(
  imageProxy: ImageProxy,
  effectiveCameraSelector: CameraSelector,
): Bitmap {
  var bitmap = imageProxy.toBitmap()
  val rotation = imageProxy.imageInfo.rotationDegrees
  val matrix = Matrix()
  if (rotation != 0) {
    matrix.postRotate(rotation.toFloat())
  }
  if (effectiveCameraSelector == CameraSelector.DEFAULT_FRONT_CAMERA) {
    matrix.postScale(-1f, 1f)
  }
  if (!matrix.isIdentity) {
    val transformed = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    if (transformed != bitmap) {
      bitmap.recycle()
      bitmap = transformed
    }
  }
  return bitmap
}

/**
 * Returns [cameraSelector] if the device has that camera, otherwise the front or back camera,
 * whichever is available. Falls back to [cameraSelector] if neither is available.
 */
private fun resolveAvailableCameraSelector(
  cameraProvider: ProcessCameraProvider,
  cameraSelector: CameraSelector,
): CameraSelector {
  fun hasCamera(selector: CameraSelector): Boolean =
    try {
      cameraProvider.hasCamera(selector)
    } catch (e: CameraInfoUnavailableException) {
      false
    }
  return when {
    hasCamera(cameraSelector) -> cameraSelector
    cameraSelector != CameraSelector.DEFAULT_FRONT_CAMERA &&
      hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
    cameraSelector != CameraSelector.DEFAULT_BACK_CAMERA &&
      hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
    else -> cameraSelector
  }
}

/**
 * Returns the [Preview.SurfaceProvider] for the frames in [frameMode], or `null` if there is no
 * [Preview] (in [LiveCameraFrameMode.Cpu]). In [LiveCameraFrameMode.Gpu], returns
 * [FrameDroppingSurfaceProvider] if [isPaused] and [skipFramesWhilePaused], otherwise the mode's
 * surface provider, falling back to [hardwarePreviewSurfaceProvider].
 */
@VisibleForTesting
internal fun selectPreviewSurfaceProvider(
  frameMode: LiveCameraFrameMode,
  isPaused: Boolean,
  skipFramesWhilePaused: Boolean,
  hardwarePreviewSurfaceProvider: Preview.SurfaceProvider?,
): Preview.SurfaceProvider? =
  when {
    frameMode !is LiveCameraFrameMode.Gpu -> null
    isPaused && skipFramesWhilePaused -> FrameDroppingSurfaceProvider
    else -> frameMode.surfaceProvider ?: hardwarePreviewSurfaceProvider
  }

/**
 * A [Preview.SurfaceProvider] whose surface drops the camera frames on the CPU without reading
 * them, so the camera gets each buffer back right away.
 */
@VisibleForTesting
internal object FrameDroppingSurfaceProvider : Preview.SurfaceProvider {
  override fun onSurfaceRequested(request: SurfaceRequest) {
    val resolution = request.resolution
    val reader =
      ImageReader.newInstance(
        resolution.width,
        resolution.height,
        ImageFormat.PRIVATE,
        /* maxImages= */ 2,
      )
    // A thread of its own, as the main thread can be too busy to return the buffers in time. The
    // reader and the thread are released on that thread too, after which the reader ignores any
    // queued image callbacks.
    val thread = HandlerThread("FrameDropper").apply { start() }
    val handler = Handler(thread.looper)
    reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, handler)
    request.provideSurface(reader.surface, handler::post) {
      reader.close()
      thread.quitSafely()
    }
  }
}
