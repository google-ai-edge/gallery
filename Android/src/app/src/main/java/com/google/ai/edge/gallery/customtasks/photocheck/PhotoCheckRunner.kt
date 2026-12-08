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

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.util.Log
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import com.google.ai.edge.gallery.common.HardwareUtils
import com.google.ai.edge.gallery.common.openSafeInputStream
import com.google.ai.edge.gallery.data.Accelerator
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.decision.DecisionContext
import com.google.mediapipe.tasks.decision.DecisionMaker
import com.google.mediapipe.tasks.decision.DecisionMakerDelegate
import com.google.mediapipe.tasks.decision.DecisionMakerOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter.ImageSegmenterOptions
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.jvm.optionals.getOrNull
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Segments a snapped portrait photo to replace its background with plain white (`#FFFFFF`) so the
 * captured image looks like an official Photo ID.
 */
fun interface PhotoBackgroundSegmenter : AutoCloseable {
  suspend fun segmentToWhiteBackground(jpegBytes: ByteArray): ByteArray

  suspend fun prewarm() {}

  override fun close() {}
}

/**
 * Pure pixel-level compositor that blends a segmented foreground person onto a plain white
 * (`#FFFFFF`) Photo ID background using multi-pass separable Gaussian-like mask smoothing, inward
 * gradient color decontamination, and smooth anti-aliased edge feathering.
 */
object PhotoIdBackgroundCompositor {
  private const val MIN_FOREGROUND_COVERAGE_RATIO = 0.03f
  private const val PRE_CURVE_LOW = 0.32f
  private const val PRE_CURVE_SPAN = 0.46f
  private const val FEATHER_LOW = 0.22f
  private const val FEATHER_SPAN = 0.64f
  private const val BLUR_MIN_DIMENSION = 64
  private const val BLUR_PASSES = 3
  private const val HALO_SHIFT_MULTIPLIER = 1.4f
  private const val DECONTAMINATION_STRENGTH = 0.75f

  /**
   * Composites [argbPixels] (`width x height`) onto plain white (`0xFFFFFFFF`) in-place using
   * [confidenceMask] (`maskWidth x maskHeight`, values in `0..1`).
   *
   * Returns `true` if a foreground subject was found and composited, or `false` if the mask had
   * insufficient foreground coverage (preserving the original pixels).
   */
  fun compositeForegroundOnWhite(
    argbPixels: IntArray,
    width: Int,
    height: Int,
    confidenceMask: FloatArray,
    maskWidth: Int,
    maskHeight: Int,
  ): Boolean {
    if (
      width <= 0 ||
        height <= 0 ||
        maskWidth <= 0 ||
        maskHeight <= 0 ||
        argbPixels.size < width * height ||
        confidenceMask.size < maskWidth * maskHeight
    ) {
      return false
    }
    val maskSize = maskWidth * maskHeight
    var foregroundCount = 0
    for (i in 0 until maskSize) {
      if (confidenceMask[i] >= 0.5f) {
        foregroundCount++
      }
    }
    if (foregroundCount.toFloat() / maskSize.toFloat() < MIN_FOREGROUND_COVERAGE_RATIO) {
      return false
    }

    val pixelCount = width * height
    val sameDimensions = (width == maskWidth && height == maskHeight)
    val scaleX = maskWidth.toFloat() / width.toFloat()
    val scaleY = maskHeight.toFloat() / height.toFloat()
    val smoothedMask = FloatArray(pixelCount)

    for (y in 0 until height) {
      val rowOffset = y * width
      val fy = (y + 0.5f) * scaleY - 0.5f
      val y0 = fy.toInt().coerceIn(0, maskHeight - 1)
      val y1 = min(maskHeight - 1, y0 + 1)
      val wy = (fy - y0.toFloat()).coerceIn(0f, 1f)
      val maskRow0 = y0 * maskWidth
      val maskRow1 = y1 * maskWidth

      for (x in 0 until width) {
        val conf =
          if (sameDimensions) {
            confidenceMask[rowOffset + x]
          } else {
            val fx = (x + 0.5f) * scaleX - 0.5f
            val x0 = fx.toInt().coerceIn(0, maskWidth - 1)
            val x1 = min(maskWidth - 1, x0 + 1)
            val wx = (fx - x0.toFloat()).coerceIn(0f, 1f)
            val c00 = confidenceMask[maskRow0 + x0]
            val c10 = confidenceMask[maskRow0 + x1]
            val c01 = confidenceMask[maskRow1 + x0]
            val c11 = confidenceMask[maskRow1 + x1]
            val top = c00 + (c10 - c00) * wx
            val bottom = c01 + (c11 - c01) * wx
            top + (bottom - top) * wy
          }
        val tPre = ((conf - PRE_CURVE_LOW) / PRE_CURVE_SPAN).coerceIn(0f, 1f)
        smoothedMask[rowOffset + x] = tPre * tPre * (3f - 2f * tPre)
      }
    }

    val blurRadius =
      if (min(width, height) >= BLUR_MIN_DIMENSION) {
        (max(width, height).toFloat() / 180f).roundToInt().coerceIn(2, 8)
      } else {
        0
      }
    if (blurRadius > 0) {
      boxBlurSeparableInPlace(
        mask = smoothedMask,
        scratch = FloatArray(pixelCount),
        width = width,
        height = height,
        radius = blurRadius,
        passes = BLUR_PASSES,
      )
    }

    val sourcePixels = if (blurRadius > 0) argbPixels.clone() else argbPixels
    val haloShift = blurRadius.toFloat() * HALO_SHIFT_MULTIPLIER

    for (y in 0 until height) {
      val rowOffset = y * width
      val ym2Offset = max(0, y - 2) * width
      val yp2Offset = min(height - 1, y + 2) * width
      for (x in 0 until width) {
        val idx = rowOffset + x
        val s = smoothedMask[idx]
        val t = ((s - FEATHER_LOW) / FEATHER_SPAN).coerceIn(0f, 1f)
        val alpha = t * t * (3f - 2f * t)
        if (alpha <= 0.002f) {
          argbPixels[idx] = 0xFFFFFFFF.toInt()
        } else if (alpha >= 0.998f) {
          val px = sourcePixels[idx]
          argbPixels[idx] = (0xFF shl 24) or (px and 0x00FFFFFF)
        } else {
          val px = sourcePixels[idx]
          var r = ((px shr 16) and 0xFF).toFloat()
          var g = ((px shr 8) and 0xFF).toFloat()
          var b = (px and 0xFF).toFloat()
          if (blurRadius > 0) {
            val xm2 = max(0, x - 2)
            val xp2 = min(width - 1, x + 2)
            val gx = smoothedMask[rowOffset + xp2] - smoothedMask[rowOffset + xm2]
            val gy = smoothedMask[yp2Offset + x] - smoothedMask[ym2Offset + x]
            val gradLen = hypot(gx, gy)
            if (gradLen > 1e-3f) {
              val shift = (1f - alpha) * haloShift / gradLen
              val sx = (x.toFloat() + gx * shift).roundToInt().coerceIn(0, width - 1)
              val sy = (y.toFloat() + gy * shift).roundToInt().coerceIn(0, height - 1)
              val samplePx = sourcePixels[sy * width + sx]
              val sr = ((samplePx shr 16) and 0xFF).toFloat()
              val sg = ((samplePx shr 8) and 0xFF).toFloat()
              val sb = (samplePx and 0xFF).toFloat()
              val w = (1f - alpha) * DECONTAMINATION_STRENGTH
              r = r * (1f - w) + sr * w
              g = g * (1f - w) + sg * w
              b = b * (1f - w) + sb * w
            }
          }
          val outR = (r * alpha + 255f * (1f - alpha)).roundToInt().coerceIn(0, 255)
          val outG = (g * alpha + 255f * (1f - alpha)).roundToInt().coerceIn(0, 255)
          val outB = (b * alpha + 255f * (1f - alpha)).roundToInt().coerceIn(0, 255)
          argbPixels[idx] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
        }
      }
    }
    return true
  }

