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

package com.google.ai.edge.gallery.huggingface

import android.util.Log
import com.google.ai.edge.gallery.data.HuggingFaceUrls
import com.google.ai.edge.gallery.di.IoDispatcher
import com.google.ai.edge.gallery.proto.HfModelItemProto
import com.google.ai.edge.gallery.proto.HfSiblingProto
import com.google.ai.edge.gallery.proto.HfSortOptionProto
import com.google.ai.edge.gallery.proto.hfModelItemProto
import com.google.ai.edge.gallery.proto.hfSiblingProto
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

private const val TAG = "AGHfApiClient"
private const val HF_API_BASE_URL = "https://huggingface.co/api"
private const val USER_AGENT = "AIEdgeGallery/1.0 (Android)"

/** HTTP status exception surfaced by [HuggingFaceApiClient.executeGetRequest]. */
class HfHttpException(val statusCode: Int, message: String) : IOException(message)

open class HuggingFaceApiClient
@Inject
constructor(@IoDispatcher private val ioDispatcher: CoroutineDispatcher) {

  /**
   * Fetches models from the Hugging Face API and applies official community promotion sorting.
   * Search fetching and model sorting are decoupled via [fetchModels] and [sortModels].
   *
   * @return The sorted list of compatible models (empty when the request succeeds with `200 OK` and
   *   zero compatible models match [query]).
   * @throws IOException when the HTTP request fails or the response body is not a valid JSON array.
   */
  open suspend fun searchModels(
    query: String = "",
    sort: HfSortOptionProto = HfSortOptionProto.HF_SORT_OPTION_DOWNLOADS,
    limit: Int = 50,
    accessToken: String? = null,
  ): List<HfModelItemProto> {
    val rawModels =
      fetchModels(query = query, sort = sort, limit = limit, accessToken = accessToken)
    return sortModels(rawModels, sort)
  }

  /**
   * Fetches matching catalog items from the Hugging Face API with the given sort order.
   *
   * @return The list of compatible models (empty when the API returns `200 OK` with zero compatible
   *   matches).
   * @throws IOException when the HTTP request fails or the response body is not a valid JSON array.
   */
  open suspend fun fetchModels(
    query: String = "",
    sort: HfSortOptionProto = HfSortOptionProto.HF_SORT_OPTION_DOWNLOADS,
    limit: Int = 50,
    accessToken: String? = null,
  ): List<HfModelItemProto> =
    withContext(ioDispatcher) {
      val urlString = buildApiUrl(query = query, sort = sort, limit = limit)
      val responseText = executeGetRequest(urlString = urlString, accessToken = accessToken)
      return@withContext parseModelListJson(responseText)
    }

  /**
   * Parses a Hugging Face `/api/models` JSON response into compatible [HfModelItemProto] items.
   *
   * @return The filtered list of compatible models (empty when the JSON array contains zero
   *   compatible models).
   * @throws IOException when [responseText] is malformed JSON or not a JSON array.
   */
  private fun parseModelListJson(responseText: String): List<HfModelItemProto> {
    val jsonElement =
      try {
        JsonParser.parseString(responseText)
      } catch (e: Exception) {
        Log.e(TAG, "Failed to parse model list JSON", e)
        throw IOException("Failed to parse Hugging Face model list JSON", e)
      }
    if (!jsonElement.isJsonArray) {
      throw IOException("Expected JSON array from Hugging Face model list API")
    }
    val jsonArray = jsonElement.asJsonArray
    val models = jsonArray.mapNotNull { element ->
      if (element.isJsonObject) parseHfModelItemProto(element.asJsonObject) else null
    }
    return models.filter { it.hasCompatibleModelFiles() }
  }

  private fun buildApiUrl(
    query: String,
    sort: HfSortOptionProto = HfSortOptionProto.HF_SORT_OPTION_DOWNLOADS,
    limit: Int,
  ): String {
    val queryParams =
      mutableListOf(
        "filter" to "litert-lm",
        "sort" to sort.queryValue,
        "direction" to "-1",
        "limit" to limit.toString(),
        "expand" to "siblings",
        "expand" to "tags",
        "expand" to "likes",
        "expand" to "downloads",
        "expand" to "lastModified",
        "expand" to "trendingScore",
      )
    if (query.isNotBlank()) {
      queryParams.add("search" to URLEncoder.encode(query.trim(), "UTF-8"))
    }
    val queryString = queryParams.joinToString("&") { (key, value) -> "$key=$value" }
    return "$HF_API_BASE_URL/models?$queryString"
  }

  /**
   * Fetches detailed model card information for a single Hugging Face model repository.
   *
   * @return The parsed [HfModelItemProto] if the response is a JSON object, or `null` if the
   *   response body is empty or not a JSON object.
   * @throws IOException when the HTTP request fails or the response body is malformed JSON.
   */
  open suspend fun getModelDetails(
    modelId: String,
    accessToken: String? = null,
  ): HfModelItemProto? =
    withContext(ioDispatcher) {
      if (!HfUrlInfo.isValidModelId(modelId)) {
        return@withContext null
      }
      val urlString = "$HF_API_BASE_URL/models/${modelId.trim()}?blobs=true"
      val responseText = executeGetRequest(urlString = urlString, accessToken = accessToken)

      if (responseText.isEmpty()) {
        return@withContext null
      }
      val jsonElement =
        try {
          JsonParser.parseString(responseText)
        } catch (e: Exception) {
          Log.e(TAG, "Failed to parse model details JSON for $modelId", e)
          throw IOException("Failed to parse Hugging Face model details JSON for $modelId", e)
        }
      if (jsonElement.isJsonObject) {
        return@withContext parseHfModelItemProto(jsonElement.asJsonObject)
      }
      return@withContext null
    }

  /**
   * Fetches the file size in bytes for a specific model file within a Hugging Face repository.
   *
   * @param modelId The Hugging Face model repository ID (e.g. "google/gemma-3-1b-it-litertlm").
   * @param fileName The target model file name or relative path (e.g.
   *   "gemma-3-1b-it-gpu-int4.litertlm").
   * @param accessToken Optional Bearer access token for authenticated API quota.
   * @return The file size in bytes if found and positive, or `null` otherwise.
   */
  open suspend fun getModelFileSize(
    modelId: String,
    fileName: String,
    accessToken: String? = null,
  ): Long? =
    withContext(ioDispatcher) {
      val details =
        try {
          getModelDetails(modelId, accessToken = accessToken)
        } catch (e: IOException) {
          val isAuthFailure =
            e is HfHttpException &&
              (e.statusCode == HttpURLConnection.HTTP_UNAUTHORIZED ||
                e.statusCode == HttpURLConnection.HTTP_FORBIDDEN)
          if (!accessToken.isNullOrEmpty() && isAuthFailure) {
            Log.w(
              TAG,
              "Authenticated model details lookup failed with HTTP ${(e as HfHttpException).statusCode} for $modelId; retrying anonymously",
              e,
            )
            try {
              getModelDetails(modelId, accessToken = null)
            } catch (retryError: IOException) {
              Log.w(TAG, "Anonymous model details lookup also failed for $modelId", retryError)
              null
            }
          } else {
            Log.w(TAG, "Failed to fetch model details for file size lookup: $modelId", e)
            null
          }
        } ?: return@withContext null
      val normalizedTarget = fileName.trimStart('/')
      val matchingSibling =
        details.siblingsList.firstOrNull { it.rfilename == normalizedTarget }
          ?: details.siblingsList
            .filter { it.rfilename.endsWith("/$normalizedTarget") }
            .singleOrNull()
      if (matchingSibling != null && matchingSibling.size > 0L) {
        return@withContext matchingSibling.size
      }
      return@withContext null
    }

  /**
   * Opens and configures an [HttpURLConnection] with default headers and optional authorization.
   */
  private fun openHttpConnection(
    urlString: String,
    accessToken: String? = null,
  ): HttpURLConnection {
    val url = URL(urlString)
    val connection = url.openConnection() as HttpURLConnection
    connection.requestMethod = "GET"
    connection.setRequestProperty("User-Agent", USER_AGENT)
    if (!accessToken.isNullOrEmpty()) {
      connection.setRequestProperty("Authorization", "Bearer $accessToken")
    }
    return connection
  }

  protected open fun executeGetRequest(urlString: String, accessToken: String? = null): String {
    Log.d(TAG, "Executing HF HTTP GET request: $urlString")
    return try {
      val connection = openHttpConnection(urlString = urlString, accessToken = accessToken)
      connection.connect()

      val responseCode = connection.responseCode
      if (responseCode == HttpURLConnection.HTTP_OK) {
        connection.inputStream.bufferedReader().use { it.readText() }
      } else {
        Log.e(TAG, "HF API returned HTTP $responseCode for URL: $urlString")
        throw HfHttpException(
          responseCode,
          "HF API returned HTTP $responseCode for URL: $urlString",
        )
      }
    } catch (e: IOException) {
      Log.e(TAG, "Failed HTTP GET request to HF API for URL: $urlString", e)
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "Failed HTTP GET request to HF API for URL: $urlString", e)
      throw IOException("Failed HTTP GET request to HF API for URL: $urlString", e)
    }
  }

  private fun parseHfModelItemProto(jsonObj: JsonObject): HfModelItemProto = hfModelItemProto {
    jsonObj.getOrNull("id")?.let { id = it.asString }
    jsonObj.getOrNull("author")?.let { author = it.asString }
    jsonObj.getOrNull("description")?.let { description = it.asString }
    jsonObj.getOrNull("downloads")?.let { downloads = it.asLong }
    jsonObj.getOrNull("likes")?.let { likes = it.asLong }
    jsonObj.getOrNull("lastModified")?.let { lastModified = it.asString }
    jsonObj.getOrNull("trendingScore")?.let { trendingScore = it.asLong }

    jsonObj
      .getAsJsonArray("tags")
      ?.filterNot { it.isJsonNull }
      ?.forEach { tag -> tags += tag.asString }

    // For each file (sibling) in the model, add a sibling proto to the model proto.
    jsonObj
      .getAsJsonArray("siblings")
      ?.filter { it.isJsonObject }
      ?.mapNotNull { parseHfSiblingProto(it.asJsonObject) }
      ?.forEach { sibling -> siblings += sibling }
  }

  private fun parseHfSiblingProto(sibObj: JsonObject): HfSiblingProto? {
    val filename = sibObj.getOrNull("rfilename")?.asString
    if (filename.isNullOrEmpty()) return null

    return hfSiblingProto {
      rfilename = filename
      parseSiblingFileSize(sibObj)?.let { size = it }
    }
  }

  private fun parseSiblingFileSize(sibObj: JsonObject): Long? =
    sibObj.getOrNull("size")?.asLong?.takeIf { it > 0L }
      ?: sibObj
        .getOrNull("lfs")
        ?.takeIf { it.isJsonObject }
        ?.asJsonObject
        ?.getOrNull("size")
        ?.asLong
        ?.takeIf { it > 0L }

  private fun JsonObject.getOrNull(member: String) =
    if (has(member) && !get(member).isJsonNull) get(member) else null

  companion object {
    /** Checks if the given URL belongs to Hugging Face (host contains "huggingface.co"). */
    fun isHuggingFaceUrl(url: String): Boolean = HuggingFaceUrls.isHuggingFaceUrl(url)
  }
}
