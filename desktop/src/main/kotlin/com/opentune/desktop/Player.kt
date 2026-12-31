package com.opentune.desktop

import com.opentune.data.Http
import com.opentune.data.innertube.Innertube
import com.opentune.data.innertube.InnertubeParser
import com.opentune.data.isYouTubeId
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.subsonic.Subsonic
import com.opentune.desktop.reco.ListenClock
import com.opentune.desktop.reco.ListeningSession
import com.opentune.desktop.reco.QueueEngine
import com.opentune.desktop.reco.Recommender
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import okhttp3.Request

/**
 * The queue and the song playing. A song starts from YouTube (or your own
 * server), decoded by FFmpeg onto the [AudioBus]; meanwhile the audio sources
 * are asked for something better, as on the phone: a verified FLAC from an
 * add-on, or JioSaavn's 320 kbps AAC. Whichever answers takes over at the same
 * moment in the song, and the next song's sources are asked ahead, so it can
 * start in its best quality.
 *
 * The next song decodes ahead into a voice of its own and starts on the sample
 * after this one's last, or fades in over its end when a crossfade is set
 * (Settings → Playback). The phone's speed, balance and equalizer settings
 * apply to everything on the bus. With bit-perfect lossless on, an add-on's
 * FLAC goes straight to the device at its own format instead, untouched.
 *
 * When the queue runs out it carries on with YouTube Music's up-next, when
 * autoplay is on. A radio's and autoplay's songs come in the order this listener most likely
 * plays through, learned on this computer from every listen (see reco.Recommender).
 */
object Player {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** When the sleep timer stops playback: at a time, or when the song ends. */
    sealed interface Sleep {
        data class At(val epochMs: Long, val minutes: Int) : Sleep
        data object EndOfSong : Sleep
    }

    /** What happens at the end: stop (or autoplay on), go round the queue again, or the song again. */
    enum class Repeat { OFF, ALL, ONE; fun next() = entries[(ordinal + 1) % entries.size] }

    /** What the song is playing from and in what form, shown under it. */
    data class Quality(val source: String, val detail: String, val lossless: Boolean = false)

    private val _queue = MutableStateFlow<List<Song>>(emptyList())
    val queue: StateFlow<List<Song>> = _queue.asStateFlow()
    private val _index = MutableStateFlow(-1)
    val index: StateFlow<Int> = _index.asStateFlow()
    private val _playing = MutableStateFlow(false)
    val playing: StateFlow<Boolean> = _playing.asStateFlow()
    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()
    private val _volume = MutableStateFlow(Library.volume())
    val volume: StateFlow<Double> = _volume.asStateFlow()
    private val _quality = MutableStateFlow<Quality?>(null)
    val quality: StateFlow<Quality?> = _quality.asStateFlow()

    /** The song's id and its exact length once the player knows it, for lyrics to match on. */
    private val _durationOf = MutableStateFlow("" to 0L)
    val durationOf: StateFlow<Pair<String, Long>> = _durationOf.asStateFlow()

    val current: Song? get() = _queue.value.getOrNull(_index.value)

    private val _repeat = MutableStateFlow(Repeat.OFF)
    val repeat: StateFlow<Repeat> = _repeat.asStateFlow()
    private val _shuffled = MutableStateFlow(false)
    val shuffled: StateFlow<Boolean> = _shuffled.asStateFlow()
    /** The queue's order before shuffling, to go back to. */
    @Volatile private var unshuffled: List<Song>? = null

    /**
     * Held while the queue and its order before shuffling change, so both change together: a radio
     * and a song's fallback change them off the window's thread, while the listener edits them.
     */
    private val edits = Any()

    /** Counts queues started, so a radio or autoplay still loading for an earlier one is dropped, not added to this one. */
    @Volatile private var queueRun = 0
    /** YouTube Music's up-next being asked for the queue now: a radio, or autoplay past its end. */
    @Volatile private var radioJob: Job? = null

    /** A new queue: up-next still loading for the one before is dropped. */
    private fun newQueue() {
        queueRun++
        radioJob?.cancel()
        radioJob = null
    }

    fun cycleRepeat() { _repeat.value = _repeat.value.next() }

    /**
     * Shuffles what's after the song playing, or puts the queue back in its order. The shuffle
     * spreads each artist's songs through the list and sends songs just heard or usually skipped
     * further back (see reco.QueueEngine.shuffle).
     */
    fun toggleShuffle() {
        synchronized(edits) {
            val q = _queue.value
            val now = current
            val original = unshuffled
            if (_shuffled.value && original != null) {
                _queue.value = original
                _index.value = now?.let { s -> original.indexOfFirst { it.videoId == s.videoId } }?.takeIf { it >= 0 } ?: 0
                unshuffled = null
                _shuffled.value = false
            } else if (q.isNotEmpty()) {
                unshuffled = q
                val at = _index.value.coerceIn(q.indices)
                _queue.value = listOf(q[at]) + QueueEngine.shuffle(q.filterIndexed { i, _ -> i != at }, Random.Default, Recommender.profile()) { it }
                _index.value = 0
                _shuffled.value = true
            }
        }
    }

    private val _sleep = MutableStateFlow<Sleep?>(null)
    val sleep: StateFlow<Sleep?> = _sleep.asStateFlow()
    private var sleepJob: Job? = null
    /** 1 normally; less while the sleep timer winds down. */
    @Volatile private var fade = 1.0

    /** Guards the engines and which song they belong to; callbacks come from several threads. */
    private val gate = Any()
    private var engine: Engine? = null
    /** A better source taking over, until its first sound. */
    private var incoming: Engine? = null
    /** Counts songs opened, so an engine left over from an earlier one is ignored. */
    private var generation = 0
    /** Generation for which we already attempted a YouTube Music search fallback. */
    private var fallbackGen = -1
    /** Whether the listener wants sound: true from play until pause. */
    @Volatile private var wanted = false
    /** The song played to its end and nothing followed: its engine is done, so play or a seek opens it again. */
    @Volatile private var over = false
    private var upgradeJob: Job? = null
    private var aheadJob: Job? = null
    /** How long the song playing has been heard; read every quarter second (see listenStarted). */
    private val listen = ListenClock()

