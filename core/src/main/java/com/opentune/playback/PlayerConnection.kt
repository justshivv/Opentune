package com.opentune.playback

import android.content.ComponentName
import android.content.Context
import android.view.Surface
import android.view.TextureView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Tracks
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionToken
import com.opentune.data.innertube.StreamResolver
import com.opentune.data.innertube.VideoQuality
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.guava.await
import kotlin.math.roundToInt

/**
 * The app's one connection to [PlaybackService], wrapping a [MediaController]
 * behind Compose-friendly state.
 *
 * Everything here is read back from the controller rather than tracked on the
 * side, because the queue also changes from places this class doesn't drive:
 * the service appends autoplay radio and skips tracks that fail, and the
 * notification has its own next/previous buttons.
 */
class PlayerConnection(private val context: Context) {

    private var controller: MediaController? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var smartJob: Job? = null

    /** True once the controller is connected and commands will be heard. */
    private val _connected = MutableStateFlow(false)
    val connected = _connected.asStateFlow()

    private val _currentSong = MutableStateFlow<Song?>(null)
    val currentSong = _currentSong.asStateFlow()

    private val _queue = MutableStateFlow<List<Song>>(emptyList())
    val queue = _queue.asStateFlow()

    private val _currentIndex = MutableStateFlow(0)
    val currentIndex = _currentIndex.asStateFlow()

    /** Queue indices still to play after the current one, in play order. */
    private val _upNext = MutableStateFlow<List<Int>>(emptyList())
    val upNext = _upNext.asStateFlow()

    private val _hasNext = MutableStateFlow(false)
    val hasNext = _hasNext.asStateFlow()
    private val _hasPrevious = MutableStateFlow(false)
    /** A song before this one in the queue (going back otherwise only starts this one over). */
    val hasPrevious = _hasPrevious.asStateFlow()

    private val _videoMode = MutableStateFlow(false)
    /** True while the playing song is on its music video instead of its audio stream. */
    val videoMode = _videoMode.asStateFlow()

    private val _videoAvailable = MutableStateFlow(false)
    /** Whether the playing song has a music video it can switch to. */
    val videoAvailable = _videoAvailable.asStateFlow()

    /** The song a video-availability walk is currently running for, if any. */
    private var videoCheckId: String? = null
    private var videoCheck: kotlinx.coroutines.Job? = null

    /** The song and chosen size last prefetched for video mode, so a failed prefetch is not retried on every event. */
    private var videoPrefetchKey: String? = null

    init {
        // The switch is a setting (on by default): turning it off takes the
        // switch away at once, and a song playing its video comes back to
        // its audio stream.
        scope.launch {
            AppSettings.playback.collect { playback ->
                if (!playback.videoModeEnabled) {
                    _videoAvailable.value = false
                    videoPrefetchKey = null
                    if (_videoMode.value) setVideoMode(false)
                }
            }
        }
    }

    private val _videoSize = MutableStateFlow(VideoSize.UNKNOWN)
    /** The playing stream's picture size, so the video surface can fit itself. */
    val videoSize = _videoSize.asStateFlow()

    private val _firstFrames = MutableStateFlow(0)
    /**
     * Rises each time the player renders the first frame of a picture onto its surface (a
     * video starting, another song's video, a new surface): the player's box keeps the cover
     * until then.
     */
    val firstFrames = _firstFrames.asStateFlow()

    private val _shuffleEnabled = MutableStateFlow(false)
    val shuffleEnabled = _shuffleEnabled.asStateFlow()

    private val _shuffleMode = MutableStateFlow(ShuffleMode.OFF)
    /** What the player's shuffle button shows; see [cycleShuffle]. */
    val shuffleMode = _shuffleMode.asStateFlow()

    private val _smartShuffleAvailable = MutableStateFlow(false)
    /** Whether the queue came from a playlist or album, the only kind smart shuffle applies to. */
    val smartShuffleAvailable = _smartShuffleAvailable.asStateFlow()

    private val _repeatMode = MutableStateFlow(Player.REPEAT_MODE_OFF)
    val repeatMode = _repeatMode.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs = _durationMs.asStateFlow()
    private val _durationOf = MutableStateFlow<Pair<String?, Long>>(null to 0L)
    /**
     * The duration together with the item it belongs to. Just after a song
     * changes, [durationMs] can still hold the last song's for a moment;
     * this says whose it is.
     */
    val durationOf = _durationOf.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying = _isPlaying.asStateFlow()

    private val audio = context.getSystemService(android.media.AudioManager::class.java)
        ?.takeUnless { it.isVolumeFixed }
    private val _volume = MutableStateFlow(1f)
    /**
     * How loud this device plays, 0 to 1, for the person's other devices to show and change: its
     * media volume, or the player's own where the device's is fixed (many TVs).
     */
    val volume = _volume.asStateFlow()

    private val _isSounding = MutableStateFlow(false)
    /** Really sounding right now — playing and ready, not merely meant to play while a stream loads. The Canvas follows this, so it waits frozen until the song itself starts. */
    val isSounding = _isSounding.asStateFlow()

    private val _isBuffering = MutableStateFlow(false)
    val isBuffering = _isBuffering.asStateFlow()
    private val _loadingMessage = MutableStateFlow<String?>(null)
    val loadingMessage = _loadingMessage.asStateFlow()
    private var bufferingSince = 0L
    private var connectionWatch: Job? = null

    private fun refreshLoading(player: Player) {
        val stalled = player.playbackState == Player.STATE_BUFFERING && PlaybackRequests.soundingPosition == null
        val online = AppSettings.isOnline()
        val now = android.os.SystemClock.elapsedRealtime()
        if (stalled && player.playWhenReady && online) {
            if (bufferingSince == 0L) bufferingSince = now
        } else bufferingSince = 0L
        // Only a stall that lasts shows: a moment's rebuffer never flashes the spinner. Around a
        // quality upgrade it has to last longer, as the switch rebuffers the silent player and
        // this side hears of the player's state a moment late, so the spinner came and went.
        val switching = PlaybackRequests.switchingStream || now - PlaybackRequests.switchEndedAt < SWITCH_SETTLE_MS
        val buffering = stalled && bufferingSince != 0L && now - bufferingSince >= if (switching) SWITCH_STALL_MS else STALL_MS
        val waiting = player.playWhenReady && (buffering || player.playerError != null)
        _isBuffering.value = waiting && buffering && online
        _loadingMessage.value = when {
            waiting && !online -> "Offline · waiting for connection"
            bufferingSince != 0L && now - bufferingSince >= 20_000 -> "Taking longer than usual · tap Pause to stop"
            _isBuffering.value -> "Buffering"
            player.playerError != null -> "Playback stopped · tap Play to retry"
            else -> null
        }
    }

    /** Whether playback is meant to be running, buffering or not. */
    private val _playWhenReady = MutableStateFlow(false)
    val playWhenReady = _playWhenReady.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()

    /** Where the queue came from, for the player's "Playing from" line. */
    private val _source = MutableStateFlow<String?>(null)
    val source = _source.asStateFlow()

    /** The selected audio stream, for stats for nerds. */
    private val _audioFormat = MutableStateFlow<AudioFormatInfo?>(null)
    val audioFormat = _audioFormat.asStateFlow()

    /** Fires each time the position is moved by hand, here or from the notification. */
    private val _seeks = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val seeks = _seeks.asSharedFlow()

    /**
     * Every jump of the position the lyrics have to take at once: the seeks
     * above, and the gaps Skip silence cuts out. Without the second, a skipped
     * silence reads as the song speeding up, and the words run ahead after it.
     */
    private val _jumps = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val jumps = _jumps.asSharedFlow()

