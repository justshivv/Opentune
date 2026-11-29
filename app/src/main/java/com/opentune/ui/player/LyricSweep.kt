package com.opentune.ui.player

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.text.TextLayoutResult
import com.opentune.data.lyrics.LyricLine

/*
 * The sung part of a line, lit with a soft edge that travels through the words.
 *
 * A line's rows are laid end to end into one strip ("ink" position, in px): the
 * first row from its leading edge to its trailing edge, then the next row, and so
 * on. Where the singing has got is one point on that strip, the front, which moves
 * through each word in the word's own time. Everything behind the front by more
 * than half the feather is lit, everything ahead by more than half is not, and the
 * feather between them is a smoothstep. A wrapped line is swept row by row, and the
 * feather carries over a wrap as it does over a space.
 *
 * The front's path is built once per layout ([SweepTimeline]); per frame it is one
 * binary search and a few multiplications, and drawing reuses one brush per row.
 */

/** Where each row of a line sits, and where each word's ink starts and ends along the rows laid end to end. */
internal class SweepLayout(
    /** Each row's leading edge on the strip, its length, and its box (visual left/right, top/bottom). */
    val rowStart: FloatArray,
    val rowLength: FloatArray,
    val rowLeft: FloatArray,
    val rowRight: FloatArray,
    val rowTop: FloatArray,
    val rowBottom: FloatArray,
    /** Each word's ink on the strip: where its first letter starts and its last ends (trailing space left out). */
    val wordFrom: FloatArray,
    val wordTo: FloatArray,
    val rtl: Boolean,
) {
    val rows get() = rowStart.size
    val total get() = if (rows == 0) 0f else rowStart[rows - 1] + rowLength[rows - 1]

    /** The x of the point [ink] along the strip on [row]: the feather's midpoint there when [ink] is the front. */
    fun xOn(row: Int, ink: Float): Float {
        val along = ink - rowStart[row]
        return if (rtl) rowRight[row] - along else rowLeft[row] + along
    }

    /**
     * How unlit the point at [x] on [row] is (0 lit, 1 not), with the front at [front] and
     * a feather [feather] wide: what [SweepPainter] draws there, worked out for one point.
     */
    fun unlitAt(row: Int, x: Float, front: Float, feather: Float): Float {
        val ink = rowStart[row] + if (rtl) rowRight[row] - x else x - rowLeft[row]
        return featherUnlit((ink - (front - feather / 2)) / feather)
    }

    /** The row [ink] falls on (the last row past the end, the first before the start). */
    fun rowOf(ink: Float): Int {
        for (r in 0 until rows) if (ink < rowStart[r] + rowLength[r]) return r
        return (rows - 1).coerceAtLeast(0)
    }

    companion object {
        /**
         * Builds the strip from each word's pieces, one per row it covers: `pieces[w]` holds
         * triples of (row, left, right). [rowTop]/[rowBottom] are each row's box from the layout.
         * A row no word covers (none should) takes [fallbackLeft]/[fallbackRight].
         */
        fun of(
            pieces: List<List<Triple<Int, Float, Float>>>,
            rowTop: FloatArray,
            rowBottom: FloatArray,
            fallbackLeft: FloatArray,
            fallbackRight: FloatArray,
            rtl: Boolean,
        ): SweepLayout {
            val n = rowTop.size
            val left = FloatArray(n) { Float.POSITIVE_INFINITY }
            val right = FloatArray(n) { Float.NEGATIVE_INFINITY }
            pieces.forEach { word -> word.forEach { (r, l, rr) -> if (r in 0 until n) { left[r] = minOf(left[r], l); right[r] = maxOf(right[r], rr) } } }
            for (r in 0 until n) if (left[r] > right[r]) { left[r] = fallbackLeft[r]; right[r] = maxOf(fallbackLeft[r], fallbackRight[r]) }
            val start = FloatArray(n)
            val length = FloatArray(n) { right[it] - left[it] }
            for (r in 1 until n) start[r] = start[r - 1] + length[r - 1]
            fun ink(r: Int, x: Float) = start[r] + if (rtl) right[r] - x else x - left[r]
            val from = FloatArray(pieces.size)
            val to = FloatArray(pieces.size)
            var last = 0f
            pieces.forEachIndexed { i, word ->
                if (word.isEmpty()) { from[i] = last; to[i] = last; return@forEachIndexed }
                val (r0, l0, rr0) = word.first()
                val (r1, l1, rr1) = word.last()
                from[i] = ink(r0, if (rtl) rr0 else l0)
                to[i] = maxOf(from[i], ink(r1, if (rtl) l1 else rr1))
                last = to[i]
            }
            return SweepLayout(start, length, left, right, rowTop, rowBottom, from, to, rtl)
        }

        /**
         * The strip for [line] as [layout] lays out [text] (the line's words joined). Lines
         * without words get rows only, from the layout's own line edges.
         */
        fun of(layout: TextLayoutResult, line: LyricLine, text: String, rtl: Boolean): SweepLayout {
            val rows = layout.lineCount
            val top = FloatArray(rows) { layout.getLineTop(it) }
            val bottom = FloatArray(rows) { layout.getLineBottom(it) }
            val fallbackLeft = FloatArray(rows) { layout.getLineLeft(it) }
            val fallbackRight = FloatArray(rows) { layout.getLineRight(it) }
            // Past the last row shown (an ellipsized preview), there's nothing to light.
            val shown = if (rows > 0) layout.getLineEnd(rows - 1, visibleEnd = true) else 0
            var start = 0
            val pieces = line.words.map { w ->
                val end = (start + w.text.length).coerceAtMost(text.length)
                var visibleEnd = end
                while (visibleEnd > start && text[visibleEnd - 1].isWhitespace()) visibleEnd--
                visibleEnd = minOf(visibleEnd, shown)
                val out = if (visibleEnd <= start) emptyList() else {
                    (layout.getLineForOffset(start)..layout.getLineForOffset(visibleEnd - 1)).mapNotNull { row ->
                        val from = maxOf(start, layout.getLineStart(row))
                        val to = minOf(visibleEnd, layout.getLineEnd(row, visibleEnd = true))
                        if (to <= from) null else layout.getPathForRange(from, to).getBounds().let { Triple(row, it.left, it.right) }
                    }
                }
                start = end
                out
            }
            return of(pieces, top, bottom, fallbackLeft, fallbackRight, rtl)
        }
    }
}

