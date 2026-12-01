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

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.ai.edge.gallery.skills.SlashSkillMatcher
import com.google.ai.edge.gallery.ui.common.BufferedFadingMarkdownText
import com.google.ai.edge.gallery.ui.common.MarkdownText
import com.google.ai.edge.gallery.ui.common.markdownBodyTextStyle
import com.google.ai.edge.gallery.ui.common.tts.MessageBodyTtsView
import com.google.ai.edge.gallery.ui.common.tts.TtsPlaybackController

/** Composable function to display the text content of a ChatMessageText. */
@Composable
fun MessageBodyText(
  message: ChatMessageText,
  inProgress: Boolean,
  horizontalPadding: Dp = 12.dp,
  onCopyClicked: (String) -> Unit = {},
  ttsController: TtsPlaybackController? = null,
  recognizedSkillNames: Set<String> = emptySet(),
) {
  if (message.side == ChatSide.USER) {
    val recognizedRanges =
      remember(message.content, recognizedSkillNames) {
        if (recognizedSkillNames.isEmpty()) {
          emptyList()
        } else {
          SlashSkillMatcher.recognizedTokenRanges(
            input = message.content,
            skillNames = recognizedSkillNames,
          )
        }
      }
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val bodyTextStyle = markdownBodyTextStyle(textColor = Color.White)
    val pillFillColor = MaterialTheme.colorScheme.primaryContainer
    val pillTextColor = MaterialTheme.colorScheme.onPrimaryContainer
    val pillBorderColor = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.45f)
    val markdownContent =
      remember(
        message.content,
        recognizedRanges,
        bodyTextStyle,
        pillTextColor,
        pillFillColor,
        pillBorderColor,
        density,
      ) {
        buildSlashSkillMarkdownContent(
          text = message.content,
          recognizedRanges = recognizedRanges,
          textMeasurer = textMeasurer,
          bodyTextStyle = bodyTextStyle,
          pillTextColor = pillTextColor,
          pillFillColor = pillFillColor,
          pillBorderColor = pillBorderColor,
          density = density,
        )
      }
    LongPressCopyContainer(copyText = message.content, onCopyClicked = onCopyClicked) {
      MarkdownText(
        text = markdownContent.markdownText,
        modifier = Modifier.padding(vertical = 12.dp).padding(horizontal = horizontalPadding),
        textColor = Color.White,
        linkColor = Color.White,
        inlineTokens = markdownContent.inlineTokens,
      )
    }
  } else if (message.side == ChatSide.AGENT) {
    val activeMessageId = ttsController?.activeMessageId?.collectAsStateWithLifecycle()?.value
    val isActiveTtsMessage = ttsController?.isAvailable == true && activeMessageId == message.id

    if (ttsController != null && isActiveTtsMessage) {
      MessageBodyTtsView(
        content = message.content,
        controller = ttsController,
        modifier =
          Modifier.padding(vertical = 12.dp)
            .padding(horizontal = horizontalPadding)
            .testTag("model_response_text")
            .semantics(mergeDescendants = true) {
              // Only announce when message is complete.
              if (!inProgress) {
                liveRegion = LiveRegionMode.Polite
              }
            },
      )
    } else {
      if (message.isMarkdown) {
        BufferedFadingMarkdownText(
          text = message.content,
          inProgress = inProgress,
          modifier =
            Modifier.padding(vertical = 12.dp)
              .padding(horizontal = horizontalPadding)
              .testTag("model_response_text")
              .semantics {
                // Only announce when message is complete.
                if (!inProgress) {
                  liveRegion = LiveRegionMode.Polite
                }
              },
        )
      } else {
        SelectionContainer {
          Text(
            message.content,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier =
              Modifier.padding(vertical = 12.dp)
                .padding(horizontal = horizontalPadding)
                .testTag("model_response_text")
                .semantics {
                  // Only announce when message is complete.
                  if (!inProgress) {
                    liveRegion = LiveRegionMode.Polite
                  }
                },
          )
        }
      }
    }
  }
}
