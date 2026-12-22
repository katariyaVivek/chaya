package com.chaya.app.subtitles

import com.chaya.app.SharedFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Subtitles put right from the shared `desktop/core/tests/fixtures/fix.json` fixture, plus Android wording. */
class SubtitleFixesTest {

    private val fixture = SharedFixtures.load("fix.json")

    private fun times(lines: List<SubtitleLine>) = lines.map { it.start to it.end }

    private val walk = fixture.objList("walk").map {
        SubtitleLine(it.long("start"), it.long("end"), it.str("text"))
    }

    @Test
    fun `shared retime fixture cases match`() {
        for (case in fixture.objList("retime")) {
            val name = case.str("name")
            val askObj = case.obj("ask")
            val ask = when (val kind = askObj.str("kind")) {
                "shift" -> Retiming.Shift(askObj.long("by"))
                "through" -> Retiming.Through(
                    fixed = askObj.long("fixed"),
                    from = askObj.long("from"),
                    to = askObj.long("to"),
                )
                else -> error("Unknown ask kind '$kind' in $name")
            }
            val retime = Retime.of(ask)
            assertEquals("$name scale", case.double("expected_scale"), retime.scale, 1e-9)
            assertEquals("$name offset", case.double("expected_offset"), retime.offset, 1e-9)
            val expectedTimes = case.arr("expected_times").map { entry ->
                val pair = entry as List<*>
                (pair[0] as Number).toLong() to (pair[1] as Number).toLong()
            }
            assertEquals(name, expectedTimes, times(retime.apply(walk)))
        }
    }

    @Test
    fun `shared retime_words fixture cases match`() {
        val words = fixture.objList("words").map {
            SubtitleWord(it.str("text"), it.long("start"), it.long("end"))
        }
        for (case in fixture.objList("retime_words")) {
            val name = case.str("name")
            val askObj = case.obj("ask")
            val ask = when (val kind = askObj.str("kind")) {
                "shift" -> Retiming.Shift(askObj.long("by"))
                "through" -> Retiming.Through(
                    fixed = askObj.long("fixed"),
                    from = askObj.long("from"),
                    to = askObj.long("to"),
                )
                else -> error("Unknown ask kind '$kind' in $name")
            }
            val expected = case.objList("expected_words").map {
                SubtitleWord(it.str("text"), it.long("start"), it.long("end"))
            }
            assertEquals(name, expected, Retime.of(ask).applyWords(words))
        }
    }

    @Test
    fun `shared with_text and long_text fixture cases match`() {
        for (case in fixture.objList("with_text")) {
            val name = case.str("name")
            val fixed = SubtitleFixes.withText(walk, case.int("index"), case.str("text"))
            assertEquals(name, case.optStrList("expected_texts"), fixed?.map { it.text })
            if (case.bool("preserves_times")) {
                assertEquals("$name preserves times", times(walk), times(fixed!!))
            }
        }
        val longText = fixture.obj("long_text")
        val text = longText.str("repeat_char").repeat(longText.int("repeat_count"))
        val expectedLength = longText.int("expected_length")
        assertEquals(expectedLength, SubtitleFixes.LONGEST_TEXT)
        assertEquals(expectedLength, SubtitleFixes.withText(walk, longText.int("index"), text)!![longText.int("index")].text.length)
    }

    @Test
    fun `what a shift did is said in seconds`() {
        assertEquals("Lines moved 1.5 s later.", SubtitleFixes.moved(1_500))
        assertEquals("Lines moved 0.1 s earlier.", SubtitleFixes.moved(-100))
        assertEquals("Lines moved 2 s later.", SubtitleFixes.moved(2_000))
        assertTrue(SubtitleFixes.moved(0).startsWith("Lines left"))
    }

    @Test
    fun `withText trims Unicode spaces and truncates by code points without splitting emoji`() {
        val trimmed = SubtitleFixes.withText(walk, 0, "\u00A0first line\u3000\n\u00A0\u3000\n\u3000second line\u00A0")!!
        assertEquals("first line\nsecond line", trimmed[0].text)

        val removed = SubtitleFixes.withText(walk, 0, "\u00A0\u3000")!!
        assertEquals(walk.size - 1, removed.size)

        val prefix = "a".repeat(SubtitleFixes.LONGEST_TEXT - 1)
        val truncated = SubtitleFixes.withText(walk, 0, "${prefix}😀tail")!![0].text
        assertEquals("${prefix}😀", truncated)
        assertEquals(SubtitleFixes.LONGEST_TEXT, Subtitles.codePointLength(truncated))
    }
}