/**
 * The front's path through time: a polyline of (ms, ink) points, read through a
 * moving average [windowMs] wide centred on the moment asked for. The average turns
 * each corner of the polyline (a word starting, a pause ending) into a short ease, so
 * the edge never changes speed in one frame, and on a straight stretch it changes
 * nothing. Worked out exactly from the polyline's running integral.
 */
internal class SweepTimeline(times: DoubleArray, fronts: FloatArray, private val windowMs: Double) {
    private val t = times
    private val f = fronts
    /** The integral of the front from the first point to each point. */
    private val area = DoubleArray(t.size).also { a ->
        for (k in 1 until t.size) a[k] = a[k - 1] + (t[k] - t[k - 1]) * (f[k] + f[k - 1]) / 2.0
    }

    /** From here the front can start to move… */
    val startMs: Double get() = if (t.isEmpty()) 0.0 else t[0] - windowMs / 2
    /** …and from here it has stopped. */
    val endMs: Double get() = if (t.isEmpty()) 0.0 else t[t.size - 1] + windowMs / 2

    /** The polyline itself at [ms], before easing. */
    fun rawAt(ms: Double): Float {
        if (t.isEmpty()) return 0f
        if (ms <= t[0]) return f[0]
        val last = t.size - 1
        if (ms >= t[last]) return f[last]
        val k = segment(ms)
        val span = t[k + 1] - t[k]
        return (f[k] + (f[k + 1] - f[k]) * ((ms - t[k]) / span)).toFloat()
    }

    /** The front at [ms], eased. */
    fun frontAt(ms: Double): Float {
        if (t.isEmpty()) return 0f
        if (windowMs <= 0.0) return rawAt(ms)
        val h = windowMs / 2
        return ((integral(ms + h) - integral(ms - h)) / windowMs).toFloat()
    }

    private fun integral(ms: Double): Double {
        val last = t.size - 1
        if (ms <= t[0]) return (ms - t[0]) * f[0]
        if (ms >= t[last]) return area[last] + (ms - t[last]) * f[last]
        val k = segment(ms)
        return area[k] + (ms - t[k]) * (f[k] + rawAt(ms)) / 2.0
    }

