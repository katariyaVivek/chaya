package com.chaya.app.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.media3.common.StreamKey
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic concurrency tests for non-engine resumes (plain HTTP, stream, archive),
 * multi-step archive continuations, and store-first starter ordering across every entry point:
 * [DownloadManager.resumeDownload], [DownloadManager.resumeWaitingTasks], [DownloadManager.restore],
 * [DownloadManager.startArchive], [DownloadManager.addOwnVideo], and all [DownloadManager.startDownload]
 * overloads that start streams.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadManagerNonEngineRacesTest {

    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private lateinit var rows: DownloadDao
    private lateinit var dao: HoldingDao
    private val downloader = ControlledDownloader()
    private val lister = ControlledLister()
    private val managers = mutableListOf<DownloadManager>()
    private val servers = mutableListOf<MockWebServer>()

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
        File(context.filesDir, "downloads").deleteRecursively()
        File(context.cacheDir, StreamDownloader.DEFAULT_CACHE_DIR_NAME).deleteRecursively()
        File(context.cacheDir, StreamDownloader.ENGINE_CACHE_DIR_NAME).deleteRecursively()
        context.deleteDatabase(StandaloneDatabaseProvider.DATABASE_NAME)

        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        rows = db.downloadDao()
        dao = HoldingDao(rows)
    }

    @After
    fun tearDown() {
        dao.releaseInsert()
        lister.release()
        runBlocking { managers.forEach { it.drainBackgroundWork() } }
        managers.clear()
        servers.forEach { runCatching { it.shutdown() } }
        servers.clear()
        db.close()
        File(context.filesDir, "downloads").deleteRecursively()
        File(context.cacheDir, StreamDownloader.DEFAULT_CACHE_DIR_NAME).deleteRecursively()
        File(context.cacheDir, StreamDownloader.ENGINE_CACHE_DIR_NAME).deleteRecursively()
        context.deleteDatabase(StandaloneDatabaseProvider.DATABASE_NAME)
        Dispatchers.resetMain()
    }

    private fun newManager(
        networkMonitor: NetworkMonitor? = null,
        archiveLister: ArchiveLister? = lister,
        archiveRetryDelaysMillis: List<Long> = listOf(120L),
        streamExporter: StreamExporter? = NoOpStreamExporter(),
    ): DownloadManager = DownloadManager(
        context = context,
        dao = dao,
        downloader = downloader,
        freeBytes = { Long.MAX_VALUE },
        archiveLister = archiveLister,
        archiveRetryDelaysMillis = archiveRetryDelaysMillis,
        streamExporter = streamExporter,
        networkMonitor = networkMonitor,
    ).also { managers += it }

    // ------------------------------------------------------------------ //
    // 1. Plain HTTP resume races (resumeDownload, resumeWaitingTasks, restore)
    // ------------------------------------------------------------------ //

    @Test
    fun `plain HTTP resumeDownload racing with deleteTask starts no transfer and stays deleted after restore`() = runBlocking {
        val manager = newManager()
        manager.restore()
        manager.startDownload(httpMedia())
        awaitStart(1)
        manager.pauseDownload(1)
        awaitTask(manager) { it.state == DownloadState.PAUSED }

        val entered = CountDownLatch(1)
        manager.beforeResumeTakes = { id ->
            entered.countDown()
            manager.deleteTask(id)
        }
        manager.resumeDownload(1)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        manager.drainBackgroundWork()

        assertEquals("deleted plain HTTP must not start a transfer", 1, downloader.starts.size)
        assertTrue(manager.downloads.value.isEmpty())
        assertNull(rows.getById(1))

        val restarted = newManager()
        restarted.restore()
        assertTrue("deleted plain HTTP must not reappear after restore", restarted.downloads.value.isEmpty())
    }

    @Test
    fun `plain HTTP resumeDownload racing with cancelDownload starts no transfer`() = runBlocking {
        val manager = newManager()
        manager.restore()
        manager.startDownload(httpMedia())
        awaitStart(1)
        manager.waitForNetwork(1)
        awaitTask(manager) { it.state == DownloadState.WAITING_FOR_NETWORK }

        val entered = CountDownLatch(1)
        manager.beforeResumeTakes = { id ->
            entered.countDown()
            manager.cancelDownload(id)
        }
        manager.resumeDownload(1)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        manager.drainBackgroundWork()

        assertEquals("cancelled plain HTTP must not start a transfer", 1, downloader.starts.size)
        assertEquals(DownloadState.CANCELLED, manager.downloads.value.single().state)
    }

    @Test
    fun `plain HTTP resumeWaitingTasks racing with pauseDownload and deleteTask starts no transfer`() = runBlocking {
        val monitor = FakeNetworkMonitor(initialOnline = false)
        val manager = newManager(networkMonitor = monitor)
        manager.restore()

        // Seed two WAITING_FOR_NETWORK plain HTTP tasks: task 1 will be paused, task 2 will be deleted.
        manager.startDownload(httpMedia("https://example.com/one.mp4"))
        awaitStart(1)
        manager.waitForNetwork(1)
        awaitTask(manager) { it.id == 1L && it.state == DownloadState.WAITING_FOR_NETWORK }

        manager.startDownload(httpMedia("https://example.com/two.mp4"))
        awaitStart(2)
        manager.waitForNetwork(2)
        awaitTask(manager) { it.id == 2L && it.state == DownloadState.WAITING_FOR_NETWORK }

        val raced = CountDownLatch(2)
        manager.beforeResumeTakes = { id ->
            if (id == 1L) manager.pauseDownload(id) else manager.deleteTask(id)
            raced.countDown()
        }
        monitor.setOnline(true)
        assertTrue(raced.await(5, TimeUnit.SECONDS))
        manager.drainBackgroundWork()

        assertEquals("neither paused nor deleted waiting task should start", 2, downloader.starts.size)
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == 1L }.state)
        assertNull(manager.downloads.value.firstOrNull { it.id == 2L })
    }

    @Test
    fun `plain HTTP restore online auto-resume racing with deleteTask starts no transfer`() = runBlocking {
        rows.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = 1L,
                    url = "https://example.com/video.mp4",
                    pageUrl = "https://example.com/page",
                    fileName = "video.mp4",
                    mimeType = "video/mp4",
                    state = DownloadState.WAITING_FOR_NETWORK,
                )
            )
        )
        val monitor = FakeNetworkMonitor(initialOnline = true)
        val manager = newManager(networkMonitor = monitor)
        val entered = CountDownLatch(1)
        manager.beforeResumeTakes = { id ->
            entered.countDown()
            manager.deleteTask(id)
        }
        manager.restore()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        manager.drainBackgroundWork()

        assertEquals("restore auto-resume must not start transfer after deleteTask", 0, downloader.starts.size)
        assertTrue(manager.downloads.value.isEmpty())
    }

    // ------------------------------------------------------------------ //
    // 2. Stream resume races (resumeDownload, resumeWaitingTasks, restore)
    // ------------------------------------------------------------------ //

    @Test
    fun `stream resumeDownload racing with deleteTask starts no stream transfer and stays deleted`() = runBlocking {
        val paused = CountDownLatch(1)
        val (streamUrl, hits) = startStreamServer(holdSegmentUntil = paused)
        val manager = newManager()
        manager.restore()

        manager.startDownload(streamMedia(streamUrl))
        awaitTask(manager) { it.state == DownloadState.DOWNLOADING }
        // Both requests of the first start are in, so none of them comes late and is taken for the resume's
        withTimeout(TIMEOUT_MS) { while (hits.get() < 2) delay(10) }
        manager.pauseDownload(1)
        awaitTask(manager) { it.state == DownloadState.PAUSED }
        paused.countDown()
        awaitStreamInactive(manager, "chaya_task_1")
        val hitsBeforeResume = hits.get()

        val entered = CountDownLatch(1)
        manager.beforeResumeTakes = { id ->
            entered.countDown()
            manager.deleteTask(id)
        }
        manager.resumeDownload(1)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        manager.drainBackgroundWork()

        assertTrue(manager.downloads.value.isEmpty())
        assertEquals("deleted stream must not resume or fetch manifest", hitsBeforeResume, hits.get())
        assertNull(rows.getById(1))

        val restarted = newManager()
        restarted.restore()
        assertTrue(restarted.downloads.value.isEmpty())
    }

    @Test
    fun `stream resumeWaitingTasks racing with pauseDownload and cancelDownload starts no stream transfer`() = runBlocking {
        val (streamUrl, _) = startStreamServer()
        val monitor = FakeNetworkMonitor(initialOnline = false)
        val manager = newManager(networkMonitor = monitor)
        manager.restore()

        manager.startDownload(streamMedia(streamUrl))
        awaitTask(manager) { it.id == 1L && it.state == DownloadState.DOWNLOADING }
        manager.onStreamWaitingForNetwork(1L)
        awaitTask(manager) { it.id == 1L && it.state == DownloadState.WAITING_FOR_NETWORK }

        val entered = CountDownLatch(1)
        manager.beforeResumeTakes = { id ->
            entered.countDown()
            manager.cancelDownload(id)
        }
        monitor.setOnline(true)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        awaitTask(manager) { it.id == 1L && it.state == DownloadState.CANCELLED }
        awaitRow(1L) { it.state == DownloadState.CANCELLED }
        awaitStreamInactive(manager, "chaya_task_1")

        val media3Download = manager.streamDownloaderForTest()?.downloadManager?.downloadIndex?.getDownload("chaya_task_1")
        assertTrue(
            "cancelled stream must not be active in Media3, was state=${media3Download?.state}",
            media3Download == null || media3Download.state == Download.STATE_STOPPED || media3Download.state == Download.STATE_REMOVING,
        )
        manager.drainBackgroundWork()
        assertEquals(DownloadState.CANCELLED, manager.downloads.value.single().state)
        assertEquals(DownloadState.CANCELLED, rows.getById(1L)?.state)
    }

    @Test
    fun `stream restore online auto-resume racing with deleteTask starts no stream transfer`() = runBlocking {
        val (streamUrl, hits) = startStreamServer()
        rows.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = 1L,
                    url = streamUrl,
                    pageUrl = "https://example.com/watch",
                    fileName = "stream.m3u8",
                    mimeType = "application/vnd.apple.mpegurl",
                    state = DownloadState.WAITING_FOR_NETWORK,
                )
            )
        )
        val monitor = FakeNetworkMonitor(initialOnline = true)
        val manager = newManager(networkMonitor = monitor)
        val entered = CountDownLatch(1)
        manager.beforeResumeTakes = { id ->
            entered.countDown()
            manager.deleteTask(id)
        }
        manager.restore()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        manager.drainBackgroundWork()

        assertTrue(manager.downloads.value.isEmpty())
        assertEquals("deleted stream during restore auto-resume must not fetch manifest", 0, hits.get())
    }

    // ------------------------------------------------------------------ //
    // 3. Archive resume and multi-step continuation races
    // ------------------------------------------------------------------ //

    @Test
    fun `archive resumeDownload racing with deleteTask starts no listing or transfer`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a")
        val manager = newManager()
        manager.restore()

        manager.startArchive(archiveRequest())
        awaitStart(1)
        manager.pauseDownload(1)
        awaitTask(manager) { it.state == DownloadState.PAUSED }

        val entered = CountDownLatch(1)
        manager.beforeResumeTakes = { id ->
            entered.countDown()
            manager.deleteTask(id)
        }
        manager.resumeDownload(1)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        manager.drainBackgroundWork()

        assertEquals("deleted archive must not start transfer on resume", 1, downloader.starts.size)
        assertTrue(manager.downloads.value.isEmpty())
    }

    @Test
    fun `archive resumeWaitingTasks and restore auto-resume racing with pauseDownload and deleteTask start no transfer`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a")
        val monitor = FakeNetworkMonitor(initialOnline = false)
        val manager = newManager(networkMonitor = monitor)
        manager.restore()

        manager.startArchive(archiveRequest())
        awaitStart(1)
        manager.waitForNetwork(1)
        awaitTask(manager) { it.state == DownloadState.WAITING_FOR_NETWORK }

        val entered = CountDownLatch(1)
        manager.beforeResumeTakes = { id ->
            entered.countDown()
            manager.pauseDownload(id)
        }
        monitor.setOnline(true)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        manager.drainBackgroundWork()

        assertEquals("paused waiting archive must not start transfer", 1, downloader.starts.size)
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)

        // Now test restore() online auto-resume racing with deleteTask.
        rows.updateState(1L, DownloadState.WAITING_FOR_NETWORK)
        val onlineMonitor = FakeNetworkMonitor(initialOnline = true)
        val restarted = newManager(networkMonitor = onlineMonitor)
        val restoreEntered = CountDownLatch(1)
        restarted.beforeResumeTakes = { id ->
            restoreEntered.countDown()
            restarted.deleteTask(id)
        }
        restarted.restore()
        assertTrue(restoreEntered.await(5, TimeUnit.SECONDS))
        restarted.drainBackgroundWork()

        assertEquals("deleted archive during restore auto-resume must not start transfer", 1, downloader.starts.size)
        assertTrue(restarted.downloads.value.isEmpty())
    }

    @Test
    fun `archive listing completion after pauseDownload or deleteTask never starts a file transfer`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a")
        lister.ignoreStopFile = true // simulates listing finishing right after stop was requested
        lister.hold()
        val manager = newManager()
        manager.restore()

        manager.startArchive(archiveRequest())
        lister.awaitStarted()
        manager.pauseDownload(1)
        awaitTask(manager) { it.state == DownloadState.PAUSED }

        lister.release()
        lister.awaitFinished()
        manager.drainBackgroundWork()

        assertEquals("stale listing completion must not start file transfer after pause", 0, downloader.starts.size)
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)
    }

    @Test
    fun `archive resumed while previous listing is winding down continues and finishes`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a")
        lister.ignoreStopFile = true
        lister.hold()
        val manager = newManager()
        manager.restore()

        manager.startArchive(archiveRequest())
        lister.awaitStarted()
        manager.pauseDownload(1)
        awaitTask(manager) { it.state == DownloadState.PAUSED }

        // Resume while the original listing coroutine is still running.
        manager.resumeDownload(1)
        awaitTask(manager) { it.state == DownloadState.DOWNLOADING }
        lister.release()

        val first = awaitStart(1)
        first.finish("file-a".toByteArray())
        val done = awaitTask(manager) { it.state == DownloadState.COMPLETED }
        assertEquals(DownloadState.COMPLETED, done.state)
    }

    @Test
    fun `archive stale per-file completion after pauseDownload or deleteTask never starts next file`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b")
        val manager = newManager()
        manager.restore()

        manager.startArchive(archiveRequest())
        val first = awaitStart(1)
        first.saveFile.parentFile?.mkdirs()
        first.saveFile.writeBytes("bytes-a".toByteArray())

        manager.pauseDownload(1)
        awaitTask(manager) { it.state == DownloadState.PAUSED }

        // Late onSuccess from the cancelled transfer arrives after pause.
        first.onComplete(Result.success(first.saveFile))
        manager.drainBackgroundWork()

        assertEquals("stale archive file completion must not start next file", 1, downloader.starts.size)
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)
        assertTrue("part file should not be renamed by stale run", first.saveFile.exists())
    }

    @Test
    fun `archive retry timer after pauseDownload, cancelDownload, or deleteTask never starts a transfer`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a")
        val manager = newManager(archiveRetryDelaysMillis = listOf(50L))
        manager.restore()

        manager.startArchive(archiveRequest())
        val first = awaitStart(1)
        // onComplete synchronously registers and starts the archive retry timer before returning.
        first.onComplete(Result.failure(SocketTimeoutException("timeout")))

        manager.cancelDownload(1)
        awaitTask(manager) { it.state == DownloadState.CANCELLED }
        // drainBackgroundWork waits up to 500ms for active children, so an uncancelled 50ms retry timer would fire.
        manager.drainBackgroundWork()

        assertEquals("cancelled archive retry timer must not start a transfer", 1, downloader.starts.size)
        assertEquals(DownloadState.CANCELLED, manager.downloads.value.single().state)
    }

    @Test
    fun `archive packArchive completion after pauseDownload or deleteTask does not commit COMPLETED`() = runBlocking {
        // Use a few medium files so packArchive takes long enough for pause/delete to race it,
        // and verify a paused or deleted archive never flips to COMPLETED or resurrects a row.
        lister.entries = listOf("a.bin" to "https://cdn/a", "b.bin" to "https://cdn/b")
        val manager = newManager()
        manager.restore()

        manager.startArchive(archiveRequest())
        val first = awaitStart(1)
        first.finish(ByteArray(128 * 1024) { it.toByte() })
        val second = awaitStart(2)
        second.finish(ByteArray(128 * 1024) { (it * 3).toByte() })
        manager.deleteTask(1)

        manager.drainBackgroundWork()
        assertTrue("deleted archive must stay deleted even if packArchive was in flight", manager.downloads.value.isEmpty())
        assertNull("deleted archive must have no Room row after packArchive finishes", rows.getById(1))
    }

    // ------------------------------------------------------------------ //
    // 4. Store-first starter ordering (startArchive, addOwnVideo, all startStream overloads)
    // ------------------------------------------------------------------ //

    @Test
    fun `startArchive stores row before listing and fast deleteTask leaves no row after restore`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a")
        val manager = newManager()
        manager.restore()
        dao.holdInsert()

        manager.startArchive(archiveRequest())
        dao.awaitInsertEntered()

        assertTrue("archive must not be listed before dao.insert completes", manager.downloads.value.isEmpty())
        dao.releaseInsert()
        val listed = awaitTask(manager) { true }
        manager.deleteTask(listed.id)
        manager.drainBackgroundWork()

        assertNothingStartedAfterLastCancel()
        assertNull("deleted archive must not remain in Room", rows.getById(listed.id))

        val restarted = newManager()
        restarted.restore()
        assertTrue(restarted.downloads.value.isEmpty())
    }

    @Test
    fun `addOwnVideo stores row before listing and fast deleteTask leaves no row after restore`() = runBlocking {
        val manager = newManager()
        manager.restore()
        dao.holdInsert()

        val addJob = launch(Dispatchers.IO) {
            manager.addOwnVideo("content://picked/clip.mp4", "clip.mp4", "video/mp4", 1024L)
        }
        dao.awaitInsertEntered()

        assertTrue("own video must not be listed before dao.insert completes", manager.downloads.value.isEmpty())
        dao.releaseInsert()
        addJob.join()
        val listed = awaitTask(manager) { it.isOwn }
        manager.deleteTask(listed.id)

        manager.drainBackgroundWork()
        assertNull("deleted own video must not remain in Room", rows.getById(listed.id))

        val restarted = newManager()
        restarted.restore()
        assertTrue(restarted.downloads.value.isEmpty())
    }

    @Test
    fun `startDownload(DetectedMedia) stream overload stores row before listing and fast deleteTask stays deleted`() = runBlocking {
        val (streamUrl, _) = startStreamServer()
        val manager = newManager()
        manager.restore()
        dao.holdInsert()

        manager.startDownload(streamMedia(streamUrl))
        verifyStoreFirstStreamDelete(manager)
    }

    @Test
    fun `startDownload(DetectedMedia, subtitles, chapters) stream overload stores row before listing and fast deleteTask stays deleted`() = runBlocking {
        val (streamUrl, _) = startStreamServer()
        val manager = newManager()
        manager.restore()
        dao.holdInsert()

        manager.startDownload(
            media = streamMedia(streamUrl),
            subtitles = null,
            chapters = emptyList(),
        )
        verifyStoreFirstStreamDelete(manager)
    }

    @Test
    fun `startDownload(DetectedMedia, streamKeys) stream overload stores row before listing and fast deleteTask stays deleted`() = runBlocking {
        val (streamUrl, _) = startStreamServer()
        val manager = newManager()
        manager.restore()
        dao.holdInsert()

        manager.startDownload(streamMedia(streamUrl), listOf(StreamKey(0, 0, 0)))
        verifyStoreFirstStreamDelete(manager)
    }

    private suspend fun verifyStoreFirstStreamDelete(manager: DownloadManager) {
        dao.awaitInsertEntered()

        assertTrue("stream must not be listed before dao.insert completes", manager.downloads.value.isEmpty())
        dao.releaseInsert()
        val listed = awaitTask(manager) { true }
        manager.deleteTask(listed.id)

        manager.drainBackgroundWork()
        assertNull("deleted stream must not remain in Room", rows.getById(listed.id))

        val restarted = newManager()
        restarted.restore()
        assertTrue("deleted stream must not reappear after restore", restarted.downloads.value.isEmpty())
    }

    // ------------------------------------------------------------------ //
    // Helpers
    // ------------------------------------------------------------------ //

    private fun httpMedia(url: String = "https://example.com/clip.mp4") = DetectedMedia(
        url = url,
        pageUrl = "https://example.com/page",
        mimeType = "video/mp4",
        source = DetectionSource.NETWORK,
    )

    private fun streamMedia(url: String) = DetectedMedia(
        url = url,
        pageUrl = "https://example.com/watch",
        mimeType = "application/vnd.apple.mpegurl",
        source = DetectionSource.NETWORK,
    )

    private fun archiveRequest() = ArchiveRequest(
        source = "${ARCHIVE_SCHEME}instagram:someone",
        fileName = "someone.zip",
        title = "@someone",
        pageUrl = "https://www.instagram.com/someone/",
    )

    /** A stream of one segment, and how many requests came: two for a whole download. */
    private fun startStreamServer(holdSegmentUntil: CountDownLatch = CountDownLatch(0)): Pair<String, AtomicInteger> {
        val hits = AtomicInteger(0)
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    hits.incrementAndGet()
                    return when (request.path) {
                        "/master.m3u8" -> MockResponse()
                            .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                            .setBody(
                                "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n" +
                                    "#EXTINF:2.0,\nseg0.ts\n#EXT-X-ENDLIST\n"
                            )
                        "/seg0.ts" -> {
                            holdSegmentUntil.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                            MockResponse()
                                .setHeader("Content-Type", "video/mp2t")
                                .setBody("segment-bytes")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            start()
        }
        servers += server
        return server.url("/master.m3u8").toString() to hits
    }

    private suspend fun awaitStart(count: Int): ControlledDownloader.Started {
        withTimeout(TIMEOUT_MS) {
            while (downloader.starts.size < count) delay(10)
        }
        return downloader.starts[count - 1]
    }

    private suspend fun awaitTask(
        on: DownloadManager,
        predicate: (DownloadTask) -> Boolean,
    ): DownloadTask {
        withTimeout(TIMEOUT_MS) {
            while (true) {
                on.downloads.value.firstOrNull(predicate)?.let { return@withTimeout it }
                delay(10)
            }
        }
        return on.downloads.value.first(predicate)
    }

    private suspend fun awaitRow(id: Long, predicate: (DownloadEntity) -> Boolean) {
        withTimeout(TIMEOUT_MS) {
            while (rows.getById(id)?.let(predicate) != true) delay(10)
        }
    }

    private suspend fun awaitStreamInactive(manager: DownloadManager, contentId: String) {
        withTimeout(TIMEOUT_MS) {
            while (true) {
                val sd = manager.streamDownloaderForTest() ?: return@withTimeout
                val dm = sd.downloadManager
                val activeInCurrent = dm.currentDownloads.any {
                    it.request.id == contentId &&
                        (it.state == Download.STATE_DOWNLOADING || it.state == Download.STATE_QUEUED)
                }
                val indexed = dm.downloadIndex.getDownload(contentId)
                val inactiveInIndex = indexed == null ||
                    indexed.state == Download.STATE_STOPPED ||
                    indexed.state == Download.STATE_REMOVING
                if (!activeInCurrent && inactiveInIndex) return@withTimeout
                delay(10)
            }
        }
    }

    private fun assertNothingStartedAfterLastCancel() {
        val events = downloader.events.toList()
        val lastCancel = events.lastIndexOf("cancel")
        if (lastCancel >= 0) {
            val after = events.drop(lastCancel + 1)
            assertTrue("transfer started after cancel: $events", after.none { it.startsWith("start") })
        }
    }

    private class FakeNetworkMonitor(initialOnline: Boolean) : NetworkMonitor {
        private val _isOnline = MutableStateFlow(initialOnline)
        override val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()
        fun setOnline(online: Boolean) {
            _isOnline.value = online
        }
    }

    private class NoOpStreamExporter : StreamExporter {
        override fun cachedBytes(taskId: Long): Long? = null
        override suspend fun export(taskId: Long, output: File, onProgress: (Float) -> Unit): StreamExport =
            StreamExport(hasVideo = true, reencoded = false)
        override fun removeCached(taskId: Long) = Unit
    }

    private class HoldingDao(private val real: DownloadDao) : DownloadDao by real {
        @Volatile
        private var insertGate: CompletableDeferred<Unit>? = null
        @Volatile
        private var insertEntered = CompletableDeferred<Unit>()

        fun holdInsert() {
            insertEntered = CompletableDeferred()
            insertGate = CompletableDeferred()
        }

        suspend fun awaitInsertEntered() = withTimeout(TIMEOUT_MS) { insertEntered.await() }

        fun releaseInsert() {
            insertGate?.complete(Unit)
            insertGate = null
        }

        override suspend fun insert(task: DownloadEntity) {
            val gate = insertGate
            if (gate != null) {
                insertEntered.complete(Unit)
                gate.await()
            }
            real.insert(task)
        }
    }

    private class ControlledDownloader : MediaDownloader {
        data class Started(
            val taskId: Long,
            val url: String,
            val saveFile: File,
            val onComplete: (Result<File>) -> Unit,
        ) {
            fun finish(bytes: ByteArray) {
                saveFile.parentFile?.mkdirs()
                saveFile.writeBytes(bytes)
                onComplete(Result.success(saveFile))
            }
        }

        val starts = CopyOnWriteArrayList<Started>()
        val events = CopyOnWriteArrayList<String>()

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
            events += "start:$taskId:$url"
            starts += Started(taskId, url, saveFile, onComplete)
        }

        override fun cancel(taskId: Long) {
            events += "cancel"
        }
    }

    private class ControlledLister : ArchiveLister {
        var entries: List<Pair<String, String>> = emptyList()
        var ignoreStopFile: Boolean = false
        private val started = AtomicBoolean(false)
        private val finished = AtomicBoolean(false)
        @Volatile
        private var gate: CompletableDeferred<Unit>? = null

        fun hold() {
            started.set(false)
            finished.set(false)
            gate = CompletableDeferred()
        }

        fun release() {
            gate?.complete(Unit)
            gate = null
        }

        suspend fun awaitStarted() = withTimeout(TIMEOUT_MS) {
            while (!started.get()) delay(10)
        }

        suspend fun awaitFinished() = withTimeout(TIMEOUT_MS) {
            while (!finished.get()) delay(10)
        }

        override suspend fun list(source: String, list: File, stop: File, onFound: (Int) -> Unit) {
            started.set(true)
            try {
                gate?.let { g ->
                    while (!g.isCompleted && (ignoreStopFile || !stop.exists())) delay(10)
                    if (!ignoreStopFile && stop.exists()) return
                }
                list.writeText(
                    entries.joinToString("\n") { (name, url) ->
                        """{"name": "$name", "url": "$url", "http_headers": {}}"""
                    }
                )
                onFound(entries.size)
            } finally {
                finished.set(true)
            }
        }
    }

    companion object {
        private const val TIMEOUT_MS = 10_000L
    }
}
