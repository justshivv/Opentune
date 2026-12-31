package com.opentune.data.spotify

import android.content.Context
import com.opentune.data.DebugLog as Log
import com.opentune.data.library.LibraryStore
import com.opentune.data.library.SongRef
import com.opentune.data.model.Song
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
import kotlinx.coroutines.delay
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
    /** While the app is on screen, so the screen comes first: two when the listener asked for the sync, else one. */
    private const val PARALLEL_SHOWN = 2
    /** How often what was found is kept while a sync runs: the whole of it is written each time. */
    private const val SAVE_EVERY_MS = 60_000L
    /** How often an automatic look for changes on Spotify is due. */
    private const val EVERY_MS = 6 * 60 * 60_000L
    /** After a failed look, automatic looks wait this long before trying again. */
    private const val FAILURE_BACKOFF_MS = 30 * 60_000L
    /** A reconnect retry waits at least this long after the failed attempt, so a flapping connection cannot loop it. */
    private const val RECONNECT_GAP_MS = 60_000L
    /**
     * Repeated Sync now taps inside this long after a manual sync already
     * succeeded do not scan again; the status already on show (synced just
     * now) is the answer. A manual ask after an error, and a forced sync
     * (signing in), always run: the floor only bounds hammering a sync that
     * just proved the library current, where each extra scan still costs a
     * playlist list plus a revision read per playlist.
     */
    private const val MANUAL_FLOOR_MS = 60_000L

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
     *
     * One sync runs at a time. An ask landing while one runs is never
     * dropped for asking more than the running sync will do (a forced
     * re-read, mixes it is not bringing, another account): it waits as the
     * single pending ask and runs when the current sync finishes, so
     * signing in mid-check still gets its forced sync and a stale account's
     * failure can never sign the new account out. A manual ask the running
     * sync already covers promotes it to visible instead of scanning twice.
     * A [RECONNECT] arriving inside its gap waits the gap out and then
     * runs, instead of being forgotten until the connection drops again.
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
    private data class Saved(val lastSynced: Long = 0, val found: Map<String, SongRef> = emptyMap(), val mixes: List<Mix> = emptyList(), val creditsReset: Boolean = false, val lastAttempt: Long = 0,
        val missed: Map<String, Long> = emptyMap(),
        /** The [MATCHER] the songs in [missed] were looked for with. */
        val matcher: Int = 0)

    /** The fewest songs found for a mix to be worth showing. */
    private const val MIX_MIN = 6
    private const val MAX_MIXES = 12

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** One ask, whole: nothing about it is discarded when it has to wait. */
    private data class Request(
        val cookie: String,
        val trigger: Trigger,
        val force: Boolean,
        val withMixes: Boolean,
        val onSignedOut: (String?) -> Unit,
        /** Queued behind a running sync because that sync would not do all of it: the manual floor never holds it. */
        val queuedRemainder: Boolean = false,
        /** A reconnect that already waited its gap out for the attempt stamped here; that attempt alone lets it run. */
        val reconnectForAttempt: Long? = null,
    )

    /** The sync holding the one slot, from launch until it has fully unwound. */
    private class Active(val request: Request, val generation: Long) {
        /** Who owns showing and error-reporting; a manual ask promotes a silent check. */
        @Volatile var trigger: Trigger = request.trigger
        /** Null until the due/floor gates decide, under the lock, whether this sync reads at all. */
        @Volatile var gatePassed: Boolean? = null
        var job: Job? = null
    }

    /** The slot holder, including while it is cancelling: a new sync queues behind it instead of running beside it. Guarded by the lock. */
    private var active: Active? = null
    /** The single waiting ask, coalesced from however many landed while one ran. Guarded by the lock. */
    private var pending: Request? = null
    /** Bumped on every launch and cancel; a superseded sync may no longer write status, save, or sign anyone out. */
    @Volatile private var generation = 0L
    /** A reconnect waiting its gap out, outside the slot so a manual ask never waits behind it. Guarded by the lock. */
    private var reconnectTimer: Job? = null
    /** When a sync the listener asked for last succeeded; the manual floor reads it. */
    @Volatile private var lastManualSuccessAt = 0L
    private var file: com.opentune.data.SavedFile? = null
    @Volatile private var savedAt = 0L
    /** YouTube Music's song for each Spotify song id found so far. */
    private val found = ConcurrentHashMap<String, SongRef>()
    /** When each Spotify song id was last searched for with nothing close enough found (see [spotifyMissStands]). */
    private val missed = ConcurrentHashMap<String, Long>()

    /** Whether the playlists kept were read with this [MATCHER]; until then each is read once more, for the songs it lacks. */
    @Volatile private var matcherReset = false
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
        // Kept whole: closed in the middle of a save, it lost every song found, and the next sync looked for them all again.
        val f = com.opentune.data.SavedFile(File(context.applicationContext.filesDir, "spotify-sync.json"), TAG)
        file = f
        loaded = scope.launch {
            f.read<Saved?>(null) { json.decodeFromString(Saved.serializer(), it) }?.let { saved ->
                creditsReset = saved.creditsReset
                // Matches saved before credits were kept whole are searched
                // again, so their credits come back whole; they are kept aside
                // for a song whose new search fails, which keeps its old match.
                if (saved.creditsReset) found.putAll(saved.found) else earlier.putAll(saved.found)
                val now = System.currentTimeMillis()
                // Not found by an earlier, narrower search says nothing of what this one finds.
                if (saved.matcher == MATCHER) missed.putAll(saved.missed.filterValues { spotifyMissStands(it, now) })
                matcherReset = saved.matcher == MATCHER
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
     * when Spotify no longer accepts [cookie]. An ask landing while a sync
     * runs is promoted into it when that sync already covers it, and waits
     * as the pending ask when it does not, so force, mixes, the cookie and
     * [onSignedOut] are never silently discarded.
     */
    @Synchronized
    fun sync(cookie: String, trigger: Trigger, force: Boolean = false, withMixes: Boolean = true, onSignedOut: (String?) -> Unit = {}) {
        arrive(Request(cookie, trigger, force, withMixes, onSignedOut))
    }

    /** Every ask enters here, under the lock; see [spotifyArrivalDecision] for how it is placed. */
    @Synchronized
    private fun arrive(request: Request) {
        val current = active
        if (current == null) {
            launchLocked(request)
            return
        }
        val decision = spotifyArrivalDecision(
            activeTrigger = current.trigger,
            activeForce = current.request.force,
            activeWithMixes = current.request.withMixes,
            activeGatePassed = current.gatePassed,
            sameCookie = current.request.cookie == request.cookie,
            trigger = request.trigger,
            force = request.force,
            withMixes = request.withMixes,
        )
        if (decision.promote) current.trigger = Trigger.MANUAL
        when (decision.action) {
            SpotifyArrival.DROP -> Unit // The running sync already is this ask, and shows if it was manual.
            SpotifyArrival.PROMOTE -> _status.update { it.copy(running = true) }
            SpotifyArrival.QUEUE, SpotifyArrival.CANCEL_AND_QUEUE -> {
                if (decision.action == SpotifyArrival.CANCEL_AND_QUEUE) {
                    // Another account signed in: the old account's reads are
                    // worthless now, and its failure must not sign the new
                    // account out. It still unwinds before the pending ask
                    // launches, so two syncs never read at once.
                    generation++
                    current.job?.cancel()
                }
                pending = mergePending(pending, request.copy(queuedRemainder = true))
                // A manual ask shows from the first moment, even while it waits its turn.
                if (request.trigger == Trigger.MANUAL) _status.update { it.copy(running = true) }
            }
        }
    }

    /**
     * Coalesces asks waiting behind the running sync into the one pending
     * ask: same account, the strongest trigger wins and force/mixes only
     * ever add; another account replaces the wait outright, since the older
     * ask was for an account that is no longer signed in. Bounded at one.
     */
    private fun mergePending(waiting: Request?, arrival: Request): Request {
        if (waiting == null || waiting.cookie != arrival.cookie) return arrival
        val trigger = when {
            Trigger.MANUAL in listOf(waiting.trigger, arrival.trigger) -> Trigger.MANUAL
            Trigger.RECONNECT in listOf(waiting.trigger, arrival.trigger) -> Trigger.RECONNECT
            else -> Trigger.AUTOMATIC
        }
        return arrival.copy(
            trigger = trigger,
            force = waiting.force || arrival.force,
            withMixes = waiting.withMixes || arrival.withMixes,
            queuedRemainder = waiting.queuedRemainder || arrival.queuedRemainder,
        )
    }

    /** Starts [request] in the free slot. The caller holds the lock. */
    private fun launchLocked(request: Request) {
        val act = Active(request, ++generation)
        active = act
        act.job = scope.launch { execute(act) }
    }

    private fun isCurrent(gen: Long): Boolean = gen == generation

    /** Status writes from a superseded sync (cancelled, another account) never land. */
    private fun updateStatus(gen: Long, transform: (Status) -> Status) {
        synchronized(this) { if (isCurrent(gen)) _status.update(transform) }
    }

    private suspend fun execute(act: Active) {
        val request = act.request
        val gen = act.generation
        var shownError: String? = null
        try {
            // The saved state first: the due check reads the kept
            // lastSynced/lastAttempt, never the empty state a cold start
            // begins with, so opening the app cannot sync by itself.
            loaded?.join()
            // The gates decide under the lock, together with recording the
            // decision: a manual ask landing in the same moment either
            // promotes this sync before it decides to skip, or sees the
            // skip and queues behind it. It can never promote a sync that
            // has already decided not to read and be lost with it.
            synchronized(this) {
                if (!isCurrent(gen)) {
                    act.gatePassed = false
                    return
                }
                val started = System.currentTimeMillis()
                val status = _status.value
                val skip = when {
                    act.trigger == Trigger.AUTOMATIC &&
                        !spotifySyncDue(started, status.lastSynced, status.lastAttempt, EVERY_MS, FAILURE_BACKOFF_MS) -> true
                    act.trigger == Trigger.RECONNECT &&
                        request.reconnectForAttempt != status.lastAttempt &&
                        !spotifyReconnectDue(started, status.lastAttempt, RECONNECT_GAP_MS) -> {
                        // Too soon after the failed attempt: wait the rest
                        // of the gap out and ask again, instead of dropping
                        // the one retry the returning connection offered.
                        scheduleReconnectLocked(request, status.lastAttempt, started)
                        true
                    }
                    act.trigger == Trigger.MANUAL && spotifyManualFloorBlocks(
                        now = started,
                        lastManualSuccessAt = lastManualSuccessAt,
                        force = request.force,
                        // A silent failure leaves retryable without an error on show; it still counts.
                        hasError = status.error != null || status.retryable,
                        queuedRemainder = request.queuedRemainder,
                        floorMs = MANUAL_FLOOR_MS,
                    ) -> true // Just synced at the listener's ask; that status stays on show.
                    else -> false
                }
                act.gatePassed = !skip
                if (skip) return
                // The error already on show (from a sync the listener asked
                // for): a silent look failing must not replace or invent one.
                shownError = status.error
                _status.update {
                    it.copy(
                        running = act.trigger == Trigger.MANUAL, current = null, index = 0, count = 0,
                        error = if (act.trigger == Trigger.MANUAL) null else it.error, retryable = false, checking = true, changed = 0, lastAttempt = started,
                    )
                }
            }
            // Signing in asks for every song afresh, but only once: picking up after a lost
            // connection doesn't search again for the ones already not found.
            if (request.force && act.trigger != Trigger.RECONNECT) missed.clear()
            // The attempt is kept before reading, so a failure (or the
            // app dying mid-read) backs automatic looks off instead of
            // re-triggering on every page and tab.
            save(gen, _status.value.lastSynced)
            recoverSpotifyRead(
                online = com.opentune.data.settings.AppSettings::isOnline,
                connected = { SpotifyWebPlayer.account() == request.cookie },
                // A silent check retrying stays silent; only a sync the
                // listener can see says the connection was interrupted.
                onRetry = { e -> if (_status.value.running && act.trigger == Trigger.MANUAL) updateStatus(gen) { it.copy(current = null, error = spotifySyncError(e), retryable = true) } },
            ) { run(gen, request.cookie, request.force, request.withMixes) }
            val done = System.currentTimeMillis()
            if (act.trigger == Trigger.MANUAL && isCurrent(gen)) lastManualSuccessAt = done
            updateStatus(gen) { it.copy(running = false, current = null, lastSynced = done, error = null, retryable = false, checking = false) }
            save(gen, done)
        } catch (e: CancellationException) {
            updateStatus(gen) { it.copy(running = false, current = null, checking = false) }
            throw e
        } catch (e: SpotifyWebPlayer.SignedOut) {
            // Only the current account's sync may report a sign-out: a
            // superseded sync's cookie being refused says nothing about
            // the account signed in now, and must not clear its cookie.
            // Under the lock, so a sign-in arriving in this same moment
            // either supersedes this sync first or is signed out by a
            // refusal that genuinely was for the cookie it just replaced
            // only before it arrived, never after.
            synchronized(this) {
                if (isCurrent(gen)) {
                    _status.update { it.copy(running = false, current = null, error = e.message, retryable = false, checking = false) }
                    save(gen, _status.value.lastSynced)
                    request.onSignedOut(e.message)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "sync failed", e)
            val silent = act.trigger != Trigger.MANUAL
            updateStatus(gen) {
                it.copy(
                    running = false, current = null,
                    error = if (silent) shownError else spotifySyncError(e),
                    retryable = spotifyConnectionFailure(e), checking = false,
                )
            }
            save(gen, _status.value.lastSynced)
        } finally {
            // The slot frees only once this sync has fully unwound; the
            // pending ask, if any, takes it in the same moment, so a sync
            // asked for during a cancel never reads beside the cancelling
            // one and its status/save writes are already generation-dead.
            synchronized(this) {
                if (active === act) {
                    active = null
                    pending?.let { next ->
                        pending = null
                        if (next.trigger == Trigger.MANUAL) _status.update { it.copy(running = true) }
                        launchLocked(next)
                    }
                }
            }
        }
    }

    /**
     * A reconnect that arrived inside its gap waits the remainder out
     * beside the slot, then asks again for the same failed attempt. If a
     * newer attempt has happened meanwhile (the listener synced by hand),
     * the ask re-enters through the normal gates against that attempt; if
     * the failure already healed or the account changed, it drops. The
     * wait is capped at the gap, so a clock behind the kept attempt stamp
     * still heals after one real gap instead of waiting forever.
     */
    private fun scheduleReconnectLocked(request: Request, attemptStamp: Long, now: Long) {
        val waitMs = spotifyReconnectWaitMs(now, attemptStamp, RECONNECT_GAP_MS) ?: return
        reconnectTimer?.cancel()
        reconnectTimer = scope.launch {
            delay(waitMs)
            synchronized(this@SpotifySync) { if (reconnectTimer === coroutineContext[Job]) reconnectTimer = null }
            val status = _status.value
            if (!status.retryable || SpotifyWebPlayer.account() != request.cookie) return@launch
            arrive(request.copy(reconnectForAttempt = attemptStamp))
        }
    }

    /** Changed playlists or mixes are actually being read now: the sync may show as running. */
    private fun beginReading(gen: Long, current: String, index: Int, count: Int) {
        updateStatus(gen) { it.copy(running = true, checking = false, current = current, index = index, count = count) }
    }

    /**
     * Stops the running sync and forgets every waiting ask (disconnecting,
     * signing out). The slot itself frees when the sync finishes unwinding,
     * so a sync asked for immediately after queues behind the unwinding
     * instead of reading beside it; the generation bump already silences
     * the old sync's status, saves and sign-out report.
     */
    @Synchronized
    fun cancel() {
        generation++
        pending = null
        reconnectTimer?.cancel()
        reconnectTimer = null
        active?.job?.cancel()
        _status.update { it.copy(running = false, current = null, checking = false) }
    }

    private suspend fun run(gen: Long, cookie: String, force: Boolean, withMixes: Boolean) {
        // The saved state was read before the due check in sync(): started
        // before it's read, the one-time re-read below ran again.
        // One-time: playlists stored before credits were kept whole are
        // re-read once, so their songs are matched again and stored with
        // every performer named. Forgetting the kept revisions is what
        // makes the sync re-read them; the flag is saved with the sync.
        // The same once for a better search, so songs an earlier one left out come in.
        if ((!creditsReset || !matcherReset) && isCurrent(gen)) {
            creditsReset = true
            matcherReset = true
            LibraryStore.playlists.value.filter { it.spotifyId != null && it.spotifyRevision != null }.forEach { p ->
                LibraryStore.putSpotifyPlaylistRefs(p.spotifyId!!, p.name, p.songs, null, p.coverUrl)
            }
        }
        // Mixes are attempted at most once in this sync: a manual ask for
        // mixes landing while this sync runs without them waits as the
        // pending ask and brings them in its own sync, and one landing
        // while this sync is already bringing them is covered by this
        // attempt, failed or setting-off included, never retried at the end.
        if (withMixes) trySyncMixes(gen, cookie, force)
        updateStatus(gen) { it.copy(checking = true, current = null) }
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
        updateStatus(gen) { it.copy(checking = false, changed = stale.size, running = it.running || stale.isNotEmpty()) }
        stale.forEachIndexed { i, list ->
            updateStatus(gen) { it.copy(current = list.name, index = i + 1, count = stale.size) }
            val (items, revision) = SpotifyLibrary.tracks(cookie, list.id)
            // A song whose search failed is still to be looked for: the version isn't kept, so
            // the next sync reads the playlist again rather than leaving it out until it changes.
            val unasked = java.util.concurrent.atomic.AtomicInteger()
            val songs = matchAll(items) { unasked.incrementAndGet() }
            // Superseded mid-read (disconnect, another account): this
            // account's playlists no longer belong in Library.
            if (!isCurrent(gen)) return
            if (songs.isEmpty()) {
                // Nothing read or nothing found (a failed read, YouTube Music refusing searches):
                // the songs kept stay, and no version is kept, so the next sync reads it again
                // instead of holding an empty playlist as up to date for good.
                com.opentune.data.DebugLog.i(TAG, "${list.name}: no songs this time (${items.size} read); reading it again next sync")
                LibraryStore.putSpotifyPlaylistRefs(list.id, list.name, have[list.id]?.songs.orEmpty(), null, list.imageUrl)
            } else {
                LibraryStore.putSpotifyPlaylistRefs(list.id, list.name, songs, revision.takeIf { unasked.get() == 0 }, list.imageUrl)
            }
            if (android.os.SystemClock.elapsedRealtime() - savedAt >= SAVE_EVERY_MS) save(gen, _status.value.lastSynced)
        }
        // Only after the whole library was listed: a failed read must not empty Library.
        if (isCurrent(gen)) LibraryStore.dropSpotifyPlaylists(lists.mapTo(HashSet()) { it.id })
    }

    /** Mixes for Home, when the setting asks for them; attempted once per sync, never retried at its end. */
    private suspend fun trySyncMixes(gen: Long, cookie: String, force: Boolean) {
        if (!com.opentune.data.settings.AppSettings.ui.value.spotifyMixes) return
        try {
            syncMixes(gen, cookie, force)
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

    private suspend fun syncMixes(gen: Long, cookie: String, force: Boolean) {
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
            beginReading(gen, list.name, i + 1, lists.size)
            val (items, read) = SpotifyLibrary.tracks(cookie, list.id)
            out += Mix(list.id, list.name, list.owner, list.imageUrl, read, matchAll(items))
        }
        if (!isCurrent(gen)) return
        _mixes.value = out.filter { it.songs.size >= MIX_MIN }
        save(gen, _status.value.lastSynced)
    }

    /** A song's search, replaced in tests. */
    internal var search: suspend (Spotify.Track, answered: (Int) -> Unit) -> Song? = { track, answered -> PlaylistImport.find(track, answered) }

    /**
     * Each song found on YouTube Music, in order; ones not found are left out, and not searched
     * for again for a while.
     */
    internal suspend fun matchAll(items: List<SpotifyLibrary.Item>, onFailed: () -> Unit = {}): List<SongRef> = coroutineScope {
        val gate = Semaphore(PARALLEL)
        val shownGate = Semaphore(PARALLEL_SHOWN)
        val alone = Semaphore(1)
        /** [search] behind what the listener is doing: fewer at once while the app is on screen. */
        suspend fun quietly(ask: suspend () -> Song?): Song? {
            val asked = synchronized(this@SpotifySync) { active?.trigger } == Trigger.MANUAL
            val turn = if (!com.opentune.playback.AppOnScreen.shown.value) null else if (asked) shownGate else alone
            return com.opentune.data.QuietWork.run { if (turn == null) ask() else turn.withPermit { ask() } }
        }
        val now = System.currentTimeMillis()
        // Explicit songs are kept out of the answers then: not finding one says nothing of YouTube Music.
        fun hidden() = com.opentune.data.settings.AppSettings.library.value.hideExplicit
        items.map { item ->
            async {
                val ref = found[item.uri] ?: if (spotifyMissStands(missed[item.uri], now)) null else gate.withPermit {
                    val matched = try {
                        var given = 0
                        val hid = hidden()
                        // An empty answer may be YouTube Music turning searches away, or part of one that failed.
                        quietly { search(item.track) { given = it } }.also { if (it == null && given > 0 && !hid && !hidden()) missed[item.uri] = now }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (earlier[item.uri] == null) onFailed()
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

    private fun save(gen: Long, lastSynced: Long) {
        if (!isCurrent(gen)) return
        val f = file ?: return
        savedAt = android.os.SystemClock.elapsedRealtime()
        runCatching { f.write(json.encodeToString(Saved.serializer(), Saved(lastSynced, HashMap(found), _mixes.value, creditsReset, _status.value.lastAttempt, HashMap(missed), if (matcherReset) MATCHER else 0))) }
            .onFailure { Log.w(TAG, "couldn't save", it) }
    }
}

/** Raised when songs are looked for in more ways, so the ones not found before are looked for again. */
private const val MATCHER = 1

private const val MISS_MS = 7 * 24 * 60 * 60_000L

/**
 * Whether a song not found at [at] is still taken as not on YouTube Music: for a week, after
 * which it's searched for again the next time its playlist is read. A playlist that had changed
 * used to search for all its missing songs each time, hundreds of them in a long one.
 */
internal fun spotifyMissStands(at: Long?, now: Long): Boolean = at != null && now - at in 0 until MISS_MS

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

/**
 * How long a reconnect retry arriving at [now] must still wait before the
 * gap since the failed attempt is honoured, or null when it may run now.
 * The wait is capped at [gapMs]: a kept attempt stamp ahead of the clock
 * (the clock moved backwards) waits one real gap and then runs, instead of
 * the retry being held off by a stamp from the future.
 */
internal fun spotifyReconnectWaitMs(now: Long, lastAttempt: Long, gapMs: Long): Long? =
    if (spotifyReconnectDue(now, lastAttempt, gapMs)) null
    else (gapMs - (now - lastAttempt)).coerceIn(1, gapMs)

/**
 * Whether a manual ask is a repeated tap on a sync that just succeeded at
 * the listener's own ask, inside the manual floor of it: it does not scan
 * again and the status already on show answers it. A forced sync (signing
 * in), a manual ask after an error, and an ask already queued behind a
 * running sync because that sync would not do all of it always run.
 */
internal fun spotifyManualFloorBlocks(
    now: Long,
    lastManualSuccessAt: Long,
    force: Boolean,
    hasError: Boolean,
    queuedRemainder: Boolean,
    floorMs: Long,
): Boolean =
    !force && !hasError && !queuedRemainder &&
        lastManualSuccessAt > 0 && now - lastManualSuccessAt in 0 until floorMs

/** Where an ask landing while a sync runs goes; [promote] also makes the running sync the listener's own. */
internal enum class SpotifyArrival { DROP, PROMOTE, QUEUE, CANCEL_AND_QUEUE }

internal data class SpotifyArrivalDecision(val action: SpotifyArrival, val promote: Boolean)

/**
 * Places an ask that landed while a sync is running. The running sync
 * covers the ask only when it is the same account and will do everything
 * the ask wants: a forced re-read it is not doing, or mixes it is not
 * bringing (not-yet-attempted; mixes it already attempted, failed or
 * setting-off, are covered and never retried in the same sync), wait as
 * the pending ask. Another account's manual ask cancels the old account's
 * sync and queues behind its unwinding. A sync that already decided at its
 * gates not to read covers nothing, whatever it would have done.
 * [activeGatePassed] is null while that decision is still to come, in
 * which case promoting the sync is what lets a manual ask through its
 * gates.
 */
internal fun spotifyArrivalDecision(
    activeTrigger: SpotifySync.Trigger,
    activeForce: Boolean,
    activeWithMixes: Boolean,
    activeGatePassed: Boolean?,
    sameCookie: Boolean,
    trigger: SpotifySync.Trigger,
    force: Boolean,
    withMixes: Boolean,
): SpotifyArrivalDecision {
    val manual = trigger == SpotifySync.Trigger.MANUAL
    val promote = manual && activeTrigger != SpotifySync.Trigger.MANUAL
    if (!sameCookie) {
        return SpotifyArrivalDecision(
            if (manual) SpotifyArrival.CANCEL_AND_QUEUE else SpotifyArrival.QUEUE,
            promote = false,
        )
    }
    if (activeGatePassed == false) return SpotifyArrivalDecision(SpotifyArrival.QUEUE, promote = false)
    val covered = (!force || activeForce) && (!withMixes || activeWithMixes)
    return when {
        !covered -> SpotifyArrivalDecision(SpotifyArrival.QUEUE, promote)
        promote -> SpotifyArrivalDecision(SpotifyArrival.PROMOTE, promote = true)
        // A reconnect landing while another sync runs is not covered by
        // it: if that sync then fails, no second connection-returned
        // event is coming, so the retry queues and its gap gate decides.
        // Only a running reconnect already is this retry.
        trigger == SpotifySync.Trigger.RECONNECT && activeTrigger != SpotifySync.Trigger.RECONNECT ->
            SpotifyArrivalDecision(SpotifyArrival.QUEUE, promote = false)
        else -> SpotifyArrivalDecision(SpotifyArrival.DROP, promote = false)
    }
}
