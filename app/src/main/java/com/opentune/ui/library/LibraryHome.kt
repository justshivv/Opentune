package com.opentune.ui.library

import com.opentune.ui.browse.grouped
import com.opentune.ui.theme.AppShapes
import androidx.compose.foundation.shape.CircleShape

import com.opentune.ui.pageBleed
import com.opentune.ui.pageBox
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.layout
import dev.chrisbanes.haze.hazeEffect
import androidx.compose.animation.core.animateTo
import com.opentune.ui.components.pinnedToTop
import com.opentune.ui.components.menuClickable
import androidx.compose.foundation.background
import sh.calvin.reorderable.rememberReorderableLazyListState
import sh.calvin.reorderable.ReorderableItem
import kotlin.math.roundToInt
import androidx.compose.ui.zIndex
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import com.opentune.ui.components.glass
import com.opentune.ui.components.iconRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.aspectRatio
import com.opentune.data.settings.AppSettings
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import com.opentune.ui.browse.playlistSearchResults
import com.opentune.ui.browse.coverWash
import com.opentune.ui.browse.dismissPlaylistSearch
import com.opentune.ui.theme.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import com.opentune.ui.theme.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.drawscope.clipRect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opentune.data.MusicRepository
import com.opentune.data.account.AccountStore
import com.opentune.data.download.DownloadState
import com.opentune.data.download.Downloads
import com.opentune.data.history.History
import com.opentune.data.library.LibraryStore
import com.opentune.data.library.PlaylistLinks
import com.opentune.data.library.PlaylistSync
import com.opentune.data.library.LikedSync
import com.opentune.data.library.YtmSync
import com.opentune.data.model.CARD_ART_PX
import com.opentune.data.model.PlaylistPrivacy
import com.opentune.data.model.ShelfItem
import com.opentune.data.model.Song
import com.opentune.data.model.artworkAt
import com.opentune.data.model.HEADER_ART_PX
import com.opentune.data.subsonic.Subsonic
import com.opentune.ui.ScreenCache
import com.opentune.ui.browse.SongActions
import com.opentune.ui.components.AccountCopyOptions
import com.opentune.ui.components.Artwork
import com.opentune.ui.components.coverMorphCard
import com.opentune.ui.components.FloatingDialog
import com.opentune.ui.components.GlassIconButton
import com.opentune.ui.components.MessageState
import com.opentune.ui.components.NowPlayingBars
import com.opentune.ui.components.PageHeader
import com.opentune.ui.components.PrivacySheet
import com.opentune.ui.components.PrivateShareDialog
import com.opentune.ui.components.SectionHeader
import com.opentune.ui.components.SheetButton
import com.opentune.ui.components.SheetTone
import com.opentune.ui.components.SongListItem
import com.opentune.ui.components.meaning
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

/** Where Library's tiles lead. */
class LibraryNav(
    val downloads: () -> Unit,
    val local: () -> Unit,
    val replay: () -> Unit,
    val settings: () -> Unit,
    val liked: () -> Unit,
    val playlist: (String) -> Unit,
    val browse: (String) -> Unit,
    val server: () -> Unit,
    val radio: () -> Unit,
    /** The music in the Telegram chats picked. */
    val telegram: () -> Unit = {},
    val together: () -> Unit = {},
    val importPlaylist: () -> Unit = {},
    val wrapped: () -> Unit = {},
    val history: () -> Unit = {},
    /** An album or playlist downloaded as a whole, by its id. */
    val downloaded: (String) -> Unit = {},
    /** A smart playlist, by its id. */
    val smart: (String) -> Unit = {},
    /** Making a new smart playlist. */
    val newSmart: () -> Unit = {},
    /** The podcast library: shows subscribed to, new episodes, in progress and played. */
    val podcasts: () -> Unit = {},
    /** The listener's profile: their habits and where the recommendation engine stands. */
    val profile: () -> Unit = {},
)

private data class LibraryPlaylistRow(
    val key: String, val title: String, val subtitle: String, val url: String?,
    val local: com.opentune.data.library.LocalPlaylist? = null,
    /** What it's pinned by: a local playlist's id, or its YouTube Music browse id. */
    val pin: String,
    /** Where it lives: "Spotify", "YouTube Music" or "On this phone". */
    val source: String,
    /** How often its songs were played; only known for the ones kept here. */
    val plays: Int = 0,
    val onClick: () -> Unit,
)

/** Liked Music's own colour (the purple of its cover), for the page behind it. */
internal val LIKED_SEED = Color(0xFF8C6AF0)

/** YouTube Music's Liked Music playlist, by its browse id ("VLLM") or playlist id ("LM"). */
internal fun isYouTubeLikes(browseId: String?): Boolean = browseId == "VLLM" || browseId == "LM"

/** Pinning playlists to the top of Library. */
internal object LibraryPins {
    fun pinned(key: String) = key in AppSettings.ui.value.pinnedPlaylists
    /** As many as the row on Library shows. */
    const val MAX = 5

    fun toggle(key: String) {
        val after = toggled(AppSettings.ui.value.pinnedPlaylists, key, ::inLibrary)
        if (after == null) {
            com.opentune.data.Pills.info(com.opentune.i18n.Tr.f("Up to {0} playlists can be pinned. Unpin one first", MAX))
            return
        }
        AppSettings.updateUi { ui -> ui.copy(pinnedPlaylists = after) }
    }

    /**
     * [pins] with [key] pinned or unpinned; null when it can't be pinned, [MAX] being pinned
     * already. Only pins still in the library ([present]) count toward that: a deleted playlist,
     * or a list taken out of the library, kept its pin, which no row showed and none could
     * unpin, so Library said "Unpin one first" with fewer than [MAX] pinned in sight. Those
     * are let go of when room is needed; until then they stay, so a YouTube Music playlist
     * that's out of sight while signed out is pinned again on signing back in.
     */
    internal fun toggled(pins: List<String>, key: String, present: (String) -> Boolean): List<String>? {
        if (key in pins) return pins - key
        if (pins.size < MAX) return pins + key
        val live = pins.filter(present)
        return if (live.size >= MAX) null else live + key
    }

    /** Whether a pin still names something in the library: a playlist here, a saved list, or one of the account's. */
    private fun inLibrary(key: String): Boolean =
        LibraryStore.playlist(key) != null ||
                LibraryStore.savedLists.value.any { it.browseId == key } ||
                com.opentune.data.library.LibraryCache.playlists.value.any { it.browseId == key }
}

private const val YT_PLAYLISTS = "library:ytPlaylists"

/** Wide enough that two and a bit show across a phone, as in the other music apps. */
internal val TILE_WIDTH = 168.dp
private val ARTIST_TILE_WIDTH = 104.dp

/**
 * Every playlist in Library, the pinned ones first in the order they were pinned,
 * then those made on Spotify, those on YouTube Music and those only on this phone.
 */
@Composable
private fun rememberPlaylistRows(nav: LibraryNav): List<LibraryPlaylistRow> {
    val records by History.records.collectAsState()
    val playlists by LibraryStore.playlists.collectAsState()
    val downloadedCounts by remember(playlists) { Downloads.playlistCounts(playlists) }.collectAsState(Downloads.lastPlaylistCounts)
    val hearted by LibraryStore.savedLists.collectAsState()
    val signedIn by AccountStore.signedIn.collectAsState()
    val pinned = AppSettings.ui.collectAsState().value.pinnedPlaylists
    val cachedPlaylists by com.opentune.data.library.LibraryCache.playlists.collectAsState()
    val spotifyConnected by com.opentune.ui.spotify.SpotifyConnection.connected.collectAsState()
    // One linked to a playlist here is listed once, as that one.
    val ytPlaylists = if (signedIn) remember(cachedPlaylists, playlists) { PlaylistLinks.unlinked(cachedPlaylists, playlists) } else emptyList()
    // Counted over the whole history, so off the main thread and kept as Home keeps its own
    // (see HomeDerived): coming back to Library shows the last count at once.
    val playCounts = com.opentune.ui.home.rememberHomeDerived("library:plays", records, initial = emptyMap<String, Int>()) {
        records.groupingBy { it.videoId }.eachCount()
    }
    // Kept until what they're made from changes: made afresh on every recomposition of Library
    // (a swipe between its faces, a refresh), each row a new one, so everything sorted or
    // filtered from them below was worked out again each time too.
    return remember(playlists, downloadedCounts, hearted, ytPlaylists, pinned, playCounts, spotifyConnected, nav) {
        playlistRows(nav, playlists, downloadedCounts, hearted, ytPlaylists, pinned, playCounts, spotifyConnected)
    }
}

private fun playlistRows(
    nav: LibraryNav,
    playlists: List<com.opentune.data.library.LocalPlaylist>,
    downloadedCounts: Map<String, Int>,
    hearted: List<com.opentune.data.library.SavedList>,
    ytPlaylists: List<ShelfItem>,
    pinned: List<String>,
    playCounts: Map<String, Int>,
    spotifyConnected: Boolean,
): List<LibraryPlaylistRow> {
    val rows = mutableListOf<LibraryPlaylistRow>()
    for (p in playlists.filterNot { isYouTubeLikes(it.remoteId) || isYouTubeLikes(it.id) }) {
        val source = when {
            p.spotifyId != null && spotifyConnected -> "Spotify"
            p.spotifyId == null && p.synced -> "YouTube Music"
            else -> "On this phone"
        }
        val saved = downloadedCounts[p.id] ?: 0
        rows += LibraryPlaylistRow(p.id, p.name,
            (if (p.songs.size == 1) "1 song" else com.opentune.i18n.Tr.f("{0} songs", p.songs.size)) + if (saved > 0) com.opentune.i18n.Tr.f(" · {0} downloaded", saved) else "",
            p.coverUrl, p, pin = p.id, source = source,
            plays = p.songs.sumOf { playCounts[it.videoId] ?: 0 }, onClick = { nav.playlist(p.id) })
    }
    // YouTube Music's own Liked Music is the app's Liked tile (which opens it too), so it isn't listed twice.
    for (h in hearted.filterNot { isYouTubeLikes(it.browseId) }) {
        rows += LibraryPlaylistRow("saved:${h.browseId}", h.title, h.subtitle, h.thumbnailUrl, pin = h.browseId, source = "YouTube Music", onClick = { nav.browse(h.browseId) })
    }
    for (p in ytPlaylists.filter { p -> hearted.none { it.browseId == p.browseId } && !isYouTubeLikes(p.browseId) }) {
        val browseId = p.browseId ?: continue
        rows += LibraryPlaylistRow("yt:$browseId", p.title, p.subtitle, p.thumbnailUrl, pin = browseId, source = "YouTube Music", onClick = { nav.browse(browseId) })
    }
    val order = listOf("Spotify", "YouTube Music", "On this phone")
    val pinnedRows = pinned.mapNotNull { key -> rows.firstOrNull { it.pin == key } }
    return pinnedRows + rows.filter { it !in pinnedRows }.sortedBy { order.indexOf(it.source) }
}

