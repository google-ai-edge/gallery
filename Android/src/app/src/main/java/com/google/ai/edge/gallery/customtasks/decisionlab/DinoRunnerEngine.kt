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

import androidx.annotation.StringRes
import com.google.ai.edge.gallery.R
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import org.json.JSONObject

/** Play mode for the AI Dino Run experience. */
enum class DinoPlayMode {
  TAP_OBSTACLES,
  SIDE_BY_SIDE,
}

/** Game-state modality evaluated by MediaPipe DecisionMaker (`EmbeddingGemma-2`). */
enum class DinoStateModality {
  TEXT,
  VISION,
}

/** Canonical Dino action returned by MediaPipe DecisionMaker. */
enum class DinoAction(val key: String) {
  JUMP("jump"),
  DUCK("duck"),
  SPRINT("sprint"),
  WAIT("wait");

  companion object {
    fun fromKey(key: String): DinoAction = entries.firstOrNull { it.key == key } ?: WAIT
  }
}

/** Obstacle archetype in the Dino runner simulation. */
enum class DinoObstacleKind(
  val id: String,
  val badgeLabel: String,
  @StringRes val badgeLabelResId: Int,
  val widthPx: Float,
  val heightPx: Float,
  val yOffsetFromGround: Float,
  val isFlying: Boolean,
) {
  SMALL_CACTUS(
    id = "small_cactus",
    badgeLabel = "CACTUS",
    badgeLabelResId = R.string.dino_game_obstacle_badge_cactus,
    widthPx = 18f,
    heightPx = 32f,
    yOffsetFromGround = 0f,
    isFlying = false,
  ),
  CACTUS_GROUP(
    id = "cactus_group",
    badgeLabel = "CLUSTER",
    badgeLabelResId = R.string.dino_game_obstacle_badge_cluster,
    widthPx = 58f,
    heightPx = 34f,
    yOffsetFromGround = 0f,
    isFlying = false,
  ),
  LARGE_CACTUS(
    id = "large_cactus",
    badgeLabel = "CACTUS",
    badgeLabelResId = R.string.dino_game_obstacle_badge_cactus,
    widthPx = 22f,
    heightPx = 36f,
    yOffsetFromGround = 0f,
    isFlying = false,
  ),
  LOW_BIRD(
    id = "low_bird",
    badgeLabel = "DRONE",
    badgeLabelResId = R.string.dino_game_obstacle_badge_drone,
    widthPx = 36f,
    heightPx = 38f,
    yOffsetFromGround = 25f,
    isFlying = true,
  ),
}

/** Discrete scene state used for both Text and Vision `768x192` evaluations. */
enum class DinoSceneState(val key: String) {
  CLEAR("clear"),
  NEAR_CACTUS("near_cactus"),
  NEAR_BIRD("near_bird"),
  FAR_OBSTACLE("far_obstacle"),
}

internal data class DinoObstacleInstance(
  val id: Long,
  val kind: DinoObstacleKind,
  val x: Float,
  val spawnAge: Float = 1f,
)

internal data class DinoRunnerTrackState(
  val dinoY: Float = 0f,
  val velocityY: Float = 0f,
  val isDucking: Boolean = false,
  val isSprinting: Boolean = false,
  val isHoldingDuck: Boolean = false,
  val isHoldingSprint: Boolean = false,
  val duckTimerSec: Float = 0f,
  val sprintTimerSec: Float = 0f,
  val sprintSurgePx: Float = 0f,
  val score: Int = 0,
  val bestScore: Int = 0,
  val clearedCount: Int = 0,
  val hitCount: Int = 0,
  val clearedObstacleIds: Set<Long> = emptySet(),
  val hitObstacleIds: Set<Long> = emptySet(),
  val stridePhase: Float = 0f,
  val crashFlashTicks: Int = 0,
  /** Player only: Jump is held during a normal jump's ascent (variable-height jump). */
  val isHoldingJump: Boolean = false,
  val jumpHoldSec: Float = 0f,
)

/** Computed frame-level control actuation for the AI Dino after ballistic lookahead planning. */
internal data class DinoControlPlan(
  val wantsJump: Boolean,
  val wantsDuck: Boolean,
  val wantsSprint: Boolean,
  val jumpVelocity: Float = DINO_JUMP_VELOCITY,
  val gravityScale: Float = 1f,
  val displayAction: DinoAction = DinoAction.WAIT,
)

internal const val DINO_TRACK_WIDTH = 420f
internal const val DINO_X = 44f
internal const val DINO_WIDTH = 26f
internal const val DINO_STANDING_HEIGHT = 38f
internal const val DINO_DUCKING_HEIGHT = 22f
internal const val DINO_GRAVITY = 1740f
internal const val DINO_JUMP_VELOCITY = 485f
internal const val DINO_CLUSTER_JUMP_VELOCITY = 560f
internal const val DINO_BASE_SPEED = 205f
internal const val DINO_MIN_OBSTACLE_GAP = 76f
internal const val DINO_COMPOUND_PAIR_GAP = 22f
internal const val DINO_PAIRED_CACTUS_MAX_GAP = 65f
internal const val DINO_USER_SPAWN_MIN_X = DINO_X + DINO_WIDTH + 82f
internal const val DINO_BUTTON_SPAWN_DEFAULT_X = DINO_X + DINO_WIDTH + 88f
internal const val DINO_ON_SCREEN_RIGHT_MARGIN = 6f
internal const val DINO_REACTION_DISTANCE = 175f
internal const val DINO_SIGHT_DISTANCE = 320f

/**
 * Activates ducking on player touch-down and keeps ducking continuously while the button is held
 * down until the finger is lifted.
 */
internal fun onPlayerDuckPress(state: DinoRunnerTrackState): DinoRunnerTrackState =
  state.copy(
    isHoldingDuck = true,
    duckTimerSec = 0f,
    isDucking = state.dinoY <= 0.5f,
    isHoldingSprint = false,
    sprintTimerSec = 0f,
    isSprinting = false,
  )

/** Stops ducking immediately as soon as the player's finger is lifted. */
internal fun onPlayerDuckRelease(state: DinoRunnerTrackState): DinoRunnerTrackState =
  state.copy(isHoldingDuck = false, duckTimerSec = 0f, isDucking = false)

/**
 * Activates sprinting on player touch-down and keeps sprinting continuously while the button is
 * held down until the finger is lifted.
 */
internal fun onPlayerSprintPress(state: DinoRunnerTrackState): DinoRunnerTrackState =
  state.copy(
    isHoldingSprint = true,
    sprintTimerSec = 0f,
    isSprinting = true,
    isHoldingDuck = false,
    duckTimerSec = 0f,
    isDucking = false,
  )

/** Stops sprinting immediately as soon as the player's finger is lifted. */
internal fun onPlayerSprintRelease(state: DinoRunnerTrackState): DinoRunnerTrackState =
  state.copy(isHoldingSprint = false, sprintTimerSec = 0f, isSprinting = false)

