package com.chaya.app.ui.theme

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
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
import com.chaya.app.browser.ThoroughScanFabOverlay
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.DownloadActions
import com.chaya.app.downloads.DownloadsContent
import com.chaya.app.downloads.StateArea
import com.chaya.app.library.LibraryFiles
import com.chaya.app.library.ZipItem
import com.chaya.app.library.ZipLoadState
import com.chaya.app.library.ZipView
import com.chaya.app.ui.navigation.chayaNavEnterTransition
import com.chaya.app.ui.navigation.chayaNavPopEnterTransition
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
