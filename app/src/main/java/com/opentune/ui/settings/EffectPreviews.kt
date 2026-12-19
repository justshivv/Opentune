package com.opentune.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opentune.data.settings.EightD
import com.opentune.data.settings.ReverbLevel
import com.opentune.data.settings.RoomSettings
import com.opentune.data.settings.Space3DSpeed
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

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
 * A point of sound with its halo: the one mark every picture uses
 * for the thing that moves, so the eye learns it once. Sizes are
 * the caller's, in pixels already scaled to the stage.
 */
private fun DrawScope.glowDot(at: Offset, radius: Float, color: Color, strength: Float = 1f) {
    dot(at, radius * 2.4f, color.copy(alpha = 0.16f * strength))
    dot(at, radius * 1.55f, color.copy(alpha = 0.28f * strength))
    dot(at, radius, color.copy(alpha = (0.95f * strength).coerceAtMost(1f)))
    dot(
        Offset(at.x - radius * 0.32f, at.y - radius * 0.32f),
        radius * 0.34f,
        Color.White.copy(alpha = 0.75f * strength),
    )
}

/**
 * Speed and pitch as the two things they are: a record turning at
 * the chosen speed on the left, and the wave it sings on the
 * right, its cycles packed tighter the higher the pitch. The
 * record's label marker and light sweep go round once per turn,
 * faster as the speed rises; the wave travels at the same rate,
 * so a turntable link reads as one motion. At 1x both rest in
 * their plain shape — nothing here promises a change that is
 * not set. Value changes ease instead of jumping.
 */
@Composable
internal fun SpeedPitchPreview(
    speed: Float,
    pitch: Float,
    time: State<Float>,
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    val shownSpeed by animateFloatAsState(
        speed,
        if (reduced) tween(0) else spring(dampingRatio = 0.9f, stiffness = 90f),
        label = "previewSpeed",
    )
    val shownPitch by animateFloatAsState(
        pitch,
        if (reduced) tween(0) else spring(dampingRatio = 0.9f, stiffness = 90f),
        label = "previewPitch",
    )
    Canvas(modifier) {
        val t = time.value
        val discR = size.height * 0.37f
        val centre = Offset(discR + 20.dp.toPx(), size.height / 2f)
        val turning = shownSpeed != 1f || shownPitch != 1f
        // The record: dark body, fine grooves, a label, and the
        // light that sweeps it as it turns.
        dot(centre, discR, faint.copy(alpha = 0.16f))
        ring(centre, discR, faint.copy(alpha = 0.35f), 1.2f)
        for (g in 1..5) {
            ring(centre, discR * (0.44f + g * 0.105f), faint.copy(alpha = 0.16f), 1f)
        }
        rotate(t * 150f * shownSpeed, centre) {
            drawArc(
                Brush.sweepGradient(
                    listOf(Color.Transparent, primary.copy(alpha = 0.20f), Color.Transparent),
                    centre,
                ),
                startAngle = 0f,
                sweepAngle = 75f,
                useCenter = true,
                topLeft = Offset(centre.x - discR, centre.y - discR),
                size = Size(discR * 2f, discR * 2f),
            )
            dot(centre, discR * 0.30f, primary.copy(alpha = if (turning) 0.92f else 0.55f))
            dot(
                Offset(centre.x, centre.y - discR * 0.17f),
                discR * 0.065f,
                Color.White.copy(alpha = 0.9f),
            )
        }
        dot(centre, discR * 0.055f, faint)
        // The wave: cycles follow the pitch, travel follows the
        // speed, the ends settle to silence like a held note.
        val left = centre.x + discR + 24.dp.toPx()
        val right = size.width - 18.dp.toPx()
        if (right > left + 24.dp.toPx()) {
            val midY = size.height / 2f
            val amp = size.height * 0.27f
            val cycles = 2.6f * shownPitch
            val phase = t * 2.6f * shownSpeed
            drawLine(
                faint.copy(alpha = 0.30f),
                Offset(left, midY),
                Offset(right, midY),
                strokeWidth = 1.2f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 7f)),
            )
            val wave = Path()
            val fill = Path().apply { moveTo(left, midY) }
            val steps = 72
            for (i in 0..steps) {
                val f = i / steps.toFloat()
                val x = left + (right - left) * f
                val envelope = sin(f * PI.toFloat())
                val y = midY + sin(f * cycles * 2f * PI.toFloat() - phase) * amp * envelope
                if (i == 0) wave.moveTo(x, y) else wave.lineTo(x, y)
                fill.lineTo(x, y)
            }
            fill.lineTo(right, midY)
            fill.close()
            drawPath(
                fill,
                Brush.verticalGradient(
                    listOf(tertiary.copy(alpha = 0.20f), Color.Transparent),
                    midY - amp,
                    midY + amp,
                ),
            )
            drawPath(
                wave,
                tertiary.copy(alpha = if (turning) 0.95f else 0.60f),
                style = Stroke(2.4f, cap = StrokeCap.Round),
            )
        }
    }
}

/**
 * Clarity's own curve: firmer bass, the low-mid mud dipped,
 * presence and air lifted — the same shape its filters make,
 * filled against the flat line it replaces. Switching it on
 * morphs the curve out of flat instead of snapping, and a point
 * of sound travels it low to high while it plays.
 */
