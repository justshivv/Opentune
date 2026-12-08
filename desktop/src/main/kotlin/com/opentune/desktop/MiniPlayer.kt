package com.opentune.desktop

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.opentune.data.model.Song
import com.opentune.ui.components.FocusRing
import java.awt.Cursor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the mini player shows: the song, whether it's playing, where it's got to. */
internal data class MiniInfo(
    val song: Song?,
    val playing: Boolean = false,
    val loading: Boolean = false,
    val liked: Boolean = false,
    val volume: Double = 1.0,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val error: String? = null,
) {
    val fraction: Float get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
}

/** The [MiniInfo] of what's playing now, read from [Player], with the position four times a second. */
@Composable
internal fun rememberMiniInfo(): MiniInfo {
    val queue by Player.queue.collectAsState()
    val index by Player.index.collectAsState()
    val playing by Player.playing.collectAsState()
    val loading by Player.loading.collectAsState()
    val error by Player.error.collectAsState()
    val volume by Player.volume.collectAsState()
    val liked by LikedSongs.ids.collectAsState()
    val song = queue.getOrNull(index)
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    LaunchedEffect(song?.videoId) {
        while (true) {
            position = Player.positionMs()
            duration = Player.durationMs()
            delay(250)
        }
    }
    return MiniInfo(song, playing, loading, song != null && song.videoId in liked, volume, position, duration, error)
}

/**
 * What the mini player's window-level buttons do, and the window's own gestures: [drag] goes
 * behind the controls (it moves the window, and a double click changes the shape), [resize]
 * makes a grip that resizes it, given the pointer to show over it.
 */
internal class MiniActions(
    val toggleMode: () -> Unit = {},
    val togglePin: () -> Unit = {},
    val toggleSearch: () -> Unit = {},
    val backToApp: () -> Unit = {},
    val close: () -> Unit = {},
    val drag: Modifier = Modifier,
    val resize: (cursor: Int) -> Modifier = { Modifier },
)

/**
 * The mini player's card: a slim strip (the cover, the song, previous, play and next, a fine
 * line along its foot for where the song is), or the cover alone filling a square. Under the
 * pointer, or with the keyboard in it, the extras come up: like, volume, keep on top, back to
 * NepTune and close; on the square the song and the controls rise over a dark fade at its foot.
 *
 * Its fill is the theme's surface leaning toward the cover's colour, a little see-through when
 * [seeThrough] (the window behind it is then clear), with a hairline edge and a soft shadow.
 * [hover] forces the extras on or off, for pictures of it.
 */
@Composable
internal fun MiniPlayer(
    info: MiniInfo,
    mode: MiniMode,
    pinned: Boolean,
    actions: MiniActions,
    seeThrough: Boolean,
    modifier: Modifier = Modifier,
    hover: Boolean? = null,
    searchOpen: Boolean = false,
    onCloseSearch: () -> Unit = {},
) {
    val still = stillMotion()
    val dark = darkTheme()
    val shape: Shape = if (seeThrough) RoundedCornerShape(MINI_RADIUS) else RectangleShape
    val seed = LocalArtworkSeed.current
    val base = MaterialTheme.colorScheme.surfaceContainer
    val tinted = if (seed == null) base else lerp(base, seed, if (dark) 0.22f else 0.14f)
    val fill by animateColorAsState(tinted.copy(alpha = if (seeThrough) MINI_FILL_ALPHA else 1f), tween(if (still) 0 else 600), label = "mini fill")
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    var focusInside by remember { mutableStateOf(false) }
    val active = hover ?: (hovered || focusInside)
    // The extras fade and settle in quickly, ease-out; at once with smooth motion off.
    val extras by animateFloatAsState(if (active) 1f else 0f, tween(if (still) 0 else 180, easing = Motion.Emphasized), label = "mini extras")
    val edge = if (mode == MiniMode.ARTWORK) Color.White.copy(alpha = 0.14f) else MaterialTheme.colorScheme.onSurface.copy(alpha = if (dark) 0.12f else 0.10f)
    var searchQuery by remember { mutableStateOf("") }
    // A closed search forgets its words, so opening it again starts empty instead of searching at once.
    LaunchedEffect(searchOpen) { if (!searchOpen) searchQuery = "" }
    Box(
        modifier.fillMaxSize()
            .then(if (seeThrough) Modifier.shadow(8.dp, shape, ambientColor = Color.Black.copy(alpha = 0.32f), spotColor = Color.Black.copy(alpha = 0.42f)) else Modifier)
            .clip(shape)
            .background(fill)
            // A faint sheen from the top, as light catching glass.
            .background(Brush.verticalGradient(listOf(Color.White.copy(alpha = if (dark) 0.05f else 0.22f), Color.Transparent)))
            .border(0.75.dp, edge, shape)
            .hoverable(source)
            .onFocusChanged { focusInside = it.hasFocus },
    ) {
        when (mode) {
            MiniMode.COMPACT -> MiniCompact(info, pinned, actions, active, extras, still, searchOpen, searchQuery, { searchQuery = it }, onCloseSearch)
            MiniMode.ARTWORK -> MiniArtwork(info, pinned, actions, active, extras, still, searchOpen, searchQuery, { searchQuery = it }, onCloseSearch)
        }
    }
}