    /** The k with t[k] <= ms < t[k + 1], for t[0] < ms < t[last]. */
    private fun segment(ms: Double): Int {
        var lo = 0
        var hi = t.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (t[mid] <= ms) lo = mid else hi = mid
        }
        return lo
    }

    companion object {
        /**
         * The front through a word-timed line. Each word is swept from its first letter at its
         * start to its last at its end (a word's end is held to the next word's start, since
         * sources time a word's sound and its tail can overlap the next). With no real pause
         * between two words, the space after a word is crossed in that word's time; through a
         * pause, the front eases out of the word, rests in the space, and crosses into the next
         * word just before it's sung. It glides in from before the first letter, and out past
         * the last so the line ends fully lit.
         */
        fun words(line: LyricLine, layout: SweepLayout, featherPx: Float): SweepTimeline {
            val words = line.words
            val n = minOf(words.size, layout.wordFrom.size)
            if (n == 0) return SweepTimeline(DoubleArray(0), FloatArray(0), 0.0)
            val times = ArrayList<Double>(n * 4 + 2)
            val fronts = ArrayList<Float>(n * 4 + 2)
            fun add(ms: Double, ink: Float) {
                // Strictly later and never back: the polyline must be a function of time that only goes forward.
                val at = if (times.isEmpty()) ms else maxOf(ms, times.last() + 0.5)
                times += at
                fronts += if (fronts.isEmpty()) ink else maxOf(ink, fronts.last())
            }
            val half = featherPx / 2
            add(words[0].startMs - LEAD_IN_MS, layout.wordFrom[0] - half)
            for (i in 0 until n) {
                val w = words[i]
                val next = if (i + 1 < n) words[i + 1] else null
                val cap = next?.startMs ?: line.endMs.takeIf { it > w.startMs } ?: w.endMs
                val end = maxOf(minOf(w.endMs, cap), w.startMs + 1).toDouble()
                add(w.startMs.toDouble(), layout.wordFrom[i])
                if (next == null) {
                    add(end, layout.wordTo[i])
                    add(end + TAIL_MS, layout.wordTo[i] + half + 1f)
                    break
                }
                val pause = next.startMs - end
                if (pause <= MERGE_MS) continue // the space goes with this word
                add(end, layout.wordTo[i])
                val rest = layout.wordTo[i] + (layout.wordFrom[i + 1] - layout.wordTo[i]) / 2
                val ease = minOf(pause / 2, CROSS_MS)
                add(end + ease, rest)
                if (pause - ease > ease) add(next.startMs - ease, rest)
            }
            return SweepTimeline(times.toDoubleArray(), fronts.toFloatArray(), SMOOTH_MS)
        }

        /**
         * For a line timed only as a whole: no word times to follow, so rather than guess
         * them, a soft wash crosses the line once as it starts ([fromMs]) over [durationMs],
         * eased in and out, and it's lit.
         */
        fun wash(fromMs: Long, layout: SweepLayout, featherPx: Float, durationMs: Long = WASH_MS): SweepTimeline {
            val half = featherPx / 2
            // The easing window is half the wash, and the straight run is set inside it so the
            // edge starts moving exactly at fromMs and stops exactly durationMs later.
            val window = durationMs * 0.5
            return SweepTimeline(
                doubleArrayOf(fromMs + window / 2, fromMs + durationMs - window / 2),
                floatArrayOf(-half, layout.total + half + 1f),
                window,
            )
        }

        /** The front glides in from wholly unlit this long before the first word… */
        const val LEAD_IN_MS = 220.0
        /** …and out to wholly lit over this long after the last. */
        const val TAIL_MS = 260.0
        /** Words this close are sung as one run: the space between is crossed with the first. */
        const val MERGE_MS = 90L
        /** Through a pause, the front takes up to this long to ease out of a word and back into the next. */
        const val CROSS_MS = 140.0
        /** How wide the moving average is that eases the front's corners. */
        const val SMOOTH_MS = 150.0
        /** How long a line-timed line's wash takes to cross it. */
        const val WASH_MS = 720L
    }
}

/** How much of the feather at [x] along it (0 at its lit end, 1 at its unlit end) is still unlit. */
internal fun featherUnlit(x: Float): Float {
    val t = x.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * Draws the unlit part of a swept line as a cut-out over the words ([BlendMode.DstOut]
 * in the text's own buffer): [strength] of the alpha is taken out ahead of the front,
 * none behind it, a smoothstep in between. One brush per row, made once, moved into
 * place by translating the canvas, so no frame allocates.
 */
internal class SweepPainter(private val layout: SweepLayout, val featherPx: Float, private val padX: Float, private val padY: Float) {
    private val brushes: Array<Brush> = Array(layout.rows) { featherBrush(featherPx, layout.rtl) }

    fun draw(scope: DrawScope, front: Float, strength: Float) = with(scope) {
        if (strength <= 0.001f) return
        val half = featherPx / 2
        val last = layout.rows - 1
        for (r in 0..last) {
            val along = front - layout.rowStart[r]
            if (along - half >= layout.rowLength[r]) continue // all lit
            val left = layout.rowLeft[r] - padX
            val top = layout.rowTop[r] - if (r == 0) padY else 0f
            val width = layout.rowRight[r] - layout.rowLeft[r] + padX * 2
            val height = layout.rowBottom[r] - layout.rowTop[r] + (if (r == 0) padY else 0f) + (if (r == last) padY else 0f)
            if (along + half <= 0f) {
                drawRect(Color.Black, Offset(left, top), Size(width, height), alpha = strength, blendMode = BlendMode.DstOut)
                continue
            }
            val x = layout.xOn(r, front)
            translate(left = x) {
                drawRect(brushes[r], Offset(left - x, top), Size(width, height), alpha = strength, blendMode = BlendMode.DstOut)
            }
        }
    }
}

/** A smoothstep from clear (lit) to black (unlit) across [feather] px centred on x = 0, mirrored for right to left. */
private fun featherBrush(feather: Float, rtl: Boolean): Brush {
    val stops = FEATHER_STOPS.map { p -> p to Color.Black.copy(alpha = featherUnlit(if (rtl) 1f - p else p)) }.toTypedArray()
    return Brush.horizontalGradient(*stops, startX = -feather / 2, endX = feather / 2)
}

private val FEATHER_STOPS = floatArrayOf(0f, 0.12f, 0.25f, 0.375f, 0.5f, 0.625f, 0.75f, 0.88f, 1f)

/** The feather's width for words: about one and a quarter of the text's em. */
internal const val WORD_FEATHER_EM = 1.25f