@Composable
internal fun ClarityPreview(
    on: Boolean,
    time: State<Float>,
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
) {
    val primary = MaterialTheme.colorScheme.primary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    val shown by animateFloatAsState(
        if (on) 1f else 0f,
        tween(if (reduced) 0 else 450),
        label = "clarityOn",
    )
    Canvas(modifier) {
        val t = time.value
        val left = size.width * 0.07f
        val right = size.width * 0.93f
        val midY = size.height * 0.56f
        val lift = size.height * 0.30f * shown
        fun curveY(f: Float): Float {
            val bass = expBump(f, 0.10f, 0.16f) * 0.75f
            val mud = expBump(f, 0.34f, 0.13f) * -0.5f
            val presence = expBump(f, 0.68f, 0.15f) * 0.8f
            val air = smoothStep(0.78f, 1f, f) * 0.95f
            val rumble = smoothStep(0.06f, 0f, f) * -0.7f
            return midY - (bass + mud + presence + air + rumble) * lift
        }
        drawCurveStage(left, right, midY, faint)
        drawFilledCurve(left, right, midY, primary, 0.35f + 0.60f * shown) { curveY(it) }
        if (shown > 0.01f) {
            val f = (t * 0.16f) % 1f
            val at = Offset(left + (right - left) * f, curveY(f))
            for (k in 1..3) {
                val back = (f - k * 0.035f).coerceAtLeast(0f)
                dot(
                    Offset(left + (right - left) * back, curveY(back)),
                    3.4f - k * 0.7f,
                    primary.copy(alpha = (0.30f - k * 0.08f) * shown),
                )
            }
            glowDot(at, 4.6f, primary, shown)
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
 * Spatial audio from above: the head, nose up, ears at the
 * sides. Off, each channel sits inside its own ear — two dots
 * in the head. On, the sound moves out to two speakers in
 * front, each heard by both ears, the far one fainter and
 * later, with dots running along the paths. The field opens
 * and closes by easing, never by snapping.
 */
@Composable
internal fun SpatialPreview(
    on: Boolean,
    time: State<Float>,
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    val shown by animateFloatAsState(
        if (on) 1f else 0f,
        tween(if (reduced) 0 else 450),
        label = "spatialOn",
    )
    Canvas(modifier) {
        val t = time.value
        val head = Offset(size.width / 2f, size.height * 0.66f)
        val headR = 17.dp.toPx()
        val earL = Offset(head.x - headR, head.y)
        val earR = Offset(head.x + headR, head.y)
        // The speakers the field opens to, thirty degrees out.
        val ring = min(size.width * 0.34f, size.height * 0.58f)
        val speakerL = Offset(head.x - ring * 0.5f, head.y - ring * 0.87f)
        val speakerR = Offset(head.x + ring * 0.5f, head.y - ring * 0.87f)
        val inside = 1f - shown
        if (inside > 0.01f) {
            // Each channel alone in its ear, inside the head.
            glowDot(Offset(head.x - headR * 0.45f, head.y), 5.dp.toPx(), primary, 0.75f * inside)
            glowDot(Offset(head.x + headR * 0.45f, head.y), 5.dp.toPx(), tertiary, 0.75f * inside)
        }
        if (shown > 0.01f) {
            // Each speaker reaches both ears: near strong, far
            // faint — the crossfeed the widening adds.
            flowLine(speakerL, earL, primary, t, 1f, shown)
            flowLine(speakerL, earR, primary, t - 0.08f, 0.55f, shown * 0.45f)
            flowLine(speakerR, earR, tertiary, t, 1f, shown)
            flowLine(speakerR, earL, tertiary, t - 0.08f, 0.55f, shown * 0.45f)
            for ((speaker, color) in listOf(speakerL to primary, speakerR to tertiary)) {
                drawRoundRect(
                    color.copy(alpha = 0.92f * shown),
                    Offset(speaker.x - 6.dp.toPx(), speaker.y - 8.dp.toPx()),
                    Size(12.dp.toPx(), 16.dp.toPx()),
                    CornerRadius(3.dp.toPx()),
                )
                dot(speaker, 2.6.dp.toPx(), Color.White.copy(alpha = 0.85f * shown))
            }
        }
        // The head itself, over the paths: outline, nose, ears.
        ring(head, headR, faint.copy(alpha = 0.9f), 1.6.dp.toPx())
        val nose = Path().apply {
            moveTo(head.x - 4.dp.toPx(), head.y - headR + 1.dp.toPx())
            lineTo(head.x, head.y - headR - 6.dp.toPx())
            lineTo(head.x + 4.dp.toPx(), head.y - headR + 1.dp.toPx())
        }
        drawPath(nose, faint.copy(alpha = 0.9f), style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round))
        dot(earL, 3.dp.toPx(), faint)
        dot(earR, 3.dp.toPx(), faint)
    }
}

/** A path with dots running along it, from one point to another. */
private fun DrawScope.flowLine(
    from: Offset,
    to: Offset,
    color: Color,
    t: Float,
    weight: Float,
    strength: Float,
) {
    drawLine(
        color.copy(alpha = 0.28f * strength),
        from, to,
        strokeWidth = 1.2.dp.toPx() * weight,
    )
    for (k in 0 until 3) {
        val f = (t * 0.85f + k / 3f) % 1f
        dot(
            Offset(from.x + (to.x - from.x) * f, from.y + (to.y - from.y) * f),
            2.2.dp.toPx() * weight,
            color.copy(alpha = 0.85f * strength),
        )
    }
}

/**
 * The stage every curve picture stands on: the flat line the
 * effect replaces, dashed, and faint decade ticks so low and
 * high read at a glance.
 */
private fun DrawScope.drawCurveStage(left: Float, right: Float, midY: Float, faint: Color) {
    for (tick in 1..3) {
        val x = left + (right - left) * tick / 4f
        drawLine(
            faint.copy(alpha = 0.16f),
            Offset(x, size.height * 0.14f),
            Offset(x, size.height * 0.86f),
            strokeWidth = 1f,
        )
    }
    drawLine(
        faint.copy(alpha = 0.45f),
        Offset(left, midY), Offset(right, midY),
        strokeWidth = 1.4f,
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 7f)),
    )
}

/** A curve filled against its flat line, gradient fading down. */
private fun DrawScope.drawFilledCurve(
    left: Float,
    right: Float,
    midY: Float,
    color: Color,
    strength: Float,
    curveY: (Float) -> Float,
) {
    val curve = Path()
    val fill = Path().apply { moveTo(left, midY) }
    val steps = 56
    for (i in 0..steps) {
        val f = i / steps.toFloat()
        val x = left + (right - left) * f
        val y = curveY(f)
        if (i == 0) curve.moveTo(x, y) else curve.lineTo(x, y)
        fill.lineTo(x, y)
    }
    fill.lineTo(right, midY)
    fill.close()
    drawPath(
        fill,
        Brush.verticalGradient(
            listOf(color.copy(alpha = 0.22f * strength), Color.Transparent),
            size.height * 0.12f,
            midY,
        ),
    )
    drawPath(
        curve,
        color.copy(alpha = strength.coerceAtMost(1f)),
        style = Stroke(2.6f, cap = StrokeCap.Round),
    )
}

/**
 * Reverb as the room answering: a speaker at the left sends a
 * wave across, the far wall throws it back, and it folds between
 * the walls losing strength each crossing — exactly the tail the
 * engine rings. The wall stands where the level's size puts it,
 * echoes carry the level's wetness times the amount, damping
 * softens their edge, and the wall flashes as each wave lands.
 * Off, the wave passes straight through the wall and nothing
 * answers: the dry sound, honestly.
 */
