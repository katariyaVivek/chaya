package com.chaya.app.find

import com.chaya.app.subtitles.Subtitles
import java.text.Normalizer
import java.util.Locale

/**
 * Finding by words in a list of names: what the find boxes of the Library, History, Bookmarks and the tabs keep, and
 * what the address bar offers. Ported from Chaya for Windows (`desktop/core/src/find.rs`) and held to the same cases
 * (`desktop/core/tests/fixtures/find.json`); [com.chaya.app.subtitles.LineSearch] finds lines by the same rules.
 *
 * As typed first: every word of the query, in any order, each anywhere in the name, whatever its case, accents or
 * lettering ("ecole" finds "École", "full" finds "𝗙𝘂𝗹𝗹"), and across what splits a word ("spiderman" finds
 * "Spider-Man"). Only when nothing in the whole list holds the words as typed are misspellings forgiven, and then only
 * the names nearest to them are kept: a search that finds something never has guesses mixed into it.
 *
 * How much is forgiven follows a word's length ([slipsIn]), as short words are near too many others: none under four
 * letters, one from four, two from eight, and a wrong first letter counts as two, being rare. A slip is a letter wrong,
 * missing, added, or swapped with the next. Numbers are never guessed at ("2024" is not "2023"), nor are scripts
 * written without spaces, nor addresses. `docs/FIND.md` has what these were chosen from.
 */

/** The letters from which one slip is forgiven in a word. */
private const val ONE_SLIP = 4

/** The letters from which a word with a slip may be only the start of the one in the name (typing not finished). */
private const val ONE_SLIP_UNFINISHED = 5

/** The letters from which two slips are forgiven. */
private const val TWO_SLIPS = 8

/**
 * The letters a word needs to be found while it is still being typed across split words ("spiderm" in "Spider-Man");
 * a shorter one must end where a word does ("us" finds "U.S.", not "U Sand").
 */
private const val JOINED = 4

/**
 * [text] as it is searched: lower case, without accents, fancy lettering as plain ("𝗙𝘂𝗹𝗹", "ｆｕｌｌ"), letters some
 * languages write as two ("ß", "æ") as two, any space or line break as one space, and nothing that does not show.
 */
fun fold(text: String): String = StringBuilder(text.length).also { foldInto(text, it) {} }.toString()

/** Folds [text] onto [out], calling [each] with how many characters each of its code points became. */
internal inline fun foldInto(text: String, out: StringBuilder, each: (Int) -> Unit) {
    var i = 0
    while (i < text.length) {
        val point = text.codePointAt(i)
        val before = out.length
        when {
            point <= 0xFFFF && Subtitles.isSpace(point.toChar()) -> out.append(' ')
            point in 'A'.code..'Z'.code -> out.append((point + 32).toChar())
            point < 0x80 -> out.append(point.toChar())
            !isUnseen(point) -> foldCharacter(point, out)
        }
        each(out.length - before)
        i += Character.charCount(point)
    }
}

internal fun foldCharacter(point: Int, out: StringBuilder) {
    // Lower case before taking apart and after: "𝗙" has no lower case until it is an "F".
    val lower = String(Character.toChars(point)).lowercase(Locale.ROOT)
    val parts = Normalizer.normalize(lower, Normalizer.Form.NFKD).lowercase(Locale.ROOT)
    var i = 0
    while (i < parts.length) {
        val part = parts.codePointAt(i)
        when (part) {
            'ß'.code -> out.append("ss")
            'æ'.code -> out.append("ae")
            'œ'.code -> out.append("oe")
            'ø'.code -> out.append('o')
            'đ'.code, 'ð'.code -> out.append('d')
            'ł'.code -> out.append('l')
            'ı'.code -> out.append('i')
            'þ'.code -> out.append("th")
            0x2018, 0x2019, 0x02BC -> out.append('\'')
            else -> if (!isAccent(part)) out.appendCodePoint(part)
        }
        i += Character.charCount(part)
    }
}

