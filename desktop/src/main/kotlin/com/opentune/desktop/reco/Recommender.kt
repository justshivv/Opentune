package com.opentune.desktop.reco

import android.content.Context
import com.opentune.data.history.PlayRecord
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import com.opentune.data.model.durationMillis
import com.opentune.desktop.Library
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** One listen of a song, as the player measured it: [heardMs] of it heard, its play saved at [playedAt]. */
data class Listen(val song: Song, val heardMs: Long, val lengthMs: Long?, val playedAt: Long, val endedAt: Long)

/**
 * How long the song playing has been heard: time while it plays, not where it is, so a seek
 * forward isn't listening. The player reads it a few times a second ([tick]); a gap between
 * readings longer than [MAX_STEP_MS] (the computer asleep) counts as that much only.
 */
class ListenClock {
    private var song: Song? = null
    private var playedAt = 0L
    private var heard = 0L
    private var length = 0L
    private var lastHeardAt = 0L
    private var lastTick = -1L

    /** [song] started, its play saved at [playedAt]. The listen before it, if any, ends and is returned. */
    @Synchronized
    fun start(song: Song, playedAt: Long, now: Long = System.currentTimeMillis()): Listen? {
        val ended = end()
        this.song = song
        this.playedAt = playedAt
        heard = 0
        length = song.durationMillis()
        lastHeardAt = now
        lastTick = -1
        return ended
    }

    /** Whether the song being listened to is [videoId]. */
    @Synchronized
    fun isOn(videoId: String): Boolean = song?.videoId == videoId

    /** A reading: whether it's [playing] now, and its length as the player knows it (0 when it doesn't). */
    @Synchronized
    fun tick(playing: Boolean, lengthMs: Long, nanos: Long = System.nanoTime(), now: Long = System.currentTimeMillis()) {
        if (song == null) return
        if (lengthMs > 0) length = lengthMs
        if (playing && lastTick >= 0) {
            heard += ((nanos - lastTick) / 1_000_000).coerceIn(0, MAX_STEP_MS)
            lastHeardAt = now
        }
        lastTick = if (playing) nanos else -1
    }

    /** The listen so far, ended; nothing is being listened to after. */
    @Synchronized
    fun end(): Listen? {
        val s = song ?: return null
        song = null
        return Listen(s, heard, length.takeIf { it > 0 }, playedAt, lastHeardAt)
    }

    companion object {
        const val MAX_STEP_MS = 2_000L
    }
}

/**
 * The desktop's side of the engine: what the player tells it and asks of it.
 *
 * Each listen's end ([listened]) saves how much was heard with the play, then goes to everything
 * that chooses the songs to come: the taste model learns from every song (a full step for a
 * radio's or autoplay's song, [OWN_CHOICE_WEIGHT] of one for a song the listener chose), the
 * session and the playlists played from take every song in, and the habits take autoplay's. A
 * skip then lets the player turn the radio's songs still to come (see [QueueEngine.steer]).
 *
 * What it learns is kept in the desktop's own preferences (~/.opentune/prefs): the model's weights
 * and the habits in taste_model, the playlists in playlist_listens. The work runs on its own
 * thread, in order, never the window's.
 */
object Recommender {
    /** How much a song the listener chose teaches the model, against one the queue chose. */
    const val OWN_CHOICE_WEIGHT = 0.4

    private val work = Executors.newSingleThreadExecutor { Thread(it, "recommender").apply { isDaemon = true } }
    @Volatile private var started = false

    /** Bumped when a play is saved or its listen ends, so the history is read again. */
    private val version = AtomicInteger()
    private val history = Any()
    private var records: List<PlayRecord>? = null
    private var recordsVersion = -1

    /** The long view, built after each listen, for what can't wait for the history (shuffle). */
    @Volatile private var profile: ListenerProfile? = null

