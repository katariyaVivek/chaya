package com.chaya.app.history

import android.content.Context
import androidx.room.Room
import com.chaya.app.database.BookmarkDao
import com.chaya.app.database.BookmarkEntity
import com.chaya.app.database.ChayaDatabase
import com.chaya.app.database.HistoryDao
import com.chaya.app.database.HistoryEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** History and bookmarks against a real Room database in memory. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BrowsingRecordTest {

    private lateinit var db: ChayaDatabase
    private lateinit var record: BrowsingRecord
    private var now = 1_800_000_000_000L
    private val hour = 60L * 60 * 1000
    private val day = 24 * hour

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java).allowMainThreadQueries().build()
        val prefs = context.getSharedPreferences("browsing-test", Context.MODE_PRIVATE).apply { edit().clear().commit() }
        record = BrowsingRecord(db.historyDao(), db.bookmarkDao(), prefs, clock = { now })
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun history() = record.historyRows.first()

    @Test
    fun `the same address seen again updates its row, newest first`() = runBlocking {
        record.visited("https://news.example/a", "A story")
        now += hour
        record.visited("https://weather.example/", "Weather")
        now += hour
        record.visited("https://news.example/a", "A story, updated")

        val rows = history()
        assertEquals(listOf("https://news.example/a", "https://weather.example/"), rows.map { it.url })
        assertEquals(2, rows[0].visits)
        assertEquals("A story, updated", rows[0].title)
        assertEquals(now, rows[0].visitedAt)
    }

    @Test
    fun `a visit with no title keeps the title already known`() = runBlocking {
        record.visited("https://news.example/a", "A story")
        record.visited("https://news.example/a", "")

        assertEquals("A story", history().single().title)
    }

    @Test
    fun `a title given after the visit renames the page without counting another visit`() = runBlocking {
        // A page that moves within itself is recorded at once, and gives its title only afterwards
        record.visited("https://m.youtube.com/watch?v=b", "Old title")
        record.titled("https://m.youtube.com/watch?v=b", "  Video B ")
        record.titled("https://m.youtube.com/watch?v=b", "")
        record.titled("https://m.youtube.com/watch?v=never-visited", "Nothing")

        val rows = record.historyRows.first()
        assertEquals(1, rows.size)
        assertEquals("Video B", rows.single().title)
        assertEquals(1, rows.single().visits)
    }

    @Test
    fun `only web pages are kept, and nothing while recording is off`() = runBlocking {
        record.visited("about:blank", "")
        record.visited("data:text/html,hi", "")
        assertEquals(emptyList<HistoryEntity>(), history())

        record.setRecording(false)
        record.visited("https://news.example/a", "A story")
        assertEquals(emptyList<HistoryEntity>(), history())
        assertFalse(record.recording.value)

        record.setRecording(true)
        record.visited("https://news.example/a", "A story")
        assertEquals(1, history().size)
    }

    @Test
    fun `the star adds a bookmark and takes it away again`() = runBlocking {
        val url = "https://news.example/a"
        assertFalse(record.isBookmarked(url).first())

        assertTrue(record.toggleBookmark(url, "A story"))
        assertTrue(record.isBookmarked(url).first())
        assertEquals("A story", record.bookmarkRows.first().single().title)

        assertFalse(record.toggleBookmark(url, "A story"))
        assertFalse(record.isBookmarked(url).first())
        assertTrue(record.bookmarkRows.first().isEmpty())
    }

    @Test
    fun `suggestions put bookmarks first, then history by visits and how recent, no address twice`() = runBlocking {
        // Seen often but a while ago; seen once just now; seen once long ago.
        repeat(6) { record.visited("https://news.example/often", "News often") }
        now += 2 * day
        record.visited("https://news.example/recent", "News recent")
        now += hour
        record.visited("https://weather.example/", "Weather")
        record.toggleBookmark("https://news.example/starred", "Starred news")
        record.visited("https://news.example/starred", "Starred news")

        val urls = record.suggestions("news").map { it.url }

        assertEquals(
            listOf("https://news.example/starred", "https://news.example/often", "https://news.example/recent"),
            urls,
        )
        assertTrue(record.suggestions("news").first().bookmarked)
        assertEquals(emptyList<Suggestion>(), record.suggestions("  "))
    }

    @Test
    fun `at equal visits the more recent page ranks higher, and at equal age the more visited`() {
        val rows = listOf(
            HistoryEntity("https://a.example/", "A", visitedAt = now - 3 * day, visits = 2),
            HistoryEntity("https://b.example/", "B", visitedAt = now - hour, visits = 2),
            HistoryEntity("https://c.example/", "C", visitedAt = now - hour, visits = 5),
        )

        assertEquals(listOf("C", "B", "A"), BrowsingRecord.rank(rows, now).map { it.title })
    }

    @Test
    fun `clearing the last hour, the last day, or everything removes just those pages`() = runBlocking {
        record.visited("https://old.example/", "Old")
        now += 2 * day
        record.visited("https://yesterday.example/", "Yesterday")
        now += 20 * hour
        record.visited("https://hour.example/", "This hour")

        record.clearHistory(ClearRange.LAST_HOUR)
        assertEquals(listOf("https://yesterday.example/", "https://old.example/"), history().map { it.url })

        record.clearHistory(ClearRange.LAST_DAY)
        assertEquals(listOf("https://old.example/"), history().map { it.url })

        record.clearHistory(ClearRange.EVERYTHING)
        assertTrue(history().isEmpty())
    }

    @Test
    fun `one page can be deleted from history`() = runBlocking {
        record.visited("https://a.example/", "A")
        record.visited("https://b.example/", "B")

        record.removeFromHistory("https://a.example/")

        assertEquals(listOf("https://b.example/"), history().map { it.url })
    }

    @Test
    fun `recentBookmarks, recentHistory, and matchingHistory return bounded newest-first rows`() = runBlocking {
        for (i in 1..12) {
            now += hour
            record.visited("https://site-$i.example/", if (i % 2 == 0) "Even $i" else "Odd $i")
            record.toggleBookmark("https://mark-$i.example/", "Mark $i")
        }

        val recentMarks = record.recentBookmarks(8).first()
        assertEquals(8, recentMarks.size)
        assertEquals("https://mark-12.example/", recentMarks.first().url)
        assertEquals("https://mark-5.example/", recentMarks.last().url)

        val recentHist = record.recentHistory(5).first()
        assertEquals(5, recentHist.size)
        assertEquals("https://site-12.example/", recentHist.first().url)
        assertEquals("https://site-8.example/", recentHist.last().url)

        val matchingHist = record.matchingHistory("Even", 3).first()
        assertEquals(
            listOf("https://site-12.example/", "https://site-10.example/", "https://site-8.example/"),
            matchingHist.items.map { it.url },
        )
    }

    @Test
    fun `history search ignores case in any script and reads percent and underscore as themselves`() = runBlocking {
        record.visited("https://example.de/team", "Über uns")
        now += hour
        record.visited("https://clips.example/my_clip", "Clip")
        now += hour
        record.visited("https://clips.example/my1clip", "Other clip")
        now += hour
        record.visited("https://shop.example/a", "50% off")
        now += hour
        record.visited("https://shop.example/b", "500 off")

        suspend fun search(query: String) = record.matchingHistory(query, 10).first().items.map { it.url }

        assertEquals(listOf("https://example.de/team"), search("ÜBER"))
        assertEquals(listOf("https://clips.example/my_clip"), search("my_clip"))
        assertEquals(listOf("https://shop.example/a"), search("50%"))
    }

    @Test
    fun `history search finds the words in any order across title and address, and the nearest when none hold them`() = runBlocking {
        record.visited("https://www.youtube.com/watch?v=a", "Madison Beer - Reckless")
        now += hour
        record.visited("https://www.youtube.com/watch?v=b", "Medicine explained")
        now += hour
        record.visited("https://news.example/madison", "Local news")

        suspend fun search(query: String) = record.matchingHistory(query, 10).first().let { kept -> kept.items.map { it.title } to kept.closest }

        assertEquals(listOf("Madison Beer - Reckless") to false, search("youtube beer"))
        assertEquals(listOf("Local news", "Madison Beer - Reckless") to false, search("madison"))
        assertEquals(listOf("Madison Beer - Reckless") to true, search("medison"))
        // The site's name may be misspelt; the rest of an address is only found as typed
        assertEquals(listOf("Medicine explained", "Madison Beer - Reckless") to true, search("yuotube"))
        assertEquals(emptyList<String>() to false, search("https://news.example/madisen"))
        assertEquals(1, record.matchingHistory("yuotube", 1).first().items.size)
    }

    @Test
    fun `suggestions take several words, forgive a slip only when nothing holds them, and put beginnings first`() = runBlocking {
        repeat(5) { record.visited("https://travel.example/airport", "Airport guide") }
        record.visited("https://travel.example/lisbon", "Portugal by train")
        record.visited("https://travel.example/madeira", "Madeira, Portugal")
        record.toggleBookmark("https://maps.example/", "Transport maps")

        suspend fun titles(typed: String) = record.suggestions(typed).map { it.title }

        // "port" is inside "Airport" and begins "Portugal", however often each was seen; bookmarks still come first
        val port = titles("port")
        assertEquals("Transport maps", port.first())
        assertEquals("Airport guide", port.last())
        assertEquals(4, port.size)
        assertEquals(listOf("Portugal by train"), titles("train portugal"))
        assertEquals(listOf("Portugal by train"), titles("portugal trian"))
        assertEquals(setOf("Portugal by train", "Madeira, Portugal"), titles("protugal").toSet())
        assertEquals(emptyList<String>(), titles("https://protugal"))
        // A bookmark holds it as typed, so history is not guessed at
        record.toggleBookmark("https://art.example/", "Protugal, the painting")
        assertEquals(listOf("Protugal, the painting"), titles("protugal"))
    }

    @Test
    fun `a bookmarked page is suggested by the title it has since taken as well as the one it was starred under`() = runBlocking {
        val url = "https://example.com/123"
        record.visited(url, "Recipes")
        record.toggleBookmark(url, "Recipes")
        record.titled(url, "Soup")

        assertEquals(listOf(Suggestion(url, "Soup", bookmarked = false)), record.suggestions("soup"))
        assertEquals(listOf(Suggestion(url, "Recipes", bookmarked = true)), record.suggestions("recipes"))
        // Both hold it: once, as the bookmark
        assertEquals(listOf(Suggestion(url, "Recipes", bookmarked = true)), record.suggestions("example"))
    }

    @Test
    fun `suggestions read bookmarks and history in parallel while preserving order, dedup, and rank`() = runBlocking {
        val bookmarkStarted = CompletableDeferred<Unit>()
        val historyStarted = CompletableDeferred<Unit>()
        var capturedHistoryLimit = -1

        val fakeBookmarks = object : BookmarkDao {
            override fun all(): Flow<List<BookmarkEntity>> = flow {
                bookmarkStarted.complete(Unit)
                // Only completes if the history was asked for at the same time.
                withTimeout(2_000) { historyStarted.await() }
                emit(listOf(BookmarkEntity("https://news.example/starred", "Starred News", now)))
            }
            override fun recent(limit: Int): Flow<List<BookmarkEntity>> = emptyFlow()
            override fun isBookmarked(url: String): Flow<Boolean> = emptyFlow()
            override suspend fun contains(url: String): Boolean = false
            override suspend fun put(bookmark: BookmarkEntity) = Unit
            override suspend fun delete(url: String) = Unit
        }

        val fakeHistory = object : HistoryDao() {
            override fun all(): Flow<List<HistoryEntity>> = emptyFlow()
            override suspend fun get(url: String): HistoryEntity? = null
            override fun recent(limit: Int): Flow<List<HistoryEntity>> = flow {
                capturedHistoryLimit = limit
                historyStarted.complete(Unit)
                // Only completes if the bookmarks were asked for at the same time.
                withTimeout(2_000) { bookmarkStarted.await() }
                emit(
                    listOf(
                        HistoryEntity("https://news.example/starred", "Starred News", now, visits = 20),
                        HistoryEntity("https://news.example/recent", "Recent News", now - hour, visits = 1),
                        HistoryEntity("https://news.example/often", "Often News", now - 2 * day, visits = 6),
                    ),
                )
            }
            override suspend fun insert(row: HistoryEntity) = Unit
            override suspend fun bump(url: String, title: String, at: Long): Int = 0
            override suspend fun retitle(url: String, title: String) = Unit
            override suspend fun delete(url: String) = Unit
            override suspend fun deleteSince(since: Long) = Unit
            override suspend fun deleteAll() = Unit
        }

        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("concurrent-test", Context.MODE_PRIVATE)
        val concurrentRecord = BrowsingRecord(fakeHistory, fakeBookmarks, prefs, clock = { now })

        val result = concurrentRecord.suggestions("news", limit = 4)

        assertEquals(5_000, capturedHistoryLimit)
        assertEquals(
            listOf(
                Suggestion("https://news.example/starred", "Starred News", bookmarked = true),
                Suggestion("https://news.example/often", "Often News", bookmarked = false),
                Suggestion("https://news.example/recent", "Recent News", bookmarked = false),
            ),
            result,
        )
    }
}