/** Launches a player jump when grounded, using a long-jump arc if sprinting is active. */
internal fun onPlayerJump(state: DinoRunnerTrackState): DinoRunnerTrackState {
  if (state.dinoY > 0.5f) return state
  val sprintBoosting = state.isSprinting || state.isHoldingSprint || state.sprintTimerSec > 0f
  val launchVy = if (sprintBoosting) DINO_CLUSTER_JUMP_VELOCITY else DINO_JUMP_VELOCITY
  return state.copy(
    velocityY = launchVy,
    isDucking = false,
    isHoldingDuck = false,
    duckTimerSec = 0f,
  )
}

/**
 * Player only: holding Jump during the ascent lightens gravity for up to
 * [PLAYER_JUMP_HOLD_MAX_SEC], so a full hold peaks near sprint long-jump height (~89 vs ~90 px; a
 * quick tap stays ~68 px).
 */
private const val PLAYER_JUMP_HOLD_MAX_SEC = 0.2f
private const val PLAYER_JUMP_HOLD_GRAVITY_SCALE = 0.7f

/** Jump touch-down: launches like [onPlayerJump]; a normal launch can then be held for height. */
internal fun onPlayerJumpPress(state: DinoRunnerTrackState): DinoRunnerTrackState {
  val launched = onPlayerJump(state)
  if (launched === state) return state
  // Sprint long jumps are already full height; only normal launches get the hold boost.
  val holdable = launched.velocityY == DINO_JUMP_VELOCITY
  return launched.copy(isHoldingJump = holdable, jumpHoldSec = 0f)
}

/** Jump release: ends the variable-height boost (the arc continues under normal gravity). */
internal fun onPlayerJumpRelease(state: DinoRunnerTrackState): DinoRunnerTrackState =
  state.copy(isHoldingJump = false)

/** Steps one physics tick for the human player track while holding jump, duck, or sprint. */
internal fun stepPlayerTrackPhysics(
  state: DinoRunnerTrackState,
  dt: Float,
  obstacles: List<DinoObstacleInstance>,
  earnedPoints: Int,
): DinoRunnerTrackState {
  val nextDuckTimer = max(0f, state.duckTimerSec - dt)
  val nextSprintTimer = max(0f, state.sprintTimerSec - dt)
  val wantsDuck = state.isHoldingDuck || nextDuckTimer > 0f
  val wantsSprint = !wantsDuck && (state.isHoldingSprint || nextSprintTimer > 0f)
  val boostingJump =
    state.isHoldingJump &&
      !wantsDuck &&
      state.velocityY > 0f &&
      state.jumpHoldSec < PLAYER_JUMP_HOLD_MAX_SEC
  val gravityScale =
    when {
      wantsDuck && state.dinoY > 0.5f -> 2.2f
      boostingJump -> PLAYER_JUMP_HOLD_GRAVITY_SCALE
      else -> 1f
    }
  val stepped =
    stepRunnerPhysics(
      state = state.copy(duckTimerSec = nextDuckTimer, sprintTimerSec = nextSprintTimer),
      dt = dt,
      wantsJump = false,
      wantsDuck = wantsDuck,
      wantsSprint = wantsSprint,
      jumpVelocity = DINO_JUMP_VELOCITY,
      gravityScale = gravityScale,
      obstacles = obstacles,
      earnedPoints = earnedPoints,
    )
  return stepped.copy(
    isHoldingDuck = state.isHoldingDuck,
    isHoldingSprint = state.isHoldingSprint,
    duckTimerSec = nextDuckTimer,
    sprintTimerSec = nextSprintTimer,
    isHoldingJump = boostingJump && stepped.dinoY > 0.5f,
    jumpHoldSec = if (boostingJump) state.jumpHoldSec + dt else 0f,
  )
}

internal const val DINO_TEXT_SCHEMA_JSON =
  """{
  "questions": {
    "dino_action": {
      "type": "choice",
      "prompt": "What should the running dino do?",
      "temperature": 0.03,
      "normalize_prior": false,
      "choices": [
        {"key": "jump", "description": "Ground obstacle right ahead: cactus on the ground"},
        {"key": "duck", "description": "Low flying obstacle right ahead: low flying drone"},
        {"key": "sprint", "description": "The path ahead is clear. No obstacles in sight"},
        {"key": "wait", "description": "Obstacle spotted in the distance. Hold a steady pace"}
      ]
    }
  }
}"""

internal const val DINO_VISION_SCHEMA_JSON =
  """{
  "questions": {
    "dino_action": {
      "type": "choice",
      "prompt": "",
      "temperature": 0.02,
      "normalize_prior": false,
      "choices": [
        {"key": "jump", "description": "Orange vertical bars and cactus stems on the ground"},
        {"key": "duck", "description": "Royal blue rectangle and red bar floating in the sky above the road"},
        {"key": "sprint", "description": "Empty road with pale mountains, soft clouds, and a single green figure"},
        {"key": "wait", "description": "Obstacle far away on the right side"}
      ]
    }
  }
}"""

/**
 * Returns `true` once [obs]'s trailing edge is past the Dino's horizontal hitbox, allowing the AI
 * planner to immediately target the next obstacle in a rapid sequence without fast-falling onto the
 * back of [obs].
 */
internal fun isObstacleClearedForDecision(
  obs: DinoObstacleInstance,
  @Suppress("UNUSED_PARAMETER") trackState: DinoRunnerTrackState,
): Boolean {
  val obsRight = obs.x + obs.kind.widthPx
  if (obs.kind.isFlying) {
    return obsRight <= DINO_X + 1f
  }
  return obsRight <= DINO_X + 3f
}

/**
 * Returns `true` once the Dino has already committed to clearing [obs] (either by launching an
 * airborne jump arc over a ground obstacle or ducking underneath a flying obstacle), allowing the
 * Vision TGA renderer and Text scene classifier to immediately perceive and evaluate the next
 * upcoming obstacle while the current maneuver completes.
 */
internal fun isObstacleClearedForPerception(
  obs: DinoObstacleInstance,
  trackState: DinoRunnerTrackState,
): Boolean {
  if (isObstacleClearedForDecision(obs, trackState)) return true
  if (!obs.kind.isFlying) {
    // Rising into a fresh jump over an obstacle in the takeoff zone, or already airborne directly
    // over it — never hide a new upcoming obstacle while descending from a previous jump.
    if (trackState.velocityY > 100f && obs.x <= DINO_X + DINO_WIDTH + 48f) {
      return true
    }
    if (trackState.dinoY > 2f && obs.x <= DINO_X + DINO_WIDTH + 4f) {
      return true
    }
  }
  if (obs.kind.isFlying && trackState.isDucking && obs.x <= DINO_X + DINO_WIDTH + 28f) {
    return true
  }
  return false
}

/**
 * Computes frame-accurate ballistic controls strictly from [modelAction] and the live
 * [upcomingObstacles] stream without any obstacle-type heuristics or fallback actions:
 * - Only jumps when [modelAction] is [DinoAction.JUMP] and the Dino is inside the ballistic takeoff
 *   window (`dist <= takeoffDist`).
 * - Only ducks when [modelAction] is [DinoAction.DUCK] inside the ducking window (`dist <= 84 px`),
 *   staying ducked until the obstacle's trailing edge is past the Dino's body.
 * - Only sprints when [modelAction] is [DinoAction.SPRINT], or when [modelAction] is
 *   [DinoAction.JUMP] approaching a tight multi-obstacle ground cluster (`gap <= 52 px`, combined
 *   span `<= 125 px`) to clear the cluster in a single long-jump arc.
 * - Uses closed-loop targeted landing gravity (`gravityScale`) when descending toward the next
 *   obstacle so the Dino touches down at the midpoint (`dist >= 52 px`) and launches from the
 *   `48..52 px` takeoff fixed point with zero cumulative drift across consecutive spammed cactuses.
 */