    private val listener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            _videoSize.value = videoSize
        }

        override fun onRenderedFirstFrame() {
            _firstFrames.value++
        }

        override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
            _audioFormat.value = null
        }

        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED && beforeShuffle != null) controller?.let(::shuffleArrivals)
        }

        override fun onEvents(player: Player, events: Player.Events) {
            refresh(player)
            if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) || events.contains(Player.EVENT_TRACKS_CHANGED)) onTracksChanged(player.currentTracks)
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            steadier.reset()
            if (reason == Player.DISCONTINUITY_REASON_SEEK) _seeks.tryEmit(Unit)
            if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SILENCE_SKIP) _jumps.tryEmit(Unit)
        }

        override fun onPlayerError(error: PlaybackException) {
            val mime = controller?.currentTracks?.groups?.firstOrNull { it.type == C.TRACK_TYPE_AUDIO }?.getTrackFormat(0)?.sampleMimeType
            val dolby = mime != null && mime in DOLBY_MIMES
            _error.value = if (NetworkFailure.of(error)) com.opentune.i18n.Tr.t(NetworkFailure.MESSAGE) else when (error.errorCode) {
                // A Dolby stream (Atmos, Digital Plus) on a phone with no Dolby decoder, and no receiver to pass it to.
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
                    -> if (dolby) dolbyUnplayable(mime)
                else error.cause?.message ?: error.message
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ->
                    "This audio copy could not be read. Saved downloads will be repaired when connected."
                else -> error.cause?.message ?: error.message
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            val format = tracks.groups
                .firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
                ?.let { group -> (0 until group.length).firstOrNull { group.isTrackSelected(it) }?.let(group::getTrackFormat) }
            _audioFormat.value = format?.let {
                val flac = LosslessAudioPolicy.streamInfo(it)
                AudioFormatInfo(
                    codec = (it.codecs ?: it.sampleMimeType?.substringAfter('/'))?.uppercase(),
                    mime = it.sampleMimeType,
                    bitrateKbps = it.bitrate.takeIf { b -> b > 0 }?.div(1000),
                    sampleRateHz = flac?.rate ?: it.sampleRate.takeIf { r -> r > 0 },
                    channels = flac?.channels ?: it.channelCount.takeIf { c -> c > 0 },
                    bitDepth = flac?.bits ?: when (it.pcmEncoding) {
                        C.ENCODING_PCM_8BIT -> 8
                        C.ENCODING_PCM_16BIT -> 16
                        C.ENCODING_PCM_24BIT -> 24
                        C.ENCODING_PCM_32BIT -> 32
                        C.ENCODING_PCM_FLOAT -> null
                        else -> null
                    },
                )
            }
        }
    }

    suspend fun connect() {
        val sessionToken = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        // A session that turns the app away (or can't be started) is logged, not a crash.
        val newController = try {
            MediaController.Builder(context, sessionToken).buildAsync().await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            com.opentune.data.DebugLog.w("PlayerConnection", "Couldn't connect to the player", e)
            return
        }
        newController.addListener(listener)
        controller = newController
        SingleSongPlayback.attach(this)
        when (val out = videoView) {
            is TextureView -> newController.setVideoTextureView(out)
            is Surface -> newController.setVideoSurface(out)
        }
        hearVolumeKeys(true)
        refresh(newController)
        listener.onTracksChanged(newController.currentTracks)
        _connected.value = true
        connectionWatch?.cancel()
        connectionWatch = scope.launch {
            // A mix starting or ending changes the song shown.
            launch { MixState.showing.collect { if (controller === newController) refresh(newController) } }
            // Shuffle turned on or off from the car, with no song to move.
            launch { CarQueue.changes.collect { if (controller === newController) publishShuffle(newController) } }
            // The steadier only sees a slip back if it reads the position often enough to catch
            // the step. The screens read it only while open, and Connect only now and then, so
            // a slip between two reads went by unseen and the other devices fell behind.
            if (PlaybackHooks.steadyPosition) launch {
                while (controller === newController) {
                    if (!_isSounding.value) { _isSounding.first { it }; continue }
                    currentPositionMs()
                    kotlinx.coroutines.delay(STEADY_TICK_MS)
                }
            }
            while (controller === newController) {
                // Only while the app is on screen: this drives the buffering spinner, and with
                // the screen off it kept the phone working four times a second all listen long.
                if (!AppOnScreen.shown.value) { AppOnScreen.shown.first { it }; continue }
                refreshLoading(newController)
                kotlinx.coroutines.delay(LOADING_TICK_MS)
            }
        }
    }

    /**
     * Closes the player service and starts it again, for a setting read only when the player is
     * built. The queue and the place in it come back as they do after the app was closed (see
     * [QueueStore]), and a song that was sounding goes on.
     */
    suspend fun reopen() {
        val old = controller ?: return
        val sounding = old.isPlaying
        old.removeListener(listener)
        controller = null
        _connected.value = false
        old.release()
        context.stopService(android.content.Intent(context, PlaybackService::class.java))
        connect()
        if (sounding) play()
    }

    fun disconnect() {
        SingleSongPlayback.detach(this)
        hearVolumeKeys(false)
        scope.coroutineContext.cancelChildren()
        controller?.removeListener(listener)
        controller?.release()
        controller = null
        _connected.value = false
    }

    private val queueView = QueueView()

    private fun refresh(player: Player) {
        _queue.value = queueView.songs(player)
        // A mix under way shows the song coming in, from the moment it starts, at its place in the
        // queue as it is now: the place it had when the mix began may hold another song since.
        val mixingAt = mixingIndex(player)
        val mixing = MixState.showing.value?.takeIf { mixingAt != null }
        _currentIndex.value = mixingAt ?: player.currentMediaItemIndex
        _currentSong.value = (mixing?.item ?: player.currentMediaItem)?.toSong()
        // The queue's entries carry where they were queued from, so a connection
        // made after the app was reopened learns it again. An entry carrying none
        // (queued by hand, an autoplay continuation) leaves it as it was.
        (mixing?.item ?: player.currentMediaItem)?.queueSource?.let { _source.value = it }
        _upNext.value = queueView.upNext(player).let { up -> if (mixingAt != null) up.dropWhile { it != mixingAt }.drop(1) else up }
        _hasNext.value = player.hasNextMediaItem()
        _hasPrevious.value = player.hasPreviousMediaItem()
        _shuffleEnabled.value = player.shuffleModeEnabled
        publishShuffle(player)
        _repeatMode.value = player.repeatMode
        readVolume(player)
        // The same song swapped onto another stream (a quality switch, a recovery) has no
        // length until the new one loads; it keeps the one it had, so the seek bar and
        // times don't empty to "--:--" while it plays on.
        val id = mixing?.item?.mediaId ?: player.currentMediaItem?.mediaId
        val duration = (if (mixing != null) mixing.durationMs().takeIf { it > 0 } else player.duration.takeIf { it > 0 })
            ?: _durationOf.value.takeIf { id != null && it.first == id }?.second
            ?: 0L
        _durationMs.value = duration
        _durationOf.value = id to duration
        // Video mode follows the item's own address, so a swap the service makes
        // (an upgrade, a recovery) settles the toggle on what is actually playing.
        // A merged video source publishes its first side's item, whose address
        // is the picture-only one, so both video addresses count.
        _videoMode.value = (mixing?.item ?: player.currentMediaItem)?.localConfiguration?.uri
            ?.let { isVideoUri(it) || isVideoOnlyUri(it) } == true
        _videoAvailable.value = AppSettings.playback.value.videoModeEnabled && id?.let { StreamResolver.hasVideo(it) } == true
        // A video known from an earlier run shows its switch without a held URL. Resolve it now
        // at the light start size the first tap asks for, unless this is a metered or saving link.
        if (id != null && _videoAvailable.value && !StreamResolver.hasHeldVideo(id) &&
            !AppSettings.onMeteredNetwork() && !com.opentune.data.DataPolicy.saving()) {
            val key = "$id:${VideoQuality.START}"
            if (videoPrefetchKey != key) {
                videoPrefetchKey = key
                scope.launch {
                    AppOnScreen.awaitShown()
                    if (_currentSong.value?.videoId == id && AppSettings.playback.value.videoModeEnabled &&
                        !AppSettings.onMeteredNetwork() && !com.opentune.data.DataPolicy.saving()) {
                        StreamResolver.prefetchVideo(id)
                    }
                }
            }
        }
        // A song served without its response ever being parsed (from the cache,
        // a download) has no answer yet: ask, and light the toggle if it has one.
        if (id != null && !_videoAvailable.value && videoCheckId != id && AppSettings.playback.value.videoModeEnabled) {
            videoCheckId = id
            videoCheck?.cancel()
            videoCheck = scope.launch {
                // Only the player on screen has the switch.
                AppOnScreen.awaitShown()
                // A song restored paused after a relaunch can be asked about
                // before the probe's engine has warmed up: that ask comes
                // back unanswered, which is not a no. Keep asking, a few
                // seconds apart, while the song stays current and the answer
                // stays unknown, so the switch still arrives on its own.
                var tries = 0
                while (_currentSong.value?.videoId == id && !StreamResolver.videoKnown(id) && tries < 6) {
                    if (StreamResolver.videoAvailable(id)) {
                        if (_currentSong.value?.videoId == id && AppSettings.playback.value.videoModeEnabled) _videoAvailable.value = true
                        break
                    }
                    tries++
                    if (!StreamResolver.videoKnown(id)) {
                        // Further apart each time: a song without a video often never gets an answer.
                        kotlinx.coroutines.delay(5_000L shl (tries - 1))
                        AppOnScreen.awaitShown()
                    }
                }
                if (videoCheckId == id) videoCheckId = null
            }
        }
        _videoSize.value = player.videoSize
        // Buffering on the way, with playback meant to go on (a quality switch
        // loading its stream, a stall), still counts as playing: the button
        // flipped to play and back for that moment at every upgrade.
        _isPlaying.value = player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)
        _isSounding.value = player.isPlaying
        // A quality switch rebuffers the main player while the song plays on (another player
        // sounding it, or a moment's silence between streams): no spinner on the button for that.
        refreshLoading(player)
        _playWhenReady.value = player.playWhenReady
        // A track that started, or a recovery the service made on its own,
        // makes the last error stale.
        if (player.isPlaying) _error.value = null
    }

    /**
     * Plays [song] as its music video from the start (a video card): the service puts it onto its
     * picture as it begins. As a plain [play] when music videos are turned off in Settings.
     * False when nothing could play (the player isn't connected yet).
     */
    fun playVideo(song: Song, source: String? = null): Boolean {
        if (controller == null) return false
        play(song, source, asVideo = AppSettings.playback.value.videoModeEnabled)
        return true
    }

    /**
     * Starts [song] on its own, replacing the queue but for the songs queued
     * by hand, which come next. The service fills in radio after them.
     */
    fun play(song: Song, source: String? = null, asVideo: Boolean = false) {
        val controller = controller ?: return
        if (hidden(song)) return
        controller.startSingleSong(song, source, asVideo)
    }

    /** Whether [song] isn't to be played, as explicit songs are hidden; says so. A guest plays what the room does. */
    private fun hidden(song: Song): Boolean {
        val hide = hidesExplicit() && song.isExplicit == true
        if (hide) SmartShuffle.notice("Explicit songs are hidden")
        return hide
    }

    private fun hidesExplicit() = com.opentune.data.ContentFilter.hideExplicit && com.opentune.data.together.Together.room.value?.following != true

    internal fun resetForSingleSong(source: String?) {
        _error.value = null
        _source.value = source
        endSmartShuffle()
        beforeSmart = null
        shuffleKnown.clear()
        _shuffleEnabled.value = false
        _shuffleMode.value = ShuffleMode.OFF
        _smartShuffleAvailable.value = false
        // Cancel any remaining chunks of the previous queue.
        queueStamp++
    }

    /** Whether the music plays on a speaker of its own (Music Assistant, Cast) rather than from this phone. */
    private fun onSpeaker(player: Player) = player.deviceInfo.playbackType == androidx.media3.common.DeviceInfo.PLAYBACK_TYPE_REMOTE

    private fun tiers(controller: MediaController) = (0 until controller.mediaItemCount).map { controller.getMediaItemAt(it).queueTier }

    /**
     * Replaces the queue with [songs], starting at [startIndex]. With
     * [shuffle], the list is shuffled up front and playback starts from its
     * first track; shuffle shows as on, and turning it off puts the songs to
     * come back in the list's order. With shuffle already on, a song picked
     * from the list plays first and the rest come shuffled after it.
     *
     * [fromList] says the songs are a playlist, album or other list the user
     * opened, which smart shuffle can be turned on for; false for a radio
     * that only arrives as a list. [smart] shuffles with similar songs
     * mixed in, slotted into the queue as soon as they are found.
     */
    fun playAll(
        songs: List<Song>,
        startIndex: Int = 0,
        shuffle: Boolean = false,
        source: String? = null,
        startPositionMs: Long = 0L,
        fromList: Boolean = true,
        smart: Boolean = false,
        /**
         * Whether the songs queued by hand here come next, as they do for anything started
         * here. Not for a queue that is another's whole session (a device handing its music
         * over, a room): its own Up Next is already in [songs].
         */
        keepQueued: Boolean = true,
    ) {
        PlaybackRequests.startAsVideo(null)
        val controller = controller ?: return
        if (songs.isEmpty()) return
        // Left out before the queue goes up in parts, which counts on every song staying in it.
        if (hidesExplicit() && songs.any { it.isExplicit == true }) {
            val asked = songs[startIndex.coerceIn(songs.indices)]
            val (left, at) = withoutExplicit(songs, startIndex)
            if (left.isEmpty()) { hidden(asked); return }
            return playAll(left, at, shuffle, source, if (asked.isExplicit == true) 0L else startPositionMs, fromList, smart, keepQueued)
        }
        // A song picked in a list while shuffle is on plays first, and the rest of the list
        // comes shuffled after it, so shuffle stays on rather than going off with each tap.
        val keepShuffle = !shuffle && !smart && fromList && songs.size > 1 && _shuffleMode.value == ShuffleMode.ON &&
            // A book's chapters only make sense in their order.
            !com.opentune.data.audiobooks.Audiobooks.isChapter(songs[startIndex.coerceIn(songs.indices)].videoId)
        _error.value = null
        _source.value = source
        endSmartShuffle()
        val origin = if (fromList) SmartShuffle.startList(songs) else { SmartShuffle.clear(); null }
        val mixing = smart && origin != null && origin.canMix
        val shuffled = shuffle || smart || keepShuffle
        val picked = startIndex.coerceIn(songs.indices)
        val seed = Random.nextLong()
        // Smart shuffle starts on the list alone, in the order the mix will
        // have, so the first song plays at once; the picks are slotted in later.
        val list = songs.map { it.copy(queueTier = QueueTier.CONTEXT, queueSource = source) }
        val ordered = when {
            keepShuffle -> listOf(list[picked]) + QueueEngine.shuffle(list.filterIndexed { i, _ -> i != picked }, Random(seed), listenerProfile()) { it }
            // Artists spread out and songs heard in the last few hours further back. Only smart
            // shuffle also leans towards the songs played most (see QueueEngine.shuffle).
            shuffled -> QueueEngine.shuffle(list, Random(seed), listenerProfile(), smart = mixing) { it }
            else -> list
        }.let { o ->
            // Songs queued by hand come right after the first song. Smart shuffle
            // slots its picks by position, so it starts on the list alone.
            val kept = if (mixing || !keepQueued) emptyList() else controller.handQueued()
            if (kept.isEmpty()) o else {
                val at = (if (shuffled) 0 else startIndex.coerceIn(o.indices)) + 1
                o.take(at) + kept + o.drop(at)
            }
        }
        controller.shuffleModeEnabled = false
        val startAt = if (shuffled) 0 else startIndex.coerceIn(songs.indices)
        // Each song keeps its place in the list, so an album played in its order is told apart
        // from one shuffled (see albumRunsOn).
        val places = if (fromList) songs.withIndex().associate { it.value.videoId to it.index } else emptyMap()
        val landing = setQueue(controller, ordered, startAt, startPositionMs.coerceAtLeast(0L), places)
        if (shuffled && !mixing) rememberListOrder(list, ordered.first())
        controller.prepare()
        controller.play()
        if (mixing) startSmartShuffle(origin, songs, seed, landing)
    }

    /**
     * Shuffle stays on for a list that starts shuffled: turning it off puts the list's songs
     * still to come back in the list's order, as for shuffle turned on from the player.
     */
    private fun rememberListOrder(list: List<Song>, first: Song) {
        val rest = list.toMutableList().apply { remove(first) }
        beforeShuffle = rest.map { MediaItem.Builder().setMediaId(it.videoId).build() }
        this.shuffled = { it.queueTier == QueueTier.CONTEXT }
        shuffleKnown.clear()
        list.mapTo(shuffleKnown) { it.videoId }
    }

    /** Stamps each queue hand-over; a newer playAll supersedes one still landing. */
    private var queueStamp = 0

    /**
     * Hands [ordered] to the player in chunks: the head — with the start
     * song in it — goes up at once, so playback begins without waiting for
     * a long list to cross to the playback service, and the rest follows
     * behind it, then in front of it (see [QueueLanding]). However long the
     * list, and wherever in it, the first song starts the same.
     */
    private fun setQueue(controller: MediaController, ordered: List<Song>, startIndex: Int, startPositionMs: Long, places: Map<String, Int> = emptyMap()): Job? {
        fun item(song: Song) = song.toMediaItem().let { m -> places[song.videoId]?.let(m::atListPosition) ?: m }
        val stamp = ++queueStamp
        // A new queue: a shuffle turned on for the last one has nothing to put back.
        beforeShuffle = null
        beforeSmart = null
        val start = startIndex.coerceIn(ordered.indices)
        val landing = QueueLanding.of(ordered.size, start, QUEUE_CHUNK, frontWaits = !onSpeaker(controller))
        controller.setMediaItems(ordered.slice(landing.head).map(::item), start - landing.head.first, startPositionMs)
        if (landing.rest.isEmpty()) return null
        return scope.launch {
            var landed = landing.head.count()
            for ((part, at) in landing.rest) {
                if (stamp != queueStamp) return@launch
                // The queue was cleared or replaced meanwhile (a dismiss, a
                // radio): stop landing instead of refilling it.
                if (controller.mediaItemCount < landed) return@launch
                // Moved to a speaker meanwhile: what goes in front of the song playing would come next there.
                if (at == 0 && onSpeaker(controller)) return@launch
                // Built off the main thread: a downloaded song's item looks at its file.
                val items = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { ordered.slice(part).map(::item) }
                if (stamp != queueStamp || controller.mediaItemCount < landed || at == 0 && onSpeaker(controller)) return@launch
                controller.addMediaItems(at, items)
                landed += items.size
                kotlinx.coroutines.delay(QUEUE_CHUNK_MS)
            }
        }
    }

    /** Switches the playing song between its audio stream and its music video, in place. */
    fun setVideoMode(on: Boolean) {
        if (_videoMode.value == on) return
        // The setting is the feature's master switch: while it is off, no
        // song is swapped onto its video.
        if (on && !AppSettings.playback.value.videoModeEnabled) return
        val controller = controller ?: return
        val item = controller.currentMediaItem ?: return
        // The service makes the swap on its own player: its rendition swaps
        // (the quality switch's) are the ones that hold, where a controller's
        // replace of the playing item settles back onto the queued item.
        PlaybackRequests.setVideoMode(item.mediaId, on)
        _videoMode.value = on
    }

    /** Gives the player a view to draw the playing song's video picture into. */
    fun setVideoTextureView(view: TextureView) {
        videoView = view
        controller?.setVideoTextureView(view)
    }

    /**
     * Takes [view] back from the player, if it is still the one drawn into. Media3 ignores a
     * clear with no view named, so the view leaving has to say which it is; and a newer view
     * already set is left alone.
     */
    fun clearVideoTextureView(view: TextureView) {
        if (videoView === view) videoView = null
        controller?.clearVideoTextureView(view)
    }

    /**
     * Gives the player a surface to draw the picture into. The player screen keeps one
     * surface for as long as it shows video, wherever the picture moves (the player, full
     * screen and back), so the decoder never has to be told of a new one.
     */
    fun setVideoSurface(surface: Surface) {
        videoView = surface
        controller?.setVideoSurface(surface)
    }

    /** Takes [surface] back from the player, if it is still the one drawn into. */
    fun clearVideoSurface(surface: Surface) {
        if (videoView === surface) videoView = null
        controller?.clearVideoSurface(surface)
    }

    /**
     * The view or surface the picture should be drawn into, kept so a controller
     * that connects (or reconnects) after it appeared is handed it too;
     * otherwise the picture stayed blank until the player was reopened.
     */
    private var videoView: Any? = null

    /** The sizes the playing song's video can be chosen at: Auto first, then what it's offered at and this phone decodes. */
    fun videoChoices(): List<Int> = _currentSong.value?.videoId?.let(StreamResolver::videoChoices) ?: listOf(VideoQuality.AUTO)

    /** Chooses the video size for the network in use, and moves the playing video onto it where it stands. */
    fun setVideoQuality(rung: Int) {
        VideoQuality.chooseNow(rung)
        val id = controller?.currentMediaItem?.mediaId ?: return
        PlaybackRequests.setVideoQuality(id)
    }

    fun toggleShuffle() {
        val controller = controller ?: return
        toggleShuffle(controller)
        publishShuffle(controller)
    }

    /** The car's and the notification's shuffle button, on the service's own [player]: no connection needed, and done when it returns. */
    internal fun toggleShuffle(player: Player) = when {
        CarQueue.smart(player) -> smartShuffleOff(player)
        beforeShuffle != null || player.shuffleModeEnabled -> unshuffleUpcoming(player)
        else -> {
            // Still on for its list while a song from outside it plays: one shuffle or the other.
            if (SmartShuffle.on.value) endSmartShuffle()
            shuffleUpcoming(player)
        }
    }

    /**
     * The list's songs after the current one, in the order they had before shuffle took them,
     * so turning it off puts them back. Null when shuffle isn't on this way. Shared by every
     * connection to the one player (the app's, and the service's own for Connect).
     */
    private var beforeShuffle: List<MediaItem>?
        get() = ShuffleMemory.before
        set(value) { ShuffleMemory.before = value }

    /** Which songs that shuffle moved (see [QueueShuffle.movable]), to put the same ones back. */
    private var shuffled: (MediaItem) -> Boolean
        get() = ShuffleMemory.shuffled
        set(value) { ShuffleMemory.shuffled = value }

    /**
     * The songs [beforeShuffle] holds and turning shuffle off puts back: those shuffle moved,
     * and AutoPlay's, which it mixes in as they arrive (see [shuffleArrivals]).
     */
    private fun restorable(item: MediaItem) = shuffled(item) || item.queueTier == QueueTier.AUTOPLAY

    /** The queue's songs while shuffle is on, so the ones AutoPlay adds after can be told apart. */
    private val shuffleKnown get() = ShuffleMemory.known

    /**
     * Shuffle, as a new order for the songs still to come rather than the player's shuffle
     * mode: the song playing is never touched, and the queue's order is the play order, so
     * rows can still be dragged. Songs queued by hand stay first and AutoPlay's stay last;
     * only the list's own songs (the album, the playlist) are mixed.
     */
    private fun shuffleUpcoming(controller: Player) {
        controller.shuffleModeEnabled = false
        beforeSmart = null
        // After the song shown as playing: in a mix, the one coming in stays where it is (see [shownIndex]).
        val from = shownIndex(controller) + 1
        val items = (from until controller.mediaItemCount).map(controller::getMediaItemAt)
        shuffled = QueueShuffle.movable(items) { it.queueTier }
        val profile = listenerProfile()
        val (mixed, _) = QueueShuffle.mix(items, shuffled, order = { songs -> QueueEngine.shuffle(songs, Random, profile) { it.toSong() } })
        beforeShuffle = items.filter(::restorable)
        shuffleKnown.clear()
        (0 until controller.mediaItemCount).mapTo(shuffleKnown) { controller.getMediaItemAt(it).mediaId }
        if (mixed != items) replaceAfter(controller, from, mixed)
    }

    /**
     * Songs AutoPlay adds while shuffle is on are shuffled in too, rather than all played
     * last in the order they came: each goes to a random place among AutoPlay's songs still
     * to come (or, with no list left to shuffle, among all the songs shuffle mixed), never
     * ahead of the next song or of songs queued by hand. Turning shuffle off puts them back
     * in the order they came.
     */
    private fun shuffleArrivals(controller: MediaController) {
        val before = beforeShuffle ?: return
        val count = controller.mediaItemCount
        val queue = (0 until count).map(controller::getMediaItemAt)
        val arrived = QueueShuffle.arrivals(queue, shuffleKnown, { it.queueTier == QueueTier.AUTOPLAY }) { it.mediaId }
        if (arrived == 0) return
        val added = queue.takeLast(arrived)
        added.mapTo(shuffleKnown) { it.mediaId }
        beforeShuffle = before + added
        val from = shownIndex(controller) + 1
        // Only those still to come move: one already playing (the queue had run out) stays put.
        val movable = minOf(arrived, count - from)
        if (movable < 1) return
        val upcoming = queue.subList(from, count)
        val mixesWithAll = shuffled(added.first())
        val placed = QueueShuffle.placeAdded(upcoming, movable,
            staysAhead = { if (mixesWithAll) !shuffled(it) else it.queueTier != QueueTier.AUTOPLAY })
        val firstMoved = placed.indices.firstOrNull { placed[it] !== upcoming[it] } ?: return
        controller.removeMediaItems(from + firstMoved, count)
        addAll(controller, controller.mediaItemCount, placed.drop(firstMoved))
    }

    /** Puts the list's songs still to come back in their order; songs added since keep their places. */
    private fun unshuffleUpcoming(controller: Player) {
        controller.shuffleModeEnabled = false
        val before = beforeShuffle ?: return
        beforeShuffle = null
        shuffleKnown.clear()
        val from = shownIndex(controller) + 1
        val items = (from until controller.mediaItemCount).map(controller::getMediaItemAt)
        val restored = QueueShuffle.restore(items, ::restorable, before) { it.mediaId }
        if (restored != items) replaceAfter(controller, from, restored)
    }

    /**
     * Hands the player [items] as everything after the current song.
     * The song playing stays where it is and keeps playing.
     */
    private fun replaceAfter(controller: Player, from: Int, items: List<MediaItem>) {
        controller.removeMediaItems(from, controller.mediaItemCount)
        addAll(controller, controller.mediaItemCount, items)
    }

    /**
     * The player's shuffle button: off, then shuffle, then — for a queue
     * from a list — smart shuffle, then off again. Returns the new mode.
     */
    fun cycleShuffle(): ShuffleMode {
        val controller = controller ?: return _shuffleMode.value
        val from = _shuffleMode.value
        when (from.next(_smartShuffleAvailable.value)) {
            ShuffleMode.ON -> shuffleUpcoming(controller)
            // Smart shuffle makes its own order from the songs to come, whatever order they're in.
            // The order from before shuffle is kept through it, for off to put back.
            ShuffleMode.SMART -> { keepOrderForSmart(controller); smartShuffleOn(controller) }
            ShuffleMode.OFF -> if (from == ShuffleMode.SMART) smartShuffleOff(controller) else unshuffleUpcoming(controller)
        }
        publishShuffle(controller)
        return _shuffleMode.value
    }

    private fun publishShuffle(player: Player) {
        val origin = SmartShuffle.origin.value
        val current = player.currentMediaItem
        val fromList = CarQueue.fromList(origin, current)
        // With the setting off the button only offers smart shuffle to turn
        // off one already running.
        _smartShuffleAvailable.value = fromList && AppSettings.playback.value.smartShuffle
        _shuffleMode.value = when {
            CarQueue.smart(player) -> ShuffleMode.SMART
            player.shuffleModeEnabled || beforeShuffle != null -> ShuffleMode.ON
            else -> ShuffleMode.OFF
        }
    }

    /**
     * Smart shuffle for the queue that's playing: the songs not played yet
     * are shuffled into a fixed order after the current one, and the picks
     * are slotted in when they arrive. Shuffle mode itself goes off, as
     * the order is now the queue's own.
     */
    private fun smartShuffleOn(controller: MediaController) {
        val origin = SmartShuffle.origin.value ?: return
        val upcoming = controller.upcomingPlayOrder().drop(1)
        val items = upcoming.map(controller::getMediaItemAt).filterNot { it.toSong().smartShuffle }
        val list = items.map { it.toSong() }
        val seed = Random.nextLong()
        // The queue's own items go back in the new order, rather than items
        // rebuilt from songs, so nothing the item carries is lost.
        val byId = items.groupByTo(HashMap()) { it.mediaId }.mapValues { ArrayDeque(it.value) }
        val mixed = QueueEngine.shuffle(list, Random(seed), listenerProfile(), smart = true) { it }.mapNotNull { byId[it.videoId]?.removeFirstOrNull() }
        if (controller.shuffleModeEnabled) {
            // The songs played so far stay behind the current one.
            val current = controller.currentMediaItemIndex
            val unplayed = upcoming.toHashSet()
            val played = (0 until controller.mediaItemCount).filter { it != current && it !in unplayed }.map(controller::getMediaItemAt)
            controller.shuffleModeEnabled = false
            controller.removeMediaItems(current + 1, controller.mediaItemCount)
            controller.removeMediaItems(0, current)
            if (played.isNotEmpty()) controller.addMediaItems(0, played)
        } else {
            replaceUpcoming(emptyList())
        }
        if (mixed.isNotEmpty()) controller.addMediaItems(mixed)
        startSmartShuffle(origin, list, seed)
    }

    /**
     * The songs to come in the order they had before shuffle, while smart shuffle that followed
     * it is on: smart shuffle mixes them all again, so the order shuffle kept is taken as the
     * whole queue to come with its shuffled songs put back. Null when there's none to put back.
     */
    private var beforeSmart: List<MediaItem>?
        get() = ShuffleMemory.beforeSmart
        set(value) { ShuffleMemory.beforeSmart = value }

    private fun keepOrderForSmart(controller: MediaController) {
        val before = beforeShuffle
        beforeShuffle = null
        shuffleKnown.clear()
        beforeSmart = before?.let { b ->
            val from = controller.currentMediaItemIndex + 1
            val items = (from until controller.mediaItemCount).map(controller::getMediaItemAt)
            QueueShuffle.restore(items, ::restorable, b) { it.mediaId }
        }
    }

    /**
     * Takes out the added songs not played yet; the list's own songs keep their order, or, where
     * shuffle was on before smart shuffle, go back to the order they had before that. What changes
     * goes to the player as one tail: a call per song froze the app on a long list.
     */
    private fun smartShuffleOff(controller: Player) {
        endSmartShuffle()
        val order = beforeSmart
        beforeSmart = null
        val from = shownIndex(controller) + 1
        val items = (from until controller.mediaItemCount).map(controller::getMediaItemAt)
        val added = SmartShuffle.toRemove(items.map { it.toSong() }, SmartShuffle.kept())
        controller.shuffleModeEnabled = false
        // A speaker keeps the songs it has: sent again, they'd be lost to a connection that drops in between.
        if (order == null && onSpeaker(controller)) return added.forEach { controller.removeMediaItem(from + it) }
        val gone = added.toSet()
        val left = items.filterIndexed { i, _ -> i !in gone }
        val restored = if (order == null) left else QueueShuffle.putBack(left, order, { it.toSong().smartShuffle }) { it.mediaId }
        val same = items.zip(restored).takeWhile { (now, then) -> now === then }.size
        if (same < items.size) replaceAfter(controller, from + same, restored.drop(same))
    }

    private fun endSmartShuffle() {
        smartJob?.cancel()
        smartJob = null
        SmartShuffle.setOn(false)
    }

    /** Finds the picks for [list] and slots them into the queue as it is then, each after the song it came from (see [SmartShuffle.place]). */
    private fun startSmartShuffle(origin: SmartShuffle.Origin, list: List<Song>, seed: Long, landed: Job? = null) {
        SmartShuffle.setOn(true)
        controller?.let(::publishShuffle)
        smartJob?.cancel()
        smartJob = scope.launch {
            val found = SmartShuffle.recommendationsFor(list, seed)
            landed?.join()
            val controller = controller ?: return@launch
            if (SmartShuffle.origin.value?.token != origin.token || !SmartShuffle.on.value) return@launch
            val from = controller.currentMediaItemIndex + 1
            val items = (from until controller.mediaItemCount).map(controller::getMediaItemAt)
            val upcoming = items.map { it.toSong() }
            val queued = (0 until controller.mediaItemCount).mapTo(HashSet()) { controller.getMediaItemAt(it).mediaId }
            // Each pick goes right after the list song it came from, as the queue is now
            // (the listener may have moved songs or skipped on while the picks were found).
            val placed = SmartShuffle.place(upcoming, found.filter { it.first.videoId !in queued }, LibraryStore.hidden.value)
            val first = placed.indices.firstOrNull { i -> i >= items.size || placed[i].videoId != items[i].mediaId }
            if (first == null) {
                SmartShuffle.notice("Couldn't find similar songs for this list")
                return@launch
            }
            // The songs before the first pick, the next one among them, stay as they are; the rest
            // go back as one tail in two calls rather than a call, and a queue rebuild, per pick.
            val byPlace = items.drop(first).iterator()
            val tail = placed.drop(first).map { song -> if (song.smartShuffle && song.videoId !in queued) song.toMediaItem() else byPlace.next() }
            controller.removeMediaItems(from + first, controller.mediaItemCount)
            controller.addMediaItems(from + first, tail)
        }
    }

    /** The listener's long view, for the shuffles (see [QueueEngine.shuffle]). */
    private fun listenerProfile() = com.opentune.data.reco.ListenerProfile.gathered() ?: com.opentune.data.reco.ListenerProfile.current(com.opentune.data.history.History.records.value, LibraryStore.liked.value)

    /** Takes out added songs, not played yet, that the user has just hidden. */
    fun dropHiddenSmartShuffleSongs() {
        val controller = controller ?: return
        val from = controller.currentMediaItemIndex + 1
        val upcoming = (from until controller.mediaItemCount).map { controller.getMediaItemAt(it).toSong() }
        SmartShuffle.toRemove(upcoming, emptySet(), LibraryStore.hidden.value).forEach { controller.removeMediaItem(from + it) }
    }

    /** Sets repeat straight to [mode] (a Player.REPEAT_MODE_ value). */
    fun setRepeatMode(mode: Int) {
        controller?.repeatMode = mode
    }

    /** Off, then repeat the whole queue, then repeat the current track. */
    fun cycleRepeatMode() {
        val controller = controller ?: return
        controller.repeatMode = nextRepeatMode(controller.repeatMode)
    }

    /** Queues [song] right after the current track; false when it's one that's hidden. */
    fun playNext(song: Song): Boolean = queueByHand(song, next = true)

    /** Queues [song] after the other songs queued by hand, ahead of the rest of the list and autoplay. */
    fun addToQueue(song: Song) { queueByHand(song, next = false) }

    /** [playNext] for a whole list, which plays next in its own order. */
    fun playNext(songs: List<Song>) = queueByHand(songs, next = true)

    /** [addToQueue] for a whole list. */
    fun addToQueue(songs: List<Song>) = queueByHand(songs, next = false)

    /**
     * A list goes in at once. One song at a time, each of hundreds copied the whole
     * queue on the main thread, and with Play next each changed which song comes next, so the
     * player started preparing every one of them: the app lagged for a minute.
     */
    private fun queueByHand(songs: List<Song>, next: Boolean) {
        if (controller == null) return
        val wanted = songs.filterNot(::hidden)
        if (wanted.size < 2) {
            wanted.firstOrNull()?.let { queueByHand(it, next) }
            return
        }
        scope.launch {
            // Built off the main thread: a downloaded song's item looks at its file.
            val items = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                wanted.map { it.copy(queueTier = QueueTier.USER).toMediaItem() }
            }
            val controller = controller ?: return@launch
            if (controller.mediaItemCount == 0) {
                playAll(wanted)
                return@launch
            }
            addAll(controller, QueueTimeline.userInsertIndex(tiers(controller), shownIndex(controller), next), items)
        }
    }

    /**
     * Puts [items] in the queue at [at] in one change: each costs a walk through the whole queue,
     * so in pieces a long list held the app up many times over. A speaker still gets them in
     * pieces, as each is sent to it.
     */
    private fun addAll(controller: Player, at: Int, items: List<MediaItem>) {
        if (items.isEmpty()) return
        if (!onSpeaker(controller)) return controller.addMediaItems(at, items)
        items.chunked(QUEUE_CHUNK).forEachIndexed { i, part -> controller.addMediaItems(at + i * QUEUE_CHUNK, part) }
    }

    private fun queueByHand(song: Song, next: Boolean): Boolean {
        val controller = controller ?: return true
        if (hidden(song)) return false
        if (controller.mediaItemCount == 0) { play(song); return true }
        // Mixing: the song coming in is the one playing, as the player shows it. Counted from the
        // one going out, Play next went in between the two, which called the mix off (the song
        // coming in faded back out) and a song played at once from a room or another device
        // played the song that had been coming in instead.
        val current = shownIndex(controller)
        val at = QueueTimeline.userInsertIndex(tiers(controller), current, next)
        controller.addMediaItem(at, song.copy(queueTier = QueueTier.USER).toMediaItem())
        return true
    }

    fun togglePlayPause() {
        val controller = controller ?: return
        if (controller.playWhenReady && (controller.playerError == null || !AppSettings.isOnline())) {
            controller.pause()
        } else {
            // After an error the player sits idle; play() alone won't restart it.
            if (controller.playbackState == Player.STATE_IDLE) controller.prepare()
            controller.play()
        }
    }

    fun play() {
        val controller = controller ?: return
        if (controller.playbackState == Player.STATE_IDLE) controller.prepare()
        controller.play()
    }

    fun pause() {
        controller?.pause()
    }

    fun setVolume(volume: Float) {
        val controller = controller ?: return
        val level = volume.coerceIn(0f, 1f)
        // The device's own volume, not the player's: that one belongs to the fades, which put it
        // back to full at the next song, so music turned down from another device got loud again.
        val device = audio
        if (device == null) controller.volume = level
        else try {
            device.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, (level * maxVolume(device)).roundToInt(), 0)
        } catch (e: SecurityException) {
            // Refused while Do Not Disturb is on, on some phones.
            com.opentune.data.DebugLog.w("PlayerConnection", "Couldn't set the volume", e)
        }
        readVolume(controller)
    }

    private fun maxVolume(audio: android.media.AudioManager): Int =
        audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)

    private fun readVolume(player: Player) {
        _volume.value = audio?.let { it.getStreamVolume(android.media.AudioManager.STREAM_MUSIC).toFloat() / maxVolume(it) }
            ?: player.volume
    }

    /** The volume keys and the system's slider, for [volume]. */
    private val volumeKeys = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: android.content.Intent) {
            controller?.let(::readVolume)
        }
    }
    private var hearsVolumeKeys = false

    private fun hearVolumeKeys(on: Boolean) {
        if (audio == null || on == hearsVolumeKeys) return
        hearsVolumeKeys = on
        runCatching {
            if (on) androidx.core.content.ContextCompat.registerReceiver(
                context, volumeKeys, android.content.IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            ) else context.unregisterReceiver(volumeKeys)
        }
    }

    /** Stops playback and clears the queue entirely: nothing is left playing. */
    fun dismiss() {
        QueueStore.clear()
        beforeShuffle = null
        beforeSmart = null
        val controller = controller ?: return
        controller.stop()
        controller.clearMediaItems()
    }

    /** Swaps everything after the current track for [songs], leaving the current one playing. */
    fun replaceUpcoming(songs: List<Song>) {
        val controller = controller ?: return
        val from = controller.currentMediaItemIndex + 1
        if (from < controller.mediaItemCount) controller.removeMediaItems(from, controller.mediaItemCount)
        if (songs.isNotEmpty()) controller.addMediaItems(songs.map { it.toMediaItem() })
    }

    /** What [clearUpcoming] took out, for [restoreUpcoming] to put back. */
    class ClearedUpNext internal constructor(internal val cleared: UpNextClear.Cleared)

    /**
     * Clear Up next: takes out the songs still to come after the one playing (in play order, so
     * shuffle's order while it's on) and leaves the songs already played, so Previous still
     * goes back through them. Shuffle stays as it was. Null when nothing was to come.
     */
    fun clearUpcoming(): ClearedUpNext? {
        val controller = controller ?: return null
        val cleared = UpNextClear.clear(controller, shownIndex(controller)) ?: return null
        if (cleared.flattened) carryShuffle(controller, cleared)
        return ClearedUpNext(cleared)
    }

    /**
     * Undo for [clearUpcoming]: the same songs back after the one playing, in the order they
     * were to play. Songs queued since stay: those queued by hand ahead of them, the rest after.
     */
    fun restoreUpcoming(undo: ClearedUpNext) {
        val controller = controller ?: return
        if (UpNextClear.restore(controller, undo.cleared, shownIndex(controller))) carryShuffle(controller, undo.cleared)
    }

    /** The song shown as playing: during a mix, the one coming in. */
    private fun shownIndex(controller: Player): Int = mixingIndex(controller) ?: controller.currentMediaItemIndex

    /**
     * Where the song a mix under way is bringing in is in [player]'s queue now; null with no mix,
     * or once that song has left the queue. Found by the song, not only by the place it had when
     * the mix began: a played song taken out above it, or the queue reordered (Automix follows its
     * song when it moves), left that place holding another song, which was then shown as playing,
     * with an Up next that wasn't this song's.
     */
    private fun mixingIndex(player: Player): Int? = MixState.showing.value?.let { s ->
        MixState.placeOf(s.item.mediaId, s.index, player.currentMediaItemIndex, player.mediaItemCount) { player.getMediaItemAt(it).mediaId }
    }

    /**
     * The player's own shuffle, handed over to this app's (see [shuffleUpcoming]) once the queue
     * is laid out as it plays: the button stays on, and turning it off puts the cleared songs,
     * once back, in the order the queue had them.
     */
    private fun carryShuffle(controller: MediaController, cleared: UpNextClear.Cleared) {
        beforeSmart = null
        shuffled = QueueShuffle.movable(cleared.queueOrder) { it.queueTier }
        beforeShuffle = cleared.queueOrder.filter(::restorable)
        shuffleKnown.clear()
        (0 until controller.mediaItemCount).mapTo(shuffleKnown) { controller.getMediaItemAt(it).mediaId }
        cleared.items.mapTo(shuffleKnown) { it.mediaId }
        publishShuffle(controller)
    }

    /** Jumps to queue entry [index] at [positionMs]. */
    fun seekToItem(index: Int, positionMs: Long) {
        val controller = controller ?: return
        if (index !in 0 until controller.mediaItemCount) return
        controller.seekTo(index, positionMs.coerceAtLeast(0L))
    }

    fun skipNext() {
        val controller = controller ?: return
        // Mixing: the song shown is the one coming in, so next is the one after it.
        mixingIndex(controller)?.let { controller.seekTo(it, 0); controller.seekToNext(); return }
        controller.seekToNext()
    }

    /** Restarts the current track, or goes back one if it has only just begun. */
    fun skipPrevious() {
        val controller = controller ?: return
        mixingIndex(controller)?.let { controller.seekTo(it, 0); return }
        // A station has no start to go back to: previous is the station before it.
        val station = controller.currentMediaItem?.mediaId?.let(com.opentune.data.radio.Radio::isRadio) == true
        if (station && controller.hasPreviousMediaItem()) controller.seekToPreviousMediaItem() else controller.seekToPrevious()
    }

    /**
     * Plays queue row [index]. Further down the queue, the songs queued by
     * hand are kept coming next, as [QueueTimeline.jump] says; with shuffle on
     * the rows aren't in play order, so it's a plain jump.
     */
    fun playQueueItem(index: Int) {
        val controller = controller ?: return
        val jump = if (controller.shuffleModeEnabled) null else QueueTimeline.jump(tiers(controller), controller.currentMediaItemIndex, index)
        if (jump == null) {
            controller.seekToDefaultPosition(index)
            controller.play()
            return
        }
        val (removals, moves) = QueueTimeline.edits(controller.mediaItemCount, jump.order)
        if (onSpeaker(controller)) {
            // Each its own call: a speaker is asked for them all at once then, and one after another as a run.
            removals.forEach { run -> run.reversed().forEach(controller::removeMediaItem) }
            moves.forEach { m -> repeat(m.count) { controller.moveMediaItem(m.from + it, m.to + it) } }
        } else {
            removals.forEach { controller.removeMediaItems(it.first, it.last + 1) }
            moves.forEach { controller.moveMediaItems(it.from, it.from + it.count, it.to) }
        }
        if (jump.promote) {
            controller.replaceMediaItem(jump.target, controller.getMediaItemAt(jump.target).toSong().copy(queueTier = QueueTier.CONTEXT).toMediaItem())
        }
        controller.seekToDefaultPosition(jump.target)
        controller.play()
    }

    fun removeQueueItem(index: Int) {
        val controller = controller ?: return
        if (index != controller.currentMediaItemIndex) controller.removeMediaItem(index)
    }

    /** Moves a queue entry, for drag-to-reorder in the queue. */
    fun moveQueueItem(from: Int, to: Int) {
        val controller = controller ?: return
        if (from == to || from !in 0 until controller.mediaItemCount || to !in 0 until controller.mediaItemCount) return
        controller.moveMediaItem(from, to)
    }

    fun seekTo(positionMs: Long) {
        val controller = controller ?: return
        steadier.reset()
        // Mixing: a seek is in the song shown, the one coming in.
        mixingIndex(controller)?.let { controller.seekTo(it, positionMs.coerceAtLeast(0L)); return }
        controller.seekTo(positionMs)
    }

    fun currentPositionMs(): Long {
        val raw = MixState.showing.value?.positionMs?.invoke() ?: controller?.currentPosition ?: 0L
        return if (PlaybackHooks.steadyPosition) steadier.steady(_currentSong.value?.videoId, raw) else raw
    }

    /** See [PositionSteadier]; on where the app asks for it ([PlaybackHooks.steadyPosition]). */
    private val steadier = PositionSteadier()

    /**
     * Plays at [rate] times the Remix speed, pitch unchanged. Listening
     * together nudges this a few percent either way to close a small gap
     * with the host without the jump of a seek; 1 puts it back.
     */
    fun setSyncRate(rate: Float) {
        val c = controller ?: return
        val sound = com.opentune.data.settings.AppSettings.sound.value
        val speed = sound.speed * rate
        if (kotlin.math.abs(c.playbackParameters.speed - speed) > 0.001f) c.playbackParameters = PlaybackParameters(speed, sound.pitch)
    }

    fun bufferedPositionMs(): Long = controller?.bufferedPosition ?: 0L

    private companion object {
        /** How long a stall lasts before the spinner shows. */
        const val STALL_MS = 600L
        /** The same during a quality switch and just after it. */
        const val SWITCH_STALL_MS = 2_500L
        const val SWITCH_SETTLE_MS = 3_000L
        const val LOADING_TICK_MS = 250L

        /** Under the shortest slip seen (about a second), so each one is caught. */
        const val STEADY_TICK_MS = 400L

        /** Songs per chunk when a queue is handed to the player; see setQueue. */
        const val QUEUE_CHUNK = 150
        const val QUEUE_CHUNK_MS = 50L
        val DOLBY_MIMES = setOf("audio/ac3", "audio/eac3", "audio/eac3-joc", "audio/ac4")
    }
}

