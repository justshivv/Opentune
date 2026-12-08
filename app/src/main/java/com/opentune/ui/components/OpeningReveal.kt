package com.opentune.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.runtime.withFrameNanos
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import android.graphics.drawable.AdaptiveIconDrawable
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import kotlin.math.exp
import kotlin.math.ln
import kotlinx.coroutines.delay

/** Plays once per launch of the app, not each time the screen is rebuilt. */
object Opening {
    var played = false
}

/** The splash's black, which the system splash screen and the icon use too. */
val OPENING_FIELD = Color.Black

/**
 * The opening: the launcher icon that's chosen (Settings › App icon) takes over from the system
 * splash at the same size, settles with a glint of light across it, has its own moment, then the
 * screen dives into it. A wave icon plays a few beats (its peaks bounce, rings of sound leave it),
 * then its mark turns into a window onto the app, outlined in the mark's own colour, and rushes
 * toward you until the app fills the screen, as if flying through the logo. The characters are
 * entered through an eye: the skull's sockets light up first, the sleepy cat opens its eyes and
 * blinks, and the rabbit is gone into straight away. The
 * app behind the window never moves: it is simply revealed. [onDive] reports the dive, 0 to 1,
 * so the app behind can come forward as it's revealed. Its motion is driven by the drawn frames
 * themselves, each frame counting for at most a frame and a half of time: when the app is busy
 * and a frame comes late, the opening slows down instead of freezing and leaping — it breathes
 * through the busy moments at the app's start, and runs at full speed the rest of the time.
 * [onDone] removes this. [icon] is the chosen icon unless one is given.
 */
