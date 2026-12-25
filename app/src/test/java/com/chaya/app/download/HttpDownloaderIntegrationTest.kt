package com.chaya.app.download

import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Proves [HttpDownloader] against a real embedded HTTP server instead of a
 * mocked OkHttp layer: byte-exact transfer, Range resume semantics, the
 * server-ignores-Range fallback, Content-Disposition timing, HTTP error
 * surfacing and the documented silent-cancel contract. These are the
 * contracts [DownloadManager] and Phase 0.4/3.1 hardening build on.
 */
class HttpDownloaderIntegrationTest {

    private lateinit var server: MockWebServer
    private lateinit var downloader: HttpDownloader
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        downloader = HttpDownloader()
        tempDir = Files.createTempDirectory("chaya-dl-test").toFile()
    }

    @After
    fun tearDown() {
        downloader.cancelAll()
        server.shutdown()
        tempDir.deleteRecursively()
    }

    /** Deterministic pseudo-random payload; byte i is always the same value. */
    private fun fixtureBytes(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }

    private fun saveFile(name: String) = File(tempDir, name)

    /** Centralizes default session headers so each contract test only overrides what it exercises. */
    private fun startDownload(
        saveFile: File,
        fromBytes: Long = 0,
        url: String = server.url("/media").toString(),
        referer: String? = "https://videosite.example/watch",
        onMeta: ((String?) -> Unit)? = null,
        onProgress: (Long, Long?) -> Unit = { _, _ -> },
        taskId: Long = 1L,
        onComplete: (Result<File>) -> Unit,
    ) {
        downloader.start(
            taskId = taskId,
            url = url,
            saveFile = saveFile,
            userAgent = "chaya-test/1.0",
            cookies = "session=abc",
            referer = referer,
            fromBytes = fromBytes,
            onMeta = onMeta,
            onProgress = onProgress,
            onComplete = onComplete,
        )
    }

    private fun awaitCompletion(latch: CountDownLatch, fromBytes: Long = 0): Result<File> {
        val holder = arrayOfNulls<Result<File>>(1)
        startDownload(saveFile("out.bin"), fromBytes = fromBytes, onComplete = {
            holder[0] = it
            latch.countDown()
        })
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        return holder[0]!!
    }

    @Test
    fun `full download matches server bytes exactly`() {
        val payload = fixtureBytes(8192)
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))

        val result = awaitCompletion(CountDownLatch(1))

        assertTrue("expected success, got $result", result.isSuccess)
        assertEquals(payload.toList(), result.getOrThrow().readBytes().toList())
    }

    @Test
    fun `a web page sent where the file should be is not saved as the file`() {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html; charset=utf-8")
            .setBody("\n<!DOCTYPE html><html><body>This link was already used</body></html>"))
        val result = awaitCompletion(CountDownLatch(1))
        assertTrue("got $result", result.exceptionOrNull() is WebPageInsteadException)
        assertEquals(DownloadError.WebPageInstead, DownloadError.from(result.exceptionOrNull()!!))
        assertFalse(saveFile("out.bin").exists())
    }

    @Test
    fun `a web page sent when a download is resumed leaves what was saved as it is`() {
        val file = saveFile("out.bin")
        val saved = fixtureBytes(3000)
        file.writeBytes(saved)
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html")
            .setBody("<!DOCTYPE html><html><body>Sign in to go on</body></html>"))
        val result = awaitCompletion(CountDownLatch(1), fromBytes = 3000)
        assertTrue("got $result", result.exceptionOrNull() is WebPageInsteadException)
        assertEquals("bytes=3000-", server.takeRequest().getHeader("Range"))
        assertEquals(saved.toList(), file.readBytes().toList())
    }

    @Test
    fun `a connection lost while the start of the answer is looked at is told, not waited on for ever`() {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("x".repeat(400))
            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        val result = awaitCompletion(CountDownLatch(1))
        assertTrue("got $result", result.exceptionOrNull() is IOException)
    }

    @Test
    fun `a file its server calls a web page is still saved, and so is a web page asked for`() {
        val payload = fixtureBytes(2048)
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody(Buffer().write(payload)))
        assertEquals(payload.toList(), awaitCompletion(CountDownLatch(1)).getOrThrow().readBytes().toList())

        val page = "<!doctype html><title>Kept</title>"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html")
            .setHeader("Content-Disposition", "attachment; filename=\"receipt.html\"").setBody(page))
        assertEquals(page, awaitCompletion(CountDownLatch(1)).getOrThrow().readText())
    }

    @Test
    fun `resume sends correct Range header and reassembles file without gaps`() {
        val payload = fixtureBytes(8192)
        val partial = 3000L

        // Simulate the state left by an interrupted first attempt: the
        // partial file holds the first `partial` bytes on disk.
        val file = saveFile("out.bin")
        file.writeBytes(payload.copyOfRange(0, partial.toInt()))

        val remaining = payload.copyOfRange(partial.toInt(), payload.size)
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes $partial-${payload.size - 1}/${payload.size}")
                .setBody(Buffer().write(remaining))
        )

        val latch = CountDownLatch(1)
        val holder = arrayOfNulls<Result<File>>(1)
        startDownload(file, fromBytes = partial, onComplete = {
            holder[0] = it
            latch.countDown()
        })
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        val result = holder[0]!!

        assertTrue("expected success, got $result", result.isSuccess)
        val recorded = server.takeRequest()
        assertEquals("bytes=$partial-", recorded.getHeader("Range"))
        assertEquals(
            "resumed file must be byte-for-byte complete",
            payload.toList(),
            file.readBytes().toList(),
        )
    }

    @Test
    fun `server ignoring Range returns 200 and downloader restarts from zero`() {
        val payload = fixtureBytes(4096)
        val file = saveFile("out.bin")
        // Stale partial content that would corrupt the file if appended to.
        file.writeBytes(fixtureBytes(1000))

        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))

        val latch = CountDownLatch(1)
        val holder = arrayOfNulls<Result<File>>(1)
        startDownload(file, fromBytes = 1000, onComplete = {
            holder[0] = it
            latch.countDown()
        })
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        val result = holder[0]!!

        assertTrue("expected success, got $result", result.isSuccess)
        assertEquals(
            "200 despite Range must truncate and rewrite, not append",
            payload.toList(),
            file.readBytes().toList(),
        )
    }

    @Test
    fun `content-disposition name reaches onMeta before any bytes are written`() {
        val payload = fixtureBytes(2048)
        server.enqueue(
            MockResponse()
                .setHeader("Content-Disposition", "attachment; filename=\"real-name.mp4\"")
                .setBody(Buffer().write(payload))
        )

        val events = mutableListOf<String>()
        val metaNames = mutableListOf<String?>()
        val latch = CountDownLatch(1)
        val holder = arrayOfNulls<Result<File>>(1)
        startDownload(
            saveFile("out.bin"),
            onMeta = {
                metaNames.add(it)
                events.add("meta")
            },
            onProgress = { _, _ -> events.add("bytes") },
            onComplete = {
                holder[0] = it
                latch.countDown()
            },
        )
        assertTrue(latch.await(10, TimeUnit.SECONDS))

        assertTrue(holder[0]!!.isSuccess)
        assertEquals("real-name.mp4", metaNames.first())
        assertEquals("onMeta must fire before any bytes are written", "meta", events.first())
    }

    @Test
    fun `http error status surfaces as failure with status code in message`() {
        for (code in intArrayOf(403, 404, 500)) {
            server.enqueue(MockResponse().setResponseCode(code))

            val result = awaitCompletion(CountDownLatch(1))

            assertTrue("HTTP $code must fail, got $result", result.isFailure)
            val message = result.exceptionOrNull()?.message
            assertNotNull("failure must carry a message", message)
            assertTrue(
                "message should contain the status code, was: $message",
                message!!.contains(code.toString()),
            )
        }
    }

    @Test
    fun `empty response body completes with an empty file`() {
        // A 200 with zero bytes is a valid (if odd) download: success with a
        // 0-byte file, not an error.
        server.enqueue(MockResponse().setResponseCode(200))

        val result = awaitCompletion(CountDownLatch(1))

        assertTrue(result.isSuccess)
        assertEquals(0L, result.getOrThrow().length())
    }

    @Test
    fun `silent cancel never invokes callbacks and preserves partial file`() {
        // Large body throttled to ~10KB/s guarantees the transfer is still
        // streaming while the test cancels.
        val payload = fixtureBytes(1024 * 1024)
        server.enqueue(
            MockResponse()
                .setBody(Buffer().write(payload))
                .throttleBody(1024, 100, TimeUnit.MILLISECONDS)
        )

        val file = saveFile("out.bin")
        val completion = CountDownLatch(1)
        val completed = arrayOfNulls<Result<File>>(1)
        startDownload(
            file,
            onProgress = { _, _ -> },
            onComplete = {
                completed[0] = it
                completion.countDown()
            },
        )

        // Wait until real bytes are on disk, then cancel mid-transfer.
        val deadline = System.currentTimeMillis() + 10_000
        while ((file.length() == 0L) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertTrue("transfer never wrote any bytes; cannot test mid-stream cancel", file.length() > 0)
        // OkHttp may already hold buffered bytes it flushes before the cancel
        // lands, so preserve the exact prefix seen at cancel time rather than
        // asserting on the raw size.
        val prefix = file.readBytes()
        downloader.cancel(taskId = 1L)

        assertFalse(
            "onComplete must never fire after cancel",
            completion.await(2, TimeUnit.SECONDS),
        )
        assertNull(completed[0])
        assertTrue("partial file must be deleted", file.exists())
        assertTrue(
            "cancel must stop well before the full ${payload.size}-byte body",
            file.length() < payload.size.toLong(),
        )
        assertEquals(
            "bytes written before cancel must be preserved, not truncated or duplicated",
            prefix.toList(),
            file.readBytes().copyOfRange(0, prefix.size).toList(),
        )
        assertTrue("file must not exceed the body size", file.length() <= payload.size.toLong())
    }

    @Test
    fun `connection dropped mid-body fails instead of reporting success`() {
        val payload = fixtureBytes(64 * 1024)
        server.enqueue(
            MockResponse()
                .setBody(Buffer().write(payload))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        )

        val result = awaitCompletion(CountDownLatch(1))

        assertTrue("truncated transfer must not succeed, got $result", result.isFailure)
    }

    @Test
    fun `cancel while response is delayed never invokes callbacks`() {
        val payload = fixtureBytes(4096)
        // Long body delay makes the cancel deterministically win the race —
        // without it, a fast response could legitimately complete first.
        server.enqueue(
            MockResponse()
                .setBody(Buffer().write(payload))
                .setBodyDelay(2, TimeUnit.SECONDS)
        )

        val completion = CountDownLatch(1)
        val completed = arrayOfNulls<Result<File>>(1)
        startDownload(saveFile("out.bin"), onComplete = {
            completed[0] = it
            completion.countDown()
        })
        downloader.cancel(taskId = 1L)

        assertFalse(
            "onComplete must never fire after cancel",
            completion.await(3, TimeUnit.SECONDS),
        )
        assertNull(completed[0])
    }

    @Test
    fun `cancel after the headers arrived still stops the transfer`() {
        val payload = fixtureBytes(4096)
        // Headers go out at once; the body waits, so the cancel lands between the two.
        server.enqueue(
            MockResponse()
                .setBody(Buffer().write(payload))
                .setBodyDelay(1, TimeUnit.SECONDS)
        )

        val headersIn = CountDownLatch(1)
        val completion = CountDownLatch(1)
        val completed = arrayOfNulls<Result<File>>(1)
        startDownload(
            saveFile("out.bin"),
            onMeta = { headersIn.countDown() },
            onComplete = {
                completed[0] = it
                completion.countDown()
            },
        )
        assertTrue("the response headers never arrived", headersIn.await(5, TimeUnit.SECONDS))
        downloader.cancel(taskId = 1L)

        assertFalse(
            "onComplete must never fire after cancel",
            completion.await(3, TimeUnit.SECONDS),
        )
        assertNull(completed[0])
    }

    @Test
    fun `response body reads are consumed as raw bytes without auto-decompression surprises`() {
        // Accept-Encoding: identity forbids gzip so byte counts line up with
        // what the server actually sent.
        val payload = fixtureBytes(4096)
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))

        val result = awaitCompletion(CountDownLatch(1))

        assertTrue(result.isSuccess)
        assertEquals(
            payload.toList(),
            result.getOrThrow().readBytes().toList(),
        )
    }

    @Test
    fun `identity accept-encoding is sent so servers do not gzip the body`() {
        val payload = fixtureBytes(1024)
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))

        awaitCompletion(CountDownLatch(1))

        val recorded = server.takeRequest()
        assertEquals("identity", recorded.getHeader("Accept-Encoding"))
    }

    @Test
    fun `auth headers from the original request reach the server`() {
        val payload = fixtureBytes(1024)
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))

        awaitCompletion(CountDownLatch(1))

        val recorded = server.takeRequest()
        assertEquals("chaya-test/1.0", recorded.getHeader("User-Agent"))
        assertEquals("session=abc", recorded.getHeader("Cookie"))
        assertEquals("https://videosite.example/watch", recorded.getHeader("Referer"))
    }

    @Test
    fun `blank referer is omitted while other headers still sent`() {
        val payload = fixtureBytes(1024)
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))

        val latch = CountDownLatch(1)
        startDownload(saveFile("out.bin"), referer = "  ", onComplete = { latch.countDown() })
        // Referer is blank → no header; the transfer itself still completes.
        assertTrue(latch.await(10, TimeUnit.SECONDS))

        val recorded = server.takeRequest()
        assertNull(recorded.getHeader("Referer"))
        assertEquals("session=abc", recorded.getHeader("Cookie"))
    }

    @Test
    fun `resumed transfer reports totals from content-range`() {
        val payload = fixtureBytes(8192)
        val partial = 3000L
        val file = saveFile("out.bin")
        file.writeBytes(payload.copyOfRange(0, partial.toInt()))

        val remaining = payload.copyOfRange(partial.toInt(), payload.size)
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes $partial-${payload.size - 1}/${payload.size}")
                .setBody(Buffer().write(remaining))
        )

        val totals = mutableListOf<Long?>()
        val latch = CountDownLatch(1)
        startDownload(
            file,
            fromBytes = partial,
            onProgress = { downloaded, total ->
                if (total != null) totals.add(total)
            },
            onComplete = { latch.countDown() },
        )
        assertTrue(latch.await(10, TimeUnit.SECONDS))

        assertEquals("total must come from Content-Range, not body length", listOf(payload.size.toLong()), totals)
    }

    /** Cross-host redirects must strip Cookie while preserving non-sensitive download headers and Range. */
    @Test
    fun `resumed download across cross-host redirect strips Cookie while preserving Range and User-Agent`() {
        val payload = fixtureBytes(8192)
        val partial = 3000L
        val file = saveFile("out.bin")
        file.writeBytes(payload.copyOfRange(0, partial.toInt()))

        val finalServer = MockWebServer()
        finalServer.start()
        try {
            val remaining = payload.copyOfRange(partial.toInt(), payload.size)
            finalServer.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $partial-${payload.size - 1}/${payload.size}")
                    .setBody(Buffer().write(remaining))
            )
            // Deliberately different host from the primary server so the
            // redirect is genuinely cross-host (localhost vs 127.0.0.1).
            val finalUrl = finalServer.url("/final-media").toString()
                .replace("localhost", "127.0.0.1")
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", finalUrl)
            )

            val latch = CountDownLatch(1)
            val holder = arrayOfNulls<Result<File>>(1)
            startDownload(
                file,
                fromBytes = partial,
                url = server.url("/redirect-media").toString(),
                onComplete = {
                    holder[0] = it
                    latch.countDown()
                },
            )
            assertTrue(latch.await(10, TimeUnit.SECONDS))
            val result = holder[0]!!

            assertTrue("expected success across redirect, got $result", result.isSuccess)
            assertEquals(
                "redirected resume must reassemble byte-for-byte",
                payload.toList(),
                file.readBytes().toList(),
            )
            val initialRequest = server.takeRequest()
            assertEquals("session=abc", initialRequest.getHeader("Cookie"))
            val finalRequest = finalServer.takeRequest()
            assertNull("Cookie must be stripped on cross-origin redirect", finalRequest.getHeader("Cookie"))
            assertEquals("chaya-test/1.0", finalRequest.getHeader("User-Agent"))
            assertEquals("bytes=$partial-", finalRequest.getHeader("Range"))
            assertEquals("identity", finalRequest.getHeader("Accept-Encoding"))
        } finally {
            finalServer.shutdown()
        }
    }

    @Test
    fun `same-origin HTTPS redirect preserves Cookie and completes download`() {
        val payload = fixtureBytes(4096)
        val httpsServer = MockWebServer().apply {
            useHttps(LocalHttpsTestHelper.serverSocketFactory, false)
            start()
        }
        val tlsDownloader = HttpDownloader(client = LocalHttpsTestHelper.clientBuilder().build())
        try {
            httpsServer.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "/same-origin-target")
            )
            httpsServer.enqueue(MockResponse().setBody(Buffer().write(payload)))

            val file = saveFile("same-origin.bin")
            val latch = CountDownLatch(1)
            val holder = arrayOfNulls<Result<File>>(1)
            tlsDownloader.start(
                taskId = 10L,
                url = httpsServer.url("/start").toString(),
                saveFile = file,
                userAgent = "chaya-test/1.0",
                cookies = "session=secret",
                referer = null,
                onProgress = { _, _ -> },
                onComplete = {
                    holder[0] = it
                    latch.countDown()
                },
            )
            assertTrue(latch.await(10, TimeUnit.SECONDS))
            assertTrue("expected success, got ${holder[0]}", holder[0]!!.isSuccess)
            assertEquals(payload.toList(), file.readBytes().toList())

            httpsServer.takeRequest()
            val targetRequest = httpsServer.takeRequest()
            assertEquals("session=secret", targetRequest.getHeader("Cookie"))
            assertEquals("chaya-test/1.0", targetRequest.getHeader("User-Agent"))
        } finally {
            tlsDownloader.cancelAll()
            httpsServer.shutdown()
        }
    }

    @Test
    fun `HTTPS-to-HTTP downgrade redirect strips Cookie and completes download`() {
        val payload = fixtureBytes(4096)
        val httpsServer = MockWebServer().apply {
            useHttps(LocalHttpsTestHelper.serverSocketFactory, false)
            start()
        }
        val tlsDownloader = HttpDownloader(client = LocalHttpsTestHelper.clientBuilder().build())
        try {
            val cleartextUrl = server.url("/downgraded-media").toString()
            httpsServer.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", cleartextUrl)
            )
            server.enqueue(MockResponse().setBody(Buffer().write(payload)))

            val file = saveFile("downgrade.bin")
            val latch = CountDownLatch(1)
            val holder = arrayOfNulls<Result<File>>(1)
            tlsDownloader.start(
                taskId = 11L,
                url = httpsServer.url("/secure-start").toString(),
                saveFile = file,
                userAgent = "chaya-test/1.0",
                cookies = "session=secret",
                referer = null,
                onProgress = { _, _ -> },
                onComplete = {
                    holder[0] = it
                    latch.countDown()
                },
            )
            assertTrue(latch.await(10, TimeUnit.SECONDS))
            assertTrue("expected success, got ${holder[0]}", holder[0]!!.isSuccess)
            assertEquals(payload.toList(), file.readBytes().toList())

            assertEquals("session=secret", httpsServer.takeRequest().getHeader("Cookie"))
            val cleartextRequest = server.takeRequest()
            assertNull("Cookie must never travel over HTTP downgrade", cleartextRequest.getHeader("Cookie"))
            assertEquals("chaya-test/1.0", cleartextRequest.getHeader("User-Agent"))
        } finally {
            tlsDownloader.cancelAll()
            httpsServer.shutdown()
        }
    }

    @Test
    fun `redirect loop exceeding hop limit fails cleanly`() {
        for (i in 1..12) {
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "/loop-$i")
            )
        }

        val result = awaitCompletion(CountDownLatch(1))

        assertTrue("redirect loop must fail, got $result", result.isFailure)
        assertTrue(
            "expected redirect limit message, got ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message.orEmpty().contains("Too many redirects"),
        )
    }

    @Test
    fun `non-HTTP redirect scheme fails cleanly`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .setHeader("Location", "file:///etc/passwd")
        )

        val result = awaitCompletion(CountDownLatch(1))

        assertTrue("non-HTTP redirect must fail, got $result", result.isFailure)
    }

    @Test
    fun `holdsSameBytes preserves Cookie on same-origin HTTPS redirect and strips on cross-host and downgrade`() {
        val payload = fixtureBytes(4096)
        val file = saveFile("partial.bin").apply { writeBytes(payload.copyOf(2000)) }
        val httpsServer = MockWebServer().apply {
            useHttps(LocalHttpsTestHelper.serverSocketFactory, false)
            start()
        }
        val otherServer = MockWebServer().apply { start() }
        val tlsDownloader = HttpDownloader(
            client = LocalHttpsTestHelper.clientBuilder().build(),
            chunkBytesFor = { null },
        )
        try {
            // 1. Same-origin HTTPS redirect -> Cookie preserved
            httpsServer.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/same"))
            httpsServer.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-1999/${payload.size}")
                    .setBody(Buffer().write(payload, 0, 2000))
            )
            assertTrue(
                tlsDownloader.holdsSameBytes(httpsServer.url("/check").toString(), file, "ua", "session=secret", null)
            )
            httpsServer.takeRequest()
            assertEquals("session=secret", httpsServer.takeRequest().getHeader("Cookie"))

            // 2. Cross-host redirect (localhost -> 127.0.0.1) -> Cookie stripped
            val crossHostUrl = otherServer.url("/other").toString().replace("localhost", "127.0.0.1")
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", crossHostUrl))
            otherServer.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-1999/${payload.size}")
                    .setBody(Buffer().write(payload, 0, 2000))
            )
            assertTrue(
                tlsDownloader.holdsSameBytes(server.url("/check").toString(), file, "ua", "session=secret", null)
            )
            server.takeRequest()
            assertNull(otherServer.takeRequest().getHeader("Cookie"))

            // 3. HTTPS-to-HTTP downgrade -> Cookie stripped
            httpsServer.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/plain").toString()))
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-1999/${payload.size}")
                    .setBody(Buffer().write(payload, 0, 2000))
            )
            assertTrue(
                tlsDownloader.holdsSameBytes(httpsServer.url("/downgrade").toString(), file, "ua", "session=secret", null)
            )
            httpsServer.takeRequest()
            assertNull(server.takeRequest().getHeader("Cookie"))
        } finally {
            tlsDownloader.cancelAll()
            httpsServer.shutdown()
            otherServer.shutdown()
        }
    }

    @Test
    fun `sequential and parallel piece downloads strip Cookie on cross-origin redirect for every piece`() {
        val payload = fixtureBytes(10_000)
        val cdnServer = MockWebServer().apply { start() }
        val cdnCookies = java.util.Collections.synchronizedList(mutableListOf<String?>())
        cdnServer.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                cdnCookies += request.getHeader("Cookie")
                val range = request.getHeader("Range") ?: return MockResponse().setBody(Buffer().write(payload))
                val match = Regex("""bytes=(\d+)-(\d*)""").find(range)!!
                val from = match.groupValues[1].toInt()
                val to = match.groupValues[2].toIntOrNull()?.coerceAtMost(payload.size - 1) ?: (payload.size - 1)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $from-$to/${payload.size}")
                    .setBody(Buffer().write(payload, from, to - from + 1))
            }
        }
        val cdnUrl = cdnServer.url("/cdn-media").toString().replace("localhost", "127.0.0.1")
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                MockResponse().setResponseCode(302).setHeader("Location", cdnUrl)
        }

        try {
            // Sequential chunks (piecesAtOnce = 1)
            val seqFile = saveFile("seq.bin")
            val seqLatch = CountDownLatch(1)
            val seqResult = arrayOfNulls<Result<File>>(1)
            HttpDownloader(chunkBytesFor = { 4096L }, piecesAtOnce = 1).start(
                taskId = 20L,
                url = server.url("/video").toString(),
                saveFile = seqFile,
                userAgent = "chaya-test/1.0",
                cookies = "session=secret",
                referer = null,
                onProgress = { _, _ -> },
                onComplete = { seqResult[0] = it; seqLatch.countDown() },
            )
            assertTrue(seqLatch.await(10, TimeUnit.SECONDS))
            assertTrue("sequential pieces failed: ${seqResult[0]}", seqResult[0]!!.isSuccess)
            assertEquals(payload.toList(), seqFile.readBytes().toList())
            assertEquals(3, cdnCookies.size)
            assertTrue("every sequential piece must strip Cookie", cdnCookies.all { it == null })

            // Parallel pieces (piecesAtOnce = 3)
            cdnCookies.clear()
            val parFile = saveFile("par.bin")
            val parLatch = CountDownLatch(1)
            val parResult = arrayOfNulls<Result<File>>(1)
            HttpDownloader(chunkBytesFor = { 4096L }, piecesAtOnce = 3).start(
                taskId = 21L,
                url = server.url("/video").toString(),
                saveFile = parFile,
                userAgent = "chaya-test/1.0",
                cookies = "session=secret",
                referer = null,
                onProgress = { _, _ -> },
                onComplete = { parResult[0] = it; parLatch.countDown() },
            )
            assertTrue(parLatch.await(10, TimeUnit.SECONDS))
            assertTrue("parallel pieces failed: ${parResult[0]}", parResult[0]!!.isSuccess)
            assertEquals(payload.toList(), parFile.readBytes().toList())
            assertEquals(3, cdnCookies.size)
            assertTrue("every parallel piece must strip Cookie", cdnCookies.all { it == null })
        } finally {
            cdnServer.shutdown()
        }
    }

    @Test
    fun `successful 206 resume path where server ignores nothing still writes only the remainder`() {
        val payload = fixtureBytes(8192)
        val partial = 4096L
        val file = saveFile("out.bin")
        file.writeBytes(payload.copyOfRange(0, partial.toInt()))

        val remaining = payload.copyOfRange(partial.toInt(), payload.size)
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes $partial-${payload.size - 1}/${payload.size}")
                .setBody(Buffer().write(remaining))
        )

        val latch = CountDownLatch(1)
        startDownload(file, fromBytes = partial, onComplete = { latch.countDown() })
        assertTrue(latch.await(10, TimeUnit.SECONDS))

        assertEquals(
            "206 must append the remainder exactly once",
            payload.toList(),
            file.readBytes().toList(),
        )
    }

    /** Wraps every response body source so tests can cancel deterministically right after [source.read] returns. */
    private fun downloaderWithReadHook(
        chunkBytesFor: (String) -> Long? = { null },
        piecesAtOnce: Int = 1,
        onRead: (bytesRead: Long) -> Unit,
    ): HttpDownloader {
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(SafeRedirectInterceptor())
            .addInterceptor(
                Interceptor { chain ->
                    val response = chain.proceed(chain.request())
                    val body = response.body ?: return@Interceptor response
                    val wrapped = object : ResponseBody() {
                        override fun contentType(): MediaType? = body.contentType()
                        override fun contentLength(): Long = body.contentLength()
                        override fun source(): BufferedSource = object : ForwardingSource(body.source()) {
                            override fun read(sink: Buffer, byteCount: Long): Long {
                                val read = super.read(sink, byteCount)
                                onRead(read)
                                return read
                            }
                        }.buffer()
                    }
                    response.newBuilder().body(wrapped).build()
                }
            )
            .build()
        return HttpDownloader(client = client, chunkBytesFor = chunkBytesFor, piecesAtOnce = piecesAtOnce)
    }

    private fun serveRanges(payload: ByteArray) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range") ?: return MockResponse().setBody(Buffer().write(payload))
                val match = Regex("""bytes=(\d+)-(\d*)""").find(range)!!
                val from = match.groupValues[1].toInt()
                val to = match.groupValues[2].toIntOrNull()?.coerceAtMost(payload.size - 1) ?: (payload.size - 1)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $from-$to/${payload.size}")
                    .setBody(Buffer().write(payload, from, to - from + 1))
            }
        }
    }

    @Test
    fun `cancel right after source read returns bytes writes nothing and skips callbacks for first start`() {
        val payload = fixtureBytes(8192)
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))

        val cancelled = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val progressCalls = AtomicInteger(0)
        lateinit var hooked: HttpDownloader
        hooked = downloaderWithReadHook { read ->
            if (read > 0 && cancelled.count > 0) {
                hooked.cancel(100L)
                cancelled.countDown()
            }
        }

        val file = saveFile("post-read-first.bin")
        hooked.start(
            taskId = 100L,
            url = server.url("/media").toString(),
            saveFile = file,
            userAgent = "chaya-test/1.0",
            cookies = null,
            fromBytes = 0L,
            onProgress = { _, _ -> progressCalls.incrementAndGet() },
            onComplete = { completed.countDown() },
        )

        assertTrue("source.read never returned bytes", cancelled.await(5, TimeUnit.SECONDS))
        assertFalse("onComplete must not fire after cancel", completed.await(500, TimeUnit.MILLISECONDS))
        assertEquals("post-cancel buffered bytes must not be written", 0L, file.length())
        assertEquals("onProgress must not fire after cancel", 0, progressCalls.get())
    }

    @Test
    fun `cancel right after source read returns bytes writes nothing and skips callbacks for resumed transfer`() {
        val payload = fixtureBytes(8192)
        val partial = 3000L
        val file = saveFile("post-read-resume.bin").apply { writeBytes(payload.copyOf(partial.toInt())) }
        serveRanges(payload)

        val cancelled = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val progressCalls = AtomicInteger(0)
        lateinit var hooked: HttpDownloader
        hooked = downloaderWithReadHook { read ->
            if (read > 0 && cancelled.count > 0) {
                hooked.cancel(101L)
                cancelled.countDown()
            }
        }

        hooked.start(
            taskId = 101L,
            url = server.url("/media").toString(),
            saveFile = file,
            userAgent = "chaya-test/1.0",
            cookies = null,
            fromBytes = partial,
            onProgress = { _, _ -> progressCalls.incrementAndGet() },
            onComplete = { completed.countDown() },
        )

        assertTrue("source.read never returned bytes", cancelled.await(5, TimeUnit.SECONDS))
        assertFalse("onComplete must not fire after cancel", completed.await(500, TimeUnit.MILLISECONDS))
        assertEquals("resumed file must not grow after cancel", partial, file.length())
        assertArrayEquals(payload.copyOf(partial.toInt()), file.readBytes())
        assertEquals("onProgress must not fire after cancel", 0, progressCalls.get())
    }

    @Test
    fun `cancel right after source read returns bytes writes nothing and skips callbacks for sequential chunks`() {
        val payload = fixtureBytes(10_000)
        serveRanges(payload)

        val cancelled = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val progressCalls = AtomicInteger(0)
        lateinit var hooked: HttpDownloader
        hooked = downloaderWithReadHook(chunkBytesFor = { 4096L }, piecesAtOnce = 1) { read ->
            if (read > 0 && cancelled.count > 0) {
                hooked.cancel(102L)
                cancelled.countDown()
            }
        }

        val file = saveFile("post-read-chunks.bin")
        hooked.start(
            taskId = 102L,
            url = server.url("/video").toString(),
            saveFile = file,
            userAgent = "chaya-test/1.0",
            cookies = null,
            fromBytes = 0L,
            onProgress = { _, _ -> progressCalls.incrementAndGet() },
            onComplete = { completed.countDown() },
        )

        assertTrue("source.read never returned bytes", cancelled.await(5, TimeUnit.SECONDS))
        assertFalse("onComplete must not fire after cancel", completed.await(500, TimeUnit.MILLISECONDS))
        assertEquals("post-cancel buffered bytes must not be written", 0L, file.length())
        assertEquals("onProgress must not fire after cancel", 0, progressCalls.get())
    }

    @Test
    fun `cancel right after source read returns bytes writes nothing and skips callbacks for parallel pieces`() {
        val payload = ByteArray(12_000) { ((it % 250) + 1).toByte() }
        serveRanges(payload)

        val cancelled = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val progressCalls = AtomicInteger(0)
        lateinit var hooked: HttpDownloader
        hooked = downloaderWithReadHook(chunkBytesFor = { 4096L }, piecesAtOnce = 3) { read ->
            if (read > 0 && cancelled.count > 0) {
                hooked.cancel(103L)
                cancelled.countDown()
            }
        }

        val file = saveFile("post-read-pieces.bin")
        hooked.start(
            taskId = 103L,
            url = server.url("/video").toString(),
            saveFile = file,
            userAgent = "chaya-test/1.0",
            cookies = null,
            fromBytes = 0L,
            onProgress = { _, _ -> progressCalls.incrementAndGet() },
            onComplete = { completed.countDown() },
        )

        assertTrue("source.read never returned bytes", cancelled.await(5, TimeUnit.SECONDS))
        assertFalse("onComplete must not fire after cancel", completed.await(500, TimeUnit.MILLISECONDS))
        // PieceLog.begin sets the file length; no non-zero payload bytes should be written after cancel.
        assertTrue("no piece bytes should be written after cancel", file.readBytes().all { it == 0.toByte() })
        assertEquals("onProgress must not fire after cancel", 0, progressCalls.get())
    }

    @Test
    fun `cancel at sequential EOF skips final progress and completion for first start`() {
        val payload = fixtureBytes(4096)
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))

        val cancelled = AtomicBoolean(false)
        val eofHit = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val progressAfterCancel = AtomicBoolean(false)
        lateinit var hooked: HttpDownloader
        hooked = downloaderWithReadHook { read ->
            if (read == -1L && cancelled.compareAndSet(false, true)) {
                hooked.cancel(104L)
                eofHit.countDown()
            }
        }

        val file = saveFile("eof-first.bin")
        hooked.start(
            taskId = 104L,
            url = server.url("/media").toString(),
            saveFile = file,
            userAgent = "chaya-test/1.0",
            cookies = null,
            fromBytes = 0L,
            onProgress = { _, _ -> if (cancelled.get()) progressAfterCancel.set(true) },
            onComplete = { completed.countDown() },
        )

        assertTrue("EOF was never reached", eofHit.await(5, TimeUnit.SECONDS))
        assertFalse("onComplete must not fire after cancel at EOF", completed.await(500, TimeUnit.MILLISECONDS))
        assertFalse("final onProgress must not fire after cancel at EOF", progressAfterCancel.get())
    }

    @Test
    fun `cancel at sequential EOF skips final progress and completion for resumed transfer`() {
        val payload = fixtureBytes(8192)
        val partial = 4096L
        val file = saveFile("eof-resume.bin").apply { writeBytes(payload.copyOf(partial.toInt())) }
        serveRanges(payload)

        val cancelled = AtomicBoolean(false)
        val eofHit = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val progressAfterCancel = AtomicBoolean(false)
        lateinit var hooked: HttpDownloader
        hooked = downloaderWithReadHook { read ->
            if (read == -1L && cancelled.compareAndSet(false, true)) {
                hooked.cancel(105L)
                eofHit.countDown()
            }
        }

        hooked.start(
            taskId = 105L,
            url = server.url("/media").toString(),
            saveFile = file,
            userAgent = "chaya-test/1.0",
            cookies = null,
            fromBytes = partial,
            onProgress = { _, _ -> if (cancelled.get()) progressAfterCancel.set(true) },
            onComplete = { completed.countDown() },
        )

        assertTrue("EOF was never reached", eofHit.await(5, TimeUnit.SECONDS))
        assertFalse("onComplete must not fire after cancel at EOF", completed.await(500, TimeUnit.MILLISECONDS))
        assertFalse("final onProgress must not fire after cancel at EOF", progressAfterCancel.get())
    }

    @Test
    fun `cancel at sequential EOF skips final progress and completion for sequential chunks`() {
        val payload = fixtureBytes(8192)
        serveRanges(payload)

        val eofCount = AtomicInteger(0)
        val cancelled = AtomicBoolean(false)
        val lastEofHit = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val progressAfterCancel = AtomicBoolean(false)
        lateinit var hooked: HttpDownloader
        hooked = downloaderWithReadHook(chunkBytesFor = { 4096L }, piecesAtOnce = 1) { read ->
            if (read == -1L && eofCount.incrementAndGet() == 2 && cancelled.compareAndSet(false, true)) {
                hooked.cancel(106L)
                lastEofHit.countDown()
            }
        }

        val file = saveFile("eof-chunks.bin")
        hooked.start(
            taskId = 106L,
            url = server.url("/video").toString(),
            saveFile = file,
            userAgent = "chaya-test/1.0",
            cookies = null,
            fromBytes = 0L,
            onProgress = { _, _ -> if (cancelled.get()) progressAfterCancel.set(true) },
            onComplete = { completed.countDown() },
        )

        assertTrue("final chunk EOF was never reached", lastEofHit.await(5, TimeUnit.SECONDS))
        assertFalse("onComplete must not fire after cancel at final chunk EOF", completed.await(500, TimeUnit.MILLISECONDS))
        assertFalse("final onProgress must not fire after cancel at final chunk EOF", progressAfterCancel.get())
    }
}
