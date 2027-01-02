package com.chaya.app.download

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.DownloadEntity
import com.chaya.app.download.DownloadNotification.formatFileSize
import com.chaya.app.downloads.finishedDetails
import com.chaya.app.downloads.progressOf
import com.chaya.app.library.LibraryItem
import com.chaya.app.library.libraryItems
import com.chaya.app.parts.LibtorrentPart
import com.chaya.app.parts.PartFetchException
import com.chaya.app.parts.TorrentPartProvider
import com.chaya.app.torrent.FakeTorrents
import com.chaya.app.torrent.LibtorrentDownloader
import com.chaya.app.torrent.NativeLibrary
import com.chaya.app.torrent.Sharer
import com.chaya.app.torrent.TorrentDownloader
import com.chaya.app.torrent.TorrentException
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import kotlin.random.Random

/** Torrents among the downloads: started, stopped, gone on with, removed, and what their files become. */
@RunWith(RobolectricTestRunner::class)
// Not Chaya's own application: its start-up runs a second DownloadManager, which tidies the same folder
@Config(sdk = [35], application = Application::class)
class DownloadManagerTorrentTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var database: ChayaDatabase
    private val torrents = FakeTorrents()
    private val managers = mutableListOf<DownloadManager>()
    private val online = MutableStateFlow(true)
    private var free = Long.MAX_VALUE
    private val monitor = object : NetworkMonitor {
        override val isOnline = online
    }

    @Before
    fun setUp() {
        File(context.filesDir, "downloads").deleteRecursively()
        database = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        // A write that finds the database closed fails whichever test runs next
        runBlocking { managers.forEach { it.drainBackgroundWork() } }
        database.close()
    }

    private fun manager(
        torrents: TorrentDownloader = this.torrents,
        exporter: GalleryExporter = Kept,
        torrentPart: TorrentPartProvider? = null,
    ): DownloadManager =
        DownloadManager(
            context, database.downloadDao(), freeBytes = { free }, networkMonitor = monitor, torrents = torrents,
            galleryExporter = exporter, torrentPart = torrentPart,
        ).also {
            managers += it
            runBlocking { it.restore() }
        }

    private object Kept : GalleryExporter {
        override suspend fun export(file: File, displayName: String, mimeType: String): String? = null
        override fun delete(uri: String) = Unit
    }

    private class RecordingGalleryExporter : GalleryExporter {
        data class ExportCall(val file: File, val displayName: String, val mimeType: String, val uri: String)

        private val nextId = AtomicInteger()
        val exports = CopyOnWriteArrayList<ExportCall>()
        val deleted = CopyOnWriteArrayList<String>()

        @Volatile
        private var gate: CountDownLatch? = null

        @Volatile
        private var started = CountDownLatch(1)

        fun hold(expectedStarts: Int = 1) {
            started = CountDownLatch(expectedStarts)
            gate = CountDownLatch(1)
        }

        fun awaitStarted() {
            assertTrue("gallery export never started", started.await(10, TimeUnit.SECONDS))
        }

        fun release() {
            gate?.countDown()
        }

        override suspend fun export(file: File, displayName: String, mimeType: String): String {
            val uri = "content://media/external/file/${nextId.incrementAndGet()}"
            exports += ExportCall(file, displayName, mimeType, uri)
            started.countDown()
            gate?.let { assertTrue("gallery export gate never released", it.await(10, TimeUnit.SECONDS)) }
            return uri
        }

        override fun delete(uri: String) {
            deleted += uri
        }
    }

    private suspend fun until(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (!done()) {
            assertTrue("never: $what", System.currentTimeMillis() < deadline)
            delay(10)
        }
    }

    private suspend fun DownloadManager.startOne(magnet: String = FILM): FakeTorrents.Run {
        val before = torrents.runs.size
        startTorrent(magnet)
        until("it starts") { torrents.runs.size > before }
        return torrents.runs.last()
    }

    private fun DownloadManager.only(): DownloadTask = downloads.value.single()
    private suspend fun stored() = database.downloadDao().getAllOnce().map(DownloadEntity::toTask)

    @Test
    fun `a torrent from people who share it is in the Library as its file`() = runBlocking {
        NativeLibrary.load()
        val film = temp.newFile("Big Film.mp4").apply { writeBytes(Random(7).nextBytes(400_000)) }
        Sharer(film).use { sharer ->
            val manager = manager(LibtorrentDownloader(openInternet = false, lookEveryMillis = 20))
            manager.startTorrent(sharer.magnet)
            until("it is saved") { manager.downloads.value.singleOrNull()?.state == DownloadState.COMPLETED }
            val task = manager.only()
            assertArrayEquals(film.readBytes(), File(task.filePath!!).readBytes())
            assertEquals("Big Film" to 400_000L, task.title to task.totalBytes)
            until("it is stored") { runBlocking { stored().single().state == DownloadState.COMPLETED } }
            assertEquals(task.filePath, stored().single().filePath)
        }
    }

    @Test
    fun `its card says who it comes from, and that it is looking when nobody is there`() = runBlocking {
        val manager = manager()
        val run = manager.startOne()
        assertEquals("Finding people who share it", progressOf(manager.only()).label)
        run.listener.found("Film", 1000, 0)
        run.listener.progress(250, 1000, people = 5)
        assertEquals("From 5 people · 25%", progressOf(manager.only()).label)
        run.listener.progress(250, 1000, people = 0)
        assertEquals("Finding people who share it", progressOf(manager.only()).label)
        assertEquals(0.25f, progressOf(manager.only()).fraction)
    }

    @Test
    fun `paused it stops, and resumed it goes on in the same folder, and what comes late changes nothing`() = runBlocking {
        val manager = manager()
        val run = manager.startOne()
        run.listener.found("Film", 1000, 0)
        run.listener.progress(400, 1000, people = 2)
        manager.pauseDownload(run.id)
        assertEquals(listOf(run.id), torrents.stopped)
        run.listener.progress(900, 1000, people = 2)
        run.listener.failed(TorrentException("late"))
        run.write("Film.mp4")
        run.listener.finished()
        assertEquals(DownloadState.PAUSED to 400L, manager.only().state to manager.only().downloadedBytes)

        manager.resumeDownload(run.id)
        until("it goes on") { torrents.runs.size == 2 }
        assertEquals(run.folder, torrents.runs[1].folder)
        assertEquals(DownloadState.DOWNLOADING, manager.only().state)
        torrents.runs[1].listener.finished()
        assertEquals(DownloadState.COMPLETED, manager.only().state)
    }

    @Test
    fun `after a restart it goes on where it was`() = runBlocking {
        val first = manager().startOne()
        val manager = manager()
        assertEquals(DownloadState.PAUSED, manager.only().state)
        manager.resumeDownload(first.id)
        until("it goes on") { torrents.runs.size == 2 }
        assertEquals(first.folder to first.magnet, torrents.runs[1].folder to torrents.runs[1].magnet)
    }

    @Test
    fun `one that fails can be tried again`() = runBlocking {
        val manager = manager()
        val run = manager.startOne()
        run.listener.failed(TorrentException("the disk is odd"))
        assertEquals(DownloadState.FAILED, manager.only().state)
        assertTrue(manager.only().canTryAgain)
        manager.resumeDownload(run.id)
        until("it goes on") { torrents.runs.size == 2 }
    }

    @Test
    fun `the same torrent tapped twice is there once, and tapped while paused it goes on`() = runBlocking {
        val manager = manager()
        val run = manager.startOne()
        manager.startTorrent(FILM.uppercase().replace("MAGNET", "magnet") + "&tr=other")
        manager.drainBackgroundWork()
        assertEquals(1, torrents.runs.size)
        manager.pauseDownload(run.id)
        manager.startOne()
        assertEquals(run.id, torrents.runs[1].id)
        assertEquals(1, manager.downloads.value.size)
    }

    @Test
    fun `without a connection it waits, whether it was lost on the way or not there at the start`() = runBlocking {
        val manager = manager()
        manager.startOne()
        online.value = false
        until("it waits") { torrents.stopped.isNotEmpty() }
        assertEquals(DownloadState.WAITING_FOR_NETWORK, manager.only().state)
        online.value = true
        until("it goes on") { torrents.runs.size == 2 && manager.only().state == DownloadState.DOWNLOADING }

        online.value = false
        until("it waits again") { manager.only().state == DownloadState.WAITING_FOR_NETWORK }
        manager.startTorrent(ALBUM)
        until("the new one waits too") { manager.downloads.value.count { it.state == DownloadState.WAITING_FOR_NETWORK } == 2 }
        assertEquals(2, torrents.runs.size)
        online.value = true
        until("both go on") { torrents.runs.size == 4 }
    }

    @Test
    fun `one too large for the phone says so, counting what is here already`() = runBlocking {
        val manager = manager()
        val run = manager.startOne()
        free = 100_000_000
        val refused = runCatching { run.listener.found("Film", 90_000_000, 0) }.exceptionOrNull()!!
        run.listener.failed(refused)
        assertEquals(DownloadError.StorageFull, manager.only().error)
        run.listener.found("Film", 40_000_000, 0)
    }

    @Test
    fun `one closed by Android on the way needs room only for what is not here, though its row says nothing is`() = runBlocking {
        manager().startOne()
        val manager = manager()
        assertEquals(0L, manager.only().downloadedBytes)
        free = 100_000_000
        manager.resumeDownload(manager.only().id)
        until("it goes on") { torrents.runs.size == 2 }
        // Throws when there is no room
        torrents.runs.last().listener.found("Film", 5_000_000_000, 4_990_000_000)
    }

    @Test
    fun `several files are each in the Library, the largest first, all or none of them stored`() = runBlocking {
        val manager = manager()
        val run = manager.startOne()
        run.write("Film/readme.txt", 5)
        run.write("Film/Film.mkv", 500)
        run.write("Film/.abc.parts", 50)
        TorrentDownloader.resumeFileIn(run.folder).writeText("x")
        run.listener.finished()
        val tasks = manager.downloads.value
        assertEquals(listOf("Film.mkv", "readme.txt"), tasks.map { it.fileName })
        assertEquals(run.id, tasks.first().id)
        assertTrue(tasks.all { it.state == DownloadState.COMPLETED && it.groupKey == null && File(it.filePath!!).isFile })
        until("they are stored") { runBlocking { stored().count { it.state == DownloadState.COMPLETED } == 2 } }
        manager.drainBackgroundWork()
        assertFalse(TorrentDownloader.resumeFileIn(run.folder).exists())
        assertEquals("Torrent · 500 B", finishedDetails(tasks.first()))
    }

    @Test
    fun `pictures alone are one album, in their order`() = runBlocking {
        val manager = manager()
        val run = manager.startOne(ALBUM)
        run.write("Trip/2.jpg", 500)
        run.write("Trip/1.jpg", 5)
        run.listener.finished()
        val item = libraryItems(manager.downloads.value).single() as LibraryItem.Post
        assertEquals("Trip photos", item.title)
        assertEquals(listOf("1.jpg", "2.jpg"), item.tasks.map { it.fileName })
    }

    @Test
    fun `very many files are one ZIP, made again if it was stopped on the way`() = runBlocking {
        val manager = manager()
        val run = manager.startOne()
        repeat(150) { run.write("Program/lib/$it.dat") }
        manager.onArchivePackWriting = { manager.pauseDownload(run.id) }
        run.listener.finished()
        manager.drainBackgroundWork()
        assertEquals(DownloadState.PAUSED, manager.only().state)

        manager.onArchivePackWriting = {}
        manager.resumeDownload(run.id)
        until("it goes on") { torrents.runs.size == 2 }
        torrents.runs[1].listener.finished()
        until("it is packed") { manager.only().state == DownloadState.COMPLETED }
        manager.drainBackgroundWork()
        val zip = manager.only()
        assertEquals("A Film.zip" to DownloadManager.ARCHIVE_MIME, zip.fileName to zip.mimeType)
        ZipFile(zip.filePath!!).use { assertEquals(150, it.size()); assertTrue(it.getEntry("Program/lib/7.dat") != null) }
        assertEquals(listOf("A Film.zip"), run.folder.list()!!.toList())
        manager.deleteTask(zip.id)
        until("the folder goes") { !run.folder.exists() }
    }

    @Test
    fun `removed on the way, it stops and nothing of it is left`() = runBlocking {
        val manager = manager()
        val run = manager.startOne()
        run.write("Film.mp4")
        manager.deleteTask(run.id)
        until("the folder goes") { !run.folder.exists() }
        assertEquals(listOf(run.id), torrents.stopped)
        run.listener.finished()
        manager.drainBackgroundWork()
        assertTrue(manager.downloads.value.isEmpty() && stored().isEmpty())
    }

    @Test
    fun `one file removed leaves the others, and the last takes the folder`() = runBlocking {
        val manager = manager()
        val run = manager.startOne()
        val film = run.write("Film/Film.mkv", 500)
        val notes = run.write("Film/notes.txt", 5)
        run.listener.finished()
        val (one, two) = manager.downloads.value
        manager.drainBackgroundWork()
        manager.deleteTask(one.id)
        until("it goes") { !film.exists() }
        manager.drainBackgroundWork()
        assertTrue(notes.exists())
        assertEquals(listOf(two.id), stored().map { it.id })
        manager.deleteTask(two.id)
        until("the folder goes") { !run.folder.exists() }
    }

    @Test
    fun `removed as it finishes, its row does not come back`() = runBlocking {
        val manager = manager()
        val run = manager.startOne()
        run.write("Film/Film.mkv", 500)
        run.write("Film/notes.txt", 5)
        run.listener.finished()
        manager.downloads.value.forEach { manager.deleteTask(it.id) }
        manager.drainBackgroundWork()
        assertTrue(stored().isEmpty())
        assertFalse(run.folder.exists())
    }

    @Test
    fun `it is announced once, not for each of its files`() = runBlocking {
        val notices = CompletionNotices(appStartedAt = 0)
        val manager = manager()
        val run = manager.startOne()
        notices.toAnnounce(manager.downloads.value)
        run.write("a.mkv", 9)
        run.write("b.txt", 1)
        run.listener.finished()
        assertEquals(listOf("a.mkv"), notices.toAnnounce(manager.downloads.value).map { it.fileName })
    }

    @Test
    fun `a name that looks like a stream's does not make it one`() = runBlocking {
        val manager = manager()
        val run = manager.startOne("magnet:?xt=urn:btih:${"cd".repeat(20)}&dn=index.m3u8")
        assertFalse(manager.only().isStream)
        manager.cancelDownload(run.id)
        assertEquals(DownloadState.CANCELLED, manager.only().state)
        assertEquals(listOf(run.id), torrents.stopped)
        assertNull(manager.streamDownloaderForTest())
    }

    @Test
    fun `starting a torrent below minimum free storage fails immediately without starting engine`() = runBlocking {
        free = DownloadManager.MIN_FREE_BYTES_TO_START - 1
        val manager = manager()

        manager.startTorrent(FILM)
        until("storage-full failure recorded") { manager.downloads.value.size == 1 }
        manager.drainBackgroundWork()

        assertTrue(torrents.runs.isEmpty())
        val task = manager.only()
        assertEquals(DownloadState.FAILED, task.state)
        assertEquals(DownloadError.StorageFull, task.error)
        val persisted = stored().single()
        assertEquals(DownloadState.FAILED, persisted.state)
        assertEquals(DownloadError.StorageFull, persisted.error)
    }

    @Test
    fun `finishing a torrent with no regular files fails cleanly and exports nothing`() = runBlocking {
        val exporter = RecordingGalleryExporter()
        val manager = manager(exporter = exporter)

        val emptyRun = manager.startOne(FILM)
        emptyRun.listener.finished()
        manager.drainBackgroundWork()

        val emptyTask = manager.only()
        assertEquals(DownloadState.FAILED, emptyTask.state)
        val emptyError = emptyTask.error as DownloadError.Unknown
        assertTrue(emptyError.cause is TorrentException)
        assertEquals("There was nothing to save", emptyError.cause.message)
        assertEquals(DownloadState.FAILED, stored().single().state)
        assertTrue(exporter.exports.isEmpty())

        val outside = temp.newFolder("private-secret")
        val secretFile = File(outside, "secret.txt").apply { writeText("private") }
        val symlinkRun = manager.startOne(ALBUM)
        val filesDir = TorrentDownloader.filesIn(symlinkRun.folder).apply { mkdirs() }
        Files.createSymbolicLink(File(filesDir, "secret.txt").toPath(), secretFile.toPath())
        Files.createSymbolicLink(File(filesDir, "outside").toPath(), outside.toPath())
        symlinkRun.write(".hidden.parts", 32)
        symlinkRun.listener.finished()
        manager.drainBackgroundWork()

        val symlinkTask = manager.downloads.value.single { it.id == symlinkRun.id }
        assertEquals(DownloadState.FAILED, symlinkTask.state)
        val symlinkError = symlinkTask.error as DownloadError.Unknown
        assertTrue(symlinkError.cause is TorrentException)
        assertEquals("There was nothing to save", symlinkError.cause.message)
        assertEquals(DownloadState.FAILED, stored().single { it.id == symlinkRun.id }.state)
        assertTrue(exporter.exports.isEmpty())
    }

    @Test
    fun `finishing a multi-file torrent exports every file, persists URIs, and deletes them on task removal`() = runBlocking {
        val exporter = RecordingGalleryExporter()
        val manager = manager(exporter = exporter)
        val run = manager.startOne()
        run.write("Film/Film.mkv", 500)
        run.write("Film/notes.txt", 25)

        run.listener.finished()
        until("all torrent files exported") {
            manager.downloads.value.size == 2 && manager.downloads.value.all { it.exportedUri != null }
        }
        manager.drainBackgroundWork()

        val tasks = manager.downloads.value
        assertEquals(2, exporter.exports.size)
        assertEquals(setOf("Film.mkv", "notes.txt"), exporter.exports.map { it.displayName }.toSet())
        val expectedById = tasks.associate { it.id to it.exportedUri!! }
        assertEquals(exporter.exports.map { it.uri }.toSet(), expectedById.values.toSet())
        assertEquals(expectedById, stored().associate { it.id to it.exportedUri!! })

        val (first, second) = tasks
        manager.deleteTask(first.id)
        manager.drainBackgroundWork()
        assertEquals(listOf(first.exportedUri), exporter.deleted.toList())

        manager.deleteTask(second.id)
        manager.drainBackgroundWork()
        assertEquals(listOf(first.exportedUri, second.exportedUri), exporter.deleted.toList())
        assertTrue(stored().isEmpty())
    }

    @Test
    fun `deleting a completed torrent while gallery export is in flight deletes the exported URI`() = runBlocking {
        val exporter = RecordingGalleryExporter().apply { hold(expectedStarts = 1) }
        val manager = manager(exporter = exporter)
        val run = manager.startOne()
        run.write("Film/Film.mkv", 500)

        run.listener.finished()
        exporter.awaitStarted()
        val taskId = manager.only().id
        manager.deleteTask(taskId)
        exporter.release()
        manager.drainBackgroundWork()

        assertEquals(1, exporter.exports.size)
        assertEquals(listOf(exporter.exports.single().uri), exporter.deleted.toList())
        assertTrue(manager.downloads.value.isEmpty())
        assertTrue(stored().isEmpty())
        assertFalse(run.folder.exists())
    }

    @Test
    fun `deleting a torrent after pausing waits for libtorrent shutdown before removing the folder`() = runBlocking {
        assertDeleteAfterStopWaitsForFlush { manager, taskId ->
            manager.pauseDownload(taskId)
        }
    }

    @Test
    fun `deleting a torrent after cancelling waits for libtorrent shutdown before removing the folder`() = runBlocking {
        assertDeleteAfterStopWaitsForFlush { manager, taskId ->
            manager.cancelDownload(taskId)
        }
    }

    @Test
    fun `deleting a torrent after losing the network waits for libtorrent shutdown before removing the folder`() = runBlocking {
        assertDeleteAfterStopWaitsForFlush { _, _ ->
            online.value = false
        }
    }

    private suspend fun assertDeleteAfterStopWaitsForFlush(triggerStop: (DownloadManager, Long) -> Unit) {
        NativeLibrary.load()
        val film = temp.newFile("StopFlush.mp4").apply { writeBytes(Random(11).nextBytes(1_500_000)) }
        Sharer(film, bytesASecond = 400_000).use { sharer ->
            val libtorrent = LibtorrentDownloader(openInternet = false, lookEveryMillis = 20)
            val flushing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val manager = manager(libtorrent)

            manager.startTorrent(sharer.magnet)
            until("torrent starts downloading") {
                val task = manager.downloads.value.singleOrNull()
                task != null && task.state == DownloadState.DOWNLOADING && task.totalBytes != null
            }
            val task = manager.only()
            val folder = File("${task.filePath!!}.items")
            libtorrent.beforeShutdownRemove = {
                flushing.complete(Unit)
                release.await()
                // Simulate libtorrent flushing a file right before handle removal
                File(TorrentDownloader.filesIn(folder).apply { mkdirs() }, "flushed-on-stop.bin").writeText("data")
            }

            try {
                triggerStop(manager, task.id)
                withTimeout(10_000) { flushing.await() }

                manager.deleteTask(task.id)
                until("deleted row is gone from database") { runBlocking { stored().isEmpty() } }

                assertFalse(
                    "second stop() from deleteTorrent must still be awaiting the in-flight shutdown",
                    libtorrent.stop(task.id).isCompleted,
                )
                assertTrue("torrent folder must not be deleted while libtorrent is still flushing", folder.exists())
            } finally {
                release.complete(Unit)
            }
            until("torrent folder is removed cleanly after shutdown finishes") { !folder.exists() }
            manager.drainBackgroundWork()

            assertFalse(libtorrent.isOnline)
            assertTrue(manager.downloads.value.isEmpty())
            assertTrue(stored().isEmpty())
        }
    }

    @Test
    fun `full disk during torrent metadata check reports StorageFull even when shutdown resume save fails`() = runBlocking {
        NativeLibrary.load()
        val film = temp.newFile("TooBig.mp4").apply { writeBytes(Random(19).nextBytes(1_000_000)) }
        Sharer(film, bytesASecond = 200_000).use { sharer ->
            // Exact minimum space to start, so any remaining bytes exceed free storage once metadata arrives
            free = DownloadManager.MIN_FREE_BYTES_TO_START
            val libtorrent = LibtorrentDownloader(openInternet = false, lookEveryMillis = 20)
            val blockingResumeWrite = object : TorrentDownloader by libtorrent {
                override fun start(id: Long, magnet: String, folder: File, listener: TorrentDownloader.Listener) {
                    // Make shutdown resume.new write fail with IOException to ensure it never masks StorageFull
                    File(folder, "resume.new").mkdirs()
                    libtorrent.start(id, magnet, folder, listener)
                }
            }
            val manager = manager(blockingResumeWrite)

            manager.startTorrent(sharer.magnet)
            until("torrent fails with storage error") {
                manager.downloads.value.singleOrNull()?.state == DownloadState.FAILED
            }
            manager.drainBackgroundWork()

            assertEquals(DownloadError.StorageFull, manager.only().error)
            assertEquals(DownloadError.StorageFull, stored().single().error)
            assertFalse(libtorrent.isOnline)
        }
    }

    private inner class FakeTorrentPartProvider(
        @Volatile var installed: Boolean = false,
        override val downloadBytes: Long = LibtorrentPart.ARM64.jarSize,
        override val requiredFreeBytes: Long = LibtorrentPart.ARM64.requiredFreeBytes,
    ) : TorrentPartProvider {
        override val label: String = LibtorrentPart.LABEL
        val calls = AtomicInteger(0)
        private val listeners = CopyOnWriteArrayList<(Long, Long) -> Unit>()

        @Volatile
        var entered = CompletableDeferred<Unit>()

        @Volatile
        var gate: CompletableDeferred<Unit>? = null

        @Volatile
        var failWith: Throwable? = null

        fun hold() {
            entered = CompletableDeferred()
            gate = CompletableDeferred()
        }

        fun emitProgress(done: Long, total: Long = downloadBytes) {
            listeners.forEach { it(done, total) }
        }

        fun release(markInstalled: Boolean = true) {
            if (markInstalled) installed = true
            gate?.complete(Unit)
        }

        override fun isInstalledFast(): Boolean = installed

        override suspend fun ensureReady(onProgress: (Long, Long) -> Unit): File {
            calls.incrementAndGet()
            listeners.add(onProgress)
            entered.complete(Unit)
            try {
                gate?.await()
                failWith?.let { throw it }
                installed = true
                return File(temp.root, "libtorrent4j.so")
            } finally {
                listeners.remove(onProgress)
            }
        }
    }

    @Test
    fun `missing torrent part shows progress on the row and starts the torrent automatically`() = runBlocking {
        val part = FakeTorrentPartProvider().apply { hold() }
        val manager = manager(torrentPart = part)

        manager.startTorrent(FILM)
        withTimeout(10_000) { part.entered.await() }

        val initial = progressOf(manager.only())
        assertEquals("Getting what torrents need, 6 MB", initial.label)
        assertNull(initial.fraction)
        assertTrue(torrents.runs.isEmpty())

        part.emitProgress(2_610_000L, 6_210_960L)
        until("part progress shown") { progressOf(manager.only()).fraction != null }
        val mid = progressOf(manager.only())
        assertEquals("Getting what torrents need · 42%", mid.label)
        assertEquals("${formatFileSize(2_610_000L)} of ${formatFileSize(6_210_960L)}", mid.detail)

        part.release()
        until("torrent starts without tapping twice") { torrents.runs.size == 1 }
        assertEquals("Finding people who share it", progressOf(manager.only()).label)
    }

    @Test
    fun `try again, resume, and half-done restored torrent all fetch the missing part and continue`() = runBlocking {
        // 1. Half-done torrent saved by an older version before the part existed on disk.
        val beforeUpdate = manager()
        val original = beforeUpdate.startOne()
        original.listener.found("Film", 10_000, 0)
        original.listener.progress(4_000, 10_000, people = 3)
        beforeUpdate.pauseDownload(original.id)
        beforeUpdate.drainBackgroundWork()

        // 2. Updated app restores it as PAUSED, with the part missing.
        val part = FakeTorrentPartProvider().apply {
            failWith = PartFetchException.damaged(LibtorrentPart.LABEL)
        }
        val manager = manager(torrentPart = part)
        val restored = manager.only()
        assertEquals(DownloadState.PAUSED, restored.state)
        assertEquals(4_000L, restored.downloadedBytes)

        // Resume triggers part fetch; first attempt fails with corrupt part.
        manager.resumeDownload(restored.id)
        until("failed on corrupt part") { manager.only().state == DownloadState.FAILED }
        assertTrue(manager.only().canTryAgain)
        assertEquals(1, torrents.runs.size) // engine was not started yet

        // 3. Try again succeeds, fetches the part, and continues in the same folder with preserved progress.
        part.failWith = null
        manager.resumeDownload(restored.id)
        until("torrent continues in original folder") { torrents.runs.size == 2 }
        assertEquals(original.folder, torrents.runs[1].folder)
        assertEquals(4_000L, manager.only().downloadedBytes)
    }

    @Test
    fun `offline and storage-full when part is missing fail immediately with clear messages and retry`() = runBlocking {
        val part = FakeTorrentPartProvider()
        val manager = manager(torrentPart = part)

        // Offline when part is missing fails immediately instead of hanging in WAITING_FOR_NETWORK.
        online.value = false
        manager.startTorrent(FILM)
        until("fails offline") { manager.downloads.value.singleOrNull()?.state == DownloadState.FAILED }
        val offlineTask = manager.only()
        assertTrue(offlineTask.canTryAgain)
        val offlineErr = offlineTask.error as DownloadError.Listing
        assertTrue(offlineErr.message.contains("6 MB"))
        assertTrue(torrents.runs.isEmpty())

        // Storage full when part is missing reports StorageFull.
        online.value = true
        part.failWith = IOException("write failed: ENOSPC (No space left on device)")
        manager.resumeDownload(offlineTask.id)
        until("fails storage full") { manager.only().error == DownloadError.StorageFull }
        assertTrue(manager.only().canTryAgain)
        assertTrue(torrents.runs.isEmpty())
    }

    @Test
    fun `pausing, cancelling, or deleting while part is downloading stops only that torrent`() = runBlocking {
        val part = FakeTorrentPartProvider().apply { hold() }
        val manager = manager(torrentPart = part)

        manager.startTorrent(FILM)
        withTimeout(10_000) { part.entered.await() }
        val filmId = manager.downloads.value.single { it.title == "A Film" }.id

        manager.startTorrent(ALBUM)
        until("both rows waiting on part") { manager.downloads.value.size == 2 }
        val albumId = manager.downloads.value.single { it.title == "Trip photos" }.id

        // Pause the first torrent while the part is still downloading; the second stays active.
        manager.pauseDownload(filmId)
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == filmId }.state)

        // Release the part: the paused torrent stays PAUSED, while the second torrent starts.
        part.release()
        until("second torrent starts") { torrents.runs.any { it.id == albumId } }
        manager.drainBackgroundWork()
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single { it.id == filmId }.state)
        assertTrue("paused torrent must not start after wait", torrents.runs.none { it.id == filmId })

        // Now test cancel & delete during a fresh part wait.
        part.installed = false
        part.hold()
        manager.resumeDownload(filmId)
        withTimeout(10_000) { part.entered.await() }
        manager.cancelDownload(filmId)
        part.release()
        manager.drainBackgroundWork()
        assertEquals(DownloadState.CANCELLED, manager.downloads.value.single { it.id == filmId }.state)
        assertTrue(torrents.runs.none { it.id == filmId })

        part.installed = false
        part.hold()
        manager.resumeDownload(filmId)
        withTimeout(10_000) { part.entered.await() }
        manager.deleteTask(filmId)
        part.release()
        manager.drainBackgroundWork()
        assertTrue(manager.downloads.value.none { it.id == filmId })
        assertTrue(torrents.runs.none { it.id == filmId })
    }

    private companion object {
        const val FILM = "magnet:?xt=urn:btih:abababababababababababababababababababab&dn=A+Film"
        const val ALBUM = "magnet:?xt=urn:btih:cdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd&dn=Trip+photos"
    }
}
