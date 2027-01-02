package com.chaya.app.cut

import com.chaya.app.subtitles.Chapter
import com.chaya.app.subtitles.Chapters
import com.chaya.app.subtitles.SubtitleLine
import com.chaya.app.subtitles.Subtitles
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln

/**
 * Pure-Kotlin, 100% on-device time-fitted video cut engine.
 *
 * Groups saved [SubtitleLine] items into whole spoken passages on sentence, pause, and chapter boundaries, scores
 * each passage from the transcript alone (TF-IDF term distinctiveness, chapter alignment & coverage, and speech pace),
 * keeps the opening and concluding passages, avoids dangling continuation openings, and fits strictly within the
 * requested target duration (trimming at a [SubtitleLine] edge when whole passages cannot reach 90% of target).
 *
 * Uses [Subtitles.isSpace] for Unicode whitespace tokenization with zero regular expressions so Android ICU regex
 * syntax errors cannot occur.
 */
object CutEngine {

    /** Minimum time-dial target: 2 minutes. */
    const val MIN_TARGET_MS: Long = 120_000L

    /** Minimum fill ratio when video spoken length exceeds the target duration. */
    const val MIN_FILL_RATIO: Double = 0.90

    /** Pause gap between consecutive subtitle lines that starts a new passage. */
    private const val PAUSE_GAP_MS: Long = 1_800L

    /** Target minimum duration before breaking a passage at a sentence boundary. */
    private const val MIN_PASSAGE_MS: Long = 14_000L

    /** Soft cap where we break at the next sentence boundary. */
    private const val MAX_PASSAGE_MS: Long = 45_000L

    /** Hard cap even if no sentence-ending punctuation is present (e.g. unpunctuated auto-captions). */
    private const val HARD_MAX_PASSAGE_MS: Long = 60_000L

    /** Dynamic boost awarded during selection to passages covering a chapter not yet represented. */
    private const val CHAPTER_COVERAGE_BONUS: Double = 0.22

    /** Penalty applied to passages that still open on a dangling continuation phrase. */
    private const val DANGLING_OPENING_PENALTY: Double = 0.45

    private val STOPWORDS: Set<String> = setOf(
        "a", "about", "after", "all", "also", "am", "an", "and", "any", "are", "as", "at",
        "be", "because", "been", "before", "being", "between", "both", "but", "by",
        "can", "could", "did", "do", "does", "doing", "done", "down", "during",
        "each", "else", "even", "ever", "for", "from", "further",
        "get", "got", "had", "has", "have", "having", "he", "her", "here", "hers", "herself", "him", "himself", "his", "how",
        "i", "if", "in", "into", "is", "it", "its", "itself",
        "just", "know", "let", "like", "ll", "m", "me", "might", "more", "most", "much", "must", "my", "myself",
        "no", "nor", "not", "now", "of", "off", "oh", "ok", "okay", "on", "once", "one", "only", "or", "other", "our", "ours", "out", "over", "own",
        "re", "really", "right", "s", "same", "say", "see", "she", "should", "so", "some", "still", "such",
        "t", "than", "that", "the", "their", "theirs", "them", "themselves", "then", "there", "these", "they", "thing", "things", "think", "this", "those", "through", "to", "too",
        "uh", "um", "under", "until", "up", "us", "ve", "very",
        "want", "was", "way", "we", "well", "were", "what", "when", "where", "which", "while", "who", "whom", "why", "will", "with", "would",
        "yeah", "yes", "yet", "you", "your", "yours", "yourself", "alright", "basically",
    )

    private val DANGLING_PREFIXES: List<String> = listOf(
        "and so that's why",
        "and so thats why",
        "so that's why",
        "so thats why",
        "that's why",
        "thats why",
        "and so ",
        "and that's why",
        "and thats why",
        "and that's ",
        "and thats ",
        "but that's ",
        "but thats ",
        "which is why",
        "which means",
        "therefore",
        "because of that",
        "as a result",
        "for that reason",
        "that means",
        "this means",
        "in other words",
        "and then ",
        "so then ",
        "but then ",
        "however,",
        "instead,",
    )

