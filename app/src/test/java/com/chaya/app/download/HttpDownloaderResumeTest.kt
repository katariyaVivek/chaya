package com.chaya.app.download

import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * What a download does with the bytes it already has when the server answers a resume: "416, the file is whole" counts
 * only when nothing says the file's length is a lie (a file fetched in pieces has its full length before it has its
 * bytes), and the spot check that compares a range the file holds with what a fresh address serves for it.
 */
class HttpDownloaderResumeTest {

    private lateinit var server: MockWebServer
    private lateinit var tempDir: File
    private val requests = Collections.synchronizedList(mutableListOf<String>())

    @Before
    fun setUp() {
        server = MockWebServer()
        tempDir = Files.createTempDirectory("chaya-resume").toFile()
    }

    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    private fun bytes(size: Int, salt: Int = 0) = ByteArray(size) { ((it * 7 + salt) % 251).toByte() }

    /** Serves [body] at every path with ranges, answering 416 as a server does for a range past the end. */
    private fun serve(body: ByteArray) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                requests += range.orEmpty()
                val match = range?.let { Regex("""bytes=(\d+)-(\d*)""").find(it) } ?: return MockResponse().setBody(Buffer().write(body))
                val start = match.groupValues[1].toLong()
                if (start >= body.size) {
                    return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${body.size}")
                }
                val end = minOf(match.groupValues[2].toLongOrNull() ?: (body.size - 1L), body.size - 1L)
                return MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-$end/${body.size}")
                    .setBody(Buffer().write(body, start.toInt(), (end - start + 1).toInt()))
            }
        }
    }

    private fun download(downloader: HttpDownloader, file: File, fromBytes: Long): Result<File> {
        val done = CountDownLatch(1)
        var result: Result<File>? = null
        downloader.start(
            taskId = 1, url = server.url("/file").toString(), saveFile = file, userAgent = null, cookies = null,
            referer = null, fromBytes = fromBytes, onProgress = { _, _ -> },
            onComplete = { result = it; done.countDown() },
        )
        assertTrue("the download never ended", done.await(10, TimeUnit.SECONDS))
        return result!!
    }

    private fun awaitCanceller(
        deleteEntered: CountDownLatch,
        canceller: Thread,
        cancelObserved: AtomicBoolean,
    ) {
        deleteEntered.countDown()
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < until) {
            val state = canceller.state
            if (state == Thread.State.BLOCKED || state == Thread.State.TERMINATED) {
                cancelObserved.set(true)
                return
            }
            Thread.sleep(5)
        }
    }

    private fun awaitDispatcherDrain(client: OkHttpClient) {
        client.dispatcher.executorService.shutdown()
        assertTrue(
            "OkHttp dispatcher tasks did not finish in time",
            client.dispatcher.executorService.awaitTermination(5, TimeUnit.SECONDS),
        )
    }

    // ---- 416 ---- //

    @Test
    fun `a 416 whose total equals the length here is a file that is whole, with no piece log`() {
        val body = bytes(1000)
        serve(body)
        val file = File(tempDir, "whole.bin").also { it.writeBytes(body) }

        val result = download(HttpDownloader(chunkBytesFor = { null }), file, fromBytes = 1000)

        assertTrue(result.exceptionOrNull()?.toString(), result.isSuccess)
        assertArrayEquals(body, file.readBytes())
        assertEquals(listOf("bytes=1000-"), requests)
    }

    @Test
    fun `a 416 whose total is not the length here restarts cleanly from byte 0`() {
        val remote = bytes(900, salt = 3)
        serve(remote)
        val file = File(tempDir, "longer.bin").also { it.writeBytes(bytes(1000)) }

        val result = download(HttpDownloader(chunkBytesFor = { null }), file, fromBytes = 1000)

        assertTrue(result.exceptionOrNull()?.toString(), result.isSuccess)
        assertArrayEquals(remote, file.readBytes())
        assertEquals(listOf("bytes=1000-", ""), requests)
    }

    @Test
    fun `a 416 on first start fails once without restarting, for single file and pieces`() {
        refuseEveryRange(0)

        val plain = File(tempDir, "first-plain.bin")
        val plainResult = download(HttpDownloader(chunkBytesFor = { null }), plain, fromBytes = 0)
        assertTrue(plainResult.isFailure)
        assertTrue(plainResult.exceptionOrNull()?.message.orEmpty().contains("416"))
        assertEquals(listOf(""), requests)

        requests.clear()
        val pieced = File(tempDir, "first-pieced.bin")
        val piecedResult = download(HttpDownloader(chunkBytesFor = { 4096 }, piecesAtOnce = 3), pieced, fromBytes = 0)
        assertTrue(piecedResult.isFailure)
        assertTrue(piecedResult.exceptionOrNull()?.message.orEmpty().contains("416"))
        assertEquals(listOf("bytes=0-4095"), requests)
    }

    @Test
    fun `a 416 without Content-Range restarts once from byte 0 and keeps Cookie and Referer`() {
        val remote = bytes(800, salt = 5)
        val seenCookies = Collections.synchronizedList(mutableListOf<String?>())
        val seenReferers = Collections.synchronizedList(mutableListOf<String?>())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                requests += range.orEmpty()
                seenCookies += request.getHeader("Cookie")
                seenReferers += request.getHeader("Referer")
                return if (range != null) {
                    MockResponse().setResponseCode(416)
                } else {
                    MockResponse().setBody(Buffer().write(remote))
                }
            }
        }
        val file = File(tempDir, "no-cr.bin").also { it.writeBytes(bytes(500)) }
        val done = CountDownLatch(1)
        val result = AtomicReference<Result<File>?>(null)

        HttpDownloader(chunkBytesFor = { null }).start(
            taskId = 1,
            url = server.url("/file").toString(),
            saveFile = file,
            userAgent = "ChayaTest/1.0",
            cookies = "sid=abc",
            referer = "https://example.test/page",
            fromBytes = 500,
            onProgress = { _, _ -> },
            onComplete = { result.set(it); done.countDown() },
        )

        assertTrue("download never ended", done.await(10, TimeUnit.SECONDS))
        assertTrue(result.get()?.exceptionOrNull()?.toString(), result.get()?.isSuccess == true)
        assertArrayEquals(remote, file.readBytes())
        assertEquals(listOf("bytes=500-", ""), requests)
        assertEquals(listOf("sid=abc", "sid=abc"), seenCookies)
        assertEquals(listOf("https://example.test/page", "https://example.test/page"), seenReferers)
    }

    @Test
    fun `a second 416 after restarting from byte 0 fails once and deletes stale partial data`() {
        refuseEveryRange(100)
        val file = File(tempDir, "persistent-416.bin").also { it.writeBytes(bytes(500)) }
        val completions = AtomicInteger(0)
        val done = CountDownLatch(1)
        val result = AtomicReference<Result<File>?>(null)

        HttpDownloader(chunkBytesFor = { null }).start(
            taskId = 1,
            url = server.url("/file").toString(),
            saveFile = file,
            userAgent = null,
            cookies = null,
            referer = null,
            fromBytes = 500,
            onProgress = { _, _ -> },
            onComplete = {
                completions.incrementAndGet()
                result.set(it)
                done.countDown()
            },
        )

        assertTrue("download never ended", done.await(10, TimeUnit.SECONDS))
        assertTrue(result.get()?.isFailure == true)
        assertTrue(result.get()?.exceptionOrNull()?.message.orEmpty().contains("416"))
        assertEquals(1, completions.get())
        assertEquals(listOf("bytes=500-", ""), requests)
        assertFalse("stale partial file must be deleted", file.exists())
    }

    @Test
    fun `a pieced download hitting 416 on a shrunk remote file clears its piece log and restarts from byte 0`() {
        val remote = bytes(3000, salt = 9)
        serve(remote)
        val file = File(tempDir, "shrunk-pieced.bin")
        file.writeBytes(ByteArray(40_000))
        PieceLog.load(file, 4096, 0).apply {
            begin(40_000)
            markDone(0)
        }

        val result = download(HttpDownloader(chunkBytesFor = { 4096 }, piecesAtOnce = 3), file, fromBytes = 40_000)

        assertTrue(result.exceptionOrNull()?.toString(), result.isSuccess)
        assertArrayEquals(remote, file.readBytes())
        assertFalse(PieceLog.fileFor(file).exists())
        assertEquals(listOf("bytes=4096-8191", "bytes=0-4095"), requests)
    }

    @Test
    fun `a pieced download whose file already has its full length still fetches the pieces it lacks`() {
        val body = bytes(40_000)
        serve(body)
        // A pieced download sets the file to its full length before the pieces arrive: here only two are whole.
        val file = File(tempDir, "pieced.bin")
        file.writeBytes(ByteArray(40_000).also { body.copyInto(it, endIndex = 8192) })
        PieceLog.load(file, 4096, 0).apply {
            begin(40_000)
            markDone(0)
            markDone(1)
        }

        val result = download(HttpDownloader(chunkBytesFor = { 4096 }, piecesAtOnce = 3), file, fromBytes = 40_000)

        // The pieces still missing are fetched; the file is whole because they arrived, not because of its length.
        assertTrue(result.exceptionOrNull()?.toString(), result.isSuccess)
        assertArrayEquals(body, file.readBytes())
        assertFalse(PieceLog.fileFor(file).exists())
        assertTrue("a missing piece was asked for", requests.any { it.startsWith("bytes=8192-") })
    }

    @Test
    fun `a 416 with a piece log present fails rather than completing, even for a file the length of the total`() {
        // The server refuses every range, as one does for a file that changed under the record.
        refuseEveryRange(40_000)
        val file = File(tempDir, "pieced.bin")
        file.writeBytes(ByteArray(40_000))
        PieceLog.load(file, 4096, 0).apply {
            begin(40_000)
            markDone(0)
        }

        val result = download(HttpDownloader(chunkBytesFor = { 4096 }, piecesAtOnce = 3), file, fromBytes = 40_000)

        assertTrue("two bytes of a pieced file that is mostly zeros are not a finished download", result.isFailure)
        assertFalse("stale partial file must be deleted on 416 restart", file.exists())
        assertFalse("stale piece log must be deleted on 416 restart", PieceLog.fileFor(file).exists())
        assertEquals(listOf("bytes=4096-8191", "bytes=0-4095"), requests)
    }

    // ---- the spot check ---- //

    private fun check(downloader: HttpDownloader, file: File) =
        downloader.holdsSameBytes(server.url("/fresh").toString(), file, "ua", null, null)

    @Test
    fun `the spot check passes when the fresh address serves the same bytes for the range held`() {
        val body = bytes(5000)
        serve(body)
        val file = File(tempDir, "p.bin").also { it.writeBytes(body.copyOf(3000)) }

        assertTrue(check(HttpDownloader(chunkBytesFor = { null }), file))
        assertEquals(listOf("bytes=0-2999"), requests)
    }

    @Test
    fun `the spot check asks only for the last 64 KiB of what is held`() {
        val body = bytes(200_000)
        serve(body)
        val file = File(tempDir, "p.bin").also { it.writeBytes(body.copyOf(150_000)) }

        assertTrue(check(HttpDownloader(chunkBytesFor = { null }), file))
        assertEquals(listOf("bytes=${150_000 - 64 * 1024}-149999"), requests)
    }

    @Test
    fun `the spot check fails on one differing byte`() {
        val body = bytes(5000)
        serve(body.copyOf().also { it[2999] = (it[2999] + 1).toByte() })
        val file = File(tempDir, "p.bin").also { it.writeBytes(body.copyOf(3000)) }

        assertFalse(check(HttpDownloader(chunkBytesFor = { null }), file))
    }

    @Test
    fun `the spot check fails when the server answers anything but 206 for that range`() {
        val body = bytes(5000)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody(Buffer().write(body))
        }
        val file = File(tempDir, "p.bin").also { it.writeBytes(body.copyOf(3000)) }

        assertFalse(check(HttpDownloader(chunkBytesFor = { null }), file))
    }

    @Test
    fun `the spot check of a pieced file reads inside its last whole piece, never the gaps`() {
        val body = bytes(40_000)
        serve(body)
        val file = File(tempDir, "p.bin")
        // Pieces 0 and 1 are really there; the rest of the file is zeros that no piece log vouches for.
        java.io.RandomAccessFile(file, "rw").use {
            it.setLength(40_000)
            it.seek(0)
            it.write(body, 0, 8192)
        }
        PieceLog.load(file, 4096, 0).apply {
            begin(40_000)
            markDone(0)
            markDone(1)
        }

        assertTrue(check(HttpDownloader(chunkBytesFor = { 4096 }, piecesAtOnce = 3), file))
        assertEquals("back across the whole pieces that run on", listOf("bytes=0-8191"), requests)
    }

    // ---- the same 416, with and without a piece log ---- //

    private fun refuseEveryRange(total: Long) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request.getHeader("Range").orEmpty()
                return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */$total")
            }
        }
    }

    @Test
    fun `the same 416 completes a file with no piece log and fails one that has a piece log`() {
        refuseEveryRange(1000)
        val pieced = HttpDownloader(chunkBytesFor = { 4096 }, piecesAtOnce = 3)

        val plain = File(tempDir, "plain.bin").also { it.writeBytes(ByteArray(1000)) }
        assertTrue("no record: the length says whole", download(pieced, plain, fromBytes = 1000).isSuccess)

        val withLog = File(tempDir, "logged.bin").also { it.writeBytes(ByteArray(1000)) }
        PieceLog.load(withLog, 4096, 0).apply {
            begin(1000)
            markDone(0)
        }
        assertTrue("a record: the length proves nothing", download(pieced, withLog, fromBytes = 1000).isFailure)
    }

    @Test
    fun `an unreadable piece log makes the file start over instead of looking like a plain whole file`() {
        val body = bytes(40_000)
        serve(body)
        val file = File(tempDir, "p.bin").also { it.writeBytes(ByteArray(40_000)) } // full length, no bytes vouched for
        PieceLog.fileFor(file).writeText("garbage that is not a record")

        val result = download(HttpDownloader(chunkBytesFor = { 4096 }, piecesAtOnce = 3), file, fromBytes = 40_000)

        assertTrue(result.exceptionOrNull()?.toString(), result.isSuccess)
        assertArrayEquals("every piece was fetched, none trusted", body, file.readBytes())
    }

    @Test
    fun `a 206 that starts somewhere other than where the file stopped is not appended`() {
        val body = bytes(1000)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                requests += range.orEmpty()
                if (range == null) return MockResponse().setBody(Buffer().write(body))
                // Answers from the start whatever was asked.
                return MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-999/1000").setBody(Buffer().write(body))
            }
        }
        val file = File(tempDir, "p.bin").also { it.writeBytes(body.copyOf(400)) }

        val result = download(HttpDownloader(chunkBytesFor = { null }), file, fromBytes = 400)

        assertTrue(result.exceptionOrNull()?.toString(), result.isSuccess)
        assertArrayEquals(body, file.readBytes())
        assertEquals(listOf("bytes=400-", ""), requests)
    }

    @Test
    fun `cancel during the restarted request of a mismatched 206 stops it silently`() {
        val body = bytes(1000)
        val retryArrived = CountDownLatch(1)
        val releaseRetry = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                requests += range.orEmpty()
                if (range == null) {
                    retryArrived.countDown()
                    releaseRetry.await(5, TimeUnit.SECONDS)
                    return MockResponse().setBody(Buffer().write(body))
                }
                return MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-999/1000")
                    .setBody(Buffer().write(body))
            }
        }
        val file = File(tempDir, "p.bin").also { it.writeBytes(body.copyOf(400)) }
        val downloader = HttpDownloader(chunkBytesFor = { null })
        val completed = CountDownLatch(1)
        val result = AtomicReference<Result<File>?>(null)

        downloader.start(
            taskId = 1L,
            url = server.url("/file").toString(),
            saveFile = file,
            userAgent = null,
            cookies = null,
            referer = null,
            fromBytes = 400,
            onProgress = { _, _ -> },
            onComplete = {
                result.set(it)
                completed.countDown()
            },
        )

        assertTrue("restarted request never reached server", retryArrived.await(5, TimeUnit.SECONDS))
        downloader.cancel(1L)
        releaseRetry.countDown()

        assertFalse("onComplete must not fire after cancelling restarted 206", completed.await(1, TimeUnit.SECONDS))
        assertEquals(null, result.get())
        assertEquals(listOf("bytes=400-", ""), requests)
    }

    @Test
    fun `cancel racing a mismatched 206 restart does not resurrect the transfer`() {
        val body = bytes(1000)
        val retryRequests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                requests += range.orEmpty()
                if (range == null) {
                    retryRequests.incrementAndGet()
                    return MockResponse().setBody(Buffer().write(body))
                }
                return MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-999/1000")
                    .setBody(Buffer().write(body))
            }
        }

        val deleteEntered = CountDownLatch(1)
        lateinit var downloader: HttpDownloader
        val canceller = Thread { downloader.cancel(2L) }
        val file = object : File(tempDir, "p.bin") {
            override fun delete(): Boolean {
                deleteEntered.countDown()
                // Until the cancel has been asked for: it then waits for this restart to let go of the transfer, or is done
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (canceller.state != Thread.State.BLOCKED && canceller.state != Thread.State.TERMINATED && System.nanoTime() < until) {
                    Thread.sleep(5)
                }
                return super.delete()
            }
        }
        file.writeBytes(body.copyOf(400))

        // Counted as they start: one that starts and is cancelled on its way may or may not reach the server
        val started = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .eventListener(object : EventListener() {
                override fun callStart(call: Call) {
                    started.incrementAndGet()
                }
            })
            .build()
        downloader = HttpDownloader(client, chunkBytesFor = { null })
        val completed = CountDownLatch(1)
        val progressAfterCancel = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)

        downloader.start(
            taskId = 2L,
            url = server.url("/file").toString(),
            saveFile = file,
            userAgent = null,
            cookies = null,
            referer = null,
            fromBytes = 400,
            onProgress = { _, _ -> if (cancelled.get()) progressAfterCancel.set(true) },
            onComplete = { completed.countDown() },
        )

        assertTrue("mismatched 206 never reached delete", deleteEntered.await(5, TimeUnit.SECONDS))
        cancelled.set(true)
        canceller.start()
        canceller.join(TimeUnit.SECONDS.toMillis(5))

        assertFalse("cancelled 206 restart must not resurrect and complete", completed.await(1, TimeUnit.SECONDS))
        assertFalse("onProgress must not fire after cancel", progressAfterCancel.get())
        assertEquals("the restart must not start its request after cancel", 1, started.get())
        assertEquals("no retry request should reach the server after cancel", 0, retryRequests.get())
    }

    @Test
    fun `pause and rapid resume racing a mismatched 206 restart preserves the resumed transfer and file`() {
        val body = bytes(1000)
        val requestCount = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                requests += range.orEmpty()
                return when (requestCount.incrementAndGet()) {
                    1 -> MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-999/1000")
                        .setBody(Buffer().write(body))
                    else -> {
                        if (range == "bytes=400-") {
                            MockResponse().setResponseCode(206)
                                .setHeader("Content-Range", "bytes 400-999/1000")
                                .setBody(Buffer().write(body, 400, 600))
                        } else {
                            MockResponse().setBody(Buffer().write(body))
                        }
                    }
                }
            }
        }

        val deleteEntered = CountDownLatch(1)
        val cancelObserved = AtomicBoolean(false)
        lateinit var downloader: HttpDownloader
        val canceller = Thread { downloader.cancel(3L) }
        val firstFile = object : File(tempDir, "p.bin") {
            override fun delete(): Boolean {
                // Hold the delete window open until cancel races the mismatched 206 restart.
                awaitCanceller(deleteEntered, canceller, cancelObserved)
                return super.delete()
            }
        }
        firstFile.writeBytes(body.copyOf(400))

        val client = OkHttpClient.Builder().build()
        downloader = HttpDownloader(client, chunkBytesFor = { null })
        val oldCompleted = AtomicBoolean(false)
        val resumedCompleted = CountDownLatch(1)
        val resumedResult = AtomicReference<Result<File>?>(null)

        downloader.start(
            taskId = 3L,
            url = server.url("/file").toString(),
            saveFile = firstFile,
            userAgent = null,
            cookies = null,
            referer = null,
            fromBytes = 400,
            onProgress = { _, _ -> },
            onComplete = { oldCompleted.set(true) },
        )

        assertTrue("first transfer never reached mismatched 206 delete", deleteEntered.await(5, TimeUnit.SECONDS))
        // Pause cancels transfer 1 (must wait for any in-progress delete), then rapid resume starts transfer 2.
        canceller.start()
        canceller.join(TimeUnit.SECONDS.toMillis(5))
        assertFalse("canceller thread did not finish in time", canceller.isAlive)
        assertTrue("delete() must observe canceller before deadline", cancelObserved.get())
        val resumedFile = File(tempDir, "p.bin").also { it.writeBytes(body.copyOf(400)) }
        downloader.start(
            taskId = 3L,
            url = server.url("/file").toString(),
            saveFile = resumedFile,
            userAgent = null,
            cookies = null,
            referer = null,
            fromBytes = 400,
            onProgress = { _, _ -> },
            onComplete = {
                resumedResult.set(it)
                resumedCompleted.countDown()
            },
        )

        assertTrue("resumed transfer must complete", resumedCompleted.await(5, TimeUnit.SECONDS))
        assertTrue(resumedResult.get()?.exceptionOrNull()?.toString(), resumedResult.get()?.isSuccess == true)
        assertArrayEquals(body, resumedFile.readBytes())
        awaitDispatcherDrain(client)
        assertFalse("old transfer callback must never fire", oldCompleted.get())
    }

    @Test
    fun `a second mismatched 206 after restarting from zero fails once`() {
        val body = bytes(1000)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request.getHeader("Range").orEmpty()
                return MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 100-999/1000")
                    .setBody(Buffer().write(body, 100, 900))
            }
        }
        val file = File(tempDir, "p.bin").also { it.writeBytes(body.copyOf(400)) }
        val completions = AtomicInteger(0)
        val done = CountDownLatch(1)
        val result = AtomicReference<Result<File>?>(null)

        HttpDownloader(chunkBytesFor = { null }).start(
            taskId = 4L,
            url = server.url("/file").toString(),
            saveFile = file,
            userAgent = null,
            cookies = null,
            referer = null,
            fromBytes = 400,
            onProgress = { _, _ -> },
            onComplete = {
                completions.incrementAndGet()
                result.set(it)
                done.countDown()
            },
        )

        assertTrue("download never ended", done.await(5, TimeUnit.SECONDS))
        assertTrue("second mismatched 206 must fail", result.get()?.isFailure == true)
        assertEquals(1, completions.get())
        assertEquals(listOf("bytes=400-", ""), requests)
    }

    @Test
    fun `cancel during 416 whole-file completion suppresses onComplete`() {
        val body = bytes(1000)
        serve(body)
        val file = File(tempDir, "whole.bin").also { it.writeBytes(body) }
        val client = OkHttpClient.Builder().build()
        val downloader = HttpDownloader(client, chunkBytesFor = { null })
        val progressCalled = CountDownLatch(1)
        val completed = AtomicBoolean(false)

        downloader.start(
            taskId = 5L,
            url = server.url("/file").toString(),
            saveFile = file,
            userAgent = null,
            cookies = null,
            referer = null,
            fromBytes = 1000,
            onProgress = { _, _ ->
                downloader.cancel(5L)
                progressCalled.countDown()
            },
            onComplete = { completed.set(true) },
        )

        assertTrue("onProgress never ran", progressCalled.await(5, TimeUnit.SECONDS))
        awaitDispatcherDrain(client)
        assertFalse("onComplete must not fire after cancel in 416 path", completed.get())
    }

    @Test
    fun `cancel during the restarted request of a non-whole 416 stops it silently`() {
        val body = bytes(900)
        val retryArrived = CountDownLatch(1)
        val releaseRetry = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                requests += range.orEmpty()
                if (range == null) {
                    retryArrived.countDown()
                    releaseRetry.await(5, TimeUnit.SECONDS)
                    return MockResponse().setBody(Buffer().write(body))
                }
                return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */900")
            }
        }
        val file = File(tempDir, "p416.bin").also { it.writeBytes(bytes(1000)) }
        val downloader = HttpDownloader(chunkBytesFor = { null })
        val completed = CountDownLatch(1)
        val result = AtomicReference<Result<File>?>(null)

        downloader.start(
            taskId = 6L,
            url = server.url("/file").toString(),
            saveFile = file,
            userAgent = null,
            cookies = null,
            referer = null,
            fromBytes = 1000,
            onProgress = { _, _ -> },
            onComplete = {
                result.set(it)
                completed.countDown()
            },
        )

        assertTrue("restarted request never reached server", retryArrived.await(5, TimeUnit.SECONDS))
        downloader.cancel(6L)
        releaseRetry.countDown()

        assertFalse("onComplete must not fire after cancelling restarted 416", completed.await(1, TimeUnit.SECONDS))
        assertEquals(null, result.get())
        assertEquals(listOf("bytes=1000-", ""), requests)
    }

    @Test
    fun `cancel racing a non-whole 416 restart does not resurrect the transfer`() {
        val body = bytes(900)
        val retryRequests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                requests += range.orEmpty()
                if (range == null) {
                    retryRequests.incrementAndGet()
                    return MockResponse().setBody(Buffer().write(body))
                }
                return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */900")
            }
        }

        val deleteEntered = CountDownLatch(1)
        lateinit var downloader: HttpDownloader
        val canceller = Thread { downloader.cancel(7L) }
        val file = object : File(tempDir, "p416-race.bin") {
            override fun delete(): Boolean {
                deleteEntered.countDown()
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (canceller.state != Thread.State.BLOCKED && canceller.state != Thread.State.TERMINATED && System.nanoTime() < until) {
                    Thread.sleep(5)
                }
                return super.delete()
            }
        }
        file.writeBytes(bytes(1000))

        val started = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .eventListener(object : EventListener() {
                override fun callStart(call: Call) {
                    started.incrementAndGet()
                }
            })
            .build()
        downloader = HttpDownloader(client, chunkBytesFor = { null })
        val completed = CountDownLatch(1)
        val progressAfterCancel = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)

        downloader.start(
            taskId = 7L,
            url = server.url("/file").toString(),
            saveFile = file,
            userAgent = null,
            cookies = null,
            referer = null,
            fromBytes = 1000,
            onProgress = { _, _ -> if (cancelled.get()) progressAfterCancel.set(true) },
            onComplete = { completed.countDown() },
        )

        assertTrue("non-whole 416 never reached delete", deleteEntered.await(5, TimeUnit.SECONDS))
        cancelled.set(true)
        canceller.start()
        canceller.join(TimeUnit.SECONDS.toMillis(5))

        assertFalse("cancelled 416 restart must not resurrect and complete", completed.await(1, TimeUnit.SECONDS))
        assertFalse("onProgress must not fire after cancel", progressAfterCancel.get())
        assertEquals("the restart must not start its request after cancel", 1, started.get())
        assertEquals("no retry request should reach the server after cancel", 0, retryRequests.get())
    }

    @Test
    fun `pause and rapid resume racing a non-whole 416 restart preserves the resumed transfer and file`() {
        val body = bytes(1000)
        val requestCount = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                requests += range.orEmpty()
                return when (requestCount.incrementAndGet()) {
                    1 -> MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */900")
                    else -> {
                        if (range == "bytes=400-") {
                            MockResponse().setResponseCode(206)
                                .setHeader("Content-Range", "bytes 400-999/1000")
                                .setBody(Buffer().write(body, 400, 600))
                        } else {
                            MockResponse().setBody(Buffer().write(body))
                        }
                    }
                }
            }
        }

        val deleteEntered = CountDownLatch(1)
        val cancelObserved = AtomicBoolean(false)
        lateinit var downloader: HttpDownloader
        val canceller = Thread { downloader.cancel(8L) }
        val firstFile = object : File(tempDir, "p416-rapid.bin") {
            override fun delete(): Boolean {
                awaitCanceller(deleteEntered, canceller, cancelObserved)
                return super.delete()
            }
        }
        firstFile.writeBytes(bytes(1000))

        val client = OkHttpClient.Builder().build()
        downloader = HttpDownloader(client, chunkBytesFor = { null })
        val oldCompleted = AtomicBoolean(false)
        val resumedCompleted = CountDownLatch(1)
        val resumedResult = AtomicReference<Result<File>?>(null)

        downloader.start(
            taskId = 8L,
            url = server.url("/file").toString(),
            saveFile = firstFile,
            userAgent = null,
            cookies = null,
            referer = null,
            fromBytes = 1000,
            onProgress = { _, _ -> },
            onComplete = { oldCompleted.set(true) },
        )

        assertTrue("first transfer never reached 416 delete", deleteEntered.await(5, TimeUnit.SECONDS))
        canceller.start()
        canceller.join(TimeUnit.SECONDS.toMillis(5))
        assertFalse("canceller thread did not finish in time", canceller.isAlive)
        assertTrue("delete() must observe canceller before deadline", cancelObserved.get())
        val resumedFile = File(tempDir, "p416-rapid.bin").also { it.writeBytes(body.copyOf(400)) }
        downloader.start(
            taskId = 8L,
            url = server.url("/file").toString(),
            saveFile = resumedFile,
            userAgent = null,
            cookies = null,
            referer = null,
            fromBytes = 400,
            onProgress = { _, _ -> },
            onComplete = {
                resumedResult.set(it)
                resumedCompleted.countDown()
            },
        )

        assertTrue("resumed transfer must complete", resumedCompleted.await(5, TimeUnit.SECONDS))
        assertTrue(resumedResult.get()?.exceptionOrNull()?.toString(), resumedResult.get()?.isSuccess == true)
        assertArrayEquals(body, resumedFile.readBytes())
        awaitDispatcherDrain(client)
        assertFalse("old transfer callback must never fire", oldCompleted.get())
    }

    // ---- what the spot check accepts ---- //

    private fun answerWith(contentRange: String, body: ByteArray) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request.getHeader("Range").orEmpty()
                return MockResponse().setResponseCode(206).setHeader("Content-Range", contentRange).setBody(Buffer().write(body))
            }
        }
    }

    @Test
    fun `the spot check needs the answer's range to be exactly the range asked for`() {
        val body = bytes(5000)
        val file = File(tempDir, "p.bin").also { it.writeBytes(body.copyOf(3000)) }
        val downloader = HttpDownloader(chunkBytesFor = { null })

        answerWith("bytes 0-2999/5000", body.copyOf(3000))
        assertTrue(downloader.holdsSameBytes(server.url("/f").toString(), file, null, null, null, expectedTotal = 5000))
        answerWith("bytes 0-2999/5000", body.copyOf(3000))
        assertFalse("another total than the file is known to have", downloader.holdsSameBytes(server.url("/f").toString(), file, null, null, null, expectedTotal = 6000))
        answerWith("bytes 0-3999/5000", body.copyOf(3000))
        assertFalse("a range that ends elsewhere", downloader.holdsSameBytes(server.url("/f").toString(), file, null, null, null))
        answerWith("bytes 0-2999/5000", body.copyOf(4000))
        assertFalse("more bytes than the range", downloader.holdsSameBytes(server.url("/f").toString(), file, null, null, null))
        answerWith("bytes 0-2999/5000", body.copyOf(2000))
        assertFalse("fewer bytes than the range", downloader.holdsSameBytes(server.url("/f").toString(), file, null, null, null))
    }

    @Test
    fun `the spot check of a pieced file stays inside its highest whole piece, even when the piece before it is a gap`() {
        val body = bytes(40_000)
        serve(body)
        val file = File(tempDir, "p.bin")
        file.writeBytes(ByteArray(40_000).also { body.copyInto(it, 8192, 8192, 12288) }) // only piece 2 is real
        PieceLog.load(file, 4096, 0).apply {
            begin(40_000)
            markDone(2)
        }

        assertTrue(check(HttpDownloader(chunkBytesFor = { 4096 }, piecesAtOnce = 3), file))
        assertEquals(listOf("bytes=8192-12287"), requests)
    }

    @Test
    fun `the spot check does not trust a file whose piece log is unreadable, even when its bytes read the same`() {
        val body = bytes(40_000)
        serve(body)
        val file = File(tempDir, "p.bin").also { it.writeBytes(body) } // every byte right, but nothing vouches for them
        PieceLog.fileFor(file).writeText("garbage that is not a record")

        assertFalse(check(HttpDownloader(chunkBytesFor = { 4096 }, piecesAtOnce = 3), file))
        assertTrue("the record is left for the transfer to act on", PieceLog.fileFor(file).exists())
    }

    @Test
    fun `the spot check reaches back across whole pieces when the last one is short`() {
        val body = bytes(40_000)
        serve(body)
        val file = File(tempDir, "p.bin")
        // Pieces 8 and 9 (the last is 3136 bytes) are real; piece 7 is a gap.
        file.writeBytes(ByteArray(40_000).also { body.copyInto(it, 32_768, 32_768, 40_000) })
        PieceLog.load(file, 4096, 0).apply {
            begin(40_000)
            markDone(8)
            markDone(9)
        }

        assertTrue(check(HttpDownloader(chunkBytesFor = { 4096 }, piecesAtOnce = 3), file))
        assertEquals(listOf("bytes=32768-39999"), requests)
    }

    // ---- bounded 206 resume continuation ---- //

    @Test
    fun `a resumed download served in bounded 206 windows fetches the rest with the same headers`() {
        val body = bytes(10_000, salt = 11)
        val seenUserAgents = Collections.synchronizedList(mutableListOf<String?>())
        val seenCookies = Collections.synchronizedList(mutableListOf<String?>())
        val seenReferers = Collections.synchronizedList(mutableListOf<String?>())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                requests += range.orEmpty()
                seenUserAgents += request.getHeader("User-Agent")
                seenCookies += request.getHeader("Cookie")
                seenReferers += request.getHeader("Referer")
                val match = range?.let { Regex("""bytes=(\d+)-(\d*)""").find(it) }
                    ?: return MockResponse().setBody(Buffer().write(body))
                val start = match.groupValues[1].toInt()
                val end = minOf(start + 3000 - 1, body.size - 1)
                return MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-$end/${body.size}")
                    .setBody(Buffer().write(body, start, end - start + 1))
            }
        }
        val file = File(tempDir, "bounded.bin").also { it.writeBytes(body.copyOf(2000)) }
        val done = CountDownLatch(1)
        val result = AtomicReference<Result<File>?>(null)

        HttpDownloader(chunkBytesFor = { null }).start(
            taskId = 10L,
            url = server.url("/file").toString(),
            saveFile = file,
            userAgent = "ChayaTest/1.0",
            cookies = "sid=abc",
            referer = "https://example.test/page",
            fromBytes = 2000,
            onProgress = { _, _ -> },
            onComplete = { result.set(it); done.countDown() },
        )

        assertTrue("download never ended", done.await(10, TimeUnit.SECONDS))
        assertTrue(result.get()?.exceptionOrNull()?.toString(), result.get()?.isSuccess == true)
        assertArrayEquals(body, file.readBytes())
        assertEquals(listOf("bytes=2000-", "bytes=5000-", "bytes=8000-"), requests)
        assertEquals(listOf("ChayaTest/1.0", "ChayaTest/1.0", "ChayaTest/1.0"), seenUserAgents)
        assertEquals(listOf("sid=abc", "sid=abc", "sid=abc"), seenCookies)
        assertEquals(
            listOf("https://example.test/page", "https://example.test/page", "https://example.test/page"),
            seenReferers,
        )
    }

    @Test
    fun `a continuation 206 with a wrong Content-Range start fails without corrupting saved bytes`() {
        val body = bytes(10_000, salt = 13)
        val badChunk = bytes(3000, salt = 99)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                requests += range.orEmpty()
                return when (range) {
                    "bytes=2000-" -> MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes 2000-4999/${body.size}")
                        .setBody(Buffer().write(body, 2000, 3000))
                    else -> MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes 4000-6999/${body.size}")
                        .setBody(Buffer().write(badChunk))
                }
            }
        }
        val file = File(tempDir, "bad-start.bin").also { it.writeBytes(body.copyOf(2000)) }

        val result = download(HttpDownloader(chunkBytesFor = { null }), file, fromBytes = 2000)

        assertTrue("wrong continuation start must fail", result.isFailure)
        assertEquals(listOf("bytes=2000-", "bytes=5000-"), requests)
        assertArrayEquals(body.copyOf(5000), file.readBytes())
    }

    @Test
    fun `a continuation 206 with a changed total fails without corrupting saved bytes`() {
        val body = bytes(10_000, salt = 17)
        val badChunk = bytes(3000, salt = 77)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                requests += range.orEmpty()
                return when (range) {
                    "bytes=2000-" -> MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes 2000-4999/${body.size}")
                        .setBody(Buffer().write(body, 2000, 3000))
                    else -> MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes 5000-7999/${body.size + 2000}")
                        .setBody(Buffer().write(badChunk))
                }
            }
        }
        val file = File(tempDir, "bad-total.bin").also { it.writeBytes(body.copyOf(2000)) }

        val result = download(HttpDownloader(chunkBytesFor = { null }), file, fromBytes = 2000)

        assertTrue("changed continuation total must fail", result.isFailure)
        assertEquals(listOf("bytes=2000-", "bytes=5000-"), requests)
        assertArrayEquals(body.copyOf(5000), file.readBytes())
    }

    @Test
    fun `a continuation 206 with an empty body fails instead of looping forever`() {
        val body = bytes(10_000, salt = 19)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                requests += range.orEmpty()
                return when (range) {
                    "bytes=2000-" -> MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes 2000-4999/${body.size}")
                        .setBody(Buffer().write(body, 2000, 3000))
                    else -> MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes 5000-7999/${body.size}")
                        .setBody(Buffer())
                }
            }
        }
        val file = File(tempDir, "empty-continuation.bin").also { it.writeBytes(body.copyOf(2000)) }

        val result = download(HttpDownloader(chunkBytesFor = { null }), file, fromBytes = 2000)

        assertTrue("empty continuation body must fail", result.isFailure)
        assertEquals(listOf("bytes=2000-", "bytes=5000-"), requests)
        assertArrayEquals(body.copyOf(5000), file.readBytes())
    }

    @Test
    fun `cancelling between bounded 206 continuation pieces stops silently`() {
        val body = bytes(10_000, salt = 23)
        val secondPieceArrived = CountDownLatch(1)
        val releaseSecondPiece = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                requests += range.orEmpty()
                return when (range) {
                    "bytes=2000-" -> MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes 2000-4999/${body.size}")
                        .setBody(Buffer().write(body, 2000, 3000))
                    else -> {
                        secondPieceArrived.countDown()
                        releaseSecondPiece.await(5, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(206)
                            .setHeader("Content-Range", "bytes 5000-7999/${body.size}")
                            .setBody(Buffer().write(body, 5000, 3000))
                    }
                }
            }
        }
        val file = File(tempDir, "cancel-continuation.bin").also { it.writeBytes(body.copyOf(2000)) }
        val client = OkHttpClient.Builder().build()
        val downloader = HttpDownloader(client, chunkBytesFor = { null })
        val completed = AtomicBoolean(false)

        downloader.start(
            taskId = 11L,
            url = server.url("/file").toString(),
            saveFile = file,
            userAgent = null,
            cookies = null,
            referer = null,
            fromBytes = 2000,
            onProgress = { _, _ -> },
            onComplete = { completed.set(true) },
        )

        assertTrue("second piece was never asked for", secondPieceArrived.await(5, TimeUnit.SECONDS))
        downloader.cancel(11L)
        releaseSecondPiece.countDown()
        awaitDispatcherDrain(client)

        assertFalse("onComplete must not fire after cancel between pieces", completed.get())
        assertEquals(listOf("bytes=2000-", "bytes=5000-"), requests)
        assertArrayEquals(body.copyOf(5000), file.readBytes())
    }

    @Test
    fun `a 206 resume with an unknown total completes at the end of the body`() {
        val body = bytes(5000, salt = 29)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request.getHeader("Range").orEmpty()
                return MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 2000-4999/*")
                    .setBody(Buffer().write(body, 2000, 3000))
            }
        }
        val file = File(tempDir, "unknown-total.bin").also { it.writeBytes(body.copyOf(2000)) }

        val result = download(HttpDownloader(chunkBytesFor = { null }), file, fromBytes = 2000)

        assertTrue(result.exceptionOrNull()?.toString(), result.isSuccess)
        assertArrayEquals(body, file.readBytes())
        assertEquals(listOf("bytes=2000-"), requests)
    }

    @Test
    fun `a complete 200 answer without Content-Length or with gzip encoding still completes`() {
        val body = bytes(4096, salt = 31)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request.getHeader("Range").orEmpty()
                return when (request.path) {
                    "/chunked" -> MockResponse().setResponseCode(200)
                        .setChunkedBody(Buffer().write(body), 1024)
                    else -> MockResponse().setResponseCode(200)
                        .setHeader("Content-Encoding", "gzip")
                        .setBody(Buffer().write(body))
                }
            }
        }
        val chunkedFile = File(tempDir, "chunked-200.bin")
        val chunkedDone = CountDownLatch(1)
        val chunkedResult = AtomicReference<Result<File>?>(null)
        HttpDownloader(chunkBytesFor = { null }).start(
            taskId = 12L,
            url = server.url("/chunked").toString(),
            saveFile = chunkedFile,
            userAgent = null,
            cookies = null,
            referer = null,
            fromBytes = 0,
            onProgress = { _, _ -> },
            onComplete = { chunkedResult.set(it); chunkedDone.countDown() },
        )
        assertTrue("chunked 200 never ended", chunkedDone.await(10, TimeUnit.SECONDS))
        assertTrue(chunkedResult.get()?.exceptionOrNull()?.toString(), chunkedResult.get()?.isSuccess == true)
        assertArrayEquals(body, chunkedFile.readBytes())

        val gzipFile = File(tempDir, "gzip-200.bin")
        val gzipResult = download(HttpDownloader(chunkBytesFor = { null }), gzipFile, fromBytes = 0)
        assertTrue(gzipResult.exceptionOrNull()?.toString(), gzipResult.isSuccess)
        assertArrayEquals(body, gzipFile.readBytes())
    }
}
