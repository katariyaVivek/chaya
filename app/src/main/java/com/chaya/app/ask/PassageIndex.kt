package com.chaya.app.ask

import com.chaya.app.subtitles.SubtitleLine
import com.chaya.app.subtitles.Subtitles
import java.io.File
import kotlin.math.ln

/**
 * Passage-level subtitle index for plain-word questions over saved videos.
 *
 * Reads `.srt` files from the app's existing `subtitles` directory without modifying
 * `ChayaApplication`. Groups contiguous subtitle cues into 20 to 60 second overlapping passage
 * windows, builds an in-memory inverted index of stemmed terms for fast search across 300+
 * transcripts, scores candidate passages with BM25 + IDF + coverage + proximity, enforces a
 * per-video diversity cap, and selects the specific answering sentence inside each winning
 * window with a lead-in playback timestamp just before that sentence.
 *
 * Plain Kotlin, no Android dependencies, thread-safe via `@Synchronized`.
 */
class PassageIndex(private val dir: File) {

    private data class Stamp(val name: String, val size: Long, val modified: Long)

    private class Window(
        val id: Int,
        val videoId: Long,
        val videoTitle: String,
        val language: String,
        val lines: List<SubtitleLine>,
        val fromLine: Int,
        val toLine: Int,
        val startMs: Long,
        val endMs: Long,
        val length: Int,
        val termFreqs: Map<String, Int>,
        val cueStems: List<Set<String>>,
        val titleStems: Set<String>,
    )

    private data class Posting(val windowId: Int, val tf: Int)

    private class IndexedVideo(
        var video: AskVideo,
        val files: List<Stamp>,
        val tracks: List<ParsedTrack>,
    )

    private class ParsedTrack(
        val language: String,
        val lines: List<SubtitleLine>,
    )

    private var indexedVideos: List<IndexedVideo> = emptyList()
    private var checkedAt: Long? = null
    private var windows: List<Window> = emptyList()
    private var invertedIndex: Map<String, List<Posting>> = emptyMap()
    private var vocabularyByFirstChar: Map<Char, List<String>> = emptyMap()
    private var avgWindowLength: Double = 1.0

    /**
     * Re-checks the subtitle folder when the video list changed or more than [RECHECK_MS]
     * elapsed since [nowMs]. Returns true if a refresh ran.
     */
    @Synchronized
    fun keepUp(videos: List<AskVideo>, nowMs: Long): Boolean {
        val same = videos.size == indexedVideos.size &&
            videos.zip(indexedVideos).all { (v, idx) -> v == idx.video }
        val fresh = checkedAt?.let { nowMs - it in 0 until RECHECK_MS } == true
        if (same && fresh) return false
        refresh(videos)
        checkedAt = nowMs
        return true
    }

    /**
     * Refreshes the index for [videos], re-reading only `.srt` files that are new or whose size
     * or modified time changed. Rebuilds passage windows and the inverted index only when needed.
     */
    @Synchronized
    fun refresh(videos: List<AskVideo>): Int {
        val listed = listSrtFiles()
        val old = indexedVideos.associateBy { it.video.id }
        var filesRead = 0
        var changed = videos.size != indexedVideos.size

        val updated = videos.map { video ->
            val stamps = listed[video.id].orEmpty()
            val kept = old[video.id]?.takeIf { it.files == stamps }
            if (kept != null) {
                if (kept.video.title != video.title) {
                    kept.video = video
                    changed = true
                }
                kept
            } else {
                changed = true
                filesRead += stamps.size
                IndexedVideo(video, stamps, stamps.mapNotNull { readTrack(video.id, it) })
            }
        }
        indexedVideos = updated
        if (changed) rebuildWindows()
        return filesRead
    }

