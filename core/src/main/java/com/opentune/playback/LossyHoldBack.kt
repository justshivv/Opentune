package com.opentune.playback

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator

/**
 * How far ahead the player fetches, on top of [base]'s own rules:
 * - [aheadUs] while [held] says a better copy of the song is being looked for. Otherwise the
 *   player fetched the lossy stream (and the next songs') many minutes ahead in seconds, only
 *   for the FLAC to replace it: data spent on audio never heard.
 * - [flacAheadUs] while the song being fetched is a FLAC ([flac]). Fetched in pieces (see
 *   [ChunkedDataSource]) and only this far ahead, a song skipped partway has used the data
 *   for the part heard and a minute more, not the whole file.
 * - [flacStartUs] of a FLAC song that is still ahead of the one playing ([playing] names that
 *   one): enough for it to start on its FLAC at once, not its whole file before it's reached.
 * While [whole] says so, a FLAC is fetched as far as any other stream instead.
 * - While [saving] (Data saver, see [com.opentune.data.DataPolicy]), for a song that comes over
 *   the network: the song playing at most [SAVING_AHEAD_US] ahead ([SAVING_FLAC_AHEAD_US] for a
 *   FLAC), a song after it its first [SAVING_NEXT_US] (enough to start at once, or to blend into;
 *   a FLAC song ahead as far as [whole] asks, a choice made for it), and while paused only
 *   [SAVING_PAUSED_US] past the place ([SAVING_FLAC_PAUSED_US] for a FLAC), until play.
 * - A music video is capped at [videoAheadUs], bounding the video sample memory held ahead
 *   to the time cap and its resume gap instead of what the base control's time and byte
 *   targets allow at the video's bitrate.
 * Otherwise, and once the search is over, [base] buffers as far as it likes.
 *
 * Each of these, once it has stopped the fetching, lets it go on only when what's buffered has
 * fallen some way under it ([RESUME_GAP_US], at most half of it). Each stop now ends the request
 * under it (see [HangUpWhenIdle]); without the gap that was a new request every few seconds.
 * Every time fetching is held, [onHold] is told, so that request ends at once.
 */
