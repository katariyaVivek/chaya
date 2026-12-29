package com.chaya.app.download

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.room.Room
import com.chaya.app.ChayaApplication
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.DownloadDao
import com.chaya.app.torrent.FakeTorrents
import com.chaya.app.torrent.TorrentDownloader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

/**
 * Deterministic regression tests verifying that [DownloadManager.deleteTask] and torrent deletion
 * await active [Join] (MP4 and WebM) and [Pack] (account archive ZIP and multi-file torrent ZIP)
 * coroutines before final cleanup and before releasing reserved filenames.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadManagerJoinPackDeleteTest {

    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private lateinit var dao: DownloadDao
    private lateinit var saveDir: File
    private val managers = mutableListOf<DownloadManager>()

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
        saveDir = File(context.filesDir, "downloads")
        saveDir.deleteRecursively()
        saveDir.mkdirs()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.downloadDao()
    }

    @After
    fun tearDown() {
        runBlocking { managers.forEach { it.drainBackgroundWork() } }
        managers.clear()
        db.close()
        saveDir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private fun newManager(
        downloader: MediaDownloader = InstantDownloader(),
        merger: MediaMerger = ControllableMerger(),
        archiveLister: ArchiveLister? = null,
        torrents: TorrentDownloader? = null,
        context: Context = this.context,
    ): DownloadManager = DownloadManager(
        context = context,
        dao = dao,
        downloader = downloader,
        freeBytes = { Long.MAX_VALUE },
        merger = merger,
        archiveLister = archiveLister,
        archiveRetryDelaysMillis = listOf(10L),
        torrents = torrents,
        galleryExporter = object : GalleryExporter {
            override suspend fun export(file: File, displayName: String, mimeType: String): String? = null
            override fun delete(uri: String) {}
        },
    ).also { managers += it }

    private suspend fun awaitUntil(timeoutMs: Long = 10_000L, predicate: suspend () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                yield()
            }
        }
    }

    private fun twoTrackRequest(fileName: String, mimeType: String, title: String) = DownloadRequest(
        url = "https://cdn.example/video-$fileName",
        audioUrl = "https://cdn.example/audio-$fileName",
        fileName = fileName,
        mimeType = mimeType,
        title = title,
        pageUrl = "https://example.com/watch",
    )

    private fun archiveRequest(fileName: String = "alice.zip") = ArchiveRequest(
        source = "${ARCHIVE_SCHEME}instagram:alice",
        fileName = fileName,
        title = "@alice",
        pageUrl = "https://instagram.com/alice",
    )

    private class InstantDownloader(
        private val payloadFor: (String) -> ByteArray = { it.toByteArray() },
    ) : MediaDownloader {
        val starts = CopyOnWriteArrayList<File>()
        val awaitIdleCount = AtomicInteger(0)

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
            starts += saveFile
            saveFile.parentFile?.mkdirs()
            saveFile.writeBytes(payloadFor(url))
            onComplete(Result.success(saveFile))
        }

        override fun cancel(taskId: Long) = Unit

        override fun awaitIdle(taskId: Long) {
            awaitIdleCount.incrementAndGet()
        }
    }

    private class ControllableMerger : MediaMerger {
        data class Call(val picture: File, val sound: File, val output: File, val container: JoinContainer)

        val calls = CopyOnWriteArrayList<Call>()
        val callCount = AtomicInteger(0)

        @Volatile
        var onMerge: (callIndex: Int, call: Call) -> Unit = { _, _ -> }

        override fun merge(picture: File, sound: File, output: File, container: JoinContainer) {
            val idx = callCount.incrementAndGet()
            val call = Call(picture, sound, output, container)
            calls += call
            output.parentFile?.mkdirs()
            output.writeBytes("merged-$idx-${container.name}".toByteArray())
            onMerge(idx, call)
        }
    }

    private class StaticLister(
        private val entries: List<Pair<String, String>>,
    ) : ArchiveLister {
        override suspend fun list(source: String, list: File, stop: File, onFound: (Int) -> Unit) {
            list.parentFile?.mkdirs()
            list.writeText(
                entries.joinToString("\n") { (name, itemUrl) ->
                    """{"name":"$name","url":"$itemUrl","headers":{}}"""
                } + "\n",
            )
            onFound(entries.size)
        }
    }

    // ---- 1. Two-track joinNow: delete and re-download during active merge (MP4 & WebM) ---- //

    @Test
    fun `deleting an active MP4 join keeps its filename reserved until merge exits so redownload stays intact`() = runBlocking {
        verifyDeleteAndRedownloadDuringJoin(
            fileName = "Clip.mp4",
            expectedSecondName = "Clip (2).mp4",
            mimeType = "video/mp4",
            expectedContainer = JoinContainer.MP4,
        )
    }

    @Test
    fun `deleting an active WebM join keeps its filename reserved until merge exits so redownload stays intact`() = runBlocking {
        verifyDeleteAndRedownloadDuringJoin(
            fileName = "Clip.webm",
            expectedSecondName = "Clip (2).webm",
            mimeType = "video/webm",
            expectedContainer = JoinContainer.WEBM,
        )
    }

    private suspend fun verifyDeleteAndRedownloadDuringJoin(
        fileName: String,
        expectedSecondName: String,
        mimeType: String,
        expectedContainer: JoinContainer,
    ) {
        val firstMergeEntered = CountDownLatch(1)
        val releaseFirstMerge = CountDownLatch(1)
        val merger = ControllableMerger()
        merger.onMerge = { idx, _ ->
            if (idx == 1) {
                firstMergeEntered.countDown()
                assertTrue("timed out waiting to release first merge", releaseFirstMerge.await(10, TimeUnit.SECONDS))
            }
        }
        val downloader = InstantDownloader()
        val manager = newManager(downloader = downloader, merger = merger)
        manager.restore()

        val req = twoTrackRequest(fileName, mimeType, "Clip")
        manager.startDownload(req)
        assertTrue("first join never entered merge", firstMergeEntered.await(5, TimeUnit.SECONDS))
        val first = manager.downloads.value.single()
        val firstPath = first.filePath!!

        // Delete the active join and wait until deleteTaskNow has finished awaitIdle and is awaiting activeJoin.
        manager.deleteTask(first.id)
        assertTrue("deleted task must disappear from UI list immediately", manager.downloads.value.isEmpty())
        awaitUntil { dao.getById(first.id) == null && downloader.awaitIdleCount.get() >= 1 }

        // Start a second download with the exact same title while the first join is still merging.
        manager.startDownload(req)
        awaitUntil { manager.downloads.value.size == 1 && manager.downloads.value.single().state == DownloadState.COMPLETED }
        val second = manager.downloads.value.single()
        assertNotEquals("redownload must not claim the deleted join's path while merge is active", firstPath, second.filePath)
        assertEquals(expectedSecondName, second.fileName)
        assertEquals(expectedContainer, merger.calls[0].container)
        assertEquals(expectedContainer, merger.calls[1].container)

        // Now let the orphaned first merge finish and clean up; the second download's file must stay intact.
        releaseFirstMerge.countDown()
        manager.drainBackgroundWork()

        val secondFile = File(second.filePath!!)
        assertTrue("second download's finished file must remain intact", secondFile.isFile)
        assertEquals("merged-2-${expectedContainer.name}", secondFile.readText())
        assertFalse("deleted task's output must not exist", File(firstPath).exists())
        assertFalse("deleted task's .joining must not exist", File("$firstPath.joining").exists())
        assertFalse("deleted task's .video must not exist", File("$firstPath.video").exists())
        assertFalse("deleted task's .audio must not exist", File("$firstPath.audio").exists())
        assertNull(dao.getById(first.id))

        // Once the deleted join has drained, the original filename must be released for a future download.
        manager.startDownload(req)
        awaitUntil { manager.downloads.value.size == 2 && manager.downloads.value.all { it.state == DownloadState.COMPLETED } }
        val third = manager.downloads.value.first { it.id != second.id }
        assertEquals(fileName, third.fileName)
    }

    /** Holds the first start of the download service, which a new download asks for before it gives its name back. */
    private class HoldingContext(base: Context) : ContextWrapper(base) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val starts = AtomicInteger(0)

        override fun startForegroundService(service: Intent): ComponentName {
            if (starts.incrementAndGet() == 1) {
                entered.countDown()
                assertTrue("timed out waiting to release the start", release.await(10, TimeUnit.SECONDS))
            }
            return ComponentName(this, DownloadService::class.java)
        }
    }

    @Test
    fun `a download deleted while it is still starting keeps its filename reserved until its join ends`() = runBlocking {
        val holding = HoldingContext(context)
        val mergeEntered = CountDownLatch(1)
        val releaseMerge = CountDownLatch(1)
        val merger = ControllableMerger()
        merger.onMerge = { idx, _ ->
            if (idx == 1) {
                mergeEntered.countDown()
                releaseMerge.await(10, TimeUnit.SECONDS)
            }
        }
        val downloader = InstantDownloader()
        val manager = newManager(downloader = downloader, merger = merger, context = holding)
        manager.restore()
        val startGaveNameBack = CountDownLatch(1)
        manager.afterNameRelease = { startGaveNameBack.countDown() }

        try {
            val req = twoTrackRequest("Clip.webm", "video/webm", "Clip")
            manager.startDownload(req)
            assertTrue("start never asked for the service", holding.entered.await(5, TimeUnit.SECONDS))
            assertTrue("first join never entered merge", mergeEntered.await(5, TimeUnit.SECONDS))
            val first = manager.downloads.value.single()

            // Deleted while its start still holds the name; then the start ends, with the join still running.
            manager.deleteTask(first.id)
            awaitUntil { dao.getById(first.id) == null && downloader.awaitIdleCount.get() >= 1 }
            holding.release.countDown()
            assertTrue("start never gave its name back", startGaveNameBack.await(5, TimeUnit.SECONDS))

            manager.startDownload(req)
            awaitUntil { manager.downloads.value.singleOrNull()?.state == DownloadState.COMPLETED }
            val second = manager.downloads.value.single()
            assertEquals("Clip (2).webm", second.fileName)

            releaseMerge.countDown()
            manager.drainBackgroundWork()
            assertEquals("merged-2-WEBM", File(second.filePath!!).readText())
            assertFalse("deleted task's output must not exist", File(first.filePath!!).exists())

            // Every hold is given back in the end, so the plain name is free again.
            manager.startDownload(req)
            awaitUntil { manager.downloads.value.size == 2 && manager.downloads.value.all { it.state == DownloadState.COMPLETED } }
            assertEquals("Clip.webm", manager.downloads.value.first { it.id != second.id }.fileName)
        } finally {
            holding.release.countDown()
            releaseMerge.countDown()
        }
    }

    // ---- 2. Two-track joinNow: delete before temp file creation (MP4 & WebM) ---- //

    @Test
    fun `deleting an MP4 join before temp file creation holds reservation and never invokes merger`() = runBlocking {
        verifyDeleteBeforeJoinTempCreation(
            fileName = "PreJoin.mp4",
            expectedSecondName = "PreJoin (2).mp4",
            mimeType = "video/mp4",
        )
    }

    @Test
    fun `deleting a WebM join before temp file creation holds reservation and never invokes merger`() = runBlocking {
        verifyDeleteBeforeJoinTempCreation(
            fileName = "PreJoin.webm",
            expectedSecondName = "PreJoin (2).webm",
            mimeType = "video/webm",
        )
    }

    private suspend fun verifyDeleteBeforeJoinTempCreation(
        fileName: String,
        expectedSecondName: String,
        mimeType: String,
    ) {
        val joinEntered = CountDownLatch(1)
        val releaseJoin = CountDownLatch(1)
        val firstJoinId = AtomicInteger(-1)
        val downloader = InstantDownloader()
        val merger = ControllableMerger()
        val manager = newManager(downloader = downloader, merger = merger)
        manager.restore()

        manager.beforeJoinStart = { id ->
            if (firstJoinId.compareAndSet(-1, id.toInt())) {
                joinEntered.countDown()
                assertTrue("timed out waiting to release pre-creation join", releaseJoin.await(10, TimeUnit.SECONDS))
            }
        }

        val req = twoTrackRequest(fileName, mimeType, "PreJoin")
        manager.startDownload(req)
        assertTrue("joinNow never entered beforeJoinStart", joinEntered.await(5, TimeUnit.SECONDS))
        val first = manager.downloads.value.single()
        val firstPath = first.filePath!!
        assertFalse(".joining must not exist yet", File("$firstPath.joining").exists())

        manager.deleteTask(first.id)
        assertTrue(manager.downloads.value.isEmpty())
        awaitUntil { dao.getById(first.id) == null && downloader.awaitIdleCount.get() >= 1 }

        // Start a second download while the deleted join is still held before reading output.
        manager.startDownload(req)
        awaitUntil { manager.downloads.value.size == 1 && manager.downloads.value.single().state == DownloadState.COMPLETED }
        val second = manager.downloads.value.single()
        assertNotEquals("filename must stay reserved while pre-creation join coroutine is alive", firstPath, second.filePath)
        assertEquals(expectedSecondName, second.fileName)

        // Release the deleted join; it must see !stillRunning under lockOf(id) and exit without merging.
        releaseJoin.countDown()
        manager.drainBackgroundWork()

        assertEquals("only the second download should have invoked merger.merge", 1, merger.callCount.get())
        assertTrue("second download's file must remain intact", File(second.filePath!!).isFile)
        assertFalse(File(firstPath).exists())
        assertFalse(File("$firstPath.joining").exists())
        assertFalse(File("$firstPath.video").exists())
        assertFalse(File("$firstPath.audio").exists())
    }

    // ---- 3. Account archive packNow: delete and re-download during active ZIP pack ---- //

    @Test
    fun `deleting an active archive pack keeps its filename reserved until pack exits so redownload stays intact`() = runBlocking {
        val packEntered = CountDownLatch(1)
        val releasePack = CountDownLatch(1)
        val firstPackId = AtomicInteger(-1)
        val downloader = InstantDownloader()
        val lister = StaticLister(listOf("a.jpg" to "https://cdn.example/a", "b.jpg" to "https://cdn.example/b"))
        val manager = newManager(downloader = downloader, archiveLister = lister)
        manager.restore()

        manager.onArchivePackWriting = { id ->
            if (firstPackId.compareAndSet(-1, id.toInt())) {
                packEntered.countDown()
                assertTrue("timed out waiting to release first pack", releasePack.await(10, TimeUnit.SECONDS))
            }
        }

        val req = archiveRequest("alice.zip")
        manager.startArchive(req)
        assertTrue("first archive pack never entered", packEntered.await(5, TimeUnit.SECONDS))
        val first = manager.downloads.value.single()
        val firstPath = first.filePath!!

        manager.deleteTask(first.id)
        assertTrue(manager.downloads.value.isEmpty())
        awaitUntil { dao.getById(first.id) == null && downloader.awaitIdleCount.get() >= 1 }

        // Re-download the same archive while the first pack is still writing.
        manager.startArchive(req)
        awaitUntil { manager.downloads.value.size == 1 && manager.downloads.value.single().state == DownloadState.COMPLETED }
        val second = manager.downloads.value.single()
        assertNotEquals("redownloaded archive must not claim deleted archive's path while packing", firstPath, second.filePath)
        assertEquals("alice (2).zip", second.fileName)

        // Release the orphaned first pack; the second archive's ZIP must stay intact.
        releasePack.countDown()
        manager.drainBackgroundWork()

        val secondZip = File(second.filePath!!)
        assertTrue("second archive ZIP must exist", secondZip.isFile)
        ZipFile(secondZip).use { zf ->
            assertEquals("https://cdn.example/a", zf.getInputStream(zf.getEntry("a.jpg")).reader().readText())
            assertEquals("https://cdn.example/b", zf.getInputStream(zf.getEntry("b.jpg")).reader().readText())
        }
        assertFalse("deleted archive ZIP must not exist", File(firstPath).exists())
        assertFalse("deleted archive .zipping must not exist", File("$firstPath.zipping").exists())
        assertFalse("deleted archive .items/ must not exist", File("$firstPath.items").exists())

        // Original filename is released after the deleted pack drains.
        manager.startArchive(req)
        awaitUntil { manager.downloads.value.size == 2 && manager.downloads.value.all { it.state == DownloadState.COMPLETED } }
        val third = manager.downloads.value.first { it.id != second.id }
        assertEquals("alice.zip", third.fileName)
    }

    // ---- 4. Account archive packNow: delete before .zipping temp file creation ---- //

    @Test
    fun `deleting an archive pack before temp file creation holds reservation and exits without creating zipping`() = runBlocking {
        val packStartEntered = CountDownLatch(1)
        val releasePackStart = CountDownLatch(1)
        val firstPackId = AtomicInteger(-1)
        val packWriteCount = AtomicInteger(0)
        val downloader = InstantDownloader()
        val lister = StaticLister(listOf("a.jpg" to "https://cdn.example/a"))
        val manager = newManager(downloader = downloader, archiveLister = lister)
        manager.restore()

        manager.beforeArchivePackStart = { id ->
            if (firstPackId.compareAndSet(-1, id.toInt())) {
                packStartEntered.countDown()
                assertTrue("timed out waiting to release pre-creation pack", releasePackStart.await(10, TimeUnit.SECONDS))
            }
        }
        manager.onArchivePackWriting = { _ -> packWriteCount.incrementAndGet() }

        val req = archiveRequest("prepack.zip")
        manager.startArchive(req)
        assertTrue("packNow never entered beforeArchivePackStart", packStartEntered.await(5, TimeUnit.SECONDS))
        val first = manager.downloads.value.single()
        val firstPath = first.filePath!!
        assertFalse(".zipping must not exist yet", File("$firstPath.zipping").exists())

        manager.deleteTask(first.id)
        assertTrue(manager.downloads.value.isEmpty())
        awaitUntil { dao.getById(first.id) == null && downloader.awaitIdleCount.get() >= 1 }

        manager.startArchive(req)
        awaitUntil { manager.downloads.value.size == 1 && manager.downloads.value.single().state == DownloadState.COMPLETED }
        val second = manager.downloads.value.single()
        assertNotEquals("filename must stay reserved while pre-creation pack coroutine is alive", firstPath, second.filePath)
        assertEquals("prepack (2).zip", second.fileName)

        releasePackStart.countDown()
        manager.drainBackgroundWork()

        assertEquals("only the second archive should have opened .zipping", 1, packWriteCount.get())
        assertTrue(File(second.filePath!!).isFile)
        assertFalse(File(firstPath).exists())
        assertFalse(File("$firstPath.zipping").exists())
        assertFalse(File("$firstPath.items").exists())
    }

    // ---- 5. deleteTorrent awaits active packNow before deleting torrent folder ---- //

    @Test
    fun `deleteTorrent awaits active packNow before deleting the torrent folder`() = runBlocking {
        val torrents = FakeTorrents()
        val manager = newManager(torrents = torrents)
        manager.restore()

        val packEntered = CountDownLatch(1)
        val releasePack = CountDownLatch(1)
        val folderExistedDuringPack = AtomicInteger(0)

        manager.onArchivePackWriting = { _ ->
            packEntered.countDown()
            assertTrue("timed out waiting to release torrent pack", releasePack.await(10, TimeUnit.SECONDS))
        }

        manager.startTorrent("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=BigPack")
        awaitUntil { torrents.runs.size == 1 }
        val run = torrents.runs.single()
        repeat(150) { run.write("Program/lib/$it.dat") }

        run.listener.finished()
        assertTrue("torrent pack never entered", packEntered.await(5, TimeUnit.SECONDS))

        manager.deleteTask(run.id)
        assertTrue(manager.downloads.value.isEmpty())
        awaitUntil { dao.getById(run.id) == null }

        // While packNow is still active, deleteTorrent must NOT have deleted the torrent folder yet.
        if (run.folder.exists()) folderExistedDuringPack.set(1)
        releasePack.countDown()
        manager.drainBackgroundWork()

        assertEquals("torrent folder must not be deleted while packNow is still running", 1, folderExistedDuringPack.get())
        assertFalse("torrent folder must be deleted once packNow finishes", run.folder.exists())
        assertNull(dao.getById(run.id))
    }

    // ---- 6. packNow cooperative stop between ZIP entries ---- //

    @Test
    fun `packNow stops cooperatively between ZIP entries when archive is deleted`() = runBlocking {
        val lister = StaticLister(
            listOf(
                "01.jpg" to "https://cdn.example/01",
                "02.jpg" to "https://cdn.example/02",
                "03.jpg" to "https://cdn.example/03",
            ),
        )
        val manager = newManager(archiveLister = lister)
        manager.restore()

        val packEntered = CountDownLatch(1)
        val deleted = CountDownLatch(1)
        manager.onArchivePackWriting = { id ->
            packEntered.countDown()
            assertTrue("timed out waiting for deleteTask", deleted.await(10, TimeUnit.SECONDS))
        }

        manager.startArchive(archiveRequest("coop.zip"))
        assertTrue("packNow never entered", packEntered.await(5, TimeUnit.SECONDS))
        val task = manager.downloads.value.single()
        val path = task.filePath!!
        manager.deleteTask(task.id)
        deleted.countDown()
        manager.drainBackgroundWork()

        assertTrue(manager.downloads.value.isEmpty())
        assertNull(dao.getById(task.id))
        assertFalse(File(path).exists())
        assertFalse(File("$path.zipping").exists())
        assertFalse(File("$path.items").exists())
    }
}
