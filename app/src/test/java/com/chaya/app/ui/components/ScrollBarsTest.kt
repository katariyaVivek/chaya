package com.chaya.app.ui.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollBarsTest {
    private val bars = ScrollBars(12f)

    @Test
    fun `a steady drag stays hidden through tremors and a small deliberate reversal reveals`() {
        bars.start(100f)
        bars.drag(90f, true)
        assertFalse(bars.hidden)
        bars.drag(88f, true)
        assertTrue(bars.hidden)
        for (y in listOf(89f, 90f, 88f, 60f, 61f, 62f)) {
            bars.drag(y, true)
            assertTrue(bars.hidden)
        }
        bars.drag(63f, true)
        assertFalse(bars.hidden)
        bars.drag(61f, true)
        assertFalse(bars.hidden)
    }

    @Test
    fun `a new touch does not inherit motion from the last swipe`() {
        bars.start(100f)
        bars.drag(90f, true)
        bars.start(20f)
        bars.drag(15f, true)
        assertFalse(bars.hidden)
    }

    @Test
    fun `short pages keep their controls and a newly fitting page can still reveal them`() {
        bars.start(100f)
        bars.drag(60f, false)
        assertFalse(bars.hidden)
        bars.start(100f)
        bars.drag(60f, true)
        assertTrue(bars.hidden)
        bars.start(50f)
        bars.drag(60f, false)
        assertFalse(bars.hidden)
    }
}
