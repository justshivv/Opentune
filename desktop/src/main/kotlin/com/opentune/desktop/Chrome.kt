package com.opentune.desktop

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.zIndex
import com.opentune.data.account.AccountStore
import com.opentune.data.innertube.Innertube
import com.opentune.data.innertube.InnertubeParser
import com.opentune.data.lyrics.Lyrics
import com.opentune.data.lyrics.activeIndex
import com.opentune.data.model.ArtistPage
import com.opentune.data.model.ShelfItem
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.ui.components.FocusRing
import com.opentune.ui.components.glass
import dev.chrisbanes.haze.HazeState
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How wide the sidebar is (folded to a rail of icons on a narrow window, or by hand), and the column on the right. */
internal val SIDEBAR_WIDTH = 244.dp
internal val SIDEBAR_FOLDED = 64.dp
internal val PANEL_WIDTH = 320.dp
/** How tall the player bar across the top of the page is, under the window's own title bar. */
internal val TOP_BAR_HEIGHT = 60.dp

/** How tall the sidebar's head is where it stands in for the window's title bar. */
private val CAPTION_HEIGHT = 38.dp

/** The colour that marks the page showing: the theme's own accent. */
@Composable
internal fun railAccent(): Color {
    val theme by AppSettings.theme.collectAsState()
    return Color(theme.seedColor)
}

/** Where on the window the avatar at the top bar's right end is, so the account menu can open under it. */
internal object ChromeAnchor {
    var avatar by mutableStateOf<Rect?>(null)
}

// ---- The sidebar -------------------------------------------------------------

/** How tall one row of the sidebar is, how far apart, and how far in from its sides. */
private val CHROME_ROW = 34.dp
private val CHROME_ROW_GAP = 1.dp
private val CHROME_SIDE_INSET = 10.dp
/** The corners of a row and of the pill under the page showing. */
private val CHROME_ROW_RADIUS = 8.dp

/**
 * Where each of the sidebar's rows sits on the window, so the grey pill can slide from the row
 * that was chosen to the one chosen now, and follow a playlist's row as its list scrolls.
 */
private class ChromePillTrack {
    val rows = mutableStateMapOf<Any, Rect>()
    var origin by mutableStateOf(Offset.Zero)
    /** The playlists' own scrolling list, which a pill under one of them is cut to. */
    var list by mutableStateOf<Rect?>(null)
    /** Where the pill was last drawn, for the next slide to start from. */
    var drawn: Rect? = null
}

private val sidebarPrefs = java.util.prefs.Preferences.userRoot().node("com/opentune/desktop")

/**
 * Down the left, full height, on a translucent panel (Windows' Mica where it's on, else the
 * cover-tinted backdrop through a frosted tint): NepTune's mark, the search field (what's typed
 * there drives the Search page), then Home, Explore and Library; under "Your music" (which folds away),
 * History, Liked songs, your playlists' page and Listen together; under "Playlists", every
 * playlist in a list that scrolls on its own. Settings is pinned at the foot beside the button
 * that folds the sidebar. Each row's glyph is in the accent, as a Mac's sidebar has them; the
 * page showing sits on a soft neutral pill that slides from row to row.
 *
 * Folded, it's a rail of icons: [fold] runs from 0 (open) to 1 (folded) as it goes, its drawn
 * width easing between the two while [folded], the room it takes in the window, changes in one
 * step (see DesktopApp). Every icon keeps its place, the names fade, the field turns into a
 * search button and the playlists fold away; a tooltip names each icon.
 */
@Composable
internal fun Sidebar(
    selected: Any?,
    folded: Boolean,
    fold: Float,
    haze: HazeState?,
    onFold: () -> Unit,
    query: String = "",
    onQuery: (String) -> Unit = {},
    onSearch: () -> Unit = {},
    onPick: (Any) -> Unit,
) {
    // Every playlist, as the Library lists them: yours, then the account's on YouTube Music.
    val local by Library.playlists.collectAsState()
    val account by AccountLibrary.state.collectAsState()
    val playlists = remember(local, account.playlists) { libraryPlaylists(local, account.playlists) }
    val ui by AppSettings.ui.collectAsState()
    // The names come back once the sidebar has mostly opened, and go at once when it folds.
    val names by animateFloatAsState(
        if (folded) 0f else 1f,
        when { ui.reduceAnimation -> snap(); folded -> tween(100); else -> tween(180, delayMillis = 120, easing = Timing.EaseOut) },
        label = "side names",
    )
    val drawn = lerp(SIDEBAR_WIDTH, SIDEBAR_FOLDED, fold)
    val sideEdge = Ink.hairline
    val track = remember { ChromePillTrack() }
    val field = remember { FocusRequester() }
    // "/" or Ctrl F: the cursor goes into the field at the top, while it's there to take it.
    val asked by Shortcuts.searchFocus.collectAsState()
    LaunchedEffect(asked) { if (asked > 0 && !folded) runCatching { field.requestFocus() } }
    val row = @Composable { icon: ImageVector, label: String, key: Any ->
        ChromeNavRow(icon, label, key, selected == key, folded, names, track) { onPick(key) }
    }
    Box(Modifier.width(if (folded) SIDEBAR_FOLDED else SIDEBAR_WIDTH).fillMaxHeight()) {
        Box(
            // Drawn at its easing width, which can run past the room it has while it folds; the page
            // slides along beside it rather than being laid out again on every frame. No line where it
            // meets the page: its own slightly deeper tone is the edge.
            Modifier.wrapContentWidth(Alignment.Start, unbounded = true).width(drawn).fillMaxHeight()
                .chromeSidebarSurface(haze)
                // A hairline where the panel meets the page, as a Mac's sidebar has.
                .drawBehind { drawRect(sideEdge, Offset(size.width - 1.dp.toPx(), 0f), Size(1.dp.toPx(), size.height)) }
                .onGloballyPositioned { track.origin = it.positionInWindow() }
                .semantics { contentDescription = "Main" },
        ) {
            ChromePill(track, selected, ui.reduceAnimation)
            Column(Modifier.fillMaxSize().padding(top = DesktopWindow.topInset)) {
                // Where the app draws the window's title bar, the sidebar's head is it: the window's
                // buttons, and room to take hold of the window by.
                if (DesktopWindow.drawsFrame) {
                    Box(Modifier.fillMaxWidth().height(CAPTION_HEIGHT)) {
                        Box(Modifier.matchParentSize().windowDrag())
                        WindowButtons(Modifier.align(if (folded) Alignment.Center else Alignment.CenterStart).padding(start = if (folded) 0.dp else 16.dp))
                    }
                } else {
                    Box(Modifier.fillMaxWidth().height(12.dp).windowDrag())
                }
                // NepTune's mark and name, which go Home; folded, the mark alone in the middle of the rail.
                ChromeWordmark(folded, fold, names) { onPick(Tab.HOME) }
                ChromeSearchField(
                    query, onQuery, onSearch, folded, fold, names, field,
                    Modifier.padding(horizontal = CHROME_SIDE_INSET),
                    onOpen = { onPick(Tab.SEARCH) },
                )
                Spacer(Modifier.height(12.dp))
                Column(Modifier.padding(horizontal = CHROME_SIDE_INSET).selectableGroup(), verticalArrangement = Arrangement.spacedBy(CHROME_ROW_GAP)) {
                    row(Glyph.Home, "Home", Tab.HOME)
                    row(Glyph.Grid, "Explore", Tab.NEW)
                    row(Glyph.Library, "Library", Tab.LIBRARY)
                }
                var musicHidden by remember { mutableStateOf(sidebarPrefs.getBoolean("yourMusicHidden", false)) }
                Box(Modifier.fillMaxWidth()) {
                    ChromeGroupLabel("Your music", names, fold)
                    if (!folded) Box(Modifier.align(Alignment.BottomEnd).padding(end = CHROME_SIDE_INSET)) {
                        HoverIcon(
                            if (musicHidden) Glyph.ChevronRight else Glyph.ChevronDown, if (musicHidden) "Show Your music" else "Hide Your music",
                            size = 28.dp, iconSize = 15.dp, shape = RoundedCornerShape(6.dp),
                        ) {
                            musicHidden = !musicHidden
                            sidebarPrefs.putBoolean("yourMusicHidden", musicHidden)
                        }
                    }
                }
                // The rail has no heading to show them again from, so it keeps them.
                if (folded || !musicHidden) Column(Modifier.padding(horizontal = CHROME_SIDE_INSET).selectableGroup(), verticalArrangement = Arrangement.spacedBy(CHROME_ROW_GAP)) {
                    row(Glyph.History, "History", Shelf.RECENT)
                    row(Glyph.Heart, "Liked songs", Shelf.LIKED)
                    row(if (playlists.isEmpty()) Glyph.Add else Glyph.PlayList, if (playlists.isEmpty()) "New playlist" else "Playlists", Shelf.PLAYLISTS)
                    row(Glyph.People, "Listen together", Tab.TOGETHER)
                }
                if (playlists.isNotEmpty()) ChromeGroupLabel("Playlists", names, fold, Modifier.graphicsLayer { alpha = 1f - fold })
                // Each playlist has the same glyph, so the folded rail leaves them out.
                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth().selectableGroup().onGloballyPositioned { track.list = it.boundsInWindow() },
                    contentPadding = PaddingValues(horizontal = CHROME_SIDE_INSET, vertical = 2.dp),
                ) {
                    items(playlists, key = { it.key }) { p ->
                        if (fold < 1f) Box(
                            Modifier.fillMaxWidth().height(lerp(CHROME_ROW + CHROME_ROW_GAP, 0.dp, fold)).clipToBounds().graphicsLayer { alpha = 1f - fold },
                        ) {
                            ChromeNavRow(
                                Glyph.Queue, p.title, p.key, selected == p.key, folded, names, track, iconSize = 16.dp,
                            ) {
                                when (p) {
                                    is LibPlaylist.Local -> onPick(p.key)
                                    // The account's opens as its page on YouTube Music.
                                    is LibPlaylist.OnAccount -> onPick(p.item)
                                }
                            }
                        }
                    }
                }
                // Settings, always in reach, and the button that folds the sidebar.
                if (!folded) {
                    Row(
                        Modifier.fillMaxWidth()
                            .drawBehind { drawRect(sideEdge, Offset(CHROME_SIDE_INSET.toPx(), 0f), Size(size.width - CHROME_SIDE_INSET.toPx() * 2, 1.dp.toPx())) }
                            .padding(horizontal = CHROME_SIDE_INSET, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.weight(1f)) { row(Glyph.Settings, "Settings", Tab.SETTINGS) }
                        Spacer(Modifier.width(4.dp))
                        ChromeTip("Collapse sidebar") {
                            HoverIcon(
                                Glyph.SidebarClose, "Collapse sidebar", size = CHROME_ROW, iconSize = 17.dp, shape = RoundedCornerShape(CHROME_ROW_RADIUS),
                                modifier = Modifier.graphicsLayer { alpha = names }, onClick = onFold,
                            )
                        }
                    }
                } else {
                    Column(Modifier.fillMaxWidth().padding(horizontal = CHROME_SIDE_INSET, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(CHROME_ROW_GAP)) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            ChromeTip("Expand sidebar") {
                                HoverIcon(Glyph.SidebarOpen, "Expand sidebar", size = CHROME_ROW, iconSize = 17.dp, shape = RoundedCornerShape(CHROME_ROW_RADIUS), onClick = onFold)
                            }
                        }
                        row(Glyph.Settings, "Settings", Tab.SETTINGS)
                    }
                }
            }
        }
    }
}

