package com.chaya.app.ui.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies TalkBack semantics actions on [VideoGestureOverlay] across player layouts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VideoGestureOverlayTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun overlayNode() = composeRule.onNodeWithContentDescription(
        "Video. Double tap a side to skip 10 seconds; hold to play at 2×",
    )

    private fun invokeCustomAction(label: String) {
        val actions = overlayNode().fetchSemanticsNode().config[SemanticsActions.CustomActions]
        val action = actions.firstOrNull { it.label == label }
        assertTrue("Missing custom action '$label' in ${actions.map { it.label }}", action != null)
        composeRule.runOnIdle { assertTrue(action!!.action()) }
        composeRule.waitForIdle()
    }

    private fun assertFullScreenControlsToggle(layout: PlayerLayout) {
        var controlsShown by mutableStateOf(false)
        var touched by mutableLongStateOf(0L)
        var clock = 100L

        composeRule.setContent {
            VideoGestureOverlay(
                layout = layout,
                controlsShown = controlsShown,
                onTap = {
                    if (layout.fullScreen) controlsShown = !controlsShown
                    touched = ++clock
                },
                onDoubleTap = {},
                onSkipBack = {},
                onSkipForward = {},
                onHoldChange = {},
            )
        }

        val showAction = overlayNode().fetchSemanticsNode().config[SemanticsActions.OnClick]
        assertEquals("Show controls", showAction.label)

        overlayNode().performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        assertTrue(controlsShown)
        assertEquals(101L, touched)

        val hideAction = overlayNode().fetchSemanticsNode().config[SemanticsActions.OnClick]
        assertEquals("Hide controls", hideAction.label)

        overlayNode().performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        assertFalse(controlsShown)
        assertEquals(102L, touched)
    }

    @Test
    fun `ACROSS layout exposes semantics click to show and hide controls and updates touched`() {
        assertFullScreenControlsToggle(PlayerLayout.ACROSS)
    }

    @Test
    fun `TALL layout exposes semantics click to show and hide controls and updates touched`() {
        assertFullScreenControlsToggle(PlayerLayout.TALL)
    }

    @Test
    fun `UPRIGHT layout omits controls toggle click action while keeping skip custom actions`() {
        var skipsBack = 0
        var skipsForward = 0
        composeRule.setContent {
            VideoGestureOverlay(
                layout = PlayerLayout.UPRIGHT,
                controlsShown = true,
                onTap = {},
                onDoubleTap = {},
                onSkipBack = { skipsBack++ },
                onSkipForward = { skipsForward++ },
                onHoldChange = {},
            )
        }

        assertFalse(SemanticsActions.OnClick in overlayNode().fetchSemanticsNode().config)

        invokeCustomAction("Skip back 10 seconds")
        invokeCustomAction("Skip forward 10 seconds")
        assertEquals(1, skipsBack)
        assertEquals(1, skipsForward)
    }

    @Test
    fun `skip custom actions invoke backward and forward seek callbacks in full screen`() {
        var skipsBack = 0
        var skipsForward = 0
        composeRule.setContent {
            VideoGestureOverlay(
                layout = PlayerLayout.ACROSS,
                controlsShown = false,
                onTap = {},
                onDoubleTap = {},
                onSkipBack = { skipsBack++ },
                onSkipForward = { skipsForward++ },
                onHoldChange = {},
            )
        }

        invokeCustomAction("Skip back 10 seconds")
        invokeCustomAction("Skip forward 10 seconds")
        assertEquals(1, skipsBack)
        assertEquals(1, skipsForward)
    }
}
