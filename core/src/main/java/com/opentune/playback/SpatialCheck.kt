package com.opentune.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build

/**
 * Whether this phone, on this output, can spatialize the music right now:
 * the four conditions Android itself asks, read as one honest state the
 * way Mornye reports it. No guessing from the device name; the system's
 * own Spatializer answers.
 */
object SpatialCheck {

    enum class State {
        /** Spatializing on the current output. */
        ACTIVE,
        /** The device can, but spatial audio is off in system settings. */
        SYSTEM_OFF,
        /** The device or the current output cannot spatialize. */
        UNAVAILABLE,
    }

    fun state(context: Context, channels: Int = 2, sampleRateHz: Int = 48_000): State {
        if (Build.VERSION.SDK_INT < 32) return State.UNAVAILABLE
        val manager = context.getSystemService(AudioManager::class.java) ?: return State.UNAVAILABLE
        val spatializer = manager.spatializer
        if (spatializer.immersiveAudioLevel == android.media.Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE) {
            return State.UNAVAILABLE
        }
        if (!spatializer.isEnabled) return State.SYSTEM_OFF
        if (!spatializer.isAvailable) return State.UNAVAILABLE
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRateHz.coerceAtLeast(8_000))
            .setChannelMask(
                if (channels >= 6) AudioFormat.CHANNEL_OUT_5POINT1
                else AudioFormat.CHANNEL_OUT_STEREO
            )
            .build()
        return if (spatializer.canBeSpatialized(attributes, format)) State.ACTIVE else State.UNAVAILABLE
    }
}
