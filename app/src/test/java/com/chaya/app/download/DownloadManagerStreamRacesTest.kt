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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic race and run-token regression tests for Android HLS/DASH stream downloads across every entry path:
 * first start, resume, Try again (`retryDeniedStream`), and restored after a process restart.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadManagerStreamRacesTest {

    private class FakeStreamExporter : StreamExporter {
        override fun cachedBytes(taskId: Long): Long = 1024L

        override suspend fun export(taskId: Long, output: File, onProgress: (Float) -> Unit): StreamExport {
            output.writeBytes(ByteArray(512))
            onProgress(1f)
            return StreamExport(hasVideo = true, reencoded = false)
        }

        override fun removeCached(taskId: Long) = Unit
    }

    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private lateinit var dao: DownloadDao
    private lateinit var saveDir: File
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
    }

    @After
    fun tearDown() {
        runBlocking { managers.forEach { it.drainBackgroundWork() } }
        managers.clear()
        hangingServer?.let { runCatching { it.close() } }
        hangingServer = null
        heldSockets.forEach { runCatching { it.close() } }
        heldSockets.clear()
        db.close()
        Dispatchers.resetMain()
    }

    private fun newManager(
        relookup: Relookup? = null,
        exporter: StreamExporter? = FakeStreamExporter(),
    ): DownloadManager = DownloadManager(
        context = context,
        dao = dao,
        freeBytes = { Long.MAX_VALUE },
        relookup = relookup,
        streamExporter = exporter,
    ).also { managers += it }

    private fun startHangingServer(path: String = "/live.m3u8"): String {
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

    private suspend fun awaitUntil(timeoutMillis: Long = 10_000, predicate: suspend () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return true
            delay(20)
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

    private fun lookupSource(): LookupSource = LookupSource(
        url = "https://example.test/video/1",
        usedSignIn = false,
        choice = "720p",
        picture = TrackIdentity(formatId = "hls-720"),
    )

    // ------------------------------------------------------------------ //
    // First start: stale Media3 callbacks cannot overwrite newer actions
    // ------------------------------------------------------------------ //

    @Test
    fun `first start stale onStreamFailed after pause cannot overwrite PAUSED in memory or Room`() = runBlocking {
        val hungUrl = startHangingServer()
        val manager = newManager()
        manager.restore()

        manager.startDownload(media(hungUrl, title = "FirstStartPause"))
        assertTrue(awaitUntil { manager.downloads.value.size == 1 })
        val id = manager.downloads.value.single().id
        val firstRun = manager.currentRunForTest(id)

        manager.pauseDownload(id)
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)

        // Late STATE_FAILED from run 0 arrives after the user paused.
        manager.onStreamFailed(id, Download.FAILURE_REASON_UNKNOWN, IOException("HTTP 403: Forbidden"), firstRun)
        manager.drainBackgroundWork()

        assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)
        assertNull(manager.downloads.value.single().error)
        assertEquals(DownloadState.PAUSED, dao.getAllOnce().single { it.id == id }.state)
    }

    @Test
    fun `first start stale onStreamFailed after cancel cannot overwrite CANCELLED in memory or Room`() = runBlocking {
        val hungUrl = startHangingServer()
        val manager = newManager()
        manager.restore()

        manager.startDownload(media(hungUrl, title = "FirstStartCancel"))
        assertTrue(awaitUntil { manager.downloads.value.size == 1 })
        val id = manager.downloads.value.single().id
        val firstRun = manager.currentRunForTest(id)

        manager.cancelDownload(id)
        assertEquals(DownloadState.CANCELLED, manager.downloads.value.single().state)

        // Late STATE_FAILED from run 0 arrives after cancellation.
        manager.onStreamFailed(id, Download.FAILURE_REASON_UNKNOWN, IOException("HTTP 500: Error"), firstRun)
        manager.drainBackgroundWork()

        assertEquals(DownloadState.CANCELLED, manager.downloads.value.single().state)
        assertEquals(DownloadState.CANCELLED, dao.getAllOnce().single { it.id == id }.state)
    }

    @Test
    fun `first start stale onStreamFailed and onStreamPaused after pause-resume cannot overwrite DOWNLOADING`() = runBlocking {
        val hungUrl = startHangingServer()
        val manager = newManager()
        manager.restore()

        manager.startDownload(media(hungUrl, title = "QuickPauseResume"))
        assertTrue(awaitUntil { manager.downloads.value.size == 1 })
        val id = manager.downloads.value.single().id
        val firstRun = manager.currentRunForTest(id)

        manager.pauseDownload(id)
        manager.resumeDownload(id)
        assertTrue(awaitUntil {
            val task = manager.downloads.value.singleOrNull()
            task?.state == DownloadState.DOWNLOADING && manager.currentRunForTest(id) > firstRun
        })

        // Both late callbacks from the prior run arrive after the new run is DOWNLOADING.
        manager.onStreamPaused(id, firstRun)
        manager.onStreamFailed(id, Download.FAILURE_REASON_UNKNOWN, IOException("HTTP 403: expired"), firstRun)
        // Even an unexpected STATE_STOPPED tagged with the current run must not flip DOWNLOADING to PAUSED.
        manager.onStreamPaused(id, manager.currentRunForTest(id))
        assertTrue(awaitUntil { dao.getAllOnce().singleOrNull { it.id == id }?.state == DownloadState.DOWNLOADING })

        assertEquals(DownloadState.DOWNLOADING, manager.downloads.value.single().state)
        assertNull(manager.downloads.value.single().error)
        assertEquals(DownloadState.DOWNLOADING, dao.getAllOnce().single { it.id == id }.state)
    }

    // ------------------------------------------------------------------ //
    // Resume & Cancel: cancel always stands, stale callbacks ignored
    // ------------------------------------------------------------------ //

    @Test
    fun `cancelDownload on active stream stays CANCELLED when onStreamPaused fires concurrently`() = runBlocking {
        val hungUrl = startHangingServer()
        val manager = newManager()
        manager.restore()

        manager.startDownload(media(hungUrl, title = "CancelRace"))
        assertTrue(awaitUntil { manager.downloads.value.size == 1 })
        val id = manager.downloads.value.single().id
        val runBeforeCancel = manager.currentRunForTest(id)

        manager.cancelDownload(id)
        // Simulate Media3 delivering STATE_STOPPED for the stopped transfer.
        manager.onStreamPaused(id, runBeforeCancel)
        manager.onStreamPaused(id, manager.currentRunForTest(id))
        manager.drainBackgroundWork()

        assertEquals(DownloadState.CANCELLED, manager.downloads.value.single().state)
        assertEquals(DownloadState.CANCELLED, dao.getAllOnce().single { it.id == id }.state)
    }

    @Test
    fun `resume path stale callbacks from prior run cannot corrupt resumed DOWNLOADING stream`() = runBlocking {
        val hungUrl = startHangingServer()
        val manager = newManager()
        manager.restore()

        manager.startDownload(media(hungUrl, title = "ResumeRace"))
        assertTrue(awaitUntil { manager.downloads.value.size == 1 })
        val id = manager.downloads.value.single().id

        manager.pauseDownload(id)
        manager.resumeDownload(id)
        assertTrue(awaitUntil { manager.downloads.value.single().state == DownloadState.DOWNLOADING })
        val resumedRun = manager.currentRunForTest(id)

        // Pause and resume a second time, then deliver stale callbacks from resumedRun.
        manager.pauseDownload(id)
        manager.resumeDownload(id)
        assertTrue(awaitUntil {
            manager.downloads.value.single().state == DownloadState.DOWNLOADING &&
                manager.currentRunForTest(id) > resumedRun
        })

        manager.onStreamPaused(id, resumedRun)
        manager.onStreamFailed(id, Download.FAILURE_REASON_UNKNOWN, IOException("HTTP 403"), resumedRun)
        assertTrue(awaitUntil { dao.getAllOnce().singleOrNull { it.id == id }?.state == DownloadState.DOWNLOADING })

        assertEquals(DownloadState.DOWNLOADING, manager.downloads.value.single().state)
        assertNull(manager.downloads.value.single().error)
        assertEquals(DownloadState.DOWNLOADING, dao.getAllOnce().single { it.id == id }.state)
    }

    // ------------------------------------------------------------------ //
    // Try again (retryDeniedStream): persist when fresh == null & superseding
    // ------------------------------------------------------------------ //

    @Test
    fun `retryDeniedStream with null relookup persists DOWNLOADING to Room before starting Media3`() = runBlocking {
        val hungUrl = startHangingServer()
        val lookupDone = CompletableDeferred<Unit>()
        val relookup = object : Relookup {
            override suspend fun find(source: LookupSource, wantSound: Boolean): FreshTracks? = null
            override suspend fun findStream(source: LookupSource): FreshTracks? {
                lookupDone.complete(Unit)
                return null
            }
        }
        val manager = newManager(relookup = relookup)
        val taskId = 11L
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = taskId,
                    url = hungUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "DeniedNull.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.FAILED,
                    error = DownloadError.HttpStatus(403),
                    lookup = lookupSource(),
                ),
            ),
        )
        manager.restore()

        manager.resumeDownload(taskId)
        lookupDone.await()
        assertTrue(
            "Room row stayed FAILED instead of persisting DOWNLOADING when fresh == null",
            awaitUntil { dao.getAllOnce().single { it.id == taskId }.state == DownloadState.DOWNLOADING },
        )

        val memTask = manager.downloads.value.single { it.id == taskId }
        val dbRow = dao.getAllOnce().single { it.id == taskId }
        assertEquals(DownloadState.DOWNLOADING, memTask.state)
        assertNull(memTask.error)
        assertEquals(DownloadState.DOWNLOADING, dbRow.state)
        assertNull(dbRow.errorMessage)
    }

    @Test
    fun `retryDeniedStream superseded by pause during relookup keeps PAUSED and does not start Media3`() = runBlocking {
        val hungUrl = startHangingServer()
        val lookupStarted = CompletableDeferred<Unit>()
        val releaseLookup = CompletableDeferred<FreshTracks?>()
        val relookup = object : Relookup {
            override suspend fun find(source: LookupSource, wantSound: Boolean): FreshTracks? = null
            override suspend fun findStream(source: LookupSource): FreshTracks? {
                lookupStarted.complete(Unit)
                return releaseLookup.await()
            }
        }
        val manager = newManager(relookup = relookup)
        val taskId = 12L
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = taskId,
                    url = hungUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "DeniedSupersededPause.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.FAILED,
                    error = DownloadError.HttpStatus(403),
                    lookup = lookupSource(),
                ),
            ),
        )
        manager.restore()

        manager.resumeDownload(taskId)
        lookupStarted.await()
        val retryRun = manager.currentRunForTest(taskId)

        // User pauses while relookup is still in flight.
        manager.pauseDownload(taskId)
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == taskId }.state)

        // Relookup returns a fresh address after the pause.
        releaseLookup.complete(
            FreshTracks(
                picture = FreshTrack(
                    url = hungUrl,
                    headers = emptyMap(),
                    identity = TrackIdentity(formatId = "hls-720"),
                ),
                sound = null,
            ),
        )
        // Also deliver a late failure from the superseded retry run.
        manager.onStreamFailed(taskId, Download.FAILURE_REASON_UNKNOWN, IOException("HTTP 403"), retryRun)
        manager.drainBackgroundWork()

        assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == taskId }.state)
        assertEquals(DownloadState.PAUSED, dao.getAllOnce().single { it.id == taskId }.state)
    }

    @Test
    fun `retryDeniedStream superseded by cancel during relookup keeps CANCELLED`() = runBlocking {
        val hungUrl = startHangingServer()
        val lookupStarted = CompletableDeferred<Unit>()
        val releaseLookup = CompletableDeferred<FreshTracks?>()
        val relookup = object : Relookup {
            override suspend fun find(source: LookupSource, wantSound: Boolean): FreshTracks? = null
            override suspend fun findStream(source: LookupSource): FreshTracks? {
                lookupStarted.complete(Unit)
                return releaseLookup.await()
            }
        }
        val manager = newManager(relookup = relookup)
        val taskId = 13L
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = taskId,
                    url = hungUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "DeniedSupersededCancel.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.FAILED,
                    error = DownloadError.HttpStatus(403),
                    lookup = lookupSource(),
                ),
            ),
        )
        manager.restore()

        manager.resumeDownload(taskId)
        lookupStarted.await()
        manager.cancelDownload(taskId)
        assertEquals(DownloadState.CANCELLED, manager.downloads.value.single { it.id == taskId }.state)

        releaseLookup.complete(null)
        manager.drainBackgroundWork()

        assertEquals(DownloadState.CANCELLED, manager.downloads.value.single { it.id == taskId }.state)
        assertEquals(DownloadState.CANCELLED, dao.getAllOnce().single { it.id == taskId }.state)
    }

    @Test
    fun `retryDeniedStream stale startRun tap aborts without resurrecting paused stream`() = runBlocking {
        val hungUrl = startHangingServer()
        val lookupCalls = AtomicInteger(0)
        val relookup = object : Relookup {
            override suspend fun find(source: LookupSource, wantSound: Boolean): FreshTracks? = null
            override suspend fun findStream(source: LookupSource): FreshTracks? {
                lookupCalls.incrementAndGet()
                return null
            }
        }
        val manager = newManager(relookup = relookup)
        val taskId = 14L
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = taskId,
                    url = hungUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "DeniedStaleTap.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.FAILED,
                    error = DownloadError.HttpStatus(403),
                    lookup = lookupSource(),
                ),
            ),
        )
        manager.restore()

        val tapAtGate = CountDownLatch(1)
        val releaseTap = CountDownLatch(1)
        var intercepted = false
        manager.beforeResumeTakes = { id ->
            if (id == taskId && !intercepted) {
                intercepted = true
                tapAtGate.countDown()
                releaseTap.await(10, TimeUnit.SECONDS)
            }
        }

        // Tap 1 enters retryDeniedStream and pauses at beforeResumeTakes with startRun = 0.
        manager.resumeDownload(taskId)
        assertTrue("first tap never reached beforeResumeTakes", tapAtGate.await(10, TimeUnit.SECONDS))

        // Tap 2 runs to completion and is then paused by the user (bumping run beyond 0).
        manager.resumeDownload(taskId)
        assertTrue(awaitUntil { manager.downloads.value.single { it.id == taskId }.state == DownloadState.DOWNLOADING })
        manager.pauseDownload(taskId)
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == taskId }.state)

        // Release stale Tap 1: its startRun no longer matches, so it must abort without resurrecting.
        releaseTap.countDown()
        manager.drainBackgroundWork()

        assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == taskId }.state)
        assertEquals(DownloadState.PAUSED, dao.getAllOnce().single { it.id == taskId }.state)
        assertEquals(1, lookupCalls.get())
    }

    // ------------------------------------------------------------------ //
    // Restored after restart: FAILED row pauses active Media3 entry
    // ------------------------------------------------------------------ //

    @Test
    fun `restore pauses active Media3 download whose Room row is FAILED`() = runBlocking {
        val hungUrl = startHangingServer()
        val taskId = 21L
        val contentId = "chaya_task_$taskId"

        // Seed a persisted Media3 download left QUEUED in exoplayer_internal.db (previous process died).
        val previous = StreamDownloader(
            context = context,
            listener = object : StreamDownloader.Listener {
                override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
                override fun onStreamCompleted(taskId: Long) = Unit
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
                override fun onStreamPaused(taskId: Long, run: Long) = Unit
            },
            resumeImmediately = false,
        )
        previous.startStreamDownload(taskId, hungUrl, "application/x-mpegURL", userAgent = null, run = 1L)
        assertTrue(
            "seeded Media3 entry never appeared",
            awaitUntil { previous.downloadManager.currentDownloads.any { it.request.id == contentId } },
        )
        previous.release()

        // Room still has the row as FAILED (for example from a prior crash before DOWNLOADING persisted).
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = taskId,
                    url = hungUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "FailedOnRestart.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.FAILED,
                    error = DownloadError.HttpStatus(403),
                ),
            ),
        )

        val manager = newManager()
        manager.restore()

        assertEquals(DownloadState.FAILED, manager.downloads.value.single { it.id == taskId }.state)
        assertEquals(DownloadState.FAILED, dao.getAllOnce().single { it.id == taskId }.state)

        // Release and inspect Media3's persisted DownloadIndex: the FAILED row's entry MUST be STOPPED.
        manager.drainBackgroundWork()
        val inspector = StreamDownloader(
            context = context,
            listener = object : StreamDownloader.Listener {
                override fun onStreamProgress(taskId: Long, downloadedBytes: Long, totalBytes: Long?) = Unit
                override fun onStreamCompleted(taskId: Long) = Unit
                override fun onStreamFailed(taskId: Long, reason: Int, cause: Exception?, run: Long) = Unit
                override fun onStreamPaused(taskId: Long, run: Long) = Unit
            },
            resumeImmediately = false,
        )
        try {
            val persisted = inspector.downloadManager.downloadIndex.getDownload(contentId)
            assertNotNull("expected persisted Media3 entry for task $taskId", persisted)
            assertEquals(
                "restore() must pause active Media3 entry for FAILED Room row",
                Download.STATE_STOPPED,
                persisted!!.state,
            )
        } finally {
            inspector.release()
        }
    }

    @Test
    fun `restored stream resumed after restart ignores stale callbacks from prior run`() = runBlocking {
        val hungUrl = startHangingServer()
        val taskId = 22L
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = taskId,
                    url = hungUrl,
                    pageUrl = "https://example.test/watch",
                    fileName = "RestoredStream.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.PAUSED,
                ),
            ),
        )

        val manager = newManager()
        manager.restore()
        val restoredRun = manager.currentRunForTest(taskId)

        manager.resumeDownload(taskId)
        assertTrue(awaitUntil {
            manager.downloads.value.single { it.id == taskId }.state == DownloadState.DOWNLOADING &&
                manager.currentRunForTest(taskId) > restoredRun
        })

        // Late callbacks tagged with the pre-resume run (0L) must not regress the resumed run.
        manager.onStreamPaused(taskId, restoredRun)
        manager.onStreamFailed(taskId, Download.FAILURE_REASON_UNKNOWN, IOException("HTTP 403"), restoredRun)
        assertTrue(awaitUntil { dao.getAllOnce().single { it.id == taskId }.state == DownloadState.DOWNLOADING })

        assertEquals(DownloadState.DOWNLOADING, manager.downloads.value.single { it.id == taskId }.state)
        assertNull(manager.downloads.value.single { it.id == taskId }.error)
        assertEquals(DownloadState.DOWNLOADING, dao.getAllOnce().single { it.id == taskId }.state)
    }
}
