package com.opentune.playback

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.google.common.collect.ImmutableList
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder

/**
 * Which output the per-output equalizer takes as playing: the one media is routed to, not
 * whichever is connected, so an idle Bluetooth device or a USB DAC beside Bluetooth gets it right.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class OutputRouteTest {
    private val am = RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java)
    private val bt = device(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
    private val usb = device(AudioDeviceInfo.TYPE_USB_DEVICE)
    private val wired = device(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
    private val speaker = device(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)

    private fun device(type: Int) = AudioDeviceInfoBuilder.newBuilder().setType(type).build()

    private val media = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private fun routedTo(vararg devices: AudioDeviceInfo) = shadowOf(am).setAudioDevicesForAttributes(media, ImmutableList.copyOf(devices))

    @Config(sdk = [35])
    @Test fun aConnectedButIdleBluetoothDeviceIsntTakenForTheSpeaker() {
        shadowOf(am).setOutputDevices(listOf(speaker, bt))
        routedTo(speaker)
        assertEquals("speaker", OutputEqualizer.route(am, emptyList()).key)
    }

    @Config(sdk = [35])
    @Test fun aUsbDacBesideBluetoothIsTheOnePlaying() {
        shadowOf(am).setOutputDevices(listOf(speaker, bt, usb))
        routedTo(usb)
        assertEquals("usb", OutputEqualizer.route(am, emptyList()).key.substringBefore(":"))
        routedTo(bt)
        assertEquals("bt", OutputEqualizer.route(am, emptyList()).key.substringBefore(":"))
    }

    @Config(sdk = [35])
    @Test fun withNoRouteSaidTheConnectedOutputsDecide() {
        shadowOf(am).setOutputDevices(listOf(speaker, wired))
        routedTo()
        assertEquals("wired", OutputEqualizer.route(am, emptyList()).key)
    }

    @Config(sdk = [30])
    @Test fun beforeAndroid13TheOutputConnectedLastWins() {
        shadowOf(am).setOutputDevices(listOf(speaker, bt, usb))
        val connected = listOf(OutputEqualizer.deviceKey(usb), OutputEqualizer.deviceKey(bt))
        assertEquals("usb", OutputEqualizer.route(am, connected).key.substringBefore(":"))
        assertEquals("bt", OutputEqualizer.route(am, connected.reversed()).key.substringBefore(":"))
        // Connected before the app started: Bluetooth, then USB, then wired.
        assertEquals("bt", OutputEqualizer.route(am, emptyList()).key.substringBefore(":"))
    }

    @Config(sdk = [35])
    @Test fun eachKindKeepsItsOwnKey() {
        assertEquals("speaker", OutputEqualizer.outputOf(null).key)
        assertEquals("speaker", OutputEqualizer.outputOf(speaker).key)
        assertEquals("wired", OutputEqualizer.outputOf(wired).key)
        assertEquals("bt", OutputEqualizer.outputOf(device(AudioDeviceInfo.TYPE_BLE_HEADSET)).key.substringBefore(":"))
        // Not an output the equalizer tells apart: the speaker's settings, as before.
        assertEquals("speaker", OutputEqualizer.outputOf(device(AudioDeviceInfo.TYPE_HDMI)).key)
    }
}
