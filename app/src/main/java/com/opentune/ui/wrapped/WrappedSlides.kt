package com.opentune.ui.wrapped

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opentune.data.history.Wrapped
import com.opentune.i18n.Tr
import com.opentune.ui.components.Artwork
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Outfit
import com.opentune.ui.theme.Text
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

// ---- Type and motion ---------------------------------------------------------

internal val Ease = CubicBezierEasing(0.2f, 0f, 0f, 1f)
internal val Overshoot = CubicBezierEasing(0.34f, 1.45f, 0.64f, 1f)
internal val Soft = Color.White.copy(alpha = 0.72f)

/** The story's type: the app's own sans, white, set tight. */
internal fun type(size: TextUnit, weight: FontWeight = FontWeight.Bold, color: Color = Color.White) = TextStyle(
    color = color,
    fontFamily = Outfit,
    fontWeight = weight,
    fontSize = size,
    lineHeight = size * 1.12f,
    letterSpacing = (-0.012f * size.value).sp,
)

private val heading = type(26.sp, FontWeight.SemiBold)
private val body = type(16.sp, FontWeight.Normal).copy(lineHeight = 22.sp)

/** Milliseconds since the page came in, running on to [endMs]; at [endMs] at once with less motion. */
@Composable
internal fun timeline(endMs: Int, still: Boolean): Float {
    val a = remember { Animatable(if (still) endMs.toFloat() else 0f) }
    LaunchedEffect(Unit) { if (!still) a.animateTo(endMs.toFloat(), tween(endMs, easing = LinearEasing)) }
    return a.value
}

/** How far a step that starts at [startMs] and takes [lengthMs] has got at [t], eased. */
internal fun step(t: Float, startMs: Int, lengthMs: Int, easing: Easing = Ease): Float =
    easing.transform(((t - startMs) / lengthMs).coerceIn(0f, 1f))

/** A slow loop from 0 to 1 every [ms], for drifting and turning; still at [rest] with less motion. */
@Composable
internal fun loop(ms: Int, still: Boolean, rest: Float = 0.1f, mode: RepeatMode = RepeatMode.Restart): Float {
    if (still) return rest
    val v by rememberInfiniteTransition(label = "loop").animateFloat(0f, 1f, infiniteRepeatable(tween(ms, easing = LinearEasing), mode), label = "t")
    return v
}

/** Fades up from a little below as [v] goes 0 to 1. */
internal fun Modifier.rise(v: Float) = graphicsLayer {
    alpha = v.coerceIn(0f, 1f)
    translationY = (1f - v) * 22.dp.toPx()
}

@Composable
private fun Heading(text: String, t: Float, modifier: Modifier = Modifier) {
    Text(text, style = heading, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = modifier.rise(step(t, 0, 600)))
}

/** [line] with [bold] (its first time in it) set heavier, the rest soft. */
@Composable
private fun Line(line: String, bold: String, modifier: Modifier = Modifier) {
    val text = remember(line, bold) {
        buildAnnotatedString {
            val at = line.indexOf(bold).takeIf { bold.isNotEmpty() } ?: -1
            if (at < 0) append(line) else {
                append(line.substring(0, at))
                withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = Color.White)) { append(bold) }
                append(line.substring(at + bold.length))
            }
        }
    }
    Text(text, style = body.copy(fontSize = 17.sp, color = Soft), modifier = modifier)
}

/** A cover asked for at a size that stays sharp when shown big. */
internal fun hiRes(url: String?): String? = url?.replace(Regex("""=w\d+-h\d+"""), "=w544-h544")

private fun plays(n: Int) = if (n == 1) Tr.t("1 play") else Tr.f("{0} plays", n)
private fun minutes(n: Long) = if (n == 1L) Tr.t("1 minute") else Tr.f("{0} minutes", "%,d".format(n))

private fun hourName(h: Int): String = when {
    h == 0 -> "12 am"
    h < 12 -> Tr.f("{0} am", h)
    h == 12 -> "12 pm"
    else -> Tr.f("{0} pm", h - 12)
}

/** Small bright specks flung out from [center] and falling away as [p] goes 0 to 1. */
internal fun DrawScope.burst(center: Offset, radius: Float, p: Float, colors: List<Color>, seed: Int) {
    if (p <= 0f || p >= 1f) return
    val random = Random(seed)
    val out = 1f - (1f - p) * (1f - p) * (1f - p)
    repeat(40) { i ->
        val angle = random.nextFloat() * 2f * PI.toFloat()
        val reach = radius * (0.35f + random.nextFloat() * 0.85f)
        val r = (1.2f + random.nextFloat() * 2.4f) * density
        val at = Offset(center.x + cos(angle) * reach * out, center.y + sin(angle) * reach * out + radius * 0.35f * p * p)
        drawCircle(colors[i % colors.size].copy(alpha = (1f - p) * (0.6f + 0.4f * random.nextFloat())), r, at)
    }
}

