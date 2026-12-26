package com.chaya.app.download

import android.Manifest
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.chaya.app.ChayaApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps downloads alive in the background and shows
 * a progress notification.
 */
class DownloadService : Service() {
    private var observerJob: Job? = null
    private var waitingTimeoutJob: Job? = null
    private var lastStartId: Int = 0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        DownloadNotification.createChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val app = application as ChayaApplication

        when (intent?.action) {
            DownloadNotification.ACTION_CANCEL -> {
                app.downloadManager.cancelDownload(
                    intent.getLongExtra(DownloadNotification.EXTRA_DOWNLOAD_ID, -1L)
                )
            }
            DownloadNotification.ACTION_PAUSE -> {
                app.downloadManager.pauseDownload(
                    intent.getLongExtra(DownloadNotification.EXTRA_DOWNLOAD_ID, -1L)
                )
            }
        }

        // ALWAYS promote to foreground immediately — startForegroundService
        // gives us ~5 seconds or the system crashes the app.
        val tasksNow = app.downloadManager.downloads.value
        val active = tasksNow.filter { it.state.isActive }
        val waiting = tasksNow.filter { it.state == DownloadState.WAITING_FOR_NETWORK }
        val shown = active.lastOrNull() ?: waiting.lastOrNull()
        startForeground(
            DownloadNotification.NOTIFICATION_ID,
            if (shown != null) {
                DownloadNotification.buildProgressNotification(this, shown)
            } else {
                DownloadNotification.buildIdleNotification(this)
            }
        )

        // Re-check even if observerJob is already active: StateFlow will not re-emit an unchanged empty state.
        if (tasksNow.none { it.state.isUnderway }) {
            // A small file can finish before the service starts, and no observer will see it.
            announceFinished(app, tasksNow)
            waitingTimeoutJob?.cancel()
            waitingTimeoutJob = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(lastStartId)
            return START_NOT_STICKY
        }

        if (observerJob?.isActive != true) {
            observerJob = scope.launch {
                app.downloadManager.downloads.collectLatest { tasks ->
                    val currentActive = tasks.filter { it.state.isActive }
                    val currentWaiting = tasks.filter { it.state == DownloadState.WAITING_FOR_NETWORK }

                    // As each one finishes, not only when the last one does.
                    announceFinished(app, tasks)

                    when {
                        currentActive.isNotEmpty() -> {
                            waitingTimeoutJob?.cancel()
                            waitingTimeoutJob = null
                            startForeground(
                                DownloadNotification.NOTIFICATION_ID,
                                DownloadNotification.buildProgressNotification(
                                    this@DownloadService,
                                    currentActive.last()
                                )
                            )
                        }
                        currentWaiting.isNotEmpty() -> {
                            startForeground(
                                DownloadNotification.NOTIFICATION_ID,
                                DownloadNotification.buildProgressNotification(
                                    this@DownloadService,
                                    currentWaiting.last()
                                )
                            )
                            if (waitingTimeoutJob?.isActive != true) {
                                waitingTimeoutJob = scope.launch {
                                    delay(offlineGraceMillis)
                                    app.downloadManager.pauseWaitingTasks()
                                }
                            }
                        }
                        else -> {
                            waitingTimeoutJob?.cancel()
                            waitingTimeoutJob = null
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf(lastStartId)
                        }
                    }
                }
            }
        }

        return START_NOT_STICKY
    }

    private fun announceFinished(app: ChayaApplication, tasks: List<DownloadTask>) {
        app.completionNotices.toAnnounce(tasks).forEach { t ->
            safeNotify(
                (DownloadNotification.COMPLETE_ID_BASE + t.id).toInt(),
                DownloadNotification.buildCompleteNotification(this, t)
            )
        }
    }

    private fun safeNotify(id: Int, notification: android.app.Notification) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        runCatching { NotificationManagerCompat.from(this).notify(id, notification) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        waitingTimeoutJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        /** Bounded offline foreground wait (30 minutes) so Android 15 dataSync quota is not exhausted. */
        const val OFFLINE_GRACE_WINDOW_MILLIS = 30L * 60L * 1000L

        @VisibleForTesting
        internal var offlineGraceMillis: Long = OFFLINE_GRACE_WINDOW_MILLIS
    }
}
