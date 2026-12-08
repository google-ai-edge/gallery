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

@file:Suppress("KotlinArray")

package com.google.ai.edge.gallery.customtasks.decisionlab

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.ai.edge.gallery.R
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

@Composable
internal fun DinoTrackLaneCanvas(
  laneTitle: String,
  actionBadge: String,
  dinoColor: Color,
  trackState: DinoRunnerTrackState,
  obstacles: List<DinoObstacleInstance>,
  height: Dp,
  onTapTrack: (Float) -> Unit,
) {
  val labelPaint = remember {
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
      textAlign = Paint.Align.CENTER
    }
  }
  val cactusBadgeLabel = stringResource(R.string.dino_game_obstacle_badge_cactus)
  val clusterBadgeLabel = stringResource(R.string.dino_game_obstacle_badge_cluster)
  val droneBadgeLabel = stringResource(R.string.dino_game_obstacle_badge_drone)
  fun obstacleBadgeText(kind: DinoObstacleKind): String =
    when (kind) {
      DinoObstacleKind.SMALL_CACTUS,
      DinoObstacleKind.LARGE_CACTUS -> cactusBadgeLabel
      DinoObstacleKind.CACTUS_GROUP -> clusterBadgeLabel
      DinoObstacleKind.LOW_BIRD -> droneBadgeLabel
    }

  Box(
    modifier =
      Modifier.fillMaxWidth()
        .height(height)
        .clip(RoundedCornerShape(8.dp))
        .background(
          if (trackState.crashFlashTicks > 0) {
            Color(0xFFFFE4E6)
          } else {
            Color(0xFFF8FAFC)
          }
        )
        .dinoLcdScanlines(isHit = trackState.crashFlashTicks > 11)
        .pointerInput(Unit) {
          detectTapGestures { offset ->
            val fraction = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
            onTapTrack(fraction)
          }
        }
  ) {
    Canvas(modifier = Modifier.fillMaxSize()) {
      val scaleX = size.width / DINO_TRACK_WIDTH
      val unitScale = min(scaleX, size.height / 145f)
      val groundY = size.height * 0.82f

      drawDinoParallaxBackdrop(
        groundY = groundY,
        scaleX = scaleX,
        stridePhase = trackState.stridePhase,
      )

      val dinoW = (if (trackState.isDucking) DINO_WIDTH * 1.28f else DINO_WIDTH * 1.08f) * scaleX
      val dinoH =
        (if (trackState.isDucking) DINO_DUCKING_HEIGHT else DINO_STANDING_HEIGHT) * unitScale
      val dinoX = (DINO_X + trackState.sprintSurgePx) * scaleX

      // Main ground horizon line
      drawLine(
        color = Color(0xFF94A3B8),
        start = Offset(0f, groundY),
        end = Offset(size.width, groundY),
        strokeWidth = 1.8.dp.toPx(),
      )

      // Scrolling sub-ground texture ticks
      val tickOffset = (trackState.stridePhase * 18f) % 28f
      var tx = -tickOffset * scaleX
      while (tx < size.width) {
        if (tx >= 0f) {
          drawLine(
            color = Color(0xFFCBD5E1),
            start = Offset(tx, groundY + 5.dp.toPx()),
            end = Offset(tx + 8.dp.toPx(), groundY + 5.dp.toPx()),
            strokeWidth = 1.2.dp.toPx(),
          )
        }
        tx += 28f * scaleX
      }

      // Obstacles with true 1:1 proportions + spring materialization animation on spawn.
      // Labels are drawn in a separate left-to-right collision-free pass below so closely spaced
      // obstacles (e.g. adjacent cacti) never overlap text.
      labelPaint.textSize = 11.sp.toPx()
      val pendingLabels = mutableListOf<ObstacleLabelPlacement>()
      for (obs in obstacles) {
        val obsW = obs.kind.widthPx * scaleX
        val obsH = obs.kind.heightPx * unitScale
        val obsX = obs.x * scaleX
        val obsY = groundY - obsH - (obs.kind.yOffsetFromGround * unitScale)
        val spawnProgress = obs.spawnAge.coerceIn(0f, 1f)
        val labelTopY: Float
        if (spawnProgress < 1f) {
          val popScale =
            if (spawnProgress < 0.65f) {
              0.32f + (spawnProgress / 0.65f) * 0.80f
            } else {
              1.12f - ((spawnProgress - 0.65f) / 0.35f) * 0.12f
            }
          val pivot = Offset(obsX + obsW * 0.5f, obsY + obsH)
          val ringRadius = (0.45f + spawnProgress * 0.85f) * max(obsW, obsH) * 0.7f
          drawCircle(
            color = Color(0xFF14B8A6).copy(alpha = (1f - spawnProgress) * 0.65f),
            radius = ringRadius,
            center = Offset(obsX + obsW * 0.5f, obsY + obsH * 0.5f),
            style = Stroke(width = 2.dp.toPx()),
          )
          withTransform({ scale(scaleX = popScale, scaleY = popScale, pivot = pivot) }) {
            drawObstacleGraphic(
              kind = obs.kind,
              topLeft = Offset(obsX, obsY),
              obsSize = Size(obsW, obsH),
              groundY = groundY,
              stridePhase = trackState.stridePhase,
              labelPaint = labelPaint,
              showLabel = true,
              drawBadgeText = false,
              badgeText = obstacleBadgeText(obs.kind),
              variantSeed = obs.id.toInt(),
            )
          }
          labelTopY = (obsY + obsH) - obsH * popScale
        } else {
          drawObstacleGraphic(
            kind = obs.kind,
            topLeft = Offset(obsX, obsY),
            obsSize = Size(obsW, obsH),
            groundY = groundY,
            stridePhase = trackState.stridePhase,
            labelPaint = labelPaint,
            showLabel = true,
            drawBadgeText = false,
            badgeText = obstacleBadgeText(obs.kind),
            variantSeed = obs.id.toInt(),
          )
          labelTopY = obsY
        }
        if (obsX + obsW >= 0f && obsX <= size.width) {
          pendingLabels.add(
            ObstacleLabelPlacement(
              text = obstacleBadgeText(obs.kind),
              centerX = obsX + obsW * 0.5f,
              baselineY = max(12.dp.toPx(), labelTopY - 5.dp.toPx()),
            )
          )
        }
      }

      if (pendingLabels.isNotEmpty()) {
        labelPaint.color = Color(0xFF64748B).toArgb()
        val labelHeight = labelPaint.textSize
        val labelPadX = 3.dp.toPx()
        val labelPadY = 1.dp.toPx()
        val placedRects = mutableListOf<Rect>()
        for (candidate in pendingLabels.sortedBy { it.centerX }) {
          val textWidth = labelPaint.measureText(candidate.text)
          val labelRect =
            Rect(
              left = candidate.centerX - textWidth * 0.5f - labelPadX,
              top = candidate.baselineY - labelHeight - labelPadY,
              right = candidate.centerX + textWidth * 0.5f + labelPadX,
              bottom = candidate.baselineY + labelPadY,
            )
          if (placedRects.none { it.overlaps(labelRect) }) {
            placedRects.add(labelRect)
            drawContext.canvas.nativeCanvas.drawText(
              candidate.text,
              candidate.centerX,
              candidate.baselineY,
              labelPaint,
            )
          }
        }
      }

      // Articulated Cyber-Raptor Dino + floating action callout above Dino
      val dinoBottomY = groundY - (trackState.dinoY * unitScale)
      val dinoTopY = dinoBottomY - dinoH
      drawDinoCharacter(
        topLeft = Offset(dinoX, dinoTopY),
        dinoSize = Size(dinoW, dinoH),
        color = dinoColor,
        isDucking = trackState.isDucking,
        isAirborne = trackState.dinoY > 1f,
        isSprinting = trackState.isSprinting,
        stridePhase = trackState.stridePhase,
      )

      // Floating action label above the Dino; when a high jump rises into the top-left HUD chip
      // area, tuck the label neatly beside the Dino below the HUD so it never clips into the pill.
      labelPaint.color = dinoColor.toArgb()
      labelPaint.textSize = 11.sp.toPx()
      val placement =
        computeDinoActionBadgePlacement(
          dinoX = dinoX,
          dinoW = dinoW,
          dinoTopY = dinoTopY,
          dinoH = dinoH,
          aboveGapPx = 6.dp.toPx(),
          sideGapPx = 5.dp.toPx(),
          hudClearanceBaselineY = 42.dp.toPx(),
        )
      if (placement.alignLeft) {
        // NOMUTANTS(SBR): Left-aligns native Canvas glyph draw; placement is unit-tested.
        labelPaint.textAlign = Paint.Align.LEFT
      }
      drawContext.canvas.nativeCanvas.drawText(
        actionBadge,
        placement.x,
        placement.baselineY,
        labelPaint,
      )
      if (placement.alignLeft) {
        // NOMUTANTS(SBR): Resets remembered Paint alignment for subsequent Compose frames.
        labelPaint.textAlign = Paint.Align.CENTER
      }
    }

    DinoHandheldHud(
      laneTitle = laneTitle,
      clearedCount = trackState.clearedCount,
      hitCount = trackState.hitCount,
    )
  }
}

