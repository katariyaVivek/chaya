package com.chaya.app.ui.components

import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import com.chaya.app.ui.theme.LocalReducedMotion
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** What the mark follows: nothing, a download whose size is known, one whose size is not, or one paused. */
enum class MarkMode { IDLE, SAVING, UNKNOWN, PAUSED }

/** [p] is how far the downloads are, 0 to 1. */
data class MarkState(val mode: MarkMode, val p: Float) {
    companion object {
        val Rest = MarkState(MarkMode.IDLE, 1f)
    }
}

/** The line from [x0] to [x1] with its wave at [phase] and [swell], and the twin [k] of its way out from the sun. */
internal data class MarkPose(val x0: Double, val x1: Double, val phase: Double, val swell: Double, val k: Double)

/**
 * The mark's motion, as `desktop/design/chaya-mark.js` has it: the line draws across the sun as a download goes, and the
 * twin, waiting tucked behind the sun, slides out as the copy arrives. Pure functions of time (seconds); its numbers are
 * [MarkGeometry]'s, written from that file, and `ChayaMarkTest` holds the two to the same frames.
 */
internal object MarkMotion {
    val Rest = MarkPose(MarkGeometry.LINE_X0, MarkGeometry.LINE_X1, 0.0, MarkGeometry.LINE_SWELL, 1.0)
    private const val SUN_LEFT = MarkGeometry.SUN_X - MarkGeometry.SUN_R
    private const val SUN_RIGHT = MarkGeometry.SUN_X + MarkGeometry.SUN_R
    private const val TURN = 2 * PI

    private fun lerp(a: Double, b: Double, k: Double) = a + (b - a) * k
    private fun easeOut(k: Double) = 1 - (1 - k.coerceIn(0.0, 1.0)).pow(3)
    private fun easeInOut(k: Double) = k.coerceIn(0.0, 1.0).let { if (it < 0.5) 4 * it * it * it else 1 - (-2 * it + 2).pow(3) / 2 }
    private fun wrap(phase: Double) = ((phase % TURN) + TURN) % TURN

    /** Three quarters of a download cross the sun; the last crosses the twin as it arrives. */
    fun lineEnd(p: Double): Double =
        if (p < 0.75) lerp(SUN_LEFT - 2, SUN_RIGHT, p / 0.75) else lerp(SUN_RIGHT, MarkGeometry.LINE_X1, (p - 0.75) / 0.25)

    fun target(state: MarkState, t: Double, held: MarkPose = Rest): MarkPose {
        val p = state.p.toDouble().coerceIn(0.0, 1.0)
        return when (state.mode) {
            MarkMode.IDLE -> Rest
            MarkMode.SAVING, MarkMode.PAUSED -> MarkPose(
                x0 = MarkGeometry.LINE_X0,
                x1 = lineEnd(p),
                phase = if (state.mode == MarkMode.PAUSED) held.phase else wrap(MarkGeometry.SPEED * t),
                swell = MarkGeometry.LIVE_SWELL,
                k = lerp(MarkGeometry.TUCK, 1.0, easeInOut(p)),
            )
            MarkMode.UNKNOWN -> {
                val pass = (t / MarkGeometry.STREAM_PASS) % 1
                val c = lerp(SUN_LEFT - MarkGeometry.STREAM_DASH, SUN_RIGHT + 6, pass)
                val k = MarkGeometry.TUCK + MarkGeometry.BREATHE * (0.5 - 0.5 * cos(pass * TURN))
                MarkPose(c, c + MarkGeometry.STREAM_DASH, wrap(MarkGeometry.SPEED * t), MarkGeometry.LIVE_SWELL, k)
            }
        }
    }

    /** The pose at [t] on the way from [from], left at [t0], to [state]'s, reached [d] seconds later. */
    fun frame(from: MarkPose, state: MarkState, t0: Double, d: Double, t: Double): MarkPose {
        val goal = target(state, t, from)
        val k = if (d > 0) easeOut((t - t0) / d) else 1.0
        if (k >= 1) return goal
        // The wave closes the gap the short way round
        val lag = wrap(target(state, t0, from).phase - from.phase + PI) - PI
        return MarkPose(
            lerp(from.x0, goal.x0, k), lerp(from.x1, goal.x1, k), goal.phase - lag * (1 - k), lerp(from.swell, goal.swell, k), lerp(from.k, goal.k, k),
        )
    }