/** The strip: the cover, the names over the extras, and the three transport buttons. */
@Composable
private fun MiniCompact(
    info: MiniInfo,
    pinned: Boolean,
    actions: MiniActions,
    active: Boolean,
    extras: Float,
    still: Boolean,
    searchOpen: Boolean,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    onCloseSearch: () -> Unit,
) {
    val song = info.song
    val ink = MaterialTheme.colorScheme.onSurface
    val soft = ChromeInk.secondary()
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().height(MiniLayout.COMPACT_HEIGHT.dp)) {
            Box(Modifier.matchParentSize().then(actions.drag))
            Row(Modifier.fillMaxSize().padding(start = 16.dp, end = 12.dp, bottom = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                MiniCover(song?.thumbnailUrl, COMPACT_COVER, "Show the artwork", actions.toggleMode)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    MiniTitle(song?.title?.ifBlank { null } ?: if (info.loading) "Loading…" else "Nothing playing", webType(14f, 18f, 600), ink, marquee = active && !still)
                    Box(Modifier.fillMaxWidth().height(EXTRAS_ROW), contentAlignment = Alignment.CenterStart) {
                        val second = info.error ?: song?.artist?.ifBlank { null } ?: if (song == null) "Pick a song to play" else ""
                        Text(
                            second, maxLines = 1, overflow = TextOverflow.Ellipsis, style = webType(13f, 17f),
                            color = if (info.error != null) MaterialTheme.colorScheme.error else soft,
                            modifier = Modifier.graphicsLayer { alpha = 1f - extras; translationY = -4.dp.toPx() * extras },
                        )
                        // Always there, so the keyboard can reach them (focus brings them up); seen once active.
                        Row(
                            Modifier.graphicsLayer {
                                alpha = extras
                                translationY = 4.dp.toPx() * (1f - extras)
                                val s = 0.96f + 0.04f * extras
                                scaleX = s; scaleY = s
                                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0.5f)
                            },
                            horizontalArrangement = Arrangement.spacedBy(1.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val idle = ChromeInk.idle()
                            val wash = ink.copy(alpha = 0.09f)
                            MiniLike(info, idle, wash, small = true, size = 22.dp, iconSize = 14.5.dp)
                            MiniVolume(info.volume, idle, wash, small = true, size = 22.dp, iconSize = 14.5.dp)
                            MiniButton(Glyph.Search, if (searchOpen) "Close search" else "Search songs", actions.toggleSearch, if (searchOpen) keyColour() else idle, wash, small = true, size = 22.dp, iconSize = 14.5.dp)
                            MiniPin(pinned, actions.togglePin, idle, wash, small = true, size = 22.dp, iconSize = 14.5.dp)
                            MiniButton(Glyph.External, "Back to NepTune", actions.backToApp, idle, wash, small = true, size = 22.dp, iconSize = 14.5.dp)
                            MiniButton(Glyph.Close, "Close the mini player", actions.close, idle, wash, small = true, size = 22.dp, iconSize = 14.5.dp)
                        }
                    }
                }
                Spacer(Modifier.width(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                    val wash = ink.copy(alpha = 0.09f)
                    MiniButton(Glyph.Previous, "Previous", Player::previous, ink, wash, enabled = song != null, size = 34.dp, iconSize = 22.dp)
                    MiniPlay(info, fill = ink, glyph = MaterialTheme.colorScheme.surfaceContainer, size = 40.dp)
                    MiniButton(Glyph.Next, "Next", Player::next, ink, wash, enabled = song != null, size = 34.dp, iconSize = 22.dp)
                }
            }
            MiniLine(
                info, active, Modifier.align(Alignment.BottomStart).fillMaxWidth(),
                track = ink.copy(alpha = 0.10f), played = ink.copy(alpha = 0.55f), playedActive = keyColour(),
            )
            // The right edge widens the strip.
            Box(Modifier.align(Alignment.CenterEnd).width(5.dp).fillMaxHeight().padding(bottom = LINE_HIT).then(actions.resize(Cursor.E_RESIZE_CURSOR)))
        }
        if (searchOpen) {
            HorizontalDivider(color = ink.copy(alpha = 0.10f))
            MiniSearchPanel(
                query = searchQuery,
                onQueryChange = onSearchQueryChange,
                onClose = onCloseSearch,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

/** The square: the cover filling it, and under the pointer the song and controls over dark fades top and foot. */
@Composable
private fun MiniArtwork(
    info: MiniInfo,
    pinned: Boolean,
    actions: MiniActions,
    active: Boolean,
    extras: Float,
    still: Boolean,
    searchOpen: Boolean,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    onCloseSearch: () -> Unit,
) {
    val song = info.song
    val white = Color.White
    val wash = white.copy(alpha = 0.16f)
    Box(Modifier.fillMaxSize()) {
        if (song?.thumbnailUrl != null) Artwork(song.thumbnailUrl, Modifier.fillMaxSize(), RectangleShape)
        else Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
            Icon(Glyph.Music, null, tint = ChromeInk.secondary(), modifier = Modifier.size(48.dp))
        }
        Box(Modifier.matchParentSize().then(actions.drag))
        // The fades, under everything that sits on them.
        Box(
            Modifier.align(Alignment.TopStart).fillMaxWidth().height(72.dp).graphicsLayer { alpha = extras }
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.5f), Color.Transparent))),
        )
        Box(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().fillMaxHeight(0.66f).graphicsLayer { alpha = extras }
                .background(Brush.verticalGradient(0f to Color.Transparent, 0.35f to Color.Black.copy(alpha = 0.38f), 1f to Color.Black.copy(alpha = 0.82f))),
        )
        Row(
            Modifier.align(Alignment.TopStart).fillMaxWidth().padding(8.dp).graphicsLayer { alpha = extras },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            MiniButton(Glyph.Shrink, "Compact player", actions.toggleMode, white, wash, small = true)
            Spacer(Modifier.weight(1f))
            MiniButton(Glyph.Search, if (searchOpen) "Close search" else "Search songs", actions.toggleSearch, white, wash, small = true)
            MiniPin(pinned, actions.togglePin, white, wash, small = true, lit = white)
            MiniButton(Glyph.External, "Back to NepTune", actions.backToApp, white, wash, small = true)
            MiniButton(Glyph.Close, "Close the mini player", actions.close, white, wash, small = true)
        }
        Column(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp)
                .graphicsLayer { alpha = extras; translationY = 8.dp.toPx() * (1f - extras) },
        ) {
            MiniTitle(song?.title?.ifBlank { null } ?: if (info.loading) "Loading…" else "Nothing playing", webType(15f, 19f, 600), white, marquee = active && !still)
            Text(
                info.error ?: song?.artist.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis, style = webType(13f, 17f),
                color = if (info.error != null) Color(0xFFFF8A80) else white.copy(alpha = 0.72f),
            )
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                MiniLike(info, white.copy(alpha = 0.85f), wash, small = false, lit = white)
                Spacer(Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    MiniButton(Glyph.Previous, "Previous", Player::previous, white, wash, enabled = song != null, size = 38.dp, iconSize = 26.dp)
                    MiniPlay(info, fill = white, glyph = Color(0xFF151211), size = 46.dp)
                    MiniButton(Glyph.Next, "Next", Player::next, white, wash, enabled = song != null, size = 38.dp, iconSize = 26.dp)
                }
                Spacer(Modifier.weight(1f))
                MiniVolume(info.volume, white.copy(alpha = 0.85f), wash, small = false)
            }
        }
        MiniLine(
            info, active, Modifier.align(Alignment.BottomStart).fillMaxWidth(),
            track = white.copy(alpha = if (active) 0.22f else 0.28f), played = white.copy(alpha = 0.85f), playedActive = white,
        )
        if (searchOpen) {
            Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer)) {
                // A strip above the field still moves the window while the search covers the cover.
                Box(Modifier.fillMaxWidth().height(10.dp).then(actions.drag))
                MiniSearchPanel(
                    query = searchQuery,
                    onQueryChange = onSearchQueryChange,
                    onClose = onCloseSearch,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
        }
        // The bottom-right corner resizes the square, over the search too.
        Box(Modifier.align(Alignment.BottomEnd).size(16.dp).then(actions.resize(Cursor.SE_RESIZE_CURSOR)))
    }
}

