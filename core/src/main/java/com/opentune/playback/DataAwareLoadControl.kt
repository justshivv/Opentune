package com.opentune.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import com.opentune.data.DataPolicy

/**
 * How far ahead of the song the player may fetch, decided by the network
 * rather than fixed.
 *
 * [base] alone lets the player hold a quarter of an hour of audio: it counts
 * what's buffered across the whole queue, so with the song in it went on to
 * the next, and the one after, and it never looked at whether anything was
 * playing. Measured on a phone (issue #48), a song played for a minute and
 * then paused went on to fetch 14 MB more, four songs deep into the queue.
 *
 * So, before [base] is asked at all:
 *
 *  - A song that isn't the one playing is only fetched once the buffer is
 *    down to [NEXT_SONG_LEAD_US]: enough that it follows on without a gap,
 *    not a download of the queue. (Preloading the very next song's first
 *    seconds is a separate question, [shouldContinuePreloading], left as is.)
 *  - On a metered network or with Data saver on ([saving]), the song playing
 *    is fetched [SAVING_AHEAD_US] ahead, and while paused only as far as
 *    [RESUME_WINDOW_US], which is what pressing play again needs.
 *  - Otherwise the song playing is fetched whole, as before: a fetched song
 *    is fetched once and seeks within it are instant.
 *
 * Songs on the phone (files, downloads) are no one's data: [base] decides.
 *
 * Every other question goes to [base] unchanged. Each is passed on by hand:
 * [LoadControl]'s methods all have defaults, and Kotlin's `by` would leave
 * those in place instead of asking [base].
 */
@OptIn(UnstableApi::class)
internal class DataAwareLoadControl(
    private val base: LoadControl,
    private val saving: () -> Boolean = DataPolicy::saving,
) : LoadControl {

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
        mayFetch(parameters.playbackPositionUs, parameters.bufferedDurationUs, parameters.playWhenReady, isLocal(parameters), saving()) &&
            base.shouldContinueLoading(parameters)

    private val window = Timeline.Window()
    private val period = Timeline.Period()

    /** Whether what's loading is read from the phone itself. Called on the playback thread only. */
    private fun isLocal(parameters: LoadControl.Parameters): Boolean = runCatching {
        val timeline = parameters.timeline
        if (timeline.isEmpty) return@runCatching false
        val index = timeline.getPeriodByUid(parameters.mediaPeriodId.periodUid, period).windowIndex
        val scheme = timeline.getWindow(index, window).mediaItem.localConfiguration?.uri?.scheme
        scheme == "file" || scheme == "content" || scheme == "asset" || scheme == "android.resource"
    }.getOrDefault(false)

    override fun onPrepared(playerId: PlayerId) = base.onPrepared(playerId)

    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<out ExoTrackSelection?>,
    ) = base.onTracksSelected(parameters, trackGroups, trackSelections)

    override fun onStopped(playerId: PlayerId) = base.onStopped(playerId)

    override fun onReleased(playerId: PlayerId) = base.onReleased(playerId)

    override fun getAllocator(playerId: PlayerId): Allocator = base.getAllocator(playerId)

    override fun getBackBufferDurationUs(playerId: PlayerId): Long = base.getBackBufferDurationUs(playerId)

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean = base.retainBackBufferFromKeyframe(playerId)

    override fun shouldContinuePreloading(
        playerId: PlayerId,
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        bufferedDurationUs: Long,
    ): Boolean = base.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean = base.shouldStartPlayback(parameters)

    companion object {
        /** On a metered network, how far ahead of the song the player fetches. */
        const val SAVING_AHEAD_US = 2 * 60 * C.MICROS_PER_SECOND

        /** Paused on a metered network: what's kept ready so play starts at once. */
        const val RESUME_WINDOW_US = 30 * C.MICROS_PER_SECOND

        /** A song that isn't playing yet is fetched once this little is left buffered before it. */
        const val NEXT_SONG_LEAD_US = 30 * C.MICROS_PER_SECOND

        /**
         * Whether more may be fetched. [playbackPositionUs] is the player's
         * place in the song being loaded: negative while that song is still
         * to come, by as much as is left to play before it. [bufferedUs] is
         * everything buffered from where the player is now.
         */
        fun mayFetch(playbackPositionUs: Long, bufferedUs: Long, playWhenReady: Boolean, local: Boolean, saving: Boolean): Boolean {
            if (local) return true
            if (playbackPositionUs < 0) return bufferedUs < NEXT_SONG_LEAD_US
            if (!saving) return true
            return bufferedUs < if (playWhenReady) SAVING_AHEAD_US else RESUME_WINDOW_US
        }
    }
}