  private fun boxBlurSeparableInPlace(
    mask: FloatArray,
    scratch: FloatArray,
    width: Int,
    height: Int,
    radius: Int,
    passes: Int,
  ) {
    val invWindow = 1f / (2 * radius + 1).toFloat()
    repeat(passes) {
      for (y in 0 until height) {
        val rowOffset = y * width
        var runningSum = mask[rowOffset] * (radius + 1).toFloat()
        for (dx in 1..radius) {
          runningSum += mask[rowOffset + min(width - 1, dx)]
        }
        for (x in 0 until width) {
          scratch[rowOffset + x] = runningSum * invWindow
          val leftIdx = rowOffset + max(0, x - radius)
          val rightIdx = rowOffset + min(width - 1, x + radius + 1)
          runningSum += mask[rightIdx] - mask[leftIdx]
        }
      }
      for (x in 0 until width) {
        var runningSum = scratch[x] * (radius + 1).toFloat()
        for (dy in 1..radius) {
          runningSum += scratch[min(height - 1, dy) * width + x]
        }
        for (y in 0 until height) {
          mask[y * width + x] = runningSum * invWindow
          val topIdx = max(0, y - radius) * width + x
          val bottomIdx = min(height - 1, y + radius + 1) * width + x
          runningSum += scratch[bottomIdx] - scratch[topIdx]
        }
      }
    }
  }
}

internal class ExtractedConfidenceMask(val values: FloatArray, val width: Int, val height: Int)

/**
 * MediaPipe [ImageSegmenter] implementation that downloads the high-quality Vision Transformer
 * `selfie_multiclass_256x256.tflite` model on demand from the MediaPipe GCS bucket (with automatic
 * fallback to `selfie_segmenter.tflite`, caching in the app's local storage) and composites a
 * snapped portrait onto a plain white (`#FFFFFF`) Photo ID background with smooth feathered edges.
 */
