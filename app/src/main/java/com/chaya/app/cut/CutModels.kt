package com.chaya.app.cut

/**
 * One spoken passage in a video's time-fitted cut, bounded strictly on `SubtitleLine.start` and `SubtitleLine.end`
 * edges so playback never cuts inside a word.
 */
data class CutSegment(
    val startMs: Long,
    val endMs: Long,
    val firstLineIndex: Int,
    val lastLineIndex: Int,
    val score: Double,
    val kept: Boolean,
    val chapterIndex: Int? = null,
) {
    /** Length of this passage in milliseconds. */
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

/**
 * A chronological plan of kept and skipped spoken passages for a video cut to [targetDurationMs].
 *
 * Plain Kotlin, no Android dependencies, so it can be computed and tested directly on the JVM.
 */
data class CutPlan(
    val videoDurationMs: Long,
    val targetDurationMs: Long,
    val segments: List<CutSegment>,
) {
    /** Kept passages in chronological order. */
    val keptSegments: List<CutSegment> get() = segments.filter { it.kept }

    /** Skipped passages in chronological order. */
    val skippedSegments: List<CutSegment> get() = segments.filter { !it.kept }

    /** Total played length across all kept passages, in milliseconds. */
    val playedDurationMs: Long get() = segments.sumOf { if (it.kept) it.durationMs else 0L }

    /** Number of kept passages. */
    val keptCount: Int get() = segments.count { it.kept }

    /** True when every spoken passage in the plan is kept. */
    val isFullVideo: Boolean get() = segments.isNotEmpty() && segments.all { it.kept }

    /**
     * Returns the index into [segments] of the skipped passage covering [positionMs], or null when [positionMs] falls
     * on an already-kept passage or when no skipped passage exists.
     *
     * When [positionMs] lands in a brief silent gap between passages (outside any kept passage), the nearest skipped
     * passage adjacent to that gap is returned so tapping a dimmed region on the seek bar reliably restores it.
     */
    fun skippedSegmentIndexAt(positionMs: Long): Int? {
        if (segments.isEmpty()) return null
        // Never treat a tap inside an already-kept passage as a skipped segment.
        if (segments.any { it.kept && positionMs in it.startMs..it.endMs }) return null
        val direct = segments.indexOfFirst { !it.kept && positionMs in it.startMs..it.endMs }
        if (direct >= 0) return direct

        // Check if positionMs is in a silent gap adjacent to a skipped segment (not enclosed by a kept segment).
        var bestIdx: Int? = null
        var bestDist = Long.MAX_VALUE
        for (i in segments.indices) {
            val seg = segments[i]
            if (seg.kept) continue
            val dist = when {
                positionMs < seg.startMs -> seg.startMs - positionMs
                positionMs > seg.endMs -> positionMs - seg.endMs
                else -> 0L
            }
            if (dist < bestDist) {
                // Ensure no kept segment lies strictly between positionMs and seg
                val lo = minOf(positionMs, seg.startMs)
                val hi = maxOf(positionMs, seg.endMs)
                val blocked = segments.any { it.kept && it.endMs > lo && it.startMs < hi }
                if (!blocked) {
                    bestDist = dist
                    bestIdx = i
                }
            }
        }
        return bestIdx
    }

    /** Returns a copy of this plan with the segment at [segmentIndex] marked kept, or this plan if unchanged. */
    fun restoreSegment(segmentIndex: Int): CutPlan {
        val current = segments.getOrNull(segmentIndex) ?: return this
        if (current.kept) return this
        val updated = segments.toMutableList()
        updated[segmentIndex] = current.copy(kept = true)
        return copy(segments = updated)
    }

    /**
     * Restores the skipped passage at [positionMs] back into the active cut in chronological order.
     * Returns this plan unchanged when [positionMs] is already inside a kept passage.
     */
    fun restoreAtPosition(positionMs: Long): CutPlan {
        val idx = skippedSegmentIndexAt(positionMs) ?: return this
        return restoreSegment(idx)
    }
}
