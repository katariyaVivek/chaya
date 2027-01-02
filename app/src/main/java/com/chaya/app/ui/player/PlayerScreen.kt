package com.chaya.app.ui.player

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import com.chaya.app.ChayaApplication
import com.chaya.app.R
import com.chaya.app.cut.CutEngine
import com.chaya.app.cut.CutPlan
import com.chaya.app.download.DownloadTask
import com.chaya.app.downloads.displayTitle
import com.chaya.app.library.FileKind
import com.chaya.app.library.FileToOpen
import com.chaya.app.library.kindOf
import com.chaya.app.library.rememberCarefulOpener
import com.chaya.app.speech.Making
import com.chaya.app.speech.SpokenLanguage
import com.chaya.app.speech.TinyAsr
import com.chaya.app.speech.Transcriber
import com.chaya.app.subtitles.Chapter
import com.chaya.app.subtitles.Chapters
import com.chaya.app.subtitles.Clip
import com.chaya.app.subtitles.Clips
import com.chaya.app.subtitles.Finding
import com.chaya.app.subtitles.FoundHighlights
import com.chaya.app.subtitles.NewClip
import com.chaya.app.subtitles.Retime
import com.chaya.app.subtitles.Retiming
import com.chaya.app.subtitles.SavedSubtitles
import com.chaya.app.subtitles.SubtitleEdits
import com.chaya.app.subtitles.SubtitleFixes
import com.chaya.app.subtitles.SubtitleLine
import com.chaya.app.subtitles.SubtitleWord
import com.chaya.app.subtitles.Translating
import com.chaya.app.subtitles.VideoTranslations
import com.chaya.app.subtitles.keepOnlyTranslation
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.components.TouchTargetCircleButton
import com.chaya.app.ui.components.assertiveLiveRegion
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.ChayaTheme
import com.chaya.app.ui.theme.NightContainer
import com.chaya.app.ui.theme.NightGround
import com.chaya.app.ui.theme.NightInk
import com.chaya.app.ui.theme.NightMuted
import com.chaya.app.ui.theme.NightOutlineVariant
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.PlayerBackdrop
import com.chaya.app.ui.theme.StageAmber
import com.chaya.app.ui.theme.isLargeText
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How far −10 and +10 move. */
private const val SKIP_MS = 10_000L

