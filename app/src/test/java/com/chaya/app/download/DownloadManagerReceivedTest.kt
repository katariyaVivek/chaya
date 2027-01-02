package com.chaya.app.download

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.chaya.app.database.ChayaDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/** A file a page made itself: in the Library once it is whole, and nowhere when it is not. */
@RunWith(RobolectricTestRunner::class)
// Not Chaya's own application: its start-up runs a second DownloadManager, which tidies the same folder
@Config(sdk = [35], application = Application::class)
class DownloadManagerReceivedTest {
    private lateinit var context: Context
    private lateinit var db: ChayaDatabase
    private var free = Long.MAX_VALUE

    private val noDownloads = object : MediaDownloader {
        override fun start(
            taskId: Long, url: String, saveFile: File, userAgent: String?, cookies: String?, referer: String?,
            fromBytes: Long, onMeta: ((String?) -> Unit)?, onProgress: (Long, Long?) -> Unit, onComplete: (Result<File>) -> Unit,
        ) = error("a page's own file is on no server")

        override fun cancel(taskId: Long) = Unit
    }

    private fun manager() = DownloadManager(context, db.downloadDao(), noDownloads, freeBytes = { free })
    private lateinit var manager: DownloadManager
    private val folder get() = File(context.filesDir, "downloads")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        manager = manager()
    }

    @After
    fun tearDown() {
        runBlocking { manager.drainBackgroundWork() }
        db.close()
    }

    private suspend fun save(name: String = "Clip.mp4", size: Long = 5, write: suspend (java.io.OutputStream) -> Unit) =
        manager.saveReceived(name, "video/mp4", "https://site.example/make", size, write)

    @Test
    fun `it is listed finished under its own name, and is there after a restart`() = runBlocking {
        manager.restore()
        assertEquals(DownloadManager.Received.SAVED, save { it.write("video".toByteArray()) })
        assertEquals(DownloadManager.Received.SAVED, save { it.write("other".toByteArray()) })
        assertEquals(setOf("Clip.mp4", "Clip (2).mp4"), manager.downloads.value.map { it.fileName }.toSet())
        manager.drainBackgroundWork()

        val again = manager()
        again.restore()
        again.drainBackgroundWork()
        val first = again.downloads.value.single { it.fileName == "Clip.mp4" }
        assertEquals(DownloadState.COMPLETED, first.state)
        assertEquals("video", File(first.filePath!!).readText())
        assertEquals("https://site.example/make", first.pageUrl)
    }

    @Test
    fun `a file that stops half-way, comes short, or has no room leaves nothing`() = runBlocking {
        manager.restore()
        val before = folder.list().orEmpty().toSet()
        assertEquals(DownloadManager.Received.FAILED, save { it.write(1); throw IOException("the page let it go") })
        assertEquals(DownloadManager.Received.FAILED, save { it.write(1) })
        free = DownloadManager.MIN_FREE_BYTES_TO_START
        assertEquals(DownloadManager.Received.NO_ROOM, save { error("not asked for") })
        free = Long.MAX_VALUE

        val started = CompletableDeferred<Unit>()
        val leaving = launch { save { started.complete(Unit); CompletableDeferred<Unit>().await() } }
        started.await()
        leaving.cancelAndJoin()

        assertTrue(manager.downloads.value.isEmpty())
        assertEquals(before, folder.list().orEmpty().toSet())
    }

    @Test
    fun `overflowing or negative declared sizes return NO_ROOM without opening a file`() = runBlocking {
        manager.restore()
        val before = folder.list().orEmpty().toSet()
        for (badSize in listOf(Long.MAX_VALUE, Long.MAX_VALUE - 1, -1L, Long.MIN_VALUE)) {
            assertEquals(
                "size=$badSize must return NO_ROOM",
                DownloadManager.Received.NO_ROOM,
                save(size = badSize) { error("write must not run for size=$badSize") },
            )
        }
        assertTrue(manager.downloads.value.isEmpty())
        assertEquals(before, folder.list().orEmpty().toSet())
    }

    @Test
    fun `a file larger than its declared size aborts and leaves nothing behind`() = runBlocking {
        manager.restore()
        val before = folder.list().orEmpty().toSet()

        assertEquals(
            DownloadManager.Received.FAILED,
            save(size = 5) { out -> out.write("123456".toByteArray()) },
        )
        assertEquals(
            DownloadManager.Received.FAILED,
            save(size = 3) { out ->
                repeat(4) { out.write('a'.code) }
            },
        )
        assertEquals(
            DownloadManager.Received.FAILED,
            save(size = 4) { out ->
                out.write("12".toByteArray())
                out.write("345".toByteArray())
            },
        )

        assertTrue(manager.downloads.value.isEmpty())
        assertEquals(before, folder.list().orEmpty().toSet())
    }
}
