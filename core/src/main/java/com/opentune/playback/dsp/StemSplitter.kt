package com.opentune.playback.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** The stems a song is sorted into, in the order they are handed out. */
enum class Stem {
    SUB,
    VOICE,
    CENTRE,
    LEFT,
    RIGHT,
}

/** How much machine the stem room may spend. Chosen by device tier. */
enum class StemTier {
    /** Smaller window, two sounding voices, shorter tail. */
    LOW,

    /** Full window, five voices. */
    MEDIUM,

    /** Full window, five voices, longest tail. */
    HIGH,
}

/**
 * Sorting a finished stereo song back into stems by where each piece
 * of it sits, not by recognising instruments: every frequency bin of
 * every short window is weighed by how centred it is, how coherent
 * the two channels are there, and which band it falls in, and the
 * bin's energy is shared between the stems by those weights. The
 * sub is what lives under the crossover; the voice is what stands
 * centred in the voice band; the centre is the rest of the middle;
 * left and right are what leans to each side.
 *
 * The sharing is the honest part: the weights for one bin always sum
 * to one and every stem keeps the bin's original phase, so the stems
 * added back together are the song again, sample for sample (after
 * the window's latency) — nothing is invented and nothing is lost,
 * however the sorting judged. What it cannot do is separate two
 * sounds that share a bin and a place: a centred guitar and a
 * centred voice in the same band travel together. It is a mask, and
 * is presented as one.
 *
 * Streaming, one frame in and the stems out, delayed by one window
 * ([latencyFrames]) so each window is whole before it is judged.
 * Allocation-free after construction: fixed windows, fixed spectra,
 * transforms over preallocated arrays. The work lands in
 * a lump every hop (a quarter window); the average cost is bounded
 * by the tier — the low tier halves the window and merges voices —
 * and the caller that cannot afford the lump should not switch the
 * stem room on, which is a device-tier decision, not a surprise.
 */
