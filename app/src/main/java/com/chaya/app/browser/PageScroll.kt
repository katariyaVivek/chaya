package com.chaya.app.browser

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import com.chaya.app.ui.components.ScrollBars
import kotlin.math.roundToInt

/** A taller viewport can clamp scrollY at the end. Only a real reversal or reaching the top reveals the bars. */
internal fun ScrollBars.pageScrolled(y: Int, oldY: Int, atEnd: Boolean) {
    if (y > oldY || !atEnd || y <= 0) scroll((y - oldY).toFloat())
}

/**
 * Give Chromium the expanded viewport once, then move a clipped window over it. Resizing WebView
 * on every animation frame makes pages with viewport-relative heights lay themselves out repeatedly.
 * Once open, both bars leave fixed website headers and footers fully reachable.
 */
internal fun Modifier.pageViewport(padding: PaddingValues, fraction: State<Float>) =
    layout { measurable, constraints ->
        val shown = fraction.value
        val top = (padding.calculateTopPadding().toPx() * shown).roundToInt()
        val bottom = padding.calculateBottomPadding().roundToPx()
        val height = if (shown < 1f) constraints.maxHeight else (constraints.maxHeight - top - bottom).coerceAtLeast(0)
        val page = measurable.measure(Constraints.fixed(constraints.maxWidth, height))
        layout(constraints.maxWidth, constraints.maxHeight) { page.place(0, top) }
    }

internal fun Modifier.pageBar(fraction: State<Float>, bottom: Boolean = false) = graphicsLayer {
    translationY = (1f - fraction.value) * size.height * (if (bottom) 1 else -1)
}
