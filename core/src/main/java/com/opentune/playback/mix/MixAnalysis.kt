package com.opentune.playback.mix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/*
 * What a transition needs to know about two songs, worked out from their
 * sound: where the outgoing one really ends (not where its file does, which
 * is often seconds of silence later), whether it fades out, where the
 * incoming one really starts, and the beat of each, so a blend can start on
 * a beat and last whole bars.
 *
 * Everything here works on [Features], a loudness and an onset value for each
 * ~10 ms of sound, so it runs on plain arrays and is tested without a decoder.
 */

/** A stretch of a song as one loudness and one onset strength per hop. */
class Features(
    /** Song time of the first hop. */
    val startMs: Long,
    val hopMs: Double,
    /** Mean power of each hop, in dB below full scale. */
    val powerDb: FloatArray,
    /** How sharply the sound rose at each hop: drum hits, plucked notes. */
    val onset: FloatArray,
    /** How sharply the bass rose at each hop (kick drums), for where bars start; the onset when not measured. */
    val bass: FloatArray = onset,
    /** Power of each hop in the band voices sit in (about 300 Hz to 3.4 kHz), in dB; null when not measured. */
    val midDb: FloatArray? = null,
) {
    val size: Int get() = powerDb.size
    val endMs: Long get() = timeOf(size.toDouble())

    fun timeOf(index: Double): Long = startMs + (index * hopMs).roundToLong()
    fun indexOf(ms: Long): Int = ((ms - startMs) / hopMs).roundToInt().coerceIn(0, max(0, size - 1))

    companion object {
        /**
         * From the mean square of each hop, over the whole band and below about
         * 150 Hz. The onset curve is the rise in each, log-compressed so a quiet
         * hit counts as well as a loud one, with the bass rise (kick drums)
         * weighted up and the local average taken off.
         */
        fun of(startMs: Long, hopMs: Double, energy: FloatArray, low: FloatArray, mid: FloatArray? = null): Features {
            val n = energy.size
            val powerDb = FloatArray(n) { db(energy[it]) }
            val raw = FloatArray(n)
            val bass = FloatArray(n)
            for (i in 1 until n) {
                val dl = compress(low[i]) - compress(low[i - 1])
                val df = compress(energy[i]) - compress(energy[i - 1])
                bass[i] = max(0f, dl)
                raw[i] = max(0f, dl) * 1.5f + max(0f, df)
            }
            val w = max(1, (ONSET_MEAN_MS / hopMs).roundToInt())
            val onset = FloatArray(n)
            // Centred moving mean.
            val prefix = DoubleArray(n + 1)
            for (i in 0 until n) prefix[i + 1] = prefix[i] + raw[i]
            for (i in 0 until n) {
                val a = max(0, i - w)
                val b = min(n, i + w + 1)
                val mean = (prefix[b] - prefix[a]) / (b - a)
                onset[i] = max(0.0, raw[i] - mean).toFloat()
            }
            return Features(startMs, hopMs, powerDb, onset, bass, mid?.let { m -> FloatArray(m.size) { db(m[it]) } })
        }

        private fun compress(e: Float): Float = ln(1f + 1000f * e)
        private const val ONSET_MEAN_MS = 250.0
    }
}

/**
 * Turns a song's decoded sound, one mono sample at a time, into [Features]: the power of each
 * ~10 ms, below about 150 Hz, and in the voice band, plus a low-rate copy for the notes it
 * holds (see [chroma]). The analyzer feeds it from the decoder; tests feed it made-up songs,
 * so both read sound the same way.
 */
class FeatureMeter(private val rate: Int, private val startMs: Long) {
    private val hop = max(1, (rate * HOP_MS / 1000.0).roundToInt())
    private val alpha = (1 - exp(-2 * PI * LOW_HZ / rate)).toFloat()
    private val decimate = max(1, (rate / KEY_RATE).roundToInt())
    private val voice = VoiceBand(rate)
    private var lp1 = 0f
    private var lp2 = 0f
    private var inHop = 0
    private var sumSq = 0.0
    private var lowSq = 0.0
    private var midSq = 0.0
    private var slowSum = 0f
    private var slowCount = 0
    private var energy = FloatArray(4096)
    private var low = FloatArray(4096)
    private var mid = FloatArray(4096)
    private var hops = 0
    private var slow = FloatArray(16_384)
    private var slowSize = 0

    /** Hops measured so far. */
    val size: Int get() = hops

    fun add(x: Float) {
        // Averaged down: a plain low-pass, enough for notes below 2 kHz.
        slowSum += x
        if (++slowCount >= decimate) {
            if (slowSize == slow.size) slow = slow.copyOf(slowSize * 2)
            slow[slowSize++] = slowSum / slowCount
            slowSum = 0f; slowCount = 0
        }
        lp1 += alpha * (x - lp1)
        lp2 += alpha * (lp1 - lp2)
        sumSq += x * x
        lowSq += lp2 * lp2
        val v = voice.next(x)
        midSq += v * v
        if (++inHop >= hop) {
            if (hops == energy.size) {
                energy = energy.copyOf(hops * 2); low = low.copyOf(hops * 2); mid = mid.copyOf(hops * 2)
            }
            energy[hops] = (sumSq / inHop).toFloat()
            low[hops] = (lowSq / inHop).toFloat()
            mid[hops] = (midSq / inHop).toFloat()
            hops++
            inHop = 0; sumSq = 0.0; lowSq = 0.0; midSq = 0.0
        }
    }

    fun add(samples: FloatArray, from: Int = 0, to: Int = samples.size) { for (i in from until to) add(samples[i]) }

    fun features(): Features = Features.of(startMs, hop * 1000.0 / rate, energy.copyOf(hops), low.copyOf(hops), mid.copyOf(hops))

    /** How much of each note the sound held, C first; null when too little was read. */
    fun chroma(): FloatArray? = runCatching { chroma(slow, slowSize, rate / decimate) }.getOrNull()

    companion object {
        const val HOP_MS = 10.0
        const val LOW_HZ = 150.0
        const val KEY_RATE = 11_025.0
    }
}

/**
 * Whether a reading asked for [fromMs]..[toMs] that got as far as [gotToMs] can be used. One that
 * ran to the end of the file (or of the stretch) can. One that [brokeOff] (a read failed: the part
 * not in the cache yet, a dropped connection, too slow) can be used for an opening when it holds
 * enough of the start to find where the sound starts and its beat; for an [ending] only when it
 * reached the end, or its last sound would be taken for where the song ends.
 */
fun readingCovers(ending: Boolean, fromMs: Long, toMs: Long, gotToMs: Long, brokeOff: Boolean): Boolean = when {
    !brokeOff -> true
    ending -> gotToMs >= toMs - ENDING_READ_SLACK_MS
    else -> gotToMs - fromMs >= MIN_OPENING_READ_MS
}

/** A reading of a song's end that stops this short of it still counts (the last frames of a file may not decode). */
private const val ENDING_READ_SLACK_MS = 1_500L
/** Enough of a song's start to find where its sound starts and its beat: what Data saver fetches ahead is 10 s. */
private const val MIN_OPENING_READ_MS = 6_000L

internal fun db(power: Float): Float = if (power <= 1e-12f) -120f else 10f * log10(power)

/** Power averaged over [windowMs] around each hop, in dB: loudness as heard, not hit by hit. */
internal fun smoothedDb(f: Features, windowMs: Double): FloatArray {
    val n = f.size
    val w = max(0, (windowMs / f.hopMs / 2).roundToInt())
    val prefix = DoubleArray(n + 1)
    for (i in 0 until n) prefix[i + 1] = prefix[i] + 10.0.pow(f.powerDb[i] / 10.0)
    return FloatArray(n) { i ->
        val a = max(0, i - w)
        val b = min(n, i + w + 1)
        db(((prefix[b] - prefix[a]) / (b - a)).toFloat())
    }
}

internal fun percentile(values: FloatArray, from: Int, to: Int, q: Float): Float {
    if (to <= from) return -120f
    val s = values.copyOfRange(from, to).sorted()
    return s[((s.size - 1) * q).roundToInt().coerceIn(0, s.size - 1)]
}

/**
 * A steady beat: one every [periodMs], one of them at [anchorMs]. When the beats
 * clearly come in groups (bars of four, or at least the kick-snare pairs of two),
 * [downbeatMs] is a beat that starts a group and [groupBeats] the beats in one.
 */
data class Beat(
    val periodMs: Double,
    val anchorMs: Double,
    val confidence: Float,
    val downbeatMs: Double? = null,
    val groupBeats: Int = 1,
) {
    val bpm: Double get() = 60_000.0 / periodMs
    val sure: Boolean get() = confidence >= SURE

    /** The start of the group of [beats] nearest to [ms]; just the nearest beat when the groups aren't known. */
    fun groupNearest(ms: Long, beats: Int = groupBeats): Long {
        val d = downbeatMs ?: return nearest(ms)
        val g = periodMs * beats
        return (d + Math.round((ms - d) / g) * g).roundToLong()
    }

    /** The last start of a group of [beats] at or before [ms]; the last beat when the groups aren't known. */
    fun groupAtOrBefore(ms: Long, beats: Int = groupBeats): Long {
        val after = groupAtOrAfter(ms, beats)
        if (after <= ms) return after
        val g = if (downbeatMs == null) periodMs else periodMs * beats
        return (after - g).roundToLong()
    }

    /** The first start of a group of [beats] at or after [ms]; the first beat when the groups aren't known. */
    fun groupAtOrAfter(ms: Long, beats: Int = groupBeats): Long {
        val d = downbeatMs ?: return atOrAfter(ms)
        val g = periodMs * beats
        return (d + kotlin.math.ceil((ms - d) / g - 1e-6) * g).roundToLong()
    }

    /** The beat nearest to [ms]. */
    fun nearest(ms: Long): Long = (anchorMs + Math.round((ms - anchorMs) / periodMs) * periodMs).roundToLong()

    /** The first beat at or after [ms]. */
    fun atOrAfter(ms: Long): Long = (anchorMs + kotlin.math.ceil((ms - anchorMs) / periodMs - 1e-6) * periodMs).roundToLong()

    companion object {
        /** Beats this clear stand well out of the music between them. */
        const val SURE = 1.8f
    }
}

