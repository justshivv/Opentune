package com.opentune.ui.player

import com.opentune.ui.theme.AppShapes

import androidx.compose.animation.togetherWith

import androidx.compose.foundation.layout.widthIn

import androidx.compose.foundation.border

import androidx.compose.ui.draw.shadow

import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import com.opentune.ui.theme.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opentune.data.lyrics.LyricGap
import com.opentune.data.lyrics.LyricLine
import com.opentune.data.lyrics.LyricWord
import com.opentune.data.lyrics.Romanizer
import com.opentune.data.lyrics.instrumentalGaps
import com.opentune.data.lyrics.VOICE_SECOND
import com.opentune.data.lyrics.VOICE_TOGETHER
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import com.opentune.data.lyrics.Lyrics
import com.opentune.data.lyrics.LyricsCredit
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.style.TextDecoration
import com.opentune.ui.LyricsState
import com.opentune.ui.components.MessageState
import com.opentune.ui.components.Placeholder
import com.opentune.ui.theme.LyricsTextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import com.opentune.data.settings.LyricsAnimation
import androidx.compose.runtime.collectAsState
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.LyricsAlign
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.snapshotFlow
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

@Composable
fun LyricsView(
    state: LyricsState,
    position: () -> Long,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    synced: Boolean = true,
    blur: Boolean = true,
    /** Long-press on a line: it's being sung now, so the song's lyrics move to match. */
    onSyncLine: ((Long) -> Unit)? = null,
    /** The song, for sharing its lines as a lyric card; no share button without it. */
    shareSong: com.opentune.data.model.Song? = null,
    /** The intent to play (true through a buffer stall), so the sync clock coasts rather than snapping back. */
    playing: () -> Boolean = { true },
    /** Rises on each seek or skip, so the sync clock takes those jumps cleanly. */
    seeks: () -> Long = { 0L },
    /** Out of sight, ready to come in: the words follow the song without being drawn on every frame. */
    parked: () -> Boolean = { false },
    /** Follow the player's existing focus timer and touch-to-reveal controls. */
    controlsVisible: Boolean = true,
    /** For a lyric video: the Canvas or animated cover the player found, and the song's lyrics offset. */
    shareCanvas: String? = null,
    shareMotion: com.opentune.data.covers.AppleMotionArt.Motion? = null,
    shareOffsetMs: Long = 0,
    /** Told whether a swipe down on the lines is the player's, and where they are (see [LyricsReach]). */
    reach: LyricsReach? = null,
) {
    // The song and its lines as they were when sharing began, so a song
    // change while the sheet is open can't mix one song's words with another's.
    var sharing by remember { mutableStateOf<Pair<com.opentune.data.model.Song, List<String>>?>(null) }
    var shareStartAt by remember { mutableStateOf(-1) }
    // Synced lines picked for a lyric card, by index; picking starts with a
    // long press on a line (or the share button) and ends with Cancel or Share.
    val syncedLines = ((state as? LyricsState.Found)?.lyrics as? Lyrics.Synced)?.lines
    val selection = remember(syncedLines) { androidx.compose.runtime.mutableStateListOf<Int>() }
    // The picked lines handed to the card sheet, frozen when Share was pressed.
    var sharingPicked by remember { mutableStateOf<Pair<com.opentune.data.model.Song, List<String>>?>(null) }
    // The same lines with their timing, for a lyric video; null for plain lyrics.
    var sharingTimed by remember { mutableStateOf<List<com.opentune.data.lyrics.LyricLine>?>(null) }
    // The translate-and-romanize sheet, opened from the page's translate button.
    var textSheet by remember { mutableStateOf(false) }
    // Settings › Keep the screen on for lyrics is held by the player, which knows when the
    // lyrics are the page in view: this view stays built, out of sight, behind the cover.
    if (reach != null) DisposableEffect(reach) { onDispose { reach.bounds = null } }
    Box(modifier.then(if (reach != null) Modifier.onGloballyPositioned { reach.bounds = it.boundsInRoot() } else Modifier)) {
        when (state) {
            is LyricsState.Loading -> Column(Modifier.padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                SettingUpBadge()
                listOf(0.8f, 0.6f, 0.9f, 0.5f, 0.7f).forEach {
                    Placeholder(Modifier.fillMaxWidth(it).height(28.dp), MaterialTheme.shapes.small)
                }
            }
            is LyricsState.NotFound -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                MessageState(ImageVector.vectorResource(AppIcons.Lyrics), "No lyrics for this one", message = "None of your lyrics sources has this track yet. You can change them in Settings › Lyrics sources.")
            }
            is LyricsState.Found -> when (val lyrics = state.lyrics) {
                is Lyrics.Synced ->
                    if (synced) SyncedLyrics(
                        lyrics.lines, position, onSeek, blur, lyrics.source, onSyncLine, playing, seeks, parked,
                        credit = lyrics.credit,
                        selection = selection.takeIf { shareSong != null },
                        onShareSelection = shareSong?.let { song ->
                            {
                                val pickedLines = selection.sorted().mapNotNull { lyrics.lines.getOrNull(it)?.takeIf { l -> l.text.isNotBlank() } }
                                val picked = pickedLines.map { it.text.trim() }
                                sharingTimed = pickedLines
                                if (picked.isNotEmpty()) sharingPicked = song to picked
                                selection.clear()
                            }
                        },
                        reach = reach,
                    )
                    else PlainLyrics(lyrics.lines.joinToString("\n") { it.text }, lyrics.source, note = null, reach = reach, credit = lyrics.credit)
                is Lyrics.Plain -> PlainLyrics(lyrics.text, lyrics.source, reach = reach, credit = lyrics.credit)
            }
        }
        val found = (state as? LyricsState.Found)?.lyrics
        if (found != null) {
            val haptics = com.opentune.ui.components.rememberHaptics()
            AnimatedVisibility(
                visible = controlsVisible,
                enter = fadeIn(tween(220)),
                exit = fadeOut(tween(360)),
                modifier = Modifier.align(Alignment.TopEnd).padding(top = 4.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // One sheet for the words themselves: romanized lines under another
                    // script, and a translation under every line.
                    val lyricsSettings = AppSettings.lyrics.collectAsState().value
                    LyricActionButton(ImageVector.vectorResource(AppIcons.Translate), "Translate or romanize lyrics", active = lyricsSettings.romanize || lyricsSettings.translateTo.isNotBlank()) {
                        haptics.tick()
                        textSheet = true
                    }
                    if (shareSong != null) {
                        // Lines with words in them (synced lyrics carry empty ones for the gaps), with
                        // their start times so the sheet can open on the line being sung.
                        val timed = remember(found) {
                            when (found) {
                                is Lyrics.Synced -> found.lines.filter { it.text.isNotBlank() }.map { it.text.trim() to it.startMs }
                                is Lyrics.Plain -> found.text.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { it to -1L }
                            }
                        }
                        val lines = remember(timed) { timed.map { it.first } }
                        LyricActionButton(ImageVector.vectorResource(AppIcons.FormatQuote), "Share lyrics") {
                            haptics.tick()
                            val now = position()
                            if (found is Lyrics.Synced && synced) {
                                // Start picking on the page itself, from the line being sung.
                                selection.clear()
                                selection.add(found.lines.indexOfLast { it.startMs <= now }.coerceAtLeast(0))
                            } else {
                                shareStartAt = if (found is Lyrics.Synced) timed.indexOfLast { it.second <= now } else -1
                                sharingTimed = (found as? Lyrics.Synced)?.lines?.filter { it.text.isNotBlank() }?.takeIf { synced }
                                sharing = shareSong to lines
                            }
                        }
                    }
                }
            }
        }
        // The action row may hide while the sheet is open; keep the sheet independent.
        sharing?.let { (song, shared) ->
            com.opentune.ui.share.LyricCardSheet(
                song, shared, startAt = shareStartAt, onDismiss = { sharing = null },
                timed = sharingTimed, offsetMs = shareOffsetMs, canvasUrl = shareCanvas, motion = shareMotion,
            )
        }
        sharingPicked?.let { (song, picked) ->
            com.opentune.ui.share.LyricCardSheet(
                song, picked, startAt = 0, onDismiss = { sharingPicked = null }, pickable = false,
                timed = sharingTimed, offsetMs = shareOffsetMs, canvasUrl = shareCanvas, motion = shareMotion,
            )
        }
        if (textSheet && found != null) {
            val sheetLines = when (found) {
                is Lyrics.Synced -> found.lines.map { it.text }
                is Lyrics.Plain -> found.text.lines()
            }
            LyricsTextSheet(sheetLines, synced = found is Lyrics.Synced, onDismiss = { textSheet = false })
        }
    }
}

