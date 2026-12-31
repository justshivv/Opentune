package com.opentune.ui.library

import com.opentune.ui.browse.grouped
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.opentune.data.MusicRepository
import com.opentune.data.download.DownloadEntry
import com.opentune.data.download.DownloadState
import com.opentune.data.download.DownloadedLists
import com.opentune.data.download.Downloads
import com.opentune.data.library.LibraryArtwork
import com.opentune.data.library.LibraryCache
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.BrowseType
import com.opentune.data.model.Song
import com.opentune.data.model.artworkAt
import com.opentune.data.settings.AppSettings
import com.opentune.ui.browse.CollectionHero
import com.opentune.ui.browse.ListOrder
import com.opentune.ui.browse.ListPageList
import com.opentune.ui.browse.ListPageTint
import com.opentune.ui.browse.ListPageWash
import com.opentune.ui.browse.ListPlayRow
import com.opentune.ui.browse.ListSortMenu
import com.opentune.ui.browse.PlaylistSearch
import com.opentune.ui.browse.PlaylistSearchHeader
import com.opentune.ui.browse.SongActions
import com.opentune.ui.browse.collectionHeroHeight
import com.opentune.ui.browse.dismissPlaylistSearch
import com.opentune.ui.browse.playlistMeta
import com.opentune.ui.browse.playlistSearchResults
import com.opentune.ui.browse.rememberSearchReturn
import com.opentune.ui.components.Artwork
import com.opentune.ui.components.FloatingDialog
import com.opentune.ui.components.GlassPage
import com.opentune.ui.components.MenuRow
import com.opentune.ui.components.MessageState
import com.opentune.ui.components.PlaylistCover
import com.opentune.ui.components.SheetButton
import com.opentune.ui.components.SheetTone
import com.opentune.ui.components.SongListItem
import com.opentune.ui.components.glass
import com.opentune.ui.components.posterLayout
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * An album or playlist downloaded as a whole (or more than five of its songs one by one): its
 * songs in the list's order, playable offline, with any still on their way.
 *
 * It is the album and playlist pages' own page, built from their pieces: the cover across the
 * top (or framed, as Settings ask), the cover-coloured page under the rail, the top bar that
 * frosts over the songs with search, order and the page's menu in one glass pill, the Play and
 * Shuffle row, and the same song rows and menus. It is its own screen rather than a mode of
 * [com.opentune.ui.browse.CollectionScreen] because that page reads its songs from YouTube Music
 * as it opens and edits the account's copy; this one has only what is on the phone, and works
 * with no connection at all.
 *
 * What is about the download shows only where it says something: one line under the name for
 * the list as a whole, and a mark on a row only for a song that isn't on the phone (on its way,
 * failed, or not downloaded). Removing the download, fetching the rest and opening the list
 * where it came from are in the page's menu.
 */
