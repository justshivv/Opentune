package com.opentune.ui.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import com.opentune.data.settings.ReverbLevel
import com.opentune.data.settings.RoomSettings
import com.opentune.data.settings.SoundSettings
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * The moving pictures on Audio Lab's effect cards. Each one draws what
 * its effect actually does to the sound — the orbit at its real period,
 * the clarity curve, the stereo field widening, the room the music
 * stands in — never a decoration that promises more than the DSP gives.
 *
 * Smooth without costing the phone: one clock per card, stepped at
 * about 30 frames a second, read only inside the draw phase so a frame
 * repaints the picture and recomposes nothing. The clock runs only
 * while its card is on screen and its effect is on, and stops dead
 * under Reduce animation, leaving a still, honest picture. Every
 * picture is a bounded handful of lines and dots; nothing allocates
 * per frame beyond the paths it strokes.
 */

/** Seconds for a card's picture, advancing only while [active]. */
@Composable
internal fun rememberEffectClock(active: Boolean): State<Float> {
    val time = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        var last = -1L
        var shown = -1L
        while (true) {
            withFrameMillis { frame ->
                if (last < 0L) last = frame
                // About 30 steps a second is plenty for a picture this
                // size, and half the work of the display's own rate.
                if (frame - shown >= 33L) {
                    shown = frame
                    time.floatValue = (frame - last) / 1000f
                }
            }
        }
    }
    return time
}

/** Whether this card is inside the window, for holding its clock still off screen. */
@Composable
internal fun Modifier.trackEffectVisible(onVisible: (Boolean) -> Unit): Modifier {
    val windowHeight = LocalWindowInfo.current.containerSize.height
    var was by remember { mutableStateOf<Boolean?>(null) }
    return this.onGloballyPositioned { coords ->
        val top = coords.positionInWindow().y
        val visible = top < windowHeight && top + coords.size.height > 0
        if (visible != was) {
            was = visible
            onVisible(visible)
        }
    }
}

private fun DrawScope.dot(at: Offset, radius: Float, color: Color) =
    drawCircle(color, radius, at)

private fun DrawScope.ring(at: Offset, radius: Float, color: Color, width: Float = 1.5f) =
    drawCircle(color, radius, at, style = Stroke(width))

/**
 * Remix as it is set: the waveform travelling at the chosen speed, its
 * reverb tail behind it, the bass standing taller, and — for 8D and 3D —
 * the sound circling the listener at its real period.
 */
@Composable
internal fun RemixPreview(sound: SoundSettings, time: State<Float>, modifier: Modifier = Modifier) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(modifier) {
        val t = time.value
        val midY = size.height * 0.54f
        val bars = 30
        val step = size.width / bars
        val period = when {
            sound.space.periodSeconds > 0f -> sound.space.periodSeconds
            sound.eightD.periodSeconds > 0f -> sound.eightD.periodSeconds
            else -> 0f
        }
        // The waveform, its phase travelling at the remix's own speed.
        for (i in 0 until bars) {
            val x = step * (i + 0.5f)
            val envelope = 0.35f + 0.65f * abs(sin(i * 0.55f + 1.2f))
            val bass = if (i < 7) sound.bassBoost / 1000f * 0.55f else 0f
            val wave = abs(sin(t * 2.4f * sound.speed - i * 0.42f))
            val h = size.height * 0.34f * envelope * (0.35f + 0.65f * wave) * (1f + bass)
            if (sound.reverb != ReverbLevel.OFF) {
                // The room answering behind the note, fainter and later.
                drawLine(
                    tertiary.copy(alpha = 0.35f),
                    Offset(x + step * 0.9f, midY - h * 0.55f),
                    Offset(x + step * 0.9f, midY + h * 0.55f),
                    strokeWidth = step * 0.42f, cap = StrokeCap.Round,
                )
            }
            drawLine(
                primary.copy(alpha = if (sound.isDefault) 0.45f else 0.9f),
                Offset(x, midY - h), Offset(x, midY + h),
                strokeWidth = step * 0.46f, cap = StrokeCap.Round,
            )
        }
        if (period > 0f) {
            // The sound going round the listener, once per real period.
            val centre = Offset(size.width / 2f, midY)
            val rx = size.width * 0.40f
            val ry = size.height * 0.36f
            drawOval(
                faint.copy(alpha = 0.35f),
                topLeft = Offset(centre.x - rx, centre.y - ry),
                size = Size(rx * 2f, ry * 2f),
                style = Stroke(1.2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 7f))),
            )
            val angle = (t / period) * 2f * PI.toFloat()
            val at = Offset(centre.x + sin(angle) * rx, centre.y - cos(angle) * ry)
            dot(centre, 4.5f, faint.copy(alpha = 0.8f))
            dot(at, 11f, tertiary.copy(alpha = 0.25f))
            dot(at, 6f, tertiary)
        }
    }
}

