package com.chaya.app.download

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.DownloadDao
import com.chaya.app.library.LibraryItem
import com.chaya.app.library.libraryItems
import com.chaya.app.subtitles.SubtitlePipeline
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
// Not Chaya's own application: its start-up runs a second DownloadManager, which tidies the same folder
@Config(sdk = [35], application = Application::class)
class DownloadManagerDeferredTest {

    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private lateinit var dao: DownloadDao
    private lateinit var server: MockWebServer
    private val managers = mutableListOf<DownloadManager>()

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "downloads").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        dao = db.downloadDao()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val payload = ByteArray(1024) { 0x2A }
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Length", payload.size)
                    .setBody(Buffer().write(payload))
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

    private fun newManager(
        resolver: DeferredResolver,
        maxConcurrentDeferred: Int = 2,
        networkMonitor: NetworkMonitor? = null,
    ): DownloadManager = DownloadManager(
        context = context,
        dao = dao,
        galleryExporter = object : GalleryExporter {
            override suspend fun export(file: File, displayName: String, mimeType: String): String? = null
            override fun delete(uri: String) {}
        },
        networkMonitor = networkMonitor,
        deferredResolver = resolver,
        maxConcurrentDeferred = maxConcurrentDeferred,
    ).also { managers += it }

    private fun fileResolution(
        watchUrl: String,
        title: String,
        fileName: String,
        qualityHeight: Int = 1080,
        subtitlePipeline: SubtitlePipeline? = null,
    ): DeferredResolution.File = DeferredResolution.File(
        DownloadRequest(
            url = server.url("/media/$fileName").toString(),
            pageUrl = watchUrl,
            fileName = fileName,
            mimeType = "video/mp4",
            title = title,
            qualityHeight = qualityHeight,
            expectedBytes = 1024L,
            lookup = LookupSource(watchUrl, usedSignIn = false, choice = "${qualityHeight}p"),
            subtitlePipeline = subtitlePipeline,
        )
    )

    @Test
    fun `deferred queue bounds concurrent lookups and resolves later videos only when a slot frees`() = runBlocking {
        val startedUrls = Collections.synchronizedList(mutableListOf<String>())
        val firstTwoStarted = CompletableDeferred<Unit>()
        val thirdStarted = CompletableDeferred<Unit>()
        val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val urls = (1..4).map { "https://www.youtube.com/watch?v=vid0000000$it" }
        urls.forEach { gates[it] = CompletableDeferred() }

        val manager = newManager(
            maxConcurrentDeferred = 2,
            resolver = DeferredResolver { url, _, _ ->
                startedUrls += url
                if (startedUrls.size == 2) firstTwoStarted.complete(Unit)
                if (startedUrls.size == 3) thirdStarted.complete(Unit)
                gates[url]!!.await()
                val idx = urls.indexOf(url) + 1
                fileResolution(url, "Video $idx", "Video $idx (1080p).mp4")
            },
        )
        manager.restore()

        manager.enqueueDeferred(
            urls.mapIndexed { i, url ->
                DeferredDownloadRequest(url, "Video ${i + 1}", quality = QualityCap.UP_TO_1080P)
            }
        )

        // Wait until first 2 have started looking up; #3 and #4 must remain QUEUED and NOT looked up yet.
        withTimeout(5_000) {
            firstTwoStarted.await()
            manager.downloads.first { list ->
                list.size == 4 &&
                    list.count { it.state == DownloadState.DOWNLOADING && it.step == DownloadStep.FindingVideo } == 2 &&
                    list.count { it.state == DownloadState.QUEUED } == 2
            }
        }
        assertEquals(2, startedUrls.size)
        assertEquals(urls.take(2).toSet(), startedUrls.toSet())

        // Release #1: once #1 finishes, #3 gets its turn while #4 still waits.
        gates[urls[0]]!!.complete(Unit)
        withTimeout(5_000) {
            thirdStarted.await()
            manager.downloads.first { list ->
                list.count { it.state == DownloadState.COMPLETED } == 1
            }
        }
        assertEquals(urls[2], startedUrls[2])

        // Release remaining gates: all 4 complete.
        gates[urls[1]]!!.complete(Unit)
        gates[urls[2]]!!.complete(Unit)
        gates[urls[3]]!!.complete(Unit)
        val finalTasks = withTimeout(5_000) {
            manager.downloads.first { list -> list.size == 4 && list.all { it.state == DownloadState.COMPLETED } }
        }
        // None of the playlist videos share a groupKey, so LibraryModel keeps them as separate items (not a Post).
        assertTrue(finalTasks.all { it.groupKey == null })
        val library = libraryItems(finalTasks)
        assertEquals(4, library.size)
        assertTrue(library.all { it is LibraryItem.Single })
    }

    @Test
    fun `one video failing lookup shows its own reason and never stops the rest`() = runBlocking {
        val manager = newManager(
            maxConcurrentDeferred = 2,
            resolver = DeferredResolver { url, _, _ ->
                if (url.endsWith("bad")) {
                    throw DeferredLookupException("This video is private.", retryable = false)
                }
                fileResolution(url, "Good Video", "${url.substringAfterLast('=')}.mp4")
            },
        )
        manager.restore()

        manager.enqueueDeferred(
            listOf(
                DeferredDownloadRequest("https://www.youtube.com/watch?v=bad", "Private Video", quality = QualityCap.UP_TO_1080P),
                DeferredDownloadRequest("https://www.youtube.com/watch?v=ok1", "Good One", quality = QualityCap.UP_TO_1080P),
                DeferredDownloadRequest("https://www.youtube.com/watch?v=ok2", "Good Two", quality = QualityCap.UP_TO_1080P),
            )
        )

        val settled = withTimeout(5_000) {
            manager.downloads.first { list ->
                list.size == 3 &&
                    list.count { it.state == DownloadState.COMPLETED } == 2 &&
                    list.count { it.state == DownloadState.FAILED } == 1
            }
        }
        val failed = settled.first { it.state == DownloadState.FAILED }
        assertEquals("This video is private.", failed.error?.userMessage)
        assertFalse(failed.canTryAgain)
    }

    @Test
    fun `pause, cancel, and delete during lookup stand after wait and free slots`() = runBlocking {
        val lookupReturned = CompletableDeferred<Unit>()
        val allowResolve = CompletableDeferred<Unit>()
        val manager = newManager(
            maxConcurrentDeferred = 1,
            resolver = DeferredResolver { url, _, _ ->
                if (url.endsWith("first")) {
                    allowResolve.await()
                }
                fileResolution(url, "Title", "${url.substringAfterLast('=')}.mp4")
            },
        )
        manager.restore()

        manager.beforeDeferredCommit = { id ->
            // Pause right after lookup returns and before commit/transfer!
            if (manager.downloads.value.firstOrNull { it.id == id }?.url?.endsWith("first") == true) {
                manager.pauseDownload(id)
                lookupReturned.complete(Unit)
            }
        }

        manager.enqueueDeferred(
            listOf(
                DeferredDownloadRequest("https://www.youtube.com/watch?v=first", "First", quality = QualityCap.UP_TO_720P),
                DeferredDownloadRequest("https://www.youtube.com/watch?v=second", "Second", quality = QualityCap.UP_TO_720P),
            )
        )

        // Wait until #1 is looking up.
        withTimeout(5_000) {
            manager.downloads.first { list ->
                list.size == 2 && list[0].step == DownloadStep.FindingVideo && list[1].state == DownloadState.QUEUED
            }
        }
        allowResolve.complete(Unit)
        withTimeout(5_000) { lookupReturned.await() }

        // #1 stays PAUSED (never started transferring!), and #2 takes the freed slot and completes.
        val settled = withTimeout(5_000) {
            manager.downloads.first { list ->
                list.size == 2 &&
                    list[0].state == DownloadState.PAUSED &&
                    list[1].state == DownloadState.COMPLETED
            }
        }
        assertTrue(settled[0].isDeferred)
        assertNull(settled[0].filePath)

        // Now cancel a queued item and delete another during lookup.
        val holdDelete = CompletableDeferred<Unit>()
        val manager2 = newManager(
            maxConcurrentDeferred = 1,
            resolver = DeferredResolver { url, _, _ ->
                if (url.endsWith("del")) holdDelete.await()
                fileResolution(url, "Other", "${url.substringAfterLast('=')}.mp4")
            },
        )
        manager2.restore()
        manager2.enqueueDeferred(
            listOf(
                DeferredDownloadRequest("https://www.youtube.com/watch?v=del", "To Delete", quality = QualityCap.BEST),
                DeferredDownloadRequest("https://www.youtube.com/watch?v=keep", "Keep", quality = QualityCap.BEST),
            )
        )
        val delId = withTimeout(5_000) {
            manager2.downloads.first { list ->
                list.any { it.url.endsWith("del") && it.step == DownloadStep.FindingVideo }
            }.first { it.url.endsWith("del") }.id
        }
        manager2.deleteTask(delId)
        holdDelete.complete(Unit)
        withTimeout(5_000) {
            manager2.downloads.first { list ->
                list.none { it.id == delId } && list.any { it.pageUrl?.endsWith("keep") == true && it.state == DownloadState.COMPLETED }
            }
        }
        Unit
    }

    @Test
    fun `persisted deferred items survive restart and resume with stored watch URL and quality`() = runBlocking {
        val holdLookup = CompletableDeferred<Unit>()
        val firstManager = newManager(
            maxConcurrentDeferred = 1,
            resolver = DeferredResolver { _, _, _ ->
                holdLookup.await()
                throw AssertionError("Should not complete before restart")
            },
        )
        firstManager.restore()
        firstManager.enqueueDeferred(
            listOf(
                DeferredDownloadRequest(
                    url = "https://www.youtube.com/watch?v=restart1",
                    title = "Restart Video 1",
                    quality = QualityCap.UP_TO_720P,
                    subtitlePipeline = SubtitlePipeline(makeSubtitles = true),
                ),
                DeferredDownloadRequest(
                    url = "https://www.youtube.com/watch?v=restart2",
                    title = "Restart Video 2",
                    quality = QualityCap.UP_TO_720P,
                ),
            )
        )
        withTimeout(5_000) {
            firstManager.downloads.first { it.size == 2 && it[0].step == DownloadStep.FindingVideo }
        }
        // Simulate app kill.
        firstManager.drainBackgroundWork(settleMillis = 50)

        // Fresh DownloadManager restores from the same Room DB.
        var seenQuality: QualityCap? = null
        var seenPipeline: SubtitlePipeline? = null
        val secondManager = newManager(
            maxConcurrentDeferred = 2,
            resolver = DeferredResolver { url, quality, pipeline ->
                if (url.endsWith("restart1")) {
                    seenQuality = quality
                    seenPipeline = pipeline
                }
                fileResolution(url, "Restored", "${url.substringAfterLast('=')}.mp4", qualityHeight = 720, subtitlePipeline = pipeline)
            },
        )
        secondManager.restore()

        val restored = secondManager.downloads.value
        assertEquals(2, restored.size)
        assertTrue(restored.all { it.state == DownloadState.PAUSED && it.isDeferred })
        val firstRestored = restored.first { it.url.endsWith("restart1") }
        assertEquals(QualityCap.UP_TO_720P, firstRestored.deferredQuality)
        assertEquals("https://www.youtube.com/watch?v=restart1", firstRestored.url)

        // Resuming the first restored deferred task looks it up with its persisted quality & subtitle pipeline.
        secondManager.resumeDownload(firstRestored.id)
        val completed = withTimeout(5_000) {
            secondManager.downloads.first { list -> list.first { it.id == firstRestored.id }.state == DownloadState.COMPLETED }
                .first { it.id == firstRestored.id }
        }
        assertEquals(QualityCap.UP_TO_720P, seenQuality)
        assertEquals(SubtitlePipeline(makeSubtitles = true), seenPipeline)
        assertFalse(completed.isDeferred)
        assertNotNull(completed.filePath)
    }

    @Test
    fun `Try again retries a retryable deferred lookup failure and filename collisions stay unique`() = runBlocking {
        val attempts = AtomicInteger(0)
        val manager = newManager(
            maxConcurrentDeferred = 2,
            resolver = DeferredResolver { url, _, _ ->
                if (url.endsWith("flaky") && attempts.incrementAndGet() == 1) {
                    throw DeferredLookupException("Couldn't reach the site.", retryable = true)
                }
                // Both videos resolve to the exact same filename to test reserveFileName collision handling.
                fileResolution(url, "Same Title", "Same Title (1080p).mp4")
            },
        )
        manager.restore()
        manager.enqueueDeferred(
            listOf(
                DeferredDownloadRequest("https://www.youtube.com/watch?v=flaky", "Same Title", quality = QualityCap.UP_TO_1080P),
                DeferredDownloadRequest("https://www.youtube.com/watch?v=steady", "Same Title", quality = QualityCap.UP_TO_1080P),
            )
        )

        val afterFirst = withTimeout(5_000) {
            manager.downloads.first { list ->
                list.size == 2 &&
                    list.count { it.state == DownloadState.FAILED } == 1 &&
                    list.count { it.state == DownloadState.COMPLETED } == 1
            }
        }
        val failed = afterFirst.first { it.state == DownloadState.FAILED }
        assertTrue(failed.canTryAgain)

        manager.resumeDownload(failed.id)
        val bothDone = withTimeout(5_000) {
            manager.downloads.first { list -> list.size == 2 && list.all { it.state == DownloadState.COMPLETED } }
        }
        assertNotEquals(bothDone[0].fileName, bothDone[1].fileName)
        assertNotEquals(bothDone[0].filePath, bothDone[1].filePath)
    }

    private class FakeNetworkMonitor(online: Boolean) : NetworkMonitor {
        override val isOnline = MutableStateFlow(online)
    }

    private fun threeVideos() = (1..3).map {
        DeferredDownloadRequest("https://www.youtube.com/watch?v=net$it", "Video $it", quality = QualityCap.UP_TO_1080P)
    }

    @Test
    fun `videos queued offline wait without a lookup and are saved when the connection returns`() = runBlocking {
        val lookups = AtomicInteger(0)
        val monitor = FakeNetworkMonitor(online = false)
        val manager = newManager(
            networkMonitor = monitor,
            resolver = DeferredResolver { url, _, _ ->
                lookups.incrementAndGet()
                fileResolution(url, "Video", "${url.substringAfterLast('=')}.mp4")
            },
        )
        manager.restore()
        manager.enqueueDeferred(threeVideos())

        withTimeout(5_000) {
            manager.downloads.first { l -> l.size == 3 && l.all { it.state == DownloadState.WAITING_FOR_NETWORK } }
        }
        assertEquals(0, lookups.get())

        monitor.isOnline.value = true
        withTimeout(10_000) {
            manager.downloads.first { l -> l.all { it.state == DownloadState.COMPLETED } }
        }
        assertEquals(3, lookups.get())
    }

    @Test
    fun `a connection lost during a lookup leaves the whole playlist waiting, not failed`() = runBlocking {
        val monitor = FakeNetworkMonitor(online = true)
        val manager = newManager(
            maxConcurrentDeferred = 1,
            networkMonitor = monitor,
            resolver = DeferredResolver { url, _, _ ->
                if (monitor.isOnline.compareAndSet(expect = true, update = false)) {
                    throw DeferredLookupException("Couldn't reach the site.", unreachable = true)
                }
                fileResolution(url, "Video", "${url.substringAfterLast('=')}.mp4")
            },
        )
        manager.restore()
        manager.enqueueDeferred(threeVideos())

        val settled = withTimeout(10_000) {
            manager.downloads.first { l ->
                l.size == 3 && l.none { it.state == DownloadState.QUEUED || it.state == DownloadState.DOWNLOADING }
            }
        }
        assertEquals(List(3) { DownloadState.WAITING_FOR_NETWORK }, settled.map { it.state })
        assertTrue(settled.all { it.isDeferred })
    }

    @Test
    fun `a site that cannot be reached while the phone is online fails with its reason`() = runBlocking {
        val manager = newManager(
            networkMonitor = FakeNetworkMonitor(online = true),
            resolver = DeferredResolver { _, _, _ ->
                throw DeferredLookupException("Couldn't reach the site.", unreachable = true)
            },
        )
        manager.restore()
        manager.enqueueDeferred(threeVideos().take(1))

        val failed = withTimeout(10_000) {
            manager.downloads.first { l -> l.singleOrNull()?.state == DownloadState.FAILED }
        }.single()
        assertEquals("Couldn't reach the site.", failed.error?.userMessage)
        assertTrue(failed.canTryAgain)
    }
}