/**
 * The pill floating over the lyrics while lines are being picked for a card: a
 * close button, how many lines are picked (or what to do when none are), and
 * Share in the accent, lit once there's something to share.
 */
@Composable
internal fun SelectionBar(count: Int, onCancel: () -> Unit, onShare: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val pill = AppShapes.extraLarge
    val ready = count > 0
    val shareFill by androidx.compose.animation.animateColorAsState(
        if (ready) scheme.primary else Color.White.copy(alpha = 0.12f), tween(220), label = "shareFill",
    )
    val shareInk by androidx.compose.animation.animateColorAsState(
        if (ready) scheme.onPrimary else Color.White.copy(alpha = 0.45f), tween(220), label = "shareInk",
    )
    Row(
        modifier
            .widthIn(max = 440.dp)
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .shadow(24.dp, pill, clip = false, ambientColor = Color.Black.copy(alpha = 0.5f), spotColor = Color.Black.copy(alpha = 0.5f))
            .clip(pill)
            .background(Color(0xEB16161A))
            .border(1.dp, androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.18f), Color.White.copy(alpha = 0.04f))), pill)
            .padding(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(48.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.10f)).clickable(onClick = onCancel),
            contentAlignment = Alignment.Center,
        ) { Icon(ImageVector.vectorResource(AppIcons.Close), com.opentune.ui.theme.tr("Cancel"), tint = Color.White, modifier = Modifier.size(22.dp)) }
        androidx.compose.animation.AnimatedContent(
            targetState = count,
            transitionSpec = {
                val up = targetState > initialState
                (androidx.compose.animation.slideInVertically { if (up) it / 2 else -it / 2 } + fadeIn(tween(180)))
                    .togetherWith(androidx.compose.animation.slideOutVertically { if (up) -it / 2 else it / 2 } + fadeOut(tween(140)))
            },
            label = "pickedCount",
            modifier = Modifier.weight(1f).padding(horizontal = 14.dp),
        ) { n ->
            Column {
                Text(
                    when (n) { 0 -> "Pick lines"; 1 -> "1 line selected"; else -> com.opentune.i18n.Tr.f("{0} lines selected", n) },
                    color = Color.White, style = MaterialTheme.typography.titleSmall,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, maxLines = 1,
                )
                Text(
                    if (n == 0) "Tap the lines to share" else "Tap a line again to leave it out",
                    color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.bodySmall, maxLines = 1,
                )
            }
        }
        Row(
            Modifier.height(48.dp).clip(CircleShape).background(shareFill)
                .clickable(enabled = ready, onClick = onShare).padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(ImageVector.vectorResource(AppIcons.IosShare), null, tint = shareInk, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(com.opentune.ui.theme.tr("Share"), color = shareInk, style = MaterialTheme.typography.titleSmall,
                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
        }
    }
}

/** A round translucent button on the lyrics page (romanize, share). Tinted when its state is on. */
@Composable
private fun LyricActionButton(icon: ImageVector, description: String, active: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.size(40.dp).clip(CircleShape)
            .background(if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.22f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, Modifier.size(20.dp), tint = if (active) MaterialTheme.colorScheme.primary else LocalContentColor.current)
    }
}

@Composable
private fun PlainLyrics(text: String, source: String, note: String? = "These lyrics aren't synced to the music.", reach: LyricsReach? = null, credit: LyricsCredit? = null) {
    val scroll = rememberScrollState()
    // Nothing to follow here: a swipe down is the player's once the words are back at their top.
    if (reach != null) DisposableEffect(reach, scroll) {
        reach.swipeDownIsPlayers = { !scroll.canScrollBackward }
        reach.atTop = { !scroll.canScrollBackward }
        onDispose { reach.reset() }
    }
    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(vertical = 24.dp)) {
        if (note != null) {
            Text(
                note,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 16.dp),
            )
        }
        val style = lyricsStyle()
        val romanize = AppSettings.lyrics.collectAsState().value.romanize
        val romanized by androidx.compose.runtime.produceState<List<String?>>(emptyList(), text, romanize) {
            if (!romanize) { value = emptyList(); return@produceState }
            val texts = text.lines()
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { Romanizer.lines(texts) }
            // Japanese with kanji: the offline reading first, then the full one when it arrives.
            if (com.opentune.data.lyrics.JapaneseReadings.wanted(texts)) {
                com.opentune.data.lyrics.JapaneseReadings.lines(texts)?.let { read -> value = read.mapIndexed { i, r -> r ?: value.getOrNull(i) } }
            }
        }
        val translateTo = AppSettings.lyrics.collectAsState().value.translateTo
        val translated by androidx.compose.runtime.produceState<List<String?>>(emptyList(), text, translateTo) {
            if (translateTo.isBlank()) { value = emptyList(); return@produceState }
            value = com.opentune.data.lyrics.LyricsTranslator.translate(text.lines(), translateTo).getOrDefault(emptyList())
        }
        val dimmed = MaterialTheme.colorScheme.onSurfaceVariant
        val shown = remember(text, romanized, translated, dimmed) {
            if (romanized.none { it != null } && translated.none { it != null }) AnnotatedString(text) else buildAnnotatedString {
                text.lines().forEachIndexed { i, line ->
                    if (i > 0) append("\n")
                    append(line)
                    romanized.getOrNull(i)?.let { r ->
                        append("\n")
                        withStyle(SpanStyle(color = dimmed, fontSize = style.fontSize * 0.5f)) { append(r) }
                    }
                    translated.getOrNull(i)?.let { t ->
                        append("\n")
                        val spacing = if (tightTrackingFits(t)) style.letterSpacing * 0.55f else 0.sp
                        withStyle(SpanStyle(color = dimmed, fontSize = style.fontSize * 0.55f, letterSpacing = spacing)) { append(t) }
                    }
                }
            }
        }
        Text(
            shown,
            Modifier.fillMaxWidth(),
            style = style.copy(fontSize = style.fontSize * 0.8f, lineHeight = style.lineHeight * 0.85f)
                .let { if (tightTrackingFits(text)) it else it.copy(letterSpacing = 0.sp) },
        )
        Credit(source, credit)
    }
}

/**
 * Line-by-line lyrics that follow the music. The current line brightens and
 * grows as it's reached and its words fill with a soft-edged light as they're
 * sung; the rest are dimmed, slightly smaller and (on Android 12+) softly
 * blurred by distance. The list follows on a spring that holds the current line
 * at the same place near the top, the lines below trailing it in a soft wave.
 * Scrolling by hand pauses that for a few seconds; tapping a line jumps the
 * song there.
 */
