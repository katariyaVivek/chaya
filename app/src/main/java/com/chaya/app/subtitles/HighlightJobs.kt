package com.chaya.app.subtitles

import com.chaya.app.ai.AiResult
import com.chaya.app.ai.AiSettings
import com.chaya.app.ai.Endpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

/** How finding a video's highlights is going. One value per video. */
sealed class Finding {
    data object Idle : Finding()
    data object Running : Finding()

    /** It stopped short, for this reason in words; highlights found before are kept. */
    data class Failed(val message: String) : Finding()
}

/** Finding highlights, one video at a time each, in the app's scope: leaving the player does not stop it. */
class HighlightJobs(
    private val scope: CoroutineScope,
    private val store: HighlightStore,
    private val subtitles: (Long) -> SavedSubtitles?,
    finder: HighlightFinder,
    private val settings: () -> AiSettings,
    private val endpoint: (AiSettings) -> AiResult<Endpoint>,
    private val now: () -> Long = System::currentTimeMillis,
    private val find: suspend (Endpoint, String, HighlightFinder.Video, Int) -> AiResult<List<Highlight>> = finder::find,
) {
    private class Run(val id: Long) {
        val stopped = AtomicBoolean(false)
        var job: Job? = null
    }

    private val _states = MutableStateFlow<Map<Long, Finding>>(emptyMap())
    val states: StateFlow<Map<Long, Finding>> = _states.asStateFlow()
    private val running = mutableMapOf<Long, Run>()

    fun state(id: Long): Finding = _states.value[id] ?: Finding.Idle

    private fun set(id: Long, state: Finding) = _states.update { it + (id to state) }

    private fun isCurrent(run: Run): Boolean = synchronized(this) {
        running[run.id] === run && !run.stopped.get()
    }

    private fun setIfCurrent(run: Run, state: Finding) {
        synchronized(this) {
            if (running[run.id] === run && !run.stopped.get()) {
                set(run.id, state)
            }
        }
    }

    /** Finds about [count] highlights in download [id]'s subtitles, in place of those found before. */
    @Synchronized
    fun start(id: Long, title: String, count: Int) {
        val active = running[id]
        if (active != null && !active.stopped.get() && active.job?.isCompleted != true) return
        val run = Run(id)
        running[id] = run
        val job = scope.launch { run(run, title, count) }
        run.job = job
        if (job.isCompleted && running[id] === run) running.remove(id)
    }

    @Synchronized
    fun stop(id: Long) {
        val run = running.remove(id) ?: return
        run.stopped.set(true)
        set(id, Finding.Idle)
        run.job?.cancel()
    }

    private suspend fun run(run: Run, title: String, count: Int) {
        val id = run.id
        try {
            val chosen = settings()
            val service = chosen.service()
            val model = chosen.model?.trim()?.takeIf { it.isNotEmpty() }
            if (service == null || model == null) {
                return setIfCurrent(run, Finding.Failed("Set up your AI model first, under ${com.chaya.app.settings.Directions.AI_MODEL}."))
            }
            val reached = when (val e = endpoint(chosen)) {
                is AiResult.Done -> e.value
                is AiResult.Failed -> return setIfCurrent(run, Finding.Failed(e.error.message(service.spoken)))
            }
            val source = subtitles(id) ?: return setIfCurrent(run, Finding.Failed("This video has no subtitles to find highlights in."))
            setIfCurrent(run, Finding.Running)
            try {
                val video = HighlightFinder.Video(title, source.lines, TranslationJobs.englishName(source.language))
                when (val found = find(reached, model, video, count)) {
                    is AiResult.Done -> {
                        if (found.value.isEmpty()) {
                            return setIfCurrent(run, Finding.Failed("The model found no highlights. Try another model."))
                        }
                        if (isCurrent(run)) {
                            store.keep(id, FoundHighlights(source.language, TranslationJobs.label(service.id, service.name, model), now(), found.value))
                            setIfCurrent(run, Finding.Idle)
                        }
                    }
                    is AiResult.Failed -> setIfCurrent(run, Finding.Failed(found.error.message(service.spoken)))
                }
            } catch (stopped: CancellationException) {
                setIfCurrent(run, Finding.Idle)
                throw stopped
            }
        } finally {
            synchronized(this) { if (running[id] === run) running.remove(id) }
        }
    }
}