    init {
        // A change in Settings reaches the song already playing, and the one coming next.
        scope.launch {
            combine(AppSettings.sound, AppSettings.equalizer) { _, _ -> }.collect {
                synchronized(gate) { listOfNotNull(engine, incoming, prepared?.engine) }.forEach { (it as? FfmpegEngine)?.refreshEffects() }
            }
        }
        // Loudness turned on or off, or its level changed.
        scope.launch {
            AppSettings.playback.collect {
                val e = synchronized(gate) { engine } as? FfmpegEngine ?: return@collect
                val id = current?.videoId ?: return@collect
                if (_quality.value?.source == "YouTube") e.voice.gain = loudnessGain(id)
            }
        }
        // The next song made ready near the end, and the crossfade into it; how long the song has been heard.
        scope.launch {
            while (true) {
                delay(250)
                runCatching { listen.tick(_playing.value, durationMs()) }
                runCatching { tick() }.onFailure { System.err.println("Player: $it") }
            }
        }
        // What was learned from earlier listens, read in the background.
        Recommender.start(appContext)
        // A device unplugged: the bus opened another, maybe at another rate; the song starts again there.
        AudioBus.onDeviceChanged = { restartOutput() }
        applyVolume()
    }

    /**
     * [songs] as the queue, from [start]. [source] names the playlist or album they're played from,
     * so the playlists played most can lift their artists (see reco.PlaylistListens).
     */
    fun playAll(songs: List<Song>, start: Int, atMs: Long = 0, source: String? = null, paused: Boolean = false) {
        if (songs.isEmpty()) return
        Library.playlists.value.firstOrNull { it.name == source }?.let { Recents.add(Recents.Entry(Recents.Kind.PLAYLIST, it.id)) }
        // A song picked on its own; tests play from their own source and leave no trace.
        songs.singleOrNull()?.takeIf { source.isNullOrBlank() && sourceFor == null }?.let {
            Recents.add(Recents.Entry(Recents.Kind.SONG, it.videoId, it.title, it.artist, it.thumbnailUrl.orEmpty()))
        }
        val list = if (source.isNullOrBlank()) songs else songs.map { if (it.queueSource == null) it.copy(queueSource = source) else it }
        synchronized(edits) {
            newQueue()
            unshuffled = null
            _shuffled.value = false
            _queue.value = list
        }
        open(start.coerceIn(list.indices), atMs, paused)
    }

    /** Whether the listener wants sound (playing, or about to once it loads). */
    private val _wanted = MutableStateFlow(false)
    val wantsPlay: StateFlow<Boolean> = _wanted.asStateFlow()

    private val _seeks = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    /** Fires when the listener moves the position by hand, not when a room keeps in step. */
    val seeks: kotlinx.coroutines.flow.SharedFlow<Unit> = _seeks

    /**
     * Listen together, as a guest following a room: the controls go to the host instead of
     * acting here. Returns true when the room took the control.
     */
    @Volatile internal var intercept: ((com.opentune.data.together.Together.Control) -> Boolean)? = null

    fun play() { if (!wanted) toggle() }
    fun pause() {
        if (!wanted) return
        // Nothing to pause yet, or the song couldn't play: a toggle would open it again.
        if (synchronized(gate) { engine } == null) {
            if (intercept?.invoke(com.opentune.data.together.Together.Control.PlayPause) != true) pauseAll()
        } else toggle()
    }

    // ---- Editing the queue -----------------------------------------------------------
    // The song playing never changes here; only what comes before and after it.

    /** [songs] right after the song playing; with nothing playing, they start now. */
    fun playNext(songs: List<Song>) {
        if (songs.isEmpty()) return
        if (current == null) return playAll(songs, 0)
        synchronized(edits) {
            val at = _index.value + 1
            _queue.value = _queue.value.let { q -> q.take(at) + songs + q.drop(at) }
            unshuffled = unshuffled?.let { it + songs }
        }
        lookAheadNext()
    }

    /** [songs] at the end of the queue; with nothing playing, they start now. */
    fun addToQueue(songs: List<Song>) {
        if (songs.isEmpty()) return
        if (current == null) return playAll(songs, 0)
        synchronized(edits) {
            _queue.value = _queue.value + songs
            unshuffled = unshuffled?.let { it + songs }
        }
        if (_queue.value.size - songs.size == _index.value + 1) lookAheadNext()
    }

    /** Takes the song at [i] out of the queue; the song playing stays. */
    fun removeAt(i: Int) {
        synchronized(edits) {
            val q = _queue.value
            if (i !in q.indices || i == _index.value) return
            val gone = q[i]
            _queue.value = q.filterIndexed { k, _ -> k != i }
            if (i < _index.value) _index.value -= 1
            unshuffled = unshuffled?.let { list -> list.indexOfFirst { it.videoId == gone.videoId }.takeIf { it >= 0 }?.let { at -> list.filterIndexed { k, _ -> k != at } } ?: list }
        }
        if (i == _index.value + 1) lookAheadNext()
    }

    /** Moves the song at [from] to [to]; the song playing keeps playing wherever it ends up. */
    fun move(from: Int, to: Int) {
        synchronized(edits) {
            val q = _queue.value.toMutableList()
            if (from !in q.indices || to !in q.indices || from == to) return
            q.add(to, q.removeAt(from))
            _queue.value = q
            val now = _index.value
            _index.value = when (now) {
                from -> to
                in (minOf(from, to)..maxOf(from, to)) -> if (from < to) now - 1 else now + 1
                else -> now
            }
        }
        lookAheadNext()
    }

    /** Clears everything after the song playing. */
    fun clearUpcoming() {
        synchronized(edits) {
            val q = _queue.value
            if (_index.value !in q.indices) return
            // A radio still loading would fill it again.
            newQueue()
            _queue.value = q.take(_index.value + 1)
            unshuffled = null
            _shuffled.value = false
        }
    }

    /** A radio from [song]: the song now, then YouTube Music's up-next for it, ranked for this listener. */
    fun startRadio(song: Song) {
        playAll(listOf(song), 0)
        if (!isYouTubeId(song.videoId)) return
        // Only ever added to this queue: another song started meanwhile has its own.
        val run = queueRun
        radioJob = scope.launch { appendUpNext(run, radioOf(upNext(song.videoId), listOf(song))) }
    }