internal data class DinoActionBadgePlacement(
  val x: Float,
  val baselineY: Float,
  val alignLeft: Boolean,
)

internal fun computeDinoActionBadgePlacement(
  dinoX: Float,
  dinoW: Float,
  dinoTopY: Float,
  dinoH: Float,
  aboveGapPx: Float,
  sideGapPx: Float,
  hudClearanceBaselineY: Float,
): DinoActionBadgePlacement {
  val aboveDinoBaselineY = dinoTopY - aboveGapPx
  return if (aboveDinoBaselineY >= hudClearanceBaselineY) {
    DinoActionBadgePlacement(
      x = dinoX + dinoW * 0.5f,
      baselineY = aboveDinoBaselineY,
      alignLeft = false,
    )
  } else {
    DinoActionBadgePlacement(
      x = dinoX + dinoW + sideGapPx,
      baselineY = max(hudClearanceBaselineY, dinoTopY + dinoH * 0.45f),
      alignLeft = true,
    )
  }
}

internal fun DrawScope.drawDinoParallaxBackdrop(groundY: Float, scaleX: Float, stridePhase: Float) {
  val trackSpan = DINO_TRACK_WIDTH * scaleX
  if (trackSpan <= 10f) return

  // 1. Soft drifting parallax clouds in the upper sky
  val cloudShift = (stridePhase * 5f * scaleX) % trackSpan
  val cloudXs = floatArrayOf(75f, 220f, 355f)
  val cloudYFracs = floatArrayOf(0.22f, 0.16f, 0.26f)
  val cloudScales = floatArrayOf(1.0f, 0.82f, 0.92f)
  val cloudColor = Color(0xFFDCEAFE).copy(alpha = 0.85f)
  for (i in cloudXs.indices) {
    var cx = (cloudXs[i] * scaleX) - cloudShift
    if (cx < -40f * scaleX) {
      cx += trackSpan + 60f * scaleX
    }
    val cy = groundY * cloudYFracs[i]
    val cw = 38f * scaleX * cloudScales[i]
    val ch = 11f * scaleX * cloudScales[i]
    drawRoundRect(
      color = cloudColor,
      topLeft = Offset(cx - cw * 0.5f, cy),
      size = Size(cw, ch),
      cornerRadius = CornerRadius(ch * 0.5f, ch * 0.5f),
    )
    drawOval(
      color = cloudColor,
      topLeft = Offset(cx - cw * 0.34f, cy - ch * 0.48f),
      size = Size(cw * 0.38f, ch * 1.1f),
    )
    drawOval(
      color = cloudColor,
      topLeft = Offset(cx - cw * 0.08f, cy - ch * 0.72f),
      size = Size(cw * 0.44f, ch * 1.35f),
    )
    drawOval(
      color = cloudColor,
      topLeft = Offset(cx + cw * 0.16f, cy - ch * 0.38f),
      size = Size(cw * 0.30f, ch * 0.95f),
    )
  }

  // 2. Far mountain range silhouette along the horizon (slow parallax)
  val farShift = (stridePhase * 3.2f * scaleX) % trackSpan
  val farMountainColor = Color(0xFFE1E9F4)
  val farXs = floatArrayOf(0f, 55f, 105f, 168f, 225f, 290f, 355f, 420f)
  val farHFracs = floatArrayOf(0.14f, 0.34f, 0.19f, 0.42f, 0.21f, 0.37f, 0.18f, 0.14f)
  for (tile in -1..1) {
    val tileOffset = tile * trackSpan - farShift
    val farPath =
      Path().apply {
        moveTo(tileOffset, groundY)
        for (idx in farXs.indices) {
          lineTo(tileOffset + farXs[idx] * scaleX, groundY - groundY * farHFracs[idx])
        }
        lineTo(tileOffset + trackSpan, groundY)
        close()
      }
    drawPath(path = farPath, color = farMountainColor)
  }

  // 3. Near foothill ridge along the horizon (medium parallax)
  val nearShift = (stridePhase * 6.4f * scaleX) % trackSpan
  val nearFoothillColor = Color(0xFFD1DCEB).copy(alpha = 0.88f)
  val nearXs = floatArrayOf(0f, 42f, 96f, 144f, 204f, 262f, 326f, 378f, 420f)
  val nearHFracs = floatArrayOf(0.08f, 0.18f, 0.09f, 0.22f, 0.11f, 0.24f, 0.10f, 0.19f, 0.08f)
  for (tile in -1..1) {
    val tileOffset = tile * trackSpan - nearShift
    val nearPath =
      Path().apply {
        moveTo(tileOffset, groundY)
        for (idx in nearXs.indices) {
          lineTo(tileOffset + nearXs[idx] * scaleX, groundY - groundY * nearHFracs[idx])
        }
        lineTo(tileOffset + trackSpan, groundY)
        close()
      }
    drawPath(path = nearPath, color = nearFoothillColor)
  }
}

