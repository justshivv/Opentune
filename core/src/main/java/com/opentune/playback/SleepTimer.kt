package com.opentune.playback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * When playback should stop: at a clock time, or when the current track
 * ends. Set from the player's menu; [PlaybackService] carries it out.
 */
object SleepTimer {
    sealed interface State {
        data object Off : State
        data class At(val endsAtMs: Long, val startedAtMs: Long = System.currentTimeMillis()) : State
        data object EndOfTrack : State
    }

    private val _state = MutableStateFlow<State>(State.Off)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _windDown = MutableStateFlow(0f)
    /** How far the wind-down at the end has gone, 0 (not started) to 1 (silent); the player dims with it. */
    val windDown: StateFlow<Float> = _windDown.asStateFlow()

    internal fun setWindDown(v: Float) {
        _windDown.value = v
    }

    /** How long the fade before the end lasts for a timer of [totalMs]: three minutes, or a third of a short one. */
    fun fadeMsFor(totalMs: Long): Long = minOf(3 * 60_000L, totalMs / 3).coerceAtLeast(5_000L)

    /** The volume at a point of the fade, 1 down to 0: barely lower at first, halfway at the middle, gone at the end. */
    fun gainAt(fraction: Float): Float {
        val c = kotlin.math.cos(fraction.coerceIn(0f, 1f) * Math.PI.toFloat() / 2f)
        return c * c
    }

    fun startMinutes(minutes: Int) {
        _state.value = State.At(System.currentTimeMillis() + minutes * 60_000L)
    }

    /** Pushes a running timer back by [minutes]. */
    fun addMinutes(minutes: Int) {
        val s = _state.value as? State.At ?: return
        _state.value = s.copy(endsAtMs = s.endsAtMs + minutes * 60_000L)
    }

    fun endOfTrack() {
        _state.value = State.EndOfTrack
    }

    fun cancel() {
        _state.value = State.Off
    }
}

/** Requests from the UI that the service carries out directly (same process). */
object PlaybackRequests {
    /** True while a quality upgrade is switching the song onto another stream. */
    @Volatile var switchingStream = false
    /** When the last stream switch ended (elapsedRealtime), for the moment after it to settle. */
    @Volatile var switchEndedAt = 0L

    /**
     * While a quality switch has another player sounding the song (or the song
     * silent for a moment between streams), where the song really is; null
     * otherwise. The main player's own position stalls and jumps through a
     * switch, and the lyrics and seek bar read this instead so they carry on
     * with what's heard. Same process as the service, read on the main thread.
     */
    @Volatile var soundingPosition: (() -> Long)? = null

    /**
     * Where the main player's song is being heard, in milliseconds,
     * whenever the service is alive; null otherwise. This is the
     * ordinary heard position — [soundingPosition] only takes over
     * from it while a quality switch has another player sounding the
     * song. Pictures that must move with the sound (the orbit) read
     * the song's position from here and ask what the sound was doing
     * at that moment, instead of keeping a clock of their own that
     * starts from an arbitrary offset. Read on the main thread only.
     */
    @Volatile var heardPosition: (() -> Long)? = null

    /**
     * Whether the main player is actually sounding, for pictures
     * that move with the sound and must freeze on pause; null
     * while the service isn't alive. Read on the main thread only.
     */
    @Volatile var playing: (() -> Boolean)? = null

    private val _songPlaying = MutableStateFlow<Boolean?>(null)

    /**
     * Whether a loaded song is sounding, for pictures that follow
     * the song: true while it plays, false while a loaded song
     * stands paused, null while no song is loaded or the service
     * isn't alive — no song holds no picture. The service
     * publishes every change, so a picture page settles on pause
     * and wakes on resume without polling for either.
     */
    val songPlaying: StateFlow<Boolean?> = _songPlaying.asStateFlow()

    internal fun publishSongPlaying(playing: Boolean?) {
        _songPlaying.value = playing
    }

    private val _pageCovered = MutableStateFlow(false)

    /**
     * Whether the full player stands over the page beneath it.
     * Pictures under it freeze where they stand and resume
     * from the same pose when it comes down, instead of
     * animating unseen behind it.
     */
    val pageCovered: StateFlow<Boolean> = _pageCovered.asStateFlow()

    fun publishPageCovered(covered: Boolean) {
        _pageCovered.value = covered
    }

