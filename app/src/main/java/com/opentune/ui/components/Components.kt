package com.opentune.ui.components

import com.opentune.ui.theme.AppShapes

import androidx.compose.ui.draw.shadow

import androidx.compose.foundation.indication
import kotlinx.coroutines.launch
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.material3.LocalTextStyle
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.LinearEasing
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalDensity
import com.opentune.data.settings.AppSettings
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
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
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import com.opentune.ui.theme.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.opentune.ui.theme.LocalTextDirectionHandled
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import com.opentune.data.OpeningGate
import com.opentune.data.model.BrowseType
import com.opentune.data.model.CARD_ART_PX
import com.opentune.data.model.ROW_ART_PX
import com.opentune.data.model.Song
import com.opentune.data.download.DownloadState
import com.opentune.data.download.Downloads
import com.opentune.data.model.artworkAt
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.luminance
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

/**
 * Artwork with a tinted placeholder icon while it loads or when there is none.
 *
 * The placeholder sits under a plain [AsyncImage] rather than in a
 * SubcomposeAsyncImage slot: subcomposing every cover cost a frame here and
 * there while long shelves scrolled.
 */
@Composable
fun Artwork(
    url: String?,
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.small,
    placeholder: ImageVector = ImageVector.vectorResource(AppIcons.MusicNote),
    /** Applied to the image inside the clipped frame, e.g. to move it within it. */
    imageModifier: Modifier = Modifier,
    /** Hears whether the cover is showing (loaded, so cached) each time that changes. */
    onLoaded: ((Boolean) -> Unit)? = null,
    contentScale: ContentScale = ContentScale.Crop,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
) {
    var loaded by remember(url) { mutableStateOf(false) }
    Box(
        modifier.clip(shape).background(containerColor),
        contentAlignment = Alignment.Center,
    ) {
        if (!loaded) {
            Icon(
                placeholder,
                contentDescription = null,
                // In the accent, so a missing cover reads as a cover still to come, not a grey gap.
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f),
                modifier = Modifier.fillMaxSize(0.4f),
            )
        }
        if (url != null) {
            AsyncImage(
                model = url,
                contentDescription = null,
                contentScale = contentScale,
                modifier = Modifier.matchParentSize().then(imageModifier),
                onState = {
                    loaded = it is AsyncImagePainter.State.Success
                    onLoaded?.invoke(loaded)
                },
            )
        }
    }
}

/**
 * YouTube Music's explicit mark: a small square "E" in front of a subtitle,
 * the way the official apps show it. Read out as "Explicit".
 */
