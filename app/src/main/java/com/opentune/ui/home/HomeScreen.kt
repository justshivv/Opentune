package com.opentune.ui.home

import com.opentune.ui.theme.AppShapes

import kotlinx.coroutines.launch
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyHorizontalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.Spacer
import com.opentune.ui.theme.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.opentune.data.account.AccountStore
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.blur
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opentune.data.MusicRepository
import com.opentune.data.ContentFilter
import com.opentune.data.history.History
import com.opentune.data.model.CARD_ART_PX
import com.opentune.data.model.HomeShelf
import com.opentune.data.model.ROW_ART_PX
import com.opentune.data.model.ShelfItem
import com.opentune.data.model.Song
import com.opentune.data.model.TILE_ART_PX
import com.opentune.data.model.UiState
import com.opentune.data.model.WASH_ART_PX
import com.opentune.data.model.artworkAt
import com.opentune.data.settings.AppSettings
import com.opentune.ui.browse.SongActions
import com.opentune.ui.components.SongRowPlaceholder
import com.opentune.ui.components.Artwork
import com.opentune.ui.components.ErrorState
import com.opentune.ui.components.GlassIconButton
import com.opentune.ui.components.ItemCard
import com.opentune.ui.components.HomeShellConfig
import com.opentune.ui.components.HomeShellSection
import com.opentune.ui.components.ShellCard
import com.opentune.ui.components.ShellCards
import com.opentune.ui.components.ShellDaylist
import com.opentune.ui.components.ShellQuickPicks
import com.opentune.ui.components.ShellSpeedDial
import com.opentune.ui.components.ShellStreaks
import com.opentune.ui.components.ShellVideos
import com.opentune.ui.components.HomeShellSections
import com.opentune.ui.components.SectionHeader
import com.opentune.ui.components.homeShellSections
import com.opentune.ui.components.Shelf
import com.opentune.ui.components.ShelfPlaceholder
import com.opentune.ui.components.SongListItem
import com.opentune.ui.rememberLoader
import com.opentune.ui.opens
import com.opentune.ui.toSong
import com.opentune.ui.type
import com.opentune.ui.cardMenu
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

/**
 * Home's [com.opentune.ui.ScreenCache] key: one per recommendation engine, and per country
 * and language ([MusicRepository.homeLocale]), so another country's Home is never shown as this one's.
 */
