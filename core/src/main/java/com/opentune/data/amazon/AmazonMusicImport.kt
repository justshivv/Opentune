package com.opentune.data.amazon

import android.content.Context
import android.net.Uri
import com.opentune.data.DebugLog as Log
import com.opentune.data.MusicRepository
import com.opentune.data.history.History
import com.opentune.data.history.PlayRecord
import com.opentune.data.library.LibraryStore
import com.opentune.data.library.SongNames
import com.opentune.data.library.sameArtist
import com.opentune.data.model.SearchFilter
import com.opentune.data.model.SearchResult
import com.opentune.data.model.Song
import com.opentune.data.releases.NewReleases
import com.opentune.data.spotify.PlaylistImport
import com.opentune.data.spotify.Spotify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Brings an Amazon Music "Request your data" archive over: the playlists,
 * liked songs, followed artists and listening history in it, each song found
 * on YouTube Music by its name and the artist who sings it — and, for a saved
 * song Amazon names no singer for, by its length when Amazon gives one. A
 * playlist row carries no length in the export, so one with no singer is
 * matched by title alone, while a play with nobody named waits on the review
 * list rather than take a slowed or covered take of it. A playlist already
 * kept in step with Spotify is left whole, since its songs follow Spotify
 * rather than an import. Runs on its own scope, so leaving the page doesn't
 * stop it; progress is a flow so the page can show where it is.
 */
object AmazonMusicImport {
    private const val TAG = "AmazonMusicImport"
    private const val PARALLEL = 4

    /** What an import brought over, and what Amazon had that YouTube Music didn't. */
    data class Summary(
        /** Playlists brought over: Amazon's, minus the ones kept in step with Spotify. */
        val playlists: Int = 0,
        /** Songs the playlists actually took, not the songs found for them. */
        val playlistSongs: Int = 0,
        val playlistMissed: Int = 0,
        /** Playlists left whole because they follow Spotify, which refuses what an import offers. */
        val playlistsSkipped: Int = 0,
        val likes: Int = 0,
        val likesMissed: Int = 0,
        val artists: Int = 0,
        val artistsMissed: Int = 0,
        val plays: Int = 0,
        val playsMissed: Int = 0,
        /** Older plays the 10,000-row history cap dropped to make room for this import. */
        val playsTrimmed: Int = 0,
        val albums: Int = 0,
        val mixes: Int = 0,
        /** Songs left alone because a one-word title on its own can't be searched for. */
        val skipped: Int = 0,
        /** What YouTube Music didn't have, as "Title — Artist", in the order they were looked up. */
        val missed: List<String> = emptyList(),
    )

    data class Progress(
        /** What's being read now: "Liked songs", "Playlists", "Listening history". */
        val phase: String,
        val done: Int = 0,
        val total: Int = 0,
        val found: Int = 0,
        val finished: Boolean = false,
        val summary: Summary? = null,
        val error: String? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()

    val running get() = job?.isActive == true

    fun dismiss() {
        if (!running) _progress.value = null
    }

    fun cancel() = job?.cancel()

    /** Reads the archive at [uri] and brings in what it holds. */
    fun start(context: Context, uri: Uri) {
        if (running) return
        val app = context.applicationContext
        _progress.value = Progress("Reading your backup")
        job = scope.launch {
            try {
                val backup = withContext(Dispatchers.IO) {
                    app.contentResolver.openInputStream(uri)?.use { AmazonMusicBackup.read(it) }
                } ?: run {
                    _progress.value = Progress("Reading your backup", finished = true, error = "Couldn't open that file")
                    return@launch
                }
                if (backup.isEmpty) {
                    _progress.value = Progress("Reading your backup", finished = true, error = "No Amazon Music library in that file. Pick the \"Amazon Music.zip\" from the request.")
                    return@launch
                }
                run(app, backup)
            } catch (e: CancellationException) {
                _progress.value = _progress.value?.copy(finished = true, error = "Cancelled")
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "import failed", e)
                _progress.value = _progress.value?.copy(finished = true, error = e.message ?: "Import failed")
            }
        }
    }

