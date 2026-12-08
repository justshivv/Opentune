package com.opentune.playback.mix

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Plays one transition offline, the way the app plays it: the outgoing song until its plan's
 * mix point, the incoming one started then (a little late, as a real player starts), put on
 * the beat, the two blended by the plan's gains with the bass traded over, the incoming song
 * at the outgoing one's tempo and eased back after. What comes out is measured: gaps, the
 * beat lined up, the level held, the bass not doubled, no clicks.
 */
internal object MixBench {
    const val RATE = SynthSong.RATE

    /** What a player does that the plan doesn't say: how late its sound starts, and so on. */
    class Runtime(
        /** From asking the incoming player to play to its first sound. */
        val startLagMs: Long = 60,
        /** Loudness normalization off: the mix levels the two songs itself. */
        val matchLevels: Boolean = true,
        /**
         * The incoming song is cued this far into itself (in its own ms) to cover [startLagMs], as the
         * app learns to from each mix; null for as far as it plays in [startLagMs], what it learns.
         */
        val cueLeadMs: Long? = null,
    )

    class Result(
        val out: FloatArray,
        val outPart: FloatArray,
        val inPart: FloatArray,
        /** The outgoing song's time at sample 0. */
        val t0Ms: Long,
        /** The incoming song's time at each 10 ms of the output. */
        val inTimes: DoubleArray,
        val startMs: Long,
        val rampFromMs: Long,
        val rampMs: Long,
        val urgent: Boolean,
        val plan: MixPlan,
        /** The volumes set on the outgoing and incoming players at each 10 ms of the output, and the plan's own. */
        val outGain: FloatArray = FloatArray(0),
        val inGain: FloatArray = FloatArray(0),
        val plannedIn: FloatArray = FloatArray(0),
        /** The rest of each song's sound (above the bass) as set at each 10 ms: what crosses equal power. */
        val outRest: FloatArray = FloatArray(0),
        val inRest: FloatArray = FloatArray(0),
    ) {
        fun index(ms: Double): Int = ((ms - t0Ms) * RATE / 1000).toInt().coerceIn(0, out.size)
        fun timeOf(i: Int): Double = t0Ms + i * 1000.0 / RATE

        /** Where in the output (outgoing song's time) the incoming song reaches its own moment [inMs]. */
        fun whenIncomingAt(inMs: Double): Double? {
            for (k in 1 until inTimes.size) {
                val a = inTimes[k - 1]; val b = inTimes[k]
                if (inMs in a..b && b > a) return t0Ms + (k - 1) * 10.0 + 10.0 * (inMs - a) / (b - a)
            }
            return null
        }
    }

