package com.chaya.app

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenedDownloadsTest {

    @After
    fun tearDown() {
        OpenedDownloads.pending.value?.let(OpenedDownloads::consume)
    }

    @Test
    fun `offer stores non-negative ids and ignores negative ids`() {
        assertNull(OpenedDownloads.pending.value)

        OpenedDownloads.offer(-1L)
        OpenedDownloads.offer(Long.MIN_VALUE)
        assertNull(OpenedDownloads.pending.value)

        OpenedDownloads.offer(0L)
        assertEquals(0L, OpenedDownloads.pending.value)

        // Negative ids must not overwrite an existing pending id.
        OpenedDownloads.offer(-42L)
        assertEquals(0L, OpenedDownloads.pending.value)

        OpenedDownloads.offer(99L)
        assertEquals(99L, OpenedDownloads.pending.value)
    }

    @Test
    fun `consume clears matching id and ignores stale id`() {
        OpenedDownloads.offer(10L)
        OpenedDownloads.offer(20L)

        // Stale consume must not clear the newer download id.
        OpenedDownloads.consume(10L)
        assertEquals(20L, OpenedDownloads.pending.value)

        OpenedDownloads.consume(20L)
        assertNull(OpenedDownloads.pending.value)
    }
}
