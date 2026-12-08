package com.opentune.data.reco

import android.content.Context
import android.content.SharedPreferences
import com.opentune.data.history.PlayRecord
import com.opentune.data.library.HiddenList
import com.opentune.data.model.Song
import com.opentune.data.model.durationMillis
import kotlin.math.exp
import kotlin.math.ln

/**
 * What the listener keeps listening to, learned on the phone from what they
 * let play and what they skip, and used to put the radio's picks in order.
 *
 * Each pick is described by a few numbers (how high the radio placed it, how
 * much of this artist they play and how much of it they finish, whether
 * they've skipped this song before, liked it, whether it's a video or a
 * version; how much of the artist they play lately and at this time of day,
 * whether they skipped or let the artist play earlier this session, and
 * whether they heard the song in the last few hours; how that song itself has
 * gone, and whether they play it again soon after; how many liked songs and
 * how much of their most played playlists are by the artist; and how it sounds
 * against what they let play, over months and this session), and a logistic model
 * turns those into the chance it gets played through. Every AutoPlay song that's played through or skipped moves the
 * model's weights a little towards the right answer (online gradient
 * descent), so the order improves as they listen. It starts from weights that
 * already lean the sensible way, so it's useful from the first song.
 * Nothing leaves the phone.
 */
object TasteModel {
    /** What's known about the listener's history, gathered once per ranking. */
    class Taste(
        records: List<PlayRecord>,
        val liked: Set<String>,
        /** This session so far (see [ListeningSession]); none by default. */
        val session: ListeningSession.Snapshot = ListeningSession.Snapshot(emptyList()),
        now: Long = System.currentTimeMillis(),
        likedSongs: List<com.opentune.data.library.SongRef> = emptyList(),
        /** The long view of the same history (see [ListenerProfile]). */
        val profile: ListenerProfile = ListenerProfile.current(records, likedSongs, now),
        /** 0..1 for an artist: how much they belong to the playlists played most (see [PlaylistListens.lift]). */
        playlistLiftOf: (String) -> Double = { 0.0 },
    ) {
        private val lifts = HashMap<String, Double>()
        private val lift = playlistLiftOf
        internal fun playlistLift(artist: String): Double = synchronized(lifts) { lifts.getOrPut(artist) { lift(artist) } }
        internal fun traits(song: Song): SongTraits? = profile.traits(song.videoId)
        internal val artistPlays = HashMap<String, Int>()
        internal val artistFinished = HashMap<String, Double>()
        internal val songSkips = HashMap<String, Int>()
        internal val songPlays = HashMap<String, Int>()
        internal val maxArtistPlays: Int

        init {
            for (r in records) {
                val a = artistKey(r.artist)
                artistPlays.merge(a, 1, Int::plus)
                val length = r.durationText.durationMillis()
                val done = if (length != null && length > 0) (r.listenedMs.toDouble() / length).coerceIn(0.0, 1.0) else 0.6
                artistFinished.merge(a, done, Double::plus)
                songPlays.merge(r.videoId, 1, Int::plus)
                if (r.listenedMs in 1 until SKIP_MS) songSkips.merge(r.videoId, 1, Int::plus)
            }
            maxArtistPlays = artistPlays.values.maxOrNull() ?: 0
        }

        companion object {
            /** Everything known now: the history, the likes, this session, the playlists played and the songs read. */
            fun now(records: List<PlayRecord>, liked: List<com.opentune.data.library.SongRef>, now: Long = System.currentTimeMillis()): Taste {
                val lists = PlaylistListens.snapshot()
                return Taste(
                    records, liked.mapTo(HashSet()) { it.videoId }, ListeningSession.snapshot(now), now, liked,
                    playlistLiftOf = { PlaylistListens.liftIn(lists, it, now) },
                )
            }
        }
    }

    internal const val FEATURES = 20
    /** How many features earlier versions had; weights saved by them keep what they learned. */
    private val EARLIER_FEATURES = setOf(9, 14)
    private val START = doubleArrayOf(
        0.2, // bias
        1.6, // the radio's own rank, 1 at the top
        0.9, // how much of this artist is played (log, scaled)
        1.2, // how much of this artist's songs are finished
        -2.2, // skipped this song before
        1.0, // liked
        -0.5, // a music video
        -0.6, // a version (live, slowed, cover...)
        0.3, // never played: something new
        0.8, // how much of this artist is played lately (recent months count more)
        -1.6, // this artist skipped earlier this session (twice counts fully)
        0.5, // this artist played through earlier this session
        0.4, // this artist is played at this time of day more than at others
        -0.8, // this song heard in the last few hours
        1.2, // this song's own record: let play again and again (1) or skipped each time (-1)
        0.8, // played again soon after hearing it, more than once
        0.7, // the artist of many liked songs
        0.5, // the artist of playlists played most lately
        0.6, // sounds like the songs the listener lets play (tempo, energy, key)
        0.7, // sounds like this session's songs let play, and unlike those skipped
    )
    private const val RATE = 0.05
    /** Where the session-flow feature is in [features]. */
    private const val FLOW = 19
    private const val L2 = 0.001
    internal const val SKIP_MS = 30_000L

