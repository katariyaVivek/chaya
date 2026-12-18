package com.chaya.app.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import com.chaya.app.browser.pageScrolled
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollBarsTest {
    private val bars = ScrollBars(12f)

    @Test
    fun `a reversal shows both bars immediately and resets the distance to hide`() {
        bars.scroll(10f)
        assertFalse(bars.hidden)
        bars.scroll(2f)
        assertTrue(bars.hidden)
        bars.scroll(-1f)
        assertFalse(bars.hidden)
        bars.scroll(1f)
        assertFalse(bars.hidden)
    }

    @Test
    fun `horizontal filters and pushing past the end do not hide the bars`() {
        val consumed = bars.onPostScroll(Offset(100f, 0f), Offset(0f, -30f), NestedScrollSource.UserInput)
        assertEquals(Offset.Zero, consumed)
        assertFalse(bars.hidden)
    }

    @Test
    fun `a fling hides the bars and pulling at the top reveals them even on a short list`() {
        bars.onPostScroll(Offset(0f, -15f), Offset.Zero, NestedScrollSource.SideEffect)
        assertTrue(bars.hidden)
        bars.onPostScroll(Offset.Zero, Offset(0f, 1f), NestedScrollSource.UserInput)
        assertFalse(bars.hidden)
    }

    @Test
    fun `expanding at the end does not undo a hide but a one pixel reversal does`() {
        bars.pageScrolled(300, 240, atEnd = true)
        bars.pageScrolled(200, 300, atEnd = true)
        assertTrue(bars.hidden)
        bars.pageScrolled(199, 200, atEnd = false)
        assertFalse(bars.hidden)
    }

    @Test
    fun `a page that now fits the screen cannot strand the controls offscreen`() {
        bars.pageScrolled(50, 0, atEnd = true)
        bars.pageScrolled(0, 50, atEnd = true)
        assertFalse(bars.hidden)
    }
}
