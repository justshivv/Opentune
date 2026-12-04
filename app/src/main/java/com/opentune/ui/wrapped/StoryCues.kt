package com.opentune.ui.wrapped

import androidx.compose.animation.core.Easing
import com.opentune.ui.components.Haptics.Cue

/**
 * When a story page buzzes, set against the same milliseconds its motion runs on: a moment
 * ([at]) plays once when the page's clock passes it, and a count ([count]) ticks as its
 * number climbs, then lands with a firmer click. [advance] is told where the clock is each
 * frame and says what to play, if anything; each moment plays once however often it's asked.
 *
 * Light feels (a soft tap, a tick) come no closer together than [MIN_GAP_MS] of the page's
 * clock, so a fast count is a quick run of taps rather than a buzz; a heavier one always
 * plays. Two moments falling in one frame play as the heavier of the two.
 */
internal class StoryCues {
    private class Moment(val at: Float, val cue: Cue) { var done = false }
    private class Count(val from: Float, val length: Float, val notches: Int, val easing: Easing, val land: Cue?) { var reached = 0 }

    private val moments = mutableListOf<Moment>()
    private val counts = mutableListOf<Count>()
    private var lastLight = Float.NEGATIVE_INFINITY

    /** [cue] once, when the clock reaches [ms]. */
    fun at(ms: Int, cue: Cue) { moments += Moment(ms.toFloat(), cue) }

    /** A tick for each of [n] things coming in [gapMs] apart from [fromMs]: rows, bars, names. */
    fun each(fromMs: Int, gapMs: Int, n: Int, cue: Cue = Cue.TICK) = repeat(n) { at(fromMs + it * gapMs, cue) }

    /**
     * A number counting up from [fromMs] over [lengthMs], eased by [easing] as it's drawn: a
     * tick each time it passes one of [notches] even steps toward its end (so they come fast
     * while it races and slow as it settles), and [land] when it gets there.
     */
    fun count(fromMs: Int, lengthMs: Int, notches: Int = 24, easing: Easing = Ease, land: Cue? = Cue.CLICK) {
        counts += Count(fromMs.toFloat(), lengthMs.toFloat(), notches.coerceAtLeast(1), easing, land)
    }

    /** What to play now the page's clock reads [t], or null; a [paused] page plays nothing and keeps what's due. */
    fun advance(t: Float, paused: Boolean = false): Cue? {
        if (paused) return null
        var best: Cue? = null
        fun offer(c: Cue) { if (best == null || c > best!!) best = c }
        var ticked = false
        for (m in moments) if (!m.done && t >= m.at) { m.done = true; offer(m.cue) }
        for (c in counts) {
            if (t < c.from) continue
            val p = c.easing.transform(((t - c.from) / c.length).coerceIn(0f, 1f))
            val n = if (p >= 1f) c.notches else (p * c.notches).toInt()
            if (n <= c.reached) continue
            c.reached = n
            if (n >= c.notches && c.land != null) offer(c.land) else ticked = true
        }
        if (ticked) offer(Cue.TICK)
        val cue = best ?: return null
        if (cue <= Cue.TICK) {
            if (t - lastLight < MIN_GAP_MS) return null
            lastLight = t
        }
        return cue
    }

    companion object {
        /** The least time between two light taps, in the page's own milliseconds. */
        const val MIN_GAP_MS = 50f
    }
}

/**
 * A page's own clock, in milliseconds since it came in: it runs with the frames and stands
 * still while the page is held, so the motion and the feels drawn from it pause together.
 */
internal class StoryClock(private val endMs: Float) {
    var t = 0f
        private set
    private var last = -1L

    /** Moves the clock on to the frame at [frameMs], unless [paused]; returns where it is. */
    fun frame(frameMs: Long, paused: Boolean): Float {
        if (last >= 0 && !paused) t = (t + (frameMs - last)).coerceAtMost(endMs)
        last = frameMs
        return t
    }

    val done get() = t >= endMs
}
