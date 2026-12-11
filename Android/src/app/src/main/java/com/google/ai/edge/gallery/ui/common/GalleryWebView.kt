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
import android.net.Uri
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.webkit.WebViewAssetLoader
import com.google.ai.edge.gallery.common.IMPORTED_SKILLS_HOST_SUFFIX
import com.google.ai.edge.gallery.common.LOCAL_URL_BASE
import com.google.ai.edge.gallery.common.LOCAL_URL_HOST
import com.google.ai.edge.gallery.common.extractHttpsOrigin as extractCommonHttpsOrigin
import com.google.ai.edge.gallery.common.getImportedSkillHost
import com.google.ai.edge.gallery.common.isLocalAppAssetHost
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "AGGalleryWebView"
private const val ASSETS_PATH_PREFIX = "/assets/"
private const val SKILLS_PATH_PREFIX = "/skills/"
private const val SKILLS_DIR_NAME = "skills"

private fun isAllowedWebScheme(uri: Uri?): Boolean {
  val scheme = uri?.scheme?.lowercase()
  return scheme == "https" || scheme == "http"
}

/** URL validation rules shared by the Gallery skill WebViews. */
object WebViewUrlPolicy {
  private val ALLOWED_MEDIA_RESOURCES_BY_BUILT_IN_ASSET_PATH =
    mapOf(
      "/assets/skills/text-spinner/assets/webview.html" to
        setOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
    )

  /**
   * Extracts a normalized `https://host` (or `https://host:port` for non-default ports) origin from
   * [url], or returns `null` if [url] is null, malformed, does not use the `https` scheme, or
   * contains a backslash, control character, or user-info component.
   */
  fun extractHttpsOrigin(url: String?): String? = extractCommonHttpsOrigin(url)

  internal fun isTrustedLocalAssetOrigin(uri: Uri?): Boolean {
    return extractHttpsOrigin(uri?.toString()) == LOCAL_URL_BASE
  }

  /** Returns `true` if [uri] targets the local app-assets domain or any subdomain of it. */
  fun isLocalAppAssetDomain(uri: Uri?): Boolean = isLocalAppAssetHost(uri?.host)

  /** Returns the deterministic isolated origin for a locally imported skill directory. */
  fun getImportedSkillOrigin(skillDirName: String): String {
    return "https://${getImportedSkillHost(skillDirName)}"
  }

  /**
   * Returns `true` if [url] points to a canonical built-in APK asset served from [LOCAL_URL_BASE]
   * under `/assets/`, rejecting dot-segment (`..` / `.`) and backslash path-normalization tricks.
   */
  fun isTrustedBuiltInAssetUrl(url: String?): Boolean {
    if (url.isNullOrEmpty() || '\\' in url) return false
    val uri = url.toUri()
    if (!isTrustedLocalAssetOrigin(uri)) return false
    val decodedPath = uri.path ?: return false
    if (
      decodedPath.length <= ASSETS_PATH_PREFIX.length || !decodedPath.startsWith(ASSETS_PATH_PREFIX)
    ) {
      return false
    }
    if ('\\' in decodedPath) return false
    return decodedPath.split('/').none { it == "." || it == ".." }
  }

  /**
   * Returns the set of [PermissionRequest] media resources allowed for [url], restricting media
   * permissions strictly to allowlisted built-in skill asset pages that require them.
   */
  fun allowedMediaResourcesForUrl(url: String?): Set<String> {
    if (url == null || !isTrustedBuiltInAssetUrl(url)) return emptySet()
    val path = url.toUri().path ?: return emptySet()
    return ALLOWED_MEDIA_RESOURCES_BY_BUILT_IN_ASSET_PATH[path].orEmpty()
  }

  /** Returns `true` if [url] is allowlisted to request WebView camera or microphone permissions. */
  fun isMediaPermissionAllowedUrl(url: String?): Boolean {
    return allowedMediaResourcesForUrl(url).isNotEmpty()
  }
}

private fun escapeHtmlAttribute(value: String): String {
  return buildString(value.length) {
    for (ch in value) {
      when (ch) {
        '&' -> append("&amp;")
        '<' -> append("&lt;")
        '>' -> append("&gt;")
        '"' -> append("&quot;")
        '\'' -> append("&#39;")
        else -> append(ch)
      }
    }
  }
}

internal fun buildIframeWrapperHtml(url: String): String {
  val escapedUrl = escapeHtmlAttribute(url)
  return """
  <html>
    <body style="margin:0;padding:0;">
      <iframe
          width="100%"
          height="100%"
          src="$escapedUrl"
          frameborder="0"
          style="border:0;">
      </iframe>
    </body>
  </html>
  """
    .trimIndent()
}

private fun createNotFoundResponse(): WebResourceResponse {
  return WebResourceResponse(
    "text/plain",
    "UTF-8",
    404,
    "Not Found",
    emptyMap(),
    ByteArrayInputStream(ByteArray(0)),
  )
}

