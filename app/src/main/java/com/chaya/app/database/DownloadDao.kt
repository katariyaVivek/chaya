package com.chaya.app.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.chaya.app.download.DownloadState

@Dao
interface DownloadDao {

    @Query("SELECT * FROM downloads ORDER BY updated_at DESC")
    suspend fun getAllOnce(): List<DownloadEntity>

    @Query("SELECT * FROM downloads WHERE id = :id")
    suspend fun getById(id: Long): DownloadEntity?

    @Query("SELECT COALESCE(MAX(id), 0) FROM downloads")
    suspend fun getMaxId(): Long

    /** Ids are explicit — REPLACE lets us upsert rows safely. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(task: DownloadEntity)

    /** All of them or, if the app ends meanwhile, none. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(tasks: List<DownloadEntity>)

    @Update
    suspend fun update(task: DownloadEntity)

    @Query("UPDATE downloads SET state = :state, updated_at = :now WHERE id = :id")
    suspend fun updateState(id: Long, state: DownloadState, now: Long = System.currentTimeMillis())

    @Query("UPDATE downloads SET subtitle_stage = :stage, subtitle_error = :error, updated_at = :now WHERE id = :id")
    suspend fun updateSubtitlePipeline(id: Long, stage: String?, error: String?, now: Long = System.currentTimeMillis())

    @Query("DELETE FROM downloads WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM downloads")
    suspend fun deleteAll()
}