@Composable
fun LibraryScreen(contentPadding: PaddingValues, actions: SongActions, nav: LibraryNav) {
    val liked by LibraryStore.liked.collectAsState()
    val finished by Downloads.done.collectAsState(remember { Downloads.doneNow() })
    val signedIn by AccountStore.signedIn.collectAsState()
    val account by AccountStore.account.collectAsState()
    val libraryUi by AppSettings.ui.collectAsState()
    LaunchedEffect(signedIn, account?.email) {
        if (signedIn) runCatching { MusicRepository.libraryPlaylists() }
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    // The mark at the top shows only for a pull: started from the button further down the
    // page, it sat over the tiles while the button showed its own spinner.
    var pulled by remember { mutableStateOf(false) }
    // Playlists made on YouTube Music since, and changes to linked ones both ways.
    val refresh: () -> Unit = {
        if (!refreshing) {
            refreshing = true
            scope.launch {
                try {
                    val sync = PlaylistSync.refresh()
                    runCatching { MusicRepository.libraryPlaylists() }.onFailure {
                        if (it is kotlinx.coroutines.CancellationException) throw it
                        com.opentune.data.Pills.error(
                            if (it is com.opentune.data.LibrarySignedOut) "YouTube Music says this phone isn't signed in. Sign in again from Settings"
                            else "Couldn't refresh your YouTube Music playlists",
                            context,
                        )
                    }
                    sync.join()
                } finally {
                    refreshing = false
                    pulled = false
                }
            }
        }
    }
    var naming by remember { mutableStateOf(false) }
    var showDuplicates by remember { mutableStateOf(false) }
    // Every liked song's title is taken apart for it: off the main thread, as the play counts are.
    val duplicateGroups = com.opentune.ui.home.rememberHomeDerived("library:duplicates", liked, initial = emptyList<com.opentune.data.library.Duplicates.Group>()) { com.opentune.data.library.Duplicates.find(liked) }
    if (showDuplicates) DuplicatesSheet(duplicateGroups) { showDuplicates = false }
    if (naming) NewPlaylistDialog(signedIn, onDismiss = { naming = false }) { name, privacy -> naming = false; nav.playlist(LibraryStore.createPlaylist(name, privacy = privacy)) }
    // The page's faces: the page itself, its playlists, its artists, its smart playlists, and Spotify's own.
    var tab by remember { mutableStateOf(0) }
    // A tapped pill speaks for the switch until the pager settles: the highlight is
    // the tap's target while a tap's ride runs, and the pager's own page otherwise,
    // so a drag never moves the highlight before the page itself has changed.
    var tappedTab by remember { mutableStateOf<Int?>(null) }
    val spotifyOn by com.opentune.ui.spotify.SpotifyConnection.connected.collectAsState()
    val spotifySync by com.opentune.data.spotify.SpotifySync.status.collectAsState()
    // Opening Spotify's face lets the automatic check look when due, behind
    // the list already here; entering the face never forces a sync.
    LaunchedEffect(tab, spotifyOn) {
        if (tab == 4 && spotifyOn) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.opentune.ui.spotify.SpotifyConnection.syncIfDue()
        }
    }
    val doneCount = remember(finished) { finished.count { !com.opentune.data.download.isSpoken(it) } }
    // How many songs the phone itself holds, for the On this phone tile: read
    // while the permission is there (without it the count can't be known, and
    // the tile keeps its plain label). Follows the Local music settings, so
    // the count matches the page the tile opens.
    val librarySettings by AppSettings.library.collectAsState()
    // Every audio file, or the one folder picked instead.
    val localGranted = com.opentune.data.local.LocalMusic.canRead(context, librarySettings)
    // Seeded from the last scan's count, so a return visit paints the number
    // at once; the scan below still runs and only moves it if it changed.
    var localCount by remember { mutableStateOf(if (localGranted) com.opentune.data.local.LocalMusic.cachedCount(librarySettings) else null) }
    LaunchedEffect(librarySettings.localTree, librarySettings.localFolder, librarySettings.filterNonMusic) {
        localCount = if (localGranted) {
            runCatching { com.opentune.data.local.LocalMusic.count(context, librarySettings) }.getOrNull() ?: localCount
        } else {
            null
        }
    }
    // One scroll state per face, so each face keeps its place while the faces swipe.
    val libraryListState = androidx.compose.foundation.lazy.rememberLazyListState()
    val playlistsListState = androidx.compose.foundation.lazy.rememberLazyListState()
    val spotifyListState = androidx.compose.foundation.lazy.rememberLazyListState()
    val artistsListState = androidx.compose.foundation.lazy.rememberLazyListState()
    val smartListState = androidx.compose.foundation.lazy.rememberLazyListState()
    // The faces live in a pager: a swipe turns between them, and the pills animate to them.
    val switchState = androidx.compose.foundation.lazy.rememberLazyListState()
    val pagerState = androidx.compose.foundation.pager.rememberPagerState(initialPage = tab) { 5 }
    LaunchedEffect(pagerState) { androidx.compose.runtime.snapshotFlow { pagerState.currentPage }.collect { tab = it } }
    val still = libraryUi.reduceAnimation
    // Fingers on the page, counted before anything in it sees them: nothing below settles
    // the faces, or changes the pill, while one is down.
    var fingers by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    // The faces always come to rest on one. A shelf (a sideways list in a face) hands the
    // pager a settle when its own fling stops, and that settle walks a fixed distance: when
    // it lands while another finger is pulling the faces along, the two add up off a face,
    // and the pull's own settle is dropped because one was still running. Whatever leaves
    // them between two faces with no finger down and nothing moving them, they are settled
    // here, to the nearer face.
    LaunchedEffect(pagerState, still) {
        androidx.compose.runtime.snapshotFlow {
            fingers == 0 && !pagerState.isScrollInProgress && kotlin.math.abs(pagerState.currentPageOffsetFraction) > LOOSE_FACE
        }.collect { loose ->
            if (!loose) return@collect
            // A few frames for a settle already on its way (the pager's own fling starts a frame after the finger lifts).
            repeat(3) { androidx.compose.runtime.withFrameNanos { } }
            if (fingers != 0 || pagerState.isScrollInProgress || kotlin.math.abs(pagerState.currentPageOffsetFraction) <= LOOSE_FACE) return@collect
            try {
                if (still) pagerState.scrollToPage(pagerState.currentPage)
                else pagerState.animateScrollToPage(pagerState.currentPage, animationSpec = androidx.compose.animation.core.spring(stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow))
            } catch (e: kotlinx.coroutines.CancellationException) {
                // A finger took the faces meanwhile; its own settle follows. Only this effect ending ends the watch.
                if (!kotlinx.coroutines.currentCoroutineContext().isActive) throw e
            }
        }
    }
    // The face the pill's buttons are for. A tap on the switch decides at once; a swipe only
    // once the finger is off and the faces are heading for (or resting on) a face, so the
    // buttons change once per switch rather than each time a finger rocks across the middle.
    var pillFace by remember { mutableStateOf(tab) }
    LaunchedEffect(pagerState) {
        androidx.compose.runtime.snapshotFlow {
            when {
                fingers > 0 -> null
                tappedTab != null -> tappedTab
                pagerState.isScrollInProgress -> pagerState.targetPage
                kotlin.math.abs(pagerState.currentPageOffsetFraction) > LOOSE_FACE -> null
                else -> pagerState.currentPage
            }
        }.collect { if (it != null) pillFace = it }
    }
    // "Show all" opens no page of its own any more: it turns to the Playlists face, from the top.
    val showAllPlaylists: () -> Unit = { scope.launch { pagerState.animateScrollToPage(1, animationSpec = androidx.compose.animation.core.tween(450, easing = androidx.compose.animation.core.FastOutSlowInEasing)); playlistsListState.scrollToItem(0) } }
    val showAllArtists: () -> Unit = { scope.launch { pagerState.scrollToPage(2); artistsListState.scrollToItem(0) } }
    val rows = rememberPlaylistRows(nav)
    var spotifyOrder by remember { mutableStateOf(savedFaceOrder("library:spotify", PlaylistOrder.LIBRARY)) }
    var spotifySorting by remember { mutableStateOf(false) }
    val spotifyRows = remember(rows) { rows.filter { it.source == "Spotify" } }
    var playlistsOrder by remember { mutableStateOf(savedFaceOrder("library:playlists", PlaylistOrder.LIBRARY)) }
    var playlistsSorting by remember { mutableStateOf(false) }
    var smartOrder by remember { mutableStateOf(savedFaceOrder("library:smart", SmartOrder.NEWEST)) }
    var smartSorting by remember { mutableStateOf(false) }
    val allRows = remember(rows) { rows.filter { it.source != "Spotify" } }
    val shownPlaylists = remember(allRows, playlistsOrder, libraryUi.pinnedPlaylists) {
        val pinned = allRows.filter { it.pin in libraryUi.pinnedPlaylists }
        pinned + playlistsOrder.sort(allRows.filter { it !in pinned })
    }
    val ytmSync by YtmSync.status.collectAsState()
    val records by History.records.collectAsState()
    val followed by com.opentune.data.releases.NewReleases.followed.collectAsState()
    // Your Artists: the followed ones, newest follow first.
    val followedArtists = remember(followed) { followed.sortedByDescending { it.followedAt } }
    val smartPlaylists by LibraryStore.smartPlaylists.collectAsState()
    val shownSmart = remember(smartPlaylists, smartOrder) { smartOrder.sort(smartPlaylists) }
    // Library's Recently played shelf: the merged history — this app's
    // own listens and the ones synced in from the account together, each
    // track once, latest first.
    val hideExplicit = AppSettings.library.collectAsState().value.hideExplicit
    // Over the whole history, so off the main thread, as the play counts are.
    val recentSongs = com.opentune.ui.home.rememberHomeDerived("library:recents", records, hideExplicit, initial = emptyList()) { History.recents(com.opentune.data.ContentFilter.records(records, hideExplicit), 12) }
    LaunchedEffect(tab) { if (tab == 1) YtmSync.check(); if (tab == 2) com.opentune.data.releases.ArtistSync.sync() }
    // In the list, which sources show all their playlists rather than the first few.
    val openGroups = remember { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    // The pinned ones, then the most played; Show all has the rest. Spotify's have their own
    // page (the Spotify row above), so they show here only when pinned.
    val shownRows = remember(rows, libraryUi.pinnedPlaylists) { rows.filter { it.source != "Spotify" || it.pin in libraryUi.pinnedPlaylists } }
    val top = remember(shownRows, libraryUi.pinnedPlaylists) {
        val pinned = shownRows.filter { it.pin in libraryUi.pinnedPlaylists }
        (pinned + shownRows.filter { it !in pinned }.sortedByDescending { it.plays }).take(5)
    }

    // History and the account side by side in the tab pill. On the playlists, smart and Spotify
    // faces it sorts instead, as on their old pages; the button crossfades as the face changes.
    val tabPill = com.opentune.ui.components.rememberTabPill(key = if (pillFace == 1 || pillFace == 3 || pillFace == 4) "sort" else "history") {
        when (pillFace) {
            1 -> SortPill(playlistsOrder, playlistsSorting, { playlistsSorting = it }, { playlistsOrder = it; AppSettings.setListOrder("library:playlists", it.name) })
            3 -> SmartSortPill(smartOrder, smartSorting, { smartSorting = it }, { smartOrder = it; AppSettings.setListOrder("library:smart", it.name) })
            4 -> SortPill(spotifyOrder, spotifySorting, { spotifySorting = it }, { spotifyOrder = it; AppSettings.setListOrder("library:spotify", it.name) })
            else -> IconButton(onClick = nav.history) { Icon(ImageVector.vectorResource(AppIcons.History), "Listening history") }
        }
    }

    // One row above the swiping faces: the faces' pills in a glass capsule on the left, the actions in theirs on the right.
    val header: @Composable () -> Unit = {
        Row(
            Modifier.windowInsetsPadding(WindowInsets.statusBars).fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The faces' pills, in a glass capsule matching the actions'.
            Row(
                Modifier.weight(1f).height(48.dp).glass(androidx.compose.foundation.shape.CircleShape),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The switch's highlight: a tap's target while that tap's ride runs, the
                // pager's own page the rest of the time — a tap lights its pill at once
                // without stopping at the faces between, and a drag moves nothing
                // until the page itself has changed.
                // A tap's ride: the neighbouring face slides; anything farther jumps
                // straight there, so a heavy phone drops no frames crossing the faces
                // between, and the pill and the page land together.
                LibrarySwitch(tappedTab ?: tab, switchState, {
                    tappedTab = it
                    scope.launch {
                        try {
                            if (still || kotlin.math.abs(it - pagerState.currentPage) > 1) pagerState.scrollToPage(it)
                            else pagerState.animateScrollToPage(it, animationSpec = androidx.compose.animation.core.tween(450, easing = androidx.compose.animation.core.FastOutSlowInEasing))
                        } finally {
                            if (tappedTab == it) tappedTab = null
                        }
                    }
                })
            }
            Spacer(Modifier.width(10.dp))
            // History (or sorting) and the account: the tab pill's room.
            com.opentune.ui.components.TabPillSlot(tabPill, nav.settings, buttons = 1)
        }
    }

    // The faces run full-bleed under the transparent header; their content starts below it.
    val facePadding = PaddingValues(
        start = contentPadding.calculateStartPadding(androidx.compose.ui.unit.LayoutDirection.Ltr),
        end = contentPadding.calculateEndPadding(androidx.compose.ui.unit.LayoutDirection.Ltr),
        top = with(androidx.compose.ui.platform.LocalDensity.current) { WindowInsets.statusBars.getTop(this).toDp() } + 70.dp,
        bottom = contentPadding.calculateBottomPadding(),
    )

    val libraryFace: @Composable () -> Unit = { LazyColumn(state = libraryListState, contentPadding = facePadding, modifier = Modifier.fillMaxSize()) {
        item {
            val server by Subsonic.server.collectAsState()
            val telegram by com.opentune.data.telegram.Telegram.state.collectAsState()
            val telegramSongs = com.opentune.data.telegram.Telegram.library.collectAsState().value.tracks.size
            val room by com.opentune.data.together.Together.room.collectAsState()
            val podcastShows by com.opentune.data.podcasts.Podcasts.subscriptions.collectAsState()
            // Live stations are on the Radio tab; with that tab turned off, they're reached from here.
            val radioTab = libraryUi.radioTab
            val likedCovers = remember(liked) { liked.take(3).mapNotNull { it.thumbnailUrl?.takeIf(String::isNotBlank) } }
            val downloadCovers = remember(finished) { finished.sortedByDescending { it.addedAt }.take(3).mapNotNull { it.song.thumbnailUrl?.takeIf(String::isNotBlank) } }
            val others = listOfNotNull(
                LibraryShortcut(ImageVector.vectorResource(AppIcons.LibraryMusic), "On this phone", localCount?.takeIf { it > 0 }?.let(::songCount) ?: "Local files", nav.local),
                LibraryShortcut(ImageVector.vectorResource(AppIcons.History), "Replay", "Your top songs", nav.replay),
                LibraryShortcut(ImageVector.vectorResource(AppIcons.Person), "Your listening", "Habits and picks", nav.profile),
                LibraryShortcut(
                    ImageVector.vectorResource(AppIcons.Dns), "Music server",
                    server?.let { it.url.substringAfter("://").trimEnd('/') } ?: "Your own server",
                    nav.server,
                ),
                // Telegram, where the app has it (not on a phone it can't run on).
                if (telegram == com.opentune.data.telegram.TelegramState.Unavailable) null else LibraryShortcut(
                    ImageVector.vectorResource(AppIcons.Send), "Telegram",
                    if (telegramSongs > 0) songCount(telegramSongs) else com.opentune.i18n.Tr.t("Music in your chats"),
                    nav.telegram,
                ),
                LibraryShortcut(
                    ImageVector.vectorResource(AppIcons.Groups), "Listen together",
                    room?.let { if (it.hosting) com.opentune.i18n.Tr.f("Your room · {0} in", it.members.size) else com.opentune.i18n.Tr.f("In {0}'s room", it.hostName ?: com.opentune.i18n.Tr.t("a friend")) }
                        ?: com.opentune.i18n.Tr.t("With friends"),
                    nav.together,
                ),
                LibraryShortcut(
                    ImageVector.vectorResource(AppIcons.Podcasts), "Podcasts",
                    if (podcastShows.isEmpty()) com.opentune.i18n.Tr.t("Your shows") else showCount(podcastShows.size),
                    nav.podcasts,
                ),
                if (radioTab) null else LibraryShortcut(ImageVector.vectorResource(AppIcons.Radio), "Radio", "Live stations", nav.radio),
                LibraryShortcut(
                    ImageVector.vectorResource(AppIcons.LibraryMusic), "Duplicates",
                    if (duplicateGroups.isEmpty()) "None found" else songCount(duplicateGroups.size),
                    { showDuplicates = true },
                ),
            )
            LibraryShortcuts(
                liked = LibraryShortcut(ImageVector.vectorResource(AppIcons.Favorite), "Liked Music", if (liked.isEmpty()) "Songs you like" else songCount(liked.size), nav.liked),
                likedCovers = likedCovers,
                downloads = LibraryShortcut(ImageVector.vectorResource(AppIcons.Download), "Downloads", if (doneCount == 0) "Offline songs" else songCount(doneCount), nav.downloads),
                downloadCovers = downloadCovers,
                others = others,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        item(key = "offline-downloads") { OfflineDownloads(actions, nav.downloads) }
        if (recentSongs.isNotEmpty()) {
            item(key = "recent-head") {
                SectionHeader("Recently played", action = {
                    TextButton(onClick = nav.history) { Text("Show all", style = MaterialTheme.typography.labelLarge) }
                })
            }
            item(key = "recent-row") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                ) {
                    itemsIndexed(recentSongs, key = { _, song -> song.videoId }) { _, song ->
                        RecentTile(song, Modifier.width(TILE_WIDTH).animateItem(), current = song.videoId == actions.currentVideoId, playing = actions.isPlaying) {
                            // Its radio after it, not the songs that happened to be played around it.
                            actions.playSong(song, "Recently played")
                        }
                    }
                }
            }
        }
        item {
            SectionHeader("Playlists", action = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (signedIn) {
                        IconButton(onClick = { pulled = false; refresh() }, enabled = !refreshing) {
                            if (refreshing) androidx.compose.material3.CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            else Icon(ImageVector.vectorResource(AppIcons.Refresh), "Refresh YouTube Music playlists", Modifier.size(20.dp))
                        }
                    }
                    TextButton(onClick = showAllPlaylists) { Text(if (libraryUi.playlistList) "View all" else "Show all", style = MaterialTheme.typography.labelLarge) }
                }
            })
        }
        // No playlists yet, from anywhere: where to bring some over from, rather than an empty row.
        if (rows.isEmpty() && !ytmSync.running) item(key = "playlists-import") {
            ActionLine(null, "Import a playlist", "From a Spotify or YouTube Music link", onClick = nav.importPlaylist, picture = {
                androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(com.opentune.R.drawable.ic_spotify), null, Modifier.size(30.dp))
            })
        }
        if (libraryUi.playlistList) {
            // The list, as Library had it before the tiles: the pinned ones and each
            // source's own, five of each until "Show more".
            playlistGroups(shownRows, libraryUi.pinnedPlaylists).forEach { (group, inGroup) ->
                item(key = "group:$group") { GroupLabel(group) }
                val open = group == PINNED || openGroups[group] == true
                val visible = if (open) inGroup else inGroup.take(LIST_FOLD)
                items(visible, key = { "$group:${it.key}" }) { row -> PlaylistLine(row, Modifier.animateItem()) }
                if (group != PINNED && inGroup.size > LIST_FOLD) item(key = "fold:$group") {
                    TextButton(onClick = { openGroups[group] = !open }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (open) "Show less" else com.opentune.i18n.Tr.f("Show more ({0})", inGroup.size - LIST_FOLD))
                    }
                }
            }
        } else item(key = "playlist-tiles") {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            ) {
                itemsIndexed(top, key = { _, it -> it.key }) { _, row -> PlaylistTile(row, Modifier.width(TILE_WIDTH).animateItem()) }
            }
        }
        item(key = "smart-playlists") { SmartPlaylistsRow(nav.smart, nav.newSmart, TILE_WIDTH) }
        if (followedArtists.isNotEmpty()) {
            item(key = "artists-head") {
                SectionHeader("Artists", action = {
                    TextButton(onClick = showAllArtists) { Text("Show all", style = MaterialTheme.typography.labelLarge) }
                })
            }
            item(key = "artists-row") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                ) {
                    items(followedArtists, key = { it.browseId }) { artist ->
                        ArtistTile(artist, Modifier.width(ARTIST_TILE_WIDTH).animateItem()) { nav.browse(artist.browseId) }
                    }
                }
            }
        }
    } }

    val playlistsFace: @Composable () -> Unit = { LazyColumn(state = playlistsListState, contentPadding = facePadding, modifier = Modifier.fillMaxSize()) {
        // YouTube Music's sync pill, general here: the whole check, as Spotify's face carries its own.
        item(key = "tab-yt-sync") { YtmSyncPill(ytmSync) }
        if (signedIn && !ytmSync.running) {
            val ytRows = shownPlaylists.count { it.source == "YouTube Music" }
            val signedOut = ytmSync.error?.contains("signed in") == true
            val problem = when {
                signedOut -> ytmSync.error
                ytRows == 0 && ytmSync.lastSynced > 0 && ytmSync.error == null -> "No YouTube Music playlists were found on this account."
                else -> null
            }
            if (problem != null) item(key = "tab-yt-problem") {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).clip(AppShapes.medium)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(start = 16.dp, top = 6.dp, bottom = 6.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(problem, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    androidx.compose.material3.TextButton(onClick = {
                        if (signedOut) nav.settings() else YtmSync.check(force = true)
                    }) { Text(if (signedOut) "Settings" else "Try again") }
                }
            }
        }
        if (libraryUi.playlistList) {
            item(key = "tab-new") { ActionLine(ImageVector.vectorResource(AppIcons.Add), "New playlist", if (signedIn) "Here and on YouTube Music" else "On this phone") { naming = true } }
            item(key = "tab-liked") { ActionLine(ImageVector.vectorResource(AppIcons.Favorite), "Liked songs", com.opentune.i18n.Tr.f("{0} songs", liked.size), onClick = nav.liked) }
            items(shownPlaylists, key = { it.key }) { row -> PlaylistLine(row, Modifier.animateItem()) }
        } else {
            item(key = "tab-tiles-head") {
                Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    NewPlaylistTile(signedIn, { naming = true }, Modifier.weight(1f))
                    LikedTile(liked.size, nav.liked, Modifier.weight(1f))
                }
            }
            itemsIndexed(shownPlaylists.chunked(2), key = { _, it -> it.first().key }) { _, pair ->
                Row(Modifier.animateItem().padding(horizontal = 10.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    pair.forEach { row -> PlaylistTile(row, Modifier.weight(1f)) }
                    if (pair.size == 1) Box(Modifier.weight(1f))
                }
            }
        }
    } }

    val spotifyFace: @Composable () -> Unit = { LazyColumn(state = spotifyListState, contentPadding = facePadding, modifier = Modifier.fillMaxSize()) {
        if (!spotifyOn) item(key = "spotify-connect") {
            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(com.opentune.R.drawable.ic_spotify), null, Modifier.size(72.dp))
                Text(
                    "Connect Spotify to bring your playlists here, or import one from a link.",
                    style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                androidx.compose.material3.Button(onClick = nav.importPlaylist) { Text("Connect or import") }
            }
        } else {
            item(key = "spotify-sync") { com.opentune.ui.spotify.SpotifySyncPill(spotifySync) }
            // Under the sync pill: bringing a playlist over from a link.
            if (libraryUi.playlistList) item(key = "spotify-import") {
                ActionLine(null, "Import a playlist", "From a Spotify or YouTube Music link", onClick = nav.importPlaylist, picture = {
                    androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(com.opentune.R.drawable.ic_spotify), null, Modifier.size(30.dp))
                })
            }
            val pinnedSpotify = spotifyRows.filter { it.pin in libraryUi.pinnedPlaylists }
            val shownSpotify = pinnedSpotify + spotifyOrder.sort(spotifyRows.filter { it !in pinnedSpotify })
            if (shownSpotify.isEmpty()) item(key = "spotify-waiting") {
                Text(
                    "Your Spotify playlists appear here after the next sync.",
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 24.dp),
                    style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
            if (libraryUi.playlistList) {
                items(shownSpotify, key = { it.key }) { row -> PlaylistLine(row, Modifier.animateItem()) }
            } else {
                // The import card is the grid's first cell, flowing with the playlists.
                val cells = listOf<LibraryPlaylistRow?>(null) + shownSpotify
                items(cells.chunked(2), key = { it.first()?.key ?: "spotify-import" }) { pair ->
                    Row(Modifier.animateItem().padding(horizontal = 10.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        pair.forEach { row ->
                            if (row == null) {
                                ActionTile("Import Spotify", "From a playlist link", nav.importPlaylist, Modifier.weight(1f)) {
                                    androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(com.opentune.R.drawable.ic_spotify), null, Modifier.size(64.dp))
                                }
                            } else {
                                PlaylistTile(row, Modifier.weight(1f))
                            }
                        }
                        if (pair.size == 1) Box(Modifier.weight(1f))
                    }
                }
            }
        }
    } }

    val smartFace: @Composable () -> Unit = { LazyColumn(state = smartListState, contentPadding = facePadding, modifier = Modifier.fillMaxSize()) {
        item(key = "smart-head") {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SmartTile("New smart playlist", "Fills itself from rules", nav.newSmart, Modifier.weight(1f), icon = ImageVector.vectorResource(AppIcons.Add))
                val first = shownSmart.firstOrNull()
                if (first != null) SmartTile(first.name, smartSummary(first.rules), { nav.smart(first.id) }, Modifier.weight(1f)) else Box(Modifier.weight(1f))
            }
        }
        if (shownSmart.isEmpty()) item(key = "smart-empty") {
            Text(
                "Smart playlists fill themselves from rules: what's on repeat, favourites you haven't played in a while, what's new to you. They change as you listen.",
                Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        items(shownSmart.drop(1).chunked(2), key = { it.first().id }) { pair ->
            Row(Modifier.animateItem().padding(horizontal = 10.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                pair.forEach { p -> SmartTile(p.name, smartSummary(p.rules), { nav.smart(p.id) }, Modifier.weight(1f)) }
                if (pair.size == 1) Box(Modifier.weight(1f))
            }
        }
    } }

    val artistsFace: @Composable () -> Unit = { LazyColumn(state = artistsListState, contentPadding = facePadding, modifier = Modifier.fillMaxSize()) {
        if (followedArtists.isEmpty()) {
            item(key = "artists-empty") {
                Text("Artists you follow will appear here — follow one from its page.", Modifier.padding(24.dp), style = MaterialTheme.typography.bodyLarge)
            }
        } else {
            items(followedArtists.chunked(3), key = { it.first().browseId }) { pair ->
                Row(Modifier.animateItem().padding(horizontal = 10.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    pair.forEach { artist -> ArtistTile(artist, Modifier.weight(1f)) { nav.browse(artist.browseId) } }
                    for (rest in pair.size until 3) Box(Modifier.weight(1f))
                }
            }
        }
    } }

    // Behind the faces, each washed face's cover colours, sliding with its face. They sit
    // behind the pull to refresh too, so pulling the page down opens no plain band above it.
    // Composed from the start, so the covers are read as Library opens, not when a face first shows.
    val washes: @Composable () -> Unit = {
        FaceWash(1, pagerState) { TabWash(1, shownPlaylists, playlistsListState, still) }
        if (spotifyOn) FaceWash(4, pagerState) { TabWash(4, spotifyRows, spotifyListState, still) }
    }
    val framed: @Composable () -> Unit = {
        Box(Modifier.fillMaxSize()) {
            androidx.compose.foundation.pager.HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize().testTag(LIBRARY_FACES_TAG),
                beyondViewportPageCount = 1,
            ) { face ->
                when (face) {
                    0 -> libraryFace()
                    1 -> playlistsFace()
                    2 -> artistsFace()
                    3 -> smartFace()
                    else -> spotifyFace()
                }
            }
            // The header floats over the faces, transparent: their content scrolls under its glass.
            header()
        }
    }
    Box(
        Modifier.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope {
                try {
                    while (true) {
                        val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                        fingers = event.changes.count { it.pressed }
                    }
                } finally {
                    fingers = 0
                }
            }
        },
    ) {
        // Pull to refresh only when there's an account to refresh from.
        if (signedIn) {
            com.opentune.ui.components.MarkRefreshBox(
                isRefreshing = refreshing && pulled,
                onRefresh = { pulled = true; refresh() },
                modifier = Modifier.fillMaxSize(),
                backdrop = { washes() },
            ) { framed() }
        } else {
            washes()
            framed()
        }
    }
}

