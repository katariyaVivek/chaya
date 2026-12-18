package com.chaya.app.browser

import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.chaya.app.ui.components.ScrollBars
import com.chaya.app.ui.components.trackScrollBars
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class PageScrollTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun `moving the viewport during one slow drag cannot reverse the slide`() {
        val moves = mutableListOf<Float>()
        val bars = ScrollBars(12f)
        lateinit var shown: State<Float>
        rule.setContent {
            shown = bars.visibleFraction()
            Box(
                Modifier.fillMaxSize().trackScrollBars(bars) { true }
                    .pageViewport(PaddingValues(top = 64.dp, bottom = 86.dp), shown)
            ) {
                AndroidView(
                    factory = { context ->
                        PageHost(context).apply {
                            addView(object : View(context) {
                                override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                                    if (event.actionMasked == MotionEvent.ACTION_MOVE) moves.add(event.y)
                                    return true
                                }
                            })
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
        rule.mainClock.autoAdvance = false
        rule.onRoot().performTouchInput {
            down(center)
            moveBy(Offset(0f, -80f))
        }
        assertTrue("Gesture missed: $moves", bars.hidden)
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(112)
        assertTrue("Controls vanished too early: ${shown.value}", shown.value in 0.65f..0.99f)
        repeat(6) {
            rule.onRoot().performTouchInput { moveBy(Offset(0f, -2f)) }
            rule.mainClock.advanceTimeBy(64)
            assertTrue(bars.hidden)
        }
        assertEquals(0f, shown.value)
        rule.onRoot().performTouchInput {
            moveBy(Offset(0f, 12f))
            up()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(80)
        assertTrue(shown.value > 0f)
        rule.mainClock.advanceTimeBy(300)
        assertEquals(1f, shown.value)
        assertEquals(8, moves.size)
        for ((before, after) in moves.dropLast(1).zipWithNext()) {
            assertEquals("Page received a backwards drag: $moves", -2f, after - before, 0.01f)
        }
    }
}
