package com.chaya.app.ui.theme

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import com.chaya.app.browser.AddressBar
import com.chaya.app.browser.NewTabPage
import com.chaya.app.browser.TabGridOverlay
import com.chaya.app.browser.TabSummary
import com.chaya.app.browser.ThoroughScanFabOverlay
import com.chaya.app.detection.MediaSheetModel
import com.chaya.app.detection.RankedMedia
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.DownloadActions
import com.chaya.app.downloads.DownloadsContent
import com.chaya.app.downloads.StateArea
import com.chaya.app.library.LibraryFiles
import com.chaya.app.library.ZipItem
import com.chaya.app.library.ZipLoadState
import com.chaya.app.library.ZipView
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import com.chaya.app.model.MediaKind
import com.chaya.app.subtitles.SubtitleLine
import com.chaya.app.ui.components.DetectedMediaSheet
import com.chaya.app.ui.components.ScrollBars
import com.chaya.app.ui.components.TabGrid
import com.chaya.app.ui.components.slidingBar
import com.chaya.app.ui.navigation.chayaNavEnterTransition
import com.chaya.app.ui.navigation.chayaNavPopEnterTransition
import com.chaya.app.ui.player.Transcript
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.abs

/**
 * Reduced-motion accessibility tests: verifies [LocalReducedMotion] derivation in [ChayaTheme]
 * and opacity-only / static behavior across [Modifier.pressScale], [StaggeredAppear], and all
 * five spatial transition sites (ChayaNavHost, BrowserScreen FAB, BrowserScreen TabGrid,
 * BrowserChrome Clear button, and DownloadsScreen StateArea).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class ReducedMotionTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun restoreAnimatorScale() {
        Settings.Global.putFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
    }

    // --------------------------------------------------------------------- //
    // 1. LocalReducedMotion derivation
    // --------------------------------------------------------------------- //

    @Test
    fun `ChayaTheme provides LocalReducedMotion false by default and true when ANIMATOR_DURATION_SCALE is 0f`() {
        Settings.Global.putFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        var observed = true
        composeRule.setContent {
            ChayaTheme {
                observed = LocalReducedMotion.current
            }
        }
        composeRule.waitForIdle()
        assertFalse("Expected LocalReducedMotion == false when ANIMATOR_DURATION_SCALE is 1f", observed)
    }

    @Test
    fun `ChayaTheme provides LocalReducedMotion true when ANIMATOR_DURATION_SCALE is 0f`() {
        Settings.Global.putFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            0f,
        )
        var observed = false
        composeRule.setContent {
            ChayaTheme {
                observed = LocalReducedMotion.current
            }
        }
        composeRule.waitForIdle()
        assertTrue("Expected LocalReducedMotion == true when ANIMATOR_DURATION_SCALE is 0f", observed)
    }

    // --------------------------------------------------------------------- //
    // 2. Modifier.pressScale
    // --------------------------------------------------------------------- //

    @Test
    fun `pressScale keeps scale at 1f on pointer press under reduced motion`() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ChayaTheme(reducedMotion = true) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Box(
                        modifier = Modifier
                            .size(100.dp)
                            .pressScale(0.8f),
                    ) {
                        Box(Modifier.fillMaxSize().testTag("pressTarget"))
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        val initialBounds = composeRule.onNodeWithTag("pressTarget").fetchSemanticsNode().boundsInRoot
        composeRule.onNodeWithTag("pressTarget").performTouchInput { down(center) }
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(150L)

        val pressedBounds = composeRule.onNodeWithTag("pressTarget").fetchSemanticsNode().boundsInRoot
        assertEquals(initialBounds.width, pressedBounds.width, 0.5f)
        assertEquals(initialBounds.height, pressedBounds.height, 0.5f)
    }

    @Test
    fun `pressScale shrinks control on pointer press when reduced motion is off`() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ChayaTheme(reducedMotion = false) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Box(
                        modifier = Modifier
                            .size(100.dp)
                            .pressScale(0.8f),
                    ) {
                        Box(Modifier.fillMaxSize().testTag("pressTarget"))
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        val initialBounds = composeRule.onNodeWithTag("pressTarget").fetchSemanticsNode().boundsInRoot
        composeRule.onNodeWithTag("pressTarget").performTouchInput { down(center) }
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(150L)

        val pressedBounds = composeRule.onNodeWithTag("pressTarget").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected pressScale to shrink width (${pressedBounds.width} < ${initialBounds.width})",
            pressedBounds.width < initialBounds.width - 5f,
        )
    }

    // --------------------------------------------------------------------- //
    // 3. StaggeredAppear (direct + BrowserChrome, DownloadsScreen, ZipView)
    // --------------------------------------------------------------------- //

    @Test
    fun `StaggeredAppear holds translationY at 0f and skips stagger delay under reduced motion`() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ChayaTheme(reducedMotion = true) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    StaggeredAppear(index = 4) {
                        Box(Modifier.size(40.dp).testTag("staggerItem"))
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        val initialTop = composeRule.onNodeWithTag("staggerItem").fetchSemanticsNode().boundsInRoot.top

        composeRule.mainClock.advanceTimeBy(100L)
        val midTop = composeRule.onNodeWithTag("staggerItem").fetchSemanticsNode().boundsInRoot.top

        composeRule.mainClock.advanceTimeBy(500L)
        val settledTop = composeRule.onNodeWithTag("staggerItem").fetchSemanticsNode().boundsInRoot.top

        assertEquals("Expected translationY == 0f at t=0", settledTop, initialTop, 0.5f)
        assertEquals("Expected translationY == 0f mid-animation", settledTop, midTop, 0.5f)
    }

    @Test
    fun `StaggeredAppear completes without stagger delay under reduced motion`() {
        val start = composeRule.mainClock.currentTime
        composeRule.setContent {
            ChayaTheme(reducedMotion = true) {
                StaggeredAppear(index = 10) {
                    Box(Modifier.size(40.dp))
                }
            }
        }
        composeRule.waitForIdle()
        val elapsed = composeRule.mainClock.currentTime - start
        assertTrue(
            "Expected StaggeredAppear(index = 10) to skip 700ms delay under reduced motion (elapsed=${elapsed}ms)",
            elapsed < 500L,
        )
    }

    @Test
    fun `StaggeredAppear applies vertical rise and stagger delay when reduced motion is off`() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ChayaTheme(reducedMotion = false) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    StaggeredAppear(index = 4) {
                        Box(Modifier.size(40.dp).testTag("staggerItem"))
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        val initialTop = composeRule.onNodeWithTag("staggerItem").fetchSemanticsNode().boundsInRoot.top

        // Before 4 * 70L = 280ms delay expires, offsetY must still be at 20f
        composeRule.mainClock.advanceTimeBy(150L)
        val duringDelayTop = composeRule.onNodeWithTag("staggerItem").fetchSemanticsNode().boundsInRoot.top

        composeRule.mainClock.advanceTimeBy(600L)
        val settledTop = composeRule.onNodeWithTag("staggerItem").fetchSemanticsNode().boundsInRoot.top

        assertEquals("Expected initial 20px vertical offset", settledTop + 20f, initialTop, 1f)
        assertEquals("Expected stagger delay to hold offset at 20px before 280ms", initialTop, duringDelayTop, 1f)
    }

    @Test
    fun `StaggeredAppear in BrowserChrome, DownloadsScreen, and ZipView renders without vertical rise under reduced motion`() {
        val dummyFiles = object : LibraryFiles {
            override suspend fun frameFor(task: DownloadTask): File? = null
            override suspend fun zipItems(task: DownloadTask) = Result.success(emptyList<ZipItem>())
            override suspend fun zipFile(task: DownloadTask, item: ZipItem) = File(item.name)
            override fun forget(task: DownloadTask) = Unit
        }

        // BrowserChrome NewTabPage onboarding hint
        composeRule.mainClock.autoAdvance = false
        var screen by mutableStateOf(0)
        composeRule.setContent {
            ChayaTheme(reducedMotion = true) {
                when (screen) {
                    0 -> NewTabPage(
                        visible = true,
                        showOnboardingHint = true,
                        onDismissOnboardingHint = {},
                        onSelectUrl = {},
                    )
                    1 -> DownloadsContent(
                        tasks = emptyList(),
                        grid = false,
                        onGridChange = {},
                        files = dummyFiles,
                        actions = DownloadActions(),
                    )
                    2 -> ZipView(
                        title = "Empty.zip",
                        state = ZipLoadState.Ready(emptyList()),
                        fileFor = { null },
                        onClose = {},
                        onRetry = {},
                        onView = {},
                        onShare = {},
                        onSave = {},
                    )
                    else -> ZipView(
                        title = "Broken.zip",
                        state = ZipLoadState.Failed("Corrupted"),
                        fileFor = { null },
                        onClose = {},
                        onRetry = {},
                        onView = {},
                        onShare = {},
                        onSave = {},
                    )
                }
            }
        }

        fun assertNoVerticalRise(nodeText: String, substring: Boolean = false) {
            Snapshot.sendApplyNotifications()
            composeRule.mainClock.advanceTimeByFrame()
            val initialTop = composeRule.onNodeWithText(nodeText, substring = substring).fetchSemanticsNode().boundsInRoot.top
            composeRule.mainClock.advanceTimeBy(500L)
            val settledTop = composeRule.onNodeWithText(nodeText, substring = substring).fetchSemanticsNode().boundsInRoot.top
            assertEquals("Expected no vertical rise for '$nodeText'", settledTop, initialTop, 0.5f)
        }

        assertNoVerticalRise("Tap to dismiss.", substring = true)

        composeRule.runOnUiThread { screen = 1 }
        assertNoVerticalRise("Nothing saved yet")

        composeRule.runOnUiThread { screen = 2 }
        assertNoVerticalRise("No files in this ZIP")

        composeRule.runOnUiThread { screen = 3 }
        assertNoVerticalRise("Couldn't open this ZIP")
    }

    // --------------------------------------------------------------------- //
    // 4. Site 1: ChayaNavHost enterTransition / popEnterTransition
    // --------------------------------------------------------------------- //

    @Test
    fun `ChayaNavHost route transition is opacity-only under reduced motion`() {
        assertNavEnterScale(reducedMotion = true)
    }

    @Test
    fun `ChayaNavHost route transition scales on enter when reduced motion is off`() {
        assertNavEnterScale(reducedMotion = false)
    }

    private fun assertNavEnterScale(reducedMotion: Boolean) {
        composeRule.mainClock.autoAdvance = false
        lateinit var nav: NavHostController
        composeRule.setContent {
            ChayaTheme(reducedMotion = reducedMotion) {
                val reduced = LocalReducedMotion.current
                nav = rememberNavController()
                NavHost(
                    navController = nav,
                    startDestination = "a",
                    enterTransition = { chayaNavEnterTransition(reduced) },
                    popEnterTransition = { chayaNavPopEnterTransition },
                ) {
                    composable("a") { Box(Modifier.fillMaxSize()) }
                    composable("b") {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Box(Modifier.size(200.dp).testTag("destB"))
                        }
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnIdle { nav.navigate("b") }
        composeRule.mainClock.advanceTimeBy(32L)
        val midWidth = composeRule.onNodeWithTag("destB").fetchSemanticsNode().boundsInRoot.width

        composeRule.mainClock.advanceTimeBy(500L)
        val settledWidth = composeRule.onNodeWithTag("destB").fetchSemanticsNode().boundsInRoot.width

        if (reducedMotion) {
            assertEquals("Expected no scale under reduced motion", settledWidth, midWidth, 0.5f)
        } else {
            assertTrue(
                "Expected scaleIn (< settledWidth) when reduced motion is off ($midWidth vs $settledWidth)",
                midWidth < settledWidth - 1f,
            )
        }
    }

    // --------------------------------------------------------------------- //
    // 5. Site 2: BrowserScreen thorough-scan FAB
    // --------------------------------------------------------------------- //

    @Test
    fun `BrowserScreen thorough-scan FAB transition is opacity-only under reduced motion`() {
        assertThoroughScanFabScale(reducedMotion = true)
    }

    @Test
    fun `BrowserScreen thorough-scan FAB transition scales when reduced motion is off`() {
        assertThoroughScanFabScale(reducedMotion = false)
    }

    private fun assertThoroughScanFabScale(reducedMotion: Boolean) {
        composeRule.mainClock.autoAdvance = false
        var visible by mutableStateOf(false)
        composeRule.setContent {
            ChayaTheme(reducedMotion = reducedMotion) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomEnd) {
                    ThoroughScanFabOverlay(visible = visible, onClick = {})
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        composeRule.runOnUiThread { visible = true }
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(32L)
        val midEnterWidth = composeRule.onNodeWithText("Scan more thoroughly", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot.width

        composeRule.mainClock.advanceTimeBy(500L)
        val settledWidth = composeRule.onNodeWithText("Scan more thoroughly", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot.width

        composeRule.runOnUiThread { visible = false }
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(32L)
        val midExitWidth = composeRule.onNodeWithText("Scan more thoroughly", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot.width

        if (reducedMotion) {
            assertEquals("Expected no enter scale under reduced motion", settledWidth, midEnterWidth, 0.5f)
            assertEquals("Expected no exit scale under reduced motion", settledWidth, midExitWidth, 0.5f)
        } else {
            assertTrue(
                "Expected enter scaleIn (< settled) when reduced motion is off ($midEnterWidth vs $settledWidth)",
                midEnterWidth < settledWidth - 1f,
            )
            assertTrue(
                "Expected exit scaleOut (< settled) when reduced motion is off ($midExitWidth vs $settledWidth)",
                midExitWidth < settledWidth - 1f,
            )
        }
    }

    // --------------------------------------------------------------------- //
    // 6. Site 3: BrowserScreen TabGrid overlay
    // --------------------------------------------------------------------- //

    @Test
    fun `BrowserScreen TabGrid overlay transition is opacity-only under reduced motion`() {
        assertTabGridScale(reducedMotion = true)
    }

    @Test
    fun `BrowserScreen TabGrid overlay transition scales when reduced motion is off`() {
        assertTabGridScale(reducedMotion = false)
    }

    private fun assertTabGridScale(reducedMotion: Boolean) {
        composeRule.mainClock.autoAdvance = false
        var visible by mutableStateOf(false)
        composeRule.setContent {
            ChayaTheme(reducedMotion = reducedMotion) {
                TabGridOverlay(visible = visible) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(200.dp).testTag("tabGridContent"))
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        composeRule.runOnUiThread { visible = true }
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(32L)
        val midEnterWidth = composeRule.onNodeWithTag("tabGridContent").fetchSemanticsNode().boundsInRoot.width

        composeRule.mainClock.advanceTimeBy(500L)
        val settledWidth = composeRule.onNodeWithTag("tabGridContent").fetchSemanticsNode().boundsInRoot.width

        composeRule.runOnUiThread { visible = false }
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(32L)
        val midExitWidth = composeRule.onNodeWithTag("tabGridContent").fetchSemanticsNode().boundsInRoot.width

        if (reducedMotion) {
            assertEquals("Expected no enter scale under reduced motion", settledWidth, midEnterWidth, 0.5f)
            assertEquals("Expected no exit scale under reduced motion", settledWidth, midExitWidth, 0.5f)
        } else {
            assertTrue(
                "Expected enter scaleIn (> settled) when reduced motion is off ($midEnterWidth vs $settledWidth)",
                midEnterWidth > settledWidth + 1f,
            )
            assertTrue(
                "Expected exit scaleOut (> settled) when reduced motion is off ($midExitWidth vs $settledWidth)",
                midExitWidth > settledWidth + 1f,
            )
        }
    }

    // --------------------------------------------------------------------- //
    // 7. Site 4: BrowserChrome Clear button
    // --------------------------------------------------------------------- //

    @Test
    fun `BrowserChrome Clear button transition is opacity-only under reduced motion`() {
        assertClearButtonScale(reducedMotion = true)
    }

    @Test
    fun `BrowserChrome Clear button transition scales when reduced motion is off`() {
        assertClearButtonScale(reducedMotion = false)
    }

    private fun assertClearButtonScale(reducedMotion: Boolean) {
        composeRule.mainClock.autoAdvance = false
        var input by mutableStateOf("")
        composeRule.setContent {
            ChayaTheme(reducedMotion = reducedMotion) {
                AddressBar(
                    url = "https://example.com",
                    homeVisible = false,
                    input = input,
                    onInputChange = { input = it },
                    onGo = {},
                    onPaste = {},
                    onReload = {},
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        // Tap UrlPill to switch AddressBar into editing mode (where Clear button AnimatedVisibility lives)
        composeRule.onNodeWithText("example.com").performClick()
        composeRule.mainClock.advanceTimeBy(100L)

        composeRule.runOnUiThread { input = "https://example.com/video" }
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(32L)
        val midEnterWidth = composeRule.onNodeWithContentDescription("Clear").fetchSemanticsNode().boundsInRoot.width

        composeRule.mainClock.advanceTimeBy(500L)
        val settledWidth = composeRule.onNodeWithContentDescription("Clear").fetchSemanticsNode().boundsInRoot.width

        composeRule.runOnUiThread { input = "" }
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(80L)
        val midExitWidth = composeRule.onNodeWithContentDescription("Clear").fetchSemanticsNode().boundsInRoot.width

        if (reducedMotion) {
            assertEquals("Expected no enter scale under reduced motion", settledWidth, midEnterWidth, 0.5f)
            assertEquals("Expected no exit scale under reduced motion", settledWidth, midExitWidth, 0.5f)
        } else {
            assertTrue(
                "Expected enter scaleIn (< settled) when reduced motion is off ($midEnterWidth vs $settledWidth)",
                midEnterWidth < settledWidth - 1f,
            )
            assertTrue(
                "Expected exit scaleOut (< settled) when reduced motion is off ($midExitWidth vs $settledWidth)",
                midExitWidth < settledWidth - 1f,
            )
        }
    }

    // --------------------------------------------------------------------- //
    // 8. Site 5: DownloadsScreen StateArea
    // --------------------------------------------------------------------- //

    @Test
    fun `DownloadsScreen StateArea transition is opacity-only under reduced motion`() {
        assertStateAreaSlide(reducedMotion = true)
    }

    @Test
    fun `DownloadsScreen StateArea transition slides vertically when reduced motion is off`() {
        assertStateAreaSlide(reducedMotion = false)
    }

    private fun assertStateAreaSlide(reducedMotion: Boolean) {
        composeRule.mainClock.autoAdvance = false
        var task by mutableStateOf(
            DownloadTask(
                id = 1L,
                url = "https://example.com/video.mp4",
                pageUrl = "https://example.com/",
                fileName = "video.mp4",
                mimeType = "video/mp4",
                state = DownloadState.QUEUED,
                title = "Sample",
            ),
        )
        composeRule.setContent {
            ChayaTheme(reducedMotion = reducedMotion) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    StateArea(task = task)
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        composeRule.runOnUiThread { task = task.copy(state = DownloadState.PAUSED) }
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(32L)
        val midTops = composeRule.onAllNodesWithText("Paused", substring = true)
            .fetchSemanticsNodes()
            .map { it.boundsInRoot.top }
        assertTrue("Expected transitioning nodes in StateArea", midTops.isNotEmpty())

        composeRule.mainClock.advanceTimeBy(500L)
        val settledTop = composeRule.onNodeWithText("Paused", substring = true).fetchSemanticsNode().boundsInRoot.top

        if (reducedMotion) {
            midTops.forEach { midTop ->
                assertEquals("Expected no vertical slide under reduced motion", settledTop, midTop, 0.5f)
            }
        } else {
            assertTrue(
                "Expected vertical slide displacement when reduced motion is off ($midTops vs $settledTop)",
                midTops.any { abs(it - settledTop) > 1f },
            )
        }
    }

    // --------------------------------------------------------------------- //
    // 9. Site 6: ScrollBars visibleFraction / slidingBar
    // --------------------------------------------------------------------- //

    @Test
    fun `ScrollBars slidingBar snaps immediately without tween under reduced motion`() {
        assertScrollBarsSlide(reducedMotion = true)
    }

    @Test
    fun `ScrollBars slidingBar animates smoothly when reduced motion is off`() {
        assertScrollBarsSlide(reducedMotion = false)
    }

    private fun assertScrollBarsSlide(reducedMotion: Boolean) {
        composeRule.mainClock.autoAdvance = false
        val bars = ScrollBars(12f)
        lateinit var fraction: State<Float>
        composeRule.setContent {
            ChayaTheme(reducedMotion = reducedMotion) {
                fraction = bars.visibleFraction()
                Box(Modifier.fillMaxWidth().height(80.dp).slidingBar(fraction).testTag("slidingBar"))
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        val fullHeight = composeRule.onNodeWithTag("slidingBar").fetchSemanticsNode().boundsInRoot.height
        assertTrue("Expected non-zero initial height", fullHeight > 0f)

        composeRule.runOnUiThread {
            bars.start(100f)
            bars.drag(20f, canHide = true)
        }
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(80L)
        val midHideHeight = composeRule.onNodeWithTag("slidingBar").fetchSemanticsNode().boundsInRoot.height

        if (reducedMotion) {
            assertEquals("Expected fraction == 0f immediately under reduced motion", 0f, fraction.value, 0.001f)
            assertEquals("Expected collapsed height immediately under reduced motion", 0f, midHideHeight, 0.5f)
        } else {
            assertTrue(
                "Expected slidingBar mid-hide height between 0 and full ($midHideHeight vs $fullHeight)",
                midHideHeight in 1f..(fullHeight - 1f),
            )
        }

        composeRule.mainClock.advanceTimeBy(500L)
        assertEquals(0f, fraction.value, 0.001f)

        composeRule.runOnUiThread {
            bars.drag(40f, canHide = true)
        }
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(80L)
        val midShowHeight = composeRule.onNodeWithTag("slidingBar").fetchSemanticsNode().boundsInRoot.height

        if (reducedMotion) {
            assertEquals("Expected fraction == 1f immediately under reduced motion", 1f, fraction.value, 0.001f)
            assertEquals("Expected full height immediately under reduced motion", fullHeight, midShowHeight, 0.5f)
        } else {
            assertTrue(
                "Expected slidingBar mid-show height between 0 and full ($midShowHeight vs $fullHeight)",
                midShowHeight in 1f..(fullHeight - 1f),
            )
        }
    }

    // --------------------------------------------------------------------- //
    // 10. Site 7: DetectedMediaSheet AdsToggle chevron rotation
    // --------------------------------------------------------------------- //

    @Test
    fun `DetectedMediaSheet AdsToggle chevron snaps rotation under reduced motion`() {
        assertAdsChevronRotation(reducedMotion = true)
    }

    @Test
    fun `DetectedMediaSheet AdsToggle chevron animates rotation when reduced motion is off`() {
        assertAdsChevronRotation(reducedMotion = false)
    }

    private fun assertAdsChevronRotation(reducedMotion: Boolean) {
        val ad = RankedMedia(
            media = DetectedMedia(
                url = "https://s0.2mdn.net/ad.mp4",
                pageUrl = "https://site.example/watch",
                mimeType = "video/mp4",
                source = DetectionSource.NETWORK,
            ),
            kind = MediaKind.VIDEO,
            title = "Ad 1",
            subtitle = "Ad · 0:15 · MP4",
            thumbnailUrl = null,
            durationSeconds = 15.0,
            videoHeight = null,
            isLikelyAd = true,
            score = 0,
        )
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ChayaTheme(reducedMotion = reducedMotion) {
                DetectedMediaSheet(
                    model = MediaSheetModel(null, emptyList(), listOf(ad), 0),
                    onDismiss = {},
                    onDownload = {},
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(500L)

        fun readChevronRotation(): Float {
            val iconLayout = composeRule.onNodeWithTag("adsChevron", useUnmergedTree = true)
                .fetchSemanticsNode().layoutInfo
            val rotationRegex = Regex("""rotationZ=([-0-9.]+)""")
            for (mod in iconLayout.getModifierInfo()) {
                val match = rotationRegex.find(mod.modifier.toString())
                if (match != null) return match.groupValues[1].toFloat()
            }
            return 0f
        }

        assertEquals(0f, readChevronRotation(), 0.5f)

        composeRule.onNodeWithContentDescription("Show likely ads").performClick()
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(32L)
        val midExpandRotation = readChevronRotation()

        if (reducedMotion) {
            assertEquals("Expected chevron to snap to 180f under reduced motion", 180f, midExpandRotation, 0.5f)
        } else {
            assertTrue(
                "Expected chevron mid-rotation between 0 and 180 when reduced motion is off ($midExpandRotation)",
                midExpandRotation in 1f..179f,
            )
            composeRule.mainClock.advanceTimeBy(300L)
            assertEquals(180f, readChevronRotation(), 0.5f)
        }

        composeRule.onNodeWithContentDescription("Hide likely ads").performClick()
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(32L)
        val midCollapseRotation = readChevronRotation()

        if (reducedMotion) {
            assertEquals("Expected chevron to snap to 0f under reduced motion", 0f, midCollapseRotation, 0.5f)
        } else {
            assertTrue(
                "Expected chevron mid-collapse rotation between 0 and 180 when reduced motion is off ($midCollapseRotation)",
                midCollapseRotation in 1f..179f,
            )
        }
    }

    // --------------------------------------------------------------------- //
    // 11. Site 8: TabGrid lazy item reflow (Modifier.animateItem)
    // --------------------------------------------------------------------- //

    @Test
    fun `TabGrid skips item placement animation under reduced motion`() {
        assertTabGridItemReflow(reducedMotion = true)
    }

    @Test
    fun `TabGrid animates item placement when reduced motion is off`() {
        assertTabGridItemReflow(reducedMotion = false)
    }

    private fun assertTabGridItemReflow(reducedMotion: Boolean) {
        composeRule.mainClock.autoAdvance = false
        val tabs = listOf(
            TabSummary(1, "First tab", "https://first.example/"),
            TabSummary(2, "Second tab", "https://second.example/"),
        )
        composeRule.setContent {
            ChayaTheme(reducedMotion = reducedMotion) {
                TabGrid(
                    tabs = tabs,
                    activeId = 1,
                    onSelect = {},
                    onClose = {},
                    onNewTab = {},
                    onCloseAll = {},
                    onDismiss = {},
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(500L)
        val initialLeft = composeRule.onNodeWithText("Second tab").fetchSemanticsNode().boundsInRoot.left

        composeRule.onNodeWithContentDescription("Close First tab").performClick()
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(32L)
        val midLeft = composeRule.onNodeWithText("Second tab").fetchSemanticsNode().boundsInRoot.left

        composeRule.mainClock.advanceTimeBy(600L)
        val settledLeft = composeRule.onNodeWithText("Second tab").fetchSemanticsNode().boundsInRoot.left

        assertTrue("Expected Second tab to move from column 1 to column 0 ($initialLeft -> $settledLeft)", initialLeft > settledLeft + 20f)
        if (reducedMotion) {
            assertEquals("Expected no item placement animation under reduced motion", settledLeft, midLeft, 0.5f)
        } else {
            assertTrue(
                "Expected item placement animation when reduced motion is off (mid=$midLeft, settled=$settledLeft)",
                midLeft > settledLeft + 5f,
            )
        }
    }

    // --------------------------------------------------------------------- //
    // 12. Site 9: DownloadsScreen lazy item reflow (Modifier.animateItem)
    // --------------------------------------------------------------------- //

    @Test
    fun `DownloadsScreen skips item placement animation under reduced motion`() {
        assertDownloadsItemReflow(reducedMotion = true)
    }

    @Test
    fun `DownloadsScreen animates item placement when reduced motion is off`() {
        assertDownloadsItemReflow(reducedMotion = false)
    }

    private fun assertDownloadsItemReflow(reducedMotion: Boolean) {
        val dummyFiles = object : LibraryFiles {
            override suspend fun frameFor(task: DownloadTask): File? = null
            override suspend fun zipItems(task: DownloadTask) = Result.success(emptyList<ZipItem>())
            override suspend fun zipFile(task: DownloadTask, item: ZipItem) = File(item.name)
            override fun forget(task: DownloadTask) = Unit
        }
        val first = DownloadTask(
            id = 1L,
            url = "https://example.com/one.mp4",
            pageUrl = "https://example.com/",
            fileName = "one.mp4",
            mimeType = "video/mp4",
            state = DownloadState.PAUSED,
            title = "First clip",
            // The list shows the newest first: left to the clock, a millisecond between the two swaps them
            createdAt = 2_000,
        )
        val second = DownloadTask(
            id = 2L,
            url = "https://example.com/two.mp4",
            pageUrl = "https://example.com/",
            fileName = "two.mp4",
            mimeType = "video/mp4",
            state = DownloadState.PAUSED,
            title = "Second clip",
            createdAt = 1_000,
        )
        var tasks by mutableStateOf(listOf(first, second))
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ChayaTheme(reducedMotion = reducedMotion) {
                DownloadsContent(
                    tasks = tasks,
                    grid = false,
                    onGridChange = {},
                    files = dummyFiles,
                    actions = DownloadActions(),
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(500L)
        val initialTop = composeRule.onNodeWithText("Second clip").fetchSemanticsNode().boundsInRoot.top

        composeRule.runOnUiThread { tasks = listOf(second) }
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(32L)
        val midTop = composeRule.onNodeWithText("Second clip").fetchSemanticsNode().boundsInRoot.top

        composeRule.mainClock.advanceTimeBy(600L)
        val settledTop = composeRule.onNodeWithText("Second clip").fetchSemanticsNode().boundsInRoot.top

        assertTrue("Expected Second clip to move upward ($initialTop -> $settledTop)", initialTop > settledTop + 20f)
        if (reducedMotion) {
            assertEquals("Expected no item placement animation under reduced motion", settledTop, midTop, 0.5f)
        } else {
            assertTrue(
                "Expected item placement animation when reduced motion is off (mid=$midTop, settled=$settledTop)",
                midTop > settledTop + 5f,
            )
        }
    }

    // --------------------------------------------------------------------- //
    // 13. Site 10: Transcript auto-scroll (scrollToItem vs animateScrollToItem)
    // --------------------------------------------------------------------- //

    @Test
    fun `Transcript auto-scroll snaps immediately under reduced motion`() {
        assertTranscriptAutoScroll(reducedMotion = true)
    }

    @Test
    fun `Transcript auto-scroll animates smoothly when reduced motion is off`() {
        assertTranscriptAutoScroll(reducedMotion = false)
    }

    private fun assertTranscriptAutoScroll(reducedMotion: Boolean) {
        val lines = List(30) { index ->
            SubtitleLine(
                start = index * 5_000L,
                end = (index + 1) * 5_000L,
                text = "Subtitle line $index",
            )
        }
        var current by mutableStateOf<Int?>(0)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ChayaTheme(reducedMotion = reducedMotion) {
                Box(Modifier.fillMaxWidth().height(240.dp)) {
                    Transcript(
                        lines = lines,
                        language = "en",
                        current = current,
                        onSeek = {},
                    )
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(500L)
        assertTrue(
            "Expected target line to start off-screen",
            composeRule.onAllNodesWithText("Subtitle line 20").fetchSemanticsNodes().isEmpty(),
        )

        composeRule.runOnUiThread { current = 20 }
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(32L)
        val midTop = composeRule.onAllNodesWithText("Subtitle line 20")
            .fetchSemanticsNodes()
            .firstOrNull()
            ?.boundsInRoot
            ?.top

        composeRule.mainClock.advanceTimeBy(2_000L)
        val settledTop = composeRule.onNodeWithText("Subtitle line 20").fetchSemanticsNode().boundsInRoot.top

        if (reducedMotion) {
            assertTrue(
                "Expected Transcript to snap target line into view immediately under reduced motion",
                midTop != null,
            )
            assertEquals(
                "Expected no scroll animation under reduced motion",
                settledTop,
                midTop!!,
                0.5f,
            )
        } else {
            assertTrue(
                "Expected Transcript to animate toward target line when reduced motion is off (midTop=$midTop, settledTop=$settledTop)",
                midTop == null || midTop > settledTop + 10f,
            )
        }
    }
}

/**
 * Verifies [ChayaTheme] derives [LocalReducedMotion] as true when Compose's [MotionDurationScale]
 * is 0f even if [Settings.Global.ANIMATOR_DURATION_SCALE] is 1f.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReducedMotionDurationScaleTest {

    private val zeroMotionScale = object : MotionDurationScale {
        override val scaleFactor: Float = 0f
    }

    @get:Rule
    val composeRule = createComposeRule(effectContext = zeroMotionScale)

    @Test
    fun `ChayaTheme provides LocalReducedMotion true when MotionDurationScale is 0f`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        Settings.Global.putFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        var observed = false
        composeRule.setContent {
            ChayaTheme {
                observed = LocalReducedMotion.current
            }
        }
        composeRule.waitForIdle()
        assertTrue("Expected LocalReducedMotion == true when MotionDurationScale is 0f", observed)
    }
}
