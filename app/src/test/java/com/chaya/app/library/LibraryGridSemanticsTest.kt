package com.chaya.app.library

import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** TalkBack description, role, selection, and action-label semantics on [LibraryGrid] cards. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h1000dp")
class LibraryGridSemanticsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun singleItem(
        id: Long,
        title: String,
        url: String = "https://cdn.example/$id.mp4",
        pageUrl: String? = "https://www.youtube.com/watch?v=$id",
        totalBytes: Long? = null,
    ): LibraryItem.Single = LibraryItem.Single(
        DownloadTask(
            id = id,
            url = url,
            pageUrl = pageUrl,
            fileName = "$title.mp4",
            mimeType = "video/mp4",
            state = DownloadState.COMPLETED,
            totalBytes = totalBytes,
            updatedAt = System.currentTimeMillis() - id * 1000L,
            title = title,
        ),
    )

    private fun postItem(groupKey: String, title: String, count: Int): LibraryItem.Post = LibraryItem.Post(
        groupKey = groupKey,
        tasks = (1..count).map { index ->
            DownloadTask(
                id = 100L + index,
                url = "https://cdn.example/$groupKey/$index.jpg",
                pageUrl = "https://www.instagram.com/p/$groupKey/",
                fileName = "$title ($index of $count).jpg",
                mimeType = "image/jpeg",
                state = DownloadState.COMPLETED,
                groupKey = groupKey,
                updatedAt = System.currentTimeMillis() - index * 1000L,
                title = "$title ($index of $count)",
            )
        },
    )

    @Test
    fun `LibraryGrid updates click, long-click, role, and selection semantics across browsing and multi-select states`() {
        val first = singleItem(1L, "First video", totalBytes = 2L * 1024 * 1024)
        val second = singleItem(2L, "Second video")
        val firstLabel = "First video, ${cardDetails(first)}"
        val secondLabel = "Second video, ${cardDetails(second)}"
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

        fun assertCard(label: String, clickLabel: String, longClickLabel: String, expectedSelected: Boolean?) {
            composeRule.onAllNodesWithContentDescription(label).assertCountEquals(1)
            val config = composeRule.onNodeWithContentDescription(label).fetchSemanticsNode().config
            assertEquals(Role.Button, config.getOrNull(SemanticsProperties.Role))
            assertEquals(clickLabel, config[SemanticsActions.OnClick].label)
            assertEquals(longClickLabel, config[SemanticsActions.OnLongClick].label)
            assertTrue(config.getOrNull(SemanticsProperties.Text).isNullOrEmpty())
            if (expectedSelected == null) {
                assertFalse("Expected no Selected semantics outside multi-select", SemanticsProperties.Selected in config)
            } else {
                assertEquals(expectedSelected, config[SemanticsProperties.Selected])
            }
        }

        // Browsing mode: tap opens, long press selects, no selection state exposed
        assertCard(firstLabel, clickLabel = "Open", longClickLabel = "Select", expectedSelected = null)
        assertCard(secondLabel, clickLabel = "Open", longClickLabel = "Select", expectedSelected = null)

        composeRule.onNodeWithContentDescription(firstLabel).performClick()
        assertEquals(listOf(first.key), opened)

        // Enter multi-select via long click on First video
        composeRule.onNodeWithContentDescription(firstLabel).performSemanticsAction(SemanticsActions.OnLongClick)
        composeRule.onNodeWithContentDescription(firstLabel).assertIsSelected()
        composeRule.onNodeWithContentDescription(secondLabel).assertIsNotSelected()
        assertCard(firstLabel, clickLabel = "Deselect", longClickLabel = "Deselect", expectedSelected = true)
        assertCard(secondLabel, clickLabel = "Select", longClickLabel = "Select", expectedSelected = false)

        // In multi-select, tap toggles Second video instead of opening
        composeRule.onNodeWithContentDescription(secondLabel).performClick()
        assertEquals(listOf(first.key), opened)
        composeRule.onNodeWithContentDescription(secondLabel).assertIsSelected()
        assertCard(firstLabel, clickLabel = "Deselect", longClickLabel = "Deselect", expectedSelected = true)
        assertCard(secondLabel, clickLabel = "Deselect", longClickLabel = "Deselect", expectedSelected = true)

        // Deselecting all items returns cleanly to browsing semantics without Selected state
        composeRule.onNodeWithContentDescription(firstLabel).performClick()
        composeRule.onNodeWithContentDescription(secondLabel).performClick()
        assertCard(firstLabel, clickLabel = "Open", longClickLabel = "Select", expectedSelected = null)
        assertCard(secondLabel, clickLabel = "Open", longClickLabel = "Select", expectedSelected = null)
    }

    @Test
    fun `LibraryGrid announces card details once for single files, detail-less files, and posts`() {
        val singleWithDetails = singleItem(1L, "Tutorial", totalBytes = 2L * 1024 * 1024)
        val singleWithoutDetails = singleItem(2L, "Local note", url = "", pageUrl = null, totalBytes = null)
        val post = postItem("sunset-post", "Sunset", count = 3)

        val singleDetails = cardDetails(singleWithDetails)
        assertTrue(singleDetails.contains("YouTube"))
        assertEquals("", cardDetails(singleWithoutDetails))
        val postDetails = cardDetails(post)
        assertEquals("Instagram · 3 files", postDetails)

        val singleWithDetailsLabel = "Tutorial, $singleDetails"
        val postLabel = "Sunset, $postDetails"

        composeRule.setContent {
            LibraryGrid(
                state = rememberLazyGridState(),
                items = listOf(singleWithDetails, singleWithoutDetails, post),
                selected = emptySet(),
                unfinished = 0,
                files = null,
                onShowList = {},
                onOpen = {},
                onToggle = {},
            )
        }

        // Single file with source and size includes cardDetails once
        val singleConfig = composeRule.onNodeWithContentDescription(singleWithDetailsLabel).fetchSemanticsNode().config
        assertEquals(Role.Button, singleConfig.getOrNull(SemanticsProperties.Role))
        assertFalse(SemanticsProperties.Selected in singleConfig)
        assertTrue(singleConfig.getOrNull(SemanticsProperties.Text).isNullOrEmpty())

        // Single file without source or size has no trailing separator
        assertEquals("Local note", tileLabel(singleWithoutDetails))
        val bareConfig = composeRule.onNodeWithContentDescription("Local note").fetchSemanticsNode().config
        assertEquals(Role.Button, bareConfig.getOrNull(SemanticsProperties.Role))
        assertFalse(SemanticsProperties.Selected in bareConfig)
        assertTrue(bareConfig.getOrNull(SemanticsProperties.Text).isNullOrEmpty())

        // Post includes cardDetails once without repeating the file count or appending raw badge text
        assertEquals(postLabel, tileLabel(post))
        assertEquals(1, Regex("3 files").findAll(postLabel).count())
        val postConfig = composeRule.onNodeWithContentDescription(postLabel).fetchSemanticsNode().config
        assertEquals(Role.Button, postConfig.getOrNull(SemanticsProperties.Role))
        assertFalse(SemanticsProperties.Selected in postConfig)
        assertTrue(
            "Post badge count should not be merged as extra TalkBack text",
            postConfig.getOrNull(SemanticsProperties.Text).isNullOrEmpty(),
        )
    }
}