/** The cover as a button: under the pointer it dims, with the sign that it opens out to the artwork. */
@Composable
private fun MiniCover(url: String?, size: Dp, label: String, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val dim by animateFloatAsState(if (hovered || focused) 1f else 0f, tween(if (stillMotion()) 0 else 160, easing = Motion.Emphasized), label = "mini cover dim")
    val shape = RoundedCornerShape(COVER_RADIUS)
    MiniTip(label) {
        Box(
            Modifier.size(size)
                .shadow(6.dp, shape, ambientColor = Color.Black.copy(alpha = 0.25f), spotColor = Color.Black.copy(alpha = 0.3f))
                .pressGive(source, to = 0.95f).clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .hoverable(source)
                .clickable(interactionSource = source, indication = FocusRing(shape), role = Role.Button, onClick = onClick)
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            if (url != null) Artwork(url, Modifier.fillMaxSize(), RectangleShape)
            else Icon(Glyph.Music, null, tint = ChromeInk.secondary(), modifier = Modifier.size(size * 0.4f))
            Box(
                Modifier.matchParentSize().graphicsLayer { alpha = dim }.background(Color.Black.copy(alpha = 0.42f)),
                contentAlignment = Alignment.Center,
            ) { Icon(Glyph.Expand, null, tint = Color.White, modifier = Modifier.size(18.dp)) }
        }
    }
}

