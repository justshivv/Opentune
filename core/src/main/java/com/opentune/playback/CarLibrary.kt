package com.opentune.playback

import com.opentune.data.radio.Radio
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaSession
import com.opentune.data.DebugLog as Log
import com.opentune.data.MusicRepository
import com.opentune.data.account.AccountStore
import com.opentune.data.download.DownloadState
import com.opentune.data.download.DownloadedLists
import com.opentune.data.download.Downloads
import com.opentune.data.history.History
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.BrowseType
import com.opentune.data.model.CARD_ART_PX
import com.opentune.data.model.HomeShelf
import com.opentune.data.model.SearchFilter
import com.opentune.data.model.SearchResult
import com.opentune.data.model.ShelfItem
import com.opentune.data.model.Song
import com.opentune.data.model.artworkAt
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.subsonic.Subsonic
import com.opentune.ui.theme.AppIcons
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * What Android Auto (and any other media browser) can browse and play:
 *
 *  - Home: Recently played, then YouTube Music's shelves, each a titled row of tiles;
 *  - Library: tiles of Liked songs, then playlists, saved albums and playlists,
 *    radio stations and your own music server, in titled sections;
 *  - Podcasts: episodes to carry on with, new ones from the shows you follow, and those shows;
 *  - Downloaded: what's on this phone, which plays with no signal: all of it, then each
 *    album and playlist downloaded, as tiles;
 *  - search, typed or spoken.
 *
 * Each tab carries its own icon from the app's icon system (AppIcons).
 *
 * Albums, playlists and artists open as their own pages. A song carries the
 * list it was shown in (`<parent>|<videoId>`), so tapping it queues that list
 * from there, as tapping a song in the app does; [resolve] turns those back
 * into the plain queue items the rest of the app uses.
 */
@UnstableApi
class CarLibrary(private val context: Context) {
    /** The songs last listed under each node, for queueing a tapped song's list. */
    private val listed = ConcurrentHashMap<String, List<Song>>()

    /** Every item handed out, so a browser can look one up again by id. */
    private val known = ConcurrentHashMap<String, MediaItem>()

    /** Episodes handed out, so a tapped one is remembered as started and resumes where it was left. */
    private val episodes = ConcurrentHashMap<String, com.opentune.data.podcasts.PodcastEpisode>()

    private var homeCache: Pair<Long, List<HomeShelf>>? = null

