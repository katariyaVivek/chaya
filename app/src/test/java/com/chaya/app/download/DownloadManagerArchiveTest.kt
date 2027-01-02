package com.chaya.app.download

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.DownloadDao
import com.chaya.app.database.DownloadEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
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
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

/**
 * A ZIP archive of many files (everything an account has posted): listed, fetched one by one, packed. The
 * real manager and a real Room database run against a stand-in lister and file server.
 */
@RunWith(RobolectricTestRunner::class)
// Not Chaya's own application: its start-up runs a second DownloadManager, which tidies the same folder
@Config(sdk = [35], application = Application::class)
class DownloadManagerArchiveTest {

    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private lateinit var rows: DownloadDao
    private lateinit var dao: HoldingArchiveDao
    private val server = FileServer()
    private val lister = FakeLister()
    private val managers = mutableListOf<DownloadManager>()
    private lateinit var manager: DownloadManager

    private val request = ArchiveRequest(
        source = "${ARCHIVE_SCHEME}instagram:someone",
        fileName = "someone (Instagram).zip",
        title = "@someone · Instagram posts",
        pageUrl = "https://www.instagram.com/someone/",
    )

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "downloads").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        rows = db.downloadDao()
        dao = HoldingArchiveDao(rows)
        manager = newManager()
    }

    @After
    fun tearDown() {
        dao.release()
        runBlocking { managers.forEach { it.drainBackgroundWork() } }
        db.close()
        File(context.filesDir, "downloads").deleteRecursively()
    }

    private fun newManager(
        archiveLister: ArchiveLister? = lister,
        downloader: MediaDownloader = server,
        networkMonitor: NetworkMonitor? = null,
    ) = DownloadManager(
        context, dao, downloader, freeBytes = { Long.MAX_VALUE }, archiveLister = archiveLister,
        archiveRetryDelaysMillis = listOf(10L, 10L, 10L),
        networkMonitor = networkMonitor,
    ).also { managers += it }

    @Test
    fun `every listed file is fetched and packed into one ZIP, and nothing is left behind`() = runBlocking {
        lister.entries = listOf("2024-05-01 A 1.jpg" to "https://cdn/a1", "2024-05-01 A 2.mp4" to "https://cdn/a2")
        manager.restore()

        manager.startArchive(request)
        val done = awaitTask { it.state == DownloadState.COMPLETED }

        assertEquals(listOf(request.source), lister.sources)
        assertEquals(listOf("https://cdn/a1", "https://cdn/a2"), server.asked)
        assertEquals("no browser cookies are sent with an archive's files", listOf(null, null), server.cookies)
        assertEquals("application/zip", done.mimeType)
        assertEquals("someone (Instagram).zip", done.fileName)
        assertNull(done.step)
        val zip = File(done.filePath!!)
        assertEquals(
            mapOf("2024-05-01 A 1.jpg" to "https://cdn/a1", "2024-05-01 A 2.mp4" to "https://cdn/a2"),
            contents(zip),
        )
        assertEquals(zip.length(), done.totalBytes)
        val itemsFolder = File("${zip.path}.items")
        manager.drainBackgroundWork()
        assertFalse("the working folder is removed", itemsFolder.exists())
    }

    @Test
    fun `a file the site no longer has is skipped and named in the archive`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a", "gone.jpg" to "https://cdn/gone", "c.jpg" to "https://cdn/c")
        server.answer = { url -> if (url.endsWith("gone")) Result.failure(IOException("HTTP 404: Not Found")) else Result.success(url.toByteArray()) }
        manager.restore()

        manager.startArchive(request)
        val done = awaitTask { it.state == DownloadState.COMPLETED }

        val zip = contents(File(done.filePath!!))
        assertEquals(setOf("a.jpg", "c.jpg", "not-saved.txt"), zip.keys)
        assertTrue(zip.getValue("not-saved.txt").contains("gone.jpg"))
    }

    @Test
    fun `a connection that stays down fails the archive after its tries, and a retry carries on without fetching anything twice`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b", "c.jpg" to "https://cdn/c")
        val drops = AtomicInteger(4) // the first ask and its three tries
        server.answer = { url ->
            if (url.endsWith("/b") && drops.getAndDecrement() > 0) Result.failure(SocketTimeoutException("timeout"))
            else Result.success(url.toByteArray())
        }
        manager.restore()

        manager.startArchive(request)
        val failed = awaitTask { it.state == DownloadState.FAILED }
        assertTrue(failed.error is DownloadError.Network)
        assertEquals(List(4) { "https://cdn/b" }, server.asked.filter { it.endsWith("/b") })

        manager.resumeDownload(failed.id)
        awaitTask { it.state == DownloadState.COMPLETED }

        assertEquals(listOf("https://cdn/a") + List(5) { "https://cdn/b" } + "https://cdn/c", server.asked)
        assertEquals("listed once", 1, lister.sources.size)
    }

    @Test
    fun `a file that fails on the way is asked for again, and the archive carries on by itself`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b", "c.jpg" to "https://cdn/c")
        val busy = AtomicInteger(1)
        server.answer = { url ->
            if (url.endsWith("/b") && busy.getAndDecrement() > 0) Result.failure(IOException("HTTP 503: Service Unavailable"))
            else Result.success(url.toByteArray())
        }
        manager.restore()

        manager.startArchive(request)
        val done = awaitTask { it.state == DownloadState.COMPLETED || it.state == DownloadState.FAILED }

        assertEquals(DownloadState.COMPLETED, done.state)
        assertEquals(setOf("a.jpg", "b.jpg", "c.jpg"), contents(File(done.filePath!!)).keys)
    }

    @Test
    fun `a file that keeps failing by itself is left out after its tries, and the rest are saved`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b", "c.jpg" to "https://cdn/c")
        server.answer = { url ->
            if (url.endsWith("/b")) Result.failure(IOException("unexpected end of stream"))
            else Result.success(url.toByteArray())
        }
        manager.restore()

        manager.startArchive(request)
        val done = awaitTask { it.state == DownloadState.COMPLETED || it.state == DownloadState.FAILED }

        assertEquals(DownloadState.COMPLETED, done.state)
        assertEquals(List(4) { "https://cdn/b" }, server.asked.filter { it.endsWith("/b") })
        val zip = contents(File(done.filePath!!))
        assertEquals(setOf("a.jpg", "c.jpg", "not-saved.txt"), zip.keys)
        assertTrue(zip.getValue("not-saved.txt").contains("b.jpg"))
    }

    @Test
    fun `a site that keeps saying too many requests stops the archive for a later retry`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b")
        server.answer = { Result.failure(IOException("HTTP 429: Too Many Requests")) }
        manager.restore()

        manager.startArchive(request)
        val failed = awaitTask { it.state == DownloadState.FAILED }

        assertEquals(DownloadError.HttpStatus(429), failed.error)
        assertTrue(failed.error!!.retryable)
        assertEquals("nothing is left out while the site is only busy", List(4) { "https://cdn/a" }, server.asked)
    }

    @Test
    fun `a pause stops the wait before a file is asked for again, so a resume does not fetch twice`() = runBlocking {
        manager = DownloadManager(
            context, dao, server, freeBytes = { Long.MAX_VALUE }, archiveLister = lister,
            archiveRetryDelaysMillis = listOf(10_000L),
        ).also { managers += it }
        lister.entries = listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b")
        val dropOnce = AtomicInteger(1)
        val firstFailureHandled = CompletableDeferred<Unit>()
        val bStarted = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        server.onCompleteDelivered = { url, result ->
            if (url.endsWith("/a") && result.isFailure) firstFailureHandled.complete(Unit)
        }
        server.answer = { url ->
            when {
                url.endsWith("/a") && dropOnce.getAndDecrement() > 0 -> Result.failure(SocketTimeoutException("timeout"))
                url.endsWith("/b") -> {
                    bStarted.countDown()
                    assertTrue("timed out waiting to release /b", releaseB.await(10, TimeUnit.SECONDS))
                    Result.success(url.toByteArray())
                }
                else -> Result.success(url.toByteArray())
            }
        }
        manager.restore()

        manager.startArchive(request)
        val waiting = awaitTask { it.state == DownloadState.DOWNLOADING && server.asked.isNotEmpty() }
        withTimeout(10_000L) { firstFailureHandled.await() }
        manager.pauseDownload(waiting.id)
        manager.resumeDownload(waiting.id)
        assertTrue("expected /b to start after resume", bStarted.await(10, TimeUnit.SECONDS))
        releaseB.countDown()
        awaitTask { it.state == DownloadState.COMPLETED }

        assertEquals(listOf("https://cdn/a", "https://cdn/a", "https://cdn/b"), server.asked)
    }

    @Test
    fun `a listing the site refuses is explained, and survives a restart`() = runBlocking {
        lister.failWith = ArchiveListingException("This account is private, and you don't follow it", retryable = false)
        manager.restore()

        manager.startArchive(request)
        val failed = awaitTask { it.state == DownloadState.FAILED }

        assertEquals("This account is private, and you don't follow it", failed.error?.userMessage)
        assertFalse(failed.error!!.retryable)
        manager.drainBackgroundWork()

        val row = rows.getById(failed.id)
        assertEquals(DownloadState.FAILED, row?.state)
        val stored = row?.toTask()?.error
        assertEquals(failed.error.userMessage, stored?.userMessage)
        assertEquals(false, stored?.retryable)

        val restarted = newManager()
        restarted.restore()
        val restored = restarted.downloads.value.single { it.id == failed.id }
        assertEquals(DownloadState.FAILED, restored.state)
        assertEquals("This account is private, and you don't follow it", restored.error?.userMessage)
        assertEquals(false, restored.error?.retryable)
    }

    @Test
    fun `pausing while listing stops the listing, and resuming lists again and finishes`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a")
        lister.hold = CompletableDeferred()
        manager.restore()

        manager.startArchive(request)
        val listing = awaitTask { it.step is DownloadStep.FindingPosts }
        lister.awaitStarted()
        manager.pauseDownload(listing.id)
        awaitTask { it.state == DownloadState.PAUSED }
        lister.awaitReturned(1)

        lister.hold = null
        manager.resumeDownload(listing.id)
        awaitTask { it.state == DownloadState.COMPLETED }

        assertEquals(2, lister.sources.size)
        assertEquals(listOf("https://cdn/a"), server.asked)
    }

    @Test
    fun `an account with nothing to save says so`() = runBlocking {
        lister.entries = emptyList()
        manager.restore()

        manager.startArchive(request)
        val failed = awaitTask { it.state == DownloadState.FAILED }

        assertEquals("There was nothing to save", failed.error?.userMessage)
    }

    @Test
    fun `without a lister an archive fails with a reason instead of hanging`() = runBlocking {
        val bare = newManager(archiveLister = null)
        bare.restore()

        bare.startArchive(request)
        val failed = awaitTask(bare) { it.state == DownloadState.FAILED }

        assertTrue(failed.error is DownloadError.Listing)
    }

    @Test
    fun `an archive is never mistaken for a single file or a stream`() {
        val task = DownloadTask(id = 1, url = request.source, pageUrl = null, fileName = "x.zip", mimeType = "application/zip")
        assertTrue(task.isArchive)
        assertFalse(task.hasOwnRequest)
        assertFalse(DownloadManager.isStream(task.url, task.mimeType))
    }

    @Test
    fun `packArchive keeps working folder until COMPLETED is stored, so a crash before persist resumes without re-downloading`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b")
        manager.restore()
        dao.holdCompleted()

        manager.startArchive(request)
        val committed = awaitTask { it.state == DownloadState.COMPLETED }
        dao.awaitHeld()

        val itemsFolder = File("${committed.filePath!!}.items")
        assertTrue("working folder deleted before COMPLETED was persisted", itemsFolder.isDirectory)
        assertEquals("Room still holds DOWNLOADING before persist finishes", DownloadState.DOWNLOADING, rows.getById(1)!!.state)

        // Simulate process kill before Room persists COMPLETED: old manager dies, new manager restores as PAUSED
        // and resumes by packing the intact working folder without re-listing or re-downloading.
        manager.drainBackgroundWork(settleMillis = 0)
        dao.release()
        val restarted = newManager()
        restarted.restore()
        assertEquals(DownloadState.PAUSED, restarted.downloads.value.single().state)
        val askedBeforeResume = server.asked.size
        val listsBeforeResume = lister.sources.size

        restarted.resumeDownload(1)
        val done = awaitTask(restarted) { it.state == DownloadState.COMPLETED }
        assertEquals("resuming after crash re-downloaded archive files", askedBeforeResume, server.asked.size)
        assertEquals("resuming after crash re-listed the account", listsBeforeResume, lister.sources.size)
        assertEquals(mapOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b"), contents(File(done.filePath!!)))
        restarted.drainBackgroundWork()
        assertFalse("working folder should be deleted after COMPLETED is persisted", itemsFolder.exists())
    }

    @Test
    fun `tidying up after a start leaves an archive that finishes meanwhile its working folder until it is stored`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a")
        val tidying = CompletableDeferred<Unit>()
        manager.onRecoveringCompleted = { tidying.await() }
        manager.restore()
        dao.holdCompleted()

        manager.startArchive(request)
        val committed = awaitTask { it.state == DownloadState.COMPLETED }
        dao.awaitHeld()
        val itemsFolder = File("${committed.filePath!!}.items")
        tidying.complete(Unit)
        repeat(25) {
            assertTrue("working folder deleted before COMPLETED was stored", itemsFolder.isDirectory)
            delay(20)
        }

        dao.release()
        manager.drainBackgroundWork()
        assertFalse("the working folder is removed once stored", itemsFolder.exists())
    }

    @Test
    fun `pause and resume during packArchive adopts the active pack on first start, resume, Try again, and post-restart`() = runBlocking {
        // 1. First start
        verifyPauseResumeDuringPack(entryPath = "first start") { target ->
            target.startArchive(request)
        }

        // 2. Resume from PAUSED (paused mid-fetch, then resumed into pack)
        verifyPauseResumeDuringPack(entryPath = "resume") { target ->
            val gated = GatedDownloader()
            val setup = newManager(downloader = gated)
            setup.restore()
            setup.startArchive(request)
            gated.awaitStarts(1)
            setup.pauseDownload(1)
            awaitTask(setup) { it.state == DownloadState.PAUSED }
            setup.drainBackgroundWork()

            target.restore()
            assertEquals(DownloadState.PAUSED, target.downloads.value.single().state)
            target.resumeDownload(1)
        }

        // 3. Try again from FAILED (failed mid-fetch, then retried into pack)
        verifyPauseResumeDuringPack(entryPath = "Try again") { target ->
            val failOnce = AtomicInteger(4)
            server.answer = { url ->
                if (url.endsWith("/b") && failOnce.getAndDecrement() > 0) Result.failure(SocketTimeoutException("timeout"))
                else Result.success(url.toByteArray())
            }
            target.startArchive(request)
            awaitTask(target) { it.state == DownloadState.FAILED }
            server.answer = { Result.success(it.toByteArray()) }
            target.resumeDownload(1)
        }

        // 4. Restored after restart (killed while DOWNLOADING, restored as PAUSED, resumed into pack)
        verifyPauseResumeDuringPack(entryPath = "restored after restart") { target ->
            val gated = GatedDownloader()
            val beforeKill = newManager(downloader = gated)
            beforeKill.restore()
            beforeKill.startArchive(request)
            val first = gated.awaitStarts(1)
            first.finish("https://cdn/a".toByteArray())
            gated.awaitStarts(2)
            // Kill while DOWNLOADING before second file finishes
            beforeKill.drainBackgroundWork(settleMillis = 0)

            target.restore()
            assertEquals(DownloadState.PAUSED, target.downloads.value.single().state)
            target.resumeDownload(1)
        }
    }

    private suspend fun verifyPauseResumeDuringPack(
        entryPath: String,
        startIntoPack: suspend (DownloadManager) -> Unit,
    ) {
        // Reset database and files cleanly for each entry-path sub-case.
        dao.release()
        managers.forEach { it.drainBackgroundWork() }
        managers.clear()
        db.close()
        File(context.filesDir, "downloads").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        rows = db.downloadDao()
        dao = HoldingArchiveDao(rows)
        server.asked.clear()
        server.cookies.clear()
        server.answer = { Result.success(it.toByteArray()) }
        lister.sources.clear()
        lister.entries = listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b")

        val target = newManager()
        if (entryPath == "first start" || entryPath == "Try again") {
            target.restore()
        }

        val packStarts = AtomicInteger(0)
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val pausedAndResumed = CountDownLatch(1)
        val allowPackFinish = CountDownLatch(1)

        target.onArchivePackWriting = { id ->
            val count = packStarts.incrementAndGet()
            val concurrent = inFlight.incrementAndGet()
            maxConcurrent.accumulateAndGet(concurrent, Math::max)
            try {
                if (count == 1) {
                    target.pauseDownload(id)
                    target.resumeDownload(id)
                    pausedAndResumed.countDown()
                    // Give any erroneously launched second packer time to enter and collide on .zipping.
                    allowPackFinish.await(5, TimeUnit.SECONDS)
                }
            } finally {
                inFlight.decrementAndGet()
            }
        }

        startIntoPack(target)
        assertTrue("[$entryPath] packer never entered", pausedAndResumed.await(5, TimeUnit.SECONDS))
        // Wait until resumeDownload's coroutine acquires lockOf(id), flips state back to DOWNLOADING, and calls packArchive.
        awaitTask(target) { it.state == DownloadState.DOWNLOADING }
        allowPackFinish.countDown()

        val settled = awaitTask(target) { it.state == DownloadState.COMPLETED || it.state == DownloadState.FAILED }
        assertEquals("[$entryPath] archive should complete, not fail: ${settled.error}", DownloadState.COMPLETED, settled.state)
        assertEquals("[$entryPath] only one packer should run on .zipping", 1, packStarts.get())
        assertEquals("[$entryPath] no concurrent packers should write .zipping", 1, maxConcurrent.get())

        val zip = File(settled.filePath!!)
        assertTrue("[$entryPath] output ZIP must exist", zip.isFile)
        assertEquals(
            "[$entryPath] ZIP contents must be intact",
            mapOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b"),
            contents(zip),
        )
        val itemsFolder = File("${zip.path}.items")
        val zipping = File("${zip.path}.zipping")
        repeat(100) {
            if (!itemsFolder.exists() && !zipping.exists() && rows.getById(settled.id)?.state == DownloadState.COMPLETED) {
                return@repeat
            }
            delay(20)
        }
        assertEquals("[$entryPath] COMPLETED must be persisted to Room", DownloadState.COMPLETED, rows.getById(settled.id)?.state)
        assertFalse("[$entryPath] .items/ must be deleted after persist", itemsFolder.exists())
        assertFalse("[$entryPath] .zipping must not be left behind", zipping.exists())
    }

    @Test
    fun `pause or cancel during packArchive deletes zipping, keeps items, and never overwrites with COMPLETED or FAILED`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b")
        manager.restore()

        val packEntered = CountDownLatch(1)
        val releasePack = CountDownLatch(1)
        manager.onArchivePackWriting = { id ->
            if (packEntered.count > 0) {
                manager.pauseDownload(id)
                packEntered.countDown()
                releasePack.await(5, TimeUnit.SECONDS)
            }
        }

        manager.startArchive(request)
        assertTrue(packEntered.await(5, TimeUnit.SECONDS))
        val paused = awaitTask { it.state == DownloadState.PAUSED }
        val zip = File(paused.filePath!!)
        val zipping = File("${zip.path}.zipping")
        releasePack.countDown()
        withTimeout(10_000L) {
            while (zipping.exists()) delay(10)
        }

        assertEquals(DownloadState.PAUSED, manager.downloads.value.single().state)
        assertFalse("paused pack must not leave .zipping behind", zipping.exists())
        assertFalse("paused pack must not commit output ZIP", zip.exists())
        assertTrue("paused pack must keep .items/ intact", File("${zip.path}.items").isDirectory)

        // Resuming now packs from .items/ without re-downloading any files.
        val askedBeforeResume = server.asked.size
        manager.onArchivePackWriting = {}
        manager.resumeDownload(paused.id)
        val done = awaitTask { it.state == DownloadState.COMPLETED }
        assertEquals(askedBeforeResume, server.asked.size)
        assertEquals(mapOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b"), contents(File(done.filePath!!)))
    }

    @Test
    fun `deleteTask during packArchive leaves no task, no Room row, and no zipping or items files`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b")
        manager.restore()

        val packEntered = CountDownLatch(1)
        val releasePack = CountDownLatch(1)
        var savedPath: String? = null
        manager.onArchivePackWriting = { id ->
            savedPath = manager.downloads.value.firstOrNull { it.id == id }?.filePath
            manager.deleteTask(id)
            packEntered.countDown()
            releasePack.await(5, TimeUnit.SECONDS)
        }

        manager.startArchive(request)
        assertTrue(packEntered.await(5, TimeUnit.SECONDS))
        releasePack.countDown()
        manager.drainBackgroundWork()

        assertTrue("deleted archive must stay removed", manager.downloads.value.isEmpty())
        assertNull("deleted archive must have no Room row", rows.getById(1))
        val path = savedPath!!
        assertFalse("output ZIP must not exist", File(path).exists())
        assertFalse(".zipping must not be left behind", File("$path.zipping").exists())
        assertFalse(".items/ must not be left behind", File("$path.items").exists())
    }

    @Test
    fun `double-tap resumeDownload starts only one archive run`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b")
        val gated = GatedDownloader()
        val mgr = newManager(downloader = gated)
        mgr.restore()

        mgr.startArchive(request)
        gated.awaitStarts(1)
        mgr.pauseDownload(1)
        awaitTask(mgr) { it.state == DownloadState.PAUSED }

        // Hold the first resume right before lockOf(id) while the second resume runs concurrently.
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val calls = AtomicInteger(0)
        mgr.beforeResumeTakes = {
            if (calls.incrementAndGet() == 1) {
                firstEntered.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
            }
        }

        mgr.resumeDownload(1)
        assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
        mgr.resumeDownload(1)
        // Wait for the second tap to take the task and start fetching entry 1.
        val resumedStart = gated.awaitStarts(2)
        releaseFirst.countDown()

        resumedStart.finish("https://cdn/a".toByteArray())
        val second = gated.awaitStarts(3)
        assertEquals("double-tap Resume must only start one transfer for entry 1", "https://cdn/b", second.url)
        second.finish("https://cdn/b".toByteArray())
        val done = awaitTask(mgr) { it.state == DownloadState.COMPLETED }
        mgr.drainBackgroundWork()
        assertEquals("double-tap Resume must only start one transfer", 3, gated.starts.size)
        assertEquals(mapOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b"), contents(File(done.filePath!!)))
    }

    @Test
    fun `resumeWaitingTasks racing manual resumeDownload starts only one archive run`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b")
        val monitor = FakeArchiveNetworkMonitor(initialOnline = false)
        val gated = GatedDownloader()
        val mgr = newManager(downloader = gated, networkMonitor = monitor)
        mgr.restore()

        mgr.startArchive(request)
        gated.awaitStarts(1)
        mgr.waitForNetwork(1)
        awaitTask(mgr) { it.state == DownloadState.WAITING_FOR_NETWORK }

        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val calls = AtomicInteger(0)
        mgr.beforeResumeTakes = {
            if (calls.incrementAndGet() == 1) {
                firstEntered.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
            }
        }

        // Trigger reconnect auto-resume and manual resume concurrently.
        monitor.setOnline(true)
        assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
        mgr.resumeDownload(1)
        val resumedStart = gated.awaitStarts(2)
        releaseFirst.countDown()

        resumedStart.finish("https://cdn/a".toByteArray())
        val second = gated.awaitStarts(3)
        assertEquals("reconnect and manual resume must only start one transfer for entry 1", "https://cdn/b", second.url)
        second.finish("https://cdn/b".toByteArray())
        val done = awaitTask(mgr) { it.state == DownloadState.COMPLETED }
        mgr.drainBackgroundWork()
        assertEquals("reconnect and manual resume must only start one transfer", 3, gated.starts.size)
        assertEquals(mapOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b"), contents(File(done.filePath!!)))
    }

    @Test
    fun `late fetchArchiveEntry callbacks after pause and resume do not duplicate runs or fail active run`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b")
        val gated = GatedDownloader()
        val mgr = newManager(downloader = gated)
        mgr.restore()

        mgr.startArchive(request)
        val staleAttempt = gated.awaitStarts(1)
        staleAttempt.saveFile.parentFile?.mkdirs()
        staleAttempt.saveFile.writeBytes("stale".toByteArray())

        mgr.pauseDownload(1)
        awaitTask(mgr) { it.state == DownloadState.PAUSED }
        mgr.resumeDownload(1)
        val activeAttempt = gated.awaitStarts(2)

        // Late failure callback from run 0 must not fail run 2.
        staleAttempt.onComplete(Result.failure(IOException("HTTP 500: Internal Server Error")))
        // Late success callback from run 0 must not launch a duplicate runArchive or rename activeAttempt's file.
        staleAttempt.onComplete(Result.success(staleAttempt.saveFile))

        assertEquals("late callbacks must not start a duplicate transfer", 2, gated.starts.size)
        assertEquals("late callbacks must not overwrite DOWNLOADING state", DownloadState.DOWNLOADING, mgr.downloads.value.single().state)

        activeAttempt.finish("https://cdn/a".toByteArray())
        val second = gated.awaitStarts(3)
        second.finish("https://cdn/b".toByteArray())
        val done = awaitTask(mgr) { it.state == DownloadState.COMPLETED }
        mgr.drainBackgroundWork()
        assertEquals("late callbacks must not start a duplicate transfer", 3, gated.starts.size)
        assertEquals(mapOf("a.jpg" to "https://cdn/a", "b.jpg" to "https://cdn/b"), contents(File(done.filePath!!)))
    }

    @Test
    fun `restarting after resuming a FAILED or CANCELLED archive restores it as PAUSED`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a")
        val gated = GatedDownloader()

        // 1. Resume from FAILED, persist DOWNLOADING, kill process -> restores as PAUSED.
        val mgr1 = newManager(downloader = gated)
        mgr1.restore()
        mgr1.startArchive(request)
        val failedAttempt = gated.awaitStarts(1)
        failedAttempt.onComplete(Result.failure(IOException("HTTP 429: Too Many Requests")))
        // Exhaust the 3 retries so the archive enters FAILED.
        repeat(3) { i ->
            gated.awaitStarts(2 + i).onComplete(Result.failure(IOException("HTTP 429: Too Many Requests")))
        }
        awaitTask(mgr1) { it.state == DownloadState.FAILED }
        repeat(50) {
            if (rows.getById(1)?.state == DownloadState.FAILED) return@repeat
            delay(20)
        }
        assertEquals(DownloadState.FAILED, rows.getById(1)?.state)

        mgr1.resumeDownload(1)
        gated.awaitStarts(5)
        repeat(50) {
            if (rows.getById(1)?.state == DownloadState.DOWNLOADING) return@repeat
            delay(20)
        }
        assertEquals("resuming FAILED archive must persist DOWNLOADING", DownloadState.DOWNLOADING, rows.getById(1)?.state)
        mgr1.drainBackgroundWork(settleMillis = 0)

        val afterFailedKill = newManager(downloader = gated)
        afterFailedKill.restore()
        assertEquals(DownloadState.PAUSED, afterFailedKill.downloads.value.single().state)

        // 2. Resume, cancel while underway, resume from CANCELLED, persist DOWNLOADING, kill process -> restores as PAUSED.
        afterFailedKill.resumeDownload(1)
        gated.awaitStarts(6)
        afterFailedKill.cancelDownload(1)
        awaitTask(afterFailedKill) { it.state == DownloadState.CANCELLED }
        repeat(50) {
            if (rows.getById(1)?.state == DownloadState.CANCELLED) return@repeat
            delay(20)
        }
        assertEquals(DownloadState.CANCELLED, rows.getById(1)?.state)

        afterFailedKill.resumeDownload(1)
        gated.awaitStarts(7)
        repeat(50) {
            if (rows.getById(1)?.state == DownloadState.DOWNLOADING) return@repeat
            delay(20)
        }
        assertEquals("resuming CANCELLED archive must persist DOWNLOADING", DownloadState.DOWNLOADING, rows.getById(1)?.state)
        afterFailedKill.drainBackgroundWork(settleMillis = 0)

        val afterCancelledKill = newManager()
        afterCancelledKill.restore()
        assertEquals(DownloadState.PAUSED, afterCancelledKill.downloads.value.single().state)
        afterCancelledKill.resumeDownload(1)
        val done = awaitTask(afterCancelledKill) { it.state == DownloadState.COMPLETED }
        assertEquals(mapOf("a.jpg" to "https://cdn/a"), contents(File(done.filePath!!)))
    }

    @Test
    fun `deleteTask during listing keeps stop file until listing exits, picks a distinct folder for a new archive, then deletes folder and releases name across every way in`() = runBlocking {
        // 1. First start
        verifyDeleteDuringListing(entryPath = "first start") { target, _, _ ->
            target.startArchive(request)
        }

        // 2. Resume after pause
        verifyDeleteDuringListing(entryPath = "resume after pause") { target, firstLister, _ ->
            firstLister.hold = CompletableDeferred()
            target.startArchive(request)
            awaitTask(target) { it.step is DownloadStep.FindingPosts }
            firstLister.awaitStarted()
            target.pauseDownload(1)
            awaitTask(target) { it.state == DownloadState.PAUSED }
            firstLister.awaitReturned(1)
            firstLister.hold = null
            target.resumeDownload(1)
        }

        // 3. Try again after listing failure
        verifyDeleteDuringListing(entryPath = "Try again") { target, firstLister, _ ->
            firstLister.failWith = ArchiveListingException("temporary network error", retryable = true)
            target.startArchive(request)
            awaitTask(target) { it.state == DownloadState.FAILED }
            firstLister.failWith = null
            target.resumeDownload(1)
        }

        // 4. Restored after restart (killed while listing, restored as PAUSED, resumed into listing)
        verifyDeleteDuringListing(entryPath = "restored after restart") { target, _, beforeKillLister ->
            beforeKillLister.hold = CompletableDeferred()
            val beforeKill = newManager(archiveLister = beforeKillLister)
            beforeKill.restore()
            beforeKill.startArchive(request)
            awaitTask(beforeKill) { it.step is DownloadStep.FindingPosts }
            beforeKillLister.awaitStarted()
            beforeKill.drainBackgroundWork(settleMillis = 0)
            beforeKillLister.hold?.complete(Unit)

            target.restore()
            assertEquals(DownloadState.PAUSED, target.downloads.value.single().state)
            target.resumeDownload(1)
        }
    }

    private suspend fun verifyDeleteDuringListing(
        entryPath: String,
        startIntoListing: suspend (target: DownloadManager, lister: FakeLister, beforeKillLister: FakeLister) -> Unit,
    ) {
        dao.release()
        managers.forEach { it.drainBackgroundWork() }
        managers.clear()
        db.close()
        File(context.filesDir, "downloads").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        rows = db.downloadDao()
        dao = HoldingArchiveDao(rows)
        server.asked.clear()
        server.cookies.clear()
        server.answer = { Result.success(it.toByteArray()) }

        val targetLister = FakeLister().apply {
            entries = listOf("a.jpg" to "https://cdn/a")
        }
        val beforeKillLister = FakeLister().apply {
            entries = listOf("a.jpg" to "https://cdn/a")
        }
        val target = newManager(archiveLister = targetLister)
        if (entryPath != "restored after restart") {
            target.restore()
        }

        val listingEntered = CompletableDeferred<File>()
        val allowCheckStop = CompletableDeferred<Unit>()
        val stopObserved = CompletableDeferred<Boolean>()
        val allowExit = CompletableDeferred<Unit>()
        val activeCalls = AtomicInteger(0)

        targetLister.onList = { _, _, stop, _ ->
            if (activeCalls.incrementAndGet() == 1) {
                listingEntered.complete(stop)
                allowCheckStop.await()
                stopObserved.complete(stop.exists())
                allowExit.await()
                true
            } else {
                false
            }
        }

        // For resume-after-pause and Try-again, the first listing call is the setup call; arm the hook right before
        // the listing we intend to delete mid-flight.
        val setupCalls = when (entryPath) {
            "resume after pause", "Try again" -> 1
            else -> 0
        }
        if (setupCalls > 0) {
            val seen = AtomicInteger(0)
            targetLister.onList = { _, _, stop, _ ->
                if (seen.incrementAndGet() <= setupCalls) {
                    false
                } else if (activeCalls.incrementAndGet() == 1) {
                    listingEntered.complete(stop)
                    allowCheckStop.await()
                    stopObserved.complete(stop.exists())
                    allowExit.await()
                    true
                } else {
                    false
                }
            }
        }

        startIntoListing(target, targetLister, beforeKillLister)
        val stopFile = withTimeout(10_000L) { listingEntered.await() }
        val deletedTask = target.downloads.value.single()
        val deletedPath = deletedTask.filePath!!
        val deletedFolder = File("$deletedPath.items")
        assertEquals(deletedFolder, stopFile.parentFile)

        // Delete mid-listing and wait until deleteTaskNow's coroutine has deleted the Room row and run its file cleanup.
        target.deleteTask(deletedTask.id)
        withTimeout(10_000L) {
            while (target.downloads.value.isNotEmpty() || rows.getById(deletedTask.id) != null) {
                delay(10)
            }
        }

        // Now let the active lister poll stop.exists() while still running.
        allowCheckStop.complete(Unit)
        assertTrue(
            "[$entryPath] <path>.items/stop must stay intact while active listing polls it",
            withTimeout(10_000L) { stopObserved.await() },
        )
        assertTrue("[$entryPath] .items/ folder must stay intact until listing exits", deletedFolder.isDirectory)

        // Starting the same account while the old listing is still winding down must pick a distinct "(2)" file/folder.
        target.startArchive(request)
        val second = awaitTask(target) { it.state == DownloadState.COMPLETED }
        assertEquals("[$entryPath] concurrent re-start must pick (2) name", "someone (Instagram) (2).zip", second.fileName)
        assertTrue("[$entryPath] old .items/ folder must still exist while old listing is active", deletedFolder.isDirectory)

        // Let the old listing exit; it must delete its deferred .items/ folder and release the reserved original name.
        // The name is released just after the folder goes, so that is what is waited for.
        val released = CompletableDeferred<Unit>()
        target.afterNameRelease = { path -> if (path == deletedPath) released.complete(Unit) }
        allowExit.complete(Unit)
        withTimeout(10_000L) { released.await() }
        assertFalse("[$entryPath] deferred .items/ folder must be deleted once listing exits", deletedFolder.exists())

        // With the original name released and folder gone, starting the same account again can reuse the original name.
        target.startArchive(request)
        val third = awaitTask(target) { it.id != second.id && it.state == DownloadState.COMPLETED }
        assertEquals("[$entryPath] original name must be released once listing exits and folder is gone", "someone (Instagram).zip", third.fileName)
    }

    @Test
    fun `restore sweeps orphaned items folders left by a crash after delete while keeping live tasks folders`() = runBlocking {
        lister.entries = listOf("a.jpg" to "https://cdn/a")
        val gated = GatedDownloader()
        val beforeKill = newManager(downloader = gated)
        beforeKill.restore()

        beforeKill.startArchive(request)
        gated.awaitStarts(1)
        val liveTask = beforeKill.downloads.value.single()
        val liveFolder = File("${liveTask.filePath!!}.items")
        assertTrue(liveFolder.isDirectory)

        // Simulate an orphaned .items/ folder left behind by a process kill between deleteTask and listing exit.
        val orphanFolder = File(liveFolder.parentFile, "deleted-account (Instagram).zip.items").apply {
            mkdirs()
            File(this, "stop").createNewFile()
            File(this, "list.jsonl.partial").writeText("partial")
        }
        assertTrue(orphanFolder.isDirectory)

        beforeKill.drainBackgroundWork(settleMillis = 0)

        val restarted = newManager(downloader = gated)
        restarted.restore()

        assertFalse("orphaned .items/ folder must be swept during restore()", orphanFolder.exists())
        assertTrue("live task's .items/ folder must be preserved during restore()", liveFolder.isDirectory)
    }

    @Test
    fun `expired archive links on 401 and 403 auto-relist once across first run, pause-resume, offline reconnect, and restart`() = runBlocking {
        for (code in listOf(401, 403)) {
            verifyAutoRelistRecovery(entryPath = "first run ($code)", httpCode = code) { target, targetLister, _ ->
                targetLister.entries = listOf("a.jpg" to "https://cdn/old/a", "b.jpg" to "https://cdn/old/b")
                target.startArchive(request)
            }

            verifyAutoRelistRecovery(entryPath = "pause and resume ($code)", httpCode = code) { target, targetLister, _ ->
                val gated = GatedDownloader()
                val setup = newManager(archiveLister = targetLister, downloader = gated)
                targetLister.entries = listOf("a.jpg" to "https://cdn/old/a", "b.jpg" to "https://cdn/old/b")
                setup.restore()
                setup.startArchive(request)
                val first = gated.awaitStarts(1)
                first.finish("https://cdn/old/a".toByteArray())
                gated.awaitStarts(2)
                setup.pauseDownload(1)
                awaitTask(setup) { it.state == DownloadState.PAUSED }
                setup.drainBackgroundWork()

                target.restore()
                assertEquals(DownloadState.PAUSED, target.downloads.value.single().state)
                target.resumeDownload(1)
            }

            verifyAutoRelistRecovery(entryPath = "offline then reconnected ($code)", httpCode = code) { target, targetLister, monitor ->
                targetLister.entries = listOf("a.jpg" to "https://cdn/old/a", "b.jpg" to "https://cdn/old/b")
                monitor.setOnline(false)
                val firstDone = CompletableDeferred<Unit>()
                server.answer = { url ->
                    when {
                        url == "https://cdn/old/a" -> Result.success(url.toByteArray())
                        url == "https://cdn/old/b" -> {
                            firstDone.complete(Unit)
                            Result.failure(SocketTimeoutException("offline"))
                        }
                        else -> Result.success(url.toByteArray())
                    }
                }
                target.startArchive(request)
                withTimeout(10_000L) { firstDone.await() }
                awaitTask(target) { it.state == DownloadState.WAITING_FOR_NETWORK }

                // Links expire while offline; reconnecting hits 401/403 and auto-relists once.
                server.answer = { url ->
                    if (url.contains("/old/b")) Result.failure(IOException("HTTP $code: Denied"))
                    else Result.success(url.toByteArray())
                }
                monitor.setOnline(true)
            }

            verifyAutoRelistRecovery(entryPath = "restored after restart ($code)", httpCode = code) { target, targetLister, _ ->
                val gated = GatedDownloader()
                val beforeKill = newManager(archiveLister = targetLister, downloader = gated)
                targetLister.entries = listOf("a.jpg" to "https://cdn/old/a", "b.jpg" to "https://cdn/old/b")
                beforeKill.restore()
                beforeKill.startArchive(request)
                val first = gated.awaitStarts(1)
                first.finish("https://cdn/old/a".toByteArray())
                gated.awaitStarts(2)
                beforeKill.drainBackgroundWork(settleMillis = 0)

                target.restore()
                assertEquals(DownloadState.PAUSED, target.downloads.value.single().state)
                target.resumeDownload(1)
            }
        }
    }

    private suspend fun verifyAutoRelistRecovery(
        entryPath: String,
        httpCode: Int,
        drive: suspend (target: DownloadManager, targetLister: FakeLister, monitor: FakeArchiveNetworkMonitor) -> Unit,
    ) {
        dao.release()
        managers.forEach { it.drainBackgroundWork() }
        managers.clear()
        db.close()
        File(context.filesDir, "downloads").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        rows = db.downloadDao()
        dao = HoldingArchiveDao(rows)
        server.asked.clear()
        server.cookies.clear()

        val monitor = FakeArchiveNetworkMonitor(initialOnline = true)
        val targetLister = FakeLister()
        val listCalls = AtomicInteger(0)
        targetLister.onList = { _, list, _, onFound ->
            val call = listCalls.incrementAndGet()
            val items = if (call == 1) {
                listOf("a.jpg" to "https://cdn/old/a", "b.jpg" to "https://cdn/old/b")
            } else {
                listOf("a.jpg" to "https://cdn/fresh/a", "b.jpg" to "https://cdn/fresh/b")
            }
            list.writeText(items.joinToString("\n") { (n, u) -> """{"name": "$n", "url": "$u", "http_headers": {}}""" })
            onFound(items.size)
            true
        }
        server.answer = { url ->
            if (url == "https://cdn/old/b") Result.failure(IOException("HTTP $httpCode: Access denied"))
            else Result.success(url.toByteArray())
        }

        val target = newManager(archiveLister = targetLister, networkMonitor = monitor)
        if (!entryPath.startsWith("pause") && !entryPath.startsWith("restored")) {
            target.restore()
        }

        drive(target, targetLister, monitor)
        val done = awaitTask(target) { it.state == DownloadState.COMPLETED || it.state == DownloadState.FAILED }
        assertEquals("[$entryPath] expected COMPLETED, got error=${done.error}", DownloadState.COMPLETED, done.state)
        assertEquals("[$entryPath] should list initially and relist once", 2, listCalls.get())
        assertTrue("[$entryPath] fresh URL for b.jpg must be fetched", "https://cdn/fresh/b" in server.asked)
        assertFalse("[$entryPath] already-saved a.jpg must not be re-fetched", "https://cdn/fresh/a" in server.asked)
        assertTrue("[$entryPath] browser cookies must never be sent for archive media", server.cookies.all { it == null })
        assertEquals(
            "[$entryPath] ZIP must hold both saved files",
            mapOf("a.jpg" to "https://cdn/old/a", "b.jpg" to "https://cdn/fresh/b"),
            contents(File(done.filePath!!)),
        )
    }

    @Test
    fun `relist preserves already-saved files and confirmed 404 entries even when their posts disappear from the refreshed list`() = runBlocking {
        val listCalls = AtomicInteger(0)
        lister.onList = { _, list, _, onFound ->
            val items = if (listCalls.incrementAndGet() == 1) {
                listOf(
                    "saved.jpg" to "https://cdn/old/saved",
                    "deleted404.jpg" to "https://cdn/old/deleted404",
                    "expired.jpg" to "https://cdn/old/expired",
                )
            } else {
                // saved.jpg and deleted404.jpg are gone from the account in the refreshed list.
                listOf("expired.jpg" to "https://cdn/fresh/expired")
            }
            list.writeText(items.joinToString("\n") { (n, u) -> """{"name": "$n", "url": "$u", "http_headers": {}}""" })
            onFound(items.size)
            true
        }
        server.answer = { url ->
            when (url) {
                "https://cdn/old/deleted404" -> Result.failure(IOException("HTTP 404: Not Found"))
                "https://cdn/old/expired" -> Result.failure(IOException("HTTP 403: Forbidden"))
                else -> Result.success(url.toByteArray())
            }
        }
        manager.restore()

        manager.startArchive(request)
        val done = awaitTask { it.state == DownloadState.COMPLETED || it.state == DownloadState.FAILED }

        assertEquals(DownloadState.COMPLETED, done.state)
        assertEquals(2, listCalls.get())
        assertEquals(1, server.asked.count { it.endsWith("/saved") })
        val zip = contents(File(done.filePath!!))
        assertEquals(setOf("saved.jpg", "expired.jpg", "not-saved.txt"), zip.keys)
        assertEquals("https://cdn/old/saved", zip["saved.jpg"])
        assertEquals("https://cdn/fresh/expired", zip["expired.jpg"])
        assertTrue(zip.getValue("not-saved.txt").contains("deleted404.jpg"))
    }

    @Test
    fun `one post still denied after refresh is named in not-saved while other files pack cleanly`() = runBlocking {
        val listCalls = AtomicInteger(0)
        lister.onList = { _, list, _, onFound ->
            val prefix = if (listCalls.incrementAndGet() == 1) "old" else "fresh"
            val items = listOf(
                "denied.jpg" to "https://cdn/$prefix/denied",
                "good.jpg" to "https://cdn/$prefix/good",
            )
            list.writeText(items.joinToString("\n") { (n, u) -> """{"name": "$n", "url": "$u", "http_headers": {}}""" })
            onFound(items.size)
            true
        }
        server.answer = { url ->
            if (url.endsWith("/denied")) Result.failure(IOException("HTTP 403: Forbidden"))
            else Result.success(url.toByteArray())
        }
        manager.restore()

        manager.startArchive(request)
        val done = awaitTask { it.state == DownloadState.COMPLETED || it.state == DownloadState.FAILED }

        assertEquals(DownloadState.COMPLETED, done.state)
        assertEquals("must relist at most once per run", 2, listCalls.get())
        val zip = contents(File(done.filePath!!))
        assertEquals(setOf("good.jpg", "not-saved.txt"), zip.keys)
        assertTrue(zip.getValue("not-saved.txt").contains("denied.jpg"))
    }

    @Test
    fun `zero saved media files after refresh fails with RefusedAgain, keeps items, enables Try again, and Try again relists before fetching`() = runBlocking {
        val listCalls = AtomicInteger(0)
        lister.onList = { _, list, _, onFound ->
            val gen = listCalls.incrementAndGet()
            val items = listOf("a.jpg" to "https://cdn/v$gen/a", "b.jpg" to "https://cdn/v$gen/b")
            list.writeText(items.joinToString("\n") { (n, u) -> """{"name": "$n", "url": "$u", "http_headers": {}}""" })
            onFound(items.size)
            true
        }
        server.answer = { url ->
            if (url.contains("/v3/")) Result.success(url.toByteArray())
            else Result.failure(IOException("HTTP 401: Unauthorized"))
        }
        manager.restore()

        manager.startArchive(request)
        val failed = awaitTask { it.state == DownloadState.FAILED || it.state == DownloadState.COMPLETED }

        assertEquals(DownloadState.FAILED, failed.state)
        assertEquals(DownloadError.RefusedAgain, failed.error)
        assertTrue("RefusedAgain archive must offer Try again", failed.canTryAgain)
        assertEquals("must relist at most once in the first run", 2, listCalls.get())
        val itemsFolder = File("${failed.filePath!!}.items")
        assertTrue(".items/ must be kept on RefusedAgain", itemsFolder.isDirectory)
        assertFalse("deferred refusals must not leave a.jpg.gone on disk", File(itemsFolder, "a.jpg.gone").exists())
        assertFalse("deferred refusals must not leave b.jpg.gone on disk", File(itemsFolder, "b.jpg.gone").exists())

        // Try again must relist immediately to v3 without re-requesting stale v2 URLs.
        val askedBeforeRetry = server.asked.size
        manager.resumeDownload(failed.id)
        val done = awaitTask { it.state == DownloadState.COMPLETED }

        assertEquals(3, listCalls.get())
        val askedAfterRetry = server.asked.drop(askedBeforeRetry)
        assertEquals(listOf("https://cdn/v3/a", "https://cdn/v3/b"), askedAfterRetry)
        assertEquals(
            mapOf("a.jpg" to "https://cdn/v3/a", "b.jpg" to "https://cdn/v3/b"),
            contents(File(done.filePath!!)),
        )
    }

    @Test
    fun `Try again after a failed relist refreshes list before fetching stale URLs`() = runBlocking {
        val listCalls = AtomicInteger(0)
        lister.onList = { _, list, _, onFound ->
            when (listCalls.incrementAndGet()) {
                1 -> {
                    list.writeText("""{"name": "a.jpg", "url": "https://cdn/v1/a", "http_headers": {}}""")
                    onFound(1)
                    true
                }
                2 -> throw ArchiveListingException("Instagram wants you to sign in again in Chaya's browser", retryable = true)
                else -> {
                    list.writeText("""{"name": "a.jpg", "url": "https://cdn/v3/a", "http_headers": {}}""")
                    onFound(1)
                    true
                }
            }
        }
        server.answer = { url ->
            if (url.contains("/v1/")) Result.failure(IOException("HTTP 403: Forbidden"))
            else Result.success(url.toByteArray())
        }
        manager.restore()

        manager.startArchive(request)
        val failed = awaitTask { it.state == DownloadState.FAILED }
        assertTrue(failed.error is DownloadError.Listing)
        assertTrue(failed.canTryAgain)

        val askedBeforeRetry = server.asked.size
        manager.resumeDownload(failed.id)
        val done = awaitTask { it.state == DownloadState.COMPLETED }

        assertEquals(3, listCalls.get())
        assertEquals(listOf("https://cdn/v3/a"), server.asked.drop(askedBeforeRetry))
        assertEquals(mapOf("a.jpg" to "https://cdn/v3/a"), contents(File(done.filePath!!)))
    }

    @Test
    fun `post-refresh 401 and 403 refusals do not leak gone markers when interrupted by pause or network failure`() = runBlocking {
        // 1. Interrupted by pause
        run {
            val gated = GatedDownloader()
            val listCalls = AtomicInteger(0)
            val pauseLister = FakeLister().apply {
                onList = { _, list, _, onFound ->
                    val gen = listCalls.incrementAndGet()
                    val items = listOf("a.jpg" to "https://cdn/v$gen/a", "b.jpg" to "https://cdn/v$gen/b")
                    list.writeText(items.joinToString("\n") { (n, u) -> """{"name": "$n", "url": "$u", "http_headers": {}}""" })
                    onFound(items.size)
                    true
                }
            }
            val mgr = newManager(archiveLister = pauseLister, downloader = gated)
            mgr.restore()
            mgr.startArchive(request)

            // v1/a gets 403 -> triggers relist to v2
            gated.awaitStarts(1).onComplete(Result.failure(IOException("HTTP 403: Forbidden")))
            // v2/a gets 403 -> deferred (not written to disk yet), moves on to v2/b
            gated.awaitStarts(2).onComplete(Result.failure(IOException("HTTP 403: Forbidden")))
            gated.awaitStarts(3) // v2/b in flight

            mgr.pauseDownload(1)
            val paused = awaitTask(mgr) { it.state == DownloadState.PAUSED }
            val itemsFolder = File("${paused.filePath!!}.items")
            assertFalse("paused post-refresh refusal must not leak a.jpg.gone", File(itemsFolder, "a.jpg.gone").exists())

            // Resuming retries a.jpg (not skipped!) and finishes cleanly.
            mgr.resumeDownload(1)
            val resumedA = gated.awaitStarts(4)
            assertEquals("https://cdn/v2/a", resumedA.url)
            resumedA.finish("https://cdn/v2/a".toByteArray())
            val resumedB = gated.awaitStarts(5)
            assertEquals("https://cdn/v2/b", resumedB.url)
            resumedB.finish("https://cdn/v2/b".toByteArray())
            val done = awaitTask(mgr) { it.state == DownloadState.COMPLETED }
            assertEquals(setOf("a.jpg", "b.jpg"), contents(File(done.filePath!!)).keys)
        }

        // 2. Interrupted by transient network failure
        dao.release()
        managers.forEach { it.drainBackgroundWork() }
        managers.clear()
        db.close()
        File(context.filesDir, "downloads").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        rows = db.downloadDao()
        dao = HoldingArchiveDao(rows)
        server.asked.clear()

        val listCalls = AtomicInteger(0)
        lister.onList = { _, list, _, onFound ->
            val gen = listCalls.incrementAndGet()
            val items = listOf("a.jpg" to "https://cdn/v$gen/a", "b.jpg" to "https://cdn/v$gen/b")
            list.writeText(items.joinToString("\n") { (n, u) -> """{"name": "$n", "url": "$u", "http_headers": {}}""" })
            onFound(items.size)
            true
        }
        server.answer = { url ->
            when {
                url.endsWith("/a") -> Result.failure(IOException("HTTP 401: Unauthorized"))
                url.endsWith("/b") -> Result.failure(SocketTimeoutException("timeout"))
                else -> Result.success(url.toByteArray())
            }
        }
        manager = newManager()
        manager.restore()
        manager.startArchive(request)
        val failed = awaitTask { it.state == DownloadState.FAILED }
        assertTrue(failed.error is DownloadError.Network)
        val itemsFolder = File("${failed.filePath!!}.items")
        assertFalse("network failure must not leak a.jpg.gone", File(itemsFolder, "a.jpg.gone").exists())

        // On Try again, both files succeed once the server recovers.
        server.answer = { Result.success(it.toByteArray()) }
        manager.resumeDownload(failed.id)
        val done = awaitTask { it.state == DownloadState.COMPLETED }
        assertEquals(setOf("a.jpg", "b.jpg"), contents(File(done.filePath!!)).keys)
    }

    @Test
    fun `pause, cancel, and delete during an automatic relist stop cleanly, discard staged output, and leave no orphans`() = runBlocking {
        // 1. Pause during relist: stop file created, staged output discarded, original list.jsonl and .items/ kept.
        run {
            val relistEntered = CompletableDeferred<Pair<File, File>>()
            val allowRelistExit = CompletableDeferred<Unit>()
            val listCalls = AtomicInteger(0)
            lister.onList = { _, list, stop, onFound ->
                if (listCalls.incrementAndGet() == 1) {
                    list.writeText("""{"name": "a.jpg", "url": "https://cdn/old/a", "http_headers": {}}""")
                    onFound(1)
                    true
                } else {
                    relistEntered.complete(list to stop)
                    allowRelistExit.await()
                    // Even if the lister wrote a staged file right before exiting, pause must discard it.
                    list.writeText("""{"name": "a.jpg", "url": "https://cdn/stale/a", "http_headers": {}}""")
                    true
                }
            }
            server.answer = { url ->
                if (url.contains("/old/")) Result.failure(IOException("HTTP 403: Forbidden"))
                else Result.success(url.toByteArray())
            }
            manager.restore()
            manager.startArchive(request)

            val (stagedFile, stopFile) = withTimeout(10_000L) { relistEntered.await() }
            val task = awaitTask { it.step is DownloadStep.FindingPosts && listCalls.get() == 2 }
            manager.pauseDownload(task.id)
            awaitTask { it.state == DownloadState.PAUSED }
            assertTrue("stop file must be created on pause during relist", stopFile.exists())
            allowRelistExit.complete(Unit)
            lister.awaitReturned(2)
            withTimeout(10_000L) {
                while (stagedFile.exists()) delay(10)
            }
            val itemsFolder = File("${task.filePath!!}.items")
            assertTrue(".items/ must stay on pause", itemsFolder.isDirectory)
            assertFalse("staged refresh file must be discarded on pause", stagedFile.exists())
            assertTrue(
                "original list.jsonl must remain intact after paused relist",
                File(itemsFolder, "list.jsonl").readText().contains("https://cdn/old/a"),
            )
        }

        // 2. Cancel during relist: stop file created, staged output discarded, state stays CANCELLED.
        run {
            dao.release()
            managers.forEach { it.drainBackgroundWork() }
            managers.clear()
            db.close()
            File(context.filesDir, "downloads").deleteRecursively()
            db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
            rows = db.downloadDao()
            dao = HoldingArchiveDao(rows)
            server.asked.clear()

            val relistEntered = CompletableDeferred<Pair<File, File>>()
            val allowRelistExit = CompletableDeferred<Unit>()
            val listCalls = AtomicInteger(0)
            val cancelLister = FakeLister().apply {
                onList = { _, list, stop, onFound ->
                    if (listCalls.incrementAndGet() == 1) {
                        list.writeText("""{"name": "a.jpg", "url": "https://cdn/old/a", "http_headers": {}}""")
                        onFound(1)
                        true
                    } else {
                        relistEntered.complete(list to stop)
                        allowRelistExit.await()
                        list.writeText("""{"name": "a.jpg", "url": "https://cdn/stale/a", "http_headers": {}}""")
                        true
                    }
                }
            }
            server.answer = { Result.failure(IOException("HTTP 401: Unauthorized")) }
            val mgr = newManager(archiveLister = cancelLister)
            mgr.restore()
            mgr.startArchive(request)

            val (stagedFile, stopFile) = withTimeout(10_000L) { relistEntered.await() }
            val task = awaitTask(mgr) { it.step is DownloadStep.FindingPosts && listCalls.get() == 2 }
            mgr.cancelDownload(task.id)
            awaitTask(mgr) { it.state == DownloadState.CANCELLED }
            assertTrue("stop file must be created on cancel during relist", stopFile.exists())
            allowRelistExit.complete(Unit)
            cancelLister.awaitReturned(2)
            withTimeout(10_000L) {
                while (stagedFile.exists()) delay(10)
            }
            assertEquals(DownloadState.CANCELLED, mgr.downloads.value.single().state)
            assertFalse("staged refresh file must be discarded on cancel", stagedFile.exists())
        }

        // 3. Delete during relist: stop file stays until relist exits, then .items/ is deleted.
        dao.release()
        managers.forEach { it.drainBackgroundWork() }
        managers.clear()
        db.close()
        File(context.filesDir, "downloads").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        rows = db.downloadDao()
        dao = HoldingArchiveDao(rows)
        server.asked.clear()

        val relistEntered = CompletableDeferred<File>()
        val allowCheckStop = CompletableDeferred<Unit>()
        val stopObserved = CompletableDeferred<Boolean>()
        val allowExit = CompletableDeferred<Unit>()
        val listCalls = AtomicInteger(0)
        val deleteLister = FakeLister().apply {
            onList = { _, list, stop, onFound ->
                if (listCalls.incrementAndGet() == 1) {
                    list.writeText("""{"name": "a.jpg", "url": "https://cdn/old/a", "http_headers": {}}""")
                    onFound(1)
                    true
                } else {
                    relistEntered.complete(stop)
                    allowCheckStop.await()
                    stopObserved.complete(stop.exists())
                    allowExit.await()
                    true
                }
            }
        }
        server.answer = { Result.failure(IOException("HTTP 403: Forbidden")) }
        val mgr = newManager(archiveLister = deleteLister)
        mgr.restore()
        mgr.startArchive(request)

        val stopFile = withTimeout(10_000L) { relistEntered.await() }
        val deletedTask = mgr.downloads.value.single()
        val deletedFolder = File("${deletedTask.filePath!!}.items")
        assertEquals(deletedFolder, stopFile.parentFile)

        mgr.deleteTask(deletedTask.id)
        withTimeout(10_000L) {
            while (mgr.downloads.value.isNotEmpty() || rows.getById(deletedTask.id) != null) delay(10)
        }
        allowCheckStop.complete(Unit)
        assertTrue("stop file must stay intact while relist is exiting", withTimeout(10_000L) { stopObserved.await() })
        assertTrue(".items/ must stay intact until relist exits", deletedFolder.isDirectory)

        allowExit.complete(Unit)
        withTimeout(10_000L) {
            while (deletedFolder.exists()) delay(10)
        }
        assertFalse(".items/ must be deleted once relist exits", deletedFolder.exists())
    }

    // ---- helpers ---- //

    private fun contents(zip: File): Map<String, String> = ZipFile(zip).use { file ->
        file.entries().asSequence().associate { entry ->
            entry.name to file.getInputStream(entry).bufferedReader().readText()
        }
    }

    private suspend fun awaitTask(
        on: DownloadManager = manager,
        predicate: (DownloadTask) -> Boolean,
    ): DownloadTask {
        repeat(250) {
            on.downloads.value.firstOrNull(predicate)?.let { return it }
            delay(20)
        }
        throw AssertionError("no task matched; tasks were ${on.downloads.value}")
    }
}

