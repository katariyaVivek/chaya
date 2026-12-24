package com.chaya.app.subtitles

import com.chaya.app.JsonObj
import com.chaya.app.SharedFixtures
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Shared cases from `desktop/core/tests/fixtures/clips.json`, plus snap, naming, loudness, and storage tests. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClipsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val fixture = SharedFixtures.load("clips.json")

    private fun new(name: String, start: Long, end: Long) = NewClip(name, start, end)

    private fun parseClips(list: List<JsonObj>) = list.map {
        Clip(it.int("id"), it.str("name"), it.long("start"), it.long("end"))
    }

    @Test
    fun `shared scenarios fixture cases match`() {
        for (scenario in fixture.objList("scenarios")) {
            val scenarioName = scenario.str("name")
            var clips = emptyList<Clip>()
            for ((idx, step) in scenario.objList("steps").withIndex()) {
                val label = "$scenarioName step $idx"
                when (val op = step.str("op")) {
                    "add" -> {
                        val items = step.objList("items").map {
                            new(it.str("name"), it.long("start"), it.long("end"))
                        }
                        val (next, ids) = Clips.add(clips, items, step.optLong("duration"))
                        val expectedIds = step.arr("expected_ids").map { (it as? Number)?.toInt() }
                        assertEquals("$label ids", expectedIds, ids)
                        clips = next
                    }
                    "remove" -> {
                        val removed = Clips.remove(clips, step.int("id"))
                        assertEquals("$label removed", step.bool("expected_removed"), removed != null)
                        if (removed != null) clips = removed
                    }
                    "change" -> {
                        val c = step.obj("clip")
                        val changed = Clips.change(
                            clips,
                            Clip(c.int("id"), c.str("name"), c.long("start"), c.long("end")),
                            step.optLong("duration"),
                        )
                        assertEquals("$label changed", step.bool("expected_changed"), changed != null)
                        if (changed != null) clips = changed
                    }
                    else -> error("Unknown op '$op' in $label")
                }
                assertEquals("$label clips", parseClips(step.objList("expected_clips")), clips)
            }
        }
    }

    @Test
    fun `shared limits fixture case matches`() {
        val limits = fixture.obj("limits")
        val longName = limits.str("repeat_word").repeat(limits.int("repeat_count"))
        val expectedNameLength = limits.int("expected_name_length")
        val expectedMost = limits.int("expected_most")
        assertEquals(expectedNameLength, Clips.LONGEST_NAME)
        assertEquals(expectedMost, Clips.MOST)
        val (clips, _) = Clips.add(emptyList(), listOf(new(longName, 0, 1_000)), null)
        assertEquals(expectedNameLength, clips[0].name.length)
        val extra = limits.int("extra_over_most")
        val (many, ids) = Clips.add(clips, (1L..expectedMost + extra).map { new("", it * 1_000, it * 1_000 + 800) }, null)
        assertEquals(expectedMost, many.size)
        assertEquals(limits.int("expected_rejected"), ids.count { it == null })
    }

    @Test
    fun `an edge snaps to the nearest line within a second and a half, else to a tenth of a second`() {
        val lines = listOf(SubtitleLine(10_000, 12_000, "One."), SubtitleLine(13_000, 15_000, "Two."))
        val starts = Clips.edges(lines, listOf(Chapter(30_000, 40_000, "Later")), start = true)
        assertEquals(listOf(10_000L, 13_000L, 30_000L), starts)
        assertEquals(13_000L, Clips.snap(starts, 12_100))
        assertEquals(29_000L + 1_000, Clips.snap(starts, 28_800))
        assertEquals(21_200L, Clips.snap(starts, 21_234))
        val clip = Clip(1, "A", 10_000, 15_000)
        assertEquals("never shorter than the shortest", 14_500L, Clips.moveEdge(clip, true, 14_900, emptyList(), null).start)
        assertEquals("never past the end", 16_000L, Clips.moveEdge(clip, false, 40_000, emptyList(), 16_000).end)
        assertEquals(5_000L..20_000L, Clips.window(clip, 60_000))
    }

    @Test
    fun `start handles snap to chapter starts and end handles snap to chapter ends`() {
        val lines = listOf(SubtitleLine(1_000, 4_000, "One."), SubtitleLine(12_500, 15_000, "Two."))
        val chapters = listOf(Chapter(0, 10_000, "First"), Chapter(20_000, 30_000, "Second"))

        val starts = Clips.edges(lines, chapters, start = true)
        val ends = Clips.edges(lines, chapters, start = false)

        assertEquals(listOf(1_000L, 12_500L, 0L, 20_000L), starts)
        assertEquals(listOf(4_000L, 15_000L, 10_000L, 30_000L), ends)

        // Start handle snaps to chapter.start (20_000), not chapter.end (10_000 or 30_000)
        assertEquals(20_000L, Clips.snap(starts, 19_200))
        assertEquals(9_200L, Clips.snap(starts, 9_200))

        // End handle snaps to chapter.end (10_000 and 30_000), not chapter.start (20_000)
        assertEquals(10_000L, Clips.snap(ends, 9_200))
        assertEquals(30_000L, Clips.snap(ends, 29_100))
        assertEquals(19_200L, Clips.snap(ends, 19_200))

        // moveEdge applies start/end chapter snapping through Clips.edges
        val clip = Clip(1, "A", 5_000, 25_000)
        assertEquals(20_000L, Clips.moveEdge(clip, start = true, ms = 19_200, edges = starts, duration = 40_000).start)
        assertEquals(10_000L, Clips.moveEdge(clip, start = false, ms = 9_200, edges = ends, duration = 40_000).end)
        assertEquals(30_000L, Clips.moveEdge(clip, start = false, ms = 29_100, edges = ends, duration = 40_000).end)
    }

    @Test
    fun `lines chosen either way round, and a clip named from its first line`() {
        assertEquals(2..5, Clips.chosen(10, 5, 2))
        assertEquals(8..9, Clips.chosen(10, 8, 40))
        assertNull(Clips.chosen(0, 0, 0))
        assertEquals("So here is the thing about rivers", Clips.nameFrom("So here is the thing about rivers."))
        assertEquals("A sentence that goes on for much longer", Clips.nameFrom("A sentence that goes on for much longer than forty letters."))
    }

    @Test
    fun `the sound's loudness is the loudest moment of each fiftieth of a second, channels together`() {
        val meter = PeakMeter(sampleRate = 100, channels = 2, perSecond = 50)
        // Two frames a peak: (100, -200), (50, 0) | (32767, 0), (0, 0) | (-16384, 0)
        listOf<Short>(100, -200, 50, 0, 32_767, 0, 0, 0, -16_384, 0).forEach(meter::add)
        assertArrayEquals(byteArrayOf(2, 255.toByte(), 128.toByte()), meter.peaks())
        assertEquals(0, PeakMeter.byte(0))
        assertEquals(255, PeakMeter.byte(32_768))
    }

    @Test
    fun `clips are kept beside the subtitles and go with them`() {
        val dir = folder.newFolder()
        val store = ClipStore(dir)
        assertTrue(store.load(12).isEmpty())
        val clips = listOf(Clip(1, "A", 0, 1_000), Clip(3, "B", 5_000, 9_000))
        store.keep(12, clips)
        assertEquals(clips, store.load(12))
        SubtitleStore(dir).forget(12)
        assertTrue(store.load(12).isEmpty())
    }

    @Test
    fun `tidyName, add, change, and nameFrom fold Unicode spaces and truncate by code points`() {
        assertEquals("hello world", Clips.tidyName("\u00A0hello\u3000world\u00A0"))
        assertEquals("", Clips.tidyName("\u00A0\u3000"))

        val prefix = "a".repeat(Clips.LONGEST_NAME - 1)
        val expected = "${prefix}😀"
        assertEquals(expected, Clips.tidyName("${prefix}😀tail"))

        val (added, _) = Clips.add(
            emptyList(),
            listOf(new("\u00A0${prefix}😀tail\u3000", 0, 1_000), new("\u00A0\u3000", 2_000, 3_000)),
            null,
        )
        assertEquals(expected, added[0].name)
        assertEquals("Clip 2", added[1].name)

        val renamed = Clips.change(added, Clip(1, "\u00A0new\u3000name\u00A0", 0, 1_000), null)!!
        assertEquals("new name", renamed[0].name)
        val kept = Clips.change(renamed, Clip(1, "\u00A0\u3000", 0, 1_000), null)!!
        assertEquals("new name", kept[0].name)

        assertEquals("Hello world", Clips.nameFrom("\u00A0Hello\u3000world.\u00A0"))
        val twoEmojiWords = "${"😀".repeat(20)}\u3000${"😀".repeat(19)}."
        assertEquals("${"😀".repeat(20)} ${"😀".repeat(19)}", Clips.nameFrom(twoEmojiWords))
        assertEquals("😀".repeat(40), Clips.nameFrom("😀".repeat(45)))
    }
}
