package com.opentune.ui.podcasts

import com.opentune.ui.theme.AppShapes

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.opentune.data.download.DownloadState
import com.opentune.data.download.Downloads
import com.opentune.data.model.ROW_ART_PX
import com.opentune.data.model.artworkAt
import com.opentune.data.podcasts.PodcastEpisode
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.settings.AppSettings
import com.opentune.i18n.Tr
import com.opentune.ui.browse.SongActions
import com.opentune.ui.components.Artwork
import com.opentune.ui.components.ContextMenu
import com.opentune.ui.components.DownloadBadge
import com.opentune.ui.components.MenuAnchor
import com.opentune.ui.components.MenuEntry
import com.opentune.ui.components.NowPlayingBars
import com.opentune.ui.components.menuAnchor
import com.opentune.ui.components.menuClickable
import com.opentune.ui.components.posterLayout
import com.opentune.ui.components.pressable
import com.opentune.ui.components.rememberHaptics
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text

/** Where an episode stands for the listener: not started, part heard, or heard to the end. */
internal sealed interface EpisodeState {
    /** Not started: how long it runs, when that's known. */
    data class New(val length: String?) : EpisodeState
    /** Part heard: how far ([fraction]) and what's left ("24 min left"). */
    data class Started(val fraction: Float, val left: String) : EpisodeState
    data object Played : EpisodeState
}

/**
 * [episode]'s state from what this phone kept ([saved]) or, with nothing kept, what the account
 * says was heard. A start under the resume mark (a few seconds in) is no start: playing it
 * begins at the top again, so it's still new.
 */
internal fun episodeState(episode: PodcastEpisode, saved: Podcasts.Progress?): EpisodeState {
    val length = episode.durationText?.takeIf { it.isNotBlank() }
    if (saved != null) return when {
        saved.finished -> EpisodeState.Played
        saved.durationMs > 0 && saved.positionMs >= RESUME_MARK_MS && saved.positionMs < saved.durationMs ->
            EpisodeState.Started(saved.fraction, minutesLeft((saved.durationMs - saved.positionMs) / 60_000))
        else -> EpisodeState.New(length)
    }
    val heard = episode.playedPercent
    if (heard >= PLAYED_PERCENT) return EpisodeState.Played
    val minutes = com.opentune.data.podcasts.PodcastInterests.minutes(episode.durationText)
    if (heard > 0 && minutes != null) return EpisodeState.Started(heard / 100f, minutesLeft((minutes * (100 - heard) / 100).toLong()))
    return EpisodeState.New(length)
}

/** Podcasts' own resume mark: before it, an episode starts again from the top. */
private const val RESUME_MARK_MS = 15_000L

/** From this much heard (as the account counts it), an episode is played. */
private const val PLAYED_PERCENT = 95

/** "24 min left", "1 hr 5 min left"; at least a minute. */
internal fun minutesLeft(minutes: Long): String {
    val m = minutes.coerceAtLeast(1)
    return if (m >= 60) Tr.f("{0} hr {1} min left", m / 60, m % 60) else Tr.f("{0} min left", m)
}

/**
 * One episode: its picture beside the show, when it came out and its title; under them the start
 * of its description; then one row of actions, Play first, carrying where the episode stands
 * ("49 min", "24 min left" over how far, "Played"), and the rest behind ⋯ (and a long press).
 * A tap anywhere plays it.
 */
