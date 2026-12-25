package com.chaya.app.download

import android.content.Context
import androidx.room.Room
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.DownloadEntity
import com.chaya.app.downloads.finishedDetails
import com.chaya.app.downloads.progressOf
import com.chaya.app.library.LibraryItem
import com.chaya.app.library.libraryItems
import com.chaya.app.torrent.FakeTorrents
import com.chaya.app.torrent.LibtorrentDownloader
import com.chaya.app.torrent.NativeLibrary
import com.chaya.app.torrent.Sharer
import com.chaya.app.torrent.TorrentDownloader
import com.chaya.app.torrent.TorrentException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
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
import java.util.zip.ZipFile
import kotlin.random.Random

/** Torrents among the downloads: started, stopped, gone on with, removed, and what their files become. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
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

    private fun manager(torrents: TorrentDownloader = this.torrents, exporter: GalleryExporter = Kept): DownloadManager =
        DownloadManager(
            context, database.downloadDao(), freeBytes = { free }, networkMonitor = monitor, torrents = torrents,
            galleryExporter = exporter,
        ).also {
            managers += it
            runBlocking { it.restore() }
        }

    private object Kept : GalleryExporter {
        override suspend fun export(file: File, displayName: String, mimeType: String): String? = null
        override fun delete(uri: String) = Unit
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

    private companion object {
        const val FILM = "magnet:?xt=urn:btih:abababababababababababababababababababab&dn=A+Film"
        const val ALBUM = "magnet:?xt=urn:btih:cdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd&dn=Trip+photos"
    }
}
