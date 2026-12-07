package com.opentune.data.reco

import com.opentune.data.library.HiddenList
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song

/**
 * What the listener did with each song since they sat down to listen: played it through, skipped
 * it, or stopped part way. A pause of more than [GAP_MS] starts a new session. It stays in memory
 * only; [ListenerProfile] is the long view, this is the mood right now, so the songs to come can
 * follow it (see [com.opentune.playback.QueueEngine]).
 */
object ListeningSession {
    enum class Outcome { THROUGH, SKIPPED, PARTIAL }

    /**
     * One song's end. [familiar] when the listener had played its artist before this session's
     * listen of it, so the engine can tell how they take to artists new to them.
     */
    data class Event(val song: Song, val artist: String, val tier: QueueTier, val outcome: Outcome, val familiar: Boolean, val at: Long)

    /** A break this long starts a new session. */
    const val GAP_MS = 30 * 60_000L
    /** Under this, a song was skipped (the same line [TasteModel] learns from). */
    const val SKIP_MS = TasteModel.SKIP_MS
    private const val MAX_EVENTS = 200

    private val events = ArrayDeque<Event>()

    /** How a listen of [heardMs] went, for a song [lengthMs] long (null when unknown). */
    fun outcome(heardMs: Long, lengthMs: Long?): Outcome = when {
        heardMs < SKIP_MS -> Outcome.SKIPPED
        lengthMs != null && heardMs >= minOf(lengthMs * 6 / 10, 120_000L) -> Outcome.THROUGH
        else -> Outcome.PARTIAL
    }

    /** A song ended after [heardMs] of listening. Songs barely started (under a second) don't count. */
    fun record(song: Song, heardMs: Long, lengthMs: Long?, familiar: Boolean, now: Long = System.currentTimeMillis()) {
        if (heardMs < 1_000) return
        val event = Event(song, artistKey(song.artist), song.queueTier, outcome(heardMs, lengthMs), familiar, now)
        synchronized(events) {
            if (events.isNotEmpty() && now - events.last().at > GAP_MS) events.clear()
            events.addLast(event)
            while (events.size > MAX_EVENTS) events.removeFirst()
        }
    }

    /** This session as it stands; empty after a long enough break. */
    fun snapshot(now: Long = System.currentTimeMillis()): Snapshot = synchronized(events) {
        if (events.isEmpty() || now - events.last().at > GAP_MS) Snapshot(emptyList()) else Snapshot(events.toList())
    }

    internal fun clear() = synchronized(events) { events.clear() }

    /** A session's events, oldest first, and what they add up to. */
    class Snapshot(val events: List<Event>) {
        /** Skips per artist this session. */
        val artistSkips: Map<String, Int> = events.filter { it.outcome == Outcome.SKIPPED }.groupingBy { it.artist }.eachCount()
        /** Artists played through this session. */
        val artistsThrough: Set<String> = events.filter { it.outcome == Outcome.THROUGH }.mapTo(HashSet()) { it.artist }
        val skippedIds: Set<String> = events.filter { it.outcome == Outcome.SKIPPED }.mapTo(HashSet()) { it.song.videoId }
        /** Songs played through, the latest first. */
        val playedThrough: List<Song> = events.asReversed().filter { it.outcome == Outcome.THROUGH }.map { it.song }.distinctBy { it.videoId }

        /** AutoPlay's songs skipped in a row, counting back from the latest of its songs. */
        val autoplaySkipStreak: Int = events.asReversed().filter { it.tier == QueueTier.AUTOPLAY }
            .takeWhile { it.outcome == Outcome.SKIPPED }.size

        /** Songs skipped, the latest first. */
        val skipped: List<Song> = events.asReversed().filter { it.outcome == Outcome.SKIPPED }.map { it.song }.distinctBy { it.videoId }

        /**
         * -1..1: how [t] fits the sound of this session: close to the last few songs let play
         * (tempo, key, energy; see [SongTraits.roughness]) and away from the last few skipped.
         * 0 when [t] or this session's songs haven't been read.
         */
        fun flow(t: SongTraits?, traits: (String) -> SongTraits?): Double {
            if (t == null) return 0.0
            fun closeness(songs: List<Song>): Double? {
                val read = songs.asSequence().mapNotNull { traits(it.videoId) }.take(MOOD_SONGS).toList()
                if (read.isEmpty()) return null
                var sum = 0.0; var weight = 0.0
                read.forEachIndexed { i, r -> val w = 1.0 / (i + 1); sum += (1 - SongTraits.roughness(r, t)) * w; weight += w }
                return sum / weight
            }
            val liked = closeness(playedThrough)
            val disliked = closeness(skipped)
            if (liked == null && disliked == null) return 0.0
            val toward = liked?.let { it * 2 - 1 } ?: 0.0
            val away = disliked?.let { (it * 2 - 1).coerceAtLeast(0.0) } ?: 0.0
            return (toward - 0.5 * away).coerceIn(-1.0, 1.0)
        }

        fun skipsOf(artist: String): Int = artistSkips[artistKey(artist)] ?: 0
        fun playedThrough(artist: String): Boolean = artistKey(artist) in artistsThrough

        /**
         * The share of AutoPlay's songs that should be by artists new to the listener: [base],
         * what their habits over many sessions say (see [ListeningHabits.discovery]), fewer when
         * they skip new artists more than familiar ones this session, more when they let new ones
         * play. Needs a couple of each before this session moves it.
         */
        fun discoveryShare(base: Double = ListeningHabits.discovery()): Double {
            val auto = events.filter { it.tier == QueueTier.AUTOPLAY && it.outcome != Outcome.PARTIAL }
            val (fresh, known) = auto.partition { !it.familiar }
            if (fresh.size < 2) return base
            fun rate(list: List<Event>, otherwise: Double) =
                if (list.size < 2) otherwise else list.count { it.outcome == Outcome.THROUGH }.toDouble() / list.size
            val freshRate = rate(fresh, 0.5)
            val knownRate = rate(known, 0.7)
            // Against what's usual (half of new artists let play, seven in ten of known ones).
            val ratio = ((freshRate + 0.1) / (knownRate + 0.1)) / ((0.5 + 0.1) / (0.7 + 0.1))
            return (base * ratio).coerceIn(MIN_DISCOVERY, MAX_DISCOVERY)
        }

        companion object {
            const val DISCOVERY = 0.3
            const val MIN_DISCOVERY = 0.1
            const val MAX_DISCOVERY = 0.5
            /** How many recent songs set the session's sound. */
            const val MOOD_SONGS = 3
        }
    }

    fun artistKey(artist: String): String = HiddenList.normalize(HiddenList.mainArtist(artist))
}