/** One line of a name: cut short with an ellipsis, or, while [marquee], running along when it doesn't fit. */
@Composable
private fun MiniTitle(text: String, style: TextStyle, color: Color, marquee: Boolean) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    // Only a name too long for its line runs along; one that fits stays put.
    val measurer = rememberTextMeasurer()
    val room = constraints.maxWidth
    val long = marquee && remember(text, style, room) { measurer.measure(text, style, maxLines = 1, softWrap = false).size.width > room }
    Text(
        text, maxLines = 1, softWrap = false, style = style, color = color,
        overflow = if (long) TextOverflow.Clip else TextOverflow.Ellipsis,
        modifier = if (!long) Modifier else Modifier
            // Soft ends, so the words slide in and out of view rather than being cut.
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val f = (10.dp.toPx() / size.width).coerceIn(0f, 0.5f)
                drawRect(Brush.horizontalGradient(0f to Color.Transparent, f to Color.Black, 1f - f to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
            }
            .basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 700, velocity = 28.dp),
    )
}

/**
 * A round icon button: the glyph in [tint], a soft disc of [wash] under the pointer or with the
 * keyboard on it, giving a little when pressed, a tooltip naming it. [small] is the extras' size.
 */
@Composable
private fun MiniButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    tint: Color,
    wash: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    small: Boolean = false,
    size: Dp = if (small) 26.dp else 32.dp,
    iconSize: Dp = if (small) 16.dp else 20.dp,
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val bg by animateColorAsState(if ((hovered || focused) && enabled) wash else wash.copy(alpha = 0f), tween(if (stillMotion()) 0 else 150), label = "mini wash")
    MiniTip(label) {
        Box(
            modifier.size(size).pressGive(source, enabled).clip(CircleShape).background(bg).hoverable(source)
                .clickable(enabled = enabled, interactionSource = source, indication = FocusRing(CircleShape), role = Role.Button, onClick = onClick)
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) { Icon(icon, null, tint = if (enabled) tint else tint.copy(alpha = 0.35f), modifier = Modifier.size(iconSize)) }
    }
}

