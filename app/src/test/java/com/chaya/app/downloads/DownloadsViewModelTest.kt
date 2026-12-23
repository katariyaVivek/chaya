package com.chaya.app.downloads

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.chaya.app.ChayaApplication
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.download.ownUri
import com.chaya.app.library.CachedLibraryFiles
import com.chaya.app.ui.player.Watched
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/**
 * Robolectric lifecycle tests for [DownloadsViewModel]: real deletion cleanup (library files,
 * playback positions, and [com.chaya.app.download.DownloadManager.deleteTask]) via [ViewModelStore.clear]
 * and [DownloadsViewModel.commitDelete], own-video import validation and fallbacks, grid preference
 * persistence, open/share error callbacks, and the API 28 [DownloadsViewModel.saveFile] guard.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadsViewModelTest {

    private val app: ChayaApplication
        get() = RuntimeEnvironment.getApplication() as ChayaApplication

    @Before
    fun setUp() {
        clearState()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        clearState()
    }

    private fun clearState() {
        runBlocking {
            app.downloadManager.restored.first { it }
            app.downloadManager.downloads.value.map { it.id }.forEach { id ->
                app.playbackPositions.forget(id)
                app.downloadManager.deleteTask(id)
            }
            app.downloadManager.drainBackgroundWork()
        }
        app.getSharedPreferences("chaya_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        File(app.cacheDir, CachedLibraryFiles.LIBRARY_DIR).deleteRecursively()
    }

    private fun createViewModel(application: ChayaApplication = app): Pair<DownloadsViewModel, ViewModelStore> {
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                DownloadsViewModel(application = application) as T
        }
        val vm = ViewModelProvider(store, factory)[DownloadsViewModel::class.java]
        return vm to store
    }

    private fun seedLibraryArtifacts(task: DownloadTask): Triple<File, File, File> {
        val libraryRoot = File(app.cacheDir, CachedLibraryFiles.LIBRARY_DIR)
        val hash = (task.filePath ?: task.ownUri).orEmpty().hashCode().toUInt().toString(16)
        val framesDir = File(libraryRoot, "frames").apply { mkdirs() }
        val frame = File(framesDir, "${task.id}-$hash.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val largeFrame = File(framesDir, "${task.id}-$hash-large.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val zipFile = File(libraryRoot, "zip/${task.id}/item.txt").apply {
            parentFile?.mkdirs()
            writeText("zip-entry")
        }
        return Triple(frame, largeFrame, zipFile)
    }

    @Test
    fun `onCleared commits remaining pending deletes through real cleanup while undone items survive`() {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        val (keepId, deleteId) = runBlocking {
            val a = app.downloadManager.addOwnVideo("content://test/keep-video", "Keep.mp4", "video/mp4", 1024L)
            val b = app.downloadManager.addOwnVideo("content://test/delete-video", "Delete.mp4", "video/mp4", 2048L)
            a to b
        }
        val keepTask = app.downloadManager.downloads.value.first { it.id == keepId }
        val deleteTask = app.downloadManager.downloads.value.first { it.id == deleteId }
        val (keepFrame, keepLargeFrame, keepZipEntry) = seedLibraryArtifacts(keepTask)
        val (delFrame, delLargeFrame, delZipEntry) = seedLibraryArtifacts(deleteTask)
        app.playbackPositions.put(keepId, Watched(atMs = 5_000L, lengthMs = 30_000L, stoppedAt = 100L))
        app.playbackPositions.put(deleteId, Watched(atMs = 9_000L, lengthMs = 60_000L, stoppedAt = 200L))

        val (vm, store) = createViewModel()
        vm.scheduleDelete(listOf(keepId, deleteId))
        dispatcher.scheduler.runCurrent()
        assertEquals(setOf(keepId, deleteId), vm.pendingDeletes.value)

        vm.undoDelete(keepId)
        dispatcher.scheduler.runCurrent()
        assertEquals(setOf(deleteId), vm.pendingDeletes.value)

        // Trigger ViewModel.onCleared() via ViewModelStore.clear()
        store.clear()

        assertTrue(vm.pendingDeletes.value.isEmpty())

        // Undone item survives intact
        assertTrue(app.downloadManager.downloads.value.any { it.id == keepId })
        assertNotNull(app.playbackPositions.watched.value[keepId])
        assertTrue(keepFrame.exists())
        assertTrue(keepLargeFrame.exists())
        assertTrue(keepZipEntry.exists())

        // Pending item was forgotten from libraryFiles, playbackPositions, and DownloadManager
        assertFalse(app.downloadManager.downloads.value.any { it.id == deleteId })
        assertNull(app.playbackPositions.watched.value[deleteId])
        assertFalse(delFrame.exists())
        assertFalse(delLargeFrame.exists())
        assertFalse(delZipEntry.exists())
        assertFalse(delZipEntry.parentFile!!.exists())
    }

    @Test
    fun `commitDelete cleans up only pending IDs and ignores non-pending or undone IDs`() {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        val (pendingId, untouchedId) = runBlocking {
            val a = app.downloadManager.addOwnVideo("content://test/pending", "Pending.mp4", "video/mp4", 512L)
            val b = app.downloadManager.addOwnVideo("content://test/untouched", "Untouched.mp4", "video/mp4", 512L)
            a to b
        }
        val pendingTask = app.downloadManager.downloads.value.first { it.id == pendingId }
        val (pendingFrame, pendingLarge, pendingZip) = seedLibraryArtifacts(pendingTask)
        app.playbackPositions.put(pendingId, Watched(atMs = 1_000L, lengthMs = 10_000L, stoppedAt = 10L))
        app.playbackPositions.put(untouchedId, Watched(atMs = 2_000L, lengthMs = 20_000L, stoppedAt = 20L))

        val (vm, store) = createViewModel()
        try {
            // Committing a non-pending ID is a no-op
            vm.commitDelete(untouchedId)
            assertTrue(app.downloadManager.downloads.value.any { it.id == untouchedId })
            assertNotNull(app.playbackPositions.watched.value[untouchedId])

            // Scheduling then committing deletes the pending ID
            vm.scheduleDelete(listOf(pendingId))
            dispatcher.scheduler.runCurrent()
            vm.commitDelete(pendingId)

            assertFalse(app.downloadManager.downloads.value.any { it.id == pendingId })
            assertNull(app.playbackPositions.watched.value[pendingId])
            assertFalse(pendingFrame.exists())
            assertFalse(pendingLarge.exists())
            assertFalse(pendingZip.exists())
        } finally {
            store.clear()
        }
    }

    @Test
    fun `setGrid updates StateFlow and persists across ViewModel instances`() {
        val (vm1, store1) = createViewModel()
        try {
            assertFalse(vm1.grid.value)
            vm1.setGrid(true)
            assertTrue(vm1.grid.value)
        } finally {
            store1.clear()
        }

        val (vm2, store2) = createViewModel()
        try {
            assertTrue(vm2.grid.value)
            vm2.setGrid(false)
            assertFalse(vm2.grid.value)
        } finally {
            store2.clear()
        }

        val (vm3, store3) = createViewModel()
        try {
            assertFalse(vm3.grid.value)
        } finally {
            store3.clear()
        }
    }

    @Test
    fun `open reports File not found when openIntentFor is null and No app can open on startActivity failure`() {
        val spyApp = spyk(app)
        every { spyApp.startActivity(any()) } throws ActivityNotFoundException("no viewer")
        val (vm, store) = createViewModel(spyApp)
        try {
            val missingTask = DownloadTask(
                id = 1L,
                url = "https://example.com/missing.mp4",
                pageUrl = null,
                fileName = "missing.mp4",
                mimeType = "video/mp4",
                state = DownloadState.COMPLETED,
                filePath = File(app.cacheDir, "does-not-exist.mp4").absolutePath,
            )
            var missingError: String? = null
            vm.open(missingTask) { missingError = it }
            assertEquals("File not found", missingError)

            val exportedTask = missingTask.copy(
                id = 2L,
                filePath = null,
                exportedUri = "content://media/external/video/media/42",
            )
            var launchError: String? = null
            vm.open(exportedTask) { launchError = it }
            assertEquals("No app can open this file", launchError)
        } finally {
            store.clear()
        }
    }

    @Test
    fun `share reports empty selection, unshareable tasks, and startActivity failure`() {
        val spyApp = spyk(app)
        every { spyApp.startActivity(any()) } throws ActivityNotFoundException("no chooser")
        val (vm, store) = createViewModel(spyApp)
        try {
            var emptyError: String? = null
            vm.share(emptyList()) { emptyError = it }
            assertEquals("Nothing chosen", emptyError)

            val inProgress = DownloadTask(
                id = 10L,
                url = "https://example.com/clip.mp4",
                pageUrl = null,
                fileName = "clip.mp4",
                mimeType = "video/mp4",
                state = DownloadState.DOWNLOADING,
            )
            var unshareableError: String? = null
            vm.share(listOf(inProgress)) { unshareableError = it }
            assertEquals("Nothing here can be shared", unshareableError)

            val shareable = inProgress.copy(
                id = 11L,
                state = DownloadState.COMPLETED,
                exportedUri = "content://media/external/video/media/99",
            )
            var launchError: String? = null
            vm.share(listOf(shareable)) { launchError = it }
            assertEquals("No app can take this", launchError)
        } finally {
            store.clear()
        }
    }

    @Test
    @Config(sdk = [28])
    fun `saveFile rejects saving on API 28 with Android 10 requirement message`() {
        val (vm, store) = createViewModel()
        try {
            val file = File(app.cacheDir, "sample.mp4").apply { writeBytes(byteArrayOf(0, 1)) }
            var message: String? = null
            vm.saveFile(file, "sample.mp4", "video/mp4") { message = it }
            assertEquals("Saving to the phone's folders needs Android 10 or newer", message)
        } finally {
            store.clear()
        }
    }

    @Test
    fun `addOwnVideo rejects unsupported and null MIME types`() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val resolver = mockk<ContentResolver>(relaxed = true)
        val spyApp = spyk(app)
        every { spyApp.contentResolver } returns resolver

        val imageUri = Uri.parse("content://com.example.docs/photo.png")
        val unknownUri = Uri.parse("content://com.example.docs/unknown")
        every { resolver.getType(imageUri) } returns "image/png"
        every { resolver.getType(unknownUri) } returns null

        val (vm, store) = createViewModel(spyApp)
        try {
            val imageMessage = CompletableDeferred<String>()
            vm.addOwnVideo(imageUri) { imageMessage.complete(it) }
            assertEquals("Chaya can't play that file", withTimeout(5_000) { imageMessage.await() })

            val nullMimeMessage = CompletableDeferred<String>()
            vm.addOwnVideo(unknownUri) { nullMimeMessage.complete(it) }
            assertEquals("Chaya can't play that file", withTimeout(5_000) { nullMimeMessage.await() })

            assertTrue(app.downloadManager.downloads.value.isEmpty())
        } finally {
            store.clear()
        }
    }

    @Test
    fun `addOwnVideo fails cleanly when takePersistableUriPermission throws SecurityException`() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val resolver = mockk<ContentResolver>(relaxed = true)
        val spyApp = spyk(app)
        every { spyApp.contentResolver } returns resolver

        val uri = Uri.parse("content://com.example.docs/private.mp4")
        every { resolver.getType(uri) } returns "video/mp4"
        every {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } throws SecurityException("not persistable")

        val (vm, store) = createViewModel(spyApp)
        try {
            val message = CompletableDeferred<String>()
            vm.addOwnVideo(uri) { message.complete(it) }
            assertEquals("Chaya can't play that file", withTimeout(5_000) { message.await() })
            assertTrue(app.downloadManager.downloads.value.isEmpty())
        } finally {
            store.clear()
        }
    }

    @Test
    fun `addOwnVideo reads OpenableColumns metadata and falls back to lastPathSegment or Video`() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val resolver = mockk<ContentResolver>(relaxed = true)
        val spyApp = spyk(app)
        every { spyApp.contentResolver } returns resolver

        val withColumnsUri = Uri.parse("content://com.example.docs/document/1")
        val cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
            addRow(arrayOf<Any>("Mountain Hike.mp4", 4096L))
        }
        every { resolver.getType(withColumnsUri) } returns "video/mp4"
        every {
            resolver.query(
                withColumnsUri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )
        } returns cursor

        val fallbackSegmentUri = Uri.parse("content://com.example.docs/folder/PodcastEpisode.mp3")
        every { resolver.getType(fallbackSegmentUri) } returns "audio/mpeg"
        every {
            resolver.query(
                fallbackSegmentUri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )
        } returns null

        val fallbackDefaultUri = Uri.parse("content://com.example.docs")
        every { resolver.getType(fallbackDefaultUri) } returns "video/webm"
        every {
            resolver.query(
                fallbackDefaultUri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )
        } throws IllegalStateException("query failed")

        val (vm, store) = createViewModel(spyApp)
        try {
            val msg1 = CompletableDeferred<String>()
            vm.addOwnVideo(withColumnsUri) { msg1.complete(it) }
            assertEquals("Added Mountain Hike", withTimeout(5_000) { msg1.await() })

            val msg2 = CompletableDeferred<String>()
            vm.addOwnVideo(fallbackSegmentUri) { msg2.complete(it) }
            assertEquals("Added PodcastEpisode", withTimeout(5_000) { msg2.await() })

            val msg3 = CompletableDeferred<String>()
            vm.addOwnVideo(fallbackDefaultUri) { msg3.complete(it) }
            assertEquals("Added Video", withTimeout(5_000) { msg3.await() })

            val tasksByUri = app.downloadManager.downloads.value.associateBy { it.ownUri }
            val task1 = tasksByUri[withColumnsUri.toString()]
            assertNotNull(task1)
            assertEquals("Mountain Hike.mp4", task1?.fileName)
            assertEquals(4096L, task1?.totalBytes)

            val task2 = tasksByUri[fallbackSegmentUri.toString()]
            assertNotNull(task2)
            assertEquals("PodcastEpisode.mp3", task2?.fileName)
            assertNull(task2?.totalBytes)

            val task3 = tasksByUri[fallbackDefaultUri.toString()]
            assertNotNull(task3)
            assertEquals("Video", task3?.fileName)
        } finally {
            store.clear()
        }
    }
}
