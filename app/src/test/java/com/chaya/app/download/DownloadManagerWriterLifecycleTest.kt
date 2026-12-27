package com.chaya.app.download

import android.content.Context
import androidx.room.Room
import com.chaya.app.ChayaApplication
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.DownloadDao
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Deterministic lifecycle and race tests for transfer writer quiescence in [DownloadManager]:
 * - [DownloadManager.pauseDownload] stays non-blocking on the caller thread and refreshes `partialBytes()`
 *   after [MediaDownloader.awaitIdle] on `Dispatchers.IO`.
 * - [DownloadManager.resumeDownload] (sequential HTTP, multi-piece YouTube, and Try again) awaits writer
 *   quiescence before reading `partialBytes()` or invoking `holdsSameBytes()` / `start()`.
 * - Automatic link refresh (401/403) awaits quiescence before `holdsSameBytes()` and `start()`.
 * - [DownloadManager.deleteTask] removes the task from UI state immediately and deletes media, track,
 *   `.pieces`, and `.pieces*.tmp` files only after writer quiescence.
 * - Pausing or cancelling while a resume awaits quiescence keeps the person's pause/cancel final.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadManagerWriterLifecycleTest {

    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private lateinit var dao: DownloadDao
    private val managers = mutableListOf<DownloadManager>()
    private val servers = mutableListOf<MockWebServer>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        context = RuntimeEnvironment.getApplication()
        (context as? ChayaApplication)?.let { app ->
            runBlocking {
                app.downloadManager.restored.first { it }
                app.downloadManager.drainBackgroundWork()
            }
        }
        File(context.filesDir, "downloads").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.downloadDao()
    }

    @After
    fun tearDown() {
        runBlocking { managers.forEach { it.drainBackgroundWork() } }
        managers.clear()
        servers.forEach { runCatching { it.shutdown() } }
        servers.clear()
        db.close()
        File(context.filesDir, "downloads").deleteRecursively()
        Dispatchers.resetMain()
    }

    private fun newManager(
        downloader: MediaDownloader,
        relookup: Relookup? = null,
        merger: MediaMerger = object : MediaMerger {
            override fun merge(picture: File, sound: File, output: File, container: JoinContainer) {
                output.writeBytes(picture.readBytes() + sound.readBytes())
            }
        },
    ): DownloadManager = DownloadManager(
        context = context,
        dao = dao,
        downloader = downloader,
        freeBytes = { Long.MAX_VALUE },
        merger = merger,
        relookup = relookup,
        galleryExporter = object : GalleryExporter {
            override suspend fun export(file: File, displayName: String, mimeType: String): String? = null
            override fun delete(uri: String) {}
        },
    ).also { managers += it }

    private fun plainMedia(url: String = "https://example.com/clip.mp4") = DetectedMedia(
        url = url,
        mimeType = "video/mp4",
        title = "Clip",
        pageUrl = "https://example.com/watch",
        source = DetectionSource.NETWORK,
    )

    private data class StartCall(
        val taskId: Long,
        val url: String,
        val saveFile: File,
        val fromBytes: Long,
        val onComplete: (Result<File>) -> Unit,
    )

    /**
     * Controllable [MediaDownloader] that models a non-atomic writer: [cancel] returns immediately while
     * [awaitIdle] blocks until [writerDone] counts down (at which point an optional [onWriterFlush] writes
     * the retiring writer's final bytes).
     */
    private class RetiringWriterDownloader(
        private val onWriterFlush: (File) -> Unit = {},
        private val onHoldsSameBytes: (File, Boolean) -> Boolean = { _, _ -> true },
    ) : MediaDownloader {
        val starts = CopyOnWriteArrayList<StartCall>()
        private val startCount = MutableStateFlow(0)
        val cancelledIds = CopyOnWriteArrayList<Long>()
        val awaitIdleEntered = CountDownLatch(1)
        val awaitIdleCount = AtomicInteger(0)
        val holdsSameBytesSawIdle = AtomicReference<Boolean?>(null)

        val writerActive = AtomicBoolean(false)
        private val flushLock = Any()

        @Volatile
        var releaseWriter = CountDownLatch(1)

        suspend fun awaitStarts(count: Int) {
            withTimeout(5_000) {
                startCount.first { it >= count }
            }
        }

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
            onComplete: (Result<File>) -> Unit,
        ) {
            starts += StartCall(taskId, url, saveFile, fromBytes, onComplete)
            startCount.value = starts.size
        }

        override fun cancel(taskId: Long) {
            cancelledIds += taskId
        }

        override fun awaitIdle(taskId: Long) {
            awaitIdleCount.incrementAndGet()
            awaitIdleEntered.countDown()
            if (writerActive.get()) {
                releaseWriter.await(10, TimeUnit.SECONDS)
                synchronized(flushLock) {
                    if (writerActive.compareAndSet(true, false)) {
                        starts.lastOrNull { it.taskId == taskId }?.saveFile?.let(onWriterFlush)
                    }
                }
            }
        }

        override fun holdsSameBytes(
            url: String,
            saveFile: File,
            userAgent: String?,
            cookies: String?,
            referer: String?,
            expectedTotal: Long?,
        ): Boolean {
            val idle = !writerActive.get()
            holdsSameBytesSawIdle.set(idle)
            return onHoldsSameBytes(saveFile, idle)
        }
    }

    @Test
    fun `pauseDownload returns immediately without blocking caller and refreshes partialBytes after awaitIdle`() = runBlocking {
        val flushedBytes = ByteArray(256) { 0x2A }
        val downloader = RetiringWriterDownloader(
            onWriterFlush = { file -> file.writeBytes(flushedBytes) },
        )
        val manager = newManager(downloader)
        manager.restore()

        manager.startDownload(plainMedia())
        downloader.awaitStarts(1)
        val taskId = manager.downloads.value.single().id
        val saveFile = downloader.starts.single().saveFile
        saveFile.writeBytes(ByteArray(64) { 0x11 })
        downloader.writerActive.set(true)

        // pauseDownload must commit PAUSED and return immediately even while awaitIdle is blocked.
        manager.pauseDownload(taskId)
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)
        assertEquals(listOf(taskId), downloader.cancelledIds)
        assertTrue("pauseDownload did not launch awaitIdle on background IO", downloader.awaitIdleEntered.await(5, TimeUnit.SECONDS))

        // Release the retiring writer; pauseDownload's IO coroutine should refresh downloadedBytes to 256 and persist.
        downloader.releaseWriter.countDown()
        val refreshed = withTimeout(5_000) {
            manager.downloads.first { list -> list.singleOrNull()?.downloadedBytes == 256L }.single()
        }
        assertEquals(DownloadState.PAUSED, refreshed.state)
        assertEquals(256L, refreshed.downloadedBytes)
        manager.drainBackgroundWork()
        assertEquals(256L, dao.getById(taskId)?.downloadedBytes)
    }

    @Test
    fun `fast pause and resume on sequential HTTP awaits writer quiescence before measuring partialBytes`() = runBlocking {
        val downloader = RetiringWriterDownloader(
            onWriterFlush = { file -> file.appendBytes(ByteArray(128) { 0x55 }) },
        )
        val manager = newManager(downloader)
        manager.restore()

        manager.startDownload(plainMedia())
        downloader.awaitStarts(1)
        val taskId = manager.downloads.value.single().id
        val saveFile = downloader.starts.single().saveFile
        saveFile.writeBytes(ByteArray(100) { 0x44 })
        downloader.writerActive.set(true)

        // Fast pause followed immediately by resume while the writer is still active.
        manager.pauseDownload(taskId)
        manager.resumeDownload(taskId)

        assertTrue("resume did not await quiescence", downloader.awaitIdleEntered.await(5, TimeUnit.SECONDS))
        assertEquals("second transfer must not start before writer exits", 1, downloader.starts.size)

        // Writer flushes its final 128 bytes (total 228) and exits.
        downloader.releaseWriter.countDown()

        downloader.awaitStarts(2)
        val secondStart = downloader.starts[1]
        assertEquals("resumed start must use exact post-quiescence byte offset", 228L, secondStart.fromBytes)
        assertEquals(228L, saveFile.length())
    }

    @Test
    fun `fast pause and resume on multi-piece YouTube download preserves progress and writes exact bytes`() = runBlocking {
        val piece = 4096L
        val data = ByteArray(40_000) { (it * 23 % 251).toByte() }
        val heldHelpers = CountDownLatch(2)
        val release = CountDownLatch(1)
        val firstPass = AtomicBoolean(true)
        val resumedRanges = CopyOnWriteArrayList<String>()

        val server = MockWebServer().also { servers += it }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range").orEmpty()
                if (!firstPass.get()) resumedRanges += range
                val match = Regex("""bytes=(\d+)-(\d*)""").find(range)!!
                val from = match.groupValues[1].toInt()
                val to = match.groupValues[2].toIntOrNull()?.coerceAtMost(data.size - 1) ?: (data.size - 1)
                if (firstPass.get() && from >= 2 * piece) {
                    heldHelpers.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $from-$to/${data.size}")
                    .setBody(Buffer().write(data.copyOfRange(from, to + 1)))
            }
        }
        server.start()

        val downloader = HttpDownloader(chunkBytesFor = { piece }, piecesAtOnce = 3)
        val manager = newManager(downloader)
        manager.restore()

        val request = DownloadRequest(
            url = server.url("/videoplayback").toString(),
            fileName = "yt.mp4",
            mimeType = "video/mp4",
            title = "YouTube Clip",
            pageUrl = "https://www.youtube.com/watch?v=test",
        )
        manager.startDownload(request)
        assertTrue("multi-piece helpers did not start", heldHelpers.await(10, TimeUnit.SECONDS))

        val taskId = manager.downloads.value.single().id
        manager.pauseDownload(taskId)
        firstPass.set(false)
        manager.resumeDownload(taskId)
        release.countDown()

        val completed = withTimeout(15_000) {
            manager.downloads.first { it.singleOrNull()?.state == DownloadState.COMPLETED }.single()
        }
        val savedFile = File(completed.filePath!!)
        assertArrayEquals("multi-piece resumed file must match source byte-for-byte", data, savedFile.readBytes())
        assertFalse(
            "multi-piece resume must not wipe piece 0 progress: $resumedRanges",
            resumedRanges.any { it.startsWith("bytes=0-") },
        )
        assertFalse(PieceLog.fileFor(savedFile).exists())
    }

    /** The real downloader, with the first wait after [armed] is set held until [release]. */
    private class HeldFirstWait(private val real: HttpDownloader) : MediaDownloader by real {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val left = CountDownLatch(1)
        val armed = AtomicBoolean(false)

        override fun awaitIdle(taskId: Long) = held { real.awaitIdle(taskId) }

        override fun awaitStopped(taskId: Long) = held { real.awaitStopped(taskId) }

        private fun held(wait: () -> Unit) {
            val first = armed.getAndSet(false)
            if (first) {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            wait()
            if (first) left.countDown()
        }
    }

    @Test
    fun `a pause whose wait comes late leaves the resumed download running`() = runBlocking {
        val data = ByteArray(40_000) { (it * 23 % 251).toByte() }
        val asked = AtomicInteger(0)
        val firstAsked = CountDownLatch(1)
        val resumedAsked = CountDownLatch(1)
        val answerFirst = CountDownLatch(1)
        val answerResumed = CountDownLatch(1)
        val server = MockWebServer().also { servers += it }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (asked.getAndIncrement() == 0) {
                    firstAsked.countDown()
                    answerFirst.await(10, TimeUnit.SECONDS)
                } else {
                    resumedAsked.countDown()
                    answerResumed.await(10, TimeUnit.SECONDS)
                }
                return MockResponse().setHeader("Content-Type", "video/mp4").setBody(Buffer().write(data))
            }
        }
        server.start()
        val downloader = HeldFirstWait(HttpDownloader(chunkBytesFor = { null }))
        val manager = newManager(downloader)
        manager.restore()
        manager.startDownload(
            DownloadRequest(
                url = server.url("/clip.mp4").toString(),
                fileName = "clip.mp4",
                mimeType = "video/mp4",
                title = "Clip",
                pageUrl = "https://site.example/",
            ),
        )
        assertTrue("the first transfer never asked the server", firstAsked.await(5, TimeUnit.SECONDS))

        val taskId = manager.downloads.value.single().id
        downloader.armed.set(true)
        manager.pauseDownload(taskId)
        assertTrue("pause never waited for its transfer", downloader.entered.await(5, TimeUnit.SECONDS))
        manager.resumeDownload(taskId)
        assertTrue("resume never asked the server", resumedAsked.await(5, TimeUnit.SECONDS))
        // Only now does the pause's wait get its turn, with the resumed transfer under way.
        downloader.release.countDown()
        assertTrue("the pause's wait never ended", downloader.left.await(10, TimeUnit.SECONDS))
        answerFirst.countDown()
        answerResumed.countDown()

        val completed = withTimeout(15_000) {
            manager.downloads.first { it.singleOrNull()?.state == DownloadState.COMPLETED }.single()
        }
        assertArrayEquals(data, File(completed.filePath!!).readBytes())
    }

    @Test
    fun `try again on denied two-track engine download awaits quiescence before holdsSameBytes and start`() = runBlocking {
        val downloader = RetiringWriterDownloader(
            onWriterFlush = { file -> file.writeBytes(ByteArray(200) { 0x33 }) },
        )
        val identity = TrackIdentity(formatId = "137", exactSize = 1000L, version = "v1")
        val audioIdentity = TrackIdentity(formatId = "140", exactSize = 500L, version = "v1")
        val relookup = Relookup { _, _ ->
            FreshTracks(
                picture = FreshTrack("https://cdn.example.com/fresh-video.mp4", emptyMap(), identity),
                sound = FreshTrack("https://cdn.example.com/fresh-audio.m4a", emptyMap(), audioIdentity),
            )
        }
        val manager = newManager(downloader, relookup = relookup)
        manager.restore()

        val req = DownloadRequest(
            url = "https://cdn.example.com/old-video.mp4",
            audioUrl = "https://cdn.example.com/old-audio.m4a",
            fileName = "tracks.mp4",
            mimeType = "video/mp4",
            title = "Tracks",
            pageUrl = "https://example.com/watch",
            lookup = LookupSource(
                url = "https://example.com/watch",
                picture = identity,
                sound = audioIdentity,
            ),
        )
        manager.startDownload(req)
        downloader.awaitStarts(1)
        val taskId = manager.downloads.value.single().id
        val firstCall = downloader.starts.single()
        firstCall.saveFile.writeBytes(ByteArray(50) { 0x22 })
        // Fail with 403 twice (first triggers automatic refresh, second fails with RefusedAgain) so Try again is offered.
        firstCall.onComplete(Result.failure(IOException("HTTP 403: Forbidden")))
        downloader.awaitStarts(2)
        downloader.starts[1].onComplete(Result.failure(IOException("HTTP 403: Forbidden")))
        withTimeout(5_000) {
            manager.downloads.first { it.singleOrNull()?.state == DownloadState.FAILED }
        }

        // Simulate a retiring writer still finishing up when the user taps Try again.
        downloader.writerActive.set(true)
        downloader.releaseWriter = CountDownLatch(1)
        val prevAwaitCount = downloader.awaitIdleCount.get()

        manager.resumeDownload(taskId)
        withTimeout(5_000) {
            while (downloader.awaitIdleCount.get() <= prevAwaitCount) {
                kotlinx.coroutines.yield()
            }
        }
        assertEquals("Try again must not start before writer exits", 2, downloader.starts.size)

        downloader.releaseWriter.countDown()
        downloader.awaitStarts(3)
        assertEquals("holdsSameBytes must only run after writer is idle", true, downloader.holdsSameBytesSawIdle.get())
        assertEquals("fetchTrack must read post-quiescence part length", 200L, downloader.starts[2].fromBytes)
    }

    @Test
    fun `automatic link refresh after 401 awaits quiescence before holdsSameBytes and start`() = runBlocking {
        val downloader = RetiringWriterDownloader(
            onWriterFlush = { file -> file.writeBytes(ByteArray(180) { 0x66 }) },
        )
        val identity = TrackIdentity(formatId = "22", exactSize = 1000L, version = "v1")
        val relookup = Relookup { _, _ ->
            FreshTracks(
                picture = FreshTrack("https://cdn.example.com/fresh.mp4", emptyMap(), identity),
                sound = null,
            )
        }
        val manager = newManager(downloader, relookup = relookup)
        manager.restore()

        val req = DownloadRequest(
            url = "https://cdn.example.com/old.mp4",
            fileName = "refresh.mp4",
            mimeType = "video/mp4",
            title = "Refresh",
            pageUrl = "https://example.com/watch",
            lookup = LookupSource(url = "https://example.com/watch", picture = identity),
        )
        manager.startDownload(req)
        downloader.awaitStarts(1)
        val firstCall = downloader.starts.single()
        firstCall.saveFile.writeBytes(ByteArray(40) { 0x11 })

        // Simulate a retiring writer still winding down as 401 triggers refreshAddresses.
        downloader.writerActive.set(true)
        firstCall.onComplete(Result.failure(IOException("HTTP 401: Unauthorized")))

        assertTrue("refresh did not call awaitIdle", downloader.awaitIdleEntered.await(5, TimeUnit.SECONDS))
        assertEquals("holdsSameBytes must not run before writer is idle", null, downloader.holdsSameBytesSawIdle.get())

        downloader.releaseWriter.countDown()
        downloader.awaitStarts(2)
        assertEquals(true, downloader.holdsSameBytesSawIdle.get())
        assertEquals(180L, downloader.starts[1].fromBytes)
    }

    @Test
    fun `deleteTask removes task immediately and leaves zero files or pieces tmp after writer exits`() = runBlocking {
        val downloader = RetiringWriterDownloader(
            onWriterFlush = { file ->
                // Simulate a retiring writer finishing its last write and creating a .pieces and .pieces*.tmp file
                // right before exiting. Because deleteTask awaits quiescence, all of these must be deleted!
                file.writeBytes(ByteArray(128) { 0x77 })
                PieceLog.load(file, 64, 0).begin(256)
                File(PieceLog.fileFor(file).path + ".9999.tmp").writeText("leftover")
            },
        )
        val manager = newManager(downloader)
        manager.restore()

        val req = DownloadRequest(
            url = "https://cdn.example.com/video.mp4",
            audioUrl = "https://cdn.example.com/audio.m4a",
            fileName = "deleted.mp4",
            mimeType = "video/mp4",
            title = "Deleted",
            pageUrl = "https://example.com/watch",
        )
        manager.startDownload(req)
        downloader.awaitStarts(1)
        val task = manager.downloads.value.single()
        val partFile = downloader.starts.single().saveFile
        val basePath = task.filePath!!
        downloader.writerActive.set(true)

        // deleteTask must remove from UI list immediately without blocking caller on awaitIdle.
        manager.deleteTask(task.id)
        assertTrue("UI list must remove deleted task immediately", manager.downloads.value.isEmpty())
        assertEquals(listOf(task.id), downloader.cancelledIds)
        assertTrue("deleteTask did not await quiescence on IO", downloader.awaitIdleEntered.await(5, TimeUnit.SECONDS))

        // Writer flushes and exits; deleteTask's IO coroutine then deletes everything.
        downloader.releaseWriter.countDown()
        manager.drainBackgroundWork()

        assertFalse("part file must be deleted after quiescence", partFile.exists())
        assertFalse(".pieces file must be deleted after quiescence", PieceLog.fileFor(partFile).exists())
        val remaining = File(basePath).parentFile?.listFiles()?.filter { it.name.startsWith("deleted") }.orEmpty()
        assertEquals("no orphaned media, track, .pieces, or .pieces*.tmp files may remain", emptyList<File>(), remaining)
        assertEquals(null, dao.getById(task.id))
    }

    @Test
    fun `a download started while a deleted one's writer is closing keeps its own file`() = runBlocking {
        val downloader = RetiringWriterDownloader()
        val manager = newManager(downloader)
        manager.restore()

        // Deleted before the server answers, so no file on disk marks the name as taken.
        manager.startDownload(plainMedia())
        downloader.awaitStarts(1)
        val deleted = manager.downloads.value.single()
        downloader.writerActive.set(true)
        manager.deleteTask(deleted.id)
        assertTrue(downloader.awaitIdleEntered.await(5, TimeUnit.SECONDS))

        manager.startDownload(plainMedia())
        val again = withTimeout(5_000) { manager.downloads.first { it.size == 1 }.single() }
        assertNotEquals("the deleted download's name was given out while its files were still going", deleted.filePath, again.filePath)
        val file = File(again.filePath!!)
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(64) { 0x33 })

        downloader.releaseWriter.countDown()
        manager.drainBackgroundWork()
        assertEquals("deleting the first download took the second one's file", 64L, file.length())
    }

    @Test
    fun `a deleted download is forgotten even if the app closes while its writer is closing`() = runBlocking {
        val downloader = RetiringWriterDownloader()
        val manager = newManager(downloader)
        manager.restore()
        manager.startDownload(plainMedia())
        downloader.awaitStarts(1)
        val task = manager.downloads.value.single()
        val file = File(task.filePath!!)
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(64) { 0x11 })
        downloader.writerActive.set(true)

        manager.deleteTask(task.id)
        assertTrue(downloader.awaitIdleEntered.await(5, TimeUnit.SECONDS))

        // The writer has not let go yet: what a restart would read now.
        assertEquals("a restart would bring the deleted download back", null, dao.getById(task.id))
        assertFalse("a restart would leave the deleted file behind", file.exists())
        downloader.releaseWriter.countDown()
    }

    @Test
    fun `cancel while automatic refresh waits in awaitIdle stays final and never restarts transfer`() = runBlocking {
        val downloader = RetiringWriterDownloader()
        val identity = TrackIdentity(formatId = "22", exactSize = 1000L, version = "v1")
        val relookup = Relookup { _, _ ->
            FreshTracks(
                picture = FreshTrack("https://cdn.example.com/fresh.mp4", emptyMap(), identity),
                sound = null,
            )
        }
        val manager = newManager(downloader, relookup = relookup)
        manager.restore()

        val req = DownloadRequest(
            url = "https://cdn.example.com/old.mp4",
            fileName = "cancel-refresh.mp4",
            mimeType = "video/mp4",
            title = "Cancel Refresh",
            pageUrl = "https://example.com/watch",
            lookup = LookupSource(url = "https://example.com/watch", picture = identity),
        )
        manager.startDownload(req)
        downloader.awaitStarts(1)
        val taskId = manager.downloads.value.single().id
        val firstCall = downloader.starts.single()
        firstCall.saveFile.writeBytes(ByteArray(40) { 0x11 })

        // Hold automatic refresh inside awaitIdle while the person cancels the underway download.
        downloader.writerActive.set(true)
        firstCall.onComplete(Result.failure(IOException("HTTP 401: Unauthorized")))
        assertTrue("refresh did not enter awaitIdle", downloader.awaitIdleEntered.await(5, TimeUnit.SECONDS))

        manager.cancelDownload(taskId)
        assertEquals(DownloadState.CANCELLED, manager.downloads.value.single().state)

        // Unblock awaitIdle; the stale refresh must observe the bumped run and NOT call holdsSameBytes or start.
        downloader.releaseWriter.countDown()
        manager.drainBackgroundWork()

        assertEquals(DownloadState.CANCELLED, manager.downloads.value.single().state)
        assertEquals("stale refresh must not call holdsSameBytes after cancel", null, downloader.holdsSameBytesSawIdle.get())
        assertEquals("stale refresh must not start a new transfer after cancel", 1, downloader.starts.size)
    }

    @Test
    fun `delete while resume waits in awaitIdle stays final and never restarts transfer`() = runBlocking {
        val downloader = RetiringWriterDownloader()
        val manager = newManager(downloader)
        manager.restore()

        manager.startDownload(plainMedia())
        downloader.awaitStarts(1)
        val taskId = manager.downloads.value.single().id

        // Pause once while idle so the task is resumable.
        manager.pauseDownload(taskId)
        manager.drainBackgroundWork()
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)

        // Hold resume inside awaitIdle and delete the task while resume is waiting.
        downloader.writerActive.set(true)
        downloader.releaseWriter = CountDownLatch(1)
        val prevAwaitCount = downloader.awaitIdleCount.get()

        manager.resumeDownload(taskId)
        withTimeout(5_000) {
            while (downloader.awaitIdleCount.get() <= prevAwaitCount) {
                kotlinx.coroutines.yield()
            }
        }
        manager.deleteTask(taskId)
        assertTrue(manager.downloads.value.isEmpty())

        // Unblock awaitIdle; the stale resume must observe the bumped run / deleted task and NOT restart.
        downloader.releaseWriter.countDown()
        manager.drainBackgroundWork()

        assertTrue(manager.downloads.value.isEmpty())
        assertEquals("stale resume must not start a new transfer after delete", 1, downloader.starts.size)
    }

    /**
     * Wraps a real [HttpDownloader] while tracking [awaitIdle] vs [awaitStopped] separately and letting tests
     * pause deterministically inside [holdsSameBytes] or the wait entered by `savedBytesAreSame`.
     */
    private class StaleRefreshTrackingDownloader(private val real: HttpDownloader) : MediaDownloader by real {
        val awaitIdleCount = AtomicInteger(0)
        val awaitStoppedCount = AtomicInteger(0)
        val holdsSameBytesUrls = CopyOnWriteArrayList<String>()

        val holdFirstProbe = AtomicBoolean(false)
        val firstProbeEntered = CountDownLatch(1)
        val releaseFirstProbe = CountDownLatch(1)
        val firstProbeLeft = CountDownLatch(1)

        val armHoldAfterNextAwaitStopped = AtomicBoolean(false)
        val holdNextAwait = AtomicBoolean(false)
        val heldAwaitEntered = CountDownLatch(1)
        val releaseHeldAwait = CountDownLatch(1)
        val heldAwaitLeft = CountDownLatch(1)
        val heldAwaitWasIdle = AtomicReference<Boolean?>(null)

        override fun awaitIdle(taskId: Long) {
            awaitIdleCount.incrementAndGet()
            if (holdNextAwait.compareAndSet(true, false)) {
                heldAwaitWasIdle.set(true)
                heldAwaitEntered.countDown()
                releaseHeldAwait.await(10, TimeUnit.SECONDS)
                try {
                    real.awaitIdle(taskId)
                } finally {
                    heldAwaitLeft.countDown()
                }
                return
            }
            real.awaitIdle(taskId)
        }

        override fun awaitStopped(taskId: Long) {
            awaitStoppedCount.incrementAndGet()
            if (holdNextAwait.compareAndSet(true, false)) {
                heldAwaitWasIdle.set(false)
                heldAwaitEntered.countDown()
                releaseHeldAwait.await(10, TimeUnit.SECONDS)
                try {
                    real.awaitStopped(taskId)
                } finally {
                    heldAwaitLeft.countDown()
                }
                return
            }
            real.awaitStopped(taskId)
            if (armHoldAfterNextAwaitStopped.compareAndSet(true, false)) {
                holdNextAwait.set(true)
            }
        }

        override fun holdsSameBytes(
            url: String,
            saveFile: File,
            userAgent: String?,
            cookies: String?,
            referer: String?,
            expectedTotal: Long?,
        ): Boolean {
            holdsSameBytesUrls += url
            if (holdFirstProbe.compareAndSet(true, false)) {
                firstProbeEntered.countDown()
                releaseFirstProbe.await(10, TimeUnit.SECONDS)
                return try {
                    real.holdsSameBytes(url, saveFile, userAgent, cookies, referer, expectedTotal)
                } finally {
                    firstProbeLeft.countDown()
                }
            }
            return real.holdsSameBytes(url, saveFile, userAgent, cookies, referer, expectedTotal)
        }
    }

    private fun rangeResponse(data: ByteArray, rangeHeader: String?): MockResponse {
        val match = rangeHeader?.let { Regex("""bytes=(\d+)-(\d*)""").find(it) }
        if (match != null) {
            val from = match.groupValues[1].toInt()
            val to = match.groupValues[2].toIntOrNull()?.coerceAtMost(data.size - 1) ?: (data.size - 1)
            return MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes $from-$to/${data.size}")
                .setBody(Buffer().write(data.copyOfRange(from, to + 1)))
        }
        return MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Length", data.size)
            .setBody(Buffer().write(data))
    }

    @Test
    fun `stale automatic refresh on fresh two-track download does not probe track 2 or stop resumed transfer`() = runBlocking {
        val picData = ByteArray(1024) { (it * 7 % 251).toByte() }
        val sndData = ByteArray(1024) { (it * 13 % 251).toByte() }
        val picIdentity = TrackIdentity(formatId = "137", exactSize = picData.size.toLong(), version = "v1")
        val sndIdentity = TrackIdentity(formatId = "140", exactSize = sndData.size.toLong(), version = "v1")

        val denySoundOnce = AtomicBoolean(true)
        val resumedAudioAsked = CountDownLatch(1)
        val answerResumedAudio = CountDownLatch(1)
        val filePathRef = AtomicReference<String?>(null)

        val server = MockWebServer().also { servers += it }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/old-video.mp4" -> {
                    // Seed partial sound bytes once filePath is assigned so track 2 would be probed by a stale refresh.
                    filePathRef.get()?.let { path ->
                        val soundPart = File("$path.sound.part")
                        if (!soundPart.exists()) {
                            soundPart.parentFile?.mkdirs()
                            soundPart.writeBytes(sndData.copyOfRange(0, 128))
                        }
                    }
                    rangeResponse(picData, request.getHeader("Range"))
                }
                "/fresh-video.mp4" -> rangeResponse(picData, request.getHeader("Range"))
                "/old-audio.m4a" -> {
                    if (denySoundOnce.compareAndSet(true, false)) {
                        MockResponse().setResponseCode(401)
                    } else {
                        resumedAudioAsked.countDown()
                        answerResumedAudio.await(10, TimeUnit.SECONDS)
                        rangeResponse(sndData, request.getHeader("Range"))
                    }
                }
                "/fresh-audio.m4a" -> rangeResponse(sndData, request.getHeader("Range"))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()

        val downloader = StaleRefreshTrackingDownloader(HttpDownloader(chunkBytesFor = { null }))
        downloader.holdFirstProbe.set(true)
        val relookup = Relookup { _, _ ->
            FreshTracks(
                picture = FreshTrack(server.url("/fresh-video.mp4").toString(), emptyMap(), picIdentity),
                sound = FreshTrack(server.url("/fresh-audio.m4a").toString(), emptyMap(), sndIdentity),
            )
        }
        val manager = newManager(downloader, relookup = relookup)
        manager.restore()

        manager.startDownload(
            DownloadRequest(
                url = server.url("/old-video.mp4").toString(),
                audioUrl = server.url("/old-audio.m4a").toString(),
                fileName = "fresh-two-track.mp4",
                mimeType = "video/mp4",
                title = "Fresh Two Track",
                pageUrl = "https://example.com/watch",
                lookup = LookupSource(
                    url = "https://example.com/watch",
                    picture = picIdentity,
                    sound = sndIdentity,
                ),
            ),
        )
        val task = withTimeout(5_000) { manager.downloads.first { it.size == 1 }.single() }
        filePathRef.set(task.filePath)

        assertTrue("track 1 holdsSameBytes never entered", downloader.firstProbeEntered.await(10, TimeUnit.SECONDS))

        // Pause and resume while track 1 is blocked inside holdsSameBytes.
        manager.pauseDownload(task.id)
        manager.resumeDownload(task.id)
        assertTrue("resumed audio transfer never asked the server", resumedAudioAsked.await(10, TimeUnit.SECONDS))

        val idleBeforeRelease = downloader.awaitIdleCount.get()
        downloader.releaseFirstProbe.countDown()
        assertTrue("track 1 holdsSameBytes never exited", downloader.firstProbeLeft.await(10, TimeUnit.SECONDS))
        answerResumedAudio.countDown()

        val completed = withTimeout(10_000) {
            manager.downloads.first { it.singleOrNull()?.state == DownloadState.COMPLETED }.single()
        }
        manager.drainBackgroundWork()

        assertArrayEquals(picData + sndData, File(completed.filePath!!).readBytes())
        assertFalse(
            "stale refresh must not probe track 2: ${downloader.holdsSameBytesUrls}",
            downloader.holdsSameBytesUrls.any { it.endsWith("/fresh-audio.m4a") },
        )
        assertEquals(
            "stale refresh must not call awaitIdle while resumed transfer is live",
            idleBeforeRelease,
            downloader.awaitIdleCount.get(),
        )
    }

    @Test
    fun `stale automatic refresh after restore and resume does not probe track 2 or stop resumed transfer`() = runBlocking {
        val picData = ByteArray(1024) { (it * 11 % 251).toByte() }
        val sndData = ByteArray(1024) { (it * 17 % 251).toByte() }
        val picIdentity = TrackIdentity(formatId = "137", exactSize = picData.size.toLong(), version = "v1")
        val sndIdentity = TrackIdentity(formatId = "140", exactSize = sndData.size.toLong(), version = "v1")

        val denySoundOnce = AtomicBoolean(true)
        val firstAudioAsked = CountDownLatch(1)
        val releaseFirstAudio = CountDownLatch(1)
        val resumedAudioAsked = CountDownLatch(1)
        val answerResumedAudio = CountDownLatch(1)
        val audioRequests = AtomicInteger(0)

        val server = MockWebServer().also { servers += it }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/old-video.mp4" -> rangeResponse(picData, request.getHeader("Range"))
                "/fresh-video.mp4" -> rangeResponse(picData, request.getHeader("Range"))
                "/old-audio.m4a" -> {
                    when (audioRequests.getAndIncrement()) {
                        0 -> {
                            firstAudioAsked.countDown()
                            releaseFirstAudio.await(10, TimeUnit.SECONDS)
                            MockResponse().setResponseCode(500)
                        }
                        else -> {
                            if (denySoundOnce.compareAndSet(true, false)) {
                                MockResponse().setResponseCode(403)
                            } else {
                                resumedAudioAsked.countDown()
                                answerResumedAudio.await(10, TimeUnit.SECONDS)
                                rangeResponse(sndData, request.getHeader("Range"))
                            }
                        }
                    }
                }
                "/fresh-audio.m4a" -> rangeResponse(sndData, request.getHeader("Range"))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()

        // Session 1: finish picture, pause while audio starts, persist to Room, and shut down.
        val firstManager = newManager(HttpDownloader(chunkBytesFor = { null }))
        firstManager.restore()
        firstManager.startDownload(
            DownloadRequest(
                url = server.url("/old-video.mp4").toString(),
                audioUrl = server.url("/old-audio.m4a").toString(),
                fileName = "restored-two-track.mp4",
                mimeType = "video/mp4",
                title = "Restored Two Track",
                pageUrl = "https://example.com/watch",
                lookup = LookupSource(
                    url = "https://example.com/watch",
                    picture = picIdentity,
                    sound = sndIdentity,
                ),
            ),
        )
        assertTrue("first session never reached audio track", firstAudioAsked.await(10, TimeUnit.SECONDS))
        val task = firstManager.downloads.value.single()
        firstManager.pauseDownload(task.id)
        releaseFirstAudio.countDown()
        firstManager.drainBackgroundWork()

        // Seed partial sound bytes on disk before restoring so track 2 has bytes to probe.
        File("${task.filePath!!}.sound.part").writeBytes(sndData.copyOfRange(0, 128))

        // Session 2: restore from Room, resume, hit 403 -> automatic refresh, pause + resume while track 1 probes.
        val downloader = StaleRefreshTrackingDownloader(HttpDownloader(chunkBytesFor = { null }))
        downloader.holdFirstProbe.set(true)
        val relookup = Relookup { _, _ ->
            FreshTracks(
                picture = FreshTrack(server.url("/fresh-video.mp4").toString(), emptyMap(), picIdentity),
                sound = FreshTrack(server.url("/fresh-audio.m4a").toString(), emptyMap(), sndIdentity),
            )
        }
        val restoredManager = newManager(downloader, relookup = relookup)
        restoredManager.restore()
        assertEquals(DownloadState.PAUSED, restoredManager.downloads.value.single().state)

        restoredManager.resumeDownload(task.id)
        assertTrue("track 1 holdsSameBytes never entered after restore", downloader.firstProbeEntered.await(10, TimeUnit.SECONDS))

        restoredManager.pauseDownload(task.id)
        restoredManager.resumeDownload(task.id)
        assertTrue("resumed audio transfer never asked the server", resumedAudioAsked.await(10, TimeUnit.SECONDS))

        val idleBeforeRelease = downloader.awaitIdleCount.get()
        downloader.releaseFirstProbe.countDown()
        assertTrue("track 1 holdsSameBytes never exited", downloader.firstProbeLeft.await(10, TimeUnit.SECONDS))
        answerResumedAudio.countDown()

        val completed = withTimeout(10_000) {
            restoredManager.downloads.first { it.singleOrNull()?.state == DownloadState.COMPLETED }.single()
        }
        restoredManager.drainBackgroundWork()

        assertArrayEquals(picData + sndData, File(completed.filePath!!).readBytes())
        assertFalse(
            "stale refresh must not probe track 2: ${downloader.holdsSameBytesUrls}",
            downloader.holdsSameBytesUrls.any { it.endsWith("/fresh-audio.m4a") },
        )
        assertEquals(
            "stale refresh must not call awaitIdle while resumed transfer is live",
            idleBeforeRelease,
            downloader.awaitIdleCount.get(),
        )
    }

    @Test
    fun `stale eager Try again refresh on denied two-track download does not probe track 2 or stop resumed transfer`() = runBlocking {
        val picData = ByteArray(1024) { (it * 19 % 251).toByte() }
        val sndData = ByteArray(1024) { (it * 29 % 251).toByte() }
        val picIdentity = TrackIdentity(formatId = "137", exactSize = picData.size.toLong(), version = "v1")
        val sndIdentity = TrackIdentity(formatId = "140", exactSize = sndData.size.toLong(), version = "v1")

        val denyFreshAudioOnce = AtomicBoolean(true)
        val resumedAudioAsked = CountDownLatch(1)
        val answerResumedAudio = CountDownLatch(1)
        val lookupCount = AtomicInteger(0)

        val server = MockWebServer().also { servers += it }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/old-video.mp4", "/fresh-video-1.mp4", "/fresh-video-2.mp4" ->
                    rangeResponse(picData, request.getHeader("Range"))
                "/old-audio.m4a" -> MockResponse().setResponseCode(403)
                "/fresh-audio-1.m4a" -> {
                    if (denyFreshAudioOnce.compareAndSet(true, false)) {
                        MockResponse().setResponseCode(403)
                    } else {
                        resumedAudioAsked.countDown()
                        answerResumedAudio.await(10, TimeUnit.SECONDS)
                        rangeResponse(sndData, request.getHeader("Range"))
                    }
                }
                "/fresh-audio-2.m4a" -> rangeResponse(sndData, request.getHeader("Range"))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()

        val downloader = StaleRefreshTrackingDownloader(HttpDownloader(chunkBytesFor = { null }))
        val relookup = Relookup { _, _ ->
            val n = lookupCount.incrementAndGet()
            FreshTracks(
                picture = FreshTrack(server.url("/fresh-video-$n.mp4").toString(), emptyMap(), picIdentity),
                sound = FreshTrack(server.url("/fresh-audio-$n.m4a").toString(), emptyMap(), sndIdentity),
            )
        }
        val manager = newManager(downloader, relookup = relookup)
        manager.restore()

        manager.startDownload(
            DownloadRequest(
                url = server.url("/old-video.mp4").toString(),
                audioUrl = server.url("/old-audio.m4a").toString(),
                fileName = "try-again-two-track.mp4",
                mimeType = "video/mp4",
                title = "Try Again Two Track",
                pageUrl = "https://example.com/watch",
                lookup = LookupSource(
                    url = "https://example.com/watch",
                    picture = picIdentity,
                    sound = sndIdentity,
                ),
            ),
        )

        // Wait until first 403 triggers automatic refresh (#1) and second 403 fails with RefusedAgain.
        val failed = withTimeout(10_000) {
            manager.downloads.first { it.singleOrNull()?.state == DownloadState.FAILED }.single()
        }
        assertEquals(1, lookupCount.get())
        // Seed partial sound bytes on disk so track 2 would be probed on Try again (#2).
        File("${failed.filePath!!}.sound.part").writeBytes(sndData.copyOfRange(0, 128))
        downloader.holdsSameBytesUrls.clear()
        downloader.holdFirstProbe.set(true)

        // Tap Try again -> resumeEngineTask enters refreshAddresses eagerly.
        manager.resumeDownload(failed.id)
        assertTrue("track 1 holdsSameBytes never entered on Try again", downloader.firstProbeEntered.await(10, TimeUnit.SECONDS))

        // Pause and resume while track 1 is blocked inside holdsSameBytes.
        manager.pauseDownload(failed.id)
        manager.resumeDownload(failed.id)
        assertTrue("resumed audio transfer never asked the server", resumedAudioAsked.await(10, TimeUnit.SECONDS))

        val idleBeforeRelease = downloader.awaitIdleCount.get()
        downloader.releaseFirstProbe.countDown()
        assertTrue("track 1 holdsSameBytes never exited", downloader.firstProbeLeft.await(10, TimeUnit.SECONDS))
        answerResumedAudio.countDown()

        val completed = withTimeout(10_000) {
            manager.downloads.first { it.singleOrNull()?.state == DownloadState.COMPLETED }.single()
        }
        manager.drainBackgroundWork()

        assertArrayEquals(picData + sndData, File(completed.filePath!!).readBytes())
        assertFalse(
            "stale Try again refresh must not probe track 2: ${downloader.holdsSameBytesUrls}",
            downloader.holdsSameBytesUrls.any { it.endsWith("/fresh-audio-2.m4a") },
        )
        assertEquals(
            "stale Try again refresh must not call awaitIdle while resumed transfer is live",
            idleBeforeRelease,
            downloader.awaitIdleCount.get(),
        )
    }

    @Test
    fun `savedBytesAreSame uses awaitStopped so a pause and resume before probing never kills the resumed transfer`() = runBlocking {
        val data = ByteArray(1024) { (it * 31 % 251).toByte() }
        val identity = TrackIdentity(formatId = "22", exactSize = data.size.toLong(), version = "v1")
        val denyOnce = AtomicBoolean(true)
        val resumedAsked = CountDownLatch(1)
        val answerResumed = CountDownLatch(1)

        val server = MockWebServer().also { servers += it }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/old.mp4" -> {
                    if (denyOnce.compareAndSet(true, false)) {
                        MockResponse().setResponseCode(401)
                    } else {
                        resumedAsked.countDown()
                        answerResumed.await(10, TimeUnit.SECONDS)
                        rangeResponse(data, request.getHeader("Range"))
                    }
                }
                "/fresh.mp4" -> rangeResponse(data, request.getHeader("Range"))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()

        val downloader = StaleRefreshTrackingDownloader(HttpDownloader(chunkBytesFor = { null }))
        val relookup = Relookup { _, _ ->
            // Arm the hold so the wait inside savedBytesAreSame (immediately after refreshAddresses's own awaitStopped)
            // pauses right before calling the real downloader wait.
            downloader.armHoldAfterNextAwaitStopped.set(true)
            FreshTracks(
                picture = FreshTrack(server.url("/fresh.mp4").toString(), emptyMap(), identity),
                sound = null,
            )
        }
        val manager = newManager(downloader, relookup = relookup)
        manager.restore()

        manager.startDownload(
            DownloadRequest(
                url = server.url("/old.mp4").toString(),
                fileName = "saved-bytes-await-stopped.mp4",
                mimeType = "video/mp4",
                title = "Saved Bytes Await Stopped",
                pageUrl = "https://example.com/watch",
                lookup = LookupSource(url = "https://example.com/watch", picture = identity),
            ),
        )

        assertTrue("savedBytesAreSame wait never entered", downloader.heldAwaitEntered.await(10, TimeUnit.SECONDS))
        val taskId = manager.downloads.value.single().id

        // Pause and resume while savedBytesAreSame is about to wait, so a new live transfer is active.
        manager.pauseDownload(taskId)
        manager.resumeDownload(taskId)
        assertTrue("resumed transfer never asked the server", resumedAsked.await(10, TimeUnit.SECONDS))

        // Release savedBytesAreSame's wait; awaitStopped must leave the resumed transfer alive.
        downloader.releaseHeldAwait.countDown()
        assertTrue("savedBytesAreSame wait never exited", downloader.heldAwaitLeft.await(10, TimeUnit.SECONDS))
        answerResumed.countDown()

        val completed = withTimeout(10_000) {
            manager.downloads.first { it.singleOrNull()?.state == DownloadState.COMPLETED }.single()
        }
        manager.drainBackgroundWork()

        assertEquals("savedBytesAreSame must call awaitStopped, not awaitIdle", false, downloader.heldAwaitWasIdle.get())
        assertArrayEquals(data, File(completed.filePath!!).readBytes())
    }
}
