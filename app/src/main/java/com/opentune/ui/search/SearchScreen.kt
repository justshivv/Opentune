package com.opentune.ui.search

import com.opentune.ui.theme.AppShapes

import com.opentune.ui.components.coverMorphCard
import com.opentune.ui.components.posterGlass

import com.opentune.ui.components.menuClickable
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.height
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import com.opentune.ui.theme.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import com.opentune.ui.theme.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.opentune.ui.components.menuAnchor
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.opentune.data.model.BrowseItem
import com.opentune.data.model.BrowseType
import com.opentune.data.model.CARD_ART_PX
import com.opentune.data.model.ROW_ART_PX
import com.opentune.data.model.SearchFilter
import com.opentune.data.model.SearchResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.focus.onFocusChanged
import com.opentune.data.model.Song
import com.opentune.data.model.UiState
import com.opentune.data.model.artworkAt
import com.opentune.data.settings.AppSettings
import com.opentune.ui.components.Artwork
import com.opentune.ui.components.ErrorState
import com.opentune.ui.components.MessageState
import com.opentune.ui.components.SongListItem
import com.opentune.ui.components.readyOnPress
import com.opentune.ui.components.SongRowPlaceholder
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

/** Asks the search page to put the cursor in its bar: the search button tapped while it's open. */
object SearchFocus {
    internal val requests = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    fun request() { requests.tryEmit(Unit) }
}

/** The route the Search button reselects, scrolling the page's list back to its top (issue 98). */
const val SEARCH_TAB_ROUTE = "search"

/** A list on the Search page, scrolled back to its top when the Search button is tapped again there. */
@Composable
private fun rememberSearchListState(vararg of: Any?): androidx.compose.foundation.lazy.LazyListState {
    // A list for each of [of]: another search or filter starts at the top, not where the last was left.
    val state = androidx.compose.runtime.saveable.rememberSaveable(*of, saver = androidx.compose.foundation.lazy.LazyListState.Saver) {
        androidx.compose.foundation.lazy.LazyListState()
    }
    androidx.compose.runtime.LaunchedEffect(state) {
        com.opentune.ui.TabEvents.reselected.collect { if (it == SEARCH_TAB_ROUTE) state.animateScrollToItem(0) }
    }
    return state
}

