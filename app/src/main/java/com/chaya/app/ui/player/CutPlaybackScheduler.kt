package com.chaya.app.ui.player

/** One kept playback window inside a service-owned time-fitted cut, in video milliseconds. */
internal data class CutWindow(
    val startMs: Long,
    val endMs: Long,
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

/** Chronological schedule of kept [CutWindow]s owned by [PlaybackService]. */
internal data class TimeCutSchedule(
    val windows: List<CutWindow>,
    val targetDurationMs: Long,
) {
    val playedDurationMs: Long get() = windows.sumOf { it.durationMs }
}

/**
 * Lifecycle-bound scheduler inside [PlaybackService] that jumps automatically across skipped gaps
 * and pauses cleanly at the end of the final kept passage — in foreground, full-screen, PiP, and
 * screen-off background audio.
 *
 * If the listener manually seeks into a skipped gap, playback continues from that position into the
 * next kept window and resumes jumping from its end.
 */
internal class CutPlaybackScheduler(
    private val scheduler: PlaybackSleepTimer.Scheduler = PlaybackSleepTimer.MainHandlerScheduler(),
    private val currentPositionMs: () -> Long,
    private val isPlayingNow: () -> Boolean,
    private val playbackSpeed: () -> Float,
    private val onSeekTo: (Long) -> Unit,
    private val onPauseAtEnd: () -> Unit,
    private val onScheduleChanged: (TimeCutSchedule?) -> Unit = {},
) {
    var current: TimeCutSchedule? = null
        private set

    private var scheduled: PlaybackSleepTimer.Handle? = null

    fun set(schedule: TimeCutSchedule, seekToStart: Boolean) {
        cancelScheduled()
        val normalized = schedule.windows
            .filter { it.endMs > it.startMs && it.startMs >= 0L }
            .sortedBy { it.startMs }
        if (normalized.isEmpty()) {
            if (current != null) {
                current = null
                onScheduleChanged(null)
            }
            return
        }
        val clean = TimeCutSchedule(
            windows = normalized,
            targetDurationMs = schedule.targetDurationMs.coerceAtLeast(0L),
        )
        current = clean
        onScheduleChanged(clean)
        if (seekToStart) {
            onSeekTo(clean.windows.first().startMs)
            scheduleWindow(clean, 0, fromPositionMs = clean.windows.first().startMs)
        } else {
            reschedule()
        }
    }

    fun clear() {
        cancelScheduled()
        if (current != null) {
            current = null
            onScheduleChanged(null)
        }
    }

    fun onPlayerStateChanged() {
        reschedule()
    }

    fun onPositionDiscontinuity() {
        reschedule()
    }

    fun onPlaybackParametersChanged() {
        reschedule()
    }

    /** Recomputes the next jump or pause boundary from the player's current position and speed. */
    fun reschedule() {
        cancelScheduled()
        val schedule = current ?: return
        if (!isPlayingNow()) return
        val pos = currentPositionMs().coerceAtLeast(0L)
        // First kept window whose end lies ahead of the current playback position.
        // When the user seeks into a skipped gap before window[idx], this naturally lets playback
        // continue through the skipped section into window[idx] and jump at window[idx].endMs.
        val nextIdx = schedule.windows.indexOfFirst { it.endMs > pos + BOUNDARY_TOLERANCE_MS }
        if (nextIdx < 0) return
        scheduleWindow(schedule, nextIdx, fromPositionMs = pos)
    }

    private fun scheduleWindow(schedule: TimeCutSchedule, windowIdx: Int, fromPositionMs: Long) {
        cancelScheduled()
        if (current != schedule || !isPlayingNow()) return
        val window = schedule.windows.getOrNull(windowIdx) ?: return
        val speed = playbackSpeed().coerceAtLeast(MIN_SPEED)
        val delayMs = (((window.endMs - fromPositionMs).coerceAtLeast(0L)) / speed).toLong()
        scheduled = scheduler.schedule(delayMs) {
            onBoundaryFired(schedule, windowIdx)
        }
    }

    private fun onBoundaryFired(expectedSchedule: TimeCutSchedule, windowIdx: Int) {
        scheduled = null
        if (current != expectedSchedule || !isPlayingNow()) return
        val window = expectedSchedule.windows.getOrNull(windowIdx) ?: return
        val pos = currentPositionMs().coerceAtLeast(0L)
        if (pos + BOUNDARY_TOLERANCE_MS < window.endMs) {
            // Position has not reached the boundary yet (e.g. buffering or speed drop): reschedule.
            scheduleWindow(expectedSchedule, windowIdx, fromPositionMs = pos)
            return
        }
        val nextWindow = expectedSchedule.windows.getOrNull(windowIdx + 1)
        if (nextWindow != null) {
            onSeekTo(nextWindow.startMs)
            val afterSeek = currentPositionMs().coerceAtLeast(nextWindow.startMs)
            scheduleWindow(expectedSchedule, windowIdx + 1, fromPositionMs = afterSeek)
        } else {
            onPauseAtEnd()
        }
    }

    private fun cancelScheduled() {
        scheduled?.cancel()
        scheduled = null
    }

    companion object {
        private const val BOUNDARY_TOLERANCE_MS = 50L
        private const val MIN_SPEED = 0.25f
    }
}
