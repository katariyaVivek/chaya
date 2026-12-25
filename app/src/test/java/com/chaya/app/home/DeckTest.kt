package com.chaya.app.home

import androidx.compose.ui.graphics.luminance
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.library.libraryItems
import com.chaya.app.ui.player.Watched
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which saved things Home's deck holds, in what order, why each is there, and what becomes of it during the day. */
class DeckTest {

    private val today = LocalDate.of(2026, 12, 25)
    private val zone = ZoneOffset.UTC
    private fun daysAgo(days: Int, hour: Int = 9) = today.minusDays(days.toLong()).atTime(hour, 0).toInstant(zone).toEpochMilli()

    private fun task(id: Long, daysAgo: Int, hour: Int = 9, type: String = "video/mp4", post: String? = null) = DownloadTask(
        id = id, url = "https://cdn.example/$id", pageUrl = "https://www.youtube.com/watch?v=$id",
        fileName = "Saved $id." + mapOf("video/mp4" to "mp4", "image/jpeg" to "jpg", "audio/mp4" to "m4a", "application/zip" to "zip").getValue(type),
        mimeType = type, state = DownloadState.COMPLETED, updatedAt = daysAgo(daysAgo, hour), title = "Saved $id", groupKey = post,
    )

    private val Deck.ids get() = keys.map { it.removePrefix("task:").toLong() }
    private fun partWay(at: Long) = Watched(atMs = 252_000, lengthMs = 760_000, stoppedAt = at)
    private fun deal(tasks: List<DownloadTask>, watched: Map<Long, Watched> = emptyMap(), day: LocalDate = today) =
        Deck.deal(libraryItems(tasks), watched, day, zone)

    @Test
    fun `what was left part-way comes first, then something new and something from long ago, in turn`() {
        val deck = deal(
            listOf(task(1, 200), task(2, 90), task(3, 1), task(4, 0), task(5, 40)),
            watched = mapOf(2L to partWay(10), 5L to partWay(20)),
        )

        // Left last, newest, forgotten; then again
        assertEquals(listOf(5L, 4L, 1L, 2L, 3L), deck.ids)
        assertEquals(0, deck.at)
    }

    @Test
    fun `it is short, and holds nothing twice`() {
        val deck = deal((1L..40L).map { task(it, daysAgo = it.toInt()) }, watched = mapOf(3L to partWay(5)))

        assertEquals(Deck.MOST, deck.ids.size)
        assertEquals(deck.ids.distinct(), deck.ids)
        assertEquals(3L, deck.ids.first())
    }

    @Test
    fun `what is long forgotten changes from day to day, and stays the same all day`() {
        val tasks = (1L..60L).map { task(it, daysAgo = 30 + it.toInt()) }
        val dealt = deal(tasks)

        assertEquals(dealt.ids, deal(tasks).ids)
        assertNotEquals(dealt.ids, deal(tasks, day = today.plusDays(1)).ids)
    }

    @Test
    fun `an old ZIP is not brought back while there is something to look at`() {
        val deck = deal((1L..6L).map { task(it, 50) } + task(9, 50, type = "application/zip"))
        assertTrue(9L !in deck.ids)
        // All there is, though, is all there is
        assertEquals(listOf(9L), deal(listOf(task(9, 50, type = "application/zip"))).ids)
    }

    @Test
    fun `a post is one card, and stays the same card as its files arrive`() {
        val first = listOf(task(1, 0, 8, "image/jpeg", post = "post"))
        val deck = deal(first)
        val more = libraryItems(first + task(2, 0, 9, "image/jpeg", post = "post"))

        val kept = deck.keepUp(more)
        assertEquals(1, kept.cards(more).size)
        assertEquals(2, kept.cards(more).single().tasks.size)
        assertNull("Nothing new landed", kept.landed)
    }

    @Test
    fun `a post stays while any of its files is left, down to one`() {
        val files = (1L..3L).map { task(it, 0, 8, "image/jpeg", post = "post") }
        val other = task(9, 2)
        val deck = deal(files + other)

        val two = deck.keepUp(libraryItems(files.drop(1) + other))
        assertEquals(deck, two)
        val one = libraryItems(files.drop(2) + other)
        assertEquals(deck, two.keepUp(one))
        assertEquals(listOf(3L), deck.cards(one).first().tasks.map { it.id })
    }

    @Test
    fun `what is saved during the day lands on top of the card in hand`() {
        val tasks = listOf(task(1, 0, 8), task(2, 2), task(3, 3))
        val deck = deal(tasks).copy(at = 1)
        val inHand = deck.ids[1]

        val kept = deck.keepUp(libraryItems(tasks + task(4, 0, 12)))

        assertEquals(4L, kept.ids[kept.at])
        assertEquals("task:4", kept.landed)
        assertEquals(inHand, kept.ids[kept.at + 1])
        // And once only
        assertEquals(kept, kept.keepUp(libraryItems(tasks + task(4, 0, 12))))
    }

