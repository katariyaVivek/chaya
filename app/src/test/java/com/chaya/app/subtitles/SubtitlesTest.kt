package com.chaya.app.subtitles

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** Subtitles read, timed, picked and written as Chaya for Windows does (`desktop/core/src/subtitles.rs`'s tests). */
class SubtitlesTest {

    private fun texts(lines: List<SubtitleLine>) = lines.map { it.text }

    @Test
    fun `an SRT is read with its times and lines`() {
        val srt = "\uFEFF1\r\n00:00:01,000 --> 00:00:02,500\r\nHello there.\r\n\r\n2\r\n00:01:02,050 --> 01:00:04,000\r\n" +
            "Two lines,\r\nof one subtitle.\r\n\r\n"
        assertEquals(
            listOf(
                SubtitleLine(1000, 2500, "Hello there."),
                SubtitleLine(62_050, 3_604_000, "Two lines,\nof one subtitle."),
            ),
            Subtitles.parse(srt),
        )
    }

    @Test
    fun `a VTT is read without its header, notes, styles or cue settings`() {
        val vtt = "WEBVTT - made by hand\nKind: captions\nLanguage: en\n\nSTYLE\n::cue { color: yellow }\n\n" +
            "NOTE a note,\nover two lines\n\nintro\n00:01.000 --> 00:04.000 align:start position:10%\n" +
            "<v Roger>Hi, <i>Bob</i>.</v>\n\n00:00:04.500 --> 00:00:06.000\n<c.yellow>Hello</c> &amp; goodbye\n"
        val lines = Subtitles.parse(vtt)
        assertEquals(listOf("Hi, Bob.", "Hello & goodbye"), texts(lines))
        assertEquals(1000L to 4000L, lines[0].start to lines[0].end)
        assertEquals(4500L to 6000L, lines[1].start to lines[1].end)
    }

    @Test
    fun `styling tags and overrides come off and entities are read`() {
        val srt = "1\n00:00:01,000 --> 00:00:02,000\n{\\an8}<font color=\"#ffff00\">Up <b>here</b></font>&nbsp;&lt;3\n\n" +
            "2\n00:00:03,000 --> 00:00:04,000\n<i></i>\n\n"
        // A line with nothing left is left out
        assertEquals(listOf("Up here <3"), texts(Subtitles.parse(srt)))
    }

    @Test
    fun `words part at Unicode's white space, a no-break space included, and nowhere else`() {
        assertEquals(listOf("a", "b", "c", "d", "e"), Subtitles.words(" a\u00A0b\u3000c\u2009\u0085d\t\r\ne "))
        // A zero-width space and a joiner are not white space: they stay inside the word
        assertEquals(listOf("a\u200Bb", "c\u2060d"), Subtitles.words("a\u200Bb c\u2060d"))
        assertEquals(emptyList<String>(), Subtitles.words(" \u00A0 "))
        assertEquals("Up here", Subtitles.clean("Up\u00A0\u00A0here"))
    }

    @Test
    fun `times are read in every spelling the files use`() {
        assertEquals(3_723_456L, Subtitles.time("01:02:03,456"))
        assertEquals(3_723_456L, Subtitles.time("01:02:03.456"))
        assertEquals(123_400L, Subtitles.time("02:03.4"))
        assertEquals(5000L, Subtitles.time("00:00:05"))
        assertEquals(62_000L, Subtitles.time("1:2"))
        assertNull(Subtitles.time("00:61.000"))
        assertNull(Subtitles.time("aa:00.000"))
        assertNull(Subtitles.time("00:00:01.0000"))
        assertNull(Subtitles.time("+1:00.000"))
        assertEquals(1000L to 2000L, Subtitles.timing("00:01.000 --> 00:02.000 line:0"))
        assertNull(Subtitles.timing("not --> a time"))
    }

    @Test
    fun `broken blocks are skipped and the rest kept`() {
        val srt = "1\n00:00:01,000 -> 00:00:02,000\nNo arrow.\n\n2\n00:00:05,000 --> 00:00:03,000\nBackwards.\n\n" +
            "3\n00:00:06,000 --> 00:00:07,000\nKept.\n"
        assertEquals(listOf("Kept."), texts(Subtitles.parse(srt)))
    }

    @Test
    fun `blocks parted by spaces rather than empty lines still part`() {
        val srt = "1\n00:00:01,000 --> 00:00:02,000\nFirst.\n \n2\n00:00:03,000 --> 00:00:04,000\nSecond.\n"
        assertEquals(listOf("First.", "Second."), texts(Subtitles.parse(srt)))
    }

    @Test
    fun `blocks parted by Unicode white space still part without keeping the next cue number`() {
        val nbspSrt = "1\n00:00:01,000 --> 00:00:02,000\nFirst.\n\u00A0\n2\n00:00:03,000 --> 00:00:04,000\nSecond.\n"
        assertEquals(listOf("First.", "Second."), texts(Subtitles.parse(nbspSrt)))
        val nelSrt = "1\n00:00:01,000 --> 00:00:02,000\nFirst.\n\u0085\n2\n00:00:03,000 --> 00:00:04,000\nSecond.\n"
        assertEquals(listOf("First.", "Second."), texts(Subtitles.parse(nelSrt)))
    }

    @Test
    fun `timings with Unicode whitespace around the start timestamp are read`() {
        assertEquals(1000L to 2000L, Subtitles.timing("\u00A000:00:01,000\u00A0-->\u00A000:00:02,000"))
        assertEquals(1000L to 2000L, Subtitles.timing("\u300000:01.000\u2009--> 00:02.000 line:0"))
        assertEquals(1000L to 2000L, Subtitles.timing("\u008500:00:01,000\u0085-->\u008500:00:02,000"))
        val srt = "1\n\u008500:00:01,000\u0085--> 00:00:02,000\nHello.\n"
        assertEquals(listOf(SubtitleLine(1000, 2000, "Hello.")), Subtitles.parse(srt))
    }

    @Test
    fun `lines come in the order they start`() {
        val srt = "2\n00:00:05,000 --> 00:00:06,000\nLater.\n\n1\n00:00:01,000 --> 00:00:02,000\nSooner.\n"
        assertEquals(listOf("Sooner.", "Later."), texts(Subtitles.parse(srt)))
    }

    /** YouTube's machine captions, as yt-dlp's VTT has them: each cue repeats the line before, with word times. */
    private val rolling = "WEBVTT\nKind: captions\nLanguage: en\n\n" +
        "00:00:00.000 --> 00:00:02.490 align:start position:0%\n \nall<00:00:00.400><c> right</c><00:00:00.800><c> so</c>\n\n" +
        "00:00:02.490 --> 00:00:02.500 align:start position:0%\nall right so\n \n\n" +
        "00:00:02.500 --> 00:00:05.000 align:start position:0%\nall right so\nhere<00:00:03.000><c> we</c><00:00:03.500><c> are</c>\n\n" +
        "00:00:05.000 --> 00:00:05.010 align:start position:0%\nhere we are\n \n\n" +
        "00:00:05.010 --> 00:00:07.000 align:start position:0%\nhere we are\nin<00:00:05.500><c> front</c>\n"

    @Test
    fun `YouTube's rolling captions become one line after another`() {
        val lines = Subtitles.parse(rolling)
        assertEquals(listOf("all right so", "here we are", "in front"), texts(lines))
        assertEquals(2500L to 5000L, lines[1].start to lines[1].end)
    }

    @Test
    fun `a line said twice in a film stays twice`() {
        val srt = "1\n00:00:01,000 --> 00:00:02,000\nNo!\n\n2\n00:00:02,000 --> 00:00:03,000\nNo!\n"
        assertEquals(listOf("No!", "No!"), texts(Subtitles.parse(srt)))
    }

    @Test
    fun `written as SRT and read again, the lines are the same`() {
        val lines = Subtitles.parse(rolling)
        val srt = Subtitles.toSrt(lines)
        assertTrue(srt, srt.startsWith("1\n00:00:00,000 --> 00:00:02,490\nall right so\n\n2\n"))
        assertEquals(lines, Subtitles.parse(srt))
        assertEquals(
            "01:02:03,456 --> 01:02:04,000",
            Subtitles.toSrt(listOf(SubtitleLine(3_723_456, 3_724_000, "a"))).split('\n')[1],
        )
    }

    private fun line(start: Long, end: Long) = SubtitleLine(start, end, "$start")

    @Test
    fun `the line at a time is the one running then, and none between lines`() {
        val spans = Subtitles.timeline(listOf(line(1000, 2000), line(3000, 4000)))
        assertNull(Subtitles.lineAt(spans, 0))
        assertEquals(0, Subtitles.lineAt(spans, 1000))
        assertEquals(0, Subtitles.lineAt(spans, 1999))
        // A line ends at its end
        assertNull(Subtitles.lineAt(spans, 2000))
        assertEquals(1, Subtitles.lineAt(spans, 3500))
        assertNull(Subtitles.lineAt(spans, 9000))
        assertNull(Subtitles.lineAt(emptyList(), 1000))
    }

    @Test
    fun `where lines overlap the later shows, and the earlier comes back after it`() {
        // A long line, a short one said over it, then one that starts as the long one ends.
        val spans = Subtitles.timeline(listOf(line(0, 5000), line(1000, 2000), line(5000, 6000)))
        assertEquals(
            listOf(
                SubtitleSpan(0, 1000, 0),
                SubtitleSpan(1000, 2000, 1),
                SubtitleSpan(2000, 5000, 0),
                SubtitleSpan(5000, 6000, 2),
            ),
            spans,
        )
        assertEquals(1, Subtitles.lineAt(spans, 1500))
        assertEquals(0, Subtitles.lineAt(spans, 2500))
        // Two lines starting together: the one listed later, as the file has them.
        assertEquals(1, Subtitles.lineAt(Subtitles.timeline(listOf(line(0, 3000), line(0, 1000))), 500))
    }

    @Test
    fun `timeline handles edge cases and unsorted inputs`() {
        // Empty input
        assertEquals(emptyList<SubtitleSpan>(), Subtitles.timeline(emptyList()))

        // Touching intervals produce contiguous non-overlapping spans
        val touching = listOf(line(0, 1000), line(1000, 2000), line(2000, 3500))
        assertEquals(
            listOf(
                SubtitleSpan(0, 1000, 0),
                SubtitleSpan(1000, 2000, 1),
                SubtitleSpan(2000, 3500, 2),
            ),
            Subtitles.timeline(touching),
        )

        // Identical spans: the last index in lines wins
        val identical = listOf(line(500, 1500), line(500, 1500), line(500, 1500))
        assertEquals(listOf(SubtitleSpan(500, 1500, 2)), Subtitles.timeline(identical))

        // Zero-length and reversed intervals never appear and never split a winning line's span
        val degenerateOnly = listOf(line(1000, 1000), line(2000, 1000))
        assertEquals(emptyList<SubtitleSpan>(), Subtitles.timeline(degenerateOnly))

        val mixedDegenerate = listOf(line(0, 5000), line(2000, 2000), line(4000, 1000), line(3000, 3000))
        assertEquals(listOf(SubtitleSpan(0, 5000, 0)), Subtitles.timeline(mixedDegenerate))

        // Unsorted inputs still follow largest-index-wins semantics identically to the reference scan
        val unsorted = listOf(line(2000, 5000), line(0, 4000), line(1000, 3000))
        assertEquals(referenceTimeline(unsorted), Subtitles.timeline(unsorted))
        assertEquals(
            listOf(
                SubtitleSpan(0, 1000, 1),
                SubtitleSpan(1000, 3000, 2),
                SubtitleSpan(3000, 4000, 1),
                SubtitleSpan(4000, 5000, 0),
            ),
            Subtitles.timeline(unsorted),
        )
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
    fun `the video's own language is saved, made subtitles before machine captions`() {
        val tracks = listOf(track("es", false), track("en-US", false), track("en-orig", true), track("en", true))
        assertEquals("en-US", Subtitles.pick(tracks, "en")?.language)
        val onlyMachine = listOf(track("de", true), track("en", true), track("en-orig", true))
        assertEquals("en-orig", Subtitles.pick(onlyMachine, "en")?.language)
        assertEquals("en", Subtitles.pick(listOf(track("en", true)), "en-GB")?.language)
        // A Spanish video with only English subtitles and Spanish captions: the captions, in the words spoken.
        val spanish = listOf(track("en", false), track("es-orig", true), track("en", true))
        assertEquals("es-orig", Subtitles.pick(spanish, "es")?.language)
    }

    @Test
    fun `without the video's language, the first subtitles or the original captions are saved`() {
        assertEquals("fr", Subtitles.pick(listOf(track("fr", false), track("en", false)), null)?.language)
        assertEquals("ja-orig", Subtitles.pick(listOf(track("fr", true), track("ja-orig", true)), null)?.language)
        // A machine translation never
        assertNull(Subtitles.pick(listOf(track("fr", true)), null))
        // Nothing in the video's language
        assertNull(Subtitles.pick(listOf(track("fr", false)), "de"))
        assertNull(Subtitles.pick(emptyList(), "en"))
    }

    @Test
    fun `languages are written into names as players read them`() {
        assertEquals("en", Subtitles.fileLanguage("en"))
        assertEquals("en", Subtitles.fileLanguage("en-orig"))
        assertEquals("pt-BR", Subtitles.fileLanguage("pt-BR"))
        assertEquals("zh-Hans", Subtitles.fileLanguage("zh-Hans"))
        assertEquals("es-419", Subtitles.fileLanguage("es-419"))
        assertEquals("en", Subtitles.fileLanguage("en-nP7-2PuUl7o"))
        assertEquals("en", Subtitles.fileLanguage("EN"))
        assertNull(Subtitles.fileLanguage("live_chat"))
        assertNull(Subtitles.fileLanguage("../x"))
        assertNull(Subtitles.fileLanguage("é1"))
        assertNull(Subtitles.fileLanguage(""))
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
}
