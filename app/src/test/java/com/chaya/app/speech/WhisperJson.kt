package com.chaya.app.speech

import org.json.JSONException
import org.json.JSONObject

/**
 * Reads the whisper.cpp output Windows' tests recorded (desktop/core/tests/fixtures), so the phone's line cutting is
 * tested on the same real speech: Windows' `speech::whisper::parse`. The phone itself runs no whisper.cpp; how words are
 * put together and repeats dropped is the app's own ([Transcript]).
 */
object WhisperJson {
    /** A word whose length is known only from its start lasts no longer than this many times the usual word's. */
    private const val LONGEST_WORD = 2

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
                Transcript.push(words, text, start, end, p, unspaced)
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
        return Transcript(language, Transcript.dropRepeats(ended))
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