    /**
     * [more] from YouTube Music as the radio's songs: what isn't in [queue] already, in the order
     * this listener most likely plays through, spaced by artist and album to follow it (see
     * reco.QueueEngine.upNext), and marked as AutoPlay's.
     */
    private fun radioOf(more: List<Song>, queue: List<Song>): List<Song> {
        val have = queue.mapTo(HashSet()) { it.videoId }
        val fresh = more.filter { it.videoId !in have }.distinctBy { it.videoId }
        val order = runCatching { Recommender.upNext(fresh, queue.takeLast(QueueEngine.ARTIST_GAP)) }
            .onFailure { System.err.println("Player: couldn't rank the radio: $it") }
            .getOrDefault(fresh)
        return order.map { if (it.queueTier == QueueTier.AUTOPLAY) it else it.copy(queueTier = QueueTier.AUTOPLAY) }
    }

    /** For tests: YouTube Music's search for a song that couldn't play, in place of asking it. */
    @Volatile internal var searchFor: (suspend (String) -> List<Song>)? = null

    /** For tests: YouTube Music's up-next for a song, in place of asking it. */
    @Volatile internal var upNextFor: (suspend (String) -> List<Song>)? = null

    private suspend fun upNext(id: String): List<Song> {
        upNextFor?.let { return it(id) }
        return runCatching { InnertubeParser.parseWatchQueue(Innertube.next(id)) }.getOrDefault(emptyList())
    }

    /**
     * Adds [more] to the end of the queue (and of its order before shuffling), leaving out songs
     * already in it, unless another queue was started since [run]. Returns the songs added.
     */
    private fun appendUpNext(run: Int, more: List<Song>): List<Song> = synchronized(edits) appended@{
        if (run != queueRun) return@appended emptyList()
        var added = emptyList<Song>()
        _queue.update { q ->
            val have = q.mapTo(HashSet()) { it.videoId }
            added = more.filter { it.videoId !in have }.distinctBy { it.videoId }
            q + added
        }
        if (added.isNotEmpty()) unshuffled = unshuffled?.let { it + added }
        added
    }

    /** Asks the next song's sources ahead, after the queue's order changed. */
    private fun lookAheadNext() {
        // What comes next may have changed: the one made ready is made again for whatever it is now.
        synchronized(gate) { prepared?.let { if (!it.linked || crossfadeMs == 0L) { (engine as? FfmpegEngine)?.voice?.then = null; dropPrepared() } } }
        val following = _queue.value.getOrNull(_index.value + 1) ?: return
        aheadJob?.cancel()
        aheadJob = scope.launch { lookAhead(following) }
    }

    /** Loads [songs] without playing them, for pictures of the window (DesktopShots). */
    internal fun cue(songs: List<Song>, at: Int) {
        synchronized(edits) {
            newQueue()
            unshuffled = null
            _shuffled.value = false
            _queue.value = songs
            _index.value = at
        }
    }

    fun playAt(i: Int, atMs: Long = 0) {
        if (i in _queue.value.indices) open(i, atMs)
    }

    fun toggle() {
        if (intercept?.invoke(com.opentune.data.together.Together.Control.PlayPause) == true) return
        val e = synchronized(gate) { engine } ?: return current?.let { open(_index.value) } ?: Unit
        if (over && !wanted) return open(_index.value)
        wanted = !wanted
        _wanted.value = wanted
        if (wanted) e.play() else e.pause()
        if (!wanted) AudioBus.pause()
        synchronized(gate) { incoming }?.let { if (wanted) it.play() else it.pause() }
        _playing.value = wanted
    }

    private fun pauseAll() {
        wanted = false
        _wanted.value = false
        synchronized(gate) { listOfNotNull(engine, incoming) }.forEach { it.pause() }
        AudioBus.pause()
        _playing.value = false
    }

    fun next() {
        if (intercept?.invoke(com.opentune.data.together.Together.Control.Next) == true) return
        skipNext()
    }

    /** The next song, whatever a room says; a room's own skip comes here. */
    internal fun skipNext() {
        val i = _index.value + 1
        when {
            i in _queue.value.indices -> open(i)
            _repeat.value == Repeat.ALL && _queue.value.isNotEmpty() -> open(0)
            AppSettings.playback.value.autoplay -> autoplayAfter(i - 1)
            else -> pauseAll()
        }
    }

    /** Stops playback in [minutes], the last few turning the volume down; null turns the timer off. */
    fun sleepIn(minutes: Int?) {
        sleepJob?.cancel()
        setFade(1.0)
        if (minutes == null) {
            _sleep.value = null
            return
        }
        val total = minutes * 60_000L
        val at = System.currentTimeMillis() + total
        _sleep.value = Sleep.At(at, minutes)
        sleepJob = scope.launch {
            // The last third, at most three minutes, fades out, as on the phone.
            val window = minOf(180_000L, total / 3)
            while (true) {
                val left = at - System.currentTimeMillis()
                if (left <= 0) break
                setFade(if (left < window) left.toDouble() / window else 1.0)
                delay(1_000)
            }
            pauseAll()
            setFade(1.0)
            _sleep.value = null
        }
    }

    /** Stops playback when the song playing ends. */
    fun sleepAtEndOfSong() {
        sleepJob?.cancel()
        setFade(1.0)
        _sleep.value = Sleep.EndOfSong
    }

    private fun setFade(f: Double) {
        fade = f
        applyVolume()
    }

    private fun applyVolume() {
        val v = _volume.value * fade
        // Everything on the bus; a bit-perfect FLAC sets its device's own.
        AudioBus.volume = v.toFloat()
        synchronized(gate) { listOfNotNull(engine, incoming) }.forEach { it.setVolume(v) }
    }

    /** Back to the start of the song a few seconds in; before that, the song before. */
    fun previous() {
        if (intercept?.invoke(com.opentune.data.together.Together.Control.Previous) == true) return
        skipPrevious()
    }

    internal fun skipPrevious() {
        if (positionMs() > 4_000) seekTo(0, byHand = false)
        else if (_index.value > 0) open(_index.value - 1)
    }

    /** Moves to [ms] in the song; [byHand] when the listener did it, which a room hears about. */
    fun seekTo(ms: Long, byHand: Boolean = true) {
        if (byHand && intercept?.invoke(com.opentune.data.together.Together.Control.Seek(ms)) == true) return
        // A chain or a fade set for the old place in the song is set again from the new one on the next tick.
        synchronized(gate) { if (prepared?.linked == true) dropPrepared() }
        if (over) open(_index.value, ms, paused = !wanted) else synchronized(gate) { engine }?.seek(ms)
        if (byHand) _seeks.tryEmit(Unit)
    }