/**
 * The beat in [f] between [fromMs] and [toMs], or null when nothing in it
 * repeats steadily enough to call a beat (speech, ambient pads, rubato).
 *
 * The period is the autocorrelation peak of the onset curve between 70 and
 * 180 BPM, leaning towards 120 so a song isn't heard at half or double its
 * speed, then refined with a comb over the whole stretch: the period and
 * phase whose ticks land on the strongest onsets. The confidence is how much
 * stronger the onsets on the ticks are than the onsets overall.
 */
fun beatGrid(f: Features, fromMs: Long = f.startMs, toMs: Long = f.endMs): Beat? {
    val a = f.indexOf(fromMs)
    val b = min(f.size, f.indexOf(toMs) + 1)
    val n = b - a
    val o = f.onset
    val minLag = (60_000.0 / MAX_BPM / f.hopMs).toInt()
    val maxLag = (60_000.0 / MIN_BPM / f.hopMs).toInt() + 1
    if (n < maxLag * 6) return null
    var mean = 0.0
    for (i in a until b) mean += o[i]
    mean /= n
    if (mean <= 1e-6) return null

    // 1. Autocorrelation, weighted towards a moderate tempo.
    var bestLag = -1
    var bestScore = 0.0
    val r = DoubleArray(maxLag + 2)
    for (lag in minLag..maxLag + 1) {
        var s = 0.0
        for (i in a until b - lag) s += o[i] * o[i + lag]
        r[lag] = s / (n - lag)
    }
    for (lag in minLag..maxLag) {
        val bpm = 60_000.0 / (lag * f.hopMs)
        val lean = exp(-0.5 * (log2(bpm / LEAN_BPM) / LEAN_OCTAVES).pow(2))
        val score = r[lag] * lean
        if (score > bestScore) { bestScore = score; bestLag = lag }
    }
    if (bestLag < 0) return null
    // Between hops, by the parabola through the peak and its neighbours.
    val y0 = r[bestLag - 1]; val y1 = r[bestLag]; val y2 = r[bestLag + 1]
    val curve = y0 - 2 * y1 + y2
    val lag = bestLag + if (curve < 0) (0.5 * (y0 - y2) / curve).coerceIn(-0.5, 0.5) else 0.0

    // 2. Comb: period within 2 % of that, and the phase, by onsets landing on the ticks.
    var best = Triple(lag, 0.0, -1.0)
    var step = -20
    while (step <= 20) {
        val period = lag * (1 + step / 1000.0)
        var phase = 0.0
        while (phase < period) {
            var sum = 0.0
            var count = 0
            var t = a + phase
            while (t < b) {
                val i = t.roundToInt()
                // A tick may fall a hop either side of where the hit was measured.
                var m = o[i.coerceIn(a, b - 1)]
                if (i - 1 >= a) m = max(m, o[i - 1])
                if (i + 1 < b) m = max(m, o[i + 1])
                sum += m
                count++
                t += period
            }
            val score = sum / max(1, count)
            if (score > best.third) best = Triple(period, phase, score)
            phase += 1.0
        }
        step += 1
    }
    val (period, phase, score) = best
    // The ticks are checked a hop either side, so compare with the onsets taken the same way.
    var spread = 0.0
    for (i in a until b) {
        var m = o[i]
        if (i - 1 >= a) m = max(m, o[i - 1])
        if (i + 1 < b) m = max(m, o[i + 1])
        spread += m
    }
    spread /= n
    val confidence = (score / max(1e-9, spread)).toFloat()
    // 3. Finer than a hop: each tick moved to the middle of the onset around it, and the line
    // through them taken for the beat. A hop is 10 ms; two songs each a hop out could land
    // 20 ms apart, which is heard as a flam.
    val (fine, finePhase) = refine(o, a, b, period, phase)
    return Beat(fine * f.hopMs, f.startMs + (a + finePhase) * f.hopMs, confidence)
}

/**
 * The period and phase (in hops) of the beat that fits the onsets in [o] between [a] and [b]
 * best, starting from the comb's [period] and [phase]: a straight line, by least squares,
 * through where each clear hit really is (the centre of its onset over a few hops), weighted
 * by how clear it is. The comb's own when too few hits are clear or the line strays from it.
 */
private fun refine(o: FloatArray, a: Int, b: Int, period: Double, phase: Double): Pair<Double, Double> {
    var mean = 0.0
    for (i in a until b) mean += o[i]
    mean /= max(1, b - a)
    var sw = 0.0; var sk = 0.0; var st = 0.0; var skk = 0.0; var skt = 0.0
    var hits = 0
    var k = 0
    var t = a + phase
    while (t < b) {
        val c = t.roundToInt()
        var w = 0.0; var m = 0.0
        for (j in c - 2..c + 2) if (j in a until b) { w += o[j]; m += o[j] * j }
        if (w > mean * 3) {
            val at = m / w
            sw += w; sk += w * k; st += w * at; skk += w * k * k; skt += w * k * at
            hits++
        }
        k++
        t += period
    }
    if (hits < 6) return period to phase
    val det = sw * skk - sk * sk
    if (abs(det) < 1e-9) return period to phase
    val slope = (sw * skt - sk * st) / det
    val intercept = (st - slope * sk) / sw
    if (abs(slope / period - 1) > 0.01 || abs(intercept - (a + phase)) > period * 0.15) return period to phase
    var p = intercept - a
    while (p < 0) p += slope
    return slope to p
}

/**
 * [beat] with where its groups start, found between [fromMs] and [toMs]: the
 * kick lands hardest on the one of each bar, so of each four beats the one
 * whose bass hits are clearly strongest starts the bar. Where beats one and
 * three hit alike (kick on both, snare between), the beats still pair up, and
 * pairs are kept in line instead. Unchanged when no beat stands out.
 */
fun withDownbeat(f: Features, beat: Beat, fromMs: Long, toMs: Long): Beat {
    val sums = DoubleArray(4)
    val counts = IntArray(4)
    val from = max(fromMs, f.startMs)
    var t = beat.anchorMs + kotlin.math.ceil((from - beat.anchorMs) / beat.periodMs - 1e-6) * beat.periodMs
    val first = t
    var k = 0
    val to = min(toMs, f.endMs)
    while (t < to) {
        val i = f.indexOf(t.roundToLong())
        var m = 0f
        for (j in i - 2..i + 2) if (j in 0 until f.size) m = max(m, f.bass[j] + 0.5f * f.onset[j])
        sums[k % 4] += m.toDouble()
        counts[k % 4]++
        k++
        t += beat.periodMs
    }
    if (counts.any { it < MIN_BARS }) return beat
    val bar = DoubleArray(4) { sums[it] / counts[it] }
    val order = (0..3).sortedByDescending { bar[it] }
    if (bar[order[0]] >= bar[order[1]] * DOWNBEAT_SURE) {
        return beat.copy(downbeatMs = first + order[0] * beat.periodMs, groupBeats = 4)
    }
    val pair = doubleArrayOf((sums[0] + sums[2]) / (counts[0] + counts[2]), (sums[1] + sums[3]) / (counts[1] + counts[3]))
    val strong = if (pair[0] >= pair[1]) 0 else 1
    if (pair[strong] >= pair[1 - strong] * DOWNBEAT_SURE) {
        return beat.copy(downbeatMs = first + strong * beat.periodMs, groupBeats = 2)
    }
    return beat
}

/** How loud the body of [f] is between hops [from] and [to]: the level it holds most of the time, in dB. */
internal fun bodyLevel(f: Features, from: Int = 0, to: Int = f.size): Float = percentile(smoothedDb(f, 400.0), from, to, 0.8f)

/**
 * Splits a signal into the band voices sit in (about 300 Hz to 3.4 kHz): the difference of
 * two smooth low-passes, cheap enough to run on every sample of a song's ending.
 */
class VoiceBand(rate: Int) {
    private val aLow = (1 - kotlin.math.exp(-2 * PI * 300.0 / rate)).toFloat()
    private val aHigh = (1 - kotlin.math.exp(-2 * PI * 3_400.0 / rate)).toFloat()
    private var l1 = 0f; private var l2 = 0f
    private var h1 = 0f; private var h2 = 0f

    /** The voice band of the next sample [x]. */
    fun next(x: Float): Float {
        h1 += aHigh * (x - h1); h2 += aHigh * (h1 - h2)
        l1 += aLow * (x - l1); l2 += aLow * (l1 - l2)
        return h2 - l2
    }
}

/**
 * Where the singing ends in [f], or null when it can't be told. The voice band stands out
 * from the rest of the mix while someone sings (a voice puts most of its power there, and
 * moves syllable by syllable), and sinks back once only the band plays on. So the voice
 * band's share of the sound, over a second at a time, is high through the vocals and low
 * after: the last stretch where it stays above the middle of the two, for at least
 * [VOCAL_HOLD_MS], is where the vocals end. A song whose share never clearly rises and
 * falls (an instrumental, or vocals to the very end at one level) gives null.
 */
