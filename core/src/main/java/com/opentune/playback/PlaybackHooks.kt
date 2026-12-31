package com.opentune.playback

import android.content.Context
import androidx.media3.session.MediaNotification

/**
 * What an app built on core adds to the shared player service. The watch
 * sets [notificationProvider] to mark the playback notification as an
 * ongoing activity; the phone sets nothing and gets Media3's default.
 */
object PlaybackHooks {
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    @Volatile var notificationProvider: ((Context) -> MediaNotification.Provider)? = null
    /** A player connection the app already holds, for the service to use instead of making its own (the watch's). */
    @Volatile var sharedPlayer: ((Context) -> PlayerConnection)? = null
    /** Positions that slip back a little without a seek are put right (see [PositionSteadier]): the watch's Bluetooth needs it. */
    @Volatile var steadyPosition = false
    /**
     * While this device controls another that plays, the service keeps Connect going with the app
     * closed, and so the media controls showing that device (the watch's).
     */
    @Volatile var keepRemote = false
    /**
     * Whether music may play from a watch's own speaker, asked each time the player is built (see
     * [PlayerConnection.reopen] for a change to take effect). Unset, or false, a watch plays only
     * once headphones or another speaker are connected. Other devices always play from theirs.
     */
    @Volatile var watchSpeakerAllowed: (() -> Boolean)? = null
    /**
     * Loads the covers the media session shows (notification, lock screen, car). Unset, Media3's
     * own loader is used, which keeps no copy on disk and fetches a song's cover again each time
     * it starts; the phone app sets one that reads through its image cache.
     */
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    @Volatile var sessionArtwork: ((Context) -> androidx.media3.common.util.BitmapLoader)? = null
}
