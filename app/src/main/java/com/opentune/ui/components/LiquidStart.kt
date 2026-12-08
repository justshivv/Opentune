package com.opentune.ui.components

import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.InterfaceSettings
import com.opentune.data.settings.PerformanceProfile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Liquid song start (Settings › Motion and feel): a song tapped in a list turns its cover edge
 * on, comes out of the turn as a round disc and drops along a short arc into the mini player's
 * cover. The first time the player then opens on that song, its cover fills in through a drop
 * of glass (see [rememberLiquidDroplet]), and closing the player sends the disc back up into
 * the row it came from, where it turns back into the square cover.
 *
 * A tap leaves the row's place here ([LiquidSource.tap]); the mini player says which song it
 * shows ([nowPlaying]), and when that's the song tapped, a moment later, the drop starts. So a
 * tap that doesn't start that song (a pick in a selection, a song already playing) does nothing.
 *
 * Everything on screen is the one [flight] and the [progress] it has made: the disc drawn by
 * [LiquidStartLayer], the row's cover hidden under it and the mini player's cover waiting for
 * it all read those two, so when the flight ends, or is cancelled (another tap, a skip, the
 * player opening over it), all of them are back as they were on that frame. Main thread only.
 */
object LiquidStart {
    /** A tap this long before its song starts no longer drops a disc. */
    internal const val TAP_FRESH_MS = 1_500L
    internal const val DROP_MS = 850
    internal const val RETURN_MS = 760
    internal const val DROPLET_MS = 900
    /** The share of a drop spent turning the cover into a disc. */
    internal const val FLIP = 0.22f
    /** The last share of a drop over which the mini player's own cover is back, under the landing disc. */
    internal const val LAND = 0.08f

    enum class Kind { DROP, RETURN }

    internal class Tap(
        val videoId: String, val url: String?, val bounds: Rect, val cornerPx: Float, val at: Long,
        val source: LiquidSource, val rich: Boolean,
    )

    /** A disc on its way: down from [from] into the mini player ([Kind.DROP]) or back up into it ([Kind.RETURN]). */
    internal class Flight(
        val kind: Kind, val videoId: String, val url: String?, val source: LiquidSource,
        val from: Rect, val cornerPx: Float, val rich: Boolean,
    )

    private var pending: Tap? = null
    /** The song the mini player last said it shows. */
    private var shown: String? = null

    /** The disc on screen, if one is. */
    internal var flight by mutableStateOf<Flight?>(null)
        private set

    /**
     * The flight the layer has put on screen. The row's cover and the mini player's step aside
     * only once it has, so no frame shows neither them nor the disc.
     */
    internal var drawn by mutableStateOf<Flight?>(null)

    /** How far [flight] has got, 0 to 1; written each frame by the layer, read only while drawing. */
    internal var progress by mutableFloatStateOf(0f)

    /** The song whose first opening of the player fills its cover through the drop of glass. */
    internal var dropletFor: String? = null
        private set
    /** Whether that drop is the shader's, or the plain one. */
    internal var dropletRich = false
        private set

    /** The tap that started the song playing, while the player may close back into its row. */
    private var started: Tap? = null
    /** The player opened through the drop: its close sends the disc back to [started]'s row. */
    private var returnArmed = false

    /** Where the layer the disc is drawn in sits, in the root: a return only goes to a row inside it. */
    internal var screen: Rect? = null

    /** Tests: the shader drop (true) or the plain one (false), whatever the phone. */
    @VisibleForTesting internal var richOverride: Boolean? = null

    /** Whether songs start this way with these settings. */
    fun allowed(ui: InterfaceSettings): Boolean = ui.liquidSongStart && !ui.reduceAnimation