data class AudioFormatInfo(
    val codec: String?, val bitrateKbps: Int?, val sampleRateHz: Int?, val channels: Int?, val bitDepth: Int? = null,
    /** The stream's own MIME type, e.g. "audio/eac3-joc" for Dolby Atmos in E-AC-3. */
    val mime: String? = null,
)

/**
 * The playing song's bitrate in kbps, best figure first: measured from the audio as it's
 * decoded ([measured], see MeasuredBitrate), exact for uncompressed PCM (rate × depth ×
 * channels), then what the stream or file says, then what the source said.
 */
fun bestKbps(info: AudioFormatInfo?, measured: Int?, sourceKbps: Int?): Int? {
    val pcm = info?.mime == "audio/raw" || info?.codec?.equals("RAW", ignoreCase = true) == true
    if (pcm) {
        val bits = info?.bitDepth; val rate = info?.sampleRateHz; val ch = info?.channels
        if (bits != null && rate != null && ch != null) return (bits.toLong() * rate * ch / 1000).toInt()
    }
    return measured?.takeIf { it > 0 } ?: info?.bitrateKbps?.takeIf { it > 0 } ?: sourceKbps?.takeIf { it > 0 }
}

/**
 * Why a Dolby stream didn't play. AC-3 and E-AC-3 have OpenTune's own decoder to fall back on
 * (third_party/ffmpeg-dolby); AC-4 has none, as FFmpeg can't decode it.
 */