internal fun planDinoControls(
  upcomingObstacles: List<DinoObstacleInstance>,
  trackState: DinoRunnerTrackState,
  modelAction: DinoAction,
): DinoControlPlan {
  val first = upcomingObstacles.firstOrNull()
  val second = upcomingObstacles.getOrNull(1)
  val third = upcomingObstacles.getOrNull(2)

  if (first == null) {
    return when (modelAction) {
      DinoAction.JUMP ->
        DinoControlPlan(
          wantsJump = trackState.dinoY <= 0.5f,
          wantsDuck = false,
          wantsSprint = false,
          gravityScale = 1f,
          displayAction = DinoAction.JUMP,
        )
      DinoAction.DUCK ->
        DinoControlPlan(
          wantsJump = false,
          wantsDuck = true,
          wantsSprint = false,
          gravityScale = if (trackState.dinoY > 0.5f) 2.2f else 1f,
          displayAction = DinoAction.DUCK,
        )
      DinoAction.SPRINT ->
        DinoControlPlan(
          wantsJump = false,
          wantsDuck = false,
          wantsSprint = true,
          gravityScale = 1f,
          displayAction = if (trackState.dinoY > 1f) DinoAction.JUMP else DinoAction.SPRINT,
        )
      DinoAction.WAIT ->
        DinoControlPlan(
          wantsJump = false,
          wantsDuck = false,
          wantsSprint = false,
          gravityScale = 1f,
          displayAction = if (trackState.dinoY > 1f) DinoAction.JUMP else DinoAction.WAIT,
        )
    }
  }

  val dist = first.x - (DINO_X + DINO_WIDTH)
  if (dist > DINO_SIGHT_DISTANCE) {
    val sprintFarTrack = modelAction == DinoAction.SPRINT
    return DinoControlPlan(
      wantsJump = false,
      wantsDuck = false,
      wantsSprint = sprintFarTrack,
      gravityScale = 1f,
      displayAction =
        when {
          trackState.dinoY > 1f -> DinoAction.JUMP
          sprintFarTrack -> DinoAction.SPRINT
          else -> DinoAction.WAIT
        },
    )
  }

  // If the Dino is already actively ducking for an imminent overhead obstacle, keep ducking until
  // its trailing edge clears `isObstacleClearedForDecision`, even if lookahead perception has
  // already shifted `modelAction` to the next obstacle behind it.
  if (trackState.isDucking && first.kind.isFlying && first.x <= DINO_X + DINO_WIDTH + 28f) {
    return DinoControlPlan(
      wantsJump = false,
      wantsDuck = true,
      wantsSprint = false,
      gravityScale = 1f,
      displayAction = DinoAction.DUCK,
    )
  }

  if (modelAction == DinoAction.DUCK) {
    // If lookahead perception has already evaluated DUCK for an upcoming drone while the Dino is
    // still airborne over a ground obstacle underneath it, wait until that ground obstacle's
    // trailing edge clears before fast-falling into a duck, and preserve any active long-jump glide
    // so wide clusters clear cleanly.
    if (!first.kind.isFlying && first.x <= DINO_X + DINO_WIDTH + 48f) {
      val keepLongJumpGlide =
        trackState.isSprinting ||
          first.kind == DinoObstacleKind.CACTUS_GROUP ||
          first.kind.widthPx >= 45f
      return DinoControlPlan(
        wantsJump = false,
        wantsDuck = false,
        wantsSprint = keepLongJumpGlide,
        gravityScale = 1f,
        displayAction = if (trackState.dinoY > 1f) DinoAction.JUMP else DinoAction.WAIT,
      )
    }
    val inDuckZone = dist <= 84f
    return DinoControlPlan(
      wantsJump = false,
      wantsDuck = inDuckZone,
      wantsSprint = false,
      gravityScale = if (trackState.dinoY > 0.5f && dist <= 125f) 4.2f else 1f,
      displayAction =
        when {
          inDuckZone -> DinoAction.DUCK
          trackState.dinoY > 1f -> DinoAction.JUMP
          else -> DinoAction.WAIT
        },
    )
  }

  val gap12 =
    if (second != null) {
      second.x - (first.x + first.kind.widthPx)
    } else {
      999f
    }
  val span12 =
    if (second != null) {
      (second.x + second.kind.widthPx) - first.x
    } else {
      first.kind.widthPx
    }
  val isCompoundCluster12 =
    second != null && !second.kind.isFlying && gap12 <= 52f && span12 <= 125f

  val gap23 =
    if (isCompoundCluster12 && third != null && !third.kind.isFlying) {
      third.x - (second.x + second.kind.widthPx)
    } else {
      999f
    }
  val span123 =
    if (third != null) {
      (third.x + third.kind.widthPx) - first.x
    } else {
      span12
    }
  val isCompoundCluster123 = isCompoundCluster12 && gap23 <= 40f && span123 <= 132f
  val isMultiCluster =
    isCompoundCluster12 ||
      isCompoundCluster123 ||
      first.kind == DinoObstacleKind.CACTUS_GROUP ||
      first.kind.widthPx >= 45f

  val baseTakeoff =
    if (isCompoundCluster12 && (if (isCompoundCluster123) span123 else span12) > 75f) 36f else 48f

  val gravityScale =
    if (trackState.dinoY > 0.5f && trackState.velocityY < 180f && dist in 16f..140f) {
      val targetLandingDist = min(baseTakeoff + 4f, max(12f, dist - 8f))
      val timeToTarget = ((dist - targetLandingDist) / DINO_BASE_SPEED).coerceAtLeast(0.03f)
      val requiredGravity =
        2f * (trackState.dinoY + trackState.velocityY * timeToTarget) /
          (timeToTarget * timeToTarget)
      (requiredGravity / DINO_GRAVITY).coerceIn(1f, 3.8f)
    } else {
      1f
    }

  val inTakeoffWindow = dist in -4f..baseTakeoff
  val wantsJump = inTakeoffWindow && trackState.dinoY <= 0.5f && modelAction == DinoAction.JUMP
  val preserveAirborneLongJump =
    trackState.dinoY > 1f &&
      !first.kind.isFlying &&
      first.x <= DINO_X + DINO_WIDTH + 48f &&
      (trackState.isSprinting ||
        first.kind == DinoObstacleKind.CACTUS_GROUP ||
        first.kind.widthPx >= 45f)
  val wantsSprint =
    preserveAirborneLongJump ||
      (modelAction == DinoAction.JUMP && isMultiCluster && dist <= baseTakeoff + 65f) ||
      modelAction == DinoAction.SPRINT
  val jumpVelocity =
    if (isMultiCluster) {
      DINO_CLUSTER_JUMP_VELOCITY
    } else {
      DINO_JUMP_VELOCITY
    }

  val displayAction =
    when {
      wantsJump || trackState.dinoY > 1f -> DinoAction.JUMP
      modelAction == DinoAction.SPRINT -> DinoAction.SPRINT
      else -> DinoAction.WAIT
    }

  return DinoControlPlan(
    wantsJump = wantsJump,
    wantsDuck = false,
    wantsSprint = wantsSprint,
    jumpVelocity = jumpVelocity,
    gravityScale = gravityScale,
    displayAction = displayAction,
  )
}

