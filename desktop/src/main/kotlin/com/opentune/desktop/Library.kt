package com.opentune.desktop

import com.opentune.data.model.Song
import com.opentune.data.connect.CTrack
import com.opentune.data.connect.LibrarySync
import com.opentune.data.connect.SyncEntry
import com.opentune.data.connect.SyncIndex
import com.opentune.data.connect.SyncPart
import java.io.File
import kotlin.math.abs
import java.sql.Connection
import java.sql.DriverManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Liked songs, your playlists, every song played and the volume, kept in an
 * SQLite database in the user's own folder: ~/.opentune/library.db. Each
 * change is one transaction, so a crash mid-write never leaves it half
 * saved, and the full play history is kept rather than the last few.
 *
 * The library the desktop app kept before, ~/.opentune/desktop.json, is
 * read into it once and then kept as desktop.json.imported.
 */
object Library : com.opentune.data.connect.ConnectLibrary {
    @Serializable
    data class Saved(
        val id: String,
        val title: String,
        val artist: String,
        val cover: String? = null,
        val length: String? = null,
        val album: String? = null,
        val albumId: String? = null,
        val artistId: String? = null,
    ) {
        fun toSong() = Song(id, title, artist, cover, length, artistId = artistId, albumId = albumId, albumName = album)
    }

    @Serializable
    data class Playlist(
        val id: String,
        val name: String,
        val songs: List<Saved> = emptyList(),
        /** The folder it's kept in. A folder exists while a playlist is in it. */
        val folder: String? = null,
        val createdAt: Long = 0,
        val modifiedAt: Long = 0,
        /** When the name or folder was last chosen, so the later choice wins between devices. */
        val placedAt: Long = 0,
    ) {
        /** Up to four different covers, for the playlist's tile. */
        val covers: List<String> get() = songs.mapNotNull { it.cover }.distinct().take(4)
    }

    /** The old JSON file's shape, for reading it in once. */
    @Serializable
    private data class Legacy(
        val liked: List<Saved> = emptyList(),
        val recent: List<Saved> = emptyList(),
        val volume: Double = 0.8,
        val playlists: List<Playlist> = emptyList(),
    )

    /** How many recent songs the pages list; the history itself keeps every play. */
    private const val RECENT = 50
    private val json = Json { ignoreUnknownKeys = true }
    private var legacy = File(System.getProperty("user.home"), ".opentune/desktop.json")
    private var db: Connection = open(legacy)

    private val _liked = MutableStateFlow<List<Song>>(emptyList())
    val liked: StateFlow<List<Song>> = _liked.asStateFlow()
    private val _recent = MutableStateFlow<List<Song>>(emptyList())
    val recent: StateFlow<List<Song>> = _recent.asStateFlow()
    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists: StateFlow<List<Playlist>> = _playlists.asStateFlow()
    @Volatile private var volume = 0.8

    init { publish() }

    /** For tests: keeps the library beside [at] (the old JSON file's place) instead. */
    internal fun useFile(at: File) {
        settle()
        synchronized(this) {
            runCatching { db.close() }
            legacy = at
            db = open(at)
            publish()
        }
    }

