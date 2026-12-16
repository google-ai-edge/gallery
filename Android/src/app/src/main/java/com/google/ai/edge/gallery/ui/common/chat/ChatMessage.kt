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

package com.google.ai.edge.gallery.ui.common.chat

import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.Dp
import com.google.ai.edge.gallery.agent.sessions.ContextCompactionAlgorithm
import com.google.ai.edge.gallery.agent.sessions.formatAttachedFilePrompt
import com.google.ai.edge.gallery.common.Classification
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.PromptTemplate
import com.google.ai.edge.gallery.proto.Skill
import com.google.ai.edge.gallery.tools.ProgressPanelStatus
import com.google.ai.edge.gallery.tools.ToolProgressEvent
import com.google.ai.edge.gallery.tools.ToolProgressStepTitle
import com.google.ai.edge.gallery.tools.ToolProgressTitle
import com.google.ai.edge.litertlm.Message
import java.util.UUID
import kotlinx.coroutines.sync.Mutex

private const val TAG = "AGChatMessage"

enum class ChatMessageType {
  INFO,
  WARNING,
  ERROR,
  TEXT,
  IMAGE,
  IMAGE_WITH_HISTORY,
  AUDIO_CLIP,
  FILE,
  LOADING,
  CLASSIFICATION,
  CONFIG_VALUES_CHANGE,
  BENCHMARK_RESULT,
  BENCHMARK_LLM_RESULT,
  PROMPT_TEMPLATES,
  WEBVIEW,
  COLLAPSABLE_PROGRESS_PANEL,
  THINKING,
  DIVIDER,
}

enum class ChatSide {
  USER,
  AGENT,
  SYSTEM,
}

/** Base class for a chat message. */
open class ChatMessage(
  open val type: ChatMessageType,
  open val side: ChatSide,
  open val latencyMs: Float = -1f,
  open val accelerator: String = "",
  open val hideSenderLabel: Boolean = false,
  open val disableBubbleShape: Boolean = false,
  open val id: String = UUID.randomUUID().toString(),
) {

  open fun clone(): ChatMessage {
    val cloned =
      ChatMessage(
        type = type,
        side = side,
        latencyMs = latencyMs,
        accelerator = accelerator,
        hideSenderLabel = hideSenderLabel,
        disableBubbleShape = disableBubbleShape,
        id = id,
      )
    return cloned
  }
}

/** Chat message for showing loading status. */
class ChatMessageLoading(
  var extraProgressLabel: String = "",
  override val accelerator: String = "",
) : ChatMessage(type = ChatMessageType.LOADING, side = ChatSide.AGENT, accelerator = accelerator) {
  override fun clone(): ChatMessageLoading {
    return ChatMessageLoading(extraProgressLabel = extraProgressLabel, accelerator = accelerator)
  }
}

/** Chat message for info (help). */
class ChatMessageInfo(val content: String) :
  ChatMessage(type = ChatMessageType.INFO, side = ChatSide.SYSTEM)

/** Chat message for warning message. */
class ChatMessageWarning(val content: String) :
  ChatMessage(type = ChatMessageType.WARNING, side = ChatSide.SYSTEM)

/** Chat message for error message. */
class ChatMessageError(val content: String) :
  ChatMessage(type = ChatMessageType.ERROR, side = ChatSide.SYSTEM)

/** Chat message for config values change. */
class ChatMessageConfigValuesChange(
  val model: Model,
  val oldValues: Map<String, Any>,
  val newValues: Map<String, Any>,
) : ChatMessage(type = ChatMessageType.CONFIG_VALUES_CHANGE, side = ChatSide.SYSTEM)

