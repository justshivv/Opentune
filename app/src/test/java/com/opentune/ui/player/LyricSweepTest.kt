package com.opentune.ui.player

import com.opentune.data.lyrics.LyricLine
import com.opentune.data.lyrics.LyricWord
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The feathered sweep's arithmetic: where the front is through a line's words and
 * pauses, how it eases at word boundaries, and where the feather falls on each row
 * of a wrapped line. Made-up geometry: two rows, five words.
 */
class LyricSweepTest {
    private val feather = 60f

    // Row 0 is 0..300 px, row 1 is 0..200 px; the strip runs 0..300 then 300..500.
    private val strip = SweepLayout.of(
        listOf(
            listOf(Triple(0, 0f, 80f)),
            listOf(Triple(0, 100f, 220f)),
            listOf(Triple(0, 240f, 300f)),
            listOf(Triple(1, 0f, 90f)),
            listOf(Triple(1, 110f, 200f)),
        ),
        rowTop = floatArrayOf(0f, 40f), rowBottom = floatArrayOf(40f, 80f),
        fallbackLeft = floatArrayOf(0f, 0f), fallbackRight = floatArrayOf(300f, 200f), rtl = false,
    )

    // w0 and w1 run together; a 600 ms pause after w1; w2, w3, w4 run together.
    private val line = LyricLine(
        1_000, 4_000, "a bb c dd ee",
        listOf(
            LyricWord("a ", 1_000, 1_400), LyricWord("bb ", 1_400, 1_700), LyricWord("c ", 2_300, 2_600),
            LyricWord("dd ", 2_600, 3_000), LyricWord("ee", 3_000, 3_400),
        ),
        true,
    )
    private val path = SweepTimeline.words(line, strip, feather)

    @Test fun stripLaysTheRowsEndToEnd() {
        assertEquals(500f, strip.total, 0.01f)
        assertEquals(300f, strip.rowStart[1], 0.01f)
        assertEquals(300f, strip.wordFrom[3], 0.01f)
        assertEquals(390f, strip.wordTo[3], 0.01f)
    }

    @Test fun midWordTheFrontIsWhereTheWordsTimeSaysExactly() {
        // w0 runs on into w1's start (no pause): 0 px at 1000 ms to 100 px at 1400 ms.
        assertEquals(50f, path.frontAt(1_200.0), 0.01f)
        // w3: 300 px at 2600 ms to 410 px (w4's start) at 3000 ms.
        assertEquals(355f, path.frontAt(2_800.0), 0.01f)
    }

    @Test fun throughAPauseTheFrontRestsInTheSpaceThenCrossesIntoTheNextWord() {
        // w1 ends at its last letter (220) as it's sung out…
        assertEquals(220f, path.rawAt(1_700.0), 0.01f)
        // …and the front rests halfway across the space before w2 (230) through the pause.
        assertEquals(230f, path.frontAt(2_000.0), 0.01f)
        // w2's first letter is still not lit past half during the pause.
        assertTrue(strip.unlitAt(0, 240f, path.frontAt(2_000.0), feather) > 0.5f)
        // It reaches w2 as w2 is sung, eased by at most a few px.
        assertEquals(240f, path.frontAt(2_300.0), 4f)
    }

    @Test fun theFrontNeverGoesBackOrJumps() {
        var last = path.frontAt(0.0)
        var ms = 0.0
        while (ms < 5_000.0) {
            ms += 1.0
            val now = path.frontAt(ms)
            assertTrue("back at $ms", now >= last - 1e-3f)
            assertTrue("jump at $ms: ${now - last}", now - last < 1.5f)
            last = now
        }
    }

    @Test fun wordBoundariesEaseRatherThanChangeSpeedInOneFrame() {
        // At 1400 ms the raw path goes from 0.25 px/ms (w0) to 0.4 px/ms (w1 and its space):
        // between two 16 ms frames across it, the speed jumps. The eased front's speed may
        // change by no more than a fraction of that from one frame to the next.
        fun speed(f: (Double) -> Float, at: Double) = (f(at + 16.0) - f(at)) / 16f
        val rawJump = abs(speed(path::rawAt, 1_400.0) - speed(path::rawAt, 1_384.0))
        var worst = 0f
        var t = 1_300.0
        while (t < 1_500.0) {
            worst = maxOf(worst, abs(speed(path::frontAt, t + 16.0) - speed(path::frontAt, t)))
            t += 1.0
        }
        assertTrue("raw jump $rawJump", rawJump > 0.14f)
        assertTrue("eased change $worst per frame", worst < rawJump * 0.2f)
    }

    @Test fun theLineStartsWhollyUnlitAndEndsWhollyLit() {
        val before = path.frontAt(0.0)
        assertEquals(-feather / 2, before, 0.01f)
        assertEquals(0f, 1f - strip.unlitAt(0, 0f, before, feather), 0.01f)
        val after = path.frontAt(5_000.0)
        assertTrue(after - feather / 2 >= strip.total)
        assertEquals(0f, strip.unlitAt(1, 200f, after, feather), 0.0001f)
    }

