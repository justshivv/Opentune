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
 * an iterative transform over preallocated arrays. The work lands in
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

    /**
     * Stems that sound at this tier. On the low tier voice and sides
     * merge into the centre, so they are silence by construction:
     * no transform back, no overlap-add, no output work for them.
     */
    private fun activeStem(s: Int): Boolean =
        tier != StemTier.LOW || s == Stem.SUB.ordinal || s == Stem.CENTRE.ordinal

    private val hop = fftSize / 4
    private val window = FloatArray(fftSize)
    private val inRing = Array(2) { FloatArray(fftSize) }
    private var inAt = 0
    private var sinceHop = 0
    private var filled = 0L

    // Spectra: left, right, and one per stem per channel, reused.
    private val specL = FloatArray(fftSize * 2)
    private val specR = FloatArray(fftSize * 2)
    private val stemSpec = Array(stemCount) { Array(2) { FloatArray(fftSize * 2) } }
    private val masks = Array(stemCount) { FloatArray(fftSize / 2 + 1) }

    // Overlap-add tails and the window envelope they are divided by,
    // so the reconstruction is exact wherever the envelope stands.
    private val outRing = Array(stemCount) { Array(2) { FloatArray(fftSize) } }
    private val envelope = FloatArray(fftSize)
    private var outAt = 0

    private val twiddleCos = FloatArray(fftSize / 2)
    private val twiddleSin = FloatArray(fftSize / 2)
    private val bitReverse = IntArray(fftSize)

    init {
        for (i in 0 until fftSize) {
            // Hann, periodic: with a quarter-window hop the squared
            // windows sum flat, which the envelope division relies on.
            window[i] = (0.5 - 0.5 * cos(2 * PI * i / fftSize)).toFloat()
        }
        for (i in 0 until fftSize / 2) {
            twiddleCos[i] = cos(2 * PI * i / fftSize).toFloat()
            twiddleSin[i] = sin(2 * PI * i / fftSize).toFloat()
        }
        val bits = Integer.numberOfTrailingZeros(fftSize)
        for (i in 0 until fftSize) {
            bitReverse[i] = Integer.reverse(i) ushr (32 - bits)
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
        inAt = (inAt + 1) % fftSize
        filled++
        if (++sinceHop >= hop && filled >= fftSize) {
            sinceHop = 0
            analyse()
        }
        val env = envelope[outAt]
        for (s in 0 until stemCount) {
            if (!activeStem(s)) {
                out[s * 2] = 0f
                out[s * 2 + 1] = 0f
                continue
            }
            if (env > ENVELOPE_FLOOR) {
                out[s * 2] = outRing[s][0][outAt] / env
                out[s * 2 + 1] = outRing[s][1][outAt] / env
            } else {
                out[s * 2] = 0f
                out[s * 2 + 1] = 0f
            }
            outRing[s][0][outAt] = 0f
            outRing[s][1][outAt] = 0f
        }
        envelope[outAt] = 0f
        outAt = (outAt + 1) % fftSize
    }

    fun reset() {
        inRing.forEach { it.fill(0f) }
        outRing.forEach { stem -> stem.forEach { it.fill(0f) } }
        envelope.fill(0f)
        inAt = 0
        outAt = 0
        sinceHop = 0
        filled = 0
    }

    /** One window: transform, weigh the bins, share them out, overlap-add. */
    private fun analyse() {
        // The window ending at the newest sample, oldest first.
        for (i in 0 until fftSize) {
            val at = (inAt + i) % fftSize
            specL[i * 2] = inRing[0][at] * window[i]
            specL[i * 2 + 1] = 0f
            specR[i * 2] = inRing[1][at] * window[i]
            specR[i * 2 + 1] = 0f
        }
        fft(specL, inverse = false)
        fft(specR, inverse = false)
        weighBins()
        for (s in 0 until stemCount) {
            if (!activeStem(s)) {
                // Merged into the centre on this tier: its mask is
                // all zero, so its sound is silence and the transform
                // back is work nobody hears. Skip it, and the
                // overlap-add below skips it too.
                continue
            }
            for (bin in 0 until fftSize) {
                // Masks are real and mirrored, so each stem's spectrum
                // stays conjugate-symmetric and its sound stays real.
                val mask = masks[s][if (bin <= fftSize / 2) bin else fftSize - bin]
                stemSpec[s][0][bin * 2] = specL[bin * 2] * mask
                stemSpec[s][0][bin * 2 + 1] = specL[bin * 2 + 1] * mask
                stemSpec[s][1][bin * 2] = specR[bin * 2] * mask
                stemSpec[s][1][bin * 2 + 1] = specR[bin * 2 + 1] * mask
            }
            fft(stemSpec[s][0], inverse = true)
            fft(stemSpec[s][1], inverse = true)
        }
        // Overlap-add starting at the next sample to be heard: this
        // window's first sample leaves exactly one window after it
        // entered, which is the latency the caller is told.
        for (i in 0 until fftSize) {
            val at = (outAt + 1 + i) % fftSize
            val w = window[i]
            envelope[at] += w * w
            for (s in 0 until stemCount) {
                if (!activeStem(s)) continue
                outRing[s][0][at] += stemSpec[s][0][i * 2] * w
                outRing[s][1][at] += stemSpec[s][1][i * 2] * w
            }
        }
    }

    /**
     * The weights, bin by bin. A hierarchy of soft splits, each
     * dividing what the one before left, so the five always sum to
     * one: sub by frequency first, then centred against leaning by
     * pan and coherence, the leaning split by side, and the centred
     * split into voice band against the rest of the middle. On the
     * low tier the voice folds into the centre and the sides into
     * one another's keeping — fewer voices to place, same song when
     * summed.
     */
    private fun weighBins() {
        val binHz = sampleRate.toFloat() / fftSize
        for (bin in 0..fftSize / 2) {
            val freq = bin * binHz
            val lr = specL[bin * 2]
            val li = specL[bin * 2 + 1]
            val rr = specR[bin * 2]
            val ri = specR[bin * 2 + 1]
            val powerL = lr * lr + li * li
            val powerR = rr * rr + ri * ri
            val total = powerL + powerR
            // Where the bin leans, -1 hard left to 1 hard right, and
            // how alike the channels are there: a centred sound is
            // coherent and unleaning; a wide one is neither.
            val pan = if (total > EPSILON) (powerR - powerL) / total else 0f
            val coherence =
                if (total > EPSILON) {
                    val cross = lr * rr + li * ri
                    (2f * abs(cross) / total).coerceIn(0f, 1f)
                } else {
                    0f
                }
            val centred =
                ((1f - abs(pan) * 1.6f).coerceIn(0f, 1f) * (0.35f + 0.65f * coherence))
                    .coerceIn(0f, 1f)

            val sub = 1f - smoothStep(SUB_LOW_HZ, SUB_HIGH_HZ, freq)
            val rest = 1f - sub
            val middle = rest * centred
            val leaning = rest - middle
            val toRight = 0.5f + 0.5f * pan
            val voiceBand =
                smoothStep(VOICE_LOW_HZ, VOICE_LOW_FULL_HZ, freq) *
                        (1f - smoothStep(VOICE_HIGH_FULL_HZ, VOICE_HIGH_HZ, freq))
            var voice = middle * voiceBand
            var centre = middle - voice
            var leftStem = leaning * (1f - toRight)
            var rightStem = leaning * toRight
            if (tier == StemTier.LOW) {
                centre += voice
                voice = 0f
                centre += leftStem + rightStem
                leftStem = 0f
                rightStem = 0f
            }
            masks[Stem.SUB.ordinal][bin] = sub
            masks[Stem.VOICE.ordinal][bin] = voice
            masks[Stem.CENTRE.ordinal][bin] = centre
            masks[Stem.LEFT.ordinal][bin] = leftStem
            masks[Stem.RIGHT.ordinal][bin] = rightStem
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

    /** Iterative radix-2 transform in place, interleaved real/imaginary. */
    private fun fft(
        data: FloatArray,
        inverse: Boolean,
    ) {
        for (i in 0 until fftSize) {
            val j = bitReverse[i]
            if (j > i) {
                var tmp = data[i * 2]
                data[i * 2] = data[j * 2]
                data[j * 2] = tmp
                tmp = data[i * 2 + 1]
                data[i * 2 + 1] = data[j * 2 + 1]
                data[j * 2 + 1] = tmp
            }
        }
        var length = 2
        while (length <= fftSize) {
            val step = fftSize / length
            val half = length / 2
            for (base in 0 until fftSize step length) {
                for (k in 0 until half) {
                    val twiddle = k * step
                    val wr = twiddleCos[twiddle]
                    val wi = if (inverse) twiddleSin[twiddle] else -twiddleSin[twiddle]
                    val a = (base + k) * 2
                    val b = (base + k + half) * 2
                    val br = data[b] * wr - data[b + 1] * wi
                    val bi = data[b] * wi + data[b + 1] * wr
                    data[b] = data[a] - br
                    data[b + 1] = data[a + 1] - bi
                    data[a] += br
                    data[a + 1] += bi
                }
            }
            length *= 2
        }
        if (inverse) {
            val scale = 1f / fftSize
            for (i in data.indices) data[i] *= scale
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