/** Chat message for showing a horizontal divider with centered text. */
class ChatMessageDivider(
  @StringRes val textResId: Int = 0,
  val text: String = "",
  val compactionAlgorithm: ContextCompactionAlgorithm? = null,
) : ChatMessage(type = ChatMessageType.DIVIDER, side = ChatSide.SYSTEM) {
  override fun clone(): ChatMessageDivider {
    return ChatMessageDivider(
      textResId = textResId,
      text = text,
      compactionAlgorithm = compactionAlgorithm,
    )
  }
}

/** Chat message for plain text. */
open class ChatMessageText(
  val content: String,
  override val side: ChatSide,
  // Negative numbers will hide the latency display.
  override val latencyMs: Float = 0f,
  val isMarkdown: Boolean = true,

  // Benchmark result for LLM response.
  var llmBenchmarkResult: ChatMessageBenchmarkLlmResult? = null,
  override val accelerator: String = "",
  override val hideSenderLabel: Boolean = false,
  var data: Any? = null,
  override val id: String = UUID.randomUUID().toString(),
) :
  ChatMessage(
    type = ChatMessageType.TEXT,
    side = side,
    latencyMs = latencyMs,
    accelerator = accelerator,
    hideSenderLabel = hideSenderLabel,
    id = id,
  ) {
  override fun clone(): ChatMessageText {
    val cloned =
      ChatMessageText(
        content = content,
        side = side,
        latencyMs = latencyMs,
        accelerator = accelerator,
        isMarkdown = isMarkdown,
        llmBenchmarkResult = llmBenchmarkResult,
        hideSenderLabel = hideSenderLabel,
        data = data,
        id = id,
      )
    return cloned
  }
}

/** Chat message for images. */
class ChatMessageImage(
  val bitmaps: List<Bitmap>,
  val imageBitMaps: List<ImageBitmap>,
  val maxSize: Int = 200,
  override val side: ChatSide,
  override val latencyMs: Float = 0f,
  override val accelerator: String = "",
  override val hideSenderLabel: Boolean = false,
  /**
   * Caches the local absolute file paths to avoid redundant PNG compressions across session
   * updates.
   */
  var persistedPaths: List<String>? = null,
) :
  ChatMessage(
    type = ChatMessageType.IMAGE,
    side = side,
    latencyMs = latencyMs,
    accelerator = accelerator,
    hideSenderLabel = hideSenderLabel,
  ) {
  /** Mutex guarding [persistedPaths] initialization during concurrent serialization. */
  internal val persistenceMutex = Mutex()

  override fun clone(): ChatMessageImage {
    return ChatMessageImage(
      bitmaps = bitmaps.toList(),
      imageBitMaps = imageBitMaps.toList(),
      side = side,
      latencyMs = latencyMs,
      accelerator = accelerator,
      hideSenderLabel = hideSenderLabel,
      persistedPaths = persistedPaths?.toList(),
    )
  }
}

