package com.chaya.app.parts

import com.chaya.app.download.DownloadError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

class PinnedPartFetcherTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var partsDir: File
    private var previousJniPath: String? = null

    @Before
    fun setUp() {
        previousJniPath = System.getProperty(LibtorrentPart.JNI_PATH_PROPERTY)
        server = MockWebServer()
        server.start()
        partsDir = temp.newFolder("parts")
    }

    @After
    fun tearDown() {
        server.shutdown()
        if (previousJniPath == null) {
            System.clearProperty(LibtorrentPart.JNI_PATH_PROPERTY)
        } else {
            System.setProperty(LibtorrentPart.JNI_PATH_PROPERTY, previousJniPath!!)
        }
    }

    private fun buildJar(entryName: String, payload: ByteArray): File {
        val jar = temp.newFile("part-${System.nanoTime()}.jar")
        ZipOutputStream(FileOutputStream(jar)).use { zip ->
            zip.putNextEntry(ZipEntry(entryName))
            zip.write(payload)
            zip.closeEntry()
        }
        return jar
    }

    private fun partFor(
        jar: File,
        payload: ByteArray,
        entryName: String = "lib/arm64-v8a/libtorrent4j.so",
        url: String = server.url("/libtorrent4j.jar").toString(),
        jarSha256: String = PinnedPartFetcher.sha256(jar),
        fileSha256: String = sha256Bytes(payload),
        jarSize: Long = jar.length(),
        fileSize: Long = payload.size.toLong(),
    ) = PinnedPart(
        id = "libtorrent4j-test-arm64-v8a",
        label = LibtorrentPart.LABEL,
        url = url,
        jarSize = jarSize,
        jarSha256 = jarSha256,
        zipEntry = entryName,
        fileName = "libtorrent4j-test-arm64-v8a.so",
        fileSize = fileSize,
        fileSha256 = fileSha256,
    )

    private fun sha256Bytes(bytes: ByteArray): String {
        val file = temp.newFile("hash-${System.nanoTime()}.bin").apply { writeBytes(bytes) }
        return PinnedPartFetcher.sha256(file)
    }

    private fun fetcher(
        dir: File = partsDir,
        allowInsecureLoopback: Boolean = true,
        client: OkHttpClient = OkHttpClient.Builder().followSslRedirects(false).build(),
    ) = PinnedPartFetcher(dir = dir, client = client, allowInsecureLoopbackForTests = allowInsecureLoopback)

    @Test
    fun `downloads verifies extracts read-only file and installs jni path`() = runBlocking {
        val payload = Random(1).nextBytes(128 * 1024)
        val jar = buildJar("lib/arm64-v8a/libtorrent4j.so", payload)
        val part = partFor(jar, payload)
        server.enqueue(MockResponse().setBody(Buffer().write(jar.readBytes())))

        val progress = CopyOnWriteArrayList<Pair<Long, Long>>()
        val fetcher = fetcher()
        val provider = LibtorrentPartProvider(fetcher, part)

        assertFalse(provider.isInstalledFast())
        val installed = provider.ensureReady { done, total -> progress += done to total }

        assertTrue(installed.isFile)
        assertArrayEquals(payload, installed.readBytes())
        assertFalse("stored native library must be read-only", installed.canWrite())
        assertEquals(installed.absolutePath, System.getProperty(LibtorrentPart.JNI_PATH_PROPERTY))
        assertFalse("partial archive must be removed after extraction", fetcher.partialArchive(part).exists())
        assertTrue(provider.isInstalledFast())
        assertTrue(progress.isNotEmpty())
        assertEquals(jar.length() to jar.length(), progress.last())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `rejects wrong archive sha256 and deletes partial file without unpacking`() = runBlocking {
        val payload = Random(2).nextBytes(32 * 1024)
        val jar = buildJar("lib/arm64-v8a/libtorrent4j.so", payload)
        val part = partFor(jar, payload)

        val corrupted = jar.readBytes()
        corrupted[corrupted.size / 2] = (corrupted[corrupted.size / 2].toInt() xor 0xFF).toByte()
        server.enqueue(MockResponse().setBody(Buffer().write(corrupted)))

        val fetcher = fetcher()
        try {
            fetcher.ensureReady(part)
            fail("Expected PartFetchException for mismatched archive SHA-256")
        } catch (e: PartFetchException) {
            assertTrue(e.retryable)
        }
        assertFalse(fetcher.partialArchive(part).exists())
        assertFalse(fetcher.targetFile(part).exists())
    }

    @Test
    fun `rejects wrong extracted file sha256 and deletes temp and archive`() = runBlocking {
        val payload = Random(3).nextBytes(32 * 1024)
        val jar = buildJar("lib/arm64-v8a/libtorrent4j.so", payload)
        val wrongHash = "0".repeat(64)
        val part = partFor(jar, payload, fileSha256 = wrongHash)
        server.enqueue(MockResponse().setBody(Buffer().write(jar.readBytes())))

        val fetcher = fetcher()
        try {
            fetcher.ensureReady(part)
            fail("Expected PartFetchException for mismatched extracted file SHA-256")
        } catch (e: PartFetchException) {
            assertTrue(e.retryable)
        }
        assertFalse(fetcher.targetFile(part).exists())
        assertFalse(File(partsDir, "${part.fileName}.tmp").exists())
    }

    @Test
    fun `aborts oversized response from content length and from chunked stream`() = runBlocking {
        val payload = Random(4).nextBytes(16 * 1024)
        val jar = buildJar("lib/arm64-v8a/libtorrent4j.so", payload)
        val part = partFor(jar, payload)
        val oversized = jar.readBytes() + ByteArray(2048) { 0x42 }

        val fetcher = fetcher()

        // Oversized with Content-Length
        server.enqueue(MockResponse().setBody(Buffer().write(oversized)))
        try {
            fetcher.ensureReady(part)
            fail("Expected oversized response with Content-Length to fail")
        } catch (_: PartFetchException) {
            // expected
        }
        assertFalse(fetcher.partialArchive(part).exists())
        assertFalse(fetcher.targetFile(part).exists())

        // Oversized with chunked transfer encoding (no Content-Length)
        server.enqueue(MockResponse().setChunkedBody(Buffer().write(oversized), 1024))
        try {
            fetcher.ensureReady(part)
            fail("Expected oversized chunked response to fail")
        } catch (_: PartFetchException) {
            // expected
        }
        assertFalse(fetcher.partialArchive(part).exists())
        assertFalse(fetcher.targetFile(part).exists())
    }

    @Test
    fun `resumes interrupted transfer with http range across fetcher restart and handles 200 fallback`() = runBlocking {
        val payload = Random(5).nextBytes(96 * 1024)
        val jar = buildJar("lib/arm64-v8a/libtorrent4j.so", payload)
        val jarBytes = jar.readBytes()
        val part = partFor(jar, payload)
        val split = jarBytes.size / 2

        // First attempt: send half the archive and drop the socket.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Length", jarBytes.size)
                .setBody(Buffer().write(jarBytes, 0, split))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        val firstFetcher = fetcher()
        try {
            firstFetcher.ensureReady(part)
            fail("Expected interrupted transfer to fail")
        } catch (_: PartFetchException) {
            // expected
        }
        val partialLength = firstFetcher.partialArchive(part).length()
        assertTrue("partial bytes should stay on disk for resume (got $partialLength)", partialLength in 1 until jarBytes.size)

        // Second attempt with a brand-new fetcher (simulating app closed half-way): server honors Range with 206.
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes $partialLength-${jarBytes.size - 1}/${jarBytes.size}")
                .setBody(Buffer().write(jarBytes, partialLength.toInt(), jarBytes.size - partialLength.toInt())),
        )
        val secondFetcher = fetcher()
        val installed = secondFetcher.ensureReady(part)
        assertArrayEquals(payload, installed.readBytes())

        val req1 = server.takeRequest(5, TimeUnit.SECONDS)
        val req2 = server.takeRequest(5, TimeUnit.SECONDS)
        assertNull(req1?.getHeader("Range"))
        assertEquals("bytes=$partialLength-", req2?.getHeader("Range"))

        // Also verify 200 OK fallback restarts cleanly when a partial file is on disk.
        val otherDir = temp.newFolder("parts-200")
        val fallbackFetcher = fetcher(dir = otherDir)
        fallbackFetcher.partialArchive(part).writeBytes(jarBytes.copyOf(split))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(jarBytes)))
        val installed200 = fallbackFetcher.ensureReady(part)
        assertArrayEquals(payload, installed200.readBytes())
        val req3 = server.takeRequest(5, TimeUnit.SECONDS)
        assertEquals("bytes=$split-", req3?.getHeader("Range"))
    }

    @Test
    fun `coalesces concurrent callers into one http request and cancelling one lets the other finish`() = runBlocking {
        val payload = Random(6).nextBytes(48 * 1024)
        val jar = buildJar("lib/arm64-v8a/libtorrent4j.so", payload)
        val jarBytes = jar.readBytes()
        val part = partFor(jar, payload)

        val requestArrived = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        val requestCount = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestCount.incrementAndGet()
                requestArrived.countDown()
                releaseResponse.await(10, TimeUnit.SECONDS)
                return MockResponse().setBody(Buffer().write(jarBytes))
            }
        }

        val fetcher = fetcher()
        val firstCaller = launch(Dispatchers.IO) { fetcher.ensureReady(part) }
        assertTrue(requestArrived.await(10, TimeUnit.SECONDS))

        val secondCaller = async(Dispatchers.IO) { fetcher.ensureReady(part) }
        val deadline = System.currentTimeMillis() + 10_000
        while (fetcher.waiterCount(part.id) < 2) {
            assertTrue("second caller never joined the in-flight transfer", System.currentTimeMillis() < deadline)
            Thread.yield()
        }
        // Cancel the first waiter while the single HTTP transfer is still held open.
        firstCaller.cancel()
        firstCaller.join()
        releaseResponse.countDown()

        val result = withTimeout(10_000) { secondCaller.await() }
        assertArrayEquals(payload, result.readBytes())
        assertEquals("concurrent callers must share one HTTP request", 1, requestCount.get())
    }

    @Test
    fun `cancelling the only caller stops the wait without keeping a corrupt final file`() = runBlocking {
        val payload = Random(7).nextBytes(32 * 1024)
        val jar = buildJar("lib/arm64-v8a/libtorrent4j.so", payload)
        val part = partFor(jar, payload)

        val requestArrived = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestArrived.countDown()
                releaseResponse.await(10, TimeUnit.SECONDS)
                return MockResponse().setBody(Buffer().write(jar.readBytes()))
            }
        }

        val fetcher = fetcher()
        val started = CompletableDeferred<Unit>()
        var caught: Throwable? = null
        val job = launch(Dispatchers.IO) {
            started.complete(Unit)
            try {
                fetcher.ensureReady(part)
            } catch (e: Throwable) {
                caught = e
            }
        }
        started.await()
        assertTrue(requestArrived.await(10, TimeUnit.SECONDS))
        job.cancel()
        job.join()
        releaseResponse.countDown()

        assertTrue("expected CancellationException, got $caught", caught is CancellationException)
        assertFalse(fetcher.targetFile(part).exists())
    }

    @Test
    fun `stopping a transfer that has stalled lets the next one carry on at once from what arrived`() = runBlocking {
        val payload = Random(11).nextBytes(256 * 1024)
        val jar = buildJar("lib/arm64-v8a/libtorrent4j.so", payload)
        val jarBytes = jar.readBytes()
        val part = partFor(jar, payload)
        val half = jarBytes.size / 2

        // The first answer says the whole length, sends half of it, and then nothing more with the line still open
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { stalled ->
            val accepted = CompletableDeferred<Socket>()
            val serving = launch(Dispatchers.IO) {
                val socket = stalled.accept()
                val request = socket.getInputStream().bufferedReader()
                generateSequence { request.readLine() }.takeWhile { it.isNotEmpty() }.count()
                socket.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Length: ${jarBytes.size}\r\n\r\n".toByteArray())
                    write(jarBytes, 0, half)
                    flush()
                }
                accepted.complete(socket)
            }
            val fetcher = fetcher()
            val halfArrived = CompletableDeferred<Unit>()
            val stopped = launch(Dispatchers.IO) {
                fetcher.ensureReady(part.copy(url = "http://127.0.0.1:${stalled.localPort}/part.jar")) { done, _ ->
                    if (done >= half) halfArrived.complete(Unit)
                }
            }
            withTimeout(10_000) { halfArrived.await() }
            stopped.cancel()
            stopped.join()
            serving.join()

            // Well before the client's own read timeout, Chaya has hung up
            accepted.await().use { socket ->
                socket.soTimeout = 5_000
                val end = runCatching { socket.getInputStream().read() }
                assertFalse("the stalled transfer was still open", end.exceptionOrNull() is SocketTimeoutException)
            }

            server.enqueue(
                MockResponse().setResponseCode(206)
                    .setBody(Buffer().write(jarBytes, half, jarBytes.size - half)),
            )
            val result = withTimeout(5_000) { fetcher.ensureReady(part) }
            assertArrayEquals(payload, result.readBytes())
            assertEquals("bytes=$half-", server.takeRequest().getHeader("Range"))
        }
    }

    @Test
    fun `reuses verified file across restarts without network and refetches if tampered`() = runBlocking {
        val payload = Random(8).nextBytes(48 * 1024)
        val jar = buildJar("lib/arm64-v8a/libtorrent4j.so", payload)
        val jarBytes = jar.readBytes()
        val part = partFor(jar, payload)

        server.enqueue(MockResponse().setBody(Buffer().write(jarBytes)))
        val first = fetcher().ensureReady(part)
        assertEquals(1, server.requestCount)
        assertFalse(first.canWrite())

        // Reuse across app update / restart with same pin: zero network calls.
        val reused = fetcher().ensureReady(part)
        assertEquals(first.absolutePath, reused.absolutePath)
        assertEquals(1, server.requestCount)
        assertFalse(reused.canWrite())

        // Tamper with stored file on disk: must be detected, deleted, and re-fetched.
        assertTrue(reused.setWritable(true))
        val tampered = reused.readBytes()
        tampered[0] = (tampered[0].toInt() xor 0xFF).toByte()
        reused.writeBytes(tampered)

        server.enqueue(MockResponse().setBody(Buffer().write(jarBytes)))
        val repaired = fetcher().ensureReady(part)
        assertEquals(2, server.requestCount)
        assertArrayEquals(payload, repaired.readBytes())
        assertFalse(repaired.canWrite())
    }

    @Test
    fun `rejects non-https url by default and picks pinned part by abi`() = runBlocking {
        val payload = Random(9).nextBytes(4096)
        val jar = buildJar("lib/arm64-v8a/libtorrent4j.so", payload)
        val httpPart = partFor(jar, payload, url = "http://repo1.maven.org/libtorrent4j.jar")

        val strictFetcher = fetcher(allowInsecureLoopback = false)
        try {
            strictFetcher.ensureReady(httpPart)
            fail("Expected non-HTTPS URL to be rejected")
        } catch (e: PartFetchException) {
            assertFalse(e.retryable)
            assertTrue(e.message!!.contains("HTTPS"))
        }

        assertEquals(LibtorrentPart.ARM64, LibtorrentPart.forAbis(arrayOf("arm64-v8a", "armeabi-v7a")))
        assertEquals(LibtorrentPart.X86_64, LibtorrentPart.forAbis(arrayOf("x86_64", "x86")))
        assertNull(LibtorrentPart.forAbis(arrayOf("armeabi-v7a")))
        assertNotNull(LibtorrentPart.ARM64.jarSha256)
        assertNotNull(LibtorrentPart.X86_64.jarSha256)
    }

    @Test
    fun `maps storage full and part fetch exceptions cleanly to DownloadError`() {
        val storage = DownloadError.from(IOException("write failed: ENOSPC (No space left on device)"))
        assertEquals(DownloadError.StorageFull, storage)

        val offline = DownloadError.from(PartFetchException.offline(LibtorrentPart.LABEL, LibtorrentPart.ARM64.jarSize))
        assertTrue(offline is DownloadError.Listing)
        offline as DownloadError.Listing
        assertTrue(offline.retryable)
        assertTrue(offline.message.contains("6 MB"))

        val damaged = DownloadError.from(PartFetchException.damaged(LibtorrentPart.LABEL))
        assertTrue(damaged is DownloadError.Listing)
        assertTrue((damaged as DownloadError.Listing).retryable)
    }
}