    /**
     * Builds a time-fitted [CutPlan] for [lines] and optional [chapters] targeting [targetDurationMs] milliseconds.
     *
     * Guaranteed invariants when [lines] is non-empty:
     * - All segments are in strict chronological order, non-overlapping, and aligned to [SubtitleLine.start]/[SubtitleLine.end].
     * - `playedDurationMs <= effectiveTargetMs` when `effectiveTargetMs > 0`.
     * - Opening and concluding passages are kept (trimmed at line edges if needed when target is very small).
     */
    fun build(
        lines: List<SubtitleLine>,
        chapters: List<Chapter> = emptyList(),
        videoDurationMs: Long,
        targetDurationMs: Long,
    ): CutPlan {
        val valid = lines.filter { it.end > it.start && it.text.isNotBlank() }
        if (valid.isEmpty()) {
            return CutPlan(videoDurationMs = videoDurationMs.coerceAtLeast(0L), targetDurationMs = targetDurationMs.coerceAtLeast(0L), segments = emptyList())
        }

        val effectiveVideoDuration = maxOf(videoDurationMs, valid.last().end)
        val effectiveTarget = targetDurationMs.coerceIn(1L, effectiveVideoDuration)

        val rawPassages = groupPassages(valid, chapters)
        val scored = scorePassages(valid, rawPassages, chapters)

        val totalSpokenMs = scored.sumOf { it.durationMs }
        if (effectiveTarget >= effectiveVideoDuration || effectiveTarget >= totalSpokenMs) {
            return CutPlan(
                videoDurationMs = effectiveVideoDuration,
                targetDurationMs = effectiveTarget,
                segments = scored.map { it.copy(kept = true) },
            )
        }

        // Mutable working list of segments so we can split a skipped segment on line edges if trimming is needed.
        val working = scored.toMutableList()
        val keptIndices = linkedSetOf<Int>()

        // 1. Always keep opening (0) and closing (last) passages.
        if (working.size == 1) {
            val trimmed = trimPassageFromEnd(valid, working[0], effectiveTarget)
            return CutPlan(
                videoDurationMs = effectiveVideoDuration,
                targetDurationMs = effectiveTarget,
                segments = trimmed,
            )
        }

        val firstSeg = working.first()
        val lastSeg = working.last()
        var usedMs = firstSeg.durationMs + lastSeg.durationMs

        if (usedMs > effectiveTarget) {
            // Even opening + closing exceed target: trim both proportionally on line edges.
            val openBudget = (effectiveTarget / 2).coerceAtLeast(1L)
            val closeBudget = (effectiveTarget - openBudget).coerceAtLeast(1L)
            val openParts = trimPassageFromEnd(valid, firstSeg, openBudget)
            val closeParts = trimPassageFromStart(valid, lastSeg, closeBudget)
            val middle = if (working.size > 2) working.subList(1, working.lastIndex).map { it.copy(kept = false) } else emptyList()
            return CutPlan(
                videoDurationMs = effectiveVideoDuration,
                targetDurationMs = effectiveTarget,
                segments = openParts + middle + closeParts,
            )
        }

        keptIndices += 0
        keptIndices += working.lastIndex

        val coveredChapters = mutableSetOf<Int>()
        firstSeg.chapterIndex?.let { coveredChapters += it }
        lastSeg.chapterIndex?.let { coveredChapters += it }

        // 2. Greedily pick highest-scoring whole passages that fit within the remaining budget.
        while (true) {
            val remainingMs = effectiveTarget - usedMs
            if (remainingMs <= 0L) break

            var bestIdx = -1
            var bestEffectiveScore = Double.NEGATIVE_INFINITY
            for (i in working.indices) {
                if (i in keptIndices) continue
                val seg = working[i]
                if (seg.durationMs > remainingMs) continue
                val chapterBoost = if (seg.chapterIndex != null && seg.chapterIndex !in coveredChapters) {
                    CHAPTER_COVERAGE_BONUS
                } else {
                    0.0
                }
                val eff = seg.score + chapterBoost
                if (eff > bestEffectiveScore) {
                    bestEffectiveScore = eff
                    bestIdx = i
                }
            }
            if (bestIdx < 0) break

            keptIndices += bestIdx
            usedMs += working[bestIdx].durationMs
            working[bestIdx].chapterIndex?.let { coveredChapters += it }
        }

        // Materialize kept flags before potential dangling-opening repair & 90% fill trim.
        for (i in working.indices) {
            working[i] = working[i].copy(kept = i in keptIndices)
        }

        // 3. Repair any kept passage that still opens on a dangling continuation phrase if we can pull in its cause line.
        repairDanglingOpenings(valid, working, effectiveTarget)

        // 4. If whole passages could not reach 90% of target, trim a remaining skipped passage strictly at a SubtitleLine edge.
        val minFillMs = (effectiveTarget * MIN_FILL_RATIO).toLong()
        var currentPlayedMs = working.sumOf { if (it.kept) it.durationMs else 0L }
        while (currentPlayedMs < minFillMs) {
            val remainingMs = effectiveTarget - currentPlayedMs
            if (remainingMs <= 0L) break

            // Pick the highest-scoring skipped passage that can contribute at least one line within remainingMs.
            val candidateIdx = working.indices
                .filter { !working[it].kept }
                .sortedByDescending { idx ->
                    val seg = working[idx]
                    val boost = if (seg.chapterIndex != null && seg.chapterIndex !in coveredChapters) CHAPTER_COVERAGE_BONUS else 0.0
                    seg.score + boost
                }
                .firstOrNull { idx ->
                    canTrimToFit(valid, working[idx], remainingMs)
                } ?: break

            val candidate = working[candidateIdx]
            val replacement = trimPassageFromEnd(valid, candidate, remainingMs)
            val addedMs = replacement.sumOf { if (it.kept) it.durationMs else 0L }
            if (addedMs <= 0L || currentPlayedMs + addedMs > effectiveTarget) break

            working.removeAt(candidateIdx)
            working.addAll(candidateIdx, replacement)
            currentPlayedMs += addedMs
            candidate.chapterIndex?.let { coveredChapters += it }
        }

        return CutPlan(
            videoDurationMs = effectiveVideoDuration,
            targetDurationMs = effectiveTarget,
            segments = working.toList(),
        )
    }

