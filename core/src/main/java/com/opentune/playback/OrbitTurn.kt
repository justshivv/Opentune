package com.opentune.playback.dsp

import kotlin.math.PI

/**
 * Where the orbit stands, as one anchor and one formula.
 *
 * The DSP integrates the turn sample by sample. Before each buffer
 * it publishes a single anchor here: the song position that buffer
 * starts at, the phase at that position, the period it is turning
 * at, and how fast the song position itself advances (playback
 * speed included). A picture of the orbit then asks for the phase
 * at the position being heard:
 *
 *     phase(heard) = anchorPhase
 *         + 2π · (heard − anchor) / (period · rate)
 *
 * That is the whole system. No ring of stamps to search, no
 * correction loop pulling the point around, nothing that can be
 * half-alive: while period and rate hold, the formula is exact in
 * either direction, so the anchor may sit ahead of the ear by the
 * output's whole lead and the picture still stands where the
 * sound stands. A seek, a speed change or a mode switch simply
 * re-anchors on the next buffer. Paused, the heard position
 * stands still and so does the phase. Before the first anchor —
 * the effect just switched on, nothing processed yet — the
 * picture falls back to the same formula from the song's head, so
 * it turns with the position instead of waiting dim for a stamp
 * that may be a buffer away.
 */
object OrbitTurn {
    /** One published anchor; replaced whole, never mutated. */
    class Anchor(
        val songUs: Long,
        val phase: Double,
        val tiltPhase: Double,
        val periodSeconds: Float,
        val rate: Double,
    )

    @Volatile
    var anchor: Anchor? = null
        private set

    fun publish(songUs: Long, phase: Double, tiltPhase: Double, periodSeconds: Float, rate: Double) {
        anchor = Anchor(songUs, phase, tiltPhase, periodSeconds, rate)
    }

    /**
     * The phase at heard position [heardMs] under a turn of
     * [periodSeconds], written into [into] as (phase, tiltPhase),
     * unwrapped radians. Uses the published anchor when it was
     * turning at this period; otherwise the song's head is the
     * anchor, which is exact until the first buffer lands.
     */
    fun phaseAt(heardMs: Long, periodSeconds: Float, into: DoubleArray) {
        val a = anchor
        if (a != null && a.periodSeconds == periodSeconds && a.rate > 0.0) {
            val songSeconds = (heardMs * 1_000L - a.songUs) / 1_000_000.0
            val turn = 2.0 * PI * songSeconds / (periodSeconds * a.rate)
            into[0] = a.phase + turn
            into[1] = a.tiltPhase + turn / 3.0
        } else {
            val turn = 2.0 * PI * (heardMs / 1_000.0) / periodSeconds
            into[0] = turn
            into[1] = turn / 3.0
        }
    }

    /** How fast the song position advances, for a picture carrying it between readings. */
    fun rate(): Double = anchor?.rate ?: 1.0
}