// The older forms Media3 still calls on some paths are passed on too.
@Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal class LossyHoldBack(
    private val base: LoadControl,
    private val aheadUs: Long,
    private val flacAheadUs: Long = Long.MAX_VALUE,
    private val flac: (MediaItem) -> Boolean = { false },
    private val flacStartUs: Long = Long.MAX_VALUE,
    private val playing: () -> String? = { null },
    private val whole: () -> Boolean = { false },
    private val saving: () -> Boolean = { false },
    private val onHold: () -> Unit = {},
    /** How far ahead a music video is fetched, regardless of [base]'s time-over-size rule. */
    private val videoAheadUs: Long = VIDEO_AHEAD_US,
    private val held: () -> Boolean,
) : LoadControl {
    // Kept for the playback thread, the only one that calls this.
    private val period = Timeline.Period()
    private val window = Timeline.Window()

    // Every call is passed on to [base] by hand. Kotlin's `by` delegation skips the methods Java's
    // LoadControl gives default bodies, and those defaults throw "not implemented": the player's
    // own onPrepared went to one of them and the app crashed as it opened.
    override fun onPrepared(playerId: PlayerId) = base.onPrepared(playerId)
    override fun onPrepared() = base.onPrepared()
    override fun onTracksSelected(parameters: LoadControl.Parameters, trackGroups: TrackGroupArray, trackSelections: Array<out ExoTrackSelection?>) =
        base.onTracksSelected(parameters, trackGroups, trackSelections)
    override fun onTracksSelected(playerId: PlayerId, timeline: Timeline, mediaPeriodId: MediaSource.MediaPeriodId, renderers: Array<out Renderer>,
        trackGroups: TrackGroupArray, trackSelections: Array<out ExoTrackSelection?>) =
        base.onTracksSelected(playerId, timeline, mediaPeriodId, renderers, trackGroups, trackSelections)
    override fun onTracksSelected(timeline: Timeline, mediaPeriodId: MediaSource.MediaPeriodId, renderers: Array<out Renderer>,
        trackGroups: TrackGroupArray, trackSelections: Array<out ExoTrackSelection?>) =
        base.onTracksSelected(timeline, mediaPeriodId, renderers, trackGroups, trackSelections)
    override fun onTracksSelected(renderers: Array<out Renderer>, trackGroups: TrackGroupArray, trackSelections: Array<out ExoTrackSelection?>) =
        base.onTracksSelected(renderers, trackGroups, trackSelections)
    override fun onStopped(playerId: PlayerId) = base.onStopped(playerId)
    override fun onStopped() = base.onStopped()
    override fun onReleased(playerId: PlayerId) = base.onReleased(playerId)
    override fun onReleased() = base.onReleased()
    override fun getAllocator(playerId: PlayerId): Allocator = base.getAllocator(playerId)
    override fun getBackBufferDurationUs(playerId: PlayerId): Long = base.getBackBufferDurationUs(playerId)
    override fun getBackBufferDurationUs(): Long = base.backBufferDurationUs
    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean = base.retainBackBufferFromKeyframe(playerId)
    override fun retainBackBufferFromKeyframe(): Boolean = base.retainBackBufferFromKeyframe()
    override fun shouldContinueLoading(playbackPositionUs: Long, bufferedDurationUs: Long, playbackSpeed: Float): Boolean =
        base.shouldContinueLoading(playbackPositionUs, bufferedDurationUs, playbackSpeed)
    override fun shouldContinuePreloading(playerId: PlayerId, timeline: Timeline, mediaPeriodId: MediaSource.MediaPeriodId, bufferedDurationUs: Long): Boolean {
        // A preload is always of a song ahead; its buffer is its own.
        val item = item(timeline, mediaPeriodId)
        val isFlac = item?.let(flac) == true
        val enough = (bufferedDurationUs >= flacStartUs && !whole() && isFlac) ||
                (item != null && streamed(item) && !(isFlac && whole()) && bufferedDurationUs >= SAVING_NEXT_US && saving())
        if (enough) { onHold(); return false }
        return base.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)
    }
    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean = base.shouldStartPlayback(parameters)
    override fun shouldStartPlayback(timeline: Timeline, mediaPeriodId: MediaSource.MediaPeriodId, bufferedDurationUs: Long,
        playbackSpeed: Float, rebuffering: Boolean, targetLiveOffsetUs: Long): Boolean =
        base.shouldStartPlayback(timeline, mediaPeriodId, bufferedDurationUs, playbackSpeed, rebuffering, targetLiveOffsetUs)
    override fun shouldStartPlayback(bufferedDurationUs: Long, playbackSpeed: Float, rebuffering: Boolean, targetLiveOffsetUs: Long): Boolean =
        base.shouldStartPlayback(bufferedDurationUs, playbackSpeed, rebuffering, targetLiveOffsetUs)

    /** The song whose fetching was last stopped here, for [RESUME_GAP_US]. */
    private var resting: MediaSource.MediaPeriodId? = null

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        val go = decide(parameters)
        if (!go) onHold()
        return go
    }

    private fun decide(p: LoadControl.Parameters): Boolean {
        val ahead = p.bufferedDurationUs
        val rest = resting == p.mediaPeriodId
        val item = loading(p)
        // A song after the one playing: the player's place in it is negative, by as much as is
        // left to play before it starts. Its own part of what's buffered is what's past that.
        val later = p.playbackPositionUs < 0 || (item != null && playing()?.let { it != item.mediaId } == true)
        val own = if (p.playbackPositionUs < 0) (ahead + p.playbackPositionUs).coerceAtLeast(0) else ahead
        val isFlac = item != null && flac(item)
        val isVideo = item != null && isVideoItem(item)
        val stop = (isVideo && over(ahead, videoAheadUs, rest)) ||
                (held() && over(ahead, aheadUs, rest)) ||
                (isFlac && !whole() && if (later) over(own, flacStartUs, rest) else over(ahead, flacAheadUs, rest)) ||
                (item != null && streamed(item) && saving() && when {
                    !p.playWhenReady -> over(ahead, if (isFlac) SAVING_FLAC_PAUSED_US else SAVING_PAUSED_US, rest)
                    later -> !(isFlac && whole()) && over(own, SAVING_NEXT_US, rest)
                    isFlac -> over(ahead, SAVING_FLAC_AHEAD_US, rest)
                    // Just started, it may well be skipped: what's fetched past that is thrown away.
                    p.playbackPositionUs < SAVING_SETTLED_US -> over(ahead, SAVING_START_US, rest)
                    else -> over(ahead, SAVING_AHEAD_US, rest)
                })
        if (stop) {
            resting = p.mediaPeriodId
            return false
        }
        resting = null
        return base.shouldContinueLoading(p)
    }

    /** [buffered] has reached [cap]; or, [rest]ing under it, hasn't yet fallen [RESUME_GAP_US] under it. */
    private fun over(buffered: Long, cap: Long, rest: Boolean): Boolean =
        buffered >= if (rest) cap - minOf(RESUME_GAP_US, cap / 2) else cap

    /** Read over the network, so Data saver counts it: not a file or a download on the phone. */
    private fun streamed(item: MediaItem): Boolean {
        val uri = item.localConfiguration?.uri ?: return false
        return videoIdOf(uri) != null || uri.scheme == "http" || uri.scheme == "https"
    }

    /** Whether [item] is a music-video item: merged video mode or its picture-only source. */
    private fun isVideoItem(item: MediaItem): Boolean {
        val uri = item.localConfiguration?.uri ?: return false
        return isVideoUri(uri) || isVideoOnlyUri(uri)
    }

    /** The song the player is fetching now. */
    private fun loading(p: LoadControl.Parameters): MediaItem? = item(p.timeline, p.mediaPeriodId)

    private fun item(timeline: Timeline, id: MediaSource.MediaPeriodId): MediaItem? {
        if (timeline.isEmpty) return null
        val index = timeline.getIndexOfPeriod(id.periodUid)
        if (index == C.INDEX_UNSET) return null
        return timeline.getWindow(timeline.getPeriod(index, period).windowIndex, window).mediaItem
    }

    companion object {
        /** Saving data, how far ahead of the place the song playing is fetched. */
        const val SAVING_AHEAD_US = 120_000_000L
        /** Saving data, the same until the song has played [SAVING_SETTLED_US]. */
        const val SAVING_START_US = 60_000_000L
        const val SAVING_SETTLED_US = 30_000_000L
        /** Saving data, a FLAC's: a minute of one is several megabytes, and a skip throws it away. */
        const val SAVING_FLAC_AHEAD_US = 30_000_000L
        /** Saving data and paused, how far past the place is kept ready, so play starts at once. */
        const val SAVING_PAUSED_US = 30_000_000L
        const val SAVING_FLAC_PAUSED_US = 15_000_000L
        /** Saving data, how much of a song after the one playing is fetched before it plays. */
        const val SAVING_NEXT_US = PreloadSteps.BUFFER_US
        /** How far under a limit what's buffered falls before fetching goes on. */
        const val RESUME_GAP_US = 30_000_000L
        /** How far ahead a music video is fetched: enough to start and ride out a dip, not 15 minutes of video. */
        const val VIDEO_AHEAD_US = 30_000_000L
    }
}
