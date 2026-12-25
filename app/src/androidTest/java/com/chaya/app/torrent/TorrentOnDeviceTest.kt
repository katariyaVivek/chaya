package com.chaya.app.torrent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * The torrent library as the app carries it: loaded on a phone, and living beside Android's garbage collector. The
 * library takes SIGSEGV for itself, which a runtime stops its threads with too: on a computer that ends the tests, and
 * here Android must keep both.
 */
@RunWith(AndroidJUnit4::class)
class TorrentOnDeviceTest {
    private lateinit var dir: File

    @Before
    fun makeWorkFolder() {
        assumeTrue("Chaya downloads torrents from Android 9", TorrentDownloader.runsOn())
        dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "torrent-test").apply {
            deleteRecursively()
            mkdirs()
        }
    }

    @After
    fun removeWorkFolder() {
        if (::dir.isInitialized) dir.deleteRecursively()
    }

    @Test
    fun aTorrentArrivesWholeWhileMemoryIsCollectedAllTheTime() = runBlocking {
        val film = File(dir, "Film.mp4").apply { writeBytes(Random(1).nextBytes(3_000_000)) }
        val collecting = thread { while (!Thread.interrupted()) { Runtime.getRuntime().gc(); runCatching { Thread.sleep(5) }.onFailure { return@thread } } }
        try {
            Sharer(film, bytesASecond = 700_000).use { sharer ->
                val ended = CompletableDeferred<Throwable?>()
                val folder = File(dir, "got").apply { mkdirs() }
                LibtorrentDownloader(openInternet = false).start(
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
            }
        } finally {
            collecting.interrupt()
            collecting.join()
        }
    }
}
