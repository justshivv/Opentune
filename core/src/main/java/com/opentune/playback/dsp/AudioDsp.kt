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
        if (!y.isFinite() || !z1.isFinite() || !z2.isFinite()) {
            // One poisoned section is cleared alone, the way the
            // tail clears one line: a non-finite sample or state
            // must never silence the cascade for the rest of a song.
            reset()
            return 0.0
        }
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

/**
 * How much of the filter cascade stands: the whole stack, the
 * listener's own bands and shelves alone, or nothing. The cost plan
 * and the watchdog shed the cascade in that order, last of all.
 */
enum class EqLevel {
    FULL,
    SIMPLE,
    OFF,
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
    /** Headphone feeding for plain stereo; stands down while a room or the orbit stands. */
    val crossfeed: CrossfeedParams = CrossfeedParams(),
    /** The stem room, heard instead of [room] while it stands; null is off. */
    val stemRoom: StemRoomParams? = null,
    /** The most machine the stem room may spend; the cost plan may lower it. */
    val stemTier: StemTier = StemTier.MEDIUM,
    /** The studio rack; null is off, and a rack with every unit off is silence added to nothing. */
    val studioRack: StudioRackParams? = null,
    /** Sends beside the dry sound; null runs the rack and room in series instead. */
    val mixer: MixerParams? = null,
    /**
     * ReplayGain and the free preamp already summed by the caller, in dB.
     * Applied as one gliding gain after the rack and mixer.
     */
    val loudnessDb: Float = 0f,
    /** What this device can afford; the engines are fitted into its budget. */
    val tier: DeviceTier = DeviceTier.MID,
    /** Pause the engines rather than stutter when blocks overrun their time. */
    val watchdog: Boolean = true,
) {
    private val eqActive: Boolean
        get() = equalizer.enabled && (
                equalizer.bands.any { it != 0f } || equalizer.preampDb != 0f ||
                        equalizer.bassDb != 0f || equalizer.trebleDb != 0f || equalizer.balance != 0f
                )

    /** The headphone correction from AutoEq, when one is chosen; independent of [eqActive]. */
    private val headphone get() = equalizer.headphone?.takeIf { it.filters.isNotEmpty() }

    val isNeutral: Boolean
        get() = !eqActive && headphone == null && bassBoost == 0 && !spatial && !clarity &&
                outputGainDb == 0f && eightDPeriod <= 0f && spacePeriod <= 0f && room == null &&
                (crossfeed.mode == CrossfeedMode.OFF || crossfeed.amount <= 0f) && stemRoom == null &&
                studioRack?.anyEnabled != true &&
                (mixer == null || (mixer.dry == 1f && mixer.rackSend <= 0f && mixer.roomSend <= 0f)) &&
                loudnessDb == 0f

    /**
     * Whether anything in the chain can push a sample past full scale. Only
     * then does the lookahead limiter run; otherwise peaks are left exactly
     * as mastered, with no delay and no gain riding.
     */
    val canBoost: Boolean
        get() = spatial || clarity || bassBoost > 0 || eightDPeriod > 0f || spacePeriod > 0f || room != null ||
                stemRoom != null || studioRack?.anyEnabled == true ||
                (mixer != null && (mixer.dry > 1f || mixer.rackSend > 0f || mixer.roomSend > 0f)) ||
                loudnessDb > 0f ||
                headphone?.filters?.any { it.gainDb > 0 } == true || (eqActive && (
                equalizer.preampDb > 0 || equalizer.bassDb > 0 || equalizer.trebleDb > 0 || equalizer.bands.any { it > 0 }
                ))

    /**
     * Whether the filter stages [eqLevel] actually runs can push a sample
     * past full scale: the listener's bands and tone shelves whenever the
     * cascade stands, plus the headphone correction, bass boost and
     * Clarity only while [EqLevel.FULL] is in force.
     */
    internal fun eqCanBoost(eqLevel: EqLevel): Boolean {
        if (eqLevel == EqLevel.OFF) return false
        if (eqActive && (
                equalizer.preampDb > 0f || equalizer.bassDb > 0f ||
                    equalizer.trebleDb > 0f || equalizer.bands.any { it > 0f }
                )
        ) return true
        if (eqLevel == EqLevel.FULL) {
            if (headphone?.filters?.any { it.gainDb > 0f } == true) return true
            if (bassBoost > 0) return true
            if (clarity) return true
        }
        return false
    }

    /**
     * The filter stages to run, given the sample rate and how much of
     * the cascade the cost plan allows: [EqLevel.SIMPLE] keeps the
     * listener's own bands and tone shelves and stands the headphone
     * correction, bass boost and Clarity down; [EqLevel.OFF] runs no
     * stage at all. The full cascade is the default.
     */
    fun stages(sampleRate: Int, eqLevel: EqLevel = EqLevel.FULL): List<() -> Biquad> {
        if (eqLevel == EqLevel.OFF) return emptyList()
        val fs = sampleRate.toDouble()
        val nyquistSafe = fs * 0.45
        val out = mutableListOf<() -> Biquad>()
        // The headphone correction first: it flattens the headphones, and the
        // listener's own EQ then shapes a neutral sound.
        if (eqLevel == EqLevel.FULL) headphone?.filters?.forEach { f ->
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
                if (gain != 0f && f < nyquistSafe) {
                    val q = bandQ(f, fs)
                    out += { Biquad.peaking(fs, f, q, gain.toDouble()) }
                }
            }
            if (equalizer.bassDb != 0f) out += { Biquad.lowShelf(fs, 120.0, equalizer.bassDb.toDouble()) }
            if (equalizer.trebleDb != 0f && 8_000.0 < nyquistSafe) out += { Biquad.highShelf(fs, 8_000.0, equalizer.trebleDb.toDouble()) }
        }
        if (eqLevel == EqLevel.FULL && bassBoost > 0) {
            out += { Biquad.lowShelf(fs, 100.0, bassBoost / 1000.0 * MAX_BASS_BOOST_DB) }
        }
        if (eqLevel == EqLevel.FULL && clarity) {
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
     * How many cascade stages [eqLevel] runs, counted the way the
     * cost plan counts them: every stage that could run at some
     * sample rate, so the plan never under-counts a low-rate stream
     * that skips the highest shelves.
     */
    internal fun stageCount(eqLevel: EqLevel): Int {
        if (eqLevel == EqLevel.OFF) return 0
        var count = 0
        if (eqLevel == EqLevel.FULL) {
            count += headphone?.filters?.size ?: 0
            if (bassBoost > 0) count++
            if (clarity) count += 5
        }
        if (eqActive) {
            count += equalizer.bands.count { it != 0f }
            if (equalizer.bassDb != 0f) count++
            if (equalizer.trebleDb != 0f) count++
        }
        return count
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
        get() = preampGain(EqLevel.FULL)

    /**
     * The input gain for the stages [eqLevel] actually runs: headroom and
     * preamps for a stage that the plan shed are not paid. The listener's own
     * cut on the equalizer's preamp stays: shedding never makes the music louder.
     */
    fun preampGain(eqLevel: EqLevel): Float {
        var stackedSquares = 0f
        val eqRuns = eqLevel != EqLevel.OFF && eqActive
        if (eqRuns) {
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
        if (eqLevel == EqLevel.FULL) {
            val bassBoostDb = (bassBoost / 1000.0 * MAX_BASS_BOOST_DB).toFloat()
            if (bassBoostDb > 0f) stackedSquares += bassBoostDb * bassBoostDb
        }
        val stacked = sqrt(stackedSquares)
        // Clarity's headroom is its own tuned figure, already net of
        // what limiting absorbs, so its loudness stands as measured.
        val headroom = maxOf(
            (stacked - LIMITER_ROOM_DB).coerceAtLeast(0f),
            if (eqLevel == EqLevel.FULL && clarity) CLARITY_HEADROOM_DB else 0f,
        )
        // AutoEq's preamp already makes room for its own boosts.
        val user = (if (eqRuns) equalizer.preampDb else if (eqActive) equalizer.preampDb.coerceAtMost(0f) else 0f) +
                (if (eqLevel == EqLevel.FULL) headphone?.preampDb?.coerceAtMost(0f) ?: 0f else 0f)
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

    /**
     * Calculates optimal Q for 2/3-octave equalizer bands.
     * Near Nyquist, Q is scaled dynamically to avoid frequency warping and aliasing.
     */
    fun bandQ(freqHz: Double, sampleRate: Double): Double {
        val baseQ = 2.15
        val nyquist = sampleRate * 0.48
        if (freqHz * 1.4 > nyquist) {
            return (baseQ * (freqHz * 1.4 / nyquist)).coerceAtMost(4.5)
        }
        return baseQ
    }

    companion object {
        /** Optimal Q for 2/3-octave bands (2.15) for minimal adjacent ripple. */
        const val BAND_Q = 2.15
        const val CLARITY_HEADROOM_DB = 1.0f
        const val MAX_BASS_BOOST_DB = 12.0
        /** Boost the lookahead limiter absorbs on peaks before headroom pays. */
        const val LIMITER_ROOM_DB = 3f
        /** A treble boost's weight in stacked headroom; music is darker up there. */
        const val TREBLE_WEIGHT = 0.7f
    }
}

fun dbToGain(db: Float): Float = 10f.pow(db / 20f)

/** The mixer as the listener sets it: dry level and the two sends beside it. */
data class MixerParams(
    val dry: Float = 1f,
    val rackSend: Float = 0.5f,
    val roomSend: Float = 0.5f,
    /** The rack hears mid and side instead of left and right. */
    val midSide: Boolean = false,
)

/** Whether any unit of the rack is switched on. */
internal val StudioRackParams.anyEnabled: Boolean
    get() = gate.enabled || compressor.enabled || transient.enabled || saturation.enabled ||
            filter.enabled || chorus.enabled || delay.enabled || stereo.enabled || utility.enabled

/** The rack with its two dearest time units stood down: the first degradation. */
internal fun StudioRackParams.withoutDelayChorus(): StudioRackParams =
    copy(delay = delay.copy(enabled = false), chorus = chorus.copy(enabled = false))

/** The rack reduced to its level-keeping units: the last degradation before off. */
internal fun StudioRackParams.essentialsOnly(): StudioRackParams = StudioRackParams(
    gate = gate,
    compressor = compressor,
    stereo = stereo,
    utility = utility,
)

/**
 * Declared cost of the rack's switched-on units, MAC-equivalent per
 * sample frame. The units that call a transcendental per frame —
 * compressor, saturation, chorus, stereo balance — are counted for
 * it, at roughly twenty MAC a call; the rest are their multiply-adds.
 */
internal fun rackCostMac(params: StudioRackParams): Int {
    var cost = 0
    if (params.gate.enabled) cost += 12
    if (params.compressor.enabled) cost += 40
    if (params.transient.enabled) cost += 12
    if (params.saturation.enabled) cost += 80
    if (params.filter.enabled) cost += 16
    if (params.chorus.enabled) cost += 56
    if (params.delay.enabled) cost += 16
    if (params.stereo.enabled) cost += 44
    if (params.utility.enabled) cost += 6
    return cost
}

/**
 * What the chain will actually do for one [DspParams] on one device:
 * every stage's standing after the cost plan fitted it into one
 * processor's share of the tier budget, the total that fitting
 * counted, and what was degraded to get there. [withinBudget] is
 * false only when even the floor — the base chain alone — passes
 * the share; it is surfaced on the processor, never silently over.
 */
internal data class EnginePlan(
    val crossfeed: CrossfeedParams,
    /**
     * [crossfeed] as it is actually heard under this plan: stood
     * down to off while a room, the stem room or the orbit already
     * places the sound. Worked out once when the plan is made, so
     * the per-frame path never copies the params to ask.
     */
    val crossfeedEffective: CrossfeedParams,
    val stemRoom: StemRoomParams?,
    val stemTier: StemTier,
    val rack: StudioRackParams?,
    /** Null runs the rack and the room in series, as before the mixer. */
    val mixer: MixerParams?,
    val loudnessDb: Float,
    /** The room as it stands; null is shed or off. */
    val room: RoomParams?,
    /** Whether the orbit turns. */
    val orbit: Boolean,
    /** Whether spatial widening stands. */
    val spatialWiden: Boolean,
    /** How much of the filter cascade stands. */
    val eqLevel: EqLevel,
    /** Whether the cascade, preamp or balance can push a sample past full scale on any layout. */
    val baseCanBoost: Boolean,
    /** Whether the cascade or preamp changes the samples on any layout. */
    val baseActive: Boolean,
    /** Whether anything the plan leaves standing can push a stereo sample past full scale. */
    val canBoost: Boolean,
    /** Whether the plan leaves stereo samples untouched. */
    val neutral: Boolean,
    /** The watchdog shed stage this plan was made at; 0 is running whole. */
    val shedLevel: Int,
    /** The counted cost of everything that will run, per sample frame. */
    val totalMacPerSample: Int,
    /** One processor's share of the tier budget, per sample frame. */
    val budgetMacPerSample: Int,
    val withinBudget: Boolean,
    /** What the fitting stood down, in the order it stood it down. */
    val degraded: List<String>,
) {
    /** Whether the plan can boost on a stream with [channels] channels. */
    fun canBoostOn(channels: Int): Boolean = if (channels == 2) canBoost else baseCanBoost

    /** Whether the plan leaves a stream with [channels] channels untouched. */
    fun neutralOn(channels: Int): Boolean = if (channels == 2) neutral else !baseActive
}

/**
 * One candidate standing of the whole chain, before it is fitted.
 * The plan walks these down a degradation ladder, counting the work
 * each candidate would actually run — including the series rack and
 * room a dropped mixer falls back to, and the room or crossfeed a
 * dropped stem room lets back in — so the counted total is the
 * total that runs, at every step, with no interaction left
 * unbudgeted between engines that stand down for each other.
 */
private data class ChainConfig(
    val crossfeed: CrossfeedParams,
    val stemRoom: StemRoomParams?,
    val stemTier: StemTier,
    val rack: StudioRackParams?,
    val mixer: MixerParams?,
    val loudnessDb: Float,
    val room: RoomParams?,
    val orbit: Boolean,
    val spatialWiden: Boolean,
    val eqLevel: EqLevel,
) {
    /** The room runs in series: no stem room over it, no mixer owning it. */
    val seriesRoom: Boolean get() = room != null && stemRoom == null && mixer == null

    /** The room runs as a mixer send return. */
    val mixerRoom: Boolean
        get() = mixer != null && mixer.roomSend > 0f && room != null && stemRoom == null

    /** The room is heard at all: in series, or as a mixer send. */
    val roomRuns: Boolean get() = seriesRoom || mixerRoom

    /** Crossfeed runs only while nothing else places the sound. */
    val crossfeedRuns: Boolean
        get() = crossfeed.mode != CrossfeedMode.OFF && crossfeed.amount > 0f &&
                stemRoom == null && !seriesRoom && !mixerRoom && !orbit

    /** The rack runs in series, or as a send with its send up. */
    val rackRuns: Boolean
        get() = rack?.anyEnabled == true && (mixer == null || mixer.rackSend > 0f)

    /**
     * The chain once the mixer stands down. A mixer set below full stays as a
     * plain cut: its faders went with it, and the music got louder by itself
     * whenever the phone was busy.
     */
    fun withoutMixer(): ChainConfig {
        val m = mixer ?: return this
        val heard = m.dry + (if (rackRuns) m.rackSend else 0f) + (if (mixerRoom) m.roomSend else 0f)
        if (!heard.isFinite() || heard >= 1f) return copy(mixer = null)
        return copy(mixer = null, loudnessDb = loudnessDb + 20f * kotlin.math.log10(heard.coerceAtLeast(0.1f)))
    }
}

/**
 * The counted cost of [config] under [p], MAC-equivalent per sample
 * frame. The table, derived from the engines as built:
 *
 * - base chain 16 (glides, balance, dither and the block guard),
 *   the limiter 12 while anything can boost, and 20 reserved for
 *   the bass swap a mix can start at any moment;
 * - a cascade stage 10 (a stereo double-precision biquad);
 * - widening 6, the orbit 56 (its per-frame trigonometry and
 *   shading), crossfeed 20, loudness 4;
 * - the room 120: its sixteen-line tail is about a hundred, the
 *   placed cues, eight echo taps and diffusers the rest;
 * - the stem room by tier, dominated by the splitter's transforms:
 *   the low tier runs six 512-point transforms a 128-frame hop
 *   (about 540) with two voices placed, the full tiers twelve
 *   1024-point transforms a 256-frame hop (about 1,200) with five;
 * - the rack by its units (see [rackCostMac]), the mixer graph 24
 *   for its buses, sends and compensation delays.
 *
 * A cascade redesign crossfades two cascades for 30 ms; that
 * transient is the watchdog's to catch, not the steady plan's.
 */
private fun chainBaseCanBoost(p: DspParams, config: ChainConfig): Boolean =
    p.eqCanBoost(config.eqLevel) || config.loudnessDb > 0f

private fun chainBaseActive(p: DspParams, config: ChainConfig): Boolean =
    chainBaseCanBoost(p, config) ||
        config.loudnessDb != 0f ||
        p.stageCount(config.eqLevel) > 0 ||
        p.preampGain(config.eqLevel) != 1f

private fun chainCanBoost(p: DspParams, config: ChainConfig): Boolean =
    chainBaseCanBoost(p, config) ||
        config.spatialWiden ||
        config.orbit ||
        config.stemRoom != null ||
        config.roomRuns ||
        config.rackRuns ||
        (config.mixer != null && config.mixer.dry > 1f) ||
        config.loudnessDb > 0f

private fun chainNeutral(p: DspParams, config: ChainConfig): Boolean =
    !chainBaseActive(p, config) &&
        p.balance == 0f &&
        !config.spatialWiden &&
        !config.orbit &&
        !config.crossfeedRuns &&
        config.stemRoom == null &&
        !config.roomRuns &&
        !config.rackRuns &&
        config.mixer == null &&
        config.loudnessDb == 0f

private fun chainCostMac(p: DspParams, config: ChainConfig): Int {
    var cost = BASE_CHAIN_MAC + BASS_SWAP_RESERVE_MAC
    if (chainCanBoost(p, config)) cost += LIMITER_MAC
    cost += p.stageCount(config.eqLevel) * EQ_STAGE_MAC
    if (config.spatialWiden) cost += WIDEN_MAC
    if (config.orbit) cost += ORBIT_MAC
    if (config.crossfeedRuns) cost += CROSSFEED_MAC
    if (config.stemRoom != null) cost += stemCostMac(config.stemTier)
    if (config.seriesRoom || config.mixerRoom) cost += ROOM_COST_MAC
    if (config.mixer != null) cost += MIXER_COST_MAC
    if (config.rackRuns) cost += config.rack?.let(::rackCostMac) ?: 0
    if (config.loudnessDb != 0f) cost += LOUDNESS_MAC
    return cost
}

private fun stemCostMac(tier: StemTier): Int = when (tier) {
    StemTier.LOW -> 700
    StemTier.MEDIUM -> 1_520
    StemTier.HIGH -> 1_540
}

/**
 * Fits the chain of [p] into one processor's share of its tier's
 * budget. The ladder stands work down in priority order — mixer
 * sends, rack units, the stem room's tier, crossfeed, loudness,
 * the orbit, widening, the room, and the cascade last — recounting
 * the whole chain after every step, because standing one engine
 * down can let another back in: a dropped mixer returns the rack
 * and room to series, a dropped stem room returns the room and
 * crossfeed. The walk stops as soon as the counted total fits, so
 * a tier keeps every feature it can afford and loses the dearest
 * first. On the low tier the rack's time units never run, whatever
 * the sums say. [shedLevel] is the watchdog's verdict, applied
 * before the fitting starts: 1 stands the newer engines down, 2
 * the room, orbit and widening too, 3 sheds the equalizer to its
 * bands and shelves, 4 stands the equalizer down as well. A
 * probation re-admits one stage at a time, so each stage is a
 * whole plan the chain must prove before the next returns.
 */
internal fun planEngines(
    p: DspParams,
    shedLevel: Int = 0,
    sampleRate: Int = 48_000,
): EnginePlan {
    val tier = p.tier
    val budget = tier.shareMacPerSample
    // The cost table is stated per frame at 48 kHz. The same plan at
    // 192 kHz does four times the work a second, so the counted cost
    // scales with the rate: hi-res sheds by plan, in priority order,
    // instead of falling to the watchdog after the fact.
    val rateScale = (sampleRate.coerceAtLeast(1) / 48_000f).coerceIn(0.5f, 8f)
    fun counted(config: ChainConfig): Int = (chainCostMac(p, config) * rateScale).toInt()
    val degraded = mutableListOf<String>()
    // The low tier never runs the rack's time units, whatever the sums say.
    var rack = p.studioRack
    if (tier == DeviceTier.LOW && rack != null &&
        (rack.delay.enabled || rack.chorus.enabled)
    ) {
        rack = rack.withoutDelayChorus()
        degraded += "rack time units"
    }
    // A send turned all the way down silences what it feeds, also when the
    // mixer itself isn't needed or stands down: left in, the rack or room came
    // back in series, at full strength, the moment its slider reached zero.
    val room = p.room.takeIf { p.mixer == null || p.mixer.roomSend > 0f }
    if (p.mixer != null && p.mixer.rackSend <= 0f) rack = null
    val mixerWanted = p.mixer != null && (p.mixer.dry != 1f ||
            (p.mixer.rackSend > 0f && rack?.anyEnabled == true) ||
            (p.mixer.roomSend > 0f && room != null && p.stemRoom == null))
    var config = ChainConfig(
        crossfeed = p.crossfeed,
        stemRoom = p.stemRoom,
        stemTier = p.stemTier,
        rack = rack,
        mixer = if (mixerWanted) p.mixer else null,
        loudnessDb = p.loudnessDb,
        room = room,
        orbit = p.eightDPeriod > 0f || p.spacePeriod > 0f,
        spatialWiden = p.spatial,
        eqLevel = EqLevel.FULL,
    )
    if (shedLevel >= 1) {
        // The watchdog's first shed: the newer engines stand down
        // and the older chain plays on, so a pause is heard as the
        // engines resting, not as the sound stopping.
        val unmixed = config.withoutMixer()
        config = unmixed.copy(
            crossfeed = CrossfeedParams(),
            stemRoom = null,
            rack = null,
            // A lift rests; a cut stays, at next to no cost. Without it the
            // music got louder by itself whenever the phone was busy.
            loudnessDb = unmixed.loudnessDb.coerceAtMost(0f),
        )
        degraded += "engines shed"
    }
    if (shedLevel >= 2) {
        // The overrun lived in the older chain: the room and its
        // tail, the orbit and the widening stand down too. The
        // equalizer, the oldest voice in the chain, stands longest.
        config = config.copy(room = null, orbit = false, spatialWiden = false)
        degraded += "room and orbit shed"
    }
    if (shedLevel >= 3 && config.eqLevel == EqLevel.FULL) {
        config = config.copy(eqLevel = EqLevel.SIMPLE)
        degraded += "equalizer curve shed"
    }
    if (shedLevel >= 4) {
        config = config.copy(eqLevel = EqLevel.OFF)
        degraded += "equalizer shed"
    }
    val stemTiersDown = StemTier.entries
        .filter { it.ordinal < p.stemTier.ordinal }
        .sortedByDescending { it.ordinal }
    val ladder: List<Pair<String, (ChainConfig) -> ChainConfig>> = buildList {
        add("mixer" to { c: ChainConfig -> c.withoutMixer() })
        add("rack time units" to { c: ChainConfig ->
            c.copy(rack = c.rack?.withoutDelayChorus())
        })
        add("rack units" to { c: ChainConfig ->
            c.copy(rack = c.rack?.essentialsOnly())
        })
        add("rack" to { c: ChainConfig -> c.copy(rack = null) })
        for (down in stemTiersDown) {
            add("stem tier" to { c: ChainConfig -> c.copy(stemTier = down) })
        }
        add("stem room" to { c: ChainConfig -> c.copy(stemRoom = null) })
        add("crossfeed" to { c: ChainConfig -> c.copy(crossfeed = CrossfeedParams()) })
        add("loudness" to { c: ChainConfig -> c.copy(loudnessDb = c.loudnessDb.coerceAtMost(0f)) })
        add("orbit" to { c: ChainConfig -> c.copy(orbit = false) })
        add("spatial widen" to { c: ChainConfig -> c.copy(spatialWiden = false) })
        // The room the listener switched on stands almost last, in
        // series or as a mixer send alike: rack units, the stem room,
        // crossfeed, loudness, orbit and widening all stand down
        // before it does.
        add("mixer room send" to { c: ChainConfig ->
            c.copy(mixer = c.mixer?.copy(roomSend = 0f))
        })
        add("room" to { c: ChainConfig -> c.copy(room = null) })
        add("equalizer curve" to { c: ChainConfig ->
            if (c.eqLevel == EqLevel.FULL) c.copy(eqLevel = EqLevel.SIMPLE) else c
        })
        add("equalizer" to { c: ChainConfig -> c.copy(eqLevel = EqLevel.OFF) })
    }
    for ((name, step) in ladder) {
        if (counted(config) <= budget) break
        val next = step(config)
        if (next != config) {
            config = next
            if (name !in degraded) degraded += name
        }
    }
    val total = counted(config)
    return EnginePlan(
        crossfeed = config.crossfeed,
        crossfeedEffective = config.crossfeed.effective(
            config.stemRoom != null || config.seriesRoom || config.mixerRoom || config.orbit,
        ),
        stemRoom = config.stemRoom,
        stemTier = config.stemTier,
        rack = config.rack,
        mixer = config.mixer,
        loudnessDb = config.loudnessDb,
        room = config.room,
        orbit = config.orbit,
        spatialWiden = config.spatialWiden,
        eqLevel = config.eqLevel,
        baseCanBoost = chainBaseCanBoost(p, config),
        baseActive = chainBaseActive(p, config),
        canBoost = chainCanBoost(p, config),
        neutral = chainNeutral(p, config),
        shedLevel = shedLevel,
        totalMacPerSample = total,
        budgetMacPerSample = budget,
        withinBudget = total <= budget,
        degraded = degraded,
    )
}

private const val BASE_CHAIN_MAC = 16
private const val BASS_SWAP_RESERVE_MAC = 20
private const val LIMITER_MAC = 12
private const val EQ_STAGE_MAC = 10
private const val WIDEN_MAC = 6
private const val ORBIT_MAC = 56
private const val CROSSFEED_MAC = 20
private const val LOUDNESS_MAC = 4
private const val ROOM_COST_MAC = 120
private const val ROOM_PLACEMENT_COST_MAC = 30
private const val ROOM_WET_COST_MAC = ROOM_COST_MAC - ROOM_PLACEMENT_COST_MAC
private const val MIXER_COST_MAC = 24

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

    /** The main processor publishes its plan for the settings UI; bridge and tail stay silent. */
    @Volatile
    var reportsPlan: Boolean = false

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
    // Volatile: the stem latency is read off the audio thread.
    @Volatile
    private var channels = 0

    @Volatile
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
    private var crossfeedEngine: Crossfeed? = null
    @Volatile
    private var stemEngine: StemRoom? = null
    private var stemTierApplied: StemTier? = null
    private var studioRack: StudioRack? = null
    private var rackConfigured: StudioRackParams? = null
    /** The room as a mixer send hears it: its own engine, never the series one. */
    private var mixerRoomSim: RoomSim? = null
    /** The placed room's direct cues for the mixer's dry lane. */
    private var mixerRoomPlacement: RoomSim? = null
    private var mixerPlacementRunning: Boolean = false
    private val mixerFrame = FloatArray(2)
    private var loudnessGain: LoudnessGain? = null
    private var loudnessTargetDb: Float? = null
    private var watchdog: CpuWatchdog? = null
    /** The cost plan in force, and the params and watchdog state it was made for. */
    @Volatile
    private var plan: EnginePlan? = null
    @Volatile
    private var planFor: DspParams? = null
    private var planKeyShedLevel: Int? = null
    private var appliedEqLevel: EqLevel? = null
    private var appliedWiden: Boolean? = null

    /**
     * The cost plan in force, stated plainly for whoever asks: the
     * counted total, one processor's share it was fitted into,
     * whether it fits, and what was stood down to fit it. A plan
     * over its share is visible here, never silently over.
     */
    @Volatile
    var planWithinBudget: Boolean = true
        private set

    @Volatile
    var planTotalMacPerSample: Int = 0
        private set

    @Volatile
    var planBudgetMacPerSample: Int = 0
        private set

    @Volatile
    var planDegraded: List<String> = emptyList()
        private set

    /** The watchdog shed stage the plan in force was made at; 0 is whole. */
    @Volatile
    var planShedLevel: Int = 0
        private set

    /**
     * Whether the chain in force leaves the current stream untouched: read
     * from the plan when it belongs to [params], else from the asked params
     * until the audio thread has made the new plan.
     */
    val effectiveNeutral: Boolean
        get() {
            val p = params
            val made = plan
            return if (made != null && planFor === p) made.neutralOn(channels) else p.isNeutral
        }

    /** Whether the stream can bypass the chain now: neutral and every fade settled. */
    val passThroughReady: Boolean
        get() = effectiveNeutral && !smoothing && limiter?.idle != false

    private var mixerSwapper: MixerGraphSwapper? = null
    private var mixerGraphKey: MixerGraphKey? = null
    private var mixerGraphBuilt: Boolean = false
    // The series room's mix, gliding like crossfeed's: a shed or a
    // switch-off fades the placed sound back to dry over about 30 ms
    // while the engine stays fed, instead of cutting the tail mid-ring.
    private var roomMix: Float = 0f
    private var roomMixAlpha: Float = 1f
    private var lastRoomParams: RoomParams? = null
    private val roomFrame = FloatArray(2)
    // The stem room's mix, like the room's: a fade-in/out instead of a
    // hard switch, still feeding the engine while it glides away.
    private var stemMix: Float = 0f
    private var stemMixAlpha: Float = 1f
    /** Frames the new stem engine still needs to fill its splitter window, kept dry meanwhile. */
    private var stemWarmup: Int = 0
    private var lastStemParams: StemRoomParams? = null
    private val stemFrame = FloatArray(2)
    /** Bounded block the rack, mixer and loudness run over; never grown per buffer. */
    private var block = FloatArray(0)

    /**
     * Frames of delay the stem room's sorting adds while it actually
     * stands, 0 otherwise: what the heard position is behind the
     * decoded one by. Read from the plan and engine in force, never
     * from what was asked for — a plan that degraded the stem tier,
     * stood the stem room down, or a stream that is not stereo (the
     * stem room only runs on stereo) reports the delay the sound
     * really carries, which on those paths is none or the lower
     * tier's window.
     */
    val stemLatencyFrames: Int
        get() = if (channels == 2 && plan?.stemRoom != null) stemEngine?.latencyFrames ?: 0 else 0

    /** [stemLatencyFrames] in heard time, at the rate in force. */
    val stemLatencyMs: Long
        get() = if (sampleRate > 0) stemLatencyFrames * 1_000L / sampleRate else 0L

    // The one dither and noise shaper, shared with the sink's own
    // conversion so the two paths can never drift apart; rebuilt
    // with the format, one error carried per channel.
    private var dither16 = Dither16(0)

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
        dither16 = Dither16(channels)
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
        crossfeedEngine = if (sampleRate > 0) Crossfeed(sampleRate) else null
        stemEngine = null
        stemTierApplied = null
        stemWarmup = 0
        // The rack, loudness gain and watchdog state their rate window;
        // outside it they stand down and the rest of the chain plays.
        val engineRate = sampleRate in 8_000..384_000
        studioRack = if (engineRate) StudioRack(sampleRate) else null
        rackConfigured = null
        mixerRoomSim = if (sampleRate > 0) RoomSim(sampleRate) else null
        mixerRoomPlacement = if (sampleRate > 0) RoomSim(sampleRate, placementOnly = true) else null
        mixerPlacementRunning = false
        loudnessGain = if (engineRate) LoudnessGain(sampleRate) else null
        loudnessTargetDb = null
        watchdog = if (engineRate) CpuWatchdog(sampleRate) else null
        plan = null
        planFor = null
        planKeyShedLevel = null
        appliedEqLevel = null
        appliedWiden = null
        mixerSwapper = null
        mixerGraphKey = null
        mixerGraphBuilt = false
        roomMix = 0f
        roomMixAlpha = glideAlpha(30f, sampleRate)
        lastRoomParams = null
        stemMix = 0f
        stemMixAlpha = glideAlpha(30f, sampleRate)
        stemWarmup = 0
        lastStemParams = null
        block = FloatArray(BLOCK_FRAMES * 2)
        applied = null
        heardUntouched = false
        return inputAudioFormat
    }

    private fun rebuild(p: DspParams, made: EnginePlan) {
        // Only the equalizer, bass boost and clarity build filters. The
        // rest — widening, the orbit, the room being dragged around —
        // changes per buffer while a finger moves, and rebuilding the
        // filters for it would waste the audio thread, so those swaps
        // keep the filters they have. A rebuild that does happen
        // crossfades to the new design with its state adopted, and the
        // gains glide to theirs, so dragging a band never clicks. The
        // first apply snaps: there is no sound to click against yet,
        // and a balance set hard right is hard right from sample one.
        // Unless the song has been playing past the chain untouched:
        // then the gains stand at neutral, and glide from there.
        val before = applied
        val snap = before == null && !heardUntouched
        if (before == null || before.equalizer != p.equalizer || before.bassBoost != p.bassBoost ||
            before.clarity != p.clarity || appliedEqLevel != made.eqLevel
        ) {
            // The cascade the plan allows: a shed or re-admitted
            // equalizer crossfades like a dragged band, never steps.
            cascade?.retarget(p.stages(sampleRate, made.eqLevel), snap)
        }
        appliedEqLevel = made.eqLevel
        appliedWiden = made.spatialWiden
        val balance = p.balance
        val left = if (balance > 0) 1 - balance else 1f
        val right = if (balance < 0) 1 + balance else 1f
        val widen = if (made.spatialWiden) 1f else 0f
        val preamp = p.preampGain(made.eqLevel)
        if (snap) {
            limiter?.snap(made.canBoostOn(channels))
            preampGlide?.snap(preamp)
            leftGlide?.snap(left)
            rightGlide?.snap(right)
            spatialGlide?.snap(widen)
        } else {
            preampGlide?.aim(preamp)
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
                rightGlide?.settled == false || spatialGlide?.settled == false ||
                loudnessGain?.settled == false ||
                // The stereo engines on their way out: cut short, the last
                // effect switched off clicked, and its tail came back later.
                (channels == 2 && (roomMix > 0f || stemMix > 0f || crossfeedEngine?.audible == true))

    /** The stream has been heard without coming through here (the sink passed it on as it was). */
    private var heardUntouched = false

    /** The sink passed a buffer on untouched: the chain's history is no longer what's being heard. */
    fun passedUntouched() {
        heardUntouched = true
        limiter?.stale()
    }

    /**
     * The next song follows in the same format, without a gap: the chain plays on, so the
     * limiter's few milliseconds and a room's tail run across the join. Only what was
     * counted about the song before starts over.
     */
    fun nextSong() {
        silentFrames = 0
        silentFromUs = C.TIME_UNSET
        heardSilentMs = 0L
        // Each song gives the engines a fresh try, as a new format does.
        watchdog?.reset()
        watchdog?.grace(COLD_GRACE_MS)
    }

    /** What a built mixer graph was built for; a change in any of it rebuilds. */
    private data class MixerGraphKey(
        val mixer: MixerParams,
        val room: RoomParams?,
        val rackPresent: Boolean,
        val budgetMacPerSample: Int,
    )

    /**
     * Makes the cost plan for [p] and the watchdog's current verdict,
     * and stands the engines up to match: the rack configured in place
     * (its knobs glide), the stem engine rebuilt only when its tier
     * changes, the mixer graph rebuilt only when its routing changes.
     * Runs on the audio thread when a buffer arrives, like [rebuild];
     * steady state allocates nothing here.
     */
    private fun ensurePlan(p: DspParams): EnginePlan {
        if (!p.watchdog && watchdog?.state != WatchdogState.RUNNING) {
            // Switched off by the listener: the chain stands whole
            // again, and a later switch-on starts from proof, not
            // from a stale shed.
            watchdog?.reset()
        }
        if (planFor != null && planFor !== p) {
            // A different chain stands to be proven: a latched
            // watchdog may try one probation against it.
            watchdog?.retryAfterParamsChange()
            watchdog?.grace(COLD_GRACE_MS)
        }
        val shed = if (p.watchdog) watchdog?.effectiveShedLevel ?: 0 else 0
        plan?.let { if (planFor === p && planKeyShedLevel == shed) return it }
        val first = plan == null
        if (first) watchdog?.grace(COLD_GRACE_MS)
        val before = plan
        val beforeParams = planFor
        // Which engines the plan being replaced actually ran, under the
        // graph that stood for it: compared after the new plan's graph
        // decision so a start or stop resets the right engine.
        val rackWasRunning = rackRunning(before)
        val seriesRoomWasRunning = seriesRoomRunning(before)
        val mixerRoomWasRunning = mixerRoomRunning(before)
        val placementWasRunning = mixerPlacementRunning
        val made = planEngines(p, shedLevel = shed, sampleRate = sampleRate)
        plan = made
        planFor = p
        planKeyShedLevel = shed
        planShedLevel = shed
        planWithinBudget = made.withinBudget
        planTotalMacPerSample = made.totalMacPerSample
        planBudgetMacPerSample = made.budgetMacPerSample
        planDegraded = made.degraded
        if (made.rack != rackConfigured) {
            made.rack?.let { studioRack?.configure(it) }
            if (first && !heardUntouched) studioRack?.snapBypasses()
            rackConfigured = made.rack
        }
        if (made.stemRoom != null && (stemEngine == null || stemTierApplied != made.stemTier)) {
            stemEngine = if (sampleRate > 0) StemRoom(sampleRate, made.stemTier) else null
            stemTierApplied = made.stemTier
            // A new engine starts without history: keep the dry sound
            // until its splitter window fills, then fade it in.
            stemMix = 0f
            stemWarmup = 0
        }
        // Build or drop the mixer graph before the routing below: the
        // reset checks and the report must reflect what actually stands.
        val mixer = made.mixer
        if (mixer == null) {
            mixerGraphKey = null
            mixerGraphBuilt = false
        } else {
            val key = MixerGraphKey(
                mixer = mixer,
                room = if (mixer.roomSend > 0f && made.stemRoom == null) made.room else null,
                rackPresent = made.rack?.anyEnabled == true && mixer.rackSend > 0f,
                budgetMacPerSample = made.budgetMacPerSample,
            )
            if (key != mixerGraphKey) {
                mixerGraphKey = key
                val graph = buildMixerGraph(p, made, key)
                if (graph == null) {
                    // The graph would not build inside its budget or its
                    // routing was refused: the rack (only while its send
                    // is up) and the room fall back to series, each at no
                    // more than the plan counted for it. A routing refusal
                    // never silences a room the listener switched on.
                    mixerSwapper = null
                    mixerGraphBuilt = false
                } else {
                    mixerGraphBuilt = true
                    val swapper = mixerSwapper
                    if (swapper == null) {
                        mixerSwapper = MixerGraphSwapper(graph)
                    } else {
                        // The retired graph is dropped here, off the sample path;
                        // nothing on the audio thread waits for it.
                        swapper.swap(graph)
                    }
                }
            }
        }
        // An engine that stood frozen while its plan stood it down
        // starts clean when it stands again: the tail, rings and
        // envelopes it froze with belong to an older song and must
        // not resurface under the new one. An engine that kept
        // running — the rack moving from series to a send, say —
        // keeps its state, because that sound is still being heard.
        if (made.stemRoom != null && before?.stemRoom == null) {
            stemEngine?.reset()
            stemMix = 0f
            stemWarmup = 0
        }
        if (rackRunning(made) && !rackWasRunning) studioRack?.reset()
        if (seriesRoomRunning(made) && !seriesRoomWasRunning && roomMix <= 0.001f) {
            roomSim?.reset()
        }
        if (mixerRoomRunning(made) && !mixerRoomWasRunning) mixerRoomSim?.reset()
        val placementRunning = mixerRoomRunning(made) && made.room?.placed == true
        if (placementRunning && !placementWasRunning) mixerRoomPlacement?.reset()
        mixerPlacementRunning = placementRunning
        // The orbit's two shapes freeze each other: whichever starts
        // sounding — 3D, or 8D's ear rings — starts clean, while the
        // shared phase integrator travels on from where it stands.
        val spaceHeard = made.orbit && p.spacePeriod > 0f
        val spaceWasHeard = before?.orbit == true && (beforeParams?.spacePeriod ?: 0f) > 0f
        if (spaceHeard && !spaceWasHeard) space?.reset()
        val circleHeard = made.orbit && !spaceHeard
        val circleWasHeard = before?.orbit == true && !spaceWasHeard
        if (circleHeard && !circleWasHeard) {
            earDelay.forEach { it.fill(0f) }
            behindLow.fill(0f)
            earAt = 0
        }
        if (made.loudnessDb != loudnessTargetDb) {
            // The summed gain, split across the gain's two clamps so the
            // total survives: ReplayGain's window first, the rest as trim.
            val replayPart = made.loudnessDb.coerceIn(
                ReplayGainTags.MIN_GAIN_DB, ReplayGainTags.MAX_GAIN_DB,
            )
            loudnessGain?.setTarget(replayPart, made.loudnessDb - replayPart)
            if (first && !heardUntouched) loudnessGain?.snap()
            loudnessTargetDb = made.loudnessDb
        }
        if (reportsPlan) {
            com.opentune.data.NerdStats.onEngines(
                com.opentune.data.EngineReport(
                    roomRequested = p.room != null,
                    roomStanding = seriesRoomRunning(made) || mixerRoomRunning(made),
                    stemStanding = made.stemRoom != null,
                    shedLevel = shed,
                    degraded = made.degraded,
                    channels = channels,
                    sampleRate = sampleRate,
                ),
            )
        }
        return made
    }

    /**
     * The mixer as a graph: the dry bus fed by the chain, the rack and
     * the room as pre-fader sends beside it, each returning to the
     * master at its send level. The room returns wet only — its
     * echoes and tail, never a second copy of the dry sound the dry
     * bus already carries. A placed room also places that dry sound
     * itself, with its own direct-cue engine beside the wet send, so
     * the 3D room still moves the music when the mixer owns it. The
     * rack and room sends tap the chain before that placing, so their
     * wet and rack returns hear the unplaced source. Declared costs are
     * the plan's own, and the builder refuses a graph over the tier's
     * budget — that refusal is the honest fallback to series, never a
     * crash in the sink.
     */
    private fun buildMixerGraph(p: DspParams, made: EnginePlan, key: MixerGraphKey): MixerGraph? {
        val mixer = made.mixer ?: return null
        return try {
            val builder = MixerGraphBuilder(BLOCK_FRAMES, key.budgetMacPerSample)
            val room = key.room
            val placement = if (room?.placed == true) mixerRoomPlacement else null
            val sendSource: String
            if (placement != null && room != null) {
                val placementParams = room
                builder.addBus(BusSpec(id = DRY_SOURCE_BUS, toMaster = false))
                builder.addBus(
                    BusSpec(
                        id = DRY_BUS,
                        gain = mixer.dry.coerceIn(0f, 4f),
                        costMacPerSample = ROOM_PLACEMENT_COST_MAC,
                        processor = object : BusProcessor {
                            override fun process(buffer: FloatArray, offset: Int, frames: Int) {
                                val sim = mixerRoomPlacement
                                if (sim != null) {
                                    var at = offset
                                    repeat(frames) {
                                        mixerFrame[0] = buffer[at]
                                        mixerFrame[1] = buffer[at + 1]
                                        sim.process(mixerFrame, placementParams)
                                        buffer[at] = mixerFrame[0]
                                        buffer[at + 1] = mixerFrame[1]
                                        at += 2
                                    }
                                }
                            }

                            override fun reset() {
                                mixerRoomPlacement?.reset()
                            }
                        },
                    ),
                )
                builder.addSend(
                    SendSpec(DRY_SOURCE_BUS, DRY_BUS, gain = 1f, preFader = true),
                )
                sendSource = DRY_SOURCE_BUS
            } else {
                builder.addBus(BusSpec(id = DRY_BUS, gain = mixer.dry.coerceIn(0f, 4f)))
                sendSource = DRY_BUS
            }
            if (key.rackPresent) {
                builder.addBus(
                    BusSpec(
                        id = RACK_BUS,
                        laneMode = if (mixer.midSide) LaneMode.MID_SIDE else LaneMode.STEREO,
                        costMacPerSample = made.rack?.let(::rackCostMac) ?: 0,
                        processor = object : BusProcessor {
                            override fun process(buffer: FloatArray, offset: Int, frames: Int) {
                                studioRack?.process(buffer, offset, frames)
                            }

                            override fun reset() {
                                studioRack?.reset()
                            }
                        },
                    ),
                )
                builder.addSend(
                    SendSpec(sendSource, RACK_BUS, gain = mixer.rackSend.coerceIn(0f, 4f), preFader = true),
                )
            }
            if (room != null) {
                builder.addBus(
                    BusSpec(
                        id = ROOM_BUS,
                        costMacPerSample = if (placement != null) ROOM_WET_COST_MAC else ROOM_COST_MAC,
                        processor = object : BusProcessor {
                            override fun process(buffer: FloatArray, offset: Int, frames: Int) {
                                val sim = mixerRoomSim
                                if (sim != null) {
                                    var at = offset
                                    repeat(frames) {
                                        mixerFrame[0] = buffer[at]
                                        mixerFrame[1] = buffer[at + 1]
                                        sim.process(mixerFrame, room, wetOnly = true)
                                        buffer[at] = mixerFrame[0]
                                        buffer[at + 1] = mixerFrame[1]
                                        at += 2
                                    }
                                }
                            }

                            override fun reset() {
                                mixerRoomSim?.reset()
                            }
                        },
                    ),
                )
                builder.addSend(
                    SendSpec(sendSource, ROOM_BUS, gain = mixer.roomSend.coerceIn(0f, 4f), preFader = true),
                )
            }
            builder.build()
        } catch (e: Exception) {
            null
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        // Media3 asks for output before any input arrives, and hands over its
        // shared empty buffer to do it. Until this processor first allocates,
        // that is also its own output buffer, and copying it into itself
        // throws. Nothing to process either way.
        if (!inputBuffer.hasRemaining()) return
        val p = params
        val made = ensurePlan(p)
        if (p !== applied || appliedEqLevel != made.eqLevel || appliedWiden != made.spatialWiden) {
            rebuild(p, made)
        }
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
        if ((made.neutralOn(channels) && swapIdle && !smoothing && limiter?.idle != false) || channels == 0) {
            if (gain >= 0.999f || channels == 0) {
                out.put(inputBuffer)
            } else if (isFloat) {
                // The sleep timer's fade, on an otherwise untouched signal.
                while (inputBuffer.remaining() >= 4) out.putFloat(inputBuffer.getFloat() * gain)
            } else {
                var ch = 0
                while (inputBuffer.remaining() >= 2) {
                    if (ch == 0) dither16.nextFrame()
                    out.putShort(dither16.encode(inputBuffer.getShort() / 32768f * gain, ch))
                    ch = if (ch + 1 >= channels) 0 else ch + 1
                }
            }
            out.flip()
            limiter?.stale()
            // A paused watchdog counts blocks toward its cooldown even
            // when the chain it paused had nothing else to do.
            if (p.watchdog && channels > 0) {
                val idleFrames = size / (channels * if (isFloat) 4 else 2)
                if (idleFrames > 0) watchdog?.reportBlock(idleFrames, 0L)
            }
            return
        }
        val bytesPerFrame = channels * if (isFloat) 4 else 2
        val frames = size / bytesPerFrame
        val limit = made.canBoostOn(channels)
        publishOrbitAnchor(p, frames)
        // The watchdog times the whole buffer's work against the time
        // the buffer itself will take to play.
        val startedAt = if (p.watchdog) watchdog?.startBlock() ?: 0L else 0L
        if (channels == 2) {
            // Stereo runs in bounded blocks: the per-frame chain first
            // (preamp, cascade, widen, orbit, crossfeed, room), then
            // the rack, mixer and loudness over the block, then the
            // limiter over what they made. One preallocated block, so
            // steady state allocates nothing whatever the buffer size.
            var left = frames
            while (left > 0) {
                val chunk = minOf(left, BLOCK_FRAMES)
                for (i in 0 until chunk) {
                    frame[0] = if (isFloat) inputBuffer.getFloat() else inputBuffer.getShort() / 32768f
                    frame[1] = if (isFloat) inputBuffer.getFloat() else inputBuffer.getShort() / 32768f
                    if (!swapIdle) swap.process(frame)
                    processFrame(p)
                    block[i * 2] = frame[0]
                    block[i * 2 + 1] = frame[1]
                }
                processBlock(chunk)
                for (i in 0 until chunk) {
                    frame[0] = block[i * 2]
                    frame[1] = block[i * 2 + 1]
                    limiter?.process(frame, limit)
                    val leftOut = frame[0] * gain
                    val rightOut = frame[1] * gain
                    if (isFloat) {
                        out.putFloat(leftOut)
                        out.putFloat(rightOut)
                    } else {
                        dither16.nextFrame()
                        out.putShort(dither16.encode(leftOut, 0))
                        out.putShort(dither16.encode(rightOut, 1))
                    }
                }
                left -= chunk
            }
        } else {
            // The engines are stereo work; other layouts keep the chain
            // they had, limiter included.
            repeat(frames) {
                for (c in 0 until channels) {
                    frame[c] = if (isFloat) inputBuffer.getFloat() else inputBuffer.getShort() / 32768f
                }
                if (!swapIdle) swap.process(frame)
                processFrame(p)
                // A plain level, whatever the layout: without it a mono
                // file played at another loudness than the stereo one before.
                loudnessGain?.processFrame(frame, channels)
                limiter?.process(frame, limit)
                if (!isFloat) dither16.nextFrame()
                for (c in 0 until channels) {
                    val s = frame[c] * gain
                    if (isFloat) out.putFloat(s) else out.putShort(dither16.encode(s, c))
                }
            }
        }
        if (p.watchdog && frames > 0) watchdog?.endBlock(frames, startedAt)
        // Trailing partial frame, if a buffer ever ends mid-frame.
        while (inputBuffer.hasRemaining()) out.put(inputBuffer.get())
        out.flip()
    }

    /**
     * The block stages, in order: the mixer when its graph stands
     * (dry beside the rack and room sends, neither also in series),
     * otherwise the rack in series when [rackRunning]; then the
     * loudness gain; then the finite guard, so nothing a feedback
     * network made can leave as a non-finite sample. A mixer whose
     * graph would not build falls back to the series rack only while
     * its send is up, at its counted cost; the room follows the same
     * rule in the frame path, so nothing uncounted runs.
     */
    private fun processBlock(chunk: Int) {
        val made = plan ?: return
        val graph = if (made.mixer != null) mixerSwapper?.current else null
        if (graph != null) {
            block.copyInto(graph.inputBuffer(DRY_BUS), 0, 0, chunk * 2)
            graph.process(block, chunk)
        } else if (rackRunning(made)) {
            studioRack?.process(block, 0, chunk)
        }
        loudnessGain?.process(block, 0, chunk)
        FiniteGuard.sanitize(block, 0, chunk * 2)
    }

    /**
     * Whether the plan routes the room as a mixer send. Whether it
     * actually stands as that send depends on the graph building
     * ([mixerRoomRunning]); a refused graph lets the series room run
     * when the send is up, at the same counted room cost.
     */
    private fun roomInMixer(made: EnginePlan): Boolean =
        made.mixer != null && made.mixer.roomSend > 0f && made.room != null &&
                made.stemRoom == null

    /** Whether the rack actually sounds under [made]: in series, or as a send with its send up. */
    private fun rackRunning(made: EnginePlan?): Boolean =
        made?.rack?.anyEnabled == true && (made.mixer == null || made.mixer.rackSend > 0f)

    /** Whether the series room engine sounds under [made], including a refused mixer's fallback. */
    private fun seriesRoomRunning(made: EnginePlan?): Boolean =
        made != null && made.room != null && made.stemRoom == null &&
            (made.mixer == null || (!mixerGraphBuilt && made.mixer.roomSend > 0f))

    /** Whether the mixer-send room engine actually sounds under [made]. */
    private fun mixerRoomRunning(made: EnginePlan?): Boolean =
        made != null && mixerGraphBuilt && roomInMixer(made)

    /**
     * Whether a built mixer graph owns the room routing, send up or
     * down; a refused graph leaves the series room in charge when its
     * send is up.
     */
    private fun mixerOwnsRoom(made: EnginePlan): Boolean = made.mixer != null && mixerGraphBuilt

    // Float to 16-bit is [Dither16]'s work, the same one the sink
    // converts with: triangular dither and noise shaping, done only
    // where the float signal has to become 16-bit, so hi-res stays
    // clean and the two conversions can never drift apart.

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
        val period = if (plan?.orbit == true) orbitPeriod(p) else 0f
        if (period > 0f) {
            // The limiter delays the sound by its lookahead, so the
            // phase this buffer starts at is heard that much later:
            // anchor it where it will be heard, and the picture
            // stands where the sound stands. The heard position the
            // picture queries already stands behind the player's
            // clock by the stem room's latency, so that delay is not
            // counted again here.
            val heardUs = startUs + if (plan?.canBoostOn(channels) == true) limiter?.delayUs ?: 0L else 0L
            OrbitTurn.publish(heardUs, orbitPhase, orbitTiltPhase, period, songRate)
        }
    }

    private fun processFrame(p: DspParams) {
        // The frame is judged before anything hears it: a non-finite
        // sample is silence for that frame, so no cascade, ring or
        // feedback network downstream can be poisoned by it and stay
        // silent for the rest of the song.
        for (c in 0 until channels) {
            if (!frame[c].isFinite()) frame[c] = 0f
        }
        // Every glide steps every frame, stereo or not, so none is left
        // travelling forever on a mono stream.
        val pre = preampGlide?.next() ?: p.preampGain(plan?.eqLevel ?: EqLevel.FULL)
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
            val made = plan
            // 3D takes over from 8D, as before; either way the one
            // integrator advances first and the frame is placed at
            // the phase it lands on.
            val period = if (made?.orbit == true) orbitPeriod(p) else 0f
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
            // Headphone feeding before the room, and standing down
            // while a room or the orbit already places the sound at
            // the ears: two sets of ear cues would double. The plan
            // already worked out which of those stands, so the frame
            // path asks nothing and copies nothing. The engine is fed
            // while it is still gliding out after a switch-off too,
            // or the glide would be cut and the switch would snap.
            if (made != null &&
                (made.crossfeedEffective.mode != CrossfeedMode.OFF || crossfeedEngine?.audible == true)
            ) {
                crossfeedEngine?.process(frame, 2, made.crossfeedEffective)
            }
            // The stem room instead of the placed room while it stands;
            // the placed room otherwise, unless the mixer owns it as a
            // send (or owns the routing with the send turned down). The
            // stem room fades in and out over the same 30 ms as the room
            // and stays fed while fading out, so enabling, disabling or
            // changing its tier never snaps the sound.
            val stem = made?.stemRoom
            if (stem != null) lastStemParams = stem
            val engine = stemEngine
            if (stem != null && engine != null && stemWarmup < engine.latencyFrames) {
                // Fill the splitter window before fading in: the dry
                // sound stands whole while the engine has no history,
                // instead of fading into the window's first silence.
                stemFrame[0] = frame[0]
                stemFrame[1] = frame[1]
                engine.process(stemFrame, stem)
                stemWarmup++
                roomMix = 0f
            } else {
                val stemTarget = if (stem != null) 1f else 0f
                if (stemMix != stemTarget) {
                    stemMix += (stemTarget - stemMix) * stemMixAlpha
                    if (kotlin.math.abs(stemTarget - stemMix) < 0.001f) stemMix = stemTarget
                }
                val heardStem = stem ?: lastStemParams
                if (heardStem != null && stemMix > 0f) {
                    stemFrame[0] = frame[0]
                    stemFrame[1] = frame[1]
                    engine?.process(stemFrame, heardStem)
                    if (stemMix >= 1f) {
                        frame[0] = stemFrame[0]
                        frame[1] = stemFrame[1]
                    } else {
                        frame[0] += (stemFrame[0] - frame[0]) * stemMix
                        frame[1] += (stemFrame[1] - frame[1]) * stemMix
                    }
                    roomMix = 0f
                } else if (made == null || !mixerOwnsRoom(made)) {
                    val room = when {
                        made == null -> p.room
                        made.mixer != null && made.mixer.roomSend <= 0f -> null
                        else -> made.room
                    }
                    if (room != null) lastRoomParams = room
                    val target = if (room != null) 1f else 0f
                    if (roomMix != target) {
                        roomMix += (target - roomMix) * roomMixAlpha
                        if (kotlin.math.abs(target - roomMix) < 0.001f) roomMix = target
                    }
                    val heard = room ?: lastRoomParams
                    if (heard != null && roomMix > 0f) {
                        roomFrame[0] = frame[0]
                        roomFrame[1] = frame[1]
                        roomSim?.process(roomFrame, heard)
                        if (roomMix >= 1f) {
                            frame[0] = roomFrame[0]
                            frame[1] = roomFrame[1]
                        } else {
                            frame[0] += (roomFrame[0] - frame[0]) * roomMix
                            frame[1] += (roomFrame[1] - frame[1]) * roomMix
                        }
                    }
                } else {
                    roomMix = 0f
                }
            }
            frame[0] *= leftGain
            frame[1] *= rightGain
        }
        // And judged again on the way out, for the layouts the block
        // guard does not cover: nothing non-finite leaves the chain.
        for (c in 0 until channels) {
            if (!frame[c].isFinite()) frame[c] = 0f
        }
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

    /** Whether the chain for [p] can boost under the plan in force, with fallbacks for a pending swap. */
    private fun effectiveCanBoost(p: DspParams): Boolean {
        val made = plan
        if (made != null && planFor === p) return made.canBoostOn(channels)
        return if (channels == 2) p.canBoost else p.eqCanBoost(EqLevel.FULL)
    }

    override fun onFlush() {
        heardUntouched = false
        silentFrames = 0
        silentFromUs = C.TIME_UNSET
        heardSilentMs = 0L
        cascade?.reset()
        limiter?.snap(effectiveCanBoost(applied ?: params))
        // A seek lands with the gains standing where they belong, not
        // gliding in from wherever the last song left them.
        applied?.let { p ->
            preampGlide?.snap(p.preampGain(plan?.eqLevel ?: EqLevel.FULL))
            val balance = p.balance
            leftGlide?.snap(if (balance > 0) 1 - balance else 1f)
            rightGlide?.snap(if (balance < 0) 1 + balance else 1f)
            spatialGlide?.snap(if (plan?.spatialWiden ?: p.spatial) 1f else 0f)
        }
        bass?.reset()
        space?.reset()
        roomSim?.reset()
        crossfeedEngine?.reset()
        stemEngine?.reset()
        stemMix = 0f
        stemWarmup = 0
        studioRack?.reset()
        mixerRoomSim?.reset()
        mixerRoomPlacement?.reset()
        mixerSwapper?.current?.reset()
        // A seek lands at the loudness the song already had.
        loudnessGain?.snap()
    }

    override fun onReset() {
        cascade = null
        limiter = null
        crossfeedEngine = null
        stemEngine = null
        lastStemParams = null
        stemMix = 0f
        stemWarmup = 0
        studioRack = null
        mixerRoomSim = null
        mixerRoomPlacement = null
        mixerPlacementRunning = false
        loudnessGain = null
        watchdog = null
        plan = null
        planFor = null
        planKeyShedLevel = null
        appliedEqLevel = null
        appliedWiden = null
        planWithinBudget = true
        planTotalMacPerSample = 0
        planBudgetMacPerSample = 0
        planDegraded = emptyList()
        planShedLevel = 0
        mixerSwapper = null
        mixerGraphKey = null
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
        /** Frames per block the rack, mixer and loudness run over. */
        private const val BLOCK_FRAMES = 4096

        /** Cold-start watchdog grace after a configure or a parameters change. */
        private const val COLD_GRACE_MS = 1_500L
        private const val DRY_SOURCE_BUS = "dry-source"
        private const val DRY_BUS = "dry"
        private const val RACK_BUS = "rack"
        private const val ROOM_BUS = "room"
        /** The behind-the-head dullness, as a time constant: 0.25 a sample at 48 kHz. */
        private const val BEHIND_TAU_MS = 0.0724f
        /** Never quite full scale, so the output can't clip after conversion. */
        const val CEILING = com.opentune.playback.dsp.CEILING

        /** Transparent below the knee, then rounds peaks toward [CEILING] instead of clipping them. */
        fun softLimit(x: Float): Float = softLimitSample(x)
    }
}
