package com.chaya.app.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import android.webkit.CookieManager
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.offline.Download
import androidx.room.Room
import com.chaya.app.ChayaApplication
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.DownloadDao
import com.chaya.app.filesearch.FileSource
import com.chaya.app.filesearch.FoundFile
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import com.chaya.app.streaming.StreamDownloader
import com.chaya.app.streaming.StreamExport
import com.chaya.app.streaming.StreamExporter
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies that unconsented platform-link downloads (direct files, post items with empty headers,
 * picture-plus-sound tracks, and HLS/DASH streams) never read [CookieManager] or send WebView
 * sign-in cookies across first start, pause/resume, Try again, post-restart restore, cached
 * playback, and concurrent browser-page downloads on the same origin.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EngineCookieIsolationTest {

    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private lateinit var dao: DownloadDao
    private lateinit var server: MockWebServer
    private val extraServers = mutableListOf<MockWebServer>()
    private val managers = mutableListOf<DownloadManager>()

    /** Leaves completed streams in Media3's cache so playback, export-routing, and deletion can be checked. */
    private class KeepInCacheExporter : StreamExporter {
        override fun cachedBytes(taskId: Long): Long? = null
        override suspend fun export(taskId: Long, output: File, onProgress: (Float) -> Unit): StreamExport =
            StreamExport(hasVideo = true, reencoded = false)
        override fun removeCached(taskId: Long) = Unit
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        context = RuntimeEnvironment.getApplication()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)

        (context as? ChayaApplication)?.let { app ->
            runBlocking {
                app.downloadManager.restored.first { it }
                app.downloadManager.drainBackgroundWork()
            }
        }
        File(context.cacheDir, StreamDownloader.DEFAULT_CACHE_DIR_NAME).deleteRecursively()
        File(context.cacheDir, StreamDownloader.ENGINE_CACHE_DIR_NAME).deleteRecursively()
        File(context.filesDir, "downloads").deleteRecursively()
        context.deleteDatabase(StandaloneDatabaseProvider.DATABASE_NAME)
        CookieManager.getInstance().removeAllCookies(null)

        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.downloadDao()
        server = MockWebServer()
    }

    @After
    fun tearDown() {
        managers.forEach {
            it.releaseStreamDownloaders()
            runBlocking { it.drainBackgroundWork() }
        }
        managers.clear()
        runCatching { server.shutdown() }
        extraServers.forEach { runCatching { it.shutdown() } }
        extraServers.clear()
        CookieManager.getInstance().removeAllCookies(null)
        db.close()
        File(context.cacheDir, StreamDownloader.DEFAULT_CACHE_DIR_NAME).deleteRecursively()
        File(context.cacheDir, StreamDownloader.ENGINE_CACHE_DIR_NAME).deleteRecursively()
        File(context.filesDir, "downloads").deleteRecursively()
        Dispatchers.resetMain()
    }

    private fun newManager(
        relookup: Relookup? = null,
        streamExporter: StreamExporter? = KeepInCacheExporter(),
        merger: MediaMerger = object : MediaMerger {
            override fun merge(picture: File, sound: File, output: File, container: JoinContainer) {
                output.writeBytes(picture.readBytes() + sound.readBytes())
            }
        },
    ): DownloadManager = DownloadManager(
        context = context,
        dao = dao,
        downloader = HttpDownloader(piecesAtOnce = 1),
        merger = merger,
        streamExporter = streamExporter,
        relookup = relookup,
    ).also {
        managers += it
        runBlocking { it.restore() }
    }

    private fun awaitUntil(timeoutMillis: Long = 30_000, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return true
            Thread.sleep(30)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return predicate()
    }

    private fun playlist(text: String) =
        MockResponse().setHeader("Content-Type", "application/vnd.apple.mpegurl").setBody(text)

    private fun hlsResponse(path: String, segmentUrlPrefix: String = ""): MockResponse = when (path) {
        "/master.m3u8" -> playlist(
            "#EXTM3U\n#EXT-X-VERSION:3\n" +
                "#EXT-X-STREAM-INF:BANDWIDTH=150000,RESOLUTION=320x184\nlow/index.m3u8\n",
        )
        "/low/index.m3u8" -> playlist(
            "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n" +
                "#EXTINF:2.0,\n${segmentUrlPrefix}seg0.ts\n#EXTINF:2.0,\n${segmentUrlPrefix}seg1.ts\n#EXT-X-ENDLIST\n",
        )
        "/low/seg0.ts", "/low/seg1.ts", "/seg0.ts", "/seg1.ts" ->
            MockResponse().setHeader("Content-Type", "video/mp2t").setBody(Buffer().write(ByteArray(SEGMENT_BYTES) { 0x47 }))
        else -> MockResponse().setResponseCode(404)
    }

    private fun dashResponse(path: String): MockResponse = when (path) {
        "/manifest.mpd" -> MockResponse()
            .setHeader("Content-Type", "application/dash+xml")
            .setBody(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT4S" minBufferTime="PT2S" profiles="urn:mpeg:dash:profile:isoff-on-demand:2011">
                  <Period>
                    <AdaptationSet mimeType="video/mp4">
                      <Representation id="1" bandwidth="500000" codecs="avc1.42c01e" width="640" height="360">
                        <BaseURL>seg.mp4</BaseURL>
                      </Representation>
                    </AdaptationSet>
                  </Period>
                </MPD>
                """.trimIndent(),
            )
        "/seg.mp4" -> MockResponse()
            .setHeader("Content-Type", "video/mp4")
            .setBody(Buffer().write(ByteArray(SEGMENT_BYTES) { 0x11 }))
        else -> MockResponse().setResponseCode(404)
    }

    // ------------------------------------------------------------------ //
    // 1. Direct engine downloads, post items with empty headers, split tracks
    // ------------------------------------------------------------------ //

    @Test
    fun postDownloadWithEmptyHeadersNeverSendsWebViewCookiesAcrossAllEntryPaths() {
        val seenCookies = CopyOnWriteArrayList<Pair<String, String?>>()
        val failNext = AtomicBoolean(false)
        val body = ByteArray(16_384) { (it % 251).toByte() }
        val pauseGate = CountDownLatch(1)
        val firstChunkDelivered = CountDownLatch(1)
        val throttleFirst = AtomicBoolean(true)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                seenCookies += path to request.getHeader("Cookie")
                if (failNext.getAndSet(false)) {
                    return MockResponse().setResponseCode(500)
                }
                if (path == "/photo.jpg" || path == "/photo-fresh.jpg") {
                    val range = request.getHeader("Range")
                    if (throttleFirst.getAndSet(false)) {
                        // Deliver first half slowly so the test can pause mid-transfer.
                        firstChunkDelivered.countDown()
                        pauseGate.await(5, TimeUnit.SECONDS)
                        return MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "image/jpeg")
                            .setHeader("Accept-Ranges", "bytes")
                            .setBody(Buffer().write(body))
                    }
                    if (range != null && range.startsWith("bytes=")) {
                        val spec = range.removePrefix("bytes=")
                        val start = spec.substringBefore('-').toInt()
                        val end = spec.substringAfter('-').takeIf { it.isNotEmpty() }?.toInt() ?: (body.size - 1)
                        val slice = body.copyOfRange(start, (end + 1).coerceAtMost(body.size))
                        return MockResponse()
                            .setResponseCode(206)
                            .setHeader("Content-Type", "image/jpeg")
                            .setHeader("Content-Range", "bytes $start-${start + slice.size - 1}/${body.size}")
                            .setBody(Buffer().write(slice))
                    }
                    return MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "image/jpeg")
                        .setHeader("Accept-Ranges", "bytes")
                        .setBody(Buffer().write(body))
                }
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()

        val url = server.url("/photo.jpg").toString()
        val freshUrl = server.url("/photo-fresh.jpg").toString()
        CookieManager.getInstance().setCookie(url, "sessionid=secret-webview-cookie")
        CookieManager.getInstance().flush()

        val identity = TrackIdentity(formatId = "img1", exactSize = body.size.toLong(), version = "v1")
        val relookup = Relookup { _, _ ->
            FreshTracks(
                picture = FreshTrack(url = freshUrl, headers = emptyMap(), identity = identity),
                sound = null,
            )
        }
        val manager = newManager(relookup = relookup)

        // First start: post item with empty headers (as posts.py produces when _http_headers is absent).
        manager.startDownload(
            DownloadRequest(
                url = url,
                headers = emptyMap(),
                pageUrl = "https://www.instagram.com/p/Cabc123/",
                fileName = "Sunset.jpg",
                mimeType = "image/jpeg",
                title = "Sunset",
                lookup = LookupSource(
                    url = "https://www.instagram.com/p/Cabc123/",
                    usedSignIn = false,
                    choice = "item:0",
                    picture = identity,
                ),
            ),
        )
        assertTrue(firstChunkDelivered.await(5, TimeUnit.SECONDS))

        // Pause and resume.
        val taskId = manager.downloads.value.single().id
        manager.pauseDownload(taskId)
        pauseGate.countDown()
        assertTrue(awaitUntil { manager.downloads.value.single().state == DownloadState.PAUSED })

        // Force failure on resume so we also exercise Try again + savedBytesAreSame.
        failNext.set(true)
        manager.resumeDownload(taskId)
        assertTrue(awaitUntil { manager.downloads.value.single().state == DownloadState.FAILED })

        // Try again (triggers relookup with empty headers and savedBytesAreSame).
        manager.resumeDownload(taskId)
        assertTrue(awaitUntil { manager.downloads.value.single().state == DownloadState.COMPLETED })

        // Simulate app restart with a paused post task and resume it.
        throttleFirst.set(false)
        val pausedId = 99L
        val restartedTask = DownloadTask(
            id = pausedId,
            url = url,
            pageUrl = "https://www.instagram.com/p/Cabc123/",
            fileName = "AfterRestart.jpg",
            mimeType = "image/jpeg",
            state = DownloadState.DOWNLOADING,
            requestHeaders = emptyMap(),
            lookup = LookupSource(url = "https://www.instagram.com/p/Cabc123/", usedSignIn = false, choice = "item:1"),
        )
        runBlocking { dao.insert(com.chaya.app.database.DownloadEntity.fromTask(restartedTask)) }
        val restartedManager = newManager()
        assertTrue(awaitUntil { restartedManager.downloads.value.any { it.id == pausedId && it.state == DownloadState.PAUSED } })
        restartedManager.resumeDownload(pausedId)
        assertTrue(awaitUntil { restartedManager.downloads.value.any { it.id == pausedId && it.state == DownloadState.COMPLETED } })

        assertTrue("expected HTTP requests to be recorded", seenCookies.isNotEmpty())
        assertTrue(
            "WebView cookie leaked on unconsented engine download: $seenCookies",
            seenCookies.all { it.second == null },
        )
    }

    @Test
    fun picturePlusSoundEngineDownloadWithEmptyHeadersSendsNoWebViewCookies() {
        val seenCookies = CopyOnWriteArrayList<Pair<String, String?>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                seenCookies += path to request.getHeader("Cookie")
                return when (path) {
                    "/video.mp4" -> MockResponse().setBody(Buffer().write(ByteArray(1024) { 0x01 }))
                    "/audio.m4a" -> MockResponse().setBody(Buffer().write(ByteArray(512) { 0x02 }))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val videoUrl = server.url("/video.mp4").toString()
        val audioUrl = server.url("/audio.m4a").toString()
        CookieManager.getInstance().setCookie(videoUrl, "SID=secret-yt-cookie")
        CookieManager.getInstance().flush()

        val manager = newManager()
        manager.startDownload(
            DownloadRequest(
                url = videoUrl,
                headers = emptyMap(),
                audioUrl = audioUrl,
                audioHeaders = emptyMap(),
                pageUrl = "https://www.youtube.com/watch?v=abc",
                fileName = "Clip (720p).mp4",
                mimeType = "video/mp4",
                title = "Clip",
                lookup = LookupSource(url = "https://www.youtube.com/watch?v=abc", usedSignIn = false, choice = "720p"),
            ),
        )

        assertTrue(awaitUntil { manager.downloads.value.singleOrNull()?.state == DownloadState.COMPLETED })
        assertEquals(setOf("/video.mp4", "/audio.m4a"), seenCookies.map { it.first }.toSet())
        assertTrue("WebView cookie leaked on split tracks: $seenCookies", seenCookies.all { it.second == null })
    }

    /** A file found by name is on a stranger's server: started, resumed, tried again or resumed after a restart. */
    @Test
    fun foundFileNeverSendsWebViewCookiesAcrossAllEntryPaths() {
        val seenCookies = CopyOnWriteArrayList<Pair<String, String?>>()
        val failNext = AtomicBoolean(false)
        val holdFirst = AtomicBoolean(true)
        val firstAsked = CountDownLatch(1)
        val pauseGate = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seenCookies += request.path.orEmpty() to request.getHeader("Cookie")
                if (failNext.getAndSet(false)) return MockResponse().setResponseCode(500)
                if (holdFirst.getAndSet(false)) {
                    firstAsked.countDown()
                    pauseGate.await(5, TimeUnit.SECONDS)
                }
                return MockResponse().setHeader("Content-Type", "video/mp4").setBody(Buffer().write(ByteArray(4096) { 7 }))
            }
        }
        server.start()
        val url = server.url("/films/Clip.mp4").toString()
        CookieManager.getInstance().setCookie(url, "sessionid=secret-webview-cookie")
        CookieManager.getInstance().flush()
        val request = FoundFile(name = "Clip.mp4", url = url, source = FileSource.ODCRAWLER, kind = null, score = 90)
            .toDownload()

        val manager = newManager()
        manager.startDownload(request)
        assertTrue(firstAsked.await(5, TimeUnit.SECONDS))
        val id = manager.downloads.value.single().id
        manager.pauseDownload(id)
        pauseGate.countDown()
        assertTrue(awaitUntil { manager.downloads.value.single().state == DownloadState.PAUSED })

        failNext.set(true)
        manager.resumeDownload(id)
        assertTrue(awaitUntil { manager.downloads.value.single().state == DownloadState.FAILED })
        val askedBeforeTryAgain = seenCookies.size
        manager.resumeDownload(id)
        assertTrue(awaitUntil { manager.downloads.value.single().state == DownloadState.COMPLETED })
        assertTrue("Try again asks the server", seenCookies.size > askedBeforeTryAgain)

        // The app is closed mid-download and opened again.
        val interrupted = DownloadTask(
            id = 99L,
            url = url,
            pageUrl = null,
            fileName = "AfterRestart.mp4",
            mimeType = "video/mp4",
            state = DownloadState.DOWNLOADING,
            requestHeaders = request.headers,
        )
        runBlocking { dao.insert(com.chaya.app.database.DownloadEntity.fromTask(interrupted)) }
        val restarted = newManager()
        assertTrue(awaitUntil { restarted.downloads.value.any { it.id == 99L && it.state == DownloadState.PAUSED } })
        val askedBeforeRestart = seenCookies.size
        restarted.resumeDownload(99L)
        assertTrue(awaitUntil { restarted.downloads.value.any { it.id == 99L && it.state == DownloadState.COMPLETED } })
        assertTrue("the resume after a restart asks the server", seenCookies.size > askedBeforeRestart)

        assertTrue("a stranger's server got the browser's cookie: $seenCookies", seenCookies.all { it.second == null })
    }

    @Test
    fun browserPageDirectDownloadStillSendsWebViewCookies() {
        val seenCookies = CopyOnWriteArrayList<String?>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seenCookies += request.getHeader("Cookie")
                return MockResponse().setBody(Buffer().write(ByteArray(1024) { 0x05 }))
            }
        }
        server.start()

        val url = server.url("/clip.mp4").toString()
        CookieManager.getInstance().setCookie(url, "auth=browser-session")
        CookieManager.getInstance().flush()

        val manager = newManager()
        manager.startDownload(
            DetectedMedia(
                url = url,
                pageUrl = server.url("/watch").toString(),
                mimeType = "video/mp4",
                source = DetectionSource.NETWORK,
            ),
        )

        assertTrue(awaitUntil { manager.downloads.value.singleOrNull()?.state == DownloadState.COMPLETED })
        assertTrue("browser download must send its WebView cookie: $seenCookies", seenCookies.all { it == "auth=browser-session" })
    }

    // ------------------------------------------------------------------ //
    // 2. Unconsented platform-link HLS and DASH streams (all entry paths)
    // ------------------------------------------------------------------ //

    @Test
    fun unconsentedPlatformHlsStreamSendsNoCookiesAcrossStartRedirectResumeTryAgainRestartAndPlayback() {
        val cdnServer = MockWebServer().also { extraServers += it }
        val redirectServer = MockWebServer().also { extraServers += it }
        val recorded = CopyOnWriteArrayList<Triple<String, String?, String?>>() // (host+path, Cookie, User-Agent)
        val recordedReferers = CopyOnWriteArrayList<String?>()
        val failMasterOnce = AtomicBoolean(true)

        redirectServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recorded += Triple("redirect${request.path}", request.getHeader("Cookie"), request.getHeader("User-Agent"))
                recordedReferers += request.getHeader("Referer")
                return MockResponse()
                    .setHeader("Content-Type", "video/mp2t")
                    .setBody(Buffer().write(ByteArray(SEGMENT_BYTES) { 0x47 }))
            }
        }
        redirectServer.start()
        val redirectTargetUrl = redirectServer.url("/final-seg1.ts").toString()

        cdnServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                recorded += Triple("cdn$path", request.getHeader("Cookie"), request.getHeader("User-Agent"))
                recordedReferers += request.getHeader("Referer")
                return when (path) {
                    "/seg0.ts" -> MockResponse()
                        .setHeader("Content-Type", "video/mp2t")
                        .setBody(Buffer().write(ByteArray(SEGMENT_BYTES) { 0x47 }))
                    "/seg1.ts" -> MockResponse()
                        .setResponseCode(302)
                        .addHeader("Location", redirectTargetUrl)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        cdnServer.start()
        val cdnPrefix = cdnServer.url("/").toString()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                recorded += Triple("origin$path", request.getHeader("Cookie"), request.getHeader("User-Agent"))
                recordedReferers += request.getHeader("Referer")
                if (path == "/master.m3u8" && failMasterOnce.getAndSet(false)) {
                    return MockResponse().setResponseCode(500)
                }
                return hlsResponse(path.substringBefore('?'), segmentUrlPrefix = cdnPrefix)
            }
        }
        server.start()

        val manifestUrl = server.url("/master.m3u8").toString()
        CookieManager.getInstance().setCookie(manifestUrl, "sid=origin-secret")
        CookieManager.getInstance().setCookie(cdnPrefix, "sid=cdn-secret")
        CookieManager.getInstance().setCookie(redirectTargetUrl, "sid=redirect-secret")
        CookieManager.getInstance().flush()

        val manager = newManager()
        val media = DetectedMedia(
            url = manifestUrl,
            pageUrl = "https://www.youtube.com/watch?v=hls1",
            mimeType = "application/x-mpegURL",
            source = DetectionSource.MANIFEST,
            suggestedName = "Platform HLS (720p)",
            title = "Platform HLS",
            qualityHeight = 720,
        )
        val lookup = LookupSource(
            url = "https://www.youtube.com/watch?v=hls1",
            usedSignIn = false,
            choice = "720p",
            picture = TrackIdentity(formatId = "hls-720"),
        )
        val engineHeaders = mapOf(
            "User-Agent" to "EngineUA/2.0",
            "Referer" to "https://player.example/embed",
        )

        // First start (fails once on 500 -> FAILED, then Try again succeeds).
        manager.startDownload(
            media = media,
            subtitles = null,
            lookup = lookup,
            requestHeaders = engineHeaders,
        )
        assertTrue(awaitUntil { manager.downloads.value.size == 1 })
        val taskId = manager.downloads.value.single().id

        // Pause & resume while underway or wait for failure and Try again.
        // Note: Media3 retries 500 internally on first start; after it completes or fails, verify no cookies.
        assertTrue(
            "stream never finished: ${manager.downloads.value}",
            awaitUntil {
                val s = manager.downloads.value.single().state
                s == DownloadState.COMPLETED || s == DownloadState.FAILED
            },
        )
        if (manager.downloads.value.single().state == DownloadState.FAILED) {
            // Try again path.
            manager.resumeDownload(taskId)
            assertTrue(awaitUntil { manager.downloads.value.single().state == DownloadState.COMPLETED })
        }

        // Verify persisted lookup and requestHeaders survived Room round-trip.
        val persisted = runBlocking { dao.getById(taskId) }!!.toTask()
        assertEquals(lookup, persisted.lookup)
        assertEquals(engineHeaders, persisted.requestHeaders)

        // Verify cached playback (streamPlaybackFor) routes to cookie-free downloader and uses engine headers.
        val playback = checkNotNull(manager.streamPlaybackFor(taskId))
        val uncachedUrl = server.url("/master.m3u8?playback=1").toString()
        val ds = playback.factory.createDataSource()
        try {
            ds.open(DataSpec.Builder().setUri(uncachedUrl).build())
        } finally {
            ds.close()
        }

        // Simulate app restart with a paused stream in Room and resume it.
        manager.releaseStreamDownloaders()
        val restartId = 55L
        val pausedAfterRestart = DownloadTask(
            id = restartId,
            url = manifestUrl,
            pageUrl = "https://www.youtube.com/watch?v=hls1",
            fileName = "Platform HLS Restart.mp4",
            mimeType = "application/x-mpegURL",
            state = DownloadState.DOWNLOADING,
            requestHeaders = engineHeaders,
            lookup = lookup,
        )
        runBlocking { dao.insert(com.chaya.app.database.DownloadEntity.fromTask(pausedAfterRestart)) }
        val restarted = newManager()
        assertTrue(awaitUntil { restarted.downloads.value.any { it.id == restartId && it.state == DownloadState.PAUSED } })
        restarted.resumeDownload(restartId)
        assertTrue(awaitUntil { restarted.downloads.value.any { it.id == restartId && it.state == DownloadState.COMPLETED } })

        // Pause & resume on a fresh task.
        restarted.pauseDownload(restartId) // already completed, no-op; verify all recorded requests had zero cookies.
        assertTrue("expected manifest, playlist, cdn, and redirect requests: $recorded", recorded.any { it.first == "origin/master.m3u8" })
        assertTrue("expected variant playlist request: $recorded", recorded.any { it.first == "origin/low/index.m3u8" })
        assertTrue("expected CDN segment request: $recorded", recorded.any { it.first == "cdn/seg0.ts" })
        assertTrue("expected redirect target request: $recorded", recorded.any { it.first == "redirect/final-seg1.ts" })
        assertTrue("expected playback request: $recorded", recorded.any { it.first == "origin/master.m3u8?playback=1" })
        assertTrue("WebView cookie leaked on unconsented HLS stream: $recorded", recorded.all { it.second == null })
        assertTrue("Engine User-Agent not forwarded: $recorded", recorded.all { it.third == "EngineUA/2.0" })
        assertTrue("Engine Referer not forwarded: $recordedReferers", recordedReferers.all { it == "https://player.example/embed" })
    }

    @Test
    fun unconsentedPlatformDashStreamSendsNoCookiesAndFallsBackToPageReferer() {
        val recorded = CopyOnWriteArrayList<Triple<String, String?, String?>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                recorded += Triple(path, request.getHeader("Cookie"), request.getHeader("Referer"))
                return dashResponse(path)
            }
        }
        server.start()

        val dashUrl = server.url("/manifest.mpd").toString()
        CookieManager.getInstance().setCookie(dashUrl, "sid=dash-secret")
        CookieManager.getInstance().flush()

        val manager = newManager()
        manager.startDownload(
            media = DetectedMedia(
                url = dashUrl,
                pageUrl = "https://www.youtube.com/watch?v=dash1",
                mimeType = "application/dash+xml",
                source = DetectionSource.MANIFEST,
                suggestedName = "Platform DASH (360p)",
                title = "Platform DASH",
                qualityHeight = 360,
            ),
            subtitles = null,
            lookup = LookupSource(url = "https://www.youtube.com/watch?v=dash1", usedSignIn = false, choice = "360p"),
            requestHeaders = emptyMap(),
        )

        assertTrue(awaitUntil { manager.downloads.value.singleOrNull()?.state == DownloadState.COMPLETED })
        assertTrue("expected manifest and segment: $recorded", recorded.map { it.first }.toSet().containsAll(setOf("/manifest.mpd", "/seg.mp4")))
        assertTrue("WebView cookie leaked on DASH stream: $recorded", recorded.all { it.second == null })
        assertTrue("fallback Referer missing on DASH stream: $recorded", recorded.all { it.third == "https://www.youtube.com/watch?v=dash1" })
    }

    @Test
    fun unconsentedPlatformHlsStreamSendsNoCookiesAcrossPauseResumeAndTryAgain() {
        val recordedCookies = CopyOnWriteArrayList<Pair<String, String?>>()
        val segReached = CountDownLatch(1)
        val segRelease = CountDownLatch(1)
        val holdFirstSeg = AtomicBoolean(true)
        val failAll = AtomicBoolean(false)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                recordedCookies += path to request.getHeader("Cookie")
                if (failAll.get()) return MockResponse().setResponseCode(403)
                val normalized = path.removePrefix("/retry")
                if (normalized == "/low/seg0.ts" && holdFirstSeg.getAndSet(false)) {
                    segReached.countDown()
                    segRelease.await(5, TimeUnit.SECONDS)
                }
                return hlsResponse(normalized)
            }
        }
        server.start()

        val manifestUrl = server.url("/master.m3u8").toString()
        CookieManager.getInstance().setCookie(manifestUrl, "sid=pause-retry-secret")
        CookieManager.getInstance().flush()

        val manager = newManager()
        val media = DetectedMedia(
            url = manifestUrl,
            pageUrl = "https://www.youtube.com/watch?v=pause1",
            mimeType = "application/x-mpegURL",
            source = DetectionSource.MANIFEST,
            suggestedName = "Pause Resume HLS",
        )
        val lookup = LookupSource(url = "https://www.youtube.com/watch?v=pause1", usedSignIn = false, choice = "720p")

        // 1) Mid-flight pause and resume.
        manager.startDownload(media = media, subtitles = null, lookup = lookup, requestHeaders = emptyMap())
        assertTrue("segment request never arrived", segReached.await(10, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        val pauseTaskId = manager.downloads.value.single().id
        manager.pauseDownload(pauseTaskId)
        segRelease.countDown()
        assertTrue("stream never paused", awaitUntil { manager.downloads.value.single().state == DownloadState.PAUSED })

        manager.resumeDownload(pauseTaskId)
        assertTrue("stream never completed after resume", awaitUntil { manager.downloads.value.single().state == DownloadState.COMPLETED })

        // 2) Failure followed by explicit Try again (distinct URL so it is not served from the first stream's cache).
        failAll.set(true)
        manager.startDownload(
            media = media.copy(
                url = server.url("/retry/master.m3u8").toString(),
                suggestedName = "Try Again HLS",
            ),
            subtitles = null,
            lookup = lookup,
            requestHeaders = emptyMap(),
        )
        assertTrue(awaitUntil { manager.downloads.value.size == 2 })
        val retryTaskId = manager.downloads.value.first { it.id != pauseTaskId }.id
        // Wait for Media3 to fail the 403 download.
        assertTrue(
            "stream never failed on 403",
            awaitUntil { manager.downloads.value.first { it.id == retryTaskId }.state == DownloadState.FAILED },
        )

        failAll.set(false)
        manager.resumeDownload(retryTaskId)
        assertTrue(
            "stream never completed after Try again",
            awaitUntil { manager.downloads.value.first { it.id == retryTaskId }.state == DownloadState.COMPLETED },
        )

        assertTrue("expected recorded requests", recordedCookies.isNotEmpty())
        assertTrue("WebView cookie leaked during pause/resume/Try again: $recordedCookies", recordedCookies.all { it.second == null })
    }

    // ------------------------------------------------------------------ //
    // 3. Concurrent browser-page stream + unconsented platform stream on same origin
    // ------------------------------------------------------------------ //

    @Test
    fun concurrentBrowserAndPlatformStreamsOnSameOriginKeepSeparateCookiePolicies() {
        val browserCookiesSeen = CopyOnWriteArrayList<Pair<String, String?>>()
        val platformCookiesSeen = CopyOnWriteArrayList<Pair<String, String?>>()
        val bothArrived = CountDownLatch(2)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val cookie = request.getHeader("Cookie")
                if (path.startsWith("/browser/")) {
                    browserCookiesSeen += path to cookie
                    if (path == "/browser/master.m3u8") {
                        bothArrived.countDown()
                        bothArrived.await(5, TimeUnit.SECONDS)
                    }
                    return hlsResponse(path.removePrefix("/browser"))
                }
                if (path.startsWith("/platform/")) {
                    platformCookiesSeen += path to cookie
                    if (path == "/platform/master.m3u8") {
                        bothArrived.countDown()
                        bothArrived.await(5, TimeUnit.SECONDS)
                    }
                    return hlsResponse(path.removePrefix("/platform"))
                }
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()

        val originUrl = server.url("/").toString()
        CookieManager.getInstance().setCookie(originUrl, "session=same-origin-browser-cookie")
        CookieManager.getInstance().flush()

        val manager = newManager()

        // Browser-page stream (lookup == null) on the same origin.
        manager.startDownload(
            DetectedMedia(
                url = server.url("/browser/master.m3u8").toString(),
                pageUrl = server.url("/watch").toString(),
                mimeType = "application/x-mpegURL",
                source = DetectionSource.MANIFEST,
                suggestedName = "Browser Stream",
            ),
        )

        // Unconsented platform-link stream (lookup.usedSignIn == false) on the exact same origin.
        manager.startDownload(
            media = DetectedMedia(
                url = server.url("/platform/master.m3u8").toString(),
                pageUrl = "https://www.youtube.com/watch?v=concurrent",
                mimeType = "application/x-mpegURL",
                source = DetectionSource.MANIFEST,
                suggestedName = "Platform Stream",
            ),
            subtitles = null,
            lookup = LookupSource(url = "https://www.youtube.com/watch?v=concurrent", usedSignIn = false, choice = "720p"),
            requestHeaders = mapOf("User-Agent" to "PlatformUA/1.0"),
        )

        assertTrue(
            "both streams should complete: ${manager.downloads.value}",
            awaitUntil {
                manager.downloads.value.size == 2 &&
                    manager.downloads.value.all { it.state == DownloadState.COMPLETED }
            },
        )

        assertTrue("browser stream requests missing", browserCookiesSeen.isNotEmpty())
        assertTrue(
            "browser stream must receive WebView cookie on every request: $browserCookiesSeen",
            browserCookiesSeen.all { it.second == "session=same-origin-browser-cookie" },
        )
        assertTrue("platform stream requests missing", platformCookiesSeen.isNotEmpty())
        assertTrue(
            "platform stream must never receive WebView cookie: $platformCookiesSeen",
            platformCookiesSeen.all { it.second == null },
        )
    }

    // ------------------------------------------------------------------ //
    // 4. Consented platform-link stream (usedSignIn = true) keeps browser cookies
    // ------------------------------------------------------------------ //

    @Test
    fun deniedUnconsentedPlatformStreamLooksUpAgainOnTryAgainAndStaysCookieFree() {
        val recorded = CopyOnWriteArrayList<Pair<String, String?>>() // (path, Cookie)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                recorded += path to request.getHeader("Cookie")
                return when {
                    // The address the first lookup gave has expired: the site refuses it every time.
                    path.startsWith("/expired/") -> MockResponse().setResponseCode(403)
                    path.startsWith("/fresh/") -> hlsResponse(path.removePrefix("/fresh"))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val expiredUrl = server.url("/expired/master.m3u8").toString()
        val freshUrl = server.url("/fresh/master.m3u8").toString()
        CookieManager.getInstance().setCookie(expiredUrl, "sid=origin-secret")
        CookieManager.getInstance().flush()

        val lookup = LookupSource(
            url = "https://www.youtube.com/watch?v=denied",
            usedSignIn = false,
            choice = "720p",
            picture = TrackIdentity(formatId = "hls-720"),
        )
        val freshIdentity = TrackIdentity(formatId = "hls-720", version = "fresh")
        val lookups = CopyOnWriteArrayList<LookupSource>()
        val relookup = object : Relookup {
            // What finds a plain file never answers with a stream, so a stream that asked it would stay expired.
            override suspend fun find(source: LookupSource, wantSound: Boolean): FreshTracks? = null

            override suspend fun findStream(source: LookupSource): FreshTracks {
                lookups += source
                return FreshTracks(
                    picture = FreshTrack(url = freshUrl, headers = mapOf("User-Agent" to "EngineUA/3.0"), identity = freshIdentity),
                    sound = null,
                )
            }
        }
        val manager = newManager(relookup = relookup)
        manager.startDownload(
            media = DetectedMedia(
                url = expiredUrl,
                pageUrl = "https://www.youtube.com/watch?v=denied",
                mimeType = "application/x-mpegURL",
                source = DetectionSource.MANIFEST,
                suggestedName = "Denied HLS (720p)",
                title = "Denied HLS",
            ),
            subtitles = null,
            lookup = lookup,
            requestHeaders = mapOf("User-Agent" to "EngineUA/2.0"),
        )
        assertTrue(awaitUntil { manager.downloads.value.size == 1 })
        val taskId = manager.downloads.value.single().id

        // Media3 gives up on the refused address: the download fails as a denial, with Try again offered.
        assertTrue(
            "refused stream never failed: ${manager.downloads.value}",
            awaitUntil { manager.downloads.value.single().state == DownloadState.FAILED },
        )
        val failed = manager.downloads.value.single()
        assertTrue("a 403 on a stream must read as a denial: ${failed.error}", failed.error?.isDenied == true)
        assertTrue(failed.canTryAgain)
        assertTrue("nothing is looked up before Try again: $lookups", lookups.isEmpty())
        val refusedBefore = recorded.count { it.first.startsWith("/expired/") }

        // Try again: the link is looked up again and the stream restarts on the fresh address.
        manager.resumeDownload(taskId)
        assertTrue(
            "stream never completed after Try again: ${manager.downloads.value}",
            awaitUntil { manager.downloads.value.single().state == DownloadState.COMPLETED },
        )
        assertEquals(listOf(lookup), lookups)
        assertEquals(
            "Try again must not ask the expired address again: $recorded",
            refusedBefore,
            recorded.count { it.first.startsWith("/expired/") },
        )
        assertTrue("expected the fresh manifest: $recorded", recorded.any { it.first == "/fresh/master.m3u8" })
        assertTrue("expected fresh segments: $recorded", recorded.any { it.first.startsWith("/fresh/low/seg") })
        assertTrue("WebView cookie leaked on unconsented stream: $recorded", recorded.all { it.second == null })

        // The fresh address, headers and identity are what Room keeps, and the lookup stays unconsented.
        val persisted = runBlocking { dao.getById(taskId) }!!.toTask()
        assertEquals(freshUrl, persisted.url)
        assertEquals(mapOf("User-Agent" to "EngineUA/3.0"), persisted.requestHeaders)
        assertEquals(lookup.copy(picture = freshIdentity), persisted.lookup)
    }

    @Test
    fun consentedPlatformStreamSendsWebViewCookies() {
        val seenCookies = CopyOnWriteArrayList<Pair<String, String?>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                seenCookies += path to request.getHeader("Cookie")
                return hlsResponse(path)
            }
        }
        server.start()

        val manifestUrl = server.url("/master.m3u8").toString()
        CookieManager.getInstance().setCookie(manifestUrl, "session=consented-cookie")
        CookieManager.getInstance().flush()

        val manager = newManager()
        manager.startDownload(
            media = DetectedMedia(
                url = manifestUrl,
                pageUrl = "https://www.instagram.com/reel/abc/",
                mimeType = "application/x-mpegURL",
                source = DetectionSource.MANIFEST,
                suggestedName = "Signed-in Reel",
            ),
            subtitles = null,
            lookup = LookupSource(url = "https://www.instagram.com/reel/abc/", usedSignIn = true, choice = "720p"),
            requestHeaders = mapOf("User-Agent" to "EngineUA/1.0"),
        )

        assertTrue(awaitUntil { manager.downloads.value.singleOrNull()?.state == DownloadState.COMPLETED })
        assertTrue("consented platform stream must send WebView cookies: $seenCookies", seenCookies.isNotEmpty() && seenCookies.all { it.second == "session=consented-cookie" })
    }

    // ------------------------------------------------------------------ //
    // 5. MP4 export routing & deletion for both StreamDownloader instances
    // ------------------------------------------------------------------ //

    @Test
    fun exportRoutingAndDeletionWorkForBothBrowserAndCookieFreeStreamDownloaders() {
        val requestCount = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestCount.incrementAndGet()
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/a/") -> hlsResponse(path.removePrefix("/a"))
                    path.startsWith("/b/") -> hlsResponse(path.removePrefix("/b"))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        // Use real Media3StreamExporter (streamExporter = null) so cachedBytes(id) queries the routed StreamDownloader.
        val manager = newManager(streamExporter = null)

        // Start one browser stream and one unconsented platform stream.
        manager.startDownload(
            DetectedMedia(
                url = server.url("/a/master.m3u8").toString(),
                pageUrl = server.url("/page").toString(),
                mimeType = "application/x-mpegURL",
                source = DetectionSource.MANIFEST,
                suggestedName = "Browser Clip",
            ),
        )
        manager.startDownload(
            media = DetectedMedia(
                url = server.url("/b/master.m3u8").toString(),
                pageUrl = "https://www.youtube.com/watch?v=exp1",
                mimeType = "application/x-mpegURL",
                source = DetectionSource.MANIFEST,
                suggestedName = "Platform Clip",
            ),
            subtitles = null,
            lookup = LookupSource(url = "https://www.youtube.com/watch?v=exp1", usedSignIn = false, choice = "720p"),
            requestHeaders = emptyMap(),
        )

        // Both streams finish downloading; on Robolectric Transformer cannot mux so they stay COMPLETED in cache,
        // and critically NEITHER gets "not all of it is downloaded" (which would mean Media3StreamExporter looked
        // in the wrong StreamDownloader cache/index!).
        assertTrue(
            "both streams should reach COMPLETED: ${manager.downloads.value}",
            awaitUntil {
                manager.downloads.value.size == 2 &&
                    manager.downloads.value.all { it.state == DownloadState.COMPLETED }
            },
        )
        val browserTask = manager.downloads.value.single { it.lookup == null }
        val platformTask = manager.downloads.value.single { it.lookup != null }

        assertFalse(
            "browser stream exporter missed its cache: ${browserTask.saveNote}",
            browserTask.saveNote?.contains("not all of it is downloaded") == true,
        )
        assertFalse(
            "platform stream exporter missed its engine cache: ${platformTask.saveNote}",
            platformTask.saveNote?.contains("not all of it is downloaded") == true,
        )

        // Verify distinct cache directories exist on disk.
        assertTrue(File(context.cacheDir, StreamDownloader.DEFAULT_CACHE_DIR_NAME).isDirectory)
        assertTrue(File(context.cacheDir, StreamDownloader.ENGINE_CACHE_DIR_NAME).isDirectory)

        // Deleting the platform stream removes it without affecting the browser stream.
        manager.deleteTask(platformTask.id)
        assertTrue(awaitUntil { manager.downloads.value.size == 1 })
        assertEquals(browserTask.id, manager.downloads.value.single().id)

        // Deleting the browser stream removes it too.
        manager.deleteTask(browserTask.id)
        assertTrue(awaitUntil { manager.downloads.value.isEmpty() })

        // Verify the Media3 download indices are both empty after deletion.
        manager.releaseStreamDownloaders()
        val browserCheck = StreamDownloader(context, object : StreamDownloader.Listener {
            override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
            override fun onStreamCompleted(taskId: Long) = Unit
            override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
            override fun onStreamPaused(taskId: Long, run: Long) = Unit
        })
        val engineCheck = StreamDownloader(
            context = context,
            listener = object : StreamDownloader.Listener {
                override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
                override fun onStreamCompleted(taskId: Long) = Unit
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
                override fun onStreamPaused(taskId: Long, run: Long) = Unit
            },
            cookiesFor = { null },
            cacheDirName = StreamDownloader.ENGINE_CACHE_DIR_NAME,
            indexName = StreamDownloader.ENGINE_INDEX_NAME,
        )
        try {
            assertNull("browser stream was not removed from Media3 index", browserCheck.completedDownload(browserTask.id))
            assertNull("platform stream was not removed from engine Media3 index", engineCheck.completedDownload(platformTask.id))
            assertEquals(0, browserCheck.downloadManager.currentDownloads.size)
            assertEquals(0, engineCheck.downloadManager.currentDownloads.size)
        } finally {
            browserCheck.release()
            engineCheck.release()
        }
    }

    private companion object {
        const val SEGMENT_BYTES = 4096
    }
}
