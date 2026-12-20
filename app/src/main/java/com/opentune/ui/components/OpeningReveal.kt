package com.opentune.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.Easing
import androidx.compose.runtime.withFrameNanos
import androidx.compose.animation.core.CubicBezierEasing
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
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import kotlin.math.exp
import kotlin.math.ln
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Plays once per launch of the app, not each time the screen is rebuilt. */
object Opening {
    var played = false
}

/** The splash's black, which the system splash screen and the icon use too. */
val OPENING_FIELD = Color.Black

/**
 * The opening: the launcher icon that's chosen (Settings › App icon) takes over from the system
 * splash at the same size, settles with a glint of light across it, then the screen dives into
 * it: its mark turns into a window onto the app, outlined in the mark's own colour, and rushes
 * toward you until the app fills the screen, as if flying through the logo. The app behind the
 * window never moves: it is simply revealed. [onDive] reports the dive, 0 to 1,
 * so the app behind can come forward as it's revealed. The mark keeps the splash's size and
 * carries no rim until the window starts to open, so the handover shows the same mark the
 * splash showed; the settle is the glint alone. Its motion runs on real elapsed time: when
 * the app is busy and a frame comes late, that frame lands further along the same path —
 * lag shortens what remains, it never stretches the opening. The whole settle and dive are
 * budgeted at 1,200ms of wall time however the frames fall. [onDone] removes this. [icon] is the chosen
 * icon unless one is given.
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
    val dive = remember { Animatable(0f) }
    val done by rememberUpdatedState(onDone)
    val report by rememberUpdatedState(onDive)
    LaunchedEffect(Unit) {
        // The mark stands still until the splash has gone and two frames of the
        // app behind it have drawn. The cap is real time, so a busy main thread
        // can never stretch the wait past it waiting on a lost signal.
        withTimeoutOrNull(1_500L) {
            com.opentune.data.OpeningGate.splashGoneFlow.first { it }
        }
        withFrameNanos { it }
        withFrameNanos { it }
        runPhase(settle, SETTLE_MS, CubicBezierEasing(0.2f, 0f, 0f, 1f))
        // Through the mark the camera gathers speed.
        runPhase(dive, DIVE_MS, CubicBezierEasing(0.6f, 0f, 0.85f, 0.35f)) { report(it) }
        report(1f)
        com.opentune.data.OpeningGate.open()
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
        // The system splash draws the 108-unit icon 240dp across; the mark stays exactly
        // that size through the settle and only grows once the dive takes it.
        val base = 240.dp.toPx() / MARK_VIEWPORT
        val s = base * exp(ln(ZOOM) * d * d)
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
                // The icon's background, round as the splash shows it.
                look?.background?.let { bg ->
                    clipPath(disc) { drawImage(bg, dstSize = full, alpha = discFade, filterQuality = FilterQuality.Medium) }
                }
                // The mark, in the icon's own colours (white on the classic black).
                val fg = look?.foreground
                if (fg != null) drawImage(fg, dstSize = full, alpha = 1f - window, filterQuality = FilterQuality.Medium)
                else drawPath(mark, Color.White, alpha = 1f - window)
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
                // dark as the field around it. The rim arrives with the window and leaves with
                // the fade: before the window opens the mark is the splash's mark, unoutlined.
                val rimAlpha = window.coerceAtMost(fade)
                if (rimAlpha > 0f) drawPath(mark, rimColor, alpha = rimAlpha, style = rim)
            }
        }
    }
}

/** The chosen icon as the opening draws it: its layers at the splash's size, and the colour of its edge. */
private class OpeningLook(
    val background: ImageBitmap?,
    val foreground: ImageBitmap?,
    val rim: Color,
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
    return OpeningLook(background?.asImageBitmap(), foreground?.asImageBitmap(), rim)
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
 * Advances [target] over [ms] of real time: progress is the frame's own
 * timestamp measured from the phase's first frame, uncapped, so a late
 * frame lands further along the path and the phase still ends on time.
 */
private suspend fun runPhase(target: Animatable<Float, AnimationVector1D>, ms: Int, easing: Easing, onProgress: (Float) -> Unit = {}) {
    var startNanos = -1L
    while (true) {
        val frameNanos = withFrameNanos { it }
        if (startNanos < 0L) startNanos = frameNanos
        val progress = ((frameNanos - startNanos).toFloat() / (ms * 1_000_000f)).coerceIn(0f, 1f)
        target.snapTo(easing.transform(progress))
        onProgress(target.value)
        if (progress >= 1f) break
    }
    target.snapTo(1f)
}

private fun smooth(from: Float, to: Float, x: Float): Float {
    val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/** The width of the white edge around the mark. */
private val RIM = 2.5.dp
/** Settle (the glint) and dive together: 300 + 900 = 1,200ms of real time, no hold between. */
private const val SETTLE_MS = 300
private const val DIVE_MS = 900
/** How many times its size the mark grows to by the end of the dive, enough for its band to fill the screen. */
private const val ZOOM = 90f
/** The splash's round mask: 160dp of the 240dp icon, in [MARK_VIEWPORT] units. */
private const val DISC_RADIUS = 36f
