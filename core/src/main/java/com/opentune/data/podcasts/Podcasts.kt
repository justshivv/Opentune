package com.opentune.data.podcasts

import android.content.Context
import com.opentune.data.DebugLog as Log
import com.opentune.data.innertube.Innertube
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * Podcasts from YouTube Music: what's popular, shows to start with, search
 * by show or episode, show pages, and topics. Shows you subscribe to and
 * where you stopped in each episode are kept locally. Connect can share
 * them with other devices when the listener opts in.
 */
object Podcasts {
    private const val TAG = "Podcasts"
    private const val SEARCH_SHOWS = "EgWKAQJQAWoKEAkQChAFEAMQBA=="
    private const val SEARCH_EPISODES = "EgWKAQJIAWoKEAkQChAFEAMQBA=="
    internal const val MAX_PROGRESS = 300
    /** Resume only past the first half minute, and not in the last. */
    internal const val RESUME_MIN_MS = 30_000L

    /** Topics offered as chips, each a show search. */
    val TOPICS = listOf(
        "News", "Comedy", "True crime", "Sports", "Business", "Technology", "Health", "Science",
        "History", "Society & culture", "Education", "Self-improvement", "Music", "TV & film", "Gaming", "Kids & family",
    )

    @Serializable
    data class Progress(
        val episode: PodcastEpisode,
        val positionMs: Long,
        val durationMs: Long,
        val updatedAt: Long,
        val finished: Boolean = false,
        val markedUnplayed: Boolean = false,
    ) {
        // Starting a queue registers every episode, even ones never played.
        internal val hasProgress get() = markedUnplayed || finished || positionMs > 0 || durationMs > 0
        val fraction get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    }

    data class Home(
        val popular: List<PodcastEpisode>,
        val shows: List<PodcastShow>,
        val more: List<Pair<String, List<PodcastShow>>>,
        /** Shows like those listened to, by the show they're like ("Because you listened to …"). */
        val becauseOf: List<Pair<String, List<PodcastShow>>> = emptyList(),
        /** Episodes like those listened to. */
        val suggested: List<PodcastEpisode> = emptyList(),
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var file: File? = null

    private val _subscriptions = MutableStateFlow<List<PodcastShow>>(emptyList())
    val subscriptions: StateFlow<List<PodcastShow>> = _subscriptions.asStateFlow()
    private val _progress = MutableStateFlow<Map<String, Progress>>(emptyMap())
    val progress: StateFlow<Map<String, Progress>> = _progress.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        val f = File(context.filesDir, "podcasts.json")
        file = f
        generation++
        if (f.isFile) runCatching { json.decodeFromString(PodcastBackup.serializer(), f.readText()) }
            .onSuccess { applyBackup(it) }
            // Unreadable isn't empty: it's kept aside, and nothing is shared this run, or the relays'
            // copies, which bring the library back next time, would go to one that only looks empty.
            .onFailure {
                Log.w(TAG, "the saved podcasts can't be read; kept aside")
                f.renameTo(File(f.path + ".unreadable"))
                return
            }
        _loaded.value = true
    }

    private val _loaded = MutableStateFlow(false)
    /** Whether the saved podcasts have been read: before that, none here means not read, not none. */
    internal val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    /** Lets go of the file and forgets everything, so a test's podcasts don't reach the next test. */
    @Synchronized
    internal fun reset() {
        file = null
        _loaded.value = false
        generation++
        applyBackup(PodcastBackup())
    }

    /**
     * Each [init] and [reset] starts a new generation. A save queued under an earlier one writes
     * what's there now to the file there is now, or nothing after a [reset]: never the state it
     * was queued with to a file it no longer belongs to.
     */
    @Volatile private var generation = 0

    /** Returns once no save is waiting or writing: for tests to start from a settled file. */
    internal suspend fun settled() {
        while (saveWaiting.get()) kotlinx.coroutines.delay(5)
        writes.withLock { }
    }