/**
 * A group's name over its rows, small and quiet in sentence case, with room above it: the
 * groups read as groups without lines between them. Folded, the name fades and its room shrinks
 * to a short gap between the icons.
 */
@Composable
private fun ChromeGroupLabel(label: String, names: Float, fold: Float, modifier: Modifier = Modifier) {
    Box(
        modifier.fillMaxWidth().height(lerp(36.dp, 12.dp, fold)).padding(start = CHROME_SIDE_INSET + 10.dp, end = CHROME_SIDE_INSET, bottom = 5.dp),
        contentAlignment = Alignment.BottomStart,
    ) {
        Text(
            label, maxLines = 1, softWrap = false, color = Ink.secondary,
            style = Type.subhead.copy(fontWeight = FontWeight(maxOf(600, Type.subhead.fontWeight?.weight ?: 600))),
            modifier = Modifier.graphicsLayer { alpha = names }.semantics { heading() },
        )
    }
}

/** NepTune's mark and name at the top of the sidebar; it goes Home. Folded, the mark alone, centred in the rail. */
@Composable
private fun ChromeWordmark(folded: Boolean, fold: Float, names: Float, onHome: () -> Unit) {
    val hover = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(CHROME_ROW_RADIUS)
    Box(Modifier.fillMaxWidth().height(44.dp).padding(horizontal = CHROME_SIDE_INSET), contentAlignment = Alignment.CenterStart) {
        Row(
            Modifier.height(36.dp).pressGive(hover).clip(shape).hoverable(hover)
                .clickable(interactionSource = hover, indication = FocusRing(shape), role = Role.Button, onClick = onHome)
                .semantics { contentDescription = "NepTune, Home" }
                .padding(start = lerp(8.dp, 9.dp, fold), end = if (folded) 9.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(24.dp).clip(RoundedCornerShape(7.dp)).background(railAccent()), contentAlignment = Alignment.Center) {
                LogoMark(16.dp, inkOn(railAccent()))
            }
            if (!folded) Text(
                "NepTune", maxLines = 1, softWrap = false, color = MaterialTheme.colorScheme.onSurface,
                style = Type.title3,
                modifier = Modifier.padding(start = 9.dp).graphicsLayer { alpha = names },
            )
        }
    }
}

/**
 * The pill under the page showing, a soft neutral fill. Picking another row slides it there over 240ms, its
 * height and width easing too; with nothing in the sidebar showing (an album opened), it fades.
 * Under a playlist, it's cut to the playlists' list, so it scrolls out of sight with its row.
 */
@Composable
private fun ChromePill(track: ChromePillTrack, selected: Any?, still: Boolean) {
    val fill = selectedFill()
    val present = selected != null && track.rows[selected] != null
    val shown by animateFloatAsState(if (present) 1f else 0f, tween(if (still) 0 else 160), label = "pill shown")
    // Where this slide starts, read as the choice changes, so the first frame of it is already right.
    val from = remember(selected) { track.drawn.takeIf { shown > 0.05f } }
    val move = remember(selected) { Animatable(if (from == null || still) 1f else 0f) }
    LaunchedEffect(selected) { move.animateTo(1f, tween(Timing.PANEL, easing = Timing.EaseOut)) }
    Box(
        Modifier.fillMaxSize().drawBehind {
            val target = selected?.let { track.rows[it] }
            val t = move.value
            val start = from
            val rect = when {
                target == null -> track.drawn
                start == null || t >= 1f -> target
                else -> androidx.compose.ui.geometry.lerp(start, target, t)
            } ?: return@drawBehind
            track.drawn = rect
            val local = rect.translate(-track.origin)
            val r = CornerRadius(CHROME_ROW_RADIUS.toPx())
            val ink = fill.copy(alpha = fill.alpha * shown)
            val cut = track.list?.takeIf { selected is PlaylistKey || selected is AccountPlaylistKey }?.translate(-track.origin)
            if (cut != null) clipRect(cut.left, cut.top, cut.right, cut.bottom) { drawRoundRect(ink, local.topLeft, local.size, r) }
            else drawRoundRect(ink, local.topLeft, local.size, r)
        },
    )
}