/** Chat message for audio clip. */
class ChatMessageAudioClip(
  val audioData: ByteArray,
  val sampleRate: Int,
  override val side: ChatSide,
  override val latencyMs: Float = 0f,
  /**
   * Caches the local absolute file path to bypass redundant disk write I/O during session saves.
   */
  var persistedPath: String? = null,
) : ChatMessage(type = ChatMessageType.AUDIO_CLIP, side = side, latencyMs = latencyMs) {
  /** Mutex guarding [persistedPath] initialization during concurrent serialization. */
  internal val persistenceMutex = Mutex()

  override fun clone(): ChatMessageAudioClip {
    return ChatMessageAudioClip(
      audioData = audioData,
      sampleRate = sampleRate,
      side = side,
      latencyMs = latencyMs,
      persistedPath = persistedPath,
    )
  }

  fun genByteArrayForWav(): ByteArray {
    val header = ByteArray(44)

    val pcmDataSize = audioData.size
    val wavFileSize = pcmDataSize + 44 // 44 bytes for the header
    val channels = 1 // Mono
    val bitsPerSample: Short = 16
    val byteRate = sampleRate * channels * bitsPerSample / 8
    Log.d(TAG, "Wav metadata: sampleRate: $sampleRate")

    // RIFF/WAVE header
    header[0] = 'R'.code.toByte()
    header[1] = 'I'.code.toByte()
    header[2] = 'F'.code.toByte()
    header[3] = 'F'.code.toByte()
    header[4] = (wavFileSize and 0xff).toByte()
    header[5] = (wavFileSize shr 8 and 0xff).toByte()
    header[6] = (wavFileSize shr 16 and 0xff).toByte()
    header[7] = (wavFileSize shr 24 and 0xff).toByte()
    header[8] = 'W'.code.toByte()
    header[9] = 'A'.code.toByte()
    header[10] = 'V'.code.toByte()
    header[11] = 'E'.code.toByte()
    header[12] = 'f'.code.toByte()
    header[13] = 'm'.code.toByte()
    header[14] = 't'.code.toByte()
    header[15] = ' '.code.toByte()
    header[16] = 16
    header[17] = 0
    header[18] = 0
    header[19] = 0 // Sub-chunk size (16 for PCM)
    header[20] = 1
    header[21] = 0 // Audio format (1 for PCM)
    header[22] = channels.toByte()
    header[23] = 0 // Number of channels
    header[24] = (sampleRate and 0xff).toByte()
    header[25] = (sampleRate shr 8 and 0xff).toByte()
    header[26] = (sampleRate shr 16 and 0xff).toByte()
    header[27] = (sampleRate shr 24 and 0xff).toByte()
    header[28] = (byteRate and 0xff).toByte()
    header[29] = (byteRate shr 8 and 0xff).toByte()
    header[30] = (byteRate shr 16 and 0xff).toByte()
    header[31] = (byteRate shr 24 and 0xff).toByte()
    header[32] = (channels * bitsPerSample / 8).toByte()
    header[33] = 0 // Block align
    header[34] = bitsPerSample.toByte()
    header[35] = (bitsPerSample.toInt() shr 8 and 0xff).toByte() // Bits per sample
    header[36] = 'd'.code.toByte()
    header[37] = 'a'.code.toByte()
    header[38] = 't'.code.toByte()
    header[39] = 'a'.code.toByte()
    header[40] = (pcmDataSize and 0xff).toByte()
    header[41] = (pcmDataSize shr 8 and 0xff).toByte()
    header[42] = (pcmDataSize shr 16 and 0xff).toByte()
    header[43] = (pcmDataSize shr 24 and 0xff).toByte()

    return header + audioData
  }

  fun getDurationInSeconds(): Float {
    // PCM 16-bit
    val bytesPerSample = 2
    val bytesPerFrame = bytesPerSample * 1 // mono
    val totalFrames = audioData.size.toFloat() / bytesPerFrame
    return totalFrames / sampleRate
  }
}

/**
 * Whether an attached file with the given display [name] and local copy at [path] is a PDF. The
 * local copy of a PDF always has a `.pdf` extension, even when its display name does not.
 */
internal fun isPdfFile(name: String, path: String?): Boolean =
  name.endsWith(".pdf", ignoreCase = true) || path?.endsWith(".pdf", ignoreCase = true) == true

