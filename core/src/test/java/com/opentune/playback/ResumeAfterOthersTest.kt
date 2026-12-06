package com.opentune.playback

import com.opentune.playback.ResumeAfterOthers.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

class ResumeAfterOthersTest {
    private fun decide(
        enabled: Boolean = true,
        pausedAt: Long = 1_000L,
        now: Long = 5_000L,
        playing: Boolean = false,
        other: Boolean = false,
        call: Boolean = false,
    ) = ResumeAfterOthers.decide(enabled, pausedAt, now, playing, other, call)

    @Test fun resumesOnceTheOtherAppIsQuiet() = assertEquals(Decision.RESUME, decide())

    @Test fun waitsWhileAReelStillPlays() = assertEquals(Decision.WAIT, decide(other = true))

    @Test fun waitsThroughACall() = assertEquals(Decision.WAIT, decide(call = true))

    @Test fun forgetsWhenTheSettingIsOff() = assertEquals(Decision.FORGET, decide(enabled = false))

    @Test fun forgetsWithoutAFocusPause() = assertEquals(Decision.FORGET, decide(pausedAt = 0L))

    @Test fun forgetsOncePlayingAgain() = assertEquals(Decision.FORGET, decide(playing = true))

    @Test fun forgetsAfterTenMinutes() {
        assertEquals(Decision.RESUME, decide(now = 1_000L + ResumeAfterOthers.WINDOW_MS))
        assertEquals(Decision.FORGET, decide(now = 1_001L + ResumeAfterOthers.WINDOW_MS))
    }
}
