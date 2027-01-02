package com.chaya.app.ask

import com.chaya.app.ai.AiClient
import com.chaya.app.ai.AiResult
import com.chaya.app.ai.Ask
import com.chaya.app.ai.Endpoint
import com.chaya.app.subtitles.Subtitles
import java.util.Locale

/**
 * Verifies that every sentence in an AI-generated answer carries at least one valid moment
 * number in `1..maxMoment`, discarding any uncited sentence and stripping out-of-range markers.
 */
object CitationVerifier {

    /** Matches `[1]` or `[1, 2]` — pure ASCII digits/spaces, Android ICU-safe. */
    private val CITATION_GROUP = Regex("""\[(\d+(?:[,\s]+\d+)*)\]""")

    /**
     * Parses [rawText] into verified [CitedSentence] items.
     * Any sentence without at least one citation in `1..maxMoment` is discarded.
     * Returns null if no verified sentences remain.
     */
    fun verify(rawText: String, maxMoment: Int): GroundedAnswer? {
        if (maxMoment <= 0 || rawText.isBlank()) return null
        val rawSentences = splitSentences(rawText)
        val verified = ArrayList<CitedSentence>()
        for (raw in rawSentences) {
            val validCitations = LinkedHashSet<Int>()
            for (match in CITATION_GROUP.findAll(raw)) {
                val nums = match.groupValues[1].split(',', ' ', '\t')
                for (part in nums) {
                    val n = part.trim().toIntOrNull() ?: continue
                    if (n in 1..maxMoment) validCitations.add(n)
                }
            }
            if (validCitations.isEmpty()) continue

            val cleaned = cleanSentenceText(raw)
            if (cleaned.isEmpty()) continue
            verified += CitedSentence(text = cleaned, citations = validCitations.toList())
        }
        return if (verified.isEmpty()) null else GroundedAnswer(verified)
    }

    /**
     * Splits [rawText] into sentences while keeping trailing citation brackets like `"[1]"` or
     * `"[1][2]"` attached to the sentence they follow (whether before or after `.`, `!`, `?`).
     */
    internal fun splitSentences(rawText: String): List<String> {
        val normalized = rawText.replace('\r', '\n')
        val sentences = ArrayList<String>()
        val current = StringBuilder()
        var i = 0
        while (i < normalized.length) {
            val c = normalized[i]
            if (c == '\n') {
                flushSentence(current, sentences)
                i++
                continue
            }
            current.append(c)
            if (c == '.' || c == '!' || c == '?') {
                // Consume any immediately following citation brackets like ". [1]" or ".[1][2]"
                var j = i + 1
                while (j < normalized.length && Subtitles.isSpace(normalized[j]) && normalized[j] != '\n') {
                    j++
                }
                if (j < normalized.length && normalized[j] == '[') {
                    var k = j
                    while (k < normalized.length) {
                        while (k < normalized.length && Subtitles.isSpace(normalized[k]) && normalized[k] != '\n') k++
                        if (k < normalized.length && normalized[k] == '[') {
                            val close = normalized.indexOf(']', k + 1)
                            if (close > k) {
                                current.append(' ').append(normalized.substring(k, close + 1))
                                k = close + 1
                                continue
                            }
                        }
                        break
                    }
                    i = k
                    flushSentence(current, sentences)
                    continue
                }
                // Only split when followed by whitespace or end-of-text (avoids splitting "3.5")
                if (i + 1 == normalized.length || Subtitles.isSpace(normalized[i + 1])) {
                    flushSentence(current, sentences)
                }
            }
            i++
        }
        flushSentence(current, sentences)
        return sentences
    }

    private fun flushSentence(current: StringBuilder, out: MutableList<String>) {
        val trimmed = current.toString().trim { Subtitles.isSpace(it) }
        if (trimmed.isNotEmpty()) out += trimmed
        current.setLength(0)
    }

    private fun cleanSentenceText(raw: String): String {
        val withoutBrackets = CITATION_GROUP.replace(raw, " ")
        val collapsed = Subtitles.words(withoutBrackets).joinToString(" ")
            .replace(" .", ".")
            .replace(" ,", ",")
            .replace(" !", "!")
            .replace(" ?", "?")
            .trim()
        if (collapsed.isEmpty()) return ""
        val last = collapsed.last()
        return if (last == '.' || last == '!' || last == '?') collapsed else "$collapsed."
    }
}

/**
 * Requests a concise grounded answer from the user's configured AI model using only the matched
 * spoken moments, then verifies every sentence through [CitationVerifier].
 */
class AskAnswerer(private val client: AiClient) {

    /**
     * Asks [endpoint] / [model] to synthesize a concise answer to [query] grounded strictly in
     * [moments]. Returns null on AI failure or if no sentence carries a valid citation.
     */
    suspend fun answer(
        endpoint: Endpoint,
        model: String,
        query: String,
        moments: List<SpokenMoment>,
    ): GroundedAnswer? {
        if (moments.isEmpty() || query.isBlank()) return null
        val ask = Ask(
            model = model,
            system = SYSTEM_PROMPT,
            user = buildUserPrompt(query, moments),
            maxTokens = MAX_TOKENS,
        )
        return when (val result = client.ask(endpoint, ask)) {
            is AiResult.Done -> CitationVerifier.verify(result.value, moments.size)
            is AiResult.Failed -> null
        }
    }

    companion object {
        const val MAX_TOKENS = 256

        private const val SYSTEM_PROMPT =
            "You answer a question using ONLY the numbered video transcript moments provided. " +
                "Write 1 to 3 concise sentences in plain prose. " +
                "Every single sentence MUST end with the supporting moment number in square brackets, " +
                "such as [1] or [1][2]. " +
                "Do not include any sentence that is not directly supported by a moment, and do not invent information."

        internal fun buildUserPrompt(query: String, moments: List<SpokenMoment>): String = buildString {
            append("Question: ").append(query.trim()).append("\n\n")
            append("Spoken moments:\n")
            for (m in moments) {
                val sec = m.playAtMs / 1000
                val stamp = String.format(Locale.ROOT, "%d:%02d", sec / 60, sec % 60)
                append("[").append(m.rank).append("] ")
                append(m.videoTitle).append(" (").append(stamp).append("): ")
                append(m.passageText).append("\n")
            }
            append("\nAnswer concisely in 1 to 3 sentences, citing [1]..[")
            append(moments.size)
            append("] on every sentence.")
        }
    }
}
