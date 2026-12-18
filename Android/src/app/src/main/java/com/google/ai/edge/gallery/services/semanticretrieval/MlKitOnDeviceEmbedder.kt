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

package com.google.ai.edge.gallery.services.semanticretrieval

import android.graphics.Bitmap
import android.util.Log
import com.google.ai.edge.gallery.common.ImageUtils
import com.google.ai.edge.gallery.runtime.mlkitembedding.MlKitEmbeddingModelSelector
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.embedding.Content
import com.google.mlkit.genai.embedding.EmbeddingGeneration
import com.google.mlkit.genai.embedding.EmbeddingModel
import com.google.mlkit.genai.embedding.EmbeddingRequest
import com.google.mlkit.genai.embedding.ImagePart
import com.google.mlkit.genai.embedding.TaskConfig
import com.google.mlkit.genai.embedding.TextPart
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.sqrt
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val TAG = "AGMlKitOnDeviceEmbedder"

/**
 * [OnDeviceEmbedder] backed by the public ML Kit GenAI Embedding SDK (`1.0.0-alpha2`) running
 * EmbeddingGemma v2 via Android AICore.
 *
 * AICore EmbeddingGemma v2 caps each request at 256 tokens (~140 tokens per image), so multi-frame
 * inputs (such as 2-keyframe camera-roll videos) are embedded sequentially one image per request,
 * averaged element-wise, and L2-normalized.
 */