    @Test fun theFeatherCarriesOverTheWrapAsOverASpace() {
        // The front a quarter of a feather past the end of row 0: row 0's last letter and
        // row 1's first are the same distance behind it, so they're lit alike.
        val front = 300f + feather / 4
        val endOfFirst = strip.unlitAt(0, 300f, front, feather)
        val startOfSecond = strip.unlitAt(1, 0f, front, feather)
        assertEquals(endOfFirst, startOfSecond, 1e-4f)
        assertEquals(featherUnlit(0.25f), endOfFirst, 1e-4f)
        // Its midpoint lands on each row where the strip says.
        assertEquals(315f, strip.xOn(0, front), 0.01f)
        assertEquals(15f, strip.xOn(1, front), 0.01f)
        // Well behind the front, all lit; well ahead, all unlit.
        assertEquals(0f, strip.unlitAt(0, 200f, front, feather), 1e-4f)
        assertEquals(1f, strip.unlitAt(1, 120f, front, feather), 1e-4f)
    }

    @Test fun theFeatherIsASmoothstepCentredOnTheFront() {
        val front = 150f
        assertEquals(0.5f, strip.unlitAt(0, 150f, front, feather), 1e-4f)
        assertEquals(0f, strip.unlitAt(0, 120f, front, feather), 1e-4f)
        assertEquals(1f, strip.unlitAt(0, 180f, front, feather), 1e-4f)
        // Flat at both ends: no visible edge where the feather starts or stops.
        assertTrue(strip.unlitAt(0, 121f, front, feather) < 0.004f)
        assertTrue(strip.unlitAt(0, 179f, front, feather) > 0.996f)
    }

    @Test fun rightToLeftRowsRunFromTheRight() {
        val rtl = SweepLayout.of(
            listOf(listOf(Triple(0, 200f, 300f)), listOf(Triple(0, 50f, 180f)), listOf(Triple(1, 120f, 260f))),
            floatArrayOf(0f, 40f), floatArrayOf(40f, 80f), floatArrayOf(0f, 0f), floatArrayOf(300f, 300f), rtl = true,
        )
        assertEquals(0f, rtl.wordFrom[0], 0.01f)
        assertEquals(100f, rtl.wordTo[0], 0.01f)
        assertEquals(120f, rtl.wordFrom[1], 0.01f)
        // Row 1 starts at its right edge.
        assertEquals(260f, rtl.xOn(1, rtl.rowStart[1]), 0.01f)
        assertEquals(rtl.rowStart[1], rtl.wordFrom[2], 0.01f)
        // Lit to the right of the front, unlit to its left.
        assertEquals(0f, rtl.unlitAt(0, 290f, 60f, feather), 1e-4f)
        assertEquals(1f, rtl.unlitAt(0, 150f, 60f, feather), 1e-4f)
    }

    @Test fun overlappingWordTimesStillMoveForwardOnly() {
        val messy = line.copy(words = listOf(
            LyricWord("a ", 1_000, 1_600), LyricWord("bb ", 1_400, 1_500), LyricWord("c ", 1_450, 2_000),
            LyricWord("dd ", 2_000, 1_900), LyricWord("ee", 3_000, 3_400),
        ))
        val p = SweepTimeline.words(messy, strip, feather)
        var last = p.frontAt(0.0)
        var ms = 0.0
        while (ms < 5_000.0) {
            ms += 2.0
            val now = p.frontAt(ms)
            assertTrue(now >= last - 1e-3f)
            last = now
        }
        assertTrue(last - feather / 2 >= strip.total)
    }

    @Test fun aLineTimedLineIsWashedOnceEasedInAndOut() {
        val wash = SweepTimeline.wash(1_000, strip, 200f, durationMs = 700)
        assertEquals(-100f, wash.frontAt(0.0), 0.01f)
        assertEquals(250.5f, wash.frontAt(1_350.0), 0.5f)
        assertEquals(-100f, wash.frontAt(1_000.0), 0.01f)
        assertTrue(wash.frontAt(3_000.0) - 100f >= strip.total)
        // Slow at the start, fastest in the middle.
        val early = wash.frontAt(1_016.0) - wash.frontAt(1_000.0)
        val middle = wash.frontAt(1_366.0) - wash.frontAt(1_350.0)
        assertTrue(early < middle / 3)
    }

    @Test fun breakDotsFillInTurnAndAllLightByTheEnd() {
        assertEquals(0f, gapDotLit(0f, 0), 1e-4f)
        (0..2).forEach { assertEquals(1f, gapDotLit(1f, it), 1e-4f) }
        var p = 0f
        while (p <= 1f) {
            assertTrue(gapDotLit(p, 0) >= gapDotLit(p, 1) && gapDotLit(p, 1) >= gapDotLit(p, 2))
            p += 0.01f
        }
        // Halfway through, the middle dot is lighting.
        assertTrue(gapDotLit(0.5f, 1) in 0.3f..0.9f)
    }
}