fun dolbyUnplayable(mime: String?): String =
    if (mime == "audio/ac4") "This phone has no Dolby AC-4 decoder. AC-4 plays on phones with Dolby's own decoder, or through a Dolby-capable receiver or TV over HDMI or eARC."
    else "This Dolby audio couldn't be decoded. It also plays through a Dolby-capable receiver or TV over HDMI or eARC."

/**
 * What Dolby format [info] is, as the player names it, or null when it isn't Dolby:
 * Atmos for E-AC-3 with objects (JOC) and for AC-4, Dolby Digital Plus for plain
 * E-AC-3, Dolby Digital for AC-3.
 */
fun dolbyName(info: AudioFormatInfo?): String? {
    val mime = info?.mime?.lowercase().orEmpty()
    val codec = info?.codec?.lowercase().orEmpty()
    return when {
        mime == "audio/eac3-joc" || codec.startsWith("ec+3") || codec.contains("joc") -> "Dolby Atmos"
        mime == "audio/ac4" || codec.startsWith("ac-4") -> "Dolby Atmos"
        mime == "audio/eac3" || codec.startsWith("ec-3") || codec == "eac3" -> "Dolby Digital Plus"
        mime == "audio/ac3" || codec.startsWith("ac-3") || codec == "ac3" -> "Dolby Digital"
        else -> null
    }
}

