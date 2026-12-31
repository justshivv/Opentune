package com.opentune.playback

import android.net.Uri
import android.os.Bundle
import androidx.car.app.mediaextensions.MetadataExtras
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util

/** How the song playing sounds, for the car's own player to show: only what's lossless or Dolby is worth the room. */
@UnstableApi
internal object CarQuality {
    /** "FLAC 24/96", "Dolby Atmos"; null for ordinary audio. */
    fun of(tracks: Tracks): String? = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
        ?.let { g -> (0 until g.length).firstOrNull(g::isTrackSelected)?.let(g::getTrackFormat) }?.let(::of)

    fun of(format: Format): String? {
        val codec = when (format.sampleMimeType) {
            MimeTypes.AUDIO_FLAC -> "FLAC"
            MimeTypes.AUDIO_ALAC -> "ALAC"
            MimeTypes.AUDIO_RAW -> "PCM"
            else -> return dolbyName(AudioFormatInfo(format.codecs, null, null, null, mime = format.sampleMimeType))
        }
        val flac = LosslessAudioPolicy.streamInfo(format)
        val bits = flac?.bits ?: if (Util.isEncodingLinearPcm(format.pcmEncoding)) Util.getByteDepth(format.pcmEncoding) * 8 else null
        val rate = (flac?.rate ?: format.sampleRate).takeIf { it > 0 }
            ?.let { String.format(java.util.Locale.ROOT, "%.1f", it / 1000.0).removeSuffix(".0") }
        return listOfNotNull(codec, listOfNotNull(bits?.toString(), rate).joinToString("/").ifEmpty { null }).joinToString(" ")
    }

    /**
     * [metadata] with [quality] after the artist in the lines meant only for display, which cars go
     * by: the artist itself stays, as scrobblers and others read the session too. It's given as the
     * format's icon as well, which cars with Google built in show; Android Auto may not.
     */
    fun note(metadata: MediaMetadata, quality: String, packageName: String): MediaMetadata {
        val icon = Uri.Builder().scheme(android.content.ContentResolver.SCHEME_ANDROID_RESOURCE).authority(packageName).appendPath("drawable")
            .appendPath(if (quality.startsWith("Dolby")) "symbol_dolby" else "symbol_high_quality_rounded").build().toString()
        return metadata.buildUpon()
            .setDisplayTitle(metadata.displayTitle ?: metadata.title)
            .setDescription(metadata.description ?: metadata.albumTitle)
            .setSubtitle(listOfNotNull(metadata.artist?.toString()?.takeIf { it.isNotBlank() }, quality).joinToString(" · "))
            .setExtras(Bundle(metadata.extras ?: Bundle()).apply {
                putString(MetadataExtras.KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI, icon)
                putString(MetadataExtras.KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI, icon)
            })
            .build()
    }
}
