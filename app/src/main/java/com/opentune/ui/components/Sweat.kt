package com.opentune.ui.components

import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay

/**
 * Sweat in the top right corner outside winter: drops fly off the account button and a couple run
 * down its side and drip, then it's dry for a while before the next. Nothing is drawn between, so
 * it costs the phone nothing then. With [still] two drops just sit on the button. A picture only:
 * taps go through to what's under it. Its canvas goes in the corner, under the status bar.
 */
@Composable
internal fun Sweat(still: Boolean, modifier: Modifier = Modifier) {
    // Seconds into the sweat; dry from [DRY] on.
    var t by remember { mutableFloatStateOf(DRY) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(still, lifecycle) {
        t = DRY
        if (still) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(FIRST_MS)
            while (true) {
                val first = withInfiniteAnimationFrameNanos { it }
                do {
                    t = minOf(withInfiniteAnimationFrameNanos { (it - first) / 1e9f }, DRY)
                } while (t < DRY)
                delay(SWEAT_EVERY_MS)
            }
        }
    }
    val drop = remember { sweatDrop() }
    Canvas(modifier.size(SWEAT_WIDTH, SWEAT_HEIGHT)) {
        // The button is in the other corner where the language runs right to left.
        scale(if (layoutDirection == LayoutDirection.Rtl) -1f else 1f, 1f) { if (still) stillSweat(drop) else sweat(drop, t) }
    }
}

/** The sweat [t] seconds in, in dp from the canvas's top left. */
internal fun DrawScope.sweat(drop: Path, t: Float) {
    if (t <= 0f || t >= DRY) return
    val dp = density
    withTransform({ scale(dp, dp, Offset.Zero) }) {
        // Off the top left of the button, two bursts of three, thrown out and falling back.
        for (burst in 0..1) for (i in 0..2) {
            val p = (t - burst * 1.2f - i * 0.07f) / 0.95f
            if (p <= 0f || p >= 1f) continue
            val a = (184f + 27f * i) * RAD
            val out = (26f + 5f * i) * p
            val x = BUTTON.x + cos(a) * (ROUND + out)
            val y = BUTTON.y + sin(a) * (ROUND + out) + 30f * p * p
            // The tip trails behind the way it's going.
            val way = kotlin.math.atan2(sin(a) * out + 60f * p * p, cos(a) * out + 0.001f)
            bead(drop, x, y, (4.8f - 0.5f * i) * minOf(p * 6f, 1f), way / RAD - 90f, minOf((1f - p) * 3f, 1f))
        }
        trickle(drop, t - 0.5f, from = -48f, to = 84f, r = 3.9f)
        trickle(drop, t - 1.7f, from = 214f, to = 98f, r = 3.3f)
    }
}

/** One drop that swells on the button's edge, runs down round it in fits and starts, and drips. */
private fun DrawScope.trickle(drop: Path, t: Float, from: Float, to: Float, r: Float) {
    if (t <= 0f) return
    val run = ((t - SWELL) / RUN).coerceIn(0f, 1f)
    // Slow to let go, quick down the side, and a catch half way.
    val eased = run * run * (3f - 2f * run)
    val along = eased + 0.045f * sin(eased * 4f * PI)
    val a = (from + (to - from) * along) * RAD
    val fall = (t - SWELL - RUN) / FALL
    if (fall >= 1f) return
    val dropped = if (fall > 0f) 74f * fall * fall else 0f
    val grown = minOf(t / SWELL, 1f)
    // Lying along the edge while it runs, upright once it hangs and falls.
    val upright = smoothstep(0.75f, 1f, run)
    val lean = (if (to > from) a / RAD else a / RAD - 180f) * (1f - upright)
    bead(drop, BUTTON.x + cos(a) * (ROUND + 1f), BUTTON.y + sin(a) * (ROUND + 1f) + dropped, r * grown, lean, if (fall > 0f) 1f - fall * fall else 1f)
}

private fun DrawScope.stillSweat(drop: Path) {
    val dp = density
    withTransform({ scale(dp, dp, Offset.Zero) }) {
        bead(drop, BUTTON.x - ROUND - 2f, BUTTON.y - 12f, 4f, 0f, 1f)
        bead(drop, BUTTON.x - ROUND + 4f, BUTTON.y + 15f, 3f, 0f, 1f)
    }
}

/** A drop of radius [r] at ([x], [y]), its tip up, turned by [turn] degrees. */
private fun DrawScope.bead(drop: Path, x: Float, y: Float, r: Float, turn: Float, alpha: Float) {
    if (r <= 0.05f || alpha <= 0f) return
    withTransform({ translate(x, y); rotate(turn, Offset.Zero); scale(r, r, Offset.Zero) }) {
        drawPath(drop, WATER, alpha = alpha)
        drawOval(Color.White, Offset(-0.62f, -0.25f), androidx.compose.ui.geometry.Size(0.42f, 0.72f), alpha = alpha * 0.85f)
    }
}

/** A drop of radius 1 round the origin, its tip at the top. */
internal fun sweatDrop() = Path().apply {
    moveTo(0f, -2f)
    cubicTo(0.28f, -1.25f, 1f, -0.72f, 1f, 0f)
    cubicTo(1f, 0.56f, 0.56f, 1f, 0f, 1f)
    cubicTo(-0.56f, 1f, -1f, 0.56f, -1f, 0f)
    cubicTo(-1f, -0.72f, -0.28f, -1.25f, 0f, -2f)
    close()
}

private val WATER = Brush.verticalGradient(listOf(Color(0xFF9ADCFF), Color(0xFF2F9BF2)), startY = -2f, endY = 1f)
private fun smoothstep(from: Float, to: Float, x: Float): Float = ((x - from) / (to - from)).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }

private const val PI = 3.1415927f
private const val RAD = PI / 180f

internal val SWEAT_WIDTH = 112.dp
internal val SWEAT_HEIGHT = 140.dp
/** The account button's middle on the canvas, and its glass's radius, as [TabPillBar] sets them, in dp. */
private val BUTTON = Offset(72f, 32f)
private const val ROUND = 24f

private const val SWELL = 0.35f
private const val RUN = 1.5f
private const val FALL = 0.65f
/** When the last drop is gone. */
internal const val DRY = 4.3f
private const val FIRST_MS = 1_200L
private const val SWEAT_EVERY_MS = 9_000L
