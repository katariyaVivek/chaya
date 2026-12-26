package com.chaya.app.library

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.ui.navigation.PictureViewerMode
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files

/**
 * An account's ZIP opened on its own screen: what shows while it is read, when it holds nothing, when it cannot be
 * read (and Try again), and when its file is gone; and its pictures' viewer when the ZIP cannot be read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class ZipViewerRouteTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val dir: File = Files.createTempDirectory("chaya-zip-route").toFile()

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private val zip = DownloadTask(
        id = 7, url = "chaya-archive://x/someone", pageUrl = "https://x.com/someone", fileName = "someone.zip",
        mimeType = "application/zip", state = DownloadState.COMPLETED, filePath = File(dir, "someone.zip").path,
        title = "Everything @someone posted",
    )

    private val entries = listOf(
        ZipItem("a.jpg", "a.jpg", 10, FileKind.PICTURE),
        ZipItem("b.mp4", "b.mp4", 20, FileKind.VIDEO),
    )

    private val events = mutableListOf<String>()

    private fun files(load: suspend () -> Result<List<ZipItem>>) = object : LibraryFiles {
        override suspend fun frameFor(task: DownloadTask): File? = null
        override suspend fun zipItems(task: DownloadTask) = load()
        override suspend fun zipFile(task: DownloadTask, item: ZipItem) = File(dir, item.name).apply { writeText(item.name) }
        override fun forget(task: DownloadTask) = Unit
    }

    private fun showZip(load: suspend () -> Result<List<ZipItem>>) {
        composeRule.setContent {
            ZipViewerRoute(
                taskId = zip.id,
                tasks = listOf(zip),
                files = files(load),
                onClose = { events += "close" },
                onOpenPicture = { id, index -> events += "picture $id $index" },
                onOpenFile = { _, _, _, _ -> events += "open file" },
                onShareFile = { _, _, _ -> events += "share file" },
                onSaveFile = { _, _, _, _ -> events += "save file" },
            )
        }
    }

    @Test
    fun `a ZIP shows that it is being read, and Back closes it`() {
        val pending = CompletableDeferred<Result<List<ZipItem>>>()
        showZip { pending.await() }

        composeRule.onNodeWithText("Reading the ZIP").assertExists()
        composeRule.onNodeWithContentDescription("Back").performClick()

        assertEquals(listOf("close"), events)
    }

    @Test
    fun `an empty ZIP says so`() {
        showZip { Result.success(emptyList()) }

        composeRule.onNodeWithText("0 files").assertExists()
        composeRule.onNodeWithText("No files in this ZIP").assertExists()
        composeRule.onNodeWithText("Nothing in this ZIP can be shown.").assertExists()
    }

    @Test
    fun `a ZIP that cannot be read offers Try again, which reads it again`() {
        var attempts = 0
        showZip {
            attempts++
            if (attempts == 1) Result.failure(IOException("corrupt archive")) else Result.success(entries)
        }

        composeRule.onNodeWithText("Couldn't open this ZIP").assertExists()
        composeRule.onNodeWithText("Try again").performClick()

        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("2 files").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithContentDescription("a.jpg").assertExists()
        assertEquals(2, attempts)
    }

    @Test
    fun `a ZIP whose file is gone says so, and Back closes it`() {
        showZip { Result.failure(FileNotFoundException("missing")) }

        composeRule.onNodeWithText("Couldn't open this ZIP").assertExists()
        composeRule.onNodeWithText("This ZIP file isn't on this phone anymore.").assertExists()
        composeRule.onNodeWithContentDescription("Back").performClick()

        assertEquals(listOf("close"), events)
    }

    @Test
    fun `a picture of a ZIP that cannot be read closes its viewer`() {
        composeRule.setContent {
            PictureViewerRoute(
                taskId = zip.id,
                mode = PictureViewerMode.ZIP,
                startIndex = 0,
                tasks = listOf(zip),
                files = files { Result.failure(IOException("corrupt archive")) },
                onClose = { events += "close" },
                onPlay = {},
                onOpenExternal = { _, _ -> },
                onShareTasks = { _, _ -> },
                onShareFile = { _, _, _ -> },
                onSaveFile = { _, _, _, _ -> },
            )
        }

        composeRule.waitUntil(5_000) { events.isNotEmpty() }
        assertEquals(listOf("close"), events)
        composeRule.onAllNodesWithText("Couldn't open this ZIP").assertCountEquals(0)
    }
}
