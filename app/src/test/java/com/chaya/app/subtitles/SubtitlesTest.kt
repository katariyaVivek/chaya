package com.chaya.app.subtitles

import com.chaya.app.SharedFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.util.Locale

/** Subtitles read, timed, picked and written from the shared `desktop/core/tests/fixtures/subtitles.json` fixture. */
class SubtitlesTest {

    private val fixture = SharedFixtures.load("subtitles.json")

    @Test
    fun `shared parse fixture cases match`() {
        for (case in fixture.objList("parse")) {
            val name = case.str("name")
            val expected = case.objList("expected").map {
                SubtitleLine(it.long("start"), it.long("end"), it.str("text"))
            }
            assertEquals(name, expected, Subtitles.parse(case.str("input")))
        }
    }

    @Test
    fun `shared words and clean fixture cases match`() {
        for (case in fixture.objList("words")) {
            val input = case.str("input")
            assertEquals(input, case.strList("expected"), Subtitles.words(input))
        }
        for (case in fixture.objList("clean")) {
            val input = case.str("input")
            assertEquals(input, case.str("expected"), Subtitles.clean(input))
        }
    }

    @Test
    fun `shared times and timings fixture cases match`() {
        for (case in fixture.objList("times")) {
            val input = case.str("input")
            assertEquals(input, case.optLong("expected"), Subtitles.time(input))
        }
        for (case in fixture.objList("timings")) {
            val input = case.str("input")
            val expected = case.optLongList("expected")?.let { it[0] to it[1] }
            assertEquals(input, expected, Subtitles.timing(input))
        }
    }

    @Test
    fun `shared to_srt fixture cases match and round-trip`() {
        for (case in fixture.objList("to_srt")) {
            val name = case.str("name")
            val lines = case.objList("lines").map {
                SubtitleLine(it.long("start"), it.long("end"), it.str("text"))
            }
            val srt = Subtitles.toSrt(lines)
            assertEquals(name, case.str("expected"), srt)
            assertEquals("$name round-trip", lines, Subtitles.parse(srt))
        }
    }

    private fun line(start: Long, end: Long) = SubtitleLine(start, end, "$start")

    @Test
    fun `shared timeline fixture cases match`() {
        for (case in fixture.objList("timelines")) {
            val name = case.str("name")
            val lines = case.arr("lines").map { entry ->
                val pair = entry as List<*>
                line((pair[0] as Number).toLong(), (pair[1] as Number).toLong())
            }
            val expectedSpans = case.arr("expected_spans").map { entry ->
                val triple = entry as List<*>
                SubtitleSpan(
                    (triple[0] as Number).toLong(),
                    (triple[1] as Number).toLong(),
                    (triple[2] as Number).toInt(),
                )
            }
            val spans = Subtitles.timeline(lines)
            assertEquals(name, expectedSpans, spans)
            assertEquals("$name reference", referenceTimeline(lines), spans)
            for (query in case.objList("queries")) {
                val at = query.long("at")
                assertEquals("$name at $at", query.optInt("expected"), Subtitles.lineAt(spans, at))
            }
        }
    }

    /** Original O(N^2) backward scan kept as a test-only oracle for equivalence and benchmarking. */
    private fun referenceTimeline(lines: List<SubtitleLine>): List<SubtitleSpan> {
        val edges = lines.flatMap { listOf(it.start, it.end) }.distinct().sorted()
        val spans = mutableListOf<SubtitleSpan>()
        for (k in 0 until edges.size - 1) {
            val start = edges[k]
            val end = edges[k + 1]
            val line = lines.indexOfLast { it.start <= start && it.end >= end }
            if (line < 0) continue
            val last = spans.lastOrNull()
            if (last != null && last.line == line && last.end == start) {
                spans[spans.lastIndex] = last.copy(end = end)
            } else {
                spans.add(SubtitleSpan(start, end, line))
            }
        }
        return spans
    }

    private class SplitMix64(private var state: Long) {
        fun nextLong(): Long {
            state += -7046029254386353131L // 0x9e3779b97f4a7c15
            var z = state
            z = (z xor (z ushr 30)) * -4658895280553007687L // 0xbf58476d1ce4e5b9
            z = (z xor (z ushr 27)) * -7723592293110705685L // 0x94d049bb133111eb
            return z xor (z ushr 31)
        }