/** Answers each address with its own text, unless [answer] says otherwise; finishes at once. */
private class FileServer : MediaDownloader {
    val asked = CopyOnWriteArrayList<String>()
    val cookies = CopyOnWriteArrayList<String?>()
    var answer: (String) -> Result<ByteArray> = { Result.success(it.toByteArray()) }
    var onCompleteDelivered: ((String, Result<File>) -> Unit)? = null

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
        asked += url
        this.cookies.add(cookies)
        val result = answer(url).fold(
            onSuccess = { bytes ->
                saveFile.parentFile?.mkdirs()
                saveFile.writeBytes(bytes)
                onProgress(saveFile.length(), saveFile.length())
                Result.success(saveFile)
            },
            onFailure = { Result.failure(it) },
        )
        onComplete(result)
        onCompleteDelivered?.invoke(url, result)
    }

    override fun cancel(taskId: Long) = Unit
}

/** Writes [entries] as a finished list, or fails, or waits on [hold] until released or asked to stop. */
private class FakeLister : ArchiveLister {
    var entries: List<Pair<String, String>> = emptyList()
    var failWith: Exception? = null
    var hold: CompletableDeferred<Unit>? = null
    var onList: (suspend (source: String, list: File, stop: File, onFound: (Int) -> Unit) -> Boolean)? = null
    val sources = CopyOnWriteArrayList<String>()
    private val returned = CopyOnWriteArrayList<Unit>()

