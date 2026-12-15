package com.chaya.app.subtitles

import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.speech.Engine
import com.chaya.app.speech.Making
import com.chaya.app.speech.SpeechModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class SubtitlePipelineCoordinatorTest {

    private fun task(
        id: Long = 1L,
        state: DownloadState = DownloadState.COMPLETED,
        mimeType: String? = "video/mp4",
        pipeline: SubtitlePipeline? = null,
    ) = DownloadTask(
        id = id,
        url = "https://example.com/video.mp4",
        pageUrl = "https://example.com/watch?v=1",
        fileName = "video.mp4",
        mimeType = mimeType,
        title = "Demo Video",
        state = state,
        subtitlePipeline = pipeline,
    )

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
    fun `coordinator chains download to speech to translation and marks done`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val downloads = MutableStateFlow(
                listOf(task(1L, DownloadState.DOWNLOADING, pipeline = SubtitlePipeline.requested(true, "es"))),
            )
            val speechStates = MutableStateFlow<Map<Long, Making>>(emptyMap())
            val translationStates = MutableStateFlow<Map<Long, Translating>>(emptyMap())
            var savedSubs: SavedSubtitles? = null
            val speechStarted = mutableListOf<Long>()
            val translationStarted = mutableListOf<Pair<Long, String>>()

            val coordinator = SubtitlePipelineCoordinator(
                scope = scope,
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
            )
            coordinator.start()

            // Nothing starts while still downloading.
            delay(50)
            assertTrue(speechStarted.isEmpty())

            // Download completes -> transcription starts.
            downloads.value = downloads.value.map { it.copy(state = DownloadState.COMPLETED) }
            delay(100)
            assertEquals(listOf(1L), speechStarted)
            assertEquals(SubtitlePipelineStage.TRANSCRIBING, downloads.value.single().subtitlePipeline?.stage)

            // Transcription finishes and writes English subtitles -> translation starts.
            savedSubs = SavedSubtitles("en", listOf(SubtitleLine(0, 1000, "Hello")))
            speechStates.value = speechStates.value + (1L to Making.Idle)
            delay(100)
            assertEquals(listOf(1L to "es"), translationStarted)
            assertEquals(SubtitlePipelineStage.TRANSLATING, downloads.value.single().subtitlePipeline?.stage)

            // Translation finishes -> pipeline is DONE.
            translationStates.value = translationStates.value + (1L to Translating.Idle)
            delay(50)
            assertEquals(SubtitlePipelineStage.DONE, downloads.value.single().subtitlePipeline?.stage)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `coordinator stops active stage and retries on demand`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val downloads = MutableStateFlow(
                listOf(task(2L, DownloadState.COMPLETED, pipeline = SubtitlePipeline.requested(true, null))),
            )
            val speechStates = MutableStateFlow<Map<Long, Making>>(emptyMap())
            val translationStates = MutableStateFlow<Map<Long, Translating>>(emptyMap())
            var speechStarts = 0
            var speechStops = 0

            val coordinator = SubtitlePipelineCoordinator(
                scope = scope,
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
            )
            coordinator.start()
            delay(100)
            assertEquals(1, speechStarts)

            coordinator.stop(2L)
            delay(50)
            assertEquals(1, speechStops)
            assertEquals(SubtitlePipelineStage.STOPPED, downloads.value.single().subtitlePipeline?.stage)

            coordinator.retry(2L)
            delay(100)
            assertEquals(2, speechStarts)
            assertEquals(SubtitlePipelineStage.TRANSCRIBING, downloads.value.single().subtitlePipeline?.stage)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a start with no subtitle work asks nothing of speech or translation`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val downloads = MutableStateFlow(
                listOf(
                    task(4L, DownloadState.COMPLETED, pipeline = null),
                    task(5L, DownloadState.DOWNLOADING, pipeline = SubtitlePipeline.requested(true, null)),
                ),
            )
            var asked = 0
            val coordinator = SubtitlePipelineCoordinator(
                scope = scope,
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
            )
            coordinator.start()
            delay(100)
            assertEquals(0, asked)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `coordinator ignores audio-only downloads`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val downloads = MutableStateFlow(
                listOf(task(3L, DownloadState.COMPLETED, mimeType = "audio/mp4", pipeline = SubtitlePipeline.requested(true, "es"))),
            )
            var speechStarts = 0
            val coordinator = SubtitlePipelineCoordinator(
                scope = scope,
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
            )
            coordinator.start()
            delay(100)
            assertEquals(0, speechStarts)
        } finally {
            scope.cancel()
        }
    }
}
