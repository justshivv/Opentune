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
    fun onlyALossNothingBringsBackIsToldAsLost() {
        val focus = FocusState().apply { answered(granted = true) }
        assertFalse(focus.lost)
        focus.changed(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(focus.lost)
        focus.changed(AudioManager.AUDIOFOCUS_LOSS)
        assertTrue(focus.lost)
        focus.answered(granted = false)
        assertTrue(focus.lost)
        focus.answered(granted = true)
        assertFalse(focus.lost)
    }

    @Test
    fun theLastWordIsRunByExactlyOneOfTheTwo() {
        var ran = 0
        // No worker: the caller's to run.
        assertFalse(LastWord().leave { ran++ })
        // The worker still going: kept for it, and handed out once.
        val there = LastWord().apply { started() }
        assertTrue(there.leave { ran++ })
        there.finished()?.invoke()
        there.finished()?.invoke()
        assertTrue(ran == 1)
        // The worker gone before the word came (it saw the closing first, or never had an output).
        val gone = LastWord().apply { started(); finished() }
        assertFalse(gone.leave { ran++ })
    }

    @Test
    fun aRefusalIsAskedAgainNextTime() {
        val focus = FocusState()
        focus.answered(granted = false)
        assertTrue(focus.held)
        assertTrue(focus.shouldAsk(on = true))
    }
}