    override suspend fun list(source: String, list: File, stop: File, onFound: (Int) -> Unit) {
        sources += source
        try {
            if (onList?.invoke(source, list, stop, onFound) == true) return
            failWith?.let { throw it }
            hold?.let { gate ->
                while (!gate.isCompleted && !stop.exists()) delay(10)
                if (stop.exists()) return
            }
            list.writeText(entries.joinToString("\n") { (name, url) -> """{"name": "$name", "url": "$url", "http_headers": {}}""" })
            onFound(entries.size)
        } finally {
            returned += Unit
        }
    }

    suspend fun awaitStarted() {
        repeat(250) {
            if (sources.isNotEmpty()) return
            delay(20)
        }
        throw AssertionError("the listing never started")
    }

    suspend fun awaitReturned(times: Int) {
        repeat(250) {
            if (returned.size >= times) return
            delay(20)
        }
        throw AssertionError("the listing did not stop")
    }
}

private class HoldingArchiveDao(private val real: DownloadDao) : DownloadDao by real {
    @Volatile
    private var gate: CompletableDeferred<Unit>? = null
    @Volatile
    private var held = CompletableDeferred<Unit>()

    fun holdCompleted() {
        held = CompletableDeferred()
        gate = CompletableDeferred()
    }

    fun release() {
        gate?.complete(Unit)
        gate = null
    }