    /** Opens the song playing again where it is, on the output now chosen. */
    internal fun restartOutput() {
        if (current == null || synchronized(gate) { engine } == null) return
        val at = positionMs()
        val playing = wanted
        synchronized(gate) { dropPrepared() }
        // Closed first, so the device chosen now is the one it opens.
        synchronized(gate) { engine?.let(::release); engine = null }
        AudioBus.release()
        open(_index.value, at.coerceAtLeast(1))
        if (!playing) pause()
    }

    /** Puts [songs] after the song playing in place of what was there, as a room's queue changes. */
    internal fun replaceUpcoming(songs: List<Song>) {
        if (_index.value !in _queue.value.indices) return playAll(songs, 0)
        synchronized(edits) {
            newQueue()
            _queue.value = _queue.value.take(_index.value + 1) + songs
            unshuffled = null
            _shuffled.value = false
        }
        lookAheadNext()
    }

    fun setVolume(v: Double) {
        _volume.value = v.coerceIn(0.0, 1.0)
        applyVolume()
        // Saved once it settles, off the window's thread: a slider dragged or a wheel turned sets it
        // many times a second, and each save was a database write on the window's thread.
        volumeSave?.cancel()
        volumeSave = scope.launch(Dispatchers.IO) {
            delay(400)
            Library.setVolume(_volume.value)
        }
    }

    @Volatile private var volumeSave: Job? = null

    /** The volume before muting, to go back to. */
    private var unmuted = 0.6

    /** Mutes, or puts the volume back to what it was. */
    fun toggleMute() {
        if (_volume.value > 0.0) { unmuted = _volume.value; setVolume(0.0) } else setVolume(unmuted.takeIf { it > 0.0 } ?: 0.6)
    }

    /** [by] milliseconds on (or back), within the song. */
    fun seekBy(by: Long) {
        val length = durationMs()
        seekTo((positionMs() + by).coerceIn(0L, if (length > 0) length - 1_000 else Long.MAX_VALUE))
    }

    fun positionMs(): Long = synchronized(gate) { engine }?.positionMs() ?: 0L
    fun durationMs(): Long = synchronized(gate) { engine }?.durationMs() ?: 0L

    /** Opens song [i] from [atMs]; [paused] loads it without sound (a paused handover), so no engine is needed yet to pause. */
    private fun open(i: Int, atMs: Long = 0, paused: Boolean = false) {
        val song = _queue.value.getOrNull(i) ?: return
        // The song after this one, already decoding: it takes over at once.
        val ready = synchronized(gate) { prepared?.takeIf { it.song.videoId == song.videoId && atMs == 0L && !paused && it.failed == null } }
        if (ready != null) return adopt(ready, i, fresh = true)
        _index.value = i
        _error.value = null
        _loading.value = true
        _quality.value = null
        wanted = !paused
        _wanted.value = wanted
        over = false
        // The song before may have left the bus running, which would play this one.
        if (paused) AudioBus.pause()
        _playing.value = false
        val playedAt = Library.played(song)
        Recommender.played()
        // Opened again where it was (another output, a room keeping in step): the same listen.
        if (atMs == 0L || !listen.isOn(song.videoId)) listenStarted(song, playedAt)
        val gen = synchronized(gate) {
            upgradeJob?.cancel()
            aheadJob?.cancel()
            dropPrepared()
            fading.forEach { it.dispose() }; fading.clear()
            incoming?.let(::release); incoming = null
            engine?.let(::release); engine = null
            ++generation
        }
        val found = upgrades[song.videoId]?.takeIf { System.currentTimeMillis() - it.at < UPGRADE_KEEP_MS }
        val begin = { if (found != null) start(song, gen, found, takeover = false, atMs = atMs) else startBase(song, gen, atMs) }
        // Away from a bit-perfect FLAC, the next song waits for its device in the background, not on the window's thread.
        if (closing.isEmpty()) begin()
        else scope.launch(Dispatchers.IO) { awaitDevice(); if (synchronized(gate) { gen == generation }) begin() }
        followUp(song, i, gen)
    }

    /** Better sources for the song now playing, then the next song's, so it can start in its best quality. */
    private fun followUp(song: Song, i: Int, gen: Int) {
        upgradeJob = scope.launch {
            findUpgrades(song, gen)
            _queue.value.getOrNull(i + 1)?.let { following -> aheadJob = scope.launch { lookAhead(following) } }
        }
        if (isYouTubeId(song.videoId)) scope.launch { applyLoudness(song.videoId, gen) }
    }

    /** Bit-perfect engines stopped and still giving their device back, on their own threads. */
    private val closing = java.util.concurrent.ConcurrentLinkedQueue<FlacEngine>()

    /**
     * Stops an engine for good, at once. A bit-perfect one gives its device back on its own thread,
     * which can take up to a second; whatever opens an output next calls [awaitDevice] first. Waited
     * for here, under [gate] and on the window's thread, a skip away from a FLAC froze the window.
     */
    private fun release(e: Engine) {
        e.dispose()
        if (e is FlacEngine) closing += e
    }

    /** Waits, up to a second each, for stopped bit-perfect engines to give the device back. Never on the window's thread. */
    private fun awaitDevice() {
        while (true) {
            val e = closing.peek() ?: return
            e.awaitClosed(1_000)
            closing.remove(e)
        }
    }

    /** For tests: [e] takes over as a bit-perfect FLAC does, the bus giving up the device for it. */
    internal fun takeOver(e: Engine) {
        val old = synchronized(gate) { dropPrepared(); engine.also { engine = e } }
        old?.let(::release)
        AudioBus.release()
    }

    // ---- The song's first source -------------------------------------------------

