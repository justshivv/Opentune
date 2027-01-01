package com.opentune.data

import com.opentune.data.innertube.Innertube
import com.opentune.data.innertube.InnertubeParser
import com.opentune.data.model.ArtistPage
import com.opentune.data.model.BrowseType
import com.opentune.data.model.HomeShelf
import com.opentune.data.model.MoodGenreSection
import com.opentune.data.model.PlaylistPrivacy
import com.opentune.data.model.SearchFilter
import com.opentune.data.model.SearchResult
import com.opentune.data.model.ShelfItem
import com.opentune.data.model.Song
import android.content.Context
import java.io.File
import kotlinx.coroutines.CoroutineScope
import com.opentune.data.history.History
import com.opentune.data.listenbrainz.ListenBrainz
import com.opentune.data.reco.HomeSeed
import com.opentune.data.reco.Recommendations
import com.opentune.data.releases.NewReleases
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.Recommender
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/** An album or playlist page, ready to show. */
/** YouTube Music answered a library request as though nobody were signed in on this phone. */
class LibrarySignedOut : Exception("YouTube Music says this phone isn't signed in")

@Serializable
data class Collection(
    val browseId: String,
    val title: String,
    val subtitle: String,
    val thumbnailUrl: String?,
    val songs: List<Song>,
    /**
     * Made by the signed-in account, so it can be edited; null when the page
     * didn't say. See [InnertubeParser.parsePlaylistOwned].
     */
    val owned: Boolean? = null,
    /** Who can see it, when the account owns it and the page said. */
    val privacy: PlaylistPrivacy? = null,
)

/**
 * One of the account's own playlists as it stands on YouTube Music, read to
 * bring a linked playlist up to date: every row, unfiltered, each with the
 * set-video-id that removing or moving it takes.
 */
class RemotePlaylist(val title: String, val privacy: PlaylistPrivacy?, val songs: List<Song>)

/**
 * The screens' one way into Innertube: every call runs off the main thread
 * and returns parsed models.
 */
object MusicRepository {
    private var homeFile: File? = null
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * What Home showed last time, kept on disk so the app opens on it, and the
     * [homeLocale] it was made for (none in copies saved before it was kept).
     */
    @Serializable
    private class SavedHome(val first: List<HomeShelf>, val more: List<HomeShelf> = emptyList(), val locale: String? = null)

    /**
     * The country and language Home is made for. YouTube's Home, charts, new releases
     * and moods differ by both, so what's kept of Home is kept per locale: after a move
     * to another country (a new SIM, a trip) Home is fetched for it, not shown for the old one.
     */
    fun homeLocale(): String = "${Innertube.currentRegion}-${Innertube.currentLanguage}"

    /**
     * The [homeLocale] of the Home [init] read from disk. A copy saved before the
     * locale was kept counts as this one's, so an update doesn't open on an empty Home.
     */
    @Volatile var savedHomeLocale: String? = null
        private set

    private val _homeMore = MutableStateFlow<List<HomeShelf>>(emptyList())

    /** The last "Mixed for you" read, and when, so the Radio tab opens on it at once. */
    @Volatile private var mixesCache: Fetched? = null

    /**
     * YouTube Music's mixes made for the signed-in account (see [RadioMixes] for how the
     * Radio page lays them out). Kept for half an hour; [fresh] reads them again. Signed
     * out, YouTube refuses the page, and this throws.
     */
    suspend fun mixedForYou(fresh: Boolean = false): List<HomeShelf> = io {
        mixesCache?.takeIf { !fresh && System.currentTimeMillis() - it.at < MIXES_TTL_MS }?.let { return@io it.shelves }
        val shelves = InnertubeParser.parseMixedForYou(Innertube.browse("FEmusic_mixed_for_you"))
        DebugLog.d("Radio", "mixed for you: " + shelves.joinToString { "${it.title} (${it.items.size})" })
        mixesCache = Fetched(shelves, System.currentTimeMillis())
        shelves
    }

    /** What [mixedForYou] last read, if anything, without going to the network. */
    fun cachedMixes(): List<HomeShelf>? = mixesCache?.shelves

    /**
     * Home's shelves past the first page. YouTube Music sends Home a few
     * shelves at a time; [home] returns the first batch at once and the rest
     * arrive here, page by page, while the first is already on screen.
     */
    val homeMore: StateFlow<List<HomeShelf>> = _homeMore.asStateFlow()

    private val _homeSeedSnapshot = MutableStateFlow<List<HomeShelf>?>(null)

    /**
     * The saved Home as [init] decoded it, published once for the opening
     * shell: the shell is composed before the decode lands, and this is
     * how its sections take the saved shelves' own titles and counts
     * while the dive is still over them. Null until the decode lands,
     * and forever when there is no saved Home, it will not read, it was
     * made for another country or language, or a fresh first page beat
     * it — in each case the shell keeps the shape the configuration
     * alone gave it. One publish, ever: the decode runs once, and the
     * shelves are the decoded list itself, not a copy.
     */
    val homeSeedSnapshot: StateFlow<List<HomeShelf>?> = _homeSeedSnapshot.asStateFlow()
    private val _seeds = MutableStateFlow<List<HomeSeed.Artist>>(emptyList())

    /**
     * The followed artists' songs Home seeds itself from while history is
     * short (see [HomeSeed]); Home makes mixes of them. Empty otherwise.
     */
    val seeds: StateFlow<List<HomeSeed.Artist>> = _seeds.asStateFlow()
    private var homeMoreJob: Job? = null
    /** Which [followHome] run owns [homeMore]; a frozen batch from an older run never lands. */
    private val homeMoreGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    /** The newest shelves composed while the opening held, waiting to land as one batch. */
    @Volatile private var frozenHomeMore: Pair<Int, List<HomeShelf>>? = null
    private var libraryWarmJob: Job? = null

    // The saved-Home seed's generation state. The decode now runs off the
    // main thread while Home's first load may already be running, so who
    // shows the seed depends on who lands first, and exactly one of them
    // does: before any load, the screen cache (the loader opens on it);
    // during a load, [homeMore] (the loader already exists and would never
    // see a cache put); after a fresh first page, nobody (the fresh page
    // supersedes the seed, and publishing it then would put last session's
    // shelves over this session's). [seedMore] is what stays of the seed
    // once the fresh first page arrives: its later shelves, deduplicated
    // against that page, until the follow-up publishes its own.
    private val seedLock = Any()
    private var homeLoadStarted = false
    private var freshFirstLanded = false
    private var seedShowing = false
    private var seedMore: List<HomeShelf> = emptyList()

    /**
     * Remembers where Home is kept, and reads the Home saved last time off
     * the main thread, so the app can open on it while the fresh one loads
     * without the decode standing in front of the first frame. [onSeed] is
     * called exactly once, on the reading thread, with the saved first page
     * (null when there is none or it will not read), the locale it was made
     * for, when it was saved, and whether it may go to the screen cache:
     * only when no Home load has started yet, because a loader that already
     * exists reads the cache once at creation and the seed reaches it
     * through [homeMore] instead. A seed made for another country or
     * language is not shown at all, as before.
     */
    fun init(
        context: Context,
        onSeed: (first: List<HomeShelf>?, locale: String?, savedAt: Long, cacheable: Boolean) -> Unit = { _, _, _, _ -> },
    ) {
        val f = File(context.filesDir, "home.json")
        homeFile = f
        scope.launch {
            val savedAt = runCatching { f.lastModified() }.getOrDefault(0L)
            val text = runCatching { f.readText() }.getOrNull()
            val saved = text?.let {
                runCatching { json.decodeFromString(SavedHome.serializer(), it) }.getOrNull()
                // Copies saved before Home had more pages were a bare list.
                    ?: runCatching { SavedHome(json.decodeFromString(ListSerializer(HomeShelf.serializer()), it)) }.getOrNull()
            }
            if (saved == null) {
                onSeed(null, null, savedAt, false)
                return@launch
            }
            val locale = saved.locale ?: homeLocale()
            var cacheable = false
            synchronized(seedLock) {
                // The shell's copy of the seed, under the same guard as
                // every other seed decision: only a seed this locale
                // would show, and only before a fresh page supersedes it.
                if (!freshFirstLanded && locale == homeLocale()) {
                    val seen = HashSet<String>()
                    val snapshot = (saved.first + saved.more)
                        .filter { it.items.isNotEmpty() && seen.add(it.dedupeKey()) }
                    _homeSeedSnapshot.value = snapshot
                    OpeningTrace.noteSeedSnapshot(
                        snapshot.size,
                        snapshot.sumOf { it.items.size },
                    )
                }
                savedHomeLocale = locale
                homeSavedAt = savedAt
                if (!freshFirstLanded && locale != homeLocale()) {
                    // Another country's seed never shows through homeMore,
                    // but it still belongs in the screen cache under its own
                    // locale: the country may only be known once the
                    // activity sets it, and then the loader's key matches.
                    cacheable = !homeLoadStarted
                } else if (!freshFirstLanded) {
                    homeMoreLocale = locale
                    if (homeLoadStarted) {
                        // The loader is already running on placeholders: the
                        // whole saved page shows through homeMore, first
                        // page and later shelves deduplicated as one list.
                        val seen = HashSet<String>()
                        _homeMore.value = (saved.first + saved.more)
                            .filter { it.items.isNotEmpty() && seen.add(it.dedupeKey()) }
                        seedMore = saved.more
                        seedShowing = true
                    } else {
                        _homeMore.value = saved.more
                        cacheable = true
                    }
                }
            }
            onSeed(saved.first, locale, savedAt, cacheable)
        }
    }