    @Synchronized
    internal fun snapshot() = PodcastBackup(
        _subscriptions.value, _progress.value.values.toList(), _topicUse.value, followedAt, removedAt,
    )

    private var followedAt: Map<String, Long> = emptyMap()
    private var removedAt: Map<String, Long> = emptyMap()
    private val revision = MutableStateFlow(0L)
    internal val changes = revision.asStateFlow()
    /** Positions saved while an episode plays: shared now and then, not with each save (see PodcastSync). */
    private val playingRevision = MutableStateFlow(0L)
    internal val playingChanges = playingRevision.asStateFlow()
    /** A position saved while playing is waiting to be shared (see [playingChanges]). */
    @Volatile private var positionWaiting = false

    fun exportJson(): JsonElement = json.encodeToJsonElement(PodcastBackup.serializer(), snapshot().copy(removedAt = emptyMap()))

    /**
     * Merges [backup] in, and returns once it's on disk. The merged file is written first: if
     * that fails, nothing has changed, here or on disk. Anything saved meanwhile (a position, a
     * subscription) is merged in again as it's applied, and its own save follows.
     */
    suspend fun restore(backup: PodcastBackup) = withContext(Dispatchers.IO) {
        writes.withLock {
            val f = checkNotNull(file) { "Podcasts not initialised" }
            val before = snapshot()
            val imported = backup.asImport(before, System.currentTimeMillis())
            writeFile(f, before.mergedWith(imported))
            // Keep the same follow dates if a concurrent local edit occurred during the write.
            synchronized(this@Podcasts) { applyBackup(snapshot().mergedWith(imported)) }
        }
        // An import is the person's own change: shared with their other devices (see PodcastSync).
        synchronized(this@Podcasts) { revision.value++ }
    }

    @Synchronized
    internal fun mergeShared(data: PodcastBackup) {
        // Compared in the order a merge leaves them: a relay replaying parts already here changes nothing.
        val before = snapshot().mergedWith(PodcastBackup())
        val after = before.mergedWith(data)
        if (before == after) return
        applyBackup(after)
        val old = before.progress.associateBy { it.episode.videoId }
        for (row in after.progress) if (row != old[row.episode.videoId]) movedElsewhere[row.episode.videoId] = row.updatedAt
        save(notifySync = false)
    }

    /** Episodes listened to on another device since they were here, and when: see [placeFromElsewhere]. */
    private val movedElsewhere = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Where another device has got to in [videoId], if that's newer than its place here: an episode
     * left paused in the player carries on from there, rather than from (and as) the older place.
     * Said once.
     */
    internal fun placeFromElsewhere(videoId: String): Long? {
        val at = movedElsewhere.remove(videoId) ?: return null
        return if (_progress.value[videoId]?.updatedAt == at) placeKept(videoId) else null
    }

    /** Where [videoId] was left, its first moments too (taken back to its start, maybe on another device); null if finished or not begun. */
    internal fun placeKept(videoId: String): Long? =
        resumeAt(videoId) ?: _progress.value[videoId]?.takeIf { !it.finished && it.positionMs in 1 until RESUME_MIN_MS }?.positionMs

    /** The listener picked a place in [videoId] here: another device's no longer matters. */
    internal fun placePicked(videoId: String) { movedElsewhere.remove(videoId) }

    private fun applyBackup(saved: PodcastBackup) {
        followedAt = saved.followedAt
        removedAt = saved.removedAt
        _subscriptions.value = saved.shows
        _topicUse.value = saved.topics
        _progress.value = saved.progress.associateBy { it.episode.videoId }
    }

    // ---- Topics -------------------------------------------------------------

    private val _topicUse = MutableStateFlow<Map<String, Int>>(emptyMap())
    /** How often each topic was picked, to put the reader's first. */
    val topicUse: StateFlow<Map<String, Int>> = _topicUse.asStateFlow()

