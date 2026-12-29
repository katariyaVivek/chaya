package com.chaya.app.downloads

import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.AccessibilityManager
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.chaya.app.ChayaApplication
import com.chaya.app.download.DownloadRequest
import com.chaya.app.subtitles.SubtitlePipeline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * Verifies the undo-delete lifecycle owned by [DownloadsViewModel] and wired by [DownloadsScreen]:
 * fallback timeout commits, Undo cancellation, rapid sequential deletes, composition exit on
 * forward navigation/rotation, and [ViewModel.onCleared] flushing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class DownloadsViewModelDeleteTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ChayaApplication
        get() = RuntimeEnvironment.getApplication() as ChayaApplication

    @Before
    fun setUp() {
        clearDownloads()
    }

    @After
    fun tearDown() {
        clearDownloads()
    }

    private fun clearDownloads() {
        runBlocking {
            app.downloadManager.restored.first { it }
            app.downloadManager.downloads.value.map { it.id }.forEach(app.downloadManager::deleteTask)
            app.downloadManager.drainBackgroundWork()
        }
    }

    private fun createViewModel(
        undoTimeoutMs: Long = 5_000L,
        deleted: MutableList<Long> = mutableListOf(),
    ): Pair<DownloadsViewModel, ViewModelStore> {
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                DownloadsViewModel(
                    application = app,
                    undoTimeoutMs = undoTimeoutMs,
                    deleteAction = { deleted += it },
                ) as T
        }
        val vm = ViewModelProvider(store, factory)[DownloadsViewModel::class.java]
        return vm to store
    }

    @Test
    fun `scheduleDelete hides immediately and commits once after the undo timeout`() {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        val deleted = mutableListOf<Long>()
        val (vm, store) = createViewModel(undoTimeoutMs = 5_000L, deleted = deleted)
        try {
            vm.scheduleDelete(listOf(101L))
            dispatcher.scheduler.runCurrent()

            assertEquals(setOf(101L), vm.pendingDeletes.value)
            assertTrue(deleted.isEmpty())

            dispatcher.scheduler.advanceTimeBy(4_999L)
            dispatcher.scheduler.runCurrent()
            assertEquals(setOf(101L), vm.pendingDeletes.value)
            assertTrue(deleted.isEmpty())

            dispatcher.scheduler.advanceTimeBy(1L)
            dispatcher.scheduler.runCurrent()
            assertTrue(vm.pendingDeletes.value.isEmpty())
            assertEquals(listOf(101L), deleted)

            // Subsequent commit/clear does not double-delete.
            vm.commitDelete(101L)
            vm.commitPendingDeletes()
            store.clear()
            assertEquals(listOf(101L), deleted)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `the fallback waits for an Undo that stays on screen longer`() {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        val deleted = mutableListOf<Long>()
        val (vm, store) = createViewModel(undoTimeoutMs = 5_000L, deleted = deleted)
        try {
            vm.scheduleDelete(listOf(111L), undoShownForMs = 30_000L)
            // TalkBack on older phones leaves Undo up until it is dismissed
            vm.scheduleDelete(listOf(112L), undoShownForMs = Long.MAX_VALUE)
            dispatcher.scheduler.advanceTimeBy(30_000L)
            dispatcher.scheduler.runCurrent()
            assertTrue("deleted while Undo was still offered", deleted.isEmpty())

            dispatcher.scheduler.advanceTimeBy(1_000L)
            dispatcher.scheduler.runCurrent()
            assertEquals(listOf(111L), deleted)
            assertEquals(setOf(112L), vm.pendingDeletes.value)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `Undo still works after the usual time when the phone gives more time to take action`() {
        val taskId = runBlocking {
            app.downloadManager.addOwnVideo("content://test/slow-undo", "Slow Clip.mp4", "video/mp4", 1024L)
        }
        val deleted = mutableListOf<Long>()
        val (vm, store) = createViewModel(undoTimeoutMs = 5_000L, deleted = deleted)
        vm.setGrid(false)
        val moreTime = object : AccessibilityManager {
            override fun calculateRecommendedTimeoutMillis(
                originalTimeoutMillis: Long,
                containsIcons: Boolean,
                containsText: Boolean,
                containsControls: Boolean
            ): Long = 120_000L
        }
        try {
            composeRule.setContent {
                CompositionLocalProvider(LocalAccessibilityManager provides moreTime) {
                    DownloadsScreen(onPlay = {}, viewModel = vm)
                }
            }
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("Slow Clip").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onAllNodesWithContentDescription("More actions")[0].performClick()
            composeRule.onNodeWithText("Delete").performClick()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("Undo").fetchSemanticsNodes().isNotEmpty()
            }

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
            assertTrue("deleted while Undo was still offered", deleted.isEmpty())

            composeRule.onNodeWithText("Undo").performClick()
            composeRule.waitForIdle()
            assertFalse(taskId in vm.pendingDeletes.value)
            assertTrue(deleted.isEmpty())
        } finally {
            store.clear()
        }
    }

    @Test
    fun `undoDelete restores item and cancels timer so deleteTask never runs`() {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        val deleted = mutableListOf<Long>()
        val (vm, store) = createViewModel(undoTimeoutMs = 5_000L, deleted = deleted)
        try {
            vm.scheduleDelete(listOf(202L))
            dispatcher.scheduler.runCurrent()
            assertEquals(setOf(202L), vm.pendingDeletes.value)

            dispatcher.scheduler.advanceTimeBy(1_000L)
            vm.undoDelete(202L)
            dispatcher.scheduler.runCurrent()

            assertTrue(vm.pendingDeletes.value.isEmpty())
            assertTrue(deleted.isEmpty())

            // Re-scheduling before the original timer would have fired must not commit early.
            dispatcher.scheduler.advanceTimeBy(3_000L)
            vm.scheduleDelete(listOf(202L))
            dispatcher.scheduler.runCurrent()
            dispatcher.scheduler.advanceTimeBy(2_000L)
            dispatcher.scheduler.runCurrent()
            assertEquals(setOf(202L), vm.pendingDeletes.value)
            assertTrue(deleted.isEmpty())

            // Undo again and advance well past all deadlines: deleteTask must never run.
            vm.undoDelete(202L)
            dispatcher.scheduler.runCurrent()
            dispatcher.scheduler.advanceTimeBy(10_000L)
            dispatcher.scheduler.runCurrent()
            store.clear()
            assertTrue(vm.pendingDeletes.value.isEmpty())
            assertTrue(deleted.isEmpty())
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `onCleared flushes pending deletes once and cancels timers`() {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        val deleted = mutableListOf<Long>()
        val (vm, store) = createViewModel(undoTimeoutMs = 5_000L, deleted = deleted)
        try {
            vm.scheduleDelete(listOf(301L, 302L))
            dispatcher.scheduler.runCurrent()
            assertEquals(setOf(301L, 302L), vm.pendingDeletes.value)
            assertTrue(deleted.isEmpty())

            store.clear()
            assertTrue(vm.pendingDeletes.value.isEmpty())
            assertEquals(setOf(301L, 302L), deleted.toSet())
            assertEquals(2, deleted.size)

            dispatcher.scheduler.advanceTimeBy(10_000L)
            dispatcher.scheduler.runCurrent()
            assertEquals(2, deleted.size)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `leaving DownloadsScreen composition commits pending deletes while ViewModel stays alive`() {
        val taskId = runBlocking {
            app.downloadManager.addOwnVideo("content://test/nav-clip", "Nav Clip.mp4", "video/mp4", 1024L)
        }
        val deleted = mutableListOf<Long>()
        val (vm, store) = createViewModel(undoTimeoutMs = 30_000L, deleted = deleted)
        vm.setGrid(false)

        var onDownloads by mutableStateOf(true)
        try {
            composeRule.setContent {
                if (onDownloads) {
                    DownloadsScreen(onPlay = {}, viewModel = vm)
                }
            }

            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("Nav Clip").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onAllNodesWithContentDescription("More actions")[0].performClick()
            composeRule.onNodeWithText("Delete").performClick()

            composeRule.waitUntil(5_000) {
                taskId in vm.pendingDeletes.value &&
                    composeRule.onAllNodesWithText("Undo").fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(deleted.isEmpty())

            // Simulate forward navigation to a viewer/Settings or rotation where DownloadsScreen leaves composition
            // while DownloadsViewModel remains alive on the back stack.
            composeRule.runOnIdle { onDownloads = false }
            composeRule.waitForIdle()

            assertFalse(taskId in vm.pendingDeletes.value)
            assertEquals(listOf(taskId), deleted)

            // Later clearing the ViewModel must not double-delete.
            store.clear()
            assertEquals(listOf(taskId), deleted)
        } finally {
            store.clear()
        }
    }

    @Test
    fun `rapid second delete commits first batch immediately and gives second batch a full Undo window`() {
        val (firstId, secondId) = runBlocking {
            val a = app.downloadManager.addOwnVideo("content://test/rapid-1", "First Clip.mp4", "video/mp4", 1024L)
            val b = app.downloadManager.addOwnVideo("content://test/rapid-2", "Second Clip.mp4", "video/mp4", 2048L)
            a to b
        }
        val deleted = mutableListOf<Long>()
        val (vm, store) = createViewModel(undoTimeoutMs = 30_000L, deleted = deleted)
        vm.setGrid(false)

        try {
            composeRule.setContent {
                DownloadsScreen(onPlay = {}, viewModel = vm)
            }

            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithContentDescription("More actions").fetchSemanticsNodes().size >= 2
            }

            // Delete the top visible item first.
            composeRule.onAllNodesWithContentDescription("More actions")[0].performClick()
            composeRule.onNodeWithText("Delete").performClick()
            composeRule.waitUntil(5_000) {
                vm.pendingDeletes.value.size == 1 &&
                    composeRule.onAllNodesWithText("Undo").fetchSemanticsNodes().isNotEmpty()
            }
            val firstDeletedId = vm.pendingDeletes.value.single()
            assertTrue(firstDeletedId == firstId || firstDeletedId == secondId)
            assertTrue(deleted.isEmpty())

            // Immediately delete the remaining item while the first snackbar is still showing.
            composeRule.onAllNodesWithContentDescription("More actions")[0].performClick()
            composeRule.onNodeWithText("Delete").performClick()
            composeRule.waitForIdle()

            // Dismissing the first snackbar commits the first batch right away without waiting for SnackbarDuration.Short.
            assertEquals(listOf(firstDeletedId), deleted)
            assertEquals(1, vm.pendingDeletes.value.size)
            val secondPendingId = vm.pendingDeletes.value.single()
            assertTrue(secondPendingId != firstDeletedId)
            assertTrue(composeRule.onAllNodesWithText("Undo").fetchSemanticsNodes().isNotEmpty())

            // Tapping Undo restores the second item without deleting it; the first stays deleted.
            composeRule.onNodeWithText("Undo").performClick()
            composeRule.waitForIdle()
            assertTrue(vm.pendingDeletes.value.isEmpty())
            assertEquals(listOf(firstDeletedId), deleted)
        } finally {
            store.clear()
        }
    }

    @Test
    fun `delete, commitDelete, and commitPendingDeletes stop active subtitle pipelines`() {
        val stopped = mutableListOf<Long>()
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                DownloadsViewModel(
                    application = app,
                    undoTimeoutMs = 30_000L,
                    deleteAction = null,
                    stopPipelineAction = { stopped += it },
                ) as T
        }
        val vm = ViewModelProvider(store, factory)[DownloadsViewModel::class.java]
        try {
            val (id1, id2, id3, plainId) = runBlocking {
                fun startWithPipeline(name: String) {
                    app.downloadManager.startDownload(
                        DownloadRequest(
                            url = "https://127.0.0.1:1/$name",
                            fileName = name,
                            mimeType = "video/mp4",
                            title = name,
                            subtitlePipeline = SubtitlePipeline.requested(true, "es"),
                        ),
                    )
                }
                startWithPipeline("pipe-1.mp4")
                startWithPipeline("pipe-2.mp4")
                startWithPipeline("pipe-3.mp4")
                val plain = app.downloadManager.addOwnVideo("content://test/plain-video", "Plain.mp4", "video/mp4", 512L)
                val tasks = app.downloadManager.downloads.first { list ->
                    list.count { it.subtitlePipeline != null } == 3 && list.any { it.id == plain }
                }
                val pipelineIds = tasks.filter { it.subtitlePipeline != null }.map { it.id }
                listOf(pipelineIds[0], pipelineIds[1], pipelineIds[2], plain)
            }

            vm.delete(id1)
            assertEquals(listOf(id1), stopped)

            vm.scheduleDelete(listOf(id2))
            vm.commitDelete(id2)
            assertEquals(listOf(id1, id2), stopped)

            vm.scheduleDelete(listOf(id3))
            vm.commitPendingDeletes()
            assertEquals(listOf(id1, id2, id3), stopped)

            // Deleting a download with no subtitle pipeline or active speech/translation work does not stop anything.
            vm.delete(plainId)
            assertEquals(listOf(id1, id2, id3), stopped)
        } finally {
            store.clear()
        }
    }
}
