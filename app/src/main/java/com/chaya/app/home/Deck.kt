package com.chaya.app.home

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import com.chaya.app.library.FileKind
import com.chaya.app.library.LibraryItem
import com.chaya.app.library.kindOf
import com.chaya.app.ui.player.Watched
import com.chaya.app.ui.player.clockOf
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Home's deck: a few saved things, one at a time, dealt fresh each day. The Library is for finding something; the deck
 * is for what to watch now, so it mixes what was left part-way, what is new, and what was saved long ago and forgotten,
 * and it ends.
 *
 * Once dealt it keeps its order for the day: a card watched and closed is still the card in hand. Only what is saved
 * meanwhile is laid on it ([keepUp]).
 */
data class Deck(
    /** Each card by its [card]. */
    val keys: List<String>,
    /** The card in hand; one past the last is the deck's end. */
    val at: Int,
    /** Everything saved up to then (milliseconds) has been dealt, or was left out: only something newer is laid on it. */
    val seenUpTo: Long,
    /** The day it was dealt (`LocalDate.toEpochDay`). */
    val day: Long,
    /** The card laid on it last, still to come out of the suns; null once it lies there. */
    val landed: String? = null,
    /** Cards deleted, and the place each had: Undo puts one back there. */
    val gone: Map<String, Int> = emptyMap(),
) {
    /** The deck's cards out of [items], each once. */
    fun cards(items: List<LibraryItem>): List<LibraryItem> =
        items.associateBy { it.card }.let { saved -> keys.mapNotNull(saved::get) }

    /** After a change in what is saved: cards deleted are gone, and what was just saved lies on top of the one in hand. */
    fun keepUp(items: List<LibraryItem>): Deck = undone(items).keptUp(items)

    /** With the cards that were deleted and are there again after all. */
    private fun undone(items: List<LibraryItem>): Deck {
        val saved = items.map { it.card }.toSet()
        val back = gone.filterKeys { it in saved }.toList().sortedBy { (_, place) -> place }
        return back.fold(this) { deck, (key, had) ->
            val place = had.coerceAtMost(deck.keys.size)
            deck.copy(
                keys = deck.keys.take(place) + key + deck.keys.drop(place),
                // The card in hand stays in hand, unless this one was
                at = if (place < deck.at) deck.at + 1 else deck.at,
                gone = deck.gone - key,
            )
        }
    }

    private fun keptUp(items: List<LibraryItem>): Deck {
        val kept = cards(items).map { it.card }
        // One card alone has no end to be at
        val inHand = if (kept.size == 1) 0 else kept.count { it in keys.take(at) }
        val fresh = items.filter { item -> item.finishedAt > seenUpTo && item.card !in kept }
            .sortedByDescending { it.finishedAt }
            .take(MOST_AT_ONCE)
        val seen = maxOf(seenUpTo, items.maxOfOrNull { it.finishedAt } ?: 0L)
        val left = gone + (keys - kept.toSet()).associateWith { keys.indexOf(it) }
        if (fresh.isEmpty()) return copy(keys = kept, at = inHand, seenUpTo = seen, gone = left)
        // Room is made from the foot, never from what is in hand or was already gone through
        val laid = (kept.take(inHand) + fresh.map { it.card } + kept.drop(inHand)).take(maxOf(MOST_HELD, inHand + fresh.size))
        return copy(keys = laid, at = inHand, seenUpTo = seen, landed = fresh.first().card, gone = left)
    }

    companion object {
        /** A deck dealt. */
        const val MOST = 6

        /** With what is saved during the day laid on it. */
        const val MOST_HELD = 10

        /** A whole account arriving is the Library's to show. */
        const val MOST_AT_ONCE = 3
        private const val EACH = 2
        private const val NEW_DAYS = 7L

        fun deal(items: List<LibraryItem>, watched: Map<Long, Watched>, today: LocalDate, zone: ZoneId): Deck {
            fun watchedOf(item: LibraryItem) = (item as? LibraryItem.Single)?.let { watched[it.task.id] }
            val newSince = today.minusDays(NEW_DAYS - 1).atStartOfDay(zone).toInstant().toEpochMilli()

            val partWay = items.filter { watchedOf(it)?.partWay == true }.sortedByDescending { watchedOf(it)?.stoppedAt }
            val rest = items - partWay.toSet()
            val new = rest.filter { it.finishedAt >= newSince && watchedOf(it) == null }
            // The same ones all day, others tomorrow; a ZIP or a document is not something to come back to
            val forgotten = (rest - new.toSet())
                .filter { kindOf(it.cover) in worthReturningTo }
                .sortedWith(compareBy({ watchedOf(it) != null }, { shuffled(it.cover.id, today.toEpochDay()) }))

            // One of each in turn, then more of whatever there is
            val turns = (0 until EACH).flatMap { i -> listOfNotNull(partWay.getOrNull(i), new.getOrNull(i), forgotten.getOrNull(i)) }
            val cards = (turns + partWay + new + forgotten + items).distinctBy { it.card }.take(MOST)
            return Deck(cards.map { it.card }, at = 0, seenUpTo = items.maxOfOrNull { it.finishedAt } ?: 0L, day = today.toEpochDay())
        }

        private val worthReturningTo = setOf(FileKind.VIDEO, FileKind.AUDIO, FileKind.PICTURE)

        /** A number for [id] that is another each [day], and the same all that day. */
        private fun shuffled(id: Long, day: Long): Long {
            var x = id * -0x61c8864680b583ebL xor day * -0x40a7b892e31b1a47L
            x = (x xor (x ushr 30)) * -0x40a7b892e31b1a47L
            return x xor (x ushr 27)
        }

        /** Kept over a screen opened on top and the app closed by Android; the landing is not: it is over by then. */
        val Saver: Saver<Deck, Any> = listSaver(
            save = { listOf("${it.at}", "${it.seenUpTo}", "${it.day}") + it.keys },
            restore = { Deck(it.drop(3), it[0].toInt(), it[1].toLong(), it[2].toLong()) },
        )
    }
}

