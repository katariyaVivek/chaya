package com.chaya.app.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How Home's picture is shaded ([HeroShade]): enough ground under the header's words, clear where the picture shows. */
class HeroShadeTest {

    /** The ground's alpha at [y] (0 top, 1 foot), between the stops as the gradient draws it. */
    private fun shadeAt(y: Float): Float {
        val after = HeroShade.indexOfFirst { it.first >= y }
        if (after <= 0) return HeroShade.first().second
        val (a, aAlpha) = HeroShade[after - 1]
        val (b, bAlpha) = HeroShade[after]
        return aAlpha + (bAlpha - aAlpha) * (y - a) / (b - a)
    }

    @Test
    fun `the header's words sit on at least three quarters of the ground, over any picture`() {
        // The header is about 64dp of the picture's 500dp: Chaya and Settings, over the CI walkthrough's colour bars
        (0..13).map { it / 100f }.forEach { y -> assertTrue("only ${shadeAt(y)} of the ground at $y", shadeAt(y) >= 0.75f) }
    }

    @Test
    fun `the middle of the picture is clear, and its foot is the page's own ground`() {
        assertEquals(0f, shadeAt(0.3f), 0.001f)
        assertEquals(1f, shadeAt(0.8f), 0.001f)
        assertEquals(1f, shadeAt(1f), 0.001f)
        assertTrue("stops in order", HeroShade.zipWithNext().all { (a, b) -> a.first < b.first })
    }
}