fun vocalsEnd(f: Features, fromMs: Long = f.startMs, toMs: Long = f.endMs): Long? {
    val mid = f.midDb ?: return null
    val n = f.size
    if (n < 200) return null
    // The voice band's share of the whole over a second around each hop, in dB: the band's power
    // over the whole's, each summed over the second (an average of moment-by-moment shares
    // let the kick drum's moments swamp it).
    val w = max(1, (500.0 / f.hopMs).roundToInt())
    val midSum = DoubleArray(n + 1); val allSum = DoubleArray(n + 1)
    for (i in 0 until n) {
        midSum[i + 1] = midSum[i] + 10.0.pow(mid[i] / 10.0)
        allSum[i + 1] = allSum[i] + 10.0.pow(f.powerDb[i] / 10.0)
    }
    val smooth = FloatArray(n) { i ->
        val a = max(0, i - w); val b = min(n, i + w + 1)
        db(((midSum[b] - midSum[a]) / (allSum[b] - allSum[a]).coerceAtLeast(1e-12)).toFloat())
    }
    // Only where there's sound: silence has no share to speak of.
    val a = f.indexOf(fromMs); val b = min(n, f.indexOf(toMs) + 1)
    val body = percentile(f.powerDb, a, b, 0.8f)
    val heard = (a until b).filter { f.powerDb[it] > body - 25f }
    if (heard.size < 200) return null
    val values = FloatArray(heard.size) { smooth[heard[it]] }
    val high = percentile(values, 0, values.size, 0.85f)
    val low = percentile(values, 0, values.size, 0.15f)
    if (high - low < VOCAL_SPREAD_DB) return null
    val line = (high + low) / 2f
    // The last stretch above the line that lasts.
    val hold = max(1, (VOCAL_HOLD_MS / f.hopMs).roundToInt())
    var run = 0
    for (i in (b - 1) downTo a) {
        if (f.powerDb[i] > body - 25f && smooth[i] > line) {
            run++
            if (run >= hold) {
                // Walk forward from that stretch to where it falls below the line.
                var e = i
                while (e < b - 1 && smooth[e + 1] > line) e++
                return f.timeOf(e.toDouble())
            }
        } else run = 0
    }
    return null
}

/** How a song ends: where its sound stops, where its outro starts, and its beat there. */
data class Ending(
    /** Where the music stops; anything after is silence or near it (or a quiet tail, see [tailToMs]). */
    val endMs: Long,
    /** Where the song starts to fall away from its body (a fade-out or quiet coda); equal to [endMs] for a hard stop. */
    val outroMs: Long,
    val beat: Beat?,
    /** The stretch read, as a loudness picture for showing the mix. */
    val wave: Wave? = null,
    val key: Key? = null,
    /** How loud the song is before its outro, in dB. */
    val levelDb: Float? = null,
    /** Where the singing ends, when it can be told: the blend waits until after it. */
    val vocalsEndMs: Long? = null,
    /** Its own level through the stretch read, against its body: the shape of its fade or its stop. */
    val levels: LevelCurve? = null,
    /**
     * The music stopped dead at [endMs] and a quiet tail ran on to here (applause, the room, tape
     * hiss, a long reverb), far under the song: the blend is made to the music's end, not the tail's.
     */
    val tailToMs: Long? = null,
) {
    val outroLengthMs: Long get() = endMs - outroMs
}

/**
 * A song's own level through a stretch of it, against its body: [amp] every [stepMs] from
 * [startMs], 1 for the body's level (or louder), 0 for silence. What a blend fills in where
 * one song is quiet on its own: a fade-out, a stop, a silent start, a quiet intro.
 */
class LevelCurve(val startMs: Long, val stepMs: Long, val amp: FloatArray) {
    /** The level at [ms], between the points either side; the first or last point outside them. */
    fun at(ms: Long): Float {
        if (amp.isEmpty()) return 1f
        val x = (ms - startMs).toDouble() / stepMs
        if (x <= 0) return amp[0]
        val i = x.toInt()
        if (i >= amp.size - 1) return amp[amp.size - 1]
        return amp[i] + (amp[i + 1] - amp[i]) * (x - i).toFloat()
    }

    /** The loudest the level is from [fromMs] to [toMs]. */
    fun peak(fromMs: Long, toMs: Long): Float {
        var m = at(fromMs)
        var t = fromMs + stepMs
        while (t < toMs) { m = max(m, at(t)); t += stepMs }
        return max(m, at(toMs))
    }

    override fun equals(other: Any?): Boolean = other is LevelCurve && other.startMs == startMs && other.stepMs == stepMs && other.amp.contentEquals(amp)
    override fun hashCode(): Int = (startMs.hashCode() * 31 + stepMs.hashCode()) * 31 + amp.contentHashCode()
    override fun toString(): String = "LevelCurve(from $startMs ms, ${amp.size} × $stepMs ms)"

    companion object {
        /**
         * [f]'s level over most of a second at a time, every [stepMs], against its body: the level
         * it holds half the time between hops [from] and [to]. Within [FULL_WITHIN_DB] of that
         * counts as full, so a song's ordinary ups and downs, beat to beat and bar to bar, aren't
         * taken for it going quiet. Each point is the quietest around it: averaged over most of a
         * second, a song seems to arrive before it does and to go after it's gone, and a blend
         * that trusted that let one song go before the other was there.
         */
        fun of(f: Features, from: Int = 0, to: Int = f.size, stepMs: Long = 50): LevelCurve {
            val s = smoothedDb(f, 800.0)
            val body = percentile(s, from, max(from + 1, to), 0.5f)
            val step = max(1, (stepMs / f.hopMs).roundToInt())
            val n = max(1, (f.size + step - 1) / step)
            val full = 10.0.pow(-FULL_WITHIN_DB / 20.0)
            val raw = FloatArray(n) { k -> (10.0.pow((s[min(k * step, f.size - 1)] - body) / 20.0) / full).toFloat().coerceIn(0f, 1f) }
            val reach = max(1, (CAUTION_MS / (step * f.hopMs)).roundToInt())
            val amp = FloatArray(n) { k ->
                var m = raw[k]
                for (j in max(0, k - reach)..min(n - 1, k + reach)) m = min(m, raw[j])
                m
            }
            return LevelCurve(f.startMs, (step * f.hopMs).roundToLong(), amp)
        }

        /** How far either side of each point the quietest is taken. */
        private const val CAUTION_MS = 400.0


        private const val FULL_WITHIN_DB = 2.0
    }
}

/** A song's loudness over a stretch of it, [values] 0..1 evenly from [startMs] to [endMs], for drawing. */
class Wave(val startMs: Long, val endMs: Long, val values: FloatArray) {
    companion object {
        /** [f]'s loudness at [points] places: the loudest moment in each slice, on a 60 dB scale. */
        fun of(f: Features, points: Int = 240): Wave {
            val out = FloatArray(points)
            val per = f.size.toDouble() / points
            for (i in 0 until points) {
                val a = (i * per).toInt()
                val b = ((i + 1) * per).toInt().coerceAtMost(f.size).coerceAtLeast(a + 1)
                var top = -120f
                for (k in a until b) top = max(top, f.powerDb[k])
                out[i] = ((top + 60f) / 60f).coerceIn(0f, 1f)
            }
            return Wave(f.startMs, f.endMs, out)
        }
    }
}

/** How a song starts: where its sound begins, whether it eases in, and its beat. */
data class Opening(
    /** Where the music starts; anything before is silence. */
    val startMs: Long,
    /** The first seconds are clearly quieter than the song: an intro to blend over. */
    val quietIntro: Boolean,
    val beat: Beat?,
    val wave: Wave? = null,
    val key: Key? = null,
    /** How loud the song's body is, in dB. */
    val levelDb: Float? = null,
    /** Where a quiet intro has built up to the song's body: the moment its full sound arrives. */
    val bodyAtMs: Long? = null,
    /** Its own level through the stretch read, against its body: its silent start, its quiet intro. */
    val levels: LevelCurve? = null,
    /** [beat] was read from a quiet intro alone, too little of the body being read: not to keep in step by. */
    val beatOfIntro: Boolean = false,
)