@Composable
fun DownloadedListScreen(
    id: String,
    contentPadding: PaddingValues,
    actions: SongActions,
    onBack: () -> Unit,
    /** Opens the album or playlist on YouTube Music, by its browse id. */
    onOpenOnline: (String) -> Unit = {},
    /** Opens a page of the app by its route: the playlist made here, or Liked Music, the list came from. */
    onOpenPage: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lists by DownloadedLists.lists.collectAsState()
    val entries by Downloads.entries.collectAsState()
    val saved = lists.firstOrNull { it.id == id }
    val title = saved?.title ?: com.opentune.i18n.Tr.t("Downloaded")
    // Songs of the list no longer in Downloads: named from what the phone knows of the list
    // (the playlist made here, Liked, or the page as it was kept), never from the network.
    val missingIds = remember(saved, entries) { saved?.songIds.orEmpty().filter { it !in entries } }
    val known by produceState(emptyMap<String, Song>(), id, missingIds) {
        value = if (missingIds.isEmpty()) emptyMap() else withContext(Dispatchers.IO) { knownSongs(id, missingIds.toSet()) }
    }
    // Older lists can still name the other YouTube ID. Resolve from cached metadata offline.
    val missing = remember(known) { known.values.toList() }
    val matched by remember(missing) { Downloads.selections(missing) }
        .collectAsState(remember(missing) { Downloads.currentSelection(missing) })
    val resolved = remember(entries, matched, saved) {
        val owners = saved?.copies.orEmpty() + matched.owners
        if (owners.isEmpty()) entries else entries + owners.mapNotNull { (id, owner) ->
            // The song's own download, unless it isn't finished and the other is.
            val copy = entries[owner]
            if (copy == null || (id in entries && (entries[id]?.state == DownloadState.DONE || copy.state != DownloadState.DONE))) null else id to copy
        }
    }
    val hideExplicit = AppSettings.library.collectAsState().value.hideExplicit
    // Every song of it, which removing and cancelling go by; [rows] are those not hidden.
    val everyRow = remember(saved, resolved, known) {
        saved?.songIds.orEmpty().mapNotNull { vid ->
            val entry = resolved[vid]
            // Under the list's own ID: two songs of it may share one download.
            (known[vid] ?: entry?.song?.toSong()?.copy(videoId = vid))?.let { DownloadedRow(it, entry) }
        }
    }
    val rows = remember(everyRow, hideExplicit) { everyRow.filterNot { hideExplicit && it.song.isExplicit == true } }
    val counts = remember(saved, resolved) { DownloadCounts.of(saved?.songIds.orEmpty(), resolved) }
    val ready = remember(rows) { rows.filter { it.done }.map { it.song } }

    val search = remember(id) { PlaylistSearch() }
    val searching = search.open
    val query = search.query
    // A downloaded list keeps the list's own order; it has no "Recently added" to offer. An order
    // picked here is kept for this download, as on the online list.
    val orderKey = "downloaded:$id"
    var order by com.opentune.ui.browse.rememberListOrder(orderKey, ListOrder.DEFAULT)
    var sortOpen by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val band = com.opentune.ui.components.rememberRubberBand()
    LaunchedEffect(searching, query) { if (searching) listState.scrollToItem(0) }
    val years = com.opentune.ui.browse.rememberReleaseYears(order, rows.map { it.song })
    val shown = remember(rows, query, order, years.takeIf { order == ListOrder.RELEASE }) {
        val q = query.trim()
        val found = if (q.isEmpty()) rows else rows.filter { it.song.title.contains(q, true) || it.song.artist.contains(q, true) }
        when (order) {
            ListOrder.A_TO_Z -> found.sortedBy { it.song.title.lowercase() }
            ListOrder.Z_TO_A -> found.sortedByDescending { it.song.title.lowercase() }
            else -> order.grouped(found, years) { it.song }
        }
    }
    // What Play, Shuffle and a tap play: the downloaded songs among those shown, in their order.
    val playable = remember(shown) { shown.filter { it.done }.map { it.song } }

    // The cover the page is coloured from and shows. Covers are kept on the phone as pages are
    // looked at (LibraryArtwork); with no connection and no kept copy of the list's own, the
    // downloaded songs' covers stand in, read from their files.
    val artKey = remember(rows) { rows.filter { it.done }.mapNotNull { it.entry?.song?.videoId } }
    val localArt = remember(artKey) { artKey.asSequence().mapNotNull { id -> Downloads.artFor(id)?.toURI()?.toString() }.distinct().take(4).toList() }
    val cover = remember(saved?.thumbnailUrl, localArt) { pageCover(saved?.thumbnailUrl, localArt) }
    LaunchedEffect(saved?.id) {
        if (saved != null && AppSettings.isOnline()) LibraryArtwork.keepPage(saved.thumbnailUrl, rows.map { it.song.thumbnailUrl })
    }
    val source = remember(id) { DownloadSource.of(id) }
    val kind = if (MusicRepository.typeOf(id) == BrowseType.ALBUM) "Album" else "Playlist"

    val downloadMissing: () -> Unit = {
        var asked = 0
        val missing = rows.filter { it.entry == null }.map { it.song }
        val failed = rows.mapNotNull { it.entry }.filter { it.state == DownloadState.FAILED }.map { it.song.videoId }.distinct()
        if (missing.isNotEmpty()) { Downloads.enqueueAll(context, missing); asked += missing.size }
        failed.forEach { Downloads.retry(context, it); asked++ }
        // Not even named on the phone any more: read from the list's page, when there's a connection.
        val unknown = saved?.songIds.orEmpty().filter { it !in resolved && it !in known }
        if (unknown.isNotEmpty() && source == DownloadSource.ONLINE && AppSettings.isOnline()) {
            asked += unknown.size
            scope.launch {
                val found = runCatching { MusicRepository.collection(id) }.getOrNull()?.songs.orEmpty().filter { it.videoId in unknown }
                Downloads.enqueueAll(context, found)
            }
        }
        if (asked > 0) com.opentune.data.Pills.done(com.opentune.i18n.Tr.f("Downloading {0} songs", asked), context)
    }

    if (confirmRemove && saved != null) FloatingDialog(
        onDismissRequest = { confirmRemove = false },
        title = { Text("Remove this download?") },
        text = { Text(com.opentune.i18n.Tr.f("Deletes the downloaded songs of {0} from this phone and takes it out of your library's downloads.", saved.title)) },
        confirmButton = { SheetButton("Remove", tone = SheetTone.Danger, onClick = {
            Downloads.removeIds(context, everyRow.mapNotNull { it.entry?.song?.videoId }.toSet() + saved.songIds)
            DownloadedLists.remove(saved.id)
            confirmRemove = false
            onBack()
        }) },
        dismissButton = { SheetButton("Keep", onClick = { confirmRemove = false }, closes = true) },
    )

    val selection = com.opentune.ui.components.rememberSongSelection()
    // Songs downloaded from here one by one are kept under this list, as on the page it came from.
    val downloadList = remember(saved) { saved?.let { DownloadedListInfo(it.id, it.title, it.subtitle, it.thumbnailUrl, it.songIds) } }
    androidx.compose.runtime.CompositionLocalProvider(LocalDownloadList provides downloadList) {
    ListPageTint(coverUrl = cover ?: localArt.firstOrNull()) {
        // The page's menu is composed inside the tint, so its sheet wears the page's colours.
        if (moreOpen && saved != null) DownloadedListMoreSheet(
            title = saved.title,
            kind = kind,
            cover = cover,
            localArt = localArt,
            songs = ready,
            counts = counts,
            source = source,
            actions = actions,
            onDownloadMissing = downloadMissing,
            onCancel = { Downloads.removeIds(context, everyRow.mapNotNull { it.entry?.song?.videoId }.toSet() + saved.songIds, onlyActive = true) },
            onOpenSource = {
                when (source) {
                    DownloadSource.ONLINE -> onOpenOnline(id)
                    DownloadSource.LIKED -> onOpenPage("liked")
                    DownloadSource.LOCAL -> onOpenPage("playlist/${android.net.Uri.encode(id)}")
                    DownloadSource.NONE -> Unit
                }
            },
            onRemove = { confirmRemove = true },
            onDismiss = { moreOpen = false },
        )
        androidx.compose.runtime.CompositionLocalProvider(com.opentune.ui.components.LocalSongSelection provides selection) { com.opentune.ui.components.PageBackdropScope {
            GlassPage(Modifier.fillMaxSize().dismissPlaylistSearch(search), overlay = {
                PlaylistSearchHeader(search) {
                    val density = LocalDensity.current
                    val heroPx = with(density) { collectionHeroHeight().roundToPx() }
                    val barPx = with(density) { 56.dp.roundToPx() }
                    val pastHero by remember(listState, heroPx) {
                        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > heroPx - barPx }
                    }
                    val returning = rememberSearchReturn(search, listState) { i, o -> i > 0 || o > heroPx - barPx }
                    // With nothing to show there is no hero to sit over: the bar is solid from the start.
                    val barSolid = searching || pastHero || returning || everyRow.isEmpty()
                    TopNavBar(title, barSolid, onBack) {
                        if (saved != null && everyRow.isNotEmpty()) Row(
                            Modifier.height(48.dp).then(if (barSolid) Modifier else Modifier.glass(CircleShape)).padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = { if (searching) search.close() else search.open = true }) {
                                Icon(ImageVector.vectorResource(if (searching) AppIcons.Close else AppIcons.Search), if (searching) "Stop searching" else "Search this list")
                            }
                            Box {
                                IconButton(onClick = { sortOpen = true }) { Icon(ImageVector.vectorResource(AppIcons.Sort), "Sort") }
                                ListSortMenu(sortOpen, order, includeRecent = false, orderKey = orderKey, onPick = { order = it; sortOpen = false }, onDismiss = { sortOpen = false })
                            }
                            IconButton(onClick = { moreOpen = true }) { Icon(ImageVector.vectorResource(AppIcons.MoreHoriz), "More") }
                        }
                    }
                }
                com.opentune.ui.components.SongSelectionBar(
                    selection,
                    rows = shown.map { it.song.videoId to it.song },
                    onAddToQueue = { picked -> picked.forEach(actions.addToQueue) },
                    modifier = Modifier.align(Alignment.TopCenter),
                    onRemove = { ids ->
                        Downloads.removeIds(context, ids.mapNotNull { resolved[it]?.song?.videoId }.toSet() + ids)
                        com.opentune.data.Pills.done(
                            if (ids.size == 1) com.opentune.i18n.Tr.t("Removed 1 download") else com.opentune.i18n.Tr.f("Removed {0} downloads", ids.size),
                            context,
                        )
                    },
                    removeLabel = "Remove download",
                    offerDownload = false,
                )
            }) {
                // The cover's blur and fade behind the songs, when Settings ask for the cover-coloured page.
                ListPageWash()
                ListPageList(
                    state = listState,
                    band = band,
                    contentPadding = if (searching) PaddingValues(bottom = 16.dp) else PaddingValues(bottom = contentPadding.calculateBottomPadding()),
                    modifier = Modifier.fillMaxSize().playlistSearchResults(search),
                    searching = searching,
                    headerKey = "downloaded-hero",
                    header = if (saved == null || everyRow.isEmpty()) null else ({
                        CollectionHero(
                            title = saved.title,
                            // An album says who it's by; a playlist's subtitle from YouTube Music only repeats what it is.
                            subtitle = if (kind == "Album") saved.subtitle else "",
                            explicit = kind == "Album" && rows.any { it.song.isExplicit == true },
                            meta = if (posterLayout()) playlistMeta(rows.map { it.song })
                            else listOf(com.opentune.ui.theme.tr(kind), playlistMeta(rows.map { it.song })).joinToString(" • "),
                            thumbnailUrl = cover,
                            fallbackCover = { PlaylistCover(saved.title, localArt, Modifier.fillMaxSize(), RectangleShape, named = false) },
                            band = band,
                            listState = listState,
                            kind = kind,
                            status = { DownloadStatusLine(counts) },
                            buttons = {
                                ListPlayRow(
                                    enabled = playable.isNotEmpty(),
                                    saved = false,
                                    onPlay = { actions.playAll(playable, 0, false, saved.title) },
                                    onShuffle = { actions.playAll(playable, 0, true, saved.title) },
                                    // Similar songs come from YouTube Music: with no connection, a plain shuffle.
                                    onSmartShuffle = { if (AppSettings.isOnline()) actions.smartShuffle(playable, saved.title) else actions.playAll(playable, 0, true, saved.title) },
                                    showPause = actions.queueSource == saved.title && actions.currentVideoId != null && actions.isSounding,
                                    onToggle = if (actions.queueSource == saved.title && actions.currentVideoId != null) actions.togglePlayPause else null,
                                    busy = actions.queueSource == saved.title && actions.currentVideoId != null && actions.isPlaying && !actions.isSounding,
                                    onSave = null,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            },
                        )
                    }),
                ) {
                    if (saved == null || everyRow.isEmpty()) {
                        item {
                            MessageState(
                                ImageVector.vectorResource(AppIcons.Download), "Nothing downloaded here",
                                Modifier.padding(top = 120.dp), message = "Its songs were removed from Downloads.",
                            )
                        }
                        return@ListPageList
                    }
                    if (shown.isEmpty()) item { Text(com.opentune.ui.theme.tr("No matching songs"), Modifier.padding(24.dp)) }
                    itemsIndexed(shown, key = { _, r -> r.song.videoId }) { _, r ->
                        val song = r.song
                        SongListItem(
                            song = song,
                            onClick = {
                                when {
                                    r.done -> actions.playAll(playable, playable.indexOfFirst { it.videoId == song.videoId }.coerceAtLeast(0), false, saved.title)
                                    r.entry == null -> Downloads.enqueue(context, song)
                                    r.entry.state == DownloadState.FAILED -> Downloads.retry(context, r.entry.song.videoId)
                                    else -> Unit
                                }
                            },
                            modifier = Modifier.animateItem(),
                            isCurrent = song.videoId == actions.currentVideoId,
                            isPlaying = actions.isPlaying,
                            onPlayNext = { actions.playNext(song) },
                            onAddToQueue = { actions.addToQueue(song) },
                            // Every song here is downloaded unless the row says otherwise.
                            markDownload = false,
                            tag = if (r.done) null else ({ RowState(r.entry) }),
                            trailing = {
                                when {
                                    r.entry == null -> IconButton(onClick = { Downloads.enqueue(context, song) }) {
                                        Icon(ImageVector.vectorResource(AppIcons.Download), "Download")
                                    }
                                    r.entry.state == DownloadState.FAILED -> IconButton(onClick = { Downloads.retry(context, r.entry.song.videoId) }) {
                                        Icon(ImageVector.vectorResource(AppIcons.Refresh), "Retry download", tint = MaterialTheme.colorScheme.error)
                                    }
                                    else -> Unit
                                }
                            },
                        )
                    }
                }
            }
        } }
    }
    }
}

