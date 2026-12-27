package com.chaya.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.IOException

/**
 * Pins the scrubbed system-log boundary: [DiagnosticLog] must strip URL
 * credentials, query strings, and fragments from both the warning message
 * and exception cause chains, and never pass a raw [Throwable] to Android Log.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiagnosticLogTest {

    @Test
    fun `w scrubs message and nested cause chain without passing raw throwable`() {
        ShadowLog.clear()
        val root = IOException("HTTP 403 for https://bob:hunter2@origin.example.com:8443/seg.ts?auth=secret2#part")
        val outer = IllegalStateException(
            "failed fetching https://alice:pass@cdn.example.com/hls/master.m3u8?token=secret1#frag",
            root,
        )

        DiagnosticLog.w(
            "DiagnosticLogTest",
            "Stream failed at https://carol:pw@edge.example.com/live.m3u8?sig=secret0#top",
            outer,
        )

        val logs = ShadowLog.getLogsForTag("DiagnosticLogTest")
        assertEquals(1, logs.size)
        val entry = logs.single()
        assertNull("raw throwable must not be passed to android.util.Log.w", entry.throwable)
        assertTrue(entry.msg.contains("https://edge.example.com/live.m3u8"))
        assertTrue(entry.msg.contains("https://cdn.example.com/hls/master.m3u8"))
        assertTrue(entry.msg.contains("https://origin.example.com:8443/seg.ts"))
        for (secret in listOf("carol:pw", "alice:pass", "bob:hunter2", "sig=secret0", "token=secret1", "auth=secret2", "#top", "#frag", "#part")) {
            assertTrue("logcat entry leaked [$secret]: ${entry.msg}", !entry.msg.contains(secret))
        }
    }

    @Test
    fun `formatCauseChain stops on cyclic causes and respects maxDepth`() {
        val a = RuntimeException("first https://u:p@a.example/1?k=v")
        val b = IllegalArgumentException("second https://u:p@b.example/2?k=v", a)
        a.initCause(b)

        val formatted = DiagnosticLog.formatCauseChain(b, maxDepth = 5)

        assertEquals(
            "IllegalArgumentException: second https://b.example/2 ← RuntimeException: first https://a.example/1",
            formatted,
        )
    }

    @Test
    fun `w scrubs magnet URIs in any case from warning message and nested causes`() {
        ShadowLog.clear()
        val root = IllegalArgumentException(
            "parseMagnetUri failed for magnet:?xt=urn:btih:deadbeef01&dn=Root+Show&tr=https%3A%2F%2Ftracker.example%2Fannounce%3Fpasskey%3Drootkey#r",
        )
        val outer = IllegalStateException(
            "wrapping MAGNET:?xt=urn:btih:cafebabe02&dn=Outer+Show&tr=https%3A%2F%2Ftracker.example%2Fannounce%3Fpasskey%3Douterkey",
            root,
        )

        DiagnosticLog.w(
            "DiagnosticLogTest",
            "Torrent failed for Magnet:?xt=urn:btih:0123456789&dn=Msg+Show&tr=https%3A%2F%2Ftracker.example%2Fannounce%3Fpasskey%3Dmsgkey#m",
            outer,
        )

        val logs = ShadowLog.getLogsForTag("DiagnosticLogTest")
        assertEquals(1, logs.size)
        val entry = logs.single()
        assertNull("raw throwable must not be passed to android.util.Log.w", entry.throwable)
        assertTrue(entry.msg.contains("Torrent failed for Magnet:"))
        assertTrue(entry.msg.contains("wrapping MAGNET:"))
        assertTrue(entry.msg.contains("parseMagnetUri failed for magnet:"))
        for (secret in listOf("deadbeef01", "Root+Show", "rootkey", "#r", "cafebabe02", "Outer+Show", "outerkey", "0123456789", "Msg+Show", "msgkey", "#m")) {
            assertTrue("logcat entry leaked [$secret]: ${entry.msg}", !entry.msg.contains(secret))
        }
    }
}
