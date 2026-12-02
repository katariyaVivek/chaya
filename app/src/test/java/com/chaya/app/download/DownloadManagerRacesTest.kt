package com.chaya.app.download

import android.content.Context
import androidx.room.Room
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.DownloadDao
import com.chaya.app.database.DownloadEntity
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The paths the model of a download's runs (docs/models/download-refresh) found through work that waits and then acts
 * without checking that the download is still in the run it started in: a new download's first store, the step from
 * a finished picture to its sound, and the join. Each test replays one path against the real manager and a real Room
 * database, with a scripted downloader whose callbacks the test fires, late ones included.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadManagerRacesTest {

    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private lateinit var rows: DownloadDao
    private lateinit var dao: HeldInsertDao
    private val downloader = RaceDownloader()
    private val merger = RaceMerger()
    private val managers = mutableListOf<DownloadManager>()
    private lateinit var manager: DownloadManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "downloads").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        rows = db.downloadDao()
        dao = HeldInsertDao(rows)
        manager = newManager()
    }

    @After
    fun tearDown() {
        dao.releaseInsert()
        runBlocking { managers.forEach { it.drainBackgroundWork() } }
        db.close()
        File(context.filesDir, "downloads").deleteRecursively()
    }

    private fun newManager(freeBytes: (File) -> Long = { Long.MAX_VALUE }, relookup: Relookup? = null) =
        DownloadManager(context, dao, downloader, freeBytes = freeBytes, merger = merger, relookup = relookup)
            .also { managers += it }

    // ---- a new download, while its row is first stored ---- //

    @Test
    fun `a new download is listed only once it is stored`() = runBlocking {
        manager.restore()
        dao.holdInsert()

        manager.startDownload(request(withSound = false))
        dao.awaitInsertEntered()
        delay(SETTLE_MS)

        assertTrue("listed before its row exists", manager.downloads.value.isEmpty())
        dao.releaseInsert()
        awaitTask { it.state == DownloadState.DOWNLOADING }
        assertNotNull(rows.getById(1))
    }

    @Test
    fun `removed as soon as it is listed, a new download fetches nothing more and does not come back`() = runBlocking {
        manager.restore()
        dao.holdInsert()
        manager.startDownload(request(withSound = false))

        actAsSoonAsListed { manager.deleteTask(1) }
        delay(SETTLE_MS)

        assertNothingStartedAfterTheLastCancel()
        assertNull("its row is back, so a restart lists it again", rows.getById(1))
    }

    @Test
    fun `paused as soon as it is listed, a new download fetches nothing more and is stored paused`() = runBlocking {
        manager.restore()
        dao.holdInsert()
        manager.startDownload(request(withSound = false))

        actAsSoonAsListed { manager.pauseDownload(1) }
        delay(SETTLE_MS)

        assertNothingStartedAfterTheLastCancel()
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)
        assertEquals(DownloadState.PAUSED, rows.getById(1)!!.state)
    }

    @Test
    fun `a file from a page, paused as soon as it is listed, fetches nothing more and is stored paused`() = runBlocking {
        manager.restore()
        dao.holdInsert()
        manager.startDownload(DetectedMedia(url = VIDEO_URL, pageUrl = PAGE, mimeType = "video/mp4", source = DetectionSource.NETWORK))

        actAsSoonAsListed { manager.pauseDownload(1) }
        delay(SETTLE_MS)

        assertNothingStartedAfterTheLastCancel()
        assertEquals(DownloadState.PAUSED, rows.getById(1)!!.state)
    }

    @Test
    fun `a download refused for want of space, removed as soon as it is listed, does not come back`() = runBlocking {
        val full = newManager(freeBytes = { 0L })
        full.restore()
        dao.holdInsert()
        full.startDownload(request(withSound = false))

        actAsSoonAsListed(full) { full.deleteTask(1) }
        delay(SETTLE_MS)

        assertNull("its row is back, so a restart lists it again", rows.getById(1))
    }

    @Test
    fun `the download service is asked for once a new download is listed`() = runBlocking {
        val app = shadowOf(RuntimeEnvironment.getApplication())
        manager.restore()
        dao.holdInsert()
        manager.startDownload(request(withSound = false))
        dao.awaitInsertEntered()
        // Asked for before anything is listed, the service would find nothing to show and could stop itself.
        generateSequence { app.nextStartedService }.count()

        dao.releaseInsert()
        awaitTask { it.state == DownloadState.DOWNLOADING }
        delay(SETTLE_MS)

        assertEquals(DownloadService::class.java.name, app.nextStartedService?.component?.className)
    }

    /**
     * Acts on the new download at the first moment the person could: once it is listed. Before the fix it was listed
     * while its row was still being stored, so [act] ran then and the store went on after it; now it is listed only once
     * stored and started.
     */
    private suspend fun actAsSoonAsListed(target: DownloadManager = manager, act: () -> Unit) {
        dao.awaitInsertEntered()
        delay(SETTLE_MS)
        if (target.downloads.value.isNotEmpty()) {
            // The person's pause or removal reaches Room first, then the held insert: the order that brought a row back.
            val before = dao.otherWrites.get()
            act()
            withTimeout(TIMEOUT_MS) { while (dao.otherWrites.get() == before) delay(10) }
            dao.releaseInsert()
        } else {
            dao.releaseInsert()
            awaitTask(target) { true }
            act()
        }
    }

    private fun assertNothingStartedAfterTheLastCancel() {
        val events = downloader.events.toList()
        val after = events.drop(events.lastIndexOf("cancel") + 1)
        assertTrue("fetched after the person's pause or removal: $events", after.none { it.startsWith("start") })
    }

    // ---- the step from a finished picture to its sound ---- //

    @Test
    fun `a picture's success from before a pause and resume does not start the sound beside the resumed picture`() = runBlocking {
        manager.restore()
        manager.startDownload(request())
        val picture = awaitStart(1)
        picture.saveFile.parentFile?.mkdirs()
        picture.saveFile.writeBytes(VIDEO) // every byte is here; the success has not been reported yet

        manager.pauseDownload(1)
        awaitTask { it.state == DownloadState.PAUSED }
        manager.resumeDownload(1)
        val resumed = awaitStart(2)
        assertEquals(VIDEO_URL, resumed.url)
        assertEquals(VIDEO.size.toLong(), resumed.fromBytes)

        // The first transfer's success, too late to see the pause.
        picture.onComplete(Result.success(picture.saveFile))
        delay(SETTLE_MS)
        assertEquals("the sound waits for the resumed picture: ${downloader.events}", 2, downloader.starts.size)

        // Nothing is left of the picture to send (the server answers 416 for a whole file): it is done.
        resumed.onComplete(Result.success(resumed.saveFile))
        val sound = awaitStart(3)
        assertEquals(AUDIO_URL, sound.url)
        downloader.finish(sound, AUDIO)

        val done = awaitTask { it.state != DownloadState.DOWNLOADING }
        assertEquals(DownloadState.COMPLETED, done.state)
        assertEquals("joined ${VIDEO.size} + ${AUDIO.size}", File(done.filePath!!).readText())
    }

    // ---- the join ---- //

    /**
     * A download joining its first picture and sound, paused, then looked up again by the second of two Try again taps,
     * whose work was held (at its space check) until now: both tracks are another file, so they start over. Returns the
     * manager, the held join, and the fresh picture's transfer.
     */
    private suspend fun joinOvertakenByLookup(): Triple<DownloadManager, CountDownLatch, RaceDownloader.Start> {
        val spaceChecks = AtomicInteger()
        val bothTapped = CountDownLatch(1)
        val secondTap = CountDownLatch(1)
        val lookups = AtomicInteger()
        val looked = newManager(
            freeBytes = {
                when (spaceChecks.incrementAndGet()) {
                    2 -> bothTapped.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    3 -> secondTap.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
                Long.MAX_VALUE
            },
            relookup = { _, _ -> if (lookups.incrementAndGet() == 1) FIRST_LOOKUP else SECOND_LOOKUP },
        )
        looked.restore()
        looked.startDownload(request())
        awaitStart(1).onComplete(Result.failure(IOException("HTTP 500: Server Error")))
        awaitTask(looked) { it.state == DownloadState.FAILED }

        val join = CountDownLatch(1)
        merger.hold = join
        // Both taps find it failed: neither tap's work can go on until both have been made.
        looked.resumeDownload(1)
        looked.resumeDownload(1)
        bothTapped.countDown()
        val picture = awaitStart(2)
        assertEquals(FIRST_LOOKUP.picture.url, picture.url)
        downloader.finish(picture, VIDEO)
        downloader.finish(awaitStart(3), AUDIO)
        awaitTask(looked) { it.step == DownloadStep.Joining }
        // The old join has its tracks open before anything happens to them.
        withTimeout(TIMEOUT_MS) { while (merger.reads.isEmpty()) delay(10) }

        looked.pauseDownload(1)
        secondTap.countDown()
        val fresh = awaitStart(4)
        assertEquals(SECOND_LOOKUP.picture.url, fresh.url)
        return Triple(looked, join, fresh)
    }

    @Test
    fun `a join from before a pause does not finish a download that has since been looked up again`() = runBlocking {
        val (looked, join, fresh) = joinOvertakenByLookup()

        join.countDown()
        awaitJoinsEnded(1)
        assertEquals("the old join finished it", DownloadState.DOWNLOADING, looked.downloads.value.single().state)

        downloader.finish(fresh, FRESH_VIDEO)
        downloader.finish(awaitStart(5), FRESH_AUDIO)
        val done = awaitTask(looked) { it.state == DownloadState.COMPLETED }
        assertEquals("joined ${FRESH_VIDEO.size} + ${FRESH_AUDIO.size}", File(done.filePath!!).readText())
    }

    @Test
    fun `fresh tracks that finish while an old join runs are joined themselves, not replaced by the old join`() = runBlocking {
        val (looked, join, fresh) = joinOvertakenByLookup()
        downloader.finish(fresh, FRESH_VIDEO)
        downloader.finish(awaitStart(5), FRESH_AUDIO)
        delay(SETTLE_MS)

        join.countDown()
        val done = awaitTask(looked) { it.state != DownloadState.DOWNLOADING }

        assertEquals(DownloadState.COMPLETED, done.state)
        assertEquals("joined ${FRESH_VIDEO.size} + ${FRESH_AUDIO.size}", File(done.filePath!!).readText())
        assertEquals(
            "the old join read the old tracks; the fresh ones got a join of their own",
            listOf("joined ${VIDEO.size} + ${AUDIO.size}", "joined ${FRESH_VIDEO.size} + ${FRESH_AUDIO.size}"),
            merger.reads.toList(),
        )
    }

    @Test
    fun `an old join that fails does not fail a download that has since been looked up again`() = runBlocking {
        val (looked, join, fresh) = joinOvertakenByLookup()
        merger.failNext = CombineException("the old files went away")

        join.countDown()
        awaitJoinsEnded(1)
        assertEquals(DownloadState.DOWNLOADING, looked.downloads.value.single().state)

        downloader.finish(fresh, FRESH_VIDEO)
        downloader.finish(awaitStart(5), FRESH_AUDIO)
        val done = awaitTask(looked) { it.state == DownloadState.COMPLETED }
        assertEquals("joined ${FRESH_VIDEO.size} + ${FRESH_AUDIO.size}", File(done.filePath!!).readText())
    }

    private suspend fun awaitJoinsEnded(count: Int) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (merger.ended.get() < count && System.currentTimeMillis() < deadline) delay(20)
        assertEquals(count, merger.ended.get())
        delay(SETTLE_MS)
    }

    // ---- fixtures ---- //

    private fun request(withSound: Boolean = true) = DownloadRequest(
        url = VIDEO_URL,
        headers = mapOf("User-Agent" to "UA/video"),
        audioUrl = AUDIO_URL.takeIf { withSound },
        audioHeaders = if (withSound) mapOf("User-Agent" to "UA/audio") else emptyMap(),
        pageUrl = PAGE,
        fileName = "Me at the zoo (240p).mp4",
        mimeType = "video/mp4",
        title = "Me at the zoo",
        expectedBytes = 500L,
        lookup = LookupSource(PAGE),
    )

    private suspend fun awaitTask(
        target: DownloadManager = manager,
        predicate: (DownloadTask) -> Boolean,
    ): DownloadTask {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            target.downloads.value.firstOrNull(predicate)?.let { return it }
            delay(20)
        }
        throw AssertionError("The task never got there. Tasks now: ${target.downloads.value}; ${downloader.events}")
    }

    /** The [n]th transfer the manager started, once it has. */
    private suspend fun awaitStart(n: Int): RaceDownloader.Start {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            downloader.starts.getOrNull(n - 1)?.let { return it }
            delay(20)
        }
        throw AssertionError("Expected $n transfers but saw ${downloader.events}")
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val SETTLE_MS = 300L
        const val PAGE = "https://www.youtube.com/watch?v=jNQXAC9IVRw"
        const val VIDEO_URL = "https://cdn.example/video"
        const val AUDIO_URL = "https://cdn.example/audio"
        val VIDEO = ByteArray(400) { 1 }
        val AUDIO = ByteArray(100) { 2 }
        val FRESH_VIDEO = ByteArray(300) { 3 }
        val FRESH_AUDIO = ByteArray(50) { 4 }
        val FIRST_LOOKUP = FreshTracks(
            FreshTrack("https://cdn.example/video-1", mapOf("User-Agent" to "UA"), TrackIdentity("137", 400L, "1")),
            FreshTrack("https://cdn.example/audio-1", mapOf("User-Agent" to "UA"), TrackIdentity("140", 100L, "1")),
        )
        val SECOND_LOOKUP = FreshTracks(
            FreshTrack("https://cdn.example/video-2", mapOf("User-Agent" to "UA"), TrackIdentity("137", 300L, "2")),
            FreshTrack("https://cdn.example/audio-2", mapOf("User-Agent" to "UA"), TrackIdentity("140", 50L, "2")),
        )
    }
}

