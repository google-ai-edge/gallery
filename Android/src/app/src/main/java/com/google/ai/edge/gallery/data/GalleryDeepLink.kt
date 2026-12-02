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

package com.google.ai.edge.gallery.data

import android.net.Uri
import com.google.ai.edge.gallery.huggingface.HfUrlInfo
import com.google.ai.edge.gallery.huggingface.extractHfUrlInfo
import java.util.Locale

/**
 * Closed-enum origin of an incoming deep link, derived strictly from an allowlisted `?src=` query
 * parameter or the URI scheme. Arbitrary query strings are never preserved or logged.
 */
enum class DeepLinkSource(val paramValue: String) {
  HF("hf"),
  COLAB("colab"),
  DOCS("docs"),
  BLOG("blog"),
  SOCIAL("social"),
  HTTPS("https"),
  CUSTOM_SCHEME("custom_scheme"),
  LEGACY_SCHEME("legacy_scheme");

  /**
   * Maps this deep-link origin to its corresponding closed-enum `oss_model_import` /
   * `model_download` attribution source.
   */
  fun toImportSource(): OssModelImportLogger.Source =
    when (this) {
      HF -> OssModelImportLogger.Source.DEEP_LINK_HF
      COLAB -> OssModelImportLogger.Source.DEEP_LINK_COLAB
      DOCS -> OssModelImportLogger.Source.DEEP_LINK_DOCS
      BLOG -> OssModelImportLogger.Source.DEEP_LINK_BLOG
      SOCIAL -> OssModelImportLogger.Source.DEEP_LINK_SOCIAL
      HTTPS,
      CUSTOM_SCHEME,
      LEGACY_SCHEME -> OssModelImportLogger.Source.DEEP_LINK
    }

  companion object {
    private val ALLOWLISTED_QUERY_SOURCES =
      mapOf("hf" to HF, "colab" to COLAB, "docs" to DOCS, "blog" to BLOG, "social" to SOCIAL)

    /**
     * Resolves [uri]'s origin strictly from the closed `?src=` allowlist, falling back to scheme.
     */
    fun fromUri(uri: Uri): DeepLinkSource {
      if (!uri.isOpaque) {
        val rawSrc = uri.getQueryParameter("src")?.trim()?.lowercase(Locale.ROOT)
        if (rawSrc != null) {
          ALLOWLISTED_QUERY_SOURCES[rawSrc]?.let {
            return it
          }
        }
      }
      return when (uri.scheme?.lowercase(Locale.ROOT)) {
        "https",
        "http" -> HTTPS
        "aiedgegallery" -> LEGACY_SCHEME
        else -> CUSTOM_SCHEME
      }
    }

    /** Looks up a [DeepLinkSource] by its serialized [paramValue], or `null` if unrecognized. */
    fun fromParamValue(raw: String?): DeepLinkSource? = entries.firstOrNull { it.paramValue == raw }
  }
}

/** Entry action for opening Global Model Manager from navigation or deep links. */
sealed interface ModelManagerEntry {
  /** Open Global Model Manager at its default top state. */
  data object Default : ModelManagerEntry

  /** Open the model import configuration dialog for a direct model file [url]. */
  data class ImportDirectFile(val url: String, val source: DeepLinkSource? = null) :
    ModelManagerEntry

  /** Fetch and open the Hugging Face model card file picker for [modelId]. */
  data class ImportHuggingFaceRepo(
    val modelId: String,
    val requestedTaskSlug: String? = null,
    val query: String? = null,
    val source: DeepLinkSource? = null,
  ) : ModelManagerEntry

  /**
   * Center and highlight [modelName] in Global Model Manager, optionally presenting the "Try it
   * with ... task" selector bottom sheet immediately when [openTryIt] is `true`.
   */
  data class FocusModel(
    val modelName: String,
    val openTryIt: Boolean = false,
    val source: DeepLinkSource? = null,
  ) : ModelManagerEntry
}

/** Navigation target resolved from an incoming app deep-link [Uri]. */
sealed interface GalleryDeepLinkTarget {
  /** Open Global Model Manager with [entry]. */
  data class OpenModelManager(val entry: ModelManagerEntry) : GalleryDeepLinkTarget

