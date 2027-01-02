package com.chaya.app.ui.player

import androidx.compose.ui.graphics.Color

/**
 * Shared contrast tokens for translucent player seek tracks, gesture indicators, and full-screen bar scrims.
 * Every value is verified by `PlayerOverlayContrastTest` against WCAG 2.2 AA (4.5:1 text, 3.0:1 non-text).
 */
internal object PlayerOverlayTokens {
    /** Unplayed seek track white alpha when seeking is enabled (4.84:1–5.00:1 on dark surfaces, 3.77:1 on scrim/white). */
    const val SEEK_TRACK_UNPLAYED_ALPHA: Float = 0.48f

    /** Unplayed kept-segment white alpha on [CutTrack] (high-contrast bright kept track, softer than played NightInk). */
    const val SEEK_TRACK_CUT_KEPT_UNPLAYED_ALPHA: Float = 0.65f

    /** Unplayed seek track white alpha while duration is unknown / disabled (3.07:1–3.21:1 on dark surfaces). */
    const val SEEK_TRACK_DISABLED_ALPHA: Float = 0.35f

    /** Dark scrim alpha for double-tap [SeekStreakBubble] and press-and-hold [HoldPill] (7.10:1 NightInk over white). */
    const val GESTURE_OVERLAY_SCRIM_ALPHA: Float = 0.68f

    /** Minimum black scrim alpha behind text and seek rows in [FullScreenTopBar] and [SlimControls] (4.98:1 NightMuted, 9.40:1 NightInk over white). */
    const val FULLSCREEN_BAR_SCRIM_FLOOR_ALPHA: Float = 0.75f

    /** Peak black scrim alpha at the outer screen edge of [FullScreenTopBar] and [SlimControls]. */
    const val FULLSCREEN_BAR_SCRIM_EDGE_ALPHA: Float = 0.85f

    /** Normalized stop where [FullScreenTopBar] begins fading to transparent below its text rows. */
    const val TOP_BAR_SCRIM_FADE_START: Float = 0.84f

    /** Normalized stop where [SlimControls] finishes fading in above its seek and button rows. */
    const val BOTTOM_BAR_SCRIM_FADE_END: Float = 0.18f

    val seekTrackUnplayed: Color = Color.White.copy(alpha = SEEK_TRACK_UNPLAYED_ALPHA)
    val seekTrackCutKeptUnplayed: Color = Color.White.copy(alpha = SEEK_TRACK_CUT_KEPT_UNPLAYED_ALPHA)
    val seekTrackDisabled: Color = Color.White.copy(alpha = SEEK_TRACK_DISABLED_ALPHA)
    val gestureOverlayScrim: Color = Color.Black.copy(alpha = GESTURE_OVERLAY_SCRIM_ALPHA)

    val fullScreenTopBarScrimStops: Array<Pair<Float, Color>> = arrayOf(
        0.0f to Color.Black.copy(alpha = FULLSCREEN_BAR_SCRIM_EDGE_ALPHA),
        TOP_BAR_SCRIM_FADE_START to Color.Black.copy(alpha = FULLSCREEN_BAR_SCRIM_FLOOR_ALPHA),
        1.0f to Color.Transparent,
    )

    val slimControlsScrimStops: Array<Pair<Float, Color>> = arrayOf(
        0.0f to Color.Transparent,
        BOTTOM_BAR_SCRIM_FADE_END to Color.Black.copy(alpha = FULLSCREEN_BAR_SCRIM_FLOOR_ALPHA),
        1.0f to Color.Black.copy(alpha = FULLSCREEN_BAR_SCRIM_EDGE_ALPHA),
    )

    /** Linearly interpolates the black scrim alpha of [stops] at normalized vertical position [fraction] in 0..1. */
    fun scrimAlphaAt(stops: Array<Pair<Float, Color>>, fraction: Float): Float {
        val y = fraction.coerceIn(0f, 1f)
        if (y <= stops.first().first) return stops.first().second.alpha
        if (y >= stops.last().first) return stops.last().second.alpha
        for (i in 0 until stops.lastIndex) {
            val (startPos, startColor) = stops[i]
            val (endPos, endColor) = stops[i + 1]
            if (y in startPos..endPos) {
                val span = endPos - startPos
                if (span <= 0f) return endColor.alpha
                val t = (y - startPos) / span
                return startColor.alpha + (endColor.alpha - startColor.alpha) * t
            }
        }
        return stops.last().second.alpha
    }
}