/**
 * One row of the sidebar: 34dp, an 18dp glyph in the accent and the name in the body size,
 * 10dp in from the pill's edges. The one showing is on the pill (drawn by [ChromePill]) in the
 * full ink; the others a shade softer, with a faint fill under the pointer and the keyboard's
 * ring when focused.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChromeNavRow(
    icon: ImageVector,
    label: String,
    key: Any,
    selected: Boolean,
    folded: Boolean,
    names: Float,
    track: ChromePillTrack,
    iconSize: Dp = 18.dp,
    onClick: () -> Unit,
) {
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val ink by animateColorAsState(if (selected || hovered) MaterialTheme.colorScheme.onSurface else ChromeInk.idle(), tween(Timing.HOVER), label = "side ink")
    val wash by animateColorAsState(if (hovered && !selected) Ink.hover else Ink.hover.copy(alpha = 0f), tween(if (hovered) 60 else Timing.CONTROL), label = "side wash")
    val glyphInk = keyColour()
    DisposableEffect(key) { onDispose { track.rows.remove(key) } }
    val shape = RoundedCornerShape(CHROME_ROW_RADIUS)
    val body = @Composable {
        Row(
            Modifier.fillMaxWidth().height(CHROME_ROW)
                .onGloballyPositioned { track.rows[key] = Rect(it.positionInWindow(), it.size.toSize()) }
                .clip(shape).background(wash)
                .hoverable(hover)
                .selectable(selected, interactionSource = hover, indication = FocusRing(shape), role = Role.Tab, onClick = onClick)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = glyphInk, modifier = Modifier.size(iconSize))
            }
            Spacer(Modifier.width(10.dp))
            // Folded, the name only fades: it stays for screen readers, and the tooltip names the icon.
            Text(
                label, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis, color = ink,
                style = if (selected) Type.bodyEmph else Type.body,
                modifier = Modifier.graphicsLayer { alpha = names },
            )
        }
    }
    if (!folded) body() else TooltipArea(
        tooltip = { Tooltip(label) },
        delayMillis = 450,
        tooltipPlacement = TooltipPlacement.ComponentRect(Alignment.CenterEnd, Alignment.CenterEnd, DpOffset(8.dp, 0.dp)),
    ) { body() }
}

/** [content] with a tooltip naming it, under it after a short wait: for the bars' bare icons. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChromeTip(label: String, content: @Composable () -> Unit) {
    TooltipArea(
        tooltip = { Tooltip(label) },
        delayMillis = 600,
        tooltipPlacement = TooltipPlacement.ComponentRect(Alignment.BottomCenter, Alignment.BottomCenter, DpOffset(0.dp, 6.dp)),
    ) { content() }
}

/**
 * The search field at the top of the sidebar: 32dp, 8dp corners on a faint fill, the magnifier
 * and "Search", ringed in the accent while it has the keyboard. Typing opens the Search page and
 * drives it; Enter searches; Escape clears it. Folded to the rail, it's a button that opens the
 * Search page.
 */
@Composable
private fun ChromeSearchField(
    query: String,
    onQuery: (String) -> Unit,
    onSearch: () -> Unit,
    folded: Boolean,
    fold: Float,
    names: Float,
    focus: FocusRequester,
    modifier: Modifier,
    onOpen: () -> Unit,
) {
    val ink = MaterialTheme.colorScheme.onSurface
    val muted = ChromeInk.secondary()
    val shape = RoundedCornerShape(CHROME_ROW_RADIUS)
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    val base = Ink.control
    val fill by animateColorAsState(if (hovered && !focused) Ink.controlHover else base, tween(Timing.HOVER), label = "field fill")
    val key = keyColour()
    val ring by animateColorAsState(key.copy(alpha = if (focused) 0.75f else 0f), tween(Timing.HOVER), label = "field ring")
    Row(
        modifier.fillMaxWidth().height(32.dp).clip(shape).background(fill).border(1.5.dp, ring, shape).hoverable(hover)
            .then(
                if (folded) Modifier.clickable(interactionSource = hover, indication = FocusRing(shape), role = Role.Button, onClick = onOpen)
                    .semantics { contentDescription = "Search" }
                else Modifier,
            )
            .padding(start = lerp(10.dp, 13.dp, fold), end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Glyph.Search, null, tint = if (focused) ink else muted, modifier = Modifier.size(15.dp))
        if (folded) return@Row
        Box(Modifier.weight(1f).padding(start = 8.dp).graphicsLayer { alpha = names }, contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) Text("Search", color = muted, maxLines = 1, style = Type.body)
            BasicTextField(
                query, onQuery, singleLine = true,
                textStyle = Type.body.copy(color = ink),
                cursorBrush = SolidColor(ink),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSearch() }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus).onFocusChanged { focused = it.isFocused }
                    .semantics { contentDescription = "Search" }
                    .onPreviewKeyEvent { e ->
                        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (e.key) {
                            Key.Enter, Key.NumPadEnter -> { onSearch(); true }
                            Key.Escape -> if (query.isNotEmpty()) { onQuery(""); true } else false
                            else -> false
                        }
                    },
            )
        }
        if (query.isNotEmpty()) HoverIcon(Glyph.Close, "Clear search", size = 24.dp, iconSize = 13.dp, shape = RoundedCornerShape(6.dp)) { onQuery("") }
    }
}

// ---- The player bar ----------------------------------------------------------

/**
 * Across the top of the page, 60dp, frosted over what scrolls under it: back and forward, then
 * the transport, its play button the one solid thing on the bar, previous and next a step
 * quieter and shuffle and repeat quieter still; the song in the middle in a rounded box (its
 * cover inset at the left, the names centred, a thin line along its foot that thickens under the
 * pointer and seeks; click it for the full player); then the speaker and a slim volume slider,
 * where the sound goes, the lyrics, Up next and your account's picture, which opens the account
 * menu. As the bar narrows, the slider goes first, then shuffle, repeat and forward, then the
 * output button, so the song keeps its room. Every bare icon names itself in a tooltip.
 */
@Composable
internal fun TopBar(
    song: Song?,
    canGoBack: Boolean,
    onBack: () -> Unit,
    panel: SidePanel?,
    onPanel: (SidePanel) -> Unit,
    onOpenPlayer: () -> Unit,
    modifier: Modifier = Modifier,
    /** Whether the window has room for the column beside the page; without it, lyrics open the player and Up next its page. */
    panelRoom: Boolean = true,
    onQueuePage: () -> Unit = {},
    onAccount: () -> Unit = {},
    accountOpen: Boolean = false,
    canGoForward: Boolean = false,
    onForward: () -> Unit = {},
) {
    val playing by Player.playing.collectAsState()
    val loading by Player.loading.collectAsState()
    val shuffled by Player.shuffled.collectAsState()
    val repeat by Player.repeat.collectAsState()
    val has = song != null
    val frost = MaterialTheme.colorScheme.background.copy(alpha = 0.8f)
    BoxWithConstraints(modifier.fillMaxWidth().height(TOP_BAR_HEIGHT + DesktopWindow.topInset)) {
        // Frosted over the page sliding under it; solid with blur turned off. Drawn a hair past the
        // bar's top and sides, so the glass's hairline shows only along its foot, where the page meets it.
        Box(
            Modifier.matchParentSize().layout { measurable, constraints ->
                val over = 1.dp.roundToPx()
                val glass = measurable.measure(
                    constraints.copy(minWidth = constraints.maxWidth + 2 * over, maxWidth = constraints.maxWidth + 2 * over, minHeight = constraints.maxHeight + over, maxHeight = constraints.maxHeight + over),
                )
                layout(constraints.maxWidth, constraints.maxHeight) { glass.place(-over, -over) }
            }.glass(RectangleShape, frost),
        )
        val slider = maxWidth >= 1120.dp
        val full = maxWidth >= 860.dp
        val roomy = maxWidth >= 680.dp
        // On the narrowest window the speaker and lyrics step aside too (the full player has both).
        val tight = maxWidth < 560.dp
        // Its empty parts move the window, where the app draws the title bar.
        Box(Modifier.matchParentSize().windowDrag())
        Row(
            Modifier.fillMaxSize().padding(top = DesktopWindow.topInset).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Back and forward stand apart from the music's own controls.
            ChromeBarIcon(Glyph.ChevronLeft, "Back", enabled = canGoBack, iconSize = 18.dp, onClick = onBack)
            if (full) ChromeBarIcon(Glyph.ChevronRight, "Forward", enabled = canGoForward, iconSize = 18.dp, onClick = onForward)
            Spacer(Modifier.width(if (roomy) 16.dp else 6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CHROME_ICON_GAP)) {
                if (full) ChromeBarIcon(Glyph.Shuffle, if (shuffled) "Shuffle on" else "Shuffle", enabled = has, lit = shuffled, iconSize = 16.dp, quiet = true, onClick = Player::toggleShuffle)
                ChromeBarIcon(Glyph.Previous, "Previous", enabled = has, iconSize = 18.dp, onClick = Player::previous)
                ChromePlayButton(playing, loading, has)
                ChromeBarIcon(Glyph.Next, "Next", enabled = has, iconSize = 18.dp, onClick = Player::next)
                if (full) ChromeBarIcon(
                    if (repeat == Player.Repeat.ONE) Glyph.RepeatOne else Glyph.Repeat,
                    when (repeat) { Player.Repeat.OFF -> "Repeat off"; Player.Repeat.ALL -> "Repeat all"; Player.Repeat.ONE -> "Repeat this song" },
                    enabled = has, lit = repeat != Player.Repeat.OFF, iconSize = 16.dp, quiet = true, onClick = Player::cycleRepeat,
                )
            }
            // The song, centred in what's left between the controls either side.
            Box(Modifier.weight(1f).padding(horizontal = if (full) 20.dp else 10.dp), contentAlignment = Alignment.Center) {
                ChromeLcd(song, onOpenPlayer, Modifier.widthIn(max = 640.dp).fillMaxWidth())
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CHROME_ICON_GAP)) {
                // In a Listen together room: who's in, and the way to the room.
                RoomChip { Shortcuts.ask(Shortcuts.Command.TOGETHER) }
                if (!tight) Row(verticalAlignment = Alignment.CenterVertically) {
                    ChromeSpeaker()
                    if (slider) ChromeVolumeSlider(Modifier.padding(start = 2.dp, end = 6.dp).width(92.dp))
                }
                if (roomy) ChromeOutputButton()
                // The mini player (MiniWindow): a small window over the others; lit while it's open.
                if (!tight) ChromeBarIcon(MiniPlayerIcon, "Mini player", lit = MiniWindow.open.collectAsState().value, onClick = MiniWindow::toggle)
                if (!tight) ChromeBarIcon(Glyph.Lyrics, "Lyrics", enabled = has, lit = panel == SidePanel.LYRICS) {
                    if (panelRoom) onPanel(SidePanel.LYRICS) else onOpenPlayer()
                }
                ChromeBarIcon(Glyph.List, "Up next", lit = panel == SidePanel.QUEUE) {
                    if (panelRoom && has) onPanel(SidePanel.QUEUE) else onQueuePage()
                }
                Spacer(Modifier.width(6.dp))
                ChromeAvatar(accountOpen, onAccount)
            }
        }
    }
}