  /**
   * Open [taskId] with [modelName] selected and optional initial [query]. When [keepManagerOnStack]
   * is `true`, Global Model Manager is kept underneath on the back stack so back navigation returns
   * to the focused model.
   */
  data class OpenTask(
    val taskId: String,
    val modelName: String,
    val query: String? = null,
    val keepManagerOnStack: Boolean = false,
  ) : GalleryDeepLinkTarget
}

/**
 * Pure resolver for all AI Edge Gallery deep-link URIs (`com.google.ai.edge.gallery://`,
 * `aiedgegallery://`, and `https://developers.google.com/edge/gallery/open`).
 */
object GalleryDeepLink {
  private val SUPPORTED_CUSTOM_SCHEMES = setOf("com.google.ai.edge.gallery", "aiedgegallery")

  /**
   * Public hyphenated URL slugs accepted by the `?task=` query parameter on model deep links.
   * Internal task codenames (e.g. `llm_chat`, `smart_album`, `llm_test`) are intentionally not
   * accepted here so public links never depend on or expose internal identifiers.
   */
  private val PUBLIC_TASK_SLUGS =
    mapOf(
      "ai-chat" to BuiltInTaskId.LLM_CHAT,
      "agent-skills" to BuiltInTaskId.LLM_AGENT_CHAT,
      "ask-image" to BuiltInTaskId.LLM_ASK_IMAGE,
      "audio-scribe" to BuiltInTaskId.LLM_ASK_AUDIO,
      "prompt-lab" to BuiltInTaskId.LLM_PROMPT_LAB,
      "tiny-garden" to BuiltInTaskId.LLM_TINY_GARDEN,
      "mobile-actions" to BuiltInTaskId.LLM_MOBILE_ACTIONS,
      "instant-media-search" to BuiltInTaskId.SMART_ALBUM,
      "video-moment-finder" to BuiltInTaskId.VIDEO_MOMENT_FINDER,
      "scrapbook" to BuiltInTaskId.MP_SCRAPBOOK,
    )

  /**
   * Maps a public URL task slug (such as `"ai-chat"` or `"agent-skills"`) to its built-in task ID.
   * Returns `null` for unknown values and internal task codenames.
   */
  fun publicTaskId(rawSlug: String): String? {
    val normalized = rawSlug.trim().lowercase(Locale.ROOT)
    return PUBLIC_TASK_SLUGS[normalized]
  }

  /** Builds a canonical Hugging Face `/resolve/main/<filePath>` URL with per-segment encoding. */
  fun huggingFaceResolveUrl(modelId: String, fileName: String): String {
    val encodedPath = HfUrlInfo.percentEncodeFilePath(fileName)
    return "https://huggingface.co/$modelId/resolve/main/$encodedPath"
  }

  /**
   * Resolves a single-file Hugging Face repository against the existing catalog.
   *
   * Returns an existing-catalog target ([GalleryDeepLinkTarget.OpenTask] or
   * [ModelManagerEntry.FocusModel]) only when the repository has exactly one device-compatible file
   * and that file already exists in [models]. Returns `null` when the model card should be shown
   * (first-time import or multi-file repository).
   */
  fun resolveExistingSingleFileRepo(
    modelId: String,
    compatibleFileNames: List<String>,
    requestedTaskSlug: String? = null,
    query: String? = null,
    source: DeepLinkSource? = null,
    models: List<Model>,
    tasks: List<Task>,
    downloadStatuses: Map<String, ModelDownloadStatus>,
  ): GalleryDeepLinkTarget? {
    if (compatibleFileNames.size != 1) return null
    val fileUrl = huggingFaceResolveUrl(modelId = modelId, fileName = compatibleFileNames[0])
    val target =
      resolveModelImportTarget(
        rawImportUrl = fileUrl,
        requestedTaskSlug = requestedTaskSlug,
        query = query,
        source = source,
        models = models,
        tasks = tasks,
        downloadStatuses = downloadStatuses,
      )
    return when (target) {
      is GalleryDeepLinkTarget.OpenTask -> target
      is GalleryDeepLinkTarget.OpenModelManager ->
        if (target.entry is ModelManagerEntry.FocusModel) target else null
    }
  }

