package com.opentune.ui.player

import com.opentune.ui.theme.AppShapes

import com.opentune.ui.components.posterGlass
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.onPlaced
import kotlinx.coroutines.flow.first
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.animation.core.spring
import com.opentune.ui.theme.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.opentune.ui.theme.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import com.opentune.data.lyrics.LyricLine
import com.opentune.data.lyrics.sungUntilMs
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.zIndex
import androidx.media3.common.Player
import com.opentune.data.lyrics.Lyrics
import com.opentune.data.model.ROW_ART_PX
import com.opentune.data.model.Song
import com.opentune.data.model.artworkAt
import com.opentune.data.settings.AppSettings
import com.opentune.playback.ShuffleMode
import com.opentune.playback.next
import com.opentune.ui.components.Haptics
import com.opentune.playback.SleepTimer
import com.opentune.ui.LyricsState
import com.opentune.ui.components.Artwork
import com.opentune.ui.components.FloatingDialog
import com.opentune.ui.components.NowPlayingBars
import com.opentune.ui.components.SheetButton
import com.opentune.ui.components.glass
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

private val QUEUE_ROW = 64.dp

/**
 * The queue inside the player: now playing, then what's next. Rows drag by
 * their handle (or a long press) to reorder; the move is sent once, on drop.
 * Shuffle from the player's button reorders the queue itself ([shuffled]), so rows still drag.
 * The player's own shuffle mode (from the notification, say) plays out of list order: no drag then.
 * Songs smart shuffle mixed in carry a small sparkle.
 */