    @Test
    fun `at the deck's end what is saved is there to see`() {
        val tasks = listOf(task(1, 0, 8), task(2, 2))
        val kept = deal(tasks).copy(at = 2).keepUp(libraryItems(tasks + task(4, 0, 12)))
        assertEquals(4L, kept.ids[kept.at])
    }

    @Test
    fun `an account's worth arriving at once does not bury the deck`() {
        val tasks = listOf(task(1, 0, 8), task(2, 2))
        val kept = deal(tasks).keepUp(libraryItems(tasks + (10L..30L).map { task(it, 0, 12) }))

        assertEquals(2 + Deck.MOST_AT_ONCE, kept.ids.size)
        // Nor later, one by one
        assertEquals(kept.ids, kept.keepUp(libraryItems(tasks + (10L..30L).map { task(it, 0, 12) })).ids)
    }

    @Test
    fun `a card deleted is gone and the one in hand stays in hand`() {
        val tasks = listOf(task(1, 0, 8), task(2, 1), task(3, 2))
        val deck = deal(tasks).copy(at = 2)
        val inHand = deck.ids[2]

        val kept = deck.keepUp(libraryItems(tasks.filter { it.id != deck.ids[0] }))
        assertEquals(inHand, kept.ids[kept.at])
        // Down to one, there is no end to stand at
        assertEquals(0, deck.copy(at = 3).keepUp(libraryItems(tasks.filter { it.id == inHand })).at)
    }

    @Test
    fun `a card deleted and undone is back in its place, and nothing lands`() {
        val tasks = listOf(task(1, 0, 8), task(2, 1), task(3, 2))
        // The one in hand, one before it, and one after it; and with the deck at its end
        listOf(1 to 1, 2 to 0, 0 to 2, 3 to 1).forEach { (at, deleted) ->
            val deck = deal(tasks).copy(at = at)
            val without = deck.keepUp(libraryItems(tasks.filter { it.id != deck.ids[deleted] }))
            assertEquals(2, without.ids.size)
            assertEquals("in hand $at, deleted $deleted", deck, without.keepUp(libraryItems(tasks)))
        }
    }

    @Test
    fun `left and come back to, it is the same deck, and nothing lands again`() {
        val deck = deal(listOf(task(1, 0), task(2, 2))).copy(at = 1, landed = "task:1")
        val saved = with(Deck.Saver) { androidx.compose.runtime.saveable.SaverScope { true }.save(deck) }
        assertEquals(deck.copy(landed = null), Deck.Saver.restore(checkNotNull(saved)))
    }

    private fun why(vararg tasks: DownloadTask, watched: Map<Long, Watched> = emptyMap()) =
        whyOf(libraryItems(tasks.toList()).single(), watched, today, zone)

    @Test
    fun `each card says why it is there`() {
        assertEquals("You stopped at 4:12", why(task(1, 3), watched = mapOf(1L to partWay(1))))
        assertEquals("New today", why(task(1, 0)))
        assertEquals("Saved yesterday", why(task(1, 1)))
        assertEquals("Saved on Tuesday", why(task(1, 3)))
        assertEquals("Saved last week", why(task(1, 9)))
        assertEquals("Saved 3 weeks ago", why(task(1, 22)))
        assertEquals("Saved in June", why(task(1, 190)))
        assertEquals("Saved in December 2025", why(task(1, 365)))
        assertEquals("Sound · new today", why(task(1, 0, type = "audio/mp4")))
        assertEquals("2 pictures · saved yesterday", why(task(1, 1, type = "image/jpeg", post = "p"), task(2, 1, type = "image/jpeg", post = "p")))
    }

    @Test
    fun `not watched yet is said only where Chaya would know`() {
        val other = mapOf(9L to Watched(1, 10, stoppedAt = daysAgo(100)))
        assertEquals("Saved in October, not watched yet", why(task(1, 70), watched = other))
        // Saved before Chaya kept where a video was left: it may well have been watched
        assertEquals("Saved in June", why(task(1, 190), watched = other))
        assertEquals("Saved in October", why(task(1, 70)))
        // Sound opens in another app, which does not say
        assertEquals("Sound · saved in October", why(task(1, 70, type = "audio/mp4"), watched = other))
    }

    @Test
    fun `a card's colour is dark enough for white words, however light its picture`() {
        val white = groundOf(IntArray(8) { 0xFFFFFFFF.toInt() })
        assertTrue(white.luminance() <= 0.061f)
        val yellow = groundOf(IntArray(8) { 0xFFFFE000.toInt() })
        assertTrue(yellow.luminance() <= 0.061f && yellow.red > yellow.blue)
        assertEquals(androidx.compose.ui.graphics.Color.Black, groundOf(IntArray(8) { 0xFF000000.toInt() }))
    }
}