    /**
     * Ranks up to [maxMoments] spoken moments answering [query], restricted to videos in [among]
     * (all indexed videos when null). Returns an empty list when no passage meets the relevance
     * threshold (honest empty state; never returns unrelated guesses).
     */
    @Synchronized
    fun search(
        query: String,
        among: Set<Long>? = null,
        maxMoments: Int = MAX_MOMENTS,
    ): List<SpokenMoment> {
        val terms = AskQuery.parse(query)
        if (terms.isEmpty() || windows.isEmpty() || maxMoments <= 0) return emptyList()

        val activeWindows = if (among == null) {
            windows
        } else {
            windows.filter { it.videoId in among }
        }
        if (activeWindows.isEmpty()) return emptyList()

        val allowedIds = if (among == null) null else among
        val totalDocs = activeWindows.size.toDouble()
        val avgDl = avgWindowLength.coerceAtLeast(1.0)

        // Resolve each query term to exact stem postings and (when needed) bounded fuzzy stems.
        val candidateScores = HashMap<Int, Double>()
        val candidateTermHits = HashMap<Int, MutableSet<Int>>()
        val termIdfs = DoubleArray(terms.size)

        for (tIdx in terms.indices) {
            val term = terms[tIdx]
            val matchedStems = resolveStems(term)
            if (matchedStems.isEmpty()) continue

            // Compute document frequency across active windows for IDF weighting
            val seenDocs = HashSet<Int>()
            for ((stem, _) in matchedStems) {
                val postings = invertedIndex[stem] ?: continue
                for (p in postings) {
                    val w = windows[p.windowId]
                    if (allowedIds != null && w.videoId !in allowedIds) continue
                    seenDocs.add(p.windowId)
                }
            }
            val df = seenDocs.size.toDouble()
            if (df == 0.0) continue

            val effectiveDocs = maxOf(totalDocs, 8.0)
            val idf = ln((effectiveDocs - df + 0.5) / (df + 0.5) + 1.0)
            termIdfs[tIdx] = idf

            // Accumulate BM25 per candidate window
            val bestWeightPerDoc = HashMap<Int, Double>()
            val tfPerDoc = HashMap<Int, Double>()
            for ((stem, matchWeight) in matchedStems) {
                val postings = invertedIndex[stem] ?: continue
                for (p in postings) {
                    val w = windows[p.windowId]
                    if (allowedIds != null && w.videoId !in allowedIds) continue
                    val prevW = bestWeightPerDoc[p.windowId] ?: 0.0
                    if (matchWeight > prevW) bestWeightPerDoc[p.windowId] = matchWeight
                    tfPerDoc[p.windowId] = (tfPerDoc[p.windowId] ?: 0.0) + p.tf * matchWeight
                }
            }

            for ((windowId, weightedTf) in tfPerDoc) {
                val w = windows[windowId]
                val dl = w.length.toDouble().coerceAtLeast(1.0)
                val bm25 = idf * ((weightedTf * (BM25_K1 + 1.0)) / (weightedTf + BM25_K1 * (1.0 - BM25_B + BM25_B * dl / avgDl)))
                candidateScores[windowId] = (candidateScores[windowId] ?: 0.0) + bm25
                candidateTermHits.getOrPut(windowId) { HashSet() }.add(tIdx)
            }
        }

        if (candidateScores.isEmpty()) return emptyList()

        // Finalize scores with coverage, proximity, and subtle title topic boost; enforce relevance threshold.
        val queryStemSet = terms.map { it.stem }.toSet()
        val scored = ArrayList<Pair<Window, Double>>(candidateScores.size)
        for ((windowId, rawBm25) in candidateScores) {
            val w = windows[windowId]
            val hits = candidateTermHits[windowId] ?: continue
            val matchedCount = hits.size
            val coverage = matchedCount.toDouble() / terms.size.toDouble()

            // Honest empty-state threshold:
            // - For multi-term queries (>= 3 terms), require at least 2 distinct matched terms
            //   (or 1 very rare high-IDF term with strong BM25).
            // - For 2-term queries, require at least 1 strong match above MIN_SCORE.
            if (terms.size >= 3 && matchedCount < 2 && rawBm25 < SINGLE_TERM_STRONG_THRESHOLD) continue

            val titleMatches = w.titleStems.count { it in queryStemSet }
            val titleBonus = if (titleMatches > 0) 1.0 + 0.12 * minOf(titleMatches, 3) else 1.0
            val coverageBonus = 0.65 + 0.70 * coverage
            val proximityBonus = cueProximityBonus(w, terms, termIdfs)

            val finalScore = rawBm25 * coverageBonus * titleBonus + proximityBonus
            if (finalScore >= MIN_RELEVANCE_SCORE) {
                scored += w to finalScore
            }
        }

        if (scored.isEmpty()) return emptyList()
        scored.sortByDescending { it.second }

        // Suppress overlapping windows from the same video (keep highest-scoring window per region)
        val nonOverlapping = ArrayList<Pair<Window, Double>>()
        for (candidate in scored) {
            val (w, _) = candidate
            val overlaps = nonOverlapping.any { (kept, _) ->
                kept.videoId == w.videoId &&
                    w.startMs < kept.endMs &&
                    kept.startMs < w.endMs
            }
            if (!overlaps) nonOverlapping += candidate
        }

        // Enforce per-video diversity cap:
        // Pass 1: best window per distinct video (up to maxMoments)
        // Pass 2: if fewer than maxMoments distinct videos matched, allow up to MAX_PER_VIDEO per video
        val selected = ArrayList<Pair<Window, Double>>(maxMoments)
        val countPerVideo = HashMap<Long, Int>()
        val selectedWindowIds = HashSet<Int>()

        for (candidate in nonOverlapping) {
            if (selected.size >= maxMoments) break
            val vid = candidate.first.videoId
            if ((countPerVideo[vid] ?: 0) == 0) {
                selected += candidate
                countPerVideo[vid] = 1
                selectedWindowIds.add(candidate.first.id)
            }
        }
        if (selected.size < maxMoments) {
            for (candidate in nonOverlapping) {
                if (selected.size >= maxMoments) break
                val vid = candidate.first.videoId
                if (candidate.first.id in selectedWindowIds) continue
                val current = countPerVideo[vid] ?: 0
                if (current < MAX_PER_VIDEO) {
                    selected += candidate
                    countPerVideo[vid] = current + 1
                    selectedWindowIds.add(candidate.first.id)
                }
            }
        }

        // Order best first and extract the answering sentence + lead-in playback timestamp
        selected.sortByDescending { it.second }
        return selected.mapIndexed { idx, (window, score) ->
            buildMoment(rank = idx + 1, window = window, score = score, terms = terms, termIdfs = termIdfs)
        }
    }

