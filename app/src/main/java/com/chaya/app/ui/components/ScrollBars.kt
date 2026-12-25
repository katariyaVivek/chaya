package com.chaya.app.ui.components

import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import com.chaya.app.ui.theme.ChayaMotion
import com.chaya.app.ui.theme.LocalReducedMotion
import kotlin.math.abs
import kotlin.math.roundToInt

/** Distances are measured from the last turning point, never from a moving content viewport. */
internal class ScrollBars(private val threshold: Float) {
    var hidden by mutableStateOf(false)
        private set
    private var anchor = 0f

    fun start(y: Float) {
        anchor = y
    }

    fun drag(y: Float, canHide: Boolean) {
        if (hidden) {
            anchor = minOf(anchor, y)
            // Filter tiny finger tremors but start returning well before a full downward drag.
            if (y - anchor >= threshold / 4f) {
                hidden = false
                anchor = y
            }
        } else {
            anchor = maxOf(anchor, y)
            if (canHide && anchor - y >= threshold) {
                hidden = true
                anchor = y
            }
        }
    }

    @Composable
    fun visibleFraction(): State<Float> {
        if (LocalReducedMotion.current) {
            return remember(this) { derivedStateOf { if (hidden) 0f else 1f } }
        }
        return animateFloatAsState(
            targetValue = if (hidden) 0f else 1f,
            animationSpec = if (hidden) tween(420, easing = ChayaMotion.EasingExit)
                else tween(ChayaMotion.DurationMedium, easing = LinearOutSlowInEasing),
            label = "scrollBars"
        )
    }
}

/** Attach before the moving layout. Observe the drag without consuming WebView or lazy list input. */
internal fun Modifier.trackScrollBars(bars: ScrollBars, canScrollForward: () -> Boolean) =
    pointerInput(bars) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val canHide = canScrollForward()
            bars.start(down.position.y)
            var vertical = false
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                if (!change.pressed || change.id != down.id) break
                if (!vertical) {
                    val delta = change.position - down.position
                    if (delta.getDistance() < viewConfiguration.touchSlop) continue
                    if (abs(delta.x) >= abs(delta.y)) break
                    vertical = true
                }
                bars.drag(change.position.y, canHide)
            }
        }
    }

/** Slide full-size controls out of a shrinking slot. Both edges read the same clock during layout. */
internal fun Modifier.slidingBar(fraction: State<Float>, bottom: Boolean = false) =
    clipToBounds().layout { measurable, constraints ->
        val bar = measurable.measure(constraints)
        val height = (bar.height * fraction.value).roundToInt()
        layout(bar.width, height) {
            bar.placeWithLayer(0, if (bottom) 0 else height - bar.height)
        }
    }