    /**
     * YouTube through the relay, or your server's own file: what every song starts from.
     * A YouTube song plays its Opus stream, YouTube's best; if that fails, its AAC one.
     */
    private fun startBase(song: Song, gen: Int, atMs: Long = 0, kind: Streams.Kind = Streams.Kind.OPUS) {
        val address = addressOf(song.videoId, kind) ?: return fail(song, gen, atMs)
        val late = Late<FfmpegEngine>()
        val e = FfmpegEngine(
            address, startAtMs = { atMs }, autoplay = wanted,
            onReady = { ms ->
                if (current(gen, late.v)) {
                    if (ms > 0) _durationOf.value = song.videoId to ms
                    if (_quality.value == null) _quality.value = baseQuality(song, kind)
                }
            },
            onStarted = { if (current(gen, late.v)) _loading.value = false },
            onPlaying = { on -> if (current(gen, late.v)) { _playing.value = on && wanted; if (on) _loading.value = false } },
            onEnd = { if (current(gen, late.v)) ended() },
            onError = { message ->
                val e = late.v
                val mine = synchronized(gate) { (gen == generation && engine === e).also { if (it) engine = null } }
                val at = runCatching { e.positionMs() }.getOrDefault(atMs)
                e.dispose()
                if (!mine) return@FfmpegEngine
                if (kind == Streams.Kind.OPUS && isYouTubeId(song.videoId)) {
                    System.err.println("Player: ${song.videoId}: Opus failed ($message), trying AAC")
                    _quality.value = null
                    startBase(song, gen, at, Streams.Kind.AAC)
                } else {
                    System.err.println("Player: ${song.videoId}: $message")
                    fail(song, gen, at)
                }
            },
        )
        e.voice.gain = loudnessGain(song.videoId)
        synchronized(gate) {
            if (gen != generation) { late.set(e); return e.dispose() }
            engine = e
        }
        late.set(e)
    }

    private fun baseQuality(song: Song, kind: Streams.Kind): Quality = when {
        Subsonic.isSubsonic(song.videoId) -> Quality("Your server", "Original file")
        kind == Streams.Kind.OPUS -> Quality("YouTube", Streams.known(song.videoId, Streams.Kind.OPUS)?.let { "Opus ${it.kbps} kbps" } ?: "Opus")
        else -> Quality("YouTube", Streams.known(song.videoId)?.let { "AAC ${it.kbps} kbps" } ?: "AAC")
    }

    private fun current(gen: Int, e: Engine) = synchronized(gate) { gen == generation && engine === e }

    /**
     * An engine its own callbacks name. They run on its threads, which start inside its constructor,
     * so one can fire (an error opening the stream, say) before the constructor has returned, or
     * before the engine is made the playing one: it waits until it's in place. Before, it found a
     * lateinit not set yet, or took itself for a stale engine and dropped the error.
     */
    private class Late<T : Any> {
        private val made = java.util.concurrent.CountDownLatch(1)
        @Volatile private var value: T? = null
        fun set(v: T): T { value = v; made.countDown(); return v }
        val v: T get() { made.await(); return value!! }
    }

    /**
     * The song couldn't play. A YouTube one is searched for once on YouTube Music, and a match by
     * title (and artist, when it has one) plays instead, on from [atMs]; with none, "Couldn't play".
     */
    private fun fail(song: Song, gen: Int, atMs: Long = 0) {
        val tryFallback = synchronized(gate) {
            if (gen != generation) return
            val can = isYouTubeId(song.videoId) && song.title.isNotBlank() && fallbackGen != gen
            if (can) fallbackGen = gen
            can
        }
        if (tryFallback) {
            scope.launch {
                val query = listOf(song.title, song.artist).filter { it.isNotBlank() }.joinToString(" ")
                val candidates = runCatching { searchFor?.invoke(query) ?: Pages.search(query) }.getOrDefault(emptyList())
                    .filter { it.videoId != song.videoId && isYouTubeId(it.videoId) }
                    // Only the same song: by the same artist, when it names one. Another song (or someone's cover) never plays in its place.
                    .filter {
                        song.artist.isBlank() || (it.artist.isNotBlank() &&
                            (it.artist.contains(song.artist, ignoreCase = true) || song.artist.contains(it.artist, ignoreCase = true)))
                    }
                val alt = candidates.firstOrNull { it.title.equals(song.title, ignoreCase = true) }
                    ?: candidates.firstOrNull {
                        it.title.isNotBlank() &&
                            (it.title.contains(song.title, ignoreCase = true) || song.title.contains(it.title, ignoreCase = true))
                    }

                if (alt != null && synchronized(gate) { gen == generation }) {
                    System.err.println("Player: ${song.videoId} unavailable, retrying with fallback ${alt.videoId} (${alt.title})")
                    val resolved = song.copy(
                        videoId = alt.videoId,
                        thumbnailUrl = song.thumbnailUrl ?: alt.thumbnailUrl,
                        durationText = song.durationText ?: alt.durationText,
                    )
                    swapIn(song, resolved)
                    startBase(resolved, gen, atMs)
                    return@launch
                }
                if (synchronized(gate) { gen == generation }) {
                    _loading.value = false
                    _playing.value = false
                    _error.value = "Couldn't play ${song.title}"
                }
            }
            return
        }
        _loading.value = false
        _playing.value = false
        _error.value = "Couldn't play ${song.title}"
    }

    /**
     * [resolved] in place of [song], the song playing, in the queue and in its order before shuffling.
     * Swapped in one step against the queue as it is then, so an edit made meanwhile isn't undone.
     */
    private fun swapIn(song: Song, resolved: Song) {
        synchronized(edits) {
            var swapped = false
            _queue.update { q ->
                val at = _index.value
                swapped = at in q.indices && q[at].videoId == song.videoId
                if (swapped) q.toMutableList().apply { this[at] = resolved } else q
            }
            // Shuffled, the order to go back to has it too: left with the old id, turning shuffle off
            // didn't find the song playing there and marked the first song as playing instead.
            if (swapped) unshuffled = unshuffled?.let { list ->
                val at = list.indexOfFirst { it.videoId == song.videoId }
                if (at < 0) list else list.toMutableList().apply { this[at] = resolved }
            }
        }
    }

    private fun ended() {
        over = true
        if (_sleep.value == Sleep.EndOfSong) {
            _sleep.value = null
            pauseAll()
        } else if (_repeat.value == Repeat.ONE) {
            open(_index.value)
        } else {
            // A song that ends isn't a skip pressed: a guest in a room doesn't send it to the host.
            skipNext()
        }
    }

    // ---- The next song, ready before it's needed ----------------------------------------

    /** How long before the end the next song starts decoding. */
    private const val PREPARE_AHEAD_MS = 30_000L