/**
 * A washed face's backdrop, kept level with its face: it slides in and out with the face as
 * the faces turn, ending at the face's edge where it meets its neighbour, and runs on past the
 * page on its other sides (under the rail on a wide window) as the page's own backdrop does.
 */
@Composable
private fun FaceWash(face: Int, pager: androidx.compose.foundation.pager.PagerState, content: @Composable () -> Unit) {
    val direction = if (androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl) -1f else 1f
    fun shift(width: Float): Float {
        val away = face - (pager.currentPage + pager.currentPageOffsetFraction)
        val page = pager.layoutInfo.pageSize.takeIf { it > 0 }?.toFloat() ?: width
        return away * (page + pager.layoutInfo.pageSpacing) * direction
    }
    Box(
        Modifier.fillMaxSize()
            .graphicsLayer {
                val s = shift(size.width)
                translationX = s
                alpha = if (kotlin.math.abs(s) >= size.width) 0f else 1f
            }
            .drawWithContent {
                val s = shift(size.width)
                if (kotlin.math.abs(s) >= size.width) return@drawWithContent
                val far = size.width * 4f
                // Cut at its own face's edge on the side its neighbour is showing.
                val left = if (s > 0.5f) 0f else -far
                val right = if (s < -0.5f) size.width else size.width + far
                clipRect(left, -far, right, size.height + far) { this@drawWithContent.drawContent() }
            },
    ) { content() }
}

/**
 * Behind a playlist face: the cover of the first playlist in view (the list's first, before the
 * face has been shown), blurred across the top and running down into its colour, following the
 * scroll, as on the old pages. Until a cover's colour has been read it wears the colour it had
 * last ([LibraryWashMemory]), never bare background, and eases from one colour to the next.
 */
@Composable
private fun TabWash(face: Int, rows: List<LibraryPlaylistRow>, listState: androidx.compose.foundation.lazy.LazyListState, still: Boolean) {
    val byKey = remember(rows) { rows.associateBy { it.key } }
    val coverUrl by remember(byKey, rows) {
        androidx.compose.runtime.derivedStateOf {
            fun cover(row: LibraryPlaylistRow) = row.url ?: row.local?.songs?.firstOrNull()?.thumbnailUrl
            (listState.layoutInfo.visibleItemsInfo.firstNotNullOfOrNull { item -> byKey[item.key]?.let(::cover) }
                ?: rows.firstNotNullOfOrNull(::cover))?.artworkAt(CARD_ART_PX)
        }
    }
    // The last colour read stays until the next cover's is in, so a new cover eases over from it.
    val seed = com.opentune.ui.theme.rememberArtworkSeed(coverUrl, keepLast = true)
    androidx.compose.runtime.SideEffect { if (seed != null) LibraryWashMemory.remember(face, seed) }
    val background = MaterialTheme.colorScheme.background
    val waiting = LibraryWashMemory.recall(face)?.let { androidx.compose.ui.graphics.lerp(background, it, 0.24f) }
        ?: androidx.compose.ui.graphics.lerp(background, MaterialTheme.colorScheme.surfaceContainerHigh, 0.7f)
    val accent by androidx.compose.animation.animateColorAsState(
        when {
            coverUrl == null -> background
            seed != null -> androidx.compose.ui.graphics.lerp(background, seed, 0.24f)
            else -> waiting
        },
        if (still) androidx.compose.animation.core.snap() else androidx.compose.animation.core.tween(800), label = "tabAccent",
    )
    // On under the rail to the window's edges, on a wide window.
    Box(
        Modifier.fillMaxSize().pageBleed().background(
            Brush.verticalGradient(0f to accent, 0.6f to accent, 1f to androidx.compose.ui.graphics.lerp(background, accent, 0.45f)),
        ),
    ) {
        coverUrl?.let { CoverWash(it, accent, Modifier.fillMaxWidth().height(440.dp), still = still) }
    }
}

/** The sort button and its menu, as the playlist pages carry in their top pill. */
@Composable
private fun SortPill(order: PlaylistOrder, sorting: Boolean, onSorting: (Boolean) -> Unit, onOrder: (PlaylistOrder) -> Unit) {
    Box {
        IconButton(onClick = { onSorting(true) }) { Icon(ImageVector.vectorResource(AppIcons.Sort), "Sort playlists") }
        androidx.compose.material3.DropdownMenu(sorting, { onSorting(false) }, shape = AppShapes.large) {
            PlaylistOrder.entries.forEach { o ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(o.label, fontWeight = if (o == order) FontWeight.SemiBold else null) },
                    trailingIcon = if (o == order) ({ Icon(ImageVector.vectorResource(AppIcons.Check), null) }) else null,
                    onClick = { onOrder(o); onSorting(false) },
                )
            }
        }
    }
}

/** The sort button for the smart face: the same pill, over the smart playlists' own orders. */
@Composable
private fun SmartSortPill(order: SmartOrder, sorting: Boolean, onSorting: (Boolean) -> Unit, onOrder: (SmartOrder) -> Unit) {
    Box {
        IconButton(onClick = { onSorting(true) }) { Icon(ImageVector.vectorResource(AppIcons.Sort), "Sort smart playlists") }
        androidx.compose.material3.DropdownMenu(sorting, { onSorting(false) }, shape = AppShapes.large) {
            SmartOrder.entries.forEach { o ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(o.label, fontWeight = if (o == order) FontWeight.SemiBold else null) },
                    trailingIcon = if (o == order) ({ Icon(ImageVector.vectorResource(AppIcons.Check), null) }) else null,
                    onClick = { onOrder(o); onSorting(false) },
                )
            }
        }
    }
}

/**
 * The colours each washed face last wore, kept for as long as the app runs: a face (or one
 * coming back with Library) starts from these rather than from bare background while its
 * cover is read again.
 */
internal object LibraryWashMemory {
    private val seeds = java.util.concurrent.ConcurrentHashMap<Int, Color>()

    fun remember(face: Int, seed: Color) { seeds[face] = seed }

    /** The face's own last colour, else a neighbouring face's. */
    fun recall(face: Int): Color? = seeds[face] ?: seeds.values.firstOrNull()

    @androidx.annotation.VisibleForTesting
    fun forget() = seeds.clear()
}

/** How far off a face the faces may sit, as a share of a page, and still count as on it. */
private const val LOOSE_FACE = 0.001f

/** The pager of Library's faces, for tests. */
internal const val LIBRARY_FACES_TAG = "library-faces"

/** The pills where Library's title was: the page itself, its playlists, and Spotify's own face. */
@Composable
private fun LibrarySwitch(tab: Int, rowState: androidx.compose.foundation.lazy.LazyListState, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    // The selected pill is always kept in sight: the row scrolls it into view on its own.
    LaunchedEffect(tab) {
        while (true) {
            try {
                rowState.animateScrollToItem(tab)
                break
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (!kotlinx.coroutines.currentCoroutineContext().isActive) throw e
                // A finger on the row stopped it part way. Once the row is let go and at rest,
                // it goes on unless the pill can be seen from there.
                androidx.compose.runtime.withFrameNanos { }
                androidx.compose.runtime.snapshotFlow { rowState.isScrollInProgress }.first { !it }
                if (rowState.layoutInfo.visibleItemsInfo.any { it.index == tab }) break
            }
        }
    }
    androidx.compose.foundation.lazy.LazyRow(
        state = rowState,
        modifier = modifier.fillMaxHeight().clip(androidx.compose.foundation.shape.RoundedCornerShape(50)),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        item { SwitchPill(com.opentune.ui.theme.tr("Library"), selected = tab == 0, glyph = { tint -> Icon(ImageVector.vectorResource(AppIcons.LibraryMusic), null, Modifier.size(20.dp), tint = tint) }) { onSelect(0) } }
        item { SwitchPill("Playlists", selected = tab == 1, glyph = { tint -> Icon(ImageVector.vectorResource(AppIcons.PlaylistPlay), null, Modifier.size(20.dp), tint = tint) }) { onSelect(1) } }
        item { SwitchPill("Artists", selected = tab == 2, glyph = { tint -> Icon(ImageVector.vectorResource(AppIcons.Person), null, Modifier.size(20.dp), tint = tint) }) { onSelect(2) } }
        item { SwitchPill("Smart playlists", selected = tab == 3, glyph = { tint -> Icon(ImageVector.vectorResource(AppIcons.AutoAwesome), null, Modifier.size(20.dp), tint = tint) }) { onSelect(3) } }
        item {
            SwitchPill("Spotify", selected = tab == 4, glyph = {
                androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(com.opentune.R.drawable.ic_spotify), null, Modifier.size(20.dp))
            }) { onSelect(4) }
        }
    }
}

@Composable
private fun SwitchPill(label: String, selected: Boolean, glyph: @Composable (Color) -> Unit, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    // The Material look: the picked one a filled tonal pill (secondary container), as Expressive's chips are.
    val expressive = com.opentune.ui.theme.expressiveLook()
    val content = when {
        selected && expressive -> scheme.onSecondaryContainer
        selected -> scheme.surface
        else -> scheme.onSurfaceVariant
    }
    val fill = when {
        selected && expressive -> scheme.secondaryContainer
        selected -> scheme.onSurface
        else -> Color.Transparent
    }
    Row(
        modifier.clip(RoundedCornerShape(50)).background(fill)
            .selectable(selected = selected, role = androidx.compose.ui.semantics.Role.Tab, onClick = onClick).fillMaxHeight().padding(horizontal = 22.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        glyph(content)
        Text(label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = content)
    }
}

/** The order one of Library's faces was left in, kept with the lists' own orders. */
private inline fun <reified T : Enum<T>> savedFaceOrder(key: String, initial: T): T =
    AppSettings.listOrder(key)?.let { name -> enumValues<T>().firstOrNull { it.name == name } } ?: initial

/** The orders "Show all" can put playlists in. Pinned ones stay first in each. */
private enum class PlaylistOrder(val label: String) {
    LIBRARY("Where they're from"), PLAYED("Most played"), NEWEST("Newest first"), NAME("A to Z"), SONGS("Most songs");

    fun sort(rows: List<LibraryPlaylistRow>): List<LibraryPlaylistRow> = when (this) {
        LIBRARY -> rows
        PLAYED -> rows.sortedByDescending { it.plays }
        NEWEST -> rows.sortedByDescending { it.local?.createdAt ?: 0L }
        NAME -> rows.sortedBy { it.title.lowercase() }
        SONGS -> rows.sortedByDescending { it.local?.songs?.size ?: -1 }
    }
}

/** The orders the smart face can put its playlists in. */
private enum class SmartOrder(val label: String) {
    // The store keeps the newest first, so "as created" was Newest first under another name:
    // it's the other way round now. (Its name stays, for an order kept from before.)
    NEWEST("Newest first"), CREATED("Oldest first"), NAME("A to Z"), NAME_REVERSED("Z to A");

    fun sort(lists: List<com.opentune.data.library.SmartPlaylist>): List<com.opentune.data.library.SmartPlaylist> = when (this) {
        CREATED -> lists.sortedBy { it.createdAt }
        NEWEST -> lists.sortedByDescending { it.createdAt }
        NAME -> lists.sortedBy { it.name.lowercase() }
        NAME_REVERSED -> lists.sortedByDescending { it.name.lowercase() }
    }
}


/**
 * A cover blurred and spread wide, fading down into [into]. Before Android 12, which
 * can't blur, a tiny copy of it stretched to fill gives the same soft wash.
 */
@Composable
internal fun CoverWash(url: String, into: Color, modifier: Modifier, still: Boolean = false) {
    Box(modifier.clipToBounds()) {
        val blurs = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
        androidx.compose.animation.Crossfade(url, animationSpec = if (still) androidx.compose.animation.core.snap() else androidx.compose.animation.core.tween(800), label = "coverWash") { u ->
            Artwork(
                if (blurs) u else u.artworkAt(24),
                Modifier.fillMaxSize().graphicsLayer { scaleX = 1.5f; scaleY = 1.5f; alpha = 0.8f }
                    .then(if (blurs) Modifier.blur(70.dp) else Modifier),
                shape = androidx.compose.ui.graphics.RectangleShape,
            )
        }
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(0f to into.copy(alpha = 0.1f), 0.6f to into.copy(alpha = 0.55f), 1f to into)))
    }
}

