package com.chaya.app.streaming

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.exoplayer.offline.Download
import com.chaya.app.ChayaApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A stream download from start to finish through the real Media3 pipeline: a tiny HLS stream (a playlist of
 * playlists, a playlist of two segments, and the segments) is served from a local server and must end up in
 * the cache. Two bugs once made every stream download fail or never begin, and no test noticed, because the
 * others only check that a download shows up in the list.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StreamDownloaderDownloadTest {

    private class RecordingListener : StreamDownloader.Listener {
        val completed = CopyOnWriteArrayList<Long>()
        val failed = CopyOnWriteArrayList<Pair<Long, Exception?>>()

        override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
        override fun onStreamCompleted(taskId: Long) {
            completed += taskId
        }

        override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) {
            failed += taskId to cause
        }

        override fun onStreamPaused(taskId: Long, run: Long) = Unit
    }

    private lateinit var context: Context
    private lateinit var listener: RecordingListener
    private lateinit var server: MockWebServer
    private var streamDownloader: StreamDownloader? = null
    private val requested = CopyOnWriteArrayList<String>()

    /** The browser's cookie store, by origin: what the page would send to each address. */
    private val browserCookies = java.util.concurrent.ConcurrentHashMap<String, String>()

    private val taskId = 7L
    private val contentId = "chaya_task_$taskId"

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        context = RuntimeEnvironment.getApplication()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        listener = RecordingListener()
        (context as? ChayaApplication)?.let { app ->
            runBlocking {
                app.downloadManager.restored.first { it }
                app.downloadManager.drainBackgroundWork()
            }
        }
        File(context.cacheDir, "media3-cache").deleteRecursively()
        context.deleteDatabase(StandaloneDatabaseProvider.DATABASE_NAME)
        server = MockWebServer()
    }

    @After
    fun tearDown() {
        streamDownloader?.let { runCatching { it.release() } }
        runCatching { server.shutdown() }
        Dispatchers.resetMain()
    }

    private fun serve(handler: (path: String) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requested += request.path.orEmpty()
                return handler(request.path.orEmpty())
            }
        }
        server.start()
    }

    private fun newDownloader(): StreamDownloader =
        StreamDownloader(context, listener, cookiesFor = { url -> StreamHeaders.originOf(url)?.let(browserCookies::get) })
            .also { streamDownloader = it }

    private fun awaitUntil(timeoutMillis: Long = 30_000, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            if (predicate()) return true
            Thread.sleep(50)
        }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        return predicate()
    }

    private fun hlsStream(path: String): MockResponse = when (path) {
        "/master.m3u8" -> playlist(
            "#EXTM3U\n#EXT-X-VERSION:3\n" +
                "#EXT-X-STREAM-INF:BANDWIDTH=150000,RESOLUTION=320x184\nlow/index.m3u8\n",
        )
        "/low/index.m3u8" -> playlist(
            "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n" +
                "#EXTINF:2.0,\nseg0.ts\n#EXTINF:2.0,\nseg1.ts\n#EXT-X-ENDLIST\n",
        )
        "/low/seg0.ts", "/low/seg1.ts" ->
            MockResponse().setHeader("Content-Type", "video/mp2t").setBody(Buffer().write(ByteArray(SEGMENT_BYTES) { 0x47 }))
        else -> MockResponse().setResponseCode(404)
    }

    private fun playlist(text: String) =
        MockResponse().setHeader("Content-Type", "application/vnd.apple.mpegurl").setBody(text)

    @Test
    fun aSmallHlsStreamIsDownloadedIntoTheCache() {
        serve { hlsStream(it) }
        val sd = newDownloader()

        sd.startStreamDownload(
            taskId, server.url("/master.m3u8").toString(), "application/x-mpegURL", userAgent = "chaya-test",
        )

        assertTrue("the download never completed; failures: ${listener.failed}", awaitUntil { taskId in listener.completed })
        // currentDownloads leaves out finished downloads, so a completed one is only in the index.
        val download = checkNotNull(sd.downloadManager.downloadIndex.getDownload(contentId)) {
            "the completed download is not in Media3's index"
        }
        assertEquals(Download.STATE_COMPLETED, download.state)
        assertTrue("only ${download.bytesDownloaded} bytes arrived", download.bytesDownloaded >= 2L * SEGMENT_BYTES)
        assertEquals(
            setOf("/master.m3u8", "/low/index.m3u8", "/low/seg0.ts", "/low/seg1.ts"),
            requested.toSet(),
        )
    }

    @Test
    fun aStreamTypedAsDetectionTypesItIsDownloadedAsAStream() {
        serve { hlsStream(it) }
        val sd = newDownloader()

        // Detection types every .m3u8 address this way; Media3 took that for a plain file and saved the playlist.
        sd.startStreamDownload(
            taskId, server.url("/master.m3u8").toString(), "application/vnd.apple.mpegurl", userAgent = null,
        )

        assertTrue("the download never completed; failures: ${listener.failed}", awaitUntil { taskId in listener.completed })
        assertEquals(
            setOf("/master.m3u8", "/low/index.m3u8", "/low/seg0.ts", "/low/seg1.ts"),
            requested.toSet(),
        )
    }

    @Test
    fun theHeadersWeSetReachTheServer() {
        val seen = CopyOnWriteArrayList<Pair<String?, String?>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request.getHeader("User-Agent") to request.getHeader("Referer")
                return hlsStream(request.path.orEmpty())
            }
        }
        server.start()
        val sd = newDownloader()

        sd.startStreamDownload(
            taskId, server.url("/master.m3u8").toString(), "application/x-mpegURL",
            userAgent = "chaya-test/1", referer = "https://example.com/watch",
        )

        assertTrue(awaitUntil { taskId in listener.completed })
        assertTrue(seen.isNotEmpty())
        assertTrue("headers: $seen", seen.all { it == ("chaya-test/1" to "https://example.com/watch") })
    }

    @Test
    fun theCacheCanBeOpenedForPlaybackOfWhatWasSaved() {
        serve { hlsStream(it) }
        val sd = newDownloader()

        // Opening a data source on the cache used to throw a NullPointerException every time.
        val source = sd.playbackDataSourceFactory(userAgent = null, referer = null).createDataSource()

        assertNotNull(source)
    }

    @Test
    fun aServerThatRefusesIsReportedWithItsReason() {
        serve { MockResponse().setResponseCode(403) }
        val sd = newDownloader()
        // Media3 retries a failing transfer several times, slowly, before giving up; the test need not wait for that.
        sd.downloadManager.minRetryCount = 0

        sd.startStreamDownload(
            taskId, server.url("/master.m3u8").toString(), "application/x-mpegURL", userAgent = null,
        )

        assertTrue("never reported a failure", awaitUntil { listener.failed.isNotEmpty() })
        val (failedId, cause) = listener.failed.first()
        assertEquals(taskId, failedId)
        assertNotNull("the cause was dropped", cause)
        assertTrue("cause: $cause", cause.toString().contains("403"))
    }

    @Test
    fun aFailedStreamDownloadScrubsTokensAndExceptionsFromLogcat() {
        serve { MockResponse().setResponseCode(403) }
        val sd = newDownloader()
        sd.downloadManager.minRetryCount = 0
        ShadowLog.clear()

        val signedUrl = server.url("/master.m3u8?token=signed-secret#frag").toString()
        sd.startStreamDownload(
            taskId, signedUrl, "application/x-mpegURL", userAgent = null,
        )

        assertTrue("never reported a failure", awaitUntil { listener.failed.isNotEmpty() })
        val logs = ShadowLog.getLogsForTag("StreamDownloader")
        assertTrue("expected StreamDownloader log entry", logs.isNotEmpty())
        val failureLog = logs.last()
        assertTrue("expected scrubbed path in log: ${failureLog.msg}", failureLog.msg.contains("/master.m3u8"))
        assertTrue("expected failure reason in log: ${failureLog.msg}", failureLog.msg.contains("reason"))
        assertTrue("raw throwable must not be passed to Log.w", failureLog.throwable == null)
        for (secret in listOf("token=signed-secret", "#frag")) {
            assertTrue("logcat leaked [$secret]: ${failureLog.msg}", !failureLog.msg.contains(secret))
        }
    }

    @Test
    fun everyRequestCarriesTheCookiesTheBrowserHasForItsOwnAddress() {
        val crossOriginServer = MockWebServer()
        val sameOriginHeaders = CopyOnWriteArrayList<Triple<String, String?, String?>>()
        val crossOriginHeaders = CopyOnWriteArrayList<Triple<String, String?, String?>>()
        try {
            crossOriginServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    crossOriginHeaders += Triple(path, request.getHeader("Cookie"), request.getHeader("User-Agent"))
                    return when (path) {
                        "/key.bin" -> MockResponse()
                            .setHeader("Content-Type", "application/octet-stream")
                            .setBody(Buffer().write(ByteArray(16) { 0x11 }))
                        "/seg1.ts" -> MockResponse()
                            .setHeader("Content-Type", "video/mp2t")
                            .setBody(Buffer().write(ByteArray(SEGMENT_BYTES) { 0x47 }))
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            crossOriginServer.start()

            val crossKeyUrl = crossOriginServer.url("/key.bin").toString()
            val crossSegUrl = crossOriginServer.url("/seg1.ts").toString()

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    sameOriginHeaders += Triple(path, request.getHeader("Cookie"), request.getHeader("User-Agent"))
                    return when (path) {
                        "/master.m3u8" -> playlist(
                            "#EXTM3U\n#EXT-X-VERSION:3\n" +
                                "#EXT-X-STREAM-INF:BANDWIDTH=150000,RESOLUTION=320x184\nlow/index.m3u8\n",
                        )
                        "/low/index.m3u8" -> playlist(
                            "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n" +
                                "#EXT-X-KEY:METHOD=AES-128,URI=\"$crossKeyUrl\"\n" +
                                "#EXTINF:2.0,\nseg0.ts\n" +
                                "#EXTINF:2.0,\n$crossSegUrl\n" +
                                "#EXT-X-ENDLIST\n",
                        )
                        "/low/seg0.ts" -> MockResponse()
                            .setHeader("Content-Type", "video/mp2t")
                            .setBody(Buffer().write(ByteArray(SEGMENT_BYTES) { 0x47 }))
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()

            browserCookies[StreamHeaders.originOf(server.url("/").toString())!!] = "session=secret-a"
            browserCookies[StreamHeaders.originOf(crossKeyUrl)!!] = "cdn=b"
            val sd = newDownloader()
            sd.startStreamDownload(
                taskId,
                server.url("/master.m3u8").toString(),
                "application/x-mpegURL",
                userAgent = "chaya-test/1",
                referer = "https://example.com/watch",
            )

            assertTrue("download failed: ${listener.failed}", awaitUntil { taskId in listener.completed })
            assertEquals(
                setOf("/master.m3u8", "/low/index.m3u8", "/low/seg0.ts"),
                sameOriginHeaders.map { it.first }.toSet(),
            )
            assertTrue("same-origin headers: $sameOriginHeaders", sameOriginHeaders.all {
                it.second == "session=secret-a" && it.third == "chaya-test/1"
            })
            assertEquals(setOf("/key.bin", "/seg1.ts"), crossOriginHeaders.map { it.first }.toSet())
            // The other server gets its own cookies, never the first one's.
            for ((path, cookie, ua) in crossOriginHeaders) {
                assertEquals("cookie sent to $path", "cdn=b", cookie)
                assertEquals("chaya-test/1", ua)
            }
        } finally {
            runCatching { crossOriginServer.shutdown() }
        }
    }

    @Test
    fun aRedirectCarriesTheCookiesOfWhereItLeads() {
        val redirectTarget = MockWebServer()
        val originCookies = CopyOnWriteArrayList<Pair<String, String?>>()
        val targetCookies = CopyOnWriteArrayList<Pair<String, String?>>()
        try {
            redirectTarget.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    targetCookies += path to request.getHeader("Cookie")
                    return when (path) {
                        "/seg0.ts" -> MockResponse()
                            .setHeader("Content-Type", "video/mp2t")
                            .setBody(Buffer().write(ByteArray(SEGMENT_BYTES) { 0x47 }))
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            redirectTarget.start()
            val targetSegUrl = redirectTarget.url("/seg0.ts").toString()

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    originCookies += path to request.getHeader("Cookie")
                    return when (path) {
                        "/low/seg0.ts" -> MockResponse()
                            .setResponseCode(302)
                            .addHeader("Location", targetSegUrl)
                        else -> hlsStream(path)
                    }
                }
            }
            server.start()

            browserCookies[StreamHeaders.originOf(server.url("/").toString())!!] = "session=secret-redirect"
            browserCookies[StreamHeaders.originOf(targetSegUrl)!!] = "t=1"
            val sd = newDownloader()
            sd.startStreamDownload(
                taskId,
                server.url("/master.m3u8").toString(),
                "application/x-mpegURL",
                userAgent = "chaya-test/1",
            )

            assertTrue("download failed: ${listener.failed}", awaitUntil { taskId in listener.completed })
            assertTrue("origin requests: $originCookies", originCookies.all { it.second == "session=secret-redirect" })
            assertEquals(listOf("/seg0.ts" to "t=1"), targetCookies.toList())
        } finally {
            runCatching { redirectTarget.shutdown() }
        }
    }

    @Test
    fun twoDownloadsAtOnceEachSendTheirOwnSitesCookies() {
        val secondServer = MockWebServer()
        val serverACookies = CopyOnWriteArrayList<Pair<String, String?>>()
        val serverBCookies = CopyOnWriteArrayList<Pair<String, String?>>()
        val bothStarted = CountDownLatch(2)
        try {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    serverACookies += path to request.getHeader("Cookie")
                    if (path == "/master.m3u8") {
                        bothStarted.countDown()
                        bothStarted.await(5, TimeUnit.SECONDS)
                    }
                    return hlsStream(path)
                }
            }
            secondServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    serverBCookies += path to request.getHeader("Cookie")
                    if (path == "/master.m3u8") {
                        bothStarted.countDown()
                        bothStarted.await(5, TimeUnit.SECONDS)
                    }
                    return hlsStream(path)
                }
            }
            server.start()
            secondServer.start()

            browserCookies[StreamHeaders.originOf(server.url("/").toString())!!] = "sid=origin-a"
            browserCookies[StreamHeaders.originOf(secondServer.url("/").toString())!!] = "sid=origin-b"
            val sd = newDownloader()
            val taskA = 11L
            val taskB = 12L
            sd.startStreamDownload(
                taskA,
                server.url("/master.m3u8").toString(),
                "application/x-mpegURL",
                userAgent = "chaya-test",
            )
            sd.startStreamDownload(
                taskB,
                secondServer.url("/master.m3u8").toString(),
                "application/x-mpegURL",
                userAgent = "chaya-test",
            )

            assertTrue(
                "downloads never completed: completed=${listener.completed}, failed=${listener.failed}",
                awaitUntil { taskA in listener.completed && taskB in listener.completed },
            )
            assertTrue("server A requests: $serverACookies", serverACookies.isNotEmpty())
            assertTrue("server A cookies leaked: $serverACookies", serverACookies.all { it.second == "sid=origin-a" })
            assertTrue("server B requests: $serverBCookies", serverBCookies.isNotEmpty())
            assertTrue("server B cookies leaked: $serverBCookies", serverBCookies.all { it.second == "sid=origin-b" })
        } finally {
            runCatching { secondServer.shutdown() }
        }
    }

    @Test
    fun resumeAndStartOnCompletedDownloadCompleteFromCacheWithoutNetworkWhenManifestExpired() {
        var expiredStatus: Int? = null
        serve { path ->
            expiredStatus?.let { code -> MockResponse().setResponseCode(code) } ?: hlsStream(path)
        }
        val manifestUrl = server.url("/master.m3u8").toString()
        val first = newDownloader()
        first.startStreamDownload(taskId, manifestUrl, "application/x-mpegURL", userAgent = "chaya-test")
        assertTrue("initial download failed: ${listener.failed}", awaitUntil { taskId in listener.completed })
        first.release()
        streamDownloader = null

        // Manifest URL now returns 403 Forbidden (e.g. signed URL expired while app was killed mid-SavingAsMp4).
        expiredStatus = 403
        requested.clear()
        listener.completed.clear()
        listener.failed.clear()

        val restarted = newDownloader()
        restarted.resumeStream(taskId, manifestUrl, "application/x-mpegURL", userAgent = "chaya-test")
        assertTrue("resumeStream did not complete from cache", awaitUntil { taskId in listener.completed })
        assertTrue("resumeStream must not fail: ${listener.failed}", listener.failed.isEmpty())
        assertTrue("resumeStream must not hit the network: $requested", requested.isEmpty())

        // Also verify startStreamDownload on an already-completed download with 410 Gone.
        expiredStatus = 410
        listener.completed.clear()
        restarted.startStreamDownload(taskId, manifestUrl, "application/x-mpegURL", userAgent = "chaya-test")
        assertTrue("startStreamDownload did not complete from cache", awaitUntil { taskId in listener.completed })
        assertTrue("startStreamDownload must not hit the network: $requested", requested.isEmpty())
    }

    private companion object {
        const val SEGMENT_BYTES = 4096
    }
}