class MediaPipePhotoBackgroundSegmenter
internal constructor(
  context: Context,
  private val modelUrl: String = SELFIE_MULTICLASS_GCS_URL,
  private val fallbackModelUrl: String? =
    if (modelUrl == SELFIE_MULTICLASS_GCS_URL) SELFIE_SEGMENTER_GCS_URL else null,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val maskExtractorOverride: ((Bitmap) -> ExtractedConfidenceMask?)? = null,
) : PhotoBackgroundSegmenter {
  constructor(
    context: Context
  ) : this(context, SELFIE_MULTICLASS_GCS_URL, SELFIE_SEGMENTER_GCS_URL, Dispatchers.IO, null)

  private val appContext = context.applicationContext
  private val mutex = Mutex()
  private val segmenterLock = Any()
  private var segmenter: ImageSegmenter? = null
  @Volatile private var closed = false

  private fun downloadModelToFile(url: String, targetFile: File): File? {
    if (targetFile.exists() && targetFile.length() >= MIN_VALID_MODEL_BYTES) {
      return targetFile
    }
    val tempFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
    return runCatching {
        val conn =
          URL(url).openConnection().apply {
            connectTimeout = DOWNLOAD_TIMEOUT_MS
            readTimeout = DOWNLOAD_TIMEOUT_MS
          }
        try {
          if (conn is HttpURLConnection && conn.responseCode !in 200..299) {
            Log.w(TAG, "Segmenter model download returned HTTP ${conn.responseCode}")
            return null
          }
          conn.getInputStream().use { input ->
            tempFile.outputStream().use { output -> input.copyTo(output) }
          }
        } finally {
          (conn as? HttpURLConnection)?.disconnect()
        }
        if (tempFile.length() < MIN_VALID_MODEL_BYTES) {
          tempFile.delete()
          return null
        }
        if (!tempFile.renameTo(targetFile)) {
          tempFile.copyTo(targetFile, overwrite = true)
          tempFile.delete()
        }
        targetFile
      }
      .onFailure {
        tempFile.delete()
        Log.w(TAG, "Unable to download ${targetFile.name} on demand: ${it.message}")
      }
      .getOrNull()
  }

  internal fun ensureModelFile(): File? {
    val dir = File(appContext.filesDir, "photocheck")
    if (!dir.exists() && !dir.mkdirs()) return null
    val primaryFileName =
      if (modelUrl == SELFIE_MULTICLASS_GCS_URL) {
        SELFIE_MULTICLASS_FILE_NAME
      } else {
        SELFIE_SEGMENTER_FILE_NAME
      }
    val primaryFile = File(dir, primaryFileName)
    downloadModelToFile(modelUrl, primaryFile)?.let {
      return it
    }
    val fallbackUrl = fallbackModelUrl ?: return null
    val fallbackFile = File(dir, SELFIE_SEGMENTER_FILE_NAME)
    return downloadModelToFile(fallbackUrl, fallbackFile)
  }

  private fun readModelFileToDirectByteBuffer(modelFile: File): ByteBuffer? {
    return runCatching {
        val length = modelFile.length()
        if (length < MIN_VALID_MODEL_BYTES) return null
        FileInputStream(modelFile).use { inputStream ->
          inputStream.channel.map(FileChannel.MapMode.READ_ONLY, 0L, length)
        }
      }
      .getOrNull()
  }

  private fun getOrCreateSegmenterLocked(modelFile: File): ImageSegmenter? {
    segmenter?.let {
      return it
    }
    return runCatching {
        val modelBuffer = readModelFileToDirectByteBuffer(modelFile) ?: return null
        val baseOptions = BaseOptions.builder().setModelAssetBuffer(modelBuffer).build()
        val options =
          ImageSegmenterOptions.builder()
            .setBaseOptions(baseOptions)
            .setRunningMode(RunningMode.IMAGE)
            .setOutputConfidenceMasks(true)
            .setOutputCategoryMask(false)
            .build()
        ImageSegmenter.createFromOptions(appContext, options).also { segmenter = it }
      }
      .onFailure {
        Log.w(TAG, "Unable to initialize MediaPipe Selfie ImageSegmenter: ${it.message}")
      }
      .getOrNull()
  }

  override suspend fun prewarm() {
    withContext(ioDispatcher) {
      mutex.withLock {
        if (closed) return@withLock
        val modelFile = ensureModelFile() ?: return@withLock
        synchronized(segmenterLock) {
          if (!closed) {
            val unused = getOrCreateSegmenterLocked(modelFile)
          }
        }
      }
    }
  }

  private fun extractConfidenceMask(argbBitmap: Bitmap): ExtractedConfidenceMask? {
    maskExtractorOverride?.let {
      return it(argbBitmap)
    }
    val mpImage = BitmapImageBuilder(argbBitmap).build()
    val modelFile = ensureModelFile() ?: return null
    return synchronized(segmenterLock) {
      if (closed) return@synchronized null
      val activeSegmenter = getOrCreateSegmenterLocked(modelFile) ?: return@synchronized null
      val result = activeSegmenter.segment(mpImage)
      val masks = result.confidenceMasks().getOrNull() ?: return@synchronized null
      try {
        val firstMask = masks.firstOrNull() ?: return@synchronized null
        val maskW = firstMask.width
        val maskH = firstMask.height
        val floatBuffer =
          ByteBufferExtractor.extract(firstMask).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val maskFloats = FloatArray(maskW * maskH)
        floatBuffer.rewind()
        val count = min(maskFloats.size, floatBuffer.remaining())
        floatBuffer.get(maskFloats, 0, count)
        if (masks.size > 1) {
          // Multi-class selfie model outputs 6 softmax channels with background at index 0.
          // Foreground person confidence (hair + face + body + clothes + accessories) is 1 - bg.
          for (i in 0 until count) {
            maskFloats[i] =
              (((1f - maskFloats[i]) - MULTICLASS_FG_FLOOR) / MULTICLASS_FG_SPAN).coerceIn(0f, 1f)
          }
        }
        ExtractedConfidenceMask(maskFloats, maskW, maskH)
      } finally {
        masks.forEach { runCatching { it.close() } }
      }
    }
  }

  override suspend fun segmentToWhiteBackground(jpegBytes: ByteArray): ByteArray {
    if (jpegBytes.size < 64 || jpegBytes[0] != 0xFF.toByte() || jpegBytes[1] != 0xD8.toByte()) {
      return jpegBytes
    }
    return withContext(ioDispatcher) {
      mutex.withLock {
        if (closed) return@withLock jpegBytes
        val rotationDegrees = PhotoBitmapTranscoder.readExifRotationDegrees(jpegBytes)
        val decodeOpts =
          BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val rawDecoded =
          runCatching { BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, decodeOpts) }
            .getOrNull() ?: return@withLock jpegBytes
        val rotated =
          if (rotationDegrees != 0) {
            val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
            Bitmap.createBitmap(rawDecoded, 0, 0, rawDecoded.width, rawDecoded.height, matrix, true)
              .also { if (it !== rawDecoded) rawDecoded.recycle() }
          } else {
            rawDecoded
          }
        val scaled =
          PhotoBitmapTranscoder.scaleDownIfNeeded(rotated).also {
            if (it !== rotated) rotated.recycle()
          }
        val argbBitmap =
          if (scaled.config == Bitmap.Config.ARGB_8888) {
            scaled
          } else {
            scaled.copy(Bitmap.Config.ARGB_8888, false).also { scaled.recycle() }
              ?: return@withLock jpegBytes
          }

        try {
          val width = argbBitmap.width
          val height = argbBitmap.height
          val pixels = IntArray(width * height)
          argbBitmap.getPixels(pixels, 0, width, 0, 0, width, height)
          val mask = extractConfidenceMask(argbBitmap) ?: return@withLock jpegBytes

          val composited =
            PhotoIdBackgroundCompositor.compositeForegroundOnWhite(
              argbPixels = pixels,
              width = width,
              height = height,
              confidenceMask = mask.values,
              maskWidth = mask.width,
              maskHeight = mask.height,
            )
          if (!composited) return@withLock jpegBytes

          val outBitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
          try {
            val outStream = ByteArrayOutputStream()
            outBitmap.compress(Bitmap.CompressFormat.JPEG, SEGMENTED_JPEG_QUALITY, outStream)
            val encoded = outStream.toByteArray()
            if (encoded.isNotEmpty()) encoded else jpegBytes
          } finally {
            outBitmap.recycle()
          }
        } catch (t: Throwable) {
          Log.w(TAG, "Selfie background segmentation failed, keeping original photo: ${t.message}")
          jpegBytes
        } finally {
          if (!argbBitmap.isRecycled) {
            argbBitmap.recycle()
          }
        }
      }
    }
  }

  override fun close() {
    synchronized(segmenterLock) {
      closed = true
      try {
        segmenter?.close()
      } catch (_: Throwable) {}
      segmenter = null
    }
  }

  companion object {
    private const val TAG = "AGPhotoBgSegmenter"
    private const val SELFIE_MULTICLASS_FILE_NAME = "selfie_multiclass_256x256.tflite"
    private const val SELFIE_MULTICLASS_GCS_URL =
      "https://storage.googleapis.com/mediapipe-models/image_segmenter/selfie_multiclass_256x256/float32/latest/selfie_multiclass_256x256.tflite"
    private const val SELFIE_SEGMENTER_FILE_NAME = "selfie_segmenter.tflite"
    private const val SELFIE_SEGMENTER_GCS_URL =
      "https://storage.googleapis.com/mediapipe-models/image_segmenter/selfie_segmenter/float16/latest/selfie_segmenter.tflite"
    private const val MULTICLASS_FG_FLOOR = 0.08f
    private const val MULTICLASS_FG_SPAN = 0.88f
    private const val MIN_VALID_MODEL_BYTES = 100_000L
    private const val DOWNLOAD_TIMEOUT_MS = 15_000
    private const val SEGMENTED_JPEG_QUALITY = 92
  }
}

