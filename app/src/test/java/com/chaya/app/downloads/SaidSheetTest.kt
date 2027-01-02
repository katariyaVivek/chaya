package com.chaya.app.downloads

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.chaya.app.subtitles.LineSearch
import com.chaya.app.supercut.SupercutToOpen
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Compose tests for [SaidSheet]'s Play all button: shows Play all N using hits.size, hides when empty,
 * and hands off to [SupercutToOpen] (and dismisses) or calls the provided callback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SaidSheetTest {

    @get:Rule
    val composeRule = createComposeRule()

    @After
    fun tearDown() {
        SupercutToOpen.clear()
    }

    private fun hit(id: Long, start: Long, text: String) =
        LineSearch.Hit(id, "Video $id", "en", start, start + 2_000L, text, listOf(0 until 8))

    @Test
    fun `renders Play all using hits size and opens SupercutToOpen on click`() {
        // total (37) > hits.size (2): button must show the reel's own count (2), not total (37).
        val results = LineSearch.Results(
            hits = listOf(hit(1L, 1_000L, "actually one"), hit(2L, 3_000L, "actually two")),
            total = 37,
        )
        var dismissed = false

        composeRule.setContent {
            ChayaTheme(reducedMotion = true) {
                SaidSheet(
                    results = results,
                    onPlay = {},
                    onDismiss = { dismissed = true },
                )
            }
        }

        composeRule.onNodeWithText("Play all 2").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        assertEquals(results, SupercutToOpen.pending.value)
        assertEquals(results, SupercutToOpen.active.value)
        assertTrue(dismissed)
    }

    @Test
    fun `hides Play all button when results hits is empty`() {
        composeRule.setContent {
            ChayaTheme(reducedMotion = true) {
                SaidSheet(
                    results = LineSearch.Results(hits = emptyList(), total = 0),
                    onPlay = {},
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithText("Play all", substring = true).assertDoesNotExist()
    }

    @Test
    fun `invokes explicit onPlayAll callback when provided`() {
        val results = LineSearch.Results(
            hits = listOf(hit(1L, 1_000L, "actually one")),
            total = 1,
        )
        var playAllClicks = 0

        composeRule.setContent {
            ChayaTheme(reducedMotion = true) {
                SaidSheet(
                    results = results,
                    onPlay = {},
                    onDismiss = {},
                    onPlayAll = { playAllClicks++ },
                )
            }
        }

        composeRule.onNodeWithText("Play all 1").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        assertEquals(1, playAllClicks)
        assertEquals(null, SupercutToOpen.pending.value)
    }
}