    /** When the saved Home was fetched, so an open can tell a recent page from a stale one. */
    @Volatile var homeSavedAt: Long = 0L
        private set

    private val homeRefreshRequested = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Keep visible content until refreshed recommendations arrive. */
    fun refreshHomeRecommendations() {
        homeRefreshRequested.set(true)
        homeRefreshes.incrementAndGet()
    }

    /** Picks made ahead by [refreshPicks], for the reload that follows to show the same ones. */
    @Volatile private var nextPicks: kotlinx.coroutines.Deferred<List<HomeShelf>>? = null

    /**
     * Home pulled down: new picks off the next recent song, straight away, without
     * waiting for the rest of the page. The reload that follows takes these same picks.
     */
    fun refreshPicks(): kotlinx.coroutines.Deferred<List<HomeShelf>> {
        refreshHomeRecommendations()
        val engine = AppSettings.playback.value.recommender
        return scope.async {
            try { radioShelf(engine) } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
        }.also { nextPicks = it }
    }

    /** How many times Home has been refreshed: each refresh seeds its picks from a different recent song. */
    private val homeRefreshes = java.util.concurrent.atomic.AtomicInteger(0)
    /**
     * Mixed into the picks' shuffle, different each time the app starts: with the refresh
     * count alone, every launch drew the same songs in the same order off the same last song.
     */
    private val launchShuffle = kotlin.random.Random.nextInt(1, Int.MAX_VALUE / 2)
    /** The songs the last picks shelf showed, so a refresh brings new ones forward. */
    @Volatile private var lastPicks: Set<String> = emptySet()

    /** The [homeLocale] [homeMore] was made for. */
    @Volatile private var homeMoreLocale: String? = null

    suspend fun home(): List<HomeShelf> = io {
        synchronized(seedLock) { homeLoadStarted = true }
        // The account store reads on the startup lane now: wait for it
        // (bounded) so this load is made with the signed-in cookie rather
        // than as a guest and then again when the account lands. A store
        // that never lands costs this wait once and Home loads as a guest,
        // with the account watch reloading it if sign-in publishes later.
        kotlinx.coroutines.withTimeoutOrNull(ACCOUNT_WAIT_MS) { Core.awaitAccountReady() }
        val locale = homeLocale()
        if (homeMoreLocale != null && homeMoreLocale != locale) {
            // Another country's shelves don't stay up while this one's load.
            homeMoreJob?.cancelAndJoin()
            homeMoreGeneration.incrementAndGet()
            // While the opening holds, the face on screen stays: the new
            // country's batch replaces it whole at landing, and if the load
            // fails the saved shelves stand rather than an empty page.
            if (!OpeningGate.holding.value) _homeMore.value = emptyList()
            // The seed was made for the old locale: none of it stays, not
            // even the later shelves the fresh page would have kept.
            synchronized(seedLock) {
                seedShowing = false
                seedMore = emptyList()
            }
        }
        homeMoreLocale = locale
        if (homeRefreshRequested.getAndSet(false)) {
            // Join before invalidating, so an older load cannot repopulate stale caches.
            homeMoreJob?.cancelAndJoin()
            homeMoreGeneration.incrementAndGet()
            extrasCache.clear()
            seedCache = null
        }
        // Personal picks are made alongside the feed but never hold it back:
        // the browse shelves return as soon as they land, and the picks join
        // through [homeMore] (their RADIO slot in [followHome]) when ready,
        // still bounded by the same 5s cap. A refresh's picks made ahead are
        // the same ones, so the shelf the pull showed is the shelf that stays.
        val ahead = nextPicks.also { nextPicks = null }
        val personal = scope.async {
            ahead?.let { kotlinx.coroutines.withTimeoutOrNull(5_000) { it.await() } }?.takeIf { it.isNotEmpty() }
                ?.also {
                    // Kept only for the locale they were asked in: a move to
                    // another country meanwhile must not file them under it.
                    if (homeLocale() == locale) extrasCache[HomeSource.RADIO] = Fetched(it, System.currentTimeMillis(), locale = locale)
                }
                ?: kotlinx.coroutines.withTimeoutOrNull(5_000) {
                    try { extraShelves(HomeSource.RADIO) } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
                }.orEmpty()
        }
        val response = try {
            Innertube.browse("FEmusic_home")
        } catch (e: Exception) {
            // No first page, no follow-up to join: the picks don't run on alone.
            personal.cancel()
            throw e
        }
        val first = InnertubeParser.parseHome(response).filter { it.items.isNotEmpty() }
        // The fresh first page supersedes the saved seed: what stays of it
        // is only its later shelves, deduplicated against this page, so no
        // shelf shows twice in the frames before the follow-up publishes.
        // A seed still decoding after this point is dropped on arrival.
        synchronized(seedLock) {
            freshFirstLanded = true
            if (seedShowing) {
                seedShowing = false
                val seen = first.mapTo(HashSet()) { it.dedupeKey() }
                _homeMore.value = seedMore.filter { it.items.isNotEmpty() && seen.add(it.dedupeKey()) }
                seedMore = emptyList()
            }
        }

        // In the exported log, so a Home that looks wrong can be compared with what YouTube sent.
        DebugLog.d("Home", "first page: " + first.joinToString { "${it.title} (${it.items.size}${if (it.personal) ", for the account" else ""})" })
        homeMoreJob?.cancel()
        homeMoreJob = scope.launch { followHome(first, InnertubeParser.sectionListContinuation(response), locale, personal) }
        first
    }