/** What shuffle took from the queue's order, for whichever connection turns it off. */
internal object ShuffleMemory {
    val on = MutableStateFlow(false)
    @Volatile var before: List<MediaItem>? = null
        set(value) { field = value; on.value = value != null }
    var beforeSmart: List<MediaItem>? = null
    var shuffled: (MediaItem) -> Boolean = { it.queueTier == QueueTier.CONTEXT }
    val known = HashSet<String>()
}

/** The app's shuffle (see [PlayerConnection.toggleShuffle]) for what isn't the app: the car and the media notification. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object CarQueue {
    /** Shuffle or smart shuffle turned on or off, on whichever screen. */
    val changes = kotlinx.coroutines.flow.combine(ShuffleMemory.on, SmartShuffle.on) { plain, smart -> plain to smart }

    /** Whether the app's shuffle or smart shuffle is on for what [player] plays. */
    fun shuffling(player: Player) = ShuffleMemory.on.value || smart(player)

    fun smart(player: Player) = SmartShuffle.on.value && fromList(SmartShuffle.origin.value, player.currentMediaItem)

    /**
     * Anything else may have replaced the queue since (Android Auto, a
     * shared link); the list still counts while one of its songs plays.
     */
    fun fromList(origin: SmartShuffle.Origin?, current: MediaItem?) = origin != null && origin.canMix && current != null &&
        (current.mediaId in origin.songIds || current.toSong().smartShuffle)

    /**
     * A queue the car starts, in the order the phone would play it: all of it shuffled for the car's
     * Shuffle ([shuffleAll]), and with shuffle on, a song picked in a list first and the rest
     * shuffled after it. Anything else, a book's chapters and radio stations too, plays in its order with shuffle off.
     * Songs queued by hand still come next.
     */
    suspend fun start(player: Player, queue: MediaSession.MediaItemsWithStartPosition, shuffleAll: Boolean): MediaSession.MediaItemsWithStartPosition {
        val items = queue.mediaItems
        if (items.isEmpty()) return queue
        // Smart shuffle ends with its queue, as on the phone.
        val on = ShuffleMemory.on.value || player.shuffleModeEnabled
        // None from a controller that only hands over a list.
        val picked = queue.startIndex.takeIf { !shuffleAll && it in items.indices }
        val order = if (items.size < 2 || !(shuffleAll || (on && player !is MusicAssistantPlayer && !items[picked ?: 0].let { CarSeekControls.isSpokenAudio(it) || com.opentune.data.radio.Radio.isRadio(it.mediaId) }))) null
        else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val songs = items.map { it.toSong() }
            val profile = com.opentune.data.reco.ListenerProfile.current(com.opentune.data.history.History.records.value, LibraryStore.liked.value)
            fun mix(places: List<Int>) = QueueEngine.shuffle(places, Random, profile) { songs[it] }
            if (picked == null) mix(items.indices.toList()) else listOf(picked) + mix(items.indices - picked)
        }
        val kept = player.handQueued().map { it.toMediaItem() }
        SingleSongPlayback.reset(null, null)
        // A speaker's shuffle is its own (see the buttons): it only gets the songs in a new order.
        if (player !is MusicAssistantPlayer) {
            if (player.shuffleModeEnabled) player.shuffleModeEnabled = false
            if (order != null) remember(items + kept, items.filterIndexed { i, _ -> i != order[0] })
        }
        // Each keeps its place in the list, which tells an album in its order from one shuffled (see albumRunsOn).
        val ordered = (order ?: items.indices.toList()).map { items[it].atListPosition(it) }
        val start = if (order == null) queue.startIndex else 0
        val next = (start + 1).coerceAtLeast(1)
        return MediaSession.MediaItemsWithStartPosition(ordered.take(next) + kept + ordered.drop(next), start, queue.startPositionMs)
    }

    /** The queue put back from last time was shuffled: it still is, and turning that off puts back [order] (see [order]). */
    fun restored(items: List<MediaItem>, current: Int, order: List<String>?) {
        // Unless only the player was built again.
        if (ShuffleMemory.on.value || SmartShuffle.on.value) return
        val byId = items.associateBy { it.mediaId }
        remember(items, order?.mapNotNull(byId::get) ?: items.drop(current + 1))
    }

    /** The ids of the songs shuffle or smart shuffle moved, in the order turning it off puts them back in. */
    fun order(): List<String>? = (ShuffleMemory.before ?: ShuffleMemory.beforeSmart)?.map { it.mediaId }

    private fun remember(items: List<MediaItem>, before: List<MediaItem>) {
        ShuffleMemory.shuffled = { it.queueTier == QueueTier.CONTEXT }
        ShuffleMemory.known.clear()
        items.mapTo(ShuffleMemory.known) { it.mediaId }
        ShuffleMemory.before = before
    }
}