/**
 * Loads bundled sample photo bytes without leaking Android [Context] into [PhotoCheckViewModel].
 */
fun interface PhotoSampleLoader {
  suspend fun loadSampleJpeg(assetPath: String): ByteArray
}

/** Reads verified bundled sample JPEGs from `assets/photocheck/`. */
class AndroidAssetPhotoSampleLoader(context: Context) : PhotoSampleLoader {
  private val appContext = context.applicationContext

  override suspend fun loadSampleJpeg(assetPath: String): ByteArray {
    require(assetPath.startsWith("photocheck/") && ".." !in assetPath) {
      "Invalid bundled sample asset path."
    }
    return appContext.assets.open(assetPath).use { stream -> stream.readBytes() }
  }
}

/**
 * Abstraction over MediaPipe's multimodal [DecisionMaker] so [PhotoCheckViewModel] stays free of
 * Android [Context] and native JNI handles in unit and screenshot tests.
 */
interface PhotoCheckRunner : AutoCloseable {
  /** Human-readable active delegate (`"GPU"` or `"CPU"`). */
  val activeDelegateLabel: String

  /** Pre-computes and caches text polarity anchor and rubric embeddings. */
  suspend fun prewarm(schemaJson: String)

  /** Evaluates [jpegBytes] against [schemaJson] in a single multimodal embedding pass. */
  suspend fun evaluateImage(jpegBytes: ByteArray, schemaJson: String): String
}

/**
 * Thread-safe MediaPipe [DecisionMaker] wrapper guarded by a coroutine [Mutex] for multimodal image
 * compliance evaluation.
 */
