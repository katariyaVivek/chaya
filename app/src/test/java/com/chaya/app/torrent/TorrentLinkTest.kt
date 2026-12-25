package com.chaya.app.torrent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TorrentLinkTest {
    private val hex = "c12fe1c06bba254a9dc9f519b335aa7c1367a88a"
    private val letters = "YEX6DQDLXISUVHOJ6UM3GNNKPQJWPKEK"

    @Test
    fun `which torrent a link is of, in digits or letters and wherever it says it`() {
        assertEquals(hex, TorrentLink.idOf("magnet:?xt=urn:btih:$hex&dn=Film"))
        assertEquals(hex, TorrentLink.idOf("MAGNET:?dn=Film&xt=urn:btih:${hex.uppercase()}"))
        assertEquals(hex, TorrentLink.idOf("magnet:?xt=urn:btih:$letters"))
        assertNull(TorrentLink.idOf("magnet:?dn=Film"))
        assertNull(TorrentLink.idOf("https://a.example/?xt=urn:btih:$hex"))
    }

    @Test
    fun `a link in words that were copied or shared`() {
        assertEquals("magnet:?xt=urn:btih:$hex&dn=A+film", TorrentLink.inText("Look: magnet:?xt=urn:btih:$hex&dn=A+film\nbye"))
        assertNull(TorrentLink.inText("magnet:?dn=nothing"))
        assertNull(TorrentLink.inText("fridge magnets: https://a.example"))
        assertTrue(TorrentLink.isOne("magnet:?xt=urn:btih:$hex"))
        assertFalse(TorrentLink.isOne("magnet:?xt=urn:sha1:$hex"))
    }

    @Test
    fun `the name a link gives, as a person reads it`() {
        assertEquals("Big Buck Bunny (2008)", TorrentLink.nameIn("magnet:?xt=urn:btih:$hex&dn=Big+Buck%20Bunny+%282008%29&tr=x"))
        assertNull(TorrentLink.nameIn("magnet:?xt=urn:btih:$hex&dn="))
        assertNull(TorrentLink.nameIn("magnet:?xt=urn:btih:$hex"))
    }
}
