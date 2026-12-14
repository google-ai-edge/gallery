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

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.sp
import com.google.ai.edge.gallery.ui.theme.customColors
import com.halilibo.richtext.commonmark.CommonMarkdownParseOptions
import com.halilibo.richtext.commonmark.Markdown
import com.halilibo.richtext.markdown.AstBlockNodeComposer
import com.halilibo.richtext.markdown.node.AstBlockNodeType
import com.halilibo.richtext.markdown.node.AstCode
import com.halilibo.richtext.markdown.node.AstEmphasis
import com.halilibo.richtext.markdown.node.AstFencedCodeBlock
import com.halilibo.richtext.markdown.node.AstHardLineBreak
import com.halilibo.richtext.markdown.node.AstHeading
import com.halilibo.richtext.markdown.node.AstHtmlBlock
import com.halilibo.richtext.markdown.node.AstHtmlInline
import com.halilibo.richtext.markdown.node.AstImage
import com.halilibo.richtext.markdown.node.AstIndentedCodeBlock
import com.halilibo.richtext.markdown.node.AstLink
import com.halilibo.richtext.markdown.node.AstLinkReferenceDefinition
import com.halilibo.richtext.markdown.node.AstNode
import com.halilibo.richtext.markdown.node.AstParagraph
import com.halilibo.richtext.markdown.node.AstSoftLineBreak
import com.halilibo.richtext.markdown.node.AstStrikethrough
import com.halilibo.richtext.markdown.node.AstStrongEmphasis
import com.halilibo.richtext.markdown.node.AstTableBody
import com.halilibo.richtext.markdown.node.AstTableCell
import com.halilibo.richtext.markdown.node.AstTableHeader
import com.halilibo.richtext.markdown.node.AstTableRoot
import com.halilibo.richtext.markdown.node.AstTableRow
import com.halilibo.richtext.markdown.node.AstText
import com.halilibo.richtext.ui.CodeBlock
import com.halilibo.richtext.ui.CodeBlockStyle
import com.halilibo.richtext.ui.Heading
import com.halilibo.richtext.ui.RichTextScope
import com.halilibo.richtext.ui.RichTextStyle
import com.halilibo.richtext.ui.Table
import com.halilibo.richtext.ui.material3.RichText
import com.halilibo.richtext.ui.string.InlineContent
import com.halilibo.richtext.ui.string.RichTextString
import com.halilibo.richtext.ui.string.RichTextString.Format
import com.halilibo.richtext.ui.string.RichTextStringStyle
import com.halilibo.richtext.ui.string.Text
import com.halilibo.richtext.ui.string.richTextString

/**
 * Inline composable replacement for a sentinel token embedded inside Markdown text passed to
 * [MarkdownText].
 */
data class MarkdownInlineToken(
  val literalText: String,
  val placeholderVerticalAlign: PlaceholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
  val initialSize: (Density.() -> IntSize)? = null,
  val content: @Composable (alternateText: String) -> Unit,
)

/** Shared body [TextStyle] used by [MarkdownText] and TTS paragraph rendering. */
@Composable
fun markdownBodyTextStyle(
  smallFontSize: Boolean = false,
  textColor: Color = MaterialTheme.colorScheme.onSurface,
): TextStyle {
  val fontSize =
    if (smallFontSize) MaterialTheme.typography.bodyMedium.fontSize
    else MaterialTheme.typography.bodyLarge.fontSize
  return TextStyle(
    fontSize = fontSize,
    lineHeight = fontSize * if (smallFontSize) 1.4f else 1.5f,
    color = textColor,
    letterSpacing = 0.2.sp,
  )
}

/**
 * Composable function to display Markdown-formatted text.
 *
 * Set [allowUrls] to false for untrusted text: links aren't clickable, images aren't loaded, and
 * HTML is shown as plain text.
 */