    /**
     * Each song is looked up once per import, and only when no import before it
     * settled it: [book] keeps what those runs found, or found nothing of, so a
     * repeat import reads last run's answers instead of asking a search that
     * doesn't answer the same way twice.
     *
     * A search that failed — no network, a timeout — settled nothing, and says
     * nothing about whether the song is there: keeping it as a miss would drop
     * its plays for good, so only an answer is kept and a failure is asked
     * again by the next import.
     */
    internal class Finder(
        private val book: AmazonMusicMatches.Book,
        private val reask: Set<String> = emptySet(),
        private val look: suspend (AmazonMusicBackup.Track) -> Song?,
    ) {
        private val songs = HashMap<String, Song?>()
        /** Songs this run couldn't ask about, so nothing is known of them yet. */
        private val failed = HashSet<String>()
        /** Misses an older import kept without knowing its search had answered, asked about again now. */
        private val reasked = HashSet<String>()
        /** Of those, the ones this run found: the plays behind them come back with them. */
        private val recovered = HashSet<String>()
        private val gate = Semaphore(PARALLEL)

        suspend fun find(track: AmazonMusicBackup.Track): Song? {
            val key = AmazonMusicMatches.keyOf(track.title, track.artist)
            synchronized(songs) { if (key in songs) return songs[key] }
            // Settled by an earlier import: read that rather than search for it again.
            if (book.has(key)) {
                val kept = book[key]
                synchronized(songs) { songs[key] = kept }
                return kept
            }
            val again = key in reask
            val answer = gate.withPermit {
                runCatching { look(track) }
                    .onFailure {
                        if (it is CancellationException) throw it
                        // No title or artist in the log: the review list says which songs these were.
                        Log.w(TAG, "couldn't ask the search about a song", it)
                    }
            }
            val song = answer.getOrNull()
            synchronized(songs) {
                songs[key] = song
                // Only what the search answered is kept: a failed one is asked again next import.
                if (answer.isSuccess) {
                    book.put(key, song)
                    if (again) {
                        reasked += key
                        if (song != null) recovered += key
                    }
                } else {
                    failed += key
                }
            }
            return song
        }

        /** How many misses an older import kept this run asked about again. */
        internal fun reaskedCount(): Int = synchronized(songs) { reasked.size }

        /** The ones of those the search found, whose plays come back with them. */
        internal fun recovered(): Set<String> = synchronized(songs) { recovered.toSet() }

        /** True when asking about [track] failed, so the song is neither found nor missing. */
        internal fun unasked(track: AmazonMusicBackup.Track): Boolean =
            synchronized(songs) { AmazonMusicMatches.keyOf(track.title, track.artist) in failed }

        /** How many songs this run couldn't ask about. */
        internal fun unaskedCount(): Int = synchronized(songs) { failed.size }
    }

    /**
     * The YouTube Music song for an Amazon track. With no artist named, only a
     * song of that title and Amazon's length will do when the track has a
     * length, so a cover or a live take isn't taken for it; when Amazon didn't
     * record a length either (a playlist row), only a song of exactly that name.
     */
    private suspend fun match(track: AmazonMusicBackup.Track): Song? {
        val singerless = track.artist.isNullOrBlank()
        suspend fun look(title: String) = PlaylistImport.match(
            Spotify.Track(title, listOfNotNull(track.artist), track.album, track.durationMs),
            exactLength = singerless && track.durationMs > 0,
            titleOnly = singerless && track.durationMs <= 0,
        )?.takeIf { sungBy(track, it) }
        look(track.title)?.let { return it }
        // Amazon hangs more on a title than the label — "[Explicit]", "(Remix)", "(from …)",
        // "(Album Version (Edited))" — so look again with everything bracketed taken off.
        val plain = PlaylistImport.plainTitle(track.title)
        return if (plain.isNotEmpty() && plain != track.title) look(plain) else null
    }