  /**
   * Resolves an incoming deep-link [uri] against all known main [models], [tasks], and
   * [downloadStatuses] (plus optional [supplementaryModels] for precise
   * `model/<taskId>/<modelName>` links), or returns `null` when the URI does not match a valid
   * target.
   */
  fun resolve(
    uri: Uri,
    models: List<Model>,
    tasks: List<Task>,
    downloadStatuses: Map<String, ModelDownloadStatus>,
    supplementaryModels: List<Model> = emptyList(),
  ): GalleryDeepLinkTarget? {
    if (uri.isOpaque) return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
    val host = uri.host?.lowercase(Locale.ROOT)
    val source = DeepLinkSource.fromUri(uri)

    // 1. Precise model deep links: com.google.ai.edge.gallery://model/<taskId>/<modelName>
    if (scheme in SUPPORTED_CUSTOM_SCHEMES && host == "model") {
      if (uri.pathSegments.size < 2) {
        return null
      }
      val taskId = uri.pathSegments[uri.pathSegments.size - 2]
      val modelName = uri.pathSegments.last()
      val task = tasks.firstOrNull { it.id == taskId } ?: return null
      val model =
        models.firstOrNull { it.name == modelName }
          ?: supplementaryModels.firstOrNull { it.name == modelName }
          ?: return null
      val query = uri.getQueryParameter("query")?.takeIf { it.isNotEmpty() }
      return GalleryDeepLinkTarget.OpenTask(taskId = task.id, modelName = model.name, query = query)
    }

    // 2. Global Model Manager, import, and HTTPS launcher deep links.
    if (isModelManagerOrImportLink(scheme = scheme, host = host, path = uri.path)) {
      val rawImportUrl =
        uri.getQueryParameter("import_url")?.trim()?.takeIf { it.isNotEmpty() }
          ?: uri.getQueryParameter("url")?.trim()
      val requestedTaskSlug = uri.getQueryParameter("task")?.trim()
      val query = uri.getQueryParameter("query")?.takeIf { it.isNotEmpty() }
      return resolveModelImportTarget(
        rawImportUrl = rawImportUrl,
        requestedTaskSlug = requestedTaskSlug,
        query = query,
        source = source,
        models = models,
        tasks = tasks,
        downloadStatuses = downloadStatuses,
      )
    }

    // 3. Dynamic task-level deep links: com.google.ai.edge.gallery://<taskId>
    val rawHost = uri.host
    if (scheme in SUPPORTED_CUSTOM_SCHEMES && rawHost != null) {
      val task = tasks.firstOrNull { it.id == rawHost } ?: return null
      val defaultModel =
        task.models.firstOrNull { model ->
          downloadStatuses[model.name]?.status == ModelDownloadStatusType.SUCCEEDED
        } ?: task.models.firstOrNull() ?: return null
      val query = uri.getQueryParameter("query")?.takeIf { it.isNotEmpty() }
      return GalleryDeepLinkTarget.OpenTask(
        taskId = task.id,
        modelName = defaultModel.name,
        query = query,
      )
    }

    return null
  }

  /**
   * Returns `true` when [uri] targets the canonical
   * `https://developers.google.com/edge/gallery/open` universal deep-link launcher.
   */
  fun isUniversalModelOpenUri(uri: Uri): Boolean {
    if (uri.isOpaque) return false
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
    val host = uri.host?.lowercase(Locale.ROOT)
    val path = uri.path
    return scheme == "https" &&
      host == "developers.google.com" &&
      (path == "/edge/gallery/open" || path?.startsWith("/edge/gallery/open/") == true)
  }

  private fun isModelManagerOrImportLink(scheme: String, host: String?, path: String?): Boolean {
    if (
      scheme in SUPPORTED_CUSTOM_SCHEMES && (host == "global_model_manager" || host == "import")
    ) {
      return true
    }
    return scheme == "https" &&
      host == "developers.google.com" &&
      (path == "/edge/gallery/open" || path?.startsWith("/edge/gallery/open/") == true)
  }

