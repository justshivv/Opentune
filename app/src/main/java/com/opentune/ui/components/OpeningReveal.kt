package com.opentune.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.Easing
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.runtime.mutableFloatStateOf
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
 *
 * With [settleAtElapsedMs] the mark first stands motionless — no glint,
 * no growth, the splash's own picture — only until that wall-clock
 * deadline on the elapsed-realtime clock (a short hold from process
 * start, set by the caller), and then settles whether or not the app
 * behind it has mounted: the animation answers to the clock and the
 * first frame alone, never to app readiness, so a slow mount cannot
 * delay it. The dive lands on whatever the caller composed under the
 * field from the first frame — the Home shell on a launch — never a
 * blank background. Callers that play the reveal over an
 * already-composed screen leave it unset and keep the old timing.
 *
 * With [gateOwnedByCaller] landing does not open the opening gate: the
 * caller opens it once the app has mounted onto the shell, so Home's
 * sections and the publish freeze still release exactly at gate-open,
 * after the opening, as they did when the app mounted under the mark.
 *
 * With [season] the mark opens in it: snow, sun, leaves, flowers or rain round it on the field
 * (see [SeasonScene]), and the settle takes [SEASON_SETTLE_MS] so there's time to see it. It's
 * asked for as the screen draws, since the season is worked out while the first frame is on its
 * way; one that comes late only starts later, and nothing waits for it.
 */