    /**
     * The transition from [a] into [b] by [plan]. [soundEndsMs] is where the plan's reading says
     * the outgoing song's sound stops (null when it wasn't read), for when silence starts the mix.
     */
    fun play(a: SynthSong, b: SynthSong, plan: MixPlan, rt: Runtime = Runtime(), soundEndsMs: Long? = null): Result {
        val loadingFrom = plan.mixAtMs - PREP_MS
        val t0 = min(loadingFrom, plan.mixAtMs - 4_000)
        val tEnd = max(plan.outEndMs, a.musicToMs) + 9_000
        val n = ((tEnd - t0) * RATE / 1000).toInt()
        val tick = 10.0
        // The silence meters read the sound as it's decoded, ahead of being heard.
        val outSilent = silenceMeter { t -> if (t < a.durationMs) a.at(t) else null }
        // And as it's heard, which is what the guard goes by.
        val outHeard = silenceMeter(0.0) { t -> if (t < a.durationMs) a.at(t) else null }
        // 1. Loading: the outgoing song plays; the mix starts at its point, or at once if it has gone silent for good.
        var dueMs = plan.mixAtMs.toDouble()
        var urgent = false
        run {
            var t = loadingFrom.toDouble()
            var noticedAt = Double.NaN
            while (t < plan.mixAtMs) {
                val silent = outSilent(t)
                if (silent >= SILENCE_NOTICED_MS && noticedAt.isNaN()) noticedAt = t
                if (silent < SILENCE_NOTICED_MS) noticedAt = Double.NaN
                // Read from the song, or, unread, a read of the rest of its file a moment after the quiet is noticed.
                val sure = soundEndsMs?.let { t >= it - 250 } ?: (!noticedAt.isNaN() && t - noticedAt >= REST_READ_MS)
                val needed = if (sure) SURE_SILENCE_MS else SILENCE_SKIP_MS
                if (silent >= needed && t > a.durationMs / 2 && (sure || silent >= SILENCE_SKIP_MS)) { dueMs = t; urgent = true; break }
                t += tick
            }
        }
        val startMs = dueMs + rt.startLagMs
        val inSpeed = 1.0 / plan.outSpeed
        // 2. On the beat: cued a little further in to cover the player's start (learned), checked once it sounds.
        var inOffset = if (plan.beatMs != null && !urgent) (rt.cueLeadMs?.toDouble() ?: rt.startLagMs * inSpeed) else 0.0
        var rampFrom = startMs
        if (plan.beatMs != null && !urgent) {
            val at = startMs + SETTLE_MS
            rampFrom = at
            val inPos = plan.inFromMs + inOffset + (at - startMs) * inSpeed
            val fix = stepCorrection(plan, at.toLong(), inPos.toLong())
            if (abs(fix) > IN_STEP_MS) {
                inOffset += fix
                rampFrom = at + SEEK_SOUND_MS + SETTLE_MS
            }
        }
        val left = max(MIN_LEFT_MS.toDouble(), plan.outEndMs - rampFrom)
        val rampMs = if (urgent) min(plan.blendMs.toDouble(), URGENT_BLEND_MS.toDouble()) else min(plan.blendMs.toDouble(), left)
        val easeFrom = rampFrom + rampMs
        // The incoming song's own time through the output, every 10 ms.
        val ticks = (n / (RATE / 100)) + 2
        val inTimes = DoubleArray(ticks)
        var pos = Double.NaN
        for (k in 0 until ticks) {
            val t = t0 + k * tick
            if (t < startMs) { inTimes[k] = Double.NEGATIVE_INFINITY; continue }
            if (pos.isNaN()) pos = plan.inFromMs + inOffset + (t - startMs) * inSpeed
            inTimes[k] = pos
            val speed = when {
                t < easeFrom -> inSpeed
                t < easeFrom + EASE_MS -> inSpeed + (1.0 - inSpeed) * ((t - easeFrom) / EASE_MS)
                else -> 1.0
            }
            pos += tick * speed
        }
        val inSilent = silenceMeter(0.0) { t ->
            val k = ((t - t0) / tick).toInt()
            if (k in 0 until ticks - 1 && inTimes[k].isFinite()) b.at(inTimes[k] + (inTimes[k + 1] - inTimes[k]) * ((t - t0) / tick - k)) else null
        }
        // 3. The blend: gains every 10 ms as the app sets them (rate-limited as it limits them), the bass
        // traded in the effects, both smoothed sample by sample.
        val outPart = FloatArray(n)
        val inPart = FloatArray(n)
        val outBass = com.opentune.playback.dsp.BassSwap(RATE, 1)
        val inBass = com.opentune.playback.dsp.BassSwap(RATE, 1)
        val frame = FloatArray(1)
        val perTick = RATE / 100
        val levels = BlendLevels(1f, 0f)
        val hold = GuardHold()
        val outGain = FloatArray(ticks); val inGain = FloatArray(ticks); val plannedIn = FloatArray(ticks)
        val outRest = FloatArray(ticks); val inRest = FloatArray(ticks)
        var lastGo = 1f; var lastGi = 0f
        for (k in 0 until ticks - 1) {
            val t = t0 + k * tick
            val q = ((t - rampFrom) / rampMs).toFloat().coerceIn(0f, 1f)
            val (go, gi) = when {
                t < rampFrom -> {
                    if (plan.bassSwap) { inBass.bass = 0f; inBass.rest = 1f }
                    1f to 0f
                }
                t >= easeFrom -> {
                    outBass.bass = 1f; outBass.rest = 1f; inBass.bass = 1f; inBass.rest = 1f
                    0f to 1f
                }
                else -> {
                    val ended = t >= a.durationMs
                    val inPos = inTimes[k].takeIf { it.isFinite() } ?: plan.inFromMs.toDouble()
                    val outQuiet = if (ended) Long.MAX_VALUE else outHeard(t).toLong()
                    val tg = blendTargets(plan, q, t.toLong(), inPos.toLong(), rt.matchLevels, urgent, outQuiet, inSilent(t).toLong(), ended)
                    val planned = blendTargets(plan, q, t.toLong(), inPos.toLong(), rt.matchLevels, urgent)
                    plannedIn[k] = planned.inVolume
                    // The effects are assumed to work just as far ahead as the app sets them ahead.
                    if (tg.outVolume > 1e-3f) tg.outBands.let { (b, r) -> outBass.bass = b; outBass.rest = r }
                    if (tg.inVolume > 1e-3f) tg.inBands.let { (b, r) -> inBass.bass = b; inBass.rest = r }
                    val (vo, vi) = hold.volumes(planned.outVolume to planned.inVolume, tg.outVolume to tg.inVolume, tick.toLong(),
                        outGone = ended || outQuiet >= GUARD_GONE_MS)
                    levels.towards(vo, vi, tick.toLong())
                }
            }

            for (j in 0 until perTick) {
                val i = k * perTick + j
                if (i >= n) break
                val f = j.toFloat() / perTick
                val tt = t0 + i * 1000.0 / RATE
                frame[0] = if (tt < a.durationMs) a.at(tt) else 0f
                outBass.process(frame)
                outPart[i] = frame[0] * (lastGo + (go - lastGo) * f)
                val ip = inTimes[k] + (inTimes[k + 1] - inTimes[k]) * f
                if (ip.isFinite() && ip >= 0) {
                    frame[0] = b.at(ip)
                    inBass.process(frame)
                    inPart[i] = frame[0] * (lastGi + (gi - lastGi) * f)
                }
            }
            lastGo = go; lastGi = gi
            outGain[k] = go; inGain[k] = gi
            // The rest of each song, above the bass, as heard: the volume, set down in the effects.
            outRest[k] = go * outBass.rest; inRest[k] = gi * inBass.rest
        }
        val out = FloatArray(n) { outPart[it] + inPart[it] }
        return Result(out, outPart, inPart, t0, inTimes, startMs.toLong(), rampFrom.toLong(), rampMs.toLong(), urgent, plan, outGain, inGain, plannedIn, outRest, inRest)
    }