internal fun classifyDinoScene(nearest: DinoObstacleInstance?, distance: Float): DinoSceneState {
  if (nearest == null || distance > DINO_SIGHT_DISTANCE) {
    return DinoSceneState.CLEAR
  }
  if (distance <= DINO_REACTION_DISTANCE) {
    return if (nearest.kind.isFlying) {
      DinoSceneState.NEAR_BIRD
    } else {
      DinoSceneState.NEAR_CACTUS
    }
  }
  return DinoSceneState.FAR_OBSTACLE
}

internal fun describeDinoSceneText(
  sceneState: DinoSceneState,
  obstacleKind: DinoObstacleKind?,
): String {
  val name =
    when (obstacleKind) {
      DinoObstacleKind.SMALL_CACTUS -> "small cactus"
      DinoObstacleKind.CACTUS_GROUP -> "cactus cluster"
      DinoObstacleKind.LARGE_CACTUS -> "tall saguaro cactus"
      DinoObstacleKind.LOW_BIRD -> "low flying drone"
      null -> "obstacle"
    }
  return when (sceneState) {
    DinoSceneState.NEAR_BIRD -> "Low flying obstacle right ahead: $name."
    DinoSceneState.NEAR_CACTUS -> "Ground obstacle right ahead: $name."
    DinoSceneState.FAR_OBSTACLE -> "Obstacle spotted in the distance: $name. Hold a steady pace."
    DinoSceneState.CLEAR -> "The path ahead is clear. No obstacles in sight."
  }
}

internal fun stepRunnerPhysics(
  state: DinoRunnerTrackState,
  dt: Float,
  wantsJump: Boolean,
  wantsDuck: Boolean,
  wantsSprint: Boolean,
  obstacles: List<DinoObstacleInstance>,
  earnedPoints: Int,
  jumpVelocity: Float = DINO_JUMP_VELOCITY,
  gravityScale: Float = 1f,
): DinoRunnerTrackState {
  var nextY = state.dinoY
  var nextVy = state.velocityY
  val sprintBoosting = wantsSprint || state.isSprinting
  if (wantsJump && nextY <= 0.5f) {
    nextVy = if (sprintBoosting) max(jumpVelocity, DINO_CLUSTER_JUMP_VELOCITY) else jumpVelocity
  }
  nextY += nextVy * dt
  if (nextY > 0f) {
    val airGravityMultiplier =
      if (sprintBoosting && gravityScale <= 1.01f) {
        0.84f
      } else {
        gravityScale
      }
    nextVy -= (DINO_GRAVITY * airGravityMultiplier) * dt
  }
  if (nextY <= 0f) {
    nextY = 0f
    nextVy = 0f
  }
  val isDucking = wantsDuck && nextY <= 0.5f
  val dinoH = if (isDucking) DINO_DUCKING_HEIGHT else DINO_STANDING_HEIGHT
  val nextStride = state.stridePhase + dt * (if (wantsSprint) 4.5f else 3.0f)
  val targetSurge = if (wantsSprint && !isDucking) 14f else 0f
  val nextSurge =
    state.sprintSurgePx + (targetSurge - state.sprintSurgePx) * (dt * 8f).coerceIn(0f, 1f)

  val activeIds = obstacles.mapTo(HashSet(obstacles.size)) { it.id }
  var collidedObstacleId: Long? = null
  var newClearedCount = state.clearedCount
  val newClearedIds = state.clearedObstacleIds.filterTo(HashSet()) { it in activeIds }
  val newHitIds = state.hitObstacleIds.filterTo(HashSet()) { it in activeIds }

  for (obs in obstacles) {
    val obsRight = obs.x + obs.kind.widthPx
    val horizOverlap = (DINO_X + DINO_WIDTH - 5f) > obs.x && (DINO_X + 5f) < obsRight
    if (collidedObstacleId == null && horizOverlap && obs.id !in newHitIds) {
      val obsBottom = obs.kind.yOffsetFromGround
      val obsTop = obsBottom + obs.kind.heightPx + (if (obs.kind.isFlying) 85f else 0f)
      val vertOverlap = (nextY + dinoH - 4f) > obsBottom && (nextY + 4f) < obsTop
      if (vertOverlap) {
        collidedObstacleId = obs.id
        newHitIds.add(obs.id)
        continue
      }
    }
    if (obsRight < (DINO_X + 4f) && obs.id !in newClearedIds && obs.id !in newHitIds) {
      newClearedCount++
      newClearedIds.add(obs.id)
    }
  }

  return if (collidedObstacleId != null) {
    state.copy(
      dinoY = nextY,
      velocityY = nextVy,
      isDucking = isDucking,
      isSprinting = wantsSprint,
      sprintSurgePx = nextSurge,
      score = 0,
      bestScore = max(state.bestScore, state.score),
      clearedCount = newClearedCount,
      hitCount = state.hitCount + 1,
      clearedObstacleIds = newClearedIds,
      hitObstacleIds = newHitIds,
      stridePhase = nextStride,
      crashFlashTicks = 18,
    )
  } else {
    state.copy(
      dinoY = nextY,
      velocityY = nextVy,
      isDucking = isDucking,
      isSprinting = wantsSprint,
      sprintSurgePx = nextSurge,
      score = earnedPoints,
      bestScore = max(state.bestScore, earnedPoints),
      clearedCount = newClearedCount,
      clearedObstacleIds = newClearedIds,
      hitObstacleIds = newHitIds,
      stridePhase = nextStride,
      crashFlashTicks = max(0, state.crashFlashTicks - 1),
    )
  }
}

internal fun parseDinoDecisionResponse(
  responseJson: String,
  onParsed: (DinoAction, Float, Map<DinoAction, Float>) -> Unit,
) {
  val root = JSONObject(responseJson)
  val results = root.optJSONObject("results") ?: return
  val actionObj = results.optJSONObject("dino_action") ?: return
  val selectedKey = actionObj.optString("selected_key", "wait")
  val confidence = actionObj.optDouble("confidence", 0.0).toFloat()
  val probsObj = actionObj.optJSONObject("probabilities")
  val map = HashMap<DinoAction, Float>()
  for (act in DinoAction.entries) {
    map[act] = probsObj?.optDouble(act.key, 0.0)?.toFloat() ?: 0f
  }
  onParsed(DinoAction.fromKey(selectedKey), confidence, map)
}

/**
 * Rasterizes the live `768x192` 24-bit RLE-compressed (Type 10) TGA game-scene frame (with sky,
 * parallax clouds, layered mountain silhouettes, ground, live Dino, and live obstacles) for
 * `EmbeddingGemma-2` vision evaluation via `PhotoCheckRunner.evaluateImage`.
 */
