package com.opentune.ui.settings

import com.opentune.ui.theme.AppShapes

import android.content.Context
import com.opentune.ui.components.launchSafely
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import com.opentune.data.settings.bitPerfectMode
import androidx.compose.material3.FilterChip
import com.opentune.ui.theme.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import com.opentune.ui.theme.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import coil3.SingletonImageLoader
import com.opentune.BuildConfig
import com.opentune.data.DataBackup
import com.opentune.data.LogExport
import com.opentune.data.UpdateCheck
import com.opentune.data.Updater
import com.opentune.data.account.AccountStore
import com.opentune.data.download.Downloads
import com.opentune.data.download.downloadedPlayback
import com.opentune.data.download.withDownloadedPlayback
import com.opentune.data.history.History
import com.opentune.data.lastfm.LastFm
import com.opentune.data.library.LibraryStore
import com.opentune.data.listenbrainz.ListenBrainz
import com.opentune.data.local.LocalMusic
import com.opentune.data.releases.NewReleases
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.NotificationControls
import com.opentune.data.settings.AudioQuality
import com.opentune.data.settings.ChoiceMenuStyle
import com.opentune.data.settings.ControlStyle
import com.opentune.data.settings.CoverChange
import com.opentune.data.settings.CrossfeedChoice
import com.opentune.data.settings.DockLens
import com.opentune.data.settings.DockMotion
import com.opentune.data.settings.EffectsQuality
import com.opentune.data.settings.EngineSettings
import com.opentune.data.settings.GlassStyle
import com.opentune.data.settings.LyricsAlign
import com.opentune.data.settings.LyricsAnimation
import com.opentune.data.settings.PageTransition
import com.opentune.data.settings.PaletteStyleOption
import com.opentune.data.settings.PlayerBackground
import com.opentune.data.settings.PlayerStyle
import com.opentune.data.settings.Recommender
import com.opentune.data.settings.RemixPreset
import com.opentune.data.settings.ReplayGainChoice
import com.opentune.data.settings.SEED_COLORS
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.VolumeLevel
import com.opentune.data.sponsorblock.SponsorBlock
import com.opentune.data.subsonic.Subsonic
import com.opentune.playback.AudioCache
import com.opentune.playback.BitPerfectUsb
import com.opentune.ui.components.Artwork
import com.opentune.ui.components.ChoiceSheet
import com.opentune.ui.components.FloatingDialog
import com.opentune.ui.components.GroupCard
import com.opentune.ui.components.GroupLabel
import com.opentune.ui.components.NavRow
import com.opentune.ui.components.PageHeader
import com.opentune.ui.components.PillSegmented
import com.opentune.ui.components.RowDivider
import com.opentune.ui.components.SettingRow
import com.opentune.ui.components.SheetButton
import com.opentune.ui.components.SheetTone
import com.opentune.ui.components.ToggleRow
import com.opentune.ui.components.liquidGlassSupported
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

/** One searchable row: what it's called and the words it can be found by. */
private class Entry(val title: String, val summary: String = "", val content: @Composable () -> Unit)

private class Section(val title: String, val entries: List<Entry>)

/** A setting placed on its page: the category it's on and the subsection under it. */
private class Placed(val entry: Entry, val category: SettingsCategory, val group: String)

/**
 * A section page whose body is a screen of its own, worn directly as the
 * page's content instead of behind a row: Audio Lab's Equalizer page is
 * the editor itself. The page's claimed rows still render under it (System
 * audio effects), except the titles the content already owns — those stay
 * claimed once for search, where their row opens this page, and are never
 * shown twice. A future section with its own screen joins with one line
 * in each map. The 3D room is the one page split in two instead: its
 * stage sticks over its controls (see the sticky preview below), so it
 * is wired where the list is built rather than as one content item.
 */
private val PAGE_CONTENT: Map<String, @Composable (openPage: (String) -> Unit) -> Unit> = mapOf(
    "audio-equalizer" to { EqualizerContent() },
    // Audio effects is not here: its cards are items of the page's
    // own list, wired where the list is built, so opening it
    // composes only the cards the screen can show.
    "audio-transition" to { TransitionContent() },
    // Audio sources is its cards the same way: the lossless order, the
    // sources that are always there, adding your own and the community
    // registry. Its row stays claimed on Audio quality, where search
    // finds it and opens this page.
    "audio-sources" to { AudioSourcesContent() },
)

private val PAGE_OWNED: Map<String, Set<String>> = mapOf(
    "audio-equalizer" to setOf("Equalizer"),
    // The effects page is its cards; every claimed row lives on one, so
    // none renders again under them. Search still finds each by name.
    "audio-effects" to setOf(
        "Remix", "Clarity", "Spatial audio", "System spatial audio",
        "Loudness normalization", "Volume level", "Normalize on the phone speaker",
        "Crossfeed", "Stem room", "Studio rack",
        "Gate", "Compressor", "Transient", "Saturation", "Filter",
        "Chorus", "Delay", "Stereo", "Mono",
        "Mixer", "Mid/side lanes",
        "ReplayGain & preamp", "Prevent clipping",
        "Effects performance", "CPU watchdog",
    ),
    "audio-room" to setOf("3D room"),
    // The transition page is its cards; every claimed row lives
    // on one, so none renders again under them.
    "audio-transition" to setOf(
        "Automix", "Automix performance", "Automix length", "Tempo match", "Always mix",
        "Crossfade", "Keep albums gapless",
        "Fade on pause and skip", "Fade length", "Skip silence",
    ),
)

