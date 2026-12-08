package com.opentune.playback.mix

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * That a blend sounds like one: both songs heard together through the overlap at the plan's
 * equal-power levels, the next song not brought straight up by a break in the last one, nor by
 * an ending only a little quieter than the rest of it, nor by a reading that stops short; the
 * last song never played on at full and then dropped to a long quiet intro; and the guard
 * still stepping in when the last song really stops early. Played offline (see [MixBench]).
 */
class AutomixBlendTest {
    private val next = SynthSong(200_000, bpm = 120.0, firstBeatMs = 320.0, musicFromMs = 300, seed = 31)

    /** The plan's equal-power gain for the incoming song at [q], before anything fills it in. */
    private fun equalPowerIn(plan: MixPlan, q: Float): Float =
        blendGains(q, plan.outFades, plan.inEases).second * levelTrims(plan.levelDb, q).second

    private fun equalPowerOut(plan: MixPlan, q: Float): Float =
        blendGains(q, plan.outFades, plan.inEases).first * levelTrims(plan.levelDb, q).first

    /** How far, at most, the incoming song's volume ran over its equal-power level up to [toQ] of the blend, and where. */
    private fun overPlan(r: MixBench.Result, toQ: Float = 0.85f): Pair<Float, Float> {
        var worst = 0f
        var at = 0f
        for (k in r.inRest.indices) {
            val t = r.t0Ms + k * 10.0
            val q = ((t - r.rampFromMs) / r.rampMs).toFloat()
            if (q < 0f || q > toQ) continue
            val over = r.inRest[k] - equalPowerIn(r.plan, q)
            if (over > worst) { worst = over; at = q }
        }
        return worst to at
    }

    private fun gainAt(r: MixBench.Result, gains: FloatArray, q: Float): Float =
        gains[((r.rampFromMs + q * r.rampMs - r.t0Ms) / 10).toInt()]

    private fun play(a: SynthSong, b: SynthSong, options: AutomixOptions = AutomixOptions(), ending: Ending? = a.ending(), opening: Opening? = b.opening()): MixBench.Result {
        val plan = automixPlan(a.durationMs, ending, opening, options)
        return MixBench.play(a, b, plan, soundEndsMs = ending?.endMs)
    }

    @Test fun breaksInTheOutgoingSongLeaveTheBlendAsPlanned() {
        // A stop on the last beat of every bar (400 ms of nothing, under -50 dBFS), and once a
        // beat's stop at 90 BPM, all through the last 20 s.
        val breaks = (176_000L..192_000L step 2_000L).map { bar -> bar - 450 to bar - 50 } + (184_300L to 184_970L)
        val a = SynthSong(200_000, bpm = 120.0, firstBeatMs = 0.0, musicToMs = 192_000, seed = 32, breaks = breaks)
        for (options in listOf(AutomixOptions(), AutomixOptions(lengthMs = 8_000))) {
            val r = play(a, next, options)
            val (over, at) = overPlan(r)
            println("breaks, ${options.lengthMs ?: "auto"}: ramp ${r.rampFromMs}+${r.rampMs}, incoming over its equal-power level by $over at $at")
            assertTrue("the next song came up over the plan by $over at ${(at * 100).toInt()}%", over <= 0.1f)
            // Both heard through the middle of it, the outgoing one too.
            assertTrue(gainAt(r, r.outRest, 0.4f) >= equalPowerOut(r.plan, 0.4f) - 0.05f)
            // The breaks are the song's own; once the next song is half in, none is heard as a gap.
            assertEquals(0L, MixBench.longestGapMs(r, r.rampFromMs + r.rampMs / 2.0, r.rampFromMs + r.rampMs + 4_000.0))
        }
    }

    @Test fun anEndingALittleQuieterThanTheSongIsBlendedNotJumpedOver() {
        // The last 16 s 5 dB under the rest: a softer last chorus.
        val a = SynthSong(200_000, bpm = 120.0, firstBeatMs = 0.0, musicToMs = 192_000, seed = 33, quieterFromMs = 176_000, quieterDb = -5.0)
        for (options in listOf(AutomixOptions(), AutomixOptions(lengthMs = 8_000))) {
            val r = play(a, next, options)
            val (over, at) = overPlan(r)
            println("quieter ending, ${options.lengthMs ?: "auto"}: incoming over its equal-power level by $over at $at")
            assertTrue("the next song came up over the plan by $over at ${(at * 100).toInt()}%", over <= 0.1f)
            assertTrue("at 10% the next song is at ${gainAt(r, r.inRest, 0.1f)}", gainAt(r, r.inRest, 0.1f) <= 0.3f)
        }
    }

    @Test fun aReadingThatStopsShortOfTheBlendKeepsItsLevels() {
        // Data saver: only the next song's first 10 s read, and a 12 s blend runs past them; and a
        // reading of 6 s that broke off.
        for (span in listOf(10_000L, 6_000L)) {
            val opening = next.features(0, span).let { (f, c) -> analyzeOpening(f, c) }!!
            val r = play(SynthSong(200_000, bpm = 120.0, firstBeatMs = 0.0, musicToMs = 192_000, seed = 34), next,
                AutomixOptions(lengthMs = 12_000), opening = opening)
            val (over, at) = overPlan(r, toQ = 0.95f)
            println("reading of $span ms: incoming over its equal-power level by $over at $at (curve ${r.plan.inLevels})")
            assertTrue("the next song came up over the plan by $over at ${(at * 100).toInt()}%", over <= 0.1f)
        }
        // The level a curve gives outside what it covers is its nearest point's, never nothing.
        val c = LevelCurve(1_000, 50, floatArrayOf(0f, 0.5f, 1f, 1f))
        assertEquals(0f, c.at(0), 0f)
        assertEquals(1f, c.at(60_000), 0f)
        assertEquals(1f, c.peak(1_000, 1_200), 0f)
    }

