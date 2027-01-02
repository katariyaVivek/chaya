package com.chaya.app.supercut

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.LayoutInflater
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.chaya.app.ChayaApplication
import com.chaya.app.R
import com.chaya.app.ui.components.MinTouchTarget
import com.chaya.app.ui.components.TouchTargetCircleButton
import com.chaya.app.ui.components.politeLiveRegion
import com.chaya.app.ui.theme.ChayaIcons
import com.chaya.app.ui.theme.ChayaMotion
import com.chaya.app.ui.theme.ChayaTheme
import com.chaya.app.ui.theme.LocalChayaColors
import com.chaya.app.ui.theme.LocalReducedMotion
import com.chaya.app.ui.theme.NightContainerLowest
import com.chaya.app.ui.theme.PageMargin
import com.chaya.app.ui.theme.PlayerBackdrop
import com.chaya.app.ui.theme.pressScale
import com.chaya.app.ui.theme.tabular
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Horizontal drag threshold (dp) to advance or go back one moment in the reel. */
private val SWIPE_THRESHOLD = 48.dp

/**
 * Full-screen Stage Night supercut reel player backed by a single Media3 [ExoPlayer] clipped playlist.
 * Manages dark system bars locally so `MainActivity.kt` and `Screen.kt` remain untouched.
 */