@Composable
fun ExplicitBadge(modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Box(
        modifier
            .size(15.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(color.copy(alpha = 0.22f))
            .semantics { contentDescription = "Explicit" },
        contentAlignment = Alignment.Center,
    ) {
        Text("E", color = color, fontSize = 10.sp, lineHeight = 10.sp, fontWeight = FontWeight.Bold, style = LocalTextStyle.current.copy(platformStyle = PlatformTextStyle(includeFontPadding = false)))
    }
}

/**
 * The machine-made mark: a small "AI" pill in front of a subtitle, in the
 * explicit badge's own dress. Read out as "Machine-made".
 */
@Composable
fun AiBadge(modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Box(
        modifier
            .height(15.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(color.copy(alpha = 0.22f))
            .padding(horizontal = 4.dp)
            .semantics { contentDescription = "Machine-made" },
        contentAlignment = Alignment.Center,
    ) {
        Text("AI", color = color, fontSize = 10.sp, lineHeight = 10.sp, fontWeight = FontWeight.Bold, style = LocalTextStyle.current.copy(platformStyle = PlatformTextStyle(includeFontPadding = false)))
    }
}

/** A one-line subtitle with the explicit mark in front when [explicit]. */
@Composable
fun SubtitleLine(
    text: String,
    explicit: Boolean,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyMedium,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    textAlign: TextAlign? = null,
    machineMade: Boolean = false,
) {
    if (!explicit && !machineMade) {
        Text(text, modifier, maxLines = 1, overflow = TextOverflow.Ellipsis, style = style, color = color, textAlign = textAlign)
        return
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = if (textAlign == TextAlign.Center) Arrangement.Center else Arrangement.Start) {
        if (explicit) ExplicitBadge(color = color)
        if (machineMade) {
            if (explicit) Spacer(Modifier.width(6.dp))
            AiBadge(color = color)
        }
        if (text.isNotBlank()) {
            Spacer(Modifier.width(6.dp))
            Text(text, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis, style = style, color = color)
        }
    }
}

/** Between the names in a line of artists: commas, "&", " x ", "and", "feat.", "ft.", "with". */
private val ARTIST_JOINS = Regex("""\s*,\s*|\s+&\s+|\s+x\s+|\s+and\s+|\s+(?:feat\.?|ft\.?|featuring|with)\s+""", RegexOption.IGNORE_CASE)

/** The names in a line of artists, cut where [ArtistLinks] makes each one its own link. */
internal fun artistNamesIn(artists: String): List<String> =
    artists.split(ARTIST_JOINS).map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }

/** A link that looks like the text around it in every state. */
private val PLAIN_LINK = androidx.compose.ui.text.TextLinkStyles(
    style = androidx.compose.ui.text.SpanStyle(),
    focusedStyle = androidx.compose.ui.text.SpanStyle(),
    hoveredStyle = androidx.compose.ui.text.SpanStyle(),
    pressedStyle = androidx.compose.ui.text.SpanStyle(),
)

/**
 * A song's artists on one line, each name its own link: tapping a name opens
 * that artist's page, not just the first one's. Names cut off at the end of
 * the line can't be reached, so only the ones shown can be tapped.
 */
@Composable
fun ArtistLinks(
    artists: String,
    onArtist: ((String) -> Unit)?,
    explicit: Boolean,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyMedium,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    if (onArtist == null) { SubtitleLine(artists, explicit, modifier, style, color); return }
    val text = remember(artists, onArtist) {
        androidx.compose.ui.text.buildAnnotatedString {
            var at = 0
            fun name(end: Int) {
                val n = artists.substring(at, end)
                val trimmed = n.trim()
                if (trimmed.isEmpty()) { append(n); return }
                // Drawn like the plain line it replaces: no underline, no colour, no
                // press highlight. Only a tap on the name gives it away as a link.
                withLink(androidx.compose.ui.text.LinkAnnotation.Clickable(trimmed, PLAIN_LINK) { onArtist(trimmed) }) { append(n) }
            }
            ARTIST_JOINS.findAll(artists).forEach { m ->
                name(m.range.first)
                append(m.value)
                at = m.range.last + 1
            }
            name(artists.length)
        }
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (explicit) { ExplicitBadge(color = color); Spacer(Modifier.width(6.dp)) }
        // A line too long for its row scrolls, the way the title does; the
        // names stay links while it moves.
        MarqueeText(text, Modifier.weight(1f, fill = false), style = style, color = color)
    }
}

/** One track in a list. Shows animated bars instead of the art overlay while it plays. */
@OptIn(ExperimentalFoundationApi::class)
/**
 * How far in a long track (a podcast episode, a mix, anything kept by
 * [com.opentune.data.library.ResumePoints]) was left, as a thin bar along the
 * bottom of its artwork. Nothing for a track that wasn't started or was finished.
 */
@Composable
fun ListenedBar(videoId: String, modifier: Modifier = Modifier) {
    val long by com.opentune.data.library.ResumePoints.points.collectAsState()
    val episodes by com.opentune.data.podcasts.Podcasts.progress.collectAsState()
    val fraction = remember(videoId, long, episodes) {
        val episode = episodes[videoId]
        when {
            episode != null -> if (episode.finished || com.opentune.data.podcasts.Podcasts.resumeAt(videoId) == null) 0f else episode.fraction
            else -> long[videoId]?.fraction ?: 0f
        }
    }
    if (fraction <= 0.01f) return
    Box(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 4.dp)
            .height(3.dp)
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.45f)),
    ) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).clip(CircleShape).background(Color.White))
    }
}

