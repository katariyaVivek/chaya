package com.chaya.app.filesearch

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Asks one source for files. [com.chaya.app.platform.PlatformEngine] is the real one; tests use a stand-in. */
fun interface FileFinder {
    /** @throws FileSearchException when the source has no answer. */
    suspend fun find(source: FileSource, words: String, kind: SearchKind?): List<FoundFile>
}

/** How one source is getting on with a search. */
sealed interface SourceAnswer {
    data object Looking : SourceAnswer
    data class Found(val files: List<FoundFile>) : SourceAnswer
    data class Failed(val problem: SearchProblem) : SourceAnswer
}

/** One search: what was asked for, and each source's answer so far. */
data class FileSearchRun(
    val number: Int,
    val words: String,
    val kind: SearchKind?,
    val answers: Map<FileSource, SourceAnswer>,
) {
    /** Everything found so far, closest names first; of two as close, the source asked first. A file two sources list is shown once. */
    val files: List<FoundFile> = FileSource.entries
        .flatMap { (answers[it] as? SourceAnswer.Found)?.files.orEmpty() }
        .distinctBy { it.url }
        .sortedByDescending { it.score }

    val looking: List<FileSource> get() = answers.filterValues { it is SourceAnswer.Looking }.keys.toList()

    val failed: Map<FileSource, SearchProblem>
        get() = buildMap { answers.forEach { (source, answer) -> if (answer is SourceAnswer.Failed) put(source, answer.problem) } }
}

/**
 * Searches every source at once and shows each one's files as they come. One search at a time: another replaces it, and
 * what a source answers to a search already left is dropped.
 */
class FileSearch(private val scope: CoroutineScope, private val finder: FileFinder) {
    private val _run = MutableStateFlow<FileSearchRun?>(null)

    /** The search shown; null before the first. */
    val run: StateFlow<FileSearchRun?> = _run.asStateFlow()

    private var started = 0
    private val jobs = mutableListOf<Job>()

    fun search(words: String, kind: SearchKind?) {
        val asked = words.trim()
        if (asked.isEmpty()) return
        stop()
        val run = FileSearchRun(++started, asked, kind, FileSource.entries.associateWith { SourceAnswer.Looking })
        _run.value = run
        FileSource.entries.forEach { ask(run, it) }
    }

    /** Asks the sources that failed once more, keeping what the others found. */
    fun tryAgain() {
        val failed = _run.value?.failed?.keys.orEmpty()
        if (failed.isEmpty()) return
        _run.update { run -> run?.copy(answers = run.answers + failed.associateWith { SourceAnswer.Looking }) }
        _run.value?.let { run -> failed.forEach { ask(run, it) } }
    }

    private fun ask(run: FileSearchRun, source: FileSource) {
        jobs += scope.launch {
            val answer = try {
                SourceAnswer.Found(finder.find(source, run.words, run.kind))
            } catch (e: CancellationException) {
                throw e
            } catch (e: FileSearchException) {
                SourceAnswer.Failed(e.problem)
            } catch (_: Exception) {
                SourceAnswer.Failed(SearchProblem.UNAVAILABLE)
            }
            // Python cannot be stopped halfway, so an old search's answer can still arrive
            _run.update { now -> if (now?.number == run.number) now.copy(answers = now.answers + (source to answer)) else now }
        }
    }

    private fun stop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
    }
}
