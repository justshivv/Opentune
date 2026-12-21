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
    /** How often an automatic look for changes on Spotify is due. */
    private const val EVERY_MS = 6 * 60 * 60_000L
    /** After a failed look, automatic looks wait this long before trying again. */
    private const val FAILURE_BACKOFF_MS = 30 * 60_000L
    /** A reconnect retry waits at least this long after the failed attempt, so a flapping connection cannot loop it. */
    private const val RECONNECT_GAP_MS = 60_000L

    /**
     * Who asked for a sync, which owns when it may run and what it may show.
     * [MANUAL] is the listener asking (Sync now, the account row, a playlist
     * refresh, signing in): it always runs and shows as running from the
     * first moment, and its failure is shown. [AUTOMATIC] is the app looking
     * on its own (opening the app, opening Library's Spotify face): it runs
     * only when due and stays silent while it only asks what changed.
     * [RECONNECT] is the connection coming back after a failed read: silent
     * like [AUTOMATIC], but the failure backoff does not hold it, because
     * the connection returning is exactly what the backoff was waiting for.
     * A silent look that fails leaves no error of its own behind: the
     * listener never asked, so a passing connection drop must not sit on
     * the account page as if Spotify were broken. Sync now still shows
     * the real failure when asked.
     */
    enum class Trigger { MANUAL, AUTOMATIC, RECONNECT }

    data class Status(
        val running: Boolean = false,
        /** The playlist being brought over, and where it is in the library. */
        val current: String? = null,
        val index: Int = 0,
        val count: Int = 0,
        val lastSynced: Long = 0,
        /** When a sync last actually started reading, kept across restarts so a failure backs off instead of retrying on every page. */
        val lastAttempt: Long = 0,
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
    private data class Saved(val lastSynced: Long = 0, val found: Map<String, SongRef> = emptyMap(), val mixes: List<Mix> = emptyList(), val creditsReset: Boolean = false, val lastAttempt: Long = 0)

    /** The fewest songs found for a mix to be worth showing. */
    private const val MIX_MIN = 6
    private const val MAX_MIXES = 12

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    /** The trigger owning the running job; a manual ask promotes an automatic check instead of being ignored. */
    @Volatile private var activeTrigger: Trigger? = null
    /** A manual ask with mixes landed while an automatic check without them was running: mixes are still owed. */
    @Volatile private var mixesOwed = false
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
                _status.update { it.copy(lastSynced = saved.lastSynced, lastAttempt = saved.lastAttempt) }
            }
        }
    }

    /**
     * Brings the library over under [trigger]'s ownership (see [Trigger]):
     * a manual ask always runs and shows as running; an automatic look runs
     * only when due and stays silent until something changed is being read.
     * [force] reads every playlist again whatever Spotify says (signing in).
     * [withMixes] also brings Spotify's mixes for Home. [onSignedOut] hears
     * when Spotify no longer accepts [cookie]. A manual ask landing while an
     * automatic check is already asking promotes that check to a visible
     * sync instead of being ignored or starting a second read.
     */
    @Synchronized
    fun sync(cookie: String, trigger: Trigger, force: Boolean = false, withMixes: Boolean = true, onSignedOut: (String?) -> Unit = {}) {
        if (job?.isActive == true) {
            if (trigger == Trigger.MANUAL && activeTrigger != Trigger.MANUAL) {
                activeTrigger = Trigger.MANUAL
                if (withMixes) mixesOwed = true
                _status.update { it.copy(running = true) }
            }
            return
        }
        activeTrigger = trigger
        mixesOwed = false
        job = scope.launch {
            val self = coroutineContext[Job]
            var shownError: String? = null
            try {
                // The saved state first: the due check reads the kept
                // lastSynced/lastAttempt, never the empty state a cold start
                // begins with, so opening the app cannot sync by itself.
                loaded?.join()
                val started = System.currentTimeMillis()
                val status = _status.value
                if (activeTrigger == Trigger.AUTOMATIC &&
                    !spotifySyncDue(started, status.lastSynced, status.lastAttempt, EVERY_MS, FAILURE_BACKOFF_MS)
                ) return@launch
                if (activeTrigger == Trigger.RECONNECT &&
                    !spotifyReconnectDue(started, status.lastAttempt, RECONNECT_GAP_MS)
                ) return@launch
                // The error already on show (from a sync the listener asked
                // for): a silent look failing must not replace or invent one.
                shownError = status.error
                _status.update {
                    it.copy(
                        running = activeTrigger == Trigger.MANUAL, current = null, index = 0, count = 0,
                        error = if (activeTrigger == Trigger.MANUAL) null else it.error, retryable = false, checking = true, changed = 0, lastAttempt = started,
                    )
                }
                // The attempt is kept before reading, so a failure (or the
                // app dying mid-read) backs automatic looks off instead of
                // re-triggering on every page and tab.
                save(status.lastSynced)
                recoverSpotifyRead(
                    online = com.opentune.data.settings.AppSettings::isOnline,
                    connected = { SpotifyWebPlayer.account() == cookie },
                    // A silent check retrying stays silent; only a sync the
                    // listener can see says the connection was interrupted.
                    onRetry = { e -> if (_status.value.running && activeTrigger == Trigger.MANUAL) _status.update { it.copy(current = null, error = spotifySyncError(e), retryable = true) } },
                ) { run(cookie, force, withMixes) }
                val done = System.currentTimeMillis()
                _status.update { it.copy(running = false, current = null, lastSynced = done, error = null, retryable = false, checking = false) }
                save(done)
            } catch (e: CancellationException) {
                _status.update { it.copy(running = false, current = null, checking = false) }
                throw e
            } catch (e: SpotifyWebPlayer.SignedOut) {
                _status.update { it.copy(running = false, current = null, error = e.message, retryable = false, checking = false) }
                save(_status.value.lastSynced)
                onSignedOut(e.message)
            } catch (e: Exception) {
                Log.w(TAG, "sync failed", e)
                val silent = activeTrigger != Trigger.MANUAL
                _status.update {
                    it.copy(
                        running = false, current = null,
                        error = if (silent) shownError else spotifySyncError(e),
                        retryable = spotifyConnectionFailure(e), checking = false,
                    )
                }
                save(_status.value.lastSynced)
            } finally {
                synchronized(this@SpotifySync) { if (job === self) activeTrigger = null }
            }
        }
    }

    /** Changed playlists or mixes are actually being read now: the sync may show as running. */
    private fun beginReading(current: String, index: Int, count: Int) {
        _status.update { it.copy(running = true, checking = false, current = current, index = index, count = count) }
    }

    fun cancel() = job?.cancel()

    private suspend fun run(cookie: String, force: Boolean, withMixes: Boolean) {
        // The saved state was read before the due check in sync(): started
        // before it's read, the one-time re-read below ran again.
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
        var mixesDone = false
        if (withMixes) mixesDone = trySyncMixes(cookie, force)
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
        // Only now, with changed playlists in hand, does an automatic look
        // become a visible sync; finding nothing changed never showed one.
        _status.update { it.copy(checking = false, changed = stale.size, running = it.running || stale.isNotEmpty()) }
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
        // A manual ask promoted this check and wanted mixes it wasn't
        // bringing: they are still owed before the sync can call itself done.
        if (mixesOwed && !mixesDone) trySyncMixes(cookie, force = false)
    }

    /** Mixes for Home, when the setting asks for them; true when they were brought over. */
    private suspend fun trySyncMixes(cookie: String, force: Boolean): Boolean {
        if (!com.opentune.data.settings.AppSettings.ui.value.spotifyMixes) return false
        return try {
            syncMixes(cookie, force)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: SpotifyWebPlayer.SignedOut) {
            throw e
        } catch (e: Exception) {
            if (spotifyConnectionFailure(e)) throw e
            // The library still comes over without unavailable mixes.
            Log.w(TAG, "mixes failed", e)
            false
        }
    }

    private suspend fun syncMixes(cookie: String, force: Boolean) {
        val lists = SpotifyLibrary.madeForYou(cookie).take(MAX_MIXES)
        val had = _mixes.value.associateBy { it.id }
        val out = mutableListOf<Mix>()
        lists.forEachIndexed { i, list ->
            val mine = had[list.id]
            if (mine != null && !force) {
                val revision = SpotifyLibrary.revision(cookie, list.id)
                if (revision != null && revision == mine.revision) {
                    out += mine.copy(name = list.name, description = list.owner, imageUrl = list.imageUrl)
                    return@forEachIndexed
                }
            }
            // This mix changed and is being read: only now may the sync show.
            beginReading(list.name, i + 1, lists.size)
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
        runCatching { f.writeText(json.encodeToString(Saved.serializer(), Saved(lastSynced, HashMap(found), _mixes.value, creditsReset, _status.value.lastAttempt))) }
            .onFailure { Log.w(TAG, "couldn't save", it) }
    }
}

/**
 * Whether an automatic look is due: the last completed sync is at least
 * [everyMs] old and the last attempt (which a failure leaves behind) is at
 * least [backoffMs] old. A failure never makes a look due sooner; only the
 * listener asking by hand runs inside either window.
 */
internal fun spotifySyncDue(now: Long, lastSynced: Long, lastAttempt: Long, everyMs: Long, backoffMs: Long): Boolean =
    now - lastSynced >= everyMs && now - lastAttempt >= backoffMs

/**
 * Whether a reconnect retry may run: the connection coming back is what the
 * failure backoff was waiting for, so only a short floor since the failed
 * attempt holds it, enough that a flapping connection cannot loop retries.
 */
internal fun spotifyReconnectDue(now: Long, lastAttempt: Long, gapMs: Long): Boolean =
    now - lastAttempt >= gapMs
