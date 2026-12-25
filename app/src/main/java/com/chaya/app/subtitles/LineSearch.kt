package com.chaya.app.subtitles

import com.chaya.app.find.FindQuery
import com.chaya.app.find.foldInto
import java.io.File

/**
 * A search across what is said in every saved video: the lines of the subtitles kept with each one ([SubtitleStore],
 * "12.en.srt"), found by words as the Library's search box is typed into. Ported from Chaya for Windows
 * (`desktop/core/src/search.rs`) with its tests.
 *
 * Words are matched ignoring case and accents ("ecole" finds "École", "strasse" finds "Straße"), each anywhere in the
 * line and in any order; a line is found when it holds all of them. When none does, misspellings are forgiven by the
 * rules names are found by ([FindQuery]), and the nearest lines are given instead, saying so ([Results.closest]). What
 * matched is marked, as ranges of the line's own text (a Kotlin string's indices).
 *
 * The lines are kept in memory, folded once when read, so a search reads no file: before a search the index looks
 * again at which subtitle files each video has, re-reading only a file whose size or time changed ([keepUp]), with the
 * folder listed once. Plain Kotlin, no Android, so it is tested on the JVM. Safe to use from any thread.
 */
class LineSearch(private val dir: File) {

    /** A saved video to search the lines of: its download id and the title the Library shows. */
    data class Video(val id: Long, val title: String)

    /**
     * A line found: the video's id and title, the language of its subtitles ("en"), when it shows (milliseconds), its
     * text as the subtitles have it, and the ranges of that text that matched (start inclusive, end exclusive).
     */
    data class Hit(
        val id: Long,
        val title: String,
        val language: String,
        val start: Long,
        val end: Long,
        val text: String,
        val marks: List<IntRange>,
    )

    /**
     * What a search found: at most so many lines, by video in the order given and then by time; how many matched in
     * all; and whether they are only the nearest to the words, none holding them as typed.
     */
    data class Results(val hits: List<Hit> = emptyList(), val total: Int = 0, val closest: Boolean = false) {
        /** How many videos the lines found are in. */
        val videos: Int get() = hits.distinctBy { it.id }.size
    }

    /** One subtitles file as it was when read: its name, size and when it was last written. */
    private data class Stamp(val name: String, val size: Long, val modified: Long)

    /** What a search may give back: only lines that hold every word as typed, or when there are none, the nearest. */
    enum class Reach { AS_TYPED, CLOSEST }

    /** [folded] is every line folded, one after another with "\n" between, and [starts] where each starts in it. */
    private class Track(val language: String, val lines: List<SubtitleLine>, val folded: String, val starts: IntArray) {
        fun folded(line: Int): String =
            folded.substring(starts[line], if (line + 1 < starts.size) starts[line + 1] - 1 else folded.length)
    }

    /** A line found, before it is known whether there is room for it. */
    private class Found(val track: Track, val at: Int) {
        val line: SubtitleLine get() = track.lines[at]
    }

    private class Indexed(var video: Video, val files: List<Stamp>, val tracks: List<Track>)

    private var videos: List<Indexed> = emptyList()
    private var checkedAt: Long? = null

    /**
     * Looks at the subtitle files of [videos] again when the videos are not those indexed, or the files were last looked
     * at more than [RECHECK_MS] before [nowMs]. Whether it looked.
     */
    @Synchronized
    fun keepUp(videos: List<Video>, nowMs: Long): Boolean {
        val same = videos.size == this.videos.size && videos.zip(this.videos).all { (v, i) -> v == i.video }
        val fresh = checkedAt?.let { nowMs - it in 0 until RECHECK_MS } == true
        if (same && fresh) return false
        refresh(videos)
        checkedAt = nowMs
        return true
    }

    /**
     * Indexes [videos], in their order: a video no longer among them is let go, and of the rest only the subtitle files
     * that are new, or whose size or time changed, are read. The folder is listed once. How many files were read.
     */
    @Synchronized
    fun refresh(videos: List<Video>): Int {
        val listed = list()
        val old = this.videos.associateBy { it.video.id }
        var read = 0
        this.videos = videos.map { video ->
            val files = listed[video.id].orEmpty()
            val kept = old[video.id]?.takeIf { it.files == files }
            if (kept != null) {
                kept.video = video
                kept
            } else {
                read += files.size
                Indexed(video, files, files.mapNotNull { readTrack(video.id, it) })
            }
        }
        return read
    }

    /**
     * The lines that hold every word of [query], in the videos [among] (all, when null), at most [most] of them; when
     * none does and [reach] allows it, the nearest.
     */
    @Synchronized
    fun search(query: String, among: Set<Long>? = null, reach: Reach = Reach.AS_TYPED, most: Int = MOST): Results {
        val wanted = FindQuery(query)
        val searched = videos.filter { among == null || it.video.id in among }
        val found = asTyped(wanted, searched, most)
        return if (found.total > 0 || reach == Reach.AS_TYPED) found else closest(wanted, searched, most)
    }