@Composable
private fun SyncedLyrics(
    lines: List<LyricLine>,
    position: () -> Long,
    onSeek: (Long) -> Unit,
    blur: Boolean,
    source: String,
    onSyncLine: ((Long) -> Unit)? = null,
    playing: () -> Boolean = { true },
    seeks: () -> Long = { 0L },
    /** Out of sight, ready to come in: the words follow the song without being drawn on every frame. */
    parked: () -> Boolean = { false },
    /** Lines picked for a lyric card, by index; null where there's no song to share. */
    selection: androidx.compose.runtime.snapshots.SnapshotStateList<Int>? = null,
    onShareSelection: (() -> Unit)? = null,
    reach: LyricsReach? = null,
    credit: LyricsCredit? = null,
) {
    val ui by AppSettings.ui.collectAsState()
    val reduced = ui.reduceAnimation || !android.animation.ValueAnimator.areAnimatorsEnabled()
    val animation = if (reduced) LyricsAnimation.MINIMAL else ui.lyricsAnimation
    val listState = rememberLazyListState()
    val selecting = selection?.isNotEmpty() == true
    val haptics = com.opentune.ui.components.rememberHaptics()
    androidx.activity.compose.BackHandler(enabled = selecting) { selection?.clear() }
    val romanize = AppSettings.lyrics.collectAsState().value.romanize
    val romanized by androidx.compose.runtime.produceState<List<String?>>(emptyList(), lines, romanize) {
        if (!romanize) { value = emptyList(); return@produceState }
        val texts = lines.map { it.text }
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { Romanizer.lines(texts) }
        // Japanese with kanji: the offline reading first, then the full one when it arrives.
        if (com.opentune.data.lyrics.JapaneseReadings.wanted(texts)) {
            com.opentune.data.lyrics.JapaneseReadings.lines(texts)?.let { read -> value = read.mapIndexed { i, r -> r ?: value.getOrNull(i) } }
        }
    }
    // A translation under every line, fetched once and kept by the translator.
    val translateTo = AppSettings.lyrics.collectAsState().value.translateTo
    val translated by androidx.compose.runtime.produceState<List<String?>>(emptyList(), lines, translateTo) {
        if (translateTo.isBlank()) { value = emptyList(); return@produceState }
        value = com.opentune.data.lyrics.LyricsTranslator.translate(lines.map { it.text }, translateTo).getOrDefault(emptyList())
    }
    // Two singers trade lines: the second voice's sit on the other side.
    val duet = remember(lines) { lines.any { it.voice == VOICE_SECOND } }
    // The playhead, advanced on every frame and steered by the player's readings: it never
    // moves the words back without an announced seek, coasts through a buffer stall, and
    // restarts for each new set of lines (a new song). Only drawing and a few derived
    // states read it, so the list itself doesn't recompose as it runs.
    val clock = rememberLyricsClock(position, playing, seeks, trackKey = lines, parked = parked)
    // The lines with instrumental breaks folded in: a long stretch with no
    // singing becomes a row of breathing dots, so the last sung line doesn't
    // sit lit through a passage with no vocals.
    val rows = remember(lines) { buildLyricRows(lines) }
    val starts = remember(rows) { LongArray(rows.size) { rows[it].startMs } }
    // A line lights a moment before its timestamp, so it's there as the singer
    // starts it; a gap's dots take over the moment the singing stops.
    val activeRow by remember(starts) { derivedStateOf { lastStartedBy(starts, clock() + LINE_LEAD_MS) } }
    // The line the view is centred on, whether a line or the gap after it is lit.
    val activeLine by remember(rows) { derivedStateOf { (rows.getOrNull(activeRow) as? LyricRow.Line)?.index ?: (rows.getOrNull(activeRow) as? LyricRow.Gap)?.gap?.afterIndex ?: -1 } }
    // Where the list is heading: the row about to light, from a moment before it does, so
    // the move is mostly made as the line lights. Read by the follow loop only, never here.
    val leadRow = remember(starts) { derivedStateOf { lastStartedBy(starts, clock() + LINE_LEAD_MS + SCROLL_LEAD_MS) } }
    var following by remember { mutableStateOf(true) }
    val trail = remember(rows) { ScrollTrail() }

    // A drag means the listener wants to look around. Watching drags rather
    // than any scrolling tells theirs from the follow below, even when a drag
    // cuts into a move that's under way.
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { if (it is DragInteraction.Start) following = false }
    }
    // While lines are being picked the list holds still under the finger.
    LaunchedEffect(selecting) { if (selecting) following = false }
    LaunchedEffect(following, listState.isScrollInProgress, selecting) {
        if (!following && !listState.isScrollInProgress && !selecting) {
            delay(RESUME_FOLLOW_MS)
            following = true
        }
    }
    // A swipe down is the player's (it closes) while the lines follow the song; once someone
    // has dragged them away to look through, it takes them back until they follow again or
    // are at their top. Never while lines are being picked: the list holds them.
    if (reach != null) DisposableEffect(reach, listState, selection) {
        reach.swipeDownIsPlayers = { selection?.isNotEmpty() != true && (following || !listState.canScrollBackward) }
        reach.atTop = { selection?.isNotEmpty() != true && !listState.canScrollBackward }
        onDispose { reach.reset() }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // The current line sits near the top, leaving room for just the line before it.
        val anchor = maxHeight * LINE_ANCHOR
        val density = androidx.compose.ui.platform.LocalDensity.current
        val approach by rememberUpdatedState(with(density) { (maxHeight * APPROACH_SHARE).toPx() })
        val pitch = with(density) { TRAIL_PITCH.toPx() }
        val isFollowing by rememberUpdatedState(following)
        LaunchedEffect(listState, trail, reduced) {
            // +1 for the intro item ahead of the first line.
            followLyrics(listState, trail, target = { (leadRow.value + 1).coerceAtLeast(0) }, following = { isFollowing }, reduced = reduced, approachPx = { approach })
        }

        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(top = anchor, bottom = maxHeight * 0.6f, start = SIDE_BLEED, end = SIDE_BLEED),
            // Drawn SIDE_BLEED wider than the room it's given on each side, the lines held back
            // by as much: the faded edges are drawn into a layer the list's size, and at the
            // list's own width a blurred line and the sung line's glow were cut off in a straight
            // edge down the left, which showed as a shadow. The lines sit where they did.
            modifier = Modifier
                .layout { measurable, constraints ->
                    val bleed = SIDE_BLEED.roundToPx()
                    val p = measurable.measure(constraints.copy(
                        minWidth = constraints.minWidth + bleed * 2,
                        maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth + bleed * 2 else constraints.maxWidth,
                    ))
                    layout((p.width - bleed * 2).coerceAtLeast(0), p.height) { p.place(-bleed, 0) }
                }
                .fillMaxSize()
                .softEdges(top = EDGE_FADE_TOP, bottom = EDGE_FADE_BOTTOM),
        ) {
            item(key = "intro") {
                val firstStart = lines.firstOrNull()?.startMs ?: 0L
                val waiting by remember(firstStart) { derivedStateOf { firstStart > 2_500 && clock() < firstStart - 300 } }
                IntroDots(visible = waiting, still = reduced)
            }
            itemsIndexed(rows, key = { _, row -> row.key }) { r, row ->
                Box(
                    Modifier.graphicsLayer {
                        // The rows below the one at the anchor follow the list a little late, each
                        // later than the one above, so the lines move as a soft wave: the gaps open
                        // as the list sets off and close as it lands. Read while drawing only.
                        translationY = if (reduced) 0f else trail.offsetOf(listState, r + 1, pitch)
                    },
                ) {
                    when (row) {
                        is LyricRow.Line -> {
                            val i = row.index
                            val line = row.line
                            val picked = selection?.contains(i)
                            LyricLineView(
                                line = line,
                                distance = i - activeLine,
                                isActive = r == activeRow && !selecting,
                                animation = animation,
                                blurEnabled = blur && following && !ui.liteMode,
                                position = clock,
                                romanized = romanized.getOrNull(i),
                                translated = translated.getOrNull(i),
                                duet = duet,
                                selected = if (selecting) picked == true else null,
                                onClick = {
                                    if (selecting && selection != null) {
                                        // Tap to add or drop a line, up to the card's limit.
                                        when {
                                            i in selection -> selection.remove(i)
                                            selection.size < com.opentune.ui.share.LyricCard.MAX_LINES -> selection.add(i)
                                            else -> { haptics.pattern(com.opentune.ui.components.Haptics.Pattern.OFF); return@LyricLineView }
                                        }
                                        haptics.tick()
                                    } else {
                                        onSeek(line.startMs)
                                        following = true
                                    }
                                },
                                // A long press starts picking lines to share; without a song to
                                // share, it lines the lyrics up with this line as before.
                                onLongClick = when {
                                    selection != null -> { { if (!selecting) { haptics.press(); selection.add(i) } } }
                                    onSyncLine != null -> { { onSyncLine(line.startMs); following = true } }
                                    else -> null
                                },
                            )
                        }
                        is LyricRow.Gap -> GapDots(
                            visible = r == activeRow,
                            still = reduced,
                            progress = { ((clock() - row.gap.startMs).toFloat() / (row.gap.endMs - row.gap.startMs)).coerceIn(0f, 1f) },
                        )
                    }
                }
            }
            item(key = "credit") { Credit(source, credit) }
        }

        AnimatedVisibility(
            visible = !following && !selecting,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
        ) {
            AssistChip(
                onClick = { following = true },
                label = { Text("Back to the music") },
                leadingIcon = { Icon(ImageVector.vectorResource(AppIcons.Sync), null, Modifier.size(18.dp)) },
                colors = AssistChipDefaults.assistChipColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHighest),
            )
        }
        AnimatedVisibility(
            visible = selecting,
            enter = fadeIn() + androidx.compose.animation.slideInVertically { it },
            exit = fadeOut() + androidx.compose.animation.slideOutVertically { it },
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
        ) {
            SelectionBar(
                count = selection?.size ?: 0,
                onCancel = { haptics.tick(); selection?.clear(); following = true },
                onShare = { haptics.press(); onShareSelection?.invoke(); following = true },
            )
        }
    }
}