/** How far apart the bar's buttons are: 34dp targets with 2dp between, so 18dp glyphs stand about 18dp apart. */
private val CHROME_ICON_GAP = 2.dp

/** Every button on the bar is this size, its glyph 18dp (16 for the quieter switches), so they line up and are as easy to hit. */
private val CHROME_HIT = 34.dp

/** The play button, larger than the rest: the one thing the bar is for. */
private val CHROME_PLAY = 40.dp

/**
 * Play and pause, the one solid thing on the bar: a 40dp disc in the page's ink with the page's
 * colour on it, a touch lighter under the pointer, giving a little when pressed; a spinner while
 * loading.
 */
@Composable
private fun ChromePlayButton(playing: Boolean, loading: Boolean, enabled: Boolean) {
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val ink = MaterialTheme.colorScheme.onSurface
    val page = MaterialTheme.colorScheme.background
    val fill by animateColorAsState(
        when { !enabled -> ink.copy(alpha = 0.18f); hovered -> androidx.compose.ui.graphics.lerp(ink, page, 0.12f); else -> ink },
        tween(Timing.HOVER), label = "play fill",
    )
    Box(
        Modifier.size(CHROME_PLAY).pressGive(hover, enabled).clip(CircleShape).background(fill).hoverable(hover)
            .clickable(enabled = enabled, interactionSource = hover, indication = FocusRing(CircleShape), role = Role.Button, onClick = Player::toggle)
            .semantics { contentDescription = if (playing) "Pause" else "Play" },
        contentAlignment = Alignment.Center,
    ) {
        if (loading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = page)
        // The play triangle sits a hair right of centre, so it looks centred in the disc.
        else Icon(
            if (playing) Glyph.Pause else Glyph.Play, null, tint = if (enabled) page else ink.copy(alpha = 0.4f),
            modifier = Modifier.padding(start = if (playing) 0.dp else 2.dp).size(17.dp),
        )
    }
}

/**
 * A plain icon on the bar: a soft ink that turns to the full ink under the pointer with a faint
 * disc coming up behind it, giving a little when pressed; [quiet] ones (shuffle, repeat) start
 * greyer. A switch that's on is in the key colour on a faint disc of it; one that can't be used
 * is faded. A tooltip names it.
 */
@Composable
private fun ChromeBarButton(label: String, enabled: Boolean = true, lit: Boolean = false, quiet: Boolean = false, onClick: () -> Unit, content: @Composable (Color) -> Unit) {
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val key = keyColour()
    val ink by animateColorAsState(
        when {
            !enabled -> Ink.tertiary.copy(alpha = Ink.tertiary.alpha * 0.7f)
            lit -> key
            hovered -> MaterialTheme.colorScheme.onSurface
            quiet -> Ink.secondary
            else -> ChromeInk.idle()
        },
        tween(Timing.HOVER), label = "bar ink",
    )
    val wash by animateColorAsState(
        when {
            lit && enabled -> key.copy(alpha = if (hovered) 0.2f else 0.13f)
            hovered && enabled -> Ink.controlHover
            else -> Color.Transparent
        },
        tween(Timing.HOVER), label = "bar wash",
    )
    ChromeTip(label) {
        Box(
            Modifier.size(CHROME_HIT).pressGive(hover, enabled).clip(CircleShape).background(wash).hoverable(hover)
                .clickable(enabled = enabled, interactionSource = hover, indication = FocusRing(CircleShape), role = Role.Button, onClick = onClick)
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) { content(ink) }
    }
}

@Composable
private fun ChromeBarIcon(icon: ImageVector, label: String, enabled: Boolean = true, lit: Boolean = false, iconSize: Dp = 18.dp, quiet: Boolean = false, onClick: () -> Unit) =
    ChromeBarButton(label, enabled, lit, quiet, onClick) { ink -> Icon(icon, null, tint = ink, modifier = Modifier.size(iconSize)) }

/** The speaker: mutes on click, and the wheel over it turns the music up or down. */
@Composable
private fun ChromeSpeaker() {
    val volume by Player.volume.collectAsState()
    var before by remember { mutableStateOf(0.8) }
    val icon = when {
        volume <= 0.0 -> Glyph.VolumeOff
        volume < 0.35 -> Glyph.VolumeMute
        volume < 0.7 -> Glyph.VolumeLow
        else -> Glyph.VolumeHigh
    }
    Box(Modifier.volumeWheel()) {
        ChromeBarIcon(icon, if (volume <= 0.0) "Unmute" else "Mute") {
            if (volume > 0.0) { before = volume; Player.setVolume(0.0) } else Player.setVolume(before.takeIf { it > 0 } ?: 0.8)
        }
    }
}

/**
 * A slim volume slider, 100dp: a 3dp track filled to the level, its knob showing under the
 * pointer or while dragged. Click or drag along it; the wheel and, once it has the keyboard,
 * the arrow keys move it too.
 */
