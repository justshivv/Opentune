package com.opentune.playback.dsp

import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.tanh

/**
 * Transparent below the knee, then rounds peaks toward the ceiling
 * instead of clipping them. This was the chain's only limiter; it now
 * guards just the few milliseconds while the lookahead limiter engages
 * or leaves, where a crossfade between dry and delayed signal could
 * otherwise overshoot for a moment.
 */
internal fun softLimitSample(x: Float): Float {
    val a = abs(x)
    if (a <= KNEE) return x
    val over = ((a - KNEE) / (CEILING - KNEE)).toDouble()
    return sign(x) * (KNEE + (CEILING - KNEE) * tanh(over).toFloat())
}

private const val KNEE = 0.85f

/** Never quite full scale, so the output can't clip after conversion. */
internal const val CEILING = 0.98f

/**
 * The chain's limiter: a 4 ms lookahead, a 25 ms hold and a 150 ms
 * release, one linked gain for every channel so the stereo image
 * never tilts. It runs only while something in the chain can boost;
 * cuts-only and neutral signal never enter it and stay bit-exact.
 *
 * How the ceiling is guaranteed, not hoped for: the signal is delayed
 * by the lookahead, and each incoming frame states the gain it needs
 * (ceiling over its peak, capped at 1). A sliding minimum over the
 * delay window — a monotonic deque, amortised O(1) a frame — is the
 * gain the window demands. The applied gain attacks toward that
 * demand at a bounded slope of one full turn per lookahead, so by the
 * time any frame leaves the delay the gain has had the whole
 * lookahead to reach what that frame needs: the output cannot pass
 * the ceiling. While the signal still demands reduction the hold
 * timer keeps refreshing; once it stops, the gain holds for 25 ms
 * before releasing, so a loud passage is one smooth duck instead of
 * pumping between beats. Below the ceiling the gain is exactly 1 and
 * the limiter is a pure delay, sample for sample.
 *
 * Engaging and leaving crossfade over the lookahead between the dry
 * signal and the delayed limited one, with [softLimitSample] guarding
 * the mix, so toggling a boost neither clicks nor overshoots. While
 * idle the delay ring still records history (a few writes a frame,
 * output untouched), so engaging crossfades from the sound as it
 * stands, not from stale audio. That history is seeded into the
 * sliding minimum as engaging starts: the last history frame leaves
 * the delay in the same frame the engage reaches 1, where the soft
 * limit no longer guards the mix, so its required gain must already
 * be demanded or a loud transient just before the engage would
 * leave un-limited. A non-finite sample is written as silence: it
 * can neither pass nor poison the gain, idle or engaged.
 *
 * Bounded by construction: fixed rings sized by time, no allocation
 * after construction, a handful of operations a frame.
 */