internal fun DrawScope.drawDinoCharacter(
  topLeft: Offset,
  dinoSize: Size,
  color: Color,
  isDucking: Boolean,
  isAirborne: Boolean,
  isSprinting: Boolean,
  stridePhase: Float,
) {
  val x = topLeft.x
  val w = dinoSize.width
  val h = dinoSize.height
  val cycle = stridePhase * 4.2f
  val bounceY =
    if (isAirborne || isDucking) {
      0f
    } else {
      -abs(sin(cycle)) * h * 0.025f
    }
  val baseY = topLeft.y
  val y = baseY + bounceY
  val backColor =
    Color(
      red = color.red * 0.82f,
      green = color.green * 0.82f,
      blue = color.blue * 0.82f,
      alpha = color.alpha,
    )

  // Speed lines when sprinting
  if (isSprinting) {
    val speedColor = color.copy(alpha = 0.45f)
    val speedH = max(2.2f, h * 0.038f)
    drawRoundRect(
      color = speedColor,
      topLeft = Offset(x - w * 0.44f, y + h * 0.26f),
      size = Size(w * 0.28f, speedH),
      cornerRadius = CornerRadius(speedH * 0.5f, speedH * 0.5f),
    )
    drawRoundRect(
      color = speedColor,
      topLeft = Offset(x - w * 0.56f, y + h * 0.50f),
      size = Size(w * 0.34f, speedH),
      cornerRadius = CornerRadius(speedH * 0.5f, speedH * 0.5f),
    )
  }

  // Muscular T-Rex leg drawn as a filled tapered polygon
  fun drawMuscularLeg(phaseOffset: Float, hipXFrac: Float, legColor: Color) {
    val swing = if (isAirborne) 0.36f else sin(cycle + phaseOffset)
    val lift = if (isAirborne) 0.55f else max(0f, cos(cycle + phaseOffset))

    val hipX = x + w * hipXFrac
    val hipY = y + h * (if (isDucking) 0.62f else 0.64f)

    val kneeX = hipX + swing * w * 0.13f + w * 0.04f
    val kneeY = hipY + h * (0.15f - lift * 0.05f)

    val ankleX = hipX + swing * w * 0.21f - w * 0.01f
    val footBottom = baseY + h * (0.99f - lift * (if (isDucking) 0.14f else 0.13f))
    val ankleY = footBottom - h * (if (isDucking) 0.08f else 0.065f)

    val thighR = w * 0.125f
    val kneeR = w * 0.092f
    val ankleR = w * 0.078f

    val legPath =
      Path().apply {
        moveTo(hipX - thighR, hipY)
        lineTo(kneeX - kneeR, kneeY)
        lineTo(ankleX - ankleR, ankleY + h * 0.02f)
        lineTo(ankleX + ankleR, ankleY + h * 0.02f)
        lineTo(kneeX + kneeR, kneeY)
        lineTo(hipX + thighR, hipY)
        close()
      }
    drawPath(path = legPath, color = legColor)
    drawCircle(color = legColor, radius = kneeR, center = Offset(kneeX, kneeY))

    val footW = w * 0.24f
    val footH = max(2.5f, h * (if (isDucking) 0.095f else 0.072f))
    drawRoundRect(
      color = legColor,
      topLeft = Offset(ankleX - ankleR, footBottom - footH),
      size = Size(footW, footH),
      cornerRadius = CornerRadius(footH * 0.48f, footH * 0.48f),
    )
  }

  // 1. Far (back) leg in darker shade for 3D stride depth
  drawMuscularLeg(phaseOffset = Math.PI.toFloat(), hipXFrac = 0.30f, legColor = backColor)

  // 2. Smooth, organic one-piece T-Rex Tail + Pelvis + Deep Torso + Chest silhouette
  val tailWave = if (isAirborne) -h * 0.02f else sin(cycle) * h * 0.024f
  if (isDucking) {
    val bodyPath =
      Path().apply {
        moveTo(x + w * 0.58f, y + h * 0.18f)
        quadraticTo(x + w * 0.30f, y + h * 0.18f, x + w * 0.10f, y + h * 0.28f)
        quadraticTo(
          x - w * 0.06f,
          y + h * 0.33f + tailWave * 0.5f,
          x - w * 0.17f,
          y + h * 0.35f + tailWave,
        )
        quadraticTo(
          x - w * 0.22f,
          y + h * 0.41f + tailWave,
          x - w * 0.16f,
          y + h * 0.47f + tailWave,
        )
        quadraticTo(x - w * 0.02f, y + h * 0.58f + tailWave * 0.5f, x + w * 0.18f, y + h * 0.74f)
        quadraticTo(x + w * 0.46f, y + h * 0.80f, x + w * 0.68f, y + h * 0.70f)
        quadraticTo(x + w * 0.78f, y + h * 0.54f, x + w * 0.74f, y + h * 0.28f)
        close()
      }
    drawPath(path = bodyPath, color = color)

    val bellyPath =
      Path().apply {
        moveTo(x + w * 0.22f, y + h * 0.62f)
        quadraticTo(x + w * 0.45f, y + h * 0.75f, x + w * 0.66f, y + h * 0.64f)
        quadraticTo(x + w * 0.72f, y + h * 0.52f, x + w * 0.64f, y + h * 0.46f)
        quadraticTo(x + w * 0.42f, y + h * 0.54f, x + w * 0.22f, y + h * 0.62f)
        close()
      }
    drawPath(path = bellyPath, color = Color.White.copy(alpha = 0.18f))
  } else {
    val bodyPath =
      Path().apply {
        moveTo(x + w * 0.42f, y + h * 0.16f)
        quadraticTo(x + w * 0.28f, y + h * 0.26f, x + w * 0.14f, y + h * 0.36f)
        quadraticTo(
          x - w * 0.02f,
          y + h * 0.35f + tailWave * 0.5f,
          x - w * 0.15f,
          y + h * 0.29f + tailWave,
        )
        quadraticTo(
          x - w * 0.20f,
          y + h * 0.34f + tailWave,
          x - w * 0.14f,
          y + h * 0.41f + tailWave,
        )
        quadraticTo(x - w * 0.01f, y + h * 0.56f + tailWave * 0.5f, x + w * 0.20f, y + h * 0.73f)
        quadraticTo(x + w * 0.46f, y + h * 0.80f, x + w * 0.68f, y + h * 0.68f)
        quadraticTo(x + w * 0.78f, y + h * 0.50f, x + w * 0.72f, y + h * 0.22f)
        close()
      }
    drawPath(path = bodyPath, color = color)

    val bellyPath =
      Path().apply {
        moveTo(x + w * 0.42f, y + h * 0.38f)
        quadraticTo(x + w * 0.34f, y + h * 0.60f, x + w * 0.48f, y + h * 0.73f)
        quadraticTo(x + w * 0.64f, y + h * 0.68f, x + w * 0.70f, y + h * 0.48f)
        quadraticTo(x + w * 0.68f, y + h * 0.34f, x + w * 0.42f, y + h * 0.38f)
        close()
      }
    drawPath(path = bellyPath, color = Color.White.copy(alpha = 0.18f))
  }

  // 3. Near (front) leg
  drawMuscularLeg(phaseOffset = 0f, hipXFrac = 0.45f, legColor = color)

  // 4. Dorsal ridge plates following the curved back spine
  val ridgeRxFracs =
    if (isDucking) floatArrayOf(0.12f, 0.24f, 0.36f) else floatArrayOf(0.08f, 0.19f, 0.30f)
  val ridgeRyFracs =
    if (isDucking) floatArrayOf(0.21f, 0.16f, 0.13f) else floatArrayOf(0.31f, 0.26f, 0.20f)
  for (i in 0..2) {
    val rx = x + w * ridgeRxFracs[i]
    val ry = y + h * ridgeRyFracs[i]
    drawRoundRect(
      color = backColor,
      topLeft = Offset(rx, ry),
      size = Size(w * 0.075f, h * 0.058f),
      cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx()),
    )
  }

  // 5. Sculpted T-Rex head + snout + jaw
  val headX = x + w * (if (isDucking) 0.48f else 0.36f)
  val headY = y + (if (isDucking) h * 0.05f else 0f)
  val headW = w * (if (isDucking) 0.54f else 0.60f)
  val headH = h * (if (isDucking) 0.48f else 0.36f)
  drawRoundRect(
    color = color,
    topLeft = Offset(headX, headY),
    size = Size(headW, headH * 0.78f),
    cornerRadius = CornerRadius(w * 0.14f, w * 0.14f),
  )
  // Lower jaw
  drawRoundRect(
    color = color,
    topLeft = Offset(headX + headW * 0.08f, headY + headH * 0.66f),
    size = Size(headW * 0.78f, headH * 0.30f),
    cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
  )

  // Bright eye + nostril
  drawCircle(
    color = Color.White,
    radius = max(1.8f, w * 0.070f),
    center = Offset(headX + headW * 0.34f, headY + headH * 0.33f),
  )
  drawCircle(
    color = Color(0xFF0F172A),
    radius = max(1.0f, w * 0.036f),
    center = Offset(headX + headW * 0.36f, headY + headH * 0.33f),
  )
  drawCircle(
    color = backColor,
    radius = max(0.9f, w * 0.024f),
    center = Offset(headX + headW * 0.82f, headY + headH * 0.30f),
  )

  // 6. Tucked T-Rex forelimb + claw
  val armSwing = sin(cycle) * h * 0.018f
  val armX = x + w * (if (isDucking) 0.68f else 0.66f)
  val armY = y + h * (if (isDucking) 0.50f else 0.44f) + armSwing
  drawRoundRect(
    color = color,
    topLeft = Offset(armX, armY),
    size = Size(w * 0.21f, h * 0.09f),
    cornerRadius = CornerRadius(w * 0.045f, w * 0.045f),
  )
  drawRoundRect(
    color = color,
    topLeft = Offset(armX + w * 0.14f, armY + h * 0.05f),
    size = Size(w * 0.075f, h * 0.085f),
    cornerRadius = CornerRadius(w * 0.03f, w * 0.03f),
  )
}