internal fun homeCacheKey(
    recommender: com.opentune.data.settings.Recommender = AppSettings.playback.value.recommender,
    locale: String = MusicRepository.homeLocale(),
): String = "home:${recommender.name}:$locale"

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    contentPadding: PaddingValues,
    actions: SongActions,
    onItemClick: (ShelfItem) -> Unit,
    onOpenSettings: () -> Unit,
    /** Opens the page that names a song from what the microphone hears. */
    onRecognize: (() -> Unit)? = null,
    /** The full player is open over the page, so nothing on it needs to move. */
    covered: Boolean = false,
    /** Opens every Speed dial pick on a page of its own. */
    onOpenSpeedDial: () -> Unit = {},
    /** Opens Downloads, from its songs shown here while offline. */
    onOpenDownloads: (() -> Unit)? = null,
) {
    val platform = "android"
    val runtime by com.opentune.data.config.RemoteConfig.state.collectAsState()
    val festival = rememberFestivalPrompt()
    val playback by AppSettings.playback.collectAsState()
    val loader = rememberLoader(homeCacheKey(playback.recommender)) { MusicRepository.home() }
    val liveState by loader.state.collectAsState()
    // While the opening holds, Home keeps the face it first composed (cached
    // shelves or placeholders): no swap pops in mid-dive. It catches up the
    // moment the gate opens.
    val openingHold by com.opentune.data.OpeningGate.holding.collectAsState()
    var state by remember { mutableStateOf(liveState) }
    LaunchedEffect(liveState, openingHold) { if (!openingHold) state = liveState }
    // While the opening holds, the list below is the top and static bones only:
    // no real section composes until the gate opens, so the mark's frames never
    // compete with section composition, cover decodes or row layout. Everything
    // above keeps loading underneath exactly as before; only composition waits.
    // The stage is read once from the gate at first composition, so a Home
    // composed after the opening (a tab return, a deep link, a recreate) shows
    // its sections at once and the cascade never replays. At gate-open the top
    // sections compose first and the ordered rows one frame later: a capped,
    // once-only cascade instead of the whole page in the landing frame. The
    // list itself still composes only what is visible.
    var sectionStage by remember {
        androidx.compose.runtime.mutableIntStateOf(if (openingHold) 0 else 2)
    }
    LaunchedEffect(openingHold) {
        if (!openingHold && sectionStage == 0) {
            sectionStage = 1
            com.opentune.data.OpeningTrace.markSectionsComposed()
            androidx.compose.runtime.withFrameNanos { }
            sectionStage = 2
        }
    }
    val refreshing by loader.refreshing.collectAsState()
    // New picks shown as soon as they're made, while the rest of the page reloads. They stay
    // until the next refresh: YouTube Music's own Quick picks, the same every time, showed
    // first and were swapped for these a few seconds later.
    val pickScope = androidx.compose.runtime.rememberCoroutineScope()
    val fresh = remember(pickScope) { FreshPicks(pickScope) }
    // Pulling Home down also shuffles the rows below its top (see HomeLayout).
    var shuffleTurn by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableIntStateOf(0) }
    // [reorder] for a refresh asked for (a pull, Home tapped again); the quiet one after a
    // listen keeps the rows where they are, so they don't move about under the finger.
    val reloadHome: (reorder: Boolean) -> Unit = { reorder ->
        if (reorder) shuffleTurn++
        fresh.refresh(MusicRepository.refreshPicks())
        loader.reload(keepContent = true)
    }
    val refreshHome: () -> Unit = {
        reloadHome(true)
        // A pull also asks the dashboard again, so a banner just published shows at once.
        pickScope.launch { com.opentune.data.config.RemoteConfig.refresh(force = true) }
    }
    val moreAll by MusicRepository.homeMore.collectAsState()
    val library by AppSettings.library.collectAsState()
    val hideExplicit = library.hideExplicit
    // What the user hid is taken off every song shelf and out of the mixes.
    val hidden by com.opentune.data.library.LibraryStore.hidden.collectAsState()
    val more = remember(moreAll, hideExplicit, hidden) { hidden.shelves(ContentFilter.shelves(moreAll, hideExplicit)) }
    // A new listen refreshes Home quietly, at most once a minute (see the
    // watch below); it collects the history itself, so a listen no longer
    // recomposes the whole screen to be noticed.
    ListeningWatch(
        covered = covered,
        onPicksOnly = { fresh.refresh(MusicRepository.refreshPicks()) },
        onReloadQuiet = { reloadHome(false) },
    )
    // Not saved with the page: a page opened from inside it (an artist, from a
    // song's menu) is left with one back press, not one that brings the list up again.
    var historyOpen by remember { mutableStateOf(false) }
    // Kept, not worked out again on every recomposition (a listen, the clock, a scroll's covers):
    // a new list each time also made the arrangement below run again each time.
    val first = remember(state, hidden, hideExplicit) {
        (state as? UiState.Success<List<HomeShelf>>)?.data?.let { hidden.shelves(ContentFilter.shelves(it, hideExplicit)) }.orEmpty()
    }
    // Podcasts turned off in Settings: YouTube Music's podcast rows are left off Home too (issue 65).
    val ui by AppSettings.ui.collectAsState()
    val podcastsOn = ui.podcasts
    val feed = remember(first, more, podcastsOn) {
        val all = arrangeHomeShelves(withoutPodcasts(first + more, !podcastsOn))
        // The personal picks join through the later shelves now, not the
        // first page: when they are here they are the quick picks, wherever
        // they arrived. Otherwise the first page's own shelf stands, as
        // before, so a later page's song row never takes its place.
        val personal = all.quickPicks?.takeIf { shelf ->
            shelf.title.startsWith(com.opentune.data.reco.HomeSeed.TITLE_PREFIX, ignoreCase = true) ||
                    shelf.title.startsWith("Because you played", ignoreCase = true)
        }
        all.copy(
            quickPicks = personal
                ?: arrangeHomeShelves(withoutPodcasts(first, !podcastsOn)).quickPicks
                ?: all.quickPicks,
        )
    }
    // Each section's collectors live in a child of their own (below), writing
    // the section's value into a holder this body never reads: a publish then
    // recomposes that section's item, and the collector that made it, not the
    // whole screen. The order below needs only whether each personal row is
    // there, so presence is a derived boolean per row and the body recomposes
    // when a row appears or goes, not on every publish inside it. What stays
    // here is what the screen itself is made of: the feed and its shelves, the
    // section switches and titles, what is hidden, and the loader's state.
    val recentsHolder = remember { mutableStateOf<List<Song>>(emptyList()) }
    val speedDialHolder = remember { mutableStateOf<List<ShelfItem>>(emptyList()) }
    val mixesHolder = remember { mutableStateOf<List<com.opentune.data.history.DailyMixes.Mix>>(emptyList()) }
    val genreMixesHolder = remember { mutableStateOf<List<com.opentune.data.history.DailyMixes.Mix>>(emptyList()) }
    val discoverHolder = remember { mutableStateOf<List<com.opentune.data.history.DailyMixes.Mix>>(emptyList()) }
    val spotifyMixesHolder = remember { mutableStateOf<List<com.opentune.data.history.DailyMixes.Mix>>(emptyList()) }
    val daylistHolder = remember { mutableStateOf<com.opentune.data.history.DailyMixes.Mix?>(null) }
    val badgesHolder = remember { mutableStateOf<List<com.opentune.data.history.Streaks.Badge>>(emptyList()) }
    val communityHolder = remember { mutableStateOf(false) }
    val mixesPresent by remember { derivedStateOf { mixesHolder.value.isNotEmpty() } }
    val genrePresent by remember { derivedStateOf { genreMixesHolder.value.isNotEmpty() } }
    val discoverPresent by remember { derivedStateOf { discoverHolder.value.isNotEmpty() } }
    val spotifyPresent by remember { derivedStateOf { spotifyMixesHolder.value.isNotEmpty() } }
    val communityPresent by remember { derivedStateOf { communityHolder.value } }
    RecentsCollector(recentsHolder, hideExplicit)
    SpeedDialCollector(speedDialHolder, hideExplicit, feed.speedDial?.items.orEmpty())
    MixesCollector(mixesHolder)
    GenreMixesCollector(genreMixesHolder)
    GenreLearning()
    DaylistCollector(daylistHolder)
    DiscoverCollector(discoverHolder)
    BadgesCollector(badgesHolder)
    SpotifyMixesCollector(spotifyMixesHolder, ui.spotifyMixes)
    CommunityCollector(communityHolder, runtime.playlists.map { it.id })
    AccountWatch { loader.reload(keepContent = true) }
    // Read only inside the top and Speed dial items below, so an account
    // publish recomposes those items, never this body.
    val account by AccountStore.account.collectAsState()

    val page = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val app = LocalActivityLifecycle()
    if (historyOpen) {
        // Going to another page from inside the list closes it at once, rather
        // than leaving it over the new page while Home slides away. The app
        // merely going to the background leaves it open.
        LaunchedEffect(page, app) {
            val resumed = androidx.lifecycle.Lifecycle.State.RESUMED
            combine(page.currentStateFlow, app?.currentStateFlow ?: flowOf(resumed)) { p, a -> a.isAtLeast(resumed) && !p.isAtLeast(resumed) }
                .first { it }
            historyOpen = false
        }
        com.opentune.ui.components.FloatingCard(
            onDismiss = { historyOpen = false },
            contentPadding = PaddingValues(0.dp),
            expandable = true,
            fitContent = true,
            fullFraction = 1f,
        ) {
            val recents = recentsHolder.value
            if (recents.isEmpty()) Text(com.opentune.ui.theme.tr("Your recently played songs will appear here"), Modifier.padding(24.dp))
            else Recents(recents, ui.recentsAsGrid, actions) {
                AppSettings.updateUi { it.copy(recentsAsGrid = !it.recentsAsGrid) }
            }
        }
    }

    // One or two of the big cards below move their cover while the page sits still.
    // Moving covers hold still while the opening plays, as they do under the player.
    val covers = rememberMovingCovers(LocalLayoutDirection.current == LayoutDirection.Rtl, covered || openingHold)
    val listState = rememberLazyListState()
    // The recogniser goes in the tab pill, before the account (whose button brings its own menu and update dot).
    val tabPill = com.opentune.ui.components.rememberTabPill {
        if (onRecognize != null) {
            IconButton(onClick = onRecognize) {
                Icon(ImageVector.vectorResource(AppIcons.GraphicEq), "Name a song playing nearby")
            }
        }
    }
    LaunchedEffect(listState, covers) {
        snapshotFlow { listState.isScrollInProgress }.collect { covers.pageScrolling = it }
    }
    // Home tapped again: back up to the top, and the page refreshes with its pull mark.
    LaunchedEffect(listState) {
        com.opentune.ui.TabEvents.reselected.collect { r ->
            if (r != "home") return@collect
            if (listState.firstVisibleItemIndex > 12) listState.scrollToItem(6)
            listState.animateScrollToItem(0)
            refreshHome()
        }
    }

    // Which rows are on, and the order of the ones below Home's top (see homeOrder).
    val on = runtime.sections.filter { it.enabled }.associateBy { it.id }
    val personal = buildList {
        if ("mixes" in on && mixesPresent) add(com.opentune.data.reco.HomeLayout.Personal("mixes", 1.0))
        if ("mixes" in on && genrePresent) add(com.opentune.data.reco.HomeLayout.Personal("genres", 0.9))
        if ("mixes" in on && discoverPresent) add(com.opentune.data.reco.HomeLayout.Personal("discover", 0.8))
        if ("spotify-mixes" in on && spotifyPresent) add(com.opentune.data.reco.HomeLayout.Personal("spotify", 0.7))
        if ("featured-playlists" in on && communityPresent) add(com.opentune.data.reco.HomeLayout.Personal("community", 0.3))
    }
    val shelves = if ("recommendations" in on && state is UiState.Success) (if (ui.liteMode) feed.cards.take(LITE_SHELVES) else feed.cards) else emptyList()
    val order = homeOrder(personal, shelves, shuffleTurn)
    // Shelves without repeats, in the order they're shown: a card already higher up is left off.
    val (shownShelves, shelfKeys) = remember(order, shelves) {
        val ids = order.filter { it.startsWith(SHELF_ID) && shelves.getOrNull(it.removePrefix(SHELF_ID).toIntOrNull() ?: -1) != null }
        val clean = com.opentune.data.reco.HomeLayout.withoutRepeats(ids.map { shelves[it.removePrefix(SHELF_ID).toInt()] })
        // A shelf keeps its identity when a publish inserts or reorders rows
        // around it: keyed by what the shelf is, never by where it sits. The
        // same shelf twice over is told apart by occurrence, and only then.
        val seen = mutableMapOf<String, Int>()
        // A null shelf is one repeats left too thin to show, so it gets no key.
        val keys = ids.zip(clean).mapNotNull { (id, shelf) ->
            val shown = shelf ?: return@mapNotNull null
            val base = shown.dedupeKey()
            val occurrence = seen.getOrPut(base) { 0 }.also { seen[base] = it + 1 }
            id to if (occurrence == 0) base else "$base#$occurrence"
        }.toMap()
        ids.zip(clean).toMap() to keys
    }
    com.opentune.ui.components.MarkRefreshBox(
        isRefreshing = refreshing,
        onRefresh = refreshHome,
        modifier = Modifier.fillMaxSize(),
    ) {
        LazyColumn(state = listState, contentPadding = contentPadding, modifier = Modifier.fillMaxSize().nestedScroll(covers.scrollWatch)) {
            item(key = "top", contentType = "top") {
                // A greeting for the time of day, by name when signed in, with the
                // account (and settings) one tap away on the right.
                // Read again each time Home comes back into view: kept from the morning,
                // it still said good morning at night.
                val shownAt by page.currentStateFlow.collectAsState()
                val hour = remember(shownAt.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                    java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
                }
                val greeting = when (hour) {
                    in 5..11 -> "Good morning"
                    in 12..16 -> "Good afternoon"
                    in 17..21 -> "Good evening"
                    else -> "Late night"
                }
                // A name only when there really is one: the signed-in account's. The name typed
                // for Listen together is how friends in a room see you; it isn't a profile name and
                // has no setting of its own, so it stays in the room (issue 45).
                val firstName = account?.name
                    ?.substringBefore(' ')?.trim()?.takeIf { it.isNotBlank() }
                Column(
                    Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars)
                        .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 8.dp),
                ) {
                    // The greeting sits right over the name, the buttons beside the pair.
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f)) {
                            if (com.opentune.ui.components.posterLayout()) {
                                // The Poster layout: the greeting in spaced capitals over the name, heavy and large.
                                if (firstName != null) com.opentune.ui.components.PosterCaps(com.opentune.ui.theme.tr(greeting), style = MaterialTheme.typography.labelLarge,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Start)
                                Text(
                                    firstName ?: com.opentune.ui.theme.tr(greeting),
                                    style = MaterialTheme.typography.displaySmall.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Black, letterSpacing = (-0.5).sp),
                                    maxLines = 2,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = if (firstName != null) 6.dp else 0.dp),
                                )
                            } else if (firstName != null) {
                                Text(com.opentune.ui.theme.tr(greeting), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                                Text(
                                    firstName,
                                    style = MaterialTheme.typography.displaySmall,
                                    maxLines = 2,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            } else {
                                Text(com.opentune.ui.theme.tr(greeting), style = MaterialTheme.typography.displaySmall, maxLines = 2)
                            }
                        }
                        // The recogniser and the account share the tab pages' top-right pill, which
                        // the app holds still over the pages; its room is kept here.
                        com.opentune.ui.components.TabPillSlot(tabPill, onOpenSettings, buttons = if (onRecognize != null) 1 else 0)
                    }
                }
            }
            if (sectionStage == 0) item(key = "opening-bones", contentType = "opening-bones") {
                OpeningBones(
                    HomeShellConfig(
                        poster = ui.pageLayout == com.opentune.data.settings.PageLayout.POSTER,
                        materialLook = ui.materialLook,
                        streaks = ui.homeStreaks,
                        speedDial = ui.speedDial && "speed-dial" in on,
                        daylist = ui.homeDaylist,
                        quickPicks = "quick-picks" in on,
                        mixes = "mixes" in on,
                        recommendations = "recommendations" in on,
                        liteMode = ui.liteMode,
                        podcasts = ui.podcasts,
                        speedDialTitle = runtime.title("speed-dial", "Speed dial"),
                        quickPicksTitle = runtime.title("quick-picks", "Quick picks"),
                        mixesTitle = runtime.title("mixes", "Made for you today"),
                    ),
                    firstName = account?.name?.substringBefore(' ')?.trim()
                        ?.takeIf { it.isNotBlank() },
                    seed = (state as? UiState.Success<List<HomeShelf>>)?.data
                        ?.let { it + more },
                )
            }
            // Offline, what still plays comes first.
            if (sectionStage >= 1) item(key = "offline-downloads", contentType = "offline-downloads") {
                com.opentune.ui.library.OfflineDownloads(actions, onOpenDownloads)
            }
            if (sectionStage >= 1 && ui.homeStreaks) item(key = "streaks", contentType = "streaks") { val badges = badgesHolder.value; if (badges.isNotEmpty()) StreakPills(badges) }
            // One card at a time above the music, so it starts on the first screen: the festival
            // corner first, then the dashboard's banners (Discord's last), once the corner is known empty.
            if (sectionStage >= 1) item(key = "festival", contentType = "festival") { FestivalCard(festival) }
            if (sectionStage >= 1) item(key = "remote-banner", contentType = "banner") {
                val closedBanners by com.opentune.data.config.HomeDismissals.banners.collectAsState()
                val banner = if (festival.showing || !festival.loaded) null
                else homeBanner(runtime.banners.filter { platform in it.platforms && it.id !in closedBanners }, runtime.discord)
                if (banner != null) key(banner.id) { RemoteBannerCard(banner) }
            }
            // Home's top stays put: Speed dial, the daylist, Quick picks. Under it, the rows made
            // for you and YouTube Music's shelves in an order of their own (see HomeLayout).
            if (sectionStage >= 1 && "speed-dial" in on && ui.speedDial) item(key = "speed-dial", contentType = "speed-dial") {
                val speedDial = speedDialHolder.value
                if (speedDial.size >= SPEED_DIAL_MIN) SpeedDialSection(speedDial,
                    strapline = feed.speedDial?.subtitle?.takeIf { it.isNotBlank() } ?: account?.name?.substringBefore(' ').orEmpty(),
                    avatarUrl = account?.thumbnailUrl, onItemClick = onItemClick, onOpenAll = onOpenSpeedDial,
                    title = runtime.title("speed-dial", "Speed dial"))
            }
            if (sectionStage >= 1 && "mixes" in on && ui.homeDaylist) item(key = "daylist", contentType = "daylist") {
                val daylist = daylistHolder.value
                if (daylist != null) DaylistHero(daylist) {
                    com.opentune.data.reco.HomeEngagement.record("daylist")
                    actions.playAll(daylist.songs, 0, false, daylist.title)
                }
            }
            if (sectionStage >= 1 && "quick-picks" in on) item(key = "quick-picks", contentType = "quick-picks") {
                val historyAction: @Composable () -> Unit = {
                    IconButton(onClick = { historyOpen = true }, modifier = Modifier.size(48.dp)) {
                        Icon(ImageVector.vectorResource(AppIcons.History), "Recently played", Modifier.size(22.dp))
                    }
                }
                val title = runtime.title("quick-picks", "Quick picks")
                val picks = fresh.shelf ?: feed.quickPicks
                // Quick picks sits at Home's top: no Poster hairline above it.
                // A loading row only when there's nothing to show yet: the picks on hand stay up
                // while Home refreshes behind them (on opening, after a listen, on a pull).
                if (picks == null && (refreshing || fresh.pending)) SongRowPlaceholder()
                else if (picks != null) QuickPicks(picks.copy(title = title, subtitle = ""), onItemClick, historyAction, rule = false)
                else SectionHeader(title, action = historyAction, rule = false)
            }
            if (sectionStage >= 2) order.forEach { id ->
                when {
                    id == "mixes" -> item(key = "mixes", contentType = "mixes") {
                        val mixes = mixesHolder.value
                        val seededOnly = mixes.all { it.id.startsWith("seed:") }
                        MixesShelf(mixes, actions, if (seededOnly) "From the artists you follow, until you've played more" else MIXES_LINE,
                            title = runtime.title("mixes", "Made for you today"), onPlay = { com.opentune.data.reco.HomeEngagement.record("mixes") })
                    }
                    id == "genres" -> item(key = "genre-mixes", contentType = "mixes") {
                        MixesShelf(genreMixesHolder.value, actions, GENRE_MIXES_LINE, title = "Your genres", onPlay = { com.opentune.data.reco.HomeEngagement.record("genres") })
                    }
                    id == "discover" -> item(key = "discover-mixes", contentType = "mixes") {
                        MixesShelf(discoverHolder.value, actions, DISCOVER_LINE, title = "Discover by genre", onPlay = { com.opentune.data.reco.HomeEngagement.record("discover") })
                    }
                    id == "spotify" -> item(key = "spotifyMixes", contentType = "mixes") {
                        MixesShelf(spotifyMixesHolder.value, actions, "Spotify's mixes for you, from your likes and listening there",
                            title = runtime.title("spotify-mixes", "Made for you on Spotify"), onPlay = { com.opentune.data.reco.HomeEngagement.record("spotify") })
                    }
                    id == "community" -> item(key = "featured-playlists", contentType = "cards") {
                        HomeShelfView(HomeShelf(runtime.title("featured-playlists", "From the community"), runtime.playlists.map {
                            ShelfItem(it.title, "NepTune picks", it.artwork, null, it.browseId)
                        }), { item -> com.opentune.data.reco.HomeEngagement.record("community"); onItemClick(item) },
                            songRows = false, covers = covers, coverKey = "featured-playlists", action = {
                                // Closed until a playlist is added that wasn't there now.
                                IconButton(onClick = { com.opentune.data.config.HomeDismissals.dismissPlaylists(runtime.playlists.map { it.id }) }, modifier = Modifier.size(48.dp)) {
                                    Icon(ImageVector.vectorResource(AppIcons.Close), "Dismiss", Modifier.size(22.dp))
                                }
                            })
                    }
                    id.startsWith(SHELF_ID) -> {
                        val shelf = shownShelves[id] ?: return@forEach
                        val shelfKey = shelfKeys[id] ?: shelf.dedupeKey()
                        item(key = "shelf:$shelfKey", contentType = "cards") {
                            HomeShelfView(shelf, { item ->
                                com.opentune.data.reco.HomeEngagement.record(com.opentune.data.reco.HomeEngagement.shelfKey(shelf.title))
                                onItemClick(item)
                            }, songRows = false, covers = covers, coverKey = shelfKey)
                        }
                    }
                }
            }
            if (sectionStage >= 2 && "recommendations" in on) when (val st = state) {
                is UiState.Loading -> items(3, key = { "shelf-placeholder:$it" }, contentType = { "shelf-placeholder" }) { ShelfPlaceholder() }
                is UiState.Error -> item(key = "error", contentType = "error") {
                    ErrorState(st.message, onRetry = { loader.reload() }, modifier = Modifier.padding(top = 24.dp))
                }
                else -> Unit
            }
        }
    }
}

