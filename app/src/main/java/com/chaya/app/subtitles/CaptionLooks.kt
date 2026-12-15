package com.chaya.app.subtitles

/** One word heard by speech-to-text, with its start and end in milliseconds. */
data class SubtitleWord(val text: String, val start: Long, val end: Long)

/** What the word being said does in a [CaptionLook]. */
enum class WordMotion {
    /** Static: the whole line is drawn without per-word animation. */
    NONE,
    /** The whole line stays up; the active word is drawn in the accent colour. */
    HIGHLIGHT,
    /** Words fill left to right with the accent colour as they are said. */
    FILL,
    /** The active word pops larger in the accent colour and settles. */
    POP,
    /** Only the active word's short group is shown, large, raised to the lower third. */
    ALONE,
}

/**
 * The seven burned-in caption looks, matching Chaya for Windows (`desktop/core/src/export.rs`).
 * [Box] is the default and matches Android's existing white-on-dark-band look.
 */
enum class CaptionLook(
    val label: String,
    val sizeFraction: Float,
    val boxed: Boolean,
    val raised: Boolean,
    val motion: WordMotion,
) {
    BOX("Box", 0.052f, boxed = true, raised = false, motion = WordMotion.NONE),
    OUTLINE("Outline", 0.052f, boxed = false, raised = false, motion = WordMotion.NONE),
    LARGE("Large", 0.075f, boxed = false, raised = false, motion = WordMotion.NONE),
    HIGHLIGHT("Highlight", 0.058f, boxed = false, raised = false, motion = WordMotion.HIGHLIGHT),
    KARAOKE("Karaoke", 0.058f, boxed = false, raised = false, motion = WordMotion.FILL),
    POP("Pop", 0.062f, boxed = false, raised = false, motion = WordMotion.POP),
    ONE_AT_A_TIME("One at a time", 0.095f, boxed = false, raised = true, motion = WordMotion.ALONE),
    ;

    /** Whether this look animates word by word (needs saved word timestamps). */
    val byWord: Boolean get() = motion != WordMotion.NONE

    /** Whether this look animates continuously per frame rather than only on discrete word changes. */
    val isContinuous: Boolean get() = motion == WordMotion.FILL || motion == WordMotion.POP

    companion object {
        /** Looks available even when a video has no saved word timestamps. */
        val staticLooks: List<CaptionLook> = entries.filter { !it.byWord }
    }
}

/**
 * One cue in a clip's burned-in overlay, timed from the clip's start (ms).
 * [words] is non-null only when the look animates by word and the primary line's text matched saved word timestamps;
 * [translation] is always drawn statically below the primary block.
 */
data class CaptionCue(
    val start: Long,
    val end: Long,
    val text: String,
    val translation: String? = null,
    val words: List<SubtitleWord>? = null,
    val groups: List<IntRange> = emptyList(),
)

/**
 * Pure Kotlin helpers for word-level caption matching, grouping, animation progress, and JSON sidecar serialization.
 * Ported from Chaya for Windows (`desktop/core/src/export.rs`).
 */
object CaptionLooks {
    /** How far from a line's start/end Chaya's lines may sit relative to their first and last words (ms). */
    const val WORDS_SLACK_MS = 1_000L

    /** Maximum words and code points shown together by [CaptionLook.ONE_AT_A_TIME]. */
    const val AT_A_TIME_WORDS = 3
    const val AT_A_TIME_CHARS = 16

    /** Duration (ms) for [CaptionLook.POP] to settle from [POP_PEAK_SCALE] to [POP_REST_SCALE]. */
    const val POP_SETTLE_MS = 160L
    const val POP_PEAK_SCALE = 1.25f
    const val POP_REST_SCALE = 1.08f

    /** Accent yellow (`#FFE45C`) matching Chaya for Windows (`Color::Yellow`). */
    const val ACCENT_YELLOW = 0xFFFFE45C.toInt()

    private val PHRASE_END = setOf('.', ',', '!', '?', ';', ':')