@Composable
fun QueuePane(
    queue: List<Song>,
    currentIndex: Int,
    upNext: List<Int>,
    isPlaying: Boolean,
    shuffle: Boolean,
    onPlayIndex: (Int) -> Unit,
    onRemoveIndex: (Int) -> Unit,
    onMove: (Int, Int) -> Unit,
    modifier: Modifier = Modifier,
    smartShuffle: Boolean = false,
    /** Shuffled by reordering the queue: still in play order, so rows drag. */
    shuffled: Boolean = false,
    /** Apple Music's words for what comes after the queue. */
    appleWords: Boolean = false,
    repeatMode: Int = Player.REPEAT_MODE_OFF,
    /** Empties Up Next, the song playing keeps on. */
    onClearUpNext: () -> Unit = {},
) {
    // A song started on its own carries on with its radio even with AutoPlay off (see PlaybackService.radioWanted).
    val far = com.opentune.data.connect.Connect.controlling.collectAsState().value
    val autoplay = far?.state?.autoplay ?: AppSettings.playback.collectAsState().value.autoplay ||
            queue.count { it.queueTier != com.opentune.data.model.QueueTier.AUTOPLAY } == 1
    val haptics = com.opentune.ui.components.rememberHaptics()
    val rowPx = with(LocalDensity.current) { QUEUE_ROW.toPx() }
    // A local copy of the upcoming order, so a drag can move rows before the player hears of it.
    val order = remember { mutableStateListOf<Int>() }
    var dragging by remember { mutableStateOf<Int?>(null) }
    var dragStartPos by remember { mutableIntStateOf(0) }
    var dragStartOrder by remember { mutableStateOf(emptyList<Int>()) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    // Drag gestures outlive the list they started with (a row keeps its key
    // when the song ends and the queue moves on), so they read the latest.
    val currentUpNext by rememberUpdatedState(upNext)
    val currentOnMove by rememberUpdatedState(onMove)
    LaunchedEffect(upNext) {
        if (dragging == null) {
            order.clear()
            order.addAll(upNext)
        }
    }
    // Each row's key is its song and which copy of it this is, not its place in the queue: a
    // drop or a removal moves every place after it, and keyed by place, each of those rows
    // was dropped and made afresh, blinking out and back in, just as the drop landed.
    val rowKeys = remember(queue) { com.opentune.ui.library.songKeys(queue) }
    // The dropped row settles from where the finger left it into its place, rather than
    // jumping the last part of a row.
    val settleScope = androidx.compose.runtime.rememberCoroutineScope()
    val settle = remember { androidx.compose.animation.core.Animatable(0f) }
    var settlingKey by remember { mutableStateOf<String?>(null) }
    val list = rememberLazyListState()
    val canDrag = !shuffle
    // The held row passes over whole rows as its offset grows: each one it passes trades places with it.
    fun stepThrough(index: Int) {
        val at = order.indexOf(index)
        if (at < 0) return
        val steps = (dragOffset / rowPx).roundToInt()
        val target = (at + steps).coerceIn(0, order.lastIndex)
        if (target != at) {
            // The list keeps its place by the first row on screen's key. Held near the top, that
            // row is often the held one: moved, the list scrolled after it, the row ran on past the
            // finger, and once its slot left the screen the list dropped it and the drag with it.
            // The list is kept where it is, by place, instead.
            list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
            order.add(target, order.removeAt(at))
            dragOffset -= (target - at) * rowPx
            haptics.tick()
        }
    }
    // A row held near the top or bottom of a long queue scrolls the list, faster the closer it
    // is to the edge. The row moves with the content as it scrolls, so it is carried back by the
    // same amount and stays under the finger, passing rows as the list goes by beneath it.
    val edgePx = with(LocalDensity.current) { QUEUE_ROW.toPx() * 1.2f }
    val maxSpeed = with(LocalDensity.current) { 1400.dp.toPx() }
    LaunchedEffect(dragging) {
        val held = dragging ?: return@LaunchedEffect
        val key = "q" + rowKeys.getOrElse(held) { "$held" }
        var last = 0L
        while (dragging == held) {
            val now = androidx.compose.runtime.withFrameNanos { it }
            val dt = if (last == 0L) 0f else ((now - last) / 1_000_000_000f).coerceAtMost(0.05f)
            last = now
            val info = list.layoutInfo
            val row = info.visibleItemsInfo.firstOrNull { it.key == key } ?: continue
            val top = row.offset + dragOffset
            val bottom = top + row.size
            val start = info.viewportStartOffset.toFloat()
            val end = info.viewportEndOffset.toFloat()
            val speed = when {
                top < start + edgePx -> -maxSpeed * ((start + edgePx - top) / edgePx).coerceIn(0f, 1f)
                bottom > end - edgePx -> maxSpeed * ((bottom - (end - edgePx)) / edgePx).coerceIn(0f, 1f)
                else -> 0f
            }
            if (speed == 0f || dt == 0f) continue
            val moved = list.scrollBy(speed * dt)
            if (moved != 0f) {
                dragOffset += moved
                stepThrough(held)
            }
        }
    }

    // The songs already played (before the current one in the queue, and not still to come),
    // folded away under one row: open it to see them, tap one to play it again.
    val played = remember(queue.size, currentIndex, upNext) {
        val ahead = upNext.toHashSet()
        (0 until currentIndex.coerceAtMost(queue.size)).filter { it !in ahead }
    }
    var playedOpen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

    LazyColumn(modifier, state = list, contentPadding = PaddingValues(bottom = 12.dp)) {
        if (played.isNotEmpty()) {
            item(key = "played-label") {
                Row(
                    Modifier.fillMaxWidth().clip(AppShapes.small)
                        .clickable(onClickLabel = if (playedOpen) "Hide played songs" else "Show played songs") { playedOpen = !playedOpen }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        com.opentune.i18n.Tr.f("Played · {0}", played.size),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        ImageVector.vectorResource(if (playedOpen) AppIcons.KeyboardArrowUp else AppIcons.KeyboardArrowDown),
                        null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (playedOpen) itemsIndexed(played, key = { _, index -> "p" + rowKeys.getOrElse(index) { "$index" } }) { _, index ->
                val song = queue.getOrNull(index) ?: return@itemsIndexed
                Box(Modifier.animateItem().graphicsLayer { alpha = 0.7f }) {
                    QueueRow(song, isCurrent = false, isPlaying = false, handle = false, onClick = { onPlayIndex(index) }, onRemove = { onRemoveIndex(index) })
                }
            }
        }
        queue.getOrNull(currentIndex)?.let { current ->
            item(key = "now-label") { PaneLabel("Now playing") }
            item(key = "now") {
                QueueRow(current, isCurrent = true, isPlaying = isPlaying, handle = false, onClick = {}, onRemove = null)
            }
        }
        item(key = "autoplay") {
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(ImageVector.vectorResource(AppIcons.AllInclusive), null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurface)
                Column(Modifier.weight(1f).padding(start = 14.dp)) {
                    Text(if (appleWords && autoplay && repeatMode == Player.REPEAT_MODE_OFF && !shuffle && !shuffled && !smartShuffle) "AutoPlay" else "Up next",
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        when {
                            repeatMode == Player.REPEAT_MODE_ONE -> "This song will repeat"
                            repeatMode == Player.REPEAT_MODE_ALL -> "The queue will repeat"
                            shuffle -> "Shuffled · turn shuffle off to reorder"
                            shuffled -> "Shuffled · drag to change the order"
                            smartShuffle -> "Smart shuffle · similar songs are marked with a sparkle"
                            autoplay && appleWords -> "Similar music will keep playing"
                            autoplay -> "Similar music keeps playing after these"
                            else -> "Playback stops after these"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                QueueMenu(
                    songs = remember(queue, currentIndex, upNext) {
                        (listOf(currentIndex) + upNext).mapNotNull { queue.getOrNull(it) }.filter { keepsInPlaylist(it.videoId) }
                    },
                    canClear = upNext.isNotEmpty(),
                    onClear = onClearUpNext,
                )
            }
        }
        itemsIndexed(order, key = { _, index -> "q" + rowKeys.getOrElse(index) { "$index" } }) { pos, index ->
            val song = queue.getOrNull(index) ?: return@itemsIndexed
            val isDragged = dragging == index
            val rowKey = rowKeys.getOrElse(index) { "$index" }
            val settling = settlingKey == rowKey
            val currentRowKey by rememberUpdatedState(rowKey)
            val lift by animateFloatAsState(if (isDragged) 1.03f else 1f, label = "lift")
            Box(
                Modifier
                    .zIndex(if (isDragged || settling) 1f else 0f)
                    .graphicsLayer {
                        translationY = if (isDragged) dragOffset else if (settlingKey == rowKey) settle.value else 0f
                        scaleX = lift
                        scaleY = lift
                    }
                    // Held or settling, the row is placed by the drag and the settle alone.
                    .then(if (isDragged || settling) Modifier else Modifier.animateItem())
                    .then(
                        if (!canDrag) Modifier else Modifier.pointerInput(index) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = {
                                    haptics.press()
                                    dragging = index
                                    dragStartPos = order.indexOf(index)
                                    dragStartOrder = order.toList()
                                    dragOffset = 0f
                                },
                                onDragEnd = {
                                    val from = dragStartPos
                                    val to = order.indexOf(index)
                                    val move = queueDragMove(dragStartOrder, from, to, currentUpNext)
                                    if (move != null) currentOnMove(move.first, move.second)
                                    // Nothing moved (let go short of another row, too): the rows go back to Up next
                                    // as it is now. It may have moved on while the row was held (the song ended, radio
                                    // came in), which the rows don't follow mid-drag; kept as they were, they went on
                                    // listing the song now playing as still to come until the queue next changed.
                                    else if (order.toList() != currentUpNext) { order.clear(); order.addAll(currentUpNext) }
                                    // From where the finger let go into the row's place.
                                    val left = dragOffset
                                    val key = currentRowKey
                                    if (left != 0f) settlingKey = key
                                    dragging = null
                                    dragOffset = 0f
                                    // Undispatched, so the row is at [left] in the same frame the drag lets go of it.
                                    if (left != 0f) settleScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                                        settle.snapTo(left)
                                        settlingKey = key
                                        try {
                                            settle.animateTo(0f, spring(dampingRatio = 1f, stiffness = 700f))
                                        } finally {
                                            if (settlingKey == key) settlingKey = null
                                        }
                                    }
                                },
                                onDragCancel = {
                                    order.clear(); order.addAll(currentUpNext)
                                    dragging = null
                                    dragOffset = 0f
                                },
                            ) { change, amount ->
                                change.consume()
                                dragOffset += amount.y
                                stepThrough(index)
                            }
                        },
                    ),
            ) {
                Column {
                    QueueRow(song, isCurrent = false, isPlaying = false, handle = canDrag, onClick = { onPlayIndex(index) }, onRemove = { onRemoveIndex(index) })
                }
            }
            if (pos == order.lastIndex) Spacer(Modifier.height(8.dp))
        }
    }
}

/**
 * The queue move (from, to, as queue indices) for an Up Next row dragged from place [from] to
 * place [to] of [started], the rows as they were when the drag began; null when the queue has
 * moved on under the finger so far that either row has left [upNext]. Read from the rows as
 * they are at the drop, a song ending mid-drag moved the wrong row, or read past the end of
 * the list and closed the app.
 */
internal fun queueDragMove(started: List<Int>, from: Int, to: Int, upNext: List<Int>): Pair<Int, Int>? {
    val moved = started.getOrNull(from) ?: return null
    val onto = started.getOrNull(to) ?: return null
    if (moved == onto || moved !in upNext || onto !in upNext) return null
    return moved to onto
}

/**
 * Whether a song in the queue can go into a playlist: a radio station, a podcast episode or an
 * audiobook chapter can't. Songs on this phone or your own server can, in a playlist here.
 */
internal fun keepsInPlaylist(id: String): Boolean =
    !id.startsWith("pod:") && !id.startsWith("book:") && !com.opentune.data.radio.Radio.isRadio(id)

/**
 * The queue's ⋯ menu: save the song playing and everything after it as a playlist, or clear Up
 * next. Clearing is for this device's own queue only, so it's left out while controlling another.
 */
@Composable
private fun QueueMenu(songs: List<Song>, canClear: Boolean, onClear: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf<List<Song>?>(null) }
    val remote by com.opentune.data.connect.Connect.controlling.collectAsState()
    val clearable = canClear && remote == null
    if (songs.isEmpty() && !clearable) return
    Box {
        IconButton(onClick = { open = true }) {
            Icon(ImageVector.vectorResource(AppIcons.MoreVert), com.opentune.ui.theme.tr("Queue options"), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        androidx.compose.material3.DropdownMenu(open, { open = false }, shape = AppShapes.large) {
            if (songs.isNotEmpty()) androidx.compose.material3.DropdownMenuItem(
                text = { Text(com.opentune.ui.theme.tr("Save queue as playlist")) },
                leadingIcon = { Icon(ImageVector.vectorResource(AppIcons.PlaylistAdd), null) },
                onClick = { open = false; saving = songs },
            )
            if (clearable) androidx.compose.material3.DropdownMenuItem(
                text = { Text(com.opentune.ui.theme.tr("Clear Up next")) },
                leadingIcon = { Icon(ImageVector.vectorResource(AppIcons.DeleteSweep), null) },
                onClick = { open = false; onClear() },
            )
        }
    }
    saving?.let { these ->
        com.opentune.ui.components.AddAllToPlaylistDialog(these, onDismiss = { saving = null }, onDone = { saving = null })
    }
}

@Composable
private fun PaneLabel(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp, bottom = 6.dp))
}

@Composable
private fun QueueRow(song: Song, isCurrent: Boolean, isPlaying: Boolean, handle: Boolean, onClick: () -> Unit, onRemove: (() -> Unit)?) {
    Row(
        Modifier.fillMaxWidth().height(QUEUE_ROW).clip(AppShapes.small).clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (handle) Icon(ImageVector.vectorResource(AppIcons.DragHandle), "Drag to reorder", Modifier.padding(end = 10.dp).size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.size(50.dp)) {
            Artwork(song.thumbnailUrl.artworkAt(ROW_ART_PX), Modifier.fillMaxHeight().width(50.dp), AppShapes.extraSmall)
        }
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (song.smartShuffle) {
                    Icon(ImageVector.vectorResource(AppIcons.AutoAwesome), "Added by smart shuffle", Modifier.padding(end = 6.dp).size(16.dp), tint = MaterialTheme.colorScheme.primary)
                }
                // Songs queued by hand stay next whatever is started; autoplay's come after everything.
                when (song.queueTier) {
                    com.opentune.data.model.QueueTier.USER ->
                        Icon(ImageVector.vectorResource(AppIcons.PlaylistAdd), "Queued by you", Modifier.padding(end = 6.dp).size(16.dp), tint = MaterialTheme.colorScheme.primary)
                    com.opentune.data.model.QueueTier.AUTOPLAY ->
                        Icon(ImageVector.vectorResource(AppIcons.AllInclusive), "Added by autoplay", Modifier.padding(end = 6.dp).size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    com.opentune.data.model.QueueTier.CONTEXT -> Unit
                }
                Text(song.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(song.artist, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (isCurrent) NowPlayingBars(isPlaying, MaterialTheme.colorScheme.onSurface, Modifier.padding(horizontal = 12.dp))
        if (onRemove != null) {
            IconButton(onClick = onRemove) { Icon(ImageVector.vectorResource(AppIcons.Close), "Remove from queue", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

/** The line being sung right now, under the title; tap to open the lyrics. */
@Composable
fun LyricPreview(
    lyrics: LyricsState, position: () -> Long, onOpen: () -> Unit, modifier: Modifier = Modifier,
    /** Apple Music's look: plain grey words while they're found, no pill. */
    plain: Boolean = false,
) {
    // The position function changes with the lyrics offset; read the latest.
    val pos by rememberUpdatedState(position)
    // While the lyrics are being found, say so where the line will be.
    if (lyrics is LyricsState.Loading) {
        if (plain) FindingTheWords(modifier.padding(vertical = 6.dp)) else SettingUpBadge(modifier)
        return
    }
    val synced = (lyrics as? LyricsState.Found)?.lyrics as? Lyrics.Synced ?: return
    val line by remember(synced) {
        derivedStateOf {
            val p = pos()
            synced.lines.lastOrNull { it.startMs <= p && it.text.isNotBlank() } ?: synced.lines.firstOrNull { it.text.isNotBlank() }
        }
    }
    val current = line ?: return
    // Like the lyrics page: the words light as they're sung (the whole line at
    // once where only lines are timed), and the line dims once it's been sung
    // through an instrumental break before the next.
    val next = remember(synced, current) { synced.lines.getOrNull(synced.lines.indexOf(current) + 1) }
    val resting by remember(current, next) {
        derivedStateOf {
            val p = pos()
            val sungTo = current.sungUntilMs()
            p < current.startMs || (next != null && next.startMs - sungTo >= 5_000 && p > sungTo + 600)
        }
    }
    val alpha by androidx.compose.animation.core.animateFloatAsState(if (resting) 0.5f else 1f, label = "previewRest")
    // Reduced motion keeps the line still and ellipsized, as it always was.
    val still = AppSettings.ui.collectAsState().value.reduceAnimation
    Row(modifier.clip(AppShapes.small).clickable(onClick = onOpen).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        // Each new line flips in: up from below while the last one goes up and out.
        androidx.compose.animation.AnimatedContent(
            current,
            transitionSpec = {
                (androidx.compose.animation.slideInVertically(androidx.compose.animation.core.spring(dampingRatio = 0.9f, stiffness = 420f)) { it } + fadeIn(tween(240))) togetherWith
                        (androidx.compose.animation.slideOutVertically(tween(260)) { -it } + fadeOut(tween(200))) using
                        androidx.compose.animation.SizeTransform(clip = true)
            },
            label = "previewLine",
            modifier = Modifier.weight(1f, fill = false),
        ) { l ->
            if (still) {
                SungLine(l, pos, MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), Modifier.graphicsLayer { this.alpha = alpha })
            } else {
                TrackingLine(l, pos, MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), Modifier.graphicsLayer { this.alpha = alpha })
            }
        }
    }
}

/** How far into the room the sweep is kept while a long line slides: past the middle, so a little of what's coming stays in view. */
private const val SWEEP_KEEP_FRACTION = 0.62f

/** The sideways slide's follow time on a long line: a critically damped chase, so it trails the singing a little and never jumps. */
private const val SLIDE_FOLLOW_SEC = 0.32f

/** The follow time's budget as a share of the line's own span: a short line quickens the chase to the same share of itself, so the settle time fits inside the line however fast it is sung. */
private const val SLIDE_FOLLOW_SPAN_SHARE = 0.16f

/** A smoothstep of [x] clamped to 0..1: how a line-timed line's slide eases in and out. */
private fun smoothstep01(x: Float): Float {
    val t = x.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * The preview line where it's wider than its room: laid out whole instead of
 * ellipsized, and slid sideways as it's sung. The slide chases where the
 * singing has got to: the sweep's own front, kept a little past the middle
 * of the room, where the source timed the words; the line's own progress
 * through a smoothstep where it timed only the line. A critically damped
 * follow does the chasing, so the slide glides after a seek instead of
 * jumping, and the driver rests once it has settled instead of waking every
 * frame. While the line overflows, its ends dissolve, each following how
 * much of the line is hidden past it, so they ease in and out with the slide.
 * The chase aims where the singing will be one lag from now rather than
 * where it is: a damped follow trails a moving front by twice its follow
 * time, and on a fast line that trail used to swallow the line's tail
 * before it ever reached the room.
 */
@Composable
private fun TrackingLine(
    line: LyricLine,
    position: () -> Long,
    style: androidx.compose.ui.text.TextStyle,
    modifier: Modifier = Modifier,
) {
    val rtl = remember(line) { com.opentune.data.lyrics.readsRightToLeft(line) }
    val probe = remember(line) { SungLineProbe() }
    var full by remember(line) { mutableFloatStateOf(0f) }
    var room by remember { mutableFloatStateOf(0f) }
    val scroll = remember(line) { mutableFloatStateOf(0f) }
    val start = line.startMs
    val end = line.sungUntilMs()
    val karaoke = line.wordSynced && line.words.isNotEmpty()
    // This line's chase: the follow time budgeted as a share of the line's
    // own span, and the aim point one lag (twice the follow time) ahead of
    // the singing, which cancels the trail a damped chase keeps behind a
    // moving front.
    val followSec = minOf(SLIDE_FOLLOW_SEC, (end - start).coerceAtLeast(0L) / 1000f * SLIDE_FOLLOW_SPAN_SHARE).coerceAtLeast(0.08f)
    val leadMs = (2f * followSec * 1000f).toLong()

    // The slide's driver: one frame loop per line, chasing the target below.
    // It sleeps once it has settled — and while the song is paused, which
    // shows here as the position standing still — so an idle line costs
    // nothing, and a seek wakes it and is glided to, not jumped to.
    LaunchedEffect(line) {
        var value = 0f
        var velocity = 0f
        var placed = false
        var lastMs = -1L
        var lastPos = Long.MIN_VALUE
        while (true) {
            var settled = false
            var hasOverflow = false
            var posStill = false
            withFrameMillis { frameMs ->
                val dt = if (lastMs < 0L) 0.016f else ((frameMs - lastMs) / 1000f).coerceIn(0f, 0.064f)
                lastMs = frameMs
                val pos = position()
                posStill = pos == lastPos
                lastPos = pos
                val overflow = (full - room).coerceAtLeast(0f)
                hasOverflow = overflow > 0f
                val target = when {
                    overflow <= 0f || room <= 0f -> 0f
                    // The front's own place in the text, held at the keep
                    // fraction of the room from the end it's read from.
                    karaoke -> (probe.headAheadX - (if (rtl) 1f - SWEEP_KEEP_FRACTION else SWEEP_KEEP_FRACTION) * room).coerceIn(0f, overflow)
                    else -> {
                        val span = (end - start).toFloat()
                        val through = if (span <= 0f) {
                            if (pos >= start) 1f else 0f
                        } else {
                            (pos + leadMs - start) / span
                        }
                        // Nothing for the line's first tenth, the whole slide
                        // by eighty-five hundredths, eased at both ends.
                        val eased = smoothstep01((through - 0.1f) / 0.75f)
                        if (rtl) overflow * (1f - eased) else overflow * eased
                    }
                }
                if (!placed && full > 0f && room > 0f) {
                    // First measured frame: start where the song already is
                    // (the far end for a right-to-left line), never glide there.
                    value = target
                    velocity = 0f
                    placed = true
                    settled = true
                } else {
                    // The exact step of a critically damped spring over dt.
                    val omega = 1f / followSec
                    val y = value - target
                    val e = kotlin.math.exp(-omega * dt)
                    val tmp = (velocity + omega * y) * dt
                    value = target + (y + tmp) * e
                    velocity = (velocity - omega * tmp) * e
                    if (kotlin.math.abs(value - target) < 0.05f && kotlin.math.abs(velocity) < 1f) {
                        value = target
                        velocity = 0f
                        settled = true
                    }
                }
                if (value != scroll.floatValue) scroll.floatValue = value
            }
            if (settled && (!hasOverflow || posStill)) {
                lastMs = -1L
                delay(180)
            }
        }
    }

    Box(
        Modifier.fillMaxWidth().clipToBounds().onSizeChanged { room = it.width.toFloat() }
            .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val overflow = full - room
                if (overflow > 0f && room > 0f) {
                    val fade = 28.dp.toPx()
                    val shift = scroll.floatValue
                    // Each end's dissolve follows how much of the line is hidden
                    // past it, read from the slide itself so the two never
                    // disagree: the end already sung through grows in over the
                    // first fade's worth of slide, the end still to come melts
                    // away as the tail arrives.
                    val left = (shift / fade).coerceIn(0f, 1f)
                    val right = ((overflow - shift) / fade).coerceIn(0f, 1f)
                    if (left > 0f) {
                        drawRect(
                            brush = androidx.compose.ui.graphics.Brush.horizontalGradient(
                                listOf(androidx.compose.ui.graphics.Color.Black.copy(alpha = left), androidx.compose.ui.graphics.Color.Transparent),
                                startX = 0f,
                                endX = fade,
                            ),
                            blendMode = androidx.compose.ui.graphics.BlendMode.DstOut,
                        )
                    }
                    if (right > 0f) {
                        drawRect(
                            brush = androidx.compose.ui.graphics.Brush.horizontalGradient(
                                listOf(androidx.compose.ui.graphics.Color.Transparent, androidx.compose.ui.graphics.Color.Black.copy(alpha = right)),
                                startX = size.width - fade,
                                endX = size.width,
                            ),
                            blendMode = androidx.compose.ui.graphics.BlendMode.DstOut,
                        )
                    }
                }
            },
    ) {
        SungLine(
            line, position, style,
            modifier
                // Measured without a width limit, so the line lays out whole;
                // the box above is its room, and only the room is reported on.
                .layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints.copy(maxWidth = androidx.compose.ui.unit.Constraints.Infinity))
                    layout(minOf(placeable.width, constraints.maxWidth), placeable.height) { placeable.placeRelative(if (rtl) constraints.maxWidth - placeable.width else 0, 0) }
                }
                .onSizeChanged { full = it.width.toFloat() }
                .graphicsLayer { translationX = -scroll.floatValue },
            probe = probe,
            probeLeadMs = leadMs,
        )
    }
}

/**
 * "Finding the words", while the lyrics are looked for: smaller and lighter
 * than the title and artist above, beside a lyrics mark, with a soft light
 * passing along it, so it reads as a passing state rather than more of the
 * song's details.
 */
@Composable
private fun FindingTheWords(modifier: Modifier = Modifier) {
    val ink = MaterialTheme.colorScheme.onSurface
    val still = AppSettings.ui.collectAsState().value.reduceAnimation
    val sweep = if (still) null else rememberInfiniteTransition(label = "finding").animateFloat(
        -1f, 2f, infiniteRepeatable(tween(1_800, easing = LinearEasing)), label = "findingSweep",
    )
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(PlayerIcons.Lyrics, null, Modifier.size(16.dp), tint = ink.copy(alpha = 0.55f))
        Spacer(Modifier.width(8.dp))
        var width by remember { mutableFloatStateOf(1f) }
        val at = sweep?.value ?: 0.5f
        Text(
            "Finding the words…",
            Modifier.onSizeChanged { width = it.width.toFloat().coerceAtLeast(1f) },
            style = MaterialTheme.typography.labelLarge.copy(
                letterSpacing = 0.4.sp,
                fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                // A band of light two thirds of the text wide, crossing it again and again.
                brush = if (still) androidx.compose.ui.graphics.SolidColor(ink.copy(alpha = 0.55f)) else Brush.horizontalGradient(
                    listOf(ink.copy(alpha = 0.42f), ink.copy(alpha = 0.95f), ink.copy(alpha = 0.42f)),
                    startX = at * width - width / 3f, endX = at * width + width / 3f,
                ),
            ),
        )
    }
}

/** A round glass button that lights up while its mode is on. */
@Composable
fun GlassToggle(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit, size: androidx.compose.ui.unit.Dp = 52.dp) {
    if (com.opentune.ui.theme.expressiveLook()) {
        ExpressiveToggle(icon, label, selected, onClick, size)
        return
    }
    val bg by animateColorAsState(if (selected) Color.White.copy(alpha = 0.22f) else Color.Transparent, BUTTON_SETTLE, label = "toggle")
    val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val scale = pressScale(press, selected)
    Box(
        Modifier.size(size).graphicsLayer { scaleX = scale.value; scaleY = scale.value }
            .clip(CircleShape).background(bg).clickable(press, androidx.compose.material3.ripple(), onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, Modifier.size(size * 0.5f))
    }
}

/** How a colour or size settles after a tap: quick, with no bounce past the mark. */
private val BUTTON_SETTLE = spring<Color>(dampingRatio = 1f, stiffness = 500f)

/**
 * A button's size under the finger: it gives a little while pressed and
 * springs back with a small overshoot, and a button that turns on gets a
 * brief swell, so taps feel answered rather than only recoloured.
 */
@Composable
private fun pressScale(press: androidx.compose.foundation.interaction.InteractionSource, selected: Boolean): androidx.compose.runtime.State<Float> {
    val pressed by press.collectIsPressedAsState()
    val swell = remember { androidx.compose.animation.core.Animatable(1f) }
    var first by remember { mutableStateOf(true) }
    LaunchedEffect(selected) {
        if (first) { first = false; return@LaunchedEffect }
        if (selected) {
            swell.animateTo(1.08f, spring(dampingRatio = 1f, stiffness = 900f))
            swell.animateTo(1f, spring(dampingRatio = 0.55f, stiffness = 500f))
        }
    }
    val target = if (pressed) 0.88f else 1f
    val pressedScale = animateFloatAsState(target, spring(dampingRatio = if (pressed) 1f else 0.5f, stiffness = if (pressed) 1_200f else 450f), label = "press")
    return remember { derivedStateOf { pressedScale.value * swell.value } }
}

/**
 * One half (or third) of a pill of buttons: the whole segment is the button,
 * so a press, and the lit look when [selected], fill the segment, the pill's
 * own rounding shaping its outer end, rather than a circle round the icon.
 */
@Composable
fun PillButton(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit, width: androidx.compose.ui.unit.Dp = LocalPillSegmentWidth.current, enabled: Boolean = true) {
    // In the Material look a lit segment is filled with the secondary container, as a selected
    // segment of an Expressive button group is.
    val expressive = com.opentune.ui.theme.expressiveLook()
    val lit = if (expressive) MaterialTheme.colorScheme.secondaryContainer else Color.White.copy(alpha = 0.20f)
    val bg by animateColorAsState(if (selected) lit else Color.Transparent, BUTTON_SETTLE, label = "pillButton")
    val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val scale = pressScale(press, selected)
    val ink = if (expressive && selected) MaterialTheme.colorScheme.onSecondaryContainer else androidx.compose.material3.LocalContentColor.current
    Box(
        Modifier.fillMaxHeight().width(width).segmentFill(bg)
            // No ripple: its square wash isn't shaped by the pill, and one left behind when the
            // set stops taking taps mid-press stayed as a block over the pill's edge.
            .clickable(press, com.opentune.ui.components.FocusRing(androidx.compose.ui.graphics.RectangleShape), enabled = enabled, onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        // The segment's fill stays put in the pill; the icon is what gives under the finger.
        Icon(icon, label, Modifier.size(24.dp).graphicsLayer { scaleX = scale.value; scaleY = scale.value }, tint = ink)
    }
}

/**
 * Every segment of the player's pills is this wide, sleep and output as much as the queue's
 * shuffle and repeat, so the two sets are one size. At 76 dp three buttons came to 230 dp, and
 * on a narrow phone the pill ran in under the Lyrics and Queue buttons either side of it.
 */
internal val PILL_SEGMENT_WIDTH = 60.dp

/** A segment's width where the row is short of room for [PILL_SEGMENT_WIDTH] (a very narrow screen). */
internal val LocalPillSegmentWidth = androidx.compose.runtime.compositionLocalOf { PILL_SEGMENT_WIDTH }

/** The widest a segment can be for [count] of them, split by hairlines, to fit [room]. */
internal fun pillSegmentWidth(room: androidx.compose.ui.unit.Dp, count: Int): androidx.compose.ui.unit.Dp =
    if (count <= 0) PILL_SEGMENT_WIDTH
    else ((room - (count - 1).dp) / count).coerceIn(40.dp, PILL_SEGMENT_WIDTH)

/**
 * One pill that morphs between two sets of buttons, [first] and [second]
 * (shown when [second] is true). Its fill stretches or narrows straight to the
 * new set's width and takes its colour, and the buttons change over in a sweep
 * across it: each place in the pill turns from the old set to the new as the
 * edge passes, so there's always a full row of buttons, some old and some new,
 * and the two sets never show over each other. All of that is read from one
 * value each frame, so the parts can't drift apart, and a tap back mid-way
 * turns it round from where it is, at the speed it had. Only the set that's
 * coming in takes taps: each gets whether it's enabled.
 */
@Composable
fun MorphPill(
    second: Boolean,
    animate: Boolean,
    firstFill: Color,
    secondFill: Color,
    modifier: Modifier = Modifier,
    /** When the cover is flying, the pill follows that same transition clock. */
    progress: (() -> Float?)? = null,
    /** The Poster layout's clear glass on each set, in place of the two fills. */
    glass: Boolean = false,
    first: @Composable (enabled: Boolean) -> Unit,
    secondContent: @Composable (enabled: Boolean) -> Unit,
) {
    val morph = remember { androidx.compose.animation.core.Animatable(if (second) 1f else 0f) }
    // The caller's lambda is new on each of its recompositions; one watcher reads the latest,
    // rather than a watcher started again every time the player redraws.
    val driver by androidx.compose.runtime.rememberUpdatedState(progress)
    // While something else drives the pill, its own value follows along, so when that ends the
    // pill carries on from exactly where it was instead of jumping to a second animation's place.
    LaunchedEffect(Unit) {
        androidx.compose.runtime.snapshotFlow { driver?.invoke() }.collect { v -> if (v != null) morph.snapTo(v.coerceIn(0f, 1f)) }
    }
    LaunchedEffect(second, animate) {
        val target = if (second) 1f else 0f
        // Driven from outside: wait for that to finish, then settle from where it left off.
        androidx.compose.runtime.snapshotFlow { driver?.invoke() == null }.first { it }
        if (!animate) morph.snapTo(target) else morph.animateTo(target, androidx.compose.animation.core.tween(440, easing = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f)))
    }
    // Set while measuring, before this frame draws; onSizeChanged used to leave a blank frame.
    val widths = remember { FloatArray(2) }
    val currentProgress = { (driver?.invoke() ?: morph.value).coerceIn(0f, 1f) }
    androidx.compose.ui.layout.Layout(
        modifier = modifier.height(52.dp)
            // Clipped by the layer's own rounded outline, which the GPU does cheaply, not by a path
            // made and clipped to on every frame of the change.
            .graphicsLayer {
                val w = pillWidth(widths[0], widths[1], currentProgress())
                shape = PillOutline((size.width - w) / 2f, w)
                clip = true
            }
            .drawBehind {
                if (glass) return@drawBehind
                val p = currentProgress()
                val w = pillWidth(widths[0], widths[1], p)
                drawRoundRect(
                    androidx.compose.ui.graphics.lerp(firstFill, secondFill, pillEase(p)),
                    topLeft = androidx.compose.ui.geometry.Offset((size.width - w) / 2f, 0f),
                    size = androidx.compose.ui.geometry.Size(w, size.height),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2f),
                )
            },
        content = {
            // Each set's lit end segments reach out to the pill's edge as it stretches or narrows:
            // stopping at their own ends, a lit button showed a second edge inside the pill's.
            fun overhang(i: Int): Float =
                (pillWidth(widths[0], widths[1], currentProgress()) - widths[i]) / 2f
            val backing = if (glass) Modifier.posterGlass(androidx.compose.foundation.shape.RoundedCornerShape(percent = 50)) else Modifier
            Box(Modifier.zIndex(if (second) 0f else 1f).sweepMask(old = true, set = 0, widths, currentProgress).then(backing)) {
                androidx.compose.runtime.CompositionLocalProvider(LocalPillOverhang provides { overhang(0) }) { first(!second) }
            }
            Box(Modifier.zIndex(if (second) 1f else 0f).sweepMask(old = false, set = 1, widths, currentProgress).then(backing)) {
                androidx.compose.runtime.CompositionLocalProvider(LocalPillOverhang provides { overhang(1) }) { secondContent(second) }
            }
        },
    ) { measurables, constraints ->
        val children = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        widths[0] = children[0].width.toFloat()
        widths[1] = children[1].width.toFloat()
        val width = constraints.constrainWidth(children.maxOf { it.width })
        val height = constraints.constrainHeight(children.maxOf { it.height })
        layout(width, height) {
            children.forEach { it.placeRelative((width - it.width) / 2, (height - it.height) / 2) }
        }
    }
}

/** A morphing pill's outline: a capsule [width] wide from [left], as tall as the pill. */
private class PillOutline(private val left: Float, private val width: Float) : androidx.compose.ui.graphics.Shape {
    override fun createOutline(size: androidx.compose.ui.geometry.Size, layoutDirection: androidx.compose.ui.unit.LayoutDirection, density: androidx.compose.ui.unit.Density) =
        androidx.compose.ui.graphics.Outline.Rounded(
            androidx.compose.ui.geometry.RoundRect(left, 0f, left + width, size.height, androidx.compose.ui.geometry.CornerRadius(size.height / 2f)),
        )
}

/**
 * Shows one set of a morphing pill only where the sweep says: the old set ahead of the
 * edge, the new one behind it. Measured across the pill as it is this frame, from its left
 * end (0) to its right (1). Not drawn at all while nothing of it shows, and no off-screen
 * buffer while all of it does.
 */
private fun Modifier.sweepMask(old: Boolean, set: Int, widths: FloatArray, progress: () -> Float): Modifier = this
    .graphicsLayer {
        val p = settled(progress())
        val whole = if (old) p <= 0f else p >= 1f
        val none = if (old) p >= 1f else p <= 0f
        alpha = if (none) 0f else 1f
        compositingStrategy = if (whole || none) androidx.compose.ui.graphics.CompositingStrategy.Auto
        else androidx.compose.ui.graphics.CompositingStrategy.Offscreen
    }
    .drawWithContent {
        val p = settled(progress())
        if (if (old) p >= 1f else p <= 0f) return@drawWithContent
        drawContent()
        if (if (old) p <= 0f else p >= 1f) return@drawWithContent
        // The pill's ends this frame, in this set's own coordinates (both are centred).
        val w = pillWidth(widths[0], widths[1], p)
        val start = (widths[set] - w) / 2f
        val stops = Array(SWEEP_SAMPLES + 1) { i ->
            val u = i / SWEEP_SAMPLES.toFloat()
            u to androidx.compose.ui.graphics.Color.Black.copy(alpha = if (old) sweepOld(p, u) else sweepNew(p, u))
        }
        drawRect(
            androidx.compose.ui.graphics.Brush.horizontalGradient(*stops, startX = start, endX = start + w),
            blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
        )
    }

/**
 * The sweep's progress with its last sliver at either end counted as done, so a change that
 * stops a hair short of its end never leaves a faint copy of the other set, its lit
 * button included, showing through.
 */
private fun settled(p: Float): Float = when {
    p <= 0.004f -> 0f
    p >= 0.996f -> 1f
    else -> p
}

/** How far a morphing pill's outline reaches past the set of buttons inside it, each side, in px. */
internal val LocalPillOverhang = androidx.compose.runtime.staticCompositionLocalOf<() -> Float> { { 0f } }

/**
 * A segment's lit fill. At either end of its pill it reaches on out to the pill's outline
 * while a morphing pill is wider than the segments, so a lit end button and the pill share
 * one edge all the way through the change.
 */
@Composable
internal fun Modifier.segmentFill(color: Color): Modifier {
    val overhang = LocalPillOverhang.current
    // At the start or end of its row: set as it's placed, read as it's drawn.
    val ends = remember { BooleanArray(2) }
    return this
        .onPlaced { c ->
            val parent = c.parentLayoutCoordinates ?: return@onPlaced
            val x = c.positionInParent().x
            ends[0] = x <= 0.5f
            ends[1] = parent.size.width - (x + c.size.width) <= 0.5f
        }
        .drawBehind {
            if (color.alpha <= 0f) return@drawBehind
            val o = overhang().coerceAtLeast(0f)
            val l = if (ends[0]) o else 0f
            val r = if (ends[1]) o else 0f
            drawRect(color, androidx.compose.ui.geometry.Offset(-l, 0f), androidx.compose.ui.geometry.Size(size.width + l + r, size.height))
        }
}

/*
 * The pill's morph, as shares of the way from the first set (0) to the second (1). Its width
 * and colour go straight from one to the other. The buttons change over in a sweep from left
 * to right (and back the same way on the return): ahead of the edge the old set, behind it
 * the new, with a soft edge [SWEEP_FEATHER] of the pill wide and, between the two, a sliver
 * [SWEEP_GAP] wide where neither shows, so no place in the pill ever shows both sets at once
 * (they used to cross-fade over each other, a jumble of both sets' icons half-way).
 */
private const val SWEEP_FEATHER = 0.22f
private const val SWEEP_GAP = 0.03f
private const val SWEEP_SAMPLES = 24

private fun smooth(edge0: Float, edge1: Float, x: Float): Float =
    ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }

/** Ease in and out: the pill's own width and colour change, and the sweep's pace. */
internal fun pillEase(p: Float): Float = smooth(0f, 1f, p)
/** Where the old set's edge is, across the pill (0 its left end, 1 its right). */
private fun sweepEdge(p: Float): Float =
    -SWEEP_FEATHER + (1f + 2f * SWEEP_FEATHER + SWEEP_GAP) * pillEase(p)
/** How much of the old set shows at [u] across the pill. */
internal fun sweepOld(p: Float, u: Float): Float = sweepEdge(p).let { e -> smooth(e, e + SWEEP_FEATHER, u) }
/** How much of the new set shows at [u] across the pill. */
internal fun sweepNew(p: Float, u: Float): Float = (sweepEdge(p) - SWEEP_GAP).let { e -> 1f - smooth(e - SWEEP_FEATHER, e, u) }
/** The pill's width: straight from one set's width to the other's. */
internal fun pillWidth(from: Float, to: Float, p: Float): Float = androidx.compose.ui.util.lerp(from, to, pillEase(p))

/**
 * Shuffle, repeat and autoplay in one glass pill, split by hairlines. Each
 * has a feel of its own under the finger (see [Haptics.Pattern]) and a small
 * motion of its own as it changes.
 */
@Composable
fun ModesPill(
    shuffle: ShuffleMode,
    smartShuffleAvailable: Boolean,
    repeatMode: Int,
    onShuffle: () -> Unit,
    onRepeat: () -> Unit,
    /** False where the caller draws the pill's fill itself (a fill that morphs between pills). */
    filled: Boolean = true,
    /** False while it's fading out of a morphing pill, so taps go to what's coming in. */
    enabled: Boolean = true,
) {
    // With another device playing, its autoplay.
    val far by com.opentune.data.connect.Connect.controlling.collectAsState()
    val autoplay = far?.state?.autoplay ?: AppSettings.playback.collectAsState().value.autoplay
    val haptics = com.opentune.ui.components.rememberHaptics()
    val context = LocalContext.current
    val shape = AppShapes.extraLarge
    Row(
        // In a morphing pill the pill's own outline does the rounding, so the lit end segments can reach it.
        Modifier.height(52.dp).then(if (filled) Modifier.clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHigh) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Like repeat beside it, shuffle has a third state for a queue from a
        // playlist or album: off, shuffle, smart shuffle, then off again.
        PillSegment(
            ImageVector.vectorResource(AppIcons.Shuffle),
            when (shuffle) {
                ShuffleMode.OFF -> "Shuffle off"
                ShuffleMode.ON -> "Shuffle on"
                ShuffleMode.SMART -> "Smart shuffle"
            },
            shuffle != ShuffleMode.OFF,
            SegmentMotion.WIGGLE,
            badge = if (shuffle == ShuffleMode.SMART) ImageVector.vectorResource(AppIcons.AutoAwesome) else null,
            enabled = enabled,
        ) {
            val next = shuffle.next(smartShuffleAvailable)
            haptics.pattern(if (next == ShuffleMode.OFF) Haptics.Pattern.OFF else Haptics.Pattern.SHUFFLE)
            // The new mode in a word, so the third state is clear.
            when {
                next == ShuffleMode.SMART -> "Smart shuffle: similar songs mixed in"
                // Once a run is enough to learn there's a third state.
                next == ShuffleMode.ON && smartShuffleAvailable && !smartHintShown -> { smartHintShown = true; "Shuffle on. Tap again for smart shuffle" }
                shuffle == ShuffleMode.SMART -> "Shuffle off. Added songs removed"
                else -> null
            }?.let { com.opentune.data.Pills.info(it, context) }
            onShuffle()
        }
        VerticalDivider(Modifier.height(30.dp), color = Color.White.copy(alpha = 0.18f))
        PillSegment(
            if (repeatMode == Player.REPEAT_MODE_ONE) ImageVector.vectorResource(AppIcons.RepeatOne) else ImageVector.vectorResource(AppIcons.Repeat),
            when (repeatMode) {
                Player.REPEAT_MODE_ONE -> "Repeat one"
                Player.REPEAT_MODE_ALL -> "Repeat all"
                else -> "Repeat off"
            },
            repeatMode != Player.REPEAT_MODE_OFF,
            SegmentMotion.SPIN,
            enabled = enabled,
        ) {
            // Off, then all, then one, then off again.
            haptics.pattern(
                when (repeatMode) {
                    Player.REPEAT_MODE_OFF -> Haptics.Pattern.REPEAT_ALL
                    Player.REPEAT_MODE_ALL -> Haptics.Pattern.REPEAT_ONE
                    else -> Haptics.Pattern.OFF
                },
            )
            onRepeat()
        }
        VerticalDivider(Modifier.height(30.dp), color = Color.White.copy(alpha = 0.18f))
        PillSegment(ImageVector.vectorResource(AppIcons.AllInclusive), "AutoPlay", autoplay, SegmentMotion.PULSE, enabled = enabled) {
            haptics.pattern(if (autoplay) Haptics.Pattern.OFF else Haptics.Pattern.AUTOPLAY)
            if (!com.opentune.data.connect.Connect.toggleAutoplay()) AppSettings.setAutoplay(!autoplay)
        }
    }
}

private enum class SegmentMotion { WIGGLE, SPIN, PULSE }

/** Whether the shuffle button has said, this run, that a second tap gives smart shuffle. */
private var smartHintShown = false

@Composable
private fun PillSegment(icon: ImageVector, label: String, active: Boolean, motion: SegmentMotion, badge: ImageVector? = null, enabled: Boolean = true, onClick: () -> Unit) {
    // In the Material look an active mode is a filled tonal segment, as in an Expressive button group.
    val expressive = com.opentune.ui.theme.expressiveLook()
    val lit = if (expressive) MaterialTheme.colorScheme.secondaryContainer else Color.White.copy(alpha = 0.20f)
    val litInk = if (expressive) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface
    val bg by animateColorAsState(if (active) lit else Color.Transparent, label = "seg")
    val fg by animateColorAsState(if (active) litInk else MaterialTheme.colorScheme.onSurfaceVariant, label = "segFg")
    val reduce = AppSettings.ui.collectAsState().value.reduceAnimation
    // Each change plays the segment's motion once: 0 at rest, through to 1 and back.
    val kick = remember { androidx.compose.animation.core.Animatable(0f) }
    var taps by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val segPress = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    LaunchedEffect(taps) {
        if (taps == 0 || reduce) return@LaunchedEffect
        kick.snapTo(0f)
        kick.animateTo(1f, androidx.compose.animation.core.tween(if (motion == SegmentMotion.SPIN) 520 else 420, easing = androidx.compose.animation.core.FastOutSlowInEasing))
        kick.snapTo(0f)
    }
    Box(
        Modifier.fillMaxHeight().width(LocalPillSegmentWidth.current).segmentFill(bg)
            .clickable(segPress, com.opentune.ui.components.FocusRing(androidx.compose.ui.graphics.RectangleShape), enabled = enabled) { taps++; onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon, label, tint = fg,
            modifier = Modifier.size(24.dp).graphicsLayer {
                val k = kick.value
                val wave = kotlin.math.sin(Math.PI.toFloat() * k)
                when (motion) {
                    // A quick side-to-side shake, the arrows crossing.
                    SegmentMotion.WIGGLE -> { rotationZ = kotlin.math.sin(k * 3f * 2f * Math.PI.toFloat()) * 14f * (1f - k); translationX = wave * 2.dp.toPx() }
                    // Once round, like the loop it is.
                    SegmentMotion.SPIN -> { rotationZ = 360f * k; val sc = 1f - 0.15f * wave; scaleX = sc; scaleY = sc }
                    // A heartbeat swell.
                    SegmentMotion.PULSE -> { val sc = 1f + 0.28f * wave; scaleX = sc; scaleY = sc }
                }
            },
        )
        // A small mark on the icon's corner for a mode's extra state.
        if (badge != null) {
            Icon(badge, null, tint = fg, modifier = Modifier.align(Alignment.Center).padding(start = 22.dp, bottom = 20.dp).size(13.dp))
        }
    }
}

/** Where the sound is going: a Bluetooth or USB device's name, headphones, or this phone's name. */
@Composable
fun rememberOutputDeviceName(): String {
    val context = LocalContext.current
    val am = remember { context.getSystemService(AudioManager::class.java) }
    var name by remember { mutableStateOf(outputName(context, am)) }
    DisposableEffect(am) {
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) { name = outputName(context, am) }
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) { name = outputName(context, am) }
        }
        am?.registerAudioDeviceCallback(cb, null)
        onDispose { am?.unregisterAudioDeviceCallback(cb) }
    }
    val cast by com.opentune.cast.Cast.session.collectAsState()
    return cast?.let { if (it.receiver == null) com.opentune.i18n.Tr.f("Connecting to {0}…", it.target.name) else com.opentune.i18n.Tr.f("Playing on {0}", it.target.name) } ?: name
}