@OptIn(UnstableApi::class)
@Composable
fun SupercutScreen(
    onClose: () -> Unit,
    onOpenVideo: (taskId: Long, atMs: Long) -> Unit,
    playerFor: (Context) -> ExoPlayer = SupercutPlaylist::buildExoPlayer,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val app = context.applicationContext as ChayaApplication
    val results by SupercutToOpen.active.collectAsState()
    val downloads by app.downloadManager.downloads.collectAsState()

    // Always render with light-on-dark system bar icons while this screen is active, restoring on dispose.
    DisposableEffect(activity) {
        val window = activity?.window
        val controller = window?.let { WindowInsetsControllerCompat(it, it.decorView) }
        val prevLightStatus = controller?.isAppearanceLightStatusBars
        val prevLightNav = controller?.isAppearanceLightNavigationBars
        controller?.isAppearanceLightStatusBars = false
        controller?.isAppearanceLightNavigationBars = false
        onDispose {
            if (prevLightStatus != null) controller.isAppearanceLightStatusBars = prevLightStatus
            if (prevLightNav != null) controller.isAppearanceLightNavigationBars = prevLightNav
        }
    }

    var loading by remember { mutableStateOf(true) }
    var moments by remember { mutableStateOf<List<SupercutMoment>>(emptyList()) }

    LaunchedEffect(results) {
        val activeResults = results
        if (activeResults == null) {
            moments = emptyList()
            loading = false
            return@LaunchedEffect
        }
        loading = true
        val tasksById = downloads.associateBy { it.id }
        moments = withContext(Dispatchers.IO) {
            SupercutPlaylist.buildMoments(
                hits = activeResults.hits,
                tasksById = tasksById,
                loadWords = app.subtitles::loadWords,
                streamPlayback = app.downloadManager::streamPlaybackFor,
            )
        }
        loading = false
    }

    val player = remember(context) { playerFor(context) }
    var currentIndex by remember { mutableIntStateOf(SupercutToOpen.place) }
    var isPlaying by remember { mutableStateOf(true) }
    var finished by remember { mutableStateOf(false) }

    LaunchedEffect(moments) {
        finished = false
        if (moments.isEmpty()) {
            player.stop()
            player.clearMediaItems()
            isPlaying = false
        } else {
            val sources = SupercutPlaylist.buildClippedMediaSources(context, moments)
            // Where it was before a full video was opened from it, when that moment is still there
            currentIndex = SupercutToOpen.place.coerceIn(moments.indices)
            player.setMediaSources(sources, currentIndex, 0L)
            player.prepare()
            player.playWhenReady = true
            isPlaying = true
        }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val idx = player.currentMediaItemIndex
                if (idx >= 0 && player.mediaItemCount > 0) {
                    currentIndex = idx
                    SupercutToOpen.place = idx
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    finished = true
                    isPlaying = false
                } else if (playbackState == Player.STATE_READY && finished) {
                    finished = false
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                // Skip unplayable or deleted items gracefully without crashing the reel.
                if (player.hasNextMediaItem()) {
                    player.seekToNextMediaItem()
                    player.prepare()
                    player.playWhenReady = true
                } else {
                    finished = true
                    isPlaying = false
                }
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                player.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val closeReel: () -> Unit = {
        player.stop()
        SupercutToOpen.clear()
        onClose()
    }
    BackHandler(onBack = closeReel)

    ChayaTheme(darkTheme = true) {
        SupercutReelContent(
            moments = moments,
            currentIndex = currentIndex.coerceIn(0, (moments.size - 1).coerceAtLeast(0)),
            isPlaying = isPlaying,
            isFinished = finished,
            isLoading = loading,
            onClose = closeReel,
            onTogglePlayPause = {
                if (finished) {
                    finished = false
                    currentIndex = 0
                    player.seekTo(0, 0L)
                    player.playWhenReady = true
                    player.play()
                } else if (player.isPlaying) {
                    player.pause()
                } else {
                    player.play()
                }
            },
            onNext = {
                if (player.hasNextMediaItem()) {
                    finished = false
                    player.seekToNextMediaItem()
                    player.playWhenReady = true
                }
            },
            onPrevious = {
                if (player.hasPreviousMediaItem()) {
                    finished = false
                    player.seekToPreviousMediaItem()
                    player.playWhenReady = true
                }
            },
            onPlayAgain = {
                finished = false
                currentIndex = 0
                player.seekTo(0, 0L)
                player.prepare()
                player.playWhenReady = true
                player.play()
            },
            onOpenVideo = { moment ->
                player.pause()
                onOpenVideo(moment.taskId, moment.startMs)
            },
            videoSurface = { modifier ->
                SupercutPlayerSurface(player = player, modifier = modifier)
            },
        )
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun SupercutPlayerSurface(
    player: ExoPlayer,
    modifier: Modifier = Modifier,
) {
    AndroidView(
        factory = { ctx ->
            (LayoutInflater.from(ctx).inflate(R.layout.stage_player_view, FrameLayout(ctx), false) as PlayerView).apply {
                this.player = player
            }
        },
        update = { view ->
            if (view.player !== player) view.player = player
        },
        onRelease = { view -> view.player = null },
        modifier = modifier,
    )
}

/**
 * Stateless Stage Night UI for the supercut reel, matching the approved Stitch design and `DESIGN.md` tokens.
 */
@Composable
internal fun SupercutReelContent(
    moments: List<SupercutMoment>,
    currentIndex: Int,
    isPlaying: Boolean,
    isFinished: Boolean,
    isLoading: Boolean,
    onClose: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onPlayAgain: () -> Unit,
    onOpenVideo: (SupercutMoment) -> Unit,
    videoSurface: @Composable (Modifier) -> Unit = { Box(it.background(PlayerBackdrop)) },
) {
    val reducedMotion = LocalReducedMotion.current
    val signalColor = LocalChayaColors.current.signal
    val swipeThresholdPx = with(LocalDensity.current) { SWIPE_THRESHOLD.toPx() }
    val moment = moments.getOrNull(currentIndex)
    val total = moments.size
    val canGoPrevious = currentIndex > 0
    val canGoNext = currentIndex < total - 1

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(PlayerBackdrop),
    ) {
        when {
            isLoading -> {
                TopReelBar(
                    counterText = null,
                    counterDescription = null,
                    onClose = onClose,
                    modifier = Modifier.align(Alignment.TopCenter),
                )
            }

            moments.isEmpty() -> {
                TopReelBar(
                    counterText = null,
                    counterDescription = null,
                    onClose = onClose,
                    modifier = Modifier.align(Alignment.TopCenter),
                )
                EmptyReelState(
                    onClose = onClose,
                    modifier = Modifier.align(Alignment.Center),
                )
            }

            isFinished -> {
                TopReelBar(
                    counterText = "$total of $total",
                    counterDescription = "Moment $total of $total",
                    onClose = onClose,
                    modifier = Modifier.align(Alignment.TopCenter),
                )
                FinishedReelState(
                    total = total,
                    onPlayAgain = onPlayAgain,
                    onClose = onClose,
                    modifier = Modifier.align(Alignment.Center),
                )
            }

            moment != null -> {
                var dragDelta by remember(currentIndex) { mutableFloatStateOf(0f) }

                // Full-bleed video frame with tap-to-open-full-video and horizontal swipe navigation.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .semantics {
                            contentDescription = "Open full video ${moment.title}"
                            customActions = buildList {
                                if (canGoNext) add(CustomAccessibilityAction("Next moment") { onNext(); true })
                                if (canGoPrevious) add(CustomAccessibilityAction("Previous moment") { onPrevious(); true })
                            }
                        }
                        .pointerInput(moment) {
                            detectTapGestures(onTap = { onOpenVideo(moment) })
                        }
                        .pointerInput(currentIndex, total) {
                            detectHorizontalDragGestures(
                                onDragStart = { dragDelta = 0f },
                                onHorizontalDrag = { _, dragAmount -> dragDelta += dragAmount },
                                onDragEnd = {
                                    when {
                                        dragDelta <= -swipeThresholdPx && canGoNext -> onNext()
                                        dragDelta >= swipeThresholdPx && canGoPrevious -> onPrevious()
                                    }
                                    dragDelta = 0f
                                },
                                onDragCancel = { dragDelta = 0f },
                            )
                        },
                ) {
                    videoSurface(Modifier.fillMaxSize())
                }

                // Subtle top and bottom scrims so text and icons stay legible over bright frames.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(128.dp)
                        .align(Alignment.TopCenter)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    NightContainerLowest.copy(alpha = 0.80f),
                                    NightContainerLowest.copy(alpha = 0.35f),
                                    Color.Transparent,
                                ),
                            ),
                        ),
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(256.dp)
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    NightContainerLowest.copy(alpha = 0.50f),
                                    NightContainerLowest.copy(alpha = 0.90f),
                                ),
                            ),
                        ),
                )

                // Top bar: Close on the left, tabular "8 of 37" counter on the right.
                TopReelBar(
                    counterText = "${currentIndex + 1} of $total",
                    counterDescription = "Moment ${currentIndex + 1} of $total",
                    onClose = onClose,
                    modifier = Modifier.align(Alignment.TopCenter),
                )

                // Bottom overlay: spoken word, video title, controls row, tap cue.
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = PageMargin)
                        .padding(bottom = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (reducedMotion) {
                        ReelPhraseAndTitle(moment = moment)
                    } else {
                        AnimatedContent(
                            targetState = moment,
                            transitionSpec = {
                                fadeIn(ChayaMotion.tweenShort()) togetherWith fadeOut(ChayaMotion.tweenShort())
                            },
                            label = "reelMomentText",
                        ) { shown ->
                            ReelPhraseAndTitle(moment = shown)
                        }
                    }

                    Spacer(Modifier.height(20.dp))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TouchTargetCircleButton(
                            onClick = onPrevious,
                            visualSize = 40.dp,
                            containerColor = Color.Transparent,
                            contentColor = MaterialTheme.colorScheme.onSurface.copy(
                                alpha = if (canGoPrevious) 0.75f else 0.25f,
                            ),
                            enabled = canGoPrevious,
                            contentDescription = "Previous moment",
                        ) {
                            Icon(
                                imageVector = ChayaIcons.ChevronRight,
                                contentDescription = null,
                                modifier = Modifier
                                    .size(24.dp)
                                    .graphicsLayer { scaleX = -1f },
                            )
                        }

                        TouchTargetCircleButton(
                            onClick = onTogglePlayPause,
                            visualSize = 52.dp,
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            modifier = Modifier.pressScale(),
                        ) {
                            Icon(
                                imageVector = if (isPlaying) ChayaIcons.Pause else ChayaIcons.Play,
                                contentDescription = null,
                                modifier = Modifier.size(26.dp),
                            )
                        }

                        TouchTargetCircleButton(
                            onClick = onNext,
                            visualSize = 40.dp,
                            containerColor = Color.Transparent,
                            contentColor = MaterialTheme.colorScheme.onSurface.copy(
                                alpha = if (canGoNext) 0.75f else 0.25f,
                            ),
                            enabled = canGoNext,
                            contentDescription = "Next moment",
                        ) {
                            Icon(
                                imageVector = ChayaIcons.ChevronRight,
                                contentDescription = null,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }

                    Spacer(Modifier.height(16.dp))

                    Text(
                        text = "Tap video to open full video",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }

                // 3dp warm amber progress hairline along the bottom edge.
                val targetProgress = ((currentIndex + 1).toFloat() / total.toFloat()).coerceIn(0f, 1f)
                val progress by animateFloatAsState(
                    targetValue = targetProgress,
                    animationSpec = ChayaMotion.tweenStandard(),
                    label = "reelProgress",
                )
                val shownProgress = if (reducedMotion) targetProgress else progress
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.15f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(shownProgress)
                            .background(signalColor),
                    )
                }
            }
        }
    }
}