@Composable
private fun ChromeVolumeSlider(modifier: Modifier = Modifier) {
    val volume by Player.volume.collectAsState()
    var width by remember { mutableFloatStateOf(1f) }
    var dragging by remember { mutableStateOf(false) }
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val focused by hover.collectIsFocusedAsState()
    val knob by animateFloatAsState(if (hovered || dragging || focused) 1f else 0f, tween(150), label = "volume knob")
    val ink = MaterialTheme.colorScheme.onSurface
    val track = ink.copy(alpha = 0.16f)
    val key = keyColour()
    fun set(x: Float) = Player.setVolume((x / width).coerceIn(0f, 1f).toDouble())
    Box(
        modifier.height(24.dp).hoverable(hover).volumeWheel()
            .onSizeChanged { width = it.width.toFloat().coerceAtLeast(1f) }
            .pointerInput(Unit) { detectTapGestures { set(it.x) } }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(onDragStart = { dragging = true; set(it.x) }, onDragEnd = { dragging = false }, onDragCancel = { dragging = false }) { change, _ -> set(change.position.x) }
            }
            .semantics {
                contentDescription = "Volume"
                progressBarRangeInfo = ProgressBarRangeInfo(volume.toFloat(), 0f..1f)
                setProgress { Player.setVolume(it.coerceIn(0f, 1f).toDouble()); true }
            }
            .focusable(interactionSource = hover)
            .onKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (e.key) {
                    Key.DirectionRight, Key.DirectionUp -> { Player.setVolume(Player.volume.value + 0.05); true }
                    Key.DirectionLeft, Key.DirectionDown -> { Player.setVolume(Player.volume.value - 0.05); true }
                    else -> false
                }
            }
            .drawBehind {
                val h = 3.dp.toPx()
                val y = (size.height - h) / 2
                val x = size.width * volume.toFloat().coerceIn(0f, 1f)
                drawRoundRect(track, Offset(0f, y), Size(size.width, h), CornerRadius(h / 2))
                drawRoundRect(if (knob > 0.5f) key else ink.copy(alpha = 0.85f), Offset(0f, y), Size(x, h), CornerRadius(h / 2))
                if (knob > 0f) {
                    val r = 6.dp.toPx() * knob
                    val at = Offset(x.coerceIn(r, size.width - r), size.height / 2)
                    drawCircle(Color.Black.copy(alpha = 0.3f * knob), r + 1.dp.toPx(), at)
                    drawCircle(Color.White, r, at)
                }
            },
    )
}

/** Where the sound goes, from a menu under the headphones: the system's default, or one of this computer's outputs. */
@Composable
private fun ChromeOutputButton() {
    var open by remember { mutableStateOf(false) }
    val selected by AudioDevices.selected.collectAsState()
    var devices by remember { mutableStateOf(emptyList<AudioDevices.Device>()) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    Box {
        ChromeBarIcon(Glyph.Headphones, "Play on") { open = true; scope.launch { devices = AudioDevices.read() } }
        if (open) WebMenu(MenuAnchor.BelowEnd, { open = false }, "Play on") {
            WebMenuHeader("Play on")
            WebMenuItem("The system's default", checked = selected.isBlank()) { AudioDevices.select("") }
            devices.filter { it.name.isNotBlank() }.forEach { d ->
                WebMenuItem(d.name, checked = selected == d.name) { AudioDevices.select(d.name) }
            }
        }
    }
}

/** Your account's picture at the bar's right end, 32dp and round; it opens the account menu. */
@Composable
private fun ChromeAvatar(open: Boolean, onClick: () -> Unit) {
    val account by AccountStore.account.collectAsState()
    val signedIn by AccountStore.signedIn.collectAsState()
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val ring by animateColorAsState(MaterialTheme.colorScheme.onSurface.copy(alpha = if (open) 0.7f else if (hovered) 0.35f else 0f), tween(150), label = "avatar ring")
    Box(
        Modifier.size(32.dp)
            .onGloballyPositioned { ChromeAnchor.avatar = Rect(it.positionInWindow(), it.size.toSize()) }
            .pressGive(hover).clip(CircleShape).border(1.5.dp, ring, CircleShape).hoverable(hover)
            .clickable(interactionSource = hover, indication = FocusRing(CircleShape), role = Role.Button, onClickLabel = "Open the account menu", onClick = onClick)
            .semantics { contentDescription = if (signedIn) "Account, ${account?.name.orEmpty()}" else "Account" },
        contentAlignment = Alignment.Center,
    ) { ChromeAccountPicture(account?.thumbnailUrl, account?.name, 28.dp) }
}

/** An account's picture, round; its initial on the key colour when it has none, or a person without an account. */
@Composable
internal fun ChromeAccountPicture(url: String?, name: String?, size: Dp) {
    when {
        url != null -> Cover(url, size, CircleShape)
        !name.isNullOrBlank() -> Box(Modifier.size(size).clip(CircleShape).background(keyColour().copy(alpha = 0.3f)), contentAlignment = Alignment.Center) {
            Text(name.trim().take(1).uppercase(), style = Type.custom(size.value * 0.45f, size.value * 0.55f, 600))
        }
        else -> Box(Modifier.size(size).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
            Icon(Glyph.Person, null, tint = ChromeInk.idle(), modifier = Modifier.size(size * 0.6f))
        }
    }
}

/** The now-playing pill: how tall, how round, and how far its cover sits in from its edges. */
private val LCD_HEIGHT = 46.dp
private val LCD_RADIUS = 10.dp
private val LCD_INSET = 5.dp

/**
 * The song in the middle of the bar: a box up to 640dp wide and 46dp tall with 10dp corners on a
 * faint fill with a hairline rim. Playing, the cover sits inset at its left with its own rounded
 * corners (dimmed under the pointer, with the sign that it opens the full player), the title over
 * the artist centred in the rest, and a slim rounded line along its foot that seeks; with the
 * pointer on the line the names soften and the time gone and the time left show at its ends. A
 * heart comes up at the right end under the pointer, and stays on a liked song. Idle, a music
 * note in the middle.
 */
@Composable
private fun ChromeLcd(song: Song?, onOpenPlayer: () -> Unit, modifier: Modifier) {
    val shape = RoundedCornerShape(LCD_RADIUS)
    val error by Player.error.collectAsState()
    val loading by Player.loading.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val liked by LikedSongs.ids.collectAsState()
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val onLine = remember { MutableInteractionSource() }
    val lineHovered by onLine.collectIsHoveredAsState()
    var scrub by remember { mutableStateOf<Float?>(null) }
    val base = ChromeInk.lcd()
    val fill by animateColorAsState(if (hovered && song != null) Ink.controlHover else base, tween(Timing.HOVER), label = "lcd fill")
    BoxWithConstraints(
        modifier.height(LCD_HEIGHT).clip(shape).background(fill).border(0.75.dp, glassEdge(), shape)
            .hoverable(hover)
            .clickable(enabled = song != null, interactionSource = hover, indication = FocusRing(shape), role = Role.Button, onClickLabel = "Open the player", onClick = onOpenPlayer)
            .semantics { contentDescription = song?.let { "${it.title}, ${it.artist}" } ?: "Nothing playing" },
    ) {
        if (song == null) {
            Icon(Glyph.Music, null, tint = Ink.tertiary, modifier = Modifier.align(Alignment.Center).size(18.dp))
            return@BoxWithConstraints
        }
        val progress = rememberProgress(song)
        val timed = lineHovered || scrub != null
        val soften by animateFloatAsState(if (timed) 1f else 0f, tween(150), label = "names soften")
        val dim by animateFloatAsState(if (hovered) 1f else 0f, tween(200), label = "cover dim")
        val isLiked = song.videoId in liked
        // A small box keeps its names, without the room either side for the heart.
        val roomy = maxWidth >= 300.dp
        // Too small a box for its names keeps its cover alone, with the line under it.
        val namesFit = maxWidth >= 150.dp
        val heart by animateFloatAsState(if (roomy && (hovered || isLiked)) 1f else 0f, tween(150), label = "lcd heart")
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.padding(start = LCD_INSET).size(LCD_HEIGHT - LCD_INSET * 2).clip(RoundedCornerShape(LCD_RADIUS - LCD_INSET))) {
                AnimatedContent(song.thumbnailUrl, transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(160)) }, label = "bar cover") { url ->
                    Artwork(url, Modifier.fillMaxSize(), RectangleShape)
                }
                Box(
                    Modifier.matchParentSize().graphicsLayer { alpha = dim }.background(Color.Black.copy(alpha = 0.5f)),
                    contentAlignment = Alignment.Center,
                ) { Icon(Glyph.Expand, null, tint = Color.White, modifier = Modifier.size(14.dp)) }
            }
            // A new song's names come in with a short fade and a rise of a few pixels.
            val rise = with(LocalDensity.current) { 6.dp.toPx() }.toInt()
            if (namesFit) AnimatedContent(
                song.videoId,
                transitionSpec = {
                    if (ui.reduceAnimation) fadeIn(tween(120)) togetherWith fadeOut(tween(90))
                    else (fadeIn(tween(Timing.PAGE, easing = Timing.EaseOut)) + slideInVertically(tween(Timing.PAGE, easing = Timing.EaseOut)) { rise }) togetherWith fadeOut(tween(100))
                },
                contentAlignment = Alignment.Center,
                label = "bar names",
                modifier = Modifier.weight(1f).padding(start = if (roomy) 40.dp else 8.dp, end = if (roomy) 40.dp else 8.dp, bottom = 3.dp)
                    .graphicsLayer { alpha = 1f - 0.7f * soften }
                    .then(if (ui.reduceBlur) Modifier else Modifier.blur((3f * soften).dp)),
            ) { _ ->
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        song.title.ifBlank { if (loading) "Loading…" else "" }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurface, style = Type.calloutEmph,
                    )
                    val problem = error
                    if (problem != null) {
                        // What went wrong, and the two ways on: try again, or move to the next song.
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(problem, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.error, style = Type.subhead, modifier = Modifier.weight(1f, fill = false))
                            LcdLink("Try again", Player::toggle)
                            LcdLink("Skip", Player::next)
                        }
                    } else {
                        Text(
                            song.artist.ifBlank { if (loading) "Loading…" else "" }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = Ink.secondary, style = Type.subhead,
                        )
                    }
                }
            }
        }
        if (heart > 0f) {
            Box(Modifier.align(Alignment.CenterEnd).padding(end = 8.dp).graphicsLayer { alpha = heart }) {
                LikeButton(isLiked, { Library.setLiked(song, !isLiked) }, idle = Ink.secondary, size = 16.dp)
            }
        }
        ChromeLcdLine(progress, Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = LCD_HEIGHT + 6.dp, end = 12.dp), onLine) { scrub = it }
        if (soften > 0f) {
            val at = scrub?.let { (it * progress.durationMs).toLong() } ?: progress.positionMs
            val timeStyle = Type.caption
            Text(Time.format(at), style = timeStyle, modifier = Modifier.align(Alignment.BottomStart).padding(start = LCD_HEIGHT + 6.dp, bottom = 9.dp).graphicsLayer { alpha = soften })
            Text(
                "-" + Time.format((progress.durationMs - at).coerceAtLeast(0)), style = timeStyle,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 9.dp).graphicsLayer { alpha = soften },
            )
        }
    }
}

