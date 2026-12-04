package com.opentune.ui.wrapped

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The cover wall's rows run along a loop: each tile keeps its place in the row, moves by
 * exactly what the rail moved (a fraction of a pixel at a time, not whole-pixel steps), and
 * one leaving an end comes back in at the other without two ever landing on one spot.
 */
class CoverWallRailTest {
    private val count = 11
    private val pitch = 94f

    @Test fun aTileMovesByExactlyWhatTheRailMoves() {
        val a = railX(4, count, pitch, 0f, 100f, 1f)
        val b = railX(4, count, pitch, 0f, 100.3f, 1f)
        assertEquals(0.3f, b - a, 0.001f)
        // The next row runs the other way.
        val c = railX(4, count, pitch, 0f, 100.3f, -1f)
        val d = railX(4, count, pitch, 0f, 100f, -1f)
        assertEquals(0.3f, d - c, 0.001f)
    }

    @Test fun tilesStayInTheBandAndNeverOverlap() {
        for (way in listOf(1f, -1f)) for (travel in listOf(0f, 37.5f, 940f, 12_345.6f, 99_999f)) {
            val xs = (0 until count).map { railX(it, count, pitch, pitch * 0.45f, travel, way) }
            xs.forEach { assertTrue("x $it at $travel", it >= -pitch - 0.01f && it < pitch * (count - 1) + 0.01f) }
            val sorted = xs.sorted()
            sorted.zipWithNext().forEach { (l, r) -> assertEquals(pitch, r - l, 0.05f) }
        }
    }

    @Test fun aTileLeavingOneEndComesBackInAtTheOther() {
        // Travelling right, the tile at the far end (the last one starts out of sight on the left)
        // passes the end and reappears just before the first.
        val before = railX(count - 2, count, pitch, 0f, pitch * 0.99f, 1f)
        val after = railX(count - 2, count, pitch, 0f, pitch * 1.01f, 1f)
        assertTrue("before $before", before > pitch * (count - 2))
        assertTrue("after $after", after < 0f)
    }
}
