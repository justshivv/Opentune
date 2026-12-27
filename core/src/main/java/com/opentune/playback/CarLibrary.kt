package com.opentune.playback

import com.opentune.data.radio.Radio
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaSession
import com.opentune.data.DebugLog as Log
import com.opentune.data.ContentFilter
import com.opentune.data.MusicRepository
import com.opentune.data.account.AccountStore
import com.opentune.data.audiobooks.Audiobooks
import com.opentune.data.audiobooks.Audiobooks.toSong
import com.opentune.data.download.DownloadedLists
import com.opentune.data.download.Downloads
import com.opentune.data.history.DailyMixes
import com.opentune.data.history.History
import com.opentune.data.history.ListenedCollections
import com.opentune.data.history.MixSnapshots
import com.opentune.data.history.SpeedDial
import com.opentune.data.local.LocalMusic
import com.opentune.data.model.MoodGenreSection
import com.opentune.data.library.LibraryCache
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.BrowseType
import com.opentune.data.model.CARD_ART_PX
import com.opentune.data.model.HomeShelf
import com.opentune.data.model.QueueTier
import com.opentune.data.model.SearchFilter
import com.opentune.data.model.SearchResult
import com.opentune.data.model.ShelfItem
import com.opentune.data.model.Song
import com.opentune.data.model.artworkAt
import com.opentune.data.podcasts.PodcastEpisode
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.releases.NewReleases
import com.opentune.data.settings.AppSettings
import com.opentune.data.subsonic.Subsonic
import com.opentune.i18n.Tr
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * What Android Auto (and any other media browser) can browse and play:
 *
 *  - Home: resume playback, shortcuts, unfinished episodes and books, mixes and recommendations;
 *  - Recents: songs, collections, shows and books in listening order;
 *  - Browse: new music, episodes, moods and live radio;
 *  - Library: downloads, liked music, saved collections, podcasts, books and the music server;
 *  - search, typed or spoken.
 *
 * Each tab carries its own icon from [CarIcons].
 *
 * Albums, playlists and artists open as their own pages. A song carries the
 * list it was shown in (`<parent>|<videoId>`), so tapping it queues that list
 * from there, as tapping a song in the app does; [resolve] turns those back
 * into the plain queue items the rest of the app uses.
 */
