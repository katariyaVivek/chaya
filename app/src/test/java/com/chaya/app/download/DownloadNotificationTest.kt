package com.chaya.app.download

import android.app.Notification
import androidx.core.app.NotificationCompat
import com.chaya.app.MainActivity
import com.chaya.app.OpenedDownloads
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** "Download complete": named by the video's title, and opening it when tapped. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadNotificationTest {

    private val context = RuntimeEnvironment.getApplication()

    private fun task(title: String?) = DownloadTask(
        id = 42,
        url = "https://cdn.example/6cf38ed091e3ffa8f52a0d36084ad92.mp4",
        pageUrl = null,
        fileName = "6cf38ed091e3ffa8f52a0d36084ad92.mp4",
        mimeType = "video/mp4",
        state = DownloadState.COMPLETED,
        title = title,
    )

    @Test
    fun `it is named by the download's title, else its file`() {
        assertEquals("Episode 4", DownloadNotification.titleOf(task("Episode 4")))
        assertEquals("6cf38ed091e3ffa8f52a0d36084ad92.mp4", DownloadNotification.titleOf(task(" ")))
        val built = DownloadNotification.buildCompleteNotification(context, task("Episode 4"))
        assertEquals("Episode 4", built.extras.getCharSequence(NotificationCompat.EXTRA_TITLE).toString())
    }

    @Test
    fun `a tap opens the app on that download`() {
        // It had no intent: tapping it did nothing.
        val built: Notification = DownloadNotification.buildCompleteNotification(context, task("Episode 4"))
        val tap = built.contentIntent
        assertNotNull(tap)
        val opened = shadowOf(tap).savedIntent
        assertEquals(MainActivity::class.java.name, opened.component?.className)
        assertEquals(42L, opened.getLongExtra(OpenedDownloads.EXTRA_DOWNLOAD_ID, -1))
    }

    @Test
    fun `waiting for network notification shows Waiting for connection with pause and cancel actions`() {
        val waitingTask = task("Tokyo Rain Walk 4K").copy(
            state = DownloadState.WAITING_FOR_NETWORK,
            downloadedBytes = 18_400_000L,
        )
        val built = DownloadNotification.buildProgressNotification(context, waitingTask)

        assertEquals("Tokyo Rain Walk 4K", built.extras.getCharSequence(NotificationCompat.EXTRA_TITLE).toString())
        assertEquals("Waiting for connection", built.extras.getCharSequence(NotificationCompat.EXTRA_TEXT).toString())
        assertEquals(listOf("Pause", "Cancel"), built.actions.map { it.title.toString() })
    }

    @Test
    fun `formatSpeed and formatTimeLeft match Windows formatting rules`() {
        assertEquals("0 B/s", DownloadNotification.formatSpeed(0))
        assertEquals("512 B/s", DownloadNotification.formatSpeed(512))
        assertEquals("1.0 KB/s", DownloadNotification.formatSpeed(1024))
        assertEquals("4.2 MB/s", DownloadNotification.formatSpeed(4_404_019))
        assertEquals("1.5 GB/s", DownloadNotification.formatSpeed(1_610_612_736))

        assertEquals("1 s", DownloadNotification.formatTimeLeft(0.1))
        assertEquals("6 s", DownloadNotification.formatTimeLeft(5.7))
        assertEquals("1 min 0 s", DownloadNotification.formatTimeLeft(59.6))
        assertEquals("2 min 5 s", DownloadNotification.formatTimeLeft(125.0))
        assertEquals("1 h 0 min", DownloadNotification.formatTimeLeft(3600.0))
        assertEquals("2 h 15 min", DownloadNotification.formatTimeLeft(8100.0))
    }

    @Test
    fun `progress notification shows bytes alone when speed is zero and appends speed and ETA when known`() {
        val mb = 1_048_576L
        val base = task("Building a Solar Workshop").copy(
            state = DownloadState.DOWNLOADING,
            downloadedBytes = 24 * mb,
            totalBytes = 48 * mb,
            bytesPerSecond = 0L,
        )

        val noSpeed = DownloadNotification.buildProgressNotification(context, base)
        assertEquals("24.0 MB / 48.0 MB", noSpeed.extras.getCharSequence(NotificationCompat.EXTRA_TEXT).toString())

        val withSpeed = DownloadNotification.buildProgressNotification(
            context,
            base.copy(bytesPerSecond = 4 * mb),
        )
        assertEquals(
            "24.0 MB / 48.0 MB · 4.0 MB/s · 6 s left",
            withSpeed.extras.getCharSequence(NotificationCompat.EXTRA_TEXT).toString(),
        )
    }

    @Test
    fun `progress notification omits ETA for unknown-size streams and completed byte counts`() {
        val mb = 1_048_576L
        val stream = task("Live replay").copy(
            state = DownloadState.DOWNLOADING,
            downloadedBytes = 5 * mb,
            totalBytes = null,
            bytesPerSecond = 2 * mb,
        )
        val streamNotif = DownloadNotification.buildProgressNotification(context, stream)
        assertEquals("5.0 MB · 2.0 MB/s", streamNotif.extras.getCharSequence(NotificationCompat.EXTRA_TEXT).toString())

        val doneBytes = stream.copy(totalBytes = 5 * mb)
        val doneNotif = DownloadNotification.buildProgressNotification(context, doneBytes)
        assertEquals("5.0 MB / 5.0 MB · 2.0 MB/s", doneNotif.extras.getCharSequence(NotificationCompat.EXTRA_TEXT).toString())
    }
}
