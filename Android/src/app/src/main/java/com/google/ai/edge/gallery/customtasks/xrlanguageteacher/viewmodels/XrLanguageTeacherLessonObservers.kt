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

package com.google.ai.edge.gallery.customtasks.xrlanguageteacher.viewmodels

import android.util.Log
import com.google.ai.edge.gallery.customtasks.xrlanguageteacher.session.LessonCancelReason
import com.google.ai.edge.gallery.customtasks.xrlanguageteacher.session.LessonTurnInfo
import com.google.ai.edge.gallery.customtasks.xrlanguageteacher.session.Pass2Outcome
import com.google.ai.edge.gallery.customtasks.xrlanguageteacher.session.XrLanguageTeacherLessonObserver

/**
 * Calls [event] on each lesson observer, one notification at a time. An observer that throws is
 * logged and skipped, so it can't break the lesson.
 */
internal fun XrLanguageTeacherViewModel.notifyLessonObservers(
  event: (XrLanguageTeacherLessonObserver) -> Unit
) {
  synchronized(lessonObserverLock) {
    for (observer in lessonObservers) {
      try {
        event(observer)
      } catch (e: Exception) {
        Log.w(TAG, "A lesson observer failed", e)
      }
    }
  }
}

/** The value of [XrLanguageTeacherViewModel.observedTurnEpoch] while no turn is open. */
internal const val NO_OBSERVED_TURN = 0L

/**
 * Reports that the lesson turn [turn], of [sessionEpoch][XrLanguageTeacherViewModel.sessionEpoch]
 * [turnEpoch], started, ending a turn still open as superseded.
 */
internal fun XrLanguageTeacherViewModel.notifyTurnStarted(turnEpoch: Long, turn: LessonTurnInfo) {
  synchronized(lessonObserverLock) {
    ttsPlaybackEpoch.incrementAndGet()
    if (observedTurnEpoch.getAndSet(turnEpoch) != NO_OBSERVED_TURN) {
      notifyLessonObservers { it.onTurnCancelled(LessonCancelReason.SUPERSEDED) }
    }
    notifyLessonObservers { it.onTurnStarted(turn) }
  }
}

/**
 * Calls [event] on each lesson observer if the turn of [turnEpoch] is still open, so a late stage
 * of an earlier turn isn't reported as a stage of the next one.
 */
internal fun XrLanguageTeacherViewModel.notifyTurnStage(
  turnEpoch: Long,
  event: (XrLanguageTeacherLessonObserver) -> Unit,
) {
  synchronized(lessonObserverLock) {
    if (sessionEpoch.get() == turnEpoch && observedTurnEpoch.get() == turnEpoch) {
      notifyLessonObservers(event)
    }
  }
}

/** Reports that the turn of [turnEpoch] decided its card as [outcome], which ends it. */
internal fun XrLanguageTeacherViewModel.notifyPass2Done(turnEpoch: Long, outcome: Pass2Outcome) {
  synchronized(lessonObserverLock) {
    if (
      sessionEpoch.get() == turnEpoch &&
        observedTurnEpoch.compareAndSet(turnEpoch, NO_OBSERVED_TURN)
    ) {
      notifyLessonObservers { it.onPass2Done(outcome) }
    }
  }
}

/** Reports that Pass 1 of the turn of [turnEpoch] failed with [message], which ends it. */
internal fun XrLanguageTeacherViewModel.notifyTurnFailed(turnEpoch: Long, message: String) {
  synchronized(lessonObserverLock) {
    if (
      sessionEpoch.get() == turnEpoch &&
        observedTurnEpoch.compareAndSet(turnEpoch, NO_OBSERVED_TURN)
    ) {
      notifyLessonObservers { it.onTurnFailed(message) }
    }
  }
}

/** Reports that the open turn, if any, was stopped for [reason], which ends it. */
internal fun XrLanguageTeacherViewModel.notifyTurnCancelled(
  reason: LessonCancelReason,
  invalidateTts: Boolean = true,
) {
  synchronized(lessonObserverLock) {
    if (observedTurnEpoch.getAndSet(NO_OBSERVED_TURN) != NO_OBSERVED_TURN) {
      if (invalidateTts) {
        ttsPlaybackEpoch.incrementAndGet()
      }
      notifyLessonObservers { it.onTurnCancelled(reason) }
    }
  }
}