/** Room's own DAO, except that a test can hold the next insert until it lets it go, and see other writes arrive. */
private class HeldInsertDao(private val real: DownloadDao) : DownloadDao by real {
    @Volatile
    private var hold: CompletableDeferred<Unit>? = null
    private val entered = CompletableDeferred<Unit>()

    fun holdInsert() {
        hold = CompletableDeferred()
    }

    fun releaseInsert() {
        hold?.complete(Unit)
    }

    suspend fun awaitInsertEntered() = withTimeout(10_000L) { entered.await() }

    /** Writes other than inserts that have reached Room. */
    val otherWrites = AtomicInteger()

    override suspend fun insert(task: DownloadEntity) {
        hold?.let {
            entered.complete(Unit)
            it.await()
        }
        real.insert(task)
    }

    override suspend fun update(task: DownloadEntity) {
        real.update(task)
        otherWrites.incrementAndGet()
    }

    override suspend fun updateState(id: Long, state: DownloadState, now: Long) {
        real.updateState(id, state, now)
        otherWrites.incrementAndGet()
    }

    override suspend fun delete(id: Long) {
        real.delete(id)
        otherWrites.incrementAndGet()
    }
}

/** Records every transfer and cancel the manager asks for, in order; nothing happens until a test fires a callback. */
private class RaceDownloader : MediaDownloader {

