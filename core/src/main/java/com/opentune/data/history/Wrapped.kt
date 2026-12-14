package com.opentune.data.history

import com.opentune.data.model.Song
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * A listening history summed up for the Wrapped story: how long, who and
 * what most, when in the day, the busiest day, the longest run of days and
 * the song played most in a single day. Everything comes from [History],
 * on the phone; nothing is sent anywhere.
 */
object Wrapped {
    /** A record with no measured listen counts as this much; most songs run about three minutes. */
    private const val GUESSED_MS = 3 * 60_000L

    /** How many of the songs played most [Summary.playedMost] keeps. */
    const val PLAYED_MOST = 12

    data class Entry(val title: String, val subtitle: String, val thumbnailUrl: String?, val plays: Int, val minutes: Long, val song: Song?)

    /** A part of the day, the [hours] it covers, and what to call someone who listens most in it. */
    enum class Clock(val title: String, val line: String, val hours: List<Int>) {
        NIGHT("Night owl", "Your music comes alive after dark", listOf(22, 23) + (0..4)),
        MORNING("Early bird", "You start the day with a soundtrack", (5..10).toList()),
        DAY("Daydreamer", "Your music keeps you company all day", (11..16).toList()),
        EVENING("Sunset chaser", "Evenings are when you press play", (17..21).toList()),
    }

    data class Summary(
        val sinceMs: Long,
        val minutes: Long,
        val plays: Int,
        val songs: Int,
        val artists: Int,
        val topSongs: List<Entry>,
        val topArtists: List<Entry>,
        val topAlbum: Entry?,
        /** Up to five albums, the most played first; [topAlbum] is the first. */
        val topAlbums: List<Entry>,
        /** Minutes listened in each hour of the day, 0 to 23. */
        val hours: List<Long>,
        val peakHour: Int,
        val clock: Clock,
        /** The busiest hour within [clock]'s part of the day, so the hour and the name agree. */
        val clockHour: Int,
        /** Minutes in each of the last twelve months, oldest first, with each month's short name. */
        val months: List<Pair<String, Long>>,
        val busiestDayMs: Long?,
        val busiestDayMinutes: Long,
        val streakDays: Int,
        /** The song played most times in one day, and how many. */
        val onRepeat: Entry?,
        val first: Entry?,
        /** Minutes listened on each day with any listening, by the day's start. */
        val days: Map<Long, Long> = emptyMap(),
        /** The covers of the songs played most, one each, for a wall of them. */
        val covers: List<String> = emptyList(),
        /** The artists played most, up to 25, for looking up what they play. */
        val artistNames: List<String> = emptyList(),
        /** Up to five genres by minutes, from the artists' genres where they're known. */
        val genres: List<Pair<String, Long>> = emptyList(),
        /** The songs played most, up to [PLAYED_MOST], the most first: what the story plays behind its pages. */
        val playedMost: List<Song> = emptyList(),
    ) {
        val isEmpty get() = plays == 0
    }

    fun listenedMs(r: PlayRecord): Long = when {
        r.listenedMs > 0 -> r.listenedMs
        else -> durationMs(r.durationText) ?: GUESSED_MS
    }

    /** One month of a year's day grid: its first day, its short name, and the minutes on each of its days. */
    data class GridMonth(val startMs: Long, val name: String, val minutes: List<Long>)

    /**
     * The listening from [sinceMs] to [nowMs]. [genreOf] gives an artist's genre when it's
     * known (see com.opentune.data.metadata.ArtistGenres); an artist without one counts for none.
     */
    fun summarize(
        records: List<PlayRecord>,
        sinceMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        zone: TimeZone = TimeZone.getDefault(),
        genreOf: (artist: String) -> String? = { null },
    ): Summary {
        val window = records.filter { it.playedAt in sinceMs..nowMs }
        val cal = Calendar.getInstance(zone)
        fun dayOf(ms: Long): Long {
            cal.timeInMillis = ms
            cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0); cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
            return cal.timeInMillis
        }
        fun minutes(list: List<PlayRecord>) = TimeUnit.MILLISECONDS.toMinutes(list.sumOf(::listenedMs))
        fun entry(list: List<PlayRecord>, title: String, subtitle: String) =
            Entry(title, subtitle, list.first().thumbnailUrl, list.size, minutes(list), list.first().toSong())
        val ranked = compareByDescending<Pair<String, List<PlayRecord>>> { it.second.size }.thenByDescending { it.second.sumOf(::listenedMs) }

        val bySong = window.groupBy { it.videoId }.toList().sortedWith(ranked)
        val byArtist = window.groupBy { mainArtist(it.artist) }.filterKeys { it.isNotBlank() }.toList().sortedWith(ranked)
        val byAlbum = window.filter { !it.albumName.isNullOrBlank() }.groupBy { it.albumName!! }.toList().sortedWith(ranked)

        val hours = LongArray(24)
        for (r in window) {
            cal.timeInMillis = r.playedAt
            hours[cal.get(Calendar.HOUR_OF_DAY)] += listenedMs(r)
        }
        val peak = hours.indices.maxByOrNull { hours[it] } ?: 20
        // The part of the day with the most listening, not just the peak hour.
        val clock = Clock.entries.maxByOrNull { c -> c.hours.sumOf { hours[it] } } ?: Clock.EVENING
        val clockHour = clock.hours.maxByOrNull { hours[it] } ?: peak

        val byDay = window.groupBy { dayOf(it.playedAt) }
        val busiest = byDay.maxByOrNull { (_, list) -> list.sumOf(::listenedMs) }

        // The longest run of days in a row with something played.
        val days = byDay.keys.sorted()
        var streak = 0
        var run = 0
        var previous: Long? = null
        for (d in days) {
            run = if (previous != null && isNextDay(previous, d, zone)) run + 1 else 1
            streak = maxOf(streak, run)
            previous = d
        }

