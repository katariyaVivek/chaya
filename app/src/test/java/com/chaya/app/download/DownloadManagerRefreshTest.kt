package com.chaya.app.download

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.DownloadDao
import com.chaya.app.database.DownloadEntity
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
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * A download looked up from a link survives its address expiring: the first 401/403 looks the link up again, the saved
 * bytes are kept only when they are shown to be the same file, and a second denial fails the download. The real
 * manager and the real downloader run against a local server, with a stand-in for the engine's lookup.
 */
@RunWith(RobolectricTestRunner::class)
// Not Chaya's own application: its start-up runs a second DownloadManager, which tidies the same folder
@Config(sdk = [35], application = Application::class)
class DownloadManagerRefreshTest {

    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private lateinit var dao: DownloadDao
    private lateinit var server: MockWebServer
    private val managers = mutableListOf<DownloadManager>()

    /** Every request the server saw: the path and the Range asked for ("" for none), in order. */
    private val seen = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
    private val bodies = mutableMapOf<String, ByteArray>()
    private val lookups = AtomicInteger()
    private val slowPaths = mutableSetOf<String>()

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "downloads").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        dao = db.downloadDao()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val range = request.getHeader("Range")
                seen += path to range.orEmpty()
                // An address that is not in [bodies] is one the site no longer accepts.
                val body = bodies[path] ?: return MockResponse().setResponseCode(403)
                val match = range?.let { Regex("""bytes=(\d+)-(\d*)""").find(it) }
                    ?: return MockResponse().setBody(Buffer().write(body))
                val slow = path in slowPaths
                val start = match.groupValues[1].toInt()
                if (start >= body.size) return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${body.size}")
                val end = minOf(match.groupValues[2].toIntOrNull() ?: (body.size - 1), body.size - 1)
                return MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-$end/${body.size}")
                    .setBody(Buffer().write(body, start, end - start + 1))
                    .also { if (slow) it.throttleBody(1000, 300, java.util.concurrent.TimeUnit.MILLISECONDS) }
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        runBlocking { managers.forEach { it.drainBackgroundWork() } }
        server.shutdown()
        db.close()
        File(context.filesDir, "downloads").deleteRecursively()
    }

    private fun bytes(size: Int, salt: Int) = ByteArray(size) { ((it * 13 + salt) % 251).toByte() }

    private fun url(path: String) = server.url(path).toString()

    private fun manager(
        downloader: MediaDownloader = HttpDownloader(chunkBytesFor = { null }),
        relookup: Relookup?,
    ) = DownloadManager(
        context, dao, downloader, relookup = relookup,
        merger = object : MediaMerger {
            override fun merge(picture: File, sound: File, output: File, container: JoinContainer) {
                output.writeBytes(picture.readBytes() + sound.readBytes())
            }
        },
    ).also { managers += it }

    private val oldIdentity = TrackIdentity("137", 4000L, "1700000000")

    private fun freshTrack(path: String, identity: TrackIdentity = oldIdentity) =
        FreshTrack(url(path), mapOf("User-Agent" to "test"), identity)

    /** A paused single-file download of [partial] bytes from the expired address "/old", ready to be resumed. */
    private suspend fun pausedSingleFile(partial: ByteArray, identity: TrackIdentity = oldIdentity, withLog: Boolean = false) {
        val file = File(context.filesDir, "downloads/clip.mp4").also { it.parentFile?.mkdirs(); it.writeBytes(partial) }
        if (withLog) {
            PieceLog.load(file, 1000, 0).apply {
                begin(4000)
                markDone(0)
            }
        }
        val task = DownloadTask(
            id = 1, url = url("/old"), pageUrl = PAGE, fileName = "clip.mp4", mimeType = "video/mp4",
            filePath = file.absolutePath, downloadedBytes = partial.size.toLong(), totalBytes = 4000L,
            state = DownloadState.PAUSED, requestHeaders = mapOf("User-Agent" to "test"),
            lookup = LookupSource(PAGE, choice = "720p", picture = identity),
        )
        dao.insert(DownloadEntity.fromTask(task))
    }

    private suspend fun awaitTask(target: DownloadManager, predicate: (DownloadTask) -> Boolean): DownloadTask {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            target.downloads.value.firstOrNull(predicate)?.let { return it }
            delay(20)
        }
        throw AssertionError("The task never got there. Tasks now: ${target.downloads.value}; requests: $seen")
    }

    private val savedFile get() = File(context.filesDir, "downloads/clip.mp4")

    // ---- the spot check ---- //

    @Test
    fun `same id, size and version but different bytes after the refresh restarts the track and ends with the fresh file`() = runBlocking {
        val old = bytes(4000, salt = 1)
        val fresh = bytes(4000, salt = 2)
        bodies["/new"] = fresh
        pausedSingleFile(old.copyOf(1500))
        val manager = manager(relookup = { _, _ -> FreshTracks(freshTrack("/new"), null) })
        manager.restore()

        manager.resumeDownload(1)
        val done = awaitTask(manager) { it.state == DownloadState.COMPLETED }

        // The identity matched, so the bytes were compared: the range held was asked of the fresh address, and differed.
        assertTrue("the spot check asked for the range held", ("/new" to "bytes=0-1499") in seen)
        // Then the file started over, from its first byte, with no Range at all.
        assertEquals("/new" to "", seen.last())
        assertArrayEquals(fresh, File(done.filePath!!).readBytes())
    }

    @Test
    fun `an identity that matches and bytes that match carry on with a Range request from where it stopped`() = runBlocking {
        val whole = bytes(4000, salt = 3)
        bodies["/new"] = whole
        pausedSingleFile(whole.copyOf(1500))
        val manager = manager(relookup = { _, _ -> FreshTracks(freshTrack("/new"), null) })
        manager.restore()

        manager.resumeDownload(1)
        val done = awaitTask(manager) { it.state == DownloadState.COMPLETED }

        val asked = seen.filter { it.first == "/new" }
        assertEquals(listOf("bytes=0-1499", "bytes=1500-"), asked.map { it.second })
        assertTrue("nothing already held was fetched again", asked.none { it.second == "" })
        assertArrayEquals(whole, File(done.filePath!!).readBytes())
        assertEquals(url("/new"), done.url)
    }

    // ---- identity decides first ---- //

    private fun restartsWhenIdentityDiffers(freshIdentity: TrackIdentity, savedIdentity: TrackIdentity = oldIdentity) = runBlocking {
        val whole = bytes(4000, salt = 4)
        bodies["/new"] = whole
        // The partial bytes are right, so only the identity can have made the file start over.
        pausedSingleFile(whole.copyOf(1500), savedIdentity)
        val manager = manager(relookup = { _, _ -> FreshTracks(freshTrack("/new", freshIdentity), null) })
        manager.restore()

        manager.resumeDownload(1)
        val done = awaitTask(manager) { it.state == DownloadState.COMPLETED }

        assertEquals("no spot check: the cheap comparison decided", listOf("/new" to ""), seen.filter { it.first == "/new" })
        assertArrayEquals(whole, File(done.filePath!!).readBytes())
        assertEquals("the task keeps the fresh identity", freshIdentity, done.lookup?.picture)
    }

    @Test
    fun `a different format id restarts the track`() = restartsWhenIdentityDiffers(oldIdentity.copy(formatId = "299"))

    @Test
    fun `a different exact size restarts the track`() = restartsWhenIdentityDiffers(oldIdentity.copy(exactSize = 4001L))

    @Test
    fun `a different version restarts the track`() = restartsWhenIdentityDiffers(oldIdentity.copy(version = "1700000999"))

    @Test
    fun `an identity absent on the fresh side restarts the track`() = restartsWhenIdentityDiffers(TrackIdentity())

    @Test
    fun `an identity absent on the saved side restarts the track`() =
        restartsWhenIdentityDiffers(oldIdentity, savedIdentity = TrackIdentity())

    @Test
    fun `an exact size absent on the fresh side restarts the track`() =
        restartsWhenIdentityDiffers(oldIdentity.copy(exactSize = null), savedIdentity = oldIdentity.copy(exactSize = null))

    @Test
    fun `a version absent on both sides restarts the track`() =
        restartsWhenIdentityDiffers(oldIdentity.copy(version = null), savedIdentity = oldIdentity.copy(version = null))

    @Test
    fun `a restart clears the piece log, so pieces already marked whole are fetched again`() = runBlocking {
        val whole = bytes(4000, salt = 5)
        bodies["/new"] = whole
        pausedSingleFile(bytes(4000, salt = 9), withLog = true)
        val manager = manager(
            downloader = HttpDownloader(chunkBytesFor = { 1000 }, piecesAtOnce = 2),
            relookup = { _, _ -> FreshTracks(freshTrack("/new", oldIdentity.copy(formatId = "other")), null) },
        )
        manager.restore()

        manager.resumeDownload(1)
        val done = awaitTask(manager) { it.state == DownloadState.COMPLETED }

        assertEquals("from the first byte, the log's piece 0 not trusted", "bytes=0-999", seen.first { it.first == "/new" }.second)
        assertArrayEquals(whole, File(done.filePath!!).readBytes())
        assertFalse(PieceLog.fileFor(File(done.filePath)).exists())
    }

    // ---- two tracks ---- //

    @Test
    fun `a track that restarts does not change what the other track does`() = runBlocking {
        val picture = bytes(4000, salt = 6)
        val sound = bytes(2000, salt = 7)
        bodies["/new-video"] = picture
        bodies["/new-audio"] = sound
        val soundIdentity = TrackIdentity("140", 2000L, "1700000001")
        val file = File(context.filesDir, "downloads/clip.mp4").also { it.parentFile?.mkdirs() }
        File("${file.path}.video.part").writeBytes(picture.copyOf(1500))
        // The sound held is not what the fresh address serves.
        File("${file.path}.audio.part").writeBytes(bytes(800, salt = 99))
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = 1, url = url("/old-video"), pageUrl = PAGE, fileName = "clip.mp4", mimeType = "video/mp4",
                    filePath = file.absolutePath, state = DownloadState.PAUSED,
                    requestHeaders = mapOf("User-Agent" to "test"),
                    audioUrl = url("/old-audio"), audioRequestHeaders = mapOf("User-Agent" to "test"),
                    lookup = LookupSource(PAGE, choice = "720p", picture = oldIdentity, sound = soundIdentity),
                ),
            ),
        )
        val manager = manager(
            relookup = { _, _ ->
                FreshTracks(
                    freshTrack("/new-video"),
                    // Same sound id, size and version, so only the byte check can tell it apart.
                    FreshTrack(url("/new-audio"), mapOf("User-Agent" to "test"), soundIdentity),
                )
            },
        )
        manager.restore()

        manager.resumeDownload(1)
        val done = awaitTask(manager) { it.state == DownloadState.COMPLETED }

        // The picture continued where it stopped; the sound started over.
        assertEquals(listOf("bytes=0-1499", "bytes=1500-"), seen.filter { it.first == "/new-video" }.map { it.second })
        assertEquals(listOf("bytes=0-799", ""), seen.filter { it.first == "/new-audio" }.map { it.second })
        assertArrayEquals(picture + sound, File(done.filePath!!).readBytes())
    }

    // ---- when the link is looked up again ---- //

    @Test
    fun `one automatic refresh after a 403, then a second 403 fails without a third request`() = runBlocking {
        // Neither address is accepted: /old and /new have no body.
        pausedSingleFile(ByteArray(0))
        val manager = manager(relookup = { _, _ -> lookups.incrementAndGet(); FreshTracks(freshTrack("/new"), null) })
        manager.restore()

        manager.resumeDownload(1)
        val failed = awaitTask(manager) { it.state == DownloadState.FAILED }
        manager.drainBackgroundWork(settleMillis = TIMEOUT_MS)

        assertEquals(listOf("/old", "/new"), seen.map { it.first })
        assertEquals(1, lookups.get())
        assertEquals(DownloadError.RefusedAgain, failed.error)
        assertEquals("The site refused it again — try again in a little while", failed.error?.userMessage)
        assertTrue("it can be tried again later", failed.canTryAgain)
    }

    @Test
    fun `a denial of a download not looked up from a link is final and is not looked up again`() = runBlocking {
        pausedSingleFile(ByteArray(0))
        val plain = dao.getById(1)!!.copy(lookupUrl = null, lookupSignIn = null)
        dao.update(plain)
        val manager = manager(relookup = { _, _ -> lookups.incrementAndGet(); FreshTracks(freshTrack("/new"), null) })
        manager.restore()

        manager.resumeDownload(1)
        val failed = awaitTask(manager) { it.state == DownloadState.FAILED }

        assertEquals(0, lookups.get())
        assertEquals(403, (failed.error as DownloadError.HttpStatus).code)
        assertFalse(failed.canTryAgain)
        assertNull(failed.lookup)
    }

    @Test
    fun `trying a failed download again looks the link up first, so the expired address is not asked`() = runBlocking {
        val whole = bytes(4000, salt = 8)
        bodies["/new"] = whole
        pausedSingleFile(whole.copyOf(1000))
        dao.update(dao.getById(1)!!.copy(state = DownloadState.FAILED, errorKind = "HTTP", errorCode = 403))
        val manager = manager(relookup = { _, _ -> lookups.incrementAndGet(); FreshTracks(freshTrack("/new"), null) })
        manager.restore()
        assertTrue(manager.downloads.value.single().canTryAgain)

        manager.resumeDownload(1)
        val done = awaitTask(manager) { it.state == DownloadState.COMPLETED }

        assertEquals(1, lookups.get())
        assertTrue("the expired address was never asked", seen.none { it.first == "/old" })
        assertArrayEquals(whole, File(done.filePath!!).readBytes())
    }

    @Test
    fun `when the lookup fails, trying again goes on with the old addresses as before`() = runBlocking {
        val whole = bytes(4000, salt = 8)
        bodies["/old"] = whole
        pausedSingleFile(whole.copyOf(1000))
        dao.update(dao.getById(1)!!.copy(state = DownloadState.FAILED, errorKind = "HTTP", errorCode = 403))
        val manager = manager(relookup = { _, _ -> lookups.incrementAndGet(); null })
        manager.restore()

        manager.resumeDownload(1)
        val done = awaitTask(manager) { it.state == DownloadState.COMPLETED }

        assertEquals(1, lookups.get())
        assertEquals(listOf("bytes=1000-"), seen.map { it.second })
        assertArrayEquals(whole, File(done.filePath!!).readBytes())
    }

    // ---- a pause or cancel while the link is looked up ---- //

    private suspend fun markFailed() =
        dao.update(dao.getById(1)!!.copy(state = DownloadState.FAILED, errorKind = "HTTP", errorCode = 403))

    @Test
    fun `pausing while the link is looked up leaves the saved bytes alone, whatever the lookup then says`() = runBlocking {
        val partial = bytes(1500, salt = 1)
        pausedSingleFile(partial)
        markFailed()
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gate = kotlinx.coroutines.CompletableDeferred<FreshTracks?>()
        val manager = manager(relookup = { _, _ -> started.complete(Unit); gate.await() })
        manager.restore()
        manager.resumeDownload(1)
        started.await()

        manager.pauseDownload(1)
        // A different file than the one saved: had the run not ended, the saved bytes would be thrown away.
        gate.complete(FreshTracks(freshTrack("/new", oldIdentity.copy(formatId = "other")), null))
        manager.drainBackgroundWork(settleMillis = TIMEOUT_MS)

        assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)
        assertArrayEquals(partial, savedFile.readBytes())
        assertTrue("nothing was asked of the site", seen.isEmpty())
    }

    @Test
    fun `a failed refresh does not turn a paused download into a failed one`() = runBlocking {
        pausedSingleFile(bytes(1500, salt = 1))
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gate = kotlinx.coroutines.CompletableDeferred<FreshTracks?>()
        val manager = manager(relookup = { _, _ -> started.complete(Unit); gate.await() })
        manager.restore()
        manager.resumeDownload(1) // /old answers 403, so the link is looked up
        started.await()

        manager.pauseDownload(1)
        gate.complete(null)
        manager.drainBackgroundWork(settleMillis = TIMEOUT_MS)

        assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)
        assertNull(manager.downloads.value.single().error)
    }

    @Test
    fun `a lookup asked for by an earlier run changes nothing once the person has paused and started again`() = runBlocking {
        val whole = bytes(4000, salt = 2)
        bodies["/old"] = whole
        slowPaths += "/old"
        pausedSingleFile(whole.copyOf(1000))
        markFailed()
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gate = kotlinx.coroutines.CompletableDeferred<FreshTracks?>()
        val manager = manager(relookup = { _, _ -> started.complete(Unit); gate.await() })
        manager.restore()
        manager.resumeDownload(1)
        started.await()
        manager.pauseDownload(1)
        awaitTask(manager) { it.state == DownloadState.PAUSED }
        manager.resumeDownload(1) // a new run, fetching from the address it has
        awaitTask(manager) { it.state == DownloadState.DOWNLOADING }

        gate.complete(FreshTracks(freshTrack("/new", oldIdentity.copy(formatId = "other")), null))
        val done = awaitTask(manager) { it.state == DownloadState.COMPLETED }

        assertEquals("the old run's answer was ignored", url("/old"), done.url)
        assertTrue(seen.none { it.first == "/new" })
        assertArrayEquals(whole, File(done.filePath!!).readBytes())
    }

    @Test
    fun `saved bytes that cannot be cleared stop the download instead of being carried on`() = runBlocking {
        pausedSingleFile(bytes(100, salt = 1))
        // The partial file cannot be deleted: it is a folder with something in it.
        savedFile.delete()
        savedFile.mkdirs()
        File(savedFile, "stuck").writeText("x")
        markFailed()
        bodies["/new"] = bytes(4000, salt = 3)
        val manager = manager(relookup = { _, _ -> FreshTracks(freshTrack("/new", oldIdentity.copy(formatId = "other")), null) })
        manager.restore()

        manager.resumeDownload(1)
        val failed = awaitTask(manager) { it.state == DownloadState.FAILED && it.error !is DownloadError.HttpStatus }
        manager.drainBackgroundWork(settleMillis = TIMEOUT_MS)

        assertTrue(seen.isEmpty())
        assertTrue(failed.error != null)
    }

    // ---- the normal start, not Try again ---- //

    @Test
    fun `a new download looked up from a link that is refused at once is looked up again and finishes with the fresh file`() = runBlocking {
        val fresh = bytes(4000, salt = 11)
        bodies["/new"] = fresh
        val manager = manager(relookup = { _, _ -> lookups.incrementAndGet(); FreshTracks(freshTrack("/new"), null) })
        manager.restore()

        manager.startDownload(
            DownloadRequest(
                url = url("/old"), headers = mapOf("User-Agent" to "test"), pageUrl = PAGE, fileName = "clip.mp4",
                mimeType = "video/mp4", title = "Clip", expectedBytes = 4000L,
                lookup = LookupSource(PAGE, choice = "720p", picture = oldIdentity),
            ),
        )
        val done = awaitTask(manager) { it.state == DownloadState.COMPLETED }

        assertEquals(1, lookups.get())
        assertEquals(listOf("/old", "/new"), seen.map { it.first })
        assertEquals(url("/new"), done.url)
        assertArrayEquals(fresh, File(done.filePath!!).readBytes())
    }

    // ---- runs that have ended, and what is stored ---- //

    /** A downloader that only notes what it was asked, so a test decides when, and how, each transfer ends. */
    private class HeldDownloader(private val onStart: (url: String) -> Unit = {}) : MediaDownloader {
        val starts: MutableList<Pair<String, (Result<File>) -> Unit>> = Collections.synchronizedList(mutableListOf())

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
            onStart(url)
            starts += url to onComplete
        }

        override fun cancel(taskId: Long) = Unit
    }

    private fun linkRequest() = DownloadRequest(
        url = url("/old"), headers = mapOf("User-Agent" to "test"), pageUrl = PAGE, fileName = "clip.mp4",
        mimeType = "video/mp4", title = "Clip", expectedBytes = 4000L,
        lookup = LookupSource(PAGE, choice = "720p", picture = oldIdentity),
    )

    private suspend fun awaitStarts(held: HeldDownloader, count: Int) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (held.starts.size < count) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("Only ${held.starts.size} transfers started")
            delay(20)
        }
    }

    @Test
    fun `a refusal from a run the person has since paused and started again is not looked up, and changes nothing`() = runBlocking {
        val held = HeldDownloader()
        val manager = manager(downloader = held, relookup = { _, _ -> lookups.incrementAndGet(); FreshTracks(freshTrack("/new"), null) })
        manager.restore()
        manager.startDownload(linkRequest())
        awaitStarts(held, 1)
        manager.pauseDownload(1)
        awaitTask(manager) { it.state == DownloadState.PAUSED }
        manager.resumeDownload(1)
        awaitStarts(held, 2)

        // The first run's transfer answers late, with a refusal.
        held.starts[0].second(Result.failure(java.io.IOException("HTTP 403")))
        manager.drainBackgroundWork(settleMillis = TIMEOUT_MS)

        assertEquals("an ended run's refusal is not looked up again", 0, lookups.get())
        assertEquals(2, held.starts.size)
        val task = manager.downloads.value.single()
        assertEquals(DownloadState.DOWNLOADING, task.state)
        assertEquals(url("/old"), task.url)
    }

    @Test
    fun `fresh addresses are stored before the fresh file's first byte is asked for`() = runBlocking {
        var storedWhenAsked: String? = null
        lateinit var held: HeldDownloader
        held = HeldDownloader { asked ->
            if (asked == url("/new")) storedWhenAsked = runBlocking { dao.getById(1)?.url }
        }
        val manager = manager(
            downloader = held,
            relookup = { _, _ -> FreshTracks(freshTrack("/new", oldIdentity.copy(formatId = "other")), null) },
        )
        manager.restore()
        manager.startDownload(linkRequest())
        awaitStarts(held, 1)

        held.starts[0].second(Result.failure(java.io.IOException("HTTP 403")))
        awaitStarts(held, 2)

        assertEquals(url("/new"), held.starts[1].first)
        assertEquals("the store held the fresh address when the transfer began", url("/new"), storedWhenAsked)
    }

    // ---- gated retry relookups: non-denied vs denied failures & join-only retries ---- //

    @Test
    fun `retrying a two-track download after CouldNotCombine with missing version skips relookup, keeps tracks, and joins`() = runBlocking {
        val picture = bytes(2000, salt = 21)
        val sound = bytes(1000, salt = 22)
        bodies["/video"] = picture
        bodies["/audio"] = sound
        val failFirstJoin = AtomicInteger(1)
        val noVersionIdentity = TrackIdentity(formatId = "mp4", exactSize = null, version = null)
        val manager = DownloadManager(
            context,
            dao,
            HttpDownloader(chunkBytesFor = { null }),
            relookup = { _, _ ->
                lookups.incrementAndGet()
                FreshTracks(
                    freshTrack("/new-video", noVersionIdentity),
                    freshTrack("/new-audio", noVersionIdentity),
                )
            },
            merger = object : MediaMerger {
                override fun merge(picture: File, sound: File, output: File, container: JoinContainer) {
                    if (failFirstJoin.getAndDecrement() > 0) throw CombineException("muxer busy")
                    output.writeBytes(picture.readBytes() + sound.readBytes())
                }
            },
        ).also { managers += it }
        manager.restore()

        // Entry path 1: first start -> tracks download -> join fails with CouldNotCombine -> Try again
        manager.startDownload(
            DownloadRequest(
                url = url("/video"),
                headers = mapOf("User-Agent" to "test"),
                audioUrl = url("/audio"),
                audioHeaders = mapOf("User-Agent" to "test"),
                pageUrl = PAGE,
                fileName = "clip.mp4",
                mimeType = "video/mp4",
                title = "Clip",
                expectedBytes = 3000L,
                lookup = LookupSource(PAGE, choice = "720p", picture = noVersionIdentity, sound = noVersionIdentity),
            ),
        )
        val failed = awaitTask(manager) { it.state == DownloadState.FAILED }
        assertTrue(failed.error is DownloadError.CouldNotCombine)
        val requestsBeforeRetry = seen.size

        manager.resumeDownload(failed.id)
        val done = awaitTask(manager) { it.state == DownloadState.COMPLETED }

        assertEquals("CouldNotCombine retry must not call Relookup.find", 0, lookups.get())
        assertEquals("tracks must not be re-downloaded on join retry", requestsBeforeRetry, seen.size)
        assertArrayEquals(picture + sound, File(done.filePath!!).readBytes())
        manager.drainBackgroundWork()

        // Entry path 2: restored after restart from FAILED (CouldNotCombine) with both tracks on disk -> Try again
        val restoredFile = File(context.filesDir, "downloads/restored.mp4").also { it.parentFile?.mkdirs() }
        File("${restoredFile.path}.video").writeBytes(picture)
        File("${restoredFile.path}.audio").writeBytes(sound)
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = 2,
                    url = url("/video"),
                    pageUrl = PAGE,
                    fileName = "restored.mp4",
                    mimeType = "video/mp4",
                    filePath = restoredFile.absolutePath,
                    state = DownloadState.FAILED,
                    error = DownloadError.CouldNotCombine(CombineException("muxer busy")),
                    requestHeaders = mapOf("User-Agent" to "test"),
                    audioUrl = url("/audio"),
                    audioRequestHeaders = mapOf("User-Agent" to "test"),
                    lookup = LookupSource(PAGE, choice = "720p", picture = noVersionIdentity, sound = noVersionIdentity),
                ),
            ),
        )
        val restarted = manager(
            relookup = { _, _ ->
                lookups.incrementAndGet()
                FreshTracks(freshTrack("/new-video", noVersionIdentity), freshTrack("/new-audio", noVersionIdentity))
            },
        )
        restarted.restore()

        val requestsBeforeRestoredRetry = seen.size
        restarted.resumeDownload(2)
        val restoredDone = awaitTask(restarted) { it.id == 2L && it.state == DownloadState.COMPLETED }

        assertEquals("restored CouldNotCombine retry must not call Relookup.find", 0, lookups.get())
        assertEquals("restored tracks must not be re-downloaded", requestsBeforeRestoredRetry, seen.size)
        assertArrayEquals(picture + sound, File(restoredDone.filePath!!).readBytes())
    }

    @Test
    fun `retrying after Network, StorageFull, or HTTP 500 preserves partial bytes, skips relookup, and keeps auto-refresh`() = runBlocking {
        val whole = bytes(4000, salt = 23)
        val nonYoutubeIdentity = TrackIdentity(formatId = "mp4", exactSize = null, version = null)

        val cases = listOf(
            Triple("NETWORK", null, DownloadError.Network(java.net.UnknownHostException("offline"))),
            Triple("STORAGE_FULL", null, DownloadError.StorageFull),
            Triple("HTTP", 500, DownloadError.HttpStatus(500)),
        )

        for ((index, spec) in cases.withIndex()) {
            val (kind, code, expectedError) = spec
            val taskId = (index + 1).toLong()
            seen.clear()
            bodies.clear()
            lookups.set(0)

            val file = File(context.filesDir, "downloads/social-$taskId.mp4").also {
                it.parentFile?.mkdirs()
                it.writeBytes(whole.copyOf(1500))
            }
            dao.insert(
                DownloadEntity.fromTask(
                    DownloadTask(
                        id = taskId,
                        url = url("/old"),
                        pageUrl = "https://www.instagram.com/reel/abc/",
                        fileName = file.name,
                        mimeType = "video/mp4",
                        filePath = file.absolutePath,
                        downloadedBytes = 1500L,
                        totalBytes = 4000L,
                        state = DownloadState.FAILED,
                        error = expectedError,
                        requestHeaders = mapOf("User-Agent" to "test"),
                        lookup = LookupSource("https://www.instagram.com/reel/abc/", choice = "720p", picture = nonYoutubeIdentity),
                    ),
                ).copy(errorKind = kind, errorCode = code),
            )

            // Part A: restored after restart -> Try again preserves partial bytes and skips eager relookup.
            bodies["/old"] = whole
            val managerA = manager(
                relookup = { _, _ ->
                    lookups.incrementAndGet()
                    FreshTracks(freshTrack("/new", nonYoutubeIdentity), null)
                },
            )
            managerA.restore()
            managerA.resumeDownload(taskId)
            val doneA = awaitTask(managerA) { it.id == taskId && it.state == DownloadState.COMPLETED }

            assertEquals("$kind retry must skip eager relookup", 0, lookups.get())
            assertEquals("$kind retry must resume from saved partial bytes", listOf("/old" to "bytes=1500-"), seen)
            assertArrayEquals(whole, File(doneA.filePath!!).readBytes())
            // Its last row may still be on its way to the database, where it would land over the one written below
            managerA.drainBackgroundWork()

            // Part B: if /old later returns 403 on that retry, the run still has its automatic refresh available.
            seen.clear()
            bodies.clear()
            bodies["/new"] = whole // /old absent -> server returns 403
            lookups.set(0)
            file.writeBytes(whole.copyOf(1500))
            dao.update(
                dao.getById(taskId)!!.copy(
                    url = url("/old"),
                    state = DownloadState.FAILED,
                    errorKind = kind,
                    errorCode = code,
                    downloadedBytes = 1500L,
                ),
            )
            val managerB = manager(
                relookup = { _, _ ->
                    lookups.incrementAndGet()
                    FreshTracks(freshTrack("/new", nonYoutubeIdentity), null)
                },
            )
            managerB.restore()
            managerB.resumeDownload(taskId)
            val doneB = awaitTask(managerB) { it.id == taskId && it.state == DownloadState.COMPLETED }

            assertEquals("$kind retry must still auto-refresh if /old returns 403", 1, lookups.get())
            assertEquals("first request hits /old with Range before 403 triggers auto-refresh", "/old" to "bytes=1500-", seen.first())
            assertEquals(url("/new"), doneB.url)
            assertArrayEquals(whole, File(doneB.filePath!!).readBytes())
            managerB.drainBackgroundWork()
        }
    }

    @Test
    fun `retrying after 401, 403, or RefusedAgain with incomplete tracks runs eager relookup and avoids expired URL`() = runBlocking {
        val whole = bytes(4000, salt = 24)
        val cases = listOf(
            Triple("HTTP", 401, DownloadError.HttpStatus(401)),
            Triple("HTTP", 403, DownloadError.HttpStatus(403)),
            Triple("REFUSED_AGAIN", null, DownloadError.RefusedAgain),
        )

        for ((index, spec) in cases.withIndex()) {
            val (kind, code, error) = spec
            val taskId = (index + 1).toLong()
            seen.clear()
            bodies.clear()
            bodies["/new"] = whole
            lookups.set(0)

            val file = File(context.filesDir, "downloads/denied-$taskId.mp4").also {
                it.parentFile?.mkdirs()
                it.writeBytes(whole.copyOf(1000))
            }
            dao.insert(
                DownloadEntity.fromTask(
                    DownloadTask(
                        id = taskId,
                        url = url("/old"),
                        pageUrl = PAGE,
                        fileName = file.name,
                        mimeType = "video/mp4",
                        filePath = file.absolutePath,
                        downloadedBytes = 1000L,
                        totalBytes = 4000L,
                        state = DownloadState.FAILED,
                        error = error,
                        requestHeaders = mapOf("User-Agent" to "test"),
                        lookup = LookupSource(PAGE, choice = "720p", picture = oldIdentity),
                    ),
                ).copy(errorKind = kind, errorCode = code),
            )

            val mgr = manager(
                relookup = { _, _ ->
                    lookups.incrementAndGet()
                    FreshTracks(freshTrack("/new"), null)
                },
            )
            mgr.restore()
            mgr.resumeDownload(taskId)
            val done = awaitTask(mgr) { it.id == taskId && it.state == DownloadState.COMPLETED }

            assertEquals("$kind retry must run eager relookup", 1, lookups.get())
            assertTrue("$kind retry must not ask expired /old", seen.none { it.first == "/old" })
            assertArrayEquals(whole, File(done.filePath!!).readBytes())
        }
    }

    @Test
    fun `retrying a two-track download after a denied failure when both tracks exist on disk skips relookup and joins`() = runBlocking {
        val picture = bytes(2000, salt = 25)
        val sound = bytes(1000, salt = 26)
        val noVersionIdentity = TrackIdentity(formatId = "137", exactSize = null, version = null)
        val file = File(context.filesDir, "downloads/both-tracks.mp4").also { it.parentFile?.mkdirs() }
        File("${file.path}.video").writeBytes(picture)
        File("${file.path}.audio").writeBytes(sound)
        dao.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = 1,
                    url = url("/old-video"),
                    pageUrl = PAGE,
                    fileName = file.name,
                    mimeType = "video/mp4",
                    filePath = file.absolutePath,
                    state = DownloadState.FAILED,
                    error = DownloadError.HttpStatus(403),
                    requestHeaders = mapOf("User-Agent" to "test"),
                    audioUrl = url("/old-audio"),
                    audioRequestHeaders = mapOf("User-Agent" to "test"),
                    lookup = LookupSource(PAGE, choice = "720p", picture = noVersionIdentity, sound = noVersionIdentity),
                ),
            ),
        )
        val mgr = manager(
            relookup = { _, _ ->
                lookups.incrementAndGet()
                FreshTracks(freshTrack("/new-video", noVersionIdentity), freshTrack("/new-audio", noVersionIdentity))
            },
        )
        mgr.restore()

        mgr.resumeDownload(1)
        val done = awaitTask(mgr) { it.state == DownloadState.COMPLETED }

        assertEquals("both tracks on disk: must skip eager relookup", 0, lookups.get())
        assertTrue("no network requests should be made when both tracks are already on disk", seen.isEmpty())
        assertArrayEquals(picture + sound, File(done.filePath!!).readBytes())
    }

    private companion object {
        const val TIMEOUT_MS = 15_000L
        const val PAGE = "https://www.youtube.com/watch?v=jNQXAC9IVRw"
    }
}
