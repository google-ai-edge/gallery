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

package com.google.ai.edge.gallery.runtime.mlkitembedding

import android.content.Context
import android.util.Log
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDownloadStatus
import com.google.ai.edge.gallery.data.ModelDownloadStatusType
import com.google.ai.edge.gallery.data.ModelDownloader
import com.google.ai.edge.gallery.data.ModelUnavailability
import com.google.ai.edge.gallery.data.ModelUnavailabilityReason
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.data.supplementary.AiCoreVersion
import com.google.ai.edge.gallery.runtime.aicore.AICoreModelDownloader
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.embedding.EmbeddingGeneration
import com.google.mlkit.genai.embedding.EmbeddingModel
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "AGMlKitEmbeddingDownloader"

/**
 * [ModelDownloader] strategy for AICore-hosted ML Kit GenAI Embedding models
 * (`RuntimeType.MLKIT_EMBEDDING`).
 *
 * AICore manages the underlying model lifecycle, so downloads cannot be cancelled and models cannot
 * be deleted from the app.
 */
class MlKitEmbeddingModelDownloader(
  private val context: Context,
  private val coroutineScope: CoroutineScope? = null,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val modelProvider: suspend () -> List<EmbeddingModel> = {
    EmbeddingGeneration.getEmbeddingModels()
  },
  private val isAiCoreUpToDate: () -> Boolean = { AiCoreVersion.isUpToDate(context) },
) : ModelDownloader {

  private val fallbackScope = CoroutineScope(SupervisorJob() + ioDispatcher)
  private val downloadsLock = Any()
  private val activeDownloads = mutableMapOf<String, ActiveDownload>()

  private class ActiveDownload(
    var onStatusUpdated: (Model, ModelDownloadStatus) -> Unit,
    var lastStatus: ModelDownloadStatus? = null,
    var job: Job? = null,
  )

  override val supportsCancel: Boolean
    get() = false

  override suspend fun queryStatus(model: Model): ModelDownloadStatus =
    withContext(ioDispatcher) { queryEmbeddingStatus(model) }

  private suspend fun queryEmbeddingStatus(model: Model): ModelDownloadStatus {
    if (!isAiCoreUpToDate()) {
      return unavailableStatus(ModelUnavailabilityReason.AICORE_OUTDATED_OR_MISSING)
    }
    var embeddingModel: EmbeddingModel? = null
    return try {
      embeddingModel = MlKitEmbeddingModelSelector.selectMultimodalModel(modelProvider())
      if (embeddingModel == null) {
        return discoveryUnavailableStatus()
      }
      when (embeddingModel.checkStatus()) {
        FeatureStatus.AVAILABLE ->
          ModelDownloadStatus(
            status = ModelDownloadStatusType.SUCCEEDED,
            receivedBytes = model.downloadInfo.sizeInBytes,
            totalBytes = model.downloadInfo.sizeInBytes,
          )
        FeatureStatus.DOWNLOADABLE,
        FeatureStatus.DOWNLOADING ->
          ModelDownloadStatus(status = ModelDownloadStatusType.NOT_DOWNLOADED)
        else -> discoveryUnavailableStatus()
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: GenAiException) {
      Log.w(TAG, "ML Kit embedding status check failed (code=${e.errorCode})", e)
      statusForGenAiException(e)
    } catch (e: Exception) {
      Log.w(TAG, "ML Kit embedding status check failed", e)
      discoveryUnavailableStatus()
    } finally {
      embeddingModel?.close()
    }
  }

  override fun download(
    task: Task?,
    model: Model,
    includeExtraDataFiles: Boolean,
    onStatusUpdated: (Model, ModelDownloadStatus) -> Unit,
  ) {
    val job: Job
    synchronized(downloadsLock) {
      val existing = activeDownloads[model.name]
      val existingJob = existing?.job
      if (
        existing != null &&
          existingJob != null &&
          !existingJob.isCompleted &&
          !existingJob.isCancelled
      ) {
        existing.onStatusUpdated = onStatusUpdated
        existing.lastStatus?.let { onStatusUpdated(model, it) }
        return
      }
      val download = ActiveDownload(onStatusUpdated = onStatusUpdated)
      val scope = coroutineScope ?: fallbackScope
      job =
        scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
          runDownload(model) { status -> emitStatus(model, download, status) }
        }
      download.job = job
      activeDownloads[model.name] = download
      job.invokeOnCompletion {
        synchronized(downloadsLock) {
          if (activeDownloads[model.name] === download) {
            activeDownloads.remove(model.name)
          }
        }
      }
    }
    job.start()
  }

  private fun emitStatus(
    model: Model,
    activeDownload: ActiveDownload,
    status: ModelDownloadStatus,
  ) {
    synchronized(downloadsLock) {
      activeDownload.lastStatus = status
      activeDownload.onStatusUpdated(model, status)
    }
  }

  private suspend fun runDownload(model: Model, onStatusUpdated: (ModelDownloadStatus) -> Unit) {
    if (!isAiCoreUpToDate()) {
      onStatusUpdated(unavailableStatus(ModelUnavailabilityReason.AICORE_OUTDATED_OR_MISSING))
      return
    }
    var embeddingModel: EmbeddingModel? = null
    var failureReported = false
    try {
      val models =
        try {
          modelProvider()
        } catch (e: CancellationException) {
          throw e
        } catch (e: GenAiException) {
          Log.e(TAG, "ML Kit embedding discovery threw GenAiException (code=${e.errorCode})", e)
          onStatusUpdated(downloadFailureStatus(e))
          return
        } catch (e: Exception) {
          Log.w(TAG, "ML Kit embedding model discovery failed", e)
          onStatusUpdated(discoveryUnavailableStatus())
          return
        }
      embeddingModel = MlKitEmbeddingModelSelector.selectMultimodalModel(models)
      if (embeddingModel == null) {
        onStatusUpdated(discoveryUnavailableStatus())
        return
      }
      when (embeddingModel.checkStatus()) {
        FeatureStatus.AVAILABLE -> {
          onStatusUpdated(
            ModelDownloadStatus(
              status = ModelDownloadStatusType.SUCCEEDED,
              receivedBytes = model.downloadInfo.sizeInBytes,
              totalBytes = model.downloadInfo.sizeInBytes,
            )
          )
        }
        FeatureStatus.DOWNLOADABLE,
        FeatureStatus.DOWNLOADING -> {
          var totalBytes = model.downloadInfo.sizeInBytes
          embeddingModel.download().collect { status ->
            when (status) {
              is DownloadStatus.DownloadStarted -> {
                totalBytes = status.bytesToDownload
                onStatusUpdated(
                  ModelDownloadStatus(
                    status = ModelDownloadStatusType.IN_PROGRESS,
                    receivedBytes = 0L,
                    totalBytes = totalBytes,
                  )
                )
              }
              is DownloadStatus.DownloadProgress -> {
                onStatusUpdated(
                  ModelDownloadStatus(
                    status = ModelDownloadStatusType.IN_PROGRESS,
                    receivedBytes = status.totalBytesDownloaded,
                    totalBytes = totalBytes,
                  )
                )
              }
              is DownloadStatus.DownloadCompleted -> {
                onStatusUpdated(
                  ModelDownloadStatus(
                    status = ModelDownloadStatusType.SUCCEEDED,
                    receivedBytes = totalBytes,
                    totalBytes = totalBytes,
                  )
                )
              }
              is DownloadStatus.DownloadFailed -> {
                failureReported = true
                Log.e(
                  TAG,
                  "ML Kit embedding download failed (code=${status.e.errorCode})",
                  status.e,
                )
                onStatusUpdated(downloadFailureStatus(status.e))
              }
            }
          }
        }
        else -> {
          onStatusUpdated(discoveryUnavailableStatus())
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: GenAiException) {
      if (!failureReported) {
        Log.e(TAG, "ML Kit embedding download threw GenAiException (code=${e.errorCode})", e)
        onStatusUpdated(downloadFailureStatus(e))
      }
    } catch (e: Exception) {
      if (!failureReported) {
        Log.e(TAG, "ML Kit embedding download failed unexpectedly", e)
        onStatusUpdated(
          if (!isAiCoreUpToDate()) {
            discoveryUnavailableStatus()
          } else {
            ModelDownloadStatus(
              status = ModelDownloadStatusType.FAILED,
              errorMessage = e.message.orEmpty(),
            )
          }
        )
      }
    } finally {
      embeddingModel?.close()
    }
  }

  override fun cancel(model: Model) {}

  override suspend fun delete(model: Model) {
    // AICore models are managed by the system service and cannot be deleted from the app.
  }

  private fun statusForGenAiException(exception: GenAiException): ModelDownloadStatus {
    return when (exception.errorCode) {
      GenAiException.ErrorCode.AICORE_INCOMPATIBLE,
      GenAiException.ErrorCode.NEEDS_SYSTEM_UPDATE ->
        unavailableStatus(ModelUnavailabilityReason.AICORE_OUTDATED_OR_MISSING)
      else -> unavailableStatus(ModelUnavailabilityReason.AICORE_UNAVAILABLE)
    }
  }

  private fun downloadFailureStatus(exception: GenAiException): ModelDownloadStatus {
    return when (exception.errorCode) {
      GenAiException.ErrorCode.AICORE_INCOMPATIBLE,
      GenAiException.ErrorCode.NEEDS_SYSTEM_UPDATE ->
        unavailableStatus(ModelUnavailabilityReason.AICORE_OUTDATED_OR_MISSING)
      GenAiException.ErrorCode.NOT_AVAILABLE ->
        unavailableStatus(ModelUnavailabilityReason.AICORE_UNAVAILABLE)
      else ->
        ModelDownloadStatus(
          status = ModelDownloadStatusType.FAILED,
          errorMessage = exception.message.orEmpty(),
        )
    }
  }

  private fun discoveryUnavailableStatus(): ModelDownloadStatus =
    unavailableStatus(
      if (isAiCoreUpToDate()) {
        ModelUnavailabilityReason.AICORE_UNAVAILABLE
      } else {
        ModelUnavailabilityReason.AICORE_OUTDATED_OR_MISSING
      }
    )

  private fun unavailableStatus(reason: ModelUnavailabilityReason): ModelDownloadStatus {
    val guideUrl =
      when (reason) {
        ModelUnavailabilityReason.AICORE_OUTDATED_OR_MISSING -> AiCoreVersion.PLAY_STORE_URL
        else -> AICoreModelDownloader.AICORE_ACCESS_GUIDE_URL
      }
    return ModelDownloadStatus(
      status = ModelDownloadStatusType.UNAVAILABLE,
      unavailability = ModelUnavailability(reason = reason, guideUrl = guideUrl),
    )
  }
}