/** The last of [starts] at or before [ms], or -1 before the first. A plain loop: it runs on every frame and allocates nothing. */
internal fun lastStartedBy(starts: LongArray, ms: Long): Int {
    var found = -1
    for (i in starts.indices) if (starts[i] <= ms) found = i
    return found
}

/**
 * Lines thin out toward the list's top and bottom edges instead of being cut
 * off along a hard line there: the list is drawn into its own layer and
 * faded out over [top] and [bottom] with a gradient mask.
 */
private fun Modifier.softEdges(top: androidx.compose.ui.unit.Dp, bottom: androidx.compose.ui.unit.Dp): Modifier =
    graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val h = size.height
            if (h <= 0f) return@drawWithContent
            val t = (top.toPx() / h).coerceIn(0f, 0.5f)
            val b = (bottom.toPx() / h).coerceIn(0f, 0.5f)
            drawRect(
                androidx.compose.ui.graphics.Brush.verticalGradient(
                    0f to Color.Transparent, t to Color.Black, (1f - b) to Color.Black, 1f to Color.Transparent,
                ),
                blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
            )
        }

/** How far a line's blur and glow may spread past the lyrics' sides. */
private val SIDE_BLEED = 24.dp
private val EDGE_FADE_TOP = 18.dp
private val EDGE_FADE_BOTTOM = 96.dp

/** Where [index] sits from the anchor in px (positive below it), or NaN when it isn't laid out. */
private fun distanceTo(state: LazyListState, index: Int): Float {
    val items = state.layoutInfo.visibleItemsInfo
    if (items.isEmpty()) return Float.NaN
    val k = index - items[0].index
    val item = items.getOrNull(k)?.takeIf { it.index == index } ?: items.firstOrNull { it.index == index } ?: return Float.NaN
    return item.offset.toFloat()
}

/**
 * Keeps the row [target] gives at the anchor while [following] holds, on a critically
 * damped spring ([followSpring]): it sets off softly, lands without overshoot, and when
 * the target moves on mid-flight (fast lines) it carries its speed into the new move
 * instead of stopping and starting again. Each frame aims at where the row actually is,
 * so a row changing height mid-move (a break folding away, a translation arriving)
 * can't leave it short. A target off screen (a seek, a long scroll away) is brought
 * within reach at once and glided the rest of the way; with motion reduced, it's
 * straight there. Every px it scrolls goes into [trail], for the rows' wave.
 */
private suspend fun followLyrics(
    state: LazyListState,
    trail: ScrollTrail,
    target: () -> Int,
    following: () -> Boolean,
    reduced: Boolean,
    approachPx: () -> Float,
) {
    var velocity = 0f
    val step = FloatArray(2)
    // A target the list can't bring to the anchor (it ran out of list, or has no room to
    // show it) isn't chased again until the target or the following changes.
    var blocked = -1
    var blockedIn = androidx.compose.ui.unit.IntSize.Zero
    // The page opening part way through a song is put on its line at once.
    snapshotFlow { state.layoutInfo.totalItemsCount > 0 }.first { it }
    // Moves are made at the start of a frame: woken by a layout change, this can be
    // resumed in the middle of a measure pass, where the list can't be moved.
    withFrameNanos { }
    if (distanceTo(state, target()).isNaN()) state.scrollToItem(target())
    while (true) {
        snapshotFlow {
            if (!following() || state.layoutInfo.viewportSize != blockedIn) blocked = -1
            val index = target()
            // Offsets are whole pixels: a pixel's difference is already in place.
            following() && index != blocked && distanceTo(state, index).let { it.isNaN() || abs(it) > 1f }
        }.first { it }
        withFrameNanos { }
        val index = target()
        try {
            if (reduced) {
                state.scrollToItem(index)
                if (distanceTo(state, index).let { it.isNaN() || abs(it) > 1f }) { blocked = index; blockedIn = state.layoutInfo.viewportSize }
                continue
            }
            if (distanceTo(state, index).isNaN()) {
                val below = index > (state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1)
                state.scrollToItem(index)
                state.scrollBy(if (below) -approachPx() else approachPx())
                velocity = 0f
                trail.clear()
            }
            state.scroll {
                var last = withFrameNanos { it }
                while (following()) {
                    val now = withFrameNanos { it }
                    val dt = ((now - last) / 1e9f).coerceIn(0f, MAX_STEP_S)
                    last = now
                    val goal = target()
                    val error = distanceTo(state, goal)
                    // Still not laid out right after being scrolled to: the list has no room
                    // to show it (folded away, no height). Wait for something to change.
                    if (error.isNaN()) { blocked = goal; blockedIn = state.layoutInfo.viewportSize; break }
                    followSpring(error, velocity, dt, FOLLOW_OMEGA, step)
                    val want = error - step[0]
                    val got = scrollBy(want)
                    trail.record(now, got)
                    if (abs(got - want) > 0.5f) { velocity = 0f; blocked = goal; blockedIn = state.layoutInfo.viewportSize; break }
                    velocity = step[1]
                    if (abs(step[0]) < 0.5f && abs(velocity) < 6f) {
                        scrollBy(step[0])
                        velocity = 0f
                        break
                    }
                }
            }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            // A drag took the list over; this coroutine itself carries on unless it was cancelled.
            kotlin.coroutines.coroutineContext.ensureActive()
            velocity = 0f
            // Let the drag that took over be seen before looking again.
            withFrameNanos { }
        }
        // The rows behind catch up.
        while (!trail.settled()) trail.tick(withFrameNanos { it })
    }
}

/**
 * One frame of a critically damped spring pulling [error] (px from the anchor) to 0:
 * writes the new error and its rate of change ([velocity], px/s) into [out]. Solved
 * exactly rather than stepped, so a long frame can't make it overshoot or jitter.
 */
