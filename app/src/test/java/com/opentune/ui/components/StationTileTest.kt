package com.opentune.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StationTileTest {
    @Test fun aWideLogoSitsWholeInTheMiddle() {
        val (l, t, r, b) = StationTile.logoBounds(200, 50, 1000, share = 0.6f)
        assertEquals(200f, l, 0.01f)
        assertEquals(800f, r, 0.01f)
        assertEquals(150f, b - t, 0.01f)
        assertEquals(500f, (t + b) / 2, 0.01f)
    }

    @Test fun aLogoOnASolidColourKeepsThatColour() {
        val red = 0xFFD02020.toInt()
        val px = IntArray(16) { red }.also { it[5] = 0xFFFFFFFF.toInt() }
        assertEquals(red, StationTile.solidCorners(px, 4, 4))
    }

    @Test fun aLogoOnClearHasNoSolidColour() {
        val px = IntArray(16) { 0 }.also { it[5] = 0xFFFFFFFF.toInt() }
        assertNull(StationTile.solidCorners(px, 4, 4))
    }

    @Test fun darkInkOnClearGetsALightSquareAndLightInkADarkOne() {
        fun lum(c: Int) = ((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)
        val dark = IntArray(16) { if (it % 2 == 0) 0xFF101010.toInt() else 0 }
        val light = IntArray(16) { if (it % 2 == 0) 0xFFF0F0F0.toInt() else 0 }
        assertTrue(lum(StationTile.tintOf(dark)) > 600)
        assertTrue(lum(StationTile.tintOf(light)) < 255)
    }
}
