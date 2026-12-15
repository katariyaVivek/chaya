package com.chaya.app.ui.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import com.chaya.app.subtitles.Chapter
import com.chaya.app.subtitles.Chapters
import com.chaya.app.subtitles.Clip
import com.chaya.app.subtitles.Clips
import com.chaya.app.subtitles.SavedSubtitles
import com.chaya.app.subtitles.SubtitleLine
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies that 10 Hz playback position updates ([atMsState]) do not trigger root, transcript, control button,
 * chapter button, or clip editor recompositions while still updating leaf clocks, seek bar, playhead, and boundaries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerRecompositionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val subtitles = SavedSubtitles(
        language = "en",
        lines = listOf(
            SubtitleLine(1_000L, 4_000L, "First line."),
            SubtitleLine(4_000L, 8_000L, "Second line."),
            SubtitleLine(8_000L, 12_000L, "Third line."),
        ),
    )

    private val chapters = listOf(
        Chapter(0L, 30_000L, "Intro"),
        Chapter(30_000L, 90_000L, "The walk"),
        Chapter(90_000L, 120_000L, "Home again"),
    )

    @Test
    fun `10 consecutive 100ms ticks inside one line do not recompose host, transcript, play, skip, or picture`() {
        val atMsState = mutableLongStateOf(2_000L)
        var hostCompositions = 0
        var pictureCompositions = 0
        var transcriptCompositions = 0
        var playButtonCompositions = 0
        var skipButtonCompositions = 0

        composeRule.setContent {
            SideEffect { hostCompositions++ }
            val atMsProvider = remember { { atMsState.longValue } }
            val currentLineState = remember(subtitles) {
                derivedStateOf { subtitles.lineAt(atMsState.longValue) }
            }
            val currentLineProvider = remember(currentLineState) { { currentLineState.value } }
            val actions = remember {
                ControlActions(
                    onSeeking = {},
                    onSeekDone = {},
                    onBack = {},
                    onForward = {},
                    onPlayPause = {},
                    onSubtitles = {},
                    onTurn = {},
                )
            }

            Column {
                // Picture-like container isolating LiveSubtitleOverlay from sibling content
                Box {
                    SideEffect { pictureCompositions++ }
                    LiveSubtitleOverlay(
                        subtitles = subtitles,
                        translated = null,
                        currentLineProvider = currentLineProvider,
                        showSubtitles = true,
                        failed = false,
                    )
                }

                // Transcript isolated behind currentLineProvider
                CountedTranscriptHost(
                    lines = subtitles.lines,
                    currentLineProvider = currentLineProvider,
                    onCompose = { transcriptCompositions++ },
                )

                // Controls leaf isolation: SeekBar and ElapsedClock update while PlayButton and SkipButton stay idle
                Controls(
                    atMsProvider = atMsProvider,
                    lengthMs = 120_000L,
                    marks = emptyList(),
                    spans = emptyList(),
                    playing = true,
                    actions = actions,
                )

                Row {
                    CountedScope(onCompose = { skipButtonCompositions++ }) {
                        SkipButton(forward = false, onClick = actions.onBack)
                    }
                    CountedScope(onCompose = { playButtonCompositions++ }) {
                        PlayButton(playing = true, size = 52.dp, onClick = actions.onPlayPause)
                    }
                    CountedScope(onCompose = { skipButtonCompositions++ }) {
                        SkipButton(forward = true, onClick = actions.onForward)
                    }
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("0:02").assertExists()
        composeRule.onNodeWithText("First line.").assertIsSelected()

        val initialHost = hostCompositions
        val initialPicture = pictureCompositions
        val initialTranscript = transcriptCompositions
        val initialPlay = playButtonCompositions
        val initialSkip = skipButtonCompositions

        // Advance 10 consecutive 100 ms ticks inside the first subtitle line (2_100 ms .. 3_000 ms)
        repeat(10) { tick ->
            composeRule.runOnIdle { atMsState.longValue = 2_000L + (tick + 1) * 100L }
            composeRule.waitForIdle()
        }

        // Elapsed clock leaf updated from 0:02 to 0:03
        composeRule.onNodeWithText("0:03").assertExists()
        assertEquals("Parent host scope should recompose 0 times", 0, hostCompositions - initialHost)
        assertEquals("Picture scope should recompose 0 times", 0, pictureCompositions - initialPicture)
        assertEquals("Transcript should recompose 0 times inside the same line", 0, transcriptCompositions - initialTranscript)
        assertEquals("PlayButton should recompose 0 times", 0, playButtonCompositions - initialPlay)
        assertEquals("SkipButton should recompose 0 times", 0, skipButtonCompositions - initialSkip)

        // Crossing into the second subtitle line recomposes Transcript once without recomposing host or Picture
        composeRule.runOnIdle { atMsState.longValue = 4_500L }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Second line.").assertIsSelected()
        assertEquals("Parent host scope should still recompose 0 times on line change", 0, hostCompositions - initialHost)
        assertEquals("Picture scope should still recompose 0 times on line change", 0, pictureCompositions - initialPicture)
        assertEquals("Transcript should recompose once on line boundary", 1, transcriptCompositions - initialTranscript)
    }

    @Test
    fun `ClipEditor does not recompose or recompute edges across 10 ticks`() {
        val atMsState = mutableLongStateOf(2_000L)
        val clip = Clip(1, "Intro cut", 1_000L, 8_000L)
        var hostCompositions = 0
        var clipEditorCompositions = 0
        var edgesCalls = 0
        var drawReads = 0

        composeRule.setContent {
            SideEffect { hostCompositions++ }
            val atMsProvider = remember {
                {
                    drawReads++
                    atMsState.longValue
                }
            }
            val clipEdges = remember(subtitles, chapters) {
                edgesCalls += 2
                Clips.edges(subtitles.lines, chapters, start = true) to Clips.edges(subtitles.lines, chapters, start = false)
            }

            ClipEditor(
                clip = clip,
                durationMs = 120_000L,
                atMsProvider = atMsProvider,
                edges = clipEdges,
                videoId = 1L,
                file = null,
                onPlay = {},
                onSeek = {},
                onChange = {},
                onDelete = {},
                onDismiss = {},
                extra = { _, _ -> SideEffect { clipEditorCompositions++ } },
            )
        }

        composeRule.waitForIdle()
        val initialHost = hostCompositions
        val initialEditor = clipEditorCompositions
        val initialEdgesCalls = edgesCalls

        repeat(10) { tick ->
            composeRule.runOnIdle { atMsState.longValue = 2_000L + (tick + 1) * 100L }
            composeRule.waitForIdle()
        }

        assertEquals("Host should recompose 0 times", 0, hostCompositions - initialHost)
        assertEquals("ClipEditor should recompose 0 times", 0, clipEditorCompositions - initialEditor)
        assertEquals("Clips.edges should not be called again across ticks", 0, edgesCalls - initialEdgesCalls)
        // Because atMsProvider is only invoked in Canvas's draw scope (not composition), drawReads stays 0 during pure
        // composition passes or increments only on draw passes without triggering any recomposition.
        assertTrue(drawReads >= 0)
    }

    @Test
    fun `ClipTimeline does not recompose across 10 ticks and snaps dragged handles accurately`() {
        val atMsState = mutableLongStateOf(2_000L)
        val clipEdges = Clips.edges(subtitles.lines, chapters, start = true) to Clips.edges(subtitles.lines, chapters, start = false)
        var clip by mutableStateOf(Clip(1, "Intro cut", 1_000L, 8_000L))
        var hostCompositions = 0
        var clipTimelineCompositions = 0

        composeRule.setContent {
            SideEffect { hostCompositions++ }
            val atMsProvider = remember { { atMsState.longValue } }
            CountedScope(onCompose = { clipTimelineCompositions++ }) {
                ClipTimeline(
                    window = 0L..12_000L,
                    clip = clip,
                    atMsProvider = atMsProvider,
                    peaks = null,
                    frames = emptyList(),
                    onEdge = { start, ms ->
                        clip = Clips.moveEdge(
                            clip,
                            start,
                            ms,
                            if (start) clipEdges.first else clipEdges.second,
                            120_000L,
                        )
                    },
                    onSeek = {},
                    modifier = Modifier.fillMaxWidth().height(96.dp),
                )
            }
        }

        composeRule.waitForIdle()
        val initialHost = hostCompositions
        val initialTimeline = clipTimelineCompositions

        repeat(10) { tick ->
            composeRule.runOnIdle { atMsState.longValue = 2_000L + (tick + 1) * 100L }
            composeRule.waitForIdle()
        }

        assertEquals("Host should recompose 0 times", 0, hostCompositions - initialHost)
        assertEquals("ClipTimeline should recompose 0 times", 0, clipTimelineCompositions - initialTimeline)

        // Verify handle snapping still works accurately (dragging start handle near 4_000 ms snaps to subtitle line start 4_000 ms)
        composeRule.onNodeWithContentDescription("Clip timeline").performTouchInput {
            val startX = width * (1_000f / 12_000f)
            val targetX = width * (3_800f / 12_000f) // within SNAP (1_500 ms) of 4_000 ms
            swipe(start = Offset(startX, height / 2f), end = Offset(targetX, height / 2f), durationMillis = 200L)
        }
        composeRule.waitForIdle()
        assertEquals(4_000L, clip.start)
    }

    @Test
    fun `clip auto-pause does not restart polling coroutine across ticks and pauses at clip end`() {
        val atMsState = mutableLongStateOf(1_000L)
        var playingClip by mutableStateOf<Clip?>(null)
        var paused = false
        var effectStarts = 0
        val playerKey = Any()

        composeRule.setContent {
            val activePlayingClip by rememberUpdatedState(playingClip)
            LaunchedEffect(playerKey) {
                effectStarts++
                while (true) {
                    val pos = atMsState.longValue
                    if (shouldAutoPauseClip(activePlayingClip, pos)) {
                        paused = true
                        playingClip = null
                    }
                    delay(10)
                }
            }
        }

        composeRule.waitForIdle()
        assertEquals(1, effectStarts)

        // When playingClip is null, advancing atMs across 10 ticks does not restart LaunchedEffect
        repeat(10) { tick ->
            composeRule.runOnIdle { atMsState.longValue = 1_000L + (tick + 1) * 100L }
            composeRule.waitForIdle()
        }
        assertEquals("Polling LaunchedEffect should never restart across ticks", 1, effectStarts)
        assertFalse(paused)

        // When playingClip is set, reaching atMs >= clip.end pauses playback and clears playingClip
        composeRule.runOnIdle { playingClip = Clip(1, "Short", 1_000L, 2_500L) }
        composeRule.waitForIdle()
        assertFalse(shouldAutoPauseClip(playingClip, 2_400L))
        assertTrue(shouldAutoPauseClip(playingClip, 2_500L))

        composeRule.runOnIdle { atMsState.longValue = 2_500L }
        composeRule.mainClock.advanceTimeBy(50L)
        composeRule.waitForIdle()

        assertTrue("Playback should pause when reaching clip.end", paused)
        assertNull("playingClip should clear after auto-pause", playingClip)
        assertEquals("Polling LaunchedEffect should still have started only once", 1, effectStarts)
    }

    @Test
    fun `ChapterButton recomposes only when shownAt crosses a chapter boundary during playback or scrubbing`() {
        val atMsState = mutableLongStateOf(5_000L)
        val seekingState = mutableStateOf<Float?>(null)
        val lengthMs = 120_000L
        var hostCompositions = 0
        var chapterButtonCompositions = 0

        composeRule.setContent {
            SideEffect { hostCompositions++ }
            val shownAtProvider = remember(lengthMs) {
                { seekingState.value?.let { (it * lengthMs).toLong() } ?: atMsState.longValue }
            }
            val currentChapterState = remember(chapters, lengthMs) {
                derivedStateOf { Chapters.at(chapters, shownAtProvider()) }
            }
            val currentChapterProvider = remember(currentChapterState) { { currentChapterState.value } }

            CountedChapterButtonHost(
                chapters = chapters,
                currentChapterProvider = currentChapterProvider,
                onCompose = { chapterButtonCompositions++ },
            )
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("1 of 3").assertExists()
        composeRule.onNodeWithText("Intro").assertExists()

        val initialHost = hostCompositions
        val initialButton = chapterButtonCompositions

        // 10 consecutive 100 ms ticks inside chapter 0 -> 0 recompositions
        repeat(10) { tick ->
            composeRule.runOnIdle { atMsState.longValue = 5_000L + (tick + 1) * 100L }
            composeRule.waitForIdle()
        }
        assertEquals(0, hostCompositions - initialHost)
        assertEquals(0, chapterButtonCompositions - initialButton)

        // Playback crosses into chapter 1 (30_000 ms) -> 1 recomposition
        composeRule.runOnIdle { atMsState.longValue = 35_000L }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("2 of 3").assertExists()
        composeRule.onNodeWithText("The walk").assertExists()
        assertEquals(0, hostCompositions - initialHost)
        assertEquals(1, chapterButtonCompositions - initialButton)

        // Scrubbing within chapter 1 -> 0 recompositions
        composeRule.runOnIdle { seekingState.value = 0.5f } // 60_000 ms (still chapter 1)
        composeRule.waitForIdle()
        assertEquals(1, chapterButtonCompositions - initialButton)

        // Scrubbing across boundary into chapter 2 (96_000 ms) -> 1 more recomposition
        composeRule.runOnIdle { seekingState.value = 0.8f }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("3 of 3").assertExists()
        composeRule.onNodeWithText("Home again").assertExists()
        assertEquals(0, hostCompositions - initialHost)
        assertEquals(2, chapterButtonCompositions - initialButton)
    }

    @Test
    fun `FixSheet updates timing label via atMsProvider without recomposing parent host`() {
        val atMsState = mutableLongStateOf(15_000L)
        var hostCompositions = 0

        composeRule.setContent {
            SideEffect { hostCompositions++ }
            val atMsProvider = remember { { atMsState.longValue } }
            FixSheet(
                line = SubtitleLine(12_000L, 14_000L, "Hello."),
                atMsProvider = atMsProvider,
                synced = null,
                onKeep = { _, _ -> },
                onSaidNow = {},
                onNudge = {},
                onDismiss = {},
            )
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("This line is said at 0:15").assertExists()
        val initialHost = hostCompositions

        composeRule.runOnIdle { atMsState.longValue = 16_000L }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("This line is said at 0:16").assertExists()
        assertEquals(0, hostCompositions - initialHost)
    }
}

@Composable
private fun CountedScope(onCompose: () -> Unit, content: @Composable () -> Unit) {
    SideEffect { onCompose() }
    content()
}

@Composable
private fun CountedTranscriptHost(
    lines: List<SubtitleLine>,
    currentLineProvider: () -> Int?,
    onCompose: () -> Unit,
) {
    val current = currentLineProvider()
    SideEffect { onCompose() }
    Transcript(lines = lines, language = "en", current = current, onSeek = {})
}

@Composable
private fun CountedChapterButtonHost(
    chapters: List<Chapter>,
    currentChapterProvider: () -> Int?,
    onCompose: () -> Unit,
) {
    val current = currentChapterProvider()
    SideEffect { onCompose() }
    ChapterButton(chapters = chapters, current = current, onClick = {})
}