/**
 * An accent, as taking a letter apart leaves it (the "´" of "é"): the combining marks Latin, Greek and Cyrillic letters
 * are written with. Other scripts' marks (Devanagari's vowel signs) are part of the word, and stay.
 */
private fun isAccent(point: Int): Boolean =
    point in 0x300..0x36F || point in 0x1AB0..0x1AFF || point in 0x1DC0..0x1DFF ||
        point in 0x20D0..0x20FF || point in 0xFE20..0xFE2F

/**
 * Characters that show nothing, which copied titles are full of: joiners, direction marks, soft hyphens, and the
 * selectors that say how an emoji is drawn.
 */
internal fun isUnseen(point: Int): Boolean =
    point == 0xAD || point in 0x200B..0x200F || point in 0x202A..0x202E || point in 0x2060..0x2069 ||
        point in 0xFE00..0xFE0F || point == 0xFEFF

private fun isNumber(point: Int): Boolean = if (point < 0x80) {
    point in '0'.code..'9'.code
} else {
    when (Character.getType(point).toByte()) {
        Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> true
        else -> false
    }
}

/** Whether [point] is part of a word: a letter, a digit, or a mark written on one. */
private fun inWord(point: Int): Boolean {
    if (point < 0x80) return point in 'a'.code..'z'.code || point in '0'.code..'9'.code || point in 'A'.code..'Z'.code
    if (Character.isAlphabetic(point) || isNumber(point)) return true
    return when (Character.getType(point).toByte()) {
        Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> true
        else -> false
    }
}

/** Signs that mean something beside a word, so are looked for with it: "50%", "C++", "#shorts". */
private const val SIGNS = "%#+$€£¥₹@&"

private fun isSign(point: Int): Boolean = point <= 0xFFFF && point.toChar() in SIGNS

/**
 * Scripts written without spaces between words, where a "word" is a whole phrase and one character is much of its
 * meaning: a different one is another word, not a slip.
 */
private fun isUnspaced(point: Int): Boolean =
    point in 0xE00..0xEFF || point in 0x1000..0x109F || point in 0x1780..0x17FF || point in 0x3040..0x30FF ||
        point in 0x3400..0x9FFF || point in 0xF900..0xFAFF || point in 0x20000..0x3FFFF

private fun codePoints(text: String, keep: (Int) -> Boolean): IntArray {
    val out = IntArray(text.length)
    var count = 0
    var i = 0
    while (i < text.length) {
        val point = text.codePointAt(i)
        if (keep(point)) out[count++] = point
        i += Character.charCount(point)
    }
    return out.copyOf(count)
}

/**
 * The words of a folded text, as pairs of places in it (start, end, start, end, ...): runs of letters, digits and
 * marks, an apostrophe inside a word being part of it ("don't").
 */
private fun wordsIn(folded: String): IntArray {
    var places = IntArray(32)
    var count = 0
    var start = -1
    var last = 0
    fun end() {
        if (count + 2 > places.size) places = places.copyOf(places.size * 2)
        places[count++] = start
        places[count++] = last
        start = -1
    }
    var i = 0
    while (i < folded.length) {
        val point = folded.codePointAt(i)
        val next = i + Character.charCount(point)
        if (inWord(point)) {
            if (start < 0) start = i
            last = next
        } else if (start >= 0 && !(point == '\''.code && last == i)) {
            end()
        }
        i = next
    }
    if (start >= 0) end()
    return places.copyOf(count)
}

/**
 * Something in a list, ready to be searched: its [names], and beside them what is only searched as typed ([also], an
 * address, whose jumble of letters would be near anything).
 */
class FindText(names: List<String>, also: List<String> = emptyList()) {
    // A line each: a break ends a word whatever comes next, and folding leaves none in a name.
    internal val names: String = names.joinToString("\n", transform = ::fold)
    internal val folded: String = if (also.isEmpty()) this.names else (listOf(this.names) + also.map(::fold)).joinToString("\n")
}

/** One word looked for: as [typed], folded, without the punctuation at its ends. */
internal class Word private constructor(val typed: String, private val bare: IntArray) {