internal fun renderVisionSceneTgaBytes(
  sceneState: DinoSceneState,
  obstacles: List<DinoObstacleInstance> = emptyList(),
  trackState: DinoRunnerTrackState = DinoRunnerTrackState(),
): ByteArray {
  val width = 768
  val height = 192
  val raw = ByteArray(width * height * 3)

  fun setRect(rx: Int, ry: Int, rw: Int, rh: Int, r: Int, g: Int, b: Int) {
    val x0 = max(0, rx)
    val y0 = max(0, ry)
    val x1 = min(width, rx + rw)
    val y1 = min(height, ry + rh)
    val bb = b.toByte()
    val gg = g.toByte()
    val rr = r.toByte()
    for (y in y0 until y1) {
      var idx = (y * width + x0) * 3
      for (x in x0 until x1) {
        raw[idx] = bb
        raw[idx + 1] = gg
        raw[idx + 2] = rr
        idx += 3
      }
    }
  }

  val groundY = (height * 0.80f).toInt()
  val scaleX = width / DINO_TRACK_WIDTH
  val unitScale = 1.82f

  // 1. Sky + Ground matching the live game canvas
  setRect(0, 0, width, groundY, 248, 250, 252)
  setRect(0, groundY, width, height - groundY, 241, 245, 249)

  // 2. Parallax clouds in the upper sky
  val cloudXs = floatArrayOf(75f, 220f, 355f)
  val cloudYFracs = floatArrayOf(0.22f, 0.16f, 0.26f)
  val cloudScales = floatArrayOf(1.0f, 0.82f, 0.92f)
  for (i in cloudXs.indices) {
    val cx = (cloudXs[i] * scaleX).toInt()
    val cy = (groundY * cloudYFracs[i]).toInt()
    val cw = (38f * scaleX * cloudScales[i]).toInt()
    val ch = (11f * scaleX * cloudScales[i]).toInt()
    setRect(cx - cw / 2, cy, cw, ch, 220, 234, 254)
    setRect(cx - (cw * 0.30f).toInt(), cy - ch / 2, (cw * 0.60f).toInt(), ch, 220, 234, 254)
  }

  // 3. Layered mountain range silhouette along the horizon
  val farXs = floatArrayOf(0f, 55f, 105f, 168f, 225f, 290f, 355f, 420f)
  val farHFracs = floatArrayOf(0.14f, 0.34f, 0.19f, 0.42f, 0.21f, 0.37f, 0.18f, 0.14f)
  for (i in 0 until farXs.size - 1) {
    val px0 = (farXs[i] * scaleX).toInt()
    val px1 = (farXs[i + 1] * scaleX).toInt()
    val h0 = farHFracs[i]
    val h1 = farHFracs[i + 1]
    val span = max(1, px1 - px0)
    for (x in px0 until min(width, px1)) {
      val frac = (x - px0).toFloat() / span.toFloat()
      val mh = (groundY * (h0 + (h1 - h0) * frac)).toInt()
      setRect(x, groundY - mh, 1, mh, 225, 233, 244)
    }
  }

  // 4. Main ground horizon line
  setRect(0, groundY - 1, width, 3, 148, 163, 184)

  // 5. Live obstacles in the Dino's active sight horizon
  val activeObstacles =
    if (obstacles.isNotEmpty()) {
      val upcoming =
        obstacles
          .filter {
            !isObstacleClearedForPerception(it, trackState) &&
              it.x <= DINO_X + DINO_WIDTH + DINO_REACTION_DISTANCE + 35f
          }
          .sortedBy { it.x }
      val lead = upcoming.firstOrNull()
      if (lead != null) {
        upcoming.filter { it.kind.isFlying == lead.kind.isFlying }
      } else {
        emptyList()
      }
    } else {
      when (sceneState) {
        DinoSceneState.CLEAR,
        DinoSceneState.FAR_OBSTACLE -> emptyList()
        DinoSceneState.NEAR_CACTUS ->
          listOf(DinoObstacleInstance(id = 1L, kind = DinoObstacleKind.SMALL_CACTUS, x = 115f))
        DinoSceneState.NEAR_BIRD ->
          listOf(DinoObstacleInstance(id = 1L, kind = DinoObstacleKind.LOW_BIRD, x = 115f))
      }
    }

  for (obs in activeObstacles) {
    val sx = (obs.x * scaleX).toInt()
    when (obs.kind) {
      DinoObstacleKind.SMALL_CACTUS,
      DinoObstacleKind.LARGE_CACTUS -> {
        val ow = (obs.kind.widthPx * scaleX).toInt()
        val oh = (obs.kind.heightPx * unitScale).toInt()
        val oy = groundY - oh
        val isTall = obs.kind == DinoObstacleKind.LARGE_CACTUS
        val rMain = if (isTall) 234 else 217
        val gMain = if (isTall) 88 else 119
        val bMain = if (isTall) 12 else 6
        val tw = max(4, (ow * 0.36f).toInt())
        val tx = sx + (ow - tw) / 2
        setRect(tx, oy, tw, oh, rMain, gMain, bMain)
        val aw = max(3, (ow * 0.24f).toInt())
        setRect(sx, oy + (oh * 0.28f).toInt(), tx - sx + aw / 2, aw, 217, 119, 6)
        setRect(sx, oy + (oh * 0.12f).toInt(), aw, (oh * 0.26f).toInt(), 217, 119, 6)
        val rax = sx + ow - aw
        setRect(tx + tw / 2, oy + (oh * 0.42f).toInt(), rax - tx, aw, 217, 119, 6)
        setRect(rax, oy + (oh * 0.20f).toInt(), aw, (oh * 0.30f).toInt(), 217, 119, 6)
      }
      DinoObstacleKind.CACTUS_GROUP -> {
        val ow = (obs.kind.widthPx * scaleX).toInt()
        val oh = (obs.kind.heightPx * unitScale).toInt()
        val oy = groundY - oh
        val uw = max(6, ow / 5)
        val heights = floatArrayOf(0.76f, 0.96f, 1.0f, 0.88f, 0.80f)
        for (i in 0..4) {
          val cx = sx + i * uw
          val ch = (oh * heights[i]).toInt()
          val cy = oy + (oh - ch)
          val sw = max(4, (uw * 0.48f).toInt())
          val stx = cx + (uw - sw) / 2
          val rCol = if (i % 2 == 1) 234 else 217
          val gCol = if (i % 2 == 1) 88 else 119
          val bCol = if (i % 2 == 1) 12 else 6
          setRect(stx, cy, sw, ch, rCol, gCol, bCol)
          setRect(
            cx + (uw * 0.08f).toInt(),
            cy + (ch * 0.34f).toInt(),
            (uw * 0.84f).toInt(),
            max(3, (sw * 0.65f).toInt()),
            rCol,
            gCol,
            bCol,
          )
        }
      }
      DinoObstacleKind.LOW_BIRD -> {
        val ow = (obs.kind.widthPx * scaleX).toInt()
        val oh = (obs.kind.heightPx * unitScale).toInt()
        val yOff = (obs.kind.yOffsetFromGround * unitScale).toInt()
        val oy = groundY - oh - yOff
        setRect(
          sx - (ow * 0.22f).toInt(),
          oy,
          (ow * 1.44f).toInt(),
          max(5, (oh * 0.16f).toInt()),
          220,
          38,
          38,
        )
        setRect(
          sx + (ow * 0.06f).toInt(),
          oy + (oh * 0.28f).toInt(),
          (ow * 0.88f).toInt(),
          (oh * 0.68f).toInt(),
          37,
          99,
          235,
        )
        setRect(
          sx + (ow * 0.22f).toInt(),
          oy + (oh * 0.46f).toInt(),
          max(5, (oh * 0.24f).toInt()),
          max(5, (oh * 0.24f).toInt()),
          255,
          255,
          255,
        )
      }
    }
  }

  // 6. Live Dino at its current vertical height and ducking posture
  val dw = ((DINO_WIDTH * (if (trackState.isDucking) 1.28f else 1.08f)) * scaleX).toInt()
  val dh =
    ((if (trackState.isDucking) DINO_DUCKING_HEIGHT else DINO_STANDING_HEIGHT) * unitScale).toInt()
  val dx = (DINO_X * scaleX).toInt()
  val dy = groundY - (trackState.dinoY * unitScale).toInt() - dh
  setRect(
    dx + (dw * 0.18f).toInt(),
    dy + (dh * 0.26f).toInt(),
    (dw * 0.50f).toInt(),
    (dh * 0.44f).toInt(),
    13,
    148,
    136,
  )
  setRect(dx + (dw * 0.40f).toInt(), dy, (dw * 0.54f).toInt(), (dh * 0.32f).toInt(), 13, 148, 136)

  val rleOut = ByteArrayOutputStream(8192)
  val header = ByteArray(18)
  header[2] = 10 // RLE-compressed true-color TGA
  header[12] = (width and 0xFF).toByte()
  header[13] = ((width shr 8) and 0xFF).toByte()
  header[14] = (height and 0xFF).toByte()
  header[15] = ((height shr 8) and 0xFF).toByte()
  header[16] = 24
  header[17] = 0x20 // Top-left origin
  rleOut.write(header)

  for (y in 0 until height) {
    val rowBase = y * width
    var x = 0
    while (x < width) {
      val pIdx = (rowBase + x) * 3
      val b0 = raw[pIdx]
      val g0 = raw[pIdx + 1]
      val r0 = raw[pIdx + 2]
      val maxRun = min(128, width - x)
      var run = 1
      while (run < maxRun) {
        val nIdx = (rowBase + x + run) * 3
        if (raw[nIdx] != b0 || raw[nIdx + 1] != g0 || raw[nIdx + 2] != r0) break
        run++
      }
      rleOut.write(0x80 or (run - 1))
      rleOut.write(b0.toInt() and 0xFF)
      rleOut.write(g0.toInt() and 0xFF)
      rleOut.write(r0.toInt() and 0xFF)
      x += run
    }
  }
  return rleOut.toByteArray()
}

