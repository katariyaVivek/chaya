package com.chaya.app.home

import org.junit.Assert.assertEquals
import org.junit.Test

/** The shape Home shows the newest video's picture at: its own, from 16:9 to square. */
class HeroShapeTest {
    @Test
    fun `a wide video keeps 16 to 9, however wide it is`() {
        assertEquals(16f / 9f, heroShape(1920, 1080), 0.001f)
        assertEquals(16f / 9f, heroShape(2560, 1080), 0.001f)
    }

    @Test
    fun `a video between the two is shown whole, and a Reel as a square of its middle`() {
        assertEquals(4f / 3f, heroShape(640, 480), 0.001f)
        assertEquals(1f, heroShape(1080, 1920), 0.001f)
    }

    @Test
    fun `a picture without a size takes the usual shape`() = assertEquals(16f / 9f, heroShape(0, 0), 0.001f)
}
