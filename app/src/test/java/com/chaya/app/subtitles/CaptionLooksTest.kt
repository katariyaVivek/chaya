package com.chaya.app.subtitles

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for caption styles, `wordsOf` matching, `One at a time` grouping, animations, and cue slicing. */
class CaptionLooksTest {

    private fun word(text: String, start: Long, end: Long) = SubtitleWord(text, start, end)

    @Test
    fun `caption looks define all seven styles with Box as default static look`() {
        assertEquals(
            listOf("Box", "Outline", "Large", "Highlight", "Karaoke", "Pop", "One at a time"),
            CaptionLook.entries.map { it.label },
        )
        assertEquals(listOf(CaptionLook.BOX, CaptionLook.OUTLINE, CaptionLook.LARGE), CaptionLook.staticLooks)
        assertFalse(CaptionLook.BOX.byWord)
        assertFalse(CaptionLook.OUTLINE.byWord)
        assertFalse(CaptionLook.LARGE.byWord)
        assertTrue(CaptionLook.HIGHLIGHT.byWord)
        assertTrue(CaptionLook.KARAOKE.byWord)
        assertTrue(CaptionLook.POP.byWord)
        assertTrue(CaptionLook.ONE_AT_A_TIME.byWord)
        assertFalse(CaptionLook.HIGHLIGHT.isContinuous)
        assertFalse(CaptionLook.ONE_AT_A_TIME.isContinuous)
        assertTrue(CaptionLook.KARAOKE.isContinuous)
        assertTrue(CaptionLook.POP.isContinuous)
        assertTrue(CaptionLook.ONE_AT_A_TIME.raised)
    }

    @Test
    fun `wordsOf matches exact contiguous words within slack and returns null for edited lines`() {
        val words = listOf(
            word("Earlier", 100, 400),
            word("Hello", 1_000, 1_400),
            word("world,", 1_450, 1_900),
            word("welcome", 2_000, 2_500),
            word("home.", 2_550, 3_000),
            word("Later", 5_000, 5_400),
        )
        // Line starts slightly after first word and ends slightly before last word (within 1000ms slack)
        val intact = SubtitleLine(1_200, 2_800, "Hello world,\nwelcome home.")
        val matched = CaptionLooks.wordsOf(intact, words)
        assertNotNull(matched)
        assertEquals(listOf("Hello", "world,", "welcome", "home."), matched!!.map { it.text })

        // Edited line: one word changed -> must fall back to null, never guessing timestamps
        val edited = SubtitleLine(1_200, 2_800, "Hello everyone,\nwelcome home.")
        assertNull(CaptionLooks.wordsOf(edited, words))

        // Downloaded SRT with no saved words -> null
        assertNull(CaptionLooks.wordsOf(intact, emptyList()))

        // Words outside 1000ms slack window -> null
        val farLine = SubtitleLine(10_000, 12_000, "Hello world,")
        assertNull(CaptionLooks.wordsOf(farLine, words))
    }

    @Test
    fun `oneAtATimeGroups caps at 3 words and 16 characters and breaks on punctuation`() {
        val words = listOf(
            word("And", 0, 200),
            word("so", 200, 400),
            word("my", 400, 600),
            word("fellow", 600, 900),
            word("Americans,", 900, 1_400),
            word("ask", 1_500, 1_700),
            word("not", 1_700, 1_900),
            word("what", 1_900, 2_100),
            word("your", 2_100, 2_300),
            word("extraordinary", 2_300, 2_800),
            word("country!", 2_800, 3_200),
        )
        val groups = CaptionLooks.oneAtATimeGroups(words)
        val rendered = groups.map { range -> range.joinToString(" ") { words[it].text } }
        assertEquals(
            listOf(
                "And so my",          // 3 words, 9 chars
                "fellow",             // "fellow Americans," is 17 chars > 16 -> splits before Americans,
                "Americans,",         // ends with comma -> ends group
                "ask not what",       // 3 words, 12 chars
                "your",               // "your extraordinary" is 18 chars > 16 -> splits
                "extraordinary",      // 13 chars; "extraordinary country!" > 16 -> splits
                "country!",           // ends with exclamation
            ),
            rendered,
        )
        for (g in groups) {
            assertTrue("at most 3 words: $g", g.count() <= CaptionLooks.AT_A_TIME_WORDS)
            if (g.count() > 1) {
                val len = g.joinToString(" ") { words[it].text }.length
                assertTrue("at most 16 chars when multi-word: $len", len <= CaptionLooks.AT_A_TIME_CHARS)
            }
        }
    }

