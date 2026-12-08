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
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.customtasks.photocheck.PhotoCheckRunner
import com.google.ai.edge.gallery.data.Model
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.decision.Content
import com.google.mlkit.genai.decision.DecisionMaker
import com.google.mlkit.genai.decision.DecisionMaking
import com.google.mlkit.genai.decision.DecisionRequest
import com.google.mlkit.genai.decision.ImagePart
import com.google.mlkit.genai.decision.ModelConfig
import com.google.mlkit.genai.decision.ModelReleaseStage
import com.google.mlkit.genai.decision.TextPart
import com.google.mlkit.genai.decision.decisionMakerOptions
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException

private const val TAG = "AGAiCoreDecisionRunner"

/**
 * Creates the ML Kit [DecisionMaker] client for [model].
 *
 * The shared AICore allowlist entry sets `aicoreReleaseStage: "preview"` for the Prompt API, but
 * the ML Kit Decision API only serves [ModelReleaseStage.STABLE] (and returns
 * `FeatureStatus.UNAVAILABLE` for `PREVIEW`), so always request `STABLE` here.
 */
internal fun createAiCoreDecisionMaker(@Suppress("UNUSED_PARAMETER") model: Model): DecisionMaker {
  // `STABLE` is also the stage that ML Kit uses when no options are given. It is still stated here,
  // so that this client does not silently follow a change of that default.
  // NOMUTANTS -- requesting the default stage explicitly changes nothing that a test could observe.
  val stableOptions = decisionMakerOptions { modelConfig = ModelConfig(ModelReleaseStage.STABLE) }
  return DecisionMaking.getClient(stableOptions)
}

/**
 * Runs the Decision Lab demos on the ML Kit GenAI Decision API, which is served by AICore.
 *
 * It is the ML Kit counterpart of [MediaPipeDecisionLabRunner]: the demos keep passing the
 * MediaPipe JSON schema and reading the MediaPipe JSON response, and [AiCoreDecisionAdapter]
 * translates both directions. One instance serves text ([DecisionLabRunner]) and image
 * ([PhotoCheckRunner]) decisions.
 *
 * Calls are serialized with a [Mutex], because AICore rejects overlapping requests of one client as
 * busy and AI Dino Run evaluates continuously.
 *
 * @param decisionMaker the client to run decisions on. This runner owns it and closes it in
 *   [close].
 * @param defaultDispatcher dispatcher for the CPU work done here (JSON translation and image
 *   decoding), so callers on the main thread are not blocked.
 */
