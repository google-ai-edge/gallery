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

package com.google.ai.edge.gallery.analytics

import android.net.Uri
import androidx.core.net.toUri
import com.google.ai.edge.gallery.GalleryEvent
import com.google.ai.edge.gallery.data.DeepLinkSource
import com.google.ai.edge.gallery.data.GalleryDeepLink
import com.google.ai.edge.gallery.data.GalleryDeepLinkTarget
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.ModelDownloadStatus
import com.google.ai.edge.gallery.data.ModelDownloadStatusType
import com.google.ai.edge.gallery.data.ModelManagerEntry
import com.google.ai.edge.gallery.data.Task
import java.util.Locale

/** Categorical deep-link type logged as `event_type` on `deep_link_open`. */
enum class DeepLinkType(val id: String) {
  MODEL_FILE("model_file"),
  HF_REPO("hf_repo"),
  MODEL_MANAGER("model_manager"),
  PRECISE_MODEL("precise_model"),
  TASK("task"),
  UNKNOWN("unknown"),
}

/** Routing outcome logged as `status` on `deep_link_open`. */
enum class DeepLinkOutcome(val id: String) {
  IMPORT_DIRECT("import_direct"),
  IMPORT_REPO("import_repo"),
  FOCUS_NOT_DOWNLOADED("focus_not_downloaded"),
  FOCUS_MODEL("focus_model"),
  TRY_IT_SHEET("try_it_sheet"),
  OPEN_TASK("open_task"),
  DEFAULT_MANAGER("default_manager"),
  REJECTED("rejected"),
}

/**
 * Fixed rejection reason logged as `error_type` when `deep_link_open` has `status = "rejected"`.
 */
enum class DeepLinkRejectionReason(val id: String) {
  UNRECOGNIZED_URL("unrecognized_url"),
  INVALID_URL("invalid_url"),
  UNKNOWN_TASK("unknown_task"),
  UNKNOWN_MODEL("unknown_model"),
}

/**
 * Pure, PII-safe Firebase Analytics event builder for incoming Gallery deep links
 * (`deep_link_open`) and custom model ID redaction.
 *
 * Reuses exclusively existing Firebase custom dimension keys (`source`, `event_type`, `status`,
 * `capability_name`, `model_id`, `error_type`) so zero new custom dimension slots are consumed. Raw
 * URLs, `?query=` prompt text, arbitrary query parameters, private Hugging Face repository
 * identifiers, and user-edited display names are never logged.
 */
object DeepLinkAnalytics {
  /** Redacted `model_id` value for non-allowlisted / custom Hugging Face models. */
  const val REDACTED_HF_MODEL = "custom_hf_model"

  /** Redacted `model_id` value for non-allowlisted / custom non-Hugging Face external models. */
  const val REDACTED_EXTERNAL_MODEL = "custom_external_model"

  /**
   * Returns [REDACTED_HF_MODEL] when [url] points to `huggingface.co`, else
   * [REDACTED_EXTERNAL_MODEL].
   */
  fun redactedCustomModelId(url: String?): String {
    val host =
      url
        ?.takeIf { it.isNotBlank() }
        ?.let { runCatching { it.toUri().host }.getOrNull() }
        ?.lowercase(Locale.ROOT)
    return if (host == "huggingface.co" || host?.endsWith(".huggingface.co") == true) {
      REDACTED_HF_MODEL
    } else {
      REDACTED_EXTERNAL_MODEL
    }
  }

  /**
   * Returns the PII-safe `model_id` to log for [model]: static catalog `model.name` for built-in
   * allowlist models, or a redacted constant for user-imported models.
   */
  fun analyticsModelId(model: Model): String =
    if (!model.downloadInfo.imported) {
      model.name
    } else {
      redactedCustomModelId(model.downloadInfo.url)
    }

