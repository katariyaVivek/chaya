package com.chaya.app.ui.player

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.SessionCommand
import com.chaya.app.ChayaApplication
import com.chaya.app.MainActivity
import com.chaya.app.OpenedDownloads
import com.chaya.app.download.DownloadManager
import com.chaya.app.download.DownloadTask
import com.chaya.app.download.isOwn
import com.chaya.app.downloads.displayTitle
import com.chaya.app.library.SourceSite
import com.chaya.app.library.siteOf
import com.chaya.app.streaming.StreamMime
import java.io.File

/** What plays: a saved file from the file; a stream saved only in Media3's cache through that cache. */
internal data class PlaybackSource(
    val uri: Uri,
    val mimeType: String?,
    /** How Media3's cache is read, for a stream only the cache holds. */
    val cached: DownloadManager.StreamPlayback? = null,
)

/** Resolves a completed download to its local file, exported document URI, or cached Media3 stream. */
internal fun resolvePlaybackSource(app: ChayaApplication, task: DownloadTask): PlaybackSource? {
    // A file is read for what it is: a stream saved as one MP4 still carries the stream's type
    task.filePath?.let(::File)?.takeIf { it.isFile }?.let { return PlaybackSource(it.toUri(), null) }
    task.exportedUri?.let { return PlaybackSource(it.toUri(), null) }
    return app.downloadManager.streamPlaybackFor(task.id)?.let { PlaybackSource(it.uri, it.mimeType, it) }
}

/** "YouTube · 1080p": where it came from, and its quality when known; "On this phone" for the person's own. */
internal fun playbackFactsOf(task: DownloadTask): String =
    if (task.isOwn) "On this phone"
    else listOfNotNull(
        siteOf(task).takeIf { it != SourceSite.OTHER }?.label,
        task.qualityHeight?.takeIf { it >= 144 }?.let { "${it}p" },
    ).joinToString(" · ")

/**
 * Builds the [MediaItem] handed to ExoPlayer and MediaSession for a saved download.
 *
 * Only local artwork URIs (`file://` or `content://`) are attached so local playback never triggers network requests.
 */
@OptIn(UnstableApi::class)
internal fun buildPlaybackMediaItem(
    task: DownloadTask,
    source: PlaybackSource,
    artworkUri: Uri? = null,
): MediaItem {
    val localArtwork = artworkUri?.takeIf { it.scheme == "file" || it.scheme == "content" }
    val subtitle = playbackFactsOf(task).takeIf { it.isNotEmpty() }
    val metadata = MediaMetadata.Builder()
        .setTitle(displayTitle(task))
        .apply {
            subtitle?.let { setSubtitle(it) }
            localArtwork?.let { setArtworkUri(it) }
        }
        .setMediaType(MediaMetadata.MEDIA_TYPE_VIDEO)
        .build()
    return MediaItem.Builder()
        .setMediaId(task.id.toString())
        .setUri(source.uri)
        .setMediaMetadata(metadata)
        .apply { StreamMime.forMedia3(source.mimeType)?.let { setMimeType(it) } }
        .build()
}

/**
 * PendingIntent attached to [androidx.media3.session.MediaSession.setSessionActivity] so tapping the
 * media notification or lock-screen card returns directly to the playing video in [MainActivity].
 */
