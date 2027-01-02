package com.chaya.app.ui.player

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.chaya.app.ChayaApplication
import com.chaya.app.R
import com.chaya.app.diagnostics.ChayaEvent
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground media playback service owning the single [ExoPlayer] and [MediaSession] for Chaya's
 * saved videos.
 *
 * Keeps audio playing when the screen is locked or the user switches apps, surfaces Media3
 * notification and lock-screen controls, handles audio focus and headphones unplugging, persists
 * [PlaybackPositions], and runs [SleepTimer] countdowns reliably with the screen off.
 *
 * Security: only controllers Android trusts with media (SystemUI, Bluetooth, apps with notification access) can
 * connect from outside, and only control transport on what Chaya is already playing; they cannot set/add media
 * items or invoke Chaya's custom commands. Any other app is refused, so it cannot read what is playing.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var player: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private lateinit var sleepTimer: PlaybackSleepTimer
    private lateinit var cutScheduler: CutPlaybackScheduler

    /** The download id currently loaded into [player], or null when idle/stopped. */
    internal var currentTaskId: Long? = null
        private set

    /** True once [player] has reported an error for [currentTaskId]; avoids overwriting good resume positions. */
    private var currentFailed: Boolean = false
    private var currentFailureSentence: String? = null

    /** Monotonic generation incremented on every play/stop request to drop stale async restores/artwork loads. */
    private var loadGeneration: Long = 0L

    private val playerListener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) persistCurrentPosition()
            cutScheduler.onPlayerStateChanged()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                persistCurrentPosition()
                if (sleepTimer.onPlaybackEnded()) {
                    player?.playWhenReady = false
                }
            }
            cutScheduler.onPlayerStateChanged()
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            cutScheduler.onPositionDiscontinuity()
        }

        override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
            cutScheduler.onPlaybackParametersChanged()
        }

        override fun onPlayerError(error: PlaybackException) {
            currentFailed = true
            val format = (error as? ExoPlaybackException)?.rendererFormat
            val track = PlaybackFailure.Track(format?.sampleMimeType, format?.width, format?.height)
            currentFailureSentence = PlaybackFailure.sentence(error.errorCode, track)
            publishSessionExtras()
            (application as? ChayaApplication)?.eventLog?.record(
                ChayaEvent.CaughtException("player", PlaybackFailure.diagnostic(error.errorCodeName, track)),
            )
        }
    }

    internal val sessionCallback: MediaSession.Callback = object : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val defaultResult = super.onConnect(session, controller)
            if (isOwnController(controller)) {
                val sessionCommands = defaultResult.availableSessionCommands
                    .buildUpon()
                    .add(PlaybackCommands.PLAY_TASK)
                    .add(PlaybackCommands.STOP_PLAYBACK)
                    .add(PlaybackCommands.SET_SLEEP_TIMER)
                    .add(PlaybackCommands.SET_TIME_CUT)
                    .add(PlaybackCommands.CLEAR_TIME_CUT)
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .setAvailablePlayerCommands(defaultResult.availablePlayerCommands)
                    .build()
            }
            // The service is exported, so any installed app can ask. One the person gave no media or notification
            // access to is refused: what they watch, and how far they got, is not its business.
            if (!controller.isTrusted && !session.isMediaNotificationController(controller)) {
                return MediaSession.ConnectionResult.reject()
            }
            // Trusted controllers (SystemUI, Bluetooth, a watch app with notification access) may control transport
            // on the active session, but can never hand Chaya new media items or invoke custom commands.
            val playerCommands = defaultResult.availablePlayerCommands
                .buildUpon()
                .remove(Player.COMMAND_SET_MEDIA_ITEM)
                .remove(Player.COMMAND_CHANGE_MEDIA_ITEMS)
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(SessionCommands.EMPTY)
                .setAvailablePlayerCommands(playerCommands)
                .build()
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> =
            Futures.immediateFailedFuture(SecurityException("PlaybackService only plays downloads requested by Chaya"))

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
            Futures.immediateFailedFuture(SecurityException("PlaybackService only plays downloads requested by Chaya"))

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (!isOwnController(controller)) {
                return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
            }
            return when (customCommand.customAction) {
                PlaybackCommands.ACTION_PLAY_TASK -> {
                    val taskId = args.getLong(PlaybackCommands.EXTRA_TASK_ID, -1L)
                    if (taskId < 0L) {
                        Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                    } else {
                        val startAtMs = if (args.containsKey(PlaybackCommands.EXTRA_START_AT_MS)) {
                            args.getLong(PlaybackCommands.EXTRA_START_AT_MS)
                        } else {
                            null
                        }
                        playTask(taskId, startAtMs)
                        Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                }
                PlaybackCommands.ACTION_STOP_PLAYBACK -> {
                    stopPlayback()
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                PlaybackCommands.ACTION_SET_SLEEP_TIMER -> {
                    val timer = PlaybackCommands.sleepTimerFromBundle(args)
                    applySleepTimer(timer)
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                PlaybackCommands.ACTION_SET_TIME_CUT -> {
                    val schedule = PlaybackCommands.timeCutFromBundle(args)
                    if (schedule == null) {
                        Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                    } else {
                        val seekToStart = PlaybackCommands.timeCutSeekToStart(args)
                        applyTimeCut(schedule, seekToStart)
                        Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                }
                PlaybackCommands.ACTION_CLEAR_TIME_CUT -> {
                    clearTimeCut()
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                else -> Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelId(NOTIFICATION_CHANNEL_ID)
                .setChannelName(R.string.playback_notification_channel)
                .build(),
        )
        val sharedScheduler = testScheduler ?: PlaybackSleepTimer.MainHandlerScheduler()
        sleepTimer = PlaybackSleepTimer(
            clock = testClock ?: SystemClock::elapsedRealtime,
            scheduler = sharedScheduler,
            onStateChanged = { publishSessionExtras() },
            onExpired = {
                player?.pause()
                persistCurrentPosition()
            },
        )
        cutScheduler = CutPlaybackScheduler(
            scheduler = sharedScheduler,
            currentPositionMs = { player?.currentPosition?.coerceAtLeast(0L) ?: 0L },
            isPlayingNow = {
                val active = player
                active != null && active.playWhenReady && active.playbackState == Player.STATE_READY
            },
            playbackSpeed = { player?.playbackParameters?.speed ?: 1f },
            onSeekTo = { positionMs -> player?.seekTo(positionMs) },
            onPauseAtEnd = {
                player?.pause()
                persistCurrentPosition()
            },
            onScheduleChanged = { publishSessionExtras() },
        )
        val exoPlayer = (testPlayerFactory?.invoke(this) ?: buildExoPlayer(this)).also { it.addListener(playerListener) }
        player = exoPlayer
        mediaSession = MediaSession.Builder(this, exoPlayer)
            .setCallback(sessionCallback)
            .setSessionExtras(PlaybackCommands.sleepTimerBundle(SleepTimer.Off))
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        persistCurrentPosition()
        val active = player
        val keepPlaying = active != null &&
            active.playWhenReady &&
            active.mediaItemCount > 0 &&
            active.playbackState != Player.STATE_ENDED &&
            active.playbackState != Player.STATE_IDLE
        if (!keepPlaying) {
            stopPlayback()
        }
    }

    override fun onDestroy() {
        loadGeneration++
        persistCurrentPosition()
        sleepTimer.clear()
        cutScheduler.clear()
        mediaSession?.run {
            player.removeListener(playerListener)
            player.release()
            release()
        }
        mediaSession = null
        player = null
        currentTaskId = null
        serviceScope.cancel()
        super.onDestroy()
    }

    /** True only when [controller] belongs to Chaya's own package and UID. */
    internal fun isOwnController(controller: MediaSession.ControllerInfo): Boolean =
        controller.packageName == packageName && controller.uid == Process.myUid()

    internal fun playTask(taskId: Long, startAtMs: Long?) {
        val activePlayer = player ?: return
        val app = application as? ChayaApplication ?: return
        val generation = ++loadGeneration
        serviceScope.launch {
            if (!app.downloadManager.restored.value) {
                app.downloadManager.restored.first { it }
            }
            if (generation != loadGeneration) return@launch
            val task = app.downloadManager.downloads.value.firstOrNull { it.id == taskId } ?: return@launch
            val source = resolvePlaybackSource(app, task) ?: return@launch

            if (currentTaskId != null && currentTaskId != taskId) {
                persistCurrentPosition()
                sleepTimer.clear()
            }
            cutScheduler.clear()
            currentTaskId = taskId
            currentFailed = false
            currentFailureSentence = null
            publishSessionExtras()

            val mediaItem = buildPlaybackMediaItem(task, source, artworkUri = null)
            val resumeAt = (startAtMs ?: app.playbackPositions.watched.value[taskId]?.resumeAtMs)
                ?.takeIf { it > 0L } ?: 0L

            mediaSession?.setSessionActivity(playbackActivityPendingIntent(this@PlaybackService, taskId))

            val cached = source.cached
            if (cached != null) {
                activePlayer.setMediaSource(
                    DefaultMediaSourceFactory(cached.factory).createMediaSource(mediaItem),
                    resumeAt,
                )
            } else {
                activePlayer.setMediaItem(mediaItem, resumeAt)
            }
            activePlayer.prepare()
            activePlayer.playWhenReady = true

            // Resolve local poster frame off the main thread without touching the network.
            val frameFile = withContext(Dispatchers.IO) {
                runCatching { app.libraryFiles.frameFor(task) }.getOrNull()
            }
            if (generation != loadGeneration || currentTaskId != taskId) return@launch
            val frameUri = frameFile?.takeIf { it.isFile }?.toUri() ?: return@launch
            if (activePlayer.mediaItemCount > 0 && activePlayer.currentMediaItem?.mediaId == taskId.toString()) {
                val updated = buildPlaybackMediaItem(task, source, artworkUri = frameUri)
                activePlayer.replaceMediaItem(0, updated)
            }
        }
    }

    internal fun stopPlayback() {
        loadGeneration++
        persistCurrentPosition()
        sleepTimer.clear()
        cutScheduler.clear()
        player?.let { active ->
            active.pause()
            active.stop()
            active.clearMediaItems()
        }
        currentTaskId = null
        currentFailed = false
        currentFailureSentence = null
        publishSessionExtras()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun publishSessionExtras() {
        mediaSession?.setSessionExtras(
            PlaybackCommands.sessionExtras(
                timer = sleepTimer.current,
                failureSentence = currentFailureSentence,
                timeCut = if (::cutScheduler.isInitialized) cutScheduler.current else null,
            ),
        )
    }

    internal fun applyTimeCut(schedule: TimeCutSchedule, seekToStart: Boolean) {
        if (seekToStart) {
            player?.playWhenReady = true
        }
        cutScheduler.set(schedule, seekToStart = seekToStart)
    }

    internal fun clearTimeCut() {
        cutScheduler.clear()
    }

    internal fun applySleepTimer(timer: SleepTimer) {
        if (timer == SleepTimer.EndOfVideo) {
            player?.repeatMode = Player.REPEAT_MODE_OFF
        }
        sleepTimer.set(timer)
    }

    internal fun persistCurrentPosition() {
        val taskId = currentTaskId ?: return
        if (currentFailed) return
        val active = player ?: return
        val app = application as? ChayaApplication ?: return
        val length = active.duration.takeIf { it > 0L } ?: 0L
        val pos = active.currentPosition.coerceAtLeast(0L)
        app.playbackPositions.put(taskId, Watched(pos, length, currentWallClock()))
    }

    internal val activePlayerForTest: ExoPlayer?
        @VisibleForTesting get() = player

    private fun currentWallClock(): Long = testWallClock?.invoke() ?: System.currentTimeMillis()

    companion object {
        const val NOTIFICATION_CHANNEL_ID = "chaya_playback"

        /**
         * Builds the [ExoPlayer] with decoder fallback, media audio attributes + audio focus,
         * becoming-noisy handling (headphones unplugged), and local wake lock for screen-off playback.
         */
        internal fun buildExoPlayer(context: Context): ExoPlayer {
            val audioAttributes = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build()
            return ExoPlayer.Builder(context, DefaultRenderersFactory(context).setEnableDecoderFallback(true))
                .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .build()
        }

        @VisibleForTesting
        internal var testClock: (() -> Long)? = null

        @VisibleForTesting
        internal var testWallClock: (() -> Long)? = null

        @VisibleForTesting
        internal var testScheduler: PlaybackSleepTimer.Scheduler? = null

        @VisibleForTesting
        internal var testPlayerFactory: ((Context) -> ExoPlayer)? = null
    }
}
