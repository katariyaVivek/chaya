package com.chaya.app.home

import com.chaya.app.download.DownloadState
import com.chaya.app.download.DownloadTask
import com.chaya.app.ui.components.MarkMode
import com.chaya.app.ui.components.MarkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** How far the downloads are together, and what the two suns on Home say of them and open. */
class SavingTest {

    private fun task(id: Long, state: DownloadState, done: Long = 0, total: Long? = null, at: Long = id) = DownloadTask(
        id = id, url = "https://cdn.example/$id", pageUrl = "https://example.com/$id", fileName = "$id.mp4", mimeType = "video/mp4",
        state = state, createdAt = id, updatedAt = at, downloadedBytes = done, totalBytes = total,
    )

    @Test
    fun `downloads still going are counted, and how far they are is weighted by size`() {
        val saving = Saving.of(
            listOf(
                task(1, DownloadState.DOWNLOADING, done = 50, total = 100),
                task(2, DownloadState.PAUSED, done = 0, total = 300),
                task(3, DownloadState.COMPLETED, done = 900, total = 900),
            ),
        )

        assertEquals(2, saving?.running)
        assertEquals(50f / 400f, saving?.fraction ?: -1f, 0.0001f)
    }

    @Test
    fun `a download that does not know its size yet is counted but leaves how far to those that do`() {
        val stream = task(1, DownloadState.DOWNLOADING, done = 12_000)
        assertEquals(Saving(1, null), Saving.of(listOf(stream)))

        val both = Saving.of(listOf(stream, task(2, DownloadState.QUEUED, done = 25, total = 100)))
        assertEquals(2, both?.running)
        assertEquals(0.25f, both?.fraction ?: -1f, 0.0001f)
    }

    @Test
    fun `nothing going, no progress`() {
        assertNull(Saving.of(listOf(task(1, DownloadState.COMPLETED), task(2, DownloadState.FAILED))))
    }

    private fun now(vararg tasks: DownloadTask, today: Long = 0, seenAt: Long = 0) = SavingNow.of(tasks.toList(), today, seenAt)

    @Test
    fun `the suns follow what is saving, hold still while all of it is paused, and rest when nothing is`() {
        assertEquals(MarkState(MarkMode.SAVING, 0.5f), now(task(1, DownloadState.DOWNLOADING, 50, 100)).mark)
        assertEquals(MarkState(MarkMode.UNKNOWN, 0f), now(task(1, DownloadState.DOWNLOADING, 50)).mark)
        assertEquals(MarkState(MarkMode.PAUSED, 0.5f), now(task(1, DownloadState.PAUSED, 50, 100)).mark)
        assertEquals(MarkState.Rest, now(task(1, DownloadState.COMPLETED), task(2, DownloadState.FAILED)).mark)
    }

    @Test
    fun `they say it too`() {
        assertEquals("Nothing is saving", now().spoken)
        assertEquals("1 saving, 50%", now(task(1, DownloadState.DOWNLOADING, 50, 100)).spoken)
        assertEquals("1 saving", now(task(1, DownloadState.DOWNLOADING, 50)).spoken)
        assertEquals("1 waiting", now(task(1, DownloadState.PAUSED, 50, 100)).spoken)
        assertEquals("Nothing is saving, 1 didn't save", now(task(1, DownloadState.FAILED)).spoken)
    }

    @Test
    fun `a failure puts a dot there until it was looked at, and stays in the sheet after`() {
        val failed = task(1, DownloadState.FAILED, at = 500)
        assertEquals(1, now(failed, seenAt = 400).unseen)
        val seen = now(failed, seenAt = 600)
        assertEquals(0, seen.unseen)
        assertEquals(listOf(1L), seen.failed.map { it.id })
        // The one after it is new again
        assertEquals(1, now(failed, task(2, DownloadState.FAILED, at = 700), seenAt = 600).unseen)
    }

    @Test
    fun `only what was saved today is listed as just saved, newest first`() {
        val now = now(
            task(1, DownloadState.COMPLETED, at = 90), task(2, DownloadState.COMPLETED, at = 110), task(3, DownloadState.COMPLETED, at = 120),
            today = 100,
        )
        assertEquals(listOf(3L, 2L), now.saved.map { it.id })
        assertTrue(now(task(1, DownloadState.COMPLETED, at = 90), today = 100).isEmpty)
    }
}
