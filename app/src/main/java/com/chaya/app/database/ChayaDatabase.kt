package com.chaya.app.database

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [DownloadEntity::class, HistoryEntity::class, BookmarkEntity::class],
    version = 11,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class ChayaDatabase : RoomDatabase() {
    abstract fun downloadDao(): DownloadDao
    abstract fun historyDao(): HistoryDao
    abstract fun bookmarkDao(): BookmarkDao

    companion object {
        /** Adds the 2.2 error-taxonomy columns; existing rows keep their legacy message. */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE downloads ADD COLUMN error_kind TEXT")
                db.execSQL("ALTER TABLE downloads ADD COLUMN error_code INTEGER")
            }
        }

        /** Adds the title, thumbnail and quality the redesigned downloads list shows; old rows keep NULLs. */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE downloads ADD COLUMN title TEXT")
                db.execSQL("ALTER TABLE downloads ADD COLUMN thumbnail_url TEXT")
                db.execSQL("ALTER TABLE downloads ADD COLUMN quality_height INTEGER")
            }
        }

        /** Adds what a picture-plus-sound download needs: the engine's request headers and the sound file's address. */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE downloads ADD COLUMN request_headers TEXT")
                db.execSQL("ALTER TABLE downloads ADD COLUMN audio_url TEXT")
                db.execSQL("ALTER TABLE downloads ADD COLUMN audio_request_headers TEXT")
            }
        }

        /** Adds the browser's history and bookmarks; downloads are untouched. */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `history` (`url` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                        "`visitedAt` INTEGER NOT NULL, `visits` INTEGER NOT NULL, PRIMARY KEY(`url`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `bookmarks` (`url` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, PRIMARY KEY(`url`))",
                )
            }
        }

        /** Adds the key that ties the files of one post together for the library; older rows stay ungrouped. */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE downloads ADD COLUMN group_key TEXT")
            }
        }

        /**
         * Adds the link a download was looked up from and which file each of its tracks is, so a download whose address
         * has expired can be looked up again. A video saved from a link before this keeps working: the page it came from
         * (the link it was looked up from) is its source, with no identity, so a retry finds the same quality again and starts its files over.
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE downloads ADD COLUMN lookup_url TEXT")
                db.execSQL("ALTER TABLE downloads ADD COLUMN lookup_sign_in INTEGER")
                db.execSQL("ALTER TABLE downloads ADD COLUMN lookup_choice TEXT")
                db.execSQL("ALTER TABLE downloads ADD COLUMN picture_format_id TEXT")
                db.execSQL("ALTER TABLE downloads ADD COLUMN picture_exact_size INTEGER")
                db.execSQL("ALTER TABLE downloads ADD COLUMN picture_version TEXT")
                db.execSQL("ALTER TABLE downloads ADD COLUMN sound_format_id TEXT")
                db.execSQL("ALTER TABLE downloads ADD COLUMN sound_exact_size INTEGER")
                db.execSQL("ALTER TABLE downloads ADD COLUMN sound_version TEXT")
                // What the old guess called "its own request" (a sound file or engine headers) came from a lookup of pageUrl.
                db.execSQL(
                    "UPDATE downloads SET lookup_url = pageUrl, lookup_sign_in = 0 WHERE pageUrl IS NOT NULL AND pageUrl != '' " +
                        "AND (audio_url IS NOT NULL OR (request_headers IS NOT NULL AND request_headers != '')) " +
                        // An item of a post (a picture, say) has no quality or sound to find again, and a lookup of a post
                        // answers with its items, so it is left without a lookup: a refused address is final for it.
                        "AND (audio_url IS NOT NULL OR quality_height IS NOT NULL OR mimeType LIKE 'audio/%')",
                )
                // No ids were kept, so the choice is found again by its picture size (or as the sound alone); its bytes restart.
                db.execSQL(
                    "UPDATE downloads SET lookup_choice = CASE WHEN quality_height IS NOT NULL THEN quality_height || 'p' " +
                        "WHEN mimeType LIKE 'audio/%' THEN 'Audio only' ELSE 'Video' END WHERE lookup_url IS NOT NULL",
                )
            }
        }

        /** Adds timestamp indexes on history and bookmarks so recent lists and range clears avoid table-wide sorts. */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_history_visitedAt` ON `history` (`visitedAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_bookmarks_createdAt` ON `bookmarks` (`createdAt`)")
            }
        }

        /** Adds the per-item post-download subtitle pipeline plan and stage; older rows keep NULLs. */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE downloads ADD COLUMN subtitle_make INTEGER")
                db.execSQL("ALTER TABLE downloads ADD COLUMN subtitle_target_language TEXT")
                db.execSQL("ALTER TABLE downloads ADD COLUMN subtitle_stage TEXT")
                db.execSQL("ALTER TABLE downloads ADD COLUMN subtitle_error TEXT")
            }
        }

        /** Adds the quality cap for deferred videos (from playlists or channels); older rows keep NULL. */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE downloads ADD COLUMN deferred_quality TEXT")
            }
        }

        @Volatile
        private var INSTANCE: ChayaDatabase? = null

        fun getInstance(context: Context): ChayaDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    ChayaDatabase::class.java,
                    "chaya.db"
                )
                    // Explicit migration chain — never wipe user history on upgrade.
                    .addMigrations(
                        MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6,
                        MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10,
                        MIGRATION_10_11,
                    )
                    .build().also { INSTANCE = it }
            }
        }

        @VisibleForTesting
        internal fun closeAndResetForTests() {
            synchronized(this) {
                val existing = INSTANCE
                INSTANCE = null
                if (existing != null && existing.isOpen) {
                    existing.close()
                }
            }
        }
    }
}
