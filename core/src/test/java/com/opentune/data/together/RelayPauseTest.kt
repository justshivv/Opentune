package com.opentune.data.together

import org.junit.Assert.assertEquals
import org.junit.Test

class RelayPauseTest {
    @Test fun aConnectionThatDiesAtOnceIsMadeLessAndLessOften() {
        val pause = RelayPause()
        assertEquals(listOf(2L, 4L, 8L, 16L, 32L, 60L, 60L), List(7) { pause.next(openMs = 16_000) / 1000 })
    }

    @Test fun oneThatLastedStartsOver() {
        val pause = RelayPause()
        repeat(5) { pause.next(null) }
        assertEquals(2_000L, pause.next(openMs = 60_000))
    }

    @Test fun aRelayThatNeverAnswersIsTriedFarLessOften() {
        val pause = RelayPause()
        val waits = List(12) { pause.next(null) }
        assertEquals(15 * 60_000L, waits.last())
        pause.woken()
        assertEquals(2_000L, pause.next(null))
    }
}