internal fun followSpring(error: Float, velocity: Float, dtS: Float, omega: Float, out: FloatArray) {
    val decay = kotlin.math.exp(-omega * dtS)
    val c = velocity + omega * error
    out[0] = (error + c * dtS) * decay
    out[1] = (velocity - omega * c * dtS) * decay
}

/**
 * How far the list has moved by itself lately, frame by frame, so a row can be drawn
 * where the list had it a few milliseconds ago: [offsetOf] is the soft wave the rows
 * follow in. Only the follow's own moves are recorded, never the listener's scrolling.
 * A fixed ring of frames; nothing is allocated as it runs.
 */
internal class ScrollTrail(private val capacity: Int = 128) {
    private val at = LongArray(capacity)
    private val moved = FloatArray(capacity)
    private var newest = -1
    private var size = 0
    private var total = 0f
    private var lastMoveNs = 0L
    private var hasMoved = false

    /** The latest frame recorded; each row's layer reads it, so it's redrawn as the wave moves. */
    val frame = androidx.compose.runtime.mutableLongStateOf(0L)

    /** The list moved [deltaPx] (positive: the words went up) in the frame at [nowNs]. */
    fun record(nowNs: Long, deltaPx: Float) {
        total += deltaPx
        if (deltaPx != 0f) { lastMoveNs = nowNs; hasMoved = true }
        push(nowNs)
    }

    /** A frame in which the list didn't move. */
    fun tick(nowNs: Long) = push(nowNs)

    /** Forget the wave at once (the list jumped). */
    fun clear() {
        size = 0
        newest = -1
        hasMoved = false
        frame.longValue = frame.longValue + 1
    }

    /** Whether every row has caught up: nothing has moved for longer than the latest row lags. */
    fun settled(): Boolean = !hasMoved || size == 0 || at[newest] - lastMoveNs > (TRAIL_STEP_MS * TRAIL_ROWS * 1e6f).toLong() + 16_000_000L

    /** How far behind the list a row [delayMs] late is drawn now, in px (positive: below). */
    fun lag(delayMs: Float): Float {
        if (size == 0 || delayMs <= 0f) return 0f
        return total - movedAt(at[newest] - (delayMs * 1e6f).toLong())
    }

    /**
     * The wave's offset for item [index] of [state]: rows at or above the anchor move with
     * the list, each row's pitch below it lags [TRAIL_STEP_MS] more, up to [TRAIL_ROWS].
     * Only ever downward, so lines never close up on one another.
     */
    fun offsetOf(state: LazyListState, index: Int, pitchPx: Float): Float {
        frame.longValue
        if (size == 0) return 0f
        val y = distanceTo(state, index)
        if (y.isNaN() || y <= 0f) return 0f
        return lag((y / pitchPx).coerceAtMost(TRAIL_ROWS.toFloat()) * TRAIL_STEP_MS).coerceAtLeast(0f)
    }

    private fun push(nowNs: Long) {
        newest = (newest + 1) % capacity
        at[newest] = nowNs
        moved[newest] = total
        if (size < capacity) size++
        frame.longValue = nowNs
    }

    private fun movedAt(t: Long): Float {
        var i = newest
        for (n in 1 until size) {
            val older = (i - 1 + capacity) % capacity
            if (at[older] <= t) {
                val span = (at[i] - at[older]).toFloat()
                if (span <= 0f) return moved[i]
                return moved[older] + (moved[i] - moved[older]) * ((t - at[older]) / span)
            }
            i = older
        }
        return moved[i]
    }
}

/** How quickly the list follows (rad/s): about 0.3 s to cover nine tenths of a move, settled by half a second. */
private const val FOLLOW_OMEGA = 13f
/** The list sets off for the next line this long before it lights… */
private const val SCROLL_LEAD_MS = 220L
/** A frame longer than this (a hitch) is taken as this long, so the list doesn't leap. */
private const val MAX_STEP_S = 0.05f
/** A target off screen is put this share of the height from the anchor, and glided the rest. */
private const val APPROACH_SHARE = 0.32f
/** Each row's pitch below the anchor lags this much more… */
private const val TRAIL_STEP_MS = 26f
/** …for this many rows; the rest move with the last of them. */
private const val TRAIL_ROWS = 4
/** The height counted as one row for the wave. */
private val TRAIL_PITCH = 64.dp

/** One row of the synced list: a sung line, or the instrumental break after one. */
private sealed interface LyricRow {
    val startMs: Long
    /** When its singing (or its break) ends; at or before [startMs] when the source doesn't say. */
    val endMs: Long
    val key: String

    class Line(val index: Int, val line: LyricLine) : LyricRow {
        override val startMs get() = line.startMs
        override val endMs get() = line.endMs
        override val key get() = "$index:${line.startMs}"
    }

    class Gap(val gap: LyricGap) : LyricRow {
        override val startMs get() = gap.startMs
        override val endMs get() = gap.endMs
        override val key get() = "gap:${gap.afterIndex}:${gap.startMs}"
    }
}

private fun buildLyricRows(lines: List<LyricLine>): List<LyricRow> {
    val gaps = lines.instrumentalGaps().associateBy { it.afterIndex }
    return buildList {
        lines.forEachIndexed { i, line ->
            add(LyricRow.Line(i, line))
            gaps[i]?.let { add(LyricRow.Gap(it)) }
        }
    }
}

/**
 * Three dots for an instrumental break. They fill in one after another as the
 * break runs out, each easing in over its share of the break with a little
 * overlap, so the light runs along them evenly and you can see the next line
 * coming; meanwhile they breathe slowly (not with motion reduced).
 *
 * The row keeps its height whether the dots show or not, and they only fade:
 * a row growing and shrinking moved the lines under the scroll's own glide,
 * and the line after a break shook and settled instead of arriving smoothly.
 */
@Composable
private fun GapDots(visible: Boolean, still: Boolean, progress: () -> Float) {
    val shown = animateFloatAsState(if (visible) 1f else 0f, tween(if (visible) 420 else 260), label = "gapShown")
    // The breathing runs only while the dots can be seen: every break's row in the list kept a
    // frame loop going for dots at zero opacity, and kept the screen redrawing while paused.
    val breathing by remember(still) { derivedStateOf { !still && shown.value > 0f } }
    val breath = if (breathing) {
        rememberInfiniteTransition(label = "gap").animateFloat(
            0.94f, 1.06f,
            infiniteRepeatable(tween(1_400, easing = androidx.compose.animation.core.FastOutSlowInEasing), RepeatMode.Reverse),
            label = "breath",
        )
    } else remember { androidx.compose.runtime.mutableFloatStateOf(1f) }
    val ink = MaterialTheme.colorScheme.onSurface
    Row(
        Modifier
            .padding(vertical = 18.dp)
            // Read while drawing only, so the breathing never recomposes the row.
            .graphicsLayer { scaleX = breath.value; scaleY = breath.value; alpha = shown.value; transformOrigin = TransformOrigin(0f, 0.5f) },
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        repeat(3) { i ->
            Box(
                Modifier
                    .size(14.dp)
                    .drawWithContent {
                        val lit = gapDotLit(progress(), i)
                        // A lit dot is a touch larger as well as brighter.
                        drawCircle(ink.copy(alpha = 0.28f + 0.72f * lit), radius = size.minDimension / 2 * (0.82f + 0.18f * lit))
                    },
            )
        }
    }
}

/**
 * How lit dot [i] of three is, [progress] (0 to 1) through a break: each eases in over
 * 40% of the break, overlapping the next, and the last is full just before the break ends.
 */
internal fun gapDotLit(progress: Float, i: Int): Float {
    val from = i * (0.98f - DOT_SPAN) / 2
    val x = ((progress - from) / DOT_SPAN).coerceIn(0f, 1f)
    return x * x * (3f - 2f * x)
}

private const val DOT_SPAN = 0.4f

