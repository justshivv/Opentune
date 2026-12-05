package com.opentune.data.history

import android.content.Context
import com.opentune.data.DebugLog as Log
import com.opentune.data.model.Song
import com.opentune.data.model.durationMillis
import java.io.File
import java.text.Normalizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** One listen: a track that played long enough to count. */
@Serializable
data class PlayRecord(
    val videoId: String,
    val title: String,
    val artist: String,
    val thumbnailUrl: String? = null,
    val durationText: String? = null,
    val albumName: String? = null,
    val playedAt: Long,
    val listenedMs: Long = 0,
    val explicit: Boolean? = null,
    val artistId: String? = null,
    /** A listen made elsewhere on the account (YouTube Music, another app), brought in from its history. */
    val fromAccount: Boolean = false,
) {
    fun toSong(): Song {
        // Same rule as the library's refs: the fullest credit the book
        // knows for the song is the one it is shown and played with.
        val fuller = com.opentune.data.model.fullerArtist(artist, com.opentune.data.library.LibraryStore.artistLine(videoId))
        return Song(videoId, title, fuller ?: artist, thumbnailUrl, durationText, albumName = albumName, isExplicit = explicit, artistId = artistId)
    }
}

/**
 * What makes two records one play: the moment it started and the song it was.
 * Two songs can start on the same millisecond — Amazon's export does it at 255
 * moments in a year — and both are real listens, so the song belongs in the key.
 * One song reported twice at one moment is one play, however each row names the
 * video the import found it on.
 */
private data class PlayKey(val playedAt: Long, val song: String)

/**
 * A song as the key reads it: its title and its act, without case, without the
 * bracketed asides either service hangs on them — "(Radio Edit)", "[2004
 * Remaster]", "(feat. …)" — and without the marks the letters wear, so one
 * import's "Beyoncé" and the next one's "Beyonce" are one song at one moment
 * rather than two plays.
 *
 * An act reads word by word: an "&" is the "and" it stands for, punctuation is
 * no word at all, and an article is dropped, since it never names one act
 * rather than another.
 */
private fun playKey(r: PlayRecord): PlayKey =
    PlayKey(r.playedAt, read(r.title, act = false) + "\u0000" + read(r.artist, act = true))

/** [text] as a play's key reads it: a title as it stands, or an act word by word. */
private fun read(text: String, act: Boolean): String {
    val lower = text.lowercase()
    val plain = if (act) {
        lower.replace(aside, "-").replace(joined, " and ")
            .split(breakBetween)
            .filter { it.isNotEmpty() && it !in articles }
            .joinToString(" ")
    } else {
        // Brackets inside brackets — "(Album Version (Edited))" — come off a layer at a time.
        var bare = lower
        while (true) {
            val stripped = bare.replace(aside, " ")
            if (stripped == bare) break
            bare = stripped
        }
        bare.replace(asideEdge, " ").replace(gaps, " ").trim()
    }
    return unaccented(plain)
}

/** A name without the marks its letters wear, so "Beyoncé" and "Beyonce" are one. */
private fun unaccented(name: String): String =
    Normalizer.normalize(name, Normalizer.Form.NFD)
        .filterNot { Character.getType(it) == Character.NON_SPACING_MARK.toInt() }

/** A bracketed aside a title or a name carries: "(Radio Edit)", "[2004 Remaster]", "{Explicit}". */
private val aside = Regex("\\([^)]*\\)|\\[[^\\]]*\\]|\\{[^}]*\\}")
private val asideEdge = Regex("[()\\[\\]{}]")
private val gaps = Regex("\\s+")
private val joined = Regex("[&+]")
private val breakBetween = Regex("[^\\p{L}\\p{N}]+")

/** Articles: they never name one act rather than another. */
private val articles = setOf("the", "a", "an")

data class TopEntry(val key: String, val title: String, val subtitle: String, val thumbnailUrl: String?, val plays: Int, val listenedMs: Long, val song: Song?)

