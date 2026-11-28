package com.opentune.playback

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The repeat button's cycle: off, then the whole queue, then the song, then off
 * again. The app's pill and the car's control both step through this, so this
 * covers both buttons.
 */
class RepeatModeTest {
    @Test fun theButtonStepsFromOffToTheQueueToTheSongAndBackToOff() {
        var mode = Player.REPEAT_MODE_OFF
        val seen = mutableListOf<Int>()
        repeat(3) {
            mode = nextRepeatMode(mode)
            seen += mode
        }
        assertEquals(
            listOf(Player.REPEAT_MODE_ALL, Player.REPEAT_MODE_ONE, Player.REPEAT_MODE_OFF),
            seen,
        )
    }

    @Test fun aModeItDoesNotKnowComesBackToOff() {
        assertEquals(Player.REPEAT_MODE_OFF, nextRepeatMode(Int.MAX_VALUE))
    }
}
