package com.chaya.app.subtitles

import android.media.MediaMetadataRetriever
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.speech.Engine
import com.chaya.app.speech.Making
import com.chaya.app.speech.SpeechModel
import com.chaya.app.speech.SpeechModels
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Next step for a completed download's subtitle pipeline. */
sealed class SubtitlePipelineAction {
    data object Nothing : SubtitlePipelineAction()
    data object Transcribe : SubtitlePipelineAction()
    data class Translate(val targetLanguage: String) : SubtitlePipelineAction()
    data object Complete : SubtitlePipelineAction()
    data class Fail(val message: String) : SubtitlePipelineAction()
}

/**
 * Pure state-transition decision for a completed download's [pipeline] given whether
 * source subtitles already exist and their detected/site language.
 *
 * - Existing subtitles skip transcription.
 * - Subtitles already in [SubtitlePipeline.targetLanguage] skip translation.
 * - Requesting translation without `makeSubtitles` when no source subtitles exist fails cleanly.
 */
fun nextPipelineAction(
    pipeline: SubtitlePipeline,
    hasSubtitles: Boolean,
    sourceLanguage: String?,
): SubtitlePipelineAction {
    if (!pipeline.hasWork) return SubtitlePipelineAction.Nothing
    if (!pipeline.stage.isInFlight) return SubtitlePipelineAction.Nothing

    val target = pipeline.targetLanguage?.trim()?.takeIf { it.isNotEmpty() }
    val sourceBase = sourceLanguage?.substringBefore('-')?.lowercase(Locale.ROOT)
        ?.takeIf { it.isNotEmpty() && it != "und" }
    val targetBase = target?.substringBefore('-')?.lowercase(Locale.ROOT)

    return if (hasSubtitles) {
        when {
            target == null -> SubtitlePipelineAction.Complete
            sourceBase != null && sourceBase == targetBase -> SubtitlePipelineAction.Complete
            else -> SubtitlePipelineAction.Translate(target)
        }
    } else {
        if (pipeline.makeSubtitles) {
            SubtitlePipelineAction.Transcribe
        } else {
            SubtitlePipelineAction.Fail("This video has no subtitles to translate.")
        }
    }
}

/**
 * Observes downloads, [com.chaya.app.speech.SpeechJobs], and [TranslationJobs] in the app scope to
 * run each item's persisted [SubtitlePipeline] automatically after its download completes (and
 * resume unfinished pipelines on restart).
 */