@Composable
fun SearchScreen(
    contentPadding: PaddingValues,
    currentVideoId: String?,
    isPlaying: Boolean,
    onPlay: (Song) -> Unit,
    onPlayNext: (Song) -> Unit,
    onAddToQueue: (Song) -> Unit,
    onBrowse: (BrowseItem) -> Unit,
    /** Opens the page that names a song from what the microphone hears. */
    onRecognize: (() -> Unit)? = null,
    /** Opens a playlist or saved album the library search found. */
    onOpenList: (LibraryList) -> Unit = {},
    /**
     * Explore, when it has no tab of its own: it fills the page until the bar
     * is tapped or holds a search, and the bar's back arrow brings it back.
     */
    explore: (@Composable () -> Unit)? = null,
    vm: SearchViewModel = viewModel(),
) {
    val query by vm.query.collectAsState()
    val submitted by vm.submitted.collectAsState()
    val filter by vm.filter.collectAsState()
    val suggestions by vm.suggestions.collectAsState()
    val live by vm.live.collectAsState()
    val shown by vm.shown.collectAsState()
    val moreResults by vm.more.collectAsState()
    val recent by AppSettings.recentSearches.collectAsState()
    val recentAddon by AppSettings.recentAddonSearches.collectAsState()
    val source by vm.source.collectAsState()
    val library by vm.library.collectAsState()
    val libraryLists by vm.libraryLists.collectAsState()
    val addons by vm.addons.collectAsState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    // The search button tapped again while here: the cursor goes into the bar, keyboard up.
    val field = remember { androidx.compose.ui.focus.FocusRequester() }
    // The bar's text as the field keeps it, cursor included. The query lives
    // in the view model as a plain String, which can't say where the cursor
    // goes: a change from outside (a suggestion filling the bar, the clear
    // button) lands here with the cursor put at the end of the new text,
    // where typing carries on. Typing itself never rewrites it.
    var fieldValue by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(query, androidx.compose.ui.text.TextRange(query.length))) }
    androidx.compose.runtime.LaunchedEffect(query) {
        if (fieldValue.text != query) {
            fieldValue = androidx.compose.ui.text.input.TextFieldValue(query, androidx.compose.ui.text.TextRange(query.length))
        }
    }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    androidx.compose.runtime.LaunchedEffect(Unit) {
        SearchFocus.requests.collect {
            runCatching { field.requestFocus() }
            keyboard?.show()
        }
    }
    // The sources under the bar, focused from it with the remote: the bar is still in use.
    var sourcesFocused by remember { mutableStateOf(false) }
    val searching = explore == null || focused || sourcesFocused || query.isNotEmpty()

    // A pasted link, or an @handle: opened as a shared link would be, not searched for. Search
    // finds big channels; a small podcast is reached by its channel's link.
    val link = remember(query) { pastedLink(query) }

    fun releaseFocus() {
        keyboard?.hide()
        focus.clearFocus(force = true)
    }

    fun submit(q: String) {
        releaseFocus()
        if (pastedLink(q) != null && com.opentune.ui.Links.open(q.trim())) return
        if (source == SearchSource.YOUTUBE) vm.submit(q) else { vm.onQueryChange(q); vm.remember(q) }
    }

    // An add-on's track plays as the same song from YouTube Music, started on the add-on's stream.
    val playHit: (AddonHit) -> Unit = { hit ->
        releaseFocus()
        vm.remember(query)
        scope.launch {
            val song = vm.songFor(hit)
            if (song != null) onPlay(song) else com.opentune.data.Pills.error(com.opentune.i18n.Tr.f("Couldn't find \"{0}\" to play", hit.track.title))
        }
    }

    // Back to Explore: the bar lets go and empties.
    val leave = {
        releaseFocus()
        vm.onQueryChange("")
    }
    androidx.activity.compose.BackHandler(enabled = explore != null && searching, onBack = leave)

    // The Poster layout: a heavy title over the bar, and the bar in clear glass.
    val poster = com.opentune.ui.components.posterLayout()
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)) {
        if (poster && !searching) Text(
            "Search",
            style = MaterialTheme.typography.displaySmall.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Black, letterSpacing = (-0.5).sp),
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 4.dp),
        )
        TextField(
            value = fieldValue,
            onValueChange = { fieldValue = it; vm.onQueryChange(it.text) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)
                .then(if (poster) Modifier.posterGlass(CircleShape) else Modifier)
                .focusRequester(field)
                .onFocusChanged { focused = it.isFocused },
            singleLine = true,
            shape = CircleShape,
            placeholder = { Text(source.placeholder) },
            leadingIcon = {
                SearchLeadingIcon(explore != null && searching, onBack = leave,
                    onSearch = { field.requestFocus(); keyboard?.show() })
            },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { vm.onQueryChange("") }) { Icon(ImageVector.vectorResource(AppIcons.Close), "Clear") }
                } else if (onRecognize != null) {
                    IconButton(onClick = { releaseFocus(); onRecognize() }) { Icon(ImageVector.vectorResource(AppIcons.GraphicEq), "Name a song playing nearby") }
                }
            },
            colors = TextFieldDefaults.colors(
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
                focusedContainerColor = if (poster) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerHigh,
                unfocusedContainerColor = if (poster) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerHigh,
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submit(query) }),
        )
        // Where to look, while the bar is in use.
        // They stay while focused themselves: moving down to them takes the focus off the bar.
        androidx.compose.animation.AnimatedVisibility(
            focused || sourcesFocused,
            enter = androidx.compose.animation.fadeIn(tween(180)) + androidx.compose.animation.expandVertically(spring(dampingRatio = 1f, stiffness = 600f)),
            exit = androidx.compose.animation.fadeOut(tween(140)) + androidx.compose.animation.shrinkVertically(spring(dampingRatio = 1f, stiffness = 600f)),
        ) {
            SourceBar(source, vm::setSource, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp)
                .onFocusChanged { sourcesFocused = it.hasFocus })
        }

        link?.let { target ->
            OpenLinkRow(target, query.trim(), onOpen = { submit(query) }, modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp))
        }
        when {
            !searching -> explore?.invoke()
            source == SearchSource.LIBRARY -> LibraryResults(query, library, libraryLists, contentPadding, currentVideoId, isPlaying, { releaseFocus(); onPlay(it) }, onPlayNext, onAddToQueue, { releaseFocus(); onOpenList(it) })
            source == SearchSource.ADDONS -> AddonResults(
                query, addons, recentAddon, contentPadding,
                onPick = { vm.onQueryChange(it) },
                onPlay = playHit,
            )
            submitted == null || submitted != query.trim() -> Typing(
                query = query,
                suggestions = suggestions,
                recent = recent,
                contentPadding = contentPadding,
                onPick = ::submit,
                onFill = vm::onQueryChange,
                live = live,
                currentVideoId = currentVideoId,
                isPlaying = isPlaying,
                onPlay = { releaseFocus(); onPlay(it) },
                onPlayNext = onPlayNext,
                onAddToQueue = onAddToQueue,
                onBrowse = { releaseFocus(); onBrowse(it) },
            )
            else -> Column {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(SearchFilter.entries) { f ->
                        FilterChip(selected = f == filter, onClick = { vm.setFilter(f) }, label = { Text(f.label) })
                    }
                }
                // Between a tap and its page being put together, nothing rather than the last page.
                shown?.takeIf { it.query == submitted && it.filter == filter }?.let { page ->
                    Results(page, contentPadding, currentVideoId, isPlaying, { releaseFocus(); onPlay(it) }, onPlayNext, onAddToQueue, { releaseFocus(); onBrowse(it) }, vm::retry,
                        more = moreResults, onLoadMore = vm::loadMore, onShowAll = vm::setFilter, onOpenList = { releaseFocus(); onOpenList(it) })
                }
            }
        }
    }
}