/** Whether the app is on screen, set by the activity that shows it: off it, the UI's polling waits. */
object AppOnScreen {
    val shown = MutableStateFlow(true)

    /** Whether the player here has a song on, playing or loading. */
    val songOn: Boolean get() = SongFirst.playing

    /**
     * Returns at once while the app is on screen, otherwise when it comes back. For loops on a
     * timer in the screens: the screens stay composed while the app is in the background or the
     * screen is off, and a plain delay loop kept waking the phone all that time, though nothing it
     * updated could be seen. (Loops that wait for frames stop by themselves: no frames come then.)
     */
    suspend fun awaitShown() {
        if (!shown.value) shown.first { it }
    }
}

internal fun nextRepeatMode(mode: Int): Int = when (mode) {
    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
    else -> Player.REPEAT_MODE_OFF
}

/** The songs queued by hand still to come, which starting something else keeps. */
private fun Player.handQueued(): List<Song> {
    if (mediaItemCount == 0) return emptyList()
    val tiers = (0 until mediaItemCount).map { getMediaItemAt(it).queueTier }
    return QueueTimeline.upcomingUser(tiers, currentMediaItemIndex).map { getMediaItemAt(it).toSong() }
}

/** The car can replace the queue directly, without going through the phone controller.
 * All connections use the player's main looper. Reset them before any queue events arrive. */
