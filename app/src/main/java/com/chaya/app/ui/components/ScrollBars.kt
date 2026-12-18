package com.chaya.app.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.layout
import com.chaya.app.ui.theme.ChayaMotion
import kotlin.math.roundToInt

/** Positive distance goes further into the page. Ignore small downward jitters, reveal on reversal. */
internal class ScrollBars(private val threshold: Float) : NestedScrollConnection {
    var hidden by mutableStateOf(false)
        private set
    private var travel = 0f

    fun scroll(distance: Float) {
        if (distance < 0f) {
            travel = 0f
            hidden = false
        } else if (!hidden) {
            travel += distance
            if (travel >= threshold) hidden = true
        }
    }

    // Only hide for actual vertical movement. A pull at the top must still bring the controls back.
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        scroll(if (available.y > 0f) -available.y else -consumed.y)
        return Offset.Zero
    }

    @Composable
    fun visibleFraction(): State<Float> = animateFloatAsState(
        if (hidden) 0f else 1f, ChayaMotion.tweenShort(), label = "scrollBars"
    )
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
