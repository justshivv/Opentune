package com.opentune.playback

import android.content.Context
import android.content.res.Configuration
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * Where media is playing right now, as loudness normalization needs to know it: the
 * phone's own speaker, or something else. Android 13 and later say which device media
 * is actually routed to; before that, any external output connected is taken to have it.
 */
object MediaRoute {

    enum class Kind {
        /** The phone's built-in speaker. */
        PHONE_SPEAKER,

        /** Headphones, a Bluetooth or USB device, a dock or HDMI. */
        EXTERNAL,

        /** The phone is in car mode, as Android Auto puts it. */
        CAR,
    }

    /** What decided the route, for Signal Path: the kind and the routed device types. */
    data class Now(val kind: Kind, val routedTypes: List<Int>)

    fun now(context: Context): Now {
        val car = (context.getSystemService(Context.UI_MODE_SERVICE) as? android.app.UiModeManager)
            ?.currentModeType == Configuration.UI_MODE_TYPE_CAR
        val am = context.getSystemService(AudioManager::class.java)
        val routed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) runCatching {
            am?.getAudioDevicesForAttributes(
                android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).build(),
            )?.map { it.type }
        }.getOrNull() else null
        val connected = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty().map { it.type }
        return Now(classify(car, routed, connected), routed ?: connected)
    }

    /**
     * The route from car mode, the device types media is [routed] to (null where Android
     * can't say) and every output [connected]: routed to the built-in speaker alone is
     * the phone speaker; without a routing answer, the phone speaker unless something
     * external is connected (the older reckoning).
     */
    internal fun classify(carMode: Boolean, routed: List<Int>?, connected: List<Int>): Kind = when {
        carMode -> Kind.CAR
        !routed.isNullOrEmpty() ->
            if (routed.all { it in SPEAKER }) Kind.PHONE_SPEAKER else Kind.EXTERNAL
        connected.any { it in AudioOutputs.EXTERNAL } -> Kind.EXTERNAL
        else -> Kind.PHONE_SPEAKER
    }

    @android.annotation.SuppressLint("InlinedApi")
    private val SPEAKER = setOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE)
}
