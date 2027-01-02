package com.chaya.app.ask

import com.chaya.app.find.fold
import com.chaya.app.subtitles.Subtitles

/**
 * Query parsing, question detection, stop-word filtering, lightweight morphological stemming,
 * and bounded Damerau-Levenshtein edit distance for Library question answering.
 *
 * Uses [fold] for Unicode case/accent folding and [Subtitles.isSpace] for Android ICU-safe
 * whitespace splitting (no `(?U)\s+` regexes).
 */
object AskQuery {

    /** A parsed content term from a user's question. */
    data class Term(
        val folded: String,
        val stem: String,
        val maxEdits: Int,
    )

    /**
     * What a question opens with. Words that as often open a title ("is", "do", "show", "find") are left out: what is
     * taken for a question leaves the ordinary search, so only a clear one is.
     */
    private val QUESTION_STARTERS = setOf("who", "what", "where", "when", "why", "how", "which", "whom", "whose")

    private val STOP_WORDS = setOf(
        // Question & meta words
        "who", "what", "where", "when", "why", "how", "which", "whom", "whose",
        "someone", "somebody", "anyone", "anybody", "person", "people",
        "explain", "explained", "explaining", "explains",
        "say", "said", "says", "saying", "talk", "talked", "talking", "talks",
        "tell", "told", "telling", "tells", "mention", "mentioned", "mentions",
        "video", "videos", "clip", "clips",
        // Common English function words
        "the", "a", "an", "and", "or", "but", "if", "then", "than", "so", "as",
        "is", "are", "was", "were", "be", "been", "being", "am",
        "do", "does", "did", "done", "doing",
        "have", "has", "had", "having",
        "can", "could", "will", "would", "shall", "should", "may", "might", "must",
        "to", "of", "in", "on", "at", "by", "for", "with", "about", "from", "into", "onto",
        "up", "down", "out", "off", "over", "under", "through", "during", "between",
        "this", "that", "these", "those", "it", "its", "they", "them", "their", "theirs",
        "we", "us", "our", "ours", "you", "your", "yours", "i", "me", "my", "mine",
        "he", "him", "his", "she", "her", "hers",
        "not", "no", "nor", "only", "just", "very", "really", "actually", "also", "too",
        "more", "most", "some", "any", "all", "each", "both", "few", "much", "many",
        "here", "there", "now", "still", "even", "such", "own", "same",
        "get", "gets", "got", "getting", "make", "makes", "made", "making",
        "need", "needs", "needed", "needing", "want", "wants", "wanted",
        "use", "uses", "used", "using", "put", "puts", "putting",
        "go", "goes", "going", "went", "come", "comes", "came",
        "way", "thing", "things", "part", "one", "two",
    )

    /**
     * Whether [query] is clearly a question, by its question mark or its first word, and opens the answer panel.
     * Any other words, however many, stay in the ordinary search of titles and lines said
     * ([com.chaya.app.downloads.SaidRow]).
     */
    fun isQuestion(query: String): Boolean {
        val trimmed = query.trim { Subtitles.isSpace(it) }
        if (trimmed.isEmpty()) return false
        val rawTokens = tokenize(trimmed)
        if (rawTokens.isEmpty()) return false
        val content = parse(trimmed)
        if (content.isEmpty()) return false
        if ('?' in trimmed) return true
        return rawTokens.size >= 2 && rawTokens.first() in QUESTION_STARTERS
    }

    /**
     * Extracts content terms from [query]: folds case/accents, splits words, removes question
     * words and stop words, stems each word, and deduplicates by stem.
     */
    fun parse(query: String): List<Term> {
        val seen = HashSet<String>()
        val terms = ArrayList<Term>()
        for (token in tokenize(query)) {
            if (token.length < 2 || token in STOP_WORDS) continue
            val stemmed = stem(token)
            if (stemmed.length < 2 || stemmed in STOP_WORDS) continue
            if (seen.add(stemmed)) {
                terms += Term(
                    folded = token,
                    stem = stemmed,
                    maxEdits = maxEditsFor(token),
                )
            }
        }
        return terms
    }

    /**
     * Tokenizes [text] into lowercase, accent-folded words (runs of letters and digits).
     * Splits on Unicode whitespace ([Subtitles.isSpace]) and punctuation; strips possessive `'s`.
     */
    fun tokenize(text: String): List<String> {
        val folded = fold(text)
        val tokens = ArrayList<String>()
        val current = StringBuilder()
        var i = 0
        while (i < folded.length) {
            val cp = folded.codePointAt(i)
            val width = Character.charCount(cp)
            val isWordChar = if (cp < 0x80) {
                cp in 'a'.code..'z'.code || cp in '0'.code..'9'.code
            } else {
                Character.isAlphabetic(cp) || Character.isDigit(cp)
            }
            if (isWordChar) {
                current.appendCodePoint(cp)
            } else if (cp == '\''.code && current.isNotEmpty() && i + width < folded.length) {
                val next = folded[i + width]
                if (next == 's' && (i + width + 1 == folded.length || !isAsciiAlphaNum(folded[i + width + 1]))) {
                    // Drop possessive 's
                    i += width
                } else if (next in 'a'..'z') {
                    // Contraction (e.g. don't -> dont)
                } else {
                    flushToken(current, tokens)
                }
            } else {
                flushToken(current, tokens)
            }
            i += width
        }
        flushToken(current, tokens)
        return tokens
    }