@Composable
internal fun ReverbPreview(
    level: ReverbLevel,
    amount: Float,
    time: State<Float>,
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    val on by animateFloatAsState(
        if (level != ReverbLevel.OFF) 1f else 0f,
        tween(if (reduced) 0 else 400),
        label = "reverbOn",
    )
    val room by animateFloatAsState(
        level.size,
        if (reduced) tween(0) else spring(dampingRatio = 0.85f, stiffness = 120f),
        label = "reverbRoom",
    )
    Canvas(modifier) {
        val t = time.value
        val midY = size.height / 2f
        val speakerX = size.width * 0.15f
        val backX = size.width * 0.05f
        // The far wall: a small room answers close, a hall far.
        val wallX = size.width * (0.46f + 0.23f * room)
        val speed = size.width * 0.40f
        val span = wallX - backX
        val first = wallX - speakerX
        val reflectivity = (0.30f + 0.42f * level.size) * (1f - 0.45f * level.damping)
        val echoStrength = on * (level.wet * amount).coerceIn(0f, 1.25f)
        var flash = 0f
        // A calm pulse every 1.3 seconds, each wave living as long
        // as the level's decay lets it be heard.
        val waves = 10
        for (i in 0 until waves) {
            val age = (t + i * 1.3f) % (waves * 1.3f)
            val travelled = age * speed
            if (travelled <= first || on < 0.01f) {
                val x = speakerX + travelled
                if (x > size.width + 20f) continue
                val strength = exp(-travelled / (size.width * 1.7f))
                drawWaveFront(
                    x, midY, size.height, travelled,
                    strength * (if (travelled > first) 1f - on else 1f),
                    rightward = true, softness = 0f, color = primary,
                )
                continue
            }
            val past = travelled - first
            val bounces = 1 + (past / span).toInt()
            val inLeg = past % span
            val rightward = bounces % 2 == 0
            val x = if (rightward) backX + inLeg else wallX - inLeg
            val strength = reflectivity.pow(bounces) *
                    exp(-travelled / (size.width * (1.4f + level.decay))) * echoStrength
            if (strength < 0.02f) continue
            if (!rightward && inLeg < span * 0.10f) {
                flash = max(flash, strength * (1f - inLeg / (span * 0.10f)))
            }
            drawWaveFront(
                x, midY, size.height, travelled, strength,
                rightward = rightward, softness = level.damping, color = tertiary,
            )
        }
        // The far wall, lit for a moment by each wave that lands.
        val wallH = size.height * 0.64f
        drawRoundRect(
            faint.copy(alpha = (0.22f + 0.45f * on + 0.55f * flash).coerceAtMost(1f)),
            Offset(wallX, midY - wallH / 2f),
            Size(5.dp.toPx(), wallH),
            CornerRadius(3.dp.toPx()),
        )
        // The speaker the note leaves from.
        val s = 9.dp.toPx()
        val body = Path().apply {
            moveTo(speakerX - s * 1.1f, midY - s * 0.45f)
            lineTo(speakerX - s * 0.4f, midY - s * 0.45f)
            lineTo(speakerX + s * 0.5f, midY - s * 1.1f)
            lineTo(speakerX + s * 0.5f, midY + s * 1.1f)
            lineTo(speakerX - s * 0.4f, midY + s * 0.45f)
            lineTo(speakerX - s * 1.1f, midY + s * 0.45f)
            close()
        }
        drawPath(body, primary.copy(alpha = 0.92f), style = Stroke(1.6.dp.toPx()))
        glowDot(Offset(speakerX - s * 1.55f, midY), 3.2f, primary, 0.8f)
    }
}

/** One wave front: a curved arc opening the way it travels. */
private fun DrawScope.drawWaveFront(
    x: Float,
    midY: Float,
    height: Float,
    travelled: Float,
    strength: Float,
    rightward: Boolean,
    softness: Float,
    color: Color,
) {
    if (strength <= 0.01f) return
    val reach = min(height * 0.42f, 14.dp.toPx() + travelled * 0.16f)
    val bulge = reach * 0.42f * if (rightward) 1f else -1f
    val path = Path().apply {
        moveTo(x - bulge * 0.2f, midY - reach)
        quadraticTo(x + bulge, midY, x - bulge * 0.2f, midY + reach)
    }
    if (softness > 0.15f) {
        drawPath(
            path,
            color.copy(alpha = (strength * 0.22f * softness).coerceAtMost(1f)),
            style = Stroke(7.dp.toPx() * softness, cap = StrokeCap.Round),
        )
    }
    drawPath(
        path,
        color.copy(alpha = strength.coerceAtMost(1f)),
        style = Stroke((2.4f - softness * 1.2f).dp.toPx(), cap = StrokeCap.Round),
    )
}

/**
 * Orbit as a radar over the listener: rings and cross hairs, the
 * headset in the middle, and the sound going round it once per
 * the real period chosen, leaving a short wake. 8D circles flat
 * at ear level; 3D tips over and under, so the path stands tall
 * and the point swells passing in front, shrinks behind. The
 * shape eases between the two instead of snapping. Off, the
 * point waits at the front, dim.
 */
@Composable
internal fun OrbitPreview(
    eightD: EightD,
    space: Space3DSpeed,
    time: State<Float>,
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    val period = when {
        space.periodSeconds > 0f -> space.periodSeconds
        eightD.periodSeconds > 0f -> eightD.periodSeconds
        else -> 0f
    }
    val on by animateFloatAsState(
        if (period > 0f) 1f else 0f,
        tween(if (reduced) 0 else 400),
        label = "orbitOn",
    )
    val tall by animateFloatAsState(
        if (space != Space3DSpeed.OFF) 1f else 0f,
        tween(if (reduced) 0 else 500),
        label = "orbitTall",
    )
    Canvas(modifier) {
        val t = time.value
        val centre = Offset(size.width / 2f, size.height / 2f)
        val radius = min(size.width * 0.36f, size.height * 0.44f)
        val rx = radius
        val ry = radius * (0.42f + 0.58f * tall)
        // The radar: three rings and the cross through the head.
        for (ringIndex in 1..3) {
            drawOval(
                faint.copy(alpha = 0.20f),
                topLeft = Offset(centre.x - rx * ringIndex / 3f, centre.y - ry * ringIndex / 3f),
                size = Size(rx * 2f * ringIndex / 3f, ry * 2f * ringIndex / 3f),
                style = Stroke(1.dp.toPx()),
            )
        }
        drawLine(
            faint.copy(alpha = 0.20f),
            Offset(centre.x - rx, centre.y), Offset(centre.x + rx, centre.y),
            strokeWidth = 1.dp.toPx(),
        )
        drawLine(
            faint.copy(alpha = 0.20f),
            Offset(centre.x, centre.y - ry), Offset(centre.x, centre.y + ry),
            strokeWidth = 1.dp.toPx(),
        )
        val angle = if (period > 0f) (t / period) * 2f * PI.toFloat() else 0f
        // Front is the bottom of the picture, nearest the
        // listener: the point starts there, travels to their
        // left first, swelling in front and shrinking behind.
        fun pointAt(a: Float): Offset =
            Offset(centre.x - sin(a) * rx, centre.y + cos(a) * ry)
        val at = pointAt(angle)
        val front = cos(angle)
        val pointR = (4.2f + 2.4f * (0.5f + 0.5f * front)) * (0.75f + 0.25f * on)
        // The wake: where the point just was, fading behind it.
        if (on > 0.01f) {
            for (k in 1..5) {
                val wake = pointAt(angle - k * 0.13f)
                dot(
                    wake,
                    pointR * (1f - k * 0.15f),
                    primary.copy(alpha = (0.34f - k * 0.06f) * on),
                )
            }
            drawLine(
                tertiary.copy(alpha = 0.30f * on),
                centre, at,
                strokeWidth = 1.dp.toPx(),
            )
        }
        // The headset in the middle: band over the top, cups at
        // the ears.
        val headR = radius * 0.24f
        drawArc(
            faint.copy(alpha = 0.9f),
            startAngle = 200f,
            sweepAngle = 140f,
            useCenter = false,
            topLeft = Offset(centre.x - headR, centre.y - headR),
            size = Size(headR * 2f, headR * 2f),
            style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round),
        )
        drawRoundRect(
            faint.copy(alpha = 0.9f),
            Offset(centre.x - headR - 2.5.dp.toPx(), centre.y - 2.dp.toPx()),
            Size(5.dp.toPx(), 13.dp.toPx()),
            CornerRadius(2.5.dp.toPx()),
        )
        drawRoundRect(
            faint.copy(alpha = 0.9f),
            Offset(centre.x + headR - 2.5.dp.toPx(), centre.y - 2.dp.toPx()),
            Size(5.dp.toPx(), 13.dp.toPx()),
            CornerRadius(2.5.dp.toPx()),
        )
        glowDot(at, pointR, tertiary, 0.45f + 0.55f * on)
    }
}

