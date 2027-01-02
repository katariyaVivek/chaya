package com.chaya.app.download

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.DownloadDao
import com.chaya.app.database.DownloadEntity
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import com.chaya.app.subtitles.SubtitlePipeline
import com.chaya.app.subtitles.SubtitlePipelineStage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The paths the model of a download's runs (docs/models/download-refresh) found through work that waits and then acts
 * without checking that the download is still in the run it started in: a new download's first store, the step from
 * a finished picture to its sound, and the join. Each test replays one path against the real manager and a real Room
 * database, with a scripted downloader whose callbacks the test fires, late ones included.
 */
@RunWith(RobolectricTestRunner::class)
// Not Chaya's own application: its start-up runs a second DownloadManager, which tidies the same folder
@Config(sdk = [35], application = Application::class)
class DownloadManagerRacesTest {

    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private lateinit var rows: DownloadDao
    private lateinit var dao: HeldInsertDao
    private val downloader = RaceDownloader()
    private val merger = RaceMerger()
    private val gallery = FakeGalleryExporter()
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
        dao.releaseUpdates()
        gallery.release()
        runBlocking { managers.forEach { it.drainBackgroundWork() } }
        db.close()
        File(context.filesDir, "downloads").deleteRecursively()
    }

    private fun newManager(
        freeBytes: (File) -> Long = { Long.MAX_VALUE },
        relookup: Relookup? = null,
        galleryExporter: GalleryExporter = gallery,
        networkMonitor: NetworkMonitor? = null,
        archiveLister: ArchiveLister? = null,
    ) =
        DownloadManager(
            context,
            dao,
            downloader,
            freeBytes = freeBytes,
            merger = merger,
            archiveLister = archiveLister,
            relookup = relookup,
            networkMonitor = networkMonitor,
            galleryExporter = galleryExporter,
        )
            .also { managers += it }
            // What Room holds for the download at the moment each transfer starts: what a restart would resume from.
            .also { downloader.stored = { runBlocking { rows.getById(1)?.url } } }

    // ---- a new download, while its row is first stored ---- //

    @Test
    fun `a new download is listed only once it is stored`() = runBlocking {
        manager.restore()
        dao.holdInsert()

        manager.startDownload(request(withSound = false))
        dao.awaitInsertEntered()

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
        manager.drainBackgroundWork()

        assertNothingStartedAfterTheLastCancel()
        assertNull("its row is back, so a restart lists it again", rows.getById(1))
    }

    @Test
    fun `paused as soon as it is listed, a new download fetches nothing more and is stored paused`() = runBlocking {
        manager.restore()
        dao.holdInsert()
        manager.startDownload(request(withSound = false))

        actAsSoonAsListed { manager.pauseDownload(1) }
        manager.drainBackgroundWork()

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
        manager.drainBackgroundWork()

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
        full.drainBackgroundWork()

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
        val startedService = withTimeout(TIMEOUT_MS) {
            while (true) {
                app.nextStartedService?.let { return@withTimeout it }
                delay(10)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }

        assertEquals(DownloadService::class.java.name, startedService.component?.className)
    }

    /**
     * Acts on the new download at the first moment the person could: once it is listed. Before the fix it was listed
     * while its row was still being stored, so [act] ran then and the store went on after it; now it is listed only once
     * stored and started.
     */
    private suspend fun actAsSoonAsListed(target: DownloadManager = manager, act: () -> Unit) {
        dao.awaitInsertEntered()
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
        assertEquals("the sound waits for the resumed picture: ${downloader.events}", 2, downloader.starts.size)

        // Nothing is left of the picture to send (the server answers 416 for a whole file): it is done.
        resumed.onComplete(Result.success(resumed.saveFile))
        val sound = awaitStart(3)
        assertEquals(AUDIO_URL, sound.url)
        downloader.finish(sound, AUDIO)

        val done = awaitTask { it.state != DownloadState.DOWNLOADING }
        manager.drainBackgroundWork()
        assertEquals(3, downloader.starts.size)
        assertEquals(DownloadState.COMPLETED, done.state)
        assertEquals("joined ${VIDEO.size} + ${AUDIO.size}", File(done.filePath!!).readText())
    }

    // ---- the join ---- //

    /**
     * A download joining its first picture and sound, paused, then overtaken by a refresh (after a missing track hits
     * 403 on resume): both tracks are another file, so they start over while the old join is still running. Returns the
     * manager, the held join, and the fresh picture's transfer.
     */
    private suspend fun joinOvertakenByLookup(): Triple<DownloadManager, CountDownLatch, RaceDownloader.Start> {
        val looked = newManager(
            relookup = { _, _ -> SECOND_LOOKUP },
        )
        looked.restore()
        looked.startDownload(request())

        val join = CountDownLatch(1)
        merger.hold = join
        val picture = awaitStart(1)
        downloader.finish(picture, VIDEO)
        downloader.finish(awaitStart(2), AUDIO)
        awaitTask(looked) { it.step == DownloadStep.Joining }
        // The old join has its tracks open before anything happens to them.
        withTimeout(TIMEOUT_MS) { while (merger.reads.isEmpty()) delay(10) }

        looked.pauseDownload(1)
        awaitTask(looked) { it.state == DownloadState.PAUSED }
        // Simulate the sound track needing a re-fetch on resume, which hits 403 and refreshes to SECOND_LOOKUP
        // while the old join is still held open on the original tracks.
        val path = looked.downloads.value.single().filePath!!
        File("$path.audio").delete()
        looked.resumeDownload(1)
        awaitStart(3).onComplete(Result.failure(IOException("HTTP 403: Forbidden")))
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
        awaitTask(looked) { it.step == DownloadStep.Joining }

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
        while (
            (merger.ended.get() < count || merger.lastOutput?.exists() == true) &&
            System.currentTimeMillis() < deadline
        ) {
            delay(20)
        }
        assertEquals(count, merger.ended.get())
        assertFalse("join output file was not cleaned up or renamed", merger.lastOutput?.exists() == true)
    }

    // ---- what Room holds when fresh addresses are handed over ---- //

    /**
     * A download is resumed, refused, and its refresh hands the fresh address over in memory while Room's writes are
     * held; the person pauses and then taps Resume again while the handover is still storing. The post-pause Resume
     * waits for Room to hold the fresh address before starting the transfer.
     */
    @Test
    fun `two taps of Resume do not fetch a fresh address before Room holds it`() = runBlocking {
        val resumed = newManager(relookup = { _, _ -> FRESH_ONE })
        resumed.restore()
        resumed.startDownload(request(withSound = false))
        awaitStart(1)
        resumed.pauseDownload(1)
        awaitRow { it.state == DownloadState.PAUSED }

        resumed.resumeDownload(1)
        val expired = awaitStart(2)
        assertEquals(VIDEO_URL, expired.url)

        dao.holdUpdates { true }
        expired.onComplete(Result.failure(IOException("HTTP 403: Forbidden")))
        awaitTask(resumed) { it.url == FRESH_ONE.picture.url }
        dao.awaitUpdateHeld()
        resumed.pauseDownload(1)
        resumed.resumeDownload(1)
        dao.releaseUpdates()

        val fresh = awaitStart(3)
        assertEquals(FRESH_ONE.picture.url, fresh.url)
        assertEquals("fetched before Room held its address; a restart resumes these bytes from the old one", fresh.url, fresh.stored)
    }

    /**
     * The same with Try again: the first tap's lookup hands the fresh address over while Room's writes are held, the
     * person pauses, and a post-pause Resume waits for Room to hold the fresh address before fetching.
     */
    @Test
    fun `two taps of Try again do not fetch a fresh address before Room holds it`() = runBlocking {
        val lookups = AtomicInteger()
        val retried = newManager(
            relookup = { _, _ ->
                // First call fails the automatic 403 refresh so the task reaches FAILED (403);
                // the Try again tap's lookup returns the fresh address.
                when (lookups.incrementAndGet()) {
                    1 -> null
                    2 -> FRESH_ONE
                    else -> null
                }
            },
        )
        retried.restore()
        retried.startDownload(request(withSound = false))
        awaitStart(1).onComplete(Result.failure(IOException("HTTP 403: Forbidden")))
        awaitRow { it.state == DownloadState.FAILED }

        dao.holdUpdates { true }
        retried.resumeDownload(1)
        awaitTask(retried) { it.url == FRESH_ONE.picture.url }
        dao.awaitUpdateHeld()
        retried.pauseDownload(1)
        retried.resumeDownload(1)
        dao.releaseUpdates()

        val fresh = awaitStart(2)
        assertEquals(FRESH_ONE.picture.url, fresh.url)
        assertEquals("fetched before Room held its address; a restart resumes these bytes from the old one", fresh.url, fresh.stored)
    }

    @Test
    fun `a tap that finds no space does not put back the address another tap replaced`() = runBlocking {
        val checks = AtomicInteger()
        val bothTapped = CountDownLatch(1)
        val secondAnswers = CountDownLatch(1)
        val looked = newManager(
            freeBytes = {
                when (checks.incrementAndGet()) {
                    2 -> bothTapped.await(TIMEOUT_MS, TimeUnit.MILLISECONDS).let { Long.MAX_VALUE }
                    3 -> secondAnswers.await(TIMEOUT_MS, TimeUnit.MILLISECONDS).let { 0L } // the phone is full now
                    else -> Long.MAX_VALUE
                }
            },
            relookup = { _, _ -> FRESH_ONE },
        )
        looked.restore()
        looked.startDownload(request(withSound = false))
        awaitStart(1)
        looked.pauseDownload(1)
        awaitRow { it.state == DownloadState.PAUSED }

        // Both taps read the paused download; the second's space check answers only once the first is fetching fresh.
        looked.resumeDownload(1)
        looked.resumeDownload(1)
        bothTapped.countDown()
        awaitStart(2).onComplete(Result.failure(IOException("HTTP 403: Forbidden")))
        assertEquals(FRESH_ONE.picture.url, awaitStart(3).url)
        secondAnswers.countDown()
        looked.drainBackgroundWork()

        val now = looked.downloads.value.single()
        assertEquals("the second tap put its old copy back", FRESH_ONE.picture.url, now.url)
        assertEquals(DownloadState.DOWNLOADING, now.state)
        assertEquals(FRESH_ONE.picture.url, rows.getById(1)!!.url)
    }

    @Test
    fun `a failure's late write does not put the expired address back`() = runBlocking {
        val lookups = AtomicInteger()
        val looked = newManager(relookup = { _, _ -> if (lookups.incrementAndGet() == 1) null else FRESH_ONE })
        looked.restore()
        looked.startDownload(request(withSound = false))
        val first = awaitStart(1)

        // Refused, and the automatic lookup finds nothing: it fails, and its write to Room is held.
        dao.holdUpdates { it == DownloadState.FAILED }
        first.onComplete(Result.failure(IOException("HTTP 403: Forbidden")))
        awaitTask(looked) { it.state == DownloadState.FAILED }
        dao.awaitUpdateHeld()

        looked.resumeDownload(1) // Try again: looked up, and the fresh address handed over
        withTimeout(TIMEOUT_MS) { while (lookups.get() < 2) delay(10) }
        awaitTask(looked) { it.url == FRESH_ONE.picture.url }
        dao.releaseUpdates()

        val fresh = awaitStart(2)
        assertEquals(FRESH_ONE.picture.url, fresh.url)
        downloader.write(fresh, FRESH_PREFIX)
        assertStoredAndRestoredWith(FRESH_ONE.picture)
        assertResumedAfterTheRestartFrom(FRESH_ONE.picture.url)
    }

    @Test
    fun `a pause's late write does not put the expired address back`() = runBlocking {
        val looked = newManager(relookup = { _, _ -> FRESH_ONE })
        looked.restore()
        looked.startDownload(request(withSound = false))
        awaitStart(1)

        dao.holdUpdates { it == DownloadState.PAUSED }
        looked.pauseDownload(1)
        dao.awaitUpdateHeld()
        looked.resumeDownload(1)
        val expired = awaitStart(2)
        assertEquals(VIDEO_URL, expired.url)
        expired.onComplete(Result.failure(IOException("HTTP 403: Forbidden")))
        awaitTask(looked) { it.url == FRESH_ONE.picture.url }
        dao.releaseUpdates()

        val fresh = awaitStart(3)
        assertEquals(FRESH_ONE.picture.url, fresh.url)
        downloader.write(fresh, FRESH_PREFIX)
        assertStoredAndRestoredWith(FRESH_ONE.picture)

        assertResumedAfterTheRestartFrom(FRESH_ONE.picture.url)
    }

    /** Resumed after the restart, it goes on from the address its bytes came from, after them. */
    private suspend fun assertResumedAfterTheRestartFrom(url: String) {
        val before = downloader.starts.size
        managers.last().resumeDownload(1)
        val after = awaitStart(before + 1)
        assertEquals(url, after.url)
        assertEquals(FRESH_PREFIX.size.toLong(), after.fromBytes)
    }

    @Test
    fun `a cancel's late write does not undo a download finished since`() = runBlocking {
        manager.restore()
        manager.startDownload(request(withSound = false))
        awaitStart(1)

        dao.holdUpdates { it == DownloadState.CANCELLED }
        manager.cancelDownload(1)
        dao.awaitUpdateHeld()
        manager.resumeDownload(1)
        downloader.finish(awaitStart(2), VIDEO)
        awaitTask { it.state == DownloadState.COMPLETED }
        dao.releaseUpdates()
        manager.drainBackgroundWork()

        assertEquals("a restart lists a finished download as cancelled", DownloadState.COMPLETED, rows.getById(1)!!.state)
    }

    /**
     * The second of two taps of Resume reaches the lock while the first tap's run is going and its fresh address is
     * not stored yet. It stops there, as it did before it could wait: waiting, it would resume the download after a
     * cancel that came later.
     */
    @Test
    fun `a second tap that finds the first tap's run going does not resume after a later cancel`() = runBlocking {
        val taps = TwoTaps()
        val resumed = newManager(freeBytes = taps.space, relookup = { _, _ -> FRESH_ONE })
        resumed.restore()
        resumed.startDownload(request(withSound = false))
        awaitStart(1)
        resumed.pauseDownload(1)
        awaitRow { it.state == DownloadState.PAUSED }

        resumed.beforeResumeTakes = taps.holdSecond
        taps.tapTwice { resumed.resumeDownload(1) }
        taps.awaitSecondHeld()
        dao.holdUpdates { true }
        awaitStart(2).onComplete(Result.failure(IOException("HTTP 403: Forbidden")))
        awaitTask(resumed) { it.url == FRESH_ONE.picture.url }
        dao.awaitUpdateHeld()
        taps.releaseSecond() // it finds the first tap's run downloading
        taps.awaitSecondExited()

        resumed.cancelDownload(1)
        dao.releaseUpdates()
        resumed.drainBackgroundWork()

        assertNothingStartedAfterTheLastCancel()
        assertEquals(DownloadState.CANCELLED, resumed.downloads.value.single().state)
    }

    @Test
    fun `two taps of Resume where one finds no space leave a download a restart can resume`() = runBlocking {
        val checks = AtomicInteger()
        val secondGoes = CountDownLatch(1)
        val looked = newManager(
            freeBytes = {
                when (checks.incrementAndGet()) {
                    2 -> 0L // the first tap finds the phone full
                    3 -> secondGoes.await(TIMEOUT_MS, TimeUnit.MILLISECONDS).let { Long.MAX_VALUE }
                    else -> Long.MAX_VALUE
                }
            },
        )
        looked.restore()
        looked.startDownload(request(withSound = false))
        awaitStart(1)
        looked.pauseDownload(1)
        awaitRow { it.state == DownloadState.PAUSED }

        looked.resumeDownload(1)
        looked.resumeDownload(1)
        awaitRow { it.state == DownloadState.FAILED } // no space: failed, with nothing to try again
        secondGoes.countDown() // the other tap finds room and resumes it
        awaitStart(2)
        looked.drainBackgroundWork()

        val restarted = newManager()
        restarted.restore()
        assertEquals("a restart lists it failed, with no Resume or Try again", DownloadState.PAUSED, restarted.downloads.value.single().state)
    }

    @Test
    fun `a cancel as the file arrives keeps the download cancelled and its file on disk`() =
        cancelledOrPausedAsTheFileArrives(DownloadState.CANCELLED) { cancelDownload(1) }

    @Test
    fun `a pause as the file arrives keeps the download paused and its file on disk`() =
        cancelledOrPausedAsTheFileArrives(DownloadState.PAUSED) { pauseDownload(1) }

    /**
     * A file from a page whose server suggests a name: its late success arrives while the person's pause or cancel
     * stops the transfer. Because completion is guarded by the active run, the late callback neither renames nor
     * completes the stopped download, and what is recorded is still the file on disk.
     */
    private fun cancelledOrPausedAsTheFileArrives(
        expectedState: DownloadState,
        act: DownloadManager.() -> Unit,
    ) = runBlocking {
        manager.restore()
        manager.startDownload(DetectedMedia(url = VIDEO_URL, pageUrl = PAGE, mimeType = "video/mp4", source = DetectionSource.NETWORK))
        val transfer = awaitStart(1)
        transfer.onMeta?.invoke("Server name.mp4")
        transfer.saveFile.parentFile?.mkdirs()
        transfer.saveFile.writeBytes(VIDEO)
        downloader.onCancel = { transfer.onComplete(Result.success(transfer.saveFile)) }

        manager.act()
        manager.drainBackgroundWork()

        val task = manager.downloads.value.single()
        val path = task.filePath!!
        assertEquals(expectedState, task.state)
        assertEquals(expectedState, rows.getById(1)!!.state)
        assertTrue("the download records a file that is not there", File(path).isFile)
        assertEquals(path, rows.getById(1)!!.filePath)
    }

    // ---- run-guarded single-file completions ---- //

    @Test
    fun `a late single-file engine success after pause or cancel does not overwrite the stopped state`() = runBlocking {
        manager.restore()
        manager.startDownload(request(withSound = false))
        val first = awaitStart(1)
        first.saveFile.parentFile?.mkdirs()
        first.saveFile.writeBytes(VIDEO)

        manager.pauseDownload(1)
        awaitRow { it.state == DownloadState.PAUSED }
        first.onComplete(Result.success(first.saveFile))
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)
        assertEquals(DownloadState.PAUSED, rows.getById(1)!!.state)

        // Resume, then cancel, then fire the resumed transfer's late success.
        manager.resumeDownload(1)
        val second = awaitStart(2)
        manager.cancelDownload(1)
        awaitRow { it.state == DownloadState.CANCELLED }
        second.onComplete(Result.success(second.saveFile))
        assertEquals(DownloadState.CANCELLED, manager.downloads.value.single().state)
        assertEquals(DownloadState.CANCELLED, rows.getById(1)!!.state)

        // Try again after a failure, then pause, then fire the Try again transfer's late success.
        manager.resumeDownload(1)
        awaitStart(3).onComplete(Result.failure(IOException("HTTP 500: Server Error")))
        awaitRow { it.state == DownloadState.FAILED }
        manager.resumeDownload(1)
        val retried = awaitStart(4)
        manager.pauseDownload(1)
        awaitRow { it.state == DownloadState.PAUSED }
        retried.onComplete(Result.success(retried.saveFile))
        manager.drainBackgroundWork()
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)
        assertEquals(DownloadState.PAUSED, rows.getById(1)!!.state)
    }

    @Test
    fun `a late single-file engine success from an older run does not finish a newer run`() = runBlocking {
        manager.restore()
        manager.startDownload(request(withSound = false))
        val first = awaitStart(1)
        first.saveFile.parentFile?.mkdirs()
        first.saveFile.writeBytes(VIDEO)

        manager.pauseDownload(1)
        awaitRow { it.state == DownloadState.PAUSED }
        manager.resumeDownload(1)
        val second = awaitStart(2)

        first.onComplete(Result.success(first.saveFile))
        assertEquals(DownloadState.DOWNLOADING, manager.downloads.value.single().state)

        second.onComplete(Result.success(second.saveFile))
        awaitTask { it.state == DownloadState.COMPLETED }
        awaitRow { it.state == DownloadState.COMPLETED }
    }

    @Test
    fun `a late plain HTTP success after pause, cancel, resume or restart does not overwrite state`() = runBlocking {
        manager.restore()
        manager.startDownload(DetectedMedia(url = VIDEO_URL, pageUrl = PAGE, mimeType = "video/mp4", source = DetectionSource.NETWORK))
        val first = awaitStart(1)
        first.saveFile.parentFile?.mkdirs()
        first.saveFile.writeBytes(VIDEO)

        // Pause then late success
        manager.pauseDownload(1)
        awaitRow { it.state == DownloadState.PAUSED }
        first.onComplete(Result.success(first.saveFile))
        assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)

        // Resume then late success from first run does not complete newer run
        manager.resumeDownload(1)
        val second = awaitStart(2)
        first.onComplete(Result.success(first.saveFile))
        assertEquals(DownloadState.DOWNLOADING, manager.downloads.value.single().state)

        // Fail, Try again (resume from FAILED), then late success from failed run does not complete newer run
        second.onComplete(Result.failure(IOException("HTTP 500: Server Error")))
        awaitRow { it.state == DownloadState.FAILED }
        manager.resumeDownload(1)
        val third = awaitStart(3)
        second.onComplete(Result.success(second.saveFile))
        assertEquals(DownloadState.DOWNLOADING, manager.downloads.value.single().state)

        // Cancel then late success
        manager.cancelDownload(1)
        awaitRow { it.state == DownloadState.CANCELLED }
        third.onComplete(Result.success(third.saveFile))
        manager.drainBackgroundWork()
        assertEquals(DownloadState.CANCELLED, manager.downloads.value.single().state)

        // Restored after restart, resumed, then paused: late success does not overwrite PAUSED
        val restarted = newManager()
        restarted.restore()
        restarted.resumeDownload(1)
        val fourth = awaitStart(4)
        restarted.pauseDownload(1)
        awaitRow { it.state == DownloadState.PAUSED }
        fourth.onComplete(Result.success(fourth.saveFile))
        restarted.drainBackgroundWork()
        assertEquals(DownloadState.PAUSED, restarted.downloads.value.single().state)
    }

    // ---- two-track join: persist COMPLETED before deleting source tracks ---- //

    @Test
    fun `two-track join keeps picture and sound until COMPLETED is stored, so a crash before persist resumes without re-downloading`() = runBlocking {
        manager.restore()
        manager.startDownload(request())
        downloader.finish(awaitStart(1), VIDEO)
        val sound = awaitStart(2)

        dao.holdUpdates { it == DownloadState.COMPLETED }
        downloader.finish(sound, AUDIO)
        awaitTask { it.state == DownloadState.COMPLETED }
        dao.awaitUpdateHeld()

        val path = manager.downloads.value.single().filePath!!
        val pictureFile = File("$path.video")
        val soundFile = File("$path.audio")
        assertTrue("picture deleted before COMPLETED was persisted", pictureFile.isFile)
        assertTrue("sound deleted before COMPLETED was persisted", soundFile.isFile)
        assertEquals("Room still holds DOWNLOADING before persist finishes", DownloadState.DOWNLOADING, rows.getById(1)!!.state)

        // Simulate a process kill before Room persist finishes: old manager dies, new manager restores as PAUSED
        // and resumes by re-joining the intact tracks without re-downloading.
        manager.drainBackgroundWork(settleMillis = 0)
        dao.releaseUpdates()
        val restarted = newManager()
        restarted.restore()
        assertEquals(DownloadState.PAUSED, restarted.downloads.value.single().state)
        val startsBeforeResume = downloader.starts.size
        restarted.resumeDownload(1)
        awaitTask(restarted) { it.state == DownloadState.COMPLETED }
        awaitRow { it.state == DownloadState.COMPLETED }

        assertEquals("resuming after crash re-downloaded tracks instead of only re-joining", startsBeforeResume, downloader.starts.size)
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while ((pictureFile.exists() || soundFile.exists()) && System.currentTimeMillis() < deadline) delay(20)
        assertFalse("picture should be deleted after COMPLETED is persisted", pictureFile.exists())
        assertFalse("sound should be deleted after COMPLETED is persisted", soundFile.exists())
    }

    // ---- post-commit gallery export races & restart recovery ---- //

    @Test
    fun `pauseDownload and cancelDownload during gallery export do not revert a committed COMPLETED task`() = runBlocking {
        manager.restore()
        gallery.hold()
        manager.startDownload(request(withSound = false))
        val transfer = awaitStart(1)
        downloader.finish(transfer, VIDEO)

        awaitTask { it.state == DownloadState.COMPLETED }
        gallery.awaitStarted()

        manager.pauseDownload(1)
        manager.cancelDownload(1)
        awaitRow { it.state == DownloadState.COMPLETED }
        assertEquals(DownloadState.COMPLETED, manager.downloads.value.single().state)
        assertEquals(DownloadState.COMPLETED, rows.getById(1)!!.state)

        gallery.release()
        awaitTask { it.exportedUri == "content://media/external/video/1" }
        awaitRow { it.exportedUri == "content://media/external/video/1" }
        assertEquals(DownloadState.COMPLETED, manager.downloads.value.single().state)
    }

    @Test
    fun `concurrent updateSubtitlePipeline during gallery export survives when exportedUri lands`() = runBlocking {
        manager.restore()
        gallery.hold()
        val req = request(withSound = false).copy(
            subtitlePipeline = SubtitlePipeline(
                makeSubtitles = true,
                targetLanguage = "en",
                stage = SubtitlePipelineStage.PENDING,
            ),
        )
        manager.startDownload(req)
        downloader.finish(awaitStart(1), VIDEO)

        awaitTask { it.state == DownloadState.COMPLETED }
        gallery.awaitStarted()

        manager.updateSubtitlePipeline(1) {
            it.copy(stage = SubtitlePipelineStage.TRANSCRIBING)
        }
        gallery.release()

        val done = awaitTask { it.exportedUri == "content://media/external/video/1" }
        assertEquals(SubtitlePipelineStage.TRANSCRIBING, done.subtitlePipeline?.stage)
        awaitRow { it.exportedUri == "content://media/external/video/1" }
        assertEquals(SubtitlePipelineStage.TRANSCRIBING.name, rows.getById(1)!!.subtitleStage)
    }

    @Test
    fun `deleteTask during a gallery copy on the IO dispatcher still deletes the MediaStore Uri it made`() = runBlocking {
        manager.restore()
        gallery.hold()
        gallery.onIoDispatcher = true
        manager.startDownload(request(withSound = false))
        downloader.finish(awaitStart(1), VIDEO)

        awaitTask { it.state == DownloadState.COMPLETED }
        gallery.awaitStarted()

        manager.deleteTask(1)
        gallery.release()

        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (gallery.deleted.isEmpty() && System.currentTimeMillis() < deadline) delay(20)
        assertEquals(
            "the copy made after the delete must leave the gallery",
            listOf("content://media/external/video/1"),
            gallery.deleted.toList(),
        )
        assertTrue(manager.downloads.value.isEmpty())
    }

    @Test
    fun `deleteTask during gallery export cancels export and deletes the resulting MediaStore Uri`() = runBlocking {
        manager.restore()
        gallery.hold()
        manager.startDownload(request(withSound = false))
        downloader.finish(awaitStart(1), VIDEO)

        awaitTask { it.state == DownloadState.COMPLETED }
        gallery.awaitStarted()

        manager.deleteTask(1)
        gallery.release()

        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (gallery.deleted.isEmpty() && System.currentTimeMillis() < deadline) delay(20)
        assertEquals(listOf("content://media/external/video/1"), gallery.deleted.toList())
        assertTrue(manager.downloads.value.isEmpty())
        assertNull(rows.getById(1))
    }

    @Test
    fun `restore recovers pending gallery export and cleans up leftover work files for completed rows`() = runBlocking {
        val dir = File(context.filesDir, "downloads").apply { mkdirs() }
        val finishedFile = File(dir, "Saved.mp4").apply { writeBytes(VIDEO) }
        val leftoverVideo = File("${finishedFile.path}.video").apply { writeBytes(VIDEO) }
        val leftoverAudio = File("${finishedFile.path}.audio").apply { writeBytes(AUDIO) }
        rows.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = 1,
                    url = VIDEO_URL,
                    pageUrl = PAGE,
                    fileName = finishedFile.name,
                    mimeType = "video/mp4",
                    filePath = finishedFile.absolutePath,
                    exportedUri = null,
                    downloadedBytes = VIDEO.size.toLong(),
                    totalBytes = VIDEO.size.toLong(),
                    state = DownloadState.COMPLETED,
                ),
            ),
        )
        // A cache-only completed stream (filePath == null) must NOT trigger gallery export.
        rows.insert(
            DownloadEntity.fromTask(
                DownloadTask(
                    id = 2,
                    url = "https://cdn.example/live/master.m3u8",
                    pageUrl = PAGE,
                    fileName = "Stream.mp4",
                    mimeType = "application/x-mpegURL",
                    filePath = null,
                    exportedUri = null,
                    downloadedBytes = 1000L,
                    totalBytes = 1000L,
                    state = DownloadState.COMPLETED,
                ),
            ),
        )

        manager.restore()

        val exported = awaitTask { it.id == 1L && it.exportedUri == "content://media/external/video/1" }
        assertEquals(DownloadState.COMPLETED, exported.state)
        awaitRow { it.exportedUri == "content://media/external/video/1" }
        assertFalse("leftover .video should be cleaned up on restore", leftoverVideo.exists())
        assertFalse("leftover .audio should be cleaned up on restore", leftoverAudio.exists())
        assertEquals("only the file-backed completed task should export", 1, gallery.exports.size)
    }

    // ---- stale 401/403 callback races and same-run metadata updates during refresh ---- //

    @Test
    fun `a stale 403 callback arriving across pause and resume never consumes the new run's automatic refresh`(): Unit = runBlocking {
        val lookups = AtomicInteger()
        val mgr = newManager(
            relookup = { _, _ ->
                lookups.incrementAndGet()
                FRESH_ONE
            },
        )
        mgr.restore()

        // Helper that races a stale 403 callback against a pause+resume between run check and refresh claim.
        suspend fun verifyStale403DoesNotStealRefresh(target: DownloadManager, staleStart: RaceDownloader.Start) {
            val beforeLookups = lookups.get()
            val expectedResumeIndex = downloader.starts.size + 1
            val stale403 = object : IOException() {
                private val triggered = AtomicBoolean(false)
                override val message: String
                    get() {
                        if (triggered.compareAndSet(false, true)) {
                            target.pauseDownload(1)
                            runBlocking { awaitTask(target) { it.state == DownloadState.PAUSED } }
                            target.resumeDownload(1)
                            runBlocking { awaitStart(expectedResumeIndex) }
                        }
                        return "HTTP 403: Forbidden"
                    }
            }
            staleStart.onComplete(Result.failure(stale403))

            assertEquals("stale callback must not trigger a lookup", beforeLookups, lookups.get())
            val newRunStart = downloader.starts[expectedResumeIndex - 1]
            // Now the new run hits its first 403: it must still get its automatic refresh instead of RefusedAgain.
            newRunStart.onComplete(Result.failure(IOException("HTTP 403: Forbidden")))
            val refreshed = awaitStart(expectedResumeIndex + 1)
            assertEquals("new run must auto-refresh to the fresh address", FRESH_ONE.picture.url, refreshed.url)
            assertEquals(beforeLookups + 1, lookups.get())
        }

        // 1. First start entry path
        mgr.startDownload(request(withSound = false))
        verifyStale403DoesNotStealRefresh(mgr, awaitStart(1))

        // 2. Resume from PAUSED entry path
        mgr.pauseDownload(1)
        awaitTask(mgr) { it.state == DownloadState.PAUSED }
        val beforeResume = downloader.starts.size
        mgr.resumeDownload(1)
        verifyStale403DoesNotStealRefresh(mgr, awaitStart(beforeResume + 1))

        // 3. Try again after non-denied failure (HTTP 500) entry path
        downloader.starts.last().onComplete(Result.failure(IOException("HTTP 500: Server Error")))
        awaitTask(mgr) { it.state == DownloadState.FAILED }
        val beforeRetry = downloader.starts.size
        mgr.resumeDownload(1)
        verifyStale403DoesNotStealRefresh(mgr, awaitStart(beforeRetry + 1))

        // 4. Restored after restart entry path
        mgr.pauseDownload(1)
        awaitRow { it.state == DownloadState.PAUSED }
        val restarted = newManager(
            relookup = { _, _ ->
                lookups.incrementAndGet()
                FRESH_ONE
            },
        )
        restarted.restore()
        val beforeRestored = downloader.starts.size
        restarted.resumeDownload(1)
        verifyStale403DoesNotStealRefresh(restarted, awaitStart(beforeRestored + 1))

        // Finish cleanly
        downloader.finish(downloader.starts.last(), FRESH_VIDEO)
        awaitTask(restarted) { it.state == DownloadState.COMPLETED }
    }

    @Test
    fun `updateSubtitlePipeline during an in-flight refreshAddresses survives in memory and in Room`() = runBlocking {
        val lookupStarted = CompletableDeferred<Unit>()
        val lookupGate = CompletableDeferred<FreshTracks?>()
        val mgr = newManager(
            relookup = { _, _ ->
                lookupStarted.complete(Unit)
                lookupGate.await()
            },
        )
        mgr.restore()
        val req = request(withSound = false).copy(
            subtitlePipeline = SubtitlePipeline(
                makeSubtitles = true,
                targetLanguage = "en",
                stage = SubtitlePipelineStage.PENDING,
            ),
        )
        mgr.startDownload(req)
        awaitStart(1).onComplete(Result.failure(IOException("HTTP 403: Forbidden")))
        lookupStarted.await()

        // Mutate subtitlePipeline while refreshAddresses is suspended in relookup.find.
        mgr.updateSubtitlePipeline(1) {
            it.copy(stage = SubtitlePipelineStage.TRANSCRIBING)
        }
        lookupGate.complete(FRESH_ONE)

        val fresh = awaitStart(2)
        assertEquals(FRESH_ONE.picture.url, fresh.url)
        val live = mgr.downloads.value.single()
        assertEquals(
            "refreshAddresses must preserve same-run subtitlePipeline updates in memory",
            SubtitlePipelineStage.TRANSCRIBING,
            live.subtitlePipeline?.stage,
        )
        awaitRow { it.url == FRESH_ONE.picture.url }
        assertEquals(
            "refreshAddresses must preserve same-run subtitlePipeline updates in Room",
            SubtitlePipelineStage.TRANSCRIBING.name,
            rows.getById(1)!!.subtitleStage,
        )

        // Also cover Try-again eager refresh after a restored 403 failure.
        val retryStarted = CompletableDeferred<Unit>()
        val retryGate = CompletableDeferred<FreshTracks?>()
        rows.update(
            rows.getById(1)!!.copy(
                url = VIDEO_URL,
                state = DownloadState.FAILED,
                errorKind = "HTTP",
                errorCode = 403,
                subtitleStage = SubtitlePipelineStage.PENDING.name,
            ),
        )
        val restarted = newManager(
            relookup = { _, _ ->
                retryStarted.complete(Unit)
                retryGate.await()
            },
        )
        restarted.restore()
        val beforeRetryStart = downloader.starts.size
        restarted.resumeDownload(1)
        retryStarted.await()

        restarted.updateSubtitlePipeline(1) {
            it.copy(stage = SubtitlePipelineStage.TRANSLATING)
        }
        retryGate.complete(FRESH_ONE)

        val retriedFresh = awaitStart(beforeRetryStart + 1)
        assertEquals(FRESH_ONE.picture.url, retriedFresh.url)
        assertEquals(
            "Try-again refreshAddresses must preserve same-run subtitlePipeline updates in memory",
            SubtitlePipelineStage.TRANSLATING,
            restarted.downloads.value.single().subtitlePipeline?.stage,
        )
        awaitRow { it.url == FRESH_ONE.picture.url && it.subtitleStage == SubtitlePipelineStage.TRANSLATING.name }
    }

    // ---- startRun guards, atomic pause/cancel, low-disk pre-flight, and fetchTrack failRun ---- //

    @Test
    fun `pre-pause double-tap Resume on engine download does not resurrect after pause or cancel`() = runBlocking {
        for (stopState in listOf(DownloadState.PAUSED, DownloadState.CANCELLED)) {
            rows.delete(1)
            downloader.starts.clear()
            downloader.events.clear()
            val taps = TwoTaps()
            val mgr = newManager(freeBytes = taps.space, relookup = { _, _ -> FRESH_ONE })
            mgr.restore()
            mgr.startDownload(request(withSound = false))
            awaitStart(1)
            mgr.pauseDownload(1)
            awaitRow { it.state == DownloadState.PAUSED }

            mgr.beforeResumeTakes = taps.holdSecond
            taps.tapTwice { mgr.resumeDownload(1) }
            taps.awaitSecondHeld()
            awaitStart(2)

            if (stopState == DownloadState.PAUSED) mgr.pauseDownload(1) else mgr.cancelDownload(1)
            awaitTask(mgr) { it.state == stopState }
            taps.releaseSecond()
            taps.awaitSecondExited()
            mgr.drainBackgroundWork()

            assertEquals("stale pre-pause tap must not resurrect $stopState", stopState, mgr.downloads.value.single().state)
            assertEquals("no third transfer should start after $stopState", 2, downloader.starts.size)
        }
    }

    @Test
    fun `pre-pause double-tap Try again on engine download does not resurrect after pause or cancel`() = runBlocking {
        for (stopState in listOf(DownloadState.PAUSED, DownloadState.CANCELLED)) {
            rows.delete(1)
            downloader.starts.clear()
            downloader.events.clear()
            val taps = TwoTaps()
            val lookups = AtomicInteger()
            val mgr = newManager(
                freeBytes = taps.space,
                relookup = { _, _ ->
                    when (lookups.incrementAndGet()) {
                        1 -> null // fail initial automatic refresh -> FAILED(403)
                        2 -> FRESH_ONE.also { taps.awaitSecondHeld() }
                        else -> FRESH_ONE
                    }
                },
            )
            mgr.restore()
            mgr.startDownload(request(withSound = false))
            awaitStart(1).onComplete(Result.failure(IOException("HTTP 403: Forbidden")))
            awaitRow { it.state == DownloadState.FAILED }

            mgr.beforeResumeTakes = taps.holdSecond
            taps.tapTwice { mgr.resumeDownload(1) }
            taps.awaitSecondHeld()
            awaitStart(2)

            if (stopState == DownloadState.PAUSED) mgr.pauseDownload(1) else mgr.cancelDownload(1)
            awaitTask(mgr) { it.state == stopState }
            taps.releaseSecond()
            taps.awaitSecondExited()
            mgr.drainBackgroundWork()

            assertEquals("stale Try again tap must not resurrect $stopState", stopState, mgr.downloads.value.single().state)
            assertEquals("no third transfer should start after $stopState", 2, downloader.starts.size)
        }
    }

    @Test
    fun `stale retryDeniedStream tap does not resurrect a paused or cancelled stream`() = runBlocking {
        for (stopState in listOf(DownloadState.PAUSED, DownloadState.CANCELLED)) {
            rows.delete(1)
            val lookups = AtomicInteger()
            val lookupStarted = CompletableDeferred<Unit>()
            val lookupGate = CompletableDeferred<FreshTracks?>()
            val checks = AtomicInteger()
            val secondInSpaceCheck = CountDownLatch(1)
            val releaseSecond = CountDownLatch(1)
            val mgr = newManager(
                freeBytes = {
                    if (checks.incrementAndGet() == 1) {
                        // The first goes on only once the second is in as well: earlier, the second tap finds nothing to resume
                        secondInSpaceCheck.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    } else {
                        secondInSpaceCheck.countDown()
                        releaseSecond.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    }
                    Long.MAX_VALUE
                },
                relookup = { _, _ ->
                    lookups.incrementAndGet()
                    lookupStarted.complete(Unit)
                    lookupGate.await()
                },
            )
            rows.insert(
                DownloadEntity.fromTask(
                    DownloadTask(
                        id = 1,
                        url = "https://cdn.example/live/master.m3u8",
                        pageUrl = PAGE,
                        fileName = "Stream.mp4",
                        mimeType = "application/x-mpegURL",
                        state = DownloadState.FAILED,
                        error = DownloadError.HttpStatus(403),
                        lookup = LookupSource(PAGE),
                    ),
                ),
            )
            mgr.restore()

            mgr.resumeDownload(1)
            mgr.resumeDownload(1)
            lookupStarted.await()
            assertTrue("second tap never reached storage check", secondInSpaceCheck.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))

            if (stopState == DownloadState.PAUSED) mgr.pauseDownload(1) else mgr.cancelDownload(1)
            awaitTask(mgr) { it.state == stopState }
            lookupGate.complete(null)
            releaseSecond.countDown()
            mgr.drainBackgroundWork()

            assertEquals("stale retryDeniedStream tap must not resurrect $stopState", stopState, mgr.downloads.value.single().state)
            assertEquals("stale retryDeniedStream tap must not call relookup again", 1, lookups.get())
        }
    }

    @Test
    fun `low-disk checkStorageForResume racing with pause or cancel does not overwrite with StorageFull`() = runBlocking {
        for (stopState in listOf(DownloadState.PAUSED, DownloadState.CANCELLED)) {
            rows.delete(1)
            downloader.starts.clear()
            val enteredFreeBytes = CountDownLatch(1)
            val releaseFreeBytes = CountDownLatch(1)
            val armed = AtomicBoolean(false)
            val mgr = newManager(
                freeBytes = {
                    if (armed.get()) {
                        enteredFreeBytes.countDown()
                        releaseFreeBytes.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        0L
                    } else {
                        Long.MAX_VALUE
                    }
                },
            )
            mgr.restore()
            mgr.startDownload(request(withSound = false))
            awaitStart(1)
            mgr.waitForNetwork(1)
            awaitTask(mgr) { it.state == DownloadState.WAITING_FOR_NETWORK }

            armed.set(true)
            mgr.resumeDownload(1)
            assertTrue("resume never reached freeBytes", enteredFreeBytes.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))

            if (stopState == DownloadState.PAUSED) mgr.pauseDownload(1) else mgr.cancelDownload(1)
            awaitTask(mgr) { it.state == stopState }

            releaseFreeBytes.countDown()
            mgr.drainBackgroundWork()

            val task = mgr.downloads.value.single()
            assertEquals("low-disk check must not overwrite $stopState with FAILED", stopState, task.state)
            assertNull("error must remain null after $stopState", task.error)
        }
    }

    @Test
    fun `pause and cancel during WAITING_FOR_NETWORK commit atomically and never clobber a newer resume`() = runBlocking {
        for (stopAction in listOf("pause", "cancel")) {
            rows.delete(1)
            downloader.starts.clear()
            downloader.events.clear()
            val mgr = newManager()
            mgr.restore()
            mgr.startDownload(request(withSound = false))
            awaitStart(1)
            mgr.waitForNetwork(1)
            awaitTask(mgr) { it.state == DownloadState.WAITING_FOR_NETWORK }

            val observedStateInCancel = AtomicBoolean(false)
            val expectedStopState = if (stopAction == "pause") DownloadState.PAUSED else DownloadState.CANCELLED
            downloader.onCancel = {
                observedStateInCancel.set(mgr.downloads.value.single().state == expectedStopState)
                mgr.resumeDownload(1)
                runBlocking { awaitStart(2) }
            }

            if (stopAction == "pause") mgr.pauseDownload(1) else mgr.cancelDownload(1)
            mgr.drainBackgroundWork()

            assertTrue(
                "$stopAction must commit $expectedStopState inside lockOf before downloader.cancel",
                observedStateInCancel.get(),
            )
            assertEquals(
                "$stopAction must not clobber a newer run started while stopping",
                DownloadState.DOWNLOADING,
                mgr.downloads.value.single().state,
            )
            assertEquals(2, downloader.starts.size)
        }
    }

    @Test
    fun `pause and cancel during DOWNLOADING commit atomically before stopping the transfer`() = runBlocking {
        for (stopAction in listOf("pause", "cancel")) {
            rows.delete(1)
            downloader.starts.clear()
            downloader.events.clear()
            val mgr = newManager()
            mgr.restore()
            mgr.startDownload(DetectedMedia(url = VIDEO_URL, pageUrl = PAGE, mimeType = "video/mp4", source = DetectionSource.NETWORK))
            awaitStart(1)

            val observedStateInCancel = AtomicBoolean(false)
            val expectedStopState = if (stopAction == "pause") DownloadState.PAUSED else DownloadState.CANCELLED
            downloader.onCancel = {
                observedStateInCancel.set(mgr.downloads.value.single().state == expectedStopState)
                mgr.resumeDownload(1)
                runBlocking { awaitStart(2) }
            }

            if (stopAction == "pause") mgr.pauseDownload(1) else mgr.cancelDownload(1)
            mgr.drainBackgroundWork()

            assertTrue(
                "$stopAction must commit $expectedStopState before downloader.cancel",
                observedStateInCancel.get(),
            )
            assertEquals(
                "$stopAction must not overwrite a newer run started during downloader.cancel",
                DownloadState.DOWNLOADING,
                mgr.downloads.value.single().state,
            )
            assertEquals(2, downloader.starts.size)
        }
    }

    @Test
    fun `auto-resume on reconnect racing with pause or cancel never resurrects engine, plain HTTP, archive, or stream`() = runBlocking {
        class SimpleNetworkMonitor(initialOnline: Boolean) : NetworkMonitor {
            private val _online = MutableStateFlow(initialOnline)
            override val isOnline: StateFlow<Boolean> = _online.asStateFlow()
            fun setOnline(v: Boolean) {
                _online.value = v
            }
        }

        val archiveLister = object : ArchiveLister {
            override suspend fun list(source: String, list: File, stop: File, onFound: (Int) -> Unit) {
                list.writeText("""{"name": "a.jpg", "url": "$VIDEO_URL", "http_headers": {}}""")
                onFound(1)
            }
        }

        // Verify across engine, plain HTTP, archive, and stream: pause/cancel on WAITING_FOR_NETWORK commits
        // atomically before stop, and a reconnect firing on low disk or during stop never resurrects or fails it.
        for (kind in listOf("engine", "http", "archive", "stream")) {
            for (stopState in listOf(DownloadState.PAUSED, DownloadState.CANCELLED)) {
                rows.delete(1)
                downloader.starts.clear()
                downloader.events.clear()
                val monitor = SimpleNetworkMonitor(initialOnline = false)
                val enteredFreeBytes = CountDownLatch(1)
                val releaseFreeBytes = CountDownLatch(1)
                val armed = AtomicBoolean(false)
                val mgr = newManager(
                    freeBytes = {
                        if (armed.get()) {
                            enteredFreeBytes.countDown()
                            releaseFreeBytes.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                            0L
                        } else {
                            Long.MAX_VALUE
                        }
                    },
                    networkMonitor = monitor,
                    archiveLister = archiveLister,
                )
                val entity = when (kind) {
                    "engine" -> DownloadEntity.fromTask(
                        DownloadTask(
                            id = 1,
                            url = VIDEO_URL,
                            pageUrl = PAGE,
                            fileName = "engine.mp4",
                            mimeType = "video/mp4",
                            requestHeaders = mapOf("User-Agent" to "UA"),
                            state = DownloadState.WAITING_FOR_NETWORK,
                            lookup = LookupSource(PAGE),
                        ),
                    )
                    "http" -> DownloadEntity.fromTask(
                        DownloadTask(
                            id = 1,
                            url = VIDEO_URL,
                            pageUrl = PAGE,
                            fileName = "plain.mp4",
                            mimeType = "video/mp4",
                            state = DownloadState.WAITING_FOR_NETWORK,
                        ),
                    )
                    "archive" -> DownloadEntity.fromTask(
                        DownloadTask(
                            id = 1,
                            url = "https://example.com/gallery",
                            pageUrl = "https://example.com/gallery",
                            fileName = "gallery.zip",
                            mimeType = "application/zip",
                            state = DownloadState.WAITING_FOR_NETWORK,
                        ),
                    )
                    else -> DownloadEntity.fromTask(
                        DownloadTask(
                            id = 1,
                            url = "https://cdn.example/live/master.m3u8",
                            pageUrl = PAGE,
                            fileName = "stream.mp4",
                            mimeType = "application/x-mpegURL",
                            state = DownloadState.WAITING_FOR_NETWORK,
                        ),
                    )
                }
                rows.insert(entity)
                mgr.restore()
                awaitTask(mgr) { it.state == DownloadState.WAITING_FOR_NETWORK }

                armed.set(true)
                monitor.setOnline(true)
                assertTrue("$kind reconnect never reached freeBytes", enteredFreeBytes.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))

                if (stopState == DownloadState.PAUSED) mgr.pauseDownload(1) else mgr.cancelDownload(1)
                awaitTask(mgr) { it.state == stopState }
                releaseFreeBytes.countDown()
                mgr.drainBackgroundWork()

                val finalTask = mgr.downloads.value.single()
                assertEquals("$kind reconnect must not overwrite $stopState", stopState, finalTask.state)
                assertNull("$kind reconnect must not leave an error after $stopState", finalTask.error)
                assertTrue("$kind reconnect must not start any transfer after $stopState", downloader.starts.isEmpty())
            }
        }
    }

    @Test
    fun `fetchTrack rename failure uses failRun synchronously so a newer run is not clobbered`() = runBlocking {
        manager.restore()
        manager.startDownload(request(withSound = true))
        val pic = awaitStart(1)
        // Do not write pic.saveFile (.part), so part.renameTo(whole) fails.
        assertFalse(pic.saveFile.exists())

        pic.onComplete(Result.success(pic.saveFile))
        // With failRun, the failure commits synchronously inside withRun(t.id, run) before onComplete returns,
        // rather than launching an unguarded async failTask coroutine that could clobber a later resume.
        assertEquals(
            "fetchTrack rename failure must commit FAILED synchronously inside withRun",
            DownloadState.FAILED,
            manager.downloads.value.single().state,
        )

        // Immediately resuming starts a fresh run that must stay DOWNLOADING once background work drains.
        manager.resumeDownload(1)
        awaitStart(2)
        manager.drainBackgroundWork()
        assertEquals(
            "newer run started after rename failure must not be overwritten by a stale async failTask",
            DownloadState.DOWNLOADING,
            manager.downloads.value.single().state,
        )
    }

    /**
     * Once Room's writes have settled it holds [fresh]'s address and identity, downloading; a restart lists the
     * download with them, paused.
     */
    private suspend fun assertStoredAndRestoredWith(fresh: FreshTrack) {
        managers.last().drainBackgroundWork()
        val row = rows.getById(1)!!
        assertEquals("Room holds another address than the bytes being fetched", fresh.url, row.url)
        assertEquals(DownloadState.DOWNLOADING, row.state)

        val restarted = newManager(relookup = { _, _ -> FRESH_ONE })
        restarted.restore()
        val restored = restarted.downloads.value.single()
        assertEquals(fresh.url, restored.url)
        assertEquals(fresh.identity, restored.lookup?.picture)
        assertEquals(DownloadState.PAUSED, restored.state)
    }

    private suspend fun awaitRow(predicate: (DownloadEntity) -> Boolean) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (rows.getById(1)?.let(predicate) == true) return
            delay(20)
        }
        throw AssertionError("Room never got there: ${rows.getById(1)}")
    }

    /**
     * Two taps of Resume or Try again on one download, both made before either goes on (the first tap's space check
     * waits for the second tap). The second to reach [DownloadManager.beforeResumeTakes], its wait for a hand-over
     * done and the download's lock not yet taken, is held there until [releaseSecond].
     */
    private class TwoTaps {
        @Volatile
        private var armed = false
        private val checks = AtomicInteger()
        private val tapped = CountDownLatch(1)
        private val takes = AtomicInteger()
        private val secondHeld = CountDownLatch(1)
        private val secondGoes = CountDownLatch(1)
        private val secondExited = CountDownLatch(1)

        val takesCount: Int
            get() = takes.get()

        val space: (File) -> Long = {
            if (armed && checks.incrementAndGet() == 1) tapped.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            Long.MAX_VALUE
        }

        val holdSecond: (Long) -> Unit = {
            if (takes.incrementAndGet() == 2) {
                secondHeld.countDown()
                try {
                    secondGoes.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } finally {
                    secondExited.countDown()
                }
            }
        }

        fun tapTwice(tap: () -> Unit) {
            armed = true
            tap()
            tap()
            tapped.countDown()
        }

        fun awaitSecondHeld() = assertTrue("the second tap never came", secondHeld.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))

        fun releaseSecond() = secondGoes.countDown()

        fun awaitSecondExited() = assertTrue("the second tap never resumed", secondExited.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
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
        const val PAGE = "https://www.youtube.com/watch?v=jNQXAC9IVRw"
        const val VIDEO_URL = "https://cdn.example/video"
        const val AUDIO_URL = "https://cdn.example/audio"
        val VIDEO = ByteArray(400) { 1 }
        val AUDIO = ByteArray(100) { 2 }
        val FRESH_VIDEO = ByteArray(300) { 3 }
        val FRESH_AUDIO = ByteArray(50) { 4 }
        val FRESH_PREFIX = ByteArray(120) { 5 }
        val FRESH_ONE = FreshTracks(
            FreshTrack("https://cdn.example/video-fresh", mapOf("User-Agent" to "UA"), TrackIdentity("18", 400L, "2")),
            null,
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

    @Volatile
    private var updateHold: Pair<(DownloadState) -> Boolean, CompletableDeferred<Unit>>? = null
    private val updatesHeld = AtomicInteger()

    /** Holds every update of a row, or of its state, to a state [which] matches, from now until [releaseUpdates]. */
    fun holdUpdates(which: (DownloadState) -> Boolean) {
        updateHold = which to CompletableDeferred()
    }

    fun releaseUpdates() {
        updateHold?.second?.complete(Unit)
        updateHold = null
    }

    suspend fun awaitUpdateHeld() = withTimeout(10_000L) { while (updatesHeld.get() == 0) delay(10) }

    override suspend fun insert(task: DownloadEntity) {
        hold?.let {
            entered.complete(Unit)
            it.await()
        }
        real.insert(task)
    }

    private suspend fun maybeHold(state: DownloadState) {
        updateHold?.takeIf { (which, _) -> which(state) }?.let { (_, gate) ->
            updatesHeld.incrementAndGet()
            gate.await()
        }
    }

    override suspend fun update(task: DownloadEntity) {
        maybeHold(task.state)
        real.update(task)
        otherWrites.incrementAndGet()
    }

    override suspend fun updateState(id: Long, state: DownloadState, now: Long) {
        maybeHold(state)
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
        /** The address Room held for the download when this transfer started. */
        val stored: String?,
        val onMeta: ((String?) -> Unit)?,
        val saveFile: File,
        val fromBytes: Long,
        val onProgress: (Long, Long?) -> Unit,
        val onComplete: (Result<File>) -> Unit,
    )

    val starts = CopyOnWriteArrayList<Start>()

    @Volatile
    var stored: () -> String? = { null }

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
        starts += Start(url, stored(), onMeta, saveFile, fromBytes, onProgress, onComplete)
    }

    /** Runs once, inside the next cancel: what arrives from the transfer as it is being stopped. */
    @Volatile
    var onCancel: (() -> Unit)? = null

    override fun cancel(taskId: Long) {
        events += "cancel"
        onCancel?.also { onCancel = null }?.invoke()
    }

    /** Writes [bytes] the way a transfer that is still running would have, and reports them. */
    fun write(start: Start, bytes: ByteArray) {
        start.saveFile.parentFile?.mkdirs()
        start.saveFile.writeBytes(bytes)
        start.onProgress(bytes.size.toLong(), null)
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
    @Volatile
    var lastOutput: File? = null
    val ended = AtomicInteger()

    /** What each join read, in order, recorded as soon as it starts. */
    val reads = CopyOnWriteArrayList<String>()

    override fun merge(picture: File, sound: File, output: File, container: JoinContainer) {
        lastOutput = output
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

/**
 * Deterministic gallery exporter for tests: can hold an export in flight using a non-cancellable latch (simulating
 * blocking MediaStore copy I/O that returns a Uri even if cancelled mid-copy) and records all exported and deleted Uris.
 */
private class FakeGalleryExporter : GalleryExporter {
    private val nextId = AtomicInteger()
    val exports = CopyOnWriteArrayList<String>()
    val deleted = CopyOnWriteArrayList<String>()

    @Volatile
    private var gate: CountDownLatch? = null
    private val started = CountDownLatch(1)

    fun hold() {
        gate = CountDownLatch(1)
    }

    fun release() {
        gate?.countDown()
    }

    fun awaitStarted() = assertTrue("gallery export never started", started.await(10, TimeUnit.SECONDS))

    /** Copies on Dispatchers.IO as [exportToMediaStore] does, so a cancelled caller loses the Uri it returns. */
    @Volatile
    var onIoDispatcher = false

    override suspend fun export(file: File, displayName: String, mimeType: String): String {
        val uri = "content://media/external/video/${nextId.incrementAndGet()}"
        exports += uri
        started.countDown()
        if (onIoDispatcher) {
            withContext(Dispatchers.IO) { gate?.await(10, TimeUnit.SECONDS) }
        } else {
            gate?.await(10, TimeUnit.SECONDS)
        }
        return uri
    }

    override fun delete(uri: String) {
        deleted += uri
    }
}