/**
 * Clarity's own curve: firmer bass, the low-mid mud dipped, presence and
 * air lifted — the same shape its filters make, over the flat line it
 * replaces.
 */
@Composable
internal fun ClarityPreview(on: Boolean, time: State<Float>, modifier: Modifier = Modifier) {
    val primary = MaterialTheme.colorScheme.primary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(modifier) {
        val t = time.value
        val left = size.width * 0.07f
        val right = size.width * 0.93f
        val midY = size.height * 0.56f
        val lift = size.height * 0.30f
        // The flat line, dashed: the sound as it was.
        drawLine(
            faint.copy(alpha = 0.45f), Offset(left, midY), Offset(right, midY),
            strokeWidth = 1.4f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 7f)),
        )
        // Bass up, mud down, presence and air up — log-spaced like hearing.
        fun curveY(f: Float): Float {
            val bass = expBump(f, 0.10f, 0.16f) * 0.75f
            val mud = expBump(f, 0.34f, 0.13f) * -0.5f
            val presence = expBump(f, 0.68f, 0.15f) * 0.8f
            val air = smoothStep(0.78f, 1f, f) * 0.95f
            val rumble = smoothStep(0.06f, 0f, f) * -0.7f
            return midY - (bass + mud + presence + air + rumble) * lift
        }
        val path = Path()
        val steps = 48
        for (i in 0..steps) {
            val f = i / steps.toFloat()
            val x = left + (right - left) * f
            if (i == 0) path.moveTo(x, curveY(f)) else path.lineTo(x, curveY(f))
        }
        drawPath(path, primary.copy(alpha = if (on) 0.95f else 0.35f), style = Stroke(3f, cap = StrokeCap.Round))
        if (on) {
            // A point of sound travelling the curve, low to high.
            val f = (t * 0.16f) % 1f
            val at = Offset(left + (right - left) * f, curveY(f))
            dot(at, 10f, primary.copy(alpha = 0.22f))
            dot(at, 4.5f, primary)
        }
    }
}

private fun expBump(x: Float, centre: Float, width: Float): Float {
    val d = (x - centre) / width
    return kotlin.math.exp(-d * d)
}

private fun smoothStep(from: Float, to: Float, x: Float): Float {
    val f = ((x - from) / (to - from)).coerceIn(0f, 1f)
    return f * f * (3f - 2f * f)
}

/**
 * Spatial audio from above: the listener, and the stereo field opening
 * out to the sides when widening is on, sitting narrow when it is off.
 */
