package com.chaya.app.subtitles

import com.chaya.app.ai.AiClient
import com.chaya.app.ai.AiError
import com.chaya.app.ai.AiResult
import com.chaya.app.ai.AiSettings
import com.chaya.app.ai.Endpoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HighlightJobsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val sampleSubtitles = SavedSubtitles(
        language = "en",
        lines = listOf(
            SubtitleLine(0L, 5_000L, "First line"),
            SubtitleLine(5_000L, 10_000L, "Second line"),
        ),
    )

    private val defaultSettings = AiSettings(service = "groq", model = "llama")
    private val defaultEndpoint: Endpoint =
        (Endpoint.of(AiSettings(service = "openai", address = "http://localhost/v1", model = "m"), "k") as AiResult.Done).value

    private val highlightA = Highlight("Opening claim", "Clear thesis.", 0, 0, 0L, 5_000L)
    private val highlightB = Highlight("Key twist", "Changes direction.", 1, 1, 5_000L, 10_000L)

    @Test
    fun `start finds highlights, saves them, and returns to idle`() = runTest(StandardTestDispatcher()) {
        val store = HighlightStore(folder.newFolder())
        val gate = CompletableDeferred<AiResult<List<Highlight>>>()
        val jobs = HighlightJobs(
            scope = backgroundScope,
            store = store,
            subtitles = { sampleSubtitles },
            finder = HighlightFinder(AiClient()),
            settings = { defaultSettings },
            endpoint = { AiResult.Done(defaultEndpoint) },
            now = { 99L },
            find = { _, _, _, _ -> gate.await() },
        )

        jobs.start(12L, "Talk", 3)
        runCurrent()
        assertEquals(Finding.Running, jobs.state(12L))

        gate.complete(AiResult.Done(listOf(highlightA)))
        runCurrent()

        assertEquals(Finding.Idle, jobs.state(12L))
        assertEquals(
            FoundHighlights("en", "Groq · llama", 99L, listOf(highlightA)),
            store.load(12L),
        )
    }

    @Test
    fun `duplicate start while active is ignored`() = runTest(StandardTestDispatcher()) {
        val store = HighlightStore(folder.newFolder())
        val gate = CompletableDeferred<AiResult<List<Highlight>>>()
        var calls = 0
        val jobs = HighlightJobs(
            scope = backgroundScope,
            store = store,
            subtitles = { sampleSubtitles },
            finder = HighlightFinder(AiClient()),
            settings = { defaultSettings },
            endpoint = { AiResult.Done(defaultEndpoint) },
            find = { _, _, _, _ ->
                calls++
                gate.await()
            },
        )

        jobs.start(12L, "Talk", 3)
        jobs.start(12L, "Talk", 5)
        runCurrent()
        jobs.start(12L, "Talk", 7)
        runCurrent()

        assertEquals(1, calls)
        assertEquals(Finding.Running, jobs.state(12L))

        gate.complete(AiResult.Done(listOf(highlightA)))
        runCurrent()
        assertEquals(Finding.Idle, jobs.state(12L))
    }

    @Test
    fun `start reports failures for missing setup, endpoint error, missing subtitles, empty list, and finder error`() =
        runTest(StandardTestDispatcher()) {
            val store = HighlightStore(folder.newFolder())

            val noModel = HighlightJobs(
                scope = backgroundScope,
                store = store,
                subtitles = { sampleSubtitles },
                finder = HighlightFinder(AiClient()),
                settings = { AiSettings() },
                endpoint = { AiResult.Done(defaultEndpoint) },
            )
            noModel.start(1L, "Talk", 3)
            runCurrent()
            assertTrue(noModel.state(1L) is Finding.Failed)

            val badEndpoint = HighlightJobs(
                scope = backgroundScope,
                store = store,
                subtitles = { sampleSubtitles },
                finder = HighlightFinder(AiClient()),
                settings = { defaultSettings },
                endpoint = { AiResult.Failed(AiError.RefusedKey) },
            )
            badEndpoint.start(2L, "Talk", 3)
            runCurrent()
            assertTrue(badEndpoint.state(2L) is Finding.Failed)

            val noSubs = HighlightJobs(
                scope = backgroundScope,
                store = store,
                subtitles = { null },
                finder = HighlightFinder(AiClient()),
                settings = { defaultSettings },
                endpoint = { AiResult.Done(defaultEndpoint) },
            )
            noSubs.start(3L, "Talk", 3)
            runCurrent()
            assertEquals(Finding.Failed("This video has no subtitles to find highlights in."), noSubs.state(3L))

            val emptyResult = HighlightJobs(
                scope = backgroundScope,
                store = store,
                subtitles = { sampleSubtitles },
                finder = HighlightFinder(AiClient()),
                settings = { defaultSettings },
                endpoint = { AiResult.Done(defaultEndpoint) },
                find = { _, _, _, _ -> AiResult.Done(emptyList()) },
            )
            emptyResult.start(4L, "Talk", 3)
            runCurrent()
            assertEquals(Finding.Failed("The model found no highlights. Try another model."), emptyResult.state(4L))
            assertNull(store.load(4L))

            val failedResult = HighlightJobs(
                scope = backgroundScope,
                store = store,
                subtitles = { sampleSubtitles },
                finder = HighlightFinder(AiClient()),
                settings = { defaultSettings },
                endpoint = { AiResult.Done(defaultEndpoint) },
                find = { _, _, _, _ -> AiResult.Failed(AiError.NotJson) },
            )
            failedResult.start(5L, "Talk", 3)
            runCurrent()
            assertTrue(failedResult.state(5L) is Finding.Failed)
            assertNull(store.load(5L))
        }

    @Test
    fun `standalone stop sets idle immediately and saves nothing`() = runTest(StandardTestDispatcher()) {
        val store = HighlightStore(folder.newFolder())
        val entered = CompletableDeferred<Unit>()
        val jobs = HighlightJobs(
            scope = backgroundScope,
            store = store,
            subtitles = { sampleSubtitles },
            finder = HighlightFinder(AiClient()),
            settings = { defaultSettings },
            endpoint = { AiResult.Done(defaultEndpoint) },
            find = { _, _, _, _ ->
                entered.complete(Unit)
                CompletableDeferred<AiResult<List<Highlight>>>().await()
            },
        )

        jobs.start(12L, "Talk", 3)
        runCurrent()
        assertTrue(entered.isCompleted)
        assertEquals(Finding.Running, jobs.state(12L))

        jobs.stop(12L)
        assertEquals(Finding.Idle, jobs.state(12L))

        runCurrent()
        assertEquals(Finding.Idle, jobs.state(12L))
        assertNull(store.load(12L))
    }

    @Test
    fun `stop followed immediately by start keeps restarted run active while cancelled run unwinds`() =
        runTest(StandardTestDispatcher()) {
            val store = HighlightStore(folder.newFolder())
            val run1Entered = CompletableDeferred<Unit>()
            val run1ReleaseCancel = CompletableDeferred<Unit>()
            val run2Entered = CompletableDeferred<Unit>()
            val run2Result = CompletableDeferred<AiResult<List<Highlight>>>()
            var calls = 0

            val jobs = HighlightJobs(
                scope = backgroundScope,
                store = store,
                subtitles = { sampleSubtitles },
                finder = HighlightFinder(AiClient()),
                settings = { defaultSettings },
                endpoint = { AiResult.Done(defaultEndpoint) },
                now = { 200L },
                find = { _, _, _, _ ->
                    val call = ++calls
                    if (call == 1) {
                        run1Entered.complete(Unit)
                        try {
                            CompletableDeferred<AiResult<List<Highlight>>>().await()
                        } finally {
                            withContext(NonCancellable) {
                                run1ReleaseCancel.await()
                            }
                        }
                    } else {
                        run2Entered.complete(Unit)
                        run2Result.await()
                    }
                },
            )

            jobs.start(12L, "Talk", 3)
            runCurrent()
            assertTrue(run1Entered.isCompleted)
            assertEquals(Finding.Running, jobs.state(12L))

            jobs.stop(12L)
            assertEquals(Finding.Idle, jobs.state(12L))

            jobs.start(12L, "Talk", 5)
            runCurrent()
            assertTrue(run2Entered.isCompleted)
            assertEquals(Finding.Running, jobs.state(12L))

            // Let the cancelled first run finish unwinding after the second run is active.
            run1ReleaseCancel.complete(Unit)
            runCurrent()

            assertEquals(
                "cancelled first run must not overwrite restarted run state",
                Finding.Running,
                jobs.state(12L),
            )

            run2Result.complete(AiResult.Done(listOf(highlightB)))
            runCurrent()

            assertEquals(Finding.Idle, jobs.state(12L))
            assertEquals(listOf(highlightB), store.load(12L)?.items)
        }

    @Test
    fun `superseded run returning highlights never persists to store or overwrites active run`() =
        runTest(StandardTestDispatcher()) {
            val store = HighlightStore(folder.newFolder())
            val run1Entered = CompletableDeferred<Unit>()
            val run1Result = CompletableDeferred<AiResult<List<Highlight>>>()
            val run2Entered = CompletableDeferred<Unit>()
            val run2Result = CompletableDeferred<AiResult<List<Highlight>>>()
            var calls = 0

            val jobs = HighlightJobs(
                scope = backgroundScope,
                store = store,
                subtitles = { sampleSubtitles },
                finder = HighlightFinder(AiClient()),
                settings = { defaultSettings },
                endpoint = { AiResult.Done(defaultEndpoint) },
                now = { 300L },
                find = { _, _, _, _ ->
                    val call = ++calls
                    if (call == 1) {
                        run1Entered.complete(Unit)
                        withContext(NonCancellable) { run1Result.await() }
                    } else {
                        run2Entered.complete(Unit)
                        run2Result.await()
                    }
                },
            )

            jobs.start(12L, "Talk", 3)
            runCurrent()
            assertTrue(run1Entered.isCompleted)

            jobs.stop(12L)
            jobs.start(12L, "Talk", 5)
            runCurrent()
            assertTrue(run2Entered.isCompleted)
            assertEquals(Finding.Running, jobs.state(12L))

            // Superseded first run completes with a result while second run is still active.
            run1Result.complete(AiResult.Done(listOf(highlightA)))
            runCurrent()

            assertNull("superseded run must never persist highlights", store.load(12L))
            assertEquals(Finding.Running, jobs.state(12L))

            run2Result.complete(AiResult.Done(listOf(highlightB)))
            runCurrent()

            assertEquals(Finding.Idle, jobs.state(12L))
            assertEquals(listOf(highlightB), store.load(12L)?.items)
        }
}