  /**
   * Resolves a model import URL (direct file or Hugging Face repository) against the active catalog
   * and download statuses.
   */
  fun resolveModelImportTarget(
    rawImportUrl: String?,
    requestedTaskSlug: String? = null,
    query: String? = null,
    source: DeepLinkSource? = null,
    models: List<Model>,
    tasks: List<Task>,
    downloadStatuses: Map<String, ModelDownloadStatus>,
  ): GalleryDeepLinkTarget {
    val trimmedUrl = rawImportUrl?.trim().orEmpty()
    val canonicalTargetUrl = HfUrlInfo.canonicalizeModelUrl(trimmedUrl)
    if (canonicalTargetUrl.isEmpty()) {
      return GalleryDeepLinkTarget.OpenModelManager(ModelManagerEntry.Default)
    }

    val urlInfo = extractHfUrlInfo(trimmedUrl)
    if (!urlInfo.isDirectModelFile) {
      val repoModelId = urlInfo.modelId
      val cleanTaskSlug = requestedTaskSlug?.trim()?.takeIf { it.isNotEmpty() }
      val entry =
        if (repoModelId != null) {
          ModelManagerEntry.ImportHuggingFaceRepo(
            modelId = repoModelId,
            requestedTaskSlug = cleanTaskSlug,
            query = query,
            source = source,
          )
        } else {
          ModelManagerEntry.ImportDirectFile(url = trimmedUrl, source = source)
        }
      return GalleryDeepLinkTarget.OpenModelManager(entry)
    }

    val matchedModel =
      findMatchingModel(canonicalTargetUrl = canonicalTargetUrl, urlInfo = urlInfo, models = models)
    if (matchedModel == null) {
      return GalleryDeepLinkTarget.OpenModelManager(
        ModelManagerEntry.ImportDirectFile(
          url = urlInfo.toResolveDownloadUrl(trimmedUrl),
          source = source,
        )
      )
    }

    val isDownloaded =
      downloadStatuses[matchedModel.name]?.status == ModelDownloadStatusType.SUCCEEDED
    if (!isDownloaded) {
      return GalleryDeepLinkTarget.OpenModelManager(
        ModelManagerEntry.FocusModel(
          modelName = matchedModel.name,
          openTryIt = false,
          source = source,
        )
      )
    }

    val resolvedTaskId = requestedTaskSlug?.let(::publicTaskId)
    val matchingTask =
      if (resolvedTaskId != null) {
        tasks.firstOrNull { task ->
          task.id == resolvedTaskId && task.models.any { it.name == matchedModel.name }
        }
      } else {
        null
      }

    return if (matchingTask != null) {
      GalleryDeepLinkTarget.OpenTask(
        taskId = matchingTask.id,
        modelName = matchedModel.name,
        query = query,
        keepManagerOnStack = true,
      )
    } else {
      GalleryDeepLinkTarget.OpenModelManager(
        ModelManagerEntry.FocusModel(
          modelName = matchedModel.name,
          openTryIt = true,
          source = source,
        )
      )
    }
  }

  private fun findMatchingModel(
    canonicalTargetUrl: String,
    urlInfo: HfUrlInfo,
    models: List<Model>,
  ): Model? {
    val prioritizedModels = models.sortedBy { it.downloadInfo.imported }
    prioritizedModels
      .firstOrNull { model ->
        val modelCanonicalUrl = HfUrlInfo.canonicalizeModelUrl(model.downloadInfo.url)
        modelCanonicalUrl.isNotEmpty() && modelCanonicalUrl == canonicalTargetUrl
      }
      ?.let {
        return it
      }

    val targetRepoId = urlInfo.modelId
    val targetFilePath = urlInfo.fileName
    val targetRevision = urlInfo.revision
    val isDefaultRevision =
      targetRevision == null || targetRevision.equals("main", ignoreCase = true)
    if (!isDefaultRevision || targetRepoId.isNullOrEmpty() || targetFilePath.isNullOrEmpty()) {
      return null
    }
    val targetBaseFile = targetFilePath.substringAfterLast('/')
    return prioritizedModels.firstOrNull { model ->
      !model.downloadInfo.imported &&
        model.modelId.equals(targetRepoId, ignoreCase = true) &&
        model.downloadInfo.downloadFileName.equals(targetBaseFile, ignoreCase = true)
    }
  }
}
