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
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.withFrameNanos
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
import androidx.compose.ui.platform.LocalDensity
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
import com.opentune.playback.AudioLevels
import com.opentune.playback.PlaybackRequests
import com.opentune.playback.dsp.OrbitTurn
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import com.opentune.ui.theme.tr
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The one stage every effect example stands on: the same height
 * and the same inset inside its card, on the gallery and on the
 * transition page alike, so no example reads bigger or smaller
 * than another. The room's own page is a workspace for placing
 * points by hand, not an example card, and keeps its taller
 * stage; a waiting blend card grows into this height as it opens.
 */
internal val EffectStageHeight = 132.dp
internal val EffectStageInset = 12.dp

/**
 * What drives a picture, declared once here so every gate
 * judges every card the same way. Ambient pictures move on
 * their own and follow the song: pausing settles them.
 * Setting-driven pictures move because a hand is placing a
 * value; the pause gate never holds them, so they answer the
 * hand while the song stands paused. Visibility, covering,
 * Reduce animation and Lite mode hold both kinds alike.
 */
internal enum class PreviewKind { AMBIENT, SETTING_DRIVEN }

internal object PreviewKinds {
    private val settingDriven = setOf(
        "Clarity", "Spatial audio", "Crossfeed", "Mixer", "Reverb", "3D room",
        "Effects performance",
    )

    fun forCard(title: String): PreviewKind =
        if (title in settingDriven) PreviewKind.SETTING_DRIVEN else PreviewKind.AMBIENT
}

/**
 * The song itself, followed once for every picture: the level
 * being heard right now and the punch of its hits, read from
 * the measured slices at the heard position. The follower
 * rises fast and falls slow, against a slower baseline, so a
 * hit stands out from the passage around it; with no song
 * sounding both rest at zero and the pictures fall back to
 * their idle motion. Read only inside the draw phase.
 */
internal object PreviewSong {
    val level = mutableFloatStateOf(0f)
    val punch = mutableFloatStateOf(0f)
    val live = mutableStateOf(false)
    private var slow = 0f

    internal fun step(dtSeconds: Float) {
        val pos = PlaybackRequests.heardPosition?.invoke()
        val raw = if (PlaybackRequests.playing?.invoke() == true && pos != null) {
            AudioLevels.atSmooth(pos)?.level?.coerceIn(0f, 1f)
        } else {
            null
        }
        live.value = raw != null
        val target = raw ?: 0f
        // Per-frame coefficients, normalised by elapsed time so
        // the feel is the same at every refresh rate.
        val frames = (dtSeconds * 60f).coerceIn(0f, 3f)
        val rise = 1f - 0.5f.pow(frames)
        val fall = 1f - 0.88f.pow(frames)
        val now = level.floatValue
        level.floatValue = now + (target - now) * if (target > now) rise else fall
        slow += (target - slow) * (1f - 0.97f.pow(frames))
        val candidate = ((target - 1.25f * slow) * 6f).coerceIn(0f, 1f)
        punch.floatValue = if (candidate > punch.floatValue) {
            candidate
        } else {
            (punch.floatValue - 3f * dtSeconds).coerceAtLeast(0f)
        }
    }
}

/**
 * The moving pictures on Audio Lab's effect cards. Each one draws what
 * its effect actually does to the sound — the orbit at its real period,
 * the clarity curve, the stereo field widening, the room the music
 * stands in — never a decoration that promises more than the DSP gives.
 *
 * Smooth without costing the phone: every picture shares the one
 * PreviewMotion clock below, read only inside the draw phase so a
 * step repaints pictures and recomposes nothing.
 *
 * The one motion system every effect picture shares. A single
 * clock loop serves the whole page instead of one loop per card.
 * It steps on every display frame — 60, 90 or 120 a second,
 * whatever the screen gives — so the pictures move as smoothly
 * as the scroll beside them. Only while the display is really
 * missing frames does it step down, to about 30 a second and
 * then 20, and it climbs back as soon as frames recover, so a
 * weak phone spends its frame budget on scrolling and sound
 * rather than on pictures. It runs only while at least one
 * picture is active or settling — on screen, the page not
 * covered — and stops dead under Reduce animation, sleeping
 * with no wake-ups at all while nothing needs a frame.
 *
 * Each picture keeps its own place in time. Switching its
 * effect off in view never freezes it mid-pose: its time
 * settles to rest over one bounded window while its eased
 * values reach their rest pose, then stands still. Pausing
 * the song holds every ambient picture the same way, and resuming
 * picks each one up from the pose it reached. Off screen,
 * or on a still page, it freezes at once. When it returns
 * it resumes from where it stopped instead of snapping to
 * the shared clock's present. Times are read only inside
 * the draw phase, so a step repaints pictures and
 * recomposes nothing.
 */
internal class PreviewMotion {
    internal val pictures = ArrayList<PreviewPicture>()
    internal var wake by mutableIntStateOf(0)
        private set
    internal var working = false

    // A loaded song standing paused holds every picture: each
    // settles to rest and stands, then resumes from the pose
    // it reached when the song plays again. No song loaded
    // holds nothing — the pictures show their effect as
    // before, so configuring before playing still moves.
    internal var songHeld = false
        private set

    internal fun setSongHeld(held: Boolean) {
        if (held == songHeld) return
        songHeld = held
        for (picture in pictures) picture.refresh(songHeld, covered)
        wakeIfNeeded()
    }

    // The full player standing over the page: pictures freeze
    // where they stand, as off screen, and resume from the
    // same pose when it comes down. No unseen settle.
    internal var covered = false
        private set

    internal fun setCovered(now: Boolean) {
        if (now == covered) return
        covered = now
        for (picture in pictures) picture.refresh(songHeld, covered)
        wakeIfNeeded()
    }

    // Development counters: frames seen, steps written and the
    // step the clock last settled on, so smoothness is measured
    // in numbers instead of argued from feel.
    internal var framesSeen = 0L
    internal var stepsWritten = 0L
    internal var stepMs = 0L

    internal fun register(picture: PreviewPicture) {
        if (picture !in pictures) pictures.add(picture)
        wakeIfNeeded()
    }

    internal fun unregister(picture: PreviewPicture) {
        pictures.remove(picture)
    }

    internal fun wakeIfNeeded() {
        if (!working && pictures.any { it.needsFrames }) wake++
    }

    /** Advances every picture that needs this step; false when the page can sleep. */
    internal fun advance(dtSeconds: Float): Boolean {
        var needsMore = false
        for (picture in pictures) {
            if (picture.advance(dtSeconds)) needsMore = true
        }
        return needsMore
    }
}

/**
 * One picture's place in time. While its feature is on it runs
 * at full rate. When the feature goes off in front of the
 * listener it does not freeze mid-pose: it settles for one
 * bounded window, its rate easing to rest on a cosine while
 * the picture's own eased on/shown values reach their rest
 * pose, and only then stands still. Switching back on during
 * the settle resumes from the exact pose reached, the rate
 * ramping back up instead of snapping. Pausing the song holds
 * the picture through the same settle, and resuming ramps it
 * back up from the pose reached — its place in time is never
 * reset. The gates compose without interference: leaving the
 * screen or a still page (Reduce animation, Lite mode, page
 * not landed) freezes at once with no unseen settle, and
 * coming back still paused or still off stands where it
 * stood instead of settling again.
 */
internal class PreviewPicture(
    internal val kind: PreviewKind = PreviewKind.AMBIENT,
) {
    internal val time = mutableFloatStateOf(0f)
    private var running = false
    private var settling = false
    private var settleElapsed = 0f
    private var settleFromRate = 1f
    private var rate = 0f
    private var rampFromRate = 0f
    private var rampElapsed = PREVIEW_RAMP_SECONDS

    // The last gates composition handed over, so a song pause
    // or resume re-judges this picture exactly as it stands,
    // without waiting for its card to recompose.
    private var lastActive = false
    private var lastVisible = false
    private var lastStill = true
    private var lastSongHeld = false
    private var lastCovered = false

    internal val needsFrames: Boolean
        get() = running || settling

    internal fun refresh(songHeld: Boolean, covered: Boolean) {
        update(lastActive, lastVisible, lastStill, songHeld, covered)
    }

    internal fun update(
        active: Boolean,
        visible: Boolean,
        still: Boolean,
        songHeld: Boolean,
        covered: Boolean = false,
    ) {
        lastActive = active
        lastVisible = visible
        lastStill = still
        lastSongHeld = songHeld
        lastCovered = covered
        // Only ambient pictures follow the song's pause; a
        // setting-driven picture answers the hand regardless.
        val held = songHeld && kind == PreviewKind.AMBIENT
        val wasRunning = running
        if (active && visible && !still && !covered && !held) {
            if (!running) {
                rampFromRate = rate
                rampElapsed = 0f
            }
            running = true
            settling = false
        } else if (visible && !still && !covered && (wasRunning || settling) && (!active || held)) {
            if (wasRunning) {
                settling = true
                settleElapsed = 0f
                settleFromRate = rate.coerceIn(0f, 1f)
            }
            running = false
        } else {
            running = false
            settling = false
            rate = 0f
        }
    }

    internal fun advance(dtSeconds: Float): Boolean {
        if (dtSeconds <= 0f) return needsFrames
        if (running) {
            if (rampElapsed < PREVIEW_RAMP_SECONDS) {
                rampElapsed = (rampElapsed + dtSeconds).coerceAtMost(PREVIEW_RAMP_SECONDS)
                val f = rampElapsed / PREVIEW_RAMP_SECONDS
                val eased = f * f * (3f - 2f * f)
                rate = rampFromRate + (1f - rampFromRate) * eased
            } else {
                rate = 1f
            }
            time.floatValue += dtSeconds * rate
            return true
        }
        if (settling) {
            settleElapsed += dtSeconds
            val f = (settleElapsed / PREVIEW_SETTLE_SECONDS).coerceIn(0f, 1f)
            rate = settleFromRate * 0.5f * (1f + cos(PI.toFloat() * f))
            time.floatValue += dtSeconds * rate
            if (f >= 1f) {
                settling = false
                rate = 0f
            }
            return settling
        }
        return false
    }
}

