package com.opentune.playback.mix

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The lines a transition writes to the app's own log (the one "Copy log" copies): what was read
 * of each song, what was planned and why, and how the mix actually started. One line each, so
 * one mix can be followed from a pasted log. Nothing leaves the phone.
 */
object MixLog {
    /** How far off the beat the next song came in, in its own ms (+ is behind), and after it was moved. */
    class Step(val beforeMs: Long, val afterMs: Long, val moved: Boolean)

    /** [ms] as m:ss.mmm, the way a song's time is shown. */
    fun time(ms: Long): String {
        val a = abs(ms)
        return String.format(Locale.ROOT, "%s%d:%02d.%03d", if (ms < 0) "-" else "", a / 60_000, (a / 1000) % 60, a % 1000)
    }

    private fun beat(b: Beat?, used: Boolean): String = when {
        b == null -> "no beat"
        else -> String.format(Locale.ROOT, "%.1f BPM (%s %.2f%s)", b.bpm, if (used) "sure" else "unsure", b.confidence,
            if (b.downbeatMs != null) ", bars of ${b.groupBeats}" else "")
    }

    /**
     * The plan for [outId] into [inId], made from [ending] and [opening] (null where they couldn't
     * be read):
     * `Automix A → B: out 120.0 BPM (sure 2.31, bars of 4), ends 3:12.150 (fades from 3:00.000) |
     * in 122.0 BPM (sure 2.05, bars of 4), sound from 0:02.470 | mix 3:07.994 → 3:12.150 (4.16 s,
     * 2 bars) | in from 0:02.600, on its bar | stretch -1.6% | bass swap at 52% | level +1.2 dB |
     * notes: …`.
     */
    fun plan(outId: String, inId: String, ending: Ending?, opening: Opening?, p: MixPlan): String = buildString {
        append("Automix ").append(outId).append(" → ").append(inId).append(": ")
        append("out ")
        if (ending == null) append("not read") else {
            append(beat(ending.beat, ending.beat?.sure == true)).append(", ends ").append(time(ending.endMs))
            if (ending.outroLengthMs > 0) append(" (falls away from ").append(time(ending.outroMs)).append(')')
            ending.vocalsEndMs?.let { append(", vocals to ").append(time(it)) }
        }
        append(" | in ")
        if (opening == null) append("not read") else {
            append(beat(opening.beat, opening.beat?.sure == true)).append(", sound from ").append(time(opening.startMs))
            if (opening.quietIntro) append(", quiet intro").append(opening.bodyAtMs?.let { " to ${time(it)}" } ?: "")
        }
        append(" | mix ").append(time(p.mixAtMs)).append(" → ").append(time(p.outEndMs))
        append(String.format(Locale.ROOT, " (%.2f s", p.blendMs / 1000.0))
        p.beatMs?.let { append(String.format(Locale.ROOT, ", %.1f bars", p.blendMs / (it * 4))) }
        append(')')
        append(" | in from ").append(time(p.inFromMs))
        append(when {
            p.beatMs == null -> ", not beat-matched"
            p.alignBeats >= 4 -> ", on its bar, bar on bar"
            p.alignBeats == 2 -> ", on its beat, pair on pair"
            else -> ", on its beat"
        })
        if (p.beatMs != null) append(String.format(Locale.ROOT, " | stretch %+.1f%%", (1.0 / p.outSpeed - 1) * 100))
        if (p.bassSwap) append(String.format(Locale.ROOT, " | bass swap at %d%%", (p.swapAt * 100).roundToInt()))
        if (p.levelDb != 0f) append(String.format(Locale.ROOT, " | level %+.1f dB", p.levelDb))
        if (p.notes.isNotEmpty()) append(" | notes: ").append(p.notes.joinToString("; "))
    }

    /**
     * How the mix started: `Automix A → B started at 3:08.010 (planned 3:07.994, due at
     * 3:07.998): next song ready, 41.3 s buffered; heard after 62 ms; 12 ms off the beat, left`.
     */
    fun start(outId: String, inId: String, p: MixPlan, dueAtMs: Long, heardAtMs: Long, bufferedS: Double, lagMs: Long,
              step: Step?, urgent: Boolean, skip: Boolean): String = buildString {
        append("Automix ").append(outId).append(" → ").append(inId).append(" started at ").append(time(heardAtMs))
        append(" (planned ").append(time(p.mixAtMs)).append(", due at ").append(time(dueAtMs)).append(')')
        when {
            skip -> append(", a skip")
            urgent -> append(", early: the song went silent")
        }
        append(String.format(Locale.ROOT, ": next song ready, %.1f s buffered; heard after %d ms", bufferedS, lagMs))
        if (step != null) {
            append("; ").append(abs(step.beforeMs)).append(" ms ").append(if (step.beforeMs >= 0) "behind" else "ahead of").append(" the beat")
            if (step.moved) append(", moved to ").append(abs(step.afterMs)).append(" ms") else append(", left")
        }
    }
}
