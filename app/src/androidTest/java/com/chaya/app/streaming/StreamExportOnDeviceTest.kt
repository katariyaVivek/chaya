package com.chaya.app.streaming

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.util.Log
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.muxer.FragmentedMp4Muxer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaya.app.TestMedia
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A real HLS stream (fragmented MP4, H.264 and AAC, made on the device) is downloaded into Media3's cache by
 * [StreamDownloader], then saved as an MP4 by [Media3StreamExporter], which Robolectric cannot run. The file must
 * hold the same picture and sound: the same number of samples, the same length.
 */
@RunWith(AndroidJUnit4::class)
class StreamExportOnDeviceTest {

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var dir: File
    private lateinit var server: MockWebServer
    private var streams: StreamDownloader? = null
    private val taskId = 4242L

    @Before
    fun setUp() {
        dir = File(context.cacheDir, "stream-export-test").apply { deleteRecursively(); mkdirs() }
        File(context.cacheDir, "media3-cache").deleteRecursively()
        context.deleteDatabase(StandaloneDatabaseProvider.DATABASE_NAME)
        server = MockWebServer()
    }

    @After
    fun tearDown() {
        streams?.let { s -> InstrumentationRegistry.getInstrumentation().runOnMainSync { runCatching { s.release() } } }
        runCatching { server.shutdown() }
        dir.deleteRecursively()
    }

