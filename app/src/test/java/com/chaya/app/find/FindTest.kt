package com.chaya.app.find

import com.chaya.app.SharedFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the find boxes keep, by the cases both apps share (`desktop/core/tests/fixtures/find.json`). */
class FindTest {
    private val cases = SharedFixtures.load("find.json")

    @Test
    fun `text folds as the shared cases say`() {
        for (case in cases.objList("fold")) {
            assertEquals(case.str("name"), case.str("folded"), fold(case.str("text")))
        }
    }

    @Test
    fun `lists keep what the shared cases say`() {
        val wrong = cases.objList("lists").mapNotNull { case ->
            val items = case.strList("items")
            val also = if (case.contains("also")) case.strList("also") else emptyList()
            val kept = FindQuery(case.str("query")).keep(items.indices.toList()) { FindText(listOf(items[it]), listOfNotNull(also.getOrNull(it))) }
            val expected = Kept(case.intList("kept"), case.bool("closest"))
            "${case.str("name")}: $kept, not $expected".takeIf { kept != expected }
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    @Test
    fun `a query is its words, each once, longest first`() {
        fun words(typed: String) = FindQuery(typed).words.map { it.typed }
        assertEquals(listOf("walk", "park", "the"), words("  the Walk, the PARK!  "))
        assertEquals(listOf("que"), words("¿Qué?"))
        assertEquals(listOf("pepper", "salt"), words("salt & pepper"))
        assertEquals(emptyList<String>(), words(" ... "))
        assertTrue(FindQuery("  ").isEmpty)
        assertFalse(FindQuery("😂").isEmpty)
    }

    @Test
    fun `words do not run from one name into the next`() {
        val texts = listOf(FindText(listOf("Spider", "Man alive.mp4")))
        assertEquals(0, FindQuery("spiderman").keep(texts) { it }.items.size)
        // Nor with a slip.
        assertEquals(0, FindQuery("spidrman").keep(texts) { it }.items.size)
        assertEquals(1, FindQuery("alive spider").keep(texts) { it }.items.size)
    }

    @Test
    fun `beginning a word is told from being inside one`() {
        val text = FindText(listOf("Madison Beer"), listOf("https://music.example/beer"))
        assertTrue(FindQuery("beer mad").begins(text))
        assertTrue(FindQuery("music").begins(text))
        assertFalse(FindQuery("son").begins(text))
        assertFalse(FindQuery("mad eer").begins(text))
        // The first place it is found is inside a word; the second begins one
        assertTrue(FindQuery("art").begins(FindText(listOf("Heart art"))))
    }
}
