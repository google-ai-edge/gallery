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

package com.google.ai.edge.gallery.customtasks.decisionlab

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.google.ai.edge.gallery.ui.common.rememberClampedTooltipPositionProvider
import kotlinx.coroutines.launch

/**
 * Mobile-native sliding pill switcher: a full-width, fully rounded track with a
 * `secondaryContainer` thumb that slides to the selected item. Default: 48dp track, 4dp inset,
 * `labelLarge` (Decision Lab tabs). [compact]: 32dp track, 2dp inset, `labelMedium` (Dino control
 * deck); touch targets come from Compose's minimum touch-target hit testing. Items with a
 * [disabledReasons] entry are shown disabled and explain why in a plain tooltip when tapped.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DecisionLabPillSwitcher(
  labels: List<String>,
  selectedIndex: Int,
  onSelect: (Int) -> Unit,
  modifier: Modifier = Modifier,
  testTags: List<String> = emptyList(),
  compact: Boolean = false,
  trackColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
  disabledReasons: List<String?> = emptyList(),
) {
  val trackHeight = if (compact) 32.dp else 48.dp
  val inset = if (compact) 2.dp else 4.dp
  BoxWithConstraints(
    modifier =
      modifier
        .fillMaxWidth()
        .height(trackHeight)
        .clip(CircleShape)
        .background(trackColor)
        .padding(inset)
  ) {
    val count = labels.size.coerceAtLeast(1)
    val itemWidth = maxWidth / count
    val thumbOffset by
      animateDpAsState(
        targetValue = itemWidth * selectedIndex.coerceIn(0, count - 1),
        label = "pillSwitcherThumb",
      )
    Box(
      modifier =
        Modifier.offset { IntOffset(thumbOffset.roundToPx(), 0) }
          .width(itemWidth)
          .fillMaxHeight()
          .clip(CircleShape)
          .background(MaterialTheme.colorScheme.secondaryContainer)
    )
    Row(modifier = Modifier.fillMaxSize().selectableGroup()) {
      labels.forEachIndexed { index, label ->
        val selected = index == selectedIndex
        val reason = disabledReasons.getOrNull(index)
        val textColor =
          when {
            reason != null -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            selected -> MaterialTheme.colorScheme.onSecondaryContainer
            else -> MaterialTheme.colorScheme.onSurfaceVariant
          }
        val itemModifier =
          Modifier.weight(1f)
            .fillMaxHeight()
            .then(testTags.getOrNull(index)?.let { Modifier.testTag(it) } ?: Modifier)
        val content: @Composable () -> Unit = {
          Text(
            text = label,
            style =
              if (compact) MaterialTheme.typography.labelMedium
              else MaterialTheme.typography.labelLarge,
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp),
          )
        }
        if (reason == null) {
          Box(
            modifier =
              itemModifier
                .clip(CircleShape)
                .selectable(selected = selected, role = Role.Tab, onClick = { onSelect(index) }),
            contentAlignment = Alignment.Center,
          ) {
            content()
          }
        } else {
          val tooltipState = rememberTooltipState()
          val scope = rememberCoroutineScope()
          Box(modifier = itemModifier, contentAlignment = Alignment.Center) {
            TooltipBox(
              positionProvider = rememberClampedTooltipPositionProvider(),
              tooltip = {
                PlainTooltip(modifier = Modifier.widthIn(max = 260.dp)) { Text(reason) }
              },
              state = tooltipState,
              enableUserInput = false,
            ) {
              Box(
                modifier =
                  Modifier.fillMaxSize()
                    .clip(CircleShape)
                    .clickable(role = Role.Tab) { scope.launch { tooltipState.show() } }
                    .semantics {
                      contentDescription = "$label. $reason"
                      disabled()
                    },
                contentAlignment = Alignment.Center,
              ) {
                content()
              }
            }
          }
        }
      }
    }
  }
}
