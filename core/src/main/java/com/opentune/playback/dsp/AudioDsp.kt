package com.opentune.playback.dsp

import com.opentune.playback.BitPerfectUsb

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.opentune.data.settings.EQ_BANDS_HZ
import com.opentune.data.settings.EqualizerSettings
import com.opentune.data.settings.FilterType
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** One second-order IIR section, transposed direct form II, double precision state. */
class Biquad(
    private val b0: Double,
    private val b1: Double,
    private val b2: Double,
    private val a1: Double,
    private val a2: Double,
) {
    private var z1 = 0.0
    private var z2 = 0.0

    fun process(x: Double): Double {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }

    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }

    /**
     * Takes over [other]'s state, so a redesigned stage starts from the
     * sound as it stands instead of from silence (see [CrossfadeCascade]).
     */
    fun adoptStateFrom(other: Biquad) {
        z1 = other.z1
        z2 = other.z2
    }

    /** |H(f)| in dB, for tests and for drawing the curve. */
    fun magnitudeDb(freq: Double, sampleRate: Double): Double {
        val w = 2 * PI * freq / sampleRate
        val cw = cos(w); val sw = sin(w); val c2 = cos(2 * w); val s2 = sin(2 * w)
        val nr = b0 + b1 * cw + b2 * c2; val ni = -(b1 * sw + b2 * s2)
        val dr = 1 + a1 * cw + a2 * c2; val di = -(a1 * sw + a2 * s2)
        val mag = sqrt((nr * nr + ni * ni) / (dr * dr + di * di))
        return 20 * kotlin.math.log10(mag)
    }

    companion object {
        /** Coefficients from Robert Bristow-Johnson's Audio EQ Cookbook. */
        fun peaking(sampleRate: Double, freq: Double, q: Double, gainDb: Double): Biquad {
            val a = 10.0.pow(gainDb / 40)
            val w0 = 2 * PI * freq / sampleRate
            val alpha = sin(w0) / (2 * q)
            val cw = cos(w0)
            val a0 = 1 + alpha / a
            return Biquad((1 + alpha * a) / a0, -2 * cw / a0, (1 - alpha * a) / a0, -2 * cw / a0, (1 - alpha / a) / a0)
        }

        /** Second-order high-pass; [q] of 0.7071 is Butterworth. */
        fun highPass(sampleRate: Double, freq: Double, q: Double = 0.7071): Biquad {
            val w0 = 2 * PI * freq / sampleRate
            val cw = cos(w0)
            val alpha = sin(w0) / (2 * q)
            val a0 = 1 + alpha
            return Biquad((1 + cw) / 2 / a0, -(1 + cw) / a0, (1 + cw) / 2 / a0, -2 * cw / a0, (1 - alpha) / a0)
        }

        /** [q] of 1/√2 (the default) is a shelf slope of 1; AutoEq's shelves give their own. */
        fun lowShelf(sampleRate: Double, freq: Double, gainDb: Double, q: Double = SHELF_Q): Biquad = shelf(sampleRate, freq, gainDb, q, low = true)

        fun highShelf(sampleRate: Double, freq: Double, gainDb: Double, q: Double = SHELF_Q): Biquad = shelf(sampleRate, freq, gainDb, q, low = false)

        private const val SHELF_Q = 0.70710678

        private fun shelf(sampleRate: Double, freq: Double, gainDb: Double, q: Double, low: Boolean): Biquad {
            val a = 10.0.pow(gainDb / 40)
            val w0 = 2 * PI * freq / sampleRate
            val cw = cos(w0)
            val alpha = sin(w0) / (2 * q)
            val sa = 2 * sqrt(a) * alpha
            return if (low) {
                val a0 = (a + 1) + (a - 1) * cw + sa
                Biquad(
                    a * ((a + 1) - (a - 1) * cw + sa) / a0,
                    2 * a * ((a - 1) - (a + 1) * cw) / a0,
                    a * ((a + 1) - (a - 1) * cw - sa) / a0,
                    -2 * ((a - 1) + (a + 1) * cw) / a0,
                    ((a + 1) + (a - 1) * cw - sa) / a0,
                )
            } else {
                val a0 = (a + 1) - (a - 1) * cw + sa
                Biquad(
                    a * ((a + 1) + (a - 1) * cw + sa) / a0,
                    -2 * a * ((a - 1) + (a + 1) * cw) / a0,
                    a * ((a + 1) + (a - 1) * cw - sa) / a0,
                    2 * ((a - 1) - (a + 1) * cw) / a0,
                    ((a + 1) - (a - 1) * cw - sa) / a0,
                )
            }
        }
    }
}

