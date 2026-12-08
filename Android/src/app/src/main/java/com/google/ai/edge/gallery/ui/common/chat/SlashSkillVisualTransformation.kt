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

package com.google.ai.edge.gallery.ui.common.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.insert
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.google.ai.edge.gallery.skills.SlashSkillMatcher
import com.google.ai.edge.gallery.ui.common.MarkdownInlineToken

private val PILL_HORIZONTAL_OUTSET_DP = 4.dp
private val PILL_OUTER_GAP_DP = 1.dp
private val PILL_VERTICAL_PADDING_DP = 1.dp
private val PILL_VERTICAL_INSET_DP = 0.dp
private val PILL_CORNER_RADIUS_DP = 7.dp
private val PILL_BORDER_WIDTH_DP = 1.dp
private const val SKILL_SENTINEL_PREFIX = '\uE000'
private const val SKILL_SENTINEL_SUFFIX = '\uE001'
private const val SKILL_SENTINEL_DIGIT_BASE = 0xE010
private const val WORD_JOINER = "\u2060"
private const val ZERO_WIDTH_SPACE = "\u200B"

internal data class SlashSkillMarkdownContent(
  val markdownText: String,
  val inlineTokens: Map<String, MarkdownInlineToken>,
)

private data class MarkerInsertion(val offset: Int, val marker: String)

private data class NonBreakingSkillTransform(
  val insertions: List<MarkerInsertion>,
  val transformedRanges: List<IntRange>,
)

/**
 * Computes visual `\u200B` (break before whitespace-preceded `/`) and `\u2060` (word joiner after
 * `/` and around internal punctuation) insertions and mapped inclusive token ranges so recognized
 * `/<skill-name>` tokens stay intact as one visual block without mutating underlying text state.
 */
private fun computeNonBreakingSkillTransform(
  input: String,
  ranges: List<IntRange>,
): NonBreakingSkillTransform {
  val insertions = mutableListOf<MarkerInsertion>()
  val transformedRanges = ArrayList<IntRange>(ranges.size)
  var lastRangeEnd = -1
  var lastJoinerOffset = -1
  var delta = 0

  for (range in ranges) {
    if (
      range.first <= lastRangeEnd ||
        range.first < 0 ||
        range.last >= input.length ||
        range.first > range.last
    ) {
      continue
    }
    // Insert a zero-width break opportunity before whitespace-preceded `/` so SkParagraph does not
    // glue the preceding word and leading `/` together when wrapping lines.
    if (
      range.first > 0 && input[range.first - 1].isWhitespace() && input[range.first - 1] != '\n'
    ) {
      insertions.add(MarkerInsertion(offset = range.first, marker = ZERO_WIDTH_SPACE))
      delta++
    }
    val startDelta = delta
    for (i in range) {
      if (!input[i].isLetterOrDigit()) {
        if (i > range.first && lastJoinerOffset != i) {
          insertions.add(MarkerInsertion(offset = i, marker = WORD_JOINER))
          lastJoinerOffset = i
          delta++
        }
        if (i < range.last) {
          insertions.add(MarkerInsertion(offset = i + 1, marker = WORD_JOINER))
          lastJoinerOffset = i + 1
          delta++
        }
      }
    }
    transformedRanges.add((range.first + startDelta)..(range.last + delta))
    lastRangeEnd = range.last
  }

  return NonBreakingSkillTransform(insertions = insertions, transformedRanges = transformedRanges)
}

private fun applyNonBreakingInsertions(input: String, insertions: List<MarkerInsertion>): String {
  if (insertions.isEmpty()) {
    return input
  }
  // NOMUTANTS(AOR): Initial StringBuilder capacity hint only; output string is unchanged.
  return buildString(input.length + insertions.size) {
    var cursor = 0
    for ((offset, marker) in insertions) {
      append(input, cursor, offset)
      append(marker)
      cursor = offset
    }
    append(input, cursor, input.length)
  }
}

/**
 * [OutputTransformation] that styles recognized `/<skill-name>` tokens in the chat input box while
 * inserting invisible break/joiner markers visually so tokens stay on one line without mutating
 * underlying text state. Rounded pill backgrounds are drawn separately behind the text via
 * [drawSlashSkillPills].
 */
