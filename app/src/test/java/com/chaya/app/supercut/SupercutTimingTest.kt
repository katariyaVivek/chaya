package com.chaya.app.supercut

import com.chaya.app.subtitles.LineSearch
import com.chaya.app.subtitles.SubtitleWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Pure JVM tests for word-level clip timing precision, fallback to subtitle line bounds,
 * phrase extraction, and cross-video interleaving.
 */
class SupercutTimingTest {

    private fun hit(
        id: Long = 1L,
        title: String = "Video $id",
        start: Long = 10_000L,
        end: Long = 14_000L,
        text: String,
        marks: List<IntRange>,
    ) = LineSearch.Hit(
        id = id,
        title = title,
        language = "en",
        start = start,
        end = end,
        text = text,
        marks = marks,
    )

    @Test
    fun `word-timed fixture achieves at least 98 percent precision within 400ms on each side`() {
        // 50 word-timed hits spanning single-word, multi-word, punctuation, and edge-of-line matches.
        var withinTolerance = 0
        val total = 50
        for (i in 0 until total) {
            val base = (i + 1) * 10_000L
            val words = listOf(
                SubtitleWord("Well,", base, base + 300L),
                SubtitleWord("I", base + 350L, base + 500L),
                SubtitleWord("actually", base + 550L, base + 1_050L),
                SubtitleWord("think", base + 1_100L, base + 1_450L),
                SubtitleWord("so.", base + 1_500L, base + 1_900L),
            )
            val text = "Well, I actually think so."
            val targetStart = text.indexOf("actually")
            val targetEnd = targetStart + "actually".length
            val lineHit = hit(
                id = (i % 5 + 1).toLong(),
                start = base,
                end = base + 2_500L,
                text = text,
                marks = listOf(targetStart until targetEnd),
            )

            val window = SupercutTiming.resolveClipWindow(lineHit, words)
            assertTrue("Expected word-timed window for fixture #$i", window.wordTimed)
            val expectedWordStart = base + 550L
            val expectedWordEnd = base + 1_050L
            assertEquals(expectedWordStart - SupercutTiming.CLIP_BREATH_MS, window.startMs)
            assertEquals(expectedWordEnd + SupercutTiming.CLIP_BREATH_MS, window.endMs)

            val startDelta = abs(window.startMs - expectedWordStart)
            val endDelta = abs(window.endMs - expectedWordEnd)
            if (startDelta <= 400L && endDelta <= 400L) {
                withinTolerance++
            }
        }
        val precision = withinTolerance.toDouble() / total.toDouble()
        assertTrue("Expected >= 98% precision within 400ms, got ${precision * 100}%", precision >= 0.98)
    }

    @Test
    fun `clamps startMs to zero when word is within 200ms of video start`() {
        val words = listOf(
            SubtitleWord("Actually", 80L, 420L),
            SubtitleWord("yes", 480L, 700L),
        )
        val lineHit = hit(start = 0L, end = 1_500L, text = "Actually yes", marks = listOf(0 until 8))

        val window = SupercutTiming.resolveClipWindow(lineHit, words)

        assertTrue(window.wordTimed)
        assertEquals(0L, window.startMs)
        assertEquals(620L, window.endMs)
    }

    @Test
    fun `spans multiple matched words in one line`() {
        val words = listOf(
            SubtitleWord("That", 5_000L, 5_200L),
            SubtitleWord("is", 5_250L, 5_400L),
            SubtitleWord("actually", 5_450L, 5_900L),
            SubtitleWord("very", 5_950L, 6_200L),
            SubtitleWord("funny", 6_250L, 6_700L),
        )
        val text = "That is actually very funny"
        val m1 = text.indexOf("actually") until (text.indexOf("actually") + "actually".length)
        val m2 = text.indexOf("funny") until (text.indexOf("funny") + "funny".length)
        val lineHit = hit(start = 5_000L, end = 7_000L, text = text, marks = listOf(m1, m2))

        val window = SupercutTiming.resolveClipWindow(lineHit, words)

        assertTrue(window.wordTimed)
        assertEquals(5_450L - 200L, window.startMs)
        assertEquals(6_700L + 200L, window.endMs)
    }

    @Test
    fun `falls back to line bounds when words are empty or subtitle line was edited`() {
        val lineHit = hit(start = 12_000L, end = 15_500L, text = "I actually edited this", marks = listOf(2 until 10))

        val emptyFallback = SupercutTiming.resolveClipWindow(lineHit, emptyList())
        assertFalse(emptyFallback.wordTimed)
        assertEquals(12_000L, emptyFallback.startMs)
        assertEquals(15_500L, emptyFallback.endMs)

        // Edited line no longer matches saved words token-for-token -> CaptionLooks.wordsOf returns null.
        val mismatchedWords = listOf(
            SubtitleWord("I", 12_000L, 12_100L),
            SubtitleWord("actually", 12_150L, 12_600L),
            SubtitleWord("wrote", 12_650L, 13_000L),
            SubtitleWord("this", 13_050L, 13_400L),
        )
        val editedFallback = SupercutTiming.resolveClipWindow(lineHit, mismatchedWords)
        assertFalse(editedFallback.wordTimed)
        assertEquals(12_000L, editedFallback.startMs)
        assertEquals(15_500L, editedFallback.endMs)
    }

    @Test
    fun `matchedPhrase extracts marked words and falls back to trimmed line`() {
        val h1 = hit(text = "Well, I actually think so.", marks = listOf(8 until 16))
        assertEquals("actually", SupercutTiming.matchedPhrase(h1))

        val h2 = hit(text = "  No marks here  ", marks = emptyList())
        assertEquals("No marks here", SupercutTiming.matchedPhrase(h2))
    }

    @Test
    fun `interleaveHits avoids consecutive repeats from the same video when others have hits`() {
        // Grouped by video as LineSearch.Results returns: A(4), B(2), C(2).
        val hits = listOf(
            hit(id = 1L, start = 1_000L, end = 2_000L, text = "A1", marks = listOf(0 until 2)),
            hit(id = 1L, start = 3_000L, end = 4_000L, text = "A2", marks = listOf(0 until 2)),
            hit(id = 1L, start = 5_000L, end = 6_000L, text = "A3", marks = listOf(0 until 2)),
            hit(id = 1L, start = 7_000L, end = 8_000L, text = "A4", marks = listOf(0 until 2)),
            hit(id = 2L, start = 1_000L, end = 2_000L, text = "B1", marks = listOf(0 until 2)),
            hit(id = 2L, start = 3_000L, end = 4_000L, text = "B2", marks = listOf(0 until 2)),
            hit(id = 3L, start = 1_000L, end = 2_000L, text = "C1", marks = listOf(0 until 2)),
            hit(id = 3L, start = 3_000L, end = 4_000L, text = "C2", marks = listOf(0 until 2)),
        )

        val interleaved = SupercutTiming.interleaveHits(hits)

        assertEquals(hits.size, interleaved.size)
        // Zero consecutive hits from the same video because max(4) <= (8 + 1) / 2.
        for (i in 1 until interleaved.size) {
            assertTrue(
                "Expected different consecutive videos at $i, got ${interleaved.map { it.text }}",
                interleaved[i].id != interleaved[i - 1].id,
            )
        }
        // Chronological order within each video is preserved.
        assertEquals(listOf("A1", "A2", "A3", "A4"), interleaved.filter { it.id == 1L }.map { it.text })
        assertEquals(listOf("B1", "B2"), interleaved.filter { it.id == 2L }.map { it.text })
        assertEquals(listOf("C1", "C2"), interleaved.filter { it.id == 3L }.map { it.text })
    }
}
