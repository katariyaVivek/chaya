package com.chaya.app.torrent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/** A torrent really downloaded, from a second copy of the library on this computer. */
class LibtorrentDownloaderTest {
    @get:Rule
    val temp = TemporaryFolder()
    private val open = mutableListOf<Sharer>()
    private lateinit var downloader: LibtorrentDownloader

    @Before
    fun setUp() {
        NativeLibrary.load()
        downloader = LibtorrentDownloader(openInternet = false, lookEveryMillis = 20)
    }

    @After
    fun tearDown() = open.forEach(Sharer::close)

    private fun share(content: File, bytesASecond: Int = 0) = Sharer(content, bytesASecond).also(open::add)

    private fun file(path: String, size: Int): File =
        File(temp.root, path).apply { parentFile!!.mkdirs(); writeBytes(Random(size).nextBytes(size)) }

    /** What was told of a download. */
    private inner class Heard(private val onFound: (Long) -> Unit = {}) : TorrentDownloader.Listener {
        val ended = CompletableDeferred<Throwable?>()
        val found = CopyOnWriteArrayList<Long>()
        val here = CopyOnWriteArrayList<Long>()
        val bytes = CopyOnWriteArrayList<Long>()

        /** Whether Chaya was still a sharer when it said that the files are whole. */
        @Volatile
        var onlineAtEnd: Boolean? = null

        override fun found(name: String, totalBytes: Long, hereBytes: Long) {
            found += totalBytes
            here += hereBytes
            onFound(totalBytes)
        }

        override fun progress(downloadedBytes: Long, totalBytes: Long?, people: Int) {
            bytes += downloadedBytes
        }

        override fun finished() {
            onlineAtEnd = downloader.isOnline
            ended.complete(null)
        }

        override fun failed(error: Throwable) {
            ended.complete(error)
        }

        suspend fun end(): Throwable? = withTimeout(30_000) { ended.await() }
    }

    private suspend fun until(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (!done()) {
            assertTrue("never: $what", System.currentTimeMillis() < deadline)
            kotlinx.coroutines.delay(10)
        }
    }

    @Test
    fun `every file arrives whole, folders and all, and nothing is shared once it is done`() = runBlocking {
        val one = file("Album/01 One.mp3", 300_000)
        val two = file("Album/disc 2/02 Two.mp3", 70_001)
        val sharer = share(one.parentFile!!)
        val folder = temp.newFolder()
        val heard = Heard()
        downloader.start(1, sharer.magnet, folder, heard)

        assertEquals(null, heard.end())
        val files = TorrentDownloader.filesIn(folder)
        assertArrayEquals(one.readBytes(), File(files, "Album/01 One.mp3").readBytes())
        assertArrayEquals(two.readBytes(), File(files, "Album/disc 2/02 Two.mp3").readBytes())
        assertEquals(listOf(370_001L), heard.found)
        assertEquals("no longer reachable when it says it is done", false, heard.onlineAtEnd)
        until("the sharer is alone again") { sharer.peers == 0 }
    }

    @Test
    fun `stopped, it goes on from what it has, without asking what the torrent is again`() = runBlocking {
        val film = file("Film.mp4", 2_000_000)
        val slow = share(film, bytesASecond = 400_000)
        val folder = temp.newFolder()
        val first = Heard()
        downloader.start(1, slow.magnet, folder, first)
        until("some of it is here") { (first.bytes.lastOrNull() ?: 0) > 300_000 }
        downloader.stop(1).join()
        assertFalse("nobody is served while it is paused", downloader.isOnline)
        assertFalse(first.ended.isCompleted)
        val had = first.bytes.last()

        val again = Heard()
        downloader.start(1, slow.magnet, folder, again)
        until("it goes on") { again.bytes.isNotEmpty() }
        assertTrue("${again.bytes.first()} of $had", again.bytes.first() >= had - 64 * 1024)
        assertTrue("here: ${again.here} of $had", again.here.single() >= had - 64 * 1024)
        assertEquals(null, again.end())
        assertArrayEquals(film.readBytes(), File(TorrentDownloader.filesIn(folder), "Film.mp4").readBytes())
    }