internal fun playbackActivityPendingIntent(context: Context, taskId: Long): PendingIntent =
    PendingIntent.getActivity(
        context,
        PLAYBACK_ACTIVITY_REQUEST_CODE,
        Intent(context, MainActivity::class.java)
            .putExtra(OpenedDownloads.EXTRA_DOWNLOAD_ID, taskId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

private const val PLAYBACK_ACTIVITY_REQUEST_CODE = 4_100

/**
 * Custom [SessionCommand]s and session-extras codecs shared between [PlaybackService] and [PlayerScreen].
 *
 * Only Chaya's own process is allowed to invoke these commands (enforced in [PlaybackService]).
 */
internal object PlaybackCommands {
    const val ACTION_PLAY_TASK = "com.chaya.app.player.PLAY_TASK"
    const val ACTION_STOP_PLAYBACK = "com.chaya.app.player.STOP_PLAYBACK"
    const val ACTION_SET_SLEEP_TIMER = "com.chaya.app.player.SET_SLEEP_TIMER"
    const val ACTION_SET_TIME_CUT = "com.chaya.app.player.SET_TIME_CUT"
    const val ACTION_CLEAR_TIME_CUT = "com.chaya.app.player.CLEAR_TIME_CUT"

    const val EXTRA_TASK_ID = "task_id"
    const val EXTRA_START_AT_MS = "start_at_ms"

    private const val EXTRA_SLEEP_KIND = "sleep_kind"
    private const val EXTRA_SLEEP_AT_MS = "sleep_at_ms"
    private const val EXTRA_SLEEP_MINUTES = "sleep_minutes"
    private const val EXTRA_FAILURE_SENTENCE = "failure_sentence"
    private const val EXTRA_CUT_STARTS = "cut_starts"
    private const val EXTRA_CUT_ENDS = "cut_ends"
    private const val EXTRA_CUT_TARGET_MS = "cut_target_ms"
    private const val EXTRA_CUT_SEEK_TO_START = "cut_seek_to_start"

    private const val SLEEP_KIND_OFF = "off"
    private const val SLEEP_KIND_AT = "at"
    private const val SLEEP_KIND_END_OF_VIDEO = "end_of_video"

    val PLAY_TASK = SessionCommand(ACTION_PLAY_TASK, Bundle.EMPTY)
    val STOP_PLAYBACK = SessionCommand(ACTION_STOP_PLAYBACK, Bundle.EMPTY)
    val SET_SLEEP_TIMER = SessionCommand(ACTION_SET_SLEEP_TIMER, Bundle.EMPTY)
    val SET_TIME_CUT = SessionCommand(ACTION_SET_TIME_CUT, Bundle.EMPTY)
    val CLEAR_TIME_CUT = SessionCommand(ACTION_CLEAR_TIME_CUT, Bundle.EMPTY)

    fun playTaskArgs(taskId: Long, startAtMs: Long?): Bundle = Bundle().apply {
        putLong(EXTRA_TASK_ID, taskId)
        if (startAtMs != null) putLong(EXTRA_START_AT_MS, startAtMs)
    }

    fun timeCutArgs(schedule: TimeCutSchedule, seekToStart: Boolean = false): Bundle = Bundle().apply {
        putTimeCut(schedule)
        putBoolean(EXTRA_CUT_SEEK_TO_START, seekToStart)
    }

    fun timeCutSeekToStart(bundle: Bundle?): Boolean =
        bundle?.getBoolean(EXTRA_CUT_SEEK_TO_START, false) ?: false

    fun timeCutFromBundle(bundle: Bundle?): TimeCutSchedule? {
        if (bundle == null) return null
        val starts = bundle.getLongArray(EXTRA_CUT_STARTS) ?: return null
        val ends = bundle.getLongArray(EXTRA_CUT_ENDS) ?: return null
        if (starts.isEmpty() || starts.size != ends.size) return null
        val windows = buildList(starts.size) {
            for (i in starts.indices) {
                val s = starts[i]
                val e = ends[i]
                if (s >= 0L && e > s) add(CutWindow(s, e))
            }
        }
        if (windows.isEmpty()) return null
        val targetMs = bundle.getLong(EXTRA_CUT_TARGET_MS, windows.sumOf { it.durationMs }).coerceAtLeast(0L)
        return TimeCutSchedule(windows = windows, targetDurationMs = targetMs)
    }

    private fun Bundle.putTimeCut(schedule: TimeCutSchedule) {
        val starts = LongArray(schedule.windows.size) { schedule.windows[it].startMs }
        val ends = LongArray(schedule.windows.size) { schedule.windows[it].endMs }
        putLongArray(EXTRA_CUT_STARTS, starts)
        putLongArray(EXTRA_CUT_ENDS, ends)
        putLong(EXTRA_CUT_TARGET_MS, schedule.targetDurationMs)
    }

    fun sessionExtras(
        timer: SleepTimer,
        failureSentence: String? = null,
        timeCut: TimeCutSchedule? = null,
    ): Bundle =
        sleepTimerBundle(timer).apply {
            if (failureSentence != null) putString(EXTRA_FAILURE_SENTENCE, failureSentence)
            if (timeCut != null) putTimeCut(timeCut)
        }

    fun failureSentenceFromBundle(bundle: Bundle?): String? =
        bundle?.getString(EXTRA_FAILURE_SENTENCE)

    fun sleepTimerBundle(timer: SleepTimer): Bundle = Bundle().apply {
        when (timer) {
            SleepTimer.Off -> putString(EXTRA_SLEEP_KIND, SLEEP_KIND_OFF)
            SleepTimer.EndOfVideo -> putString(EXTRA_SLEEP_KIND, SLEEP_KIND_END_OF_VIDEO)
            is SleepTimer.At -> {
                putString(EXTRA_SLEEP_KIND, SLEEP_KIND_AT)
                putLong(EXTRA_SLEEP_AT_MS, timer.atMs)
                putInt(EXTRA_SLEEP_MINUTES, timer.minutes)
            }
        }
    }

    fun sleepTimerFromBundle(bundle: Bundle?): SleepTimer {
        if (bundle == null) return SleepTimer.Off
        return when (bundle.getString(EXTRA_SLEEP_KIND)) {
            SLEEP_KIND_END_OF_VIDEO -> SleepTimer.EndOfVideo
            SLEEP_KIND_AT -> {
                val atMs = bundle.getLong(EXTRA_SLEEP_AT_MS, -1L)
                val minutes = bundle.getInt(EXTRA_SLEEP_MINUTES, 0)
                if (atMs >= 0L && minutes > 0) SleepTimer.At(atMs, minutes) else SleepTimer.Off
            }
            else -> SleepTimer.Off
        }
    }
}

/**
 * Wraps [context] so [ServiceConnection.onServiceConnected] guards against a null [ComponentName]
 * or [IBinder] (which Robolectric's default `ShadowInstrumentation` dispatches when a UI test mounts
 * [PlayerScreen] without registering a [PlaybackService] binder). On real Android devices both
 * arguments are always non-null and calls pass through unchanged.
 */
internal fun nullSafeBindContext(context: Context): Context = object : ContextWrapper(context) {
    private val wrapped = mutableMapOf<ServiceConnection, ServiceConnection>()

    override fun getApplicationContext(): Context = this

    override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
        val safe = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (name == null || binder == null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        conn.onNullBinding(name)
                    }
                } else {
                    conn.onServiceConnected(name, binder)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                conn.onServiceDisconnected(name)
            }

            override fun onBindingDied(name: ComponentName?) {
                conn.onBindingDied(name)
            }

            override fun onNullBinding(name: ComponentName?) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    conn.onNullBinding(name)
                }
            }
        }
        synchronized(wrapped) { wrapped[conn] = safe }
        return super.bindService(service, safe, flags)
    }

    override fun unbindService(conn: ServiceConnection) {
        val safe = synchronized(wrapped) { wrapped.remove(conn) } ?: conn
        super.unbindService(safe)
    }
}