    suspend fun awaitHeld() = withTimeout(10_000L) { held.await() }

    override suspend fun update(task: DownloadEntity) {
        if (task.state == DownloadState.COMPLETED) {
            gate?.let {
                held.complete(Unit)
                it.await()
            }
        }
        real.update(task)
    }
}

private class GatedDownloader : MediaDownloader {
    data class Started(
        val taskId: Long,
        val url: String,
        val saveFile: File,
        val onComplete: (Result<File>) -> Unit,
    ) {
        fun finish(bytes: ByteArray) {
            saveFile.parentFile?.mkdirs()
            saveFile.writeBytes(bytes)
            onComplete(Result.success(saveFile))
        }
    }

    val starts = CopyOnWriteArrayList<Started>()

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
        starts += Started(taskId, url, saveFile, onComplete)
    }

    override fun cancel(taskId: Long) = Unit

    suspend fun awaitStarts(count: Int): Started {
        withTimeout(10_000L) {
            while (starts.size < count) delay(10)
        }
        return starts[count - 1]
    }
}

private class FakeArchiveNetworkMonitor(initialOnline: Boolean) : NetworkMonitor {
    private val _isOnline = MutableStateFlow(initialOnline)
    override val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()
    fun setOnline(online: Boolean) {
        _isOnline.value = online
    }
}
