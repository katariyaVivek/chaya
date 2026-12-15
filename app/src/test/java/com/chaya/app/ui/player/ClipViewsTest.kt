package com.chaya.app.ui.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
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
}