    /**
     * Resolves a query term to matching vocabulary stems and their weights (1.0 for exact stem,
     * 0.72 for 1 edit, 0.55 for 2 edits). Bounded fuzzy lookup runs only when exact stem has no
     * postings or when typos are possible.
     */
    private fun resolveStems(term: AskQuery.Term): List<Pair<String, Double>> {
        val exact = invertedIndex[term.stem]
        if (exact != null && exact.isNotEmpty()) {
            return listOf(term.stem to 1.0)
        }
        if (term.maxEdits <= 0 || term.stem.isEmpty()) return emptyList()

        val candidates = if (term.maxEdits == 1) {
            vocabularyByFirstChar[term.stem[0]].orEmpty()
        } else {
            // For 2-edit tolerance, check same first char first; fall back to all if small
            vocabularyByFirstChar[term.stem[0]].orEmpty()
        }
        val matches = ArrayList<Pair<String, Double>>()
        for (vocabStem in candidates) {
            val dist = AskQuery.boundedEditDistance(term.stem, vocabStem, term.maxEdits)
            if (dist <= term.maxEdits) {
                val weight = if (dist == 1) 0.72 else 0.55
                matches += vocabStem to weight
            }
        }
        return matches
    }

    /** Rewards passages where multiple distinct query terms appear in the same or adjacent cues. */
    private fun cueProximityBonus(window: Window, terms: List<AskQuery.Term>, termIdfs: DoubleArray): Double {
        if (terms.size < 2) return 0.0
        var bestCluster = 0.0
        val cues = window.cueStems
        for (i in cues.indices) {
            val combined = if (i + 1 < cues.size) cues[i] + cues[i + 1] else cues[i]
            var clusterScore = 0.0
            var distinct = 0
            for (tIdx in terms.indices) {
                val term = terms[tIdx]
                if (cueMatchesTerm(combined, term)) {
                    distinct++
                    clusterScore += termIdfs[tIdx].coerceAtLeast(0.5)
                }
            }
            if (distinct >= 2 && clusterScore > bestCluster) {
                bestCluster = clusterScore
            }
        }
        return bestCluster * 0.35
    }

    private fun cueMatchesTerm(cueStems: Set<String>, term: AskQuery.Term): Boolean {
        if (term.stem in cueStems) return true
        if (term.maxEdits <= 0) return false
        return cueStems.any { AskQuery.boundedEditDistance(term.stem, it, term.maxEdits) <= term.maxEdits }
    }