private data class ObstacleLabelPlacement(
  val text: String,
  val centerX: Float,
  val baselineY: Float,
)

internal fun DrawScope.drawObstacleGraphic(
  kind: DinoObstacleKind,
  topLeft: Offset,
  obsSize: Size,
  @Suppress("UNUSED_PARAMETER") groundY: Float,
  @Suppress("UNUSED_PARAMETER") stridePhase: Float,
  labelPaint: Paint,
  showLabel: Boolean = true,
  drawBadgeText: Boolean = true,
  badgeText: String = kind.badgeLabel,
  variantSeed: Int = 0,
) {
  val x = topLeft.x
  val y = topLeft.y
  val w = obsSize.width
  val h = obsSize.height

  // Floating obstacle micro-label above the obstacle (CACTUS, CLUSTER, DRONE)
  if (showLabel && drawBadgeText) {
    labelPaint.color = Color(0xFF64748B).toArgb()
    drawContext.canvas.nativeCanvas.drawText(
      badgeText,
      x + w * 0.5f,
      max(12.dp.toPx(), y - 5.dp.toPx()),
      labelPaint,
    )
  }

  val primaryAmber = Color(0xFFD97706)
  val terracotta = Color(0xFFEA580C)
  val deepOchre = Color(0xFFB45309)
  val ribHighlight = Color(0xFFFBBF24).copy(alpha = 0.55f)
  val blossomCoral = Color(0xFFF43F5E)

  when (kind) {
    DinoObstacleKind.SMALL_CACTUS,
    DinoObstacleKind.LARGE_CACTUS -> {
      val style = abs(variantSeed + if (kind == DinoObstacleKind.LARGE_CACTUS) 2 else 0) % 4
      when (style) {
        0 -> {
          // Style 0: Classic Saguaro with asymmetric upturned L-arms, central rib, and blossom bud
          val trunkW = w * 0.36f
          val trunkX = x + (w - trunkW) * 0.5f
          drawRoundRect(
            color = primaryAmber,
            topLeft = Offset(trunkX, y),
            size = Size(trunkW, h),
            cornerRadius = CornerRadius(trunkW * 0.5f, trunkW * 0.5f),
          )
          drawRoundRect(
            color = ribHighlight,
            topLeft = Offset(trunkX + trunkW * 0.38f, y + h * 0.08f),
            size = Size(trunkW * 0.24f, h * 0.86f),
            cornerRadius = CornerRadius(trunkW * 0.12f, trunkW * 0.12f),
          )
          val armW = w * 0.24f
          // High left L-arm
          drawRoundRect(
            color = primaryAmber,
            topLeft = Offset(x, y + h * 0.28f),
            size = Size(trunkX - x + armW * 0.5f, armW),
            cornerRadius = CornerRadius(armW * 0.5f, armW * 0.5f),
          )
          drawRoundRect(
            color = primaryAmber,
            topLeft = Offset(x, y + h * 0.12f),
            size = Size(armW, h * 0.26f),
            cornerRadius = CornerRadius(armW * 0.5f, armW * 0.5f),
          )
          // Lower right L-arm
          val rightArmX = x + w - armW
          drawRoundRect(
            color = primaryAmber,
            topLeft = Offset(trunkX + trunkW * 0.5f, y + h * 0.44f),
            size = Size(rightArmX - trunkX, armW),
            cornerRadius = CornerRadius(armW * 0.5f, armW * 0.5f),
          )
          drawRoundRect(
            color = primaryAmber,
            topLeft = Offset(rightArmX, y + h * 0.22f),
            size = Size(armW, h * 0.30f),
            cornerRadius = CornerRadius(armW * 0.5f, armW * 0.5f),
          )
          if (showLabel) {
            drawCircle(
              color = blossomCoral,
              radius = max(1.6f, trunkW * 0.26f),
              center = Offset(trunkX + trunkW * 0.5f, y + trunkW * 0.16f),
            )
          }
        }
        1 -> {
          // Style 1: Twin-Spire Organ Pipe Cactus with dual-tone stems and side shoots
          val spire1W = w * 0.34f
          val spire1X = x + w * 0.14f
          drawRoundRect(
            color = primaryAmber,
            topLeft = Offset(spire1X, y),
            size = Size(spire1W, h),
            cornerRadius = CornerRadius(spire1W * 0.5f, spire1W * 0.5f),
          )
          drawRoundRect(
            color = ribHighlight,
            topLeft = Offset(spire1X + spire1W * 0.38f, y + h * 0.08f),
            size = Size(spire1W * 0.22f, h * 0.86f),
            cornerRadius = CornerRadius(spire1W * 0.11f, spire1W * 0.11f),
          )
          val spire2W = w * 0.32f
          val spire2X = x + w * 0.52f
          val spire2H = h * 0.82f
          val spire2Y = y + (h - spire2H)
          drawRoundRect(
            color = terracotta,
            topLeft = Offset(spire2X, spire2Y),
            size = Size(spire2W, spire2H),
            cornerRadius = CornerRadius(spire2W * 0.5f, spire2W * 0.5f),
          )
          // High left shoot on spire 1
          val armW = w * 0.20f
          drawRoundRect(
            color = primaryAmber,
            topLeft = Offset(x, y + h * 0.32f),
            size = Size(spire1X - x + armW * 0.6f, armW),
            cornerRadius = CornerRadius(armW * 0.5f, armW * 0.5f),
          )
          drawRoundRect(
            color = primaryAmber,
            topLeft = Offset(x, y + h * 0.16f),
            size = Size(armW, h * 0.24f),
            cornerRadius = CornerRadius(armW * 0.5f, armW * 0.5f),
          )
          // Low right bud on spire 2
          val rightBudX = x + w - armW
          drawRoundRect(
            color = terracotta,
            topLeft = Offset(spire2X + spire2W * 0.5f, y + h * 0.52f),
            size = Size(rightBudX - spire2X, armW),
            cornerRadius = CornerRadius(armW * 0.5f, armW * 0.5f),
          )
          drawRoundRect(
            color = terracotta,
            topLeft = Offset(rightBudX, y + h * 0.38f),
            size = Size(armW, h * 0.22f),
            cornerRadius = CornerRadius(armW * 0.5f, armW * 0.5f),
          )
        }
        2 -> {
          // Style 2: Tall Candelabra / Trident Saguaro with high sweeping arms and twin blossoms
          val trunkW = w * 0.34f
          val trunkX = x + (w - trunkW) * 0.5f
          drawRoundRect(
            color = terracotta,
            topLeft = Offset(trunkX, y),
            size = Size(trunkW, h),
            cornerRadius = CornerRadius(trunkW * 0.5f, trunkW * 0.5f),
          )
          drawRoundRect(
            color = ribHighlight,
            topLeft = Offset(trunkX + trunkW * 0.38f, y + h * 0.07f),
            size = Size(trunkW * 0.24f, h * 0.88f),
            cornerRadius = CornerRadius(trunkW * 0.12f, trunkW * 0.12f),
          )
          val armW = w * 0.22f
          // High sweeping left arm
          drawRoundRect(
            color = primaryAmber,
            topLeft = Offset(x, y + h * 0.36f),
            size = Size(trunkX - x + armW * 0.5f, armW),
            cornerRadius = CornerRadius(armW * 0.5f, armW * 0.5f),
          )
          drawRoundRect(
            color = primaryAmber,
            topLeft = Offset(x, y + h * 0.08f),
            size = Size(armW, h * 0.36f),
            cornerRadius = CornerRadius(armW * 0.5f, armW * 0.5f),
          )
          // High sweeping right arm
          val rightArmX = x + w - armW
          drawRoundRect(
            color = primaryAmber,
            topLeft = Offset(trunkX + trunkW * 0.5f, y + h * 0.38f),
            size = Size(rightArmX - trunkX, armW),
            cornerRadius = CornerRadius(armW * 0.5f, armW * 0.5f),
          )
          drawRoundRect(
            color = primaryAmber,
            topLeft = Offset(rightArmX, y + h * 0.12f),
            size = Size(armW, h * 0.34f),
            cornerRadius = CornerRadius(armW * 0.5f, armW * 0.5f),
          )
          // Lower left offshoot
          drawRoundRect(
            color = deepOchre,
            topLeft = Offset(x + w * 0.08f, y + h * 0.64f),
            size = Size(trunkX - x, armW * 0.85f),
            cornerRadius = CornerRadius(armW * 0.4f, armW * 0.4f),
          )
          if (showLabel) {
            drawCircle(
              color = blossomCoral,
              radius = max(1.4f, armW * 0.32f),
              center = Offset(x + armW * 0.5f, y + h * 0.08f),
            )
            drawCircle(
              color = blossomCoral,
              radius = max(1.4f, armW * 0.32f),
              center = Offset(rightArmX + armW * 0.5f, y + h * 0.12f),
            )
          }
        }
        else -> {
          // Style 3: Stout Ribbed Barrel & Prickly Paddle Cactus with crown blossom
          val trunkW = w * 0.44f
          val trunkX = x + (w - trunkW) * 0.5f
          drawRoundRect(
            color = deepOchre,
            topLeft = Offset(trunkX, y + h * 0.04f),
            size = Size(trunkW, h * 0.96f),
            cornerRadius = CornerRadius(trunkW * 0.48f, trunkW * 0.48f),
          )
          // Dual vertical barrel ribs
          drawRoundRect(
            color = ribHighlight,
            topLeft = Offset(trunkX + trunkW * 0.24f, y + h * 0.12f),
            size = Size(trunkW * 0.16f, h * 0.80f),
            cornerRadius = CornerRadius(trunkW * 0.08f, trunkW * 0.08f),
          )
          drawRoundRect(
            color = ribHighlight,
            topLeft = Offset(trunkX + trunkW * 0.60f, y + h * 0.12f),
            size = Size(trunkW * 0.16f, h * 0.80f),
            cornerRadius = CornerRadius(trunkW * 0.08f, trunkW * 0.08f),
          )
          // Upper-left prickly paddle segment
          val padW = w * 0.28f
          drawRoundRect(
            color = primaryAmber,
            topLeft = Offset(x, y + h * 0.18f),
            size = Size(padW, h * 0.28f),
            cornerRadius = CornerRadius(padW * 0.48f, padW * 0.48f),
          )
          drawRoundRect(
            color = primaryAmber,
            topLeft = Offset(x + padW * 0.4f, y + h * 0.36f),
            size = Size(trunkX - x, h * 0.12f),
            cornerRadius = CornerRadius(padW * 0.3f, padW * 0.3f),
          )
          // Mid-right angled arm
          val rightPadX = x + w - padW
          drawRoundRect(
            color = terracotta,
            topLeft = Offset(rightPadX, y + h * 0.30f),
            size = Size(padW, h * 0.30f),
            cornerRadius = CornerRadius(padW * 0.48f, padW * 0.48f),
          )
          drawRoundRect(
            color = terracotta,
            topLeft = Offset(trunkX + trunkW * 0.6f, y + h * 0.48f),
            size = Size(rightPadX - trunkX, h * 0.12f),
            cornerRadius = CornerRadius(padW * 0.3f, padW * 0.3f),
          )
          if (showLabel) {
            drawCircle(
              color = blossomCoral,
              radius = max(1.8f, trunkW * 0.25f),
              center = Offset(trunkX + trunkW * 0.5f, y + h * 0.04f),
            )
          }
        }
      }
    }
    DinoObstacleKind.CACTUS_GROUP -> {
      // Diverse 5-plant desert cactus thicket requiring Sprint + Jump to clear
      val unitW = w / 5f
      val heights = floatArrayOf(0.78f, 0.96f, 1.0f, 0.84f, 0.88f)
      val palette = listOf(primaryAmber, terracotta, deepOchre)
      for (i in 0..4) {
        val cx = x + i * unitW
        val ch = h * heights[(i + abs(variantSeed)) % 5]
        val cy = y + (h - ch)
        val stemW = unitW * 0.46f
        val stemX = cx + (unitW - stemW) * 0.5f
        val col = palette[(i + abs(variantSeed)) % palette.size]
        // Main vertical trunk
        drawRoundRect(
          color = col,
          topLeft = Offset(stemX, cy),
          size = Size(stemW, ch),
          cornerRadius = CornerRadius(stemW * 0.5f, stemW * 0.5f),
        )
        // Central vertical rib highlight
        drawRoundRect(
          color = ribHighlight,
          topLeft = Offset(stemX + stemW * 0.36f, cy + ch * 0.10f),
          size = Size(stemW * 0.24f, ch * 0.82f),
          cornerRadius = CornerRadius(stemW * 0.12f, stemW * 0.12f),
        )
        val armThick = stemW * 0.62f
        val subStyle = (i + abs(variantSeed)) % 3
        if (subStyle == 0 || subStyle == 2) {
          // Left upturned saguaro arm
          drawRoundRect(
            color = col,
            topLeft = Offset(cx + unitW * 0.05f, cy + ch * 0.34f),
            size = Size(stemX - cx, armThick),
            cornerRadius = CornerRadius(armThick * 0.5f, armThick * 0.5f),
          )
          drawRoundRect(
            color = col,
            topLeft = Offset(cx + unitW * 0.05f, cy + ch * 0.18f),
            size = Size(armThick, ch * 0.22f),
            cornerRadius = CornerRadius(armThick * 0.5f, armThick * 0.5f),
          )
        }
        if (subStyle == 1 || subStyle == 2) {
          // Right upturned saguaro arm
          val rArmX = cx + unitW * 0.95f - armThick
          drawRoundRect(
            color = col,
            topLeft = Offset(stemX + stemW * 0.5f, cy + ch * 0.44f),
            size = Size(rArmX - stemX, armThick),
            cornerRadius = CornerRadius(armThick * 0.5f, armThick * 0.5f),
          )
          drawRoundRect(
            color = col,
            topLeft = Offset(rArmX, cy + ch * 0.24f),
            size = Size(armThick, ch * 0.26f),
            cornerRadius = CornerRadius(armThick * 0.5f, armThick * 0.5f),
          )
        }
      }
    }
    DinoObstacleKind.LOW_BIRD -> {
      // High-altitude DRONE with upper crimson rotor guard (impossible to jump over; must duck)
      val droneBlue = Color(0xFF2563EB)
      val rotorRed = Color(0xFFDC2626)
      val rotorY = y + h * 0.08f
      // Upper crimson rotor canopy bar
      drawRoundRect(
        color = rotorRed,
        topLeft = Offset(x - w * 0.18f, rotorY - 2.dp.toPx()),
        size = Size(w * 1.36f, 4.dp.toPx()),
        cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
      )
      // Left & right tall rotor masts
      drawLine(
        color = droneBlue,
        start = Offset(x + w * 0.18f, rotorY),
        end = Offset(x + w * 0.26f, y + h * 0.42f),
        strokeWidth = 1.8.dp.toPx(),
      )
      drawLine(
        color = droneBlue,
        start = Offset(x + w * 0.82f, rotorY),
        end = Offset(x + w * 0.74f, y + h * 0.42f),
        strokeWidth = 1.8.dp.toPx(),
      )
      // Main rounded drone pod
      val podTop = y + h * 0.38f
      val podH = h * 0.62f
      drawRoundRect(
        color = droneBlue,
        topLeft = Offset(x + w * 0.06f, podTop),
        size = Size(w * 0.88f, podH),
        cornerRadius = CornerRadius(5.dp.toPx(), 5.dp.toPx()),
      )
      // Optical sensor lens on the front-left of the drone pod
      drawCircle(
        color = Color.White,
        radius = max(2.2f, podH * 0.22f),
        center = Offset(x + w * 0.28f, podTop + podH * 0.50f),
      )
    }
  }
}