class AiCoreDecisionLabRunner(
  private val decisionMaker: DecisionMaker,
  private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : DecisionLabRunner, PhotoCheckRunner, DecisionRequestRewriter {

  // AICore picks the hardware itself, so there is no GPU/CPU delegate to report.
  override val activeDelegateLabel: String = AICORE_DELEGATE_LABEL

  private val mutex = Mutex()
  private val closed = AtomicBoolean(false)

  // The request prepared last. AI Dino Run sends the same schema many times per second, so
  // preparing it once avoids re-parsing JSON on every game step. The screens read it through
  // [requestJsonFor] while a decision may be running, so it is one immutable object behind a
  // volatile reference instead of state guarded by [mutex].
  @Volatile private var lastPreparedRequest: PreparedRequest? = null

  override val isClosed: Boolean
    get() = closed.get()

  /**
   * Returns the request that is sent to Gemini Nano for [schemaJson], which is not the schema
   * itself: see [AiCoreDecisionAdapter.toRequestJson] for the differences.
   *
   * The questions of every decision are translated from exactly this JSON, so what the screens show
   * is what is sent.
   *
   * A schema that cannot be translated is returned unchanged. This function only serves to show the
   * request, and evaluating the same schema reports the actual error.
   */
  override fun requestJsonFor(schemaJson: String): String =
    try {
      prepareRequest(schemaJson).requestJson
    } catch (_: JSONException) {
      schemaJson
    } catch (_: IllegalArgumentException) {
      schemaJson
    }

  /**
   * Loads the decision model ahead of the first evaluation.
   *
   * Unlike MediaPipe, ML Kit has no per-schema cache to fill, so [schemaJson] is not used.
   */
  override suspend fun prewarm(schemaJson: String) {
    mutex.withLock {
      checkOpen()
      decisionMaker.warmup()
    }
  }

  override suspend fun evaluate(inputText: String, schemaJson: String): String {
    val boundedText = inputText.take(DecisionLabSchemaCodec.MAX_INPUT_TEXT_CHARS)
    // ML Kit rejects an empty text state, so fail with a message that names the actual problem.
    require(boundedText.isNotEmpty()) { "The text to decide on must not be empty." }
    return decide(schemaJson, Content(TextPart(boundedText)))
  }

  /**
   * Evaluates an encoded image against [schemaJson].
   *
   * @param jpegBytes the encoded image. Despite the inherited name it is either a format Android
   *   can decode (the Photo ID Check sends JPEG) or the true-color TGA that AI Dino Run renders.
   */
  override suspend fun evaluateImage(jpegBytes: ByteArray, schemaJson: String): String {
    require(jpegBytes.isNotEmpty() && jpegBytes.size <= MAX_EVAL_IMAGE_BYTES) {
      "Compressed photo payload must be non-empty and within 4 MB."
    }
    val bitmap =
      withContext(defaultDispatcher) { DecisionImageDecoder.decode(jpegBytes) }
        ?: throw IllegalArgumentException("The image to decide on could not be decoded.")
    try {
      return decide(schemaJson, Content(ImagePart(bitmap)))
    } finally {
      // ML Kit leaves the bitmap to its caller and has finished reading it once decide() returns.
      bitmap.recycle()
    }
  }

  /** Prepares [schemaJson], runs one decision request about [state] and returns result JSON. */
  private suspend fun decide(schemaJson: String, state: Content): String = mutex.withLock {
    checkOpen()
    val request = withContext(defaultDispatcher) { prepareRequest(schemaJson) }
    val schema = request.schema
    val response = decisionMaker.decide(DecisionRequest(state, schema.questions))
    val responseJson =
      withContext(defaultDispatcher) { AiCoreDecisionAdapter.toResponseJson(schema, response) }
    Log.d(TAG, "decide() questions=${schema.questions.size} response=$responseJson")
    responseJson
  }

  /**
   * Returns the request for [schemaJson]: the request JSON that the screens show, and the ML Kit
   * questions translated from exactly that JSON.
   *
   * @throws IllegalArgumentException if the schema cannot be translated.
   * @throws JSONException if [schemaJson] is not a JSON object.
   */
  private fun prepareRequest(schemaJson: String): PreparedRequest {
    val cached = lastPreparedRequest
    if (cached != null && cached.schemaJson == schemaJson) {
      return cached
    }
    val requestJson = AiCoreDecisionAdapter.toRequestJson(schemaJson)
    val prepared =
      PreparedRequest(
        schemaJson = schemaJson,
        requestJson = requestJson,
        schema = AiCoreDecisionAdapter.parseSchema(requestJson),
      )
    lastPreparedRequest = prepared
    return prepared
  }

  /**
   * A schema of the demos together with what is sent for it.
   *
   * @property schemaJson the schema as the demos pass it.
   * @property requestJson the request in the JSON format of the schema, as the screens show it.
   * @property schema the ML Kit questions translated from [requestJson].
   */
  private class PreparedRequest(
    val schemaJson: String,
    val requestJson: String,
    val schema: AiCoreDecisionSchema,
  )

  private fun checkOpen() {
    check(!closed.get()) { "Decision engine has already been closed." }
  }

  /**
   * Closes the ML Kit client. A decision that is still running is cancelled by ML Kit and fails in
   * its caller, so this does not wait for [mutex].
   */
  override fun close() {
    if (!closed.compareAndSet(false, true)) return
    try {
      decisionMaker.close()
    } catch (e: Exception) {
      Log.w(TAG, "Error closing the ML Kit DecisionMaker: ${e.message}")
    }
  }

  companion object {
    /** Shown where the MediaPipe runner shows its hardware delegate (`"GPU"` or `"CPU"`). */
    const val AICORE_DELEGATE_LABEL = "AICore"
    private const val MAX_EVAL_IMAGE_BYTES = 4 * 1024 * 1024

    /**
     * Creates a runner whose decision model is downloaded and loaded.
     *
     * The client is closed again if anything fails or the coroutine is cancelled, so a failed
     * initialization does not leak the AICore connection.
     *
     * @param context used to read the text of the errors below from the string resources. The app
     *   shows the message of a failed initialization to the user, so it has to be translated.
     * @throws IllegalStateException if the decision feature is unavailable on this device or its
     *   download fails. Its message is translated and is meant to be shown to the user.
     */
    suspend fun create(
      context: Context,
      model: Model,
      decisionMakerProvider: (Model) -> DecisionMaker = ::createAiCoreDecisionMaker,
    ): AiCoreDecisionLabRunner {
      val decisionMaker = decisionMakerProvider(model)
      var ownedByRunner = false
      try {
        awaitFeatureDownloaded(context, decisionMaker)
        decisionMaker.warmup()
        val runner = AiCoreDecisionLabRunner(decisionMaker)
        ownedByRunner = true
        return runner
      } finally {
        if (!ownedByRunner) {
          decisionMaker.close()
        }
      }
    }

    /**
     * Returns once the decision feature is available, downloading it first if AICore offers it.
     *
     * The model card normally downloads the feature before the task can be opened; downloading here
     * as well covers a model that AICore removed in the meantime.
     */
    private suspend fun awaitFeatureDownloaded(context: Context, decisionMaker: DecisionMaker) {
      when (val status = decisionMaker.checkStatus()) {
        FeatureStatus.AVAILABLE -> return
        FeatureStatus.DOWNLOADABLE,
        FeatureStatus.DOWNLOADING -> {
          val finalStatus =
            decisionMaker.download().firstOrNull {
              it is DownloadStatus.DownloadFailed || it is DownloadStatus.DownloadCompleted
            }
          if (finalStatus is DownloadStatus.DownloadFailed) {
            throw IllegalStateException(
              context.getString(
                R.string.decision_lab_aicore_download_failed,
                finalStatus.e.message.orEmpty(),
              )
            )
          }
          check(finalStatus is DownloadStatus.DownloadCompleted) {
            context.getString(R.string.decision_lab_aicore_download_incomplete)
          }
        }
        FeatureStatus.UNAVAILABLE ->
          throw IllegalStateException(
            context.getString(R.string.decision_lab_aicore_feature_unavailable)
          )
        // Not translated: ML Kit defines no other status, so a user should never see this, and
        // the number only helps a developer.
        else -> throw IllegalStateException("Unknown AICore feature status: $status")
      }
    }
  }
}

/**
 * Decodes the encoded images of the Decision Lab demos into a [Bitmap] for an ML Kit [ImagePart].
 *
 * MediaPipe decodes image bytes natively and accepts TGA, which AI Dino Run renders for its vision
 * mode because it is cheap to produce. Android's [BitmapFactory] cannot read TGA, so that format is
 * decoded here.
 */
internal object DecisionImageDecoder {
  private const val TGA_HEADER_SIZE = 18
  private const val TGA_TYPE_TRUE_COLOR = 2
  private const val TGA_TYPE_TRUE_COLOR_RLE = 10
  private const val TGA_BITS_PER_PIXEL = 24
  private const val TGA_BYTES_PER_PIXEL = 3
  private const val TGA_DESCRIPTOR_TOP_ORIGIN = 0x20
  private const val TGA_RLE_PACKET_FLAG = 0x80
  private const val TGA_RLE_COUNT_MASK = 0x7F

  /**
   * Upper bound on decoded pixels, so a corrupt header cannot request a huge allocation. RLE data
   * makes this bound necessary: a few kilobytes of it can expand to any number of pixels.
   *
   * The only TGA images come from AI Dino Run, whose frames are 768 x 192 (about 150,000 pixels),
   * so this bound leaves room for larger frames while keeping a decode to a few megabytes.
   */
  private const val MAX_TGA_PIXELS = 1024 * 1024

  /**
   * Decodes [imageBytes], or returns `null` if the format is not supported or the data is corrupt.
   *
   * TGA is tried first because it has no magic number: it is recognized by a strict header check
   * that the formats handled by [BitmapFactory] (JPEG, PNG, WebP, ...) can never pass.
   */
  fun decode(imageBytes: ByteArray): Bitmap? =
    decodeTrueColorTga(imageBytes) ?: BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)

  /**
   * Decodes an uncompressed or RLE-compressed 24-bit true-color TGA without a color map, which is
   * what `renderVisionSceneTgaBytes` writes. Returns `null` for any other input.
   */
  private fun decodeTrueColorTga(bytes: ByteArray): Bitmap? {
    // Input of exactly the header size has no pixel data and is rejected further down either way.
    // NOMUTANTS -- `<` and `<=` decode the same inputs, as explained above.
    if (bytes.size < TGA_HEADER_SIZE) return null
    val idLength = bytes[0].toInt() and 0xFF
    val colorMapType = bytes[1].toInt() and 0xFF
    val imageType = bytes[2].toInt() and 0xFF
    val width = (bytes[12].toInt() and 0xFF) or ((bytes[13].toInt() and 0xFF) shl 8)
    val height = (bytes[14].toInt() and 0xFF) or ((bytes[15].toInt() and 0xFF) shl 8)
    val bitsPerPixel = bytes[16].toInt() and 0xFF
    val isTopOrigin = (bytes[17].toInt() and TGA_DESCRIPTOR_TOP_ORIGIN) != 0
    val isSupportedType = imageType == TGA_TYPE_TRUE_COLOR || imageType == TGA_TYPE_TRUE_COLOR_RLE
    if (colorMapType != 0 || !isSupportedType || bitsPerPixel != TGA_BITS_PER_PIXEL) return null
    // The header fields are 16 bits wide, so their product can reach about 2^32 and would overflow
    // an Int to a negative value that passes the size check. The product is computed as a Long so
    // that a corrupt header is rejected here instead of failing the array allocation below.
    val requestedPixelCount = width.toLong() * height.toLong()
    if (width == 0 || height == 0 || requestedPixelCount > MAX_TGA_PIXELS) return null

    // Safe narrowing: the check above bounds the count by MAX_TGA_PIXELS, which fits in an Int.
    val pixelCount = requestedPixelCount.toInt()
    val pixels = IntArray(pixelCount)
    var readOffset = TGA_HEADER_SIZE + idLength
    var pixelIndex = 0

    // Reads the next blue-green-red pixel as an opaque ARGB color, or null at the end of the data.
    fun readPixel(): Int? {
      if (readOffset + TGA_BYTES_PER_PIXEL > bytes.size) return null
      val blue = bytes[readOffset].toInt() and 0xFF
      val green = bytes[readOffset + 1].toInt() and 0xFF
      val red = bytes[readOffset + 2].toInt() and 0xFF
      readOffset += TGA_BYTES_PER_PIXEL
      return (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
    }

    if (imageType == TGA_TYPE_TRUE_COLOR) {
      while (pixelIndex < pixelCount) {
        pixels[pixelIndex++] = readPixel() ?: return null
      }
    } else {
      // RLE data is a sequence of packets. The packet header's top bit tells whether one pixel is
      // repeated (run packet) or the pixels follow one by one (raw packet); the low seven bits
      // hold the pixel count minus one.
      while (pixelIndex < pixelCount) {
        if (readOffset >= bytes.size) return null
        val packetHeader = bytes[readOffset++].toInt() and 0xFF
        val packetPixels = (packetHeader and TGA_RLE_COUNT_MASK) + 1
        if (pixelIndex + packetPixels > pixelCount) return null
        if ((packetHeader and TGA_RLE_PACKET_FLAG) != 0) {
          val color = readPixel() ?: return null
          pixels.fill(color, pixelIndex, pixelIndex + packetPixels)
          pixelIndex += packetPixels
        } else {
          repeat(packetPixels) { pixels[pixelIndex++] = readPixel() ?: return null }
        }
      }
    }

    // TGA rows are stored bottom-up unless the descriptor says otherwise; Bitmap rows are top-down.
    if (!isTopOrigin) {
      flipRowsInPlace(pixels, width, height)
    }
    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
  }

  /**
   * Reverses the order of the rows of [pixels] (`width x height`, row-major).
   *
   * The rows are swapped inside [pixels], with a buffer of one row, so that flipping an image does
   * not need a second array of the size of the image.
   */
  private fun flipRowsInPlace(pixels: IntArray, width: Int, height: Int) {
    val rowBuffer = IntArray(width)
    // Each row of the upper half changes places with its mirror row of the lower half. With an odd
    // number of rows the middle row is its own mirror and stays where it is.
    for (upperRow in 0 until height / 2) {
      val upperStart = upperRow * width
      val lowerStart = (height - 1 - upperRow) * width
      pixels.copyInto(rowBuffer, 0, upperStart, upperStart + width)
      pixels.copyInto(pixels, upperStart, lowerStart, lowerStart + width)
      rowBuffer.copyInto(pixels, lowerStart, 0, width)
    }
  }
}
