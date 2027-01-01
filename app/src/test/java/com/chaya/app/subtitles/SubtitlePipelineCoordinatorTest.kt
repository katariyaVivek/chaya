package com.chaya.app.subtitles

import com.chaya.app.download.ARCHIVE_SCHEME
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.speech.Engine
import com.chaya.app.speech.Making
import com.chaya.app.speech.SpeechModel
import com.chaya.app.speech.SpeechModels
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class SubtitlePipelineCoordinatorTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun task(
        id: Long = 1L,
        state: DownloadState = DownloadState.COMPLETED,
        mimeType: String? = "video/mp4",
        pipeline: SubtitlePipeline? = null,
        url: String = "https://example.com/video.mp4",
    ) = DownloadTask(
        id = id,
        url = url,
        pageUrl = "https://example.com/watch?v=1",
        fileName = "video.mp4",
        mimeType = mimeType,
        title = "Demo Video",
        state = state,
        subtitlePipeline = pipeline,
    )

    private fun writeSparseModel(dir: File, model: SpeechModel) {
        for (modelFile in model.files) {
            val target = if (model.folder.isEmpty()) {
                File(dir, modelFile.name)
            } else {
                File(dir, "${model.folder}/${modelFile.name}")
            }
            target.parentFile?.mkdirs()
            RandomAccessFile(target, "rw").use { it.setLength(modelFile.size) }
        }
    }

    // ---- Pure state machine tests ---- //

    @Test
    fun `make and translate with no subtitles starts transcription`() {
        val plan = SubtitlePipeline(makeSubtitles = true, targetLanguage = "es")
        assertEquals(
            SubtitlePipelineAction.Transcribe,
            nextPipelineAction(plan, hasSubtitles = false, sourceLanguage = null),
        )
    }

    @Test
    fun `existing subtitles skips transcription and translates directly`() {
        val plan = SubtitlePipeline(makeSubtitles = true, targetLanguage = "es")
        assertEquals(
            SubtitlePipelineAction.Translate("es"),
            nextPipelineAction(plan, hasSubtitles = true, sourceLanguage = "en"),
        )
    }

    @Test
    fun `existing subtitles in target language skips both transcription and translation`() {
        val plan = SubtitlePipeline(makeSubtitles = true, targetLanguage = "en")
        assertEquals(
            SubtitlePipelineAction.Complete,
            nextPipelineAction(plan, hasSubtitles = true, sourceLanguage = "en-US"),
        )
    }

    @Test
    fun `make only with existing subtitles completes immediately`() {
        val plan = SubtitlePipeline(makeSubtitles = true, targetLanguage = null)
        assertEquals(
            SubtitlePipelineAction.Complete,
            nextPipelineAction(plan, hasSubtitles = true, sourceLanguage = "ja"),
        )
    }

    @Test
    fun `translate only without existing subtitles fails cleanly`() {
        val plan = SubtitlePipeline(makeSubtitles = false, targetLanguage = "fr")
        val action = nextPipelineAction(plan, hasSubtitles = false, sourceLanguage = null)
        assertTrue(action is SubtitlePipelineAction.Fail)
    }

    @Test
    fun `terminal stages emit nothing`() {
        for (stage in listOf(SubtitlePipelineStage.DONE, SubtitlePipelineStage.FAILED, SubtitlePipelineStage.STOPPED)) {
            val plan = SubtitlePipeline(makeSubtitles = true, targetLanguage = "es", stage = stage)
            assertEquals(
                SubtitlePipelineAction.Nothing,
                nextPipelineAction(plan, hasSubtitles = false, sourceLanguage = null),
            )
        }
    }

    @Test
    fun `pipelineCaption formats combined and single stages`() {
        assertEquals(
            "Download · Transcribe · Translate into English",
            pipelineCaption(true, "en") { pipelineLanguageName(it, Locale.ENGLISH) },
        )
        assertEquals(
            "Download · Transcribe",
            pipelineCaption(true, null) { pipelineLanguageName(it, Locale.ENGLISH) },
        )
        assertEquals(
            "Download · Translate into Spanish",
            pipelineCaption(false, "es") { pipelineLanguageName(it, Locale.ENGLISH) },
        )
        assertNull(pipelineCaption(false, null))
    }

    // ---- Coordinator end-to-end tests ---- //

    @Test
    fun `coordinator chains download to speech to translation and marks done`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val downloads = MutableStateFlow(
                listOf(task(1L, DownloadState.DOWNLOADING, pipeline = SubtitlePipeline.requested(true, "es"))),
            )
            val speechStates = MutableStateFlow<Map<Long, Making>>(emptyMap())
            val translationStates = MutableStateFlow<Map<Long, Translating>>(emptyMap())
            var savedSubs: SavedSubtitles? = null
            val speechStarted = mutableListOf<Long>()
            val translationStarted = mutableListOf<Pair<Long, String>>()

            val coordinator = SubtitlePipelineCoordinator(
                scope = backgroundScope,
                downloads = downloads,
                speechStates = { speechStates },
                translationStates = { translationStates },
                loadSubtitles = { savedSubs },
                startSpeech = { id, _, _ ->
                    speechStarted += id
                    speechStates.value = speechStates.value + (id to Making.Listening(10))
                },
                stopSpeech = { id -> speechStates.value = speechStates.value + (id to Making.Idle) },
                startTranslation = { id, _, to ->
                    translationStarted += id to to
                    translationStates.value = translationStates.value + (id to Translating.Running(to, "Test", 1, 2))
                },
                stopTranslation = { id -> translationStates.value = translationStates.value + (id to Translating.Idle) },
                updatePipeline = { id, transform ->
                    downloads.value = downloads.value.map { t ->
                        if (t.id == id && t.subtitlePipeline != null) t.copy(subtitlePipeline = transform(t.subtitlePipeline)) else t
                    }
                },
                defaultEngine = { Engine.OnPhone(SpeechModel.TINY) },
                durationMs = { 60_000L },
                ioDispatcher = dispatcher,
            )
            coordinator.start()

            // Nothing starts while still downloading.
            runCurrent()
            assertTrue(speechStarted.isEmpty())

            // Download completes -> transcription starts.
            downloads.value = downloads.value.map { it.copy(state = DownloadState.COMPLETED) }
            runCurrent()
            assertEquals(listOf(1L), speechStarted)
            assertEquals(SubtitlePipelineStage.TRANSCRIBING, downloads.value.single().subtitlePipeline?.stage)

            // Transcription finishes and writes English subtitles -> translation starts.
            savedSubs = SavedSubtitles("en", listOf(SubtitleLine(0, 1000, "Hello")))
            speechStates.value = speechStates.value + (1L to Making.Idle)
            runCurrent()
            assertEquals(listOf(1L to "es"), translationStarted)
            assertEquals(SubtitlePipelineStage.TRANSLATING, downloads.value.single().subtitlePipeline?.stage)

            // Translation finishes -> pipeline is DONE.
            translationStates.value = translationStates.value + (1L to Translating.Idle)
            runCurrent()
            assertEquals(SubtitlePipelineStage.DONE, downloads.value.single().subtitlePipeline?.stage)
        }
    }

    @Test
    fun `coordinator stops active stage and retries on demand`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val downloads = MutableStateFlow(
                listOf(task(2L, DownloadState.COMPLETED, pipeline = SubtitlePipeline.requested(true, null))),
            )
            val speechStates = MutableStateFlow<Map<Long, Making>>(emptyMap())
            val translationStates = MutableStateFlow<Map<Long, Translating>>(emptyMap())
            var speechStarts = 0
            var speechStops = 0

            val coordinator = SubtitlePipelineCoordinator(
                scope = backgroundScope,
                downloads = downloads,
                speechStates = { speechStates },
                translationStates = { translationStates },
                loadSubtitles = { null },
                startSpeech = { id, _, _ ->
                    speechStarts++
                    speechStates.value = speechStates.value + (id to Making.Listening(25))
                },
                stopSpeech = { id ->
                    speechStops++
                    speechStates.value = speechStates.value + (id to Making.Idle)
                },
                startTranslation = { _, _, _ -> },
                stopTranslation = {},
                updatePipeline = { id, transform ->
                    downloads.value = downloads.value.map { t ->
                        if (t.id == id && t.subtitlePipeline != null) t.copy(subtitlePipeline = transform(t.subtitlePipeline)) else t
                    }
                },
                defaultEngine = { Engine.OnPhone(SpeechModel.TINY) },
                durationMs = { 30_000L },
                ioDispatcher = dispatcher,
            )
            coordinator.start()
            runCurrent()
            assertEquals(1, speechStarts)

            coordinator.stop(2L)
            runCurrent()
            assertEquals(1, speechStops)
            assertEquals(SubtitlePipelineStage.STOPPED, downloads.value.single().subtitlePipeline?.stage)

            coordinator.retry(2L)
            runCurrent()
            assertEquals(2, speechStarts)
            assertEquals(SubtitlePipelineStage.TRANSCRIBING, downloads.value.single().subtitlePipeline?.stage)
        }
    }

    @Test
    fun `a start with no subtitle work asks nothing of speech or translation`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val downloads = MutableStateFlow(
                listOf(
                    task(4L, DownloadState.COMPLETED, pipeline = null),
                    task(5L, DownloadState.DOWNLOADING, pipeline = SubtitlePipeline.requested(true, null)),
                ),
            )
            var asked = 0
            val coordinator = SubtitlePipelineCoordinator(
                scope = backgroundScope,
                downloads = downloads,
                speechStates = { asked++; MutableStateFlow(emptyMap()) },
                translationStates = { asked++; MutableStateFlow(emptyMap()) },
                loadSubtitles = { null },
                startSpeech = { _, _, _ -> },
                stopSpeech = {},
                startTranslation = { _, _, _ -> },
                stopTranslation = {},
                updatePipeline = { _, _ -> },
                defaultEngine = { Engine.OnPhone(SpeechModel.TINY) },
                durationMs = { 0L },
                ioDispatcher = dispatcher,
            )
            coordinator.start()
            runCurrent()
            assertEquals(0, asked)
        }
    }

    @Test
    fun `coordinator ignores audio-only downloads`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val downloads = MutableStateFlow(
                listOf(task(3L, DownloadState.COMPLETED, mimeType = "audio/mp4", pipeline = SubtitlePipeline.requested(true, "es"))),
            )
            var speechStarts = 0
            val coordinator = SubtitlePipelineCoordinator(
                scope = backgroundScope,
                downloads = downloads,
                speechStates = { MutableStateFlow(emptyMap()) },
                translationStates = { MutableStateFlow(emptyMap()) },
                loadSubtitles = { null },
                startSpeech = { _, _, _ -> speechStarts++ },
                stopSpeech = {},
                startTranslation = { _, _, _ -> },
                stopTranslation = {},
                updatePipeline = { _, _ -> },
                defaultEngine = { Engine.OnPhone(SpeechModel.TINY) },
                durationMs = { 0L },
                ioDispatcher = dispatcher,
            )
            coordinator.start()
            runCurrent()
            assertEquals(0, speechStarts)
        }
    }

    @Test
    fun `coordinator marks pipeline failed when speech emits Making Failed`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val downloads = MutableStateFlow(
                listOf(task(10L, DownloadState.COMPLETED, pipeline = SubtitlePipeline.requested(true, "es"))),
            )
            val speechStates = MutableStateFlow<Map<Long, Making>>(emptyMap())
            val translationStates = MutableStateFlow<Map<Long, Translating>>(emptyMap())

            val coordinator = SubtitlePipelineCoordinator(
                scope = backgroundScope,
                downloads = downloads,
                speechStates = { speechStates },
                translationStates = { translationStates },
                loadSubtitles = { null },
                startSpeech = { id, _, _ ->
                    speechStates.value = speechStates.value + (id to Making.Listening(15))
                },
                stopSpeech = {},
                startTranslation = { _, _, _ -> },
                stopTranslation = {},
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
            assertEquals(SubtitlePipelineStage.TRANSCRIBING, downloads.value.single().subtitlePipeline?.stage)

            speechStates.value = speechStates.value + (10L to Making.Failed("Could not decode audio."))
            runCurrent()

            val pipeline = downloads.value.single().subtitlePipeline
            assertEquals(SubtitlePipelineStage.FAILED, pipeline?.stage)
            assertEquals("Could not decode audio.", pipeline?.error)
        }
    }

    @Test
    fun `coordinator marks pipeline failed when translation emits Translating Failed`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val downloads = MutableStateFlow(
                listOf(task(11L, DownloadState.COMPLETED, pipeline = SubtitlePipeline.requested(false, "es"))),
            )
            val speechStates = MutableStateFlow<Map<Long, Making>>(emptyMap())
            val translationStates = MutableStateFlow<Map<Long, Translating>>(emptyMap())

            val coordinator = SubtitlePipelineCoordinator(
                scope = backgroundScope,
                downloads = downloads,
                speechStates = { speechStates },
                translationStates = { translationStates },
                loadSubtitles = { SavedSubtitles("en", listOf(SubtitleLine(0, 1000, "Hello"))) },
                startSpeech = { _, _, _ -> },
                stopSpeech = {},
                startTranslation = { id, _, to ->
                    translationStates.value = translationStates.value + (id to Translating.Running(to, "Test", 0, 1))
                },
                stopTranslation = {},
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
            assertEquals(SubtitlePipelineStage.TRANSLATING, downloads.value.single().subtitlePipeline?.stage)

            translationStates.value = translationStates.value + (11L to Translating.Failed("AI service rejected the key."))
            runCurrent()

            val pipeline = downloads.value.single().subtitlePipeline
            assertEquals(SubtitlePipelineStage.FAILED, pipeline?.stage)
            assertEquals("AI service rejected the key.", pipeline?.error)
        }
    }

    @Test
    fun `Making Failed and Translating Failed emitted after stop do not overwrite STOPPED`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val downloads = MutableStateFlow(
                listOf(
                    task(12L, DownloadState.COMPLETED, pipeline = SubtitlePipeline.requested(true, null)),
                    task(13L, DownloadState.COMPLETED, pipeline = SubtitlePipeline.requested(false, "es")),
                ),
            )
            val speechStates = MutableStateFlow<Map<Long, Making>>(emptyMap())
            val translationStates = MutableStateFlow<Map<Long, Translating>>(emptyMap())

            val coordinator = SubtitlePipelineCoordinator(
                scope = backgroundScope,
                downloads = downloads,
                speechStates = { speechStates },
                translationStates = { translationStates },
                loadSubtitles = { id ->
                    if (id == 13L) SavedSubtitles("en", listOf(SubtitleLine(0, 1000, "Hello"))) else null
                },
                startSpeech = { id, _, _ ->
                    speechStates.value = speechStates.value + (id to Making.Listening(20))
                },
                stopSpeech = { id ->
                    speechStates.value = speechStates.value + (id to Making.Failed("Cancelled while stopping"))
                },
                startTranslation = { id, _, to ->
                    translationStates.value = translationStates.value + (id to Translating.Running(to, "Test", 0, 1))
                },
                stopTranslation = { id ->
                    translationStates.value = translationStates.value + (id to Translating.Failed("Cancelled while stopping"))
                },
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
            assertEquals(SubtitlePipelineStage.TRANSCRIBING, downloads.value.first { it.id == 12L }.subtitlePipeline?.stage)
            assertEquals(SubtitlePipelineStage.TRANSLATING, downloads.value.first { it.id == 13L }.subtitlePipeline?.stage)

            coordinator.stop(12L)
            coordinator.stop(13L)
            runCurrent()

            // Emit late failures after stop() has already updated stages to STOPPED as well.
            speechStates.value = speechStates.value + (12L to Making.Failed("Late speech failure"))
            translationStates.value = translationStates.value + (13L to Translating.Failed("Late translation failure"))
            runCurrent()

            val speechPipeline = downloads.value.first { it.id == 12L }.subtitlePipeline
            val transPipeline = downloads.value.first { it.id == 13L }.subtitlePipeline
            assertEquals(SubtitlePipelineStage.STOPPED, speechPipeline?.stage)
            assertNull(speechPipeline?.error)
            assertEquals(SubtitlePipelineStage.STOPPED, transPipeline?.stage)
            assertNull(transPipeline?.error)
        }
    }

    @Test
    fun `stop during suspended awaitSubtitles prevents starting transcription or translation`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val downloads = MutableStateFlow(
                listOf(task(14L, DownloadState.COMPLETED, pipeline = SubtitlePipeline.requested(true, "es"))),
            )
            val speechStates = MutableStateFlow<Map<Long, Making>>(emptyMap())
            val translationStates = MutableStateFlow<Map<Long, Translating>>(emptyMap())
            val awaitEntered = CompletableDeferred<Unit>()
            val awaitGate = CompletableDeferred<Unit>()
            var speechStarts = 0
            var translationStarts = 0

            val coordinator = SubtitlePipelineCoordinator(
                scope = backgroundScope,
                downloads = downloads,
                speechStates = { speechStates },
                translationStates = { translationStates },
                loadSubtitles = { null },
                awaitSubtitles = {
                    awaitEntered.complete(Unit)
                    awaitGate.await()
                },
                startSpeech = { _, _, _ -> speechStarts++ },
                stopSpeech = {},
                startTranslation = { _, _, _ -> translationStarts++ },
                stopTranslation = {},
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
            assertTrue(awaitEntered.isCompleted)
            assertEquals(0, speechStarts)
            assertEquals(0, translationStarts)

            coordinator.stop(14L)
            runCurrent()
            assertEquals(SubtitlePipelineStage.STOPPED, downloads.value.single().subtitlePipeline?.stage)

            awaitGate.complete(Unit)
            runCurrent()

            assertEquals(0, speechStarts)
            assertEquals(0, translationStarts)
            assertEquals(SubtitlePipelineStage.STOPPED, downloads.value.single().subtitlePipeline?.stage)
        }
    }

    @Test
    fun `coordinator deduplicates active speech job without calling startSpeech`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val downloads = MutableStateFlow(
                listOf(task(15L, DownloadState.COMPLETED, pipeline = SubtitlePipeline.requested(true, null))),
            )
            val speechStates = MutableStateFlow<Map<Long, Making>>(mapOf(15L to Making.Listening(40)))
            val translationStates = MutableStateFlow<Map<Long, Translating>>(emptyMap())
            var savedSubs: SavedSubtitles? = null
            var speechStarts = 0

            val coordinator = SubtitlePipelineCoordinator(
                scope = backgroundScope,
                downloads = downloads,
                speechStates = { speechStates },
                translationStates = { translationStates },
                loadSubtitles = { savedSubs },
                startSpeech = { _, _, _ -> speechStarts++ },
                stopSpeech = {},
                startTranslation = { _, _, _ -> },
                stopTranslation = {},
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

            assertEquals(0, speechStarts)
            assertEquals(SubtitlePipelineStage.TRANSCRIBING, downloads.value.single().subtitlePipeline?.stage)

            // When the externally-started speech job finishes, the coordinator advances the pipeline.
            savedSubs = SavedSubtitles("en", listOf(SubtitleLine(0, 1000, "Hello")))
            speechStates.value = mapOf(15L to Making.Idle)
            runCurrent()

            assertEquals(0, speechStarts)
            assertEquals(SubtitlePipelineStage.DONE, downloads.value.single().subtitlePipeline?.stage)
        }
    }

    @Test
    fun `coordinator deduplicates active translation job without calling startTranslation`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val downloads = MutableStateFlow(
                listOf(task(16L, DownloadState.COMPLETED, pipeline = SubtitlePipeline.requested(false, "es"))),
            )
            val speechStates = MutableStateFlow<Map<Long, Making>>(emptyMap())
            val translationStates = MutableStateFlow<Map<Long, Translating>>(
                mapOf(16L to Translating.Running("es", "Test", 1, 3)),
            )
            var translationStarts = 0

            val coordinator = SubtitlePipelineCoordinator(
                scope = backgroundScope,
                downloads = downloads,
                speechStates = { speechStates },
                translationStates = { translationStates },
                loadSubtitles = { SavedSubtitles("en", listOf(SubtitleLine(0, 1000, "Hello"))) },
                startSpeech = { _, _, _ -> },
                stopSpeech = {},
                startTranslation = { _, _, _ -> translationStarts++ },
                stopTranslation = {},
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

            assertEquals(0, translationStarts)
            assertEquals(SubtitlePipelineStage.TRANSLATING, downloads.value.single().subtitlePipeline?.stage)

            // When the externally-started translation job finishes, the coordinator marks DONE.
            translationStates.value = mapOf(16L to Translating.Idle)
            runCurrent()

            assertEquals(0, translationStarts)
            assertEquals(SubtitlePipelineStage.DONE, downloads.value.single().subtitlePipeline?.stage)
        }
    }

    @Test
    fun `coordinator skips archive downloads`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val downloads = MutableStateFlow(
                listOf(
                    task(
                        id = 17L,
                        state = DownloadState.COMPLETED,
                        url = "${ARCHIVE_SCHEME}instagram:someone",
                        pipeline = SubtitlePipeline.requested(true, "es"),
                    ),
                ),
            )
            var asked = 0
            var speechStarts = 0
            var translationStarts = 0

            val coordinator = SubtitlePipelineCoordinator(
                scope = backgroundScope,
                downloads = downloads,
                speechStates = { asked++; MutableStateFlow(emptyMap()) },
                translationStates = { asked++; MutableStateFlow(emptyMap()) },
                loadSubtitles = { null },
                startSpeech = { _, _, _ -> speechStarts++ },
                stopSpeech = {},
                startTranslation = { _, _, _ -> translationStarts++ },
                stopTranslation = {},
                updatePipeline = { _, _ -> },
                defaultEngine = { Engine.OnPhone(SpeechModel.TINY) },
                durationMs = { 0L },
                ioDispatcher = dispatcher,
            )
            coordinator.start()
            runCurrent()

            assertEquals(0, asked)
            assertEquals(0, speechStarts)
            assertEquals(0, translationStarts)
            assertEquals(SubtitlePipelineStage.PENDING, downloads.value.single().subtitlePipeline?.stage)
        }
    }

    @Test
    fun `removing a task from downloads stops active transcription and translation`() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val downloads = MutableStateFlow(
                listOf(
                    task(20L, DownloadState.COMPLETED, pipeline = SubtitlePipeline.requested(true, null)),
                    task(21L, DownloadState.COMPLETED, pipeline = SubtitlePipeline.requested(false, "es")),
                ),
            )
            val speechStates = MutableStateFlow<Map<Long, Making>>(emptyMap())
            val translationStates = MutableStateFlow<Map<Long, Translating>>(emptyMap())
            val speechStops = mutableListOf<Long>()
            val translationStops = mutableListOf<Long>()

            val coordinator = SubtitlePipelineCoordinator(
                scope = backgroundScope,
                downloads = downloads,
                speechStates = { speechStates },
                translationStates = { translationStates },
                loadSubtitles = { id ->
                    if (id == 21L) SavedSubtitles("en", listOf(SubtitleLine(0, 1000, "Hello"))) else null
                },
                startSpeech = { id, _, _ ->
                    speechStates.value = speechStates.value + (id to Making.Listening(10))
                },
                stopSpeech = { id ->
                    speechStops += id
                    speechStates.value = speechStates.value + (id to Making.Idle)
                },
                startTranslation = { id, _, to ->
                    translationStates.value = translationStates.value + (id to Translating.Running(to, "Test", 0, 1))
                },
                stopTranslation = { id ->
                    translationStops += id
                    translationStates.value = translationStates.value + (id to Translating.Idle)
                },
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
            assertEquals(SubtitlePipelineStage.TRANSCRIBING, downloads.value.first { it.id == 20L }.subtitlePipeline?.stage)
            assertEquals(SubtitlePipelineStage.TRANSLATING, downloads.value.first { it.id == 21L }.subtitlePipeline?.stage)

            downloads.value = emptyList()
            runCurrent()

            assertEquals(listOf(20L, 21L), speechStops)
            assertEquals(listOf(20L, 21L), translationStops)
        }
    }

    // ---- preferredOnPhoneEngine tests ---- //

    @Test
    fun `preferredOnPhoneEngine selects PARAKEET over BASE over TINY and falls back to TINY`() {
        val dir = folder.newFolder("speech-models")
        val models = SpeechModels(dir)

        // Nothing fetched -> fallback to TINY.
        assertEquals(Engine.OnPhone(SpeechModel.TINY), SubtitlePipelineCoordinator.preferredOnPhoneEngine(models))

        // TinyASR fetched -> still TINY: it hears one language, which nobody chose for this video.
        writeSparseModel(dir, SpeechModel.TINYASR_HI_MR_UR)
        assertEquals(Engine.OnPhone(SpeechModel.TINY), SubtitlePipelineCoordinator.preferredOnPhoneEngine(models))

        // Only TINY fetched -> TINY.
        writeSparseModel(dir, SpeechModel.TINY)
        assertEquals(Engine.OnPhone(SpeechModel.TINY), SubtitlePipelineCoordinator.preferredOnPhoneEngine(models))

        // BASE fetched -> BASE beats TINY.
        writeSparseModel(dir, SpeechModel.BASE)
        assertEquals(Engine.OnPhone(SpeechModel.BASE), SubtitlePipelineCoordinator.preferredOnPhoneEngine(models))

        // Partial PARAKEET (missing a file) -> still picks BASE.
        val firstParakeetFile = SpeechModel.PARAKEET.files.first()
        val partialTarget = File(dir, "${SpeechModel.PARAKEET.folder}/${firstParakeetFile.name}")
        partialTarget.parentFile?.mkdirs()
        RandomAccessFile(partialTarget, "rw").use { it.setLength(firstParakeetFile.size) }
        assertEquals(Engine.OnPhone(SpeechModel.BASE), SubtitlePipelineCoordinator.preferredOnPhoneEngine(models))

        // Full PARAKEET fetched -> PARAKEET beats BASE and TINY.
        writeSparseModel(dir, SpeechModel.PARAKEET)
        assertEquals(Engine.OnPhone(SpeechModel.PARAKEET), SubtitlePipelineCoordinator.preferredOnPhoneEngine(models))
    }
}