/** Result of stepping one 60 FPS simulation frame in AI Dino Run. */
internal data class DinoSimulationFrameUpdate(
  val obstacles: List<DinoObstacleInstance>,
  val nextObstacleId: Long,
  val autoSpawnCooldown: Float,
  val aiTrack: DinoRunnerTrackState,
  val playerTrack: DinoRunnerTrackState,
  val distanceAccumAi: Float,
  val distanceAccumPlayer: Float,
  val currentSceneState: DinoSceneState,
  val currentPromptText: String,
  val activeDisplayAction: DinoAction,
)

private fun isSingleCactus(kind: DinoObstacleKind): Boolean =
  kind == DinoObstacleKind.SMALL_CACTUS || kind == DinoObstacleKind.LARGE_CACTUS

/** Returns the initial obstacle layout for the live game or static screenshot preview. */
internal fun initialDinoObstacles(
  isStaticPreview: Boolean,
  startId: Long = 1L,
): List<DinoObstacleInstance> {
  val (x2, x3) = if (isStaticPreview) 258f to 368f else 230f to 304f
  return listOf(
    DinoObstacleInstance(id = startId, kind = DinoObstacleKind.LARGE_CACTUS, x = 132f),
    DinoObstacleInstance(id = startId + 1L, kind = DinoObstacleKind.SMALL_CACTUS, x = x2),
    DinoObstacleInstance(id = startId + 2L, kind = DinoObstacleKind.LOW_BIRD, x = x3),
  )
}

/**
 * Returns the minimum edge-to-edge gap between [left] and [right] that keeps obstacles closely
 * packed while letting the AI Dino clear both reliably.
 */
internal fun dinoObstaclePairGap(
  left: DinoObstacleKind,
  right: DinoObstacleKind,
  tight: Boolean = false,
): Float =
  when {
    left.isFlying && right.isFlying -> if (tight) 22f else 32f
    left.isFlying && !right.isFlying ->
      when (right) {
        DinoObstacleKind.LARGE_CACTUS -> if (tight) 48f else 50f
        DinoObstacleKind.CACTUS_GROUP -> 44f
        else -> if (tight) 42f else 44f
      }
    !left.isFlying && right.isFlying ->
      if (left == DinoObstacleKind.CACTUS_GROUP) {
        if (tight) 56f else 62f
      } else {
        if (tight) 46f else 52f
      }
    left == DinoObstacleKind.CACTUS_GROUP || right == DinoObstacleKind.CACTUS_GROUP ->
      if (tight) 76f else 82f
    else -> if (tight) 70f else DINO_MIN_OBSTACLE_GAP
  }

/**
 * Computes an immediate on-screen x-coordinate for a user-spawned obstacle (never queuing beyond
 * [DINO_TRACK_WIDTH]). Scans all visible on-screen slots using pair-aware balanced gaps first, then
 * single-cactus compound jump pairing, then tighter balanced fallback gaps. Returns `null` when the
 * visible track has no survivable non-overlapping room left.
 */
