package com.chaya.app.download

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.DownloadDao
import com.chaya.app.database.DownloadEntity
import com.chaya.app.diagnostics.ChayaEvent
import com.chaya.app.diagnostics.EventLog
import com.chaya.app.streaming.StreamExport
import com.chaya.app.streaming.StreamExportException
import com.chaya.app.streaming.StreamExporter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A finished stream is saved as an MP4 file: completed → saving → saved, with the cached copy kept whenever that
 * does not work, so the stream still plays and can be saved again. The export itself needs a device
 * (StreamExportOnDeviceTest); here it is a stand-in.
 */
@RunWith(RobolectricTestRunner::class)
// Not Chaya's own application: its start-up runs a second DownloadManager, which tidies the same folder
@Config(sdk = [35], application = Application::class)
class DownloadManagerStreamSaveTest {

    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private lateinit var dao: DownloadDao
    private lateinit var exporter: FakeExporter
    private var freeSpace = Long.MAX_VALUE
    private lateinit var manager: DownloadManager
    private lateinit var eventLog: EventLog

    /** Writes a few bytes as "the MP4", or fails, or waits, as a test asks. */
    private class FakeExporter : StreamExporter {
        var cached: Long? = 5_000_000
        var failWith: Exception? = null
        var gate: CompletableDeferred<Unit>? = null
        /** Non-cancellable latch: lets a test cancel the coroutine right before export() returns normally. */
        var blockingGate: CountDownLatch? = null
        val exportEntered = CountDownLatch(1)
        var result = StreamExport(hasVideo = true, reencoded = false)
        val exports = CopyOnWriteArrayList<File>()
        val removed = CopyOnWriteArrayList<Long>()

        override fun cachedBytes(taskId: Long): Long? = cached

        override suspend fun export(taskId: Long, output: File, onProgress: (Float) -> Unit): StreamExport {
            exports += output
            output.writeBytes(ByteArray(1234))
            onProgress(0.5f)
            exportEntered.countDown()
            onExportEntered(taskId, output)
            blockingGate?.await(10, TimeUnit.SECONDS)
            gate?.await()
            failWith?.let { throw it }
            onProgress(1f)
            return result
        }

        var onExportEntered: (Long, File) -> Unit = { _, _ -> }
        val activeExports = java.util.concurrent.atomic.AtomicInteger(0)
        val maxConcurrentExports = java.util.concurrent.atomic.AtomicInteger(0)

        override fun removeCached(taskId: Long) {
            removed += taskId
        }
    }

    /** Room, except that a test can hold one download's next updates until it lets them go. */
    private class HoldingDao(private val real: DownloadDao) : DownloadDao by real {
        @Volatile
        var holdId: Long? = null
        val gate = CompletableDeferred<Unit>()
        val held = CompletableDeferred<Unit>()
        private val completedIds = MutableStateFlow<List<Long>>(emptyList())

        override suspend fun update(task: DownloadEntity) {
            if (task.id == holdId) {
                held.complete(Unit)
                gate.await()
            }
            real.update(task)
            completedIds.update { it + task.id }
        }

        suspend fun awaitUpdateCompleted(id: Long) {
            withTimeout(10_000) {
                completedIds.first { id in it }
            }
        }
    }

