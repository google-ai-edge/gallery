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

package com.google.ai.edge.gallery.customtasks.xrlanguageteacher.session

import com.google.ai.edge.gallery.customtasks.xrlanguageteacher.models.Pass2CardDecision
import com.google.ai.edge.gallery.customtasks.xrlanguageteacher.models.VocabCardData

/**
 * Observes the stages of XR Language Teacher lessons, as the app runs them.
 *
 * The app calls each method synchronously, at the point where that stage changes, on whatever
 * thread runs it, while holding its observer lock. Implementations must be quick, thread-safe, and
 * non-reentrant (do not call back into ViewModel methods that notify observers), and should take
 * their own timestamps (for example `SystemClock.elapsedRealtimeNanos()`) if they need them. An
 * exception thrown by an observer is logged and doesn't affect the lesson.
 *
 * A lesson turn starts with [onTurnStarted] and ends with exactly one of [onPass2Done] (after
 * [onPass1Done]), [onTurnFailed] or [onTurnCancelled]. When Pass 2 runs, each attempt is bracketed
 * by [onPass2Started] and [onPass2AttemptDone] before [onPass2Done]. Its speech
 * ([onTurnSpeechSegmentStarted], [onTurnSpeechDone]) can end before or after the turn does.
 * Recordings ([onAsrRecordingStarted], [onAsrFinished]) happen between turns.
 *
 * All methods do nothing by default.
 */
interface XrLanguageTeacherLessonObserver {
  /** The microphone (or the caller's audio source) started recording the student's question. */
  fun onAsrRecordingStarted() {}

  /** The recording was stopped, and recognized [transcript] (blank if nothing was heard). */
  fun onAsrFinished(transcript: String) {}

  /** A lesson turn started, before any model work. */
  fun onTurnStarted(turn: LessonTurnInfo) {}

  /**
   * Pass 1, the reply, was sent to the model with [prompt], after the conversation was ready.
   *
   * [prompt] is the user-turn prompt passed to the runtime (the system instruction is reported on
   * [LessonTurnInfo.systemPrompt]).
   */
  fun onPass1Started(prompt: String) {}

  /** Pass 1 streamed its first token. */
  fun onFirstToken() {}

  /**
   * Pass 1 ended with the reply [replyWithTargetTags] (with `<target>` tags), [cleanReply] (the
   * text shown in the chat, blank for an empty reply), and [rawResponse] (the trimmed full model
   * output before tag parsing), and the turn decided [decision] about its vocabulary card.
   */
  fun onPass1Done(
    replyWithTargetTags: String,
    cleanReply: String,
    rawResponse: String,
    decision: Pass2CardDecision,
  ) {}

  /**
   * A Pass 2 card-extraction attempt was sent to the model with [prompt].
   *
   * [constrained] is true on the initial schema-constrained attempt and false if Pass 2 retries
   * once without a schema.
   */
  fun onPass2Started(prompt: String, constrained: Boolean) {}

  /**
   * A Pass 2 card-extraction attempt finished (or failed) with [rawOutput], the text streamed
   * during that attempt before completion or error.
   *
   * [constrained] is true for the schema-constrained attempt, as on [onPass2Started].
   */
  fun onPass2AttemptDone(rawOutput: String, constrained: Boolean) {}

  /** The turn's vocabulary card was decided: the turn is over. */
  fun onPass2Done(outcome: Pass2Outcome) {}

  /** Pass 1 failed with [message]: the turn is over. */
  fun onTurnFailed(message: String) {}

  /** The turn was stopped before it ended, for [reason]: the turn is over. */
  fun onTurnCancelled(reason: LessonCancelReason) {}

  /**
   * A segment of the turn's speech started playing: its first audio was handed to the audio track,
   * or the engine that plays audio itself started it.
   *
   * @param text the segment's text.
   * @param languageCode the BCP-47 tag of the voice that speaks it.
   * @param isFiller whether it is the thinking filler that plays while the model reads the
   *   question.
   * @param isPresynthesized whether its audio was synthesized ahead of time, while the teacher was
   *   idle.
   */
  fun onTurnSpeechSegmentStarted(
    text: String,
    languageCode: String,
    isFiller: Boolean,
    isPresynthesized: Boolean,
  ) {}

  /** The turn's speech finished playing. Not called when it is stopped or fails. */
  fun onTurnSpeechDone() {}
}

/** A lesson turn, as [XrLanguageTeacherLessonObserver.onTurnStarted] reports it. */
data class LessonTurnInfo(
  /** Whether the turn starts a new lesson, about a new image. */
  val isFirstTurn: Boolean,
  /** The student's question, or `null` for a first turn without one. */
  val question: String?,
  /** The name of the model that answers. */
  val modelName: String,
  /** The ID of the teacher persona. */
  val personaId: String,
  /** The BCP-47 tag of the language the student learns. */
  val targetLanguageTag: String,
  /** The BCP-47 tag of the student's own language. */
  val nativeLanguageTag: String,
  /** The system instruction used for this turn's conversation. */
  val systemPrompt: String = "",
)

/** What a lesson turn did about its vocabulary card. */
sealed interface Pass2Outcome {
  /** The reply teaches no target-language word, so Pass 2 didn't run ([Pass2CardDecision.Skip]). */
  data object Skipped : Pass2Outcome

  /**
   * Every word of the reply already had a card in this session, so Pass 2 didn't run and [card] is
   * shown again ([Pass2CardDecision.ReuseSessionCard]).
   */
  data class ReusedSessionCard(val card: VocabCardData) : Pass2Outcome

  /**
   * Pass 2 extracted [card]. [isNewCard] is false when the session already had a card for its word,
   * which is shown again instead.
   */
  data class Extracted(val card: VocabCardData, val isNewCard: Boolean) : Pass2Outcome

  /** No card is shown: Pass 2 returned no usable card, or the card to show again was gone. */
  data object NoCard : Pass2Outcome
}

/** Why a lesson turn was stopped before it ended. */
enum class LessonCancelReason {
  /** The student stopped it. */
  STOPPED,
  /** The lesson was reset, for example to ask about another object, or the screen closed. */
  RESET,
  /** The next turn started while this one was still extracting its card. */
  SUPERSEDED,
}