    /** The line's points; none when there is nothing to draw. */
    fun line(pose: MarkPose): List<Pair<Double, Double>> {
        val a = max(MarkGeometry.LINE_X0, pose.x0)
        val b = min(MarkGeometry.LINE_X1, pose.x1)
        if (b - a <= 0.5) return emptyList()
        val span = MarkGeometry.LINE_X1 - MarkGeometry.LINE_X0
        val n = max(2, ((b - a) * MarkGeometry.LINE_SAMPLES / span).roundToInt())
        return List(n + 1) { i ->
            val x = a + (b - a) * i / n
            val taper = sin(PI * (x - MarkGeometry.LINE_X0) / span)
            x to MarkGeometry.LINE_Y + pose.swell * taper * sin(MarkGeometry.LINE_WAVE * x - pose.phase)
        }
    }
}

/** Chaya's two suns, following the downloads. Says nothing itself: what it stands on says what it means. */
@Composable
fun ChayaMark(state: MarkState, modifier: Modifier = Modifier) {
    var pose by remember { mutableStateOf(MarkMotion.target(state, 0.0)) }
    var mode by remember { mutableStateOf(state.mode) }
    val still = LocalReducedMotion.current
    LaunchedEffect(state, still) {
        if (still) {
            pose = MarkMotion.target(state, 0.0)
            return@LaunchedEffect
        }
        val from = pose
        val d = if (mode == state.mode) MarkGeometry.STEP else if (state.mode == MarkMode.IDLE) MarkGeometry.SAVED else MarkGeometry.CHANGE
        mode = state.mode
        if (from != MarkMotion.target(state, 0.0, from)) {
            val t0 = withFrameNanos { it / NANOS }
            do {
                val t = withFrameNanos { it / NANOS }
                pose = MarkMotion.frame(from, state, t0, d, t)
            } while (t - t0 < d)
        }
        // At rest, or paused, nothing runs
        if (state.mode == MarkMode.SAVING || state.mode == MarkMode.UNKNOWN) {
            while (true) withInfiniteAnimationFrameNanos { pose = MarkMotion.target(state, it / NANOS) }
        }
    }
    Canvas(modifier) { drawMark(pose) }
}

private const val NANOS = 1_000_000_000.0
private val Light = Color(MarkGeometry.LIGHT)
private val Shadow = Color(MarkGeometry.SHADOW)

private fun DrawScope.drawMark(pose: MarkPose) {
    val path = Path()
    MarkMotion.line(pose).forEachIndexed { i, (x, y) ->
        if (i == 0) path.moveTo(x.toFloat(), y.toFloat()) else path.lineTo(x.toFloat(), y.toFloat())
    }
    val sun = Offset(MarkGeometry.SUN_X.toFloat(), MarkGeometry.SUN_Y.toFloat())
    val twin = Offset((MarkGeometry.SUN_X + MarkGeometry.TWIN_DX * pose.k).toFloat(), (MarkGeometry.SUN_Y + MarkGeometry.TWIN_DY * pose.k).toFloat())
    drawIntoCanvas { canvas ->
        // On a layer of its own, so the line and the ring of space are cut out of the suns and not of what is behind
        canvas.saveLayer(Rect(Offset.Zero, size), Paint())
        scale(size.minDimension / MarkGeometry.BOX.toFloat(), pivot = Offset.Zero) {
            drawCircle(Shadow, MarkGeometry.TWIN_R.toFloat(), twin)
            drawCircle(Color.Black, (MarkGeometry.SUN_R + MarkGeometry.RING).toFloat(), sun, blendMode = BlendMode.Clear)
            drawCircle(Light, MarkGeometry.SUN_R.toFloat(), sun)
            drawPath(path, Color.Black, style = Stroke(MarkGeometry.LINE_GAP.toFloat(), cap = StrokeCap.Round), blendMode = BlendMode.Clear)
        }
        canvas.restore()
    }
}
