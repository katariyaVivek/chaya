package com.chaya.app.download

import android.content.Context
import androidx.room.Room
import com.chaya.app.ChayaApplication
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.DownloadDao
import com.chaya.app.database.DownloadEntity
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies process-scoped ConnectivityManager auto-resume across HTTP (real HttpDownloader + MockWebServer),
 * engine-resolved (including 401/403 address refresh after an outage), archive (pausing fixed-timer retries),
 * and stream pipelines, plus manual pause/cancel override, restore behavior, non-network error guardrails,
 * and DownloadService's bounded offline grace window.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadManagerNetworkResumeTest {

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class FakeNetworkMonitor(initialOnline: Boolean = true) : NetworkMonitor {
        private val _isOnline = MutableStateFlow(initialOnline)
        private val _lastObserved = MutableStateFlow<Boolean?>(null)
        private val collectors = AtomicInteger(0)

        /** Until this is completed, being online is told to nobody: a phone too busy to pass it on in time. */
        var tellOnline: CompletableDeferred<Unit> = CompletableDeferred(Unit)

        override val isOnline: StateFlow<Boolean> = object : StateFlow<Boolean> by _isOnline.asStateFlow() {
            override suspend fun collect(collector: FlowCollector<Boolean>): Nothing {
                collectors.incrementAndGet()
                try {
                    _isOnline.collect { value ->
                        if (value) tellOnline.await()
                        collector.emit(value)
                        _lastObserved.value = value
                    }
                } finally {
                    collectors.decrementAndGet()
                }
            }
        }

        fun setOnline(online: Boolean) {
            _isOnline.value = online
        }

        suspend fun awaitObserved(expected: Boolean, timeoutMs: Long = 10_000L) {
            withTimeout(timeoutMs) {
                _lastObserved.first { it == expected }
            }
        }

        suspend fun awaitCollectors(atLeast: Int, timeoutMs: Long = 10_000L) {
            withTimeout(timeoutMs) {
                while (collectors.get() < atLeast) delay(10)
            }
        }
    }

    private class ScriptedDownloader(
        var onStart: (taskId: Long, url: String, saveFile: File, fromBytes: Long) -> Result<File>,
    ) : MediaDownloader {
        val starts = CopyOnWriteArrayList<String>()
        val cancelled = CopyOnWriteArrayList<Long>()
        var onCompleteDelivered: (() -> Unit)? = null

        override fun start(
            taskId: Long,
            url: String,
            saveFile: File,
            userAgent: String?,
            cookies: String?,
            referer: String?,
            fromBytes: Long,
            onMeta: ((String?) -> Unit)?,
            onProgress: (Long, Long?) -> Unit,
            onComplete: (Result<File>) -> Unit,
        ) {
            starts += url
            val result = onStart(taskId, url, saveFile, fromBytes)
            onComplete(result)
            onCompleteDelivered?.invoke()
        }

        override fun cancel(taskId: Long) {
            cancelled += taskId
        }

        override fun holdsSameBytes(
            url: String,
            saveFile: File,
            userAgent: String?,
            cookies: String?,
            referer: String?,
            expectedTotal: Long?,
        ): Boolean = true
    }

    private class FakeLister(val entries: List<Pair<String, String>>) : ArchiveLister {
        val calls = AtomicInteger(0)
        override suspend fun list(source: String, list: File, stop: File, onFound: (Int) -> Unit) {
            calls.incrementAndGet()
            list.writeText(entries.joinToString("\n") { (name, url) -> """{"name": "$name", "url": "$url", "http_headers": {}}""" })
            onFound(entries.size)
        }
    }

    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private lateinit var dao: DownloadDao
    private val managers = mutableListOf<DownloadManager>()
    private val servers = mutableListOf<MockWebServer>()

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "downloads").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.downloadDao()
        DownloadService.offlineGraceMillis = DownloadService.OFFLINE_GRACE_WINDOW_MILLIS
    }

    @After
    fun tearDown() {
        DownloadService.offlineGraceMillis = DownloadService.OFFLINE_GRACE_WINDOW_MILLIS
        runBlocking {
            managers.forEach {
                it.drainBackgroundWork()
                it.releaseStreamDownloaders()
            }
        }
        servers.forEach { runCatching { it.shutdown() } }
        db.close()
    }

    private fun newManager(
        downloader: MediaDownloader,
        networkMonitor: NetworkMonitor,
        archiveLister: ArchiveLister? = null,
        archiveRetryDelaysMillis: List<Long> = listOf(20L, 20L, 20L),
        relookup: Relookup? = null,
        merger: MediaMerger = object : MediaMerger {
            override fun merge(picture: File, sound: File, output: File, container: JoinContainer) {
                output.writeBytes(picture.readBytes() + sound.readBytes())
            }
        },
        freeBytes: (File) -> Long = { Long.MAX_VALUE },
    ): DownloadManager = DownloadManager(
        context = context,
        dao = dao,
        downloader = downloader,
        merger = merger,
        freeBytes = freeBytes,
        archiveLister = archiveLister,
        archiveRetryDelaysMillis = archiveRetryDelaysMillis,
        relookup = relookup,
        networkMonitor = networkMonitor,
    ).also { managers += it }

    private suspend fun awaitTask(
        manager: DownloadManager,
        id: Long = 1L,
        timeoutMs: Long = 10_000L,
        predicate: (DownloadTask) -> Boolean,
    ): DownloadTask {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            manager.downloads.value.firstOrNull { it.id == id }?.takeIf(predicate)?.let { return it }
            delay(20)
        }
        val current = manager.downloads.value.firstOrNull { it.id == id }
        throw AssertionError("Timed out waiting for task $id; last state=$current")
    }

    @Test
    fun `HTTP download drops mid-transfer to WAITING_FOR_NETWORK and auto-resumes from partial bytes via MockWebServer`() =
        runBlocking {
            val payload = ByteArray(16_384) { i -> (i % 251).toByte() }
            val firstHalf = payload.copyOfRange(0, 8_192)
            val secondHalf = payload.copyOfRange(8_192, payload.size)
            val attempt = AtomicInteger(0)
            val rangeHeaders = CopyOnWriteArrayList<String?>()

            val monitor = FakeNetworkMonitor(initialOnline = true)
            val server = MockWebServer().also { servers += it }
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    rangeHeaders += request.getHeader("Range")
                    val n = attempt.incrementAndGet()
                    // The phone loses its connection as the first answer stalls.
                    if (n == 1) monitor.setOnline(false)
                    return if (n == 1) {
                        // Send first half, then stall so client hits SocketTimeoutException (like losing signal in a tunnel).
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Length", payload.size)
                            .setHeader("Accept-Ranges", "bytes")
                            .setBody(Buffer().write(payload))
                            .throttleBody(firstHalf.size.toLong(), 5, TimeUnit.SECONDS)
                    } else {
                        val range = request.getHeader("Range")
                        if (range != null && range.startsWith("bytes=")) {
                            val start = range.removePrefix("bytes=").substringBefore("-").toInt()
                            val slice = payload.copyOfRange(start, payload.size)
                            MockResponse()
                                .setResponseCode(206)
                                .setHeader("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                                .setHeader("Content-Length", slice.size)
                                .setBody(Buffer().write(slice))
                        } else {
                            MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Length", payload.size)
                                .setBody(Buffer().write(payload))
                        }
                    }
                }
            }
            server.start()

            val shortTimeoutClient = OkHttpClient.Builder()
                .readTimeout(400, TimeUnit.MILLISECONDS)
                .connectTimeout(2, TimeUnit.SECONDS)
                .build()
            val manager = newManager(
                downloader = HttpDownloader(client = shortTimeoutClient, piecesAtOnce = 1),
                networkMonitor = monitor,
            )
            manager.restore()

            val url = server.url("/video.mp4").toString()
            manager.startDownload(
                DetectedMedia(
                    url = url,
                    mimeType = "video/mp4",
                    pageUrl = "https://example.com/watch",
                    title = "Commute Video",
                    source = DetectionSource.NETWORK,
                )
            )

            // Wait for network drop to move task into WAITING_FOR_NETWORK with partial bytes saved.
            val waiting = awaitTask(manager) { it.state == DownloadState.WAITING_FOR_NETWORK }
            assertNull("waiting task must not carry a failure error", waiting.error)
            assertTrue("partial bytes must be preserved", waiting.downloadedBytes > 0L)
            assertTrue("partial file must remain on disk", File(waiting.filePath!!).length() > 0L)

            // Simulate offline -> online recovery once networkJob has observed the offline edge.
            monitor.awaitObserved(false)
            monitor.setOnline(true)

            val done = awaitTask(manager) { it.state == DownloadState.COMPLETED }
            assertArrayEquals(payload, File(done.filePath!!).readBytes())
            assertTrue("resume request must use Range header", rangeHeaders.any { it != null && it.startsWith("bytes=") })
            assertEquals(secondHalf.size + firstHalf.size, File(done.filePath).length().toInt())
        }

    @Test
    fun `hearing late of a connection that is gone again does not start a waiting download`() = runBlocking {
        val monitor = FakeNetworkMonitor(initialOnline = true)
        monitor.tellOnline = CompletableDeferred()
        val downloader = ScriptedDownloader { _, _, saveFile, _ ->
            saveFile.writeText("partial")
            monitor.setOnline(false)
            Result.failure(SocketTimeoutException("network lost"))
        }
        val manager = newManager(downloader = downloader, networkMonitor = monitor)
        manager.restore()
        monitor.awaitCollectors(1)
        manager.startDownload(
            DetectedMedia(
                url = "https://cdn.example.com/clip.mp4",
                mimeType = "video/mp4",
                pageUrl = "https://example.com",
                source = DetectionSource.NETWORK,
            )
        )
        awaitTask(manager) { it.state == DownloadState.WAITING_FOR_NETWORK }

        // Only now is it told of the connection it started with, which is lost by then.
        monitor.tellOnline.complete(Unit)
        monitor.awaitObserved(false)
        manager.drainBackgroundWork()

        assertEquals(DownloadState.WAITING_FOR_NETWORK, manager.downloads.value.single().state)
        assertEquals("started without a connection", 1, downloader.starts.size)
    }

    @Test
    fun `manual pause on WAITING_FOR_NETWORK prevents auto-resume when connectivity returns`() = runBlocking {
        val monitor = FakeNetworkMonitor(initialOnline = true)
        val downloader = ScriptedDownloader { _, _, saveFile, _ ->
            saveFile.writeText("partial")
            monitor.setOnline(false)
            Result.failure(SocketTimeoutException("network lost"))
        }
        val manager = newManager(downloader = downloader, networkMonitor = monitor)
        manager.restore()

        manager.startDownload(
            DetectedMedia(
                url = "https://cdn.example.com/clip.mp4",
                mimeType = "video/mp4",
                pageUrl = "https://example.com",
                source = DetectionSource.NETWORK,
            )
        )

        awaitTask(manager) { it.state == DownloadState.WAITING_FOR_NETWORK }
        monitor.awaitObserved(false)

        // User explicitly pauses while waiting.
        manager.pauseDownload(1L)
        val paused = awaitTask(manager) { it.state == DownloadState.PAUSED }
        assertEquals(7L, paused.downloadedBytes)

        // Connectivity returns: manually paused download MUST NOT auto-resume.
        monitor.setOnline(true)
        monitor.awaitObserved(true)
        manager.drainBackgroundWork()

        assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)
        assertEquals("downloader must not be called again after manual pause", 1, downloader.starts.size)
    }

    @Test
    fun `cancel on WAITING_FOR_NETWORK moves task to CANCELLED and prevents auto-resume`() = runBlocking {
        val monitor = FakeNetworkMonitor(initialOnline = true)
        val downloader = ScriptedDownloader { _, _, _, _ ->
            monitor.setOnline(false)
            Result.failure(SocketTimeoutException("offline"))
        }
        val manager = newManager(downloader = downloader, networkMonitor = monitor)
        manager.restore()

        manager.startDownload(
            DetectedMedia(
                url = "https://cdn.example.com/clip.mp4",
                mimeType = "video/mp4",
                pageUrl = "https://example.com",
                source = DetectionSource.NETWORK,
            )
        )

        awaitTask(manager) { it.state == DownloadState.WAITING_FOR_NETWORK }
        monitor.awaitObserved(false)

        manager.cancelDownload(1L)
        awaitTask(manager) { it.state == DownloadState.CANCELLED }

        monitor.setOnline(true)
        monitor.awaitObserved(true)
        manager.drainBackgroundWork()
        assertEquals(DownloadState.CANCELLED, manager.downloads.value.single().state)
        assertEquals(1, downloader.starts.size)
    }

    @Test
    fun `engine download waits on network loss and refreshes addresses if 403 occurs after reconnect`() = runBlocking {
        val monitor = FakeNetworkMonitor(initialOnline = true)
        val attempt = AtomicInteger(0)
        val downloader = ScriptedDownloader { _, url, saveFile, _ ->
            when (attempt.incrementAndGet()) {
                1 -> {
                    saveFile.writeText("part1")
                    monitor.setOnline(false)
                    Result.failure(SocketTimeoutException("signal dropped"))
                }
                2 -> {
                    assertEquals("https://cdn.example.com/expired.mp4", url)
                    Result.failure(IOException("HTTP 403: Forbidden"))
                }
                else -> {
                    assertEquals("https://cdn.example.com/fresh.mp4", url)
                    saveFile.writeText("full-video-bytes")
                    Result.success(saveFile)
                }
            }
        }
        val relookup = object : Relookup {
            val calls = AtomicInteger(0)
            override suspend fun find(source: LookupSource, wantSound: Boolean): FreshTracks {
                calls.incrementAndGet()
                return FreshTracks(
                    picture = FreshTrack(
                        url = "https://cdn.example.com/fresh.mp4",
                        headers = emptyMap(),
                        identity = TrackIdentity(formatId = "18", exactSize = 16L, version = "v1"),
                    ),
                    sound = null,
                )
            }
        }
        val manager = newManager(downloader = downloader, networkMonitor = monitor, relookup = relookup)
        manager.restore()

        manager.startDownload(
            DownloadRequest(
                url = "https://cdn.example.com/expired.mp4",
                pageUrl = "https://youtube.com/watch?v=123",
                fileName = "engine.mp4",
                mimeType = "video/mp4",
                title = "Engine Video",
                lookup = LookupSource(
                    url = "https://youtube.com/watch?v=123",
                    picture = TrackIdentity(formatId = "18", exactSize = 16L, version = "v1"),
                ),
            )
        )

        awaitTask(manager) { it.state == DownloadState.WAITING_FOR_NETWORK }
        monitor.awaitObserved(false)
        monitor.setOnline(true)

        val done = awaitTask(manager) { it.state == DownloadState.COMPLETED }
        assertEquals(1, relookup.calls.get())
        assertEquals("full-video-bytes", File(done.filePath!!).readText())
    }

    @Test
    fun `archive download pauses fixed-timer retries while offline and auto-resumes on reconnect`() = runBlocking {
        val monitor = FakeNetworkMonitor(initialOnline = true)
        val lister = FakeLister(listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b"))
        val dropB = AtomicInteger(1)
        val downloader = ScriptedDownloader { _, url, saveFile, _ ->
            if (url.endsWith("/b") && dropB.getAndDecrement() > 0) {
                monitor.setOnline(false)
                Result.failure(SocketTimeoutException("offline"))
            } else {
                saveFile.writeBytes(url.toByteArray())
                Result.success(saveFile)
            }
        }
        val manager = newManager(
            downloader = downloader,
            networkMonitor = monitor,
            archiveLister = lister,
            archiveRetryDelaysMillis = listOf(10L, 10L, 10L),
        )
        manager.restore()

        manager.startArchive(
            ArchiveRequest(
                source = "${ARCHIVE_SCHEME}https://instagram.com/user",
                pageUrl = "https://instagram.com/user",
                fileName = "user.zip",
                title = "User Archive",
            )
        )

        // Network drop moves archive directly to WAITING_FOR_NETWORK without burning retries.
        awaitTask(manager) { it.state == DownloadState.WAITING_FOR_NETWORK }
        assertEquals(listOf("https://cdn/a", "https://cdn/b"), downloader.starts.toList())

        monitor.awaitObserved(false)
        // Still only 1 attempt on /b while offline.
        assertEquals(listOf("https://cdn/a", "https://cdn/b"), downloader.starts.toList())

        monitor.setOnline(true)
        awaitTask(manager) { it.state == DownloadState.COMPLETED }
        // Resumed directly at /b without re-fetching /a or re-listing.
        assertEquals(listOf("https://cdn/a", "https://cdn/b", "https://cdn/b"), downloader.starts.toList())
        assertEquals(1, lister.calls.get())
    }

    @Test
    fun `stream unmet network requirement moves to WAITING_FOR_NETWORK, resumes on recovery, and respects manual pause`() =
        runBlocking {
            val monitor = FakeNetworkMonitor(initialOnline = true)
            val manager = newManager(
                downloader = ScriptedDownloader { _, _, saveFile, _ -> Result.success(saveFile) },
                networkMonitor = monitor,
            )
            dao.insert(
                DownloadEntity(
                    id = 1L,
                    url = "https://cdn.example.com/live/master.m3u8",
                    pageUrl = "https://example.com",
                    fileName = "stream.mp4",
                    mimeType = "application/x-mpegURL",
                    filePath = null,
                    totalBytes = null,
                    state = DownloadState.WAITING_FOR_NETWORK,
                    downloadedBytes = 2048L,
                )
            )
            // Restore offline: stays WAITING_FOR_NETWORK.
            monitor.setOnline(false)
            manager.restore()
            monitor.awaitObserved(false)
            assertEquals(DownloadState.WAITING_FOR_NETWORK, manager.downloads.value.single().state)

            // Native Media3 requirement met callback moves it back to DOWNLOADING.
            manager.onStreamResumedFromNetwork(1L)
            awaitTask(manager) { it.state == DownloadState.DOWNLOADING }

            // Native Media3 requirement unmet callback moves it back to WAITING_FOR_NETWORK.
            manager.onStreamWaitingForNetwork(1L)
            awaitTask(manager) { it.state == DownloadState.WAITING_FOR_NETWORK }

            // User taps Pause while waiting: moves to PAUSED and ignores subsequent recovery.
            manager.pauseDownload(1L)
            awaitTask(manager) { it.state == DownloadState.PAUSED }

            manager.onStreamResumedFromNetwork(1L)
            monitor.setOnline(true)
            monitor.awaitObserved(true)
            manager.drainBackgroundWork()
            assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)
        }

    @Test
    fun `a connection error while the phone stays online fails with Try again instead of waiting`() = runBlocking {
        val monitor = FakeNetworkMonitor(initialOnline = true)
        val downloader = ScriptedDownloader { _, _, _, _ -> Result.failure(java.net.ConnectException("Connection refused")) }
        val manager = newManager(downloader = downloader, networkMonitor = monitor)
        manager.restore()

        manager.startDownload(DetectedMedia("https://cdn.example.com/down.mp4", null, "video/mp4", source = DetectionSource.NETWORK))

        val failed = awaitTask(manager) { it.state == DownloadState.FAILED }
        assertTrue("${failed.error}", failed.error is DownloadError.Network)
    }

    @Test
    fun `a connection error heard just before the phone says it is offline waits for the connection`() = runBlocking {
        val monitor = FakeNetworkMonitor(initialOnline = true)
        val failureDelivered = CompletableDeferred<Unit>()
        val downloader = ScriptedDownloader { _, _, _, _ -> Result.failure(SocketTimeoutException("signal dropped")) }.apply {
            onCompleteDelivered = { failureDelivered.complete(Unit) }
        }
        val manager = newManager(downloader = downloader, networkMonitor = monitor)
        manager.restore()

        manager.startDownload(DetectedMedia("https://cdn.example.com/tunnel.mp4", null, "video/mp4", source = DetectionSource.NETWORK))
        withTimeout(10_000L) { failureDelivered.await() }
        // Wait until dropped() is actively collecting monitor.isOnline alongside networkJob.
        monitor.awaitCollectors(2)
        assertEquals(DownloadState.DOWNLOADING, manager.downloads.value.single().state)
        monitor.setOnline(false)

        val waiting = awaitTask(manager) { it.state == DownloadState.WAITING_FOR_NETWORK }
        assertNull(waiting.error)
    }

    @Test
    fun `non-network errors still transition directly to FAILED`() = runBlocking {
        val monitor = FakeNetworkMonitor(initialOnline = true)
        val downloader = ScriptedDownloader { _, url, saveFile, _ ->
            when {
                url.endsWith("/404") -> Result.failure(IOException("HTTP 404: Not Found"))
                url.endsWith("/nospace") -> Result.failure(IOException("write failed: ENOSPC (No space left on device)"))
                url.endsWith("/refused") -> Result.failure(RefusedAgainException())
                else -> Result.success(saveFile)
            }
        }
        val manager = newManager(downloader = downloader, networkMonitor = monitor)
        manager.restore()

        manager.startDownload(DetectedMedia("https://cdn.example.com/404", null, "video/mp4", source = DetectionSource.NETWORK))
        manager.startDownload(DetectedMedia("https://cdn.example.com/nospace", null, "video/mp4", source = DetectionSource.NETWORK))
        manager.startDownload(DetectedMedia("https://cdn.example.com/refused", null, "video/mp4", source = DetectionSource.NETWORK))

        suspend fun awaitFailedBySuffix(suffix: String): DownloadTask {
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                val task = manager.downloads.value.firstOrNull { it.url.endsWith(suffix) }
                if (task != null && task.state == DownloadState.FAILED) return task
                delay(15)
            }
            throw AssertionError("Timed out waiting for $suffix to fail; tasks=${manager.downloads.value}")
        }

        val t404 = awaitFailedBySuffix("/404")
        val tSpace = awaitFailedBySuffix("/nospace")
        val tRefused = awaitFailedBySuffix("/refused")

        assertEquals(DownloadError.HttpStatus(404), t404.error)
        assertEquals(DownloadError.StorageFull, tSpace.error)
        assertEquals(DownloadError.RefusedAgain, tRefused.error)
    }

    @Test
    fun `restore resumes stored WAITING_FOR_NETWORK tasks when online, and waits until monitor fires when offline`() =
        runBlocking {
            val monitorOnline = FakeNetworkMonitor(initialOnline = true)
            val downloaderOnline = ScriptedDownloader { _, _, saveFile, _ ->
                saveFile.writeText("resumed-online")
                Result.success(saveFile)
            }
            dao.insert(
                DownloadEntity(
                    id = 1L,
                    url = "https://cdn.example.com/a.mp4",
                    pageUrl = null,
                    fileName = "a.mp4",
                    mimeType = "video/mp4",
                    filePath = File(context.filesDir, "downloads/a.mp4").absolutePath,
                    totalBytes = null,
                    state = DownloadState.WAITING_FOR_NETWORK,
                    downloadedBytes = 100L,
                )
            )
            val managerOnline = newManager(downloader = downloaderOnline, networkMonitor = monitorOnline)
            managerOnline.restore()
            awaitTask(managerOnline, id = 1L) { it.state == DownloadState.COMPLETED }

            // Now test restore while offline: must stay WAITING_FOR_NETWORK until monitor emits true.
            dao.delete(1L)
            dao.insert(
                DownloadEntity(
                    id = 2L,
                    url = "https://cdn.example.com/b.mp4",
                    pageUrl = null,
                    fileName = "b.mp4",
                    mimeType = "video/mp4",
                    filePath = File(context.filesDir, "downloads/b.mp4").absolutePath,
                    totalBytes = null,
                    state = DownloadState.WAITING_FOR_NETWORK,
                    downloadedBytes = 200L,
                )
            )
            val monitorOffline = FakeNetworkMonitor(initialOnline = false)
            val downloaderOffline = ScriptedDownloader { _, _, saveFile, _ ->
                saveFile.writeText("resumed-after-offline")
                Result.success(saveFile)
            }
            val managerOffline = newManager(downloader = downloaderOffline, networkMonitor = monitorOffline)
            managerOffline.restore()
            monitorOffline.awaitObserved(false)
            assertEquals(DownloadState.WAITING_FOR_NETWORK, managerOffline.downloads.value.single { it.id == 2L }.state)
            assertTrue("must not start downloader while offline", downloaderOffline.starts.isEmpty())

            monitorOffline.setOnline(true)
            awaitTask(managerOffline, id = 2L) { it.state == DownloadState.COMPLETED }
            Unit
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `DownloadService pauses WAITING_FOR_NETWORK tasks and stops itself after offline grace window expires`(): Unit =
        runBlocking {
            val app = context as ChayaApplication
            val monitor = FakeNetworkMonitor(initialOnline = false)
            val downloader = ScriptedDownloader { _, _, saveFile, _ -> Result.success(saveFile) }
            val manager = newManager(downloader = downloader, networkMonitor = monitor)
            val taskId = 1L
            dao.insert(
                DownloadEntity(
                    id = taskId,
                    url = "https://cdn.example.com/grace-window-test.mp4",
                    pageUrl = null,
                    fileName = "grace-window-test.mp4",
                    mimeType = "video/mp4",
                    filePath = File(context.filesDir, "downloads/grace-window-test.mp4").absolutePath,
                    totalBytes = null,
                    state = DownloadState.WAITING_FOR_NETWORK,
                    downloadedBytes = 100L,
                    title = "Grace Window Test",
                )
            )
            manager.restore()
            monitor.awaitObserved(false)
            assertEquals(
                DownloadState.WAITING_FOR_NETWORK,
                manager.downloads.value.single { it.id == taskId }.state,
            )

            val dmField = ChayaApplication::class.java.getDeclaredField("downloadManager").apply {
                isAccessible = true
            }
            val originalDownloadManager = dmField.get(app) as DownloadManager
            val testDispatcher = StandardTestDispatcher()
            var controller: ServiceController<DownloadService>? = null
            try {
                Dispatchers.setMain(testDispatcher)
                dmField.set(app, manager)

                controller = Robolectric.buildService(DownloadService::class.java).create().startCommand(0, 0)
                val service = controller.get()
                testDispatcher.scheduler.runCurrent()

                // Immediately after start, service is alive in foreground showing Waiting for connection.
                assertFalse("service must stay alive while waiting within grace window", shadowOf(service).isStoppedBySelf)
                assertNotNull(shadowOf(service).lastForegroundNotification)

                // Just before the grace window expires, service and waiting task remain active.
                testDispatcher.scheduler.advanceTimeBy(DownloadService.offlineGraceMillis - 1L)
                testDispatcher.scheduler.runCurrent()
                assertFalse("service must stay alive until grace window expires", shadowOf(service).isStoppedBySelf)
                assertEquals(
                    DownloadState.WAITING_FOR_NETWORK,
                    manager.downloads.value.single { it.id == taskId }.state,
                )

                // At the exact grace window boundary, the waiting task pauses and the service stops itself.
                testDispatcher.scheduler.advanceTimeBy(1L)
                testDispatcher.scheduler.runCurrent()
                assertEquals(
                    DownloadState.PAUSED,
                    manager.downloads.value.single { it.id == taskId }.state,
                )
                assertTrue("service must stop itself cleanly after grace window expires", shadowOf(service).isStoppedBySelf)
            } finally {
                controller?.let { runCatching { it.destroy() } }
                dmField.set(app, originalDownloadManager)
                manager.drainBackgroundWork()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `HTTP download resumes automatically when reconnect lands before waitForNetwork across first start, resume, and Try again`() =
        runBlocking {
            // 1. First start
            run {
                val monitor = FakeNetworkMonitor(initialOnline = true)
                val attempt = AtomicInteger(0)
                val downloader = ScriptedDownloader { _, _, saveFile, _ ->
                    if (attempt.incrementAndGet() == 1) {
                        saveFile.writeText("part")
                        monitor.setOnline(false)
                        Result.failure(SocketTimeoutException("drop on first start"))
                    } else {
                        saveFile.writeText("done-first-start")
                        Result.success(saveFile)
                    }
                }
                val manager = newManager(downloader = downloader, networkMonitor = monitor)
                manager.restore()
                monitor.awaitObserved(true)
                manager.onBeforeWaitForNetwork = {
                    // Reconnect lands right before waitForNetwork writes WAITING_FOR_NETWORK.
                    monitor.setOnline(true)
                }

                manager.startDownload(
                    DetectedMedia("https://cdn.example.com/first.mp4", null, "video/mp4", source = DetectionSource.NETWORK)
                )
                val done = awaitTask(manager, id = 1L, timeoutMs = 2_000L) { it.state == DownloadState.COMPLETED }
                assertEquals("done-first-start", File(done.filePath!!).readText())
                assertEquals(2, attempt.get())
            }

            // 2. Resume from PAUSED
            run {
                dao.delete(1L)
                val path = File(context.filesDir, "downloads/paused.mp4").apply {
                    parentFile?.mkdirs()
                    writeText("part")
                }.absolutePath
                dao.insert(
                    DownloadEntity(
                        id = 10L,
                        url = "https://cdn.example.com/paused.mp4",
                        pageUrl = null,
                        fileName = "paused.mp4",
                        mimeType = "video/mp4",
                        filePath = path,
                        totalBytes = null,
                        state = DownloadState.PAUSED,
                        downloadedBytes = 4L,
                    )
                )
                val monitor = FakeNetworkMonitor(initialOnline = true)
                val attempt = AtomicInteger(0)
                val downloader = ScriptedDownloader { _, _, saveFile, _ ->
                    if (attempt.incrementAndGet() == 1) {
                        monitor.setOnline(false)
                        Result.failure(SocketTimeoutException("drop on resume"))
                    } else {
                        saveFile.writeText("done-resume")
                        Result.success(saveFile)
                    }
                }
                val manager = newManager(downloader = downloader, networkMonitor = monitor)
                manager.restore()
                monitor.awaitObserved(true)
                manager.onBeforeWaitForNetwork = { monitor.setOnline(true) }

                manager.resumeDownload(10L)
                val done = awaitTask(manager, id = 10L, timeoutMs = 2_000L) { it.state == DownloadState.COMPLETED }
                assertEquals("done-resume", File(done.filePath!!).readText())
                assertEquals(2, attempt.get())
            }

            // 3. Try again from FAILED
            run {
                dao.delete(10L)
                val path = File(context.filesDir, "downloads/failed.mp4").apply {
                    parentFile?.mkdirs()
                    writeText("part")
                }.absolutePath
                dao.insert(
                    DownloadEntity(
                        id = 20L,
                        url = "https://cdn.example.com/failed.mp4",
                        pageUrl = null,
                        fileName = "failed.mp4",
                        mimeType = "video/mp4",
                        filePath = path,
                        totalBytes = null,
                        state = DownloadState.FAILED,
                        downloadedBytes = 4L,
                        errorKind = "http",
                        errorCode = 500,
                    )
                )
                val monitor = FakeNetworkMonitor(initialOnline = true)
                val attempt = AtomicInteger(0)
                val downloader = ScriptedDownloader { _, _, saveFile, _ ->
                    if (attempt.incrementAndGet() == 1) {
                        monitor.setOnline(false)
                        Result.failure(SocketTimeoutException("drop on try again"))
                    } else {
                        saveFile.writeText("done-try-again")
                        Result.success(saveFile)
                    }
                }
                val manager = newManager(downloader = downloader, networkMonitor = monitor)
                manager.restore()
                monitor.awaitObserved(true)
                manager.onBeforeWaitForNetwork = { monitor.setOnline(true) }

                manager.resumeDownload(20L)
                val done = awaitTask(manager, id = 20L, timeoutMs = 2_000L) { it.state == DownloadState.COMPLETED }
                assertEquals("done-try-again", File(done.filePath!!).readText())
                assertEquals(2, attempt.get())
            }
        }

    @Test
    fun `two-track engine download resumes automatically when reconnect lands before waitForNetwork`() = runBlocking {
        val monitor = FakeNetworkMonitor(initialOnline = true)
        val soundAttempt = AtomicInteger(0)
        val downloader = ScriptedDownloader { _, url, saveFile, _ ->
            if (url.endsWith("/sound.m4a") && soundAttempt.incrementAndGet() == 1) {
                monitor.setOnline(false)
                Result.failure(SocketTimeoutException("sound drop"))
            } else {
                saveFile.writeText(url.substringAfterLast('/'))
                Result.success(saveFile)
            }
        }
        val manager = newManager(downloader = downloader, networkMonitor = monitor)
        manager.restore()
        monitor.awaitObserved(true)
        manager.onBeforeWaitForNetwork = { monitor.setOnline(true) }

        manager.startDownload(
            DownloadRequest(
                url = "https://cdn.example.com/picture.mp4",
                audioUrl = "https://cdn.example.com/sound.m4a",
                pageUrl = "https://example.com/watch",
                fileName = "two-track.mp4",
                mimeType = "video/mp4",
                title = "Two Track",
            )
        )

        val done = awaitTask(manager, id = 1L, timeoutMs = 2_000L) { it.state == DownloadState.COMPLETED }
        assertEquals("picture.mp4sound.m4a", File(done.filePath!!).readText())
        assertEquals(2, soundAttempt.get())
    }

    @Test
    fun `archive download resumes automatically when reconnect lands before waitForNetwork`() = runBlocking {
        val monitor = FakeNetworkMonitor(initialOnline = true)
        val lister = FakeLister(listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b"))
        val dropB = AtomicInteger(1)
        val downloader = ScriptedDownloader { _, url, saveFile, _ ->
            if (url.endsWith("/b") && dropB.getAndDecrement() > 0) {
                monitor.setOnline(false)
                Result.failure(SocketTimeoutException("archive drop"))
            } else {
                saveFile.writeBytes(url.toByteArray())
                Result.success(saveFile)
            }
        }
        val manager = newManager(
            downloader = downloader,
            networkMonitor = monitor,
            archiveLister = lister,
            archiveRetryDelaysMillis = listOf(10L, 10L),
        )
        manager.restore()
        monitor.awaitObserved(true)
        manager.onBeforeWaitForNetwork = { monitor.setOnline(true) }

        manager.startArchive(
            ArchiveRequest(
                source = "${ARCHIVE_SCHEME}https://example.com/archive",
                pageUrl = "https://example.com/archive",
                fileName = "archive.zip",
                title = "Archive",
            )
        )

        awaitTask(manager, id = 1L, timeoutMs = 2_000L) { it.state == DownloadState.COMPLETED }
        assertEquals(listOf("https://cdn/a", "https://cdn/b", "https://cdn/b"), downloader.starts.toList())
    }

    @Test
    fun `stream onStreamWaitingForNetwork does not auto-resume while online`() = runBlocking {
        val monitor = FakeNetworkMonitor(initialOnline = false)
        val manager = newManager(
            downloader = ScriptedDownloader { _, _, saveFile, _ -> Result.success(saveFile) },
            networkMonitor = monitor,
        )
        dao.insert(
            DownloadEntity(
                id = 1L,
                url = "https://cdn.example.com/live/master.m3u8",
                pageUrl = "https://example.com",
                fileName = "stream.mp4",
                mimeType = "application/x-mpegURL",
                filePath = null,
                totalBytes = null,
                state = DownloadState.WAITING_FOR_NETWORK,
                downloadedBytes = 1024L,
            )
        )
        manager.restore()
        monitor.awaitObserved(false)

        // Native Media3 callback moves stream to DOWNLOADING; then device reports online.
        manager.onStreamResumedFromNetwork(1L)
        awaitTask(manager, id = 1L) { it.state == DownloadState.DOWNLOADING }
        monitor.setOnline(true)
        monitor.awaitObserved(true)

        // Even while monitor.isCurrentlyOnline() is true, onStreamWaitingForNetwork must NOT call
        // resumeDownload(1L) and fight Media3's native requirement-based resume.
        manager.onStreamWaitingForNetwork(1L)
        manager.drainBackgroundWork()
        assertEquals(DownloadState.WAITING_FOR_NETWORK, manager.downloads.value.single().state)
    }

    @Test
    fun `manual pause and cancel racing with waitForNetwork online re-check stand`() = runBlocking {
        // 1. Manual pause wins over reconnect before waitForNetwork
        run {
            val monitor = FakeNetworkMonitor(initialOnline = true)
            val downloader = ScriptedDownloader { _, _, saveFile, _ ->
                saveFile.writeText("partial")
                monitor.setOnline(false)
                Result.failure(SocketTimeoutException("drop"))
            }
            val manager = newManager(downloader = downloader, networkMonitor = monitor)
            manager.restore()
            monitor.awaitObserved(true)
            manager.onBeforeWaitForNetwork = { id ->
                manager.pauseDownload(id)
                monitor.setOnline(true)
            }

            manager.startDownload(
                DetectedMedia("https://cdn.example.com/pause-race.mp4", null, "video/mp4", source = DetectionSource.NETWORK)
            )
            awaitTask(manager, id = 1L) { it.state == DownloadState.PAUSED }
            monitor.awaitObserved(true)
            manager.drainBackgroundWork()
            assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)
            assertEquals(1, downloader.starts.size)
        }

        // 2. Manual cancel wins over reconnect before waitForNetwork
        run {
            dao.delete(1L)
            val monitor = FakeNetworkMonitor(initialOnline = true)
            val downloader = ScriptedDownloader { _, _, saveFile, _ ->
                saveFile.writeText("partial")
                monitor.setOnline(false)
                Result.failure(SocketTimeoutException("drop"))
            }
            val manager = newManager(downloader = downloader, networkMonitor = monitor)
            manager.restore()
            monitor.awaitObserved(true)
            manager.onBeforeWaitForNetwork = { id ->
                manager.cancelDownload(id)
                monitor.setOnline(true)
            }

            manager.startDownload(
                DetectedMedia("https://cdn.example.com/cancel-race.mp4", null, "video/mp4", source = DetectionSource.NETWORK)
            )
            awaitTask(manager, id = 1L) { it.state == DownloadState.CANCELLED }
            monitor.awaitObserved(true)
            manager.drainBackgroundWork()
            assertEquals(DownloadState.CANCELLED, manager.downloads.value.single().state)
            assertEquals(1, downloader.starts.size)
        }
    }

    @Test
    fun `restore resumes WAITING_FOR_NETWORK tasks when network flips online between isCurrentlyOnline and startNetworkObserver`() =
        runBlocking {
            val singlePath = File(context.filesDir, "downloads/restore-single.mp4").absolutePath
            val tracksPath = File(context.filesDir, "downloads/restore-tracks.mp4").absolutePath
            val archivePath = File(context.filesDir, "downloads/restore-archive.zip").absolutePath
            dao.insert(
                DownloadEntity(
                    id = 1L,
                    url = "https://cdn.example.com/restore-single.mp4",
                    pageUrl = null,
                    fileName = "restore-single.mp4",
                    mimeType = "video/mp4",
                    filePath = singlePath,
                    totalBytes = null,
                    state = DownloadState.WAITING_FOR_NETWORK,
                    downloadedBytes = 10L,
                )
            )
            dao.insert(
                DownloadEntity(
                    id = 2L,
                    url = "https://cdn.example.com/restore-pic.mp4",
                    audioUrl = "https://cdn.example.com/restore-snd.m4a",
                    pageUrl = "https://example.com/watch",
                    fileName = "restore-tracks.mp4",
                    mimeType = "video/mp4",
                    filePath = tracksPath,
                    totalBytes = null,
                    state = DownloadState.WAITING_FOR_NETWORK,
                    downloadedBytes = 10L,
                )
            )
            dao.insert(
                DownloadEntity(
                    id = 3L,
                    url = "${ARCHIVE_SCHEME}https://example.com/restore-archive",
                    pageUrl = "https://example.com/restore-archive",
                    fileName = "restore-archive.zip",
                    mimeType = "application/zip",
                    filePath = archivePath,
                    totalBytes = null,
                    state = DownloadState.WAITING_FOR_NETWORK,
                    downloadedBytes = 10L,
                )
            )

            // Returns false on restore()'s isCurrentlyOnline() check, then immediately flips online before
            // startNetworkObserver() subscribes.
            val backing = MutableStateFlow(false)
            val flipped = AtomicInteger(0)
            val flippingMonitor = object : NetworkMonitor {
                override val isOnline: StateFlow<Boolean> = backing.asStateFlow()
                override fun isCurrentlyOnline(): Boolean {
                    val current = backing.value
                    if (flipped.compareAndSet(0, 1)) {
                        backing.value = true
                    }
                    return current
                }
            }
            val lister = FakeLister(listOf("x.jpg" to "https://cdn/x"))
            val downloader = ScriptedDownloader { _, url, saveFile, _ ->
                saveFile.writeText(url.substringAfterLast('/'))
                Result.success(saveFile)
            }
            val manager = newManager(
                downloader = downloader,
                networkMonitor = flippingMonitor,
                archiveLister = lister,
            )

            manager.restore()

            awaitTask(manager, id = 1L, timeoutMs = 2_000L) { it.state == DownloadState.COMPLETED }
            awaitTask(manager, id = 2L, timeoutMs = 2_000L) { it.state == DownloadState.COMPLETED }
            awaitTask(manager, id = 3L, timeoutMs = 2_000L) { it.state == DownloadState.COMPLETED }
            Unit
        }

    @Test
    fun `archive retry waking up while offline moves to WAITING_FOR_NETWORK without starting a transfer`() =
        runBlocking {
            val baseMonitor = FakeNetworkMonitor(initialOnline = true)
            val snapshotOnline = java.util.concurrent.atomic.AtomicBoolean(true)
            val monitor = object : NetworkMonitor {
                override val isOnline: StateFlow<Boolean> = baseMonitor.isOnline
                override fun isCurrentlyOnline(): Boolean = snapshotOnline.get()
            }
            val lister = FakeLister(listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b"))
            val failOnce = AtomicInteger(1)
            val downloader = ScriptedDownloader { _, url, saveFile, _ ->
                if (url.endsWith("/b") && failOnce.getAndDecrement() > 0) {
                    // Fail while STILL online so afterArchiveFileFailed schedules a retry timer.
                    Result.failure(IOException("HTTP 503: Service Unavailable"))
                } else {
                    saveFile.writeBytes(url.toByteArray())
                    Result.success(saveFile)
                }
            }
            val manager = newManager(
                downloader = downloader,
                networkMonitor = monitor,
                archiveLister = lister,
                archiveRetryDelaysMillis = listOf(5L, 5L),
            )
            manager.restore()
            baseMonitor.awaitObserved(true)

            // Snapshot flips offline right as the retry wakes up, before networkJob has received the offline edge.
            manager.onArchiveRetryWaking = {
                snapshotOnline.set(false)
            }

            manager.startArchive(
                ArchiveRequest(
                    source = "${ARCHIVE_SCHEME}https://example.com/retry-offline",
                    pageUrl = "https://example.com/retry-offline",
                    fileName = "retry-offline.zip",
                    title = "Retry Offline",
                )
            )

            awaitTask(manager, id = 1L, timeoutMs = 2_000L) { it.state == DownloadState.WAITING_FOR_NETWORK }
            assertEquals(
                "waking archive retry must not start a transfer while offline",
                listOf("https://cdn/a", "https://cdn/b"),
                downloader.starts.toList(),
            )

            // Reconnect resumes cleanly and completes.
            manager.onArchiveRetryWaking = {}
            baseMonitor.setOnline(false)
            baseMonitor.awaitObserved(false)
            snapshotOnline.set(true)
            baseMonitor.setOnline(true)
            awaitTask(manager, id = 1L, timeoutMs = 2_000L) { it.state == DownloadState.COMPLETED }
            assertEquals(listOf("https://cdn/a", "https://cdn/b", "https://cdn/b"), downloader.starts.toList())
        }

    @Test
    fun `pauseOfflineArchiveRetries racing with a waking archive retry leaves no active transfer while waiting`() =
        runBlocking {
            val monitor = FakeNetworkMonitor(initialOnline = true)
            val lister = FakeLister(listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b"))
            val failOnce = AtomicInteger(1)
            val activeTransfers = AtomicInteger(0)
            val inFlightCallbacks = CopyOnWriteArrayList<() -> Unit>()
            val downloader = object : MediaDownloader {
                val starts = CopyOnWriteArrayList<String>()
                val cancelled = CopyOnWriteArrayList<Long>()
                override fun start(
                    taskId: Long,
                    url: String,
                    saveFile: File,
                    userAgent: String?,
                    cookies: String?,
                    referer: String?,
                    fromBytes: Long,
                    onMeta: ((String?) -> Unit)?,
                    onProgress: (Long, Long?) -> Unit,
                    onComplete: (Result<File>) -> Unit,
                ) {
                    starts += url
                    when {
                        url.endsWith("/a") -> {
                            saveFile.writeBytes(url.toByteArray())
                            onComplete(Result.success(saveFile))
                        }
                        url.endsWith("/b") && failOnce.getAndDecrement() > 0 -> {
                            // Fail while online so retryJob is scheduled.
                            onComplete(Result.failure(IOException("HTTP 503: Service Unavailable")))
                        }
                        url.endsWith("/b") && !monitor.isCurrentlyOnline() -> {
                            // Simulate an active HttpDownloader transfer that stays open until cancelled.
                            activeTransfers.incrementAndGet()
                            inFlightCallbacks += {
                                activeTransfers.decrementAndGet()
                                onComplete(Result.failure(IOException("cancelled")))
                            }
                        }
                        else -> {
                            saveFile.writeBytes(url.toByteArray())
                            onComplete(Result.success(saveFile))
                        }
                    }
                }

                override fun cancel(taskId: Long) {
                    cancelled += taskId
                    val pending = inFlightCallbacks.toList()
                    inFlightCallbacks.clear()
                    pending.forEach { it() }
                }

                override fun holdsSameBytes(
                    url: String,
                    saveFile: File,
                    userAgent: String?,
                    cookies: String?,
                    referer: String?,
                    expectedTotal: Long?,
                ): Boolean = true
            }

            val manager = newManager(
                downloader = downloader,
                networkMonitor = monitor,
                archiveLister = lister,
                archiveRetryDelaysMillis = listOf(5L, 5L),
            )
            manager.restore()
            monitor.awaitObserved(true)

            val retryAtGate = CompletableDeferred<Unit>()
            val releaseRetry = CompletableDeferred<Unit>()
            manager.onArchiveRetryWaking = {
                retryAtGate.complete(Unit)
                runBlocking { releaseRetry.await() }
            }
            // Release the waking retry right as pauseOfflineArchiveRetries enters waitForNetwork (before lockOf).
            manager.onBeforeWaitForNetwork = {
                releaseRetry.complete(Unit)
            }

            manager.startArchive(
                ArchiveRequest(
                    source = "${ARCHIVE_SCHEME}https://example.com/retry-race",
                    pageUrl = "https://example.com/retry-race",
                    fileName = "retry-race.zip",
                    title = "Retry Race",
                )
            )

            withTimeout(2_000L) { retryAtGate.await() }
            monitor.setOnline(false)
            monitor.awaitObserved(false)
            awaitTask(manager, id = 1L, timeoutMs = 2_000L) { it.state == DownloadState.WAITING_FOR_NETWORK }

            assertEquals(DownloadState.WAITING_FOR_NETWORK, manager.downloads.value.single().state)
            assertEquals(
                "no active HttpDownloader transfer may remain while archive is WAITING_FOR_NETWORK",
                0,
                activeTransfers.get(),
            )

            manager.onArchiveRetryWaking = {}
            manager.onBeforeWaitForNetwork = {}
            monitor.setOnline(true)
            awaitTask(manager, id = 1L, timeoutMs = 2_000L) { it.state == DownloadState.COMPLETED }
            Unit
        }
}