@Composable
internal fun OpeningReveal(onDive: (Float) -> Unit, onDone: () -> Unit, icon: com.opentune.ui.settings.AppIcon? = null) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val mark = remember { markPath() }
    val disc = remember { Path().apply { addOval(Rect(Offset(MARK_VIEWPORT / 2f, MARK_VIEWPORT / 2f), DISC_RADIUS)) } }
    val look = remember(icon) {
        val chosen = icon ?: runCatching { com.opentune.ui.settings.AppIcon.selected(context) }.getOrDefault(com.opentune.ui.settings.AppIcon.Classic)
        runCatching { openingLook(context, chosen, with(density) { 240.dp.roundToPx() }) }.getOrNull()
    }
    val settle = remember { Animatable(0f) }
    val play = remember { Animatable(0f) }
    val dive = remember { Animatable(0f) }
    val done by rememberUpdatedState(onDone)
    val report by rememberUpdatedState(onDive)
    LaunchedEffect(Unit) {
        runPhase(settle, SETTLE_MS, CubicBezierEasing(0.2f, 0f, 0f, 1f))
        // The icon's own moment before the dive: the wave plays, the skull's eyes light up, the
        // sleepy cat wakes. Linear, since each moment keeps its own time inside it.
        val intro = look?.intro ?: Intro.Wave
        if (intro.ms > 0) runPhase(play, intro.ms, LinearEasing)
        delay(HOLD_MS)
        // Into an eye the camera travels steadily and slows as it arrives; through the mark it
        // gathers speed.
        if (look?.eye != null) runPhase(dive, EYE_DIVE_MS, CubicBezierEasing(0.45f, 0f, 0.4f, 1f)) { report(it) }
        else runPhase(dive, DIVE_MS, CubicBezierEasing(0.6f, 0f, 0.85f, 0.35f)) { report(it) }
        report(1f)
        done()
    }
    Canvas(
        Modifier
            .fillMaxSize()
            // Its own layer, so the window cut through it shows the app below.
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen },
    ) {
        val d = dive.value
        val st = settle.value
        val p = play.value
        val art = look?.art == true
        // The system splash draws the 108-unit icon 240dp across; start exactly there.
        val base = 240.dp.toPx() / MARK_VIEWPORT
        val eye = look?.eye
        if (eye != null && look.background != null) {
            // The skull jolts as its eyes catch.
            val jolt = if (look.intro == Intro.Ignite && p > 0f && p < 0.45f) {
                val k = (pulse(p, 0.06f) + pulse(p, 0.24f)) * 2.5.dp.toPx()
                Offset(kotlin.math.sin(p * 190f) * k, kotlin.math.cos(p * 150f) * k * 0.5f)
            } else Offset.Zero
            drawEyeDive(look.background, eye, disc, base * (1f + 0.05f * st), st, d, jolt) {
                when (look.intro) {
                    Intro.Ignite -> drawIgnite(p)
                    Intro.Wake -> drawWake(p)
                    else -> {}
                }
            }
            return@Canvas
        }
        // The wave plays: a few beats, each a thump of the icon and a ring of sound leaving it.
        val wave = !art && p > 0f && p < 1f
        val thump = if (wave) BEATS.sumOf { pulse(p, it).toDouble() }.toFloat() else 0f
        // The icon grows a touch as it settles and never comes back: the dive continues straight
        // from that size, so the whole opening is one motion with no false start in it. A round
        // window needs far less growth than the mark's thin band to fill the screen.
        val breathe = 1f + 0.05f * st + 0.045f * thump
        val s = base * breathe * exp(ln(if (art) ART_ZOOM else ZOOM) * d * d)
        val window = smooth(0.04f, 0.28f, d)
        val fade = 1f - smooth(0.8f, 1f, d)
        // A wave icon's coloured disc gives way to the black field as the mark opens, so a light
        // icon (Pearl) doesn't fill the screen around the window as it grows.
        val discFade = 1f - smooth(0.2f, 0.6f, d)
        // The shape that becomes the window: the mark, or the whole round icon.
        val opening = if (art) disc else mark
        // The edge is in the mark's colour against its disc, and turns white as the disc gives way to black.
        val rimColor = androidx.compose.ui.graphics.lerp(Color.White, look?.rim ?: Color.White, if (art) 0f else discFade)

        drawRect(OPENING_FIELD, alpha = fade)
        // An edge that stays the same width on screen however big the icon gets.
        val rim = Stroke(width = RIM.toPx() / s, join = StrokeJoin.Round)
        translate(center.x - MARK_VIEWPORT / 2f * s, center.y - MARK_VIEWPORT / 2f * s) {
            scale(s, s, pivot = Offset.Zero) {
                val full = IntSize(MARK_VIEWPORT.toInt(), MARK_VIEWPORT.toInt())
                // A bloom of the icon's colour behind it on each beat.
                if (wave && thump > 0.02f) drawCircle(
                    Brush.radialGradient(
                        listOf((look?.glow ?: Color.White).copy(alpha = 0.45f), Color.Transparent),
                        center = Offset(MARK_VIEWPORT / 2f, MARK_VIEWPORT / 2f), radius = 70f,
                    ),
                    radius = 70f, center = Offset(MARK_VIEWPORT / 2f, MARK_VIEWPORT / 2f), alpha = thump.coerceAtMost(1f),
                )
                // Rings of sound, one leaving the disc on each beat, in the icon's colour.
                if (wave) BEATS.forEach { at ->
                    val t = (p - at) / RING_LIFE
                    if (t in 0f..1f) {
                        val r = DISC_RADIUS + 2f + 40f * (1f - (1f - t) * (1f - t))
                        val c = Offset(MARK_VIEWPORT / 2f, MARK_VIEWPORT / 2f)
                        val ring = look?.glow ?: Color.White
                        // A wide soft band with a bright line along it.
                        val left = 1f - t * t
                        drawCircle(ring, radius = r, center = c, alpha = 0.3f * left, style = Stroke(width = 7f * (1f - 0.5f * t)))
                        drawCircle(ring, radius = r, center = c, alpha = 0.95f * left, style = Stroke(width = 1.6f * (1f - 0.5f * t)))
                    }
                }
                // The icon's background, round as the splash shows it.
                look?.background?.let { bg ->
                    clipPath(disc) { drawImage(bg, dstSize = full, alpha = if (art) 1f - window else discFade, filterQuality = FilterQuality.Medium) }
                }
                // The mark, in the icon's own colours (white on the classic black).
                if (!art) {
                    val fg = look?.foreground
                    fun ink() {
                        if (fg != null) drawImage(fg, dstSize = full, alpha = 1f - window, filterQuality = FilterQuality.Medium)
                        else drawPath(mark, Color.White, alpha = 1f - window)
                    }
                    if (!wave) ink()
                    // Playing, the wave's peaks rise and fall like a level meter: the mark cut into
                    // thin columns, each stretched from the middle line by a travelling swell.
                    else {
                        val env = kotlin.math.sin(Math.PI * p).toFloat()
                        val w = MARK_VIEWPORT / STRIPS
                        for (i in 0 until STRIPS) {
                            val x = i * w
                            val phase = 2.0 * Math.PI * (x / 34.0 - 3.0 * p)
                            val lift = 1f + env * (0.42f * kotlin.math.sin(phase).toFloat() + 0.4f * thump)
                            clipRect(x, 0f, x + w + 0.05f, MARK_VIEWPORT) {
                                scale(1f, lift.coerceAtLeast(0.4f), pivot = Offset(x + w / 2f, MARK_VIEWPORT / 2f)) { ink() }
                            }
                        }
                    }
                }
                // A band of light that runs across the icon once as it settles.
                if (st in 0.05f..0.98f && d == 0f) {
                    val x = -30f + 170f * st
                    drawPath(
                        opening,
                        Brush.linearGradient(
                            listOf(Color(0x00DADADA), Color(0xFFDADADA).copy(alpha = if (art) 0.55f else 0.9f), Color(0x00DADADA)),
                            start = Offset(x - 18f, 30f),
                            end = Offset(x + 18f, 78f),
                        ),
                        blendMode = BlendMode.SrcAtop,
                    )
                }
                // Then the mark (or the round icon) becomes a window onto the app.
                if (window > 0f) drawPath(opening, Color.Black, alpha = window, blendMode = BlendMode.DstOut)
                // Its edge outlines the window, so the way in shows even when the app behind is as
                // dark as the field around it.
                if (fade > 0f && !wave) drawPath(opening, rimColor, alpha = fade, style = rim)
            }
        }
    }
}