internal class StemSplitter(
    private val sampleRate: Int,
    val tier: StemTier = StemTier.MEDIUM,
) {
    val stemCount: Int = Stem.entries.size

    /** Frames between a sample entering and its stems leaving. */
    val latencyFrames: Int get() = fftSize

    private val fftSize = if (tier == StemTier.LOW) 512 else 1024

    private val hop = fftSize / 4
    private val window = FloatArray(fftSize)
    private val inRing = Array(2) { FloatArray(fftSize) }
    private var inAt = 0
    private var sinceHop = 0
    private var filled = 0

    // One window's sound and spectrum. Left and right travel through
    // the transform together, as the real and imaginary half of one
    // signal: a mask is real and even, so it weighs both alike and
    // they come back apart. One transform does the work of two.
    private val soundL = FloatArray(fftSize)
    private val soundR = FloatArray(fftSize)
    private val specRe = FloatArray(fftSize)
    private val specIm = FloatArray(fftSize)
    private val workRe = FloatArray(fftSize)
    private val workIm = FloatArray(fftSize)
    private val stemL = FloatArray(fftSize)
    private val stemR = FloatArray(fftSize)

    /**
     * The stems transformed back; the centre is not among them. The
     * weights sum to one, so the centre is what the others leave of
     * the window, and costs a subtraction instead of a transform.
     */
    private val masked =
        if (tier == StemTier.LOW) {
            intArrayOf(Stem.SUB.ordinal)
        } else {
            intArrayOf(Stem.SUB.ordinal, Stem.VOICE.ordinal, Stem.LEFT.ordinal, Stem.RIGHT.ordinal)
        }
    private val masks = Array(stemCount) { FloatArray(fftSize / 2 + 1) }

    /** What a bin's frequency alone decides, worked out once. */
    private val subShare = FloatArray(fftSize / 2 + 1)
    private val voiceShare = FloatArray(fftSize / 2 + 1)

    // Overlap-add tails (left and right for each stem) and the window
    // envelope they are divided by, so the reconstruction is exact
    // wherever the envelope stands. Each starts at the next sample due.
    private val tails = Array(stemCount * 2) { FloatArray(fftSize) }
    private val envelope = FloatArray(fftSize)

    /** The hop being heard and the one after it, frame by frame, every stem's left and right. */
    private var heard = FloatArray(hop * stemCount * 2)
    private var next = FloatArray(hop * stemCount * 2)
    private var heardAt = 0

    // The first, second and third power of each quarter-turn's root.
    private val cos1 = FloatArray(fftSize / 4)
    private val sin1 = FloatArray(fftSize / 4)
    private val cos2 = FloatArray(fftSize / 4)
    private val sin2 = FloatArray(fftSize / 4)
    private val cos3 = FloatArray(fftSize / 4)
    private val sin3 = FloatArray(fftSize / 4)

    init {
        for (i in 0 until fftSize) {
            // Hann, periodic: with a quarter-window hop the squared
            // windows sum flat, which the envelope division relies on.
            window[i] = (0.5 - 0.5 * cos(2 * PI * i / fftSize)).toFloat()
        }
        for (i in 0 until fftSize / 4) {
            val turn = -2 * PI * i / fftSize
            cos1[i] = cos(turn).toFloat()
            sin1[i] = sin(turn).toFloat()
            cos2[i] = cos(2 * turn).toFloat()
            sin2[i] = sin(2 * turn).toFloat()
            cos3[i] = cos(3 * turn).toFloat()
            sin3[i] = sin(3 * turn).toFloat()
        }
        val binHz = sampleRate.toFloat() / fftSize
        for (bin in 0..fftSize / 2) {
            val freq = bin * binHz
            subShare[bin] = 1f - smoothStep(SUB_LOW_HZ, SUB_HIGH_HZ, freq)
            voiceShare[bin] =
                smoothStep(VOICE_LOW_HZ, VOICE_LOW_FULL_HZ, freq) *
                        (1f - smoothStep(VOICE_HIGH_FULL_HZ, VOICE_HIGH_HZ, freq))
        }
    }

    /**
     * One stereo frame in; [out] receives [stemCount] stereo stems,
     * stem-major (stem, then left, right), delayed [latencyFrames].
     * [out] must hold at least `stemCount * 2` floats and is the
     * caller's, reused every frame.
     */
    fun process(
        left: Float,
        right: Float,
        out: FloatArray,
    ) {
        inRing[0][inAt] = finite(left)
        inRing[1][inAt] = finite(right)
        if (++inAt == fftSize) inAt = 0
        if (filled < fftSize) filled++
        if (++sinceHop >= hop && filled == fftSize) {
            sinceHop = 0
            analyse()
        }
        // Copied by hand: ten floats are done before a library copy has started.
        val from = heardAt * stemCount * 2
        val frames = heard
        for (i in 0 until stemCount * 2) out[i] = frames[from + i]
        if (++heardAt == hop) {
            heardAt = 0
            heard = next
            next = frames
        }
    }

    fun reset() {
        inRing.forEach { it.fill(0f) }
        tails.forEach { it.fill(0f) }
        envelope.fill(0f)
        heard.fill(0f)
        next.fill(0f)
        heardAt = 0
        inAt = 0
        sinceHop = 0
        filled = 0
    }

    /** One window: transform, weigh the bins, share them out, overlap-add. */
    private fun analyse() {
        // The window ending at the newest sample, oldest first.
        unroll(inRing[0], soundL)
        unroll(inRing[1], soundR)
        soundL.copyInto(workRe)
        soundR.copyInto(workIm)
        transform(workRe, workIm, specRe, specIm)
        weighBins()
        for (s in masked) {
            // Mirrored bins share a weight, so both halves of the
            // signal stay real sounds. The scale undoes the transform's.
            val mask = masks[s]
            val scale = 1f / fftSize
            workRe[0] = specRe[0] * mask[0] * scale
            workIm[0] = specIm[0] * mask[0] * scale
            for (bin in 1..fftSize / 2) {
                val weight = mask[bin] * scale
                val mirror = fftSize - bin
                workRe[mirror] = specRe[mirror] * weight
                workIm[mirror] = specIm[mirror] * weight
                workRe[bin] = specRe[bin] * weight
                workIm[bin] = specIm[bin] * weight
            }
            // Real and imaginary trade places: the same transform, backwards.
            transform(workIm, workRe, stemR, stemL)
            layDown(stemL, tails[s * 2], soundL)
            layDown(stemR, tails[s * 2 + 1], soundR)
        }
        val centre = Stem.CENTRE.ordinal
        layDown(soundL, tails[centre * 2], null)
        layDown(soundR, tails[centre * 2 + 1], null)
        for (i in 0 until fftSize) envelope[i] += window[i] * window[i]
        // The hop that is now whole goes out as soon as the one being
        // heard ends: this window's first sample leaves exactly one
        // window after it entered, the latency the caller is told.
        val out = next
        val voices = stemCount * 2
        for (voice in 0 until voices) {
            val tail = tails[voice]
            for (i in 0 until hop) {
                val env = envelope[i]
                out[i * voices + voice] = if (env > ENVELOPE_FLOOR) tail[i] / env else 0f
            }
            advance(tail)
        }
        advance(envelope)
    }

    private fun unroll(
        ring: FloatArray,
        into: FloatArray,
    ) {
        ring.copyInto(into, 0, inAt, fftSize)
        ring.copyInto(into, fftSize - inAt, 0, inAt)
        for (i in 0 until fftSize) into[i] *= window[i]
    }

    /** Adds [sound] to its [tail], windowed, and takes it out of what is [left] for the centre. */
    private fun layDown(
        sound: FloatArray,
        tail: FloatArray,
        left: FloatArray?,
    ) {
        for (i in 0 until fftSize) tail[i] += sound[i] * window[i]
        if (left != null) for (i in 0 until fftSize) left[i] -= sound[i]
    }

    private fun advance(tail: FloatArray) {
        tail.copyInto(tail, 0, hop, fftSize)
        tail.fill(0f, fftSize - hop, fftSize)
    }

    /**
     * The weights, bin by bin. A hierarchy of soft splits, each
     * dividing what the one before left, so the five always sum to
     * one: sub by frequency first, then centred against leaning by
     * pan and coherence, the leaning split by side, and the centred
     * split into voice band against the rest of the middle. The
     * centre is that rest and is never written down (see [masked]).
     * On the low tier the voice and the sides stay in it too — fewer
     * voices to place, same song when summed.
     */
    private fun weighBins() {
        subShare.copyInto(masks[Stem.SUB.ordinal])
        if (tier == StemTier.LOW) return
        val voice = masks[Stem.VOICE.ordinal]
        val leftStem = masks[Stem.LEFT.ordinal]
        val rightStem = masks[Stem.RIGHT.ordinal]
        for (bin in 0..fftSize / 2) {
            // Left and right, told apart by their symmetry.
            val mirror = (fftSize - bin) and (fftSize - 1)
            val lr = 0.5f * (specRe[bin] + specRe[mirror])
            val li = 0.5f * (specIm[bin] - specIm[mirror])
            val rr = 0.5f * (specIm[bin] + specIm[mirror])
            val ri = 0.5f * (specRe[mirror] - specRe[bin])
            val powerL = lr * lr + li * li
            val powerR = rr * rr + ri * ri
            val total = powerL + powerR
            // Where the bin leans, -1 hard left to 1 hard right, and
            // how alike the channels are there: a centred sound is
            // coherent and unleaning; a wide one is neither.
            val pan = if (total > EPSILON) (powerR - powerL) / total else 0f
            val coherence =
                if (total > EPSILON) (2f * abs(lr * rr + li * ri) / total).coerceIn(0f, 1f) else 0f
            val centred =
                ((1f - abs(pan) * 1.6f).coerceIn(0f, 1f) * (0.35f + 0.65f * coherence))
                    .coerceIn(0f, 1f)
            val rest = 1f - subShare[bin]
            val middle = rest * centred
            val leaning = rest - middle
            val toRight = 0.5f + 0.5f * pan
            voice[bin] = middle * voiceShare[bin]
            leftStem[bin] = leaning * (1f - toRight)
            rightStem[bin] = leaning * toRight
        }
    }

    private fun smoothStep(
        edge0: Float,
        edge1: Float,
        x: Float,
    ): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * The spectrum of ([re], [im]) into ([outRe], [outIm]); the input
     * is used up as scratch. Four at a time, and in order without a
     * reshuffle: every pass reads one pair of arrays and writes the
     * other. Both window sizes take five passes, so the last one
     * always lands in the output.
     */
    private fun transform(
        re: FloatArray,
        im: FloatArray,
        outRe: FloatArray,
        outIm: FloatArray,
    ) {
        var fromRe = re
        var fromIm = im
        var toRe = outRe
        var toIm = outIm
        var stride = 1
        while (stride * 4 <= fftSize) {
            fourWay(stride, fromRe, fromIm, toRe, toIm)
            val spareRe = fromRe
            val spareIm = fromIm
            fromRe = toRe
            fromIm = toIm
            toRe = spareRe
            toIm = spareIm
            stride *= 4
        }
        if (stride < fftSize) {
            for (i in 0 until stride) {
                val ar = fromRe[i]
                val ai = fromIm[i]
                val br = fromRe[i + stride]
                val bi = fromIm[i + stride]
                toRe[i] = ar + br
                toIm[i] = ai + bi
                toRe[i + stride] = ar - br
                toIm[i + stride] = ai - bi
            }
        }
    }

    /** One pass of [transform]. */
    private fun fourWay(
        stride: Int,
        re: FloatArray,
        im: FloatArray,
        outRe: FloatArray,
        outIm: FloatArray,
    ) {
        val quarter = fftSize / 4
        var turn = 0
        while (turn < quarter) {
            val c1 = cos1[turn]
            val s1 = sin1[turn]
            val c2 = cos2[turn]
            val s2 = sin2[turn]
            val c3 = cos3[turn]
            val s3 = sin3[turn]
            val shift = turn * 3
            for (i in turn until turn + stride) {
                val r0 = re[i]
                val i0 = im[i]
                val r1 = re[i + quarter]
                val i1 = im[i + quarter]
                val r2 = re[i + 2 * quarter]
                val i2 = im[i + 2 * quarter]
                val r3 = re[i + 3 * quarter]
                val i3 = im[i + 3 * quarter]
                val evenSumR = r0 + r2
                val evenSumI = i0 + i2
                val evenDiffR = r0 - r2
                val evenDiffI = i0 - i2
                val oddSumR = r1 + r3
                val oddSumI = i1 + i3
                val oddDiffR = r1 - r3
                val oddDiffI = i1 - i3
                val to = i + shift
                outRe[to] = evenSumR + oddSumR
                outIm[to] = evenSumI + oddSumI
                var x = evenDiffR + oddDiffI
                var y = evenDiffI - oddDiffR
                outRe[to + stride] = c1 * x - s1 * y
                outIm[to + stride] = c1 * y + s1 * x
                x = evenSumR - oddSumR
                y = evenSumI - oddSumI
                outRe[to + 2 * stride] = c2 * x - s2 * y
                outIm[to + 2 * stride] = c2 * y + s2 * x
                x = evenDiffR - oddDiffI
                y = evenDiffI + oddDiffR
                outRe[to + 3 * stride] = c3 * x - s3 * y
                outIm[to + 3 * stride] = c3 * y + s3 * x
            }
            turn += stride
        }
    }

    private fun finite(x: Float): Float = if (x.isFinite()) x else 0f

    private companion object {
        const val EPSILON = 1e-12f
        const val ENVELOPE_FLOOR = 1e-4f
        const val SUB_LOW_HZ = 90f
        const val SUB_HIGH_HZ = 160f
        const val VOICE_LOW_HZ = 250f
        const val VOICE_LOW_FULL_HZ = 400f
        const val VOICE_HIGH_FULL_HZ = 3_000f
        const val VOICE_HIGH_HZ = 4_500f
    }
}

/** Root-mean-square of [samples] from [from], for tests and meters. */
internal fun rmsOf(
    samples: FloatArray,
    from: Int = 0,
): Float {
    if (from >= samples.size) return 0f
    var sum = 0.0
    for (i in from until samples.size) sum += samples[i] * samples[i]
    return sqrt(sum / (samples.size - from)).toFloat()
}
