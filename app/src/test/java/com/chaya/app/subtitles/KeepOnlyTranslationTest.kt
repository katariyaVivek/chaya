package com.chaya.app.subtitles

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** A translation shown in place of the original, and one made the video's subtitles (*Keep only English*). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepOnlyTranslationTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val spanish = listOf(SubtitleLine(1_000, 2_000, "Hola."), SubtitleLine(3_000, 4_500, "Adiós."))
    private val english = Translation("es", "en", "Groq · llama", 1, listOf("Hello.", "Goodbye."))

    @Test
    fun `the version shown goes under the original, or in its place without the original's word timings`() {
        val under = VideoTranslations(listOf(english), shown = 0).captions(spanish)
        assertEquals(spanish, under.lines)
        assertEquals(listOf("Hello.", "Goodbye."), under.under)
        assertTrue(under.ownWords)

        val instead = VideoTranslations(listOf(english), shown = 0, place = TranslationPlace.INSTEAD).captions(spanish)
        assertEquals(listOf("Hello.", "Goodbye."), instead.lines.map { it.text })
        assertEquals("each line keeps its timing", spanish.map { it.start to it.end }, instead.lines.map { it.start to it.end })
        assertNull(instead.under)
        assertFalse(instead.ownWords)

        val half = english.copy(lines = listOf("Hello.", null))
        val partly = VideoTranslations(listOf(half), shown = 0, place = TranslationPlace.INSTEAD).captions(spanish)
        assertEquals("a line not translated yet keeps its own words", listOf("Hello.", "Adiós."), partly.lines.map { it.text })

        val none = VideoTranslations(listOf(english), shown = null, place = TranslationPlace.INSTEAD).captions(spanish)
        assertEquals(Captions(spanish, null), none)
        val stale = VideoTranslations(listOf(english), shown = 0, place = TranslationPlace.INSTEAD).captions(spanish.take(1))
        assertEquals("a version that no longer fits the lines is not shown", Captions(spanish.take(1), null), stale)
    }

    @Test
    fun `where it goes is kept, and stays when a version is deleted or another is shown`() {
        val store = TranslationStore(folder.newFolder())
        assertEquals("nothing to place yet", TranslationPlace.UNDER, store.place(12, TranslationPlace.INSTEAD).place)
        store.keep(12, english)
        store.keep(12, english.copy(to = "fr", lines = listOf("Bonjour.", "Au revoir.")))
        assertEquals(TranslationPlace.INSTEAD, store.place(12, TranslationPlace.INSTEAD).place)
        assertEquals(TranslationPlace.INSTEAD, store.load(12).place)
        assertEquals(TranslationPlace.INSTEAD, store.show(12, 0).place)
        assertEquals(TranslationPlace.INSTEAD, store.remove(12, 1).place)
        assertEquals(TranslationPlace.INSTEAD, store.load(12).place)
        assertEquals(TranslationPlace.UNDER, store.place(12, TranslationPlace.UNDER).place)
        assertEquals(TranslationPlace.UNDER, store.load(12).place)
        assertEquals(
            "a file from before has them under the original",
            TranslationPlace.UNDER,
            TranslationStore.fromJson(org.json.JSONObject("""{"shown":0,"versions":[]}""")).place,
        )
    }

    @Test
    fun `keeping only English makes it the subtitles, with their timings, and deletes the Spanish and its words`() {
        val dir = folder.newFolder()
        val subtitles = SubtitleStore(dir)
        val translations = TranslationStore(dir)
        File(dir, "12.es.srt").writeText(Subtitles.toSrt(spanish))
        assertTrue(subtitles.saveWords(12, listOf(SubtitleWord("Hola.", 1_000, 1_400))))
        File(dir, "13.es.srt").writeText(Subtitles.toSrt(spanish))
        translations.keep(12, english.copy(to = "fr", lines = listOf("Bonjour.", "Au revoir.")))
        translations.keep(12, english)

        val kept = keepOnlyTranslation(subtitles, translations, 12, 1)!!

        assertEquals("en", kept.language)
        assertEquals(listOf("Hello.", "Goodbye."), kept.lines.map { it.text })
        assertEquals(spanish.map { it.start to it.end }, kept.lines.map { it.start to it.end })
        assertEquals(kept.lines, subtitles.load(12)?.lines)
        assertFalse("the Spanish file is gone", File(dir, "12.es.srt").exists())
        assertFalse("its word timings were the Spanish words'", subtitles.hasWords(12))
        assertTrue("another download's subtitles stay", File(dir, "13.es.srt").isFile)
        val left = translations.load(12)
        assertEquals("the English version is the subtitles now; the French stays", listOf("fr"), left.versions.map { it.to })
        assertNull("none is shown, as the one shown became the subtitles", left.shown)
    }

    @Test
    fun `only a whole version that fits the lines can be kept, and nothing changes otherwise`() {
        val dir = folder.newFolder()
        val subtitles = SubtitleStore(dir)
        val translations = TranslationStore(dir)
        File(dir, "12.es.srt").writeText(Subtitles.toSrt(spanish))
        translations.keep(12, english.copy(lines = listOf("Hello.", null)))
        translations.keep(12, english.copy(to = "fr", lines = listOf("Bonjour.")))

        assertNull("half translated", keepOnlyTranslation(subtitles, translations, 12, 0))
        assertNull("made for other lines", keepOnlyTranslation(subtitles, translations, 12, 1))
        assertNull("no such version", keepOnlyTranslation(subtitles, translations, 12, 5))
        assertNull("no subtitles", keepOnlyTranslation(subtitles, translations, 14, 0))
        assertEquals("es", subtitles.load(12)?.language)
        assertEquals(2, translations.load(12).versions.size)
    }

    @Test
    fun `replacing the subtitles takes only a language a file name can hold`() {
        val dir = folder.newFolder()
        val subtitles = SubtitleStore(dir)
        File(dir, "12.es.srt").writeText(Subtitles.toSrt(spanish))
        assertFalse(subtitles.replace(12, "../en", spanish))
        assertFalse(subtitles.replace(12, "en", emptyList()))
        assertEquals("es", subtitles.load(12)?.language)
        assertTrue(subtitles.replace(12, "pt-BR", spanish))
        assertEquals(listOf("12.pt-BR.srt"), dir.list()!!.toList())
    }
}
