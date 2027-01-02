package com.chaya.app.supercut

import com.chaya.app.subtitles.CaptionLooks
import com.chaya.app.subtitles.LineSearch
import com.chaya.app.subtitles.SubtitleLine
import com.chaya.app.subtitles.SubtitleWord
import com.chaya.app.subtitles.Subtitles

/**
 * Resolved playback window for one spoken moment in a supercut reel, in milliseconds.
 * [wordTimed] is true when trimmed from per-word timestamps, false when falling back to line bounds.
 */
data class ClipWindow(
    val startMs: Long,
    val endMs: Long,
    val wordTimed: Boolean,
)

/**
 * Pure Kotlin timing, phrase extraction, and cross-video interleaving for the supercut reel.
 */
object SupercutTiming {
    /** Padding added on each side of the matched spoken word(s), in milliseconds. */
    const val CLIP_BREATH_MS = 200L

    /**
     * Resolves the clip window for [hit] using saved per-word timestamps [words].
     *
     * Matches [hit]'s subtitle line tokens against [words] via [CaptionLooks.wordsOf], then maps [hit.marks]
     * character ranges to those matched words and pads `[firstWord.start - 200ms, lastWord.end + 200ms]` clamped
     * to non-negative bounds. Falls back to `[hit.start, hit.end]` whenever [words] is empty, edited/mismatched,
     * or no word token overlaps [hit.marks].
     */
    fun resolveClipWindow(hit: LineSearch.Hit, words: List<SubtitleWord>): ClipWindow {
        val lineStart = hit.start.coerceAtLeast(0L)
        val lineEnd = hit.end.coerceAtLeast(lineStart)
        val fallback = ClipWindow(startMs = lineStart, endMs = lineEnd, wordTimed = false)

        if (words.isEmpty() || hit.marks.isEmpty()) return fallback

        val line = SubtitleLine(hit.start, hit.end, hit.text)
        val matchedWords = CaptionLooks.wordsOf(line, words) ?: return fallback
        val tokenSpans = wordSpans(hit.text)
        if (tokenSpans.size != matchedWords.size) return fallback

        val overlappingIndices = tokenSpans.indices.filter { index ->
            val span = tokenSpans[index]
            hit.marks.any { mark -> !mark.isEmpty() && span.first <= mark.last && mark.first <= span.last }
        }
        if (overlappingIndices.isEmpty()) return fallback

        val firstWord = matchedWords[overlappingIndices.first()]
        val lastWord = matchedWords[overlappingIndices.last()]
        val startMs = (firstWord.start - CLIP_BREATH_MS).coerceAtLeast(0L)
        val endMs = (lastWord.end + CLIP_BREATH_MS).coerceAtLeast(startMs)
        if (endMs <= startMs) return fallback

        return ClipWindow(startMs = startMs, endMs = endMs, wordTimed = true)
    }

    /**
     * Extracts the matched word or phrase shown on screen for [hit] from [hit.marks], falling back to the
     * trimmed line text if marks are empty or out of bounds.
     */
    fun matchedPhrase(hit: LineSearch.Hit): String {
        val text = hit.text
        if (hit.marks.isEmpty() || text.isEmpty()) return text.trim()
        val slices = hit.marks.mapNotNull { mark ->
            if (mark.isEmpty()) return@mapNotNull null
            val start = mark.first.coerceIn(0, text.length)
            val end = (mark.last + 1).coerceIn(start, text.length)
            text.substring(start, end).trim().takeIf { it.isNotEmpty() }
        }
        return if (slices.isEmpty()) text.trim() else slices.joinToString(" ")
    }

    /**
     * Reorders [hits] so the same video does not play repeatedly in a row when other videos still have hits,
     * while preserving chronological order within each video.
     *
     * Uses greedy largest-remaining-bucket selection avoiding the previous video ID (tie-broken by original
     * video order), which guarantees zero consecutive same-video repeats whenever no single video holds more
     * than half the hits.
     */
    fun interleaveHits(hits: List<LineSearch.Hit>): List<LineSearch.Hit> {
        if (hits.size <= 1) return hits
        val queues = LinkedHashMap<Long, ArrayDeque<LineSearch.Hit>>()
        for (hit in hits) {
            queues.getOrPut(hit.id) { ArrayDeque() }.addLast(hit)
        }
        if (queues.size <= 1) return hits

        val buckets = queues.entries.mapIndexed { order, (id, queue) -> VideoBucket(id, order, queue) }
        val result = ArrayList<LineSearch.Hit>(hits.size)
        var lastVideoId: Long? = null

        while (result.size < hits.size) {
            var chosen: VideoBucket? = null
            for (bucket in buckets) {
                if (bucket.queue.isEmpty() || bucket.id == lastVideoId) continue
                if (chosen == null || bucket.queue.size > chosen.queue.size ||
                    (bucket.queue.size == chosen.queue.size && bucket.order < chosen.order)
                ) {
                    chosen = bucket
                }
            }
            if (chosen == null) {
                chosen = buckets.first { it.queue.isNotEmpty() }
            }
            result += chosen.queue.removeFirst()
            lastVideoId = chosen.id
        }
        return result
    }

    /** Character spans (inclusive) of whitespace-delimited tokens in [text], matching [Subtitles.words] 1-to-1. */
    internal fun wordSpans(text: String): List<IntRange> {
        val spans = mutableListOf<IntRange>()
        var start = -1
        for (i in text.indices) {
            if (Subtitles.isSpace(text[i])) {
                if (start >= 0) spans += start until i
                start = -1
            } else if (start < 0) {
                start = i
            }
        }
        if (start >= 0) spans += start until text.length
        return spans
    }

    private class VideoBucket(
        val id: Long,
        val order: Int,
        val queue: ArrayDeque<LineSearch.Hit>,
    )
}