/** Everything the processor applies, as one immutable snapshot. */
data class DspParams(
    val equalizer: EqualizerSettings = EqualizerSettings(),
    /** 0..1000 from the Remix sheet's bass boost. */
    val bassBoost: Int = 0,
    val spatial: Boolean = false,
    /** The "Clarity" curve: firmer bass, less mud, more presence and air. */
    val clarity: Boolean = false,
    /** A plain level change, never above 0 dB: the volume while bit-perfect. */
    val outputGainDb: Float = 0f,
    /** Seconds for 8D audio to circle the head once; 0 is off. */
    val eightDPeriod: Float = 0f,
    /** Seconds for one turn of 3D sound ([Space3D]), which takes over from 8D; 0 is off. */
    val spacePeriod: Float = 0f,
    /** The 3D room the music stands in ([RoomSim]); null is off. */
    val room: RoomParams? = null,
) {
    private val eqActive: Boolean
        get() = equalizer.enabled && (
                equalizer.bands.any { it != 0f } || equalizer.preampDb != 0f ||
                        equalizer.bassDb != 0f || equalizer.trebleDb != 0f || equalizer.balance != 0f
                )

    /** The headphone correction from AutoEq, when one is chosen; independent of [eqActive]. */
    private val headphone get() = equalizer.headphone?.takeIf { it.filters.isNotEmpty() }

    val isNeutral: Boolean get() = !eqActive && headphone == null && bassBoost == 0 && !spatial && !clarity && outputGainDb == 0f && eightDPeriod <= 0f && spacePeriod <= 0f && room == null

    /**
     * Whether anything in the chain can push a sample past full scale. Only
     * then does the lookahead limiter run; otherwise peaks are left exactly
     * as mastered, with no delay and no gain riding.
     */
    val canBoost: Boolean
        get() = spatial || clarity || bassBoost > 0 || eightDPeriod > 0f || spacePeriod > 0f || room != null || headphone?.filters?.any { it.gainDb > 0 } == true || (eqActive && (
                equalizer.preampDb > 0 || equalizer.bassDb > 0 || equalizer.trebleDb > 0 || equalizer.bands.any { it > 0 }
                ))

    /** The filter stages to run, given the sample rate. */
    fun stages(sampleRate: Int): List<() -> Biquad> {
        val fs = sampleRate.toDouble()
        val nyquistSafe = fs * 0.45
        val out = mutableListOf<() -> Biquad>()
        // The headphone correction first: it flattens the headphones, and the
        // listener's own EQ then shapes a neutral sound.
        headphone?.filters?.forEach { f ->
            val freq = f.freqHz.toDouble()
            if (freq <= 0 || freq >= nyquistSafe) return@forEach
            val q = f.q.toDouble().coerceAtLeast(0.1)
            val gain = f.gainDb.toDouble()
            val stage: () -> Biquad = when (f.type) {
                FilterType.PEAK -> { { Biquad.peaking(fs, freq, q, gain) } }
                FilterType.LOW_SHELF -> { { Biquad.lowShelf(fs, freq, gain, q) } }
                FilterType.HIGH_SHELF -> { { Biquad.highShelf(fs, freq, gain, q) } }
            }
            out.add(stage)
        }
        if (eqActive) {
            equalizer.bands.forEachIndexed { i, gain ->
                val f = EQ_BANDS_HZ.getOrNull(i)?.toDouble() ?: return@forEachIndexed
                if (gain != 0f && f < nyquistSafe) out += { Biquad.peaking(fs, f, BAND_Q, gain.toDouble()) }
            }
            if (equalizer.bassDb != 0f) out += { Biquad.lowShelf(fs, 120.0, equalizer.bassDb.toDouble()) }
            if (equalizer.trebleDb != 0f && 8_000.0 < nyquistSafe) out += { Biquad.highShelf(fs, 8_000.0, equalizer.trebleDb.toDouble()) }
        }
        if (bassBoost > 0) out += { Biquad.lowShelf(fs, 100.0, bassBoost / 1000.0 * MAX_BASS_BOOST_DB) }
        if (clarity) {
            // Cut rumble below hearing, firm up the bass, clear low-mid mud,
            // lift the presence band and the air above 10 kHz. Tuned so that,
            // with its headroom, music plays as loud as with Clarity off
            // (within half a dB, K-weighted, on pink and darker noise); the
            // earlier, stronger curve played 1-2 dB quieter.
            out += { Biquad.highPass(fs, 24.0) }
            out += { Biquad.peaking(fs, 72.0, 0.80, 2.4) }
            out += { Biquad.peaking(fs, 280.0, 1.0, -1.8) }
            if (3_400.0 < nyquistSafe) out += { Biquad.peaking(fs, 3_400.0, 0.90, 2.6) }
            if (10_500.0 < nyquistSafe) out += { Biquad.highShelf(fs, 10_500.0, 3.2) }
        }
        return out
    }

    /**
     * The input gain: the user's preamp, less automatic headroom for the
     * boosts in the chain. Headroom used to equal the largest single
     * boost, which made every boosted preset quieter by that much even
     * though peaks rarely sit in the boosted band at full scale. Now
     * the boosts are stacked the way bands actually add — power-summed,
     * so neighbouring boosts count for more than one alone but never
     * for their arithmetic sum, and weighted down with frequency,
     * where music carries less energy — and the lookahead limiter
     * absorbs the first [LIMITER_ROOM_DB] of it, which it does
     * transparently on peaks. Only boost beyond that room is paid for
     * in preamp. Cuts pay nothing, as before.
     */
    val preampGain: Float
        get() {
            var stackedSquares = 0f
            if (eqActive) {
                equalizer.bands.forEachIndexed { i, gain ->
                    if (gain > 0f) {
                        val weighted = gain * bandWeight(EQ_BANDS_HZ.getOrNull(i) ?: 1_000f)
                        stackedSquares += weighted * weighted
                    }
                }
                if (equalizer.bassDb > 0f) stackedSquares += equalizer.bassDb * equalizer.bassDb
                if (equalizer.trebleDb > 0f) {
                    val weighted = equalizer.trebleDb * TREBLE_WEIGHT
                    stackedSquares += weighted * weighted
                }
            }
            val bassBoostDb = (bassBoost / 1000.0 * MAX_BASS_BOOST_DB).toFloat()
            if (bassBoostDb > 0f) stackedSquares += bassBoostDb * bassBoostDb
            val stacked = sqrt(stackedSquares)
            // Clarity's headroom is its own tuned figure, already net of
            // what limiting absorbs, so its loudness stands as measured.
            val headroom = maxOf(
                (stacked - LIMITER_ROOM_DB).coerceAtLeast(0f),
                if (clarity) CLARITY_HEADROOM_DB else 0f,
            )
            // AutoEq's preamp already makes room for its own boosts.
            val user = (if (eqActive) equalizer.preampDb else 0f) + (headphone?.preampDb?.coerceAtMost(0f) ?: 0f)
            if (outputGainDb <= BitPerfectUsb.SILENT_DB) return 0f
            return dbToGain(user - headroom + outputGainDb.coerceAtMost(0f))
        }

    /** How much a boost at [freqHz] counts toward stacked headroom. */
    private fun bandWeight(freqHz: Float): Float = when {
        freqHz <= 500f -> 1f
        freqHz >= 16_000f -> TREBLE_WEIGHT
        else -> 1f - (1f - TREBLE_WEIGHT) * (log2(freqHz / 500f) / 5f)
    }
    val balance: Float get() = if (equalizer.enabled) equalizer.balance.coerceIn(-1f, 1f) else 0f

    companion object {
        /** √2: neighbouring 2/3-octave bands overlap at about -3 dB. */
        const val BAND_Q = 1.4142
        const val CLARITY_HEADROOM_DB = 1.0f
        const val MAX_BASS_BOOST_DB = 12.0
        /** Boost the lookahead limiter absorbs on peaks before headroom pays. */
        const val LIMITER_ROOM_DB = 3f
        /** A treble boost's weight in stacked headroom; music is darker up there. */
        const val TREBLE_WEIGHT = 0.7f
    }
}