@Composable
fun MarkdownText(
  text: String,
  modifier: Modifier = Modifier,
  smallFontSize: Boolean = false,
  textColor: Color = MaterialTheme.colorScheme.onSurface,
  linkColor: Color = MaterialTheme.customColors.linkColor,
  inlineTokens: Map<String, MarkdownInlineToken> = emptyMap(),
  allowUrls: Boolean = true,
) {
  val astBlockNodeComposer =
    remember(inlineTokens, allowUrls) {
      markdownAstBlockNodeComposer(inlineTokens = inlineTokens, allowUrls = allowUrls)
    }
  val parseOptions =
    if (allowUrls) CommonMarkdownParseOptions.Default else NO_AUTOLINK_PARSE_OPTIONS
  CompositionLocalProvider {
    ProvideTextStyle(
      value = markdownBodyTextStyle(smallFontSize = smallFontSize, textColor = textColor)
    ) {
      RichText(
        modifier = modifier,
        style =
          RichTextStyle(
            codeBlockStyle =
              CodeBlockStyle(
                textStyle =
                  TextStyle(
                    fontSize = MaterialTheme.typography.bodySmall.fontSize,
                    fontFamily = FontFamily.Monospace,
                    lineHeight = MaterialTheme.typography.bodySmall.fontSize * 1.4f,
                  )
              ),
            stringStyle =
              RichTextStringStyle(linkStyle = TextLinkStyles(style = SpanStyle(color = linkColor))),
          ),
      ) {
        Markdown(
          content = text,
          markdownParseOptions = parseOptions,
          astBlockNodeComposer = astBlockNodeComposer,
        )
      }
    }
  }
}

private val NO_AUTOLINK_PARSE_OPTIONS = CommonMarkdownParseOptions(autolink = false)

private fun markdownAstBlockNodeComposer(
  inlineTokens: Map<String, MarkdownInlineToken>,
  allowUrls: Boolean,
): AstBlockNodeComposer? {
  if (allowUrls && inlineTokens.isEmpty()) {
    return null
  }
  return object : AstBlockNodeComposer {
    override fun predicate(astBlockNodeType: AstBlockNodeType): Boolean =
      astBlockNodeType is AstHeading ||
        astBlockNodeType == AstParagraph ||
        astBlockNodeType is AstIndentedCodeBlock ||
        astBlockNodeType is AstFencedCodeBlock ||
        astBlockNodeType == AstTableRoot ||
        (!allowUrls && astBlockNodeType is AstHtmlBlock)

    @Composable
    override fun RichTextScope.Compose(
      astNode: AstNode,
      visitChildren: @Composable (AstNode) -> Unit,
    ) {
      when (val type = astNode.type) {
        is AstHeading -> {
          Heading(level = type.level) {
            Text(
              text =
                remember(astNode, inlineTokens, allowUrls) {
                  buildRichText(astNode, inlineTokens, allowUrls)
                },
              modifier = Modifier.semantics { heading() },
            )
          }
        }
        AstParagraph -> {
          Text(
            text =
              remember(astNode, inlineTokens, allowUrls) {
                buildRichText(astNode, inlineTokens, allowUrls)
              }
          )
        }
        is AstIndentedCodeBlock -> {
          CodeBlock(text = restoreInlineTokenLiterals(type.literal, inlineTokens).trim())
        }
        is AstFencedCodeBlock -> {
          CodeBlock(text = restoreInlineTokenLiterals(type.literal, inlineTokens).trim())
        }
        AstTableRoot -> {
          RenderTable(node = astNode, inlineTokens = inlineTokens, allowUrls = allowUrls)
        }
        is AstHtmlBlock -> {
          Text(
            text =
              remember(astNode, inlineTokens) {
                richTextString {
                  append(restoreInlineTokenLiterals(type.literal, inlineTokens).trimEnd())
                }
              }
          )
        }
        else -> visitChildren(astNode)
      }
    }
  }
}

private fun astChildrenSequence(node: AstNode): Sequence<AstNode> =
  generateSequence(node.links.firstChild) { it.links.next }

