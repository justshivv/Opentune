package com.opentune.ui.components

import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlinx.coroutines.delay

/**
 * Small snowflakes drifting down over the page. They fall for [SNOW_SECONDS] each time a page
 * comes up ([page]) or the app is opened again, thin out and stop: snow that never ended would
 * keep the phone drawing for as long as the app is open. Thirty frames a second is plenty for
 * something this slow, only this layer is drawn again, and it takes no touches.
 */
@Composable
internal fun Snowfall(page: Any?, dark: Boolean, modifier: Modifier = Modifier) {
    // Seconds of falling so far, and how thick the snow is, 0 to 1; both read only as it's drawn.
    var fallen by remember { mutableFloatStateOf(0f) }
    var thick by remember { mutableFloatStateOf(0f) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(page, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val first = withInfiniteAnimationFrameNanos { it }
            var last = first
            while (true) {
                val now = withInfiniteAnimationFrameNanos { it }
                val step = ((now - last) / 1e9f).coerceIn(0f, 0.1f)
                last = now
                val left = SNOW_SECONDS - (now - first) / 1e9f
                if (left <= 0f) break
                // A change of tab carries on the snow already falling.
                fallen += step
                thick = minOf(thick + step / FADE_IN, left / FADE_OUT, 1f)
                delay(FRAME_MS)
            }
            thick = 0f
        }
    }
    val flakes = remember { snowflakes() }
    val colour = if (dark) Color.White else Color(0xFF7FA6CF)
    Canvas(modifier.fillMaxSize()) { snowfall(flakes, fallen, thick, colour) }
}

internal class Flake(val x: Float, val y: Float, val depth: Float, val phase: Float, val arms: Boolean)

internal fun snowflakes(): List<Flake> = Random(7).let { r ->
    List(FLAKES) { i -> Flake(r.nextFloat(), (i + r.nextFloat()) / FLAKES, 0.35f + 0.65f * r.nextFloat(), r.nextFloat() * 6.28f, i % 3 == 0) }
}

/** The flakes after falling for [t] seconds, [on] thick (0 to 1). */
internal fun DrawScope.snowfall(flakes: List<Flake>, t: Float, on: Float, colour: Color) {
    if (on <= 0f) return
    val margin = 8f * density
    val span = size.height + margin * 2f
    flakes.forEach { f ->
        val x = f.x * size.width + sin(t * 0.6f + f.phase) * 14f * f.depth * density
        val y = (f.y * span + (16f + 26f * f.depth) * density * t) % span - margin
        val alpha = on * (0.25f + 0.45f * f.depth)
        if (f.arms) {
            val r = (2.2f + 2.4f * f.depth) * density
            val turn = f.phase + t * 0.4f
            for (i in 0 until 3) {
                val a = turn + i * 1.0472f
                val dx = r * cos(a)
                val dy = r * sin(a)
                drawLine(colour, Offset(x - dx, y - dy), Offset(x + dx, y + dy), strokeWidth = 0.9f * density, cap = StrokeCap.Round, alpha = alpha)
            }
        } else {
            drawCircle(colour, (0.8f + 1.2f * f.depth) * density, Offset(x, y), alpha = alpha)
        }
    }
}

private const val FLAKES = 26
/** How long a shower lasts. */
private const val SNOW_SECONDS = 30f
private const val FADE_IN = 1.5f
private const val FADE_OUT = 5f
private const val FRAME_MS = 28L
