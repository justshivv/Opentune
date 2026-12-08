package com.opentune.tv

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.opentune.data.connect.Connect
import com.opentune.data.connect.Device
import com.opentune.data.library.LibraryStore
import com.opentune.data.lyrics.Lyrics
import com.opentune.data.lyrics.LyricsRepository
import com.opentune.data.model.Song
import com.opentune.playback.AudioFormatInfo
import com.opentune.playback.MeasuredBitrate
import com.opentune.playback.PlayerConnection
import com.opentune.playback.bestKbps
import com.opentune.playback.dolbyName
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The TV app's one connection to the player service, with what the screens
 * draw from it: the song, where it is, its words, and its sound's format.
 *
 * Connect: while another of the person's devices plays (their phone, say), the screens show
 * that device's song, place and queue instead, and every button acts there, as on the watch.
 * Picking something to play sends it there too; Now Playing's Play on moves the music here.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TvPlayer @JvmOverloads constructor(
    application: Application,
    /** False only in tests, which have no player service to reach. */
    connectNow: Boolean = true,
    /** Where a song's words come from, given its length in ms; tests hand in their own. */
    private val findWords: (Song, Long) -> Flow<Lyrics?> =
        { song, length -> LyricsRepository.lyricsUpdates(song.videoId, song.title, song.artist, length) },
) : AndroidViewModel(application) {
    val player = PlayerConnection(application)

    /** The other device this TV shows and controls, if one is playing; null when the TV itself is. */
    val controlling: StateFlow<Device?> = if (connectNow) Connect.controlling else MutableStateFlow(null)

    private fun <T> shown(local: StateFlow<T>, remote: (Device) -> T): StateFlow<T> =
        combine(local, controlling) { l, r -> if (r != null) remote(r) else l }
            .stateIn(viewModelScope, SharingStarted.Eagerly, controlling.value?.let(remote) ?: local.value)

    val currentSong: StateFlow<Song?> = shown(player.currentSong) { it.state?.track?.toSong() }
    val isPlaying: StateFlow<Boolean> = shown(player.isPlaying) { it.state?.playing == true }
    val isBuffering: StateFlow<Boolean> = shown(player.isBuffering) { false }
    val queue: StateFlow<List<Song>> = shown(player.queue) { ConnectTv.remoteQueue(it).first }
    val currentIndex: StateFlow<Int> = shown(player.currentIndex) { ConnectTv.remoteQueue(it).second }
    val durationMs: StateFlow<Long> = shown(player.durationMs) { it.state?.track?.lengthMs ?: 0L }
    val shuffle: StateFlow<Boolean> = shown(player.shuffleEnabled) { it.state?.shuffle == true }
    val repeat: StateFlow<Int> = shown(player.repeatMode) { ConnectTv.repeatMode(it.state?.repeat) }
    /** The sound's format here; null while another device plays (see [remoteQuality]). */
    val format: StateFlow<AudioFormatInfo?> = shown(player.audioFormat) { null }
    /** How the controlled device says it sounds ("Lossless"), or null. */
    val remoteQuality: StateFlow<String?> = controlling.map { it?.state?.quality }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _position = MutableStateFlow(0L)
    /** Where the song is, in ms, kept up to date while the player is open. */
    val position: StateFlow<Long> = _position.asStateFlow()

    /**
     * The words of the playing song, and whether they are still being looked for: Now Playing
     * says "Setting up the lyrics…" while [Words.Looking], and that there are none only once the
     * search has come back empty.
     */
    val words: StateFlow<Words> = currentSong
        .distinctUntilChangedBy { it?.videoId }
        .flatMapLatest { song ->
            if (song == null) flowOf(Words.None)
            else flow<Words> {
                emit(Words.Looking)
                // The length comes with the stream; a lyrics source wants it to pick the right recording.
                val length = withTimeoutOrNull(4_000) { durationMs.first { it > 0 } } ?: 0L
                emitAll(findWords(song, length).map { Words.of(it) })
            }.catch { emit(Words.None) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), Words.None)

    /** The words of the playing song, once found: synced when a source has them in time. */
    val lyrics: StateFlow<Lyrics?> = words
        .map { (it as? Words.Ready)?.lyrics }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    init {
        if (connectNow) viewModelScope.launch {
            player.connect()
            player.connected.first { it }
            // One of the person's devices while the app is open; the service keeps it while music plays.
            Connect.attach(player)
        }
        viewModelScope.launch {
            while (true) {
                _position.value = positionMs()
                delay(if (isPlaying.value) POSITION_TICK_MS else IDLE_TICK_MS)
            }
        }
    }

    /** Where the shown song is now, in ms. */
    fun positionMs(): Long = controlling.value?.positionAt(System.currentTimeMillis()) ?: player.currentPositionMs()

    fun play(song: Song, source: String? = null) { if (!remote { Connect.playOnRemote(listOf(song), 0) }) player.play(song, source) }
    fun playAll(songs: List<Song>, index: Int = 0, shuffle: Boolean = false, source: String? = null) {
        val list = if (shuffle) songs.shuffled() else songs
        if (remote { Connect.playOnRemote(list, if (shuffle) 0 else index) }) return
        player.playAll(songs, index, shuffle, source)
    }
    fun togglePlayPause() { if (!remote(Connect::togglePlayPause)) player.togglePlayPause() }
    /** Pauses this TV's own music (leaving the app): never another device's. */
    fun pause() = player.pause()
    fun skipNext() { if (!remote(Connect::skipNext)) player.skipNext() }
    fun skipPrevious() { if (!remote(Connect::skipPrevious)) player.skipPrevious() }
    fun seekTo(ms: Long) { if (!remote { Connect.seekTo(ms) }) player.seekTo(ms) }
    /** Moves by [deltaMs] within the song, kept inside it. */
    fun seekBy(deltaMs: Long) {
        val length = durationMs.value
        val to = (positionMs() + deltaMs).coerceAtLeast(0L)
        seekTo(if (length > 0) to.coerceAtMost(length) else to)
    }
    fun toggleShuffle() { if (!remote(Connect::toggleShuffle)) player.toggleShuffle() }
    fun cycleRepeat() { if (!remote(Connect::cycleRepeat)) player.cycleRepeatMode() }
    /** Row [index] of [queue]: on the controlled device, or here. */
    fun playQueueItem(index: Int) {
        val other = controlling.value ?: return player.playQueueItem(index)
        ConnectTv.remoteEntry(other, index)?.let { (at, t) -> Connect.playQueued(at, t) }
    }
    fun removeQueueItem(index: Int) {
        val other = controlling.value ?: return player.removeQueueItem(index)
        ConnectTv.remoteEntry(other, index)?.let { (at, t) -> Connect.removeQueued(at, t) }
    }
    fun playNext(song: Song) { if (!remote { Connect.playNextOnRemote(listOf(song)) }) player.playNext(song) }
    fun addToQueue(song: Song) { if (!remote { Connect.addToQueueOnRemote(listOf(song)) }) player.addToQueue(song) }

    /** Runs [act] on the device this TV controls: true when it went there, false to act here. */
    private inline fun remote(act: () -> Boolean): Boolean = controlling.value != null && act()

    fun isLiked(videoId: String): Boolean = LibraryStore.isLiked(videoId)
    fun toggleLike(song: Song) = LibraryStore.setLiked(song, !LibraryStore.isLiked(song.videoId))

    private val withConnect = connectNow

    override fun onCleared() {
        if (withConnect) Connect.detach()
        player.disconnect()
        super.onCleared()
    }

    companion object {
        private const val POSITION_TICK_MS = 200L
        private const val IDLE_TICK_MS = 600L

        /** "Dolby Atmos · 48 kHz · 768 kbps": what the sound is, in one line; empty until known. */
        fun formatLine(info: AudioFormatInfo?, measured: Int? = MeasuredBitrate.kbps.value): String =
            formatParts(info, measured).joinToString(" · ")

        /**
         * The parts of [formatLine]: the Dolby name or the codec first, then the sample rate, bit
         * depth and bitrate, each where known. Now Playing draws the first as a tag.
         */
        fun formatParts(info: AudioFormatInfo?, measured: Int? = MeasuredBitrate.kbps.value): List<String> {
            if (info == null) return emptyList()
            val kbps = bestKbps(info, measured, null)
            return listOfNotNull(
                dolbyName(info) ?: info.codec?.uppercase(),
                info.sampleRateHz?.let { hz -> if (hz % 1000 == 0) "${hz / 1000} kHz" else "%.1f kHz".format(hz / 1000.0) },
                info.bitDepth?.let { "$it-bit" },
                kbps?.let { "$it kbps" },
            )
        }
    }
}

/** The playing song's words as Now Playing shows them: still being looked for, none, or found. */
sealed interface Words {
    data object Looking : Words
    data object None : Words
    data class Ready(val lyrics: Lyrics) : Words

    companion object {
        fun of(lyrics: Lyrics?): Words = if (lyrics == null) None else Ready(lyrics)
    }
}