/** One of a downloaded list's songs, with its download ([entry]); null when it isn't in Downloads. */
private class DownloadedRow(val song: Song, val entry: DownloadEntry?) {
    val done get() = entry?.state == DownloadState.DONE
}

/** How far a downloaded list is on the phone: its songs downloaded, on their way, failed, and the share done. */
internal data class DownloadCounts(val total: Int, val done: Int, val active: Int, val failed: Int, val progress: Float) {
    val complete get() = total > 0 && done == total

    companion object {
        fun of(songIds: List<String>, entries: Map<String, DownloadEntry>): DownloadCounts {
            val mine = songIds.mapNotNull { entries[it] }
            val done = mine.count { it.state == DownloadState.DONE }
            val active = mine.filter { it.state == DownloadState.QUEUED || it.state == DownloadState.DOWNLOADING }
            val failed = mine.count { it.state == DownloadState.FAILED }
            val progress = if (songIds.isEmpty()) 0f else (done + active.sumOf { it.progress.toDouble() }.toFloat()) / songIds.size
            return DownloadCounts(songIds.size, done, active.size, failed, progress.coerceIn(0f, 1f))
        }
    }
}

/** Where a downloaded list came from, for opening it there. */
internal enum class DownloadSource {
    ONLINE, LOCAL, LIKED, NONE;