/** A tile that does something rather than open a playlist: a picture in a dark square, a name and a line under it. */
@Composable
private fun ActionTile(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    background: Brush? = null,
    /** In the Material look, which coloured container fills the tile (see tonalContainer). */
    tone: Int = 0,
    art: @Composable () -> Unit,
) {
    if (com.opentune.ui.theme.expressiveLook()) {
        // Material 3 Expressive: the whole tile one rounded tonal card, the picture a deeper
        // square of the same colour inside it.
        val (container, ink) = com.opentune.ui.theme.tonalContainer(tone)
        Column(
            modifier.clip(MaterialTheme.shapes.large).background(container)
                .then(Modifier.menuClickable(onClick = onClick, onLongClick = null)).padding(8.dp),
        ) {
            Box(
                Modifier.fillMaxWidth().aspectRatio(1f).clip(MaterialTheme.shapes.medium).background(ink.copy(alpha = 0.12f)),
                Alignment.Center,
            ) { androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides ink) { art() } }
            TileText(title, subtitle, ink)
        }
        return
    }
    Column(modifier.clip(MaterialTheme.shapes.large).then(Modifier.menuClickable(onClick = onClick, onLongClick = null)).padding(6.dp)) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(1f).clip(MaterialTheme.shapes.large)
                .then(if (background != null) Modifier.background(background) else Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)),
            Alignment.Center,
        ) { art() }
        TileText(title, subtitle)
    }
}

@Composable
private fun NewPlaylistTile(signedIn: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    ActionTile("New playlist", if (signedIn) "Saved to YouTube Music" else "On this phone", onClick, modifier, tone = 1) {
        Icon(ImageVector.vectorResource(AppIcons.Add), null, Modifier.size(44.dp))
    }
}

/** Liked songs as a playlist, in purple running into pink. */
@Composable
private fun LikedTile(count: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    ActionTile("Liked Music", if (count == 0) "Auto playlist" else com.opentune.i18n.Tr.f("Auto playlist · {0} songs", count), onClick, modifier,
        background = Brush.verticalGradient(listOf(Color(0xFF8C6AF0), Color(0xFFF95AAE))), tone = 0) {
        // In the Material look the thumb takes the tonal card's own ink.
        val expressive = com.opentune.ui.theme.expressiveLook()
        Icon(ImageVector.vectorResource(AppIcons.ThumbUp), null, Modifier.size(if (expressive) 56.dp else 72.dp),
            tint = if (expressive) androidx.compose.material3.LocalContentColor.current else Color.White)
    }
}

@Composable
private fun TileText(title: String, subtitle: String, ink: Color? = null) {
    // On a tonal card (the Material look) both lines take the card's ink, with room under them.
    Text(title, Modifier.padding(top = 8.dp, start = if (ink != null) 4.dp else 0.dp), style = MaterialTheme.typography.titleSmall,
        color = ink ?: Color.Unspecified, maxLines = 2, overflow = TextOverflow.Ellipsis)
    Text(subtitle, Modifier.padding(start = if (ink != null) 4.dp else 0.dp, bottom = if (ink != null) 4.dp else 0.dp),
        style = MaterialTheme.typography.bodySmall, color = ink?.copy(alpha = 0.78f) ?: MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun PlaylistRow(
    art: String?,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    cover: (@Composable () -> Unit)? = null,
    /** Where the playlist comes from, as a small tag before [subtitle]. */
    from: String? = null,
    onLongClick: (() -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth().then(Modifier.menuClickable(onClick = onClick, onLongClick = onLongClick)).padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (cover != null) {
            cover()
        } else if (art != null) {
            Artwork(art.artworkAt(CARD_ART_PX), Modifier.size(56.dp), AppShapes.medium)
        } else {
            Box(Modifier.size(56.dp).clip(AppShapes.medium).background(MaterialTheme.colorScheme.surfaceContainerHigh), Alignment.Center) {
                Icon(ImageVector.vectorResource(AppIcons.QueueMusic), null)
            }
        }
        Column(Modifier.padding(start = 14.dp).weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (from != null) SourceTag(from, Modifier.padding(end = 6.dp))
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** A playlist as a line of the list: cover, name, where it's from; held down, it can be pinned. */
@Composable
private fun PlaylistLine(row: LibraryPlaylistRow, modifier: Modifier = Modifier) {
    PinnableRow(row.pin, modifier) { onLongClick ->
        PlaylistRow(
            row.url, row.title, row.subtitle, row.onClick,
            from = row.source.takeIf { it == "Spotify" },
            onLongClick = onLongClick,
            cover = if (row.local != null && row.url == null) ({
                com.opentune.ui.components.PlaylistCover(row.local.name, row.local.songs.map { it.thumbnailUrl }, Modifier.size(56.dp))
            }) else null,
        )
    }
}

/** A line of the list that does something rather than open a playlist: an icon in a square, a name and a line under it. */
@Composable
private fun ActionLine(icon: ImageVector?, title: String, subtitle: String, picture: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    PlaylistRow(null, title, subtitle, onClick, cover = {
        Box(Modifier.size(56.dp).clip(AppShapes.medium).background(MaterialTheme.colorScheme.surfaceContainerHigh), Alignment.Center) {
            if (picture != null) picture() else if (icon != null) Icon(icon, null, Modifier.size(26.dp))
        }
    })
}

/** A source's name over its playlists in the list. */
@Composable
private fun GroupLabel(name: String) {
    Text(
        name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 4.dp),
    )
}

/** Playlists in the list's groups: the pinned ones first, in the order pinned, then each source's, in [rows]' order. */
private fun playlistGroups(rows: List<LibraryPlaylistRow>, pinned: List<String>): List<Pair<String, List<LibraryPlaylistRow>>> {
    val pins = pinned.mapNotNull { key -> rows.firstOrNull { it.pin == key } }
    val rest = rows.filter { it !in pins }
    return buildList {
        if (pins.isNotEmpty()) add(PINNED to pins)
        listOf("Spotify", "YouTube Music", "On this phone").forEach { source ->
            rest.filter { it.source == source }.takeIf { it.isNotEmpty() }?.let { add(source to it) }
        }
    }
}

private const val PINNED = "Pinned"
/** How many of a source's playlists the list shows before "Show more". */
private const val LIST_FOLD = 5

/** A playlist as a tile, for the sideways rows; held down, it can be pinned. */
@Composable
private fun PlaylistTile(row: LibraryPlaylistRow, modifier: Modifier = Modifier) {
    PinnableRow(row.pin, modifier) { onLongClick ->
        // The playlist's page grows out of its cover (see CoverMorph).
        val morph = com.opentune.ui.components.rememberCoverMorph(row.pin, MaterialTheme.shapes.medium)
        val cover = Modifier.fillMaxWidth().aspectRatio(1f).coverMorphCard(morph)
        // In the Material look each tile is a rounded card around its cover.
        val card = if (com.opentune.ui.theme.expressiveLook()) com.opentune.ui.theme.expressiveCard() else null
        Column(
            Modifier.clip(if (card != null) MaterialTheme.shapes.large else MaterialTheme.shapes.medium)
                .then(if (card != null) Modifier.background(card.first) else Modifier)
                .then(Modifier.menuClickable(onClick = { morph?.tap(); row.onClick() }, onLongClick = onLongClick))
                .padding(if (card != null) 8.dp else 6.dp),
        ) {
            if (row.local != null && row.url == null) com.opentune.ui.components.PlaylistCover(row.title,
                row.local.songs.map { it.thumbnailUrl }, cover, MaterialTheme.shapes.medium, named = false)
            else Artwork(row.url.artworkAt(CARD_ART_PX), cover, MaterialTheme.shapes.medium)
            TileText(row.title, if (row.local != null) "${row.source} · ${row.subtitle}" else row.subtitle, card?.second)
        }
    }
}

/** A followed artist: its picture in a circle, its name under it. A tap opens its page. */
@Composable
private fun ArtistTile(artist: com.opentune.data.releases.NewReleases.Followed, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Column(modifier.clip(MaterialTheme.shapes.medium).then(Modifier.menuClickable(onClick = onClick, onLongClick = {})).padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Artwork(artist.thumbnailUrl.artworkAt(CARD_ART_PX), Modifier.fillMaxWidth().aspectRatio(1f), androidx.compose.foundation.shape.CircleShape)
        Text(
            artist.name,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        )
    }
}

/** A recently played song on Library's shelf: its cover, its name and artist under it. A tap plays the shelf from that song. The song the player has now wears a small badge of level bars over its corner: dancing while it plays, resting low while it is paused. */
@Composable
internal fun RecentTile(song: Song, modifier: Modifier = Modifier, current: Boolean = false, playing: Boolean = false, onPlay: () -> Unit) {
    Column(modifier.clip(MaterialTheme.shapes.medium).then(Modifier.menuClickable(onClick = onPlay, onLongClick = {})).padding(6.dp)) {
        Box {
            Artwork(song.thumbnailUrl.artworkAt(CARD_ART_PX), Modifier.fillMaxWidth().aspectRatio(1f), MaterialTheme.shapes.medium)
            if (current) {
                Box(
                    Modifier.align(Alignment.BottomEnd).padding(8.dp).size(36.dp).clip(androidx.compose.foundation.shape.CircleShape)
                        .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.62f)),
                    contentAlignment = Alignment.Center,
                ) {
                    NowPlayingBars(playing = playing, color = androidx.compose.ui.graphics.Color.White)
                }
            }
        }
        TileText(song.title, song.artist)
    }
}


/** [content] with a long press that offers to pin playlist [pin] to the top of Library, or unpin it. */
@Composable
private fun PinnableRow(pin: String, modifier: Modifier = Modifier, content: @Composable (onLongClick: () -> Unit) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val pinned = AppSettings.ui.collectAsState().value.pinnedPlaylists.contains(pin)
    Box(modifier) {
        content { menu = true }
        androidx.compose.material3.DropdownMenu(menu, { menu = false }, shape = AppShapes.large) {
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(if (pinned) "Unpin" else "Pin to the top") },
                leadingIcon = { Icon(ImageVector.vectorResource(AppIcons.PushPin), null) },
                onClick = { menu = false; LibraryPins.toggle(pin) },
            )
        }
    }
}

/** Spotify's green, for the tag on playlists brought over from it. */
private val SpotifyGreen = androidx.compose.ui.graphics.Color(0xFF1DB954)

/** A small tag naming where a playlist comes from: "Spotify" in Spotify's green. */
@Composable
internal fun SourceTag(name: String, modifier: Modifier = Modifier) {
    Text(
        name,
        style = MaterialTheme.typography.labelMedium,
        color = SpotifyGreen,
        maxLines = 1,
        modifier = modifier
            .clip(AppShapes.extraSmall)
            .background(SpotifyGreen.copy(alpha = 0.16f))
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

@Composable
internal fun NameDialog(title: String, initial: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    FloatingDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(name, { name = it }, singleLine = true, placeholder = { Text("Name") }) },
        confirmButton = { SheetButton("Save", onClick = { onConfirm(name) }) },
        dismissButton = { SheetButton("Cancel", onClick = onDismiss, closes = true) },
    )
}

/**
 * Names a new playlist. Signed in, it can go on YouTube Music too (on unless
 * turned off), with a choice of who can see it there; [onCreate] gets that
 * privacy, or null for a playlist on this phone only.
 */
@Composable
internal fun NewPlaylistDialog(signedIn: Boolean, onDismiss: () -> Unit, onCreate: (String, PlaylistPrivacy?) -> Unit) {
    var name by remember { mutableStateOf("") }
    var online by remember { mutableStateOf(true) }
    var privacy by remember { mutableStateOf(PlaylistPrivacy.PRIVATE) }
    FloatingDialog(
        onDismissRequest = onDismiss,
        title = { Text("New playlist") },
        text = {
            Column {
                OutlinedTextField(name, { name = it }, singleLine = true, placeholder = { Text("Name") })
                if (signedIn) AccountCopyOptions(online, { online = it }, privacy, { privacy = it }, Modifier.padding(top = 12.dp))
            }
        },
        confirmButton = { SheetButton("Save", onClick = { onCreate(name, privacy.takeIf { signedIn && online }) }) },
        dismissButton = { SheetButton("Cancel", onClick = onDismiss, closes = true) },
    )
}

