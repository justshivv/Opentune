package com.opentune.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import com.opentune.data.Season
import com.opentune.data.settings.OpeningSeason
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** The season outside, worked out off the main thread as the app starts (MainActivity); null until then. */
internal object SeasonNow {
    var auto by mutableStateOf<Season?>(null)

    /** The country it was worked out for, and that it has been. */
    @Volatile var country: String? = null
    @Volatile var known = false

    /** Today's season, in an app left open since the last one too; null until the country has been looked up. */
    fun today(): Season? = if (known) com.opentune.data.Seasons.at(java.time.LocalDate.now().monthValue, country) else null

    /** The season the opening shows with [choice]; null for the mark alone, or while it isn't known yet. */
    fun opening(choice: OpeningSeason): Season? = when (choice) {
        OpeningSeason.LOGO -> null
        OpeningSeason.AUTO -> auto
        else -> choice.season
    }

    /** Whether the tab pages get snow with [choice]: in winter, or with winter chosen for the opening. */
    fun snows(choice: OpeningSeason): Boolean = (choice.season ?: auto) == Season.WINTER

    /** Whether the account button sweats with [choice]: in every season but winter, once it's known. */
    fun sweats(choice: OpeningSeason): Boolean = (choice.season ?: auto).let { it != null && it != Season.WINTER }
}

/**
 * What goes on round the mark while the app opens: snow, the sun coming up, maple leaves,
 * flowers opening or rain. Everything is placed once, up front, and where it is at [draw]'s
 * time is worked out from the time alone, so a late frame only lands further along and a frame
 * makes no garbage. Sizes are in dp and turned to pixels as they're drawn.
 */
internal class SeasonScene(val season: Season) {
    private class Bit(val x: Float, val y: Float, val depth: Float, val phase: Float, val spin: Float, val kind: Int)

