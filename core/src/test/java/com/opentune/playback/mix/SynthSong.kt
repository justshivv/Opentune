package com.opentune.playback.mix

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A made-up song, worked out sample by sample at any moment (so it can be played at any
 * speed without resampling): drums on a known beat, a bassline, a pad, and optionally a
 * voice, silence before and after, a quiet intro, a fade-out, applause after the last
 * note. Every beat and bar line is known exactly, for measuring a mix against.
 */
internal class SynthSong(
    val durationMs: Long,
    val bpm: Double,
    /** The first beat (the one of the first bar) once the drums are in. */
    val firstBeatMs: Double = 0.0,
    /** Silence until here. */
    val musicFromMs: Long = 0,
    /** The music stops here (a hard stop), or has faded out by here. */
    val musicToMs: Long = durationMs,
    /** The music fades out over this long, ending at [musicToMs]. */
    val fadeOutMs: Long = 0,
    /** A quiet intro (the pad and hats, no kick or bass) this long from [musicFromMs]. */
    val introMs: Long = 0,
    val introLevel: Double = 0.18,
    /** Applause (noise in claps) for this long after [musicToMs]. */
    val applauseMs: Long = 0,
    val level: Double = 1.0,
    val pattern: Pattern = Pattern.FOUR,
    /** The off-beat eighths this much of an eighth late. */
    val swing: Double = 0.0,
    /** The beat gets this much longer each beat, as a band drifts (0.0002 is 0.02 % a beat). */
    val drift: Double = 0.0,
    /** A voice (a tone in syllables, in the voice band) singing until here. */
    val vocalsUntilMs: Long? = null,
    val bassHz: Double = 55.0,
    val seed: Int = 1,
    /** Stretches of dead silence in the music (a stop on the beat, a breath, a bar of nothing): from, to. */
    val breaks: List<Pair<Long, Long>> = emptyList(),
    /** From here to the end the music is [quieterDb] quieter (a softer last chorus, a sparse outro). */
    val quieterFromMs: Long? = null,
    val quieterDb: Double = 0.0,
) {
    enum class Pattern { FOUR, BHANGRA, HALF_TIME }

    val periodMs: Double get() = 60_000.0 / bpm

    /** Where beat [k] falls (k from 0 at [firstBeatMs]). */
    fun beatAt(k: Int): Double = firstBeatMs + periodMs * k + 0.5 * drift * periodMs * k.toDouble() * k

    /** The beat at or before [ms], as a fractional count. */
    fun beatIndex(ms: Double): Double {
        if (drift == 0.0) return (ms - firstBeatMs) / periodMs
        // Solve firstBeat + p·k + d·p·k²/2 = ms.
        val a = 0.5 * drift * periodMs; val b = periodMs; val c = firstBeatMs - ms
        return (-b + sqrt(b * b - 4 * a * c)) / (2 * a)
    }

    /** The beats between [fromMs] and [toMs] while the drums play. */
    fun beats(fromMs: Double, toMs: Double): List<Double> = buildList {
        var k = floor(beatIndex(fromMs)).toInt().coerceAtLeast(0)
        while (true) {
            val t = beatAt(k++)
            if (t > toMs) break
            if (t >= fromMs && drumsAt(t)) add(t)
        }
    }

    /** Where the beats fall between [fromMs] and [toMs], played or not: the song's grid. */
    fun grid(fromMs: Double, toMs: Double, bars: Boolean = false): List<Double> = buildList {
        var k = floor(beatIndex(maxOf(fromMs, firstBeatMs))).toInt().coerceAtLeast(0)
        while (true) {
            val t = beatAt(k)
            if (t > toMs) break
            if (t >= fromMs && (!bars || k % 4 == 0)) add(t)
            k++
        }
    }

    /** The bar lines (every fourth beat from [firstBeatMs]) between [fromMs] and [toMs]. */
    fun downbeats(fromMs: Double, toMs: Double): List<Double> = beats(fromMs, toMs).filter { Math.round(beatIndex(it)) % 4 == 0L }

    private fun drumsAt(t: Double) = t >= musicFromMs + introMs && t < musicToMs

    /** How loud the music is at [t], 0..1: fades, the intro, silence. */
    private fun envelope(t: Double): Double = when {
        t < musicFromMs || t >= musicToMs -> 0.0
        breaks.any { (a, b) -> t >= a && t < b } -> 0.0
        fadeOutMs > 0 && t > musicToMs - fadeOutMs -> 10.0.pow(-2.0 * (t - (musicToMs - fadeOutMs)) / fadeOutMs)
        else -> 1.0
    } * (if (quieterFromMs != null && t >= quieterFromMs) 10.0.pow(quieterDb / 20.0) else 1.0)

    /** The sample at [t] ms. */
    fun at(t: Double): Float {
        var x = 0.0
        val env = envelope(t)
        if (env > 0) {
            val intro = t < musicFromMs + introMs
            val body = if (intro) introLevel else 1.0
            // The pad: a soft chord, always there.
            x += 0.05 * (sin(2 * PI * 220.0 * t / 1000) + sin(2 * PI * 277.2 * t / 1000) + sin(2 * PI * 329.6 * t / 1000)) * body
            if (!intro) {
                x += drums(t) + bass(t)
                if (vocalsUntilMs != null && t < vocalsUntilMs && (t % 200.0) < 150.0) x += 0.22 * sin(2 * PI * 1_200.0 * t / 1000)
            } else {
                x += hats(t) * body / 0.6
            }
            x *= env
        }
        if (applauseMs > 0 && t >= musicToMs && t < musicToMs + applauseMs) x += applause(t)
        return (x * level).toFloat()
    }

    fun pcm(fromMs: Long, toMs: Long, rate: Int): FloatArray {
        val n = ((toMs - fromMs) * rate / 1000).toInt()
        return FloatArray(n) { at(fromMs + it * 1000.0 / rate) }
    }

    private fun drums(t: Double): Double {
        val beat = floor(beatIndex(t)).toInt()
        // A hit rings on into the next beat or two.
        var x = 0.0
        for (b in beat - 1..beat) if (b >= 0 && drumsAt(beatAt(b))) x += hitsOf(b, t)
        return x + hats(t)
    }

    /** The drums struck in beat [beat], as heard at [t]. */
    private fun hitsOf(beat: Int, t: Double): Double {
        var x = 0.0
        val inBar = beat % 4
        fun since(frac: Double): Double = t - (beatAt(beat) + frac * (beatAt(beat + 1) - beatAt(beat)))
        when (pattern) {
            Pattern.FOUR -> {
                x += kick(since(0.0), if (inBar == 0) 1.0 else 0.7)
                if (inBar == 1 || inBar == 3) x += snare(since(0.0), 0.22)
            }
            Pattern.HALF_TIME -> {
                if (inBar == 0) x += kick(since(0.0), 1.0)
                if (inBar == 2) { x += snare(since(0.0), 0.3); x += kick(since(0.0), 0.5) }
            }
            Pattern.BHANGRA -> {
                // A dhol's low side on 1, the "and" of 2, 3 and the "and" of 4; its high side between.
                if (inBar == 0) x += kick(since(0.0), 1.0)
                if (inBar == 1) { x += kick(since(0.5), 0.6); x += snare(since(0.0), 0.12) }
                if (inBar == 2) x += kick(since(0.0), 0.8)
                if (inBar == 3) { x += kick(since(0.5), 0.6); x += snare(since(0.0), 0.12) }
                x += snare(since(0.75), 0.07)
            }
        }
        return x
    }

    private fun hats(t: Double): Double {
        val k = beatIndex(t)
        val beat = floor(k).toInt()
        if (beat < 0) return 0.0
        val len = beatAt(beat + 1) - beatAt(beat)
        val on = t - beatAt(beat)
        val off = t - (beatAt(beat) + len * (0.5 + swing * 0.5))
        val n = noise(t, 7)
        return 0.035 * n * ((if (on >= 0) exp(-on / 12.0) else 0.0) + (if (off >= 0) exp(-off / 12.0) else 0.0))
    }

    private fun kick(since: Double, accent: Double): Double {
        if (since < 0 || since > 600) return 0.0
        // A falling thump: 120 Hz down to 50 Hz in the first 40 ms, a little click on top.
        val f0 = 50.0; val f1 = 120.0
        val phase = 2 * PI * (f0 * since + (f1 - f0) * 40.0 * (1 - exp(-since / 40.0))) / 1000.0
        return 0.75 * accent * exp(-since / 70.0) * sin(phase) + 0.05 * accent * exp(-since / 2.0) * noise(since, 3)
    }

    private fun snare(since: Double, amp: Double): Double = if (since < 0 || since > 400) 0.0 else amp * exp(-since / 45.0) * noise(since + 1_000 * seed, 5)

    private fun bass(t: Double): Double {
        val beat = floor(beatIndex(t)).toInt()
        if (beat < 0) return 0.0
        // One held note, swelling on each beat: no jump anywhere, so any click heard is the mix's.
        val since = t - beatAt(beat)
        val env = 0.55 + 0.45 * (since / 5.0).coerceAtMost(1.0) * exp(-since / 150.0)
        return 0.22 * env * sin(2 * PI * bassHz * t / 1000)
    }

    private fun applause(t: Double): Double {
        // Many hands: noise whose level flickers clap by clap.
        val clap = floor(t / 37.0)
        val since = t - clap * 37.0
        val g = 0.5 + 0.5 * noise(clap, 11)
        return 0.06 * g * exp(-since / 15.0) * noise(t, 13) + 0.015 * noise(t, 17)
    }

    /** White noise in -1..1, the same every time for the same moment. */
    private fun noise(t: Double, salt: Int): Double {
        var h = java.lang.Double.doubleToLongBits(t * 16.0 + salt * 7919.0 + seed * 104_729.0)
        h = h xor (h ushr 33); h *= -0xae502812aa7333L; h = h xor (h ushr 33); h *= -0x3b314601e57a13adL; h = h xor (h ushr 33)
        return ((h ushr 11).toDouble() / (1L shl 53)) * 2 - 1
    }

    /** The song's features over [fromMs]..[toMs], read as the analyzer reads a decoded file. */
    fun features(fromMs: Long, toMs: Long, rate: Int = RATE): Pair<Features, FloatArray?> {
        val m = FeatureMeter(rate, fromMs)
        m.add(pcm(fromMs, toMs, rate))
        return m.features() to m.chroma()
    }

    fun ending(spanMs: Long = 45_000): Ending? = features(max(0, durationMs - spanMs), durationMs).let { (f, c) -> analyzeEnding(f, durationMs, c) }
    fun opening(spanMs: Long = 30_000): Opening? = features(0, minOf(spanMs, durationMs)).let { (f, c) -> analyzeOpening(f, c) }

    companion object {
        const val RATE = 16_000
    }
}
