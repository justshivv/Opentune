package com.opentune.playback.mix

import com.opentune.playback.mix.SynthSong.Pattern
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Transitions between made-up songs, played offline as the app plays them (see [MixBench])
 * and listened to by measurement: no gap, the beats and bars of the two songs together, the
 * level held through the blend, the two basslines never both at full, no clicks.
 */
class AutomixListeningTest {
    private class Heard(
        val name: String, val r: MixBench.Result, val gapMs: Long, val beatMs: Double?, val barMs: Double?,
        val dipDb: Double, val doubleBassDb: Double, val tempoErr: Double?,
    ) {
        override fun toString() = "%-34s gap %4d ms  beat %s  bar %s  dip %4.1f dB  bass-both %6.1f dB  tempo %s  | mix %d blend %d ramp %d+%d beat=%s align=%d speed=%.3f urgent=%s"
            .format(name, gapMs, beatMs?.let { "%5.1f ms".format(it) } ?: "   -    ", barMs?.let { "%5.1f ms".format(it) } ?: "   -    ", dipDb, doubleBassDb,
                tempoErr?.let { "%.2f%%".format(it * 100) } ?: "-", r.plan.mixAtMs, r.plan.blendMs, r.rampFromMs, r.rampMs, r.plan.beatMs?.let { "%.1f".format(it) }, r.plan.alignBeats, r.plan.outSpeed, r.urgent)
    }

    private fun hear(
        name: String, a: SynthSong, b: SynthSong,
        options: AutomixOptions = AutomixOptions(),
        ending: Ending? = a.ending(), opening: Opening? = b.opening(),
        crossfadeMs: Long? = null,
        rt: MixBench.Runtime = MixBench.Runtime(),
    ): Heard {
        val plan = if (crossfadeMs != null) crossfadePlan(a.durationMs, crossfadeMs, ending, opening) else automixPlan(a.durationMs, ending, opening, options)
        val r = MixBench.play(a, b, plan, rt, ending?.endMs)
        val blendEnd = r.rampFromMs + r.rampMs.toDouble()
        val gap = MixBench.longestGapMs(r, plan.mixAtMs - 2_000.0, blendEnd + 4_000)
        val beats = if (plan.beatMs != null) MixBench.beatErrorsMs(r, a, b).maxOrNull() else null
        val bars = if (plan.alignBeats >= 4) MixBench.beatErrorsMs(r, a, b, bars = true).maxOrNull() else null
        val bodyA = MixBench.bodyLevel(a, a.musicToMs - a.fadeOutMs - 30_000, a.musicToMs - a.fadeOutMs - 20_000)
        val bodyB = MixBench.bodyLevel(b, b.musicFromMs + b.introMs + 2_000, b.musicFromMs + b.introMs + 12_000)
        val dip = MixBench.worstDipDb(r, bodyA, bodyB)
        val bass = MixBench.worstDoubleBassDb(r, a, b)
        val tempo = if (plan.beatMs != null) {
            // The incoming song's tempo as heard half way through the blend, against the outgoing one's.
            val mid = r.rampFromMs + r.rampMs / 2.0
            val k = ((mid - r.t0Ms) / 10).toInt()
            val heard = b.bpm * (r.inTimes[k + 10] - r.inTimes[k]) / 100.0
            abs(heard / a.bpm - 1)
        } else null
        return Heard(name, r, gap, beats, bars, dip, bass, tempo).also { println(it) }
    }

    private val hardStop = SynthSong(200_000, bpm = 120.0, firstBeatMs = 0.0, musicToMs = 192_000, seed = 1)
    private val silentStart = SynthSong(200_000, bpm = 122.0, firstBeatMs = 2_600.0, musicFromMs = 2_500, seed = 2)
    private val fadeOut = SynthSong(240_000, bpm = 124.0, firstBeatMs = 100.0, musicToMs = 236_000, fadeOutMs = 12_000, seed = 3)
    private val punchy = SynthSong(200_000, bpm = 124.0, firstBeatMs = 320.0, musicFromMs = 300, seed = 4)
    private val applause = SynthSong(190_000, bpm = 100.0, firstBeatMs = 50.0, musicToMs = 180_000, applauseMs = 6_000, seed = 5)
    private val quietIntro = SynthSong(200_000, bpm = 120.0, firstBeatMs = 8_400.0, musicFromMs = 400, introMs = 8_000, seed = 6)