    /**
     * How long the passages [build] chooses from last together: the speech, without the silences between. A cut of this
     * length or longer leaves nothing out.
     */
    fun spokenMs(lines: List<SubtitleLine>, chapters: List<Chapter> = emptyList()): Long {
        val valid = lines.filter { it.end > it.start && it.text.isNotBlank() }
        return if (valid.isEmpty()) 0L else groupPassages(valid, chapters).sumOf { it.endMs - it.startMs }
    }

    /**
     * Tokenizes [text] into lowercase content words using [Subtitles.isSpace] (no regexes).
     * Strips leading/trailing punctuation while keeping internal apostrophes/hyphens.
     */
    fun tokenize(text: String): List<String> {
        val rawWords = Subtitles.words(text)
        if (rawWords.isEmpty()) return emptyList()
        val out = ArrayList<String>(rawWords.size)
        for (raw in rawWords) {
            val cleaned = cleanWord(raw)
            if (cleaned.isNotEmpty() && cleaned !in STOPWORDS) {
                out += cleaned
            }
        }
        return out
    }

    /** Counts all spoken words (including stopwords) using [Subtitles.isSpace] for speech pace scoring. */
    internal fun countAllWords(text: String): Int {
        var count = 0
        for (raw in Subtitles.words(text)) {
            if (cleanWord(raw).isNotEmpty()) count++
        }
        return count
    }

    private fun cleanWord(raw: String): String {
        var start = 0
        var end = raw.length
        while (start < end && !Character.isLetterOrDigit(raw[start])) start++
        while (end > start && !Character.isLetterOrDigit(raw[end - 1])) end--
        if (start >= end) return ""
        return raw.substring(start, end).lowercase(Locale.ROOT)
    }

    internal fun startsWithDanglingConnector(text: String): Boolean {
        val normalized = Subtitles.words(text).joinToString(" ").lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return false
        return DANGLING_PREFIXES.any { prefix -> normalized.startsWith(prefix) }
    }

