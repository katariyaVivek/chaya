package com.chaya.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phone's own drawing of the two suns moves as `desktop/design/chaya-mark.js` does, whose frames these are. */
class ChayaMarkTest {

    private val frames = checkNotNull(javaClass.getResource("/mark-frames.txt")).readText().lines().filter { it.isNotBlank() }

    @Test
    fun `every frame is the one the mark's own file draws`() {
        val from = MarkMotion.target(MarkState(MarkMode.SAVING, 0.2f), 10.0)
        assertTrue(frames.size > 50)
        frames.forEach { frame ->
            val (mode, p, t, cx, cy) = frame.split('|')
            val pose = MarkMotion.frame(from, MarkState(MarkMode.valueOf(mode.uppercase()), p.toFloat()), t0 = 10.0, d = MarkGeometry.CHANGE, t = t.toDouble())
            assertEquals(frame, cx.toDouble(), MarkGeometry.SUN_X + MarkGeometry.TWIN_DX * pose.k, 0.006)
            assertEquals(frame, cy.toDouble(), MarkGeometry.SUN_Y + MarkGeometry.TWIN_DY * pose.k, 0.006)
            val line = Regex("[ML](-?[\\d.]+),(-?[\\d.]+)").findAll(frame).map { it.groupValues[1].toDouble() to it.groupValues[2].toDouble() }.toList()
            val drawn = MarkMotion.line(pose)
            assertEquals(frame, line.size, drawn.size)
            line.zip(drawn).forEach { (theirs, ours) ->
                assertEquals(frame, theirs.first, ours.first, 0.006)
                assertEquals(frame, theirs.second, ours.second, 0.006)
            }
        }
    }

    @Test
    fun `the twin is always at least partly out from behind the sun`() {
        MarkMode.entries.forEach { mode ->
            (0..10).forEach { step ->
                val pose = MarkMotion.target(MarkState(mode, step / 10f), step * 0.37)
                assertTrue("$mode at $step", pose.k >= MarkGeometry.TUCK)
            }
        }
    }
}
