package com.opentune.data.spotify

import android.content.Context
import com.opentune.data.DebugLog as Log
import com.opentune.data.library.LibraryStore
import com.opentune.data.library.SongRef
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Keeps a copy of every playlist in the listener's Spotify library (Liked
 * Songs too) in Library, marked as from Spotify. Each Spotify song is found
 * on YouTube Music the way an import finds it ([PlaylistImport.match]), and
 * what was found is remembered by Spotify's id for that song, so a playlist
 * that changed only costs its new songs. A playlist whose Spotify version
 * hasn't changed isn't read again; one taken out of the Spotify library is
 * taken out here too.
 *
 * Spotify's mixes made for the listener (Daily Mixes, Discover Weekly,
 * Release Radar and the like) are brought over the same way for Home, but
 * kept apart from Library, since Spotify remakes them every day or week.
 */
object SpotifySync {
    private const val TAG = "SpotifySync"
    private const val PARALLEL = 4
    /** How often opening the app looks for changes on Spotify. */
    private const val EVERY_MS = 6 * 60 * 60_000L
    /** Looking again sooner than this, even when asked to look now, finds nothing new. */
    private const val MIN_GAP_MS = 60_000L

    data class Status(
        val running: Boolean = false,
        /** The playlist being brought over, and where it is in the library. */
        val current: String? = null,
        val index: Int = 0,
        val count: Int = 0,
        val lastSynced: Long = 0,
        val error: String? = null,
        val retryable: Boolean = false,
        /** Asking Spotify which playlists changed, before reading any. */
        val checking: Boolean = false,
        /** How many playlists the last sync found new or changed and read again. */
        val changed: Int = 0,
    )

    /** One of Spotify's mixes made for the listener, with its songs found on YouTube Music. */
    @Serializable
    data class Mix(
        val id: String,
        val name: String,
        val description: String? = null,
        val imageUrl: String? = null,
        val revision: String? = null,
        val songs: List<SongRef> = emptyList(),
    ) {
        /** Also cleans descriptions saved by older builds, without waiting for another account sync. */
        val readableDescription: String get() = SpotifyLibrary.plainDescription(description)
    }

    @Serializable
    private data class Saved(val lastSynced: Long = 0, val found: Map<String, SongRef> = emptyMap(), val mixes: List<Mix> = emptyList(), val creditsReset: Boolean = false)

    /** The fewest songs found for a mix to be worth showing. */
    private const val MIX_MIN = 6
    private const val MAX_MIXES = 12

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var file: File? = null
    /** YouTube Music's song for each Spotify song id found so far. */
    private val found = ConcurrentHashMap<String, SongRef>()
    /** Matches saved before credits were kept whole: used only when a song's new search fails. */
    private val earlier = ConcurrentHashMap<String, SongRef>()
    /** Reading the saved state; a sync waits for it. */
    @Volatile private var loaded: kotlinx.coroutines.Job? = null
    /** Whether the one-time re-read for whole credits has been set up. */
    @Volatile private var creditsReset = false
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()
    private val _mixes = MutableStateFlow<List<Mix>>(emptyList())
    /** Spotify's mixes for the listener, in Spotify's order, as last brought over. */
    val mixes: StateFlow<List<Mix>> = _mixes.asStateFlow()

    fun init(context: Context) {
        val f = File(context.applicationContext.filesDir, "spotify-sync.json")
        file = f
        loaded = scope.launch {
            runCatching { json.decodeFromString(Saved.serializer(), f.readText()) }.getOrNull()?.let { saved ->
                creditsReset = saved.creditsReset
                // Matches saved before credits were kept whole are searched
                // again, so their credits come back whole; they are kept aside
                // for a song whose new search fails, which keeps its old match.
                if (saved.creditsReset) found.putAll(saved.found) else earlier.putAll(saved.found)
                _mixes.value = saved.mixes
                _status.update { it.copy(lastSynced = saved.lastSynced) }
            }
        }
    }

    /**
     * Brings the library over, unless it was done within the last few hours.
     * [now] looks for changes at once (a minute after the last look at the
     * earliest), still reading only playlists Spotify says changed; [force]
     * reads every playlist again whatever Spotify says. [withMixes] also
     * brings Spotify's mixes for Home. [onSignedOut] hears when Spotify no
     * longer accepts [cookie].
     */
    fun sync(cookie: String, force: Boolean = false, onSignedOut: (String?) -> Unit = {}, now: Boolean = false, withMixes: Boolean = true) {
        if (job?.isActive == true) return
        val since = System.currentTimeMillis() - _status.value.lastSynced
        if (!force && _status.value.error == null && since < (if (now) MIN_GAP_MS else EVERY_MS)) return
        job = scope.launch {
            _status.update { it.copy(running = true, current = null, index = 0, count = 0, error = null, retryable = false, checking = true, changed = 0) }
            try {
                recoverSpotifyRead(
                    online = com.opentune.data.settings.AppSettings::isOnline,
                    connected = { SpotifyWebPlayer.account() == cookie },
                    onRetry = { e -> _status.update { it.copy(current = null, error = spotifySyncError(e), retryable = true) } },
                ) { run(cookie, force, withMixes) }
                val done = System.currentTimeMillis()
                _status.update { it.copy(running = false, current = null, lastSynced = done, error = null, retryable = false, checking = false) }
                save(done)
            } catch (e: CancellationException) {
                _status.update { it.copy(running = false, current = null, checking = false) }
                throw e
            } catch (e: SpotifyWebPlayer.SignedOut) {
                _status.update { it.copy(running = false, current = null, error = e.message, retryable = false, checking = false) }
                onSignedOut(e.message)
            } catch (e: Exception) {
                Log.w(TAG, "sync failed", e)
                _status.update { it.copy(running = false, current = null, error = spotifySyncError(e), retryable = spotifyConnectionFailure(e), checking = false) }
            }
        }
    }

