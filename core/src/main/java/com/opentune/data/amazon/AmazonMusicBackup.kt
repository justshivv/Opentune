package com.opentune.data.amazon

import com.opentune.data.DebugLog as Log
import com.opentune.data.spotify.PlaylistCsv
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.time.Instant
import java.util.zip.ZipInputStream

/**
 * The Amazon Music part of an Amazon "Request your data" download: the zip
 * named "Amazon Music.zip" and the CSVs in it. Read by header name, so the
 * columns can move, and by file name alone, so the folders ("Your Music
 * Library", "Your Listening Activity") can change too.
 *
 * Nothing personal in the archive is read: the account, profile, devices,
 * search history and year-in-review files are never opened.
 */
object AmazonMusicBackup {
    private const val TAG = "AmazonMusicBackup"

    /**
     * One song as Amazon names it. [artist] is null for a history row whose
     * ASIN isn't in the library, which the archive never names any other way.
     */
    data class Track(
        val title: String,
        val artist: String? = null,
        val album: String? = null,
        val durationMs: Long = 0,
        val asin: String? = null,
    )

    /** A listen: when it happened and how long it lasted. */
    data class Play(val track: Track, val playedAt: Long, val listenedMs: Long)

    data class Playlist(val name: String, val tracks: List<Track>, val createdAt: Long? = null)

    data class Backup(
        val history: List<Play> = emptyList(),
        val saved: List<Track> = emptyList(),
        val playlists: List<Playlist> = emptyList(),
        /** Artists followed, by name: the export has Amazon's ASINs, not YouTube's. */
        val artists: List<String> = emptyList(),
        val albums: List<String> = emptyList(),
        /** Amazon's own mixes, which the export names but never gives the songs of. */
        val onDemand: List<String> = emptyList(),
    ) {
        val isEmpty get() = history.isEmpty() && saved.isEmpty() && playlists.isEmpty() && artists.isEmpty()
    }

    private const val HISTORY = "listening history.csv"
    private const val SAVED = "saved music.csv"
    private const val PLAYLISTS = "playlists.csv"
    private const val METADATA = "playlist metadata.csv"
    private const val FOLLOWED = "followed artists and accounts.csv"
    private const val ON_DEMAND = "on-demand playlists.csv"
    private val WANTED = setOf(HISTORY, SAVED, PLAYLISTS, METADATA, FOLLOWED, ON_DEMAND)
    /**
     * How much of one file in the archive is read. An export's largest file is a few
     * megabytes; a zip can also name a stream that never ends, and reading it whole
     * would hold all of it in memory.
     */
    private const val MAX_FILE_BYTES = 16 * 1024 * 1024

    /** Reads the six files an import uses out of [zip], wherever they sit in it. */
    fun read(zip: InputStream): Backup {
        val texts = HashMap<String, String>()
        ZipInputStream(zip.buffered()).use { entries ->
            while (true) {
                val entry = entries.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = entry.name.substringAfterLast('/').lowercase()
                if (name !in WANTED || name in texts) continue
                val text = entryText(entries)
                if (text == null) {
                    Log.w(TAG, "\"$name\" is over ${MAX_FILE_BYTES / (1024 * 1024)} MB; left unread")
                    continue
                }
                texts[name] = text.removePrefix("\uFEFF")
            }
        }
        return build(texts)
    }

