package com.opentune.data.reco

import android.content.Context
import android.content.SharedPreferences

/**
 * How this listener takes to what the queue offers, learned over every session and kept on the
 * phone: how often they let a song by an artist new to them play, against one they know. Each
 * AutoPlay song moves it a little ([RATE]), so it follows them as their habits change, and
 * [discovery] turns it into how much new music the queue should bring.
 */
object ListeningHabits {
    /** How far each listen moves the rates: about the last hundred listens count. */
    private const val RATE = 0.02
    private const val START_NEW = 0.5
    private const val START_KNOWN = 0.7

    @Volatile private var newRate = START_NEW
    @Volatile private var knownRate = START_KNOWN
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        val p = context.getSharedPreferences("taste_model", Context.MODE_PRIVATE)
        prefs = p
        newRate = p.getFloat("habit_new", START_NEW.toFloat()).toDouble()
        knownRate = p.getFloat("habit_known", START_KNOWN.toFloat()).toDouble()
    }

    /** An AutoPlay song by an artist [familiar] or not was let play ([through]) or skipped. */
    fun observe(familiar: Boolean, through: Boolean) {
        val x = if (through) 1.0 else 0.0
        if (familiar) knownRate += RATE * (x - knownRate) else newRate += RATE * (x - newRate)
        prefs?.edit()?.putFloat("habit_new", newRate.toFloat())?.putFloat("habit_known", knownRate.toFloat())?.apply()
    }

    /**
     * The share of AutoPlay's songs to bring from artists new to the listener: three in ten to
     * start, less for someone who skips new artists more than known ones, more for someone who
     * lets them play as often.
     */
    fun discovery(): Double = discoveryFor(newRate, knownRate)

    /** How often an AutoPlay song by a new artist is let play, and one by an artist they know: 0..1 each. */
    fun rates(): Pair<Double, Double> = newRate to knownRate

    internal fun discoveryFor(newRate: Double, knownRate: Double): Double {
        val ratio = (newRate + 0.1) / (knownRate + 0.1)
        val start = (START_NEW + 0.1) / (START_KNOWN + 0.1)
        return (ListeningSession.Snapshot.DISCOVERY * ratio / start)
            .coerceIn(ListeningSession.Snapshot.MIN_DISCOVERY, ListeningSession.Snapshot.MAX_DISCOVERY)
    }

    internal fun reset() { newRate = START_NEW; knownRate = START_KNOWN }
}
