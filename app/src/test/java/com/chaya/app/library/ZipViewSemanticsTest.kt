package com.chaya.app.library

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** TalkBack click/long-click labels and long-press action menu on [ZipView] tiles. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ZipViewSemanticsTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `ZipTile exposes Open and More actions labels and opens the long-press menu`() {
        val item = ZipItem(path = "media/sunset.jpg", name = "sunset.jpg", size = 1024L, kind = FileKind.PICTURE)
        val viewed = mutableListOf<ZipItem>()
        val shared = mutableListOf<ZipItem>()
        val saved = mutableListOf<ZipItem>()

        composeRule.setContent {
            ZipView(
                title = "Archive",
                state = ZipLoadState.Ready(listOf(item)),
                fileFor = { null },
                onClose = {},
                onRetry = {},
                onView = { viewed += it },
                onShare = { shared += it },
                onSave = { saved += it },
            )
        }

        val tile = composeRule.onNodeWithContentDescription("sunset.jpg")
        val config = tile.fetchSemanticsNode().config
        assertEquals("Open", config[SemanticsActions.OnClick].label)
        assertEquals("More actions", config[SemanticsActions.OnLongClick].label)

        tile.performClick()
        assertEquals(listOf(item), viewed)

        tile.performSemanticsAction(SemanticsActions.OnLongClick)
        composeRule.onNodeWithText("Open").assertIsDisplayed()
        composeRule.onNodeWithText("Share").assertIsDisplayed()
        composeRule.onNodeWithText("Save to phone").assertIsDisplayed()

        composeRule.onNodeWithText("Share").performClick()
        assertEquals(listOf(item), shared)

        tile.performSemanticsAction(SemanticsActions.OnLongClick)
        composeRule.onNodeWithText("Save to phone").performClick()
        assertEquals(listOf(item), saved)

        tile.performSemanticsAction(SemanticsActions.OnLongClick)
        composeRule.onNodeWithText("Open").performClick()
        assertEquals(listOf(item, item), viewed)
    }
}