/** Chat message for attached text, markdown, or PDF files. */
class ChatMessageFile(
  val name: String,
  val content: String,
  val sizeString: String = "",
  val uri: Uri? = null,
  override val side: ChatSide = ChatSide.USER,
  override val latencyMs: Float = 0f,
  override val accelerator: String = "",
  override val hideSenderLabel: Boolean = false,
  /** Absolute path to the app-private copy of the file made when it was picked. */
  val localPath: String? = null,
  /**
   * Caches the session-scoped local absolute file path to bypass redundant disk write I/O during
   * session saves.
   */
  var persistedPath: String? = null,
) :
  ChatMessage(
    type = ChatMessageType.FILE,
    side = side,
    latencyMs = latencyMs,
    accelerator = accelerator,
    hideSenderLabel = hideSenderLabel,
  ) {
  /** Mutex guarding [persistedPath] initialization during concurrent serialization. */
  internal val persistenceMutex = Mutex()

  /** Path to the best available local copy of the file, or null if there is none. */
  val filePath: String?
    get() = persistedPath ?: localPath

  /** Whether the attached file is a PDF document. */
  val isPdf: Boolean
    get() = isPdfFile(name = name, path = filePath)

  override fun clone(): ChatMessageFile {
    return ChatMessageFile(
      name = name,
      content = content,
      sizeString = sizeString,
      uri = uri,
      side = side,
      latencyMs = latencyMs,
      accelerator = accelerator,
      hideSenderLabel = hideSenderLabel,
      localPath = localPath,
      persistedPath = persistedPath,
    )
  }
}

/** Chat message for images with history. */
class ChatMessageImageWithHistory(
  val bitmaps: List<Bitmap>,
  val imageBitMaps: List<ImageBitmap>,
  val totalIterations: Int,
  override val side: ChatSide,
  override val latencyMs: Float = 0f,
  var curIteration: Int = 0, // 0-based
) : ChatMessage(type = ChatMessageType.IMAGE_WITH_HISTORY, side = side, latencyMs = latencyMs) {
  fun isRunning(): Boolean {
    return curIteration < totalIterations - 1
  }
}

/** Chat message for showing classification result. */
class ChatMessageClassification(
  val classifications: List<Classification>,
  override val latencyMs: Float = 0f,
  // Typical android phone width is > 320dp
  val maxBarWidth: Dp? = null,
) : ChatMessage(type = ChatMessageType.CLASSIFICATION, side = ChatSide.AGENT, latencyMs = latencyMs)

/** A stat used in benchmark result. */
data class Stat(val id: String, val label: String, val unit: String)

/** Chat message for showing benchmark result. */
class ChatMessageBenchmarkResult(
  val orderedStats: List<Stat>,
  val statValues: MutableMap<String, Float>,
  val values: List<Float>,
  val histogram: Histogram,
  val warmupCurrent: Int,
  val warmupTotal: Int,
  val iterationCurrent: Int,
  val iterationTotal: Int,
  override val latencyMs: Float = 0f,
  val highlightStat: String = "",
) :
  ChatMessage(
    type = ChatMessageType.BENCHMARK_RESULT,
    side = ChatSide.AGENT,
    latencyMs = latencyMs,
  ) {
  fun isWarmingUp(): Boolean {
    return warmupCurrent < warmupTotal
  }

  fun isRunning(): Boolean {
    return iterationCurrent < iterationTotal
  }
}

/** Chat message for showing LLM benchmark result. */
class ChatMessageBenchmarkLlmResult(
  val orderedStats: List<Stat>,
  val statValues: MutableMap<String, Float>,
  val running: Boolean,
  override val latencyMs: Float = 0f,
  override val accelerator: String = "",
) :
  ChatMessage(
    type = ChatMessageType.BENCHMARK_LLM_RESULT,
    side = ChatSide.AGENT,
    latencyMs = latencyMs,
    accelerator = accelerator,
  )

data class Histogram(val buckets: List<Int>, val maxCount: Int, val highlightBucketIndex: Int = -1)

/** Chat message for showing prompt templates. */
class ChatMessagePromptTemplates(
  val templates: List<PromptTemplate>,
  val showMakeYourOwn: Boolean = true,
) : ChatMessage(type = ChatMessageType.PROMPT_TEMPLATES, side = ChatSide.SYSTEM)