/** [f] covers the last stretch of a song [durationMs] long. */
fun analyzeEnding(f: Features, durationMs: Long, chroma: FloatArray? = null): Ending? {
    if (f.size < 100) return null
    val s = smoothedDb(f, 400.0)
    // The song's body: loud hops in the part before the end.
    val body = percentile(s, 0, max(1, (f.size * 0.6).toInt()), 0.8f)
    if (body < -60f) return null
    val floor = max(body - SILENCE_BELOW_DB, -65f)
    var last = f.size - 1
    while (last > 0 && s[last] < floor) last--
    if (last <= 0) return null
    // A quiet tail after the music stops dead: applause, the room, a long reverb. It's above the
    // silence line, so the blend used to wait for it to end, and what was heard was the music
    // stopping, seconds of murmur, then the next song. The music's end is where it fell at once
    // from near its body to far under it; a fade-out falls slowly and is left alone.
    var music = last
    while (music > 0 && s[music] < body - TAIL_BELOW_DB) music--
    var tailTo: Long? = null
    if (music in 1 until last && (last - music) * f.hopMs >= MIN_TAIL_MS) {
        val before = max(0, music - (TAIL_DROP_MS / f.hopMs).roundToInt())
        if (s[before] >= body - OUTRO_BELOW_DB) {
            tailTo = min(durationMs, f.timeOf(last + 1.0))
            last = music
        }
    }
    val end = min(durationMs, f.timeOf(last + 1.0) + END_MARGIN_MS)
    var k = last
    while (k > 0 && s[k] < body - OUTRO_BELOW_DB) k--
    // Where a fade begins: back from where it's 6 dB down to where, over a couple of seconds at a
    // time (a beat's ups and downs evened out), the song was still at its body. A blend over a
    // fade starts there, before the song has gone quiet, not once it's a third gone.
    if (last - k > FADE_OUT_MS / f.hopMs) {
        val slow = smoothedDb(f, 2_000.0)
        while (k > 0 && slow[k] < body - FADE_STARTS_DB) k--
    }
    val outro = min(end, f.timeOf(k.toDouble()))
    val from = max(f.startMs, outro - BEAT_SPAN_MS)
    val to = outro.coerceAtLeast(f.startMs + BEAT_SPAN_MS / 2)
    val beat = beatGrid(f, from, to)?.let { withDownbeat(f, it, from, to) }
    val level = bodyLevel(f, 0, max(1, (f.size * 0.6).toInt()))
    return Ending(end, outro, beat, Wave.of(f), estimateKey(chroma), level,
        vocalsEnd(f, f.startMs, end)?.takeIf { it < end }, LevelCurve.of(f, 0, max(1, (f.size * 0.6).toInt())), tailTo?.takeIf { it > end })
}

/** [f] covers the first stretch of a song. */
fun analyzeOpening(f: Features, chroma: FloatArray? = null): Opening? {
    if (f.size < 100) return null
    val s = smoothedDb(f, 200.0)
    val body = percentile(s, 0, f.size, 0.8f)
    if (body < -60f) return null
    val floor = max(body - SILENCE_BELOW_DB, -65f)
    var first = 0
    while (first < f.size && f.powerDb[first] < floor) first++
    if (first >= f.size) return null
    val start = max(0L, f.timeOf(first.toDouble()) - START_MARGIN_MS)
    val intro = smoothedDb(f, 1000.0)
    val a = f.indexOf(start)
    val b = min(f.size, f.indexOf(start + INTRO_SPAN_MS) + 1)
    var power = 0.0
    for (i in a until b) power += 10.0.pow(intro[i] / 10.0)
    val introDb = db((power / max(1, b - a)).toFloat())
    // The song's full level: its loudest seconds. Read over the whole stretch, most of which may
    // be a quiet intro (Data saver fetches only the first 10 s of a song ahead), the body was taken
    // from the intro itself, so the intro wasn't heard as quiet and the blend sank under it.
    val full = max(body, percentile(intro, a, f.size, 0.9f))
    val quiet = introDb <= full - QUIET_INTRO_DB
    // Where the intro has built up to within a few dB of the body.
    val bodyAt = if (!quiet) null else {
        var i = a
        while (i < f.size && intro[i] < full - BODY_REACHED_DB) i++
        // To within a hop or two: over a second at a time the rise shows half a second early.
        if (i < f.size) {
            var j = max(a, i - (1_000 / f.hopMs).roundToInt())
            while (j < f.size - 1 && s[j] < full - BODY_REACHED_DB) j++
            f.timeOf(j.toDouble())
        } else null
    }
    // The beat where the song's body is: a quiet intro (a pad, a hi-hat, no kick) read with it
    // pulled the grid a few hops off the drums that come in after it. Its grid runs back over the
    // intro, so the song can still be cued on a bar of it.
    val beatFrom = bodyAt?.takeIf { f.endMs - it >= MIN_BEAT_READ_MS } ?: start
    // Under a quiet intro with too little of the body read to find the beat in, it was found in the
    // intro (a hi-hat, a pad's pulse): not sure enough to keep the songs in step by.
    val beatOfIntro = quiet && beatFrom == start
    val beat = beatGrid(f, beatFrom, beatFrom + BEAT_SPAN_MS)?.let { withDownbeat(f, it, beatFrom, beatFrom + BEAT_SPAN_MS) }
    // The body is what comes after the intro, or the whole stretch read.
    val bodyFrom = bodyAt?.let { f.indexOf(it) }?.takeIf { f.size - it >= MIN_BODY_HOPS } ?: 0
    val level = bodyLevel(f, bodyFrom)
    return Opening(start, quiet, beat, Wave.of(f), estimateKey(chroma), level, bodyAt, LevelCurve.of(f, bodyFrom), beatOfIntro)
}

/**
 * When and how one song hands over to the next.
 *
 * At [mixAtMs] in the outgoing song the incoming one starts from [inFromMs];
 * the two then blend for [blendMs], and the outgoing song stops by [outEndMs].
 * With a [beatMs], the incoming song is kept in step: its beats at
 * [inBeatMs] + k·beat fall on the outgoing song's at [outBeatMs] + k·beat.
 */
data class MixPlan(
    val mixAtMs: Long,
    val outEndMs: Long,
    val inFromMs: Long,
    val blendMs: Long,
    val beatMs: Double? = null,
    val outBeatMs: Long = mixAtMs,
    val inBeatMs: Long = inFromMs,
    /** Trade the bass over: the outgoing song's falls away as the incoming song's comes in. */
    val bassSwap: Boolean = false,
    /** The incoming song's own beat, when it differs from [beatMs] (the outgoing one's). */
    val inBeatPeriodMs: Double? = beatMs,
    /**
     * How much faster the outgoing song's beat is than the incoming one's: the incoming song
     * plays at 1/[outSpeed] of its speed through the blend (pitch kept), so its tempo meets the
     * outgoing one's, and eases back after; 1 for no change.
     */
    val outSpeed: Float = 1f,
    /**
     * How many beats are kept in line: 4 puts the incoming song's bars on the outgoing
     * one's, 2 its kick-snare pairs, 1 just its beats.
     */
    val alignBeats: Int = 1,
    /** The outgoing song fades out on its own; the blend leaves the fade to it until late. */
    val outFades: Boolean = false,
    /** The incoming song eases in on its own (a quiet intro); the blend brings it up sooner. */
    val inEases: Boolean = false,
    /**
     * Where through the blend the bass changes hands, and over how much of it: with a beat, the
     * half beat between two kicks just before a bar line near the middle, so no kick is heard
     * from both songs or from neither.
     */
    val swapAt: Float = 0.5f,
    val swapWidth: Float = 0.25f,
    /** How much louder the incoming song is than the outgoing one, in dB, for levelling the two through the blend. */
    val levelDb: Float = 0f,
    /** The outgoing song's own level through the blend (its fade, its stop), on its time line. */
    val outLevels: LevelCurve? = null,
    /** The incoming song's own level (its silent start, its quiet intro), on its time line. */
    val inLevels: LevelCurve? = null,
    /** What made the plan other than usual: what couldn't be read, what was held back, and why. */
    val notes: List<String> = emptyList(),
    /**
     * The outgoing song may be held up over the incoming one's quiet intro, which reaches its full
     * sound by the blend's end. False for an intro longer than that: the outgoing song fades out
     * over it, rather than playing on at full and dropping away to the intro alone.
     */
    val holdOut: Boolean = true,
)

/** A plain crossfade of [fadeMs], without the silence at either end. */
fun crossfadePlan(durationMs: Long, fadeMs: Long, ending: Ending?, opening: Opening?): MixPlan {
    val end = ending?.endMs?.coerceAtMost(durationMs) ?: durationMs
    val blend = min(fadeMs, end / 3)
    return MixPlan(mixAtMs = end - blend, outEndMs = end, inFromMs = opening?.startMs ?: 0L, blendMs = blend,
        outLevels = ending?.levels, inLevels = opening?.levels, notes = unread(ending, opening))
}

private fun unread(ending: Ending?, opening: Opening?): List<String> =
    listOfNotNull("ending not read".takeIf { ending == null }, "opening not read".takeIf { opening == null })

/** What the listener has asked of Automix in Settings; the defaults are Automix as it always was. */
data class AutomixOptions(
    /** A blend of about this long, in ms, kept to whole bars; null lets the two songs decide. */
    val lengthMs: Long? = null,
    /** How far apart two tempos may be and still be kept in step, 0.08 for 8 %. */
    val tempoStretch: Double = 0.08,
    /** Blend in full even where the reading is unsure: keys that clash, a beat that isn't clear. */
    val alwaysMix: Boolean = false,
)

/**
 * [beat] as a pulse of about [periodMs]: a song read at half or double another's tempo (a
 * half-time feel, a beat heard in its hi-hats) is in step with it every other beat, so its
 * beat is halved or doubled to the nearer of the two. Its bars stay where they were.
 */
fun samePulse(beat: Beat, periodMs: Double): Beat {
    val k = listOf(0.5, 1.0, 2.0).minBy { abs(ln(beat.periodMs * it / periodMs)) }
    if (k == 1.0) return beat
    // Halved, a bar holds twice the beats; doubled, half as many (pairs at least).
    val groups = if (k < 1) beat.groupBeats * 2 else max(1, beat.groupBeats / 2)
    return beat.copy(periodMs = beat.periodMs * k, groupBeats = if (beat.downbeatMs != null) groups.coerceIn(2, 4) else 1)
}