    companion object {
        fun of(id: String): DownloadSource = when {
            id == "liked" -> LIKED
            LibraryStore.playlists.value.any { it.id == id } -> LOCAL
            MusicRepository.typeOf(id).let { it == BrowseType.ALBUM || it == BrowseType.PLAYLIST } -> ONLINE
            else -> NONE
        }
    }
}

/**
 * The cover a downloaded list's page shows: its own while there's a connection or a copy of it
 * kept on the phone (the library's, or a downloaded song's own art for it); otherwise null, and the page shows its downloaded songs' covers from their
 * files instead ([localArt]).
 */
private fun pageCover(url: String?, localArt: List<String>): String? {
    if (url.isNullOrBlank()) return null
    if (localArt.isEmpty() || AppSettings.isOnline()) return url
    return url.takeIf { runCatching { LibraryArtwork.local(it) ?: com.opentune.data.download.Downloads.artForArtwork(it) }.getOrNull() != null }
}

/** [ids] of the list [id] named from what the phone has of it: the playlist made here, Liked, or its page as kept. */
private fun knownSongs(id: String, ids: Set<String>): Map<String, Song> {
    val from = buildList {
        if (id == "liked") addAll(LibraryStore.liked.value.map { it.toSong() })
        LibraryStore.playlists.value.firstOrNull { it.id == id }?.let { p -> addAll(p.songs.map { it.toSong() }) }
        runCatching { LibraryCache.collection(id) }.getOrNull()?.let { addAll(it.songs) }
    }
    return from.filter { it.videoId in ids }.associateBy { it.videoId }
}