    /**
     * How long a song ([sample] gives what it puts out at each moment of the output, or null for
     * nothing coming at all) has been silent as it's decoded, [lead] ahead of being heard (0 for as heard),
     * by the app's meter (see DspAudioProcessor.measure): 10 ms buffers under −50 dBFS with no
     * sample over −40 dBFS. Asked in order.
     */
    private fun silenceMeter(lead: Double = DECODE_LEAD_MS, sample: (Double) -> Float?): (Double) -> Double {
        var run = 0.0
        var last = Double.NEGATIVE_INFINITY
        return { t ->
            var at = max(last + 10.0, t - 2_000.0)
            while (at <= t) {
                val from = at + lead
                run = if (sample(from) == null) run else {
                    var sum = 0.0; var peak = 0.0
                    for (i in 0 until 80) { val v = abs(sample(from + i * 10.0 / 80) ?: 0f).toDouble(); sum += v * v; peak = max(peak, v) }
                    if (peak > 0.01 || sum / 80 > 1e-5) 0.0 else run + 10.0
                }
                last = at
                at += 10.0
            }
            run
        }
    }

    // ---- What's measured ----------------------------------------------------------------

    fun dbOf(x: FloatArray, from: Int, to: Int): Double {
        var s = 0.0
        val a = from.coerceIn(0, x.size); val b = to.coerceIn(a, x.size)
        for (i in a until b) s += x[i].toDouble() * x[i]
        val ms = s / max(1, b - a)
        return if (ms <= 1e-14) -140.0 else 10 * log10(ms)
    }

