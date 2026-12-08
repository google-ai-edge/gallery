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

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.Replay
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.ui.common.InfoTooltipIconButton
import com.google.ai.edge.gallery.ui.common.rememberClampedTooltipPositionProvider
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** One round action button on the handheld body. */
internal data class DinoRoundAction(
  val label: String,
  val icon: ImageVector,
  val testTag: String,
  /** Tap action; for hold buttons, also the accessibility toggle. */
  val onClick: () -> Unit,
  /** When set, the button is press-and-hold (press / release), e.g. Jump / Duck / Sprint. */
  val onPress: (() -> Unit)? = null,
  val onRelease: (() -> Unit)? = null,
  val isActive: Boolean = false,
)

/** One option of a segmented pill or chip group on the handheld body. */
internal data class DinoPillOption(
  val label: String,
  val selected: Boolean,
  val onSelect: () -> Unit,
  val enabled: Boolean = true,
  /** Shown as a plain tooltip when a disabled option is tapped. */
  val disabledReason: String? = null,
  val testTag: String,
  /** Optional smaller suffix (e.g. "768×192"), shown only when it fits. */
  val suffix: String? = null,
)

/**
 * Handheld body (`surfaceContainer` with a `surfaceContainerHigh` inner stroke and DMG-style
 * asymmetric bottom-right corner). Contains the title row ("AI Dino Run" + game mode switcher), the
 * model input row (label + info + filter chips), an inner `surfaceContainerHigh` container grouping
 * Play / Reset, the screen bezel, the hint, and the round action buttons, plus a decorative speaker
 * grille at the bottom-right.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun DinoHandheldBody(
  isLedActive: Boolean,
  isRunning: Boolean,
  hasStarted: Boolean,
  onTogglePause: () -> Unit,
  onReset: () -> Unit,
  screenHint: String,
  modeOptions: List<DinoPillOption>,
  inputOptions: List<DinoPillOption>,
  actions: List<DinoRoundAction>,
  modifier: Modifier = Modifier,
  screen: @Composable () -> Unit,
) {
  Surface(
    shape =
      RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomEnd = 48.dp, bottomStart = 16.dp),
    color = MaterialTheme.colorScheme.surfaceContainer,
    border = BorderStroke(6.dp, MaterialTheme.colorScheme.surfaceContainerHigh),
    modifier = modifier.fillMaxWidth().testTag("dino_handheld_body"),
  ) {
    Column(
      // 6dp of each side sits under the inner stroke.
      modifier =
        Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 10.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      // Title row: "AI Dino Run" (left) and the Game mode switcher hugging its labels (right).
      Row(
        modifier = Modifier.fillMaxWidth().padding(start = 4.dp).testTag("dino_handheld_title"),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = stringResource(R.string.decision_lab_tab_dino_run),
          style = MaterialTheme.typography.titleMedium,
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          modifier = Modifier.weight(1f),
        )
        val modeCd = stringResource(R.string.dino_game_mode_caption)
        DecisionLabPillSwitcher(
          labels = modeOptions.map { it.label },
          selectedIndex = modeOptions.indexOfFirst { it.selected }.coerceAtLeast(0),
          onSelect = { index -> modeOptions[index].onSelect() },
          modifier =
            Modifier.width(dinoHugSwitcherWidth(modeOptions.map { it.label })).semantics {
              contentDescription = modeCd
            },
          testTags = modeOptions.map { it.testTag },
          compact = true,
          // Two tones off the surfaceContainer body in both themes.
          trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
          disabledReasons = modeOptions.map { if (it.enabled) null else it.disabledReason },
        )
      }

      // Model input row on the body color: label + info, then single-select filter chips.
      DinoModelInputRow(options = inputOptions)

      // Game area: Play / Reset, the screen, the hint and the action buttons in one container.
      Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().testTag("dino_handheld_control_deck"),
      ) {
        Column(
          modifier = Modifier.fillMaxWidth().padding(8.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              val showPause = hasStarted && isRunning
              val stripColors =
                ButtonDefaults.filledTonalButtonColors(
                  containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                  contentColor = MaterialTheme.colorScheme.onSurface,
                )
              DinoXsTonalButton(
                icon = if (showPause) Icons.Outlined.Pause else Icons.Filled.PlayArrow,
                label =
                  stringResource(
                    if (showPause) R.string.dino_game_pause else R.string.dino_game_play
                  ),
                onClick = onTogglePause,
                testTag = "dino_handheld_pause",
                colors = stripColors,
              )
              DinoXsTonalButton(
                icon = Icons.Outlined.Replay,
                label = stringResource(R.string.dino_game_reset),
                onClick = onReset,
                testTag = "dino_handheld_reset",
                colors = stripColors,
              )
            }
          }

          DinoScreenBezel(isLedActive = isLedActive, screen = screen)

          Text(
            text = screenHint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
          )

          // Round action buttons, centered.
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(28.dp, Alignment.CenterHorizontally),
          ) {
            for (action in actions) {
              DinoRoundButton(action)
            }
          }
        }
      }

      // Decorative speaker grille (slanted slots) near the rounded bottom-right corner.
      Row(
        modifier = Modifier.align(Alignment.End).padding(end = 12.dp).clearAndSetSemantics {},
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        repeat(4) {
          Box(
            modifier =
              Modifier.rotate(-30f)
                .width(2.5.dp)
                .height(14.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.18f))
          )
        }
      }
    }
  }
}

/** Width of a compact pill switcher that hugs its [labels] (widest label sets every segment). */
@Composable
private fun dinoHugSwitcherWidth(labels: List<String>): Dp {
  val measurer = rememberTextMeasurer()
  val style = MaterialTheme.typography.labelMedium
  val density = LocalDensity.current
  val widest =
    labels.maxOfOrNull { measurer.measure(it, style = style, maxLines = 1).size.width } ?: 0
  // Per segment: label + 2 x 12dp padding; plus the 2dp track inset on both sides.
  return with(density) { (widest.toDp() + 24.dp) * labels.size.coerceAtLeast(1) + 4.dp }
}