    /** Reads what was learned before, once, off the window's thread. Under the tests it all stays in memory. */
    fun start(context: Context) {
        if (started) return
        started = true
        if (System.getProperty("opentune.learn") == "memory") return
        work.execute {
            runCatching {
                val taste = context.getSharedPreferences("taste_model", Context.MODE_PRIVATE)
                TasteModel.init(taste)
                ListeningHabits.init(taste)
                PlaylistListens.init(context.getSharedPreferences("playlist_listens", Context.MODE_PRIVATE))
                SongTraitStore.init(context.getFilesDir())
                refreshProfile()
            }.onFailure { System.err.println("Recommender: couldn't read what was learned: $it") }
        }
    }

    /** A play was saved: the history is read again next time. */
    fun played() { version.incrementAndGet() }

    /**
     * A listen ended. How much was heard is saved with its play, then everyone learns from it.
     * [onSkip] runs after a skip has joined the session, on this object's thread.
     */
    fun listened(listen: Listen, onSkip: () -> Unit = {}) {
        if (listen.heardMs <= 0) return
        work.execute {
            runCatching { learn(listen, onSkip) }.onFailure { System.err.println("Recommender: $it") }
        }
    }

    private fun learn(l: Listen, onSkip: () -> Unit) {
        Library.heard(l.song.videoId, l.playedAt, l.heardMs)
        val outcome = ListeningSession.outcome(l.heardMs, l.lengthMs)
        // The song is judged as it stood when it was chosen: its own play, and anything after, left out.
        val before = records().filter { it.playedAt < l.playedAt }
        val liked = Library.liked.value
        val artist = ListeningSession.artistKey(l.song.artist)
        val familiar = before.any { it.playedAt < l.playedAt - 1_000 && ListeningSession.artistKey(it.artist) == artist }
        if (outcome != ListeningSession.Outcome.PARTIAL) {
            val through = outcome == ListeningSession.Outcome.THROUGH
            val chosen = l.song.queueTier == QueueTier.AUTOPLAY || l.song.smartShuffle
            TasteModel.learn(l.song, through, TasteModel.Taste.now(before, liked, l.endedAt), weight = if (chosen) 1.0 else OWN_CHOICE_WEIGHT)
            if (l.song.queueTier == QueueTier.AUTOPLAY) ListeningHabits.observe(familiar, through)
        }
        ListeningSession.record(l.song, l.heardMs, l.lengthMs, familiar, l.endedAt)
        PlaylistListens.record(l.song, outcome, l.endedAt)
        // Kept for a while only: played again, its reading is kept longer (see SongTraitStore.KEEP_MS).
        if (outcome != ListeningSession.Outcome.SKIPPED) SongTraitStore.touch(l.song.videoId)
        version.incrementAndGet()
        refreshProfile()
        if (outcome == ListeningSession.Outcome.SKIPPED) onSkip()
    }

    /** Every play, newest first, with how much was heard, read again only after a change. */
    fun records(): List<PlayRecord> = synchronized(history) {
        val v = version.get()
        records?.takeIf { recordsVersion == v } ?: Library.history().also { records = it; recordsVersion = v }
    }

    /** Everything known now, for ranking. Reads the history: not on the window's thread. */
    fun taste(): TasteModel.Taste = TasteModel.Taste.now(records(), Library.liked.value)

    /** [candidates] from the radios, ranked and spaced to follow [before] (see [QueueEngine.upNext]). */
    fun upNext(candidates: List<Song>, before: List<Song>): List<Song> = QueueEngine.upNext(candidates, taste(), before)

    /** The radio's songs in [upcoming] re-ordered after a skip, or null (see [QueueEngine.steer]). */
    fun steer(upcoming: List<Song>, before: List<Song>): List<Song>? = QueueEngine.steer(upcoming, taste(), before)

    /** The last profile built, for shuffle; null before the first is ready. */
    fun profile(): ListenerProfile? = profile

    private fun refreshProfile() {
        profile = ListenerProfile.current(records(), Library.liked.value)
    }
}
