package com.opentune.playback.nativeout

import org.junit.Assert.assertEquals
import org.junit.Test

class UsbDirectOutputTest {
    @Test fun parkedOutputKeepsAudioForResumeAndFailedReopenDropsIt() {
        // Parked while paused: backpressure keeps Media3's samples pending until resume.
        assertEquals(0, UsbDirectOutput.takeWhenClosed(reopenFailed = false, frames = 480))
        // The DAC couldn't be reclaimed: drop samples until the service rebuilds onto Android.
        assertEquals(480, UsbDirectOutput.takeWhenClosed(reopenFailed = true, frames = 480))
    }
}
