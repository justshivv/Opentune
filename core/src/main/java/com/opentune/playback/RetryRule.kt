package com.opentune.playback

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource

/**
 * How many times a song that failed is tried again before the next one plays. Each refusal of a
 * YouTube stream (403, 404, 410) stands down the client that gave it, so the next try comes from
 * another: with one try only, a second client refused as well a few seconds in cost the song.
 */
internal object RetryRule {
    private val REFUSED = setOf(403, 404, 410)

    fun tries(error: Throwable): Int {
        val refused = generateSequence(error) { it.cause }.take(12).any { (it as? HttpDataSource.InvalidResponseCodeException)?.responseCode in REFUSED } ||
            (error as? PlaybackException)?.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        return if (refused) 3 else 1
    }
}
