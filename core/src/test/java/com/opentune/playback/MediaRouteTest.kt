package com.opentune.playback

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaRouteTest {
    private val speaker = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
    private val a2dp = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
    private val wired = AudioDeviceInfo.TYPE_WIRED_HEADPHONES

    @Test fun routedToTheSpeakerIsTheSpeakerWhateverElseIsConnected() {
        // A Bluetooth headset paired for calls but media on the speaker: the older reckoning called it external.
        assertEquals(MediaRoute.Kind.PHONE_SPEAKER, MediaRoute.classify(false, listOf(speaker), listOf(speaker, a2dp)))
    }

    @Test fun routedElsewhereIsExternal() {
        assertEquals(MediaRoute.Kind.EXTERNAL, MediaRoute.classify(false, listOf(a2dp), listOf(speaker, a2dp)))
        // Speaker and headphones together (an alarm-style dual route) isn't the speaker alone.
        assertEquals(MediaRoute.Kind.EXTERNAL, MediaRoute.classify(false, listOf(speaker, wired), listOf(speaker, wired)))
    }

    @Test fun withoutARoutingAnswerAnyExternalOutputCounts() {
        assertEquals(MediaRoute.Kind.EXTERNAL, MediaRoute.classify(false, null, listOf(speaker, wired)))
        assertEquals(MediaRoute.Kind.PHONE_SPEAKER, MediaRoute.classify(false, null, listOf(speaker)))
        assertEquals(MediaRoute.Kind.PHONE_SPEAKER, MediaRoute.classify(false, emptyList(), listOf(speaker)))
    }

    @Test fun carModeIsTheCar() {
        assertEquals(MediaRoute.Kind.CAR, MediaRoute.classify(true, listOf(speaker), listOf(speaker)))
    }
}