    /**
     * The entry under the stream as text, or null when it runs past [MAX_FILE_BYTES]:
     * reading stops at the end of the entry, so an archive that is only as big as it
     * says is never unpacked, and one that isn't can't fill the memory either.
     */
    private fun entryText(entries: ZipInputStream): String? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = entries.read(buffer)
            if (read < 0) break
            if (out.size() + read > MAX_FILE_BYTES) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray().decodeToString()
    }

    /** The backup from its file texts, keyed by file name; a file that isn't there is simply empty. */
    internal fun build(texts: Map<String, String>): Backup {
        val saved = parseSaved(texts[SAVED].orEmpty())
        val playlists = parsePlaylists(texts[PLAYLISTS].orEmpty(), texts[METADATA].orEmpty())
        val followed = parseFollowed(texts[FOLLOWED].orEmpty())
        val library = saved + playlists.flatMap { it.tracks }
        // A history row names the song and nothing else, so the library says who sings it.
        val byAsin = library.mapNotNull { t -> t.asin?.let { it to t } }.toMap()
        val byTitle = library.associateBy { key(it.title) }
        // A history row names its artist only by Amazon's id, which the library also carries.
        val singers = singersByArtistAsin(texts[SAVED].orEmpty())
        return Backup(
            history = parseHistory(texts[HISTORY].orEmpty()) { asin, artistAsin, title ->
                byAsin[asin] ?: byTitle[key(title)] ?: singers[artistAsin]?.let { Track(title, artist = it) }
            },
            saved = saved,
            playlists = playlists,
            artists = followed.first,
            albums = followed.second,
            onDemand = parseOnDemand(texts[ON_DEMAND].orEmpty()),
        )
    }

    /** A title as it finds itself: no case, punctuation or spacing to get in the way. */
    internal fun key(title: String): String = title.lowercase().filter { it.isLetterOrDigit() }

    /**
     * Who sings it, by Amazon's artist id: Saved Music names the artist and
     * carries the same id, and every other row by that id is by that artist.
     */
    private fun singersByArtistAsin(saved: String): Map<String, String> {
        val rows = table(saved)
        val id = rows.column("artist asin") ?: return emptyMap()
        val name = rows.column("artist name") ?: return emptyMap()
        val out = HashMap<String, String>()
        rows.rows.forEach { r ->
            val asin = r[id]
            val singer = r[name].clean() ?: return@forEach
            if (asin.isNotEmpty() && asin != "Not Available") out.putIfAbsent(asin, singer)
        }
        return out
    }

    internal fun parseHistory(text: String, fill: (asin: String, artistAsin: String, title: String) -> Track? = { _, _, _ -> null }): List<Play> {
        val rows = table(text)
        val asin = rows.column("asin")
        val artistAsin = rows.column("artist asin")
        val title = rows.column("product name") ?: return emptyList()
        val date = rows.column("date")
        val listened = rows.column("listen duration in milliseconds")
        val length = rows.column("track length in milliseconds")
        return rows.rows.mapNotNull { r ->
            val name = r[title].takeIf { it.isNotEmpty() && it != "Not Available" }?.repaired() ?: return@mapNotNull null
            val playedAt = millis(r[date]) ?: return@mapNotNull null
            val known = fill(r[asin], r[artistAsin], name)
            val lengthMs = r[length].toLongOrNull() ?: 0
            Play(
                track = (known ?: Track(name, asin = r[asin].ifEmpty { null })).copy(durationMs = lengthMs.takeIf { it > 0 } ?: known?.durationMs ?: 0),
                playedAt = playedAt,
                listenedMs = r[listened].toLongOrNull() ?: 0,
            )
        }
    }

    internal fun parseSaved(text: String): List<Track> {
        val rows = table(text)
        val title = rows.column("title") ?: return emptyList()
        val artist = rows.column("artist name")
        val album = rows.column("album name")
        val duration = rows.column("duration")
        val asin = rows.column("asin")
        val created = rows.column("creation date")
        return rows.rows
            .mapNotNull { r ->
                val name = r[title].takeIf { it.isNotEmpty() && it != "Not Available" }?.repaired() ?: return@mapNotNull null
                r to Track(
                    title = name,
                    artist = r[artist].clean(),
                    album = r[album].clean(),
                    // Whole seconds here, unlike history's milliseconds.
                    durationMs = r[duration].toLongOrNull()?.times(1000) ?: 0,
                    asin = r[asin].clean(),
                )
            }
            // Oldest first, so liking them in turn leaves the newest at the top of Liked.
            .sortedBy { (row, _) -> millis(row[created]) ?: 0 }
            .map { it.second }
    }

    internal fun parsePlaylists(text: String, metadata: String): List<Playlist> {
        val rows = table(text)
        val name = rows.column("playlist title") ?: return emptyList()
        val title = rows.column("track name") ?: return emptyList()
        val artist = rows.column("track artist name")
        val album = rows.column("track album name")
        val meta = table(metadata)
        val metaName = meta.column("playlist title")
        val metaDate = meta.column("creation date")
        // Versions of one playlist share its first creation date.
        val made: Map<String, Long> = if (metaName == null || metaDate == null) emptyMap() else
            meta.rows.mapNotNull { r -> millis(r[metaDate])?.let { r[metaName] to it } }
                .groupBy({ it.first }, { it.second })
                .mapValues { (_, dates) -> dates.min() }
        val out = LinkedHashMap<String, MutableList<Track>>()
        rows.rows.forEach { r ->
            val playlist = r[name].takeIf { it.isNotEmpty() } ?: return@forEach
            val song = r[title].takeIf { it.isNotEmpty() && it != "Not Available" }?.repaired() ?: return@forEach
            out.getOrPut(playlist) { mutableListOf() } += Track(
                title = song,
                artist = r[artist].clean(),
                album = r[album].clean(),
            )
        }
        return out.map { (playlist, tracks) ->
            Playlist(playlist, tracks.distinctBy { key(it.title) + "|" + key(it.artist.orEmpty()) }, made[playlist])
        }
    }

    /** Followed artists and albums by name; followed songs are the saved ones and come over there. */
    internal fun parseFollowed(text: String): Pair<List<String>, List<String>> {
        val rows = table(text)
        val type = rows.column("entity type") ?: return emptyList<String>() to emptyList()
        val product = rows.column("product name") ?: return emptyList<String>() to emptyList()
        val artists = mutableListOf<String>()
        val albums = mutableListOf<String>()
        rows.rows.forEach { r ->
            val name = r[product].takeIf { it.isNotEmpty() && it != "Not Available" }?.repaired() ?: return@forEach
            when (r[type].uppercase()) {
                "ARTIST", "CREATOR" -> if (name !in artists) artists += name
                "ALBUM" -> if (name !in albums) albums += name
            }
        }
        return artists to albums
    }

    /** Amazon's own mixes: names only, no songs in the export. */
    internal fun parseOnDemand(text: String): List<String> {
        val rows = table(text)
        val title = rows.column("title") ?: return emptyList()
        return rows.rows.map { it[title] }
            .filter { it.isNotEmpty() && it != "Not Available" && it != "NO_TITLE_FOUND" }
            .distinct()
    }

    /** One row, with a missing cell reading as empty and a cell past the end never throwing. */
    internal class Row(private val cells: List<String>) {
        operator fun get(column: Int?): String = column?.let { cells.getOrNull(it)?.trim().orEmpty() } ?: ""
    }

    /** A CSV with a header row; columns are found by their names, so their order doesn't matter. */
    internal class Table(header: List<String>, val rows: List<Row>) {
        private val at = header.mapIndexed { i, h -> h.trim().lowercase().removePrefix("\uFEFF") to i }.toMap()
        fun column(name: String): Int? = at[name]
    }

    internal fun table(text: String): Table {
        val rows = PlaylistCsv.rows(text)
        return Table(rows.firstOrNull().orEmpty(), rows.drop(1).map { Row(it) })
    }

    /** "Not Available" is Amazon's empty. */
    private fun String.clean(): String? = takeIf { it.isNotEmpty() && it != "Not Available" }?.repaired()

    /**
     * Some names in the export are UTF-8 bytes that were read back as Latin-1 —
     * "BeyoncÃ©" for "Beyoncé" — so put them back, when the bytes still read as text.
     */
    internal fun String.repaired(): String {
        if (none { it == 'Ã' || it == 'Â' || it == 'Å' } || any { it.code > 0xFF }) return this
        val fixed = String(toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        return if (fixed.contains('\uFFFD')) this else fixed
    }

    /** An ISO instant in milliseconds; null when it reads as nothing. */
    private fun millis(text: String): Long? = runCatching { Instant.parse(text).toEpochMilli() }.getOrNull()
}