    /**
     * Selects the specific answering sentence inside [window] (NOT blindly the first line of the
     * window) and computes [SpokenMoment.playAtMs] just before that sentence.
     */
    private fun buildMoment(
        rank: Int,
        window: Window,
        score: Double,
        terms: List<AskQuery.Term>,
        termIdfs: DoubleArray,
    ): SpokenMoment {
        val slice = window.lines.subList(window.fromLine, window.toLine + 1)
        var bestLocalIdx = 0
        var bestCueScore = -1.0
        var bestDistinct = 0

        for (localIdx in slice.indices) {
            val stems = window.cueStems[localIdx]
            var cueScore = 0.0
            var distinct = 0
            for (tIdx in terms.indices) {
                val term = terms[tIdx]
                if (term.stem in stems) {
                    distinct++
                    cueScore += termIdfs[tIdx].coerceAtLeast(0.5)
                } else if (term.maxEdits > 0 && stems.any { AskQuery.boundedEditDistance(term.stem, it, term.maxEdits) <= term.maxEdits }) {
                    distinct++
                    cueScore += termIdfs[tIdx].coerceAtLeast(0.5) * 0.72
                }
            }
            if (cueScore > bestCueScore || (cueScore == bestCueScore && distinct > bestDistinct)) {
                bestCueScore = cueScore
                bestDistinct = distinct
                bestLocalIdx = localIdx
            }
        }

        val answerLine = slice[bestLocalIdx]
        val answerStartMs = answerLine.start
        val playAtMs = (answerStartMs - LEAD_IN_MS).coerceAtLeast(0L)
        val excerpt = buildExcerpt(slice, bestLocalIdx)
        val passageText = slice.joinToString(" ") { it.text.replace('\n', ' ').trim() }

        return SpokenMoment(
            rank = rank,
            videoId = window.videoId,
            videoTitle = window.videoTitle,
            language = window.language,
            windowStartMs = window.startMs,
            windowEndMs = window.endMs,
            answerStartMs = answerStartMs,
            playAtMs = playAtMs,
            excerpt = excerpt,
            passageText = passageText,
            score = score,
        )
    }

    /**
     * Builds a clean sentence excerpt centered on [bestLocalIdx], joining the following cue if
     * the answering cue does not end on sentence punctuation, without falling back to the window's
     * intro line.
     */
    private fun buildExcerpt(slice: List<SubtitleLine>, bestLocalIdx: Int): String {
        val main = slice[bestLocalIdx].text.replace('\n', ' ').trim()
        val combined = if (
            bestLocalIdx + 1 < slice.size &&
            main.length < 120 &&
            main.lastOrNull() !in setOf('.', '!', '?')
        ) {
            "$main ${slice[bestLocalIdx + 1].text.replace('\n', ' ').trim()}"
        } else {
            main
        }
        return if (combined.length > MAX_EXCERPT_CHARS) {
            combined.take(MAX_EXCERPT_CHARS - 1).trimEnd() + "…"
        } else {
            combined
        }
    }

    private fun rebuildWindows() {
        val builtWindows = ArrayList<Window>()
        val postings = HashMap<String, MutableList<Posting>>()
        var totalLength = 0L

        for (indexed in indexedVideos) {
            val titleStems = AskQuery.parse(indexed.video.title).map { it.stem }.toSet()
            for (track in indexed.tracks) {
                val lines = track.lines
                if (lines.isEmpty()) continue
                val ranges = buildWindowRanges(lines)
                for ((fromIdx, toIdx) in ranges) {
                    val tf = HashMap<String, Int>()
                    val cueStems = ArrayList<Set<String>>(toIdx - fromIdx + 1)
                    var wordCount = 0
                    for (i in fromIdx..toIdx) {
                        val tokens = AskQuery.tokenize(lines[i].text)
                        val stemsInCue = HashSet<String>()
                        for (tok in tokens) {
                            wordCount++
                            val st = AskQuery.stem(tok)
                            if (st.length >= 2) {
                                stemsInCue.add(st)
                                tf[st] = (tf[st] ?: 0) + 1
                            }
                        }
                        cueStems += stemsInCue
                    }
                    val windowId = builtWindows.size
                    val window = Window(
                        id = windowId,
                        videoId = indexed.video.id,
                        videoTitle = indexed.video.title,
                        language = track.language,
                        lines = lines,
                        fromLine = fromIdx,
                        toLine = toIdx,
                        startMs = lines[fromIdx].start,
                        endMs = lines[toIdx].end,
                        length = wordCount,
                        termFreqs = tf,
                        cueStems = cueStems,
                        titleStems = titleStems,
                    )
                    builtWindows += window
                    totalLength += wordCount
                    for ((stem, count) in tf) {
                        postings.getOrPut(stem) { ArrayList() }.add(Posting(windowId, count))
                    }
                }
            }
        }

        windows = builtWindows
        invertedIndex = postings
        vocabularyByFirstChar = postings.keys.groupBy { it[0] }
        avgWindowLength = if (builtWindows.isEmpty()) 1.0 else totalLength.toDouble() / builtWindows.size.toDouble()
    }