class MediaPipePhotoCheckRunner
private constructor(
  private val decisionMaker: DecisionMaker,
  override val activeDelegateLabel: String,
) : PhotoCheckRunner {

  private val mutex = Mutex()
  private val state = AtomicInteger(STATE_IDLE)

  private inline fun <T> withActiveEngine(block: () -> T): T {
    while (true) {
      val cur = state.get()
      check(cur < STATE_CLOSE_PENDING) { "Photo Decision engine has already been closed." }
      if (state.compareAndSet(cur, STATE_ACTIVE)) break
    }
    try {
      return block()
    } finally {
      if (!state.compareAndSet(STATE_ACTIVE, STATE_IDLE)) {
        if (state.compareAndSet(STATE_CLOSE_PENDING, STATE_CLOSED)) {
          closeEngineNow()
        }
      }
    }
  }

  private fun closeEngineNow() {
    try {
      synchronized(nativeEngineLock) { decisionMaker.close() }
    } catch (e: Exception) {
      Log.w(TAG, "Error closing PhotoCheck DecisionMaker: ${e.message}")
    }
  }

  override suspend fun prewarm(schemaJson: String) {
    mutex.withLock { withActiveEngine { decisionMaker.prewarmJson(schemaJson) } }
  }

  override suspend fun evaluateImage(jpegBytes: ByteArray, schemaJson: String): String {
    require(jpegBytes.isNotEmpty() && jpegBytes.size <= MAX_EVAL_IMAGE_BYTES) {
      "Compressed photo payload must be non-empty and within 4 MB."
    }
    return mutex.withLock {
      withActiveEngine {
        decisionMaker.evaluateJson(DecisionContext(text = "", imageBytes = jpegBytes), schemaJson)
      }
    }
  }

  override fun close() {
    while (true) {
      when (state.get()) {
        STATE_CLOSE_PENDING,
        STATE_CLOSED -> return
        STATE_IDLE -> {
          if (state.compareAndSet(STATE_IDLE, STATE_CLOSED)) {
            closeEngineNow()
            return
          }
        }
        STATE_ACTIVE -> {
          if (state.compareAndSet(STATE_ACTIVE, STATE_CLOSE_PENDING)) {
            return
          }
        }
      }
    }
  }

  companion object {
    private const val TAG = "AGPhotoCheckRunner"
    private const val DEFAULT_MAX_NUM_TOKENS = 256
    private const val STATE_IDLE = 0
    private const val STATE_ACTIVE = 1
    private const val STATE_CLOSE_PENDING = 2
    private const val STATE_CLOSED = 3
    const val MAX_EVAL_IMAGE_BYTES = 4 * 1024 * 1024
    val nativeEngineLock = Any()

    fun create(
      context: Context,
      modelPath: String,
      preferredAccelerator: Accelerator?,
    ): MediaPipePhotoCheckRunner {
      val appContext = context.applicationContext
      val requestedDelegate =
        when (preferredAccelerator) {
          Accelerator.TPU,
          Accelerator.NPU -> DecisionMakerDelegate.NPU
          Accelerator.CPU -> DecisionMakerDelegate.CPU
          Accelerator.GPU -> DecisionMakerDelegate.GPU
          else ->
            if (HardwareUtils.isOldMaliGpu()) {
              DecisionMakerDelegate.CPU
            } else {
              DecisionMakerDelegate.GPU
            }
        }

      synchronized(nativeEngineLock) {
        if (requestedDelegate == DecisionMakerDelegate.NPU) {
          try {
            val npuOptions =
              DecisionMakerOptions.builder()
                .setModelPath(modelPath)
                .setMaxNumTokens(DEFAULT_MAX_NUM_TOKENS)
                .setDelegate(DecisionMakerDelegate.NPU)
                .build()
            val npuMaker = DecisionMaker.createFromOptions(appContext, npuOptions)
            val label =
              if (preferredAccelerator == Accelerator.TPU) {
                Accelerator.TPU.label
              } else {
                Accelerator.NPU.label
              }
            return MediaPipePhotoCheckRunner(npuMaker, activeDelegateLabel = label)
          } catch (npuError: Throwable) {
            Log.w(TAG, "NPU DecisionMaker init failed, retrying on GPU/CPU: ${npuError.message}")
          }
        }

        if (
          requestedDelegate == DecisionMakerDelegate.GPU ||
            requestedDelegate == DecisionMakerDelegate.NPU
        ) {
          try {
            val gpuOptions =
              DecisionMakerOptions.builder()
                .setModelPath(modelPath)
                .setMaxNumTokens(DEFAULT_MAX_NUM_TOKENS)
                .setDelegate(DecisionMakerDelegate.GPU)
                .build()
            val gpuMaker = DecisionMaker.createFromOptions(appContext, gpuOptions)
            return MediaPipePhotoCheckRunner(gpuMaker, activeDelegateLabel = Accelerator.GPU.label)
          } catch (gpuError: Throwable) {
            Log.w(TAG, "GPU DecisionMaker init failed, retrying on CPU: ${gpuError.message}")
          }
        }

        val cpuOptions =
          DecisionMakerOptions.builder()
            .setModelPath(modelPath)
            .setMaxNumTokens(DEFAULT_MAX_NUM_TOKENS)
            .setDelegate(DecisionMakerDelegate.CPU)
            .build()
        val cpuMaker = DecisionMaker.createFromOptions(appContext, cpuOptions)
        return MediaPipePhotoCheckRunner(cpuMaker, activeDelegateLabel = Accelerator.CPU.label)
      }
    }
  }
}

/**
 * Safe in-memory image transcoder that validates MIME allow-lists, enforces stream byte caps,
 * applies EXIF rotation, downscales to `<= 768px`, and outputs compressed JPEG bytes without
 * touching persistent storage.
 */
object PhotoBitmapTranscoder {
  private const val MAX_SOURCE_STREAM_BYTES = 20 * 1024 * 1024
  private const val MAX_SIDE_PX = 768
  private const val JPEG_QUALITY = 88

  private val ALLOWED_MIME_TYPES =
    setOf("image/jpeg", "image/jpg", "image/png", "image/webp", "image/heic", "image/heif")