    @Synchronized
    fun pickedTopic(topic: String) {
        if (topic !in TOPICS) return
        _topicUse.value = _topicUse.value + (topic to (_topicUse.value[topic] ?: 0) + 1)
        save(notifySync = false)
    }

    /** The topics, the listener's first: those picked most and those their listening falls under (see [PodcastInterests]). */
    fun topicsInOrder(use: Map<String, Int> = _topicUse.value, progress: Collection<Progress> = _progress.value.values): List<String> =
        PodcastInterests.topicsInOrder(use, PodcastInterests.topicScores(progress))

    // ---- Subscriptions ------------------------------------------------------

    fun isSubscribed(browseId: String) = _subscriptions.value.any { it.browseId == browseId }

    @Synchronized
    fun setSubscribed(show: PodcastShow, on: Boolean) {
        applyBackup(snapshot().subscription(show, on, System.currentTimeMillis()))
        save()
    }

    // ---- Listening position ------------------------------------------------

    /** Remembers [episode] as being played from the podcasts pages, so its position is kept. */
    @Synchronized
    fun starting(episode: PodcastEpisode) {
        if (_progress.value.containsKey(episode.videoId)) return
        _progress.value = _progress.value + (episode.videoId to Progress(episode.copy(description = null), 0, 0, System.currentTimeMillis()))
        save(notifySync = false)
    }

    fun isEpisode(videoId: String) = _progress.value.containsKey(videoId)

    /** Where to pick [videoId] up again, or null to start from the top. */
    fun resumeAt(videoId: String): Long? {
        val p = _progress.value[videoId] ?: return null
        if (p.finished || p.positionMs < RESUME_MIN_MS) return null
        if (p.durationMs > 0 && p.positionMs > p.durationMs - RESUME_MIN_MS) return null
        return p.positionMs
    }

    /** [playing]: saved as the episode plays on, not as it stops (see [playingChanges]). */
    @Synchronized
    fun savePosition(videoId: String, positionMs: Long, durationMs: Long, playing: Boolean = false) {
        val p = _progress.value[videoId] ?: return
        // Nothing heard yet (paused while still loading, its length maybe known): nothing to say.
        // Saved, it would be the newest place everywhere, and a finished episode tapped by
        // mistake would be marked unplayed.
        if (positionMs <= 0) return
        val finished = durationMs > 0 && positionMs >= durationMs - RESUME_MIN_MS
        // The same place said again (a stop after a pause): not a newer change, which would beat
        // one made on another device meanwhile. Said as a stop after a stall's save that's waiting
        // to be shared, it's shared now.
        if (positionMs == p.positionMs && finished == p.finished && durationMs <= p.durationMs && !p.markedUnplayed) {
            if (!playing && positionWaiting) {
                positionWaiting = false
                revision.value++
            }
            return
        }
        val updated = p.copy(
            positionMs = positionMs.coerceAtLeast(0),
            durationMs = durationMs.coerceAtLeast(p.durationMs),
            updatedAt = maxOf(System.currentTimeMillis(), p.updatedAt + 1),
            finished = finished,
            markedUnplayed = false,
        )
        // Finished, first listened to (again, after being marked unplayed), or far enough in to
        // resume: news for the other devices at once, playing or not.
        val news = finished != p.finished || !p.hasProgress || p.markedUnplayed ||
            (p.positionMs < RESUME_MIN_MS) != (updated.positionMs < RESUME_MIN_MS)
        updateProgress(updated, playing && !news)
    }

    @Synchronized
    fun markPlayed(videoId: String, played: Boolean) {
        val p = _progress.value[videoId] ?: return
        updateProgress(p.copy(
            finished = played,
            markedUnplayed = !played,
            positionMs = if (played) p.positionMs else 0,
            updatedAt = maxOf(System.currentTimeMillis(), p.updatedAt + 1),
        ))
    }

    private fun updateProgress(row: Progress, playing: Boolean = false) {
        // The same caps as a merge (see PodcastBackup.retainedProgress): history and a queue's episodes apart.
        val rows = _progress.value + (row.episode.videoId to row)
        _progress.value = PodcastBackup.retainedProgress(rows.values, keep = row.episode.videoId).associateBy { it.episode.videoId }
        save(playing = playing)
    }

