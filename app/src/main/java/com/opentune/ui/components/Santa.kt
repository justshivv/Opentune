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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.delay

/**
 * A small Santa over the account button: pops up, waves, then rests and waves again now and
 * then. Between waves nothing is drawn, so he costs the phone nothing. With [still] he just
 * sits there. A picture only: taps go through to the button under him.
 */
@Composable
internal fun Santa(still: Boolean, modifier: Modifier = Modifier) {
    // Seconds into the wave; the first one starts with him popping up.
    var t by remember { mutableFloatStateOf(if (still) REST else 0f) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(still, lifecycle) {
        if (still) { t = REST; return@LaunchedEffect }
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var from = if (t >= REST) POPPED else 0f
            while (true) {
                val first = withInfiniteAnimationFrameNanos { it }
                do {
                    t = minOf(from + withInfiniteAnimationFrameNanos { (it - first) / 1e9f }, REST)
                } while (t < REST)
                delay(WAVE_EVERY_MS)
                from = POPPED
            }
        }
    }
    val hat = remember { Path() }
    Canvas(modifier.size(SANTA_WIDTH, SANTA_HEIGHT)) { santa(hat, t) }
}

/** Santa [t] seconds in, filling the canvas; drawn on a 40 by 32 grid. */
internal fun DrawScope.santa(hat: Path, t: Float) {
    val u = size.width / 40f
    val up = (t / POPPED).coerceIn(0f, 1f).let { v -> val w = v - 1f; 1f + 2.6f * w * w * w + 1.6f * w * w }
    val wave = ((t - POPPED) / (REST - POPPED)).coerceIn(0f, 1f)
    // The wave swells and dies away, so he starts and ends at rest.
    val swing = sin(wave * PI.toFloat()) * sin(wave * 6f * PI.toFloat())
    withTransform({
        scale(u, u, Offset.Zero)
        scale(up, up, Offset(18f, 32f))
        rotate(swing * 4f, Offset(18f, 32f))
    }) {
        // The arm that waves, behind the beard.
        withTransform({ rotate(18f + swing * 26f, Offset(25f, 28f)) }) {
            drawLine(RED, Offset(25f, 28f), Offset(31.5f, 21f), strokeWidth = 5f, cap = StrokeCap.Round)
            drawLine(FUR, Offset(30.6f, 18.9f), Offset(33.6f, 21.7f), strokeWidth = 2.8f, cap = StrokeCap.Round)
            drawCircle(GREEN, 2.9f, Offset(34f, 17.6f))
            drawCircle(GREEN, 1.3f, Offset(31.2f, 16.6f))
        }
        // Beard, then the face over it.
        drawCircle(FUR, 4.6f, Offset(10.6f, 21.4f))
        drawCircle(FUR, 4.6f, Offset(25.4f, 21.4f))
        drawCircle(FUR, 4.8f, Offset(13f, 25.8f))
        drawCircle(FUR, 4.8f, Offset(23f, 25.8f))
        drawCircle(FUR, 5.4f, Offset(18f, 26.4f))
        drawOval(SKIN, Offset(10.4f, 12.4f), Size(15.2f, 12.4f))
        drawCircle(CHEEK, 1.7f, Offset(13f, 20.2f), alpha = 0.75f)
        drawCircle(CHEEK, 1.7f, Offset(23f, 20.2f), alpha = 0.75f)
        // Eyes that shut happily while he waves.
        val shut = wave > 0.2f && wave < 0.62f
        if (shut) {
            drawArc(INK, 180f, 180f, false, Offset(13.7f, 17.2f), Size(2.8f, 2.4f), style = EYE)
            drawArc(INK, 180f, 180f, false, Offset(19.5f, 17.2f), Size(2.8f, 2.4f), style = EYE)
        } else {
            drawCircle(INK, 1.15f, Offset(15.1f, 18.2f))
            drawCircle(INK, 1.15f, Offset(20.9f, 18.2f))
            drawCircle(Color.White, 0.4f, Offset(15.5f, 17.8f))
            drawCircle(Color.White, 0.4f, Offset(21.3f, 17.8f))
        }
        // Moustache and nose.
        withTransform({ rotate(-14f, Offset(14.8f, 22.6f)) }) { drawOval(FUR, Offset(10.9f, 20.9f), Size(7.6f, 3.8f)) }
        withTransform({ rotate(14f, Offset(21.2f, 22.6f)) }) { drawOval(FUR, Offset(17.5f, 20.9f), Size(7.6f, 3.8f)) }
        drawCircle(NOSE, 1.7f, Offset(18f, 20.4f))
        // The hat, its tip flopping over and swinging with him.
        val tip = Offset(7.4f - swing * 1.6f, 7.6f + swing)
        hat.rewind()
        hat.moveTo(9.4f, 14.4f)
        hat.cubicTo(9.6f, 9f, 11f, 3f, 17f, 1.6f)
        hat.cubicTo(22.5f, 1.2f, 26.4f, 7f, 26.8f, 14.4f)
        hat.close()
        drawPath(hat, RED)
        hat.rewind()
        hat.moveTo(18f, 1.6f)
        hat.cubicTo(12f, 0.8f, 8f, 3f, tip.x - 1.6f, tip.y - 0.6f)
        hat.lineTo(tip.x + 1.8f, tip.y + 0.8f)
        hat.cubicTo(10f, 6.4f, 13f, 7.4f, 15f, 8f)
        hat.close()
        drawPath(hat, DEEP_RED)
        drawCircle(FUR, 2.5f, tip)
        drawRoundRect(FUR, Offset(8f, 12.4f), Size(20f, 4.2f), CornerRadius(2.1f))
    }
}

private val RED = Color(0xFFE03131)
private val DEEP_RED = Color(0xFFC92A2A)
private val FUR = Color(0xFFFFFFFF)
private val SKIN = Color(0xFFFFD3AE)
private val CHEEK = Color(0xFFFF9D8A)
private val NOSE = Color(0xFFF2796B)
private val GREEN = Color(0xFF2F9E44)
private val INK = Color(0xFF2B1B17)
private val EYE = androidx.compose.ui.graphics.drawscope.Stroke(0.9f, cap = StrokeCap.Round)

internal val SANTA_WIDTH = 35.dp
internal val SANTA_HEIGHT = 28.dp

/** Popping up takes this long, then he waves until [REST]. */
internal const val POPPED = 0.5f
internal const val REST = 2.9f
private const val WAVE_EVERY_MS = 12_000L
