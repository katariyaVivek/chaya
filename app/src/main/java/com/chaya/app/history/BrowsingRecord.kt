package com.chaya.app.history

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.chaya.app.database.BookmarkDao
import com.chaya.app.database.BookmarkEntity
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.HistoryDao
import com.chaya.app.database.HistoryEntity
import com.chaya.app.detection.MediaUrlClassifier
import com.chaya.app.find.FindQuery
import com.chaya.app.find.FindText
import com.chaya.app.find.Kept
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** A match under the address bar while typing: a bookmark, or a page from history. */
data class Suggestion(val url: String, val title: String, val bookmarked: Boolean)

/** What a page is found by: the words of its title and its site, misspelt or not, and its address as typed. */
internal fun pageText(url: String, title: String): FindText =
    FindText(names = listOf(title, MediaUrlClassifier.hostOf(url).orEmpty()), also = listOf(url))

/** How far back *Clear history* goes. */
enum class ClearRange(val label: String, val millis: Long?) {
    LAST_HOUR("Last hour", 60L * 60 * 1000),
    LAST_DAY("Last day", 24L * 60 * 60 * 1000),
    EVERYTHING("Everything", null),
}

/**
 * The browser's history and bookmarks, kept on the phone only. Each page that finishes loading is recorded
 * (one row per address, its visits counted) while recording is on, which it is unless the person turns it off
 * on the History screen.
 */
class BrowsingRecord(
    private val history: HistoryDao,
    private val bookmarks: BookmarkDao,
    private val prefs: SharedPreferences,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _recording = MutableStateFlow(prefs.getBoolean(KEY_RECORDING, true))
    /** Whether pages are added to history as they load. */
    val recording: StateFlow<Boolean> = _recording.asStateFlow()

    fun setRecording(on: Boolean) {
        prefs.edit { putBoolean(KEY_RECORDING, on) }
        _recording.value = on
    }

    val historyRows: Flow<List<HistoryEntity>> get() = history.all()
    val bookmarkRows: Flow<List<BookmarkEntity>> get() = bookmarks.all()

    fun recentHistory(limit: Int): Flow<List<HistoryEntity>> = history.recent(limit)

    /**
     * Pages whose address or title holds every word of [query], or the nearest when none does, newest first, at most
     * [limit]. Matched here rather than with SQL's LIKE, which ignores case only for unaccented Latin letters, reads `%`
     * and `_` as wildcards, and forgives nothing.
     */
    fun matchingHistory(query: String, limit: Int): Flow<Kept<HistoryEntity>> {
        val wanted = FindQuery(query)
        return history.all().map { rows ->
            wanted.keep(rows) { pageText(it.url, it.title) }.let { it.copy(items = it.items.take(limit)) }
        }
    }

    fun recentBookmarks(limit: Int): Flow<List<BookmarkEntity>> = bookmarks.recent(limit)

    fun isBookmarked(url: String): Flow<Boolean> = bookmarks.isBookmarked(url)

    /** A page finished loading. Only web pages are kept, and nothing while recording is off. */
    suspend fun visited(url: String, title: String) {
        if (!_recording.value || !isWebPage(url)) return
        history.recordVisit(url, title.trim(), clock())
    }

    /** The page at [url] gave its title after its visit was recorded (a page that moved within itself, say). */
    suspend fun titled(url: String, title: String) {
        val name = title.trim()
        if (!_recording.value || !isWebPage(url) || name.isEmpty()) return
        history.retitle(url, name)
    }

    /** Stars or unstars [url]; returns whether it is a bookmark now. */
    suspend fun toggleBookmark(url: String, title: String): Boolean {
        if (!isWebPage(url)) return false
        return if (bookmarks.contains(url)) {
            bookmarks.delete(url)
            false
        } else {
            bookmarks.put(BookmarkEntity(url, title.trim(), clock()))
            true
        }
    }

    suspend fun removeBookmark(url: String) = bookmarks.delete(url)

    suspend fun removeFromHistory(url: String) = history.delete(url)

    suspend fun clearHistory(range: ClearRange) {
        val millis = range.millis
        if (millis == null) history.deleteAll() else history.deleteSince(clock() - millis)
    }

    /**
     * What to offer under the address bar for [typed]: the bookmarks whose address or title holds every word of it, then
     * the pages seen, ranked by how often and how recently, no address twice; first, in each, those where the words begin
     * a word ("port" is "Portugal" before "Airport"). When none holds the words, the nearest ([FindQuery.keep]).
     */
    suspend fun suggestions(typed: String, limit: Int = SUGGESTIONS): List<Suggestion> {
        val query = FindQuery(typed)
        if (query.isEmpty) return emptyList()
        val (starred, seen) = coroutineScope {
            val starred = async { bookmarks.all().first() }
            val seen = async { history.recent(REMEMBERED).first() }
            starred.await() to seen.await()
        }
        return withContext(Dispatchers.Default) {
            val pages = starred.map { Suggestion(it.url, it.title, bookmarked = true) } +
                rank(seen, clock()).map { Suggestion(it.url, it.title, bookmarked = false) }
            val (beginning, inside) = query.keep(pages.map { it to pageText(it.url, it.title) }) { it.second }.items
                .partition { (_, text) -> query.begins(text) }
            // Only what matched is made one: a bookmarked page may have taken another title since, and is found by either
            (beginning + inside).map { it.first }.sortedBy { !it.bookmarked }.distinctBy { it.url }.take(limit)
        }
    }

    companion object {
        const val KEY_RECORDING = "history_recording"
        const val SUGGESTIONS = 6

        /** How many of the pages seen, the latest, are offered from as an address is typed. */
        private const val REMEMBERED = 5_000
        private const val DAY_MILLIS = 24.0 * 60 * 60 * 1000

        fun isWebPage(url: String) = url.startsWith("https://") || url.startsWith("http://")

        /** Most visited and most recent first: visits, worth less for every day since the last one. */
        internal fun rank(rows: List<HistoryEntity>, now: Long): List<HistoryEntity> =
            rows.sortedByDescending { it.visits / (1.0 + (now - it.visitedAt).coerceAtLeast(0) / DAY_MILLIS) }

        fun from(context: Context, database: ChayaDatabase) = BrowsingRecord(
            database.historyDao(),
            database.bookmarkDao(),
            context.getSharedPreferences("chaya_prefs", Context.MODE_PRIVATE),
        )
    }
}