/** How one [LyricsAnimation] treats lines: sizes, blur per line away, and glow. */
/** Empty room round a blurred line inside its blur's buffer, so the blur fades out before the buffer's edge. */
private val BLUR_BLEED = 28.dp

private class LineMotion(
    val activeScale: Float,
    val inactiveScale: Float,
    val blurPerLine: Float,
    val glow: Boolean,
    val inactiveAlpha: Float,
)

private fun motionOf(animation: LyricsAnimation) = when (animation) {
    LyricsAnimation.FLUID -> LineMotion(1f, 0.97f, 1.8f, glow = false, inactiveAlpha = 0.8f)
    LyricsAnimation.KARAOKE -> LineMotion(1f, 1f, 0f, glow = true, inactiveAlpha = 0.55f)
    // The active line stays at 1.0; the others shrink more, so it still reads as zoomed
    // without scaling the current line past its box, which chopped long lines.
    LyricsAnimation.ZOOM -> LineMotion(1f, 0.84f, 1.9f, glow = false, inactiveAlpha = 0.6f)
    LyricsAnimation.MINIMAL -> LineMotion(1f, 1f, 0f, glow = false, inactiveAlpha = 0.6f)
}

@Composable
internal fun LyricLineView(
    line: LyricLine,
    distance: Int,
    isActive: Boolean,
    animation: LyricsAnimation,
    blurEnabled: Boolean,
    position: () -> Long,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    romanized: String? = null,
    translated: String? = null,
    duet: Boolean = false,
    /** While lines are being picked to share: whether this one is. Null otherwise. */
    selected: Boolean? = null,
) {
    val motion = motionOf(animation)
    val bright = MaterialTheme.colorScheme.onSurface
    val picking = selected != null
    val minimal = animation == LyricsAnimation.MINIMAL
    // Springs rather than timed curves: a line change that comes before the last has
    // settled carries on from where, and how fast, everything was going.
    val settle: androidx.compose.animation.core.AnimationSpec<Float> =
        if (minimal) tween(200) else spring(dampingRatio = 1f, stiffness = LINE_STIFFNESS)
    // How far this line is into being the sung one, 0 to 1. Its brightness, its sub-lines,
    // its glow and its sweep all follow it, so none of them switches in one frame.
    val activation = animateFloatAsState(if (isActive && !picking) 1f else 0f, settle, label = "lineLit")
    val scale by animateFloatAsState(if (isActive || picking) motion.activeScale else motion.inactiveScale, settle, label = "lineScale")
    // The words are always drawn in the bright colour and dimmed here, so becoming the
    // sung line is one continuous fade rather than a colour swapped in one frame.
    val alpha by animateFloatAsState(
        when {
            picking -> (if (selected == true) 1f else 0.6f) * DIM
            isActive -> 1f
            else -> (motion.inactiveAlpha - 0.06f * (minOf(abs(distance), 5) - 1) - if (distance < 0) 0.1f else 0f).coerceAtLeast(0.18f) * DIM
        },
        settle,
        label = "lineAlpha",
    )
    // Read only while drawing (below), and in whole pixels. Only the lines either side of
    // the change (the one lighting and the one leaving) ease theirs; the rest step once
    // per line change. Easing every line's blur re-blurred each of them on every frame of
    // every change, which is what made the page stutter before.
    val blurTarget = if (!blurEnabled || isActive || picking) 0f else minOf(abs(distance), 6) * motion.blurPerLine
    val blur = animateFloatAsState(
        blurTarget,
        if (abs(distance) <= 1 && !minimal) spring(dampingRatio = 1f, stiffness = LINE_STIFFNESS) else androidx.compose.animation.core.snap(),
        label = "lineBlur",
    )
    val blurCache = remember { BlurCache() }
    // Picking lines, each sits on its own card, the picked ones a shade lighter.
    val card by androidx.compose.animation.animateColorAsState(
        when (selected) {
            null -> Color.Transparent
            true -> bright.copy(alpha = 0.16f)
            false -> bright.copy(alpha = 0.06f)
        },
        tween(220),
        label = "lineCard",
    )
    val ui by AppSettings.ui.collectAsState()
    val centred = ui.lyricsAlign == LyricsAlign.CENTER
    // In a duet the second voice's lines sit on the right and lines sung together in the middle.
    val align = when {
        !duet || centred -> if (centred) TextAlign.Center else TextAlign.Start
        line.voice == VOICE_SECOND -> TextAlign.End
        line.voice == VOICE_TOGETHER -> TextAlign.Center
        else -> TextAlign.Start
    }
    // A right-to-left line starts at the right: Start and End swap sides, and it sweeps leftwards.
    val rtl = remember(line) { com.opentune.data.lyrics.readsRightToLeft(line) }
    val origin = when (align) { TextAlign.Center -> 0.5f; TextAlign.End -> if (rtl) 0f else 1f; else -> if (rtl) 1f else 0f }
    val base = lyricsStyle().copy(textAlign = align, textDirection = if (rtl) TextDirection.Rtl else TextDirection.Ltr)
        .let { if (tightTrackingFits(line.text)) it else it.copy(letterSpacing = 0.sp) }
    val glow = motion.glow || ui.lyricsGlow
    val text = remember(line) { if (line.words.isEmpty()) line.text else line.words.joinToString("") { it.text } }
    // Words light one by one only where the source timed them. A line timed as a whole
    // isn't swept on guessed word times: a soft wash crosses it once as it lights.
    val wash = !minimal
    val swept = (line.wordSynced && line.words.isNotEmpty()) || wash
    val cardPad by animateDpAsState(if (picking) 14.dp else 0.dp, tween(220), label = "cardPad")
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = cardPad / 5)
            // The card is drawn in its shape, not clipped to it: a clip would cut a
            // blurred line's soft edge into a hard box.
            .background(card, MaterialTheme.shapes.medium)
            .combinedClickable(remember { MutableInteractionSource() }, indication = com.opentune.ui.components.FocusRing(MaterialTheme.shapes.medium), onLongClick = onLongClick, onClick = onClick)
            .padding(vertical = 10.dp, horizontal = cardPad)
            // The fade and the size sit outside the blur. Inside it, each frame of a line
            // change's fade changed the blurred layer's content, so every visible line was
            // blurred again on every frame of every line change. Outside, the blurred
            // picture is kept and only scaled and faded, which costs next to nothing. The
            // fade is still applied to what's drawn (ModulateAlpha), with no buffer of its
            // own to clip the blur's edge.
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                this.alpha = alpha
                compositingStrategy = CompositingStrategy.ModulateAlpha
                transformOrigin = TransformOrigin(origin, 0.5f)
            }
            // Android blurs a layer inside a buffer its own size, so whatever the
            // blur would spread past the line was cut off in a hard box. The
            // blurred layer is made BLUR_BLEED larger on every side, with that
            // much empty space round the words, and laid out as if it weren't:
            // the line takes the same room and wraps the same, and its blur fades
            // to nothing inside the buffer.
            .then(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && blurEnabled) {
                    Modifier
                        .layout { measurable, constraints ->
                            val bleed = BLUR_BLEED.roundToPx()
                            val grown = constraints.copy(
                                minWidth = constraints.minWidth + bleed * 2,
                                maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth + bleed * 2 else constraints.maxWidth,
                                minHeight = constraints.minHeight + bleed * 2,
                                maxHeight = if (constraints.hasBoundedHeight) constraints.maxHeight + bleed * 2 else constraints.maxHeight,
                            )
                            val p = measurable.measure(grown)
                            layout((p.width - bleed * 2).coerceAtLeast(0), (p.height - bleed * 2).coerceAtLeast(0)) { p.place(-bleed, -bleed) }
                        }
                        .graphicsLayer {
                            // Whole pixels, and the same effect object while the radius holds:
                            // a new one each frame would re-blur for nothing a viewer could see.
                            renderEffect = blurCache.effect(kotlin.math.round(blur.value.dp.toPx()))
                            clip = false
                        }
                        .padding(BLUR_BLEED)
                } else Modifier,
            ),
    ) {
        LineText(text, line, base, bright, rtl, swept, wash, glow, activation, position)
        // Backing vocals, smaller and softer, under the line they're sung with. They
        // brighten and dim with it, on the same curve.
        line.background?.let {
            Text(
                it,
                style = base.copy(fontSize = base.fontSize * 0.62f, lineHeight = base.lineHeight * 0.62f),
                color = bright,
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp).graphicsLayer { this.alpha = lerp(0.25f, 0.6f, activation.value) },
            )
        }
        romanized?.let {
            Text(
                it,
                style = base.copy(fontSize = base.fontSize * 0.5f, lineHeight = base.lineHeight * 0.55f, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium),
                color = bright,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp).graphicsLayer { this.alpha = lerp(0.3f, 0.75f, activation.value) },
            )
        }
        translated?.let {
            Text(
                it,
                // The translation reads in its own direction (an Urdu one under an English line
                // runs right to left) but keeps to the line's side, and only Latin, Greek and
                // Cyrillic keep the lyrics' tight tracking, scaled with the smaller size.
                style = base.copy(
                    fontSize = base.fontSize * 0.55f,
                    lineHeight = base.lineHeight * 0.6f,
                    letterSpacing = if (tightTrackingFits(it)) LyricsTextStyle.letterSpacing * 0.55f else 0.sp,
                    textDirection = TextDirection.Content,
                    textAlign = when (align) {
                        TextAlign.Center -> TextAlign.Center
                        TextAlign.End -> if (rtl) TextAlign.Left else TextAlign.Right
                        else -> if (rtl) TextAlign.Right else TextAlign.Left
                    },
                ),
                color = bright,
                modifier = Modifier.fillMaxWidth().padding(top = 3.dp).graphicsLayer { this.alpha = lerp(0.4f, 0.85f, activation.value) },
            )
        }
    }
}