/**
 * Automix: a blend shaped by the two songs.
 *
 * A song that fades out is blended across its fade; one that stops dead gets
 * a short blend just before the stop, longer when the next song eases in.
 * When the outgoing beat is clear the blend starts on a beat and lasts whole
 * bars, and when both songs have a clear beat at nearly the same tempo (or at
 * half or double it) the incoming song is kept in step with the outgoing one,
 * cued on a beat of its own. Two clear beats that can't be kept in step get a
 * short blend rather than a long one out of time. The bass is traded over
 * between two kicks rather than doubled. [options] can fix the length, narrow
 * the tempo match, or have it blend in full where the reading is unsure.
 */
fun automixPlan(durationMs: Long, ending: Ending?, opening: Opening?, options: AutomixOptions = AutomixOptions()): MixPlan {
    val notes = ArrayList(unread(ending, opening))
    val end = ending?.endMs?.coerceAtMost(durationMs) ?: durationMs
    val outro = ending?.outroLengthMs ?: 0L
    val fixed = options.lengthMs?.coerceIn(MIN_BLEND_MS, MAX_AUTOMIX_MS + 4_000)
    var blend = when {
        fixed != null -> fixed
        ending == null -> DEFAULT_AUTOMIX_MS
        outro >= FADE_OUT_MS -> outro.coerceIn(MIN_AUTOMIX_MS, MAX_AUTOMIX_MS)
        opening?.quietIntro == true -> EASED_AUTOMIX_MS
        else -> HARD_STOP_AUTOMIX_MS
    }
    if (ending?.tailToMs != null) notes += "quiet tail after the music left out (to ${ending.tailToMs} ms)"
    // Intro over outro: the next song's quiet intro runs under the end of this one, so its full
    // sound arrives a beat before this one finishes. Longer over a fade-out than over a song that
    // stops dead.
    val introLength = opening?.bodyAtMs?.let { it - opening.startMs }
    val introOver = fixed == null && ending != null && introLength != null && introLength >= MIN_AUTOMIX_MS / 2
    if (introOver) {
        val lead = ending?.beat?.periodMs?.roundToLong() ?: INTRO_LEAD_MS
        blend = (introLength!! + lead).coerceAtMost(if (outro >= FADE_OUT_MS) MAX_AUTOMIX_MS + 4_000 else INTRO_OVER_STOP_MS + lead)
    }
    // A beat that's there but not clear counts only when asked to mix whatever the reading.
    fun usable(b: Beat?) = b?.takeIf { it.sure || (options.alwaysMix && it.confidence >= UNSURE_BEAT) }
    val outBeat = usable(ending?.beat)
    // A beat read from a quiet intro alone (too little of the body read) is a little off, and
    // drifts a bar out over a long intro: the songs aren't kept in step by it.
    val inRead = usable(opening?.beat)?.takeUnless { opening?.beatOfIntro == true }
    if (opening?.beatOfIntro == true && opening.beat != null) notes += "incoming beat read from its intro alone: not matched"
    val inBeat = inRead?.let { b -> if (outBeat == null) b else samePulse(b, outBeat.periodMs) }
    if (inRead != null && inBeat != null && inBeat.periodMs != inRead.periodMs) {
        notes += "incoming beat taken at %s its read tempo (%.1f → %.1f BPM)".format(if (inBeat.periodMs < inRead.periodMs) "double" else "half", inRead.bpm, inBeat.bpm)
    }
    var mixAt = end - blend
    var beatMs: Double? = null
    if (outBeat != null) {
        val bar = outBeat.periodMs * 4
        blend = if (fixed != null) {
            // The length asked for, to the nearest whole bar.
            (Math.round(fixed / bar).coerceAtLeast(1) * bar).roundToLong().coerceIn(MIN_BLEND_MS, MAX_AUTOMIX_MS + 4_000)
        } else if (introOver) {
            // As long as the intro needs: the bar line at or before it starts the blend.
            blend
        } else {

            // Whole bars of four: one, two, four or eight, whichever is nearest.
            val bars = listOf(1, 2, 4, 8).minBy { abs(ln(it * bar / blend)) }
            (bars * bar).roundToLong().coerceIn(MIN_AUTOMIX_MS / 2, MAX_AUTOMIX_MS + 2_000)
        }
        // On the one of a bar where the bars are known, so the blend runs bar line to bar line;
        // under an intro, at or before the length it needs, so its full sound still lands in time.
        mixAt = if (introOver) outBeat.groupAtOrBefore(end - blend) else outBeat.groupNearest(end - blend)
        if (mixAt > end - MIN_BLEND_MS) mixAt -= (outBeat.periodMs * outBeat.groupBeats).roundToLong()
        blend = if (introOver) end - mixAt else min(blend, end - mixAt)
        if (inBeat != null && abs(inBeat.periodMs / outBeat.periodMs - 1) <= options.tempoStretch) beatMs = outBeat.periodMs
        else if (inBeat != null) notes += "tempos %.1f and %.1f BPM too far apart to match".format(outBeat.bpm, inBeat.bpm)
    } else if (ending?.beat != null) {
        notes += "outgoing beat unsure (%.2f)".format(ending.beat.confidence)
    }
    // Over a fade-out, from where it begins (on a bar line at or before it, where the bars are
    // known), so the next song is coming in as this one starts to go, not once it's half gone.
    if (fixed == null && !introOver && outro >= FADE_OUT_MS && ending != null) {
        val from = outBeat?.groupAtOrBefore(ending.outroMs) ?: ending.outroMs
        mixAt = max(from, end - MAX_FADE_BLEND_MS)
        if (outBeat != null && mixAt != from) mixAt = outBeat.groupAtOrAfter(mixAt)
        blend = end - mixAt
    }
    // Two clear beats that can't be kept in step: a long overlap is two drummers out of time.
    // A short blend instead, unless one side is quiet anyway (a fade-out, a quiet intro) or a
    // length was asked for.
    val bothClear = ending?.beat?.sure == true && opening?.beat?.sure == true
    if (beatMs == null && bothClear && outro < FADE_OUT_MS && opening?.quietIntro != true && fixed == null &&
        !options.alwaysMix && blend > UNMATCHED_BLEND_MS) {
        blend = UNMATCHED_BLEND_MS
        mixAt = outBeat?.groupNearest(end - blend) ?: (end - blend)
        if (mixAt > end - MIN_BLEND_MS) mixAt = end - blend
        blend = min(blend, end - mixAt)
        notes += "beats out of step: short blend"
    }
    // Two keys that clash can't overlap long without sounding wrong: a short blend, unless asked to mix anyway.
    val clash = ending?.key != null && opening?.key != null && ending.key.distance(opening.key) > 1 &&
        minOf(ending.key.confidence, opening.key.confidence) > KEY_SURE
    if (clash && outro < FADE_OUT_MS && !options.alwaysMix) {
        val bar = outBeat?.periodMs?.times(4)
        blend = minOf(blend, bar?.let { (it * 2).roundToLong() } ?: CLASH_BLEND_MS)
        mixAt = (outBeat?.groupNearest(end - blend) ?: (end - blend)).coerceAtMost(end - MIN_BLEND_MS)
        notes += "keys clash (${ending.key.camelot} → ${opening.key.camelot}): short blend"
    }
    mixAt = mixAt.coerceIn(end / 2, end - MIN_BLEND_MS)
    blend = (end - mixAt).coerceAtMost(blend).coerceAtLeast(MIN_BLEND_MS)
    // Never over the last words: the blend starts a bar (or a breath) after the singing ends,
    // on a bar line, so the next song comes in over the band playing out, not over the vocals.
    val vocals = ending?.vocalsEndMs
    if (vocals != null && vocals + VOCAL_MARGIN_MS > mixAt) {
        val margin = outBeat?.let { (it.periodMs * 4).roundToLong() } ?: VOCAL_MARGIN_MS
        val after = vocals + margin
        val onBar = outBeat?.groupAtOrAfter(after) ?: after
        // A bar after, else a beat after, else a breath after: the first that leaves a blend worth having.
        val onBeat = outBeat?.atOrAfter(vocals + outBeat.periodMs.roundToLong())
        mixAt = listOfNotNull(onBar, onBeat, vocals + VOCAL_MARGIN_MS / 3).firstOrNull { end - it >= MIN_BLEND_MS }
            ?: (end - MIN_BLEND_MS)
        blend = (end - mixAt).coerceAtMost(blend).coerceAtLeast(MIN_BLEND_MS)
        notes += "waits for the vocals to end ($vocals ms)"
    }
    // Both songs' bars known: bar on bar (or pair on pair), the incoming song cued to the one of its first bar.
    val align = if (beatMs != null && outBeat?.downbeatMs != null && inBeat?.downbeatMs != null &&
        abs(mixAt - outBeat.groupNearest(mixAt)) <= 2) min(outBeat.groupBeats, inBeat.groupBeats) else 1
    val start = opening?.startMs ?: 0L
    // Kept in step, the incoming song is cued on a beat of its own (the one of its first bar where
    // the bars are known), so it comes in on the beat rather than being moved onto it as it plays.
    val inFrom = when {
        align > 1 -> inBeat!!.groupAtOrAfter(start, align)
        beatMs != null && inBeat != null -> inBeat.atOrAfter(start)
        else -> start
    }
    // Tempos close but not the same: the incoming song is played at the outgoing one's tempo.
    val speed = if (beatMs != null && inBeat != null) (outBeat!!.periodMs / inBeat.periodMs).toFloat() else 1f

    val level = if (ending?.levelDb != null && opening?.levelDb != null) (opening.levelDb - ending.levelDb).coerceIn(-MAX_LEVEL_DB, MAX_LEVEL_DB) else 0f
    // A quiet intro whose full sound comes well after the blend is over (20 s and more of it isn't
    // rare): the outgoing song isn't held up over it, as it is over one the blend covers.
    val introOutlasts = opening?.quietIntro == true &&
        (opening.bodyAtMs?.let { it > inFrom + blend / speed + INTRO_OUTLASTS_SLACK_MS } ?: true)
    if (introOutlasts) notes += "intro longer than the blend (full sound ${opening?.bodyAtMs?.let { "at $it ms" } ?: "not reached"}): the outgoing song fades out over it"
    val planned = MixPlan(
        mixAtMs = mixAt,
        outEndMs = end,
        inFromMs = inFrom,
        blendMs = blend,
        beatMs = beatMs,
        outBeatMs = mixAt,
        inBeatMs = if (align > 1) inFrom else inBeat?.atOrAfter(inFrom) ?: inFrom,
        // Under an intro that outlasts the blend there is no bass coming in to trade with: the
        // outgoing song's goes with the rest of it, rather than held whole to the end and dropped.
        bassSwap = !introOutlasts,
        inBeatPeriodMs = if (beatMs != null) inBeat?.periodMs else null,
        // Off never stretches: only tempos already alike are kept in step, at their own speed.
        outSpeed = if (abs(speed - 1f) < 0.004f || options.tempoStretch <= NO_STRETCH) 1f else speed,
        alignBeats = align,
        outFades = outro >= FADE_OUT_MS,
        inEases = opening?.quietIntro == true,
        levelDb = level,
        outLevels = ending?.levels,
        inLevels = opening?.levels,
        notes = notes,
        holdOut = !introOutlasts,
    )
    // The bass changes hands where the incoming song becomes the louder of the two (the middle
    // of an even blend; early over a fade-out, late under a quiet intro), in the half beat
    // between two kicks just before the bar line nearest it, so the kick on that bar line is the
    // incoming song's alone.
    val crossing = crossingPoint(planned, 1.0 / planned.outSpeed)
    val beatLength = outBeat?.periodMs
    val (swapAt, swapWidth) = if (beatLength == null) crossing to 0.25f else {
        val group = if (outBeat.downbeatMs != null) outBeat.groupBeats else 1
        // A bar line (or a beat, where the bars are short of room) inside the blend, a beat in at least.
        val first = mixAt + beatLength.roundToLong()
        val last = mixAt + blend - (beatLength / 2).roundToLong()
        val target = (mixAt + (blend * crossing).roundToLong()).coerceIn(first, last)
        val line = outBeat.groupNearest(target, group).takeIf { it in first..last }
            ?: outBeat.nearest(target).takeIf { it in first..last } ?: target
        // The outgoing song's last kick with its bass is the beat before that line. Kept in step,
        // the incoming song's next kick is on the line itself, and the swap fits in the half beat
        // between. Out of step, its kicks fall anywhere: the swap goes between the outgoing kick and
        // the first incoming one far enough after it, so the bass passes from one kick to the next
        // without a beat that has none or a kick heard from both.
        var lastOut = line - beatLength
        val inSpeed = 1.0 / planned.outSpeed
        var nextIn = if (beatMs == null && inBeat != null) {
            val from = inFrom + (lastOut + MIN_KICK_GAP_MS - mixAt) * inSpeed
            mixAt + (inBeat.atOrAfter(from.roundToLong()) - inFrom) / inSpeed
        } else line.toDouble()
        // Under a quiet intro the incoming song has no bass to take over until its body comes in:
        // never before then (read to within a hop or two, and its player may start a little late),
        // or a stretch has the bass of neither. Out of step, from the outgoing kick on or just after
        // its arrival.
        val bodyArrives = opening?.bodyAtMs?.takeIf { opening.quietIntro }?.let { mixAt + (it - inFrom) / inSpeed }
        var outOfStep = beatMs == null && inBeat != null
        if (bodyArrives != null && bodyArrives < mixAt + blend && (beatMs == null || nextIn < bodyArrives - SWAP_CLEAR_MS)) {
            val sure = bodyArrives + BODY_SLACK_MS
            lastOut = outBeat.atOrAfter(sure.roundToLong()).toDouble().let { if (it > sure) it - beatLength else it }
            nextIn = lastOut + beatLength
            outOfStep = true
        }
        // From just after the outgoing kick to just before the incoming one; the incoming player
        // only ever starts late, which moves its kick further from the swap, not onto it.
        val gap = (nextIn - lastOut).coerceIn(MIN_KICK_GAP_MS.toDouble(), beatLength * 1.5)
        val width = if (outOfStep) (gap - SWAP_CLEAR_MS).coerceIn(SWAP_CLEAR_MS / 2.0, beatLength / 2) else beatLength / 2
        val centre = if (outOfStep) lastOut + SWAP_CLEAR_MS / 2.0 + width / 2 else lastOut + beatLength / 2
        val w = (width / blend).toFloat().coerceIn(0.01f, 0.4f)
        ((centre - mixAt) / blend).toFloat().coerceIn(w / 2, 1f - w / 2) to w

    }
    return planned.copy(swapAt = swapAt, swapWidth = swapWidth)
}