    @Test
    fun `activeWordIndex, karaokeFill, and popScale follow speech timing`() {
        val words = listOf(word("One", 500, 1_000), word("two", 1_200, 1_800))
        assertNull("before first word starts", CaptionLooks.activeWordIndex(words, 499))
        assertEquals(0, CaptionLooks.activeWordIndex(words, 500))
        assertEquals("stays active across pause until next starts", 0, CaptionLooks.activeWordIndex(words, 1_199))
        assertEquals(1, CaptionLooks.activeWordIndex(words, 1_200))

        assertEquals(0f, CaptionLooks.karaokeFill(words[0], 500), 0.001f)
        assertEquals(0.5f, CaptionLooks.karaokeFill(words[0], 750), 0.001f)
        assertEquals(1f, CaptionLooks.karaokeFill(words[0], 1_000), 0.001f)

        assertEquals(CaptionLooks.POP_PEAK_SCALE, CaptionLooks.popScale(words[0], 500), 0.001f)
        val mid = (CaptionLooks.POP_PEAK_SCALE + CaptionLooks.POP_REST_SCALE) / 2f
        assertEquals(mid, CaptionLooks.popScale(words[0], 500 + CaptionLooks.POP_SETTLE_MS / 2), 0.001f)
        assertEquals(CaptionLooks.POP_REST_SCALE, CaptionLooks.popScale(words[0], 500 + CaptionLooks.POP_SETTLE_MS), 0.001f)
    }

    @Test
    fun `cues matches words before slicing at clip edges and keeps translation static`() {
        val lines = listOf(
            SubtitleLine(1_000, 3_000, "Hello world."),
            SubtitleLine(3_500, 5_500, "Edited line."),
        )
        val translated = listOf("Bonjour le monde.", "Ligne modifiée.")
        val words = listOf(
            word("Hello", 1_000, 1_800),
            word("world.", 1_900, 2_900),
            word("Original", 3_500, 4_200),
            word("line.", 4_300, 5_400),
        )
        // Clip starts mid-first-line at 1500ms
        val cues = CaptionLooks.cues(lines, translated, words, CaptionLook.HIGHLIGHT, start = 1_500, end = 5_000)
        assertEquals(2, cues.size)

        // First cue matched in video time, shifted by -1500ms, translation kept separately
        assertEquals(0L to 1_500L, cues[0].start to cues[0].end)
        assertEquals("Hello world.", cues[0].text)
        assertEquals("Bonjour le monde.", cues[0].translation)
        assertEquals(listOf(-500L to 300L, 400L to 1_400L), cues[0].words?.map { it.start to it.end })

        // Second cue was edited -> falls back to static (words == null) while keeping translation
        assertEquals(2_000L to 3_500L, cues[1].start to cues[1].end)
        assertNull(cues[1].words)
        assertEquals("Ligne modifiée.", cues[1].translation)
    }

    @Test
    fun `encodeWords and decodeWords round-trip cleanly and ignore malformed JSON`() {
        val words = listOf(word("Hello,", 100, 500), word("world!", 600, 1_100))
        val encoded = CaptionLooks.encodeWords(words)
        assertEquals(words, CaptionLooks.decodeWords(encoded))
        assertEquals(emptyList<SubtitleWord>(), CaptionLooks.decodeWords("not json"))
    }
}