        val onRepeat = byDay.values
            .flatMap { list -> list.groupBy { it.videoId }.values }
            .maxWithOrNull(compareBy<List<PlayRecord>> { it.size }.thenBy { -it.first().playedAt })
            ?.takeIf { it.size >= 2 }

        val months = (11 downTo 0).map { back ->
            cal.timeInMillis = nowMs
            cal.add(Calendar.MONTH, -back)
            val year = cal.get(Calendar.YEAR)
            val month = cal.get(Calendar.MONTH)
            val name = cal.getDisplayName(Calendar.MONTH, Calendar.SHORT, java.util.Locale.getDefault()).orEmpty()
            name to minutes(records.filter { r -> cal.timeInMillis = r.playedAt; cal.get(Calendar.YEAR) == year && cal.get(Calendar.MONTH) == month })
        }

        val genres = window.groupBy { r -> mainArtist(r.artist).takeIf { it.isNotBlank() }?.let(genreOf)?.takeIf { it.isNotBlank() } }
            .mapNotNull { (g, list) -> g?.let { it to list } }
            .sortedWith(compareByDescending<Pair<String, List<PlayRecord>>> { it.second.sumOf(::listenedMs) }.thenByDescending { it.second.size })
            .take(5)
            .map { (g, list) -> g to minutes(list) }

        return Summary(
            sinceMs = sinceMs,
            minutes = minutes(window),
            plays = window.size,
            songs = bySong.size,
            artists = byArtist.size,
            topSongs = bySong.take(5).map { (_, list) -> entry(list, list.first().title, list.first().artist) },
            // Each artist with the song of theirs played most, for the story to play on their page.
            topArtists = byArtist.take(5).map { (name, list) ->
                // Not the song played most overall where they have another: that's kept for its own page.
                val topId = bySong.firstOrNull()?.first
                val most = list.groupBy { it.videoId }.let { songs -> songs.filterKeys { it != topId }.ifEmpty { songs } }.values.maxWith(compareBy<List<PlayRecord>> { it.size }.thenBy { it.sumOf(::listenedMs) })
                entry(list, name, com.opentune.i18n.Tr.f("{0} songs", list.distinctBy { it.videoId }.size)).copy(song = most.first().toSong())
            },
            topAlbum = byAlbum.firstOrNull()?.let { (name, list) -> entry(list, name, mainArtist(list.first().artist)) },
            topAlbums = byAlbum.take(5).map { (name, list) ->
                // The credit the album's songs carry most often, in full.
                val credit = list.groupingBy { it.artist }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
                entry(list, name, credit)
            },
            hours = hours.map { TimeUnit.MILLISECONDS.toMinutes(it) },
            peakHour = peak,
            clock = clock,
            clockHour = clockHour,
            months = months,
            busiestDayMs = busiest?.key,
            busiestDayMinutes = busiest?.value?.let(::minutes) ?: 0,
            streakDays = streak,
            onRepeat = onRepeat?.let { entry(it, it.first().title, it.first().artist) },
            first = window.minByOrNull { it.playedAt }?.let { entry(listOf(it), it.title, it.artist) },
            days = byDay.mapValues { (_, list) -> minutes(list) },
            covers = bySong.mapNotNull { (_, list) -> list.firstNotNullOfOrNull { it.thumbnailUrl } }.distinct().take(30),
            artistNames = byArtist.take(25).map { it.first },
            genres = genres,
            playedMost = bySong.take(PLAYED_MOST).map { (_, list) -> list.first().toSong() },
        )
    }

    /**
     * Twelve months of [days] (see [Summary.days]) from the month that holds [firstMonthMs]:
     * a row for each month, a value for each of its days, 0 where nothing was played.
     */
    fun yearGrid(
        days: Map<Long, Long>,
        firstMonthMs: Long,
        zone: TimeZone = TimeZone.getDefault(),
        locale: java.util.Locale = java.util.Locale.getDefault(),
    ): List<GridMonth> {
        val cal = Calendar.getInstance(zone, locale).apply {
            timeInMillis = firstMonthMs
            set(Calendar.DAY_OF_MONTH, 1); set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        return List(12) {
            val start = cal.timeInMillis
            val name = cal.getDisplayName(Calendar.MONTH, Calendar.SHORT, locale).orEmpty()
            val day = cal.clone() as Calendar
            val minutes = List(cal.getActualMaximum(Calendar.DAY_OF_MONTH)) { d ->
                day.set(Calendar.DAY_OF_MONTH, d + 1)
                days[day.timeInMillis] ?: 0L
            }
            cal.add(Calendar.MONTH, 1)
            GridMonth(start, name, minutes)
        }
    }

    private fun isNextDay(a: Long, b: Long, zone: TimeZone): Boolean {
        val c = Calendar.getInstance(zone).apply { timeInMillis = a; add(Calendar.DAY_OF_YEAR, 1) }
        val d = Calendar.getInstance(zone).apply { timeInMillis = b }
        return c.get(Calendar.YEAR) == d.get(Calendar.YEAR) && c.get(Calendar.DAY_OF_YEAR) == d.get(Calendar.DAY_OF_YEAR)
    }

    /** "Arijit Singh, Shreya Ghoshal" counts for Arijit Singh, like Replay. */
    fun mainArtist(artist: String) = artist.substringBefore(",").substringBefore(" & ").trim()

    internal fun durationMs(text: String?): Long? =
        text?.split(':')?.map { it.trim().toLongOrNull() ?: return null }?.fold(0L) { acc, n -> acc * 60 + n }?.times(1000)?.takeIf { it > 0 }
}