/** A beat at [at] in the play, as a quick swell and fall. */
private fun pulse(p: Float, at: Float): Float {
    val x = (p - at) / 0.07f
    return exp(-x * x)
}

/** The skull's eyes light up: a flicker, a stutter, then a steady glow, before the dive into one. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawIgnite(p: Float) {
    val on = when {
        p < 0.12f -> 0.7f * smooth(0f, 0.12f, p)
        p < 0.2f -> 0.12f
        p < 0.3f -> 0.85f
        p < 0.36f -> 0.25f
        else -> 0.25f + 0.75f * smooth(0.36f, 0.62f, p)
    }
    if (on <= 0f) return
    SKULL_EYES.forEach { eye ->
        // A light spilling out round the socket.
        drawCircle(
            Brush.radialGradient(listOf(Color(0xCCB36BFF), Color(0x00A24BFF)), center = eye.center, radius = eye.maxDimension * 1.3f),
            radius = eye.maxDimension * 1.3f, center = eye.center, alpha = on,
        )
        // The socket itself, burning white at its heart.
        val socket = Path().apply { addOval(eye.inflate(0.4f)) }
        clipPath(socket) {
            drawRect(
                Brush.radialGradient(
                    listOf(Color.White, Color(0xFFE7B8FF), Color(0xFFA34DFF), Color(0xFF5B12C9)),
                    center = eye.center, radius = eye.maxDimension * 0.66f,
                ),
                topLeft = eye.inflate(0.5f).topLeft, size = eye.inflate(0.5f).size, alpha = on,
            )
        }
    }
}

/** The sleepy cat wakes: its half-shut eyes open, then it blinks once. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawWake(p: Float) {
    val opened = smooth(0.32f, 0.55f, p)
    val blink = 1f - 0.95f * (smooth(0.7f, 0.78f, p) - smooth(0.8f, 0.9f, p))
    val k = opened * blink
    // Asleep still, a few z's drift up off its head, out past the icon, and fade as it wakes.
    for (i in 0 until 3) {
        val t = (p - i * 0.1f) / 0.42f
        if (t !in 0f..1f) continue
        val size = 4.5f + 2f * i
        val o = Offset(68f + 7f * i + 4f * t, 30f - 8f * i - 8f * t)
        val z = Path().apply {
            moveTo(o.x, o.y); lineTo(o.x + size, o.y); lineTo(o.x, o.y + size); lineTo(o.x + size, o.y + size)
        }
        drawPath(z, Color.White, alpha = kotlin.math.sin(Math.PI * t).toFloat() * (1f - opened * 0.6f), style = Stroke(width = 1.3f, join = StrokeJoin.Round, cap = androidx.compose.ui.graphics.StrokeCap.Round))
    }
    if (k <= 0f) return
    SLEEPY_EYES.forEach { (lid, tilt) ->
        rotate(tilt, pivot = lid) {
            // The eye's ellipse, uncovered upward from the lid's old line as the lid lifts.
            clipRect(lid.x - SLEEPY_RX - 1f, lid.y - k * SLEEPY_RY * 0.85f, lid.x + SLEEPY_RX + 1f, lid.y + SLEEPY_RY + 1f) {
                drawOval(SLEEPY_EYE, topLeft = Offset(lid.x - SLEEPY_RX, lid.y - SLEEPY_RY), size = androidx.compose.ui.geometry.Size(2 * SLEEPY_RX, 2 * SLEEPY_RY))
            }
            // A catch of light in each eye once it's open.
            drawCircle(Color.White, radius = 1.7f, center = Offset(lid.x + SLEEPY_RX * 0.38f, lid.y - SLEEPY_RY * 0.25f), alpha = smooth(0.5f, 1f, k))
        }
    }
}

/**
 * The way in for a character icon: the camera moves slowly into the eye, which opens onto the
 * app. The eye glides to the middle of the screen as it grows, until it is wider than the screen.
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawEyeDive(
    art: ImageBitmap,
    eye: Rect,
    disc: Path,
    held: Float,
    st: Float,
    d: Float,
    jolt: Offset = Offset.Zero,
    decorate: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit = {},
) {
    val radius = eye.minDimension / 2f
    // How far to zoom for the eye to cover the screen's corners, with a margin.
    val reach = (kotlin.math.hypot(size.width, size.height) / 2f / (radius * held) * 1.2f).coerceAtLeast(1f)
    val s = held * exp(ln(reach) * d)
    val from = center + jolt + (eye.center - Offset(MARK_VIEWPORT / 2f, MARK_VIEWPORT / 2f)) * held
    val at = androidx.compose.ui.geometry.lerp(from, center, smooth(0f, 0.75f, d))
    // The window opens before the eye is large, and a little wider than it: the art is small, and
    // the soft white edge of its eye would show as a blur once magnified.
    val window = smooth(0.18f, 0.42f, d)
    val fade = 1f - smooth(0.85f, 1f, d)
    val iris = Path().apply { addOval(eye.inflate(EYE_MARGIN)) }
    drawRect(OPENING_FIELD, alpha = fade)
    val rim = Stroke(width = RIM.toPx() / s)
    translate(at.x - eye.center.x * s, at.y - eye.center.y * s) {
        scale(s, s, pivot = Offset.Zero) {
            val full = IntSize(MARK_VIEWPORT.toInt(), MARK_VIEWPORT.toInt())
            clipPath(disc) { drawImage(art, dstSize = full, alpha = fade, filterQuality = FilterQuality.Medium) }
            // Over the picture, and free to spill past its circle (the sleepy cat's z's do).
            decorate()
            // The same band of light as the other icons get while it settles.
            if (st in 0.05f..0.98f && d == 0f) {
                val x = -30f + 170f * st
                drawPath(
                    disc,
                    Brush.linearGradient(
                        listOf(Color(0x00DADADA), Color(0x8CDADADA), Color(0x00DADADA)),
                        start = Offset(x - 18f, 30f),
                        end = Offset(x + 18f, 78f),
                    ),
                    blendMode = BlendMode.SrcAtop,
                )
            }
            if (window > 0f) {
                drawPath(iris, Color.Black, alpha = window, blendMode = BlendMode.DstOut)
                drawPath(iris, Color.White, alpha = window * fade, style = rim)
            }
        }
    }
}

/** The chosen icon as the opening draws it: its layers at the splash's size, and the colour of its edge. */
private class OpeningLook(
    val background: ImageBitmap?,
    val foreground: ImageBitmap?,
    val rim: Color,
    val art: Boolean,
    /** For a character, the eye the opening goes in through, in the 108-unit icon. */
    val eye: Rect? = null,
    val intro: Intro = Intro.Wave,
    /** The colour of the rings a wave icon sends out as it plays. */
    val glow: Color = rim,
)