data class ReplaySummary(
    val totalPlays: Int,
    val listenedMs: Long,
    /** How many different songs and artists were played; the top lists stop at 25. */
    val songCount: Int,
    val artistCount: Int,
    /** How many different albums, among the listens that name one. */
    val albumCount: Int = 0,
    val topSongs: List<TopEntry>,
    val topArtists: List<TopEntry>,
    val topAlbums: List<TopEntry>,
    /** Time listened in each hour of the day, midnight first, in the phone's time zone. */
    val byHour: List<Long> = List(24) { 0L },
    /** Time listened on each day of the week, Monday first. */
    val byWeekday: List<Long> = List(7) { 0L },
    /** Days with any listening. */
    val activeDays: Int = 0,
    /** The day with the most listening (its start, in ms) and how long it was. */
    val biggestDay: Pair<Long, Long>? = null,
)

/**
 * Listening history, kept on this device only, in one JSON file. Written by
 * the playback service, read by Home's Recents, the Library and Replay.
 */
object History {
    /** How many plays the file keeps: the newest. A long import trims the oldest ones out. */
    const val MAX_RECORDS = 10_000
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(PlayRecord.serializer())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var file: File? = null

    private val _records = MutableStateFlow<List<PlayRecord>>(emptyList())
    /** Newest first. */
    val records: StateFlow<List<PlayRecord>> = _records.asStateFlow()

    private var saved: com.opentune.data.SavedFile? = null

    @OptIn(FlowPreview::class)
    fun init(context: Context) {
        val f = File(context.filesDir, "history.json")
        file = f
        val store = com.opentune.data.SavedFile(f, "History").also { saved = it }
        // History that won't read is kept aside, never saved over with an empty list.
        _records.value = store.read(emptyList()) { json.decodeFromString(serializer, it) }
        scope.launch {
            _records.drop(1).onEach { store.dirty = true }.debounce(1_500).collect { list ->
                runCatching { store.write(json.encodeToString(serializer, list)) }
                    .onFailure { Log.w("History", "Couldn't save history", it) }
            }
        }
    }

    /** Saves at once a change still waiting for its save: the app is leaving the screen or closing. */
    fun flush() { saved?.flushIfDirty { json.encodeToString(serializer, _records.value) } }

    /** Records a listen and returns its key for [updateListened]. */
    fun record(song: Song, listenedMs: Long): Long {
        val now = System.currentTimeMillis()
        // The credit written is the fullest known for the song: the played
        // song's own, widened by the library's book — and the book learns
        // from the play in return, so one good credit heals every list.
        val artist = com.opentune.data.model.fullerArtist(song.artist,
            com.opentune.data.library.LibraryStore.artistLine(song.videoId)) ?: song.artist
        val r = PlayRecord(song.videoId, song.title, artist, song.thumbnailUrl, song.durationText, song.albumName, now, listenedMs, song.isExplicit, song.artistId)
        _records.update { (listOf(r) + it).take(MAX_RECORDS) }
        com.opentune.data.library.LibraryStore.learnArtistLines(mapOf(song.videoId to artist))
        return now
    }

    /** Widens stored credits from the library's fullest known lines. */
    fun applyArtistLines(lines: Map<String, String>) {
        if (lines.isEmpty() || _records.value.isEmpty()) return
        // Atomic: this runs on sync threads while plays are recorded on the main one.
        _records.update { records -> records.map { widenRecord(it, lines) }.takeIf { it != records } ?: records }
    }

    /**
     * Brings in listens from the account's own history: [sections] as YouTube
     * Music groups it ("Today", "Yesterday", "This week"), newest first. A song
     * already in this history on that day (played here, and so reported there,
     * or brought in before) isn't added again. YouTube Music doesn't say when in
     * the day, so each is placed in order through its day.
     */
    fun mergeAccount(sections: List<Pair<String, List<Song>>>, now: Long = System.currentTimeMillis()) {
        // The account's history is parsed fresh, so its credits are whole:
        // teach them to the library's book, which heals the local records
        // of the same songs along with every list.
        com.opentune.data.library.LibraryStore.learnArtistLines(
            sections.flatMap { it.second }.associate { it.videoId to it.artist })
        val added = accountListens(_records.value, sections, now)
        if (added.isEmpty()) return
        _records.update { (it + added).sortedByDescending { r -> r.playedAt }.take(MAX_RECORDS) }
    }

