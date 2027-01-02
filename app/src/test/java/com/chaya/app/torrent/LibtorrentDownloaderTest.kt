package com.chaya.app.torrent

import com.chaya.app.download.DownloadError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.Address
import org.libtorrent4j.TcpEndpoint
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.ip_filter
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.settings_pack
import java.io.File
import java.io.IOException
import java.net.URLEncoder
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

    @Test
    fun `openInternet blocks loopback sharer and strips private x pe peers from fresh magnet`() = runBlocking {
        val film = file("Film.mp4", 200_000)
        val sharer = share(film)
        val production = LibtorrentDownloader(openInternet = true, lookEveryMillis = 20)

        // Parameter-level filtering drops every non-public range while preserving public peers
        val mixedMagnet = sharer.magnet +
            "&x.pe=0.0.0.1:6881" +
            "&x.pe=10.0.0.1:6881" +
            "&x.pe=100.64.0.1:6881" +
            "&x.pe=169.254.1.1:6881" +
            "&x.pe=172.16.0.1:6881" +
            "&x.pe=192.168.1.1:6881" +
            "&x.pe=[::]:6881" +
            "&x.pe=[::1]:6881" +
            "&x.pe=[fc00::1]:6881" +
            "&x.pe=[fe80::1]:6881" +
            "&x.pe=[::ffff:127.0.0.1]:6881" +
            "&x.pe=[::ffff:192.168.1.1]:6881" +
            "&x.pe=198.51.100.10:6881" +
            "&x.pe=[2001:db8::1]:6881"
        val publicOnly = production.prepare(mixedMagnet, temp.newFolder()).peers().map { it.address().toString() }
        assertEquals(listOf("198.51.100.10", "2001:db8::1"), publicOnly)

        // Local test mode keeps 127.0.0.1 so Sharer tests work
        val localPeers = downloader.prepare(sharer.magnet, temp.newFolder()).peers().map { it.address().toString() }
        assertEquals(listOf("127.0.0.1"), localPeers)

        // End-to-end: openInternet = true never connects to a loopback Sharer
        val heard = Heard()
        production.start(1, sharer.magnet, temp.newFolder(), heard)
        until("production session is polling") { heard.bytes.size > 3 }
        assertTrue("should not discover metadata from loopback sharer", heard.found.isEmpty())
        assertEquals("loopback sharer should have no connected peers", 0, sharer.peers)
        production.stop(1).join()
        assertFalse(production.isOnline)
    }

    @Test
    fun `fresh magnet strips ws web seeds and never contacts an HTTP web server`() = runBlocking {
        val film = file("Film.mp4", 300_000)
        val sharer = share(film, bytesASecond = 200_000)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(Buffer().write(film.readBytes())))
            server.start()
            val webSeed = server.url("/Film.mp4").toString()
            val magnetWithSeed = sharer.magnet + "&ws=" + URLEncoder.encode(webSeed, "UTF-8")

            val prepared = downloader.prepare(magnetWithSeed, temp.newFolder())
            assertTrue("ws= web seeds should be stripped", prepared.urlSeeds.isEmpty())

            val folder = temp.newFolder()
            val heard = Heard()
            downloader.start(1, magnetWithSeed, folder, heard)
            assertEquals(null, heard.end())
            assertArrayEquals(film.readBytes(), File(TorrentDownloader.filesIn(folder), "Film.mp4").readBytes())
            assertEquals("web seed HTTP server must never be contacted", 0, server.requestCount)
        }
    }

    @Test
    fun `resumed torrent strips saved web seeds and blocks saved local peers when openInternet is true`() = runBlocking {
        val film = file("Film.mp4", 1_000_000)
        val sharer = share(film, bytesASecond = 400_000)
        val folder = temp.newFolder()

        // First run with openInternet = false saves a real resume file containing metadata and partial progress
        val first = Heard()
        downloader.start(1, sharer.magnet, folder, first)
        until("some of it is here") { (first.bytes.lastOrNull() ?: 0) > 100_000 }
        downloader.stop(1).join()
        until("the sharer is alone again") { sharer.peers == 0 }

        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(Buffer().write(film.readBytes())))
            server.start()
            val webSeed = server.url("/Film.mp4").toString()

            // Inject a saved local peer and a saved ws= web seed into the resume file (as an older app version could)
            val resumeFile = TorrentDownloader.resumeFileIn(folder)
            assertTrue("resume file should exist", resumeFile.isFile)
            val error = error_code()
            val tampered = AddTorrentParams(libtorrent.read_resume_data_ex(Vectors.bytes2byte_vector(resumeFile.readBytes()), error))
            assertEquals("reading resume file should succeed", 0, error.value())
            val sharerPort = sharer.magnet.substringAfter("x.pe=127.0.0.1:").toInt()
            tampered.urlSeeds = listOf(webSeed)
            tampered.peers(
                listOf(
                    TcpEndpoint("127.0.0.1", sharerPort),
                    TcpEndpoint("192.168.1.50", 6881),
                    TcpEndpoint("10.0.0.5", 6881),
                    TcpEndpoint("198.51.100.20", 6881),
                ),
            )
            resumeFile.writeBytes(AddTorrentParams.writeResumeDataBuf(tampered))

            val magnetWithSeed = sharer.magnet + "&ws=" + URLEncoder.encode(webSeed, "UTF-8")
            val production = LibtorrentDownloader(openInternet = true, lookEveryMillis = 20)

            // prepare() must strip both saved and magnet web seeds and non-public peers
            val prepared = production.prepare(magnetWithSeed, folder)
            assertTrue("resumed urlSeeds should be empty", prepared.urlSeeds.isEmpty())
            assertEquals(listOf("198.51.100.20"), prepared.peers().map { it.address().toString() })

            // End-to-end: resuming with openInternet = true contacts neither the loopback Sharer nor the HTTP server
            val resumed = Heard()
            production.start(2, magnetWithSeed, folder, resumed)
            until("resumed production session is polling") { resumed.bytes.size > 3 }
            assertEquals("resumed download must not reconnect to loopback sharer", 0, sharer.peers)
            assertEquals("resumed download must not contact saved web seed", 0, server.requestCount)
            production.stop(2).join()
            assertFalse(production.isOnline)

            // Meanwhile, resuming with openInternet = false still finishes via Sharer without touching the web seed
            val localResumed = Heard()
            downloader.start(3, magnetWithSeed, folder, localResumed)
            assertEquals(null, localResumed.end())
            assertArrayEquals(film.readBytes(), File(TorrentDownloader.filesIn(folder), "Film.mp4").readBytes())
            assertEquals("local resumed download must not contact web seed", 0, server.requestCount)
        }
    }

    @Test
    fun `session applies local ip filter in openInternet mode and enforces upload cap on local peers`() = runBlocking {
        val blockedFlag = ip_filter.access_flags.blocked.swigValue().toLong()
        val magnet = "magnet:?xt=urn:btih:${"cd".repeat(20)}"

        // openInternet = true: local IP filter blocks non-public IPv4, IPv6, and IPv4-mapped IPv6 ranges
        val production = LibtorrentDownloader(openInternet = true, lookEveryMillis = 20)
        val prodHeard = Heard()
        production.start(1, magnet, temp.newFolder(), prodHeard)
        try {
            until("production session is online") { production.activeSession != null }
            val session = production.activeSession!!
            val filter = session.swig().get_ip_filter()
            val shouldBlock = listOf(
                "0.0.0.0",
                "0.255.255.255",
                "10.0.0.1",
                "100.64.0.1",
                "100.127.255.254",
                "127.0.0.1",
                "169.254.1.1",
                "172.16.0.1",
                "172.31.255.254",
                "192.168.1.1",
                "::",
                "::1",
                "fc00::1",
                "fd12:3456::1",
                "fe80::1",
                "::ffff:0.0.0.1",
                "::ffff:10.0.0.1",
                "::ffff:100.64.0.1",
                "::ffff:127.0.0.1",
                "::ffff:169.254.1.1",
                "::ffff:172.16.0.1",
                "::ffff:192.168.1.1",
            )
            for (ip in shouldBlock) {
                assertTrue(
                    "$ip should be blocked by ip_filter",
                    (filter.access(Address.parseIp(ip).swig()) and blockedFlag) != 0L,
                )
            }
            val shouldAllow = listOf(
                "1.1.1.1",
                "8.8.8.8",
                "100.63.255.255",
                "100.128.0.0",
                "172.15.255.255",
                "172.32.0.0",
                "192.167.255.255",
                "192.169.0.0",
                "2001:4860:4860::8888",
                "::ffff:8.8.8.8",
            )
            for (ip in shouldAllow) {
                assertEquals(
                    "$ip should be allowed by ip_filter",
                    0L,
                    filter.access(Address.parseIp(ip).swig()) and blockedFlag,
                )
            }

            // Local peers are assigned to global_peer_class_id (1L), so upload_rate_limit applies to every peer
            val peerClasses = session.swig().get_peer_class_filter()
            val globalClass = peerClasses.access(Address.parseIp("8.8.8.8").swig())
            assertEquals("global peer class mask should be 1", 1L, globalClass)
            for (ip in listOf("127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.1", "169.254.1.1", "::1", "fc00::1", "fe80::1")) {
                assertEquals(
                    "$ip must share global peer class so upload_rate_limit is not bypassed",
                    globalClass,
                    peerClasses.access(Address.parseIp(ip).swig()),
                )
            }

            val pack = session.swig().get_settings()
            assertEquals(100 * 1024, pack.get_int(settings_pack.int_types.upload_rate_limit.swigValue()))
            assertEquals(0, pack.get_int(settings_pack.int_types.max_web_seed_connections.swigValue()))
            assertTrue(pack.get_bool(settings_pack.bool_types.apply_ip_filter_to_trackers.swigValue()))
        } finally {
            production.stop(1).join()
        }

        // openInternet = false: ip_filter is left empty so loopback Sharer tests work, while upload cap still holds
        val localHeard = Heard()
        downloader.start(2, magnet, temp.newFolder(), localHeard)
        try {
            until("local session is online") { downloader.activeSession != null }
            val localSession = downloader.activeSession
            assertNotNull(localSession)
            assertTrue(
                "local test mode should not apply an ip_filter",
                localSession!!.swig().get_ip_filter().empty(),
            )
            assertEquals(
                1L,
                localSession.swig().get_peer_class_filter().access(Address.parseIp("127.0.0.1").swig()),
            )
        } finally {
            downloader.stop(2).join()
        }
    }

    @Test
    fun `second stop while winding down returns the same live job and waits for handle removal`() = runBlocking {
        val film = file("Film.mp4", 1_500_000)
        val sharer = share(film, bytesASecond = 400_000)
        val folder = temp.newFolder()
        val heard = Heard()
        val flushing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        downloader.beforeShutdownRemove = {
            flushing.complete(Unit)
            release.await()
        }

        downloader.start(1, sharer.magnet, folder, heard)
        until("metadata is found") { heard.found.isNotEmpty() }

        val firstStop = downloader.stop(1)
        try {
            withTimeout(10_000) { flushing.await() }

            val secondStop = downloader.stop(1)
            assertSame("second stop must return the live winding-down job", firstStop, secondStop)
            assertFalse("stop job must not be completed before handle removal", secondStop.isCompleted)
            assertTrue("session must still be online before handle removal", downloader.isOnline)

            val joined = CompletableDeferred<Unit>()
            val waiter = launch(Dispatchers.Default) {
                secondStop.join()
                joined.complete(Unit)
            }
            assertFalse("join must not complete while shutdown is still flushing", joined.isCompleted)

            release.complete(Unit)
            withTimeout(10_000) { joined.await() }
            waiter.join()
        } finally {
            release.complete(Unit)
            firstStop.join()
        }
        assertFalse("session must be offline after stop job completes", downloader.isOnline)
        assertFalse("listener must not receive a callback after stop", heard.ended.isCompleted)
    }

    @Test
    fun `new start after stop waits for the earlier shutdown before running`() = runBlocking {
        val film = file("Film.mp4", 1_000_000)
        val sharer = share(film, bytesASecond = 400_000)
        val folder = temp.newFolder()
        val first = Heard()
        val flushing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var shutdowns = 0
        downloader.beforeShutdownRemove = {
            if (shutdowns++ == 0) {
                flushing.complete(Unit)
                release.await()
            }
        }

        downloader.start(1, sharer.magnet, folder, first)
        until("first run found metadata") { first.found.isNotEmpty() }

        val firstStop = downloader.stop(1)
        val second = Heard()
        try {
            withTimeout(10_000) { flushing.await() }

            downloader.start(1, sharer.magnet, folder, second)
            val secondStop = downloader.stop(1)
            assertFalse("stopping a freshly restarted id must still wait for prior shutdown", secondStop.isCompleted)

            release.complete(Unit)
            withTimeout(10_000) {
                firstStop.join()
                secondStop.join()
            }
        } finally {
            release.complete(Unit)
            firstStop.join()
        }
        assertFalse("restarted run cancelled before prior shutdown finished must not report failure", second.ended.isCompleted)
        assertFalse(downloader.isOnline)
    }

    @Test
    fun `stale resume-data alert from cancelled periodic keep cannot satisfy shutdown keep`() = runBlocking {
        val key = "aa".repeat(20)
        val periodicSent = CompletableDeferred<Unit>()
        val periodic = launch(start = CoroutineStart.UNDISPATCHED) {
            downloader.requestResumeData(key) {
                periodicSent.complete(Unit)
            }
        }
        withTimeout(10_000) { periodicSent.await() }
        periodic.cancelAndJoin()
        assertFalse("cancelled keep must clear awaited entry", downloader.hasAwaited(key))

        val shutdownSent = CompletableDeferred<Unit>()
        val shutdown = async(start = CoroutineStart.UNDISPATCHED) {
            downloader.requestResumeData(key) {
                shutdownSent.complete(Unit)
            }
        }
        withTimeout(10_000) { shutdownSent.await() }

        // Late SAVE_RESUME_DATA alert from the cancelled periodic keep arrives first
        downloader.onResumeDataAlert(key, "stale-pre-pause".toByteArray())
        assertFalse("stale periodic alert must not satisfy shutdown keep", shutdown.isCompleted)

        // Post-pause FLUSH_DISK_CACHE alert arrives next
        val fresh = "fresh-post-pause".toByteArray()
        downloader.onResumeDataAlert(key, fresh)
        assertArrayEquals(fresh, withTimeout(10_000) { shutdown.await() })
        assertFalse("completed keep must leave no awaited entry", downloader.hasAwaited(key))
    }

    @Test
    fun `stale SAVE_RESUME_DATA_FAILED and timed-out keep leave awaited clean and isolated`() = runBlocking {
        val key = "bb".repeat(20)
        // Timed-out keep clears awaited and its late alert is ignored by the next keep
        val timedOut = downloader.requestResumeData(key, waitMillis = 0) { }
        assertNull(timedOut)
        assertFalse("timed-out keep must clear awaited entry", downloader.hasAwaited(key))

        val nextSent = CompletableDeferred<Unit>()
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            downloader.requestResumeData(key) {
                nextSent.complete(Unit)
            }
        }
        withTimeout(10_000) { nextSent.await() }

        // Late SAVE_RESUME_DATA_FAILED (null bytes) for the timed-out request arrives first
        downloader.onResumeDataAlert(key, null)
        assertFalse("stale failure alert must not complete the next keep with null", next.isCompleted)

        val fresh = "fresh-after-timeout".toByteArray()
        downloader.onResumeDataAlert(key, fresh)
        assertArrayEquals(fresh, withTimeout(10_000) { next.await() })
        assertFalse(downloader.hasAwaited(key))
    }

    @Test
    fun `unwritable resume file during stop shutdown never calls listener failed and still removes handle`() = runBlocking {
        val film = file("Film.mp4", 1_000_000)
        val sharer = share(film, bytesASecond = 400_000)
        val folder = temp.newFolder()
        val heard = Heard()
        downloader.start(1, sharer.magnet, folder, heard)
        until("metadata is found") { heard.found.isNotEmpty() }

        // Written once as soon as the files are known; blocked before that, it would rightly fail while still running
        until("its progress is first kept") { TorrentDownloader.resumeFileIn(folder).isFile }
        // Force shutdown keep() to fail with IOException when writing resume.new
        File(folder, "resume.new").mkdirs()

        downloader.stop(1).join()
        assertFalse("session must still close when shutdown resume write fails", downloader.isOnline)
        assertFalse("listener must not receive failed() after stop()", heard.ended.isCompleted)
    }

    @Test
    fun `an error that comes up after a stop is not told`() = runBlocking {
        val sharer = share(file("Film.mp4", 1_000_000), bytesASecond = 400_000)
        val heard = Heard()
        downloader.beforeShutdownRemove = { throw IOException("the disk went away") }
        downloader.start(1, sharer.magnet, temp.newFolder(), heard)
        until("metadata is found") { heard.found.isNotEmpty() }

        downloader.stop(1).join()

        assertFalse("nothing is told after stop()", heard.ended.isCompleted)
        assertFalse(downloader.isOnline)
    }

    @Test
    fun `stopped while a whole torrent winds down, it is not told as finished`() = runBlocking {
        val sharer = share(file("Film.mp4", 200_000))
        val heard = Heard()
        val windingDown = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        downloader.beforeShutdownRemove = {
            windingDown.complete(Unit)
            release.await()
        }
        downloader.start(1, sharer.magnet, temp.newFolder(), heard)
        withTimeout(30_000) { windingDown.await() }

        val stopping = downloader.stop(1)
        release.complete(Unit)
        stopping.join()

        assertFalse("nothing is told after stop()", heard.ended.isCompleted)
    }

    @Test
    fun `unwritable resume file during storage-full shutdown preserves StorageFull error`() = runBlocking {
        val sharer = share(file("Film.mp4", 500_000))
        val folder = temp.newFolder()
        // Block resume.new before found() throws ENOSPC so shutdown keep() throws IOException
        File(folder, "resume.new").mkdirs()
        val heard = Heard(onFound = { throw IOException("No space left on device") })

        downloader.start(1, sharer.magnet, folder, heard)
        val error = heard.end()
        assertNotNull("storage-full error must still be reported", error)
        assertEquals("No space left on device", error?.message)
        assertEquals(DownloadError.StorageFull, DownloadError.from(error!!))
        assertFalse("session must still close after storage-full failure", downloader.isOnline)
    }
}