    private val splitsNumber = splitsNumber(codePoints(typed) { true })

    /**
     * Its letters and digits alone: "spider-man" is "spiderman", "#shorts" is "shorts". Null for digits split by a point
     * or colon, another number without it ("3.5" is not "35").
     */
    private val plain: String? = if (splitsNumber) null else String(bare, 0, bare.size)

    /**
     * Whether it is also found across split words: not with a sign in it, which bare letters would lose ("R&B"), nor
     * with digits split by a point or colon ("3.5" is not "35").
     */
    private val joins = typed.none { it in SIGNS } && !splitsNumber

    val slips = slipsIn(typed, bare)

    /** Whether [folded] holds it as typed. */
    fun isIn(folded: String): Boolean = typed in folded || (joins && across(folded, wordsIn(folded)) != null)

    /**
     * Calls [each] with the places in [text], of any length, where it may run across split words: each worth looking at
     * the line it is in ([isIn]). Every place it does is among them; told without taking [text] apart into words, to be
     * quick.
     */
    fun mayRunAcross(text: String, each: (Int) -> Unit) {
        if (!joins) return
        val first = String(bare, 0, 1)
        var at = text.indexOf(first)
        while (at >= 0) {
            if ((at == 0 || !inWord(text.codePointBefore(at))) && runsFrom(text, at)) each(at)
            at = text.indexOf(first, at + first.length)
        }
    }

    private fun runsFrom(text: String, start: Int): Boolean {
        var met = 0
        var i = start
        while (i < text.length && met < bare.size) {
            val point = text.codePointAt(i)
            i += Character.charCount(point)
            if (point == '\n'.code) return false
            if (!inWord(point)) continue
            if (point != bare[met]) return false
            met++
        }
        return met == bare.size
    }

    /**
     * Where in [folded], whose words are at [words], it runs across them from the start of one: "spiderman" across
     * "Spider-Man".
     */
    fun across(folded: String, words: IntArray): IntRange? {
        if (!joins) return null
        for (first in words.indices step 2) acrossFrom(folded, words, first)?.let { return it }
        return null
    }

    private fun acrossFrom(folded: String, words: IntArray, first: Int): IntRange? {
        var met = 0
        for (word in first until words.size step 2) {
            // Another name, or a number going on into the next ("35" is not "3.5").
            if (word > first) {
                if (hasBreak(folded, words[word - 1], words[word])) return null
                if (isNumber(folded.codePointBefore(words[word - 1])) && isNumber(folded.codePointAt(words[word]))) return null
            }
            var i = words[word]
            while (i < words[word + 1]) {
                val point = folded.codePointAt(i)
                i += Character.charCount(point)
                if (point == '\''.code) continue
                if (met == bare.size) return if (bare.size >= JOINED) words[first] until words[word + 1] else null
                if (point != bare[met]) return null
                met++
            }
            if (met == bare.size) return words[first] until words[word + 1]
        }
        return null
    }

    /** Where [folded], whose words are at [words], holds it, its signs and punctuation let go. */
    fun held(folded: String, words: IntArray): IntRange? = place(folded, typed) ?: plain?.let { place(folded, it) } ?: across(folded, words)

    private fun place(folded: String, word: String): IntRange? =
        folded.indexOf(word).takeIf { it >= 0 }?.let { it until it + word.length }

    /** The nearest to it of the words of [folded], at [words], slips forgiven: how far, and where. */
    fun nearest(folded: String, words: IntArray): Pair<Int, IntRange>? {
        if (slips == 0) return null
        var least = FAR
        var where = IntRange.EMPTY
        fun meet(start: Int, end: Int) {
            val far = far(folded, start, end)
            if (far < least) {
                least = far
                where = start until end
            }
        }
        for (w in words.indices step 2) {
            val start = words[w]
            val end = words[w + 1]
            meet(start, end)
            // It with the next as one ("spidrman" is near "Spider-Man"), and what follows an apostrophe in it ("ecolle"
            // is near "l'école").
            if (w + 2 < words.size && !hasBreak(folded, end, words[w + 2])) meet(start, words[w + 3])
            for (i in start until end) if (folded[i] == '\'') meet(i + 1, end)
        }
        return if (least == FAR) null else least to where
    }