@Composable
private fun TopReelBar(
    counterText: String?,
    counterDescription: String?,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = PageMargin, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TouchTargetCircleButton(
            onClick = onClose,
            visualSize = 48.dp,
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurface,
            contentDescription = "Close",
        ) {
            Icon(
                imageVector = ChayaIcons.Close,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
            )
        }
        if (counterText != null) {
            Text(
                text = counterText,
                style = MaterialTheme.typography.labelMedium.tabular,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .politeLiveRegion()
                    .semantics {
                        if (counterDescription != null) contentDescription = counterDescription
                    },
            )
        }
    }
}

@Composable
private fun ReelPhraseAndTitle(moment: SupercutMoment) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = moment.phrase,
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = moment.title,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun EmptyReelState(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = PageMargin),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(
            imageVector = ChayaIcons.Captions,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(32.dp),
        )
        Text(
            text = "No playable moments found.",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Button(
            onClick = onClose,
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ),
            modifier = Modifier.defaultMinSize(minHeight = MinTouchTarget),
        ) {
            Text(text = "Close", style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun FinishedReelState(
    total: Int,
    onPlayAgain: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = if (total == 1) "Played 1 moment" else "Played all $total moments"
    Column(
        modifier = modifier.padding(horizontal = PageMargin),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = onPlayAgain,
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier.defaultMinSize(minHeight = MinTouchTarget),
            ) {
                Text(text = "Play again", style = MaterialTheme.typography.labelLarge)
            }
            TextButton(
                onClick = onClose,
                modifier = Modifier.defaultMinSize(minHeight = MinTouchTarget),
            ) {
                Text(
                    text = "Close",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