/** Play and pause: a solid disc of [fill] with the glyph in [glyph], a little lighter under the pointer; a spinner while loading. */
@Composable
private fun MiniPlay(info: MiniInfo, fill: Color, glyph: Color, size: Dp) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val enabled = info.song != null
    val disc by animateColorAsState(
        when { !enabled -> fill.copy(alpha = 0.2f); hovered -> lerp(fill, glyph, 0.12f); else -> fill },
        tween(if (stillMotion()) 0 else 150), label = "mini play",
    )
    val label = if (info.playing) "Pause" else "Play"
    MiniTip(label) {
        Box(
            Modifier.size(size).pressGive(source, enabled)
                .shadow(if (enabled) 4.dp else 0.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.25f), spotColor = Color.Black.copy(alpha = 0.3f))
                .clip(CircleShape).background(disc).hoverable(source)
                .clickable(enabled = enabled, interactionSource = source, indication = FocusRing(CircleShape), role = Role.Button, onClick = Player::toggle)
                .semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) {
            if (info.loading && enabled) CircularProgressIndicator(Modifier.size(size * 0.4f), strokeWidth = 2.dp, color = glyph)
            else Icon(
                if (info.playing) Glyph.Pause else Glyph.Play, null,
                tint = if (enabled) glyph else fill.copy(alpha = 0.45f), modifier = Modifier.size(size * 0.56f),
            )
        }
    }
}

@Composable
private fun MiniLike(
    info: MiniInfo,
    tint: Color,
    wash: Color,
    small: Boolean,
    lit: Color = keyColour(),
    size: Dp = if (small) 26.dp else 32.dp,
    iconSize: Dp = if (small) 16.dp else 20.dp,
) {
    val song = info.song
    MiniButton(
        if (info.liked) Glyph.HeartFilled else Glyph.Heart,
        if (info.liked) "Remove from liked songs" else "Like",
        { if (song != null) Library.setLiked(song, !info.liked) },
        if (info.liked) lit else tint, wash, enabled = song != null, small = small, size = size, iconSize = iconSize,
    )
}

/** The speaker: a click mutes and unmutes, the wheel over it turns the music up or down. */
@Composable
private fun MiniVolume(
    volume: Double,
    tint: Color,
    wash: Color,
    small: Boolean,
    size: Dp = if (small) 26.dp else 32.dp,
    iconSize: Dp = if (small) 16.dp else 20.dp,
) {
    var before by remember { mutableStateOf(0.8) }
    val icon = when {
        volume <= 0.0 -> Glyph.VolumeOff
        volume < 0.35 -> Glyph.VolumeMute
        volume < 0.7 -> Glyph.VolumeLow
        else -> Glyph.VolumeHigh
    }
    val percent = (volume * 100).toInt()
    MiniButton(
        icon, if (volume <= 0.0) "Unmute" else "Volume $percent%: click to mute, scroll to change",
        { if (volume > 0.0) { before = volume; Player.setVolume(0.0) } else Player.setVolume(before.takeIf { it > 0 } ?: 0.8) },
        tint, wash, Modifier.volumeWheel(), small = small, size = size, iconSize = iconSize,
    )
}