@Composable
fun EpisodeRow(
    episode: PodcastEpisode,
    actions: SongActions,
    showShow: Boolean,
    onOpenShow: (String) -> Unit,
    /** Fill the height it's given, Play at the foot: for rows side by side, as tall as the taller. */
    fillHeight: Boolean = false,
    onPlay: () -> Unit,
) {
    val progress by Podcasts.progress.collectAsState()
    val saved = progress[episode.videoId]
    val state = remember(episode, saved) { episodeState(episode, saved) }
    val current = actions.currentVideoId == episode.videoId
    val anchor = remember { MenuAnchor() }
    val view = androidx.compose.ui.platform.LocalView.current
    val haptics = rememberHaptics()
    var menuOpen by remember { mutableStateOf(false) }
    val openShow = episode.showBrowseId?.takeIf { showShow }?.let { id -> { onOpenShow(id) } }
    val at = anchor.rect
    if (menuOpen && at != null) EpisodeMenu(episode, saved, state, at, openShow, onDismiss = { menuOpen = false }) {
        EpisodeRowBody(episode, state, current, actions.isPlaying, showShow, openShow = null, onPlay = {}, onMore = null, fillHeight = true)
    }
    // The Poster layout's lists carry a hairline under each row, as its song rows do.
    val hairline = if (posterLayout()) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.09f) else null
    Box(
        Modifier.fillMaxWidth().then(if (fillHeight) Modifier.fillMaxHeight() else Modifier)
            .menuAnchor(anchor, view)
            .menuClickable(onClick = onPlay, onLongClick = { haptics.press(); menuOpen = true })
            .then(if (hairline != null) Modifier.drawBehind {
                val y = size.height - 0.5.dp.toPx()
                drawLine(hairline, Offset(16.dp.toPx(), y), Offset(size.width - 16.dp.toPx(), y), 1.dp.toPx())
            } else Modifier),
    ) {
        EpisodeRowBody(episode, state, current, actions.isPlaying, showShow, openShow, onPlay, onMore = { menuOpen = true }, fillHeight = fillHeight)
    }
}

/**
 * The row's content, drawn the same in the list and lifted out over its menu ([onMore] null:
 * nothing in it then answers a tap, and there's no ⋯).
 */
@Composable
private fun EpisodeRowBody(
    episode: PodcastEpisode,
    state: EpisodeState,
    current: Boolean,
    playing: Boolean,
    showShow: Boolean,
    openShow: (() -> Unit)?,
    onPlay: () -> Unit,
    onMore: (() -> Unit)?,
    fillHeight: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val still = AppSettings.ui.collectAsState().value.reduceAnimation
    var expanded by remember { mutableStateOf(false) }
    // The title without tags on its end, and without the channel's credits when the show is named
    // beside it; the description without tags, links and "subscribe" lines, or none at all.
    val title = remember(episode.title, episode.showTitle) { EpisodeText.withoutCredits(EpisodeText.title(episode.title), episode.showTitle) }
    val about = remember(episode.description, episode.title) { EpisodeText.description(episode.description, episode.title) }
    val subscriptions by Podcasts.subscriptions.collectAsState()
    // The show's own square cover when it's one followed; the episode's picture, cropped square, otherwise.
    val art = remember(episode, subscriptions) {
        subscriptions.firstOrNull { it.browseId == episode.showBrowseId }?.thumbnailUrl?.artworkAt(ROW_ART_PX * 2) ?: episode.thumbnailUrl
    }
    Column(
        Modifier.fillMaxWidth().then(if (fillHeight) Modifier.fillMaxHeight() else Modifier).padding(start = 16.dp, end = 4.dp, top = 18.dp, bottom = 10.dp)
            .then(if (still) Modifier else Modifier.animateContentSize()),
    ) {
        Row(Modifier.padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Artwork(art, Modifier.size(EPISODE_ART), MaterialTheme.shapes.small, placeholder = ImageVector.vectorResource(AppIcons.Podcasts))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                EpisodeMeta(episode, showShow, openShow)
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium.scriptSafe(),
                    fontWeight = FontWeight.SemiBold,
                    color = when {
                        current -> colors.primary
                        state == EpisodeState.Played -> colors.onSurfaceVariant
                        else -> colors.onSurface
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
        }
        about?.let { d ->
            Text(
                d,
                style = MaterialTheme.typography.bodyMedium.scriptSafe(),
                color = colors.onSurfaceVariant,
                maxLines = if (expanded) 12 else 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 8.dp, end = 12.dp)
                    .then(if (onMore != null) Modifier.clickable(onClickLabel = Tr.t(if (expanded) "Show less" else "Show more")) { expanded = !expanded } else Modifier),
            )
        }
        if (fillHeight) Spacer(Modifier.weight(1f))
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            EpisodePlayButton(state, current, playing, enabled = onMore != null, onPlay = onPlay)
            Spacer(Modifier.weight(1f))
            val download by remember(episode.videoId) { Downloads.entry(episode.videoId) }.collectAsState(Downloads.entryNow(episode.videoId))
            download?.let { DownloadBadge(it.state, it.progress) }
            if (onMore != null) IconButton(onClick = onMore) {
                Icon(ImageVector.vectorResource(if (posterLayout()) AppIcons.MoreHoriz else AppIcons.MoreVert), "More options", tint = colors.onSurfaceVariant)
            } else Spacer(Modifier.size(48.dp))
        }
    }
}