    /**
     * [line]'s words with their timestamps: the contiguous run of [words] said within [WORDS_SLACK_MS] of [line]
     * whose trimmed tokens match [line]'s words in order. Returns null for edited lines, downloaded `.srt` files, or
     * empty lines — never guesses timestamps.
     */
    fun wordsOf(line: SubtitleLine, words: List<SubtitleWord>): List<SubtitleWord>? {
        val wanted = Subtitles.words(line.text)
        if (wanted.isEmpty() || words.isEmpty()) return null
        val near = words.filter { w ->
            w.text.trim().isNotEmpty() &&
                w.start + WORDS_SLACK_MS >= line.start &&
                w.end <= line.end + WORDS_SLACK_MS
        }
        val count = wanted.size
        if (near.size < count) return null
        for (start in 0..(near.size - count)) {
            var matched = true
            for (i in 0 until count) {
                if (near[start + i].text.trim() != wanted[i]) {
                    matched = false
                    break
                }
            }
            if (matched) return near.subList(start, start + count)
        }
        return null
    }

    /**
     * [CaptionLook.ONE_AT_A_TIME] word groups as inclusive [IntRange] indices into [words]: at most [AT_A_TIME_WORDS]
     * words and [AT_A_TIME_CHARS] characters (including spaces), ending a group immediately after a word that ends
     * with punctuation (`. , ! ? ; :`).
     */
    fun oneAtATimeGroups(words: List<SubtitleWord>): List<IntRange> {
        if (words.isEmpty()) return emptyList()
        val out = mutableListOf<IntRange>()
        var from = 0
        var chars = 0
        for (i in words.indices) {
            val trimmed = words[i].text.trim()
            val len = trimmed.codePointCount(0, trimmed.length)
            if (i > from && (i - from >= AT_A_TIME_WORDS || chars + 1 + len > AT_A_TIME_CHARS)) {
                out += from until i
                from = i
                chars = 0
            }
            chars += if (i > from) 1 + len else len
            if (trimmed.isNotEmpty() && trimmed.last() in PHRASE_END) {
                out += from..i
                from = i + 1
                chars = 0
            }
        }
        if (from < words.size) out += from until words.size
        return out
    }

    /**
     * Index of the active word at [ms] (clip-relative ms): a word stays active from its start until the next word
     * starts, and none is active before the first word starts.
     */
    fun activeWordIndex(words: List<SubtitleWord>, ms: Long): Int? {
        for (i in words.indices.reversed()) {
            if (words[i].start <= ms) return i
        }
        return null
    }

    /** Which [oneAtATimeGroups] range shows when [activeWord] is active (the first group before any word starts). */
    fun groupFor(groups: List<IntRange>, activeWord: Int?): IntRange {
        if (groups.isEmpty()) return IntRange.EMPTY
        return activeWord?.let { idx -> groups.firstOrNull { idx in it } } ?: groups.first()
    }

    /** Fill progress in `0f..1f` for [word] at [ms] in [CaptionLook.KARAOKE]. */
    fun karaokeFill(word: SubtitleWord, ms: Long): Float = when {
        ms <= word.start -> 0f
        ms >= word.end || word.end <= word.start -> 1f
        else -> ((ms - word.start).toFloat() / (word.end - word.start)).coerceIn(0f, 1f)
    }

    /** Scale multiplier for the active [word] at [ms] in [CaptionLook.POP]: [POP_PEAK_SCALE] settling to [POP_REST_SCALE]. */
    fun popScale(word: SubtitleWord, ms: Long): Float {
        val elapsed = (ms - word.start).coerceAtLeast(0L)
        if (elapsed >= POP_SETTLE_MS) return POP_REST_SCALE
        val t = elapsed.toFloat() / POP_SETTLE_MS.toFloat()
        return POP_PEAK_SCALE + (POP_REST_SCALE - POP_PEAK_SCALE) * t
    }

