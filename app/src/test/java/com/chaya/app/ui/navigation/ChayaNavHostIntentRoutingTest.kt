package com.chaya.app.ui.navigation

import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.chaya.app.OpenedDownloads
import com.chaya.app.SharedLinks
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.history.PagesToOpen
import com.chaya.app.subtitles.LineSearch
import com.chaya.app.supercut.SUPERCUT_ROUTE
import com.chaya.app.supercut.SupercutToOpen
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pending-intent routing on a real NavHost back stack: cold-start download restoration gating,
 * viewer routing, external/missing fallbacks, and immediate browser routing for links/pages.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChayaNavHostIntentRoutingTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var nav: NavHostController
    private lateinit var restoredFlow: MutableStateFlow<Boolean>
    private lateinit var downloadsFlow: MutableStateFlow<List<DownloadTask>>
    private val visitedRoutes = mutableListOf<String>()

    @After
    fun tearDown() {
        SharedLinks.pending.value?.let(SharedLinks::consume)
        OpenedDownloads.pending.value?.let(OpenedDownloads::consume)
        PagesToOpen.pending.value?.let(PagesToOpen::consume)
        SupercutToOpen.clear()
    }

    private fun task(
        id: Long,
        fileName: String,
        mimeType: String,
        filePath: String? = "/tmp/$fileName",
        groupKey: String? = null,
        url: String = "https://cdn.example/$id",
    ) = DownloadTask(
        id = id,
        url = url,
        pageUrl = "https://example.com/item/$id",
        fileName = fileName,
        mimeType = mimeType,
        state = DownloadState.COMPLETED,
        filePath = filePath,
        title = fileName,
        groupKey = groupKey,
    )

    private val videoTask = task(1L, "clip.mp4", "video/mp4")
    private val singlePictureTask = task(2L, "cat.jpg", "image/jpeg")
    private val postPictureTask = task(3L, "sunset.jpg", "image/jpeg", groupKey = "https://example.com/p/1\nSunset")
    private val zipTask = task(4L, "archive.zip", "application/zip")
    private val audioTask = task(5L, "song.m4a", "audio/mp4")

    private fun start(
        restored: Boolean = false,
        downloads: List<DownloadTask> = emptyList(),
    ) {
        visitedRoutes.clear()
        restoredFlow = MutableStateFlow(restored)
        downloadsFlow = MutableStateFlow(downloads)
        composeRule.setContent {
            nav = rememberNavController()
            DisposableEffect(nav) {
                val listener = NavController.OnDestinationChangedListener { _, destination, arguments ->
                    when (destination.route) {
                        Screen.Browser.route -> visitedRoutes += "browser"
                        Screen.Downloads.route -> visitedRoutes += "library"
                        Screen.Player.route -> visitedRoutes += "player:${arguments?.getLong(Screen.PLAYER_ARGS)}"
                        Screen.PictureViewer.route -> {
                            val id = arguments?.getLong(Screen.VIEWER_TASK_ID)
                            val mode = arguments?.getString(Screen.VIEWER_MODE)
                            visitedRoutes += "pictures:$id:$mode"
                        }
                        Screen.ZipViewer.route -> visitedRoutes += "zip:${arguments?.getLong(Screen.VIEWER_TASK_ID)}"
                    }
                }
                nav.addOnDestinationChangedListener(listener)
                onDispose { nav.removeOnDestinationChangedListener(listener) }
            }
            PendingIntentEffects(
                navController = nav,
                restored = restoredFlow,
                downloads = downloadsFlow,
            )
            NavHost(navController = nav, startDestination = Screen.Home.route) {
                composable(Screen.Home.route) {}
                composable(Screen.Browser.route) {}
                composable(Screen.Downloads.route) {}
                composable(
                    route = Screen.Player.route,
                    arguments = listOf(
                        navArgument(Screen.PLAYER_ARGS) { type = NavType.LongType },
                        navArgument(Screen.PLAYER_AT) {
                            type = NavType.LongType
                            defaultValue = -1L
                        },
                    ),
                ) {}
                composable(
                    route = Screen.PictureViewer.route,
                    arguments = listOf(
                        navArgument(Screen.VIEWER_TASK_ID) { type = NavType.LongType },
                        navArgument(Screen.VIEWER_MODE) {
                            type = NavType.StringType
                            defaultValue = PictureViewerMode.SINGLE.arg
                        },
                        navArgument(Screen.VIEWER_INDEX) {
                            type = NavType.IntType
                            defaultValue = 0
                        },
                    ),
                ) {}
                composable(
                    route = Screen.ZipViewer.route,
                    arguments = listOf(
                        navArgument(Screen.VIEWER_TASK_ID) { type = NavType.LongType },
                    ),
                ) {}
                composable(SUPERCUT_ROUTE) {}
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun `cold start holds opened download until restored then opens Player`() {
        OpenedDownloads.offer(videoTask.id)
        start(restored = false, downloads = emptyList())

        // Must stay on Home and keep the pending id unconsumed until restoration completes.
        assertEquals(Screen.Home.route, composeRule.runOnIdle { nav.currentDestination?.route })
        assertEquals(videoTask.id, OpenedDownloads.pending.value)

        downloadsFlow.value = listOf(videoTask)
        restoredFlow.value = true
        composeRule.waitForIdle()

        assertNull(OpenedDownloads.pending.value)
        assertEquals(Screen.Player.route, composeRule.runOnIdle { nav.currentDestination?.route })
        assertEquals(videoTask.id, composeRule.runOnIdle { nav.currentBackStackEntry?.arguments?.getLong(Screen.PLAYER_ARGS) })
    }

    @Test
    fun `restored single and post pictures route to PictureViewer with matching mode`() {
        OpenedDownloads.offer(singlePictureTask.id)
        start(restored = false, downloads = emptyList())

        downloadsFlow.value = listOf(singlePictureTask, postPictureTask)
        restoredFlow.value = true
        composeRule.waitForIdle()

        assertNull(OpenedDownloads.pending.value)
        assertEquals(Screen.PictureViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })
        assertEquals(singlePictureTask.id, composeRule.runOnIdle { nav.currentBackStackEntry?.arguments?.getLong(Screen.VIEWER_TASK_ID) })
        assertEquals(PictureViewerMode.SINGLE.arg, composeRule.runOnIdle { nav.currentBackStackEntry?.arguments?.getString(Screen.VIEWER_MODE) })

        // Warm notification tap for a post picture routes immediately with POST mode.
        OpenedDownloads.offer(postPictureTask.id)
        composeRule.waitForIdle()

        assertNull(OpenedDownloads.pending.value)
        assertEquals(Screen.PictureViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })
        assertEquals(postPictureTask.id, composeRule.runOnIdle { nav.currentBackStackEntry?.arguments?.getLong(Screen.VIEWER_TASK_ID) })
        assertEquals(PictureViewerMode.POST.arg, composeRule.runOnIdle { nav.currentBackStackEntry?.arguments?.getString(Screen.VIEWER_MODE) })
    }

    @Test
    fun `restored zip download routes to ZipViewer`() {
        OpenedDownloads.offer(zipTask.id)
        start(restored = false, downloads = emptyList())

        downloadsFlow.value = listOf(zipTask)
        restoredFlow.value = true
        composeRule.waitForIdle()

        assertNull(OpenedDownloads.pending.value)
        assertEquals(Screen.ZipViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })
        assertEquals(zipTask.id, composeRule.runOnIdle { nav.currentBackStackEntry?.arguments?.getLong(Screen.VIEWER_TASK_ID) })
    }

    @Test
    fun `external-only download falls back to Library after restoration`() {
        OpenedDownloads.offer(audioTask.id)
        start(restored = false, downloads = emptyList())

        assertEquals(Screen.Home.route, composeRule.runOnIdle { nav.currentDestination?.route })
        assertEquals(audioTask.id, OpenedDownloads.pending.value)

        downloadsFlow.value = listOf(audioTask)
        restoredFlow.value = true
        composeRule.waitForIdle()

        assertNull(OpenedDownloads.pending.value)
        assertEquals(Screen.Downloads.route, composeRule.runOnIdle { nav.currentDestination?.route })
    }

    @Test
    fun `missing download falls back to Library after restoration`() {
        OpenedDownloads.offer(999L)
        start(restored = false, downloads = emptyList())

        assertEquals(Screen.Home.route, composeRule.runOnIdle { nav.currentDestination?.route })
        assertEquals(999L, OpenedDownloads.pending.value)

        downloadsFlow.value = listOf(videoTask)
        restoredFlow.value = true
        composeRule.waitForIdle()

        assertNull(OpenedDownloads.pending.value)
        assertEquals(Screen.Downloads.route, composeRule.runOnIdle { nav.currentDestination?.route })
    }

    @Test
    fun `rapidly offering a second download before restoration opens only the newer download`() {
        OpenedDownloads.offer(videoTask.id)
        start(restored = false, downloads = emptyList())

        OpenedDownloads.offer(zipTask.id)
        composeRule.waitForIdle()

        assertEquals(Screen.Home.route, composeRule.runOnIdle { nav.currentDestination?.route })
        assertEquals(zipTask.id, OpenedDownloads.pending.value)

        downloadsFlow.value = listOf(videoTask, zipTask)
        restoredFlow.value = true
        composeRule.waitForIdle()

        assertNull(OpenedDownloads.pending.value)
        assertEquals(Screen.ZipViewer.route, composeRule.runOnIdle { nav.currentDestination?.route })
        assertEquals(zipTask.id, composeRule.runOnIdle { nav.currentBackStackEntry?.arguments?.getLong(Screen.VIEWER_TASK_ID) })
        assertEquals(listOf("zip:${zipTask.id}"), visitedRoutes)
    }

    @Test
    fun `SharedLinks routes to Browse without waiting for download restoration`() {
        start(restored = false, downloads = emptyList())

        SharedLinks.offer("https://example.com/shared")
        composeRule.waitForIdle()

        assertEquals(Screen.Browser.route, composeRule.runOnIdle { nav.currentDestination?.route })
    }

    @Test
    fun `PagesToOpen routes to Browse without waiting for download restoration`() {
        start(restored = false, downloads = emptyList())

        PagesToOpen.open("https://example.com/bookmark")
        composeRule.waitForIdle()

        assertEquals(Screen.Browser.route, composeRule.runOnIdle { nav.currentDestination?.route })
    }

    @Test
    fun `tapping notification for already-open Player video does not duplicate Player on back stack`() {
        start(restored = true, downloads = listOf(videoTask))

        OpenedDownloads.offer(videoTask.id)
        composeRule.waitForIdle()
        assertEquals(Screen.Player.route, composeRule.runOnIdle { nav.currentDestination?.route })
        assertEquals(videoTask.id, composeRule.runOnIdle { nav.currentBackStackEntry?.arguments?.getLong(Screen.PLAYER_ARGS) })

        // Tapping the media notification again while already on this video must not push a second Player.
        OpenedDownloads.offer(videoTask.id)
        composeRule.waitForIdle()
        assertNull(OpenedDownloads.pending.value)
        assertEquals(listOf("player:${videoTask.id}"), visitedRoutes)

        // One Back returns directly to Home.
        composeRule.runOnIdle { nav.popBackStack() }
        composeRule.waitForIdle()
        assertEquals(Screen.Home.route, composeRule.runOnIdle { nav.currentDestination?.route })
    }

    @Test
    fun `SupercutToOpen routes to supercut and consumes pending without changing DownloadsScreen`() {
        start(restored = false, downloads = emptyList())
        val results = LineSearch.Results(
            hits = listOf(LineSearch.Hit(1L, "Video 1", "en", 1_000L, 2_000L, "actually", listOf(0 until 8))),
            total = 1,
        )

        SupercutToOpen.open(results)
        composeRule.waitForIdle()

        assertNull(SupercutToOpen.pending.value)
        assertEquals(results, SupercutToOpen.active.value)
        assertEquals(SUPERCUT_ROUTE, composeRule.runOnIdle { nav.currentDestination?.route })
    }
}
