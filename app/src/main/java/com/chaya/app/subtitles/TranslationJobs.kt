package com.chaya.app.subtitles

import com.chaya.app.ai.AiResult
import com.chaya.app.ai.AiSettings
import com.chaya.app.ai.Endpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

/** How translating a video is going. One value per video. */
sealed class Translating {
    /** Not translating (never, finished, or stopped). */
    data object Idle : Translating()

    /** [done] of [total] lines into [to], by [model]. */
    data class Running(val to: String, val model: String, val done: Int, val total: Int) : Translating()

    /** It stopped short, for this reason in words; what was translated is kept. */
    data class Failed(val message: String) : Translating()
}

/**
 * Translations under way, one per video, in the app's scope: leaving the player does not stop one. What is translated
 * is kept after every batch, so a translation stopped or failed part-way carries on from there.
 */
class TranslationJobs(
    private val scope: CoroutineScope,
    private val store: TranslationStore,
    private val subtitles: (Long) -> SavedSubtitles?,
    translator: Translator,
    /** What the person chose in Settings › AI model, and the endpoint it gives (with its key). */
    private val settings: () -> AiSettings,
    private val endpoint: (AiSettings) -> AiResult<Endpoint>,
    private val now: () -> Long = System::currentTimeMillis,
    private val translate: suspend (Endpoint, Translator.Job, MutableList<String?>, (List<String?>) -> Unit) -> TranslateError? = translator::translate,
) {
    private class Run(val id: Long, val token: Long) {
        val stopped = AtomicBoolean(false)
        var job: Job? = null
    }

    private val _states = MutableStateFlow<Map<Long, Translating>>(emptyMap())
    val states: StateFlow<Map<Long, Translating>> = _states.asStateFlow()
    private var nextToken = 0L
    private val running = mutableMapOf<Long, Run>()
    private val latestToken = mutableMapOf<Long, Long>()

    fun state(id: Long): Translating = _states.value[id] ?: Translating.Idle

    private fun set(id: Long, state: Translating) = _states.update { it + (id to state) }

    private fun isCurrent(run: Run): Boolean = synchronized(this) {
        running[run.id] === run && !run.stopped.get()
    }

    private fun setIfCurrent(run: Run, state: Translating) {
        synchronized(this) {
            if (running[run.id] === run && !run.stopped.get()) {
                set(run.id, state)
            }
        }
    }

    private fun canPersistOnCancel(run: Run): Boolean = synchronized(this) {
        latestToken[run.id] == run.token
    }

    /** Translates download [id]'s subtitles into [to] ("es"), carrying on from the same model's version if any. */
    @Synchronized
    fun start(id: Long, title: String, to: String) {
        val active = running[id]
        if (active != null && !active.stopped.get() && active.job?.isCompleted != true) return
        val run = Run(id, ++nextToken)
        running[id] = run
        latestToken[id] = run.token
        val job = scope.launch { run(run, title, to) }
        run.job = job
        if (job.isCompleted && running[id] === run) running.remove(id)
    }

    /** Stops download [id]'s translation; what is translated is kept. */
    @Synchronized
    fun stop(id: Long) {
        val run = running.remove(id) ?: return
        run.stopped.set(true)
        set(id, Translating.Idle)
        run.job?.cancel()
    }

    private suspend fun run(run: Run, title: String, to: String) {
        val id = run.id
        try {
            val chosen = settings()
            val service = chosen.service()
            val model = chosen.model?.trim()?.takeIf { it.isNotEmpty() }
            if (service == null || model == null) {
                return setIfCurrent(run, Translating.Failed("Set up your AI model first, under ${com.chaya.app.settings.Directions.AI_MODEL}."))
            }
            val reached = when (val e = endpoint(chosen)) {
                is AiResult.Done -> e.value
                is AiResult.Failed -> return setIfCurrent(run, Translating.Failed(e.error.message(service.spoken)))
            }
            val source = subtitles(id) ?: return setIfCurrent(run, Translating.Failed("This video has no subtitles to translate."))
            val texts = source.lines.map { it.text }
            val label = label(service.id, service.name, model)
            val kept = store.find(id, source.language, to, label)?.takeIf { it.lines.size == texts.size }
            val done: MutableList<String?> = kept?.lines?.toMutableList() ?: MutableList(texts.size) { null }
            var translation = Translation(source.language, to, label, kept?.made ?: now(), done.toList())
            if (!isCurrent(run)) return
            store.keep(id, translation)
            setIfCurrent(run, Translating.Running(to, label, translation.done, texts.size))
            val job = Translator.Job(title = title, lines = texts, into = englishName(to), model = model)
            try {
                val error = translate(reached, job, done) { batch ->
                    translation = translation.copy(lines = batch)
                    if (isCurrent(run)) {
                        store.keep(id, translation)
                        setIfCurrent(run, Translating.Running(to, label, translation.done, texts.size))
                    }
                }
                translation = translation.copy(lines = done.toList())
                if (isCurrent(run)) {
                    store.keep(id, translation)
                    setIfCurrent(run, error?.let { Translating.Failed(it.message(service.spoken)) } ?: Translating.Idle)
                }
            } catch (stopped: CancellationException) {
                withContext(NonCancellable) {
                    if (canPersistOnCancel(run)) {
                        store.keep(id, translation.copy(lines = done.toList()))
                    }
                    setIfCurrent(run, Translating.Idle)
                }
                throw stopped
            }
        } finally {
            synchronized(this) { if (running[id] === run) running.remove(id) }
        }
    }

    companion object {
        /** How a version is named: "Groq · llama-3.3-70b", "Your service · m" for one the person named. */
        fun label(serviceId: String, serviceName: String, model: String): String =
            "${if (serviceId == com.chaya.app.ai.AiService.CUSTOM) "Your service" else serviceName.removeSuffix(" on a PC")} · ${model.trim()}"

        /** The language's name in English, for the model ("Spanish" for "es"). */
        fun englishName(tag: String): String =
            Locale.forLanguageTag(tag).getDisplayName(Locale.ENGLISH).takeIf { it.isNotBlank() } ?: tag
    }
}