private fun lerp(from: Float, to: Float, t: Float) = from + (to - from) * t

/** One line's blur effect, made again only when its whole-pixel radius changes. */
private class BlurCache {
    private var radius = 0f
    private var effect: androidx.compose.ui.graphics.RenderEffect? = null

    fun effect(px: Float): androidx.compose.ui.graphics.RenderEffect? {
        if (px < 1f) return null
        if (px != radius || effect == null) {
            radius = px
            effect = androidx.compose.ui.graphics.BlurEffect(px, px, androidx.compose.ui.graphics.TileMode.Decal)
        }
        return effect
    }
}

/**
 * A line's own words, with the sweep drawn over them while it's lit. One text node and
 * one layout through activation (replacing the node made the first lit frame draw
 * without its sweep, then flash). The glow is the only thing here that changes with
 * [activation] in composition, and only where it's on, in a few steps.
 */
@Composable
private fun LineText(
    text: String,
    line: LyricLine,
    base: androidx.compose.ui.text.TextStyle,
    bright: Color,
    rtl: Boolean,
    swept: Boolean,
    wash: Boolean,
    glow: Boolean,
    activation: androidx.compose.runtime.State<Float>,
    position: () -> Long,
) {
    val layout = remember(text) { mutableStateOf<TextLayoutResult?>(null) }
    val style = if (glow) {
        val level by remember { derivedStateOf { kotlin.math.round(activation.value * GLOW_STEPS) / GLOW_STEPS } }
        if (level > 0f) base.copy(shadow = Shadow(bright.copy(alpha = 0.55f * level), blurRadius = 24f)) else base
    } else base
    Text(
        text = text,
        style = style,
        color = bright,
        onTextLayout = { layout.value = it },
        modifier = Modifier.fillMaxWidth()
            // The sung line's glow spreads past its words, and the buffer the sweep is drawn in
            // is only as big as the text: the glow stopped at its edge in a dark line. The
            // buffer is GLOW_BLEED larger on every side, laid out as if it weren't.
            .layout { measurable, constraints ->
                val bleed = GLOW_BLEED.roundToPx()
                val p = measurable.measure(constraints.copy(
                    minWidth = constraints.minWidth + bleed * 2,
                    maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth + bleed * 2 else constraints.maxWidth,
                    minHeight = constraints.minHeight + bleed * 2,
                    maxHeight = if (constraints.hasBoundedHeight) constraints.maxHeight + bleed * 2 else constraints.maxHeight,
                ))
                layout((p.width - bleed * 2).coerceAtLeast(0), (p.height - bleed * 2).coerceAtLeast(0)) { p.place(-bleed, -bleed) }
            }
            // Only a line being swept needs a buffer of its own, for the sweep to dim its
            // words and nothing behind them; every other line draws straight through.
            .graphicsLayer { compositingStrategy = if (swept && activation.value > 0f) CompositingStrategy.Offscreen else CompositingStrategy.Auto }
            .padding(GLOW_BLEED)
            .drawWithCache {
                // Worked out once per layout: where the rows and words sit, the front's path
                // through the line, and a brush per row. Per frame, only drawing.
                val sweep = layout.value?.takeIf { swept }?.let { lineSweep(it, line, text, rtl, base.fontSize.toPx(), wash, GLOW_BLEED.toPx()) }
                onDrawWithContent {
                    drawContent()
                    if (sweep == null) return@onDrawWithContent
                    // The clock is read only while the line is lit, so no other line redraws as it runs.
                    val strength = activation.value * SWEEP_DIM
                    if (strength > 0.001f) sweep.painter.draw(this, sweep.timeline.frontAt(position().toDouble()), strength)
                }
            }
            // The words (and the glow) recorded once in a layer of their own: the sweep above
            // redraws every frame, and without this the text and its blurred glow were laid
            // down again with it each time.
            .graphicsLayer(),
    )
}

/** A line's sweep: where its rows and words sit, the front's path through them, and the brushes to draw it. */
private class LineSweep(val painter: SweepPainter, val timeline: SweepTimeline, val strip: SweepLayout)

/**
 * The sweep for [line] as [layout] lays it out: word by word where the source timed
 * the words, a wash where it timed only the line (if [wash]), none otherwise.
 */
private fun lineSweep(layout: TextLayoutResult, line: LyricLine, text: String, rtl: Boolean, fontPx: Float, wash: Boolean, pad: Float): LineSweep? {
    val strip = SweepLayout.of(layout, line, text, rtl)
    if (strip.rows == 0) return null
    return if (line.wordSynced && line.words.isNotEmpty()) {
        val feather = fontPx * WORD_FEATHER_EM
        LineSweep(SweepPainter(strip, feather, pad, pad), SweepTimeline.words(line, strip, feather), strip)
    } else if (wash) {
        val feather = maxOf(fontPx * WASH_FEATHER_EM, strip.total * 0.3f)
        LineSweep(SweepPainter(strip, feather, pad, pad), SweepTimeline.wash(line.startMs - LINE_LEAD_MS, strip, feather), strip)
    } else null
}

/** How much the part of the sung line not reached yet is held back: it shows at 60%. */
private const val SWEEP_DIM = 0.4f
/** The wash over a line-timed line is this many em wide, or a third of the line if that's more. */
private const val WASH_FEATHER_EM = 3f
/** Lines that aren't the sung one are drawn at this share of the colour, before their own fade by distance. */
private const val DIM = 0.45f
/** The glow comes and goes in this many steps, each a recomposition of the line's text only. */
private const val GLOW_STEPS = 12f
/** How briskly a line brightens, dims, grows and shrinks: critically damped, about 0.45 s. */
private const val LINE_STIFFNESS = 150f

/**
 * Whether [text] can take the lyrics' tight tracking: only when its letters are Latin, Greek
 * or Cyrillic. Arabic and Urdu letters join each other and have narrow spaces, so negative
 * letter spacing pulls the joins apart and closes the gaps between words; Indic vowel signs
 * and other scripts suffer the same. Those are drawn with the font's own spacing.
 */