  /**
   * Builds the `deep_link_open` analytics event for an incoming [uri] and its resolved [target].
   *
   * `capability_name` is only emitted when `target.taskId` matches an active task in [tasks] so
   * untrusted URI path content can never be logged.
   */
  fun fromResolution(
    uri: Uri,
    target: GalleryDeepLinkTarget?,
    models: List<Model>,
    tasks: List<Task>,
    downloadStatuses: Map<String, ModelDownloadStatus> = emptyMap(),
  ): GalleryAnalyticsEvent {
    val source = DeepLinkSource.fromUri(uri)
    val rawImportUrl =
      if (!uri.isOpaque) {
        uri.getQueryParameter("import_url")?.trim()?.takeIf { it.isNotEmpty() }
          ?: uri.getQueryParameter("url")?.trim()?.takeIf { it.isNotEmpty() }
      } else {
        null
      }
    val lowerHost = uri.host?.lowercase(Locale.ROOT).orEmpty()
    val isModelImportRoute =
      GalleryDeepLink.isUniversalModelOpenUri(uri) ||
        lowerHost == "import" ||
        lowerHost == "global_model_manager"

    if (target == null) {
      val (linkType, errorType) = classifyRejection(uri = uri, lowerHost = lowerHost)
      return openEvent(
        source = source,
        linkType = linkType,
        outcome = DeepLinkOutcome.REJECTED,
        errorType = errorType,
      )
    }

    return when (target) {
      is GalleryDeepLinkTarget.OpenModelManager ->
        when (val entry = target.entry) {
          ModelManagerEntry.Default -> {
            val hadRawImportUrl = rawImportUrl != null
            openEvent(
              source = source,
              linkType =
                if (hadRawImportUrl) DeepLinkType.MODEL_FILE else DeepLinkType.MODEL_MANAGER,
              outcome =
                if (hadRawImportUrl) DeepLinkOutcome.REJECTED else DeepLinkOutcome.DEFAULT_MANAGER,
              errorType = if (hadRawImportUrl) DeepLinkRejectionReason.INVALID_URL else null,
            )
          }
          is ModelManagerEntry.ImportDirectFile ->
            openEvent(
              source = source,
              linkType = DeepLinkType.MODEL_FILE,
              outcome = DeepLinkOutcome.IMPORT_DIRECT,
              modelId = redactedCustomModelId(entry.url),
            )
          is ModelManagerEntry.ImportHuggingFaceRepo ->
            openEvent(
              source = source,
              linkType = DeepLinkType.HF_REPO,
              outcome = DeepLinkOutcome.IMPORT_REPO,
              modelId = REDACTED_HF_MODEL,
            )
          is ModelManagerEntry.FocusModel -> {
            val outcome =
              when {
                entry.openTryIt -> DeepLinkOutcome.TRY_IT_SHEET
                downloadStatuses[entry.modelName]?.status == ModelDownloadStatusType.SUCCEEDED ->
                  DeepLinkOutcome.FOCUS_MODEL
                else -> DeepLinkOutcome.FOCUS_NOT_DOWNLOADED
              }
            openEvent(
              source = source,
              linkType = DeepLinkType.MODEL_FILE,
              outcome = outcome,
              modelId = analyticsModelId(modelName = entry.modelName, models = models),
            )
          }
        }

      is GalleryDeepLinkTarget.OpenTask -> {
        val linkType =
          when {
            target.keepManagerOnStack || isModelImportRoute -> DeepLinkType.MODEL_FILE
            lowerHost == "model" -> DeepLinkType.PRECISE_MODEL
            else -> DeepLinkType.TASK
          }
        val verifiedCapabilityName = tasks.firstOrNull { it.id == target.taskId }?.id
        openEvent(
          source = source,
          linkType = linkType,
          outcome = DeepLinkOutcome.OPEN_TASK,
          capabilityName = verifiedCapabilityName,
          modelId = analyticsModelId(modelName = target.modelName, models = models),
        )
      }
    }
  }

  private fun openEvent(
    source: DeepLinkSource,
    linkType: DeepLinkType,
    outcome: DeepLinkOutcome,
    capabilityName: String? = null,
    modelId: String? = null,
    errorType: DeepLinkRejectionReason? = null,
  ): GalleryAnalyticsEvent =
    GalleryAnalyticsEvent(
      name = GalleryEvent.DEEP_LINK_OPEN.id,
      params =
        buildMap {
          put("source", source.paramValue)
          put("event_type", linkType.id)
          put("status", outcome.id)
          if (!capabilityName.isNullOrEmpty()) {
            put("capability_name", capabilityName)
          }
          if (!modelId.isNullOrEmpty()) {
            put("model_id", modelId)
          }
          if (errorType != null) {
            put("error_type", errorType.id)
          }
        },
    )

  private fun analyticsModelId(modelName: String, models: List<Model>): String {
    val matched = models.firstOrNull { it.name == modelName } ?: return REDACTED_EXTERNAL_MODEL
    return analyticsModelId(matched)
  }

  private fun classifyRejection(
    uri: Uri,
    lowerHost: String,
  ): Pair<DeepLinkType, DeepLinkRejectionReason> {
    val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
    if (scheme != "aiedgegallery" && scheme != "com.google.ai.edge.gallery") {
      return DeepLinkType.UNKNOWN to DeepLinkRejectionReason.UNRECOGNIZED_URL
    }
    if (lowerHost == "model") {
      return DeepLinkType.PRECISE_MODEL to DeepLinkRejectionReason.UNKNOWN_MODEL
    }
    return DeepLinkType.TASK to DeepLinkRejectionReason.UNKNOWN_TASK
  }
}
