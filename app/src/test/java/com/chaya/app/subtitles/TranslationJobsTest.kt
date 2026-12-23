package com.chaya.app.subtitles

import com.chaya.app.ai.AiClient
import com.chaya.app.ai.AiError
import com.chaya.app.ai.AiResult
import com.chaya.app.ai.AiSettings
import com.chaya.app.ai.Endpoint
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.speech.Engine
import com.chaya.app.speech.Making
import com.chaya.app.speech.SpeechModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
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
class TranslationJobsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val sampleSubtitles = SavedSubtitles(
        language = "en",
        lines = listOf(
            SubtitleLine(0L, 1_000L, "Hello"),
            SubtitleLine(1_000L, 2_000L, "World"),
        ),
    )

    private val defaultSettings = AiSettings(service = "groq", model = "llama")
    private val defaultEndpoint: Endpoint =
        (Endpoint.of(AiSettings(service = "openai", address = "http://localhost/v1", model = "m"), "k") as AiResult.Done).value

    @Test
    fun `start completes translation, persists batches, and returns to idle`() = runTest(StandardTestDispatcher()) {
        val store = TranslationStore(folder.newFolder())
        val firstBatchGate = CompletableDeferred<Unit>()
        val jobs = TranslationJobs(
            scope = backgroundScope,
            store = store,
            subtitles = { sampleSubtitles },
            translator = Translator(AiClient()),
            settings = { defaultSettings },
            endpoint = { AiResult.Done(defaultEndpoint) },
            now = { 42L },
            translate = { _, _, done, onBatch ->
                done[0] = "Hola"
                onBatch(done.toList())
                firstBatchGate.await()
                done[1] = "Mundo"
                onBatch(done.toList())
                null
            },
        )

        jobs.start(12L, "Talk", "es")
        runCurrent()

        assertEquals(Translating.Running("es", "Groq · llama", 1, 2), jobs.state(12L))
        assertEquals(listOf("Hola", null), store.find(12L, "en", "es", "Groq · llama")?.lines)

        firstBatchGate.complete(Unit)
        runCurrent()

        assertEquals(Translating.Idle, jobs.state(12L))
        assertEquals(listOf("Hola", "Mundo"), store.find(12L, "en", "es", "Groq · llama")?.lines)
    }

    @Test
    fun `start reports failures for missing settings, endpoint error, missing subtitles, and translator error`() =
        runTest(StandardTestDispatcher()) {
            val store = TranslationStore(folder.newFolder())

            val noModel = TranslationJobs(
                scope = backgroundScope,
                store = store,
                subtitles = { sampleSubtitles },
                translator = Translator(AiClient()),
                settings = { AiSettings() },
                endpoint = { AiResult.Done(defaultEndpoint) },
            )
            noModel.start(1L, "Talk", "es")
            runCurrent()
            assertTrue(noModel.state(1L) is Translating.Failed)

            val badEndpoint = TranslationJobs(
                scope = backgroundScope,
                store = store,
                subtitles = { sampleSubtitles },
                translator = Translator(AiClient()),
                settings = { defaultSettings },
                endpoint = { AiResult.Failed(AiError.RefusedKey) },
            )
            badEndpoint.start(2L, "Talk", "es")
            runCurrent()
            assertTrue(badEndpoint.state(2L) is Translating.Failed)

            val noSubs = TranslationJobs(
                scope = backgroundScope,
                store = store,
                subtitles = { null },
                translator = Translator(AiClient()),
                settings = { defaultSettings },
                endpoint = { AiResult.Done(defaultEndpoint) },
            )
            noSubs.start(3L, "Talk", "es")
            runCurrent()
            assertEquals(Translating.Failed("This video has no subtitles to translate."), noSubs.state(3L))

            val incomplete = TranslationJobs(
                scope = backgroundScope,
                store = store,
                subtitles = { sampleSubtitles },
                translator = Translator(AiClient()),
                settings = { defaultSettings },
                endpoint = { AiResult.Done(defaultEndpoint) },
                translate = { _, _, done, onBatch ->
                    done[0] = "Hola"
                    onBatch(done.toList())
                    TranslateError.Incomplete(1)
                },
            )
            incomplete.start(4L, "Talk", "es")
            runCurrent()
            assertEquals(
                Translating.Failed("The model left out a line. Try again: what's translated is kept."),
                incomplete.state(4L),
            )
            assertEquals(listOf("Hola", null), store.find(4L, "en", "es", "Groq · llama")?.lines)
        }

    @Test
    fun `duplicate start while active is ignored`() = runTest(StandardTestDispatcher()) {
        val store = TranslationStore(folder.newFolder())
        val gate = CompletableDeferred<Unit>()
        var launches = 0
        val jobs = TranslationJobs(
            scope = backgroundScope,
            store = store,
            subtitles = { sampleSubtitles },
            translator = Translator(AiClient()),
            settings = { defaultSettings },
            endpoint = { AiResult.Done(defaultEndpoint) },
            translate = { _, _, done, onBatch ->
                launches++
                gate.await()
                done[0] = "Hola"
                done[1] = "Mundo"
                onBatch(done.toList())
                null
            },
        )

        jobs.start(12L, "Talk", "es")
        jobs.start(12L, "Talk", "es")
        runCurrent()
        jobs.start(12L, "Talk", "es")
        runCurrent()

        assertEquals(1, launches)
        assertEquals(Translating.Running("es", "Groq · llama", 0, 2), jobs.state(12L))

        gate.complete(Unit)
        runCurrent()
        assertEquals(Translating.Idle, jobs.state(12L))
    }

    @Test
    fun `standalone stop sets idle immediately and persists partial progress`() = runTest(StandardTestDispatcher()) {
        val store = TranslationStore(folder.newFolder())
        val entered = CompletableDeferred<Unit>()
        val jobs = TranslationJobs(
            scope = backgroundScope,
            store = store,
            subtitles = { sampleSubtitles },
            translator = Translator(AiClient()),
            settings = { defaultSettings },
            endpoint = { AiResult.Done(defaultEndpoint) },
            translate = { _, _, done, _ ->
                // Mutate done without calling onBatch to verify CancellationException handler persists partial progress.
                done[0] = "Hola"
                entered.complete(Unit)
                CompletableDeferred<Unit>().await()
                null
            },
        )

        jobs.start(12L, "Talk", "es")
        runCurrent()
        assertTrue(entered.isCompleted)
        assertEquals(Translating.Running("es", "Groq · llama", 0, 2), jobs.state(12L))

        jobs.stop(12L)
        assertEquals("stop transitions to Idle synchronously", Translating.Idle, jobs.state(12L))

        runCurrent()
        assertEquals(Translating.Idle, jobs.state(12L))
        assertEquals(listOf("Hola", null), store.find(12L, "en", "es", "Groq · llama")?.lines)
    }

    @Test
    fun `stop followed immediately by start keeps restarted run active while cancelled run unwinds`() =
        runTest(StandardTestDispatcher()) {
            val store = TranslationStore(folder.newFolder())
            val run1Entered = CompletableDeferred<Unit>()
            val run1ReleaseCancel = CompletableDeferred<Unit>()
            val run2Entered = CompletableDeferred<Unit>()
            val run2Finish = CompletableDeferred<Unit>()
            var calls = 0

            val jobs = TranslationJobs(
                scope = backgroundScope,
                store = store,
                subtitles = { sampleSubtitles },
                translator = Translator(AiClient()),
                settings = { defaultSettings },
                endpoint = { AiResult.Done(defaultEndpoint) },
                translate = { _, _, done, onBatch ->
                    val call = ++calls
                    if (call == 1) {
                        done[0] = "STALE 1"
                        onBatch(done.toList())
                        run1Entered.complete(Unit)
                        try {
                            CompletableDeferred<Unit>().await()
                        } finally {
                            withContext(NonCancellable) {
                                run1ReleaseCancel.await()
                                done[1] = "STALE 2"
                            }
                        }
                        null
                    } else {
                        done[0] = "FRESH 1"
                        onBatch(done.toList())
                        run2Entered.complete(Unit)
                        run2Finish.await()
                        done[1] = "FRESH 2"
                        onBatch(done.toList())
                        null
                    }
                },
            )

            jobs.start(12L, "Talk", "es")
            runCurrent()
            assertTrue(run1Entered.isCompleted)
            assertEquals(Translating.Running("es", "Groq · llama", 1, 2), jobs.state(12L))

            jobs.stop(12L)
            assertEquals(Translating.Idle, jobs.state(12L))

            jobs.start(12L, "Talk", "es")
            runCurrent()
            assertTrue(run2Entered.isCompleted)
            assertEquals(Translating.Running("es", "Groq · llama", 1, 2), jobs.state(12L))

            // Let the cancelled first run finish unwinding after the second run is already active.
            run1ReleaseCancel.complete(Unit)
            runCurrent()

            assertEquals(
                "cancelled first run must not overwrite restarted run state",
                Translating.Running("es", "Groq · llama", 1, 2),
                jobs.state(12L),
            )
            assertEquals(
                "cancelled first run must not overwrite restarted run's persisted lines",
                listOf("FRESH 1", null),
                store.find(12L, "en", "es", "Groq · llama")?.lines,
            )

            run2Finish.complete(Unit)
            runCurrent()

            assertEquals(Translating.Idle, jobs.state(12L))
            assertEquals(listOf("FRESH 1", "FRESH 2"), store.find(12L, "en", "es", "Groq · llama")?.lines)
        }

    @Test
    fun `coordinator stop and immediate retry with real TranslationJobs stays TRANSLATING until active run finishes`() =
        runTest(StandardTestDispatcher()) {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = TranslationStore(folder.newFolder())
            val run1Entered = CompletableDeferred<Unit>()
            val run1ReleaseCancel = CompletableDeferred<Unit>()
            val run2Entered = CompletableDeferred<Unit>()
            val run2Finish = CompletableDeferred<Unit>()
            var calls = 0

            val translationJobs = TranslationJobs(
                scope = backgroundScope,
                store = store,
                subtitles = { sampleSubtitles },
                translator = Translator(AiClient()),
                settings = { defaultSettings },
                endpoint = { AiResult.Done(defaultEndpoint) },
                translate = { _, _, done, onBatch ->
                    val call = ++calls
                    if (call == 1) {
                        done[0] = "STALE 1"
                        onBatch(done.toList())
                        run1Entered.complete(Unit)
                        try {
                            CompletableDeferred<Unit>().await()
                        } finally {
                            withContext(NonCancellable) {
                                run1ReleaseCancel.await()
                            }
                        }
                        null
                    } else {
                        done[0] = "FRESH 1"
                        onBatch(done.toList())
                        run2Entered.complete(Unit)
                        run2Finish.await()
                        done[1] = "FRESH 2"
                        onBatch(done.toList())
                        null
                    }
                },
            )

            val downloads = MutableStateFlow(
                listOf(
                    DownloadTask(
                        id = 7L,
                        url = "https://example.com/video.mp4",
                        pageUrl = "https://example.com/watch?v=7",
                        fileName = "video.mp4",
                        mimeType = "video/mp4",
                        title = "Demo Video",
                        state = DownloadState.COMPLETED,
                        subtitlePipeline = SubtitlePipeline.requested(makeSubtitles = false, targetLanguage = "es"),
                    ),
                ),
            )
            val speechStates = MutableStateFlow<Map<Long, Making>>(emptyMap())

            val coordinator = SubtitlePipelineCoordinator(
                scope = backgroundScope,
                downloads = downloads,
                speechStates = { speechStates },
                translationStates = { translationJobs.states },
                loadSubtitles = { sampleSubtitles },
                startSpeech = { _, _, _ -> },
                stopSpeech = {},
                startTranslation = { id, title, to -> translationJobs.start(id, title, to) },
                stopTranslation = { id -> translationJobs.stop(id) },
                updatePipeline = { id, transform ->
                    downloads.value = downloads.value.map { t ->
                        if (t.id == id && t.subtitlePipeline != null) t.copy(subtitlePipeline = transform(t.subtitlePipeline)) else t
                    }
                },
                defaultEngine = { Engine.OnPhone(SpeechModel.TINY) },
                durationMs = { 10_000L },
                ioDispatcher = dispatcher,
            )

            coordinator.start()
            runCurrent()
            assertTrue(run1Entered.isCompleted)
            assertEquals(SubtitlePipelineStage.TRANSLATING, downloads.value.single().subtitlePipeline?.stage)

            coordinator.stop(7L)
            assertEquals(SubtitlePipelineStage.STOPPED, downloads.value.single().subtitlePipeline?.stage)
            assertEquals(Translating.Idle, translationJobs.state(7L))

            coordinator.retry(7L)
            runCurrent()
            assertTrue(run2Entered.isCompleted)
            assertEquals(SubtitlePipelineStage.TRANSLATING, downloads.value.single().subtitlePipeline?.stage)
            assertEquals(Translating.Running("es", "Groq · llama", 1, 2), translationJobs.state(7L))

            // Unwind the cancelled first translation coroutine while the retried translation is still running.
            run1ReleaseCancel.complete(Unit)
            runCurrent()

            assertEquals(
                "pipeline must remain TRANSLATING while restarted translation is still active",
                SubtitlePipelineStage.TRANSLATING,
                downloads.value.single().subtitlePipeline?.stage,
            )
            assertEquals(Translating.Running("es", "Groq · llama", 1, 2), translationJobs.state(7L))

            run2Finish.complete(Unit)
            runCurrent()

            assertEquals(SubtitlePipelineStage.DONE, downloads.value.single().subtitlePipeline?.stage)
            assertEquals(Translating.Idle, translationJobs.state(7L))
            assertEquals(listOf("FRESH 1", "FRESH 2"), store.find(7L, "en", "es", "Groq · llama")?.lines)
        }

    @Test
    fun `start, batch saves, failure, resume, cancellation, and reload all preserve TranslationPlace INSTEAD`() =
        runTest(StandardTestDispatcher()) {
            val dir = folder.newFolder()
            val store = TranslationStore(dir)
            // Start with an existing version and user-chosen replacement mode.
            store.keep(12L, Translation("en", "fr", "Groq · llama", 1L, listOf("Bonjour", "Monde")))
            assertEquals(TranslationPlace.INSTEAD, store.place(12L, TranslationPlace.INSTEAD).place)

            // 1. First start on a new language: initial save, batch save, and failure must preserve INSTEAD.
            val batchGate = CompletableDeferred<Unit>()
            var attempt = 0
            val jobs = TranslationJobs(
                scope = backgroundScope,
                store = store,
                subtitles = { sampleSubtitles },
                translator = Translator(AiClient()),
                settings = { defaultSettings },
                endpoint = { AiResult.Done(defaultEndpoint) },
                now = { 100L },
                translate = { _, _, done, onBatch ->
                    when (++attempt) {
                        1 -> {
                            done[0] = "Hola"
                            onBatch(done.toList())
                            batchGate.await()
                            TranslateError.Incomplete(1)
                        }
                        2 -> {
                            done[1] = "Mundo"
                            onBatch(done.toList())
                            null
                        }
                        else -> {
                            done[0] = "Hallo"
                            batchGate.await()
                            null
                        }
                    }
                },
            )

            jobs.start(12L, "Talk", "es")
            runCurrent()
            assertEquals("first batch save keeps INSTEAD", TranslationPlace.INSTEAD, store.load(12L).place)
            assertEquals("reload after batch save keeps INSTEAD", TranslationPlace.INSTEAD, TranslationStore(dir).load(12L).place)

            batchGate.complete(Unit)
            runCurrent()
            assertTrue(jobs.state(12L) is Translating.Failed)
            assertEquals("failure save keeps INSTEAD", TranslationPlace.INSTEAD, store.load(12L).place)
            assertEquals("reload after failure keeps INSTEAD", TranslationPlace.INSTEAD, TranslationStore(dir).load(12L).place)

            // 2. Resume / Try again after failure: preserves INSTEAD through completion and reload.
            jobs.start(12L, "Talk", "es")
            runCurrent()
            assertEquals(Translating.Idle, jobs.state(12L))
            assertEquals(listOf("Hola", "Mundo"), store.find(12L, "en", "es", "Groq · llama")?.lines)
            assertEquals("resume completion keeps INSTEAD", TranslationPlace.INSTEAD, store.load(12L).place)
            assertEquals("reload after resume keeps INSTEAD", TranslationPlace.INSTEAD, TranslationStore(dir).load(12L).place)

            // 3. Cancellation / stop: persists partial progress and preserves INSTEAD on cancel and reload.
            val cancelEntered = CompletableDeferred<Unit>()
            val stopJobs = TranslationJobs(
                scope = backgroundScope,
                store = store,
                subtitles = { sampleSubtitles },
                translator = Translator(AiClient()),
                settings = { defaultSettings },
                endpoint = { AiResult.Done(defaultEndpoint) },
                now = { 200L },
                translate = { _, _, done, _ ->
                    done[0] = "Hallo"
                    cancelEntered.complete(Unit)
                    CompletableDeferred<Unit>().await()
                    null
                },
            )
            stopJobs.start(12L, "Talk", "de")
            runCurrent()
            assertTrue(cancelEntered.isCompleted)
            assertEquals("initial save on start keeps INSTEAD", TranslationPlace.INSTEAD, store.load(12L).place)

            stopJobs.stop(12L)
            runCurrent()
            assertEquals(Translating.Idle, stopJobs.state(12L))
            assertEquals(listOf("Hallo", null), store.find(12L, "en", "de", "Groq · llama")?.lines)
            assertEquals("cancellation save keeps INSTEAD", TranslationPlace.INSTEAD, store.load(12L).place)
            assertEquals("reload after cancellation keeps INSTEAD", TranslationPlace.INSTEAD, TranslationStore(dir).load(12L).place)
        }
}
