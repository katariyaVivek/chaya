package com.chaya.app.filesearch

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.chaya.app.ui.theme.ChayaTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The person's own sites: what they type, what is kept, and what is said of each. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class MySitesTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("test_sites", Context.MODE_PRIVATE)
    private val a = "https://a.example/"
    private val b = "https://b.example/films"
    private val plugin = "https://github.com/a/b/blob/main/c.py"

    @Test
    fun `an address is taken as it is typed, and anything else refused`() {
        assertEquals("https://example.org/films", MySites.addressOf("  example.org/films "))
        assertEquals("https://example.org/", MySites.addressOf("example.org"))
        assertEquals("https://example.org/?album=7", MySites.addressOf("example.org?album=7"))
        assertEquals("http://example.org/", MySites.addressOf("http://example.org#top"))
        assertEquals("https://example.org/f%C3%AAte/", MySites.addressOf("example.org/fête/"))
        listOf("", "films", "two words.org", "ftp://example.org", "javascript:1", "https://").forEach { assertNull(it, MySites.addressOf(it)) }
    }

    @Test
    fun `sites are kept in order across a restart, each once`() {
        MySites(prefs).apply {
            add(b)
            add(a)
            add(b)
        }
        assertEquals(listOf(b, a), MySites(prefs).addresses.value)
        MySites(prefs).remove(b)
        assertEquals(listOf(a), MySites(prefs).addresses.value)
    }

    @Test
    fun `what the engine says of each site is read`() {
        val states = SiteState.parse(
            """{"sites": [{"address": "$a", "count": 1200, "whole": false, "problem": null},
                {"address": "$b", "count": 0, "whole": true, "problem": "empty"},
                {"address": "$plugin", "count": 0, "whole": true, "plugin": true, "problem": null}]}""",
        )
        assertEquals(SiteState.Known(1200, whole = false), states[a])
        assertEquals("%,d files and pages so far".format(1200), states[a]!!.words)
        assertEquals(SiteState.Unread(SiteProblem.EMPTY), states[b])
        assertEquals(SiteState.Plugin, states[plugin])
        assertEquals(SiteProblem.NOT_A_PLUGIN, SiteProblem.of("not_a_plugin"))
        assertEquals(emptyMap<String, SiteState>(), SiteState.parse("nothing"))
    }

    @Test
    fun `a site added is read at once, and only the last reading counts`() = runTest {
        val readings = mutableListOf<Pair<List<String>, CompletableDeferred<Map<String, SiteState>>>>()
        val list = SiteList(backgroundScope, MySites(prefs)) { asked ->
            CompletableDeferred<Map<String, SiteState>>().also { readings += asked to it }.await()
        }
        list.add(a)
        runCurrent()
        list.add(b)
        runCurrent()
        assertEquals(listOf(listOf(a), listOf(a, b)), readings.map { it.first })
        assertEquals(mapOf(a to SiteState.Reading, b to SiteState.Reading), list.states.value)

        readings[1].second.complete(mapOf(a to SiteState.Known(3, true)))
        runCurrent()
        readings[0].second.complete(mapOf(a to SiteState.Known(1, false)))
        runCurrent()
        assertEquals(mapOf(a to SiteState.Known(3, true), b to SiteState.Unread(SiteProblem.UNAVAILABLE)), list.states.value)

        // The engine is told of the last one removed too, to forget it
        list.remove(a)
        list.remove(b)
        runCurrent()
        assertEquals(emptyList<String>(), readings.last().first)
        assertEquals(emptyMap<String, SiteState>(), list.states.value)
    }

    @Test
    fun `only a Python file on GitHub is a search plugin`() {
        listOf(plugin, "https://GitHub.com/a/b/blob/main/c.py", "https://raw.githubusercontent.com/a/b/main/c.py").forEach {
            assertTrue(it, MySites.isPlugin(it))
        }
        listOf("https://github.com/a/b", "https://a.example/github.com/c.py", "https://github.com.a.example/a/b/blob/main/c.py").forEach {
            assertFalse(it, MySites.isPlugin(it))
        }
    }

    @Test
    fun `a search plugin is added only after its warning is read`() {
        val added = mutableListOf<String>()
        composeRule.setContent {
            ChayaTheme { Column { MySitesContent(emptyList(), emptyMap(), { added += it }, {}) } }
        }
        val field = composeRule.onNode(hasSetTextAction())
        val add = composeRule.onNodeWithContentDescription("Add this site")
        field.performTextInput(plugin)
        add.performClick()
        composeRule.onNodeWithText("This is a search plugin: a program", substring = true).assertExists()
        assertEquals(emptyList<String>(), added)
        // Another address typed under the warning is warned of again
        field.performTextReplacement(plugin.replace("/c.py", "/d.py"))
        add.performClick()
        assertEquals(emptyList<String>(), added)
        add.performClick()
        assertEquals(listOf(plugin.replace("/c.py", "/d.py")), added)
    }

    @Test
    fun `a suggested plugin is warned of as any other, and suggested no more once added`() {
        val list = MySites(prefs)
        composeRule.setContent {
            ChayaTheme { Column { MySitesContent(list.addresses.collectAsState().value, emptyMap(), list::add, list::remove) } }
        }
        composeRule.onNodeWithText("Suggested plugin: Internet Archive torrents").performClick()
        composeRule.onNodeWithText("This is a search plugin: a program", substring = true).assertExists()
        assertEquals(emptyList<String>(), list.addresses.value)
        composeRule.onNodeWithContentDescription("Add this site").performClick()
        assertEquals(MySites.SUGGESTED.values.toList(), list.addresses.value)
        composeRule.onNodeWithText("Suggested plugin: Internet Archive torrents").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Remove Internet Archive torrents").assertExists()
    }

    @Test
    fun `a suggested plugin is a fixed version, and any plugin is called by its name and author`() {
        MySites.SUGGESTED.values.forEach {
            assertTrue(it, MySites.isPlugin(it) && MySites.addressOf(it) == it && Regex("/[0-9a-f]{40}/").containsMatchIn(it))
        }
        assertEquals("c, by a", nameOf(plugin))
        assertEquals("b.example/films", nameOf(b))
    }

    @Test
    fun `the sheet adds a site, says why it cannot, and removes one`() {
        val list = MySites(prefs)
        composeRule.setContent {
            ChayaTheme {
                Column { MySitesContent(list.addresses.collectAsState().value, mapOf(a to SiteState.Known(1, true)), list::add, list::remove) }
            }
        }
        composeRule.onNode(hasSetTextAction()).performTextInput("films")
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.onNodeWithText("That is not a site's address.").assertExists()
        composeRule.onNode(hasSetTextAction()).performTextReplacement("a.example")
        composeRule.onNodeWithContentDescription("Add this site").performClick()
        composeRule.onNodeWithText("1 file or page").assertExists()
        composeRule.onNode(hasSetTextAction()).performTextInput("https://a.example/")
        composeRule.onNodeWithContentDescription("Add this site").performClick()
        composeRule.onNodeWithText("That site is listed already.").assertExists()
        assertEquals(listOf(a), list.addresses.value)
        composeRule.onNodeWithContentDescription("Remove a.example").performClick()
        assertEquals(emptyList<String>(), list.addresses.value)
    }
}