    class Start(
        val url: String,
        val saveFile: File,
        val fromBytes: Long,
        val onProgress: (Long, Long?) -> Unit,
        val onComplete: (Result<File>) -> Unit,
    )

    val starts = CopyOnWriteArrayList<Start>()

    /** "start <url>" and "cancel", in the order they were asked for. */
    val events = CopyOnWriteArrayList<String>()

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
        events += "start $url"
        starts += Start(url, saveFile, fromBytes, onProgress, onComplete)
    }

    override fun cancel(taskId: Long) {
        events += "cancel"
    }

    /** Writes [bytes] the way a finished transfer would have, then reports success. */
    fun finish(start: Start, bytes: ByteArray) {
        start.saveFile.parentFile?.mkdirs()
        if (start.fromBytes > 0) start.saveFile.appendBytes(bytes) else start.saveFile.writeBytes(bytes)
        start.onProgress(start.saveFile.length(), start.saveFile.length())
        start.onComplete(Result.success(start.saveFile))
    }
}

/**
 * Stands in for the muxer: it reads the tracks as they are when it starts (as the real one holds them open), a join
 * can be held, and the next join can be made to fail.
 */
private class RaceMerger : MediaMerger {
    @Volatile
    var hold: CountDownLatch? = null

    @Volatile
    var failNext: Exception? = null
    val ended = AtomicInteger()

    /** What each join read, in order, recorded as soon as it starts. */
    val reads = CopyOnWriteArrayList<String>()

    override fun merge(picture: File, sound: File, output: File) {
        val read = "joined ${picture.length()} + ${sound.length()}"
        reads += read
        try {
            hold?.await(10, TimeUnit.SECONDS)
            failNext?.let {
                failNext = null
                throw it
            }
            output.writeText(read)
        } finally {
            ended.incrementAndGet()
        }
    }
}