// ---- 1. The year, over a wall of covers --------------------------------------

@Composable
internal fun BoxScope.IntroSlide(s: Wrapped.Summary, period: WrappedPeriod, year: Int, look: Palette, still: Boolean, onPeriod: (WrappedPeriod) -> Unit) {
    val t = timeline(2_600, still)
    if (s.covers.isNotEmpty()) {
        val screen = LocalConfiguration.current.screenWidthDp.dp
        CoverWall(
            s.covers, still,
            Modifier.align(Alignment.Center).offset(y = (-12).dp).requiredSize(screen + 40.dp, screen * 1.8f)
                .graphicsLayer {
                    val v = step(t, 0, 1_400)
                    alpha = v
                    val k = 1.12f - 0.12f * v
                    scaleX = k
                    scaleY = k
                },
        )
    }
    Heading(
        when (period) {
            WrappedPeriod.YEAR -> Tr.f("Your {0} in NepTune", year)
            WrappedPeriod.MONTH -> "Your last 30 days in NepTune"
            WrappedPeriod.ALL -> "All your time in NepTune"
        },
        t, Modifier.align(Alignment.TopStart),
    )
    val big = when (period) {
        WrappedPeriod.YEAR -> "$year"
        WrappedPeriod.MONTH -> Tr.t("30 days")
        WrappedPeriod.ALL -> Tr.t("All time")
    }
    val land = step(t, 500, 900, Overshoot)
    Box(Modifier.align(Alignment.Center).offset(y = (-12).dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(260.dp)) {
            burst(center, size.minDimension * 0.62f, ((t - 900f) / 1_400f), listOf(look.accent, Color.White, look.glow), 3)
        }
        Text(
            big,
            style = type(if (big.length <= 4) 112.sp else 76.sp, FontWeight.ExtraBold)
                .copy(shadow = Shadow(Color.Black.copy(alpha = 0.55f), Offset(0f, 6f), 28f), textAlign = TextAlign.Center),
            maxLines = 1,
            modifier = Modifier.graphicsLayer {
                alpha = step(t, 500, 500)
                val k = 0.82f + 0.18f * land
                scaleX = k
                scaleY = k
            },
        )
    }
    Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().rise(step(t, 1_300, 700))) {
        Text(
            when {
                s.isEmpty -> "Nothing played here yet. Play some music and come back for your story."
                period == WrappedPeriod.YEAR -> "Here's how your year sounded."
                period == WrappedPeriod.MONTH -> "Here's how your month sounded."
                else -> "Here's how it all sounded."
            },
            style = body.copy(color = Soft),
            modifier = Modifier.padding(end = 56.dp),
        )
        Spacer(Modifier.height(14.dp))
        // The chips take their own taps (and the gaps between them), so the story doesn't turn.
        Row(Modifier.pointerInput(Unit) { detectTapGestures { } }, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            WrappedPeriod.entries.forEach { p ->
                val on = p == period
                Text(
                    p.label,
                    style = type(13.sp, FontWeight.Medium, if (on) look.bottom else Color.White),
                    maxLines = 1,
                    modifier = Modifier
                        .clip(CircleShape)
                        .then(if (on) Modifier.background(Color.White) else Modifier.border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape))
                        .clickable { onPeriod(p) }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                )
            }
        }
    }
}

/** How fast each row of the cover wall runs along its rail, in dp a second. */
internal const val WALL_SPEED_DP = 22f

/**
 * Where the tile at [col] of a row sits along its rail, in px from the band's left edge, after
 * the rail has run [travel] px [way] (+1 right, -1 left). The row is [count] tiles of [pitch]
 * each, laid end to end round a loop, so a tile leaving one end comes back in at the other:
 * the result is always in [-pitch, pitch * (count - 1)).
 */
internal fun railX(col: Int, count: Int, pitch: Float, stagger: Float, travel: Float, way: Float): Float {
    val span = pitch * count
    val x = col * pitch + stagger + travel * way + pitch
    return ((x % span) + span) % span - pitch
}

/**
 * The covers played most, laid out as a wall turned a little off square. Each row runs
 * steadily along its own rail, the rows taking turns going right and left, and a cover leaving
 * one end comes round again at the other. The rail's distance is kept outside composition and
 * read only where the tiles are drawn, in whole fractions of a pixel: rounded to whole pixels at
 * this slow pace the rows stepped a pixel at a time, which on a tilted wall read as shaking.
 */
