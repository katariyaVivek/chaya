package com.chaya.app.browser

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/** A long press's menu on a link or picture, the words chosen to search for, and pulling the page to reload it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PageMenusTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a link offers what Chrome does, its words copied only when it has some`() {
        val link = PressedOn.of(HitKind.LINK, "https://app.roteo.ai/", href = "https://app.roteo.ai/", title = " Launch app ")
        assertEquals(PressedOn.Link("https://app.roteo.ai/", "Launch app"), link)
        assertEquals(
            listOf(
                PageAction.OPEN_IN_NEW_TAB, PageAction.COPY_LINK, PageAction.COPY_LINK_TEXT,
                PageAction.DOWNLOAD_LINK, PageAction.SHARE_LINK,
            ),
            link!!.actions,
        )
        val bare = PressedOn.of(HitKind.LINK, "https://a.example/x", title = "")!!
        assertFalse(PageAction.COPY_LINK_TEXT in bare.actions)
    }

    @Test
    fun `a picture inside a link offers both, and its own address is the picture's`() {
        val pressed = PressedOn.of(
            HitKind.IMAGE_LINK, extra = "https://cdn.example/p.jpg", href = "https://site.example/post", src = "https://cdn.example/p.jpg",
        )
        assertEquals(PressedOn.Image("https://cdn.example/p.jpg", link = "https://site.example/post"), pressed)
        assertEquals("https://site.example/post", pressed!!.shown)
        assertTrue(PageAction.OPEN_IN_NEW_TAB in pressed.actions && PageAction.DOWNLOAD_IMAGE in pressed.actions)
        val alone = PressedOn.of(HitKind.IMAGE, "https://cdn.example/p.jpg")!!
        assertFalse("a picture alone has no link to open", PageAction.OPEN_IN_NEW_TAB in alone.actions)
    }

    @Test
    fun `only web addresses get a menu`() {
        assertNull(PressedOn.of(HitKind.LINK, "javascript:void(0)"))
        assertNull(PressedOn.of(HitKind.IMAGE, "data:image/png;base64,AAAA"))
        assertNull(PressedOn.of(HitKind.OTHER, "https://a.example/"))
        assertEquals(
            "a data: picture inside a real link is still the link",
            PressedOn.Link("https://a.example/", ""),
            PressedOn.of(HitKind.IMAGE_LINK, "data:image/png;base64,AAAA", href = "https://a.example/"),
        )
    }

    @Test
    fun `the words chosen are read from WebView's answer, tidied and kept short`() {
        assertEquals("Connect once", ChayaWebView.selectedText("\"Connect\\n  once\""))
        assertNull(ChayaWebView.selectedText("\"   \""))
        assertNull(ChayaWebView.selectedText("null"))
        assertNull(ChayaWebView.selectedText(null))
        assertEquals(300, ChayaWebView.selectedText("\"" + "a".repeat(500) + "\"")!!.length)
    }

    @Test
    fun `pulling counts only from when the page is at its top, and letting go past the end reloads`() {
        val pull = PullGesture(threshold = 100f)
        pull.down(0f)
        pull.move(80f, overScrolledAtTop = false) // the page scrolled up; not a pull yet
        assertEquals(0f, pull.pulled)
        pull.move(100f, overScrolledAtTop = true) // reached its top: the pull starts from 80
        assertEquals(0.2f, pull.pulled, 0.001f)
        pull.move(200f, overScrolledAtTop = false)
        assertEquals(1f, pull.pulled)
        assertTrue(pull.up())
        assertEquals(0f, pull.pulled)
    }

    @Test
    fun `a short pull, a pull pushed back up, or a second finger does not reload`() {
        val pull = PullGesture(threshold = 100f)
        pull.down(0f)
        pull.move(10f, overScrolledAtTop = true)
        pull.move(50f, overScrolledAtTop = false)
        assertFalse(pull.up())

        pull.down(0f)
        pull.move(10f, overScrolledAtTop = true)
        pull.move(150f, overScrolledAtTop = false)
        pull.move(-20f, overScrolledAtTop = false)
        assertEquals(0f, pull.pulled)
        assertFalse(pull.up())

        pull.down(0f)
        pull.move(10f, overScrolledAtTop = true)
        pull.move(150f, overScrolledAtTop = false)
        pull.cancel()
        assertFalse(pull.up())
    }

    @Test
    fun `a drag up at the top is not a pull`() {
        val pull = PullGesture(threshold = 100f)
        pull.down(100f)
        pull.move(50f, overScrolledAtTop = true)
        assertEquals(0f, pull.pulled)
    }

    @Test
    fun `the menu shows the link and reports the row tapped`() {
        val tapped = mutableListOf<PageAction>()
        composeRule.setContent {
            ChayaTheme {
                PageMenu(PressedOn.Link("https://app.roteo.ai/", "Launch app"), onAction = { tapped += it }, onDismiss = {})
            }
        }
        composeRule.onNodeWithText("Launch app")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        composeRule.onNodeWithText("https://app.roteo.ai/").assertExists()
        PressedOn.Link("https://app.roteo.ai/", "Launch app").actions.forEach { action ->
            composeRule.onNodeWithText(action.label)
                .assertHeightIsAtLeast(48.dp)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        }
        composeRule.onNodeWithText("Copy link text").performClick()
        assertEquals(listOf(PageAction.COPY_LINK_TEXT), tapped)
    }

    @Test
    fun `the menu for an image uses the address as heading, has 48dp buttons, and reports image actions`() {
        val pressed = PressedOn.Image("https://cdn.example/p.jpg", link = "https://site.example/post")
        val tapped = mutableListOf<PageAction>()
        composeRule.setContent {
            ChayaTheme {
                PageMenu(pressed, onAction = { tapped += it }, onDismiss = {})
            }
        }
        composeRule.onNodeWithText("https://site.example/post")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        pressed.actions.forEach { action ->
            composeRule.onNodeWithText(action.label)
                .assertHeightIsAtLeast(48.dp)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        }
        composeRule.onNodeWithText("Download image").performClick()
        assertEquals(listOf(PageAction.DOWNLOAD_IMAGE), tapped)
    }

    @Test
    fun `back dismisses the page menu bottom sheet without invoking an action`() {
        val tapped = mutableListOf<PageAction>()
        var dismissed = 0
        composeRule.setContent {
            ChayaTheme {
                PageMenu(
                    pressed = PressedOn.Link("https://app.roteo.ai/", "Launch app"),
                    onAction = { tapped += it },
                    onDismiss = { dismissed++ },
                )
            }
        }
        composeRule.waitForIdle()

        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("Expected an active bottom sheet dialog window", dialog)
        @Suppress("DEPRECATION")
        dialog.onBackPressed()
        composeRule.waitForIdle()

        assertEquals(emptyList<PageAction>(), tapped)
        assertEquals(1, dismissed)
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w640dp-h360dp-land")
class PageMenuScrollTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `page menu scrolls to the last action at 200 percent font scale in compact landscape`() {
        val pressed = PressedOn.Image("https://cdn.example/p.jpg", link = "https://site.example/post")
        val tapped = mutableListOf<PageAction>()
        composeRule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = base.density, fontScale = 2f),
            ) {
                ChayaTheme {
                    PageMenu(pressed, onAction = { tapped += it }, onDismiss = {})
                }
            }
        }

        val lastAction = pressed.actions.last()
        composeRule.onNodeWithText(lastAction.label)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()

        assertEquals(listOf(lastAction), tapped)
    }
}

/** A tab opened for a page (the link menu's Open in new tab, a page's new window, Web search on chosen words). */
class NewTabTest {
    @org.junit.Test
    fun `a tab opened for a page shows the page loading, never its start screen`() {
        val state = openingState("https://app.roteo.ai/", 7)
        org.junit.Assert.assertFalse("not the start screen with the address in its field", state.homeVisible)
        org.junit.Assert.assertEquals("https://app.roteo.ai/", state.url)
        org.junit.Assert.assertTrue(state.isLoading)
        org.junit.Assert.assertEquals(7L, state.navigationGeneration)
    }

    @org.junit.Test
    fun `what is opened is an address, a site, or a search`() {
        org.junit.Assert.assertEquals("https://app.roteo.ai/", addressFor(" https://app.roteo.ai/ "))
        org.junit.Assert.assertEquals("https://roteo.ai", addressFor("roteo.ai"))
        org.junit.Assert.assertEquals("https://www.google.com/search?q=Connect+once", addressFor("Connect once"))
    }
}