/**
 * How far through [plan]'s blend the incoming song becomes the louder of the two, as heard: each
 * song's gain (see [mixGains]) times its own level, the incoming one at [inSpeed]. The middle when
 * neither song's level is known, or they never cross.
 */
internal fun crossingPoint(plan: MixPlan, inSpeed: Double): Float {
    if (plan.outLevels == null && plan.inLevels == null) return 0.5f
    for (i in 1..100) {
        val q = i / 100f
        val outMs = plan.mixAtMs + (plan.blendMs * q).roundToLong()
        val inMs = plan.inFromMs + (plan.blendMs * q * inSpeed).roundToLong()
        val (go, gi) = mixGains(plan, q, outMs, inMs)
        val heardOut = go * (plan.outLevels?.at(outMs) ?: 1f)
        val heardIn = gi * (plan.inLevels?.at(inMs) ?: 1f)
        if (heardIn >= heardOut) return q.coerceIn(0.1f, 0.9f)
    }
    return 0.5f
}

/**
 * What to set on each side at one moment of a blend: each song's bass (below the crossover) and
 * the rest of its sound, 0..1. The player's volume is the larger of the two, and the effects
 * (see [com.opentune.playback.dsp.BassSwap]) take each band down from there, so neither is ever
 * turned up: the bass passes from one song to the other whole, while the rest crosses evenly.
 */
data class BlendTargets(val outBass: Float, val outRest: Float, val inBass: Float, val inRest: Float) {
    val outVolume: Float get() = max(outBass, outRest)
    val inVolume: Float get() = max(inBass, inRest)
    /** The outgoing song's bass and rest against its volume, for its effects. */
    val outBands: Pair<Float, Float> get() = bands(outBass, outRest)
    val inBands: Pair<Float, Float> get() = bands(inBass, inRest)

    private fun bands(bass: Float, rest: Float): Pair<Float, Float> {
        val v = max(bass, rest)
        return if (v <= 1e-4f) 1f to 1f else (bass / v).coerceIn(0f, 1f) to (rest / v).coerceIn(0f, 1f)
    }
}

/**
 * The levels at [q] through [plan]'s blend, the outgoing song at [outMs] in itself and the incoming
 * one at [inMs]: the rest of each by [mixGains], kept safe by [guardGains] against the two players'
 * silence as it's decoded ([outSilentMs], [inSilentMs]); the bass of each by [bassGains], at the
 * songs' levelled level. Where the guard brings a song straight up, its bass comes with it.
 */
fun blendTargets(plan: MixPlan, q: Float, outMs: Long, inMs: Long, level: Boolean = true, urgent: Boolean = false,
                 outSilentMs: Long = 0L, inSilentMs: Long = 0L, outEnded: Boolean = false): BlendTargets {
    val (go, gi) = mixGains(plan, q, outMs, inMs, level, urgent)
    // Urgent, the outgoing song is already known to be silent for good: the next one comes up at once.
    val (ro, ri) = guardGains(go, gi, q, outSilentMs, inSilentMs, outEnded || (urgent && outSilentMs > 0),
        nearEnd = outMs >= plan.outEndMs - GUARD_NEAR_END_MS)
    if (!plan.bassSwap) return BlendTargets(ro, ro, ri, ri)
    val (to, ti) = if (level) levelTrims(plan.levelDb, q) else 1f to 1f
    // The swap is placed between two of the outgoing song's kicks, so it follows that song's own
    // place, not how far the blend has run (which starts a moment after the mix point).
    val atSong = if (outEnded) 1f else ((outMs - plan.mixAtMs).toFloat() / plan.blendMs.coerceAtLeast(1L)).coerceIn(0f, 1f)
    var (bo, bi) = bassGains(plan, atSong).let { (o, i) -> o * to to i * ti }
    if (ri > gi) { bi = max(bi, ri); bo = min(bo, ro) }
    if (ro > go) bo = max(bo, ro)
    return BlendTargets(bo, ro, bi, ri)
}

/**
 * How far to move the incoming song to put it in step with the outgoing one,
 * in ms between −beat/2 and +beat/2 (a bar, or a pair of beats, when the plan
 * keeps those in line). Zero for a plan without a beat.
 */
