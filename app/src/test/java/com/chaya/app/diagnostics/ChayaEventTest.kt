package com.chaya.app.diagnostics

import com.chaya.app.download.DownloadError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the privacy boundary: no raw query string or fragment may reach the
 * log through [ChayaEvent.scrubbed], and every event formats to a readable
 * single line for the export.
 */
class ChayaEventTest {

    @Test
    fun `scrubbed strips query and fragment but keeps path`() {
        assertEquals(
            "https://cdn.example.com/media/abc123",
            ChayaEvent.scrubbed("https://cdn.example.com/media/abc123?sig=secret&token=abc#frag"),
        )
        assertEquals(
            "https://media.example.com/watch/v",
            ChayaEvent.scrubbed("https://media.example.com/watch/v?session=xyz"),
        )
    }

    @Test
    fun `scrubbed passes clean urls through and tolerates blanks`() {
        assertEquals(
            "https://cdn.example.com/clip.mp4",
            ChayaEvent.scrubbed("https://cdn.example.com/clip.mp4"),
        )
        assertNull(ChayaEvent.scrubbed(null))
        assertNull(ChayaEvent.scrubbed("  "))
    }

    @Test
    fun `failed event carries kind and retryable, not raw text`() {
        val error = DownloadError.HttpStatus(403)

        val event = ChayaEvent.DownloadFailed(
            taskId = 7,
            errorKind = error::class.simpleName ?: "?",
            retryable = error.retryable,
        )

        assertEquals(7L, event.taskId)
        assertEquals("HttpStatus", event.errorKind)
        assertTrue(!event.retryable)
    }

    @Test
    fun `media event records source and mime for coverage counts`() {
        val event = ChayaEvent.MediaDetected(
            url = ChayaEvent.scrubbed("https://cdn.example.com/a.mp4?sig=s")!!,
            source = "NETWORK",
            mimeType = "video/mp4",
        )

        assertEquals("https://cdn.example.com/a.mp4", event.url)
        assertTrue(!event.url.contains("sig="))
    }

    @Test
    fun `addresses inside a message lose their tokens`() {
        assertEquals(
            "fetch of https://cdn.example/s/seg.ts failed; see https://x.example/a",
            ChayaEvent.scrubbedText("fetch of https://cdn.example/s/seg.ts?token=secret failed; see https://x.example/a#f"),
        )
    }

    @Test
    fun `scrubbed strips userinfo credentials while preserving port, ipv6, and path at-signs`() {
        assertEquals(
            "https://cdn.example.com/media/abc123",
            ChayaEvent.scrubbed("https://alice:s3cr3t@cdn.example.com/media/abc123?sig=tok#frag"),
        )
        assertEquals(
            "https://cdn.example.com:8443/media/abc123",
            ChayaEvent.scrubbed("https://alice:s3cr3t@cdn.example.com:8443/media/abc123?sig=tok"),
        )
        assertEquals(
            "http://[::1]:8080/master.m3u8",
            ChayaEvent.scrubbed("http://user:pass@[::1]:8080/master.m3u8?token=xyz"),
        )
        assertEquals(
            "https://x.com/@handle/status/123",
            ChayaEvent.scrubbed("https://user:pass@x.com/@handle/status/123?s=20#top"),
        )
    }

    @Test
    fun `scrubbedText strips userinfo, query, and fragment from URLs in free text`() {
        assertEquals(
            "open https://cdn.example.com:8443/hls/master.m3u8 failed after https://x.com/@alice/clip",
            ChayaEvent.scrubbedText(
                "open https://bob:hunter2@cdn.example.com:8443/hls/master.m3u8?token=secret#frag " +
                    "failed after https://tok@x.com/@alice/clip?ref=1",
            ),
        )
    }

    @Test
    fun `scrubbed strips query and fragment from magnet URIs in any letter case`() {
        assertEquals(
            "magnet:",
            ChayaEvent.scrubbed(
                "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567" +
                    "&dn=Secret+Show&tr=https%3A%2F%2Ftracker.example%2Fannounce%3Fpasskey%3Dtopsecret#frag",
            ),
        )
        assertEquals(
            "MAGNET:",
            ChayaEvent.scrubbed("MAGNET:?xt=urn:btih:abcdef&tr=udp%3A%2F%2Ftracker.example%3A6969"),
        )
        assertEquals(
            "Magnet:",
            ChayaEvent.scrubbed("Magnet:#section"),
        )
    }

    @Test
    fun `scrubbedText strips magnet URIs in any case while preserving plain prose and web URLs`() {
        val raw = "parse failed for 'magnet:?xt=urn:btih:deadbeef0123456789&dn=My+Private+Video" +
            "&tr=https%3A%2F%2Ftracker.example%2Fannounce%3Fpasskey%3Ds3cr3t#frag' and " +
            "\"MAGNET:?xt=urn:btih:cafebabe&tr=https://tracker.example/announce?key=abc\" and " +
            "<Magnet:#tail> see https://user:pw@site.example/help?ref=1#top or magnet: invalid"

        val scrubbed = ChayaEvent.scrubbedText(raw)

        assertEquals(
            "parse failed for 'magnet:' and \"MAGNET:\" and <Magnet:> see https://site.example/help or magnet: invalid",
            scrubbed,
        )
        for (secret in listOf("deadbeef0123456789", "My+Private+Video", "passkey", "s3cr3t", "cafebabe", "key=abc", "#frag", "#tail", "user:pw", "ref=1", "#top")) {
            assertTrue("scrubbedText leaked [$secret]: $scrubbed", !scrubbed.contains(secret))
        }
    }
}