internal object SingleSongPlayback {
    private val connections = java.util.Collections.newSetFromMap(java.util.WeakHashMap<PlayerConnection, Boolean>())

    fun attach(connection: PlayerConnection) { connections.add(connection) }
    fun detach(connection: PlayerConnection) { connections.remove(connection) }

    fun reset(source: String?, video: String?) {
        PlaybackRequests.startAsVideo(video)
        SmartShuffle.clear()
        ShuffleMemory.before = null
        ShuffleMemory.beforeSmart = null
        ShuffleMemory.known.clear()
        connections.toList().forEach { it.resetForSingleSong(source) }
    }
}

/** The song menu and car radio action both seed autoplay and keep hand-queued songs. */
internal fun Player.startSingleSong(song: Song, source: String?, asVideo: Boolean = false) {
    SingleSongPlayback.reset(source, song.videoId.takeIf { asVideo })
    if (shuffleModeEnabled) shuffleModeEnabled = false
    val kept = handQueued()
    val seed = song.copy(queueTier = QueueTier.CONTEXT, queueSource = source)
    setMediaItems((listOf(seed) + kept).map { it.toMediaItem() }, 0, 0L)
    prepare()
    play()
}

/** [songs] less the explicit ones, and where in them the song at [start] is, or the first left after it. */
internal fun withoutExplicit(songs: List<Song>, start: Int): Pair<List<Song>, Int> =
    songs.filterNot { it.isExplicit == true } to songs.take(start.coerceIn(songs.indices)).count { it.isExplicit != true }