/** The square picture at an episode row's start: as tall as a two-line title and its meta line. */
private val EPISODE_ART = 60.dp

/** "Show name · 1d ago": the show's name (a tap opens it) gives way first, so the date always shows whole. */
@Composable
private fun EpisodeMeta(episode: PodcastEpisode, showShow: Boolean, openShow: (() -> Unit)?) {
    val show = episode.showTitle.takeIf { showShow && it.isNotBlank() }
    val date = episode.published?.takeIf { it.isNotBlank() }
    if (show == null && date == null) return
    val style = MaterialTheme.typography.bodySmall.scriptSafe()
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (show != null) Text(
            show, style = style, fontWeight = FontWeight.Medium, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false).then(if (openShow != null) Modifier.clickable(onClickLabel = Tr.t("Go to show"), onClick = openShow) else Modifier),
        )
        if (date != null) Text(if (show != null) " · $date" else date, style = style, color = color, maxLines = 1, softWrap = false)
    }
}

/**
 * Play, saying where the episode stands: "▶ 49 min" when new, "▶ 24 min left" with how far it got
 * when started, "✓ Played" when heard. The one playing wears the accent, with moving bars.
 * Read out whole: "Resume, 24 min left".
 */
@Composable
internal fun EpisodePlayButton(state: EpisodeState, current: Boolean, playing: Boolean, enabled: Boolean = true, onPlay: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val played = state == EpisodeState.Played
    val face = when {
        current -> colors.primary
        played -> colors.onSurface.copy(alpha = 0.07f)
        else -> colors.primary.copy(alpha = if (colors.background.luminance() < 0.5f) 0.16f else 0.12f)
    }
    val ink = when {
        current -> colors.onPrimary
        played -> colors.onSurfaceVariant
        else -> colors.primary
    }
    val label = when (state) {
        is EpisodeState.New -> state.length ?: Tr.t("Play")
        is EpisodeState.Started -> state.left
        EpisodeState.Played -> Tr.t("Played")
    }
    val said = when {
        current -> Tr.f("Now playing, {0}", label)
        state is EpisodeState.Started -> Tr.f("Resume, {0}", label)
        played -> Tr.t("Played. Play again")
        state is EpisodeState.New && state.length != null -> Tr.f("Play, {0}", label)
        else -> Tr.t("Play")
    }
    Row(
        Modifier.height(36.dp).clip(CircleShape).background(face)
            .then(if (enabled) Modifier.clickable(role = Role.Button, onClick = onPlay) else Modifier)
            .clearAndSetSemantics {
                contentDescription = said
                role = Role.Button
                if (enabled) onClick { onPlay(); true }
            }
            .padding(start = 10.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            current -> NowPlayingBars(playing = playing, color = ink, modifier = Modifier.size(16.dp))
            played -> Icon(ImageVector.vectorResource(AppIcons.CheckCircle), null, Modifier.size(18.dp), tint = ink)
            else -> Icon(ImageVector.vectorResource(AppIcons.PlayArrow), null, Modifier.size(20.dp), tint = ink)
        }
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = ink, maxLines = 1, softWrap = false)
        if (state is EpisodeState.Started) {
            Spacer(Modifier.width(10.dp))
            ListenBar(state.fraction, Modifier.width(36.dp), color = ink, track = ink.copy(alpha = 0.25f))
        }
    }
}

/**
 * How far an episode was heard: one continuous rounded bar, the heard part over a quiet track,
 * as the player's own bar draws it. Never shorter than a dot once something was heard.
 */
@Composable
internal fun ListenBar(
    fraction: Float,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    track: Color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f),
    thickness: Dp = 4.dp,
) {
    Canvas(modifier.height(thickness)) {
        val h = size.height
        val r = CornerRadius(h / 2)
        drawRoundRect(track, cornerRadius = r)
        val f = fraction.coerceIn(0f, 1f)
        if (f > 0f) drawRoundRect(color, size = Size((size.width * f).coerceAtLeast(h), h), cornerRadius = r)
    }
}

/**
 * The episode's menu, in the app's long-press menu: the row lifts out with it. Played or
 * unplayed first; then download, the show's page and share.
 */