internal class LookaheadLimiter(
    private val channels: Int,
    sampleRate: Int,
    private val ceiling: Float = CEILING,
) {
    /** Frames of lookahead; the delay the heard-position anchor compensates. */
    val lookaheadFrames: Int = maxOf(1, (LOOKAHEAD_MS * sampleRate + 500) / 1000)
    val delayUs: Long = lookaheadFrames * 1_000_000L / sampleRate.coerceAtLeast(1)

    private val delay: Array<FloatArray> = Array(channels) { FloatArray(lookaheadFrames) }
    private var at: Int = 0

    // The sliding minimum's monotonic deque: frame indices and their
    // required gains, oldest at the head, in fixed rings.
    private val dequeIndex = LongArray(lookaheadFrames + 2)
    private val dequeValue = FloatArray(lookaheadFrames + 2)
    private var dequeHead: Int = 0
    private var dequeTail: Int = 0
    private var frameIndex: Long = 0

    /** The gain being applied now; 1 is untouched. Read by tests. */
    var gain: Float = 1f
        private set

    private var holdLeft: Int = 0
    private val holdFrames: Int = maxOf(1, (HOLD_MS * sampleRate + 500) / 1000)
    private val releaseAlpha: Float = glideAlpha(RELEASE_TAU_MS, sampleRate)

    /** Frames of the sound as it stands now that [delay] holds, up to the whole of it. */
    private var recorded: Int = 0

    // 0 is fully dry, 1 fully limited; travels over one lookahead.
    private var engage: Float = 0f
    private var engageTarget: Float = 0f

    /** True when the limiter is fully out and the signal needn't run. */
    val idle: Boolean get() = engage == 0f && engageTarget == 0f

    /** Stands engaged or idle at once, history cleared: first apply, flush. */
    fun snap(enabled: Boolean) {
        engage = if (enabled) 1f else 0f
        engageTarget = engage
        delay.forEach { it.fill(0f) }
        // Engaged from the first sample, the silence before it is the history there is.
        recorded = if (enabled) lookaheadFrames else 0
        at = 0
        dequeHead = 0
        dequeTail = 0
        gain = 1f
        holdLeft = 0
    }

    /** The sound went on without coming through here: what was recorded is old. */
    fun stale() {
        if (idle) recorded = 0
    }

    /**
     * Runs [frame] through the limiter in place. With [enabled] false
     * the frame leaves dry (after the leaving crossfade); the delay
     * ring still records it as history for the next engage.
     */
    fun process(
        frame: FloatArray,
        enabled: Boolean,
    ) {
        engageTarget = if (enabled) 1f else 0f
        if (idle) {
            record(frame)
            return
        }
        if (engage == 0f && recorded < lookaheadFrames) {
            // Nothing true to crossfade to yet: engaging now faded into
            // silence or old sound. The soft limit guards these few
            // milliseconds while the delay fills with what is heard.
            record(frame)
            for (c in 0 until channels) frame[c] = softLimitSample(frame[c])
            return
        }
        if (engage == 0f && engageTarget > 0f) seedHistory()
        val step = 1f / lookaheadFrames
        engage =
            when {
                engage < engageTarget -> minOf(engageTarget, engage + step)
                engage > engageTarget -> maxOf(engageTarget, engage - step)
                else -> engage
            }
        var peak = 0f
        for (c in 0 until channels) {
            val a = abs(finite(frame[c]))
            if (a > peak) peak = a
        }
        val required = if (peak <= ceiling) 1f else ceiling / peak
        pushRequired(required)
        val demand = dequeValue[dequeHead]
        when {
            demand < gain -> {
                gain = maxOf(demand, gain - step)
                holdLeft = holdFrames
            }

            gain < 1f && demand <= gain + HOLD_EPSILON -> {
                holdLeft = holdFrames
            }

            holdLeft > 0 -> {
                holdLeft--
            }

            else -> {
                gain = minOf(demand, gain + (demand - gain) * releaseAlpha)
            }
        }
        for (c in 0 until channels) {
            val limited = delay[c][at] * gain
            val dry = finite(frame[c])
            delay[c][at] = dry
            frame[c] =
                if (engage >= 1f) {
                    limited
                } else {
                    softLimitSample(dry + (limited - dry) * engage)
                }
        }
        at = (at + 1) % lookaheadFrames
        if (idle) {
            // Fully out: the next engage starts from a clean gain and
            // an empty window, crossfading from the recorded history.
            gain = 1f
            holdLeft = 0
            dequeHead = 0
            dequeTail = 0
        }
    }

    /** Writes [frame] into the delay as history; the frame itself leaves as it came. */
    private fun record(frame: FloatArray) {
        for (c in 0 until channels) {
            frame[c] = finite(frame[c])
            delay[c][at] = frame[c]
        }
        at = (at + 1) % lookaheadFrames
        if (recorded < lookaheadFrames) recorded++
    }

    /**
     * Demands the gain the recorded history needs, as one entry
     * standing for the last history frame: it stays in the window
     * until that frame has left the delay, which is the frame the
     * engage completes, so the gain has the whole engage to attack
     * to it. The deque is empty here — cleared when the limiter
     * last stood fully out, or by [snap] — and frames that entered
     * while engaging, engaged or leaving were each pushed as they
     * came, so only idle history ever needs seeding.
     */
    private fun seedHistory() {
        var peak = 0f
        for (c in 0 until channels) {
            for (slot in delay[c]) {
                val a = abs(slot)
                if (a > peak) peak = a
            }
        }
        if (peak <= ceiling) return
        dequeIndex[0] = frameIndex - 1
        dequeValue[0] = ceiling / peak
        dequeHead = 0
        dequeTail = 1
    }

    /** Enters [required] into the sliding minimum over the delay window. */
    private fun pushRequired(required: Float) {
        val size = dequeIndex.size
        // Frames older than the delay window leave first, so the ring
        // never holds more than the window's lookahead + 1 entries.
        while (dequeTail != dequeHead && dequeIndex[dequeHead] < frameIndex - lookaheadFrames) {
            dequeHead = (dequeHead + 1) % size
        }
        while (dequeTail != dequeHead) {
            val back = (dequeTail - 1 + size) % size
            if (dequeValue[back] < required) break
            dequeTail = back
        }
        dequeIndex[dequeTail] = frameIndex
        dequeValue[dequeTail] = required
        dequeTail = (dequeTail + 1) % size
        frameIndex++
    }

    private fun finite(x: Float): Float = if (x.isFinite()) x else 0f

    private companion object {
        const val LOOKAHEAD_MS = 4
        const val HOLD_MS = 25
        const val RELEASE_TAU_MS = 150f
        const val HOLD_EPSILON = 1e-6f
    }
}
