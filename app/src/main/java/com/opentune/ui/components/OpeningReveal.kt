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
 * toward you until the app fills the screen, as if flying through the logo. The app behind the
 * window never moves: it is simply revealed. [onDive] reports the dive, 0 to 1,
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
        // The wave plays a few beats before the dive. Linear, since the beats keep their own time.
        runPhase(play, PLAY_MS, LinearEasing)
        delay(HOLD_MS)
        // Through the mark the camera gathers speed.
        runPhase(dive, DIVE_MS, CubicBezierEasing(0.6f, 0f, 0.85f, 0.35f)) { report(it) }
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
        // The system splash draws the 108-unit icon 240dp across; start exactly there.
        val base = 240.dp.toPx() / MARK_VIEWPORT
        // The wave plays: a few beats, each a thump of the icon and a ring of sound leaving it.
        val wave = p > 0f && p < 1f
        val thump = if (wave) BEATS.sumOf { pulse(p, it).toDouble() }.toFloat() else 0f
        // The icon grows a touch as it settles and never comes back: the dive continues straight
        // from that size, so the whole opening is one motion with no false start in it.
        val breathe = 1f + 0.05f * st + 0.045f * thump
        val s = base * breathe * exp(ln(ZOOM) * d * d)
        val window = smooth(0.04f, 0.28f, d)
        val fade = 1f - smooth(0.8f, 1f, d)
        // A wave icon's coloured disc gives way to the black field as the mark opens, so a light
        // icon (Pearl) doesn't fill the screen around the window as it grows.
        val discFade = 1f - smooth(0.2f, 0.6f, d)
        // The edge is in the mark's colour against its disc, and turns white as the disc gives way to black.
        val rimColor = androidx.compose.ui.graphics.lerp(Color.White, look?.rim ?: Color.White, discFade)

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
                    clipPath(disc) { drawImage(bg, dstSize = full, alpha = discFade, filterQuality = FilterQuality.Medium) }
                }
                // The mark, in the icon's own colours (white on the classic black).
                run {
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
                        mark,
                        Brush.linearGradient(
                            listOf(Color(0x00DADADA), Color(0xE6DADADA), Color(0x00DADADA)),
                            start = Offset(x - 18f, 30f),
                            end = Offset(x + 18f, 78f),
                        ),
                        blendMode = BlendMode.SrcAtop,
                    )
                }
                // Then the mark becomes a window onto the app.
                if (window > 0f) drawPath(mark, Color.Black, alpha = window, blendMode = BlendMode.DstOut)
                // Its edge outlines the window, so the way in shows even when the app behind is as
                // dark as the field around it.
                if (fade > 0f && !wave) drawPath(mark, rimColor, alpha = fade, style = rim)
            }
        }
    }
}

/** A beat at [at] in the play, as a quick swell and fall. */
private fun pulse(p: Float, at: Float): Float {
    val x = (p - at) / 0.07f
    return exp(-x * x)
}

/** The chosen icon as the opening draws it: its layers at the splash's size, and the colour of its edge. */
private class OpeningLook(
    val background: ImageBitmap?,
    val foreground: ImageBitmap?,
    val rim: Color,
    /** The colour of the rings the icon sends out as it plays. */
    val glow: Color = rim,
)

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
    val foreground = layer(adaptive.foreground)
    // The edge takes the mark's colour (dark on Pearl, gold on Gold).
    val rim = foreground?.let(::averageInk) ?: Color.White
    // The rings take the disc's colour, or the mark's when the disc is near black.
    val disc = background?.let(::averageInk)
    // Brightened in its own hue, so a deep disc (Ocean's blue) still reads as light on the black.
    val glow = if (disc == null || disc.luminance() < 0.08f) rim else vivid(disc)
    return OpeningLook(background?.asImageBitmap(), foreground?.asImageBitmap(), rim, glow)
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
/** How long the wave plays between settling and the dive. */
private const val PLAY_MS = 780
/** When the beats fall in a wave icon's play, and how much of it a ring lasts. */
private val BEATS = listOf(0.1f, 0.38f, 0.66f)
private const val RING_LIFE = 0.42f
/** How many columns the playing wave is cut into. */
private const val STRIPS = 72
/** How many times its size the mark grows to by the end of the dive, enough for its band to fill the screen. */
private const val ZOOM = 90f
/** The splash's round mask: 160dp of the 240dp icon, in [MARK_VIEWPORT] units. */
private const val DISC_RADIUS = 36f