/** What the icon does between settling and the dive, and for how long. */
private enum class Intro(val ms: Int) {
    /** The wave mark plays a few beats. */
    Wave(780),
    /** Straight in (Bunny). */
    None(0),
    /** The skull's eyes light up. */
    Ignite(760),
    /** The sleepy cat opens its eyes and blinks. */
    Wake(1150),
}

private fun openingLook(context: android.content.Context, icon: com.opentune.ui.settings.AppIcon, px: Int): OpeningLook? {
    val adaptive = context.resources.getDrawable(icon.resource, context.theme) as? AdaptiveIconDrawable ?: return null
    fun layer(d: android.graphics.drawable.Drawable?): android.graphics.Bitmap? {
        if (d == null) return null
        val bitmap = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, px, px)
        d.draw(android.graphics.Canvas(bitmap))
        return bitmap
    }
    val background = layer(adaptive.background)
    val foreground = if (icon.art) null else layer(adaptive.foreground)
    // The edge takes the mark's colour (dark on Pearl, gold on Gold); white round a picture.
    val rim = foreground?.let(::averageInk) ?: Color.White
    // The rings take the disc's colour, or the mark's when the disc is near black.
    val disc = background?.let(::averageInk)
    // Brightened in its own hue, so a deep disc (Ocean's blue) still reads as light on the black.
    val glow = if (disc == null || disc.luminance() < 0.08f) rim else vivid(disc)
    val (eye, intro) = when (icon) {
        com.opentune.ui.settings.AppIcon.Bunny -> BUNNY_EYE to Intro.None
        com.opentune.ui.settings.AppIcon.Skull -> SKULL_EYES.last() to Intro.Ignite
        com.opentune.ui.settings.AppIcon.Sleepy -> SLEEPY_OPEN_EYE to Intro.Wake
        else -> null to (if (icon.art) Intro.None else Intro.Wave)
    }
    return OpeningLook(background?.asImageBitmap(), foreground?.asImageBitmap(), rim, icon.art, eye, intro, glow)
}

