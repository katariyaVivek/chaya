package com.chaya.app.supercut

import android.net.Uri
import androidx.media3.datasource.DataSource
import com.chaya.app.download.DownloadManager
import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.subtitles.LineSearch
import com.chaya.app.subtitles.SubtitleWord
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Pure JVM tests for supercut playback source resolution across local files, exported URIs,
 * cached Media3 streams, and missing/deleted downloads.
 */
class SupercutPlaylistTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun task(
        id: Long,
        filePath: String? = null,
        exportedUri: String? = null,
    ) = DownloadTask(
        id = id,
        url = "https://example.com/video/$id.mp4",
        pageUrl = "https://example.com/watch/$id",
        fileName = "video_$id.mp4",
        mimeType = "video/mp4",
        state = DownloadState.COMPLETED,
        filePath = filePath,
        exportedUri = exportedUri,
        title = "Video $id",
    )

    private fun hit(id: Long, start: Long = 1_000L, end: Long = 3_000L, text: String = "actually here") =
        LineSearch.Hit(id, "Video $id", "en", start, end, text, listOf(0 until 8))

    @Test
    fun `resolveSource prefers existing local file, then exportedUri, then cached stream, else null`() {
        val localFile = tempFolder.newFile("clip1.mp4")
        val localTask = task(1L, filePath = localFile.absolutePath, exportedUri = "content://media/1")
        val localSource = SupercutPlaylist.resolveSource(localTask) { null }
        assertTrue(localSource is SupercutSource.LocalFile)
        assertEquals(localFile.absolutePath, (localSource as SupercutSource.LocalFile).file.absolutePath)

        // Missing local file falls through to exportedUri.
        val exportedTask = task(2L, filePath = "/nonexistent/deleted.mp4", exportedUri = "content://media/2")
        val exportedSource = SupercutPlaylist.resolveSource(exportedTask) { null }
        assertTrue(exportedSource is SupercutSource.ExportedUri)
        assertEquals("content://media/2", (exportedSource as SupercutSource.ExportedUri).uriString)

        // Cached Media3 stream when neither local file nor exportedUri is available.
        val streamPlayback = DownloadManager.StreamPlayback(
            factory = mockk<DataSource.Factory>(),
            uri = mockk<Uri>(),
            mimeType = "application/x-mpegURL",
        )
        val cachedTask = task(3L, filePath = null, exportedUri = null)
        val cachedSource = SupercutPlaylist.resolveSource(cachedTask) { id -> if (id == 3L) streamPlayback else null }
        assertTrue(cachedSource is SupercutSource.CachedStream)
        assertEquals(streamPlayback, (cachedSource as SupercutSource.CachedStream).playback)

        // Missing task or deleted file with no fallback returns null.
        assertNull(SupercutPlaylist.resolveSource(null) { null })
        val deletedTask = task(4L, filePath = "/nonexistent/gone.mp4", exportedUri = null)
        assertNull(SupercutPlaylist.resolveSource(deletedTask) { null })
    }

    @Test
    fun `buildMoments skips missing downloads, caches loadWords per video, and interleaves`() {
        val file1 = tempFolder.newFile("v1.mp4")
        val tasksById = mapOf(
            1L to task(1L, filePath = file1.absolutePath),
            2L to task(2L, exportedUri = "content://media/2"),
            // 3L intentionally missing (deleted download)
        )
        val hits = listOf(
            hit(1L, start = 2_000L, end = 4_000L, text = "actually one"),
            hit(1L, start = 6_000L, end = 8_000L, text = "actually two"),
            hit(3L, start = 1_000L, end = 2_000L, text = "actually deleted"),
            hit(2L, start = 3_000L, end = 5_000L, text = "actually three"),
        )
        val loadCounts = mutableMapOf<Long, Int>()
        val wordsByVideo = mapOf(
            1L to listOf(
                SubtitleWord("actually", 2_300L, 2_700L),
                SubtitleWord("one", 2_750L, 3_000L),
                SubtitleWord("actually", 6_200L, 6_600L),
                SubtitleWord("two", 6_650L, 6_900L),
            ),
        )

        val moments = SupercutPlaylist.buildMoments(
            hits = hits,
            tasksById = tasksById,
            loadWords = { id ->
                loadCounts[id] = (loadCounts[id] ?: 0) + 1
                wordsByVideo[id].orEmpty()
            },
            streamPlayback = { null },
        )

        // Deleted video 3L is skipped -> 3 playable moments.
        assertEquals(3, moments.size)
        // Video 1L's words were loaded only once despite having 2 hits.
        assertEquals(1, loadCounts[1L])
        // Interleaved: 1L, 2L, 1L (no consecutive 1L).
        assertEquals(listOf(1L, 2L, 1L), moments.map { it.taskId })
        // Video 1L hits are word-timed; video 2L hit falls back to line bounds.
        assertTrue(moments[0].wordTimed)
        assertEquals(2_100L, moments[0].startMs)
        assertEquals(2_900L, moments[0].endMs)
        assertEquals(3_000L, moments[1].startMs)
        assertEquals(5_000L, moments[1].endMs)
    }
}
