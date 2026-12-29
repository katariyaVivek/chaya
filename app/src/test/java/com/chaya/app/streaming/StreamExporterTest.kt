package com.chaya.app.streaming

import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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

    private fun stubStreamDownloader(): StreamDownloader {
        val context = RuntimeEnvironment.getApplication()
        return StreamDownloader(
            context,
            object : StreamDownloader.Listener {
                override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
                override fun onStreamCompleted(taskId: Long) = Unit
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
                override fun onStreamPaused(taskId: Long, run: Long) = Unit
            },
        )
    }

    @Test
    fun `cancelling during verify exits with CancellationException and skips onProgress(1f)`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val streams = stubStreamDownloader()
        val verifyEntered = CountDownLatch(1)
        val verifyRelease = CountDownLatch(1)
        val progress = CopyOnWriteArrayList<Float>()
        val outcome = AtomicReference<Throwable?>(null)
        val exporter = Media3StreamExporter(
            context = context,
            streams = streams,
            runTransformOverride = { _, _, _ -> ExportResult.Builder().setVideoMimeType("video/avc").build() },
            verifyOverride = { _, _ ->
                verifyEntered.countDown()
                verifyRelease.await(10, TimeUnit.SECONDS)
            },
        )
        try {
            val out = File(context.cacheDir, "cancel-during-verify.mp4.saving")
            val job = launch(Dispatchers.IO) {
                try {
                    exporter.export(1L, out) { progress += it }
                } catch (t: Throwable) {
                    outcome.set(t)
                    if (t is CancellationException) throw t
                }
            }
            assertTrue("verify never entered", verifyEntered.await(10, TimeUnit.SECONDS))
            job.cancel()
            verifyRelease.countDown()
            job.join()

            assertTrue("expected CancellationException, got ${outcome.get()}", outcome.get() is CancellationException)
            assertFalse("onProgress(1f) must not fire after cancellation during verify", 1f in progress)
        } finally {
            streams.release()
        }
    }

    @Test
    fun `cancelling during verify that throws StreamExportException still exits with CancellationException`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val streams = stubStreamDownloader()
        val verifyEntered = CountDownLatch(1)
        val verifyRelease = CountDownLatch(1)
        val progress = CopyOnWriteArrayList<Float>()
        val outcome = AtomicReference<Throwable?>(null)
        val exporter = Media3StreamExporter(
            context = context,
            streams = streams,
            runTransformOverride = { _, _, _ -> ExportResult.Builder().setVideoMimeType("video/avc").build() },
            verifyOverride = { _, _ ->
                verifyEntered.countDown()
                verifyRelease.await(10, TimeUnit.SECONDS)
                throw StreamExportException("output disappeared during cancel")
            },
        )
        try {
            val out = File(context.cacheDir, "cancel-during-verify-throw.mp4.saving")
            val job = launch(Dispatchers.IO) {
                try {
                    exporter.export(1L, out) { progress += it }
                } catch (t: Throwable) {
                    outcome.set(t)
                    if (t is CancellationException) throw t
                }
            }
            assertTrue("verify never entered", verifyEntered.await(10, TimeUnit.SECONDS))
            job.cancel()
            verifyRelease.countDown()
            job.join()

            assertTrue("expected CancellationException, got ${outcome.get()}", outcome.get() is CancellationException)
            assertFalse("onProgress(1f) must not fire after cancellation during verify", 1f in progress)
        } finally {
            streams.release()
        }
    }

    @Test
    fun `cancelling before verify skips verify and onProgress(1f)`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val streams = stubStreamDownloader()
        val transformEntered = CountDownLatch(1)
        val transformRelease = CountDownLatch(1)
        val verifyCalled = AtomicBoolean(false)
        val progress = CopyOnWriteArrayList<Float>()
        val outcome = AtomicReference<Throwable?>(null)
        val exporter = Media3StreamExporter(
            context = context,
            streams = streams,
            runTransformOverride = { _, _, _ ->
                transformEntered.countDown()
                transformRelease.await(10, TimeUnit.SECONDS)
                ExportResult.Builder().setVideoMimeType("video/avc").build()
            },
            verifyOverride = { _, _ -> verifyCalled.set(true) },
        )
        try {
            val out = File(context.cacheDir, "cancel-before-verify.mp4.saving")
            val job = launch(Dispatchers.IO) {
                try {
                    exporter.export(1L, out) { progress += it }
                } catch (t: Throwable) {
                    outcome.set(t)
                    if (t is CancellationException) throw t
                }
            }
            assertTrue("transform never entered", transformEntered.await(10, TimeUnit.SECONDS))
            job.cancel()
            transformRelease.countDown()
            job.join()

            assertTrue("expected CancellationException, got ${outcome.get()}", outcome.get() is CancellationException)
            assertFalse("verify must be skipped when already cancelled", verifyCalled.get())
            assertFalse("onProgress(1f) must not fire", 1f in progress)
        } finally {
            streams.release()
        }
    }
}
