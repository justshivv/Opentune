package com.opentune.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.opentune.data.settings.ReverbLevel
import com.opentune.data.settings.RoomSettings
import com.opentune.data.settings.SoundSettings
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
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
 * The 3D room itself: a wire room seen from a camera the finger can
 * orbit, the music standing where it was placed and the listener
 * hearing it from theirs. Dragging a point moves it on the floor
 * under the finger exactly — the grab offset is kept, so the point
 * never jumps to the fingertip — and dragging the empty room turns
 * the camera around it. Double-tapping the empty room returns the
 * camera home. The picture is the control, not an illustration.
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
    roomScale: Float = 1f,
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
        min(width, height) / 2f * 1.05f *
                sqrt(CAMERA_DISTANCE * CAMERA_DISTANCE - radius * radius) / radius
    }

    /** How flat the floor looks from this height, 0 edge-on to 1 straight down. */
    val floorSquash: Float = abs(pitchSin)

    class Seen(val point: Offset, val depth: Float, val scale: Float)

    /** A room point on screen: x and z -1..1, y 0 at the floor to 1 at the ceiling. */
    fun project(x: Float, y: Float, z: Float): Seen =
        projectWorld(x * halfX, (y - 0.5f) * 2f * halfY, z * halfZ)

    fun projectWorld(wx: Float, wy: Float, wz: Float): Seen {
        val x1 = wx * yawCos - wz * yawSin
        val z1 = wx * yawSin + wz * yawCos
        val y2 = wy * pitchCos - z1 * pitchSin
        val depth = CAMERA_DISTANCE - (wy * pitchSin + z1 * pitchCos)
        val k = focal / depth
        return Seen(Offset(center.x + x1 * k, center.y - y2 * k), depth, CAMERA_DISTANCE / depth)
    }

    /** Pixels a room-unit size spans at a seen point. */
    fun pixels(at: Seen, worldSize: Float): Float = focal * worldSize / at.depth

    /**
     * Where a finger meets the floor, back in room x/z. The exact
     * inverse of [project] at floor level, under the current camera.
     */
    fun onFloor(at: Offset): Offset? {
        val a = (at.x - center.x) / focal
        val b = -(at.y - center.y) / focal
        // Camera basis in room terms: right, up, and toward the eye.
        val rightX = yawCos; val rightZ = -yawSin
        val upX = -pitchSin * yawSin; val upY = pitchCos; val upZ = -pitchSin * yawCos
        val eyeX = pitchCos * yawSin; val eyeY = pitchSin; val eyeZ = pitchCos * yawCos
        val camX = CAMERA_DISTANCE * eyeX
        val camY = CAMERA_DISTANCE * eyeY
        val camZ = CAMERA_DISTANCE * eyeZ
        val dirX = a * rightX + b * upX - eyeX
        val dirY = b * upY - eyeY
        val dirZ = a * rightZ + b * upZ - eyeZ
        if (abs(dirY) < 1e-4f) return null
        val t = (-halfY - camY) / dirY
        if (t <= 0f) return null
        return Offset((camX + dirX * t) / halfX, (camZ + dirZ * t) / halfZ)
    }

    companion object {
        // The room's half sizes; a little wider than deep, ceiling lower.
        const val HALF_X = 1.05f
        const val HALF_Y = 0.62f
        const val HALF_Z = 0.92f
        const val CAMERA_DISTANCE = 3.4f
    }
}