    /** What each weight is for, in [features]' order, as the listener's profile names them. */
    val featureNames = listOf(
        "Playing songs through at all",
        "The radio's own order",
        "Artists you play a lot",
        "Artists whose songs you finish",
        "Songs you skipped before",
        "Songs you liked",
        "Music videos",
        "Live, slowed and other versions",
        "Songs you've never played",
        "Artists you play lately",
        "Artists skipped this session",
        "Artists let play this session",
        "Artists for this time of day",
        "Songs heard in the last few hours",
        "Each song's own record",
        "Songs you play again soon after",
        "Artists of your liked songs",
        "Artists of playlists you play",
        "Songs that sound like your taste",
        "Songs that flow from this session",
    )

    private var prefs: SharedPreferences? = null
    @Volatile private var weights = START.copyOf()
    @Volatile private var learned = 0

    fun init(context: Context) {
        val p = context.getSharedPreferences("taste_model", Context.MODE_PRIVATE)
        prefs = p
        val saved = p.getString("w", null)?.split(',')?.mapNotNull { it.toDoubleOrNull() }
        weights = migrate(saved) ?: START.copyOf()
        learned = p.getInt("learned", 0)
    }

    /** Where the model is: its starting weights, its weights now, and how many songs it has learned from. */
    class State(val start: List<Double>, val now: List<Double>, val learned: Int)

    fun state(): State = State(START.toList(), weights.toList(), learned)

    /**
     * Saved weights as this version reads them: as they are, or, from the first version, what it
     * learned with the newer features' starting weights after; null for anything else.
     */
    internal fun migrate(saved: List<Double>?): DoubleArray? = if (saved == null) null else when (saved.size) {
        FEATURES -> saved.toDoubleArray()
        in EARLIER_FEATURES -> (saved + START.drop(saved.size)).toDoubleArray()
        else -> null
    }

    internal fun features(song: Song, radioRank: Double, taste: Taste): DoubleArray {
        val a = artistKey(song.artist)
        val plays = taste.artistPlays[a] ?: 0
        val finished = if (plays > 0) (taste.artistFinished[a] ?: 0.0) / plays else 0.5
        return doubleArrayOf(
            1.0,
            radioRank,
            if (taste.maxArtistPlays > 0) ln(1.0 + plays) / ln(1.0 + taste.maxArtistPlays) else 0.0,
            finished - 0.5,
            if ((taste.songSkips[song.videoId] ?: 0) > 0) 1.0 else 0.0,
            if (song.videoId in taste.liked) 1.0 else 0.0,
            if (song.isVideo) 1.0 else 0.0,
            if (SongIdentity.isVersion(song)) 1.0 else 0.0,
            if ((taste.songPlays[song.videoId] ?: 0) == 0) 1.0 else 0.0,
            taste.profile.artistAffinity(song.artist),
            minOf(taste.session.skipsOf(song.artist), 2) / 2.0,
            if (taste.session.playedThrough(song.artist)) 1.0 else 0.0,
            taste.profile.timeOfDayLift(song.artist),
            taste.profile.fatigue(song.videoId),
            taste.profile.songAffinity(song.videoId),
            taste.profile.repeats(song.videoId),
            taste.profile.likedArtist(song.artist),
            taste.playlistLift(song.artist),
            taste.profile.sound.fit(taste.traits(song)),
            taste.session.flow(taste.traits(song), taste.profile.traits),
        )
    }

    /** The chance [song] is played through, 0..1. */
    fun score(song: Song, radioRank: Double, taste: Taste, w: DoubleArray = weights): Double {
        val x = features(song, radioRank, taste)
        var z = 0.0
        for (i in 0 until FEATURES) z += w[i] * x[i]
        return 1.0 / (1.0 + exp(-z))
    }

    /** [picks] (the radio's order) put in the order they're most likely to be played through. */
    fun rank(picks: List<Song>, taste: Taste): List<Song> {
        if (picks.size <= 1) return picks
        val w = weights
        return picks.withIndex()
            .map { (i, s) -> s to score(s, 1.0 - i.toDouble() / picks.size, taste, w) }
            .sortedByDescending { it.second }
            .map { it.first }
    }

    /**
     * A song finished: [playedThrough] when it was listened to, false when it was
     * skipped early. The weights take one small step towards that, [weight] of a
     * full step: a full one for a song the queue chose (AutoPlay, smart shuffle),
     * less for one the listener chose, which says less about the queue's choices
     * but still says what they like now. So the model keeps following their habits.
     */
    fun learn(song: Song, playedThrough: Boolean, taste: Taste, radioRank: Double = 0.5, weight: Double = 1.0) {
        val w = weights.copyOf()
        val x = features(song, radioRank, taste)
        val p = score(song, radioRank, taste, w)
        val err = (if (playedThrough) 1.0 else 0.0) - p
        for (i in 0 until FEATURES) w[i] += RATE * weight * (err * x[i] - L2 * w[i])
        weights = w
        learned++
        prefs?.edit()?.putString("w", w.joinToString(","))?.putInt("learned", learned)?.apply()
    }

    /**
     * How much this listener cares that each song flows from the last (tempo, key, energy), as
     * the model has learned it: 1 to start, more as songs that flowed were let play and ones that
     * jarred were skipped, less if it made no difference. 0.25..2.
     */
    fun smoothness(): Double = smoothnessOf(weights)

    internal fun smoothnessOf(w: DoubleArray): Double = (w[FLOW] / START[FLOW]).coerceIn(0.25, 2.0)

    /** The weights now, for tests. */
    internal fun current(): DoubleArray = weights.copyOf()

    internal fun reset() { weights = START.copyOf(); learned = 0 }

    private fun artistKey(artist: String) = HiddenList.normalize(HiddenList.mainArtist(artist))
}