    private fun isAsciiAlphaNum(c: Char): Boolean = c in 'a'..'z' || c in '0'..'9'

    private fun flushToken(current: StringBuilder, tokens: MutableList<String>) {
        if (current.isNotEmpty()) {
            tokens += current.toString()
            current.setLength(0)
        }
    }

    /**
     * Lightweight English morphological stemmer on already-folded tokens so inflected forms
     * ("resting"/"rests"/"rested"/"rest", "baking"/"baked"/"bakes"/"bake", "leaves"/"leaf",
     * "berries"/"berry") map to the same stem.
     */
    fun stem(token: String): String {
        if (token.length < 4 || !token.all { it in 'a'..'z' }) return token
        var w = token

        // Plurals & third-person singular
        when {
            w.endsWith("ies") && w.length > 4 -> w = w.dropLast(3) + "y"
            w.endsWith("ves") && w.length > 4 -> w = w.dropLast(3) + "f"
            w.endsWith("sses") && w.length > 5 -> w = w.dropLast(2)
            (w.endsWith("ches") || w.endsWith("shes") || w.endsWith("xes") || w.endsWith("zes")) && w.length > 4 ->
                w = w.dropLast(2)
            w.endsWith("s") && !w.endsWith("ss") && !w.endsWith("us") && !w.endsWith("is") && w.length > 3 ->
                w = w.dropLast(1)
        }

        // Progressive / past tense / derivational suffixes
        when {
            w.endsWith("ation") && w.length > 6 -> w = w.dropLast(5)
            w.endsWith("tion") && w.length > 5 -> w = w.dropLast(4)
            w.endsWith("ment") && w.length > 5 -> w = w.dropLast(4)
            w.endsWith("ness") && w.length > 5 -> w = w.dropLast(4)
            w.endsWith("ing") && w.length > 5 -> {
                val base = w.dropLast(3)
                w = stripDoubledConsonant(base)
            }
            w.endsWith("ied") && w.length > 4 -> w = w.dropLast(3) + "y"
            w.endsWith("ed") && w.length > 4 -> {
                val base = w.dropLast(2)
                w = stripDoubledConsonant(base)
            }
            w.endsWith("er") && w.length > 5 -> {
                val base = w.dropLast(2)
                w = stripDoubledConsonant(base)
            }
            w.endsWith("ly") && w.length > 4 -> w = w.dropLast(2)
        }

        // Silent-e normalization so "bake"/"bak", "slice"/"slic", "scrape"/"scrap" align with -ing/-ed forms
        if (w.endsWith("e") && w.length > 3 && !w.endsWith("ee") && !w.endsWith("le")) {
            w = w.dropLast(1)
        }
        return w
    }

    private fun stripDoubledConsonant(base: String): String {
        if (base.length >= 3) {
            val last = base.last()
            if (last == base[base.length - 2] && last !in "aeioulsz") {
                return base.dropLast(1)
            }
        }
        return base
    }

    /** Bounded edit distance allowance: 0 for short words or digits, 1 for 4–7 letters, 2 for 8+. */
    fun maxEditsFor(token: String): Int = when {
        token.any { it in '0'..'9' } -> 0
        token.length >= 8 -> 2
        token.length >= 4 -> 1
        else -> 0
    }

    /**
     * Bounded Damerau-Levenshtein edit distance between [a] and [b].
     * Returns [Int.MAX_VALUE] if the true distance exceeds [maxEdits].
     */
    fun boundedEditDistance(a: String, b: String, maxEdits: Int): Int {
        if (maxEdits <= 0) return if (a == b) 0 else Int.MAX_VALUE
        if (a == b) return 0
        val lenA = a.length
        val lenB = b.length
        if (kotlin.math.abs(lenA - lenB) > maxEdits) return Int.MAX_VALUE
        if (lenA == 0 || lenB == 0) return maxOf(lenA, lenB)
        // For single-edit allowance, require matching first character to avoid noisy matches
        if (maxEdits == 1 && a[0] != b[0]) return Int.MAX_VALUE

        var prevPrev = IntArray(lenB + 1)
        var prev = IntArray(lenB + 1) { it }
        var curr = IntArray(lenB + 1)

        for (i in 1..lenA) {
            curr[0] = i
            var rowMin = curr[0]
            val ca = a[i - 1]
            for (j in 1..lenB) {
                val cb = b[j - 1]
                val cost = if (ca == cb) 0 else 1
                var best = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
                if (i > 1 && j > 1 && ca == b[j - 2] && a[i - 2] == cb) {
                    best = minOf(best, prevPrev[j - 2] + 1)
                }
                curr[j] = best
                if (best < rowMin) rowMin = best
            }
            if (rowMin > maxEdits) return Int.MAX_VALUE
            val tmp = prevPrev
            prevPrev = prev
            prev = curr
            curr = tmp
        }
        val dist = prev[lenB]
        return if (dist <= maxEdits) dist else Int.MAX_VALUE
    }
}