@Composable
internal fun RoomPreview(
    room: RoomSettings,
    time: State<Float>,
    onMove: (source: Boolean, x: Float, y: Float) -> Unit,
    modifier: Modifier = Modifier,
    reducedMotion: Boolean = false,
    interactive: Boolean = true,
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    val line = MaterialTheme.colorScheme.onSurface

    var yaw by rememberSaveable { mutableFloatStateOf(HOME_YAW) }
    var pitch by rememberSaveable { mutableFloatStateOf(HOME_PITCH) }
    var draggingSource by remember { mutableStateOf<Boolean?>(null) }
    // Drawn positions: the finger's own, updated the moment it moves.
    var sourceAt by remember { mutableStateOf(Offset(room.sourceX, room.sourceY)) }
    var listenerAt by remember { mutableStateOf(Offset(room.listenerX, room.listenerY)) }
    LaunchedEffect(room.sourceX, room.sourceY, room.listenerX, room.listenerY) {
        if (draggingSource == null) {
            sourceAt = Offset(room.sourceX, room.sourceY)
            listenerAt = Offset(room.listenerX, room.listenerY)
        }
    }
    val currentOnMove by rememberUpdatedState(onMove)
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
            abs(listenerAt.y - HOME_LISTENER.y) > 0.001f

    Box(modifier) {
        Canvas(
            Modifier.fillMaxSize().then(if (interactive) Modifier.pointerInput(Unit) {
                var lastTap = 0L
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val camera = lastCamera[0] ?: return@awaitEachGesture
                    val reach = 40.dp.toPx()
                    val srcSeen = camera.project(sourceAt.x, SOURCE_HEIGHT, sourceAt.y)
                    val lisSeen = camera.project(listenerAt.x, LISTENER_HEIGHT, listenerAt.y)
                    val srcDistance = (down.position - srcSeen.point).getDistance()
                    val lisDistance = (down.position - lisSeen.point).getDistance()
                    val hit: Boolean? = when {
                        srcDistance <= reach && srcDistance <= lisDistance -> true
                        lisDistance <= reach -> false
                        else -> null
                    }
                    var dragging = false
                    var grab = Offset.Zero
                    var lastPublish = 0L
                    var pending: Offset? = null
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.pressed } ?: break
                        if (!dragging &&
                            (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                        ) {
                            dragging = true
                            if (hit != null) {
                                draggingSource = hit
                                // Keep the point where the finger took it:
                                // the offset between point and fingertip
                                // rides along for the whole drag.
                                val floor = camera.onFloor(down.position)
                                val at = if (hit) sourceAt else listenerAt
                                grab = if (floor != null) at - floor else Offset.Zero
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
                            for (sample in samples) {
                                val floor = live.onFloor(sample) ?: continue
                                val at = Offset(
                                    (floor.x + grab.x).coerceIn(-1f, 1f),
                                    (floor.y + grab.y).coerceIn(-1f, 1f),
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
                            // The room turns with the finger: drag left
                            // and its left side comes toward you.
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
            // Guides through whichever point the finger holds.
            when (draggingSource) {
                true -> drawRoomGuides(camera, sourceAt, tertiary)
                false -> drawRoomGuides(camera, listenerAt, primary)
                null -> Unit
            }
            drawFacingWedge(camera, listenerAt, line, dim)

            // Far point first, so the nearer one covers it as the room turns.
            val srcSeen = camera.project(sourceAt.x, SOURCE_HEIGHT, sourceAt.y)
            val lisSeen = camera.project(listenerAt.x, LISTENER_HEIGHT, listenerAt.y)
            if (srcSeen.depth >= lisSeen.depth) {
                drawRoomSource(camera, sourceAt, tertiary, primary, t, on, dim, draggingSource == true)
                drawRoomListener(camera, listenerAt, line, faint, primary, dim, draggingSource == false)
            } else {
                drawRoomListener(camera, listenerAt, line, faint, primary, dim, draggingSource == false)
                drawRoomSource(camera, sourceAt, tertiary, primary, t, on, dim, draggingSource == true)
            }
        }
        AnimatedVisibility(
            visible = away && interactive,
            modifier = Modifier.align(Alignment.TopEnd),
            enter = if (reducedMotion) fadeIn(tween(0)) else fadeIn(tween(180)) + scaleIn(tween(180), initialScale = 0.85f),
            exit = if (reducedMotion) fadeOut(tween(0)) else fadeOut(tween(150)) + scaleOut(tween(150), targetScale = 0.85f),
        ) {
            StagePill(
                onClick = {
                    // The points go home; the camera stays where
                    // the listener turned it to look from.
                    sourceAt = HOME_SOURCE
                    listenerAt = HOME_LISTENER
                    currentOnMove(true, HOME_SOURCE.x, HOME_SOURCE.y)
                    currentOnMove(false, HOME_LISTENER.x, HOME_LISTENER.y)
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
private val HOME_SOURCE = Offset(0f, 0.55f)
private val HOME_LISTENER = Offset(0f, -0.45f)

private const val SOURCE_HEIGHT = 0.42f
private const val LISTENER_HEIGHT = 0.20f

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
    val guide = color.copy(alpha = 0.30f)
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
    val rx = 9.dp.toPx() * floor.scale
    val ry = rx * (0.2f + 0.7f * camera.floorSquash)
    drawOval(
        color.copy(alpha = 0.20f * dim),
        topLeft = Offset(floor.point.x - rx, floor.point.y - ry),
        size = Size(rx * 2f, ry * 2f),
    )
    drawLine(
        color.copy(alpha = 0.35f * dim), floor.point, top.point, 1.dp.toPx(),
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx())),
    )
}

private fun DrawScope.drawRoomSource(
    camera: RoomCamera,
    at: Offset,
    color: Color,
    wave: Color,
    t: Float,
    on: Boolean,
    dim: Float,
    held: Boolean,
) {
    drawRoomStem(camera, at, SOURCE_HEIGHT, color, dim)
    val seen = camera.project(at.x, SOURCE_HEIGHT, at.y)
    if (on) {
        for (k in 0 until 3) {
            val f = (t * 0.35f + k / 3f) % 1f
            ring(seen.point, (10f + f * 64f) * seen.scale, wave.copy(alpha = 0.26f * (1f - f)), 1.6f)
        }
    }
    val r = 7.dp.toPx() * seen.scale
    val glow = r * 3.2f
    drawCircle(
        Brush.radialGradient(
            listOf(color.copy(alpha = 0.45f * dim), Color.Transparent),
            center = seen.point, radius = glow,
        ),
        radius = glow, center = seen.point,
    )
    drawCircle(color.copy(alpha = dim), r, seen.point)
    drawCircle(
        Color.White.copy(alpha = 0.6f * dim), r * 0.32f,
        seen.point + Offset(-r * 0.3f, -r * 0.3f),
    )
    if (held) {
        drawCircle(Color.White.copy(alpha = 0.9f), r + 5.dp.toPx(), seen.point, style = Stroke(1.5.dp.toPx()))
    }
}

/**
 * The listener's head in headphones, built in room space so it turns
 * with the room: cups at the ears, nose toward the front wall, the
 * band over the top. Parts behind the head draw before it.
 */
private fun DrawScope.drawRoomListener(
    camera: RoomCamera,
    at: Offset,
    line: Color,
    faint: Color,
    heldColor: Color,
    dim: Float,
    held: Boolean,
) {
    drawRoomStem(camera, at, LISTENER_HEIGHT, line, dim)
    val headSize = 0.11f
    val cx = at.x * camera.halfX
    val cy = (LISTENER_HEIGHT - 0.5f) * 2f * camera.halfY
    val cz = at.y * camera.halfZ
    val center = camera.projectWorld(cx, cy, cz)
    val radius = max(camera.pixels(center, headSize), 10.dp.toPx())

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
    val (behind, front) = parts.partition { it.depth > center.depth }
    behind.forEach { drawCircle(it.color, it.r, it.point) }
    drawCircle(
        Brush.radialGradient(
            listOf(line.copy(alpha = 0.92f * dim), faint.copy(alpha = 0.75f * dim)),
            center = center.point + Offset(-radius * 0.35f, -radius * 0.4f),
            radius = radius * 1.7f,
        ),
        radius = radius, center = center.point,
    )
    front.forEach { drawCircle(it.color, it.r, it.point) }

    val left = part(-1.02f, 0.25f, 0f, 0f, cup).point
    val right = part(1.02f, 0.25f, 0f, 0f, cup).point
    val top = part(0f, 1.25f, 0f, 0f, cup).point
    val control = top * 2f - (left + right) / 2f
    drawPath(
        Path().apply {
            moveTo(left.x, left.y)
            quadraticTo(control.x, control.y, right.x, right.y)
        },
        line.copy(alpha = 0.9f * dim),
        style = Stroke(max(1.5.dp.toPx(), radius * 0.16f), cap = StrokeCap.Round),
    )
    if (held) {
        drawCircle(heldColor.copy(alpha = 0.9f), radius + 6.dp.toPx(), center.point, style = Stroke(1.5.dp.toPx()))
    }
}

private fun tertiarySkin(dim: Float): Color = Color(0xFFF2C6B4).copy(alpha = dim)
