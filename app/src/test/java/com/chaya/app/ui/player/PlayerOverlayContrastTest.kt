package com.chaya.app.ui.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.chaya.app.ui.theme.ChayaTheme
import com.chaya.app.ui.theme.NightContainer
import com.chaya.app.ui.theme.NightGround
import com.chaya.app.ui.theme.NightInk
import com.chaya.app.ui.theme.NightMuted
import com.chaya.app.ui.theme.PlayerBackdrop
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Verifies WCAG 2.2 AA sRGB composited contrast for translucent player overlays and shared seek tracks
 * (`SeekSlider`, `ChapterTrack`, `SeekStreakBubble`, `HoldPill`, `FullScreenTopBar`, and `SlimControls`)
 * across bright, mid-tone, and dark frames and Stage Night surfaces.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlayerOverlayContrastTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val videoFrames = listOf(
        "white (#FFFFFF)" to Color.White,
        "mid-gray (#808080)" to Color(0xFF808080),
        "black (#000000)" to Color.Black,
    )

    private val darkSurfaces = listOf(
        "PlayerBackdrop" to PlayerBackdrop,
        "NightGround" to NightGround,
        "NightContainer" to NightContainer,
    )

    private val noopActions = ControlActions(
        onSeeking = {},
        onSeekDone = {},
        onBack = {},
        onForward = {},
        onPlayPause = {},
        onSubtitles = {},
        onTurn = {},
    )

    private fun luminance(c: Color): Double {
        fun channel(v: Float): Double = if (v <= 0.04045f) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        return 0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)
    }

    private fun compositeOver(foreground: Color, background: Color): Color {
        val fa = foreground.alpha
        val ba = background.alpha
        val outA = fa + ba * (1f - fa)
        if (outA == 0f) return Color.Transparent
        return Color(
            red = (foreground.red * fa + background.red * ba * (1f - fa)) / outA,
            green = (foreground.green * fa + background.green * ba * (1f - fa)) / outA,
            blue = (foreground.blue * fa + background.blue * ba * (1f - fa)) / outA,
            alpha = outA,
        )
    }

    private fun contrast(a: Color, b: Color): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    private fun assertContrast(what: String, foreground: Color, background: Color, minimum: Double) {
        val effective = if (foreground.alpha < 1f) compositeOver(foreground, background) else foreground
        val ratio = contrast(effective, background)
        assertTrue("$what: %.2f:1, wanted >= %.2f:1".format(ratio, minimum), ratio >= minimum)
    }

    @Test
    fun `SeekSlider and ChapterTrack enabled and disabled unplayed tracks meet non-text contrast`() {
        // Enabled unplayed track must remain softer than played NightInk while meeting >= 3.0:1
        assertTrue(
            "Unplayed track alpha must stay below 1.0 to remain softer than played NightInk",
            PlayerOverlayTokens.SEEK_TRACK_UNPLAYED_ALPHA < 1f,
        )
        assertTrue(
            "Disabled track alpha must stay softer than enabled track alpha",
            PlayerOverlayTokens.SEEK_TRACK_DISABLED_ALPHA < PlayerOverlayTokens.SEEK_TRACK_UNPLAYED_ALPHA,
        )

        for ((name, surface) in darkSurfaces) {
            assertContrast(
                "Enabled unplayed seek track on $name",
                PlayerOverlayTokens.seekTrackUnplayed,
                surface,
                minimum = 3.0,
            )
            assertContrast(
                "CutTrack kept unplayed segment on $name",
                PlayerOverlayTokens.seekTrackCutKeptUnplayed,
                surface,
                minimum = 3.0,
            )
            assertContrast(
                "Disabled unplayed seek track on $name",
                PlayerOverlayTokens.seekTrackDisabled,
                surface,
                minimum = 3.0,
            )
            val unplayedLum = luminance(compositeOver(PlayerOverlayTokens.seekTrackUnplayed, surface))
            val keptLum = luminance(compositeOver(PlayerOverlayTokens.seekTrackCutKeptUnplayed, surface))
            val skippedLum = luminance(compositeOver(PlayerOverlayTokens.seekTrackDisabled, surface))
            val playedLum = luminance(NightInk)
            assertTrue("Unplayed track on $name should remain softer than played NightInk", unplayedLum < playedLum)
            assertTrue("CutTrack kept segment on $name should be brighter than skipped gap", keptLum > skippedLum)
            assertTrue("CutTrack kept unplayed segment on $name should remain softer than played NightInk", keptLum < playedLum)
        }

        for ((frameName, frame) in videoFrames) {
            val floorScrim = compositeOver(
                Color.Black.copy(alpha = PlayerOverlayTokens.FULLSCREEN_BAR_SCRIM_FLOOR_ALPHA),
                frame,
            )
            assertContrast(
                "Enabled unplayed seek track on fullscreen scrim over $frameName",
                PlayerOverlayTokens.seekTrackUnplayed,
                floorScrim,
                minimum = 3.0,
            )
            assertContrast(
                "CutTrack kept unplayed segment on fullscreen scrim over $frameName",
                PlayerOverlayTokens.seekTrackCutKeptUnplayed,
                floorScrim,
                minimum = 3.0,
            )
        }
    }

    @Test
    fun `SeekStreakBubble and HoldPill scrims keep NightInk text and icons readable over bright and dark frames`() {
        // HoldPill and SeekStreakBubble scrim exceeds SubtitleOverlay's 0.62f black alpha
        assertTrue(
            "Gesture overlay scrim alpha (${PlayerOverlayTokens.GESTURE_OVERLAY_SCRIM_ALPHA}) should exceed SubtitleOverlay's 0.62f",
            PlayerOverlayTokens.GESTURE_OVERLAY_SCRIM_ALPHA > 0.62f,
        )
        for ((frameName, frame) in videoFrames) {
            val scrim = compositeOver(PlayerOverlayTokens.gestureOverlayScrim, frame)
            assertContrast(
                "SeekStreakBubble and HoldPill NightInk over $frameName",
                NightInk,
                scrim,
                minimum = 4.5,
            )
        }
        // Explicitly verify target contrast on #FFFFFF (>= 7.0:1) and #808080 (>= 13.0:1)
        val overWhite = compositeOver(PlayerOverlayTokens.gestureOverlayScrim, Color.White)
        assertContrast("NightInk on gesture scrim over white", NightInk, overWhite, minimum = 7.0)
        val overGray = compositeOver(PlayerOverlayTokens.gestureOverlayScrim, Color(0xFF808080))
        assertContrast("NightInk on gesture scrim over mid-gray", NightInk, overGray, minimum = 13.0)
    }

    @Test
    fun `FullScreenTopBar multi-stop scrim keeps title and chapter text readable across their rendered vertical span`() {
        composeRule.setContent {
            ChayaTheme(darkTheme = true) {
                Box(modifier = Modifier.width(360.dp)) {
                    FullScreenTopBar(
                        title = "Morning Studio Tour",
                        chapterTitle = { "3 of 8 · Lighting setup" },
                        canShare = true,
                        onClose = {},
                        onChapters = {},
                        onShare = {},
                        onSettings = {},
                        modifier = Modifier.testTag("topBar"),
                    )
                }
            }
        }

        val barBounds = composeRule.onNodeWithTag("topBar").getUnclippedBoundsInRoot()
        val barHeight = (barBounds.bottom - barBounds.top).value
        assertTrue("FullScreenTopBar height must be positive", barHeight > 0f)

        val titleBounds = composeRule.onNodeWithText("Morning Studio Tour").getUnclippedBoundsInRoot()
        val chapterBounds = composeRule.onNodeWithText("3 of 8 · Lighting setup").getUnclippedBoundsInRoot()

        verifyNodeContrastOverGradient(
            nodeName = "FullScreenTopBar title",
            nodeTop = titleBounds.top.value,
            nodeBottom = titleBounds.bottom.value,
            barTop = barBounds.top.value,
            barHeight = barHeight,
            stops = PlayerOverlayTokens.fullScreenTopBarScrimStops,
            foreground = NightInk,
            minimum = 4.5,
        )
        verifyNodeContrastOverGradient(
            nodeName = "FullScreenTopBar chapter",
            nodeTop = chapterBounds.top.value,
            nodeBottom = chapterBounds.bottom.value,
            barTop = barBounds.top.value,
            barHeight = barHeight,
            stops = PlayerOverlayTokens.fullScreenTopBarScrimStops,
            foreground = NightMuted,
            minimum = 4.5,
        )
    }

    @Test
    fun `FullScreenTopBar without chapter title keeps title readable across its vertical span`() {
        composeRule.setContent {
            ChayaTheme(darkTheme = true) {
                Box(modifier = Modifier.width(360.dp)) {
                    FullScreenTopBar(
                        title = "Morning Studio Tour",
                        chapterTitle = { null },
                        canShare = false,
                        onClose = {},
                        onChapters = {},
                        onShare = {},
                        onSettings = {},
                        modifier = Modifier.testTag("topBarNoChapter"),
                    )
                }
            }
        }

        val barBounds = composeRule.onNodeWithTag("topBarNoChapter").getUnclippedBoundsInRoot()
        val barHeight = (barBounds.bottom - barBounds.top).value
        assertTrue("FullScreenTopBar height must be positive", barHeight > 0f)

        val titleBounds = composeRule.onNodeWithText("Morning Studio Tour").getUnclippedBoundsInRoot()
        verifyNodeContrastOverGradient(
            nodeName = "FullScreenTopBar title (no chapter)",
            nodeTop = titleBounds.top.value,
            nodeBottom = titleBounds.bottom.value,
            barTop = barBounds.top.value,
            barHeight = barHeight,
            stops = PlayerOverlayTokens.fullScreenTopBarScrimStops,
            foreground = NightInk,
            minimum = 4.5,
        )
    }

    @Test
    @Config(sdk = [35], qualifiers = "w640dp-h360dp")
    fun `SlimControls wide mode scrim keeps timestamps and seek track readable across their rendered vertical span`() {
        composeRule.setContent {
            ChayaTheme(darkTheme = true) {
                Box(modifier = Modifier.width(640.dp)) {
                    SlimControls(
                        atMsProvider = { 102_000L },
                        lengthMs = 375_000L,
                        marks = listOf(0.25f, 0.55f, 0.80f),
                        spans = emptyList(),
                        playing = true,
                        subtitles = true,
                        actions = noopActions,
                        stacked = false,
                        modifier = Modifier.testTag("slimWide"),
                    )
                }
            }
        }

        verifySlimControlsContrast("SlimControls(wide)", "slimWide")
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h640dp")
    fun `SlimControls stacked tall-video scrim holds floor across both seek row and button row`() {
        composeRule.setContent {
            ChayaTheme(darkTheme = true) {
                Box(modifier = Modifier.width(360.dp)) {
                    SlimControls(
                        atMsProvider = { 102_000L },
                        lengthMs = 375_000L,
                        marks = listOf(0.25f, 0.55f, 0.80f),
                        spans = emptyList(),
                        playing = true,
                        subtitles = true,
                        actions = noopActions,
                        stacked = true,
                        modifier = Modifier.testTag("slimStacked"),
                    )
                }
            }
        }

        verifySlimControlsContrast("SlimControls(stacked)", "slimStacked")
    }

    private fun verifySlimControlsContrast(label: String, tag: String) {
        val barBounds = composeRule.onNodeWithTag(tag).getUnclippedBoundsInRoot()
        val barHeight = (barBounds.bottom - barBounds.top).value
        assertTrue("$label height must be positive", barHeight > 0f)

        val elapsedBounds = composeRule.onNodeWithText("1:42").getUnclippedBoundsInRoot()
        val durationBounds = composeRule.onNodeWithText("6:15").getUnclippedBoundsInRoot()
        val seekBounds = composeRule.onNodeWithContentDescription("Seek").getUnclippedBoundsInRoot()

        verifyNodeContrastOverGradient(
            nodeName = "$label elapsed time",
            nodeTop = elapsedBounds.top.value,
            nodeBottom = elapsedBounds.bottom.value,
            barTop = barBounds.top.value,
            barHeight = barHeight,
            stops = PlayerOverlayTokens.slimControlsScrimStops,
            foreground = NightInk,
            minimum = 4.5,
        )
        verifyNodeContrastOverGradient(
            nodeName = "$label duration",
            nodeTop = durationBounds.top.value,
            nodeBottom = durationBounds.bottom.value,
            barTop = barBounds.top.value,
            barHeight = barHeight,
            stops = PlayerOverlayTokens.slimControlsScrimStops,
            foreground = NightMuted,
            minimum = 4.5,
        )
        // Track is vertically centered within the 48dp Seek touch container
        val trackCenter = (seekBounds.top.value + seekBounds.bottom.value) / 2f
        verifyNodeContrastOverGradient(
            nodeName = "$label unplayed seek track",
            nodeTop = trackCenter - 2f,
            nodeBottom = trackCenter + 2f,
            barTop = barBounds.top.value,
            barHeight = barHeight,
            stops = PlayerOverlayTokens.slimControlsScrimStops,
            foreground = PlayerOverlayTokens.seekTrackUnplayed,
            minimum = 3.0,
        )
    }

    private fun verifyNodeContrastOverGradient(
        nodeName: String,
        nodeTop: Float,
        nodeBottom: Float,
        barTop: Float,
        barHeight: Float,
        stops: Array<Pair<Float, Color>>,
        foreground: Color,
        minimum: Double,
    ) {
        val sampleYs = listOf(
            "top" to ((nodeTop - barTop) / barHeight),
            "center" to (((nodeTop + nodeBottom) / 2f - barTop) / barHeight),
            "bottom" to ((nodeBottom - barTop) / barHeight),
        )
        for ((posLabel, yFraction) in sampleYs) {
            val scrimAlpha = PlayerOverlayTokens.scrimAlphaAt(stops, yFraction)
            assertTrue(
                "$nodeName ($posLabel at y=%.2f) scrim alpha %.2f fell below floor %.2f"
                    .format(yFraction, scrimAlpha, PlayerOverlayTokens.FULLSCREEN_BAR_SCRIM_FLOOR_ALPHA),
                scrimAlpha >= PlayerOverlayTokens.FULLSCREEN_BAR_SCRIM_FLOOR_ALPHA - 1e-4f,
            )
            for ((frameName, frame) in videoFrames) {
                val scrim = compositeOver(Color.Black.copy(alpha = scrimAlpha), frame)
                assertContrast("$nodeName ($posLabel) over $frameName", foreground, scrim, minimum)
            }
        }
    }
}
