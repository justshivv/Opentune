package com.opentune.ui.player

import android.animation.ValueAnimator
import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.sin

/**
 * A draw-phase clock that freezes in place while paused, hidden or animations are disabled.
 * It moves on every frame, or for a slow drift only every [stepMs].
 */
@Composable
internal fun rememberEchoPhase(running: Boolean, periodMillis: Int, stepMs: Long = 0L): State<Float> {
    val phase = remember { mutableFloatStateOf(0f) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(running, periodMillis, lifecycle, stepMs) {
        if (!running) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var previous = 0L
            while (currentCoroutineContext().isActive && ValueAnimator.areAnimatorsEnabled()) {
                val durationScale = currentCoroutineContext()[MotionDurationScale]?.scaleFactor ?: 1f
                if (durationScale <= 0f) break
                val now = if (stepMs > 0) com.opentune.ui.components.driftFrame(stepMs) else withFrameNanos { it }
                if (previous != 0L) {
                    val elapsed = ((now - previous) / 1_000_000f).coerceIn(0f, 50f + stepMs)
                    phase.floatValue = (phase.floatValue + elapsed / (periodMillis * durationScale)) % 1f
                }
                previous = now
            }
        }
    }
    return phase
}

/**
 * Adapted from Echo Music's GLOW_ANIMATED in MiniPlayer.kt (GPL-3.0).
 * Source and revision: THIRD_PARTY_NOTICES.md. Uses OpenTune's palette and
 * light/dark surface to retain readable controls, without image blur passes.
 */
@Composable
internal fun EchoGlowBackground(
    running: Boolean,
    modifier: Modifier = Modifier,
    /**
     * The lights' colours, the cover's own where known; the scheme's otherwise. Read while
     * drawing, so they can ease to a new song's without composing this again.
     */
    lights: (() -> List<Color>)? = null,
    /** What they glow over, read while drawing too. */
    base: (() -> Color)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val fallback = listOf(scheme.primary, scheme.tertiary, scheme.secondary, scheme.inversePrimary)
    // A slow turn, so the light drifts rather than sweeps.
    val phase = rememberEchoPhase(running, 32_000, backdropStepMs(smoothBackdrop()))
    val strength = if (scheme.surface.luminance() > 0.5f) 0.25f else 0.55f
    Canvas(modifier) {
        val colors = lights?.invoke()?.takeIf { it.isNotEmpty() } ?: fallback
        val p = phase.value
        fun color(index: Int): Color {
            val at = index + p * colors.size
            val start = floor(at).toInt()
            return lerp(colors[start % colors.size], colors[(start + 1) % colors.size], at - start)
        }
        fun oscillate(min: Float, max: Float, offset: Float): Float =
            min + (max - min) * ((sin(2f * PI.toFloat() * (p + offset)) + 1f) / 2f)
        drawRect(base?.invoke() ?: scheme.surface)
        // Soft falloffs in their own colour: a straight fade to transparent black left a dark rim.
        drawRect(Brush.radialGradient(
            *com.opentune.ui.components.glowStops(color(0), strength, shape = 1.6f),
            center = Offset(size.width * oscillate(0f, 1f, 0f), size.height * oscillate(0f, 0.5f, 0.1f)),
            radius = size.width.coerceAtLeast(1f) * 1.2f,
        ))
        drawRect(Brush.radialGradient(
            *com.opentune.ui.components.glowStops(color(1), strength * 0.875f, shape = 1.6f),
            center = Offset(size.width * oscillate(1f, 0f, 0.2f), size.height * oscillate(0.5f, 1f, 0.3f)),
            radius = size.width.coerceAtLeast(1f),
        ))
        // A third, fainter light low down, out of step with the others, so the glow never sits still in one shape.
        drawRect(Brush.radialGradient(
            *com.opentune.ui.components.glowStops(color(2), strength * 0.6f, shape = 1.8f),
            center = Offset(size.width * oscillate(0.15f, 0.85f, 0.55f), size.height * oscillate(0.7f, 1.05f, 0.8f)),
            radius = size.width.coerceAtLeast(1f) * 0.9f,
        ))
        with(com.opentune.ui.components.Dither) { drawDither() }
    }
}