    /** Plays being saved, one at a time and in order, off the window's thread. */
    private val plays = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "library-plays").apply { isDaemon = true } }

    /** Waits for the plays already recorded to be saved. Not from [plays]' own thread. */
    internal fun settle() {
        runCatching { plays.submit {}.get() }
    }

    fun isLiked(id: String) = _liked.value.any { it.videoId == id }

    fun setLiked(song: Song, liked: Boolean) {
        write {
            if (liked) {
                keep(song.saved())
                exec("INSERT OR REPLACE INTO liked(id, at) VALUES (?, ?)", song.videoId, System.currentTimeMillis())
                mark("l/${song.videoId}", gone = false)
            } else {
                exec("DELETE FROM liked WHERE id = ?", song.videoId)
                mark("l/${song.videoId}", gone = true)
            }
        }
        // Signed in, the like reaches YouTube Music too, as on the phone and the web player, and
        // shows in the account's Liked songs at once.
        AccountLibrary.sendLike(song, liked)
    }

    /**
     * Records a play: saved in the background, then the song moved to the front of [recent]. Each
     * song start did this on the window's thread and read the whole library back, liked songs,
     * playlists and the recent list from every play; with a big library that was a stall each time.
     * Returns the play's time, which [heard] finds it by.
     */
    fun played(song: Song): Long {
        val at = System.currentTimeMillis()
        plays.execute { record(song, at) }
        return at
    }

    /** How much of the play of [id] at [at] was heard, saved once the listen ends (see reco.Recommender). */
    fun heard(id: String, at: Long, ms: Long) {
        plays.execute { saveHeard(id, at, ms) }
    }

    @Synchronized
    private fun saveHeard(id: String, at: Long, ms: Long) {
        runCatching { db.exec("UPDATE plays SET heard = ? WHERE id = ? AND at = ?", ms, id, at) }
            .onFailure { System.err.println("Library: couldn't save how much was heard: $it") }
    }

    @Synchronized
    private fun record(song: Song, at: Long) {
        runCatching {
            db.autoCommit = false
            try {
                db.keep(song.saved())
                db.exec("INSERT INTO plays(id, at) VALUES (?, ?)", song.videoId, at)
                db.commit()
            } catch (e: Exception) {
                db.rollback()
                throw e
            } finally {
                db.autoCommit = true
            }
            // Only what changed: the song as saved now (details it lacked kept from before), at the front.
            val now = db.query("SELECT $SONG FROM songs s WHERE s.id = ?", song.videoId, row = ::song).firstOrNull() ?: return
            _recent.value = (listOf(now) + _recent.value.filter { it.videoId != now.videoId }).take(RECENT)
            if (_liked.value.any { it.videoId == now.videoId && it != now }) {
                _liked.value = _liked.value.map { if (it.videoId == now.videoId) now else it }
            }
            val saved = now.saved()
            if (_playlists.value.any { p -> p.songs.any { it.id == saved.id && it != saved } }) {
                _playlists.value = _playlists.value.map { p -> if (p.songs.none { it.id == saved.id }) p else p.copy(songs = p.songs.map { if (it.id == saved.id) saved else it }) }
            }
        }.onFailure { System.err.println("Library: couldn't save a play: $it") }
    }

    /** A new, empty playlist; its id is returned. */
    fun createPlaylist(name: String): String {
        val id = "pl-" + java.util.UUID.randomUUID().toString().take(8)
        write {
            val next = query("SELECT COALESCE(MAX(position), -1) + 1 FROM playlists") { it.getInt(1) }.first()
            val now = System.currentTimeMillis()
            exec("INSERT INTO playlists(id, name, position, created_at, modified_at) VALUES (?, ?, ?, ?, ?)", id, name.trim().ifEmpty { "New playlist" }, next, now, now)
        }
        return id
    }

    fun renamePlaylist(id: String, name: String) {
        val clean = name.trim().takeIf { it.isNotEmpty() } ?: return
        val now = System.currentTimeMillis()
        write { exec("UPDATE playlists SET name = ?, modified_at = ?, placed_at = ? WHERE id = ?", clean, now, now, id) }
    }

    /** Puts the playlist in the folder [name]; a blank name takes it out. */
    fun movePlaylist(id: String, name: String) = write { exec("UPDATE playlists SET folder = NULLIF(?, ''), placed_at = ? WHERE id = ?", name.trim(), System.currentTimeMillis(), id) }

    fun deletePlaylist(id: String) = write {
        exec("DELETE FROM playlist_songs WHERE playlist = ?", id)
        exec("DELETE FROM playlists WHERE id = ?", id)
        mark("p/$id", gone = true)
    }

    /** Adds [song] at the end, unless it's already there. */
    fun addToPlaylist(id: String, song: Song) = write {
        val there = query("SELECT 1 FROM playlist_songs WHERE playlist = ? AND id = ?", id, song.videoId) { 1 }.isNotEmpty()
        if (!there) {
            keep(song.saved())
            val next = query("SELECT COALESCE(MAX(position), -1) + 1 FROM playlist_songs WHERE playlist = ?", id) { it.getInt(1) }.first()
            exec("INSERT INTO playlist_songs(playlist, position, id) VALUES (?, ?, ?)", id, next, song.videoId)
            mark("s/$id/${song.videoId}", gone = false)
            exec("UPDATE playlists SET modified_at = ? WHERE id = ?", System.currentTimeMillis(), id)
        }
    }

    fun removeFromPlaylist(id: String, videoId: String) = write {
        exec("DELETE FROM playlist_songs WHERE playlist = ? AND id = ?", id, videoId)
        mark("s/$id/$videoId", gone = true)
        exec("UPDATE playlists SET modified_at = ? WHERE id = ?", System.currentTimeMillis(), id)
    }

    /**
     * Every play, newest first, as the phone's history keeps them, for the
     * stats, mixes and speed dial the shared code makes from it. At most
     * [limit], read fresh each time.
     */
    fun history(limit: Int = 10_000): List<com.opentune.data.history.PlayRecord> {
        // The plays just recorded included.
        settle()
        return synchronized(this) { readHistory(limit) }
    }

    private fun readHistory(limit: Int): List<com.opentune.data.history.PlayRecord> = runCatching {
        db.query(
            "SELECT s.id, s.title, s.artist, s.cover, s.length, p.at, COALESCE(p.heard, 0) FROM plays p JOIN songs s ON s.id = p.id ORDER BY p.at DESC, p.rowid DESC LIMIT ?",
            limit,
        ) { r ->
            com.opentune.data.history.PlayRecord(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), playedAt = r.getLong(6), listenedMs = r.getLong(7))
        }
    }.getOrDefault(emptyList())

    fun volume(): Double = volume
    /** Keeps the volume. Nothing on the pages changes with it, so the library isn't read back afterwards. */
    @Synchronized
    fun setVolume(v: Double) {
        volume = v
        runCatching { db.exec("INSERT OR REPLACE INTO settings(key, value) VALUES ('volume', ?)", v.toString()) }
            .onFailure { System.err.println("Library: couldn't save the volume: $it") }
    }

    // ---- Sync between devices (see LibrarySync) -------------------------------------

    private fun hashOf(p: Playlist) = LibrarySync.hash(listOf(p.name, p.folder.orEmpty()) + p.songs.map { it.id }.filter(LibrarySync::isShared).sorted())

    private fun chunks(songs: List<Saved>) = songs.filter { LibrarySync.isShared(it.id) }
        .map { CTrack(it.id, it.title, it.artist, it.cover, it.length, it.album) }.chunked(LibrarySync.CHUNK)

    /** A removal is always noted; an addition only over an earlier removal. */
    private fun Connection.mark(key: String, gone: Boolean) {
        val now = System.currentTimeMillis()
        if (gone) exec("INSERT OR REPLACE INTO marks(key, at) VALUES (?, ?)", key, -now) else exec("UPDATE marks SET at = ? WHERE key = ?", now, key)
    }

    @Synchronized
    private fun marks(): Map<String, Long> = db.query("SELECT key, at FROM marks") { it.getString(1) to it.getLong(2) }.toMap()

    /** The other device's removals (and later re-additions): the later word on each wins. */
    private fun take(theirs: Map<String, Long>) {
        val mine = marks()
        val newer = theirs.filter { (key, at) -> abs(at) > abs(mine[key] ?: 0) }
        if (newer.isEmpty()) return
        write {
            newer.forEach { (key, at) ->
                exec("INSERT OR REPLACE INTO marks(key, at) VALUES (?, ?)", key, at)
                if (at > 0) return@forEach
                val parts = key.split('/')
                when {
                    parts[0] == "l" && parts.size == 2 -> exec("DELETE FROM liked WHERE id = ?", parts[1])
                    parts[0] == "s" && parts.size == 3 -> exec("DELETE FROM playlist_songs WHERE playlist = ? AND id = ?", parts[1], parts[2])
                    parts[0] == "p" && parts.size == 2 -> {
                        exec("DELETE FROM playlist_songs WHERE playlist = ?", parts[1])
                        exec("DELETE FROM playlists WHERE id = ?", parts[1])
                    }
                }
            }
        }
    }

    override fun index() = SyncIndex(
        LibrarySync.likeHashes(_liked.value.map { it.videoId }),
        _playlists.value.map { SyncEntry(it.id, it.name, hashOf(it)) },
        LibrarySync.hash(marks()),
    )

    override fun answer(theirs: SyncIndex): List<SyncPart> {
        val mine = _playlists.value.mapTo(HashSet()) { it.id }
        val parts = mutableListOf<SyncPart>()
        // Removals go first, so what follows isn't added back over one.
        val marks = marks()
        if (marks.isNotEmpty() && LibrarySync.hash(marks) != theirs.marks) {
            marks.entries.sortedBy { it.key }.chunked(300).forEach { chunk -> parts += SyncPart(marks = chunk.associate { it.key to it.value }) }
        }
        for (p in _playlists.value) {
            var id = p.id
            var match = theirs.lists.firstOrNull { it.id == id }
            if (match == null) {
                match = theirs.lists.firstOrNull { it.id !in mine && LibrarySync.key(it.name) == LibrarySync.key(p.name) }
                // The same playlist made on each: both settle on one id, so a rename follows.
                val other = match?.id
                if (other != null && other < id && _playlists.value.none { it.id == other }) {
                    write {
                        exec("UPDATE playlists SET id = ? WHERE id = ?", other, p.id)
                        exec("UPDATE playlist_songs SET playlist = ? WHERE playlist = ?", other, p.id)
                    }
                    id = other
                }
            }
            if (match?.hash == hashOf(p)) continue
            chunks(p.songs).ifEmpty { listOf(emptyList()) }.forEach {
                parts += SyncPart(id, p.name, p.folder, p.placedAt, p.createdAt, p.modifiedAt, it)
            }
        }
        val hashes = LibrarySync.likeHashes(_liked.value.map { it.videoId })
        val missing = _liked.value.filter { val b = LibrarySync.bucket(it.videoId); hashes[b] != theirs.likes[b] }.map { it.saved() }
        chunks(missing).forEach { parts += SyncPart(songs = it) }
        return parts
    }

    override fun merge(part: SyncPart) {
        if (part.marks.isNotEmpty()) return take(part.marks)
        val id = part.id
        val gone = marks().filterValues { it < 0 }.keys
        if (id != null && "p/$id" in gone) return
        val songs = part.songs.filter { LibrarySync.isShared(it.id) && (if (id == null) "l/${it.id}" else "s/$id/${it.id}") !in gone }.distinctBy { it.id }
        if (id == null) {
            val have = _liked.value.mapTo(HashSet()) { it.videoId }
            val new = songs.filter { it.id !in have }
            if (new.isEmpty()) return
            val now = System.currentTimeMillis()
            write {
                new.forEachIndexed { i, t ->
                    keep(Saved(t.id, t.title, t.artist, t.thumb, t.length, t.album))
                    exec("INSERT OR IGNORE INTO liked(id, at) VALUES (?, ?)", t.id, now - i)
                }
            }
            return
        }
        if (part.name.isBlank()) return
        val there = _playlists.value.firstOrNull { it.id == id } ?: _playlists.value.firstOrNull { LibrarySync.key(it.name) == LibrarySync.key(part.name) }
        val have = there?.songs?.mapTo(HashSet()) { it.id } ?: HashSet()
        val new = songs.filter { it.id !in have && "s/${there?.id ?: id}/${it.id}" !in gone }
        // The later choice of name and folder; a tie goes the same way on both devices.
        val take = there != null && compareValuesBy(
            Triple(part.placedAt, part.folder.orEmpty(), part.name), Triple(there.placedAt, there.folder.orEmpty(), there.name),
            { it.first }, { it.second }, { it.third },
        ) > 0
        val newer = there != null && part.modifiedAt > there.modifiedAt
        if (there != null && new.isEmpty() && !take && !newer) return
        write {
            val list = there?.id ?: id
            if (there == null) {
                val next = query("SELECT COALESCE(MAX(position), -1) + 1 FROM playlists") { it.getInt(1) }.first()
                exec(
                    "INSERT INTO playlists(id, name, position, folder, created_at, modified_at, placed_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    list, part.name, next, part.folder, part.createdAt, part.modifiedAt, part.placedAt,
                )
            }
            if (take) exec("UPDATE playlists SET name = ?, folder = ?, placed_at = ? WHERE id = ?", part.name, part.folder, part.placedAt, list)
            if (newer) exec("UPDATE playlists SET modified_at = ? WHERE id = ?", part.modifiedAt, list)
            var at = query("SELECT COALESCE(MAX(position), -1) + 1 FROM playlist_songs WHERE playlist = ?", list) { it.getInt(1) }.first()
            new.forEach { t ->
                keep(Saved(t.id, t.title, t.artist, t.thumb, t.length, t.album))
                exec("INSERT INTO playlist_songs(playlist, position, id) VALUES (?, ?, ?)", list, at++, t.id)
            }
        }
    }

    private fun Song.saved() = Saved(videoId, title, artist, thumbnailUrl, durationText, albumName?.takeIf { it.isNotBlank() }, albumId, artistId)

    // ---- The database -------------------------------------------------------------

    /** Runs [change] as one transaction, then shows the result. A failed write leaves the library as it was. */
    @Synchronized
    private fun write(change: Connection.() -> Unit) {
        runCatching {
            db.autoCommit = false
            try {
                db.change()
                db.commit()
            } catch (e: Exception) {
                db.rollback()
                throw e
            } finally {
                db.autoCommit = true
            }
        }.onFailure { System.err.println("Library: couldn't save: $it") }
        publish()
    }

    /**
     * Every song's details, once, however many lists it's on. Saved again from somewhere that knows
     * less (no album, say), it keeps what was known before rather than losing it.
     */
    private fun Connection.keep(s: Saved) =
        exec(
            "INSERT INTO songs(id, title, artist, cover, length, album, album_id, artist_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT(id) DO UPDATE SET title = excluded.title, artist = excluded.artist, cover = COALESCE(excluded.cover, cover), " +
                "length = COALESCE(excluded.length, length), album = COALESCE(excluded.album, album), " +
                "album_id = COALESCE(excluded.album_id, album_id), artist_id = COALESCE(excluded.artist_id, artist_id)",
            s.id, s.title, s.artist, s.cover, s.length, s.album, s.albumId, s.artistId,
        )

    /** The columns a song is read back from, in [song]'s order. */
    private const val SONG = "s.id, s.title, s.artist, s.cover, s.length, s.album, s.album_id, s.artist_id"

    @Synchronized
    private fun publish() {
        runCatching {
            _liked.value = db.query("SELECT $SONG FROM liked l JOIN songs s ON s.id = l.id ORDER BY l.at DESC, l.rowid DESC", row = ::song)
            _recent.value = db.query(
                "SELECT $SONG FROM (SELECT id, MAX(rowid) AS last FROM plays GROUP BY id) p " +
                    "JOIN songs s ON s.id = p.id ORDER BY p.last DESC LIMIT $RECENT",
                row = ::song,
            )
            val lists = db.query("SELECT id, name, folder, created_at, modified_at, placed_at FROM playlists ORDER BY position") {
                Playlist(it.getString(1), it.getString(2), folder = it.getString(3), createdAt = it.getLong(4), modifiedAt = it.getLong(5), placedAt = it.getLong(6))
            }
            _playlists.value = lists.map { p ->
                p.copy(
                    songs =
                    db.query(
                        "SELECT $SONG FROM playlist_songs p JOIN songs s ON s.id = p.id WHERE p.playlist = ? ORDER BY p.position",
                        p.id,
                    ) { r -> Saved(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getString(7), r.getString(8)) },
                )
            }
            volume = db.query("SELECT value FROM settings WHERE key = 'volume'") { it.getString(1).toDoubleOrNull() }.firstOrNull() ?: 0.8
        }.onFailure { System.err.println("Library: couldn't read: $it") }
    }

    private fun song(r: java.sql.ResultSet) =
        Song(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), artistId = r.getString(8), albumId = r.getString(7), albumName = r.getString(6))

    private fun open(legacyFile: File): Connection {
        val folder = legacyFile.absoluteFile.parentFile.apply { mkdirs() }
        val c = DriverManager.getConnection("jdbc:sqlite:" + File(folder, "library.db").absolutePath)
        c.createStatement().use { st ->
            st.executeUpdate("PRAGMA journal_mode = WAL")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS songs(id TEXT PRIMARY KEY, title TEXT NOT NULL, artist TEXT NOT NULL, cover TEXT, length TEXT)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS liked(id TEXT PRIMARY KEY, at INTEGER NOT NULL)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS plays(id TEXT NOT NULL, at INTEGER NOT NULL)")
            st.executeUpdate("CREATE INDEX IF NOT EXISTS plays_by_id ON plays(id)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS playlists(id TEXT PRIMARY KEY, name TEXT NOT NULL, position INTEGER NOT NULL)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS playlist_songs(playlist TEXT NOT NULL, position INTEGER NOT NULL, id TEXT NOT NULL)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS settings(key TEXT PRIMARY KEY, value TEXT)")
            st.executeUpdate("CREATE TABLE IF NOT EXISTS marks(key TEXT PRIMARY KEY, at INTEGER NOT NULL)")
        }
        // What a library from before these were kept lacks: each song's album and its artist's page.
        val have = c.createStatement().use { st -> st.executeQuery("PRAGMA table_info(songs)").use { r -> buildSet { while (r.next()) add(r.getString("name")) } } }
        c.createStatement().use { st ->
            listOf("album", "album_id", "artist_id").filter { it !in have }.forEach { st.executeUpdate("ALTER TABLE songs ADD COLUMN $it TEXT") }
        }
        // How much of each play was heard, from when the desktop learned from it; null before.
        val playColumns = c.createStatement().use { st -> st.executeQuery("PRAGMA table_info(plays)").use { r -> buildSet { while (r.next()) add(r.getString("name")) } } }
        if ("heard" !in playColumns) c.createStatement().use { st -> st.executeUpdate("ALTER TABLE plays ADD COLUMN heard INTEGER") }
        // Folders and dates for playlists.
        val listColumns = c.createStatement().use { st -> st.executeQuery("PRAGMA table_info(playlists)").use { r -> buildSet { while (r.next()) add(r.getString("name")) } } }
        c.createStatement().use { st ->
            listOf("folder TEXT", "created_at INTEGER", "modified_at INTEGER", "placed_at INTEGER").filter { it.substringBefore(' ') !in listColumns }
                .forEach { st.executeUpdate("ALTER TABLE playlists ADD COLUMN $it") }
        }
        importLegacy(c, legacyFile)
        return c
    }

    /** The old JSON library, read in once; the file is kept aside, not deleted. */
    private fun importLegacy(c: Connection, file: File) {
        if (!file.isFile) return
        val old = runCatching { json.decodeFromString(Legacy.serializer(), file.readText()) }.getOrNull() ?: return
        c.autoCommit = false
        try {
            val now = System.currentTimeMillis()
            fun keep(s: Saved) = c.exec("INSERT OR REPLACE INTO songs(id, title, artist, cover, length) VALUES (?, ?, ?, ?, ?)", s.id, s.title, s.artist, s.cover, s.length)
            // Newest first in the file: given falling times so the order holds.
            old.liked.forEachIndexed { i, s -> keep(s); c.exec("INSERT OR IGNORE INTO liked(id, at) VALUES (?, ?)", s.id, now - i) }
            old.recent.asReversed().forEachIndexed { i, s -> keep(s); c.exec("INSERT INTO plays(id, at) VALUES (?, ?)", s.id, now - old.recent.size + i) }
            old.playlists.forEachIndexed { at, p ->
                c.exec("INSERT OR IGNORE INTO playlists(id, name, position) VALUES (?, ?, ?)", p.id, p.name, at)
                p.songs.forEachIndexed { i, s -> keep(s); c.exec("INSERT INTO playlist_songs(playlist, position, id) VALUES (?, ?, ?)", p.id, i, s.id) }
            }
            c.exec("INSERT OR REPLACE INTO settings(key, value) VALUES ('volume', ?)", old.volume.toString())
            c.commit()
            file.renameTo(File(file.parentFile, file.name + ".imported"))
        } catch (e: Exception) {
            c.rollback()
            System.err.println("Library: couldn't read the old library in: $e")
        } finally {
            c.autoCommit = true
        }
    }

    private fun Connection.exec(sql: String, vararg args: Any?) {
        prepareStatement(sql).use { st ->
            args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.executeUpdate()
        }
    }

    private fun <T> Connection.query(sql: String, vararg args: Any?, row: (java.sql.ResultSet) -> T): List<T> =
        prepareStatement(sql).use { st ->
            args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.executeQuery().use { r -> buildList { while (r.next()) add(row(r)) } }
        }
}
