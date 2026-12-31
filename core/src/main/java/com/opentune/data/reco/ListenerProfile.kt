package com.opentune.data.reco

import com.opentune.data.history.PlayRecord
import com.opentune.data.model.durationMillis
import java.time.Instant
import java.time.ZoneId
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * The listener's long-run taste, read from their listening history on the phone:
 *  - how much each artist is played, counting recent months more than old ones (a listen
 *    loses half its weight every [HALF_LIFE_MS]) and a song let play more than one skipped;
 *  - which artists they play at this time of day more than at others;
 *  - when each song was last played, so what was heard an hour ago can wait;
 *  - each song's own record: let play or skipped, and played again soon after (a repeat says
 *    more than any single listen);
 *  - which artists their liked songs are by;
 *  - how the songs they let play sound (see [SoundTaste]), where that's been read.
 *
 * Built from a snapshot and never changed, so it can be read from any thread. [current] keeps
 * the last one while the history, the likes, the songs read and the hour stay the same.
 */
class ListenerProfile(
    records: List<PlayRecord>,
    val now: Long = System.currentTimeMillis(),
    private val zone: ZoneId = ZoneId.systemDefault(),
    /** The artists of the listener's liked songs, one entry a song. */
    liked: Collection<String> = emptyList(),
    /** How a song sounds, where known (see [SongTraitStore]). */
    val traits: (String) -> SongTraits? = { null },
) {
    private val artistScore = HashMap<String, Double>()
    private val artistByPart = HashMap<String, DoubleArray>()
    private val partTotals = DoubleArray(PARTS)
    private val lastPlayed = HashMap<String, Long>()
    private val songScore = HashMap<String, Double>()
    private val songRepeats = HashMap<String, Double>()
    private val likedArtists = HashMap<String, Int>()
    private val maxLiked: Int
    private val maxScore: Double
    /** How the songs they let play sound. */
    val sound: SoundTaste

    init {
        val heard = ArrayList<Pair<SongTraits, Double>>()
        // Records come newest first: the play after each one (in time) is the one seen just before it.
        val nextPlay = HashMap<String, Long>()
        for (r in records) {
            val artist = ListeningSession.artistKey(r.artist)
            if (artist.isEmpty()) continue
            val age = (now - r.playedAt).coerceAtLeast(0)
            val decay = 0.5.pow(age.toDouble() / HALF_LIFE_MS)
            val length = r.durationText.durationMillis()
            val engaged = when {
                // Brought in from the account's history: heard, but how much isn't known.
                r.fromAccount || r.listenedMs <= 0 -> 0.6
                r.listenedMs < ListeningSession.SKIP_MS -> -0.5
                length != null && length > 0 -> 0.25 + (r.listenedMs.toDouble() / length).coerceIn(0.0, 1.0)
                else -> 0.85
            }
            artistScore.merge(artist, decay * engaged, Double::plus)
            if (engaged > 0) {
                val part = partOf(r.playedAt)
                artistByPart.getOrPut(artist) { DoubleArray(PARTS) }[part] += decay
                partTotals[part] += decay
            }
            if (r.playedAt > (lastPlayed[r.videoId] ?: Long.MIN_VALUE)) lastPlayed[r.videoId] = r.playedAt
            songScore.merge(r.videoId, decay * engaged, Double::plus)
            // Played again within a few hours of this listen, and this one wasn't a skip: a repeat.
            nextPlay[r.videoId]?.let { later ->
                if (engaged > 0 && later - r.playedAt in 1..REPEAT_WITHIN_MS) songRepeats.merge(r.videoId, decay, Double::plus)
            }
            nextPlay[r.videoId] = r.playedAt
            if (engaged > 0 && heard.size < MAX_HEARD) traits(r.videoId)?.let { heard += it to decay * engaged }
        }
        maxScore = artistScore.values.maxOrNull()?.coerceAtLeast(0.0) ?: 0.0
        for (artist in liked) {
            val a = ListeningSession.artistKey(artist)
            if (a.isNotEmpty()) likedArtists.merge(a, 1, Int::plus)
        }
        maxLiked = likedArtists.values.maxOrNull() ?: 0
        sound = SoundTaste(heard)
    }

    /**
     * -1..1: how this song itself has gone, recent listens counting most: towards 1 for one
     * played through again and again, towards -1 for one skipped each time. 0 when never played.
     */
    fun songAffinity(videoId: String): Double = songScore[videoId]?.let { kotlin.math.tanh(it / 2.5) } ?: 0.0

    /** 0..1: how often the listener has played this song again soon after hearing it. */
    fun repeats(videoId: String): Double = songRepeats[videoId]?.let { 1.0 - exp(-it / 1.5) } ?: 0.0

    /** 0..1: how many of the listener's liked songs are by this artist, the most at 1. */
    fun likedArtist(artist: String): Double {
        val n = likedArtists[ListeningSession.artistKey(artist)] ?: return 0.0
        return if (maxLiked <= 0) 0.0 else ln(1.0 + n) / ln(1.0 + maxLiked)
    }

    /** 0..1: how much this artist is played lately, the most played at 1. */
    fun artistAffinity(artist: String): Double {
        val s = artistScore[ListeningSession.artistKey(artist)]?.coerceAtLeast(0.0) ?: return 0.0
        // Listens from long ago decay to almost nothing; log1p keeps tiny weights apart.
        return if (maxScore <= 1e-12) 0.0 else (kotlin.math.ln1p(s) / kotlin.math.ln1p(maxScore)).coerceIn(0.0, 1.0)
    }

    /** Whether the listener has played this artist before. */
    fun knows(artist: String): Boolean = ListeningSession.artistKey(artist) in artistScore

    /**
     * -1..1: how much more of this artist's listening falls in this part of the day (night,
     * morning, afternoon, evening) than the listener's listening as a whole does. 0 with too
     * little to tell.
     */
    fun timeOfDayLift(artist: String, at: Long = now): Double {
        val parts = artistByPart[ListeningSession.artistKey(artist)] ?: return 0.0
        val total = parts.sum()
        val all = partTotals.sum()
        if (total < MIN_FOR_TIME || all <= 0) return 0.0
        val part = partOf(at)
        return ((parts[part] / total - partTotals[part] / all) * 2).coerceIn(-1.0, 1.0)
    }

    /** 0..1: 1 for a song played just now, falling away over the next day or so. */
    fun fatigue(videoId: String, at: Long = now): Double {
        val last = lastPlayed[videoId] ?: return 0.0
        val since = (at - last).coerceAtLeast(0)
        return exp(-since.toDouble() / FATIGUE_MS)
    }

    private fun partOf(at: Long): Int = Instant.ofEpochMilli(at).atZone(zone).hour / (24 / PARTS)

    companion object {
        /** A listen counts half as much after this long. */
        const val HALF_LIFE_MS = 45L * 24 * 60 * 60_000
        /** How fast a song played recently becomes fresh again. */
        const val FATIGUE_MS = 8L * 60 * 60_000
        /** Played again within this long counts as a repeat. */
        const val REPEAT_WITHIN_MS = 6L * 60 * 60_000
        /** The most listens read for the sound of the listener's taste. */
        private const val MAX_HEARD = 3_000
        private const val PARTS = 4
        /** Weighted listens of an artist needed before the time of day says anything. */
        private const val MIN_FOR_TIME = 4.0

        @Volatile private var cached: Pair<Any, ListenerProfile>? = null

        private class Key(val records: List<PlayRecord>, val liked: Any?, val hour: Long, val traits: Int)

        /**
         * The profile for [records] and [liked] now, with the songs read so far (see
         * [SongTraitStore]), reused while none of them nor the hour has changed.
         */
        fun current(
            records: List<PlayRecord>,
            liked: List<com.opentune.data.library.SongRef> = emptyList(),
            now: Long = System.currentTimeMillis(),
        ): ListenerProfile {
            val hour = now / (60 * 60_000)
            val traits = SongTraitStore.version
            cached?.let { (k, p) ->
                if (k is Key && k.records === records && k.liked === liked && k.hour == hour && k.traits == traits) return p
            }
            return ListenerProfile(records, now, liked = liked.map { it.artist }, traits = { SongTraitStore.get(it) })
                .also { cached = Key(records, liked, hour, traits) to it }
        }

        /**
         * The profile as last worked out, if that was within the hour or so: it may miss the latest
         * play or like. For a tap on Shuffle, which working it out afresh from thousands of plays
         * held up. The player service works it out in the background at each change.
         */
        fun gathered(now: Long = System.currentTimeMillis()): ListenerProfile? =
            cached?.let { (k, p) -> p.takeIf { k is Key && now / (60 * 60_000) - k.hour in 0..1 } }
    }
}