private fun outputName(context: Context, am: AudioManager?): String {
    val devices = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
    fun named(vararg types: Int) = devices.firstOrNull { it.type in types }
    val bt = buildList {
        add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) { add(AudioDeviceInfo.TYPE_BLE_HEADSET); add(AudioDeviceInfo.TYPE_BLE_SPEAKER) }
    }.toIntArray()
    named(*bt)?.let { return it.productName?.toString()?.takeIf(String::isNotBlank) ?: "Bluetooth" }
    named(AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE)?.let { return it.productName?.toString()?.takeIf(String::isNotBlank) ?: "USB audio" }
    named(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET)?.let { return "Headphones" }
    return runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
        ?.takeIf { it.isNotBlank() } ?: "This phone"
}

/** Which kind of output the sound is going to, for the player's output button and the pipeline page. */
enum class OutputRoute { PHONE, HEADPHONES, BLUETOOTH, USB, CAST }

/** The icon for where the sound is going: earbuds for Bluetooth, headphones for a wire or USB. */
internal val OutputRoute.icon: ImageVector
    @Composable get() = when (this) {
        OutputRoute.CAST -> ImageVector.vectorResource(AppIcons.CastOutline)
        OutputRoute.BLUETOOTH -> PlayerIcons.Earbuds
        OutputRoute.HEADPHONES, OutputRoute.USB -> PlayerIcons.Headphones
        OutputRoute.PHONE -> ImageVector.vectorResource(AppIcons.SmartphoneOutline)
    }

