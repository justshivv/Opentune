package com.opentune.playback

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.opentune.data.settings.SoundSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether a song is stretched in time: speed or pitch off normal, silence
 * skipped, or a listening room nudging its speed to keep in sync. Media3 does
 * all of that only on 16-bit output, so float output is set aside while it is.
 */
fun isStretched(sound: SoundSettings, skipSilence: Boolean, inRoom: Boolean): Boolean =
    kotlin.math.abs(sound.speed - 1f) > 0.001f || kotlin.math.abs(sound.pitch - 1f) > 0.001f || skipSilence || inRoom

/**
 * Applies the Remix settings that aren't done in [dsp.DspAudioProcessor]:
 * speed and pitch through ExoPlayer's time-stretching, and nothing else.
 * Reverb used to run here through Android's PresetReverb, a second engine
 * beside the room's tail, device-dependent and outside the DSP chain; it
 * now rings on that same tail engine in the chain (see
 * [dsp.roomParams]), so it works on every phone and answers to the same
 * bit-perfect bypass as everything else in there. Bass boost is a filter
 * in the app's own DSP too.
 */
@OptIn(UnstableApi::class)
class SoundEffects(private val player: ExoPlayer) {

    fun apply(settings: SoundSettings) {
        player.playbackParameters = PlaybackParameters(settings.speed, settings.pitch)
    }

    companion object {
        /**
         * Always true now: the reverb is the app's own, so no device lacks
         * it. Kept only while the Remix sheet still asks — its
         * unsupported branch, and this with it, goes when the sheet does
         * in the effects-gallery slices.
         */
        @Deprecated("Reverb runs on the room tail engine and is always available")
        val reverbAvailable = MutableStateFlow(true).asStateFlow()
    }
}