/**
 * Settings as a short list of categories, each opening its own page of
 * subsections (see [SETTINGS_CATEGORIES]). Searching from the main page looks
 * through every setting and shows where each one lives.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun SettingsScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    onOpenEqualizer: () -> Unit,
    onOpenReplay: () -> Unit,
    onOpenWrapped: () -> Unit = {},
    onSignIn: () -> Unit = {},
    onOpenDownloads: () -> Unit = {},
    onOpenSpotify: () -> Unit = {},
    onOpenDevices: () -> Unit = {},
    onOpenDiscord: () -> Unit = {},
    /** Your devices (Connect): the phone, computers and watches that see and control each other. */
    onOpenConnect: () -> Unit = {},
    /** Telegram as a music source: signing in, its chats and its cache. */
    onOpenTelegram: () -> Unit = {},
    /** A page to open on (its key, "account" for Account & integrations); the main list when null. */
    startPage: String? = null,
) {
    val motion by AppSettings.ui.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    var openKey by rememberSaveable { mutableStateOf(startPage) }
    // Amazon Music's instructions, over the account page rather than in its animated content.
    var amazonImportHelp by rememberSaveable { mutableStateOf(false) }
    val signedIn by AccountStore.signedIn.collectAsState()
    val account by AccountStore.account.collectAsState()
    val updatePending = com.opentune.ui.components.updatePending()
    val sections = settingsSections({ openKey = "audio-equalizer" }, onOpenReplay, onOpenWrapped, onSignIn, onOpenDownloads, onOpenSpotify, onOpenDevices, onOpenDiscord, onOpenConnect, onOpenTelegram, onOpenAmazonImport = { amazonImportHelp = true }, onOpenDiscordCard = { openKey = "discordcard" }, onOpenAudioSources = { openKey = "audio-sources" })
    val placed = remember(sections) { place(sections) }
    val open = SETTINGS_CATEGORIES.firstOrNull { it.key == openKey }
    // The page a search opened, whose back is the search again, and the setting to show on it.
    var searchedPage by rememberSaveable { mutableStateOf<String?>(null) }
    var showing by remember { mutableStateOf<String?>(null) }
    val goBack = {
        openKey = if (openKey == searchedPage) null else NESTED_PAGES[openKey]
        if (openKey == null) searchedPage = null
        showing = null
    }
    val q = query.trim()
    androidx.activity.compose.BackHandler(enabled = open != null || amazonImportHelp || q.isNotEmpty()) {
        when {
            amazonImportHelp -> amazonImportHelp = false
            open != null -> goBack()
            else -> query = ""
        }
    }
    // In English and in the app's language, so a search in either finds it.
    // Made at the first search, and again only when a row came or went.
    val searchable by remember(placed.map { it.entry.title }, com.opentune.i18n.Tr.language) {
        fun both(text: String) = listOf(text, com.opentune.i18n.Tr.t(text)).distinct()
        lazy { placed.map { SettingsSearch.Words(both(it.entry.title), both(it.entry.summary), both(it.group), both(it.category.title)) } }
    }
    val languageContext = LocalContext.current
    // One list state per page, kept out here above the page switch: a page
    // left and returned to — a category, an Audio Lab section, a nested
    // page like Songs not found — finds its scroll exactly where it was
    // left, the main list included. Bounded by construction: the only keys
    // are the main list and the category keys in SETTINGS_CATEGORIES.
    val pageLists = remember { mutableMapOf<String, LazyListState>() }
    // The gallery's session — its picture clock, turntable link and
    // measured decays — held above the page switch, so leaving and
    // returning finds the pictures where they stood.
    val audioEffectsSession = remember { AudioEffectsSession() }
    // Which folded subsections have been opened with "See more".
    var unfolded by rememberSaveable { mutableStateOf(emptySet<String>()) }
    // Every internal page — categories, nested pages, and the Amazon screens
    // whose content is a screen of its own — goes through the one animated
    // page switch below, so entering and leaving feels identical everywhere.
    // The Amazon instructions sit over Account like a nested page; Songs not
    // found is opened by its key and returns through NESTED_PAGES.
    val pageKey = if (amazonImportHelp) "amazonimport" else openKey ?: "settings-root"

    Box(Modifier.fillMaxSize()) {
        androidx.compose.animation.AnimatedContent(
            pageKey,
            modifier = Modifier.fillMaxSize(),
            contentKey = { it },
            transitionSpec = {
                // The one page transition, built the way the Discord card
                // page always moved: only the top page moves. Going
                // forward, the new page fades and slides in OVER its
                // parent, and the parent stays exactly where it was,
                // full strength, underneath — it does not slide away or
                // fade. Going back, the parent is already there
                // underneath and the page being left fades and slides
                // off it. Both pages moving at once is a different feel,
                // so the still page is held, not animated: forward holds
                // the parent until the new page has landed (the same
                // delayed-fade hold the cover swap uses), back shows the
                // parent at once under the leaving page. Direction is by
                // depth, so returning from a nested page is a back move,
                // never forward; the Amazon instructions to Songs not
                // found step is the one same-depth forward move.
                fun depth(key: String): Int = when {
                    key == "settings-root" -> 0
                    key == "amazonimport" -> 2
                    // A page inside a page inside a page (the 3D room
                    // inside Audio effects inside Audio Lab) is one
                    // step deeper than its parent, so back from it
                    // moves as back, never forward.
                    key in NESTED_PAGES -> depth(NESTED_PAGES.getValue(key)) + 1
                    else -> 1
                }
                val forward = depth(targetState) >= depth(initialState)
                when {
                    motion.reduceAnimation ->
                        androidx.compose.animation.EnterTransition.None togetherWith
                                androidx.compose.animation.ExitTransition.None
                    forward -> androidx.compose.animation.ContentTransform(
                        targetContentEnter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(220)) +
                                androidx.compose.animation.slideInHorizontally(androidx.compose.animation.core.tween(260)) { it / 8 },
                        initialContentExit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(1, delayMillis = 259)),
                        targetContentZIndex = 1f,
                        sizeTransform = null,
                    )
                    else -> androidx.compose.animation.ContentTransform(
                        targetContentEnter = androidx.compose.animation.EnterTransition.None,
                        initialContentExit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(160)) +
                                androidx.compose.animation.slideOutHorizontally(androidx.compose.animation.core.tween(200)) { it / 8 },
                        targetContentZIndex = -1f,
                        sizeTransform = null,
                    )
                }
            },
            label = "settingsPage",
        ) { key ->
            val page = SETTINGS_CATEGORIES.firstOrNull { it.key == key }
            // While this switch is still moving, the pictures on
            // both pages hold still as first frames; they go live
            // only once the switch has settled and whole frames of
            // the landed page have been presented, so the slide
            // never shares its frames with a clock or a spring.
            val previewsLive = remember { mutableStateOf(false) }
            LaunchedEffect(transition.isRunning) {
                if (transition.isRunning) {
                    previewsLive.value = false
                } else {
                    withFrameNanos { }
                    withFrameNanos { }
                    previewsLive.value = true
                }
            }
            CompositionLocalProvider(LocalPreviewLive provides previewsLive.value) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    if (key == "amazonmatches") {
                        AmazonMusicMatchesScreen(contentPadding, onBack = goBack)
                    } else if (key == "amazonimport") {
                        AmazonMusicImportScreen(
                            contentPadding,
                            onBack = { amazonImportHelp = false },
                            onOpenMatches = { amazonImportHelp = false; openKey = "amazonmatches" },
                        )
                    } else {
                        val listState = pageLists.getOrPut(page?.key ?: "settings-root") { LazyListState() }
                        // How far this page has scrolled into its sticky
                        // stage's shrink: the header walking off the top
                        // is the measure, so the stage is compact exactly
                        // when it sticks and full again back at the top.
                        // Reduce animation snaps instead of shrinking.
                        val density = LocalDensity.current
                        val stageCollapse by remember(listState, motion.reduceAnimation) {
                            derivedStateOf {
                                val header = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 }
                                val scrolled = if (header == null) Float.MAX_VALUE else -header.offset.toFloat()
                                val range = with(density) { 180.dp.toPx() }
                                val fraction = (scrolled / range).coerceIn(0f, 1f)
                                if (motion.reduceAnimation) if (fraction > 0.5f) 1f else 0f else fraction
                            }
                        }
                        val roomSession = remember { RoomPageSession() }
                        // The gallery's clock is hosted above its list: cards
                        // come and go as they scroll, the loop stands.
                        if (page?.key == "audio-effects") {
                            PreviewClockHost(
                                audioEffectsSession.motion,
                                motion.reduceAnimation || motion.liteMode,
                            )
                        }
                        val pageRows = if (page == null) emptyList() else placed.filter { it.category == page && it.entry.title !in MAIN_PAGE_ONLY && it.entry.title !in (PAGE_OWNED[page.key] ?: emptySet()) }.groupBy { it.group }.toList()
                        // A setting opened from the search: its subsection unfolds and comes to the
                        // top, and the row itself says which one it is (see [FoundRow]).
                        LaunchedEffect(showing, page?.key == openKey) {
                            val title = showing ?: return@LaunchedEffect
                            if (page == null || page.key != openKey) return@LaunchedEffect
                            val at = pageRows.indexOfFirst { (_, rows) -> rows.any { it.entry.title == title } }
                            if (at < 0) return@LaunchedEffect
                            unfolded = unfolded + pageRows[at].first
                            listState.scrollToItem(itemOfGroup(page, pageRows.map { it.first }, at))
                        }
                        LazyColumn(
                            state = listState,
                            contentPadding = contentPadding,
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            if (page != null) {
                                item { PageHeader(com.opentune.ui.theme.tr(page.title), onBack = goBack) }
                                if (page.key == "audio-room") {
                                    // The stage card itself sticks and
                                    // melts over its controls — no dress
                                    // around it; the Discord card's
                                    // example melts the same way.
                                    stickyHeader(key = "preview:audio-room") {
                                        RoomStage(roomSession, stageCollapse)
                                    }
                                    // The hint is the foot of the stage's
                                    // own card, joined directly under it;
                                    // only the stage sticks, the hint
                                    // scrolls away under it.
                                    item(key = "hint:audio-room") { RoomHint() }
                                    item(key = "content:audio-room") { RoomControls(roomSession) }
                                } else if (page.key == "audio-effects") {
                                    audioEffectsItems(audioEffectsSession) { openKey = "audio-room" }
                                } else {
                                    PAGE_CONTENT[page.key]?.let { content ->
                                        item(key = "content:${page.key}") { content { openKey = it } }
                                    }
                                }
                                // A page of section pages (Audio Lab): one row per section, each
                                // opening its own page. The sections' settings are claimed on
                                // those pages, never here, so nothing is shown twice.
                                PAGE_CHILDREN[page.key]?.let { childKeys ->
                                    val children = childKeys.mapNotNull { k -> SETTINGS_CATEGORIES.firstOrNull { it.key == k } }
                                    if (children.isNotEmpty()) {
                                        item(key = "children:${page.key}") {
                                            GroupCard {
                                                children.forEachIndexed { i, child ->
                                                    if (i > 0) RowDivider()
                                                    NavRow(
                                                        child.title,
                                                        { openKey = child.key },
                                                        summary = sectionPageSummary(child),
                                                        icon = ImageVector.vectorResource(child.iconRes),
                                                        beta = child.beta,
                                                        titleMaxLines = 2,
                                                        summaryMaxLines = 2,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                                pageRows.forEach { (group, rows) ->
                                    item(key = "label:$group") {
                                        when {
                                            group in UNLABELLED_GROUPS -> androidx.compose.foundation.layout.Spacer(Modifier.height(12.dp))
                                            // The side-by-side group wears its label in the middle, over the pair.
                                            group in SIDE_BY_SIDE_GROUPS -> Text(
                                                com.opentune.ui.theme.tr(group).uppercase(),
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                textAlign = TextAlign.Center,
                                                modifier = Modifier.fillMaxWidth().padding(start = 28.dp, end = 28.dp, top = 28.dp, bottom = 10.dp),
                                            )
                                            else -> GroupLabel(group)
                                        }
                                    }
                                    if (group == "Discord card") {
                                        // Only the example card itself
                                        // sticks, melting to the screen's
                                        // edges over its controls like the
                                        // room's inner card; its label is a
                                        // scrolling row above it, gone by
                                        // the time the card sticks. The
                                        // preview entry itself stays claimed
                                        // for search, where it renders whole
                                        // at rest.
                                        item(key = "preview-label:$group") { GroupLabel("Live preview") }
                                        stickyHeader(key = "preview:$group") {
                                            DiscordCardExample(stageCollapse)
                                        }
                                    }
                                    item(key = "card:$group") {
                                        if (group == "Discord card") {
                                            // Its own page of sections; no outer card around them.
                                            rows.drop(1).forEach { it.entry.content() }
                                        } else {
                                            val shown = FOLDED_GROUPS[group]?.takeIf { group !in unfolded && it < rows.size }
                                            if (group in SIDE_BY_SIDE_GROUPS) {
                                                // No card behind this group: the pair sits on the page itself, together in the middle,
                                                // in the layout's order on every screen — the first name sits on the left.
                                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                                    Row(
                                                        horizontalArrangement = Arrangement.spacedBy(48.dp, Alignment.CenterHorizontally),
                                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                                                    ) {
                                                        rows.forEach { row -> row.entry.content() }
                                                    }
                                                }
                                            } else {
                                                GroupCard(if (motion.reduceAnimation) Modifier else Modifier.animateContentSize(spring(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow))) {
                                                    // A folded group may keep a tail visible under the fold
                                                    // (Discord below Spotify's tucked settings).
                                                    val tailCount = (FOLDED_TAIL[group] ?: 0).coerceAtMost(rows.size)
                                                    val tail = if (shown != null) tailCount.coerceAtMost((rows.size - shown).coerceAtLeast(0)) else 0
                                                    // Open with a tail: the fold row sits above the tail, not under it.
                                                    val body = if (shown == null && tailCount > 0 && FOLDED_GROUPS[group] != null) rows.dropLast(tailCount) else rows.take(shown ?: rows.size)
                                                    body.forEachIndexed { i, row ->
                                                        if (i > 0) RowDivider()
                                                        FoundRow(row.entry.title == showing, onShown = { showing = null }) { row.entry.content() }
                                                    }
                                                    // No fold row when nothing is actually hidden: a disconnected
                                                    // Spotify leaves only its account row and the Discord tail.
                                                    val hidden = rows.size - (FOLDED_GROUPS[group] ?: 0) - tail
                                                    if (FOLDED_GROUPS[group]?.let { it < rows.size } == true && hidden > 0) {
                                                        RowDivider()
                                                        SeeMoreRow(open = shown == null, hidden = hidden) {
                                                            unfolded = if (group in unfolded) unfolded - group else unfolded + group
                                                        }
                                                    }
                                                    if (tail > 0 || (shown == null && tailCount > 0 && FOLDED_GROUPS[group] != null)) rows.takeLast(maxOf(tail, tailCount)).forEach { row ->
                                                        RowDivider()
                                                        FoundRow(row.entry.title == showing, onShown = { showing = null }) { row.entry.content() }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    GROUP_NOTES[group]?.let { note ->
                                        item(key = "note:$group") {
                                            Text(
                                                note, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(start = 28.dp, end = 28.dp, top = 10.dp),
                                            )
                                        }
                                    }
                                }
                            } else {
                                item { PageHeader(com.opentune.ui.theme.tr("Settings"), onBack = onBack) }
                                item {
                                    TextField(
                                        value = query,
                                        onValueChange = { query = it },
                                        singleLine = true,
                                        placeholder = { Text(com.opentune.ui.theme.tr("Search settings")) },
                                        leadingIcon = { Icon(ImageVector.vectorResource(AppIcons.Search), null) },
                                        trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(ImageVector.vectorResource(AppIcons.Close), "Clear") } },
                                        shape = AppShapes.large,
                                        colors = TextFieldDefaults.colors(
                                            focusedIndicatorColor = Color.Transparent,
                                            unfocusedIndicatorColor = Color.Transparent,
                                            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                                        ),
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                                    )
                                }
                                if (q.isNotEmpty()) {
                                    val hits = SettingsSearch.find(q, searchable).map { placed[it] }
                                    val pages = SETTINGS_CATEGORIES.filter { c ->
                                        placed.none { it.entry.title == c.title } && SettingsSearch.names(q, listOf(c.title, com.opentune.i18n.Tr.t(c.title)))
                                    }
                                    if (hits.isEmpty() && pages.isEmpty()) {
                                        item { Text(com.opentune.i18n.Tr.f("No settings match \"{0}\".", q), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(24.dp)) }
                                    }
                                    if (pages.isNotEmpty()) {
                                        item(key = "hitpages") {
                                            GroupCard(Modifier.padding(top = 12.dp)) {
                                                pages.forEachIndexed { i, c ->
                                                    if (i > 0) RowDivider()
                                                    NavRow(c.title, { searchedPage = c.key; openKey = c.key }, summary = c.summary, icon = ImageVector.vectorResource(c.iconRes), titleMaxLines = 2, summaryMaxLines = 2)
                                                }
                                            }
                                        }
                                    }
                                    // The place with the best match first, and its rows the same way.
                                    hits.groupBy { it.category to it.group }.forEach { (where, rows) ->
                                        val (category, group) = where
                                        // A nested page's settings are named by the page that
                                        // opens it: "Audio Lab · Transition", not the section twice.
                                        val parent = NESTED_PAGES[category.key]?.let { k -> SETTINGS_CATEGORIES.firstOrNull { c -> c.key == k } }
                                        item(key = "hit:${category.key}:$group") {
                                            HitLabel(parent?.title ?: category.title, group) {
                                                searchedPage = category.key
                                                showing = rows.first().entry.title
                                                openKey = category.key
                                            }
                                        }
                                        item(key = "hitcard:${category.key}:$group") {
                                            GroupCard {
                                                rows.forEachIndexed { i, row ->
                                                    if (i > 0) RowDivider()
                                                    row.entry.content()
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    SETTINGS_HOME.forEach { (label, keys) ->
                                        val cats = keys.mapNotNull { k -> SETTINGS_CATEGORIES.firstOrNull { it.key == k } }
                                        item(key = "home:$label") { GroupLabel(label) }
                                        item(key = "homecard:$label") {
                                            GroupCard {
                                                cats.forEachIndexed { i, c ->
                                                    if (i > 0) RowDivider()
                                                    val summary = if (c.key == "account") {
                                                        if (signedIn) account?.name ?: "Signed in to YouTube Music" else "Not signed in"
                                                    } else {
                                                        c.summary
                                                    }
                                                    // The account row wears the signed-in Google photo in place of the icon.
                                                    val avatar = account?.thumbnailUrl?.takeIf { c.key == "account" && signedIn }
                                                    NavRow(
                                                        c.title,
                                                        { openKey = c.key },
                                                        summary = summary,
                                                        icon = if (avatar == null) ImageVector.vectorResource(c.iconRes) else null,
                                                        dot = c.key == "updates" && updatePending,
                                                        badge = if (c.key == "updates") BuildConfig.VERSION_NAME else null,
                                                        leading = avatar?.let { url -> { Artwork(url, Modifier.size(28.dp), CircleShape) } },
                                                        beta = c.beta,
                                                        titleMaxLines = 2,
                                                        summaryMaxLines = 2,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                                item {
                                    Text(
                                        com.opentune.i18n.Tr.f("NepTune {0} • GNU GPL v3 • Lyrics from LRCLIB", BuildConfig.VERSION_NAME),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.fillMaxWidth().padding(28.dp),
                                    )
                                }
                            }
                        }
                        // The room page's wipe behind the status bar,
                        // exactly as it always was: its picture's own
                        // background is the wipe there. The Discord card
                        // page paints no strip of its own — like the
                        // room, its example card itself sticks to the
                        // top of the screen and its own background runs
                        // behind the transparent status bar, covering
                        // it to exactly the card's extent, while the
                        // card's words take the bar's inset inside.
                        if (page?.key == "audio-room") {
                            Box(
                                Modifier.align(Alignment.TopCenter).fillMaxWidth()
                                    .height(contentPadding.calculateTopPadding())
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = stageCollapse))
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * What a section page's row says on its parent page: the section's live
 * state, read from the same settings its page writes, so the parent page
 * reports the sound as it is. A section with no live state to report keeps
 * its category summary.
 */
@Composable
private fun sectionPageSummary(child: SettingsCategory): String {
    val pb by AppSettings.playback.collectAsState()
    val eq by AppSettings.equalizer.collectAsState()
    val sound by AppSettings.sound.collectAsState()
    return when (child.key) {
        "audio-equalizer" -> when {
            eq.enabled && eq.headphone != null -> "On, with headphone correction"
            eq.enabled -> "On"
            eq.headphone != null -> "Off, headphone correction still runs"
            else -> "Off"
        }
        "audio-effects" -> {
            // Every effect that is shaping the sound is named, the
            // engines and loudness included, so this row never says
            // "All off" over a running effect. Settings that only
            // guard or budget the effects — Prevent clipping, the
            // watchdog, Effects performance — make no sound of their
            // own and stay unnamed. The list is capped so the row
            // keeps its two lines however much is on at once.
            val eng = pb.engines
            val active = buildList {
                if (pb.room.enabled) add("3D room · ${pb.room.preset.label}")
                val preset = RemixPreset.matching(sound)
                if (preset == null) add("Custom remix")
                else if (preset != RemixPreset.NORMAL) add(preset.label)
                if (pb.clarity) add("Clarity")
                if (pb.spatialAudio) add("Spatial audio")
                if (pb.systemSpatialAudio) add("System spatial audio")
                if (pb.loudnessNormalization) add("Loudness normalization")
                if (eng.crossfeed != CrossfeedChoice.OFF) add(eng.crossfeed.label)
                if (eng.stemRoom) add("Stem room")
                val anyUnit = eng.gate || eng.compressor || eng.transient || eng.saturation ||
                        eng.filter || eng.chorus || eng.delay || eng.stereo || eng.mono
                if (eng.studioRack && anyUnit) add("Studio rack")
                if (eng.mixer) add("Mixer")
                if (eng.replayGain != ReplayGainChoice.OFF) add("ReplayGain")
                if (eng.loudnessPreampDb != 0f) add("Preamp")
            }
            when {
                active.isEmpty() -> com.opentune.i18n.Tr.t("All off")
                active.size <= 4 -> active.joinToString(", ") { com.opentune.i18n.Tr.t(it) }
                else -> active.take(4).joinToString(", ") { com.opentune.i18n.Tr.t(it) } +
                        ", " + com.opentune.i18n.Tr.f("+{0} more", active.size - 4)
            }
        }
        "audio-quality" -> {
            val addon = when (pb.addonQuality) {
                "AUTO" -> "Add-on quality Auto"
                "HI_RES" -> "Add-on quality Hi-Res"
                "LOSSLESS" -> "Add-on quality FLAC"
                else -> "Add-on quality High"
            }
            if (pb.losslessStreaming) "$addon · lossless on" else addon
        }
        "audio-transition" -> when {
            pb.automix -> "Automix"
            pb.crossfadeSeconds > 0 -> com.opentune.i18n.Tr.f("Crossfade {0} s", pb.crossfadeSeconds)
            else -> "Off: songs play back to back"
        }
        "audio-output" -> when {
            pb.bitPerfectMode != com.opentune.data.settings.BitPerfectOutput.OFF -> pb.bitPerfectMode.label
            pb.preferUsbDac -> "Prefer USB DAC"
            else -> "Android output"
        }
        else -> child.summary
    }
}

/** What the Audio sources row says: how many lossless sources are on, or that there are none yet. */
@Composable
private fun audioSourcesSummary(): String {
    val addons by com.opentune.data.addons.AddonStore.addons.collectAsState()
    val on = addons.count { it.enabled && !it.ownerOff }
    return when {
        addons.isEmpty() -> com.opentune.i18n.Tr.t("Add lossless sources and choose their order")
        on == 1 -> com.opentune.i18n.Tr.t("1 lossless source on · choose the order")
        else -> com.opentune.i18n.Tr.f("{0} lossless sources on · choose the order", on)
    }
}

/** One developer on the About page: the photo, the name under it, and a GitHub badge on the photo's corner — the badge alone is the button, and it opens the profile. */
@Composable
private fun DeveloperCard(name: String, avatarUrl: String, profileUrl: String) {
    val context = LocalContext.current
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(vertical = 8.dp),
    ) {
        Box {
            Artwork(avatarUrl, Modifier.size(64.dp), CircleShape)
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape)
                    .border(2.dp, MaterialTheme.colorScheme.background, CircleShape)
                    .clickable { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, profileUrl.toUri())) } },
            ) {
                Icon(githubLogo, "GitHub", Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurface)
            }
        }
        Text(name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp))
    }
}

/**
 * The About page's Contributors sheet: the repo's contributors, read from
 * GitHub as the sheet opens (see [com.opentune.data.Contributors]), one row
 * per person, a tap opening their GitHub profile.
 */
@Composable
private fun ContributorsSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var people by remember { mutableStateOf<List<com.opentune.data.Contributors.Person>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val loaded = com.opentune.data.Contributors.people()
        if (loaded == null) failed = true else people = loaded
    }
    com.opentune.ui.components.FloatingCard(onDismiss = onDismiss, title = "Contributors", icon = ImageVector.vectorResource(AppIcons.People)) {
        val list = people
        when {
            failed -> Text(
                com.opentune.i18n.Tr.f("Couldn't load the contributors. Check your connection and try again."),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 14.dp),
            )
            list == null -> Box(Modifier.fillMaxWidth().padding(vertical = 22.dp), contentAlignment = Alignment.Center) {
                androidx.compose.material3.CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp)
            }
            list.isEmpty() -> Text(
                com.opentune.i18n.Tr.f("No contributors yet."),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 14.dp),
            )
            else -> list.forEach { person ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Artwork(person.avatarUrl, Modifier.size(44.dp), CircleShape)
                    Text(person.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 14.dp).weight(1f))
                    // Only the GitHub badge is the button, as on the developers' cards above.
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape)
                            .clickable { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, person.profileUrl.toUri())) } },
                    ) {
                        Icon(githubLogo, "GitHub", Modifier.size(19.dp), tint = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }
}

/** Where a page's [at]th subsection starts in its list, counting what the page puts above and between them. */
private fun itemOfGroup(page: SettingsCategory, groups: List<String>, at: Int): Int {
    var index = 1
    if (page.key in PAGE_CONTENT) index++
    if (PAGE_CHILDREN[page.key].orEmpty().isNotEmpty()) index++
    groups.take(at).forEach { group ->
        index += 2
        if (group == "Discord card") index += 2
        if (group in GROUP_NOTES) index++
    }
    return index
}

/** Where a search result lives, "Player · Seek bar": tapping it opens that place. */
@Composable
private fun HitLabel(page: String, group: String, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 16.dp).clickable(onClickLabel = com.opentune.ui.theme.tr("Open"), role = androidx.compose.ui.semantics.Role.Button, onClick = onOpen)
            .padding(start = 28.dp, end = 24.dp, top = 12.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            listOf(page, group).map { com.opentune.ui.theme.tr(it) }.distinct().joinToString(" · ").uppercase(),
            style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f),
        )
        Icon(ImageVector.vectorResource(AppIcons.ChevronRight), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
    }
}

/** A row on its page. The one a search led to scrolls into sight and is tinted for a moment. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun FoundRow(found: Boolean, onShown: () -> Unit, content: @Composable () -> Unit) {
    val sight = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    var tinted by remember { mutableStateOf(false) }
    val tint by animateFloatAsState(if (tinted) 0.16f else 0f, spring(stiffness = Spring.StiffnessLow), label = "found")
    val color = MaterialTheme.colorScheme.primary
    LaunchedEffect(found) {
        if (!found) return@LaunchedEffect
        try {
            tinted = true
            // Once the page has slid in and its subsection has unfolded.
            kotlinx.coroutines.delay(400)
            sight.bringIntoView()
            kotlinx.coroutines.delay(1_400)
        } finally { tinted = false }
        onShown()
    }
    androidx.compose.foundation.layout.Column(
        Modifier.bringIntoViewRequester(sight).drawBehind { if (tint > 0f) drawRect(color, alpha = tint) },
    ) { content() }
}

/** The last row of a folded subsection: "See more" with how many are tucked away, or "See less". */
@Composable
internal fun SeeMoreRow(open: Boolean, hidden: Int, onClick: () -> Unit) {
    val turn by animateFloatAsState(if (open) 180f else 0f, spring(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow), label = "seeMore")
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 72.dp, end = 24.dp, top = 16.dp, bottom = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (open) "See less" else com.opentune.i18n.Tr.f("See {0} more", hidden),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        Icon(ImageVector.vectorResource(AppIcons.ExpandMore), null, Modifier.graphicsLayer { rotationZ = turn }, tint = MaterialTheme.colorScheme.primary)
    }
}

/**
 * Puts every setting on its category page, in the order [SETTINGS_CATEGORIES]
 * lists them; one it doesn't name goes under "More" on its old section's page.
 */
private fun place(sections: List<Section>): List<Placed> {
    val byTitle = sections.flatMap { s -> s.entries.map { it to s.title } }.associateBy { it.first.title }
    val used = mutableSetOf<String>()
    val out = mutableListOf<Placed>()
    // Every named setting first, so a page's "More" only gets what no page claims.
    SETTINGS_CATEGORIES.forEach { c ->
        c.groups.forEach { (group, titles) ->
            titles.forEach { t -> byTitle[t]?.let { (e, _) -> out += Placed(e, c, group); used += t } }
        }
    }
    SETTINGS_CATEGORIES.forEach { c ->
        byTitle.values.filter { (e, section) -> e.title !in used && SECTION_HOME[section] == c.key }
            .forEach { (e, _) -> out += Placed(e, c, "More"); used += e.title }
    }
    // Anything left (a section with no page) still shows, on About.
    val about = SETTINGS_CATEGORIES.last()
    byTitle.values.filter { (e, _) -> e.title !in used }.forEach { (e, _) -> out += Placed(e, about, "More") }
    return out
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun settingsSections(
    onOpenEqualizer: () -> Unit,
    onOpenReplay: () -> Unit,
    onOpenWrapped: () -> Unit,
    onSignIn: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenSpotify: () -> Unit,
    onOpenDevices: () -> Unit,
    onOpenDiscord: () -> Unit,
    onOpenConnect: () -> Unit,
    onOpenTelegram: () -> Unit,
    onOpenAmazonImport: () -> Unit,
    onOpenDiscordCard: () -> Unit = {},
    onOpenAudioSources: () -> Unit = {},
): List<Section> {
    // Read so a configuration pushed from the dashboard redraws the links below.
    com.opentune.data.config.RemoteConfig.state.collectAsState().value
    val links = com.opentune.data.config.RemoteConfig.current
    val discord by com.opentune.data.discord.DiscordRpc.account.collectAsState()
    val discordOn by com.opentune.data.discord.DiscordRpc.enabled.collectAsState()
    val discordStatus by com.opentune.data.discord.DiscordRpc.status.collectAsState()
    val discordProblem by com.opentune.data.discord.DiscordRpc.problem.collectAsState()
    val signedIn by AccountStore.signedIn.collectAsState()
    val account by AccountStore.account.collectAsState()
    val accounts by AccountStore.accounts.collectAsState()
    val done by Downloads.done.collectAsState(remember { Downloads.doneNow() })
    var downloadQualityDialog by remember { mutableStateOf(false) }
    var downloadedPlaybackDialog by remember { mutableStateOf(false) }
    var lyricsSourcesDialog by remember { mutableStateOf(false) }
    var bitPerfectSheet by remember { mutableStateOf(false) }
    var lastFmDialog by remember { mutableStateOf(false) }
    var serverDialog by remember { mutableStateOf(false) }
    var listenBrainzDialog by remember { mutableStateOf(false) }
    var musicAssistantDialog by remember { mutableStateOf(false) }
    val musicAssistantToken by com.opentune.cast.MaServer.hasToken.collectAsState()
    val musicAssistantAddress by com.opentune.cast.MaServer.address.collectAsState()
    var sponsorBlockDialog by remember { mutableStateOf(false) }
    var update by remember { mutableStateOf<UpdateCheck.Release?>(null) }
    var showWhatsNew by remember { mutableStateOf(false) }
    var checkingUpdates by remember { mutableStateOf(false) }
    var supportDialog by remember { mutableStateOf(false) }
    var contributorsOpen by remember { mutableStateOf(false) }
    val pendingUpdate by UpdateCheck.pending.collectAsState()
    var updateBytes by remember { mutableStateOf(0L) }
    var playerStyleDialog by remember { mutableStateOf(false) }
    var automixPerformanceDialog by remember { mutableStateOf(false) }
    var remixOpen by remember { mutableStateOf(false) }
    val sound by AppSettings.sound.collectAsState()
    val eq by AppSettings.equalizer.collectAsState()
    var profileDialog by remember { mutableStateOf(false) }
    var appIconDialog by remember { mutableStateOf(false) }
    var fontDialog by remember { mutableStateOf(false) }
    var languageDialog by remember { mutableStateOf(false) }
    var recommenderDialog by remember { mutableStateOf(false) }
    var notificationControlsDialog by remember { mutableStateOf(false) }
    var historyTargetDialog by remember { mutableStateOf(false) }
    var followedDialog by remember { mutableStateOf(false) }
    var hiddenDialog by remember { mutableStateOf(false) }
    val hidden by LibraryStore.hidden.collectAsState()
    val followedArtists by NewReleases.followed.collectAsState()
    val listenBrainz by ListenBrainz.account.collectAsState()
    val listensWaiting by ListenBrainz.queued.collectAsState()
    val musicServer by Subsonic.server.collectAsState()
    val telegram by com.opentune.data.telegram.Telegram.state.collectAsState()
    val telegramLibrary by com.opentune.data.telegram.Telegram.library.collectAsState()
    var lyricsAnimationDialog by remember { mutableStateOf(false) }
    var dockMotionDialog by remember { mutableStateOf(false) }
    var dockLensDialog by remember { mutableStateOf(false) }
    var glassStyleDialog by remember { mutableStateOf(false) }
    var sheetStyleDialog by remember { mutableStateOf(false) }
    var pageLayoutDialog by remember { mutableStateOf(false) }
    var choiceMenusDialog by remember { mutableStateOf(false) }
    var artistShadeDialog by remember { mutableStateOf(false) }
    var listBackgroundDialog by remember { mutableStateOf(false) }
    var pageButtonsDialog by remember { mutableStateOf(false) }
    var pageTransitionDialog by remember { mutableStateOf(false) }
    var openingSeasonDialog by remember { mutableStateOf(false) }
    var coverChangeDialog by remember { mutableStateOf(false) }
    var controlStyleDialog by remember { mutableStateOf(false) }
    val lastFm by LastFm.account.collectAsState()
    val scrobblesWaiting by LastFm.queued.collectAsState()
    val lyricsSettings by AppSettings.lyrics.collectAsState()
    var confirmSignOut by remember { mutableStateOf(false) }
    var confirmBeta by remember { mutableStateOf(false) }
    var listenAsOpen by remember { mutableStateOf(false) }
    if (listenAsOpen) ListenAsSheet(
        onDismiss = { listenAsOpen = false },
        onAddAccount = { listenAsOpen = false; onSignIn() },
        onSignOutActive = { confirmSignOut = true },
    )
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(update) { updateBytes = withContext(Dispatchers.IO) { Updater.cachedBytes(context) } }
    val theme by AppSettings.theme.collectAsState()
    val pb by AppSettings.playback.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    // The engines' one handle, as on the effects page: the search
    // rows below read this snapshot and write back through the
    // same copy, so a row never reaches past its own field.
    val eng = pb.engines
    fun updateEngines(change: (EngineSettings) -> EngineSettings) {
        AppSettings.updatePlayback { it.copy(engines = change(it.engines)) }
    }
    val lib by AppSettings.library.collectAsState()
    // What other settings decide, for the rows they make do nothing: those are shown greyed out,
    // with what turns them on, and keep what they're set to for when it does.
    val poster = ui.pageLayout == com.opentune.data.settings.PageLayout.POSTER
    val reduced = ui.reduceAnimation
    // Whether the phone and its settings leave room for extra motion.
    val lively = com.opentune.ui.theme.schemeFades()
    val appleStyle = ui.playerStyle == PlayerStyle.APPLE_MUSIC
    val amoledPlayer = theme.playerBackground == PlayerBackground.AMOLED
    // The tabs are in a rail down the side in this window (AppRoot picks it the same way), not the dock.
    val railShown = with(androidx.compose.ui.platform.LocalDensity.current) {
        val window = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
        com.opentune.ui.appLayout(window.width.toDp().value.toInt(), window.height.toDp().value.toInt(), hasSong = false, wideLayout = ui.wideLayout).nav == com.opentune.ui.NavChrome.RAIL
    }
    val metered = remember { AppSettings.onMeteredNetwork() }
    val savingData by com.opentune.data.DataPolicy.now.collectAsState()
    val spotifyConnected by com.opentune.ui.spotify.SpotifyConnection.connected.collectAsState()
    val spotifyProblem by com.opentune.ui.spotify.SpotifyConnection.problem.collectAsState()
    val spotifySync by com.opentune.data.spotify.SpotifySync.status.collectAsState()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { com.opentune.ui.spotify.SpotifyConnection.refresh() } }
    var qualityDialog by remember { mutableStateOf<Boolean?>(null) } // true = Wi-Fi, false = mobile
    if (remixOpen) {
        ChoiceSheet(
            title = "Remix",
            options = RemixPreset.entries,
            selected = RemixPreset.matching(sound) ?: RemixPreset.NORMAL,
            label = { it.label },
            onSelect = { preset -> AppSettings.updateSound { preset.sound } },
            onDismiss = { remixOpen = false },
        )
    }
    var folderDialog by remember { mutableStateOf(false) }
    // Outside the sheet: the sheet closes as the picker opens, and the picker's answer still lands.
    val pickMusicFolder = com.opentune.ui.library.rememberMusicFolderPicker()
    var cacheBytes by remember { mutableLongStateOf(0L) }
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { cacheBytes = withContext(Dispatchers.IO) { AudioCache.usedBytes(context) } }
    var playlistCacheBytes by remember { mutableLongStateOf(0L) }
    LaunchedEffect(lib.cachePlaylists) {
        playlistCacheBytes = if (lib.cachePlaylists) withContext(Dispatchers.IO) { com.opentune.data.library.LibraryCache.playlistBytes() } else 0L
    }

    // Podcasts go in the export only when the person says so: a private feed's link can hold its key.
    // Saveable: the file picker's answer can come back to a recreated screen.
    var askPodcastExport by rememberSaveable { mutableStateOf(false) }
    var exportPodcasts by rememberSaveable { mutableStateOf(false) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val withPodcasts = exportPodcasts
        scope.launch {
            message = runCatching {
                withContext(Dispatchers.IO) {
                    val doc = DataBackup.export(includePodcasts = withPodcasts)
                    checkNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(doc.toString().toByteArray()) }
                }
                if (withPodcasts) "Exported settings, history, likes, playlists and podcasts."
                else "Exported settings, history, likes and playlists."
            }.getOrElse { com.opentune.i18n.Tr.f("Export failed: {0}", it.message) }
        }
    }
    fun export(withPodcasts: Boolean) {
        askPodcastExport = false
        exportPodcasts = withPodcasts
        exporter.launchSafely(context, "opentune-backup.json")
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            message = runCatching {
                val doc = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use {
                        AppSettings.json.parseToJsonElement(it.readBytes().decodeToString())
                    } as? JsonObject ?: error("not a NepTune export")
                }
                if (DataBackup.import(doc)) "Imported data and merged podcast subscriptions and progress."
                else "Imported settings, history, likes and playlists."
            }.getOrElse { com.opentune.i18n.Tr.f("Import failed: {0}", it.message) }
        }
    }

    var videoQualityDialog by remember { mutableStateOf<Boolean?>(null) } // true = Wi-Fi, false = mobile
    videoQualityDialog?.let { wifi ->
        ChoiceSheet(
            title = if (wifi) "Video quality on Wi-Fi" else "Video quality on mobile data",
            options = com.opentune.data.innertube.VideoQuality.CHOICES,
            selected = if (wifi) pb.wifiVideoQuality else pb.mobileVideoQuality,
            label = { if (it == com.opentune.data.innertube.VideoQuality.AUTO) "Auto · follows the connection" else com.opentune.data.innertube.VideoQuality.label(it) },
            onSelect = { q -> AppSettings.updatePlayback { com.opentune.data.innertube.VideoQuality.withChoice(it, metered = !wifi, rung = q) } },
            onDismiss = { videoQualityDialog = null },
        )
    }
    qualityDialog?.let { wifi ->
        ChoiceSheet(
            title = if (wifi) "Quality on Wi-Fi" else "Quality on mobile data",
            options = AudioQuality.entries,
            selected = if (wifi) pb.wifiQuality else pb.mobileQuality,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { q -> AppSettings.updatePlayback { if (wifi) it.copy(wifiQuality = q) else it.copy(mobileQuality = q) } },
            onDismiss = { qualityDialog = null },
        )
    }
    if (lyricsSourcesDialog) LyricsSourcesDialog(onDismiss = { lyricsSourcesDialog = false })
    if (lastFmDialog) LastFmDialog(onDismiss = { lastFmDialog = false })
    if (serverDialog) ServerDialog(onDismiss = { serverDialog = false })
    if (listenBrainzDialog) ListenBrainzDialog(onDismiss = { listenBrainzDialog = false })
    if (musicAssistantDialog) MusicAssistantDialog(onDismiss = { musicAssistantDialog = false })
    if (sponsorBlockDialog) SponsorBlockDialog(onDismiss = { sponsorBlockDialog = false })
    update?.let { UpdateDialog(it, onDismiss = { update = null }) }
    if (showWhatsNew) com.opentune.ui.components.WhatsNewSheet(
        com.opentune.ui.components.WhatsNew.since(null, BuildConfig.VERSION_NAME, BuildConfig.CHANGELOG),
        BuildConfig.VERSION_NAME, onDismiss = { showWhatsNew = false },
    )
    if (supportDialog) com.opentune.ui.components.SupportDialog(onDismiss = { supportDialog = false })
    if (contributorsOpen) ContributorsSheet { contributorsOpen = false }
    if (followedDialog) FollowedArtistsDialog(onDismiss = { followedDialog = false })
    if (hiddenDialog) HiddenDialog(onDismiss = { hiddenDialog = false })
    if (appIconDialog) AppIconDialog { appIconDialog = false }
    if (fontDialog) com.opentune.ui.theme.FontSettingsSheet { fontDialog = false }
    if (profileDialog) {
        ChoiceSheet(
            title = "Performance profile",
            options = com.opentune.data.settings.PerformanceProfile.entries,
            selected = ui.performanceProfile,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { profile ->
                val (newUi, newPb) = com.opentune.data.settings.performanceApplied(AppSettings.ui.value, AppSettings.playback.value, profile)
                AppSettings.updateUi { newUi }
                AppSettings.updatePlayback { newPb }
                // The glass's costlier layers go with Battery saver, and come back with High performance.
                when (profile) {
                    com.opentune.data.settings.PerformanceProfile.BATTERY_SAVER -> com.opentune.ui.components.GlassPerformance.choose(true)
                    com.opentune.data.settings.PerformanceProfile.PERFORMANCE -> com.opentune.ui.components.GlassPerformance.choose(false)
                    else -> Unit
                }
            },
            onDismiss = { profileDialog = false },
        )
    }
    if (automixPerformanceDialog) {
        ChoiceSheet(
            title = "Automix performance",
            options = com.opentune.data.settings.AutomixPerformance.entries,
            selected = pb.automixPerformance,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { v -> AppSettings.updatePlayback { it.copy(automixPerformance = v) } },
            onDismiss = { automixPerformanceDialog = false },
        )
    }
    if (playerStyleDialog) {
        ChoiceSheet(
            title = "Player layout",
            options = PlayerStyle.entries,
            selected = ui.playerStyle,
            label = { "${it.label} · ${it.summary}" },
            // The Apple-inspired style is edge-to-edge artwork, so choosing it turns that on; it can be turned off after.
            onSelect = { v -> AppSettings.updateUi { it.copy(playerStyle = v, fullScreenCover = it.fullScreenCover || v == PlayerStyle.APPLE_MUSIC) } },
            onDismiss = { playerStyleDialog = false },
        )
    }
    if (languageDialog) {
        ChoiceSheet(
            title = com.opentune.ui.theme.tr("App language"),
            options = com.opentune.ui.theme.AppLanguage.entries,
            selected = com.opentune.ui.theme.AppLanguages.selected(context),
            label = { it.label },
            onSelect = { language -> languageDialog = false; com.opentune.ui.theme.AppLanguages.select(context, language) },
            onDismiss = { languageDialog = false },
        )
    }
    if (notificationControlsDialog) {
        ChoiceSheet(
            title = "Media notification buttons",
            options = NotificationControls.entries,
            selected = pb.notificationControls,
            label = { it.label },
            onSelect = { buttons -> AppSettings.updatePlayback { it.copy(notificationControls = buttons) } },
            onDismiss = { notificationControlsDialog = false },
        )
    }
    if (historyTargetDialog) {
        ChoiceSheet(
            title = "Sync listening history",
            options = com.opentune.data.history.ListeningHistoryTarget.entries,
            selected = pb.listeningHistoryTarget,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { target -> AppSettings.updatePlayback { it.copy(listeningHistoryTarget = target) } },
            onDismiss = { historyTargetDialog = false },
        )
    }
    if (recommenderDialog) {
        ChoiceSheet(
            title = "Recommendations",
            options = Recommender.entries,
            selected = pb.recommender,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { r ->
                com.opentune.data.MusicRepository.refreshHomeRecommendations()
                com.opentune.ui.ScreenCache.invalidate(com.opentune.ui.home.homeCacheKey(r))
                AppSettings.updatePlayback { it.copy(recommender = r) }
            },
            onDismiss = { recommenderDialog = false },
        )
    }
    if (controlStyleDialog && ui.playerStyle != PlayerStyle.APPLE_MUSIC) {
        ChoiceSheet(
            title = "Player buttons",
            options = ControlStyle.entries,
            selected = ui.controlStyle,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { c -> AppSettings.updateUi { it.copy(controlStyle = c) } },
            onDismiss = { controlStyleDialog = false },
        )
    }
    if (dockMotionDialog) {
        ChoiceSheet(
            title = "Dock animation",
            options = DockMotion.entries,
            selected = ui.dockMotion,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { m -> AppSettings.updateUi { it.copy(dockMotion = m) } },
            onDismiss = { dockMotionDialog = false },
        )
    }
    if (dockLensDialog) {
        ChoiceSheet(
            title = "Dock lens",
            options = DockLens.entries,
            selected = ui.dockLens,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { l -> AppSettings.updateUi { it.copy(dockLens = l) } },
            onDismiss = { dockLensDialog = false },
        )
    }
    if (artistShadeDialog) {
        ChoiceSheet(
            title = "Artist page shade",
            options = com.opentune.data.settings.ArtistShade.entries,
            selected = ui.artistShade,
            label = { "${com.opentune.i18n.Tr.t(it.label)} · ${com.opentune.i18n.Tr.t(it.summary)}" },
            onSelect = { m -> AppSettings.updateUi { it.copy(artistShade = m) } },
            onDismiss = { artistShadeDialog = false },
        )
    }
    if (listBackgroundDialog) {
        ChoiceSheet(
            title = "Playlist page background",
            options = com.opentune.data.settings.ListBackground.entries,
            selected = ui.listBackground,
            label = { "${com.opentune.i18n.Tr.t(it.label)} · ${com.opentune.i18n.Tr.t(it.summary)}" },
            onSelect = { m -> AppSettings.updateUi { it.copy(listBackground = m) } },
            onDismiss = { listBackgroundDialog = false },
        )
    }
    if (pageButtonsDialog) {
        ChoiceSheet(
            title = "Page buttons",
            options = com.opentune.data.settings.PageButtons.entries,
            selected = ui.pageButtons,
            label = { "${com.opentune.i18n.Tr.t(it.label)} · ${com.opentune.i18n.Tr.t(it.summary)}" },
            onSelect = { b -> AppSettings.updateUi { it.copy(pageButtons = b) } },
            onDismiss = { pageButtonsDialog = false },
        )
    }
    if (choiceMenusDialog) {
        ChoiceSheet(
            title = "Choice menus",
            options = ChoiceMenuStyle.entries,
            selected = ui.choiceMenus,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { m -> AppSettings.updateUi { it.copy(choiceMenus = m) } },
            onDismiss = { choiceMenusDialog = false },
        )
    }
    if (pageLayoutDialog) {
        ChoiceSheet(
            title = "Page layout",
            options = com.opentune.data.settings.PageLayout.entries,
            selected = ui.pageLayout,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { l -> AppSettings.updateUi { it.copy(pageLayout = l) } },
            onDismiss = { pageLayoutDialog = false },
        )
    }
    if (sheetStyleDialog) {
        ChoiceSheet(
            title = "Sheet style",
            options = com.opentune.data.settings.SheetStyle.entries,
            selected = ui.sheetStyle,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { s -> AppSettings.updateUi { it.copy(sheetStyle = s) } },
            onDismiss = { sheetStyleDialog = false },
        )
    }
    if (glassStyleDialog) {
        ChoiceSheet(
            title = "Glass style",
            options = GlassStyle.entries,
            selected = ui.glassStyle,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { g -> AppSettings.updateUi { it.copy(glassStyle = g) } },
            onDismiss = { glassStyleDialog = false },
        )
    }
    if (pageTransitionDialog) {
        ChoiceSheet(
            title = "Page transitions",
            options = PageTransition.entries,
            selected = ui.pageTransition,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { t -> AppSettings.updateUi { it.copy(pageTransition = t) } },
            onDismiss = { pageTransitionDialog = false },
        )
    }
    if (openingSeasonDialog) {
        ChoiceSheet(
            title = "Opening season",
            options = com.opentune.data.settings.OpeningSeason.entries,
            selected = ui.openingSeason,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { o -> AppSettings.updateUi { it.copy(openingSeason = o) } },
            onDismiss = { openingSeasonDialog = false },
        )
    }
    if (coverChangeDialog) {
        ChoiceSheet(
            title = "Song change",
            options = CoverChange.entries,
            selected = ui.coverChange,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { c -> AppSettings.updateUi { it.copy(coverChange = c) } },
            onDismiss = { coverChangeDialog = false },
        )
    }
    if (lyricsAnimationDialog) {
        ChoiceSheet(
            title = "Lyrics animation",
            options = LyricsAnimation.entries,
            selected = ui.lyricsAnimation,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { a -> AppSettings.updateUi { it.copy(lyricsAnimation = a) } },
            onDismiss = { lyricsAnimationDialog = false },
        )
    }
    if (downloadQualityDialog) {
        ChoiceSheet(
            title = "Download quality",
            options = AudioQuality.entries,
            selected = lib.downloadQuality,
            label = { "${it.label} · ${if (it == AudioQuality.MAX) "Lossless from add-ons when available; YouTube fallback" else it.summary}" },
            onSelect = { q -> AppSettings.updateLibrary { it.copy(downloadQuality = q) } },
            onDismiss = { downloadQualityDialog = false },
        )
    }
    if (downloadedPlaybackDialog) {
        val pb by AppSettings.playback.collectAsState()
        ChoiceSheet(
            title = "Stream downloaded songs",
            options = com.opentune.data.download.DownloadedPlayback.entries,
            selected = pb.downloadedPlayback,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { c -> AppSettings.updatePlayback { it.withDownloadedPlayback(c) } },
            onDismiss = { downloadedPlaybackDialog = false },
        )
    }
    if (confirmBeta) {
        FloatingDialog(
            onDismissRequest = { confirmBeta = false },
            title = { Text("Turn on beta versions?") },
            text = { Text("Betas bring new features early and may have bugs. Turning this off keeps the beta you have until a newer full version is out.") },
            confirmButton = { SheetButton("Turn on", onClick = { confirmBeta = false; UpdateCheck.setBeta(context, true) }) },
            dismissButton = { SheetButton("Cancel", onClick = { confirmBeta = false }, closes = true) },
        )
    }
    if (confirmSignOut) {
        FloatingDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text("Sign out?") },
            text = { Text("Your likes and playlists on this device stay. YouTube Music stops seeing what you play here.") },
            confirmButton = {
                SheetButton("Sign out", tone = SheetTone.Danger, onClick = {
                    confirmSignOut = false
                    AccountStore.signOut()
                    // Every cookie goes, so Spotify's sign-in is put back afterwards.
                    com.opentune.ui.spotify.SpotifyConnection.keepingSpotify { android.webkit.CookieManager.getInstance().removeAllCookies(it) }
                })
            },
            dismissButton = { SheetButton("Cancel", onClick = { confirmSignOut = false }, closes = true) },
        )
    }
    if (folderDialog) {
        var folders by remember { mutableStateOf<List<Pair<String, Int>>>(emptyList()) }
        LaunchedEffect(Unit) { folders = runCatching { LocalMusic.folders(context) }.getOrDefault(emptyList()) }
        // Besides the phone's audio folders: the folder picked through Android's picker (read on
        // its own, without access to every audio file), and a row to pick one.
        // Never one of MediaStore's folders: those don't start with "//".
        val pickedRow = "//picked"
        val pickRow = "//pick"
        ChoiceSheet(
            title = "Local music folder",
            options = listOf<String?>(null) + folders.map { it.first } + listOfNotNull(lib.localTree?.let { pickedRow }) + pickRow,
            selected = if (lib.localTree != null) pickedRow else lib.localFolder,
            label = { f ->
                when (f) {
                    null -> "All audio folders · Every song on the phone"
                    pickRow -> "Choose a folder… · NepTune reads only that folder and its subfolders"
                    pickedRow -> com.opentune.i18n.Tr.f("{0} · The folder you picked", lib.localTreeName ?: com.opentune.i18n.Tr.t("Picked folder"))
                    else -> {
                        val n = folders.firstOrNull { it.first == f }?.second ?: 0
                        "$f · $n ${if (n == 1) "song" else "songs"}"
                    }
                }
            },
            onSelect = { f ->
                when (f) {
                    pickRow -> pickMusicFolder()
                    pickedRow -> Unit
                    else -> {
                        // One of the phone's own folders: the picked folder steps aside.
                        if (lib.localTree != null) com.opentune.data.local.MusicFolder.forget(context)
                        AppSettings.updateLibrary { it.copy(localFolder = f) }
                    }
                }
            },
            onDismiss = { folderDialog = false },
        )
    }
    if (askPodcastExport) {
        FloatingDialog(
            onDismissRequest = { askPodcastExport = false },
            title = { Text("Include podcasts?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Your podcast subscriptions and progress go in the file too. A private or paid feed's link can hold its access key, and anyone with the file could use it.")
                    Text("Left out, episodes from podcast feeds in your history, likes and playlists are left out of the file as well.")
                }
            },
            confirmButton = { SheetButton("Include podcasts", onClick = { export(withPodcasts = true) }) },
            dismissButton = { SheetButton("Leave them out", onClick = { export(withPodcasts = false) }) },
        )
    }
    message?.let { m ->
        FloatingDialog(onDismissRequest = { message = null }, confirmButton = { SheetButton("OK", onClick = { message = null }, closes = true) }, text = { Text(m) })
    }

    return listOf(
        Section(
            "Account",
            listOfNotNull(
                Entry("YouTube Music account", "sign in login google profile switch add youtube") {
                    val active = accounts.firstOrNull { it.active }
                    if (signedIn && active != null) YouTubeMusicHero(active.name, active.email, active.thumbnailUrl, onSignIn)
                    else YouTubeMusicHero(null, null, null, onSignIn)
                },
                if (signedIn) {
                    Entry("Listen as", "listen as brand channel profile personal switch identity library") {
                        val listeningAs by AccountStore.listeningAs.collectAsState()
                        val own = accounts.firstOrNull { it.active }?.name.orEmpty()
                        val who = listeningAs ?: own.ifBlank { com.opentune.i18n.Tr.t("Your own profile") }
                        // The accounts signed in here live in this page now, with their profiles.
                        val summary = if (accounts.size > 1) com.opentune.i18n.Tr.f("{0} · {1} accounts", who, accounts.size) else who
                        NavRow("Listen as", { listenAsOpen = true }, summary = summary, icon = ImageVector.vectorResource(AppIcons.AccountCircle))
                    }
                } else null,
                if (signedIn) {
                    Entry("Add another account", "add switch google account multiple") {
                        NavRow("Add another account", onSignIn, summary = "Switch between YouTube Music accounts", icon = ImageVector.vectorResource(AppIcons.PersonAdd))
                    }
                } else null,
                Entry("Spotify account", "spotify connect sign in login account playlists library sync disconnect canvas video loop likes mixes") {
                    ServiceRow(
                        ServiceKind.Spotify, "Spotify",
                        connectedAs = if (spotifyConnected) "Connected" else null,
                        detail = when {
                            !spotifyConnected -> spotifyProblem?.let { com.opentune.i18n.Tr.f("{0}. Sign in again", it) } ?: com.opentune.i18n.Tr.t("Your playlists in Library, each song's Canvas, and mixes made for you")
                            spotifySync.running && spotifySync.error != null -> "Connection interrupted. Retrying…"
                            spotifySync.running && spotifySync.current != null -> com.opentune.i18n.Tr.f("Bringing over {0} ({1} of {2})", spotifySync.current, spotifySync.index, spotifySync.count)
                            spotifySync.running -> "Reading your Spotify library…"
                            spotifySync.error != null -> com.opentune.i18n.Tr.f("{0}. Tap Sync now to try again", spotifySync.error)
                            else -> "Playlists in Library. Playback uses YouTube Music"
                        },
                        onClick = {
                            if (spotifyConnected) { if (!spotifySync.running) com.opentune.ui.spotify.SpotifyConnection.syncNow(withMixes = true) }
                            else context.startActivity(android.content.Intent(context, com.opentune.ui.spotify.SpotifyConnectActivity::class.java))
                        },
                        actions = listOf(
                            ServiceAction(if (spotifySync.running) "Syncing…" else "Sync now") { if (!spotifySync.running) com.opentune.ui.spotify.SpotifyConnection.syncNow(withMixes = true) },
                            ServiceAction("Disconnect", danger = true) { com.opentune.ui.spotify.SpotifyConnection.disconnect() },
                        ),
                        chevron = false,
                    )
                },
                Entry("Link a device", "tv television web browser computer cast speaker chromecast watch wear together qr pairing sign in with your phone platforms") {
                    NavRow("Link a device", onOpenDevices, summary = "Sign in your TV, the web player, speakers and more", leading = { ServiceMark(ServiceKind.Devices) })
                },
                Entry("Your devices", "connect devices watch wear computer web player remote control move music pair") {
                    NavRow("Your devices", onOpenConnect, summary = "See and control what plays on your computer and watch", leading = { ServiceMark(ServiceKind.Devices) })
                },
                Entry("Open YouTube Music links", "open links shared share music.youtube.com youtube music default app supported links verified browser handle") {
                    // Only the listener can turn this on, in Android's own page; the row says where it stands
                    // and reads it again on the way back from that page.
                    var linksOn by remember { mutableStateOf(com.opentune.ui.LinkHandling.enabled(context)) }
                    LifecycleResumeEffect(Unit) {
                        linksOn = com.opentune.ui.LinkHandling.enabled(context)
                        onPauseOrDispose { }
                    }
                    val open = { com.opentune.ui.LinkHandling.openSettings(context) }
                    val icon = ImageVector.vectorResource(AppIcons.Link)
                    when (val on = linksOn) {
                        null -> NavRow("Open YouTube Music links", open, summary = "Android asks which app opens a link. Choose NepTune, then Always", icon = icon)
                        else -> ToggleRow(
                            "Open YouTube Music links", on, { _ -> open() },
                            summary = if (on) "YouTube Music links open in NepTune" else "Turn on Open supported links, then add music.youtube.com",
                            icon = icon,
                        )
                    }
                },
                if (signedIn) {
                    Entry("Sign out", "logout account") {
                        CentredAction(if (accounts.size > 1) "Sign out of this account" else "Sign out", danger = true) { confirmSignOut = true }
                    }
                } else null,
            ),
        ),
        Section(
            "Import data",
            listOf(
                Entry("Amazon Music", "amazon music import history saved songs followed artists playlists metadata personal data backup zip") {
                    ServiceRow(
                        ServiceKind.AmazonMusic, "Amazon Music",
                        connectedAs = null,
                        detail = "Import Amazon Music metadata from Personal Data backup",
                        onClick = onOpenAmazonImport,
                        trailing = { ServicePill("Instructions", onOpenAmazonImport) },
                        chevron = false,
                    )
                },
            ),
        ),
        Section(
            "Audio quality",
            listOfNotNull(
                // The two look alike; the one for the network in use now says so.
                Entry("On Wi-Fi", "stream quality bitrate") {
                    NavRow("On Wi-Fi", { qualityDialog = true }, summary = if (!metered) "In use now" else null, icon = ImageVector.vectorResource(AppIcons.Wifi), value = pb.wifiQuality.label)
                },
                Entry("On mobile data", "stream quality bitrate cellular") {
                    NavRow("On mobile data", { qualityDialog = false }, summary = if (metered) "In use now" else null, icon = ImageVector.vectorResource(AppIcons.NetworkCell), value = pb.mobileQuality.label)
                },
                Entry("Output precision", "16-bit 32-bit float sample rate") {
                    SettingRow("Output precision", summary = outputSummary(context, pb.floatOutput), icon = ImageVector.vectorResource(AppIcons.GraphicEq), beta = true, below = {
                        PillSegmented(listOf(false, true), pb.floatOutput, { if (it) "32-bit float" else "16-bit PCM" }, { v -> AppSettings.updatePlayback { it.copy(floatOutput = v) } })
                        Text(
                            "Float keeps hi-res files in 32-bit all the way to the output, effects included. 16-bit is dithered once, after the effects. Takes effect after a restart.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    })
                },
                Entry("Lossless streaming", "flac lossless addons") {
                    ToggleRow("Lossless at other quality levels", pb.losslessStreaming, { v -> AppSettings.updatePlayback { it.copy(losslessStreaming = v) } }, summary = "Checks your add-ons at other quality levels too", icon = ImageVector.vectorResource(AppIcons.HighQuality))
                },
                Entry("Add-on quality", "quality auto hi-res lossless high aertune addons") {
                    SettingRow("Add-on quality", beta = true, summary = "Auto takes the best each source has and steps down on metered connections. A fixed quality is respected exactly", icon = ImageVector.vectorResource(AppIcons.HighQuality), below = {
                        PillSegmented(listOf("AUTO", "HI_RES", "LOSSLESS", "HIGH"), pb.addonQuality, { when (it) { "AUTO" -> "Auto"; "HI_RES" -> "Hi-Res"; "LOSSLESS" -> "FLAC"; else -> "High" } }, { v -> AppSettings.updatePlayback { it.copy(addonQuality = v) } })
                    })
                },
                Entry("Unmetered networks only", "flac saavn mobile wifi data") {
                    ToggleRow("Unmetered networks only", pb.losslessWifiOnly, { v -> AppSettings.updatePlayback { it.copy(losslessWifiOnly = v) } }, summary = "Uses YouTube on mobile data, even with Lossless on", icon = ImageVector.vectorResource(AppIcons.Wifi))
                },
                Entry("Not on the phone's speaker", "flac lossless speaker headphones bluetooth output") {
                    ToggleRow("Not on the phone's speaker", pb.losslessOffSpeaker, { v -> AppSettings.updatePlayback { it.copy(losslessOffSpeaker = v) } }, summary = "When on, the phone's own speaker plays YouTube even with Lossless selected. Headphones, Bluetooth, USB and other outputs still get FLAC", icon = ImageVector.vectorResource(AppIcons.HighQuality))
                },
                Entry("Dolby Atmos", "dolby atmos surround spatial e-ac-3 eac3 ac-4 ac4 ddp digital plus 5.1 7.1 add-ons addons") {
                    // What this phone (and the output it's on) can do with Dolby, looked at afresh here.
                    val dolbySupport = remember { com.opentune.playback.DolbyOutput.refresh(context); com.opentune.playback.DolbyOutput.describe() }
                    val hiFi = pb.bitPerfectMode != com.opentune.data.settings.BitPerfectOutput.OFF
                    ToggleRow("Dolby Atmos", pb.dolbyAtmos, { v -> AppSettings.updatePlayback { it.copy(dolbyAtmos = v) } },
                        summary = if (hiFi) "Paused while Hi-Fi (bit-perfect) output is on" else "Plays Dolby from add-ons that offer it, ahead of their lossless files. $dolbySupport",
                        icon = ImageVector.vectorResource(AppIcons.SurroundSound))
                },
                Entry("Audio sources", "audio add-ons addons source URL manifest order priority lossless flac high res") {
                    NavRow("Audio sources", onOpenAudioSources, summary = audioSourcesSummary(), icon = ImageVector.vectorResource(AppIcons.Extension))
                },
                Entry("Bit-perfect output", "dac exclusive mode usb audio player pro hiby passthrough hi-fi audiophile mixer bypass sample rate switching direct driver aaudio built-in") {
                    val usb by BitPerfectUsb.status.collectAsState()
                    val direct by com.opentune.playback.nativeout.UsbDirect.status.collectAsState()
                    val mode = pb.bitPerfectMode
                    NavRow(
                        "Bit-perfect output",
                        { bitPerfectSheet = true },
                        summary = when (val s = usb) {
                            is BitPerfectUsb.Status.Active -> com.opentune.i18n.Tr.f("{0}: {1} at {2} kHz, bit for bit", s.device, s.format.ifEmpty { "${s.bits}-bit" }, s.sampleRate / 1000.0)
                            is BitPerfectUsb.Status.NoMatch -> com.opentune.i18n.Tr.f("The DAC has no bit-perfect mode for {0} kHz, so this song goes through Android's mixer", s.sampleRate / 1000.0)
                            else -> when (val d = direct) {
                                is com.opentune.playback.nativeout.UsbDirect.Status.NeedsPermission -> com.opentune.i18n.Tr.f("Tap to allow {0}", d.device)
                                is com.opentune.playback.nativeout.UsbDirect.Status.Failed -> "${d.device}: ${d.why}"
                                com.opentune.playback.nativeout.UsbDirect.Status.NoDac -> "Plug in a USB DAC and the music moves to it"
                                else -> mode.summary
                            }
                        },
                        icon = ImageVector.vectorResource(AppIcons.Usb),
                        value = mode.label,
                    )
                    if (bitPerfectSheet) BitPerfectSheet(mode, onDismiss = { bitPerfectSheet = false })
                },
                Entry("System audio effects", "dolby atmos soundalive equalizer device effects") {
                    ToggleRow("System audio effects", pb.systemEffects, { v -> AppSettings.updatePlayback { it.copy(systemEffects = v) } }, summary = "Lets your phone's sound effects process playback", icon = ImageVector.vectorResource(AppIcons.SurroundSound))
                },
                Entry("Background playback", "battery optimization doze killed stops samsung") {
                    val ignoring = remember { context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true }
                    NavRow(
                        "Background playback",
                        { runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } },
                        summary = if (ignoring) "Unrestricted: music keeps playing with the screen off" else "Restricted: if playback stops in the background, set NepTune to Unrestricted",
                        icon = ImageVector.vectorResource(AppIcons.BatteryChargingFull),
                    )
                },
                Entry("Prefer USB DAC", "external dac usb audio") {
                    ToggleRow("Prefer USB DAC", pb.preferUsbDac, { v -> AppSettings.updatePlayback { it.copy(preferUsbDac = v) } }, summary = "Send audio to a USB DAC whenever one is plugged in", icon = ImageVector.vectorResource(AppIcons.Usb), beta = true)
                },
            ),
        ),
        Section(
            "Playback",
            listOfNotNull(
                Entry("Data saver", "data saver usage mobile data cellular metered hotspot megabytes buffer pause preload save internet") {
                    SettingRow(
                        "Data saver",
                        summary = pb.dataSaver.summary,
                        icon = ImageVector.vectorResource(AppIcons.NetworkCell),
                        trailing = if (savingData) {
                            { Text(com.opentune.ui.theme.tr("In use now"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) }
                        } else null,
                        below = {
                            PillSegmented(com.opentune.data.settings.DataSaver.entries, pb.dataSaver, { it.label }, { v -> AppSettings.updatePlayback { it.copy(dataSaver = v) } })
                        },
                    )
                },
                Entry("Preload upcoming songs", "latency fast skip instant buffer lossless flac data") {
                    ToggleRow("Preload upcoming songs", pb.preloadUpcoming, { v -> AppSettings.updatePlayback { it.copy(preloadUpcoming = v) } }, summary = "Readies the next three songs so they start instantly", icon = ImageVector.vectorResource(AppIcons.Speed))
                },
                if (pb.preloadUpcoming) Entry("Preload more songs", "preload more songs ahead queue data usage buffer skip") {
                    ToggleRow(
                        "Preload more songs",
                        pb.preloadMore,
                        { v -> AppSettings.updatePlayback { it.copy(preloadMore = v) } },
                        summary = "Readies more songs ahead and fetches the first 20 seconds of each. High data usage: about 0.5 to 1 MB a song",
                        icon = ImageVector.vectorResource(AppIcons.Speed),
                        enabled = pb.dataSaver != com.opentune.data.settings.DataSaver.ALWAYS,
                        disabledReason = "Off while Data saver is set to Always",
                    )
                } else null,
                if (pb.preloadUpcoming && pb.preloadMore) Entry("Songs to preload", "preload more songs count how many ahead data") {
                    SettingRow(
                        "Songs to preload",
                        summary = com.opentune.i18n.Tr.f("The next {0} songs, up to about {1} MB of data as the queue fills. With Data saver on mobile data, the audio is only fetched on Wi-Fi", pb.preloadMoreCount, pb.preloadMoreCount),
                        icon = ImageVector.vectorResource(AppIcons.NetworkCell),
                        below = {
                            PillSegmented(
                                com.opentune.data.settings.PRELOAD_MORE_COUNTS, pb.preloadMoreCount,
                                { it.toString() },
                                { v -> AppSettings.updatePlayback { it.copy(preloadMoreCount = v) } },
                            )
                        },
                    )
                } else null,
                if (pb.preloadUpcoming) Entry("Preload whole lossless songs", "preload lossless flac data wifi unmetered buffer") {
                    SettingRow("Preload whole lossless songs", summary = pb.losslessPreload.summary, icon = ImageVector.vectorResource(AppIcons.HighQuality), below = {
                        PillSegmented(com.opentune.data.settings.LosslessPreload.entries, pb.losslessPreload, { it.label }, { v -> AppSettings.updatePlayback { it.copy(losslessPreload = v) } })
                    })
                } else null,
                if (pb.preloadUpcoming) Entry("Boost preloading on Wi-Fi", "preload wifi unmetered buffer performance speed") {
                    ToggleRow(
                        "Boost preloading on Wi-Fi",
                        pb.preloadBoostOnWifi,
                        { v -> AppSettings.updatePlayback { it.copy(preloadBoostOnWifi = v) } },
                        summary = "Buffers ahead and readies 3 songs early on Wi-Fi",
                        icon = ImageVector.vectorResource(AppIcons.Wifi),
                        enabled = pb.dataSaver != com.opentune.data.settings.DataSaver.ALWAYS,
                        disabledReason = "Off while Data saver is set to Always",
                    )
                } else null,
                Entry("Upgrade quality while playing", "better stream premium 256 opus swap") {
                    ToggleRow("Upgrade quality while playing", pb.qualityUpgrade, { v -> AppSettings.updatePlayback { it.copy(qualityUpgrade = v) } }, summary = "Switches to a better stream mid-song when one appears", icon = ImageVector.vectorResource(AppIcons.HighQuality), beta = true)
                },
                Entry("Video mode", "video music video watch song video switch player") {
                    ToggleRow("Video mode", pb.videoModeEnabled, { v -> AppSettings.updatePlayback { it.copy(videoModeEnabled = v) } }, summary = "Adds a Song / Video switch to the player", icon = ImageVector.vectorResource(AppIcons.PlayCircle), beta = true)
                },
                if (pb.videoModeEnabled) Entry("Grow video while playing", "video grow fill cover expand playing full") {
                    ToggleRow("Grow video while playing", ui.videoGrow, { v -> AppSettings.updateUi { it.copy(videoGrow = v) } }, summary = "While a video plays, it expands to the edges of the screen after 3 seconds, and shrinks back when paused", icon = ImageVector.vectorResource(AppIcons.Fullscreen), beta = true)
                } else null,
                if (pb.videoModeEnabled) Entry("Video takes the screen", "video takes screen controls hide focus playing title") {
                    ToggleRow("Video takes the screen", ui.videoFocus, { v -> AppSettings.updateUi { it.copy(videoFocus = v) } }, summary = "While a video plays, the controls slide down after a few seconds, leaving the title. Swipe up or tap to bring them back.", icon = ImageVector.vectorResource(AppIcons.Animation), beta = true)
                } else null,
                if (pb.videoModeEnabled) Entry("Lyrics line stays", "video lyrics line stays title controls screen") {
                    ToggleRow("Lyrics line stays", ui.videoLyricsLine, { v -> AppSettings.updateUi { it.copy(videoLyricsLine = v) } }, summary = "While a video takes the screen, the current lyrics line stays under the title instead of sliding away with the controls.", icon = ImageVector.vectorResource(AppIcons.Lyrics),
                        enabled = ui.videoFocus && !reduced, disabledReason = if (reduced) "Off while Reduce animation is on" else "Only with Video takes the screen on")
                } else null,
                if (pb.videoModeEnabled) Entry("Video quality on Wi-Fi", "music video resolution 1080p 720p hd size") {
                    NavRow("Video quality on Wi-Fi", { videoQualityDialog = true }, summary = if (!metered) "In use now" else null, icon = ImageVector.vectorResource(AppIcons.Wifi), value = com.opentune.data.innertube.VideoQuality.label(pb.wifiVideoQuality))
                } else null,
                if (pb.videoModeEnabled) Entry("Video quality on mobile data", "music video resolution 480p 360p size cellular") {
                    NavRow("Video quality on mobile data", { videoQualityDialog = false }, summary = if (metered) "In use now" else null, icon = ImageVector.vectorResource(AppIcons.NetworkCell), value = com.opentune.data.innertube.VideoQuality.label(pb.mobileVideoQuality))
                } else null,
                Entry("Automix", "auto mix dj blend beat transition seamless") {
                    ToggleRow(
                        "Automix",
                        pb.automix,
                        { v -> AppSettings.updatePlayback { it.copy(automix = v) } },
                        summary = if (pb.automix) "Each song blends into the next where it suits them: across a fade-out, on the beat, trading the bass over"
                        else "Off: songs end and start as set below",
                        icon = ImageVector.vectorResource(AppIcons.AutoAwesome),
                        beta = true,
                    )
                },
                if (pb.automix) Entry("Automix performance", "automix threads analysis speed battery heat efficient balanced performance") {
                    NavRow("Automix performance", { automixPerformanceDialog = true }, summary = pb.automixPerformance.summary, icon = ImageVector.vectorResource(AppIcons.Speed), value = pb.automixPerformance.label)
                } else null,
                if (pb.automix) Entry("Automix length", "automix blend length seconds long short auto duration") {
                    SettingRow(
                        "Automix length",
                        summary = if (pb.automixSeconds == 0) "Auto: each blend lasts as long as suits the two songs"
                        else com.opentune.i18n.Tr.f("Each blend lasts about {0} s, kept to whole bars", pb.automixSeconds),
                        icon = ImageVector.vectorResource(AppIcons.Timer),
                        below = {
                            PillSegmented(
                                com.opentune.data.settings.AUTOMIX_LENGTHS, pb.automixSeconds,
                                { if (it == 0) "Auto" else com.opentune.i18n.Tr.f("{0} s", it) },
                                { v -> AppSettings.updatePlayback { it.copy(automixSeconds = v) } },
                            )
                        },
                    )
                } else null,
                if (pb.automix) Entry("Tempo match", "automix tempo bpm speed stretch beat match sync gentle full") {
                    SettingRow("Tempo match", summary = pb.tempoMatch.summary, icon = ImageVector.vectorResource(AppIcons.Speed), below = {
                        PillSegmented(com.opentune.data.settings.TempoMatch.entries, pb.tempoMatch, { it.label }, { v -> AppSettings.updatePlayback { it.copy(tempoMatch = v) } })
                    })
                } else null,
                if (pb.automix) Entry("Always mix", "automix unsure analysis clash key beat force blend") {
                    ToggleRow(
                        "Always mix",
                        pb.automixAlwaysMix,
                        { v -> AppSettings.updatePlayback { it.copy(automixAlwaysMix = v) } },
                        summary = if (pb.automixAlwaysMix) "Blends in full even when the keys clash or the beat isn't clear"
                        else "Off: where Automix is unsure of the songs, it keeps the blend short",
                        icon = ImageVector.vectorResource(AppIcons.AutoAwesome),
                    )
                } else null,
                Entry("Crossfade", "fade blend transition overlap") {
                    SettingRow(
                        "Crossfade",
                        summary = when {
                            pb.crossfadeSeconds == 0 -> "Off: songs play back to back"
                            else -> com.opentune.i18n.Tr.f("Blend each song into the next over {0} s", pb.crossfadeSeconds)
                        },
                        icon = ImageVector.vectorResource(AppIcons.Animation),
                        enabled = !pb.automix,
                        disabledReason = "Automix is choosing how long each blend lasts",
                        below = {
                            Slider(
                                value = pb.crossfadeSeconds.toFloat(),
                                onValueChange = { v -> AppSettings.updatePlayback { it.copy(crossfadeSeconds = v.toInt()) } },
                                valueRange = 0f..12f,
                                steps = 11,
                            )
                        },
                    )
                },
                if (pb.automix || pb.crossfadeSeconds > 0) Entry("Keep albums gapless", "gapless album live continuous mix crossfade automix order") {
                    ToggleRow(
                        "Keep albums gapless",
                        pb.gaplessAlbums,
                        { v -> AppSettings.updatePlayback { it.copy(gaplessAlbums = v) } },
                        summary = if (pb.gaplessAlbums) "An album played in its order runs on as recorded, never blended"
                        else "Off: songs from one album blend like any others",
                        icon = ImageVector.vectorResource(AppIcons.Album),
                    )
                } else null,
                Entry("Fade on pause and skip", "fade pause play skip resume smooth volume ease") {
                    ToggleRow(
                        "Fade on pause and skip",
                        pb.transportFade,
                        { v -> AppSettings.updatePlayback { it.copy(transportFade = v) } },
                        summary = when {
                            !pb.transportFade -> "Off: pause, play and skips act at once"
                            pb.automix || pb.crossfadeSeconds > 0 -> "Pause and play ease out and in; a skip blends into the next song"
                            else -> "Pause, play and skips ease the sound out and in"
                        },
                        icon = ImageVector.vectorResource(AppIcons.VolumeUp),
                    )
                },
                if (pb.transportFade) Entry("Fade length", "fade pause skip length seconds") {
                    val ms = pb.transportFadeMs.coerceIn(com.opentune.data.settings.TRANSPORT_FADE_MIN_MS, com.opentune.data.settings.TRANSPORT_FADE_MAX_MS)
                    SettingRow(
                        "Fade length",
                        summary = com.opentune.i18n.Tr.f("Each fade lasts {0} s", fadeSeconds(ms)),
                        icon = ImageVector.vectorResource(AppIcons.Timer),
                        below = {
                            Slider(
                                value = ms.toFloat(),
                                onValueChange = { v -> AppSettings.updatePlayback { it.copy(transportFadeMs = (v / 100f).roundToInt() * 100) } },
                                valueRange = com.opentune.data.settings.TRANSPORT_FADE_MIN_MS.toFloat()..com.opentune.data.settings.TRANSPORT_FADE_MAX_MS.toFloat(),
                                // 0.1 s steps.
                                steps = (com.opentune.data.settings.TRANSPORT_FADE_MAX_MS - com.opentune.data.settings.TRANSPORT_FADE_MIN_MS) / 100 - 1,
                            )
                        },
                    )
                } else null,
                Entry("Skip silence", "gaps") {
                    ToggleRow("Skip silence", pb.skipSilence, { v -> AppSettings.updatePlayback { it.copy(skipSilence = v) } }, summary = "Trims silent gaps of a second or more", icon = ImageVector.vectorResource(AppIcons.SpaceBar))
                },
                Entry("3D room", "3d room sims binaural place source listener drag headphones space") {
                    ToggleRow("3D room", pb.room.enabled, { v -> AppSettings.updatePlayback { it.copy(room = it.room.copy(enabled = v)) } }, summary = "The music stands in a room, heard from where you sit; drag either point in Audio Lab", icon = ImageVector.vectorResource(AppIcons.SurroundSound), beta = true)
                },
                Entry("Remix", "remix slowed reverb nightcore 8d 3d speed pitch vaporwave bass") {
                    NavRow(
                        "Remix",
                        { remixOpen = true },
                        summary = "Slowed + reverb, 8D, 3D, speed and pitch",
                        icon = ImageVector.vectorResource(AppIcons.AutoAwesome),
                        value = RemixPreset.matching(sound)?.label ?: "Custom",
                    )
                },
                Entry("Clarity", "studio master clarity presence air bass clear enhance") {
                    ToggleRow("Clarity", pb.clarity, { v -> AppSettings.updatePlayback { it.copy(clarity = v) } }, summary = "Firmer bass and clearer sound at the same loudness", icon = ImageVector.vectorResource(AppIcons.AutoAwesome), beta = true)
                },
                Entry("Spatial audio", "stereo widen immersive") {
                    ToggleRow("Spatial audio", pb.spatialAudio, { v -> AppSettings.updatePlayback { it.copy(spatialAudio = v) } }, summary = "Widens stereo tracks for a more open sound", icon = ImageVector.vectorResource(AppIcons.SurroundSound), beta = true)
                },
                Entry("System spatial audio", "spatial phone output surround") {
                    ToggleRow("System spatial audio", pb.systemSpatialAudio, { v -> AppSettings.updatePlayback { it.copy(systemSpatialAudio = v) } }, summary = "Lets the phone spatialize songs on outputs that support it; applies from the next song", icon = ImageVector.vectorResource(AppIcons.SurroundSound))
                },
                Entry("Loudness normalization", "loudness normalization volume steady level even songs") {
                    ToggleRow("Loudness normalization", pb.loudnessNormalization, { v -> AppSettings.updatePlayback { it.copy(loudnessNormalization = v) } }, summary = "Keeps every song at one steady volume", icon = ImageVector.vectorResource(AppIcons.VolumeUp))
                },
                Entry("Volume level", "volume level loudness quiet normal loud reference") {
                    SettingRow(
                        "Volume level",
                        summary = pb.volumeLevel.summary,
                        icon = ImageVector.vectorResource(AppIcons.VolumeUp),
                        below = {
                            PillSegmented(VolumeLevel.entries, pb.volumeLevel, { it.label }, { v -> AppSettings.updatePlayback { it.copy(volumeLevel = v) } })
                        },
                    )
                },
                Entry("Normalize on the phone speaker", "normalize loudness phone speaker level") {
                    ToggleRow(
                        "Normalize on the phone speaker",
                        pb.normalizeOnSpeaker,
                        { v -> AppSettings.updatePlayback { it.copy(normalizeOnSpeaker = v) } },
                        summary = if (pb.normalizeOnSpeaker) "Songs are levelled on the speaker too, which turns loud ones down"
                        else "Off: the speaker never turns a song down, only lifts quiet ones; headphones and Bluetooth are fully levelled",
                        icon = ImageVector.vectorResource(AppIcons.Speaker),
                        enabled = pb.loudnessNormalization,
                        disabledReason = "Only while Loudness normalization is on",
                    )
                },
                Entry("Crossfeed", "crossfeed virtual speakers headphones ears stereo feed") {
                    SettingRow(
                        "Crossfeed",
                        summary = "Each ear hears a little of the other side, like speakers in a room — made for headphones",
                        icon = ImageVector.vectorResource(AppIcons.Headphones),
                        beta = true,
                        below = {
                            PillSegmented(CrossfeedChoice.entries, eng.crossfeed, { it.label }, { v -> updateEngines { it.copy(crossfeed = v) } })
                        },
                    )
                },
                Entry("Stem room", "stem room voice sides bass place headphones") {
                    ToggleRow("Stem room", eng.stemRoom, { v -> updateEngines { it.copy(stemRoom = v) } }, summary = "The song's parts stand in a room: voice, sides and bass each in their place — made for headphones", icon = ImageVector.vectorResource(AppIcons.SpeakerGroup), beta = true)
                },
                Entry("Studio rack", "studio rack chain units gate compressor saturation filter chorus delay") {
                    ToggleRow("Studio rack", eng.studioRack, { v -> updateEngines { it.copy(studioRack = v) } }, summary = "Studio units in one chain: gate, compressor, saturation, filter, chorus, delay and more", icon = ImageVector.vectorResource(AppIcons.Tune), beta = true)
                },
                Entry("Gate", "gate threshold silence noise studio rack") {
                    ToggleRow("Gate", eng.gate, { v -> updateEngines { it.copy(gate = v) } }, summary = "Silence under the threshold stays silent", icon = ImageVector.vectorResource(AppIcons.BlurOff))
                },
                Entry("Compressor", "compressor dynamics loud quiet studio rack") {
                    ToggleRow("Compressor", eng.compressor, { v -> updateEngines { it.copy(compressor = v) } }, summary = "Loud parts held, quiet parts lifted", icon = ImageVector.vectorResource(AppIcons.GraphicEq))
                },
                Entry("Transient", "transient attack note sharpen soften studio rack") {
                    ToggleRow("Transient", eng.transient, { v -> updateEngines { it.copy(transient = v) } }, summary = "The attack of each note, sharpened or softened", icon = ImageVector.vectorResource(AppIcons.Flare))
                },
                Entry("Saturation", "saturation drive warm thicken studio rack") {
                    ToggleRow("Saturation", eng.saturation, { v -> updateEngines { it.copy(saturation = v) } }, summary = "Warm drive that thickens as it rises", icon = ImageVector.vectorResource(AppIcons.Gradient))
                },
                Entry("Filter", "filter cutoff roll off studio rack") {
                    ToggleRow("Filter", eng.filter, { v -> updateEngines { it.copy(filter = v) } }, summary = "Everything above the cutoff rolls away", icon = ImageVector.vectorResource(AppIcons.FilterAlt))
                },
                Entry("Chorus", "chorus thicken copy studio rack") {
                    ToggleRow("Chorus", eng.chorus, { v -> updateEngines { it.copy(chorus = v) } }, summary = "A slow-moving copy thickens the sound", icon = ImageVector.vectorResource(AppIcons.Waves))
                },
                Entry("Delay", "delay echo repeats studio rack") {
                    ToggleRow("Delay", eng.delay, { v -> updateEngines { it.copy(delay = v) } }, summary = "Echoes that answer each note", icon = ImageVector.vectorResource(AppIcons.Timer))
                },
                Entry("Stereo", "stereo width sides apart studio rack") {
                    ToggleRow("Stereo", eng.stereo, { v -> updateEngines { it.copy(stereo = v) } }, summary = "How wide the two sides stand apart", icon = ImageVector.vectorResource(AppIcons.SwapHoriz))
                },
                Entry("Mono", "mono fold both sides one studio rack") {
                    ToggleRow("Mono", eng.mono, { v -> updateEngines { it.copy(mono = v) } }, summary = "Both sides folded into one", icon = ImageVector.vectorResource(AppIcons.Lens))
                },
                Entry("Mixer", "mixer dry rack room sends parallel lanes blend") {
                    ToggleRow("Mixer", eng.mixer, { v -> updateEngines { it.copy(mixer = v) } }, summary = "Dry sound, studio rack and room as parallel lanes you blend", icon = ImageVector.vectorResource(AppIcons.Equalizer), beta = true)
                },
                Entry("Mid/side lanes", "mid side lanes centre sides mixer") {
                    ToggleRow("Mid/side lanes", eng.mixerMidSide, { v -> updateEngines { it.copy(mixerMidSide = v) } }, summary = "Lanes carry the centre and the sides apart", icon = ImageVector.vectorResource(AppIcons.VerticalSplit))
                },
                Entry("ReplayGain & preamp", "replaygain preamp loudness tag track album gain level") {
                    SettingRow(
                        "ReplayGain & preamp",
                        summary = "Songs carry their own loudness tag; playback evens them by it",
                        icon = ImageVector.vectorResource(AppIcons.BarChart),
                        beta = true,
                        below = {
                            PillSegmented(ReplayGainChoice.entries, eng.replayGain, { it.label }, { v -> updateEngines { it.copy(replayGain = v) } })
                        },
                    )
                },
                Entry("Prevent clipping", "prevent clipping peak gain replaygain") {
                    ToggleRow("Prevent clipping", eng.preventClipping, { v -> updateEngines { it.copy(preventClipping = v) } }, summary = "Positive gain stops at the song's tagged peak", icon = ImageVector.vectorResource(AppIcons.VolumeUp))
                },
                Entry("Effects performance", "effects performance quality auto low medium high phone cpu") {
                    SettingRow(
                        "Effects performance",
                        summary = "How much of the phone the effects may spend",
                        icon = ImageVector.vectorResource(AppIcons.Memory),
                        beta = true,
                        below = {
                            PillSegmented(EffectsQuality.entries, eng.quality, { it.label }, { v -> updateEngines { it.copy(quality = v) } })
                        },
                    )
                },
                Entry("CPU watchdog", "cpu watchdog overrun stutter dry effects performance") {
                    ToggleRow("CPU watchdog", eng.watchdog, { v -> updateEngines { it.copy(watchdog = v) } }, summary = "If effects overrun the phone, sound goes dry for a moment instead of stuttering", icon = ImageVector.vectorResource(AppIcons.Watch))
                },
                Entry("DSD over PCM (DoP)", "dsd dop dac usb hi-res") {
                    ToggleRow("DSD over PCM (DoP)", pb.dsdOverPcm, { v -> AppSettings.updatePlayback { it.copy(dsdOverPcm = v) } }, summary = "Only if your DAC explicitly supports DoP. An incompatible device may play noise; leave off for ordinary USB headsets", icon = ImageVector.vectorResource(AppIcons.Usb))
                },
                Entry("Equalizer", "eq bands tone balance bass treble") {
                    NavRow(
                        "Equalizer",
                        onOpenEqualizer,
                        summary = when {
                            eq.enabled && eq.headphone != null -> "On, with headphone correction"
                            eq.enabled -> "On · fifteen bands, tone and balance"
                            eq.headphone != null -> "Off, headphone correction still runs"
                            else -> "Off · fifteen bands, tone and balance"
                        },
                        icon = ImageVector.vectorResource(AppIcons.Equalizer),
                        value = if (eq.enabled) "On" else "Off",
                    )
                },
                Entry("Autoplay", "radio continue") {
                    ToggleRow("Autoplay", pb.autoplay, AppSettings::setAutoplay, summary = "Keep playing similar songs when the queue ends", icon = ImageVector.vectorResource(AppIcons.PlaylistPlay))
                },
                Entry("Recommendations", "recommendation engine spotify jiosaavn saavn youtube music radio suggestions similar songs") {
                    NavRow(
                        "Recommendations",
                        { recommenderDialog = true },
                        summary = "Whose picks autoplay and Home recommendations use",
                        icon = ImageVector.vectorResource(AppIcons.AutoAwesome),
                        value = pb.recommender.label,
                    )
                },
                Entry("Sync listening history", "youtube account privacy sync spotify history") {
                    NavRow("Sync listening history", { historyTargetDialog = true },
                        summary = "YouTube Music needs sign-in. Spotify doesn't accept outside plays",
                        icon = ImageVector.vectorResource(AppIcons.History), value = pb.listeningHistoryTarget.label)
                },
                Entry("Pause account sync", "private pause youtube spotify history recommendations") {
                    ToggleRow("Pause account sync", pb.pauseListeningHistory,
                        { v -> AppSettings.updatePlayback { it.copy(pauseListeningHistory = v) } },
                        summary = "Pauses sharing your listens with YouTube Music",
                        icon = ImageVector.vectorResource(AppIcons.History))
                },
                Entry("Listens from YouTube Music", "import sync history youtube music other apps outside recents") {
                    ToggleRow("Listens from YouTube Music", pb.importAccountHistory,
                        { v -> AppSettings.updatePlayback { it.copy(importAccountHistory = v) }; if (v) com.opentune.data.history.AccountHistory.syncSoon(force = true) },
                        summary = "Shows plays from your account's other apps in your history",
                        icon = ImageVector.vectorResource(AppIcons.History))
                },
                Entry("Don't repeat songs in current session", "autoplay duplicates") {
                    ToggleRow("Don't repeat songs in current session", pb.noRepeatInSession, { v -> AppSettings.updatePlayback { it.copy(noRepeatInSession = v) } }, summary = "Autoplay won't add a song already played or queued this session", icon = ImageVector.vectorResource(AppIcons.History))
                },
                Entry("Songs, not music videos", "audio only music video version omv atv song video switch") {
                    ToggleRow("Songs, not music videos", pb.songsOnly, { v -> AppSettings.updatePlayback { it.copy(songsOnly = v) } },
                        summary = "Plays one version of each song in radio and mixes",
                        icon = ImageVector.vectorResource(AppIcons.MusicNote))
                },
                Entry("Media notification buttons", "like shuffle repeat loop quick settings") {
                    NavRow("Media notification buttons", { notificationControlsDialog = true },
                        icon = ImageVector.vectorResource(AppIcons.Repeat), value = pb.notificationControls.label)
                },
                Entry("Smart shuffle", "shuffle similar songs mix recommendations playlist album sparkle") {
                    ToggleRow("Smart shuffle", pb.smartShuffle, { v -> AppSettings.updatePlayback { it.copy(smartShuffle = v) } }, summary = "Mixes in a similar song after every four", icon = ImageVector.vectorResource(AppIcons.AutoAwesome))
                },
                Entry("Hidden songs and artists", "not interested don't play hide block artist unhide suggestions") {
                    val count = hidden.songs.size + hidden.artists.size
                    NavRow(
                        "Hidden songs and artists",
                        { hiddenDialog = true },
                        summary = if (count == 0) "Kept out of autoplay, radio and Home. Nothing hidden yet"
                        else listOfNotNull(
                            hidden.songs.size.takeIf { it > 0 }?.let { if (it == 1) "1 song" else com.opentune.i18n.Tr.f("{0} songs", it) },
                            hidden.artists.size.takeIf { it > 0 }?.let { if (it == 1) "1 artist" else com.opentune.i18n.Tr.f("{0} artists", it) },
                        ).joinToString(" and ") + " kept out of suggestions",
                        icon = ImageVector.vectorResource(AppIcons.VisibilityOff),
                    )
                },
                Entry("Resume when headphones connect", "bluetooth headset wired auto play resume connect car") {
                    ToggleRow("Resume when headphones connect", pb.resumeOnConnect, { v -> AppSettings.updatePlayback { it.copy(resumeOnConnect = v) } }, summary = "Resumes playing when headphones or Bluetooth connect", icon = com.opentune.ui.player.PlayerIcons.Headphones)
                },
                Entry("Resume after other apps", "resume reels shorts instagram tiktok video interrupted focus auto play again") {
                    ToggleRow("Resume after other apps", pb.resumeAfterOtherApps, { v -> AppSettings.updatePlayback { it.copy(resumeAfterOtherApps = v) } }, summary = "Plays again when a video or another app stops using the sound", icon = ImageVector.vectorResource(AppIcons.PlayArrow))
                },
                Entry("Pause at zero volume", "mute volume down silent") {
                    ToggleRow("Pause at zero volume", pb.pauseAtZeroVolume, { v -> AppSettings.updatePlayback { it.copy(pauseAtZeroVolume = v) } }, summary = "Pauses at zero volume and resumes when it rises", icon = ImageVector.vectorResource(AppIcons.VolumeOff))
                },
                Entry("SponsorBlock", "sponsorblock skip sponsor intro outro non-music talking music video segments") {
                    ToggleRow("Skip non-music parts", pb.sponsorBlock, { v -> AppSettings.updatePlayback { it.copy(sponsorBlock = v) } }, summary = "Skips talking and sponsors in music videos", icon = ImageVector.vectorResource(AppIcons.FastForward))
                },
                if (pb.sponsorBlock) Entry("SponsorBlock categories", "sponsorblock skip categories") {
                    NavRow("What to skip", { sponsorBlockDialog = true }, summary = pb.sponsorBlockCategories.mapNotNull { SponsorBlock.CATEGORIES[it]?.label }.joinToString().ifEmpty { "Nothing" }, icon = ImageVector.vectorResource(AppIcons.FastForward))
                } else null,
                Entry("Stop music on close from recents", "swipe away") {
                    ToggleRow("Stop music on close from recents", pb.stopOnTaskRemoved, { v -> AppSettings.updatePlayback { it.copy(stopOnTaskRemoved = v) } }, summary = "Stops playback when swiped away from recent apps", icon = ImageVector.vectorResource(AppIcons.MusicOff))
                },
                Entry("Listen over other apps", "recognize recognise shazam what's this song name that song identify overlay display over other apps quick settings tile widget shortcut") {
                    // On only while NepTune may display over other apps; turning it on asks Android for that.
                    var allowed by remember { mutableStateOf(com.opentune.widget.RecognizeOverlay.allowed(context)) }
                    LifecycleResumeEffect(Unit) {
                        allowed = com.opentune.widget.RecognizeOverlay.allowed(context)
                        com.opentune.widget.RecognizeWidget.refresh(context)
                        onPauseOrDispose { }
                    }
                    ToggleRow("Listen over other apps", ui.recognizeOverApps && allowed, { v ->
                        AppSettings.updateUi { it.copy(recognizeOverApps = v) }
                        if (v && !com.opentune.widget.RecognizeOverlay.allowed(context)) {
                            runCatching { context.startActivity(com.opentune.lyrics.FloatingLyrics.permissionIntent(context).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        }
                        com.opentune.widget.RecognizeWidget.refresh(context)
                    }, summary = "\"What's this song?\" from Quick Settings, the widget or the icon listens in a small card, and the app on screen keeps playing", icon = ImageVector.vectorResource(AppIcons.Mic))
                },
            ),
        ),
        Section(
            "Appearance",
            listOfNotNull(
                Entry("Theme", "dark mode light mode night system") {
                    SettingRow("Theme", icon = ImageVector.vectorResource(AppIcons.Palette), below = {
                        PillSegmented(ThemeMode.entries, theme.mode, { it.label }, { m -> AppSettings.updateTheme { it.copy(mode = m) } })
                    })
                },
                Entry("Color from artwork", "tint album cover") {
                    ToggleRow("Color from artwork", theme.colorFromArtwork, { v -> AppSettings.updateTheme { it.copy(colorFromArtwork = v) } }, summary = "Tint the app with the playing song's cover", icon = ImageVector.vectorResource(AppIcons.AutoAwesome))
                },
                Entry("Mini player takes the cover's colour", "mini player pill tint colour artwork plain") {
                    ToggleRow("Mini player takes the cover's colour", ui.miniPlayerTint, { v -> AppSettings.updateUi { it.copy(miniPlayerTint = v) } }, summary = "Off keeps the small player's glass plain, whatever is playing", icon = ImageVector.vectorResource(AppIcons.AutoAwesome))
                },
                Entry("Artist pages take the photo's colour", "artist page tint colour photo background") {
                    ToggleRow("Artist pages take the photo's colour", ui.artistPageTint, { v -> AppSettings.updateUi { it.copy(artistPageTint = v) } }, summary = "Off keeps artist pages in the app's own colours", icon = ImageVector.vectorResource(AppIcons.AutoAwesome))
                },
                Entry("Artist page shade", "artist page tint light dark deep soft shade colour photo background") {
                    // The shade is of the photo's colour, so with that off there's nothing to shade.
                    NavRow("Artist page shade", { artistShadeDialog = true }, summary = ui.artistShade.summary,
                        icon = ImageVector.vectorResource(AppIcons.AutoAwesome), value = ui.artistShade.label,
                        enabled = ui.artistPageTint, disabledReason = "Only when Artist pages take the photo's colour is on")
                },
                Entry("Playlist page background", "playlist album liked spotify page background cover colour accent blur fade plain dark light") {
                    NavRow("Playlist page background", { listBackgroundDialog = true }, summary = ui.listBackground.summary, icon = ImageVector.vectorResource(AppIcons.AutoAwesome), value = ui.listBackground.label)
                },
                Entry("Material You", "wallpaper dynamic color") {
                    val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    ToggleRow(
                        "Material You",
                        theme.dynamicColor,
                        { v -> AppSettings.updateTheme { it.copy(dynamicColor = v) } },
                        summary = if (supported) "Use your wallpaper's colors when nothing is playing" else "Needs Android 12",
                        icon = ImageVector.vectorResource(AppIcons.Wallpaper),
                        enabled = supported,
                    )
                },
                Entry("Accent color", "color") {
                    SettingRow("Accent color", icon = ImageVector.vectorResource(AppIcons.Palette), below = {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SEED_COLORS.forEach { argb ->
                                val selected = theme.seedColor == argb
                                Box(
                                    Modifier.size(38.dp).clip(CircleShape).background(Color(argb))
                                        .border(if (selected) 3.dp else 0.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                        .clickable { AppSettings.updateTheme { it.copy(seedColor = argb) } },
                                    contentAlignment = Alignment.Center,
                                ) { if (selected) Icon(ImageVector.vectorResource(AppIcons.Check), null, tint = Color.White, modifier = Modifier.size(20.dp)) }
                            }
                        }
                    })
                },
                Entry("Palette style", "colour scheme tonal vibrant expressive fidelity fruit salad neutral monochrome grey") {
                    // The style shapes the scheme made from the accent or a song's cover (OpenTuneTheme);
                    // Material You's wallpaper scheme is the system's own, so with it on and the cover
                    // not followed, the style has nothing to shape.
                    val wallpaperOnly = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && theme.dynamicColor && !theme.colorFromArtwork
                    SettingRow(
                        "Palette style",
                        summary = theme.paletteStyle.summary,
                        icon = ImageVector.vectorResource(AppIcons.Palette),
                        enabled = !wallpaperOnly,
                        disabledReason = "Material You uses your wallpaper's own palette. Turn on Color from artwork to style a song's colours",
                        below = {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PaletteStyleOption.entries.forEach { s ->
                                    FilterChip(theme.paletteStyle == s, { AppSettings.updateTheme { it.copy(paletteStyle = s) } }, label = { Text(com.opentune.ui.theme.tr(s.label)) })
                                }
                            }
                        },
                    )
                },
                Entry("App language", "language locale hindi punjabi english भाषा ਭਾਸ਼ਾ") {
                    NavRow("App language", { languageDialog = true }, icon = ImageVector.vectorResource(AppIcons.Language),
                        value = com.opentune.ui.theme.AppLanguages.selected(context).label)
                },
                Entry("App icon", "launcher icon design glass pearl midnight rose sunset ocean aurora gold neon snow fire") {
                    NavRow("App icon", { appIconDialog = true }, summary = "Choose the NepTune icon on your home screen", icon = ImageVector.vectorResource(AppIcons.Palette))
                },
                Entry("Icon follows the season", "launcher icon season snow snowflakes winter fire flames summer automatic") {
                    val context = androidx.compose.ui.platform.LocalContext.current
                    // The launcher's own state, read again when the picker closes or the switch is used.
                    var changes by remember { androidx.compose.runtime.mutableIntStateOf(0) }
                    val follows = remember(ui.seasonalIcon, appIconDialog, changes) { SeasonalIcon.follows(ui.seasonalIcon, AppIcon.selected(context)) }
                    ToggleRow("Icon follows the season", follows, { v ->
                        runCatching {
                            selectAppIcon(context, if (v) com.opentune.ui.components.SeasonNow.today()?.let(SeasonalIcon::of) ?: AppIcon.Classic else AppIcon.Classic)
                            AppSettings.updateUi { it.copy(seasonalIcon = v) }
                        }
                        changes++
                    }, summary = "Snow in winter and fire the rest of the year. Some launchers take the app off the home screen when its icon changes.", icon = ImageVector.vectorResource(AppIcons.Palette))
                },
                Entry("Fonts & readability", "font typeface text weight bold thin ttf otf import custom") {
                    NavRow("Fonts & readability", { fontDialog = true }, summary = "Built-in fonts, text weight and your own font file", icon = ImageVector.vectorResource(AppIcons.TextFields), value = theme.font.label)
                },
                Entry("Material look", "material you material design expressive m3 flat google pixel android 16 rounded colourful colorful no glass no blur performance slow phone low end battery simple") {
                    ToggleRow(
                        "Material look",
                        ui.materialLook,
                        { v -> AppSettings.updateAll { com.opentune.data.settings.materialLookApplied(it, v) } },
                        summary = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            "Material 3 Expressive: rounder shapes, springy motion and solid surfaces in your wallpaper's colours, with no glass or blur. Turning it off brings back your look"
                        } else {
                            "Material 3 Expressive: rounder shapes, springy motion and solid, colourful surfaces, with no glass or blur. Turning it off brings back your look"
                        },
                        icon = ImageVector.vectorResource(AppIcons.Palette),
                    )
                },
                Entry("Pure black", "oled amoled") {
                    ToggleRow("Pure black", theme.pureBlack, { v -> AppSettings.updateTheme { it.copy(pureBlack = v) } }, summary = "Black backgrounds with neutral gray cards in dark theme", icon = ImageVector.vectorResource(AppIcons.Wallpaper))
                },
                Entry("Player layout", "player style layout vinyl record lyrics minimal classic screen") {
                    NavRow("Player layout", { playerStyleDialog = true }, summary = ui.playerStyle.summary, icon = ImageVector.vectorResource(AppIcons.Album), value = ui.playerStyle.label)
                },
                Entry("Player beside the page", "tablet foldable large screen side pane docked player split landscape") {
                    ToggleRow(
                        "Player beside the page",
                        ui.sidePlayer,
                        { v -> AppSettings.updateUi { it.copy(sidePlayer = v) } },
                        summary = "On large screens, the player stays open on the right while music plays",
                        icon = ImageVector.vectorResource(AppIcons.VerticalSplit),
                        enabled = ui.wideLayout,
                        disabledReason = "Only with Wide-screen layout on",
                    )
                },
                Entry("Player buttons", "play pause next previous skip controls buttons design morph disc squircle glass") {
                    // The Apple Music inspired player always draws its own buttons, so the design
                    // chosen here does nothing there: shown dimmed, and kept for the other layouts.
                    NavRow(
                        "Player buttons", { controlStyleDialog = true },
                        summary = ui.controlStyle.summary,
                        icon = ImageVector.vectorResource(AppIcons.PlayCircle), value = ui.controlStyle.label, enabled = !appleStyle,
                        disabledReason = "Not with the Apple Music inspired player, which has buttons of its own",
                    )
                },
                Entry("Dock animation", "navigation bar dock fold hide scroll animation motion squash pop") {
                    // The side rail has no dock to fold.
                    NavRow("Dock animation", { dockMotionDialog = true }, summary = ui.dockMotion.summary, icon = ImageVector.vectorResource(AppIcons.Dock), value = ui.dockMotion.label,
                        enabled = !railShown,
                        disabledReason = "Not with the side rail this wide window uses")
                },
                Entry("Dock lens", "navigation bar dock tab highlight selection pill indicator jelly stretch glide jump hop poster") {
                    // Reduced motion always glides.
                    NavRow("Dock lens", { dockLensDialog = true },
                        summary = ui.dockLens.summary,
                        icon = ImageVector.vectorResource(AppIcons.Lens), value = ui.dockLens.label,
                        enabled = !reduced,
                        disabledReason = "Glides while Reduce animation is on")
                },
                Entry("Dock slides away", "dock slides away hide navigation bar bottom pages liked playlist artist settings mini player") {
                    ToggleRow("Dock slides away", ui.dockSlidesAway, { v -> AppSettings.updateUi { it.copy(dockSlidesAway = v) } }, summary = "Gives the mini player the whole bottom bar", icon = ImageVector.vectorResource(AppIcons.Dock),
                        enabled = !railShown, disabledReason = "Not with the side rail this wide window uses")
                },
                Entry("Hide dock labels", "hide dock labels names text icons only navigation bar bottom tabs") {
                    ToggleRow("Hide dock labels", ui.hideDockLabels, { v -> AppSettings.updateUi { it.copy(hideDockLabels = v) } }, summary = "Icons only in the bottom bar", icon = ImageVector.vectorResource(AppIcons.TextFields),
                        enabled = !railShown, disabledReason = "Not with the side rail this wide window uses")
                },
                Entry("Opening animation", "splash start launch intro logo reveal dive") {
                    ToggleRow(
                        "Opening animation",
                        ui.openingAnimation,
                        { v -> AppSettings.updateUi { it.copy(openingAnimation = v) } },
                        summary = "Plays the logo dive when the app starts",
                        icon = ImageVector.vectorResource(AppIcons.AutoAwesome),
                        enabled = !reduced,
                        disabledReason = "Off while Reduce animation is on",
                    )
                },
                Entry("Opening season", "opening season winter spring summer rain autumn snow sun flowers leaves") {
                    NavRow("Opening season", { openingSeasonDialog = true }, summary = ui.openingSeason.summary, icon = ImageVector.vectorResource(AppIcons.LightMode), value = ui.openingSeason.label,
                        enabled = !reduced && ui.openingAnimation, disabledReason = if (reduced) "Off while Reduce animation is on" else "Off while Opening animation is off")
                },
                Entry("Snow in winter", "snowflakes snowfall falling flakes winter snow home") {
                    ToggleRow("Snow in winter", ui.snowInApp, { v -> AppSettings.updateUi { it.copy(snowInApp = v) } }, summary = "Small snowflakes fall over the main pages for half a minute at a time", icon = ImageVector.vectorResource(AppIcons.Snowflake),
                        enabled = !reduced && lively, disabledReason = if (reduced) "Off while Reduce animation is on" else "Off in Lite mode, on Battery saver and with lighter glass")
                },
                Entry("Santa at Christmas", "santa claus christmas hat december account button wave") {
                    // With motion reduced he's still there, sitting still.
                    ToggleRow("Santa at Christmas", ui.santa, { v -> AppSettings.updateUi { it.copy(santa = v) } }, summary = "Waves from the account button in December and early January", icon = ImageVector.vectorResource(AppIcons.Celebration))
                },
                Entry("Liquid song start", "liquid glass song start play tap cover flip disc drop droplet bubble mini player animation") {
                    ToggleRow(
                        "Liquid song start",
                        ui.liquidSongStart,
                        { v -> AppSettings.updateUi { it.copy(liquidSongStart = v) } },
                        summary = "A tapped song's cover flips into a disc, drops into the mini player and fills the player through a drop of glass",
                        icon = ImageVector.vectorResource(AppIcons.AutoAwesome),
                        enabled = !reduced,
                        disabledReason = "Off while Reduce animation is on",
                    )
                },
                Entry("Page transitions", "navigation animation screen open back slide fade zoom rise") {
                    // Reduced motion is a short cross-fade whatever the choice (PageMotion).
                    NavRow("Page transitions", { pageTransitionDialog = true }, summary = ui.pageTransition.summary, icon = ImageVector.vectorResource(AppIcons.SwapHoriz), value = ui.pageTransition.label,
                        enabled = !reduced, disabledReason = "A short fade while Reduce animation is on")
                },
                Entry("Double-tap to skip 10 seconds", "double tap cover seek forward back rewind ten seconds gesture") {
                    ToggleRow("Double-tap to skip 10 seconds", ui.doubleTapSeek, { v -> AppSettings.updateUi { it.copy(doubleTapSeek = v) } }, summary = "Double-tap the cover's sides to skip 10 seconds", icon = ImageVector.vectorResource(AppIcons.TouchApp))
                },
                Entry("Glow under the cover", "glow shadow light cover colour bass pulse") {
                    // The glow is drawn only under the Classic and Minimal players' square cover
                    // (ArtworkPane), never under a full-screen one, and not over AMOLED black.
                    val glowWhyNot = when {
                        appleStyle -> "Not with the Apple Music inspired player"
                        ui.playerStyle != PlayerStyle.CLASSIC && ui.playerStyle != PlayerStyle.MINIMAL -> "Only with the Classic and Minimal players"
                        amoledPlayer -> "Not with the AMOLED black player background"
                        reduced -> "Off while Reduce animation is on"
                        ui.fullScreenCover -> "Not with Full-screen cover art"
                        poster -> "Only with the Classic page layout. The Poster player's cover is always full-screen"
                        else -> null
                    }
                    // Greyed with what it's set to showing, which comes back with the cover that draws it.
                    ToggleRow("Glow under the cover", ui.coverGlow, { v -> AppSettings.updateUi { it.copy(coverGlow = v) } },
                        summary = "A soft glow under the cover that moves with the bass",
                        icon = ImageVector.vectorResource(AppIcons.AutoAwesome), enabled = glowWhyNot == null, disabledReason = glowWhyNot)
                },
                Entry("Song change", "cover change next song skip animation flip carousel deck fade") {
                    NavRow("Song change", { coverChangeDialog = true }, summary = ui.coverChange.summary, icon = ImageVector.vectorResource(AppIcons.SwapHoriz), value = ui.coverChange.label,
                        enabled = !reduced, disabledReason = "Always a fade while Reduce animation is on")
                },
                Entry("Player background", "cover blur blurred mesh gradient echo glow colours pure black oled amoled") {
                    SettingRow("Player background", icon = ImageVector.vectorResource(AppIcons.Wallpaper), below = {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PlayerBackground.entries.forEach { b ->
                                FilterChip(theme.playerBackground == b, { AppSettings.updateTheme { it.copy(playerBackground = b) } }, label = { Text(b.label) })
                            }
                        }
                    })
                },
                Entry("Moving cover art", "motion artwork canvas animated cover drift zoom") {
                    ToggleRow("Moving cover art", ui.movingCover, { v -> AppSettings.updateUi { it.copy(movingCover = v) } }, summary = "Slowly drifts and zooms the cover in the player", icon = ImageVector.vectorResource(AppIcons.Animation),
                        enabled = !reduced, disabledReason = "Off while Reduce animation is on")
                },
                Entry("Moving covers on Home", "motion artwork animated cover drift zoom home cards mixes") {
                    ToggleRow("Moving covers on Home", ui.homeMovingCovers, { v -> AppSettings.updateUi { it.copy(homeMovingCovers = v) } }, summary = "Slowly drifts and zooms covers on Home", icon = ImageVector.vectorResource(AppIcons.Animation),
                        enabled = !reduced, disabledReason = "Off while Reduce animation is on")
                },
                Entry("Page layout", "layout poster classic album playlist artist page design look header") {
                    NavRow("Page layout", { pageLayoutDialog = true }, summary = ui.pageLayout.summary, icon = ImageVector.vectorResource(AppIcons.GridView), value = ui.pageLayout.label)
                },
                Entry("Page buttons", "play shuffle save follow header buttons glass liquid frosted accent colour color solid fill album playlist liked artist page") {
                    NavRow("Page buttons", { pageButtonsDialog = true }, summary = ui.pageButtons.summary, icon = ImageVector.vectorResource(AppIcons.AutoAwesome), value = ui.pageButtons.label)
                },
                Entry("Full-screen playlist covers", "playlist album cover art edge full screen header") {
                    // Poster pages always open with their cover edge to edge (fullListCover), so the switch is the Classic layout's.
                    ToggleRow("Full-screen playlist covers", ui.fullScreenListCover, { v -> AppSettings.updateUi { it.copy(fullScreenListCover = v) } }, summary = "Opens playlists and albums with a full-width cover", icon = ImageVector.vectorResource(AppIcons.Fullscreen),
                        enabled = !poster, disabledReason = "Only with the Classic page layout. Poster pages always open edge to edge")
                },
                Entry("Liked Music cover", "liked music cover heart newest latest song artwork") {
                    ToggleRow("Liked Music cover", ui.likedCoverFromLatest, { v -> AppSettings.updateUi { it.copy(likedCoverFromLatest = v) } }, summary = "Uses your newest liked song as the Liked cover", icon = ImageVector.vectorResource(AppIcons.Favorite))
                },
                Entry("Full-screen cover art", "artwork edge") {
                    // The Poster layout always gives the player its cover edge to edge, whatever this says (PlayerScreen).
                    ToggleRow("Full-screen cover art", ui.fullScreenCover, { v -> AppSettings.updateUi { it.copy(fullScreenCover = v) } }, summary = "Stretches the cover to the player's edges", icon = ImageVector.vectorResource(AppIcons.Fullscreen),
                        enabled = !poster, disabledReason = "Only with the Classic page layout. The Poster player's cover is always full-screen")
                },
                Entry("Cover corners", "artwork corner radius round square sharp shape thumbnail") {
                    val cornersWhyNot = when {
                        ui.playerStyle in listOf(PlayerStyle.VINYL, PlayerStyle.CASSETTE, PlayerStyle.HALO, PlayerStyle.POLAROID) ->
                            com.opentune.i18n.Tr.f("Not with the {0} player, which draws its own cover", com.opentune.ui.theme.tr(ui.playerStyle.label))
                        !com.opentune.ui.components.playerCoverEdgeToEdge(ui, theme) -> null
                        ui.fullScreenCover -> "Turn off Full-screen cover art to shape the cover"
                        else -> "Only with the Classic page layout. The Poster player's cover is always full-screen"
                    }
                    SettingRow(
                        "Cover corners",
                        summary = when {
                            ui.coverCornerDp == 0 -> "Square, with sharp corners"
                            else -> com.opentune.i18n.Tr.f("Rounded by {0} dp", ui.coverCornerDp)
                        },
                        icon = ImageVector.vectorResource(AppIcons.RoundedCorner),
                        // Only the plain square cover is shaped (ArtworkPane): not an edge-to-edge one,
                        // which the Poster layout always gives those players, nor the record, tape,
                        // halo or instant photo the other players draw.
                        enabled = cornersWhyNot == null,
                        disabledReason = cornersWhyNot,
                        below = {
                            Slider(
                                value = ui.coverCornerDp.toFloat(),
                                onValueChange = { v -> AppSettings.updateUi { it.copy(coverCornerDp = (v / 4).roundToInt() * 4) } },
                                valueRange = 0f..40f,
                                steps = 9,
                            )
                        },
                    )
                },
                Entry("Match background to cover", "background colour seamless") {
                    // Only a full-screen cover is matched (PlayerBackdrop), and only the plain-cover players have one.
                    val matchWhyNot = when {
                        !appleStyle && ui.playerStyle != PlayerStyle.CLASSIC && ui.playerStyle != PlayerStyle.MINIMAL -> "Only with the Apple Music inspired, Classic and Minimal players"
                        amoledPlayer -> "Not with the AMOLED black player background"
                        !ui.fullScreenCover && !poster -> "Only with Full-screen cover art on"
                        else -> null
                    }
                    ToggleRow("Match background to cover", ui.coverColorBackground, { v -> AppSettings.updateUi { it.copy(coverColorBackground = v) } }, summary = "Tints the player's background with the cover's colour", icon = ImageVector.vectorResource(AppIcons.Palette),
                        enabled = matchWhyNot == null, disabledReason = matchWhyNot)
                },
                Entry("Wavy seek bar", "wave progress slider") {
                    // The Apple Music inspired player keeps its bar plain, and reduced motion keeps every bar still.
                    ToggleRow("Wavy seek bar", ui.wavySeekbar, { v -> AppSettings.updateUi { it.copy(wavySeekbar = v) } },
                        summary = "The played part of the bar ripples while music plays",
                        icon = ImageVector.vectorResource(AppIcons.Waves), enabled = !appleStyle && !reduced,
                        disabledReason = if (appleStyle) "Not with the Apple Music inspired player, whose bar stays plain" else "Off while Reduce animation is on")
                },
                Entry("Seek bar waveform", "song wave shape above progress bar audio peaks") {
                    // The plain bar only: the wavy bar draws its own wave, and the Apple Music
                    // inspired player keeps its bar plain. Read from the audio already on the
                    // phone, so a song shows its wave once it has played or downloaded.
                    ToggleRow("Seek bar waveform", ui.seekbarWaveform, { v -> AppSettings.updateUi { it.copy(seekbarWaveform = v) } },
                        summary = "Waves above the bar that dance with the beat",
                        icon = ImageVector.vectorResource(AppIcons.Equalizer), enabled = !appleStyle && !ui.wavySeekbar,
                        disabledReason = if (appleStyle) "Not with the Apple Music inspired player, whose bar stays plain" else "Not with the wavy seek bar, which draws its own wave", beta = true)
                },
                Entry("Lyric preview while seeking", "scrub seek bar lyric line preview bubble drag") {
                    ToggleRow("Lyric preview while seeking", ui.lyricScrubPreview, { v -> AppSettings.updateUi { it.copy(lyricScrubPreview = v) } }, summary = "Shows the lyric at that point while you drag the seek bar", icon = ImageVector.vectorResource(AppIcons.Lyrics))
                },
                Entry("Seek bar thickness", "progress bar seek slider thin thick height") {
                    SettingRow("Seek bar thickness", icon = ImageVector.vectorResource(AppIcons.LineWeight), below = {
                        PillSegmented(com.opentune.data.settings.SeekbarThickness.entries, ui.seekbarThickness, { it.label }, { v -> AppSettings.updateUi { it.copy(seekbarThickness = v) } })
                    })
                },
                Entry("Seek bar handle", "progress bar thumb knob dot line handle") {
                    SettingRow("Seek bar handle", icon = ImageVector.vectorResource(AppIcons.RadioButtonChecked), below = {
                        PillSegmented(com.opentune.data.settings.SeekbarThumb.entries, ui.seekbarThumb, { it.label }, { v -> AppSettings.updateUi { it.copy(seekbarThumb = v) } })
                    })
                },
                Entry("Seek bar colour", "progress bar color accent gradient") {
                    SettingRow("Seek bar colour", summary = "Accent and Gradient follow the cover's colours", icon = ImageVector.vectorResource(AppIcons.Palette), below = {
                        PillSegmented(com.opentune.data.settings.SeekbarColor.entries, ui.seekbarColor, { it.label }, { v -> AppSettings.updateUi { it.copy(seekbarColor = v) } })
                    })
                },
                Entry("Seek bar time", "progress bar remaining total length duration time left") {
                    SettingRow("Time on the right", icon = ImageVector.vectorResource(AppIcons.Schedule), below = {
                        PillSegmented(com.opentune.data.settings.SeekbarTime.entries, ui.seekbarTime, { it.label }, { v -> AppSettings.updateUi { it.copy(seekbarTime = v) } })
                    })
                },
                Entry("Audio details page", "signal path pipeline format details bit perfect output routing codec resolution") {
                    SettingRow("Audio details page", summary = "Choose what tapping the quality label opens", icon = ImageVector.vectorResource(AppIcons.GraphicEq), below = {
                        PillSegmented(com.opentune.data.settings.SignalPathStyle.entries, ui.signalPathStyle, { it.label }, { v -> AppSettings.updateUi { it.copy(signalPathStyle = v) } })
                    })
                },
                Entry("Song part marks", "seek bar chorus verse dots marks parts") {
                    ToggleRow("Song part marks", ui.seekbarMarks, { v -> AppSettings.updateUi { it.copy(seekbarMarks = v) } }, summary = "Marks verses and choruses with dots on the seek bar", icon = ImageVector.vectorResource(AppIcons.MoreHoriz))
                },
                Entry("Skip to chorus", "chorus jump skip button song parts") {
                    ToggleRow("Skip to chorus button", ui.skipToChorus, { v -> AppSettings.updateUi { it.copy(skipToChorus = v) } }, summary = "Adds a button that jumps to the next chorus", icon = ImageVector.vectorResource(AppIcons.FastForward))
                },
                Entry("Audio quality label", "audio source quality pill badge codec bitrate jiosaavn youtube") {
                    ToggleRow("Show the quality label", ui.sourcePill, { v -> AppSettings.updateUi { it.copy(sourcePill = v) } }, summary = "Shows quality below the seek bar; tap for the signal path", icon = ImageVector.vectorResource(AppIcons.HighQuality))
                },
                Entry("Like button colour", "like heart star favourite favorite cover colour color player") {
                    ToggleRow("Like button colour", ui.likeCoverColor, { v -> AppSettings.updateUi { it.copy(likeCoverColor = v) } }, summary = "The filled heart and star take the playing cover's colour", icon = ImageVector.vectorResource(AppIcons.Favorite))
                },
                Entry("Album covers", "artwork cover musicbrainz cover art archive video thumbnail") {
                    ToggleRow("Sharper album covers", ui.albumCovers, { v -> AppSettings.updateUi { it.copy(albumCovers = v) } }, summary = "Shows sharper album covers from Apple Music, Deezer and more", icon = ImageVector.vectorResource(AppIcons.Album))
                },
                Entry("Artist signatures", "artist signature handwritten autograph name artist page header") {
                    com.opentune.ui.browse.ArtistSignatureSettings()
                },
                Entry("Animated covers", "apple music motion artwork video moving album cover animated") {
                    // With motion reduced no clip is fetched or played (PlayerViewModel), so these do nothing then.
                    ToggleRow("Animated covers", ui.animatedCovers, { v -> AppSettings.updateUi { it.copy(animatedCovers = v) } }, summary = "Loops Apple Music's moving covers in the player", icon = ImageVector.vectorResource(AppIcons.Animation),
                        enabled = !reduced, disabledReason = "Off while Reduce animation is on")
                    if (ui.animatedCovers) {
                        RowDivider()
                        SettingRow("Animated cover quality", summary = when (ui.motionQuality) {
                            com.opentune.data.settings.MotionQuality.LOW -> "Up to 768 px, about 1.5 Mbps. Lightest on data"
                            com.opentune.data.settings.MotionQuality.MEDIUM -> "Up to 1080 px, about 4 Mbps"
                            com.opentune.data.settings.MotionQuality.HIGH -> "Up to 2160 px square, about 15 Mbps. Sharpest, uses the most data"
                        }, icon = ImageVector.vectorResource(AppIcons.HighQuality), enabled = !reduced, disabledReason = "Off while Reduce animation is on", below = {
                            PillSegmented(com.opentune.data.settings.MotionQuality.entries, ui.motionQuality, { it.label }, { v -> AppSettings.updateUi { it.copy(motionQuality = v) } })
                        })
                    }
                },
                // Shown once Spotify is connected; before that the Spotify row above says what it adds.
                if (spotifyConnected) Entry("Spotify Canvas", "spotify canvas video loop background") {
                    ToggleRow("Spotify Canvas", ui.spotifyCanvas, { v -> AppSettings.updateUi { it.copy(spotifyCanvas = v) } }, summary = "Loops the song's Spotify Canvas behind the player", icon = ImageVector.vectorResource(AppIcons.Animation),
                        enabled = !reduced, disabledReason = "Off while Reduce animation is on")
                } else null,
                if (spotifyConnected) Entry("Behind the title and controls", "spotify canvas shade look") {
                    // How a Canvas is shaded, so only while one can play.
                    SettingRow("Behind the title and controls", summary = ui.canvasLook.summary, icon = ImageVector.vectorResource(AppIcons.BlurOn),
                        enabled = ui.spotifyCanvas && !reduced, disabledReason = if (reduced) "Off while Reduce animation is on" else "Only with Spotify Canvas on", below = {
                            PillSegmented(com.opentune.data.settings.CanvasLook.entries, ui.canvasLook, { it.label }, { v -> AppSettings.updateUi { it.copy(canvasLook = v) } })
                        })
                } else null,
                if (spotifyConnected) Entry("Canvas takes the screen", "spotify canvas focus screen") {
                    ToggleRow("Canvas takes the screen", ui.canvasFocus, { v -> AppSettings.updateUi { it.copy(canvasFocus = v) } }, summary = "While a Canvas plays, the controls slide down after a few seconds, leaving the title. Swipe up or tap to bring them back.", icon = ImageVector.vectorResource(AppIcons.Animation),
                        enabled = ui.spotifyCanvas && !reduced, disabledReason = if (reduced) "Off while Reduce animation is on" else "Only with Spotify Canvas on")
                } else null,
                if (spotifyConnected) Entry("Canvas lyrics line stays", "spotify canvas lyrics line") {
                    ToggleRow("Lyrics line stays", ui.canvasLyricsLine, { v -> AppSettings.updateUi { it.copy(canvasLyricsLine = v) } }, summary = "While a Canvas takes the screen, the current lyrics line stays under the title instead of sliding away with the controls.", icon = ImageVector.vectorResource(AppIcons.Lyrics),
                        enabled = ui.spotifyCanvas && ui.canvasFocus && !reduced, disabledReason = if (reduced) "Off while Reduce animation is on" else if (!ui.spotifyCanvas) "Only with Spotify Canvas on" else "Only with Canvas takes the screen on")
                } else null,
                if (spotifyConnected) Entry("Save likes to Spotify", "spotify likes save") {
                    ToggleRow("Save likes to Spotify", ui.spotifySaveLikes, { v -> AppSettings.updateUi { it.copy(spotifySaveLikes = v) } }, summary = "Saves your likes to Spotify, without adding plays", icon = ImageVector.vectorResource(AppIcons.Favorite))
                } else null,
                if (spotifyConnected) Entry("Spotify mixes on Home", "spotify mixes home playlists") {
                    ToggleRow("Spotify mixes on Home", ui.spotifyMixes, { v -> AppSettings.updateUi { it.copy(spotifyMixes = v) } }, summary = "Your Spotify mixes and playlists, played from YouTube Music", icon = ImageVector.vectorResource(AppIcons.Album))
                } else null,
                Entry("Animated covers on Wi-Fi only", "mobile data metered save data wifi animated covers canvas video") {
                    ToggleRow("Animated covers on Wi-Fi only", ui.animatedCoversWifiOnly, { v -> AppSettings.updateUi { it.copy(animatedCoversWifiOnly = v) } }, summary = "Animated covers and Canvas don't load on mobile data", icon = ImageVector.vectorResource(AppIcons.Wifi),
                        enabled = !reduced && (ui.animatedCovers || (spotifyConnected && ui.spotifyCanvas)),
                        disabledReason = if (reduced) "Off while Reduce animation is on" else "Only with Animated covers or Spotify Canvas on")
                },
                Entry("Reduce animation", "motion") {
                    ToggleRow("Reduce animation", ui.reduceAnimation, { v -> AppSettings.updateUi { it.copy(reduceAnimation = v) } }, summary = "Freezes decorative motion and simplifies player and lyric transitions", icon = ImageVector.vectorResource(AppIcons.Animation))
                },
                Entry("Show tips", "tips hints help gestures swipe hold tutorial") {
                    val tipsOn by com.opentune.data.tips.Tips.enabled.collectAsState()
                    ToggleRow("Show tips", tipsOn, com.opentune.data.tips.Tips::setEnabled, summary = "A short hint the first time you meet a hidden gesture", icon = ImageVector.vectorResource(AppIcons.HelpOutline))
                },
                Entry("Show tips again", "tips hints help gestures reset again") {
                    val tipsSeen by com.opentune.data.tips.Tips.seen.collectAsState()
                    val tipsOn by com.opentune.data.tips.Tips.enabled.collectAsState()
                    NavRow("Show tips again", com.opentune.data.tips.Tips::reset,
                        summary = if (tipsSeen.isEmpty() && tipsOn) "No tip seen yet" else "Each tip shows once more, the next time it's of use",
                        icon = ImageVector.vectorResource(AppIcons.RestartAlt),
                        enabled = tipsSeen.isNotEmpty() || !tipsOn)
                },
                Entry("Lite three-dot menu", "song menu page animation performance low end") {
                    ToggleRow("Lite three-dot menu", ui.liteThreeDotMenu, { v -> AppSettings.updateUi { it.copy(liteThreeDotMenu = v) } }, summary = "Opens the song menu as a plain page, lighter on slow phones", icon = ImageVector.vectorResource(AppIcons.Speed))
                },
                Entry("Glass style", "glass liquid glass refraction apple lens web frosted blur theme material poster classic") {
                    // Both styles are Liquid Glass, in both page layouts (glass, posterGlass): without a
                    // lens (before Android 13) they're the same frost, and with blur reduced the same fill.
                    NavRow("Glass style", { glassStyleDialog = true }, summary = ui.glassStyle.summary, icon = ImageVector.vectorResource(AppIcons.BlurOn), value = ui.glassStyle.label,
                        enabled = liquidGlassSupported && !ui.reduceBlur,
                        disabledReason = if (ui.reduceBlur) "Solid fills while Reduce dynamic blur is on" else "Needs Android 13 or newer; frosted glass is used instead")
                },
                Entry("Choice menus", "popup sheet screen page list select choose menu dialog") {
                    NavRow("Choice menus", { choiceMenusDialog = true }, summary = ui.choiceMenus.summary, icon = ImageVector.vectorResource(AppIcons.Tune), value = ui.choiceMenus.label)
                },
                Entry("Frosted top edge", "status bar blur fade top scroll glass") {
                    ToggleRow("Frosted top edge", ui.frostedTopEdge, { v -> AppSettings.updateUi { it.copy(frostedTopEdge = v) } }, summary = "Pages blur and fade as they scroll under the status bar", icon = ImageVector.vectorResource(AppIcons.Gradient))
                },
                Entry("Solid system bars", "status bar navigation bar transparent edge to edge solid background") {
                    ToggleRow("Solid system bars", ui.solidSystemBars, { v -> AppSettings.updateUi { it.copy(solidSystemBars = v) } }, summary = "Gives the system bars the page's solid background", icon = ImageVector.vectorResource(AppIcons.Smartphone))
                },
                Entry("Performance profile", "battery saver drain power performance profile balanced smooth heat") {
                    NavRow("Performance profile", { profileDialog = true }, summary = ui.performanceProfile.summary, icon = ImageVector.vectorResource(AppIcons.Speed), value = ui.performanceProfile.label)
                },
                Entry("High performance mode", "120hz 90hz smooth fps refresh rate frame rate scrolling performance battery unrestricted lag") {
                    HighPerformanceRows(ui)
                },
                Entry("Streaks on Home", "streak badges milestones hours artists new week home") {
                    ToggleRow("Streaks on Home", ui.homeStreaks, { v -> AppSettings.updateUi { it.copy(homeStreaks = v) } },
                        summary = "Your streak, new artists and listening hours on Home", icon = ImageVector.vectorResource(AppIcons.LocalFireDepartment))
                },
                Entry("Speed dial", "home most played quick grid shortcuts favourites top") {
                    ToggleRow("Speed dial", ui.speedDial, { v -> AppSettings.updateUi { it.copy(speedDial = v) } }, summary = "Your most-played songs, albums and artists at the top of Home", icon = ImageVector.vectorResource(AppIcons.GridView))
                },
                Entry("Daylist on Home", "daylist home mix time of day morning evening card hide") {
                    ToggleRow("Daylist on Home", ui.homeDaylist, { v -> AppSettings.updateUi { it.copy(homeDaylist = v) } },
                        summary = "A mix that changes through the day, near the top of Home", icon = ImageVector.vectorResource(AppIcons.Schedule))
                },
                Entry("Podcasts", "podcasts episodes shows tab dock home hide") {
                    ToggleRow("Podcasts", ui.podcasts, { v -> AppSettings.updateUi { it.copy(podcasts = v) } },
                        summary = "The Podcasts tab and podcast rows on Home", icon = ImageVector.vectorResource(AppIcons.Podcasts))
                },
                Entry("Radio tab", "radio tab dock mixes supermix stations hide navigation") {
                    ToggleRow("Radio tab", ui.radioTab, { v -> AppSettings.updateUi { it.copy(radioTab = v) } },
                        summary = "Your mixes and live stations, in the dock", icon = ImageVector.vectorResource(AppIcons.Radio))
                },
                Entry("Wide-screen layout", "tablet foldable large screen landscape rail side navigation dock columns") {
                    ToggleRow(
                        "Wide-screen layout",
                        ui.wideLayout,
                        { v -> AppSettings.updateUi { it.copy(wideLayout = v) } },
                        summary = "Moves tabs to a side rail on wide screens",
                        icon = ImageVector.vectorResource(AppIcons.TabletAndroid),
                    )
                },
                Entry("Reduce dynamic blur", "glass frosted performance") {
                    ToggleRow("Reduce dynamic blur", ui.reduceBlur, { v -> AppSettings.updateUi { it.copy(reduceBlur = v) } }, summary = "Swaps frosted glass for solid fills across the app", icon = ImageVector.vectorResource(AppIcons.BlurOff))
                },
                Entry("Sheet style", "sheets blur theme dynamic frosted bottom sheet") {
                    NavRow("Sheet style", { sheetStyleDialog = true }, summary = ui.sheetStyle.summary, icon = ImageVector.vectorResource(AppIcons.BlurOn), value = ui.sheetStyle.label)
                },
                Entry("Lite mode", "performance tv old phone lag smooth light simple fast low end") {
                    ToggleRow(
                        "Lite mode",
                        ui.liteMode,
                        { v -> AppSettings.updateUi { com.opentune.data.settings.liteModeApplied(it, v) } },
                        summary = "Turns off glass, blur and animations for slower phones",
                        icon = ImageVector.vectorResource(AppIcons.Speed),
                    )
                },
                Entry("Lighter Liquid Glass", "glass performance lag smooth slow phone frame") {
                    ToggleRow(
                        "Lighter Liquid Glass",
                        com.opentune.ui.components.GlassPerformance.lite,
                        { v -> com.opentune.ui.components.GlassPerformance.choose(v) },
                        summary = "Drops heavy glass effects to keep scrolling smooth",
                        icon = ImageVector.vectorResource(AppIcons.Speed),
                    )
                },
                Entry("Haptic feedback", "vibration haptics strength tap buzz intensity") {
                    val haptics = com.opentune.ui.components.rememberHaptics()
                    SettingRow(
                        "Haptic feedback",
                        summary = com.opentune.ui.components.Haptics.label(ui.hapticStrength) +
                                if (ui.hapticStrength > 0f) " · ${(ui.hapticStrength * 100).roundToInt()}%" else " · No taps or buzzes",
                        icon = ImageVector.vectorResource(AppIcons.Vibration),
                        below = {
                            Slider(
                                value = ui.hapticStrength,
                                onValueChange = { v -> AppSettings.updateUi { it.copy(hapticStrength = (v * 10).roundToInt() / 10f) } },
                                // Let go and feel the new strength.
                                onValueChangeFinished = { haptics.press() },
                                valueRange = 0f..1f,
                                steps = 9,
                            )
                        },
                    )
                },
            ),
        ),
        Section(
            "Lyrics",
            listOf(
                Entry("Synced lyrics", "karaoke words") {
                    ToggleRow("Synced lyrics", ui.syncedLyrics, { v -> AppSettings.updateUi { it.copy(syncedLyrics = v) } }, summary = "Lights up the words as they're sung", icon = ImageVector.vectorResource(AppIcons.Lyrics))
                },
                // Animation, glow and blur are how synced lines move (SyncedLyrics); unsynced lyrics are plain text.
                Entry("Lyrics animation", "style karaoke slide zoom fluid motion") {
                    NavRow("Lyrics animation", { lyricsAnimationDialog = true }, summary = ui.lyricsAnimation.summary, icon = ImageVector.vectorResource(AppIcons.Animation), value = ui.lyricsAnimation.label,
                        enabled = ui.syncedLyrics && !reduced,
                        disabledReason = if (!ui.syncedLyrics) "Only with Synced lyrics on" else "Minimal while Reduce animation is on")
                },
                Entry("Lyrics text size", "font bigger smaller") {
                    SettingRow(
                        "Lyrics text size",
                        summary = "${(ui.lyricsTextScale * 100).roundToInt()}%" + if (ui.lyricsTextScale == 1f) " · Standard" else "",
                        icon = ImageVector.vectorResource(AppIcons.FormatSize),
                        below = {
                            Slider(
                                value = ui.lyricsTextScale,
                                onValueChange = { v -> AppSettings.updateUi { it.copy(lyricsTextScale = (v * 20).roundToInt() / 20f) } },
                                valueRange = 0.7f..1.5f,
                                steps = 15,
                            )
                        },
                    )
                },
                Entry("Lyrics alignment", "lyrics center centre left align") {
                    SettingRow("Lyrics alignment", icon = ImageVector.vectorResource(AppIcons.FormatAlignCenter), below = {
                        PillSegmented(LyricsAlign.entries, ui.lyricsAlign, { it.label }, { a -> AppSettings.updateUi { it.copy(lyricsAlign = a) } })
                    })
                },
                Entry("Glow on the sung line", "lyrics glow shine highlight") {
                    // Karaoke has the glow built in, whatever this says (motionOf in LyricsView).
                    val karaoke = ui.lyricsAnimation == LyricsAnimation.KARAOKE && !reduced
                    ToggleRow("Glow on the sung line", ui.lyricsGlow, { v -> AppSettings.updateUi { it.copy(lyricsGlow = v) } }, summary = "A soft halo around the line being sung, with any animation", icon = ImageVector.vectorResource(AppIcons.Flare),
                        enabled = ui.syncedLyrics && !karaoke,
                        disabledReason = if (!ui.syncedLyrics) "Only with Synced lyrics on" else "The Karaoke animation always glows")
                },
                Entry("Keep the screen on for lyrics", "keep screen awake on wake lock sleep dim lyrics") {
                    ToggleRow("Keep the screen on for lyrics", ui.keepScreenOnLyrics, { v -> AppSettings.updateUi { it.copy(keepScreenOnLyrics = v) } }, summary = "Keeps the screen awake while lyrics are showing", icon = ImageVector.vectorResource(AppIcons.LightMode))
                },
                Entry("Hide the navigation bar on the lyrics page", "navigation bar hide gesture bottom bar immersive lyrics") {
                    ToggleRow("Hide the navigation bar on the lyrics page", ui.hideNavigationBarOnLyrics, { v -> AppSettings.updateUi { it.copy(hideNavigationBarOnLyrics = v) } }, summary = "Hides the navigation bar on the lyrics page", icon = ImageVector.vectorResource(AppIcons.BorderBottom))
                },
                Entry("Hide the status bar on the lyrics page", "status bar hide top immersive lyrics") {
                    ToggleRow("Hide the status bar on the lyrics page", ui.hideStatusBarOnLyrics, { v -> AppSettings.updateUi { it.copy(hideStatusBarOnLyrics = v) } }, summary = "Hides the status bar on the lyrics page", icon = ImageVector.vectorResource(AppIcons.BorderTop))
                },
                Entry("Blur unfocused lyrics", "spotlight") {
                    // Karaoke and Minimal blur no line (and reduced motion plays Minimal), so there's nothing to turn off.
                    val unblurred = reduced || ui.lyricsAnimation == LyricsAnimation.KARAOKE || ui.lyricsAnimation == LyricsAnimation.MINIMAL
                    ToggleRow("Blur unfocused lyrics", ui.blurLyrics, { v -> AppSettings.updateUi { it.copy(blurLyrics = v) } }, summary = "Keeps the spotlight on the current line", icon = ImageVector.vectorResource(AppIcons.BlurOn),
                        enabled = ui.syncedLyrics && !unblurred,
                        disabledReason = when {
                            !ui.syncedLyrics -> "Only with Synced lyrics on"
                            reduced -> "Off while Reduce animation is on"
                            else -> "Only with the Fluid and Focus zoom lyrics animations"
                        })
                },
                Entry("Lyrics take the screen", "hide controls idle focus fullscreen lyrics auto") {
                    ToggleRow("Lyrics take the screen", ui.lyricsFocus, { v -> AppSettings.updateUi { it.copy(lyricsFocus = v) } }, summary = "Hides the lyrics controls after a few seconds", icon = ImageVector.vectorResource(AppIcons.Lyrics))
                },
                Entry("Lyrics on widgets", "widget home screen lyrics line next") {
                    ToggleRow("Lyrics on widgets", lyricsSettings.onWidgets, { v -> AppSettings.updateLyrics { it.copy(onWidgets = v) } },
                        summary = "The sung line and the next on the larger home-screen widgets", icon = ImageVector.vectorResource(AppIcons.Lyrics))
                },
                Entry("Floating lyrics", "overlay bubble pill float over other apps display") {
                    // Shown on only while the app may still draw over others; turning it on asks first.
                    var allowed by remember { mutableStateOf(com.opentune.lyrics.FloatingLyrics.allowed(context)) }
                    var asking by remember { mutableStateOf(false) }
                    LifecycleResumeEffect(Unit) {
                        allowed = com.opentune.lyrics.FloatingLyrics.allowed(context)
                        onPauseOrDispose { }
                    }
                    if (asking) FloatingLyricsDialog(onDismiss = { asking = false; allowed = com.opentune.lyrics.FloatingLyrics.allowed(context) })
                    ToggleRow("Floating lyrics", lyricsSettings.floating && allowed, { v ->
                        if (v && !com.opentune.lyrics.FloatingLyrics.allowed(context)) asking = true
                        else AppSettings.updateLyrics { it.copy(floating = v) }
                    }, summary = "The sung line in a small pill over other apps while music plays", icon = ImageVector.vectorResource(AppIcons.Subtitles))
                },
                Entry("Lyrics sources", "lrclib youtube order provider") {
                    NavRow(
                        "Lyrics sources",
                        { lyricsSourcesDialog = true },
                        summary = lyricsSettings.ordered.filter { it.enabled }.joinToString(", then ") { it.source.label }.ifEmpty { "None: lyrics are off" },
                        icon = ImageVector.vectorResource(AppIcons.TextFields),
                    )
                },
            ),
        ),
        Section(
            "New releases",
            listOf(
                Entry("New-release alerts", "new release album single notify follow artists notification") {
                    ToggleRow(
                        "New-release alerts",
                        lib.releaseAlerts,
                        { v ->
                            AppSettings.updateLibrary { it.copy(releaseAlerts = v) }
                            NewReleases.schedule(context)
                        },
                        summary = "Notifies you about new releases from artists you follow",
                        icon = ImageVector.vectorResource(AppIcons.NotificationsActive),
                    )
                },
                Entry("Followed artists", "follow artists unfollow") {
                    NavRow("Followed artists", { followedDialog = true }, summary = if (followedArtists.isEmpty()) "Follow from an artist's page" else com.opentune.i18n.Tr.f("{0} artists", followedArtists.size), icon = ImageVector.vectorResource(AppIcons.Person))
                },
            ),
        ),
        Section(
            "Content",
            listOf(
                Entry("Hide explicit content", "explicit clean kids family parental filter") {
                    ToggleRow(
                        "Hide explicit content",
                        lib.hideExplicit,
                        { v -> AppSettings.updateLibrary { it.copy(hideExplicit = v) } },
                        summary = "Hides explicit songs and albums everywhere",
                        icon = ImageVector.vectorResource(AppIcons.FilterAlt),
                    )
                },
            ),
        ),
        Section(
            "Downloads",
            listOf(
                Entry("Downloaded songs", "offline saved") {
                    NavRow(
                        "Downloaded songs",
                        onOpenDownloads,
                        summary = com.opentune.i18n.Tr.f("{0} songs · {1}", done.count { !com.opentune.data.download.isSpoken(it) }, Formatter.formatShortFileSize(context, done.sumOf { it.bytes })),
                        icon = ImageVector.vectorResource(AppIcons.DownloadDone),
                    )
                },
                Entry("Smart downloads", "automatic offline favorite wifi battery") {
                    ToggleRow("Smart downloads", lib.smartDownloads,
                        { enabled -> AppSettings.updateLibrary { it.copy(smartDownloads = enabled) } },
                        summary = "Auto-downloads liked and top songs on Wi-Fi",
                        icon = ImageVector.vectorResource(AppIcons.DownloadDone))
                },
                Entry("Keep today's mixes offline", "smart download mixes daylist discover genre offline automatic") {
                    ToggleRow("Keep today's mixes offline", lib.smartDownloadMixes,
                        { v -> AppSettings.updateLibrary { it.copy(smartDownloadMixes = v) } },
                        summary = "Also saves the first songs of your Home mixes",
                        icon = ImageVector.vectorResource(AppIcons.AutoAwesome), enabled = lib.smartDownloads, disabledReason = "Only with Smart downloads on")
                },
                Entry("Smart download limit", "automatic offline songs storage threshold") {
                    var limit by remember(lib.smartDownloadLimit) { mutableStateOf(lib.smartDownloadLimit.coerceIn(10, 500).toFloat()) }
                    SettingRow("Smart download limit", icon = ImageVector.vectorResource(AppIcons.Storage),
                        summary = "${limit.toInt()} songs · Space used depends on download quality",
                        enabled = lib.smartDownloads, disabledReason = "Only with Smart downloads on", below = {
                            Slider(value = limit, onValueChange = { limit = (kotlin.math.round(it / 10f) * 10f).coerceIn(10f, 500f) },
                                onValueChangeFinished = { AppSettings.updateLibrary { it.copy(smartDownloadLimit = limit.toInt()) } },
                                valueRange = 10f..500f, steps = 48)
                        })
                },
                Entry("Smart download battery", "automatic offline battery threshold charging") {
                    var minimum by remember(lib.smartDownloadMinBattery) { mutableStateOf(lib.smartDownloadMinBattery.coerceIn(15, 80).toFloat()) }
                    SettingRow("Smart download battery", icon = ImageVector.vectorResource(AppIcons.BatteryFull),
                        summary = "At least ${minimum.toInt()}% battery, or while charging",
                        enabled = lib.smartDownloads, disabledReason = "Only with Smart downloads on", below = {
                            Slider(value = minimum, onValueChange = { minimum = (kotlin.math.round(it / 5f) * 5f).coerceIn(15f, 80f) },
                                onValueChangeFinished = { AppSettings.updateLibrary { it.copy(smartDownloadMinBattery = minimum.toInt()) } },
                                valueRange = 15f..80f, steps = 12)
                        })
                },
                Entry("Download on like", "download like liked automatic") {
                    ToggleRow(
                        "Download on like", pb.downloadOnLike,
                        { v -> AppSettings.updatePlayback { it.copy(downloadOnLike = v) } },
                        summary = "Liking a song downloads it at once",
                        icon = ImageVector.vectorResource(AppIcons.Favorite),
                    )
                },
                Entry("Machine-made songs", "ai generated shield hide mark") {
                    SettingRow(
                        "Machine-made songs",
                        summary = run {
                            val hiddenChannels = com.opentune.data.library.AiShieldStore.hidden.collectAsState().value.size
                            if (hiddenChannels == 0) "Songs made by a machine, not a person"
                            else com.opentune.i18n.Tr.f("{0} channels hidden by you", hiddenChannels)
                        },
                        icon = ImageVector.vectorResource(AppIcons.FilterAlt),
                        beta = true,
                        below = {
                            com.opentune.ui.components.PillSegmented(
                                listOf("HIDE", "MARK", "ALLOW"), pb.aiShield,
                                { when (it) { "HIDE" -> "Hide"; "MARK" -> "Mark"; else -> "Allow" } },
                                { v -> AppSettings.updatePlayback { it.copy(aiShield = v) } },
                            )
                        },
                    )
                },
                Entry("Download quality", "offline bitrate") {
                    NavRow("Download quality", { downloadQualityDialog = true }, icon = ImageVector.vectorResource(AppIcons.Download), value = lib.downloadQuality.label)
                },
                Entry("Download on Wi-Fi only", "mobile data metered") {
                    ToggleRow("Download on Wi-Fi only", lib.downloadWifiOnly, { v -> AppSettings.updateLibrary { it.copy(downloadWifiOnly = v) }; com.opentune.data.download.Downloads.requeueWaiting(context) }, summary = "Waits for Wi-Fi before saving songs", icon = ImageVector.vectorResource(AppIcons.Wifi))
                },
                Entry("Stream downloaded songs", "downloaded songs play from downloads when online offline file internet mobile data wifi quality") {
                    val pbd by AppSettings.playback.collectAsState()
                    NavRow("Stream downloaded songs", { downloadedPlaybackDialog = true }, icon = ImageVector.vectorResource(AppIcons.Wifi),
                        summary = "${com.opentune.i18n.Tr.t(pbd.downloadedPlayback.label)} · ${com.opentune.i18n.Tr.t(pbd.downloadedPlayback.summary)}")
                },
                Entry("Prefer the download when it's as good", "downloaded songs downloads file quality lossless data stream only when better") {
                    val pbd by AppSettings.playback.collectAsState()
                    ToggleRow("Prefer the download when it's as good", pbd.streamDownloadsOnlyIfBetter,
                        { v -> AppSettings.updatePlayback { it.copy(streamDownloadsOnlyIfBetter = v) } },
                        summary = "Plays the download when streaming wouldn't sound better",
                        icon = ImageVector.vectorResource(AppIcons.HighQuality), enabled = pbd.downloadedPlayback != com.opentune.data.download.DownloadedPlayback.FILE,
                        disabledReason = "Downloaded songs always play from the file while Stream downloaded songs is Never")
                },
                Entry("Export compatible downloads", "music folder other apps files save export mp4 aac copy") {
                    ToggleRow(
                        "Export compatible downloads",
                        lib.exportDownloads && com.opentune.data.download.DownloadExport.supported,
                        { v ->
                            AppSettings.updateLibrary { it.copy(exportDownloads = v) }
                            // Turned on: the songs already downloaded go into the Music folder too.
                            if (v) scope.launch {
                                val (copied, skipped) = com.opentune.data.download.Downloads.exportExisting(context.applicationContext)
                                val note = buildString {
                                    append(if (copied == 1) "1 song" else com.opentune.i18n.Tr.f("{0} songs", copied))
                                    append(" copied to Music/NepTune")
                                    if (skipped > 0) append(com.opentune.i18n.Tr.f("; {0} in a format other apps can't play, download them again to export", skipped))
                                }
                                if (copied > 0 || skipped > 0) com.opentune.data.Pills.done(note, context)
                            }
                        },
                        summary = if (com.opentune.data.download.DownloadExport.supported)
                            "Also saves each download to Music/NepTune as AAC (M4A) or FLAC, so other music apps can play it"
                        else "Needs Android 10 or newer",
                        icon = ImageVector.vectorResource(AppIcons.DownloadDone),
                        enabled = com.opentune.data.download.DownloadExport.supported,
                    )
                },
            ),
        ),
        Section(
            "Local music",
            listOf(
                Entry("Local music folder", "device files pick choose folder privacy storage access") {
                    NavRow(
                        "Local music folder", { folderDialog = true },
                        summary = if (lib.localTree != null) lib.localTreeName ?: "Picked folder" else lib.localFolder ?: "All audio folders",
                        icon = ImageVector.vectorResource(AppIcons.Folder),
                    )
                },
                Entry("Filter non-music audio", "recordings voice notes") {
                    ToggleRow("Filter non-music audio", lib.filterNonMusic, { v -> AppSettings.updateLibrary { it.copy(filterNonMusic = v) } }, summary = "Hides short clips, voice notes and system sounds", icon = ImageVector.vectorResource(AppIcons.FilterAlt))
                },
            ),
        ),
        Section(
            "Storage",
            listOf(
                Entry("Song cache limit", "disk offline seeking") {
                    var draft by remember(lib.songCacheMb) { mutableFloatStateOf(lib.songCacheMb.toFloat()) }
                    SettingRow(
                        "Song cache limit",
                        summary = "Caches played audio for instant replays",
                        icon = ImageVector.vectorResource(AppIcons.Storage),
                        trailing = { Text(formatMb(draft.toInt()), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Normal) },
                        below = {
                            Slider(
                                value = draft,
                                onValueChange = { draft = (it / 128).toInt().coerceAtLeast(1) * 128f },
                                onValueChangeFinished = { AppSettings.updateLibrary { it.copy(songCacheMb = draft.toInt()) } },
                                valueRange = 128f..4096f,
                            )
                        },
                    )
                },
                Entry("Clear song cache", "free space") {
                    NavRow("Clear song cache", {
                        scope.launch {
                            withContext(Dispatchers.IO) { AudioCache.clear(context) }
                            cacheBytes = withContext(Dispatchers.IO) { AudioCache.usedBytes(context) }
                        }
                    }, summary = com.opentune.i18n.Tr.f("Using {0}", Formatter.formatShortFileSize(context, cacheBytes)), icon = ImageVector.vectorResource(AppIcons.DeleteSweep))
                },
                Entry("Cache playlists", "playlist album cache keep open instantly loading reload songs count offline") {
                    ToggleRow(
                        "Cache playlists",
                        lib.cachePlaylists,
                        { v -> AppSettings.updateLibrary { it.copy(cachePlaylists = v) } },
                        summary = "Playlists and albums you've opened show in full at once, then quietly check for changes",
                        icon = ImageVector.vectorResource(AppIcons.Storage),
                    )
                },
                Entry("Clear playlist cache", "playlist album cache free space") {
                    NavRow("Clear playlist cache", {
                        scope.launch {
                            withContext(Dispatchers.IO) { com.opentune.data.library.LibraryCache.clearPlaylists() }
                            playlistCacheBytes = 0
                            message = "Playlist cache cleared."
                        }
                    }, summary = if (playlistCacheBytes > 0) com.opentune.i18n.Tr.f("Using {0}", Formatter.formatShortFileSize(context, playlistCacheBytes)) else "None kept",
                        icon = ImageVector.vectorResource(AppIcons.DeleteSweep), enabled = lib.cachePlaylists)
                },
                Entry("Delete downloaded updates", "apk update installer free space") {
                    NavRow("Delete downloaded updates", {
                        scope.launch {
                            withContext(Dispatchers.IO) { Updater.deleteCached(context) }
                            updateBytes = 0
                            message = "Downloaded updates deleted."
                        }
                    }, summary = if (updateBytes > 0) com.opentune.i18n.Tr.f("Using {0}", Formatter.formatShortFileSize(context, updateBytes)) else "None kept", icon = ImageVector.vectorResource(AppIcons.DeleteSweep))
                },
                Entry("Clear image cache", "artwork") {
                    NavRow("Clear image cache", {
                        val loader = SingletonImageLoader.get(context)
                        loader.memoryCache?.clear()
                        scope.launch { withContext(Dispatchers.IO) { loader.diskCache?.clear() } }
                        message = "Image cache cleared."
                    }, summary = "Frees space used by album artwork", icon = ImageVector.vectorResource(AppIcons.DeleteSweep))
                },
            ),
        ),
        Section(
            "Your data",
            listOf(
                Entry("Replay", "stats top songs artists") {
                    NavRow("Replay", onOpenReplay, summary = "Your top songs, artists and albums", icon = ImageVector.vectorResource(AppIcons.BarChart))
                },
                Entry("Wrapped", "wrapped story year review stats recap top artists") {
                    NavRow("Wrapped", onOpenWrapped, summary = "Your listening as an animated story", icon = ImageVector.vectorResource(AppIcons.AutoAwesome))
                },
                Entry("Export data", "backup json podcasts rss") {
                    NavRow("Export data", {
                        // Looking through the history and library for feeds is too much for the main thread.
                        scope.launch {
                            if (withContext(Dispatchers.Default) { DataBackup.hasPodcasts() }) askPodcastExport = true else export(withPodcasts = false)
                        }
                    }, summary = "Settings, history, likes and playlists, and podcasts if you choose, as one JSON file", icon = ImageVector.vectorResource(AppIcons.Upload))
                },
                Entry("Import data", "restore json podcasts rss") {
                    NavRow("Import data", { importer.launchSafely(context, arrayOf("application/json")) }, summary = "Replaces the settings, history, likes and playlists on this device, and adds any podcasts in the file", icon = ImageVector.vectorResource(AppIcons.Download))
                },
                Entry("Clear listening history", "delete history") {
                    NavRow("Clear listening history", { History.clear(); com.opentune.data.history.ListenedCollections.clear(); message = "Listening history cleared." }, summary = "Removes Recents and Replay data", icon = ImageVector.vectorResource(AppIcons.DeleteSweep))
                },
            ),
        ),
        Section(
            "Your music server",
            listOfNotNull(
                Entry("Music server", "subsonic navidrome gonic airsonic jellyfin flac lossless server sign out disconnect") {
                    val connected = musicServer
                    ServiceRow(
                        ServiceKind.Server, "Music server",
                        connectedAs = connected?.let { com.opentune.i18n.Tr.f("{0} on {1}", it.user, it.url.substringAfter("://")) },
                        detail = if (connected == null) "Stream your own FLAC and hi-res files from any Subsonic server" else "Streams stored files as they are",
                        onClick = { serverDialog = true },
                        actions = listOf(
                            ServiceAction("Sign in again") { serverDialog = true },
                            ServiceAction("Disconnect", danger = true) { Subsonic.disconnect() },
                        ),
                        chevron = false,
                    )
                },
            ),
        ),
        Section(
            "Music Assistant",
            listOf(
                Entry("Music Assistant", "music assistant home assistant speakers echo cast play on token server mass") {
                    // Both are needed: a token is only for the server it was saved with.
                    val server = musicAssistantAddress?.takeIf { musicAssistantToken }
                    ServiceRow(
                        ServiceKind.MusicAssistant, "Music Assistant",
                        connectedAs = server?.let { com.opentune.i18n.Tr.f("Connected to {0}", it.substringAfter("://")) },
                        detail = if (server != null) "Its players show in Play on" else "Play on the speakers Music Assistant runs, seen by Home Assistant",
                        onClick = { musicAssistantDialog = true },
                        actions = listOf(
                            ServiceAction("Change") { musicAssistantDialog = true },
                            ServiceAction("Disconnect", danger = true) { com.opentune.cast.MaServer.forget() },
                        ),
                        chevron = false,
                    )
                },
            ),
        ),
        Section(
            "Telegram",
            listOfNotNull(
                Entry("Telegram", "telegram chats saved messages music source flac mp3 cloud library cache sign out disconnect") {
                    val ready = telegram as? com.opentune.data.telegram.TelegramState.Ready
                    ServiceRow(
                        ServiceKind.Telegram, "Telegram",
                        connectedAs = ready?.let { com.opentune.i18n.Tr.f("Connected as {0}", it.name.ifBlank { com.opentune.i18n.Tr.t("you") }) },
                        detail = when {
                            telegram == com.opentune.data.telegram.TelegramState.Unavailable -> "Not available on this device"
                            ready == null -> "Play the music in your chats, such as Saved Messages, streamed as it plays"
                            telegramLibrary.sources.isEmpty() -> "Pick the chats to play music from"
                            else -> com.opentune.i18n.Tr.f("{0} songs from {1} chats", telegramLibrary.tracks.size, telegramLibrary.sources.size)
                        },
                        onClick = onOpenTelegram,
                        enabled = telegram != com.opentune.data.telegram.TelegramState.Unavailable,
                        actions = listOf(
                            ServiceAction("Chats and cache", onClick = onOpenTelegram),
                            ServiceAction("Sync now") { com.opentune.data.telegram.Telegram.syncInBackground() },
                        ),
                    )
                },
            ),
        ),
        Section(
            "Discord",
            listOfNotNull(
                Entry("Show on Discord", "discord rich presence status listening activity profile sign out disconnect") {
                    val who = discord
                    ServiceRow(
                        ServiceKind.Discord, "Discord",
                        // While a problem stands the card isn't showing, so
                        // never claim a connection; tapping starts a fresh sign-in.
                        connectedAs = who?.takeIf { discordProblem == null }?.let { com.opentune.i18n.Tr.f("Connected as {0}", it.name) },
                        detail = when {
                            discordProblem != null -> discordProblem!!
                            who == null -> "Show the song you play on your Discord profile"
                            else -> null
                        },
                        onClick = { if (who == null || discordProblem != null) onOpenDiscord() }, chevron = false,
                        actions = listOf(ServiceAction("Disconnect", danger = true) { com.opentune.data.discord.DiscordRpc.signOut() }),
                        trailing = null,
                    )
                },
                Entry("Show listening card", "discord card show hide presence toggle") {
                    ToggleRow(
                        "Show listening card", discordOn,
                        { v -> com.opentune.data.discord.DiscordRpc.setEnabled(v) },
                        summary = when {
                            discord == null -> "Connect Discord first"
                            !discordOn -> "Off: nothing shows on your profile"
                            discordProblem != null -> "Not showing: Discord turned the sign-in away"
                            discordStatus == com.opentune.data.discord.DiscordRpc.Status.Ready -> "Showing what you play on your profile"
                            else -> "Shows what you play on your profile while music plays"
                        },
                        icon = ImageVector.vectorResource(AppIcons.PlayCircle),
                        enabled = discord != null,
                        disabledReason = "Connect Discord first",
                    )
                },
                Entry("Discord card", "discord card customize design presence template heading") {
                    SettingRow(
                        "Discord card", summary = "Design how your listening card reads",
                        icon = ImageVector.vectorResource(AppIcons.Animation), beta = true,
                        enabled = discordOn,
                        disabledReason = "Turn on Show listening card first",
                        onClick = onOpenDiscordCard,
                        trailing = {
                            com.opentune.ui.theme.Icon(
                                ImageVector.vectorResource(AppIcons.ChevronRight), null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                    )
                },
                Entry("Card preview", "discord card preview live") {
                    DiscordCardPreview()
                },
                Entry("Design your card", "discord card design preview activity name details state") {
                    DiscordCardEditor()
                },
            ),
        ),
        Section(
            "Last.fm (optional)",
            listOfNotNull(
                Entry("Last.fm scrobbling", "scrobble lastfm audioscrobbler history sign out disconnect") {
                    val who = lastFm
                    ServiceRow(
                        ServiceKind.LastFm, "Last.fm",
                        connectedAs = who?.let { com.opentune.i18n.Tr.f("Scrobbling as {0}", it.user) },
                        detail = when {
                            who == null -> "Scrobble what you play with your own Last.fm API account"
                            scrobblesWaiting > 0 -> com.opentune.i18n.Tr.f("{0} scrobbles waiting to send", scrobblesWaiting)
                            else -> "Songs count after half their length or 4 minutes"
                        },
                        onClick = { if (who == null) lastFmDialog = true },
                        actions = listOf(ServiceAction("Disconnect", danger = true) { LastFm.signOut() }),
                        chevron = false,
                    )
                },
            ),
        ),
        Section(
            "ListenBrainz (optional)",
            listOfNotNull(
                Entry("ListenBrainz", "listenbrainz scrobble history recommendations metabrainz sign out disconnect") {
                    val who = listenBrainz
                    ServiceRow(
                        ServiceKind.ListenBrainz, "ListenBrainz",
                        connectedAs = who?.let { com.opentune.i18n.Tr.f("Sending listens as {0}", it.user) },
                        detail = when {
                            who == null -> "Free, open listening history, and recommendations on Home"
                            listensWaiting > 0 -> com.opentune.i18n.Tr.f("{0} listens waiting to send", listensWaiting)
                            else -> "Recommendations from your listens show on Home"
                        },
                        onClick = { if (who == null) listenBrainzDialog = true },
                        actions = listOf(ServiceAction("Disconnect", danger = true) { ListenBrainz.signOut() }),
                        chevron = false,
                    )
                },
            ),
        ),
        Section(
            "Import",
            listOf(
                Entry("Import a playlist", "spotify youtube music import playlist album link csv exportify transfer migrate") {
                    NavRow("Import a playlist", onOpenSpotify, summary = "From a Spotify or YouTube Music link, or a CSV export", icon = ImageVector.vectorResource(AppIcons.QueueMusic))
                },
            ),
        ),
        Section(
            "Miscellaneous",
            listOf(
                Entry("Playlists in Library", "playlists library tiles list grid view rows layout show all view all") {
                    SettingRow("Playlists in Library", summary = "Tiles in a row, or a list grouped by source", icon = ImageVector.vectorResource(AppIcons.QueueMusic), below = {
                        PillSegmented(listOf(false, true), ui.playlistList, { if (it) "List" else "Tiles" }, { v -> AppSettings.updateUi { it.copy(playlistList = v) } })
                    })
                },
                Entry("Swipe songs to queue them", "gesture swipe queue play next add to queue") {
                    ToggleRow("Swipe songs to queue them", pb.swipeToQueue, { v -> AppSettings.updatePlayback { it.copy(swipeToQueue = v) } }, summary = "Swipe right to play next, left to queue last", icon = ImageVector.vectorResource(AppIcons.PlaylistPlay))
                },
                Entry("Hide volume bar", "player slider") {
                    ToggleRow("Hide volume bar", ui.hideVolumeBar, { v -> AppSettings.updateUi { it.copy(hideVolumeBar = v) } }, summary = "Removes the volume slider from the player", icon = ImageVector.vectorResource(AppIcons.VolumeOff))
                },
                Entry("Hide device volume bar", "system volume panel keys") {
                    ToggleRow("Hide device volume bar", ui.hideDeviceVolumeBar, { v -> AppSettings.updateUi { it.copy(hideDeviceVolumeBar = v) } }, summary = "Volume keys work without Android's panel", icon = ImageVector.vectorResource(AppIcons.VolumeUp), enabled = !ui.hideVolumeBar, disabledReason = "Only while the player's volume bar is shown")
                },
                Entry("Lyrics preview", "player lyrics line apple music classic theme") {
                    ToggleRow("Lyrics preview", ui.lyricsPreview, { v -> AppSettings.updateUi { it.copy(lyricsPreview = v) } },
                        summary = "Show the current lyric on the player in every theme", icon = ImageVector.vectorResource(AppIcons.Lyrics))
                },
                Entry("Comments button", "comments youtube button pill remove hide") {
                    ToggleRow("Comments button", ui.commentsButton, { v -> AppSettings.updateUi { it.copy(commentsButton = v) } }, summary = "Adds a comments button to the player's pill", icon = ImageVector.vectorResource(AppIcons.Chat))
                },
                Entry("Hide song status", "playing from") {
                    ToggleRow("Hide song status", ui.hideSongStatus, { v -> AppSettings.updateUi { it.copy(hideSongStatus = v) } }, summary = "Hides the \"Playing from\" line in the player", icon = ImageVector.vectorResource(AppIcons.VisibilityOff))
                },
                Entry("Hide output device", "output device name speaker bluetooth headphones") {
                    ToggleRow("Hide output device", ui.hideOutputDevice, { v -> AppSettings.updateUi { it.copy(hideOutputDevice = v) } }, summary = "Hides the output device's name at the bottom of the player", icon = ImageVector.vectorResource(AppIcons.VisibilityOff))
                },
            ),
        ),
        Section(
            "Advanced",
            listOf(
                Entry("What's new", "release notes changelog version highlights") {
                    NavRow("What's new", { showWhatsNew = true }, summary = com.opentune.i18n.Tr.f("Highlights and improvements in {0}", BuildConfig.VERSION_NAME), icon = ImageVector.vectorResource(AppIcons.FiberNew))
                },
                Entry("Show the welcome again", "welcome onboarding first run start intro pick artists setup") {
                    NavRow("Show the welcome again", { com.opentune.data.Welcome.showAgain() }, summary = "Pick artists, choose a look and sign in, as on the first start", icon = ImageVector.vectorResource(AppIcons.WavingHand))
                },
                Entry("Check for updates", "new version release download github") {
                    NavRow("Check for updates", {
                        // A release already found opens at once; Update still looks for a newer one first.
                        pendingUpdate?.let { update = it; return@NavRow }
                        checkingUpdates = true
                        scope.launch {
                            try {
                                when (val r = UpdateCheck.checkNow(context)) {
                                    is UpdateCheck.Result.Newer -> update = r.release
                                    UpdateCheck.Result.UpToDate -> message = com.opentune.i18n.Tr.f("You have the latest version ({0}).", BuildConfig.VERSION_NAME)
                                    UpdateCheck.Result.NoReleases -> message = "No releases are published yet. Builds are on the GitHub branch for now."
                                    is UpdateCheck.Result.Failed -> message = com.opentune.i18n.Tr.f("Couldn't check: {0}", r.reason)
                                }
                            } finally {
                                checkingUpdates = false
                            }
                        }
                    }, summary = pendingUpdate?.let { com.opentune.i18n.Tr.f("NepTune {0} is ready to install. You have {1}.", it.version, BuildConfig.VERSION_NAME) } ?: com.opentune.i18n.Tr.f("Current version: {0}", BuildConfig.VERSION_NAME), icon = ImageVector.vectorResource(AppIcons.Update), dot = pendingUpdate != null, busy = checkingUpdates)
                },
                Entry("Check for updates automatically", "update new version release auto") {
                    ToggleRow("Check for updates automatically", ui.checkForUpdates, { v -> AppSettings.updateUi { it.copy(checkForUpdates = v) }; com.opentune.data.UpdateCheck.schedule(context) }, summary = "Checks GitHub for new versions and offers updates", icon = ImageVector.vectorResource(AppIcons.Autorenew))
                },
                Entry("Get beta versions", "beta prerelease test early access update") {
                    ToggleRow("Get beta versions", ui.betaUpdates, { v -> if (v) confirmBeta = true else UpdateCheck.setBeta(context, false) }, summary = "New features early, with more bugs", icon = ImageVector.vectorResource(AppIcons.NewReleases))
                },
                Entry("Count this phone in usage numbers", "anonymous usage statistics analytics counter privacy telemetry") {
                    ToggleRow(
                        "Count this phone in usage numbers",
                        ui.countUsage,
                        { v -> AppSettings.updateUi { it.copy(countUsage = v) }; com.opentune.data.Usage.consentChanged(v) },
                        summary = "Anonymous stats only — no account or song data",
                        icon = ImageVector.vectorResource(AppIcons.Info),
                    )
                },
                Entry("NepTune community", "github discord community addons developer") { CommunityBanner() },
                Entry("Contributors", "contributors github community helpers developers") {
                    NavRow("Contributors", { contributorsOpen = true }, summary = "The people who pitch in with fixes and improvements", icon = ImageVector.vectorResource(AppIcons.People))
                },
                Entry("Support NepTune", "donate upi pay money tip support developer") {
                    NavRow("Support NepTune", { supportDialog = true }, summary = "A small thank-you helps keep NepTune going", icon = ImageVector.vectorResource(AppIcons.Favorite))
                },
                Entry("Star on GitHub", "star github rate like") {
                    NavRow("Star on GitHub", {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, com.opentune.ui.components.Support.REPO.toUri())) }
                    }, summary = "Helps other people find NepTune", icon = ImageVector.vectorResource(AppIcons.Star))
                },
                Entry("Source code", "github open source license gpl") {
                    NavRow("Source code", {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, links.github.toUri())) }
                    }, summary = links.github.removePrefix("https://").trimEnd('/') + " · GPL v3", icon = ImageVector.vectorResource(AppIcons.Code))
                },
            ) + followEntries(links, context) + listOf(
                Entry("justshivv", "github developer creator justshivv") {
                    DeveloperCard("justshivv", "https://avatars.githubusercontent.com/u/78946189?v=4", "https://github.com/justshivv")
                },
                Entry("aerluc", "github developer aerluc") {
                    DeveloperCard("aerluc", "https://avatars.githubusercontent.com/u/122277259?v=4", "https://github.com/aerluc")
                },
                Entry("Export diagnostics", "log share troubleshooting bug report") {
                    NavRow("Export diagnostics", {
                        scope.launch {
                            val log = LogExport.recent()
                            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(Intent.EXTRA_SUBJECT, com.opentune.i18n.Tr.f("NepTune {0} log", BuildConfig.VERSION_NAME))
                                .putExtra(Intent.EXTRA_TEXT, log)
                            context.startActivity(Intent.createChooser(send, "Share log"))
                        }
                    }, summary = "Share this app's recent log for troubleshooting", icon = ImageVector.vectorResource(AppIcons.BugReport))
                },
                Entry("Show stats for nerds", "codec bitrate sample rate debug") {
                    ToggleRow("Show stats for nerds", ui.statsForNerds, { v -> AppSettings.updateUi { it.copy(statsForNerds = v) } }, summary = "Codec, bitrate and sample rate under the seek bar", icon = ImageVector.vectorResource(AppIcons.Info))
                },
            ),
        ),
    )
}

