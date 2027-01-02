package com.chaya.app.download

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.DownloadDao
import com.chaya.app.database.DownloadEntity
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import com.chaya.app.streaming.StreamExport
import com.chaya.app.streaming.StreamExporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies synchronized filename reservation across every download entry point:
 * two-track [DownloadManager.startDownload], [DownloadManager.startArchive],
 * HTTP [DownloadManager.startDownload], [DownloadManager.saveStreamAsFile],
 * resume via `ensureFileFor`, and server-suggested renames via `renameToServerName`.
 */
@RunWith(RobolectricTestRunner::class)
// Not Chaya's own application: its start-up runs a second DownloadManager, which tidies the same folder
@Config(sdk = [35], application = Application::class)
class DownloadManagerFileNameReservationTest {

    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private lateinit var rawDao: DownloadDao
    private lateinit var dao: GatedInsertDao
    private lateinit var saveDir: File
    private val downloader = RecordingDownloader()
    private val merger = RecordingMerger()
    private val lister = RecordingArchiveLister()
    private val exporter = RecordingExporter()
    private val managers = mutableListOf<DownloadManager>()
    @Volatile private var freeSpace = Long.MAX_VALUE
    private lateinit var manager: DownloadManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        saveDir = File(context.filesDir, "downloads")
        saveDir.deleteRecursively()
        saveDir.mkdirs()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        rawDao = db.downloadDao()
        dao = GatedInsertDao(rawDao)
        manager = newManager()
    }

    @After
    fun tearDown() {
        runBlocking { managers.forEach { it.drainBackgroundWork() } }
        lister.releaseAll()
        exporter.releaseAll()
        dao.releaseAll()
        db.close()
        saveDir.deleteRecursively()
    }

    private fun newManager(
        downloadDao: DownloadDao = dao,
        mediaDownloader: MediaDownloader = downloader,
        mediaMerger: MediaMerger = merger,
        archiveLister: ArchiveLister? = lister,
        streamExporter: StreamExporter? = exporter,
    ): DownloadManager = DownloadManager(
        context = context,
        dao = downloadDao,
        downloader = mediaDownloader,
        freeBytes = { freeSpace },
        merger = mediaMerger,
        archiveLister = archiveLister,
        archiveRetryDelaysMillis = listOf(10L),
        streamExporter = streamExporter,
    ).also { managers += it }

    // ---- 1. Concurrent two-track startDownload(request) ---- //

    @Test
    fun `concurrent two-track downloads with identical titles get distinct paths and finish intact`() = runBlocking {
        manager.restore()
        val req1 = DownloadRequest(
            url = "https://cdn.example/v1",
            audioUrl = "https://cdn.example/a1",
            fileName = "Clip.mp4",
            mimeType = "video/mp4",
            title = "Clip",
        )
        val req2 = DownloadRequest(
            url = "https://cdn.example/v2",
            audioUrl = "https://cdn.example/a2",
            fileName = "Clip.mp4",
            mimeType = "video/mp4",
            title = "Clip",
        )

        manager.startDownload(req1)
        manager.startDownload(req2)

        assertTrue(awaitUntil { manager.downloads.value.size == 2 && downloader.calls.size == 2 })
        val tasks = manager.downloads.value.sortedBy { it.id }
        val path1 = tasks[0].filePath
        val path2 = tasks[1].filePath
        assertNotNull(path1)
        assertNotNull(path2)
        assertNotEquals("concurrent two-track downloads must not share filePath", path1, path2)
        assertEquals(setOf("Clip.mp4", "Clip (2).mp4"), tasks.map { it.fileName }.toSet())

        // Complete both video and audio tracks for both tasks.
        val videoCalls = downloader.calls.toList()
        videoCalls.forEachIndexed { idx, call ->
            call.saveFile.writeBytes("video-$idx".toByteArray())
            call.onComplete(Result.success(call.saveFile))
        }
        assertTrue(awaitUntil { downloader.calls.size == 4 })
        val audioCalls = downloader.calls.drop(2)
        audioCalls.forEachIndexed { idx, call ->
            call.saveFile.writeBytes("audio-$idx".toByteArray())
            call.onComplete(Result.success(call.saveFile))
        }

        assertTrue(awaitUntil { manager.downloads.value.all { it.state == DownloadState.COMPLETED } })
        assertTrue("first output file must exist", File(path1!!).isFile)
        assertTrue("second output file must exist", File(path2!!).isFile)

        // Deleting the first completed task must leave the second task's file intact.
        manager.deleteTask(tasks[0].id)
        assertTrue(awaitUntil { manager.downloads.value.size == 1 })
        assertTrue(awaitUntil { !File(path1).exists() })
        assertTrue("deleting one download must leave the other's finished file untouched", File(path2).isFile)
    }

    @Test
    fun `deleting a paused colliding download leaves the active same-title download and its work files intact`() = runBlocking {
        manager.restore()
        val req1 = DownloadRequest(
            url = "https://cdn.example/v1",
            audioUrl = "https://cdn.example/a1",
            fileName = "Clip.mp4",
            mimeType = "video/mp4",
            title = "Clip",
        )
        val req2 = DownloadRequest(
            url = "https://cdn.example/v2",
            audioUrl = "https://cdn.example/a2",
            fileName = "Clip.mp4",
            mimeType = "video/mp4",
            title = "Clip",
        )

        manager.startDownload(req1)
        assertTrue(awaitUntil { manager.downloads.value.size == 1 && downloader.calls.size == 1 })
        val first = manager.downloads.value.single()
        val firstPart = downloader.calls.single().saveFile
        firstPart.writeBytes(ByteArray(32))
        manager.pauseDownload(first.id)
        assertTrue(awaitUntil { manager.downloads.value.single().state == DownloadState.PAUSED })

        // Start a second download with the same title while the first is paused (no final file on disk yet).
        manager.startDownload(req2)
        assertTrue(awaitUntil { manager.downloads.value.size == 2 && downloader.calls.size == 2 })
        val second = manager.downloads.value.first { it.id != first.id }
        assertNotEquals(first.filePath, second.filePath)
        val secondPart = downloader.calls[1].saveFile
        secondPart.writeBytes(ByteArray(64))

        // Delete the paused first download; the second's work file must remain untouched.
        manager.deleteTask(first.id)
        assertTrue(awaitUntil { manager.downloads.value.size == 1 })
        assertTrue(awaitUntil { !firstPart.exists() })
        assertTrue("second download's work file must not be deleted", secondPart.isFile)
        assertEquals(64L, secondPart.length())
    }

    // ---- 2. Concurrent startArchive ---- //

    @Test
    fun `concurrent archives with identical filenames get distinct paths and items directories`() = runBlocking {
        manager.restore()
        lister.gate = CompletableDeferred()
        val req1 = ArchiveRequest(
            source = "${ARCHIVE_SCHEME}instagram:alice",
            fileName = "alice.zip",
            title = "@alice",
            pageUrl = "https://instagram.com/alice",
        )
        val req2 = ArchiveRequest(
            source = "${ARCHIVE_SCHEME}instagram:alice",
            fileName = "alice.zip",
            title = "@alice",
            pageUrl = "https://instagram.com/alice",
        )

        manager.startArchive(req1)
        manager.startArchive(req2)

        assertTrue(awaitUntil { manager.downloads.value.size == 2 })
        val tasks = manager.downloads.value.sortedBy { it.id }
        assertNotEquals("concurrent archives must not share filePath", tasks[0].filePath, tasks[1].filePath)
        assertEquals(setOf("alice.zip", "alice (2).zip"), tasks.map { it.fileName }.toSet())

        // Create a marker file inside the second archive's .items directory, then delete the first archive.
        val items2 = File("${tasks[1].filePath}.items").apply { mkdirs() }
        val marker = File(items2, "item1.jpg").apply { writeBytes(ByteArray(16)) }

        manager.deleteTask(tasks[0].id)
        assertTrue(awaitUntil { manager.downloads.value.size == 1 })
        assertTrue("deleting first archive must leave second archive's .items untouched", marker.isFile)
    }

    @Test
    fun `drainBackgroundWork stops archive relisting when lister returns as cancellation arrives`() = runBlocking {
        manager.restore()
        val listEntered = CountDownLatch(1)
        lister.gate = CompletableDeferred()
        lister.onListEntered = { listEntered.countDown() }
        lister.swallowCancellation = true

        manager.startArchive(
            ArchiveRequest(
                source = "${ARCHIVE_SCHEME}instagram:alice",
                fileName = "alice.zip",
                title = "@alice",
                pageUrl = "https://instagram.com/alice",
            ),
        )
        assertTrue("archive listing must start", listEntered.await(5, TimeUnit.SECONDS))
        val task = manager.downloads.value.single()
        val itemsDir = File("${task.filePath}.items")
        assertTrue(itemsDir.deleteRecursively())

        withTimeout(5_000) { manager.drainBackgroundWork(settleMillis = 0) }

        assertEquals("cancelled archive listing must not relist during drain", 1, lister.callCount.get())
        assertFalse("runArchive must not recreate .items after cancellation", itemsDir.exists())
    }

    @Test
    fun `drainBackgroundWork ignores archive listing error after cancellation arrives`() = runBlocking {
        manager.restore()
        val listEntered = CountDownLatch(1)
        lister.gate = CompletableDeferred()
        lister.onListEntered = { listEntered.countDown() }
        lister.failOnCancel = IOException("interrupted during drain")

        manager.startArchive(
            ArchiveRequest(
                source = "${ARCHIVE_SCHEME}instagram:bob",
                fileName = "bob.zip",
                title = "@bob",
                pageUrl = "https://instagram.com/bob",
            ),
        )
        assertTrue("archive listing must start", listEntered.await(5, TimeUnit.SECONDS))

        manager.drainBackgroundWork(settleMillis = 0)

        assertEquals("listing error after cancellation must not mark the task failed", DownloadState.DOWNLOADING, manager.downloads.value.single().state)
        assertEquals(1, lister.callCount.get())
    }

    @Test
    fun `drainBackgroundWork is idempotent when called twice on the same manager`() = runBlocking {
        manager.restore()
        val listEntered = CountDownLatch(1)
        lister.gate = CompletableDeferred()
        lister.onListEntered = { listEntered.countDown() }

        manager.startArchive(
            ArchiveRequest(
                source = "${ARCHIVE_SCHEME}instagram:carol",
                fileName = "carol.zip",
                title = "@carol",
                pageUrl = "https://instagram.com/carol",
            ),
        )
        assertTrue("archive listing must start", listEntered.await(5, TimeUnit.SECONDS))

        manager.drainBackgroundWork(settleMillis = 0)
        manager.drainBackgroundWork(settleMillis = 0)

        assertEquals(1, lister.callCount.get())
    }

    // ---- 3. Concurrent startHttp ---- //

    @Test
    fun `concurrent HTTP downloads with identical titles reserve distinct paths even across Room suspension`() = runBlocking {
        manager.restore()
        // Hold Room inserts until 2 concurrent startHttp coroutines have both reserved names and entered dao.insert.
        dao.holdInserts(expectedCount = 2)

        val media1 = DetectedMedia(
            url = "https://cdn.example/1/Lecture.mp4",
            mimeType = "video/mp4",
            title = "Lecture",
            pageUrl = "https://example.com/1",
            source = DetectionSource.NETWORK,
        )
        val media2 = DetectedMedia(
            url = "https://cdn.example/2/Lecture.mp4",
            mimeType = "video/mp4",
            title = "Lecture",
            pageUrl = "https://example.com/2",
            source = DetectionSource.NETWORK,
        )

        manager.startDownload(media1)
        manager.startDownload(media2)

        assertTrue("both inserts should reach Room concurrently", dao.allArrived.await(5, TimeUnit.SECONDS))
        dao.releaseAll()

        assertTrue(awaitUntil { manager.downloads.value.size == 2 && downloader.calls.size == 2 })
        val paths = manager.downloads.value.mapNotNull { it.filePath }
        assertEquals(2, paths.size)
        assertEquals("concurrent HTTP downloads must reserve distinct paths", 2, paths.distinct().size)
        assertEquals(setOf("Lecture.mp4", "Lecture (2).mp4"), manager.downloads.value.map { it.fileName }.toSet())
    }

    // ---- 4. saveStreamAsFile races, cancel/fail release, and .m4a switch ---- //

    @Test
    fun `stream Save as MP4 racing another same-named download reserves a distinct path`() = runBlocking {
        insertCompletedStream(id = 1, fileName = "Show.mp4")
        manager.restore()

        val exportStarted = CountDownLatch(1)
        exporter.onExportEntered = { exportStarted.countDown() }
        exporter.gate = CompletableDeferred()

        manager.streamCompleted(1)
        assertTrue("stream export must start", exportStarted.await(5, TimeUnit.SECONDS))

        // While stream 1 is exporting to Show.mp4.saving (with filePath = null in _downloads),
        // start an HTTP download with the same title.
        val media = DetectedMedia(
            url = "https://cdn.example/Show.mp4",
            mimeType = "video/mp4",
            title = "Show",
            pageUrl = "https://example.com/show",
            source = DetectionSource.NETWORK,
        )
        manager.startDownload(media)
        assertTrue(awaitUntil { manager.downloads.value.size == 2 && downloader.calls.size == 1 })

        val httpTask = manager.downloads.value.first { it.id != 1L }
        assertEquals("HTTP download must not take the reserved Show.mp4 path", "Show (2).mp4", httpTask.fileName)

        // Let stream export finish: it commits Show.mp4 while HTTP download keeps Show (2).mp4.
        exporter.releaseAll()
        assertTrue(awaitUntil { manager.downloads.value.first { it.id == 1L }.filePath != null })
        val streamTask = manager.downloads.value.first { it.id == 1L }
        assertEquals("Show.mp4", streamTask.fileName)
        assertNotEquals(streamTask.filePath, httpTask.filePath)
    }

    @Test
    fun `cancelled or failed stream Save as MP4 releases its reserved path for later downloads`() = runBlocking {
        insertCompletedStream(id = 1, fileName = "Recital.mp4")
        manager.restore()

        // First attempt fails during export.
        exporter.failWith = IOException("muxer failed")
        manager.streamCompleted(1)
        assertTrue(awaitUntil { manager.downloads.value.single().saveNote != null })

        // Path Recital.mp4 must now be free for a new download.
        val media = DetectedMedia(
            url = "https://cdn.example/Recital.mp4",
            mimeType = "video/mp4",
            title = "Recital",
            pageUrl = "https://example.com/recital",
            source = DetectionSource.NETWORK,
        )
        manager.startDownload(media)
        assertTrue(awaitUntil { manager.downloads.value.size == 2 })
        val httpTask = manager.downloads.value.first { it.id != 1L }
        assertEquals("Recital.mp4", httpTask.fileName)
    }

    @Test
    fun `a stream whose Save as MP4 failed has given its name back by the time it says so`() = runBlocking {
        insertCompletedStream(id = 1, fileName = "Recital.mp4")
        manager.restore()
        // Room takes its time over the failure, which the person already sees
        dao.holdUpdates()
        exporter.failWith = IOException("muxer failed")
        manager.streamCompleted(1)
        assertTrue(awaitUntil { manager.downloads.value.single().saveNote != null })

        manager.startDownload(DownloadRequest(url = "https://cdn.example/Recital.mp4", fileName = "Recital.mp4", mimeType = "video/mp4", title = "Recital"))
        assertTrue(awaitUntil { manager.downloads.value.size == 2 })
        assertEquals("Recital.mp4", manager.downloads.value.first { it.id != 1L }.fileName)
    }

    @Test
    fun `cancelling stream Save as MP4 releases its reserved path for later downloads`() = runBlocking {
        insertCompletedStream(id = 1, fileName = "Encore.mp4")
        manager.restore()

        val exportStarted = CountDownLatch(1)
        exporter.onExportEntered = { exportStarted.countDown() }
        exporter.gate = CompletableDeferred()

        manager.streamCompleted(1)
        assertTrue("stream export must start", exportStarted.await(5, TimeUnit.SECONDS))

        manager.pauseDownload(1)
        assertTrue(awaitUntil { manager.downloads.value.single().saveNote != null })

        // Encore.mp4 must now be released and reusable by a subsequent download.
        manager.startDownload(
            DownloadRequest(
                url = "https://cdn.example/Encore.mp4",
                fileName = "Encore.mp4",
                mimeType = "video/mp4",
                title = "Encore",
            ),
        )
        assertTrue(awaitUntil { manager.downloads.value.size == 2 })
        val next = manager.downloads.value.first { it.id != 1L }
        assertEquals("Encore.mp4", next.fileName)
    }

    @Test
    fun `deleting a colliding stream task leaves another actively saving stream untouched`() = runBlocking {
        insertCompletedStream(id = 1, fileName = "Concert.mp4")
        insertCompletedStream(id = 2, fileName = "Concert.mp4")
        manager.restore()

        val exportStarted = CountDownLatch(1)
        exporter.onExportEntered = { exportStarted.countDown() }
        exporter.gate = CompletableDeferred()

        manager.streamCompleted(1)
        assertTrue("stream 1 export must start", exportStarted.await(5, TimeUnit.SECONDS))

        // Delete stream 2 (same title) while stream 1 is actively exporting Concert.task-1-*.mp4.saving.
        manager.deleteTask(2)
        assertTrue(awaitUntil { manager.downloads.value.size == 1 })
        assertTrue(
            "stream 1's active .saving file must not be deleted by stream 2's deletion",
            saveDir.listFiles().orEmpty().any { it.isFile && it.name.startsWith("Concert.task-1-") && it.name.endsWith(".mp4.saving") },
        )

        exporter.releaseAll()
        assertTrue(awaitUntil { manager.downloads.value.single().filePath != null })
        assertEquals("Concert.mp4", manager.downloads.value.single().fileName)
        assertTrue(File(saveDir, "Concert.mp4").isFile)
    }

    @Test
    fun `audio-only stream Save as MP4 switches to unique M4A and releases unused MP4 reservation`() = runBlocking {
        insertCompletedStream(id = 1, fileName = "Podcast.mp4")
        // Another paused task already claims Podcast.m4a in _downloads (no file on disk yet).
        rawDao.insert(
            DownloadEntity(
                id = 2,
                url = "https://cdn.example/existing.m4a",
                pageUrl = null,
                fileName = "Podcast.m4a",
                mimeType = "audio/mp4",
                filePath = File(saveDir, "Podcast.m4a").absolutePath,
                totalBytes = null,
                state = DownloadState.PAUSED,
            ),
        )
        manager.restore()

        exporter.result = StreamExport(hasVideo = false, reencoded = false)
        manager.streamCompleted(1)

        assertTrue(awaitUntil { manager.downloads.value.first { it.id == 1L }.filePath != null })
        val saved = manager.downloads.value.first { it.id == 1L }
        assertEquals("audio-only save must avoid colliding with paused Podcast.m4a", "Podcast (2).m4a", saved.fileName)

        // The unused Podcast.mp4 reservation must have been released so a new video download gets Podcast.mp4.
        manager.startDownload(
            DownloadRequest(
                url = "https://cdn.example/podcast.mp4",
                fileName = "Podcast.mp4",
                mimeType = "video/mp4",
                title = "Podcast",
            ),
        )
        assertTrue(awaitUntil { manager.downloads.value.size == 3 })
        val newVideo = manager.downloads.value.first { it.id != 1L && it.id != 2L }
        assertEquals("Podcast.mp4", newVideo.fileName)
    }

    @Test
    fun `a download started the moment a failed Save as MP4 shows gets the plain name`() = runBlocking {
        insertCompletedStream(id = 1, fileName = "Recital.mp4")
        manager.restore()
        exporter.failWith = IOException("muxer failed")

        val next = startTheMoment({ it.saveNote != null }, videoRequest("Recital")) { manager.streamCompleted(1) }

        assertEquals("Recital.mp4", next.fileName)
    }

    @Test
    fun `a download started the moment a Save as MP4 could not be renamed gets the plain name`() = runBlocking {
        insertCompletedStream(id = 1, fileName = "Matinee.mp4")
        manager.restore()
        manager.beforeSaveFinalize = {
            saveDir.listFiles().orEmpty()
                .filter { it.isFile && it.name.startsWith("Matinee.task-1-") && it.name.endsWith(".mp4.saving") }
                .forEach { it.delete() }
        }

        val next = startTheMoment({ it.saveNote != null }, videoRequest("Matinee")) { manager.streamCompleted(1) }

        assertEquals("Matinee.mp4", next.fileName)
    }

    @Test
    fun `a download started the moment a stopped Save as MP4 shows gets the plain name`() = runBlocking {
        insertCompletedStream(id = 1, fileName = "Encore.mp4")
        manager.restore()
        val exportStarted = CountDownLatch(1)
        exporter.onExportEntered = { exportStarted.countDown() }
        exporter.gate = CompletableDeferred()
        manager.streamCompleted(1)
        assertTrue("stream export must start", exportStarted.await(5, TimeUnit.SECONDS))

        val next = startTheMoment({ it.saveNote != null }, videoRequest("Encore")) { manager.pauseDownload(1) }

        assertEquals("Encore.mp4", next.fileName)
    }

    @Test
    fun `a video started the moment a sound-only save shows gets the MP4 name it did not use`() = runBlocking {
        insertCompletedStream(id = 1, fileName = "Podcast.mp4")
        manager.restore()
        exporter.result = StreamExport(hasVideo = false, reencoded = false)

        val next = startTheMoment({ it.filePath != null }, videoRequest("Podcast")) { manager.streamCompleted(1) }

        assertEquals("Podcast.m4a", manager.downloads.value.first { it.id == 1L }.fileName)
        assertEquals("Podcast.mp4", next.fileName)
    }

    @Test
    fun `a save that gave its MP4 name back does not take it from the download that has it now`() = runBlocking {
        insertCompletedStream(id = 1, fileName = "Podcast.mp4")
        manager.restore()
        exporter.result = StreamExport(hasVideo = false, reencoded = false)
        // Neither new download is stored, so only its reservation keeps its name.
        dao.holdInserts(expectedCount = 2)

        val watching = atTheMoment({ it.filePath != null }) {
            manager.startDownload(videoRequest("Podcast"))
            waitFor { dao.allArrived.count == 1L }
        }
        manager.streamCompleted(1)
        assertTrue("the save must finish", awaitUntil { exporter.removed.isNotEmpty() })
        watching.cancel()
        manager.startDownload(videoRequest("Podcast"))
        assertTrue(awaitUntil { dao.allArrived.count == 0L })
        dao.releaseAll()

        assertTrue(awaitUntil { manager.downloads.value.size == 3 })
        assertEquals(
            setOf("Podcast.mp4", "Podcast (2).mp4"),
            manager.downloads.value.filter { it.id != 1L }.map { it.fileName }.toSet(),
        )
    }

    // ---- 5. Resume via ensureFileFor ---- //

    @Test
    fun `resuming an HTTP task with null filePath avoids path claimed by another task in downloads`() = runBlocking {
        // Task 1 is failed with filePath = null (e.g. failed storage pre-flight).
        rawDao.insert(
            DownloadEntity(
                id = 1,
                url = "https://cdn.example/a.mp4",
                pageUrl = null,
                fileName = "Movie.mp4",
                mimeType = "video/mp4",
                filePath = null,
                totalBytes = null,
                state = DownloadState.FAILED,
                errorMessage = "STORAGE_FULL",
            ),
        )
        // Task 2 is paused and claims Movie.mp4 in _downloads, with no file on disk yet.
        rawDao.insert(
            DownloadEntity(
                id = 2,
                url = "https://cdn.example/b.mp4",
                pageUrl = null,
                fileName = "Movie.mp4",
                mimeType = "video/mp4",
                filePath = File(saveDir, "Movie.mp4").absolutePath,
                totalBytes = null,
                state = DownloadState.PAUSED,
            ),
        )
        manager.restore()

        manager.resumeDownload(1)
        assertTrue(awaitUntil { downloader.calls.size == 1 })

        val resumed = manager.downloads.value.first { it.id == 1L }
        val other = manager.downloads.value.first { it.id == 2L }
        assertNotNull(resumed.filePath)
        assertNotEquals("ensureFileFor must not collide with paused task's filePath", other.filePath, resumed.filePath)
        assertEquals(File(saveDir, "Movie (2).mp4").absolutePath, resumed.filePath)
    }

    @Test
    fun `resuming an engine task with null filePath avoids path claimed by another task in downloads`() = runBlocking {
        // Task 1 is a two-track engine task that failed with filePath = null.
        rawDao.insert(
            DownloadEntity(
                id = 1,
                url = "https://cdn.example/v1",
                pageUrl = null,
                audioUrl = "https://cdn.example/a1",
                fileName = "Trailer.mp4",
                mimeType = "video/mp4",
                filePath = null,
                totalBytes = null,
                state = DownloadState.FAILED,
                errorMessage = "STORAGE_FULL",
            ),
        )
        // Task 2 claims Trailer.mp4 in _downloads, with no file on disk yet.
        rawDao.insert(
            DownloadEntity(
                id = 2,
                url = "https://cdn.example/v2",
                pageUrl = null,
                fileName = "Trailer.mp4",
                mimeType = "video/mp4",
                filePath = File(saveDir, "Trailer.mp4").absolutePath,
                totalBytes = null,
                state = DownloadState.PAUSED,
            ),
        )
        manager.restore()

        manager.resumeDownload(1)
        assertTrue(awaitUntil { downloader.calls.size == 1 })

        val resumed = manager.downloads.value.first { it.id == 1L }
        val other = manager.downloads.value.first { it.id == 2L }
        assertNotNull(resumed.filePath)
        assertNotEquals("takeForResume ensureFileFor must not collide with paused task", other.filePath, resumed.filePath)
        assertEquals(File(saveDir, "Trailer (2).mp4").absolutePath, resumed.filePath)
    }

    // ---- 6. Server rename via renameToServerName ---- //

    @Test
    fun `renameToServerName avoids overwriting a path claimed by another paused task`() = runBlocking {
        // Task 1 is paused and claims Report.mp4 in _downloads (no file on disk yet).
        rawDao.insert(
            DownloadEntity(
                id = 1,
                url = "https://cdn.example/existing",
                pageUrl = null,
                fileName = "Report.mp4",
                mimeType = "video/mp4",
                filePath = File(saveDir, "Report.mp4").absolutePath,
                totalBytes = null,
                state = DownloadState.PAUSED,
            ),
        )
        manager.restore()

        // Start an untitled HTTP download whose server suggests Content-Disposition filename "Report.mp4".
        val media = DetectedMedia(
            url = "https://cdn.example/download?id=99",
            mimeType = "video/mp4",
            title = null,
            pageUrl = "https://example.com/dl",
            source = DetectionSource.NETWORK,
        )
        manager.startDownload(media)
        assertTrue(awaitUntil { downloader.calls.size == 1 })

        val call = downloader.calls.single()
        call.onMeta?.invoke("Report.mp4")
        call.saveFile.writeBytes("finished-bytes".toByteArray())
        call.onComplete(Result.success(call.saveFile))

        assertTrue(awaitUntil { manager.downloads.value.first { it.id == call.taskId }.state == DownloadState.COMPLETED })
        val completed = manager.downloads.value.first { it.id == call.taskId }
        val paused = manager.downloads.value.first { it.id == 1L }
        assertNotEquals("renameToServerName must not steal another task's filePath", paused.filePath, completed.filePath)
        assertEquals("Report (2).mp4", completed.fileName)
        assertTrue(File(completed.filePath!!).isFile)
    }

    // ---- 7. Orphaned work artifacts on disk ---- //

    @Test
    fun `existing work artifacts on disk prevent new downloads from reusing that candidate path`() = runBlocking {
        manager.restore()
        val artifacts = listOf(
            "a.mp4.video",
            "b.mp4.audio",
            "c.mp4.part",
            "d.mp4.joining",
            "e.mp4.saving",
            "f.zip.zipping",
            "g.zip.items",
            "h.mp4.pieces",
            "i.mp4.video.pieces",
        )
        val requests = listOf(
            "a.mp4", "b.mp4", "c.mp4", "d.mp4", "e.mp4", "f.zip", "g.zip", "h.mp4", "i.mp4",
        )

        artifacts.forEach { name ->
            val f = File(saveDir, name)
            if (name.endsWith(".items")) {
                f.mkdirs()
            } else {
                f.writeBytes(ByteArray(4))
            }
        }

        requests.forEachIndexed { idx, fileName ->
            manager.startDownload(
                DownloadRequest(
                    url = "https://cdn.example/$idx",
                    fileName = fileName,
                    mimeType = "video/mp4",
                    title = "Item $idx",
                ),
            )
        }

        assertTrue(awaitUntil { manager.downloads.value.size == requests.size })
        val assignedNames = manager.downloads.value.map { it.fileName }.toSet()
        requests.forEach { baseName ->
            val dot = baseName.lastIndexOf('.')
            val expected = "${baseName.substring(0, dot)} (2)${baseName.substring(dot)}"
            assertTrue("expected $expected to be assigned instead of $baseName, got $assignedNames", expected in assignedNames)
        }
    }

    // ---- 8. Storage pre-flight failure releases reservation ---- //

    @Test
    fun `storage pre-flight failure releases reserved path so later downloads reuse the base name`() = runBlocking {
        manager.restore()
        freeSpace = 1024L // Below MIN_FREE_BYTES_TO_START

        manager.startDownload(
            DownloadRequest(
                url = "https://cdn.example/big.mp4",
                fileName = "BigVideo.mp4",
                mimeType = "video/mp4",
                title = "BigVideo",
            ),
        )
        assertTrue(awaitUntil { manager.downloads.value.size == 1 && manager.downloads.value.single().state == DownloadState.FAILED })
        assertEquals(DownloadError.StorageFull, manager.downloads.value.single().error)

        // Free space is now available; starting the same download again should reuse BigVideo.mp4.
        freeSpace = Long.MAX_VALUE
        manager.startDownload(
            DownloadRequest(
                url = "https://cdn.example/big2.mp4",
                fileName = "BigVideo.mp4",
                mimeType = "video/mp4",
                title = "BigVideo",
            ),
        )
        assertTrue(awaitUntil { manager.downloads.value.size == 2 })
        val second = manager.downloads.value.first { it.state == DownloadState.DOWNLOADING }
        assertEquals("BigVideo.mp4", second.fileName)
    }

    @Test
    fun `a download started the moment one that does not fit shows gets the plain name`() = runBlocking {
        manager.restore()
        freeSpace = 1024L // Below MIN_FREE_BYTES_TO_START

        val next = startTheMoment({ it.state == DownloadState.FAILED }, videoRequest("BigVideo")) {
            manager.startDownload(videoRequest("BigVideo"))
        }

        assertEquals("BigVideo.mp4", next.fileName)
    }

    // ---- Helpers & Fakes ---- //

    private fun videoRequest(title: String) = DownloadRequest(
        url = "https://cdn.example/$title.mp4",
        fileName = "$title.mp4",
        mimeType = "video/mp4",
        title = title,
    )

    /**
     * Runs [action] once, on the very thread that publishes a download for which [condition] holds, and so before that
     * thread does anything more: whatever the manager leaves until after it publishes has not happened yet.
     */
    private fun CoroutineScope.atTheMoment(condition: (DownloadTask) -> Boolean, action: () -> Unit): Job =
        launch(Dispatchers.Unconfined) {
            manager.downloads.first { it.any(condition) }
            action()
        }

    /** Does [trigger], starts [request] [atTheMoment] [condition] holds, and returns the download that made. */
    private suspend fun CoroutineScope.startTheMoment(
        condition: (DownloadTask) -> Boolean,
        request: DownloadRequest,
        trigger: () -> Unit,
    ): DownloadTask {
        var before = emptySet<Long>()
        fun started() = manager.downloads.value.firstOrNull { it.id !in before }
        val watching = atTheMoment(condition) {
            before = manager.downloads.value.map { it.id }.toSet()
            freeSpace = Long.MAX_VALUE
            manager.startDownload(request)
            waitFor { started() != null }
        }
        trigger()
        withTimeout(10_000) { watching.join() }
        return checkNotNull(started()) { "the download was never listed" }
    }

    /** [awaitUntil] for a thread that must not move on meanwhile. */
    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(5)
    }

    private suspend fun insertCompletedStream(id: Long, fileName: String) {
        rawDao.insert(
            DownloadEntity(
                id = id,
                url = "https://cdn.example/stream/$id/master.m3u8",
                pageUrl = null,
                fileName = fileName,
                mimeType = "application/vnd.apple.mpegurl",
                filePath = null,
                totalBytes = null,
                state = DownloadState.DOWNLOADING,
                title = fileName.substringBeforeLast('.'),
            ),
        )
    }

    private suspend fun awaitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            delay(15)
        }
        return condition()
    }

    private class GatedInsertDao(private val delegate: DownloadDao) : DownloadDao by delegate {
        @Volatile
        private var gate: CompletableDeferred<Unit>? = null
        @Volatile
        var allArrived: CountDownLatch = CountDownLatch(0)
            private set

        fun holdInserts(expectedCount: Int) {
            allArrived = CountDownLatch(expectedCount)
            gate = CompletableDeferred()
        }

        @Volatile
        private var updateGate: CompletableDeferred<Unit>? = null

        fun holdUpdates() {
            updateGate = CompletableDeferred()
        }

        fun releaseAll() {
            gate?.complete(Unit)
            gate = null
            updateGate?.complete(Unit)
            updateGate = null
        }

        override suspend fun update(task: DownloadEntity) {
            updateGate?.await()
            delegate.update(task)
        }

        override suspend fun insert(task: DownloadEntity) {
            val g = gate
            if (g != null) {
                allArrived.countDown()
                g.await()
            }
            delegate.insert(task)
        }
    }

    private data class StartCall(
        val taskId: Long,
        val url: String,
        val saveFile: File,
        val onMeta: ((String?) -> Unit)?,
        val onComplete: (Result<File>) -> Unit,
    )

    private class RecordingDownloader : MediaDownloader {
        val calls = CopyOnWriteArrayList<StartCall>()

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
            calls += StartCall(taskId, url, saveFile, onMeta, onComplete)
        }

        override fun cancel(taskId: Long) {}
    }

    private class RecordingMerger : MediaMerger {
        override fun merge(picture: File, sound: File, output: File, container: JoinContainer) {
            output.writeBytes(picture.readBytes() + sound.readBytes())
        }
    }

    private class RecordingArchiveLister : ArchiveLister {
        @Volatile
        var gate: CompletableDeferred<Unit>? = null
        @Volatile
        var onListEntered: (() -> Unit)? = null
        @Volatile
        var swallowCancellation: Boolean = false
        @Volatile
        var failOnCancel: Exception? = null
        val callCount = AtomicInteger(0)

        fun releaseAll() {
            gate?.complete(Unit)
            gate = null
        }

        override suspend fun list(
            source: String,
            list: File,
            stop: File,
            onFound: (Int) -> Unit,
        ) {
            val attempt = callCount.incrementAndGet()
            onListEntered?.invoke()
            try {
                gate?.await()
            } catch (e: CancellationException) {
                if (attempt == 1) {
                    failOnCancel?.let { throw it }
                    if (swallowCancellation) return
                }
                throw e
            }
        }
    }

    private class RecordingExporter : StreamExporter {
        @Volatile
        var gate: CompletableDeferred<Unit>? = null
        @Volatile
        var failWith: Exception? = null
        @Volatile
        var result: StreamExport = StreamExport(hasVideo = true, reencoded = false)
        @Volatile
        var onExportEntered: (() -> Unit)? = null
        private val exportCount = AtomicInteger(0)

        fun releaseAll() {
            gate?.complete(Unit)
            gate = null
        }

        override fun cachedBytes(taskId: Long): Long = 1024L

        override suspend fun export(taskId: Long, output: File, onProgress: (Float) -> Unit): StreamExport {
            exportCount.incrementAndGet()
            output.writeBytes(ByteArray(128))
            onExportEntered?.invoke()
            gate?.await()
            failWith?.let { throw it }
            onProgress(1f)
            return result
        }

        val removed = CopyOnWriteArrayList<Long>()

        override fun removeCached(taskId: Long) {
            removed += taskId
        }
    }
}
