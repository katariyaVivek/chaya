package com.chaya.app.download

import android.app.Application
import android.content.Context
import androidx.room.Room
import app.cash.turbine.test
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.DownloadDao
import com.chaya.app.database.DownloadEntity
import com.chaya.app.download.DownloadError
import com.chaya.app.download.DownloadError.HttpStatus
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Drives [DownloadManager]'s whole HTTP state machine against a real
 * in-memory Room database, with a fake [MediaDownloader] capturing every
 * start/cancel so each transition's downloader invocation (taskId, resume
 * offset, save file) is asserted alongside the state flip.
 */
@RunWith(RobolectricTestRunner::class)
// Not Chaya's own application: its start-up runs a second DownloadManager, which tidies the same folder
@Config(sdk = [35], application = Application::class)
class DownloadManagerTest {

    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private lateinit var dao: DownloadDao
    private lateinit var downloader: FakeDownloader
    private lateinit var manager: DownloadManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.downloadDao()
        downloader = FakeDownloader()
        manager = DownloadManager(context, dao, downloader)
    }

    /** Managers built inside individual tests; drained with [manager] before the database closes. */
    private val extraManagers = mutableListOf<DownloadManager>()

    @After
    fun tearDown() {
        runBlocking { (extraManagers + manager).forEach { it.drainBackgroundWork() } }
        db.close()
    }

    // ---- startDownload ---- //

    @Test
    fun `downloads started together all stay in the list`() = runBlocking {
        // A post's pictures start at once, each on its own background thread.
        manager.restore()
        val count = 64

        repeat(count) { n ->
            manager.startDownload(
                DownloadRequest(
                    url = "https://cdn.example/$n.jpg", fileName = "Post ($n of $count).jpg",
                    mimeType = "image/jpeg", title = "Post ($n of $count)",
                ),
            )
        }

        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (synchronized(downloader.starts) { downloader.starts.size } < count && System.currentTimeMillis() < deadline) {
            delay(20)
        }
        assertEquals("every download reached the downloader", count, synchronized(downloader.starts) { downloader.starts.size })
        val listed = manager.downloads.value
        assertEquals("none went missing from the list", count, listed.size)
        assertEquals(count, listed.map { it.id }.distinct().size)
        assertEquals(count, dao.getAllOnce().size)
    }

    @Test
    fun `startDownload inserts a DOWNLOADING task and starts the downloader with matching identity`() =
        runBlocking {
            manager.restore()
            manager.downloads.test {
                assertEquals(emptyList<DownloadTask>(), awaitItem())
                manager.startDownload(media())
                val task = awaitItem().single()
                assertEquals(DownloadState.DOWNLOADING, task.state)
                assertEquals(media().url, task.url)

                // startHttp appends the task before invoking the downloader,
                // so wait for the capture rather than assuming it already ran.
                assertTrue(awaitUntil { downloader.starts.size == 1 })
                val call = downloader.starts.single()
                assertEquals(task.id, call.taskId)
                assertEquals(task.url, call.url)
                assertEquals(task.filePath, call.saveFile.absolutePath)
                assertEquals(0L, call.fromBytes)
                assertEquals(media().pageUrl, call.referer)
            }
            assertEquals(DownloadState.DOWNLOADING, awaitDbState(1, DownloadState.DOWNLOADING).state)
        }

    @Test
    fun `media found inside a frame from another server is fetched with the player's page as referrer`() =
        runBlocking {
            manager.restore()
            val framed = media().copy(refererUrl = "https://player.example/e/1")

            manager.startDownload(framed)

            assertTrue(awaitUntil { downloader.starts.size == 1 })
            assertEquals("https://player.example/e/1", downloader.starts.single().referer)
            // Kept as the task's page, so a resume after the app was closed asks the same way.
            assertEquals("https://player.example/e/1", manager.downloads.value.single().pageUrl)
        }

    // ---- pauseDownload ---- //

    @Test
    fun `pauseDownload on a DOWNLOADING task pauses, cancels the transfer, and keeps partial bytes`() =
        runBlocking {
            manager.restore()
            manager.startDownload(media())
            val started = awaitTaskState(1, DownloadState.DOWNLOADING)
            File(started.filePath!!).writeText("partial-bytes")

            manager.pauseDownload(1)

            assertEquals(DownloadState.PAUSED, awaitTaskState(1, DownloadState.PAUSED).state)
            manager.drainBackgroundWork()
            val paused = awaitTaskState(1, DownloadState.PAUSED)
            assertEquals(13L, paused.downloadedBytes)
            assertEquals(listOf(1L), downloader.cancelled)
        }

    @Test
    fun `pauseDownload on a task that is not DOWNLOADING is a no-op`() = runBlocking {
        manager.restore()
        manager.startDownload(media())
        awaitTaskState(1, DownloadState.DOWNLOADING)

        manager.pauseDownload(1)
        assertEquals(DownloadState.PAUSED, awaitTaskState(1, DownloadState.PAUSED).state)

        manager.pauseDownload(1)

        assertEquals(DownloadState.PAUSED, awaitTaskState(1, DownloadState.PAUSED).state)
        assertTrue("initial start never recorded", awaitUntil { downloader.starts.size == 1 })
        assertEquals(1, downloader.cancelled.size)
    }

    // ---- storage pre-flight (Phase 3.2) ---- //

    @Test
    fun `startDownload fails fast with StorageFull when disk is full`() = runBlocking {
        // New instance each test already gives a fresh FakeDownloader and a
        // fresh in-memory DB, so id 1 is free and starts is empty.
        val fullManager = DownloadManager(context, dao, downloader, freeBytes = { 0L })
            .also { extraManagers += it }
        fullManager.restore()
        fullManager.startDownload(media())

        val task = awaitManagerTaskState(fullManager, 1, DownloadState.FAILED)
        assertEquals(DownloadError.StorageFull, task.error)
        assertTrue("downloader must never start", downloader.starts.isEmpty())
    }

    @Test
    fun `resumeDownload fails fast with StorageFull when disk filled while paused`() = runBlocking {
        manager.restore()
        manager.startDownload(media())
        awaitTaskState(1, DownloadState.DOWNLOADING)
        awaitStart(1)
        manager.pauseDownload(1)
        awaitTaskState(1, DownloadState.PAUSED)
        val startsBefore = downloader.starts.size

        // Disk filled while paused: rebuild the manager with a full disk over
        // the same DAO rows (production: same process, StatFs now reports low).
        val fullManager = DownloadManager(context, dao, downloader, freeBytes = { 0L })
            .also { extraManagers += it }
        fullManager.restore()
        fullManager.resumeDownload(1)

        val task = awaitManagerTaskState(fullManager, 1, DownloadState.FAILED)
        assertEquals(DownloadError.StorageFull, task.error)
        assertTrue("StorageFull must offer Try again", task.canTryAgain)
        assertEquals("resume must not re-invoke the downloader", startsBefore, downloader.starts.size)
    }

    @Test
    fun `resumeDownload retries a StorageFull failure from partial bytes once space is free`() = runBlocking {
        manager.restore()
        manager.startDownload(media())
        val started = awaitTaskState(1, DownloadState.DOWNLOADING)
        awaitStart(1)
        File(started.filePath!!).writeText("partial")
        manager.pauseDownload(1)
        awaitTaskState(1, DownloadState.PAUSED)

        // First retry while disk is still full: fails cleanly with StorageFull, keeping the partial file.
        val fullManager = DownloadManager(context, dao, downloader, freeBytes = { 0L })
            .also { extraManagers += it }
        fullManager.restore()
        fullManager.resumeDownload(1)

        val failed = awaitManagerTaskState(fullManager, 1, DownloadState.FAILED)
        assertEquals(DownloadError.StorageFull, failed.error)
        assertTrue("StorageFull must stay retryable", failed.canTryAgain)
        assertEquals("partial", File(started.filePath).readText())

        // User frees space and taps Try again: resumes from the partial file offset.
        val recoveredManager = DownloadManager(context, dao, downloader, freeBytes = { Long.MAX_VALUE })
            .also { extraManagers += it }
        recoveredManager.restore()
        val startsBefore = downloader.starts.size
        recoveredManager.resumeDownload(1)

        awaitManagerTaskState(recoveredManager, 1, DownloadState.DOWNLOADING)
        assertTrue("resumed start never recorded", awaitUntil { downloader.starts.size == startsBefore + 1 })
        assertEquals(7L, downloader.starts.last().fromBytes)
    }

    @Test
    fun `resumeDownload fails fast with StorageFull for streams when disk is full`() = runBlocking {
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = 1,
                    url = "https://cdn.example/show/master.m3u8",
                    pageUrl = "https://cdn.example/show",
                    fileName = "Show.mp4",
                    mimeType = "application/x-mpegURL",
                    state = DownloadState.PAUSED,
                ),
            ),
        )
        val fullManager = DownloadManager(context, dao, downloader, freeBytes = { 0L })
            .also { extraManagers += it }
        fullManager.restore()

        fullManager.resumeDownload(1)

        val failed = awaitManagerTaskState(fullManager, 1, DownloadState.FAILED)
        assertEquals(DownloadError.StorageFull, failed.error)
        assertTrue("StorageFull on stream must offer Try again", failed.canTryAgain)
    }

    /** Polls another manager instance's flow until [id] reaches [state]. */
    private suspend fun awaitManagerTaskState(
        other: DownloadManager,
        id: Long,
        state: DownloadState,
    ): DownloadTask {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            other.downloads.value.firstOrNull { it.id == id }
                ?.takeIf { it.state == state }
                ?.let { return it }
            delay(20)
        }
        throw AssertionError("task $id never reached $state; downloads=${other.downloads.value}")
    }

    // ---- resumeDownload ---- //

    @Test
    fun `resumeDownload on a PAUSED task re-invokes the downloader from the partial offset`() =
        runBlocking {
            manager.restore()
            manager.startDownload(media())
            val started = awaitTaskState(1, DownloadState.DOWNLOADING)
            // Wait for the fake to record the start before writing the
            // partial: startHttp launches the downloader asynchronously, so
            // pausing immediately can win the race and record fromBytes = 0.
            awaitStart(1)
            File(started.filePath!!).writeText("partial")
            manager.pauseDownload(1)
            awaitTaskState(1, DownloadState.PAUSED)

            manager.resumeDownload(1)

            assertTrue("resume never re-invoked the downloader", awaitUntil { downloader.starts.size == 2 })
            assertEquals(1L, downloader.starts.last().taskId)
            assertEquals(7L, downloader.starts.last().fromBytes)
            assertEquals(
                "resume must reuse the original partial file",
                File(started.filePath),
                downloader.starts.last().saveFile
            )
            assertEquals(DownloadState.DOWNLOADING, awaitTaskState(1, DownloadState.DOWNLOADING).state)
        }

    @Test
    fun `resumeDownload on a FAILED task retries with the same partial file`() = runBlocking {
        manager.restore()
        manager.startDownload(media())
        awaitTaskState(1, DownloadState.DOWNLOADING)
        val file = File(manager.downloads.value.single().filePath!!).apply { writeText("partial") }
        awaitStart(1)
        downloader.completeLastWithFailure(1, IOException("HTTP 500: boom"))
        assertEquals(DownloadState.FAILED, awaitTaskState(1, DownloadState.FAILED).state)
        assertEquals(HttpStatus(500), awaitTaskState(1, DownloadState.FAILED).error)
        assertEquals("HTTP", awaitDbState(1, DownloadState.FAILED).errorKind)
        assertEquals(500, awaitDbState(1, DownloadState.FAILED).errorCode)

        manager.resumeDownload(1)

        assertEquals(DownloadState.DOWNLOADING, awaitTaskState(1, DownloadState.DOWNLOADING).state)
        assertTrue("retry never re-invoked the downloader", awaitUntil { downloader.starts.size == 2 })
        assertEquals("retry must keep writing the same partial file", file, downloader.starts.last().saveFile)
    }

    @Test
    fun `resumeDownload on a COMPLETED task is a no-op`() = runBlocking {
        manager.restore()
        manager.startDownload(media())
        awaitTaskState(1, DownloadState.DOWNLOADING)
        awaitStart(1)
        downloader.completeLast(1)
        awaitTaskState(1, DownloadState.COMPLETED)

        manager.resumeDownload(1)
        manager.drainBackgroundWork()

        assertEquals(DownloadState.COMPLETED, awaitTaskState(1, DownloadState.COMPLETED).state)
        assertEquals("no-op resume must not re-start the downloader", 1, downloader.starts.size)
    }

    // ---- cancelDownload ---- //

    @Test
    fun `cancelDownload on a DOWNLOADING task marks CANCELLED and cancels the transfer`() =
        runBlocking {
            manager.restore()
            manager.startDownload(media())
            awaitTaskState(1, DownloadState.DOWNLOADING)

            manager.cancelDownload(1)

            assertEquals(DownloadState.CANCELLED, awaitTaskState(1, DownloadState.CANCELLED).state)
            assertEquals(listOf(1L), downloader.cancelled)
            assertEquals(DownloadState.CANCELLED, awaitDbState(1, DownloadState.CANCELLED).state)
        }

    // ---- deleteTask ---- //

    @Test
    fun `deleteTask removes the flow entry, the Room row, and the on-disk file`() = runBlocking {
        manager.restore()
        manager.startDownload(media())
        val task = awaitTaskState(1, DownloadState.DOWNLOADING)
        val file = File(task.filePath!!).apply { writeText("partial") }

        manager.deleteTask(1)

        assertTrue(awaitRowGone(1))
        assertTrue(awaitUntil { manager.downloads.value.isEmpty() })
        assertTrue("partial file must be deleted with the task", !file.exists())
    }

    // ---- restore / id continuity ---- //

    @Test
    fun `restore flips persisted DOWNLOADING and QUEUED rows to PAUSED and keeps idCounter past max id`() =
        runBlocking {
            dao.insert(entity(5, DownloadState.DOWNLOADING))
            dao.insert(entity(6, DownloadState.QUEUED))
            dao.insert(entity(7, DownloadState.COMPLETED))

            manager.restore()

            val tasks = manager.downloads.value.associateBy { it.id }
            assertEquals(DownloadState.PAUSED, tasks.getValue(5L).state)
            assertEquals(DownloadState.PAUSED, tasks.getValue(6L).state)
            assertEquals(DownloadState.COMPLETED, tasks.getValue(7L).state)
            assertEquals(DownloadState.PAUSED, dao.getById(5L)!!.state)

            manager.startDownload(media())
            assertEquals(
                "new ids must continue past the restored max id",
                8L,
                awaitTaskState(8, DownloadState.DOWNLOADING).id
            )
        }

    // ---- unknown ids ---- //

    @Test
    fun `operations on unknown task ids are safe no-ops`() = runBlocking {
        manager.restore()

        manager.pauseDownload(99)
        manager.resumeDownload(99)
        manager.cancelDownload(99)
        // deleteTask defensively cancels even ids it cannot find — harmless,
        // but it must not mint a start or leave flow/DB state behind.
        manager.deleteTask(99)
        manager.drainBackgroundWork()

        assertTrue(manager.downloads.value.isEmpty())
        assertEquals(listOf(99L), downloader.cancelled)
        assertEquals(0, downloader.starts.size)
        assertNull(dao.getById(99))
    }

    // ---- fixtures ---- //

    // ---- a name the server suggests ---- //

    @Test
    fun `a name the server suggests is taken once the file is whole, and the download keeps its bytes`() = runBlocking {
        // The server's name moved the download's record to a file that never existed, while the bytes went on
        // arriving under the first name: "Saved", yet it would not play, share or reach the gallery.
        manager.restore()
        manager.startDownload(media())
        assertTrue(awaitUntil { downloader.starts.size == 1 })
        val call = downloader.starts.single()

        call.onMeta?.invoke("Holiday clip.mp4") // as the answer arrives, before the first byte is written
        call.saveFile.writeText("the video's bytes") // where the downloader writes
        downloader.completeLast(call.taskId)

        assertTrue(awaitUntil { manager.downloads.value.single().state == DownloadState.COMPLETED })
        val task = manager.downloads.value.single()
        assertEquals("Holiday clip.mp4", task.fileName)
        assertEquals("the video's bytes", File(task.filePath!!).readText())
        assertEquals(task.filePath, awaitDbState(task.id, DownloadState.COMPLETED).filePath)
        assertTrue(File(task.filePath).delete())
    }

    @Test
    fun `a download with a title of its own keeps its name, not the server's hash`() = runBlocking {
        manager.restore()
        manager.startDownload(media().copy(title = "Episode 4", suggestedName = "Episode 4"))
        assertTrue(awaitUntil { downloader.starts.size == 1 })
        val call = downloader.starts.single()

        call.onMeta?.invoke("6cf38ed091e3ffa8f52a0d36084ad92.mp4")
        call.saveFile.writeText("bytes")
        downloader.completeLast(call.taskId)

        assertTrue(awaitUntil { manager.downloads.value.single().state == DownloadState.COMPLETED })
        val task = manager.downloads.value.single()
        assertEquals("Episode 4.mp4", task.fileName)
        assertEquals("bytes", File(task.filePath!!).readText())
        assertTrue(File(task.filePath).delete())
    }

    @Test
    fun `a download that lost its file that way finds it again when the app starts`() = runBlocking {
        val folder = File(context.filesDir, "downloads").apply { mkdirs() }
        val recorded = File(folder, "Server name.mp4").apply { delete() }
        val loose = File(folder, "clip.mp4").apply { writeText("0123456789") }
        val other = File(folder, "something else.mp4").apply { writeText("a different size") }
        dao.insert(
            entity(7, DownloadState.COMPLETED).copy(
                fileName = recorded.name, filePath = recorded.absolutePath, downloadedBytes = 10, totalBytes = 10,
            ),
        )

        manager.restore()

        assertTrue("the loose file was not moved back", awaitUntil { recorded.isFile })
        assertEquals("0123456789", recorded.readText())
        assertTrue(!loose.exists())
        assertTrue("a file of another size is left alone", other.isFile)
        listOf(recorded, other).forEach { it.delete() }
    }

    private fun media(
        url: String = "https://cdn.example.com/video/clip.mp4",
        mimeType: String? = "video/mp4"
    ) = DetectedMedia(
        url = url,
        pageUrl = "https://cdn.example.com/page",
        mimeType = mimeType,
        source = DetectionSource.NETWORK
    )

    private fun entity(id: Long, state: DownloadState) = DownloadEntity(
        id = id,
        url = "https://cdn.example.com/file-$id.mp4",
        pageUrl = null,
        fileName = "file-$id.mp4",
        mimeType = "video/mp4",
        filePath = null,
        exportedUri = null,
        errorMessage = null,
        errorKind = null,
        errorCode = null,
        downloadedBytes = 0,
        totalBytes = null,
        state = state,
        createdAt = 0,
        updatedAt = 0
    )

    /** Polls until [predicate] holds, so scope-launched transitions can settle. */
    private suspend fun awaitUntil(timeoutMs: Long = TIMEOUT_MS, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            delay(20)
        }
        return predicate()
    }

    /** Polls the manager flow until [id] reaches [state], then returns it. */
    private suspend fun awaitTaskState(
        id: Long,
        state: DownloadState,
        target: DownloadManager = manager,
    ): DownloadTask {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            target.downloads.value.firstOrNull { it.id == id }
                ?.takeIf { it.state == state }
                ?.let { return it }
            delay(20)
        }
        throw AssertionError("task $id never reached $state; downloads=${target.downloads.value}")
    }

    /** Polls the Room row until [id] reaches [state], then returns it. */
    private suspend fun awaitDbState(id: Long, state: DownloadState): DownloadEntity {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        var last: DownloadEntity? = null
        while (System.currentTimeMillis() < deadline) {
            last = dao.getById(id)
            if (last?.state == state) return last
            delay(20)
        }
        throw AssertionError("Room row $id never reached $state; last=$last")
    }

    /** Polls until the Room row for [id] is gone entirely. */
    private suspend fun awaitRowGone(id: Long): Boolean {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (dao.getById(id) == null) return true
            delay(20)
        }
        return false
    }

    /**
     * Waits for the fake to record the start for [taskId] before driving its
     * callback: startHttp makes the task visible in the flow and persists the
     * row before invoking the downloader, so a callback fired immediately
     * after observing the task would silently miss its target.
     */
    private suspend fun awaitStart(taskId: Long): FakeDownloader.Start {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            downloader.starts.lastOrNull { it.taskId == taskId }?.let { return it }
            delay(20)
        }
        throw AssertionError("downloader never recorded a start for task $taskId; starts=${downloader.starts}")
    }

    @Test
    fun `restored says when the stored downloads are loaded, not before`() = runBlocking {
        val fresh = DownloadManager(context, dao, downloader).also { extraManagers += it }
        assertFalse(fresh.restored.value)
        fresh.restore()
        assertTrue(fresh.restored.value)
    }

    // ---- live transfer speed ---- //

    @Test
    fun `progress samples compute smoothed EMA speed after the 300 ms minimum window`() = runBlocking {
        var now = 1_000L
        val clocked = DownloadManager(context, dao, downloader, nowMillis = { now }).also { extraManagers += it }
        clocked.restore()

        clocked.startDownload(media())
        val call = awaitStart(1L)

        // First progress callback establishes baseline with 0 B/s.
        call.onProgress(100_000L, 10_000_000L)
        assertEquals(0L, clocked.downloads.value.single().bytesPerSecond)

        // Sub-300 ms callback holds the baseline and keeps speed at 0 B/s.
        now += 200L
        call.onProgress(300_000L, 10_000_000L)
        assertEquals(0L, clocked.downloads.value.single().bytesPerSecond)

        // Crossing >= 300 ms computes initial speed: (500_000 - 100_000) / 0.4 s = 1_000_000 B/s.
        now += 200L
        call.onProgress(500_000L, 10_000_000L)
        assertEquals(1_000_000L, clocked.downloads.value.single().bytesPerSecond)

        // Another sub-300 ms callback preserves previous smoothed speed without spiking.
        now += 100L
        call.onProgress(700_000L, 10_000_000L)
        assertEquals(1_000_000L, clocked.downloads.value.single().bytesPerSecond)

        // Full 1 s since last anchor (t=1400 -> t=2400): delta = 2_000_000 B -> instant = 2_000_000 B/s.
        // EMA with alpha=0.3: 0.3 * 2_000_000 + 0.7 * 1_000_000 = 1_300_000 B/s.
        now += 900L
        call.onProgress(2_500_000L, 10_000_000L)
        assertEquals(1_300_000L, clocked.downloads.value.single().bytesPerSecond)
    }

    @Test
    fun `a transfer that stops getting bytes stops showing its last speed`() = runBlocking {
        val now = AtomicLong(1_000L)
        val clockReads = AtomicInteger(0)
        val clocked = DownloadManager(
            context,
            dao,
            downloader,
            nowMillis = {
                clockReads.incrementAndGet()
                now.get()
            },
        ).also { extraManagers += it }
        clocked.restore()

        clocked.startDownload(media())
        val call = awaitStart(1L)
        call.onProgress(0L, 10_000_000L)
        now.addAndGet(500L)
        call.onProgress(1_000_000L, 10_000_000L)
        assertEquals(2_000_000L, clocked.downloads.value.single().bytesPerSecond)

        // Not yet a stall: wait for at least two stall-watch ticks at the new timestamp and confirm the speed stands.
        now.addAndGet(2_000L)
        val readsBefore = clockReads.get()
        assertTrue(awaitUntil { clockReads.get() >= readsBefore + 2 })
        assertEquals(2_000_000L, clocked.downloads.value.single().bytesPerSecond)

        // Three seconds with no bytes: no speed, so no time left either
        now.addAndGet(1_000L)
        assertTrue(awaitUntil { clocked.downloads.value.single().bytesPerSecond == 0L })
        assertEquals(DownloadState.DOWNLOADING, clocked.downloads.value.single().state)

        // Bytes again: a speed again, from the stalled stretch's average rather than the old figure
        now.addAndGet(1_000L)
        call.onProgress(5_000_000L, 10_000_000L)
        assertEquals(1_000_000L, clocked.downloads.value.single().bytesPerSecond)
    }

    @Test
    fun `resuming a paused download resets the speed baseline and clears speed while paused`() = runBlocking {
        var now = 1_000L
        val clocked = DownloadManager(context, dao, downloader, nowMillis = { now }).also { extraManagers += it }
        clocked.restore()

        clocked.startDownload(media())
        val first = awaitStart(1L)
        first.saveFile.writeBytes(ByteArray(1_000_000))
        first.onProgress(0L, 10_000_000L)
        now += 500L
        first.onProgress(1_000_000L, 10_000_000L)
        assertEquals(2_000_000L, clocked.downloads.value.single().bytesPerSecond)

        // Pausing clears bytesPerSecond immediately.
        clocked.pauseDownload(1L)
        assertEquals(DownloadState.PAUSED, clocked.downloads.value.single().state)
        assertEquals(0L, clocked.downloads.value.single().bytesPerSecond)

        // Resuming starts a fresh baseline so already-downloaded bytes never cause a spike.
        now += 100L
        clocked.resumeDownload(1L)
        assertTrue(awaitUntil { synchronized(downloader.starts) { downloader.starts.size } == 2 })
        val resumed = synchronized(downloader.starts) { downloader.starts.last() }

        now += 400L
        resumed.onProgress(1_000_000L, 10_000_000L)
        assertEquals(0L, clocked.downloads.value.single().bytesPerSecond)

        now += 500L
        resumed.onProgress(1_500_000L, 10_000_000L)
        assertEquals(1_000_000L, clocked.downloads.value.single().bytesPerSecond)
    }

    @Test
    fun `a 200 restart dropping downloadedBytes resets the speed baseline to zero`() = runBlocking {
        var now = 1_000L
        val clocked = DownloadManager(context, dao, downloader, nowMillis = { now }).also { extraManagers += it }
        clocked.restore()

        clocked.startDownload(media())
        val call = awaitStart(1L)

        call.onProgress(1_000_000L, 10_000_000L)
        now += 500L
        call.onProgress(2_000_000L, 10_000_000L)
        assertEquals(2_000_000L, clocked.downloads.value.single().bytesPerSecond)

        // Server ignored Range and restarted from 0: speed resets to 0 instead of going negative or stale.
        now += 500L
        call.onProgress(200_000L, 10_000_000L)
        assertEquals(0L, clocked.downloads.value.single().bytesPerSecond)

        now += 500L
        call.onProgress(700_000L, 10_000_000L)
        assertEquals(1_000_000L, clocked.downloads.value.single().bytesPerSecond)
    }

    @Test
    fun `terminal states clear bytesPerSecond and unknown-size transfers still track speed`() = runBlocking {
        var now = 1_000L
        val clocked = DownloadManager(context, dao, downloader, nowMillis = { now }).also { extraManagers += it }
        clocked.restore()

        // Unknown-size transfer (totalBytes = null) still tracks speed, then clears on COMPLETED.
        clocked.startDownload(media())
        val first = awaitStart(1L)
        first.saveFile.writeBytes(ByteArray(500_000))
        first.onProgress(0L, null)
        now += 500L
        first.onProgress(500_000L, null)
        assertEquals(1_000_000L, clocked.downloads.value.single { it.id == 1L }.bytesPerSecond)

        downloader.completeLast(1L)
        val done = awaitTaskState(1L, DownloadState.COMPLETED, target = clocked)
        assertEquals(0L, done.bytesPerSecond)

        // Failed and cancelled tasks also clear bytesPerSecond.
        clocked.startDownload(media().copy(url = "https://cdn.example/fail.mp4", title = "Fail"))
        val second = awaitStart(2L)
        second.onProgress(0L, 2_000_000L)
        now += 500L
        second.onProgress(500_000L, 2_000_000L)
        assertEquals(1_000_000L, clocked.downloads.value.single { it.id == 2L }.bytesPerSecond)
        downloader.completeLastWithFailure(2L, IOException("reset"))
        val failed = awaitTaskState(2L, DownloadState.FAILED, target = clocked)
        assertEquals(0L, failed.bytesPerSecond)

        clocked.startDownload(media().copy(url = "https://cdn.example/cancel.mp4", title = "Cancel"))
        val third = awaitStart(3L)
        third.onProgress(0L, 2_000_000L)
        now += 500L
        third.onProgress(500_000L, 2_000_000L)
        assertEquals(1_000_000L, clocked.downloads.value.single { it.id == 3L }.bytesPerSecond)
        clocked.cancelDownload(3L)
        assertEquals(0L, clocked.downloads.value.single { it.id == 3L }.bytesPerSecond)
    }

    @Test
    fun `entering a non-transfer step clears bytesPerSecond`() = runBlocking {
        var now = 1_000L
        val joinEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val finishJoin = kotlinx.coroutines.CompletableDeferred<Unit>()
        val blockingMerger = object : MediaMerger {
            override fun merge(picture: File, sound: File, output: File, container: JoinContainer) {
                joinEntered.complete(Unit)
                runBlocking { finishJoin.await() }
                output.writeBytes(byteArrayOf(1, 2, 3))
            }
        }
        val clocked = DownloadManager(
            context = context,
            dao = dao,
            downloader = downloader,
            merger = blockingMerger,
            nowMillis = { now },
        ).also { extraManagers += it }
        clocked.restore()

        clocked.startDownload(
            DownloadRequest(
                url = "https://cdn.example/video.mp4",
                fileName = "Concert.mp4",
                mimeType = "video/mp4",
                title = "Concert",
                audioUrl = "https://cdn.example/audio.m4a",
            ),
        )
        val pic = awaitStart(1L)
        pic.saveFile.writeBytes(ByteArray(1_000_000))
        pic.onProgress(0L, 2_000_000L)
        now += 500L
        pic.onProgress(1_000_000L, 2_000_000L)
        assertEquals(2_000_000L, clocked.downloads.value.single().bytesPerSecond)
        downloader.completeLast(1L)

        assertTrue(awaitUntil { synchronized(downloader.starts) { downloader.starts.size } == 2 })
        val sound = synchronized(downloader.starts) { downloader.starts.last() }
        sound.saveFile.writeBytes(ByteArray(1_000_000))
        now += 500L
        sound.onProgress(1_000_000L, 2_000_000L)
        assertTrue(clocked.downloads.value.single().bytesPerSecond > 0L)
        downloader.completeLast(1L)

        joinEntered.await()
        val joining = clocked.downloads.value.single()
        assertEquals(DownloadStep.Joining, joining.step)
        assertEquals(0L, joining.bytesPerSecond)

        finishJoin.complete(Unit)
        val done = awaitTaskState(1L, DownloadState.COMPLETED, target = clocked)
        assertEquals(0L, done.bytesPerSecond)
    }

    // ---- HTTP 416 recovery & Try again (MockWebServer + Room) ---- //

    @Test
    fun `first start hitting HTTP 416 fails with retryable HttpStatus 416 and Try again recovers cleanly`() = runBlocking {
        val remote = ByteArray(1200) { ((it * 11 + 2) % 251).toByte() }
        val serveOk = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (serveOk.get() == 0) {
                    return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */0")
                }
                return MockResponse().setBody(Buffer().write(remote))
            }
        }
        server.start()
        try {
            val saveDir = File(context.cacheDir, "dm-416-first-${System.nanoTime()}").apply { mkdirs() }
            try {
                val real = DownloadManager(
                    context = context,
                    dao = dao,
                    downloader = HttpDownloader(chunkBytesFor = { null }),
                ).also { extraManagers += it }
                real.restore()
                real.startDownload(
                    media().copy(
                        url = server.url("/first-416.mp4").toString(),
                        title = "First 416",
                    ),
                )

                val failed = awaitManagerTaskState(real, 1L, DownloadState.FAILED)
                assertEquals(HttpStatus(416), failed.error)
                assertTrue("HTTP 416 failure must offer Try again", failed.canTryAgain)
                assertEquals(1, server.requestCount)

                // Now server serves the file; tapping Try again recovers cleanly from byte 0.
                serveOk.set(1)
                real.resumeDownload(1L)
                val done = awaitManagerTaskState(real, 1L, DownloadState.COMPLETED)
                assertEquals(remote.size.toLong(), done.downloadedBytes)
                assertArrayEquals(remote, File(done.filePath!!).readBytes())
                assertEquals(2, server.requestCount)
            } finally {
                saveDir.deleteRecursively()
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `resume hitting non-whole HTTP 416 auto-restarts from byte 0 for single file and pieces`() = runBlocking {
        val remote = ByteArray(3000) { ((it * 13 + 7) % 251).toByte() }
        val seenRanges = Collections.synchronizedList(mutableListOf<String>())
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                seenRanges += range.orEmpty()
                val match = range?.let { Regex("""bytes=(\d+)-(\d*)""").find(it) }
                    ?: return MockResponse().setBody(Buffer().write(remote))
                val start = match.groupValues[1].toLong()
                if (start >= remote.size) {
                    return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${remote.size}")
                }
                val end = minOf(match.groupValues[2].toLongOrNull() ?: (remote.size - 1L), remote.size - 1L)
                return MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-$end/${remote.size}")
                    .setBody(Buffer().write(remote, start.toInt(), (end - start + 1).toInt()))
            }
        }
        server.start()
        try {
            val saveDir = File(context.cacheDir, "dm-416-resume-${System.nanoTime()}").apply { mkdirs() }
            try {
                // 1) Single-file browser download paused with stale partial file larger than shrunk remote file
                val singleFile = File(saveDir, "single.mp4").apply { writeBytes(ByteArray(5000) { 1 }) }
                dao.insert(
                    DownloadEntity.fromTask(
                        DownloadTask(
                            id = 1L,
                            url = server.url("/single.mp4").toString(),
                            pageUrl = "https://example.test/page",
                            fileName = "single.mp4",
                            mimeType = "video/mp4",
                            filePath = singleFile.absolutePath,
                            downloadedBytes = 5000L,
                            state = DownloadState.PAUSED,
                        ),
                    ),
                )
                val singleManager = DownloadManager(
                    context = context,
                    dao = dao,
                    downloader = HttpDownloader(chunkBytesFor = { null }),
                ).also { extraManagers += it }
                singleManager.restore()
                singleManager.resumeDownload(1L)

                val singleDone = awaitManagerTaskState(singleManager, 1L, DownloadState.COMPLETED)
                assertEquals(remote.size.toLong(), singleDone.downloadedBytes)
                assertArrayEquals(remote, singleFile.readBytes())
                assertEquals(listOf("bytes=5000-", ""), seenRanges)

                // 2) Pieced engine download paused with stale partial file + PieceLog
                seenRanges.clear()
                val piecedFile = File(saveDir, "pieced.mp4").apply { writeBytes(ByteArray(40_000)) }
                PieceLog.load(piecedFile, 4096, 0).apply {
                    begin(40_000)
                    markDone(0)
                }
                dao.insert(
                    DownloadEntity.fromTask(
                        DownloadTask(
                            id = 2L,
                            url = server.url("/pieced.mp4").toString(),
                            pageUrl = "https://example.test/page",
                            fileName = "pieced.mp4",
                            mimeType = "video/mp4",
                            filePath = piecedFile.absolutePath,
                            downloadedBytes = 4096L,
                            state = DownloadState.PAUSED,
                            requestHeaders = mapOf("User-Agent" to "ChayaEngine/1.0"),
                        ),
                    ),
                )
                val piecedManager = DownloadManager(
                    context = context,
                    dao = dao,
                    downloader = HttpDownloader(chunkBytesFor = { 4096 }, piecesAtOnce = 3),
                ).also { extraManagers += it }
                piecedManager.restore()
                piecedManager.resumeDownload(2L)

                val piecedDone = awaitManagerTaskState(piecedManager, 2L, DownloadState.COMPLETED)
                assertEquals(remote.size.toLong(), piecedDone.downloadedBytes)
                assertArrayEquals(remote, piecedFile.readBytes())
                assertFalse(PieceLog.fileFor(piecedFile).exists())
                assertEquals(listOf("bytes=4096-8191", "bytes=0-4095"), seenRanges)
            } finally {
                saveDir.deleteRecursively()
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `Try again on restored failed HTTP 416 clears stale files and PieceLog for browser and engine downloads`() =
        runBlocking {
            val remote = ByteArray(2500) { ((it * 17 + 3) % 251).toByte() }
            val seenRanges = Collections.synchronizedList(mutableListOf<String>())
            val server = MockWebServer()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val range = request.getHeader("Range")
                    seenRanges += range.orEmpty()
                    val match = range?.let { Regex("""bytes=(\d+)-(\d*)""").find(it) }
                        ?: return MockResponse().setBody(Buffer().write(remote))
                    val start = match.groupValues[1].toLong()
                    val end = minOf(match.groupValues[2].toLongOrNull() ?: (remote.size - 1L), remote.size - 1L)
                    return MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes $start-$end/${remote.size}")
                        .setBody(Buffer().write(remote, start.toInt(), (end - start + 1).toInt()))
                }
            }
            server.start()
            try {
                val saveDir = File(context.cacheDir, "dm-416-restore-${System.nanoTime()}").apply { mkdirs() }
                try {
                    // Persist FAILED HTTP 416 tasks directly in Room (simulating an app restart) with stale files & PieceLogs.
                    val browserFile = File(saveDir, "browser-416.mp4").apply { writeBytes(ByteArray(5000) { 9 }) }
                    val browserPieceLog = PieceLog.fileFor(browserFile).apply { writeText("4096 5000\n0\n") }
                    dao.insert(
                        DownloadEntity.fromTask(
                            DownloadTask(
                                id = 10L,
                                url = server.url("/browser.mp4").toString(),
                                pageUrl = "https://example.test/watch",
                                fileName = "browser-416.mp4",
                                mimeType = "video/mp4",
                                filePath = browserFile.absolutePath,
                                downloadedBytes = 5000L,
                                state = DownloadState.FAILED,
                                error = HttpStatus(416),
                            ),
                        ),
                    )

                    val engineFile = File(saveDir, "engine-416.mp4").apply { writeBytes(ByteArray(40_000) { 5 }) }
                    PieceLog.load(engineFile, 4096, 0).apply {
                        begin(40_000)
                        markDone(0)
                    }
                    dao.insert(
                        DownloadEntity.fromTask(
                            DownloadTask(
                                id = 11L,
                                url = server.url("/engine.mp4").toString(),
                                pageUrl = "https://example.test/watch",
                                fileName = "engine-416.mp4",
                                mimeType = "video/mp4",
                                filePath = engineFile.absolutePath,
                                downloadedBytes = 4096L,
                                state = DownloadState.FAILED,
                                error = HttpStatus(416),
                                requestHeaders = mapOf("User-Agent" to "ChayaEngine/1.0"),
                            ),
                        ),
                    )

                    // Fresh manager restored from Room (simulating app restart)
                    val restoredBrowser = DownloadManager(
                        context = context,
                        dao = dao,
                        downloader = HttpDownloader(chunkBytesFor = { null }),
                    ).also { extraManagers += it }
                    restoredBrowser.restore()

                    val restoredBrowserTask = restoredBrowser.downloads.value.single { it.id == 10L }
                    assertEquals(HttpStatus(416), restoredBrowserTask.error)
                    assertTrue("restored 416 browser task must offer Try again", restoredBrowserTask.canTryAgain)

                    restoredBrowser.resumeDownload(10L)
                    val browserDone = awaitManagerTaskState(restoredBrowser, 10L, DownloadState.COMPLETED)
                    assertEquals(remote.size.toLong(), browserDone.downloadedBytes)
                    assertArrayEquals(remote, browserFile.readBytes())
                    assertFalse("stale browser piece log must be cleared", browserPieceLog.exists())
                    assertEquals("browser retry must start directly from byte 0 without Range", listOf(""), seenRanges)

                    // Engine pieced task restored and retried via Try again
                    seenRanges.clear()
                    val restoredEngine = DownloadManager(
                        context = context,
                        dao = dao,
                        downloader = HttpDownloader(chunkBytesFor = { 4096 }, piecesAtOnce = 3),
                    ).also { extraManagers += it }
                    restoredEngine.restore()

                    val restoredEngineTask = restoredEngine.downloads.value.single { it.id == 11L }
                    assertEquals(HttpStatus(416), restoredEngineTask.error)
                    assertTrue("restored 416 engine task must offer Try again", restoredEngineTask.canTryAgain)

                    restoredEngine.resumeDownload(11L)
                    val engineDone = awaitManagerTaskState(restoredEngine, 11L, DownloadState.COMPLETED)
                    assertEquals(remote.size.toLong(), engineDone.downloadedBytes)
                    assertArrayEquals(remote, engineFile.readBytes())
                    assertFalse("stale engine piece log must be cleared", PieceLog.fileFor(engineFile).exists())
                    assertEquals("engine retry must start from byte 0 piece", listOf("bytes=0-4095"), seenRanges)
                } finally {
                    saveDir.deleteRecursively()
                }
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun `delete landing before Try again takes lock on failed HTTP 416 task stands`() = runBlocking {
        val saveDir = File(context.cacheDir, "dm-416-race-${System.nanoTime()}").apply { mkdirs() }
        try {
            val staleFile = File(saveDir, "race-416.mp4").apply { writeBytes(ByteArray(1000) { 3 }) }
            dao.insert(
                DownloadEntity.fromTask(
                    DownloadTask(
                        id = 20L,
                        url = "https://cdn.example/race.mp4",
                        pageUrl = "https://example.test",
                        fileName = "race-416.mp4",
                        mimeType = "video/mp4",
                        filePath = staleFile.absolutePath,
                        downloadedBytes = 1000L,
                        state = DownloadState.FAILED,
                        error = HttpStatus(416),
                    ),
                ),
            )
            val racingManager = DownloadManager(context, dao, downloader)
                .also { extraManagers += it }
            val hookEntered = CountDownLatch(1)
            val releaseHook = CountDownLatch(1)
            racingManager.beforeResumeTakes = { id ->
                if (id == 20L) {
                    hookEntered.countDown()
                    releaseHook.await(5, TimeUnit.SECONDS)
                }
            }
            racingManager.restore()
            racingManager.resumeDownload(20L)

            assertTrue("beforeResumeTakes never entered", hookEntered.await(5, TimeUnit.SECONDS))
            racingManager.deleteTask(20L)
            releaseHook.countDown()
            racingManager.drainBackgroundWork()

            assertTrue("deleted task must stay removed", racingManager.downloads.value.none { it.id == 20L })
            assertTrue("downloader must not start for deleted task", downloader.starts.isEmpty())
        } finally {
            saveDir.deleteRecursively()
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
    }
}

/**
 * Captures every [MediaDownloader] invocation so tests can drive the
 * manager's callbacks deterministically. Completion is dropped once cancel
 * ran for a task, mirroring the silent-cancel contract the real
 * [HttpDownloader] documents.
 */
private class FakeDownloader : MediaDownloader {

    class Start(
        val taskId: Long,
        val url: String,
        val saveFile: File,
        val referer: String?,
        val fromBytes: Long,
        val onProgress: (Long, Long?) -> Unit,
        val onComplete: (Result<File>) -> Unit,
        val onMeta: ((String?) -> Unit)? = null,
    )

    val starts = mutableListOf<Start>()
    val cancelled = mutableListOf<Long>()
    private val cancelledIds = mutableSetOf<Long>()

    override fun start(
        taskId: Long,
        url: String,
        saveFile: File,
        userAgent: String?,
        cookies: String?,
        referer: String?,
        fromBytes: Long,
        onMeta: ((suggestedName: String?) -> Unit)?,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
        onComplete: (Result<File>) -> Unit
    ) {
        synchronized(starts) {
            starts += Start(taskId, url, saveFile, referer, fromBytes, onProgress, onComplete, onMeta)
        }
    }

    override fun cancel(taskId: Long) {
        synchronized(cancelled) {
            cancelled += taskId
            cancelledIds += taskId
        }
    }

    /** Completes the latest start for [taskId] unless it was cancelled. */
    fun completeLast(taskId: Long) {
        finish(taskId) { it.onComplete(Result.success(it.saveFile)) }
    }

    /** Fails the latest start for [taskId] unless it was cancelled. */
    fun completeLastWithFailure(taskId: Long, error: IOException) {
        finish(taskId) { it.onComplete(Result.failure(error)) }
    }

    private fun finish(taskId: Long, fire: (Start) -> Unit) {
        val call = synchronized(starts) { starts.lastOrNull { it.taskId == taskId } } ?: return
        synchronized(cancelledIds) {
            if (taskId !in cancelledIds) fire(call)
        }
    }
}