    /**
     * True when the song found is sung by an act Amazon names too. A cover, a
     * karaoke take or a tribute under another act's name would play the wrong
     * thing, so it is passed over and the row waits on the review list instead.
     * Only a clearly different act is turned away: another spelling of the same
     * one — a featuring Amazon hung on the artist, a duet named by one of its
     * names, "P!nk" for "Pink" — is kept.
     */
    internal fun sungBy(track: AmazonMusicBackup.Track, song: Song): Boolean {
        val amazon = track.artist
        if (amazon.isNullOrBlank()) return true
        return sameArtist(amazon, song.artist)
    }

    /**
     * A title of one word with nobody named to go with it — "Fantasy", "Toxicity"
     * — finds covers and karaoke on YouTube Music's search, never the song, so
     * it is left alone rather than guessed at.
     */
    internal fun searchable(track: AmazonMusicBackup.Track): Boolean =
        !track.artist.isNullOrBlank() || track.title.trim().contains(' ')

    /**
     * A play whose artist Amazon didn't name has only its title and its length to
     * go on, and a slowed, covered or karaoke take of the song passes for both —
     * "Just Give Me A Reason (Slowed)" took a cover of exactly that length. So such
     * a row is looked up for no one and waits on the review list instead.
     */
    internal fun waitsForReview(track: AmazonMusicBackup.Track): Boolean =
        track.artist.isNullOrBlank()