    private fun endsSentence(text: String): Boolean {
        var i = text.length - 1
        while (i >= 0 && (Subtitles.isSpace(text[i]) || text[i] in "\"'”’)]")) i--
        if (i < 0) return false
        val c = text[i]
        return c == '.' || c == '!' || c == '?' || c == '。' || c == '！' || c == '？'
    }

    private data class RawPassage(
        val firstLineIndex: Int,
        val lastLineIndex: Int,
        val startMs: Long,
        val endMs: Long,
        val chapterIndex: Int?,
    )

    private fun groupPassages(lines: List<SubtitleLine>, chapters: List<Chapter>): List<RawPassage> {
        val passages = mutableListOf<RawPassage>()
        var startIdx = 0
        var currentChapter = if (chapters.isNotEmpty()) Chapters.at(chapters, lines[0].start) else null

        for (i in 1 until lines.size) {
            val prev = lines[i - 1]
            val curr = lines[i]
            val nextChapter = if (chapters.isNotEmpty()) Chapters.at(chapters, curr.start) else null
            val passageDuration = prev.end - lines[startIdx].start
            val gap = curr.start - prev.end

            val chapterBoundary = chapters.isNotEmpty() && nextChapter != currentChapter
            val pauseBoundary = gap >= PAUSE_GAP_MS
            val danglingNext = startsWithDanglingConnector(curr.text)
            val sentenceBoundary = passageDuration >= MIN_PASSAGE_MS && endsSentence(prev.text) && !danglingNext
            val softCapReached = passageDuration >= MAX_PASSAGE_MS && endsSentence(prev.text) && !danglingNext
            val hardCapReached = passageDuration >= HARD_MAX_PASSAGE_MS

            val shouldBreak = when {
                chapterBoundary -> true
                pauseBoundary && !danglingNext -> true
                hardCapReached -> true
                softCapReached -> true
                sentenceBoundary -> true
                else -> false
            }

            if (shouldBreak) {
                passages += RawPassage(
                    firstLineIndex = startIdx,
                    lastLineIndex = i - 1,
                    startMs = lines[startIdx].start,
                    endMs = prev.end,
                    chapterIndex = currentChapter,
                )
                startIdx = i
                currentChapter = nextChapter
            }
        }

        passages += RawPassage(
            firstLineIndex = startIdx,
            lastLineIndex = lines.lastIndex,
            startMs = lines[startIdx].start,
            endMs = lines.last().end,
            chapterIndex = currentChapter,
        )
        return passages
    }