/**
 * The thin line along the foot of the song's box: 2dp at rest, 4.5dp under the pointer;
 * click or drag along it to move through the song. [hover] tells the box when the pointer is on
 * it, and [onScrub] where a drag has got to (null once let go), so the times can show.
 */
@Composable
private fun ChromeLcdLine(progress: Progress, modifier: Modifier, hover: MutableInteractionSource, onScrub: (Float?) -> Unit) {
    var width by remember { mutableFloatStateOf(1f) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    val hovered by hover.collectIsHoveredAsState()
    val thick by animateFloatAsState(if (hovered || dragging != null) 1f else 0f, tween(Timing.CONTROL, easing = Timing.EaseOut), label = "lcd line")
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
    val played by animateColorAsState(
        if (hovered || dragging != null) keyColour() else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f), tween(150), label = "lcd played",
    )
    val shown = dragging ?: progress.fraction()
    fun seekTo(f: Float) { if (progress.durationMs > 0) Player.seekTo((f.coerceIn(0f, 1f) * progress.durationMs).toLong()) }
    fun scrub(f: Float?) { dragging = f; onScrub(f) }
    Box(
        modifier.height(10.dp).hoverable(hover)
            .onSizeChanged { width = it.width.toFloat().coerceAtLeast(1f) }
            .pointerInput(progress.durationMs) { detectTapGestures { seekTo(it.x / width) } }
            .pointerInput(progress.durationMs) {
                detectHorizontalDragGestures(
                    onDragStart = { scrub((it.x / width).coerceIn(0f, 1f)) },
                    onDragEnd = { dragging?.let(::seekTo); scrub(null) },
                    onDragCancel = { scrub(null) },
                ) { change, _ -> scrub((change.position.x / width).coerceIn(0f, 1f)) }
            }
            .drawBehind {
                // A rounded line a few dp above the box's foot, 2dp thick and 4.5dp under the pointer, growing about its middle.
                val h = 2.dp.toPx() + 2.5.dp.toPx() * thick
                val y = size.height - 4.dp.toPx() - 1.dp.toPx() - h / 2
                val r = CornerRadius(h / 2)
                drawRoundRect(track, Offset(0f, y), Size(size.width, h), r)
                drawRoundRect(played, Offset(0f, y), Size(size.width * shown.coerceIn(0f, 1f), h), r)
            },
    )
}

/** A word in the LCD that does something (Try again, Skip), underlined under the pointer. */
@Composable
private fun LcdLink(text: String, onClick: () -> Unit) {
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    Text(
        text, maxLines = 1, style = Type.subhead.copy(
            textDecoration = if (hovered) androidx.compose.ui.text.style.TextDecoration.Underline else null,
        ),
        modifier = Modifier.padding(start = 8.dp).hoverable(hover).clickable(interactionSource = hover, indication = null, role = Role.Button, onClick = onClick),
    )
}

// ---- The column beside the page ----------------------------------------------

/**
 * The column on the right, on the same glass as the sidebar: Now playing (the
 * cover, a few lines of the lyrics, the artist, what's next), the full
 * lyrics, or Up next, with a switch between them at its head. A section
 * coming in fades in with a small rise, as the web player's side panel does.
 */
