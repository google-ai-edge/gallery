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

package com.google.ai.edge.gallery.data

import android.os.Build
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// Keys used to send/receive data to Work.
const val KEY_MODEL_URL = "KEY_MODEL_URL"
const val KEY_MODEL_NAME = "KEY_MODEL_NAME"
const val KEY_MODEL_COMMIT_HASH = "KEY_MODEL_COMMIT_HASH"
const val KEY_MODEL_DOWNLOAD_MODEL_DIR = "KEY_MODEL_DOWNLOAD_MODEL_DIR"
const val KEY_MODEL_DOWNLOAD_FILE_NAME = "KEY_MODEL_DOWNLOAD_FILE_NAME"
const val KEY_MODEL_TOTAL_BYTES = "KEY_MODEL_TOTAL_BYTES"
/**
 * The key of the bytes a download has written so far. In the output of a failed download, it is
 * only set when a partial file is left to resume, and counts every file of the download on disk.
 */
const val KEY_MODEL_DOWNLOAD_RECEIVED_BYTES = "KEY_MODEL_DOWNLOAD_RECEIVED_BYTES"
const val KEY_MODEL_DOWNLOAD_RATE = "KEY_MODEL_DOWNLOAD_RATE"
const val KEY_MODEL_DOWNLOAD_REMAINING_MS = "KEY_MODEL_DOWNLOAD_REMAINING_SECONDS"
const val KEY_MODEL_DOWNLOAD_ERROR_MESSAGE = "KEY_MODEL_DOWNLOAD_ERROR_MESSAGE"
/**
 * The key of a failed download's error type, a short, low-cardinality category for analytics:
 * [ERROR_TYPE_MISSING_URL], [ERROR_TYPE_HTTP_PREFIX] followed by the HTTP status code,
 * [ERROR_TYPE_OUT_OF_STORAGE], or the simple class name of the exception that failed the download,
 * such as "SocketException".
 */
const val KEY_MODEL_DOWNLOAD_ERROR_TYPE = "KEY_MODEL_DOWNLOAD_ERROR_TYPE"
/** The prefix of the error type of a non-2xx HTTP response, followed by the status code. */
const val ERROR_TYPE_HTTP_PREFIX = "http_"
/** The error type of a download request without a URL or file name. */
const val ERROR_TYPE_MISSING_URL = "missing_url"
/** The error type logged for a failure that reported no error type. */
const val ERROR_TYPE_UNKNOWN = "unknown"
/** The error type of a download whose files don't fit in the free storage, e.g. once unzipped. */
const val ERROR_TYPE_OUT_OF_STORAGE = "out_of_storage"
const val KEY_MODEL_DOWNLOAD_AUTH_ERROR = "KEY_MODEL_DOWNLOAD_AUTH_ERROR"
const val KEY_MODEL_DOWNLOAD_ACCESS_TOKEN = "KEY_MODEL_DOWNLOAD_ACCESS_TOKEN"
const val KEY_MODEL_EXTRA_DATA_URLS = "KEY_MODEL_EXTRA_DATA_URLS"
const val KEY_MODEL_EXTRA_DATA_DOWNLOAD_FILE_NAMES = "KEY_MODEL_EXTRA_DATA_DOWNLOAD_FILE_NAMES"
const val KEY_MODEL_EXTRA_DATA_OUTPUT_DIR = "KEY_MODEL_EXTRA_DATA_OUTPUT_DIR"
const val KEY_MODEL_IS_ZIP = "KEY_MODEL_IS_ZIP"
const val KEY_MODEL_UNZIPPED_DIR = "KEY_MODEL_UNZIPPED_DIR"
const val KEY_MODEL_START_UNZIPPING = "KEY_MODEL_START_UNZIPPING"
const val KEY_MODEL_IS_IMPORTED = "KEY_MODEL_IS_IMPORTED"
const val KEY_MODEL_EXTRA_DATA_ONLY = "KEY_MODEL_EXTRA_DATA_ONLY"

// Default values for LLM models.
const val DEFAULT_MAX_TOKEN = 1024
const val DEFAULT_TOPK = 64
const val DEFAULT_TOPP = 0.95f
const val DEFAULT_TEMPERATURE = 1.0f
const val DEFAULT_MAX_OUTPUT_TOKEN = 1024
val DEFAULT_ACCELERATORS: List<Accelerator> = listOf(Accelerator.GPU)
val DEFAULT_VISION_ACCELERATOR: Accelerator = Accelerator.GPU

// LiteRT LM Engine constants.
const val THOUGHT_CHANNEL = "thought"

// Max number of images allowed in a chat session. This is the app-wide upper bound: the chat UI
// never lets the user attach more than this, and allowlist values above it are clamped. Individual
// models may be capped lower through the allowlist's `llmMaxImageCount` (see
// AllowedModel.llmMaxImageCount for the per-runtime defaults when the field is absent and
// LlmProfile.maxImageCount / Model.maxImageCount for how the limit reaches the UI).
const val MAX_IMAGE_COUNT = 10

// Max number of skills recommended in a "agent skills" session.
const val MAX_RECOMMENDED_SKILL_COUNT = 15

// Max number of audio clip in an "ask audio" session.
const val MAX_AUDIO_CLIP_COUNT = 1

// Max audio clip duration in seconds.
const val MAX_AUDIO_CLIP_DURATION_SEC = 30

// Audio-recording related consts.
const val SAMPLE_RATE = 16000

// The size the icon shown under each of the model names in the model list screen.
val MODEL_INFO_ICON_SIZE: Dp = 18.dp

// The extension of the tmp download files.
const val TMP_FILE_EXT = "gallerytmp"

// The extension of marker files indicating an extra data zip was already unpacked.
const val UNPACKED_FILE_EXT = "unpacked"

// Directory under modelsDir for extra data files shared across independent model cards.
const val SHARED_EXTRA_DATA_DIR = "__shared_extra_data"

// Current device's SOC in lowercase.
val SOC: String =
  (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      Build.SOC_MODEL
    } else {
      ""
    })
    .lowercase()

// URLs for Agent Skills.
object AgentSkillsURLs {
  const val REPOSITORY = "https://github.com/google-ai-edge/gallery/tree/main/skills"
  const val DISCUSSIONS = "https://github.com/google-ai-edge/gallery/discussions/categories/skills"
}