    /**
     * Fills in the rest of Home while its first page is on screen.
     *
     * YouTube only pages Home further for a signed-in account; signed out,
     * the first page is all it sends, about three shelves. So besides those
     * pages, Home takes shelves from other places: while history is short,
     * songs from the artists followed (the welcome's picks); a radio off the last song
     * played, albums, singles and similar artists for the artists played
     * most, new releases, the charts, Explore, and playlists for a couple of
     * moods and genres. They load side by side and are shown in that fixed
     * order as each one lands.
     *
     * The shelves from the last load stay up until the first new batch
     * arrives, so a refresh doesn't empty the bottom of the page.
     */
    private suspend fun followHome(
        first: List<HomeShelf>,
        token: String?,
        locale: String,
        personal: kotlinx.coroutines.Deferred<List<HomeShelf>>,
    ) = coroutineScope {
        val generation = homeMoreGeneration.incrementAndGet()
        val lock = Any()
        val pages = mutableListOf<HomeShelf>()
        val extras = arrayOfNulls<List<HomeShelf>>(HomeSource.entries.size)
        // Publishes are batched: the first lands at once, the rest at most
        // one per [HOME_PUBLISH_BATCH_MS], so ten sources finishing together
        // recompose Home once, not ten times in steps. A pending batch is a
        // child of this scope, so the last one always lands before the save
        // below reads what Home holds.
        var lastPublishAt = 0L
        var publishPending: Job? = null
        var flushArmed = false
        fun publishLocked() {
            // A superseded run publishes nothing, frozen or not.
            if (generation != homeMoreGeneration.get()) return
            val seen = first.mapTo(HashSet()) { it.dedupeKey() }
            // Rows of videos are kept apart, so two never sit one under the other.
            val composed = HomeVideos.spacedApart(
                (pages + extras.filterNotNull().flatten()).filter { it.items.isNotEmpty() && seen.add(it.dedupeKey()) },
                after = first.lastOrNull(),
            )
            // While the opening holds the screen, nothing publishes into its
            // frames: pages and sources keep landing here, off the main
            // thread, and the whole accumulation lands as one batch when the
            // gate opens. The accumulation is bounded by construction (the
            // capped pages plus the fixed sources), and a source that fails
            // simply never adds its shelves, as before.
            if (OpeningGate.holding.value && generation == homeMoreGeneration.get()) {
                frozenHomeMore = generation to composed
                if (!flushArmed) {
                    flushArmed = true
                    OpeningGate.afterOpening {
                        synchronized(lock) {
                            val frozen = frozenHomeMore
                            if (frozen != null && frozen.first == generation &&
                                generation == homeMoreGeneration.get()
                            ) {
                                frozenHomeMore = null
                                lastPublishAt = System.currentTimeMillis()
                                OpeningTrace.notePublish("homeMore")
                                _homeMore.value = frozen.second
                            }
                        }
                    }
                }
                return
            }
            if (frozenHomeMore?.first == generation) frozenHomeMore = null
            lastPublishAt = System.currentTimeMillis()
            OpeningTrace.notePublish("homeMore")
            _homeMore.value = composed
        }
        fun publish() {
            synchronized(lock) {
                // Frozen: compose the accumulation now, publish none of it.
                if (OpeningGate.holding.value) {
                    publishPending?.cancel()
                    publishPending = null
                    publishLocked()
                    return
                }
                val wait = HOME_PUBLISH_BATCH_MS - (System.currentTimeMillis() - lastPublishAt)
                if (lastPublishAt == 0L || wait <= 0) {
                    publishPending?.cancel()
                    publishPending = null
                    publishLocked()
                } else if (publishPending == null) {
                    publishPending = launch {
                        delay(wait)
                        synchronized(lock) {
                            publishPending = null
                            publishLocked()
                        }
                    }
                }
            }
        }
        launch {
            var next = token
            var count = 0
            while (next != null && count < MAX_HOME_PAGES) {
                val response = try {
                    Innertube.browseContinuation(next)
                } catch (e: Exception) {
                    ensureActive()
                    DebugLog.w("MusicRepository", "Home page ${count + 2} failed", e)
                    break
                }
                ensureActive()
                synchronized(lock) { pages += InnertubeParser.parseHomeContinuation(response) }
                publish()
                next = InnertubeParser.sectionListContinuation(response)
                count++
            }
        }
        // Extra sources fetch a few at a time, in their shown order, instead
        // of ten requests at once on a weak connection. The picks are already
        // running (see [home]), so waiting for them holds no fetch slot; if
        // they came back empty, the RADIO source is asked again as before.
        val fetchGate = Semaphore(HOME_EXTRAS_PARALLEL)
        HomeSource.entries.forEach { source ->
            launch {
                val shelves = if (source == HomeSource.RADIO) {
                    personal.await().ifEmpty { fetchGate.withPermit { extraShelves(source) } }
                } else {
                    fetchGate.withPermit { extraShelves(source) }
                }
                synchronized(lock) { extras[source.ordinal] = shelves }
                publish()
            }
        }
    }.also {
        // Still frozen at the end: save what was composed, not the older
        // face the opening is holding; it lands on screen at the gate.
        val frozen = frozenHomeMore?.takeIf { it.first == homeMoreGeneration.get() }?.second
        saveHome(SavedHome(first, frozen ?: _homeMore.value, locale))
    }

    /** Where Home's extra shelves come from, in the order they're shown. */
    private enum class HomeSource { SEED, RADIO, VIDEOS, LISTENBRAINZ, ARTISTS, NEW_RELEASES, LIVE, CHARTS, EXPLORE, MOODS }

    private class Fetched(
        val shelves: List<HomeShelf>,
        val at: Long,
        val engine: Recommender = AppSettings.playback.value.recommender,
        /** Charts, new releases and moods are a country's own: not reused in another. */
        val locale: String = homeLocale(),
    )
    private val extrasCache = java.util.concurrent.ConcurrentHashMap<HomeSource, Fetched>()