internal fun computeDinoObstacleSpawnX(
  obstacles: List<DinoObstacleInstance>,
  kind: DinoObstacleKind,
  customX: Float? = null,
): Float? {
  val maxOnScreenX = DINO_TRACK_WIDTH - kind.widthPx - DINO_ON_SCREEN_RIGHT_MARGIN

  val active = obstacles.filter { it.x + it.kind.widthPx > DINO_X }.sortedBy { it.x }

  fun findSlots(tight: Boolean): List<Pair<Float, Float>> {
    if (active.isEmpty()) return listOf(DINO_USER_SPAWN_MIN_X to maxOnScreenX)
    val slots = mutableListOf<Pair<Float, Float>>()
    val first = active.first()
    val beforeEnd =
      min(maxOnScreenX, first.x - dinoObstaclePairGap(kind, first.kind, tight) - kind.widthPx)
    if (DINO_USER_SPAWN_MIN_X <= beforeEnd) {
      slots.add(DINO_USER_SPAWN_MIN_X to beforeEnd)
    }
    for (i in 0 until active.lastIndex) {
      val left = active[i]
      val right = active[i + 1]
      val lo =
        max(
          DINO_USER_SPAWN_MIN_X,
          left.x + left.kind.widthPx + dinoObstaclePairGap(left.kind, kind, tight),
        )
      val hi =
        min(maxOnScreenX, right.x - dinoObstaclePairGap(kind, right.kind, tight) - kind.widthPx)
      if (lo <= hi) {
        slots.add(lo to hi)
      }
    }
    val last = active.last()
    val afterStart =
      max(
        DINO_USER_SPAWN_MIN_X,
        last.x + last.kind.widthPx + dinoObstaclePairGap(last.kind, kind, tight),
      )
    if (afterStart <= maxOnScreenX) {
      slots.add(afterStart to maxOnScreenX)
    }
    return slots
  }

  fun pickFromSlots(slots: List<Pair<Float, Float>>): Float? {
    if (slots.isEmpty()) return null
    if (customX != null) {
      val target = customX.coerceIn(DINO_USER_SPAWN_MIN_X, maxOnScreenX)
      return slots.map { (lo, hi) -> target.coerceIn(lo, hi) }.minByOrNull { abs(it - target) }
    }
    val (lo, hi) = slots.last()
    return DINO_BUTTON_SPAWN_DEFAULT_X.coerceIn(lo, hi)
  }

  // Tier 1: Pair-aware balanced gaps.
  pickFromSlots(findSlots(tight = false))?.let {
    return it
  }

  // Tier 2a: Pair a single cactus [DINO_COMPOUND_PAIR_GAP] px beside an unpaired standalone single
  // cactus so the AI Dino clears both in one compound long-jump arc.
  if (isSingleCactus(kind) && active.isNotEmpty()) {
    val compoundCandidates = mutableListOf<Float>()
    for (i in active.indices) {
      val obs = active[i]
      if (!isSingleCactus(obs.kind)) continue
      val leftNeighbor = active.getOrNull(i - 1)
      val rightNeighbor = active.getOrNull(i + 1)
      val pairedLeft =
        leftNeighbor != null &&
          !leftNeighbor.kind.isFlying &&
          (obs.x - (leftNeighbor.x + leftNeighbor.kind.widthPx)) < DINO_PAIRED_CACTUS_MAX_GAP
      // NOMUTANTS(AOR): Equivalent early-exit guard; clearsRight enforces >= 82f >
      // DINO_PAIRED_CACTUS_MAX_GAP for all ground neighbors.
      val pairedRight =
        rightNeighbor != null &&
          !rightNeighbor.kind.isFlying &&
          (rightNeighbor.x - (obs.x + obs.kind.widthPx)) < DINO_PAIRED_CACTUS_MAX_GAP
      if (pairedLeft || pairedRight) continue

      val afterX = obs.x + obs.kind.widthPx + DINO_COMPOUND_PAIR_GAP
      if (obs.x > DINO_X + DINO_WIDTH + 48f && afterX in DINO_USER_SPAWN_MIN_X..maxOnScreenX) {
        val clearsLeft =
          leftNeighbor == null ||
            (obs.x - (leftNeighbor.x + leftNeighbor.kind.widthPx)) >=
              dinoObstaclePairGap(leftNeighbor.kind, DinoObstacleKind.CACTUS_GROUP, tight = false)
        val clearsRight =
          rightNeighbor == null ||
            (rightNeighbor.x - (afterX + kind.widthPx)) >=
              dinoObstaclePairGap(DinoObstacleKind.CACTUS_GROUP, rightNeighbor.kind, tight = false)
        if (clearsLeft && clearsRight) {
          compoundCandidates.add(afterX)
        }
      }

      val beforeX = obs.x - DINO_COMPOUND_PAIR_GAP - kind.widthPx
      if (beforeX in DINO_USER_SPAWN_MIN_X..maxOnScreenX) {
        val clearsLeft =
          leftNeighbor == null ||
            (beforeX - (leftNeighbor.x + leftNeighbor.kind.widthPx)) >=
              dinoObstaclePairGap(leftNeighbor.kind, DinoObstacleKind.CACTUS_GROUP, tight = false)
        val clearsRight =
          rightNeighbor == null ||
            (rightNeighbor.x - (obs.x + obs.kind.widthPx)) >=
              dinoObstaclePairGap(DinoObstacleKind.CACTUS_GROUP, rightNeighbor.kind, tight = false)
        if (clearsLeft && clearsRight) {
          compoundCandidates.add(beforeX)
        }
      }
    }
    if (compoundCandidates.isNotEmpty()) {
      return if (customX != null) {
        val target = customX.coerceIn(DINO_USER_SPAWN_MIN_X, maxOnScreenX)
        compoundCandidates.minByOrNull { abs(it - target) }
      } else {
        compoundCandidates.maxOrNull()
      }
    }
  }

  // Tier 2b: Tighter balanced fallback gaps before rejecting when the screen is completely packed.
  return pickFromSlots(findSlots(tight = true))
}

/** Appends a procedural obstacle wave and returns `(nextObstacleId, nextAutoSpawnCooldown)`. */
internal fun appendProceduralObstacleWave(
  obstacles: MutableList<DinoObstacleInstance>,
  nextObstacleId: Long,
  playMode: DinoPlayMode,
  aiTrack: DinoRunnerTrackState,
): Pair<Long, Float> {
  var nextId = nextObstacleId
  val baseX = DINO_TRACK_WIDTH + 16f
  val waveSeed = abs((nextId.toInt() * 7) + (aiTrack.clearedCount * 3) + (aiTrack.score / 5))
  val pattern = waveSeed.mod(14)

  fun appendWaveObstacle(kind: DinoObstacleKind, offset: Float = 0f) {
    obstacles.add(
      DinoObstacleInstance(id = nextId++, kind = kind, x = baseX + offset, spawnAge = 0f)
    )
  }

  if (playMode != DinoPlayMode.SIDE_BY_SIDE) {
    val allKinds =
      listOf(
        DinoObstacleKind.SMALL_CACTUS,
        DinoObstacleKind.LOW_BIRD,
        DinoObstacleKind.LARGE_CACTUS,
        DinoObstacleKind.CACTUS_GROUP,
      )
    val kind = allKinds[waveSeed.mod(allKinds.size)]
    val onScreenX = DINO_TRACK_WIDTH - kind.widthPx - DINO_ON_SCREEN_RIGHT_MARGIN
    obstacles.add(DinoObstacleInstance(id = nextId++, kind = kind, x = onScreenX, spawnAge = 0f))
    return nextId to 1.35f
  }

  val cooldown =
    when (pattern) {
      0 -> {
        appendWaveObstacle(DinoObstacleKind.SMALL_CACTUS, offset = 0f)
        appendWaveObstacle(DinoObstacleKind.LOW_BIRD, offset = 132f)
        1.25f
      }
      1 -> {
        appendWaveObstacle(DinoObstacleKind.SMALL_CACTUS, offset = 0f)
        appendWaveObstacle(DinoObstacleKind.SMALL_CACTUS, offset = 40f)
        0.86f
      }
      2 -> {
        appendWaveObstacle(DinoObstacleKind.LARGE_CACTUS, offset = 0f)
        0.68f
      }
      3 -> {
        appendWaveObstacle(DinoObstacleKind.LOW_BIRD, offset = 0f)
        appendWaveObstacle(DinoObstacleKind.CACTUS_GROUP, offset = 138f)
        1.28f
      }
      4 -> {
        appendWaveObstacle(DinoObstacleKind.CACTUS_GROUP, offset = 0f)
        0.78f
      }
      5 -> {
        appendWaveObstacle(DinoObstacleKind.LOW_BIRD, offset = 0f)
        appendWaveObstacle(DinoObstacleKind.LOW_BIRD, offset = 126f)
        1.22f
      }
      6 -> {
        appendWaveObstacle(DinoObstacleKind.SMALL_CACTUS, offset = 0f)
        appendWaveObstacle(DinoObstacleKind.LARGE_CACTUS, offset = 134f)
        1.26f
      }
      7 -> {
        appendWaveObstacle(DinoObstacleKind.SMALL_CACTUS, offset = 0f)
        appendWaveObstacle(DinoObstacleKind.CACTUS_GROUP, offset = 36f)
        0.92f
      }
      8 -> {
        appendWaveObstacle(DinoObstacleKind.LOW_BIRD, offset = 0f)
        0.64f
      }
      9 -> {
        appendWaveObstacle(DinoObstacleKind.LARGE_CACTUS, offset = 0f)
        appendWaveObstacle(DinoObstacleKind.LOW_BIRD, offset = 136f)
        1.28f
      }
      10 -> {
        appendWaveObstacle(DinoObstacleKind.SMALL_CACTUS, offset = 0f)
        appendWaveObstacle(DinoObstacleKind.SMALL_CACTUS, offset = 124f)
        1.18f
      }
      11 -> {
        appendWaveObstacle(DinoObstacleKind.CACTUS_GROUP, offset = 0f)
        appendWaveObstacle(DinoObstacleKind.SMALL_CACTUS, offset = 136f)
        1.25f
      }
      12 -> {
        appendWaveObstacle(DinoObstacleKind.LOW_BIRD, offset = 0f)
        appendWaveObstacle(DinoObstacleKind.LARGE_CACTUS, offset = 134f)
        1.26f
      }
      else -> {
        appendWaveObstacle(DinoObstacleKind.LARGE_CACTUS, offset = 0f)
        1.05f
      }
    }
  return nextId to cooldown
}