/**
 * The list's download as a whole, under its name: Downloaded; or how far it has got, with
 * the one progress ring on the page while songs are on their way; or how many are on the
 * phone, and how many failed.
 */
@Composable
private fun DownloadStatusLine(counts: DownloadCounts) {
    val colors = MaterialTheme.colorScheme
    val text = when {
        counts.active > 0 -> com.opentune.i18n.Tr.f("Downloading · {0}/{1}", counts.done, counts.total)
        counts.complete -> com.opentune.i18n.Tr.t("Downloaded")
        counts.failed > 0 -> com.opentune.i18n.Tr.f("{0} of {1} downloaded", counts.done, counts.total) + " · " + com.opentune.i18n.Tr.f("{0} failed", counts.failed)
        else -> com.opentune.i18n.Tr.f("{0} of {1} downloaded", counts.done, counts.total)
    }
    val progress by androidx.compose.animation.core.animateFloatAsState(
        counts.progress,
        if (AppSettings.ui.collectAsState().value.reduceAnimation) androidx.compose.animation.core.snap<Float>() else androidx.compose.animation.core.tween<Float>(400),
        label = "listDownload",
    )
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.semantics(mergeDescendants = true) {},
    ) {
        Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
            when {
                counts.active > 0 -> CircularProgressIndicator(
                    progress = { progress }, strokeWidth = 2.dp, modifier = Modifier.size(15.dp),
                    color = colors.onSurface, trackColor = colors.onSurface.copy(alpha = 0.18f),
                )
                counts.complete -> Icon(ImageVector.vectorResource(AppIcons.DownloadDone), null, Modifier.size(18.dp), tint = colors.onSurface)
                counts.failed > 0 -> Icon(ImageVector.vectorResource(AppIcons.ErrorOutline), null, Modifier.size(18.dp), tint = colors.error)
                else -> Icon(ImageVector.vectorResource(AppIcons.Download), null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            }
        }
        Text(
            text,
            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
            fontWeight = FontWeight.Medium,
            color = if (counts.complete) colors.onSurface else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * A song of a downloaded list that isn't on the phone, as a small label before its artist (where
 * the Downloads page shows a song's quality): Failed, Waiting or how far it is, or Not downloaded.
 */
@Composable
private fun RowState(entry: DownloadEntry?) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val (label, tint) = when (entry?.state) {
        null -> com.opentune.i18n.Tr.t("Not downloaded") to colors.onSurfaceVariant
        DownloadState.FAILED -> com.opentune.i18n.Tr.t("Failed") to colors.error
        DownloadState.DOWNLOADING -> com.opentune.i18n.Tr.f("Downloading {0}%", (entry.progress * 100).toInt()) to colors.onSurface
        else -> com.opentune.i18n.Tr.t(when (Downloads.waitReason(context, entry)) {
            Downloads.WaitReason.WIFI -> "Waiting for Wi-Fi"
            Downloads.WaitReason.STORAGE -> "Needs free space"
            Downloads.WaitReason.RETRYING -> "Trying again soon"
            null -> "Waiting"
        }) to colors.onSurfaceVariant
    }
    val shape = RoundedCornerShape(5.dp)
    Text(
        label,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        color = tint,
        maxLines = 1,
        modifier = Modifier
            .then(if (entry?.state == DownloadState.FAILED) Modifier.background(colors.error.copy(alpha = 0.14f), shape) else Modifier.border(1.dp, colors.outlineVariant, shape))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    )
}

/**
 * The downloaded list's own menu, as an album or playlist page's: its cover and name, then what
 * can be done with it; the download's own actions last, removing it (asked first) at the foot.
 */
@Composable
private fun DownloadedListMoreSheet(
    title: String,
    kind: String,
    cover: String?,
    localArt: List<String>,
    songs: List<Song>,
    counts: DownloadCounts,
    source: DownloadSource,
    actions: SongActions,
    onDownloadMissing: () -> Unit,
    onCancel: () -> Unit,
    onOpenSource: () -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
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
                if (cover != null) Artwork(cover.artworkAt(com.opentune.data.model.ROW_ART_PX), Modifier.size(56.dp))
                else PlaylistCover(title, localArt, Modifier.size(56.dp))
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        com.opentune.ui.theme.tr(kind) + " · " + com.opentune.ui.share.ListShare.countLine(counts.total),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                    )
                }
            }
            com.opentune.ui.components.MenuGroupBreak()
        },
    ) {
        val card = com.opentune.ui.components.LocalFloatingCard.current
        val close: () -> Unit = { card?.close() ?: onDismiss() }
        Column {
            if (songs.isNotEmpty()) {
                MenuRow(ImageVector.vectorResource(AppIcons.PlaylistPlay), "Play next") { close(); songs.asReversed().forEach(actions.playNext) }
                MenuRow(ImageVector.vectorResource(AppIcons.QueueMusic), "Add to queue") { close(); songs.forEach(actions.addToQueue) }
                MenuRow(ImageVector.vectorResource(AppIcons.PlaylistAdd), if (kind == "Album") "Add album to playlist" else "Add all to playlist") { adding = true }
            }
            when (source) {
                DownloadSource.ONLINE -> MenuRow(ImageVector.vectorResource(AppIcons.OpenInNew), "Open online version") { close(); onOpenSource() }
                DownloadSource.LOCAL -> MenuRow(ImageVector.vectorResource(AppIcons.QueueMusic), "Open playlist") { close(); onOpenSource() }
                DownloadSource.LIKED -> MenuRow(ImageVector.vectorResource(AppIcons.Favorite), "Open Liked Music") { close(); onOpenSource() }
                DownloadSource.NONE -> Unit
            }
            com.opentune.ui.components.MenuGroupBreak()
            if (!counts.complete && counts.done + counts.active < counts.total) {
                MenuRow(
                    ImageVector.vectorResource(AppIcons.Download), "Download missing",
                    summary = com.opentune.i18n.Tr.f("{0} of {1} downloaded", counts.done, counts.total),
                ) { close(); onDownloadMissing() }
            }
            if (counts.active > 0) MenuRow(ImageVector.vectorResource(AppIcons.Close), "Cancel downloads") { close(); onCancel() }
            MenuRow(ImageVector.vectorResource(AppIcons.DeleteOutline), "Remove download") { close(); onRemove() }
            Spacer(Modifier.height(8.dp))
        }
    }
}