/**
 * The website, the project's social accounts, a donation page and the privacy policy, as
 * the dashboard last set them: a row for each one that's set, none for the rest, so a link
 * added, changed or removed there shows here without an update.
 */
private fun followEntries(links: com.opentune.data.config.AppConfig, context: Context): List<Entry> {
    fun open(url: String) = runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
    fun shown(url: String) = url.removePrefix("https://").removePrefix("www.").trimEnd('/')
    val named = listOfNotNull(
        links.website?.let { Triple("Website", it, AppIcons.Public) },
    ) + links.socials.map { (key, url) -> Triple(SOCIAL_NAMES[key] ?: key, url, AppIcons.OpenInNew) } + listOfNotNull(
        links.donate?.let { Triple("Donate", it, AppIcons.Favorite) },
        links.privacy?.let { Triple("Privacy policy", it, AppIcons.Lock) },
    )
    return named.map { (name, url, icon) ->
        Entry(name, "follow social link $name website community") {
            NavRow(name, { open(url) }, summary = shown(url), icon = ImageVector.vectorResource(icon))
        }
    }
}

private val SOCIAL_NAMES = mapOf("x" to "X", "instagram" to "Instagram", "youtube" to "YouTube", "telegram" to "Telegram", "reddit" to "Reddit")

private fun outputSummary(context: Context, float: Boolean): String {
    val am = context.getSystemService(AudioManager::class.java)
    val rate = am?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()
    val khz = rate?.let { "%.1f kHz".format(it / 1000f) } ?: "unknown rate"
    return "AudioTrack · ${Build.MODEL} · $khz · ${if (float) "32-bit float" else "16-bit PCM"}"
}

