package com.chaya.app.speech

import java.util.Locale

/** One word a model heard, and when (milliseconds); [p] is how sure it was, from 0 to 1. */
data class Word(val text: String, val start: Long, val end: Long, val p: Float)

/** One stretch of speech as the model gave it, its words with their times. */
data class Segment(val start: Long, val end: Long, val text: String, val words: List<Word> = emptyList())

/** What a model heard in a video: the language (detected, or the one it was told), and what was said. */
data class Transcript(val language: String, val segments: List<Segment>) {
    /** The subtitle lines: short ones that follow the speech ([SpeechLines]), leaving out the silences it marks. */
    fun lines() = SpeechLines.lines(this)

    companion object {
        /** Whisper's word, from a service that runs it, for a stretch with nothing said in it. */
        fun isMarker(text: String) = text == "[BLANK_AUDIO]" || text == "[ Silence ]" || text == "[SILENCE]"

        /**
         * Adds [text], a word or a piece of one with a space before it where one is written, to the [words] heard: a
         * piece without one belongs to the word before. Where a language is written without spaces ([unspaced]) each
         * piece stands alone, but for punctuation and runs of Latin letters.
         */
        internal fun push(words: MutableList<Word>, text: String, start: Long, end: Long, p: Float, unspaced: Boolean) {
            if (unspaced) return pushUnspacedToken(words, text, start, end, p)
            val last = words.lastOrNull()
            if (last != null && !text.startsWith(' ')) {
                words[words.lastIndex] = last.copy(text = last.text + text, end = maxOf(last.end, end), p = minOf(last.p, p))
            } else {
                words += Word(SpeechLines.trimStartSpace(text), start, end, p)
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

        /** Leaves out a segment that says just what the one before said: a model, stuck, says one line over and over. */
        internal fun dropRepeats(segments: List<Segment>): List<Segment> {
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
    }
}