fun stepCorrection(plan: MixPlan, outPositionMs: Long, inPositionMs: Long): Long {
    val group = plan.alignBeats.coerceAtLeast(1)
    val outBeat = (plan.beatMs ?: return 0L) * group
    val inBeat = (plan.inBeatPeriodMs ?: plan.beatMs) * group
    // Where each song is within its own beat (or bar), 0..1; the incoming one is moved to match.
    val outPhase = ((outPositionMs - plan.outBeatMs) / outBeat).let { it - kotlin.math.floor(it) }
    val inPhase = ((inPositionMs - plan.inBeatMs) / inBeat).let { it - kotlin.math.floor(it) }
    var e = inPhase - outPhase
    if (e > 0.5) e -= 1.0
    if (e < -0.5) e += 1.0
    return (-e * inBeat).roundToLong()
}

/**
 * Gains for the outgoing and incoming songs at [p] of the way through a blend:
 * equal power, so the level holds. A song that [outFades] on its own is left at
 * full level for the first third and faded over the rest, so its fade isn't
 * doubled and it doesn't drop away before the next song is there. One that
 * [inEases] in (a quiet intro) is at its own level by 60 % of the way.
 */
fun blendGains(p: Float, outFades: Boolean = false, inEases: Boolean = false): Pair<Float, Float> {
    val q = p.coerceIn(0f, 1f)
    val qo = if (outFades) smoothstep(0.35f, 1f, q) else q
    // A quiet intro is soft already: it comes up to its own level over the first part of the blend.
    val qi = if (inEases) smoothstep(0f, 0.6f, q) else q
    return kotlin.math.cos(qo * Math.PI / 2).toFloat() to kotlin.math.sin(qi * Math.PI / 2).toFloat()
}

/**
 * The gains of the outgoing and incoming songs at [q] through [plan]'s blend, with the outgoing
 * song at [outMs] in itself and the incoming one at [inMs]: [blendGains]'s equal-power curves,
 * levelled by [levelTrims] when [level], then filled in. Where a song is quiet on its own (the
 * outgoing one's fade-out or stop, the incoming one's silent start or quiet intro), the other is
 * brought up, or kept up, by as much as keeps the two together at a song's full level. So the
 * sound never dips between the songs, as an equal-power blend over a fade-out did by 10 dB and
 * more. Never above a song's own (levelled) level, and the outgoing song is gone by the end.
 */
fun mixGains(plan: MixPlan, q: Float, outMs: Long, inMs: Long, level: Boolean = true, urgent: Boolean = false): Pair<Float, Float> {
    val p = q.coerceIn(0f, 1f)
    val (bo, bi) = blendGains(p, plan.outFades && !urgent, plan.inEases && !urgent)
    val (to, ti) = if (level) levelTrims(plan.levelDb, p) else 1f to 1f
    var go = bo * to
    var gi = bi * ti
    val lo = plan.outLevels?.let { outgoingLevel(plan, it, outMs) } ?: 1f
    val li = plan.inLevels?.at(inMs) ?: 1f
    fun heard() = (go * lo).let { it * it } + (gi * li).let { it * it }
    // The incoming song first: it's what the blend is heading to.
    if (heard() < 1f && li > 0.02f) gi = max(gi, min(ti, sqrt(max(0f, 1f - (go * lo).let { it * it })) / li))
    // Then the outgoing one, held up over a quiet intro (and let go of over the last stretch). Not
    // over an intro longer than the blend: held up to its end, the song then dropped away to the
    // intro alone, heard as one song stopping and the next fading in; it fades out over it instead.
    if (heard() < 1f && lo > 0.02f && (plan.holdOut || li < IN_SILENT_LEVEL)) {
        val hold = min(to, sqrt(max(0f, 1f - (gi * li).let { it * it })) / lo) * (1f - smoothstep(OUT_LET_GO, 1f, p))
        go = max(go, hold)
    }
    return go.coerceIn(0f, 1f) to gi.coerceIn(0f, 1f)
}

/**
 * The outgoing song's own level at [outMs] as the blend fills it in: the loudest it is from there
 * to [FILL_LOOK_AHEAD_MS] on, so a dip it comes back from isn't filled, against its level as the
 * blend starts, so an ending that is only a little quieter than the rest of the song (a softer
 * last chorus, a sparse outro) isn't taken for one going away: the next song came up to nearly
 * full at once over those. What's left is its fade or its stop.
 */
private fun outgoingLevel(plan: MixPlan, c: LevelCurve, outMs: Long): Float {
    val start = c.peak(plan.mixAtMs - FILL_LOOK_AHEAD_MS / 2, plan.mixAtMs + FILL_LOOK_AHEAD_MS / 2)
    val level = if (start <= 0.02f) c.peak(outMs, outMs + FILL_LOOK_AHEAD_MS) else c.peak(outMs, outMs + FILL_LOOK_AHEAD_MS) / start
    // Within [FILL_FROM] of where it started counts as all there. Near full, the power a blend
    // keeps up is all but the outgoing song's: half a decibel's wobble in it, filled in, took the
    // next song from 16 dB under to 7 dB under at a tenth of the way.
    return (level / FILL_FROM).coerceAtMost(1f)
}

/**
 * The planned gains [out] and [into] made safe against what the two players are giving right
 * now, their silence as it's heard ([outSilentMs], [inSilentMs]): once the outgoing song has
 * been silent for [GUARD_SILENT_MS] the incoming one is brought up, all the way by
 * [GUARD_FULL_MS] (at once once the outgoing song has ended); while the incoming one is silent
 * the outgoing one is kept up the same way, until the last stretch of the blend. So whatever the
 * reading missed (a silence it didn't know of, a song that couldn't be read at all) the two are
 * never quiet together, while a break in the music (a stop on the beat, a breath, a bar of
 * nothing) leaves the blend as planned. [nearEnd]: the outgoing song is at the end its reading
 * found, where a moment's silence is the end. [q] is how far through the blend.
 */
fun guardGains(out: Float, into: Float, q: Float, outSilentMs: Long, inSilentMs: Long, outEnded: Boolean, nearEnd: Boolean = false): Pair<Float, Float> {
    var o = out
    var i = into
    val outShare = if (outEnded) 1f else guardShare(outSilentMs, nearEnd)
    if (outShare > 0f) i = into + (1f - into) * outShare
    else if (q < OUT_LET_GO) {
        val inShare = guardShare(inSilentMs, false)
        o = out + (1f - out) * inShare
    }
    return o to i
}

/** How far the guard steps in for one side that has been silent [silentMs] as heard: 0 to 1. */
private fun guardShare(silentMs: Long, nearEnd: Boolean): Float =
    if (nearEnd) smoothstep(GUARD_END_SILENT_MS.toFloat(), GUARD_END_FULL_MS.toFloat(), silentMs.toFloat())
    else smoothstep(GUARD_SILENT_MS.toFloat(), GUARD_FULL_MS.toFloat(), silentMs.toFloat())

/**
 * The low band's gain (see [com.opentune.playback.dsp.BassSwap]) for the outgoing and incoming
 * songs at [q] through [plan]'s blend: the incoming song's bass held back until the swap, then
 * the two traded, equal power, over the swap's short window; untouched without a bass swap.
 */
fun bassGains(plan: MixPlan, q: Float): Pair<Float, Float> {
    if (!plan.bassSwap) return 1f to 1f
    val from = plan.swapAt - plan.swapWidth / 2
    val w = ((q - from) / plan.swapWidth.coerceAtLeast(1e-3f)).coerceIn(0f, 1f)
    return kotlin.math.cos(w * Math.PI / 2).toFloat() to kotlin.math.sin(w * Math.PI / 2).toFloat()
}

/**
 * Gain trims that level two songs [levelDb] apart through a blend, as factors for
 * the outgoing and incoming songs at [p]. Only ever down: a louder incoming song
 * comes in at the outgoing one's level and rises to its own by the end; a louder
 * outgoing one is brought down to the incoming one's as it goes.
 */
fun levelTrims(levelDb: Float, p: Float): Pair<Float, Float> {
    val q = p.coerceIn(0f, 1f)
    fun gain(db: Float) = 10.0.pow(db / 20.0).toFloat()
    return if (levelDb > 0f) 1f to gain(-levelDb * (1f - q)) else gain(levelDb * q) to 1f
}

private fun smoothstep(a: Float, b: Float, x: Float): Float {
    val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
    return t * t * (3 - 2 * t)
}

/** Root mean square of [x] around zero; for tests. */
internal fun rms(x: FloatArray): Float = sqrt(x.fold(0.0) { s, v -> s + v * v } / max(1, x.size)).toFloat()

/**
 * Silence this long on one side of a blend, as it's heard, and the other side starts to take
 * over, all of it by [GUARD_FULL_MS] (see [guardGains]). Longer than a break in the music: a stop
 * on the beat, a breath before the last chorus. It was 150 ms as decoded (and counted again each
 * time a buffer was handed back), so the next song came straight up over a song's every pause.
 * A beat's stop at 90 BPM is about 670 ms; the next song is all the way up by a second and a half.
 */
const val GUARD_SILENT_MS = 600L
const val GUARD_FULL_MS = 1_500L
/** Silent this long as heard, the outgoing song is over: the next one stays up for the rest of the blend. */
const val GUARD_GONE_MS = 2_500L
/** At the end its reading found, the outgoing song's silence is its end: stepped in for sooner. */
private const val GUARD_END_SILENT_MS = 150L
private const val GUARD_END_FULL_MS = 400L
/** That end, give or take this. */
private const val GUARD_NEAR_END_MS = 700L
/**
 * The outgoing song's level is judged over this far ahead of each moment: a dip it comes back
 * from (a break, a stop on the beat) isn't its fade or its end, and isn't filled by the next song.
 */