/** [c] at full brightness, keeping its hue; a grey stays grey. */
private fun vivid(c: Color): Color {
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(c.toArgb(), hsv)
    if (hsv[1] > 0.15f) hsv[1] = hsv[1].coerceAtLeast(0.55f)
    hsv[2] = 1f
    return Color(android.graphics.Color.HSVToColor(hsv))
}

/** The average colour of the solid pixels in [bitmap], sampled on a grid. */
private fun averageInk(bitmap: android.graphics.Bitmap): Color? {
    var r = 0L; var g = 0L; var b = 0L; var n = 0
    val step = (bitmap.width / 48).coerceAtLeast(1)
    for (y in 0 until bitmap.height step step) for (x in 0 until bitmap.width step step) {
        val p = bitmap.getPixel(x, y)
        if (android.graphics.Color.alpha(p) < 200) continue
        r += android.graphics.Color.red(p); g += android.graphics.Color.green(p); b += android.graphics.Color.blue(p); n++
    }
    return if (n == 0) null else Color((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
}

/**
 * Advances [target] over [ms] of counted frame time: each drawn frame
 * adds its real length, capped, so a late frame slows the phase instead
 * of skipping it forward.
 */
private suspend fun runPhase(target: Animatable<Float, AnimationVector1D>, ms: Int, easing: Easing, onProgress: (Float) -> Unit = {}) {
    var progress = 0f
    var last = -1L
    while (progress < 1f) {
        val t = withFrameNanos { it }
        if (last >= 0) progress += (t - last).coerceAtMost(25_000_000L).toFloat() / (ms * 1_000_000f)
        last = t
        target.snapTo(easing.transform(progress.coerceAtMost(1f)))
        onProgress(target.value)
    }
    target.snapTo(1f)
}

private fun smooth(from: Float, to: Float, x: Float): Float {
    val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/** The width of the white edge around the mark. */
private val RIM = 2.5.dp
private const val SETTLE_MS = 620
private const val HOLD_MS = 60L
private const val DIVE_MS = 900
/** The slower way in, through an eye. */
private const val EYE_DIVE_MS = 1600
/** How much wider than the eye its window is cut, in icon units. */
private const val EYE_MARGIN = 1.2f
// The characters' eyes, measured off their art (in the 108-unit icon).
private val BUNNY_EYE = Rect(56.5f, 54f, 71.8f, 69.1f)
/** The skull's sockets, left then right; the dive goes into the right one, nearer the middle. */
private val SKULL_EYES = listOf(Rect(33.2f, 50.5f, 40.2f, 64.5f), Rect(48.5f, 54.8f, 57.2f, 71.2f))
/** The sleepy cat's eyes: the middle of each lid's line, and how far the lid is tilted. */
private val SLEEPY_EYES = listOf(Offset(47.75f, 54.8f) to -14f, Offset(65.65f, 55.5f) to 0f)
private const val SLEEPY_RX = 7.3f
private const val SLEEPY_RY = 9f
private val SLEEPY_EYE = Color(0xFFFE67E0)
/** The right eye wide open, where the dive goes in. */
private val SLEEPY_OPEN_EYE = Rect(58.4f, 47.85f, 72.9f, 64.5f)
/** When the beats fall in a wave icon's play, and how much of it a ring lasts. */
private val BEATS = listOf(0.1f, 0.38f, 0.66f)
private const val RING_LIFE = 0.42f
/** How many columns the playing wave is cut into. */
private const val STRIPS = 72
/** How many times its size the mark grows to by the end of the dive, enough for its band to fill the screen. */
private const val ZOOM = 90f
/** The same for a round picture icon, whose whole circle is the window. */
private const val ART_ZOOM = 9f
/** The splash's round mask: 160dp of the 240dp icon, in [MARK_VIEWPORT] units. */
private const val DISC_RADIUS = 36f