internal fun tightTrackingFits(text: String): Boolean = text.all { c ->
    !c.isLetter() || when (Character.UnicodeScript.of(c.code)) {
        Character.UnicodeScript.LATIN, Character.UnicodeScript.GREEK, Character.UnicodeScript.CYRILLIC, Character.UnicodeScript.COMMON -> true
        else -> false
    }
}

/** Room round a line's words for its glow to fade out in (the glow's blur is 24 px). */
private val GLOW_BLEED = 16.dp

/**
 * Where the sweep has got to, for a caller that follows it: the front's x in
 * the text's own coordinates. Written from the draw, so reading it costs
 * nothing and needs no state.
 */
internal class SungLineProbe {
    var headX = 0f

    /** Where the front will be one lead from now, in the same coordinates: a follower that aims here keeps no trail behind a moving front. */
    var headAheadX = 0f
}

/**
 * One line lit as it's sung, for the player's one-line preview: swept word by word
 * with the same feathered edge as the lyrics page where the source timed the words,
 * lit whole where it only timed lines.
 */
@Composable
internal fun SungLine(line: LyricLine, position: () -> Long, style: androidx.compose.ui.text.TextStyle, modifier: Modifier = Modifier, probe: SungLineProbe? = null, probeLeadMs: Long = 0L) {
    val bright = MaterialTheme.colorScheme.onSurface
    val text = remember(line) { if (line.words.isEmpty()) line.text else line.words.joinToString("") { it.text } }
    val layout = remember(text) { mutableStateOf<TextLayoutResult?>(null) }
    val rtl = remember(line) { com.opentune.data.lyrics.readsRightToLeft(line) }
    Text(
        text,
        style = style.copy(textDirection = if (rtl) TextDirection.Rtl else TextDirection.Ltr)
            .let { if (tightTrackingFits(line.text)) it else it.copy(letterSpacing = 0.sp) },
        color = bright,
        maxLines = 1,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        onTextLayout = { layout.value = it },
        modifier = modifier
            .graphicsLayer { compositingStrategy = if (line.wordSynced) CompositingStrategy.Offscreen else CompositingStrategy.Auto }
            .drawWithCache {
                val sweep = layout.value?.takeIf { line.wordSynced }?.let { lineSweep(it, line, text, rtl, style.fontSize.toPx(), wash = false, pad = 0f) }
                // Told apart from the clock: between words and lines the light stands still,
                // and a line that looks the same needn't be drawn again on every frame.
                val front = sweep?.let { androidx.compose.runtime.derivedStateOf { quarterPixel(it.timeline.frontAt(position().toDouble())) } }
                val ahead = sweep?.takeIf { probe != null && probeLeadMs > 0L }
                    ?.let { androidx.compose.runtime.derivedStateOf { quarterPixel(it.timeline.frontAt((position() + probeLeadMs).toDouble())) } }
                onDrawWithContent {
                    drawContent()
                    if (sweep != null && front != null) {
                        // The preview is a single row, so the front's place on
                        // the strip is its x in the text.
                        if (probe != null) {
                            probe.headX = sweep.strip.xOn(0, front.value)
                            probe.headAheadX = ahead?.let { sweep.strip.xOn(0, it.value) } ?: probe.headX
                        }
                        sweep.painter.draw(this, front.value, 0.55f)
                    }
                }
            }
            // The words in a layer of their own, so the sweep's per-frame redraw doesn't lay them down again.
            .graphicsLayer(),
    )
}

/** [x] to the nearest quarter of a pixel, so rounding in the sums isn't taken for the light moving. */
private fun quarterPixel(x: Float): Float = Math.round(x * 4f) / 4f

/** While the sources are asked: a small pill saying the lyrics are on their way, with a turning mark. */
@Composable
internal fun SettingUpBadge(modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier
            .clip(CircleShape)
            .background(colors.onSurface.copy(alpha = 0.10f))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.CircularProgressIndicator(
            Modifier.size(12.dp), color = colors.onSurface, strokeWidth = 1.5.dp, trackColor = colors.onSurface.copy(alpha = 0.2f),
        )
        androidx.compose.foundation.layout.Spacer(Modifier.size(8.dp))
        Text("Setting up the lyrics…", style = MaterialTheme.typography.labelLarge, color = colors.onSurface.copy(alpha = 0.85f))
    }
}

/** Three dots breathing in sequence while an intro plays; like [GapDots], they fade but keep their room. */
@Composable
private fun IntroDots(visible: Boolean, still: Boolean) {
    val shown = animateFloatAsState(if (visible) 1f else 0f, tween(if (visible) 420 else 260), label = "introShown")
    // Pulsing only while they can be seen; the intro row stays in the list after the singing starts.
    val pulsing by remember(still) { derivedStateOf { !still && shown.value > 0f } }
    Row(Modifier.padding(vertical = 18.dp).graphicsLayer { alpha = shown.value }, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val transition = if (pulsing) rememberInfiniteTransition(label = "intro") else null
        repeat(3) { i ->
            val s = transition?.animateFloat(
                0.6f,
                1f,
                infiniteRepeatable(tween(600, delayMillis = i * 200), RepeatMode.Reverse),
                label = "dot",
            ) ?: remember { androidx.compose.runtime.mutableFloatStateOf(1f) }
            Box(
                Modifier
                    .size(14.dp)
                    .graphicsLayer { scaleX = s.value; scaleY = s.value; alpha = s.value }
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurface),
            )
        }
    }
}

@Composable
private fun Credit(source: String, credit: LyricsCredit?) {
    Spacer(Modifier.height(24.dp))
    Text(
        creditLine(source, credit, androidx.compose.ui.platform.LocalUriHandler.current),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
        "Long-press a line to share it on a card. Out of time? Pick the line being sung and tap sync.",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
        modifier = Modifier.padding(top = 4.dp),
    )
}

/**
 * "Lyrics from …", and where the source asks for it, a link there and to who submitted
 * them. Nothing to open a link with (a TV box, say) leaves the words as they are.
 */
internal fun creditLine(source: String, credit: LyricsCredit?, uris: androidx.compose.ui.platform.UriHandler): AnnotatedString =
    buildAnnotatedString {
        fun link(text: String, url: String?) {
            if (url == null) {
                append(text)
                return
            }
            val tag = LinkAnnotation.Clickable(url, TextLinkStyles(SpanStyle(textDecoration = TextDecoration.Underline))) {
                runCatching { uris.openUri(url) }
            }
            withLink(tag) { append(text) }
        }
        link(com.opentune.i18n.Tr.f("Lyrics from {0}", source), credit?.songUrl)
        credit?.submitter?.let { name ->
            append(" · ")
            link(com.opentune.i18n.Tr.f("submitted by {0}", name), credit.submitterUrl)
        }
    }

private const val RESUME_FOLLOW_MS = 3_000L
/** Where the current line sits, as a share of the height from the top: room for one line above it. */
/** Where the active line sits, down from the top: high, with only a sliver of the line before it showing. */
private const val LINE_ANCHOR = 0.085f
/** How far ahead of its timestamp a line lights up. */
private const val LINE_LEAD_MS = 150L

/** The lyrics style at the size and alignment chosen in Settings. */
@Composable
private fun lyricsStyle(): androidx.compose.ui.text.TextStyle {
    val ui = AppSettings.ui.collectAsState().value
    val scale = ui.lyricsTextScale
    return LyricsTextStyle.copy(
        fontFamily = MaterialTheme.typography.bodyLarge.fontFamily,
        fontSize = LyricsTextStyle.fontSize * scale,
        lineHeight = LyricsTextStyle.lineHeight * scale,
        textAlign = if (ui.lyricsAlign == LyricsAlign.CENTER) TextAlign.Center else TextAlign.Start,
    )
}