@UnstableApi
class CarLibrary(
    private val context: Context,
    private val background: CoroutineScope? = null,
    private val onRowsChanged: (String, Int) -> Unit = { _, _ -> },
    private val loadSavedQueue: suspend () -> QueueStore.Saved? = { withContext(Dispatchers.IO) { QueueStore.load() } },
) {
    /** The songs last listed under each node, for queueing a tapped song's list. */
    private val listed = ConcurrentHashMap<String, List<Song>>()

    /** Every item handed out, so a browser can look one up again by id. */
    private val known = ConcurrentHashMap<String, MediaItem>()

    /** Episodes handed out, so a tapped one is remembered as started and resumes where it was left. */
    private val episodes = ConcurrentHashMap<String, com.opentune.data.podcasts.PodcastEpisode>()

    internal var hideExplicit: () -> Boolean = { ContentFilter.hideExplicit }
    /** What a search found: past AI Shield too, as in the app's own search. */
    private fun found(rows: List<Song>) = ContentFilter.songs(rows, hideExplicit())

    /** AI Shield isn't for the listener's own songs and downloads, here as on the phone; other lists fetched have been through it. */
    private fun filtered(rows: List<Song>) = rows.filterNot { hideExplicit() && it.isExplicit == true }
    private val fallbackPages = ConcurrentHashMap.newKeySet<String>()

    internal var online: () -> Boolean = AppSettings::isOnline
    internal var elapsedMs: () -> Long = android.os.SystemClock::elapsedRealtime
    internal var loadBook: suspend (String, Long) -> Audiobooks.BookPage = { id, timeout -> Audiobooks.book(id, timeout) }
    internal var loadPopular: suspend (Long) -> List<Audiobooks.Book> = { Audiobooks.popular(timeoutMs = it) }
    private val popular = BrowseCache(BOOKS) { loadPopular(if (it) BOOK_TIMEOUT_MS else 0L) }

    private data class CachedRows<T>(val owner: String, val time: Long, val rows: List<T>)

    /** Serve local rows immediately and notify subscribed browsers after a refresh. */
    private inner class BrowseCache<T>(private val parent: String, private val load: suspend (Boolean) -> List<T>) {
        private val mutex = Mutex()
        @Volatile private var saved: CachedRows<T>? = null

        private fun cached() = saved?.takeIf { it.owner == LibraryCache.owner() }

        fun previous(): List<T> = cached()?.rows.orEmpty()

        private fun fresh() = cached()?.takeIf { elapsedMs() - it.time < BROWSE_FRESH_MS }?.rows

        private suspend fun refresh(hasFallback: Boolean) = mutex.withLock {
            val owner = LibraryCache.owner()
            fresh() ?: load(hasFallback).also {
                if (owner != LibraryCache.owner()) throw java.io.IOException("Account changed while loading")
                saved = CachedRows(owner, elapsedMs(), it)
            }
        }

        suspend fun rows(hasLocal: Boolean): List<T> {
            val cached = cached()?.rows.orEmpty()
            if (!online()) return cached
            fresh()?.let { return it }
            if (!hasLocal && cached.isEmpty()) return refresh(false)
            if (background == null && !hasLocal) return loadOr(cached) { refresh(true) }
            // One already loading is waited for and its rows taken, as it may not tell this page itself.
            val loading = mutex.isLocked
            background?.launch(Dispatchers.IO) {
                val refreshed = if (loading) mutex.withLock { previous().ifEmpty { cached } } else loadOr(cached) { refresh(true) }
                if (refreshed != cached) withContext(Dispatchers.Main) {
                    onRowsChanged(parent, refreshed.size)
                    if (parent == PODCAST_NEW) onRowsChanged(PODCASTS, refreshed.size)
                }
            }
            return cached
        }
    }

    internal var loadHome: suspend () -> List<HomeShelf> = { MusicRepository.home() }
    internal var loadReleases: suspend () -> List<HomeShelf> = { MusicRepository.shelves("FEmusic_new_releases", null) }
    internal var loadMoods: suspend () -> List<MoodGenreSection> = { MusicRepository.moodsAndGenres() }
    private val home = BrowseCache(HOME) { loadHome() }
    private val releases = BrowseCache(RELEASES) { loadReleases() }
    private val moods = BrowseCache(MOODS) { loadMoods() }
    internal var loadMood: suspend (String, String?) -> List<HomeShelf> = { id, params -> MusicRepository.shelves(id, params) }
    private val moodPages = ConcurrentHashMap<String, BrowseCache<HomeShelf>>()
    private val stations = BrowseCache(RADIO) { Radio.popular() }
    private val latestEpisodes: BrowseCache<PodcastEpisode> = BrowseCache(PODCAST_NEW) { loadEpisodes() }
    private suspend fun loadEpisodes() = podcasts.latest(latestEpisodes.previous())
    private val suggestions = BrowseCache(PODCASTS) { podcasts.toTry() }
    private val refreshPlaylists = Mutex()
    /** Whose playlists were last asked for, and when: a page telling the car to load it again mustn't ask again. */
    @Volatile private var playlistsAsked: Pair<String, Long>? = null
    private val collectionPages = ConcurrentHashMap<String, BrowseCache<Song>>()
    private val showPages = ConcurrentHashMap<String, BrowseCache<PodcastEpisode>>()
    private val artistPages = ConcurrentHashMap<String, BrowseCache<com.opentune.data.model.ArtistPage>>()

    // A saved ID can refer to a row missing from a partial download. Only wait for
    // a cold network load when the requested item cannot be served locally.
    private inline fun <T> canList(local: List<T>, requestedId: String?, id: (T) -> String) =
        local.isNotEmpty() && (requestedId == null || !online() ||
            (Downloads.fileFor(requestedId) != null && local.any { id(it) == requestedId }))

    private suspend fun <T> pageRows(
        parent: String,
        cache: ConcurrentHashMap<String, BrowseCache<T>>,
        hasLocal: Boolean,
        complete: Boolean = false,
        load: suspend (Boolean) -> List<T>,
    ): List<T> {
        if (!online()) {
            if (hasLocal) {
                if (complete) fallbackPages.remove(parent) else fallbackPages.add(parent)
                return emptyList()
            }
            throw java.io.IOException("Page unavailable offline")
        }
        if (cache.size >= MAX_SONGS && !cache.containsKey(parent)) cache.clear()
        val page = cache.getOrPut(parent) { BrowseCache(parent, load) }
        val rows = page.rows(hasLocal)
        if (rows.isEmpty() && hasLocal && !complete) fallbackPages.add(parent) else fallbackPages.remove(parent)
        return rows
    }

    /** The podcast library; tests can substitute a local source. */
    internal var podcasts: PodcastSource = PodcastSource.Live

    /** How many root items each browser can show (EXTRAS_KEY_ROOT_CHILDREN_LIMIT), by package. */
    private val rootLimits = ConcurrentHashMap<String, Int>()

    /** Notes the root children limit [browser] asked for when it fetched the root. */
    fun rootRequested(browser: MediaSession.ControllerInfo, hints: Bundle?) {
        val limit = hints?.getInt(MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT, 0) ?: 0
        if (limit > 0) rootLimits[browser.packageName] = limit else rootLimits.remove(browser.packageName)
    }

    /** With one tab, show a directory so even offline browsers can reach every destination. */
    internal fun rootTabs(limit: Int): List<MediaItem> = when (limit) {
        1 -> listOf(tab(DIRECTORY, "Browse", CarIcons.LibraryMusic, grid = true))
        2 -> destinations().filter { it.mediaId == HOME || it.mediaId == LIBRARY }
        3 -> destinations().filterNot { it.mediaId == BROWSE }
        else -> destinations()
    }

    private fun destinations() = listOf(
        tab(HOME, "Home", CarIcons.Home, grid = true),
        tab(RECENT, "Recents", CarIcons.History, grid = false),
        tab(BROWSE, "Browse", CarIcons.Explore, grid = true),
        tab(LIBRARY, "Library", CarIcons.LibraryMusic, grid = true),
    )

    fun root(): MediaItem = folder(ROOT, "NepTune", browsableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)

    /** Extras for the root: search is supported, folders show as a grid and songs as a list. */
    fun rootExtras(): Bundle = Bundle().apply {
        putBoolean(EXTRA_SEARCH_SUPPORTED, true)
        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
    }

    fun item(mediaId: String): MediaItem? = known[mediaId] ?: if (mediaId == ROOT) root() else null

    suspend fun children(
        parentId: String,
        browser: MediaSession.ControllerInfo?,
        requestedId: String? = null,
    ): List<MediaItem> {
        // Before listing: that may fail without a connection, or the connection come back meanwhile.
        if (parentId in WITH_CONNECTION && !online()) shownOffline += parentId
        val limit = browser?.let { rootLimits[it.packageName] } ?: 0
        val page = if (parentId.startsWith(BROWSE_PAGE)) pageId(parentId, BROWSE_PAGE) else null
        val items = when {
            page != null -> {
                val (parent, index) = page
                if ((parent != RELEASES && !parent.startsWith(MOOD)) || index > Int.MAX_VALUE / MAX_SONGS) return emptyList()
                browseRows(parent).drop(index * MAX_SONGS).take(MAX_SONGS)
            }
            parentId == ROOT -> rootTabs(limit)
            parentId == DIRECTORY -> destinations()
            parentId == BROWSE -> browseItems()
            parentId == RELEASES || parentId.startsWith(MOOD) -> {
                val rows = browseRows(parentId)
                if (rows.size <= MAX_SONGS) rows else rows.chunked(MAX_SONGS).mapIndexed { index, chunk ->
                    val first = index * MAX_SONGS + 1
                    folder(BROWSE_PAGE + Uri.encode(parentId) + ":" + index,
                        Tr.f("Items {0}–{1}", first, first + chunk.lastIndex), fallbackIcon = CarIcons.Explore)
                }
            }
            parentId == MOODS -> moods.rows(false).flatMap { section ->
                section.items.mapNotNull { mood ->
                    val key = MOOD + Uri.encode(mood.browseId) + ":" + Uri.encode(mood.params.orEmpty())
                    if (!online() && !hasMoodContent(key)) return@mapNotNull null
                    folder(key,
                        mood.title, artwork = mood.thumbnailUrl, group = section.title, fallbackIcon = CarIcons.Explore)
                }
            }
            parentId.startsWith(MIX) -> {
                val mix = mixes().firstOrNull { MIX + Uri.encode(it.id) == parentId }
                songs(parentId, mix?.songs.orEmpty())
            }
            parentId == DOWNLOADS -> downloadedItems()
            parentId.startsWith(DOWNLOAD_PAGE) -> downloadPage(parentId)
            parentId.startsWith(SONG_PAGE) -> pageId(parentId, SONG_PAGE)?.let { (parent, page) -> longList(parent, wholeList(parent, browser), page) }.orEmpty()
            parentId.startsWith(LETTERS) -> pageId(parentId, LETTERS)?.let { (parent, _) -> letters(parent, wholeList(parent, browser)) }.orEmpty()
            parentId.startsWith(LETTER_PAGE) -> pageId(parentId, LETTER_PAGE)?.let { (parent, at) -> letterPage(parent, wholeList(parent, browser), at) }.orEmpty()
            isDownloadNode(parentId) -> downloadRows(parentId)
            parentId == DOWNLOAD_PLAYLISTS -> downloadedLists(BrowseType.PLAYLIST)
            parentId == DOWNLOAD_ALBUMS -> downloadedAlbums()
            parentId == DOWNLOAD_ARTISTS -> downloadGroups(downloadedFiles().filter(::isMusic), DOWNLOAD_ARTIST, CarIcons.Person, Song::artist)
            parentId == DOWNLOAD_PODCASTS -> downloadGroups(downloadedFiles().filter(::isPodcast), DOWNLOAD_SHOW, CarIcons.Podcasts, ::showName, ::showKey)
            parentId == DOWNLOAD_BOOKS -> downloadedBooks()
            parentId == PODCASTS -> podcastItems()
            parentId == BOOKS -> books()
            parentId.startsWith(BOOK_CHAPTER_PAGE) -> bookChapterPage(parentId)
            parentId.startsWith(BOOK_PAGE) -> bookItems(parentId, requestedId = requestedId)
            parentId == BOOK_CONTINUE -> bookResumeRows()
            // Each episode row on its own, so a tapped episode still resolves after the app restarts.
            parentId == PODCAST_CONTINUE -> episodes(PODCAST_CONTINUE, carryOn(), CONTINUE_TITLE)
            parentId == PODCAST_NEW -> episodes(PODCAST_NEW, newest(emptyList()), NEW_TITLE)
            parentId.startsWith(PODCAST_SHOW) -> showItems(parentId, requestedId)
            parentId == HOME -> homeItems(requestedId)
            parentId == RECENT -> recentItems()
            parentId == LIBRARY -> libraryItems(limit)
            parentId == PLAYLISTS -> playlists()
            parentId == ALBUMS -> savedLists(BrowseType.ALBUM)
            parentId == ARTISTS -> followedArtists()
            parentId == LIKED -> songs(LIKED, LibraryStore.liked.value.map { it.toSong() })
            // Favourite stations, then others played lately; next and previous change station.
            parentId == RADIO -> {
                val saved = radioStations()
                val all = (saved + stations.rows(saved.isNotEmpty())).distinctBy { it.uuid }.take(MAX_SONGS)
                if (all.isNotEmpty()) Radio.queue(all)
                songs(RADIO, all.map { it.toSong() })
            }
            parentId.startsWith(PLAYLIST) -> {
                val playlist = LibraryStore.playlists.value.firstOrNull { it.id == parentId.removePrefix(PLAYLIST) }
                songs(parentId, playlist?.songs.orEmpty().map { it.toSong() })
            }
            parentId.startsWith(COLLECTION) -> collectionItems(parentId, requestedId)
            parentId.startsWith(ARTIST) -> artistItems(parentId, requestedId)
            parentId == SERVER -> serverItems()
            parentId.startsWith(SERVER_ALBUM) -> songs(parentId, Subsonic.album(parentId.removePrefix(SERVER_ALBUM)).second)
            parentId.startsWith(SERVER_PLAYLIST) -> songs(parentId, Subsonic.playlist(parentId.removePrefix(SERVER_PLAYLIST)).second)
            else -> emptyList()
        }
        grantArtwork(items, browser)
        return items
    }

    /** Pages cut down to what plays without a connection, to be shown whole once there is one. */
    private val shownOffline = ConcurrentHashMap.newKeySet<String>()

    /** The network changed: the pages listed without one are told to load again. */
    fun networkChanged() {
        if (shownOffline.isEmpty() || !online()) return
        shownOffline.toList().forEach { if (shownOffline.remove(it)) onRowsChanged(it, Int.MAX_VALUE) }
    }

    suspend fun search(query: String, browser: MediaSession.ControllerInfo): List<MediaItem> {
        val results = ContentFilter.results(MusicRepository.search(query, SearchFilter.ALL), hideExplicit())
        val tracks = found(results.mapNotNull(::songOf)).toSet()
        listed[SEARCH] = tracks.toList()
        val items = results.mapNotNull { result ->
            when (result) {
                is SearchResult.TopTrack -> result.song.takeIf { it in tracks }?.let { song(SEARCH, it) }
                is SearchResult.Track -> result.song.takeIf { it in tracks }?.let { song(SEARCH, it) }
                is SearchResult.Browse -> browseFolder(result.item.browseId, result.item.title, result.item.subtitle, result.item.thumbnailUrl, null)
            }
        }.take(MAX_SONGS)
        grantArtwork(items, browser)
        return items
    }

    /**
     * Items a browser asked to play, as queue items. A single tapped song
     * brings its list with it (see [queueFor]); a spoken request ("play … on OpenTune")
     * plays the best match, and autoplay carries on after it.
     */
    suspend fun resolve(
        items: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
        currentItem: MediaItem? = null,
    ): MediaSession.MediaItemsWithStartPosition {
        val single = items.singleOrNull()
        if (single != null) {
            if (single.mediaId == RESUME_QUEUE) {
                if (currentItem != null && !(hideExplicit() && currentItem.toSong().isExplicit == true)) {
                    val keepQueue = MediaItem.Builder().setMediaId(RESUME_QUEUE).setUri(Uri.EMPTY).setTag(KeepCurrentQueue).build()
                    return MediaSession.MediaItemsWithStartPosition(listOf(keepQueue), 0, C.TIME_UNSET)
                }
                return resumeQueue() ?: throw UnsupportedOperationException("Nothing to resume")
            }
            if (single.mediaId.startsWith(SHUFFLE)) {
                val parent = Uri.decode(single.mediaId.removePrefix(SHUFFLE))
                val songs = wholeList(parent, null).shuffled()
                if (songs.isEmpty()) throw UnsupportedOperationException("Nothing to shuffle")
                return queue(songs, 0, 0L, download = isDownloadNode(parent))
            }
            val query = single.requestMetadata.searchQuery
            if (single.mediaId.isEmpty() && query != null) return voice(query)
            val (listedIn, videoId) = split(single.mediaId) ?: (null to single.mediaId)
            // `downloads` was the list of every download before it became the Downloaded tab;
            // an id saved from then (what a car last played) still plays on through them all.
            val parent = if (listedIn == DOWNLOADS) DOWNLOADS_ALL else listedIn
            val download = parent?.let(::isDownloadNode) == true
            if (parent == BOOK_CONTINUE && Audiobooks.isChapter(videoId)) {
                continueBook(Audiobooks.bookOf(videoId))?.let { return it }
            }
            if (parent == RECENT) {
                recentSong(videoId)?.let { track ->
                    val position = when {
                        Audiobooks.isChapter(videoId) -> bookPosition(videoId, startPositionMs)
                        isPodcast(track) -> episodePosition(videoId, startPositionMs)
                        else -> startPositionMs
                    }
                    return queue(listOf(track), 0, position, explicit = startPositionMs > 0)
                }
            }
            if (parent?.startsWith(PODCAST_PREFIX) == true) {
                Podcasts.progress.value[videoId]?.episode?.let { episode ->
                    val position = episodePosition(videoId, startPositionMs)
                    return queue(listOf(episode.toSong()), 0, position, explicit = startPositionMs > 0)
                }
            }
            // Rebuild downloaded rows from storage even if the car opened this page earlier.
            // A finished download can have been removed since the row was displayed.
            val songs = parent?.let {
                val retry = online() && it in fallbackPages
                val missing = listed[it]?.none { song -> song.videoId == videoId } != false
                if (download || retry || missing) {
                    val target = shelfOwner(it)
                    loadOr(emptyList()) { children(target, null, requestedId = videoId) }
                }
                val owner = shelfOwner(it)
                val direct = listed[it]
                if (owner == it || direct?.any { song -> song.videoId == videoId } == true) direct
                else listed.entries.firstOrNull { (key, tracks) ->
                    shelfOwner(key) == owner && tracks.any { song -> song.videoId == videoId }
                }?.value
            }
            episodes[videoId]?.let(Podcasts::starting)
            if (parent != null) {
                val at = songs?.indexOfFirst { it.videoId == videoId } ?: -1
                if (songs != null && at >= 0) {
                    val (items, start) = queueFor(parent, songs, at)
                    val selected = items[start]
                    if (parent.startsWith(DOWNLOAD_SHOW) && !Podcasts.isEpisode(videoId)) {
                        Podcasts.starting(downloadedEpisodes(listOf(selected)).single())
                    }
                    val position = when {
                        Audiobooks.isChapter(videoId) -> bookPosition(videoId, startPositionMs)
                        isPodcast(selected) -> episodePosition(videoId, startPositionMs)
                        else -> startPositionMs
                    }
                    return queue(items, start, position, explicit = startPositionMs > 0, download = download)
                }
                if (download) throw UnsupportedOperationException("This download is no longer on the phone")
            }
        }
        return MediaSession.MediaItemsWithStartPosition(items.map { toQueueItem(it) }, startIndex, startPositionMs)
    }

    /**
     * The queue for the song at [at] in [songs], tapped in the list [parent]: a list of its own
     * (an album, a playlist, Liked songs, an artist's top songs, the radio stations) plays on from
     * there, in its order. Home's rows of songs (Quick picks, Listen again), Recent and search
     * results only sit together loosely, and an episode is one thing to hear: the song plays alone, and its radio follows it, as on
     * YouTube Music and in the app. Queued with the rest of such a row, the songs after it had
     * nothing to do with the song playing.
     */
    internal fun queueFor(parent: String, songs: List<Song>, at: Int): Pair<List<Song>, Int> =
        if (parent.startsWith(HOME_SHELF) || parent == RECENT || parent == SEARCH ||
            parent.startsWith("$RELEASES:") || parent.startsWith(MOOD) ||
            parent.startsWith(PODCAST_PREFIX) || parent.startsWith(DOWNLOAD_SHOW)
        ) listOf(songs[at]) to 0 else songs to at

    /** Use the same allowed starting item for Home and Android media resumption. */
    private fun resumeIndex(saved: QueueStore.Saved): Int? {
        if (saved.songs.isEmpty()) return null
        val start = saved.index.coerceIn(saved.songs.indices)
        return (start..saved.songs.lastIndex).firstOrNull { !hiddenRef(saved.songs[it]) }
            ?: (0 until start).firstOrNull { !hiddenRef(saved.songs[it]) }
    }

    internal suspend fun resumeQueue(): MediaSession.MediaItemsWithStartPosition? {
        val saved = loadSavedQueue()?.takeIf { it.songs.isNotEmpty() } ?: return null
        val songs = saved.songs.mapIndexed { index, ref ->
            ref.toSong().copy(queueTier = saved.tiers?.getOrNull(index) ?: QueueTier.CONTEXT, queueSource = saved.source)
        }
        val start = resumeIndex(saved) ?: return null
        val position = if (start == saved.index.coerceIn(songs.indices)) saved.positionMs.coerceAtLeast(0) else 0L
        return queue(songs, start, position, explicit = true)
    }

    private fun queue(
        songs: List<Song>,
        start: Int,
        position: Long,
        explicit: Boolean = false,
        download: Boolean = false,
    ): MediaSession.MediaItemsWithStartPosition {
        val useLocal = download || !online()
        val items = songs.mapIndexedNotNull { index, song ->
            if (hideExplicit() && song.isExplicit == true) return@mapIndexedNotNull null
            // A book is one recording: a chapter on the phone plays from there, whichever others stream.
            val file = if (useLocal || Audiobooks.isChapter(song.videoId)) Downloads.fileFor(song.videoId) else null
            if (download && file == null) return@mapIndexedNotNull null
            val item = song.toMediaItem().buildUpon().apply {
                file?.let { setUri(Uri.fromFile(it)) }
                if (index == start && explicit) setTag(ExplicitEpisodeStart)
            }.build()
            IndexedValue(index, item)
        }
        val at = items.indexOfFirst { it.index == start }
        if (at < 0) throw UnsupportedOperationException(
            if (download) "This download is no longer on the phone" else "This item is unavailable with content filtering enabled"
        )
        return MediaSession.MediaItemsWithStartPosition(items.map { it.value }, at, position)
    }

    private fun episodePosition(id: String, requested: Long): Long =
        if (requested > 0) requested else Podcasts.resumeAt(id) ?: requested

    private suspend fun continueBook(bookId: String): MediaSession.MediaItemsWithStartPosition? {
        val local = downloadedChapters(bookId)
        val initial = Audiobooks.progress.value[bookId] ?: return null
        val localIds = local.map(Song::videoId)
        val localIndex = if (initial.chapterEnded) {
            val next = Audiobooks.nextChapter(initial)
            if (next != null) localIds.indexOf(next).takeIf { it >= 0 } else initial.resumeIndex(localIds)
        } else initial.resumeIndex(localIds)
        if (localIndex != null && (!online() || localIds.containsAll(Audiobooks.savedOrder(bookId).ifEmpty { listOf("") }))) {
            return queue(local, localIndex, initial.positionFor(local[localIndex].videoId) ?: 0L,
                explicit = true, download = true)
        }
        val chapters = wholeBook(bookId)
        // Re-read after the network request. The listener may have moved to a new chapter.
        val saved = Audiobooks.progress.value[bookId] ?: return null
        if (saved.finished && chapters.isNotEmpty()) return queue(chapters, 0, 0L, explicit = true)
        val expected = Audiobooks.nextChapter(saved)
        val index = if (expected != null) chapters.indexOfFirst { it.videoId == expected }.takeIf { it >= 0 }
            else saved.resumeIndex(chapters.map(Song::videoId))
        if (index != null) return queue(chapters, index, saved.positionFor(chapters[index].videoId) ?: 0L, explicit = true)
        if (saved.chapterEnded) {
            val catalogue = Audiobooks.savedOrder(bookId)
            if (chapters.isNotEmpty() && catalogue.lastOrNull() == saved.chapterId) {
                Audiobooks.save(saved.chapterId, saved.positionMs, saved.title, saved.author, reachedEnd = true)
                return queue(chapters, 0, 0L, explicit = true)
            }
            // Nothing says where the book ends, and there's no chapter here after this one: from its start.
            if (catalogue.isEmpty() && chapters.size > 1 && chapters.last().videoId == saved.chapterId) return queue(chapters, 0, 0L, explicit = true)
            throw java.io.IOException("Next chapter unavailable")
        }
        return queue(listOf(bookSong(saved)), 0, saved.positionFor(saved.chapterId) ?: 0L, explicit = true)
    }

    private fun bookPosition(id: String, requested: Long): Long =
        if (requested > 0) requested else Audiobooks.progress.value[Audiobooks.bookOf(id)]?.positionFor(id) ?: requested

    /** Rebuild the shelf from its owning page when the car retains a playable ID. */
    private fun shelfOwner(parent: String): String = when {
        parent.startsWith(HOME_SHELF) -> HOME
        parent.startsWith("$RELEASES:") -> RELEASES
        parent.startsWith(MOOD) && parent.substringAfterLast(':').toIntOrNull() != null ->
            parent.substringBeforeLast(':')
        else -> parent
    }

    private suspend fun knownExplicit(parent: String, id: String): Boolean {
        if (History.records.value.any { it.videoId == id && it.explicit == true } ||
            LibraryStore.liked.value.any { it.videoId == id && it.explicit == true } ||
            LibraryStore.playlists.value.any { list -> list.songs.any { it.videoId == id && it.explicit == true } }
        ) return true
        if (parent.startsWith(MIX)) {
            return savedMixes().any { mix ->
                MIX + Uri.encode(mix.id) == parent && mix.songs.any { it.videoId == id && it.isExplicit == true }
            }
        }
        if (parent.startsWith(COLLECTION)) {
            val cached = withContext(Dispatchers.IO) { LibraryCache.inspect(parent.removePrefix(COLLECTION)) }
            return cached?.songs.orEmpty().any { it.videoId == id && it.isExplicit == true } ||
                collectionPages[parent]?.previous().orEmpty().any { it.videoId == id && it.isExplicit == true }
        }
        if (parent.startsWith(ARTIST)) {
            return artistPages[parent]?.previous().orEmpty().any { page ->
                page.songs.any { it.videoId == id && it.isExplicit == true }
            }
        }
        val owner = shelfOwner(parent)
        val shelves = when (owner) {
            HOME -> home.previous() + MusicRepository.homeSeedSnapshot.value.orEmpty() + MusicRepository.homeMore.value
            RELEASES -> releases.previous()
            else -> moodPages[owner]?.previous().orEmpty()
        }
        return shelves.any { shelf -> shelf.items.any { it.videoId == id && it.explicit } }
    }

    private fun recentSong(id: String): Song? {
        Podcasts.progress.value[id]?.episode?.let { return it.toSong() }
        val history = History.records.value.firstOrNull { it.videoId == id }?.toSong()
        if (!Audiobooks.isChapter(id)) return history
        val book = Audiobooks.progress.value[Audiobooks.bookOf(id)] ?: return history
        return (history ?: bookSong(book)).copy(videoId = id, albumName = book.title, artist = book.author)
    }

    suspend fun toQueueItem(item: MediaItem): MediaItem {
        val (parent, videoId) = split(item.mediaId) ?: (null to item.mediaId)
        val downloaded = parent != null && (parent == DOWNLOADS || isDownloadNode(parent))
        val local = if (downloaded || !online()) Downloads.fileFor(videoId) else null
        if (downloaded && local == null) throw UnsupportedOperationException("This download is no longer on the phone")
        if (parent == null) return item.buildUpon().setUri(local?.let(Uri::fromFile) ?: trackUri(videoId)).build()
        // Both adding and playing a saved ID can reach this path. A missing row
        // is not evidence of an explicit label, even after a successful reload.
        if (hideExplicit() && (item.toSong().isExplicit == true || knownExplicit(parent, videoId))) {
            throw UnsupportedOperationException("Explicit item hidden")
        }
        val known = listed[parent]?.firstOrNull { it.videoId == videoId }
            ?: Downloads.entries.value[videoId]?.song?.toSong()
            ?: if (parent == RECENT || parent.startsWith(HOME_SHELF)) recentSong(videoId) else null
        val song = known ?: Song(
            videoId = videoId,
            title = item.mediaMetadata.title?.toString().orEmpty(),
            artist = item.mediaMetadata.artist?.toString().orEmpty(),
            thumbnailUrl = null,
        )
        if (hideExplicit() && song.isExplicit == true) throw UnsupportedOperationException("Explicit item hidden")
        val queued = song.toMediaItem()
        return if (local != null) queued.buildUpon().setUri(Uri.fromFile(local)).build() else queued
    }

    private suspend fun voice(query: String): MediaSession.MediaItemsWithStartPosition {
        val songs = if (query.isBlank()) {
            // "Play music": what was played lately, or the liked songs.
            filtered(History.recents(History.records.value, MAX_SONGS)).ifEmpty { filtered(LibraryStore.liked.value.map { it.toSong() }) }.shuffled()
        } else {
            // The mixed search leads with YouTube's best match; songs only if it has none.
            found(MusicRepository.search(query, SearchFilter.ALL).mapNotNull(::songOf)).firstOrNull()?.let(::listOf)
                ?: found(MusicRepository.search(query, SearchFilter.SONGS).mapNotNull(::songOf)).take(1)
        }
        Log.d(TAG, "voice request \"$query\": ${songs.size} song(s)")
        return MediaSession.MediaItemsWithStartPosition(filtered(songs).map { it.toMediaItem() }, 0, 0L)
    }

    private fun hiddenRef(ref: com.opentune.data.library.SongRef) = hideExplicit() && ref.explicit == true

    private fun playable(id: String): Boolean =
        online() || LocalMusic.isLocal(id) || Downloads.fileFor(id) != null

    private fun available(songs: List<Song>): List<Song> = filtered(songs).filter { playable(it.videoId) }

    // Scanning every saved album on each tab switch is costly. Cache track IDs briefly,
    // scoped to the library owner, and check file availability against current downloads.
    private val offlineAlbums = ConcurrentHashMap<Pair<String, String>, Pair<Long, List<String>>>()

    private fun availableCollection(id: String): Boolean {
        if (online() || DownloadedLists.get(id)?.songIds?.any(::playable) == true) return true
        val owner = LibraryCache.owner()
        if (!AppSettings.library.value.cachePlaylists) return false
        val key = owner to id
        val now = elapsedMs()
        val tracks = offlineAlbums[key]?.takeIf { now - it.first < 30_000L }?.second
            ?: LibraryCache.inspect(id, owner)?.songs.orEmpty().map { it.videoId }.also {
                if (offlineAlbums.size >= 4 * MAX_SONGS) offlineAlbums.clear()
                offlineAlbums[key] = now to it
            }
        return tracks.any(::playable)
    }

    private fun availableItem(item: ShelfItem): Boolean =
        !(hideExplicit() && item.explicit) && (item.browseId?.let(::availableCollection) ?: (item.videoId?.let(::playable) == true))

    /** The mixes made here, and the plays, hidden songs and hour they were made for. */
    @Volatile private var carMixes: Pair<Any, List<DailyMixes.Mix>>? = null

    private fun savedMixes() =
        DailyMixes.latest.ifEmpty {
            // The car can start the player without the phone's Home, which makes them.
            val made = Triple(History.records.value, LibraryStore.hidden.value, System.currentTimeMillis() / 3_600_000L)
            carMixes?.takeIf { it.first == made }?.second
                ?: DailyMixes.build(made.first, hidden = made.second).also { carMixes = made to it }
        } + MixSnapshots.mixes(MixSnapshots.GENRES).value +
            MixSnapshots.mixes(MixSnapshots.DISCOVER).value

    private fun mixes(): List<DailyMixes.Mix> {
        return savedMixes().distinctBy { it.id }.mapNotNull { mix ->
            val tracks = available(LibraryStore.hidden.value.songs(mix.songs))
            if (tracks.isEmpty()) null else mix.copy(songs = tracks)
        }
    }

    internal fun mergeHome(first: List<HomeShelf>, more: List<HomeShelf>) =
        (first + more).distinctBy { it.title.lowercase() to it.subtitle.lowercase() }

    private suspend fun homeItems(requestedId: String?): List<MediaItem> {
        val resume = homeResumeItems()
        val records = LibraryStore.hidden.value.records(History.records.value)
        val local = SpeedDial.fromHistory(records, collections = ListenedCollections.plays.value).filter(::availableItem)
        val savedMixes = mixes()
        val seed = MusicRepository.homeSeedSnapshot.value.orEmpty()
        val more = MusicRepository.homeMore.value
        val hasLocal = resume.isNotEmpty() || local.isNotEmpty() || savedMixes.isNotEmpty() ||
            seed.isNotEmpty() || more.isNotEmpty()
        // A saved shortcut may be an account suggestion missing from this phone.
        // A resume tile or local mix alone cannot supply its title after a restart.
        val needsRemote = requestedId != null && Downloads.fileFor(requestedId) == null &&
            local.none { it.videoId == requestedId } && (seed + more).none { shelf ->
                shelf.items.any { it.videoId == requestedId }
            }
        val first = home.rows(hasLocal && !needsRemote).ifEmpty { seed }
        val shelves = LibraryStore.hidden.value.shelves(ContentFilter.shelves(mergeHome(first, more), hideExplicit()))
        val personal = shelves.firstOrNull { SpeedDial.isSpeedDial(it.title) }
            ?: shelves.firstOrNull { it.personal }
        val shortcuts = SpeedDial.personalized(local, personal?.items.orEmpty())
            .filter(::availableItem)
            .take(PER_SHELF)
        val (tile, continuing) = resume.partition { it.mediaId == RESUME_QUEUE }
        return buildList {
            addAll(tile)
            addAll(shelfRows("home:shortcuts", listOf(HomeShelf(Tr.t("Shortcuts"), shortcuts))))
            addAll(continuing)
            savedMixes.take(PER_SHELF).forEach { mix ->
                add(folder(MIX + Uri.encode(mix.id), mix.title, mix.subtitle, mix.covers.firstOrNull(),
                    MediaMetadata.MEDIA_TYPE_PLAYLIST, group = "Your mixes", artworkId = downloadCover(mix.songs),
                    fallbackIcon = CarIcons.QueueMusic))
            }
            addAll(shelfRows("home", shelves.filterNot { it == personal }))
        }
    }

    private suspend fun browseRows(parent: String): List<MediaItem> {
        if (parent == RELEASES) return shelfRows(RELEASES, releases.rows(false))
        val key = parent.removePrefix(MOOD)
        val id = Uri.decode(key.substringBefore(':'))
        val params = Uri.decode(key.substringAfter(':', "")).ifEmpty { null }
        if (moodPages.size >= MAX_SHELVES && !moodPages.containsKey(parent)) moodPages.clear()
        val page = moodPages.getOrPut(parent) { BrowseCache(parent) { loadMood(id, params) } }
        val shelves = page.rows(false)
        if (!online() && shelves.isEmpty()) throw java.io.IOException("Mood unavailable offline")
        return shelfRows(parent, shelves)
    }

    private fun shelfRows(prefix: String, shelves: List<HomeShelf>): List<MediaItem> {
        val browse = prefix == RELEASES || prefix.startsWith(MOOD)
        val sections = if (browse) shelves else shelves.take(MAX_SHELVES)
        // Drop obsolete indices when a shelf vanishes or moves, keeping Home shortcuts separate.
        listed.keys.removeAll { key ->
            key.startsWith("$prefix:") && key.removePrefix("$prefix:").toIntOrNull() != null
        }
        return sections.flatMapIndexed { index, shelf ->
            val parent = "$prefix:$index"
            val all = shelf.items.filter(::availableItem)
            val items = if (browse) all else all.take(PER_SHELF)
            listed[parent] = items.mapNotNull { it.toSongOrNull() }
            items.mapNotNull { item ->
                val browseId = item.browseId
                if (browseId != null) browseFolder(browseId, item.title, item.subtitle, item.thumbnailUrl, shelf.title)
                else item.toSongOrNull()?.let { song(parent, it, group = shelf.title) }
            }
        }
    }

    // Updated on the main thread only after the active session was notified.
    private var lastRecents: List<MediaItem>? = null

    internal suspend fun notifyRecents(notify: (Int) -> Boolean) {
        val rows = withContext(Dispatchers.IO) { recentItems() }
        if (rows != lastRecents && notify(rows.size)) lastRecents = rows
    }

    private fun recentItems(): List<MediaItem> {
        val records = LibraryStore.hidden.value.records(History.records.value)
        val recent = filtered(History.recents(records, MAX_SONGS)).filter { isMusic(it) && playable(it.videoId) }
        listed[RECENT] = recent
        val times = records.asSequence().distinctBy { it.videoId }.take(MAX_SONGS).associate { it.videoId to it.playedAt }
        val rows = mutableListOf<Pair<Long, MediaItem>>()
        recent.forEach { rows += times.getValue(it.videoId) to song(RECENT, it) }
        ListenedCollections.plays.value.forEach { entry ->
            val at = entry.playedAt.firstOrNull() ?: return@forEach
            if (availableCollection(entry.browseId)) {
                rows += at to browseFolder(entry.browseId, entry.title, entry.subtitle, entry.thumbnailUrl, null)
            }
        }
        Podcasts.progress.value.values.filter { it.hasProgress && playable(it.episode.videoId) }
            .sortedByDescending { it.updatedAt }.distinctBy { it.episode.showBrowseId ?: it.episode.showTitle }
            .forEach { play ->
                val episode = play.episode
                val id = episode.showBrowseId
                val row = if (id != null) folder(PODCAST_SHOW + id, episode.showTitle,
                    artwork = episode.thumbnailUrl, type = MediaMetadata.MEDIA_TYPE_PODCAST, fallbackIcon = CarIcons.Podcasts)
                else episodes(PODCAST_CONTINUE, listOf(episode), null, rememberList = false).single()
                rows += play.updatedAt to row
            }
        Audiobooks.inProgress().filter { playable(Audiobooks.nextChapter(it) ?: it.chapterId) }.forEach { book ->
            rows += book.updatedAt to folder(BOOK_PAGE + Uri.encode(book.bookId), book.title, book.author,
                Audiobooks.Book(book.bookId, book.title, book.author).coverUrl,
                type = MediaMetadata.MEDIA_TYPE_AUDIO_BOOK, fallbackIcon = CarIcons.MenuBook)
        }
        return rows.sortedByDescending { it.first }.map { it.second }.distinctBy { it.mediaId }.take(MAX_SONGS)
    }

    private fun hasMoodContent(key: String): Boolean =
        moodPages[key]?.previous().orEmpty().any { shelf -> shelf.items.any(::availableItem) }

    private suspend fun browseItems(): List<MediaItem> = buildList {
        if (online() || releases.rows(true).any { shelf -> shelf.items.any(::availableItem) }) add(category(RELEASES, "New releases", CarIcons.NewReleases))
        if (online() || latestEpisodes.rows(true).any { playable(it.videoId) }) add(category(PODCAST_NEW, NEW_TITLE, CarIcons.Podcasts))
        if (online() || moodPages.keys.any(::hasMoodContent)) add(category(MOODS, "Moods & genres", CarIcons.Explore))
        if (online() || radioStations().isNotEmpty() || stations.rows(true).isNotEmpty()) {
            add(category(RADIO, "Radio stations", CarIcons.Radio))
        }
        if (isEmpty()) throw java.io.IOException("Browse unavailable offline")
    }

    internal suspend fun homeResumeItems(): List<MediaItem> = buildList {
        loadSavedQueue()?.let { saved ->
            val ref = resumeIndex(saved)?.let(saved.songs::get)
            if (ref != null && filtered(listOf(ref.toSong())).isNotEmpty() && playable(ref.videoId)) {
                val item = song("home-resume", ref.toSong(), fallbackIcon = CarIcons.PlayArrow)
                add(item.buildUpon().setMediaId(RESUME_QUEUE).setMediaMetadata(item.mediaMetadata.buildUpon()
                    .setTitle(com.opentune.i18n.Tr.t("Resume playback"))
                    .setSubtitle(ref.title)
                    .setExtras(Bundle(item.mediaMetadata.extras ?: Bundle()).apply {
                        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
                    })
                    .build()).build().also { known[it.mediaId] = it })
            }
        }
        addAll(episodes(PODCAST_CONTINUE, carryOn(), CONTINUE_TITLE))
        addAll(bookResumeRows(CONTINUE_TITLE))
    }

    internal fun libraryItems(limit: Int = 0): List<MediaItem> = buildList {
        if (limit == 2) add(category(RECENT, "Recents", CarIcons.History))
        if (limit == 2 || limit == 3) add(category(BROWSE, "Browse", CarIcons.Explore))
        add(category(DOWNLOADS, "Downloaded", CarIcons.DownloadDone))
        if (!online()) {
            if (LibraryStore.liked.value.any { !hiddenRef(it) && playable(it.videoId) }) add(category(LIKED, "Liked songs", CarIcons.Favorite))
            val files = downloadedFiles()
            if (files.any(::isMusic) || LibraryStore.playlists.value.any { list -> list.songs.any { playable(it.videoId) } }) {
                add(category(PLAYLISTS, "Playlists", CarIcons.QueueMusic))
            }
            if (files.any { isMusic(it) && !it.albumName.isNullOrBlank() } || downloadedLists(BrowseType.ALBUM).isNotEmpty()) {
                add(category(DOWNLOAD_ALBUMS, "Albums", CarIcons.Album))
            }
            if (files.any(::isMusic)) add(category(DOWNLOAD_ARTISTS, "Artists", CarIcons.Person))
            if (files.any(::isPodcast)) add(category(DOWNLOAD_PODCASTS, "Podcasts", CarIcons.Podcasts))
            if (files.any { Audiobooks.isChapter(it.videoId) }) add(category(DOWNLOAD_BOOKS, "Books", CarIcons.MenuBook))
            return@buildList
        }
        add(category(LIKED, "Liked songs", CarIcons.Favorite))
        add(category(PLAYLISTS, "Playlists", CarIcons.QueueMusic))
        add(category(ALBUMS, "Albums", CarIcons.Album))
        add(category(ARTISTS, "Artists", CarIcons.Person))
        add(category(PODCASTS, "Podcasts", CarIcons.Podcasts))
        add(category(BOOKS, "Books", CarIcons.MenuBook))
        if (Subsonic.server.value != null) add(folder(SERVER, "Your music server", fallbackIcon = CarIcons.Storage))
    }

    private suspend fun playlists(): List<MediaItem> = buildList {
        val icon = CarIcons.QueueMusic
        if (!online()) addAll(downloadedLists(BrowseType.PLAYLIST))
        val local = LibraryStore.playlists.value
        local.filter { online() || it.songs.any { ref -> !hiddenRef(ref) && playable(ref.videoId) } }.forEach { playlist ->
            add(folder("$PLAYLIST${playlist.id}", playlist.name, artwork = playlist.coverUrl ?: playlist.songs.firstOrNull()?.thumbnailUrl,
                type = MediaMetadata.MEDIA_TYPE_PLAYLIST, fallbackIcon = icon))
        }
        if (online() && AccountStore.signedIn.value) {
            val cached = LibraryCache.playlists.value
            val owner = LibraryCache.owner()
            val hasLocal = isNotEmpty() || cached.isNotEmpty() || savedLists(BrowseType.PLAYLIST).isNotEmpty()
            val account = if (background != null && hasLocal) {
                val asked = playlistsAsked?.takeIf { it.first == owner && elapsedMs() - it.second < BROWSE_FRESH_MS }
                if (asked == null && !refreshPlaylists.isLocked) background.launch(Dispatchers.IO) {
                    refreshPlaylists.withLock {
                        val fresh = accountPlaylists(cached, online()) {
                            MusicRepository.libraryPlaylists().also { playlistsAsked = owner to elapsedMs() }
                        }
                        if (owner == LibraryCache.owner() && fresh != cached && LibraryCache.playlists.value != cached) {
                            withContext(Dispatchers.Main) { onRowsChanged(PLAYLISTS, fresh.size) }
                        }
                    }
                }
                cached
            } else MusicRepository.libraryPlaylists()
            com.opentune.data.library.PlaylistLinks.unlinked(account, local).filterNot { hideExplicit() && it.explicit }.forEach { list ->
                list.browseId?.let { add(browseFolder(it, list.title, list.subtitle, list.thumbnailUrl, null, fallbackIcon = icon)) }
            }
        }
        if (online()) addAll(savedLists(BrowseType.PLAYLIST))
    }.distinctBy { it.mediaId }

    internal suspend fun accountPlaylists(
        cached: List<ShelfItem>,
        online: Boolean,
        load: suspend () -> List<ShelfItem>,
    ): List<ShelfItem> = if (online) loadOr(cached, load) else cached

    private fun savedLists(type: BrowseType): List<MediaItem> =
        LibraryStore.savedLists.value.filter { MusicRepository.typeOf(it.browseId) == type }.map {
            browseFolder(it.browseId, it.title, it.subtitle, it.thumbnailUrl, null,
                fallbackIcon = if (type == BrowseType.ALBUM) CarIcons.Album else CarIcons.QueueMusic)
        }

    private fun followedArtists(): List<MediaItem> = NewReleases.followed.value.map {
        browseFolder(it.browseId, it.name, "", it.thumbnailUrl, null, fallbackIcon = CarIcons.Person)
    }

    private suspend fun collectionItems(parent: String, requestedId: String? = null): List<MediaItem> {
        val id = parent.removePrefix(COLLECTION)
        val cached = withContext(Dispatchers.IO) { LibraryCache.inspect(id) }
        val allowed = ContentFilter.songs(cached?.songs.orEmpty(), hideExplicit())
        val playableRows = allowed.filter { playable(it.videoId) }
        val local = playableRows.ifEmpty { downloadedSongs(DownloadedLists.get(id)) }
        val complete = playableRows.isNotEmpty() && playableRows.size == allowed.size &&
            (requestedId == null || playableRows.any { it.videoId == requestedId })
        val tracks = pageRows(parent, collectionPages, complete || canList(local, requestedId) { it.videoId }, complete) {
            MusicRepository.collection(id).songs
        }.ifEmpty { local }
        return songs(parent, tracks)
    }

    internal fun downloadedItems(): List<MediaItem> = listOfNotNull(
        category(DOWNLOAD_PLAYLISTS, "Playlists", CarIcons.QueueMusic),
        category(DOWNLOAD_ALBUMS, "Albums", CarIcons.Album),
        category(DOWNLOAD_ARTISTS, "Artists", CarIcons.Person),
        category(DOWNLOAD_PODCASTS, "Podcasts", CarIcons.Podcasts),
        category(DOWNLOAD_BOOKS, "Books", CarIcons.MenuBook).takeIf { downloadedFiles().any { Audiobooks.isChapter(it.videoId) } },
    )

    private fun category(id: String, title: String, icon: Int): MediaItem =
        folder(id, title, fallbackIcon = icon, itemStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_CATEGORY_GRID_ITEM)

    private fun downloadedFiles(oldestFirst: Boolean = false): List<Song> {
        val files = Downloads.doneNow()
        // Sort the snapshot directly. Reversing the newest-first list would also reverse ties.
        val ordered = if (oldestFirst) files.sortedBy { it.addedAt } else files.sortedByDescending { it.addedAt }
        return filtered(ordered.filter { Downloads.fileFor(it.song.videoId) != null }.map { it.song.toSong() })
    }

    private fun downloadedLists(type: BrowseType): List<MediaItem> = buildList {
        if (type == BrowseType.PLAYLIST) {
            val music = downloadedFiles().filter(::isMusic)
            add(folder(DOWNLOAD_TRACKS, "All downloaded songs", type = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                artworkId = downloadCover(music), fallbackIcon = CarIcons.Download))
        }
        DownloadedLists.lists.value.forEach { list ->
            val album = MusicRepository.typeOf(list.id) == BrowseType.ALBUM
            if (album != (type == BrowseType.ALBUM)) return@forEach
            val tracks = downloadedSongs(list)
            if (!DownloadedLists.shows(list, tracks.size)) return@forEach
            add(folder("$DOWNLOADED_LIST${list.id}", list.title,
                artwork = if (online()) list.thumbnailUrl else null,
                artworkId = downloadCover(tracks),
                type = if (album) MediaMetadata.MEDIA_TYPE_ALBUM else MediaMetadata.MEDIA_TYPE_PLAYLIST,
                fallbackIcon = if (album) CarIcons.Album else CarIcons.QueueMusic))
        }
    }

    private fun downloadedSongs(list: DownloadedLists.Saved?): List<Song> = filtered(list?.songIds.orEmpty().mapNotNull { id ->
        Downloads.entries.value[id]?.takeIf { Downloads.fileFor(id) != null }?.song?.toSong()
    })

    private fun downloadedAlbums(): List<MediaItem> {
        val lists = downloadedLists(BrowseType.ALBUM)
        val listedIds = lists.flatMap { DownloadedLists.get(it.mediaId.removePrefix(DOWNLOADED_LIST))?.songIds.orEmpty() }.toSet()
        val independentlyDownloaded = downloadedFiles().filter { isMusic(it) && it.videoId !in listedIds && !it.albumName.isNullOrBlank() }
        return lists + independentlyDownloaded.groupBy(::albumKey).map { (key, songs) ->
            val first = songs.first()
            folder(DOWNLOAD_ALBUM + Uri.encode(key), first.albumName.orEmpty(), first.artist,
                artworkId = downloadCover(songs), type = MediaMetadata.MEDIA_TYPE_ALBUM, fallbackIcon = CarIcons.Album)
        }
    }

    private fun albumKey(song: Song) = "${song.artist}\n${song.albumName.orEmpty()}"
    private fun showName(song: Song) = Podcasts.progress.value[song.videoId]?.episode?.showTitle
        ?.takeIf { it.isNotBlank() } ?: song.albumName?.takeIf { it.isNotBlank() }
        ?: song.artist.ifBlank { com.opentune.i18n.Tr.t("Other podcasts") }
    private fun showKey(song: Song) = Podcasts.progress.value[song.videoId]?.episode?.showBrowseId ?: showName(song)
    private fun downloadCover(songs: List<Song>): String? =
        songs.firstOrNull { Downloads.artFor(it.videoId) != null }?.videoId
    private fun isPodcast(song: Song) = Podcasts.isEpisode(song.videoId) || com.opentune.data.podcasts.PodcastFeeds.isFeedEpisode(song.videoId)
    private fun isMusic(song: Song) = !isPodcast(song) && !Audiobooks.isChapter(song.videoId)

    private fun downloadGroups(
        songs: List<Song>,
        prefix: String,
        icon: Int,
        name: (Song) -> String,
        keyOf: (Song) -> String = name,
    ): List<MediaItem> = songs.groupBy(keyOf).filterKeys { it.isNotBlank() }.map { (key, group) ->
        folder(prefix + Uri.encode(key), name(group.first()), artworkId = downloadCover(group), fallbackIcon = icon)
    }

    private fun downloadedEpisodes(songs: List<Song>): List<PodcastEpisode> = songs.map { song ->
        Podcasts.progress.value[song.videoId]?.episode
            ?: PodcastEpisode(song.videoId, song.title, showName(song), thumbnailUrl = song.thumbnailUrl)
    }

    // Android Auto does not request further API pages. Present deep local lists as subfolders.
    // The rows on each page keep their original parent so a tap still brings the whole queue.
    private fun downloadRows(parent: String, page: Int? = null): List<MediaItem> {
        fun key(prefix: String) = Uri.decode(parent.removePrefix(prefix))
        val list = when {
            parent == DOWNLOADS_ALL -> downloadedFiles()
            parent == DOWNLOAD_TRACKS -> downloadedFiles().filter(::isMusic)
            parent.startsWith(DOWNLOADED_LIST) -> downloadedSongs(DownloadedLists.get(parent.removePrefix(DOWNLOADED_LIST)))
            parent.startsWith(DOWNLOAD_ALBUM) -> downloadedFiles(oldestFirst = true).filter { isMusic(it) && albumKey(it) == key(DOWNLOAD_ALBUM) }
            parent.startsWith(DOWNLOAD_ARTIST) -> downloadedFiles().filter { isMusic(it) && it.artist == key(DOWNLOAD_ARTIST) }
            parent.startsWith(DOWNLOAD_SHOW) -> downloadedFiles().filter { isPodcast(it) && showKey(it) == key(DOWNLOAD_SHOW) }
            parent.startsWith(DOWNLOAD_BOOK) -> downloadedChapters(key(DOWNLOAD_BOOK))
            else -> emptyList()
        }
        listed[parent] = list
        if (page == null && list.size > MAX_SONGS) {
            return if (parent.startsWith(DOWNLOAD_SHOW) || parent.startsWith(DOWNLOAD_BOOK)) pageFolders(DOWNLOAD_PAGE, parent, list, CarIcons.Download)
            else longList(parent, list, 0)
        }
        val rows = pageRows(list, page ?: 0)
        return when {
            parent.startsWith(DOWNLOAD_SHOW) -> episodes(parent, downloadedEpisodes(rows), null, rememberList = false)
            parent.startsWith(DOWNLOAD_BOOK) -> chapterRows(parent, rows)
            else -> listOfNotNull(shuffleRow(parent, list).takeIf { page == null }) + listRows(parent, rows)
        }
    }

    private fun pageFolders(prefix: String, parent: String, list: List<Song>, icon: Int): List<MediaItem> =
        list.chunked(MAX_SONGS).mapIndexed { index, rows ->
            val first = index * MAX_SONGS + 1
            folder(prefix + Uri.encode(parent) + ":" + index,
                Tr.f("Items {0}–{1}", first, first + rows.lastIndex),
                artworkId = downloadCover(rows), fallbackIcon = icon)
        }

    private fun pageRows(list: List<Song>, page: Int): List<Song> {
        val start = page.toLong() * MAX_SONGS
        if (start >= list.size) return emptyList()
        return list.subList(start.toInt(), minOf(start + MAX_SONGS, list.size.toLong()).toInt())
    }

    private fun pageId(id: String, prefix: String): Pair<String, Int>? {
        val payload = id.removePrefix(prefix)
        val parent = Uri.decode(payload.substringBeforeLast(':', ""))
        val page = payload.substringAfterLast(':').toIntOrNull()?.takeIf { it >= 0 } ?: return null
        return parent to page
    }

    private fun downloadPage(id: String): List<MediaItem> {
        val (parent, page) = pageId(id, DOWNLOAD_PAGE) ?: return emptyList()
        return if (isDownloadNode(parent)) downloadRows(parent, page) else emptyList()
    }

    private fun downloadedBooks(): List<MediaItem> = downloadedFiles().filter { Audiobooks.isChapter(it.videoId) }
        .groupBy { Audiobooks.bookOf(it.videoId) }.map { (id, songs) ->
            val first = songs.first()
            folder(DOWNLOAD_BOOK + Uri.encode(id), first.albumName ?: Audiobooks.progress.value[id]?.title ?: id,
                first.artist, artworkId = downloadCover(songs), type = MediaMetadata.MEDIA_TYPE_AUDIO_BOOK, fallbackIcon = CarIcons.MenuBook)
        }

    private fun downloadedChapters(bookId: String): List<Song> {
        val files = downloadedFiles()
            .filter { Audiobooks.isChapter(it.videoId) && Audiobooks.bookOf(it.videoId) == bookId }
            .associateBy(Song::videoId)
        return Audiobooks.orderChapters(bookId, files.keys.toList()).map(files::getValue)
    }

    private suspend fun books(): List<MediaItem> {
        val started = Audiobooks.inProgress().map { Audiobooks.Book(it.bookId, it.title, it.author) }
        val local = downloadedFiles().filter { Audiobooks.isChapter(it.videoId) }.groupBy { Audiobooks.bookOf(it.videoId) }
        val kept = local.map { (id, chapters) ->
            val chapter = chapters.first()
            Audiobooks.Book(id, chapter.albumName ?: id, chapter.artist)
        }
        if (!online() && kept.isEmpty()) throw java.io.IOException("Books unavailable offline")
        val discover = if (online()) popular.rows(started.isNotEmpty() || kept.isNotEmpty()) else emptyList()
        val yourBooks = (started + kept).mapTo(hashSetOf()) { it.id }
        return (if (online()) started + kept + discover else kept).distinctBy { it.id }.take(MAX_SONGS).map { book ->
            folder(BOOK_PAGE + Uri.encode(book.id), book.title, book.author, book.coverUrl,
                type = MediaMetadata.MEDIA_TYPE_AUDIO_BOOK, artworkId = downloadCover(local[book.id].orEmpty()), fallbackIcon = CarIcons.MenuBook,
                group = if (book.id in yourBooks) "Your books" else "Books to try")
        }
    }

    private suspend fun bookChapterPage(id: String): List<MediaItem> {
        val (parent, page) = pageId(id, BOOK_CHAPTER_PAGE) ?: return emptyList()
        return if (parent.startsWith(BOOK_PAGE)) bookItems(parent, page) else emptyList()
    }

    private suspend fun bookItems(parent: String, page: Int? = null, requestedId: String? = null): List<MediaItem> {
        val list = bookChapters(Uri.decode(parent.removePrefix(BOOK_PAGE)), requestedId)
        listed[parent] = list
        if (page == null && list.size > MAX_SONGS) return pageFolders(BOOK_CHAPTER_PAGE, parent, list, CarIcons.MenuBook)
        return chapterRows(parent, pageRows(list, page ?: 0))
    }

    /**
     * Every chapter of [id], to queue: only some of them may be on the phone, and playing those alone
     * skipped the rest. When the book can't be read, its known order stands in, then what's here.
     */
    private suspend fun wholeBook(id: String): List<Song> {
        val local = downloadedChapters(id)
        if (!online()) return local
        val order = Audiobooks.savedOrder(id)
        val byId = local.associateBy { it.videoId }
        if (order.isNotEmpty() && order.all { it in byId }) return order.map(byId::getValue)
        // The tap waits this long at most, also behind a load already under way.
        val page = kotlinx.coroutines.withTimeoutOrNull(BOOK_TIMEOUT_MS) { loadOr(emptyList()) { bookPage(id, hasLocal = false, quick = true) } }
        if (!page.isNullOrEmpty()) return page
        // The next tap tries again.
        fallbackPages.add(BOOK_PAGE + Uri.encode(id))
        val book = Audiobooks.progress.value[id]?.let(::bookSong) ?: local.firstOrNull() ?: return local
        return order.mapIndexed { i, chapter -> byId[chapter] ?: book.copy(videoId = chapter, title = "Chapter ${i + 1}", durationText = null) }.ifEmpty { local }
    }

    private suspend fun bookChapters(id: String, requestedId: String?): List<Song> {
        val local = downloadedChapters(id).ifEmpty {
            listOfNotNull(Audiobooks.progress.value[id]?.let(::bookSong)?.takeIf { playable(it.videoId) })
        }
        if (requestedId != null && online()) {
            listOf(wholeBook(id), local).firstOrNull { all -> all.any { it.videoId == requestedId } }?.let { return it }
        }
        return bookPage(id, canList(local, requestedId) { it.videoId }).ifEmpty { local }
    }

    private suspend fun bookPage(id: String, hasLocal: Boolean, quick: Boolean = false): List<Song> =
        pageRows(BOOK_PAGE + Uri.encode(id), collectionPages, hasLocal) {
            val fallback = it || quick || Audiobooks.savedOrder(id).isNotEmpty() || Audiobooks.progress.value.containsKey(id)
            val page = loadBook(id, if (fallback) BOOK_TIMEOUT_MS else 0L)
            if (Audiobooks.savedOrder(id).isEmpty()) Audiobooks.rememberChapters(id, page.chapters)
            page.chapters.map { it.toSong(page.book) }
        }

    private fun chapterRows(parent: String, rows: List<Song>): List<MediaItem> = rows.map {
        song(parent, it, type = MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER, fallbackIcon = CarIcons.MenuBook) {
            putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
        }
    }

    private fun bookSong(book: Audiobooks.Progress): Song =
        Song(book.chapterId, book.title, book.author, Audiobooks.Book(book.bookId, book.title, book.author).coverUrl, albumName = book.title)

    private fun bookResumeRows(group: String = "Continue books"): List<MediaItem> = Audiobooks.inProgress().filter { it.positionMs > 0 && !it.finished && playable(Audiobooks.nextChapter(it) ?: it.chapterId) }.take(PER_SHELF).map {
        song(BOOK_CONTINUE, bookSong(it), Tr.t(group), type = MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER, fallbackIcon = CarIcons.MenuBook)
    }

    private suspend fun <T> loadOr(fallback: T, load: suspend () -> T): T =
        try { load() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { fallback }

    private fun isDownloadNode(parent: String): Boolean =
        parent == DOWNLOADS_ALL || parent == DOWNLOAD_TRACKS || parent.startsWith(DOWNLOADED_LIST) ||
            parent.startsWith(DOWNLOAD_ARTIST) || parent.startsWith(DOWNLOAD_ALBUM) ||
            parent.startsWith(DOWNLOAD_SHOW) || parent.startsWith(DOWNLOAD_BOOK)

    /**
     * Podcasts, as in the app: episodes to carry on with, the newest from the shows you follow,
     * then those shows as tiles. Following none yet, shows to try from YouTube Music.
     */
    internal suspend fun podcastItems(): List<MediaItem> {
        val following = podcasts.following()
        val carryOn = carryOn()
        val hasLocal = background != null && (following.isNotEmpty() || carryOn.isNotEmpty())
        val toTry = if (following.isEmpty()) suggestions.rows(hasLocal) else emptyList()
        return episodes(PODCAST_CONTINUE, carryOn, CONTINUE_TITLE) +
            episodes(PODCAST_NEW, newest(carryOn, hasLocal || (background != null && toTry.isNotEmpty())), NEW_TITLE) +
            (following.ifEmpty { toTry.take(MAX_SONGS) }).map { show ->
                folder("$PODCAST_SHOW${show.browseId}", show.title, show.author, show.thumbnailUrl, MediaMetadata.MEDIA_TYPE_PODCAST,
                    group = if (following.isEmpty()) "Shows to try" else "Your shows")
            }
    }

    /** Episodes started and not finished, most recent first. */
    private fun carryOn() = podcasts.inProgress().filter { playable(it.videoId) }.take(PER_SHELF)

    /** The newest episode of each show followed, less those already under Continue listening. */
    private suspend fun newest(carryOn: List<PodcastEpisode>, hasLocal: Boolean = false) =
        latestEpisodes.rows(hasLocal).filter { e -> playable(e.videoId) && carryOn.none { it.videoId == e.videoId } }

    // Share the live response across all browsers that reload after a notification,
    // without treating an old validated-network page as playable while offline.
    private val probingShows = ConcurrentHashMap.newKeySet<String>()
    private val liveShows = ConcurrentHashMap<String, CachedRows<PodcastEpisode>>()

    private fun probeShow(parent: String, id: String, local: List<PodcastEpisode>) {
        val scope = background ?: return
        if (!probingShows.add(parent)) return
        val owner = LibraryCache.owner()
        scope.launch(Dispatchers.IO) {
            val fresh = loadOr(emptyList()) { podcasts.episodesOf(id) }
            if (fresh.isEmpty() || fresh == local) return@launch
            withContext(Dispatchers.Main) {
                if (online() || owner != LibraryCache.owner()) return@withContext
                if (liveShows.size >= MAX_SHELVES) liveShows.clear()
                liveShows[parent] = CachedRows(owner, elapsedMs(), fresh)
                onRowsChanged(parent, minOf(fresh.size, MAX_SONGS))
            }
        }.invokeOnCompletion { probingShows.remove(parent) }
    }

    /** A show: its episodes, newest first. */
    internal suspend fun showItems(parentId: String, requestedId: String? = null): List<MediaItem> {
        val id = parentId.removePrefix(PODCAST_SHOW)
        val local = downloadedEpisodes(downloadedFiles().filter { isPodcast(it) && showKey(it) == id })
        val live = liveShows[parentId]
        val rows = if (!online() && podcasts.following().any { it.browseId == id }) {
            // A hotspot can lack validation. Only trust a live response on this connection.
            when {
                live != null && live.owner == LibraryCache.owner() && elapsedMs() - live.time < 15_000L -> live.rows
                local.isEmpty() -> podcasts.episodesOf(id)
                else -> local.also { probeShow(parentId, id, local) }
            }
        } else pageRows(parentId, showPages, canList(local, requestedId) { it.videoId }) {
            podcasts.episodesOf(id)
        }.ifEmpty { local }
        return episodes(parentId, rows.take(MAX_SONGS), null)
    }

    /** Episodes as playable items, each with how far it has been heard, which the car draws as a bar. */
    private fun episodes(parent: String, list: List<PodcastEpisode>, group: String?, rememberList: Boolean = true): List<MediaItem> {
        list.forEach { episodes[it.videoId] = it }
        if (rememberList) listed[parent] = list.map { it.toSong() }
        val progress = Podcasts.progress.value
        return list.map { e ->
            val heard = progress[e.videoId]
            val status = when {
                heard == null -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED
                heard.finished -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED
                heard.positionMs > 0 -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED
                else -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED
            }
            song(parent, e.toSong(), group?.let(com.opentune.i18n.Tr::t),
                type = MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE, fallbackIcon = CarIcons.Podcasts) {
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
                putInt(MediaConstants.EXTRAS_KEY_COMPLETION_STATUS, status)
                if (status == MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED) {
                    putDouble(MediaConstants.EXTRAS_KEY_COMPLETION_PERCENTAGE, heard!!.fraction.toDouble())
                }
            }
        }
    }

    /** A root tab: its icon, and how its page lays out folders and songs. */
    private fun tab(id: String, title: String, icon: Int, grid: Boolean, playableGrid: Boolean = grid): MediaItem {
        fun style(g: Boolean) = if (g) MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM else MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
        val built = folder(id, title, browsableStyle = style(grid))
        return built.buildUpon().setMediaMetadata(
            built.mediaMetadata.buildUpon()
                .setArtworkUri(drawableUri(icon))
                .setExtras(Bundle(built.mediaMetadata.extras ?: Bundle()).apply {
                    putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, style(playableGrid))
                })
                .build(),
        ).build().also { known[id] = it }
    }

    /** Your own server: its newest albums, then its playlists. */
    private suspend fun serverItems(): List<MediaItem> {
        val albums = runCatching { Subsonic.albums("newest", PER_SHELF * 4) }.getOrDefault(emptyList()).map { a ->
            folder("$SERVER_ALBUM${a.id}", a.name, a.artist, a.cover, MediaMetadata.MEDIA_TYPE_ALBUM, group = "Recently added")
        }
        val playlists = runCatching { Subsonic.playlists() }.getOrDefault(emptyList()).map { p ->
            folder("$SERVER_PLAYLIST${p.id}", p.name, com.opentune.i18n.Tr.f("{0} songs", p.songCount), p.cover, MediaMetadata.MEDIA_TYPE_PLAYLIST, group = "Playlists")
        }
        return albums + playlists
    }

    private suspend fun artistItems(parentId: String, requestedId: String? = null): List<MediaItem> {
        val id = parentId.removePrefix(ARTIST)
        val name = NewReleases.followed.value.firstOrNull { it.browseId == id }?.name
        val local = downloadedFiles().filter { isMusic(it) && it.artist == name }
        val page = pageRows(parentId, artistPages, canList(local, requestedId) { it.videoId }) {
            listOf(MusicRepository.artist(id))
        }.firstOrNull()
        if (page == null) return songs(parentId, local)
        val top = songs(parentId, page.songs.take(MAX_SONGS), group = "Top songs")
        val more = ContentFilter.shelves(page.sections, hideExplicit()).flatMap { section ->
            section.items.take(PER_SHELF).mapNotNull { item ->
                item.browseId?.let { browseFolder(it, item.title, item.subtitle, item.thumbnailUrl, section.title) }
            }
        }
        return top + more
    }

    private fun radioStations() = (Radio.favourites.value + Radio.recent.value).distinctBy { it.uuid }

    private fun songs(parent: String, songs: List<Song>, group: String? = null): List<MediaItem> {
        val rows = if (parent == RADIO) songs else available(songs)
        listed[parent] = rows
        if (rows.size > MAX_SONGS) return longList(parent, rows, 0)
        return listOfNotNull(shuffleRow(parent, rows)) + rows.map { song(parent, it, group) }
    }

    /**
     * A list too long for one page: its songs a hundred at a time in their own order, a way to the
     * rest by letter ahead of the first, and the next hundred after the last. Each song is still the
     * list's own, so one tapped plays on through all of it.
     */
    private fun longList(parent: String, list: List<Song>, page: Int): List<MediaItem> = buildList {
        if (page == 0) shuffleRow(parent, list)?.let(::add)
        // Of little use in a library whose titles are mostly in another script.
        if (page == 0 && list.count { letterOf(it) < LETTER_RANGES.size } * 2 >= list.size) {
            add(folder("$LETTERS${Uri.encode(parent)}:0", "A to Z", fallbackIcon = CarIcons.SortByAlpha))
        }
        addAll(listRows(parent, pageRows(list, page)))
        nextPage(SONG_PAGE, parent, list.size, page, page + 1)?.let(::add)
    }

    /** Plays the whole of a playlist, Liked songs or the downloaded songs in a random order; not an album, which has its own. */
    private fun shuffleRow(parent: String, list: List<Song>): MediaItem? {
        val shuffles = parent == LIKED || parent == DOWNLOAD_TRACKS || parent.startsWith(PLAYLIST) || parent.startsWith(SERVER_PLAYLIST) ||
            listOf(COLLECTION, DOWNLOADED_LIST).any { parent.startsWith(it) && MusicRepository.typeOf(parent.removePrefix(it)) != BrowseType.ALBUM }
        // A podcast's page is a list too.
        if (!shuffles || list.size < 2 || parent.startsWith(COLLECTION + "MPSP")) return null
        val id = SHUFFLE + Uri.encode(parent)
        return MediaItem.Builder().setMediaId(id).setMediaMetadata(
            MediaMetadata.Builder().setTitle(Tr.t("Shuffle")).setSubtitle(Tr.f("{0} songs", list.size)).setArtworkUri(drawableUri(CarIcons.Shuffle))
                .setIsPlayable(true).setIsBrowsable(false).setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST).build(),
        ).build().also { known[id] = it }
    }

    private fun letters(parent: String, list: List<Song>): List<MediaItem> =
        list.groupBy(::letterOf).toSortedMap().map { (at, songs) ->
            folder("$LETTER_PAGE${Uri.encode(parent)}:$at", LETTER_RANGES.getOrNull(at)?.let { "${it.first}–${it.last}" } ?: "#",
                if (songs.size == 1) Tr.t("1 song") else Tr.f("{0} songs", songs.size), artwork = songs.firstNotNullOfOrNull { it.thumbnailUrl }, artworkId = downloadCover(songs),
                fallbackIcon = CarIcons.QueueMusic)
        }

    /** The songs under one range of letters, by title. [at] is the range, plus the number of ranges for each page on. */
    private fun letterPage(parent: String, list: List<Song>, at: Int): List<MediaItem> {
        val ranges = LETTER_RANGES.size + 1
        val songs = list.filter { letterOf(it) == at % ranges }.sortedBy { plainTitle(it) }
        return listRows(parent, pageRows(songs, at / ranges)) + listOfNotNull(nextPage(LETTER_PAGE, parent, songs.size, at / ranges, at + ranges))
    }

    private fun listRows(parent: String, rows: List<Song>) =
        rows.map { song(parent, it, fallbackIcon = CarIcons.Download.takeIf { isDownloadNode(parent) }) }

    private fun nextPage(prefix: String, parent: String, size: Int, page: Int, next: Int): MediaItem? {
        val first = (page + 1L) * MAX_SONGS + 1
        return if (first > size) null else folder("$prefix${Uri.encode(parent)}:$next", "Next", "$first–${minOf(first + MAX_SONGS - 1, size.toLong())}",
            fallbackIcon = CarIcons.ArrowForward)
    }

    /** The whole of the list [parent], as far as it plays now: a page of it or Shuffle can come after a restart, or a change of connection. */
    private suspend fun wholeList(parent: String, browser: MediaSession.ControllerInfo?): List<Song> {
        if (listOf(SONG_PAGE, LETTERS, LETTER_PAGE).any(parent::startsWith)) return emptyList()
        // On the phone, it's quickly read again as it is now.
        if (isDownloadNode(parent) || parent == LIKED || parent.startsWith(PLAYLIST) || listed[parent] == null ||
            (online() && parent in fallbackPages)) children(parent, browser)
        // Still only the downloaded part of it, shown while the rest is on its way: asking for a song it doesn't have waits for all of it.
        if (online() && parent in fallbackPages) loadOr(emptyList()) { children(parent, browser, requestedId = "") }
        return available(listed[parent].orEmpty())
    }

    /** Without accents, quotes or brackets ahead of it. */
    private fun plainTitle(song: Song) = java.text.Normalizer.normalize(song.title, java.text.Normalizer.Form.NFD)
        .replace(ACCENTS, "").dropWhile { !it.isLetterOrDigit() }.uppercase(java.util.Locale.ROOT)
        // Letters of their own rather than accented ones, filed where most would look.
        .map { c -> UNACCENTED.getOrElse(c) { c } }.joinToString("")

    /** Which of [LETTER_RANGES] the title starts in; their count for anything else. */
    private fun letterOf(song: Song): Int {
        val first = plainTitle(song).firstOrNull() ?: return LETTER_RANGES.size
        return LETTER_RANGES.indexOfFirst { first in it }.takeIf { it >= 0 } ?: LETTER_RANGES.size
    }

    private fun song(
        parent: String,
        song: Song,
        group: String? = null,
        type: Int = MediaMetadata.MEDIA_TYPE_MUSIC,
        fallbackIcon: Int? = null,
        extras: Bundle.() -> Unit = {},
    ): MediaItem {
        val id = "$parent$SEP${song.videoId}"
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(song.title)
                    .setArtist(song.artist)
                    .setAlbumTitle(song.albumName)
                    .setArtworkUri(CarArtwork.uriFor(context, song.videoId, song.thumbnailUrl) ?: fallbackIcon?.let(::drawableUri))
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .setMediaType(type)
                    .setExtras(groupExtras(group).apply {
                        if (isDownloadNode(parent)) putLong(MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS, MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED)
                        extras()
                    })
                    .build(),
            )
            .build()
            .also { known[id] = it }
    }

    /** An album, playlist or artist: a page of its own. */
    private fun browseFolder(browseId: String, title: String, subtitle: String, art: String?, group: String?, fallbackIcon: Int? = null): MediaItem =
        when (MusicRepository.typeOf(browseId)) {
            BrowseType.ARTIST -> folder("$ARTIST$browseId", title, subtitle, art, MediaMetadata.MEDIA_TYPE_ARTIST, group, fallbackIcon = fallbackIcon)
            BrowseType.ALBUM -> folder("$COLLECTION$browseId", title, subtitle, art, MediaMetadata.MEDIA_TYPE_ALBUM, group, fallbackIcon = fallbackIcon)
            else -> folder("$COLLECTION$browseId", title, subtitle, art, MediaMetadata.MEDIA_TYPE_PLAYLIST, group, fallbackIcon = fallbackIcon)
        }

    private fun folder(
        id: String,
        title: String,
        subtitle: String? = null,
        artwork: String? = null,
        type: Int = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
        group: String? = null,
        browsableStyle: Int? = null,
        fallbackIcon: Int? = null,
        artworkId: String? = null,
        itemStyle: Int? = null,
    ): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                // The car draws these itself, so they're put in the app's language here.
                .setTitle(com.opentune.i18n.Tr.t(title))
                .setSubtitle(subtitle?.takeIf { it.isNotBlank() }?.let(com.opentune.i18n.Tr::t))
                .setArtworkUri(CarArtwork.uriFor(context, artworkId, artwork) ?: fallbackIcon?.let(::drawableUri))
                .setIsPlayable(false)
                .setIsBrowsable(true)
                .setMediaType(type)
                .setExtras(
                    groupExtras(group?.let(com.opentune.i18n.Tr::t)).apply {
                        browsableStyle?.let { putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, it) }
                        itemStyle?.let { putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM, it) }
                    },
                )
                .build(),
        )
        .build()
        .also { known[id] = it }

    /** One of the app's icons, as a URI Android Auto can draw. */
    private fun drawableUri(icon: Int): Uri =
        Uri.Builder().scheme(android.content.ContentResolver.SCHEME_ANDROID_RESOURCE)
            .authority(context.packageName).appendPath("drawable")
            .appendPath(context.resources.getResourceEntryName(icon)).build()

    private fun groupExtras(group: String?) = Bundle().apply {
        group?.takeIf { it.isNotBlank() }?.let { putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, it) }
    }

    /** Lets the browser that asked read the artwork this app serves it. */
    private fun grantArtwork(items: List<MediaItem>, browser: MediaSession.ControllerInfo?) {
        val pkg = browser?.packageName?.takeIf { it.isNotBlank() && it != context.packageName } ?: return
        items.mapNotNull { it.mediaMetadata.artworkUri }.filter { it.scheme == "content" }.forEach { uri ->
            runCatching { context.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    private fun ShelfItem.toSongOrNull(): Song? = videoId?.takeIf { browseId == null }?.let {
        Song(videoId = it, title = title, artist = com.opentune.data.innertube.InnertubeParser.artistFromSubtitle(subtitle), thumbnailUrl = thumbnailUrl, isExplicit = explicit)
    }

    private fun songOf(result: SearchResult): Song? = when (result) {
        is SearchResult.TopTrack -> result.song
        is SearchResult.Track -> result.song
        is SearchResult.Browse -> null
    }

    private fun split(mediaId: String): Pair<String, String>? {
        // A raw chapter ID can contain the separator in its filename.
        if (Audiobooks.isChapter(mediaId)) return null
        val at = mediaId.indexOf(SEP)
        return if (at <= 0) null else mediaId.substring(0, at) to mediaId.substring(at + 1)
    }

    companion object {
        private const val TAG = "CarLibrary"
        const val ROOT = "root"
        /** The pages that show less without a connection. */
        private val WITH_CONNECTION get() = setOf(HOME, RECENT, BROWSE, LIBRARY, PLAYLISTS, PODCASTS, BOOKS, RELEASES, MOODS)
        private const val DIRECTORY = "browse" // The original one-tab directory ID.
        internal const val BROWSE = "discover"
        private const val BROWSE_PAGE = "browse-page:"
        internal const val RELEASES = "releases"
        internal const val MOODS = "moods"
        private const val MOOD = "mood:"
        private const val MIX = "mix:"
        private object ExplicitEpisodeStart
        private object KeepCurrentQueue

        // Media3 applies every successful browse request with setMediaItems before calling play.
        // A local tag tells the session player to leave its queue and position in place.
        internal fun keepsCurrentQueue(item: MediaItem): Boolean = item.localConfiguration?.tag === KeepCurrentQueue
        internal fun keepsCurrentQueue(items: List<MediaItem>): Boolean = items.singleOrNull()?.let(::keepsCurrentQueue) == true

        // Only the initial setMediaItems transition owns the requested position. Later
        // visits to this episode should still use the listener's saved progress.
        internal fun hasExplicitEpisodeStart(item: MediaItem, reason: Int): Boolean =
            reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED &&
                item.localConfiguration?.tag === ExplicitEpisodeStart

        const val HOME = "home"
        const val RECENT = "recent"
        const val LIBRARY = "library"
        const val LIKED = "liked"
        const val DOWNLOADS = "downloads"
        const val DOWNLOADS_ALL = "downloads-all"
        internal const val RESUME_QUEUE = "resume-queue"
        private const val PLAYLISTS = "library-playlists"
        private const val ALBUMS = "library-albums"
        private const val ARTISTS = "library-artists"
        internal const val BOOKS = "books"
        internal const val BOOK_CONTINUE = "book-continue"
        internal const val BOOK_PAGE = "car-book:"
        private const val BOOK_CHAPTER_PAGE = "car-book-page:"
        internal const val DOWNLOAD_PLAYLISTS = "downloads-playlists"
        internal const val DOWNLOAD_ALBUMS = "downloads-albums"
        internal const val DOWNLOAD_ARTISTS = "downloads-artists"
        internal const val DOWNLOAD_PODCASTS = "downloads-podcasts"
        internal const val DOWNLOAD_BOOKS = "downloads-books"
        internal const val DOWNLOAD_TRACKS = "downloads-tracks"
        private const val DOWNLOAD_PAGE = "download-page:"
        internal const val SHUFFLE = "song-shuffle:"
        private const val SONG_PAGE = "song-page:"
        private const val LETTERS = "song-letters:"
        private const val LETTER_PAGE = "song-letter:"
        private val LETTER_RANGES = listOf('A'..'C', 'D'..'F', 'G'..'I', 'J'..'L', 'M'..'O', 'P'..'S', 'T'..'V', 'W'..'Z')
        private val UNACCENTED = "ŁØÆĐÐŒÞ".zip("LOADDOT").toMap()
        private val ACCENTS = Regex("\\p{Mn}+")
        private const val DOWNLOAD_ALBUM = "download-album:"
        private const val DOWNLOAD_ARTIST = "download-artist:"
        private const val DOWNLOAD_SHOW = "download-show:"
        private const val DOWNLOAD_BOOK = "download-book:"
        internal const val DOWNLOADED_LIST = "downloaded-list:"
        const val SEARCH = "search"
        internal const val HOME_SHELF = "home:"
        private const val PLAYLIST = "playlist:"
        private const val COLLECTION = "collection:"
        private const val ARTIST = "artist:"
        const val SERVER = "server"
        const val RADIO = "radio"
        const val PODCASTS = "podcasts"
        /** Every podcast node starts so, and a tapped episode plays alone. */
        private const val PODCAST_PREFIX = "podcast"
        internal const val PODCAST_CONTINUE = "podcast-continue"
        internal const val PODCAST_NEW = "podcast-new"
        internal const val PODCAST_SHOW = "podcast-show:"
        private const val CONTINUE_TITLE = "Continue listening"
        private const val NEW_TITLE = "New episodes"
        private const val SERVER_ALBUM = "server-album:"
        private const val SERVER_PLAYLIST = "server-playlist:"
        private const val SEP = '|'
        private const val MAX_SONGS = 100
        private const val MAX_SHELVES = 12
        private const val PER_SHELF = 8
        private const val BOOK_TIMEOUT_MS = 3_000L
        private const val BROWSE_FRESH_MS = 10 * 60 * 1000L
        /** Android Auto shows its search box when the root says so. */
        private const val EXTRA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
    }
}

/**
 * Artwork URIs Android Auto can load. It won't fetch web addresses for the
 * items it browses, so covers go through [ArtworkProvider] as content URIs:
 * a download's own cover file when there is one, the web image otherwise.
 */
object CarArtwork {
    /**
     * Covers handed to the car this run. A podcast feed's art can be on any host,
     * so [ArtworkProvider] fetches these too, but only these, so it's still no open proxy.
     */
    private val issued: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    fun uriFor(context: Context, videoId: String?, url: String?): Uri? {
        val authority = "${context.packageName}.artwork"
        if (videoId != null && Downloads.artFor(videoId) != null) {
            return Uri.Builder().scheme("content").authority(authority).appendPath("download").appendPath(videoId).build()
        }
        val web = Subsonic.resolveCover(url, CARD_ART_PX)?.artworkAt(CARD_ART_PX) ?: return null
        if (issued.size > MAX_ISSUED) issued.clear()
        issued += web
        return Uri.Builder().scheme("content").authority(authority).appendPath("web").appendQueryParameter("u", web).build()
    }

    fun wasIssued(url: String) = url in issued

    private const val MAX_ISSUED = 5000
}