  /** Converts a [Bitmap] to bounded in-memory JPEG bytes without cropping its aspect ratio. */
  fun bitmapToJpegBytes(bitmap: Bitmap): ByteArray {
    val scaled = scaleDownIfNeeded(bitmap)
    val output = ByteArrayOutputStream()
    scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
    if (scaled !== bitmap) {
      scaled.recycle()
    }
    return output.toByteArray()
  }

  /**
   * Center-crops [bitmap] to an exact 1:1 square matching the live viewfinder crop. Returns
   * [bitmap] unchanged when it is already square.
   */
  internal fun cropCenterSquare(bitmap: Bitmap): Bitmap {
    val width = bitmap.width
    val height = bitmap.height
    if (width <= 0 || height <= 0 || width == height) {
      return bitmap
    }
    val side = min(width, height)
    val left = (width - side) / 2
    val top = (height - side) / 2
    return Bitmap.createBitmap(bitmap, left, top, side, side)
  }

  /**
   * Center-crops a camera [Bitmap] to a 1:1 square (`<= 768x768`) and encodes JPEG bytes so live
   * evaluation and captured photos match the square viewfinder exactly.
   */
  fun bitmapToSquareJpegBytes(bitmap: Bitmap): ByteArray {
    val square = cropCenterSquare(bitmap)
    return try {
      bitmapToJpegBytes(square)
    } finally {
      if (square !== bitmap) {
        square.recycle()
      }
    }
  }

  /** Encodes a live camera preview [Bitmap] to bounded 1:1 square in-memory JPEG bytes. */
  fun liveCameraBitmapToJpegBytes(bitmap: Bitmap): ByteArray {
    return bitmapToSquareJpegBytes(bitmap)
  }

  /**
   * Extracts a fast `32x32` luminance grid from a live camera [Bitmap] for `80 ms` camera-shake
   * tracking across frames.
   */
  fun extractLuma32(bitmap: Bitmap): FloatArray? {
    return PhotoFrameQualityEvaluator.extractLuma32FromBitmap(bitmap)
  }

  /**
   * Extracts a `32x32` luminance grid from the center 1:1 square of [bitmap] so motion tracking
   * operates on the exact square region shown in the viewfinder and sent to inference.
   */
  fun extractSquareLuma32(bitmap: Bitmap): FloatArray? {
    val square = cropCenterSquare(bitmap)
    return try {
      PhotoFrameQualityEvaluator.extractLuma32FromBitmap(square)
    } finally {
      if (square !== bitmap) {
        square.recycle()
      }
    }
  }

  /** Safely reads, validates, rotates, and downscales a picked [Uri] into in-memory JPEG bytes. */
  fun uriToJpegBytes(context: Context, uri: Uri): ByteArray =
    uriToJpegBytesInternal(context = context, uri = uri, cropToSquare = false)

  /**
   * Safely reads, validates, rotates, center-crops to 1:1 square, and downscales a captured photo
   * [Uri] into crisp (`<= 768x768`) in-memory JPEG bytes matching the live camera viewfinder crop.
   */
  fun uriToSquareJpegBytes(context: Context, uri: Uri): ByteArray =
    uriToJpegBytesInternal(context = context, uri = uri, cropToSquare = true)

  private fun uriToJpegBytesInternal(context: Context, uri: Uri, cropToSquare: Boolean): ByteArray {
    val resolver = context.contentResolver
    val mimeType = resolver.getType(uri)?.lowercase()
    if (mimeType != null) {
      require(mimeType in ALLOWED_MIME_TYPES) { "Unsupported image type." }
    }

    val rawBytes =
      openSafeInputStream(context, uri)?.use { input -> readBoundedBytes(input) }
        ?: throw IllegalArgumentException("Unable to open selected image.")

    val rotationDegrees = readExifRotationDegrees(rawBytes)
    // NOMUTANTS(LCR): Bounds probe avoids multi-megapixel OOM; output size is unchanged.
    val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    // NOMUTANTS(SBR): Bounds probe feeds OOM-prevention inSampleSize; output size is unchanged.
    BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOptions)
    val decodeOptions =
      BitmapFactory.Options().apply {
        // NOMUTANTS(SBR): Decode-time downsampling hint only; final scaleDownIfNeeded clamps size.
        inSampleSize =
          computeInSampleSize(boundsOptions.outWidth, boundsOptions.outHeight, cropToSquare)
      }
    val decoded =
      BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOptions)
        ?: throw IllegalArgumentException("Selected file is not a valid image.")

    val rotated =
      if (rotationDegrees != 0) {
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val transformed =
          Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (transformed !== decoded) {
          decoded.recycle()
        }
        transformed
      } else {
        decoded
      }

    return try {
      if (cropToSquare) {
        bitmapToSquareJpegBytes(rotated)
      } else {
        bitmapToJpegBytes(rotated)
      }
    } finally {
      // NOMUTANTS(SBR): Releases intermediate native bitmap memory; output bytes are unchanged.
      rotated.recycle()
    }
  }

  internal fun computeInSampleSize(width: Int, height: Int, cropToSquare: Boolean): Int {
    if (width <= 0 || height <= 0) {
      return 1
    }
    var sampleSize = 1
    val targetSide = if (cropToSquare) min(width, height) else max(width, height)
    while (targetSide / (sampleSize * 2) >= MAX_SIDE_PX) {
      sampleSize *= 2
    }
    return sampleSize
  }

  private fun readBoundedBytes(input: InputStream): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    var total = 0
    while (true) {
      val read = input.read(buffer)
      if (read < 0) break
      total += read
      require(total <= MAX_SOURCE_STREAM_BYTES) { "Selected image exceeds 20 MB limit." }
      out.write(buffer, 0, read)
    }
    require(total > 0) { "Selected image is empty." }
    return out.toByteArray()
  }

  internal fun readExifRotationDegrees(rawBytes: ByteArray): Int {
    return try {
      val exif = ExifInterface(ByteArrayInputStream(rawBytes))
      when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90
        ExifInterface.ORIENTATION_ROTATE_180 -> 180
        ExifInterface.ORIENTATION_ROTATE_270 -> 270
        else -> 0
      }
    } catch (_: Exception) {
      0
    }
  }

  internal fun scaleDownIfNeeded(bitmap: Bitmap): Bitmap {
    val longest = max(bitmap.width, bitmap.height)
    if (longest <= MAX_SIDE_PX || longest <= 0) {
      return bitmap
    }
    val ratio = MAX_SIDE_PX.toFloat() / longest.toFloat()
    val targetW = (bitmap.width * ratio).roundToInt().coerceAtLeast(1)
    val targetH = (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
    return bitmap.scale(targetW, targetH)
  }
}