@Composable
internal fun RightPanel(
    panel: SidePanel,
    song: Song,
    queue: List<Song>,
    index: Int,
    haze: HazeState?,
    onPanel: (SidePanel?) -> Unit,
    onOpenArtist: (ShelfItem) -> Unit,
) {
    val ui by AppSettings.ui.collectAsState()
    val lift = with(LocalDensity.current) { 10.dp.toPx() }
    val edge = ChromeInk.hairline()
    // The column takes the playing cover's colour: a wash from its top that eases out down its length.
    val surface = MaterialTheme.colorScheme.surfaceContainerLow
    val cover = rememberCoverColor(song.thumbnailUrl, surface)
    val wash by animateColorAsState(vivid(cover).copy(alpha = if (darkTheme()) 0.24f else 0.14f), tween(700), label = "panel wash")
    Column(
        Modifier.width(PANEL_WIDTH).fillMaxHeight().chromeSidebarSurface(haze)
            .background(Brush.verticalGradient(0f to wash, 0.6f to wash.copy(alpha = wash.alpha * 0.35f), 1f to Color.Transparent))
            // The hairline where the glass meets the page.
            .drawBehind { drawRect(edge, size = androidx.compose.ui.geometry.Size(1.dp.toPx(), size.height)) }
            .padding(top = DesktopWindow.topInset)
            .semantics { contentDescription = panel.label },
    ) {
        Row(Modifier.fillMaxWidth().height(TOP_BAR_HEIGHT).padding(start = 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            PanelSwitch(panel, Modifier.weight(1f)) { onPanel(it) }
            Spacer(Modifier.width(6.dp))
            HoverIcon(Glyph.Close, "Close", size = 30.dp, iconSize = 17.dp, shape = RoundedCornerShape(8.dp)) { onPanel(null) }
        }
        AnimatedContent(panel, transitionSpec = { Motion.swap(ui.reduceAnimation, lift) }, label = "right panel", modifier = Modifier.fillMaxSize()) { p ->
            when (p) {
                SidePanel.NOW -> NowPlayingCards(song, queue, index, onLyrics = { onPanel(SidePanel.LYRICS) }, onOpenArtist = onOpenArtist)
                SidePanel.LYRICS -> LyricsPane(song, Modifier.fillMaxSize().padding(horizontal = 8.dp))
                SidePanel.QUEUE -> UpNextPanel(queue, index)
            }
        }
    }
}

/**
 * The switch at the head of the column, the web's segmented control: the
 * three sections in a soft track, the chosen one on a raised thumb that
 * slides across to the next one picked.
 */
@Composable
private fun PanelSwitch(selected: SidePanel, modifier: Modifier, onPick: (SidePanel) -> Unit) {
    val still = AppSettings.ui.collectAsState().value.reduceAnimation
    val at by animateFloatAsState(selected.ordinal.toFloat(), if (still) snap() else tween(Timing.PAGE, easing = Timing.EaseOut), label = "switch thumb")
    val dark = darkTheme()
    val thumb = if (dark) MaterialTheme.colorScheme.surfaceContainerHighest else Color.White
    BoxWithConstraints(modifier.height(30.dp).clip(Radius.medium).background(Ink.control).padding(2.dp)) {
        // Each section as wide as its name needs, so "Now playing" isn't squeezed into a third.
        val total = SWITCH_WEIGHTS.sum()
        val widths = SWITCH_WEIGHTS.map { maxWidth * (it / total) }
        val starts = widths.runningFold(0.dp) { a, w -> a + w }
        val from = at.toInt().coerceIn(0, widths.lastIndex)
        val to = (from + 1).coerceAtMost(widths.lastIndex)
        val t = at - from
        Box(
            Modifier.offset { IntOffset(lerp(starts[from], starts[to], t).roundToPx(), 0) }.width(lerp(widths[from], widths[to], t)).fillMaxHeight()
                .shadow(if (dark) 0.dp else 1.dp, Radius.small).clip(Radius.small).background(thumb),
        )
        Row(Modifier.fillMaxSize().selectableGroup()) {
            SidePanel.entries.forEachIndexed { i, p ->
                val hover = remember { MutableInteractionSource() }
                val hovered by hover.collectIsHoveredAsState()
                val chosen = p == selected
                val ink by animateColorAsState(
                    if (chosen || hovered) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant, tween(200), label = "switch ink",
                )
                Box(
                    Modifier.width(widths[i]).fillMaxHeight().clip(Radius.small).hoverable(hover)
                        .selectable(chosen, interactionSource = hover, indication = FocusRing(Radius.small), role = Role.Tab) { onPick(p) },
                    contentAlignment = Alignment.Center,
                ) { Text(p.label, color = ink, maxLines = 1, softWrap = false, style = Type.calloutEmph) }
            }
        }
    }
}

/** How wide each of the switch's sections is against the others: Now playing, Lyrics, Up next. */
private val SWITCH_WEIGHTS = listOf(1.3f, 0.85f, 1f)

/**
 * Up next in the column, as the web player's: where the music is playing
 * from, Clear and AutoPlay, then each song still to come in a 55dp row, its
 * cover, names and length. Under the pointer a row fills softly, a cross over
 * its cover takes it out and its ⋯ menu stands where the length was; a click
 * plays it, and dragging it moves it up or down the queue.
 */
@Composable
private fun UpNextPanel(queue: List<Song>, index: Int) {
    val playback by AppSettings.playback.collectAsState()
    val key = keyColour()
    val upcoming = remember(queue, index) { (index + 1..queue.lastIndex).toList() }
    val rowPx = with(LocalDensity.current) { UP_NEXT_ROW.toPx() }
    var dragging by remember { mutableIntStateOf(-1) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            val from = queue.getOrNull(index)?.albumName?.takeIf { it.isNotBlank() }
            Text(
                from?.let { "Playing from $it" } ?: if (upcoming.size == 1) "1 song after this one" else "${upcoming.size} songs after this one",
                maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = Type.subhead, modifier = Modifier.weight(1f),
            )
            if (upcoming.isNotEmpty()) {
                Text(
                    "Clear", color = key, style = Type.bodyEmph,
                    modifier = Modifier.padding(horizontal = 4.dp).clip(RoundedCornerShape(6.dp))
                        .clickable(role = Role.Button) { Player.clearUpcoming(); Notice.show("Queue cleared") }
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                )
            }
            HoverIcon(
                Glyph.Infinity, if (playback.autoplay) "AutoPlay on" else "AutoPlay", lit = playback.autoplay, litColour = key,
                size = 30.dp, iconSize = 17.dp, shape = RoundedCornerShape(8.dp),
            ) { AppSettings.setAutoplay(!playback.autoplay) }
        }
        // The songs before this one, the latest first, to play again (issue 50).
        val played = remember(queue, index) { playedIndices(index, queue.size) }
        if (upcoming.isEmpty() && played.isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(horizontal = 24.dp).padding(bottom = 80.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
            ) {
                Box(Modifier.padding(bottom = 14.dp).size(56.dp).clip(CircleShape).background(key.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                    Icon(Glyph.Queue, null, tint = key, modifier = Modifier.size(26.dp))
                }
                Text("Nothing in Up next", style = Type.headline)
                Text(
                    if (playback.autoplay) "AutoPlay will find similar music when this song ends." else "Songs you play next show here.",
                    style = Type.callout, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(top = 6.dp),
                )
            }
            return@Column
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 40.dp)) {
            items(upcoming, key = { "$it:${queue[it].videoId}" }) { i ->
                val lifted = dragging == i
                UpNextRow(
                    queue[i], i,
                    modifier = Modifier.zIndex(if (lifted) 1f else 0f)
                        .graphicsLayer { if (lifted) { translationY = dragOffset; shadowElevation = 16f; shape = RoundedCornerShape(14.dp); clip = true } }
                        .pointerInput(i, queue.size) {
                            detectDragGestures(
                                onDragStart = { dragging = i; dragOffset = 0f },
                                onDragEnd = {
                                    val to = (i + (dragOffset / rowPx).roundToInt()).coerceIn(index + 1, queue.lastIndex)
                                    dragging = -1; dragOffset = 0f
                                    if (to != i) Player.move(i, to)
                                },
                                onDragCancel = { dragging = -1; dragOffset = 0f },
                            ) { change, amount -> change.consume(); dragOffset += amount.y }
                        },
                    lifted = lifted,
                )
            }
            if (upcoming.isEmpty()) item(key = "nothing next") {
                Text(
                    "Nothing in Up next", style = Type.subhead, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                )
            }
            if (played.isNotEmpty()) {
                item(key = "played label") {
                    Text(
                        "Played", style = Type.subhead, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 12.dp, top = 14.dp, bottom = 4.dp),
                    )
                }
                items(played, key = { "$it:${queue[it].videoId}" }) { i -> UpNextRow(queue[i], i, Modifier, lifted = false) }
            }
        }
    }
}

/** The queue's places before [index], the latest first: the songs already played, to go back to. */
internal fun playedIndices(index: Int, size: Int): List<Int> = (minOf(index, size) - 1 downTo 0).toList()

private val UP_NEXT_ROW = 55.dp

@Composable
private fun UpNextRow(song: Song, at: Int, modifier: Modifier, lifted: Boolean) {
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val ink = MaterialTheme.colorScheme.onSurface
    val shape = RoundedCornerShape(14.dp)
    // At once under the pointer, easing away when it leaves, as the web's rows do.
    val fill by animateColorAsState(
        if (hovered || lifted) quinaryFill() else ink.copy(alpha = 0f), if (hovered) snap() else tween(150), label = "row fill",
    )
    val tools by animateFloatAsState(if (hovered || lifted) 1f else 0f, tween(120), label = "row tools")
    SongContextMenu(song, queueIndex = at) {
        Row(
            modifier.fillMaxWidth().height(UP_NEXT_ROW).clip(shape).background(fill).hoverable(hover)
                .clickable(interactionSource = hover, indication = FocusRing(shape), role = Role.Button, onClickLabel = "Play") { Player.playAt(at) }
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(40.dp)) {
                Artwork(song.thumbnailUrl, Modifier.fillMaxSize(), RoundedCornerShape(10.dp))
                if (hovered) {
                    Box(
                        Modifier.offset((-6).dp, (-6).dp).size(22.dp).shadow(3.dp, CircleShape).clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                            .clickable(role = Role.Button) { Player.removeAt(at) }
                            .semantics { contentDescription = "Remove ${song.title}" },
                        contentAlignment = Alignment.Center,
                    ) { Icon(Glyph.Close, null, tint = ink, modifier = Modifier.size(12.dp)) }
                }
            }
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = Type.callout)
                Text(song.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant, style = Type.callout)
            }
            Box(Modifier.width(40.dp), contentAlignment = Alignment.CenterEnd) {
                Text(
                    song.durationText.orEmpty(), color = MaterialTheme.colorScheme.onSurfaceVariant, style = Type.callout,
                    modifier = Modifier.graphicsLayer { alpha = 1f - tools },
                )
                // Always there, only faded out, so its menu stays open once the pointer moves onto it.
                Box(Modifier.graphicsLayer { alpha = tools }) { SongMoreButton(song, queueIndex = at, size = 28.dp) }
            }
        }
    }
}

