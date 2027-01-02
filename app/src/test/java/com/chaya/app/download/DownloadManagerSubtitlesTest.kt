package com.chaya.app.download

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.speech.Engine
import com.chaya.app.speech.Making
import com.chaya.app.speech.SpeechModel
import com.chaya.app.subtitles.Chapter
import com.chaya.app.subtitles.SubtitlePipeline
import com.chaya.app.subtitles.SubtitlePipelineCoordinator
import com.chaya.app.subtitles.SubtitlePipelineStage
import com.chaya.app.subtitles.SubtitleSource
import com.chaya.app.subtitles.SubtitleStore
import com.chaya.app.subtitles.Translating
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A video saved from a link keeps the site's subtitles, fetched as it starts, and loses them when it is deleted. */
@RunWith(RobolectricTestRunner::class)
// Not Chaya's own application: its start-up runs a second DownloadManager, which tidies the same folder
@Config(sdk = [35], application = Application::class)
class DownloadManagerSubtitlesTest {

    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private lateinit var server: MockWebServer
    private lateinit var subtitleDir: File
    private lateinit var store: SubtitleStore
    private lateinit var downloader: StartsOnly
    private lateinit var manager: DownloadManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        server = MockWebServer().apply { start() }
        subtitleDir = File(context.filesDir, "subtitles-test").apply { deleteRecursively() }
        store = SubtitleStore(subtitleDir)
        downloader = StartsOnly()
        manager = DownloadManager(context, db.downloadDao(), downloader, subtitles = store)
    }

    @After
    fun tearDown() {
        runBlocking { manager.drainBackgroundWork() }
        server.shutdown()
        db.close()
    }

    private fun request(
        subtitles: SubtitleSource?,
        chapters: List<Chapter> = emptyList(),
        subtitlePipeline: SubtitlePipeline? = null,
        expectedBytes: Long? = null,
    ) = DownloadRequest(
        url = "https://cdn.example/talk.mp4",
        fileName = "Talk (720p).mp4",
        mimeType = "video/mp4",
        title = "Talk",
        expectedBytes = expectedBytes,
        subtitles = subtitles,
        chapters = chapters,
        subtitlePipeline = subtitlePipeline,
    )

    private suspend fun waitFor(what: String, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!check() && System.currentTimeMillis() < deadline) delay(20)
        assertTrue(what, check())
    }

    private fun gatedSubtitleServer(
        vtt: String = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHello.\n",
    ): Pair<CountDownLatch, CountDownLatch> {
        val requestArrived = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestArrived.countDown()
                releaseResponse.await(10, TimeUnit.SECONDS)
                return MockResponse().setBody(vtt)
            }
        }
        return requestArrived to releaseResponse
    }

    @Test
    fun `the site's subtitles are kept with the video, and deleted with it`() = runBlocking {
        manager.restore()
        server.enqueue(MockResponse().setBody("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHello.\n"))

        manager.startDownload(request(SubtitleSource("en", server.url("/timedtext").toString())))

        waitFor("the download started") { manager.downloads.value.isNotEmpty() }
        val id = manager.downloads.value.single().id
        waitFor("the subtitles were kept") { store.has(id) }
        assertEquals(listOf("Hello."), store.load(id)?.lines?.map { it.text })

        manager.deleteTask(id)

        assertFalse(store.has(id))
    }

    @Test
    fun `a video's chapters are kept with it, and deleted with it`() = runBlocking {
        manager.restore()
        val chapters = listOf(Chapter(0, 30_000, "Intro"), Chapter(30_000, 90_000, "The answer"))

        manager.startDownload(request(subtitles = null, chapters = chapters))

        waitFor("the download started") { manager.downloads.value.isNotEmpty() }
        val id = manager.downloads.value.single().id
        waitFor("the chapters were kept") { store.loadChapters(id).isNotEmpty() }
        assertEquals(chapters, store.loadChapters(id))

        manager.deleteTask(id)

        assertTrue(store.loadChapters(id).isEmpty())
    }

    @Test
    fun `subtitles that cannot be fetched leave the video downloading without them`() = runBlocking {
        manager.restore()
        server.enqueue(MockResponse().setResponseCode(500))

        manager.startDownload(request(SubtitleSource("en", server.url("/timedtext").toString())))

        waitFor("the video reached the downloader") { synchronized(downloader.starts) { downloader.starts.isNotEmpty() } }
        waitFor("the site was asked") { server.requestCount == 1 }
        manager.drainBackgroundWork()
        val task = manager.downloads.value.single()
        assertEquals(DownloadState.DOWNLOADING, task.state)
        assertFalse(store.has(task.id))
    }

    @Test
    fun `fast direct download registers subtitles before transfer starts so awaitSubtitles waits and pipeline translates`() = runBlocking {
        manager.restore()
        val (requestArrived, releaseResponse) = gatedSubtitleServer()
        val awaitEntered = CountDownLatch(1)
        val awaitFinished = CompletableDeferred<Unit>()
        val translationStarted = CompletableDeferred<Pair<Long, String>>()
        val coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val speechStates = MutableStateFlow<Map<Long, Making>>(emptyMap())
        val translationStates = MutableStateFlow<Map<Long, Translating>>(emptyMap())

        val coordinator = SubtitlePipelineCoordinator(
            scope = coordinatorScope,
            downloads = manager.downloads,
            speechStates = { speechStates },
            translationStates = { translationStates },
            loadSubtitles = store::load,
            awaitSubtitles = { id ->
                awaitEntered.countDown()
                manager.awaitSubtitles(id)
                awaitFinished.complete(Unit)
            },
            startSpeech = { _, _, _ -> },
            stopSpeech = {},
            startTranslation = { id, _, to ->
                translationStarted.complete(id to to)
                translationStates.value = translationStates.value + (id to Translating.Running(to, "Talk", 0, 1))
            },
            stopTranslation = {},
            updatePipeline = manager::updateSubtitlePipeline,
            defaultEngine = { Engine.OnPhone(SpeechModel.NANO) },
            durationMs = { 10_000L },
        )
        coordinator.start()

        downloader.onStart = { _, saveFile, onComplete ->
            // Complete synchronously inside start(), before startDownload(request) returns from storeThenStart.
            saveFile.parentFile?.mkdirs()
            saveFile.writeBytes(byteArrayOf(1, 2, 3))
            onComplete(Result.success(saveFile))
            // Wait until SubtitlePipelineCoordinator has entered awaitSubtitles(id) before returning.
            assertTrue("coordinator entered awaitSubtitles", awaitEntered.await(5, TimeUnit.SECONDS))
        }

        try {
            manager.startDownload(
                request(
                    subtitles = SubtitleSource("en", server.url("/timedtext").toString()),
                    subtitlePipeline = SubtitlePipeline.requested(makeSubtitles = false, targetLanguage = "es"),
                ),
            )

            assertTrue("subtitle request arrived", requestArrived.await(5, TimeUnit.SECONDS))
            // While the subtitle response is still held, awaitSubtitles must still be suspended.
            assertFalse("awaitSubtitles must wait for registered subtitle fetch", awaitFinished.isCompleted)

            releaseResponse.countDown()
            val (id, lang) = withTimeout(5_000) { translationStarted.await() }
            assertEquals("es", lang)
            assertEquals(listOf("Hello."), store.load(id)?.lines?.map { it.text })
            val stage = manager.downloads.first { list ->
                list.firstOrNull { it.id == id }?.subtitlePipeline?.stage == SubtitlePipelineStage.TRANSLATING
            }.single().subtitlePipeline?.stage
            assertEquals(SubtitlePipelineStage.TRANSLATING, stage)
        } finally {
            releaseResponse.countDown()
            coordinatorScope.cancel()
        }
    }

    @Test
    fun `startDownload with insufficient storage starts no transfer, fetches no subtitles, and writes no chapters`() = runBlocking {
        val noSpaceManager = DownloadManager(
            context = context,
            dao = db.downloadDao(),
            downloader = downloader,
            freeBytes = { 0L },
            subtitles = store,
        )
        noSpaceManager.restore()
        server.enqueue(MockResponse().setBody("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHello.\n"))
        val chapters = listOf(Chapter(0, 30_000, "Intro"), Chapter(30_000, 90_000, "End"))

        try {
            noSpaceManager.startDownload(
                request(
                    subtitles = SubtitleSource("en", server.url("/timedtext").toString()),
                    chapters = chapters,
                    expectedBytes = 1024L,
                ),
            )

            val task = withTimeout(5_000) { noSpaceManager.downloads.first { it.isNotEmpty() }.single() }
            noSpaceManager.drainBackgroundWork()

            assertEquals(DownloadState.FAILED, task.state)
            assertEquals(DownloadError.StorageFull, task.error)
            assertTrue(synchronized(downloader.starts) { downloader.starts.isEmpty() })
            assertEquals(0, server.requestCount)
            assertFalse(store.has(task.id))
            assertTrue(store.loadChapters(task.id).isEmpty())
        } finally {
            noSpaceManager.drainBackgroundWork()
        }
    }

    @Test
    fun `deleting a download during an in-flight subtitle fetch cancels the HTTP call and leaves no file`() = runBlocking {
        manager.restore()
        val (requestArrived, releaseResponse) = gatedSubtitleServer()

        try {
            manager.startDownload(request(SubtitleSource("en", server.url("/timedtext").toString())))

            val id = withTimeout(5_000) { manager.downloads.first { it.isNotEmpty() }.single().id }
            assertTrue("subtitle request arrived", requestArrived.await(5, TimeUnit.SECONDS))

            manager.deleteTask(id)
            // Must finish promptly without waiting for the 60s OkHttp call timeout.
            withTimeout(5_000) { manager.drainBackgroundWork(settleMillis = 4_000) }
            releaseResponse.countDown()

            assertFalse(store.has(id))
            assertTrue(subtitleDir.listFiles().orEmpty().none { it.name.startsWith("$id.") })
        } finally {
            releaseResponse.countDown()
        }
    }

    @Test
    fun `deleting a download right before subtitle write leaves no orphaned srt file`() = runBlocking {
        manager.restore()
        server.enqueue(MockResponse().setBody("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHello.\n"))
        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        manager.beforeSubtitleWrite = {
            writeEntered.countDown()
            releaseWrite.await(10, TimeUnit.SECONDS)
        }

        try {
            manager.startDownload(request(SubtitleSource("en", server.url("/timedtext").toString())))

            val id = withTimeout(5_000) { manager.downloads.first { it.isNotEmpty() }.single().id }
            assertTrue("subtitle write reached guard", writeEntered.await(5, TimeUnit.SECONDS))

            manager.deleteTask(id)
            releaseWrite.countDown()
            withTimeout(5_000) { manager.drainBackgroundWork(settleMillis = 4_000) }

            assertFalse(store.has(id))
            assertTrue(subtitleDir.listFiles().orEmpty().none { it.name.startsWith("$id.") })
        } finally {
            releaseWrite.countDown()
        }
    }

    @Test
    fun `deleting a download right before chapter write leaves no orphaned chapters file`() = runBlocking {
        manager.restore()
        val chapters = listOf(Chapter(0, 30_000, "Intro"), Chapter(30_000, 90_000, "The answer"))
        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        manager.beforeChapterWrite = {
            writeEntered.countDown()
            releaseWrite.await(10, TimeUnit.SECONDS)
        }

        try {
            manager.startDownload(request(subtitles = null, chapters = chapters))

            val id = withTimeout(5_000) { manager.downloads.first { it.isNotEmpty() }.single().id }
            assertTrue("chapter write reached guard", writeEntered.await(5, TimeUnit.SECONDS))

            manager.deleteTask(id)
            releaseWrite.countDown()
            withTimeout(5_000) { manager.drainBackgroundWork(settleMillis = 4_000) }

            assertTrue(store.loadChapters(id).isEmpty())
            assertTrue(subtitleDir.listFiles().orEmpty().none { it.name.startsWith("$id.") })
        } finally {
            releaseWrite.countDown()
        }
    }

    @Test
    fun `deleting a resumed download while its subtitle fetch is still in flight cancels fetch and leaves no file`() = runBlocking {
        manager.restore()
        val (requestArrived, releaseResponse) = gatedSubtitleServer()

        try {
            manager.startDownload(request(SubtitleSource("en", server.url("/timedtext").toString())))

            val id = withTimeout(5_000) { manager.downloads.first { it.isNotEmpty() }.single().id }
            assertTrue("subtitle request arrived", requestArrived.await(5, TimeUnit.SECONDS))

            manager.pauseDownload(id)
            withTimeout(5_000) {
                manager.downloads.first { list -> list.firstOrNull { it.id == id }?.state == DownloadState.PAUSED }
            }
            manager.resumeDownload(id)
            withTimeout(5_000) {
                manager.downloads.first { list -> list.firstOrNull { it.id == id }?.state == DownloadState.DOWNLOADING }
            }

            manager.deleteTask(id)
            withTimeout(5_000) { manager.drainBackgroundWork(settleMillis = 4_000) }
            releaseResponse.countDown()

            assertFalse(store.has(id))
            assertTrue(subtitleDir.listFiles().orEmpty().none { it.name.startsWith("$id.") })
        } finally {
            releaseResponse.countDown()
        }
    }

    @Test
    fun `deleting a retried download after failure while its subtitle fetch is still in flight cancels fetch and leaves no file`() = runBlocking {
        manager.restore()
        val (requestArrived, releaseResponse) = gatedSubtitleServer()
        var attempts = 0
        downloader.onStart = { _, _, onComplete ->
            attempts++
            if (attempts == 1) {
                onComplete(Result.failure(IOException("transient error")))
            }
        }

        try {
            manager.startDownload(request(SubtitleSource("en", server.url("/timedtext").toString())))

            val id = withTimeout(5_000) {
                manager.downloads.first { list -> list.firstOrNull()?.state == DownloadState.FAILED }.single().id
            }
            assertTrue("subtitle request arrived", requestArrived.await(5, TimeUnit.SECONDS))

            // Try again (resumeDownload on a FAILED task).
            manager.resumeDownload(id)
            withTimeout(5_000) {
                manager.downloads.first { list -> list.firstOrNull { it.id == id }?.state == DownloadState.DOWNLOADING }
            }

            manager.deleteTask(id)
            withTimeout(5_000) { manager.drainBackgroundWork(settleMillis = 4_000) }
            releaseResponse.countDown()

            assertFalse(store.has(id))
            assertTrue(subtitleDir.listFiles().orEmpty().none { it.name.startsWith("$id.") })
        } finally {
            releaseResponse.countDown()
        }
    }

    @Test
    fun `fast direct download restored after a restart keeps site subtitles and resumes translation instead of staying failed`() = runBlocking {
        manager.restore()
        val (requestArrived, releaseResponse) = gatedSubtitleServer()
        val awaitEntered = CountDownLatch(1)
        val firstTranslationStarted = CompletableDeferred<Long>()
        val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val firstCoordinator = SubtitlePipelineCoordinator(
            scope = firstScope,
            downloads = manager.downloads,
            speechStates = { MutableStateFlow(emptyMap()) },
            translationStates = { MutableStateFlow(emptyMap()) },
            loadSubtitles = store::load,
            awaitSubtitles = { id ->
                awaitEntered.countDown()
                manager.awaitSubtitles(id)
            },
            startSpeech = { _, _, _ -> },
            stopSpeech = {},
            startTranslation = { id, _, _ -> firstTranslationStarted.complete(id) },
            stopTranslation = {},
            updatePipeline = manager::updateSubtitlePipeline,
            defaultEngine = { Engine.OnPhone(SpeechModel.NANO) },
            durationMs = { 10_000L },
        )
        firstCoordinator.start()

        downloader.onStart = { _, saveFile, onComplete ->
            saveFile.parentFile?.mkdirs()
            saveFile.writeBytes(byteArrayOf(1, 2, 3))
            onComplete(Result.success(saveFile))
            assertTrue("coordinator entered awaitSubtitles", awaitEntered.await(5, TimeUnit.SECONDS))
        }

        val restartedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val restartedManager = DownloadManager(context, db.downloadDao(), StartsOnly(), subtitles = store)
        try {
            manager.startDownload(
                request(
                    subtitles = SubtitleSource("en", server.url("/timedtext").toString()),
                    subtitlePipeline = SubtitlePipeline.requested(makeSubtitles = false, targetLanguage = "es"),
                ),
            )
            assertTrue("subtitle request arrived", requestArrived.await(5, TimeUnit.SECONDS))
            releaseResponse.countDown()

            val id = withTimeout(5_000) { firstTranslationStarted.await() }
            withTimeout(5_000) {
                manager.downloads.first { list ->
                    list.firstOrNull { it.id == id }?.subtitlePipeline?.stage == SubtitlePipelineStage.TRANSLATING
                }
            }
            manager.drainBackgroundWork()
            firstScope.cancel()

            // Simulate app restart with a fresh DownloadManager and SubtitlePipelineCoordinator over the same Room DB + SubtitleStore.
            restartedManager.restore()
            val restoredTask = restartedManager.downloads.value.single { it.id == id }
            assertEquals(SubtitlePipelineStage.TRANSLATING, restoredTask.subtitlePipeline?.stage)

            val restartedTranslation = CompletableDeferred<Pair<Long, String>>()
            val restartedCoordinator = SubtitlePipelineCoordinator(
                scope = restartedScope,
                downloads = restartedManager.downloads,
                speechStates = { MutableStateFlow(emptyMap()) },
                translationStates = { MutableStateFlow(emptyMap()) },
                loadSubtitles = store::load,
                awaitSubtitles = restartedManager::awaitSubtitles,
                startSpeech = { _, _, _ -> },
                stopSpeech = {},
                startTranslation = { taskId, _, to -> restartedTranslation.complete(taskId to to) },
                stopTranslation = {},
                updatePipeline = restartedManager::updateSubtitlePipeline,
                defaultEngine = { Engine.OnPhone(SpeechModel.NANO) },
                durationMs = { 10_000L },
            )
            restartedCoordinator.start()

            val (resumedId, resumedLang) = withTimeout(5_000) { restartedTranslation.await() }
            assertEquals(id, resumedId)
            assertEquals("es", resumedLang)
            assertEquals(listOf("Hello."), store.load(id)?.lines?.map { it.text })
        } finally {
            releaseResponse.countDown()
            firstScope.cancel()
            restartedScope.cancel()
            restartedManager.drainBackgroundWork()
        }
    }
}

/** A downloader that only notes which downloads reached it, and optionally completes or fails via [onStart]. */
private class StartsOnly : MediaDownloader {
    val starts = mutableListOf<Long>()
    var onStart: ((Long, File, (Result<File>) -> Unit) -> Unit)? = null

    override fun start(
        taskId: Long,
        url: String,
        saveFile: File,
        userAgent: String?,
        cookies: String?,
        referer: String?,
        fromBytes: Long,
        onMeta: ((String?) -> Unit)?,
        onProgress: (Long, Long?) -> Unit,
        onComplete: (Result<File>) -> Unit,
    ) {
        synchronized(starts) { starts += taskId }
        onStart?.invoke(taskId, saveFile, onComplete)
    }

    override fun cancel(taskId: Long) = Unit
}