fun dbToGain(db: Float): Float = 10f.pow(db / 20f)

/**
 * The app's audio chain, inserted ahead of ExoPlayer's own speed/pitch
 * processing: preamp, equalizer bands, tone shelves, bass boost, stereo
 * widening and balance, then a lookahead limiter only when one of those can
 * boost. With everything off it copies samples through untouched, so the
 * default path is bit-identical to the decoder's output. Loudness
 * normalization isn't here: it's one fixed gain per track from YouTube's own
 * measurement, applied by the service.
 *
 * [params] is swapped from the main thread; the filters are rebuilt on the
 * audio thread the next time a buffer arrives.
 */
@OptIn(UnstableApi::class)
class DspAudioProcessor : BaseAudioProcessor() {
    @Volatile
    var params: DspParams = DspParams()

    /**
     * The bass's level, set by a mix while one song blends into the next, so the two basslines
     * and kick drums are traded over rather than heard on top of each other (see [BassSwap]):
     * 1 leaves the sound untouched, 0 takes the bass away. It glides to each new value.
     */
    @Volatile
    var bassGain: Float = 1f

    /** The level of the rest of the sound, above the bass, while a mix trades the bass over; 1 untouched. */
    @Volatile
    var restGain: Float = 1f

    private var bass: BassSwap? = null