    private suspend fun run(app: Context, backup: AmazonMusicBackup.Backup) {
        // What earlier imports settled, read instead of searched for.
        AmazonMusicMatches.init(app)
        val finder = Finder(AmazonMusicMatches.current(), AmazonMusicMatches.reask()) { match(it) }
        // The songs too thin to search for, by the same key the misses are kept under.
        fun keyOf(track: AmazonMusicBackup.Track) = AmazonMusicMatches.keyOf(track.title, track.artist)
        val skipped = LinkedHashSet<String>()
        fun skip(track: AmazonMusicBackup.Track): Boolean {
            if (searchable(track)) return false
            skipped += keyOf(track)
            return true
        }
        var summary = Summary(albums = backup.albums.size, mixes = backup.onDemand.size)
        // A song looked up once for several lists is reported once, keeping every list it was in
        // so a song picked for it by hand later lands in all of them.
        val missed = LinkedHashMap<String, AmazonMusicUnmatched.Item>()
        fun noteMiss(
            track: AmazonMusicBackup.Track,
            liked: Boolean = false,
            playlist: String? = null,
            play: AmazonMusicBackup.Play? = null,
        ) {
            val key = AmazonMusicMatches.keyOf(track.title, track.artist)
            // Named in the page's list, not in the log: which songs missed is the user's, not a
            // log line's, and a full backup would fill it with hundreds of titles.
            val item = missed[key] ?: AmazonMusicUnmatched.Item(
                title = track.title,
                artist = track.artist,
                album = track.album,
                durationMs = track.durationMs,
            )
            missed[key] = item.copy(
                liked = item.liked || liked,
                playlists = item.playlists + listOfNotNull(playlist).filterNot { it in item.playlists },
                plays = item.plays + listOfNotNull(play?.let { AmazonMusicUnmatched.Play(it.playedAt, it.listenedMs) }),
            )
        }

        // Who sings it, by name: 49 lookups, no songs involved.
        val followed = mutableListOf<String>()
        var artistsMissed = 0
        _progress.value = Progress("Followed artists", total = backup.artists.size)
        var index = 0
        for (name in backup.artists) {
            val id = runCatching { artistId(name) }.getOrNull()
            if (id != null) {
                runCatching { NewReleases.follow(app, id, name, null) }
                followed += name
            } else {
                artistsMissed++
            }
            index++
            _progress.update { it?.copy(done = index, found = followed.size) }
        }
        summary = summary.copy(artists = followed.size, artistsMissed = artistsMissed)
        Log.d(TAG, "artists: ${followed.size} of ${backup.artists.size}")

        // Liked songs: Amazon's Saved Music. One already liked under its name is
        // left alone before it's even looked up, so a repeat import changes nothing.
        val likes = mutableListOf<Song>()
        var likesMissed = 0
        var likesKnown = 0
        val known = SongNames(LibraryStore.liked.value)
        _progress.value = Progress("Liked songs", total = backup.saved.size)
        index = 0
        for (track in backup.saved) {
            if (!skip(track)) {
                if (known.holds(track.title, track.artist.orEmpty())) {
                    likesKnown++
                } else {
                    val song = finder.find(track)
                    // A song whose search failed isn't one YouTube Music didn't have.
                    if (song != null) likes += song else if (!finder.unasked(track)) { likesMissed++; noteMiss(track, liked = true) }
                }
            }
            index++
            _progress.update { it?.copy(done = index, found = likes.size + likesKnown) }
        }
        // What the library actually took: a song found on a video it already
        // likes under another name is no change either.
        val likesAdded = LibraryStore.addLiked(likes)
        val likesAlready = likesKnown + (likes.size - likesAdded)
        summary = summary.copy(likes = likesAdded, likesMissed = likesMissed)
        Log.d(TAG, "likes: $likesAdded new, $likesAlready already liked, $likesMissed not found (${backup.saved.size} saved)")

        // Playlists, each with its songs in Amazon's order.
        val rows = backup.playlists.sumOf { it.tracks.size }
        var songsAdded = 0
        var playlistMissed = 0
        var playlistsSkipped = 0
        var playlistIndex = 0
        _progress.value = Progress("Playlists", total = rows)
        for (playlist in backup.playlists) {
            // A playlist kept in step with Spotify is left whole before a single lookup: every
            // change to it is passed on to Spotify, which refuses an import's songs, so its rows
            // are neither searched for nor counted as brought over.
            val wanted = playlist.name.trim()
            val existing = LibraryStore.playlists.value.firstOrNull { it.name.trim().equals(wanted, ignoreCase = true) }
            if (existing?.spotifyId != null) {
                playlistsSkipped++
                playlistIndex += playlist.tracks.size
                _progress.update { it?.copy(done = playlistIndex, found = songsAdded) }
                Log.d(TAG, "a playlist kept in step with Spotify was left whole (${playlist.tracks.size} songs)")
                continue
            }
            val found = playlist.tracks.map { track ->
                val ignored = skip(track)
                val song = if (ignored) null else finder.find(track)
                if (song == null && !ignored && !finder.unasked(track)) { playlistMissed++; noteMiss(track, playlist = playlist.name) }
                playlistIndex++
                _progress.update { it?.copy(done = playlistIndex, found = songsAdded) }
                song
            }.filterNotNull()
            // A playlist already here by that name is brought up to date rather than made twice,
            // and a song it already has under its name is left as it is: a repeat import adds
            // nothing, whichever video of the song YouTube Music's search lands on.
            // Counts and the id only: a playlist's name is the user's, and this log gets copied
            // into reports.
            Log.d(TAG, "playlist: " + if (existing != null) "reusing ${existing.id}" else "making new (${LibraryStore.playlists.value.size} here)")
            val id = existing?.id ?: LibraryStore.createPlaylist(wanted)
            val here = SongNames(existing?.songs.orEmpty())
            val fresh = found.filter { song ->
                if (here.holds(song.title, song.artist)) {
                    false
                } else {
                    here.add(song)
                    true
                }
            }
            // Counted as the playlist took them, not as they were found for it.
            songsAdded += LibraryStore.addAllToPlaylist(id, fresh)
        }
        val playlistsBrought = backup.playlists.size - playlistsSkipped
        summary = summary.copy(playlists = playlistsBrought, playlistSongs = songsAdded, playlistMissed = playlistMissed, playlistsSkipped = playlistsSkipped)
        Log.d(TAG, "playlists: $songsAdded of $rows songs in $playlistsBrought playlists" + (if (playlistsSkipped > 0) " ($playlistsSkipped left whole: kept in step with Spotify)" else ""))
        // Kept as it goes: an import cancelled during the history reads these back rather than search again.
        AmazonMusicMatches.save()

        // Listening history last: 947 songs over a year, each play dated as it was.
        val tracks = backup.history.map { it.track }.distinctBy { it.asin ?: AmazonMusicBackup.key(it.title) }
        val played = HashMap<String, Song?>()
        _progress.value = Progress("Listening history", total = tracks.size)
        index = 0
        for (track in tracks) {
            // Asked first, so a row with nobody named is listed as waiting even when its title
            // is a lone word the import wouldn't search for anyway.
            val left = waitsForReview(track) || skip(track)
            played[track.asin ?: AmazonMusicBackup.key(track.title)] = if (left) null else finder.find(track)
            index++
            _progress.update { it?.copy(done = index, found = played.count { it.value != null }) }
        }
        var misses = 0
        // The misses an older import may have kept from a search that never answered, and what of them is there.
        val recovered = finder.recovered()
        var broughtBack = 0
        val records = backup.history.mapNotNull { play ->
            val song = played[play.track.asin ?: AmazonMusicBackup.key(play.track.title)]
            if (song == null) {
                // A song left alone isn't one that wasn't found, and a search that failed
                // says nothing either: neither is counted or listed, and the next import
                // asks again.
                if (keyOf(play.track) !in skipped && !finder.unasked(play.track)) {
                    misses++
                    noteMiss(play.track, play = play)
                }
                return@mapNotNull null
            }
            if (keyOf(play.track) in recovered) broughtBack++
            PlayRecord(
                videoId = song.videoId,
                title = song.title,
                artist = song.artist,
                thumbnailUrl = song.thumbnailUrl,
                durationText = song.durationText,
                albumName = song.albumName ?: play.track.album,
                playedAt = play.playedAt,
                listenedMs = play.listenedMs,
                explicit = song.isExplicit,
                artistId = song.artistId,
                fromAccount = true,
            )
        }
        val taken = History.addImportedCounted(records)
        summary = summary.copy(plays = taken.added, playsMissed = misses, playsTrimmed = taken.trimmed)
        Log.d(TAG, "plays: ${taken.added} new of ${backup.history.size}" + (if (taken.trimmed > 0) ", ${taken.trimmed} older dropped by the ${History.MAX_RECORDS}-row cap" else ""))
        // Said out loud too: those were the user's plays before this import touched them.
        if (taken.trimmed > 0) Log.w(TAG, "${taken.trimmed} older plays were dropped: history keeps its newest ${History.MAX_RECORDS}")
        if (finder.reaskedCount() > 0) {
            Log.d(TAG, "asked again about ${finder.reaskedCount()} songs kept as missing before: ${recovered.size} found, $broughtBack plays come back")
        }

        // Kept for the review page: what wasn't found can still be matched by hand. What the
        // run before left on the list stays, and a song this one found comes off it.
        AmazonMusicMatches.save()
        AmazonMusicUnmatched.merge(app, missed.values.toList(), AmazonMusicMatches.current().found())
        Log.d(TAG, "left to match: ${AmazonMusicUnmatched.items.value.size} (${missed.size} missing this run)")
        if (finder.unaskedCount() > 0) {
            Log.w(TAG, "couldn't ask about ${finder.unaskedCount()} songs; the next import asks again")
        }
        Log.d(TAG, "skipped ${skipped.size} titles too thin to search")

        _progress.value = Progress("Done", finished = true, summary = summary.copy(skipped = skipped.size, missed = missed.values.map { listOfNotNull(it.title, it.artist).joinToString(" — ") }))
    }

    /** The artist's YouTube Music page, from their name. */
    private suspend fun artistId(name: String): String? {
        // A name with no letters or digits left would be "contained" in every result's name.
        val wanted = AmazonMusicBackup.key(name).ifEmpty { return null }
        return MusicRepository.search(name, SearchFilter.ARTISTS).asSequence()
            .mapNotNull { (it as? SearchResult.Browse)?.item }
            .firstOrNull { it.browseId.startsWith("UC") && AmazonMusicBackup.key(it.title).contains(wanted) }
            ?.browseId
    }
}