    fun cancel() = job?.cancel()

    private suspend fun run(cookie: String, force: Boolean, withMixes: Boolean) {
        // The saved state first: started before it's read, the one-time re-read below ran again.
        loaded?.join()
        // One-time: playlists stored before credits were kept whole are
        // re-read once, so their songs are matched again and stored with
        // every performer named. Forgetting the kept revisions is what
        // makes the sync re-read them; the flag is saved with the sync.
        if (!creditsReset) {
            creditsReset = true
            LibraryStore.playlists.value.filter { it.spotifyId != null && it.spotifyRevision != null }.forEach { p ->
                LibraryStore.putSpotifyPlaylistRefs(p.spotifyId!!, p.name, p.songs, null, p.coverUrl)
            }
        }
        if (withMixes && com.opentune.data.settings.AppSettings.ui.value.spotifyMixes) {
            try {
                syncMixes(cookie, force)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SpotifyWebPlayer.SignedOut) {
                throw e
            } catch (e: Exception) {
                if (spotifyConnectionFailure(e)) throw e
                // The library still comes over without unavailable mixes.
                Log.w(TAG, "mixes failed", e)
            }
        }
        _status.update { it.copy(checking = true, current = null) }
        val lists = SpotifyLibrary.playlists(cookie)
        val have = LibraryStore.playlists.value.filter { it.spotifyId != null }.associateBy { it.spotifyId }
        // First only ask which ones changed: one small read each, several at a time. A playlist
        // whose version is the one kept here isn't read again, only renamed or re-covered.
        val gate = Semaphore(PARALLEL)
        val stale = coroutineScope {
            lists.map { list ->
                async {
                    val mine = have[list.id] ?: return@async list
                    if (force) return@async list
                    val revision = gate.withPermit { SpotifyLibrary.revision(cookie, list.id) }
                    if (revision == null || revision != mine.spotifyRevision) return@async list
                    if (mine.name != list.name || mine.coverUrl != list.imageUrl) {
                        LibraryStore.putSpotifyPlaylistRefs(list.id, list.name, mine.songs, revision, list.imageUrl)
                    }
                    null
                }
            }.awaitAll().filterNotNull()
        }
        _status.update { it.copy(checking = false, changed = stale.size) }
        stale.forEachIndexed { i, list ->
            _status.update { it.copy(current = list.name, index = i + 1, count = stale.size) }
            val (items, revision) = SpotifyLibrary.tracks(cookie, list.id)
            val songs = matchAll(items)
            if (songs.isEmpty()) {
                // Nothing read or nothing found (a failed read, YouTube Music refusing searches):
                // the songs kept stay, and no version is kept, so the next sync reads it again
                // instead of holding an empty playlist as up to date for good.
                com.opentune.data.DebugLog.i(TAG, "${list.name}: no songs this time (${items.size} read); trying again next sync")
                LibraryStore.putSpotifyPlaylistRefs(list.id, list.name, have[list.id]?.songs.orEmpty(), null, list.imageUrl)
            } else {
                LibraryStore.putSpotifyPlaylistRefs(list.id, list.name, songs, revision, list.imageUrl)
            }
            save(_status.value.lastSynced)
        }
        // Only after the whole library was listed: a failed read must not empty Library.
        LibraryStore.dropSpotifyPlaylists(lists.mapTo(HashSet()) { it.id })
    }

    private suspend fun syncMixes(cookie: String, force: Boolean) {
        val lists = SpotifyLibrary.madeForYou(cookie).take(MAX_MIXES)
        val had = _mixes.value.associateBy { it.id }
        val out = mutableListOf<Mix>()
        lists.forEachIndexed { i, list ->
            _status.update { it.copy(current = list.name, index = i + 1, count = lists.size) }
            val mine = had[list.id]
            if (mine != null && !force) {
                val revision = SpotifyLibrary.revision(cookie, list.id)
                if (revision != null && revision == mine.revision) {
                    out += mine.copy(name = list.name, description = list.owner, imageUrl = list.imageUrl)
                    return@forEachIndexed
                }
            }
            val (items, read) = SpotifyLibrary.tracks(cookie, list.id)
            out += Mix(list.id, list.name, list.owner, list.imageUrl, read, matchAll(items))
        }
        _mixes.value = out.filter { it.songs.size >= MIX_MIN }
        save(_status.value.lastSynced)
    }

    /** Each song found on YouTube Music, in order; ones not found are left out. */
    private suspend fun matchAll(items: List<SpotifyLibrary.Item>): List<SongRef> = coroutineScope {
        val gate = Semaphore(PARALLEL)
        items.map { item ->
            async {
                val ref = found[item.uri] ?: gate.withPermit {
                    val matched = try {
                        PlaylistImport.match(item.track)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                    // A search that fails (rate limit, timeout) or now scores too low keeps the
                    // song's earlier match: re-reading for credits never takes a song out.
                    (matched?.let(SongRef::of) ?: earlier[item.uri])?.also { found[item.uri] = it }
                }
                // Each song carries when it was added to this list on Spotify, so the
                // list's order by recency lives in the songs, not in their positions.
                ref?.copy(addedAt = item.addedAt)
            }
        }.awaitAll().filterNotNull()
    }

    private fun save(lastSynced: Long) {
        val f = file ?: return
        runCatching { f.writeText(json.encodeToString(Saved.serializer(), Saved(lastSynced, HashMap(found), _mixes.value, creditsReset))) }
            .onFailure { Log.w(TAG, "couldn't save", it) }
    }
}