    /**
     * How far it is from what [folded] has from [start] to [end], a word (or two together). Nearly every word is told
     * apart by being too short or by its first letters, which is quick; the slips are counted for the few left.
     */
    private fun far(folded: String, start: Int, end: Int): Int {
        // A string's characters are never fewer than its letters
        if (end - start + slips < bare.size) return FAR
        val first = folded.codePointAt(start)
        if (first != bare[0]) {
            if (slips < 2) return FAR
            // A wrong first letter is the only slip, so what follows it is right: one changed, put in, or left out
            var next = start + Character.charCount(first)
            while (next < end && !inWord(folded.codePointAt(next))) next++
            val second = if (next < end) folded.codePointAt(next) else return FAR
            if (second != bare[1] && second != bare[0] && first != bare[1]) return FAR
        }
        return distance(codePoints(folded.substring(start, end), ::inWord))
    }

    /**
     * How far it is from [word], or from the start of it: twice the slips, and one more for only the start, so of two as
     * near the whole word is nearer. [FAR] when it takes more slips than it is forgiven.
     */
    private fun distance(word: IntArray): Int {
        if (word.isEmpty()) return FAR
        val wrongFirst = if (word[0] != bare[0]) 1 else 0
        val forgiven = slips - wrongFirst
        if (forgiven <= 0 || bare.size > word.size + forgiven) return FAR
        // Letters past this are too many put in, for the whole word; only its start is still in play.
        val reach = minOf(word.size, bare.size + forgiven)
        var before = IntArray(reach + 1)
        var above = IntArray(reach + 1) { it }
        var row = IntArray(reach + 1)
        for (i in bare.indices) {
            row[0] = i + 1
            var least = row[0]
            for (j in 0 until reach) {
                var slips = minOf(above[j] + (if (bare[i] == word[j]) 0 else 1), above[j + 1] + 1, row[j] + 1)
                if (i > 0 && j > 0 && bare[i] == word[j - 1] && bare[i - 1] == word[j]) slips = minOf(slips, before[j - 1] + 1)
                row[j + 1] = slips
                least = minOf(least, slips)
            }
            if (least > forgiven) return FAR
            val spare = before
            before = above
            above = row
            row = spare
        }
        val whole = if (reach == word.size) above[reach] else FAR
        val start = if (bare.size >= ONE_SLIP_UNFINISHED) above.min() else FAR
        return minOf(
            if (whole <= forgiven) (whole + wrongFirst) * 2 else FAR,
            if (start <= forgiven) (start + wrongFirst) * 2 + 1 else FAR,
        )
    }

    companion object {
        const val FAR = Int.MAX_VALUE

        /** The word in [typed]; null when it holds no letter or digit. */
        fun of(typed: String): Word? {
            var start = 0
            var end = typed.length
            fun trimmed(point: Int) = !inWord(point) && !isSign(point)
            while (start < end && trimmed(typed.codePointAt(start))) start += Character.charCount(typed.codePointAt(start))
            while (end > start && trimmed(typed.codePointBefore(end))) end -= Character.charCount(typed.codePointBefore(end))
            val word = typed.substring(start, end)
            val bare = codePoints(word, ::inWord)
            return if (bare.isEmpty()) null else Word(word, bare)
        }

        private fun splitsNumber(points: IntArray): Boolean =
            (1 until points.size - 1).any { isNumber(points[it - 1]) && !inWord(points[it]) && isNumber(points[it + 1]) }

        /** How many slips are forgiven in a word. */
        private fun slipsIn(typed: String, bare: IntArray): Int = when {
            '/' in typed || ':' in typed || bare.any { isNumber(it) || isUnspaced(it) } -> 0
            bare.size >= TWO_SLIPS -> 2
            bare.size >= ONE_SLIP -> 1
            else -> 0
        }
    }
}