/** A fade's length as seconds to a tenth: "0.3", "1.0", "2.5". */
private fun fadeSeconds(ms: Int): String = "%.1f".format(ms / 1000f)

private fun formatMb(mb: Int): String =if (mb >= 1024) "%.1f GB".format(mb / 1024f) else com.opentune.i18n.Tr.f("{0} MB", mb)

/** Spotify's green disc, for its rows in Account. */
/**
 * The four bit-perfect paths, each with what it does, and USB access for the direct driver.
 * A choice like any other in Settings: a sheet or a page of its own, as Choice menus says.
 * The Android-14 path shows dimmed where it isn't there; picking the direct driver stays
 * open until USB access is given, with the button to ask for it again.
 */
@Composable
private fun BitPerfectSheet(mode: com.opentune.data.settings.BitPerfectOutput, onDismiss: () -> Unit) {
    val direct by com.opentune.playback.nativeout.UsbDirect.status.collectAsState()
    val needsUsb = { o: com.opentune.data.settings.BitPerfectOutput ->
        o == com.opentune.data.settings.BitPerfectOutput.USB_DIRECT &&
                com.opentune.playback.nativeout.UsbDirect.status.value is com.opentune.playback.nativeout.UsbDirect.Status.NeedsPermission
    }
    // The phone's own DAC and jack open through AAudio, which isn't safe before Android 10 (#72).
    val aaudio = { o: com.opentune.data.settings.BitPerfectOutput ->
        o == com.opentune.data.settings.BitPerfectOutput.BUILT_IN || o == com.opentune.data.settings.BitPerfectOutput.HEADPHONE_JACK
    }
    val available = { o: com.opentune.data.settings.BitPerfectOutput ->
        (o != com.opentune.data.settings.BitPerfectOutput.USB_ANDROID || BitPerfectUsb.supported) &&
                (!aaudio(o) || android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q)
    }
    com.opentune.ui.components.ChoiceSheet(
        title = "Bit-perfect output",
        options = com.opentune.data.settings.BitPerfectOutput.entries,
        selected = mode,
        label = { o ->
            com.opentune.i18n.Tr.t(o.label) + " · " +
                    com.opentune.i18n.Tr.t(if (available(o)) o.summary else if (aaudio(o)) "Needs Android 10 or newer" else "Needs Android 14 or newer")
        },
        onSelect = { option ->
            AppSettings.updatePlayback {
                it.copy(bitPerfectOutput = option, bitPerfectUsb = option == com.opentune.data.settings.BitPerfectOutput.USB_ANDROID)
            }
            if (option == com.opentune.data.settings.BitPerfectOutput.USB_DIRECT) com.opentune.playback.nativeout.UsbDirect.requestPermission()
        },
        onDismiss = onDismiss,
        enabled = available,
        keepOpen = needsUsb,
        footer = {
            Column {
                if (mode == com.opentune.data.settings.BitPerfectOutput.USB_DIRECT && direct is com.opentune.playback.nativeout.UsbDirect.Status.NeedsPermission) {
                    androidx.compose.material3.Button(
                        onClick = { com.opentune.playback.nativeout.UsbDirect.requestPermission() },
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                    ) { Text("Allow USB access") }
                }
                Text(
                    "Sends the track to the DAC unchanged. The equalizer, loudness normalization, crossfade, Automix and playback speed are bypassed; the volume is set by the app.",
                    Modifier.padding(horizontal = 20.dp, vertical = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}

/** A card's own action, as plain centred text across the row: Sign out, Disconnect. */
@Composable
private fun CentredAction(label: String, danger: Boolean = false, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 18.dp), contentAlignment = Alignment.Center) {
        Text(label, style = MaterialTheme.typography.titleMedium, color = if (danger) MaterialTheme.colorScheme.error else Color.Unspecified)
    }
}