    /** Where the Podcasts tab's lists come from; a test puts its own here. */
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
        1 -> listOf(tab(BROWSE, "Browse", AppIcons.LibraryMusic, grid = true))
        2, 3 -> destinations().take(limit)
        else -> destinations()
    }

    private fun destinations() = listOf(
        tab(HOME, "Home", AppIcons.Home, grid = true),
        tab(LIBRARY, "Library", AppIcons.LibraryMusic, grid = true),
        tab(PODCASTS, "Podcasts", AppIcons.Podcasts, grid = true, playableGrid = false),
        tab(DOWNLOADS, "Downloaded", AppIcons.Download, grid = true, playableGrid = false),
    )

    fun root(): MediaItem = folder(ROOT, "NepTune", browsableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)

    /** Extras for the root: search is supported, folders show as a grid and songs as a list. */
    fun rootExtras(): Bundle = Bundle().apply {
        putBoolean(EXTRA_SEARCH_SUPPORTED, true)
        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
    }

    fun item(mediaId: String): MediaItem? = known[mediaId] ?: if (mediaId == ROOT) root() else null

    suspend fun children(parentId: String, browser: MediaSession.ControllerInfo?): List<MediaItem> {
        val limit = browser?.let { rootLimits[it.packageName] } ?: 0
        val items = when {
            parentId == ROOT -> rootTabs(limit)
            parentId == BROWSE -> destinations()
            parentId == DOWNLOADS -> downloadedItems()
            parentId == DOWNLOADS_ALL -> songs(DOWNLOADS_ALL, Downloads.doneNow().sortedByDescending { it.addedAt }.map { it.song.toSong() })
            parentId.startsWith(DOWNLOADED_LIST) -> songs(parentId, downloadedSongs(DownloadedLists.get(parentId.removePrefix(DOWNLOADED_LIST))))
            parentId == PODCASTS -> podcastItems()
            // Each episode row on its own, so a tapped episode still resolves after the app restarts.
            parentId == PODCAST_CONTINUE -> episodes(PODCAST_CONTINUE, carryOn(), CONTINUE_TITLE)
            parentId == PODCAST_NEW -> episodes(PODCAST_NEW, newest(carryOn()), NEW_TITLE)
            parentId.startsWith(PODCAST_SHOW) -> showItems(parentId)
            parentId == HOME -> homeItems()
            parentId == RECENT -> songs(RECENT, History.recents(History.records.value, MAX_SONGS))
            parentId == LIBRARY -> {
                val hidden = if (limit in 2..3) destinations().drop(limit) else emptyList()
                hidden + libraryItems()
            }
            parentId == LIKED -> songs(LIKED, LibraryStore.liked.value.map { it.toSong() })
            // Favourite stations, then others played lately; next and previous change station.
            parentId == RADIO -> songs(RADIO, radioStations().map { it.toSong() })
            parentId.startsWith(PLAYLIST) -> {
                val playlist = LibraryStore.playlists.value.firstOrNull { it.id == parentId.removePrefix(PLAYLIST) }
                songs(parentId, playlist?.songs.orEmpty().map { it.toSong() })
            }
            parentId.startsWith(COLLECTION) ->
                songs(parentId, MusicRepository.collection(parentId.removePrefix(COLLECTION)).songs)
            parentId.startsWith(ARTIST) -> artistItems(parentId)
            parentId == SERVER -> serverItems()
            parentId.startsWith(SERVER_ALBUM) -> songs(parentId, Subsonic.album(parentId.removePrefix(SERVER_ALBUM)).second)
            parentId.startsWith(SERVER_PLAYLIST) -> songs(parentId, Subsonic.playlist(parentId.removePrefix(SERVER_PLAYLIST)).second)
            else -> emptyList()
        }
        grantArtwork(items, browser)
        return items
    }

    suspend fun search(query: String, browser: MediaSession.ControllerInfo): List<MediaItem> {
        val results = MusicRepository.search(query, SearchFilter.ALL)
        val tracks = results.mapNotNull(::songOf)
        listed[SEARCH] = tracks
        val items = results.mapNotNull { result ->
            when (result) {
                is SearchResult.TopTrack -> song(SEARCH, result.song)
                is SearchResult.Track -> song(SEARCH, result.song)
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
    suspend fun resolve(items: List<MediaItem>, startIndex: Int, startPositionMs: Long): MediaSession.MediaItemsWithStartPosition {
        val single = items.singleOrNull()
        if (single != null) {
            val query = single.requestMetadata.searchQuery
            if (single.mediaId.isEmpty() && query != null) return voice(query)
            val (listedIn, videoId) = split(single.mediaId) ?: (null to single.mediaId)
            // `downloads` was the list of every download before it became the Downloaded tab;
            // an id saved from then (what a car last played) still plays on through them all.
            val parent = if (listedIn == DOWNLOADS) DOWNLOADS_ALL else listedIn
            // A started episode may have left New or its show. Its saved metadata also works offline.
            if (parent?.startsWith(PODCAST_PREFIX) == true) {
                Podcasts.progress.value[videoId]?.episode?.let { episode ->
                    val item = episode.toSong().toMediaItem()
                    val explicit = startPositionMs > 0
                    val queued = if (explicit) item.buildUpon().setTag(ExplicitEpisodeStart).build() else item
                    val position = if (explicit) startPositionMs else Podcasts.resumeAt(videoId) ?: startPositionMs
                    return MediaSession.MediaItemsWithStartPosition(listOf(queued), 0, position)
                }
            }
            // After a restart the list is listed again first, which also brings back its episodes.
            val songs = parent?.let {
                listed[it] ?: run {
                    runCatching { children(it, null) }
                    listed[it]
                }
            }
            // An episode keeps its place from now on, and picks up where it was left.
            episodes[videoId]?.let(Podcasts::starting)
            if (parent != null) {
                val at = songs?.indexOfFirst { it.videoId == videoId } ?: -1
                if (songs != null && at >= 0) {
                    val (queue, start) = queueFor(parent, songs, at)
                    return MediaSession.MediaItemsWithStartPosition(queue.map { it.toMediaItem() }, start, startPositionMs)
                }
            }
        }
        return MediaSession.MediaItemsWithStartPosition(items.map(::toQueueItem), startIndex, startPositionMs)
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
        if (parent.startsWith(HOME_SHELF) || parent == RECENT || parent == SEARCH || parent.startsWith(PODCAST_PREFIX)) listOf(songs[at]) to 0
        else songs to at

    /** A queue item for anything a controller sends: the app's own, or a browsed song. */
    fun toQueueItem(item: MediaItem): MediaItem {
        val videoId = split(item.mediaId)?.second ?: item.mediaId
        if (videoId == item.mediaId) return item.buildUpon().setUri(trackUri(videoId)).build()
        val known = listed.values.firstNotNullOfOrNull { list -> list.firstOrNull { it.videoId == videoId } }
        val song = known ?: Song(
            videoId = videoId,
            title = item.mediaMetadata.title?.toString().orEmpty(),
            artist = item.mediaMetadata.artist?.toString().orEmpty(),
            thumbnailUrl = null,
        )
        return song.toMediaItem()
    }

    private suspend fun voice(query: String): MediaSession.MediaItemsWithStartPosition {
        val songs = if (query.isBlank()) {
            // "Play music": what was played lately, or the liked songs.
            History.recents(History.records.value, MAX_SONGS).ifEmpty { LibraryStore.liked.value.map { it.toSong() } }.shuffled()
        } else {
            // The mixed search leads with YouTube's best match; songs only if it has none.
            MusicRepository.search(query, SearchFilter.ALL).firstNotNullOfOrNull(::songOf)?.let(::listOf)
                ?: MusicRepository.search(query, SearchFilter.SONGS).mapNotNull(::songOf).take(1)
        }
        Log.d(TAG, "voice request \"$query\": ${songs.size} song(s)")
        return MediaSession.MediaItemsWithStartPosition(songs.map { it.toMediaItem() }, 0, 0L)
    }

    private suspend fun homeItems(): List<MediaItem> {
        val now = System.currentTimeMillis()
        val shelves = homeCache?.takeIf { now - it.first < HOME_FRESH_MS }?.second
            ?: com.opentune.data.ContentFilter.shelves(MusicRepository.home() + MusicRepository.homeMore.value).also { homeCache = now to it }
        // Recently played leads, as tiles; a tapped one plays alone and its radio follows, as from Recent.
        val recent = History.recents(History.records.value, MAX_SONGS)
        listed[RECENT] = recent
        val recentTiles = recent.take(PER_SHELF).map { song(RECENT, it, group = com.opentune.i18n.Tr.t("Recently played")) }
        // Hidden songs are taken off on every read, so hiding one shows at once rather than when the cache runs out.
        return recentTiles + LibraryStore.hidden.value.shelves(shelves).take(MAX_SHELVES).flatMapIndexed { index, shelf ->
            val parent = "$HOME_SHELF$index"
            val shelfSongs = shelf.items.mapNotNull { it.toSongOrNull() }
            listed[parent] = shelfSongs
            shelf.items.take(PER_SHELF).mapNotNull { item ->
                val browseId = item.browseId
                val built = if (browseId != null) {
                    browseFolder(browseId, item.title, item.subtitle, item.thumbnailUrl, shelf.title)
                } else {
                    item.toSongOrNull()?.let { song(parent, it, group = shelf.title) }
                }
                built
            }
        }
    }

    /**
     * Your library as tiles in titled sections: Liked songs first, then playlists (made in the
     * app, then the account's), albums and playlists saved with the heart, radio stations and
     * your own music server. Downloads has a tab of its own. A tile with no cover (an empty
     * playlist, the server) gets the Library icon: a grid tile with none shows Android Auto's
     * broken-image triangle.
     */
    internal suspend fun libraryItems(): List<MediaItem> = buildList {
        val icon = AppIcons.LibraryMusic
        val liked = LibraryStore.liked.value
        add(folder(LIKED, "Liked songs", subtitle = com.opentune.i18n.Tr.f("{0} songs", liked.size), artwork = liked.firstOrNull()?.thumbnailUrl, type = MediaMetadata.MEDIA_TYPE_PLAYLIST, fallbackIcon = icon))
        LibraryStore.playlists.value.forEach { p ->
            add(folder("$PLAYLIST${p.id}", p.name, subtitle = com.opentune.i18n.Tr.f("{0} songs", p.songs.size), artwork = p.songs.firstOrNull()?.thumbnailUrl, type = MediaMetadata.MEDIA_TYPE_PLAYLIST, group = "Playlists", fallbackIcon = icon))
        }
        if (AccountStore.signedIn.value) {
            // One linked to a playlist above is already listed, as that one.
            val account = runCatching { MusicRepository.libraryPlaylists() }.getOrDefault(emptyList())
            com.opentune.data.library.PlaylistLinks.unlinked(account, LibraryStore.playlists.value).forEach { p ->
                p.browseId?.let { add(browseFolder(it, p.title, p.subtitle, p.thumbnailUrl, "Playlists", fallbackIcon = icon)) }
            }
        }
        LibraryStore.savedLists.value.forEach { s ->
            add(browseFolder(s.browseId, s.title, s.subtitle, s.thumbnailUrl, "Saved albums and playlists", fallbackIcon = icon))
        }
        if (radioStations().isNotEmpty()) {
            add(folder(RADIO, "Radio", subtitle = "Your stations", artwork = radioStations().firstOrNull()?.favicon, group = "Radio", fallbackIcon = icon))
        }
        Subsonic.server.value?.let { server ->
            add(folder(SERVER, "Your music server", subtitle = server.url.substringAfter("://"), group = "Your music server", browsableStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM, fallbackIcon = icon))
        }
    }

    /**
     * Downloaded, as playlist tiles: every downloaded song first, then the albums and playlists
     * downloaded, the same ones the app's Downloads page shows (see [DownloadedLists.shows]).
     * Each opens to its songs that are on the phone, in the list's own order.
     */
    internal fun downloadedItems(): List<MediaItem> {
        val icon = AppIcons.Download
        val done = Downloads.doneNow().sortedByDescending { it.addedAt }
        val all = folder(
            DOWNLOADS_ALL, "All downloads", subtitle = com.opentune.i18n.Tr.f("{0} songs", done.size),
            artwork = done.firstOrNull()?.song?.thumbnailUrl, type = MediaMetadata.MEDIA_TYPE_PLAYLIST, fallbackIcon = icon,
        )
        val entries = Downloads.entries.value
        val lists = DownloadedLists.lists.value.mapNotNull { l ->
            val have = downloadedSongs(l).size
            val kept = l.songIds.count { it in entries }
            if (!DownloadedLists.shows(l, if (l.whole) kept else have) || have == 0) return@mapNotNull null
            folder(
                "$DOWNLOADED_LIST${l.id}", l.title, subtitle = com.opentune.i18n.Tr.f("{0} songs", have),
                artwork = l.thumbnailUrl, type = MediaMetadata.MEDIA_TYPE_PLAYLIST, group = "Playlists", fallbackIcon = icon,
            )
        }
        return listOf(all) + lists
    }

    /** A downloaded list's songs that are on the phone, in its order. */
    private fun downloadedSongs(list: DownloadedLists.Saved?): List<Song> {
        val entries = Downloads.entries.value
        return list?.songIds.orEmpty().mapNotNull { id -> entries[id]?.takeIf { it.state == DownloadState.DONE }?.song?.toSong() }
    }

    /**
     * Podcasts, as in the app: episodes to carry on with, the newest from the shows you follow,
     * then those shows as tiles. Following none yet, shows to try from YouTube Music.
     */
    internal suspend fun podcastItems(): List<MediaItem> = coroutineScope {
        val following = podcasts.following()
        val toTry = async { if (following.isEmpty()) runCatching { podcasts.toTry() }.getOrDefault(emptyList()) else emptyList() }
        val carryOn = carryOn()
        episodes(PODCAST_CONTINUE, carryOn, CONTINUE_TITLE) +
            episodes(PODCAST_NEW, newest(carryOn), NEW_TITLE) +
            (following.ifEmpty { toTry.await().take(MAX_SONGS) }).map { show ->
                folder("$PODCAST_SHOW${show.browseId}", show.title, show.author, show.thumbnailUrl, MediaMetadata.MEDIA_TYPE_PODCAST,
                    group = if (following.isEmpty()) "Shows to try" else "Your shows")
            }
    }

    /** Episodes started and not finished, most recent first. */
    private fun carryOn() = podcasts.inProgress().take(PER_SHELF)

    /** The newest episode of each show followed, less those already under Continue listening. */
    private suspend fun newest(carryOn: List<com.opentune.data.podcasts.PodcastEpisode>) =
        runCatching { podcasts.latest() }.getOrDefault(emptyList()).filter { e -> carryOn.none { it.videoId == e.videoId } }

    /** A show: its episodes, newest first. */
    internal suspend fun showItems(parentId: String): List<MediaItem> =
        episodes(parentId, podcasts.episodesOf(parentId.removePrefix(PODCAST_SHOW)).take(MAX_SONGS), null)

    /** Episodes as playable items, each with how far it has been heard, which the car draws as a bar. */
    private fun episodes(parent: String, list: List<com.opentune.data.podcasts.PodcastEpisode>, group: String?): List<MediaItem> {
        list.forEach { episodes[it.videoId] = it }
        listed[parent] = list.map { it.toSong() }
        val progress = Podcasts.progress.value
        return list.map { e ->
            val heard = progress[e.videoId]
            val status = when {
                heard == null -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED
                heard.finished -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED
                heard.positionMs > 0 -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED
                else -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED
            }
            song(parent, e.toSong(), group?.let(com.opentune.i18n.Tr::t), type = MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE) {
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

    private suspend fun artistItems(parentId: String): List<MediaItem> {
        val page = MusicRepository.artist(parentId.removePrefix(ARTIST))
        val top = songs(parentId, page.songs.take(MAX_SONGS), group = "Top songs")
        val more = page.sections.flatMap { section ->
            section.items.take(PER_SHELF).mapNotNull { item ->
                item.browseId?.let { browseFolder(it, item.title, item.subtitle, item.thumbnailUrl, section.title) }
            }
        }
        return top + more
    }

    private fun radioStations() = (Radio.favourites.value + Radio.recent.value).distinctBy { it.uuid }

    private fun songs(parent: String, songs: List<Song>, group: String? = null): List<MediaItem> {
        listed[parent] = songs
        return songs.take(MAX_SONGS).map { song(parent, it, group) }
    }

    private fun song(
        parent: String,
        song: Song,
        group: String? = null,
        type: Int = MediaMetadata.MEDIA_TYPE_MUSIC,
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
                    .setArtworkUri(CarArtwork.uriFor(context, song.videoId, song.thumbnailUrl))
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .setMediaType(type)
                    .setExtras(groupExtras(group).apply(extras))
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
    ): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                // The car draws these itself, so they're put in the app's language here.
                .setTitle(com.opentune.i18n.Tr.t(title))
                .setSubtitle(subtitle?.takeIf { it.isNotBlank() }?.let(com.opentune.i18n.Tr::t))
                .setArtworkUri(CarArtwork.uriFor(context, null, artwork) ?: fallbackIcon?.let(::drawableUri))
                .setIsPlayable(false)
                .setIsBrowsable(true)
                .setMediaType(type)
                .setExtras(
                    groupExtras(group?.let(com.opentune.i18n.Tr::t)).apply {
                        browsableStyle?.let { putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, it) }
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
        Song(videoId = it, title = title, artist = com.opentune.data.innertube.InnertubeParser.artistFromSubtitle(subtitle), thumbnailUrl = thumbnailUrl)
    }

    private fun songOf(result: SearchResult): Song? = when (result) {
        is SearchResult.TopTrack -> result.song
        is SearchResult.Track -> result.song
        is SearchResult.Browse -> null
    }

    private fun split(mediaId: String): Pair<String, String>? {
        val at = mediaId.lastIndexOf(SEP)
        return if (at <= 0) null else mediaId.substring(0, at) to mediaId.substring(at + 1)
    }

    companion object {
        private const val TAG = "CarLibrary"
        const val ROOT = "root"
        private const val BROWSE = "browse"
        private object ExplicitEpisodeStart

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
        private const val HOME_FRESH_MS = 10 * 60 * 1000L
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