    /**
     * Whether the glass is the real thing: the cover bent by a shader (Android 13 and up, glass
     * not turned lite on this phone, not Lite mode or Battery saver). Otherwise the drop is a
     * plain grow and fade, and the cover turns flat, without perspective.
     */
    fun rich(ui: InterfaceSettings): Boolean = richOverride
        ?: (liquidGlassSupported && !GlassPerformance.lite && !ui.liteMode && ui.performanceProfile != PerformanceProfile.BATTERY_SAVER)

    internal fun tapped(source: LiquidSource, videoId: String, url: String?, now: Long = SystemClock.uptimeMillis()) {
        val ui = AppSettings.ui.value
        val at = source.bounds()
        pending = if (!allowed(ui) || systemAnimationsRemoved() || at == null) null
            else Tap(videoId, url, at, source.cornerPx(), now, source, rich(ui))
    }

    /** The mini player shows [videoId]. If it's the song just tapped, its disc drops. */
    fun nowPlaying(videoId: String, now: Long = SystemClock.uptimeMillis()) {
        if (videoId == shown) return
        shown = videoId
        val tap = pending
        pending = null
        if (tap != null && tap.videoId == videoId && now - tap.at in 0..TAP_FRESH_MS && tap.source.bounds() != null) {
            progress = 0f
            flight = Flight(Kind.DROP, videoId, tap.url, tap.source, tap.bounds, tap.cornerPx, tap.rich)
            dropletFor = videoId
            dropletRich = tap.rich
            started = tap
            returnArmed = false
            return
        }
        // Another song: whatever was under way for the last one stops where it is.
        flight = null
        dropletFor = null
        started = null
        returnArmed = false
    }

    /** The player is opening: a disc still dropping gives way to it (its cover takes over). */
    fun playerOpened() {
        flight = null
    }

    /** True once, for the player's cover of [videoId], if it's to fill in through the drop. */
    fun claimDroplet(videoId: String): Boolean {
        if (dropletFor != videoId) return false
        dropletFor = null
        returnArmed = started?.videoId == videoId
        return true
    }

    /** The player has closed: if it opened through the drop, the disc goes back up into its row, when that's on screen. */
    fun playerClosed() {
        if (!returnArmed) return
        returnArmed = false
        val tap = started ?: return
        started = null
        if (!allowed(AppSettings.ui.value)) return
        val at = tap.source.bounds() ?: return
        val visible = tap.source.visibleBounds() ?: return
        // Only a row wholly in view: half under a bar or the screen's edge, it would land on nothing.
        if (abs(visible.height - at.height) > 1f || abs(visible.width - at.width) > 1f) return
        val inside = screen
        if (inside != null && (at.top < inside.top || at.bottom > inside.bottom)) return
        progress = 0f
        flight = Flight(Kind.RETURN, tap.videoId, tap.url, tap.source, at, tap.source.cornerPx(), tap.rich)
    }

    internal fun finished(f: Flight) {
        if (flight === f) {
            flight = null
            progress = 0f
        }
        if (drawn === f) drawn = null
    }

    /** Everything forgotten: the setting was turned off, or motion reduced. */
    fun clear() {
        pending = null
        shown = null
        flight = null
        drawn = null
        progress = 0f
        dropletFor = null
        started = null
        returnArmed = false
    }

    /** How much of [source]'s own cover shows: none while its disc is out, back as the disc lands in the mini player. */
    internal fun sourceAlpha(source: LiquidSource): Float {
        val f = flight ?: return 1f
        if (f.source !== source || drawn !== f) return 1f
        return when (f.kind) {
            Kind.DROP -> smoothstep(0.82f, 1f, progress)
            Kind.RETURN -> 0f
        }
    }

    /** How much of the mini player's cover shows: none while a disc drops toward it, until the disc is all but on it. */
    internal fun miniCoverAlpha(): Float {
        val f = flight ?: return 1f
        return if (f.kind == Kind.DROP && drawn === f && progress < 1f - LAND) 0f else 1f
    }