    /**
     * The song after this one, decoding into a queued voice on the bus: started on the exact
     * sample the one before ends (gapless), or faded in over the last seconds (crossfade).
     */
    private class Prepared(val song: Song, val upgrade: Upgrade?) {
        lateinit var engine: FfmpegEngine
        /** The generation it plays as once it takes over; until then its callbacks are ignored. */
        @Volatile var gen = -1
        @Volatile var duration = 0L
        @Volatile var failed: String? = null
        /** Chained to the song before, or fading in over it. */
        @Volatile var linked = false
    }

    private var prepared: Prepared? = null
    /** Songs fading out under the next one, until their fade ends. */
    private val fading = mutableListOf<Engine>()

    /** Must be called holding [gate]. Undoes a chain or a crossfade set up into it. */
    private fun dropPrepared() {
        prepared?.let { p ->
            (engine as? FfmpegEngine)?.voice?.let { v ->
                if (v.then === p.engine.voice) v.then = null
                if (v.fadeInto === p.engine.voice) { v.fadeInto = null; v.ramp(null); v.onFadedOut = null }
            }
            p.engine.dispose()
        }
        prepared = null
    }

    private val crossfadeMs: Long get() = AppSettings.playback.value.crossfadeSeconds.coerceIn(0, 12) * 1_000L

    /** Every quarter second: starts the next song decoding near the end, and the crossfade into it. */
    private fun tick() {
        if (!wanted) return
        val e = synchronized(gate) { engine } as? FfmpegEngine ?: return
        if (incoming != null) return
        val length = e.durationMs().takeIf { it > 0 } ?: return
        val left = length - e.positionMs()
        val nextIndex = when {
            _repeat.value == Repeat.ONE || _sleep.value == Sleep.EndOfSong -> return
            _index.value + 1 in _queue.value.indices -> _index.value + 1
            _repeat.value == Repeat.ALL && _queue.value.isNotEmpty() -> 0
            else -> return
        }
        val next = _queue.value[nextIndex]
        val fade = crossfadeMs.takeIf { it > 0 && length > it * 3 }
        val p = synchronized(gate) {
            // The engine read above may have been replaced since (a bit-perfect FLAC taking the
            // device, a skip): preparing for it now would open the bus under the new one, the FLAC
            // still holding the device alone.
            if (engine !== e) return
            prepared?.takeIf { it.song.videoId != next.videoId || it.failed != null }?.let { dropPrepared() }
            if (prepared == null && left <= PREPARE_AHEAD_MS + (fade ?: 0)) prepared = prepare(next)
            prepared
        } ?: return
        if (p.linked) return
        if (fade == null) {
            // Gapless: it starts on the sample after this one's last.
            AudioBus.chain(e.voice, p.engine.voice)
            p.linked = true
        } else if (left <= fade + 600 && p.engine.voice.primed) {
            // Set a little ahead, from where the mixer is, so the fade starts on its frame and not on this tick.
            p.linked = true
            val rate = p.engine.voice.rate
            val speed = AppSettings.sound.value.speed.toDouble().coerceIn(0.5, 2.0)
            val fadeFrames = (minOf(fade, left).coerceAtLeast(500) * rate / 1000).toInt()
            val leftFrames = (left / speed * rate / 1000).toLong()
            val after = (leftFrames - fadeFrames - AudioBus.latency).coerceAtLeast(0).toInt()
            e.voice.onFadedOut = { synchronized(gate) { fading.remove(e) }; e.dispose() }
            // The next song shows the moment it starts coming in.
            p.engine.voice.onFadeIn = {
                val ok = synchronized(gate) { (engine === e && prepared === p).also { if (it) { fading += e; engine = null } } }
                if (ok) adopt(p, nextIndex, fresh = false)
            }
            AudioBus.crossfade(e.voice, p.engine.voice, fadeFrames, after)
        }
    }

    /** Must be called holding [gate]. A bit-perfect FLAC can't share the bus, so it isn't made ahead. */
    private fun prepare(song: Song): Prepared? {
        val upgrade = upgrades[song.videoId]?.takeIf { System.currentTimeMillis() - it.at < UPGRADE_KEEP_MS && !(it.flac != null && bitPerfect) }
        val p = Prepared(song, upgrade)
        val address = upgrade?.flac?.url ?: upgrade?.saavn ?: addressOf(song.videoId, Streams.Kind.OPUS) ?: return null
        val late = Late<FfmpegEngine>()
        val e = late.set(FfmpegEngine(
            address, startAtMs = { 0 }, autoplay = false,
            onReady = { ms -> p.duration = ms },
            onStarted = { if (current(p.gen, late.v)) _loading.value = false },
            onPlaying = { on -> if (current(p.gen, late.v)) _playing.value = on && wanted },
            onEnd = { if (current(p.gen, late.v)) ended() },
            onError = { message ->
                System.err.println("Player: ${song.videoId}: the next song didn't load ahead: $message")
                p.failed = message ?: "failed"
                if (current(p.gen, late.v)) {
                    synchronized(gate) { engine = null }
                    startBase(song, p.gen, runCatching { late.v.positionMs() }.getOrDefault(0))
                }
            },
            headers = upgrade?.flac?.headers ?: emptyMap(),
            queued = true,
        ))
        e.voice.gain = if (upgrade == null) loudnessGain(song.videoId) else 1f
        p.engine = e
        return p
    }

    /**
     * Makes [p] the song playing, at [i]. [fresh] when it starts now (a skip, or the end of the one
     * before without a chain), rather than having already taken over on the bus.
     */
    private fun adopt(p: Prepared, i: Int, fresh: Boolean) {
        val gen = synchronized(gate) {
            upgradeJob?.cancel()
            aheadJob?.cancel()
            prepared = null
            if (fresh) {
                fading.forEach { it.dispose() }; fading.clear()
                incoming?.let(::release); incoming = null
                engine?.let { old -> (old as? FfmpegEngine)?.voice?.then = null; release(old) }
            }
            engine = p.engine
            ++generation
        }
        p.gen = gen
        over = false
        if (fresh) {
            wanted = true
            _wanted.value = true
            // A fade set up for it is off: it starts now, at full level.
            p.engine.voice.ramp(null)
            p.engine.voice.onFadeIn = null
            p.engine.voice.start()
            if (wanted) AudioBus.resume()
        }
        _index.value = i
        _error.value = null
        _quality.value = p.upgrade?.let(::qualityOf) ?: baseQuality(p.song, Streams.Kind.OPUS)
        _loading.value = !p.engine.voice.primed
        _playing.value = wanted
        if (p.duration > 0) _durationOf.value = p.song.videoId to p.duration
        listenStarted(p.song, Library.played(p.song))
        Recommender.played()
        followUp(p.song, i, gen)
    }