    /** Episodes started and not finished, most recent first. */
    fun inProgress(all: Map<String, Progress> = _progress.value): List<Progress> =
        all.values.filter { !it.finished && it.positionMs >= RESUME_MIN_MS }.sortedByDescending { it.updatedAt }

    // ---- YouTube Music ------------------------------------------------------

    /**
     * The podcasts front page: YouTube Music's own podcasts page when it
     * answers (it does for signed-in accounts in many countries), and the
     * popular episodes and suggested shows from Explore and Home otherwise.
     */
    private val homeVisits = java.util.concurrent.atomic.AtomicInteger(0)

    suspend fun home(): Home = withContext(Dispatchers.IO) {
        coroutineScope {
            val page = async { runCatching { Innertube.browse("FEmusic_non_music_audio") }.getOrNull() }
            val explore = async { runCatching { Innertube.browse("FEmusic_explore") }.getOrNull() }
            val home = async { runCatching { Innertube.browse("FEmusic_home") }.getOrNull() }
            val personal = async { runCatching { forYou() }.onFailure { Log.w(TAG, "suggestions failed", it) }.getOrNull() }
            val own = page.await()
            val popular = (own?.let { PodcastParser.episodesIn(it) }.orEmpty() + explore.await()?.let { PodcastParser.episodesIn(it) }.orEmpty())
                .distinctBy { it.videoId }
            val shows = (own?.let { PodcastParser.showsIn(it) }.orEmpty() + home.await()?.let { PodcastParser.showsIn(it) }.orEmpty())
                .distinctBy { it.browseId }
            val mine = personal.await() ?: ForYou(emptyList(), emptyList())
            // Topics filled in up front, different ones each day: two beside other picks, more
            // when there are none (signed out, YouTube Music's podcasts page answers 404 and
            // Explore and Home carry no podcasts), since topics are found by search, which works.
            val day = (System.currentTimeMillis() / 86_400_000L).toInt() + homeVisits.getAndIncrement()
            val nothingElse = popular.isEmpty() && shows.isEmpty() && mine.shows.isEmpty() && mine.episodes.isEmpty()
            val favourites = PodcastInterests.favouriteTopics(_topicUse.value, PodcastInterests.topicScores(_progress.value.values))
            val picks = topicsToShow(day, nothingElse, enoughFor(mine), favourites)
            val more = picks.map { topic -> async { topic to runCatching { searchShows(topic) }.getOrDefault(emptyList()) } }.awaitAll()
                .filter { it.second.isNotEmpty() }
            // Nothing at all came back: that's the connection, or YouTube Music refusing.
            if (nothingElse && more.isEmpty()) throw java.io.IOException("YouTube Music sent no podcasts")
            Home(popular, shows, more, mine.shows, mine.episodes)
        }
    }

    /** Suggestions from what was listened to: shows under the show that brought them, and episodes. */
    data class ForYou(val shows: List<Pair<String, List<PodcastShow>>>, val episodes: List<PodcastEpisode>)

    /**
     * The episodes suggestions are drawn from: the last few listened to, one a show; with none
     * yet, the newest of the subscribed shows. Episodes only queued or skipped past aren't
     * listened to: a long queue started a moment ago would otherwise be all of them.
     */
    fun seeds(all: Map<String, Progress> = _progress.value, limit: Int = 3): List<PodcastEpisode> =
        all.values.filter { it.listened }.sortedByDescending { it.updatedAt }.map { it.episode }
            .distinctBy { it.showBrowseId ?: it.showTitle }.take(limit)