    private val bits: List<Bit> = Random(SEED).let { r ->
        val count = when (season) {
            Season.WINTER -> 60
            Season.SPRING -> 14
            Season.SUMMER -> 16
            Season.RAINY -> 70
            Season.AUTUMN -> 22
        }
        // Spread evenly down the screen with the rest left to chance, so no part of it starts empty.
        List(count) { i -> Bit(r.nextFloat(), (i + r.nextFloat()) / count, 0.4f + 0.6f * r.nextFloat(), r.nextFloat() * TAU, r.nextFloat() * 2f - 1f, i) }.sortedBy { it.depth }
    }
    private val path = Path()
    private val leaf by lazy { mapleLeaf() }
    private val crystal by lazy { crystal() }
    private val drop by lazy { raindrop() }
    private val crystalStroke = Stroke(width = 1.1f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    private val sunGlow by lazy {
        Brush.radialGradient(listOf(Color(0xCCFFC861), Color(0x55FF9E3D), Color(0x00FF8A2B)), center = Offset.Zero, radius = 190f)
    }
    private val sunFace by lazy { Brush.radialGradient(listOf(Color(0xFFFFF3C4), Color(0xFFFFD257), Color(0xFFFFB02E)), center = Offset.Zero, radius = 46f) }
    private var skyFor = Size.Unspecified
    private var sky: Brush? = null

    /** Draws the scene [t] seconds in, at [strength] 0 to 1, moved past the eye by [dive] 0 to 1. */
    fun DrawScope.draw(t: Float, strength: Float, dive: Float) {
        val on = strength * smoothstep(0f, 0.35f, t)
        if (on <= 0.004f) return
        if (skyFor != size) {
            skyFor = size
            sky = Brush.verticalGradient(
                when (season) {
                    Season.WINTER -> listOf(Color(0xFF050A14), Color(0xFF12284A))
                    Season.SPRING -> listOf(Color(0xFF060A08), Color(0xFF17381F))
                    Season.SUMMER -> listOf(Color(0xFF3A1D08), Color(0xFF120803))
                    Season.RAINY -> listOf(Color(0xFF0A1119), Color(0xFF17293A))
                    Season.AUTUMN -> listOf(Color(0xFF0C0705), Color(0xFF3A1B0C))
                },
            )
        }
        sky?.let { drawRect(it, alpha = on) }
        // The camera flies on through it with the mark.
        val near = 1f + 1.4f * dive * dive
        withTransform({ scale(near, near, center) }) {
            when (season) {
                Season.WINTER -> snow(t, on)
                Season.SPRING -> flowers(t, on)
                Season.SUMMER -> sun(t, on)
                Season.RAINY -> rain(t, on)
                Season.AUTUMN -> leaves(t, on)
            }
        }
    }

    private fun DrawScope.snow(t: Float, on: Float) {
        bits.forEach { b ->
            val sway = sin(t * (0.7f + 0.5f * b.depth) + b.phase) * 16f * b.depth * density
            val x = b.x * size.width + sway
            val y = fall(b.y, (34f + 62f * b.depth) * density * t, 14f * density)
            if (b.kind % 4 == 0) {
                val s = (0.45f + 0.55f * b.depth) * density
                withTransform({ translate(x, y); rotate((b.phase + b.spin * t * 0.7f) * DEGREES, Offset.Zero); scale(s, s, Offset.Zero) }) {
                    drawPath(crystal, SNOW, alpha = on * (0.35f + 0.6f * b.depth), style = crystalStroke)
                }
            } else {
                drawCircle(SNOW, (0.9f + 2f * b.depth * b.depth) * density, Offset(x, y), alpha = on * (0.3f + 0.6f * b.depth))
            }
        }
        // It settles along the bottom as it falls.
        val rise = smoothstep(0f, 1.8f, t)
        drift(rise * 58f * density, 0.6f, 0xFFB9CFEA, on)
        drift(rise * 40f * density, 2.9f, 0xFFF4F9FF, on)
    }

    private fun DrawScope.drift(height: Float, phase: Float, colour: Long, on: Float) {
        val w = size.width
        val h = size.height
        path.rewind()
        path.moveTo(0f, h)
        val steps = 24
        for (i in 0..steps) {
            val f = i / steps.toFloat()
            path.lineTo(f * w, h - height * (0.72f + 0.28f * sin(f * 5.2f + phase)))
        }
        path.lineTo(w, h)
        path.close()
        drawPath(path, Color(colour), alpha = on)
    }

    private fun DrawScope.sun(t: Float, on: Float) {
        val up = 1f - (1f - (t / 1.15f).coerceIn(0f, 1f)).let { it * it * it }
        // From behind the mark to the open sky over it.
        val y = size.height * (0.5f - 0.29f * up)
        val s = density * (0.7f + 0.3f * up)
        withTransform({ translate(center.x, y); scale(s, s, Offset.Zero) }) {
            drawCircle(sunGlow, 190f, Offset.Zero, alpha = on)
            for (i in 0 until RAYS) {
                val long = i % 2 == 0
                val breathe = 1f + 0.08f * sin(t * 3f + i)
                withTransform({ rotate(i * 360f / RAYS + t * 16f, Offset.Zero) }) {
                    drawLine(
                        Color(0xFFFFC94D), Offset(0f, -57f), Offset(0f, -(if (long) 80f else 69f) * breathe),
                        strokeWidth = if (long) 6f else 5f, cap = StrokeCap.Round, alpha = on * smoothstep(0.35f, 0.9f, t),
                    )
                }
            }
            drawCircle(sunFace, 46f, Offset.Zero, alpha = on)
        }
        // Warm specks drifting up through the light.
        bits.forEach { b ->
            val x = b.x * size.width + sin(t + b.phase) * 10f * density
            val py = size.height * (1f - ((b.y + t * 0.05f * b.depth) % 1f))
            drawCircle(Color(0xFFFFD98A), (1f + 1.6f * b.depth) * density, Offset(x, py), alpha = on * 0.55f * b.depth)
        }
    }

    private fun DrawScope.leaves(t: Float, on: Float) {
        bits.forEach { b ->
            val s = (0.3f + 0.42f * b.depth) * density
            val x = b.x * size.width + sin(t * 1.5f + b.phase) * 30f * b.depth * density
            val y = fall(b.y, (70f + 90f * b.depth) * density * t, 40f * density)
            // Turning over as it comes down: seen edge on, then its other side.
            val turn = cos(t * (1.6f + 0.9f * b.spin) + b.phase)
            val flat = if (turn < 0f) minOf(turn, -0.18f) else maxOf(turn, 0.18f)
            withTransform({
                translate(x, y)
                rotate((b.phase + sin(t * 1.5f + b.phase) * 0.5f + b.spin * t * 0.8f) * DEGREES, Offset.Zero)
                scale(s * flat, s, Offset.Zero)
            }) {
                drawPath(leaf, LEAVES[b.kind % LEAVES.size], alpha = on * (0.55f + 0.45f * b.depth))
            }
        }
    }

    private fun DrawScope.flowers(t: Float, on: Float) {
        val dp = density
        FLOWERS.forEachIndexed { i, f ->
            val grow = 1f - (1f - ((t - f.wait) / 0.7f).coerceIn(0f, 1f)).let { it * it * it }
            if (grow <= 0f) return@forEachIndexed
            val open = opening((t - f.wait - 0.32f) / 0.75f)
            val bend = sin(t * 1.4f + i) * 4f * dp
            val foot = Offset(f.x * size.width, size.height + 4f * dp)
            val head = Offset(foot.x + f.lean * dp * grow + bend * grow, size.height - f.height * size.height * grow)
            path.rewind()
            path.moveTo(foot.x, foot.y)
            path.quadraticTo(foot.x - f.lean * 0.3f * dp, (foot.y + head.y) / 2f, head.x, head.y)
            drawPath(path, Color(0xFF4E9A55), alpha = on, style = STEM.at(dp))
            // A leaf halfway up, once the stem is there.
            val leafy = smoothstep(0.55f, 1f, grow)
            if (leafy > 0f) {
                withTransform({
                    translate((foot.x + head.x) / 2f - f.lean * 0.12f * dp, (foot.y + head.y) / 2f)
                    rotate(if (i % 2 == 0) -38f else 218f, Offset.Zero)
                    scale(leafy * dp, leafy * dp, Offset.Zero)
                }) { drawOval(Color(0xFF5DB065), Offset(0f, -4.5f), Size(24f, 9f), alpha = on) }
            }
            if (open > 0f) blossom(head, f.size * dp, open, f.petals, Color(f.colour), i * 23f + t * 5f, on)
        }
        // Loose petals on the air.
        bits.forEach { b ->
            val x = b.x * size.width + sin(t * 1.2f + b.phase) * 22f * dp
            val y = fall(b.y, (26f + 34f * b.depth) * dp * t, 12f * dp)
            withTransform({ translate(x, y); rotate((b.phase + t * b.spin) * DEGREES, Offset.Zero); scale(dp, dp * (0.35f + 0.65f * kotlin.math.abs(cos(t * 1.3f + b.phase))), Offset.Zero) }) {
                drawOval(Color(0xFFFFC2D6), Offset(-5f * b.depth, -3f * b.depth), Size(10f * b.depth, 6f * b.depth), alpha = on * 0.75f)
            }
        }
    }

    /** A flower opening: its petals swing out from a bud as they lengthen. */
    private fun DrawScope.blossom(at: Offset, radius: Float, open: Float, petals: Int, colour: Color, turned: Float, on: Float) {
        withTransform({ translate(at.x, at.y); scale(radius / 20f, radius / 20f, Offset.Zero); rotate(turned - 50f * (1f - open), Offset.Zero) }) {
            for (p in 0 until petals) {
                withTransform({ rotate(p * 360f / petals, Offset.Zero) }) {
                    val length = 20f * open
                    val wide = 13f * (0.35f + 0.65f * open) * (6f / petals)
                    drawOval(colour, Offset(-wide / 2f, -length), Size(wide, length), alpha = on)
                    drawLine(Color.White, Offset(0f, -length * 0.35f), Offset(0f, -length * 0.72f), strokeWidth = 1.2f, cap = StrokeCap.Round, alpha = on * 0.35f)
                }
            }
            drawCircle(Color(0xFFFFC83D), 4.8f * open, Offset.Zero, alpha = on)
            drawCircle(Color(0xFFE59A1F), 2.2f * open, Offset.Zero, alpha = on)
        }
    }

    private fun DrawScope.rain(t: Float, on: Float) {
        bits.forEach { b ->
            val y = fall(b.y, (430f + 380f * b.depth) * density * t, 40f * density)
            val x = b.x * size.width
            if (b.kind % 5 == 0) {
                val s = (0.6f + 0.7f * b.depth) * density
                withTransform({ translate(x, y); scale(s, s, Offset.Zero) }) { drawPath(drop, Color(0xFF9FD4FF), alpha = on * (0.55f + 0.4f * b.depth)) }
            } else {
                val long = (12f + 22f * b.depth) * density
                drawLine(
                    Color(0xFFA9CBEA), Offset(x, y), Offset(x, y - long), strokeWidth = (0.8f + 1f * b.depth) * density,
                    cap = StrokeCap.Round, alpha = on * (0.15f + 0.4f * b.depth),
                )
            }
        }
        // Rings where it lands.
        for (i in 0 until RINGS) {
            val p = (t * 1.5f + i * 0.37f) % 1f
            val cx = size.width * ((i * 0.381f + 0.09f) % 1f)
            val cy = size.height * (0.89f + 0.095f * ((i * i * 0.29f + 0.4f) % 1f))
            val rx = (6f + 26f * p) * density
            drawOval(
                Color(0xFFBFE0FF), Offset(cx - rx, cy - rx * 0.28f), Size(rx * 2f, rx * 0.56f),
                alpha = on * 0.6f * (1f - p), style = RING.at(density),
            )
        }
    }

    /** [from] (0 to 1 down the screen) after falling [by] pixels, round again from the top past the bottom. */
    private fun DrawScope.fall(from: Float, by: Float, margin: Float): Float {
        val span = size.height + margin * 2f
        return (from * span + by) % span - margin
    }

    private class Flower(val x: Float, val height: Float, val size: Float, val petals: Int, val colour: Long, val wait: Float, val lean: Float)

    /** A stroke of a set width in dp, kept rather than made for each frame. */
    private class DpStroke(private val width: Float) {
        private var density = 0f
        private var stroke = Stroke()
        fun at(d: Float): Stroke {
            if (d != density) { density = d; stroke = Stroke(width * d, cap = StrokeCap.Round) }
            return stroke
        }
    }

    private companion object {
        const val SEED = 20261231
        const val TAU = (2 * PI).toFloat()
        const val DEGREES = (180 / PI).toFloat()
        const val RAYS = 14
        const val RINGS = 11
        val SNOW = Color(0xFFF2F8FF)
        val LEAVES = listOf(Color(0xFFE2572B), Color(0xFFF08A24), Color(0xFFC8352B), Color(0xFFF2B53A), Color(0xFFB5491F))
        val STEM = DpStroke(3f)
        val RING = DpStroke(1.4f)
        val FLOWERS = listOf(
            Flower(0.07f, 0.13f, 24f, 6, 0xFFFFFFFF, 0.10f, 8f),
            Flower(0.19f, 0.22f, 31f, 6, 0xFFFF7FA8, 0.00f, -10f),
            Flower(0.31f, 0.11f, 22f, 5, 0xFFB79BFF, 0.22f, 10f),
            Flower(0.42f, 0.18f, 27f, 6, 0xFFFFB45C, 0.12f, -6f),
            Flower(0.55f, 0.12f, 23f, 6, 0xFFFF9CC2, 0.26f, 8f),
            Flower(0.66f, 0.21f, 30f, 6, 0xFFFFFFFF, 0.05f, 10f),
            Flower(0.78f, 0.13f, 24f, 5, 0xFFFF6F6F, 0.20f, -8f),
            Flower(0.89f, 0.19f, 28f, 6, 0xFFC7A6FF, 0.08f, 6f),
            Flower(0.98f, 0.10f, 21f, 6, 0xFFFFD166, 0.24f, -10f),
        )

        fun smoothstep(from: Float, to: Float, x: Float): Float {
            val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        /** 0 to 1 with a small overshoot, as a flower springs open. */
        fun opening(u: Float): Float {
            val v = u.coerceIn(0f, 1f) - 1f
            return 1f + 2.2f * v * v * v + 1.2f * v * v
        }

        /** A maple leaf about 90 across, its stalk down, round the origin. */
        fun mapleLeaf() = Path().apply {
            val side = listOf(
                8.5f to -34f, 18f to -38.5f, 13f to -13f, 25f to -26f, 28.5f to -18.5f, 42f to -21f,
                37.5f to -7f, 45f to -3f, 24f to 14.5f, 26.5f to 22f, 2.6f to 19f, 1.6f to 44f,
            )
            moveTo(0f, -50f)
            side.forEach { (x, y) -> lineTo(x, y) }
            side.asReversed().forEach { (x, y) -> lineTo(-x, y) }
            close()
        }

        /** A six-armed snowflake 9 in radius. */
        fun crystal() = Path().apply {
            for (arm in 0 until 6) {
                val a = arm * TAU / 6f
                fun at(r: Float, off: Float) = Offset(r * cos(a) - off * sin(a), r * sin(a) + off * cos(a))
                moveTo(0f, 0f)
                at(9f, 0f).let { lineTo(it.x, it.y) }
                at(7.6f, 2.6f).let { moveTo(it.x, it.y) }
                at(5.2f, 0f).let { lineTo(it.x, it.y) }
                at(7.6f, -2.6f).let { lineTo(it.x, it.y) }
            }
        }

        /** A drop falling point up, about 8 wide and 14 tall. */
        fun raindrop() = Path().apply {
            moveTo(0f, -9f)
            cubicTo(1.2f, -4.5f, 4.2f, -2f, 4.2f, 1.4f)
            cubicTo(4.2f, 3.9f, 2.3f, 5.6f, 0f, 5.6f)
            cubicTo(-2.3f, 5.6f, -4.2f, 3.9f, -4.2f, 1.4f)
            cubicTo(-4.2f, -2f, -1.2f, -4.5f, 0f, -9f)
            close()
        }
    }
}