/**
 * Chaya's player (Stage, after the approved phone design): a saved video plays here, its picture with a glow under it,
 * its name and what it is, and a bar of controls floating at the foot: the seek bar, −10, play in ink, +10. It starts
 * where it was left ([Watched]) and keeps where it is left again, for next time and for Home's "Continue".
 *
 * A saved file plays from the file; a stream saved only in Media3's cache plays through the cache the download used.
 * Always dark, whichever theme: the picture is the light.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    taskId: Long,
    onNavigateBack: () -> Unit,
    /** Where to start, in milliseconds (a line found by the Library's search); null starts where it was left. */
    startAtMs: Long? = null,
    /** Opens Settings › AI model, from *Translate* before a model is set up. */
    onOpenAiModel: () -> Unit = {},
) {
    ChayaTheme(darkTheme = true) {
        PlayerScreenContent(
            taskId = taskId,
            onNavigateBack = onNavigateBack,
            startAtMs = startAtMs,
            onOpenAiModel = onOpenAiModel,
        )
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun PlayerScreenContent(
    taskId: Long,
    onNavigateBack: () -> Unit,
    startAtMs: Long?,
    onOpenAiModel: () -> Unit,
) {
    val context = LocalContext.current
    val app = context.applicationContext as ChayaApplication
    val task = remember { app.downloadManager.downloads.value.firstOrNull { it.id == taskId } }
    val positions = app.playbackPositions
    val source = remember { task?.let { resolvePlaybackSource(app, it) } }

    if (task == null || source == null) {
        LaunchedEffect(Unit) { onNavigateBack() }
        return
    }

    var controller by remember { mutableStateOf<MediaController?>(null) }
    var status by remember { mutableStateOf(PlayerStatus.PLAYING) }
    // Why it would not play, once it failed
    var failure by remember { mutableStateOf<String?>(null) }
    val atMsState = remember { mutableLongStateOf(0L) }
    val atMsProvider = remember { { atMsState.longValue } }
    var lengthMs by remember { mutableLongStateOf(0L) }
    val seekingState = remember { mutableStateOf<Float?>(null) }
    // The site's subtitles kept with the video, read from their file off the main thread; null without any. Putting
    // them right replaces them
    var subtitles by remember { mutableStateOf<SavedSubtitles?>(null) }
    var subtitleWords by remember { mutableStateOf<List<SubtitleWord>>(emptyList()) }
    LaunchedEffect(taskId) {
        val (loaded, loadedWords) = withContext(Dispatchers.IO) {
            app.subtitles.load(taskId) to app.subtitles.loadWords(taskId)
        }
        subtitles = loaded
        subtitleWords = loadedWords
    }
    // Its translations, a version for each language and model, read again as a translation goes on
    val translating by app.translations.states.collectAsState()
    val translationState = translating[taskId] ?: Translating.Idle
    var translations by remember { mutableStateOf(VideoTranslations()) }
    LaunchedEffect(taskId, translationState) {
        translations = withContext(Dispatchers.IO) { app.translationStore.load(taskId) }
    }
    var showTranslate by rememberSaveable { mutableStateOf(false) }
    // Deleting the subtitles is asked first: their translations and highlights go with them
    var askDeleteSubtitles by remember { mutableStateOf(false) }
    // Making a translation the subtitles is asked first too: the original goes for good
    var askKeepOnly by remember { mutableStateOf<com.chaya.app.subtitles.Translation?>(null) }
    // The moments worth watching, found by the person's model, read again when a search ends
    val findingAll by app.highlights.states.collectAsState()
    val finding = findingAll[taskId] ?: Finding.Idle
    var found by remember { mutableStateOf<FoundHighlights?>(null) }
    LaunchedEffect(taskId, finding) {
        found = withContext(Dispatchers.IO) { app.highlightStore.load(taskId) }
    }
    var showHighlights by rememberSaveable { mutableStateOf(false) }
    // A video saved without subtitles can have them made on the phone; when that ends, they are read again
    val makingAll by app.speech.states.collectAsState()
    val making = makingAll[taskId] ?: Making.Idle
    // How far an earlier making got, offered to carry on from; read again whenever making changes
    var partial by remember { mutableStateOf<com.chaya.app.speech.Partial?>(null) }
    var partialRead by remember { mutableIntStateOf(0) }
    LaunchedEffect(making, partialRead) {
        partial = if (making.isWorking) null else withContext(Dispatchers.IO) { app.speech.partial(taskId) }
    }
    // The services a key is saved for under AI model, looked at again each time the player comes back to the front,
    // so a key saved meanwhile is offered at once
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    // and the person's own service once it has an address and a model
    var clouds by remember { mutableStateOf(emptyList<com.chaya.app.speech.CloudSpeech>()) }
    var ownSpeech by remember { mutableStateOf(com.chaya.app.speech.OwnSpeech()) }
    LaunchedEffect(lifecycleState) {
        if (lifecycleState == Lifecycle.State.RESUMED) {
            val (own, offered) = withContext(Dispatchers.IO) {
                val own = app.aiKeys.ownSpeech
                own to com.chaya.app.speech.CloudSpeech.entries.filter {
                    if (it == com.chaya.app.speech.CloudSpeech.OWN) own.ready else app.aiKeys.hasKey(it.service)
                }
            }
            ownSpeech = own
            clouds = offered
        }
    }
    LaunchedEffect(making) {
        if (making == Making.Idle && subtitles == null) {
            val (loaded, loadedWords) = withContext(Dispatchers.IO) {
                app.subtitles.load(taskId) to app.subtitles.loadWords(taskId)
            }
            subtitles = loaded
            subtitleWords = loadedWords
        }
    }
    // Its clips; lines being chosen in the transcript (from where the long press was, to the line tapped last); the
    // clip open on its timeline; and the clip playing, which stops at its end
    var clips by remember { mutableStateOf(emptyList<Clip>()) }
    LaunchedEffect(taskId) { clips = withContext(Dispatchers.IO) { app.clipStore.load(taskId) } }
    var choosingFrom by remember { mutableStateOf<Int?>(null) }
    var choosingTo by remember { mutableStateOf<Int?>(null) }
    var showClips by rememberSaveable { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Clip?>(null) }
    var playingClip by remember { mutableStateOf<Clip?>(null) }
    // A clip being saved as a video or SRT, and the work doing it (Stop cancels it)
    var exporting by remember { mutableStateOf<Exporting>(Exporting.Idle) }
    var exportJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // The line being put right, by its index; where a line was last said to be "now" (for a stretch); and what the last
    // change did
    var fixing by remember { mutableStateOf<Int?>(null) }
    var synced by remember { mutableStateOf<Long?>(null) }
    var fixed by remember { mutableStateOf<Fixed?>(null) }
    val scope = rememberCoroutineScope()
    // Its chapters, as the site named them; none for most videos
    val chapters by produceState(emptyList<Chapter>(), taskId) {
        value = withContext(Dispatchers.IO) { app.subtitles.loadChapters(taskId) }
    }
    var showChapters by rememberSaveable { mutableStateOf(false) }
    var showSubtitles by rememberSaveable { mutableStateOf(true) }
    // The video has drawn a frame: until then its poster stands in its place
    var started by remember { mutableStateOf(false) }
    // Whether the video is taller than wide (a Short, a Reel), which full screen keeps upright; known once it plays
    var videoTall by remember(taskId) { mutableStateOf(false) }
    var videoWidth by remember(taskId) { mutableIntStateOf(0) }
    var videoHeight by remember(taskId) { mutableIntStateOf(0) }
    var videoPixelRatio by remember(taskId) { mutableFloatStateOf(1f) }
    var hasVideoTrack by remember(taskId) { mutableStateOf(false) }
    var videoBounds by remember(taskId) { mutableStateOf<Rect?>(null) }
    val isAudioOnlyTask = remember(task) { kindOf(task) == FileKind.AUDIO }
    val pipHost = LocalPlayerPipHost.current
    val inPictureInPicture by pipHost.inPictureInPictureMode.collectAsState()
    // Full screen for a tall video: the picture fills the upright screen (PlayerLayout.TALL)
    var tallFullScreen by rememberSaveable { mutableStateOf(false) }
    // The settings: speed, Loop video, the sleep timer, and Lock screen
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var activeCut by remember(taskId) { mutableStateOf<CutPlan?>(null) }
    // The cut the service was already playing when this screen opened, shown once the subtitles are read
    var runningCut by remember(taskId) { mutableStateOf<TimeCutSchedule?>(null) }
    var showCutSheet by rememberSaveable(taskId) { mutableStateOf(false) }
    var dialTargetMs by remember(taskId) { mutableLongStateOf(0L) }
    var previewCut by remember(taskId) { mutableStateOf<CutPlan?>(null) }
    var speed by rememberSaveable { mutableFloatStateOf(1f) }
    var loop by rememberSaveable { mutableStateOf(false) }
    var sleep by remember { mutableStateOf<SleepTimer>(SleepTimer.Off) }
    var locked by remember { mutableStateOf(false) }
    var lockHint by remember { mutableStateOf(false) }
    // The picture held down plays at 2×; a run of double taps on one side, as it shows
    var holding by remember { mutableStateOf(false) }
    var streak by remember { mutableStateOf<SeekStreak?>(null) }
    val hasSubtitles by rememberUpdatedState(subtitles != null)
    val activePlayingClip by rememberUpdatedState(playingClip)

    fun keepWhere() {
        // A file that would not play keeps where it was left before
        if (status == PlayerStatus.FAILED) return
        val active = controller ?: return
        val length = active.duration.takeIf { it > 0 } ?: lengthMs
        positions.put(taskId, Watched(active.currentPosition, length, System.currentTimeMillis()))
    }

    fun syncVideoInfo(player: Player) {
        val size = player.videoSize
        if (size.width > 0 && size.height > 0) {
            videoWidth = size.width
            videoHeight = size.height
            videoPixelRatio = size.pixelWidthHeightRatio
            videoTall = isTallVideo(size.width, size.height, 0, size.pixelWidthHeightRatio)
            hasVideoTrack = true
        }
        if (player.currentTracks.containsType(C.TRACK_TYPE_VIDEO)) {
            hasVideoTrack = true
        }
    }

    // Connect to PlaybackService through MediaController so audio keeps playing in the background and
    // lock-screen / notification controls stay live when the screen locks or the user switches apps.
    DisposableEffect(context, taskId) {
        var disposed = false
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val controllerListener = object : MediaController.Listener {
            override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
                sleep = PlaybackCommands.sleepTimerFromBundle(extras)
                PlaybackCommands.failureSentenceFromBundle(extras)?.let { failure = it }
                if (PlaybackCommands.timeCutFromBundle(extras) == null) {
                    runningCut = null
                    if (!showCutSheet) activeCut = null
                }
            }
        }
        val future = MediaController.Builder(nullSafeBindContext(context), token)
            .setListener(controllerListener)
            .buildAsync()
        future.addListener(
            {
                if (disposed) return@addListener
                val connected = runCatching { future.get() }.getOrNull() ?: return@addListener
                controller = connected
                sleep = PlaybackCommands.sleepTimerFromBundle(connected.sessionExtras)
                val reused = bindControllerToTask(connected, taskId, startAtMs)
                if (reused) {
                    runningCut = PlaybackCommands.timeCutFromBundle(connected.sessionExtras)
                    syncVideoInfo(connected)
                    speed = connected.playbackParameters.speed
                    loop = connected.repeatMode == Player.REPEAT_MODE_ONE
                    atMsState.longValue = connected.currentPosition.coerceAtLeast(0L)
                    lengthMs = connected.duration.takeIf { it > 0 } ?: lengthMs
                    val going = connected.isPlaying || (connected.playWhenReady && connected.playbackState == Player.STATE_BUFFERING)
                    status = if (going) PlayerStatus.PLAYING else PlayerStatus.PAUSED
                }
            },
            ContextCompat.getMainExecutor(context),
        )
        onDispose {
            disposed = true
            controller = null
            MediaController.releaseFuture(future)
        }
    }

    DisposableEffect(controller) {
        val active = controller ?: return@DisposableEffect onDispose {}
        syncVideoInfo(active)
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                status = PlayerStatus.FAILED
                failure = PlaybackCommands.failureSentenceFromBundle(active.sessionExtras)
                    ?: PlaybackFailure.sentence(error.errorCode, PlaybackFailure.Track(null, null, null))
            }

            override fun onRenderedFirstFrame() {
                started = true
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoWidth = videoSize.width
                    videoHeight = videoSize.height
                    videoPixelRatio = videoSize.pixelWidthHeightRatio
                    videoTall = isTallVideo(videoSize.width, videoSize.height, 0, videoSize.pixelWidthHeightRatio)
                    hasVideoTrack = true
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                hasVideoTrack = tracks.containsType(C.TRACK_TYPE_VIDEO) || (videoWidth > 0 && videoHeight > 0)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (status != PlayerStatus.FAILED) {
                    val going = isPlaying || (active.playWhenReady && active.playbackState == Player.STATE_BUFFERING)
                    status = if (going) PlayerStatus.PLAYING else PlayerStatus.PAUSED
                }
            }
        }
        active.addListener(listener)
        onDispose { active.removeListener(listener) }
    }

    // The bar follows the video: read four times a second, ten while subtitles show, so a line comes on time
    LaunchedEffect(controller) {
        val active = controller ?: return@LaunchedEffect
        while (true) {
            val pos = active.currentPosition
            atMsState.longValue = pos
            lengthMs = active.duration.takeIf { it > 0 } ?: lengthMs
            if (shouldAutoPauseClip(activePlayingClip, pos)) {
                active.pause()
                playingClip = null
            }
            if (status != PlayerStatus.FAILED) {
                val going = active.isPlaying || (active.playWhenReady && active.playbackState == Player.STATE_BUFFERING)
                status = if (going) PlayerStatus.PLAYING else PlayerStatus.PAUSED
            }
            delay(if (hasSubtitles) 100 else 250)
        }
    }
    val currentLineState = remember(subtitles) {
        derivedStateOf { subtitles?.lineAt(atMsState.longValue) }
    }
    val currentLineProvider = remember(currentLineState) { { currentLineState.value } }
    // The version shown, when it still fits the lines (a line taken out since changes their count): the transcript
    // always has it under the original, which is what is put right there; on the video and in a clip it goes under
    // the original or in its place
    val translated = remember(subtitles, translations) {
        subtitles?.let { translations.shown(it.lines.size) }?.lines
    }
    val captions = remember(subtitles, translations) { subtitles?.let { translations.captions(it.lines) } }
    val onVideo = remember(subtitles, captions) {
        val said = subtitles
        if (said == null || captions == null || captions.lines === said.lines) said else SavedSubtitles(said.language, captions.lines)
    }

    // Upright, across, tall, or picture-in-picture, from the screen's shape, whether a tall video was put full screen,
    // and whether MainActivity is in PiP; the full-screen button turns the phone for a wide video and keeps it upright
    // for a tall one, and leaving the player lets it turn as it likes again
    val layout = PlayerLayout.of(
        landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE,
        tallFullScreen = tallFullScreen,
        inPictureInPicture = inPictureInPicture,
    )
    val activity = remember(context) { context.findActivity() }
    DisposableEffect(activity) {
        onDispose { activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }
    // Across, the picture has the whole screen: the status and navigation bars come back with a swipe
    DisposableEffect(activity, layout) {
        val window = activity?.window
        val bars = window?.let { WindowInsetsControllerCompat(it, it.decorView) }
        if (layout.fullScreen) {
            bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars?.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose { bars?.show(WindowInsetsCompat.Type.systemBars()) }
    }

    // Across, the controls step aside while the video plays untouched, and a tap on the picture brings them back
    var controlsShown by remember { mutableStateOf(true) }
    var touched by remember { mutableLongStateOf(0L) }
    LaunchedEffect(layout, controlsShown, status, touched) {
        if (layout.controlsStepAside && controlsShown && status == PlayerStatus.PLAYING) {
            delay(PlayerLayout.CONTROLS_STAY_MS)
            controlsShown = false
        }
    }
    LaunchedEffect(layout) { controlsShown = true }

    val toggleSubtitles: () -> Unit = {
        if (subtitles != null) {
            showSubtitles = !showSubtitles
        } else {
            Toast.makeText(context, "No subtitles were saved with this video", Toast.LENGTH_SHORT).show()
        }
    }
    fun turnTo(turn: PlayerTurn) {
        tallFullScreen = turn.tall
        activity?.requestedOrientation = turn.orientation
    }
    val turn: () -> Unit = { turnTo(layout.turn(videoTall)) }
    // Explicitly closing the player (Back or Close) stops PlaybackService so sound never keeps playing
    // with no in-app way to stop it; pressing Home or locking the screen keeps background audio going.
    val leavePlayer: () -> Unit = {
        controller?.let { active ->
            keepWhere()
            active.sendCustomCommand(PlaybackCommands.STOP_PLAYBACK, Bundle.EMPTY)
        }
        onNavigateBack()
    }
    BackHandler(enabled = !layout.fullScreen && !locked) { leavePlayer() }
    // Back in full screen leaves full screen, upright at once, as YouTube's does; it used to close the player, which
    // left the phone turned for a moment after
    BackHandler(enabled = layout.fullScreen && !locked) { turnTo(PlayerTurn.EXIT) }
    // Locked, Back unlocks rather than going anywhere
    BackHandler(enabled = locked) { locked = false }

    // The speed chosen, or 2× while the picture is held; Loop video, unless the sleep timer stops at its end
    LaunchedEffect(controller, speed, holding) { controller?.setPlaybackSpeed(if (holding) HOLD_SPEED else speed) }
    LaunchedEffect(controller, loop, sleep) {
        controller?.repeatMode = if (loop && sleep != SleepTimer.EndOfVideo) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }
    // The unlock button shows for a moment after a touch; a double-tap streak shows until it stops growing
    LaunchedEffect(lockHint) {
        if (lockHint) {
            delay(PlayerLayout.CONTROLS_STAY_MS)
            lockHint = false
        }
    }
    LaunchedEffect(streak) {
        if (streak != null) {
            delay(SeekStreak.STREAK_MS)
            streak = null
        }
    }
    val currentLengthMs by rememberUpdatedState(lengthMs)
    val currentToggleSubtitles by rememberUpdatedState(toggleSubtitles)
    val currentTurn by rememberUpdatedState(turn)
    val controls = remember(controller) {
        ControlActions(
            onSeeking = { seekingState.value = it; touched = System.currentTimeMillis() },
            onSeekDone = {
                seekingState.value?.let { controller?.seekTo((it * currentLengthMs).toLong()) }
                seekingState.value = null
            },
            onSeekCancel = { seekingState.value = null },
            onBack = {
                controller?.let { active ->
                    active.seekTo((active.currentPosition - SKIP_MS).coerceAtLeast(0))
                }
                touched = System.currentTimeMillis()
            },
            onForward = {
                controller?.let { active ->
                    active.seekTo((active.currentPosition + SKIP_MS).coerceAtMost(currentLengthMs.takeIf { it > 0 } ?: Long.MAX_VALUE))
                }
                touched = System.currentTimeMillis()
            },
            onPlayPause = {
                controller?.let { active ->
                    if (active.isPlaying) {
                        active.pause()
                        keepWhere()
                    } else {
                        if (active.playbackState == Player.STATE_ENDED) active.seekTo(0)
                        active.play()
                    }
                }
                touched = System.currentTimeMillis()
            },
            onSubtitles = { currentToggleSubtitles() },
            onTurn = { currentTurn() },
        )
    }
    val shownAtProvider: () -> Long = remember(lengthMs) {
        { seekingState.value?.let { (it * lengthMs).toLong() } ?: atMsState.longValue }
    }
    val playing = status == PlayerStatus.PLAYING
    val hasVideo = !isAudioOnlyTask && hasVideoTrack
    val pipAspectRatio = remember(videoWidth, videoHeight, videoPixelRatio) {
        PipAspectRatio.of(videoWidth, videoHeight, videoPixelRatio)
    }
    val pipConfig = remember(playing, hasVideo, status, pipHost.isSupported, pipAspectRatio, videoBounds) {
        PipConfig(
            autoEnterEligible = canAutoEnterPip(
                onPlayerScreen = true,
                isPlaying = playing,
                hasVideo = hasVideo,
                isFailed = status == PlayerStatus.FAILED,
                deviceSupportsPip = pipHost.isSupported,
            ),
            canEnterManually = canEnterPipManually(
                onPlayerScreen = true,
                hasVideo = hasVideo,
                isFailed = status == PlayerStatus.FAILED,
                deviceSupportsPip = pipHost.isSupported,
            ),
            aspectRatio = pipAspectRatio,
            sourceRectHint = videoBounds,
        )
    }
    LaunchedEffect(pipHost, pipConfig) {
        pipHost.updateConfig(pipConfig)
    }
    DisposableEffect(pipHost) {
        val unregisterDismiss = pipHost.setOnDismissed {
            controller?.let { active ->
                active.pause()
                keepWhere()
            }
        }
        onDispose {
            unregisterDismiss()
            pipHost.updateConfig(PipConfig.Disabled)
        }
    }

    /** Changes the subtitles by [change], shows them as they are now, and says [said] with Undo. */
    fun changeSubtitles(said: String, change: SubtitleEdits.Change, after: () -> Unit = {}) {
        val language = subtitles?.language ?: return
        scope.launch {
            val lines = withContext(Dispatchers.IO) { app.subtitleEdits.change(taskId, change) }
            fixed = if (lines == null) {
                Fixed("Chaya couldn't change the subtitles.", canUndo = false)
            } else {
                subtitles = SavedSubtitles(language, lines)
                after()
                Fixed(said, canUndo = app.subtitleEdits.undoable(taskId) > 0)
            }
        }
    }

    /** Shifts or stretches the subtitles and their word timestamps by [retime], and says [said] with Undo. */
    fun retimeSubtitles(said: String, retime: Retime, after: () -> Unit = {}) {
        val language = subtitles?.language ?: return
        scope.launch {
            val (lines, refreshedWords) = withContext(Dispatchers.IO) {
                val updated = app.subtitleEdits.retime(taskId, retime)
                updated to if (updated != null) app.subtitles.loadWords(taskId) else subtitleWords
            }
            fixed = if (lines == null) {
                Fixed("Chaya couldn't change the subtitles.", canUndo = false)
            } else {
                subtitles = SavedSubtitles(language, lines)
                subtitleWords = refreshedWords
                after()
                Fixed(said, canUndo = app.subtitleEdits.undoable(taskId) > 0)
            }
        }
    }

    fun undoChange() {
        val language = subtitles?.language ?: return
        scope.launch {
            val (lines, refreshedWords) = withContext(Dispatchers.IO) {
                val undone = app.subtitleEdits.undo(taskId)
                undone to if (undone != null) app.subtitles.loadWords(taskId) else subtitleWords
            }
            if (lines != null) {
                subtitles = SavedSubtitles(language, lines)
                subtitleWords = refreshedWords
                synced = null
            }
            fixed = Fixed(if (lines == null) "Nothing to undo." else "Undone.", canUndo = app.subtitleEdits.undoable(taskId) > 0)
        }
    }

    // What a change did shows for a while, then goes
    LaunchedEffect(fixed) {
        if (fixed != null) {
            delay(FIXED_SHOWS_MS)
            fixed = null
        }
    }
    // The chapter the seek bar is at, while it is dragged too, so the person sees where they will land
    val currentChapterState = remember(chapters, lengthMs) {
        derivedStateOf { Chapters.at(chapters, shownAtProvider()) }
    }
    val currentChapterProvider = remember(currentChapterState) { { currentChapterState.value } }
    val marks = remember(chapters, lengthMs) { chapterMarks(chapters, lengthMs) }
    val spans = remember(found, lengthMs) { highlightSpans(found?.items.orEmpty(), lengthMs) }
    val chosen = subtitles?.let { said -> choosingFrom?.let { from -> Clips.chosen(said.lines.size, from, choosingTo ?: from) } }
    val duration = lengthMs.takeIf { it > 0 }
    val effectiveCutDurationMs = lengthMs.takeIf { it > 0L } ?: subtitles?.lines?.lastOrNull()?.end ?: 0L
    // Nothing is offered for a video with too little speech to leave any of it out
    val spokenMs = remember(subtitles, chapters) { subtitles?.let { CutEngine.spokenMs(it.lines, chapters) } ?: 0L }
    val longestCut = longestCutMs(spokenMs)
    val offersCut = longestCut != null || activeCut != null
    val displayedCut = if (showCutSheet) previewCut else activeCut

    LaunchedEffect(runningCut, subtitles, chapters, effectiveCutDurationMs) {
        val running = runningCut ?: return@LaunchedEffect
        val lines = subtitles?.lines ?: return@LaunchedEffect
        activeCut = running.toCutPlan(lines, chapters, effectiveCutDurationMs)
    }

    fun openCutSheet() {
        val lines = subtitles?.lines ?: return
        val totalMs = effectiveCutDurationMs
        val longestMs = longestCut ?: CutEngine.MIN_TARGET_MS
        if (totalMs <= 0L) return
        val initialTarget = activeCut?.targetDurationMs?.coerceIn(CutEngine.MIN_TARGET_MS, longestMs)
            ?: defaultCutTargetMs(spokenMs, longestMs)
        dialTargetMs = initialTarget
        previewCut = activeCut?.takeIf { it.targetDurationMs == initialTarget }
            ?: CutEngine.build(lines = lines, chapters = chapters, videoDurationMs = totalMs, targetDurationMs = initialTarget)
        showCutSheet = true
        touched = System.currentTimeMillis()
    }

    fun restoreCutAt(positionMs: Long) {
        val current = activeCut ?: return
        val updated = current.restoreAtPosition(positionMs)
        if (updated == current) return
        runningCut = null
        activeCut = updated
        controller?.sendCustomCommand(
            PlaybackCommands.SET_TIME_CUT,
            PlaybackCommands.timeCutArgs(updated.toTimeCutSchedule(), seekToStart = false),
        )
        touched = System.currentTimeMillis()
    }

    /** Keeps [wanted] as clips and opens the first on its timeline. */
    fun makeClips(wanted: List<NewClip>) {
        val (kept, ids) = Clips.add(clips, wanted, duration)
        clips = kept
        scope.launch(Dispatchers.IO) { app.clipStore.keep(taskId, kept) }
        editing = ids.firstOrNull()?.let { id -> kept.firstOrNull { it.id == id } }
        if (ids.firstOrNull() == null) Toast.makeText(context, "Chaya couldn't make that clip.", Toast.LENGTH_SHORT).show()
    }

    // Every highlight left made a clip (one already a clip stays that one), and the clips listed to choose from
    fun makeClipsOfAll(wanted: List<NewClip>) {
        val (kept, ids) = Clips.add(clips, wanted, duration)
        clips = kept
        scope.launch(Dispatchers.IO) { app.clipStore.keep(taskId, kept) }
        val missed = ids.count { it == null }
        if (missed > 0) {
            val made = ids.size - missed
            Toast.makeText(context, "$made of ${ids.size} made; a video keeps at most ${Clips.MOST} clips.", Toast.LENGTH_SHORT).show()
        }
        if (kept.isNotEmpty()) showClips = true
    }

    fun keepClips(changed: List<Clip>?) {
        val kept = changed ?: return
        clips = kept
        scope.launch(Dispatchers.IO) { app.clipStore.keep(taskId, kept) }
    }

    @Composable
    fun Picture(modifier: Modifier, subtitlesLift: androidx.compose.ui.unit.Dp) {
        Box(
            modifier = modifier
                .background(PlayerBackdrop)
                .onGloballyPositioned { coords ->
                    if (layout != PlayerLayout.PIP) {
                        val bounds = coords.boundsInWindow()
                        val rect = Rect(
                            bounds.left.roundToInt(),
                            bounds.top.roundToInt(),
                            bounds.right.roundToInt(),
                            bounds.bottom.roundToInt(),
                        )
                        if (!rect.isEmpty && rect != videoBounds) {
                            videoBounds = rect
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                // A TextureView inside (the layout says so), so the picture keeps the frame's rounded corners
                // and fades with the screen, which a SurfaceView does not
                factory = { ctx ->
                    (LayoutInflater.from(ctx).inflate(R.layout.stage_player_view, FrameLayout(ctx), false) as PlayerView).apply {
                        this.player = controller
                    }
                },
                update = { view ->
                    if (view.player !== controller) view.player = controller
                },
                // Turned, the picture is drawn by a new view: the old one lets the player go
                onRelease = { view -> view.player = null },
                modifier = Modifier.fillMaxSize(),
            )
            if (layout == PlayerLayout.UPRIGHT && status != PlayerStatus.FAILED) {
                PlayerPoster(task, app.libraryFiles, started, Modifier.matchParentSize())
            }
            // Over the picture: a tap shows or hides the controls in full screen; a double tap on the left goes back
            // 10 seconds and on the right forward, adding up while the taps go on; held, the video plays at 2×
            VideoGestureOverlay(
                layout = layout,
                controlsShown = controlsShown,
                onTap = {
                    if (layout.fullScreen) controlsShown = !controlsShown
                    touched = System.currentTimeMillis()
                },
                onDoubleTap = { side ->
                    val next = SeekStreak.next(streak, side, SystemClock.elapsedRealtime())
                    streak = next
                    val end = lengthMs.takeIf { it > 0 } ?: Long.MAX_VALUE
                    controller?.let { active ->
                        active.seekTo((active.currentPosition + next.stepMs).coerceIn(0, end))
                    }
                    touched = System.currentTimeMillis()
                },
                onSkipBack = controls.onBack,
                onSkipForward = controls.onForward,
                onHoldChange = { held -> holding = if (held) controller?.isPlaying == true else false },
            )
            streak?.let { shown ->
                SeekStreakBubble(
                    shown,
                    modifier = Modifier.align(if (shown.side == SeekSide.BACK) Alignment.CenterStart else Alignment.CenterEnd),
                )
            }
            if (holding) HoldPill(modifier = Modifier.align(Alignment.TopCenter).padding(top = if (layout.fullScreen) 72.dp else 12.dp))
            LiveSubtitleOverlay(
                subtitles = onVideo,
                translated = captions?.under,
                currentLineProvider = currentLineProvider,
                showSubtitles = showSubtitles,
                failed = status == PlayerStatus.FAILED,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = subtitlesLift),
            )
            if (status == PlayerStatus.FAILED) {
                val openCarefully = rememberCarefulOpener()
                PlayerFailureOverlay(
                    failure = failure,
                    onOpenElsewhere = { openCarefully(FileToOpen(task)) { openElsewhere(app, task) } },
                )
            }
        }
    }

    when (layout) {
        PlayerLayout.PIP -> Box(
            modifier = Modifier
                .fillMaxSize()
                .background(PlayerBackdrop)
                .semantics { contentDescription = "Picture-in-picture video" },
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                factory = { ctx ->
                    (LayoutInflater.from(ctx).inflate(R.layout.stage_player_view, FrameLayout(ctx), false) as PlayerView).apply {
                        this.player = controller
                    }
                },
                update = { view ->
                    if (view.player !== controller) view.player = controller
                },
                onRelease = { view -> view.player = null },
                modifier = Modifier.fillMaxSize(),
            )
        }

        PlayerLayout.ACROSS, PlayerLayout.TALL -> Box(modifier = Modifier.fillMaxSize().background(PlayerBackdrop)) {
            Picture(
                modifier = Modifier.fillMaxSize(),
                // Above the slim bar while it shows
                subtitlesLift = if (controlsShown) (if (layout == PlayerLayout.TALL) 120.dp else 72.dp) else 8.dp,
            )
            AnimatedVisibility(
                visible = controlsShown && !locked,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    FullScreenTopBar(
                        title = displayTitle(task),
                        chapterTitle = { currentChapterProvider()?.let { chapters.getOrNull(it) }?.title },
                        canShare = task.filePath != null || task.exportedUri != null,
                        onClose = leavePlayer,
                        onChapters = { showChapters = true },
                        onShare = { share(app, task) },
                        onSettings = { showSettings = true },
                        offersCut = offersCut,
                        hasActiveCut = activeCut != null,
                        onCut = ::openCutSheet,
                    )
                    SlimControls(
                        // Upright the row is narrow: the seek bar gets a row of its own
                        stacked = layout == PlayerLayout.TALL,
                        atMsProvider = shownAtProvider,
                        lengthMs = lengthMs,
                        marks = marks,
                        spans = spans,
                        playing = playing,
                        subtitles = if (subtitles == null) null else showSubtitles,
                        actions = controls,
                        cutPlan = displayedCut,
                        onRestoreCutAt = if (!showCutSheet && activeCut != null) ::restoreCutAt else null,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }

        PlayerLayout.UPRIGHT -> Box(modifier = Modifier.fillMaxSize().background(NightGround)) {
            Column(
                modifier = Modifier.fillMaxSize().statusBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                UprightTopBar(
                    hasSubtitles = subtitles != null,
                    subtitlesShown = showSubtitles,
                    canShare = task.filePath != null || task.exportedUri != null,
                    onClose = leavePlayer,
                    onHighlights = { showHighlights = true },
                    onTranslate = { showTranslate = true },
                    onSubtitles = toggleSubtitles,
                    onShare = { share(app, task) },
                    onSettings = { showSettings = true },
                    onTurn = turn,
                )

                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = PageMargin),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    // The picture, the light of the screen
                    Picture(
                        modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(18.dp)),
                        subtitlesLift = 0.dp,
                    )

                Column(modifier = Modifier.padding(horizontal = 4.dp)) {
                    Text(
                        text = displayTitle(task),
                        color = NightInk,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = playbackFactsOf(task),
                        color = NightMuted,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                    if (chapters.isNotEmpty() || clips.isNotEmpty() || offersCut) {
                        @OptIn(ExperimentalLayoutApi::class)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(top = 12.dp),
                        ) {
                            if (chapters.isNotEmpty()) {
                                LiveChapterButton(
                                    chapters = chapters,
                                    currentChapterProvider = currentChapterProvider,
                                    onClick = { showChapters = true },
                                )
                            }
                            if (clips.isNotEmpty()) ClipsButton(count = clips.size, onClick = { showClips = true })
                            if (offersCut) CutButton(activePlan = activeCut, onClick = ::openCutSheet)
                        }
                    }
                }
                val said = subtitles
                if (said != null) {
                    LiveTranscript(
                        lines = said.lines,
                        language = said.language,
                        translated = translated,
                        onDelete = { askDeleteSubtitles = true },
                        chosen = chosen,
                        onChoose = { index ->
                            if (choosingFrom == null) choosingFrom = index
                            choosingTo = index
                        },
                        currentLineProvider = currentLineProvider,
                        onSeek = { controller?.seekTo(it) },
                        onFix = { index ->
                            // Held still while it is put right, so "said now" is where the person stopped it
                            controller?.pause()
                            fixing = index
                        },
                        // Clear of the controls floating at the foot
                        bottomPadding = if (isLargeText()) 200.dp else 150.dp,
                        modifier = Modifier.weight(1f),
                    )
                } else if (source.cached == null && (Transcriber.available || TinyAsr.available)) {
                    // TinyASR, in the language last chosen for it, or the phone's own until one is
                    val spoken = remember { SpokenLanguage.from(context) }
                    var tinyAsr by remember { mutableStateOf(if (TinyAsr.available) TinyAsr.engineFor(spoken.first()) else null) }
                    UprightMakeSubtitlesContainer(Modifier.weight(1f)) {
                        MakeSubtitlesCard(
                            state = making,
                            fetched = app.speechModels::isFetched,
                            onMake = { engine -> app.speech.start(taskId, engine, lengthMs) },
                            // The services a key is saved for under AI model
                            clouds = clouds,
                            onSetUp = onOpenAiModel,
                            own = ownSpeech,
                            partial = partial,
                            onStartOver = {
                                scope.launch {
                                    withContext(Dispatchers.IO) { app.speech.startOver(taskId) }
                                    partialRead++
                                }
                            },
                            tinyAsr = tinyAsr,
                            onLanguage = { language ->
                                spoken.choose(language)
                                tinyAsr = TinyAsr.engineFor(language)
                            },
                            models = if (Transcriber.available) com.chaya.app.speech.SpeechModel.withoutLanguage else emptyList(),
                            onStop = { app.speech.stop(taskId) },
                        )
                    }
                } else {
                    Spacer(Modifier.weight(1f))
                }
                }
            }

            Column(modifier = Modifier.align(Alignment.BottomCenter)) {
                val lines = subtitles?.lines
                if (chosen != null && lines != null) {
                    ChosenBar(
                        count = chosen.last - chosen.first + 1,
                        start = lines[chosen.first].start,
                        end = lines[chosen.last].end,
                        onClip = {
                            makeClips(listOf(NewClip(Clips.nameFrom(lines[chosen.first].text), lines[chosen.first].start, lines[chosen.last].end)))
                            choosingFrom = null
                        },
                        onFix = if (chosen.first == chosen.last) {
                            {
                                controller?.pause()
                                fixing = chosen.first
                                choosingFrom = null
                            }
                        } else null,
                        onCancel = { choosingFrom = null },
                    )
                }
                fixed?.let { shown ->
                    FixedBar(said = shown.said, canUndo = shown.canUndo, onUndo = ::undoChange)
                }
                Controls(
                    atMsProvider = shownAtProvider,
                    lengthMs = lengthMs,
                    marks = marks,
                    spans = spans,
                    playing = playing,
                    actions = controls,
                    cutPlan = displayedCut,
                    onRestoreCutAt = if (!showCutSheet && activeCut != null) ::restoreCutAt else null,
                )
            }
        }
    }

    if (layout == PlayerLayout.PIP) return

    val fixingLine = fixing?.let { subtitles?.lines?.getOrNull(it) }
    if (fixingLine != null) {
        val index = fixing ?: 0
        FixSheet(
            line = fixingLine,
            atMsProvider = atMsProvider,
            synced = synced,
            translation = translations.shown(subtitles?.lines?.size ?: 0)?.let { v -> v.lines.getOrNull(index)?.let { it to languageName(v.to) } },
            onKeep = { text, translatedText ->
                fixing = null
                val count = subtitles?.lines?.size ?: 0
                val shownVersion = translations.shown
                if (text.isBlank()) {
                    // The line's translation goes with it, so the rest stay beside their lines
                    scope.launch { translations = withContext(Dispatchers.IO) { app.translationStore.takeOut(taskId, index, count) } }
                    changeSubtitles("Line taken out.", { SubtitleFixes.withText(it, index, text) })
                } else {
                    if (translatedText != null && shownVersion != null) {
                        scope.launch { translations = withContext(Dispatchers.IO) { app.translationStore.setLine(taskId, shownVersion, index, translatedText) } }
                    }
                    if (text.trim() != fixingLine.text.trim()) {
                        changeSubtitles("Line corrected.", { SubtitleFixes.withText(it, index, text) })
                    } else {
                        fixed = Fixed("Translation corrected.", canUndo = false)
                    }
                }
            },
            onSaidNow = {
                fixing = null
                val at = controller?.currentPosition ?: atMsState.longValue
                val before = synced
                val asked = if (before != null && saidNowStretches(before, fixingLine.start)) {
                    Retiming.Through(fixed = before, from = fixingLine.start, to = at)
                } else {
                    Retiming.Shift(at - fixingLine.start)
                }
                val said = if (asked is Retiming.Through) {
                    "Lines stretched to fit between ${clockOf(asked.fixed)} and ${clockOf(at)}."
                } else {
                    SubtitleFixes.moved(at - fixingLine.start)
                }
                retimeSubtitles(said, Retime.of(asked), after = { synced = at })
            },
            onNudge = { by ->
                fixing = null
                retimeSubtitles(SubtitleFixes.moved(by), Retime.shift(by))
            },
            onDismiss = { fixing = null },
        )
    }

    val from = subtitles?.language
    if (showTranslate && from != null) {
        TranslateSheet(
            from = from,
            translations = translations,
            state = translationState,
            onTranslate = { to -> app.translations.start(taskId, displayTitle(task), to) },
            onStop = { app.translations.stop(taskId) },
            onShow = { index ->
                scope.launch { translations = withContext(Dispatchers.IO) { app.translationStore.show(taskId, index) } }
            },
            onDelete = { index ->
                scope.launch { translations = withContext(Dispatchers.IO) { app.translationStore.remove(taskId, index) } }
            },
            onPlace = { place ->
                scope.launch { translations = withContext(Dispatchers.IO) { app.translationStore.place(taskId, place) } }
            },
            onKeepOnly = { index -> askKeepOnly = translations.versions.getOrNull(index) },
            onSetUp = {
                showTranslate = false
                onOpenAiModel()
            },
            onDismiss = { showTranslate = false },
        )
    }

    if (askDeleteSubtitles) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { askDeleteSubtitles = false },
            title = { Text("Delete these subtitles?") },
            text = {
                Text(
                    "Their translations and highlights go with them. Clips and chapters stay. You can make new subtitles " +
                        "straight away, on the phone or with a service.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    askDeleteSubtitles = false
                    app.translations.stop(taskId)
                    app.highlights.stop(taskId)
                    scope.launch {
                        withContext(Dispatchers.IO) { app.subtitles.forgetSubtitles(taskId) }
                        app.subtitleEdits.forget(taskId)
                        subtitles = null
                        subtitleWords = emptyList()
                        translations = VideoTranslations()
                        found = null
                        choosingFrom = null
                        runningCut = null
                        activeCut = null
                        previewCut = null
                        showCutSheet = false
                        controller?.sendCustomCommand(PlaybackCommands.CLEAR_TIME_CUT, Bundle.EMPTY)
                        Toast.makeText(context, "Subtitles deleted", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { askDeleteSubtitles = false }) { Text("Keep") } },
        )
    }

    val keeping = askKeepOnly
    val keepingFrom = subtitles?.language
    if (keeping != null && keepingFrom != null) {
        val language = languageName(keeping.to)
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { askKeepOnly = null },
            title = { Text("Keep only $language?") },
            text = {
                Text(
                    "$language becomes this video's subtitles and the ${languageName(keepingFrom)} ones are deleted. " +
                        "Each line keeps its timing. Word-by-word timing goes, as it was for the ${languageName(keepingFrom)} words.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    askKeepOnly = null
                    app.translations.stop(taskId)
                    scope.launch {
                        val kept = withContext(Dispatchers.IO) {
                            // By the version itself, not where it was listed: the list may have changed since
                            val at = app.translationStore.load(taskId).versions.indexOf(keeping)
                            if (at < 0) {
                                null
                            } else {
                                keepOnlyTranslation(app.subtitles, app.translationStore, taskId, at)?.let { it to app.translationStore.load(taskId) }
                            }
                        }
                        if (kept == null) {
                            Toast.makeText(context, "Chaya couldn't change the subtitles", Toast.LENGTH_SHORT).show()
                            return@launch
                        }
                        app.subtitleEdits.forget(taskId)
                        subtitles = kept.first
                        subtitleWords = emptyList()
                        translations = kept.second
                        showTranslate = false
                        Toast.makeText(context, "Subtitles are in $language now", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("Keep $language") }
            },
            dismissButton = { TextButton(onClick = { askKeepOnly = null }) { Text("Cancel") } },
        )
    }

    if (showHighlights && subtitles != null) {
        HighlightsSheet(
            found = found,
            state = finding,
            onPlay = { highlight ->
                showHighlights = false
                controller?.seekTo(highlight.start)
                controller?.play()
            },
            onFind = { count -> app.highlights.start(taskId, displayTitle(task), count) },
            onStop = { app.highlights.stop(taskId) },
            onSetUp = {
                showHighlights = false
                onOpenAiModel()
            },
            onDismiss = { showHighlights = false },
            onClip = { highlight ->
                showHighlights = false
                makeClips(listOf(NewClip(highlight.title, highlight.start, highlight.end)))
            },
            onClipAll = { all ->
                showHighlights = false
                makeClipsOfAll(all.map { NewClip(it.title, it.start, it.end) })
            },
            onRemove = { highlight ->
                scope.launch { found = withContext(Dispatchers.IO) { app.highlightStore.remove(taskId, highlight) } }
            },
        )
    }

    if (showClips && clips.isNotEmpty()) {
        ClipsSheet(
            clips = clips,
            onOpen = { clip ->
                showClips = false
                editing = clip
            },
            onDismiss = { showClips = false },
        )
    }

    editing?.let { clip ->
        val clipEdges = remember(subtitles, chapters) {
            val lines = subtitles?.lines.orEmpty()
            Clips.edges(lines, chapters, start = true) to Clips.edges(lines, chapters, start = false)
        }
        fun resetExport() {
            exportJob?.cancel()
            exportJob = null
            exporting = Exporting.Idle
        }
        ClipEditor(
            clip = clip,
            durationMs = lengthMs,
            atMsProvider = atMsProvider,
            edges = clipEdges,
            videoId = taskId,
            file = source.uri.takeIf { source.cached == null },
            onPlay = { played ->
                controller?.seekTo(played.start)
                controller?.play()
                playingClip = played
            },
            onSeek = { controller?.seekTo(it) },
            onChange = { changed ->
                keepClips(Clips.change(clips, changed, duration))
            },
            onEdit = { resetExport() },
            onDelete = {
                resetExport()
                keepClips(Clips.remove(clips, clip.id))
                editing = null
            },
            onDismiss = {
                resetExport()
                editing = null
            },
            extra = { cut, flush ->
                val said = subtitles
                ExportPanel(
                    hasSubtitles = said != null,
                    hasWords = subtitleWords.isNotEmpty() && captions?.ownWords != false,
                    state = exporting,
                    onOptionsChanged = { resetExport() },
                    onExport = { kind, size, look ->
                        flush()
                        val target = clips.firstOrNull { it.id == cut.id } ?: cut
                        val file = source.uri.takeIf { source.cached == null }
                        if (file == null && kind != ExportKind.SRT) {
                            exportJob?.cancel()
                            exportJob = null
                            exporting = Exporting.Failed("This video is kept as a stream. Save it as an MP4 from the Library first.")
                            return@ExportPanel
                        }
                        // What the video shows: a translation shown in place of the original is what the clip says
                        val shownCaptions = said?.let { translations.captions(it.lines) }
                        val srtLines = shownCaptions?.let { com.chaya.app.subtitles.ClipExport.together(it.lines, it.under) }.orEmpty()
                        val primaryLines = shownCaptions?.lines.orEmpty()
                        val ownWords = shownCaptions?.ownWords != false
                        val out = com.chaya.app.subtitles.ClipExport.fileFor(File(context.cacheDir, "clips"), displayTitle(task), target.name, kind.extension)
                        exportJob?.cancel()
                        exportJob = scope.launch {
                            exporting = Exporting.Running(0f)
                            exporting = try {
                                if (kind == ExportKind.SRT) {
                                    withContext(Dispatchers.IO) { ClipExporter.writeSrt(srtLines, target.start, target.end, out) }
                                } else {
                                    ClipExporter.export(
                                        context,
                                        ClipExporter.Job(
                                            video = file!!,
                                            start = target.start,
                                            end = target.end,
                                            lines = if (kind == ExportKind.WITH_SUBTITLES) primaryLines else emptyList(),
                                            sizeMb = size,
                                            out = out,
                                            look = look,
                                            words = if (kind == ExportKind.WITH_SUBTITLES && ownWords) subtitleWords else emptyList(),
                                            translated = if (kind == ExportKind.WITH_SUBTITLES) shownCaptions?.under else null,
                                        ),
                                    ) { exporting = Exporting.Running(it) }
                                }
                                Exporting.Done(out, kind.mimeType)
                            } catch (e: ClipExportException) {
                                out.delete()
                                Exporting.Failed(e.message ?: "Chaya couldn't make the clip.")
                            } catch (e: java.io.IOException) {
                                out.delete()
                                Exporting.Failed("Chaya couldn't write the clip.")
                            } catch (stopped: kotlinx.coroutines.CancellationException) {
                                out.delete()
                                exporting = Exporting.Idle
                                throw stopped
                            }
                        }
                    },
                    onStop = { resetExport() },
                    onShare = { file, mime ->
                        runCatching {
                            val share = com.chaya.app.library.LibraryIntents.shareIntent(listOf(com.chaya.app.library.LibraryIntents.uriForFile(app, file)), listOf(mime))
                            if (share != null) context.startActivity(share)
                        }.onFailure { Toast.makeText(context, "No app can take this", Toast.LENGTH_SHORT).show() }
                    },
                    onSave = { file, mime ->
                        scope.launch {
                            val saved = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q &&
                                com.chaya.app.library.LibraryIntents.saveToPhone(app, file, file.name, mime)
                            Toast.makeText(context, if (saved) "Saved ${file.name} to your phone" else "Couldn't save ${file.name}", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
            },
        )
    }

    if (showChapters && chapters.isNotEmpty()) {
        LiveChapterSheet(
            chapters = chapters,
            currentChapterProvider = currentChapterProvider,
            onSeek = { at ->
                controller?.seekTo(at)
                showChapters = false
                touched = System.currentTimeMillis()
            },
            onDismiss = { showChapters = false },
        )
    }

    if (showCutSheet) {
        val lines = subtitles?.lines
        val currentPreview = previewCut
        if (lines != null && currentPreview != null && effectiveCutDurationMs > 0L) {
            CutSheet(
                videoDurationMs = effectiveCutDurationMs,
                longestMs = longestCut ?: CutEngine.MIN_TARGET_MS,
                targetMs = dialTargetMs,
                plan = currentPreview,
                onTargetChange = { nextTargetMs ->
                    dialTargetMs = nextTargetMs
                    previewCut = CutEngine.build(
                        lines = lines,
                        chapters = chapters,
                        videoDurationMs = effectiveCutDurationMs,
                        targetDurationMs = nextTargetMs,
                    )
                },
                onPlayCut = {
                    val chosenPlan = previewCut
                    showCutSheet = false
                    runningCut = null
                    if (chosenPlan != null && !chosenPlan.isFullVideo && chosenPlan.keptSegments.isNotEmpty()) {
                        activeCut = chosenPlan
                        controller?.sendCustomCommand(
                            PlaybackCommands.SET_TIME_CUT,
                            PlaybackCommands.timeCutArgs(chosenPlan.toTimeCutSchedule(), seekToStart = true),
                        )
                    } else {
                        activeCut = null
                        controller?.sendCustomCommand(PlaybackCommands.CLEAR_TIME_CUT, Bundle.EMPTY)
                        controller?.play()
                    }
                    previewCut = null
                },
                onFullVideo = {
                    runningCut = null
                    activeCut = null
                    previewCut = null
                    showCutSheet = false
                    controller?.sendCustomCommand(PlaybackCommands.CLEAR_TIME_CUT, Bundle.EMPTY)
                    controller?.play()
                },
                onDismiss = {
                    previewCut = null
                    showCutSheet = false
                },
            )
        }
    }

    if (showSettings) {
        PlayerSettingsSheet(
            speed = speed,
            onSpeed = { speed = it },
            loop = loop,
            onLoop = { loop = it },
            sleep = sleep,
            nowMs = SystemClock.elapsedRealtime(),
            onSleep = { next ->
                sleep = next
                controller?.sendCustomCommand(PlaybackCommands.SET_SLEEP_TIMER, PlaybackCommands.sleepTimerBundle(next))
            },
            onLock = {
                showSettings = false
                controlsShown = false
                locked = true
                lockHint = true
            },
            onDismiss = { showSettings = false },
            onPictureInPicture = if (pipConfig.canEnterManually) {
                {
                    showSettings = false
                    pipHost.enterPip()
                }
            } else {
                null
            },
        )
    }

    // Locked, over everything: touches do nothing but show the unlock button
    if (locked) {
        LockLayer(hintShown = lockHint, onTouch = { lockHint = true }, onUnlock = { locked = false; lockHint = false })
    }
}

/** How long what a change to the subtitles did stays shown. */
private const val FIXED_SHOWS_MS = 6_000L

/** What the last change to the subtitles did, and whether it can be undone. */
private data class Fixed(val said: String, val canUndo: Boolean)

/** What the player is doing: one value, so it cannot be playing and failed at once. */
private enum class PlayerStatus { PLAYING, PAUSED, FAILED }

/** Whether a previewed clip has reached its end and playback should pause on this poll tick. */
internal fun shouldAutoPauseClip(playingClip: Clip?, atMs: Long): Boolean =
    playingClip != null && atMs >= playingClip.end

@Composable
internal fun VideoGestureOverlay(
    layout: PlayerLayout,
    controlsShown: Boolean,
    onTap: () -> Unit,
    onDoubleTap: (SeekSide) -> Unit,
    onSkipBack: () -> Unit,
    onSkipForward: () -> Unit,
    onHoldChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnDoubleTap by rememberUpdatedState(onDoubleTap)
    val currentOnSkipBack by rememberUpdatedState(onSkipBack)
    val currentOnSkipForward by rememberUpdatedState(onSkipForward)
    val currentOnHoldChange by rememberUpdatedState(onHoldChange)
    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(layout) {
                detectTapGestures(
                    onTap = { currentOnTap() },
                    onDoubleTap = { at -> currentOnDoubleTap(SeekSide.of(at.x, size.width.toFloat())) },
                    onLongPress = { currentOnHoldChange(true) },
                    onPress = {
                        tryAwaitRelease()
                        currentOnHoldChange(false)
                    },
                )
            }
            .semantics {
                contentDescription = "Video. Double tap a side to skip 10 seconds; hold to play at 2×"
                if (layout.fullScreen) {
                    onClick(label = if (controlsShown) "Hide controls" else "Show controls") {
                        currentOnTap()
                        true
                    }
                }
                customActions = listOf(
                    CustomAccessibilityAction("Skip back 10 seconds") {
                        currentOnSkipBack()
                        true
                    },
                    CustomAccessibilityAction("Skip forward 10 seconds") {
                        currentOnSkipForward()
                        true
                    },
                )
            },
    )
}

@Composable
internal fun LiveSubtitleOverlay(
    subtitles: SavedSubtitles?,
    translated: List<String?>?,
    currentLineProvider: () -> Int?,
    showSubtitles: Boolean,
    failed: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!showSubtitles || failed || subtitles == null) return
    val index = currentLineProvider() ?: return
    val saying = subtitles.lines.getOrNull(index)?.text ?: return
    SubtitleOverlay(saying, under = translated?.getOrNull(index), modifier = modifier)
}

@Composable
private fun LiveTranscript(
    lines: List<SubtitleLine>,
    language: String,
    currentLineProvider: () -> Int?,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    bottomPadding: androidx.compose.ui.unit.Dp = 0.dp,
    onFix: ((Int) -> Unit)? = null,
    translated: List<String?>? = null,
    onDelete: (() -> Unit)? = null,
    chosen: IntRange? = null,
    onChoose: ((Int) -> Unit)? = null,
) {
    Transcript(
        lines = lines,
        language = language,
        current = currentLineProvider(),
        onSeek = onSeek,
        modifier = modifier,
        bottomPadding = bottomPadding,
        onFix = onFix,
        translated = translated,
        onDelete = onDelete,
        chosen = chosen,
        onChoose = onChoose,
    )
}

@Composable
internal fun LiveChapterButton(
    chapters: List<Chapter>,
    currentChapterProvider: () -> Int?,
    onClick: () -> Unit,
) {
    ChapterButton(chapters = chapters, current = currentChapterProvider(), onClick = onClick)
}

@Composable
private fun LiveChapterSheet(
    chapters: List<Chapter>,
    currentChapterProvider: () -> Int?,
    onSeek: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    ChapterSheet(chapters = chapters, current = currentChapterProvider(), onSeek = onSeek, onDismiss = onDismiss)
}

/** What the controls do, the same in either layout. */
@Immutable
internal class ControlActions(
    val onSeeking: (Float) -> Unit,
    val onSeekDone: () -> Unit,
    val onBack: () -> Unit,
    val onForward: () -> Unit,
    val onPlayPause: () -> Unit,
    val onSubtitles: () -> Unit,
    val onTurn: () -> Unit,
    val onSeekCancel: () -> Unit = {},
)

@Composable
internal fun FullScreenTopBar(
    title: String,
    /** Read here, not by the caller, so a new chapter redraws only this bar. */
    chapterTitle: () -> String?,
    canShare: Boolean,
    onClose: () -> Unit,
    onChapters: () -> Unit,
    onShare: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    offersCut: Boolean = false,
    hasActiveCut: Boolean = false,
    onCut: () -> Unit = {},
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(colorStops = PlayerOverlayTokens.fullScreenTopBarScrimStops))
            .padding(start = PageMargin, end = PageMargin, top = 12.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoundButton(onClick = onClose, label = "Close player") {
            Icon(ChayaIcons.ChevronDown, contentDescription = null, tint = NightInk)
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = NightInk,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            chapterTitle()?.let { chapter ->
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = MinTouchTarget, minHeight = MinTouchTarget)
                        .clickable(role = Role.Button, onClickLabel = "Chapters", onClick = onChapters),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        text = chapter,
                        color = NightMuted,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (offersCut) {
            RoundButton(onClick = onCut, label = "Short version") {
                Icon(
                    ChayaIcons.FastForward,
                    contentDescription = null,
                    tint = if (hasActiveCut) StageAmber else NightInk,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        if (canShare) {
            RoundButton(onClick = onShare, label = "Share") {
                Icon(ChayaIcons.Share, contentDescription = null, tint = NightInk, modifier = Modifier.size(20.dp))
            }
        }
        // Playback (speed, loop, lock), not "Settings", which is Chaya's own place on Home and in the Library
        RoundButton(onClick = onSettings, label = "Playback") {
            Icon(ChayaIcons.PlaybackSettings, contentDescription = null, tint = NightInk, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
internal fun UprightTopBar(
    hasSubtitles: Boolean,
    subtitlesShown: Boolean,
    canShare: Boolean,
    onClose: () -> Unit,
    onHighlights: () -> Unit,
    onTranslate: () -> Unit,
    onSubtitles: () -> Unit,
    onShare: () -> Unit,
    onSettings: () -> Unit,
    onTurn: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Up to seven 48dp hit boxes (44dp visual circles) fit a 360dp-wide phone with 8dp side padding and 0dp gap
    // (preserving the 4dp visual gap between adjacent 44dp circles).
    Row(
        modifier = modifier.fillMaxWidth().padding(top = 8.dp, start = 8.dp, end = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoundButton(onClick = onClose, label = "Close player") {
            Icon(ChayaIcons.ChevronDown, contentDescription = null, tint = NightInk)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(0.dp)) {
            if (hasSubtitles) {
                RoundButton(onClick = onHighlights, label = "Highlights") {
                    Icon(ChayaIcons.Sparkle, contentDescription = null, tint = NightInk, modifier = Modifier.size(20.dp))
                }
                RoundButton(onClick = onTranslate, label = "Translate") {
                    Icon(ChayaIcons.Translate, contentDescription = null, tint = NightInk, modifier = Modifier.size(20.dp))
                }
            }
            SubtitlesButton(subtitles = if (hasSubtitles) subtitlesShown else null, onClick = onSubtitles)
            if (canShare) {
                RoundButton(onClick = onShare, label = "Share") {
                    Icon(ChayaIcons.Share, contentDescription = null, tint = NightInk, modifier = Modifier.size(20.dp))
                }
            }
            RoundButton(onClick = onSettings, label = "Playback") {
                Icon(ChayaIcons.PlaybackSettings, contentDescription = null, tint = NightInk, modifier = Modifier.size(20.dp))
            }
            RoundButton(onClick = onTurn, label = "Full screen") {
                Icon(ChayaIcons.Fullscreen, contentDescription = null, tint = NightInk, modifier = Modifier.size(22.dp))
            }
        }
    }
}

/**
 * The seek bar; a video with chapters has its track in pieces, one a chapter ([marks], from 0 to 1), and its highlights
 * ([spans]) are amber under it.
 */
@Composable
internal fun SeekBar(
    atMsProvider: () -> Long,
    lengthMs: Long,
    marks: List<Float>,
    actions: ControlActions,
    modifier: Modifier = Modifier,
    spans: List<ClosedFloatingPointRange<Float>> = emptyList(),
    cutPlan: CutPlan? = null,
    onRestoreCutAt: ((Long) -> Unit)? = null,
) {
    // The highlights, as amber strokes just under the track
    Box(modifier = modifier) {
        SeekSlider(
            atMsProvider = atMsProvider,
            lengthMs = lengthMs,
            marks = marks,
            actions = actions,
            modifier = Modifier.fillMaxWidth(),
            cutPlan = cutPlan,
            onRestoreCutAt = onRestoreCutAt,
        )
        HighlightMarks(spans, Modifier.align(Alignment.BottomCenter).padding(bottom = 2.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SeekSlider(
    atMsProvider: () -> Long,
    lengthMs: Long,
    marks: List<Float>,
    actions: ControlActions,
    modifier: Modifier = Modifier,
    cutPlan: CutPlan? = null,
    onRestoreCutAt: ((Long) -> Unit)? = null,
) {
    val atMs = atMsProvider()
    val value = if (lengthMs > 0) (atMs.toFloat() / lengthMs).coerceIn(0f, 1f) else 0f
    val enabled = lengthMs > 0
    val colors = SliderDefaults.colors(
        thumbColor = NightInk,
        activeTrackColor = NightInk,
        inactiveTrackColor = PlayerOverlayTokens.seekTrackUnplayed,
        disabledThumbColor = NightMuted,
        disabledInactiveTrackColor = PlayerOverlayTokens.seekTrackDisabled,
    )
    var restoredTap by remember { mutableStateOf(false) }
    val tapRestoreModifier = if (cutPlan != null && onRestoreCutAt != null && enabled) {
        Modifier.pointerInput(cutPlan, lengthMs, onRestoreCutAt) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val slop = viewConfiguration.touchSlop
                var moved = false
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if ((change.position - down.position).getDistance() > slop) {
                        moved = true
                    }
                    if (!change.pressed) break
                }
                if (!moved && size.width > 0) {
                    val fraction = (down.position.x / size.width).coerceIn(0f, 1f)
                    val tappedMs = (fraction * lengthMs).toLong()
                    if (cutPlan.skippedSegmentIndexAt(tappedMs) != null) {
                        restoredTap = true
                        onRestoreCutAt(tappedMs)
                    }
                }
            }
        }
    } else {
        Modifier
    }
    Box(
        modifier = modifier
            .heightIn(min = MinTouchTarget)
            .then(tapRestoreModifier)
            .semantics(mergeDescendants = true) { contentDescription = "Seek" },
        contentAlignment = Alignment.Center,
    ) {
        val onFinished: () -> Unit = {
            if (restoredTap) {
                restoredTap = false
                actions.onSeekCancel()
            } else {
                actions.onSeekDone()
            }
        }
        when {
            cutPlan != null && enabled -> {
                Slider(
                    value = value,
                    onValueChange = actions.onSeeking,
                    onValueChangeFinished = onFinished,
                    enabled = enabled,
                    colors = colors,
                    track = { state -> CutTrack(fraction = state.value, lengthMs = lengthMs, cutPlan = cutPlan, enabled = enabled) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            marks.isEmpty() -> {
                Slider(
                    value = value,
                    onValueChange = actions.onSeeking,
                    onValueChangeFinished = onFinished,
                    enabled = enabled,
                    colors = colors,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            else -> {
                Slider(
                    value = value,
                    onValueChange = actions.onSeeking,
                    onValueChangeFinished = onFinished,
                    enabled = enabled,
                    colors = colors,
                    track = { state -> ChapterTrack(fraction = state.value, marks = marks, enabled = enabled) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
internal fun ElapsedClock(
    atMsProvider: () -> Long,
    modifier: Modifier = Modifier,
) {
    Text(
        clockOf(atMsProvider()),
        color = NightInk,
        style = MaterialTheme.typography.titleSmall,
        maxLines = 1,
        softWrap = false,
        modifier = modifier,
    )
}

@Composable
internal fun PlayButton(playing: Boolean, size: androidx.compose.ui.unit.Dp, onClick: () -> Unit) {
    TouchTargetCircleButton(
        onClick = onClick,
        visualSize = size,
        containerColor = NightInk,
        contentColor = NightGround,
        contentDescription = if (playing) "Pause" else "Play",
    ) {
        Icon(if (playing) ChayaIcons.Pause else ChayaIcons.Play, contentDescription = null)
    }
}

/** Back or forward 10 seconds: the circled 10, as Google's players draw it. */
@Composable
internal fun SkipButton(forward: Boolean, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(48.dp).semantics { contentDescription = if (forward) "Forward 10 seconds" else "Back 10 seconds" },
    ) {
        Icon(
            if (forward) ChayaIcons.Forward10 else ChayaIcons.Replay10,
            contentDescription = null,
            tint = NightInk,
            modifier = Modifier.size(30.dp),
        )
    }
}

/** The bar at the foot, upright: the seek bar, then the time, back 10, play in ink, forward 10 and the length. */
@Composable
internal fun Controls(
    atMsProvider: () -> Long,
    lengthMs: Long,
    marks: List<Float>,
    spans: List<ClosedFloatingPointRange<Float>>,
    playing: Boolean,
    actions: ControlActions,
    modifier: Modifier = Modifier,
    cutPlan: CutPlan? = null,
    onRestoreCutAt: ((Long) -> Unit)? = null,
) {
    Surface(
        shape = RoundedCornerShape(28.dp),
        color = NightContainer,
        border = androidx.compose.foundation.BorderStroke(1.dp, NightOutlineVariant),
        shadowElevation = 2.dp,
        modifier = modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 12.dp, vertical = 12.dp),
    ) {
        Column(modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp)) {
            SeekBar(
                atMsProvider = atMsProvider,
                lengthMs = lengthMs,
                marks = marks,
                actions = actions,
                modifier = Modifier.fillMaxWidth(),
                spans = spans,
                cutPlan = cutPlan,
                onRestoreCutAt = onRestoreCutAt,
            )
            if (isLargeText()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ElapsedClock(atMsProvider = atMsProvider, modifier = Modifier.widthIn(min = 56.dp))
                    Text(
                        if (lengthMs > 0) clockOf(lengthMs) else "",
                        color = NightMuted,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.widthIn(min = 56.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.End,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SkipButton(forward = false, onClick = actions.onBack)
                    PlayButton(playing, 52.dp, actions.onPlayPause)
                    SkipButton(forward = true, onClick = actions.onForward)
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ElapsedClock(atMsProvider = atMsProvider, modifier = Modifier.widthIn(min = 56.dp))
                    SkipButton(forward = false, onClick = actions.onBack)
                    PlayButton(playing, 52.dp, actions.onPlayPause)
                    SkipButton(forward = true, onClick = actions.onForward)
                    Text(
                        if (lengthMs > 0) clockOf(lengthMs) else "",
                        color = NightMuted,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.widthIn(min = 56.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.End,
                    )
                }
            }
        }
    }
}

/**
 * The bar across the foot of a full-screen picture: one row across, so it covers a strip of the picture rather than half
 * of it: play, back and forward 10, the time, the seek bar, the length, subtitles and back to upright. Upright ([stacked],
 * a tall video full screen) the row is too narrow for the seek bar, which takes a row of its own above the buttons.
 */
@Composable
internal fun SlimControls(
    atMsProvider: () -> Long,
    lengthMs: Long,
    marks: List<Float>,
    spans: List<ClosedFloatingPointRange<Float>>,
    playing: Boolean,
    /** Whether subtitles show; null when the video has none. */
    subtitles: Boolean?,
    actions: ControlActions,
    modifier: Modifier = Modifier,
    stacked: Boolean = false,
    cutPlan: CutPlan? = null,
    onRestoreCutAt: ((Long) -> Unit)? = null,
) {
    val topFade = if (stacked) 24.dp else 20.dp
    val shade = Modifier
        .fillMaxWidth()
        .background(Brush.verticalGradient(colorStops = PlayerOverlayTokens.slimControlsScrimStops))
        .navigationBarsPadding()
        .padding(start = 16.dp, end = 16.dp, top = topFade, bottom = 8.dp)
    if (stacked) {
        Column(modifier = modifier.then(shade)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ElapsedClock(atMsProvider = atMsProvider)
                SeekBar(
                    atMsProvider = atMsProvider,
                    lengthMs = lengthMs,
                    marks = marks,
                    actions = actions,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                    spans = spans,
                    cutPlan = cutPlan,
                    onRestoreCutAt = onRestoreCutAt,
                )
                Text(if (lengthMs > 0) clockOf(lengthMs) else "", color = NightMuted, style = MaterialTheme.typography.bodyMedium)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SubtitlesButton(subtitles = subtitles, onClick = actions.onSubtitles)
                SkipButton(forward = false, onClick = actions.onBack)
                PlayButton(playing, 52.dp, actions.onPlayPause)
                SkipButton(forward = true, onClick = actions.onForward)
                RoundButton(onClick = actions.onTurn, label = "Exit full screen") {
                    Icon(ChayaIcons.FullscreenExit, contentDescription = null, tint = NightInk, modifier = Modifier.size(22.dp))
                }
            }
        }
        return
    }
    Row(
        modifier = modifier.then(shade),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PlayButton(playing, 40.dp, actions.onPlayPause)
        SkipButton(forward = false, onClick = actions.onBack)
        SkipButton(forward = true, onClick = actions.onForward)
        ElapsedClock(atMsProvider = atMsProvider)
        SeekBar(
            atMsProvider = atMsProvider,
            lengthMs = lengthMs,
            marks = marks,
            actions = actions,
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
            spans = spans,
            cutPlan = cutPlan,
            onRestoreCutAt = onRestoreCutAt,
        )
        Text(if (lengthMs > 0) clockOf(lengthMs) else "", color = NightMuted, style = MaterialTheme.typography.bodyMedium)
        SubtitlesButton(subtitles = subtitles, onClick = actions.onSubtitles)
        RoundButton(onClick = actions.onTurn, label = "Exit full screen") {
            Icon(ChayaIcons.FullscreenExit, contentDescription = null, tint = NightInk, modifier = Modifier.size(22.dp))
        }
    }
}

/** Subtitles on or off; dimmed, and saying so when tapped, for a video saved without any. */
@Composable
private fun SubtitlesButton(subtitles: Boolean?, onClick: () -> Unit) {
    RoundButton(
        onClick = onClick,
        label = when (subtitles) {
            true -> "Hide subtitles"
            false -> "Show subtitles"
            null -> "No subtitles"
        },
    ) {
        Icon(
            if (subtitles == true) ChayaIcons.Captions else ChayaIcons.CaptionsOff,
            contentDescription = null,
            tint = if (subtitles == null) NightMuted else NightInk,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
internal fun RoundButton(onClick: () -> Unit, label: String, content: @Composable () -> Unit) {
    TouchTargetCircleButton(
        onClick = onClick,
        visualSize = 44.dp,
        containerColor = Color.White.copy(alpha = 0.1f),
        contentColor = NightInk,
        contentDescription = label,
        content = content,
    )
}

/**
 * Binds a connected [MediaController] to [taskId].
 *
 * Returns `true` if [PlaybackService] already holds [taskId] (e.g. returning from the media
 * notification or rotating the screen) so playback continues uninterrupted; otherwise dispatches
 * [PlaybackCommands.PLAY_TASK] and returns `false`.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun bindControllerToTask(
    controller: MediaController,
    taskId: Long,
    startAtMs: Long?,
): Boolean {
    val alreadyLoaded = controller.currentMediaItem?.mediaId == taskId.toString() &&
        controller.playbackState != Player.STATE_IDLE
    if (alreadyLoaded) {
        if (startAtMs != null) {
            controller.seekTo(startAtMs)
            controller.play()
        }
        return true
    }
    controller.sendCustomCommand(
        PlaybackCommands.PLAY_TASK,
        PlaybackCommands.playTaskArgs(taskId, startAtMs),
    )
    return false
}

private fun openElsewhere(app: ChayaApplication, task: DownloadTask) {
    val intent = app.downloadManager.openIntentFor(task) ?: return
    runCatching { app.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

private fun share(app: ChayaApplication, task: DownloadTask) {
    val uri = runCatching { com.chaya.app.library.LibraryIntents.uriFor(app, task) }.getOrNull() ?: return
    val intent = com.chaya.app.library.LibraryIntents.shareIntent(
        listOf(uri),
        listOf(com.chaya.app.library.LibraryIntents.mimeOf(task.fileName, task.mimeType)),
    ) ?: return
    runCatching { app.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/**
 * Scrollable container for [MakeSubtitlesCard] in [PlayerLayout.UPRIGHT], with bottom clearance
 * matching [LiveTranscript] (`150.dp`) so the primary action clears the floating controls bar.
 */
@Composable
internal fun UprightMakeSubtitlesContainer(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(bottom = if (isLargeText()) 200.dp else 150.dp),
        content = content,
    )
}

/** Failure overlay shown when [PlayerStatus.FAILED] is reached, announcing the failure assertively for TalkBack. */
@Composable
internal fun PlayerFailureOverlay(
    failure: String?,
    onOpenElsewhere: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = modifier.padding(16.dp)) {
        Text(
            failure ?: "Chaya can't play this file.",
            color = NightInk,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.assertiveLiveRegion(),
        )
        TextButton(onClick = onOpenElsewhere) {
            Text("Open in another app", color = NightInk, style = MaterialTheme.typography.titleSmall)
        }
    }
}

/** The activity a composable's context belongs to, through any wrappers. */
private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