@Composable
internal fun SpatialPreview(on: Boolean, time: State<Float>, modifier: Modifier = Modifier) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(modifier) {
        val t = time.value
        val centre = Offset(size.width / 2f, size.height * 0.60f)
        val headR = size.height * 0.17f
        val spread = if (on) 1f else 0.38f
        // The field the sound fills, opening with the widening.
        for (side in intArrayOf(-1, 1)) {
            val speaker = Offset(
                centre.x + side * size.width * 0.34f * spread,
                size.height * 0.24f,
            )
            drawLine(faint.copy(alpha = 0.30f), centre, speaker, strokeWidth = 1.2f)
            dot(speaker, 12f, tertiary.copy(alpha = if (on) 0.22f else 0.08f))
            dot(speaker, 5.5f, tertiary.copy(alpha = if (on) 0.95f else 0.4f))
            if (on) {
                // Sound travelling out to the widened sides.
                for (k in 0 until 3) {
                    val f = ((t * 0.45f + k / 3f) % 1f)
                    val at = Offset(
                        centre.x + (speaker.x - centre.x) * f,
                        centre.y + (speaker.y - centre.y) * f,
                    )
                    dot(at, 3.2f, primary.copy(alpha = 0.75f * (1f - f) + 0.15f))
                }
            }
        }
        // The listener from above, ears at the sides, facing the top.
        ring(centre, headR, faint.copy(alpha = 0.85f), 2f)
        dot(Offset(centre.x - headR, centre.y), 4f, faint)
        dot(Offset(centre.x + headR, centre.y), 4f, faint)
        dot(Offset(centre.x, centre.y - headR * 0.55f), 3f, faint.copy(alpha = 0.7f))
    }
}

/**
 * The 3D room itself, seen into: walls, floor, the music standing where
 * it was placed and the listener hearing it from theirs. Both points
 * drag on the floor, and the sound follows the hand — the picture is
 * the control, not an illustration of one.
 */