    /** The sound is whole and no swap is fading in or out: the samples needn't come through here for it. */
    val bassIdle: Boolean get() = bassGain >= 0.999f && restGain >= 0.999f && (bass?.idle ?: true)

    /**
     * The one orbit both modes turn on: where the sound stands around
     * the head, in radians, unwrapped — 0 in front, a quarter turn at
     * the right ear — and the 3D circle's slow tip beside it, turning
     * once per three turns. One integrator advances them, once per
     * frame, whichever mode is on, so switching between 8D and 3D
     * (or changing speed) keeps the sound travelling from where it
     * is instead of jumping to wherever a second integrator had
     * wandered.
     *
     * Before each buffer the sink hands over where in the song it
     * starts ([bufferSongUs], -1 when that isn't known yet). From
     * that, one anchor is published per buffer — song position,
     * phase there, period, and how fast the song position itself is
     * advancing — and a picture of the orbit reads the phase at the
     * position being heard from that single anchor. No ring of
     * stamps, no correction loop: while period and rate hold, the
     * anchor extrapolates exactly, in either direction.
     */
    var orbitPhase = 0.0
        private set
    var orbitTiltPhase = 0.0
        private set

    /** Where in the song the next buffer starts, microseconds; -1 unknown. Set by the sink. */
    var bufferSongUs = -1L

    private var lastBufferSongUs = -1L
    private var lastBufferFrames = 0
    private var songRate = 1.0

    /**
     * Measures how long the sound has been silent (see [measure], which the sink calls for
     * every buffer). A song's silent ending is seen as it's decoded, before it's heard, so a
     * mix can skip it. Stops counting when no sound arrives at all (the end of the file), so
     * the last loud moment of a song is never taken for silence.
     */
    @Volatile var meter = false
    /** Consecutive silent frames processed; 0 when the last ones carried sound. */
    @Volatile var silentFrames = 0L
        private set
    @Volatile var meterRate = 0
        private set