    private lateinit var holding: HoldingDao

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        dao = db.downloadDao()
        exporter = FakeExporter()
        eventLog = EventLog(context)
        holding = HoldingDao(dao)
        manager = DownloadManager(context, holding, eventLog = eventLog, freeBytes = { freeSpace }, streamExporter = exporter)
        File(context.filesDir, "downloads").listFiles()?.forEach { it.deleteRecursively() }
    }

    @After
    fun tearDown() {
        holding.gate.complete(Unit)
        exporter.gate?.complete(Unit)
        exporter.blockingGate?.countDown()
        runBlocking { manager.drainBackgroundWork() }
        manager.releaseStreamDownloaders()
        db.close()
    }

    /** A stream download as Room keeps it: no file, the stream's address. */
    private suspend fun stream(id: Long = 1, state: DownloadState = DownloadState.DOWNLOADING): DownloadTask {
        val task = DownloadTask(
            id = id,
            url = "https://cdn.example/show/master.m3u8",
            pageUrl = "https://cdn.example/show",
            fileName = "Show (720p).mp4",
            mimeType = "application/x-mpegURL",
            state = state,
            downloadedBytes = 5_000_000,
            title = "Show",
        )
        dao.insert(DownloadEntity.fromTask(task))
        manager.restore()
        return task
    }

    private fun task(id: Long = 1) = manager.downloads.value.single { it.id == id }

    private suspend fun awaitUntil(predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + 10_000
        while (!predicate() && System.currentTimeMillis() < deadline) delay(10)
        return predicate()
    }

    @Test
    fun `a finished stream is saved as an MP4 file and its cached copy removed`() = runBlocking {
        stream()
        exporter.gate = CompletableDeferred()

        manager.streamCompleted(1)

        assertTrue("shows it is saving", awaitUntil { task().step == DownloadStep.SavingAsMp4(0.5f) })
        assertEquals(DownloadState.DOWNLOADING, task().state)
        exporter.gate!!.complete(Unit)
        assertTrue(awaitUntil { task().state == DownloadState.COMPLETED && task().filePath != null })

        val saved = task()
        assertEquals("Show (720p).mp4", saved.fileName)
        assertTrue(File(saved.filePath!!).isFile)
        assertEquals("video/mp4", saved.mimeType)
        assertEquals(1234L, saved.downloadedBytes)
        assertNull(saved.step)
        assertFalse(saved.canSaveAsFile)
        assertTrue("cached copy removed after persist", awaitUntil { exporter.removed.toList() == listOf(1L) })
        assertTrue("written beside the file, then renamed", exporter.exports.single().name.endsWith(".mp4.saving"))
        assertFalse(exporter.exports.single().exists())
        assertTrue(awaitUntil { runBlocking { dao.getAllOnce() }.single().filePath == saved.filePath })
    }

    @Test
    fun `a failed export keeps the cached copy, which still plays, and Save as MP4 tries again`() = runBlocking {
        stream()
        exporter.failWith = StreamExportException("muxer said no")

        manager.streamCompleted(1)

        assertTrue(awaitUntil { task().state == DownloadState.COMPLETED })
        val kept = task()
        assertNull(kept.filePath)
        assertTrue(kept.canSaveAsFile)
        assertTrue(kept.saveNote!!.contains("couldn't save it as MP4"))
        assertEquals(emptyList<Long>(), exporter.removed.toList())
        assertFalse("the half-written file is gone", exporter.exports.single().exists())
        assertTrue(awaitUntil { runBlocking { dao.getAllOnce() }.single().state == DownloadState.COMPLETED })

        exporter.failWith = null
        manager.saveAsFile(1)

        // The file comes first, then the completion that also copies it to Movies.
        assertTrue(awaitUntil { task().filePath != null && task().state == DownloadState.COMPLETED })
        assertNull(task().saveNote)
        assertTrue("cached copy removed after persist", awaitUntil { exporter.removed.toList() == listOf(1L) })
    }

    @Test
    fun `why a stream could not be saved is in Diagnostics, without the address's token`() = runBlocking {
        stream()
        exporter.failWith = StreamExportException("no video in https://cdn.example/s/seg.ts?token=secret")

        manager.streamCompleted(1)

        assertTrue(awaitUntil { task().state == DownloadState.COMPLETED })
        // The log records in the background.
        assertTrue(awaitUntil { runBlocking { eventLog.snapshot() }.any { it is ChayaEvent.CaughtException } })
        val logged = eventLog.snapshot().filterIsInstance<ChayaEvent.CaughtException>().single { it.tag == "stream-save" }
        assertTrue(logged.message!!, logged.message.contains("no video in https://cdn.example/s/seg.ts"))
        assertFalse(logged.message, logged.message.contains("secret"))
    }

    @Test
    fun `a stream downloaded before this can be saved as MP4 from its card`() = runBlocking {
        stream(state = DownloadState.COMPLETED)
        assertTrue(task().canSaveAsFile)

        manager.saveAsFile(1)

        // The file comes first, then the completion that also copies it to Movies.
        assertTrue(awaitUntil { task().filePath != null && task().state == DownloadState.COMPLETED })
    }

    @Test
    fun `without room for both copies the stream stays in the cache and says why`() = runBlocking {
        stream()
        freeSpace = 5_000_000 + DownloadManager.MIN_FREE_BYTES_TO_START - 1

        manager.streamCompleted(1)

        assertTrue(awaitUntil { task().state == DownloadState.COMPLETED })
        assertTrue(task().saveNote!!.contains("not enough space"))
        assertEquals(emptyList<File>(), exporter.exports.toList())
    }

    @Test
    fun `a stream not all in the cache is not exported`() = runBlocking {
        stream()
        exporter.cached = null

        manager.streamCompleted(1)

        assertTrue(awaitUntil { task().state == DownloadState.COMPLETED })
        assertNull(task().filePath)
        assertEquals(emptyList<File>(), exporter.exports.toList())
    }

    @Test
    fun `pausing while it saves stops the export and keeps the cached copy`() = runBlocking {
        stream()
        exporter.gate = CompletableDeferred()
        manager.streamCompleted(1)
        assertTrue(awaitUntil { task().step is DownloadStep.SavingAsMp4 })

        manager.pauseDownload(1)

        assertTrue(awaitUntil { task().state == DownloadState.COMPLETED })
        assertNull(task().filePath)
        assertTrue(task().canSaveAsFile)
        assertFalse(exporter.exports.single().exists())
        assertEquals(emptyList<Long>(), exporter.removed.toList())
    }

    /**
     * Saving as MP4 stopped, and started again while the stopped one's write to Room waits behind another download's:
     * that write does not store the new saving's passing state, so the stream, all in the cache, is still listed as
     * finished after a restart (Play, not Resume).
     */
    @Test
    fun `a stopped save's late write does not store the next save's passing state`() = runBlocking {
        val other = DownloadTask(
            id = 2,
            url = "https://cdn.example/other/master.m3u8",
            pageUrl = "https://cdn.example/other",
            fileName = "Other.mp4",
            mimeType = "application/x-mpegURL",
            state = DownloadState.COMPLETED,
            downloadedBytes = 5_000_000,
        )
        val fence = other.copy(
            id = 3,
            url = "https://cdn.example/fence/master.m3u8",
            pageUrl = "https://cdn.example/fence",
            fileName = "Fence.mp4",
        )
        dao.insert(DownloadEntity.fromTask(other))
        dao.insert(DownloadEntity.fromTask(fence))
        stream(state = DownloadState.COMPLETED)

        // Another download's write holds Room: its save finds no room, so it stays in the cache and is stored.
        holding.holdId = 2
        freeSpace = 0L
        manager.saveAsFile(2)
        withTimeout(10_000) { holding.held.await() }
        freeSpace = Long.MAX_VALUE

        exporter.gate = CompletableDeferred()
        manager.saveAsFile(1)
        assertTrue(awaitUntil { task().step is DownloadStep.SavingAsMp4 })
        manager.pauseDownload(1)
        assertTrue(awaitUntil { task().state == DownloadState.COMPLETED })
        manager.saveAsFile(1)
        assertTrue(awaitUntil { task().step is DownloadStep.SavingAsMp4 })

        holding.holdId = null
        holding.gate.complete(Unit)
        holding.awaitUpdateCompleted(2)
        // Queue a fence write behind any late persist(1) on rowWrites while exporter.gate stays open.
        freeSpace = 0L
        manager.saveAsFile(3)
        holding.awaitUpdateCompleted(3)
        assertEquals(DownloadState.COMPLETED, dao.getById(1)!!.state)
    }

    @Test
    fun `deleting while it saves leaves nothing behind`() = runBlocking {
        stream()
        exporter.gate = CompletableDeferred()
        manager.streamCompleted(1)
        assertTrue(awaitUntil { task().step is DownloadStep.SavingAsMp4 })

        manager.deleteTask(1)

        assertTrue(awaitUntil { !exporter.exports.single().exists() })
        assertTrue(manager.downloads.value.isEmpty())
        assertEquals(emptyList<String>(), File(context.filesDir, "downloads").list()!!.toList())
    }

    @Test
    fun `a stream that had to be re-encoded says so`() = runBlocking {
        stream()
        exporter.result = StreamExport(hasVideo = true, reencoded = true)

        manager.streamCompleted(1)

        assertTrue(awaitUntil { task().filePath != null && task().state == DownloadState.COMPLETED })
        assertNotNull(task().saveNote)
        assertTrue(task().saveNote!!.contains("re-encoded"))
    }

    @Test
    fun `a stream of sound only is saved as M4A`() = runBlocking {
        stream()
        exporter.result = StreamExport(hasVideo = false, reencoded = false)

        manager.streamCompleted(1)

        assertTrue(awaitUntil { task().filePath != null && task().state == DownloadState.COMPLETED })
        assertEquals("Show (720p).m4a", task().fileName)
        assertEquals("audio/mp4", task().mimeType)
    }

    @Test
    fun `stopping right after export finishes keeps cache intact and removes partial file`() = runBlocking {
        stream()
        manager.beforeSaveFinalize = { id ->
            if (id == 1L) manager.pauseDownload(1)
        }

        manager.streamCompleted(1)

        assertTrue(awaitUntil { task().state == DownloadState.COMPLETED && task().saveNote != null })
        val kept = task()
        assertNull("stopped export must not commit a file path", kept.filePath)
        assertTrue("stopped export must remain saveable from cache", kept.canSaveAsFile)
        assertEquals("cached segments must never be removed when stopped", emptyList<Long>(), exporter.removed.toList())
        assertEquals("no .saving or renamed file may remain", emptyList<String>(), File(context.filesDir, "downloads").list()!!.toList())
    }

    @Test
    fun `deleting right after export finishes skips rename and cache removal and leaves no files`() = runBlocking {
        stream()
        manager.beforeSaveFinalize = { id ->
            if (id == 1L) manager.deleteTask(1)
        }

        manager.streamCompleted(1)

        assertTrue(awaitUntil { manager.downloads.value.isEmpty() && File(context.filesDir, "downloads").list()!!.isEmpty() })
        assertEquals("deleted task must not commit or call exporter.removeCached after delete", emptyList<Long>(), exporter.removed.toList())
        assertEquals(emptyList<String>(), File(context.filesDir, "downloads").list()!!.toList())
    }

    @Test
    fun `cached stream is removed only after Room stores COMPLETED with filePath`() = runBlocking {
        stream()
        holding.holdId = 1

        manager.streamCompleted(1)
        withTimeout(10_000) { holding.held.await() }

        assertEquals(DownloadState.COMPLETED, task().state)
        assertNotNull(task().filePath)
        assertNull("Room has not stored filePath yet", dao.getById(1)!!.filePath)
        assertEquals("cached stream must stay until Room persists COMPLETED with filePath", emptyList<Long>(), exporter.removed.toList())

        holding.gate.complete(Unit)
        assertTrue(awaitUntil { exporter.removed.toList() == listOf(1L) })
        val persisted = dao.getById(1)!!
        assertEquals(DownloadState.COMPLETED, persisted.state)
        assertEquals(task().filePath, persisted.filePath)
    }

    @Test
    fun `cancelling between export returning and commit keeps cached stream and deletes partial MP4`() = runBlocking {
        stream()
        val latch = CountDownLatch(1)
        exporter.blockingGate = latch

        manager.streamCompleted(1)
        assertTrue("export never started", exporter.exportEntered.await(10, TimeUnit.SECONDS))

        // Pause cancels the coroutine while export() is blocked on a non-cancellable latch,
        // so export() returns normally into saveStreamAsFile right before commit.
        manager.pauseDownload(1)
        latch.countDown()

        assertTrue(awaitUntil { task().state == DownloadState.COMPLETED && task().saveNote != null })
        val kept = task()
        assertNull("MP4 must not be committed when cancelled before commit", kept.filePath)
        assertTrue(kept.canSaveAsFile)
        assertEquals("cached stream must not be removed", emptyList<Long>(), exporter.removed.toList())
        assertEquals(
            "no partial or target MP4 may be left behind",
            emptyList<String>(),
            File(context.filesDir, "downloads").list().orEmpty().toList(),
        )
    }

    @Test
    fun `a save stopped before its rename leaves another download's file of the same name alone`() = runBlocking {
        stream()
        val latch = CountDownLatch(1)
        exporter.blockingGate = latch

        manager.streamCompleted(1)
        assertTrue("export never started", exporter.exportEntered.await(10, TimeUnit.SECONDS))
        // While the export runs, another download finishes under the name this save picked when it began.
        val partial = exporter.exports.single()
        val other = File(partial.path.removeSuffix(".saving")).apply { writeBytes(ByteArray(77)) }

        manager.pauseDownload(1)
        latch.countDown()

        assertTrue(awaitUntil { task().state == DownloadState.COMPLETED && task().saveNote != null })
        assertTrue("another download's file was deleted", other.isFile)
        assertEquals(77L, other.length())
        assertFalse(partial.exists())
    }

    @Test
    fun `stopping after MP4 has committed does not overwrite it with keepInCache`() = runBlocking {
        stream()
        holding.holdId = 1

        manager.streamCompleted(1)
        withTimeout(10_000) { holding.held.await() }

        // Committed in memory (COMPLETED + filePath), still awaiting persist(id): pause/cancel must not revert to cache.
        manager.pauseDownload(1)
        manager.cancelDownload(1)
        holding.gate.complete(Unit)

        assertTrue(awaitUntil { exporter.removed.toList() == listOf(1L) })
        manager.drainBackgroundWork()
        val saved = task()
        assertEquals(DownloadState.COMPLETED, saved.state)
        assertNotNull(saved.filePath)
        assertNull("must not falsely report stream is still in cache", saved.saveNote)
        assertEquals(saved.filePath, dao.getById(1)!!.filePath)
    }

    @Test
    fun `double pause during streamCompleted export never leaves stream PAUSED in memory or Room`() = runBlocking {
        stream()
        val latch = CountDownLatch(1)
        exporter.blockingGate = latch

        manager.streamCompleted(1)
        assertTrue("export never started", exporter.exportEntered.await(10, TimeUnit.SECONDS))

        // First pause begins unwinding; second pause arrives while export is still blocked in teardown.
        manager.pauseDownload(1)
        manager.pauseDownload(1)
        assertFalse(
            "second pause must not flip task to PAUSED while export is stopping",
            task().state == DownloadState.PAUSED,
        )

        latch.countDown()
        assertTrue(awaitUntil { task().state == DownloadState.COMPLETED && task().saveNote != null })
        manager.drainBackgroundWork()

        assertEquals(DownloadState.COMPLETED, task().state)
        assertNull(task().filePath)
        assertTrue(task().canSaveAsFile)
        assertEquals(DownloadState.COMPLETED, dao.getById(1)!!.state)
    }

    @Test
    fun `double cancel during manual saveAsFile never leaves stream CANCELLED in memory or Room`() = runBlocking {
        stream(state = DownloadState.COMPLETED)
        val latch = CountDownLatch(1)
        exporter.blockingGate = latch

        manager.saveAsFile(1)
        assertTrue("export never started", exporter.exportEntered.await(10, TimeUnit.SECONDS))

        // First cancel begins unwinding; second cancel arrives while export is still blocked in teardown.
        manager.cancelDownload(1)
        manager.cancelDownload(1)
        assertFalse(
            "second cancel must not flip task to CANCELLED while export is stopping",
            task().state == DownloadState.CANCELLED,
        )

        latch.countDown()
        assertTrue(awaitUntil { task().state == DownloadState.COMPLETED && task().saveNote != null })
        manager.drainBackgroundWork()

        assertEquals(DownloadState.COMPLETED, task().state)
        assertNull(task().filePath)
        assertTrue(task().canSaveAsFile)
        assertEquals(DownloadState.COMPLETED, dao.getById(1)!!.state)
    }

    @Test
    fun `stop followed by immediate saveAsFile retry waits for unwind and isolates partial files`() = runBlocking {
        stream(state = DownloadState.COMPLETED)
        val firstEntered = CountDownLatch(1)
        val firstRelease = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val customExporter = object : StreamExporter {
            val partials = CopyOnWriteArrayList<File>()
            val removed = CopyOnWriteArrayList<Long>()
            val active = java.util.concurrent.atomic.AtomicInteger(0)
            val maxActive = java.util.concurrent.atomic.AtomicInteger(0)

            override fun cachedBytes(taskId: Long): Long = 5_000_000L

            override suspend fun export(taskId: Long, output: File, onProgress: (Float) -> Unit): StreamExport {
                val now = active.incrementAndGet()
                maxActive.accumulateAndGet(now, ::maxOf)
                try {
                    partials += output
                    val n = calls.incrementAndGet()
                    output.writeBytes(ByteArray(1000 + n))
                    onProgress(0.5f)
                    if (n == 1) {
                        firstEntered.countDown()
                        firstRelease.await(10, TimeUnit.SECONDS)
                        throw kotlinx.coroutines.CancellationException("stopped")
                    } else {
                        secondEntered.countDown()
                        onProgress(1f)
                        return StreamExport(hasVideo = true, reencoded = false)
                    }
                } finally {
                    active.decrementAndGet()
                }
            }

            override fun removeCached(taskId: Long) {
                removed += taskId
            }
        }
        manager.drainBackgroundWork()
        manager = DownloadManager(context, holding, eventLog = eventLog, freeBytes = { freeSpace }, streamExporter = customExporter)
        manager.restore()

        manager.saveAsFile(1)
        assertTrue("first export never started", firstEntered.await(10, TimeUnit.SECONDS))

        // Stop, then immediately tap Save as MP4 again before first export unwinds.
        manager.pauseDownload(1)
        manager.saveAsFile(1)
        assertEquals("second export must not overlap first while unwinding", 1, calls.get())

        firstRelease.countDown()
        assertTrue("second export never started after unwind", secondEntered.await(10, TimeUnit.SECONDS))
        assertTrue(awaitUntil { task().state == DownloadState.COMPLETED && task().filePath != null })

        assertEquals("at most one active exporter per task", 1, customExporter.maxActive.get())
        assertEquals(2, customExporter.partials.size)
        assertTrue(
            "each export must write to a unique partial file: ${customExporter.partials}",
            customExporter.partials[0].name != customExporter.partials[1].name,
        )
        assertTrue(File(task().filePath!!).isFile)
        assertTrue(awaitUntil { customExporter.removed.toList() == listOf(1L) })
    }

    @Test
    fun `deleting a stream does not erase a sibling stream's numbered partial file`() = runBlocking {
        val saveDir = File(context.filesDir, "downloads")
        val sibling1 = DownloadTask(
            id = 1,
            url = "https://cdn.example/show1/master.m3u8",
            pageUrl = "https://cdn.example/show1",
            fileName = "Show.mp4",
            mimeType = "application/x-mpegURL",
            state = DownloadState.COMPLETED,
            downloadedBytes = 5_000_000,
            title = "Show",
        )
        val sibling2 = sibling1.copy(
            id = 2,
            url = "https://cdn.example/show2/master.m3u8",
            pageUrl = "https://cdn.example/show2",
        )
        dao.insert(DownloadEntity.fromTask(sibling1))
        dao.insert(DownloadEntity.fromTask(sibling2))
        manager.restore()

        // Simulate another stream's numbered partial file (e.g. Show (2).mp4.saving).
        val siblingNumberedPartial = File(saveDir, "Show (2).mp4.saving").apply { writeBytes(ByteArray(99)) }
        assertTrue(siblingNumberedPartial.isFile)

        manager.deleteTask(1)
        assertTrue(awaitUntil { manager.downloads.value.size == 1 })
        manager.drainBackgroundWork()

        assertTrue(
            "deleting stream 1 must not sweep numbered sibling partial file Show (2).mp4.saving",
            siblingNumberedPartial.isFile,
        )
    }

    @Test
    fun `restore sweeps both legacy and task-scoped orphaned saving files`() = runBlocking {
        val saveDir = File(context.filesDir, "downloads")
        val legacy = File(saveDir, "OldCrash.mp4.saving").apply { writeBytes(ByteArray(16)) }
        val scoped = File(saveDir, "NewCrash.task-42-7.mp4.saving").apply { writeBytes(ByteArray(16)) }
        val freshManager = DownloadManager(context, holding, eventLog = eventLog, freeBytes = { freeSpace }, streamExporter = exporter)
        freshManager.restore()
        assertFalse("legacy *.mp4.saving must be swept on restore", legacy.exists())
        assertFalse("task-scoped *.mp4.saving must be swept on restore", scoped.exists())
        freshManager.drainBackgroundWork()
    }

    @Test
    fun `deleting during SavingAsMp4 waits for export teardown before deleting cached stream and exact partial file`() = runBlocking {
        stream()
        val exportEntered = CountDownLatch(1)
        val releaseExport = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        var partialFile: File? = null
        val customExporter = object : StreamExporter {
            override fun cachedBytes(taskId: Long): Long = 5_000_000L
            override suspend fun export(taskId: Long, output: File, onProgress: (Float) -> Unit): StreamExport {
                partialFile = output
                output.writeBytes(ByteArray(256))
                onProgress(0.4f)
                exportEntered.countDown()
                releaseExport.await(10, TimeUnit.SECONDS)
                events += "export-exited"
                throw kotlinx.coroutines.CancellationException("deleted")
            }
            override fun removeCached(taskId: Long) = Unit
        }
        manager.drainBackgroundWork()
        manager = DownloadManager(context, holding, eventLog = eventLog, freeBytes = { freeSpace }, streamExporter = customExporter)
        manager.onDeleteStream = { id -> if (id == 1L) events += "delete-stream" }
        manager.restore()

        manager.streamCompleted(1)
        assertTrue("export never started", exportEntered.await(10, TimeUnit.SECONDS))

        manager.deleteTask(1)
        assertTrue("deleted task should leave _downloads immediately", awaitUntil { manager.downloads.value.isEmpty() })
        assertFalse("deleteStream must wait for export teardown", "delete-stream" in events)
        assertTrue("partial file should remain until export unwinds", partialFile!!.isFile)

        releaseExport.countDown()
        assertTrue(awaitUntil { "delete-stream" in events })
        manager.drainBackgroundWork()

        assertEquals(listOf("export-exited", "delete-stream"), events.toList())
        assertFalse("exact partial file must be deleted after export unwinds", partialFile.exists())
    }

    @Test
    fun `late onProgress callback after stop does not overwrite COMPLETED state`() = runBlocking {
        stream(state = DownloadState.COMPLETED)
        val exportEntered = CountDownLatch(1)
        val releaseExport = CountDownLatch(1)
        var capturedProgress: ((Float) -> Unit)? = null
        val customExporter = object : StreamExporter {
            override fun cachedBytes(taskId: Long): Long = 5_000_000L
            override suspend fun export(taskId: Long, output: File, onProgress: (Float) -> Unit): StreamExport {
                capturedProgress = onProgress
                output.writeBytes(ByteArray(128))
                onProgress(0.25f)
                exportEntered.countDown()
                releaseExport.await(10, TimeUnit.SECONDS)
                onProgress(0.9f)
                throw kotlinx.coroutines.CancellationException("stopped")
            }
            override fun removeCached(taskId: Long) = Unit
        }
        manager.drainBackgroundWork()
        manager = DownloadManager(context, holding, eventLog = eventLog, freeBytes = { freeSpace }, streamExporter = customExporter)
        manager.restore()

        manager.saveAsFile(1)
        assertTrue("export never started", exportEntered.await(10, TimeUnit.SECONDS))

        manager.pauseDownload(1)
        // Fire stale progress while STOPPING — must be ignored by ownership/phase check.
        capturedProgress!!.invoke(0.8f)
        assertEquals(DownloadStep.SavingAsMp4(0.25f), task().step)

        releaseExport.countDown()
        assertTrue(awaitUntil { task().state == DownloadState.COMPLETED && task().saveNote != null })
        // Fire stale progress after stop settled — must not resurrect SavingAsMp4.
        capturedProgress.invoke(0.95f)
        assertEquals(DownloadState.COMPLETED, task().state)
        assertNull(task().step)
    }
}