    /**
     * Builds clip-relative [CaptionCue]s for [lines] (and optional [translated] lines, same size as [lines]) over
     * `[start, end)` in video time. Matches [words] in video time before slicing so lines crossing a clip edge still
     * animate their words accurately, and keeps translations separate so only the primary language animates.
     */
    fun cues(
        lines: List<SubtitleLine>,
        translated: List<String?>?,
        words: List<SubtitleWord>,
        look: CaptionLook,
        start: Long,
        end: Long,
    ): List<CaptionCue> {
        val hasTranslation = translated != null && translated.size == lines.size
        val out = mutableListOf<CaptionCue>()
        for (i in lines.indices) {
            val line = lines[i]
            if (line.end <= start || line.start >= end) continue
            val cueStart = maxOf(line.start, start) - start
            val cueEnd = minOf(line.end, end) - start
            val matched = if (look.byWord && words.isNotEmpty()) {
                wordsOf(line, words)?.map { w -> SubtitleWord(w.text.trim(), w.start - start, w.end - start) }
            } else {
                null
            }
            val groups = if (look == CaptionLook.ONE_AT_A_TIME && matched != null) oneAtATimeGroups(matched) else emptyList()
            val tr = if (hasTranslation) translated[i]?.trim()?.takeIf { it.isNotEmpty() } else null
            out += CaptionCue(cueStart, cueEnd, line.text, tr, matched, groups)
        }
        return out
    }

    /** Encodes [words] to compact JSON for `<id>.words.json`: `[[text, start, end], ...]`. */
    fun encodeWords(words: List<SubtitleWord>): String = buildString {
        append('[')
        words.forEachIndexed { index, w ->
            if (index > 0) append(',')
            append('[')
            appendJsonString(this, w.text)
            append(',').append(w.start).append(',').append(w.end).append(']')
        }
        append(']')
    }

    private fun appendJsonString(sb: StringBuilder, text: String) {
        sb.append('"')
        for (c in text) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') {
                    sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
    }

    /** Decodes [words] from `<id>.words.json`; returns an empty list on invalid JSON. */
    fun decodeWords(json: String): List<SubtitleWord> {
        var i = 0
        val n = json.length
        fun skipWs() {
            while (i < n && (json[i] == ' ' || json[i] == '\n' || json[i] == '\r' || json[i] == '\t')) i++
        }
        fun readString(): String? {
            skipWs()
            if (i >= n || json[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < n) {
                val c = json[i++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    if (i >= n) return null
                    when (val esc = json[i++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 > n) return null
                            val hex = json.substring(i, i + 4).toIntOrNull(16) ?: return null
                            sb.append(hex.toChar())
                            i += 4
                        }
                        else -> return null
                    }
                } else {
                    sb.append(c)
                }
            }
            return null
        }
        fun readLong(): Long? {
            skipWs()
            val start = i
            if (i < n && json[i] == '-') i++
            val digitsStart = i
            while (i < n && json[i] in '0'..'9') i++
            if (i == digitsStart) return null
            return json.substring(start, i).toLongOrNull()
        }
        skipWs()
        if (i >= n || json[i] != '[') return emptyList()
        i++
        val out = mutableListOf<SubtitleWord>()
        skipWs()
        if (i < n && json[i] == ']') return out
        while (i < n) {
            skipWs()
            if (i >= n || json[i] != '[') return emptyList()
            i++
            val text = readString()?.trim() ?: return emptyList()
            skipWs()
            if (i >= n || json[i++] != ',') return emptyList()
            val start = readLong() ?: return emptyList()
            skipWs()
            if (i >= n || json[i++] != ',') return emptyList()
            val end = readLong() ?: return emptyList()
            skipWs()
            if (i >= n || json[i++] != ']') return emptyList()
            if (text.isNotEmpty()) out += SubtitleWord(text, start, end)
            skipWs()
            if (i >= n) return emptyList()
            when (json[i++]) {
                ',' -> continue
                ']' -> return out
                else -> return emptyList()
            }
        }
        return emptyList()
    }
}
