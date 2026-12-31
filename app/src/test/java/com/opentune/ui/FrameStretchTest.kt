package com.opentune.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FrameStretchTest {
    @Test fun aScreenThatKeepsUpSaysNothing() {
        val s = FrameStretch()
        repeat(600) { s.add(total = 8, waited = 0, app = 4, graphics = 3) }
        // A page opening: a moment's stutter.
        repeat(12) { s.add(total = 90, waited = 10, app = 60, graphics = 20) }
        assertNull(s.report())
        assertNull(FrameStretch().report())
    }

    @Test fun aSlowStretchSaysWhereTheTimeWent() {
        val s = FrameStretch()
        repeat(60) { s.add(total = 10, waited = 0, app = 5, graphics = 3) }
        repeat(40) { s.add(total = 100, waited = 70, app = 20, graphics = 10) }
        assertEquals("40 of 100 frames late, the worst 100 ms; a late one waited 70 ms for the main thread, took 20 ms in the app and 10 ms in graphics", s.report())
    }

    @Test fun oneFrameStuckForLongIsSaid() {
        val s = FrameStretch()
        repeat(500) { s.add(total = 8, waited = 0, app = 4, graphics = 3) }
        s.add(total = 640, waited = 0, app = 40, graphics = 600)
        assertEquals("1 of 501 frames late, the worst 640 ms; a late one waited 0 ms for the main thread, took 40 ms in the app and 600 ms in graphics", s.report())
    }
}
