package com.chaya.app.home

import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.ui.components.MarkMode
import com.chaya.app.ui.components.MarkState

/**
 * The downloads still going, together: the ring on the bar's Library slot, and the two suns on Home. [running] of them
 * (running, waiting or paused); [fraction] is how far they are together, each weighted by its size, from those whose
 * size is known; null when none of them knows it yet (a stream, early on).
 */
data class Saving(val running: Int, val fraction: Float?) {
    companion object {
        fun of(tasks: List<DownloadTask>): Saving? {
            val going = tasks.filter { it.state.isUnfinished }
            if (going.isEmpty()) return null
            val sized = going.mapNotNull { task -> task.totalBytes?.takeIf { it > 0 }?.let { task to it } }
            val total = sized.sumOf { (_, size) -> size }
            val done = sized.sumOf { (task, size) -> task.downloadedBytes.coerceIn(0, size) }
            return Saving(going.size, if (total > 0) done.toFloat() / total else null)
        }
    }
}

/**
 * What the two suns on Home stand for and open: what is [going], what [failed], and what was [saved] today, newest
 * first. [unseen] of the failed ones came after the person last looked: only those put a dot on the suns.
 */
data class SavingNow(
    val going: List<DownloadTask>,
    val failed: List<DownloadTask>,
    val saved: List<DownloadTask>,
    val unseen: Int,
) {
    val isEmpty: Boolean get() = going.isEmpty() && failed.isEmpty() && saved.isEmpty()

    /** How the suns stand: the twin comes out from behind the sun as the copies arrive, and holds still while paused. */
    val mark: MarkState
        get() {
            val saving = Saving.of(going) ?: return MarkState.Rest
            val moving = going.any { it.state.isActive }
            return when {
                saving.fraction == null && moving -> MarkState(MarkMode.UNKNOWN, 0f)
                else -> MarkState(if (moving) MarkMode.SAVING else MarkMode.PAUSED, saving.fraction ?: 0f)
            }
        }

    /** The suns, said. */
    val spoken: String
        get() {
            val saving = Saving.of(going)
            val now = when {
                saving == null -> "Nothing is saving"
                going.none { it.state.isActive } -> "${going.size} waiting"
                saving.fraction == null -> "${going.size} saving"
                else -> "${going.size} saving, ${(saving.fraction * 100).toInt()}%"
            }
            return if (unseen > 0) "$now, $unseen didn't save" else now
        }

    companion object {
        /** As many as the sheet is worth reading: the Library has the rest. */
        private const val MOST = 5

        /** [today] is when today began and [seenAt] when the person last looked, in milliseconds. */
        fun of(tasks: List<DownloadTask>, today: Long, seenAt: Long): SavingNow {
            val failed = tasks.filter { it.state == DownloadState.FAILED }.sortedByDescending { it.updatedAt }
            return SavingNow(
                going = tasks.filter { it.state.isUnfinished }.sortedBy { it.createdAt },
                failed = failed.take(MOST),
                saved = tasks.filter { it.state == DownloadState.COMPLETED && it.updatedAt >= today }
                    .sortedByDescending { it.updatedAt }.take(MOST),
                unseen = failed.count { it.updatedAt > seenAt },
            )
        }
    }
}