class MlKitOnDeviceEmbedder(
  private val modelProvider: suspend () -> List<EmbeddingModel> = {
    EmbeddingGeneration.getEmbeddingModels()
  },
  private val bitmapDecoder: (ByteArray) -> Bitmap? = ImageUtils::decodeBitmap,
) : OnDeviceEmbedder {

  private val mutex = Mutex()

  @Volatile private var embeddingModel: EmbeddingModel? = null
  @Volatile private var isClosed: Boolean = false
  @Volatile private var cachedModelSignature: String? = null
  @Volatile private var cachedDimension: Int? = null

  override val modelSignature: String?
    get() = cachedModelSignature

  override val embeddingDimension: Int?
    get() = cachedDimension

  override fun isAvailable(): Boolean {
    if (isClosed) {
      return false
    }
    if (embeddingModel != null) {
      return true
    }
    return runBlocking {
      mutex.withLock {
        if (isClosed) {
          return@withLock false
        }
        if (embeddingModel != null) {
          return@withLock true
        }
        var probeModel: EmbeddingModel? = null
        try {
          probeModel = MlKitEmbeddingModelSelector.selectMultimodalModel(modelProvider())
          probeModel?.checkStatus() == FeatureStatus.AVAILABLE
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Log.w(TAG, "Failed to probe ML Kit embedding model availability", e)
          false
        } finally {
          try {
            probeModel?.close()
          } catch (e: Exception) {
            Log.w(TAG, "Failed to close probed ML Kit embedding model", e)
          }
        }
      }
    }
  }

  override fun initialize() {
    runBlocking {
      mutex.withLock {
        val unused = ensureInitializedLocked()
      }
    }
  }

  override fun generateTextEmbedding(text: String): FloatArray? =
    generateTextEmbedding(text, EmbeddingTaskType.RETRIEVAL_QUERY)

  override fun generateTextEmbedding(text: String, taskType: EmbeddingTaskType): FloatArray? {
    if (isClosed || text.isBlank()) {
      return null
    }
    return runBlocking {
      mutex.withLock {
        if (isClosed) {
          return@withLock null
        }
        try {
          val model = ensureInitializedLocked()
          val request = EmbeddingRequest(Content(listOf(TextPart(text))), taskType.toTaskConfig())
          val result = model.generateEmbedding(request)
          updateMetadataFromResult(result.modelSignature, result.embedding.vector.size)
          result.embedding.vector.takeIf { it.isNotEmpty() }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Log.e(TAG, "Failed to generate ML Kit text embedding", e)
          null
        }
      }
    }
  }

  override fun generateImageEmbedding(imageData: ByteArray): FloatArray? =
    generateImageEmbedding(imageData, EmbeddingTaskType.RETRIEVAL_DOCUMENT)

  override fun generateImageEmbedding(
    imageData: ByteArray,
    taskType: EmbeddingTaskType,
  ): FloatArray? = generateImagesEmbedding(listOf(imageData), taskType)

  override fun generateImagesEmbedding(imageDataList: List<ByteArray>): FloatArray? =
    generateImagesEmbedding(imageDataList, EmbeddingTaskType.RETRIEVAL_DOCUMENT)

  override fun generateImagesEmbedding(
    imageDataList: List<ByteArray>,
    taskType: EmbeddingTaskType,
  ): FloatArray? {
    if (isClosed || imageDataList.isEmpty()) {
      return null
    }
    return runBlocking {
      mutex.withLock {
        if (isClosed) {
          return@withLock null
        }
        try {
          val model = ensureInitializedLocked()
          val taskConfig = taskType.toTaskConfig()
          val frameVectors = mutableListOf<FloatArray>()
          for (imageBytes in imageDataList) {
            if (isClosed) {
              return@withLock null
            }
            val vector = embedSingleImageLocked(model, imageBytes, taskConfig)
            if (vector != null && vector.isNotEmpty()) {
              frameVectors.add(vector)
            }
          }
          when (frameVectors.size) {
            0 -> null
            1 -> frameVectors.first()
            else -> averageAndL2Normalize(frameVectors)
          }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Log.e(TAG, "Failed to generate ML Kit image embedding", e)
          null
        }
      }
    }
  }

  override fun close() {
    isClosed = true
    var interrupted = false
    try {
      while (true) {
        try {
          runBlocking {
            mutex.withLock {
              val modelToClose = embeddingModel
              embeddingModel = null
              try {
                modelToClose?.close()
              } catch (e: Exception) {
                Log.w(TAG, "Error closing ML Kit embedding model", e)
              }
            }
          }
          break
        } catch (_: InterruptedException) {
          interrupted = true
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt()
      }
    }
  }

  private suspend fun ensureInitializedLocked(): EmbeddingModel {
    check(!isClosed) { "MlKitOnDeviceEmbedder is already closed." }
    embeddingModel?.let {
      return it
    }
    val selected =
      MlKitEmbeddingModelSelector.selectMultimodalModel(modelProvider())
        ?: throw IllegalStateException("ML Kit embedding model is unavailable on this device.")
    try {
      val status = selected.checkStatus()
      if (status != FeatureStatus.AVAILABLE) {
        throw IllegalStateException("ML Kit embedding model is not ready (status=$status).")
      }
      check(!isClosed) { "MlKitOnDeviceEmbedder is already closed." }
      selected.warmup()
      cachedModelSignature =
        try {
          selected.getModelSignature().takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Log.w(TAG, "Failed to read ML Kit embedding model signature", e)
          null
        }
      cachedDimension =
        try {
          selected.getMetadata()?.dimension?.takeIf { it > 0 }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Log.w(TAG, "Failed to read ML Kit embedding model metadata", e)
          null
        }
      check(!isClosed) { "MlKitOnDeviceEmbedder is already closed." }
      embeddingModel = selected
      return selected
    } catch (e: Throwable) {
      try {
        selected.close()
      } catch (closeError: Exception) {
        Log.w(TAG, "Failed to close ML Kit embedding model after init failure", closeError)
      }
      throw e
    }
  }

  private suspend fun embedSingleImageLocked(
    model: EmbeddingModel,
    imageBytes: ByteArray,
    taskConfig: TaskConfig,
  ): FloatArray? {
    val bitmap = bitmapDecoder(imageBytes)
    if (bitmap == null) {
      Log.w(TAG, "Failed to decode image bytes for ML Kit embedding")
      return null
    }
    return ImagePart(bitmap).use { imagePart ->
      val request = EmbeddingRequest(Content(listOf(imagePart)), taskConfig)
      val result = model.generateEmbedding(request)
      updateMetadataFromResult(result.modelSignature, result.embedding.vector.size)
      result.embedding.vector
    }
  }

  private fun updateMetadataFromResult(signature: String, dimension: Int) {
    if (cachedModelSignature == null && signature.isNotBlank()) {
      cachedModelSignature = signature
    }
    if (cachedDimension == null && dimension > 0) {
      cachedDimension = dimension
    }
  }

  companion object {
    internal fun averageAndL2Normalize(vectors: List<FloatArray>): FloatArray? {
      if (vectors.isEmpty()) {
        return null
      }
      val dim = vectors.first().size
      if (dim == 0) {
        return null
      }
      val matching = vectors.filter { it.size == dim }
      val sums = MutableList(dim) { 0.0 }
      for (vector in matching) {
        for (i in 0 until dim) {
          sums[i] += vector[i].toDouble()
        }
      }
      val count = matching.size.toDouble()
      var normSq = 0.0
      for (i in 0 until dim) {
        sums[i] /= count
        normSq += sums[i] * sums[i]
      }
      val norm = sqrt(normSq)
      return FloatArray(dim) { i -> if (norm > 0.0) (sums[i] / norm).toFloat() else 0f }
    }
  }
}

private fun EmbeddingTaskType.toTaskConfig(): TaskConfig =
  when (this) {
    EmbeddingTaskType.RETRIEVAL_QUERY -> TaskConfig.RetrievalQuery()
    EmbeddingTaskType.RETRIEVAL_DOCUMENT -> TaskConfig.RetrievalDocument()
  }
