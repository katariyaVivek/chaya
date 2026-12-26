package com.chaya.app.ui.navigation

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.DownloadActions
import com.chaya.app.downloads.DownloadsContent
import com.chaya.app.home.HomeContent
import com.chaya.app.library.FileKind
import com.chaya.app.library.LibraryFiles
import com.chaya.app.library.PictureViewerRoute
import com.chaya.app.library.VIEWER_TITLE_TAG
import com.chaya.app.library.ZipItem
import com.chaya.app.library.ZipViewerRoute
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * End-to-end navigation parity for built-in media viewers across Home, Library List, Library Grid,
 * PictureViewer, ZipViewer, and Player on a real NavHost back stack.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class MediaViewerNavigationTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val dir: File = Files.createTempDirectory("chaya-nav-viewers").toFile()
    private val now = System.currentTimeMillis()
    private val postKey = "https://www.instagram.com/p/abc/\nSunset"

    private lateinit var nav: NavHostController
    /** Null until the stored downloads are loaded, as the app's are after Android closed it. */
    private lateinit var tasksState: MutableState<List<DownloadTask>?>
    private val events = mutableListOf<String>()

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun task(
        id: Long,
        title: String,
        fileName: String,
        mimeType: String,
        page: String = "https://x.com/a/status/$id",
        groupKey: String? = null,
        url: String = "https://cdn.example/$id",
    ) = DownloadTask(
        id = id,
        url = url,
        pageUrl = page,
        fileName = fileName,
        mimeType = mimeType,
        state = DownloadState.COMPLETED,
        filePath = File(dir, fileName).path,
        createdAt = now - 10_000 + id,
        updatedAt = now - 10_000 + id,
        title = title,
        groupKey = groupKey,
    )

    private val heroVideo = task(1, "Me at the zoo", "zoo.mp4", "video/mp4", "https://www.youtube.com/watch?v=1")
    private val postPic1 = task(2, "Sunset (1 of 3)", "s1.jpg", "image/jpeg", "https://www.instagram.com/p/abc/", groupKey = postKey)
    private val postPic2 = task(3, "Sunset (2 of 3)", "s2.jpg", "image/jpeg", "https://www.instagram.com/p/abc/", groupKey = postKey)
    private val postVideo = task(4, "Sunset (3 of 3)", "s3.mp4", "video/mp4", "https://www.instagram.com/p/abc/", groupKey = postKey)
    private val cat = task(5, "Cat", "Cat.webp", "image/webp")
    private val dog = task(6, "Dog", "Dog.webp", "image/webp")
    private val zip = task(7, "Everything @someone posted", "someone.zip", "application/zip", url = "chaya-archive://x/someone")
    private val song = task(8, "A song", "song.m4a", "audio/mp4")

    private val allTasks = listOf(heroVideo, postPic1, postPic2, postVideo, cat, dog, zip, song)

    private val zipEntries = listOf(
        ZipItem("a.jpg", "a.jpg", 10, FileKind.PICTURE),
        ZipItem("b.mp4", "b.mp4", 20, FileKind.VIDEO),
    )

    private val files = object : LibraryFiles {
        override suspend fun frameFor(task: DownloadTask): File? = null
        override suspend fun zipItems(task: DownloadTask) = Result.success(zipEntries)
        override suspend fun zipFile(task: DownloadTask, item: ZipItem) = File(dir, item.name).apply { writeText(item.name) }
        override fun forget(task: DownloadTask) = Unit
    }

    private fun start(
        startDestination: String = Screen.Home.route,
        startInGrid: Boolean = false,
        loaded: List<DownloadTask>? = allTasks,
    ) {
        events.clear()
        tasksState = mutableStateOf(loaded)
        composeRule.setContent {
            nav = rememberNavController()
            val stored = tasksState.value
            val tasks = stored.orEmpty()
            NavHost(navController = nav, startDestination = startDestination) {
                composable(Screen.Home.route) {
                    HomeContent(
                        tasks = tasks,
                        files = files,
                        onPlace = { nav.goTo(it) },
                        actions = DownloadActions(
                            play = { id -> nav.navigate(Screen.playerRoute(id)) },
                            viewPictures = { id, post -> nav.navigate(Screen.pictureViewerRoute(id, post)) },
                            openZip = { id -> nav.navigate(Screen.zipViewerRoute(id)) },
                            open = { task -> events += "external ${task.id}" },
                        ),
                    )
                }
                composable(Screen.Downloads.route) {
                    DownloadsContent(
                        tasks = tasks,
                        grid = startInGrid,
                        onGridChange = {},
                        files = files,
                        actions = DownloadActions(
                            play = { id -> nav.navigate(Screen.playerRoute(id)) },
                            viewPictures = { id, post -> nav.navigate(Screen.pictureViewerRoute(id, post)) },
                            openZip = { id -> nav.navigate(Screen.zipViewerRoute(id)) },
                            open = { task -> events += "external ${task.id}" },
                            share = { chosen -> events += "share ${chosen.map { it.id }}" },
                        ),
                    )
                }
                composable(
                    route = Screen.Player.route,
                    arguments = listOf(
                        navArgument(Screen.PLAYER_ARGS) { type = NavType.LongType },
                        navArgument(Screen.PLAYER_AT) { type = NavType.LongType; defaultValue = -1L },
                    ),
                ) { entry ->
                    events += "player ${entry.arguments?.getLong(Screen.PLAYER_ARGS)}"
                }
                composable(
                    route = Screen.PictureViewer.route,
                    arguments = listOf(
                        navArgument(Screen.VIEWER_TASK_ID) { type = NavType.LongType },
                        navArgument(Screen.VIEWER_MODE) { type = NavType.StringType; defaultValue = PictureViewerMode.SINGLE.arg },
                        navArgument(Screen.VIEWER_INDEX) { type = NavType.IntType; defaultValue = 0 },
                    ),
                ) { entry ->
                    PictureViewerRoute(
                        taskId = entry.arguments?.getLong(Screen.VIEWER_TASK_ID) ?: -1L,
                        mode = PictureViewerMode.fromArg(entry.arguments?.getString(Screen.VIEWER_MODE)),
                        startIndex = entry.arguments?.getInt(Screen.VIEWER_INDEX) ?: 0,
                        tasks = stored,
                        files = files,
                        onClose = { nav.popBackStack() },
                        onPlay = { id -> nav.navigate(Screen.playerRoute(id)) },
                        onOpenExternal = { task, _ -> events += "external ${task.id}" },
                        onShareTasks = { chosen, _ -> events += "share ${chosen.map { it.id }}" },
                        onShareFile = { file, _, _ -> events += "share file ${file.name}" },
                        onSaveFile = { file, name, _, _ -> events += "save file ${file.name} as $name" },
                    )
                }
                composable(
                    route = Screen.ZipViewer.route,
                    arguments = listOf(navArgument(Screen.VIEWER_TASK_ID) { type = NavType.LongType }),
                ) { entry ->
                    ZipViewerRoute(
                        taskId = entry.arguments?.getLong(Screen.VIEWER_TASK_ID) ?: -1L,
                        tasks = stored,
                        files = files,
                        onClose = { nav.popBackStack() },
                        onOpenPicture = { zipId, index -> nav.navigate(Screen.zipPictureRoute(zipId, index)) },
                        onOpenFile = { _, file, mime, _ -> events += "open file ${file.name} $mime" },
                        onShareFile = { file, _, _ -> events += "share file ${file.name}" },
                        onSaveFile = { file, name, _, _ -> events += "save file ${file.name} as $name" },
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** Turns Home's deck to [title]'s card and opens it. */
    private fun openCard(title: String) {
        val card = hasContentDescription("$title.", substring = true)
        fun turn(label: String): Boolean {
            val turn = composeRule.onNode(hasContentDescription(" of ", substring = true)).fetchSemanticsNode()
                .config.getOrNull(SemanticsActions.CustomActions).orEmpty().firstOrNull { it.label == label } ?: return false
            composeRule.runOnIdle { turn.action() }
            composeRule.waitForIdle()
            return true
        }
        while (turn("Card before")) composeRule.waitForIdle()
        while (composeRule.onAllNodes(card).fetchSemanticsNodes().isEmpty()) check(turn("Next card")) { "No card for $title" }
        composeRule.onNode(card).performClick()
    }

    @Test
    fun `Home opens pictures, posts, and ZIPs in built-in viewers and Back returns to Home`() {
        start(Screen.Home.route)

        // Open standalone picture from Home
        openCard("Cat")
        composeRule.waitForIdle()
        assertEquals(Screen.PictureViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })
        composeRule.onNodeWithText("2 of 2").assertExists()
        composeRule.onNodeWithTag(VIEWER_TITLE_TAG).assertTextEquals("Cat")

        // Close returns directly to Home
        composeRule.onNodeWithContentDescription("Close").performClick()
        composeRule.waitForIdle()
        assertEquals(Screen.Home.route, composeRule.runOnIdle { nav.currentDestination?.route })

        // Open multi-file post from Home
        openCard("Sunset")
        composeRule.waitForIdle()
        assertEquals(Screen.PictureViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })
        composeRule.onNodeWithText("1 of 3").assertExists()
        composeRule.onNodeWithTag(VIEWER_TITLE_TAG).assertTextEquals("Sunset (1 of 3)")
        composeRule.onNodeWithContentDescription("Share").performClick()
        assertEquals(listOf("share [2]"), events)

        composeRule.onNodeWithContentDescription("Close").performClick()
        composeRule.waitForIdle()
        assertEquals(Screen.Home.route, composeRule.runOnIdle { nav.currentDestination?.route })

        // Open ZIP from Home
        openCard("Everything @someone posted")
        composeRule.waitForIdle()
        assertEquals(Screen.ZipViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })
        composeRule.onNodeWithText("2 files").assertExists()

        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.waitForIdle()
        assertEquals(Screen.Home.route, composeRule.runOnIdle { nav.currentDestination?.route })

        // Audio falls back to external viewer
        openCard("A song")
        assertTrue(events.contains("external 8"))
    }

    @Test
    fun `Library List opens post items at their page and ZIPs with picture drill-down`() {
        start(Screen.Downloads.route, startInGrid = false)

        // Tap 2nd picture of post in Library List -> opens post pager at "2 of 3"
        composeRule.onNodeWithText("Sunset (2 of 3)").performClick()
        composeRule.waitForIdle()
        assertEquals(Screen.PictureViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })
        composeRule.onNodeWithText("2 of 3").assertExists()
        composeRule.onNodeWithTag(VIEWER_TITLE_TAG).assertTextEquals("Sunset (2 of 3)")

        composeRule.onNodeWithContentDescription("Close").performClick()
        composeRule.waitForIdle()
        assertEquals(Screen.Downloads.route, composeRule.runOnIdle { nav.currentDestination?.route })

        // Tap ZIP in Library List -> ZipViewer -> tap picture -> PictureViewer -> Back -> ZipViewer -> Back -> Library List
        composeRule.onNodeWithText("Everything @someone posted").performClick()
        composeRule.waitForIdle()
        assertEquals(Screen.ZipViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })
        composeRule.onNodeWithText("2 files").assertExists()

        composeRule.onNodeWithContentDescription("b.mp4").performClick()
        composeRule.waitUntil(5_000) { events.any { it.startsWith("open file b.mp4 ") } }

        composeRule.onNodeWithContentDescription("b.mp4").performTouchInput { longClick() }
        composeRule.onNodeWithText("Save to phone").performClick()
        composeRule.waitUntil(5_000) { events.contains("save file b.mp4 as b.mp4") }

        composeRule.onNodeWithContentDescription("a.jpg").performClick()
        composeRule.waitForIdle()
        assertEquals(Screen.PictureViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })
        composeRule.onNodeWithTag(VIEWER_TITLE_TAG).assertTextEquals("a.jpg")
        composeRule.onNodeWithContentDescription("Save to phone").assertExists()

        composeRule.onNodeWithContentDescription("Close").performClick()
        composeRule.waitForIdle()
        assertEquals(Screen.ZipViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })

        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.waitForIdle()
        assertEquals(Screen.Downloads.route, composeRule.runOnIdle { nav.currentDestination?.route })
    }

    @Test
    fun `playing a video inside a post pushes Player and Back returns to PictureViewer`() {
        start(Screen.Downloads.route, startInGrid = true)

        composeRule.runOnIdle { nav.navigate(Screen.pictureViewerRoute(postVideo.id, post = true)) }
        composeRule.waitForIdle()
        assertEquals(Screen.PictureViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })
        composeRule.onNodeWithText("3 of 3").assertExists()

        composeRule.onNodeWithContentDescription("Play Sunset (3 of 3)").performClick()
        composeRule.waitForIdle()
        assertEquals(Screen.Player.route, composeRule.runOnIdle { nav.currentDestination?.route })
        assertTrue(events.contains("player 4"))

        composeRule.runOnIdle { nav.popBackStack() }
        composeRule.waitForIdle()
        assertEquals(Screen.PictureViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })
        composeRule.onNodeWithText("3 of 3").assertExists()
    }

    @Test
    fun `a viewer opened before the stored downloads are loaded waits for them instead of closing`() {
        // As after Android closed the app with a viewer open: its route comes back before the downloads do
        start(Screen.Home.route, loaded = null)

        composeRule.runOnIdle { nav.navigate(Screen.pictureViewerRoute(cat.id)) }
        composeRule.waitForIdle()
        assertEquals(Screen.PictureViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })

        tasksState.value = allTasks
        composeRule.waitForIdle()
        assertEquals(Screen.PictureViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })
        composeRule.onNodeWithTag(VIEWER_TITLE_TAG).assertTextEquals("Cat")

        composeRule.runOnIdle {
            nav.popBackStack()
            tasksState.value = null
            nav.navigate(Screen.zipViewerRoute(zip.id))
        }
        composeRule.waitForIdle()
        assertEquals(Screen.ZipViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })
        tasksState.value = allTasks
        composeRule.waitForIdle()
        assertEquals(Screen.ZipViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })
        composeRule.onNodeWithContentDescription("a.jpg").assertExists()
    }

    @Test
    fun `missing or deleted task pops viewer route back stack immediately`() {
        start(Screen.Home.route)

        composeRule.runOnIdle { nav.navigate(Screen.pictureViewerRoute(999L)) }
        composeRule.waitForIdle()
        assertEquals(Screen.Home.route, composeRule.runOnIdle { nav.currentDestination?.route })

        composeRule.runOnIdle { nav.navigate(Screen.zipViewerRoute(999L)) }
        composeRule.waitForIdle()
        assertEquals(Screen.Home.route, composeRule.runOnIdle { nav.currentDestination?.route })

        // Deleting an open picture pops back to Home
        openCard("Cat")
        composeRule.waitForIdle()
        assertEquals(Screen.PictureViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })
        tasksState.value = allTasks.filterNot { it.id == cat.id }
        composeRule.waitForIdle()
        assertEquals(Screen.Home.route, composeRule.runOnIdle { nav.currentDestination?.route })
        composeRule.onAllNodesWithText("2 of 2").assertCountEquals(0)
    }
}