@Composable
internal fun DinoVisionScenePreviewCanvas(
  @Suppress("UNUSED_PARAMETER") sceneState: DinoSceneState,
  obstacles: List<DinoObstacleInstance>,
  trackState: DinoRunnerTrackState,
  modifier: Modifier = Modifier,
) {
  val labelPaint = remember {
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
      textAlign = Paint.Align.CENTER
    }
  }
  Canvas(modifier = modifier) {
    val scaleX = size.width / DINO_TRACK_WIDTH
    val vUnitScale = min(scaleX, (size.height * 0.78f) / 68f)
    val groundY = size.height * 0.80f

    // Exact same sky, ground, parallax clouds, and layered mountains as the live game canvas
    drawRect(color = Color(0xFFF8FAFC), size = Size(size.width, groundY))
    drawRect(
      color = Color(0xFFF1F5F9),
      topLeft = Offset(0f, groundY),
      size = Size(size.width, size.height - groundY),
    )
    drawDinoParallaxBackdrop(
      groundY = groundY,
      scaleX = scaleX,
      stridePhase = trackState.stridePhase,
    )

    // 16x4 ViT Patch Grid overlay lines
    for (col in 1 until 16) {
      val gx = size.width * (col / 16f)
      drawLine(
        color = Color(0xFF64748B).copy(alpha = 0.16f),
        start = Offset(gx, 0f),
        end = Offset(gx, size.height),
        strokeWidth = 0.8.dp.toPx(),
      )
    }
    for (row in 1 until 4) {
      val gy = size.height * (row / 4f)
      drawLine(
        color = Color(0xFF64748B).copy(alpha = 0.16f),
        start = Offset(0f, gy),
        end = Offset(size.width, gy),
        strokeWidth = 0.8.dp.toPx(),
      )
    }

    drawLine(
      color = Color(0xFF64748B),
      start = Offset(0f, groundY),
      end = Offset(size.width, groundY),
      strokeWidth = 1.5.dp.toPx(),
    )

    // Render live obstacles on the 768x192 preview canvas with 1:1 uniform scale
    labelPaint.textSize = 6.5.sp.toPx()
    for (obs in obstacles) {
      val obsW = obs.kind.widthPx * vUnitScale
      val obsH = obs.kind.heightPx * vUnitScale
      val obsX = (obs.x + obs.kind.widthPx * 0.5f) * scaleX - obsW * 0.5f
      val obsY = groundY - obsH - (obs.kind.yOffsetFromGround * vUnitScale)
      drawObstacleGraphic(
        kind = obs.kind,
        topLeft = Offset(obsX, obsY),
        obsSize = Size(obsW, obsH),
        groundY = groundY,
        stridePhase = trackState.stridePhase,
        labelPaint = labelPaint,
        showLabel = false,
        variantSeed = obs.id.toInt(),
      )
    }

    // Render Dino on the left of the 768x192 preview canvas with 1:1 uniform scale
    val dinoW = (if (trackState.isDucking) DINO_WIDTH * 1.28f else DINO_WIDTH * 1.08f) * vUnitScale
    val dinoH =
      (if (trackState.isDucking) DINO_DUCKING_HEIGHT else DINO_STANDING_HEIGHT) * vUnitScale
    val dinoX = (DINO_X + DINO_WIDTH * 0.5f) * scaleX - dinoW * 0.5f
    val dinoBottomY = groundY - (trackState.dinoY * vUnitScale)
    drawDinoCharacter(
      topLeft = Offset(dinoX, dinoBottomY - dinoH),
      dinoSize = Size(dinoW, dinoH),
      color = Color(0xFF0D9488),
      isDucking = trackState.isDucking,
      isAirborne = trackState.dinoY > 1f,
      isSprinting = trackState.isSprinting,
      stridePhase = trackState.stridePhase,
    )
  }
}