    /** What YouTube Music lists beside [videoId] (its Related tab): similar episodes, and suggested shows. */
    suspend fun related(videoId: String): Pair<List<PodcastEpisode>, List<PodcastShow>> = withContext(Dispatchers.IO) {
        // An episode from a feed has no YouTube Music page to ask.
        if (PodcastFeeds.isFeedEpisode(videoId)) return@withContext emptyList<PodcastEpisode>() to emptyList()
        val r = Innertube.browse("MPPR$videoId")
        PodcastParser.episodesIn(r) to PodcastParser.showsIn(r)
    }

    private suspend fun forYou(): ForYou = coroutineScope {
        val seeds = seeds().ifEmpty {
            _subscriptions.value.take(2).map { s -> async { runCatching { show(s.browseId).episodes.firstOrNull() }.getOrNull() } }.awaitAll().filterNotNull()
        }
        if (seeds.isEmpty()) return@coroutineScope ForYou(emptyList(), emptyList())
        val related = seeds.map { s -> async { runCatching { related(s.videoId) }.getOrNull() } }.awaitAll()
        suggestions(seeds, related, _subscriptions.value.map { it.browseId }.toSet(), _progress.value.keys)
    }

    /**
     * The suggestions to show for [seeds] and what's related to each ([related], null where it
     * didn't load): shows not already [subscribed] to, each shown once, under the first seed
     * that brought it; and the related episodes, taken from each seed in turn, leaving out
     * those already [heard] and the seeds' own shows' (those are in Continue listening).
     */
    internal fun suggestions(
        seeds: List<PodcastEpisode>,
        related: List<Pair<List<PodcastEpisode>, List<PodcastShow>>?>,
        subscribed: Set<String>,
        heard: Set<String>,
    ): ForYou {
        val seedShows = seeds.mapNotNull { it.showBrowseId }.toSet()
        val placed = HashSet<String>()
        val shows = seeds.zip(related).mapNotNull { (seed, r) ->
            val list = r?.second.orEmpty().filter { it.browseId !in subscribed && it.browseId !in seedShows && placed.add(it.browseId) }.take(MAX_SUGGESTED)
            if (list.isEmpty()) null else seed.showTitle.ifBlank { seed.title } to list
        }
        val lists = related.map { r -> r?.first.orEmpty().filter { it.videoId !in heard && it.showBrowseId !in seedShows } }
        val episodes = (0 until (lists.maxOfOrNull { it.size } ?: 0)).flatMap { i -> lists.mapNotNull { it.getOrNull(i) } }
            .distinctBy { it.videoId }.take(MAX_SUGGESTED)
        return ForYou(shows, episodes)
    }

    private const val MAX_SUGGESTED = 10

    /** Suggestions enough to fill the page on their own: two shelves' worth or more. */
    internal fun enoughFor(mine: ForYou): Boolean =
        mine.shows.size + (if (mine.episodes.size >= 3) 1 else 0) >= 2

    /**
     * The topics on the front page: four of the day's when there's nothing else; with
     * [enough] suggestions, only the reader's favourite one (no others); otherwise two, the
     * reader's favourite first.
     */
    internal fun topicsToShow(day: Int, nothingElse: Boolean, enough: Boolean, favourites: List<String>): List<String> = when {
        nothingElse -> (favourites.take(2) + topicPicks(day, 6)).distinct().take(4)
        enough -> favourites.take(1)
        else -> (favourites.take(1) + topicPicks(day, 3)).distinct().take(2)
    }

    /** [count] different topics for [day]; a step of 7 through the 16 topics brings each up in turn. */
    internal fun topicPicks(day: Int, count: Int): List<String> =
        (0 until count.coerceAtMost(TOPICS.size)).map { TOPICS[Math.floorMod(day + it * 7, TOPICS.size)] }

    /**
     * Shows for [query]: YouTube Music's first, then those from Apple's podcast directory that
     * YouTube Music doesn't have (most smaller shows), played from their own feeds. Either
     * source failing leaves the other's.
     */
    suspend fun searchShows(query: String): List<PodcastShow> = withContext(Dispatchers.IO) {
        coroutineScope {
            val youtube = async { runCatching { PodcastParser.parseShowSearch(Innertube.search(query, SEARCH_SHOWS)) } }
            val directory = async { runCatching { PodcastFeeds.search(query) }.onFailure { Log.w(TAG, "directory search failed", it) } }
            mergeShows(youtube.await(), directory.await())
        }
    }