        fun nextInt(bound: Int): Int = ((nextLong() ushr 1) % bound).toInt()
        fun nextLong(bound: Long): Long = (nextLong() ushr 1) % bound
    }

    @Test
    fun `timeline matches reference scan across seeded random cases`() {
        val rng = SplitMix64(0x5EED_C0DE_1234_5678L)
        for (case in 0 until 600) {
            val count = rng.nextInt(45) + if (case % 10 != 0) 1 else 0
            val mode = case % 6
            val lines = MutableList(count) { i ->
                val (start, end) = when (mode) {
                    // Dense overlaps in a small timestamp window
                    0 -> {
                        val a = rng.nextLong(12) * 100L
                        a to (a + (rng.nextLong(8) + 1L) * 100L)
                    }
                    // Nested intervals with occasional short overlays
                    1 -> {
                        val a = i * 50L
                        a to (a + (rng.nextLong(10) + 1L) * 200L)
                    }
                    // Heavy identical timestamps and touching boundaries
                    2 -> {
                        val a = rng.nextLong(5) * 500L
                        a to (a + (rng.nextLong(3) + 1L) * 500L)
                    }
                    // Mix of valid, zero-length, and reversed intervals
                    3 -> {
                        val a = rng.nextLong(20) * 100L
                        val b = rng.nextLong(20) * 100L
                        a to b
                    }
                    // Unsorted random intervals including degenerate ones
                    4 -> {
                        val a = rng.nextLong(30) * 100L
                        val b = when (rng.nextInt(5)) {
                            0 -> a
                            1 -> (a - (rng.nextLong(5) + 1L) * 100L).coerceAtLeast(0L)
                            else -> a + (rng.nextLong(10) + 1L) * 100L
                        }
                        a to b
                    }
                    // Mostly sorted with occasional out-of-order entries
                    else -> {
                        val base = i * 100L
                        val start = if (rng.nextInt(4) == 0) rng.nextLong(base.coerceAtLeast(1L)) else base
                        start to (start + rng.nextLong(6) * 100L)
                    }
                }
                line(start, end)
            }
            if (mode == 0 || mode == 1 || mode == 2) {
                lines.sortBy { it.start }
            }
            assertEquals(
                "mismatch on seeded case $case (mode $mode, count $count)",
                referenceTimeline(lines),
                Subtitles.timeline(lines),
            )
        }
    }

    private fun realisticTrack(count: Int): List<SubtitleLine> {
        val lines = ArrayList<SubtitleLine>(count)
        var cursor = 0L
        for (i in 0 until count) {
            val start = if (i > 0 && i % 20 < 3) (cursor - 500L).coerceAtLeast(0L) else cursor
            val end = start + 2000L
            lines.add(line(start, end))
            cursor = end
        }
        return lines
    }

    private fun nestedTrack(count: Int): List<SubtitleLine> =
        List(count) { i -> line(i * 10L, (2 * count - i) * 10L) }

    private fun medianNanos(runs: Int, block: () -> Int): Long {
        val samples = LongArray(runs)
        var checksum = 0
        for (r in 0 until runs) {
            val started = System.nanoTime()
            checksum = checksum xor block()
            samples[r] = System.nanoTime() - started
        }
        assertTrue(checksum != Int.MIN_VALUE)
        samples.sort()
        return samples[runs / 2]
    }

