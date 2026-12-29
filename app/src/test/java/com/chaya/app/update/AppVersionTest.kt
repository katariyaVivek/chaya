package com.chaya.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppVersionTest {

    @Test
    fun `parses plain and v-prefixed major minor patch versions`() {
        val plain = AppVersion.parse("0.6.0")
        val prefixed = AppVersion.parse("v0.6.0")
        assertNotNull(plain)
        assertEquals(AppVersion(0, 6, 0), plain)
        assertEquals(plain, prefixed)
        assertEquals("0.6.0", prefixed.toString())
    }

    @Test
    fun `compares versions numerically rather than lexicographically`() {
        val v060 = AppVersion.parse("0.6.0")!!
        val v061 = AppVersion.parse("0.6.1")!!
        val v0100 = AppVersion.parse("0.10.0")!!
        val v100 = AppVersion.parse("v1.0.0")!!
        val v059 = AppVersion.parse("0.5.9")!!

        assertTrue("0.6.1 must be newer than 0.6.0", v061 > v060)
        assertTrue("0.10.0 must be newer than 0.6.0", v0100 > v060)
        assertTrue("0.10.0 must be newer than 0.6.1", v0100 > v061)
        assertTrue("1.0.0 must be newer than 0.10.0", v100 > v0100)
        assertTrue("0.5.9 must be older than 0.6.0", v059 < v060)
        assertEquals(0, v060.compareTo(AppVersion.parse("v0.6.0")!!))
    }

    @Test
    fun `rejects malformed tags, pre-release suffixes, and overflow`() {
        val malformed = listOf(
            "",
            "v",
            "vv0.6.0",
            "V0.6.0",
            "0.6",
            "0.6.0.1",
            "0.6.x",
            "0.-6.0",
            "0.6.0-beta.1",
            "v0.6.0-rc1",
            "0.6.0+build.42",
            "android-preview",
            " 0.6.0",
            "0.6.0 ",
            "0.6.99999999999999999999",
        )
        for (tag in malformed) {
            assertNull("Expected '$tag' to be rejected", AppVersion.parse(tag))
        }
    }
}
