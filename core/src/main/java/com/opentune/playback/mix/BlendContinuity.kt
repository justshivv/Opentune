package com.opentune.playback.mix

/** Buffering or a user pause must not consume the audible blend's duration. */
internal fun blendCanAdvance(outPlaying: Boolean, inPlaying: Boolean, outgoingEnded: Boolean): Boolean =
    inPlaying && (outPlaying || outgoingEnded)

/** Keep whichever stream is still audible while the other buffers; leave pauses alone. */
internal fun bufferingGains(outPlaying: Boolean, inPlaying: Boolean): Pair<Float, Float>? = when {
    outPlaying && !inPlaying -> 1f to 0f
    inPlaying && !outPlaying -> 0f to 1f
    else -> null
}

/** Limits gain changes during recovery from buffering, without changing the planned curve. */
internal class BlendLevels(outgoing: Float = 1f, incoming: Float = 0f) {
    var outgoing = outgoing
        private set
    var incoming = incoming
        private set

    fun towards(out: Float, into: Float, elapsedMs: Long): Pair<Float, Float> {
        val step = elapsedMs.coerceIn(0, 100).toFloat() / 180f
        outgoing += (out.coerceIn(0f, 1f) - outgoing).coerceIn(-step, step)
        incoming += (into.coerceIn(0f, 1f) - incoming).coerceIn(-step, step)
        return outgoing to incoming
    }
}

/**
 * What the guard (see [guardGains]) adds over the planned volumes, let go of over [releaseMs] once
 * the silence that called for it ends, so a song coming back from a long break doesn't have the
 * other ducked under it at once; and the incoming song held up for good only once the outgoing one
 * is over ([outGone]: ended, or silent for [GUARD_GONE_MS] as heard). It used to be held up for
 * good the first time the guard stepped in, after a moment's quiet, and from then on the "blend"
 * was the next song at full over the end of the last one.
 */
internal class GuardHold(private val releaseMs: Float = 800f) {
    private var outLift = 0f
    private var inLift = 0f
    var gone = false
        private set

    /** The volumes to set: [planned] as the plan has them, [guarded] as the guard would, [elapsedMs] since the last call. */
    fun volumes(planned: Pair<Float, Float>, guarded: Pair<Float, Float>, elapsedMs: Long, outGone: Boolean): Pair<Float, Float> {
        if (outGone) gone = true
        val fall = elapsedMs.coerceIn(0, 100) / releaseMs
        outLift = kotlin.math.max(guarded.first - planned.first, outLift - fall).coerceAtLeast(0f)
        inLift = kotlin.math.max(guarded.second - planned.second, inLift - fall).coerceAtLeast(0f)
        val o = (planned.first + outLift).coerceIn(0f, 1f)
        val i = if (gone) 1f else (planned.second + inLift).coerceIn(0f, 1f)
        return o to i
    }
}

/**
 * The transition view's clock through a blend, on the playing song's time line. It starts
 * where the playing song really was when the next song started sounding ([outMs]), and
 * moves on as the next song plays from where it really was then ([inMs]), so a blend that
 * started late doesn't send it back to the planned mix point. It never goes back: a seek
 * that puts the next song on the beat moves it on from where it was, never back.
 */
internal class BlendClock(private val outMs: Long, private val inMs: Long, private val outSpeed: Float) {
    private var shown = outMs
    private var lift = 0L

    /** The time to show while the next song is at [inNowMs]. */
    fun at(inNowMs: Long): Long {
        val t = outMs + ((inNowMs - inMs) * outSpeed).toLong() + lift
        if (t < shown) {
            lift += shown - t
            return shown
        }
        shown = t
        return t
    }
}