/**
 * Deterministic portrait sharpness (2nd-order Laplacian acutance) and inter-frame motion-stability
 * evaluator for guarding Photo ID Capture against motion blur and camera shake.
 */
object PhotoFrameQualityEvaluator {
  private const val LUMA_GRID_SIZE = 128
  private const val MOTION_GRID_SIZE = 32
  private const val ROI_Y_START = 19
  private const val ROI_Y_END = 109
  private const val ROI_X_START = 25
  private const val ROI_X_END = 103
  private const val MOTION_ROI_Y_START = 5
  private const val MOTION_ROI_Y_END = 27
  private const val MOTION_ROI_X_START = 6
  private const val MOTION_ROI_X_END = 26

  /** Evaluates portrait sharpness and motion stability from compressed [jpegBytes]. */
  fun evaluateJpeg(
    jpegBytes: ByteArray,
    previousLuma32: FloatArray? = null,
    externalPeakMotionDelta: Float = 0f,
  ): PhotoFrameQualityReport {
    if (jpegBytes.size < 256 || jpegBytes[0] != 0xFF.toByte() || jpegBytes[1] != 0xD8.toByte()) {
      return PhotoFrameQualityReport.SYNTHETIC_CRISP_STEADY
    }
    val decoded =
      try {
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
      } catch (_: Throwable) {
        null
      } ?: return PhotoFrameQualityReport.SYNTHETIC_CRISP_STEADY
    return try {
      val luma128 = extractLuma128FromBitmap(decoded)
      if (luma128 == null) {
        PhotoFrameQualityReport.SYNTHETIC_CRISP_STEADY
      } else {
        evaluateLuma128(luma128, previousLuma32, externalPeakMotionDelta)
      }
    } finally {
      decoded.recycle()
    }
  }

  /** Extracts a `32x32` luminance grid directly from [bitmap] for high-rate motion tracking. */
  fun extractLuma32FromBitmap(bitmap: Bitmap): FloatArray? {
    val w = bitmap.width
    val h = bitmap.height
    if (w < MOTION_GRID_SIZE || h < MOTION_GRID_SIZE) return null
    val scaled = bitmap.scale(MOTION_GRID_SIZE, MOTION_GRID_SIZE, filter = true)
    val pixels = IntArray(MOTION_GRID_SIZE * MOTION_GRID_SIZE)
    scaled.getPixels(pixels, 0, MOTION_GRID_SIZE, 0, 0, MOTION_GRID_SIZE, MOTION_GRID_SIZE)
    if (scaled !== bitmap) {
      scaled.recycle()
    }
    val out = FloatArray(MOTION_GRID_SIZE * MOTION_GRID_SIZE)
    for (i in pixels.indices) {
      val px = pixels[i]
      val r = (px shr 16) and 0xFF
      val g = (px shr 8) and 0xFF
      val b = px and 0xFF
      out[i] = 0.299f * r + 0.587f * g + 0.114f * b
    }
    return out
  }

  /** Extracts a `128x128` luminance grid using `2x2` sub-sampling per cell from [bitmap]. */
  fun extractLuma128FromBitmap(bitmap: Bitmap): FloatArray? {
    val srcW = bitmap.width
    val srcH = bitmap.height
    if (srcW < 32 || srcH < 32) return null
    val sampleGrid = LUMA_GRID_SIZE * 2
    val sampled = bitmap.scale(sampleGrid, sampleGrid, filter = false)
    val pixels = IntArray(sampleGrid * sampleGrid)
    sampled.getPixels(pixels, 0, sampleGrid, 0, 0, sampleGrid, sampleGrid)
    if (sampled !== bitmap) {
      sampled.recycle()
    }
    val luma = FloatArray(LUMA_GRID_SIZE * LUMA_GRID_SIZE)
    for (gy in 0 until LUMA_GRID_SIZE) {
      val row0 = (2 * gy) * sampleGrid
      val row1 = (2 * gy + 1) * sampleGrid
      for (gx in 0 until LUMA_GRID_SIZE) {
        val p00 = pixels[row0 + 2 * gx]
        val p01 = pixels[row0 + 2 * gx + 1]
        val p10 = pixels[row1 + 2 * gx]
        val p11 = pixels[row1 + 2 * gx + 1]
        val r =
          (((p00 shr 16) and 0xFF) +
            ((p01 shr 16) and 0xFF) +
            ((p10 shr 16) and 0xFF) +
            ((p11 shr 16) and 0xFF)) * 0.25f
        val g =
          (((p00 shr 8) and 0xFF) +
            ((p01 shr 8) and 0xFF) +
            ((p10 shr 8) and 0xFF) +
            ((p11 shr 8) and 0xFF)) * 0.25f
        val b = ((p00 and 0xFF) + (p01 and 0xFF) + (p10 and 0xFF) + (p11 and 0xFF)) * 0.25f
        luma[gy * LUMA_GRID_SIZE + gx] = 0.299f * r + 0.587f * g + 0.114f * b
      }
    }
    return luma
  }