    /**
     * The longest stretch of [fromMs]..[toMs] heard as a gap: 150 ms windows (every 10 ms) whose
     * level is under −45 dBFS, run together. 0 when there's none.
     */
    fun longestGapMs(r: Result, fromMs: Double, toMs: Double): Long {
        val w = RATE * 150 / 1000
        var longest = 0L; var run = 0L
        var i = r.index(fromMs)
        val end = r.index(toMs) - w
        while (i <= end) {
            if (dbOf(r.out, i, i + w) < GAP_DBFS) { run += 10; longest = max(longest, run + 140) } else run = 0
            i += RATE / 100
        }
        return longest
    }

    /** Level of [x] in 500 ms windows every 50 ms from [fromMs] to [toMs] (outgoing song's time). */
    fun levels(r: Result, x: FloatArray, fromMs: Double, toMs: Double): DoubleArray {
        val w = RATE / 2
        val out = ArrayList<Double>()
        var i = r.index(fromMs)
        while (i + w <= r.index(toMs)) { out += dbOf(x, i, i + w); i += RATE / 20 }
        return out.toDoubleArray()
    }

    /** A song's body level as the same windows read it: the quieter tenth of them, over a stretch of full music. */
    fun bodyLevel(s: SynthSong, fromMs: Long, toMs: Long): Double {
        val x = s.pcm(fromMs, toMs, RATE)
        val w = RATE / 2
        val l = ArrayList<Double>()
        var i = 0
        while (i + w <= x.size) { l += dbOf(x, i, i + w); i += RATE / 20 }
        return l.sorted()[l.size / 10]
    }

    /** How far the mix's level falls under the quieter of the two songs' bodies, anywhere through the blend, in dB. */
    fun worstDipDb(r: Result, bodyA: Double, bodyB: Double, toMs: Double = r.rampFromMs + r.rampMs + 500.0): Double {
        val lv = levels(r, r.out, r.rampFromMs.toDouble(), toMs)
        val ref = min(bodyA, bodyB)
        return max(0.0, ref - (lv.minOrNull() ?: ref))
    }

    /**
     * Beats (or bar lines) of the incoming song, as heard in the output while the outgoing one
     * still plays, against the outgoing song's: the error at each, in ms.
     */
    fun beatErrorsMs(r: Result, a: SynthSong, b: SynthSong, bars: Boolean = false, fromMs: Double = r.rampFromMs.toDouble(),
                     toMs: Double = min(r.rampFromMs + r.rampMs.toDouble(), a.musicToMs - a.periodMs / 2)): List<Double> {
        val outBeats = a.grid(fromMs - 5_000, toMs + 5_000, bars)
        if (outBeats.isEmpty()) return emptyList()
        val from = r.inTimes.firstOrNull { it.isFinite() } ?: return emptyList()
        val inBeats = if (bars) b.downbeats(from, from + 60_000) else b.beats(from, from + 60_000)
        return inBeats.mapNotNull { r.whenIncomingAt(it) }.filter { it in fromMs..toMs }.map { t -> outBeats.minOf { abs(it - t) } }
    }