/** Chat message for showing a WebView. */
class ChatMessageWebView(
  val url: String,
  val iframe: Boolean,
  val aspectRatio: Float,
  override val side: ChatSide = ChatSide.AGENT,
  override val hideSenderLabel: Boolean = false,
) :
  ChatMessage(
    type = ChatMessageType.WEBVIEW,
    side = side,
    hideSenderLabel = hideSenderLabel,
    disableBubbleShape = true,
  ) {
  override fun clone(): ChatMessageWebView {
    return ChatMessageWebView(
      url = url,
      iframe = iframe,
      aspectRatio = aspectRatio,
      side = side,
      hideSenderLabel = hideSenderLabel,
    )
  }
}

data class ProgressPanelItem(
  val title: String,
  val description: String,
  val progressStepTitle: ToolProgressStepTitle? = null,
)

enum class LogMessageLevel {
  Info,
  Warning,
  Error,
}

data class LogMessage(
  val level: LogMessageLevel = LogMessageLevel.Info,
  val source: String = "",
  val lineNumber: Int = -1,
  val message: String = "",
)

/** Domain icon identifier shown when a [ChatMessageCollapsableProgressPanel] completes. */
enum class ProgressPanelIcon {
  CHECK,
  SKILL,
}

/** Chat message for showing a collapsable progress panel. */
class ChatMessageCollapsableProgressPanel(
  val title: String,
  val status: ProgressPanelStatus,
  override val accelerator: String,
  val completedTitle: String = title,
  val failedTitle: String = title,
  val cancelledTitle: String = title,
  val progressTitle: ToolProgressTitle? = null,
  val completedIcon: ProgressPanelIcon = ProgressPanelIcon.CHECK,
  val items: List<ProgressPanelItem> = listOf(),
  val logMessages: List<LogMessage> = listOf(),
  val skill: Skill? = null,
  override val hideSenderLabel: Boolean = false,
  override val id: String = UUID.randomUUID().toString(),
) :
  ChatMessage(
    type = ChatMessageType.COLLAPSABLE_PROGRESS_PANEL,
    side = ChatSide.AGENT,
    accelerator = accelerator,
    hideSenderLabel = hideSenderLabel,
    id = id,
  ) {
  /** Whether this progress panel is actively running. */
  val inProgress: Boolean
    get() = status == ProgressPanelStatus.IN_PROGRESS

  private fun copy(
    title: String = this.title,
    status: ProgressPanelStatus = this.status,
    accelerator: String = this.accelerator,
    completedTitle: String = this.completedTitle,
    failedTitle: String = this.failedTitle,
    cancelledTitle: String = this.cancelledTitle,
    progressTitle: ToolProgressTitle? = this.progressTitle,
    completedIcon: ProgressPanelIcon = this.completedIcon,
    items: List<ProgressPanelItem> = this.items,
    logMessages: List<LogMessage> = this.logMessages,
    skill: Skill? = this.skill,
    hideSenderLabel: Boolean = this.hideSenderLabel,
    id: String = this.id,
  ): ChatMessageCollapsableProgressPanel =
    ChatMessageCollapsableProgressPanel(
      title = title,
      status = status,
      accelerator = accelerator,
      completedTitle = completedTitle,
      failedTitle = failedTitle,
      cancelledTitle = cancelledTitle,
      progressTitle = progressTitle,
      completedIcon = completedIcon,
      items = items,
      logMessages = logMessages,
      skill = skill,
      hideSenderLabel = hideSenderLabel,
      id = id,
    )

  /**
   * Returns a finalized copy of this panel in [terminalStatus] with its pre-declared terminal
   * title, or `this` if the panel is already finalized.
   */
  fun finalized(terminalStatus: ProgressPanelStatus): ChatMessageCollapsableProgressPanel {
    require(terminalStatus != ProgressPanelStatus.IN_PROGRESS) {
      "terminalStatus must be a terminal ProgressPanelStatus"
    }
    if (!inProgress) {
      return this
    }
    val terminalTitle =
      when (terminalStatus) {
        ProgressPanelStatus.COMPLETED -> completedTitle
        ProgressPanelStatus.FAILED -> failedTitle
        ProgressPanelStatus.CANCELLED -> cancelledTitle
        ProgressPanelStatus.IN_PROGRESS -> error("unreachable")
      }
    return copy(title = terminalTitle, status = terminalStatus)
  }

  /** Returns a copy of this panel updated with [event] and [accelerator]. */
  fun withProgress(
    event: ToolProgressEvent,
    accelerator: String = this.accelerator,
  ): ChatMessageCollapsableProgressPanel =
    copy(
      title = event.titleFor(),
      status = event.status,
      accelerator = accelerator,
      completedTitle = event.completedTitle,
      failedTitle = event.failedTitle,
      cancelledTitle = event.cancelledTitle,
      progressTitle = event.progressTitle,
      items =
        items +
          if (event.addItemTitle.isNotEmpty()) {
            listOf(
              ProgressPanelItem(
                title = event.addItemTitle,
                description = event.addItemDescription,
                progressStepTitle = event.progressStepTitle,
              )
            )
          } else {
            emptyList()
          },
      skill = event.skill ?: skill,
    )

  /** Returns a copy of this panel with [logMessage] appended. */
  fun withLogMessage(logMessage: LogMessage): ChatMessageCollapsableProgressPanel =
    copy(logMessages = logMessages + logMessage)

  override fun clone(): ChatMessageCollapsableProgressPanel =
    copy(items = items.toList(), logMessages = logMessages.toList())

  companion object {
    /** Creates a new [ChatMessageCollapsableProgressPanel] initialized from [event]. */
    fun fromToolProgress(
      event: ToolProgressEvent,
      accelerator: String,
      completedIcon: ProgressPanelIcon = ProgressPanelIcon.CHECK,
      hideSenderLabel: Boolean = false,
    ): ChatMessageCollapsableProgressPanel =
      ChatMessageCollapsableProgressPanel(
        title = event.titleFor(),
        status = event.status,
        accelerator = accelerator,
        completedTitle = event.completedTitle,
        failedTitle = event.failedTitle,
        cancelledTitle = event.cancelledTitle,
        progressTitle = event.progressTitle,
        completedIcon = completedIcon,
        items =
          if (event.addItemTitle.isNotEmpty()) {
            listOf(
              ProgressPanelItem(
                title = event.addItemTitle,
                description = event.addItemDescription,
                progressStepTitle = event.progressStepTitle,
              )
            )
          } else {
            emptyList()
          },
        skill = event.skill,
        hideSenderLabel = hideSenderLabel,
      )
  }
}