/** Puts a playlist that so far lives only on this phone on YouTube Music too, with who can see it there. */
@Composable
private fun SaveToAccountDialog(name: String, onDismiss: () -> Unit, onSave: (PlaylistPrivacy) -> Unit) {
    var privacy by remember { mutableStateOf(PlaylistPrivacy.PRIVATE) }
    FloatingDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save to YouTube Music") },
        text = {
            Column {
                Text(com.opentune.i18n.Tr.f("Makes a copy of {0} on YouTube Music, songs and all. Changes you make here go there too.", name))
                com.opentune.ui.components.PillSegmented(PlaylistPrivacy.entries, privacy, { it.label }, { privacy = it }, Modifier.padding(top = 16.dp))
                Text(privacy.meaning, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = { SheetButton("Save", onClick = { onSave(privacy) }) },
        dismissButton = { SheetButton("Cancel", onClick = onDismiss, closes = true) },
    )
}

/**
 * Songs saved for offline listening, newest first, including ones still on their way; the same
 * songs gathered by artist and by album (see [com.opentune.data.download.DownloadGroups]), each
 * opening to its songs; and the playlists downloaded whole.
 */
@Composable
fun DownloadsScreen(contentPadding: PaddingValues, actions: SongActions, onBack: () -> Unit, onOpenList: (String) -> Unit = {}) {
    val context = LocalContext.current
    // Without progress ticks: the page sorts and groups every download, and the rows watch their own.
    val entries by remember { Downloads.settled }.collectAsState(remember { Downloads.entries.value })
    val downloadedLists by com.opentune.data.download.DownloadedLists.lists.collectAsState()
    LaunchedEffect(Unit) { com.opentune.data.download.DownloadOrder.init(context) }
    val songOrder by com.opentune.data.download.DownloadOrder.order.collectAsState()
    val hideExplicit = AppSettings.library.collectAsState().value.hideExplicit
    val wholeList = remember(entries, songOrder) {
        val newest = entries.values.filterNot { com.opentune.data.download.isSpoken(it) }.sortedByDescending { it.addedAt }
        val byId = newest.associateBy { it.song.videoId }
        com.opentune.data.download.DownloadOrder.apply(newest.map { it.song.videoId }).mapNotNull { byId[it] }
    }
    val list = remember(wholeList, hideExplicit) { wholeList.filterNot { hideExplicit && it.song.explicit == true } }
    // Lists downloaded whole with something of theirs still here, and playlists more than five
    // of whose songs were downloaded one by one; with how many are on the phone.
    val lists = remember(downloadedLists, entries) {
        downloadedLists.mapNotNull { l ->
            val have = l.songIds.count { l.entryOf(it, entries)?.state == DownloadState.DONE }
            val kept = l.songIds.count { l.entryOf(it, entries) != null }
            if (com.opentune.data.download.DownloadedLists.shows(l, if (l.whole) kept else have)) l to have else null
        }
    }
    val artists = remember(list) { com.opentune.data.download.DownloadGroups.byArtist(list) }
    val albums = remember(list) { com.opentune.data.download.DownloadGroups.byAlbum(list) }
    // Books and feeds' episodes have pages of their own, so they aren't played or shuffled in with the songs.
    val episodes = remember(entries) { com.opentune.data.download.downloadedEpisodes(entries.values) }
    val chapters = remember(entries) { com.opentune.data.download.downloadedChapters(entries.values) }
    var chosenTab by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<DownloadsTab?>(null) }
    val tabs = DownloadsTab.entries.filter { (it != DownloadsTab.EPISODES || episodes.isNotEmpty()) && (it != DownloadsTab.CHAPTERS || chapters.isNotEmpty()) }
    // With only spoken downloads, those are what's shown first.
    val tab = chosenTab?.takeIf { it in tabs } ?: when {
        list.isNotEmpty() -> DownloadsTab.SONGS
        lists.isNotEmpty() -> DownloadsTab.PLAYLISTS
        episodes.isNotEmpty() -> DownloadsTab.EPISODES
        chapters.isNotEmpty() -> DownloadsTab.CHAPTERS
        else -> DownloadsTab.SONGS
    }
    val spoken = when (tab) {
        DownloadsTab.EPISODES -> episodes
        DownloadsTab.CHAPTERS -> chapters
        else -> null
    }
    var tabMenuOpen by remember { mutableStateOf(false) }
    val search = remember { com.opentune.ui.browse.PlaylistSearch() }
    val searching = search.open
    val query = search.query
    var order by com.opentune.ui.browse.rememberListOrder("downloads", com.opentune.ui.browse.ListOrder.RECENT)
    var sortOpen by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }
    var reordering by remember { mutableStateOf(false) }
    // An artist or album opened from its tab, by its key; its songs show in place of the tab.
    var opened by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val group = when (tab) {
        DownloadsTab.ARTISTS -> opened?.let { com.opentune.data.download.DownloadGroups.find(artists, it) }
        DownloadsTab.ALBUMS -> opened?.let { com.opentune.data.download.DownloadGroups.find(albums, it) }
        else -> null
    }
    androidx.activity.compose.BackHandler(enabled = group != null) { opened = null }
    // The songs shown, which Play, Shuffle and a tap play: a group's, or all of them.
    var localOrder by remember { mutableStateOf<List<String>?>(null) }
    val reordered = remember(localOrder, list) {
        localOrder?.let { ids ->
            val byId = list.associateBy { it.song.videoId }
            val placed = ids.toHashSet()
            ids.mapNotNull { byId[it] } + list.filter { it.song.videoId !in placed }
        }
    }
    val shownSongs = group?.entries ?: spoken ?: reordered ?: list
    val shownSorted = remember(shownSongs, order) {
        when (order) {
            com.opentune.ui.browse.ListOrder.A_TO_Z -> shownSongs.sortedBy { it.song.title.lowercase() }
            com.opentune.ui.browse.ListOrder.Z_TO_A -> shownSongs.sortedByDescending { it.song.title.lowercase() }
            else -> shownSongs
        }
    }
    val shownFiltered = remember(shownSorted, query) {
        val q = query.trim()
        if (q.isEmpty()) shownSorted else shownSorted.filter { it.song.title.contains(q, true) || it.song.artist.contains(q, true) }
    }
    val pickOrder: (com.opentune.ui.browse.ListOrder) -> Unit = { order = it; AppSettings.setListOrder("downloads", it.name) }
    var fileSeconds by remember { mutableStateOf(0L) }
    // Progress changes replace the entries map on every tick; only a changed file or duration
    // should restart reading this list's lengths.
    val fileKey = remember(list) { list.map { Triple(it.song.videoId, it.song.durationText, it.path) } }
    LaunchedEffect(fileKey) {
        fileSeconds = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val likedDurations = LibraryStore.liked.value.associate { it.videoId to it.durationText }
            list.sumOf { e ->
                val text = e.song.durationText ?: likedDurations[e.song.videoId]
                val parts = text?.split(':')?.mapNotNull { it.trim().toLongOrNull() }
                if (parts != null) when (parts.size) { 1 -> parts[0]; 2 -> parts[0] * 60 + parts[1]; 3 -> parts[0] * 3_600 + parts[1] * 60 + parts[2]; else -> 0L }
                else e.path?.let { path ->
                    runCatching {
                        val r = android.media.MediaMetadataRetriever()
                        r.setDataSource(path)
                        val ms = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                        r.release(); ms / 1000
                    }.getOrDefault(0L)
                } ?: 0L
            }
        }
    }
    // In the order shown; a book's chapters and episodes in their own.
    val playable = if (spoken != null && group == null) shownSongs else shownSorted
    val ready = remember(playable) { playable.filter { it.state == DownloadState.DONE }.map { it.song.toSong() } }
    // A name of their own for books and episodes, or Play there would pause the songs playing from here.
    val queueName = group?.title ?: if (spoken != null) tab.label else "Downloads"
    /** Plays the song or chapter at [at] with the rest of this list, a chapter only with its own book. */
    fun playFrom(at: Int) {
        val id = ready.getOrNull(at)?.videoId ?: return
        if (tab != DownloadsTab.CHAPTERS || group != null) return actions.playAll(ready, at, false, queueName)
        val byId = ready.associateBy { it.videoId }
        val ids = com.opentune.data.download.chaptersAround(ready.map { it.videoId }, id)
        actions.playAll(ids.mapNotNull(byId::get), ids.indexOf(id), false, queueName)
    }
    // Songs can be picked together, as on a playlist: long-press one and Select, then remove
    // the picked downloads (or add them to a playlist or the queue) at once.
    val selection = com.opentune.ui.components.rememberSongSelection()
    val selectionRows = remember(shownSongs) { shownSongs.map { it.song.videoId to it.song.toSong() } }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val reorderableState = rememberReorderableLazyListState(listState) { from, to ->
        val ids = (localOrder ?: shownSongs.map { it.song.videoId }).toMutableList()
        val fromAt = ids.indexOf(from.key as String)
        val toAt = ids.indexOf(to.key as String)
        if (fromAt < 0 || toAt < 0) return@rememberReorderableLazyListState
        ids.add(toAt, ids.removeAt(fromAt))
        localOrder = ids
    }
    LaunchedEffect(reorderableState.isAnyItemDragging) {
        if (!reorderableState.isAnyItemDragging) localOrder?.let {
            com.opentune.data.download.DownloadOrder.pin(com.opentune.data.download.DownloadOrder.merge(wholeList.map { e -> e.song.videoId }, it.filter { id -> id in entries }))
            localOrder = null
        }
    }
    LaunchedEffect(tab, group?.key) { selection.clear() }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val heroHeightPx = with(density) { com.opentune.ui.browse.collectionHeroHeight().toPx() }
    val barHeightPx = with(density) { 56.dp.toPx() }
    val barSolid by remember(heroHeightPx, barHeightPx) {
        androidx.compose.runtime.derivedStateOf {
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > heroHeightPx - barHeightPx
        }
    }
    val band = com.opentune.ui.components.rememberRubberBand()
    com.opentune.ui.browse.ListPageTint(coverUrl = (spoken ?: list).firstOrNull()?.song?.thumbnailUrl, seed = LIKED_SEED) {
        if (moreOpen) DownloadsMoreSheet(ready, (spoken ?: list).firstOrNull()?.song?.thumbnailUrl, actions, reordering, { on: Boolean ->
            // Songs are moved in the list's own order: sorted by title, a move showed nothing and mixed that order up.
            if (on) pickOrder(com.opentune.ui.browse.ListOrder.RECENT)
            reordering = on
        }.takeIf { spoken == null }) { moreOpen = false }
        androidx.compose.runtime.CompositionLocalProvider(com.opentune.ui.components.LocalSongSelection provides selection) { com.opentune.ui.components.PageBackdropScope {
            com.opentune.ui.components.GlassPage(Modifier.fillMaxSize(), overlay = {
                if (group == null) com.opentune.ui.browse.PlaylistSearchHeader(search) {
                    val returning = com.opentune.ui.browse.rememberSearchReturn(search, listState) { i, o -> i > 0 || o > heroHeightPx - barHeightPx }
                    val topSolid = searching || barSolid || returning
                    TopNavBar(com.opentune.ui.theme.tr("Downloads"), topSolid, onBack) {
                        Row(Modifier.height(48.dp).then(if (topSolid) Modifier else Modifier.glass(androidx.compose.foundation.shape.CircleShape)).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { if (searching) search.close() else search.open = true }) {
                                Icon(if (searching) ImageVector.vectorResource(AppIcons.Close) else ImageVector.vectorResource(AppIcons.Search), "Search this list")
                            }
                            Box {
                                IconButton(onClick = { sortOpen = true }) { Icon(ImageVector.vectorResource(AppIcons.Sort), "Sort") }
                                androidx.compose.material3.DropdownMenu(sortOpen, { sortOpen = false }, shape = AppShapes.large) {
                                    tabs.forEach { t ->
                                        androidx.compose.material3.DropdownMenuItem(
                                            text = { Text(com.opentune.ui.theme.tr(t.label), fontWeight = if (t == tab) FontWeight.SemiBold else null) },
                                            trailingIcon = if (t == tab) ({ Icon(ImageVector.vectorResource(AppIcons.Check), null) }) else null,
                                            onClick = { chosenTab = t; opened = null; sortOpen = false },
                                        )
                                    }
                                    androidx.compose.material3.HorizontalDivider()
                                    listOf(
                                        com.opentune.ui.browse.ListOrder.RECENT to "Recently downloaded",
                                        com.opentune.ui.browse.ListOrder.A_TO_Z to "A to Z",
                                        com.opentune.ui.browse.ListOrder.Z_TO_A to "Z to A",
                                    ).forEach { (o, label) ->
                                        androidx.compose.material3.DropdownMenuItem(
                                            text = { Text(com.opentune.ui.theme.tr(label), fontWeight = if (o == order) FontWeight.SemiBold else null) },
                                            trailingIcon = if (o == order) ({ Icon(ImageVector.vectorResource(AppIcons.Check), null) }) else null,
                                            onClick = { pickOrder(o); if (o != com.opentune.ui.browse.ListOrder.RECENT) reordering = false; sortOpen = false },
                                        )
                                    }
                                }
                            }
                            IconButton(onClick = { moreOpen = true }) { Icon(ImageVector.vectorResource(AppIcons.MoreHoriz), "More") }
                        }
                    }
                }
                com.opentune.ui.components.SongSelectionBar(
                    selection,
                    rows = selectionRows,
                    onAddToQueue = { picked -> picked.forEach(actions.addToQueue) },
                    modifier = Modifier.align(Alignment.TopCenter),
                    onRemove = { ids ->
                        Downloads.removeIds(context, ids)
                        com.opentune.data.Pills.done(
                            if (ids.size == 1) com.opentune.i18n.Tr.t("Removed 1 download") else com.opentune.i18n.Tr.f("Removed {0} downloads", ids.size),
                            context,
                        )
                    },
                    removeLabel = "Remove download",
                    offerDownload = false,
                )
            }) {
                com.opentune.ui.browse.ListPageWash()
                com.opentune.ui.browse.ListPageList(
                    state = listState,
                    band = band,
                    contentPadding = PaddingValues(bottom = contentPadding.calculateBottomPadding()),
                    modifier = Modifier.fillMaxSize(),
                    headerKey = "downloads-hero",
                    header = {
                        if (group != null) {
                            Column {
                                PageHeader(group.title, onBack = { opened = null })
                                val count = com.opentune.i18n.Tr.f("{0} songs", group.entries.size)
                                Text(
                                    listOfNotNull(group.artist, count).joinToString(" · "),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 20.dp),
                                )
                            }
                        } else {
                            Column {
                                val latest = (spoken ?: list).firstOrNull()?.song
                                com.opentune.ui.browse.ListHero(
                                    cover = { m ->
                                        Artwork(latest?.thumbnailUrl?.artworkAt(com.opentune.data.model.PLAYER_ART_PX), m, shape = androidx.compose.ui.graphics.RectangleShape)
                                    },
                                    footPadding = 18.dp,
                                    band = band,
                                    listState = listState,
                                ) {
                                    Text(
                                        com.opentune.ui.theme.tr("Downloads"),
                                        style = MaterialTheme.typography.displaySmall.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    if (list.isNotEmpty() && spoken == null) {
                                        Spacer(Modifier.height(6.dp))
                                        Text(
                                            com.opentune.i18n.Tr.f("{0} songs", list.size) + "  \u2022  " + formatTotalDuration(fileSeconds),
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Spacer(Modifier.height(18.dp))
                                        com.opentune.ui.browse.ListPlayRow(
                                            enabled = ready.isNotEmpty(),
                                            saved = false,
                                            onPlay = { actions.playAll(ready, 0, false, queueName) },
                                            onShuffle = { actions.playAll(ready, 0, true, queueName) },
                                            onSmartShuffle = { actions.smartShuffle(ready, queueName) },
                                            showPause = actions.queueSource == queueName && actions.currentVideoId != null && actions.isSounding,
                                            onToggle = if (actions.queueSource == queueName && actions.currentVideoId != null) actions.togglePlayPause else null,
                                            busy = actions.queueSource == queueName && actions.currentVideoId != null && actions.isPlaying && !actions.isSounding,
                                            onSave = null,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }
                        }
                    },
                ) {
                    if (group == null && spoken == null && list.isEmpty() && !(tab == DownloadsTab.PLAYLISTS && lists.isNotEmpty())) {
                        item {
                            if (wholeList.isNotEmpty()) MessageState(ImageVector.vectorResource(AppIcons.Download), "Explicit songs are hidden", Modifier.padding(top = 32.dp))
                            else MessageState(ImageVector.vectorResource(AppIcons.Download), "No downloads yet", Modifier.padding(top = 32.dp), message = "Pick Download from any song's menu to keep it for offline listening.")
                        }
                        return@ListPageList
                    }
                    when {
                        group != null -> Unit
                        tab == DownloadsTab.PLAYLISTS -> {
                            if (lists.isEmpty()) item {
                                MessageState(ImageVector.vectorResource(AppIcons.QueueMusic), "No playlists downloaded", Modifier.padding(top = 32.dp),
                                    message = "Download a playlist or album from its page, or more than five of its songs, and it shows here.")
                            }
                            items(lists, key = { "list:${it.first.id}" }) { (l, have) ->
                                PlaylistRow(
                                    l.thumbnailUrl, l.title,
                                    if (l.whole) com.opentune.i18n.Tr.f("{0} of {1} downloaded · plays offline", have, l.songIds.size)
                                    else com.opentune.i18n.Tr.f("{0} songs downloaded · plays offline", have),
                                    { onOpenList(l.id) }, Modifier.animateItem(),
                                )
                            }
                            return@ListPageList
                        }
                        tab == DownloadsTab.ARTISTS || tab == DownloadsTab.ALBUMS -> {
                            val groups = if (tab == DownloadsTab.ARTISTS) artists else albums
                            if (groups.isEmpty()) item {
                                MessageState(ImageVector.vectorResource(if (tab == DownloadsTab.ARTISTS) AppIcons.Person else AppIcons.Album),
                                    if (tab == DownloadsTab.ARTISTS) "No artists yet" else "No albums yet", Modifier.padding(top = 32.dp),
                                    message = "Songs saved with no album named don't show here; they're all under Songs.")
                            }
                            items(groups, key = { "${tab.name}:${it.key}" }) { g ->
                                val count = com.opentune.i18n.Tr.f("{0} songs", g.entries.size)
                                PlaylistRow(
                                    g.art, g.title,
                                    if (tab == DownloadsTab.ALBUMS) listOfNotNull(g.artist, count).joinToString(" · ") else count,
                                    {
                                        opened = g.key
                                        selection.clear()
                                    },
                                    Modifier.animateItem(),
                                    cover = if (tab == DownloadsTab.ARTISTS) ({
                                        Artwork(g.art?.artworkAt(CARD_ART_PX), Modifier.size(56.dp), androidx.compose.foundation.shape.CircleShape)
                                    }) else null,
                                )
                            }
                            return@ListPageList
                        }
                    }
                    if (group != null || spoken != null) item {
                        val books = tab == DownloadsTab.CHAPTERS && group == null
                        val progress by com.opentune.data.audiobooks.Audiobooks.progress.collectAsState()
                        // A book goes on where it was left: started again, its place would be lost.
                        val from = remember(chapters, progress, books) {
                            if (books) com.opentune.data.download.chapterToPlay(chapters.filter { it.state == DownloadState.DONE }) else 0
                        }
                        if (from != null) PlayButtons(
                            onPlay = { playFrom(from) },
                            onShuffle = if (books) null else ({ actions.playAll(ready, 0, true, queueName) }),
                            showPause = actions.queueSource == queueName && actions.currentVideoId != null && actions.isSounding,
                            // A chapter that has ended gives way to the one Play starts next.
                            onToggle = if (actions.queueSource == queueName && actions.currentVideoId != null &&
                                !(books && !actions.isPlaying && progress.values.any { it.chapterId == actions.currentVideoId && (it.finished || it.chapterEnded) })) actions.togglePlayPause else null,
                            busy = actions.queueSource == queueName && actions.currentVideoId != null && actions.isPlaying && !actions.isSounding,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                    itemsIndexed(shownFiltered, key = { _, e -> e.song.videoId }) { index, e ->
                        val song = e.song.toSong()
                        ReorderableItem(reorderableState, key = e.song.videoId) { isDragging ->
                            Row(
                                Modifier
                                    .background(if (isDragging) MaterialTheme.colorScheme.surfaceContainerHighest else androidx.compose.ui.graphics.Color.Transparent),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.weight(1f)) {
                                    SongListItem(
                                        song = if (e.state == DownloadState.FAILED) song.copy(durationText = "Failed · tap to retry") else song,
                                        onClick = {
                                            when (e.state) {
                                                DownloadState.DONE -> playFrom(ready.indexOfFirst { it.videoId == song.videoId }.coerceAtLeast(0))
                                                DownloadState.FAILED -> Downloads.retry(context, song.videoId)
                                                else -> Unit
                                            }
                                        },
                                        isCurrent = song.videoId == actions.currentVideoId,
                                        isPlaying = actions.isPlaying,
                                        onPlayNext = { actions.playNext(song) },
                                        onAddToQueue = { actions.addToQueue(song) },
                                        tag = if (e.state == DownloadState.DONE) ({ DownloadQualityTag(e) }) else null,
                                    )
                                }
                                if (group == null && spoken == null && reordering && shownSongs.size > 1) {
                                    Icon(
                                        ImageVector.vectorResource(AppIcons.DragHandle), null,
                                        Modifier.size(48.dp).longPressDraggableHandle().padding(12.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } }
    }
    // Opening a group or going back to its tab starts at the top.
    LaunchedEffect(group?.key) { listState.scrollToItem(0) }
}


@Composable
private fun DownloadsMoreSheet(songs: List<Song>, cover: String?, actions: SongActions, reordering: Boolean, onReordering: ((Boolean) -> Unit)?, onDismiss: () -> Unit) {
    com.opentune.ui.components.FloatingCard(
        onDismiss = onDismiss,
        contentPadding = PaddingValues(0.dp),
        expandable = true,
        startExpanded = false,
        fullFraction = 1f,
        header = {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Artwork(cover?.artworkAt(CARD_ART_PX), Modifier.size(56.dp))
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(com.opentune.ui.theme.tr("Downloads"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(com.opentune.ui.share.ListShare.countLine(songs.size), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            }
            androidx.compose.material3.HorizontalDivider(Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
        },
    ) {
        val card = com.opentune.ui.components.LocalFloatingCard.current
        val close: () -> Unit = { card?.close() ?: onDismiss() }
        Column {
            com.opentune.ui.components.MenuRow(ImageVector.vectorResource(AppIcons.PlaylistPlay), "Play next") { close(); songs.asReversed().forEach(actions.playNext) }
            com.opentune.ui.components.MenuRow(ImageVector.vectorResource(AppIcons.QueueMusic), "Add to queue") { close(); songs.forEach(actions.addToQueue) }
            // Books and episodes keep their own order.
            if (onReordering != null) com.opentune.ui.components.MenuRow(
                ImageVector.vectorResource(AppIcons.DragHandle),
                if (reordering) "Done reordering" else "Reorder songs",
            ) { onReordering(!reordering); close() }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/**
 * A downloaded song's quality as a small label: Hi-Res Lossless, Lossless or Dolby in the
 * accent colour, with the lossless wave or Dolby's logo, a lossy file's tier quietly in outline.
 */
@Composable
internal fun DownloadQualityTag(entry: com.opentune.data.download.DownloadEntry) {
    val tier = remember(entry.codec, entry.path, entry.bits, entry.sampleRate, entry.bytes, entry.source) {
        val duration = entry.song.durationText?.split(':')?.mapNotNull { it.trim().toLongOrNull() }
            ?.takeIf { it.isNotEmpty() }?.fold(0L) { acc, part -> acc * 60 + part }?.times(1000) ?: 0L
        com.opentune.data.download.DownloadedCopy.tier(entry, duration)
    }
    val colors = MaterialTheme.colorScheme
    val best = tier == com.opentune.data.download.DownloadedCopy.Tier.HI_RES || tier == com.opentune.data.download.DownloadedCopy.Tier.LOSSLESS || tier == com.opentune.data.download.DownloadedCopy.Tier.DOLBY || tier == com.opentune.data.download.DownloadedCopy.Tier.DOLBY_ATMOS
    val shape = RoundedCornerShape(5.dp)
    Row(
        Modifier
            .then(if (best) Modifier.background(colors.primary.copy(alpha = 0.14f), shape) else Modifier.border(1.dp, colors.outlineVariant, shape))
            .padding(horizontal = 5.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val dolby = tier == com.opentune.data.download.DownloadedCopy.Tier.DOLBY || tier == com.opentune.data.download.DownloadedCopy.Tier.DOLBY_ATMOS
        if (dolby || tier == com.opentune.data.download.DownloadedCopy.Tier.HI_RES || tier == com.opentune.data.download.DownloadedCopy.Tier.LOSSLESS) {
            // Dolby's own logo for a Dolby file, the lossless wave for a lossless one.
            if (dolby) Icon(
                ImageVector.vectorResource(AppIcons.Dolby), null,
                Modifier.size(14.dp).padding(end = 1.dp), tint = colors.primary,
            ) else Icon(
                androidx.compose.ui.res.painterResource(com.opentune.R.drawable.lossless_mark), null,
                Modifier.size(width = 15.dp, height = 9.dp), tint = colors.primary,
            )
            Spacer(Modifier.width(2.dp))
        }
        Text(
            tier.label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = if (best) colors.primary else colors.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

private enum class DownloadsTab(val label: String) {
    SONGS("Songs"), ARTISTS("Artists"), ALBUMS("Albums"), PLAYLISTS("Playlists"), EPISODES("Podcasts"), CHAPTERS("Audiobooks"),
}

/**
 * The playlist pages' top bar: transparent over a page's hero, then solid —
 * status bar included — once [solid] says the hero has scrolled away. One
 * small box fading between two colours, so it costs nothing per frame.
 */
@Composable
fun TopNavBar(
    title: String,
    solid: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {},
) {
    // Once the hero has scrolled away the bar frosts in: the songs under it blur and take the
    // page's colour, and the frost thins out over a short tail below the bar rather than
    // ending at a hard line. Where blur is off, a near-solid wash of the page colour instead.
    val frost by androidx.compose.animation.core.animateFloatAsState(if (solid) 1f else 0f, androidx.compose.animation.core.tween(240), label = "topNavFrost")
    val haze = com.opentune.ui.components.LocalHazeState.current
    val page = MaterialTheme.colorScheme.background
    // The bar's frost answers to the Frosted top edge setting, like the
    // strip at the root does: with it off, the bar is the plain page
    // colour and nothing blurs under it.
    val edgeFrost = AppSettings.ui.collectAsState().value.frostedTopEdge
    val density = androidx.compose.ui.platform.LocalDensity.current.density
    var tall by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val below = LocalNavFrostBelow.current
    val bleed = com.opentune.ui.LocalPageBleed.current
    // On a washed page the frost paints the page's own wash (see
    // LocalPageWash), mapped to the screen's height so its colours line
    // up with the backdrop's at every point; a flat colour never could.
    val wash = com.opentune.ui.components.LocalPageWash.current
    val screenHeight = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * density
    Box(modifier.fillMaxWidth()) {
        if (frost > 0f) {
            Box(
                Modifier
                    .matchParentSize()
                    // Across the window on a wide one, as the page under it is: the back
                    // button and title below stay where they are.
                    .pageBleed()
                    .layout { measurable, constraints ->
                        // Drawn taller than the bar by the tail, and by whatever sits under it as part
                        // of it (a list's search field); the bar's own size is unchanged.
                        val h = constraints.maxHeight + below.roundToPx() + NAV_FROST_TAIL.roundToPx()
                        val p = measurable.measure(constraints.copy(minHeight = h, maxHeight = h))
                        layout(constraints.maxWidth, constraints.maxHeight) { p.place(0, 0) }
                    }
                    .onSizeChanged { tall = it.height }
                    .then(
                        if (!edgeFrost) {
                            // No blur at all: the page colour, solid over the bar
                            // itself and easing out over the tail below it.
                            if (wash == null) {
                                Modifier.graphicsLayer { alpha = frost }.drawBehind {
                                    val solidTo = ((size.height - (below.value + NAV_FROST_TAIL.value) * density) / size.height).coerceIn(0f, 1f)
                                    drawRect(Brush.verticalGradient(0f to page, solidTo to page, 1f to page.copy(alpha = 0f)))
                                }
                            } else {
                                // The wash, masked out over the tail in an offscreen
                                // layer (the cover fades' own technique): an erase
                                // blend in the open would eat through the page
                                // under the bar once the frost sits at full alpha.
                                Modifier.graphicsLayer { alpha = frost; compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }.drawWithContent {
                                    drawContent()
                                    val solidTo = ((size.height - (below.value + NAV_FROST_TAIL.value) * density) / size.height).coerceIn(0f, 1f)
                                    drawPageWash(wash, screenHeight, 1f, bleed)
                                    drawRect(Brush.verticalGradient(0f to Color.Black, solidTo to Color.Black, 1f to Color.Transparent), blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
                                }
                            }
                        } else if (haze == null) {
                            if (wash == null) {
                                Modifier.graphicsLayer { alpha = frost }.drawBehind {
                                    drawRect(Brush.verticalGradient(0f to page.copy(alpha = 0.95f), 0.72f to page.copy(alpha = 0.88f), 1f to page.copy(alpha = 0f)))
                                }
                            } else {
                                Modifier.graphicsLayer { alpha = frost; compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }.drawWithContent {
                                    drawContent()
                                    drawPageWash(wash, screenHeight, 0.95f, bleed)
                                    drawRect(Brush.verticalGradient(0f to Color.Black, 0.72f to Color.Black.copy(alpha = 0.926f), 1f to Color.Transparent), blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
                                }
                            }
                        } else {
                            Modifier.hazeEffect(haze) {
                                alpha = frost
                                // The blur already samples the real backdrop; over a
                                // wash the tint only veils it, kept thin so the
                                // backdrop's own colours stay in charge.
                                backgroundColor = wash?.tint ?: page
                                tints = listOf(dev.chrisbanes.haze.HazeTint((wash?.tint ?: page).copy(alpha = if (wash == null) 0.5f else 0.22f)))
                                blurRadius = 28.dp
                                noiseFactor = 0.03f
                                progressive = dev.chrisbanes.haze.HazeProgressive.verticalGradient(
                                    easing = androidx.compose.animation.core.EaseIn,
                                    startY = tall - NAV_FROST_TAIL.value * density * 1.6f,
                                    startIntensity = 1f,
                                    endY = tall.toFloat(),
                                    endIntensity = 0f,
                                )
                            }
                        },
                    ),
            )
        }
        Column(Modifier.fillMaxWidth()) {
            Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars))
            Row(
                Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(48.dp)
                        .then(if (solid) Modifier else Modifier.glass(androidx.compose.foundation.shape.CircleShape))
                        .clickable(onClickLabel = "Back", onClick = onBack),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(ImageVector.vectorResource(AppIcons.ArrowBack), "Back", tint = MaterialTheme.colorScheme.onSurface)
                }
                if (solid) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                actions()
            }
        }
    }
}

/**
 * A page's wash painted in a top bar's frost: the same gradient and glow
 * the page draws behind itself, mapped to the screen's height so the
 * colours line up with the backdrop at every point, at [alpha]. The
 * caller masks it out over the frost's tail.
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawPageWash(
    wash: com.opentune.ui.components.PageWash,
    screenHeight: Float,
    alpha: Float,
    bleed: com.opentune.ui.PageBleed?,
) {
    // Placed by the page's own box, as the page's wash places its glow (see coverWash).
    val (left, width) = pageBox(bleed)
    drawRect(Brush.verticalGradient(*com.opentune.ui.browse.pageWashStops(wash.tint, wash.base), startY = 0f, endY = screenHeight), alpha = alpha)
    drawRect(
        Brush.radialGradient(
            listOf(wash.glow.copy(alpha = 0.65f), Color.Transparent),
            center = androidx.compose.ui.geometry.Offset(left + width * 0.9f, screenHeight * 0.3f),
            radius = maxOf(width, screenHeight * 0.7f).coerceAtLeast(1f),
        ),
        alpha = alpha,
    )
}

/** How far a top bar's frost reaches below it, thinning out. */
private val NAV_FROST_TAIL = 22.dp

/**
 * How far below the top bar its frost reaches before its soft tail: the height of what sits
 * under the bar as part of it, a list's search field. One frost for both, so the field doesn't
 * sit on a band of its own colour with a hard line where the bar's frost ends.
 */
internal val LocalNavFrostBelow = androidx.compose.runtime.compositionLocalOf { 0.dp }

/** Songs liked in the app (and on YouTube Music, when signed in). */
@Composable
fun LikedScreen(contentPadding: PaddingValues, actions: SongActions, onBack: () -> Unit) {
    val liked by LibraryStore.liked.collectAsState()
    val storeReady by LibraryStore.ready.collectAsState()
    val signedIn by AccountStore.signedIn.collectAsState()
    LaunchedEffect(signedIn) { if (signedIn) LikedSync.sync() }
    val hideExplicit = AppSettings.library.collectAsState().value.hideExplicit
    val songs = remember(liked, hideExplicit) { com.opentune.data.ContentFilter.allowed(liked.map { it.toSong() }, hideExplicit) }
    // The library's whole length, from the same durations the rows show.
    val totalSeconds = remember(songs) {
        songs.sumOf { song ->
            val parts = song.durationText?.split(':')?.mapNotNull { it.trim().toLongOrNull() } ?: return@sumOf 0L
            when (parts.size) {
                1 -> parts[0]
                2 -> parts[0] * 60 + parts[1]
                3 -> parts[0] * 3_600 + parts[1] * 60 + parts[2]
                else -> 0L
            }
        }
    }
    // The library is revealed a page at a time: with a thousand songs, laying
    // out every row up front is what makes the page stutter. A loader at the
    // end of what's shown brings in the next page, then moves down with it.
    // Not keyed on the library: a sync landing mid-scroll re-emits it, and
    // resetting the count there would collapse the list back to one page.
    var shownCount by remember { androidx.compose.runtime.mutableIntStateOf(PAGE_SIZE) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val band = com.opentune.ui.components.rememberRubberBand()
    // The top bar turns solid once the hero's title zone has scrolled under it:
    // a derived flag, so it costs a recomposition only when it flips.
    val density = androidx.compose.ui.platform.LocalDensity.current
    val heroHeightPx = with(density) { com.opentune.ui.browse.collectionHeroHeight().toPx() }
    val barHeightPx = with(density) { 56.dp.toPx() }
    // Keyed on the sizes, so turning the phone works the threshold out again.
    val barSolid by remember(heroHeightPx, barHeightPx) {
        androidx.compose.runtime.derivedStateOf {
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > heroHeightPx - barHeightPx
        }
    }
    val selection = com.opentune.ui.components.rememberSongSelection()
    val context = LocalContext.current
    // Looking through the library, its order, and the page's own menu, as the
    // playlist pages have them.
    val search = remember { com.opentune.ui.browse.PlaylistSearch() }
    val searching = search.open
    val query = search.query
    var order by com.opentune.ui.browse.rememberListOrder("liked", com.opentune.ui.browse.ListOrder.RECENT)
    var sortOpen by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }
    LaunchedEffect(searching, query) {
        if (searching) listState.scrollToItem(0)
    }
    val years = com.opentune.ui.browse.rememberReleaseYears(order, songs)
    val shown = remember(songs, query, order, years.takeIf { order == com.opentune.ui.browse.ListOrder.RELEASE }) {
        val q = query.trim()
        val found = if (q.isEmpty()) songs else songs.filter { it.title.contains(q, true) || it.artist.contains(q, true) }
        when (order) {
            com.opentune.ui.browse.ListOrder.DEFAULT -> found
            // Liked is kept newest like first already.
            com.opentune.ui.browse.ListOrder.RECENT -> found
            com.opentune.ui.browse.ListOrder.A_TO_Z -> found.sortedBy { it.title.lowercase() }
            com.opentune.ui.browse.ListOrder.Z_TO_A -> found.sortedByDescending { it.title.lowercase() }
            else -> order.grouped(found, years) { it }
        }
    }
    val selectionRows = remember(shown) { shown.map { it.videoId to it } }

    // The page's background as Settings ask for it: from the newest liked song's cover when the
    // Liked cover setting is on, or Liked Music's own purple.
    // With the setting off it is coloured from the heart cover's own purple, as the cover is.
    val likedCoverUrl = if (AppSettings.ui.collectAsState().value.likedCoverFromLatest) {
        songs.firstOrNull()?.thumbnailUrl?.takeIf { it.isNotBlank() }
    } else {
        null
    }
    androidx.compose.runtime.CompositionLocalProvider(LocalDownloadList provides remember(songs, likedCoverUrl) { DownloadedListInfo("liked", com.opentune.i18n.Tr.t("Liked Music"), "", likedCoverUrl ?: songs.firstOrNull()?.thumbnailUrl, songs.map { it.videoId }) }) {
        com.opentune.ui.browse.ListPageTint(coverUrl = likedCoverUrl, seed = LIKED_SEED) {
            // The page's menu is composed inside the tint, so its sheet wears the page's colours.
            if (moreOpen) LikedMoreSheet(songs, actions) { moreOpen = false }
            // The page's wash is recorded for the glass buttons in its header.
            androidx.compose.runtime.CompositionLocalProvider(com.opentune.ui.components.LocalSongSelection provides selection) { com.opentune.ui.components.PageBackdropScope {
                com.opentune.ui.components.GlassPage(Modifier.fillMaxSize().dismissPlaylistSearch(search), overlay = {
                    com.opentune.ui.browse.PlaylistSearchHeader(search) {
                        val returning = com.opentune.ui.browse.rememberSearchReturn(search, listState) { i, o -> i > 0 || o > heroHeightPx - barHeightPx }
                        val topSolid = searching || barSolid || returning
                        TopNavBar("Liked Music", topSolid, onBack) {
                            Row(Modifier.height(48.dp).then(if (topSolid) Modifier else Modifier.glass(androidx.compose.foundation.shape.CircleShape)).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { if (searching) search.close() else search.open = true }) {
                                    Icon(if (searching) ImageVector.vectorResource(AppIcons.Close) else ImageVector.vectorResource(AppIcons.Search), "Search this list")
                                }
                                Box {
                                    IconButton(onClick = { sortOpen = true }) { Icon(ImageVector.vectorResource(AppIcons.Sort), "Sort") }
                                    com.opentune.ui.browse.ListSortMenu(sortOpen, order, orderKey = "liked", onPick = { order = it; sortOpen = false }, onDismiss = { sortOpen = false })
                                }
                                IconButton(onClick = { moreOpen = true }) { Icon(ImageVector.vectorResource(AppIcons.MoreHoriz), "More") }
                            }
                        }
                    }
                    com.opentune.ui.components.SongSelectionBar(
                        selection,
                        rows = selectionRows,
                        onAddToQueue = { picked -> picked.forEach(actions.addToQueue) },
                        modifier = Modifier.align(Alignment.TopCenter),
                        onRemove = { keys ->
                            val gone = songs.filter { it.videoId in keys }
                            LibraryStore.setLiked(gone, false)
                            com.opentune.data.Pills.done(com.opentune.i18n.Tr.f("Removed {0} from Liked", gone.size), context)
                        },
                        removeLabel = "Unlike",
                    )
                }) {
                    // The cover's blur and fade behind the songs, when Settings ask for the cover-coloured page.
                    com.opentune.ui.browse.ListPageWash()
                    // The hero runs to the very top of the screen, so the list keeps only the
                    // bottom inset (room for the dock); the hero carries its own top shade.
                    com.opentune.ui.browse.ListPageList(
                        state = listState,
                        band = band,
                        contentPadding = PaddingValues(bottom = contentPadding.calculateBottomPadding()),
                        modifier = Modifier.fillMaxSize().playlistSearchResults(search),
                        searching = searching,
                        headerKey = "liked-hero",
                        header = if (!storeReady) ({ LikedSkeleton(band, listState) }) else ({
                            LikedHero(
                                songs.firstOrNull(), songs.size, totalSeconds,
                                onPlay = { actions.playAll(shown, 0, false, "Liked Music") },
                                onShuffle = { actions.playAll(shown, 0, true, "Liked Music") },
                                onSmartShuffle = { actions.smartShuffle(shown, "Liked Music") },
                                showPause = actions.queueSource == "Liked Music" && actions.currentVideoId != null && actions.isSounding,
                                onToggle = if (actions.queueSource == "Liked Music" && actions.currentVideoId != null) actions.togglePlayPause else null,
                                busy = actions.queueSource == "Liked Music" && actions.currentVideoId != null && actions.isPlaying && !actions.isSounding,
                                band = band,
                                listState = listState,
                            )
                        }),
                    ) {
                        if (!storeReady) {
                            items(8) { com.opentune.ui.components.SongRowPlaceholder() }
                            return@ListPageList
                        }
                        if (songs.isEmpty()) {
                            item {
                                if (liked.isNotEmpty()) MessageState(ImageVector.vectorResource(AppIcons.Favorite), "Explicit songs are hidden", Modifier.padding(top = 32.dp))
                                else MessageState(ImageVector.vectorResource(AppIcons.Favorite), "No liked songs", Modifier.padding(top = 32.dp), message = "Tap the heart in the player, or Like in a song's menu.")
                            }
                            return@ListPageList
                        }
                        if (shown.isEmpty()) item { Text(com.opentune.ui.theme.tr("No matching songs"), Modifier.padding(24.dp)) }
                        itemsIndexed(shown.take(shownCount), key = { _, s -> s.videoId }) { i, song ->
                            SongListItem(
                                song = song,
                                onClick = { actions.playAll(shown, i, false, "Liked Music") },
                                modifier = Modifier.animateItem(),
                                isCurrent = song.videoId == actions.currentVideoId,
                                isPlaying = actions.isPlaying,
                                onPlayNext = { actions.playNext(song) },
                                onAddToQueue = { actions.addToQueue(song) },
                            )
                        }
                        if (shownCount < shown.size) {
                            item(key = "liked-more") {
                                // Reached the end of what's shown: the app's loader turns
                                // for a beat, the next page lands, and the loader moves
                                // down with the end (or is gone, on the last page).
                                LaunchedEffect(shownCount) {
                                    kotlinx.coroutines.delay(700)
                                    shownCount = minOf(shownCount + PAGE_SIZE, shown.size)
                                }
                                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                                    com.opentune.ui.theme.AppLoading()
                                }
                            }
                        }
                    }
                }
            } }
        }
    }
}

/**
 * The Liked page's own menu, as a playlist page's menu: the cover and the
 * name, then what can be done with the whole library.
 */
@Composable
private fun LikedMoreSheet(
    songs: List<Song>,
    actions: SongActions,
    onDismiss: () -> Unit,
) {
    val fromList = com.opentune.ui.library.LocalDownloadList.current
    val context = LocalContext.current
    com.opentune.ui.components.FloatingCard(
        onDismiss = onDismiss,
        contentPadding = PaddingValues(0.dp),
        expandable = true,
        startExpanded = false,
        fullFraction = 1f,
        header = {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                com.opentune.ui.components.LikedPlaylistCover(Modifier.size(56.dp))
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text("Liked Music", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(com.opentune.ui.share.ListShare.countLine(songs.size), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            }
            androidx.compose.material3.HorizontalDivider(Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
        },
    ) {
        val card = com.opentune.ui.components.LocalFloatingCard.current
        val close: () -> Unit = { card?.close() ?: onDismiss() }
        Column {
            com.opentune.ui.components.MenuRow(ImageVector.vectorResource(AppIcons.PlaylistPlay), "Play next") {
                close()
                songs.asReversed().forEach(actions.playNext)
            }
            com.opentune.ui.components.MenuRow(ImageVector.vectorResource(AppIcons.QueueMusic), "Add to queue") {
                close()
                songs.forEach(actions.addToQueue)
            }
            com.opentune.ui.components.MenuRow(ImageVector.vectorResource(AppIcons.Download), "Download all") {
                close()
                com.opentune.data.tips.Tips.done(com.opentune.data.tips.Tip.DOWNLOAD)
                com.opentune.data.download.Downloads.enqueueAll(context, songs)
                fromList?.keepWhole(songs)
                com.opentune.data.Pills.done(com.opentune.i18n.Tr.f("Downloading {0} songs", songs.size), context)
            }
            com.opentune.ui.components.MenuRow(ImageVector.vectorResource(AppIcons.Share), "Share") {
                close()
                com.opentune.ui.share.ListShare.shareLocal(context, "Liked Music", songs)
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/**
 * The Liked page while the stored library is still being read: the hero's
 * shape as a skeleton - the cover across the whole top, fading at its foot,
 * with the title, the counts and the two buttons as bars over the fade.
 */
@Composable
private fun LikedSkeleton(band: com.opentune.ui.components.RubberBandOverscroll? = null, listState: androidx.compose.foundation.lazy.LazyListState? = null) {
    com.opentune.ui.browse.ListHero(cover = { m -> com.opentune.ui.components.Placeholder(m, androidx.compose.ui.graphics.RectangleShape) }, band = band, listState = listState) {
        run {
            com.opentune.ui.components.Placeholder(Modifier.width(200.dp).height(26.dp))
            com.opentune.ui.components.Placeholder(Modifier.padding(top = 10.dp).width(140.dp).height(16.dp))
            Row(Modifier.fillMaxWidth().padding(top = 20.dp), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                com.opentune.ui.components.Placeholder(Modifier.weight(1f).height(52.dp), CircleShape)
                com.opentune.ui.components.Placeholder(Modifier.weight(1f).height(52.dp), CircleShape)
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

/** How many liked songs the page lays out at a time; see LikedScreen. */
private const val PAGE_SIZE = 50

/**
 * The Liked page's hero: its cover is Liked Music's own (the thumb on its
 * purple-pink gradient), or the newest liked song's artwork when Settings ask
 * for it, full-bleed or framed as Settings ask, with the title and the
 * library's size and the play buttons.
 */
@Composable
private fun LikedHero(
    latest: Song?, count: Int, totalSeconds: Long,
    onPlay: () -> Unit, onShuffle: () -> Unit, onSmartShuffle: () -> Unit,
    showPause: Boolean = false, onToggle: (() -> Unit)? = null,
    busy: Boolean = false,
    band: com.opentune.ui.components.RubberBandOverscroll? = null,
    listState: androidx.compose.foundation.lazy.LazyListState? = null,
) {
    // The newest song's art when Settings ask for it and there is one;
    // otherwise Liked Music's own heart cover, as on YouTube Music.
    val fromLatest = AppSettings.ui.collectAsState().value.likedCoverFromLatest
    val latestUrl = latest?.thumbnailUrl?.takeIf { it.isNotBlank() }
    com.opentune.ui.browse.ListHero(
        cover = { m ->
            if (fromLatest && latestUrl != null) Artwork(latestUrl.artworkAt(com.opentune.data.model.PLAYER_ART_PX), m, shape = androidx.compose.ui.graphics.RectangleShape)
            else com.opentune.ui.components.LikedPlaylistCover(m, androidx.compose.ui.graphics.RectangleShape)
        },
        footPadding = 18.dp,
        band = band,
        listState = listState,
    ) {
        run {
            Text(
                "Liked Music",
                style = MaterialTheme.typography.displaySmall.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (count > 0) {
                Spacer(Modifier.height(6.dp))
                Text(
                    com.opentune.i18n.Tr.f("{0} songs", count) + "  \u2022  " + formatTotalDuration(totalSeconds),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(18.dp))
                com.opentune.ui.browse.ListPlayRow(
                    enabled = true,
                    saved = false,
                    onPlay = onPlay,
                    onShuffle = onShuffle,
                    onSmartShuffle = onSmartShuffle,
                    showPause = showPause,
                    onToggle = onToggle,
                    busy = busy,
                    onSave = null,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/** A library's whole length the way playlist pages show it: "3d 4h 12m", "4h 12m", "12m". */
private fun formatTotalDuration(totalSeconds: Long): String {
    val days = totalSeconds / 86_400
    val hours = totalSeconds % 86_400 / 3_600
    val minutes = totalSeconds % 3_600 / 60
    return when {
        days > 0 -> "${days}d ${hours}h ${minutes}m"
        hours > 0 -> "${hours}h ${minutes}m"
        else -> "${minutes}m"
    }
}

/**
 * A playlist's hero, in the Liked page's shape: the cover across the whole
 * top, the name and counts over its fade, then every action the page has —
 * the play row, the tools and the status line — inside it.
 */
@Composable
private fun PlaylistHero(
    name: String,
    source: String,
    meta: String,
    coverUrl: String?,
    songs: List<Song>,
    buttons: @Composable () -> Unit,
    tools: @Composable (Modifier) -> Unit,
    status: (@Composable () -> Unit)?,
    band: com.opentune.ui.components.RubberBandOverscroll? = null,
    listState: androidx.compose.foundation.lazy.LazyListState? = null,
) {
    com.opentune.ui.browse.ListHero(
        cover = { m ->
            if (coverUrl != null) Artwork(coverUrl.artworkAt(com.opentune.data.model.PLAYER_ART_PX), m, shape = androidx.compose.ui.graphics.RectangleShape)
            else com.opentune.ui.components.PlaylistCover(name, songs.map { it.thumbnailUrl }, m, androidx.compose.ui.graphics.RectangleShape, named = false)
        },
        band = band,
        listState = listState,
    ) {
        run {
            Text(name, style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface, textAlign = com.opentune.ui.browse.LocalHeroTextAlign.current, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (source.isNotBlank()) Text(source, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = com.opentune.ui.browse.LocalHeroTextAlign.current, modifier = Modifier.padding(top = 4.dp))
            Text(meta, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = com.opentune.ui.browse.LocalHeroTextAlign.current, modifier = Modifier.padding(top = 6.dp))
            Spacer(Modifier.height(20.dp))
            buttons()
            tools(Modifier.fillMaxWidth().padding(top = 12.dp))
            if (status != null) {
                Spacer(Modifier.height(10.dp))
                status()
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

/**
 * A playlist made in the app: play, rename, delete, remove songs. Signed in,
 * it can also be saved to YouTube Music, after which it's kept in step there
 * and has a privacy and a link to share.
 */
@Composable
fun LocalPlaylistScreen(id: String, contentPadding: PaddingValues, actions: SongActions, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val playlists by LibraryStore.playlists.collectAsState()
    val signedIn by AccountStore.signedIn.collectAsState()
    val pending by PlaylistSync.pending.collectAsState()
    val playlist = playlists.firstOrNull { it.id == id }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var savingOnline by remember { mutableStateOf(false) }
    var choosingPrivacy by remember { mutableStateOf(false) }
    var privateShare by remember { mutableStateOf(false) }
    if (adding && playlist != null && playlist.spotifyId == null) AddSongsSheet(id, onDismiss = { adding = false })
    // Changes made on YouTube Music since, once this page's own have gone.
    val remoteId = playlist?.remoteId
    LaunchedEffect(id, signedIn, remoteId) {
        if (signedIn && remoteId != null) PlaylistSync.refresh(id)
    }
    if (playlist == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    // Tagged with the playlist, so smart shuffle can offer to keep a song it mixed in.
    // Every song, in the playlist's own places, which removing goes by; [songs] are those not hidden.
    val everySong = remember(playlist) { playlist.songs.map { it.toSong().copy(playbackSourceId = playlist.id) } }
    val hideExplicit = AppSettings.library.collectAsState().value.hideExplicit
    val songs = remember(everySong, hideExplicit) { com.opentune.data.ContentFilter.allowed(everySong, hideExplicit) }
    // The rows' keys, worked out once per change of the list rather than on every pass over it.
    val songRowKeys = remember(everySong) { songKeys(everySong) }
    val search = remember(id) { com.opentune.ui.browse.PlaylistSearch() }
    val query = search.query
    val searching = search.open
    // Each list keeps the order it was left in. Until then one linked to YouTube Music opens in
    // the order it has there, and one of the phone's own newest first.
    val orderKey = remoteId?.let { com.opentune.ui.browse.collectionOrderKey(it) } ?: "playlist:$id"
    var order by com.opentune.ui.browse.rememberListOrder(
        orderKey,
        if (remoteId != null) com.opentune.ui.browse.ListOrder.DEFAULT else com.opentune.ui.browse.ListOrder.RECENT,
        olderKey = "playlist:$id",
    )
    var sortOpen by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val band = com.opentune.ui.components.rememberRubberBand()
    LaunchedEffect(searching, query) {
        if (searching) listState.scrollToItem(0)
    }
    val years = com.opentune.ui.browse.rememberReleaseYears(order, songs)
    val matching = remember(everySong, query, order, hideExplicit, years.takeIf { order == com.opentune.ui.browse.ListOrder.RELEASE }) {
        val found = everySong.indices.filterNot { hideExplicit && everySong[it].isExplicit == true }
            .filter { everySong[it].title.contains(query.trim(), true) || everySong[it].artist.contains(query.trim(), true) }
        when (order) {
            com.opentune.ui.browse.ListOrder.DEFAULT -> found
            // A Spotify list's songs carry when they were added there: newest first by that stamp.
            // A local playlist's songs join at the end: newest first is the list from the bottom up.
            com.opentune.ui.browse.ListOrder.RECENT ->
                if (playlist.spotifyId != null) found.sortedByDescending { playlist.songs[it].addedAt }
                else found.asReversed()
            com.opentune.ui.browse.ListOrder.A_TO_Z -> found.sortedBy { everySong[it].title.lowercase() }
            com.opentune.ui.browse.ListOrder.Z_TO_A -> found.sortedByDescending { everySong[it].title.lowercase() }
            else -> order.grouped(found, years) { everySong[it] }
        }
    }
    val shown = matching.map(everySong::get)
    val online = signedIn && playlist.synced
    if (renaming) NameDialog("Rename playlist", playlist.name, onDismiss = { renaming = false }) { LibraryStore.renamePlaylist(id, it); renaming = false }
    if (deleting) {
        // Signed out, the copy on YouTube Music can't be reached, so it's left as it is.
        val linked = signedIn && remoteId != null
        var everywhere by remember { mutableStateOf(false) }
        FloatingDialog(
            onDismissRequest = { deleting = false },
            title = { Text(com.opentune.i18n.Tr.f("Delete \"{0}\"?", playlist.name)) },
            text = {
                Column {
                    Text("The songs stay where they are; only this list goes.")
                    if (linked) {
                        Row(
                            Modifier.fillMaxWidth().padding(top = 12.dp).clip(MaterialTheme.shapes.medium).clickable { everywhere = !everywhere }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Also delete it on YouTube Music", color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                            com.opentune.ui.components.AppSwitch(everywhere, { everywhere = it })
                        }
                    }
                }
            },
            confirmButton = { SheetButton("Delete", tone = SheetTone.Danger, onClick = { deleting = false; LibraryStore.deletePlaylist(id, alsoOnAccount = linked && everywhere) }) },
            dismissButton = { SheetButton("Cancel", onClick = { deleting = false }, closes = true) },
        )
    }
    if (savingOnline) SaveToAccountDialog(playlist.name, onDismiss = { savingOnline = false }) { privacy ->
        savingOnline = false
        LibraryStore.saveToAccount(id, privacy)
    }
    if (choosingPrivacy) PrivacySheet(playlist.privacy, { LibraryStore.setPlaylistPrivacy(id, it) }, onDismiss = { choosingPrivacy = false })
    if (privateShare && remoteId != null) PrivateShareDialog(
        onMakePublic = {
            privateShare = false
            LibraryStore.setPlaylistPrivacy(id, PlaylistPrivacy.PUBLIC)
            com.opentune.ui.share.ListShare.sharePlaylist(context, playlist.name, remoteId, com.opentune.ui.share.ListShare.coversFor(null, songs), com.opentune.ui.share.ListShare.countLine(songs.size))
        },
        onShareAnyway = {
            privateShare = false
            com.opentune.ui.share.ListShare.sharePlaylist(context, playlist.name, remoteId, com.opentune.ui.share.ListShare.coversFor(null, songs), com.opentune.ui.share.ListShare.countLine(songs.size))
        },
        onDismiss = { privateShare = false },
    )
    // From Spotify, its Spotify link; on YouTube Music, that link; otherwise (or signed out, or not made there yet) the songs themselves.
    val share: () -> Unit = {
        val spotifyId = playlist.spotifyId
        when {
            spotifyId != null -> com.opentune.ui.share.ListShare.shareSpotify(context, playlist.name, spotifyId,
                com.opentune.ui.share.ListShare.coversFor(playlist.coverUrl, songs), com.opentune.ui.share.ListShare.countLine(songs.size))
            !signedIn || remoteId == null -> com.opentune.ui.share.ListShare.shareLocal(context, playlist.name, songs)
            playlist.privacy?.linkWorks == true -> com.opentune.ui.share.ListShare.sharePlaylist(context, playlist.name, remoteId, com.opentune.ui.share.ListShare.coversFor(null, songs), com.opentune.ui.share.ListShare.countLine(songs.size))
            else -> privateShare = true
        }
    }
    val tools: @Composable (Modifier) -> Unit = { modifier ->
        ListTools(
            songs,
            onAddSongs = if (playlist.spotifyId == null) ({ adding = true }) else null,
            onShare = null,
            modifier = modifier,
            showDownload = false,
            privacy = playlist.privacy,
            onPrivacy = null,
        )
    }

    // Where the playlist stands with YouTube Music, under its cover.
    val status: (@Composable () -> Unit)? = when {
        // A copy of a Spotify playlist: it follows Spotify, not YouTube Music.
        playlist.spotifyId != null -> ({
            Row(verticalAlignment = Alignment.CenterVertically) {
                SourceTag("Spotify", Modifier.padding(end = 8.dp))
                Text(
                    "Kept in step with your Spotify library",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        })
        !signedIn -> null
        !playlist.synced -> ({
            TextButton(onClick = { savingOnline = true }) {
                Icon(ImageVector.vectorResource(AppIcons.CloudUpload), null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Save to YouTube Music")
            }
        })
        else -> ({
            val waiting = pending.count { it.playlist == id }
            Text(
                when {
                    pending.any { it.playlist == id && it.kind == com.opentune.data.library.PlaylistEdit.Kind.CREATE } -> "Saving to YouTube Music…"
                    waiting > 0 -> com.opentune.i18n.Tr.f("On YouTube Music · {0} to send", if (waiting == 1) "1 change" else "$waiting changes")
                    else -> "On YouTube Music"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        })
    }
    // Songs picked together (long press, then Select): the bar over the top acts on them.
    val selection = com.opentune.ui.components.rememberSongSelection()
    // The Liked cover setting covers Spotify's Liked Songs too: with it on, the page is
    // covered by the newest song added there (the latest added stamp), not Spotify's heart cover.
    val pageCoverUrl = if (playlist.spotifyId == com.opentune.data.spotify.SpotifyLibrary.LIKED_ID && AppSettings.ui.collectAsState().value.likedCoverFromLatest) {
        playlist.songs.maxByOrNull { it.addedAt }?.thumbnailUrl?.takeIf { it.isNotBlank() } ?: playlist.coverUrl
    } else {
        playlist.coverUrl
    }
    // The page's background as Settings ask for it, from the playlist's cover or its first song's.
    // Songs downloaded from this playlist are kept under it in Downloads (whole, or past five one by one).
    androidx.compose.runtime.CompositionLocalProvider(LocalDownloadList provides remember(playlist.id, playlist.name, pageCoverUrl, songs) { DownloadedListInfo(playlist.id, playlist.name, "", pageCoverUrl ?: songs.firstOrNull()?.thumbnailUrl, songs.map { it.videoId }) }) {
        com.opentune.ui.browse.ListPageTint(coverUrl = pageCoverUrl ?: playlist.songs.firstOrNull()?.thumbnailUrl) {
            // The page's menu is composed inside the tint, so its sheet wears the page's colours.
            if (moreOpen) LocalListMoreSheet(playlist, songs, actions,
                onRefresh = {
                    // Reading the cookie starts the WebView engine: off the main thread.
                    if (playlist.spotifyId != null) scope.launch(kotlinx.coroutines.Dispatchers.IO) { com.opentune.ui.spotify.SpotifyConnection.syncNow() }
                    else if (signedIn && remoteId != null) PlaylistSync.refresh(id)
                },
                onAddSongs = { adding = true }, onRename = { renaming = true }, onDelete = { deleting = true },
                onShare = share, onPrivacy = if (online) ({ choosingPrivacy = true }) else null, onDismiss = { moreOpen = false })
            // The page's wash is recorded for the glass buttons in its header.
            androidx.compose.runtime.CompositionLocalProvider(com.opentune.ui.components.LocalSongSelection provides selection) { com.opentune.ui.components.PageBackdropScope {
                com.opentune.ui.components.GlassPage(Modifier.fillMaxSize().dismissPlaylistSearch(search), overlay = {
                    com.opentune.ui.browse.PlaylistSearchHeader(search) {
                        val density = androidx.compose.ui.platform.LocalDensity.current
                        val heroPx = with(density) { com.opentune.ui.browse.collectionHeroHeight().roundToPx() }
                        val pastHero by remember(listState, heroPx) {
                            androidx.compose.runtime.derivedStateOf {
                                listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > heroPx - with(density) { 56.dp.roundToPx() }
                            }
                        }
                        val returning = com.opentune.ui.browse.rememberSearchReturn(search, listState) { i, o -> i > 0 || o > heroPx - with(density) { 56.dp.roundToPx() } }
                        val barSolid = searching || pastHero || returning
                        TopNavBar(playlist.name, barSolid, onBack) {
                            Row(Modifier.height(48.dp).then(if (barSolid) Modifier else Modifier.glass(androidx.compose.foundation.shape.CircleShape)).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { if (searching) search.close() else search.open = true }) {
                                    Icon(if (searching) ImageVector.vectorResource(AppIcons.Close) else ImageVector.vectorResource(AppIcons.Search), "Search this list")
                                }
                                Box {
                                    IconButton(onClick = { sortOpen = true }) { Icon(ImageVector.vectorResource(AppIcons.Sort), "Sort") }
                                    com.opentune.ui.browse.ListSortMenu(sortOpen, order, orderKey = orderKey, onPick = { order = it; sortOpen = false }, onDismiss = { sortOpen = false })
                                }
                                IconButton(onClick = { moreOpen = true }) { Icon(ImageVector.vectorResource(AppIcons.MoreHoriz), "More") }
                            }
                        }
                    }
                    val selectKeys = songRowKeys
                    com.opentune.ui.components.SongSelectionBar(
                        selection,
                        rows = shown.indices.map { i -> selectKeys[matching[i]] to shown[i] },
                        onAddToQueue = { picked -> picked.forEach(actions.addToQueue) },
                        modifier = Modifier.align(Alignment.TopCenter),
                        // Out of this playlist, from the bottom up so each place still points at its song.
                        onRemove = if (playlist.spotifyId == null) ({ keys ->
                            val at = everySong.indices.filter { selectKeys[it] in keys }.sortedDescending()
                            LibraryStore.removeFromPlaylist(id, at)
                            com.opentune.data.Pills.done(com.opentune.i18n.Tr.f("Removed {0} from {1}", at.size, playlist.name), context)
                        }) else null,
                        removeLabel = "Remove",
                    )
                }) {
                    // The cover's blur and fade behind the songs, when Settings ask for the cover-coloured page.
                    com.opentune.ui.browse.ListPageWash()
                    var shownCount by remember { androidx.compose.runtime.mutableIntStateOf(PAGE_SIZE) }
                    val paged = shown.take(shownCount)
                    com.opentune.ui.browse.ListPageList(
                        state = listState,
                        band = band,
                        contentPadding = if (searching) PaddingValues(bottom = 16.dp) else PaddingValues(bottom = contentPadding.calculateBottomPadding()),
                        modifier = Modifier.fillMaxSize().playlistSearchResults(search),
                        searching = searching,
                        header = {
                            PlaylistHero(
                                name = playlist.name,
                                source = if (playlist.spotifyId != null) "" else if (playlist.synced) "YouTube Music" else "On this phone",
                                meta = (if (playlist.spotifyId != null) "Spotify · " else "") + com.opentune.ui.browse.playlistMeta(songs),
                                coverUrl = pageCoverUrl,
                                songs = songs,
                                buttons = {
                                    com.opentune.ui.browse.ListPlayRow(
                                        enabled = shown.isNotEmpty(),
                                        saved = false,
                                        onPlay = { actions.playAll(shown, 0, false, playlist.name) },
                                        onShuffle = { actions.playAll(shown, 0, true, playlist.name) },
                                        onSmartShuffle = { actions.smartShuffle(shown, playlist.name) },
                                        showPause = actions.queueSource == playlist.name && actions.currentVideoId != null && actions.isSounding,
                                        onToggle = if (actions.queueSource == playlist.name && actions.currentVideoId != null) actions.togglePlayPause else null,
                                        busy = actions.queueSource == playlist.name && actions.currentVideoId != null && actions.isPlaying && !actions.isSounding,
                                        onSave = if (playlist.spotifyId == null) ({ adding = true }) else null,
                                        modifier = Modifier.fillMaxWidth(),
                                        actionLabel = "Add songs",
                                    )
                                },
                                tools = tools,
                                status = if (playlist.spotifyId == null) status else null,
                                band = band,
                                listState = listState,
                            )
                        },
                    ) {
                        if (songs.isEmpty()) {
                            item {
                                if (everySong.isNotEmpty()) MessageState(ImageVector.vectorResource(AppIcons.QueueMusic), "Explicit songs are hidden", Modifier.padding(top = 32.dp))
                                else MessageState(ImageVector.vectorResource(AppIcons.QueueMusic), "Nothing here yet", Modifier.padding(top = 32.dp), message = if (playlist.spotifyId != null) "Songs added in Spotify appear after the next sync." else "Add songs here, or use Add to playlist in any song's menu.")
                            }
                            return@ListPageList
                        }
                        // Keyed by the song (and which copy of it), not its place, so a row taken out pops
                        // alone and the rows below slide up rather than every row after it being redrawn.
                        if (shown.isEmpty()) item { Text(com.opentune.ui.theme.tr("No matching songs"), Modifier.padding(24.dp)) }
                        val keys = songRowKeys
                        itemsIndexed(paged, key = { i, _ -> keys[matching[i]] }) { i, song ->
                            SongListItem(
                                song = song,
                                onClick = { actions.playAll(shown, i, false, playlist.name) },
                                modifier = Modifier.animateItem(),
                                isCurrent = song.videoId == actions.currentVideoId,
                                isPlaying = actions.isPlaying,
                                onPlayNext = { actions.playNext(song) },
                                onAddToQueue = { actions.addToQueue(song) },
                                onRemoveFromPlaylist = if (playlist.spotifyId == null) ({ removeWithUndo(id, matching[i]) }) else null,
                                // Swipe right to add to the queue, left to take it out of the playlist.
                                onSwipeRemove = if (playlist.spotifyId == null) ({ removeWithUndo(id, matching[i]) }) else null,
                                selectKey = keys[matching[i]],
                            )
                        }
                        if (shownCount < shown.size) item(key = "playlist-more") {
                            LaunchedEffect(shownCount) {
                                kotlinx.coroutines.delay(700)
                                shownCount += PAGE_SIZE
                            }
                            Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
                                com.opentune.ui.theme.AppLoading()
                            }
                        }
                    }
                }
            } }
        }
    }
}

/**
 * A playlist page's own menu, as a YouTube Music playlist's has it: the list's cover and
 * name, then what can be done with it. A Spotify copy follows Spotify, so it can't be
 * added to, renamed or deleted here.
 */
@Composable
private fun LocalListMoreSheet(
    playlist: com.opentune.data.library.LocalPlaylist,
    songs: List<com.opentune.data.model.Song>,
    actions: SongActions,
    onRefresh: () -> Unit,
    onAddSongs: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onShare: () -> Unit,
    onPrivacy: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val fromList = com.opentune.ui.library.LocalDownloadList.current
    val context = LocalContext.current
    val spotify = playlist.spotifyId != null
    val pinned = AppSettings.ui.collectAsState().value.pinnedPlaylists.contains(playlist.id)
    // Every song of the playlist into another playlist at once, from the same picker as one song.
    var adding by remember { mutableStateOf(false) }
    if (adding) {
        com.opentune.ui.components.AddAllToPlaylistDialog(songs, onDismiss = { adding = false; onDismiss() }, onDone = { adding = false; onDismiss() })
        return
    }
    com.opentune.ui.components.FloatingCard(
        onDismiss = onDismiss,
        contentPadding = PaddingValues(0.dp),
        expandable = true,
        startExpanded = true,
        fullFraction = 1f,
        header = {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (playlist.coverUrl != null) Artwork(playlist.coverUrl.artworkAt(com.opentune.data.model.ROW_ART_PX), Modifier.size(56.dp))
                else com.opentune.ui.components.PlaylistCover(playlist.name, songs.map { it.thumbnailUrl }, Modifier.size(56.dp))
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(playlist.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text((if (spotify) "Spotify · " else "") + com.opentune.ui.share.ListShare.countLine(songs.size),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            }
            androidx.compose.material3.HorizontalDivider(Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
        },
    ) {
        val card = com.opentune.ui.components.LocalFloatingCard.current
        val close: () -> Unit = { card?.close() ?: onDismiss() }
        Column {
            com.opentune.ui.components.MenuRow(ImageVector.vectorResource(AppIcons.Refresh), "Refresh") { close(); onRefresh() }
            com.opentune.ui.components.MenuRow(ImageVector.vectorResource(AppIcons.PlaylistPlay), "Play next") { close(); songs.asReversed().forEach(actions.playNext) }
            com.opentune.ui.components.MenuRow(ImageVector.vectorResource(AppIcons.QueueMusic), "Add to queue") { close(); songs.forEach(actions.addToQueue) }
            com.opentune.ui.components.MenuRow(ImageVector.vectorResource(AppIcons.Download), "Download all") {
                close()
                com.opentune.data.tips.Tips.done(com.opentune.data.tips.Tip.DOWNLOAD)
                Downloads.enqueueAll(context, songs)
                fromList?.keepWhole(songs)
                com.opentune.data.Pills.done(com.opentune.i18n.Tr.f("Downloading {0} songs", songs.size), context)
            }
            if (songs.isNotEmpty()) com.opentune.ui.components.MenuRow(ImageVector.vectorResource(AppIcons.PlaylistAdd), "Add all to playlist") { adding = true }
            if (!spotify) {
                com.opentune.ui.components.MenuRow(ImageVector.vectorResource(AppIcons.Add), "Add songs") { close(); onAddSongs() }
                com.opentune.ui.components.MenuRow(ImageVector.vectorResource(AppIcons.Edit), "Rename") { close(); onRename() }
            }
            com.opentune.ui.components.MenuRow(ImageVector.vectorResource(AppIcons.Share), "Share") { close(); onShare() }
            val privacyTap = onPrivacy
            if (privacyTap != null) {
                com.opentune.ui.components.MenuRow(ImageVector.vectorResource((playlist.privacy ?: com.opentune.data.model.PlaylistPrivacy.PRIVATE).iconRes), (playlist.privacy ?: com.opentune.data.model.PlaylistPrivacy.PRIVATE).meaning) { close(); privacyTap() }
            }
            com.opentune.ui.components.MenuRow(ImageVector.vectorResource(AppIcons.PushPin), if (pinned) "Unpin from Library" else "Pin to the top of Library") { close(); LibraryPins.toggle(playlist.id) }
            if (!spotify) com.opentune.ui.components.MenuRow(ImageVector.vectorResource(AppIcons.DeleteOutline), "Delete") { close(); onDelete() }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** A key for each of [songs] that stays with the song when others are taken out or put back. */
internal fun songKeys(songs: List<com.opentune.data.model.Song>): List<String> {
    val seen = HashMap<String, Int>()
    return songs.map { s ->
        val copy = seen.merge(s.videoId, 1, Int::plus)!!
        "${s.videoId}#$copy"
    }
}

/** Takes the song at [index] out of playlist [id], with a few seconds to Undo it. */
private fun removeWithUndo(id: String, index: Int) {
    val removed = LibraryStore.removeUndoably(id, index) ?: return
    com.opentune.data.Pills.withAction(com.opentune.i18n.Tr.f("Removed \"{0}\"", removed.song.title), "Undo") { LibraryStore.undoRemove(removed) }
}