/**
 * A base [WebViewClient] for [GalleryWebView] that handles local asset loading and logs page
 * finishing.
 */
open class BaseGalleryWebViewClient(private val context: Context) : WebViewClient() {
  private val skillsRootDir = File(context.filesDir, SKILLS_DIR_NAME)

  private val builtInAssetsLoader =
    WebViewAssetLoader.Builder()
      .addPathHandler(ASSETS_PATH_PREFIX, WebViewAssetLoader.AssetsPathHandler(context))
      .build()

  private val importedSkillPathHandler =
    WebViewAssetLoader.InternalStoragePathHandler(context, skillsRootDir)

  private val importedSkillAssetLoaders = ConcurrentHashMap<String, WebViewAssetLoader>()

  private fun getImportedSkillAssetLoader(host: String): WebViewAssetLoader {
    return importedSkillAssetLoaders.getOrPut(host) {
      WebViewAssetLoader.Builder()
        .setDomain(host)
        .addPathHandler(SKILLS_PATH_PREFIX, importedSkillPathHandler)
        .build()
    }
  }

  override fun shouldInterceptRequest(
    view: WebView?,
    request: WebResourceRequest?,
  ): WebResourceResponse? {
    val url = request?.url ?: return super.shouldInterceptRequest(view, request)
    val origin = WebViewUrlPolicy.extractHttpsOrigin(url.toString())
    if (origin == LOCAL_URL_BASE) {
      val rawPath = url.path ?: return createNotFoundResponse()
      return if (rawPath.startsWith(ASSETS_PATH_PREFIX)) {
        val normalizedUrl =
          if (url.authority == LOCAL_URL_HOST) url
          else url.buildUpon().authority(LOCAL_URL_HOST).build()
        builtInAssetsLoader.shouldInterceptRequest(normalizedUrl) ?: createNotFoundResponse()
      } else {
        Log.w(TAG, "Blocked WebView access to non-allowlisted built-in path: $rawPath")
        createNotFoundResponse()
      }
    }

    val host = origin?.removePrefix("https://")
    if (host != null && host.endsWith(IMPORTED_SKILLS_HOST_SUFFIX)) {
      val rawPath = url.path ?: return createNotFoundResponse()
      if (!rawPath.startsWith(SKILLS_PATH_PREFIX)) {
        Log.w(TAG, "Blocked WebView access to invalid imported skill path: $rawPath")
        return createNotFoundResponse()
      }
      val relativePath = rawPath.removePrefix(SKILLS_PATH_PREFIX)
      val skillDirName = relativePath.substringBefore("/")
      if (
        relativePath.isEmpty() ||
          skillDirName.isEmpty() ||
          getImportedSkillHost(skillDirName) != host ||
          !isValidSkillFile(relativePath)
      ) {
        return createNotFoundResponse()
      }
      val normalizedUrl =
        if (url.authority == host) url else url.buildUpon().authority(host).build()
      return getImportedSkillAssetLoader(host).shouldInterceptRequest(normalizedUrl)
        ?: createNotFoundResponse()
    }

    if (WebViewUrlPolicy.isLocalAppAssetDomain(url)) {
      Log.w(
        TAG,
        "Blocked WebView access to untrusted local asset URL (scheme=${url.scheme}, host=${url.host}, path=${url.path})",
      )
      return createNotFoundResponse()
    }

    return super.shouldInterceptRequest(view, request)
  }

  override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
    val url = request?.url ?: return true
    if (!isAllowedWebScheme(url)) {
      Log.w(TAG, "Blocked WebView navigation to unsafe scheme: ${url.scheme}")
      return true
    }
    return false
  }

  @Deprecated("Deprecated in Java")
  override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
    if (url.isNullOrEmpty() || !isAllowedWebScheme(url.toUri())) {
      Log.w(TAG, "Blocked WebView navigation to unsafe URL.")
      return true
    }
    return false
  }

  private fun isValidSkillFile(relativePath: String): Boolean {
    if ('\\' in relativePath) return false
    val segments = relativePath.split('/')
    if (segments.size < 2 || segments.any { it.isEmpty() || it == "." || it == ".." }) {
      return false
    }
    val skillDirName = segments.first()
    return try {
      val rootCanonical = skillsRootDir.canonicalFile
      val skillRootCanonical = File(rootCanonical, skillDirName).canonicalFile
      if (
        skillRootCanonical.parentFile != rootCanonical || skillRootCanonical.name != skillDirName
      ) {
        return false
      }
      val targetCanonical = File(rootCanonical, relativePath).canonicalFile
      targetCanonical.path.startsWith(skillRootCanonical.path + File.separator) &&
        targetCanonical.isFile
    } catch (e: IOException) {
      Log.w(TAG, "Failed to resolve canonical skill path", e)
      false
    }
  }
}

/**
 * A reusable Composable that wraps an Android WebView, providing common configurations and handling
 * for permissions, local asset loading, and JavaScript interfaces.
 */
