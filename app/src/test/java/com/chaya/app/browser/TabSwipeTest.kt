package com.chaya.app.browser

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import com.chaya.app.ui.theme.ChayaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

/** Swiping sideways along the bottom bar moves through the tabs; tapping its buttons still works. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TabSwipeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val steps = mutableListOf<Int>()
    private var taps = 0

    private fun showBar(reducedMotion: Boolean = false) {
        composeRule.setContent {
            ChayaTheme(reducedMotion = reducedMotion) {
                Box(Modifier.size(360.dp, 56.dp).testTag("bar").swipeBetweenTabs { steps += it }) {
                    Box(Modifier.fillMaxSize().testTag("barContent")) {
                        TextButton(onClick = { taps++ }) { Text("Back") }
                    }
                }
            }
        }
    }

    @Test
    fun `finger to the left shows the next tab, to the right the one before`() {
        showBar()
        composeRule.onNodeWithTag("bar").performTouchInput { swipeLeft() }
        composeRule.onNodeWithTag("bar").performTouchInput { swipeRight() }
        composeRule.waitForIdle()

        assertEquals(listOf(1, -1), steps)
    }

    @Test
    fun `a short slide does not switch, and a tap still reaches the button`() {
        showBar()
        composeRule.onNodeWithTag("bar").performTouchInput { swipeLeft(startX = centerX, endX = centerX - 30f) }
        composeRule.onNodeWithText("Back").performClick()
        composeRule.waitForIdle()

        assertEquals(emptyList<Int>(), steps)
        assertEquals(1, taps)
    }

    @Test
    fun `the step follows the direction and the distance`() {
        assertEquals(1, TabSwipe.stepFor(-120f, 100f))
        assertEquals(-1, TabSwipe.stepFor(120f, 100f))
        assertEquals(0, TabSwipe.stepFor(-60f, 100f))
        assertEquals(0, TabSwipe.stepFor(0f, 100f))
    }

    @Test
    fun `reduced motion keeps translationX at zero during drag, end, and cancel while still switching tabs`() {
        composeRule.mainClock.autoAdvance = false
        showBar(reducedMotion = true)
        composeRule.mainClock.advanceTimeByFrame()

        val restLeft = composeRule.onNodeWithTag("barContent").fetchSemanticsNode().boundsInRoot.left

        composeRule.onNodeWithTag("bar").performTouchInput {
            down(center)
            moveBy(Offset(-200f, 0f))
        }
        composeRule.mainClock.advanceTimeByFrame()
        val duringDragLeft = composeRule.onNodeWithTag("barContent").fetchSemanticsNode().boundsInRoot.left
        assertEquals("Expected no horizontal shift during drag under reduced motion", restLeft, duringDragLeft, 0.5f)

        composeRule.onNodeWithTag("bar").performTouchInput { up() }
        composeRule.mainClock.advanceTimeByFrame()
        val afterEndLeft = composeRule.onNodeWithTag("barContent").fetchSemanticsNode().boundsInRoot.left
        assertEquals("Expected no horizontal shift on drag end under reduced motion", restLeft, afterEndLeft, 0.5f)
        assertEquals(listOf(1), steps)

        composeRule.onNodeWithTag("bar").performTouchInput {
            down(center)
            moveBy(Offset(200f, 0f))
        }
        composeRule.mainClock.advanceTimeByFrame()
        val duringCancelDragLeft = composeRule.onNodeWithTag("barContent").fetchSemanticsNode().boundsInRoot.left
        assertEquals("Expected no horizontal shift before cancel under reduced motion", restLeft, duringCancelDragLeft, 0.5f)

        composeRule.onNodeWithTag("bar").performTouchInput { cancel() }
        composeRule.mainClock.advanceTimeByFrame()
        val afterCancelLeft = composeRule.onNodeWithTag("barContent").fetchSemanticsNode().boundsInRoot.left
        assertEquals("Expected no horizontal shift on drag cancel under reduced motion", restLeft, afterCancelLeft, 0.5f)
        assertEquals(listOf(1), steps)
    }

    @Test
    fun `when reduced motion is off, drag end returns with ChayaMotion springSmooth without overshoot`() {
        assertSpringSmoothReturn(cancel = false)
    }

    @Test
    fun `when reduced motion is off, drag cancel returns with ChayaMotion springSmooth without overshoot`() {
        assertSpringSmoothReturn(cancel = true)
    }

    private fun assertSpringSmoothReturn(cancel: Boolean) {
        composeRule.mainClock.autoAdvance = false
        showBar(reducedMotion = false)
        composeRule.mainClock.advanceTimeByFrame()

        val restLeft = composeRule.onNodeWithTag("barContent").fetchSemanticsNode().boundsInRoot.left

        composeRule.onNodeWithTag("bar").performTouchInput {
            down(center)
            moveBy(Offset(-200f, 0f))
        }
        composeRule.mainClock.advanceTimeByFrame()
        val draggedOffset = composeRule.onNodeWithTag("barContent").fetchSemanticsNode().boundsInRoot.left - restLeft
        assertTrue("Expected bar to follow finger left (offset=$draggedOffset)", draggedOffset < -30f)

        composeRule.onNodeWithTag("bar").performTouchInput {
            if (cancel) cancel() else up()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(80L)
        val midOffset = composeRule.onNodeWithTag("barContent").fetchSemanticsNode().boundsInRoot.left - restLeft
        val remainingRatio = midOffset / draggedOffset
        // ChayaMotion.springSmooth() (stiffness 400) retains ~52% at 80ms vs ~18% for Compose's default spring (1500).
        assertTrue(
            "Expected ChayaMotion.springSmooth() decay at 80ms (ratio=$remainingRatio, mid=$midOffset, start=$draggedOffset)",
            remainingRatio in 0.35f..0.75f,
        )

        for (stepMs in listOf(80L, 120L, 200L, 400L)) {
            composeRule.mainClock.advanceTimeBy(stepMs)
            val currentOffset = composeRule.onNodeWithTag("barContent").fetchSemanticsNode().boundsInRoot.left - restLeft
            assertTrue("Expected no overshoot past 0f (offset=$currentOffset)", currentOffset <= 0.5f)
        }

        val settledOffset = composeRule.onNodeWithTag("barContent").fetchSemanticsNode().boundsInRoot.left - restLeft
        assertTrue("Expected bar to settle at 0f (offset=$settledOffset)", abs(settledOffset) < 0.5f)
        assertEquals(if (cancel) emptyList() else listOf(1), steps)
    }
}