@Composable
internal fun CoverWall(covers: List<String>, still: Boolean, modifier: Modifier, tile: androidx.compose.ui.unit.Dp = 84.dp) {
    val gap = tile * 0.12f
    val pitch = tile + gap
    // A band of rows, not a full page: its slanted edges show it's turned.
    val rows = 4
    // Two more tiles than the band is wide, so one can wrap round out of sight at each end.
    val perRow = 11
    val travel = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    if (!still) LaunchedEffect(Unit) {
        var last = androidx.compose.runtime.withFrameNanos { it }
        while (true) {
            androidx.compose.runtime.withFrameNanos { now ->
                travel.floatValue += (now - last) / 1_000_000_000f * WALL_SPEED_DP
                last = now
            }
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(Modifier.requiredSize(pitch * (perRow - 2), pitch * rows).graphicsLayer { rotationZ = -13f }) {
            for (row in 0 until rows) {
                val way = if (row % 2 == 0) 1f else -1f
                for (col in 0 until perRow) {
                    val url = covers[(col * 2 + row * 3) % covers.size]
                    ArtTile(
                        hiRes(url), "",
                        Modifier
                            .offset { IntOffset(0, (pitch * row).roundToPx()) }
                            .graphicsLayer {
                                translationX = railX(col, perRow, pitch.toPx(), pitch.toPx() * 0.45f * row, travel.floatValue.dp.toPx(), way)
                            }
                            .size(tile)
                            .shadow(10.dp, RoundedCornerShape(8.dp)),
                        RoundedCornerShape(8.dp),
                    )
                }
            }
        }
        // A soft shade in the middle, so the year reads over any covers.
        Canvas(Modifier.fillMaxSize()) {
            drawRect(Brush.radialGradient(listOf(Color.Black.copy(alpha = 0.45f), Color.Transparent), center, size.minDimension * 0.55f))
        }
    }
}

// ---- 2. Minutes ----------------------------------------------------------------

@Composable
internal fun BoxScope.MinutesSlide(s: Wrapped.Summary, period: WrappedPeriod, look: Palette, still: Boolean) {
    val t = timeline(3_200, still)
    val spin = loop(24_000, still)
    Heading(
        when (period) {
            WrappedPeriod.YEAR -> "Your time with music this year"
            WrappedPeriod.MONTH -> "Your time with music, last 30 days"
            WrappedPeriod.ALL -> "Your time with music, all told"
        },
        t, Modifier.align(Alignment.TopStart),
    )
    // Thin rings turning round the number, each its own way and pace.
    Canvas(Modifier.fillMaxSize()) {
        val c = Offset(size.width * 0.6f, size.height * 0.42f)
        val w = 1.5.dp.toPx()
        val draw = step(t, 200, 1_600)
        listOf(
            Triple(0.40f, 1f, 260f), Triple(0.30f, -1.6f, 300f), Triple(0.47f, 0.7f, 130f), Triple(0.47f, 0.7f, 70f),
        ).forEachIndexed { i, (f, speed, sweep) ->
            val r = size.width * f
            val start = spin * 360f * speed + i * 90f + (if (i == 3) 190f else 0f)
            drawArc(look.accent.copy(alpha = 0.55f), start, sweep * draw, false, Offset(c.x - r, c.y - r), Size(r * 2, r * 2), style = Stroke(w, cap = StrokeCap.Round))
        }
    }
    val count = (s.minutes * step(t, 300, 2_200)).toLong()
    Column(Modifier.align(Alignment.CenterStart).offset(y = (-50).dp)) {
        Text("%,d".format(count), style = type(if (s.minutes >= 100_000) 76.sp else 96.sp, FontWeight.ExtraBold), maxLines = 1, modifier = Modifier.rise(step(t, 200, 600)))
        Text("minutes", style = type(32.sp, FontWeight.SemiBold, look.accent), modifier = Modifier.offset(y = (-6).dp).rise(step(t, 400, 600)))
    }
    val hours = s.minutes / 60
    val v = step(t, 2_300, 700)
    Column(Modifier.align(Alignment.BottomStart).fillMaxWidth()) {
        // The months, when there's more than one to compare.
        if (period != WrappedPeriod.MONTH && s.months.count { it.second > 0 } >= 2) {
            MonthBars(s.months, look, step(t, 1_600, 900), Modifier.fillMaxWidth().rise(step(t, 1_500, 700)))
            Spacer(Modifier.height(18.dp))
        }
        when {
            hours >= 48 -> Line(Tr.f("That's {0} hours, about {1} days.", "%,d".format(hours), hours / 24), "%,d".format(hours), Modifier.rise(v))
            hours >= 2 -> Line(Tr.f("That's about {0} hours.", hours), "$hours", Modifier.rise(v))
            else -> Line(Tr.t("A good start."), "", Modifier.rise(v))
        }
    }
}

/** Minutes in each of the last twelve months as rounded bars, the busiest white, growing in as [grow] goes 0 to 1. */
@Composable
private fun MonthBars(months: List<Pair<String, Long>>, look: Palette, grow: Float, modifier: Modifier) {
    val top = (months.maxOfOrNull { it.second } ?: 0L).coerceAtLeast(1L)
    val peak = months.indexOfFirst { it.second == top }
    Column(modifier) {
        Text("Month by month", style = type(14.sp, FontWeight.SemiBold, Soft))
        Spacer(Modifier.height(10.dp))
        Canvas(Modifier.fillMaxWidth().height(64.dp)) {
            val gap = 6.dp.toPx()
            val bw = (size.width - gap * (months.size - 1)) / months.size
            val r = minOf(bw / 2f, 4.dp.toPx())
            months.forEachIndexed { i, (_, m) ->
                val f = m.toFloat() / top
                val h = maxOf(size.height * f * grow, r * 2)
                val color = when {
                    i == peak -> Color.White
                    m > 0 -> look.accent.copy(alpha = 0.35f + 0.45f * f)
                    else -> Color.White.copy(alpha = 0.12f)
                }
                drawRoundRect(color, Offset(i * (bw + gap), size.height - h), Size(bw, h), androidx.compose.ui.geometry.CornerRadius(r))
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            months.forEach { (name, _) ->
                Text(name.take(1), Modifier.weight(1f), style = type(11.sp, FontWeight.Medium, Color.White.copy(alpha = 0.55f)).copy(textAlign = TextAlign.Center), maxLines = 1)
            }
        }
    }
}

// ---- 3. The biggest day ------------------------------------------------------

@Composable
internal fun BoxScope.DaySlide(s: Wrapped.Summary, period: WrappedPeriod, now: Long, look: Palette, still: Boolean) {
    val t = timeline(3_000, still)
    val day = s.busiestDayMs ?: return
    val pulse = loop(1_800, still, 0.35f)
    val grid = remember(s, period, now) { Wrapped.yearGrid(s.days, gridStart(period, s.sinceMs, now, day)) }
    val max = remember(s) { (s.days.values.maxOrNull() ?: 1L).coerceAtLeast(1L) }
    Column(Modifier.align(Alignment.TopStart).fillMaxWidth()) {
        Heading("The day you played the most", t)
        Text(
            SimpleDateFormat("d MMMM", Locale.getDefault()).format(Date(day)),
            style = type(46.sp, FontWeight.Bold, look.accent), maxLines = 1,
            modifier = Modifier.rise(step(t, 250, 650)),
        )
        Spacer(Modifier.height(22.dp))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val labelW = 16.dp
            val stepW = (maxWidth - labelW) / 31
            val rowH = stepW * 1.9f
            val sweep = step(t, 500, 1_400, LinearEasing)
            val lit = step(t, 1_700, 600)
            Row {
                Column(Modifier.width(labelW)) {
                    grid.forEachIndexed { r, m ->
                        Box(Modifier.height(rowH), contentAlignment = Alignment.CenterStart) {
                            Text(m.name.take(1), style = type(10.sp, FontWeight.Medium, Color.White.copy(alpha = 0.5f * (sweep * 12 - r).coerceIn(0f, 1f))))
                        }
                    }
                }
                Canvas(Modifier.width(stepW * 31).height(rowH * 12)) {
                    val cell = stepW.toPx() * 0.74f
                    val corner = androidx.compose.ui.geometry.CornerRadius(cell * 0.22f)
                    var mark: Offset? = null
                    grid.forEachIndexed { r, m ->
                        val shown = (sweep * 12 - r).coerceIn(0f, 1f)
                        if (shown <= 0f) return@forEachIndexed
                        val y = rowH.toPx() * r + (rowH.toPx() - cell) / 2
                        m.minutes.forEachIndexed { d, mins ->
                            val x = stepW.toPx() * d + (stepW.toPx() - cell) / 2
                            val start = m.startMs + d * DAY_MS
                            val isDay = kotlin.math.abs(start - day) < DAY_MS / 2
                            val color = when {
                                isDay -> androidx.compose.ui.graphics.lerp(look.accent, Color.White, lit)
                                mins > 0 -> look.accent.copy(alpha = 0.22f + 0.7f * sqrt(mins.toFloat() / max))
                                start > now -> Color.White.copy(alpha = 0.04f)
                                else -> Color.White.copy(alpha = 0.10f)
                            }
                            drawRoundRect(color.copy(alpha = color.alpha * shown), Offset(x, y), Size(cell, cell), corner)
                            if (isDay) mark = Offset(x + cell / 2, y + cell / 2)
                        }
                    }
                    mark?.let { c ->
                        if (lit > 0f) {
                            val p = pulse
                            drawCircle(Color.White.copy(alpha = 0.6f * (1f - p) * lit), cell * (0.9f + 2.6f * p), c, style = Stroke(1.5.dp.toPx()))
                            drawCircle(Color.White.copy(alpha = 0.35f * lit), cell * 1.6f, c, style = Stroke(1.dp.toPx()))
                        }
                    }
                }
            }
        }
    }
    Line(Tr.f("{0} of music that day", minutes(s.busiestDayMinutes)), "%,d".format(s.busiestDayMinutes), Modifier.align(Alignment.BottomStart).rise(step(t, 1_900, 700)))
}

private const val DAY_MS = 24L * 60 * 60 * 1000

/** The first month of the day grid: January for the year, else the twelve months up to now (or up to the biggest day, if that's older). */
private fun gridStart(period: WrappedPeriod, since: Long, now: Long, day: Long): Long {
    if (period == WrappedPeriod.YEAR) return since
    val c = Calendar.getInstance().apply { timeInMillis = now; add(Calendar.MONTH, -11); set(Calendar.DAY_OF_MONTH, 1) }
    if (day >= c.timeInMillis) return c.timeInMillis
    return Calendar.getInstance().apply { timeInMillis = day; add(Calendar.MONTH, -11) }.timeInMillis
}

// ---- 4. The hour -------------------------------------------------------------

@Composable
internal fun BoxScope.ClockSlide(s: Wrapped.Summary, look: Palette, still: Boolean) {
    val t = timeline(3_000, still)
    val max = (s.hours.maxOrNull() ?: 0L).coerceAtLeast(1L).toFloat()
    Column(Modifier.fillMaxSize()) {
    Heading("You listened most around", t)
    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
    Box(Modifier.size(minOf(maxWidth * 0.82f, maxHeight * 0.92f)), contentAlignment = Alignment.Center) {
        val sweep = step(t, 250, 1_400, LinearEasing)
        val lit = step(t, 1_600, 500)
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            val inner = r * 0.5f
            val ticks = 48
            for (k in 0 until ticks) {
                val shown = (sweep * ticks - k).coerceIn(0f, 1f)
                if (shown <= 0f) continue
                val h = k / 2
                val v = if (k % 2 == 0) s.hours[h] / max else (s.hours[h] + s.hours[(h + 1) % 24]) / 2f / max
                // Midnight at the top, round like a clock.
                val angle = k / ticks.toFloat() * 2f * PI.toFloat() - PI.toFloat() / 2f
                val len = (r - inner) * (0.16f + 0.84f * v) * (0.6f + 0.4f * shown)
                val start = Offset(center.x + inner * cos(angle), center.y + inner * sin(angle))
                val end = Offset(center.x + (inner + len) * cos(angle), center.y + (inner + len) * sin(angle))
                val peak = k == s.clockHour * 2
                val color = if (peak) androidx.compose.ui.graphics.lerp(Color.White.copy(alpha = 0.9f), look.accent, lit) else Color.White.copy(alpha = (0.3f + 0.5f * v) * shown)
                drawLine(color, start, end, strokeWidth = (if (peak) 3.5f + 2f * lit else 2.5f).dp.toPx(), cap = StrokeCap.Round)
            }
        }
        Text(hourName(s.clockHour), style = type(30.sp, FontWeight.SemiBold), modifier = Modifier.rise(lit))
    }
    }
    Column(Modifier.padding(top = 12.dp).rise(step(t, 1_800, 700))) {
        Text(s.clock.title, style = type(44.sp, FontWeight.Bold, look.accent))
        Spacer(Modifier.height(4.dp))
        Text(s.clock.line, style = body.copy(color = Soft))
    }
    }
}