    /**
     * The picture and sound TestMedia makes, as one fragmented MP4, and where its first fragment starts: the init
     * segment is everything before it. Media3's writer records each fragment's data offset from the start of the
     * file, so the stream serves the file in byte ranges, as HLS does with one file, rather than cut into pieces.
     * Passing [repeats] > 1 repeats the encoded clip with monotonically increasing timestamps so Media3 writes a
     * multi-fragment stream without re-running the device encoders.
     */
    private fun makeStream(repeats: Int = 1): Pair<ByteArray, Int> {
        val picture = File(dir, "picture.mp4").also { TestMedia.pictureOnly(it) }
        val sound = File(dir, "sound.m4a").also { TestMedia.soundOnly(it) }
        val fragmented = File(dir, "stream.mp4")
        val sources = listOf(picture, sound).map { file -> MediaExtractor().apply { setDataSource(file.absolutePath); selectTrack(0) } }
        val formats = sources.map { MediaFormatUtil.createFormatFromMediaFormat(it.getTrackFormat(0)) }
        val buffer = ByteBuffer.allocateDirect(2 * 1024 * 1024)
        val samples = ArrayList<EncodedSample>()
        // In time order across both tracks, as a real stream interleaves them.
        while (true) {
            val next = sources.indices.filter { sources[it].sampleTime >= 0 }.minByOrNull { sources[it].sampleTime } ?: break
            val source = sources[next]
            buffer.clear()
            val size = source.readSampleData(buffer, 0)
            val bytes = ByteArray(size)
            buffer.position(0)
            buffer.get(bytes)
            val flags = if ((source.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            samples += EncodedSample(next, bytes, source.sampleTime, flags)
            source.advance()
        }
        sources.forEach { it.release() }
        val clipDurationUs = maxOf(
            TestMedia.AUDIO_SECONDS * 1_000_000L,
            (samples.maxOfOrNull { it.timeUs } ?: 0L) + 100_000L,
        )
        FileOutputStream(fragmented).use { out ->
            val muxer = FragmentedMp4Muxer.Builder(out).build()
            val tracks = formats.map { muxer.addTrack(it) }
            for (clipIndex in 0 until repeats) {
                val offsetUs = clipIndex * clipDurationUs
                for (sample in samples) {
                    val info = MediaCodec.BufferInfo().apply {
                        set(0, sample.data.size, sample.timeUs + offsetUs, sample.flags)
                    }
                    // The muxer keeps each buffer until it writes the fragment, so every sample gets its own.
                    muxer.writeSampleData(tracks[sample.track], ByteBuffer.wrap(sample.data), info)
                }
            }
            muxer.close()
        }
        val bytes = fragmented.readBytes()
        return bytes to topLevelBoxes(bytes).first { it.second == "moof" }.first
    }

    private class EncodedSample(val track: Int, val data: ByteArray, val timeUs: Long, val flags: Int)

    /** [bytes], or the part a `Range: bytes=a-b` header asks for, as a server answers it. */
    private fun ranged(bytes: ByteArray, range: String?): MockResponse {
        val match = range?.let { Regex("""bytes=(\d+)-(\d*)""").find(it) } ?: return MockResponse().setBody(Buffer().write(bytes))
        val from = match.groupValues[1].toInt()
        val to = match.groupValues[2].toIntOrNull()?.coerceAtMost(bytes.size - 1) ?: (bytes.size - 1)
        return MockResponse()
            .setResponseCode(206)
            .setHeader("Content-Range", "bytes $from-$to/${bytes.size}")
            .setBody(Buffer().write(bytes, from, to - from + 1))
    }

    /** (offset, type) of each top-level MP4 box. */
    private fun topLevelBoxes(bytes: ByteArray): List<Pair<Int, String>> {
        val boxes = ArrayList<Pair<Int, String>>()
        var at = 0
        while (at + 8 <= bytes.size) {
            val size = ByteBuffer.wrap(bytes, at, 4).int.toLong() and 0xFFFFFFFFL
            val type = String(bytes, at + 4, 4, Charsets.US_ASCII)
            boxes += at to type
            val length = if (size == 1L) ByteBuffer.wrap(bytes, at + 8, 8).long else size
            if (length < 8) break
            at += length.toInt()
        }
        return boxes
    }

    @Test
    fun aDownloadedHlsStreamIsSavedAsAnMp4WithTheSamePictureAndSound() {
        val (file, initLength) = makeStream()
        val segmentLength = file.size - initLength
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:3
            #EXT-X-MEDIA-SEQUENCE:0
            #EXT-X-PLAYLIST-TYPE:VOD
            #EXT-X-MAP:URI="stream.mp4",BYTERANGE="$initLength@0"
            #EXTINF:${TestMedia.AUDIO_SECONDS}.0,
            #EXT-X-BYTERANGE:$segmentLength@$initLength
            stream.mp4
            #EXT-X-ENDLIST
        """.trimIndent() + "\n"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/show/media.m3u8" -> MockResponse().setHeader("Content-Type", "application/vnd.apple.mpegurl").setBody(playlist)
                "/show/stream.mp4" -> ranged(file, request.getHeader("Range"))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()

        val done = CountDownLatch(1)
        var failure: Exception? = null
        val listener = object : StreamDownloader.Listener {
            override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
            override fun onStreamCompleted(taskId: Long) = done.countDown()
            override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) {
                failure = cause ?: Exception("reason $reason")
                done.countDown()
            }
            override fun onStreamPaused(taskId: Long, run: Long) = Unit
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            streams = StreamDownloader(context, listener).also {
                it.startStreamDownload(taskId, server.url("/show/media.m3u8").toString(), "application/x-mpegURL", null, null)
            }
        }
        assertTrue("the stream did not download in time", done.await(60, TimeUnit.SECONDS))
        assertNull("the stream failed: $failure", failure)

        val exporter = Media3StreamExporter(context, streams!!)
        assertTrue((exporter.cachedBytes(taskId) ?: 0) > 0)
        val output = File(dir, "saved.mp4")
        val progress = mutableListOf<Float>()
        val started = System.nanoTime()
        val result = runBlocking { exporter.export(taskId, output) { progress += it } }
        Log.i("ChayaDevice", "stream saved as MP4 in ${(System.nanoTime() - started) / 1_000_000} ms: $result")

        val source = TestMedia.inspect(File(dir, "stream.mp4"))
        val saved = TestMedia.inspect(output)
        assertTrue(saved.mimeTypes.toString(), saved.trackOf("video/avc") >= 0)
        assertTrue(saved.mimeTypes.toString(), saved.trackOf("audio/") >= 0)
        assertEquals(TestMedia.VIDEO_FRAMES, saved.times("video/").size)
        assertEquals(source.times("audio/").size, saved.times("audio/").size)
        val lasting = saved.durationMs ?: 0
        assertTrue("lasts $lasting ms", lasting in 1_500..2_600)
        assertTrue(result.hasVideo)
        assertTrue("copied as it was, not re-encoded", !result.reencoded)
        assertEquals(1f, progress.last())

        // Once the file is kept, the cached copy goes.
        InstrumentationRegistry.getInstrumentation().runOnMainSync { exporter.removeCached(taskId) }
        assertTrue(waitFor { exporter.cachedBytes(taskId) == null })
    }

    @Test
    fun aStreamThatIsNotAllDownloadedIsNotSaved() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            streams = StreamDownloader(context, object : StreamDownloader.Listener {
                override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
                override fun onStreamCompleted(taskId: Long) = Unit
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
                override fun onStreamPaused(taskId: Long, run: Long) = Unit
            })
        }
        val exporter = Media3StreamExporter(context, streams!!)

        assertNull(exporter.cachedBytes(taskId))
        assertThrows(StreamExportException::class.java) {
            runBlocking { exporter.export(taskId, File(dir, "never.mp4")) {} }
        }
    }

    @Test
    fun cancellingMidExportCompletesTransformerCancelBeforeDeletingPartialFile() {
        val (file, initLength) = makeStream(repeats = CANCELLATION_CLIP_REPEATS)
        val moofOffsets = topLevelBoxes(file).filter { it.second == "moof" }.map { it.first }
        assertTrue("expected multiple fragments in test stream", moofOffsets.size >= 2)
        val playlist = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:7")
            appendLine("#EXT-X-TARGETDURATION:3")
            appendLine("#EXT-X-MEDIA-SEQUENCE:0")
            appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
            appendLine("""#EXT-X-MAP:URI="stream.mp4",BYTERANGE="$initLength@0"""")
            for (index in moofOffsets.indices) {
                val start = moofOffsets[index]
                val end = if (index + 1 < moofOffsets.size) moofOffsets[index + 1] else file.size
                val length = end - start
                appendLine("#EXTINF:${TestMedia.AUDIO_SECONDS}.0,")
                appendLine("#EXT-X-BYTERANGE:$length@$start")
                appendLine("stream.mp4")
            }
            appendLine("#EXT-X-ENDLIST")
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/show/media.m3u8" -> MockResponse().setHeader("Content-Type", "application/vnd.apple.mpegurl").setBody(playlist)
                "/show/stream.mp4" -> ranged(file, request.getHeader("Range"))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()

        val done = CountDownLatch(1)
        var failure: Exception? = null
        val listener = object : StreamDownloader.Listener {
            override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
            override fun onStreamCompleted(taskId: Long) = done.countDown()
            override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) {
                failure = cause ?: Exception("reason $reason")
                done.countDown()
            }
            override fun onStreamPaused(taskId: Long, run: Long) = Unit
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            streams = StreamDownloader(context, listener).also {
                it.startStreamDownload(taskId, server.url("/show/media.m3u8").toString(), "application/x-mpegURL", null, null)
            }
        }
        assertTrue("the stream did not download in time", done.await(60, TimeUnit.SECONDS))
        assertNull("the stream failed: $failure", failure)

        val exporter = Media3StreamExporter(context, streams!!)
        val partial = File(dir, "cancelled.mp4.saving")
        val writing = CountDownLatch(1)
        var cancelled = false
        runBlocking {
            val job = launch(Dispatchers.IO) {
                try {
                    exporter.export(taskId, partial) { progress ->
                        if (progress < 1f && partial.exists()) {
                            writing.countDown()
                        }
                    }
                } catch (e: CancellationException) {
                    cancelled = true
                    partial.delete()
                    throw e
                }
            }
            // Wait until Transformer reports mid-flight progress while writing, then cancel from off-main.
            assertTrue(
                "export did not report mid-flight progress before completing",
                writing.await(30, TimeUnit.SECONDS),
            )
            job.cancel()
            job.join()
        }
        assertTrue("export must be cancelled mid-flight", cancelled)
        // Main looper idle must not recreate or write to the deleted partial file if transformer.cancel() ran first.
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertTrue("partial file must remain deleted after synchronous cancel", !partial.exists())
        // Cached copy must still be intact and exportable afterward.
        assertTrue((exporter.cachedBytes(taskId) ?: 0) > 0)
        val retryOutput = File(dir, "retried.mp4")
        val retried = runBlocking { exporter.export(taskId, retryOutput) {} }
        assertTrue(retried.hasVideo)
        assertTrue(retryOutput.isFile && retryOutput.length() > 0)
    }

    private fun waitFor(condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(50)
        return condition()
    }

    private companion object {
        const val CANCELLATION_CLIP_REPEATS = 100
    }
}
