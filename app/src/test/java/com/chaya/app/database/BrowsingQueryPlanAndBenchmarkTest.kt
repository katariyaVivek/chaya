package com.chaya.app.database

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import com.chaya.app.history.BrowsingRecord
import com.chaya.app.history.historyByDay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.ZoneOffset
import java.util.Locale

/**
 * Verifies SQLite query plans use the timestamp B-tree indexes without temporary sorts, and benchmarks
 * before-and-after latency on a seeded 10,000-history / 500-bookmark database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BrowsingQueryPlanAndBenchmarkTest {

    private lateinit var indexedDb: ChayaDatabase
    private lateinit var unindexedDb: ChayaDatabase

    private val baseTime = 1_800_000_000_000L

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        indexedDb = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        unindexedDb = Room.inMemoryDatabaseBuilder(context, ChayaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        indexedDb.close()
        unindexedDb.close()
    }

    private fun explainDetails(db: SupportSQLiteDatabase, sql: String): List<String> = buildList {
        db.query("EXPLAIN QUERY PLAN $sql").use { cursor ->
            val detailIdx = cursor.getColumnIndex("detail")
            while (cursor.moveToNext()) {
                add(if (detailIdx >= 0) cursor.getString(detailIdx) else cursor.getString(cursor.columnCount - 1))
            }
        }
    }

    private fun seedDatabase(db: ChayaDatabase, historyCount: Int, bookmarkCount: Int) {
        val sqlite = db.openHelper.writableDatabase
        sqlite.beginTransaction()
        try {
            val historyStmt = sqlite.compileStatement(
                "INSERT INTO history (url, title, visitedAt, visits) VALUES (?, ?, ?, ?)",
            )
            for (i in 0 until historyCount) {
                val tag = if (i % 50 == 0) "news" else "site"
                historyStmt.clearBindings()
                historyStmt.bindString(1, "https://$tag-$i.example/page/$i")
                historyStmt.bindString(2, "Page $tag title $i")
                historyStmt.bindLong(3, baseTime - i * 60_000L)
                historyStmt.bindLong(4, (i % 7 + 1).toLong())
                historyStmt.executeInsert()
            }
            historyStmt.close()

            val bookmarkStmt = sqlite.compileStatement(
                "INSERT INTO bookmarks (url, title, createdAt) VALUES (?, ?, ?)",
            )
            for (i in 0 until bookmarkCount) {
                val tag = if (i % 25 == 0) "news" else "mark"
                bookmarkStmt.clearBindings()
                bookmarkStmt.bindString(1, "https://$tag-$i.example/page/$i")
                bookmarkStmt.bindString(2, "Bookmark $tag $i")
                bookmarkStmt.bindLong(3, baseTime - i * 120_000L)
                bookmarkStmt.executeInsert()
            }
            bookmarkStmt.close()
            sqlite.setTransactionSuccessful()
        } finally {
            sqlite.endTransaction()
        }
    }

    @Test
    fun `EXPLAIN QUERY PLAN uses timestamp indexes with no temporary B-tree sorts`() {
        seedDatabase(indexedDb, historyCount = 500, bookmarkCount = 100)
        val sqlite = indexedDb.openHelper.readableDatabase

        val historyQueries = listOf(
            "HistoryDao.recent" to "SELECT * FROM history ORDER BY visitedAt DESC LIMIT 100",
            "HistoryDao.all" to "SELECT * FROM history ORDER BY visitedAt DESC",
            "HistoryDao.deleteSince" to "DELETE FROM history WHERE visitedAt >= ${baseTime - 3_600_000L}",
        )
        for ((name, sql) in historyQueries) {
            val plan = explainDetails(sqlite, sql).joinToString(" | ")
            assertTrue("$name plan should use index_history_visitedAt: $plan", plan.contains("USING INDEX index_history_visitedAt"))
            assertFalse("$name plan should not use temp B-tree sort: $plan", plan.contains("USE TEMP B-TREE FOR ORDER BY"))
        }

        val bookmarkQueries = listOf(
            "BookmarkDao.recent" to "SELECT * FROM bookmarks ORDER BY createdAt DESC LIMIT 8",
            "BookmarkDao.all" to "SELECT * FROM bookmarks ORDER BY createdAt DESC",
        )
        for ((name, sql) in bookmarkQueries) {
            val plan = explainDetails(sqlite, sql).joinToString(" | ")
            assertTrue("$name plan should use index_bookmarks_createdAt: $plan", plan.contains("USING INDEX index_bookmarks_createdAt"))
            assertFalse("$name plan should not use temp B-tree sort: $plan", plan.contains("USE TEMP B-TREE FOR ORDER BY"))
        }
    }

    private fun dropTimestampIndexes(db: ChayaDatabase) {
        db.openHelper.writableDatabase.apply {
            execSQL("DROP INDEX IF EXISTS `index_history_visitedAt`")
            execSQL("DROP INDEX IF EXISTS `index_bookmarks_createdAt`")
        }
    }

    private suspend fun unindexedSuggestions(query: String): List<com.chaya.app.history.Suggestion> {
        val starred = unindexedDb.bookmarkDao().matching(query, BrowsingRecord.SUGGESTIONS)
            .map { com.chaya.app.history.Suggestion(it.url, it.title, bookmarked = true) }
        val seen = starred.map { it.url }.toSet()
        val pages = BrowsingRecord.rank(unindexedDb.historyDao().matching(query, 50), baseTime)
            .filter { it.url !in seen }
            .map { com.chaya.app.history.Suggestion(it.url, it.title, bookmarked = false) }
        return (starred + pages).take(BrowsingRecord.SUGGESTIONS)
    }

    @Test
    fun `indexed queries eliminate temporary sorts and match unindexed results on seeded dataset`() = runBlocking {
        dropTimestampIndexes(unindexedDb)
        seedDatabase(unindexedDb, historyCount = 10_000, bookmarkCount = 500)
        seedDatabase(indexedDb, historyCount = 10_000, bookmarkCount = 500)

        val indexedSqlite = indexedDb.openHelper.readableDatabase
        val unindexedSqlite = unindexedDb.openHelper.readableDatabase

        val orderedHistoryQueries = listOf(
            "HistoryDao.recent" to "SELECT * FROM history ORDER BY visitedAt DESC LIMIT 100",
            "HistoryDao.all" to "SELECT * FROM history ORDER BY visitedAt DESC",
        )
        for ((name, sql) in orderedHistoryQueries) {
            val indexedPlan = explainDetails(indexedSqlite, sql).joinToString(" | ")
            val unindexedPlan = explainDetails(unindexedSqlite, sql).joinToString(" | ")
            assertTrue("$name indexed plan should use index_history_visitedAt: $indexedPlan", indexedPlan.contains("USING INDEX index_history_visitedAt"))
            assertFalse("$name indexed plan should not use temp B-tree sort: $indexedPlan", indexedPlan.contains("USE TEMP B-TREE FOR ORDER BY"))
            assertFalse("$name unindexed plan should not use index_history_visitedAt: $unindexedPlan", unindexedPlan.contains("USING INDEX index_history_visitedAt"))
            assertTrue("$name unindexed plan should use temp B-tree sort: $unindexedPlan", unindexedPlan.contains("USE TEMP B-TREE FOR ORDER BY"))
        }

        val deleteSql = "DELETE FROM history WHERE visitedAt >= ${baseTime - 3_600_000L}"
        val indexedDeletePlan = explainDetails(indexedSqlite, deleteSql).joinToString(" | ")
        val unindexedDeletePlan = explainDetails(unindexedSqlite, deleteSql).joinToString(" | ")
        assertTrue("HistoryDao.deleteSince indexed plan should use index_history_visitedAt: $indexedDeletePlan", indexedDeletePlan.contains("USING INDEX index_history_visitedAt"))
        assertFalse("HistoryDao.deleteSince unindexed plan should not use index_history_visitedAt: $unindexedDeletePlan", unindexedDeletePlan.contains("USING INDEX index_history_visitedAt"))

        val orderedBookmarkQueries = listOf(
            "BookmarkDao.recent" to "SELECT * FROM bookmarks ORDER BY createdAt DESC LIMIT 8",
            "BookmarkDao.all" to "SELECT * FROM bookmarks ORDER BY createdAt DESC",
        )
        for ((name, sql) in orderedBookmarkQueries) {
            val indexedPlan = explainDetails(indexedSqlite, sql).joinToString(" | ")
            val unindexedPlan = explainDetails(unindexedSqlite, sql).joinToString(" | ")
            assertTrue("$name indexed plan should use index_bookmarks_createdAt: $indexedPlan", indexedPlan.contains("USING INDEX index_bookmarks_createdAt"))
            assertFalse("$name indexed plan should not use temp B-tree sort: $indexedPlan", indexedPlan.contains("USE TEMP B-TREE FOR ORDER BY"))
            assertFalse("$name unindexed plan should not use index_bookmarks_createdAt: $unindexedPlan", unindexedPlan.contains("USING INDEX index_bookmarks_createdAt"))
            assertTrue("$name unindexed plan should use temp B-tree sort: $unindexedPlan", unindexedPlan.contains("USE TEMP B-TREE FOR ORDER BY"))
        }

        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("parity-prefs", Context.MODE_PRIVATE).apply { edit().clear().commit() }
        val afterRecord = BrowsingRecord(indexedDb.historyDao(), indexedDb.bookmarkDao(), prefs, clock = { baseTime })

        // 1. BookmarkDao.recent(8) vs unindexed BookmarkDao.all().take(8)
        val beforeBookmarks = unindexedDb.bookmarkDao().all().first().take(8)
        val afterBookmarks = indexedDb.bookmarkDao().recent(8).first()
        assertEquals(8, afterBookmarks.size)
        assertEquals(beforeBookmarks, afterBookmarks)

        // 2. HistoryDao.recent(100) vs unindexed HistoryDao.all().take(100)
        val beforeHistory = unindexedDb.historyDao().all().first()
        val afterHistory = indexedDb.historyDao().recent(100).first()
        assertEquals(10_000, beforeHistory.size)
        assertEquals(100, afterHistory.size)
        assertEquals(beforeHistory.take(100), afterHistory)

        // 3. BrowsingRecord.suggestions (concurrent indexed vs sequential unindexed)
        val beforeSuggestions = unindexedSuggestions("news")
        val afterSuggestions = afterRecord.suggestions("news")
        assertEquals(beforeSuggestions, afterSuggestions)

        // 4. historyByDay: unsorted vs pre-ordered rows produce identical day groups
        val beforeGrouped = historyByDay(beforeHistory.take(100).reversed(), baseTime, ZoneOffset.UTC)
        val afterGrouped = historyByDay(afterHistory, baseTime, ZoneOffset.UTC)
        assertEquals(beforeGrouped, afterGrouped)

        // 5. HistoryDao.deleteSince removes the exact same rows on both databases
        val cutoff = baseTime - 3_600_000L
        unindexedDb.historyDao().deleteSince(cutoff)
        indexedDb.historyDao().deleteSince(cutoff)
        val remainingBefore = unindexedDb.historyDao().all().first()
        val remainingAfter = indexedDb.historyDao().all().first()
        assertEquals(10_000 - 61, remainingAfter.size)
        assertEquals(remainingBefore, remainingAfter)
    }

    private inline fun measureMs(warmup: Int = 5, iterations: Int = 25, block: () -> Unit): Pair<Double, Double> {
        repeat(warmup) { block() }
        val samples = DoubleArray(iterations)
        for (i in 0 until iterations) {
            val start = System.nanoTime()
            block()
            samples[i] = (System.nanoTime() - start) / 1_000_000.0
        }
        samples.sort()
        val p50 = samples[iterations / 2]
        val p95 = samples[((iterations * 0.95).toInt()).coerceAtMost(iterations - 1)]
        return p50 to p95
    }

    @Test
    fun `benchmark records before and after latency on 10000 history rows and 500 bookmarks`() {
        Assume.assumeTrue(java.lang.Boolean.getBoolean("chaya.benchmarks"))
        runBlocking {
            // Seed identical datasets: unindexedDb drops the new v9 indexes to represent the before state.
            dropTimestampIndexes(unindexedDb)
            seedDatabase(unindexedDb, historyCount = 10_000, bookmarkCount = 500)
            seedDatabase(indexedDb, historyCount = 10_000, bookmarkCount = 500)

            val context = RuntimeEnvironment.getApplication()
            val prefs = context.getSharedPreferences("bench-prefs", Context.MODE_PRIVATE).apply { edit().clear().commit() }
            val afterRecord = BrowsingRecord(indexedDb.historyDao(), indexedDb.bookmarkDao(), prefs, clock = { baseTime })

            // 1. BookmarkDao.recent(8) vs unindexed BookmarkDao.all().take(8)
            var beforeBookmarks = emptyList<BookmarkEntity>()
            val (bmBeforeP50, bmBeforeP95) = measureMs {
                beforeBookmarks = runBlocking { unindexedDb.bookmarkDao().all().first().take(8) }
            }
            var afterBookmarks = emptyList<BookmarkEntity>()
            val (bmAfterP50, bmAfterP95) = measureMs {
                afterBookmarks = runBlocking { indexedDb.bookmarkDao().recent(8).first() }
            }
            assertEquals(8, afterBookmarks.size)
            assertEquals(beforeBookmarks, afterBookmarks)

            // 2. HistoryDao.recent(100) vs unindexed HistoryDao.all()
            var beforeHistory = emptyList<HistoryEntity>()
            val (histBeforeP50, histBeforeP95) = measureMs {
                beforeHistory = runBlocking { unindexedDb.historyDao().all().first() }
            }
            var afterHistory = emptyList<HistoryEntity>()
            val (histAfterP50, histAfterP95) = measureMs {
                afterHistory = runBlocking { indexedDb.historyDao().recent(100).first() }
            }
            assertEquals(10_000, beforeHistory.size)
            assertEquals(100, afterHistory.size)
            assertEquals(beforeHistory.take(100), afterHistory)

            // 3. BrowsingRecord.suggestions (concurrent indexed vs sequential unindexed)
            var beforeSuggestions = emptyList<com.chaya.app.history.Suggestion>()
            val (sugBeforeP50, sugBeforeP95) = measureMs {
                beforeSuggestions = runBlocking { unindexedSuggestions("news") }
            }
            var afterSuggestions = emptyList<com.chaya.app.history.Suggestion>()
            val (sugAfterP50, sugAfterP95) = measureMs {
                afterSuggestions = runBlocking { afterRecord.suggestions("news") }
            }
            assertEquals(beforeSuggestions, afterSuggestions)

            // 4. HistoryDao.deleteSince (delete last hour — 60 rows — using empty range repeatably so dataset stays 10,000)
            val futureCutoff = baseTime + 1_000L
            val (delBeforeP50, delBeforeP95) = measureMs {
                runBlocking { unindexedDb.historyDao().deleteSince(futureCutoff) }
            }
            val (delAfterP50, delAfterP95) = measureMs {
                runBlocking { indexedDb.historyDao().deleteSince(futureCutoff) }
            }

            // 5. historyByDay: 10,000 unsorted rows vs 100 pre-ordered rows
            val unsortedAll = beforeHistory.reversed()
            val (grpBeforeP50, grpBeforeP95) = measureMs {
                historyByDay(unsortedAll, baseTime, ZoneOffset.UTC)
            }
            val (grpAfterP50, grpAfterP95) = measureMs {
                historyByDay(afterHistory, baseTime, ZoneOffset.UTC)
            }

            println(
                buildString {
                    appendLine("=== Browsing Benchmark (10,000 history rows, 500 bookmarks) ===")
                    appendLine(String.format(Locale.US, "BookmarkDao.recent(8)   : before p50=%.2fms p95=%.2fms | after p50=%.2fms p95=%.2fms", bmBeforeP50, bmBeforeP95, bmAfterP50, bmAfterP95))
                    appendLine(String.format(Locale.US, "HistoryDao.recent(100)  : before p50=%.2fms p95=%.2fms | after p50=%.2fms p95=%.2fms", histBeforeP50, histBeforeP95, histAfterP50, histAfterP95))
                    appendLine(String.format(Locale.US, "BrowsingRecord.suggest  : before p50=%.2fms p95=%.2fms | after p50=%.2fms p95=%.2fms", sugBeforeP50, sugBeforeP95, sugAfterP50, sugAfterP95))
                    appendLine(String.format(Locale.US, "HistoryDao.deleteSince  : before p50=%.2fms p95=%.2fms | after p50=%.2fms p95=%.2fms", delBeforeP50, delBeforeP95, delAfterP50, delAfterP95))
                    appendLine(String.format(Locale.US, "historyByDay            : before p50=%.2fms p95=%.2fms | after p50=%.2fms p95=%.2fms", grpBeforeP50, grpBeforeP95, grpAfterP50, grpAfterP95))
                },
            )

            assertTrue(
                "Bounded history recent(100) median (${histAfterP50}ms) should be faster than unbounded all() (${histBeforeP50}ms)",
                histAfterP50 < histBeforeP50,
            )
            assertTrue(
                "Bounded bookmark recent(8) median (${bmAfterP50}ms) should be faster than unbounded all().take(8) (${bmBeforeP50}ms)",
                bmAfterP50 < bmBeforeP50,
            )
            assertTrue(
                "Bounded pre-ordered historyByDay median (${grpAfterP50}ms) should be faster than full unsorted grouping (${grpBeforeP50}ms)",
                grpAfterP50 < grpBeforeP50,
            )
        }
    }
}
