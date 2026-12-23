package com.chaya.app.library

import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** State-aware TalkBack click and long-click labels on [LibraryGrid] cards. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LibraryGridSemanticsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun item(id: Long, title: String): LibraryItem.Single = LibraryItem.Single(
        DownloadTask(
            id = id,
            url = "https://cdn.example/$id.mp4",
            pageUrl = "https://www.youtube.com/watch?v=$id",
            fileName = "$title.mp4",
            mimeType = "video/mp4",
            state = DownloadState.COMPLETED,
            updatedAt = System.currentTimeMillis() - id * 1000L,
            title = title,
        ),
    )

    @Test
    fun `LibraryGrid updates click and long-click labels across browsing and multi-select states`() {
        val first = item(1L, "First video")
        val second = item(2L, "Second video")
        var selected by mutableStateOf(emptySet<String>())
        val opened = mutableListOf<String>()

        composeRule.setContent {
            LibraryGrid(
                state = rememberLazyGridState(),
                items = listOf(first, second),
                selected = selected,
                unfinished = 0,
                files = null,
                onShowList = {},
                onOpen = { opened += it.key },
                onToggle = { toggled ->
                    selected = if (toggled.key in selected) selected - toggled.key else selected + toggled.key
                },
            )
        }

        fun assertLabels(title: String, clickLabel: String, longClickLabel: String) {
            composeRule.onAllNodesWithContentDescription(title).assertCountEquals(1)
            val config = composeRule.onNodeWithContentDescription(title).fetchSemanticsNode().config
            assertEquals(clickLabel, config[SemanticsActions.OnClick].label)
            assertEquals(longClickLabel, config[SemanticsActions.OnLongClick].label)
        }

        // Browsing mode: tap opens, long press selects
        composeRule.onNodeWithContentDescription("First video").assertIsNotSelected()
        composeRule.onNodeWithContentDescription("Second video").assertIsNotSelected()
        assertLabels("First video", clickLabel = "Open", longClickLabel = "Select")
        assertLabels("Second video", clickLabel = "Open", longClickLabel = "Select")

        composeRule.onNodeWithContentDescription("First video").performClick()
        assertEquals(listOf(first.key), opened)

        // Enter multi-select via long click on First video
        composeRule.onNodeWithContentDescription("First video").performSemanticsAction(SemanticsActions.OnLongClick)
        composeRule.onNodeWithContentDescription("First video").assertIsSelected()
        composeRule.onNodeWithContentDescription("Second video").assertIsNotSelected()
        assertLabels("First video", clickLabel = "Deselect", longClickLabel = "Deselect")
        assertLabels("Second video", clickLabel = "Select", longClickLabel = "Select")

        // In multi-select, tap toggles Second video instead of opening
        composeRule.onNodeWithContentDescription("Second video").performClick()
        assertEquals(listOf(first.key), opened)
        composeRule.onNodeWithContentDescription("Second video").assertIsSelected()
        assertLabels("First video", clickLabel = "Deselect", longClickLabel = "Deselect")
        assertLabels("Second video", clickLabel = "Deselect", longClickLabel = "Deselect")

        // Deselecting all items returns cleanly to browsing labels
        composeRule.onNodeWithContentDescription("First video").performClick()
        composeRule.onNodeWithContentDescription("Second video").performClick()
        composeRule.onNodeWithContentDescription("First video").assertIsNotSelected()
        composeRule.onNodeWithContentDescription("Second video").assertIsNotSelected()
        assertLabels("First video", clickLabel = "Open", longClickLabel = "Select")
        assertLabels("Second video", clickLabel = "Open", longClickLabel = "Select")
    }
}