@Composable
internal fun OpeningReveal(onDive: (Float) -> Unit, onDone: () -> Unit, icon: com.opentune.ui.settings.AppIcon? = null, settleAtElapsedMs: Long? = null, gateOwnedByCaller: Boolean = false, season: (() -> com.opentune.data.Season?)? = null) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { com.opentune.data.OpeningTrace.noteReveal() }
    val density = LocalDensity.current
    val mark = remember { markPath() }
    val disc = remember { Path().apply { addOval(Rect(Offset(MARK_VIEWPORT / 2f, MARK_VIEWPORT / 2f), DISC_RADIUS)) } }
    val look = remember(icon) {
        val chosen = icon ?: runCatching { com.opentune.ui.settings.AppIcon.selected(context) }.getOrDefault(com.opentune.ui.settings.AppIcon.Classic)
        runCatching { openingLook(context, chosen, with(density) { 240.dp.roundToPx() }) }.getOrNull()
    }
    // Draw objects built once, not per frame: the glint's brushes at
    // fixed steps across the mark (the band moves further per frame
    // than one step, so the steps never show), and the icon's full size.
    val glintBrushes = remember { glintBrushes() }
    val fullSize = remember { IntSize(MARK_VIEWPORT.toInt(), MARK_VIEWPORT.toInt()) }
    val baseScale = remember(density) { with(density) { 240.dp.toPx() } / MARK_VIEWPORT }
    val rimPx = remember(density) { with(density) { RIM.toPx() } }
    val around = season?.invoke()
    val scene = remember(around) { around?.let(::SeasonScene) }
    // Seconds the season has been going; read only as the canvas draws.
    val sceneTime = remember { mutableFloatStateOf(0f) }
    if (scene != null) LaunchedEffect(scene) {
        val first = withInfiniteAnimationFrameNanos { it }
        while (true) withInfiniteAnimationFrameNanos { sceneTime.floatValue = (it - first) / 1e9f }
    }
    val settleMs = if (season == null) SETTLE_MS else SEASON_SETTLE_MS
    val settle = remember { Animatable(0f) }
    val dive = remember { Animatable(0f) }
    val done by rememberUpdatedState(onDone)
    val report by rememberUpdatedState(onDive)
    LaunchedEffect(Unit) {
        // No wait for a splash-gone signal: that signal, its timeout and the
        // animation all run on the main thread, so any heavy work queued
        // there stretches the "capped" wait without bound and the mark stands
        // as a second splash. The splash fades over this same mark at the
        // same size, so the handover is one picture either way.
        //
        // The settle hold is different in kind: it is a deadline on the
        // elapsed-realtime clock, not a signal that can be lost and not
        // a frame count. Nothing mounts on the main thread ahead of it
        // on a launch — the app mounts after landing, onto the shell —
        // so no composition can queue in front of the deadline and
        // stretch it; a first frame that arrives after the deadline
        // settles at once.
        settleAtElapsedMs?.let { awaitSettleDeadline(it) }
        com.opentune.data.OpeningTrace.mark(com.opentune.data.OpeningTrace.SETTLE_START)
        runPhase(settle, settleMs, CubicBezierEasing(0.2f, 0f, 0f, 1f))
        // Through the mark the camera gathers speed.
        com.opentune.data.OpeningTrace.mark(com.opentune.data.OpeningTrace.DIVE_START)
        runPhase(dive, DIVE_MS, CubicBezierEasing(0.6f, 0f, 0.85f, 0.35f)) { report(it) }
        report(1f)
        com.opentune.data.OpeningTrace.mark(com.opentune.data.OpeningTrace.LANDING)
        if (!gateOwnedByCaller) com.opentune.data.OpeningGate.open()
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
        val s = baseScale * exp(ln(ZOOM) * d * d)
        val window = smooth(0.04f, 0.28f, d)
        val fade = 1f - smooth(0.8f, 1f, d)
        // A wave icon's coloured disc gives way to the black field as the mark opens, so a light
        // icon (Pearl) doesn't fill the screen around the window as it grows.
        val discFade = 1f - smooth(0.2f, 0.6f, d)
        // The edge is in the mark's colour against its disc, and turns white as the disc gives way to black.
        val rimColor = androidx.compose.ui.graphics.lerp(Color.White, look?.rim ?: Color.White, discFade)

        drawRect(OPENING_FIELD, alpha = fade)
        // Gone before the mark's edge passes over it, so the app comes up on a clear field.
        scene?.run { draw(sceneTime.floatValue, 1f - smooth(0.2f, 0.7f, d), d) }
        // An edge that stays the same width on screen however big the icon gets.
        val rimStroke = Stroke(width = rimPx / s, join = StrokeJoin.Round)
        translate(center.x - MARK_VIEWPORT / 2f * s, center.y - MARK_VIEWPORT / 2f * s) {
            scale(s, s, pivot = Offset.Zero) {
                // The icon's background, round as the splash shows it.
                look?.background?.let { bg ->
                    clipPath(disc) { drawImage(bg, dstSize = fullSize, alpha = discFade, filterQuality = FilterQuality.Medium) }
                }
                // The mark, in the icon's own colours (white on the classic black).
                val fg = look?.foreground
                if (fg != null) drawImage(fg, dstSize = fullSize, alpha = 1f - window, filterQuality = FilterQuality.Medium)
                else drawPath(mark, Color.White, alpha = 1f - window)
                // A band of light that runs across the icon once as it settles,
                // from the cached brushes: no allocation in the draw.
                if (st in 0.05f..0.98f && d == 0f) {
                    val step = (st * (glintBrushes.size - 1)).toInt().coerceIn(0, glintBrushes.size - 1)
                    drawPath(mark, glintBrushes[step], blendMode = BlendMode.SrcAtop)
                }
                // Then the mark becomes a window onto the app.
                if (window > 0f) drawPath(mark, Color.Black, alpha = window, blendMode = BlendMode.DstOut)
                // Its edge outlines the window, so the way in shows even when the app behind is as
                // dark as the field around it. The rim arrives with the window and leaves with
                // the fade: before the window opens the mark is the splash's mark, unoutlined.
                val rimAlpha = window.coerceAtMost(fade)
                if (rimAlpha > 0f) drawPath(mark, rimColor, alpha = rimAlpha, style = rimStroke)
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

/**
 * Holds the mark motionless until [deadlineElapsedMs] on the
 * elapsed-realtime clock, and not a frame longer: the wait is a plain
 * timed delay of the remaining wall-clock time, so frame delivery —
 * or a busy main thread elsewhere — cannot stretch it by counting.
 * A deadline already past returns at once.
 */
private suspend fun awaitSettleDeadline(deadlineElapsedMs: Long) {
    val remainingMs = deadlineElapsedMs - android.os.SystemClock.elapsedRealtime()
    if (remainingMs > 0) delay(remainingMs)
}

/** The glint's band at fixed steps across the mark, built once. */
private fun glintBrushes(): List<Brush> {
    val colours = listOf(Color(0x00DADADA), Color(0xE6DADADA), Color(0x00DADADA))
    return List(GLINT_STEPS) { step ->
        val x = -30f + 170f * (step.toFloat() / (GLINT_STEPS - 1))
        Brush.linearGradient(colours, start = Offset(x - 18f, 30f), end = Offset(x + 18f, 78f))
    }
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
/** The settle with a season round the mark: long enough for the snow to be seen falling. */
private const val SEASON_SETTLE_MS = 1_200
/** Cached glint positions; one step is well under a frame's travel. */
private const val GLINT_STEPS = 64
/** How many times its size the mark grows to by the end of the dive, enough for its band to fill the screen. */
private const val ZOOM = 90f
/** The splash's round mask: 160dp of the 240dp icon, in [MARK_VIEWPORT] units. */
private const val DISC_RADIUS = 36f
