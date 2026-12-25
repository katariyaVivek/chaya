package com.chaya.app.browser

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import com.chaya.app.SharedLinks
import com.chaya.app.filesearch.FileSearchViewModel
import com.chaya.app.history.PagesToOpen
import com.chaya.app.home.Place
import com.chaya.app.ui.navigation.ChayaNavHost
import com.chaya.app.ui.navigation.Screen
import com.chaya.app.ui.navigation.goTo
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Back in Chaya's own screens, from each way a page is opened: it goes back the way the person came. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BrowserBackTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var nav: NavHostController

    @Before
    fun start() {
        rule.setContent {
            nav = rememberNavController()
            ChayaTheme { ChayaNavHost(nav) }
        }
        go(Place.BROWSE)
        // Tabs outlive a test, as they outlive the screen: each starts with one blank tab
        rule.onNode(hasContentDescription("Tabs (", substring = true)).performClick()
        rule.onNodeWithContentDescription("More tab actions").performClick()
        rule.onNodeWithText("Close all tabs").performClick()
        rule.onNodeWithText("Close all").performClick()
        rule.waitForIdle()
        assertShown(Screen.Browser, page = null, tabs = 1)
    }

    @After
    fun tearDown() {
        SharedLinks.pending.value?.let(SharedLinks::consume)
        PagesToOpen.pending.value?.let(PagesToOpen::consume)
    }

    private fun webViews(view: View): List<WebView> = when (view) {
        is WebView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { webViews(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun shownWebView(): WebView = webViews(rule.activity.window.decorView).single()

    private fun go(place: Place) {
        rule.runOnIdle { nav.goTo(place) }
        rule.waitForIdle()
    }

    /** The page the tab shown was sent to begins loading, as WebView says it; Robolectric's says nothing. */
    private fun begins(url: String) {
        rule.waitForIdle()
        rule.runOnIdle {
            val web = shownWebView()
            assertEquals(url, web.url)
            web.webViewClient.onPageStarted(web, url, null)
        }
        rule.waitForIdle()
    }

    /** A page in the tab shown, from an address or a bookmark. */
    private fun load(url: String) {
        rule.runOnIdle { PagesToOpen.open(url) }
        begins(url)
    }

    /** A page in a tab of its own: a result, or from the page shown its Web search. */
    private fun openInNewTab(url: String) {
        rule.runOnIdle { PagesToOpen.openInNewTab(url) }
        begins(url)
    }

    /** The page shown gets a page before it, as following a link in it does. */
    private fun followsLink() {
        rule.runOnIdle {
            val web = shownWebView()
            shadowOf(web).pushEntryToHistory("${web.url}")
            shadowOf(web).pushEntryToHistory("${web.url}next")
            assertTrue(web.canGoBack())
            web.webViewClient.doUpdateVisitedHistory(web, "${web.url}next", false)
        }
        rule.waitForIdle()
    }

    /** WebView went back to the tab's first page, and says so. */
    private fun assertWentBackInPage() {
        assertShown(Screen.Browser, page = rule.runOnIdle { shownWebView().url })
        rule.runOnIdle {
            val web = shownWebView()
            assertFalse(web.canGoBack())
            web.webViewClient.doUpdateVisitedHistory(web, "${web.url}", false)
        }
        rule.waitForIdle()
    }

    private fun back() {
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    private fun assertShown(screen: Screen, page: String? = null, tabs: Int? = null) {
        assertEquals(screen.route, rule.runOnIdle { nav.currentDestination?.route })
        if (screen != Screen.Browser) return
        assertEquals(page, rule.runOnIdle { shownWebView().url })
        tabs?.let { rule.onNodeWithContentDescription("Tabs ($it)").assertExists() }
        // The start page is on screen exactly when the tab has no page
        if (page == null) rule.onNodeWithText("History").assertExists() else rule.onNodeWithText("History").assertDoesNotExist()
    }

    private fun openResults(words: String = "") {
        rule.runOnIdle { nav.navigate(Screen.findFilesRoute(words)) }
        rule.waitForIdle()
        assertShown(Screen.FindFiles)
    }

    @Test
    fun `a search made from a result's page leaves the results that page came from`() {
        openResults("lecture")
        openInNewTab("https://files.example/lectures/")
        openResults("moon")
        assertEquals("moon", searchedFor())
        back()
        assertShown(Screen.Browser, page = "https://files.example/lectures/")
        back()
        assertShown(Screen.FindFiles)
        assertEquals("lecture", searchedFor())
    }

    /** What the search screen shown has results for. */
    private fun searchedFor(): String? = rule.runOnIdle {
        ViewModelProvider(nav.currentBackStackEntry!!)[FileSearchViewModel::class.java].run.value?.query?.words
    }

    @Test
    fun `from a tab's first page, its start page, and only then Home`() {
        load("https://news.example/")
        back()
        assertShown(Screen.Browser, page = null, tabs = 1)
        back()
        assertShown(Screen.Home)
    }

    @Test
    fun `the bar's arrow goes the same way, and is off when only Home is left`() {
        load("https://news.example/")
        rule.onNodeWithContentDescription("Back").assertIsEnabled().performClick()
        rule.waitForIdle()
        assertShown(Screen.Browser, page = null, tabs = 1)
        rule.onNodeWithContentDescription("Back").assertIsNotEnabled()
    }

    @Test
    fun `from a page followed to in a tab, the page before it`() {
        load("https://news.example/")
        followsLink()
        back()
        assertWentBackInPage()
        assertShown(Screen.Browser, page = "https://news.example/", tabs = 1)
    }

    @Test
    fun `from a tab a page opened, that page`() {
        load("https://news.example/")
        openInNewTab("https://news.example/story")
        assertShown(Screen.Browser, page = "https://news.example/story", tabs = 2)
        back()
        assertShown(Screen.Browser, page = "https://news.example/", tabs = 1)
    }

    @Test
    fun `from a new tab opened over a page, that page again`() {
        load("https://news.example/")
        rule.onNodeWithContentDescription("New tab").performClick()
        rule.waitForIdle()
        load("https://other.example/")
        assertShown(Screen.Browser, page = "https://other.example/", tabs = 2)
        back()
        assertShown(Screen.Browser, page = null, tabs = 2)
        back()
        assertShown(Screen.Browser, page = "https://news.example/", tabs = 1)
    }

    @Test
    fun `from a file search result, the results, then the page the search was opened from`() {
        load("https://news.example/")
        openResults()
        openInNewTab("https://files.example/lectures/")
        assertShown(Screen.Browser, page = "https://files.example/lectures/", tabs = 2)
        back()
        assertShown(Screen.FindFiles)
        back()
        assertShown(Screen.Browser, page = "https://news.example/", tabs = 1)
    }

    @Test
    fun `from a file search result looked further into, its first page, then the results`() {
        openResults()
        openInNewTab("https://files.example/lectures/")
        followsLink()
        back()
        assertWentBackInPage()
        assertShown(Screen.Browser, page = "https://files.example/lectures/")
        back()
        assertShown(Screen.FindFiles)
    }

    @Test
    fun `from a file search video, its sheet closed, the results rather than the page under it`() {
        load("https://news.example/")
        followsLink()
        openResults()
        // No link in it, so no lookup starts: what the browser was opened for is all that matters here
        rule.runOnIdle { SharedLinks.offer("a video") }
        rule.waitForIdle()
        assertShown(Screen.Browser, page = "https://news.example/next", tabs = 1)
        back()
        assertShown(Screen.FindFiles)
    }

    @Test
    fun `from a page opened on Home, out of the browser as before`() {
        go(Place.HOME)
        openInNewTab("https://pasted.example/")
        back()
        assertShown(Screen.Home)
    }
}