@Composable
fun GalleryWebView(
  modifier: Modifier = Modifier,
  initialUrl: String? = null,
  useIframeWrapper: Boolean = false,
  preventParentScrolling: Boolean = false,
  allowRequestPermission: Boolean = false,
  onWebViewCreated: ((WebView) -> Unit)? = null,
  onConsoleMessage: ((ConsoleMessage?) -> Unit)? = null,
  onPermissionRequest: ((PermissionRequest?) -> Unit)? = null,
  customWebViewClient: WebViewClient? = null,
) {
  val context = LocalContext.current
  val currentAllowRequestPermission by rememberUpdatedState(allowRequestPermission)
  val currentOnConsoleMessage by rememberUpdatedState(onConsoleMessage)
  val currentOnPermissionRequest by rememberUpdatedState(onPermissionRequest)

  val curWebViewClient = remember {
    customWebViewClient ?: BaseGalleryWebViewClient(context = context)
  }
  var pendingPermissionRequest by remember { mutableStateOf<PermissionRequest?>(null) }
  var pendingAllowedResources by remember { mutableStateOf<Set<String>>(emptySet()) }

  val mediaPermissionLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grantResults: Map<String, Boolean> ->
      pendingPermissionRequest?.let { request ->
        val grantedWebResources = mutableListOf<String>()
        if (
          grantResults[Manifest.permission.CAMERA] == true &&
            PermissionRequest.RESOURCE_VIDEO_CAPTURE in request.resources &&
            PermissionRequest.RESOURCE_VIDEO_CAPTURE in pendingAllowedResources
        ) {
          grantedWebResources.add(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
        }
        if (
          grantResults[Manifest.permission.RECORD_AUDIO] == true &&
            PermissionRequest.RESOURCE_AUDIO_CAPTURE in request.resources &&
            PermissionRequest.RESOURCE_AUDIO_CAPTURE in pendingAllowedResources
        ) {
          grantedWebResources.add(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
        }
        if (grantedWebResources.isNotEmpty()) {
          request.grant(grantedWebResources.toTypedArray())
        } else {
          request.deny()
        }
        pendingPermissionRequest = null
        pendingAllowedResources = emptySet()
      }
    }

  AndroidView(
    modifier = modifier,
    factory = { ctx ->
      WebView(ctx).apply {
        layoutParams =
          ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
          )

        settings.apply {
          javaScriptEnabled = true
          domStorageEnabled = true
          allowFileAccess = false
          allowContentAccess = false
          mediaPlaybackRequiresUserGesture = false
        }

        if (preventParentScrolling) {
          setOnTouchListener { v, _ ->
            v.parent.requestDisallowInterceptTouchEvent(true)
            false
          }
        }

        webChromeClient =
          object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
              Log.d(
                TAG,
                "${consoleMessage?.message()} -- From line ${consoleMessage?.lineNumber()} of ${consoleMessage?.sourceId()}",
              )
              currentOnConsoleMessage?.invoke(consoleMessage)
              return super.onConsoleMessage(consoleMessage)
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
              if (request == null) return
              val allowedResources = WebViewUrlPolicy.allowedMediaResourcesForUrl(this@apply.url)
              val requestedResources = request.resources
              if (
                !currentAllowRequestPermission ||
                  !WebViewUrlPolicy.isTrustedLocalAssetOrigin(request.origin) ||
                  requestedResources.isEmpty() ||
                  requestedResources.any { it !in allowedResources }
              ) {
                Log.w(TAG, "Denied WebView permission request from origin: ${request.origin}")
                request.deny()
                return
              }

              currentOnPermissionRequest?.invoke(request)
                ?: run {
                  val permissionsToRequest = buildList {
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in requestedResources) {
                      add(Manifest.permission.CAMERA)
                    }
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in requestedResources) {
                      add(Manifest.permission.RECORD_AUDIO)
                    }
                  }

                  if (permissionsToRequest.isEmpty()) {
                    request.deny()
                    return
                  }

                  pendingPermissionRequest?.deny()
                  pendingPermissionRequest = request
                  pendingAllowedResources = allowedResources
                  mediaPermissionLauncher.launch(permissionsToRequest.toTypedArray())
                }
            }
          }

        webViewClient = curWebViewClient

        initialUrl?.let { url ->
          val parsedUri = url.toUri()
          if (isAllowedWebScheme(parsedUri)) {
            if (useIframeWrapper) {
              loadDataWithBaseURL(null, buildIframeWrapperHtml(url), "text/html", "UTF-8", null)
            } else {
              loadUrl(url)
            }
          } else {
            Log.w(TAG, "Blocked loading initialUrl with unsafe scheme: ${parsedUri.scheme}")
          }
        }
        onWebViewCreated?.invoke(this)
      }
    },
    onRelease = { webView ->
      webView.stopLoading()
      webView.destroy()
    },
  )
}
