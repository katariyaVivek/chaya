package com.chaya.app.download

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.room.Room
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.DownloadDao
import com.chaya.app.database.DownloadEntity
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import com.chaya.app.streaming.StreamExport
import com.chaya.app.streaming.StreamExporter
import com.chaya.app.torrent.FakeTorrents
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Verifies that [DownloadManager] never calls `startForegroundService(DownloadService)` before
 * [DownloadManager.downloads] already contains the task in [DownloadState.DOWNLOADING], and never
 * starts the service when pre-flight checks (storage full, missing cache, or cancelled before take)
 * reject the work.
 */
@RunWith(RobolectricTestRunner::class)
// Not Chaya's own application: its start-up runs a second DownloadManager, which tidies the same folder
@Config(sdk = [35], application = Application::class)
class DownloadManagerServiceLifecycleTest {

    private data class ServiceStart(
        val intent: Intent,
        val snapshot: List<DownloadTask>,
    )

    /** Intercepts [Context.startForegroundService] synchronously and snapshots [DownloadManager.downloads]. */
    private class RecordingContext(base: Context) : ContextWrapper(base) {
        lateinit var managerProvider: () -> DownloadManager
        val starts = CopyOnWriteArrayList<ServiceStart>()

        override fun startForegroundService(service: Intent): ComponentName? {
            if (service.component?.className == DownloadService::class.java.name) {
                starts += ServiceStart(service, managerProvider().downloads.value)
            }
            return ComponentName(this, DownloadService::class.java)
        }
    }

    private class PassiveDownloader : MediaDownloader {
        val startedIds = CopyOnWriteArrayList<Long>()
        val startedDeferred = CompletableDeferred<Long>()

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
            startedIds += taskId
            startedDeferred.complete(taskId)
        }