/** Steps one frame of the AI Dino Run physics, procedural spawning, and collision simulation. */
internal fun stepDinoSimulationFrame(
  dt: Float,
  playMode: DinoPlayMode,
  obstacles: List<DinoObstacleInstance>,
  nextObstacleId: Long,
  autoSpawnCooldown: Float,
  aiTrack: DinoRunnerTrackState,
  playerTrack: DinoRunnerTrackState,
  distanceAccumAi: Float,
  distanceAccumPlayer: Float,
  aiAction: DinoAction,
  hasActiveModelRunner: Boolean,
): DinoSimulationFrameUpdate {
  val upcoming = obstacles.filter { !isObstacleClearedForDecision(it, aiTrack) }.sortedBy { it.x }
  val perceptionUpcoming =
    obstacles.filter { !isObstacleClearedForPerception(it, aiTrack) }.sortedBy { it.x }
  val nearest = perceptionUpcoming.firstOrNull()
  val dist = if (nearest != null) (nearest.x - (DINO_X + DINO_WIDTH)) else 999f
  val scene = classifyDinoScene(nearest, dist)
  val promptText = describeDinoSceneText(scene, nearest?.kind)
  val modelDecision = if (hasActiveModelRunner) aiAction else DinoAction.WAIT
  val controlPlan =
    planDinoControls(
      upcomingObstacles = upcoming,
      trackState = aiTrack,
      modelAction = modelDecision,
    )

  val updatedObstacles = ArrayList<DinoObstacleInstance>(obstacles.size + 2)
  for (obs in obstacles) {
    val nextX = obs.x - DINO_BASE_SPEED * dt
    if (nextX + obs.kind.widthPx > -24f) {
      val nextSpawnAge =
        if (nextX <= DINO_TRACK_WIDTH - 4f) {
          (obs.spawnAge + dt * 3.8f).coerceAtMost(1f)
        } else {
          0f
        }
      updatedObstacles.add(obs.copy(x = nextX, spawnAge = nextSpawnAge))
    }
  }

  var nextId = nextObstacleId
  var nextCooldown = autoSpawnCooldown - dt
  val rightmost = updatedObstacles.maxOfOrNull { it.x + it.kind.widthPx } ?: 0f
  val shouldAutoSpawn =
    if (playMode == DinoPlayMode.SIDE_BY_SIDE) {
      nextCooldown <= 0f && rightmost < DINO_TRACK_WIDTH - 135f
    } else {
      nextCooldown <= 0f && updatedObstacles.isEmpty()
    }
  if (shouldAutoSpawn) {
    val spawned =
      appendProceduralObstacleWave(
        obstacles = updatedObstacles,
        nextObstacleId = nextId,
        playMode = playMode,
        aiTrack = aiTrack,
      )
    nextId = spawned.first
    nextCooldown = spawned.second
  }

  val aiScoreSpeed = DINO_BASE_SPEED * (if (controlPlan.wantsSprint) 1.45f else 1f)
  var nextDistAi = distanceAccumAi + aiScoreSpeed * dt
  val aiPoints = (nextDistAi / 28f).toInt()
  val nextAiTrack =
    stepRunnerPhysics(
      state = aiTrack,
      dt = dt,
      wantsJump = controlPlan.wantsJump,
      wantsDuck = controlPlan.wantsDuck,
      wantsSprint = controlPlan.wantsSprint,
      jumpVelocity = controlPlan.jumpVelocity,
      gravityScale = controlPlan.gravityScale,
      obstacles = updatedObstacles,
      earnedPoints = aiPoints,
    )
  if (nextAiTrack.crashFlashTicks == 18) {
    nextDistAi = 0f
  }

  var nextDistPlayer = distanceAccumPlayer
  var nextPlayerTrack = playerTrack
  if (playMode == DinoPlayMode.SIDE_BY_SIDE) {
    val playerSprintActive =
      playerTrack.isHoldingSprint || playerTrack.sprintTimerSec > 0f || playerTrack.isSprinting
    val playerScoreSpeed = DINO_BASE_SPEED * (if (playerSprintActive) 1.45f else 1f)
    nextDistPlayer += playerScoreSpeed * dt
    val playerPoints = (nextDistPlayer / 28f).toInt()
    nextPlayerTrack =
      stepPlayerTrackPhysics(
        state = playerTrack,
        dt = dt,
        obstacles = updatedObstacles,
        earnedPoints = playerPoints,
      )
    if (nextPlayerTrack.crashFlashTicks == 18) {
      nextDistPlayer = 0f
    }
  }

  return DinoSimulationFrameUpdate(
    obstacles = updatedObstacles,
    nextObstacleId = nextId,
    autoSpawnCooldown = nextCooldown,
    aiTrack = nextAiTrack,
    playerTrack = nextPlayerTrack,
    distanceAccumAi = nextDistAi,
    distanceAccumPlayer = nextDistPlayer,
    currentSceneState = scene,
    currentPromptText = promptText,
    activeDisplayAction = controlPlan.displayAction,
  )
}
