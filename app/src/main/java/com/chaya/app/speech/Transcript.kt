package com.chaya.app.speech

import org.json.JSONException
import org.json.JSONObject
import java.util.Locale

/** One word whisper.cpp heard, and when (milliseconds); [p] is how sure it was, from 0 to 1. */
data class Word(val text: String, val start: Long, val end: Long, val p: Float)

/** One stretch of speech as whisper.cpp gave it, its words with their times. */
data class Segment(val start: Long, val end: Long, val text: String, val words: List<Word> = emptyList())

/** What whisper.cpp heard in a video: the language (detected, or the one it was told), and what was said. */
data class Transcript(val language: String, val segments: List<Segment>) {
    /** The subtitle lines: short ones that follow the speech ([SpeechLines]), leaving out the silences it marks. */
    fun lines() = SpeechLines.lines(this)

    companion object {
        /** whisper.cpp's word for a stretch with nothing said in it. */
        fun isMarker(text: String) = text == "[BLANK_AUDIO]" || text == "[ Silence ]" || text == "[SILENCE]"

        /** A word whose length is known only from its start lasts no longer than this many times the usual word's. */
        private const val LONGEST_WORD = 2

        /**
         * What whisper.cpp heard, from the JSON its full output writes (whisper-cli's `-ojf`, which Chaya's bridge
         * writes too): each segment, its tokens put back together into words. A word starts at its DTW time when
         * every word has one, and ends at its last piece's, or twice a usual word's length after it starts if that is
         * later, never past the next word's start. Without DTW times a word has whisper.cpp's own rougher times.
         * Windows' `speech::whisper::parse`, ported with its tests. Null when it is not that JSON.
         */
        fun parse(json: String): Transcript? {
            val cleaned = json.map { if (it.isISOControl() && it != '\n' && it != '\r' && it != '\t') ' ' else it }.joinToString("")
                // A "p" or "t_dtw" whisper.cpp could not compute is written as nan or inf, which JSON has no word for.
                .replace(": -nan", ": null").replace(": nan", ": null").replace(": -inf", ": null").replace(": inf", ": null")
            val root = try {
                JSONObject(cleaned)
            } catch (_: JSONException) {
                return null
            }
            val language = root.optJSONObject("result")?.strictString("language").orEmpty()
            val unspaced = SpeechLines.isUnspaced(language)
            val list = root.optJSONArray("transcription") ?: return null
            var timed = true
            val segments = (0 until list.length()).mapNotNull { i ->
                val s = list.optJSONObject(i) ?: return@mapNotNull null
                val words = mutableListOf<Word>()
                val tokens = s.optJSONArray("tokens")
                for (t in 0 until (tokens?.length() ?: 0)) {
                    val token = tokens!!.optJSONObject(t) ?: continue
                    val text = token.strictString("text")
                    if (text.startsWith("[_") || text.isEmpty()) continue
                    val offsets = token.optJSONObject("offsets") ?: continue
                    val from = offsets.nonNegativeLong("from") ?: continue
                    val to = offsets.nonNegativeLong("to") ?: continue
                    val dtw = token.nonNegativeLong("t_dtw")?.times(10)
                    timed = timed && dtw != null
                    val start = dtw ?: from
                    val end = dtw ?: to
                    val p = (token.opt("p") as? Number)?.toFloat()?.takeIf { !it.isNaN() } ?: 0f
                    if (unspaced) {
                        pushUnspacedToken(words, text, start, end, p)
                    } else {
                        val last = words.lastOrNull()
                        if (last != null && !text.startsWith(' ')) {
                            // A piece of the word before: no space in front of it.
                            words[words.lastIndex] = last.copy(text = last.text + text, end = maxOf(last.end, end), p = minOf(last.p, p))
                        } else {
                            words += Word(SpeechLines.trimStartSpace(text), start, end, p)
                        }
                    }
                }
                val offsets = s.optJSONObject("offsets") ?: return@mapNotNull null
                val segFrom = offsets.nonNegativeLong("from") ?: return@mapNotNull null
                val segTo = offsets.nonNegativeLong("to") ?: return@mapNotNull null
                Segment(
                    segFrom,
                    segTo,
                    SpeechLines.trimSpace(s.strictString("text")),
                    words.filter { SpeechLines.isNotBlankSpace(it.text) },
                )
            }
            val ended = if (timed) endWords(segments) else segments
            return Transcript(language, dropRepeats(ended))
        }

        private fun JSONObject.strictString(key: String): String = opt(key) as? String ?: ""

        private fun JSONObject.nonNegativeLong(key: String): Long? {
            val value = opt(key) ?: return null
            return when (value) {
                is Int -> value.toLong().takeIf { it >= 0L }
                is Long -> value.takeIf { it >= 0L }
                else -> null
            }
        }

        private fun isAsciiAlnum(cp: Int): Boolean =
            (cp in 'a'.code..'z'.code) || (cp in 'A'.code..'Z'.code) || (cp in '0'.code..'9'.code)

        private fun isAsciiCont(cp: Int): Boolean = isAsciiAlnum(cp) || cp == '\''.code || cp == '-'.code

        private fun allCodePoints(s: String, predicate: (Int) -> Boolean): Boolean {
            var i = 0
            while (i < s.length) {
                val cp = s.codePointAt(i)
                if (!predicate(cp)) return false
                i += Character.charCount(cp)
            }
            return true
        }

        private fun pushUnspacedToken(words: MutableList<Word>, text: String, start: Long, end: Long, p: Float) {
            val trimmed = SpeechLines.trimSpace(text)
            if (trimmed.isEmpty()) return
            val hasLeadingSpace = SpeechLines.isWhitespace(text.codePointAt(0))
            val isTrailingPunct = allCodePoints(trimmed) { cp ->
                (!SpeechLines.isAlnum(cp) || SpeechLines.isCombiningMark(cp)) &&
                    !SpeechLines.isWhitespace(cp) &&
                    !SpeechLines.isOpeningPunct(cp)
            }
            val nextFirst = trimmed.codePointAt(0)
            val prev = words.lastOrNull()
            val merge = if (prev == null) {
                false
            } else {
                val prevTrimmed = SpeechLines.trimSpace(prev.text)
                val prevLast = if (prevTrimmed.isEmpty()) -1 else prevTrimmed.codePointBefore(prevTrimmed.length)
                val incompleteUtf8 = '\uFFFD' in text || prev.text.endsWith('\uFFFD')
                val prevIsOpening = prevTrimmed.isNotEmpty() && allCodePoints(prevTrimmed) { SpeechLines.isOpeningPunct(it) }
                val secondIdx = Character.charCount(nextFirst)
                val asciiPair = !hasLeadingSpace &&
                    prevLast >= 0 && isAsciiCont(prevLast) &&
                    (
                        isAsciiCont(nextFirst) ||
                            (nextFirst == '.'.code && secondIdx < trimmed.length && trimmed.codePointAt(secondIdx) in '0'.code..'9'.code)
                        )
                incompleteUtf8 || isTrailingPunct || prevIsOpening || asciiPair
            }
            if (merge && prev != null) {
                val piece = if (isTrailingPunct) trimmed else text
                words[words.lastIndex] = prev.copy(text = prev.text + piece, end = maxOf(prev.end, end), p = minOf(prev.p, p))
            } else {
                val keepSpace = hasLeadingSpace && prev != null && (
                    (SpeechLines.trimSpace(prev.text).let { it.isNotEmpty() && isAsciiAlnum(it.codePointBefore(it.length)) }) ||
                        isAsciiAlnum(nextFirst)
                    )
                words += Word(if (keepSpace) " $trimmed" else trimmed, start, end, p)
            }
        }

        /** Leaves out a segment that says just what the one before said: whisper.cpp, stuck, says one line over and over. */
        private fun dropRepeats(segments: List<Segment>): List<Segment> {
            fun said(s: Segment): String {
                val lower = s.text.lowercase(Locale.ROOT)
                val out = StringBuilder(lower.length)
                var i = 0
                while (i < lower.length) {
                    val cp = lower.codePointAt(i)
                    if (SpeechLines.isAlnum(cp)) out.appendCodePoint(cp)
                    i += Character.charCount(cp)
                }
                return out.toString()
            }
            var last = ""
            return segments.filter { segment ->
                val text = said(segment)
                val repeat = text.isNotEmpty() && text == last
                last = text
                !repeat
            }
        }

        /** Ends each word timed by DTW at its last piece's time, or twice a usual word after its start if later. */
        private fun endWords(segments: List<Segment>): List<Segment> {
            val starts = segments.flatMap { s -> s.words.map { it.start } }
            val lengths = starts.zipWithNext { a, b -> maxOf(0, b - a) }.sorted()
            // The usual word: the median gap from one word's start to the next, between a fifth and a half of a second.
            val usual = (lengths.getOrNull(lengths.size / 2) ?: 400L).coerceIn(200, 500)
            var next = 1
            return segments.map { segment ->
                val count = segment.words.size
                segment.copy(
                    words = segment.words.mapIndexed { i, word ->
                        var until = starts.getOrNull(next++) ?: Long.MAX_VALUE
                        if (i + 1 == count && segment.end > word.start) until = minOf(until, segment.end)
                        word.copy(end = maxOf(minOf(until, maxOf(word.end, word.start + LONGEST_WORD * usual)), word.start))
                    },
                )
            }
        }
    }
}
