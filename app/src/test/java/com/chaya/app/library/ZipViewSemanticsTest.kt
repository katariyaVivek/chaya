package com.chaya.app.library

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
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

    private val isPolite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    private val isAssertive = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Assertive)
    private val hasNoLiveRegion = SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion)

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

    @Test
    fun `ZipView Loading exposes polite live region on body and omits it on header subtitle`() {
        composeRule.setContent {
            ZipView(
                title = "Archive",
                state = ZipLoadState.Loading,
                fileFor = { null },
                onClose = {},
                onRetry = {},
                onView = {},
                onShare = {},
                onSave = {},
            )
        }

        composeRule.onNodeWithText("Reading the ZIP").assert(isPolite)
        composeRule.onNodeWithText("Opening archive").assert(hasNoLiveRegion)
    }

    @Test
    fun `ZipView Empty exposes polite live region on empty message and omits it on header subtitle`() {
        composeRule.setContent {
            ZipView(
                title = "Archive",
                state = ZipLoadState.Ready(emptyList()),
                fileFor = { null },
                onClose = {},
                onRetry = {},
                onView = {},
                onShare = {},
                onSave = {},
            )
        }

        composeRule.onNodeWithText("No files in this ZIP").assert(isPolite)
        composeRule.onNodeWithText("0 files").assert(hasNoLiveRegion)
    }

    @Test
    fun `ZipView Ready with items exposes polite live region on header file count subtitle`() {
        val items = listOf(
            ZipItem(path = "a.jpg", name = "a.jpg", size = 100L, kind = FileKind.PICTURE),
            ZipItem(path = "b.jpg", name = "b.jpg", size = 200L, kind = FileKind.PICTURE),
        )
        composeRule.setContent {
            ZipView(
                title = "Archive",
                state = ZipLoadState.Ready(items),
                fileFor = { null },
                onClose = {},
                onRetry = {},
                onView = {},
                onShare = {},
                onSave = {},
            )
        }

        composeRule.onNodeWithText("2 files").assert(isPolite)
    }

    @Test
    fun `ZipView Failed exposes assertive live region on error message and omits it on header subtitle`() {
        composeRule.setContent {
            ZipView(
                title = "Archive",
                state = ZipLoadState.Failed("Archive is corrupt"),
                fileFor = { null },
                onClose = {},
                onRetry = {},
                onView = {},
                onShare = {},
                onSave = {},
            )
        }

        composeRule.onNodeWithText("Archive is corrupt").assert(isAssertive)
        composeRule.onNodeWithText("Couldn't read archive").assert(hasNoLiveRegion)
    }
}