// ---- Now playing -------------------------------------------------------------

/** Now playing in the column: the cover with the names over its foot, a few lines of the lyrics, the artist, and what's next. */
@Composable
private fun NowPlayingCards(song: Song, queue: List<Song>, index: Int, onLyrics: () -> Unit, onOpenArtist: (ShelfItem) -> Unit) {
    val base = MaterialTheme.colorScheme.surfaceContainer
    val colour = rememberCoverColor(song.thumbnailUrl, base)
    val dark = darkTheme()
    // Every card wears the cover's colour, not a flat grey: the lyrics deep in it under light text,
    // the others a softer tint of it that the theme's own ink reads on.
    val lyricsFill by animateColorAsState(
        if (dark) tint(vivid(colour), base, 0.42f) else androidx.compose.ui.graphics.lerp(vivid(colour), Color.Black, 0.28f), tween(700), label = "lyrics card",
    )
    val cardFill by animateColorAsState(tint(vivid(colour), base, if (dark) 0.16f else 0.1f), tween(700), label = "panel card")
    val liked by LikedSongs.ids.collectAsState()
    val isLiked = song.videoId in liked
    val card = RoundedCornerShape(20.dp)
    LazyColumn(
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 40.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "cover") {
            Box(Modifier.fillMaxWidth().clip(card)) {
                AnimatedContent(song.thumbnailUrl, transitionSpec = { fadeIn(tween(320)) togetherWith fadeOut(tween(200)) }, label = "panel cover") { url ->
                    Artwork(url, Modifier.fillMaxWidth().aspectRatio(1f), card)
                }
                Box(Modifier.matchParentSize().background(Brush.verticalGradient(0.5f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.72f))))
                Row(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = 16.dp, end = 6.dp, bottom = 12.dp), verticalAlignment = Alignment.Bottom) {
                    Column(Modifier.weight(1f).padding(bottom = 4.dp)) {
                        Text(song.title, color = Color.White, style = Type.title3, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(song.artist, color = Color.White.copy(alpha = 0.75f), style = Type.callout, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    LikeButton(isLiked, { Library.setLiked(song, !isLiked) }, idle = Color.White.copy(alpha = 0.85f), size = 22.dp)
                }
            }
        }
        item(key = "lyrics") { LyricsPreview(song, lyricsFill, onLyrics) }
        item(key = "artist") { AboutArtist(song, cardFill, onOpenArtist) }
        val next = queue.drop(index + 1).take(4)
        if (next.isNotEmpty()) item(key = "next") {
            Column(Modifier.fillMaxWidth().clip(card).background(cardFill).padding(vertical = 12.dp)) {
                Text("Next up", style = Type.headline, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                next.forEachIndexed { i, s ->
                    val hover = remember { MutableInteractionSource() }
                    Row(
                        Modifier.padding(horizontal = 6.dp).fillMaxWidth().hoverWash(hover, RoundedCornerShape(14.dp))
                            .clickable(interactionSource = hover, indication = FocusRing(RoundedCornerShape(14.dp)), role = Role.Button) { Player.playAt(index + 1 + i) }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Artwork(s.thumbnailUrl, Modifier.size(40.dp), RoundedCornerShape(10.dp))
                        Column(Modifier.padding(start = 12.dp)) {
                            Text(s.title, style = Type.callout, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(s.artist, style = Type.callout, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

/** The line being sung and the two after it, on a card in the cover's colour; Show more opens the full lyrics. */
@Composable
private fun LyricsPreview(song: Song, colour: Color, onMore: () -> Unit) {
    val state = rememberLyrics(song)
    val lyrics = (state as? LyricsState.Found)?.lyrics
    var position by remember(song.videoId) { mutableLongStateOf(0L) }
    LaunchedEffect(song.videoId) {
        while (true) {
            position = Player.positionMs()
            delay(250)
        }
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(colour).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Lyrics", style = Type.headline, color = Color.White.copy(alpha = 0.85f), modifier = Modifier.weight(1f))
            if (lyrics != null) CardChip("Show more", onMore)
        }
        Spacer(Modifier.height(10.dp))
        when {
            state is LyricsState.Loading -> repeat(3) { Placeholder(Modifier.padding(vertical = 4.dp).fillMaxWidth(0.8f - it * 0.15f).height(16.dp), RoundedCornerShape(6.dp)) }
            lyrics is Lyrics.Synced -> {
                val at = lyrics.lines.activeIndex(position).coerceAtLeast(0)
                val shown = lyrics.lines.drop(at).take(3)
                AnimatedContent(at, transitionSpec = { fadeIn(tween(260, easing = Motion.Panel)) togetherWith fadeOut(tween(160)) }, label = "preview line") { _ ->
                    Column {
                        shown.forEachIndexed { i, line ->
                            Text(
                                lyricDisplayText(line).ifBlank { "♪" },
                                style = Type.title3,
                                color = Color.White.copy(alpha = if (i == 0) 1f else 0.55f - i * 0.12f),
                                maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(vertical = 2.dp),
                            )
                        }
                    }
                }
            }
            lyrics is Lyrics.Plain -> Text(lyrics.text.lines().filter { it.isNotBlank() }.take(3).joinToString("\n"), style = Type.headline, color = Color.White, maxLines = 3)
            else -> Text("No lyrics for this one", style = Type.callout, color = Color.White.copy(alpha = 0.7f))
        }
    }
}

/** A small pill on a card that does something (Show more, View artist): a soft white fill, brighter under the pointer. */
@Composable
private fun CardChip(text: String, onClick: () -> Unit, ink: Color = Color.White, fill: Color = Color.White) {
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val back by animateColorAsState(fill.copy(alpha = if (hovered) 0.24f else 0.14f), tween(150), label = "chip")
    Text(
        text, style = Type.subhead, color = ink,
        modifier = Modifier.pressGive(hover, to = 0.96f).clip(CircleShape).background(back).hoverable(hover)
            .clickable(interactionSource = hover, indication = FocusRing(CircleShape), role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    )
}

/** The artist: their photo, monthly listeners and the start of their story, and a way to their page. */
@Composable
private fun AboutArtist(song: Song, fill: Color, onOpenArtist: (ShelfItem) -> Unit) {
    val artistId = song.artistId
    val page by produceState<ArtistPage?>(null, artistId) {
        value = artistId?.let { id -> runCatching { InnertubeParser.parseArtistPage(Innertube.browse(id)) }.getOrNull() }
    }
    val name = page?.name ?: song.artist.substringBefore(",").substringBefore(" & ")
    val apple by produceState<String?>(null, name, page) {
        // Apple's photo only for the artist whose page this is, not a namesake (see artFor).
        val p = page ?: return@produceState
        val titles = p.songs.map { it.title } + p.sections.flatMap { sec -> sec.items.map { it.title } }
        value = runCatching { com.opentune.data.covers.AppleArtistArtRepository.artFor(name, artistId ?: "", titles)?.heroUrl }.getOrNull()
    }
    val card = RoundedCornerShape(20.dp)
    Column(Modifier.fillMaxWidth().clip(card).background(fill)) {
        Box(Modifier.fillMaxWidth().height(170.dp)) {
            Artwork(apple ?: page?.thumbnailUrl ?: song.thumbnailUrl, Modifier.fillMaxSize(), RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(0.4f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.6f))))
            Text("About the artist", style = Type.headline, color = Color.White, modifier = Modifier.padding(16.dp))
        }
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, style = Type.title3, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (artistId != null) {
                    CardChip(
                        "View artist", { onOpenArtist(ShelfItem(name, "Artist", page?.thumbnailUrl, null, artistId)) },
                        ink = MaterialTheme.colorScheme.onSurface, fill = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            (page?.monthlyListenerCount ?: page?.subscriberCountText)?.let {
                Text(it, style = Type.subhead, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            page?.description?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = Type.callout, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 5, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