data class SlashSkillOutputTransformation(
  private val skillNames: Set<String>,
  private val pillTextColor: Color,
) : OutputTransformation {

  override fun TextFieldBuffer.transformOutput() {
    val rawText = asCharSequence().toString()
    val ranges = SlashSkillMatcher.recognizedTokenRanges(input = rawText, skillNames = skillNames)
    if (ranges.isEmpty()) {
      return
    }
    val transform = computeNonBreakingSkillTransform(input = rawText, ranges = ranges)
    for ((offset, marker) in transform.insertions.asReversed()) {
      insert(offset, marker)
    }
    val tokenStyle = SpanStyle(color = pillTextColor, fontWeight = FontWeight.Medium)
    for (range in transform.transformedRanges) {
      addStyle(spanStyle = tokenStyle, start = range.first, end = range.last + 1)
    }
  }
}

/**
 * Shields recognized `/<skill-name>` tokens in [text] behind unique Private Use Area sentinels and
 * builds matching [MarkdownInlineToken] pill specs so Markdown formatting is preserved without
 * splitting skill tokens inside inline or block syntax.
 */
internal fun buildSlashSkillMarkdownContent(
  text: String,
  recognizedRanges: List<IntRange>,
  textMeasurer: TextMeasurer,
  bodyTextStyle: TextStyle,
  pillTextColor: Color,
  pillFillColor: Color,
  pillBorderColor: Color,
  density: Density,
): SlashSkillMarkdownContent {
  if (recognizedRanges.isEmpty()) {
    return SlashSkillMarkdownContent(markdownText = text, inlineTokens = emptyMap())
  }

  val pillLabelStyle =
    bodyTextStyle.copy(
      color = pillTextColor,
      fontWeight = FontWeight.Medium,
      lineHeight = bodyTextStyle.fontSize,
    )
  val pillShape = RoundedCornerShape(PILL_CORNER_RADIUS_DP)
  val horizontalExtraPx =
    with(density) { ((PILL_OUTER_GAP_DP + PILL_HORIZONTAL_OUTSET_DP) * 2).roundToPx() }
  val verticalExtraPx = with(density) { (PILL_VERTICAL_PADDING_DP * 2).roundToPx() }

  val tokens = linkedMapOf<String, MarkdownInlineToken>()
  val markdownBuilder = StringBuilder(text.length)
  val sizeCache = mutableMapOf<String, IntSize>()
  var cursor = 0
  var sentinelCounter = 0

  for (range in recognizedRanges) {
    if (
      range.first < cursor ||
        range.first < 0 ||
        range.last >= text.length ||
        range.first > range.last
    ) {
      continue
    }
    var sentinel = encodeSkillSentinel(sentinelCounter++)
    while (sentinel in text || sentinel in tokens) {
      sentinel = encodeSkillSentinel(sentinelCounter++)
    }

    val literalToken = text.substring(range.first, range.last + 1)
    val measuredSize =
      sizeCache.getOrPut(literalToken) {
        val layout =
          textMeasurer.measure(
            text = literalToken,
            style = pillLabelStyle,
            maxLines = 1,
            softWrap = false,
          )
        IntSize(
          width = layout.size.width + horizontalExtraPx,
          height = layout.size.height + verticalExtraPx,
        )
      }

    markdownBuilder.append(text, cursor, range.first)
    markdownBuilder.append(sentinel)
    tokens[sentinel] =
      MarkdownInlineToken(literalText = literalToken, initialSize = { measuredSize }) {
        alternateText ->
        Box(
          modifier =
            Modifier.padding(horizontal = PILL_OUTER_GAP_DP)
              .clip(pillShape)
              .background(pillFillColor, pillShape)
              .border(PILL_BORDER_WIDTH_DP, pillBorderColor, pillShape)
              .padding(horizontal = PILL_HORIZONTAL_OUTSET_DP, vertical = PILL_VERTICAL_PADDING_DP)
              .clearAndSetSemantics {},
          contentAlignment = Alignment.Center,
        ) {
          Text(text = alternateText, style = pillLabelStyle, maxLines = 1, softWrap = false)
        }
      }
    cursor = range.last + 1
  }

  if (tokens.isEmpty()) {
    return SlashSkillMarkdownContent(markdownText = text, inlineTokens = emptyMap())
  }
  markdownBuilder.append(text, cursor, text.length)
  return SlashSkillMarkdownContent(markdownText = markdownBuilder.toString(), inlineTokens = tokens)
}