/**
 * Home's shape while the opening holds: the same sections, in the same
 * geometry, as the shell over it and the page under it — the switched-on
 * sections in Home's order at their real sizes. Deliberately inert, like
 * the shell: it reads no state of its own, collects nothing and animates
 * nothing, so holding it costs the opening no frames. The shimmering
 * placeholders are not used here; they collect settings and redraw.
 */
@Composable
private fun OpeningBones(
    config: HomeShellConfig,
    firstName: String?,
    seed: List<HomeShelf>?,
) {
    HomeShellSections(shellSectionsFor(seed, config, firstName), config)
}

/**
 * The shell's sections from the saved Home, arranged as Home arranges
 * it: Speed dial and Quick picks at the top, the card shelves under
 * them in the feed's own order. Titles and counts are the saved
 * shelves' own, capped to what a screen can show — four cards to a
 * shelf, two video cards, four shelves — so the shell never composes
 * more than the page it stands for. What the saved Home cannot know
 * keeps its configuration guess: the streaks, the daylist, and a Speed
 * dial the feed did not carry, which the phone's own history may still
 * fill. The personal rows below the top are left out entirely; their
 * presence and order are the account's, and a guessed row in the wrong
 * place moves more than a missing one. With no saved Home this is the
 * configuration's shape alone.
 */