/** Chat message for showcasing a thought process. */
class ChatMessageThinking(
  val content: String,
  val inProgress: Boolean,
  override val side: ChatSide = ChatSide.AGENT,
  override val hideSenderLabel: Boolean = false,
  override val accelerator: String = "",
) :
  ChatMessage(
    type = ChatMessageType.THINKING,
    side = side,
    hideSenderLabel = hideSenderLabel,
    disableBubbleShape = true,
    accelerator = accelerator,
  ) {
  override fun clone(): ChatMessageThinking {
    return ChatMessageThinking(
      content = content,
      inProgress = inProgress,
      side = side,
      hideSenderLabel = hideSenderLabel,
      accelerator = accelerator,
    )
  }
}

fun convertToLitertMessage(chatMessage: ChatMessage): Message? {
  if (chatMessage is ChatMessageText) {
    return when (chatMessage.side) {
      ChatSide.USER -> Message.user(chatMessage.content)
      ChatSide.AGENT -> Message.model(chatMessage.content)
      ChatSide.SYSTEM -> null
    }
  } else if (chatMessage is ChatMessageFile) {
    return when (chatMessage.side) {
      ChatSide.USER -> Message.user(formatAttachedFilePrompt(chatMessage.name, chatMessage.content))
      ChatSide.AGENT -> Message.model(chatMessage.content)
      ChatSide.SYSTEM -> null
    }
  }
  return null
}