    /**
     * Where the disc is at [t] of a drop (a return runs the same way back, at 1 - t): [from] the
     * row's cover (corner [fromCorner]) [to] the mini player's (corner [toCorner]), [discPx] across
     * once out of the turn, hopping [hopPx] up before it falls.
     */
    internal fun dropFrame(t: Float, from: Rect, to: Rect, discPx: Float, fromCorner: Float, toCorner: Float, hopPx: Float): DiscFrame {
        val side = minOf(from.width, from.height)
        val start = from.center
        if (t <= FLIP) {
            val q = FastOutSlowInEasing.transform((t / FLIP).coerceIn(0f, 1f))
            val angle = 180f * q
            val size = side + (discPx - side) * q
            val disc = angle >= 90f
            return DiscFrame(
                start.x, start.y, size,
                turn = if (disc) angle - 180f else angle,
                cornerPx = if (disc) size / 2f else fromCorner * size / side.coerceAtLeast(1f),
                lift = q,
            )
        }
        val u = ((t - FLIP) / (1f - FLIP)).coerceIn(0f, 1f)
        val e = DROP_EASING.transform(u)
        val end = to.center
        // A hop up and over, then the fall: one quadratic curve through a point above the start.
        val control = Offset(start.x + (end.x - start.x) * 0.25f, minOf(start.y, end.y) - hopPx)
        val k = 1f - e
        val x = k * k * start.x + 2f * k * e * control.x + e * e * end.x
        val y = k * k * start.y + 2f * k * e * control.y + e * e * end.y
        val size = discPx + (to.width - discPx) * e
        val round = size / 2f
        val corner = if (e < 0.85f) round else round + (toCorner - round) * ((e - 0.85f) / 0.15f)
        return DiscFrame(x, y, size, turn = 0f, cornerPx = corner, lift = 1f - e)
    }

    /** The disc's frame for flight [f] at [t]. */
    internal fun frame(f: Flight, t: Float, to: Rect, discPx: Float, toCorner: Float, hopPx: Float): DiscFrame =
        dropFrame(if (f.kind == Kind.DROP) t else 1f - t, f.from, to, discPx, f.cornerPx, toCorner, hopPx)

    /** The disc's size once out of the turn, for a cover [side] across: a little smaller than a card's, bigger than a row's. */
    internal fun discSize(side: Float, density: Density): Float = with(density) {
        (side * 0.9f).coerceIn(76.dp.toPx(), 150.dp.toPx())
    }

    private val DROP_EASING = CubicBezierEasing(0.45f, 0f, 0.25f, 1f)
}

/** The disc at one moment: its centre, its size across, how far it's turned (degrees, 0 facing), its corner and how high it's lifted (0..1, for its shadow). */
internal class DiscFrame(val cx: Float, val cy: Float, val size: Float, val turn: Float, val cornerPx: Float, val lift: Float)