internal fun shellSectionsFor(
    seed: List<HomeShelf>?,
    config: HomeShellConfig,
    firstName: String?,
): List<HomeShellSection> {
    if (seed.isNullOrEmpty()) return homeShellSections(config, firstName)
    val feed = arrangeHomeShelves(withoutPodcasts(seed, !config.podcasts))
    return buildList {
        if (config.streaks) add(ShellStreaks(pills = 2))
        if (config.speedDial) {
            val dial = feed.speedDial
            if (dial == null) {
                add(ShellSpeedDial(config.speedDialTitle, firstName, tiles = 9, pages = 3))
            } else {
                val shown = dial.items.take(com.opentune.data.history.SpeedDial.ON_HOME)
                add(
                    ShellSpeedDial(
                        title = config.speedDialTitle,
                        strapline = dial.subtitle.takeIf { it.isNotBlank() } ?: firstName,
                        tiles = shown.size.coerceAtMost(9),
                        pages = (shown.size + 8) / 9,
                        artistTiles = shown.take(9).indices
                            .filter { shown[it].type() == com.opentune.data.model.BrowseType.ARTIST }
                            .toSet(),
                    ),
                )
            }
        }
        if (config.mixes && config.daylist) add(ShellDaylist(title = null, songs = null))
        if (config.quickPicks) {
            val picks = feed.quickPicks
            val rows: List<Pair<String?, String?>> =
                picks?.items?.take(4)?.map { it.title to it.subtitle }
                    ?: List(4) { null to null }
            add(ShellQuickPicks(config.quickPicksTitle, rows))
        }
        if (config.recommendations) {
            val shelves = if (config.liteMode) feed.cards.take(LITE_SHELVES) else feed.cards
            shelves.take(4).forEach { shelf ->
                if (shelf.videos) {
                    add(
                        ShellVideos(
                            title = shelf.title,
                            subtitle = shelf.subtitle,
                            cards = shelf.items.take(2).map { it.title to it.subtitle },
                        ),
                    )
                } else {
                    add(
                        ShellCards(
                            title = shelf.title,
                            subtitle = shelf.subtitle,
                            cards = shelf.items.take(4).map { item ->
                                ShellCard(
                                    title = item.title,
                                    subtitle = item.subtitle,
                                    artist = item.type() ==
                                            com.opentune.data.model.BrowseType.ARTIST,
                                )
                            },
                        ),
                    )
                }
            }
        }
    }
}

/**
 * Recently played, from this device's history: a paged list four rows deep,
 * or a row of covers. The choice is remembered.
 */