/**
 * Bass boost as the shelf it is: the low end lifted as high as
 * the slider says, settling back to flat through the mids,
 * filled against the line it replaces. The shelf eases to each
 * new amount, and a point of sound travels the low end while
 * it is on. Nothing else in the picture moves.
 */
@Composable
internal fun BassPreview(
    boost: Int,
    time: State<Float>,
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
) {
    val primary = MaterialTheme.colorScheme.primary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    val shown by animateFloatAsState(
        boost / 1000f,
        if (reduced) tween(0) else spring(dampingRatio = 0.9f, stiffness = 110f),
        label = "bassBoost",
    )
    Canvas(modifier) {
        val t = time.value
        val left = size.width * 0.07f
        val right = size.width * 0.93f
        val midY = size.height * 0.64f
        val lift = size.height * 0.44f * shown
        fun curveY(f: Float): Float = midY - lift * (1f - smoothStep(0.08f, 0.42f, f))
        drawCurveStage(left, right, midY, faint)
        drawFilledCurve(left, right, midY, primary, 0.35f + 0.60f * shown.coerceAtMost(1f)) {
            curveY(it)
        }
        if (shown > 0.01f) {
            // The point rides the shelf where the lift lives.
            val f = (t * 0.14f) % 0.55f
            val at = Offset(left + (right - left) * f, curveY(f))
            for (k in 1..3) {
                val back = (f - k * 0.035f).coerceAtLeast(0f)
                dot(
                    Offset(left + (right - left) * back, curveY(back)),
                    3.4f - k * 0.7f,
                    primary.copy(alpha = (0.30f - k * 0.08f) * shown.coerceAtMost(1f)),
                )
            }
            glowDot(at, 4.6f, primary, shown.coerceAtMost(1f))
        }
    }
}

/**
 * The 3D room itself: a wire room seen from a camera the finger can
 * orbit, the music standing where it was placed and the listener
 * hearing it from theirs, back to us. Tapping a point selects it —
 * the ring, the floor guides and the Placing controls below all
 * follow the same selection — and dragging it moves it on the floor
 * under the finger exactly — the grab offset is kept, so the point
 * never jumps to the fingertip — at whatever height it stands, and
 * two fingers lift or lower the held or selected point between
 * floor and ceiling, its stem growing and shrinking with it.
 * Dragging the empty room turns the camera around it.
 * Double-tapping the empty room returns the camera home. The
 * picture is the control, not an illustration.
 *
 * One projection serves drawing, hit testing and the finger's way
 * back onto the floor, so what is seen is exactly what is grabbed,
 * at any camera angle. Positions are drawn from local state the
 * moment the finger moves; settings follow behind, never ahead.
 */
private class RoomCamera(
    val width: Float,
    val height: Float,
    yawDegrees: Float,
    pitchDegrees: Float,
    val roomScale: Float = 1f,
) {
    // The preset's room, honestly sized: a bigger preset stands its
    // walls further out and its ceiling higher, in the same frame.
    // Width grows with the scale, depth and height a little more,
    // the way a hall differs from a studio beyond mere size.
    val halfX = HALF_X * roomScale
    val halfY = HALF_Y * roomScale.pow(1.4f)
    val halfZ = HALF_Z * roomScale.pow(1.15f)
    private val yaw = yawDegrees * PI.toFloat() / 180f
    private val pitch = pitchDegrees * PI.toFloat() / 180f
    private val yawCos = cos(yaw)
    private val yawSin = sin(yaw)
    private val pitchCos = cos(pitch)
    private val pitchSin = sin(pitch)
    private val center = Offset(width / 2f, height / 2f)

    // Fitted to the reference room's bounding sphere, so turning
    // never pulses the size — but a bigger preset's room really does
    // stand bigger in the frame, because the focal does not refit.
    private val focal: Float = run {
        val radius = sqrt(HALF_X * HALF_X + HALF_Y * HALF_Y + HALF_Z * HALF_Z)
        min(width, height) / 2f * 1.08f *
                sqrt(CAMERA_DISTANCE * CAMERA_DISTANCE - radius * radius) / radius
    }

    /** How flat the floor looks from this height, 0 edge-on to 1 straight down. */
    val floorSquash: Float = abs(pitchSin)

    class Seen(val point: Offset, val depth: Float, val scale: Float)

    /** A room point on screen: x and z -1..1, y 0 at the floor to 1 at the ceiling. */
    fun project(x: Float, y: Float, z: Float): Seen =
        projectWorld(x * halfX, (y - 0.5f) * 2f * halfY, z * halfZ)

    fun projectWorld(wx: Float, wy: Float, wz: Float): Seen {
        // The camera stands behind the listener, looking toward the
        // front wall: +z is far, so the music stands beyond the
        // listener and we see the back of their head, never the face.
        val x1 = wx * yawCos + wz * yawSin
        val z1 = -wx * yawSin + wz * yawCos
        val y2 = wy * pitchCos + z1 * pitchSin
        val depth = CAMERA_DISTANCE + (-wy * pitchSin + z1 * pitchCos)
        val k = focal / depth
        return Seen(Offset(center.x + x1 * k, center.y - y2 * k), depth, CAMERA_DISTANCE / depth)
    }

    /** Pixels a room-unit size spans at a seen point. */
    fun pixels(at: Seen, worldSize: Float): Float = focal * worldSize / at.depth

    /**
     * Where a finger meets the horizontal plane at [height] (0 at
     * the floor, 1 at the ceiling), back in room x/z. The exact
     * inverse of [project] at that height, under the current
     * camera — the same plane the point is drawn on, so the
     * point's centre tracks the finger one to one on screen at
     * any angle: drag right and it moves right, exactly as far.
     */
    fun onPlane(at: Offset, height: Float): Offset? {
        val a = (at.x - center.x) / focal
        val b = -(at.y - center.y) / focal
        // The eye and the finger's ray, turned back from the
        // camera's view into the room's own axes — the exact
        // inverse of projectWorld, so the point under the finger
        // is the point that moves.
        val dirY = b * pitchCos - pitchSin
        val dirZ1 = b * pitchSin + pitchCos
        val dirX = yawCos * a - yawSin * dirZ1
        val dirZ = yawSin * a + yawCos * dirZ1
        val camX = CAMERA_DISTANCE * pitchCos * yawSin
        val camY = CAMERA_DISTANCE * pitchSin
        val camZ = -CAMERA_DISTANCE * pitchCos * yawCos
        if (abs(dirY) < 1e-4f) return null
        val t = ((height - 0.5f) * 2f * halfY - camY) / dirY
        if (t <= 0f) return null
        return Offset((camX + dirX * t) / halfX, (camZ + dirZ * t) / halfZ)
    }

    companion object {
        // The room's half sizes at the home framing: deeper than
        // wide, ceiling lower, longest half side one — the start
        // picture Mahdi asked to match بالملي.
        const val HALF_X = 0.77f
        const val HALF_Y = 0.49f
        const val HALF_Z = 1f
        const val CAMERA_DISTANCE = 3.4f
    }
}

