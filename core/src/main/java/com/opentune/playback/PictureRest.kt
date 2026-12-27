package com.opentune.playback

import androidx.media3.common.C
import androidx.media3.common.Player
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest

/** How long the app is off screen before a music video's picture stops being fetched. */
internal const val PICTURE_REST_MS = 30_000L

/**
 * A music video's picture isn't fetched or decoded once the app has been off screen a while: the
 * sound alone plays on, at a fraction of the data and battery. Picture-in-picture counts as on
 * screen. Back in the app, the picture loads again at the song's place.
 */
internal suspend fun restPictureOffScreen(player: Player, shown: Flow<Boolean>, afterMs: Long = PICTURE_REST_MS) {
    fun picture(on: Boolean) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !on).build()
    }
    var resting = false
    shown.collectLatest { on ->
        if (on) {
            if (resting) { resting = false; picture(true) }
        } else {
            delay(afterMs)
            // Whatever plays now: the next song in the queue can be a video too.
            resting = true
            picture(false)
        }
    }
}