@Composable
private fun Recents(songs: List<Song>, asGrid: Boolean, actions: SongActions, onToggleLayout: () -> Unit) {
    Column {
        SectionHeader("Recents", rule = false, action = {
            IconButton(onClick = onToggleLayout) {
                Icon(
                    if (asGrid) ImageVector.vectorResource(AppIcons.ViewList) else ImageVector.vectorResource(AppIcons.GridView),
                    if (asGrid) "Show as list" else "Show as grid",
                )
            }
        })
        AnimatedContent(asGrid, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "recents") { grid ->
            if (grid) {
                val rowState = rememberLazyListState()
                LazyRow(
                    state = rowState,
                    flingBehavior = rememberSnapFlingBehavior(rowState, snapPosition = SnapPosition.Start),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    itemsIndexed(songs, key = { _, song -> song.videoId }, contentType = { _, _ -> "song-card" }) { _, song ->
                        ItemCard(song.title, song.artist, song.thumbnailUrl, null, onClick = { actions.playSong(song, "Recents") }, explicit = song.isExplicit == true, menu = com.opentune.ui.components.CardMenu.ForSong(song))
                    }
                }
            } else {
                val pages = rememberPagerState(pageCount = { (songs.size + 3) / 4 })
                HorizontalPager(
                    state = pages,
                    modifier = Modifier.fillMaxWidth().height(64.dp * 4),
                    verticalAlignment = Alignment.Top,
                    // Leave the next page's covers peeking at the edge, so it reads as scrollable.
                    contentPadding = PaddingValues(end = 40.dp),
                ) { page ->
                    Column(Modifier.fillMaxWidth()) {
                        val seen = mutableMapOf<String, Int>()
                        for (i in page * 4 until minOf(page * 4 + 4, songs.size)) {
                            val song = songs[i]
                            val occurrence = seen.getOrPut(song.videoId) { 0 }.also { seen[song.videoId] = it + 1 }
                            key(if (occurrence == 0) song.videoId else "${song.videoId}#$occurrence") {
                                SongListItem(
                                    song = song,
                                    // The songs around it were only played around the same time: it plays with its radio.
                                    onClick = { actions.playSong(song, "Recents") },
                                    modifier = Modifier.fillMaxWidth().height(64.dp),
                                    isCurrent = song.videoId == actions.currentVideoId,
                                    isPlaying = actions.isPlaying,
                                    onPlayNext = { actions.playNext(song) },
                                    onAddToQueue = { actions.addToQueue(song) },
                                    // A sideways drag changes pages; Play next and
                                    // Add to queue stay in the long-press menu.
                                    swipeToQueue = false,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * [shelves] without podcasts when [drop]: a row named for podcasts or episodes goes, and so do
 * podcast shows (MPSP… pages) in any other row, a row left empty going with them.
 */
internal fun withoutPodcasts(shelves: List<HomeShelf>, drop: Boolean): List<HomeShelf> {
    if (!drop) return shelves
    return shelves.mapNotNull { shelf ->
        if (PODCAST_WORDS.containsMatchIn(shelf.title)) return@mapNotNull null
        val items = shelf.items.filterNot { it.browseId?.startsWith("MPSP") == true }
        when {
            items.size == shelf.items.size -> shelf
            items.isEmpty() -> null
            else -> shelf.copy(items = items)
        }
    }
}

private val PODCAST_WORDS = Regex("podcast|episode", RegexOption.IGNORE_CASE)

/**
 * What a shelf is, apart from where it sits: its subtitle and title, the
 * same identity the feed itself dedupes shelves by, so a row keeps its
 * place in the list's memory when a publish moves it.
 */
private fun HomeShelf.dedupeKey(): String = "${subtitle.lowercase()}|${title.lowercase()}"

/** What a shelf item opens, as its identity in a row: the song, else the page, else its words. */
private fun ShelfItem.identityKey(): String =
    videoId?.let { "video:$it" } ?: browseId?.let { "browse:$it" } ?: "words:$title|$subtitle"

/** Songs-only shelves of four or more are laid out as quick picks. */
private fun HomeShelf.isQuickPicks(): Boolean =
    !videos && items.size >= 4 && items.all { it.videoId != null && it.browseId == null }

/** Home uses a single paged track list followed by collection and track cards. */
internal data class HomeSections(val quickPicks: HomeShelf?, val cards: List<HomeShelf>, val speedDial: HomeShelf? = null)

/** Fewer picks than this and Speed dial isn't shown: there's too little to go on yet. */
private const val SPEED_DIAL_MIN = 3

/**
 * One track list, then collections and varied card shelves. Keep every recommendation.
 * The picks are the followed artists' seed while there's little history (it's
 * only made then), else the radio off the last song, else the first songs shelf.
 */
internal fun arrangeHomeShelves(shelves: List<HomeShelf>): HomeSections {
    val all = shelves.filter { it.items.isNotEmpty() }
    // YouTube Music's Speed dial has its own place at the top, not among the cards.
    // Known by its title in English, or in any language by the account's photo by its heading.
    fun isDial(shelf: HomeShelf) = com.opentune.data.history.SpeedDial.isSpeedDial(shelf.title) || shelf.personal
    val speedDial = all.firstOrNull(::isDial)
    val available = all.filterNot(::isDial)
    val pickIndex = listOf(com.opentune.data.reco.HomeSeed.TITLE_PREFIX, "Because you played").firstNotNullOfOrNull { prefix ->
        available.indexOfFirst { it.isQuickPicks() && it.title.startsWith(prefix, ignoreCase = true) }.takeIf { it >= 0 }
    } ?: available.indexOfFirst { it.isQuickPicks() }
    val remaining = available.filterIndexed { index, _ -> index != pickIndex }
    val (collections, tracks) = remaining.partition { shelf -> shelf.items.any { it.browseId != null } }
    // Playlist/mix collections first, retaining the provider's order within each kind.
    val orderedCollections = collections.sortedBy { shelf ->
        if (shelf.items.any { it.browseId?.startsWith("VL") == true }) 0 else 1
    }
    val cards = buildList {
        for (index in 0 until maxOf(orderedCollections.size, tracks.size)) {
            orderedCollections.getOrNull(index)?.let(::add)
            tracks.getOrNull(index)?.let(::add)
        }
    }
    return HomeSections(available.getOrNull(pickIndex), cards, speedDial)
}

/**
 * A shelf of cards, or quick picks for a shelf of songs. Given Home's
 * [covers], its song and album cards can move their covers, under [coverKey].
 */
@Composable
fun HomeShelfView(
    shelf: HomeShelf, onItemClick: (ShelfItem) -> Unit, modifier: Modifier = Modifier, songRows: Boolean = true, covers: MovingCovers? = null, coverKey: String = "",
    action: (@Composable () -> Unit)? = null,
) {
    Box(modifier) {
        if (shelf.videos) {
            VideoShelf(shelf, onItemClick, action)
        } else if (songRows && shelf.isQuickPicks()) {
            QuickPicks(shelf, onItemClick)
        } else {
            if (covers == null) {
                Shelf(title = shelf.title, subtitle = shelf.subtitle, items = shelf.items, action = action) { item ->
                    ItemCard(item.title, item.subtitle, item.thumbnailUrl, item.type(), onClick = { onItemClick(item) }, explicit = item.explicit, menu = item.cardMenu(), opens = item.opens())
                }
            } else {
                // By the item itself, so a publish that reorders the row does
                // not hand one card's cover to another; the same item twice
                // over is told apart by occurrence, and only then.
                val keyed = remember(shelf.items) {
                    val seen = mutableMapOf<String, Int>()
                    shelf.items.map { item ->
                        val base = item.identityKey()
                        val occurrence = seen.getOrPut(base) { 0 }.also { seen[base] = it + 1 }
                        (if (occurrence == 0) base else "$base#$occurrence") to item
                    }
                }
                Shelf(title = shelf.title, subtitle = shelf.subtitle, items = keyed, action = action) { (itemKey, item) ->
                    val type = item.type()
                    val motion = rememberCoverMotion(
                        covers,
                        key = "$coverKey:$itemKey",
                        shelf = coverKey,
                        hasMovingArt = MovingCoverRules.hasMovingArt(isSong = item.videoId != null && item.browseId == null, type = type),
                    )
                    ItemCard(
                        item.title, item.subtitle, item.thumbnailUrl, type,
                        onClick = { onItemClick(item) },
                        modifier = motion.spot,
                        explicit = item.explicit,
                        imageModifier = motion.art,
                        onArtLoaded = motion.onArtLoaded,
                        menu = item.cardMenu(),
                        opens = item.opens(),
                    )
                }
            }
        }
    }
}

/** A shelf of single tracks, laid out four rows deep like YouTube Music's quick picks. */
@Composable
private fun QuickPicks(shelf: HomeShelf, onItemClick: (ShelfItem) -> Unit, action: (@Composable () -> Unit)? = null, rule: Boolean = true) {
    Column {
        SectionHeader(shelf.title, subtitle = shelf.subtitle, action = action, rule = rule)
        val pages = rememberPagerState(pageCount = { (shelf.items.size + 3) / 4 })
        // On a large screen as many columns of four as fit a row's comfortable width side by
        // side, rather than one column of rows stretched across the whole page.
        val spread = com.opentune.ui.currentPageSpread() != com.opentune.ui.PageSpread.PHONE
        HorizontalPager(
            state = pages,
            modifier = Modifier.fillMaxWidth().height(64.dp * 4),
            verticalAlignment = Alignment.Top,
            // The next column's covers peek at the edge, so there's clearly more.
            contentPadding = PaddingValues(end = 40.dp),
            pageSize = if (spread) QUICK_PICKS_COLUMNS else androidx.compose.foundation.pager.PageSize.Fill,
        ) { page ->
            Column(Modifier.fillMaxWidth()) {
                val seen = mutableMapOf<String, Int>()
                for (item in shelf.items.drop(page * 4).take(4)) {
                    val base = item.identityKey()
                    val occurrence = seen.getOrPut(base) { 0 }.also { seen[base] = it + 1 }
                    key(if (occurrence == 0) base else "$base#$occurrence") {
                        val song = item.toSong()
                        if (song != null) {
                            // The same row as Recents, so each gets the three-dot menu.
                            SongListItem(
                                song = song,
                                onClick = { onItemClick(item) },
                                modifier = Modifier.fillMaxWidth().height(64.dp),
                                swipeToQueue = false,
                            )
                        } else {
                            Row(
                                Modifier.fillMaxWidth().height(64.dp).clickable { onItemClick(item) }.padding(horizontal = 20.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Artwork(item.thumbnailUrl.artworkAt(ROW_ART_PX), Modifier.size(48.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                                    com.opentune.ui.components.SubtitleLine(item.subtitle, explicit = item.explicit)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Quick picks' columns on a large screen: as many as are at least [QUICK_PICKS_COLUMN_MIN] wide. */
private val QUICK_PICKS_COLUMN_MIN = 340.dp
private val QUICK_PICKS_COLUMNS = object : androidx.compose.foundation.pager.PageSize {
    override fun androidx.compose.ui.unit.Density.calculateMainAxisPageSize(availableSpace: Int, pageSpacing: Int): Int {
        val columns = (availableSpace / QUICK_PICKS_COLUMN_MIN.toPx()).toInt().coerceAtLeast(1)
        return (availableSpace - pageSpacing * (columns - 1)) / columns
    }
}

private const val MIXES_LINE ="Daily mixes from what you play, new each day"
private const val GENRE_MIXES_LINE = "What you play, sorted by genre, in a new order each day"
private const val DISCOVER_LINE = "Songs you haven't played, from the radios of your favourites in each genre"
/** How many of the most played artists have their genre looked up. */
private const val GENRE_ARTISTS = 40

private const val SHELF_ID = "shelf#"

/**
 * The order of the rows below Home's top, worked out once when Home opens and again at each pull
 * to refresh and each new day, so playing from a row doesn't move rows about under the finger.
 */
@Composable
private fun homeOrder(personal: List<com.opentune.data.reco.HomeLayout.Personal>, shelves: List<HomeShelf>, turn: Int): List<String> {
    val day = remember { java.util.Calendar.getInstance().let { it.get(java.util.Calendar.YEAR) * 1000 + it.get(java.util.Calendar.DAY_OF_YEAR) } }
    val ids = personal.map { it.id }
    val titles = shelves.map { it.title }
    return remember(ids, titles, turn, day) {
        val counts = com.opentune.data.reco.HomeEngagement.counts.value
        val keyOf = titles.withIndex().associate { (i, t) -> "$SHELF_ID$i" to com.opentune.data.reco.HomeEngagement.shelfKey(t) }
        com.opentune.data.reco.HomeLayout.arrange(personal, keyOf.keys.toList(), { id ->
            com.opentune.data.reco.HomeEngagement.weight(keyOf[id] ?: id, counts)
        }, seed = day * 1000L + turn)
    }
}

/**
 * The daylist, big, near the top of Home: its name (what's in it and when) over its own covers
 * mixed together and blurred, the covers themselves beside it, and Play. It changes as the day
 * goes on, so it's given room. Before Android 12, which can't blur, tiny copies of the covers
 * stretched to fill give the same soft wash.
 */
@Composable
internal fun DaylistHero(mix: com.opentune.data.history.DailyMixes.Mix, onPlay: () -> Unit) {
    val covers = mix.covers
    val shape = AppShapes.extraLarge
    val blurs = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S && !com.opentune.data.settings.AppSettings.ui.collectAsState().value.reduceBlur
    val white = androidx.compose.ui.graphics.Color.White
    Box(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onPlay),
    ) {
        // The covers, two by two across the whole card, blurred into one wash of their colours. Where
        // there's no blur (before Android 12) the tiles would meet in hard lines, so one cover's tiny
        // copy, stretched to fill, makes the wash instead, as the playlist pages do there.
        if (blurs) {
            Column(
                Modifier.matchParentSize()
                    .graphicsLayer { scaleX = 1.35f; scaleY = 1.35f }
                    .blur(46.dp, androidx.compose.ui.draw.BlurredEdgeTreatment.Rectangle),
            ) {
                val four = if (covers.isEmpty()) listOf<String?>(null) else List(4) { covers[it % covers.size] }
                four.chunked(2).forEach { row ->
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        row.forEach { url -> Artwork(url.artworkAt(WASH_ART_PX), Modifier.weight(1f).fillMaxHeight(), androidx.compose.ui.graphics.RectangleShape) }
                    }
                }
            }
        } else {
            Artwork(covers.firstOrNull().artworkAt(WASH_ART_PX), Modifier.matchParentSize().graphicsLayer { scaleX = 1.4f; scaleY = 1.4f },
                androidx.compose.ui.graphics.RectangleShape)
        }
        // Darker on the side the words are, so white reads on any covers.
        Box(
            Modifier.matchParentSize().background(
                androidx.compose.ui.graphics.Brush.horizontalGradient(
                    0f to androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.62f),
                    0.65f to androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.38f),
                    1f to androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.18f),
                ),
            ),
        )
        Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("YOUR DAYLIST", style = MaterialTheme.typography.labelMedium, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    color = white.copy(alpha = 0.75f), letterSpacing = 1.sp)
                Text(mix.title, style = MaterialTheme.typography.titleLarge, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    color = white, maxLines = 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                Text(com.opentune.i18n.Tr.f("{0} songs · changes through the day", mix.songs.size), style = MaterialTheme.typography.bodySmall,
                    color = white.copy(alpha = 0.78f), modifier = Modifier.padding(top = 4.dp))
                Row(
                    Modifier.padding(top = 14.dp).clip(CircleShape).background(white).clickable(onClick = onPlay)
                        .padding(start = 12.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(ImageVector.vectorResource(AppIcons.PlayArrow), null, tint = androidx.compose.ui.graphics.Color.Black, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Play", style = MaterialTheme.typography.labelLarge, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                        color = androidx.compose.ui.graphics.Color.Black)
                }
            }
            Spacer(Modifier.width(14.dp))
            Box(Modifier.size(112.dp).clip(AppShapes.medium)) {
                if (covers.size >= 4) {
                    Column { for (row in 0..1) Row { for (col in 0..1) Artwork(covers[row * 2 + col].artworkAt(TILE_ART_PX), Modifier.size(56.dp), androidx.compose.ui.graphics.RectangleShape) } }
                } else {
                    Artwork(covers.firstOrNull().artworkAt(TILE_ART_PX), Modifier.size(112.dp), androidx.compose.ui.graphics.RectangleShape)
                }
            }
        }
    }
}

/** Streaks and milestones, small, in one row under the greeting. */
@Composable
internal fun StreakPills(badges: List<com.opentune.data.history.Streaks.Badge>) {
    androidx.compose.foundation.lazy.LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(badges, key = { _, b ->
            when (b) {
                is com.opentune.data.history.Streaks.Badge.DayStreak -> "day-streak"
                is com.opentune.data.history.Streaks.Badge.NewArtists -> "new-artists"
                is com.opentune.data.history.Streaks.Badge.ArtistHours -> "artist-hours:${b.artist}"
            }
        }, contentType = { _, _ -> "streak" }) { _, b ->
            val (icon, text) = when (b) {
                is com.opentune.data.history.Streaks.Badge.DayStreak ->
                    ImageVector.vectorResource(AppIcons.LocalFireDepartment) to com.opentune.i18n.Tr.f("{0}-day streak", b.days)
                is com.opentune.data.history.Streaks.Badge.NewArtists ->
                    ImageVector.vectorResource(AppIcons.AutoAwesome) to com.opentune.i18n.Tr.f("{0} new artists this week", b.count)
                is com.opentune.data.history.Streaks.Badge.ArtistHours ->
                    ImageVector.vectorResource(AppIcons.Headphones) to (if (b.hours == 1) com.opentune.i18n.Tr.f("Your first hour of {0}", b.artist)
                    else com.opentune.i18n.Tr.f("{0} hours of {1}", b.hours, b.artist))
            }
            Row(
                Modifier.clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(start = 10.dp, end = 14.dp, top = 7.dp, bottom = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(6.dp))
                Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }
        }
    }
}

/** Today's mixes from this phone's listening, each a card of four covers. */
@Composable
internal fun MixesShelf(
    mixes: List<com.opentune.data.history.DailyMixes.Mix>,
    actions: SongActions,
    line: String = MIXES_LINE,
    title: String = "Made for you today",
    /** A mix started from this row, for Home's order. */
    onPlay: () -> Unit = {},
) {
    Column(Modifier.padding(top = 18.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        Text(
            line,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        androidx.compose.foundation.lazy.LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp),
        ) {
            items(mixes.size, key = { mixes[it].id }, contentType = { "mix" }) { i ->
                val mix = mixes[i]
                MixCard(mix) { onPlay(); actions.playAll(mix.songs, 0, false, mix.title) }
            }
        }
    }
}

@Composable
private fun MixCard(mix: com.opentune.data.history.DailyMixes.Mix, onClick: () -> Unit) {
    // In the Material look the mix is a rounded card with its covers set inside it.
    val card = if (com.opentune.ui.theme.expressiveLook()) com.opentune.ui.theme.expressiveCard() else null
    val shape = if (card != null) AppShapes.medium else AppShapes.large
    val art = if (card != null) 140.dp else 156.dp
    // Only the art is cut to the rounded shape: cutting the whole card took the corners
    // off the first letters of the artists' second line under it. A tonal card is padded,
    // so its own rounding clears the words.
    Column(
        Modifier.width(156.dp).clip(if (card != null) AppShapes.large else AppShapes.small)
            .then(if (card != null) Modifier.background(card.first) else Modifier)
            .clickable(onClick = onClick)
            .then(if (card != null) Modifier.padding(8.dp) else Modifier),
    ) {
        Box(Modifier.size(art).clip(shape)) {
            val covers = mix.covers
            if (covers.size >= 4) {
                Column {
                    for (row in 0..1) Row {
                        for (col in 0..1) Artwork(covers[row * 2 + col].artworkAt(TILE_ART_PX), Modifier.size(art / 2), androidx.compose.ui.graphics.RectangleShape)
                    }
                }
            } else {
                Artwork(covers.firstOrNull().artworkAt(CARD_ART_PX), Modifier.size(art), androidx.compose.ui.graphics.RectangleShape)
            }
            // A band of colour at the foot with the mix's name.
            val accent = card?.first ?: MaterialTheme.colorScheme.primary
            Box(
                Modifier
                    .matchParentSize()
                    .background(
                        androidx.compose.ui.graphics.Brush.verticalGradient(
                            0.45f to androidx.compose.ui.graphics.Color.Transparent,
                            1f to androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.78f),
                        ),
                    ),
            )
            Box(Modifier.align(Alignment.BottomStart).padding(start = 12.dp, bottom = 12.dp).size(width = 28.dp, height = 4.dp).clip(CircleShape).background(accent))
            Text(
                mix.title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                color = androidx.compose.ui.graphics.Color.White,
                maxLines = 2,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = 12.dp, end = 12.dp, bottom = 22.dp),
            )
        }
        Text(
            mix.subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = card?.second ?: MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp, start = 4.dp, end = 4.dp, bottom = 6.dp),
        )
    }
}



/**
 * Writes [value] into a section's holder when it changed. Collectors run
 * before the order is worked out in the same composition, so the write is
 * made there and then: presence for the order is right on the first frame,
 * with no row popping in a frame later. The guard makes it converge, and
 * reading the holder back is kept out of the collector's own subscriptions.
 */
private fun <T> MutableState<T>.setIfChanged(value: T) {
    androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
        if (this.value != value) this.value = value
    }
}

/** The followed artists' seeds with what the user hid taken out, for the rows made from them. */
@Composable
private fun rememberHomeSeeds(): List<com.opentune.data.reco.HomeSeed.Artist> {
    val seedsAll by MusicRepository.seeds.collectAsState()
    val hidden by com.opentune.data.library.LibraryStore.hidden.collectAsState()
    return remember(seedsAll, hidden) {
        seedsAll.filterNot { hidden.hidesArtist(it.name, it.browseId) }
            .map { it.copy(top = hidden.songs(it.top), radio = hidden.songs(it.radio)) }
    }
}

/** Recently played, kept ready for the history sheet. */
@Composable
private fun RecentsCollector(holder: MutableState<List<Song>>, hideExplicit: Boolean) {
    val records by History.records.collectAsState()
    holder.setIfChanged(
        rememberHomeDerived("recents", records, hideExplicit, initial = emptyList()) {
            ContentFilter.songs(History.recents(records, 100), hideExplicit)
        },
    )
}

/**
 * Speed dial: YouTube Music's own when it sends one (signed in), else the songs
 * played most on this phone, with what's hidden or filtered left out. Published
 * for its full page as well as shown here.
 */
@Composable
private fun SpeedDialCollector(holder: MutableState<List<ShelfItem>>, hideExplicit: Boolean, feedItems: List<ShelfItem>) {
    val records by History.records.collectAsState()
    val collectionPlays by com.opentune.data.history.ListenedCollections.plays.collectAsState()
    val hidden by com.opentune.data.library.LibraryStore.hidden.collectAsState()
    val localDial = rememberHomeDerived("speedDial", records, collectionPlays, hidden, hideExplicit, initial = emptyList()) {
        val picks = com.opentune.data.history.SpeedDial.fromHistory(records, collections = collectionPlays)
        hidden.shelves(ContentFilter.shelves(listOf(HomeShelf(com.opentune.data.history.SpeedDial.TITLE, picks)), hideExplicit))
            .firstOrNull()?.items.orEmpty()
    }
    val speedDial = com.opentune.data.history.SpeedDial.personalized(localDial, feedItems)
    androidx.compose.runtime.SideEffect { SpeedDialItems.items = speedDial }
    holder.setIfChanged(speedDial)
}

/** The daily mixes; with little history, mixes from the followed artists fill in. */
@Composable
private fun MixesCollector(holder: MutableState<List<com.opentune.data.history.DailyMixes.Mix>>) {
    val records by History.records.collectAsState()
    val hidden by com.opentune.data.library.LibraryStore.hidden.collectAsState()
    val seeds = rememberHomeSeeds()
    val mixes = rememberHomeDerived("mixes", records, seeds, hidden, initial = emptyList()) {
        com.opentune.data.reco.HomeSeed.mixes(com.opentune.data.history.DailyMixes.build(records, hidden = hidden), seeds, records.size)
    }
    androidx.compose.runtime.SideEffect { com.opentune.data.history.DailyMixes.publish(mixes) }
    holder.setIfChanged(mixes)
}

/** One mix for each genre played most, as kept; a song or artist hidden since stays out straight away. */
@Composable
private fun GenreMixesCollector(holder: MutableState<List<com.opentune.data.history.DailyMixes.Mix>>) {
    val savedGenreMixes by com.opentune.data.history.MixSnapshots.mixes(com.opentune.data.history.MixSnapshots.GENRES).collectAsState()
    val hidden by com.opentune.data.library.LibraryStore.hidden.collectAsState()
    holder.setIfChanged(
        remember(savedGenreMixes, hidden) {
            savedGenreMixes.mapNotNull { m -> hidden.songs(m.songs).takeIf { it.size >= 6 }?.let { m.copy(songs = it) } }
        },
    )
}

/**
 * Learning the most played artists' genres, and keeping the genre mixes made
 * from them: kept as made for twelve hours (see MixSnapshots), made again
 * once they're older, or when a genre turns up that has no mix yet. The
 * artists picked at the welcome count too, so a new install has genres from
 * the start; the most played are looked up first, a few at a time, and kept.
 */
@Composable
private fun GenreLearning() {
    val records by History.records.collectAsState()
    val genreVersion by com.opentune.data.metadata.ArtistGenres.version.collectAsState()
    val hidden by com.opentune.data.library.LibraryStore.hidden.collectAsState()
    val followed by com.opentune.data.releases.NewReleases.followed.collectAsState()
    LaunchedEffect(records.size / 10, genreVersion) {
        val built = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            com.opentune.data.history.GenreMixes.build(records, { com.opentune.data.metadata.ArtistGenres.genreOf(it) }, hidden = hidden)
        }
        val key = com.opentune.data.history.MixSnapshots.GENRES
        if (built.isNotEmpty() && com.opentune.data.history.MixSnapshots.due(key, built.map { it.id })) {
            com.opentune.data.history.MixSnapshots.save(key, built)
        }
    }
    LaunchedEffect(records.size / 25, hidden, followed.size) {
        // Over the whole history, so off the main thread, as the derived rows are.
        val ask = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val top = hidden.records(records).groupBy { com.opentune.data.history.Wrapped.mainArtist(it.artist) }
                .filterKeys { it.isNotBlank() }.toList().sortedByDescending { it.second.size }.take(GENRE_ARTISTS).map { it.first }
            val picked = followed.sortedByDescending { it.followedAt }.map { it.name }.filterNot { hidden.hidesArtist(it) }
            (top + picked).distinct()
        }
        if (ask.isNotEmpty()) com.opentune.data.metadata.ArtistGenres.learn(ask)
    }
}

/** The daylist, turning over with the part of the day: checked every few minutes, rebuilt only when the part changes. */
@Composable
private fun DaylistCollector(holder: MutableState<com.opentune.data.history.DailyMixes.Mix?>) {
    val records by History.records.collectAsState()
    val genreVersion by com.opentune.data.metadata.ArtistGenres.version.collectAsState()
    val hidden by com.opentune.data.library.LibraryStore.hidden.collectAsState()
    var daylistPart by remember { mutableStateOf(com.opentune.data.history.Daylist.partAt(System.currentTimeMillis())) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(5 * 60_000L)
            daylistPart = com.opentune.data.history.Daylist.partAt(System.currentTimeMillis())
        }
    }
    holder.setIfChanged(
        rememberHomeDerived("daylist", records, genreVersion, hidden, daylistPart, initial = null) {
            com.opentune.data.history.Daylist.build(records, { com.opentune.data.metadata.ArtistGenres.genreOf(it) }, hidden = hidden)
        },
    )
}

/**
 * Discover: songs not played yet from the radios of each genre's favourites,
 * made once a day. While history is short, the welcome's artists' top songs
 * stand in as each genre's favourites.
 */
@Composable
private fun DiscoverCollector(holder: MutableState<List<com.opentune.data.history.DailyMixes.Mix>>) {
    val records by History.records.collectAsState()
    val genreVersion by com.opentune.data.metadata.ArtistGenres.version.collectAsState()
    val hidden by com.opentune.data.library.LibraryStore.hidden.collectAsState()
    val followed by com.opentune.data.releases.NewReleases.followed.collectAsState()
    val seeds = rememberHomeSeeds()
    val discoverMixes by com.opentune.data.reco.GenreDiscover.mixes.collectAsState()
    val discoverSeeds = rememberHomeDerived("discoverSeeds", records, genreVersion, hidden, seeds, initial = LinkedHashMap()) {
        val genreOf = { a: String -> com.opentune.data.metadata.ArtistGenres.genreOf(a) }
        val fromHistory = com.opentune.data.history.GenreMixes.favourites(records, genreOf, hidden)
        if (com.opentune.data.reco.HomeSeed.isShort(records.size)) {
            seeds.forEach { a ->
                val g = genreOf(a.name) ?: return@forEach
                fromHistory[g] = (fromHistory[g].orEmpty() + a.top).distinctBy { it.videoId }
            }
        }
        fromHistory
    }
    LaunchedEffect(discoverSeeds.keys.toList()) {
        if (discoverSeeds.isEmpty()) return@LaunchedEffect
        val liked = com.opentune.data.library.LibraryStore.liked.value
        val (played, known) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            (records.mapTo(HashSet()) { it.videoId } + liked.map { it.videoId }) to
                    (records.mapTo(HashSet()) { com.opentune.data.history.Wrapped.mainArtist(it.artist) } + followed.map { it.name })
        }
        com.opentune.data.reco.GenreDiscover.refresh(
            discoverSeeds, played, hidden,
            { a -> com.opentune.data.metadata.ArtistGenres.genreOf(a) }, known,
        ) { com.opentune.data.reco.Recommendations.youtube(it.videoId) }
    }
    holder.setIfChanged(
        remember(discoverMixes, hidden) {
            discoverMixes.mapNotNull { m -> hidden.songs(m.songs).takeIf { it.size >= 6 }?.let { m.copy(songs = it) } }
        },
    )
}

/** Streaks and milestones, from the history. */
@Composable
private fun BadgesCollector(holder: MutableState<List<com.opentune.data.history.Streaks.Badge>>) {
    val records by History.records.collectAsState()
    holder.setIfChanged(
        rememberHomeDerived("badges", records, initial = emptyList()) { com.opentune.data.history.Streaks.badges(records) },
    )
}

/** Spotify's own mixes for the listener, when Spotify is connected and the row is on. */
@Composable
private fun SpotifyMixesCollector(holder: MutableState<List<com.opentune.data.history.DailyMixes.Mix>>, enabled: Boolean) {
    val spotifyConnected by com.opentune.ui.spotify.SpotifyConnection.connected.collectAsState()
    val spotifyMixesAll by com.opentune.data.spotify.SpotifySync.mixes.collectAsState()
    val hidden by com.opentune.data.library.LibraryStore.hidden.collectAsState()
    holder.setIfChanged(
        remember(spotifyMixesAll, hidden, spotifyConnected, enabled) {
            if (!spotifyConnected || !enabled) emptyList()
            else spotifyMixesAll.mapNotNull { m ->
                val songs = hidden.songs(m.songs.map { it.toSong() })
                if (songs.size < 6) null else com.opentune.data.history.DailyMixes.Mix("spotify:${m.id}", m.name, m.readableDescription, songs)
            }
        },
    )
}

/** Whether the featured playlists row shows: something in it the listener hasn't closed. */
@Composable
private fun CommunityCollector(holder: MutableState<Boolean>, playlistIds: List<String>) {
    val closedPlaylists by com.opentune.data.config.HomeDismissals.playlists.collectAsState()
    holder.setIfChanged(
        com.opentune.data.config.HomeDismissals.showsPlaylists(playlistIds, closedPlaylists),
    )
}

/**
 * Each profile an account listens as (Settings, Listen as) has its own
 * recommendations too, and switching between two signed-in accounts must
 * refresh them: watched here so the screen body need not collect the account.
 */
@Composable
private fun AccountWatch(onReload: () -> Unit) {
    val signedIn by AccountStore.signedIn.collectAsState()
    val savedAccounts by AccountStore.accounts.collectAsState()
    val listeningAs by AccountStore.listeningAs.collectAsState()
    val homeAccount = Triple(signedIn, savedAccounts.firstOrNull { it.active }?.id, listeningAs)
    var seenAccount by remember { mutableStateOf(homeAccount) }
    LaunchedEffect(homeAccount) {
        if (homeAccount != seenAccount) {
            seenAccount = homeAccount
            MusicRepository.refreshHomeRecommendations()
            onReload()
        }
    }
}

private const val LISTENING_RELOAD_MS = 10 * 60_000L

/** A new listen refreshes Home's picks quietly, at most once a minute, and never while the player covers it. */
@Composable
private fun ListeningWatch(covered: Boolean, onPicksOnly: () -> Unit, onReloadQuiet: () -> Unit) {
    val records by History.records.collectAsState()
    val newestListen = records.firstOrNull()?.playedAt
    var shownListen by remember { mutableStateOf(newestListen) }
    var lastListeningRefresh by remember { mutableStateOf(0L) }
    var lastListeningReload by remember { mutableStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(newestListen, covered) {
        if (!covered && newestListen != shownListen) {
            val wait = (60_000L - (android.os.SystemClock.elapsedRealtime() - lastListeningRefresh)).coerceAtLeast(0)
            kotlinx.coroutines.delay(wait)
            shownListen = newestListen
            val now = android.os.SystemClock.elapsedRealtime()
            lastListeningRefresh = now
            // While saving data, a listen refreshes the picks only. The whole page, the costly
            // part, waits out its freshness (see ScreenCache); a pull still fetches it at once.
            // Otherwise it's fetched again at most every ten minutes: the picks are what a listen changes.
            val fresh = if (com.opentune.data.DataPolicy.saving()) com.opentune.ui.ScreenCache.SAVING_FRESH_MS else LISTENING_RELOAD_MS
            if (now - lastListeningReload < fresh) {
                onPicksOnly()
            } else {
                lastListeningReload = now
                onReloadQuiet()
            }
        }
    }
}

/** The activity's own lifecycle, apart from the page's (which also stops when another page covers it). */
@Composable
private fun LocalActivityLifecycle(): androidx.lifecycle.Lifecycle? {
    var c: android.content.Context? = androidx.compose.ui.platform.LocalContext.current
    while (c is android.content.ContextWrapper && c !is androidx.lifecycle.LifecycleOwner) c = c.baseContext
    return (c as? androidx.lifecycle.LifecycleOwner)?.lifecycle
}

/** Home's recommendation shelves in Lite mode: enough to choose from, few enough to stay quick. */
private const val LITE_SHELVES = 5