    // ---- Better sources ------------------------------------------------------------

    /** A better source found for a song: what plays it and how it's labelled. */
    private data class Upgrade(val flac: Addons.Flac?, val saavn: String?, val at: Long = System.currentTimeMillis()) {
        val rank get() = if (flac != null) 2 else 1
    }

    /** Found sources by song, for a song played again or coming next. Add-on links expire, so not for long. */
    private val upgrades = ConcurrentHashMap<String, Upgrade>()
    private const val UPGRADE_KEEP_MS = 10 * 60_000L

    /** How good what's playing is: 0 the starting source, 1 JioSaavn, 2 FLAC. */
    private fun rankNow(): Int = when {
        _quality.value?.lossless == true -> 2
        _quality.value?.source == "JioSaavn" -> 1
        else -> 0
    }

    private suspend fun wantedOf(song: Song): JioSaavn.Wanted? {
        val listed = song.durationText?.let(::seconds)
        val length = listed ?: withTimeoutOrNull(15_000) {
            durationOf.first { (id, ms) -> id == song.videoId && ms > 0 }.second / 1000.0
        } ?: return null
        return JioSaavn.Wanted(song.title, song.artist, song.albumName, length)
    }

    /** Asks JioSaavn and the add-ons at once; each better answer takes over as it comes. */
    private suspend fun findUpgrades(song: Song, gen: Int) {
        if (!isYouTubeId(song.videoId) || (!Addons.lossless.value && !Addons.jioSaavn.value)) return
        Addons.syncPublished()
        val wanted = wantedOf(song) ?: return
        coroutineScope {
            val saavn = async { if (Addons.jioSaavn.value) JioSaavn.find(wanted) else null }
            val flac = async { runCatching { Addons.findFlac(wanted) }.getOrNull() }
            saavn.await()?.let { url -> offer(song, gen, Upgrade(null, url)) }
            flac.await()?.let { found -> offer(song, gen, Upgrade(found, null)) }
        }
    }

    /** Finds the next song's sources before it plays. */
    private suspend fun lookAhead(song: Song) {
        if (!isYouTubeId(song.videoId) || upgrades[song.videoId]?.let { System.currentTimeMillis() - it.at < UPGRADE_KEEP_MS } == true) return
        val listed = song.durationText?.let(::seconds) ?: return
        val wanted = JioSaavn.Wanted(song.title, song.artist, song.albumName, listed)
        val flac = runCatching { Addons.findFlac(wanted) }.getOrNull()
        val found = if (flac != null) Upgrade(flac, null) else if (Addons.jioSaavn.value) JioSaavn.find(wanted)?.let { Upgrade(null, it) } else null
        found?.let { upgrades[song.videoId] = it }
    }

    private fun offer(song: Song, gen: Int, upgrade: Upgrade) {
        val known = upgrades[song.videoId]
        if (known == null || known.rank <= upgrade.rank) upgrades[song.videoId] = upgrade
        if (synchronized(gate) { gen == generation } && upgrade.rank > rankNow()) start(song, gen, upgrade, takeover = true)
    }

    /** What a better source is called under the song. */
    private fun qualityOf(upgrade: Upgrade, flac: FlacEngine? = null): Quality = upgrade.flac?.let { f ->
        val heard = when {
            flac == null -> AudioBus.rate.takeIf { it != f.rate }?.let { " · played at ${Addons.khz(it)}" }.orEmpty()
            flac.output?.sampleSizeInBits == 16 && f.bits > 16 -> " · sound card at 16-bit"
            flac.exclusive -> " · bit-perfect"
            // The device wouldn't be held for this app alone: the system's mixer may still change the sound.
            else -> " · shared mode"
        }
        Quality(f.provider, "FLAC ${f.bits}-bit / ${Addons.khz(f.rate)}$heard", lossless = true)
    } ?: Quality("JioSaavn", "AAC 320 kbps")

    /**
     * Plays [upgrade]: taking over from what's playing at its position when [takeover],
     * else from the start. On the bus the old song plays on until the new one's first
     * sound; a bit-perfect FLAC needs the device to itself, so the old one stops first.
     * If the new one fails, the old one carries on (or the song starts over from its
     * first source, when the old one is gone).
     */
    private fun start(song: Song, gen: Int, upgrade: Upgrade, takeover: Boolean, atMs: Long = 0) {
        val direct = upgrade.flac != null && bitPerfect
        var old = synchronized(gate) { engine.takeIf { takeover } }
        var from = atMs
        if (direct && old != null) {
            from = old.positionMs()
            synchronized(gate) { if (engine === old) engine = null; dropPrepared() }
            release(old)
            old = null
        }
        if (direct) {
            AudioBus.release()
            awaitDevice()
        }
        val startAt: () -> Long = { old?.positionMs() ?: from }
        val late = Late<Engine>()
        val onStarted: () -> Unit = {
            val e = late.v
            val replaced = synchronized(gate) {
                if (gen != generation || (incoming !== e && engine !== e)) return@synchronized null
                val before = engine.takeIf { it !== e }
                incoming = null
                engine = e
                before ?: e
            }
            if (replaced != null) {
                if (replaced !== e) replaced.dispose()
                _quality.value = qualityOf(upgrade, e as? FlacEngine)
                _loading.value = false
                _playing.value = wanted
                e.durationMs().takeIf { it > 0 }?.let { _durationOf.value = song.videoId to it }
            }
        }
        val onError: (String?) -> Unit = { message ->
            val e = late.v
            System.err.println("Player: ${song.videoId}: upgrade failed: $message")
            upgrades.remove(song.videoId)
            val fallBack = synchronized(gate) {
                when {
                    gen != generation -> false
                    incoming === e -> { incoming = null; false }
                    engine === e -> { engine = null; true }
                    else -> false
                }
            }
            val at = runCatching { e.positionMs() }.getOrDefault(0L)
            release(e)
            if (fallBack) {
                _quality.value = null
                // Not on the failed engine's own thread: a bit-perfect one gives the device back only once this returns.
                scope.launch(Dispatchers.IO) { awaitDevice(); startBase(song, gen, at) }
            }
        }
        val onEnd: () -> Unit = { if (current(gen, late.v)) ended() }
        val e = if (direct) {
            val f = upgrade.flac!!
            FlacEngine(
                source = { download(f.url, f.headers) }, startAtMs = startAt, autoplay = wanted,
                onStarted = onStarted, onEnd = onEnd, onError = onError,
                out = if (NativeAudio.available) NativePcmOut(AudioDevices.selected.value, exclusive = true) else SoundCard(),
            )
        } else {
            FfmpegEngine(
                upgrade.flac?.url ?: upgrade.saavn!!, startAtMs = startAt, autoplay = wanted,
                onReady = {}, onStarted = onStarted,
                onPlaying = { on -> if (current(gen, late.v)) _playing.value = on && wanted },
                onEnd = onEnd, onError = onError,
                headers = upgrade.flac?.headers ?: emptyMap(),
            )
        }
        e.setVolume(_volume.value * fade)
        synchronized(gate) {
            if (gen != generation) { late.set(e); return release(e) }
            if (old != null) { incoming?.let(::release); incoming = e } else engine = e
        }
        late.set(e)
    }

