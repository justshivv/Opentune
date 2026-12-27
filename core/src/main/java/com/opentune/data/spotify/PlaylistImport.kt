package com.opentune.data.spotify

import com.opentune.data.DebugLog as Log
import com.opentune.data.MusicRepository
import com.opentune.data.library.LibraryStore
import com.opentune.data.library.sameArtist
import com.opentune.data.model.SearchFilter
import com.opentune.data.model.SearchResult
import com.opentune.data.model.Song
import com.opentune.i18n.Tr
import java.util.Locale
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

/**
 * Brings a Spotify playlist (or the liked songs) over as a playlist on the
 * phone: each track is looked up on YouTube Music by title and artist and
 * the closest catalogue song is kept. Runs on its own scope so leaving the
 * screen doesn't stop it.
 */
object PlaylistImport {
    private const val TAG = "PlaylistImport"
    private const val PARALLEL = 4
    /**
     * How long to wait before asking again when a song's search fails (a refused or timed-out
     * request, not "no match"). Without it, a song whose search failed counted as not found, so
     * which songs were missing changed from one import of the same list to the next (#261).
     */
    private val RETRY_WAITS = listOf(1_500L, 4_000L)

    data class Progress(
        val name: String,
        val total: Int,
        val done: Int = 0,
        val saved: Int = 0,
        val duplicates: Int = 0,
        val missed: List<String> = emptyList(),
        val failed: List<String> = emptyList(),
        val playlistId: String? = null,
        val finished: Boolean = false,
        val error: String? = null,
    ) {
        internal fun afterSave(found: Int, added: Int) =
            copy(saved = saved + added, duplicates = duplicates + (found - added))
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()

    val running get() = job?.isActive == true

    /** Finds [tracks] on YouTube Music and saves them as a new phone playlist called [name]. */
    fun start(name: String, tracks: suspend () -> List<Spotify.Track>) = startAll(listOf(name to tracks))

    /**
     * Imports several playlists one after another, each its own phone
     * playlist. Progress counts every song across all of them; [Progress.name]
     * names the one being worked on.
     */
    fun startAll(playlists: List<Pair<String, suspend () -> List<Spotify.Track>>>) {
        startAll(playlists) { track -> retrying { match(track) } }
    }

    internal fun startAll(
        playlists: List<Pair<String, suspend () -> List<Spotify.Track>>>,
        search: suspend (Spotify.Track) -> Song?,
    ): Job? {
        if (running || playlists.isEmpty()) return null
        val title = if (playlists.size == 1) playlists.first().first else com.opentune.i18n.Tr.f("{0} playlists", playlists.size)
        _progress.value = Progress(title, total = 0)
        job = scope.launch {
            try {
                val lists = playlists.map { (name, load) -> name to load() }
                _progress.value = Progress(title, total = lists.sumOf { it.second.size })
                val gate = Semaphore(PARALLEL)
                var lastId: String? = null
                // Playlists left out, and why: an empty one used to be saved and called done.
                val errors = ArrayList<String>()
                lists.forEachIndexed { i, (name, list) ->
                    if (lists.size > 1) _progress.update { it?.copy(name = com.opentune.i18n.Tr.f("{0} ({1} of {2})", name, i + 1, lists.size)) }
                    val results = list.map { t ->
                        async {
                            val result = gate.withPermit {
                                try {
                                    Result.success(search(t))
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Result.failure(e)
                                }
                            }
                            val label = "${t.artists.firstOrNull().orEmpty()} – ${t.title}"
                            _progress.update { p ->
                                p?.copy(
                                    done = p.done + 1,
                                    missed = if (result.isSuccess && result.getOrNull() == null) p.missed + label else p.missed,
                                    failed = if (result.isFailure) p.failed + label else p.failed,
                                )
                            }
                            result
                        }
                    }.awaitAll()
                    val found = results.mapNotNull { it.getOrNull() }
                    if (found.isEmpty()) {
                        val failure = results.firstNotNullOfOrNull { it.exceptionOrNull() }
                        errors += when {
                            list.isEmpty() -> Tr.f("Spotify gave no songs for {0}. If it's a private playlist, make it public or connect your Spotify account, then try again.", name)
                            failure != null -> Tr.f("Couldn't search YouTube Music for the songs of {0}: {1}. Nothing was saved for it; try again in a while.", name, failure.message ?: Tr.t("Search failed"))
                            else -> Tr.f("None of the songs of {0} were found on YouTube Music, so it wasn't saved.", name)
                        }
                        Log.w(TAG, "$name: none of ${list.size} songs found on YouTube Music; not saved")
                        return@forEachIndexed
                    }
                    val id = LibraryStore.createPlaylist(name)
                    val added = LibraryStore.addAllToPlaylist(id, found)
                    _progress.update { it?.afterSave(found.size, added) }
                    lastId = id
                }
                val error = errors.takeIf { it.isNotEmpty() }?.joinToString("\n")
                // With several, "Open" goes to Library's list rather than the last one.
                _progress.update { it?.copy(name = title, playlistId = lastId.takeIf { lists.size == 1 && error == null }, finished = true, error = error) }
            } catch (e: CancellationException) {
                _progress.update { it?.copy(finished = true, error = "Cancelled") }
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "import of $title failed", e)
                _progress.update { it?.copy(finished = true, error = e.message ?: "Import failed") }
            }
        }
        return job
    }