    internal fun accountListens(existing: List<PlayRecord>, sections: List<Pair<String, List<Song>>>, now: Long): List<PlayRecord> {
        val day = 24 * 3_600_000L
        val clock = java.util.Calendar.getInstance().apply { timeInMillis = now }
        clock.set(java.util.Calendar.HOUR_OF_DAY, 0); clock.set(java.util.Calendar.MINUTE, 0)
        clock.set(java.util.Calendar.SECOND, 0); clock.set(java.util.Calendar.MILLISECOND, 0)
        val today = clock.timeInMillis
        val out = mutableListOf<PlayRecord>()
        for ((title, songs) in sections) {
            // The window the section covers, and where in it to place its songs.
            val (from, to) = when (title.trim().lowercase()) {
                "today" -> today to now
                "yesterday" -> today - day to today
                "this week" -> today - 6 * day to today - day
                else -> continue
            }
            val step = ((to - from) / (songs.size + 1)).coerceIn(1_000L, 10 * 60_000L)
            songs.forEachIndexed { i, song ->
                val known = (existing + out).any { it.videoId == song.videoId && it.playedAt in from - day..now }
                if (known) return@forEachIndexed
                val length = song.durationText.durationMillis() ?: 180_000L
                out += PlayRecord(
                    song.videoId, song.title, song.artist, song.thumbnailUrl, song.durationText, song.albumName,
                    playedAt = (to - (i + 1) * step).coerceAtLeast(from), listenedMs = length,
                    explicit = song.isExplicit, artistId = song.artistId, fromAccount = true,
                )
            }
        }
        return out
    }

    fun updateListened(playedAt: Long, listenedMs: Long) {
        _records.update { records -> records.map { if (it.playedAt == playedAt) it.copy(listenedMs = listenedMs) else it } }
    }

    /** What [addImportedCounted] took, and how many older plays the cap pushed out to keep it. */
    data class Imported(val added: Int, val trimmed: Int)

    /**
     * Brings in plays that happened elsewhere, with the times they happened:
     * an imported Amazon Music history. A play is a moment and a song, so a
     * play already here at that moment, of that song, isn't added again —
     * whichever video the import found it on, however differently the two
     * services name it: importing the same backup twice changes nothing, while
     * a song heard twice keeps both plays. Two different songs starting on one
     * millisecond are two plays and both are kept: keying on the moment alone
     * quietly threw away one of each.
     *
     * @return how many of [records] were new.
     */
    fun addImported(records: List<PlayRecord>): Int = addImportedCounted(records).added

    /**
     * [addImported], also saying how many plays the [MAX_RECORDS] cap dropped to keep the
     * newest ones. A long imported history can push older plays — the user's own among
     * them — out of the file, and a run that does should say so rather than look like it
     * only added.
     */
    internal fun addImportedCounted(records: List<PlayRecord>): Imported {
        if (records.isEmpty()) return Imported(0, 0)
        val seen = _records.value.mapTo(HashSet()) { playKey(it) }
        val fresh = records.filter { seen.add(playKey(it)) }
        if (fresh.isEmpty()) return Imported(0, 0)
        val all = (_records.value + fresh).sortedByDescending { it.playedAt }
        val kept = all.take(MAX_RECORDS)
        _records.value = kept
        return Imported(fresh.size, all.size - kept.size)
    }

    fun clear() {
        _records.value = emptyList()
    }

    /** Each track once, most recent listen first. */
    /**
     * The newest [limit] songs played, each once. Read only as far as it takes to find them:
     * Library's shelf asks for twelve as it's drawn, and going through the whole history to
     * pick out every song first held up the main thread on a long one.
     */
    fun recents(list: List<PlayRecord>, limit: Int = 40): List<Song> =
        list.asSequence().distinctBy { it.videoId }.take(limit).map { it.toSong() }.toList()