@Composable
private fun MiniPin(
    pinned: Boolean,
    onClick: () -> Unit,
    tint: Color,
    wash: Color,
    small: Boolean,
    lit: Color = keyColour(),
    size: Dp = if (small) 26.dp else 32.dp,
    iconSize: Dp = if (small) 16.dp else 20.dp,
) =
    MiniButton(
        if (pinned) Glyph.PinFilled else Glyph.Pin,
        if (pinned) "Kept on top: click to let other windows cover it" else "Keep on top of other windows",
        onClick, if (pinned) lit else tint, wash, small = small, size = size, iconSize = iconSize,
    )

/**
 * The fine line along the foot for where the song is: 2.5dp at rest, 5dp under the pointer or
 * while dragged, when it seeks; click or drag along it.
 */
@Composable
private fun MiniLine(info: MiniInfo, active: Boolean, modifier: Modifier, track: Color, played: Color, playedActive: Color) {
    var width by remember { mutableFloatStateOf(1f) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val still = stillMotion()
    val thick by animateFloatAsState(if (hovered || dragging != null) 1f else 0f, tween(if (still) 0 else 150, easing = Motion.Emphasized), label = "mini line")
    val ink by animateColorAsState(if (active) playedActive else played, tween(if (still) 0 else 180), label = "mini played")
    val shown = dragging ?: info.fraction
    val duration = info.durationMs
    fun seek(f: Float) { if (duration > 0) Player.seekTo((f.coerceIn(0f, 1f) * duration).toLong()) }
    Box(
        modifier.height(LINE_HIT).hoverable(source)
            .onSizeChanged { width = it.width.toFloat().coerceAtLeast(1f) }
            .pointerInputIf(duration > 0, duration) {
                detectTapGestures { seek(it.x / width) }
            }
            .pointerInputIf(duration > 0, duration) {
                detectHorizontalDragGestures(
                    onDragStart = { dragging = (it.x / width).coerceIn(0f, 1f) },
                    onDragEnd = { dragging?.let(::seek); dragging = null },
                    onDragCancel = { dragging = null },
                ) { change, _ -> change.consume(); dragging = (change.position.x / width).coerceIn(0f, 1f) }
            }
            .semantics {
                contentDescription = "Position, ${Time.format(info.positionMs)} of ${Time.format(duration)}"
                progressBarRangeInfo = ProgressBarRangeInfo(shown, 0f..1f)
                setProgress { seek(it); true }
            }
            .drawBehind {
                val h = (2.5f + 2.5f * thick).dp.toPx()
                val y = size.height - h
                drawRect(track, Offset(0f, y), Size(size.width, h))
                drawRect(ink, Offset(0f, y), Size(size.width * shown.coerceIn(0f, 1f), h))
            },
    )
}

/** Pointer input only while [on]; otherwise the press goes through to what's under it (the window's drag). */
private fun Modifier.pointerInputIf(on: Boolean, key: Any?, block: suspend androidx.compose.ui.input.pointer.PointerInputScope.() -> Unit): Modifier =
    if (on) this.then(Modifier.pointerInput(key, block)) else this

/** A small tooltip naming a button, as the sidebar's do, just under the pointer. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MiniTip(label: String, content: @Composable () -> Unit) {
    TooltipArea(
        tooltip = {
            Text(
                label, style = webType(12f, 15f, 500), color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.shadow(6.dp, RoundedCornerShape(8.dp)).clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest).padding(horizontal = 8.dp, vertical = 4.dp),
            )
        },
        delayMillis = 500,
        tooltipPlacement = TooltipPlacement.CursorPoint(offset = DpOffset(0.dp, 18.dp)),
        content = content,
    )
}

/** The mini player's sign, for the button that opens it. */
internal val MiniPlayerIcon: ImageVector get() = Glyph.PictureInPicture

private val MINI_RADIUS = 14.dp
private val COVER_RADIUS = 10.dp
private val COMPACT_COVER = 64.dp
private val EXTRAS_ROW = 26.dp
private val LINE_HIT = 12.dp
/** How solid the card is over a see-through window: enough to read, a hint of what's behind. */
private const val MINI_FILL_ALPHA = 0.9f

/**
 * Plays [song] the same way the main window's search does ([ChromeSearch]): toggles if it's
 * already the current track, otherwise starts radio from it.
 */
private fun playFromMiniSearch(song: Song) {
    if (Player.current?.videoId == song.videoId) Player.toggle() else Player.startRadio(song)
}

/**
 * Instant search drawer inside the mini player: debounced YouTube Music search with one-click
 * play (matching the main window's search) and a Play Next button on each result.
 */
@Composable
private fun MiniSearchPanel(
    query: String,
    onQueryChange: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    val ink = MaterialTheme.colorScheme.onSurface
    val soft = ChromeInk.secondary()
    val wash = ink.copy(alpha = 0.09f)

    var results by remember { mutableStateOf<List<Song>>(emptyList()) }
    var resultsQuery by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    LaunchedEffect(query) {
        val q = query.trim()
        if (q != resultsQuery) {
            results = emptyList()
            resultsQuery = ""
        }
        if (q.length < 2) {
            error = null
            searching = false
            return@LaunchedEffect
        }
        error = null
        delay(300)
        searching = true
        try {
            val found = withContext(Dispatchers.IO) { Pages.search(q).take(8) }
            results = found
            resultsQuery = q
            if (found.isEmpty()) error = "No results"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            error = "Search failed"
        } finally {
            searching = false
        }
    }

    fun submitFirst() {
        val q = query.trim()
        if (q.isEmpty() || submitting) return
        if (resultsQuery == q) {
            val first = results.firstOrNull() ?: return
            playFromMiniSearch(first)
            onClose()
            return
        }
        submitting = true
        scope.launch {
            searching = true
            error = null
            try {
                val found = withContext(Dispatchers.IO) { Pages.search(q).take(8) }
                results = found
                resultsQuery = q
                if (found.isNotEmpty()) {
                    playFromMiniSearch(found.first())
                    onClose()
                } else {
                    error = "No results"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                error = "Search failed"
            } finally {
                searching = false
                submitting = false
            }
        }
    }

    // Consume all pointer presses/drags so controls underneath (especially in ARTWORK mode) never fire through the panel.
    Column(
        modifier
            .pointerInput(Unit) {
                detectTapGestures { }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures { change, _ -> change.consume() }
            }
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(ink.copy(alpha = 0.07f))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Glyph.Search, null, tint = soft, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) {
                    Text("Search songs…", style = webType(13f, 17f), color = soft, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = webType(13f, 17f).copy(color = ink),
                    cursorBrush = SolidColor(keyColour()),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        .onPreviewKeyEvent { ev ->
                            if (ev.type == KeyEventType.KeyDown && ev.key == Key.Enter) {
                                submitFirst()
                                true
                            } else if (ev.type == KeyEventType.KeyDown && ev.key == Key.Escape) {
                                onClose()
                                true
                            } else {
                                false
                            }
                        },
                )
            }
            if (searching) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.8.dp, color = keyColour())
                Spacer(Modifier.width(4.dp))
            }
            // Always closes, as Escape does: in the artwork shape it is the one close in sight.
            MiniButton(Glyph.Close, "Close search", onClose, soft, wash, small = true)
        }

        Spacer(Modifier.height(6.dp))

        when {
            error != null && results.isEmpty() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(error!!, style = webType(12f, 16f), color = soft)
                }
            }
            results.isEmpty() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Type a song name and press Enter", style = webType(12f, 16f), color = soft)
                }
            }
            else -> {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    itemsIndexed(results, key = { i, s -> "${s.videoId}-$i" }) { _, item ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    playFromMiniSearch(item)
                                    onClose()
                                }
                                .padding(horizontal = 6.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Artwork(item.thumbnailUrl, Modifier.size(30.dp), RoundedCornerShape(6.dp))
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(item.title, style = webType(12.5f, 16f, 500), color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (item.artist.isNotBlank()) {
                                    Text(item.artist, style = webType(11f, 14f), color = soft, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            MiniButton(
                                Glyph.Queue,
                                "Play next",
                                {
                                    Player.playNext(listOf(item))
                                    onClose()
                                },
                                soft,
                                wash,
                                small = true,
                            )
                        }
                    }
                }
            }
        }
    }
}
