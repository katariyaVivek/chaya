package com.chaya.app.database

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.chaya.app.download.DownloadError
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Proves the 2→3 migration preserves download history using plain
 * framework SQLite (no instrumentation harness needed): builds a real
 * v2-shaped database file, runs [ChayaDatabase.MIGRATION_2_3] against
 * it, and asserts rows survive with the new columns present and NULL.
 * Robolectric supplies the framework Context the SQLite helper needs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChayaDatabaseMigrationTest {

    /** Same table shape the shipped v2 app wrote. */
    private fun v2Callback() = object : SupportSQLiteOpenHelper.Callback(2) {
        override fun onCreate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE downloads (id INTEGER PRIMARY KEY NOT NULL, " +
                    "url TEXT NOT NULL, pageUrl TEXT, fileName TEXT NOT NULL, " +
                    "mimeType TEXT, file_path TEXT, exported_uri TEXT, " +
                    "error_message TEXT, downloaded_bytes INTEGER NOT NULL, " +
                    "total_bytes INTEGER, state TEXT NOT NULL, " +
                    "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)",
            )
        }

        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    /** Creates a v2-shaped database file the way the shipped app wrote it. */
    private fun createV2Database(): File {
        val dir = Files.createTempDirectory("chaya-mig-test").toFile()
        val file = File(dir, "test.db")
        // Robolectric provides a working Context so framework SQLite can open a real file.
        val context = RuntimeEnvironment.getApplication()
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(file.absolutePath)
            .callback(v2Callback())
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        helper.writableDatabase.apply {
            execSQL(
                "INSERT INTO downloads (id, url, pageUrl, fileName, mimeType, " +
                    "file_path, exported_uri, error_message, downloaded_bytes, " +
                    "total_bytes, state, created_at, updated_at) " +
                    "VALUES (1, 'https://cdn.example.com/a.mp4', NULL, 'a.mp4', " +
                    "'video/mp4', NULL, NULL, 'HTTP 403: Forbidden', 0, NULL, " +
                    "'FAILED', 0, 0)",
            )
            execSQL(
                "INSERT INTO downloads (id, url, pageUrl, fileName, mimeType, " +
                    "file_path, exported_uri, error_message, downloaded_bytes, " +
                    "total_bytes, state, created_at, updated_at) " +
                    "VALUES (2, 'https://cdn.example.com/b.mp4', NULL, 'b.mp4', " +
                    "'video/mp4', '/tmp/b.mp4', NULL, NULL, 100, 200, " +
                    "'PAUSED', 0, 0)",
            )
            close()
        }
        helper.close()
        return file
    }

    @Test
    fun `migrate 2 to 3 preserves rows and adds nullable error columns`() {
        val file = createV2Database()
        try {
            // Same Robolectric Context for the migration pass.
            val context = RuntimeEnvironment.getApplication()
            val config = SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(file.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(3) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
            val helper = FrameworkSQLiteOpenHelperFactory().create(config)
            val db = helper.writableDatabase
            ChayaDatabase.MIGRATION_2_3.migrate(db)

            // v2 row keeps its legacy message; new columns exist and default to NULL.
            db.query("SELECT error_message, error_kind, error_code FROM downloads WHERE id = 1").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("HTTP 403: Forbidden", cursor.getString(0))
                assertTrue(cursor.isNull(1))
                assertTrue(cursor.isNull(2))
            }
            // Untouched healthy row survives verbatim.
            db.query("SELECT fileName, downloaded_bytes, state FROM downloads WHERE id = 2").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("b.mp4", cursor.getString(0))
                assertEquals(100L, cursor.getLong(1))
                assertEquals("PAUSED", cursor.getString(2))
            }
            db.close()
            helper.close()
        } finally {
            file.parentFile?.deleteRecursively()
        }
    }

    /** Runs [migrations] in order against a fresh v2 file and hands the open database to [check]. */
    private fun migratedFromV2(vararg migrations: androidx.room.migration.Migration, check: (SupportSQLiteDatabase) -> Unit) {
        val file = createV2Database()
        try {
            val context = RuntimeEnvironment.getApplication()
            val config = SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(file.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(7) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
            val helper = FrameworkSQLiteOpenHelperFactory().create(config)
            val db = helper.writableDatabase
            migrations.forEach { it.migrate(db) }
            check(db)
            db.close()
            helper.close()
        } finally {
            file.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun `migrate 2 to 4 keeps every row and adds empty title, thumbnail and quality`() {
        migratedFromV2(ChayaDatabase.MIGRATION_2_3, ChayaDatabase.MIGRATION_3_4) { db ->
            db.query("SELECT fileName, title, thumbnail_url, quality_height FROM downloads ORDER BY id").use { cursor ->
                assertEquals(2, cursor.count)
                assertTrue(cursor.moveToFirst())
                assertEquals("a.mp4", cursor.getString(0))
                assertTrue(cursor.isNull(1))
                assertTrue(cursor.isNull(2))
                assertTrue(cursor.isNull(3))
                assertTrue(cursor.moveToNext())
                assertEquals("b.mp4", cursor.getString(0))
            }
        }
    }

    @Test
    fun `new columns accept a title, a poster and a quality after migrating`() {
        migratedFromV2(ChayaDatabase.MIGRATION_2_3, ChayaDatabase.MIGRATION_3_4) { db ->
            db.execSQL(
                "UPDATE downloads SET title = 'Big Buck Bunny', " +
                    "thumbnail_url = 'https://img.example/poster.jpg', quality_height = 720 WHERE id = 2",
            )
            db.query("SELECT title, thumbnail_url, quality_height FROM downloads WHERE id = 2").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Big Buck Bunny", cursor.getString(0))
                assertEquals("https://img.example/poster.jpg", cursor.getString(1))
                assertEquals(720, cursor.getInt(2))
            }
        }
    }

    @Test
    fun `migrate 2 to 5 keeps every row and adds empty request headers and no sound file`() {
        migratedFromV2(ChayaDatabase.MIGRATION_2_3, ChayaDatabase.MIGRATION_3_4, ChayaDatabase.MIGRATION_4_5) { db ->
            db.query("SELECT fileName, request_headers, audio_url, audio_request_headers FROM downloads ORDER BY id")
                .use { cursor ->
                    assertEquals(2, cursor.count)
                    assertTrue(cursor.moveToFirst())
                    assertEquals("a.mp4", cursor.getString(0))
                    assertTrue(cursor.isNull(1))
                    assertTrue(cursor.isNull(2))
                    assertTrue(cursor.isNull(3))
                    assertTrue(cursor.moveToNext())
                    assertEquals("b.mp4", cursor.getString(0))
                }
        }
    }

    @Test
    fun `migrated rows decode into tasks with no engine request`() {
        migratedFromV2(ChayaDatabase.MIGRATION_2_3, ChayaDatabase.MIGRATION_3_4, ChayaDatabase.MIGRATION_4_5) { db ->
            db.execSQL(
                "UPDATE downloads SET request_headers = 'User-Agent: UA\nReferer: https://site.example/', " +
                    "audio_url = 'https://cdn.example/audio', audio_request_headers = 'User-Agent: UA2' WHERE id = 2",
            )
            db.query("SELECT request_headers, audio_url, audio_request_headers FROM downloads WHERE id = 2").use { cursor ->
                assertTrue(cursor.moveToFirst())
                val entity = DownloadEntity(
                    id = 2, url = "u", pageUrl = null, fileName = "b.mp4", mimeType = null, filePath = null,
                    totalBytes = null,
                    requestHeaders = cursor.getString(0),
                    audioUrl = cursor.getString(1),
                    audioRequestHeaders = cursor.getString(2),
                    lookupUrl = "https://site.example/watch",
                )
                val task = entity.toTask()

                assertEquals(mapOf("User-Agent" to "UA", "Referer" to "https://site.example/"), task.requestHeaders)
                assertEquals("https://cdn.example/audio", task.audioUrl)
                assertEquals(mapOf("User-Agent" to "UA2"), task.audioRequestHeaders)
                assertTrue(task.hasOwnRequest)
            }
        }
    }

    @Test
    fun `migrate 2 to 6 keeps every download and adds empty history and bookmarks`() {
        migratedFromV2(
            ChayaDatabase.MIGRATION_2_3, ChayaDatabase.MIGRATION_3_4, ChayaDatabase.MIGRATION_4_5,
            ChayaDatabase.MIGRATION_5_6,
        ) { db ->
            db.query("SELECT fileName FROM downloads ORDER BY id").use { cursor ->
                assertEquals(2, cursor.count)
                assertTrue(cursor.moveToFirst())
                assertEquals("a.mp4", cursor.getString(0))
            }
            db.query("SELECT COUNT(*) FROM history").use { assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
            db.query("SELECT COUNT(*) FROM bookmarks").use { assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)) }

            db.execSQL("INSERT INTO history (url, title, visitedAt, visits) VALUES ('https://a.example/', 'A', 5, 1)")
            db.execSQL("INSERT INTO bookmarks (url, title, createdAt) VALUES ('https://a.example/', 'A', 5)")
            db.query("SELECT title, visits FROM history").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("A", cursor.getString(0))
                assertEquals(1, cursor.getInt(1))
            }
        }
    }

    @Test
    fun `migrate 2 to 7 keeps every download, ungrouped, and a group key can be stored`() {
        migratedFromV2(
            ChayaDatabase.MIGRATION_2_3, ChayaDatabase.MIGRATION_3_4, ChayaDatabase.MIGRATION_4_5,
            ChayaDatabase.MIGRATION_5_6, ChayaDatabase.MIGRATION_6_7,
        ) { db ->
            db.query("SELECT fileName, group_key FROM downloads ORDER BY id").use { cursor ->
                assertEquals(2, cursor.count)
                assertTrue(cursor.moveToFirst())
                assertEquals("a.mp4", cursor.getString(0))
                assertTrue(cursor.isNull(1))
            }
            db.execSQL("UPDATE downloads SET group_key = 'https://x.example/post\nA post' WHERE id = 2")
            db.query("SELECT group_key FROM downloads WHERE id = 2").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("https://x.example/post\nA post", cursor.getString(0))
            }
        }
    }

    @Test
    fun `migrate 7 to 8 gives a download that came from a link its source and leaves a plain file without one`() {
        migratedFromV2(
            ChayaDatabase.MIGRATION_2_3, ChayaDatabase.MIGRATION_3_4, ChayaDatabase.MIGRATION_4_5,
            ChayaDatabase.MIGRATION_5_6, ChayaDatabase.MIGRATION_6_7,
        ) { db ->
            // Row 1: a plain file saved from a page. Row 2: a picture and sound the engine found for a link.
            db.execSQL("UPDATE downloads SET pageUrl = 'https://site.example/page' WHERE id = 1")
            db.execSQL(
                "UPDATE downloads SET pageUrl = 'https://www.youtube.com/watch?v=abc', " +
                    "audio_url = 'https://cdn.example/audio', request_headers = 'User-Agent: UA' WHERE id = 2",
            )

            ChayaDatabase.MIGRATION_7_8.migrate(db)

            db.query(
                "SELECT id, lookup_url, lookup_sign_in, lookup_choice, picture_format_id, picture_exact_size, " +
                    "picture_version, sound_format_id, sound_exact_size, sound_version FROM downloads ORDER BY id",
            ).use { cursor ->
                assertEquals(2, cursor.count)
                assertTrue(cursor.moveToFirst())
                assertTrue("a plain file has nothing to look up", cursor.isNull(1))
                assertTrue(cursor.moveToNext())
                assertEquals("https://www.youtube.com/watch?v=abc", cursor.getString(1))
                assertEquals(0, cursor.getInt(2))
                // No picture size and not audio: found again as "Video". Nothing says which file it was, so no identity.
                assertEquals("Video", cursor.getString(3))
                (4..9).forEach { assertTrue(cursor.isNull(it)) }
            }
            db.query("SELECT fileName, downloaded_bytes FROM downloads WHERE id = 2").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("b.mp4", cursor.getString(0))
                assertEquals(100L, cursor.getLong(1))
            }
        }
    }

    @Test
    fun `migrate 7 to 8 gives an item of a post no lookup, since a lookup finds posts by item and not by quality`() {
        migratedFromV2(
            ChayaDatabase.MIGRATION_2_3, ChayaDatabase.MIGRATION_3_4, ChayaDatabase.MIGRATION_4_5,
            ChayaDatabase.MIGRATION_5_6, ChayaDatabase.MIGRATION_6_7,
        ) { db ->
            db.execSQL(
                "UPDATE downloads SET pageUrl = 'https://www.instagram.com/p/abc/', mimeType = 'image/jpeg', " +
                    "request_headers = 'Referer: https://www.instagram.com/' WHERE id = 1",
            )

            ChayaDatabase.MIGRATION_7_8.migrate(db)

            db.query("SELECT lookup_url, lookup_choice FROM downloads WHERE id = 1").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertTrue(cursor.isNull(0))
                assertTrue(cursor.isNull(1))
            }
        }
    }

    @Test
    fun `migrate 7 to 8 keeps the picture size or the sound-only kind as the choice to find again`() {
        migratedFromV2(
            ChayaDatabase.MIGRATION_2_3, ChayaDatabase.MIGRATION_3_4, ChayaDatabase.MIGRATION_4_5,
            ChayaDatabase.MIGRATION_5_6, ChayaDatabase.MIGRATION_6_7,
        ) { db ->
            db.execSQL("UPDATE downloads SET pageUrl = 'https://p/1', audio_url = 'a', quality_height = 720 WHERE id = 1")
            db.execSQL("UPDATE downloads SET pageUrl = 'https://p/2', audio_url = 'a', mimeType = 'audio/mp4' WHERE id = 2")

            ChayaDatabase.MIGRATION_7_8.migrate(db)

            db.query("SELECT lookup_choice FROM downloads ORDER BY id").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("720p", cursor.getString(0))
                assertTrue(cursor.moveToNext())
                assertEquals("Audio only", cursor.getString(0))
            }
        }
    }

    @Test
    fun `a task's lookup source and track identities survive being stored and read back`() {
        val lookup = com.chaya.app.download.LookupSource(
            url = "https://www.youtube.com/watch?v=abc",
            usedSignIn = true,
            choice = "720p",
            picture = com.chaya.app.download.TrackIdentity("137", 1234L, "1700000000"),
            sound = com.chaya.app.download.TrackIdentity("140", 99L, "1700000001"),
        )
        val task = com.chaya.app.download.DownloadTask(
            id = 1, url = "u", pageUrl = "p", fileName = "a.mp4", mimeType = null, audioUrl = "a", lookup = lookup,
        )

        val back = DownloadEntity.fromTask(task).toTask()

        assertEquals(lookup, back.lookup)
        assertTrue(back.hasOwnRequest)
        assertNull(DownloadEntity.fromTask(task.copy(lookup = null)).toTask().lookup)
    }

    @Test
    fun `a denied address is offered another try only for a download looked up from a link`() {
        val denied = DownloadError.HttpStatus(403)
        val plain = com.chaya.app.download.DownloadTask(id = 1, url = "u", pageUrl = null, fileName = "a", mimeType = null, error = denied)
        val looked = plain.copy(lookup = com.chaya.app.download.LookupSource("https://www.youtube.com/watch?v=abc"))

        assertFalse(plain.canTryAgain)
        assertTrue(looked.canTryAgain)
        assertTrue(looked.copy(error = DownloadError.HttpStatus(401)).canTryAgain)
        assertTrue(looked.copy(error = DownloadError.RefusedAgain).canTryAgain)
        // Other final errors stay final, and other failures keep their button either way.
        assertFalse(looked.copy(error = DownloadError.HttpStatus(404)).canTryAgain)
        assertFalse(looked.copy(error = DownloadError.UnsupportedFormat).canTryAgain)
        assertTrue(looked.copy(error = DownloadError.StorageFull).canTryAgain)
        assertTrue(plain.copy(error = DownloadError.StorageFull).canTryAgain)
        assertTrue(plain.copy(error = DownloadError.Network(RuntimeException("x"))).canTryAgain)
    }

    @Test
    fun `migrate 8 to 9 preserves history and bookmarks and adds timestamp indexes`() {
        val file = createV2Database()
        try {
            val context = RuntimeEnvironment.getApplication()
            val config = SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(file.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(9) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
            val helper = FrameworkSQLiteOpenHelperFactory().create(config)
            val db = helper.writableDatabase
            ChayaDatabase.MIGRATION_2_3.migrate(db)
            ChayaDatabase.MIGRATION_3_4.migrate(db)
            ChayaDatabase.MIGRATION_4_5.migrate(db)
            ChayaDatabase.MIGRATION_5_6.migrate(db)
            ChayaDatabase.MIGRATION_6_7.migrate(db)
            ChayaDatabase.MIGRATION_7_8.migrate(db)

            db.execSQL("INSERT INTO history (url, title, visitedAt, visits) VALUES ('https://a.example/', 'A', 1000, 3)")
            db.execSQL("INSERT INTO bookmarks (url, title, createdAt) VALUES ('https://b.example/', 'B', 2000)")

            ChayaDatabase.MIGRATION_8_9.migrate(db)

            db.query("SELECT url, title, visitedAt, visits FROM history").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("https://a.example/", cursor.getString(0))
                assertEquals("A", cursor.getString(1))
                assertEquals(1000L, cursor.getLong(2))
                assertEquals(3, cursor.getInt(3))
            }
            db.query("SELECT url, title, createdAt FROM bookmarks").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("https://b.example/", cursor.getString(0))
                assertEquals("B", cursor.getString(1))
                assertEquals(2000L, cursor.getLong(2))
            }
            val indexes = buildSet {
                db.query("SELECT name FROM sqlite_master WHERE type = 'index'").use { cursor ->
                    while (cursor.moveToNext()) add(cursor.getString(0))
                }
            }
            assertTrue("index_history_visitedAt" in indexes)
            assertTrue("index_bookmarks_createdAt" in indexes)

            db.close()
            helper.close()
        } finally {
            file.parentFile?.deleteRecursively()
        }
    }

    /**
     * Room itself opens an old v2 file through the whole chain and checks every table against what the app
     * expects; a migration that left a table a different shape fails here, as it would on a phone.
     */
    @Test
    fun `Room opens a v2 database through every migration and the new tables work`() {
        val file = createV2Database()
        val database = Room.databaseBuilder(RuntimeEnvironment.getApplication(), ChayaDatabase::class.java, file.absolutePath)
            .addMigrations(
                ChayaDatabase.MIGRATION_2_3, ChayaDatabase.MIGRATION_3_4, ChayaDatabase.MIGRATION_4_5,
                ChayaDatabase.MIGRATION_5_6, ChayaDatabase.MIGRATION_6_7, ChayaDatabase.MIGRATION_7_8,
                ChayaDatabase.MIGRATION_8_9, ChayaDatabase.MIGRATION_9_10, ChayaDatabase.MIGRATION_10_11,
            )
            .allowMainThreadQueries()
            .build()
        try {
            runBlocking {
                assertEquals(listOf(1L, 2L), database.downloadDao().getAllOnce().map { it.id }.sorted())
                // Downloads from before posts were grouped stay ungrouped.
                assertTrue(database.downloadDao().getAllOnce().all { it.groupKey == null })

                database.historyDao().recordVisit("https://a.example/", "A", 10)
                database.historyDao().recordVisit("https://a.example/", "", 20)
                val row = database.historyDao().get("https://a.example/")!!
                assertEquals("A", row.title)
                assertEquals(2, row.visits)
                assertEquals(20L, row.visitedAt)

                assertFalse(database.bookmarkDao().contains("https://a.example/"))
                database.bookmarkDao().put(BookmarkEntity("https://a.example/", "A", 30))
                assertTrue(database.bookmarkDao().isBookmarked("https://a.example/").first())

                val indexes = buildSet {
                    database.openHelper.readableDatabase
                        .query("SELECT name FROM sqlite_master WHERE type = 'index'")
                        .use { cursor ->
                            while (cursor.moveToNext()) add(cursor.getString(0))
                        }
                }
                assertTrue("index_history_visitedAt" in indexes)
                assertTrue("index_bookmarks_createdAt" in indexes)
            }
        } finally {
            database.close()
            file.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun `an old row has no engine request`() {
        val task = DownloadEntity(
            id = 1, url = "u", pageUrl = null, fileName = "a.mp4", mimeType = null, filePath = null, totalBytes = null,
        ).toTask()

        assertEquals(emptyMap<String, String>(), task.requestHeaders)
        assertNull(task.audioUrl)
        assertEquals(false, task.hasOwnRequest)
    }

    @Test
    fun `legacy row without kind decodes to retryable unknown`() {
        val error = DownloadEntity.decodeError(null, null, "HTTP 403: Forbidden")

        assertTrue(error is DownloadError.Unknown)
        assertEquals("Couldn't finish the download — try again", error?.userMessage)
        assertEquals(true, error?.retryable)
    }

    @Test
    fun `classified error round-trips through kind and code`() {
        // Network/Unknown wrap a cause instance, so equality is on the
        // taxonomy slot (class + persisted columns), not data-class equals.
        for (original in listOf<DownloadError>(
            DownloadError.Network(RuntimeException("x")),
            DownloadError.HttpStatus(404),
            DownloadError.HttpStatus(503),
            DownloadError.StorageFull,
            DownloadError.UnsupportedFormat,
            DownloadError.CouldNotCombine(RuntimeException("x")),
            DownloadError.Cancelled,
            DownloadError.RefusedAgain,
            DownloadError.WebPageInstead,
            DownloadError.Unknown(RuntimeException("x")),
        )) {
            val (kind, code, message) = DownloadEntity.encodeError(original)
            val decoded = DownloadEntity.decodeError(kind, code, message)

            assertEquals(original::class, decoded!!::class)
            assertEquals(original.userMessage, decoded.userMessage)
            assertEquals(original.retryable, decoded.retryable)
            if (original is DownloadError.HttpStatus) {
                assertEquals(original.code, (decoded as DownloadError.HttpStatus).code)
            }
        }
    }

    @Test
    fun `null error encodes to all-null columns`() {
        val (kind, code, message) = DownloadEntity.encodeError(null)

        assertNull(kind)
        assertNull(code)
        assertNull(message)
    }

    @Test
    fun `migrate 9 to 10 adds nullable subtitle pipeline columns and preserves rows`() {
        migratedFromV2(
            ChayaDatabase.MIGRATION_2_3,
            ChayaDatabase.MIGRATION_3_4,
            ChayaDatabase.MIGRATION_4_5,
            ChayaDatabase.MIGRATION_5_6,
            ChayaDatabase.MIGRATION_6_7,
            ChayaDatabase.MIGRATION_7_8,
            ChayaDatabase.MIGRATION_8_9,
            ChayaDatabase.MIGRATION_9_10,
        ) { db ->
            db.query(
                "SELECT id, subtitle_make, subtitle_target_language, subtitle_stage, subtitle_error FROM downloads ORDER BY id",
            ).use { cursor ->
                assertEquals(2, cursor.count)
                assertTrue(cursor.moveToFirst())
                assertEquals(1L, cursor.getLong(0))
                assertTrue(cursor.isNull(1))
                assertTrue(cursor.isNull(2))
                assertTrue(cursor.isNull(3))
                assertTrue(cursor.isNull(4))
            }
        }
    }

    @Test
    fun `migrate 10 to 11 adds nullable deferred_quality column and preserves rows`() {
        migratedFromV2(
            ChayaDatabase.MIGRATION_2_3,
            ChayaDatabase.MIGRATION_3_4,
            ChayaDatabase.MIGRATION_4_5,
            ChayaDatabase.MIGRATION_5_6,
            ChayaDatabase.MIGRATION_6_7,
            ChayaDatabase.MIGRATION_7_8,
            ChayaDatabase.MIGRATION_8_9,
            ChayaDatabase.MIGRATION_9_10,
            ChayaDatabase.MIGRATION_10_11,
        ) { db ->
            db.query("SELECT id, deferred_quality FROM downloads ORDER BY id").use { cursor ->
                assertEquals(2, cursor.count)
                assertTrue(cursor.moveToFirst())
                assertEquals(1L, cursor.getLong(0))
                assertTrue(cursor.isNull(1))
                assertTrue(cursor.moveToNext())
                assertEquals(2L, cursor.getLong(0))
                assertTrue(cursor.isNull(1))
            }
        }
    }

    @Test
    fun `deferredQuality round-trips through DownloadEntity`() {
        val task = com.chaya.app.download.DownloadTask(
            id = 45L,
            url = "https://www.youtube.com/watch?v=abc12345678",
            pageUrl = "https://www.youtube.com/watch?v=abc12345678",
            fileName = "Sample.mp4",
            mimeType = "video/mp4",
            deferredQuality = com.chaya.app.download.QualityCap.UP_TO_1080P,
        )
        val entity = DownloadEntity.fromTask(task)
        assertEquals("1080p", entity.deferredQuality)
        val restored = entity.toTask()
        assertEquals(com.chaya.app.download.QualityCap.UP_TO_1080P, restored.deferredQuality)
        assertTrue(restored.isDeferred)
    }

    @Test
    fun `subtitle pipeline round-trips through DownloadEntity`() {
        val pipeline = com.chaya.app.subtitles.SubtitlePipeline(
            makeSubtitles = true,
            targetLanguage = "es",
            stage = com.chaya.app.subtitles.SubtitlePipelineStage.TRANSLATING,
            error = null,
        )
        val task = com.chaya.app.download.DownloadTask(
            id = 42L,
            url = "https://example.com/v.mp4",
            pageUrl = "https://example.com/watch?v=1",
            fileName = "v.mp4",
            mimeType = "video/mp4",
            subtitlePipeline = pipeline,
        )
        val restored = DownloadEntity.fromTask(task).toTask()
        assertEquals(pipeline, restored.subtitlePipeline)
    }

    @Test
    fun `DownloadEntity fromTask strips credential headers from video and audio columns`() {
        val task = com.chaya.app.download.DownloadTask(
            id = 43L,
            url = "https://cdn.example/v.mp4",
            pageUrl = "https://example.com/watch?v=1",
            fileName = "v.mp4",
            mimeType = "video/mp4",
            requestHeaders = mapOf(
                "User-Agent" to "UA/video",
                "Referer" to "https://example.com/watch?v=1",
                "Accept" to "*/*",
                "Cookie" to "sid=video-secret",
                "cookie2" to "old=secret",
                "AUTHORIZATION" to "Bearer video-token",
                "Proxy-Authorization" to "Basic proxy-secret",
            ),
            audioUrl = "https://cdn.example/a.m4a",
            audioRequestHeaders = mapOf(
                "User-Agent" to "UA/audio",
                "Cookie" to "sid=audio-secret",
                "Authorization" to "Bearer audio-token",
            ),
        )

        val entity = DownloadEntity.fromTask(task)

        assertFalse(entity.requestHeaders.orEmpty().contains("secret", ignoreCase = true))
        assertFalse(entity.requestHeaders.orEmpty().contains("token", ignoreCase = true))
        assertFalse(entity.audioRequestHeaders.orEmpty().contains("secret", ignoreCase = true))
        assertFalse(entity.audioRequestHeaders.orEmpty().contains("token", ignoreCase = true))
        val restored = entity.toTask()
        assertEquals(
            mapOf(
                "User-Agent" to "UA/video",
                "Referer" to "https://example.com/watch?v=1",
                "Accept" to "*/*",
            ),
            restored.requestHeaders,
        )
        assertEquals(mapOf("User-Agent" to "UA/audio"), restored.audioRequestHeaders)
    }

    @Test
    fun `DownloadEntity toTask strips legacy credential headers stored in SQLite`() {
        val legacyRow = DownloadEntity(
            id = 44L,
            url = "https://cdn.example/v.mp4",
            pageUrl = "https://example.com/watch?v=1",
            fileName = "v.mp4",
            mimeType = "video/mp4",
            filePath = null,
            totalBytes = null,
            requestHeaders = listOf(
                "User-Agent: UA/legacy",
                "Cookie: sid=leaked",
                "COOKIE2: old=leaked",
                "Referer: https://example.com/watch?v=1",
                "Authorization: Bearer leaked",
                "proxy-authorization: Basic leaked",
                "Accept: */*",
            ).joinToString("\n"),
            audioUrl = "https://cdn.example/a.m4a",
            audioRequestHeaders = listOf(
                "User-Agent: UA/audio-legacy",
                "Cookie: sid=audio-leaked",
                "Authorization: Bearer audio-leaked",
            ).joinToString("\n"),
        )

        val task = legacyRow.toTask()

        assertEquals(
            mapOf(
                "User-Agent" to "UA/legacy",
                "Referer" to "https://example.com/watch?v=1",
                "Accept" to "*/*",
            ),
            task.requestHeaders,
        )
        assertEquals(mapOf("User-Agent" to "UA/audio-legacy"), task.audioRequestHeaders)
    }
}