@Composable
fun SongListItem(
    song: Song,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isCurrent: Boolean = false,
    isPlaying: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
    onPlayNext: (() -> Unit)? = null,
    onAddToQueue: (() -> Unit)? = null,
    /**
     * Swiping the row plays it next or queues it (see [SwipeToQueueRow]), when
     * Settings allow. Off for rows inside a sideways-scrolling list, whose
     * scroll the swipe would otherwise take.
     */
    swipeToQueue: Boolean = true,
    /** Inside one of your own playlists: the long-press menu can take the song out of it. */
    onRemoveFromPlaylist: (() -> Unit)? = null,
    /**
     * Inside one of your own playlists: swiping toward the start of the line
     * takes the song out, and toward the end adds it to the queue.
     */
    onSwipeRemove: (() -> Unit)? = null,
    /** This row's own key in the page's selection (see [LocalSongSelection]); the song's id unless it's in the list twice. */
    selectKey: String = song.videoId,
    /** A small label before the artist, such as the Downloads page's quality ("Lossless"). */
    tag: (@Composable () -> Unit)? = null,
    /**
     * Whether the row marks its own download (a ring on its way, a tick once saved). Off on a
     * downloaded list's page, where every song is downloaded and the page marks only the ones
     * that aren't.
     */
    markDownload: Boolean = true,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    // On a page where songs can be picked together: picking, a tap ticks the row instead of playing it.
    val selection = LocalSongSelection.current
    val selecting = selection?.active == true
    val picked = selecting && selection!!.picked.containsKey(selectKey)
    var menuOpen by remember { mutableStateOf(false) }
    // A long press lifts the row out with its menu beside it; the ⋮ opens the full menu.
    var contextOpen by remember { mutableStateOf(false) }
    val anchor = remember { MenuAnchor() }
    val view = androidx.compose.ui.platform.LocalView.current
    val haptics = rememberHaptics()
    val hasMenu = onPlayNext != null || onAddToQueue != null || LocalSongMenu.current != null
    val download by remember(song) { Downloads.entry(song) }
        .collectAsState(Downloads.copyOf(song))
    if (menuOpen) SongMenuSheet(song, onDismiss = { menuOpen = false }, end = onRemoveFromPlaylist?.let { remove ->
        { close -> MenuRow(ImageVector.vectorResource(AppIcons.RemoveCircleOutline), "Remove from this playlist") { close(); remove() } }
    })
    val at = anchor.rect
    if (contextOpen && at != null) SongContextMenu(song, at, onDismiss = { contextOpen = false }, onRemoveFromPlaylist = onRemoveFromPlaylist,
        onSelect = selection?.let { s -> { contextOpen = false; s.start(selectKey, song) } }) { SongPreview(song) }
    val playback by AppSettings.playback.collectAsState()
    // Liquid song start: the cover a tap starts this song from (null while that's off).
    val liquid = rememberLiquidSource(MaterialTheme.shapes.small)
    // The Poster layout's rows: roomier, the title a size up, a hairline under each from the
    // words to the edge, and the menu as three dots across, as on its album pages.
    val poster = posterLayout()
    val hairline = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.09f)
    // Toward the end of the line plays next, toward the start adds to the queue.
    val swipes = swipeToQueue && playback.swipeToQueue && !selecting
    // The first row that swipes both ways points the gesture out, once.
    val swipeTip = rememberTipTarget(
        com.opentune.data.tips.Tip.SWIPE_ROW,
        // Right-to-left layouts mirror the swipe: play next is then toward the left.
        if (androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl)
            "Swipe a song left to play it next, or right to add it to the queue."
        else "Swipe a song right to play it next, or left to add it to the queue.",
        enabled = swipes && onPlayNext != null && onAddToQueue != null && onSwipeRemove == null,
    )
    SwipeToQueueRow(
        title = song.title,
        onPlayNext = onPlayNext.takeIf { swipes },
        onAddToQueue = onAddToQueue.takeIf { (swipes || onSwipeRemove != null) && !selecting },
        modifier = modifier.fillMaxWidth()
            .readyOnPress(song.takeUnless { selecting })
            .then(if (picked) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)) else Modifier)
            .tipAnchor(swipeTip),
        onRemove = onSwipeRemove.takeIf { !selecting },
        peek = tipShowing(swipeTip),
    ) { swipeActions ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(swipeActions)
                .menuAnchor(anchor, view)
                .menuClickable(onClick = {
                    if (selecting) selection!!.toggle(selectKey, song)
                    else {
                        liquid?.tap(song.videoId, song.thumbnailUrl.artworkAt(ROW_ART_PX))
                        onClick()
                    }
                }, onLongClick = {
                    if (selecting) selection!!.toggle(selectKey, song)
                    else if (hasMenu) {
                        haptics.press()
                        if (anchor.rect != null) contextOpen = true else menuOpen = true
                    }
                })
                .then(if (poster) Modifier.drawBehind {
                    val y = size.height - 0.5.dp.toPx()
                    drawLine(hairline, androidx.compose.ui.geometry.Offset(82.dp.toPx(), y), androidx.compose.ui.geometry.Offset(size.width - 16.dp.toPx(), y), 1.dp.toPx())
                } else Modifier)
                .padding(start = 16.dp, end = 4.dp, top = if (poster) 10.dp else 6.dp, bottom = if (poster) 10.dp else 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (leading != null) {
                if (liquid == null) leading() else Box(Modifier.liquidSource(liquid), contentAlignment = Alignment.Center) { leading() }
            } else {
                Box(Modifier.size(52.dp).liquidSource(liquid)) {
                    val cover = download?.takeIf { it.state == DownloadState.DONE }?.song?.thumbnailUrl
                        ?.let(Downloads::artForArtwork)
                    Artwork(cover ?: song.thumbnailUrl.artworkAt(ROW_ART_PX), Modifier.fillMaxSize())
                    ListenedBar(song.videoId, Modifier.align(Alignment.BottomCenter))
                    if (isCurrent) {
                        Box(
                            Modifier.fillMaxSize().clip(MaterialTheme.shapes.small).background(Color.Black.copy(alpha = 0.45f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            NowPlayingBars(playing = isPlaying, color = Color.White)
                        }
                    }
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    song.title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = if (poster) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge,
                    fontWeight = if (poster) FontWeight.Normal else FontWeight.Medium,
                    color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                )
                if (tag == null) {
                    SubtitleLine(
                        listOfNotNull(song.artist.takeIf { it.isNotBlank() }, song.durationText).joinToString(" • "),
                        explicit = song.isExplicit == true,
                    )
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        tag()
                        Spacer(Modifier.width(6.dp))
                        SubtitleLine(
                            listOfNotNull(song.artist.takeIf { it.isNotBlank() }, song.durationText).joinToString(" • "),
                            explicit = song.isExplicit == true,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                }
            }
            if (selecting) {
                SelectionTick(picked)
            } else {
                trailing()
                if (markDownload) download?.let { DownloadBadge(it.state, it.progress) }
                if (hasMenu) {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(ImageVector.vectorResource(if (poster) AppIcons.MoreHoriz else AppIcons.MoreVert), contentDescription = "More options")
                    }
                }
            }
        }
    }
}

/** The row as it shows lifted out over its long-press menu. */
@Composable
internal fun SongPreview(song: Song) {
    val playback by AppSettings.playback.collectAsState()
    val markedByYouTube by com.opentune.data.library.AiShieldStore.marked.collectAsState()
    val hiddenChannels by com.opentune.data.library.AiShieldStore.hidden.collectAsState()
    val allowed by com.opentune.data.library.AiShieldStore.allowed.collectAsState()
    val machineMade = playback.aiShield == "MARK" && com.opentune.data.library.AiShield.judge(
        song.title,
        song.artist,
        markedByYouTube = song.videoId in markedByYouTube,
        hiddenChannels = hiddenChannels,
        allowed = allowed,
        videoId = song.videoId,
    ) != com.opentune.data.library.AiVerdict.CLEAN
    Row(
        Modifier.fillMaxSize().padding(start = 14.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Artwork(song.thumbnailUrl.artworkAt(ROW_ART_PX), Modifier.size(52.dp))
        Column(Modifier.weight(1f)) {
            Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            SubtitleLine(listOfNotNull(song.artist.takeIf { it.isNotBlank() }, song.durationText).joinToString(" • "), explicit = song.isExplicit == true, machineMade = machineMade)
        }
        Icon(ImageVector.vectorResource(AppIcons.MoreVert), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** What a card's long press opens: a song's menu or an album's or playlist's. */
sealed interface CardMenu {
    class ForSong(val song: Song) : CardMenu
    class ForList(val list: MenuList) : CardMenu
}

/** A small mark on a row: a ring while downloading, a tick once saved. */
@Composable
fun DownloadBadge(state: DownloadState, progress: Float) {
    Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
        when (state) {
            DownloadState.DONE -> Icon(ImageVector.vectorResource(AppIcons.DownloadDone), "Downloaded", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
            DownloadState.FAILED -> Icon(ImageVector.vectorResource(AppIcons.ErrorOutline), "Download failed", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
            else -> CircularProgressIndicator(
                progress = { progress },
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
            )
        }
    }
}

/**
 * A shelf card as it shows lifted out over its long-press menu: the card's own
 * content, laid out exactly as in the shelf, so the copy that settles back lands
 * on the card without the cover or the text moving.
 */
@Composable
internal fun CardPreview(title: String, subtitle: String, thumbnailUrl: String?, type: BrowseType?, explicit: Boolean = false) {
    Column(Modifier.fillMaxSize().padding(CARD_INSET)) {
        ItemCardBody(title, subtitle, thumbnailUrl, type, explicit, Modifier, null)
    }
}

/** The inset of a shelf card's content, and the lifted card's corner that follows its cover's. */
internal val CARD_INSET = 6.dp
internal val CARD_LIFT_CORNER = CARD_INSET + 16.dp

/** A shelf card's cover, title and subtitle, shared by the card and its lifted copy. */
@Composable
private fun ColumnScope.ItemCardBody(
    title: String,
    subtitle: String,
    thumbnailUrl: String?,
    type: BrowseType?,
    explicit: Boolean,
    imageModifier: Modifier,
    onArtLoaded: ((Boolean) -> Unit)?,
    /** On the cover itself, outside its frame (see [coverMorphCard]). */
    coverModifier: Modifier = Modifier,
) {
    val round = type == BrowseType.ARTIST
    // The Poster layout's cards: rounder covers resting on a soft shadow, the name a size up.
    val poster = posterLayout()
    val frame = cardFrame(type)
    Artwork(
        thumbnailUrl.artworkAt(CARD_ART_PX),
        Modifier.fillMaxWidth().aspectRatio(1f).then(coverModifier)
            .then(if (poster) Modifier.shadow(10.dp, frame, ambientColor = Color.Black.copy(alpha = 0.3f), spotColor = Color.Black.copy(alpha = 0.3f)) else Modifier),
        shape = frame,
        placeholder = when (type) {
            BrowseType.ARTIST -> ImageVector.vectorResource(AppIcons.Person)
            BrowseType.ALBUM -> ImageVector.vectorResource(AppIcons.Album)
            BrowseType.PLAYLIST -> ImageVector.vectorResource(AppIcons.PlaylistPlay)
            else -> ImageVector.vectorResource(AppIcons.MusicNote)
        },
        imageModifier = imageModifier,
        onLoaded = onArtLoaded,
    )
    Spacer(Modifier.height(if (poster) 10.dp else 8.dp))
    Text(
        title,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        style = if (poster) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall,
        textAlign = if (round) TextAlign.Center else TextAlign.Start,
        modifier = Modifier.fillMaxWidth(),
    )
    if (subtitle.isNotBlank() || explicit) {
        SubtitleLine(
            subtitle,
            explicit = explicit,
            style = MaterialTheme.typography.bodySmall,
            textAlign = if (round) TextAlign.Center else TextAlign.Start,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** The frame of a shelf card's cover: round for an artist, rounder in the Poster layout. */
@Composable
private fun cardFrame(type: BrowseType?): Shape =
    if (type == BrowseType.ARTIST) CircleShape else if (posterLayout()) AppShapes.medium else MaterialTheme.shapes.medium

/** A card in a horizontal shelf: square art (round for artists), title, subtitle. */
@Composable
fun ItemCard(
    title: String,
    subtitle: String,
    thumbnailUrl: String?,
    type: BrowseType?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = 156.dp,
    explicit: Boolean = false,
    /** Applied to the cover inside its frame, e.g. to move it (see livingArt). */
    imageModifier: Modifier = Modifier,
    /** Hears whether the cover has loaded (see [Artwork]). */
    onArtLoaded: ((Boolean) -> Unit)? = null,
    /** What a long press opens; nothing when null. */
    menu: CardMenu? = null,
    /** The id of the album or playlist page this card opens, for the page to grow out of its cover (see [CoverMorph]). */
    opens: String? = null,
) {
    val morph = rememberCoverMorph(opens, cardFrame(type))
    // A song's card (Liquid song start): the cover a tap starts it from (null while that's off).
    val liquid = if (menu is CardMenu.ForSong) rememberLiquidSource(cardFrame(type)) else null
    val tapped = if (liquid == null || menu !is CardMenu.ForSong) onClick else ({ liquid.tap(menu.song.videoId, thumbnailUrl.artworkAt(CARD_ART_PX)); onClick() })
    val open = if (morph == null) tapped else ({ morph.tap(); tapped() })
    val anchor = remember { MenuAnchor() }
    val view = androidx.compose.ui.platform.LocalView.current
    val haptics = rememberHaptics()
    var contextOpen by remember { mutableStateOf(false) }
    val at = anchor.rect
    if (contextOpen && at != null && menu != null) {
        val preview: @Composable () -> Unit = { CardPreview(title, subtitle, thumbnailUrl, type, explicit) }
        when (menu) {
            is CardMenu.ForSong -> SongContextMenu(menu.song, at, onDismiss = { contextOpen = false }, liftCorner = CARD_LIFT_CORNER, preview = preview)
            is CardMenu.ForList -> CollectionContextMenu(menu.list, at, onDismiss = { contextOpen = false }, liftCorner = CARD_LIFT_CORNER, preview = preview)
        }
    }
    Column(
        modifier = modifier
            .width(width)
            .menuAnchor(anchor, view)
            .clip(MaterialTheme.shapes.medium)
            .then(
                if (menu == null) Modifier.clickable(onClick = open)
                else Modifier.menuClickable(onClick = open, onLongClick = { haptics.press(); contextOpen = true }),
            )
            .padding(CARD_INSET),
    ) {
        ItemCardBody(title, subtitle, thumbnailUrl, type, explicit, imageModifier, onArtLoaded, Modifier.coverMorphCard(morph).liquidSource(liquid))
    }
}

@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    action: (@Composable () -> Unit)? = null,
    /** A smaller title where a page's sections sit under a bigger one; the app's usual size when null. */
    titleStyle: TextStyle? = null,
    /**
     * The Poster layout's hairline above the name. It parts this section from the one above, so
     * a section that opens its page or sheet leaves it out, rather than draw a line under nothing.
     */
    rule: Boolean = true,
) {
    if (posterLayout()) {
        // The Poster layout's section: a hairline across, the name in spaced capitals under it,
        // and its line, if any, in plain small type below.
        Column(modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 26.dp, bottom = 10.dp)) {
            if (rule) androidx.compose.material3.HorizontalDivider(Modifier.padding(end = 4.dp, bottom = 14.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    PosterCaps(com.opentune.ui.theme.tr(title), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Start)
                    if (!subtitle.isNullOrBlank()) Text(com.opentune.ui.theme.tr(subtitle), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                }
                action?.invoke()
            }
        }
        return
    }
    Row(
        modifier = modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            if (!subtitle.isNullOrBlank()) {
                Text(
                    com.opentune.ui.theme.tr(subtitle).uppercase(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(com.opentune.ui.theme.tr(title), style = titleStyle ?: MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        action?.invoke()
    }
}

/** A horizontally scrolling row of cards under a header. */
@Composable
fun <T> Shelf(
    title: String,
    items: List<T>,
    subtitle: String? = null,
    action: (@Composable () -> Unit)? = null,
    card: @Composable (T) -> Unit,
) {
    Column {
        SectionHeader(title, subtitle = subtitle, action = action)
        LazyRow(
            contentPadding = PaddingValues(horizontal = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            items(items) { card(it) }
        }
    }
}

/** Three bars bouncing out of phase; still when paused. */
@Composable
fun NowPlayingBars(playing: Boolean, color: Color, modifier: Modifier = Modifier) {
    val ui by com.opentune.data.settings.AppSettings.ui.collectAsState()
    if (playing && !ui.liteMode && !ui.reduceAnimation) {
        val transition = rememberInfiniteTransition(label = "bars")
        val heights = listOf(0, 180, 360).map { delay ->
            transition.animateFloat(
                initialValue = 0.25f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    tween(durationMillis = 420, delayMillis = delay, easing = LinearEasing),
                    RepeatMode.Reverse,
                ),
                label = "bar",
            )
        }
        Bars(color, modifier) { i -> heights[i].value }
    } else {
        // Still bars, and no animation asking for frames; uneven while playing, so it still shows.
        Bars(color, modifier) { i -> if (playing) listOf(0.55f, 1f, 0.75f)[i] else 0.3f }
    }
}

/** Three bars drawn at the given heights; read while drawing, so only the draw repeats. */
@Composable
private fun Bars(color: Color, modifier: Modifier, height: (Int) -> Float) {
    Canvas(modifier.size(20.dp)) {
        val gap = 3.dp.toPx()
        val w = (size.width - gap * 2) / 3
        val r = CornerRadius(2.dp.toPx())
        repeat(3) { i ->
            val h = size.height * height(i)
            drawRoundRect(color, Offset(i * (w + gap), size.height - h), Size(w, h), r)
        }
    }
}

/**
 * A skeleton block standing in for content that is loading: a soft band of
 * light sweeps across it. The band is placed by the block's position on
 * screen and one clock, so every skeleton on a page shines as one sheet
 * rather than each on its own. Still when animations are reduced.
 */
@Composable
fun Placeholder(modifier: Modifier = Modifier, shape: Shape = MaterialTheme.shapes.small) {
    val ui by com.opentune.data.settings.AppSettings.ui.collectAsState()
    val base = MaterialTheme.colorScheme.surfaceContainerHighest
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val sheen = Color.White.copy(alpha = if (dark) 0.07f else 0.55f)
    val screenPx = with(LocalDensity.current) { androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp.toPx() }
    var left by remember { mutableFloatStateOf(0f) }
    // Only here to redraw every frame; the band's place comes from the shared clock.
    // Still while the opening plays: its frames belong to the mark.
    val openingHold by OpeningGate.holding.collectAsState()
    val tick = if (ui.reduceAnimation || openingHold) null else rememberInfiniteTransition(label = "skeleton")
        .animateFloat(0f, 1f, infiniteRepeatable(tween(SHIMMER_MS.toInt(), easing = LinearEasing)), label = "tick")
    Box(
        modifier
            .onGloballyPositioned { left = it.positionInWindow().x }
            .clip(shape)
            .drawBehind {
                drawRect(base)
                if (tick == null) return@drawBehind
                tick.value
                val band = 220.dp.toPx()
                val phase = (android.os.SystemClock.uptimeMillis() % SHIMMER_MS) / SHIMMER_MS.toFloat()
                val x = -band + phase * (screenPx + band * 2) - left
                drawRect(
                    Brush.linearGradient(
                        0f to sheen.copy(alpha = 0f), 0.5f to sheen, 1f to sheen.copy(alpha = 0f),
                        start = androidx.compose.ui.geometry.Offset(x - band / 2, 0f),
                        end = androidx.compose.ui.geometry.Offset(x + band / 2, size.height * 0.35f),
                    ),
                )
            },
    )
}

private const val SHIMMER_MS = 1_500L

@Composable
fun ShelfPlaceholder() {
    Column(Modifier.padding(vertical = 12.dp)) {
        Placeholder(Modifier.padding(start = 16.dp).width(160.dp).height(22.dp))
        Row(Modifier.padding(start = 16.dp, top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            repeat(3) {
                Column {
                    Placeholder(Modifier.size(144.dp), MaterialTheme.shapes.medium)
                    Placeholder(Modifier.padding(top = 8.dp).width(110.dp).height(14.dp))
                }
            }
        }
    }
}

@Composable
fun SongRowPlaceholder() {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Placeholder(Modifier.size(52.dp))
        Column(Modifier.padding(start = 14.dp)) {
            Placeholder(Modifier.width(180.dp).height(14.dp))
            Placeholder(Modifier.padding(top = 6.dp).width(110.dp).height(12.dp))
        }
    }
}

/** Shown when a load fails: what happened, and a way to try again. */
@Composable
fun ErrorState(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    MessageState(
        icon = ImageVector.vectorResource(AppIcons.CloudOff),
        title = "Couldn't load this",
        modifier = modifier,
        message = message,
        action = { FilledTonalButton(onClick = onRetry) { Text("Try again") } },
    )
}

@Composable
fun MessageState(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    message: String? = null,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(72.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(34.dp))
        }
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        if (!message.isNullOrBlank()) {
            Text(
                message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
        action?.invoke()
    }
}

/**
 * Single-line text that scrolls when it doesn't fit, as on a car stereo. A
 * third of its width of space runs between the end and the start coming
 * round again, and both edges fade, so the two never read as one line
 * running into the next; text that fits sits still, unfaded.
 */
/**
 * Single-line text that scrolls when it doesn't fit, as on a car stereo. A
 * third of its width of space runs between the end and the start coming
 * round again; text that fits sits still, unfaded. The scroll is run here
 * rather than by basicMarquee, which never reports where it is: each edge
 * fades only while text is really cut there, so at rest the start of the
 * line is clear, and its fade returns as the line moves off it.
 */
/**
 * Single-line text that scrolls when it doesn't fit, as on a car stereo. A
 * third of its width of space runs between the end and the start coming
 * round again; text that fits sits still, unfaded. The scroll is run here
 * rather than by basicMarquee, which never reports where it is: each edge
 * fades only while text is really cut there, so at rest the start of the
 * line is clear, and its fade returns as the line moves off it.
 */
@Composable
fun MarqueeText(
    text: String,
    modifier: Modifier = Modifier,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyLarge,
    color: Color = Color.Unspecified,
) = MarqueeText(androidx.compose.ui.text.AnnotatedString(text), modifier, style, color)

@Composable
fun MarqueeText(
    text: androidx.compose.ui.text.AnnotatedString,
    modifier: Modifier = Modifier,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyLarge,
    color: Color = Color.Unspecified,
) {
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    androidx.compose.foundation.layout.BoxWithConstraints(modifier) {
        androidx.compose.runtime.CompositionLocalProvider(LocalTextDirectionHandled provides true) {
            val textWidth = remember(text, style) { measurer.measure(text, style, maxLines = 1, softWrap = false).size.width }
            // The text's own direction, not the layout's: an Arabic title in an
            // otherwise left-to-right screen still begins at the right, and its
            // marquee has to rest and run from there (see below).
            val rtl = remember(text) { isRtlText(text.text) }
            val overflows = constraints.hasBoundedWidth && textWidth > constraints.maxWidth
            if (!overflows) {
                Text(text, style = style, color = color, maxLines = 1)
            } else {
                val containerWidth = constraints.maxWidth
                val totalWidth = textWidth + containerWidth / 3
                val fade = with(androidx.compose.ui.platform.LocalDensity.current) { MARQUEE_FADE.toPx() }
                var phase by remember(text, containerWidth) { mutableFloatStateOf(0f) }
                val velocityPx = with(androidx.compose.ui.platform.LocalDensity.current) { 50.dp.toPx() }
                LaunchedEffect(text, style, containerWidth) {
                    while (true) {
                        // Resting at the start is a plain wait: frames are asked for only while the
                        // text moves, so a long title on screen doesn't keep the app drawing.
                        phase = 0f
                        kotlinx.coroutines.delay(1_500)
                        val start = androidx.compose.runtime.withFrameNanos { it }
                        var p = 0f
                        while (p < totalWidth) {
                            androidx.compose.runtime.withFrameNanos { frame ->
                                p = (frame - start) / 1e9f * velocityPx
                                phase = p.coerceAtMost(totalWidth.toFloat())
                            }
                        }
                    }
                }
                val leftCut by remember(text, containerWidth) { derivedStateOf { phase > 0.5f && phase < textWidth } }
                val rightCut by remember(text, containerWidth) { derivedStateOf { phase + containerWidth < textWidth || phase > totalWidth - containerWidth } }
                val leftFade by androidx.compose.animation.core.animateFloatAsState(if (if (rtl) rightCut else leftCut) 1f else 0f, androidx.compose.animation.core.tween(150), label = "marqueeLeftFade")
                val rightFade by androidx.compose.animation.core.animateFloatAsState(if (if (rtl) leftCut else rightCut) 1f else 0f, androidx.compose.animation.core.tween(150), label = "marqueeRightFade")
                androidx.compose.foundation.layout.Box(
                    Modifier
                        .fillMaxWidth()
                        .clipToBounds()
                        .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
                        .drawWithContent {
                            drawContent()
                            val edge = (fade / size.width).coerceIn(0f, 0.5f)
                            drawRect(
                                androidx.compose.ui.graphics.Brush.horizontalGradient(
                                    0f to Color.Black.copy(alpha = 1f - leftFade), edge to Color.Black, 1f - edge to Color.Black, 1f to Color.Black.copy(alpha = 1f - rightFade),
                                ),
                                blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
                            )
                        }
                ) {
                    Text(
                        text, style = style, color = color, maxLines = 1, softWrap = false,
                        modifier = Modifier
                            .wrapContentWidth(androidx.compose.ui.Alignment.Start, unbounded = true)
                            .offset { androidx.compose.ui.unit.IntOffset(if (rtl) (containerWidth - textWidth + phase).toInt() else -phase.toInt(), 0) }
                    )
                    Text(
                        text, style = style, color = color, maxLines = 1, softWrap = false,
                        modifier = Modifier
                            .wrapContentWidth(androidx.compose.ui.Alignment.Start, unbounded = true)
                            .offset { androidx.compose.ui.unit.IntOffset(if (rtl) (containerWidth - textWidth + phase - totalWidth).toInt() else (totalWidth - phase).toInt(), 0) }
                    )
                }
            }
        }
    }
}

/** How far in from each edge scrolling text fades. */
private val MARQUEE_FADE = 14.dp

/** Whether [text] runs right-to-left: its first strong letter decides, as the bidi algorithm would. */
internal fun isRtlText(text: String): Boolean {
    for (ch in text) {
        when (Character.getDirectionality(ch)) {
            Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return false
            Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return true
        }
    }
    return false
}

/**
 * combinedClickable for an item whose long press opens a menu. A tap ripples as usual;
 * a long press stops the ripple as the menu opens. Held through the menu, the ripple
 * was still fading on the item when the lifted copy settled back onto it.
 */
@Composable
fun Modifier.menuClickable(onClick: () -> Unit, onLongClick: (() -> Unit)?): Modifier {
    val pressed = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val shown = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val current = remember { arrayOfNulls<androidx.compose.foundation.interaction.PressInteraction.Press>(1) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    androidx.compose.runtime.LaunchedEffect(pressed) {
        pressed.interactions.collect { i ->
            when (i) {
                is androidx.compose.foundation.interaction.PressInteraction.Press -> { current[0] = i; shown.emit(i) }
                is androidx.compose.foundation.interaction.PressInteraction.Release ->
                    if (current[0] === i.press) { current[0] = null; shown.emit(i) }
                is androidx.compose.foundation.interaction.PressInteraction.Cancel ->
                    if (current[0] === i.press) { current[0] = null; shown.emit(i) }
                else -> shown.emit(i)
            }
        }
    }
    return this
        // The app's own: a ripple on a phone, the focus ring on a TV.
        .indication(shown, androidx.compose.foundation.LocalIndication.current)
        .combinedClickable(
            interactionSource = pressed,
            indication = null,
            onLongClick = onLongClick?.let { long ->
                {
                    current[0]?.let { press ->
                        current[0] = null
                        scope.launch { shown.emit(androidx.compose.foundation.interaction.PressInteraction.Cancel(press)) }
                    }
                    long()
                }
            },
            onClick = onClick,
        )
}