/**
 * "Model input" label + info, then single-select filter chips ("Text", "Vision 768×192"). The
 * smaller "768×192" suffix is dropped when the row is too narrow; it is also in the info tooltip.
 */
@Composable
private fun DinoModelInputRow(options: List<DinoPillOption>) {
  val measurer = rememberTextMeasurer()
  val density = LocalDensity.current
  val labelStyle = MaterialTheme.typography.labelLarge
  val captionStyle = MaterialTheme.typography.labelMedium
  val caption = stringResource(R.string.dino_game_input_caption)
  BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
    // Room needed with suffixes: caption + info (~32dp) + chips (16dp padding, 26dp check when
    // selected, 8dp gaps).
    val needed =
      with(density) {
        val captionW = measurer.measure(caption, style = captionStyle).size.width.toDp()
        val chipsW = options.sumOf { option ->
          val text = option.suffix?.let { "${option.label} $it" } ?: option.label
          val w = measurer.measure(text, style = labelStyle).size.width.toDp()
          (w + 16.dp + if (option.selected) 26.dp else 0.dp).value.toDouble()
        }
        captionW + 32.dp + 8.dp + chipsW.dp + 8.dp * options.size
      }
    val showSuffix = needed <= maxWidth
    Row(
      modifier = Modifier.fillMaxWidth().padding(start = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(
            text = caption,
            style = captionStyle,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
          )
          val inputInfo = stringResource(R.string.dino_game_input_info)
          InfoTooltipIconButton(
            tooltipText = inputInfo,
            contentDescription = inputInfo,
            iconSize = 18.dp,
          )
        }
      }
      Spacer(modifier = Modifier.weight(1f))
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (option in options) {
          DinoInputChip(option, showSuffix)
        }
      }
    }
  }
}