/** Both states occupy the same slot; focus changes only the glyph, never the field's layout. */
/** What the search text links to when it's a link (or an @handle) the app can open, else null. */
internal fun pastedLink(query: String): com.opentune.ui.LinkTarget? {
    val q = query.trim()
    // Only a link or a handle: a room code or a word in plain text is a search.
    if (!q.contains("://") && !(q.startsWith("@") && com.opentune.data.ChannelLink.isChannel(q))) return null
    return com.opentune.ui.Links.targetOf(q)
}

/** A row above the results offering to open the pasted link, named for where it leads. */
@Composable
private fun OpenLinkRow(target: com.opentune.ui.LinkTarget, text: String, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val channel = com.opentune.data.ChannelLink.channelUrl(text)
    val (title, detail) = when {
        channel != null -> "Open this channel" to channel.substringAfterLast('/')
        target is com.opentune.ui.LinkTarget.Song -> "Play this song" to "From the link"
        target is com.opentune.ui.LinkTarget.Resolve || target is com.opentune.ui.LinkTarget.Browse -> "Open this page" to "A playlist, podcast, album or channel"
        target is com.opentune.ui.LinkTarget.Elsewhere -> "Find this song" to "From another music service"
        target is com.opentune.ui.LinkTarget.SpotifyImport -> "Bring this over from Spotify" to "Opens the import"
        target is com.opentune.ui.LinkTarget.Together -> "Join this room" to "Listen together"
        else -> "Open this link" to text
    }
    androidx.compose.material3.Surface(
        onClick = onOpen,
        shape = AppShapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(ImageVector.vectorResource(AppIcons.Link), null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
            Column(Modifier.weight(1f).padding(start = 14.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.75f), maxLines = 1)
            }
            Icon(ImageVector.vectorResource(AppIcons.ChevronRight), null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

@Composable
internal fun SearchLeadingIcon(back: Boolean, onBack: () -> Unit, onSearch: () -> Unit) {
    IconButton(onClick = if (back) onBack else onSearch, modifier = Modifier.size(48.dp)) {
        androidx.compose.animation.Crossfade(back, modifier = Modifier.size(24.dp), animationSpec = tween(160), label = "searchLead") { showBack ->
            Icon(if (showBack) ImageVector.vectorResource(AppIcons.ArrowBack) else ImageVector.vectorResource(AppIcons.Search),
                if (showBack) "Back to Explore" else "Search", modifier = Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun Typing(
    query: String,
    suggestions: List<String>,
    recent: List<String>,
    contentPadding: PaddingValues,
    onPick: (String) -> Unit,
    onFill: (String) -> Unit,
    live: List<SearchResult> = emptyList(),
    currentVideoId: String? = null,
    isPlaying: Boolean = false,
    onPlay: (Song) -> Unit = {},
    onPlayNext: (Song) -> Unit = {},
    onAddToQueue: (Song) -> Unit = {},
    onBrowse: (BrowseItem) -> Unit = {},
) {
    // One of your own searches with the same words comes before YouTube Music's guesses.
    val again = remember(query, recent) { recentFor(query, recent) }
    LazyColumn(state = rememberSearchListState(), contentPadding = contentPadding, modifier = Modifier.fillMaxSize()) {
        if (query.isBlank()) {
            if (recent.isEmpty()) {
                item {
                    MessageState(
                        ImageVector.vectorResource(AppIcons.Search),
                        "Find something to play",
                        message = "Search for a song, artist, album or playlist.",
                        modifier = Modifier.padding(top = 48.dp),
                    )
                }
            } else {
                item {
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Recent searches", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        TextButton(onClick = AppSettings::clearRecentSearches) { Text("Clear all") }
                    }
                }
                items(recent) { q ->
                    QueryRow(q, ImageVector.vectorResource(AppIcons.History), onClick = { onPick(q) }) {
                        IconButton(onClick = { AppSettings.removeRecentSearch(q) }) { Icon(ImageVector.vectorResource(AppIcons.Close), "Remove") }
                    }
                }
            }
        } else {
            // A few ways to finish the words, then what they already find.
            items(again, key = { "r:$it" }) { q ->
                QueryRow(q, ImageVector.vectorResource(AppIcons.History), onClick = { onPick(q) }) {
                    IconButton(onClick = { onFill(q) }) {
                        Icon(ImageVector.vectorResource(AppIcons.NorthWest), "Use this", modifier = Modifier.size(20.dp))
                    }
                }
            }
            val others = suggestions.filter { s -> again.none { it.equals(s, ignoreCase = true) } }
            val shownSuggestions = if (live.isEmpty()) others else others.take(LIVE_SUGGESTIONS - again.size)
            items(shownSuggestions, key = { "s:$it" }) { s ->
                QueryRow(s, ImageVector.vectorResource(AppIcons.Search), onClick = { onPick(s) }) {
                    IconButton(onClick = { onFill(s) }) {
                        Icon(ImageVector.vectorResource(AppIcons.NorthWest), "Use this", modifier = Modifier.size(20.dp))
                    }
                }
            }
            if (live.isNotEmpty()) {
                item(key = "live-divider") {
                    androidx.compose.material3.HorizontalDivider(
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        thickness = 0.75.dp,
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                }
                items(live, key = { r ->
                    when (r) {
                        is SearchResult.TopTrack -> "lt:${r.song.videoId}"
                        is SearchResult.Track -> "lv:${r.song.videoId}"
                        is SearchResult.Browse -> "lb:${r.item.browseId}"
                        is SearchResult.Episode -> "le:${r.song.videoId}"
                    }
                }) { r ->
                    Box(Modifier.animateItem()) {
                        when (r) {
                            // As plain rows here: the big card is for the full results.
                            is SearchResult.TopTrack -> SongListItem(
                                song = r.song,
                                onClick = { onPlay(r.song) },
                                isCurrent = r.song.videoId == currentVideoId,
                                isPlaying = isPlaying,
                                onPlayNext = { onPlayNext(r.song) },
                                onAddToQueue = { onAddToQueue(r.song) },
                            )
                            is SearchResult.Track -> SongListItem(
                                song = r.song,
                                onClick = { onPlay(r.song) },
                                isCurrent = r.song.videoId == currentVideoId,
                                isPlaying = isPlaying,
                                onPlayNext = { onPlayNext(r.song) },
                                onAddToQueue = { onAddToQueue(r.song) },
                            )
                            is SearchResult.Browse -> BrowseRow(r.item, onClick = { onBrowse(r.item) })
                            is SearchResult.Episode -> EpisodeResult(r, onPlay)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QueryRow(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit, trailing: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 20.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text, Modifier.weight(1f).padding(horizontal = 16.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        trailing()
    }
}

@Composable
internal fun Results(
    page: ShownPage,
    contentPadding: PaddingValues,
    currentVideoId: String?,
    isPlaying: Boolean,
    onPlay: (Song) -> Unit,
    onPlayNext: (Song) -> Unit,
    onAddToQueue: (Song) -> Unit,
    onBrowse: (BrowseItem) -> Unit,
    onRetry: () -> Unit,
    more: MoreResults = MoreResults.NONE,
    onLoadMore: () -> Unit = {},
    onShowAll: (SearchFilter) -> Unit = {},
    onOpenList: (LibraryList) -> Unit = {},
) {
    val state = page.state
    if (state is UiState.Loading) {
        Column(Modifier.padding(top = 8.dp)) { repeat(8) { SongRowPlaceholder() } }
        return
    }
    if (state is UiState.Error && page.library == null) {
        Box(Modifier.fillMaxSize().padding(contentPadding), Alignment.Center) { ErrorState(state.message, onRetry) }
        return
    }
    val sections = (state as? UiState.Success)?.data ?: listOfNotNull(page.library)
    if (sections.isEmpty()) {
        MessageState(ImageVector.vectorResource(AppIcons.SearchOff), "No results", Modifier.padding(top = 48.dp), message = "Try different words or another filter.")
        return
    }
    val topSongs = remember(sections) { sections.flatMap { it.rows }.mapNotNull { it.song() }.take(3) }
    com.opentune.ui.components.PreloadCandidates("search", topSongs, immediate = true)
    LazyColumn(state = rememberSearchListState(page.query, page.filter), contentPadding = contentPadding, modifier = Modifier.fillMaxSize().padding(top = 8.dp)) {
        sections.forEach { section ->
            val mine = section.title == FROM_LIBRARY
            // The top result's card says what it is; a page of one kind says so on its filter.
            if (section.title != TOP_RESULT && (sections.size > 1 || mine)) {
                item(key = "h:${section.title}") {
                    SectionHeading(section.title, Modifier.animateItem(), onShowAll = section.all?.let { f -> { onShowAll(f) } })
                }
            }
            items(section.lists, key = { "l:${it.key}" }) { list ->
                Box(Modifier.animateItem()) { LibraryListRow(list) { onOpenList(list) } }
            }
            items(section.rows, key = { r ->
                when (r) {
                    is SearchResult.TopTrack -> "t:${r.song.videoId}"
                    is SearchResult.Track -> "${if (mine) "m" else "v"}:${r.song.videoId}"
                    is SearchResult.Browse -> "b:${r.item.browseId}"
                    is SearchResult.Episode -> "e:${r.song.videoId}"
                }
            }) { r ->
                Box(Modifier.animateItem()) {
                    when (r) {
                        is SearchResult.TopTrack -> TopResult(r.song, onPlay = { onPlay(r.song) }, isCurrent = r.song.videoId == currentVideoId)
                        is SearchResult.Track -> SongListItem(
                            song = r.song,
                            onClick = { onPlay(r.song) },
                            isCurrent = r.song.videoId == currentVideoId,
                            isPlaying = isPlaying,
                            onPlayNext = { onPlayNext(r.song) },
                            onAddToQueue = { onAddToQueue(r.song) },
                        )
                        is SearchResult.Browse -> BrowseRow(r.item, onClick = { onBrowse(r.item) }, top = section.title == TOP_RESULT)
                        is SearchResult.Episode -> EpisodeResult(r, onPlay)
                    }
                }
            }
        }
        // Offline, say, with only the library's matches to show: why there's nothing else.
        if (state is UiState.Error) item(key = "error") { Box(Modifier.fillMaxWidth().padding(top = 24.dp), Alignment.Center) { ErrorState(state.message, onRetry) } }
        // The next page, asked for as the end of the list comes into view.
        when (more) {
            MoreResults.MORE -> item(key = "more") {
                androidx.compose.runtime.LaunchedEffect(page.read) { onLoadMore() }
                SongRowPlaceholder()
            }
            MoreResults.LOADING -> item(key = "more") { SongRowPlaceholder() }
            MoreResults.FAILED -> item(key = "more-failed") {
                TextButton(onClick = onLoadMore, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Text("Couldn't load more results. Retry")
                }
            }
            MoreResults.NONE -> Unit
        }
    }
}

/** A section's name, with "Show all" where there is a page of just its kind. */
@Composable
private fun SectionHeading(title: String, modifier: Modifier = Modifier, onShowAll: (() -> Unit)? = null) {
    Row(modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp).height(48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        if (onShowAll != null) TextButton(onClick = onShowAll) { Text("Show all", style = MaterialTheme.typography.labelLarge) }
    }
}

@Composable
private fun TopResult(song: Song, onPlay: () -> Unit, isCurrent: Boolean = false) {
    Surface(
        onClick = onPlay,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).readyOnPress(song),
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Artwork(song.thumbnailUrl.artworkAt(CARD_ART_PX), Modifier.size(84.dp), MaterialTheme.shapes.medium)
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Text(TOP_RESULT, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.7f))
                Text(
                    song.title,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    // The song that's playing reads in the accent, as it does in the rows.
                    color = if (isCurrent) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Unspecified,
                )
                com.opentune.ui.components.SubtitleLine(song.artist, explicit = song.isExplicit == true, color = MaterialTheme.colorScheme.onSecondaryContainer)
            }
            FilledIconButton(onClick = onPlay, modifier = Modifier.size(48.dp)) { Icon(ImageVector.vectorResource(AppIcons.PlayArrow), "Play") }
        }
    }
}

/** An episode plays from here, and is kept as one: its place is remembered, as from the podcast pages. */
@Composable
private fun EpisodeResult(episode: SearchResult.Episode, onPlay: (Song) -> Unit) {
    val song = episode.song
    BrowseRow(
        BrowseItem("MPED${song.videoId}", song.title, episode.subtitle, song.thumbnailUrl, BrowseType.OTHER, explicit = song.isExplicit == true),
        onClick = {
            com.opentune.data.podcasts.Podcasts.starting(com.opentune.data.podcasts.PodcastEpisode(
                song.videoId, song.title, song.artist, showBrowseId = episode.showId, thumbnailUrl = song.thumbnailUrl, published = episode.published,
            ))
            onPlay(song)
        },
        kind = "Podcast",
    )
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun BrowseRow(item: BrowseItem, onClick: () -> Unit, top: Boolean = false, kind: String? = null) {
    // Albums and playlists open their long-press menu, lifted out where the row is.
    val list = if (item.type == BrowseType.ALBUM || item.type == BrowseType.PLAYLIST)
        com.opentune.ui.components.MenuList(item.browseId, item.title, item.subtitle, item.thumbnailUrl, item.type) else null
    val anchor = remember { com.opentune.ui.components.MenuAnchor() }
    val view = androidx.compose.ui.platform.LocalView.current
    val haptics = com.opentune.ui.components.rememberHaptics()
    var menuOpen by remember { androidx.compose.runtime.mutableStateOf(false) }
    val at = anchor.rect
    val round = item.type == BrowseType.ARTIST
    // An album's or playlist's page grows out of its cover (see CoverMorph).
    val morph = com.opentune.ui.components.rememberCoverMorph(list?.let { item.browseId }, MaterialTheme.shapes.small)
    if (menuOpen && list != null && at != null) {
        com.opentune.ui.components.CollectionContextMenu(list, at, onDismiss = { menuOpen = false }) {
            Row(Modifier.fillMaxSize().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Artwork(item.thumbnailUrl.artworkAt(ROW_ART_PX), Modifier.size(52.dp), shape = MaterialTheme.shapes.small)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                    com.opentune.ui.components.SubtitleLine(item.subtitle, explicit = item.explicit)
                }
            }
        }
    }
    // The page's best answer, on the card a top song has.
    val ink = if (top) MaterialTheme.colorScheme.onSecondaryContainer else Color.Unspecified
    Row(
        Modifier.fillMaxWidth()
            .then(if (top) Modifier.padding(horizontal = 16.dp, vertical = 8.dp).clip(MaterialTheme.shapes.large).background(MaterialTheme.colorScheme.secondaryContainer) else Modifier)
            .then(if (list != null) Modifier.menuAnchor(anchor, view) else Modifier)
            .then(Modifier.menuClickable(onClick = { morph?.tap(); onClick() }, onLongClick = list?.let { { haptics.press(); menuOpen = true } }))
            .then(if (top) Modifier.padding(14.dp) else Modifier.padding(horizontal = 16.dp, vertical = 6.dp)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Artwork(
            item.thumbnailUrl.artworkAt(if (top) CARD_ART_PX else ROW_ART_PX),
            Modifier.size(if (top) 84.dp else 52.dp).coverMorphCard(morph),
            shape = if (round) CircleShape else MaterialTheme.shapes.small,
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            if (top) Text(TOP_RESULT, style = MaterialTheme.typography.labelMedium, color = ink.copy(alpha = 0.7f))
            Text(item.title, maxLines = if (top) 2 else 1, overflow = TextOverflow.Ellipsis, color = ink,
                style = if (top) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyLarge)
            if (top) com.opentune.ui.components.SubtitleLine(item.subtitle, explicit = item.explicit, color = ink)
            else com.opentune.ui.components.SubtitleLine(item.subtitle, explicit = item.explicit)
        }
        if (top) Icon(ImageVector.vectorResource(AppIcons.ChevronRight), null, tint = ink)
        else Box(
            Modifier.clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
            Text(
                kind ?: when (item.type) {
                    BrowseType.ALBUM -> "Album"
                    BrowseType.ARTIST -> "Artist"
                    BrowseType.PLAYLIST -> "Playlist"
                    BrowseType.OTHER -> "Open"
                },
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}


/** How many suggestions stay above the live results. */
private const val LIVE_SUGGESTIONS = 3

/** YouTube, Library or Add-ons: one rounded track, the chosen one lit on a pill that slides to it. */
@Composable
internal fun SourceBar(selected: SearchSource, onSelect: (SearchSource) -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    androidx.compose.foundation.layout.BoxWithConstraints(
        modifier.fillMaxWidth().height(48.dp).clip(AppShapes.medium).background(colors.surfaceContainerHigh).padding(4.dp),
    ) {
        val segment = maxWidth / SearchSource.entries.size
        val at by androidx.compose.animation.core.animateDpAsState(segment * selected.ordinal, spring(dampingRatio = 0.85f, stiffness = 500f), label = "sourcePill")
        // Moved in the layout step: read here, it redrew the whole bar every frame of the slide.
        Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(at.roundToPx(), 0) }.width(segment).fillMaxHeight().clip(AppShapes.small).background(colors.onSurface))
        Row(Modifier.fillMaxSize()) {
            SearchSource.entries.forEach { s ->
                val on = s == selected
                val text by androidx.compose.animation.animateColorAsState(if (on) colors.surface else colors.onSurfaceVariant, label = "sourceText")
                Box(
                    Modifier.weight(1f).fillMaxHeight().clip(AppShapes.small)
                        // Not focusable, so tapping a tab leaves the keyboard and the bar as they are.
                        .pointerInput(s) { detectTapGestures { onSelect(s) } }
                        .semantics { role = Role.Tab; this.selected = on; contentDescription = s.label },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(s.label, style = MaterialTheme.typography.titleSmall, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium, color = text)
                }
            }
        }
    }
}

@Composable
private fun SourceHint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 36.dp),
    )
}

/**
 * What in your library matches: playlists and saved albums by name first,
 * then songs that are liked, in your playlists, downloaded, or in the Local
 * Music folder.
 */
@Composable
private fun LibraryResults(
    query: String,
    found: List<Song>?,
    lists: List<LibraryList>,
    contentPadding: PaddingValues,
    currentVideoId: String?,
    isPlaying: Boolean,
    onPlay: (Song) -> Unit,
    onPlayNext: (Song) -> Unit,
    onAddToQueue: (Song) -> Unit,
    onOpenList: (LibraryList) -> Unit,
) {
    LazyColumn(state = rememberSearchListState(), contentPadding = contentPadding, modifier = Modifier.fillMaxSize()) {
        if (query.isNotBlank() && found != null && lists.isNotEmpty()) {
            item(key = "lib:lists") { LibraryHeading("Playlists") }
            items(lists, key = { "lib:${it.key}" }) { list -> LibraryListRow(list) { onOpenList(list) } }
            if (found.isNotEmpty()) item(key = "lib:songs") { LibraryHeading("Songs") }
        }
        when {
            query.isBlank() || found == null -> item { SourceHint("Search your playlists, liked songs, downloads and the songs in your Local Music folder.") }
            found.isEmpty() && lists.isEmpty() -> item { SourceHint(com.opentune.i18n.Tr.f("Nothing in your library matches \"{0}\".", query.trim())) }
            else -> items(found, key = { "lib:${it.videoId}" }) { song ->
                SongListItem(
                    song = song,
                    onClick = { onPlay(song) },
                    isCurrent = song.videoId == currentVideoId,
                    isPlaying = isPlaying,
                    onPlayNext = { onPlayNext(song) },
                    onAddToQueue = { onAddToQueue(song) },
                )
            }
        }
    }
}

@Composable
private fun LibraryHeading(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp))
}

@Composable
private fun LibraryListRow(list: LibraryList, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (list.coverUrl != null || list.songCovers.isEmpty()) {
            com.opentune.ui.components.Artwork(list.coverUrl, Modifier.size(52.dp), AppShapes.small)
        } else {
            com.opentune.ui.components.PlaylistCover(list.title, list.songCovers, Modifier.size(52.dp))
        }
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(list.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(list.subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** What your add-ons found, each with its own cover, quality and length; and the searches made here before. */
@Composable
private fun AddonResults(
    query: String,
    found: com.opentune.data.model.UiState<List<AddonHit>>?,
    recent: List<String>,
    contentPadding: PaddingValues,
    onPick: (String) -> Unit,
    onPlay: (AddonHit) -> Unit,
) {
    LazyColumn(state = rememberSearchListState(), contentPadding = contentPadding, modifier = Modifier.fillMaxSize()) {
        if (query.isBlank() || found == null) {
            if (recent.isEmpty()) {
                item { SourceHint("Search every enabled add-on at once. The song you pick starts on that add-on's stream.") }
            } else {
                item {
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Recent searches", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        TextButton(onClick = AppSettings::clearRecentAddonSearches) { Text("Clear all") }
                    }
                }
                items(recent, key = { "ar:$it" }) { q ->
                    QueryRow(q, ImageVector.vectorResource(AppIcons.History), onClick = { onPick(q) }) {
                        IconButton(onClick = { AppSettings.removeRecentAddonSearch(q) }) { Icon(ImageVector.vectorResource(AppIcons.Close), "Remove") }
                    }
                }
            }
            return@LazyColumn
        }
        when (found) {
            is com.opentune.data.model.UiState.Loading -> items(6, key = { "ap$it" }) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    com.opentune.ui.components.Placeholder(Modifier.size(56.dp), AppShapes.small)
                    Spacer(Modifier.width(14.dp))
                    com.opentune.ui.components.Placeholder(Modifier.weight(1f).height(18.dp), AppShapes.extraSmall)
                }
            }
            is com.opentune.data.model.UiState.Error -> item { SourceHint(found.message) }
            is com.opentune.data.model.UiState.Success ->
                if (found.data.isEmpty()) item { SourceHint(com.opentune.i18n.Tr.f("None of your add-ons has \"{0}\".", query.trim())) }
                else items(found.data, key = { "ah:${it.addon.key}:${it.track.id}" }) { hit -> AddonRow(hit, onClick = { onPlay(hit) }) }
        }
    }
}

@Composable
internal fun AddonRow(hit: AddonHit, onClick: () -> Unit) {
    val t = hit.track
    val colors = MaterialTheme.colorScheme
    val codec = t.format.lowercase()
    val quality = if (codec.isBlank() || codec in setOf("flac", "alac", "wav", "pcm")) "Lossless" else codec.uppercase()
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        com.opentune.ui.components.Artwork(t.artwork, Modifier.size(56.dp), AppShapes.small)
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(t.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(ImageVector.vectorResource(AppIcons.GraphicEq), null, Modifier.size(14.dp), tint = colors.onSurfaceVariant)
                Text(
                    listOf(quality, t.artist.ifBlank { hit.manifest.name }).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }
        }
        if (t.durationMs > 0) {
            val secs = t.durationMs / 1000
            Text("%d:%02d".format(secs / 60, secs % 60), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 10.dp))
        }
    }
}
