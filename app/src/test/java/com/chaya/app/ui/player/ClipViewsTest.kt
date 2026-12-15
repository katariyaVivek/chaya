package com.chaya.app.ui.player

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Density
import com.chaya.app.subtitles.Clip
import com.chaya.app.subtitles.Clips
import com.chaya.app.subtitles.SubtitleLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClipViewsTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a long press starts choosing lines, and a tap then chooses up to that line instead of playing`() {
        val events = mutableListOf<String>()
        val lines = listOf(SubtitleLine(1_000, 2_000, "One."), SubtitleLine(5_000, 6_000, "Two."), SubtitleLine(8_000, 9_000, "Three."))
        var chosen by mutableStateOf<IntRange?>(null)
        composeRule.setContent {
            Transcript(
                lines, language = "en", current = null,
                onSeek = { events += "seek $it" },
                onFix = { events += "fix $it" },
                chosen = chosen,
                onChoose = { events += "choose $it"; chosen = (chosen?.first ?: it)..it },
            )
        }
        composeRule.onNodeWithText("Two.").performClick()
        composeRule.onNodeWithText("One.").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Three.").performClick()
        assertEquals(listOf("seek 5000", "choose 0", "choose 2"), events)
    }

    @Test
    fun `the chosen lines' bar says how many and their span, and makes a clip`() {
        val events = mutableListOf<String>()
        composeRule.setContent {
            ChosenBar(count = 3, start = 12_000, end = 31_000, onClip = { events += "clip" }, onFix = null, onCancel = { events += "cancel" })
        }
        composeRule.onNodeWithText("3 lines").assertExists()
        composeRule.onNodeWithText("0:12–0:31 · 19 s").assertExists()
        composeRule.onNodeWithText("Clip").performClick()
        assertEquals(listOf("clip"), events)
    }

    @Test
    fun `the clips are listed with their spans, and one opens`() {
        val opened = mutableListOf<Clip>()
        val clip = Clip(1, "The turn", 60_000, 64_500)
        composeRule.setContent { ClipsSheet(listOf(clip), onOpen = { opened += it }, onDismiss = {}) }
        composeRule.onNodeWithText("1:00–1:04 · 4.5 s").assertExists()
        composeRule.onNodeWithText("The turn").performClick()
        assertEquals(listOf(clip), opened)
    }

    @Test
    fun `ClipTimeline exposes stateDescription and custom accessibility actions that trim via Clips moveEdge and seek`() {
        var edited by mutableStateOf(Clip(1, "Key moment", 10_000L, 20_000L))
        val seeks = mutableListOf<Long>()
        val durationMs = 60_000L
        val edges = listOf(10_000L, 20_000L)

        composeRule.setContent {
            ClipTimeline(
                window = Clips.window(edited, durationMs),
                clip = edited,
                atMsProvider = { 12_000L },
                peaks = null,
                frames = emptyList(),
                onEdge = { start, ms -> edited = Clips.moveEdge(edited, start, ms, edges, durationMs) },
                onSeek = { seeks += it },
            )
        }

        fun invokeAction(label: String) {
            val actions = composeRule.onNodeWithContentDescription("Clip timeline")
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
            val action = actions.firstOrNull { it.label == label }
            assertTrue("Missing custom action '$label' in ${actions.map { it.label }}", action != null)
            composeRule.runOnIdle { assertTrue(action!!.action()) }
            composeRule.waitForIdle()
        }

        composeRule.onNodeWithContentDescription("Clip timeline")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, clipFacts(10_000L, 20_000L)))

        invokeAction("Move start earlier")
        assertEquals(8_000L, edited.start)
        assertEquals(20_000L, edited.end)

        invokeAction("Move start later")
        assertEquals(10_000L, edited.start)

        invokeAction("Move end later")
        assertEquals(22_000L, edited.end)

        invokeAction("Move end earlier")
        assertEquals(20_000L, edited.end)

        invokeAction("Seek to clip start")
        assertEquals(listOf(10_000L), seeks)
    }

    @Test
    fun `a trim from an accessibility action saves the clip at once`() {
        val clip = Clip(1, "Key moment", 10_000L, 20_000L)
        val saved = mutableListOf<Clip>()
        composeRule.setContent {
            ClipEditor(
                clip = clip,
                durationMs = 60_000L,
                atMs = 12_000L,
                edges = emptyList<Long>() to emptyList(),
                videoId = 1,
                file = null,
                onPlay = {},
                onSeek = {},
                onChange = { saved += it },
                onDelete = {},
                onDismiss = {},
            )
        }
        val action = composeRule.onNodeWithContentDescription("Clip timeline")
            .fetchSemanticsNode()
            .config[SemanticsActions.CustomActions]
            .first { it.label == "Move end later" }
        composeRule.runOnIdle { assertTrue(action.action()) }
        composeRule.waitForIdle()

        // Saved without the sheet being closed, and without waiting for anything else to flush it
        assertEquals(1, saved.size)
        assertTrue(saved.single().end > clip.end)
        assertEquals(clip.start, saved.single().start)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w800dp-h360dp-land")
    fun `in landscape at large font scale, the clip editor scrolls to Save clip`() {
        val exported = mutableListOf<Pair<ExportKind, Int?>>()
        val clip = Clip(1, "The key takeaway", 12_000, 31_000)
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                ClipEditor(
                    clip = clip,
                    durationMs = 120_000,
                    atMs = 20_000,
                    edges = emptyList<Long>() to emptyList(),
                    videoId = 1,
                    file = null,
                    onPlay = {},
                    onSeek = {},
                    onChange = {},
                    onDelete = {},
                    onDismiss = {},
                    extra = { _, _ ->
                        ExportPanel(
                            hasSubtitles = true,
                            state = Exporting.Idle,
                            onExport = { kind, size, _ -> exported += kind to size },
                            onStop = {},
                            onShare = { _, _ -> },
                            onSave = { _, _ -> },
                        )
                    },
                )
            }
        }
        composeRule.onNodeWithText("Save clip").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("10 MB").performScrollTo().performClick()
        composeRule.onNodeWithText("Save clip").performClick()
        assertEquals(listOf(ExportKind.WITH_SUBTITLES to 10), exported)
    }

    @Test
    fun `dragging a clip timeline handle horizontally moves its edge`() {
        val moved = mutableListOf<Pair<Boolean, Long>>()
        val clip = Clip(1, "The key takeaway", 20_000, 80_000)
        composeRule.setContent {
            ClipTimeline(
                window = 0L..100_000L,
                clip = clip,
                atMs = 50_000L,
                peaks = null,
                frames = emptyList(),
                onEdge = { start, ms -> moved += start to ms },
                onSeek = {},
            )
        }
        composeRule.onNodeWithContentDescription("Clip timeline").performTouchInput {
            swipe(
                start = Offset(centerX, bottom - 4f),
                end = Offset(centerX, top + 4f),
            )
        }
        assertTrue(moved.isEmpty())
        composeRule.onNodeWithContentDescription("Clip timeline").performTouchInput {
            swipe(
                start = Offset(width * 0.2f, centerY),
                end = Offset(width * 0.35f, centerY),
            )
        }
        assertTrue(moved.isNotEmpty())
        assertTrue(moved.all { it.first })
        assertTrue(moved.last().second > 20_000L)
    }
}
