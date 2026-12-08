package com.opentune.data.reco

import com.opentune.data.history.PlayRecord
import com.opentune.data.library.HiddenList
import com.opentune.data.model.durationMillis
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs

/**
 * The listener's profile page, worked out on the phone from what's already kept there: how
 * they listen over the last [DAYS] days (from the listening history), the habits that stand out,
 * how their music sounds, and where the recommendation engine is (the taste model, the habits it
 * learned, the songs it has read and this session). Nothing here is sent anywhere.
 */
class ListenerPortrait(
    /** How they listen over the last [DAYS] days. */
    val listening: Listening,
    /** What stands out, strongest first. Empty with too little listening to tell. */
    val traits: List<Trait>,
    /** How the songs they let play sound; null until enough have been read. */
    val sound: Sound?,
    val engine: Engine,
) {
    class Listening(
        val plays: Int,
        val listenedMs: Long,
        /** Days in the window with any listening. */
        val activeDays: Int,
        val songs: Int,
        val artists: Int,
        /** Artists first heard in the window; null when the history doesn't go back further. */
        val newArtists: Int?,
        /** Share of plays that were the song's first play ever. */
        val firstListenShare: Double?,
        /** Of the plays timed on this phone: share heard to (nearly) the end, and share skipped in the first 30 s. */
        val finishShare: Double?,
        val skipShare: Double?,
        /** Share of plays that went to songs played [REPEAT_PLAYS] times or more in the window. */
        val repeatShare: Double?,
        /** Share of plays that went to the [TOP] artists below. */
        val topArtistShare: Double?,
        val topArtists: List<ArtistPlays>,
        /** Share of plays in each part of the day: night (0–6), morning, afternoon, evening. */
        val byPart: List<Double>,
        /** Plays in each hour of the day, midnight first. */
        val byHour: List<Int>,
        /** Share of plays on Saturday and Sunday. */
        val weekendShare: Double?,
        /** Listening sessions (a break of 30 minutes or more starts a new one). */
        val sessions: Int,
        val averageSessionMs: Long,
        val averageSessionSongs: Double,
    )

    class ArtistPlays(val name: String, val plays: Int)

    enum class Trait {
        NIGHT_OWL, EARLY_BIRD, AFTERNOON, EVENING,
        EXPLORER, COMFORT,
        DEVOTED, WIDE,
        ON_REPEAT,
        SKIPPER, FINISHER,
        WEEKENDER,
        HIGH_ENERGY, CALM, MINOR_KEYS,
    }

    class Sound(val energy: Double, val bpm: Double?, val minorShare: Double?)

    class Engine(
        /** Songs the taste model has learned from (counted from the version that started counting). */
        val learned: Int,
        /** How far its weights have moved from where they started, against their size: 0 untouched. */
        val moved: Double,
        /** The weights that moved most, biggest first. */
        val shifts: List<Shift>,
        /** The share of AutoPlay songs it brings from artists new to the listener. */
        val discovery: Double,
        /** How often an AutoPlay song by a new artist is let play, and one by a known artist. */
        val newArtistRate: Double,
        val knownArtistRate: Double,
        /** How much each song flowing from the last matters, 1 as it started (0.25..2). */
        val smoothness: Double,
        /** Songs whose sound has been read and is kept. */
        val songsRead: Int,
        /** Whether enough of what they play has been read for sound to count. */
        val soundReady: Boolean,
        /** Artists in the whole listening history, and liked songs. */
        val artistsKnown: Int,
        val liked: Int,
        /** This listening session, while it's going on. */
        val session: Session?,
    )

    class Shift(val feature: String, val start: Double, val now: Double) {
        /** Whether it counts for more than it did at the start (positive weights up, negative down). */
        val stronger: Boolean get() = abs(now) > abs(start)
    }

    class Session(val songs: Int, val through: Int, val skipped: Int, val autoplaySkipStreak: Int, val discovery: Double)

    companion object {
        const val DAYS = 90
        const val TOP = 5
        const val REPEAT_PLAYS = 5
        /** Plays needed in the window before any trait is named. */
        const val MIN_PLAYS = 30
        private const val DAY_MS = 24 * 60 * 60_000L
        private const val SESSION_GAP_MS = ListeningSession.GAP_MS

        /** The profile now, from [records] (newest first) and the liked songs, with the engine as it is. */
        fun now(
            records: List<PlayRecord>,
            liked: List<com.opentune.data.library.SongRef>,
            now: Long = System.currentTimeMillis(),
        ): ListenerPortrait {
            val profile = ListenerProfile.current(records, liked, now)
            val (newRate, knownRate) = ListeningHabits.rates()
            val snapshot = ListeningSession.snapshot(now)
            val engine = engine(
                records, TasteModel.state(), TasteModel.featureNames, ListeningHabits.discovery(), newRate, knownRate,
                TasteModel.smoothness(), SongTraitStore.size(), profile.sound.weight >= SoundTaste.MIN_WEIGHT, liked.size,
                snapshot,
            )
            return build(records, now, ZoneId.systemDefault(), profile.sound, engine)
        }

        internal fun build(records: List<PlayRecord>, now: Long, zone: ZoneId, sound: SoundTaste, engine: Engine): ListenerPortrait {
            val listening = listening(records, now, zone)
            val heard = sound.takeIf { it.weight >= SoundTaste.MIN_WEIGHT }?.let { Sound(it.energyMean, it.bpmMean, it.minorShare) }
            return ListenerPortrait(listening, traits(listening, heard), heard, engine)
        }

        internal fun listening(records: List<PlayRecord>, now: Long, zone: ZoneId): Listening {
            val since = now - DAYS * DAY_MS
            val window = records.filter { it.playedAt in since..now }
            val firstPlay = HashMap<String, Long>()
            val firstArtist = HashMap<String, Long>()
            for (r in records) {
                if (r.playedAt < (firstPlay[r.videoId] ?: Long.MAX_VALUE)) firstPlay[r.videoId] = r.playedAt
                val a = ListeningSession.artistKey(r.artist)
                if (a.isNotEmpty() && r.playedAt < (firstArtist[a] ?: Long.MAX_VALUE)) firstArtist[a] = r.playedAt
            }
            val plays = window.size
            fun share(n: Int, of: Int) = if (of > 0) n.toDouble() / of else null

            val days = HashSet<Long>()
            val byHour = IntArray(24)
            var weekend = 0
            for (r in window) {
                val at = Instant.ofEpochMilli(r.playedAt).atZone(zone)
                days += at.toLocalDate().toEpochDay()
                byHour[at.hour]++
                if (at.dayOfWeek == DayOfWeek.SATURDAY || at.dayOfWeek == DayOfWeek.SUNDAY) weekend++
            }
            val byPart = (0 until 4).map { part -> share((part * 6 until part * 6 + 6).sumOf { byHour[it] }, plays) ?: 0.0 }

            // How much of each song was heard, where this phone timed it.
            val timed = window.filter { !it.fromAccount && it.listenedMs > 0 }
            val finished = timed.count { r ->
                val length = r.durationText.durationMillis()
                length != null && length > 0 && (r.listenedMs >= length * 0.8 || r.listenedMs >= length - 15_000)
            }
            val skipped = timed.count { it.listenedMs < ListeningSession.SKIP_MS }

            val songPlays = window.groupingBy { it.videoId }.eachCount()
            val repeats = window.count { (songPlays[it.videoId] ?: 0) >= REPEAT_PLAYS }

            val byArtist = window.filter { ListeningSession.artistKey(it.artist).isNotEmpty() }.groupBy { ListeningSession.artistKey(it.artist) }
            val top = byArtist.values.sortedByDescending { it.size }.take(TOP)
            val topArtists = top.map { ArtistPlays(HiddenList.mainArtist(it.first().artist), it.size) }
            val earliest = records.minOfOrNull { it.playedAt }

            // Sessions: oldest first, a new one after a break of half an hour.
            var sessions = 0
            var lastEnd = Long.MIN_VALUE
            for (r in window.sortedBy { it.playedAt }) {
                if (lastEnd == Long.MIN_VALUE || r.playedAt - lastEnd >= SESSION_GAP_MS) sessions++
                lastEnd = maxOf(lastEnd, r.playedAt + r.listenedMs.coerceAtLeast(0))
            }

            return Listening(
                plays = plays,
                listenedMs = window.sumOf { it.listenedMs.coerceAtLeast(0) },
                activeDays = days.size,
                songs = songPlays.size,
                artists = byArtist.size,
                newArtists = if (earliest != null && earliest < since) byArtist.keys.count { (firstArtist[it] ?: 0) >= since } else null,
                firstListenShare = share(window.count { firstPlay[it.videoId] == it.playedAt }, plays),
                finishShare = share(finished, timed.size),
                skipShare = share(skipped, timed.size),
                repeatShare = share(repeats, plays),
                topArtistShare = share(top.sumOf { it.size }, plays),
                topArtists = topArtists,
                byPart = byPart,
                byHour = byHour.toList(),
                weekendShare = share(weekend, plays),
                sessions = sessions,
                averageSessionMs = if (sessions > 0) window.sumOf { it.listenedMs.coerceAtLeast(0) } / sessions else 0,
                averageSessionSongs = if (sessions > 0) plays.toDouble() / sessions else 0.0,
            )
        }

        /**
         * What stands out, each with how far past its line it is, strongest first. Lines are
         * set well away from an ordinary listener's: a quarter of plays falls in each part of the
         * day, two sevenths at the weekend.
         */
        internal fun traits(l: Listening, sound: Sound?): List<Trait> {
            if (l.plays < MIN_PLAYS) return emptyList()
            val found = ArrayList<Pair<Trait, Double>>()
            fun over(value: Double?, line: Double, trait: Trait) { if (value != null && value >= line) found += trait to (value - line) / line }
            fun under(value: Double?, line: Double, trait: Trait) { if (value != null && value <= line) found += trait to (line - value) / line }
            val peak = l.byPart.indices.maxByOrNull { l.byPart[it] }
            if (peak != null) over(l.byPart[peak], 0.4, listOf(Trait.NIGHT_OWL, Trait.EARLY_BIRD, Trait.AFTERNOON, Trait.EVENING)[peak])
            over(l.firstListenShare, 0.45, Trait.EXPLORER)
            under(l.firstListenShare, 0.15, Trait.COMFORT)
            over(l.topArtistShare, 0.5, Trait.DEVOTED)
            if (l.plays > 0) over(l.artists.toDouble() / l.plays, 0.4, Trait.WIDE)
            over(l.repeatShare, 0.35, Trait.ON_REPEAT)
            over(l.skipShare, 0.35, Trait.SKIPPER)
            over(l.finishShare, 0.7, Trait.FINISHER)
            over(l.weekendShare, 0.45, Trait.WEEKENDER)
            if (sound != null) {
                over(sound.energy, 0.62, Trait.HIGH_ENERGY)
                under(sound.energy, 0.38, Trait.CALM)
                over(sound.minorShare, 0.6, Trait.MINOR_KEYS)
            }
            return found.sortedByDescending { it.second }.map { it.first }
        }

        internal fun engine(
            records: List<PlayRecord>,
            model: TasteModel.State,
            names: List<String>,
            discovery: Double,
            newRate: Double,
            knownRate: Double,
            smoothness: Double,
            songsRead: Int,
            soundReady: Boolean,
            liked: Int,
            session: ListeningSession.Snapshot,
        ): Engine {
            val size = model.start.sumOf { abs(it) }
            val moved = if (size > 0) model.start.indices.sumOf { abs(model.now[it] - model.start[it]) } / size else 0.0
            // The bias (0) moves with how often songs play through at all; it says nothing about taste.
            val shifts = (1 until minOf(model.start.size, model.now.size, names.size))
                .filter { abs(model.now[it] - model.start[it]) >= 0.05 }
                .sortedByDescending { abs(model.now[it] - model.start[it]) }
                .take(4)
                .map { Shift(names[it], model.start[it], model.now[it]) }
            // The snapshot is already empty after a long enough break.
            val events = session.events
            return Engine(
                learned = model.learned,
                moved = moved,
                shifts = shifts,
                discovery = discovery,
                newArtistRate = newRate,
                knownArtistRate = knownRate,
                smoothness = smoothness,
                songsRead = songsRead,
                soundReady = soundReady,
                artistsKnown = records.mapNotNullTo(HashSet()) { ListeningSession.artistKey(it.artist).ifEmpty { null } }.size,
                liked = liked,
                session = if (events.isEmpty()) null else Session(
                    songs = events.size,
                    through = events.count { it.outcome == ListeningSession.Outcome.THROUGH },
                    skipped = events.count { it.outcome == ListeningSession.Outcome.SKIPPED },
                    autoplaySkipStreak = session.autoplaySkipStreak,
                    discovery = session.discoveryShare(discovery),
                ),
            )
        }
    }
}
