package com.chaya.app.ui.player

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.chaya.app.cut.CutEngine
import com.chaya.app.cut.CutPlan
import com.chaya.app.cut.CutSegment
import com.chaya.app.subtitles.Chapter
import com.chaya.app.subtitles.SubtitleLine
import com.chaya.app.ui.theme.ChayaTheme
import com.chaya.app.ui.theme.NightGround
import java.io.File
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
class CutViewsTest {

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

    private fun sampleTranscript(): Pair<List<SubtitleLine>, Long> {
        val lines = mutableListOf<SubtitleLine>()
        var t = 0L
        for (p in 0 until 20) {
            for (l in 0 until 6) {
                lines += SubtitleLine(t, t + 4_500L, "Section $p sentence $l discusses topic_${p}_${l} clearly.")
                t += 5_000L
            }
            t += 2_500L
        }
        return lines to lines.last().end
    }

    @Test
    fun `I have pill appears only when subtitles exist and opens CutSheet`() {
        var hasSubtitles by mutableStateOf(false)
        var opened by mutableStateOf(false)

        composeRule.setContent {
            ChayaTheme(darkTheme = true) {
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (hasSubtitles) {
                        CutButton(activePlan = null, onClick = { opened = true })
                    }
                }
            }
        }

        composeRule.onNodeWithText("I have…").assertDoesNotExist()

