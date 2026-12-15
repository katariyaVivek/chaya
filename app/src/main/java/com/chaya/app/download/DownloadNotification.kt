package com.chaya.app.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.chaya.app.MainActivity
import com.chaya.app.OpenedDownloads
import androidx.core.app.NotificationCompat
import kotlin.math.roundToLong

object DownloadNotification {
    const val CHANNEL_ID = "chaya_downloads"
    const val NOTIFICATION_ID = 1
    /** Completion notifications start from here to avoid clashing with the FGS id. */
    const val COMPLETE_ID_BASE = 1000

    const val ACTION_CANCEL = "com.chaya.app.action.CANCEL_DOWNLOAD"
    const val ACTION_PAUSE = "com.chaya.app.action.PAUSE_DOWNLOAD"
    const val EXTRA_DOWNLOAD_ID = "download_id"

    fun createChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Downloads",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Active download progress"
            setShowBadge(false)
        }
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    fun buildProgressNotification(context: Context, task: DownloadTask): Notification {
        if (task.state == DownloadState.WAITING_FOR_NETWORK) {
            return buildWaitingNotification(context, task)
        }
        val cancelIntent = serviceIntent(context, ACTION_CANCEL, task.id)
        val pauseIntent = serviceIntent(context, ACTION_PAUSE, task.id)

        val progressMax = task.totalBytes?.toInt()?.coerceAtLeast(0) ?: 0
        val isIndeterminate = task.totalBytes == null || task.totalBytes <= 0

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(titleOf(task))
            .setContentText(progressText(task))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(progressMax, task.downloadedBytes.toInt().coerceAtLeast(0), isIndeterminate)
            .addAction(android.R.drawable.ic_media_pause, "Pause", pauseIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Cancel",
                cancelIntent
            )
            .build()
    }

    /** Ongoing notification shown while a download waits for validated internet connectivity. */
    fun buildWaitingNotification(context: Context, task: DownloadTask): Notification {
        val cancelIntent = serviceIntent(context, ACTION_CANCEL, task.id)
        val pauseIntent = serviceIntent(context, ACTION_PAUSE, task.id)

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(titleOf(task))
            .setContentText("Waiting for connection")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_pause, "Pause", pauseIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Cancel",
                cancelIntent
            )
            .build()
    }

    /** Minimal notification used when the service must promote itself with no active work. */
    fun buildIdleNotification(context: Context): Notification =
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Download manager")
            .setContentText("Working…")
            .setOngoing(true)
            .build()

    /**
     * "Download complete", named by its title. A tap opens it in Chaya: it used to do nothing, as the notification had
     * nowhere to go.
     */
    fun buildCompleteNotification(context: Context, task: DownloadTask): Notification =
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(titleOf(task))
            .setContentText("Download complete")
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(openIntent(context, task.id))
            .build()

    /** What a download is called in its notification: its title (the video's, the page's), else its file's name. */
    fun titleOf(task: DownloadTask): String = task.title?.trim()?.takeIf { it.isNotEmpty() } ?: task.fileName

    /** Opens the app on download [taskId] ([com.chaya.app.OpenedDownloads]). */
    private fun openIntent(context: Context, taskId: Long): PendingIntent =
        PendingIntent.getActivity(
            context,
            (COMPLETE_ID_BASE + taskId).toInt(),
            Intent(context, MainActivity::class.java)
                .putExtra(OpenedDownloads.EXTRA_DOWNLOAD_ID, taskId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun serviceIntent(context: Context, action: String, taskId: Long): PendingIntent =
        PendingIntent.getForegroundService(
            context,
            (action.hashCode() + taskId).toInt(),
            Intent(context, DownloadService::class.java).apply {
                this.action = action
                putExtra(EXTRA_DOWNLOAD_ID, taskId)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    internal fun progressText(task: DownloadTask): String {
        val bytes = formatBytes(task.downloadedBytes, task.totalBytes)
        val rate = formatTransferRate(task.bytesPerSecond, task.downloadedBytes, task.totalBytes)
        return if (rate.isNotEmpty()) "$bytes · $rate" else bytes
    }

    private fun formatBytes(downloaded: Long, total: Long?): String {
        val dl = formatFileSize(downloaded)
        return if (total != null && total > 0) "$dl / ${formatFileSize(total)}" else dl
    }

    fun formatFileSize(bytes: Long): String = when {
        bytes >= 1_073_741_824 -> "%.1f GB".format(bytes / 1_073_741_824.0)
        bytes >= 1_048_576 -> "%.1f MB".format(bytes / 1_048_576.0)
        bytes >= 1024 -> "%.1f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }

    fun formatSpeed(bytesPerSecond: Long): String = "${formatFileSize(bytesPerSecond.coerceAtLeast(0L))}/s"

    fun formatTimeLeft(seconds: Double): String {
        val s = maxOf(1L, seconds.roundToLong())
        return when {
            s < 60L -> "$s s"
            s < 3600L -> "${s / 60L} min ${s % 60L} s"
            else -> "${s / 3600L} h ${(s % 3600L) / 60L} min"
        }
    }

    fun formatTransferRate(bytesPerSecond: Long, downloadedBytes: Long, totalBytes: Long?): String {
        if (bytesPerSecond <= 0L) return ""
        val speed = formatSpeed(bytesPerSecond)
        if (totalBytes != null && totalBytes > 0L && totalBytes > downloadedBytes) {
            val remainingSeconds = (totalBytes - downloadedBytes).toDouble() / bytesPerSecond
            return "$speed · ${formatTimeLeft(remainingSeconds)} left"
        }
        return speed
    }
}
