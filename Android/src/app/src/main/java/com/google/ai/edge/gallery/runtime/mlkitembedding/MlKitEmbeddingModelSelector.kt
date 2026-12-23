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

import android.util.Log
import com.google.mlkit.genai.embedding.EmbeddingModel
import com.google.mlkit.genai.embedding.Modality
import kotlin.coroutines.cancellation.CancellationException

private const val TAG = "AGMlKitEmbeddingSelector"

/**
 * Selects a single [EmbeddingModel] from [models] — preferring the first model that declares both
 * text and image modalities, and falling back to the first model whose metadata is unavailable or
 * empty — and closes every unselected handle immediately so AICore client handles are never leaked.
 * Returns `null` (closing all handles) if every candidate explicitly lacks text and image support.
 */
object MlKitEmbeddingModelSelector {

  suspend fun selectMultimodalModel(models: List<EmbeddingModel>): EmbeddingModel? {
    if (models.isEmpty()) {
      return null
    }
    var selected: EmbeddingModel? = null
    var firstWithoutMetadata: EmbeddingModel? = null
    try {
      for (candidate in models) {
        val modalities =
          try {
            candidate.getMetadata()?.supportedModalities.orEmpty()
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            Log.w(TAG, "Failed to read embedding model metadata", e)
            emptyList()
          }
        when {
          modalities.isEmpty() -> {
            if (firstWithoutMetadata == null) {
              firstWithoutMetadata = candidate
            }
          }
          Modality.TEXT in modalities && Modality.IMAGE in modalities -> {
            selected = candidate
            break
          }
        }
      }
      if (selected == null) {
        selected = firstWithoutMetadata
      }
    } catch (e: Throwable) {
      for (model in models) {
        closeQuietly(model)
      }
      throw e
    }
    for (candidate in models) {
      if (candidate !== selected) {
        closeQuietly(candidate)
      }
    }
    return selected
  }

  private fun closeQuietly(model: EmbeddingModel) {
    try {
      model.close()
    } catch (e: Exception) {
      Log.w(TAG, "Failed to close unused ML Kit embedding model", e)
    }
  }
}
