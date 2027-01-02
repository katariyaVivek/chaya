package com.chaya.app.cut

import com.chaya.app.subtitles.Chapter
import com.chaya.app.subtitles.SubtitleLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CutEngineTest {

    /**
     * Builds a realistic ~20-minute (1,200,000 ms) multi-chapter talk transcript fixture with:
     * - An opening introduction (Chapter 0)
     * - Sparse filler / housekeeping chatter (low speech pace, repetitive words)
     * - High-information technical passages across multiple chapters (distinctive TF-IDF terms, clear speech pace)
     * - A dangling continuation line ("And so that's why ...") following its cause
     * - A concluding takeaway (Chapter 4)
     */
    private fun realisticTalkFixture(): Pair<List<SubtitleLine>, List<Chapter>> {
        val lines = mutableListOf<SubtitleLine>()
        var cursorMs = 0L

        fun addLine(durationMs: Long, text: String, gapAfterMs: Long = 200L) {
            lines += SubtitleLine(cursorMs, cursorMs + durationMs, text)
            cursorMs += durationMs + gapAfterMs
        }

        val ch0Start = cursorMs
        // Chapter 0: Opening (0:00 - 1:30)
        addLine(5_000, "Welcome everyone to today's talk on building offline mobile media systems.")
        addLine(5_000, "Over the next twenty minutes we will look at latency, storage, and audio focus.")
        addLine(5_000, "Let's start with why local playback matters when you are on a train.")
        // Filler in Chapter 0
        repeat(15) {
            addLine(4_500, "Um yeah so basically okay right.", gapAfterMs = 500L)
        }
        val ch0End = cursorMs

        val ch1Start = cursorMs
        // Chapter 1: Storage architecture (distinctive terms + good pace)
        addLine(4_000, "First, let's examine how SQLite write-ahead logging prevents corruption.")
        addLine(4_500, "When Android kills a background process mid-transaction, the WAL journal recovers cleanly.")
        addLine(4_500, "Atomic file renames ensure sidecar subtitle indices never half-write to flash storage.")
        addLine(4_500, "Combining checksum verification with immutable segments eliminates silent bitrot.", gapAfterMs = 2_500L)
        // Sparse filler after pause
        repeat(35) {
            addLine(4_000, "Uh okay let me check the next slide here.", gapAfterMs = 1_500L)
        }
        val ch1End = cursorMs

        val ch2Start = cursorMs
        // Chapter 2: Dangling connector test + high-value audio pipeline
        addLine(4_000, "Now consider what happens when Bluetooth headphones disconnect during playback.")
        addLine(4_500, "The kernel broadcasts an audio becoming noisy intent to every active media session.")
        addLine(4_500, "And so that's why ExoPlayer pauses immediately instead of blasting the speaker.")
        addLine(4_500, "Holding a local wake lock keeps the decoder thread alive with the screen locked.", gapAfterMs = 2_500L)
        // More filler
        repeat(40) {
            addLine(4_000, "Yeah right okay moving along now.", gapAfterMs = 1_500L)
        }
        val ch2End = cursorMs

        val ch3Start = cursorMs
        // Chapter 3: Indexing & Ranking (distinctive terms, clear pace)
        addLine(4_000, "Next, how do we rank spoken passages offline without a cloud language model?")
        addLine(4_500, "Term frequency inverse document frequency highlights rare domain vocabulary automatically.")
        addLine(4_500, "Chapter boundaries signal topic shifts where speakers state their core thesis.")
        addLine(4_500, "Measuring syllables and words per second filters out dead air and hesitant filler.", gapAfterMs = 2_500L)
        // More filler
        repeat(55) {
            addLine(4_000, "So yeah um let's see what else we have.", gapAfterMs = 1_500L)
        }
        val ch3End = cursorMs

        val ch4Start = cursorMs
        // Chapter 4: Conclusion
        repeat(30) {
            addLine(4_000, "Okay alright thank you for waiting a moment.", gapAfterMs = 1_500L)
        }
        addLine(4_500, "In conclusion, offline ranking and service-owned playback work together seamlessly.", gapAfterMs = 200L)
        addLine(4_500, "You get a coherent six-minute summary that plays reliably in your pocket.", gapAfterMs = 200L)
        addLine(4_500, "Thank you all for listening and enjoy building calm software.")
        val ch4End = cursorMs

        val chapters = listOf(
            Chapter(ch0Start, ch0End, "Introduction"),
            Chapter(ch1Start, ch1End, "Storage Architecture"),
            Chapter(ch2Start, ch2End, "Audio Focus & Wake Locks"),
            Chapter(ch3Start, ch3End, "Offline Ranking"),
            Chapter(ch4Start, ch4End, "Conclusion"),
        )
        return lines to chapters
    }

    @Test
    fun `selected passages differ from first-N-minutes and evenly spaced samples`() {
        val (lines, chapters) = realisticTalkFixture()
        val videoDurationMs = lines.last().end
        val targetMs = 180_000L // 3 minutes

        val plan = CutEngine.build(
            lines = lines,
            chapters = chapters,
            videoDurationMs = videoDurationMs,
            targetDurationMs = targetMs,
        )

        val kept = plan.keptSegments
        assertTrue("Expected multiple kept segments", kept.size >= 3)

        // Differs from first-N-minutes (must include passages well past targetMs, including conclusion)
        assertTrue(
            "Cut should include passages beyond first-N-minutes",
            kept.any { it.startMs > targetMs * 2 },
        )
        // Differs from naive evenly spaced sampling (must pick the distinctive technical passages, not filler)
        val keptText = kept.joinToString(" ") { seg ->
            lines.subList(seg.firstLineIndex, seg.lastLineIndex + 1).joinToString(" ") { it.text }
        }
        assertTrue("Expected storage architecture passage in cut", "SQLite" in keptText || "WAL" in keptText)
        assertTrue("Expected offline ranking passage in cut", "frequency" in keptText || "vocabulary" in keptText)

        // Compare against evenly spaced start times: kept segment starts should not simply be uniform grid
        val evenStarts = List(kept.size) { i ->
            (i.toDouble() / kept.size * videoDurationMs).toLong()
        }
        val actualStarts = kept.map { it.startMs }
        assertNotEquals("Kept passages must not simply be evenly spaced", evenStarts, actualStarts)
    }

    @Test
    fun `duration bounds stay at or below target and at least 90 percent when video exceeds target`() {
        val (lines, chapters) = realisticTalkFixture()
        val videoDurationMs = lines.last().end
        val targets = listOf(120_000L, 180_000L, 300_000L)

        for (targetMs in targets) {
            val plan = CutEngine.build(
                lines = lines,
                chapters = chapters,
                videoDurationMs = videoDurationMs,
                targetDurationMs = targetMs,
            )
            assertTrue(
                "Played duration ${plan.playedDurationMs} exceeded target $targetMs",
                plan.playedDurationMs <= targetMs,
            )
            val floorMs = (targetMs * 0.90).toLong()
            assertTrue(
                "Played duration ${plan.playedDurationMs} fell below 90% floor $floorMs of target $targetMs",
                plan.playedDurationMs >= floorMs,
            )
        }
    }

    @Test
    fun `trims a passage at a SubtitleLine edge when whole passages cannot reach 90 percent`() {
        // Construct 6 large passages of ~50s each (300s total) with 10x 5s lines each.
        // Target = 130_000ms: opening (50s) + closing (50s) = 100s (76.9% < 90%).
        // Another whole 50s passage would exceed 130s (150s > 130s), so engine MUST trim one at a line edge to reach >= 117s and <= 130s.
        val lines = mutableListOf<SubtitleLine>()
        var t = 0L
        for (p in 0 until 6) {
            for (l in 0 until 10) {
                val text = "Passage $p line $l explains topic_${p}_detail_${l} with clear pacing."
                lines += SubtitleLine(t, t + 4_800L, text)
                t += 5_000L
            }
            t += 3_000L // pause gap forces passage break
        }
        val videoDurationMs = lines.last().end
        val targetMs = 130_000L

        val plan = CutEngine.build(
            lines = lines,
            chapters = emptyList(),
            videoDurationMs = videoDurationMs,
            targetDurationMs = targetMs,
        )

        assertTrue("Played ${plan.playedDurationMs} must be <= $targetMs", plan.playedDurationMs <= targetMs)
        assertTrue(
            "Played ${plan.playedDurationMs} must be >= 90% (${(targetMs * 0.90).toLong()}) via line-edge trim",
            plan.playedDurationMs >= (targetMs * 0.90).toLong(),
        )
        // Every segment edge must still align strictly to SubtitleLine.start / SubtitleLine.end
        for (seg in plan.segments) {
            assertEquals(lines[seg.firstLineIndex].start, seg.startMs)
            assertEquals(lines[seg.lastLineIndex].end, seg.endMs)
        }
    }

    @Test
    fun `always keeps opening and closing passages in strict chronological order aligned to SubtitleLine edges`() {
        val (lines, chapters) = realisticTalkFixture()
        val videoDurationMs = lines.last().end

        val plan = CutEngine.build(
            lines = lines,
            chapters = chapters,
            videoDurationMs = videoDurationMs,
            targetDurationMs = 150_000L,
        )

        val kept = plan.keptSegments
        assertTrue(kept.size >= 2)
        assertEquals("Opening line must be kept", 0, kept.first().firstLineIndex)
        assertEquals("Closing line must be kept", lines.lastIndex, kept.last().lastLineIndex)

        // Chronological order, non-overlapping, and strict SubtitleLine edge alignment
        plan.segments.forEachIndexed { idx, seg ->
            assertEquals(lines[seg.firstLineIndex].start, seg.startMs)
            assertEquals(lines[seg.lastLineIndex].end, seg.endMs)
            assertTrue(seg.endMs > seg.startMs)
            if (idx > 0) {
                val prev = plan.segments[idx - 1]
                assertTrue("Segments out of order: $prev before $seg", prev.endMs <= seg.startMs)
                assertTrue("Line indices out of order", prev.lastLineIndex < seg.firstLineIndex)
            }
        }
    }

    @Test
    fun `kept passage never opens on a dangling continuation phrase without its cause`() {
        val (lines, chapters) = realisticTalkFixture()
        val videoDurationMs = lines.last().end

        val plan = CutEngine.build(
            lines = lines,
            chapters = chapters,
            videoDurationMs = videoDurationMs,
            targetDurationMs = 180_000L,
        )

        for (seg in plan.keptSegments) {
            val openingText = lines[seg.firstLineIndex].text.trim().lowercase()
            assertFalse(
                "Kept passage opened on dangling connector: '$openingText'",
                openingText.startsWith("and so that's why") ||
                    openingText.startsWith("so that's why") ||
                    openingText.startsWith("that's why") ||
                    openingText.startsWith("therefore") ||
                    openingText.startsWith("which means"),
            )
        }
    }

    @Test
    fun `tokenization handles Unicode whitespace safely without ICU regex syntax errors`() {
        val text = "Hello\u00A0world\u2003offline\u3000ranking,\tand\nfocus!"
        val tokens = CutEngine.tokenize(text)
        assertTrue(tokens.contains("hello"))
        assertTrue(tokens.contains("world"))
        assertTrue(tokens.contains("offline"))
        assertTrue(tokens.contains("ranking"))
        assertTrue(tokens.contains("focus"))
    }

    @Test
    fun `tap to restore re-inserts skipped segment by index and by position and updates played length`() {
        val (lines, chapters) = realisticTalkFixture()
        val videoDurationMs = lines.last().end

        val plan = CutEngine.build(
            lines = lines,
            chapters = chapters,
            videoDurationMs = videoDurationMs,
            targetDurationMs = 150_000L,
        )
        val skippedIdx = plan.segments.indexOfFirst { !it.kept }
        assertTrue("Expected at least one skipped segment", skippedIdx >= 0)
        val skipped = plan.segments[skippedIdx]

        // Restore by index
        val restoredByIdx = plan.restoreSegment(skippedIdx)
        assertTrue(restoredByIdx.segments[skippedIdx].kept)
        assertEquals(plan.playedDurationMs + skipped.durationMs, restoredByIdx.playedDurationMs)
        assertEquals(plan.keptCount + 1, restoredByIdx.keptCount)

        // Restore by tap position inside the skipped segment
        val midPos = (skipped.startMs + skipped.endMs) / 2
        val restoredByPos = plan.restoreAtPosition(midPos)
        assertTrue(restoredByPos.segments[skippedIdx].kept)
        assertEquals(plan.playedDurationMs + skipped.durationMs, restoredByPos.playedDurationMs)

        // Tapping an already-kept segment is a no-op
        val keptSeg = plan.keptSegments.first()
        val unchanged = plan.restoreAtPosition((keptSeg.startMs + keptSeg.endMs) / 2)
        assertEquals(plan, unchanged)
    }
}