@Composable
private fun RichTextScope.RenderTable(
  node: AstNode,
  inlineTokens: Map<String, MarkdownInlineToken>,
  allowUrls: Boolean,
) {
  val headerRow =
    astChildrenSequence(node)
      .firstOrNull { it.type == AstTableHeader }
      ?.let { header -> astChildrenSequence(header).firstOrNull { it.type == AstTableRow } }
  val bodyRows =
    astChildrenSequence(node)
      .firstOrNull { it.type == AstTableBody }
      ?.let { body -> astChildrenSequence(body).filter { it.type == AstTableRow }.toList() }
      .orEmpty()

  Table(
    headerRow =
      headerRow?.let { row ->
        {
          for (cellNode in astChildrenSequence(row)) {
            if (cellNode.type is AstTableCell) {
              cell {
                Text(
                  text =
                    remember(cellNode, inlineTokens, allowUrls) {
                      buildRichText(cellNode, inlineTokens, allowUrls)
                    }
                )
              }
            }
          }
        }
      },
    bodyRows = {
      for (rowNode in bodyRows) {
        row {
          for (cellNode in astChildrenSequence(rowNode)) {
            if (cellNode.type is AstTableCell) {
              cell {
                Text(
                  text =
                    remember(cellNode, inlineTokens, allowUrls) {
                      buildRichText(cellNode, inlineTokens, allowUrls)
                    }
                )
              }
            }
          }
        }
      }
    },
  )
}

private fun buildRichText(
  root: AstNode,
  inlineTokens: Map<String, MarkdownInlineToken>,
  allowUrls: Boolean,
): RichTextString = richTextString {
  appendInlineChildren(
    node = root,
    builder = this,
    inlineTokens = inlineTokens,
    allowUrls = allowUrls,
  )
}

private fun appendInlineChildren(
  node: AstNode,
  builder: RichTextString.Builder,
  inlineTokens: Map<String, MarkdownInlineToken>,
  allowUrls: Boolean,
) {
  var child = node.links.firstChild
  while (child != null) {
    appendInlineNode(
      node = child,
      builder = builder,
      inlineTokens = inlineTokens,
      allowUrls = allowUrls,
    )
    child = child.links.next
  }
}

private fun appendInlineNode(
  node: AstNode,
  builder: RichTextString.Builder,
  inlineTokens: Map<String, MarkdownInlineToken>,
  allowUrls: Boolean,
) {
  when (val type = node.type) {
    is AstCode -> {
      val index = builder.pushFormat(Format.Code)
      builder.append(restoreInlineTokenLiterals(type.literal, inlineTokens))
      builder.pop(index)
    }
    is AstEmphasis -> {
      val index = builder.pushFormat(Format.Italic)
      appendInlineChildren(
        node = node,
        builder = builder,
        inlineTokens = inlineTokens,
        allowUrls = allowUrls,
      )
      builder.pop(index)
    }
    is AstStrongEmphasis -> {
      val index = builder.pushFormat(Format.Bold)
      appendInlineChildren(
        node = node,
        builder = builder,
        inlineTokens = inlineTokens,
        allowUrls = allowUrls,
      )
      builder.pop(index)
    }
    is AstStrikethrough -> {
      val index = builder.pushFormat(Format.Strikethrough)
      appendInlineChildren(
        node = node,
        builder = builder,
        inlineTokens = inlineTokens,
        allowUrls = allowUrls,
      )
      builder.pop(index)
    }
    is AstLink -> {
      if (!allowUrls) {
        appendInlineChildren(
          node = node,
          builder = builder,
          inlineTokens = inlineTokens,
          allowUrls = false,
        )
      } else {
        val index =
          builder.pushFormat(
            Format.Link(destination = restoreInlineTokenLiterals(type.destination, inlineTokens))
          )
        appendInlineChildren(
          node = node,
          builder = builder,
          inlineTokens = inlineTokens,
          allowUrls = true,
        )
        builder.pop(index)
      }
    }
    is AstLinkReferenceDefinition -> {
      val label = restoreInlineTokenLiterals(type.label, inlineTokens)
      if (!allowUrls) {
        builder.append(label)
      } else {
        val index =
          builder.pushFormat(
            Format.Link(destination = restoreInlineTokenLiterals(type.destination, inlineTokens))
          )
        builder.append(label)
        builder.pop(index)
      }
    }
    is AstSoftLineBreak -> builder.append(" ")
    is AstHardLineBreak -> builder.append("\n")
    is AstHtmlInline -> builder.append(restoreInlineTokenLiterals(type.literal, inlineTokens))
    is AstText ->
      appendTextWithInlineTokens(
        text = type.literal,
        builder = builder,
        inlineTokens = inlineTokens,
      )
    is AstImage -> {
      if (node.links.firstChild != null) {
        appendInlineChildren(
          node = node,
          builder = builder,
          inlineTokens = inlineTokens,
          allowUrls = allowUrls,
        )
      } else {
        val altText = restoreInlineTokenLiterals(type.title, inlineTokens)
        if (altText.isNotEmpty()) {
          builder.append(altText)
        }
      }
    }
    else ->
      appendInlineChildren(
        node = node,
        builder = builder,
        inlineTokens = inlineTokens,
        allowUrls = allowUrls,
      )
  }
}

