package com.chaya.app.ui.navigation

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import com.chaya.app.ui.theme.ChayaMotion
import com.chaya.app.ui.theme.LocalReducedMotion
import kotlin.math.roundToInt

/**
 * A saved video's picture, carried from the card it was tapped on to the player and back, so it opens where the hand
 * was instead of being swapped for another screen. Only between those two: Home and the Library may show the same
 * video, and going from one to the other its picture stays put.
 */
internal class CoverFlight @OptIn(ExperimentalSharedTransitionApi::class) constructor(
    val shared: SharedTransitionScope,
    val screen: AnimatedVisibilityScope,
    /** The screen whose cards these are: a card's own, and in the player the one it was opened from. */
    val from: String?,
)

/** Null where nothing is carried: a screen drawn on its own, in tests. */
internal val LocalCoverFlight = staticCompositionLocalOf<CoverFlight?> { null }

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun CoverFlights(content: @Composable SharedTransitionScope.() -> Unit) = SharedTransitionLayout { content() }

/** Inside it, the pictures of saved videos ([sharedCover]) belong to the screen [from]. */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun SharedTransitionScope.CoversOf(from: String?, screen: AnimatedVisibilityScope, content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalCoverFlight provides CoverFlight(this, screen, from), content = content)

/**
 * As wide as there is room and [shape] times as wide as tall, but on its way, whatever size it is given then:
 * `aspectRatio` keeps its shape even against that, so the picture did not line up with the one it was becoming.
 */
internal fun Modifier.coverShape(shape: () -> Float): Modifier =
    fillMaxWidth().layout { measurable, constraints ->
        val height = constraints.constrainHeight((constraints.maxWidth / shape()).roundToInt())
        val placeable = measurable.measure(Constraints.fixed(constraints.maxWidth, height))
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }

/** Which pictures are one picture: the same video's, on the card tapped and in the player it opened. */
internal data class CoverKey(val taskId: Long, val from: String)

/**
 * Marks the picture of the saved video [taskId]; put it before what gives the picture its size. On its way the picture is
 * laid out anew at each size, not drawn at one size and stretched, which stretched its corners and badge with it. The
 * one arriving is whole from the start, under the one leaving, which fades: both half clear showed the page through them.
 * [corners] are those of the card it is on, which it has on the way too.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun Modifier.sharedCover(taskId: Long, corners: Dp = 14.dp): Modifier {
    val flight = LocalCoverFlight.current ?: return this
    val from = flight.from ?: return this
    if (LocalReducedMotion.current) return this
    val leaving = flight.screen.transition.targetState == EnterExitState.PostExit
    return with(flight.shared) {
        this@sharedCover.sharedBounds(
            sharedContentState = rememberSharedContentState(CoverKey(taskId, from)),
            animatedVisibilityScope = flight.screen,
            enter = EnterTransition.None,
            exit = fadeOut(tween(ChayaMotion.DurationShort)),
            boundsTransform = { _, _ -> tween(ChayaMotion.DurationTravel, easing = ChayaMotion.EasingTravel) },
            resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds,
            zIndexInOverlay = if (leaving) 1f else 0f,
            clipInOverlayDuringTransition = OverlayClip(RoundedCornerShape(corners)),
        )
    }
}