        hasSubtitles = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("I have…").assertIsDisplayed().performClick()
        assertTrue("Tapping 'I have…' should open CutSheet", opened)
    }

    @Test
    fun `moving the time dial updates preview plan and seek bar live before Play cut is pressed`() {
        val (lines, durationMs) = sampleTranscript()
        var playCutPressed = false
        var fullVideoPressed = false
        var latestPlan: CutPlan? = null

        composeRule.setContent {
            ChayaTheme(darkTheme = true) {
                var targetMs by remember { mutableLongStateOf(180_000L) }
                val plan = remember(targetMs) {
                    CutEngine.build(lines = lines, videoDurationMs = durationMs, targetDurationMs = targetMs)
                }
                latestPlan = plan
                Column(modifier = Modifier.width(360.dp).background(NightGround)) {
                    Controls(
                        atMsProvider = { 0L },
                        lengthMs = durationMs,
                        marks = emptyList(),
                        spans = emptyList(),
                        playing = false,
                        actions = noopActions,
                        cutPlan = plan,
                    )
                    CutSheet(
                        videoDurationMs = durationMs,
                        targetMs = targetMs,
                        plan = plan,
                        onTargetChange = { targetMs = it },
                        onPlayCut = { playCutPressed = true },
                        onFullVideo = { fullVideoPressed = true },
                        onDismiss = {},
                    )
                }
            }
        }

        val initialPlan = checkNotNull(latestPlan)
        assertTrue(initialPlan.playedDurationMs <= 180_000L)
        assertFalse(playCutPressed)

        // Move the time dial to 360_000 ms (6:00) via semantics action: updates live before Play cut is tapped
        composeRule.onNodeWithContentDescription("Available time")
            .performSemanticsAction(SemanticsActions.SetProgress) { it(360_000f) }
        composeRule.waitForIdle()

        val updatedPlan = checkNotNull(latestPlan)
        assertTrue(
            "Expected live played length to grow after dragging dial: ${updatedPlan.playedDurationMs} vs ${initialPlan.playedDurationMs}",
            updatedPlan.playedDurationMs > initialPlan.playedDurationMs,
        )
        assertFalse("Play cut has not been pressed yet", playCutPressed)

        composeRule.onNodeWithText("Play cut").assertIsDisplayed().performClick()
        assertTrue(playCutPressed)

        composeRule.onNodeWithText("Full video").assertIsDisplayed().performClick()
        assertTrue(fullVideoPressed)
    }

    @Test
    fun `tapping a dimmed skipped segment on SeekBar restores it live without triggering seek`() {
        val lengthMs = 300_000L
        val initialPlan = CutPlan(
            videoDurationMs = lengthMs,
            targetDurationMs = 120_000L,
            segments = listOf(
                CutSegment(0L, 60_000L, 0, 5, 1.0, kept = true),
                CutSegment(60_000L, 240_000L, 6, 20, 0.3, kept = false),
                CutSegment(240_000L, 300_000L, 21, 26, 0.9, kept = true),
            ),
        )
        var currentPlan by mutableStateOf(initialPlan)
        var seekDoneCalled = false
        var seekCancelCalled = false
        val actions = ControlActions(
            onSeeking = {},
            onSeekDone = { seekDoneCalled = true },
            onBack = {},
            onForward = {},
            onPlayPause = {},
            onSubtitles = {},
            onTurn = {},
            onSeekCancel = { seekCancelCalled = true },
        )

        composeRule.setContent {
            ChayaTheme(darkTheme = true) {
                SeekBar(
                    atMsProvider = { 10_000L },
                    lengthMs = lengthMs,
                    marks = emptyList(),
                    actions = actions,
                    cutPlan = currentPlan,
                    onRestoreCutAt = { pos -> currentPlan = currentPlan.restoreAtPosition(pos) },
                    modifier = Modifier.width(300.dp),
                )
            }
        }

        assertEquals(2, currentPlan.keptCount)
        assertEquals(120_000L, currentPlan.playedDurationMs)

        // Tap the middle (50% = 150_000ms), which falls squarely in the dimmed skipped segment [60_000..240_000]
        composeRule.onNodeWithContentDescription("Seek").performTouchInput {
            click(Offset(width * 0.5f, height * 0.5f))
        }
        composeRule.waitForIdle()

        assertEquals(3, currentPlan.keptCount)
        assertEquals(300_000L, currentPlan.playedDurationMs)
        assertFalse("Tap-to-restore should not trigger a seek", seekDoneCalled)
        assertTrue("Tap-to-restore should cancel pending seek preview", seekCancelCalled)
    }

    @Test
    fun `renders player cut controls and sheet cleanly for visual verification`() {
        val (lines, durationMs) = sampleTranscript()
        val plan = CutEngine.build(lines = lines, videoDurationMs = durationMs, targetDurationMs = 180_000L)
        var capturedView: android.view.View? = null

        composeRule.setContent {
            capturedView = LocalView.current
            ChayaTheme(darkTheme = true) {
                Column(
                    modifier = Modifier
                        .width(360.dp)
                        .background(NightGround)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ChapterButton(
                            chapters = listOf(Chapter(0L, 120_000L, "Introduction"), Chapter(120_000L, durationMs, "Architecture")),
                            current = 0,
                            onClick = {},
                        )
                        ClipsButton(count = 2, onClick = {})
                        CutButton(activePlan = plan, onClick = {})
                    }
                    Controls(
                        atMsProvider = { 45_000L },
                        lengthMs = durationMs,
                        marks = emptyList(),
                        spans = emptyList(),
                        playing = true,
                        actions = noopActions,
                        cutPlan = plan,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val view = capturedView
        assertNotNull(view)
        if (view != null && view.width > 0 && view.height > 0) {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val out = File("/tmp/chaya_cut_controls.png")
            FileOutputStream(out).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    @Test
    fun `a cut already playing comes back whole when the player is opened again`() {
        val (lines, durationMs) = sampleTranscript()
        val plan = CutEngine.build(lines = lines, videoDurationMs = durationMs, targetDurationMs = 180_000L)
        val restored = plan.restoreSegment(plan.segments.indexOfFirst { !it.kept })
        val running = PlaybackCommands.timeCutFromBundle(PlaybackCommands.timeCutArgs(restored.toTimeCutSchedule()))!!

        // The passages too, so a tap on a dimmed one puts back that passage and not the whole gap
        assertEquals(restored, running.toCutPlan(lines, emptyList(), durationMs))
    }

    @Test
    fun `a cut whose subtitles changed since still shows exactly what plays`() {
        val (lines, durationMs) = sampleTranscript()
        val schedule = TimeCutSchedule(listOf(CutWindow(1_234L, 50_000L), CutWindow(90_000L, 120_000L)), 180_000L)

        val plan = schedule.toCutPlan(lines, emptyList(), durationMs)

        assertEquals(schedule, plan.toTimeCutSchedule())
        assertEquals(
            listOf(0L to 1_234L, 50_000L to 90_000L, 120_000L to durationMs),
            plan.skippedSegments.map { it.startMs to it.endMs },
        )
    }

    @Test
    fun `renders CutSheet cleanly for visual verification`() {
        val (lines, durationMs) = sampleTranscript()
        val plan = CutEngine.build(lines = lines, videoDurationMs = durationMs, targetDurationMs = 180_000L)
        var capturedView: android.view.View? = null

        composeRule.setContent {
            capturedView = LocalView.current
            ChayaTheme(darkTheme = true) {
                    Column(
                        modifier = Modifier
                            .width(360.dp)
                            .background(NightGround)
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        androidx.compose.material3.Text(
                            text = "I have…",
                            color = com.chaya.app.ui.theme.NightInk,
                            style = androidx.compose.material3.MaterialTheme.typography.titleLarge,
                        )
                        CutSheetBody(
                            videoDurationMs = durationMs,
                            targetMs = 180_000L,
                            plan = plan,
                            onTargetChange = {},
                            onPlayCut = {},
                            onFullVideo = {},
                        )
                    }
            }
        }
        composeRule.waitForIdle()
        val view = capturedView
        assertNotNull(view)
        if (view != null && view.width > 0 && view.height > 0) {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val out = File("/tmp/chaya_cut_sheet.png")
            FileOutputStream(out).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }
}
