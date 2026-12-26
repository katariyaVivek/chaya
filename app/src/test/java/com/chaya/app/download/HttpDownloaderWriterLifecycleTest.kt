package com.chaya.app.download

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Deterministic tests for [HttpDownloader] writer lifecycle synchronization:
 * - [HttpDownloader.cancel] returns immediately without blocking callers.
 * - [HttpDownloader.awaitIdle] waits until active sequential and multi-piece writers close files and exit.
 * - [HttpDownloader.start] awaits retiring transfers for the same taskId or canonical saveFile path before
 *   reading [PieceLog] or opening the file.
 * - [HttpDownloader.awaitIdle] respects its bounded timeout when a worker is stuck.
 */
class HttpDownloaderWriterLifecycleTest {

    private lateinit var server: MockWebServer
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        server = MockWebServer()
        tempDir = Files.createTempDirectory("chaya-writer-lifecycle").toFile()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        tempDir.deleteRecursively()
    }

    /**
     * OkHttp interceptor that pauses a response body stream right after the first chunk is read
     * (after [HttpDownloader] has opened its output file) until [release] counts down.
     */
    private fun gatedReadClient(
        shouldGate: () -> Boolean,
        enteredGate: CountDownLatch,
        release: CountDownLatch,
    ): OkHttpClient {
        val interceptor = Interceptor { chain ->
            val response = chain.proceed(chain.request())
            val body = response.body ?: return@Interceptor response
            if (!shouldGate()) return@Interceptor response
            val wrapped = object : ResponseBody() {
                override fun contentType() = body.contentType()
                override fun contentLength() = body.contentLength()
                override fun source() = object : ForwardingSource(body.source()) {
                    private var reads = 0
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        reads++
                        if (reads == 2) {
                            enteredGate.countDown()
                            release.await(10, TimeUnit.SECONDS)
                        }
                        return super.read(sink, byteCount)
                    }
                }.buffer()
            }
            response.newBuilder().body(wrapped).build()
        }
        return OkHttpClient.Builder()
            .addNetworkInterceptor(interceptor)
            .build()
    }

    private fun rangeDispatcher(data: ByteArray, onRequest: (String?) -> Unit = {}): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                onRequest(range)
                if (range == null) {
                    return MockResponse().setResponseCode(200).setBody(Buffer().write(data))
                }
                val match = Regex("""bytes=(\d+)-(\d*)""").find(range)
                    ?: return MockResponse().setResponseCode(400)
                val from = match.groupValues[1].toInt()
                val to = match.groupValues[2].toIntOrNull()?.coerceAtMost(data.size - 1) ?: (data.size - 1)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $from-$to/${data.size}")
                    .setBody(Buffer().write(data.copyOfRange(from, to + 1)))
            }
        }

    @Test
    fun `cancel is non-blocking while awaitIdle waits until sequential writer closes file`() {
        val data = ByteArray(128 * 1024) { (it * 31 % 251).toByte() }
        server.dispatcher = rangeDispatcher(data)
        server.start()

        val enteredGate = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gateFirst = AtomicBoolean(true)
        val downloader = HttpDownloader(
            client = gatedReadClient({ gateFirst.getAndSet(false) }, enteredGate, release),
            chunkBytesFor = { null },
        )
        val file = File(tempDir, "clip.mp4")

        downloader.start(
            taskId = 1L,
            url = server.url("/clip.mp4").toString(),
            saveFile = file,
            userAgent = "chaya-test",
            cookies = null,
            onProgress = { _, _ -> },
            onComplete = {},
        )
        assertTrue("writer did not enter gated read", enteredGate.await(10, TimeUnit.SECONDS))

        // cancel() must return immediately even while the writer is blocked in read().
        downloader.cancel(1L)

        // awaitIdle() must block until the writer exits.
        val idleReturned = CountDownLatch(1)
        val waiter = Thread {
            downloader.awaitIdle(1L)
            idleReturned.countDown()
        }.apply { start() }

        assertFalse("awaitIdle returned before blocked writer exited", idleReturned.await(150, TimeUnit.MILLISECONDS))

        release.countDown()
        assertTrue("awaitIdle did not return after writer exited", idleReturned.await(10, TimeUnit.SECONDS))
        waiter.join(5_000)
    }

    @Test
    fun `fast cancel and start on sequential HTTP awaits prior writer with zero duplicated bytes`() {
        val data = ByteArray(192 * 1024) { (it * 17 % 251).toByte() }
        server.dispatcher = rangeDispatcher(data)
        server.start()

        val enteredGate = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gateFirst = AtomicBoolean(true)
        val downloader = HttpDownloader(
            client = gatedReadClient({ gateFirst.getAndSet(false) }, enteredGate, release),
            chunkBytesFor = { null },
        )
        val file = File(tempDir, "sequential.mp4")

        downloader.start(
            taskId = 7L,
            url = server.url("/sequential.mp4").toString(),
            saveFile = file,
            userAgent = "chaya-test",
            cookies = null,
            onProgress = { _, _ -> },
            onComplete = {},
        )
        assertTrue("first writer did not reach second read", enteredGate.await(10, TimeUnit.SECONDS))

        downloader.cancel(7L)

        val resumedDone = CountDownLatch(1)
        val resumedResult = AtomicReference<Result<File>?>()
        val resumedStartEntered = CountDownLatch(1)
        val resumedThread = Thread {
            resumedStartEntered.countDown()
            downloader.awaitIdle(7L)
            downloader.start(
                taskId = 7L,
                url = server.url("/sequential.mp4").toString(),
                saveFile = file,
                userAgent = "chaya-test",
                cookies = null,
                fromBytes = file.length(),
                onProgress = { _, _ -> },
                onComplete = {
                    resumedResult.set(it)
                    resumedDone.countDown()
                },
            )
        }.apply { start() }

        assertTrue(resumedStartEntered.await(5, TimeUnit.SECONDS))
        release.countDown()

        assertTrue("resumed transfer did not finish", resumedDone.await(15, TimeUnit.SECONDS))
        resumedThread.join(5_000)
        assertTrue(resumedResult.get()?.exceptionOrNull()?.toString(), resumedResult.get()?.isSuccess == true)
        assertArrayEquals("resumed file must match source byte-for-byte", data, file.readBytes())
    }

    @Test
    fun `fast cancel and start on multi-piece transfer awaits all helpers without resetting progress`() {
        val piece = 4096L
        val data = ByteArray(40_000) { (it * 13 % 251).toByte() }
        val heldHelpers = CountDownLatch(2)
        val release = CountDownLatch(1)
        val firstRunRequests = AtomicBoolean(true)
        val resumedRanges = mutableListOf<String>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range").orEmpty()
                if (!firstRunRequests.get()) {
                    synchronized(resumedRanges) { resumedRanges += range }
                }
                val match = Regex("""bytes=(\d+)-(\d*)""").find(range)!!
                val from = match.groupValues[1].toInt()
                val to = match.groupValues[2].toIntOrNull()?.coerceAtMost(data.size - 1) ?: (data.size - 1)
                if (firstRunRequests.get() && from >= 2 * piece) {
                    heldHelpers.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $from-$to/${data.size}")
                    .setBody(Buffer().write(data.copyOfRange(from, to + 1)))
            }
        }
        server.start()

        val downloader = HttpDownloader(chunkBytesFor = { piece }, piecesAtOnce = 3)
        val file = File(tempDir, "youtube.mp4.part")

        downloader.start(
            taskId = 11L,
            url = server.url("/videoplayback").toString(),
            saveFile = file,
            userAgent = "chaya-test",
            cookies = null,
            onProgress = { _, _ -> },
            onComplete = {},
        )
        assertTrue("helpers did not enter in-flight requests", heldHelpers.await(10, TimeUnit.SECONDS))

        downloader.cancel(11L)
        firstRunRequests.set(false)

        val resumedDone = CountDownLatch(1)
        val resumedResult = AtomicReference<Result<File>?>()
        val resumeThread = Thread {
            downloader.start(
                taskId = 11L,
                url = server.url("/videoplayback").toString(),
                saveFile = file,
                userAgent = "chaya-test",
                cookies = null,
                fromBytes = PieceLog.bytesOnDisk(file),
                onProgress = { _, _ -> },
                onComplete = {
                    resumedResult.set(it)
                    resumedDone.countDown()
                },
            )
        }.apply { start() }

        release.countDown()
        assertTrue("resumed multi-piece transfer did not finish", resumedDone.await(15, TimeUnit.SECONDS))
        resumeThread.join(5_000)

        assertTrue(resumedResult.get()?.exceptionOrNull()?.toString(), resumedResult.get()?.isSuccess == true)
        assertArrayEquals(data, file.readBytes())
        // Piece 0 was already completed before cancel, so the resumed transfer must not have wiped progress to 0.
        assertFalse(
            "progress was reset; piece 0 was re-fetched after resume: $resumedRanges",
            resumedRanges.any { it.startsWith("bytes=0-") },
        )
        assertFalse(PieceLog.fileFor(file).exists())
    }

    @Test
    fun `start for different taskId targeting same canonical saveFile path awaits prior writer`() {
        val data = ByteArray(128 * 1024) { (it * 19 % 251).toByte() }
        val requestCount = AtomicInteger(0)
        server.dispatcher = rangeDispatcher(data) { requestCount.incrementAndGet() }
        server.start()

        val enteredGate = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gateFirst = AtomicBoolean(true)
        val downloader = HttpDownloader(
            client = gatedReadClient({ gateFirst.getAndSet(false) }, enteredGate, release),
            chunkBytesFor = { null },
        )
        val file = File(tempDir, "shared.mp4")
        val nonCanonical = File(File(tempDir, "."), "shared.mp4")

        downloader.start(
            taskId = 100L,
            url = server.url("/shared.mp4").toString(),
            saveFile = file,
            userAgent = "chaya-test",
            cookies = null,
            onProgress = { _, _ -> },
            onComplete = {},
        )
        assertTrue(enteredGate.await(10, TimeUnit.SECONDS))

        val secondFinished = CountDownLatch(1)
        val secondStartedBeforeRelease = AtomicBoolean(false)
        val secondResult = AtomicReference<Result<File>?>()
        val starter = Thread {
            downloader.start(
                taskId = 200L,
                url = server.url("/shared.mp4").toString(),
                saveFile = nonCanonical,
                userAgent = "chaya-test",
                cookies = null,
                onProgress = { _, _ -> },
                onComplete = {
                    secondResult.set(it)
                    secondFinished.countDown()
                },
            )
            if (release.count > 0) secondStartedBeforeRelease.set(true)
        }.apply { start() }

        assertFalse("second task started before first writer exited", secondFinished.await(150, TimeUnit.MILLISECONDS))
        release.countDown()

        assertTrue(secondFinished.await(10, TimeUnit.SECONDS))
        starter.join(5_000)
        assertFalse("start() returned before retiring writer on same canonical path exited", secondStartedBeforeRelease.get())
        assertTrue(secondResult.get()?.isSuccess == true)
        assertArrayEquals(data, file.readBytes())
    }

    @Test
    fun `awaitIdle respects bounded timeout when a worker is stuck`() {
        val data = ByteArray(128 * 1024) { (it % 251).toByte() }
        server.dispatcher = rangeDispatcher(data)
        server.start()

        val enteredGate = CountDownLatch(1)
        val neverRelease = CountDownLatch(1)
        val downloader = HttpDownloader(
            client = gatedReadClient({ true }, enteredGate, neverRelease),
            chunkBytesFor = { null },
            awaitIdleTimeoutMs = 150L,
        )
        val file = File(tempDir, "stuck.mp4")

        downloader.start(
            taskId = 99L,
            url = server.url("/stuck.mp4").toString(),
            saveFile = file,
            userAgent = "chaya-test",
            cookies = null,
            onProgress = { _, _ -> },
            onComplete = {},
        )
        assertTrue(enteredGate.await(10, TimeUnit.SECONDS))

        val startMs = System.nanoTime()
        downloader.awaitIdle(99L)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startMs)
        assertTrue("awaitIdle should wait near bounded timeout, elapsed=${elapsedMs}ms", elapsedMs < 3_000L)

        // Release gate so OkHttp thread cleans up before tearDown.
        neverRelease.countDown()
    }
}
