package com.chaya.app.subtitles

import com.chaya.app.SharedFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A video's chapters read from the shared `desktop/core/tests/fixtures/chapters.json` fixture, plus Android helpers. */
class ChaptersTest {

    private val fixture = SharedFixtures.load("chapters.json")

    @Test
    fun `shared read fixture cases match`() {
        for (case in fixture.objList("read")) {
            val name = case.str("name")
            val items = case.objList("items").map {
                ListedChapter(it.optDouble("start"), it.optDouble("end"), it.optStr("title"))
            }
            val expected = case.objList("expected").map {
                Chapter(it.long("start"), it.long("end"), it.str("title"))
            }
            assertEquals(name, expected, Chapters.read(items, case.optDouble("duration")))
        }
    }

    @Test
    fun `shared long title fixture case matches`() {
        val longTitle = fixture.obj("long_title")
        val text = longTitle.str("repeat_char").repeat(longTitle.int("repeat_count"))
        val expectedLength = longTitle.int("expected_length")
        assertEquals(expectedLength, Chapters.LONGEST_TITLE)
        val chapters = Chapters.read(listOf(ListedChapter(0.0, 1.0, text), ListedChapter(1.0, 2.0, null)), null)
        assertEquals(expectedLength, chapters[0].title.length)
    }

    @Test
    fun `the chapter playing is found by time, and none outside them`() {
        val chapters = listOf(Chapter(5_000, 10_000, "One"), Chapter(10_000, 20_000, "Two"))
        assertNull(Chapters.at(chapters, 4_999))
        assertEquals(0, Chapters.at(chapters, 5_000))
        assertEquals(0, Chapters.at(chapters, 9_999))
        assertEquals(1, Chapters.at(chapters, 10_000))
        assertNull(Chapters.at(chapters, 20_000))
        assertNull(Chapters.at(emptyList(), 0))
    }

    @Test
    fun `chapters kept as text come back as they were, and a damaged file gives none`() {
        val chapters = listOf(Chapter(0, 42_000, "Intro"), Chapter(42_000, 300_500, "The walk: part 2"))
        assertEquals(chapters, Chapters.fromText(Chapters.toText(chapters)))
        assertTrue(Chapters.fromText("").isEmpty())
        assertTrue(Chapters.fromText("0\t42000\tIntro\nnot a chapter\n").isEmpty())
        assertTrue(Chapters.fromText("0\t42000\tIntro\n50\t10\tEnds before it starts\n").isEmpty())
    }

    @Test
    fun `read truncates titles by Unicode code points without splitting emoji surrogate pairs`() {
        val prefix = "a".repeat(Chapters.LONGEST_TITLE - 1)
        val expected = "${prefix}😀"
        val chapters = Chapters.read(
            listOf(
                ListedChapter(0.0, 1.0, "\u00A0${prefix}😀extra\u3000"),
                ListedChapter(1.0, 2.0, null),
            ),
            null,
        )
        assertEquals(expected, chapters[0].title)
        assertEquals(Chapters.LONGEST_TITLE, Subtitles.codePointLength(chapters[0].title))
    }
}
