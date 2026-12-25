package com.chaya.app.downloads

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ApplicationProvider
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.home.Place
import com.chaya.app.library.CachedLibraryFiles
import com.chaya.app.library.FileKind
import com.chaya.app.library.LibraryFiles
import com.chaya.app.library.ZipItem
import com.chaya.app.subtitles.LineSearch
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Downloads screen as a library: list and grid, kind, site and title, a post's pictures in the viewer,
 * choosing several to share or delete, and an account's ZIP opened to show what it holds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class DownloadsLibraryTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val dir: File = Files.createTempDirectory("chaya-library").toFile()

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private val now = System.currentTimeMillis()
    private val post = "https://www.instagram.com/p/abc/\nSunset"

    private fun task(
        id: Long,
        title: String,
        fileName: String,
        mimeType: String,
        page: String,
        state: DownloadState = DownloadState.COMPLETED,
        groupKey: String? = null,
        url: String = "https://cdn.example/$id",
    ) = DownloadTask(
        id = id, url = url, pageUrl = page, fileName = fileName, mimeType = mimeType, state = state,
        filePath = File(dir, fileName).path, createdAt = now - 10_000 + id, updatedAt = now - 10_000 + id,
        title = title, groupKey = groupKey,
    )

    private val zoo = task(1, "Me at the zoo", "Me at the zoo.mp4", "video/mp4", "https://www.youtube.com/watch?v=1")
    private val sunset = (1..3).map { n ->
        task(1L + n, "Sunset ($n of 3)", "Sunset ($n of 3).jpg", "image/jpeg", "https://www.instagram.com/p/abc/", groupKey = post)
    }
    private val cat = task(5, "Cat", "Cat.webp", "image/webp", "https://x.com/a/status/5")
    private val dog = task(6, "Dog", "Dog.webp", "image/webp", "https://x.com/a/status/6")
    private val zip = task(7, "Everything @someone posted", "someone.zip", "application/zip", "https://x.com/someone",
        url = "chaya-archive://x/someone")
    private val running = task(8, "Still going", "Still going.mp4", "video/mp4", "https://www.youtube.com/watch?v=8",
        state = DownloadState.DOWNLOADING)

    private val all = listOf(zoo) + sunset + listOf(cat, dog, zip, running)

    private val events = mutableListOf<String>()

    private val zipEntries = listOf(
        ZipItem("a.jpg", "a.jpg", 10, FileKind.PICTURE),
        ZipItem("b.mp4", "b.mp4", 20, FileKind.VIDEO),
    )

    private fun libraryFiles(
        loadZip: suspend (DownloadTask) -> Result<List<ZipItem>> = { Result.success(zipEntries) },
    ) = object : LibraryFiles {
        override suspend fun frameFor(task: DownloadTask): File? = null
        override suspend fun zipItems(task: DownloadTask) = loadZip(task)
        override suspend fun zipFile(task: DownloadTask, item: ZipItem) = File(dir, item.name).apply { writeText(item.name) }
        override fun forget(task: DownloadTask) = Unit
    }

    private val actions = DownloadActions(
        open = { events += "open ${it.id}" },
        play = { events += "play $it" },
        playAt = { id, at -> events += "play $id at $at" },
        viewPictures = { id, post -> events += "pictures $id post=$post" },
        openZip = { id -> events += "zip $id" },
        delete = { chosen -> events += "delete ${chosen.map { it.id }}" },
        share = { chosen -> events += "share ${chosen.map { it.id }}" },
    )

    private fun show(
        startInGrid: Boolean = true,
        tasks: List<DownloadTask> = all,
        searchLines: (suspend (String, List<DownloadTask>, Set<Long>, LineSearch.Reach) -> LineSearch.Results)? = null,
        menu: DownloadsMenu = DownloadsMenu(),
        onPlace: ((Place) -> Unit)? = null,
        loadZip: suspend (DownloadTask) -> Result<List<ZipItem>> = { Result.success(zipEntries) },
    ) {
        val fakeFiles = libraryFiles(loadZip)
        composeRule.setContent {
            var grid by remember { mutableStateOf(startInGrid) }
            DownloadsContent(
                tasks = tasks,
                grid = grid,
                onGridChange = {
                    grid = it
                    events += "grid $it"
                },
                files = fakeFiles,
                actions = actions,
                menu = menu,
                onPlace = onPlace,
                searchLines = searchLines,
            )
        }
    }

    @Test
    fun `scrolling the grid moves the filters and navigation with the title`() = checkScrolling(true)

    @Test
    fun `scrolling the list moves the filters and navigation with the title`() = checkScrolling(false)

    private fun checkScrolling(grid: Boolean) {
        show(startInGrid = grid, tasks = (1L..80L).map { zoo.copy(id = it, title = "Clip $it") } + cat.copy(id = 81), onPlace = {})
        val search = composeRule.onNodeWithContentDescription("Search downloads")
        val videos = composeRule.onNodeWithText("Videos")
        val home = composeRule.onNodeWithContentDescription("Home")
        search.assertIsDisplayed()
        composeRule.onRoot().performTouchInput { swipeUp(startY = height * 0.8f, endY = height * 0.4f) }
        search.assertIsNotDisplayed()
        videos.assertIsNotDisplayed()
        home.assertIsNotDisplayed()
        composeRule.onRoot().performTouchInput { swipeDown(startY = height * 0.4f, endY = height * 0.5f) }
        search.assertIsDisplayed()
        videos.assertIsDisplayed()
        home.assertIsDisplayed()
    }

    @Test
    fun `the search finds what is said in finished videos, and a line plays from its time`() {
        val subtitles = File(dir, "subtitles").apply { mkdirs() }
        File(subtitles, "1.en.srt").writeText(
            "1\n00:00:05,000 --> 00:00:07,000\nThe elephants are here.\n\n2\n00:00:09,000 --> 00:00:10,000\nThey are big.\n"
        )
        // Still downloading: its subtitles are not searched yet
        File(subtitles, "8.en.srt").writeText("1\n00:00:01,000 --> 00:00:02,000\nMore elephants.\n")
        val lines = LineSearch(subtitles)
        show(searchLines = { query, finished, among, reach ->
            lines.refresh(finished.map { LineSearch.Video(it.id, displayTitle(it)) })
            lines.search(query, among, reach)
        })

        composeRule.onNodeWithContentDescription("Search downloads").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("Elephant")
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("Said once in 1 video").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithText("Said once in 1 video").performClick()

        composeRule.onNodeWithText("Me at the zoo").assertExists()
        composeRule.onNodeWithText("The elephants are here.").performClick()

        assertEquals(listOf("play 1 at 5000"), events)
    }

    @Test
    fun `a misspelt search shows the nearest titles and lines, and says so`() {
        val subtitles = File(dir, "subtitles").apply { mkdirs() }
        File(subtitles, "1.en.srt").writeText("1\n00:00:05,000 --> 00:00:07,000\nThe elephants are here.\n")
        val lines = LineSearch(subtitles)
        val reaches = mutableListOf<LineSearch.Reach>()
        show(searchLines = { query, finished, among, reach ->
            reaches += reach
            lines.refresh(finished.map { LineSearch.Video(it.id, displayTitle(it)) })
            lines.search(query, among, reach)
        })
        composeRule.onNodeWithContentDescription("Search downloads").performClick()

        // No title is near, but a line is
        composeRule.onNode(hasSetTextAction()).performTextInput("elefants")
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Something close is said once in 1 video").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("No exact match. These are the closest.").assertDoesNotExist()

        // A title is near: it is listed as a guess
        composeRule.onNode(hasSetTextAction()).performTextReplacement("sunste")
        composeRule.onNodeWithText("No exact match. These are the closest.").assertExists()
        composeRule.onNodeWithContentDescription("Sunset, Instagram · 3 files").assertExists()
        composeRule.onNodeWithContentDescription("Me at the zoo, YouTube").assertDoesNotExist()

        // Spelt right: no guess, among the titles or in what is said
        composeRule.onNode(hasSetTextAction()).performTextReplacement("sunset")
        composeRule.onNodeWithText("No exact match. These are the closest.").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Sunset, Instagram · 3 files").assertExists()
        composeRule.waitUntil(5_000) { reaches.lastOrNull() == LineSearch.Reach.AS_TYPED }
    }

    @Test
    fun `a download the view does not show is no match in place of one it does`() {
        val clip = running.copy(title = "Medison", fileName = "Medison.mp4")
        val reaches = mutableListOf<LineSearch.Reach>()
        show(
            tasks = listOf(zoo.copy(title = "Madison", fileName = "Madison.mp4"), cat, clip),
            searchLines = { _, _, _, reach -> LineSearch.Results().also { reaches += reach } },
        )

        // The grid shows what is saved, not the download still running that holds the word as typed
        composeRule.onNodeWithContentDescription("Search downloads").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("medison")
        composeRule.onNodeWithContentDescription("Madison, YouTube").assertExists()
        composeRule.waitUntil(5_000) { reaches == listOf(LineSearch.Reach.CLOSEST) }
        composeRule.onNodeWithText("No exact match. These are the closest.").assertExists()

        // The list shows both, so there the one as typed is the match
        composeRule.onNodeWithContentDescription("More in the Library").performClick()
        composeRule.onNodeWithText("Show as list").performClick()
        composeRule.onNodeWithText("Medison").assertExists()
        composeRule.onNodeWithText("Madison").assertDoesNotExist()
        // What is said is searched again too, no longer guessing
        composeRule.waitUntil(5_000) { reaches.drop(1) == listOf(LineSearch.Reach.AS_TYPED) }
        composeRule.onNodeWithText("No exact match. These are the closest.").assertDoesNotExist()

        // And only what is done
        composeRule.onNodeWithContentDescription("Showing all").performClick()
        composeRule.onNodeWithText("Done").performClick()
        composeRule.onNodeWithText("Madison").assertExists()
        composeRule.waitUntil(5_000) { reaches.drop(2) == listOf(LineSearch.Reach.CLOSEST) }
        composeRule.onNodeWithText("No exact match. These are the closest.").assertExists()
    }

    @Test
    fun `the header imports a video from the phone and opens Settings, and has no Back, the Library being a place`() {
        show(menu = DownloadsMenu(onAddVideo = { events += "import" }, onOpenSettings = { events += "settings" }))

        composeRule.onNodeWithText("Library").assertExists()
        composeRule.onNodeWithContentDescription("Back").assertDoesNotExist()
        // Not "Add a video", which read as a second way to save one beside the bar's Paste a link
        composeRule.onNodeWithContentDescription("Add a video").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Import from this phone").performClick()
        composeRule.onNodeWithContentDescription("More in the Library").performClick()
        composeRule.onNodeWithText("Settings").performClick()

        assertEquals(listOf("import", "settings"), events)
    }

    @Test
    fun `a Library of one kind from one site has nothing to narrow by, so no row of choices`() {
        show(tasks = listOf(zoo, zoo.copy(id = 9, title = "Again")))

        listOf("All", "Videos", "Pictures", "YouTube", "Instagram").forEach { composeRule.onNodeWithText(it).assertDoesNotExist() }
    }

    @Test
    fun `while something is unfinished the list can show only that, from the same row as the kinds`() {
        show(startInGrid = false, tasks = listOf(zoo, cat, running))

        composeRule.onNodeWithText("Me at the zoo").assertExists()
        composeRule.onNodeWithContentDescription("Showing all").performClick()
        composeRule.onNodeWithText("Active").performClick()

        composeRule.onNodeWithContentDescription("Showing active").assertExists()
        composeRule.onNodeWithText("Still going").assertExists()
        composeRule.onNodeWithText("Me at the zoo").assertDoesNotExist()
    }

    @Test
    fun `the kind chosen narrows what is said too`() {
        val subtitles = File(dir, "subtitles").apply { mkdirs() }
        File(subtitles, "1.en.srt").writeText("1\n00:00:05,000 --> 00:00:07,000\nThe elephants are here.\n")
        val lines = LineSearch(subtitles)
        val asked = mutableListOf<Set<Long>>()
        show(searchLines = { query, finished, among, reach ->
            asked += among
            lines.refresh(finished.map { LineSearch.Video(it.id, displayTitle(it)) })
            lines.search(query, among, reach)
        })

        composeRule.onNodeWithText("Pictures").performClick()
        composeRule.onNodeWithContentDescription("Search downloads").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("elephants")
        composeRule.waitUntil(5_000) { asked.isNotEmpty() }
        composeRule.waitForIdle()

        assertTrue(asked.last().none { it == zoo.id })
        composeRule.onAllNodesWithText("Said once in 1 video").assertCountEquals(0)
    }

    @Test
    fun `the switch moves between the list and a grid of what is done, a post on one tile`() {
        show(startInGrid = false)
        composeRule.onNodeWithText("Still going").assertExists()

        composeRule.onNodeWithContentDescription("More in the Library").performClick()
        composeRule.onNodeWithText("Show as grid").performClick()

        composeRule.onNodeWithContentDescription("Sunset, Instagram · 3 files").assertExists()
        composeRule.onNodeWithContentDescription("Dog, X").assertExists()
        // What is still downloading stays in the list; the grid points to it.
        composeRule.onAllNodesWithContentDescription("Still going, YouTube").assertCountEquals(0)
        composeRule.onNodeWithText("1 still downloading · Show list").performClick()

        composeRule.onNodeWithText("Still going").assertExists()
        assertEquals(listOf("grid true", "grid false"), events)
    }

    @Test
    fun `kind, site and title narrow the grid`() {
        show()

        composeRule.onNodeWithText("Pictures").performClick()
        composeRule.onNodeWithContentDescription("Sunset, Instagram · 3 files").assertExists()
        composeRule.onAllNodesWithContentDescription("Me at the zoo, YouTube").assertCountEquals(0)

        composeRule.onNodeWithText("X").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription("Cat, X").assertExists()
        composeRule.onAllNodesWithContentDescription("Sunset, Instagram · 3 files").assertCountEquals(0)

        composeRule.onNodeWithText("Pictures").performClick()
        composeRule.onNodeWithText("X").performScrollTo().performClick()
        composeRule.onNodeWithContentDescription("Search downloads").performClick()
        composeRule.onNode(hasSetTextAction()).performTextInput("zoo")
        composeRule.onNodeWithContentDescription("Me at the zoo, YouTube").assertExists()
        composeRule.onAllNodesWithContentDescription("Dog, X").assertCountEquals(0)

        composeRule.onNode(hasSetTextAction()).performTextInput("nothing")
        composeRule.onNodeWithText("Nothing matches").assertExists()
    }

    @Test
    fun `a post's tile routes to the picture viewer in post mode`() {
        show()

        composeRule.onNodeWithContentDescription("Sunset, Instagram · 3 files").performClick()

        assertEquals(listOf("pictures 2 post=true"), events)
    }

    @Test
    fun `a picture on its own routes to the picture viewer in single mode`() {
        show()

        composeRule.onNodeWithContentDescription("Cat, X").performClick()

        assertEquals(listOf("pictures 5 post=false"), events)
    }

    @Test
    fun `a video plays in Chaya's player`() {
        show()

        composeRule.onNodeWithContentDescription("Me at the zoo, YouTube").performClick()

        assertEquals(listOf("play 1"), events)
    }

    @Test
    fun `in the list too, videos play, pictures and ZIPs open in-app viewers, and audio opens externally`() {
        val song = task(9, "A song", "A song.m4a", "audio/mp4", "https://www.tiktok.com/@a/video/9")
        show(startInGrid = false, tasks = listOf(zoo, sunset[1], cat, zip, song))

        composeRule.onNodeWithText("Me at the zoo").performClick()
        composeRule.onNodeWithText("Sunset (2 of 3)").performClick()
        composeRule.onNodeWithText("Cat").performClick()
        composeRule.onNodeWithText("Everything @someone posted").performClick()
        composeRule.onNodeWithText("A song").performClick()

        assertEquals(
            listOf(
                "play 1",
                "pictures 3 post=true",
                "pictures 5 post=false",
                "zip 7",
                "open 9",
            ),
            events,
        )
    }

    @Test
    fun `a long press chooses, taps add more, and the chosen are shared or deleted together`() {
        show()

        composeRule.onNodeWithContentDescription("Dog, X").performTouchInput { longClick() }
        composeRule.onNodeWithText("1 chosen").assertExists()
        composeRule.onNodeWithContentDescription("Dog, X").assertIsSelected()
        composeRule.onNodeWithContentDescription("Sunset, Instagram · 3 files").performClick()
        composeRule.onNodeWithText("2 chosen").assertExists()

        composeRule.onNodeWithContentDescription("Share chosen").performClick()
        composeRule.onNodeWithContentDescription("Delete chosen").performClick()

        assertEquals(listOf("share [6, 2, 3, 4]", "delete [6, 2, 3, 4]"), events)
        composeRule.onAllNodesWithText("2 chosen").assertCountEquals(0)
    }

    @Test
    fun `an account's ZIP in the grid routes to the ZIP viewer`() {
        show()

        composeRule.onNodeWithContentDescription("Everything @someone posted, X").performClick()

        assertEquals(listOf("zip 7"), events)
    }

    @Test
    fun `CachedLibraryFiles zipItems fails when the archive is missing or corrupt and succeeds when valid`() = runBlocking {
        val realFiles = CachedLibraryFiles(ApplicationProvider.getApplicationContext())

        // Missing file on disk
        val missingResult = realFiles.zipItems(zip)
        assertTrue(missingResult.isFailure)
        assertTrue(missingResult.exceptionOrNull() is FileNotFoundException)

        // Corrupt file on disk
        val zipFile = File(zip.filePath!!)
        zipFile.writeText("not a valid zip archive")
        val corruptResult = realFiles.zipItems(zip)
        assertTrue(corruptResult.isFailure)

        // Valid archive on disk
        ZipOutputStream(zipFile.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("photo.jpg"))
            out.write(byteArrayOf(1, 2, 3))
            out.closeEntry()
        }
        val okResult = realFiles.zipItems(zip)
        assertTrue(okResult.isSuccess)
        assertEquals(listOf("photo.jpg"), okResult.getOrThrow().map { it.name })
    }

    @Test
    fun `a finished file can be shared from the list`() {
        show(startInGrid = false, tasks = listOf(zoo))

        composeRule.onNodeWithContentDescription("More actions").performClick()
        composeRule.onNodeWithText("Share").performClick()

        assertEquals(listOf("share [1]"), events)
    }
}