    /** The low end (below about 120 Hz) of [x], for the bass swap. */
    fun lowBand(x: FloatArray): FloatArray {
        val f1 = com.opentune.playback.dsp.Biquad.highPass(RATE.toDouble(), 10.0)
        // Two second-order low-passes: 24 dB an octave above 120 Hz.
        fun lp() = run {
            val w0 = 2 * Math.PI * 120.0 / RATE
            val alpha = kotlin.math.sin(w0) / (2 * 0.7071)
            val cw = kotlin.math.cos(w0)
            val a0 = 1 + alpha
            com.opentune.playback.dsp.Biquad((1 - cw) / 2 / a0, (1 - cw) / a0, (1 - cw) / 2 / a0, -2 * cw / a0, (1 - alpha) / a0)
        }
        val l1 = lp(); val l2 = lp()
        return FloatArray(x.size) { l2.process(l1.process(f1.process(x[it].toDouble()))).toFloat() }
    }

    /**
     * At each of the outgoing song's kicks through the blend, how loud the weaker of the two
     * songs' bass is against its own full bass, in dB: low when only one song's bass plays.
     * The largest over the blend is returned (−∞ for no overlap at all).
     */
    fun worstDoubleBassDb(r: Result, a: SynthSong, b: SynthSong): Double {
        val lowOut = lowBand(r.outPart); val lowIn = lowBand(r.inPart)
        // Each song's own bass at full level, in the same windows.
        val bodyOut = kickLow(lowBand(a.pcm(a.musicToMs - 30_000, a.musicToMs - 20_000, RATE)), a.beats(a.musicToMs - 30_000.0, a.musicToMs - 20_500.0).map { it - (a.musicToMs - 30_000) })
        val bodyInFrom = b.musicFromMs + b.introMs + 5_000L
        val bodyIn = kickLow(lowBand(b.pcm(bodyInFrom, bodyInFrom + 10_000, RATE)), b.beats(bodyInFrom.toDouble(), bodyInFrom + 9_500.0).map { it - bodyInFrom })
        var worst = Double.NEGATIVE_INFINITY
        val to = min(r.rampFromMs + r.rampMs.toDouble(), a.musicToMs.toDouble() - 300)
        for (k in a.beats(r.rampFromMs.toDouble(), to)) {
            val i = r.index(k)
            val o = dbOf(lowOut, i, i + RATE * 60 / 1000) - bodyOut
            val n = dbOf(lowIn, i, i + RATE * 60 / 1000) - bodyIn
            worst = max(worst, min(o, n))
        }
        return worst
    }

    private fun kickLow(low: FloatArray, kicksMs: List<Double>): Double =
        kicksMs.map { val i = (it * RATE / 1000).toInt(); dbOf(low, i, i + RATE * 60 / 1000) }.sorted().let { it[it.size / 2] }

    /** The biggest step from one sample to the next in [x] between [fromMs] and [toMs]. */
    fun biggestStep(r: Result, x: FloatArray, fromMs: Double, toMs: Double): Float {
        var m = 0f
        for (i in max(1, r.index(fromMs)) until r.index(toMs)) m = max(m, abs(x[i] - x[i - 1]))
        return m
    }

    fun biggestStep(x: FloatArray): Float {
        var m = 0f
        for (i in 1 until x.size) m = max(m, abs(x[i] - x[i - 1]))
        return m
    }

    fun rms(x: FloatArray): Double = sqrt(x.fold(0.0) { s, v -> s + v.toDouble() * v } / max(1, x.size))

    private const val PREP_MS = 15_000L
    private const val SILENCE_SKIP_MS = 1_500L
    private const val SURE_SILENCE_MS = 150L
    private const val SILENCE_NOTICED_MS = 60L
    /** How long reading the rest of a song's file takes, once its quiet is noticed. */
    private const val REST_READ_MS = 300.0
    /** How far ahead of being heard the sound is decoded and metered (the output's buffer). */
    private const val DECODE_LEAD_MS = 250.0
    private const val SETTLE_MS = 250L
    private const val SEEK_SOUND_MS = 150L
    private const val IN_STEP_MS = 15L
    private const val MIN_LEFT_MS = 400L
    private const val URGENT_BLEND_MS = 1_200L
    private const val EASE_MS = 4_000.0
    const val GAP_DBFS = -45.0
}