class SubtitlePipelineCoordinator(
    private val scope: CoroutineScope,
    private val downloads: StateFlow<List<DownloadTask>>,
    // Asked for only once a download has subtitle work: making them up builds speech and the AI model, which most
    // starts of the app never need.
    speechStates: () -> StateFlow<Map<Long, Making>>,
    translationStates: () -> StateFlow<Map<Long, Translating>>,
    private val loadSubtitles: (Long) -> SavedSubtitles?,
    private val awaitSubtitles: suspend (Long) -> Unit = {},
    private val startSpeech: (Long, Engine, Long) -> Unit,
    private val stopSpeech: (Long) -> Unit,
    private val startTranslation: (Long, String, String) -> Unit,
    private val stopTranslation: (Long) -> Unit,
    private val updatePipeline: (Long, (SubtitlePipeline) -> SubtitlePipeline) -> Unit,
    private val defaultEngine: () -> Engine = { Engine.OnPhone(SpeechModel.TINY) },
    private val durationMs: (DownloadTask) -> Long = ::probeDurationMs,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val started = ConcurrentHashMap.newKeySet<Int>()
    private val evaluating = ConcurrentHashMap.newKeySet<Long>()
    private val speechWorking = ConcurrentHashMap.newKeySet<Long>()
    private val translationWorking = ConcurrentHashMap.newKeySet<Long>()
    private val stoppedByUser = ConcurrentHashMap.newKeySet<Long>()
    private val speechStates by lazy(speechStates)
    private val translationStates by lazy(translationStates)
    private val watchingJobs = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Begins observing downloads, speech, and translation flows. Safe to call more than once. */
    fun start() {
        if (!started.add(1)) return
        scope.launch {
            downloads.collect { tasks ->
                val present = tasks.mapTo(HashSet()) { it.id }
                val removed = (speechWorking + translationWorking).filter { it !in present }
                for (id in removed) {
                    stop(id)
                }
                for (task in tasks) {
                    maybeAdvance(task)
                }
            }
        }
    }

    /** Follows speech and translation from the first download with subtitle work on. */
    private fun watchJobs() {
        if (!watchingJobs.compareAndSet(false, true)) return
        scope.launch {
            speechStates.collect { states ->
                onSpeechStates(states)
            }
        }
        scope.launch {
            translationStates.collect { states ->
                onTranslationStates(states)
            }
        }
    }

    /** Stops any active transcription or translation for download [id] and marks its pipeline stopped. */
    fun stop(id: Long) {
        stoppedByUser.add(id)
        speechWorking.remove(id)
        translationWorking.remove(id)
        stopSpeech(id)
        stopTranslation(id)
        updatePipeline(id) { it.copy(stage = SubtitlePipelineStage.STOPPED, error = null) }
    }

    /** Retries a failed or stopped subtitle pipeline for download [id]. */
    fun retry(id: Long) {
        start()
        stoppedByUser.remove(id)
        updatePipeline(id) { it.copy(stage = SubtitlePipelineStage.PENDING, error = null) }
        downloads.value.firstOrNull { it.id == id }?.let { task ->
            val reset = task.subtitlePipeline?.copy(stage = SubtitlePipelineStage.PENDING, error = null)
            if (reset != null) maybeAdvance(task.copy(subtitlePipeline = reset))
        }
    }

    private fun maybeAdvance(task: DownloadTask) {
        if (task.state != DownloadState.COMPLETED) return
        if (task.isArchive || task.mimeType?.startsWith("audio/") == true) return
        val pipeline = task.subtitlePipeline ?: return
        if (!pipeline.isInFlight) return
        if (task.id in stoppedByUser) return
        watchJobs()

        // Avoid duplicating work if SpeechJobs or TranslationJobs is already running for this item
        // (for instance, if the user opened PlayerScreen and triggered it there).
        val speechState = speechStates.value[task.id]
        if (speechState?.isWorking == true) {
            speechWorking.add(task.id)
            if (pipeline.stage != SubtitlePipelineStage.TRANSCRIBING) {
                updatePipeline(task.id) { it.copy(stage = SubtitlePipelineStage.TRANSCRIBING, error = null) }
            }
            return
        }
        val transState = translationStates.value[task.id]
        if (transState is Translating.Running) {
            translationWorking.add(task.id)
            if (pipeline.stage != SubtitlePipelineStage.TRANSLATING) {
                updatePipeline(task.id) { it.copy(stage = SubtitlePipelineStage.TRANSLATING, error = null) }
            }
            return
        }

        if (!evaluating.add(task.id)) return
        scope.launch(ioDispatcher) {
            try {
                awaitSubtitles(task.id)
                val latest = downloads.value.firstOrNull { it.id == task.id } ?: return@launch
                val current = latest.subtitlePipeline ?: return@launch
                if (latest.state != DownloadState.COMPLETED || !current.isInFlight || task.id in stoppedByUser) {
                    return@launch
                }
                val saved = loadSubtitles(task.id)
                when (val action = nextPipelineAction(current, saved != null, saved?.language)) {
                    SubtitlePipelineAction.Nothing -> Unit
                    SubtitlePipelineAction.Complete -> {
                        updatePipeline(task.id) { it.copy(stage = SubtitlePipelineStage.DONE, error = null) }
                    }
                    is SubtitlePipelineAction.Fail -> {
                        updatePipeline(task.id) {
                            it.copy(stage = SubtitlePipelineStage.FAILED, error = action.message)
                        }
                    }
                    SubtitlePipelineAction.Transcribe -> {
                        if (speechStates.value[task.id]?.isWorking == true) return@launch
                        speechWorking.add(task.id)
                        updatePipeline(task.id) {
                            it.copy(stage = SubtitlePipelineStage.TRANSCRIBING, error = null)
                        }
                        val len = durationMs(latest)
                        startSpeech(task.id, defaultEngine(), len)
                    }
                    is SubtitlePipelineAction.Translate -> {
                        if (translationStates.value[task.id] is Translating.Running) return@launch
                        translationWorking.add(task.id)
                        updatePipeline(task.id) {
                            it.copy(stage = SubtitlePipelineStage.TRANSLATING, error = null)
                        }
                        val title = latest.title?.takeIf { it.isNotBlank() } ?: latest.fileName
                        startTranslation(task.id, title, action.targetLanguage)
                    }
                }
            } finally {
                evaluating.remove(task.id)
            }
        }
    }

    private fun onSpeechStates(states: Map<Long, Making>) {
        for (task in downloads.value) {
            val pipeline = task.subtitlePipeline ?: continue
            if (pipeline.stage != SubtitlePipelineStage.TRANSCRIBING) continue
            val state = states[task.id] ?: continue
            when {
                state.isWorking -> speechWorking.add(task.id)
                state is Making.Failed -> {
                    speechWorking.remove(task.id)
                    if (task.id !in stoppedByUser) {
                        updatePipeline(task.id) {
                            it.copy(stage = SubtitlePipelineStage.FAILED, error = state.message)
                        }
                    }
                }
                state is Making.Idle -> {
                    if (speechWorking.remove(task.id) && task.id !in stoppedByUser) {
                        // Transcription finished; re-evaluate to either translate or complete.
                        maybeAdvance(task)
                    }
                }
            }
        }
    }

    private fun onTranslationStates(states: Map<Long, Translating>) {
        for (task in downloads.value) {
            val pipeline = task.subtitlePipeline ?: continue
            if (pipeline.stage != SubtitlePipelineStage.TRANSLATING) continue
            val state = states[task.id] ?: continue
            when (state) {
                is Translating.Running -> translationWorking.add(task.id)
                is Translating.Failed -> {
                    translationWorking.remove(task.id)
                    if (task.id !in stoppedByUser) {
                        updatePipeline(task.id) {
                            it.copy(stage = SubtitlePipelineStage.FAILED, error = state.message)
                        }
                    }
                }
                Translating.Idle -> {
                    if (translationWorking.remove(task.id) && task.id !in stoppedByUser) {
                        updatePipeline(task.id) {
                            it.copy(stage = SubtitlePipelineStage.DONE, error = null)
                        }
                    }
                }
            }
        }
    }

    companion object {
        /** Picks the best already-fetched on-phone speech model, falling back to Tiny. */
        fun preferredOnPhoneEngine(models: SpeechModels): Engine {
            val fetched = listOf(SpeechModel.PARAKEET, SpeechModel.BASE, SpeechModel.TINY)
                .firstOrNull { models.isFetched(it) }
            return Engine.OnPhone(fetched ?: SpeechModel.TINY)
        }

        private fun probeDurationMs(task: DownloadTask): Long {
            val path = task.filePath?.takeIf { File(it).isFile } ?: return 0L
            val retriever = MediaMetadataRetriever()
            return try {
                retriever.setDataSource(path)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } catch (_: Throwable) {
                0L
            } finally {
                runCatching { retriever.release() }
            }
        }
    }
}