/** Lane HUD: lane label chip and cleared / hit counters. */
@Composable
private fun DinoHandheldHud(laneTitle: String, clearedCount: Int, hitCount: Int) {
  val hudInk = Color(0xFF0F172A)
  val clearedCd = stringResource(R.string.dino_game_cleared_cd, clearedCount)
  val hitsCd = stringResource(R.string.dino_game_hits_cd, hitCount)
  Box(modifier = Modifier.fillMaxSize()) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      // Same style as the Live AI Decision latency / backend chip (labelMedium, fully rounded).
      NeutralInfoChip(
        text = laneTitle,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
      )
      Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          modifier = Modifier.clearAndSetSemantics { contentDescription = clearedCd },
        ) {
          Icon(
            imageVector = Icons.Outlined.Check,
            contentDescription = null,
            tint = hudInk,
            modifier = Modifier.size(18.dp),
          )
          Text(
            text = "$clearedCount",
            style = dinoMonoTextStyle(MaterialTheme.typography.labelMedium),
            color = hudInk,
          )
        }
        Row(
          verticalAlignment = Alignment.CenterVertically,
          modifier = Modifier.clearAndSetSemantics { contentDescription = hitsCd },
        ) {
          Icon(
            imageVector = Icons.Outlined.Close,
            contentDescription = null,
            tint = hudInk,
            modifier = Modifier.size(18.dp),
          )
          Text(
            text = "$hitCount",
            style = dinoMonoTextStyle(MaterialTheme.typography.labelMedium),
            color = hudInk,
          )
        }
      }
    }
  }
}

/**
 * Subtle LCD look over a Dino lane: 1dp horizontal scanlines every 3dp (Black 6% over the backlit
 * light lane canvas in both themes) and a brief (~120ms: first 7 of 18 crash ticks) white flash on
 * a hit. The scanline path is built once per size (`drawWithCache`) and the hit state is read in
 * the draw phase, so per-frame game updates only redraw.
 */
@Composable
private fun Modifier.dinoLcdScanlines(isHit: Boolean): Modifier {
  val lineColor = Color.Black.copy(alpha = 0.06f)
  val hitState = rememberUpdatedState(isHit)
  val scanlines =
    remember(lineColor) {
      Modifier.drawWithCache {
        val step = 3.dp.toPx()
        val line = 1.dp.toPx()
        val path = Path()
        var y = 0f
        while (y < size.height) {
          path.addRect(Rect(0f, y, size.width, y + line))
          y += step
        }
        onDrawWithContent {
          drawContent()
          drawPath(path, color = lineColor)
          if (hitState.value) drawRect(color = Color.White.copy(alpha = 0.35f))
        }
      }
    }
  return this.then(scanlines)
}