@Composable
internal fun RoomPreview(
    room: RoomSettings,
    time: State<Float>,
    onMove: (source: Boolean, x: Float, y: Float) -> Unit,
    onHeight: (source: Boolean, height: Float) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
    reducedMotion: Boolean = false,
    interactive: Boolean = true,
    selectedSource: Boolean = true,
    onSelect: (source: Boolean) -> Unit = {},
    // Extra room above the Reset pill, for a stage whose top runs
    // under the status bar: the page passes the bar's inset scaled
    // by how far the stage has stuck, so the pill settles below
    // the bar instead of behind it. Zero wherever the picture
    // keeps its own top inset, as the gallery card does.
    resetTopInset: Dp = 0.dp,
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    val line = MaterialTheme.colorScheme.onSurface
    val stage = MaterialTheme.colorScheme.surfaceContainerHigh

    var yaw by rememberSaveable { mutableFloatStateOf(HOME_YAW) }
    var pitch by rememberSaveable { mutableFloatStateOf(HOME_PITCH) }
    var draggingSource by remember { mutableStateOf<Boolean?>(null) }
    // Drawn positions: the finger's own, updated the moment it moves.
    var sourceAt by remember { mutableStateOf(Offset(room.sourceX, room.sourceY)) }
    var listenerAt by remember { mutableStateOf(Offset(room.listenerX, room.listenerY)) }
    var sourceHeightAt by remember { mutableFloatStateOf(room.sourceHeight) }
    var listenerHeightAt by remember { mutableFloatStateOf(room.listenerHeight) }
    LaunchedEffect(
        room.sourceX, room.sourceY, room.listenerX, room.listenerY,
        room.sourceHeight, room.listenerHeight,
    ) {
        if (draggingSource == null) {
            sourceAt = Offset(room.sourceX, room.sourceY)
            listenerAt = Offset(room.listenerX, room.listenerY)
            sourceHeightAt = room.sourceHeight
            listenerHeightAt = room.listenerHeight
        }
    }
    val currentOnMove by rememberUpdatedState(onMove)
    val currentOnHeight by rememberUpdatedState(onHeight)
    val currentOnSelect by rememberUpdatedState(onSelect)
    val currentSelected by rememberUpdatedState(selectedSource)
    // The points' names, measured once — the draw phase only places
    // them, it never measures or allocates text per frame.
    val measurer = rememberTextMeasurer()
    val musicLabel = remember(measurer) {
        measurer.measure("Music", TextStyle(fontSize = 11.sp, fontWeight = FontWeight.SemiBold))
    }
    val youLabel = remember(measurer) {
        measurer.measure("You", TextStyle(fontSize = 11.sp, fontWeight = FontWeight.SemiBold))
    }
    // The preset's size as the room's visible scale, eased between
    // presets so the walls travel instead of jumping. The exponent
    // keeps the whole range inside the frame: Studio stands small,
    // Hall stands large, neither clips.
    val roomScale by animateFloatAsState(
        targetValue = room.heardSize.pow(0.3f),
        animationSpec = tween(if (reducedMotion) 0 else 450),
        label = "roomScale",
    )
    // What the gestures need from the last frame drawn.
    val lastCamera = remember { arrayOfNulls<RoomCamera>(1) }

    // Reset belongs to the points, not the camera: turning the room
    // to look at it is not a change to undo, so only a moved point
    // offers the way back. Double-tap still returns the camera.
    val away = abs(sourceAt.x - HOME_SOURCE.x) > 0.001f ||
            abs(sourceAt.y - HOME_SOURCE.y) > 0.001f ||
            abs(listenerAt.x - HOME_LISTENER.x) > 0.001f ||
            abs(listenerAt.y - HOME_LISTENER.y) > 0.001f ||
            abs(sourceHeightAt - HOME_SOURCE_HEIGHT) > 0.001f ||
            abs(listenerHeightAt - HOME_LISTENER_HEIGHT) > 0.001f

    Box(modifier) {
        Canvas(
            Modifier.fillMaxSize().then(if (interactive) Modifier.pointerInput(Unit) {
                var lastTap = 0L
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val camera = lastCamera[0] ?: return@awaitEachGesture
                    val reach = 28.dp.toPx()
                    val srcSeen = camera.project(sourceAt.x, sourceHeightAt, sourceAt.y)
                    val lisSeen = camera.project(listenerAt.x, listenerHeightAt, listenerAt.y)
                    val srcDistance = (down.position - srcSeen.point).getDistance()
                    val lisDistance = (down.position - lisSeen.point).getDistance()
                    val hit: Boolean? = when {
                        srcDistance <= reach && srcDistance <= lisDistance -> true
                        lisDistance <= reach -> false
                        else -> null
                    }
                    // A tap selects, and so does the start of a drag:
                    // the nearest point within reach is chosen the
                    // moment the finger lands, before it moves. Tapping
                    // the empty room keeps the selection where it is.
                    if (hit != null) currentOnSelect(hit)
                    var dragging = false
                    // The point's centre against the fingertip, in
                    // screen pixels: kept for the whole drag, so the
                    // centre never jumps to the finger and never
                    // outruns it either.
                    var grab = Offset.Zero
                    var lastPublish = 0L
                    var pending: Offset? = null
                    // Two fingers lift: the held point, or the selected
                    // one when the fingers land on empty room. Once a
                    // lift ends, the finger left behind is spent until
                    // every finger leaves, so it never jumps into a
                    // drag or a turn the listener did not ask for.
                    var lifting: Boolean? = null
                    var liftStartY = 0f
                    var liftStartHeight = 0f
                    var pendingHeight: Float? = null
                    var spent = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (spent) {
                            pressed.forEach { it.consume() }
                            continue
                        }
                        if (pressed.size >= 2) {
                            if (lifting == null) {
                                // Settle any drag in flight before the
                                // lift takes the point over.
                                if (hit != null && pending != null) {
                                    currentOnMove(hit, pending!!.x, pending!!.y)
                                    pending = null
                                }
                                lifting = hit ?: currentSelected
                                dragging = true
                                draggingSource = lifting
                                currentOnSelect(lifting!!)
                                liftStartY = (pressed[0].position.y + pressed[1].position.y) / 2f
                                liftStartHeight = if (lifting!!) sourceHeightAt else listenerHeightAt
                            }
                            val centroidY = (pressed[0].position.y + pressed[1].position.y) / 2f
                            // A full picture's travel is the full
                            // floor-to-ceiling range, at any stage size.
                            val height = (liftStartHeight + (liftStartY - centroidY) / size.height)
                                .coerceIn(0f, 1f)
                            if (lifting!!) sourceHeightAt = height else listenerHeightAt = height
                            pendingHeight = height
                            val now = pressed[0].uptimeMillis
                            if (now - lastPublish >= 33L) {
                                lastPublish = now
                                currentOnHeight(lifting!!, height)
                                pendingHeight = null
                            }
                            pressed.forEach { it.consume() }
                            continue
                        }
                        if (lifting != null) {
                            if (pendingHeight != null) {
                                currentOnHeight(lifting!!, pendingHeight!!)
                                pendingHeight = null
                            }
                            lifting = null
                            spent = true
                            pressed.forEach { it.consume() }
                            continue
                        }
                        val change = pressed.first()
                        if (!dragging &&
                            (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                        ) {
                            dragging = true
                            if (hit != null) {
                                draggingSource = hit
                                // Keep the point where the finger took
                                // it: centre minus fingertip, on screen.
                                grab = (if (hit) srcSeen else lisSeen).point - down.position
                            }
                        }
                        if (!dragging) continue
                        if (hit != null) {
                            // Every sample the finger left between frames,
                            // not just the last: the point walks the same
                            // path the finger took, at the finger's pace.
                            // The camera is the latest drawn, so a room
                            // still growing under a preset change is the
                            // room the finger is measured against.
                            val live = lastCamera[0] ?: camera
                            val samples = change.historical.map { it.position } + change.position
                            val height = if (hit) sourceHeightAt else listenerHeightAt
                            for (sample in samples) {
                                // Back through the projection at the
                                // point's own height — not the floor
                                // beneath it. The floor inverse made
                                // the point outrun the finger by the
                                // height parallax and slide along the
                                // walls against it; at its own plane
                                // the centre follows the finger exactly,
                                // same direction, same distance, at
                                // every orbit angle.
                                val plane = live.onPlane(sample + grab, height) ?: continue
                                val at = Offset(
                                    plane.x.coerceIn(-1f, 1f),
                                    plane.y.coerceIn(-1f, 1f),
                                )
                                if (hit) sourceAt = at else listenerAt = at
                                pending = at
                            }
                            // The picture follows the finger at once; the
                            // settings follow at frame pace, so publishing
                            // never makes the drag itself stutter. The
                            // release below always sends the final spot.
                            val now = change.uptimeMillis
                            if (pending != null && now - lastPublish >= 33L) {
                                lastPublish = now
                                currentOnMove(hit, pending!!.x, pending!!.y)
                                pending = null
                            }
                        } else {
                            val delta = change.positionChange()
                            // The room turns with the finger: the near
                            // side, the side the finger is on, travels
                            // the way the finger travels — drag left
                            // and the near wall comes left with you,
                            // drag down and it tips down. In this
                            // camera's axes that is yaw against the
                            // finger's x and pitch with its y.
                            var turned = yaw - delta.x * 0.35f
                            if (turned > 180f) turned -= 360f
                            if (turned < -180f) turned += 360f
                            yaw = turned
                            pitch = (pitch + delta.y * 0.3f).coerceIn(8f, 72f)
                        }
                        change.consume()
                    }
                    if (hit != null && pending != null) {
                        currentOnMove(hit, pending!!.x, pending!!.y)
                    }
                    if (lifting != null && pendingHeight != null) {
                        currentOnHeight(lifting!!, pendingHeight!!)
                    }
                    draggingSource = null
                    if (!dragging && hit == null) {
                        if (down.uptimeMillis - lastTap < 320L) {
                            yaw = HOME_YAW
                            pitch = HOME_PITCH
                        }
                        lastTap = down.uptimeMillis
                    }
                }
            } else Modifier),
        ) {
            val t = time.value
            val on = room.enabled
            val dim = if (on) 1f else 0.5f
            val camera = RoomCamera(size.width, size.height, yaw, pitch, roomScale)
            lastCamera[0] = camera

            drawRoomBox(camera, line, dim)
            // Guides through the selected point, held or not — the
            // same selection the Placing card below is editing. The
            // gallery picture stays quiet: no ring, guides or names.
            if (interactive) {
                if (draggingSource ?: selectedSource) {
                    drawRoomGuides(camera, sourceAt, tertiary)
                } else {
                    drawRoomGuides(camera, listenerAt, primary)
                }
            }
            drawFacingWedge(camera, listenerAt, line, dim)

            // Far point first, so the nearer one covers it as the room turns.
            val srcSeen = camera.project(sourceAt.x, sourceHeightAt, sourceAt.y)
            val lisSeen = camera.project(listenerAt.x, listenerHeightAt, listenerAt.y)
            if (srcSeen.depth >= lisSeen.depth) {
                drawRoomSource(
                    camera, sourceAt, sourceHeightAt, tertiary, line, if (interactive) musicLabel else null,
                    t, on, dim, interactive && selectedSource, draggingSource == true, !interactive,
                )
                drawRoomListener(
                    camera, listenerAt, listenerHeightAt, line, faint, if (interactive) youLabel else null,
                    dim, interactive && !selectedSource, draggingSource == false, !interactive, stage,
                )
            } else {
                drawRoomListener(
                    camera, listenerAt, listenerHeightAt, line, faint, if (interactive) youLabel else null,
                    dim, interactive && !selectedSource, draggingSource == false, !interactive, stage,
                )
                drawRoomSource(
                    camera, sourceAt, sourceHeightAt, tertiary, line, if (interactive) musicLabel else null,
                    t, on, dim, interactive && selectedSource, draggingSource == true, !interactive,
                )
            }
        }
        AnimatedVisibility(
            visible = away && interactive,
            modifier = Modifier.align(Alignment.TopEnd).padding(top = resetTopInset),
            enter = if (reducedMotion) fadeIn(tween(0)) else fadeIn(tween(180)) + scaleIn(tween(180), initialScale = 0.85f),
            exit = if (reducedMotion) fadeOut(tween(0)) else fadeOut(tween(150)) + scaleOut(tween(150), targetScale = 0.85f),
        ) {
            StagePill(
                onClick = {
                    // The points go home; the camera stays where
                    // the listener turned it to look from.
                    sourceAt = HOME_SOURCE
                    listenerAt = HOME_LISTENER
                    sourceHeightAt = HOME_SOURCE_HEIGHT
                    listenerHeightAt = HOME_LISTENER_HEIGHT
                    currentOnMove(true, HOME_SOURCE.x, HOME_SOURCE.y)
                    currentOnMove(false, HOME_LISTENER.x, HOME_LISTENER.y)
                    currentOnHeight(true, HOME_SOURCE_HEIGHT)
                    currentOnHeight(false, HOME_LISTENER_HEIGHT)
                },
            ) {
                Icon(ImageVector.vectorResource(AppIcons.RestartAlt), null, Modifier.size(15.dp))
                Spacer(Modifier.width(5.dp))
                Text("Reset", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

/**
 * The one pill that floats on an effect stage — Reset on the room,
 * Open room on its gallery card. Same shape, same surface, and no
 * ripple: the stage underneath is a picture, so a press shows
 * nothing behind the pill. The invisible 10dp ring is the touch
 * area, keeping the target past 48dp while the pill stays small.
 */
@Composable
internal fun StagePill(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(
        modifier
            .clip(RoundedCornerShape(50))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(10.dp),
    ) {
        Row(
            Modifier
                .clip(RoundedCornerShape(50))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            content()
        }
    }
}

private const val HOME_YAW = -28f
private const val HOME_PITCH = 24f
private val HOME_SOURCE = Offset(0f, 0.45f)
private val HOME_LISTENER = Offset(0f, -0.2f)

private const val HOME_SOURCE_HEIGHT = 0.42f
private const val HOME_LISTENER_HEIGHT = 0.39f

private val RoomEdges = arrayOf(
    intArrayOf(0, 1), intArrayOf(1, 3), intArrayOf(3, 2), intArrayOf(2, 0),
    intArrayOf(4, 5), intArrayOf(5, 7), intArrayOf(7, 6), intArrayOf(6, 4),
    intArrayOf(0, 4), intArrayOf(1, 5), intArrayOf(2, 6), intArrayOf(3, 7),
)

private fun DrawScope.drawRoomBox(camera: RoomCamera, line: Color, dim: Float) {
    // The floor grid.
    val grid = line.copy(alpha = 0.07f * dim)
    for (i in 0..4) {
        val at = -1f + i * 0.5f
        drawLine(grid, camera.project(at, 0f, -1f).point, camera.project(at, 0f, 1f).point, 1.dp.toPx())
        drawLine(grid, camera.project(-1f, 0f, at).point, camera.project(1f, 0f, at).point, 1.dp.toPx())
    }
    // The wire box, its far edges dimmer — most of what reads as depth.
    val corners = Array(8) { i ->
        camera.project(
            if (i and 1 == 0) -1f else 1f,
            if (i and 4 == 0) 0f else 1f,
            if (i and 2 == 0) -1f else 1f,
        )
    }
    val farthest = corners.maxOf { it.depth }
    for ((a, b) in RoomEdges) {
        val back = corners[a].depth == farthest || corners[b].depth == farthest
        drawLine(
            line.copy(alpha = (if (back) 0.16f else 0.32f) * dim),
            corners[a].point, corners[b].point, 1.dp.toPx(), cap = StrokeCap.Round,
        )
    }
}

private fun DrawScope.drawRoomGuides(camera: RoomCamera, at: Offset, color: Color) {
    val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
    val guide = color.copy(alpha = 0.24f)
    drawLine(guide, camera.project(-1f, 0f, at.y).point, camera.project(1f, 0f, at.y).point, 1.dp.toPx(), pathEffect = dash)
    drawLine(guide, camera.project(at.x, 0f, -1f).point, camera.project(at.x, 0f, 1f).point, 1.dp.toPx(), pathEffect = dash)
}

/** A soft wedge on the floor the way the listener faces: toward the front wall. */
private fun DrawScope.drawFacingWedge(camera: RoomCamera, at: Offset, line: Color, dim: Float) {
    val start = camera.project(at.x, 0f, at.y).point
    val path = Path()
    path.moveTo(start.x, start.y)
    for (step in -4..4) {
        val angle = step * 0.11f
        val p = camera.projectWorld(
            at.x * camera.halfX + sin(angle) * 0.55f,
            -camera.halfY,
            at.y * camera.halfZ + cos(angle) * 0.55f,
        ).point
        path.lineTo(p.x, p.y)
    }
    path.close()
    drawPath(
        path,
        Brush.radialGradient(
            listOf(line.copy(alpha = 0.10f * dim), Color.Transparent),
            center = start,
            radius = camera.pixels(camera.project(at.x, 0f, at.y), 0.55f) + 1f,
        ),
    )
}

private fun DrawScope.drawRoomStem(camera: RoomCamera, at: Offset, height: Float, color: Color, dim: Float) {
    val top = camera.project(at.x, height, at.y)
    val floor = camera.project(at.x, 0f, at.y)
    val rx = 8.dp.toPx() * floor.scale * camera.roomScale
    val ry = rx * (0.2f + 0.7f * camera.floorSquash)
    // The floor shadow in two soft layers, so its edge feathers
    // into the floor instead of ending in a hard stepped rim.
    drawOval(
        color.copy(alpha = 0.08f * dim),
        topLeft = Offset(floor.point.x - rx * 1.35f, floor.point.y - ry * 1.35f),
        size = Size(rx * 2.7f, ry * 2.7f),
    )
    drawOval(
        color.copy(alpha = 0.16f * dim),
        topLeft = Offset(floor.point.x - rx, floor.point.y - ry),
        size = Size(rx * 2f, ry * 2f),
    )
    drawLine(
        color.copy(alpha = 0.32f * dim), floor.point, top.point, 1.dp.toPx(),
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx())),
    )
}

/**
 * The music as a point of light: a soft glow that breathes while
 * the room plays, a solid core with a feathered edge, and a
 * highlight that fades instead of ending in a hard disc. Every
 * layer is a gradient or a low-alpha feather, so no edge steps —
 * at any depth, on any density. Sizes are dp scaled by depth and
 * by the room's own scale, never raw pixels: a bigger room
 * stands its walls further out in the same frame, and its points
 * grow with it, keeping their proportion of the room.
 */
private fun DrawScope.drawRoomSource(
    camera: RoomCamera,
    at: Offset,
    height: Float,
    color: Color,
    line: Color,
    label: TextLayoutResult?,
    t: Float,
    on: Boolean,
    dim: Float,
    selected: Boolean,
    held: Boolean,
    compact: Boolean,
) {
    drawRoomStem(camera, at, height, color, dim)
    val seen = camera.project(at.x, height, at.y)
    val r = (if (compact) 4.5f else 6f).dp.toPx() * seen.scale * camera.roomScale
    val pulse = if (on) 0.5f + 0.5f * sin(t * 2.2f) else 0f
    val glow = r * (2.35f + 0.35f * pulse)
    val glowAlpha = (0.36f + 0.10f * pulse) * dim
    drawCircle(
        Brush.radialGradient(
            0f to color.copy(alpha = glowAlpha),
            0.4f to color.copy(alpha = glowAlpha * 0.45f),
            0.75f to color.copy(alpha = glowAlpha * 0.14f),
            1f to Color.Transparent,
            center = seen.point, radius = glow,
        ),
        radius = glow, center = seen.point,
    )
    // Feathered rim under the core, so the solid edge melts into
    // the glow instead of cutting it.
    drawCircle(color.copy(alpha = 0.14f * dim), r + 1.dp.toPx(), seen.point)
    drawCircle(color.copy(alpha = 0.22f * dim), r + 0.4.dp.toPx(), seen.point)
    drawCircle(
        Brush.radialGradient(
            0f to color.copy(alpha = dim),
            0.8f to color.copy(alpha = dim),
            1f to color.copy(alpha = 0.88f * dim),
            center = seen.point + Offset(-r * 0.3f, -r * 0.3f),
            radius = r * 1.4f,
        ),
        radius = r, center = seen.point,
    )
    drawCircle(
        Brush.radialGradient(
            0f to Color.White.copy(alpha = 0.55f * dim),
            1f to Color.Transparent,
            center = seen.point + Offset(-r * 0.3f, -r * 0.3f),
            radius = r * 0.62f,
        ),
        radius = r * 0.62f,
        center = seen.point + Offset(-r * 0.3f, -r * 0.3f),
    )
    if (selected) drawSelectedRing(seen.point, r + 4.dp.toPx() * camera.roomScale, line, held)
    if (label != null) drawPointLabel(label, seen.point, r, line, dim, camera.roomScale)
}

/**
 * The selection ring: a soft halo under a crisp ring, in the
 * theme's own line colour so it reads on the stage in either
 * theme. Held under the finger, the halo deepens.
 */
private fun DrawScope.drawSelectedRing(at: Offset, radius: Float, line: Color, held: Boolean) {
    drawCircle(
        line.copy(alpha = if (held) 0.22f else 0.13f), radius, at,
        style = Stroke(3.5.dp.toPx()),
    )
    drawCircle(line.copy(alpha = 0.92f), radius, at, style = Stroke(1.5.dp.toPx()))
}

/** A point's name under it, centred, quiet. */
private fun DrawScope.drawPointLabel(
    label: TextLayoutResult,
    at: Offset,
    radius: Float,
    line: Color,
    dim: Float,
    roomScale: Float = 1f,
) {
    drawText(
        label,
        color = line.copy(alpha = 0.85f * dim),
        topLeft = Offset(at.x - label.size.width / 2f, at.y + radius + 5.dp.toPx() * roomScale),
    )
}

/**
 * The listener's head in headphones, built in room space so it
 * turns with the room. The camera stands behind them: from home
 * we see the back of the head — cups at the ears, the band over
 * the top, no face. Every part is drawn in depth order around an
 * opaque head: parts on the far side are covered by the head
 * itself, so turning the room brings the nose and eyes around
 * the silhouette gradually, occluded edge first — never fading
 * through the head, never popping in.
 */
private fun DrawScope.drawRoomListener(
    camera: RoomCamera,
    at: Offset,
    height: Float,
    line: Color,
    faint: Color,
    label: TextLayoutResult?,
    dim: Float,
    selected: Boolean,
    held: Boolean,
    compact: Boolean,
    stage: Color,
) {
    drawRoomStem(camera, at, height, line, dim)
    // The head is a thing in the room, so it grows with the room
    // the way the walls do, keeping its proportion of it.
    val headSize = 0.11f * camera.roomScale
    val cx = at.x * camera.halfX
    val cy = (height - 0.5f) * 2f * camera.halfY
    val cz = at.y * camera.halfZ
    val center = camera.projectWorld(cx, cy, cz)
    val radius = max(camera.pixels(center, headSize), (if (compact) 7f else 9f).dp.toPx() * camera.roomScale)

    class Part(val point: Offset, val depth: Float, val r: Float, val color: Color)
    fun part(right: Float, up: Float, forward: Float, partR: Float, color: Color): Part {
        val seen = camera.projectWorld(
            cx + right * headSize,
            cy + up * headSize,
            cz + forward * headSize,
        )
        return Part(seen.point, seen.depth, radius * partR, color)
    }

    val cup = faint.copy(alpha = dim)
    val parts = listOf(
        part(-1.02f, 0f, 0f, 0.38f, cup),
        part(1.02f, 0f, 0f, 0.38f, cup),
        part(0f, -0.05f, 1.02f, 0.20f, tertiarySkin(dim)),
        part(-0.36f, 0.22f, 0.86f, 0.09f, line.copy(alpha = 0.85f * dim)),
        part(0.36f, 0.22f, 0.86f, 0.09f, line.copy(alpha = 0.85f * dim)),
    )
    // Depth order around the head: far-side parts first, then the
    // opaque head covers them, then near-side parts over it.
    val (behind, front) = parts.partition { it.depth > center.depth }
    fun drawPart(part: Part) {
        // Feathered rim, then the part — small circles stay smooth.
        drawCircle(part.color.copy(alpha = part.color.alpha * 0.25f), part.r + 0.6.dp.toPx(), part.point)
        drawCircle(part.color, part.r, part.point)
    }
    behind.forEach { drawPart(it) }
    // The head itself is opaque: a stage-coloured base under the
    // shaded disc, so nothing behind it — nose, eyes, far cup —
    // can show through while the room turns. The dim off-state
    // still reads, shaded over the base instead of through it.
    drawCircle(stage, radius, center.point)
    drawCircle(line.copy(alpha = 0.12f * dim), radius + 0.8.dp.toPx(), center.point)
    drawCircle(
        Brush.radialGradient(
            0f to line.copy(alpha = 0.92f * dim),
            0.75f to faint.copy(alpha = 0.80f * dim),
            1f to faint.copy(alpha = 0.70f * dim),
            center = center.point + Offset(-radius * 0.35f, -radius * 0.4f),
            radius = radius * 1.7f,
        ),
        radius = radius, center = center.point,
    )
    front.forEach { drawPart(it) }

    val left = part(-1.02f, 0.25f, 0f, 0f, cup).point
    val right = part(1.02f, 0.25f, 0f, 0f, cup).point
    val top = part(0f, 1.25f, 0f, 0f, cup).point
    val control = top * 2f - (left + right) / 2f
    val band = Path().apply {
        moveTo(left.x, left.y)
        quadraticTo(control.x, control.y, right.x, right.y)
    }
    val bandWidth = max(1.5.dp.toPx(), radius * 0.16f)
    drawPath(band, line.copy(alpha = 0.20f * dim), style = Stroke(bandWidth + 1.dp.toPx(), cap = StrokeCap.Round))
    drawPath(band, line.copy(alpha = 0.9f * dim), style = Stroke(bandWidth, cap = StrokeCap.Round))
    if (selected) drawSelectedRing(center.point, radius + 6.dp.toPx() * camera.roomScale, line, held)
    if (label != null) drawPointLabel(label, center.point, radius, line, dim, camera.roomScale)
}

private fun tertiarySkin(dim: Float): Color = Color(0xFFF2C6B4).copy(alpha = dim)