    /** Saves songs that are already YouTube Music songs, with nothing to look up. */
    fun saveSongs(name: String, songs: List<Song>) {
        if (running) return
        val id = LibraryStore.createPlaylist(name)
        val added = LibraryStore.addAllToPlaylist(id, songs)
        _progress.value = Progress(name, total = songs.size, done = songs.size, playlistId = id, finished = true)
            .afterSave(songs.size, added)
    }

    fun cancel() = job?.cancel()

    fun dismiss() {
        if (!running) _progress.value = null
    }

    /**
     * [block], asked again after each of [waits] while it fails; the last failure is thrown.
     * Only a failed ask is repeated: an answer with no match is an answer.
     */
    internal suspend fun <T> retrying(waits: List<Long> = RETRY_WAITS, block: suspend () -> T): T {
        for (wait in waits) {
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "search failed, asking again in ${wait} ms: ${e.javaClass.simpleName}")
                kotlinx.coroutines.delay(wait)
            }
        }
        return block()
    }

    /** The YouTube Music song for [track], or null when nothing is close enough; [answered] hears how many of the catalogue's songs the search gave. */
    suspend fun match(track: Spotify.Track, exactLength: Boolean = false, titleOnly: Boolean = false, answered: (Int) -> Unit = {}): Song? {
        val artist = track.artists.firstOrNull().orEmpty()
        // The shop's label on a title is no help to the search, and can keep the song off the first page.
        val query = "${track.title.replace(PACKAGING, "")} $artist".trim()
        val rows = MusicRepository.search(query, SearchFilter.SONGS)
        val candidates = rows.mapNotNull { (it as? SearchResult.Track)?.song ?: (it as? SearchResult.TopTrack)?.song }
        // Videos stand in for them where there's no catalogue to search (see MusicRepository.songsOrVideos).
        answered(candidates.count { !it.isVideo })
        val pick = best(track, candidates, exactLength, titleOnly)
        // How much the search answered with: the page's list says which songs missed, so the
        // log keeps to a count rather than naming titles and artists for every one of them.
        if (pick == null) Log.d(TAG, "no match out of ${candidates.size} candidates")
        return pick
    }

    /**
     * The candidate whose title and artist match [track], preferring one
     * whose length is within a few seconds. Null when no title matches, and
     * null when [track] names an artist and the candidate is somebody else.
     * With [exactLength] and the track's length known, only a candidate
     * within 3 s of it counts, so a live, sped-up or cover version isn't
     * taken for the studio one.
     */
    internal fun best(track: Spotify.Track, candidates: List<Song>, exactLength: Boolean = false, titleOnly: Boolean = false): Song? {
        // Neither artist nor length to go on: the first result of exactly that name is the song.
        if (titleOnly) return candidates.firstOrNull { key(it.title) == key(track.title) }
        val strict = exactLength && track.durationMs > 0
        val wantTitle = key(track.title)
        val wantArtists = track.artists.map(::key).filter { it.isNotEmpty() }
        val namesArtist = wantArtists.isNotEmpty()
        val pick = candidates
            .map { song ->
                val title = key(song.title)
                val artist = key(song.artist)
                var score = 0
                if (title == wantTitle) score += 4 else if (title.contains(wantTitle) || wantTitle.contains(title)) score += 2 else return@map song to -1
                // The find has to be credited to an act the track names, however differently the
                // two catalogues spell it. A cover, a karaoke take or a tribute is another act, and
                // the same title and length must not bring it in on their own.
                val sameAct = wantArtists.any { artist.contains(it) || it.contains(artist) } ||
                    track.artists.any { sameArtist(it, song.artist) }
                if (namesArtist && !sameAct && !placeholder(artist)) return@map song to -1
                if (sameAct) score += 3
                val seconds = durationSeconds(song.durationText)
                val off = if (seconds != null && track.durationMs > 0) kotlin.math.abs(seconds * 1000 - track.durationMs) else null
                // Whole seconds on YouTube Music, so half a second more for the rounding.
                if (strict && (off == null || off > 3_500)) return@map song to -1
                // Nobody named to go on: only the very same title and length will do.
                if (!namesArtist && !placeholder(artist) && (title != wantTitle || off == null || off > 3_500)) return@map song to -1
                if (off != null && off <= 7_000) score += 2
                song to score
            }
            .filter { it.second >= 5 } // a title and the artist, or a title and the length
            .maxByOrNull { it.second }?.first ?: return null
        // An upload credited to "Various Artists" or the like is still the song; it shows who sings it.
        if (placeholder(key(pick.artist)) && track.artists.isNotEmpty()) return pick.copy(artist = track.artists.joinToString(", "), artistId = null)
        // Spotify names everyone on the track: when its list names the
        // pick's artist and more, the fuller credit is the one to keep.
        val fuller = com.opentune.data.model.fullerArtist(pick.artist, track.artists.joinToString(", "))
        return if (fuller != null && fuller != pick.artist) pick.copy(artist = fuller, artistId = null) else pick
    }

    /** "Various Artists", "VA", "Unknown Artist": an upload's stand-in for whoever sings. */
    internal fun placeholder(artistKey: String) =
        com.opentune.data.model.isPlaceholderArtist(artistKey)

    /**
     * "[Explicit]", "[Clean]", "(Album Version (Edited))": the shop's label on a
     * song rather than its name, so it's no part of a name two catalogues share.
     */
    private val PACKAGING = Regex("""\s*[(\[]\s*(?:explicit|clean|edited|album version|parental advisory)[^)\]]*[)\]]""", RegexOption.IGNORE_CASE)

    /**
     * The title with every bracketed part taken off — "[Explicit]", "(feat. …)",
     * "(from …)", "(Album Version (Edited))" — for a second look when the first
     * finds nothing: a shop can hang more on a name than the name itself.
     */
    internal fun plainTitle(title: String): String =
        title.replace(Regex("""\s*[(\[][^)\]]*[)\]]"""), " ")
            // Brackets Amazon left unclosed, as in "(Album Version (Edited))", leave their tail behind.
            .replace(Regex("""\s*[()\[\]]\s*"""), " ")
            .trim()
            .replace(Regex("""\s{2,}"""), " ")

    /** Lower-case letters and digits, with "(feat. …)", "- Remastered 2011", "[Explicit]" and similar taken off. */
    internal fun key(s: String): String =
        s.replace(PACKAGING, "")
            .lowercase(Locale.ROOT)
            .replace(Regex("""\s*[(\[](?:feat|ft|with|from|remaster|live|radio edit|mono|stereo)[^)\]]*[)\]]"""), "")
            .replace(Regex("""\s+-\s+.*(?:remaster|version|edit|mix|live|mono|stereo).*$"""), "")
            .filter { it.isLetterOrDigit() }

    private fun durationSeconds(text: String?): Long? =
        text?.split(':')?.map { it.trim().toLongOrNull() ?: return null }?.fold(0L) { acc, n -> acc * 60 + n }
}