    /**
     * Groups contiguous subtitle cues into overlapping 20 to 60 second passage windows.
     * Videos shorter than [MIN_WINDOW_MS] produce a single window spanning the whole track.
     */
    private fun buildWindowRanges(lines: List<SubtitleLine>): List<Pair<Int, Int>> {
        if (lines.isEmpty()) return emptyList()
        val totalSpan = lines.last().end - lines.first().start
        if (totalSpan <= MAX_WINDOW_MS) {
            return listOf(0 to lines.lastIndex)
        }

        val ranges = ArrayList<Pair<Int, Int>>()
        var startIdx = 0
        while (startIdx < lines.size) {
            val startMs = lines[startIdx].start
            var endIdx = startIdx
            while (endIdx + 1 < lines.size) {
                val nextEnd = lines[endIdx + 1].end
                val candidateSpan = nextEnd - startMs
                if (candidateSpan > MAX_WINDOW_MS) break
                endIdx++
                if (candidateSpan >= TARGET_WINDOW_MS) break
            }
            // If trailing tail is shorter than MIN_WINDOW_MS, expand backward if possible
            if (endIdx == lines.lastIndex && (lines[endIdx].end - lines[startIdx].start) < MIN_WINDOW_MS && startIdx > 0) {
                var back = startIdx
                while (back > 0 && (lines[endIdx].end - lines[back - 1].start) <= MAX_WINDOW_MS) {
                    back--
                    if ((lines[endIdx].end - lines[back].start) >= TARGET_WINDOW_MS) break
                }
                if (ranges.lastOrNull() != (back to endIdx)) {
                    ranges += back to endIdx
                }
                break
            }
            ranges += startIdx to endIdx
            if (endIdx == lines.lastIndex) break

            // Advance start by WINDOW_STRIDE_MS
            val nextStartTarget = startMs + WINDOW_STRIDE_MS
            var nextStart = startIdx + 1
            while (nextStart < lines.size && lines[nextStart].start < nextStartTarget) {
                nextStart++
            }
            startIdx = nextStart
        }
        return ranges
    }

    private fun listSrtFiles(): Map<Long, List<Stamp>> =
        dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".srt") }
            .mapNotNull { file ->
                val id = file.name.substringBefore('.').toLongOrNull() ?: return@mapNotNull null
                id to Stamp(file.name, file.length(), file.lastModified())
            }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, files) -> files.sortedBy { it.name } }

    private fun readTrack(id: Long, stamp: Stamp): ParsedTrack? {
        val language = stamp.name.removePrefix("$id.").removeSuffix(".srt")
        val lines = runCatching { Subtitles.parse(File(dir, stamp.name).readText()) }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: return null
        return ParsedTrack(language, lines)
    }

    companion object {
        const val MAX_MOMENTS = 5
        const val MAX_PER_VIDEO = 2
        const val RECHECK_MS = 1_000L
        const val MIN_WINDOW_MS = 20_000L
        const val TARGET_WINDOW_MS = 40_000L
        const val MAX_WINDOW_MS = 60_000L
        const val WINDOW_STRIDE_MS = 20_000L
        const val LEAD_IN_MS = 2_000L
        private const val MAX_EXCERPT_CHARS = 200

        private const val BM25_K1 = 1.2
        private const val BM25_B = 0.75
        private const val MIN_RELEVANCE_SCORE = 1.15
        private const val SINGLE_TERM_STRONG_THRESHOLD = 2.2
    }
}