@Composable
internal fun RoomPreview(
    room: RoomSettings,
    time: State<Float>,
    onMove: (source: Boolean, x: Float, y: Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    val wall = MaterialTheme.colorScheme.outlineVariant
    var draggingSource by remember { mutableStateOf<Boolean?>(null) }

    fun project(x: Float, y: Float, w: Float, h: Float): Offset {
        // y: -1 back wall, 1 front edge. The floor narrows with depth.
        val depth = (y + 1f) / 2f
        val floorTop = h * 0.34f
        val floorBottom = h * 0.94f
        val halfW = w * 0.46f * (0.52f + 0.48f * depth)
        return Offset(w / 2f + x * halfW, floorBottom - depth * (floorBottom - floorTop))
    }

    fun unproject(at: Offset, w: Float, h: Float): Offset {
        val floorTop = h * 0.34f
        val floorBottom = h * 0.94f
        val depth = ((floorBottom - at.y) / (floorBottom - floorTop)).coerceIn(0f, 1f)
        val halfW = w * 0.46f * (0.52f + 0.48f * depth)
        val x = ((at.x - w / 2f) / halfW).coerceIn(-1f, 1f)
        return Offset(x, depth * 2f - 1f)
    }

    Canvas(
        modifier.pointerInput(room.enabled) {
            if (!room.enabled) return@pointerInput
            detectDragGestures(
                onDragStart = { at ->
                    val src = project(room.sourceX, room.sourceY, size.width.toFloat(), size.height.toFloat())
                    val lis = project(room.listenerX, room.listenerY, size.width.toFloat(), size.height.toFloat())
                    val grab = 64.dp.toPx()
                    draggingSource = when {
                        (at - src).getDistance() <= grab && (at - src).getDistance() <= (at - lis).getDistance() -> true
                        (at - lis).getDistance() <= grab -> false
                        else -> null
                    }
                    draggingSource?.let { source ->
                        val p = unproject(at, size.width.toFloat(), size.height.toFloat())
                        onMove(source, p.x, p.y)
                    }
                },
                onDragEnd = { draggingSource = null },
                onDragCancel = { draggingSource = null },
            ) { change, _ ->
                val source = draggingSource ?: return@detectDragGestures
                change.consume()
                val p = unproject(change.position, size.width.toFloat(), size.height.toFloat())
                onMove(source, p.x, p.y)
            }
        },
    ) {
        val t = time.value
        val w = size.width
        val h = size.height
        val on = room.enabled
        val dim = if (on) 1f else 0.45f

        // The room: back wall, floor edges converging, a floor grid.
        val backL = project(-1f, -1f, w, h)
        val backR = project(1f, -1f, w, h)
        val frontL = project(-1f, 1f, w, h)
        val frontR = project(1f, 1f, w, h)
        val ceilY = h * 0.06f
        drawRoundRect(
            wall.copy(alpha = 0.55f * dim),
            topLeft = Offset(backL.x, ceilY),
            size = Size(backR.x - backL.x, backL.y - ceilY),
            cornerRadius = CornerRadius(10f, 10f),
            style = Stroke(1.4f),
        )
        drawLine(wall.copy(alpha = 0.55f * dim), Offset(backL.x, ceilY), Offset(frontL.x, h * 0.10f), 1.2f)
        drawLine(wall.copy(alpha = 0.55f * dim), Offset(backR.x, ceilY), Offset(frontR.x, h * 0.10f), 1.2f)
        drawLine(wall.copy(alpha = 0.7f * dim), backL, frontL, 1.4f)
        drawLine(wall.copy(alpha = 0.7f * dim), backR, frontR, 1.4f)
        drawLine(wall.copy(alpha = 0.7f * dim), frontL, frontR, 1.4f)
        for (i in 1..3) {
            val f = i / 4f
            drawLine(
                wall.copy(alpha = 0.30f * dim),
                project(-1f, -1f + f * 2f, w, h), project(1f, -1f + f * 2f, w, h), 1f,
            )
            drawLine(
                wall.copy(alpha = 0.30f * dim),
                project(-1f + f * 2f, -1f, w, h), project(-1f + f * 2f, 1f, w, h), 1f,
            )
        }

        val src = project(room.sourceX, room.sourceY, w, h)
        val lis = project(room.listenerX, room.listenerY, w, h)
        val srcDepth = (room.sourceY + 1f) / 2f
        val srcLift = h * (0.10f + 0.10f * srcDepth)
        val srcHead = Offset(src.x, src.y - srcLift)

        // The line of hearing, source to listener.
        drawLine(
            primary.copy(alpha = 0.28f * dim), srcHead, lis,
            strokeWidth = 1.3f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 7f)),
        )
        if (on) {
            // Waves leaving the source, widening as they cross the room.
            for (k in 0 until 3) {
                val f = (t * 0.35f + k / 3f) % 1f
                ring(srcHead, 10f + f * w * 0.30f, primary.copy(alpha = 0.30f * (1f - f)), 1.6f)
            }
        }
        // The music standing in the room: shadow, stem, glowing source.
        drawOval(
            faint.copy(alpha = 0.30f * dim),
            topLeft = Offset(src.x - 16f, src.y - 5f), size = Size(32f, 10f),
        )
        drawLine(tertiary.copy(alpha = 0.65f * dim), src, srcHead, 2f)
        dot(srcHead, 17f, tertiary.copy(alpha = 0.22f * dim))
        dot(srcHead, 8f, tertiary.copy(alpha = dim))
        dot(srcHead, 3.2f, Color.White.copy(alpha = 0.9f * dim))

        // The listener on the floor, facing the front wall.
        val lisDepth = (room.listenerY + 1f) / 2f
        val headR = h * (0.055f + 0.045f * lisDepth)
        drawOval(
            faint.copy(alpha = 0.30f * dim),
            topLeft = Offset(lis.x - headR, lis.y - headR * 0.32f),
            size = Size(headR * 2f, headR * 0.64f),
        )
        val head = Offset(lis.x, lis.y - headR * 1.15f)
        ring(head, headR, faint.copy(alpha = 0.9f * dim), 2.2f)
        dot(Offset(head.x - headR, head.y), headR * 0.30f, faint.copy(alpha = dim))
        dot(Offset(head.x + headR, head.y), headR * 0.30f, faint.copy(alpha = dim))
        dot(Offset(head.x, head.y - headR * 0.55f), headR * 0.22f, faint.copy(alpha = 0.75f * dim))
        // A soft halo on whichever point the finger holds.
        when (draggingSource) {
            true -> ring(srcHead, 24f, tertiary.copy(alpha = 0.55f), 2f)
            false -> ring(head, headR + 9f, primary.copy(alpha = 0.55f), 2f)
            null -> Unit
        }
    }
}