    @Test
    fun `gone on with, it asks those its link names, whoever it knew before`() = runBlocking {
        val film = file("Film.mp4", 1_000_000)
        val gone = share(film, bytesASecond = 400_000)
        val folder = temp.newFolder()
        val first = Heard()
        downloader.start(1, gone.magnet, folder, first)
        until("some of it is here") { (first.bytes.lastOrNull() ?: 0) > 100_000 }
        downloader.stop(1).join()
        gone.close()
        open.remove(gone)

        val again = Heard()
        downloader.start(1, share(film).magnet, folder, again)
        assertEquals(null, again.end())
        assertArrayEquals(film.readBytes(), File(TorrentDownloader.filesIn(folder), "Film.mp4").readBytes())
    }

    @Test
    fun `without what it wrote down, it checks the files that are there and fetches the rest`() = runBlocking {
        val film = file("Film.mp4", 500_000)
        val sharer = share(film)
        val folder = temp.newFolder()
        val half = film.readBytes().copyOf(250_000)
        File(TorrentDownloader.filesIn(folder).apply { mkdirs() }, "Film.mp4").writeBytes(half)
        TorrentDownloader.resumeFileIn(folder).writeText("not what it was")
        val heard = Heard()
        downloader.start(1, sharer.magnet, folder, heard)
        assertEquals(null, heard.end())
        assertArrayEquals(film.readBytes(), File(TorrentDownloader.filesIn(folder), "Film.mp4").readBytes())
    }

    @Test
    fun `without what it wrote down, it says how much is here once the files are checked`() = runBlocking {
        val film = file("Film.mp4", 40_000_000)
        val folder = temp.newFolder()
        File(TorrentDownloader.filesIn(folder).apply { mkdirs() }, "Film.mp4").writeBytes(film.readBytes().copyOf(32_000_000))
        val heard = Heard()
        downloader.start(1, share(film).magnet, folder, heard)
        assertEquals(null, heard.end())
        assertTrue("here: ${heard.here}", heard.here.single() >= 31_000_000)
    }

    @Test
    fun `one finishing leaves another going`() = runBlocking {
        val small = share(file("small.bin", 50_000))
        val big = share(file("big.bin", 1_500_000), bytesASecond = 500_000)
        val one = Heard()
        val two = Heard()
        downloader.start(1, big.magnet, temp.newFolder(), one)
        downloader.start(2, small.magnet, temp.newFolder(), two)
        assertEquals(null, two.end())
        assertEquals("the other still needs it", true, two.onlineAtEnd)
        assertEquals(null, one.end())
        assertEquals(false, one.onlineAtEnd)
    }

    @Test
    fun `removed and added again at once, it is not taken for the one that is going`() = runBlocking {
        val film = file("Film.mp4", 1_000_000)
        val sharer = share(film, bytesASecond = 400_000)
        val removed = Heard()
        downloader.start(1, sharer.magnet, temp.newFolder(), removed)
        until("some of it is here") { (removed.bytes.lastOrNull() ?: 0) > 100_000 }
        downloader.stop(1)
        val added = Heard()
        val folder = temp.newFolder()
        downloader.start(2, sharer.magnet, folder, added)
        assertEquals(null, added.end())
        assertArrayEquals(film.readBytes(), File(TorrentDownloader.filesIn(folder), "Film.mp4").readBytes())
        assertFalse(removed.ended.isCompleted)
    }

    @Test
    fun `no room for it ends it before anything is fetched`() = runBlocking {
        val sharer = share(file("Film.mp4", 500_000))
        val folder = temp.newFolder()
        val heard = Heard(onFound = { throw IOException("No space left on device") })
        downloader.start(1, sharer.magnet, folder, heard)
        assertEquals("No space left on device", heard.end()?.message)
        assertFalse(downloader.isOnline)
    }

    @Test
    fun `a link that is not a torrent's, and a torrent nobody shares`() = runBlocking {
        val bad = Heard()
        downloader.start(1, "magnet:?dn=nothing", temp.newFolder(), bad)
        assertTrue("${bad.end()}", bad.end() is TorrentException)

        val alone = Heard()
        downloader.start(2, "magnet:?xt=urn:btih:${"ab".repeat(20)}", temp.newFolder(), alone)
        until("it is looking") { alone.bytes.size > 3 }
        assertTrue(alone.found.isEmpty())
        downloader.stop(2).join()
        assertFalse(alone.ended.isCompleted)
        assertFalse(downloader.isOnline)
    }
}