    private fun all(): List<Heard> = cache ?: listOf(
        hear("hard stop + silence -> silent start", hardStop, silentStart),
        hear("fade-out -> punchy", fadeOut, punchy),
        hear("applause tail -> 100 bpm", applause, SynthSong(200_000, bpm = 100.0, firstBeatMs = 700.0, musicFromMs = 650, seed = 7)),
        hear("hard stop -> quiet intro", hardStop, quietIntro),
        hear("bhangra 96 -> 98", SynthSong(210_000, bpm = 96.0, firstBeatMs = 30.0, musicToMs = 205_000, pattern = Pattern.BHANGRA, seed = 8),
            SynthSong(200_000, bpm = 98.0, firstBeatMs = 900.0, musicFromMs = 850, pattern = Pattern.BHANGRA, seed = 9)),
        hear("140 -> half-time 140", SynthSong(200_000, bpm = 140.0, firstBeatMs = 10.0, musicToMs = 196_000, seed = 10),
            SynthSong(200_000, bpm = 140.0, firstBeatMs = 500.0, musicFromMs = 480, pattern = Pattern.HALF_TIME, seed = 11)),
        hear("swing 118 -> 120", SynthSong(200_000, bpm = 118.0, musicToMs = 195_000, swing = 0.33, seed = 12),
            SynthSong(200_000, bpm = 120.0, firstBeatMs = 200.0, musicFromMs = 150, swing = 0.33, seed = 13)),
        hear("128 -> 100 (no match)", SynthSong(200_000, bpm = 128.0, musicToMs = 196_000, seed = 14),
            SynthSong(200_000, bpm = 100.0, firstBeatMs = 250.0, musicFromMs = 200, seed = 15)),
        hear("ending not read -> silent start", hardStop, silentStart, ending = null),
        hear("crossfade 6 s", hardStop, silentStart, crossfadeMs = 6_000),
        hear("automix 12 s", fadeOut, punchy, options = AutomixOptions(lengthMs = 12_000)),
        hear("tempo off", hardStop, silentStart, options = AutomixOptions(tempoStretch = 0.004)),
        hear("tempo gentle", hardStop, silentStart, options = AutomixOptions(tempoStretch = 0.03)),
        hear("always mix", hardStop, silentStart, options = AutomixOptions(alwaysMix = true)),
        hear("first mix, start lag not learned", hardStop, silentStart, rt = MixBench.Runtime(startLagMs = 140, cueLeadMs = 0)),
        // Data saver: the next song is fetched only 10 s ahead, so its reading is of those 10 s.
        hear("data saver: automix", hardStop, silentStart, opening = saver(silentStart)),
        hear("data saver: fade-out -> punchy", fadeOut, punchy, opening = saver(punchy)),
        hear("data saver: quiet intro", hardStop, quietIntro, opening = saver(quietIntro)),
        hear("data saver: crossfade 6 s", hardStop, silentStart, opening = saver(silentStart), crossfadeMs = 6_000),
        hear("data saver: automix 12 s", fadeOut, punchy, opening = saver(punchy), options = AutomixOptions(lengthMs = 12_000)),
        hear("data saver: tempo off", hardStop, silentStart, opening = saver(silentStart), options = AutomixOptions(tempoStretch = 0.004)),
        hear("data saver: always mix", hardStop, silentStart, opening = saver(silentStart), options = AutomixOptions(alwaysMix = true)),
    ).also { cache = it }

    /** What's read of [s]'s start when only its first 10 s were fetched ahead (Data saver). */
    private fun saver(s: SynthSong) = s.features(0, 10_000).let { (f, c) -> analyzeOpening(f, c) }

    private companion object {
        /** Played once for all the tests here. */
        var cache: List<Heard>? = null
        const val UNREAD = "ending not read -> silent start"
    }

    @Test fun noGapInAnyTransition() {
        val heard = all().filter { it.name != UNREAD }
        val bad = heard.filter { it.gapMs > 0 }
        assertTrue("gaps:\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    /**
     * A song whose end couldn't be read at all, nor its file after the quiet starts: the next song
     * comes in as its silence is heard (it was a second and a half of silence, then a 1.2 s fade in).
     */
    @Test fun anUnreadEndingStillHardlyGaps() {
        val unread = all().single { it.name == UNREAD }
        assertTrue("$unread", unread.gapMs <= 250)
    }

    @Test fun noClicksAtAnySplice() {
        for (h in all()) {
            val r = h.r
            // The steepest step in the transition is no steeper than the songs' own.
            val songs = maxOf(MixBench.biggestStep(r, r.outPart, r.t0Ms.toDouble(), r.startMs.toDouble()),
                MixBench.biggestStep(r, r.inPart, r.rampFromMs + r.rampMs + 500.0, r.timeOf(r.out.size - 1)))
            val mixed = MixBench.biggestStep(r, r.out, r.startMs - 500.0, r.rampFromMs + r.rampMs + 500.0)
            assertTrue("${h.name}: step $mixed against the songs' own $songs", mixed <= songs * 1.25f)
        }
    }


    @Test fun beatsAndBarsLandTogether() {
        val heard = all().filter { it.beatMs != null }
        assertTrue("nothing was beat-matched", heard.isNotEmpty())
        val bad = heard.filter { it.beatMs!! > 15.0 || (it.barMs ?: 0.0) > 15.0 || (it.tempoErr ?: 0.0) > 0.005 }
        assertTrue("off the beat:\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    @Test fun theLevelHoldsThroughTheBlend() {
        val bad = all().filter { it.dipDb > 2.0 }
        assertTrue("dips:\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    @Test fun onlyOneBasslineAtATime() {
        // A plain crossfade is asked for as it is: no EQ.
        val bad = all().filter { it.r.plan.bassSwap && it.doubleBassDb > -12.0 }
        assertTrue("both basslines at once:\n" + bad.joinToString("\n"), bad.isEmpty())
    }
}