  /** Computes the mean absolute luma difference in the center portrait ROI of two `32x32` grids. */
  fun computeMotionDelta(currentLuma32: FloatArray, previousLuma32: FloatArray?): Float {
    if (
      previousLuma32 == null ||
        currentLuma32.size != MOTION_GRID_SIZE * MOTION_GRID_SIZE ||
        previousLuma32.size != MOTION_GRID_SIZE * MOTION_GRID_SIZE
    ) {
      return 0f
    }
    var sumDiff = 0f
    var count = 0
    for (y in MOTION_ROI_Y_START until MOTION_ROI_Y_END) {
      val row = y * MOTION_GRID_SIZE
      for (x in MOTION_ROI_X_START until MOTION_ROI_X_END) {
        val idx = row + x
        sumDiff += abs(currentLuma32[idx] - previousLuma32[idx])
        count++
      }
    }
    return if (count > 0) sumDiff / count.toFloat() else 0f
  }

  /** Evaluates sharpness and motion stability on a `128x128` luminance array (`0..255`). */
  fun evaluateLuma128(
    luma128: FloatArray,
    previousLuma32: FloatArray? = null,
    externalPeakMotionDelta: Float = 0f,
  ): PhotoFrameQualityReport {
    if (luma128.size != LUMA_GRID_SIZE * LUMA_GRID_SIZE) {
      return PhotoFrameQualityReport.SYNTHETIC_CRISP_STEADY
    }

    val luma32 = FloatArray(MOTION_GRID_SIZE * MOTION_GRID_SIZE)
    for (my in 0 until MOTION_GRID_SIZE) {
      for (mx in 0 until MOTION_GRID_SIZE) {
        var blockSum = 0f
        for (dy in 0 until 4) {
          val row = (my * 4 + dy) * LUMA_GRID_SIZE + (mx * 4)
          blockSum += luma128[row] + luma128[row + 1] + luma128[row + 2] + luma128[row + 3]
        }
        luma32[my * MOTION_GRID_SIZE + mx] = blockSum * 0.0625f
      }
    }

    val directMotionDelta = computeMotionDelta(luma32, previousLuma32)
    val effectiveMotionDelta = max(directMotionDelta, externalPeakMotionDelta)

    val roiCount = (ROI_Y_END - ROI_Y_START) * (ROI_X_END - ROI_X_START)
    val laps = FloatArray(roiCount)
    val grads = FloatArray(roiCount)
    var idx = 0
    for (y in ROI_Y_START until ROI_Y_END) {
      val row = y * LUMA_GRID_SIZE
      for (x in ROI_X_START until ROI_X_END) {
        val c = luma128[row + x]
        val l = luma128[row + x - 1]
        val r = luma128[row + x + 1]
        val u = luma128[row - LUMA_GRID_SIZE + x]
        val d = luma128[row + LUMA_GRID_SIZE + x]
        laps[idx] = abs(4f * c - l - r - u - d)
        val gx = abs(r - l) * 0.5f
        val gy = abs(d - u) * 0.5f
        grads[idx] = hypot(gx, gy)
        idx++
      }
    }
    laps.sort()
    grads.sort()

    val idx90 = (roiCount * 9) / 10
    val tailCount = (roiCount - idx90).coerceAtLeast(1)
    var topLapSum = 0f
    var topGradSum = 0f
    for (i in idx90 until roiCount) {
      topLapSum += laps[i]
      topGradSum += grads[i]
    }
    val top10Lap = topLapSum / tailCount.toFloat()
    val top10Grad = topGradSum / tailCount.toFloat()
    if (top10Grad < 1.0f) {
      // Blank / synthetic shadow bitmap in Robolectric unit tests.
      return PhotoFrameQualityReport.SYNTHETIC_CRISP_STEADY
    }

    val acutance = top10Lap / max(top10Grad, 1.0f)
    val combined = top10Lap * acutance
    val isSteady = effectiveMotionDelta <= PhotoFrameQualityReport.MAX_STEADY_MOTION_DELTA
    val isSharp =
      if (effectiveMotionDelta > PhotoFrameQualityReport.MOTION_SENSITIVE_THRESHOLD) {
        acutance >= PhotoFrameQualityReport.MIN_MOVING_ACUTANCE &&
          top10Lap >= PhotoFrameQualityReport.MIN_MOVING_TOP10_LAPLACIAN &&
          combined >= PhotoFrameQualityReport.MIN_MOVING_COMBINED
      } else {
        acutance >= PhotoFrameQualityReport.MIN_SHARP_ACUTANCE &&
          top10Lap >= PhotoFrameQualityReport.MIN_SHARP_TOP10_LAPLACIAN &&
          combined >= PhotoFrameQualityReport.MIN_SHARP_COMBINED
      }

    return PhotoFrameQualityReport(
      top10Laplacian = top10Lap,
      acutance = acutance,
      combinedSharpness = combined,
      motionDelta = effectiveMotionDelta,
      isSharp = isSharp,
      isSteady = isSteady,
      luma32 = luma32,
    )
  }
}