/** How long a picture takes to come to rest after its feature goes off. */
internal const val PREVIEW_SETTLE_SECONDS = 0.72f

/** How long a picture takes to reach full rate after switching on. */
private const val PREVIEW_RAMP_SECONDS = 0.2f

/**
 * Whether the page the pictures live on has landed: its page
 * transition finished and whole frames of the settled page
 * presented. The one settings page switch provides it, so every
 * picture on every page (Audio effects, Transition, the room)
 * stands as a still first frame while its page is still moving
 * in, and only starts to move once the page is truly there —
 * the transition never competes with a clock, a spring or a
 * repaint. Outside that switch a picture is live at once, as
 * before.
 */
internal val LocalPreviewLive = compositionLocalOf { true }

/** The page's shared picture clock; one per page that shows previews. */
@Composable
internal fun rememberPreviewMotion(still: Boolean): PreviewMotion {
    val motion = remember { PreviewMotion() }
    PreviewClockHost(motion, still)
    return motion
}

/**
 * Runs one page's picture clock while the page asks for it: a
 * picture running or settling, the page landed, and nothing
 * holding the pictures still — Reduce animation or Lite mode.
 * Kept apart from the clock itself so a page whose cards come
 * and go with its list can host the loop above the list, where
 * scrolling a card away never stops the pictures that remain.
 * The loop sleeps the moment no picture needs a frame; a
 * picture switching on wakes it again.
 */
@Composable
internal fun PreviewClockHost(motion: PreviewMotion, still: Boolean) {
    val live = LocalPreviewLive.current
    // The song's own state, published by the service: a loaded
    // song standing paused holds every picture on the page,
    // and resuming wakes the clock from sleep with no polling.
    // Collecting here, once per page, keeps the cards out of
    // it — a pause recomposes this host and nothing else.
    // Collected directly, not through recomposition: a pause
    // pressed with the page open reaches the clock at once,
    // and a resume wakes it from sleep. The same for the
    // player covering the page.
    LaunchedEffect(motion) {
        PlaybackRequests.songPlaying.collect { motion.setSongHeld(it == false) }
    }
    LaunchedEffect(motion) {
        PlaybackRequests.pageCovered.collect { motion.setCovered(it) }
    }
    DisposableEffect(motion) {
        AudioLevels.hold()
        onDispose { AudioLevels.release() }
    }
    val wake = motion.wake
    LaunchedEffect(wake, still, live) {
        if (still || !live) {
            motion.working = false
            return@LaunchedEffect
        }
        motion.working = true
        try {
            var last = -1L
            var shown = -1L
            var frameMs = 16f
            var needsMore = true
            while (needsMore) {
                withFrameMillis { frame ->
                    motion.framesSeen++
                    if (last < 0L) {
                        last = frame
                        shown = frame
                    }
                    // How long frames are really taking, smoothed:
                    // quick to notice a display missing its rate,
                    // quicker to forgive it, so the step down below
                    // is a shelter while frames struggle and never
                    // a ceiling the pictures live under.
                    val delta = (frame - last).coerceIn(1L, 250L).toFloat()
                    frameMs += (delta - frameMs) * if (delta > frameMs) 0.08f else 0.16f
                    last = frame
                    val step =
                        when {
                            frameMs > 40f -> 50L
                            frameMs > 24f -> 33L
                            else -> 0L
                        }
                    motion.stepMs = step
                    if (frame - shown >= step) {
                        // A hitch never becomes a jump: one step
                        // carries at most 50ms of picture time.
                        val dt = (frame - shown).coerceAtMost(50L) / 1000f
                        PreviewSong.step(dt)
                        needsMore = motion.advance(dt)
                        motion.stepsWritten++
                        shown = frame
                    }
                }
            }
        } finally {
            motion.working = false
        }
    }
}

/**
 * One picture's place in the shared time: advancing only while
 * [active] and [visible] on a live page, settling smoothly to
 * rest when the feature goes off in view, standing still —
 * and unrepainted — otherwise. The returned time is read only
 * inside the draw phase, so a step repaints the picture and
 * recomposes nothing.
 */
