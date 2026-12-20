package com.chaya.app.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.media3.database.StandaloneDatabaseProvider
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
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
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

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
        File(context.cacheDir, "media3-cache").deleteRecursively()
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

    private fun newManager(exporter: StreamExporter? = FakeStreamExporter()): DownloadManager =
        DownloadManager(
            context = context,
            dao = dao,
            freeBytes = { Long.MAX_VALUE },
            streamExporter = exporter,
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

    private suspend fun awaitUntil(timeoutMillis: Long = 15_000, predicate: () -> Boolean): Boolean {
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
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?) = Unit
                override fun onStreamPaused(taskId: Long) = Unit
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
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?) = Unit
                override fun onStreamPaused(taskId: Long) = Unit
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
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?) = Unit
                override fun onStreamPaused(taskId: Long) = Unit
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
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?) = Unit
                override fun onStreamPaused(taskId: Long) = Unit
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
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?) = Unit
                override fun onStreamPaused(taskId: Long) = Unit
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
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?) = Unit
                override fun onStreamPaused(taskId: Long) = Unit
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

    private companion object {
        const val SEGMENT_BYTES = 4096
    }
}
