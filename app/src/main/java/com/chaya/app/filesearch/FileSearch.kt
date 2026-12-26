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
    suspend fun find(source: FileSource, query: FileQuery): List<FoundFile>

    /** What is remembered of the person's own sites, at once: [find] asks the sites themselves, which takes seconds. */
    suspend fun known(query: FileQuery): List<FoundFile> = emptyList()
}

/** What is searched for, and where. */
data class FileQuery(
    val words: String,
    /** Null for every kind. */
    val kind: SearchKind? = null,
    /** The latest first, not the closest names. */
    val newest: Boolean = false,
    /** Only in [sites], not everywhere. */
    val onlyMine: Boolean = false,
    /** The person's own sites ([MySites]). */
    val sites: List<String> = emptyList(),
) {
    /** The sources to ask: those that hold [kind]. */
    val sources: List<FileSource>
        get() = FileSource.entries.filter {
            val mine = it == FileSource.MINE
            (kind == null || kind in it.kinds) && (if (mine) sites.isNotEmpty() else !onlyMine)
        }
}

/** How one source is getting on with a search. */
sealed interface SourceAnswer {
    data object Looking : SourceAnswer

    /** Still looking, with what was remembered from before to show meanwhile. */
    data class Known(val files: List<FoundFile>) : SourceAnswer
    data class Found(val files: List<FoundFile>) : SourceAnswer
    data class Failed(val problem: SearchProblem) : SourceAnswer
}

/** One search: what was asked for, and each source's answer so far. */
data class FileSearchRun(
    val number: Int,
    val query: FileQuery,
    val answers: Map<FileSource, SourceAnswer>,
) {
    /**
     * Everything found so far, closest names first, or the latest with those of no known date last; of two as close, the
     * source asked first. A file two sources list is shown once, a torrent as the one more people share.
     */
    val files: List<FoundFile> = FileSource.entries
        .flatMap {
            when (val answer = answers[it]) {
                is SourceAnswer.Found -> answer.files
                is SourceAnswer.Known -> answer.files
                else -> emptyList()
            }
        }
        .groupBy { it.torrent ?: it.url }
        .map { (_, same) -> same.maxBy { it.seeds ?: 0 } }
        .sortedWith(
            if (query.newest) compareByDescending<FoundFile> { it.dateSeconds ?: 0L }.thenByDescending { it.score }
            else compareByDescending { it.score },
        )

    val looking: List<FileSource>
        get() = answers.filterValues { it is SourceAnswer.Looking || it is SourceAnswer.Known }.keys.toList()

    val failed: Map<FileSource, SearchProblem>
        get() = buildMap { answers.forEach { (source, answer) -> if (answer is SourceAnswer.Failed) put(source, answer.problem) } }

    /** "Looking in Eyedex and YouTube…"; null once every source has answered. */
    val lookingWords: String?
        get() = looking.takeIf { it.isNotEmpty() }?.let { "Looking in ${named(it, "places")}…" }

    /** A sentence for each reason sources have no answer: "Eyedex and NASA could not be reached." */
    val failedWords: List<String>
        get() = failed.entries.groupBy({ it.value }, { it.key }).map { (problem, sources) ->
            "${named(sources, "places")} ${if (sources.size == 1) problem.words else problem.wordsOfMany}."
        }

    /** Up to three by name; of more, how many. */
    private fun named(sources: List<FileSource>, many: String): String = when {
        sources.size > 3 -> "${sources.size} $many"
        sources.size == 1 -> sources.single().label
        else -> sources.dropLast(1).joinToString { it.label } + " and " + sources.last().label
    }
}

/**
 * What every search screen knows, in memory only: what was found in the last five minutes, so going back to a search, or
 * between the closest and the newest, asks nobody again; and the last search made, which a screen opened without words
 * shows. Used from the main thread only.
 */
class SearchMemory {
    internal class Kept(val at: Long, val files: List<FoundFile>)

    internal val kept = mutableMapOf<Pair<FileSource, FileQuery>, Kept>()
    internal var last: FileQuery? = null
}

/**
 * One screen's search. Asks every source at once and shows each one's files as they come. One search at a time: another
 * replaces it, and what a source answers to a search already left is dropped.
 */
class FileSearch(
    private val scope: CoroutineScope,
    private val finder: FileFinder,
    private val memory: SearchMemory,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val _run = MutableStateFlow<FileSearchRun?>(null)

    /** The search shown; null before the first. */
    val run: StateFlow<FileSearchRun?> = _run.asStateFlow()

    private var started = 0
    private val jobs = mutableListOf<Job>()

    private val kept get() = memory.kept

    /** The last search made on any screen; what it found is still known for a while. Its sites are those of then. */
    val lastAnywhere: FileQuery? get() = memory.last

    fun search(query: FileQuery) {
        val asked = query.copy(words = query.words.trim())
        if (asked.words.isEmpty()) return
        stop()
        memory.last = asked
        kept.values.removeAll { now() - it.at !in 0..<KEPT_FOR_MS }
        val run = FileSearchRun(++started, asked, asked.sources.associateWith { source ->
            kept[keyOf(source, asked)]?.let { SourceAnswer.Found(it.files) } ?: SourceAnswer.Looking
        })
        _run.value = run
        run.looking.forEach { ask(run, it) }
    }

    // The person's sites are the same to every other source
    private fun keyOf(source: FileSource, query: FileQuery) = source to query.copy(onlyMine = false, sites = emptyList())

    /** Asks the sources that failed once more, keeping what the others found; of the person's own, those in [sites] now. */
    fun tryAgain(sites: List<String>) {
        val before = _run.value?.takeIf { it.failed.isNotEmpty() } ?: return
        val query = before.query.copy(sites = sites)
        val failed = before.failed.keys.filter { it in query.sources }
        _run.update { run ->
            run?.copy(query = query, answers = run.answers - before.failed.keys + failed.associateWith { SourceAnswer.Looking })
        }
        _run.value?.let { run -> failed.forEach { ask(run, it) } }
    }

    private fun ask(run: FileSearchRun, source: FileSource) {
        if (source == FileSource.MINE) jobs += scope.launch { showKnown(run) }
        jobs += scope.launch {
            val answer = try {
                SourceAnswer.Found(finder.find(source, run.query))
            } catch (e: CancellationException) {
                throw e
            } catch (e: FileSearchException) {
                SourceAnswer.Failed(e.problem)
            } catch (_: Exception) {
                SourceAnswer.Failed(SearchProblem.UNAVAILABLE)
            }
            // More of the person's own sites is known at every search, so those are asked each time
            if (answer is SourceAnswer.Found && source != FileSource.MINE) {
                kept[keyOf(source, run.query)] = SearchMemory.Kept(now(), answer.files)
            }
            // Python cannot be stopped halfway, so an old search's answer can still arrive
            _run.update { now -> if (now?.number == run.number) now.copy(answers = now.answers + (source to answer)) else now }
        }
    }

    private suspend fun showKnown(run: FileSearchRun) {
        val files = try {
            finder.known(run.query)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return // The sites themselves are being asked, and say what is wrong
        }
        _run.update { now ->
            // The full answer may have come first
            val awaited = now?.number == run.number && now.query == run.query && now.answers[FileSource.MINE] == SourceAnswer.Looking
            if (now != null && awaited && files.isNotEmpty()) now.copy(answers = now.answers + (FileSource.MINE to SourceAnswer.Known(files))) else now
        }
    }

    private fun stop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    private companion object {
        const val KEPT_FOR_MS = 5 * 60_000L
    }
}