@Composable
internal fun PreviewMotion.rememberTime(
    active: Boolean,
    visible: Boolean,
    still: Boolean,
    kind: PreviewKind = PreviewKind.AMBIENT,
): State<Float> {
    val picture = remember { PreviewPicture(kind) }
    DisposableEffect(this, picture) {
        register(picture)
        onDispose { unregister(picture) }
    }
    SideEffect {
        picture.update(active, visible, still, songHeld, covered)
        wakeIfNeeded()
    }
    return picture.time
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

private fun DrawScope.dot(
    at: Offset,
    radius: Float,
    color: Color,
) = drawCircle(color, radius, at)

private fun DrawScope.ring(
    at: Offset,
    radius: Float,
    color: Color,
    width: Float = 1.5f,
) = drawCircle(color, radius, at, style = Stroke(width))

/**
 * A point of sound with its halo: the one mark every picture uses
 * for the thing that moves, so the eye learns it once. Sizes are
 * the caller's, in pixels already scaled to the stage.
 */
private fun DrawScope.glowDot(
    at: Offset,
    radius: Float,
    color: Color,
    strength: Float = 1f,
) {
    dot(at, radius * 2.4f, color.copy(alpha = 0.16f * strength))
    dot(at, radius * 1.55f, color.copy(alpha = 0.28f * strength))
    dot(at, radius, color.copy(alpha = (0.95f * strength).coerceAtMost(1f)))
    dot(
        Offset(at.x - radius * 0.32f, at.y - radius * 0.32f),
        radius * 0.34f,
        Color.White.copy(alpha = 0.75f * strength),
    )
}

/** The speed picture's accumulated travel, integrated frame by frame in the draw phase. */
private class SpeedTravel {
    var lastTime = Float.NaN
    var travel = 0f
}

/**
 * Speed and pitch as the two things they are: a record turning at
 * the chosen speed on the left, and the wave it sings on the
 * right, its cycles packed tighter the higher the pitch. The
 * record's label marker and light sweep go round once per turn,
 * faster as the speed rises; the wave travels at the same rate,
 * so a turntable link reads as one motion. At 1x both move at
 * the song's own rate — Normal is a playing record, not a
 * stopped one. One accumulated travel drives marker, light
 * and wave together: each frame adds the frame's time at the
 * eased shown speed, so changing speed accelerates or slows
 * the picture smoothly and the phase can never jump.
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
    val wavePath = remember { Path() }
    val fillPath = remember { Path() }
    val travel = remember { SpeedTravel() }
    Canvas(modifier) {
        val t = time.value
        // Integrate, never multiply: the phase is the sum of
        // each frame's time at the speed shown that frame, so
        // 1x travels at the normal rate and a speed change
        // bends the rate instead of jumping the pose. A frozen
        // clock adds nothing; a skipped frame adds at most one
        // capped step, matching the shared clock's own cap.
        if (travel.lastTime.isNaN()) travel.lastTime = t
        val dt = (t - travel.lastTime).coerceIn(0f, 0.05f)
        travel.lastTime = t
        travel.travel += dt * shownSpeed
        val discR = size.height * 0.37f
        val centre = Offset(discR + 20.dp.toPx(), size.height / 2f)
        // The record: dark body, fine grooves, a label, and the
        // light that sweeps it as it turns.
        dot(centre, discR, faint.copy(alpha = 0.16f))
        ring(centre, discR, faint.copy(alpha = 0.35f), 1.2f)
        for (g in 1..5) {
            ring(centre, discR * (0.44f + g * 0.105f), faint.copy(alpha = 0.16f), 1f)
        }
        rotate(travel.travel * 200f, centre) {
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
            dot(centre, discR * 0.30f, primary.copy(alpha = if (reduced) 0.55f else 0.92f))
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
            val amp = size.height * (0.16f + 0.12f * min(PreviewSong.level.floatValue, 1f))
            val cycles = 2.5f * shownPitch
            val phase = travel.travel * 2.4f
            drawLine(
                faint.copy(alpha = 0.30f),
                Offset(left, midY),
                Offset(right, midY),
                strokeWidth = 1.2f,
                pathEffect = SPEED_DASH,
            )
            val wave = wavePath.apply { reset() }
            val fill = fillPath.apply { reset(); moveTo(left, midY) }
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
                tertiary.copy(alpha = if (reduced) 0.60f else 0.95f),
                style = Stroke(2.4f, cap = StrokeCap.Round),
            )
        }
    }
}

/**
 * Loudness's own picture: the level history scrolling in,
 * faint where it came in and solid where it goes out, lifted
 * by the chosen volume level and held under the dashed
 * ceiling, mirrored around the middle like a waveform. The
 * meter at the right edge shows how far the song playing
 * now was turned down.
 */
private class LoudnessHistory {
    val values = FloatArray(56)
    var head = 0
    var lastSample = -1f
}

@Composable
internal fun LoudnessPreview(
    on: Boolean,
    boostDb: Float,
    reductionDb: Float,
    time: State<Float>,
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
) {
    val primary = MaterialTheme.colorScheme.primary
    val faint = MaterialTheme.colorScheme.onSurface
    val shown by animateFloatAsState(
        if (on) 1f else 0f,
        tween(if (reduced) 0 else 400),
        label = "loudnessOn",
    )
    val history = remember { LoudnessHistory() }
    val density = LocalDensity.current
    val dash =
        remember(density) {
            with(density) { PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())) }
        }
    Canvas(modifier) {
        val t = time.value
        // One new bar every 1/24s of picture time; the clock
        // only runs while the card is seen, so the history
        // never advances unseen and resumes where it stood.
        if (history.lastSample < 0f) history.lastSample = t
        var steps = 0
        while (t - history.lastSample >= 1f / 24f && steps < history.values.size) {
            history.lastSample += 1f / 24f
            val at = history.lastSample
            val v = if (PreviewSong.live.value) {
                2.6f * PreviewSong.level.floatValue
            } else {
                0.18f + 0.12f * sin(at * 2.1f) + 0.1f * sin(at * 5.3f + 1f) + 0.06f * sin(at * 11f)
            }
            history.values[history.head] = v.coerceIn(0.005f, 1.4f)
            history.head = (history.head + 1) % history.values.size
            steps++
        }
        if (t - history.lastSample >= 1f / 24f) history.lastSample = t
        val w = size.width
        val h = size.height
        val top = 18.dp.toPx()
        val bottom = h - 14.dp.toPx()

        fun yOf(db: Float) = bottom - ((db + 42f) / 42f).coerceIn(0f, 1f) * (bottom - top)
        val ceiling = yOf(-0.5f)
        val n = history.values.size
        val barW = (w - 24.dp.toPx()) / n
        for (k in 0 until n) {
            val v = history.values[(history.head + k) % n]
            val inDb = 20f * log10(max(v, 1e-4f))
            val outDb = (inDb + boostDb * shown).coerceAtMost(-0.5f)
            val x = 12.dp.toPx() + k * barW
            val yIn = yOf(min(inDb, 0f))
            val yOut = yOf(outDb)
            val mid = (top + bottom) / 2f
            val inHalf = (bottom - yIn) / 2f
            val outHalf = (bottom - yOut) / 2f
            drawRoundRect(
                faint.copy(alpha = 0.12f),
                Offset(x, mid - inHalf),
                Size(barW * 0.62f, inHalf * 2),
                CornerRadius(barW * 0.3f),
            )
            val limited = shown > 0.5f && outDb >= -0.6f
            drawRoundRect(
                if (limited) primary else primary.copy(alpha = 0.72f),
                Offset(x, mid - outHalf),
                Size(barW * 0.62f, outHalf * 2),
                CornerRadius(barW * 0.3f),
            )
        }
        val mid = (top + bottom) / 2f
        val half = (bottom - ceiling) / 2f
        drawLine(
            faint.copy(alpha = 0.3f * shown + 0.08f),
            Offset(10.dp.toPx(), mid - half),
            Offset(w - 10.dp.toPx(), mid - half),
            1.dp.toPx(),
            pathEffect = dash,
        )
        drawLine(
            faint.copy(alpha = 0.3f * shown + 0.08f),
            Offset(10.dp.toPx(), mid + half),
            Offset(w - 10.dp.toPx(), mid + half),
            1.dp.toPx(),
            pathEffect = dash,
        )
        val reduction = reductionDb.coerceIn(0f, 12f) / 12f * shown
        if (reduction > 0.01f) {
            val meterH = (bottom - top) * reduction
            drawRoundRect(
                primary.copy(alpha = 0.85f),
                Offset(w - 7.dp.toPx(), top),
                Size(3.dp.toPx(), meterH),
                CornerRadius(2.dp.toPx()),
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
    val curvePath = remember { Path() }
    val fillPath = remember { Path() }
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
        drawFilledCurve(left, right, midY, primary, 0.35f + 0.60f * shown, curvePath, fillPath) { curveY(it) }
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

private fun expBump(
    x: Float,
    centre: Float,
    width: Float,
): Float {
    val d = (x - centre) / width
    return kotlin.math.exp(-d * d)
}

private fun smoothStep(
    from: Float,
    to: Float,
    x: Float,
): Float {
    val f = ((x - from) / (to - from)).coerceIn(0f, 1f)
    return f * f * (3f - 2f * f)
}

/**
 * Spatial audio from above: one small head low in an empty
 * stage, nose up, ear dots on the circle. Off, each channel
 * sits inside the head at its own ear. On, the channels step
 * out past the ears and bleed round the head into the far ear
 * along dashed arcs — the field opening, drawn at the scale
 * it is heard.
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
    val ink = MaterialTheme.colorScheme.onSurface
    val shown by animateFloatAsState(
        if (on) 1f else 0f,
        tween(if (reduced) 0 else 400),
        label = "spatialOn",
    )
    val nosePath = remember { Path() }
    val arcPath = remember { Path() }
    Canvas(modifier) {
        val t = time.value
        val head = Offset(size.width / 2f, size.height * 0.66f)
        val r = 17.dp.toPx()
        val earL = Offset(head.x - r, head.y)
        val earR = Offset(head.x + r, head.y)

        // Head, nose up, ears.
        ring(head, r, ink.copy(alpha = 0.9f), 1.6.dp.toPx())
        val nose =
            nosePath.apply {
                reset()
                moveTo(head.x - 4.dp.toPx(), head.y - r + 1.dp.toPx())
                lineTo(head.x, head.y - r - 6.dp.toPx())
                lineTo(head.x + 4.dp.toPx(), head.y - r + 1.dp.toPx())
            }
        drawPath(nose, ink.copy(alpha = 0.9f), style = Stroke(1.6.dp.toPx()))
        dot(earL, 3.dp.toPx(), ink)
        dot(earR, 3.dp.toPx(), ink)

        // Stereo as headphones play it: each side only in its
        // own ear, inside the head.
        val inside = 1f - shown
        if (inside > 0.01f) {
            dot(
                Offset(head.x - r * 0.45f, head.y),
                (5f + 2f * PreviewSong.punch.floatValue).dp.toPx(),
                primary.copy(alpha = 0.7f * inside),
            )
            dot(
                Offset(head.x + r * 0.45f, head.y),
                (5f + 2f * PreviewSong.punch.floatValue).dp.toPx(),
                tertiary.copy(alpha = 0.7f * inside),
            )
        }

        // On: each side bleeds round the head into the other
        // ear, and the channels stand outside the ears.
        if (shown > 0.01f) {
            val lift = r * 2.4f
            fun leak(from: Offset, to: Offset, color: Color) {
                val path =
                    arcPath.apply {
                        reset()
                        moveTo(from.x, from.y - 4.dp.toPx())
                        cubicTo(from.x, from.y - lift, to.x, to.y - lift, to.x, to.y - 4.dp.toPx())
                    }
                drawPath(
                    path,
                    color.copy(alpha = 0.55f * shown),
                    style =
                        Stroke(
                            1.8.dp.toPx(),
                            cap = StrokeCap.Round,
                            pathEffect =
                                PathEffect.dashPathEffect(
                                    floatArrayOf(5.dp.toPx(), 5.dp.toPx()),
                                    if (reduced) 0f else -t * 40.dp.toPx(),
                                ),
                        ),
                )
            }
            leak(earL, earR, primary)
            leak(earR, earL, tertiary)
            dot(
                Offset(earL.x - 10.dp.toPx(), earL.y),
                5.dp.toPx(),
                primary.copy(alpha = 0.8f * shown),
            )
            dot(
                Offset(earR.x + 10.dp.toPx(), earR.y),
                5.dp.toPx(),
                tertiary.copy(alpha = 0.8f * shown),
            )
        }
    }
}

/**
 * The stage every curve picture stands on: the flat line the
 * effect replaces, dashed, and faint decade ticks so low and
 * high read at a glance.
 */
private fun DrawScope.drawCurveStage(
    left: Float,
    right: Float,
    midY: Float,
    faint: Color,
) {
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
        Offset(left, midY),
        Offset(right, midY),
        strokeWidth = 1.4f,
        pathEffect = CURVE_DASH,
    )
}

private val CURVE_DASH = PathEffect.dashPathEffect(floatArrayOf(6f, 7f))
private val SPEED_DASH = PathEffect.dashPathEffect(floatArrayOf(5f, 7f))

/** A curve filled against its flat line, gradient fading down. */
private fun DrawScope.drawFilledCurve(
    left: Float,
    right: Float,
    midY: Float,
    color: Color,
    strength: Float,
    curve: Path,
    fill: Path,
    curveY: (Float) -> Float,
) {
    curve.reset()
    fill.reset()
    fill.moveTo(left, midY)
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

/** The reverb picture's waves: a small ring, oldest overwritten. */
private class ReverbWaves {
    val birth = FloatArray(14) { -100f }
    val strength = FloatArray(14)
    var head = 0
    var nextAt = 0f
    var lastAt = -100f

    fun emit(at: Float, strength: Float, live: Boolean) {
        birth[head] = at
        this.strength[head] = strength
        head = (head + 1) % birth.size
        lastAt = at
        nextAt = at + if (live) 0.9f else 1.3f
    }
}

/**
 * Reverb as waves bouncing off a wall: a small speaker at
 * the left, a calm pulse every 1.3 seconds, the wall standing
 * where the room size puts it and flashing as each wave
 * lands, echoes folding between the walls and dying. Off,
 * the wave passes straight through the wall and nothing
 * answers. The level's size, wetness and damping, the amount
 * and the pre-delay drive the picture, so what is drawn is what
 * is heard.
 */
@Composable
internal fun ReverbPreview(
    level: ReverbLevel,
    amount: Float,
    time: State<Float>,
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
    preDelayMs: Float = 20f,
) {
    val ink = MaterialTheme.colorScheme.onSurface
    val on by animateFloatAsState(
        if (level != ReverbLevel.OFF) 1f else 0f,
        tween(if (reduced) 0 else 400),
        label = "reverbOn",
    )
    val shownAmount by animateFloatAsState(
        amount.coerceIn(0f, 1f),
        if (reduced) tween(0) else spring(dampingRatio = 0.85f, stiffness = 200f),
        label = "reverbAmount",
    )
    val shownPreDelay by animateFloatAsState(
        preDelayMs.coerceIn(0f, 100f),
        if (reduced) tween(0) else spring(dampingRatio = 0.85f, stiffness = 200f),
        label = "reverbPreDelay",
    )
    val bodyPath = remember { Path() }
    val frontPath = remember { Path() }
    val waves = remember { ReverbWaves() }
    // Level size runs 0.55..2 across the levels; room position
    // runs 0..1, so the wall travel is mapped between the two.
    val roomTarget = ((level.size - 0.55f) / 1.45f).coerceIn(0f, 1f)
    val room by animateFloatAsState(
        roomTarget,
        if (reduced) tween(0) else spring(dampingRatio = 0.8f, stiffness = 120f),
        label = "reverbRoom",
    )
    Canvas(modifier) {
        val t = time.value
        val w = size.width
        val h = size.height
        val cy = h / 2f
        val speakerX = w * 0.15f
        val backX = w * 0.05f
        val wallX = w * (0.52f + 0.4f * room)
        val speed = w * 0.42f

        val reflectivity = (0.35f + 0.55f * roomTarget) * (1f - 0.55f * level.damping)
        val echoAlpha =
            on * (0.35f + 0.65f * level.wet) *
                    (0.4f + 0.6f * shownAmount)
        var flash = 0f
        val span = wallX - backX
        // Waves leave the speaker on the song's own hits: a
        // steady pulse while it sounds, sooner when idle, and
        // an extra wave on a hard hit. Each carries the
        // strength of the moment that made it and dies after
        // eight seconds, folding between the walls.
        val live = PreviewSong.live.value
        val songLevel = PreviewSong.level.floatValue
        val punch = PreviewSong.punch.floatValue
        fun strength() = if (live) {
            0.55f + 0.45f * min(1f, 3f * songLevel + punch)
        } else {
            0.75f
        }
        if (t >= waves.nextAt) waves.emit(t, strength(), live)
        if (live && punch > 0.55f && t - waves.lastAt >= 0.28f) {
            waves.emit(t, strength(), live)
        }
        val preDelay = shownPreDelay / 1000f
        for (i in waves.birth.indices) {
            val age = t - waves.birth[i] - preDelay
            if (age < 0f || age > 8f) continue
            val born = waves.strength[i]
            val d = age * speed
            val first = wallX - speakerX
            if (d <= first || on < 0.01f) {
                val x = speakerX + d
                if (x > w + 20f) continue
                val a = born * exp(-d / (w * 1.6f))
                drawWaveFront(
                    frontPath, x, cy, h, d,
                    alpha = a,
                    rightward = true,
                    softness = 0f,
                    color = ink,
                )
                continue
            }
            val past = d - first
            val bounces = 1 + (past / span).toInt()
            val inLeg = past % span
            val rightward = bounces % 2 == 0
            val x = if (rightward) backX + inLeg else wallX - inLeg
            val a = born * reflectivity.pow(bounces) *
                exp(-d / (w * 2.2f)) * echoAlpha
            if (a < 0.02f) continue
            if (inLeg < span * 0.08f && !rightward) {
                flash = max(flash, a * (1f - inLeg / (span * 0.08f)))
            }
            drawWaveFront(
                frontPath, x, cy, h, d, a, rightward,
                softness = level.damping, color = ink,
            )
        }

        // The wall, lit for a moment by each wave that
        // reaches it.
        val wallH = h * 0.62f
        drawRoundRect(
            ink.copy(alpha = (0.18f + 0.55f * on + 0.6f * flash).coerceAtMost(1f)),
            Offset(wallX, cy - wallH / 2f),
            Size(5.dp.toPx(), wallH),
            CornerRadius(3.dp.toPx()),
        )
        // The small speaker the note leaves from, plain outline.
        val s = 9.dp.toPx() * (1f + 0.12f * PreviewSong.punch.floatValue)
        val body =
            bodyPath.apply {
                reset()
                moveTo(speakerX - s * 1.1f, cy - s * 0.45f)
                lineTo(speakerX - s * 0.4f, cy - s * 0.45f)
                lineTo(speakerX + s * 0.5f, cy - s * 1.1f)
                lineTo(speakerX + s * 0.5f, cy + s * 1.1f)
                lineTo(speakerX - s * 0.4f, cy + s * 0.45f)
                lineTo(speakerX - s * 1.1f, cy + s * 0.45f)
                close()
            }
        drawPath(body, ink.copy(alpha = 0.92f), style = Stroke(1.6.dp.toPx()))
    }
}

/**
 * One wave front, an arc opening the way it travels, growing
 * as it goes and softening with damping.
 */
private fun DrawScope.drawWaveFront(
    path: Path,
    x: Float,
    cy: Float,
    height: Float,
    travelled: Float,
    alpha: Float,
    rightward: Boolean,
    softness: Float,
    color: Color,
) {
    if (alpha <= 0.005f) return
    val reach = min(height * 0.42f, 14.dp.toPx() + travelled * 0.18f)
    val bow = reach * 0.42f
    val bulge = bow * if (rightward) 1f else -1f
    path.apply {
        reset()
        moveTo(x - bulge * 0.2f, cy - reach)
        quadraticTo(x + bulge, cy, x - bulge * 0.2f, cy + reach)
    }
    if (softness > 0.15f) {
        drawPath(
            path,
            color.copy(alpha = alpha * 0.25f * softness),
            style = Stroke(7.dp.toPx() * softness, cap = StrokeCap.Round),
        )
    }
    drawPath(
        path,
        color.copy(alpha = alpha.coerceAtMost(1f)),
        style = Stroke((2.2f - softness).dp.toPx(), cap = StrokeCap.Round),
    )
}

/** Orbit's carried position, kept across switch-off so its settle and return stay continuous. */
private class OrbitCarry {
    var shownMs = Double.NaN
    var lastPeriod = 0f
    var wasPlaying = false
}

/**
 * Orbit around the listener, drawn from the DSP's own geometry so
 * the two modes can never be mistaken for each other:
 *
 * 8D ([EightD], `circle()` in the DSP) is a flat circle at ear
 * level — side = sin(turn), front = cos(turn), no height ever —
 * so it is a flat radar ellipse seen from above with the
 * listener's back to us, as in the room picture: front at the
 * top, back at the bottom, the listener's right on the
 * screen's right, once per its real period.
 *
 * 3D is that same circle tipped about the left-right axis:
 * x = sin(turn), y = cos(turn)·cos(tilt), z = cos(turn)·sin(tilt),
 * the tilt swinging to ±75° and back over three turns. Screen
 * height here is real height (z), not depth, so the point passes
 * over the head and under it on a tall loop, swelling in front
 * and shrinking behind.
 *
 * The point is not integrated here. The DSP publishes one anchor
 * — a song position and the phase there — and the picture reads
 * the phase at the position being heard from it ([OrbitTurn]), so
 * the point stands where the sound stands: right ear, screen
 * right. Pausing settles the point to rest over the shared
 * settle window, a little ahead of the heard position, and
 * resuming lets the song catch up to it through the same trim
 * — never a step back. The heard position is carried between
 * readings at the
 * song's own rate so the turning is smooth at the display's
 * rate, and it only ever advances while playing, so a chunky
 * reading can never make the point step back. Switching off
 * in view settles the point to rest over the shared settle
 * window while it dims; off, the guide still shows the
 * selected mode's shape and the point waits dim.
 */
@Composable
internal fun OrbitPreview(
    eightD: EightD,
    space: Space3DSpeed,
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
    // Whether the card is on screen, from the card's own tracking.
    // The read loop runs only while it is, directly — no clock
    // stands between the card being seen and the point moving.
    visible: Boolean = true,
    // Which mode the card has selected, for the shape shown while
    // both are off; the live setting wins whenever one is on.
    showSpace: Boolean = false,
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    // Same precedence as the DSP: 3D takes over from 8D.
    val period =
        when {
            space.periodSeconds > 0f -> space.periodSeconds
            eightD.periodSeconds > 0f -> eightD.periodSeconds
            else -> 0f
        }
    val spaceShown =
        space != Space3DSpeed.OFF ||
                (eightD == EightD.OFF && showSpace)
    val on by animateFloatAsState(
        if (period > 0f) 1f else 0f,
        tween(if (reduced) 0 else 400),
        label = "orbitOn",
    )
    val tall by animateFloatAsState(
        if (spaceShown) 1f else 0f,
        if (reduced) tween(0) else spring(dampingRatio = 0.92f, stiffness = 90f),
        label = "orbitTall",
    )
    // One anchor, one formula (see OrbitTurn): the phase at the
    // heard position. The position itself is carried between
    // readings — advanced each frame at the song's rate while
    // playing, pulled gently onto each reading, never backward —
    // so the point glides at the display's rate even when the
    // position arrives in chunks, and freezes exactly on pause.
    // Phase states are read only inside the canvas, so a write
    // repaints the picture and recomposes nothing.
    val phase = remember { mutableFloatStateOf(0f) }
    val tiltPhase = remember { mutableFloatStateOf(0f) }
    var readingLive by remember { mutableStateOf(false) }
    val lit by animateFloatAsState(
        if (readingLive) 1f else 0f,
        tween(if (reduced) 0 else 400),
        label = "orbitLit",
    )
    val holder = remember { DoubleArray(2) }
    val carry = remember { OrbitCarry() }
    val density = LocalDensity.current
    val dash =
        remember(density) {
            with(density) {
                PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))
            }
        }
    val guideStroke = remember(density) { Stroke(with(density) { 1.dp.toPx() }) }
    val loopStroke =
        remember(density) {
            Stroke(with(density) { 1.2.dp.toPx() }, pathEffect = dash)
        }
    val bandStroke =
        remember(density) {
            Stroke(with(density) { 3.dp.toPx() }, cap = StrokeCap.Round)
        }
    val live = LocalPreviewLive.current
    LaunchedEffect(period, reduced, visible, live) {
        if (period <= 0f) {
            readingLive = false
            // Switching off in view settles like every other
            // picture: the point keeps turning at a rate easing
            // to rest over the shared settle window while its
            // light fades, instead of freezing mid-orbit. The
            // carried position advances at that same eased
            // rate, so switching back on mid-settle trims back
            // onto the heard position with no phase jump. Off
            // screen, still, paused or never live: no settle.
            if (!reduced && visible && live && carry.wasPlaying &&
                carry.lastPeriod > 0f && !carry.shownMs.isNaN()
            ) {
                var elapsed = 0f
                var lastSettleFrame = -1L
                while (elapsed < PREVIEW_SETTLE_SECONDS) {
                    withFrameNanos { frame ->
                        val dtMs =
                            if (lastSettleFrame < 0L) {
                                0.0
                            } else {
                                ((frame - lastSettleFrame) / 1_000_000.0).coerceIn(0.0, 50.0)
                            }
                        lastSettleFrame = frame
                        elapsed += (dtMs / 1000.0).toFloat()
                        val f = (elapsed / PREVIEW_SETTLE_SECONDS).coerceIn(0f, 1f)
                        val rate = 0.5f * (1f + cos(PI.toFloat() * f))
                        carry.shownMs += dtMs * OrbitTurn.rate() * rate
                        OrbitTurn.phaseAt(carry.shownMs.toLong(), carry.lastPeriod, holder)
                        phase.floatValue = (holder[0] % (2.0 * PI)).toFloat()
                        tiltPhase.floatValue = (holder[1] % (2.0 * PI)).toFloat()
                    }
                }
            }
            carry.wasPlaying = false
            return@LaunchedEffect
        }
        if (reduced || !visible || !live) {
            readingLive = false
            carry.wasPlaying = false
            return@LaunchedEffect
        }
        carry.lastPeriod = period
        var shownMs = carry.shownMs
        var lastFrame = -1L
        var lastWrite = -1L
        // Pausing settles like switching off: the point eases to
        // rest over the shared window instead of stopping dead,
        // standing a little ahead of the heard position, and on
        // resume the trim below lets the song catch up to it.
        // Only a pause seen inside this loop settles — arriving
        // already paused, or coming back on screen still paused,
        // stands exactly where it stood.
        var wasPlaying: Boolean? = null
        var pauseSettle = -1f
        while (true) {
            withFrameNanos { frame ->
                // The point reads smooth at 60 writes a second;
                // faster displays would only repaint the same
                // step twice, so they are skipped, not drawn.
                if (lastWrite >= 0L && frame - lastWrite < 16_000_000L) {
                    return@withFrameNanos
                }
                lastWrite = frame
                val heardMs =
                    PlaybackRequests.soundingPosition?.invoke()
                        ?: PlaybackRequests.heardPosition?.invoke()
                if (heardMs == null) {
                    if (readingLive) readingLive = false
                    carry.wasPlaying = false
                    shownMs = Double.NaN
                    carry.shownMs = Double.NaN
                    lastFrame = -1L
                    wasPlaying = null
                    pauseSettle = -1f
                    return@withFrameNanos
                }
                if (!readingLive) readingLive = true
                val playing = PlaybackRequests.playing?.invoke() ?: false
                carry.wasPlaying = playing
                val dtMs =
                    if (lastFrame < 0L) {
                        0.0
                    } else {
                        ((frame - lastFrame) / 1_000_000.0).coerceIn(0.0, 50.0)
                    }
                lastFrame = frame
                if (playing) {
                    pauseSettle = -1f
                } else if (wasPlaying == true && !shownMs.isNaN()) {
                    pauseSettle = 0f
                }
                wasPlaying = playing
                shownMs =
                    when {
                        // A seek snaps; a settle's overshoot does
                        // not. The point may stand ahead of the
                        // heard position by what one settle window
                        // carries it — no more — and the trim
                        // below walks that back without a step.
                        shownMs.isNaN() || heardMs - shownMs > 500.0 ||
                            shownMs - heardMs > 500.0 + 400.0 * OrbitTurn.rate() -> {
                            heardMs.toDouble()
                        }

                        !playing && pauseSettle >= 0f -> {
                            pauseSettle += (dtMs / 1000.0).toFloat()
                            val f = (pauseSettle / PREVIEW_SETTLE_SECONDS).coerceIn(0f, 1f)
                            val rate = 0.5f * (1f + cos(PI.toFloat() * f))
                            if (f >= 1f) pauseSettle = -1f
                            shownMs + dtMs * OrbitTurn.rate() * rate
                        }

                        !playing -> {
                            // Stands where the settle left it.
                            shownMs
                        }

                        else -> {
                            // Advance only, at the song's rate trimmed
                            // by the reading error — never correct the
                            // position itself. A position correction
                            // applied per frame surges when a chunky
                            // reading lands and freezes between chunks;
                            // trimming the speed instead keeps every
                            // frame's step near the song's own, so the
                            // point glides and cannot step back.
                            val errorMs = heardMs - shownMs
                            val trim = (1.0 + errorMs / 400.0).coerceIn(0.55, 1.45)
                            shownMs + dtMs * OrbitTurn.rate() * trim
                        }
                    }
                carry.shownMs = shownMs
                OrbitTurn.phaseAt(shownMs.toLong(), period, holder)
                phase.floatValue = (holder[0] % (2.0 * PI)).toFloat()
                tiltPhase.floatValue = (holder[1] % (2.0 * PI)).toFloat()
            }
        }
    }
    Canvas(modifier) {
        val centre = Offset(size.width / 2f, size.height / 2f)
        val radius = min(size.width * 0.36f, size.height * 0.44f)
        val rx = radius
        // Flat radar depth (front/back) and the tall loop's height.
        val ryFlat = radius * 0.42f
        val rz = radius * 0.82f
        // 8D guide: three flat rings and the cross through the head,
        // fading out as the loop stands up.
        if (tall < 0.99f) {
            val guide = faint.copy(alpha = 0.20f * (1f - tall))
            for (ringIndex in 1..3) {
                drawOval(
                    guide,
                    topLeft =
                        Offset(
                            centre.x - rx * ringIndex / 3f,
                            centre.y - ryFlat * ringIndex / 3f,
                        ),
                    size = Size(rx * 2f * ringIndex / 3f, ryFlat * 2f * ringIndex / 3f),
                    style = guideStroke,
                )
            }
            drawLine(
                guide,
                Offset(centre.x - rx, centre.y),
                Offset(centre.x + rx, centre.y),
                strokeWidth = 1.dp.toPx(),
            )
            drawLine(
                guide,
                Offset(centre.x, centre.y - ryFlat),
                Offset(centre.x, centre.y + ryFlat),
                strokeWidth = 1.dp.toPx(),
            )
        }
        // 3D guide: the tall loop over and under the head, dashed so
        // it reads as a path through height, not another radar ring.
        // Its height is the loop at full 75° tip, depth counted in.
        if (tall > 0.01f) {
            val loopRy = rz * ORBIT_TILT_SIN + ryFlat * ORBIT_TILT_COS
            drawOval(
                tertiary.copy(alpha = 0.35f * tall),
                topLeft = Offset(centre.x - rx, centre.y - loopRy),
                size = Size(rx * 2f, loopRy * 2f),
                style = loopStroke,
            )
            drawLine(
                faint.copy(alpha = 0.20f * tall),
                Offset(centre.x, centre.y - loopRy),
                Offset(centre.x, centre.y + loopRy),
                strokeWidth = 1.dp.toPx(),
            )
            // Ear level stays marked, so over/under reads against it.
            drawLine(
                faint.copy(alpha = 0.20f * tall),
                Offset(centre.x - rx, centre.y),
                Offset(centre.x + rx, centre.y),
                strokeWidth = 1.dp.toPx(),
            )
        }
        // Where the sound is at a phase, and how far in front of
        // the listener (for its size). The listener's back is to
        // us: front is up-screen, and side +1 — the right ear
        // alone in the DSP's equal-power pan — is screen right.
        // Packed into reused floats: no pair or offset is
        // allocated per point per frame.
        var placeX = 0f
        var placeY = 0f
        var placeFront = 0f

        fun placeAt(
            turn: Float,
            tiltAt: Float,
        ) {
            val side = sin(turn)
            val ahead = cos(turn)
            // 8D: flat, front at the top of the radar.
            val flatY = centre.y - ahead * ryFlat
            // 3D: the tilted circle, height drawn as height and
            // depth leaning the same way as the flat radar.
            val tilt = ORBIT_TILT_MAX * sin(tiltAt)
            val front = ahead * cos(tilt)
            val up = ahead * sin(tilt)
            val loopY = centre.y - up * rz - front * ryFlat
            placeX = centre.x + side * rx
            placeY = flatY + (loopY - flatY) * tall
            placeFront = ahead + (front - ahead) * tall
        }
        placeAt(phase.floatValue, tiltPhase.floatValue)
        val at = Offset(placeX, placeY)
        val front = placeFront
        val pointR = (4.2f + 2.4f * (0.5f + 0.5f * front)) * (0.75f + 0.25f * on)
        // The wake: where the point just was, fading behind it.
        if (on > 0.01f && lit > 0.01f && period > 0f) {
            for (k in 1..5) {
                placeAt(
                    phase.floatValue - k * 0.13f,
                    tiltPhase.floatValue - k * 0.13f / 3f,
                )
                dot(
                    Offset(placeX, placeY),
                    pointR * (1f - k * 0.15f),
                    primary.copy(alpha = (0.34f - k * 0.06f) * on * lit),
                )
            }
            drawLine(
                tertiary.copy(alpha = 0.30f * on * lit),
                centre,
                at,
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
            style = bandStroke,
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
        glowDot(at, pointR, tertiary, 0.45f + 0.55f * on * lit)
    }
}

/** How far the 3D circle tips, as in Space3D: 75 degrees, in radians. */
private const val ORBIT_TILT_MAX = 1.3089969f
private val ORBIT_TILT_SIN = sin(ORBIT_TILT_MAX)
private val ORBIT_TILT_COS = cos(ORBIT_TILT_MAX)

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
    val curvePath = remember { Path() }
    val fillPath = remember { Path() }
    Canvas(modifier) {
        val t = time.value
        val left = size.width * 0.07f
        val right = size.width * 0.93f
        val midY = size.height * 0.64f
        val lift = size.height * 0.44f * shown

        fun curveY(f: Float): Float = midY - lift * (1f - smoothStep(0.08f, 0.42f, f))
        drawCurveStage(left, right, midY, faint)
        drawFilledCurve(left, right, midY, primary, 0.35f + 0.60f * shown.coerceAtMost(1f), curvePath, fillPath) {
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

    // Fitted to the base room's bounding sphere, so turning
    // never pulses the size — but a bigger preset's room really does
    // stand bigger in the frame, because the focal does not refit.
    private val focal: Float =
        run {
            val radius = sqrt(HALF_X * HALF_X + HALF_Y * HALF_Y + HALF_Z * HALF_Z)
            min(width, height) / 2f * 1.08f *
                    sqrt(CAMERA_DISTANCE * CAMERA_DISTANCE - radius * radius) / radius
        }

    /** How flat the floor looks from this height, 0 edge-on to 1 straight down. */
    val floorSquash: Float = abs(pitchSin)

    class Seen(
        val point: Offset,
        val depth: Float,
        val scale: Float,
    )

    /** A room point on screen: x and z -1..1, y 0 at the floor to 1 at the ceiling. */
    fun project(
        x: Float,
        y: Float,
        z: Float,
    ): Seen = projectWorld(x * halfX, (y - 0.5f) * 2f * halfY, z * halfZ)

    fun projectWorld(
        wx: Float,
        wy: Float,
        wz: Float,
    ): Seen {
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
    fun pixels(
        at: Seen,
        worldSize: Float,
    ): Float = focal * worldSize / at.depth

    /**
     * Where a finger meets the horizontal plane at [height] (0 at
     * the floor, 1 at the ceiling), back in room x/z. The exact
     * inverse of [project] at that height, under the current
     * camera — the same plane the point is drawn on, so the
     * point's centre tracks the finger one to one on screen at
     * any angle: drag right and it moves right, exactly as far.
     */
    fun onPlane(
        at: Offset,
        height: Float,
    ): Offset? {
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
        room.sourceX,
        room.sourceY,
        room.listenerX,
        room.listenerY,
        room.sourceHeight,
        room.listenerHeight,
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
    val musicText = tr("Music")
    val youText = tr("You")
    val musicLabel =
        remember(measurer, musicText) {
            measurer.measure(musicText, TextStyle(fontSize = 11.sp, fontWeight = FontWeight.SemiBold))
        }
    val youLabel =
        remember(measurer, youText) {
            measurer.measure(youText, TextStyle(fontSize = 11.sp, fontWeight = FontWeight.SemiBold))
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
    val onEased by animateFloatAsState(
        targetValue = if (room.enabled) 1f else 0f,
        animationSpec = tween(if (reducedMotion) 0 else 400),
        label = "roomOn",
    )
    // What the gestures need from the last frame drawn.
    val lastCamera = remember { arrayOfNulls<RoomCamera>(1) }
    val wedgePath = remember { Path() }
    val bandPath = remember { Path() }
    val density = LocalDensity.current
    val guideDash =
        remember(density) {
            with(density) { PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())) }
        }
    val stemDash =
        remember(density) {
            with(density) { PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx())) }
        }

    // Reset belongs to the points, not the camera: turning the room
    // to look at it is not a change to undo, so only a moved point
    // offers the way back. Double-tap still returns the camera.
    val away =
        abs(sourceAt.x - HOME_SOURCE.x) > 0.001f ||
                abs(sourceAt.y - HOME_SOURCE.y) > 0.001f ||
                abs(listenerAt.x - HOME_LISTENER.x) > 0.001f ||
                abs(listenerAt.y - HOME_LISTENER.y) > 0.001f ||
                abs(sourceHeightAt - HOME_SOURCE_HEIGHT) > 0.001f ||
                abs(listenerHeightAt - HOME_LISTENER_HEIGHT) > 0.001f

    Box(modifier) {
        Canvas(
            Modifier.fillMaxSize().then(
                if (interactive) {
                    Modifier.pointerInput(Unit) {
                        var lastTap = 0L
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val camera = lastCamera[0] ?: return@awaitEachGesture
                            val reach = 28.dp.toPx()
                            val srcSeen = camera.project(sourceAt.x, sourceHeightAt, sourceAt.y)
                            val lisSeen = camera.project(listenerAt.x, listenerHeightAt, listenerAt.y)
                            val srcDistance = (down.position - srcSeen.point).getDistance()
                            val lisDistance = (down.position - lisSeen.point).getDistance()
                            val hit: Boolean? =
                                when {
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
                            // However the gesture ends — fingers up, or the
                            // pointer input cancelled under it (the page
                            // taking the scroll, the stage leaving) — the
                            // last spot the finger left is published and
                            // the held point is let go. Without this a
                            // cancellation stranded draggingSource, and the
                            // drawn points never resynced to the settings.
                            try {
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
                                        val height =
                                            (liftStartHeight + (liftStartY - centroidY) / size.height)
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
                                            val at =
                                                Offset(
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
                            } finally {
                                if (hit != null && pending != null) {
                                    currentOnMove(hit, pending!!.x, pending!!.y)
                                    pending = null
                                }
                                if (lifting != null && pendingHeight != null) {
                                    currentOnHeight(lifting!!, pendingHeight!!)
                                    pendingHeight = null
                                }
                                draggingSource = null
                            }
                            if (!dragging && hit == null) {
                                if (down.uptimeMillis - lastTap < 320L) {
                                    yaw = HOME_YAW
                                    pitch = HOME_PITCH
                                }
                                lastTap = down.uptimeMillis
                            }
                        }
                    }
                } else {
                    Modifier
                },
            ),
        ) {
            val t = time.value
            val on = room.enabled
            val dim = 0.5f + 0.5f * onEased
            // The gallery picture turns on its own: one full, steady
            // turn every thirty seconds. The shared clock carries
            // the rate: switching the room off eases the turn to
            // rest over the settle window while the light dims,
            // never freezing the camera mid-turn, and switching
            // back on ramps the rate up from the pose reached.
            // The room page camera is the listener's own and never
            // turns by itself.
            val turned = (HOME_YAW + t * 12f) % 360f
            val camera =
                RoomCamera(
                    size.width,
                    size.height,
                    if (interactive) yaw else turned,
                    if (interactive) pitch else HOME_PITCH + 6f,
                    roomScale,
                )
            lastCamera[0] = camera

            drawRoomBox(camera, line, dim)
            // Guides through the selected point, held or not — the
            // same selection the Placing card below is editing. The
            // gallery picture stays quiet: no ring, guides or names.
            if (interactive) {
                if (draggingSource ?: selectedSource) {
                    drawRoomGuides(camera, sourceAt, tertiary, guideDash)
                } else {
                    drawRoomGuides(camera, listenerAt, primary, guideDash)
                }
            }
            drawFacingWedge(wedgePath, camera, listenerAt, line, dim)

            // Far point first, so the nearer one covers it as the room turns.
            val srcSeen = camera.project(sourceAt.x, sourceHeightAt, sourceAt.y)
            val lisSeen = camera.project(listenerAt.x, listenerHeightAt, listenerAt.y)
            if (srcSeen.depth >= lisSeen.depth) {
                drawRoomSource(
                    camera,
                    sourceAt,
                    sourceHeightAt,
                    tertiary,
                    line,
                    if (interactive) musicLabel else null,
                    t,
                    on,
                    dim,
                    interactive && selectedSource,
                    draggingSource == true,
                    !interactive,
                    stemDash,
                )
                drawRoomListener(
                    bandPath,
                    camera,
                    listenerAt,
                    listenerHeightAt,
                    line,
                    faint,
                    if (interactive) youLabel else null,
                    dim,
                    interactive && !selectedSource,
                    draggingSource == false,
                    !interactive,
                    stage,
                    stemDash,
                )
            } else {
                drawRoomListener(
                    bandPath,
                    camera,
                    listenerAt,
                    listenerHeightAt,
                    line,
                    faint,
                    if (interactive) youLabel else null,
                    dim,
                    interactive && !selectedSource,
                    draggingSource == false,
                    !interactive,
                    stage,
                    stemDash,
                )
                drawRoomSource(
                    camera,
                    sourceAt,
                    sourceHeightAt,
                    tertiary,
                    line,
                    if (interactive) musicLabel else null,
                    t,
                    on,
                    dim,
                    interactive && selectedSource,
                    draggingSource == true,
                    !interactive,
                    stemDash,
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
            ).padding(10.dp),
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

private val RoomEdges =
    arrayOf(
        intArrayOf(0, 1),
        intArrayOf(1, 3),
        intArrayOf(3, 2),
        intArrayOf(2, 0),
        intArrayOf(4, 5),
        intArrayOf(5, 7),
        intArrayOf(7, 6),
        intArrayOf(6, 4),
        intArrayOf(0, 4),
        intArrayOf(1, 5),
        intArrayOf(2, 6),
        intArrayOf(3, 7),
    )

private fun DrawScope.drawRoomBox(
    camera: RoomCamera,
    line: Color,
    dim: Float,
) {
    // The floor grid.
    val grid = line.copy(alpha = 0.07f * dim)
    for (i in 0..4) {
        val at = -1f + i * 0.5f
        drawLine(grid, camera.project(at, 0f, -1f).point, camera.project(at, 0f, 1f).point, 1.dp.toPx())
        drawLine(grid, camera.project(-1f, 0f, at).point, camera.project(1f, 0f, at).point, 1.dp.toPx())
    }
    // The wire box, its far edges dimmer — most of what reads as depth.
    val corners =
        Array(8) { i ->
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
            corners[a].point,
            corners[b].point,
            1.dp.toPx(),
            cap = StrokeCap.Round,
        )
    }
}

private fun DrawScope.drawRoomGuides(
    camera: RoomCamera,
    at: Offset,
    color: Color,
    dash: PathEffect,
) {
    val guide = color.copy(alpha = 0.24f)
    drawLine(guide, camera.project(-1f, 0f, at.y).point, camera.project(1f, 0f, at.y).point, 1.dp.toPx(), pathEffect = dash)
    drawLine(guide, camera.project(at.x, 0f, -1f).point, camera.project(at.x, 0f, 1f).point, 1.dp.toPx(), pathEffect = dash)
}

/** A soft wedge on the floor the way the listener faces: toward the front wall. */
private fun DrawScope.drawFacingWedge(
    path: Path,
    camera: RoomCamera,
    at: Offset,
    line: Color,
    dim: Float,
) {
    val start = camera.project(at.x, 0f, at.y).point
    path.reset()
    path.moveTo(start.x, start.y)
    for (step in -4..4) {
        val angle = step * 0.11f
        val p =
            camera
                .projectWorld(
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

private fun DrawScope.drawRoomStem(
    camera: RoomCamera,
    at: Offset,
    height: Float,
    color: Color,
    dim: Float,
    dash: PathEffect,
) {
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
        color.copy(alpha = 0.32f * dim),
        floor.point,
        top.point,
        1.dp.toPx(),
        pathEffect = dash,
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
    dash: PathEffect,
) {
    drawRoomStem(camera, at, height, color, dim, dash)
    val seen = camera.project(at.x, height, at.y)
    val r = (if (compact) 4.5f else 6f).dp.toPx() * seen.scale * camera.roomScale
    val pulse = if (!on) 0f else if (PreviewSong.live.value) min(1f, 2.2f * PreviewSong.level.floatValue) else 0.5f + 0.5f * sin(t * 2.2f)
    val glow = r * (2.35f + 0.35f * pulse)
    val glowAlpha = (0.36f + 0.10f * pulse) * dim
    drawCircle(
        Brush.radialGradient(
            0f to color.copy(alpha = glowAlpha),
            0.4f to color.copy(alpha = glowAlpha * 0.45f),
            0.75f to color.copy(alpha = glowAlpha * 0.14f),
            1f to Color.Transparent,
            center = seen.point,
            radius = glow,
        ),
        radius = glow,
        center = seen.point,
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
        radius = r,
        center = seen.point,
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
private fun DrawScope.drawSelectedRing(
    at: Offset,
    radius: Float,
    line: Color,
    held: Boolean,
) {
    drawCircle(
        line.copy(alpha = if (held) 0.22f else 0.13f),
        radius,
        at,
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
    band: Path,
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
    dash: PathEffect,
) {
    drawRoomStem(camera, at, height, line, dim, dash)
    // The head is a thing in the room, so it grows with the room
    // the way the walls do, keeping its proportion of it.
    val headSize = 0.11f * camera.roomScale
    val cx = at.x * camera.halfX
    val cy = (height - 0.5f) * 2f * camera.halfY
    val cz = at.y * camera.halfZ
    val center = camera.projectWorld(cx, cy, cz)
    val radius = max(camera.pixels(center, headSize), (if (compact) 7f else 9f).dp.toPx() * camera.roomScale)

    class Part(
        val point: Offset,
        val depth: Float,
        val r: Float,
        val color: Color,
    )

    fun part(
        right: Float,
        up: Float,
        forward: Float,
        partR: Float,
        color: Color,
    ): Part {
        val seen =
            camera.projectWorld(
                cx + right * headSize,
                cy + up * headSize,
                cz + forward * headSize,
            )
        return Part(seen.point, seen.depth, radius * partR, color)
    }

    val cup = faint.copy(alpha = dim)
    val parts =
        listOf(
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
        radius = radius,
        center = center.point,
    )
    front.forEach { drawPart(it) }

    val left = part(-1.02f, 0.25f, 0f, 0f, cup).point
    val right = part(1.02f, 0.25f, 0f, 0f, cup).point
    val top = part(0f, 1.25f, 0f, 0f, cup).point
    val control = top * 2f - (left + right) / 2f
    band.apply {
        reset()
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

/**
 * One song becoming the next: two waves of bars, the leaving
 * song easing down and the arriving one rising, crossing over
 * the overlap the blend really takes — wider as the chosen
 * length grows. No line rides over it: a soft light drifts
 * through the wave itself, swelling and brightening each bar
 * as it passes, so the wave is what moves. Automix
 * draws its beat ticks under the crossing and a knot of light
 * where the two songs trade places; Crossfade stays the plain
 * timed blend it is. Unpicked, the picture dims and stands
 * still; the shared clock only moves it while it is picked and
 * on screen.
 */
@Composable
internal fun TransitionPreview(
    motion: PreviewMotion,
    automix: Boolean,
    overlap: Float,
    active: Boolean,
    reduced: Boolean = false,
) {
    var visible by remember { mutableStateOf(false) }
    val time by motion.rememberTime(active, visible, reduced, PreviewKind.AMBIENT)
    val span by animateFloatAsState(
        overlap,
        if (reduced) tween(0) else spring(dampingRatio = 0.85f, stiffness = 200f),
        label = "overlap",
    )
    val on by animateFloatAsState(if (active) 1f else 0f, tween(if (reduced) 0 else 500), label = "active")
    val ink = MaterialTheme.colorScheme.onSurface
    val leaving = MaterialTheme.colorScheme.primary
    val arriving = MaterialTheme.colorScheme.tertiary
    val curveOutPath = remember { Path() }
    val curveInPath = remember { Path() }
    Canvas(Modifier.fillMaxSize().trackEffectVisible { visible = it }) {
        val w = size.width
        val h = size.height
        val cy = h / 2f
        val dim = 0.45f + 0.55f * on
        val crossStart = w * (0.5f - span / 2f)
        val crossEnd = w * (0.5f + span / 2f)
        val bars = 44
        val barW = max(1.5.dp.toPx(), w / bars * 0.42f)
        // The light drifts along the songs while this blend is
        // the one picked: one pass every 6.25 seconds, entering
        // from beyond the left edge and leaving past the right,
        // so it never pops in or out at the ends. Nothing of
        // the light itself is drawn; only the bars answer it.
        val waveLeft = w * 0.06f
        val waveWide = w * 0.88f
        val sweepX = waveLeft + ((time * 0.16f) % 1f * 1.3f - 0.15f) * waveWide
        val sweepWidth = waveWide * 0.08f
        for (i in 0 until bars) {
            val u = i / (bars - 1f)
            val x = w * (0.06f + 0.88f * u)
            // A steady song shape per side: a slow swell, a
            // gentler ripple and a little grain, so no two bars
            // stand the same and the two songs differ.
            val seed = if (u < 0.5f) 0f else 2.9f
            val swell = 0.5f + 0.5f * sin(i * 0.31f + seed)
            val ripple = 0.5f + 0.5f * sin(i * 0.83f + seed * 1.7f)
            var hash = (i + (seed * 100f).toInt()) * 374761393 + 668265263
            hash = (hash xor (hash ushr 13)) * 1274126177
            val grain = ((hash xor (hash ushr 16)) and 0xFFFF) / 65535f
            val level = 0.38f + 0.36f * swell + 0.16f * ripple + 0.1f * grain
            // Each song's share at this point of the crossing:
            // the leaving one eases out, the arriving one in,
            // equal-power through the middle.
            val t = ((x - crossStart) / max(1f, crossEnd - crossStart)).coerceIn(0f, 1f)
            val ease = t * t * (3f - 2f * t)
            val outShare = cos(ease * (PI / 2).toFloat())
            val inShare = sin(ease * (PI / 2).toFloat())
            val drift = (x - sweepX) / sweepWidth
            val near = if (on > 0.01f) exp(-drift * drift) * on else 0f
            // The waves themselves thin out through the trade:
            // full height on their own side, easing to almost
            // nothing where the curves cross, so the crossing
            // stands clean with no bars behind it.
            val valley = 0.06f + 0.94f * abs(2f * ease - 1f).pow(1.4f)
            // The bar the light stands on swells a little and
            // brightens; its neighbours answer less, so the
            // swell travels through the wave bar by bar.
            val reach = h * 0.36f * level * valley * (1f + 0.14f * near)
            val outAlpha = (0.78f * outShare * outShare + 0.35f * near * outShare) * dim * valley
            val inAlpha = (0.78f * inShare * inShare + 0.35f * near * inShare) * dim * valley
            if (outShare > 0.02f) {
                drawLine(
                    leaving.copy(alpha = outAlpha.coerceAtMost(1f)),
                    Offset(x, cy - reach * outShare),
                    Offset(x, cy + reach * outShare),
                    barW,
                    StrokeCap.Round,
                )
            }
            if (inShare > 0.02f) {
                drawLine(
                    arriving.copy(alpha = inAlpha.coerceAtMost(1f)),
                    Offset(x, cy - reach * inShare),
                    Offset(x, cy + reach * inShare),
                    barW,
                    StrokeCap.Round,
                )
            }
        }
        // The two fade curves crossing, over the bars. Each
        // curve travels the full height on the eased share
        // itself, so they meet at the exact middle of the
        // picture: halfway across the overlap the ease is one
        // half, and both curves stand at the centre line. The
        // bars keep their equal-power shares above; the lines
        // are the trade itself, centred by construction at
        // every blend length.
        val curveTop = cy - h * 0.36f
        val curveBottom = cy + h * 0.36f
        val leftX = w * 0.06f
        val rightX = w * 0.94f

        // Each curve is one analytic cubic through the overlap:
        // flat on its own side, easing through the exact centre
        // of the picture, flat again beyond. No sampled steps,
        // so no facets at any width; a soft glow pass under the
        // line keeps the edge anti-aliased and calm.
        fun fadeCurve(path: Path, fromTop: Boolean): Path {
            val startY = if (fromTop) curveTop else curveBottom
            val endY = if (fromTop) curveBottom else curveTop
            val run = max(1f, crossEnd - crossStart)
            return path.apply {
                reset()
                moveTo(leftX, startY)
                lineTo(crossStart, startY)
                cubicTo(
                    crossStart + run * 0.42f,
                    startY,
                    crossEnd - run * 0.42f,
                    endY,
                    crossEnd,
                    endY,
                )
                lineTo(rightX, endY)
            }
        }
        val curveOut = fadeCurve(curveOutPath, fromTop = true)
        val curveIn = fadeCurve(curveInPath, fromTop = false)
        val glowW = 5.dp.toPx()
        val lineW = 1.8.dp.toPx()
        drawPath(curveOut, leaving.copy(alpha = 0.14f * dim), style = Stroke(glowW, cap = StrokeCap.Round))
        drawPath(curveIn, arriving.copy(alpha = 0.14f * dim), style = Stroke(glowW, cap = StrokeCap.Round))
        drawPath(curveOut, leaving.copy(alpha = (0.35f + 0.45f * on) * dim), style = Stroke(lineW, cap = StrokeCap.Round))
        drawPath(curveIn, arriving.copy(alpha = (0.35f + 0.45f * on) * dim), style = Stroke(lineW, cap = StrokeCap.Round))
        if (automix) {
            // Beat ticks under the crossing, and the knot where
            // the songs trade places, breathing with the clock.
            val ticks = 8
            for (i in 0 until ticks) {
                val x = crossStart + (crossEnd - crossStart) * i / (ticks - 1f)
                drawLine(
                    ink.copy(alpha = 0.35f * dim),
                    Offset(x, h * 0.88f),
                    Offset(x, h * 0.94f),
                    1.6.dp.toPx(),
                    StrokeCap.Round,
                )
            }
            val breath = 0.85f + 0.15f * sin(time * 2.2f)
            glowDot(Offset(w / 2f, cy), 4.5.dp.toPx() * breath, arriving, strength = dim)
        }
    }
}

/**
 * The pause, play and skip fade as one curve: the volume easing
 * down over the chosen length, a soft light travelling along
 * the curve itself so the wave is what moves. Off, the
 * curve softens into the hard cut it really is; the wider the
 * chosen length, the wider the fall stands in the picture.
 */
@Composable
internal fun FadeCurvePreview(
    motion: PreviewMotion,
    enabled: Boolean,
    fraction: Float,
    reduced: Boolean = false,
) {
    var visible by remember { mutableStateOf(false) }
    val time by motion.rememberTime(enabled, visible, reduced, PreviewKind.SETTING_DRIVEN)
    val softness by animateFloatAsState(
        if (enabled) 1f else 0f,
        if (reduced) tween(0) else spring(dampingRatio = 0.85f, stiffness = 260f),
        label = "fadeSoftness",
    )
    val span by animateFloatAsState(
        0.12f + 0.5f * fraction.coerceIn(0f, 1f),
        if (reduced) tween(0) else spring(dampingRatio = 0.85f, stiffness = 220f),
        label = "fadeSpan",
    )
    val ink = MaterialTheme.colorScheme.onSurface
    val path = remember { Path() }
    Canvas(
        Modifier
            .fillMaxSize()
            
            .trackEffectVisible { visible = it },
    ) {
        val left = 24.dp.toPx()
        val right = size.width - 24.dp.toPx()
        val top = size.height * 0.27f
        val bottom = size.height * 0.72f
        val width = right - left
        val fadeWidth = width * span
        val fadeStart = left + (width - fadeWidth) * 0.48f

        fun levelAt(x: Float): Float {
            val u = (x - fadeStart) / fadeWidth
            val t = u.coerceIn(0f, 1f)
            val eased = t * t * (3f - 2f * t)
            val step = if (u >= 0.5f) 1f else 0f
            return softness * eased + (1f - softness) * step
        }

        fun yOf(level: Float) = top + (bottom - top) * level

        // One reused path, sampled finely enough that the fall
        // reads as a curve at any card width, never as steps.
        path.reset()
        val sample = 1.5.dp.toPx()
        var x = left
        path.moveTo(x, yOf(levelAt(x)))
        while (x < right) {
            x = (x + sample).coerceAtMost(right)
            path.lineTo(x, yOf(levelAt(x)))
        }
        drawPath(
            path,
            ink.copy(alpha = 0.16f),
            style = Stroke(5.dp.toPx(), cap = StrokeCap.Round),
        )
        drawPath(
            path,
            ink,
            style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round),
        )

        if (softness > 0.01f) {
            // No line and no dot ride over the curve: the light
            // travels inside it, one pass every loop, entering
            // and leaving beyond the edges. Each short stretch
            // of curve brightens and thickens by how near the
            // light stands, so the swell moves along the wave
            // itself and nothing else is drawn.
            val seconds = 0.3f + 2.7f * fraction.coerceIn(0f, 1f)
            val loop = 1.4f + seconds.coerceAtMost(4f) * 0.35f
            val p = (time % loop) / loop
            val lightX = left + (p * 1.3f - 0.15f) * width
            val lightWidth = width * 0.08f
            var sx = left
            while (sx < right) {
                val next = (sx + sample).coerceAtMost(right)
                val drift = ((sx + next) / 2f - lightX) / lightWidth
                val near = exp(-drift * drift)
                if (near > 0.01f) {
                    drawLine(
                        ink.copy(alpha = 0.35f * near * softness),
                        Offset(sx, yOf(levelAt(sx))),
                        Offset(next, yOf(levelAt(next))),
                        5.dp.toPx(),
                        StrokeCap.Round,
                    )
                    drawLine(
                        ink.copy(alpha = 0.55f * near * softness),
                        Offset(sx, yOf(levelAt(sx))),
                        Offset(next, yOf(levelAt(next))),
                        2.6.dp.toPx(),
                        StrokeCap.Round,
                    )
                }
                sx = next
            }
        }
    }
}