private fun hasBreak(folded: String, from: Int, to: Int): Boolean = (from until to).any { folded[it] == '\n' }

/** What a list keeps for a query: some of its items, in its order, and whether they are only the [closest] to it. */
data class Kept<T>(val items: List<T>, val closest: Boolean = false)

/** What is looked for, taken apart once for a whole list. */
class FindQuery(typed: String) {
    /** Each word once, longest first. */
    internal val words: List<Word>

    /** The query as typed when it has no words at all ("😂"): looked for as it is. */
    private val signs: String

    init {
        val folded = fold(typed)
        words = folded.split(' ').mapNotNull(Word::of).distinctBy { it.typed }.sortedByDescending { it.typed.length }
        signs = if (words.isEmpty()) folded.trim() else ""
    }

    /** Nothing to look for: every list is kept whole. */
    val isEmpty: Boolean get() = words.isEmpty() && signs.isEmpty()

    /** Whether [text] holds every word as typed. Everything holds an empty query. */
    fun isIn(text: FindText): Boolean = isIn(text.folded)

    internal fun isIn(folded: String): Boolean = signs in folded && words.all { it.isIn(folded) }

    /**
     * The places in [text], many lines folded, whose lines may hold every word as typed ([isIn] tells): where the
     * longest word is, in order. None for a query with no words.
     */
    internal fun placesToLook(text: String): List<Int> {
        val longest = words.firstOrNull() ?: return emptyList()
        val places = mutableListOf<Int>()
        placesOf(longest.typed, text) { places += it }
        longest.mayRunAcross(text) { places += it }
        places.sort()
        return places
    }

    /** Where [folded], which holds every word as typed, holds them. */
    internal fun placesIn(folded: String): List<IntRange> = buildList {
        for (word in words) {
            val before = size
            placesOf(word.typed, folded) { add(it until it + word.typed.length) }
            if (size == before) word.held(folded, wordsIn(folded))?.let(::add)
        }
    }

    /** Calls [each] with every place [word] is at in [text]. */
    private inline fun placesOf(word: String, text: String, each: (Int) -> Unit) {
        var at = text.indexOf(word)
        while (at >= 0) {
            each(at)
            at = text.indexOf(word, at + word.length)
        }
    }

    /** Whether every word begins a word of [text]: "mad beer" does "Madison Beer", "son" does not. */
    fun begins(text: FindText): Boolean = words.all { word ->
        generateSequence(text.folded.indexOf(word.typed)) { text.folded.indexOf(word.typed, it + 1) }
            .takeWhile { it >= 0 }
            .any { it == 0 || !inWord(text.folded.codePointBefore(it)) }
    }

    /** What of [items] to keep: all that hold every word as typed; when none does, the nearest. */
    fun <T> keep(items: List<T>, textOf: (T) -> FindText): Kept<T> {
        if (isEmpty) return Kept(items)
        val texts = items.map(textOf)
        val held = items.filterIndexed { i, _ -> isIn(texts[i]) }
        if (held.isNotEmpty()) return Kept(held)
        val far = texts.map { near(it.names)?.far ?: Word.FAR }
        val least = far.minOrNull() ?: Word.FAR
        if (least == Word.FAR) return Kept(emptyList())
        return Kept(items.filterIndexed { i, _ -> far[i] == least }, closest = true)
    }

    /** What of a text is near the query: how [far] in all, and where [at], as ranges of the folded text. */
    internal class Near(val far: Int, val at: List<IntRange>)

    /**
     * How near [folded] is, misspellings forgiven; null when some word is not in it even so, or when the query has no
     * words.
     */
    internal fun near(folded: String): Near? {
        if (words.isEmpty()) return null
        val places = wordsIn(folded)
        var far = 0
        val at = words.map { word ->
            word.held(folded, places) ?: word.nearest(folded, places)?.let { (slips, where) ->
                far += slips
                where
            } ?: return null
        }
        return Near(far, at)
    }
}