/** One single-select filter chip (`secondaryContainer` + check when selected, no stroke). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DinoInputChip(option: DinoPillOption, showSuffix: Boolean) {
  val suffix = option.suffix?.takeIf { showSuffix }
  val chip: @Composable () -> Unit = {
    FilterChip(
      selected = option.selected,
      onClick = option.onSelect,
      enabled = option.enabled,
      label = {
        Text(
          text =
            buildAnnotatedString {
              append(option.label)
              if (suffix != null) {
                append(" ")
                withStyle(
                  SpanStyle(
                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                    color = LocalContentColor.current.copy(alpha = 0.8f),
                  )
                ) {
                  append(suffix)
                }
              }
            },
          maxLines = 1,
        )
      },
      leadingIcon =
        if (option.selected) {
          {
            Icon(
              imageVector = Icons.Filled.Check,
              contentDescription = null,
              modifier = Modifier.size(FilterChipDefaults.IconSize),
            )
          }
        } else {
          null
        },
      colors =
        FilterChipDefaults.filterChipColors(
          containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
          selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
          selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
          selectedLeadingIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
      border =
        FilterChipDefaults.filterChipBorder(
          enabled = option.enabled,
          selected = option.selected,
          borderColor = Color.Transparent,
          disabledBorderColor = Color.Transparent,
        ),
      modifier = Modifier.testTag(option.testTag),
    )
  }
  val reason = option.disabledReason
  if (option.enabled || reason == null) {
    chip()
  } else {
    // Disabled option: tapping explains why (plain tooltip).
    val tooltipState = rememberTooltipState()
    val scope = rememberCoroutineScope()
    TooltipBox(
      positionProvider = rememberClampedTooltipPositionProvider(),
      tooltip = { PlainTooltip(modifier = Modifier.widthIn(max = 260.dp)) { Text(reason) } },
      state = tooltipState,
      enableUserInput = false,
    ) {
      Box(
        modifier =
          Modifier.clickable(role = Role.Button) { scope.launch { tooltipState.show() } }
            .semantics {
              contentDescription = "${option.label}. $reason"
              stateDescription = reason
            }
      ) {
        chip()
      }
    }
  }
}

/**
 * Handheld-style bezel around the LCD screen: a thick rounded frame darker than the body in both
 * themes (light: `inverseSurface`; dark: `surfaceContainerLowest`), with the status LED on the left
 * and the brand mark centered along the bottom strip.
 */
@Composable
private fun DinoScreenBezel(isLedActive: Boolean, screen: @Composable () -> Unit) {
  val colors = MaterialTheme.colorScheme
  val isDark = colors.surface.luminance() < 0.5f
  val bezelColor = if (isDark) colors.surfaceContainerLowest else colors.inverseSurface
  val bezelTextColor = if (isDark) colors.onSurfaceVariant else colors.inverseOnSurface
  val ledActiveColor = if (isDark) colors.primary else colors.inversePrimary
  val ledCd =
    stringResource(
      if (isLedActive) R.string.dino_game_led_active_cd else R.string.dino_game_led_idle_cd
    )
  Surface(
    shape = RoundedCornerShape(16.dp),
    color = bezelColor,
    modifier = Modifier.fillMaxWidth().testTag("dino_handheld_bezel"),
  ) {
    Column(modifier = Modifier.padding(start = 8.dp, end = 8.dp)) {
      // Accent stripes on the top-left of the bezel.
      val stripeTertiary = colors.tertiary.copy(alpha = 0.7f)
      val stripePrimary = colors.primary.copy(alpha = 0.7f)
      Box(modifier = Modifier.fillMaxWidth().height(12.dp).clearAndSetSemantics {}) {
        Column(
          modifier = Modifier.align(Alignment.CenterStart),
          verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
          Box(Modifier.width(72.dp).height(2.dp).background(stripeTertiary))
          Box(Modifier.width(72.dp).height(2.dp).background(stripePrimary))
        }
      }
      // Backlit color screen clipped to the inner corner.
      Box(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))) { screen() }
      Box(modifier = Modifier.fillMaxWidth().height(28.dp)) {
        Row(
          modifier = Modifier.align(Alignment.CenterStart),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Box(
            modifier =
              Modifier.size(8.dp)
                .clip(CircleShape)
                .background(if (isLedActive) ledActiveColor else colors.outline)
                .semantics { contentDescription = ledCd }
          )
        }
        Text(
          text = stringResource(R.string.dino_game_bezel_brand),
          style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.5.sp),
          color = bezelTextColor,
          maxLines = 1,
          modifier = Modifier.align(Alignment.Center).clearAndSetSemantics {},
        )
      }
    }
  }
}