    /**
     * One source's shelves; reused for [EXTRAS_FRESH_MS] so opening Home
     * again doesn't fetch twenty pages. A source that fails just adds nothing.
     */
    private suspend fun extraShelves(source: HomeSource): List<HomeShelf> {
        // Signed-in Home already supplies the account's interests. Do not bury them
        // under generic charts and rotating moods from the guest feed.
        if (com.opentune.data.account.AccountStore.signedIn.value &&
            source in setOf(HomeSource.CHARTS, HomeSource.EXPLORE, HomeSource.MOODS, HomeSource.NEW_RELEASES)) return emptyList()
        if (History.records.value.isNotEmpty() && source in setOf(HomeSource.CHARTS, HomeSource.EXPLORE)) return emptyList()
        val now = System.currentTimeMillis()
        val engine = AppSettings.playback.value.recommender
        val locale = homeLocale()
        val cached = extrasCache[source]?.takeIf {
            (source != HomeSource.RADIO || it.engine == engine) && it.locale == locale
        }
        // The seed follows whoever is followed now, so it keeps its own cache.
        if (source != HomeSource.SEED) cached?.takeIf { now - it.at < EXTRAS_FRESH_MS }?.let { return it.shelves }
        val shelves = try {
            when (source) {
                HomeSource.SEED -> seedShelves()
                HomeSource.RADIO -> radioShelf(engine)
                HomeSource.LISTENBRAINZ -> listenBrainzShelf()
                HomeSource.VIDEOS -> videoShelves().filter { it.title == videosTitle() }
                HomeSource.LIVE -> videoShelves().filter { it.title == liveTitle() }
                HomeSource.ARTISTS -> artistShelves()
                HomeSource.NEW_RELEASES -> shelvesOf("FEmusic_new_releases")
                HomeSource.CHARTS -> chartShelves()
                HomeSource.EXPLORE -> shelvesOf("FEmusic_explore")
                HomeSource.MOODS -> moodShelves()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DebugLog.w("MusicRepository", "Home's ${source.name.lowercase()} shelves failed", e)
            return cached?.shelves.orEmpty()
        }
        extrasCache[source] = Fetched(shelves, now, engine, locale)
        return shelves
    }

    private suspend fun shelvesOf(browseId: String): List<HomeShelf> {
        val response = Innertube.browse(browseId)
        return InnertubeParser.parseHome(response).ifEmpty { InnertubeParser.parseHomeContinuation(response) }
            .filter { it.items.isNotEmpty() }
    }

    private var seedCache: Pair<List<String>, Fetched>? = null

    /**
     * "Because you like …": while history is short, the top songs of the
     * artists followed most recently and YouTube Music's radio off each,
     * so a new install's Home starts from the artists picked in the
     * welcome. The same songs make Home's seeded mixes ([seeds]).
     */
    private suspend fun seedShelves(): List<HomeShelf> = coroutineScope {
        val artists = HomeSeed.artists(NewReleases.followed.value, History.records.value.size)
        val ids = artists.map { it.browseId }
        val now = System.currentTimeMillis()
        val cached = seedCache?.takeIf { it.first == ids && it.second.locale == homeLocale() && now - it.second.at < EXTRAS_FRESH_MS }
        if (cached != null) return@coroutineScope cached.second.shelves
        val seeds = artists.map { a ->
            async {
                try {
                    val page = InnertubeParser.parseArtistPage(Innertube.browse(a.browseId))
                    val top = ContentFilter.songs(page.songs)
                    val radio = top.firstOrNull()?.let { runCatching { Recommendations.youtube(it.videoId) }.getOrNull() }.orEmpty()
                    HomeSeed.Artist(a.browseId, page.name ?: a.name, top, radio)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DebugLog.w("MusicRepository", "Couldn't seed Home from ${a.name}", e)
                    null
                }
            }
        }.awaitAll().filterNotNull()
        // The seeds publish with the same freeze as the shelves they feed:
        // composed during the opening, shown from the landing batch on.
        if (OpeningGate.holding.value) {
            val generation = homeMoreGeneration.get()
            OpeningGate.afterOpening {
                if (generation == homeMoreGeneration.get()) _seeds.value = seeds
            }
        } else {
            _seeds.value = seeds
        }
        val shelves = listOfNotNull(HomeSeed.quickPicks(seeds, launchShuffle + homeRefreshes.get()))
        seedCache = ids to Fetched(shelves, now)
        shelves
    }

    /**
     * "Because you played …": what the chosen recommendation engine (YouTube
     * Music, Spotify or JioSaavn) suggests after the last song heard.
     */
    private suspend fun radioShelf(engine: Recommender): List<HomeShelf> {
        // A hidden song or artist isn't a seed for more of the same.
        val hidden = com.opentune.data.library.LibraryStore.hidden.value
        // Each refresh turns to the next of the last few songs heard, so pulling
        // Home down brings different picks, not the same radio again.
        val recent = History.records.value.asSequence()
            .filter { !hidden.hides(it.videoId, it.artist) }
            .distinctBy { it.videoId }
            .take(RECENT_SEEDS)
            .toList()
        if (recent.isEmpty()) return emptyList()
        val turn = homeRefreshes.get()
        val last = recent[turn % recent.size]
        val result = Recommendations.after(last.toSong(), engine)
        val heard = recent.mapTo(HashSet()) { it.videoId }
        val fresh = result.songs.filter { it.videoId != last.videoId && it.videoId !in heard }
        // What the last shelf showed goes to the back, and the order changes with each refresh.
        val (seen, unseen) = fresh.partition { it.videoId in lastPicks }
        val songs = if (engine == Recommender.SPOTIFY) fresh.take(20)
        else (unseen.shuffled(kotlin.random.Random(launchShuffle + turn)) + seen).take(20)
        if (songs.isEmpty() || (engine != Recommender.SPOTIFY && songs.size < 4)) return emptyList()
        lastPicks = songs.mapTo(HashSet()) { it.videoId }
        val items = songs.map { ShelfItem(it.title, it.artist, it.thumbnailUrl, it.videoId, null) }
        val by = if (result.engine == Recommender.YOUTUBE) "Picked for you" else com.opentune.i18n.Tr.f("Picked by {0}", result.engine.label)
        return listOf(HomeShelf(com.opentune.i18n.Tr.f("Because you played {0}", last.title), items, by))
    }

    /**
     * ListenBrainz's picks for the signed-in user, each found on YouTube
     * Music so it plays like any other song. Nothing until ListenBrainz has
     * enough listens to recommend from.
     */
    private suspend fun listenBrainzShelf(): List<HomeShelf> = coroutineScope {
        if (ListenBrainz.account.value == null) return@coroutineScope emptyList()
        val picks = ListenBrainz.recommendations(MAX_PICKS)
        val gate = kotlinx.coroutines.sync.Semaphore(4)
        val songs = picks.map { pick ->
            async {
                gate.acquire()
                try {
                    runCatching {
                        val response = Innertube.search("${pick.title} ${pick.artist}", SearchFilter.SONGS.params)
                        InnertubeParser.parseSearchPage(response, includeVideos = false).rows
                            .firstNotNullOfOrNull { (it as? SearchResult.Track)?.song }
                    }.getOrNull()
                } finally {
                    gate.release()
                }
            }
        }.awaitAll().filterNotNull().distinctBy { it.videoId }
            .let { com.opentune.data.library.LibraryStore.hidden.value.songs(it) }
        if (songs.size < 4) return@coroutineScope emptyList()
        val items = songs.map { ShelfItem(it.title, it.artist, it.thumbnailUrl, it.videoId, null) }
        listOf(HomeShelf("Recommended by ListenBrainz", items, "From your listens"))
    }

    /** Albums, singles and look-alikes for the two artists played most this month. */
    private suspend fun artistShelves(): List<HomeShelf> = coroutineScope {
        val since = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
        // A hidden artist gets no shelves of their own.
        val hidden = com.opentune.data.library.LibraryStore.hidden.value
        val top = History.replay(History.records.value, since).topArtists.filterNot { hidden.hidesArtist(it.title) }.take(2)
        val personal = personalArtists()
        val topShelf = if (personal.isEmpty()) emptyList() else listOf(HomeShelf("Your top artists", personal.map {
            ShelfItem(it.name, "From your listening", it.thumbnailUrl, null, it.browseId)
        }))
        topShelf + top.map { entry ->
            async {
                try {
                    val song = entry.song ?: return@async emptyList()
                    val id = artistIdFor(song) ?: return@async emptyList()
                    val page = personalArtistPage(id)
                    val name = page.name ?: entry.title
                    page.sections
                        // Cards that open a page: albums, singles, playlists, artists.
                        .filter { shelf -> shelf.items.isNotEmpty() && shelf.items.all { it.browseId != null } }
                        .take(3)
                        .map { it.copy(subtitle = com.opentune.i18n.Tr.f("Because you like {0}", name)) }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { emptyList<HomeShelf>() }
            }
        }.awaitAll().flatten()
    }

    /**
     * "Music videos for you" and "Live performances": the music videos and live performances of
     * the artists played most, else those followed, else those popular in the listener's country,
     * a turn each ([HomeVideos]). Signed in or out, so Home always has videos, as YouTube's own
     * Home only sometimes does.
     */
    private fun videosTitle() = com.opentune.i18n.Tr.t("Music videos for you")
    private fun liveTitle() = com.opentune.i18n.Tr.t("Live performances")

    private suspend fun videoShelves(): List<HomeShelf> = coroutineScope {
        val hidden = com.opentune.data.library.LibraryStore.hidden.value
        val played = personalArtists().map { it.browseId to it.name }
        val followed = NewReleases.followed.value.sortedByDescending { it.followedAt }.map { it.browseId to it.name }
        var artists = (played + followed).distinctBy { it.first }.filterNot { hidden.hidesArtist(it.second) }.take(VIDEO_ARTISTS)
        if (artists.size < 3) {
            val popular = runCatching { popularArtists(Innertube.currentRegion).artists }.getOrDefault(emptyList())
            artists = (artists + popular.map { it.browseId to it.name }).distinctBy { it.first }
                .filterNot { hidden.hidesArtist(it.second) }.take(VIDEO_ARTISTS)
        }
        val slots = kotlinx.coroutines.sync.Semaphore(3)
        val pages = artists.map { (id, _) ->
            async {
                slots.acquire()
                try { personalArtistPage(id) } catch (e: CancellationException) { throw e } catch (_: Exception) { null } finally { slots.release() }
            }
        }.awaitAll().filterNotNull()
        HomeVideos.shelves(
            pages,
            videosTitle = videosTitle(),
            liveTitle = liveTitle(),
        ).map { shelf -> shelf.copy(items = shelf.items.filterNot { hidden.hides(it.videoId, it.subtitle) }) }
            .filter { it.items.size >= 3 }
    }

    private val personalArtistPages = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, ArtistPage>>()
    private val personalArtistLocks = Array(8) { kotlinx.coroutines.sync.Mutex() }
    private suspend fun personalArtistPage(id: String): ArtistPage {
        val key = id + ":" + java.util.Locale.getDefault().language
        return personalArtistLocks[key.hashCode().ushr(1) % personalArtistLocks.size].withLock {
            val now = System.currentTimeMillis()
            personalArtistPages[key]?.takeIf { now - it.first < 6 * 60 * 60_000L }?.let { return@withLock it.second }
            val page = InnertubeParser.parseArtistPage(Innertube.browse(id))
            if (personalArtistPages.size >= 64) personalArtistPages.clear()
            personalArtistPages[key] = now to page
            page
        }
    }

    private val personalArtistIds = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** A representative song is retained even in artist aggregates and old history is resolved lazily. */
    suspend fun personalArtists(): List<ExploreFeed.Artist> = coroutineScope {
        val hidden = com.opentune.data.library.LibraryStore.hidden.value
        val since = System.currentTimeMillis() - 90L * 86_400_000
        val slots = kotlinx.coroutines.sync.Semaphore(3)
        History.replay(History.records.value, since).topArtists
            .filterNot { hidden.hidesArtist(it.title) }.take(12).map { entry -> async {
                slots.acquire()
                try {
                    val song = entry.song ?: return@async null
                    val id = personalArtistIds[entry.key] ?: artistIdFor(song)?.also {
                        if (personalArtistIds.size > 100) personalArtistIds.clear()
                        personalArtistIds[entry.key] = it
                    } ?: return@async null
                    val portrait = try { personalArtistPage(id).thumbnailUrl } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                    ExploreFeed.Artist(id, entry.title, portrait)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
                finally { slots.release() }
            } }.awaitAll().filterNotNull().distinctBy { it.browseId }
    }

    /** Playlists for two moods or genres, a different pair each day. */
    private suspend fun moodShelves(): List<HomeShelf> = coroutineScope {
        val moods = InnertubeParser.parseMoodAndGenres(Innertube.browse("FEmusic_moods_and_genres"))
            .flatMap { it.items }
        if (moods.isEmpty()) return@coroutineScope emptyList()
        val day = (System.currentTimeMillis() / (24 * 60 * 60 * 1000)).toInt()
        listOf(day, day * 7 + 3).map { (it % moods.size + moods.size) % moods.size }.distinct().map { i ->
            async {
                val mood = moods[i]
                val response = Innertube.browse(mood.browseId, mood.params)
                InnertubeParser.parseHome(response).ifEmpty { InnertubeParser.parseHomeContinuation(response) }
                    .filter { it.items.isNotEmpty() }
                    .take(2)
                    .map { it.copy(subtitle = mood.title) }
            }
        }.awaitAll().flatten()
    }

    /** Shelves from different artists or moods may share a title like "Albums". */
    private fun HomeShelf.dedupeKey() = "${subtitle.lowercase()}|${title.lowercase()}"

    private fun saveHome(saved: SavedHome) {
        val f = homeFile ?: return
        runCatching {
            val tmp = File(f.parentFile, "home.json.tmp")
            tmp.writeText(json.encodeToString(SavedHome.serializer(), saved))
            tmp.renameTo(f)
            homeSavedAt = f.lastModified()
        }
    }

    /** How long Home's first load waits for the account store before loading as a guest. */
    private const val ACCOUNT_WAIT_MS = 3_000L
    private const val MAX_HOME_PAGES = 8
    /** Extra Home sources fetched at once; the rest wait their turn in shown order. */
    private const val HOME_EXTRAS_PARALLEL = 4
    /** The shortest gap between two [homeMore] publishes after the first. */
    private const val HOME_PUBLISH_BATCH_MS = 150L
    private const val MIXES_TTL_MS = 30 * 60_000L
    private const val EXTRAS_FRESH_MS = 30 * 60 * 1000L

    /** How many artists Home's video rows are made from. */
    private const val VIDEO_ARTISTS = 6
    /** How many recent songs Home's picks take turns to start from. */
    private const val RECENT_SEEDS = 6
    private const val MAX_PICKS = 16

    /**
     * Where a YouTube or YouTube Music [url] leads: a podcast show, playlist, channel or song.
     * YouTube Music is asked first, as it knows a podcast's playlist link is a show; YouTube's own
     * site next, as only it knows channel handles (@name, /c/name, /user/name). Null when
     * neither knows the link.
     */
    suspend fun resolveLink(url: String): com.opentune.data.innertube.ResolvedLink? = io {
        val clean = ChannelLink.base(url)
        suspend fun ask(call: suspend (String) -> kotlinx.serialization.json.JsonObject) = try {
            InnertubeParser.parseResolvedUrl(call(clean))
        } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
        ask(Innertube::resolveMusicUrl) ?: ask(Innertube::resolveWebUrl)
    }

    /** A charts page and the country it is for, as a two-letter code. */
    class Charts(val country: String?, val page: kotlinx.serialization.json.JsonObject)

    /**
     * The charts a listener in [country] should see: that country's own, else
     * those of a big market of the phone's [language]. Never the global charts,
     * which YouTube answers a country without charts of its own with, and whose
     * top artists are nearly all Indian film singers (see [ChartRegion]).
     */
    suspend fun localCharts(
        country: String? = Innertube.currentRegion,
        language: String = Innertube.currentLanguage,
    ): Charts = io {
        val asked = country?.uppercase(java.util.Locale.ROOT)?.takeIf { it.length == 2 && it != ChartRegion.GLOBAL }
        if (asked != null) {
            val page = try { Innertube.charts(asked) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            if (page != null) {
                // A page without the country menu can't say it fell back: taken at its word.
                val shown = InnertubeParser.chartCountry(page)
                if (shown == null || shown == asked) return@io Charts(asked, page)
            }
        }
        val instead = ChartRegion.fallback(language).takeIf { it != asked } ?: "US"
        val page = Innertube.charts(instead)
        Charts(InnertubeParser.chartCountry(page)?.takeIf { it != ChartRegion.GLOBAL } ?: instead, page)
    }

    /** The local charts as shelves, for Home and Explore. */
    suspend fun chartShelves(): List<HomeShelf> = io {
        val page = localCharts().page
        ContentFilter.shelves(
            InnertubeParser.parseHome(page).ifEmpty { InnertubeParser.parseHomeContinuation(page) }
                .filter { it.items.isNotEmpty() },
        )
    }

    /** Artists to start a new listener from, and the country whose charts they came from. */
    data class PopularArtists(val country: String?, val artists: List<ExploreFeed.Artist>)

    /**
     * Popular artists for a listener in [country] (an ISO code, or null): its
     * charts' "Top artists", or those of a country of the phone's language when
     * it has no charts. In India, the artists of the listener's own language
     * come first, by the phone's language or else the [state] they're in.
     */
    suspend fun popularArtists(
        country: String?,
        state: String? = null,
        language: String = Innertube.currentLanguage,
    ): PopularArtists = io {
        val charts = localCharts(country, language)
        val national = ExploreFeed.artistsOf(InnertubeParser.parseHome(charts.page))
        val own = if (charts.country == "IN") {
            ChartRegion.indianLanguage(language, state)?.let { lang ->
                try { languageArtists(lang) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    DebugLog.w("MusicRepository", "${lang.name.lowercase()} artists failed", e)
                    emptyList()
                }
            }.orEmpty()
        } else emptyList()
        PopularArtists(charts.country, (own + national).distinctBy { it.browseId })
    }

    /**
     * The artists most often on an Indian language's weekly top list, with
     * their photos off their pages; a page that's slow or fails leaves its
     * artist without one rather than holding the rest up.
     */
    private suspend fun languageArtists(language: ChartRegion.IndianLanguage): List<ExploreFeed.Artist> = coroutineScope {
        val songs = InnertubeParser.parsePlaylistShelf(Innertube.browse("VL${language.playlistId}"))?.songs.orEmpty()
        // Grouping keeps the order of first appearance, and the sort is stable: ties keep the list's order.
        songs.filter { it.artistId?.startsWith("UC") == true }
            .groupBy { it.artistId!! }
            .entries.sortedByDescending { it.value.size }
            .take(LANGUAGE_ARTISTS)
            .map { (id, rows) ->
                async {
                    val page = try {
                        kotlinx.coroutines.withTimeoutOrNull(ARTIST_PAGE_WAIT_MS) { artist(id) }
                    } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                    val credited = rows.first().artist.split(", ", " & ").first().trim()
                    ExploreFeed.Artist(id, page?.name?.takeIf(String::isNotBlank) ?: credited, page?.thumbnailUrl)
                }
            }.awaitAll()
    }

    private const val LANGUAGE_ARTISTS = 16
    private const val ARTIST_PAGE_WAIT_MS = 8_000L

    suspend fun moodsAndGenres(): List<MoodGenreSection> = io {
        InnertubeParser.parseMoodAndGenres(Innertube.browse("FEmusic_moods_and_genres"))
    }

    /** A mood or genre page is laid out like Home: carousels of playlists. */
    suspend fun shelves(browseId: String, params: String?): List<HomeShelf> = io {
        val response = Innertube.browse(browseId, params)
        ContentFilter.shelves(
            InnertubeParser.parseHome(response).ifEmpty { InnertubeParser.parseHomeContinuation(response) }
                .filter { it.items.isNotEmpty() },
        )
    }

    suspend fun search(query: String, filter: SearchFilter): List<SearchResult> = io {
        if (filter == SearchFilter.ALL) return@io ContentFilter.results(mixed(query))
        val page = InnertubeParser.parseSearchPage(Innertube.search(query, filter.params), includeVideos = filter == SearchFilter.VIDEOS)
        ContentFilter.results(songsOrVideos(query, filter, page) { Innertube.search(query, SearchFilter.VIDEOS.params) }.rows)
    }

    /**
     * The All page: YouTube Music's own, with the songs its suggestions and its Songs page have for
     * the same words (see [MixedSearch]). The three are asked for at once; the other two only add,
     * so one that fails or is slow holds nothing up for long.
     */
    private suspend fun mixed(query: String): List<SearchResult> = coroutineScope {
        val songs = async { songsOrNull { InnertubeParser.parseSearchSongs(Innertube.search(query, SearchFilter.SONGS.params)) } }
        val suggested = async { songsOrNull { suggested(query).songs } }
        val signedOut = async { signedOutSongs(query) }
        val page = try {
            InnertubeParser.parseSearchPage(Innertube.search(query))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val found = songs.await()
            if (found.isNullOrEmpty()) { suggested.cancel(); throw e }
            InnertubeParser.SearchPage(emptyList(), null)
        }
        // Each on its own: a slow Songs page doesn't cost the suggested songs, nor the other way round.
        val end = android.os.SystemClock.elapsedRealtime() + MORE_SONGS_MS
        suspend fun soon(found: kotlinx.coroutines.Deferred<List<Song>?>): List<Song> =
            kotlinx.coroutines.withTimeoutOrNull((end - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1)) { found.await() }.orEmpty()
        val guesses = soon(suggested)
        val more = soon(songs)
        val open = soon(signedOut)
        songs.cancel(); suggested.cancel(); signedOut.cancel()
        val own = page.rows.mapNotNull { it.song() } + guesses + more
        val left = MixedSearch.leftOut(query, open, own)
        // Goes to the top, as a suggestion does, only when the account has no song the words name.
        if (own.none { MixedSearch.names(query, it) }) MixedSearch.merged(query, page, left + guesses, more)
        else MixedSearch.merged(query, page, guesses, left + more)
    }

    private fun SearchResult.song(): Song? = when (this) {
        is SearchResult.TopTrack -> song
        is SearchResult.Track -> song
        is SearchResult.Browse, is SearchResult.Episode -> null
    }

    /** The Songs search asked again without the account, see [MixedSearch.leftOut]; nothing when signed out. */
    private suspend fun signedOutSongs(query: String): List<Song>? =
        if (Innertube.cookie == null) null
        else songsOrNull { InnertubeParser.parseSearchSongs(Innertube.searchSignedOut(query, SearchFilter.SONGS.params!!)) }

    /** [page] of a Songs search, with the songs the account's results lack in front. */
    private suspend fun withLeftOut(query: String, page: suspend () -> InnertubeParser.SearchPage): InnertubeParser.SearchPage = coroutineScope {
        val signedOut = async { signedOutSongs(query) }
        val own = page()
        val found = kotlinx.coroutines.withTimeoutOrNull(MORE_SONGS_MS) { signedOut.await() }.orEmpty()
        signedOut.cancel()
        own.copy(rows = MixedSearch.placed(query, own.rows, MixedSearch.leftOut(query, found, own.rows.mapNotNull { it.song() })))
    }

    private suspend fun songsOrNull(read: suspend () -> List<Song>): List<Song>? = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** What YouTube Music suggests for a text: ways to finish it, and songs it may mean. */
    private class Suggested(val text: String, val queries: List<String>, val songs: List<Song>, val at: Long)
    @Volatile private var lastSuggested: Suggested? = null

    /** The list under the search field and the search itself ask for the same text: once does for both. */
    private suspend fun suggested(text: String): Suggested {
        val now = android.os.SystemClock.elapsedRealtime()
        lastSuggested?.takeIf { it.text == text && now - it.at < SUGGESTED_FOR_MS }?.let { return it }
        val response = Innertube.searchSuggestions(text)
        return Suggested(text, InnertubeParser.parseSearchSuggestions(response), InnertubeParser.parseSuggestedSongs(response), now).also { lastSuggested = it }
    }

    private const val MORE_SONGS_MS = 2_500L
    private const val SUGGESTED_FOR_MS = 60_000L

    /**
     * [page] as it is, except a Songs search YouTube Music answered with nothing: then the same
     * search's videos, which play just the same. Some listeners (signed out in some places, or
     * on some networks) are offered no song catalogue at all: no Songs or Albums chip on the
     * site, and a Songs search says "No results" while the videos are there (issue #141).
     */
    internal suspend fun songsOrVideos(query: String, filter: SearchFilter, page: InnertubeParser.SearchPage, videos: suspend () -> kotlinx.serialization.json.JsonObject): InnertubeParser.SearchPage {
        if (filter != SearchFilter.SONGS || page.rows.isNotEmpty() || query.isBlank()) return page
        val fallback = runCatching { InnertubeParser.parseSearchPage(videos(), includeVideos = true) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            .getOrNull() ?: return page
        if (fallback.rows.isNotEmpty()) DebugLog.i("Search", "No songs for this search here; showing its videos")
        return fallback
    }

    /**
     * A filtered search's first page, with the token for its next ([searchMore]); null when
     * there's no more, and always for the mixed All page, whose shelves don't page.
     */
    suspend fun searchPage(query: String, filter: SearchFilter): Pair<List<SearchResult>, String?> = io {
        if (filter == SearchFilter.ALL) return@io ContentFilter.results(mixed(query)) to null
        suspend fun own(): InnertubeParser.SearchPage {
            val first = InnertubeParser.parseSearchPage(Innertube.search(query, filter.params), includeVideos = filter == SearchFilter.VIDEOS)
            return songsOrVideos(query, filter, first) { Innertube.search(query, SearchFilter.VIDEOS.params) }
        }
        val page = if (filter == SearchFilter.SONGS) withLeftOut(query, ::own) else own()
        ContentFilter.results(page.rows) to page.continuation
    }

    /** The page of a filtered search after [token], with the token for the one after it. */
    suspend fun searchMore(token: String, filter: SearchFilter): Pair<List<SearchResult>, String?> = io {
        // A Songs search may have fallen back to videos (see songsOrVideos), whose next pages are
        // videos too; a real Songs page has no video rows, so reading them costs it nothing.
        val page = InnertubeParser.parseSearchPage(Innertube.searchContinuation(token), includeVideos = filter == SearchFilter.VIDEOS || filter == SearchFilter.SONGS)
        // The same token again would only bring the same page back.
        ContentFilter.results(page.rows) to page.continuation?.takeIf { it != token }
    }

    suspend fun suggestions(input: String): List<String> = io {
        suggested(input).queries
    }

    suspend fun collection(browseId: String, onPage: ((Collection) -> Unit)? = null): Collection = io {
        val owner = com.opentune.data.library.LibraryCache.owner()
        // A change made here while the pages are read means what's read is already out of date.
        val edits = com.opentune.data.library.LibraryCache.editMark(browseId)
        var whole = true
        loadCollection(browseId, onPage, onIncomplete = { whole = false }).also {
            // Part of a playlist is shown, but not kept as if it were all of it.
            if (whole) com.opentune.data.library.LibraryCache.save(it, owner, since = edits)
        }
    }

    private val bareRadioId = Regex("^RD[A-Za-z0-9_-]{11}$")

    /**
     * The id of an endless YouTube Music mix (a Supermix, a "My Mix" or a radio),
     * or null for a finite playlist. Curated playlists such as `RDCLAK5uy_…` and
     * unknown `RD` kinds have a normal finite shelf with continuations.
     */
    private fun endlessMixId(browseId: String): String? {
        val id = browseId.removePrefix("VL")
        if (id.startsWith("RDCLAK5uy_")) return null
        val endless = id.startsWith("RDTMAK5uy_") ||
                id.startsWith("RDAMVM") ||
                id.startsWith("RDAMPL") ||
                id.startsWith("RDEM") ||
                bareRadioId.matches(id)
        return id.takeIf { endless }
    }

    /**
     * Reads an album, playlist or mix with the network calls injectable for tests. An
     * endless mix (`RDTMAK5uy_…`, a radio) is a queue on YouTube Music: its playlist page
     * never runs out, every continuation carrying new songs and a fresh token (issue #256),
     * so read the player's queue for it instead. If that has no songs, fall back to the
     * page's first shelf only, never its continuation.
     */
    internal suspend fun loadCollection(
        browseId: String,
        onPage: ((Collection) -> Unit)? = null,
        browse: suspend (String) -> JsonObject = { Innertube.browse(it) },
        browseContinuation: suspend (String) -> JsonObject = { Innertube.browseContinuation(it) },
        mixQueue: suspend (String) -> JsonObject = { Innertube.mixQueue(it) },
        /** The playlist goes on, but no more of it could be read. */
        onIncomplete: () -> Unit = {},
    ): Collection {
        val mixId = endlessMixId(browseId)
        if (mixId != null) {
            val mix = try {
                mixCollection(browseId, mixId, mixQueue)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DebugLog.w("MusicRepository", "Mix queue for $mixId failed; trying the playlist page", e)
                null
            }
            if (mix != null) {
                onPage?.invoke(mix)
                return mix
            }
        }
        val response = browse(browseId)
        val header = InnertubeParser.parseBrowseHeader(response)
        val page = InnertubeParser.parsePlaylistShelf(response)
        // A song on two pages of the playlist, as on one, shows once.
        val songs = (page?.songs?.takeIf { it.isNotEmpty() } ?: InnertubeParser.collectSongsDeep(response)).distinctBy { it.videoId }.toMutableList()
        // Signed out, no page has a save button, which would read as "owned".
        val owned = if (Innertube.cookie != null && InnertubeParser.isEditablePlaylist(browseId)) {
            InnertubeParser.parsePlaylistOwned(response)
        } else {
            false
        }
        fun snapshot() = Collection(
            browseId = browseId,
            title = header?.title.orEmpty(),
            subtitle = header?.subtitle.orEmpty(),
            // Album rows carry no art of their own; the cover is the header's.
            thumbnailUrl = header?.thumbnailUrl,
            songs = ContentFilter.songs(songs.map { song -> if (song.thumbnailUrl == null) song.copy(thumbnailUrl = header?.thumbnailUrl) else song }),
            owned = owned,
            privacy = if (owned == true) InnertubeParser.parsePlaylistPrivacy(response) else null,
        )
        onPage?.invoke(snapshot())
        var token = if (mixId == null) page?.continuation else null
        val seen = HashSet<String>()
        while (token != null && seen.add(token) && seen.size <= 100) {
            val next = kotlinx.coroutines.withTimeoutOrNull(12_000) {
                InnertubeParser.parsePlaylistContinuation(browseContinuation(token!!))
            } ?: throw java.io.IOException("Playlist page timed out")
            val known = songs.mapTo(HashSet()) { it.videoId }
            songs += next.songs.filter { known.add(it.videoId) }
            onPage?.invoke(snapshot())
            token = next.continuation
        }
        // A repeated token or the page limit can leave a usable but incomplete playlist.
        if (token != null) onIncomplete()
        return snapshot()
    }

    /** A mix read as the player's queue for it, or null when that has no songs either. */
    private suspend fun mixCollection(
        browseId: String,
        playlistId: String,
        mixQueue: suspend (String) -> JsonObject = { Innertube.mixQueue(it) },
    ): Collection? {
        val response = mixQueue(playlistId)
        val songs = ContentFilter.songs(InnertubeParser.parseWatchQueue(response, songsOnly = com.opentune.data.settings.AppSettings.playback.value.songsOnly))
        if (songs.isEmpty()) return null
        val title = InnertubeParser.mixTitle(response)
        return Collection(
            browseId = browseId,
            title = title.orEmpty().ifBlank { "Mix" },
            subtitle = "Mix · YouTube Music",
            thumbnailUrl = songs.first().thumbnailUrl,
            songs = songs,
            owned = false,
        )
    }

    /** The rest of a playlist's songs, page by page after the first. */
    private suspend fun laterPages(first: String?): List<Song> {
        val songs = mutableListOf<Song>()
        var token = first
        val seen = HashSet<String>()
        while (token != null && seen.add(token) && seen.size <= 100) {
            val next = InnertubeParser.parsePlaylistContinuation(Innertube.browseContinuation(token))
            // A page a token was issued for carries songs; one that reads
            // empty is an answer that didn't come through whole, and the
            // syncs reading here would take the short list as the truth.
            if (next.songs.isEmpty()) error("a playlist page came back empty")
            songs += next.songs
            token = next.continuation
        }
        return songs
    }

    /**
     * An own playlist as YouTube Music has it now, for syncing. Unlike
     * [collection] nothing is filtered out, since a hidden row is still an
     * entry on the account; and a page with no playlist list on it is an
     * error rather than an empty playlist, so a cut-down answer can't read
     * as "every song was removed".
     */
    suspend fun remotePlaylist(playlistId: String): RemotePlaylist = io {
        val response = Innertube.browse("VL${playlistId.removePrefix("VL")}")
        val page = InnertubeParser.parsePlaylistShelf(response) ?: error("no playlist on the page")
        RemotePlaylist(
            title = InnertubeParser.parseBrowseHeader(response)?.title.orEmpty(),
            privacy = InnertubeParser.parsePlaylistPrivacy(response),
            songs = (page.songs + laterPages(page.continuation)).distinctBy { it.videoId },
        )
    }

    /**
     * The signed-in account's liked songs, whole, for the liked sync.
     * Unlike [collection] nothing is filtered out, since a hidden or
     * explicit row is still a like on the account; and unlike
     * [remotePlaylist] a page whose playlist shelf won't read still gives
     * up its songs to the deep read, as the Liked page itself does — a
     * shelf that won't parse must not read as "nothing is liked".
     */
    suspend fun accountLikedSongs(): List<Song> = io {
        val response = Innertube.browse("VLLM")
        val page = InnertubeParser.parsePlaylistShelf(response)
        val first = page?.songs?.takeIf { it.isNotEmpty() } ?: InnertubeParser.collectSongsDeep(response)
        if (page == null && first.isEmpty()) error("no liked songs on the page")
        (first + laterPages(page?.continuation)).distinctBy { it.videoId }
    }

    /**
     * The signed-in account's listening history on YouTube Music, in its own
     * sections, newest first, repeats kept. Read live for the Remote tab of
     * Listening history; nothing is stored, so a listen the app already
     * recorded is never counted twice. A first page that won't read is an
     * error; a later one just ends the list there.
     */
    suspend fun accountHistory(): InnertubeParser.HistoryPage = io {
        val first = InnertubeParser.parseHistoryPage(Innertube.browse("FEmusic_history"))
            ?: error("no history on the page")
        val sections = first.sections.toMutableList()
        var token = first.continuation
        val seen = HashSet<String>()
        while (token != null && seen.add(token) && seen.size <= 10) {
            val next = try {
                InnertubeParser.parseHistoryPage(Innertube.browseContinuation(token))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            } ?: break
            sections += next.sections
            token = next.continuation
        }
        InnertubeParser.HistoryPage(sections, null)
    }
    suspend fun artist(browseId: String): ArtistPage = io {
        ContentFilter.artist(InnertubeParser.parseArtistPage(Innertube.browse(browseId)))
    }

    /**
     * Everything behind an artist row's "Show all" ([HomeShelf.moreBrowseId]
     * and its params). A long discography comes in pages; a few are followed,
     * which covers all but the very largest.
     */
    suspend fun artistItems(browseId: String, params: String?): List<ShelfItem> = io {
        val first = InnertubeParser.parseShelfItemsPage(Innertube.browse(browseId, params))
        val items = first.items.toMutableList()
        var token = first.continuation
        val seen = HashSet<String>()
        while (token != null && seen.add(token) && seen.size <= 10) {
            val next = InnertubeParser.parseShelfItemsPage(Innertube.browseContinuation(token))
            items += next.items
            token = next.continuation
        }
        val hide = ContentFilter.hideExplicit
        items.distinctBy { it.browseId }.filterNot { hide && it.explicit }
    }

    /**
     * The artists the signed-in account subscribes to on YouTube Music (Library › Artists ›
     * Subscriptions), every page of them. Only channel pages (`UC…`). A page that says nobody is
     * signed in throws, so an empty answer is never mistaken for "subscribed to no one".
     */
    suspend fun subscribedArtists(): List<ShelfItem> = io {
        val firstJson = Innertube.browse("FEmusic_library_corpus_artists")
        val first = InnertubeParser.parseLibraryItemPage(firstJson)
        val all = LinkedHashMap<String, ShelfItem>()
        fun take(items: List<ShelfItem>) = items.forEach { item ->
            item.browseId?.takeIf { it.startsWith("UC") }?.let { all.putIfAbsent(it, item) }
        }
        take(first.items)
        var token = first.continuation
        var pages = 0
        while (token != null && pages++ < LIBRARY_PAGES) {
            val page = InnertubeParser.parseLibraryItemPage(Innertube.browseContinuation(token))
            val before = all.size
            take(page.items)
            if (all.size == before || page.continuation == token) break
            token = page.continuation
        }
        if (all.isEmpty() && InnertubeParser.answeredSignedOut(firstJson)) throw LibrarySignedOut()
        all.values.toList()
    }

    /**
     * The signed-in account's playlists on YouTube Music, without the "New playlist" tile
     * and, unless [withConnect], without the one Connect keeps its secret in.
     */
    suspend fun libraryPlaylists(withConnect: Boolean = false): List<ShelfItem> = io {
        // Whose these are is the session that asked. The account's profile (and so its email, which names
        // the cache) can arrive while this is still running; asking again at the end for who owns the
        // cache finds the right one, and only a different session in between drops the result.
        val session = Innertube.cookie
        // Every page of them: YouTube Music sends a library's playlists a page at a time, and
        // reading only the first left Show all short of the account's later playlists.
        val firstJson = Innertube.browse("FEmusic_liked_playlists")
        val first = InnertubeParser.parseLibraryItemPage(firstJson)
        val all = LinkedHashMap<String, ShelfItem>()
        first.items.forEach { item -> item.browseId?.let { all.putIfAbsent(it, item) } }
        var token = first.continuation
        var pages = 0
        while (token != null && pages++ < LIBRARY_PAGES) {
            val page = runCatching { InnertubeParser.parseLibraryItemPage(Innertube.browseContinuation(token!!)) }
                .onFailure { if (it is CancellationException) throw it }.getOrNull() ?: break
            val before = all.size
            page.items.forEach { item -> item.browseId?.let { all.putIfAbsent(it, item) } }
            // A page with nothing new (or the same token again) is the end.
            if (all.size == before || page.continuation == token) break
            token = page.continuation
        }
        var items = all.values.toList()
        if (items.isEmpty()) {
            // Nothing found. Say what the page held, for "Copy log", then try other layouts and pages.
            DebugLog.w("Library", "No playlists on the library page: " + InnertubeParser.describeLibrary(firstJson))
            items = InnertubeParser.looseLibraryPlaylists(firstJson)
            if (items.isEmpty()) {
                val landing = runCatching { Innertube.browse("FEmusic_library_landing") }
                    .onFailure { if (it is CancellationException) throw it }.getOrNull()
                if (landing != null) {
                    DebugLog.d("Library", "Library landing page: " + InnertubeParser.describeLibrary(landing))
                    items = InnertubeParser.parseLibraryItemPage(landing).items
                        .filter { it.browseId?.startsWith("VL") == true }
                        .ifEmpty { InnertubeParser.looseLibraryPlaylists(landing) }
                }
            }
            if (items.isEmpty() && InnertubeParser.answeredSignedOut(firstJson)) throw LibrarySignedOut()
            if (items.isNotEmpty()) DebugLog.d("Library", "Found ${items.size} playlists in another layout")
        }
        // Connect's playlist is only a place for its secret: never shown, saved or played.
        val shown = items.filterNot(com.opentune.data.connect.ConnectAccountSync::isConnectPlaylist)
        val result = if (withConnect) items else shown
        if (Innertube.cookie != session) return@io result
        val owner = com.opentune.data.library.LibraryCache.owner()
        shown.let {
            com.opentune.data.library.LibraryCache.savePlaylists(it, owner)
            // Fill saved playlists one at a time, without blocking the Library screen; not when
            // Settings say playlists aren't kept.
            libraryWarmJob?.cancel()
            if (com.opentune.data.library.LibraryCache.cachingPages()) libraryWarmJob = scope.launch {
                for (item in it) {
                    val id = item.browseId ?: continue
                    if (com.opentune.data.library.LibraryCache.owner() != owner) break
                    if (!com.opentune.data.library.LibraryCache.fresh(id, owner)) {
                        try { collection(id) } catch (e: CancellationException) { throw e } catch (_: Exception) { }
                    }
                }
            }
        }
        result
    }

    /** The albums saved in the account's library, first page; for the watch, which shows a short list. */
    suspend fun libraryAlbums(): List<ShelfItem> = io {
        InnertubeParser.parseLibraryItemPage(Innertube.browse("FEmusic_liked_albums")).items.filter { it.browseId != null }
    }

    /**
     * The song and the radio YouTube Music queues after it; the song itself
     * is always kept, even when hidden, since it was asked for.
     */
    suspend fun watchQueue(videoId: String): List<Song> = io {
        val response = Innertube.next(videoId)
        val queue = InnertubeParser.parseWatchQueue(response, songsOnly = com.opentune.data.settings.AppSettings.playback.value.songsOnly)
        // The song asked for is kept as it is, whichever version it was.
        val asked = queue.filter { it.videoId == videoId }.ifEmpty {
            InnertubeParser.parseWatchQueue(response, allVersions = true).filter { it.videoId == videoId }
        }
        asked +
                com.opentune.data.library.LibraryStore.hidden.value.songs(ContentFilter.songs(
                    com.opentune.data.reco.SongIdentity.distinct(queue.filter { it.videoId != videoId }, asked),
                ))
    }

    /**
     * The artist page for [song]: its own id when the row carried one, else
     * the one YouTube Music's watch data credits, else the top artist result
     * for the name.
     */
    suspend fun artistIdFor(song: Song): String? = song.artistId ?: io {
        runCatching { InnertubeParser.parseWatchQueue(Innertube.next(song.videoId), allVersions = true).firstOrNull { it.videoId == song.videoId }?.artistId }
            .getOrNull()
            ?: runCatching {
                val name = song.artist.split(", ", " & ").first().trim()
                InnertubeParser.parseSearchPage(Innertube.search(name, SearchFilter.ARTISTS.params)).rows
                    .firstNotNullOfOrNull { (it as? SearchResult.Browse)?.item?.takeIf { b -> b.type == BrowseType.ARTIST }?.browseId }
            }.getOrNull()
    }

    /**
     * The page of one of [song]'s artists by [name], when a song has several: the row's own
     * artist id for the first name; else the artist the song itself links that name to on
     * YouTube Music; only then YouTube Music's artist search, taking the result whose name
     * matches before the top one. Many artists share a name ("KK"): a search alone opened
     * whichever namesake came first, so the song's own links are asked before it.
     */
    suspend fun artistIdFor(song: Song, name: String): String? {
        val first = song.artist.split(", ", " & ").first().trim()
        if (name.equals(first, ignoreCase = true)) song.artistId?.let { return it }
        val name0 = name.trim().lowercase()
        // Remembered per song: the same name on another song may be someone else.
        val key = "${song.videoId}|$name0"
        synchronized(artistIds) { artistIds[key] }?.let { return it }
        if (isYouTubeId(song.videoId)) {
            val linked = io {
                runCatching { InnertubeParser.watchArtistLinks(Innertube.next(song.videoId), song.videoId)[name0] }
                    .onFailure { if (it is CancellationException) throw it }.getOrNull()
            }
            if (linked != null) {
                synchronized(artistIds) { artistIds[key] = linked }
                return linked
            }
        }
        // A search can fail on a slow network: tried twice, then, for the first artist, the player's own queue.
        val found = io {
            repeat(2) {
                runCatching {
                    val found = InnertubeParser.parseSearchPage(Innertube.search(name, SearchFilter.ARTISTS.params)).rows
                        .mapNotNull { (it as? SearchResult.Browse)?.item?.takeIf { b -> b.type == BrowseType.ARTIST } }
                    (found.firstOrNull { it.title.equals(name, ignoreCase = true) } ?: found.firstOrNull())?.browseId
                }.getOrNull()?.let { return@io it }
            }
            null
        } ?: if (name.equals(first, ignoreCase = true)) artistIdFor(song) else null
        if (found != null) synchronized(artistIds) { artistIds[key] = found }
        return found
    }

    /**
     * The album page for [song]: its own album id when the row carried one, else
     * the one YouTube Music's watch data gives the track, else the album of a
     * search result that's the same song by the same artist, else, for a title
     * naming its film or album (`Song (From "Film")`), that album by the same people.
     */
    suspend fun albumIdFor(song: Song): String? {
        song.albumId?.let { return it }
        synchronized(albumIds) { albumIds[song.videoId] }?.let { return it }
        val found = io {
            runCatching { InnertubeParser.parseWatchQueue(Innertube.next(song.videoId), allVersions = true).firstOrNull { it.videoId == song.videoId }?.albumId }
                .getOrNull()
                ?: runCatching {
                    val first = song.artist.split(", ", " & ").first().trim()
                    val bare = AlbumMatch.bareTitle(song.title)
                    val tracks = InnertubeParser.parseSearchPage(Innertube.search("$bare $first", SearchFilter.SONGS.params)).rows
                        .mapNotNull { (it as? SearchResult.Track)?.song ?: (it as? SearchResult.TopTrack)?.song }
                    // Only the same recording, or one with the same title by one of the same
                    // artists: a near miss would open some other album with confidence. Titles
                    // are compared without their brackets, so `Song (From "Film")` or
                    // `Song (Official Video)` matches the plain `Song` on the album.
                    (tracks.firstOrNull { it.videoId == song.videoId }
                        ?: tracks.firstOrNull { it.albumId != null && AlbumMatch.sameTitle(it.title, song.title) && AlbumMatch.sharesArtist(it.artist, song.artist) })?.albumId
                }.getOrNull()
                ?: runCatching {
                    // `Song (From "Film")`: the film's soundtrack, by a name in common.
                    val from = AlbumMatch.fromTitle(song.title) ?: return@runCatching null
                    val first = song.artist.split(", ", " & ").first().trim()
                    InnertubeParser.parseSearchPage(Innertube.search("$from $first", SearchFilter.ALBUMS.params)).rows
                        .mapNotNull { (it as? SearchResult.Browse)?.item?.takeIf { i -> i.type == BrowseType.ALBUM } }
                        .firstOrNull { AlbumMatch.sameTitle(it.title, from) && AlbumMatch.sharesArtist(it.subtitle, song.artist) }
                        ?.browseId
                }.getOrNull()
        }
        if (found != null) synchronized(albumIds) { albumIds[song.videoId] = found }
        return found
    }

    private val albumIds = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 200
    }

    /** Artist pages found by name, so a second tap on the same name opens at once. */
    private val artistIds = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 200
    }

    /** What a browse id opens, read off its prefix. */
    fun typeOf(browseId: String): BrowseType = when {
        browseId.startsWith("UC") -> BrowseType.ARTIST
        browseId.startsWith("MPREb") -> BrowseType.ALBUM
        browseId.startsWith("VL") || browseId.startsWith("PL") || browseId.startsWith("RD") ||
                browseId.startsWith("OLAK") || browseId.startsWith("MPSP") -> BrowseType.PLAYLIST
        else -> BrowseType.OTHER
    }

    private suspend fun <T> io(block: suspend () -> T): T = QuietWork.io(block)

    /** The most pages of library playlists read: a few thousand playlists. */
    private const val LIBRARY_PAGES = 25
}