    private var applied: DspParams? = null
    private var channels = 0
    private var sampleRate = 0
    private var isFloat = false
    private var cascade: CrossfadeCascade? = null
    private var limiter: LookaheadLimiter? = null
    // Gains glide to their targets a frame at a time (see [GainGlide]);
    // rebuilt with the format, snapped on first apply and on flush.
    private var preampGlide: GainGlide? = null
    private var leftGlide: GainGlide? = null
    private var rightGlide: GainGlide? = null
    private var spatialGlide: GainGlide? = null
    private var frame = FloatArray(0)
    private var space: Space3D? = null
    private var roomSim: RoomSim? = null
    // Noise-shaping error carried between samples, one per channel, so reducing
    // the processed float signal to 16-bit scatters its error above hearing
    // instead of truncating. Seeded nonzero for the dither generator.
    private var ns = FloatArray(0)
    private var ditherState = -0x61c8864680b583ebL

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val enc = inputAudioFormat.encoding
        if (enc != C.ENCODING_PCM_16BIT && enc != C.ENCODING_PCM_FLOAT) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        channels = inputAudioFormat.channelCount
        sampleRate = inputAudioFormat.sampleRate
        meterRate = sampleRate
        silentFrames = 0
        silentFromUs = C.TIME_UNSET
        heardSilentMs = 0L
        isFloat = enc == C.ENCODING_PCM_FLOAT
        frame = FloatArray(channels)
        ns = FloatArray(channels)
        cascade = if (sampleRate > 0 && channels > 0) CrossfadeCascade(channels, sampleRate) else null
        limiter = if (sampleRate > 0 && channels > 0) LookaheadLimiter(channels, sampleRate) else null
        preampGlide = GainGlide(1f, sampleRate)
        leftGlide = GainGlide(1f, sampleRate)
        rightGlide = GainGlide(1f, sampleRate)
        spatialGlide = GainGlide(0f, sampleRate)
        // The 8D ears' delay ring, sized by time: 0.8 ms of slots at any
        // rate, so the full 0.6 ms lag fits at 192 kHz as it does at 48.
        earDelay = Array(2) { FloatArray(maxOf(16, sampleRate * 8 / 10_000 + 4)) }
        earAt = 0
        behindAlpha = glideAlpha(BEHIND_TAU_MS, sampleRate)
        bass = if (sampleRate > 0 && channels > 0) BassSwap(sampleRate, channels) else null
        space = if (sampleRate > 0) Space3D(sampleRate) else null
        roomSim = if (sampleRate > 0) RoomSim(sampleRate) else null
        applied = null
        return inputAudioFormat
    }

    private fun rebuild(p: DspParams) {
        // Only the equalizer, bass boost and clarity build filters. The
        // rest — widening, the orbit, the room being dragged around —
        // changes per buffer while a finger moves, and rebuilding the
        // filters for it would waste the audio thread, so those swaps
        // keep the filters they have. A rebuild that does happen
        // crossfades to the new design with its state adopted, and the
        // gains glide to theirs, so dragging a band never clicks. The
        // first apply snaps: there is no sound to click against yet,
        // and a balance set hard right is hard right from sample one.
        val before = applied
        val snap = before == null
        if (snap || before.equalizer != p.equalizer || before.bassBoost != p.bassBoost || before.clarity != p.clarity) {
            cascade?.retarget(p.stages(sampleRate), snap)
        }
        val balance = p.balance
        val left = if (balance > 0) 1 - balance else 1f
        val right = if (balance < 0) 1 + balance else 1f
        val widen = if (p.spatial) 1f else 0f
        if (snap) {
            limiter?.snap(p.canBoost)
            preampGlide?.snap(p.preampGain)
            leftGlide?.snap(left)
            rightGlide?.snap(right)
            spatialGlide?.snap(widen)
        } else {
            preampGlide?.aim(p.preampGain)
            leftGlide?.aim(left)
            rightGlide?.aim(right)
            spatialGlide?.aim(widen)
        }
        applied = p
    }

    /** A fade or a glide is still travelling: the chain must keep running. */
    private val smoothing: Boolean
        get() = cascade?.fading == true ||
                preampGlide?.settled == false || leftGlide?.settled == false ||
                rightGlide?.settled == false || spatialGlide?.settled == false

    override fun queueInput(inputBuffer: ByteBuffer) {
        // Media3 asks for output before any input arrives, and hands over its
        // shared empty buffer to do it. Until this processor first allocates,
        // that is also its own output buffer, and copying it into itself
        // throws. Nothing to process either way.
        if (!inputBuffer.hasRemaining()) return
        val p = params
        if (p !== applied) rebuild(p)
        val size = inputBuffer.remaining()
        val out = replaceOutputBuffer(size)
        if (silenced) {
            // Casting: the phone keeps time for the queue while another device makes the sound.
            repeat(size) { out.put(0) }
            inputBuffer.position(inputBuffer.limit())
            out.flip()
            return
        }
        val gain = masterGain
        val swap = bass
        swap?.bass = bassGain
        swap?.rest = restGain

        val swapIdle = swap == null || swap.idle
        if ((p.isNeutral && swapIdle && !smoothing && limiter?.idle != false) || channels == 0) {
            if (gain >= 0.999f || channels == 0) {
                out.put(inputBuffer)
            } else if (isFloat) {
                // The sleep timer's fade, on an otherwise untouched signal.
                while (inputBuffer.remaining() >= 4) out.putFloat(inputBuffer.getFloat() * gain)
            } else {
                var ch = 0
                var d = nextTriangularDither()
                while (inputBuffer.remaining() >= 2) {
                    if (ch == 0) d = nextTriangularDither()
                    out.putShort(toPcm16(inputBuffer.getShort() / 32768f * gain, ch, d))
                    ch = if (ch + 1 >= channels) 0 else ch + 1
                }
            }
            out.flip()
            return
        }
        val bytesPerFrame = channels * if (isFloat) 4 else 2
        val frames = size / bytesPerFrame
        val limit = p.canBoost
        publishOrbitAnchor(p, frames)
        repeat(frames) {
            for (c in 0 until channels) {
                frame[c] = if (isFloat) inputBuffer.getFloat() else inputBuffer.getShort() / 32768f
            }
            if (!swapIdle) swap.process(frame)
            processFrame(p, limit)
            val d = nextTriangularDither()
            for (c in 0 until channels) {
                val s = frame[c] * gain
                if (isFloat) out.putFloat(s) else out.putShort(toPcm16(s, c, d))
            }
        }
        // Trailing partial frame, if a buffer ever ends mid-frame.
        while (inputBuffer.hasRemaining()) out.put(inputBuffer.get())
        out.flip()
    }

    /**
     * One processed sample (−1..1) to a 16-bit value, dithered and noise-shaped.
     * Triangular dither breaks up the correlation that makes plain truncation
     * sound grainy on quiet tails, and feeding the rounding error back shifts
     * that dither noise up out of the ear's most sensitive range. Done only
     * where the float signal has to become 16-bit, so hi-res stays clean.
     *
     * A truly silent sample stays silent (no dither hiss on a muted channel or
     * a gap), and [dither] is shared across a frame's channels, so identical
     * channels — mono content — quantise to the same value.
     */
    private fun toPcm16(sample: Float, channel: Int, dither: Float): Short {
        if (sample == 0f) { ns[channel] = 0f; return 0 }
        val desired = sample * 32767f + ns[channel]
        val q = Math.round(desired + dither).coerceIn(-32768, 32767)
        ns[channel] = desired - q
        return q.toShort()
    }

    /** Two xorshift uniforms summed: triangular noise within ±1 LSB, cheap enough per sample. */
    private fun nextTriangularDither(): Float {
        var s = ditherState
        s = s xor (s shl 13); s = s xor (s ushr 7); s = s xor (s shl 17)
        ditherState = s
        val u1 = ((s ushr 40).toInt() and 0xFFFF) / 65536f
        val u2 = ((s ushr 8).toInt() and 0xFFFF) / 65536f
        return (u1 - 0.5f) + (u2 - 0.5f)
    }

    /** The period the orbit turns at under [p]; 0 when it doesn't turn. */
    private fun orbitPeriod(p: DspParams): Float = when {
        p.spacePeriod > 0f && space != null -> p.spacePeriod
        p.eightDPeriod > 0f -> p.eightDPeriod
        else -> 0f
    }

    /**
     * Publishes the one anchor a picture of the orbit reads: this
     * buffer's song position and the phase at its first frame,
     * before the integrator advances through it. The rate is how
     * fast the song position advances per real second, measured
     * from consecutive buffer starts — playback speed included,
     * with nothing to configure. A jump (seek, new song) simply
     * re-anchors; the next buffer's anchor is already true.
     */
    private fun publishOrbitAnchor(p: DspParams, frames: Int) {
        val startUs = bufferSongUs
        bufferSongUs = -1L
        if (startUs < 0L || sampleRate <= 0) {
            lastBufferSongUs = -1L
            return
        }
        if (lastBufferSongUs >= 0L && lastBufferFrames > 0) {
            val advancedUs = (startUs - lastBufferSongUs).toDouble()
            val bufferUs = lastBufferFrames * 1_000_000.0 / sampleRate
            val measured = advancedUs / bufferUs
            // A seek lands far from the expected next start; only a
            // plausible rate is a rate.
            if (measured in 0.25..4.0) songRate = measured
        }
        lastBufferSongUs = startUs
        lastBufferFrames = frames
        val period = orbitPeriod(p)
        if (period > 0f) {
            // The limiter delays the sound by its lookahead, so the
            // phase this buffer starts at is heard that much later in
            // the song: anchor it where it will be heard, and the
            // picture stands where the sound stands.
            val heardUs = if (p.canBoost) {
                (startUs - (limiter?.delayUs ?: 0L)).coerceAtLeast(0L)
            } else {
                startUs
            }
            OrbitTurn.publish(heardUs, orbitPhase, orbitTiltPhase, period, songRate)
        }
    }

    private fun processFrame(p: DspParams, limit: Boolean) {
        // Every glide steps every frame, stereo or not, so none is left
        // travelling forever on a mono stream.
        val pre = preampGlide?.next() ?: p.preampGain
        val widen = spatialGlide?.next() ?: if (p.spatial) 1f else 0f
        val leftGain = leftGlide?.next() ?: 1f
        val rightGain = rightGlide?.next() ?: 1f
        if (pre != 1f) for (c in 0 until channels) frame[c] *= pre
        cascade?.process(frame)
        if (channels == 2) {
            // Widening glides in and out; at amount 0 the side stands
            // exactly as it arrived, at 1 it is the full width as before.
            if (widen > 0f) {
                val mid = (frame[0] + frame[1]) * 0.5f
                val side = (frame[0] - frame[1]) * 0.5f * (1f + (SPATIAL_WIDTH - 1f) * widen)
                frame[0] = mid + side
                frame[1] = mid - side
            }
            val around = space
            // 3D takes over from 8D, as before; either way the one
            // integrator advances first and the frame is placed at
            // the phase it lands on.
            val period = orbitPeriod(p)
            if (period > 0f) {
                val step = 2.0 * Math.PI / (period * sampleRate)
                orbitPhase += step
                orbitTiltPhase += step / 3.0
                if (p.spacePeriod > 0f && around != null) {
                    around.process(frame, orbitPhase, orbitTiltPhase)
                } else {
                    circle()
                }
            }
            // The room last: wherever the sound has been moved to, it is
            // then heard standing in the room at its placed spot.
            val room = p.room
            if (room != null) roomSim?.process(frame, room)
            frame[0] *= leftGain
            frame[1] *= rightGain
        }
        // Only a chain that can boost is limited; anything else leaves
        // exactly as it arrived. The limiter is still called while it
        // leaves, so its crossfade finishes instead of cutting.
        limiter?.process(frame, limit)
    }

    // 8D audio: the ears' short delay lines. Where the sound is on
    // its circle is [orbitPhase], the integrator both modes share.
    private var earDelay = Array(2) { FloatArray(64) }
    private var earAt = 0
    private val behindLow = FloatArray(2)
    private var behindAlpha = 0.25f

    /**
     * Moves the sound around the head: equal-power panning from side to
     * side, the far ear hearing it a fraction of a millisecond later (which
     * is what puts it outside the head), and a little duller as it passes
     * behind.
     */
    private fun circle() {
        val side = kotlin.math.sin(orbitPhase).toFloat() // -1 left, 1 right
        val front = kotlin.math.cos(orbitPhase).toFloat() // 1 in front, -1 behind
        // Mostly one voice going round, with a little of the stereo kept for width.
        val mono = (frame[0] + frame[1]) * 0.5f
        val l = mono * 0.85f + frame[0] * 0.15f
        val r = mono * 0.85f + frame[1] * 0.15f
        earDelay[0][earAt] = l
        earDelay[1][earAt] = r
        // Up to about 0.6 ms on the far side.
        val slots = earDelay[0].size
        val lag = (kotlin.math.abs(side) * 0.0006f * sampleRate).toInt().coerceIn(0, slots - 1)
        val lagged = (earAt - lag + slots) % slots
        val leftIn = if (side > 0) earDelay[0][lagged] else l
        val rightIn = if (side < 0) earDelay[1][lagged] else r
        earAt = (earAt + 1) % slots
        val angle = (side + 1f) * (Math.PI.toFloat() / 4f)
        var outL = leftIn * kotlin.math.cos(angle) * 1.25f
        var outR = rightIn * kotlin.math.sin(angle) * 1.25f
        // Behind: a gentle low-pass, deeper the further back.
        val dull = ((-front).coerceAtLeast(0f)) * 0.55f
        if (dull > 0f) {
            val a = behindAlpha
            behindLow[0] += a * (outL - behindLow[0])
            behindLow[1] += a * (outR - behindLow[1])
            outL = outL * (1f - dull) + behindLow[0] * dull
            outR = outR * (1f - dull) + behindLow[1] * dull
        } else {
            behindLow[0] = outL
            behindLow[1] = outR
        }
        frame[0] = outL
        frame[1] = outR
    }

    /**
     * Counts [input]'s frames into [silentFrames] if it's silent: under about −50 dBFS across the
     * buffer (a quiet recording's hiss, a room), with no sample above −40 dBFS. Read from the
     * decoder's samples, as they come, ahead of being heard; [encoding] and [channels] are theirs.
     */
    fun measure(input: ByteBuffer, encoding: Int, channels: Int, timeUs: Long = C.TIME_UNSET, heardUs: Long = C.TIME_UNSET) {
        if (channels <= 0) return
        val wasSilent = silentFrames
        val view = input.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val base = view.position()
        val width = PrecisionAudioSink.bytesPerSample(encoding)
        if (width == 0) return
        val samples = view.remaining() / width
        if (samples == 0) return
        var sum = 0.0
        var peak = 0f
        var count = 0
        // Every second sample is plenty to tell music from silence, and costs little.
        var i = 0
        while (i < samples) {
            val at = base + i * width
            val v = abs(when (encoding) {
                C.ENCODING_PCM_16BIT -> view.getShort(at) / 32768f
                C.ENCODING_PCM_FLOAT -> view.getFloat(at)
                C.ENCODING_PCM_32BIT -> (view.getInt(at) / 2147483648.0).toFloat()
                C.ENCODING_PCM_24BIT -> view.getShort(at + 1) / 32768f
                else -> ((view.get(at).toInt() and 0xFF) - 128) / 128f
            })
            sum += v * v
            if (v > peak) peak = v
            count++
            i += 2
        }
        val loud = peak > SILENT_PEAK || sum / count > SILENT_POWER
        silentFrames = if (loud) 0 else silentFrames + samples / channels
        // Where in the song the silence began, and how much of it has been heard by now: the
        // output plays what's decoded a good part of a second later.
        if (loud) silentFromUs = C.TIME_UNSET
        else if (wasSilent == 0L) silentFromUs = timeUs
        val from = silentFromUs
        heardSilentMs = when {
            loud -> 0L
            from != C.TIME_UNSET && heardUs != C.TIME_UNSET && heardUs != Long.MIN_VALUE -> ((heardUs - from) / 1000).coerceAtLeast(0L)
            // Not known how far ahead the output is: taken to be as far as it usually is.
            meterRate > 0 -> (silentFrames * 1000 / meterRate - UNKNOWN_LEAD_MS).coerceAtLeast(0L)
            else -> 0L
        }
    }

    /** Where the silence now being decoded began, in the song's stream time; unset while there's sound. */
    private var silentFromUs = C.TIME_UNSET

    /**
     * How long the sound has been silent as it's heard, not as it's decoded (see [silentFrames]):
     * a silence only counts once the output has reached it. What a mix's guard goes by, so a
     * quiet moment isn't acted on before it's heard, nor taken for longer than it is.
     */
    @Volatile var heardSilentMs = 0L
        private set

    override fun onFlush() {
        silentFrames = 0
        silentFromUs = C.TIME_UNSET
        heardSilentMs = 0L
        cascade?.reset()
        limiter?.snap(applied?.canBoost ?: params.canBoost)
        // A seek lands with the gains standing where they belong, not
        // gliding in from wherever the last song left them.
        applied?.let { p ->
            preampGlide?.snap(p.preampGain)
            val balance = p.balance
            leftGlide?.snap(if (balance > 0) 1 - balance else 1f)
            rightGlide?.snap(if (balance < 0) 1 + balance else 1f)
            spatialGlide?.snap(if (p.spatial) 1f else 0f)
        }
        bass?.reset()
        space?.reset()
        roomSim?.reset()
    }

    override fun onReset() {
        cascade = null
        limiter = null
        applied = null
    }

    companion object {
        /** While true, every processor puts out silence; set while casting. */
        @Volatile var silenced = false

        /** About −50 dBFS: a stretch whose power is below this, and whose loudest sample is below [SILENT_PEAK], is silence. */
        private const val SILENT_POWER = 1e-5
        /** About −40 dBFS. */
        private const val SILENT_PEAK = 0.01f
        /** How far ahead of being heard the sound is decoded, where the output can't say: about its usual buffer. */
        private const val UNKNOWN_LEAD_MS = 300L

        /** A volume the sleep timer turns down as it winds down; 1 the rest of the time. */
        @Volatile var masterGain = 1f
        const val SPATIAL_WIDTH = 1.6f
        /** The behind-the-head dullness, as a time constant: 0.25 a sample at 48 kHz. */
        private const val BEHIND_TAU_MS = 0.0724f
        /** Never quite full scale, so the output can't clip after conversion. */
        const val CEILING = com.opentune.playback.dsp.CEILING

        /** Transparent below the knee, then rounds peaks toward [CEILING] instead of clipping them. */
        fun softLimit(x: Float): Float = softLimitSample(x)
    }
}