    private val _upgrade = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val upgrade: kotlinx.coroutines.flow.SharedFlow<Unit> = _upgrade

    /** Look for a better stream for the current song now, and swap if one exists. */
    fun upgradeQuality() {
        _upgrade.tryEmit(Unit)
    }

    private val _revert = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val revert: kotlinx.coroutines.flow.SharedFlow<Unit> = _revert

    /** Put the current song back on its original stream, leaving the better one an add-on gave it. */
    fun revertQuality() {
        _revert.tryEmit(Unit)
    }

    private val _upgradeResult = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** How an [upgradeQuality] or [revertQuality] request went, in a sentence for the listener. */
    val upgradeResult: kotlinx.coroutines.flow.SharedFlow<String> = _upgradeResult

    fun report(message: String) {
        _upgradeResult.tryEmit(message)
    }

    private val _picked = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** Songs whose stream picked in Search arrived after they'd started: switch to it. */
    val picked: kotlinx.coroutines.flow.SharedFlow<String> = _picked

    /** The stream picked in Search for [videoId] is ready now; if that song is playing, it moves onto it. */
    fun switchToPicked(videoId: String) {
        _picked.tryEmit(videoId)
    }

    private val _videoMode = kotlinx.coroutines.flow.MutableSharedFlow<Pair<String, Boolean>>(extraBufferCapacity = 1)
    /** Show or hide the playing song's music video, as (song, on) pairs. */
    val videoMode: kotlinx.coroutines.flow.SharedFlow<Pair<String, Boolean>> = _videoMode

    /** Ask the service to put [videoId] onto its music video, or back onto the song. */
    fun setVideoMode(videoId: String, on: Boolean) {
        _videoMode.tryEmit(videoId to on)
    }

    private class StartAsVideo(val videoId: String, val at: Long)
    @Volatile private var startAsVideo: StartAsVideo? = null

    /**
     * [videoId], about to be played, plays as its music video from the start; null withdraws
     * the request (anything else played instead). A request is good for [START_AS_VIDEO_MS].
     */
    fun startAsVideo(videoId: String?) {
        startAsVideo = videoId?.let { StartAsVideo(it, android.os.SystemClock.elapsedRealtime()) }
    }

    /** The song asked to start as a video, if it's [videoId] and it was asked just now; asked once. */
    fun takeStartAsVideo(videoId: String?): String? {
        val asked = startAsVideo ?: return null
        if (android.os.SystemClock.elapsedRealtime() - asked.at > START_AS_VIDEO_MS) { startAsVideo = null; return null }
        if (videoId != asked.videoId) return null
        startAsVideo = null
        return asked.videoId
    }

    private const val START_AS_VIDEO_MS = 15_000L

    private val _videoQuality = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 1)
    /** Songs whose music video should move onto the picture size now chosen. */
    val videoQuality: kotlinx.coroutines.flow.SharedFlow<String> = _videoQuality

    /** The chosen video size changed: if [videoId] is playing its video, it moves to that size where it stands. */
    fun setVideoQuality(videoId: String) {
        _videoQuality.tryEmit(videoId)
    }
}

/** Within this of its end, a song that gives way to another came to its end; before it, it was skipped. */
private const val SONG_END_SLACK_MS = 10_000L

/**
 * "End of song" on a speaker that keeps the queue itself, which can't be told to stop at a song's end:
 * pauses it as the next song comes on. A song skipped by hand passes the timer on to the next one.
 * True once the music has stopped; false if [here] says the speaker no longer has the queue.
 */
internal suspend fun pauseAfterSong(speaker: androidx.media3.common.Player, everyMs: Long = 300, here: () -> Boolean): Boolean {
    var song = speaker.currentMediaItem?.mediaId
    var last = 0L
    var length = 0L
    while (here()) {
        if (!speaker.playWhenReady || speaker.playbackState == androidx.media3.common.Player.STATE_ENDED) return true
        val now = speaker.currentMediaItem?.mediaId
        val at = speaker.currentPosition
        val nearEnd = length <= 0 || last > length - SONG_END_SLACK_MS
        // The same song again, on repeat, starts over.
        if (now != song || (length > 0 && nearEnd && at + SONG_END_SLACK_MS < last)) {
            if (nearEnd) { speaker.pause(); return true }
            song = now
        }
        last = at
        length = speaker.duration
        kotlinx.coroutines.delay(everyMs)
    }
    return false
}
