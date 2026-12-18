package com.chaya.app.browser

import android.content.Context
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import kotlin.math.roundToInt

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

/**
 * Android sends touches relative to this moving host. Keep the gesture in the coordinate system
 * where it began, so sliding the header cannot manufacture a drag or fling in the opposite direction.
 */
internal class PageHost(context: Context) : FrameLayout(context) {
    private var startTop = 0f

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val top = event.rawY - event.y
        if (event.actionMasked == MotionEvent.ACTION_DOWN) startTop = top
        val offset = top - startTop
        if (offset == 0f) return super.dispatchTouchEvent(event)
        event.offsetLocation(0f, offset)
        return try {
            super.dispatchTouchEvent(event)
        } finally {
            event.offsetLocation(0f, -offset)
        }
    }
}
