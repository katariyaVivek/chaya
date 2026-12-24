package com.chaya.app.ui.navigation

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.chaya.app.ui.theme.ChayaMotion
import com.chaya.app.ui.theme.LocalReducedMotion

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

/** Which pictures are one picture: the same video's, on the card tapped and in the player it opened. */
internal data class CoverKey(val taskId: Long, val from: String)

/** Marks the picture of the saved video [taskId]; put it before what gives the picture its size. */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun Modifier.sharedCover(taskId: Long): Modifier {
    val flight = LocalCoverFlight.current ?: return this
    val from = flight.from ?: return this
    if (LocalReducedMotion.current) return this
    return with(flight.shared) {
        this@sharedCover.sharedBounds(
            sharedContentState = rememberSharedContentState(CoverKey(taskId, from)),
            animatedVisibilityScope = flight.screen,
            enter = fadeIn(tween(ChayaMotion.DurationShort)),
            exit = fadeOut(tween(ChayaMotion.DurationMedium)),
            boundsTransform = { _, _ -> tween(ChayaMotion.DurationMedium, easing = ChayaMotion.EasingStandard) },
            clipInOverlayDuringTransition = OverlayClip(RoundedCornerShape(16.dp)),
        )
    }
}