/** True for anything you'd put over your ears: the button shows a headphone icon for these. */
val OutputRoute.isHeadset: Boolean get() = this == OutputRoute.HEADPHONES || this == OutputRoute.BLUETOOTH || this == OutputRoute.USB

/** The live output route, following device changes and casting. */
@Composable
fun rememberOutputRoute(): OutputRoute {
    val context = LocalContext.current
    val am = remember { context.getSystemService(AudioManager::class.java) }
    var route by remember { mutableStateOf(outputRoute(am)) }
    DisposableEffect(am) {
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) { route = outputRoute(am) }
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) { route = outputRoute(am) }
        }
        am?.registerAudioDeviceCallback(cb, null)
        onDispose { am?.unregisterAudioDeviceCallback(cb) }
    }
    val cast by com.opentune.cast.Cast.session.collectAsState()
    return if (cast != null) OutputRoute.CAST else route
}

private fun outputRoute(am: AudioManager?): OutputRoute {
    val devices = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
    fun has(vararg types: Int) = devices.any { it.type in types }
    val bt = buildList {
        add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) { add(AudioDeviceInfo.TYPE_BLE_HEADSET); add(AudioDeviceInfo.TYPE_BLE_SPEAKER) }
    }.toIntArray()
    return when {
        has(*bt) -> OutputRoute.BLUETOOTH
        has(AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE) -> OutputRoute.USB
        has(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET) -> OutputRoute.HEADPHONES
        else -> OutputRoute.PHONE
    }
}

/** What the sleep timer shows: off, minutes left, or "end of song". */
@Composable
fun sleepTimerLabel(): String? {
    val state by SleepTimer.state.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state) {
        while (state is SleepTimer.State.At) {
            com.opentune.playback.AppOnScreen.awaitShown()
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    return when (val s = state) {
        SleepTimer.State.Off -> null
        SleepTimer.State.EndOfTrack -> "Stops at end of song"
        is SleepTimer.State.At -> {
            val left = ((s.endsAtMs - now) / 1000).coerceAtLeast(0)
            com.opentune.i18n.Tr.t("Stops in %d:%02d").format(left / 60, left % 60)
        }
    }
}

