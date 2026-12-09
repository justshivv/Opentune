package com.opentune.ui.remote

import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteLengthTest {
    @Test fun aSongsLengthReadsAsMilliseconds() {
        assertEquals(225_000L, lengthMs("3:45"))
        assertEquals(3_723_000L, lengthMs("1:02:03"))
        assertEquals(0L, lengthMs(null))
        assertEquals(0L, lengthMs("live"))
        assertEquals(0L, lengthMs("1:2:3:4"))
    }
}
