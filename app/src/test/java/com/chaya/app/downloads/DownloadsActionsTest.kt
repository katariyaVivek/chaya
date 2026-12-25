package com.chaya.app.downloads

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.chaya.app.download.DownloadError
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Guards the state→action mapping in ActionsRow with real Compose semantics:
 * every DownloadState offers one primary action for what it needs next,
 * secondary actions (cancel a running download, delete the rest) live in the
 * "More actions" menu, and FAILED offers Retry only when the classified error
 * is retryable.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadsActionsTest {

    @get:Rule
    val composeRule = createComposeRule()

    /** Minimal task in [state]; FAILED variants carry the given error. */
    private fun task(state: DownloadState, error: DownloadError? = null) = DownloadTask(
        id = 1,
        url = "https://cdn.example.com/a.mp4",
        pageUrl = null,
        fileName = "a.mp4",
        mimeType = "video/mp4",
        filePath = "/tmp/a.mp4",
        state = state,
        error = error,
    )

    /** Renders ActionsRow recording which callback fired. */
    private fun render(state: DownloadState, error: DownloadError? = null): MutableList<String> {
        val fired = mutableListOf<String>()
        composeRule.setContent {
            ActionsRow(
                task = task(state, error),
                onPause = { fired += "pause" },
                onResume = { fired += "resume" },
                onCancel = { fired += "cancel" },
                onDelete = { fired += "delete" },
                onOpen = { fired += "open" },
                onPlay = { fired += "play" },
            )
        }
        return fired
    }

    @Test
    fun `downloading offers pause, and cancel from the menu`() {
        val fired = render(DownloadState.DOWNLOADING)

        composeRule.onNodeWithContentDescription("Pause").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Pause").performClick()
        composeRule.onNodeWithContentDescription("More actions").performClick()
        composeRule.onNodeWithText("Cancel").performClick()
        assertEquals(listOf("pause", "cancel"), fired)
    }

    @Test
    fun `waiting for network offers pause, and cancel from the menu`() {
        val fired = render(DownloadState.WAITING_FOR_NETWORK)

        composeRule.onNodeWithContentDescription("Pause").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Pause").performClick()
        composeRule.onNodeWithContentDescription("More actions").performClick()
        composeRule.onNodeWithText("Cancel").performClick()
        assertEquals(listOf("pause", "cancel"), fired)
    }

    @Test
    fun `queued offers cancel directly and no menu`() {
        val fired = render(DownloadState.QUEUED)

        composeRule.onNodeWithContentDescription("Cancel").performClick()
        assertEquals(listOf("cancel"), fired)
        assertEquals(0, composeRule.onAllNodesWithContentDescription("More actions").fetchSemanticsNodes().size)
    }

    @Test
    fun `paused offers resume, and delete from the menu`() {
        val fired = render(DownloadState.PAUSED)

        composeRule.onNodeWithContentDescription("Resume").performClick()
        composeRule.onNodeWithContentDescription("More actions").performClick()
        composeRule.onNodeWithText("Delete").performClick()
        assertEquals(listOf("resume", "delete"), fired)
    }

    @Test
    fun `retryable failure shows retry`() {
        val retryable = render(DownloadState.FAILED, DownloadError.HttpStatus(503))
        composeRule.onNodeWithContentDescription("Try again").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Try again").performClick()
        assertEquals(listOf("resume"), retryable)
    }

    @Test
    fun `HTTP 416 failure shows Try again`() {
        val fired = render(DownloadState.FAILED, DownloadError.HttpStatus(416))
        composeRule.onNodeWithContentDescription("Try again").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Try again").performClick()
        assertEquals(listOf("resume"), fired)
    }

    @Test
    fun `fatal failure hides retry but keeps delete in the menu`() {
        val fired = render(DownloadState.FAILED, DownloadError.HttpStatus(404))
        assertEquals(0, composeRule.onAllNodesWithContentDescription("Try again").fetchSemanticsNodes().size)

        composeRule.onNodeWithContentDescription("More actions").performClick()
        composeRule.onNodeWithText("Delete").performClick()
        assertEquals(listOf("delete"), fired)
    }

    @Test
    fun `a completed video plays in Chaya`() {
        val fileFired = render(DownloadState.COMPLETED)
        composeRule.onNodeWithContentDescription("More actions").performClick()
        composeRule.onNodeWithText("Play").performClick()
        assertEquals(listOf("play"), fileFired)
    }

    @Test
    fun `a completed picture opens in Chaya's picture viewer`() {
        val fired = mutableListOf<String>()
        composeRule.setContent {
            ActionsRow(
                task = task(DownloadState.COMPLETED).copy(fileName = "a.jpg", mimeType = "image/jpeg", filePath = "/tmp/a.jpg"),
                onPause = {}, onResume = {}, onCancel = {}, onDelete = {},
                onOpen = { fired += "open" }, onPlay = { fired += "play" }, onView = { fired += "view" },
            )
        }
        composeRule.onNodeWithContentDescription("More actions").performClick()
        composeRule.onNodeWithText("View").performClick()
        assertEquals(listOf("view"), fired)
        assertEquals(0, composeRule.onAllNodesWithText("Open").fetchSemanticsNodes().size)
    }

    @Test
    fun `a completed ZIP opens in Chaya's ZIP viewer`() {
        val fired = mutableListOf<String>()
        composeRule.setContent {
            ActionsRow(
                task = task(DownloadState.COMPLETED).copy(
                    fileName = "archive.zip",
                    mimeType = "application/zip",
                    filePath = "/tmp/archive.zip",
                    url = "chaya-archive://x/someone",
                ),
                onPause = {}, onResume = {}, onCancel = {}, onDelete = {},
                onOpen = { fired += "open" }, onPlay = { fired += "play" }, onView = { fired += "view" },
            )
        }
        composeRule.onNodeWithContentDescription("More actions").performClick()
        composeRule.onNodeWithText("View").performClick()
        assertEquals(listOf("view"), fired)
        assertEquals(0, composeRule.onAllNodesWithText("Open").fetchSemanticsNodes().size)
    }

    @Test
    fun `a completed audio file opens in another app`() {
        val fired = mutableListOf<String>()
        composeRule.setContent {
            ActionsRow(
                task = task(DownloadState.COMPLETED).copy(fileName = "song.m4a", mimeType = "audio/mp4", filePath = "/tmp/song.m4a"),
                onPause = {}, onResume = {}, onCancel = {}, onDelete = {},
                onOpen = { fired += "open" }, onPlay = { fired += "play" }, onView = { fired += "view" },
            )
        }
        composeRule.onNodeWithContentDescription("More actions").performClick()
        composeRule.onNodeWithText("Open").performClick()
        assertEquals(listOf("open"), fired)
    }

    @Test
    fun `completed stream shows play`() {
        val streamFired = mutableListOf<String>()
        composeRule.setContent {
            ActionsRow(
                task = task(DownloadState.COMPLETED).copy(filePath = null, exportedUri = null),
                onPause = {}, onResume = {}, onCancel = {},
                onDelete = { streamFired += "delete" },
                onOpen = {}, onPlay = { streamFired += "play" },
            )
        }
        composeRule.onNodeWithContentDescription("More actions").performClick()
        composeRule.onNodeWithText("Play").performClick()
        assertEquals(listOf("play"), streamFired)
    }

    /** A finished stream that lives only in Media3's cache, as streams did before they were saved as files. */
    private fun cachedStream(saveNote: String? = null) = DownloadTask(
        id = 2,
        url = "https://cdn.example.com/show/master.m3u8",
        pageUrl = null,
        fileName = "Show.mp4",
        mimeType = "application/x-mpegURL",
        state = DownloadState.COMPLETED,
        downloadedBytes = 5 * 1024 * 1024,
        saveNote = saveNote,
    )

    @Test
    fun `a stream kept only in the cache plays, and offers Save as MP4 from the menu`() {
        val fired = mutableListOf<String>()
        composeRule.setContent {
            ActionsRow(
                task = cachedStream(),
                onPause = {}, onResume = {}, onCancel = {}, onDelete = { fired += "delete" }, onOpen = { fired += "open" },
                onPlay = { fired += "play" },
                onSaveAsFile = { fired += "save" },
            )
        }

        composeRule.onNodeWithContentDescription("More actions").performClick()
        composeRule.onNodeWithText("Play").performClick()
        composeRule.onNodeWithContentDescription("More actions").performClick()
        composeRule.onNodeWithText("Save as MP4").performClick()
        assertEquals(listOf("play", "save"), fired)
    }

    @Test
    fun `a stream saved as a file plays in Chaya and has nothing to save`() {
        val saved = cachedStream().copy(filePath = "/tmp/Show.mp4", mimeType = "video/mp4", fileName = "Show.mp4")
        composeRule.setContent {
            ActionsRow(task = saved, onPause = {}, onResume = {}, onCancel = {}, onDelete = {}, onOpen = {}, onPlay = {})
        }

        composeRule.onNodeWithContentDescription("More actions").performClick()
        composeRule.onNodeWithText("Play").assertIsDisplayed()
        assertEquals(0, composeRule.onAllNodesWithText("Save as MP4").fetchSemanticsNodes().size)
    }

    @Test
    fun `the line under a finished stream says where it lives and why`() {
        assertTrue(completedLine(cachedStream()).startsWith("Plays in Chaya · "))
        assertTrue(completedLine(cachedStream()).endsWith("cdn.example.com · 5.0 MB"))
        assertTrue(
            completedLine(cachedStream("Plays in Chaya · not enough space to save it as MP4"))
                .startsWith("Plays in Chaya · not enough space to save it as MP4 · "),
        )
        val reencoded = cachedStream("re-encoded to fit MP4").copy(filePath = "/tmp/Show.mp4", mimeType = "video/mp4")
        assertTrue(completedLine(reencoded).startsWith("cdn.example.com · "))
        assertTrue(completedLine(reencoded).endsWith("re-encoded to fit MP4"))
    }

    @Test
    fun `a screen reader is told a file is saved, and never that a stream in the cache is`() {
        val saved = cachedStream().copy(filePath = "/tmp/Show.mp4", mimeType = "video/mp4")
        assertEquals("Saved · cdn.example.com · 5.0 MB", spokenLine(saved))
        assertEquals(completedLine(cachedStream()), spokenLine(cachedStream()))
    }
}