private fun smoothstep(a: Float, b: Float, x: Float): Float {
    val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/** A cover a song can start from: put [liquidSource] on the cover and call [tap] as the row is tapped. */
@Stable
class LiquidSource internal constructor(private val shape: Shape, private val density: Density) {
    internal var coords: LayoutCoordinates? = null

    /** Where the cover is in the root, whole, even where a list clips it. */
    internal fun bounds(): Rect? {
        val c = coords?.takeIf { it.isAttached } ?: return null
        if (c.size.width <= 0 || c.size.height <= 0) return null
        return Rect(c.positionInRoot(), c.size.toSize())
    }

    /** The part of the cover not clipped away by what it's in. */
    internal fun visibleBounds(): Rect? = coords?.takeIf { it.isAttached }?.boundsInRoot()

    internal fun cornerPx(): Float {
        val c = coords?.takeIf { it.isAttached } ?: return 0f
        return (shape as? CornerBasedShape)?.topStart?.toPx(c.size.toSize(), density) ?: 0f
    }

    /** The row is being tapped to play [videoId], whose cover is [url]. */
    fun tap(videoId: String, url: String?) = LiquidStart.tapped(this, videoId, url)
}

/** A cover in [shape] songs can start from, or null while Liquid song start is off. */
@Composable
fun rememberLiquidSource(shape: Shape): LiquidSource? {
    val ui by AppSettings.ui.collectAsState()
    if (!LiquidStart.allowed(ui)) return null
    val density = LocalDensity.current
    return remember(shape, density) { LiquidSource(shape, density) }
}

/** On the cover of [source]: where its disc starts from, and hidden while the disc is out. Nothing without a source. */
fun Modifier.liquidSource(source: LiquidSource?): Modifier =
    if (source == null) this
    else this.onPlaced { source.coords = it }.graphicsLayer { alpha = LiquidStart.sourceAlpha(source) }

/**
 * The disc, over the pages and the mini player. Drawn only while there is one, and then only
 * moved, turned and clipped in its layer each frame: nothing is composed or laid out again
 * while it flies, and its picture is the row's own, already loaded.
 */
@Composable
fun LiquidStartLayer() {
    val ui by AppSettings.ui.collectAsState()
    val on = LiquidStart.allowed(ui)
    LaunchedEffect(on) { if (!on) LiquidStart.clear() }
    val f = LiquidStart.flight ?: return
    key(f) { FlightView(f) }
}

@Composable
private fun FlightView(f: LiquidStart.Flight) {
    val density = LocalDensity.current
    LaunchedEffect(f) {
        val clock = Animatable(0f)
        try {
            LiquidStart.progress = 0f
            // A first song: the mini player is only now coming in; give it a moment to say where its cover is.
            var frames = 0
            while (f.kind == LiquidStart.Kind.DROP && PlayerMorph.miniCover == null && frames++ < 30) withFrameNanos { }
            clock.animateTo(1f, tween(if (f.kind == LiquidStart.Kind.DROP) LiquidStart.DROP_MS else LiquidStart.RETURN_MS, easing = LinearEasing)) {
                // A flight that has just been replaced mustn't move the new one's disc.
                if (LiquidStart.flight === f) LiquidStart.progress = value
            }
        } finally {
            LiquidStart.finished(f)
        }
    }
    // Composed and about to draw: from this frame the disc stands in for the covers it replaces.
    androidx.compose.runtime.DisposableEffect(f) {
        LiquidStart.drawn = f
        onDispose { if (LiquidStart.drawn === f) LiquidStart.drawn = null }
    }
    val side = minOf(f.from.width, f.from.height)
    val discPx = LiquidStart.discSize(side, density)
    val box = maxOf(side, discPx)
    val hopPx = with(density) { 28.dp.toPx() }
    val squareCorner = with(density) { 12.dp.toPx() }
    val shadowPx = with(density) { 14.dp.toPx() }
    val fallbackSide = with(density) { 44.dp.toPx() }
    val fallbackLift = with(density) { 150.dp.toPx() }
    // Where this layer sits in the root, the flight's places being root places.
    val origin = remember { floatArrayOf(0f, 0f, 0f, 0f) }
    fun target(): Rect = PlayerMorph.miniCover ?: Rect(
        Offset(origin[0] + (origin[2] - fallbackSide) / 2f, origin[1] + origin[3] - fallbackLift),
        Size(fallbackSide, fallbackSide),
    )
    fun toCorner(to: Rect) = if (PlayerMorph.miniBarRound) to.width / 2f else squareCorner
    fun now(): DiscFrame {
        val to = target()
        return LiquidStart.frame(f, LiquidStart.progress, to, discPx, toCorner(to), hopPx)
    }
    Box(
        Modifier.fillMaxSize().onGloballyPositioned {
            val at = it.positionInRoot()
            origin[0] = at.x; origin[1] = at.y
            origin[2] = it.size.width.toFloat(); origin[3] = it.size.height.toFloat()
            LiquidStart.screen = Rect(at, it.size.toSize())
        },
    ) {
        Box(
            Modifier
                .layout { measurable, _ ->
                    val px = kotlin.math.ceil(box).toInt().coerceAtLeast(1)
                    val placeable = measurable.measure(Constraints.fixed(px, px))
                    layout(px, px) { placeable.place(0, 0) }
                }
                .graphicsLayer {
                    val fr = now()
                    val s = (fr.size / box).coerceAtLeast(0.001f)
                    transformOrigin = TransformOrigin.Center
                    translationX = fr.cx - origin[0] - box / 2f
                    translationY = fr.cy - origin[1] - box / 2f
                    scaleY = s
                    if (f.rich) {
                        scaleX = s
                        rotationY = fr.turn
                        cameraDistance = 12f * density.density
                    } else {
                        // No perspective: the cover narrows to its edge and widens again.
                        scaleX = s * abs(cos(fr.turn * PI.toFloat() / 180f)).coerceAtLeast(0.001f)
                    }
                    shape = RoundedCornerShape(fr.cornerPx / s)
                    clip = true
                    shadowElevation = shadowPx * fr.lift * (1f - abs(fr.turn) / 90f)
                    ambientShadowColor = Color.Black.copy(alpha = 0.3f)
                    spotShadowColor = Color.Black.copy(alpha = 0.25f)
                }
                .drawWithContent {
                    drawContent()
                    // Turned away from the light, the face darkens toward its edge.
                    val turned = abs(now().turn) / 90f
                    if (turned > 0.01f) drawRect(Color.Black.copy(alpha = 0.35f * turned))
                },
        ) {
            Artwork(f.url, Modifier.matchParentSize(), RectangleShape)
        }
    }
}

// ---- The player's cover filling in through a drop of glass ----

/** One drop of glass forming over the player's cover; [t] runs 0 (not there yet) to 1 (the plain cover). */
@Stable
class LiquidDroplet internal constructor(internal val rich: Boolean) {
    internal val t = Animatable(0f)
    /** The shader, made once per drop, its uniforms set each frame. */
    internal var shader: Any? = null

    /** How much of the cover's own shadow shows: none under the drop, back as it settles. */
    fun shadow(): Float = dropletFrame(t.value).shadow
}

/**
 * The drop of glass for the player's cover of [videoId], the first time the player opens on a
 * song started from a list with Liquid song start on; null otherwise, and the cover is drawn
 * exactly as it always is. [eligible]: the cover is the still picture (no music video or
 * Canvas over it). A skip drops it at once (the next song's cover is plain).
 */
@Composable
fun rememberLiquidDroplet(videoId: String, eligible: Boolean): LiquidDroplet? {
    val d = remember(videoId) { if (eligible && LiquidStart.claimDroplet(videoId)) LiquidDroplet(LiquidStart.dropletRich) else null } ?: return null
    LaunchedEffect(d) {
        // The player rises with the cover's place empty; the drop forms once it's nearly up.
        var frames = 0
        while ((PlayerMorph.sheetProgress?.invoke() ?: 1f) < 0.85f && frames++ < 120) withFrameNanos { }
        d.t.animateTo(1f, tween(LiquidStart.DROPLET_MS, easing = LinearEasing))
    }
    return d
}

/**
 * The drop's state at [t] (0..1). It appears as an empty, wobbling bead of glass about two
 * thirds the cover's size, fills with the cover as it swells, bending it hard at the rim with a
 * colour fringe and a lit edge, squares off into the cover's own rounded square, and settles
 * flat: at 1 it's exactly the plain cover.
 */
internal fun dropletFrame(t: Float): DropletFrame {
    val x = t.coerceIn(0f, 1f)
    val grow = BACK_OUT.transform((x / 0.8f).coerceIn(0f, 1f))
    val wobble = 0.055f * (1f - smoothstep(0.15f, 0.9f, x))
    return DropletFrame(
        appear = smoothstep(0f, 0.08f, x),
        // Swelling a little past full and back, but never out past the cover's own box with its ripples.
        scale = minOf(0.62f + 0.38f * grow, 1f / (1f + wobble)),
        morph = smoothstep(0.3f, 0.85f, x),
        wobble = wobble,
        phase = x * 2f * PI.toFloat() * 1.6f,
        fill = 0.12f + 0.88f * smoothstep(0.12f, 0.55f, x),
        bend = 0.24f * (1f - smoothstep(0.7f, 1f, x)),
        chroma = 1f - smoothstep(0.72f, 1f, x),
        rim = 1f - smoothstep(0.78f, 1f, x),
        shadow = smoothstep(0.82f, 1f, x),
    )
}

/** A swell that runs a little past full and back, like a drop settling. */
private val BACK_OUT = CubicBezierEasing(0.34f, 1.4f, 0.64f, 1f)

/**
 * [appear]: how much of the drop is there at all. [scale]: its size, as a share of the cover's.
 * [morph]: 0 round, 1 the cover's rounded square. [wobble]: how far its outline ripples, as a
 * share of its radius, at [phase]. [fill]: 0 empty glass, 1 the cover. [bend]: how deep the rim's
 * lens is, as a share of its radius. [chroma]: the rim's colour fringe. [rim]: its lit edge and
 * highlights. [shadow]: how much of the cover's own shadow is back.
 */
internal data class DropletFrame(
    val appear: Float, val scale: Float, val morph: Float, val wobble: Float, val phase: Float,
    val fill: Float, val bend: Float, val chroma: Float, val rim: Float, val shadow: Float,
)

/**
 * On the player's cover, outside its own layer: the drop of glass [d] forming over it, or
 * nothing at all without one. The cover's corner is [corner]. With the shader the drop is a
 * RuntimeShader over the cover's layer; without it (before Android 13, glass gone lite, tests)
 * the cover grows out of a circle, fading in, with a lit rim.
 */
fun Modifier.liquidDroplet(d: LiquidDroplet?, corner: Dp): Modifier {
    if (d == null) return this
    return this
        .graphicsLayer {
            val t = d.t.value
            if (t >= 1f) return@graphicsLayer
            val fr = dropletFrame(t)
            val cornerPx = corner.toPx()
            if (d.rich && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                alpha = fr.appear
                renderEffect = DropletShader.effect(d, size.width, size.height, fr, cornerPx)
            } else {
                scaleX = fr.scale
                scaleY = fr.scale
                alpha = fr.appear * (0.3f + 0.7f * fr.fill)
                shape = RoundedCornerShape(plainCorner(size, cornerPx, fr.morph))
                clip = true
            }
        }
        .then(
            if (d.rich && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) Modifier
            else Modifier.drawWithContent {
                drawContent()
                val t = d.t.value
                if (t >= 1f) return@drawWithContent
                val fr = dropletFrame(t)
                if (fr.rim <= 0.01f) return@drawWithContent
                val r = plainCorner(size, corner.toPx(), fr.morph)
                val w = 2.dp.toPx() / fr.scale
                drawRoundRect(
                    androidx.compose.ui.graphics.Brush.linearGradient(
                        0f to Color.White.copy(alpha = 0.85f * fr.rim),
                        0.5f to Color.White.copy(alpha = 0.2f * fr.rim),
                        1f to Color.White.copy(alpha = 0.6f * fr.rim),
                    ),
                    topLeft = Offset(w / 2f, w / 2f),
                    size = Size(size.width - w, size.height - w),
                    cornerRadius = CornerRadius(maxOf(r - w / 2f, 0f)),
                    style = Stroke(w),
                )
            },
        )
}

/** The plain drop's corner: half the cover (a circle) squaring off to its [cornerPx]. */
private fun plainCorner(size: Size, cornerPx: Float, morph: Float): Float {
    val round = minOf(size.width, size.height) / 2f
    return round + (minOf(cornerPx, round) - round) * morph
}