    private fun scorePassages(
        lines: List<SubtitleLine>,
        passages: List<RawPassage>,
        chapters: List<Chapter>,
    ): List<CutSegment> {
        val n = passages.size
        if (n == 0) return emptyList()

        // 1. Tokenize each passage and compute document frequencies for TF-IDF.
        val passageTokens = ArrayList<List<String>>(n)
        val passageWordCounts = IntArray(n)
        val df = HashMap<String, Int>()

        for (i in 0 until n) {
            val p = passages[i]
            val tokens = mutableListOf<String>()
            var totalWords = 0
            for (li in p.firstLineIndex..p.lastLineIndex) {
                val text = lines[li].text
                tokens += tokenize(text)
                totalWords += countAllWords(text)
            }
            passageTokens += tokens
            passageWordCounts[i] = totalWords
            for (unique in tokens.toSet()) {
                df[unique] = (df[unique] ?: 0) + 1
            }
        }

        // Compute raw TF-IDF distinctiveness score per passage (mean TF-IDF across unique content terms,
        // lightly scaled by content-word density so filler passages score low).
        val rawTfIdf = DoubleArray(n)
        var maxTfIdf = 0.0
        for (i in 0 until n) {
            val tokens = passageTokens[i]
            val totalWords = passageWordCounts[i]
            if (tokens.isEmpty() || totalWords == 0) {
                rawTfIdf[i] = 0.0
                continue
            }
            val tf = HashMap<String, Int>()
            for (t in tokens) {
                tf[t] = (tf[t] ?: 0) + 1
            }
            var sumWeight = 0.0
            for ((term, count) in tf) {
                val docFreq = df[term] ?: 1
                val idf = ln((n + 1.0) / (docFreq + 1.0)) + 1.0
                val sublinearTf = 1.0 + ln(count.toDouble())
                sumWeight += sublinearTf * idf
            }
            val contentRatio = tokens.size.toDouble() / totalWords.toDouble()
            val value = (sumWeight / tf.size.toDouble()) * contentRatio
            rawTfIdf[i] = value
            if (value > maxTfIdf) maxTfIdf = value
        }

        // Identify the first passage of each chapter for chapter-boundary alignment reward.
        val firstPassageInChapter = HashSet<Int>()
        if (chapters.isNotEmpty()) {
            var lastCh: Int? = null
            for (i in 0 until n) {
                val ch = passages[i].chapterIndex
                if (ch != null && ch != lastCh) {
                    firstPassageInChapter += i
                    lastCh = ch
                }
            }
        }

        val hasChapters = chapters.isNotEmpty()
        return List(n) { i ->
            val p = passages[i]
            val tfidfNorm = if (maxTfIdf > 0.0) rawTfIdf[i] / maxTfIdf else 0.0
            val paceScore = speechPaceScore(passageWordCounts[i], (p.endMs - p.startMs).coerceAtLeast(1L))
            val chapterAlign = if (i in firstPassageInChapter) 1.0 else 0.0

            var combined = if (hasChapters) {
                0.55 * tfidfNorm + 0.25 * paceScore + 0.20 * chapterAlign
            } else {
                0.70 * tfidfNorm + 0.30 * paceScore
            }

            if (i > 0 && startsWithDanglingConnector(lines[p.firstLineIndex].text)) {
                combined = (combined - DANGLING_OPENING_PENALTY).coerceAtLeast(0.0)
            }

            CutSegment(
                startMs = p.startMs,
                endMs = p.endMs,
                firstLineIndex = p.firstLineIndex,
                lastLineIndex = p.lastLineIndex,
                score = combined,
                kept = false,
                chapterIndex = p.chapterIndex,
            )
        }
    }

    /**
     * Scores speech delivery pace (words per second) in `[0.0, 1.0]`.
     * Clear spoken delivery is ~1.8..3.4 wps; very slow/sparse filler (< 1.0 wps) or garbled bursts (> 5.0 wps) score lower.
     */
    private fun speechPaceScore(wordCount: Int, durationMs: Long): Double {
        if (wordCount <= 0 || durationMs <= 0L) return 0.0
        val wps = wordCount.toDouble() / (durationMs.toDouble() / 1_000.0)
        return when {
            wps in 1.8..3.4 -> 1.0
            wps < 1.8 -> (wps / 1.8).coerceIn(0.0, 1.0)
            else -> (1.0 - abs(wps - 3.4) / 3.0).coerceIn(0.0, 1.0)
        }
    }

    /**
     * If any kept segment (other than the first line of the video) still opens on a dangling continuation phrase,
     * either pulls the preceding line from an adjacent skipped segment (when budget allows) or drops the dangling
     * opening line so a kept passage never begins mid-thought with its cause cut away.
     */
    private fun repairDanglingOpenings(
        lines: List<SubtitleLine>,
        working: MutableList<CutSegment>,
        targetMs: Long,
    ) {
        var i = 1
        while (i < working.size) {
            val seg = working[i]
            if (!seg.kept || seg.firstLineIndex <= 0 || !startsWithDanglingConnector(lines[seg.firstLineIndex].text)) {
                i++
                continue
            }
            val prev = working[i - 1]
            if (!prev.kept && prev.lastLineIndex == seg.firstLineIndex - 1) {
                val extraLine = lines[prev.lastLineIndex]
                val newStartMs = extraLine.start
                val addedMs = seg.startMs - newStartMs
                val playedNow = working.sumOf { if (it.kept) it.durationMs else 0L }
                if (playedNow + addedMs <= targetMs) {
                    if (prev.firstLineIndex == prev.lastLineIndex) {
                        // Absorb the entire 1-line previous skipped segment into this kept segment.
                        working[i] = seg.copy(firstLineIndex = prev.firstLineIndex, startMs = newStartMs)
                        working.removeAt(i - 1)
                        continue
                    } else {
                        val newPrevLast = prev.lastLineIndex - 1
                        working[i - 1] = prev.copy(
                            lastLineIndex = newPrevLast,
                            endMs = lines[newPrevLast].end,
                        )
                        working[i] = seg.copy(
                            firstLineIndex = prev.lastLineIndex,
                            startMs = newStartMs,
                        )
                        continue
                    }
                }
            }
            i++
        }
    }