/**
 * What makes it the same card: a post is one from its first file to its last left, though the Library draws a single file
 * as itself, and whichever of its files are deleted.
 */
internal val LibraryItem.card: String get() = cover.groupKey?.let { "post:$it" } ?: "task:${cover.id}"

/**
 * Why a card is in the deck, in a few words: "You stopped at 4:12", "New today", "4 pictures · saved in June". Only what
 * is known: "not watched yet" is said of a video saved since the first time Chaya kept where one was left.
 */
fun whyOf(item: LibraryItem, watched: Map<Long, Watched>, today: LocalDate, zone: ZoneId): String {
    val seen = (item as? LibraryItem.Single)?.let { watched[it.task.id] }
    if (seen?.partWay == true) return "You stopped at ${clockOf(seen.resumeAtMs)}"
    val kind = kindOf(item.cover)
    val what = when {
        item is LibraryItem.Post -> if (item.tasks.all { kindOf(it) == FileKind.PICTURE }) "${item.tasks.size} pictures" else "${item.tasks.size} files"
        kind == FileKind.AUDIO -> "Sound"
        kind == FileKind.PICTURE -> "Picture"
        kind == FileKind.ZIP -> "ZIP"
        else -> null
    }
    val day = Instant.ofEpochMilli(item.finishedAt).atZone(zone).toLocalDate()
    val saved = savedOn(day, today)
    val keptSince = watched.values.minOfOrNull { it.stoppedAt }
    val unwatched = kind == FileKind.VIDEO && item is LibraryItem.Single && seen == null &&
        day < today && keptSince != null && item.finishedAt > keptSince
    return listOfNotNull(what, if (what == null) saved else saved.replaceFirstChar { it.lowercase() }).joinToString(" · ") +
        if (unwatched) ", not watched yet" else ""
}

private fun savedOn(day: LocalDate, today: LocalDate): String {
    val ago = ChronoUnit.DAYS.between(day, today)
    val month = day.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
    return when {
        ago <= 0 -> "New today"
        ago == 1L -> "Saved yesterday"
        ago < 7 -> "Saved on ${day.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)}"
        ago < 14 -> "Saved last week"
        ago < 31 -> "Saved ${ago / 7} weeks ago"
        day.year == today.year -> "Saved in $month"
        else -> "Saved in $month ${day.year}"
    }
}