private const val FILL_LOOK_AHEAD_MS = 2_500L
/** Under this (about -30 dB against its body), the incoming song is silent rather than quiet. */
private const val IN_SILENT_LEVEL = 0.03f
/** The outgoing song within 1.5 dB of where the blend started counts as all there (see [outgoingLevel]). */
private const val FILL_FROM = 0.84f
/** An incoming kick this soon after an outgoing one is too close to swap between: the next one is taken. */
private const val MIN_KICK_GAP_MS = 90L
/** Where an incoming song's body is read to come in, give or take this. */
private const val BODY_SLACK_MS = 100.0
/** A swap starts this long after the outgoing kick, and ends at least about as long before the incoming one. */

private const val SWAP_CLEAR_MS = 60L

/** From here to the end of a blend the outgoing song is let go of, whatever else. */

private const val OUT_LET_GO = 0.97f

/** A fade starts where it's this far under the song's body, over a couple of seconds. */
private const val FADE_STARTS_DB = 1.5f
/** The longest blend over a fade-out. */
private const val MAX_FADE_BLEND_MS = 20_000L
/** An intro's full sound lands this long before the end, where there's no beat to count one by. */
private const val INTRO_LEAD_MS = 500L

/** Two clear beats out of step blend for no longer than this. */
private const val UNMATCHED_BLEND_MS = 2_500L
/** A tail this far under the song's body is not the song: applause, a room, hiss. */
private const val TAIL_BELOW_DB = 20f
/** A tail lasts at least this long... */
private const val MIN_TAIL_MS = 1_200.0
/** ...and the music falls to it from near its body within this. */
private const val TAIL_DROP_MS = 900.0
/** A beat read from less of a song's body than this is no surer than one read over its intro. */
private const val MIN_BEAT_READ_MS = 6_000L
/** The body's level is read from at least this many hops of it (a second). */
private const val MIN_BODY_HOPS = 100


private const val MIN_BPM = 70.0
private const val MAX_BPM = 180.0
private const val LEAN_BPM = 120.0
private const val LEAN_OCTAVES = 1.0
private const val SILENCE_BELOW_DB = 32f
private const val OUTRO_BELOW_DB = 6f
private const val QUIET_INTRO_DB = 7f
private const val END_MARGIN_MS = 150L
private const val START_MARGIN_MS = 30L
private const val INTRO_SPAN_MS = 5_000L
private const val BEAT_SPAN_MS = 20_000L
/** An outro at least this long is a fade-out to blend across. */
private const val FADE_OUT_MS = 2_500L
private const val MIN_AUTOMIX_MS = 4_000L
private const val MAX_AUTOMIX_MS = 12_000L
private const val DEFAULT_AUTOMIX_MS = 6_000L
private const val EASED_AUTOMIX_MS = 6_000L
private const val HARD_STOP_AUTOMIX_MS = 3_500L
private const val MIN_BLEND_MS = 1_500L
/** A tempo match this narrow or less stretches nothing (Tempo match off). */
private const val NO_STRETCH = 0.004
/** With Always mix, a beat this clear is used even though it isn't [Beat.SURE]. */
private const val UNSURE_BEAT = 1.4f
private const val KEY_SURE = 0.02f
private const val CLASH_BLEND_MS = 2_500L
/** The one of a bar must hit this much harder than any other beat of it to be called. */
private const val DOWNBEAT_SURE = 1.15
/** Bars needed to tell where they start. */
private const val MIN_BARS = 3
/** Songs further apart than this are levelled only this far. */
private const val MAX_LEVEL_DB = 9f
/** The voice band's share must rise and fall by this much for the vocals to be told apart. */
private const val VOCAL_SPREAD_DB = 2.5f
/** Singing lasts at least this long; a shorter rise is a fill, not a voice. */
private const val VOCAL_HOLD_MS = 1_500.0
/** A breath after the last words, where there's no beat to count a bar by. */
private const val VOCAL_MARGIN_MS = 1_500L
/** An intro has reached the song's body when it's within this of its level. */
private const val BODY_REACHED_DB = 3f
/** The longest intro laid over a song that stops dead. */
private const val INTRO_OVER_STOP_MS = 8_000L
/** An intro whose full sound comes more than this after the blend's end outlasts it. */
private const val INTRO_OUTLASTS_SLACK_MS = 1_500L


// ---- Key -------------------------------------------------------------------------

/** A musical key: [tonic] 0 (C) to 11 (B), major or minor, and how clearly the music says it. */
data class Key(val tonic: Int, val minor: Boolean, val confidence: Float) {
    /** The Camelot wheel's name for it, as DJs mark keys: "8B" is C major, "8A" A minor. */
    val camelot: String get() = "${camelotNumber}${if (minor) "A" else "B"}"
    val camelotNumber: Int get() {
        val major = if (minor) (tonic + 3) % 12 else tonic
        return ((major * 7) % 12 + 7) % 12 + 1
    }
    val name: String get() = NOTES[tonic] + if (minor) " minor" else " major"

    /**
     * Steps between two keys round the Camelot wheel: 0 the same key or its relative,
     * 1 a neighbour; those blend without clashing. More is a clash.
     */
    fun distance(other: Key): Int {
        val d = kotlin.math.abs(camelotNumber - other.camelotNumber).let { minOf(it, 12 - it) }
        return if (minor == other.minor) d else if (d == 0) 0 else d + 1
    }

    companion object {
        private val NOTES = listOf("C", "D\u266d", "D", "E\u266d", "E", "F", "F\u266f", "G", "A\u266d", "A", "B\u266d", "B")
    }
}

// Krumhansl and Kessler's key profiles: how much each step of the scale is heard in music in that key.
private val MAJOR_PROFILE = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
private val MINOR_PROFILE = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

/** The key whose profile best matches [chroma] (12 pitch-class weights, C first); null when it's unclear. */
fun estimateKey(chroma: FloatArray?): Key? {
    if (chroma == null || chroma.size != 12 || chroma.all { it <= 0f }) return null
    var best = -2.0; var second = -2.0; var bestTonic = 0; var bestMinor = false
    for (minor in listOf(false, true)) {
        val profile = if (minor) MINOR_PROFILE else MAJOR_PROFILE
        for (tonic in 0 until 12) {
            val r = correlation(DoubleArray(12) { chroma[(it + tonic) % 12].toDouble() }, profile)
            if (r > best) { second = best; best = r; bestTonic = tonic; bestMinor = minor } else if (r > second) second = r
        }
    }
    if (best < 0.5) return null
    return Key(bestTonic, bestMinor, (best - second).toFloat())
}

private fun correlation(a: DoubleArray, b: DoubleArray): Double {
    val ma = a.average(); val mb = b.average()
    var num = 0.0; var da = 0.0; var db = 0.0
    for (i in a.indices) { val x = a[i] - ma; val y = b[i] - mb; num += x * y; da += x * x; db += y * y }
    return if (da <= 0 || db <= 0) 0.0 else num / sqrt(da * db)
}

/**
 * How much of each of the 12 pitch classes [samples] (mono, at [rate] Hz) holds:
 * short-time spectra (4096-point FFT, half overlapping), each bin from about 55 Hz
 * to 1.8 kHz given to the note it's nearest, its weight compressed so loud
 * moments don't swamp the rest. C first.
 */
fun chroma(samples: FloatArray, count: Int, rate: Int): FloatArray? {
    val n = 4096
    if (count < n * 4 || rate <= 0) return null
    val out = DoubleArray(12)
    val window = DoubleArray(n) { 0.5 - 0.5 * kotlin.math.cos(2 * PI * it / (n - 1)) }
    val re = DoubleArray(n); val im = DoubleArray(n)
    // The note each useful bin belongs to, worked out once.
    val lo = (55.0 * n / rate).toInt().coerceAtLeast(1)
    val hi = (1_800.0 * n / rate).toInt().coerceAtMost(n / 2 - 1)
    val noteOf = IntArray(hi + 1) { k ->
        if (k < lo) -1 else {
            val f = k.toDouble() * rate / n
            val midi = 69 + 12 * log2(f / 440.0)
            ((Math.round(midi).toInt() % 12) + 12) % 12
        }
    }
    var start = 0
    while (start + n <= count) {
        for (i in 0 until n) { re[i] = samples[start + i] * window[i]; im[i] = 0.0 }
        fft(re, im)
        for (k in lo..hi) {
            val mag = sqrt(re[k] * re[k] + im[k] * im[k])
            out[noteOf[k]] += sqrt(mag)
        }
        start += n / 2
    }
    val top = out.maxOrNull() ?: return null
    if (top <= 0) return null
    return FloatArray(12) { (out[it] / top).toFloat() }
}

/** In-place radix-2 FFT; [re].size a power of two. */
private fun fft(re: DoubleArray, im: DoubleArray) {
    val n = re.size
    var j = 0
    for (i in 1 until n) {
        var bit = n shr 1
        while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
        j = j xor bit
        if (i < j) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t }
    }
    var len = 2
    while (len <= n) {
        val ang = -2 * PI / len
        val wr = kotlin.math.cos(ang); val wi = kotlin.math.sin(ang)
        var i = 0
        while (i < n) {
            var cr = 1.0; var ci = 0.0
            for (k in 0 until len / 2) {
                val ar = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                val ai = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                re[i + k + len / 2] = re[i + k] - ar; im[i + k + len / 2] = im[i + k] - ai
                re[i + k] += ar; im[i + k] += ai
                val nr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = nr
            }
            i += len
        }
        len = len shl 1
    }
}
