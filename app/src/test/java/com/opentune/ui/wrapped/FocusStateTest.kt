package com.opentune.ui.wrapped

import android.media.AudioManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusStateTest {
    @Test
    fun asksOnceWhileItHoldsTheAudio() {
        val focus = FocusState()
        assertFalse(focus.shouldAsk(on = false))
        assertTrue(focus.shouldAsk(on = true))
        focus.answered(granted = true)
        assertFalse(focus.held)
        assertFalse(focus.shouldAsk(on = true))
    }

    @Test
    fun aLossForGoodIsAskedAgainOnceTheMusicIsWanted() {
        // The main player started from the notification takes the audio for good.
        val focus = FocusState().apply { shouldAsk(true); answered(granted = true) }
        focus.changed(AudioManager.AUDIOFOCUS_LOSS)
        assertTrue(focus.held)
        // "Play your top songs": asked again, and the music comes back.
        assertTrue(focus.shouldAsk(on = true))
        focus.answered(granted = true)
        assertFalse(focus.held)
    }

    @Test
    fun aPassingLossComesBackByItself() {
        val focus = FocusState().apply { shouldAsk(true); answered(granted = true) }
        focus.changed(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertTrue(focus.held)
        assertFalse(focus.shouldAsk(on = true))
        focus.changed(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(focus.held)
    }

    @Test
    fun aRefusalIsAskedAgainNextTime() {
        val focus = FocusState()
        focus.answered(granted = false)
        assertTrue(focus.held)
        assertTrue(focus.shouldAsk(on = true))
    }
}