/** Material 3 Expressive XS tonal button with icon + label (48dp touch via hit-test extension). */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DinoXsTonalButton(
  icon: ImageVector,
  label: String,
  onClick: () -> Unit,
  testTag: String,
  colors: ButtonColors = ButtonDefaults.filledTonalButtonColors(),
) {
  FilledTonalButton(
    onClick = onClick,
    colors = colors,
    contentPadding = ButtonDefaults.ExtraSmallContentPadding,
    modifier = Modifier.heightIn(min = ButtonDefaults.ExtraSmallContainerHeight).testTag(testTag),
  ) {
    Icon(
      imageVector = icon,
      contentDescription = null,
      modifier = Modifier.size(ButtonDefaults.ExtraSmallIconSize),
    )
    Spacer(modifier = Modifier.width(4.dp))
    Text(label, style = MaterialTheme.typography.labelMedium)
  }
}

@Composable
private fun DinoRoundButton(action: DinoRoundAction) {
  // Primary filled; while held / active, a darker primary so the press reads clearly.
  val container =
    if (action.isActive) lerp(MaterialTheme.colorScheme.primary, Color.Black, 0.25f)
    else MaterialTheme.colorScheme.primary
  val content = MaterialTheme.colorScheme.onPrimary
  val isHoldable = action.onPress != null && action.onRelease != null
  // Press feedback: quick scale-down while pressed (springs back) + single light haptic.
  // Holdable buttons already fire haptic inside holdableControlGesture, so avoid firing twice.
  val haptic = LocalHapticFeedback.current
  var isPressed by remember { mutableStateOf(false) }
  val pressScale by
    animateFloatAsState(
      targetValue = if (isPressed) 0.92f else 1f,
      animationSpec = spring(stiffness = Spring.StiffnessHigh),
      label = "dinoRoundButtonPress",
    )
  val pressFeedback =
    Modifier.pointerInput(isHoldable) {
      awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        isPressed = true
        if (!isHoldable) {
          haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
        waitForUpOrCancellation(pass = PointerEventPass.Initial)
        isPressed = false
      }
    }
  val gesture =
    if (action.onPress != null && action.onRelease != null) {
      Modifier.holdableControlGesture(onPress = action.onPress, onRelease = action.onRelease)
        .semantics {
          role = Role.Button
          contentDescription = action.label
          onClick(label = action.label) {
            action.onClick()
            true
          }
        }
    } else {
      Modifier.clickable(role = Role.Button, onClickLabel = action.label, onClick = action.onClick)
    }
  Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    modifier = Modifier.widthIn(min = 56.dp),
  ) {
    Box(
      modifier =
        Modifier.size(56.dp)
          .graphicsLayer {
            scaleX = pressScale
            scaleY = pressScale
          }
          .clip(CircleShape)
          .background(container)
          .then(pressFeedback)
          .then(gesture)
          .testTag(action.testTag),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        imageVector = action.icon,
        contentDescription = null,
        tint = content,
        modifier = Modifier.size(24.dp),
      )
    }
    Text(
      text = action.label,
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
      maxLines = 1,
      modifier = Modifier.padding(top = 4.dp).clearAndSetSemantics {},
    )
  }
}

/** One action row of the telemetry card. */
internal data class DinoTelemetryRow(
  val label: String,
  val probability: Float,
  val isWinner: Boolean,
)

/**
 * "Live AI Decision" panel below the handheld: title, prompt / vision label, latency · backend
 * chip, XS JSON button, optional Vision scene preview, and per-action calibrated bars.
 */