// ---- 5. Genres ---------------------------------------------------------------

@Composable
internal fun BoxScope.GenresSlide(s: Wrapped.Summary, look: Palette, still: Boolean) {
    val t = timeline(3_200, still)
    Heading("The genres you played most", t, Modifier.align(Alignment.TopStart))
    Column(Modifier.align(Alignment.CenterStart).offset(y = (-24).dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        s.genres.take(5).forEachIndexed { i, (genre, _) ->
            val v = step(t, 350 + i * 320, 700)
            Row(
                verticalAlignment = Alignment.Bottom,
                modifier = Modifier.graphicsLayer {
                    alpha = v
                    translationX = -(1f - v) * size.width * 0.6f
                },
            ) {
                Text("${i + 1}", style = type(18.sp, FontWeight.SemiBold, if (i == 0) look.accent else Soft), modifier = Modifier.width(24.dp).padding(bottom = if (i == 0) 10.dp else 7.dp))
                // A long name is set smaller rather than cut short.
                val base = if (i == 0) 54f else 42f
                val fit = base * (12f / genre.length.coerceAtLeast(12))
                Text(genre, style = type(fit.coerceAtLeast(26f).sp, FontWeight.Bold, if (i == 0) look.accent else Color.White), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

// ---- 6. The top artist, revealed ---------------------------------------------

@Composable
internal fun BoxScope.TopArtistSlide(s: Wrapped.Summary, look: Palette, still: Boolean) {
    val top = s.topArtists.firstOrNull() ?: return
    // A name or two from further down goes by before the first is shown.
    val teasers = s.topArtists.drop(1).take(2).mapIndexed { i, e -> i + 2 to e }.reversed()
    val reveal = 500 + teasers.size * 850
    val t = timeline(reveal + 2_400, still)
    val orbit = loop(16_000, still)
    Column(Modifier.fillMaxSize()) {
        Heading("The artist you played most", t)
        // The photo takes the room between the heading and the name, as large as it fits.
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val side = minOf(maxWidth * 0.8f, maxHeight * 0.9f)
            teasers.forEachIndexed { i, (rank, e) ->
                val at = 500 + i * 850
                val a = step(t, at, 250) * (1f - step(t, at + 600, 250))
                if (a > 0f) {
                    Text(
                        "#$rank  ${e.title}",
                        style = type(24.sp, FontWeight.SemiBold, Color.White.copy(alpha = 0.8f)), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.graphicsLayer { alpha = a; translationX = (1f - a) * 12.dp.toPx() * if (t > at + 600) -1 else 1 },
                    )
                }
            }
            val photo = step(t, reveal, 800, Overshoot)
            val ring = step(t, reveal + 150, 1_100)
            Box(Modifier.size(side), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    val w = 1.5.dp.toPx()
                    val r = size.minDimension / 2f - w
                    if (ring > 0f) {
                        drawArc(Color.White.copy(alpha = 0.5f), orbit * 360f - 90f, 300f * ring, false, Offset(center.x - r, center.y - r), Size(r * 2, r * 2), style = Stroke(w, cap = StrokeCap.Round))
                        val r2 = r * 0.93f
                        drawArc(look.accent.copy(alpha = 0.6f), -orbit * 540f + 40f, 120f * ring, false, Offset(center.x - r2, center.y - r2), Size(r2 * 2, r2 * 2), style = Stroke(w, cap = StrokeCap.Round))
                    }
                }
                ArtTile(
                    hiRes(top.thumbnailUrl), top.title,
                    Modifier.fillMaxSize(0.84f).graphicsLayer {
                        alpha = step(t, reveal, 300)
                        val k = 0.6f + 0.4f * photo
                        scaleX = k
                        scaleY = k
                    },
                    CircleShape,
                )
                Canvas(Modifier.fillMaxSize()) {
                    burst(Offset(center.x, size.height * 0.82f), size.minDimension * 0.6f, (t - reveal - 250f) / 1_500f, listOf(look.accent, Color.White, look.glow), 11)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(top.title, style = type(42.sp, FontWeight.Bold), maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.rise(step(t, reveal + 500, 700)))
        Spacer(Modifier.height(4.dp))
        Text(
            "${minutes(top.minutes)} · ${plays(top.plays)}",
            style = body.copy(color = Soft),
            modifier = Modifier.rise(step(t, reveal + 800, 700)),
        )
    }
}

// ---- 7. The top artists ------------------------------------------------------

@Composable
internal fun BoxScope.TopArtistsSlide(s: Wrapped.Summary, look: Palette, still: Boolean) {
    val t = timeline(2_400, still)
    Heading("Your top artists", t, Modifier.align(Alignment.TopStart))
    RankList(s.topArtists.take(5).map { Rank(it.title, plays(it.plays), it.thumbnailUrl) }, 1, round = true, look, t, Modifier.align(Alignment.TopStart).padding(top = 64.dp))
}

private class Rank(val title: String, val line: String?, val image: String?)

/** A ranked list, the first bigger and its number in the accent, each row coming in after the one above. */
@Composable
private fun RankList(items: List<Rank>, firstRank: Int, round: Boolean, look: Palette, t: Float, modifier: Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        items.forEachIndexed { i, item ->
            val lead = i == 0
            val v = step(t, 250 + i * 170, 650)
            Row(
                Modifier.fillMaxWidth().graphicsLayer {
                    alpha = v
                    translationX = (1f - v) * 28.dp.toPx()
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "${firstRank + i}",
                    style = type(if (lead) 34.sp else 24.sp, FontWeight.SemiBold, if (lead) look.accent else Color.White),
                    modifier = Modifier.width(40.dp),
                )
                ArtTile(
                    hiRes(item.image), item.title,
                    Modifier.size(if (lead) 80.dp else 58.dp).shadow(if (round) 0.dp else 8.dp, if (round) CircleShape else RoundedCornerShape(6.dp)),
                    if (round) CircleShape else RoundedCornerShape(6.dp),
                )
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(item.title, style = type(if (lead) 23.sp else 18.sp, if (lead) FontWeight.Bold else FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!item.line.isNullOrBlank()) {
                        Text(item.line, style = type(13.sp, FontWeight.Normal, Soft), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

// ---- 8. The song, revealed ---------------------------------------------------

@Composable
internal fun BoxScope.TopSongSlide(s: Wrapped.Summary, look: Palette, still: Boolean) {
    val song = s.topSongs.firstOrNull() ?: return
    val flipAt = 2_300
    val t = timeline(flipAt + 2_200, still)
    val wobble = loop(1_100, still || t >= flipAt, 0f)
    val orbit = loop(20_000, still)
    val flip = step(t, flipAt, 750)
    val after = step(t, flipAt + 400, 1_000)
    Column(Modifier.fillMaxSize()) {
        Heading("The song you played most", t)
        // The card, then the cover, as large as the room between the heading and the title allows.
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val side = minOf(maxWidth, maxHeight * 0.96f)
            Box(Modifier.size(side), contentAlignment = Alignment.Center) {
                // A glow and two thin rings once the cover's shown.
                Canvas(Modifier.fillMaxSize()) {
                    if (after <= 0f) return@Canvas
                    drawCircle(Brush.radialGradient(listOf(look.accent.copy(alpha = 0.32f * after), Color.Transparent), center, size.minDimension * 0.55f), size.minDimension * 0.55f, center)
                    val w = 1.5.dp.toPx()
                    listOf(0.47f to 1f, 0.5f to -0.7f).forEachIndexed { i, (f, speed) ->
                        val r = size.minDimension * f * (0.92f + 0.08f * after)
                        drawArc(look.accent.copy(alpha = 0.5f * after), orbit * 360f * speed + i * 160f, if (i == 0) 250f else 150f, false, Offset(center.x - r, center.y - r), Size(r * 2, r * 2), style = Stroke(w, cap = StrokeCap.Round))
                    }
                }
                val angle = 180f * flip
                Box(
                    Modifier.fillMaxSize(0.82f).graphicsLayer {
                        rotationY = angle
                        cameraDistance = 14f * density
                        rotationZ = if (t < flipAt) sin(wobble * 2f * PI.toFloat()) * 5f else 0f
                        val k = if (t < flipAt) 1f + 0.03f * sin(wobble * 4f * PI.toFloat()) else 1f
                        scaleX = k
                        scaleY = k
                        alpha = step(t, 150, 450)
                    },
                ) {
                    if (angle < 90f) {
                        Box(
                            Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp)).background(Color.White.copy(alpha = 0.14f)).border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center,
                        ) { Text("?", style = type(84.sp, FontWeight.Bold, Color.White.copy(alpha = 0.85f))) }
                    } else {
                        ArtTile(
                            hiRes(song.thumbnailUrl), song.title,
                            Modifier.fillMaxSize().graphicsLayer { rotationY = 180f }.shadow(24.dp, RoundedCornerShape(10.dp)),
                            RoundedCornerShape(10.dp),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(song.title, style = type(36.sp, FontWeight.Bold), maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.rise(step(t, flipAt + 500, 700)))
        Spacer(Modifier.height(4.dp))
        Text(song.subtitle, style = type(17.sp, FontWeight.Medium, look.accent), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.rise(step(t, flipAt + 700, 700)))
        Spacer(Modifier.height(4.dp))
        Text(
            if (song.plays == 1) Tr.t("Played once") else Tr.f("Played {0} times", song.plays),
            style = type(15.sp, FontWeight.Medium, Soft),
            modifier = Modifier.rise(step(t, flipAt + 900, 700)),
        )
    }
}

// ---- 9. The rest of the top songs, and 10. the albums ------------------------

@Composable
internal fun BoxScope.MoreSongsSlide(s: Wrapped.Summary, look: Palette, still: Boolean) {
    val t = timeline(2_400, still)
    Heading("More songs you kept playing", t, Modifier.align(Alignment.TopStart))
    RankList(s.topSongs.drop(1).take(4).map { Rank(it.title, it.subtitle, it.thumbnailUrl) }, 2, round = false, look, t, Modifier.align(Alignment.TopStart).padding(top = 64.dp))
}

@Composable
internal fun BoxScope.AlbumsSlide(s: Wrapped.Summary, look: Palette, still: Boolean) {
    val t = timeline(2_400, still)
    Heading("Your top albums", t, Modifier.align(Alignment.TopStart))
    RankList(s.topAlbums.take(5).map { Rank(it.title, it.subtitle, it.thumbnailUrl) }, 1, round = false, look, t, Modifier.align(Alignment.TopStart).padding(top = 64.dp))
}

// ---- The end: everything on one card -----------------------------------------

@Composable
internal fun BoxScope.SummarySlide(title: String, s: Wrapped.Summary, look: Palette, still: Boolean, onPlay: () -> Unit, onShuffle: () -> Unit, onShare: () -> Unit, onAgain: () -> Unit) {
    val t = timeline(1_600, still)
    Column(Modifier.align(Alignment.Center).offset(y = (-20).dp).fillMaxWidth()) {
        Column(
            Modifier
                .fillMaxWidth()
                .rise(step(t, 100, 700))
                .clip(RoundedCornerShape(24.dp))
                .background(Color.Black.copy(alpha = 0.28f))
                .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(24.dp))
                .padding(22.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ArtTile(hiRes(s.topArtists.firstOrNull()?.thumbnailUrl ?: s.covers.firstOrNull()), s.topArtists.firstOrNull()?.title ?: title, Modifier.size(64.dp), CircleShape)
                Spacer(Modifier.width(14.dp))
                Text(Tr.f("Your {0} Wrapped", title), style = type(28.sp), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(22.dp))
            Row(Modifier.fillMaxWidth()) {
                SummaryList("Top artists", s.topArtists.map { it.title }, look, Modifier.weight(1f))
                Spacer(Modifier.width(14.dp))
                SummaryList("Top songs", s.topSongs.map { it.title }, look, Modifier.weight(1f))
            }
            Spacer(Modifier.height(20.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = 0.14f)))
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text("Minutes", style = type(13.sp, FontWeight.Medium, Soft))
                    Text("%,d".format(s.minutes), style = type(32.sp, FontWeight.Bold, look.accent), maxLines = 1)
                }
                Column(Modifier.weight(1f)) {
                    Text("Listener", style = type(13.sp, FontWeight.Medium, Soft))
                    Text(s.clock.title, style = type(24.sp, FontWeight.Bold), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
        Spacer(Modifier.height(22.dp))
        // Buttons take their own taps (and the gaps between them), so the story doesn't turn.
        Row(Modifier.rise(step(t, 500, 700)).pointerInput(Unit) { detectTapGestures { } }, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Pill("Play", ImageVector.vectorResource(AppIcons.PlayArrow), filled = true, look, onPlay)
            Pill("Shuffle", ImageVector.vectorResource(AppIcons.Shuffle), filled = false, look, onShuffle)
            Pill("Share", ImageVector.vectorResource(AppIcons.Share), filled = false, look, onShare)
        }
        Spacer(Modifier.height(10.dp))
        Text(
            "Watch again",
            style = type(15.sp, FontWeight.Medium, Soft),
            modifier = Modifier.rise(step(t, 500, 700)).clip(CircleShape).clickable(onClick = onAgain).padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun SummaryList(label: String, names: List<String>, look: Palette, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(label, style = type(13.sp, FontWeight.Medium, Soft))
        names.take(5).forEachIndexed { i, name ->
            Row {
                Text("${i + 1}", style = type(15.sp, FontWeight.Bold, if (i == 0) look.accent else Soft), modifier = Modifier.widthIn(min = 18.dp))
                Text(name, style = type(15.sp, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun Pill(text: String, icon: ImageVector?, filled: Boolean, look: Palette, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val ink = if (filled) look.bottom else Color.White
    Row(
        modifier
            .clip(CircleShape)
            .then(if (filled) Modifier.background(Color.White) else Modifier.border(1.dp, Color.White.copy(alpha = 0.4f), CircleShape))
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, tint = ink, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(text, style = type(15.sp, FontWeight.SemiBold, ink))
    }
}