    @Test
    fun `timeline scales subquadratically and beats reference scan on long tracks`() {
        Assume.assumeTrue(java.lang.Boolean.getBoolean("chaya.benchmarks"))

        // Warm up JIT before timing
        val warmup = nestedTrack(600)
        repeat(8) {
            Subtitles.timeline(warmup)
            referenceTimeline(warmup)
        }

        val workloads = listOf("15% overlap" to ::realisticTrack, "nested overlaps" to ::nestedTrack)
        for ((label, generator) in workloads) {
            for (count in intArrayOf(1_000, 3_000, 5_000)) {
                val lines = generator(count)
                val beforeNs = medianNanos(3) { referenceTimeline(lines).size }
                val afterNs = medianNanos(7) { Subtitles.timeline(lines).size }
                val speedup = beforeNs.toDouble() / afterNs.toDouble().coerceAtLeast(1.0)
                println(
                    "[kotlin] ${label.padEnd(15)} n=${count.toString().padStart(5)} | " +
                        "before=${"%.3f".format(beforeNs / 1e6)} ms | " +
                        "after=${"%.3f".format(afterNs / 1e6)} ms | speedup=${"%.1f".format(speedup)}x",
                )
            }
        }

        val small = nestedTrack(1_000)
        val large = nestedTrack(5_000)
        val tSmallNs = medianNanos(7) { Subtitles.timeline(small).size }
        val tLargeNs = medianNanos(7) { Subtitles.timeline(large).size }
        assertTrue(
            "5,000-line nested timeline took ${tLargeNs / 1e6} ms (expected < 150 ms)",
            tLargeNs < 150_000_000L,
        )
        // O(N log N) ratio for 5x input is ~6.2x; O(N^2) is ~25x.
        val ratio = tLargeNs.toDouble() / tSmallNs.toDouble().coerceAtLeast(100_000.0)
        assertTrue(
            "scaling ratio 5000/1000 was ${"%.2f".format(ratio)}x (t1000=${tSmallNs / 1e6}ms, t5000=${tLargeNs / 1e6}ms)",
            ratio < 15.0,
        )
    }

    private fun track(language: String, automatic: Boolean) =
        SubtitleTrack(language, "https://subs.example/$language", automatic)

    @Test
    fun `shared pick and file_language fixture cases match`() {
        for (case in fixture.objList("pick")) {
            val name = case.str("name")
            val tracks = case.objList("tracks").map {
                track(it.str("language"), it.bool("automatic"))
            }
            assertEquals(name, case.optStr("expected"), Subtitles.pick(tracks, case.optStr("video_language"))?.language)
        }
        for (case in fixture.objList("file_language")) {
            val input = case.str("input")
            assertEquals(input, case.optStr("expected"), Subtitles.fileLanguage(input))
        }
    }

    @Test
    fun `what is saved with a video names its file's language and carries the video's headers`() {
        val headers = mapOf("Referer" to "https://www.youtube.com/")
        val saved = Subtitles.toSave(listOf(track("en-orig", true)), "en", headers)
        assertEquals(SubtitleSource("en", "https://subs.example/en-orig", headers), saved)
        assertNull(Subtitles.toSave(listOf(track("fr", true)), "en", headers))
    }

    @Test
    fun `pick, fileLanguage, and toSave fold ASCII tags under Turkish locale`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr"))
            val tracks = listOf(track("it", false), track("ID-orig", true))
            assertEquals("it", Subtitles.pick(tracks, "IT")?.language)
            assertEquals("ID-orig", Subtitles.pick(tracks, "id")?.language)
            assertEquals("it", Subtitles.fileLanguage("IT"))
            assertEquals("id", Subtitles.fileLanguage("ID-orig"))
            val headers = mapOf("Referer" to "https://www.youtube.com/")
            assertEquals(
                SubtitleSource("it", "https://subs.example/it", headers),
                Subtitles.toSave(tracks, "IT", headers),
            )
            assertEquals(
                SubtitleSource("id", "https://subs.example/ID-orig", headers),
                Subtitles.toSave(tracks, "id", headers),
            )
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `trimSpaces, codePointLength, and takeCodePoints handle Unicode spaces, emoji, and edge limits`() {
        assertEquals("hello\u2009world", Subtitles.trimSpaces("\u00A0\u3000hello\u2009world\u3000\u00A0"))
        assertEquals("", Subtitles.trimSpaces("\u00A0\u3000"))
        assertEquals("", Subtitles.trimSpaces(""))

        assertEquals(0, Subtitles.codePointLength(""))
        assertEquals(3, Subtitles.codePointLength("a😀b"))
        assertEquals(5, Subtitles.codePointLength("😀".repeat(5)))

        assertEquals("", Subtitles.takeCodePoints("", 5))
        assertEquals("", Subtitles.takeCodePoints("a😀b", 0))
        assertEquals("", Subtitles.takeCodePoints("a😀b", -1))
        assertEquals("a😀", Subtitles.takeCodePoints("a😀b", 2))
        assertEquals("a😀b", Subtitles.takeCodePoints("a😀b", 3))
        assertEquals("a😀b", Subtitles.takeCodePoints("a😀b", 10))
        assertEquals("😀😀", Subtitles.takeCodePoints("😀😀", 3))
    }
}
