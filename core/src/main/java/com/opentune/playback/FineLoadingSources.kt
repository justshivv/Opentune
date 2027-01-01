package com.opentune.playback

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource

/**
 * [DefaultMediaSourceFactory], except that a plain audio file (a song's stream, a FLAC) asks the
 * load control whether to go on every [CHECK_BYTES] instead of every megabyte.
 *
 * A megabyte is over a minute of a YouTube stream, so a limit on how far ahead a song is fetched
 * ([LossyHoldBack]) could be passed by that much before it was asked: half a minute while paused
 * became a minute and a half. A quarter of that keeps each limit within seconds of where it's set.
 * Anything else (HLS, DASH, clipped, with subtitles, a picture) is made as before.
 */
@UnstableApi
internal class FineLoadingSources(
    dataSources: DataSource.Factory,
    private val fallback: MediaSource.Factory = DefaultMediaSourceFactory(dataSources),
) : MediaSource.Factory by fallback {
    private val progressive = ProgressiveMediaSource.Factory(dataSources).setContinueLoadingCheckIntervalBytes(CHECK_BYTES)

    override fun createMediaSource(mediaItem: MediaItem): MediaSource =
        if (plainFile(mediaItem)) progressive.createMediaSource(mediaItem) else fallback.createMediaSource(mediaItem)

    companion object {
        const val CHECK_BYTES = 256 * 1024

        /** What [DefaultMediaSourceFactory] would make into a bare [ProgressiveMediaSource] too. */
        internal fun plainFile(item: MediaItem): Boolean {
            val c = item.localConfiguration ?: return false
            // A song's own address never says HLS or DASH, and working that out for each of
            // thousands queued together took most of the time of making their sources.
            val song = c.mimeType == null && videoIdOf(c.uri) != null
            if (!song && Util.inferContentTypeForUriAndMimeType(c.uri, c.mimeType) != C.CONTENT_TYPE_OTHER) return false
            if (c.mimeType?.let { it.startsWith("image/") || it == MimeTypes.APPLICATION_EXTERNALLY_LOADED_IMAGE } == true) return false
            if (c.imageDurationMs != C.TIME_UNSET || c.subtitleConfigurations.isNotEmpty() || c.adsConfiguration != null) return false
            return item.clippingConfiguration == MediaItem.ClippingConfiguration.UNSET
        }
    }
}