    private fun asTyped(query: FindQuery, searched: List<Indexed>, most: Int): Results {
        val words = query.words.map { it.typed }
        val longest = words.firstOrNull() ?: return Results()
        val others = words.drop(1)
        val found = searched.map { indexed ->
            indexed.tracks.flatMap { track ->
                buildList {
                    var last = -1
                    placesOf(longest, track.folded) { at ->
                        val line = lineAt(track.starts, at)
                        if (line != last) {
                            last = line
                            if (others.isEmpty() || track.folded(line).let { text -> others.all { it in text } }) add(Found(track, line))
                        }
                    }
                }
            }
        }
        return results(searched, found, most) { folded ->
            buildList { words.forEach { word -> placesOf(word, folded) { add(it until it + word.length) } } }
        }
    }

    /** The lines nearest to [query], none holding it as typed: every line is looked at. */
    private fun closest(query: FindQuery, searched: List<Indexed>, most: Int): Results {
        var least = Int.MAX_VALUE
        val found = searched.map { mutableListOf<Found>() }
        searched.forEachIndexed { v, indexed ->
            for (track in indexed.tracks) {
                for (line in track.lines.indices) {
                    val far = query.near(track.folded(line))?.far ?: continue
                    if (far < least) {
                        least = far
                        found.forEach { it.clear() }
                    }
                    if (far == least) found[v] += Found(track, line)
                }
            }
        }
        return results(searched, found, most) { query.near(it)?.at.orEmpty() }.let { it.copy(closest = it.total > 0) }
    }

    /**
     * The lines [found] in each of the videos [searched], by time in each, as far as there is room; the rest are
     * counted. [at] says what of a line's folded text matched.
     */
    private fun results(searched: List<Indexed>, found: List<List<Found>>, most: Int, at: (String) -> List<IntRange>): Results {
        val hits = mutableListOf<Hit>()
        searched.zip(found) { indexed, lines ->
            for (it in lines.sortedWith(compareBy({ it.line.start }, { it.track.language })).take((most - hits.size).coerceAtLeast(0))) {
                val line = it.line
                val marks = marks(line.text, at(it.track.folded(it.at)))
                hits += Hit(indexed.video.id, indexed.video.title, it.track.language, line.start, line.end, line.text, marks)
            }
        }
        return Results(hits, found.sumOf { it.size })
    }

    /** The subtitle files kept, by download id ("12.en.srt"), each with its size and time, in a fixed order. */
    private fun list(): Map<Long, List<Stamp>> =
        dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".srt") }
            .mapNotNull { file ->
                val id = file.name.substringBefore('.').toLongOrNull() ?: return@mapNotNull null
                id to Stamp(file.name, file.length(), file.lastModified())
            }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, files) -> files.sortedBy { it.name } }

    private fun readTrack(id: Long, stamp: Stamp): Track? {
        val language = stamp.name.removePrefix("$id.").removeSuffix(".srt")
        val lines = runCatching { Subtitles.parse(File(dir, stamp.name).readText()) }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val folded = StringBuilder()
        val starts = IntArray(lines.size)
        lines.forEachIndexed { index, line ->
            if (index > 0) folded.append('\n')
            starts[index] = folded.length
            foldInto(line.text, folded) {}
        }
        return Track(language, lines, folded.toString(), starts)
    }

    companion object {
        /** The most lines a search gives back; the rest are counted. */
        const val MOST = 200

        /** How long the subtitle files seen are trusted before they are looked at again. */
        const val RECHECK_MS = 1_000L

        /** The line a place in a track's folded text is in: the last whose start is at or before it. */
        private fun lineAt(starts: IntArray, at: Int): Int {
            var low = 0
            var high = starts.size - 1
            while (low < high) {
                val middle = (low + high + 1) / 2
                if (starts[middle] <= at) low = middle else high = middle - 1
            }
            return low
        }

        /** Calls [each] with every place [word] is at in [text]. */
        private inline fun placesOf(word: String, text: String, each: (Int) -> Unit) {
            var at = text.indexOf(word)
            while (at >= 0) {
                each(at)
                at = text.indexOf(word, at + word.length)
            }
        }

        /** The ranges [places] of [text] folded, as ranges of [text] itself, in order and joined where they touch or overlap. */
        internal fun marks(text: String, places: List<IntRange>): List<IntRange> {
            // Each character of the folded text, and the range of [text] of the code point it came from.
            val fromStart = mutableListOf<Int>()
            val fromEnd = mutableListOf<Int>()
            var at = 0
            foldInto(text, StringBuilder(text.length)) { added ->
                val width = Character.charCount(text.codePointAt(at))
                repeat(added) {
                    fromStart += at
                    fromEnd += at + width
                }
                at += width
            }
            val ranges = places.filterNot { it.isEmpty() }
                .map { fromStart[it.first] to fromEnd[it.last] }
                .sortedWith(compareBy({ it.first }, { it.second }))
            val joined = mutableListOf<Pair<Int, Int>>()
            for (range in ranges) {
                val last = joined.lastOrNull()
                if (last != null && range.first <= last.second) {
                    joined[joined.size - 1] = last.first to maxOf(last.second, range.second)
                } else {
                    joined += range
                }
            }
            return joined.map { it.first until it.second }
        }
    }
}
