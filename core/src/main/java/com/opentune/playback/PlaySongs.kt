package com.opentune.playback

/**
 * The start command a home-screen widget sends the player service to play songs without opening
 * the app (see PlaybackService.onStartCommand): the songs as parallel arrays, or a list the
 * service knows by name.
 */
object PlaySongs {
    const val ACTION = "com.opentune.PLAY_SONGS"
    const val EXTRA_IDS = "ids"
    const val EXTRA_TITLES = "titles"
    const val EXTRA_ARTISTS = "artists"
    const val EXTRA_THUMBS = "thumbs"
    const val EXTRA_EXPLICIT = "explicit"
    const val EXTRA_LIST = "list"
    /** The liked songs, in a random order. */
    const val LIST_LIKED = "liked"
}
