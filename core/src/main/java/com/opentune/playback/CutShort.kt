package com.opentune.playback

/**
 * A stream that is only a taste of the song. Some catalogues answer with a shop's preview, half a
 * minute from the middle, under the full song's name and length. Only a bare FLAC's length can be
 * read before it plays (see [com.opentune.data.lossless.LosslessHeader]); the rest say how long
 * they are once opened, and that is held against the song's own length here.
 */
internal object CutShort {
    /** Previews run half a minute, a minute and a half at most. */
    private const val PREVIEW_MS = 95_000L
    /** Under this much of the song: a radio edit or a video's intro cut away leaves more. */
    private const val SHARE = 0.6

    fun isPreview(songMs: Long, streamMs: Long): Boolean =
        songMs > 0 && streamMs in 1..PREVIEW_MS && streamMs < songMs * SHARE
}