    /** YouTube Music's shows, then the directory's not already among them by name; fails only when both did. */
    internal fun mergeShows(youtube: Result<List<PodcastShow>>, directory: Result<List<PodcastShow>>): List<PodcastShow> {
        if (youtube.isFailure && directory.isFailure) throw youtube.exceptionOrNull()!!
        val first = youtube.getOrDefault(emptyList())
        fun key(s: PodcastShow) = s.title.lowercase().filter(Char::isLetterOrDigit)
        val have = first.map(::key).toHashSet()
        return first + directory.getOrDefault(emptyList()).filter { have.add(key(it)) }
    }

    suspend fun searchEpisodes(query: String): List<PodcastEpisode> = withContext(Dispatchers.IO) {
        PodcastParser.parseEpisodeSearch(Innertube.search(query, SEARCH_EPISODES))
    }

    suspend fun show(browseId: String): PodcastShowPage = withContext(Dispatchers.IO) {
        // A show from Apple's directory or a pasted feed: read from its own feed.
        if (PodcastFeeds.isFeedShow(browseId)) return@withContext PodcastFeeds.load(browseId)
        PodcastParser.parseShow(browseId, Innertube.browse(browseId))
    }

    suspend fun moreEpisodes(show: PodcastShow, token: String): Pair<List<PodcastEpisode>, String?> = withContext(Dispatchers.IO) {
        PodcastParser.parseMoreEpisodes(Innertube.browseContinuation(token), show)
    }

    /** The newest few episodes of each subscribed show (the first [shows] of them), show by show. */
    suspend fun latestFromSubscriptions(perShow: Int = 2, shows: Int = 12): List<PodcastEpisode> = coroutineScope {
        _subscriptions.value.take(shows).map { s ->
            async {
                runCatching { show(s.browseId).episodes.take(perShow) }
                    .onFailure { Log.w(TAG, "latest of ${s.title} failed", it) }
                    .getOrDefault(emptyList())
            }
        }.awaitAll().flatten()
    }

    // Serialize writes and read the latest state inside the lock. A delayed save must
    // never overwrite a restore or share its temporary file with another writer.
    private val writes = Mutex()

    /** A save is waiting to start: later changes ride on it, as it writes what's there when it starts. */
    private val saveWaiting = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun save(notifySync: Boolean = true, playing: Boolean = false) {
        // Before any early return: a change riding on a waiting save is still shared.
        if (notifySync) {
            positionWaiting = playing
            (if (playing) playingRevision else revision).value++
        }
        val f = file ?: return
        val g = generation
        // A queue of a thousand episodes registers each one: one write covers them all.
        if (!saveWaiting.compareAndSet(false, true)) return
        scope.launch {
            runCatching { write(f, g) }.onFailure { Log.w(TAG, "Could not save podcasts") }
        }
    }

    /**
     * Writes what's there now to [f], unless Podcasts has let go of it, or started again, since
     * the save was asked for (generation [g], see [reset]). The waiting flag clears only once this
     * write has its turn, so changes made while it waited ride on it rather than queue writes of
     * their own.
     */
    private suspend fun write(f: File, g: Int) = writes.withLock {
        saveWaiting.set(false)
        // Started again since (init or reset): what's there now goes to the file there is now,
        // as later changes rode on this save.
        val current = if (generation == g) f else file
        current?.let { writeFile(it, snapshot()) }
    }

    private fun writeFile(f: File, data: PodcastBackup) {
        val tmp = File(f.parentFile, "${f.name}.tmp")
        tmp.writeText(json.encodeToString(PodcastBackup.serializer(), data))
        check(tmp.renameTo(f)) { "Could not save podcasts" }
    }
}
