package com.chaya.app.streaming

import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.ExportException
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
 * Verifies that [Media3StreamExporter] scrubs URL credentials, query strings,
 * and fragments from exception causes before logging to logcat and before
 * embedding causes in [StreamExportException].
 */
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StreamExporterTest {

    @Test
    fun `formatExportFailure scrubs cause chain in both logcat and StreamExportException`() {
        ShadowLog.clear()
        val rootCause = IOException(
            "cache miss on https://bob:hunter2@origin.example.com:8443/hls/seg0.ts?auth=secret2#part",
        )
        val midCause = IllegalStateException(
            "failed reading https://alice:pass123@cdn.example.com/hls/master.m3u8?token=secret1#frag",
            rootCause,
        )
        val exportException = ExportException.createForAssetLoader(
            midCause,
            ExportException.ERROR_CODE_IO_UNSPECIFIED,
        )

        val wrapped = Media3StreamExporter.formatExportFailure(exportException)

        val message = wrapped.message.orEmpty()
        assertTrue(message.contains(exportException.errorCodeName))
        assertTrue(message.contains("https://cdn.example.com/hls/master.m3u8"))
        assertTrue(message.contains("https://origin.example.com:8443/hls/seg0.ts"))

        val logs = ShadowLog.getLogsForTag(Media3StreamExporter.TAG)
        assertEquals(1, logs.size)
        val entry = logs.single()
        assertNull("raw ExportException must not be passed to android.util.Log.w", entry.throwable)
        assertTrue(entry.msg.contains(exportException.errorCodeName))
        assertTrue(entry.msg.contains("https://cdn.example.com/hls/master.m3u8"))
        assertTrue(entry.msg.contains("https://origin.example.com:8443/hls/seg0.ts"))

        for (secret in listOf("alice:pass123", "bob:hunter2", "token=secret1", "auth=secret2", "#frag", "#part")) {
            assertTrue("StreamExportException message leaked [$secret]: $message", !message.contains(secret))
            assertTrue("logcat entry leaked [$secret]: ${entry.msg}", !entry.msg.contains(secret))
        }
    }
}
