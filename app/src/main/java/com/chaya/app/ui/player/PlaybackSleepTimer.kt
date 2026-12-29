package com.chaya.app.ui.player

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Service-owned sleep timer controller.
 *
 * Lives inside [PlaybackService] (which keeps the CPU awake via `C.WAKE_MODE_LOCAL` while playing),
 * so timed countdowns ([SleepTimer.At]) and [SleepTimer.EndOfVideo] reliably pause playback and
 * persist [PlaybackPositions] even when the screen is off or the player UI is in the background.
 */
internal class PlaybackSleepTimer(
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val scheduler: Scheduler = MainHandlerScheduler(),
    private val onStateChanged: (SleepTimer) -> Unit = {},
    private val onExpired: () -> Unit,
) {
    interface Scheduler {
        fun schedule(delayMs: Long, task: Runnable): Handle
    }

    fun interface Handle {
        fun cancel()
    }

    var current: SleepTimer = SleepTimer.Off
        private set

    private var scheduled: Handle? = null

    fun set(timer: SleepTimer) {
        cancelScheduled()
        current = timer
        onStateChanged(timer)
        if (timer is SleepTimer.At) {
            scheduleFor(timer)
        }
    }

    fun clear() {
        if (current == SleepTimer.Off && scheduled == null) return
        cancelScheduled()
        current = SleepTimer.Off
        onStateChanged(SleepTimer.Off)
    }

    /** Called when ExoPlayer reaches `Player.STATE_ENDED`. Returns true if the timer consumed the event. */
    fun onPlaybackEnded(): Boolean {
        if (current != SleepTimer.EndOfVideo) return false
        clear()
        return true
    }

    private fun scheduleFor(timer: SleepTimer.At) {
        val remaining = (timer.atMs - clock()).coerceAtLeast(0L)
        scheduled = scheduler.schedule(remaining) {
            if (current != timer) return@schedule
            val left = timer.atMs - clock()
            if (left > 0L) {
                scheduleFor(timer)
            } else {
                scheduled = null
                current = SleepTimer.Off
                onStateChanged(SleepTimer.Off)
                onExpired()
            }
        }
    }

    private fun cancelScheduled() {
        scheduled?.cancel()
        scheduled = null
    }

    internal class MainHandlerScheduler : Scheduler {
        private val handler = Handler(Looper.getMainLooper())

        override fun schedule(delayMs: Long, task: Runnable): Handle {
            handler.postDelayed(task, delayMs)
            return Handle { handler.removeCallbacks(task) }
        }
    }
}