private fun findNextInlineTokenMatch(
  text: String,
  startIndex: Int,
  inlineTokens: Map<String, MarkdownInlineToken>,
): Pair<Int, String>? {
  var bestIndex = Int.MAX_VALUE
  var bestKey: String? = null
  for (key in inlineTokens.keys) {
    if (key.isEmpty()) {
      continue
    }
    val found = text.indexOf(key, startIndex = startIndex)
    if (found >= 0 && found < bestIndex) {
      bestIndex = found
      bestKey = key
    }
  }
  return bestKey?.let { bestIndex to it }
}

private fun appendTextWithInlineTokens(
  text: String,
  builder: RichTextString.Builder,
  inlineTokens: Map<String, MarkdownInlineToken>,
) {
  var cursor = 0
  while (cursor < text.length) {
    val match = findNextInlineTokenMatch(text, startIndex = cursor, inlineTokens = inlineTokens)
    if (match == null) {
      builder.append(text.substring(cursor))
      return
    }
    val (matchIndex, sentinel) = match
    if (matchIndex > cursor) {
      builder.append(text.substring(cursor, matchIndex))
    }
    val token = inlineTokens.getValue(sentinel)
    builder.appendInlineContent(
      alternateText = token.literalText,
      content =
        InlineContent(
          initialSize = token.initialSize,
          placeholderVerticalAlign = token.placeholderVerticalAlign,
        ) { alternateText ->
          token.content(alternateText)
        },
    )
    cursor = matchIndex + sentinel.length
  }
}

private fun restoreInlineTokenLiterals(
  text: String,
  inlineTokens: Map<String, MarkdownInlineToken>,
): String {
  if (inlineTokens.isEmpty() || findNextInlineTokenMatch(text, 0, inlineTokens) == null) {
    return text
  }
  return buildString(text.length) {
    var cursor = 0
    while (cursor < text.length) {
      val match = findNextInlineTokenMatch(text, startIndex = cursor, inlineTokens = inlineTokens)
      if (match == null) {
        append(text, cursor, text.length)
        break
      }
      val (matchIndex, sentinel) = match
      append(text, cursor, matchIndex)
      append(inlineTokens.getValue(sentinel).literalText)
      cursor = matchIndex + sentinel.length
    }
  }
}

// @Preview(showBackground = true)
// @Composable
// fun MarkdownTextPreview() {
//   GalleryTheme {
//     MarkdownText(text = "*Hello World*\n**Good morning!!**")
//   }
// }
