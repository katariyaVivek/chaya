package com.chaya.app.browser

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.chaya.app.history.Suggestion
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Exercises the browser chrome with real Compose semantics: the address bar's
 * field and site-name modes, and the start screen. Robolectric hosts the composition so these run with no emulator.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BrowserChromeTest {

    @get:Rule
    val composeRule = createComposeRule()

    // ---- address bar ---- //

    @Test
    fun `after Go the field takes no focus back until it is touched, so the keyboard stays down`() {
        var went = 0
        composeRule.setContent {
            var input by remember { mutableStateOf("") }
            AddressBar(
                url = "",
                homeVisible = true,
                input = input,
                onInputChange = { input = it },
                onGo = { went++ },
                onPaste = {},
                onReload = {},
            )
        }
        val field = composeRule.onNode(hasSetTextAction())
        field.performClick()
        field.assertIsFocused()
        field.performTextInput("example.com")
        field.performImeAction()
        assertEquals(1, went)
        field.assertIsNotFocused()

        // What the window regaining focus did while the page loaded: focus handed to the first field there is
        field.performSemanticsAction(SemanticsActions.RequestFocus)
        field.assertIsNotFocused()

        // The person's own tap still focuses it
        field.performClick()
        field.assertIsFocused()
    }

    @Test
    fun `start screen address bar offers paste while empty`() {
        var pasted = 0
        composeRule.setContent {
            AddressBar(
                url = "",
                homeVisible = true,
                input = "",
                onInputChange = {},
                onGo = {},
                onPaste = { pasted++ },
                onReload = {},
            )
        }

        composeRule.onNodeWithText("Search or paste a link").assertIsDisplayed()
        composeRule.onNodeWithText("Paste").performClick()

        assertEquals(1, pasted)
    }

    @Test
    fun `on a page the bar shows the site name and tapping it reveals the full address`() {
        val address = "https://www.example.com/watch?v=1"
        composeRule.setContent {
            var input by remember { mutableStateOf(address) }
            AddressBar(
                url = address,
                homeVisible = false,
                input = input,
                onInputChange = { input = it },
                onGo = {},
                onPaste = {},
                onReload = {},
            )
        }

        composeRule.onNodeWithText("example.com").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Secure connection").assertIsDisplayed()

        composeRule.onNodeWithText("example.com").performClick()

        composeRule.onNodeWithText(address).assertIsDisplayed()
    }

    @Test
    fun `reload button on the site pill reloads without opening the editor`() {
        var reloaded = 0
        composeRule.setContent {
            AddressBar(
                url = "http://plain.example/",
                homeVisible = false,
                input = "http://plain.example/",
                onInputChange = {},
                onGo = {},
                onPaste = {},
                onReload = { reloaded++ },
            )
        }

        composeRule.onNodeWithContentDescription("Not secure").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Refresh").performClick()

        assertEquals(1, reloaded)
        composeRule.onNodeWithText("plain.example").assertIsDisplayed()
    }

    @Test
    fun `the shield shows how much was blocked on the page and opens the ad blocker`() {
        var opened = 0
        var badge by mutableStateOf(AdBlockBadge(active = true, blocked = 12))
        composeRule.setContent {
            AddressBar(
                url = "https://news.example/",
                homeVisible = false,
                input = "",
                onInputChange = {},
                onGo = {},
                onPaste = {},
                onReload = {},
                adBlock = badge,
                onAdBlock = { opened++ },
            )
        }

        composeRule.onNodeWithText("12").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Ad blocker: 12 blocked").performClick()
        assertEquals(1, opened)
        composeRule.onNodeWithText("news.example").assertIsDisplayed()

        badge = AdBlockBadge(active = false, blocked = 12)
        composeRule.onNodeWithContentDescription("Ad blocker off here").assertIsDisplayed()
        composeRule.onNodeWithText("12").assertDoesNotExist()
    }

    @Test
    fun `without anything to say about the page there is no shield`() {
        composeRule.setContent {
            AddressBar(
                url = "https://news.example/",
                homeVisible = false,
                input = "",
                onInputChange = {},
                onGo = {},
                onPaste = {},
                onReload = {},
            )
        }
        composeRule.onNodeWithContentDescription("Ad blocker off here").assertDoesNotExist()
    }

    @Test
    fun `the star on the site pill adds the page to bookmarks, and shows when it is one`() {
        var starred by mutableStateOf(false)
        var toggles = 0
        composeRule.setContent {
            AddressBar(
                url = "https://news.example/story",
                homeVisible = false,
                input = "https://news.example/story",
                onInputChange = {},
                onGo = {},
                onPaste = {},
                onReload = {},
                bookmarked = starred,
                onToggleBookmark = {
                    toggles++
                    starred = !starred
                },
            )
        }

        composeRule.onNodeWithContentDescription("Add bookmark").performClick()
        composeRule.onNodeWithContentDescription("Remove bookmark").assertIsDisplayed()
        composeRule.onNodeWithText("news.example").assertIsDisplayed()
        assertEquals(1, toggles)
    }

    @Test
    fun `without a page to star there is no star`() {
        composeRule.setContent {
            AddressBar(
                url = "https://news.example/story",
                homeVisible = false,
                input = "",
                onInputChange = {},
                onGo = {},
                onPaste = {},
                onReload = {},
            )
        }

        composeRule.onAllNodesWithContentDescription("Add bookmark").assertCountEquals(0)
        composeRule.onNodeWithContentDescription("Refresh").assertIsDisplayed()
    }

    @Test
    fun `while typing, bookmarks and history show under the field and tapping one opens it`() {
        val picked = mutableListOf<String>()
        composeRule.setContent {
            var input by remember { mutableStateOf("") }
            AddressBar(
                url = "",
                homeVisible = true,
                input = input,
                onInputChange = { input = it },
                onGo = {},
                onPaste = {},
                onReload = {},
                suggestions = if (input.isEmpty()) emptyList() else listOf(
                    Suggestion("https://news.example/", "News front page", bookmarked = true),
                    Suggestion("https://www.news.example/sport", "", bookmarked = false),
                ),
                onSuggestion = { picked += it },
            )
        }

        composeRule.onNode(hasSetTextAction()).performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("news")

        composeRule.onNodeWithText("News front page").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Bookmark").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("From history").assertIsDisplayed()
        composeRule.onNodeWithText("News front page").performClick()

        assertEquals(listOf("https://news.example/"), picked)
    }

    @Test
    fun `editing a page's address offers Bookmarks and History, which were otherwise only on a new tab`() {
        val opened = mutableListOf<String>()
        val address = "https://www.example.com/watch?v=1"
        composeRule.setContent {
            var input by remember { mutableStateOf(address) }
            AddressBar(
                url = address,
                homeVisible = false,
                input = input,
                onInputChange = { input = it },
                onGo = {},
                onPaste = {},
                onReload = {},
                onOpenBookmarks = { opened += "bookmarks" },
                onOpenHistory = { opened += "history" },
            )
        }

        // Not on the page itself: its pill keeps to the site, the shield and refresh
        composeRule.onNodeWithText("Bookmarks").assertDoesNotExist()
        composeRule.onNodeWithText("example.com").performClick()
        composeRule.onNodeWithText("Bookmarks").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("example.com").performClick()
        composeRule.onNodeWithText("History").assertIsDisplayed().performClick()

        assertEquals(listOf("bookmarks", "history"), opened)
    }

    @Test
    fun `on a new tab the field leaves Bookmarks and History to the page under it, which has them`() {
        composeRule.setContent {
            AddressBar(
                url = "",
                homeVisible = true,
                input = "",
                onInputChange = {},
                onGo = {},
                onPaste = {},
                onReload = {},
                onOpenBookmarks = {},
                onOpenHistory = {},
            )
        }

        composeRule.onNode(hasSetTextAction()).performClick()
        composeRule.onNodeWithText("Bookmarks").assertDoesNotExist()
    }

    // ---- new tab page ---- //

    @Test
    fun `a new tab is only a place to go, quick sites and no name or downloads, and tapping one opens it`() {
        val opened = mutableListOf<String>()
        composeRule.setContent {
            NewTabPage(
                visible = true,
                showOnboardingHint = false,
                onDismissOnboardingHint = {},
                onSelectUrl = { opened += it },
            )
        }

        composeRule.onNodeWithText("Quick sites").assertIsDisplayed()
        composeRule.onNodeWithText("Find the video on any page.").assertDoesNotExist()
        composeRule.onNodeWithText("Recent").assertDoesNotExist()
        composeRule.onNodeWithText("YouTube").performClick()

        assertEquals(listOf("https://m.youtube.com"), opened)
    }

    @Test
    fun `bookmarks come first among the quick sites, and the chips open bookmarks and history`() {
        val opened = mutableListOf<String>()
        composeRule.setContent {
            NewTabPage(
                visible = true,
                showOnboardingHint = false,
                onDismissOnboardingHint = {},
                onSelectUrl = { opened += it },
                bookmarks = listOf(QuickSite.of("https://news.example/", "Daily News")),
                onOpenBookmarks = { opened += "bookmarks" },
                onOpenHistory = { opened += "history" },
            )
        }

        composeRule.onNodeWithText("Daily News").performClick()
        composeRule.onNodeWithText("Bookmarks").performClick()
        composeRule.onNodeWithText("History").performClick()

        assertEquals(listOf("https://news.example/", "bookmarks", "history"), opened)
    }

    @Test
    fun `a fresh tab's field takes focus once, ready to type in`() {
        var focused = 0
        composeRule.setContent {
            AddressBar(
                url = "",
                homeVisible = true,
                input = "",
                onInputChange = {},
                onGo = {},
                onPaste = {},
                onReload = {},
                focusNow = true,
                onFocused = { focused++ },
            )
        }

        composeRule.onNode(hasSetTextAction()).assertIsFocused()
        assertEquals(1, focused)
    }
}
