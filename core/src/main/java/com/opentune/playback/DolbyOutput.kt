package com.opentune.playback

import android.content.Context
import android.media.MediaCodecList
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import com.opentune.data.addons.DolbyAudio
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.BitPerfectOutput
import com.opentune.data.settings.bitPerfectMode

/**
 * Whether this device can play Dolby audio, and whether the listener wants it. A Dolby
 * stream plays either through a decoder on the phone (many have one for E-AC-3, fewer for
 * AC-4), or passed through untouched to an HDMI or optical output whose receiver decodes it.
 * Add-ons are asked for Dolby only when the setting is on and one of the two is there for
 * that codec; with Hi-Fi (bit-perfect) output on, they aren't, since that path is for PCM.
 */
object DolbyOutput {
    /** The Dolby codecs ([DolbyAudio.CODECS]) a decoder on this device takes. */
    @Volatile var decoded: Set<String> = emptySet()
        private set
    /** The Dolby codecs the current output takes as they are, for a receiver to decode. */
    @Volatile var passedThrough: Set<String> = emptySet()
        private set
    @Volatile private var checked = false

    /** Looks again at the decoders and the output; cheap enough for when the route changes. */
    @OptIn(UnstableApi::class)
    fun refresh(context: Context) {
        decoded = runCatching { decoders() }.getOrDefault(emptySet())
        passedThrough = runCatching {
            val caps = AudioCapabilities.getCapabilities(context, AudioAttributes.DEFAULT, null)
            buildSet {
                if (caps.supportsEncoding(C.ENCODING_AC3)) add("ac3")
                if (caps.supportsEncoding(C.ENCODING_E_AC3)) add("eac3")
                if (caps.supportsEncoding(C.ENCODING_E_AC3_JOC)) add("eac3-joc")
                if (caps.supportsEncoding(C.ENCODING_AC4)) add("ac4")
            }
        }.getOrDefault(emptySet())
        checked = true
    }

    private fun decoders(): Set<String> {
        val types = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filterNot { it.isEncoder }
            .flatMap { it.supportedTypes.map(String::lowercase) }
            .toSet()
        return buildSet {
            if ("audio/ac3" in types) add("ac3")
            if ("audio/eac3" in types) add("eac3")
            // Atmos in E-AC-3 plays on a plain E-AC-3 decoder too, as its 5.1 or 7.1 bed.
            if ("audio/eac3-joc" in types || "audio/eac3" in types) add("eac3-joc")
            if ("audio/ac4" in types) add("ac4")
        }
    }

    /** Whether [codec] can be played here at all, decoded or passed through. */
    fun canPlay(codec: String?): Boolean = codec != null && (codec in decoded || codec in passedThrough)

    /** Whether any Dolby codec can be played here. */
    val available: Boolean get() = decoded.isNotEmpty() || passedThrough.isNotEmpty()

    /** Whether the listener wants Dolby and nothing stands in its way, before any codec is known. */
    fun wanted(): Boolean = checked && available && allowedBySettings()

    /** Whether a stream in [codec] may be asked for and played now. */
    fun wanted(codec: String?): Boolean = checked && canPlay(codec) && allowedBySettings()

    private fun allowedBySettings(): Boolean = AppSettings.playback.value.let {
        it.dolbyAtmos && it.bitPerfectMode == BitPerfectOutput.OFF
    }

    /** For tests: what the device is taken to play. */
    internal fun setForTest(decoded: Set<String>, passedThrough: Set<String> = emptySet()) {
        this.decoded = decoded
        this.passedThrough = passedThrough
        checked = true
    }

    /** What the Settings row says about this device. */
    fun describe(): String = when {
        "ac4" in decoded && "eac3" in decoded -> "This device can play Dolby Atmos (E-AC-3 and AC-4) and Dolby Digital Plus"
        "eac3" in decoded -> "This device can play Dolby Digital Plus, including Atmos tracks in it"
        passedThrough.isNotEmpty() -> "Dolby goes as it is to the connected receiver or TV"
        else -> "This device has no Dolby decoder. Dolby plays only through an HDMI or optical output that takes it"
    }
}