    fun replay(list: List<PlayRecord>, sinceMs: Long): ReplaySummary {
        val window = list.filter { it.playedAt >= sinceMs }
        val clock = java.util.Calendar.getInstance()
        val byDay = window.groupBy { r ->
            clock.timeInMillis = r.playedAt
            clock.set(java.util.Calendar.HOUR_OF_DAY, 0); clock.set(java.util.Calendar.MINUTE, 0)
            clock.set(java.util.Calendar.SECOND, 0); clock.set(java.util.Calendar.MILLISECOND, 0)
            clock.timeInMillis
        }.mapValues { (_, plays) -> plays.sumOf { it.listenedMs } }
        fun top(group: (PlayRecord) -> String?, title: (List<PlayRecord>) -> Pair<String, String>, songOf: Boolean): List<TopEntry> =
            window.groupBy { group(it) ?: "" }
                .filterKeys { it.isNotBlank() }
                .map { (key, plays) ->
                    val (t, s) = title(plays)
                    TopEntry(key, t, s, plays.first().thumbnailUrl, plays.size, plays.sumOf { it.listenedMs }, if (songOf) plays.first().toSong() else null)
                }
                .sortedWith(compareByDescending<TopEntry> { it.plays }.thenByDescending { it.listenedMs })
                .take(25)
        return ReplaySummary(
            totalPlays = window.size,
            listenedMs = window.sumOf { it.listenedMs },
            songCount = window.distinctBy { it.videoId }.size,
            artistCount = window.map { Wrapped.mainArtist(it.artist) }.filter { it.isNotBlank() }.distinct().size,
            albumCount = window.mapNotNull { it.albumName?.takeIf { a -> a.isNotBlank() } }.distinct().size,
            topSongs = top({ it.videoId }, { p -> p.first().title to p.first().artist }, songOf = true),
            topArtists = top({ Wrapped.mainArtist(it.artist) }, { p -> Wrapped.mainArtist(p.first().artist) to "" }, songOf = true),
            // Each album keeps one of its songs, so its page can be found from it.
            topAlbums = top({ it.albumName }, { p -> (p.first().albumName ?: "") to p.first().artist }, songOf = true),
            byHour = clock.let { c ->
                val hours = LongArray(24)
                window.forEach { r -> c.timeInMillis = r.playedAt; hours[c.get(java.util.Calendar.HOUR_OF_DAY)] += r.listenedMs }
                hours.toList()
            },
            byWeekday = clock.let { c ->
                val days = LongArray(7)
                // Calendar counts Sunday as 1; Monday first here.
                window.forEach { r -> c.timeInMillis = r.playedAt; days[(c.get(java.util.Calendar.DAY_OF_WEEK) + 5) % 7] += r.listenedMs }
                days.toList()
            },
            activeDays = byDay.size,
            biggestDay = byDay.maxByOrNull { it.value }?.toPair(),
        )
    }

    fun exportJson(): JsonElement = json.encodeToJsonElement(serializer, _records.value)

    /**
     * Replaces this history with a saved file's. The file came from wherever it
     * came from — an older build, a sync that wrote one play twice — so a play
     * it holds more than once is taken once, keeping the row that knows the
     * most of the listen.
     */
    fun importJson(element: JsonElement) {
        val read = json.decodeFromJsonElement(serializer, element)
        _records.value = oneRowForEachPlay(read).sortedByDescending { it.playedAt }.take(MAX_RECORDS)
    }

    private fun oneRowForEachPlay(list: List<PlayRecord>): List<PlayRecord> {
        val one = LinkedHashMap<PlayKey, PlayRecord>(list.size)
        for (r in list) {
            val key = playKey(r)
            val held = one[key]
            if (held == null || r.listenedMs > held.listenedMs) one[key] = r
        }
        return one.values.toList()
    }
}

/** [record] with its credit widened from [lines], under the one rule: only by a credit naming it and more. */
internal fun widenRecord(record: PlayRecord, lines: Map<String, String>): PlayRecord {
    val wider = com.opentune.data.model.fullerArtist(record.artist, lines[record.videoId])
    return if (wider != null && wider != record.artist) record.copy(artist = wider) else record
}
