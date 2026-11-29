package com.opentune.ui.components

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where the disc is and what the drop of glass looks like, frame by frame: the numbers the shader and layers are drawn from. */
class LiquidStartFramesTest {
    private val card = Rect(300f, 200f, 732f, 632f)
    private val mini = Rect(60f, 2440f, 192f, 2572f)
    private val disc = 390f

    private fun drop(t: Float) = LiquidStart.dropFrame(t, card, mini, disc, fromCorner = 36f, toCorner = 36f, hopPx = 84f)

    @Test fun theDropStartsAsTheCoverItself() {
        val f = drop(0f)
        assertEquals(card.center.x, f.cx, 0.01f)
        assertEquals(card.center.y, f.cy, 0.01f)
        assertEquals(card.width, f.size, 0.01f)
        assertEquals(0f, f.turn, 0.01f)
        assertEquals(36f, f.cornerPx, 0.01f)
    }

    @Test fun halfwayThroughTheTurnItIsEdgeOnThenARoundDisc() {
        // Edge on somewhere in the turn: the face swaps from the square cover to the disc there.
        val turns = (0..100).map { drop(LiquidStart.FLIP * it / 100f) }
        assertTrue(turns.any { kotlin.math.abs(kotlin.math.abs(it.turn) - 90f) < 6f })
        val out = drop(LiquidStart.FLIP)
        assertEquals(0f, out.turn, 0.01f)
        assertEquals(disc, out.size, 0.01f)
        assertEquals(out.size / 2f, out.cornerPx, 0.01f)
        // Past the edge it's round: the corner is half its size from there on.
        turns.filter { kotlin.math.abs(it.turn) < 90f && it.turn < 0f }.forEach { assertEquals(it.size / 2f, it.cornerPx, 0.01f) }
    }

    @Test fun itHopsUpThenLandsExactlyOnTheMiniPlayersCover() {
        val path = (0..100).map { drop(LiquidStart.FLIP + (1f - LiquidStart.FLIP) * it / 100f) }
        assertTrue("rises first", path.minOf { it.cy } < card.center.y - 1f)
        val end = drop(1f)
        assertEquals(mini.center.x, end.cx, 0.01f)
        assertEquals(mini.center.y, end.cy, 0.01f)
        assertEquals(mini.width, end.size, 0.01f)
        assertEquals(36f, end.cornerPx, 0.01f)
        assertEquals(0f, end.lift, 0.01f)
    }

    @Test fun aReturnIsTheDropRunBackwards() {
        val f = LiquidStart.Flight(LiquidStart.Kind.RETURN, "x", null, LiquidSource(androidx.compose.ui.graphics.RectangleShape, Density(3f)), card, 36f, rich = true)
        listOf(0f, 0.2f, 0.5f, 0.9f, 1f).forEach { t ->
            val back = LiquidStart.frame(f, t, mini, disc, 36f, 84f)
            val ahead = drop(1f - t)
            assertEquals(ahead.cx, back.cx, 0.01f)
            assertEquals(ahead.cy, back.cy, 0.01f)
            assertEquals(ahead.size, back.size, 0.01f)
        }
    }

    @Test fun theDiscIsBiggerThanARowsCoverAndSmallerThanTheScreen() {
        val d = Density(3f)
        assertEquals(76f * 3f, LiquidStart.discSize(52f * 3f, d), 0.01f)
        assertEquals(150f * 3f, LiquidStart.discSize(400f * 3f, d), 0.01f)
    }

    @Test fun theDropletEndsAsThePlainCover() {
        val f = dropletFrame(1f)
        assertEquals(1f, f.appear, 0f)
        assertEquals(1f, f.scale, 0f)
        assertEquals(1f, f.morph, 0f)
        assertEquals(0f, f.wobble, 0f)
        assertEquals(1f, f.fill, 0f)
        assertEquals(0f, f.bend, 0f)
        assertEquals(0f, f.chroma, 0f)
        assertEquals(0f, f.rim, 0f)
        assertEquals(1f, f.shadow, 0f)
    }

    @Test fun theDropletStartsAsAnEmptyRoundBeadNotYetThere() {
        val f = dropletFrame(0f)
        assertEquals(0f, f.appear, 0f)
        assertEquals(0f, f.morph, 0f)
        assertEquals(0f, f.shadow, 0f)
        assertTrue(f.scale < 0.7f)
        assertTrue(f.fill < 0.2f)
        assertTrue(f.rim > 0.99f)
    }

    @Test fun theDropletStaysInsideTheCoverAndOnlyGoesOneWay() {
        var last = dropletFrame(0f)
        for (i in 1..200) {
            val f = dropletFrame(i / 200f)
            // Its ripples included, never past the cover's box, which is all the layer draws.
            assertTrue("t=${i / 200f}", f.scale * (1f + f.wobble) <= 1.0001f)
            assertTrue(f.morph >= last.morph - 1e-6f)
            assertTrue(f.fill >= last.fill - 1e-6f)
            assertTrue(f.shadow >= last.shadow - 1e-6f)
            assertTrue(f.appear in 0f..1f)
            last = f
        }
    }
}