@Composable
private fun EpisodeMenu(
    episode: PodcastEpisode,
    saved: Podcasts.Progress?,
    state: EpisodeState,
    anchor: androidx.compose.ui.geometry.Rect,
    openShow: (() -> Unit)?,
    onDismiss: () -> Unit,
    preview: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val downloads by Downloads.entries.collectAsState()
    val download = downloads[episode.videoId]
    val song = remember(episode) { episode.toSong() }
    val entries = buildList {
        val played = state == EpisodeState.Played
        add(MenuEntry(if (played) "Mark as unplayed" else "Mark as played", ImageVector.vectorResource(if (played) AppIcons.History else AppIcons.CheckCircle), 0) {
            // Marking needs the episode kept: one never started is kept first, from the top.
            if (saved == null) Podcasts.starting(episode)
            Podcasts.markPlayed(episode.videoId, !played)
        })
        add(
            when (download?.state) {
                DownloadState.DONE -> MenuEntry("Remove download", ImageVector.vectorResource(AppIcons.DeleteOutline)) { Downloads.remove(context, episode.videoId) }
                DownloadState.QUEUED, DownloadState.DOWNLOADING -> MenuEntry("Cancel download", ImageVector.vectorResource(AppIcons.DeleteOutline)) { Downloads.remove(context, episode.videoId) }
                DownloadState.FAILED -> MenuEntry("Retry download", ImageVector.vectorResource(AppIcons.Download)) { Downloads.retry(context, episode.videoId) }
                null -> MenuEntry("Download", ImageVector.vectorResource(AppIcons.Download)) { Podcasts.starting(episode); Downloads.enqueue(context, song) }
            },
        )
        openShow?.let { add(MenuEntry("Go to show", ImageVector.vectorResource(AppIcons.Podcasts)) { it() }) }
        add(MenuEntry("Share", ImageVector.vectorResource(AppIcons.Share)) { com.opentune.ui.share.ShareCard.share(context, song) })
    }
    ContextMenu(anchor, onDismiss = onDismiss, entries = entries, preview = preview)
}

/**
 * An episode to pick up again: its picture, show and title, and under them Play with what's left
 * and how far it got, on a card washed faintly with the accent, as Library's lead tiles are.
 */
@Composable
internal fun ContinueCard(p: Podcasts.Progress, current: Boolean, playing: Boolean, modifier: Modifier = Modifier, onPlay: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val still = AppSettings.ui.collectAsState().value.reduceAnimation
    val dark = colors.background.luminance() < 0.5f
    val title = remember(p.episode) { EpisodeText.withoutCredits(EpisodeText.title(p.episode.title), p.episode.showTitle) }
    val state = remember(p) { episodeState(p.episode, p) }
    val shape = AppShapes.large
    Column(
        modifier
            .then(if (still) Modifier.clip(shape).clickable(onClick = onPlay) else Modifier.pressable(onPlay, 0.97f))
            .clip(shape)
            .background(colors.surfaceContainer)
            .background(Brush.linearGradient(listOf(colors.primary.copy(alpha = if (dark) 0.16f else 0.1f), colors.primary.copy(alpha = 0f))))
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Artwork(p.episode.thumbnailUrl, Modifier.size(64.dp), MaterialTheme.shapes.small, placeholder = ImageVector.vectorResource(AppIcons.Podcasts))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(p.episode.showTitle, style = MaterialTheme.typography.bodySmall.scriptSafe(), fontWeight = FontWeight.Medium,
                    color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(title, style = MaterialTheme.typography.titleSmall.scriptSafe(), fontWeight = FontWeight.SemiBold,
                    color = if (current) colors.primary else colors.onSurface, maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 12.dp).heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(colors.primary),
                contentAlignment = Alignment.Center,
            ) {
                if (current) NowPlayingBars(playing = playing, color = colors.onPrimary, modifier = Modifier.size(16.dp))
                else Icon(ImageVector.vectorResource(AppIcons.PlayArrow), null, Modifier.size(22.dp), tint = colors.onPrimary)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val left = (state as? EpisodeState.Started)?.left ?: Tr.t("In progress")
                Text(left, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                ListenBar(p.fraction, Modifier.fillMaxWidth())
            }
        }
    }
}
