package com.chaya.app.ui.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.chaya.app.subtitles.SubtitleLine
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
class PlayerTouchTargetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val noopActions = ControlActions(
        onSeeking = {},
        onSeekDone = {},
        onBack = {},
        onForward = {},
        onPlayPause = {},
        onSubtitles = {},
        onTurn = {},
    )

    @Test
    @Config(sdk = [35], qualifiers = "w640dp-h360dp")
    fun `SeekSlider, landscape PlayButton, and RoundButton measure at least 48dp`() {
        composeRule.setContent {
            ChayaTheme {
                SlimControls(
                    atMsProvider = { 10_000L },
                    lengthMs = 60_000,
                    marks = emptyList(),
                    spans = emptyList(),
                    playing = false,
                    subtitles = true,
                    actions = noopActions,
                    stacked = false,
                )
            }
        }
        composeRule.onNodeWithContentDescription("Seek")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithContentDescription("Play")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithContentDescription("Exit full screen")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `RoundButton directly measures at least 48dp`() {
        composeRule.setContent {
            ChayaTheme {
                RoundButton(onClick = {}, label = "Full screen") {
                    Icon(ChayaIcons.Fullscreen, contentDescription = null)
                }
            }
        }
        composeRule.onNodeWithContentDescription("Full screen")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `full-screen chapter title measures at least 48dp and opens chapters`() {
        var opened = false
        composeRule.setContent {
            ChayaTheme {
                FullScreenTopBar(
                    title = "Sample Video",
                    chapterTitle = { "Intro" },
                    canShare = true,
                    onClose = {},
                    onChapters = { opened = true },
                    onShare = {},
                    onSettings = {},
                )
            }
        }
        composeRule.onNodeWithText("Intro")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        assertTrue("Chapter title click should invoke onChapters", opened)
    }

    @Test
    fun `Transcript delete and line edit buttons measure at least 48dp`() {
        val lines = listOf(SubtitleLine(1_000, 2_500, "Hello there."))
        composeRule.setContent {
            ChayaTheme {
                Transcript(
                    lines = lines,
                    language = "en",
                    current = 0,
                    onSeek = {},
                    onFix = {},
                    onDelete = {},
                )
            }
        }
        composeRule.onNodeWithContentDescription("Delete these subtitles")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithContentDescription("Put the line at 0:01 right")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `seven upright PlayerScreen top-bar buttons fit 360dp width without clipping or overlap`() {
        val labels = listOf(
            "Close player",
            "Highlights",
            "Translate",
            "Hide subtitles",
            "Share",
            "Playback",
            "Full screen",
        )
        composeRule.setContent {
            ChayaTheme {
                Box(modifier = Modifier.width(360.dp)) {
                    UprightTopBar(
                        hasSubtitles = true,
                        subtitlesShown = true,
                        canShare = true,
                        onClose = {},
                        onHighlights = {},
                        onTranslate = {},
                        onSubtitles = {},
                        onShare = {},
                        onSettings = {},
                        onTurn = {},
                    )
                }
            }
        }

        val bounds = labels.map { label ->
            val node = composeRule.onNodeWithContentDescription(label)
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
            node.getUnclippedBoundsInRoot()
        }

        assertTrue("First button clipped on left: ${bounds.first()}", bounds.first().left >= 0.dp)
        assertTrue("Last button clipped past 360dp: ${bounds.last()}", bounds.last().right <= 360.dp + 0.5.dp)
        bounds.zipWithNext().forEachIndexed { idx, (a, b) ->
            assertTrue("Buttons $idx and ${idx + 1} overlap: $a vs $b", a.right <= b.left + 0.5.dp)
        }
    }

    @Test
    fun `CutButton measures at least 48dp`() {
        composeRule.setContent {
            ChayaTheme(darkTheme = true) {
                Box(modifier = Modifier.width(360.dp)) {
                    CutButton(activePlan = null, onClick = {})
                }
            }
        }
        composeRule.onNodeWithText("Short version")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `FullScreenTopBar Short version button measures at least 48dp`() {
        composeRule.setContent {
            ChayaTheme(darkTheme = true) {
                FullScreenTopBar(
                    title = "Sample Talk",
                    chapterTitle = { "Intro" },
                    canShare = true,
                    offersCut = true,
                    hasActiveCut = true,
                    onCut = {},
                    onClose = {},
                    onChapters = {},
                    onShare = {},
                    onSettings = {},
                )
            }
        }
        composeRule.onNodeWithContentDescription("Short version")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }
}