    private fun canTrimToFit(lines: List<SubtitleLine>, seg: CutSegment, maxDurationMs: Long): Boolean {
        val firstLine = lines[seg.firstLineIndex]
        return (firstLine.end - firstLine.start) <= maxDurationMs
    }

    /**
     * Trims [seg] from its end on strict [SubtitleLine] edges so the kept prefix fits in [maxDurationMs], returning
     * `[keptPrefix, skippedRemainder]` (or `[keptPrefix]` if the whole segment fits, or `[seg.copy(kept = false)]` if
     * even the first line exceeds [maxDurationMs]). Prefers ending at a sentence boundary when within 85% of budget.
     */
    private fun trimPassageFromEnd(
        lines: List<SubtitleLine>,
        seg: CutSegment,
        maxDurationMs: Long,
    ): List<CutSegment> {
        val startMs = lines[seg.firstLineIndex].start
        var bestEndIdx = -1
        var bestSentenceEndIdx = -1
        for (li in seg.firstLineIndex..seg.lastLineIndex) {
            val dur = lines[li].end - startMs
            if (dur <= maxDurationMs) {
                bestEndIdx = li
                if (endsSentence(lines[li].text)) {
                    bestSentenceEndIdx = li
                }
            } else {
                break
            }
        }
        if (bestEndIdx < seg.firstLineIndex) {
            return listOf(seg.copy(kept = false))
        }
        // Prefer ending on a sentence boundary if it still captures at least 75% of the longest fitting prefix.
        val chosenEndIdx = if (bestSentenceEndIdx >= seg.firstLineIndex &&
            (lines[bestSentenceEndIdx].end - startMs) >= ((lines[bestEndIdx].end - startMs) * 0.75).toLong()
        ) {
            bestSentenceEndIdx
        } else {
            bestEndIdx
        }

        val keptPart = seg.copy(
            startMs = startMs,
            endMs = lines[chosenEndIdx].end,
            firstLineIndex = seg.firstLineIndex,
            lastLineIndex = chosenEndIdx,
            kept = true,
        )
        if (chosenEndIdx >= seg.lastLineIndex) {
            return listOf(keptPart)
        }
        val remFirst = chosenEndIdx + 1
        val remainder = seg.copy(
            startMs = lines[remFirst].start,
            endMs = lines[seg.lastLineIndex].end,
            firstLineIndex = remFirst,
            lastLineIndex = seg.lastLineIndex,
            kept = false,
        )
        return listOf(keptPart, remainder)
    }

    /**
     * Trims [seg] from its start on strict [SubtitleLine] edges so the kept suffix fits in [maxDurationMs] (used when
     * preserving the concluding lines of the closing passage under a tight target budget).
     */
    private fun trimPassageFromStart(
        lines: List<SubtitleLine>,
        seg: CutSegment,
        maxDurationMs: Long,
    ): List<CutSegment> {
        val endMs = lines[seg.lastLineIndex].end
        var bestStartIdx = -1
        for (li in seg.lastLineIndex downTo seg.firstLineIndex) {
            val dur = endMs - lines[li].start
            if (dur <= maxDurationMs) {
                bestStartIdx = li
            } else {
                break
            }
        }
        if (bestStartIdx < 0) {
            return listOf(seg.copy(kept = false))
        }
        val keptPart = seg.copy(
            startMs = lines[bestStartIdx].start,
            endMs = endMs,
            firstLineIndex = bestStartIdx,
            lastLineIndex = seg.lastLineIndex,
            kept = true,
        )
        if (bestStartIdx <= seg.firstLineIndex) {
            return listOf(keptPart)
        }
        val remLast = bestStartIdx - 1
        val remainder = seg.copy(
            startMs = lines[seg.firstLineIndex].start,
            endMs = lines[remLast].end,
            firstLineIndex = seg.firstLineIndex,
            lastLineIndex = remLast,
            kept = false,
        )
        return listOf(remainder, keptPart)
    }
}
