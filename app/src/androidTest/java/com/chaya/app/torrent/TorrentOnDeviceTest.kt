package com.chaya.app.torrent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaya.app.parts.LibtorrentPart
import com.chaya.app.parts.LibtorrentPartProvider
import com.chaya.app.parts.PinnedPartFetcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * The torrent library loaded on a phone from Chaya's private storage after being fetched from a local server,
 * verified against its pinned SHA-256, extracted, and marked read-only — living beside Android's garbage collector.
 * The library takes SIGSEGV for itself, which a runtime stops its threads with too: on a computer that ends the
 * tests, and here Android must keep both.
 */
@RunWith(AndroidJUnit4::class)
class TorrentOnDeviceTest {
    private lateinit var dir: File
    private lateinit var partsDir: File

    @Before
    fun makeWorkFolder() {
        assumeTrue("Chaya downloads torrents from Android 9", TorrentDownloader.runsOn())
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        dir = File(targetContext.cacheDir, "torrent-test").apply {
            deleteRecursively()
            mkdirs()
        }
        partsDir = File(targetContext.filesDir, "torrent-test-parts").apply {
            deleteRecursively()
            mkdirs()
        }
    }

    @After
    fun removeWorkFolder() {
        if (::dir.isInitialized) dir.deleteRecursively()
        if (::partsDir.isInitialized) partsDir.deleteRecursively()
    }

    @Test
    fun aTorrentArrivesWholeWhenLoadedFromReadOnlyPrivateStorageWhileMemoryIsCollected() = runBlocking {
        val devicePart = checkNotNull(LibtorrentPart.forAbis()) { "Unsupported device ABI for libtorrent4j" }
        val assetJarName = devicePart.url.substringAfterLast('/')
        val jarBytes = InstrumentationRegistry.getInstrumentation().context.assets
            .open("test-parts/$assetJarName")
            .use { it.readBytes() }

        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(jarBytes)))
            val localPart = devicePart.copy(url = server.url("/$assetJarName").toString())
            val fetcher = PinnedPartFetcher(partsDir, allowInsecureLoopbackForTests = true)
            val provider = LibtorrentPartProvider(fetcher, localPart)

            val loadedFile = provider.ensureReady()
            assertTrue("Expected extracted libtorrent4j.so in private storage", loadedFile.isFile)
            assertTrue(loadedFile.absolutePath.startsWith(partsDir.absolutePath))
            assertFalse("Expected libtorrent4j.so to be marked read-only before loading", loadedFile.canWrite())
            assertEquals(loadedFile.absolutePath, System.getProperty(LibtorrentPart.JNI_PATH_PROPERTY))
            assertEquals(1, server.requestCount)

            val film = File(dir, "Film.mp4").apply { writeBytes(Random(1).nextBytes(3_000_000)) }
            val collecting = thread {
                while (!Thread.interrupted()) {
                    Runtime.getRuntime().gc()
                    runCatching { Thread.sleep(5) }.onFailure { return@thread }
                }
            }
            try {
                Sharer(film, bytesASecond = 700_000).use { sharer ->
                    val ended = CompletableDeferred<Throwable?>()
                    val folder = File(dir, "got").apply { mkdirs() }
                    LibtorrentDownloader(
                        openInternet = false,
                        prepareNative = { provider.ensureReady() },
                    ).start(
                        1, sharer.magnet, folder,
                        object : TorrentDownloader.Listener {
                            override fun found(name: String, totalBytes: Long, hereBytes: Long) = Unit
                            override fun progress(downloadedBytes: Long, totalBytes: Long?, people: Int) = Unit
                            override fun finished() {
                                ended.complete(null)
                            }

                            override fun failed(error: Throwable) {
                                ended.complete(error)
                            }
                        },
                    )
                    assertEquals(null, withTimeout(60_000) { ended.await() })
                    assertArrayEquals(film.readBytes(), File(TorrentDownloader.filesIn(folder), "Film.mp4").readBytes())
                    // Second ensureReady() reused the verified read-only .so without hitting the server again.
                    assertEquals(1, server.requestCount)
                }
            } finally {
                collecting.interrupt()
                collecting.join()
            }
        } finally {
            server.shutdown()
        }
    }
}