private fun encodeSkillSentinel(index: Int): String = buildString {
  append(SKILL_SENTINEL_PREFIX)
  var value = index
  do {
    append((SKILL_SENTINEL_DIGIT_BASE + (value and 0xF)).toChar())
    value = value ushr 4
  } while (value > 0)
  append(SKILL_SENTINEL_SUFFIX)
}

/**
 * Draws wider rounded pill backgrounds (and an optional rounded outline) behind precomputed
 * [recognizedRanges] in [layout], shifted by [verticalScrollOffsetPx] and clipped vertically to the
 * viewport height.
 */
internal fun DrawScope.drawSlashSkillPills(
  layout: TextLayoutResult,
  input: String,
  recognizedRanges: List<IntRange>,
  pillFillColor: Color,
  pillBorderColor: Color? = null,
  verticalScrollOffsetPx: Float = 0f,
) {
  if (recognizedRanges.isEmpty() || size.width <= 0f || size.height <= 0f) {
    return
  }
  val layoutText = layout.layoutInput.text.text
  val rangesToDraw =
    if (layoutText == input) {
      recognizedRanges
    } else {
      val transform = computeNonBreakingSkillTransform(input = input, ranges = recognizedRanges)
      if (layoutText != applyNonBreakingInsertions(input, transform.insertions)) {
        return
      }
      transform.transformedRanges
    }

  val horizontalOutsetPx = PILL_HORIZONTAL_OUTSET_DP.toPx()
  val verticalInsetPx = PILL_VERTICAL_INSET_DP.toPx()
  val cornerRadiusPx = PILL_CORNER_RADIUS_DP.toPx()
  val cornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx)
  val strokeWidthPx = if (pillBorderColor != null) PILL_BORDER_WIDTH_DP.toPx() else 0f
  val halfStrokePx = strokeWidthPx / 2f
  val strokeCornerRadiusPx = (cornerRadiusPx - halfStrokePx).coerceAtLeast(0f)
  val strokeCornerRadius = CornerRadius(strokeCornerRadiusPx, strokeCornerRadiusPx)
  val textLength = layout.layoutInput.text.length

  clipRect(
    left = -horizontalOutsetPx,
    top = 0f,
    right = size.width + horizontalOutsetPx,
    bottom = size.height,
  ) {
    for (range in rangesToDraw) {
      if (range.first < 0 || range.last >= textLength || range.first > range.last) {
        continue
      }
      val startLine = layout.getLineForOffset(range.first)
      val endLine = layout.getLineForOffset(range.last)
      for (line in startLine..endLine) {
        val lineStart = maxOf(range.first, layout.getLineStart(line))
        val lineVisibleEnd = layout.getLineEnd(line, visibleEnd = true) - 1
        val lineEnd = minOf(range.last, lineVisibleEnd)
        if (lineStart > lineEnd) {
          continue
        }
        val top = layout.getLineTop(line) + verticalInsetPx - verticalScrollOffsetPx
        val bottom = layout.getLineBottom(line) - verticalInsetPx - verticalScrollOffsetPx
        if (bottom <= 0f || top >= size.height) {
          continue
        }
        val startBox = layout.getBoundingBox(lineStart)
        val endBox = layout.getBoundingBox(lineEnd)
        val left = minOf(startBox.left, endBox.left) - horizontalOutsetPx
        val right = maxOf(startBox.right, endBox.right) + horizontalOutsetPx
        val width = right - left
        val height = bottom - top
        if (width > 0f && height > 0f) {
          drawRoundRect(
            color = pillFillColor,
            topLeft = Offset(left, top),
            size = Size(width, height),
            cornerRadius = cornerRadius,
          )
          if (pillBorderColor != null && width > strokeWidthPx && height > strokeWidthPx) {
            drawRoundRect(
              color = pillBorderColor,
              topLeft = Offset(left + halfStrokePx, top + halfStrokePx),
              size = Size(width - strokeWidthPx, height - strokeWidthPx),
              cornerRadius = strokeCornerRadius,
              style = Stroke(width = strokeWidthPx),
            )
          }
        }
      }
    }
  }
}