        override fun cancel(taskId: Long) = Unit
    }

    private class FakeStreamExporter(
        var cached: Long? = 1024L * 1024L,
    ) : StreamExporter {
        val exportStarted = CompletableDeferred<Long>()
        val exportGate = CompletableDeferred<Unit>()

        override fun cachedBytes(taskId: Long): Long? = cached

        override suspend fun export(taskId: Long, output: File, onProgress: (Float) -> Unit): StreamExport {
            exportStarted.complete(taskId)
            exportGate.await()
            output.writeBytes(ByteArray(64))
            return StreamExport(hasVideo = true, reencoded = false)
        }

        override fun removeCached(taskId: Long) = Unit
    }

    private class HoldingArchiveLister : ArchiveLister {
        val listed = CompletableDeferred<String>()
        val gate = CompletableDeferred<Unit>()

        override suspend fun list(source: String, list: File, stop: File, onFound: (Int) -> Unit) {
            listed.complete(source)
            gate.await()
        }
    }

    private lateinit var recordingContext: RecordingContext
    private lateinit var db: ChayaDatabase
    private lateinit var dao: DownloadDao
    private lateinit var downloader: PassiveDownloader
    private lateinit var exporter: FakeStreamExporter
    private lateinit var archiveLister: HoldingArchiveLister
    private lateinit var torrents: FakeTorrents
    private var freeSpace: Long = Long.MAX_VALUE
    private val managers = mutableListOf<DownloadManager>()

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        File(app.filesDir, "downloads").deleteRecursively()
        recordingContext = RecordingContext(app)
        db = Room.inMemoryDatabaseBuilder(app, ChayaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.downloadDao()
        downloader = PassiveDownloader()
        exporter = FakeStreamExporter()
        archiveLister = HoldingArchiveLister()
        torrents = FakeTorrents()
    }

    @After
    fun tearDown() {
        exporter.exportGate.complete(Unit)
        archiveLister.gate.complete(Unit)
        runBlocking { managers.forEach { it.drainBackgroundWork() } }
        db.close()
        File(RuntimeEnvironment.getApplication().filesDir, "downloads").deleteRecursively()
    }

    private fun newManager(
        relookup: Relookup? = null,
    ): DownloadManager = DownloadManager(
        context = recordingContext,
        dao = dao,
        downloader = downloader,
        freeBytes = { freeSpace },
        archiveLister = archiveLister,
        streamExporter = exporter,
        torrents = torrents,
        relookup = relookup,
    ).also { dm ->
        recordingContext.managerProvider = { dm }
        managers += dm
    }

    private suspend fun awaitServiceStarts(expected: Int) {
        withTimeout(5_000) {
            while (recordingContext.starts.size < expected) {
                kotlinx.coroutines.yield()
            }
        }
    }

    private fun assertAllStartsSawDownloading(taskId: Long? = null) {
        assertTrue("expected DownloadService to be started", recordingContext.starts.isNotEmpty())
        recordingContext.starts.forEach { start ->
            val matching = if (taskId != null) {
                start.snapshot.filter { it.id == taskId && it.state == DownloadState.DOWNLOADING }
            } else {
                start.snapshot.filter { it.state == DownloadState.DOWNLOADING }
            }
            assertTrue(
                "ensureServiceRunning() fired before task was DOWNLOADING; snapshot=${start.snapshot.map { it.id to it.state }}",
                matching.isNotEmpty(),
            )
        }
    }

    // ---- Fresh starts (startDownload, startArchive, startTorrent) ---- //

    @Test
    fun `startDownload with DetectedMedia starts service only after task is DOWNLOADING`() = runBlocking {
        val manager = newManager()
        manager.restore()

        manager.startDownload(
            DetectedMedia(
                url = "https://cdn.example/clip.mp4",
                mimeType = "video/mp4",
                pageUrl = "https://example.com",
                source = DetectionSource.NETWORK,
                title = "Clip",
            ),
        )

        withTimeout(5_000) { downloader.startedDeferred.await() }
        awaitServiceStarts(1)
        assertAllStartsSawDownloading()
    }

    @Test
    fun `startDownload with DownloadRequest starts service only after task is DOWNLOADING`() = runBlocking {
        val manager = newManager()
        manager.restore()

        manager.startDownload(
            DownloadRequest(
                url = "https://cdn.example/video.mp4",
                fileName = "video.mp4",
                mimeType = "video/mp4",
                title = "Video",
            ),
        )

        withTimeout(5_000) { downloader.startedDeferred.await() }
        awaitServiceStarts(1)
        assertAllStartsSawDownloading()
    }

    @Test
    fun `startArchive starts service only after task is DOWNLOADING`() = runBlocking {
        val manager = newManager()
        manager.restore()

        manager.startArchive(
            ArchiveRequest(
                source = "${ARCHIVE_SCHEME}instagram:user",
                fileName = "user.zip",
                title = "@user",
                pageUrl = "https://instagram.com/user/",
            ),
        )

        withTimeout(5_000) { archiveLister.listed.await() }
        awaitServiceStarts(1)
        assertAllStartsSawDownloading()
    }

    @Test
    fun `startArchive does not start service when storage is full`() = runBlocking {
        freeSpace = 0L
        val manager = newManager()
        manager.restore()

        manager.startArchive(
            ArchiveRequest(
                source = "${ARCHIVE_SCHEME}instagram:user",
                fileName = "user.zip",
                title = "@user",
                pageUrl = "https://instagram.com/user/",
            ),
        )

        withTimeout(5_000) {
            manager.downloads.first { list -> list.any { it.state == DownloadState.FAILED } }
        }
        assertEquals(0, recordingContext.starts.size)
    }

    @Test
    fun `startTorrent starts service only after task is DOWNLOADING`() = runBlocking {
        val manager = newManager()
        manager.restore()

        val magnet = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Sample"
        manager.startTorrent(magnet, "Sample")

        withTimeout(5_000) {
            manager.downloads.first { list -> list.any { it.state == DownloadState.DOWNLOADING } }
        }
        awaitServiceStarts(1)
        assertAllStartsSawDownloading()
    }

    // ---- resumeDownload across all branches ---- //

    @Test
    fun `resumeDownload for plain HTTP starts service only after state is DOWNLOADING`() = runBlocking {
        val id = 10L
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = id,
                    url = "https://cdn.example/http.mp4",
                    pageUrl = "https://example.com",
                    fileName = "http.mp4",
                    mimeType = "video/mp4",
                    state = DownloadState.PAUSED,
                ),
            ),
        )
        val manager = newManager()
        manager.restore()

        manager.resumeDownload(id)

        withTimeout(5_000) { downloader.startedDeferred.await() }
        awaitServiceStarts(1)
        assertAllStartsSawDownloading(id)
    }

    @Test
    fun `resumeDownload for engine task with own headers starts service only after state is DOWNLOADING`() = runBlocking {
        val id = 11L
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = id,
                    url = "https://cdn.example/engine.mp4",
                    pageUrl = "https://example.com",
                    fileName = "engine.mp4",
                    mimeType = "video/mp4",
                    state = DownloadState.PAUSED,
                    requestHeaders = mapOf("Authorization" to "Bearer token"),
                ),
            ),
        )
        val manager = newManager()
        manager.restore()

        manager.resumeDownload(id)

        withTimeout(5_000) { downloader.startedDeferred.await() }
        awaitServiceStarts(1)
        assertAllStartsSawDownloading(id)
    }

    @Test
    fun `resumeDownload for archive starts service only after state is DOWNLOADING`() = runBlocking {
        val id = 12L
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = id,
                    url = "${ARCHIVE_SCHEME}instagram:user",
                    pageUrl = "https://instagram.com/user/",
                    fileName = "user.zip",
                    mimeType = DownloadManager.ARCHIVE_MIME,
                    filePath = File(recordingContext.filesDir, "downloads/user.zip").absolutePath,
                    state = DownloadState.PAUSED,
                ),
            ),
        )
        val manager = newManager()
        manager.restore()

        manager.resumeDownload(id)

        withTimeout(5_000) { archiveLister.listed.await() }
        awaitServiceStarts(1)
        assertAllStartsSawDownloading(id)
    }

    @Test
    fun `resumeDownload for paused stream starts service only after state is DOWNLOADING`() = runBlocking {
        val id = 120L
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = id,
                    url = "https://cdn.example/paused.m3u8",
                    pageUrl = "https://example.com",
                    fileName = "paused.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.PAUSED,
                ),
            ),
        )
        val manager = newManager()
        manager.restore()

        manager.resumeDownload(id)

        withTimeout(5_000) {
            manager.downloads.first { list -> list.any { it.id == id && it.state == DownloadState.DOWNLOADING } }
        }
        awaitServiceStarts(1)
        assertAllStartsSawDownloading(id)
    }

    @Test
    fun `resumeDownload for torrent starts service only after state is DOWNLOADING`() = runBlocking {
        val id = 13L
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = id,
                    url = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Paused",
                    pageUrl = null,
                    fileName = "Paused",
                    mimeType = null,
                    state = DownloadState.PAUSED,
                ),
            ),
        )
        val manager = newManager()
        manager.restore()

        manager.resumeDownload(id)

        withTimeout(5_000) {
            manager.downloads.first { list -> list.any { it.id == id && it.state == DownloadState.DOWNLOADING } }
        }
        awaitServiceStarts(1)
        assertAllStartsSawDownloading(id)
    }

    @Test
    fun `resumeDownload for denied looked-up stream starts service only after state is DOWNLOADING`() = runBlocking {
        val id = 14L
        val lookupGate = CompletableDeferred<Unit>()
        val lookupEntered = CompletableDeferred<Unit>()
        val fakeRelookup = object : Relookup {
            override suspend fun find(source: LookupSource, wantSound: Boolean): FreshTracks? = null
            override suspend fun findStream(source: LookupSource): FreshTracks? {
                lookupEntered.complete(Unit)
                lookupGate.await()
                return null
            }
        }
        val lookup = LookupSource(
            url = "https://example.com/watch?v=1",
            usedSignIn = false,
            picture = TrackIdentity(formatId = "hls-720"),
        )
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = id,
                    url = "https://cdn.example/master.m3u8",
                    pageUrl = "https://example.com/watch?v=1",
                    fileName = "stream.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.FAILED,
                    error = DownloadError.HttpStatus(403),
                    lookup = lookup,
                ),
            ),
        )
        val manager = newManager(relookup = fakeRelookup)
        manager.restore()

        manager.resumeDownload(id)

        withTimeout(5_000) { lookupEntered.await() }
        awaitServiceStarts(1)
        assertAllStartsSawDownloading(id)
        lookupGate.complete(Unit)
        Unit
    }

    @Test
    fun `resumeDownload does not start service when storage is full`() = runBlocking {
        val id = 15L
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = id,
                    url = "https://cdn.example/big.mp4",
                    pageUrl = "https://example.com",
                    fileName = "big.mp4",
                    mimeType = "video/mp4",
                    state = DownloadState.PAUSED,
                    totalBytes = 100L * 1024L * 1024L,
                ),
            ),
        )
        freeSpace = 0L
        val manager = newManager()
        manager.restore()

        manager.resumeDownload(id)

        withTimeout(5_000) {
            manager.downloads.first { list -> list.any { it.id == id && it.state == DownloadState.FAILED } }
        }
        assertEquals(0, recordingContext.starts.size)
    }

    @Test
    fun `resumeDownload does not start service when task is deleted before resume takes lock`() = runBlocking {
        val id = 16L
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = id,
                    url = "https://cdn.example/race.mp4",
                    pageUrl = "https://example.com",
                    fileName = "race.mp4",
                    mimeType = "video/mp4",
                    state = DownloadState.PAUSED,
                ),
            ),
        )
        val manager = newManager()
        manager.restore()

        val reachedHook = CountDownLatch(1)
        val releaseHook = CountDownLatch(1)
        manager.beforeResumeTakes = { taskId ->
            if (taskId == id) {
                reachedHook.countDown()
                releaseHook.await(5, TimeUnit.SECONDS)
            }
        }

        manager.resumeDownload(id)
        assertTrue(reachedHook.await(5, TimeUnit.SECONDS))
        // Delete the task while resume is waiting, then let resume proceed.
        manager.deleteTask(id)
        releaseHook.countDown()
        manager.drainBackgroundWork()

        assertEquals(0, recordingContext.starts.size)
    }

    // ---- saveAsFile ---- //

    @Test
    fun `saveAsFile starts service only after state is DOWNLOADING`() = runBlocking {
        val id = 20L
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = id,
                    url = "https://cdn.example/live.m3u8",
                    pageUrl = "https://example.com",
                    fileName = "live.m3u8",
                    mimeType = "application/x-mpegURL",
                    filePath = null,
                    state = DownloadState.COMPLETED,
                ),
            ),
        )
        val manager = newManager()
        manager.restore()

        manager.saveAsFile(id)

        withTimeout(5_000) { exporter.exportStarted.await() }
        awaitServiceStarts(1)
        assertAllStartsSawDownloading(id)
    }

    @Test
    fun `saveAsFile does not start service when cached stream is missing`() = runBlocking {
        val id = 21L
        exporter.cached = null
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = id,
                    url = "https://cdn.example/missing.m3u8",
                    pageUrl = "https://example.com",
                    fileName = "missing.m3u8",
                    mimeType = "application/x-mpegURL",
                    filePath = null,
                    state = DownloadState.COMPLETED,
                ),
            ),
        )
        val manager = newManager()
        manager.restore()

        manager.saveAsFile(id)

        withTimeout(5_000) {
            manager.downloads.first { list -> list.any { it.id == id && it.saveNote != null } }
        }
        assertEquals(0, recordingContext.starts.size)
    }

    @Test
    fun `saveAsFile does not start service when storage is full`() = runBlocking {
        val id = 22L
        freeSpace = 0L
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = id,
                    url = "https://cdn.example/full.m3u8",
                    pageUrl = "https://example.com",
                    fileName = "full.m3u8",
                    mimeType = "application/x-mpegURL",
                    filePath = null,
                    state = DownloadState.COMPLETED,
                ),
            ),
        )
        val manager = newManager()
        manager.restore()

        manager.saveAsFile(id)

        withTimeout(5_000) {
            manager.downloads.first { list -> list.any { it.id == id && it.saveNote != null } }
        }
        assertEquals(0, recordingContext.starts.size)
    }
}
