package com.chaya.app

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharedLinksTest {

    @After
    fun tearDown() {
        SharedLinks.pending.value?.let(SharedLinks::consume)
    }

    @Test
    fun `offer stores non-blank text and ignores blank text`() {
        assertNull(SharedLinks.pending.value)

        SharedLinks.offer("")
        SharedLinks.offer("   \t\n  ")
        assertNull(SharedLinks.pending.value)

        SharedLinks.offer("https://example.com/watch?v=1")
        assertEquals("https://example.com/watch?v=1", SharedLinks.pending.value)

        // Blank text must not overwrite an existing pending link.
        SharedLinks.offer("   ")
        assertEquals("https://example.com/watch?v=1", SharedLinks.pending.value)
    }

    @Test
    fun `offer replaces older pending text with newer text`() {
        SharedLinks.offer("https://example.com/first")
        SharedLinks.offer("https://example.com/second")

        assertEquals("https://example.com/second", SharedLinks.pending.value)
    }

    @Test
    fun `consume clears matching value and ignores stale value`() {
        SharedLinks.offer("https://example.com/first")
        SharedLinks.offer("https://example.com/second")

        // Stale consume must not clear the newer share.
        SharedLinks.consume("https://example.com/first")
        assertEquals("https://example.com/second", SharedLinks.pending.value)

        SharedLinks.consume("https://example.com/second")
        assertNull(SharedLinks.pending.value)
    }
}