    @Test fun aLongQuietIntroIsBlendedIntoNotDroppedOnto() {
        // 25 s of pad and hats before the drums: far longer than any blend over a song that stops.
        val intro = SynthSong(200_000, bpm = 120.0, firstBeatMs = 25_400.0, musicFromMs = 400, introMs = 25_000, seed = 35)
        val a = SynthSong(200_000, bpm = 120.0, firstBeatMs = 0.0, musicToMs = 192_000, seed = 36)
        val r = play(a, intro)
        assertFalse(r.plan.notes.toString(), r.plan.holdOut)
        // The outgoing song goes the way an equal-power blend takes it, not held at full to the end.
        val late = gainAt(r, r.outRest, 0.8f)
        assertTrue("outgoing at $late at 80%", late <= equalPowerOut(r.plan, 0.8f) + 0.15f)
        // No cliff: the sound falls from one song to the intro gradually.
        val lv = MixBench.levels(r, r.out, r.rampFromMs.toDouble(), r.rampFromMs + r.rampMs + 1_000.0)
        var steepest = 0.0
        for (i in 5 until lv.size) steepest = max(steepest, lv[i - 5] - lv[i])
        println("long intro: ramp ${r.rampFromMs}+${r.rampMs}, steepest fall over 250 ms ${"%.1f".format(steepest)} dB, outgoing at 80%: $late")
        assertTrue("fell $steepest dB in 250 ms", steepest <= 6.0)
        assertEquals(0L, MixBench.longestGapMs(r, r.plan.mixAtMs - 2_000.0, r.rampFromMs + r.rampMs + 4_000.0))
        // An intro the blend covers still has the outgoing song held over it.
        assertTrue(automixPlan(a.durationMs, a.ending(), SynthSong(200_000, bpm = 120.0, firstBeatMs = 8_400.0, musicFromMs = 400, introMs = 8_000, seed = 6).opening()).holdOut)
    }

    @Test fun theGuardStillStepsInWhenTheSongReallyStopsEarly() {
        // The reading says the song stops at 3:12; it stops at 3:09, under the blend.
        val read = SynthSong(200_000, bpm = 120.0, firstBeatMs = 0.0, musicToMs = 192_000, seed = 37).ending()!!
        val a = SynthSong(200_000, bpm = 120.0, firstBeatMs = 0.0, musicToMs = 189_000, seed = 37)
        val r = play(a, next, AutomixOptions(lengthMs = 8_000), ending = read)
        assertTrue("the blend runs over the stop: ${r.rampFromMs}+${r.rampMs}", r.rampFromMs < 188_000 && r.rampFromMs + r.rampMs > 191_000)
        // All the way up within a second and a half and a little of the silence being heard.
        val k = ((189_000 + GUARD_FULL_MS + 300 - r.t0Ms) / 10).toInt()
        println("stops early: incoming at ${r.inRest[k]} by ${189_000 + GUARD_FULL_MS + 300} ms")
        assertTrue("incoming at ${r.inRest[k]}", r.inRest[k] >= 0.97f)
        // And not before the silence is heard for longer than a break.
        val early = ((189_000 + GUARD_SILENT_MS - r.t0Ms) / 10).toInt()
        val q = ((189_000.0 + GUARD_SILENT_MS - r.rampFromMs) / r.rampMs).toFloat()
        assertTrue(r.inRest[early] <= equalPowerIn(r.plan, q) + 0.1f)
        assertEquals(0L, MixBench.longestGapMs(r, r.plan.mixAtMs - 2_000.0, r.rampFromMs + r.rampMs + 4_000.0))
    }

    @Test fun theGuardsLiftIsLetGoOfSlowlyAndHeldOnlyOnceTheSongIsOver() {
        val hold = GuardHold()
        // A long silence brings the incoming song up; when the outgoing one is back, it sinks back over most of a second.
        assertEquals(0.9f, hold.volumes(0.8f to 0.3f, 0.8f to 0.9f, 10, outGone = false).second, 1e-4f)
        val after = hold.volumes(0.8f to 0.3f, 0.8f to 0.3f, 100, outGone = false).second
        assertTrue("$after", after in 0.7f..0.85f)
        repeat(10) { hold.volumes(0.8f to 0.3f, 0.8f to 0.3f, 100, outGone = false) }
        assertEquals(0.3f, hold.volumes(0.8f to 0.3f, 0.8f to 0.3f, 10, outGone = false).second, 1e-4f)
        // Over for good: up for the rest of the blend.
        hold.volumes(0.8f to 0.3f, 0.8f to 1f, 10, outGone = true)
        assertEquals(1f, hold.volumes(0.8f to 0.3f, 0.8f to 0.3f, 1_000, outGone = false).second, 0f)
        // Unused, the equal-power curve is the plan's.
        assertEquals(sin(0.3 * PI / 2).toFloat(), blendGains(0.3f).second, 1e-6f)
        assertEquals(cos(0.3 * PI / 2).toFloat(), blendGains(0.3f).first, 1e-6f)
    }
}