@Composable
internal fun DinoHandheldTelemetryCard(
  title: String,
  subtitle: String,
  latencyLabel: String,
  isBusy: Boolean,
  rows: List<DinoTelemetryRow>,
  onOpenJson: () -> Unit,
  modifier: Modifier = Modifier,
  visionPreview: (@Composable () -> Unit)? = null,
) {
  Surface(
    shape = RoundedCornerShape(16.dp),
    color = MaterialTheme.colorScheme.surfaceContainer,
    modifier = modifier.fillMaxWidth().testTag("dino_decision_panel"),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
          )
          if (isBusy) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(modifier = Modifier.width(8.dp))
          }
          if (latencyLabel.isNotBlank()) {
            NeutralInfoChip(
              text = latencyLabel,
              containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            )
            Spacer(modifier = Modifier.width(8.dp))
          }
          DecisionLabJsonButton(onClick = onOpenJson)
        }
      }
      Text(
        text = stringResource(R.string.dino_game_handheld_subtitle),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Text(
        text = subtitle,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      visionPreview?.invoke()
      Column(
        modifier = Modifier.testTag("dino_decision_bars"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        for (row in rows) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Text(
              text = row.label,
              style = MaterialTheme.typography.labelMedium,
              color =
                if (row.isWinner) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.width(64.dp),
            )
            Box(
              modifier =
                Modifier.weight(1f)
                  .height(8.dp)
                  .clip(CircleShape)
                  .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            ) {
              Box(
                modifier =
                  Modifier.fillMaxHeight()
                    .fillMaxWidth(row.probability.coerceIn(0.02f, 1f))
                    .clip(CircleShape)
                    .background(
                      if (row.isWinner) MaterialTheme.colorScheme.primary
                      else MaterialTheme.colorScheme.primary.copy(alpha = 0.38f)
                    )
              )
            }
            Text(
              text =
                stringResource(
                  R.string.dino_game_progress_pct_format,
                  (row.probability.coerceIn(0f, 1f) * 100f).roundToInt(),
                ),
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSurface,
              textAlign = TextAlign.End,
              modifier = Modifier.width(40.dp),
            )
          }
        }
      }
    }
  }
}

/** Lets a child ignore its parent's horizontal padding (full-bleed). */
internal fun Modifier.fullBleedHorizontal(padding: Dp): Modifier =
  this.layout { measurable, constraints ->
    val extra = padding.roundToPx() * 2
    val placeable =
      measurable.measure(
        constraints.copy(
          minWidth = constraints.maxWidth + extra,
          maxWidth = constraints.maxWidth + extra,
        )
      )
    layout(constraints.maxWidth, placeable.height) { placeable.place(-padding.roundToPx(), 0) }
  }

/** Outlined quadcopter drone icon (24dp grid: body, 4 arms, 4 rotors) for "+ Drone". */
internal val DroneIcon: ImageVector by lazy {
  ImageVector.Builder(
      name = "Drone",
      defaultWidth = 24.dp,
      defaultHeight = 24.dp,
      viewportWidth = 24f,
      viewportHeight = 24f,
    )
    .path(
      stroke = SolidColor(Color.Black),
      strokeLineWidth = 1.8f,
      strokeLineCap = StrokeCap.Round,
    ) {
      // Body.
      moveTo(10f, 10f)
      lineTo(14f, 10f)
      lineTo(14f, 14f)
      lineTo(10f, 14f)
      close()
      // Arms.
      moveTo(10f, 10f)
      lineTo(7.5f, 7.5f)
      moveTo(14f, 10f)
      lineTo(16.5f, 7.5f)
      moveTo(10f, 14f)
      lineTo(7.5f, 16.5f)
      moveTo(14f, 14f)
      lineTo(16.5f, 16.5f)
      // Rotors (r = 3) centered at the arm ends.
      for ((cx, cy) in listOf(5.5f to 5.5f, 18.5f to 5.5f, 5.5f to 18.5f, 18.5f to 18.5f)) {
        moveTo(cx + 3f, cy)
        val unusedArc =
          arcTo(3f, 3f, 0f, isMoreThanHalf = true, isPositiveArc = true, x1 = cx - 3f, y1 = cy)
        val unusedArc2 =
          arcTo(3f, 3f, 0f, isMoreThanHalf = true, isPositiveArc = true, x1 = cx + 3f, y1 = cy)
      }
    }
    .build()
}

private val DinoMonoFontFamily: FontFamily = FontFamily.Monospace

/** [base] in the Dino-only Google Sans Mono (HUD and overlay captions). */
@Composable
internal fun dinoMonoTextStyle(base: TextStyle): TextStyle =
  base.copy(fontFamily = DinoMonoFontFamily)

/** Hint text style of the Dino game (`bodySmall` in Google Sans Mono); local to the game. */
@Composable
internal fun dinoHintTextStyle(): TextStyle =
  MaterialTheme.typography.bodySmall.copy(fontFamily = DinoMonoFontFamily)
