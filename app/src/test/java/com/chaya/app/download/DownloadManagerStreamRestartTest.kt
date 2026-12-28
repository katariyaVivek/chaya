package com.chaya.app.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Looper
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.offline.Download
import androidx.room.Room
import com.chaya.app.ChayaApplication
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.DownloadDao
import com.chaya.app.database.DownloadEntity
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import com.chaya.app.streaming.StreamDownloader
import com.chaya.app.streaming.StreamExport
import com.chaya.app.streaming.StreamExporter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * End-to-end restart, reconciliation, early-pause, and expired-manifest recovery tests for stream downloads
 * through [DownloadManager] + real Media3 [StreamDownloader] against local servers.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadManagerStreamRestartTest {

    private class FakeStreamExporter : StreamExporter {
        val exportedIds = CopyOnWriteArrayList<Long>()
        val removedIds = CopyOnWriteArrayList<Long>()

        override fun cachedBytes(taskId: Long): Long = 2L * SEGMENT_BYTES

        override suspend fun export(taskId: Long, output: File, onProgress: (Float) -> Unit): StreamExport {
            exportedIds += taskId
            output.writeBytes(ByteArray(1024))
            onProgress(1f)
            return StreamExport(hasVideo = true, reencoded = false)
        }

        override fun removeCached(taskId: Long) {
            removedIds += taskId
        }
    }

    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private lateinit var dao: DownloadDao
    private lateinit var server: MockWebServer
    private lateinit var saveDir: File
    private val requested = CopyOnWriteArrayList<String>()
    private val managers = mutableListOf<DownloadManager>()
    private var hangingServer: ServerSocket? = null
    private val heldSockets = CopyOnWriteArrayList<Socket>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        context = RuntimeEnvironment.getApplication()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)

        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        dao = db.downloadDao()
        saveDir = File(context.filesDir, "downloads").also {
            it.deleteRecursively()
            it.mkdirs()
        }
        (context as? ChayaApplication)?.let { app ->
            runBlocking {
                app.downloadManager.restored.first { it }
                app.downloadManager.drainBackgroundWork()
            }
        }
        File(context.cacheDir, StreamDownloader.DEFAULT_CACHE_DIR_NAME).deleteRecursively()
        File(context.cacheDir, StreamDownloader.ENGINE_CACHE_DIR_NAME).deleteRecursively()
        context.deleteDatabase(StandaloneDatabaseProvider.DATABASE_NAME)
        server = MockWebServer()
    }

    @After
    fun tearDown() {
        runBlocking { managers.forEach { it.drainBackgroundWork() } }
        managers.clear()
        runCatching { server.shutdown() }
        hangingServer?.let { runCatching { it.close() } }
        hangingServer = null
        heldSockets.forEach { runCatching { it.close() } }
        heldSockets.clear()
        db.close()
        Dispatchers.resetMain()
    }

    private class FakeNetworkMonitor(initialOnline: Boolean = true) : NetworkMonitor {
        private val _isOnline = MutableStateFlow(initialOnline)
        override val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

        fun setOnline(online: Boolean) {
            _isOnline.value = online
        }
    }

    private fun newManager(
        exporter: StreamExporter? = FakeStreamExporter(),
        networkMonitor: NetworkMonitor? = null,
        relookup: Relookup? = null,
    ): DownloadManager =
        DownloadManager(
            context = context,
            dao = dao,
            freeBytes = { Long.MAX_VALUE },
            streamExporter = exporter,
            networkMonitor = networkMonitor,
            relookup = relookup,
        ).also { managers += it }

    private fun startHangingServer(path: String = "/hung.m3u8"): String {
        val ss = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        hangingServer = ss
        Thread {
            try {
                while (!ss.isClosed) {
                    heldSockets += ss.accept()
                }
            } catch (_: IOException) {
                // expected on teardown
            }
        }.apply { isDaemon = true }.start()
        return "http://127.0.0.1:${ss.localPort}$path"
    }

    private fun hlsResponse(path: String, prefix: String = ""): MockResponse = when (path) {
        "$prefix/master.m3u8" -> MockResponse()
            .setHeader("Content-Type", "application/vnd.apple.mpegurl")
            .setBody("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-STREAM-INF:BANDWIDTH=150000,RESOLUTION=320x184\nlow/index.m3u8\n")
        "$prefix/low/index.m3u8" -> MockResponse()
            .setHeader("Content-Type", "application/vnd.apple.mpegurl")
            .setBody(
                "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n" +
                    "#EXTINF:2.0,\nseg0.ts\n#EXTINF:2.0,\nseg1.ts\n#EXT-X-ENDLIST\n",
            )
        "$prefix/low/seg0.ts", "$prefix/low/seg1.ts" -> MockResponse()
            .setHeader("Content-Type", "video/mp2t")
            .setBody(Buffer().write(ByteArray(SEGMENT_BYTES) { 0x47 }))
        else -> MockResponse().setResponseCode(404)
    }

    private fun serve(handler: (String) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requested += path
                return handler(path)
            }
        }
        server.start()
    }

    private suspend fun awaitUntil(timeoutMillis: Long = 15_000, predicate: suspend () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return true
            delay(25)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return predicate()
    }

    private fun media(url: String, title: String = "Clip"): DetectedMedia =
        DetectedMedia(
            url = url,
            mimeType = "application/x-mpegURL",
            source = DetectionSource.NETWORK,
            title = title,
            suggestedName = title,
            pageUrl = "https://example.test/watch",
        )

    @Test
    fun `first start downloads HLS segments and completes with MP4 export`() = runBlocking {
        serve { hlsResponse(it) }
        val exporter = FakeStreamExporter()
        val manager = newManager(exporter)
        manager.restore()

        manager.startDownload(media(server.url("/master.m3u8").toString(), title = "First"))

        assertTrue(
            "stream never completed with exported MP4",
            awaitUntil { manager.downloads.value.singleOrNull()?.let { it.state == DownloadState.COMPLETED && it.filePath != null } == true },
        )
        val task = manager.downloads.value.single()
        assertTrue(File(task.filePath!!).isFile)
        assertEquals(listOf(task.id), exporter.exportedIds.toList())
        // The completed task is stored before its cached copy is removed, so the removal may come a moment later.
        assertTrue("cached copy never removed", awaitUntil { exporter.removedIds.isNotEmpty() })
        assertEquals(listOf(task.id), exporter.removedIds.toList())
        assertEquals(setOf("/master.m3u8", "/low/index.m3u8", "/low/seg0.ts", "/low/seg1.ts"), requested.toSet())
    }

    @Test
    fun `pause immediately after start transitions to PAUSED and stops Media3`() = runBlocking {
        val hungUrl = startHangingServer()
        val manager = newManager()
        manager.restore()

        manager.startDownload(media(hungUrl, title = "EarlyPause"))
        assertTrue("task never appeared", awaitUntil { manager.downloads.value.size == 1 })
        val id = manager.downloads.value.single().id

        manager.pauseDownload(id)

        assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)
        // Drain/release and inspect Media3's persisted DownloadIndex to confirm STOPPED.
        manager.drainBackgroundWork()
        val inspector = StreamDownloader(
            context,
            object : StreamDownloader.Listener {
                override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
                override fun onStreamCompleted(taskId: Long) = Unit
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
                override fun onStreamPaused(taskId: Long, run: Long) = Unit
            },
            resumeImmediately = false,
        )
        try {
            val download = inspector.downloadManager.downloadIndex.getDownload("chaya_task_$id")
            assertNotNull("Media3 index should hold the paused stream", download)
            assertEquals(Download.STATE_STOPPED, download!!.state)
        } finally {
            inspector.release()
        }
    }

    @Test
    fun `kill plus delete removes Media3 index entry, cached segments, and leftover saving file`() = runBlocking {
        serve { hlsResponse(it) }
        val manifestUrl = server.url("/master.m3u8").toString()
        val taskId = 10L
        // Seed a completed stream in Media3 cache + Room row (as if killed before export finished).
        val prev = StreamDownloader(
            context,
            object : StreamDownloader.Listener {
                override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
                override fun onStreamCompleted(taskId: Long) = Unit
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
                override fun onStreamPaused(taskId: Long, run: Long) = Unit
            },
        )
        prev.startStreamDownload(taskId, manifestUrl, "application/x-mpegURL", userAgent = null)
        assertTrue(awaitUntil { prev.completedDownload(taskId) != null })
        prev.release()

        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = taskId,
                    url = manifestUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "Doomed.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.PAUSED,
                ),
            ),
        )
        // Create a leftover .saving file after restore() to also exercise deleteTask()'s .saving cleanup.
        val manager = newManager()
        manager.restore()
        val leftoverSaving = File(saveDir, "Doomed.mp4.saving").apply { writeBytes(ByteArray(32)) }
        assertTrue(leftoverSaving.exists())

        manager.deleteTask(taskId)

        assertTrue(awaitUntil { manager.downloads.value.isEmpty() && !leftoverSaving.exists() })
        assertTrue(
            "Media3 index entry was not removed on deleteTask",
            awaitUntil {
                // Drain only after index entry disappears.
                val cacheDir = File(context.cacheDir, "media3-cache")
                val dbEntryGone = runCatching {
                    // Check indirectly via cache files shrinking or index lookup after drain below.
                    cacheDir.walkTopDown().none { it.isFile && it.name.endsWith(".exo") }
                }.getOrDefault(false)
                dbEntryGone
            },
        )
        manager.drainBackgroundWork()

        val inspector = StreamDownloader(
            context,
            object : StreamDownloader.Listener {
                override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
                override fun onStreamCompleted(taskId: Long) = Unit
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
                override fun onStreamPaused(taskId: Long, run: Long) = Unit
            },
            resumeImmediately = false,
        )
        try {
            assertNull(
                "deleted stream must be removed from Media3 DownloadIndex",
                inspector.downloadManager.downloadIndex.getDownload("chaya_task_$taskId"),
            )
        } finally {
            inspector.release()
        }
    }

    @Test
    fun `kill plus start other stream never resumes paused or orphaned streams`() = runBlocking {
        serve { path ->
            when {
                path.startsWith("/second/") -> hlsResponse(path, prefix = "/second")
                else -> hlsResponse(path)
            }
        }
        val pausedId = 20L
        val orphanId = 19L
        val pausedUrl = server.url("/paused/master.m3u8").toString()
        val orphanUrl = server.url("/orphan/master.m3u8").toString()

        // Seed pausedId and orphanId in Media3 as QUEUED (simulating process death while active).
        val prev = StreamDownloader(
            context,
            object : StreamDownloader.Listener {
                override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
                override fun onStreamCompleted(taskId: Long) = Unit
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
                override fun onStreamPaused(taskId: Long, run: Long) = Unit
            },
            resumeImmediately = false,
        )
        prev.startStreamDownload(pausedId, pausedUrl, "application/x-mpegURL", userAgent = null)
        prev.startStreamDownload(orphanId, orphanUrl, "application/x-mpegURL", userAgent = null)
        assertTrue(
            awaitUntil {
                val ids = prev.downloadManager.currentDownloads.map { it.request.id }.toSet()
                "chaya_task_$pausedId" in ids && "chaya_task_$orphanId" in ids
            },
        )
        prev.release()

        // Only pausedId is in Room (as DOWNLOADING -> restore() moves it to PAUSED); orphanId is missing from Room.
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = pausedId,
                    url = pausedUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "Paused.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.DOWNLOADING,
                ),
            ),
        )
        requested.clear()

        val manager = newManager()
        manager.restore()
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == pausedId }.state)

        // Start a brand-new second stream.
        manager.startDownload(media(server.url("/second/master.m3u8").toString(), title = "Second"))

        assertTrue(
            "second stream never completed",
            awaitUntil {
                manager.downloads.value.firstOrNull { it.title == "Second" }
                    ?.let { it.state == DownloadState.COMPLETED && it.filePath != null } == true
            },
        )
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == pausedId }.state)
        assertTrue(
            "paused stream must never hit the server: $requested",
            requested.none { it.startsWith("/paused/") },
        )
        assertTrue(
            "orphaned stream must never hit the server: $requested",
            requested.none { it.startsWith("/orphan/") },
        )
        assertTrue(
            "orphaned stream was not removed from Media3 index",
            awaitUntil {
                manager.streamDownloaderForTest()
                    ?.downloadManager?.downloadIndex?.getDownload("chaya_task_$orphanId") == null
            },
        )
        manager.drainBackgroundWork()

        val inspector = StreamDownloader(
            context,
            object : StreamDownloader.Listener {
                override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
                override fun onStreamCompleted(taskId: Long) = Unit
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
                override fun onStreamPaused(taskId: Long, run: Long) = Unit
            },
            resumeImmediately = false,
        )
        try {
            assertNull("orphaned stream must be removed", inspector.downloadManager.downloadIndex.getDownload("chaya_task_$orphanId"))
            assertEquals(
                Download.STATE_STOPPED,
                inspector.downloadManager.downloadIndex.getDownload("chaya_task_$pausedId")?.state,
            )
        } finally {
            inspector.release()
        }
    }

    @Test
    fun `kill mid SavingAsMp4 sweeps saving file and resume exports from cache when manifest returns 403`() = runBlocking {
        verifyExpiredManifestRecovery(expiredHttpCode = 403)
    }

    @Test
    fun `kill mid SavingAsMp4 sweeps saving file and resume exports from cache when manifest returns 410`() = runBlocking {
        verifyExpiredManifestRecovery(expiredHttpCode = 410)
    }

    private suspend fun verifyExpiredManifestRecovery(expiredHttpCode: Int) {
        var expiredCode: Int? = null
        serve { path ->
            expiredCode?.let { MockResponse().setResponseCode(it) } ?: hlsResponse(path)
        }
        val manifestUrl = server.url("/master.m3u8").toString()
        val taskId = 30L

        // Previous process finished downloading segments into Media3 cache (STATE_COMPLETED).
        val prev = StreamDownloader(
            context,
            object : StreamDownloader.Listener {
                override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
                override fun onStreamCompleted(taskId: Long) = Unit
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
                override fun onStreamPaused(taskId: Long, run: Long) = Unit
            },
        )
        prev.startStreamDownload(taskId, manifestUrl, "application/x-mpegURL", userAgent = null)
        assertTrue(awaitUntil { prev.completedDownload(taskId) != null })
        prev.release()

        // Simulate kill mid-SavingAsMp4: Room still has DOWNLOADING, and a leftover .saving file sits in saveDir.
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = taskId,
                    url = manifestUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "MidSave.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.DOWNLOADING,
                ),
            ),
        )
        val orphanedSaving = File(saveDir, "MidSave.mp4.saving").apply { writeBytes(ByteArray(64)) }

        // Signed manifest URL expires before restart.
        expiredCode = expiredHttpCode
        requested.clear()

        val exporter = FakeStreamExporter()
        val manager = newManager(exporter)
        manager.restore()

        assertFalse("restore() must sweep orphaned *.saving files", orphanedSaving.exists())
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == taskId }.state)

        // User taps Resume: must export MP4 from cache without touching the network.
        manager.resumeDownload(taskId)

        assertTrue(
            "resumed stream never exported MP4 from cache",
            awaitUntil {
                manager.downloads.value.single { it.id == taskId }
                    .let { it.state == DownloadState.COMPLETED && it.filePath != null }
            },
        )
        val saved = manager.downloads.value.single { it.id == taskId }
        assertTrue(File(saved.filePath!!).isFile)
        assertEquals(listOf(taskId), exporter.exportedIds.toList())
        assertTrue("resume from cache must not make network requests: $requested", requested.isEmpty())
    }

    @Test
    fun `cold launch with no stream rows and no Media3 state keeps StreamDownloader lazy`() = runBlocking {
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = 1L,
                    url = "https://example.test/video.mp4",
                    pageUrl = "https://example.test/watch",
                    fileName = "video.mp4",
                    mimeType = "video/mp4",
                    state = DownloadState.COMPLETED,
                    filePath = File(saveDir, "video.mp4").absolutePath,
                ),
            ),
        )

        val manager = newManager()
        manager.restore()

        assertFalse("StreamDownloader should remain lazy on non-stream cold launches", manager.hasStreamDownloader)
    }

    private suspend fun seedQueuedMedia3Streams(vararg entries: Pair<Long, String>, run: Long = 0L) {
        val prev = StreamDownloader(
            context,
            object : StreamDownloader.Listener {
                override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
                override fun onStreamCompleted(taskId: Long) = Unit
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
                override fun onStreamPaused(taskId: Long, run: Long) = Unit
            },
            resumeImmediately = false,
        )
        try {
            for ((taskId, url) in entries) {
                prev.startStreamDownload(taskId, url, "application/x-mpegURL", userAgent = null, run = run)
            }
            val expectedIds = entries.map { "chaya_task_${it.first}" }.toSet()
            assertTrue(
                "seeded Media3 entries never appeared in currentDownloads",
                awaitUntil {
                    expectedIds.all { id -> prev.downloadManager.currentDownloads.any { it.request.id == id } }
                },
            )
        } finally {
            prev.release()
        }
    }

    private suspend fun inspectMedia3Download(taskId: Long): Download? {
        val inspector = StreamDownloader(
            context,
            object : StreamDownloader.Listener {
                override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
                override fun onStreamCompleted(taskId: Long) = Unit
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
                override fun onStreamPaused(taskId: Long, run: Long) = Unit
            },
            resumeImmediately = false,
        )
        return try {
            inspector.downloadManager.downloadIndex.getDownload("chaya_task_$taskId")
        } finally {
            inspector.release()
        }
    }

    @Test
    fun `resumeDownload during startup stays active and never starts paused or orphaned streams`() = runBlocking {
        serve { path ->
            when {
                path.startsWith("/target/") -> hlsResponse(path, prefix = "/target")
                path.startsWith("/paused/") -> hlsResponse(path, prefix = "/paused")
                path.startsWith("/orphan/") -> hlsResponse(path, prefix = "/orphan")
                else -> hlsResponse(path)
            }
        }
        val targetId = 41L
        val pausedId = 42L
        val orphanId = 43L
        val targetUrl = server.url("/target/master.m3u8").toString()
        val pausedUrl = server.url("/paused/master.m3u8").toString()
        val orphanUrl = server.url("/orphan/master.m3u8").toString()

        seedQueuedMedia3Streams(targetId to targetUrl, pausedId to pausedUrl, orphanId to orphanUrl)
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = targetId,
                    url = targetUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "Target.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.DOWNLOADING,
                ),
            ),
        )
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = pausedId,
                    url = pausedUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "Paused.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.DOWNLOADING,
                ),
            ),
        )
        requested.clear()

        val reachedReconcile = CompletableDeferred<Unit>()
        val releaseReconcile = CompletableDeferred<Unit>()
        val manager = newManager()
        manager.beforeReconcileStreams = {
            reachedReconcile.complete(Unit)
            releaseReconcile.await()
        }

        val restoreJob = launch(Dispatchers.IO) { manager.restore() }
        reachedReconcile.await()

        assertTrue("downloads must not be published before reconciliation", manager.downloads.value.isEmpty())
        manager.resumeDownload(targetId)
        assertFalse("resumeDownload during startup must not instantiate StreamDownloader early", manager.hasStreamDownloader)

        releaseReconcile.complete(Unit)
        restoreJob.join()

        assertTrue(
            "resumed stream during startup never completed",
            awaitUntil {
                manager.downloads.value.firstOrNull { it.id == targetId }
                    ?.let { it.state == DownloadState.COMPLETED && it.filePath != null } == true
            },
        )
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == pausedId }.state)
        assertTrue("paused stream must never hit server: $requested", requested.none { it.startsWith("/paused/") })
        assertTrue("orphaned stream must never hit server: $requested", requested.none { it.startsWith("/orphan/") })
    }

    @Test
    fun `deleteTask during startup removes stream without starting paused or orphaned streams`() = runBlocking {
        serve { path ->
            when {
                path.startsWith("/doomed/") -> hlsResponse(path, prefix = "/doomed")
                path.startsWith("/paused/") -> hlsResponse(path, prefix = "/paused")
                path.startsWith("/orphan/") -> hlsResponse(path, prefix = "/orphan")
                else -> hlsResponse(path)
            }
        }
        val doomedId = 51L
        val pausedId = 52L
        val orphanId = 53L
        val doomedUrl = server.url("/doomed/master.m3u8").toString()
        val pausedUrl = server.url("/paused/master.m3u8").toString()
        val orphanUrl = server.url("/orphan/master.m3u8").toString()

        seedQueuedMedia3Streams(doomedId to doomedUrl, pausedId to pausedUrl, orphanId to orphanUrl)
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = doomedId,
                    url = doomedUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "Doomed.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.PAUSED,
                ),
            ),
        )
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = pausedId,
                    url = pausedUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "Paused.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.DOWNLOADING,
                ),
            ),
        )
        requested.clear()

        val reachedReconcile = CompletableDeferred<Unit>()
        val releaseReconcile = CompletableDeferred<Unit>()
        val manager = newManager()
        manager.beforeReconcileStreams = {
            reachedReconcile.complete(Unit)
            releaseReconcile.await()
        }

        val restoreJob = launch(Dispatchers.IO) { manager.restore() }
        reachedReconcile.await()

        manager.deleteTask(doomedId)
        assertFalse("deleteTask during startup must not instantiate StreamDownloader early", manager.hasStreamDownloader)

        releaseReconcile.complete(Unit)
        restoreJob.join()

        assertTrue(
            "deleted task must disappear from downloads list",
            awaitUntil { manager.downloads.value.none { it.id == doomedId } },
        )
        assertTrue(
            "deleted task must be removed from Room",
            awaitUntil { dao.getAllOnce().none { it.id == doomedId } },
        )
        assertTrue(
            "deleted task must be removed from Media3 index",
            awaitUntil {
                manager.streamDownloaderForTest()
                    ?.downloadManager?.downloadIndex?.getDownload("chaya_task_$doomedId") == null
            },
        )
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == pausedId }.state)
        assertTrue("doomed stream must never hit server: $requested", requested.none { it.startsWith("/doomed/") })
        assertTrue("paused stream must never hit server: $requested", requested.none { it.startsWith("/paused/") })
        assertTrue("orphaned stream must never hit server: $requested", requested.none { it.startsWith("/orphan/") })
    }

    @Test
    fun `saveAsFile during startup waits for reconciliation and exports without starting sibling streams`() = runBlocking {
        serve { path ->
            when {
                path.startsWith("/cached/") -> hlsResponse(path, prefix = "/cached")
                path.startsWith("/paused/") -> hlsResponse(path, prefix = "/paused")
                path.startsWith("/orphan/") -> hlsResponse(path, prefix = "/orphan")
                else -> hlsResponse(path)
            }
        }
        val cachedId = 61L
        val pausedId = 62L
        val orphanId = 63L
        val cachedUrl = server.url("/cached/master.m3u8").toString()
        val pausedUrl = server.url("/paused/master.m3u8").toString()
        val orphanUrl = server.url("/orphan/master.m3u8").toString()

        // Seed cachedId as completed in Media3 and pausedId/orphanId as queued.
        val prev = StreamDownloader(
            context,
            object : StreamDownloader.Listener {
                override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
                override fun onStreamCompleted(taskId: Long) = Unit
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
                override fun onStreamPaused(taskId: Long, run: Long) = Unit
            },
        )
        prev.startStreamDownload(cachedId, cachedUrl, "application/x-mpegURL", userAgent = null)
        assertTrue(awaitUntil { prev.completedDownload(cachedId) != null })
        prev.release()
        seedQueuedMedia3Streams(pausedId to pausedUrl, orphanId to orphanUrl)

        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = cachedId,
                    url = cachedUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "Cached.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.COMPLETED,
                    filePath = null,
                ),
            ),
        )
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = pausedId,
                    url = pausedUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "Paused.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.DOWNLOADING,
                ),
            ),
        )
        requested.clear()

        val reachedReconcile = CompletableDeferred<Unit>()
        val releaseReconcile = CompletableDeferred<Unit>()
        val exportStarted = CompletableDeferred<Unit>()
        val exporter = object : StreamExporter {
            val exportedIds = CopyOnWriteArrayList<Long>()
            override fun cachedBytes(taskId: Long): Long = 2L * SEGMENT_BYTES
            override suspend fun export(taskId: Long, output: File, onProgress: (Float) -> Unit): StreamExport {
                exportStarted.complete(Unit)
                exportedIds += taskId
                output.writeBytes(ByteArray(1024))
                onProgress(1f)
                return StreamExport(hasVideo = true, reencoded = false)
            }
            override fun removeCached(taskId: Long) = Unit
        }
        val manager = newManager(exporter = exporter)
        manager.beforeReconcileStreams = {
            reachedReconcile.complete(Unit)
            releaseReconcile.await()
        }

        val restoreJob = launch(Dispatchers.IO) { manager.restore() }
        reachedReconcile.await()

        assertTrue("downloads must not be published before reconciliation", manager.downloads.value.isEmpty())
        manager.saveAsFile(cachedId)
        assertFalse("saveAsFile during startup must not instantiate StreamDownloader early", manager.hasStreamDownloader)
        assertFalse("saveAsFile during startup must not start export before restore finishes", exportStarted.isCompleted)

        releaseReconcile.complete(Unit)
        restoreJob.join()

        assertTrue(
            "saveAsFile pressed during startup must export after restore finishes",
            awaitUntil {
                manager.downloads.value.single { it.id == cachedId }
                    .let { it.state == DownloadState.COMPLETED && it.filePath != null }
            },
        )
        assertEquals(listOf(cachedId), exporter.exportedIds.toList())
        assertTrue("paused stream must never hit server: $requested", requested.none { it.startsWith("/paused/") })
        assertTrue("orphaned stream must never hit server: $requested", requested.none { it.startsWith("/orphan/") })
    }

    @Test
    fun `pauseDownload during startup on WAITING_FOR_NETWORK stream stands and never hits server`() = runBlocking {
        serve { path ->
            when {
                path.startsWith("/waiting/") -> hlsResponse(path, prefix = "/waiting")
                path.startsWith("/paused/") -> hlsResponse(path, prefix = "/paused")
                path.startsWith("/orphan/") -> hlsResponse(path, prefix = "/orphan")
                else -> hlsResponse(path)
            }
        }
        val waitingId = 71L
        val pausedId = 72L
        val orphanId = 73L
        val waitingUrl = server.url("/waiting/master.m3u8").toString()
        val pausedUrl = server.url("/paused/master.m3u8").toString()
        val orphanUrl = server.url("/orphan/master.m3u8").toString()

        seedQueuedMedia3Streams(waitingId to waitingUrl, pausedId to pausedUrl, orphanId to orphanUrl)
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = waitingId,
                    url = waitingUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "Waiting.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.WAITING_FOR_NETWORK,
                ),
            ),
        )
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = pausedId,
                    url = pausedUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "Paused.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.DOWNLOADING,
                ),
            ),
        )
        requested.clear()

        val reachedReconcile = CompletableDeferred<Unit>()
        val releaseReconcile = CompletableDeferred<Unit>()
        val manager = newManager()
        manager.beforeReconcileStreams = {
            reachedReconcile.complete(Unit)
            releaseReconcile.await()
        }

        val restoreJob = launch(Dispatchers.IO) { manager.restore() }
        reachedReconcile.await()

        manager.pauseDownload(waitingId)
        assertFalse("pauseDownload during startup must not instantiate StreamDownloader early", manager.hasStreamDownloader)

        releaseReconcile.complete(Unit)
        restoreJob.join()

        assertTrue(
            "waiting stream paused during startup must become PAUSED",
            awaitUntil { manager.downloads.value.firstOrNull { it.id == waitingId }?.state == DownloadState.PAUSED },
        )
        assertTrue(
            "Room must persist PAUSED for stream paused during startup",
            awaitUntil { dao.getAllOnce().firstOrNull { it.id == waitingId }?.state == DownloadState.PAUSED },
        )
        // Media3 removes an entry in its own time: draining releases it, which would stop the removal half way.
        assertTrue(
            "orphaned stream must be removed from Media3's index",
            awaitUntil {
                manager.streamDownloaderForTest()?.downloadManager?.downloadIndex?.getDownload("chaya_task_$orphanId") == null
            },
        )
        manager.drainBackgroundWork()

        assertEquals(Download.STATE_STOPPED, inspectMedia3Download(waitingId)?.state)
        assertEquals(Download.STATE_STOPPED, inspectMedia3Download(pausedId)?.state)
        assertNull(inspectMedia3Download(orphanId))
        assertTrue("paused waiting stream must never hit server: $requested", requested.none { it.startsWith("/waiting/") })
        assertTrue("paused sibling stream must never hit server: $requested", requested.none { it.startsWith("/paused/") })
        assertTrue("orphaned stream must never hit server: $requested", requested.none { it.startsWith("/orphan/") })
    }

    @Test
    fun `cancelDownload during startup on WAITING_FOR_NETWORK stream stands and never hits server`() = runBlocking {
        serve { path ->
            when {
                path.startsWith("/waiting/") -> hlsResponse(path, prefix = "/waiting")
                path.startsWith("/paused/") -> hlsResponse(path, prefix = "/paused")
                path.startsWith("/orphan/") -> hlsResponse(path, prefix = "/orphan")
                else -> hlsResponse(path)
            }
        }
        val waitingId = 81L
        val pausedId = 82L
        val orphanId = 83L
        val waitingUrl = server.url("/waiting/master.m3u8").toString()
        val pausedUrl = server.url("/paused/master.m3u8").toString()
        val orphanUrl = server.url("/orphan/master.m3u8").toString()

        seedQueuedMedia3Streams(waitingId to waitingUrl, pausedId to pausedUrl, orphanId to orphanUrl)
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = waitingId,
                    url = waitingUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "WaitingCancel.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.WAITING_FOR_NETWORK,
                ),
            ),
        )
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = pausedId,
                    url = pausedUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "Paused.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.DOWNLOADING,
                ),
            ),
        )
        requested.clear()

        val reachedReconcile = CompletableDeferred<Unit>()
        val releaseReconcile = CompletableDeferred<Unit>()
        val manager = newManager()
        manager.beforeReconcileStreams = {
            reachedReconcile.complete(Unit)
            releaseReconcile.await()
        }

        val restoreJob = launch(Dispatchers.IO) { manager.restore() }
        reachedReconcile.await()

        manager.cancelDownload(waitingId)
        assertFalse("cancelDownload during startup must not instantiate StreamDownloader early", manager.hasStreamDownloader)

        releaseReconcile.complete(Unit)
        restoreJob.join()

        assertTrue(
            "waiting stream cancelled during startup must become CANCELLED",
            awaitUntil { manager.downloads.value.firstOrNull { it.id == waitingId }?.state == DownloadState.CANCELLED },
        )
        assertTrue(
            "Room must persist CANCELLED for stream cancelled during startup",
            awaitUntil { dao.getAllOnce().firstOrNull { it.id == waitingId }?.state == DownloadState.CANCELLED },
        )
        // Media3 removes an entry in its own time: draining releases it, which would stop the removal half way.
        assertTrue(
            "orphaned stream must be removed from Media3's index",
            awaitUntil {
                manager.streamDownloaderForTest()?.downloadManager?.downloadIndex?.getDownload("chaya_task_$orphanId") == null
            },
        )
        manager.drainBackgroundWork()

        assertEquals(Download.STATE_STOPPED, inspectMedia3Download(waitingId)?.state)
        assertEquals(Download.STATE_STOPPED, inspectMedia3Download(pausedId)?.state)
        assertNull(inspectMedia3Download(orphanId))
        assertTrue("cancelled stream must never hit server: $requested", requested.none { it.startsWith("/waiting/") })
        assertTrue("paused sibling stream must never hit server: $requested", requested.none { it.startsWith("/paused/") })
        assertTrue("orphaned stream must never hit server: $requested", requested.none { it.startsWith("/orphan/") })
    }

    @Test
    fun `resumeDownload then pauseDownload during startup leaves task PAUSED`() = runBlocking {
        serve { path ->
            when {
                path.startsWith("/target/") -> hlsResponse(path, prefix = "/target")
                else -> hlsResponse(path)
            }
        }
        val targetId = 91L
        val targetUrl = server.url("/target/master.m3u8").toString()

        seedQueuedMedia3Streams(targetId to targetUrl)
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = targetId,
                    url = targetUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "Toggle.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.DOWNLOADING,
                ),
            ),
        )
        requested.clear()

        val reachedReconcile = CompletableDeferred<Unit>()
        val releaseReconcile = CompletableDeferred<Unit>()
        val manager = newManager()
        manager.beforeReconcileStreams = {
            reachedReconcile.complete(Unit)
            releaseReconcile.await()
        }

        val restoreJob = launch(Dispatchers.IO) { manager.restore() }
        reachedReconcile.await()

        manager.resumeDownload(targetId)
        manager.pauseDownload(targetId)

        releaseReconcile.complete(Unit)
        restoreJob.join()
        manager.drainBackgroundWork()

        assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == targetId }.state)
        assertEquals(Download.STATE_STOPPED, inspectMedia3Download(targetId)?.state)
        assertTrue("paused stream must not hit server after resume+pause during startup: $requested", requested.isEmpty())
    }

    @Test
    fun `unreconcilable Media3 cache still publishes restored downloads list`() = runBlocking {
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = 101L,
                    url = "https://example.test/live/master.m3u8",
                    pageUrl = "https://example.test/watch",
                    fileName = "BrokenStream.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.DOWNLOADING,
                ),
            ),
        )
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = 102L,
                    url = "https://example.test/movie.mp4",
                    pageUrl = "https://example.test/watch",
                    fileName = "Movie.mp4",
                    mimeType = "video/mp4",
                    state = DownloadState.COMPLETED,
                    filePath = File(saveDir, "Movie.mp4").absolutePath,
                ),
            ),
        )
        // Hold Media3's cache lock so StreamDownloader construction fails during reconciliation.
        val holder = StreamDownloader(
            context,
            object : StreamDownloader.Listener {
                override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
                override fun onStreamCompleted(taskId: Long) = Unit
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
                override fun onStreamPaused(taskId: Long, run: Long) = Unit
            },
            resumeImmediately = false,
        )
        try {
            val manager = newManager()
            manager.restore()

            assertTrue("restored must become true even when stream reconciliation fails", manager.restored.value)
            assertEquals(setOf(101L, 102L), manager.downloads.value.map { it.id }.toSet())
            assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == 101L }.state)
            assertEquals(DownloadState.COMPLETED, manager.downloads.value.single { it.id == 102L }.state)
        } finally {
            holder.release()
        }
    }

    @Test
    fun `an unreadable Media3 entry neither holds up other streams nor lets a paused one start`() = runBlocking {
        serve { path ->
            when {
                path.startsWith("/target/") -> hlsResponse(path, prefix = "/target")
                path.startsWith("/paused/") -> hlsResponse(path, prefix = "/paused")
                else -> hlsResponse(path)
            }
        }
        val brokenId = 121L
        val pausedId = 122L
        val targetId = 123L
        val brokenUrl = server.url("/broken/master.m3u8").toString()
        val pausedUrl = server.url("/paused/master.m3u8").toString()
        val targetUrl = server.url("/target/master.m3u8").toString()

        seedQueuedMedia3Streams(brokenId to brokenUrl, pausedId to pausedUrl)
        // A failed entry with stream keys Media3 can't parse. Media3 doesn't load failed entries itself at start;
        // reconciliation reads every one.
        StandaloneDatabaseProvider(context).use { provider ->
            provider.writableDatabase.execSQL(
                "UPDATE ExoPlayerDownloads SET state = ${Download.STATE_FAILED}, stream_keys = 'broken' " +
                    "WHERE id = 'chaya_task_$brokenId'",
            )
        }
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = pausedId,
                    url = pausedUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "Paused.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.DOWNLOADING,
                ),
            ),
        )
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = targetId,
                    url = targetUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "Target.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.PAUSED,
                ),
            ),
        )
        requested.clear()

        val manager = newManager()
        manager.restore()
        manager.resumeDownload(targetId)

        assertTrue(
            "a stream started after a failed reconciliation never completed",
            awaitUntil { manager.downloads.value.single { it.id == targetId }.state == DownloadState.COMPLETED },
        )
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == pausedId }.state)
        assertTrue("paused stream must never hit server: $requested", requested.none { it.startsWith("/paused/") })
    }

    @Test
    fun `an action that fails during startup does not hold up the ones after it`() = runBlocking {
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = 131L,
                    url = "https://example.test/live/master.m3u8",
                    pageUrl = "https://example.test/watch",
                    fileName = "BrokenStream.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.PAUSED,
                ),
            ),
        )
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = 132L,
                    url = "https://example.test/movie.mp4",
                    pageUrl = "https://example.test/watch",
                    fileName = "Movie.mp4",
                    mimeType = "video/mp4",
                    state = DownloadState.PAUSED,
                ),
            ),
        )
        // Hold Media3's cache lock, so deleting the stream fails when it asks for the stream downloader.
        val holder = StreamDownloader(
            context,
            object : StreamDownloader.Listener {
                override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
                override fun onStreamCompleted(taskId: Long) = Unit
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
                override fun onStreamPaused(taskId: Long, run: Long) = Unit
            },
            resumeImmediately = false,
        )
        try {
            val manager = newManager()
            manager.beforeReconcileStreams = {
                manager.deleteTask(131L)
                manager.deleteTask(132L)
            }
            manager.restore()

            assertTrue(
                "an action queued behind a failing one never ran",
                awaitUntil { manager.downloads.value.none { it.id == 132L } },
            )
        } finally {
            holder.release()
        }
    }

    @Test
    fun `restored WAITING_FOR_NETWORK stream receives Media3 progress and completes after downloads are published`() = runBlocking {
        serve { path ->
            when {
                path.startsWith("/waiting/") -> hlsResponse(path, prefix = "/waiting")
                path.startsWith("/paused/") -> hlsResponse(path, prefix = "/paused")
                else -> hlsResponse(path)
            }
        }
        val waitingId = 111L
        val pausedId = 112L
        val waitingUrl = server.url("/waiting/master.m3u8").toString()
        val pausedUrl = server.url("/paused/master.m3u8").toString()

        seedQueuedMedia3Streams(waitingId to waitingUrl, pausedId to pausedUrl)
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = waitingId,
                    url = waitingUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "WaitingResumed.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.WAITING_FOR_NETWORK,
                ),
            ),
        )
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = pausedId,
                    url = pausedUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "Paused.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.DOWNLOADING,
                ),
            ),
        )
        requested.clear()

        val exporter = FakeStreamExporter()
        val manager = newManager(exporter)
        manager.restore()

        assertTrue(
            "restored WAITING_FOR_NETWORK stream must complete with exported MP4",
            awaitUntil {
                manager.downloads.value.firstOrNull { it.id == waitingId }
                    ?.let { it.state == DownloadState.COMPLETED && it.filePath != null } == true
            },
        )
        assertEquals(listOf(waitingId), exporter.exportedIds.toList())
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == pausedId }.state)
        assertTrue("paused sibling stream must never hit server: $requested", requested.none { it.startsWith("/paused/") })
    }

    @Test
    fun `restored WAITING_FOR_NETWORK stream sends stored headers on auto-resume without persisting cookies`() = runBlocking {
        val seenHeaders = CopyOnWriteArrayList<Triple<String?, String?, String?>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requested += path
                seenHeaders += Triple(
                    request.getHeader("User-Agent"),
                    request.getHeader("Referer"),
                    request.getHeader("Origin"),
                )
                return hlsResponse(path, prefix = "/waiting")
            }
        }
        server.start()

        val waitingId = 141L
        val waitingUrl = server.url("/waiting/master.m3u8").toString()
        seedQueuedMedia3Streams(waitingId to waitingUrl)
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = waitingId,
                    url = waitingUrl,
                    pageUrl = "https://fallback.example/page",
                    fileName = "WaitingHeaders.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.WAITING_FOR_NETWORK,
                    requestHeaders = mapOf(
                        "User-Agent" to "CustomUA/Restart",
                        "Referer" to "https://player.example/frame/9",
                        "Cookie" to "secret=must-not-persist",
                        "Authorization" to "Bearer must-not-persist",
                    ),
                ),
            ),
        )
        // Verify credential headers were scrubbed before hitting SQLite.
        val storedRow = dao.getAllOnce().single { it.id == waitingId }
        val storedHeadersJson = storedRow.requestHeaders.orEmpty()
        assertFalse("Cookie must never be stored in Room: $storedHeadersJson", storedHeadersJson.contains("Cookie", ignoreCase = true))
        assertFalse("Authorization must never be stored in Room: $storedHeadersJson", storedHeadersJson.contains("Authorization", ignoreCase = true))
        requested.clear()

        val exporter = FakeStreamExporter()
        val manager = newManager(exporter)
        manager.restore()

        assertTrue(
            "auto-resumed WAITING_FOR_NETWORK stream never completed",
            awaitUntil {
                manager.downloads.value.firstOrNull { it.id == waitingId }
                    ?.let { it.state == DownloadState.COMPLETED && it.filePath != null } == true
            },
        )
        assertEquals(4, seenHeaders.size)
        for ((ua, referer, origin) in seenHeaders) {
            assertEquals("CustomUA/Restart", ua)
            assertEquals("https://player.example/frame/9", referer)
            assertEquals("https://player.example", origin)
        }
    }

    @Test
    fun `manual resumeDownload after restore sends stored headers`() = runBlocking {
        val seenHeaders = CopyOnWriteArrayList<Triple<String?, String?, String?>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requested += path
                seenHeaders += Triple(
                    request.getHeader("User-Agent"),
                    request.getHeader("Referer"),
                    request.getHeader("Origin"),
                )
                return hlsResponse(path, prefix = "/manual")
            }
        }
        server.start()

        val pausedId = 142L
        val pausedUrl = server.url("/manual/master.m3u8").toString()
        seedQueuedMedia3Streams(pausedId to pausedUrl)
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = pausedId,
                    url = pausedUrl,
                    pageUrl = "https://watch.example/episode/4",
                    fileName = "ManualResume.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.DOWNLOADING,
                    requestHeaders = mapOf(
                        "User-Agent" to "CustomUA/ManualResume",
                    ),
                ),
            ),
        )
        requested.clear()

        val manager = newManager()
        manager.restore()
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == pausedId }.state)
        assertTrue("paused stream must not hit server before resume: $requested", requested.isEmpty())

        manager.resumeDownload(pausedId)

        assertTrue(
            "manually resumed stream never completed",
            awaitUntil {
                manager.downloads.value.single { it.id == pausedId }
                    .let { it.state == DownloadState.COMPLETED && it.filePath != null }
            },
        )
        assertEquals(4, seenHeaders.size)
        for ((ua, referer, origin) in seenHeaders) {
            assertEquals("CustomUA/ManualResume", ua)
            assertEquals("https://watch.example/episode/4", referer)
            assertEquals("https://watch.example", origin)
        }
    }

    @Test
    fun `streamPlaybackFor while another stream downloads does not alter active download headers`() = runBlocking {
        val activeHeaders = CopyOnWriteArrayList<Triple<String?, String?, String?>>()
        val playbackHeaders = CopyOnWriteArrayList<Triple<String?, String?, String?>>()
        val activeMidFlight = CountDownLatch(1)
        val playbackDone = CountDownLatch(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/cached/playback.ts" -> {
                        playbackHeaders += Triple(
                            request.getHeader("User-Agent"),
                            request.getHeader("Referer"),
                            request.getHeader("Origin"),
                        )
                        MockResponse()
                            .setHeader("Content-Type", "video/mp2t")
                            .setBody(Buffer().write(ByteArray(256) { 0x47 }))
                    }
                    path.startsWith("/active/") -> {
                        activeHeaders += Triple(
                            request.getHeader("User-Agent"),
                            request.getHeader("Referer"),
                            request.getHeader("Origin"),
                        )
                        if (path == "/active/low/index.m3u8") {
                            activeMidFlight.countDown()
                            assertTrue("playback never finished", playbackDone.await(10, TimeUnit.SECONDS))
                        }
                        hlsResponse(path, prefix = "/active")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val cachedId = 143L
        val cachedUrl = server.url("/cached/master.m3u8").toString()
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = cachedId,
                    url = cachedUrl,
                    pageUrl = "https://play.example/cached",
                    fileName = "CachedPlay.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.COMPLETED,
                    filePath = null,
                    requestHeaders = mapOf(
                        "User-Agent" to "UA-Cached-Playback",
                        "Referer" to "https://play.example/cached",
                    ),
                ),
            ),
        )

        val manager = newManager()
        manager.restore()

        manager.startDownload(
            media(server.url("/active/master.m3u8").toString(), title = "ActiveDownload").copy(
                pageUrl = "https://active.example/watch",
            ),
            subtitles = null,
            requestHeaders = mapOf("User-Agent" to "UA-Active-Download"),
        )
        assertTrue("active download never reached playlist", activeMidFlight.await(10, TimeUnit.SECONDS))

        val playback = checkNotNull(manager.streamPlaybackFor(cachedId))
        val source = playback.factory.createDataSource()
        try {
            source.open(DataSpec(Uri.parse(server.url("/cached/playback.ts").toString())))
            val buf = ByteArray(256)
            assertTrue(source.read(buf, 0, buf.size) > 0)
        } finally {
            source.close()
            playbackDone.countDown()
        }

        assertTrue(
            "active download never completed",
            awaitUntil {
                manager.downloads.value.firstOrNull { it.title == "ActiveDownload" }
                    ?.let { it.state == DownloadState.COMPLETED && it.filePath != null } == true
            },
        )
        assertEquals(4, activeHeaders.size)
        for ((ua, referer, origin) in activeHeaders) {
            assertEquals("UA-Active-Download", ua)
            assertEquals("https://active.example/watch", referer)
            assertEquals("https://active.example", origin)
        }
        assertEquals(1, playbackHeaders.size)
        assertEquals(Triple("UA-Cached-Playback", "https://play.example/cached", "https://play.example"), playbackHeaders.single())
    }

    @Test
    fun `restored WAITING_FOR_NETWORK stream while online sends stored headers and fails cleanly instead of hanging`() = runBlocking {
        val seenHeaders = CopyOnWriteArrayList<Triple<String?, String?, String?>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requested += path
                seenHeaders += Triple(
                    request.getHeader("User-Agent"),
                    request.getHeader("Referer"),
                    request.getHeader("Origin"),
                )
                return MockResponse().setResponseCode(403)
            }
        }
        server.start()

        val waitingId = 151L
        val waitingUrl = server.url("/online-waiting/master.m3u8").toString()
        seedQueuedMedia3Streams(waitingId to waitingUrl, run = 2L)
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = waitingId,
                    url = waitingUrl,
                    pageUrl = "https://fallback.example/page",
                    fileName = "OnlineWaitingFail.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.WAITING_FOR_NETWORK,
                    requestHeaders = mapOf(
                        "User-Agent" to "CustomUA/OnlineWaiting",
                        "Referer" to "https://player.example/online/1",
                    ),
                ),
            ),
        )
        requested.clear()

        val monitor = FakeNetworkMonitor(initialOnline = true)
        val manager = newManager(networkMonitor = monitor)
        val reachedResume = CompletableDeferred<Unit>()
        val releaseResume = CompletableDeferred<Unit>()
        manager.beforeResumeTakes = {
            reachedResume.complete(Unit)
            runBlocking { releaseResume.await() }
        }
        try {
            manager.restore()
            reachedResume.await()
            assertTrue(
                "waiting stream must be paused in Media3 before DownloadManager resumes it",
                awaitUntil {
                    manager.streamDownloaderForTest()?.downloadManager?.downloadIndex
                        ?.getDownload("chaya_task_$waitingId")?.state == Download.STATE_STOPPED
                },
            )
            assertTrue("waiting stream must not hit server before DownloadManager resumes it: $requested", requested.isEmpty())
        } finally {
            releaseResume.complete(Unit)
        }

        assertTrue(
            "restored WAITING_FOR_NETWORK stream must transition to FAILED on 403 instead of hanging in DOWNLOADING",
            awaitUntil { manager.downloads.value.single { it.id == waitingId }.state == DownloadState.FAILED },
        )
        val failed = manager.downloads.value.single { it.id == waitingId }
        assertTrue("failed stream must offer Try again", failed.state.canResume)
        assertTrue("DownloadManager must own a fresh run after restore", manager.currentRunForTest(waitingId) >= 1L)
        assertTrue(
            "Room must persist FAILED for rejected restored waiting stream",
            awaitUntil { dao.getAllOnce().single { it.id == waitingId }.state == DownloadState.FAILED },
        )
        assertTrue("server must have received at least one request", seenHeaders.isNotEmpty())
        for ((ua, referer, origin) in seenHeaders) {
            assertEquals("CustomUA/OnlineWaiting", ua)
            assertEquals("https://player.example/online/1", referer)
            assertEquals("https://player.example", origin)
        }
    }

    @Test
    fun `restored WAITING_FOR_NETWORK stream while offline stays stopped during debounce, resumes on reconnect with headers, and fails cleanly`() = runBlocking {
        val seenHeaders = CopyOnWriteArrayList<Triple<String?, String?, String?>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requested += path
                seenHeaders += Triple(
                    request.getHeader("User-Agent"),
                    request.getHeader("Referer"),
                    request.getHeader("Origin"),
                )
                return MockResponse().setResponseCode(403)
            }
        }
        server.start()

        val waitingId = 152L
        val waitingUrl = server.url("/offline-waiting/master.m3u8").toString()
        seedQueuedMedia3Streams(waitingId to waitingUrl, run = 2L)
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = waitingId,
                    url = waitingUrl,
                    pageUrl = "https://fallback.example/page",
                    fileName = "OfflineWaitingFail.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.WAITING_FOR_NETWORK,
                    requestHeaders = mapOf(
                        "User-Agent" to "CustomUA/OfflineWaiting",
                        "Referer" to "https://player.example/offline/2",
                    ),
                ),
            ),
        )
        requested.clear()

        // ConnectivityManager in setUp() advertises validated internet, simulating Media3's RequirementsWatcher
        // seeing network before AndroidNetworkMonitor's 2,000 ms debounce emits online.
        val monitor = FakeNetworkMonitor(initialOnline = false)
        val manager = newManager(networkMonitor = monitor)
        manager.restore()

        assertTrue(
            "offline waiting stream must be paused in Media3 during startup reconciliation",
            awaitUntil {
                manager.streamDownloaderForTest()?.downloadManager?.downloadIndex
                    ?.getDownload("chaya_task_$waitingId")?.state == Download.STATE_STOPPED
            },
        )
        assertEquals(DownloadState.WAITING_FOR_NETWORK, manager.downloads.value.single { it.id == waitingId }.state)
        assertTrue("offline waiting stream must not hit server before validated reconnect: $requested", requested.isEmpty())

        // Validated reconnect arrives after debounce.
        monitor.setOnline(true)

        assertTrue(
            "reconnected WAITING_FOR_NETWORK stream must transition to FAILED on 403 instead of hanging in DOWNLOADING",
            awaitUntil { manager.downloads.value.single { it.id == waitingId }.state == DownloadState.FAILED },
        )
        val failed = manager.downloads.value.single { it.id == waitingId }
        assertTrue("failed stream must offer Try again", failed.state.canResume)
        assertTrue("DownloadManager must own a fresh run after reconnect", manager.currentRunForTest(waitingId) >= 1L)
        assertTrue(
            "Room must persist FAILED after reconnect rejection",
            awaitUntil { dao.getAllOnce().single { it.id == waitingId }.state == DownloadState.FAILED },
        )
        assertTrue("server must have received at least one request after reconnect", seenHeaders.isNotEmpty())
        for ((ua, referer, origin) in seenHeaders) {
            assertEquals("CustomUA/OfflineWaiting", ua)
            assertEquals("https://player.example/offline/2", referer)
            assertEquals("https://player.example", origin)
        }
    }

    @Test
    fun `restored WAITING_FOR_NETWORK stream with no network monitor resumes with headers and fails cleanly`() = runBlocking {
        val seenHeaders = CopyOnWriteArrayList<Triple<String?, String?, String?>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requested += path
                seenHeaders += Triple(
                    request.getHeader("User-Agent"),
                    request.getHeader("Referer"),
                    request.getHeader("Origin"),
                )
                return MockResponse().setResponseCode(403)
            }
        }
        server.start()

        val waitingId = 153L
        val waitingUrl = server.url("/no-monitor-waiting/master.m3u8").toString()
        seedQueuedMedia3Streams(waitingId to waitingUrl, run = 2L)
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = waitingId,
                    url = waitingUrl,
                    pageUrl = "https://fallback.example/page",
                    fileName = "NoMonitorWaitingFail.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.WAITING_FOR_NETWORK,
                    requestHeaders = mapOf(
                        "User-Agent" to "CustomUA/NoMonitor",
                        "Referer" to "https://player.example/nomonitor/3",
                    ),
                ),
            ),
        )
        requested.clear()

        val manager = newManager(networkMonitor = null)
        manager.restore()

        assertTrue(
            "WAITING_FOR_NETWORK stream without networkMonitor must resume and fail cleanly on 403",
            awaitUntil { manager.downloads.value.single { it.id == waitingId }.state == DownloadState.FAILED },
        )
        val failed = manager.downloads.value.single { it.id == waitingId }
        assertTrue("failed stream must offer Try again", failed.state.canResume)
        assertTrue("DownloadManager must own a fresh run after restore", manager.currentRunForTest(waitingId) >= 1L)
        assertTrue(
            "Room must persist FAILED when networkMonitor is null",
            awaitUntil { dao.getAllOnce().single { it.id == waitingId }.state == DownloadState.FAILED },
        )
        assertTrue("server must have received at least one request", seenHeaders.isNotEmpty())
        for ((ua, referer, origin) in seenHeaders) {
            assertEquals("CustomUA/NoMonitor", ua)
            assertEquals("https://player.example/nomonitor/3", referer)
            assertEquals("https://player.example", origin)
        }
    }

    @Test
    fun `pause-resume stream entering WAITING_FOR_NETWORK survives process kill, fails cleanly, and stops pinning DownloadService`() = runBlocking {
        val rejectAfterRestart = AtomicBoolean(false)
        val firstSegReached = CountDownLatch(1)
        val releaseFirstSeg = CountDownLatch(1)
        val resumedSegReached = CountDownLatch(1)
        val releaseResumedSeg = CountDownLatch(1)
        val firstRun = AtomicBoolean(true)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requested += path
                if (rejectAfterRestart.get()) {
                    return MockResponse().setResponseCode(403)
                }
                if (path == "/lifecycle/low/seg0.ts") {
                    if (firstRun.compareAndSet(true, false)) {
                        firstSegReached.countDown()
                        releaseFirstSeg.await(10, TimeUnit.SECONDS)
                        return MockResponse().setResponseCode(500)
                    } else {
                        resumedSegReached.countDown()
                        releaseResumedSeg.await(10, TimeUnit.SECONDS)
                        return MockResponse().setResponseCode(500)
                    }
                }
                return hlsResponse(path, prefix = "/lifecycle")
            }
        }
        server.start()

        val streamUrl = server.url("/lifecycle/master.m3u8").toString()
        val monitor1 = FakeNetworkMonitor(initialOnline = true)
        val manager1 = newManager(networkMonitor = monitor1)
        manager1.restore()

        try {
            // Start, pause, then resume so DownloadManager persists run >= 1 into Media3 DownloadRequest.data.
            manager1.startDownload(
                media(streamUrl, title = "LifecycleStream").copy(pageUrl = "https://lifecycle.example/watch"),
                subtitles = null,
                requestHeaders = mapOf("User-Agent" to "CustomUA/Lifecycle"),
            )
            assertTrue("first run never reached seg0.ts", firstSegReached.await(10, TimeUnit.SECONDS))
            val id = manager1.downloads.value.single().id
            manager1.pauseDownload(id)
            assertTrue("task never paused", awaitUntil { manager1.downloads.value.single { it.id == id }.state == DownloadState.PAUSED })
            releaseFirstSeg.countDown()

            manager1.resumeDownload(id)
            assertTrue("resumed stream never reached seg0.ts with run >= 1", resumedSegReached.await(10, TimeUnit.SECONDS))
            assertTrue("resumed stream must have run >= 1", manager1.currentRunForTest(id) >= 1L)

            // Drain Media3's initial STATE_DOWNLOADING main-looper callback before moving to WAITING_FOR_NETWORK.
            shadowOf(Looper.getMainLooper()).idle()
            monitor1.setOnline(false)
            manager1.onStreamWaitingForNetwork(id)
            assertTrue(
                "Room must persist WAITING_FOR_NETWORK before process kill",
                awaitUntil { dao.getAllOnce().single { it.id == id }.state == DownloadState.WAITING_FOR_NETWORK },
            )

            // Simulate process kill while stream is still mid-download (before releasing the blocked segment).
            rejectAfterRestart.set(true)
            manager1.releaseStreamDownloaders()
            manager1.drainBackgroundWork()
        } finally {
            releaseFirstSeg.countDown()
            releaseResumedSeg.countDown()
        }

        // After restart, signed URL has expired (403). Wire DownloadService to the restored DownloadManager.
        val id = dao.getAllOnce().single().id
        val monitor2 = FakeNetworkMonitor(initialOnline = true)
        val manager2 = newManager(networkMonitor = monitor2)
        val app = context as ChayaApplication
        val dmField = ChayaApplication::class.java.getDeclaredField("downloadManager").apply { isAccessible = true }
        val originalManager = dmField.get(app) as DownloadManager
        dmField.set(app, manager2)
        val serviceController = Robolectric.buildService(DownloadService::class.java).create()
        val reachedResume = CompletableDeferred<Unit>()
        val releaseResume = CompletableDeferred<Unit>()
        manager2.beforeResumeTakes = {
            reachedResume.complete(Unit)
            runBlocking { releaseResume.await() }
        }
        try {
            manager2.restore()
            serviceController.startCommand(0, 0)
            val service = serviceController.get()
            reachedResume.await()
            assertTrue(
                "restored waiting stream must stay paused in Media3 until DownloadManager takes it",
                awaitUntil {
                    manager2.streamDownloaderForTest()?.downloadManager?.downloadIndex
                        ?.getDownload("chaya_task_$id")?.state == Download.STATE_STOPPED
                },
            )
            releaseResume.complete(Unit)

            assertTrue(
                "restored pause-resume waiting stream must transition to FAILED instead of hanging",
                awaitUntil { manager2.downloads.value.single { it.id == id }.state == DownloadState.FAILED },
            )
            val failed = manager2.downloads.value.single { it.id == id }
            assertTrue("Try again must be available on failed stream", failed.state.canResume)
            assertTrue(
                "Room must persist FAILED after restore",
                awaitUntil { dao.getAllOnce().single { it.id == id }.state == DownloadState.FAILED },
            )
            assertTrue(
                "DownloadService must stop itself and exit foreground once restored stream fails",
                awaitUntil { shadowOf(service).isStoppedBySelf },
            )
            assertTrue("DownloadService must no longer be pinned in foreground", shadowOf(service).isForegroundStopped)
        } finally {
            releaseResume.complete(Unit)
            runCatching { serviceController.destroy() }
            dmField.set(app, originalManager)
        }
    }

    @Test
    fun `retryDeniedStream entering WAITING_FOR_NETWORK survives process kill and fails cleanly on restore`() = runBlocking {
        val rejectFresh = AtomicBoolean(false)
        val freshSegReached = CountDownLatch(1)
        val releaseFreshSeg = CountDownLatch(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requested += path
                return when {
                    path.startsWith("/expired/") -> MockResponse().setResponseCode(403)
                    path.startsWith("/fresh/") -> {
                        if (rejectFresh.get()) {
                            MockResponse().setResponseCode(403)
                        } else if (path == "/fresh/low/seg0.ts") {
                            freshSegReached.countDown()
                            releaseFreshSeg.await(10, TimeUnit.SECONDS)
                            MockResponse().setResponseCode(500)
                        } else {
                            hlsResponse(path, prefix = "/fresh")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val expiredUrl = server.url("/expired/master.m3u8").toString()
        val freshUrl = server.url("/fresh/master.m3u8").toString()
        val relookup = Relookup { _, _ ->
            FreshTracks(
                picture = FreshTrack(
                    url = freshUrl,
                    headers = mapOf(
                        "User-Agent" to "CustomUA/FreshRetry",
                        "Referer" to "https://site.example/watch/1",
                    ),
                    identity = TrackIdentity(formatId = "hls-720"),
                ),
                sound = null,
            )
        }

        val taskId = 154L
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = taskId,
                    url = expiredUrl,
                    pageUrl = "https://site.example/watch/1",
                    fileName = "DeniedRetryStream.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.FAILED,
                    error = DownloadError.HttpStatus(403),
                    lookup = LookupSource(url = "https://site.example/watch/1", usedSignIn = false),
                ),
            ),
        )
        val monitor1 = FakeNetworkMonitor(initialOnline = true)
        val managerRetry = newManager(networkMonitor = monitor1, relookup = relookup)
        managerRetry.restore()

        try {
            managerRetry.resumeDownload(taskId)

            assertTrue("retryDeniedStream never reached fresh seg0.ts", freshSegReached.await(10, TimeUnit.SECONDS))
            assertTrue("retryDeniedStream must have persisted run >= 1", managerRetry.currentRunForTest(taskId) >= 1L)

            // Drain Media3's initial STATE_DOWNLOADING main-looper callback before moving to WAITING_FOR_NETWORK.
            shadowOf(Looper.getMainLooper()).idle()
            monitor1.setOnline(false)
            managerRetry.onStreamWaitingForNetwork(taskId)
            assertTrue(
                "Room must persist WAITING_FOR_NETWORK before process kill",
                awaitUntil { dao.getAllOnce().single { it.id == taskId }.state == DownloadState.WAITING_FOR_NETWORK },
            )

            rejectFresh.set(true)
            managerRetry.releaseStreamDownloaders()
            managerRetry.drainBackgroundWork()
        } finally {
            releaseFreshSeg.countDown()
        }

        // After restart, the fresh URL has expired (403).
        val monitor2 = FakeNetworkMonitor(initialOnline = true)
        val manager2 = newManager(networkMonitor = monitor2, relookup = relookup)
        val reachedResume = CompletableDeferred<Unit>()
        val releaseResume = CompletableDeferred<Unit>()
        manager2.beforeResumeTakes = {
            reachedResume.complete(Unit)
            runBlocking { releaseResume.await() }
        }
        try {
            manager2.restore()
            reachedResume.await()
            val engineField = DownloadManager::class.java.getDeclaredField("engineStreamDownloader").apply { isAccessible = true }
            assertTrue(
                "restored retryDeniedStream waiting task must stay paused in Media3 until DownloadManager takes it",
                awaitUntil {
                    (engineField.get(manager2) as? StreamDownloader)?.downloadManager?.downloadIndex
                        ?.getDownload("chaya_task_$taskId")?.state == Download.STATE_STOPPED
                },
            )
        } finally {
            releaseResume.complete(Unit)
        }

        assertTrue(
            "restored retryDeniedStream waiting task must transition to FAILED on 403 instead of hanging",
            awaitUntil { manager2.downloads.value.single { it.id == taskId }.state == DownloadState.FAILED },
        )
        val failed = manager2.downloads.value.single { it.id == taskId }
        assertTrue("Try again must be available on failed stream", failed.state.canResume)
        assertTrue(
            "Room must persist FAILED after restore",
            awaitUntil { dao.getAllOnce().single { it.id == taskId }.state == DownloadState.FAILED },
        )
    }

    private companion object {
        const val SEGMENT_BYTES = 4096
    }
}