    private val files = Http.client.newBuilder().callTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS)
        .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build()

    /** A FLAC file's bytes as they arrive. */
    private fun download(url: String, headers: Map<String, String>): java.io.InputStream {
        val response = files.newCall(Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()).execute()
        if (!response.isSuccessful) {
            response.close()
            throw java.io.IOException("its file server returned HTTP ${response.code}")
        }
        return response.body!!.byteStream()
    }

    /** "3:45" or "1:02:03" in seconds. */
    internal fun seconds(text: String): Double? {
        val parts = text.trim().split(':').map { it.toIntOrNull() ?: return null }
        if (parts.isEmpty() || parts.size > 3) return null
        return parts.fold(0) { total, p -> total * 60 + p }.toDouble().takeIf { it > 0 }
    }

    /** For tests: where each song's first source is, in place of YouTube. */
    @Volatile internal var sourceFor: ((String) -> String?)? = null

    /** Settings → Playback → Bit-perfect lossless: an add-on's FLAC straight to the device at its own format. */
    private val bitPerfect: Boolean get() = AudioDevices.bitPerfect.value

    // ---- Loudness ------------------------------------------------------------------

    /** YouTube's own loudness measure of each song, in dB against its reference. */
    private val loudness = ConcurrentHashMap<String, Double>()

    /** The voice gain for [id]: brought to YouTube's reference and the chosen level, as the phone does. */
    private fun loudnessGain(id: String): Float {
        val p = AppSettings.playback.value
        val db = loudness[id]?.takeIf { p.loudnessNormalization } ?: return 1f
        return Math.pow(10.0, Loudness.gainDb(db, p.volumeLevel) / 20.0).toFloat()
    }

    /** Reads the song's loudness from YouTube and, if it's still playing from YouTube, applies it. */
    private suspend fun applyLoudness(id: String, gen: Int) {
        if (!AppSettings.playback.value.loudnessNormalization) return
        if (loudness[id] == null) Loudness.of(id)?.let { loudness[id] = it } ?: return
        val e = synchronized(gate) { engine.takeIf { gen == generation } } as? FfmpegEngine ?: return
        if (_quality.value?.source == "YouTube") e.voice.gain = loudnessGain(id)
    }

    /** Where a song's first source is read from: YouTube through the relay, or your server's own file. */
    private fun addressOf(id: String, kind: Streams.Kind): String? = when {
        sourceFor != null -> sourceFor?.invoke(id)
        Subsonic.isSubsonic(id) -> Subsonic.streamUrl(id)
        else -> Relay.addressOf(id, kind)
    }

    /**
     * Autoplay past the last song, at [at]: adds YouTube Music's up-next for it, then plays on.
     * Only into the queue it was asked for, and only from where it was asked: a song chosen
     * meanwhile isn't skipped away from, nor given the old song's up-next.
     */
    private fun autoplayAfter(at: Int) {
        val run = queueRun
        // A radio still loading for this queue comes first; it may be all that's needed.
        val pending = radioJob
        radioJob = scope.launch {
            pending?.join()
            if (run != queueRun) return@launch
            if (at + 1 !in _queue.value.indices) {
                // Only YouTube songs have an up-next to follow. The last song leads, with earlier ones
                // by other artists, what was let play this session over what was skipped (see QueueEngine.seeds).
                val queue = _queue.value
                val seeds = QueueEngine.seeds(queue, ListeningSession.snapshot()) { isYouTubeId(it.videoId) }
                if (seeds.isNotEmpty()) {
                    val radios = coroutineScope { seeds.map { s -> async { upNext(s.videoId) } }.awaitAll() }
                    appendUpNext(run, radioOf(QueueEngine.blend(radios, queue), queue))
                }
            }
            if (run != queueRun || _index.value != at) return@launch
            if (at + 1 in _queue.value.indices) open(at + 1) else pauseAll()
        }
    }

    // ---- Listening --------------------------------------------------------------------

    /** [song] started: the listen before it ends and is learned from (see reco.Recommender). */
    private fun listenStarted(song: Song, playedAt: Long) {
        listen.start(song, playedAt)?.let { Recommender.listened(it, ::steerAfterSkip) }
    }

    /**
     * After a skip, the radio's songs still to come put back in order with it taken in (see
     * reco.QueueEngine.steer). The next song stays: it may be loading or fading in already. Not
     * while shuffled or repeating one song, and only onto the queue the order was worked out for.
     */
    private fun steerAfterSkip() {
        if (_shuffled.value || _repeat.value == Repeat.ONE) return
        val q = _queue.value
        val at = _index.value
        val from = at + 2
        if (at < 0 || from >= q.size - 1) return
        val head = q.take(from)
        val tail = q.drop(from)
        if (tail.count { it.queueTier == QueueTier.AUTOPLAY } < 2) return
        val order = Recommender.steer(tail, head.takeLast(QueueEngine.ARTIST_GAP)) ?: return
        synchronized(edits) {
            if (_queue.value !== q || _index.value != at || _shuffled.value) return
            _queue.value = head + order
        }
    }
}
