package com.opentune.ui.player

import com.opentune.ui.theme.tabular
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.focusGroup
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import com.opentune.ui.theme.Icon
import androidx.compose.material3.MaterialTheme
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.animation.togetherWith
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opentune.data.lyrics.Lyrics
import com.opentune.data.model.artworkAt
import com.opentune.ui.LyricsState
import com.opentune.ui.components.Artwork
import com.opentune.ui.formatTime
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

/**
 * The player on its side: the cover fills the left, and the right holds
 * where the sound is going, the song, a slim time bar, the line being sung
 * with the next under it, the controls and the volume.
 * Tap the line being sung for all the lyrics, or use the queue button;
 * either takes the cover's place on the left, and the same tap goes back.
 */
@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun LandscapePlayer(
    state: PlayerUiState,
    position: () -> Long,
    lyricsPosition: () -> Long,
    actions: PlayerActions,
    liked: Boolean,
    device: String,
    onLike: () -> Unit,
    onMore: () -> Unit,
    onSignal: () -> Unit,
    onLyrics: () -> Unit,
    onQueue: () -> Unit,
    /** Lyrics or the queue, shown in the cover's place; null shows the cover. */
    side: (@Composable () -> Unit)? = null,
    /** Off while the full lyrics are on the left, so the lines aren't shown twice. */
    showLines: Boolean = true,
    /** The playback player's video picture, shown in the cover's place in video mode. */
    videoSurface: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit = {},
    /** Opens the video on the whole screen; null hides the button. */
    onFullScreen: (() -> Unit)? = null,
    /** Sends the video into a small window over other apps; null hides the button. */
    onPictureInPicture: (() -> Unit)? = null,
    /** The picture's width over height; 0 while unknown, taken as 16:9 until it's known. */
    videoAspect: Float = 0f,
    /** A frame of the picture has been drawn; until then the video's box shows the cover. */
    videoReady: () -> Boolean = { true },
) {
    val song = state.song
    val scheme = MaterialTheme.colorScheme
    val animate = !state.ui.reduceAnimation
    var previousRolls by remember { mutableIntStateOf(0) }
    var nextRolls by remember { mutableIntStateOf(0) }
    val haptics = com.opentune.ui.components.rememberHaptics()
    var showCast by remember { mutableStateOf(false) }
    var showOutput by remember { mutableStateOf(false) }
    val outputRoute = rememberOutputRoute()
    // A tablet on its side, not a phone: the cover and the controls kept to a size that
    // reads as one group in the middle of the screen, rather than a cover the screen's
    // whole height and a narrow column whose parts drift to its far ends.
    val large = androidx.compose.ui.platform.LocalConfiguration.current.let { minOf(it.screenWidthDp, it.screenHeightDp) } >= com.opentune.ui.LARGE_SCREEN_MIN_DP
    // Lyrics or the queue in the cover's place run the screen's height, and the controls with them.
    val groupHeight = if (large && side == null) LARGE_GROUP_HEIGHT_SHARE else 1f
    Row(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout))
            .padding(horizontal = if (large) 48.dp else 28.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (large) Arrangement.Center else Arrangement.Start,
    ) {
        if (side != null) {
            Box(Modifier.weight(1.1f).fillMaxHeight()) { side() }
        } else if (state.videoMode) {
            // The music video in the cover's place, as wide as it needs: turned on its side in
            // video mode, the player used to show the still cover and no picture at all.
            ArtworkSwipeArea(
                onSwipeNext = actions.next,
                onSwipePrevious = actions.previous,
                modifier = Modifier.weight(1.1f).fillMaxHeight(),
            ) {
                LandscapeVideoBox(
                    artworkUrl = song.thumbnailUrl,
                    aspect = videoAspect,
                    ready = videoReady,
                    animate = animate,
                    picture = videoSurface,
                    onFullScreen = onFullScreen,
                    onPictureInPicture = onPictureInPicture,
                    modifier = Modifier.matchParentSize(),
                )
            }
        } else {
            ArtworkSwipeArea(
                onSwipeNext = actions.next,
                onSwipePrevious = actions.previous,
                modifier = Modifier.fillMaxHeight(groupHeight).aspectRatio(1f, matchHeightConstraintsFirst = true),
            ) {
                Artwork(
                    song.thumbnailUrl.artworkAt(1080),
                    Modifier.fillMaxSize().shadow(18.dp, RoundedCornerShape(16.dp)),
                    RoundedCornerShape(16.dp),
                )
            }
        }
        Spacer(Modifier.width(if (large) 48.dp else 32.dp))
        BoxWithConstraints(
            (if (large) Modifier.weight(1f, fill = false).widthIn(max = LARGE_CONTROLS_MAX_WIDTH) else Modifier.weight(1f))
                .fillMaxHeight(groupHeight).focusGroup(),
        ) {
            // Short screens drop the coming lines first, then the volume.
            val roomy = maxHeight >= 300.dp
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.Top) {
                    // Lyrics or the queue in the cover's place: the cover stays in sight, small, before the title.
                    if (side != null) {
                        Artwork(
                            song.thumbnailUrl.artworkAt(com.opentune.data.model.ROW_ART_PX),
                            Modifier.padding(top = 4.dp, end = 14.dp).size(64.dp),
                            RoundedCornerShape(10.dp),
                        )
                    }
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(device, style = MaterialTheme.typography.labelLarge, color = scheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.width(4.dp))
                            Icon(outputRoute.icon, null, Modifier.size(14.dp), tint = scheme.primary)
                        }
                        // The title and the artist — album line open the song sheet, as on the upright player.
                        val songSheet = LocalSongSheet.current
                        val sheetTap = if (songSheet != null) Modifier.clickable(onClickLabel = "Song info", onClick = songSheet) else Modifier
                        Text(song.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = sheetTap)
                        Text(
                            listOfNotNull(song.artist.takeIf { it.isNotBlank() }, song.albumName?.takeIf { it.isNotBlank() }).joinToString(" — "),
                            modifier = sheetTap,
                            style = MaterialTheme.typography.titleMedium,
                            color = scheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    RoundIcon(ImageVector.vectorResource(AppIcons.MoreHoriz), "More", onMore)
                    RoundIcon(ImageVector.vectorResource(AppIcons.KeyboardArrowDown), "Close player", actions.collapse)
                }
                TimeBar(position, state.durationMs, actions.seekTo)
                // The Song | Video switch, as on the upright player, beside the quality.
                if (state.ui.sourcePill || state.videoAvailable) Row(
                    Modifier.align(Alignment.CenterHorizontally),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (state.videoAvailable) SongVideoToggle(
                        state.videoMode, actions.setVideoMode,
                        isEpisode = com.opentune.data.podcasts.Podcasts.isEpisode(song.videoId) || com.opentune.data.podcasts.PodcastFeeds.isFeedEpisode(song.videoId) ||
                            com.opentune.data.audiobooks.Audiobooks.isChapter(song.videoId),
                    )
                    if (state.ui.sourcePill) SourceQualityBadge(song.videoId, state.audioFormat, onClick = onSignal)
                }
                // The line being sung and the next, together above the controls, in the lyrics' own type.
                val lines = if (showLines) rememberLyricLines(state.lyrics, lyricsPosition) else null
                if (lines != null) LyricsPeek(lines, next = roomy, animate = animate, onClick = onLyrics)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    val likeColor = rememberCoverLikeColor(song.thumbnailUrl, fallback = scheme.primary)
                    RoundIcon(if (liked) ImageVector.vectorResource(AppIcons.Favorite) else ImageVector.vectorResource(AppIcons.FavoriteBorder), if (liked) "Unlike" else "Like", { haptics.pattern(if (liked) com.opentune.ui.components.Haptics.Pattern.OFF else com.opentune.ui.components.Haptics.Pattern.LIKE); onLike() }, tint = if (liked) likeColor else scheme.onSurface)
                    Row(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
                        Tap("Previous", { haptics.pattern(com.opentune.ui.components.Haptics.Pattern.PREVIOUS); previousRolls++; actions.previous() }) { SkipGlyph(false, previousRolls, scheme.onSurface, animate, Modifier.size(38.dp)) }
                        Tap(if (state.isPlaying) "Pause" else "Play", { haptics.pattern(if (state.isPlaying) com.opentune.ui.components.Haptics.Pattern.PAUSE else com.opentune.ui.components.Haptics.Pattern.PLAY); actions.togglePlay() }) { PlayPauseGlyph(state.isPlaying, scheme.onSurface, animate, Modifier.size(54.dp)) }
                        Tap("Next", { haptics.pattern(com.opentune.ui.components.Haptics.Pattern.NEXT); nextRolls++; actions.next() }, enabled = state.hasNext) {
                            SkipGlyph(true, nextRolls, scheme.onSurface.copy(alpha = if (state.hasNext) 1f else 0.35f), animate, Modifier.size(38.dp))
                        }
                    }
                    val context = LocalContext.current
                    RoundIcon(ImageVector.vectorResource(AppIcons.SpeakerGroup), "Choose where it plays", { openOutputSwitcher(context) })
                    RoundIcon(
                        outputRoute.icon,
                        "Audio output",
                        { showOutput = true },
                        tint = if (outputRoute == OutputRoute.CAST) scheme.primary else scheme.onSurface,
                    )
                    if (showOutput) com.opentune.ui.cast.AudioOutputSheet(
                        onDismiss = { showOutput = false },
                        onCast = { showOutput = false; showCast = true },
                        onPipeline = { showOutput = false; onSignal() },
                        onDevices = { showOutput = false; actions.openDevices() },
                    )
                    if (showCast) com.opentune.ui.cast.CastSheet(onDismiss = { showCast = false })
                }
                if (roomy) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { VolumeBar() }
                        RoundIcon(ImageVector.vectorResource(AppIcons.QueueMusic), "Queue", onQueue)
                    }
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { RoundIcon(ImageVector.vectorResource(AppIcons.QueueMusic), "Queue", onQueue) }
                }
            }
        }
    }
}

/**
 * The music video sideways: a box at the picture's own shape (16:9 until its shape is
 * known), as large as the cover's place holds and centred in it, rounded like the upright
 * player's box ([VIDEO_BOX_CORNER]). The box itself is cut, so the picture's corners, any
 * bars around it and the cover before it are all rounded alike. Until the picture's first
 * frame is drawn ([ready]) the cover fills the box, cut to it, and fades off the picture
 * once a frame has come; its buttons ride the box's bottom corners.
 */
@Composable
private fun LandscapeVideoBox(
    artworkUrl: String?,
    aspect: Float,
    ready: () -> Boolean,
    animate: Boolean,
    picture: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit,
    onFullScreen: (() -> Unit)?,
    onPictureInPicture: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val pictureIn = remember { androidx.compose.animation.core.Animatable(if (ready()) 1f else 0f) }
    val latestReady by rememberUpdatedState(ready)
    LaunchedEffect(animate) {
        androidx.compose.runtime.snapshotFlow { latestReady() }.collect { drawn ->
            val to = if (drawn) 1f else 0f
            if (!animate) pictureIn.snapTo(to)
            else pictureIn.animateTo(to, androidx.compose.animation.core.tween(if (drawn) VIDEO_PICTURE_IN_MS else VIDEO_PICTURE_OUT_MS))
        }
    }
    val coverShown by remember { derivedStateOf { pictureIn.value < 1f } }
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val a = if (aspect.isFinite() && aspect > 0f) aspect else VIDEO_ASSUMED_ASPECT
        val w = minOf(maxWidth, maxHeight * a)
        val shape = RoundedCornerShape(VIDEO_BOX_CORNER)
        Box(
            Modifier
                .size(w, w / a)
                .shadow(
                    16.dp, shape, clip = true,
                    ambientColor = androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.22f),
                    spotColor = androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.16f),
                )
                .testTag("landscape-video-box"),
        ) {
            picture()
            // The cover over the picture until its first frame: never the surface's empty,
            // clear box, and never a square cover inside the rounded one.
            if (coverShown) {
                val context = LocalContext.current
                val url = artworkUrl.artworkAt(com.opentune.data.model.PLAYER_ART_PX)
                androidx.compose.foundation.Image(
                    coil3.compose.rememberAsyncImagePainter(
                        remember(url) { coil3.request.ImageRequest.Builder(context).data(url).build() },
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    ),
                    contentDescription = null,
                    modifier = Modifier
                        .matchParentSize()
                        .graphicsLayer { alpha = 1f - pictureIn.value }
                        .testTag("landscape-video-cover"),
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                )
            }
            if (onFullScreen != null) FullScreenButton(
                onFullScreen,
                Modifier.align(Alignment.BottomEnd).padding(8.dp)
                    .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.35f), CircleShape),
                tint = androidx.compose.ui.graphics.Color.White,
            )
            if (onPictureInPicture != null) PictureInPictureButton(
                onPictureInPicture,
                Modifier.align(Alignment.BottomStart).padding(8.dp)
                    .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.35f), CircleShape),
                tint = androidx.compose.ui.graphics.Color.White,
            )
        }
    }
}

/** On a large screen, the share of the height the cover and the controls beside it take. */
private const val LARGE_GROUP_HEIGHT_SHARE = 0.78f

/** On a large screen, the widest the controls beside the cover get. */
private val LARGE_CONTROLS_MAX_WIDTH = 520.dp

/** Where the song is in its synced lyrics: the line being sung and the one after it. */
private data class PeekLines(val index: Int, val now: String, val next: String)

/** The line being sung and the one after it; null without synced lyrics. */
@Composable
private fun rememberLyricLines(lyrics: LyricsState, position: () -> Long): PeekLines? {
    val pos by rememberUpdatedState(position)
    val synced = (lyrics as? LyricsState.Found)?.lyrics as? Lyrics.Synced
    val lines by remember(synced) {
        derivedStateOf {
            val list = synced?.lines?.filter { it.text.isNotBlank() }.orEmpty()
            if (list.isEmpty()) return@derivedStateOf null
            val at = list.indexOfLast { it.startMs <= pos() }.coerceAtLeast(0)
            PeekLines(at, list[at].text, list.getOrNull(at + 1)?.text.orEmpty())
        }
    }
    return lines
}

/**
 * The lyrics in brief beside the cover: the line being sung, large and
 * bright, and the next one dimmer under it. As a line starts, the pair
 * slides up a step, so the next line rises into the lit place. Tapping
 * opens all the lyrics.
 */
@Composable
private fun LyricsPeek(lines: PeekLines, next: Boolean, animate: Boolean, onClick: () -> Unit) {
    val ink = MaterialTheme.colorScheme.onSurface
    val now = com.opentune.ui.theme.LyricsTextStyle.copy(fontFamily = MaterialTheme.typography.bodyLarge.fontFamily, fontSize = 22.sp, lineHeight = 27.sp)
    val after = now.copy(fontSize = 17.sp, lineHeight = 22.sp)
    androidx.compose.animation.AnimatedContent(
        targetState = lines,
        contentKey = { it.index },
        transitionSpec = {
            (if (!animate) androidx.compose.animation.EnterTransition.None togetherWith androidx.compose.animation.ExitTransition.None
            else {
                val forward = targetState.index > initialState.index
                (androidx.compose.animation.slideInVertically(androidx.compose.animation.core.spring(dampingRatio = 1f, stiffness = 380f)) { if (forward) it / 3 else -it / 3 } +
                        androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(260, delayMillis = 60))) togetherWith
                        (androidx.compose.animation.slideOutVertically(androidx.compose.animation.core.tween(240)) { if (forward) -it / 3 else it / 3 } +
                                androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(180)))
            }) using androidx.compose.animation.SizeTransform(clip = false) { _, _ -> androidx.compose.animation.core.snap() }
        },
        label = "peek",
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
    ) { shown ->
        Column(Modifier.fillMaxWidth()) {
            Text(shown.now, style = now, color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (next && shown.next.isNotEmpty()) {
                Text(
                    shown.next,
                    style = after,
                    color = ink.copy(alpha = 0.45f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
}

/** Elapsed time, a slim bar to drag or tap, and the time left. */
@Composable
private fun TimeBar(position: () -> Long, durationMs: Long, onSeek: (Long) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    var drag by remember { mutableStateOf<Float?>(null) }
    // The bar reads the position as it's drawn, and the times only change once a second: read
    // here while composing, the whole bar and its times were built again on every frame.
    val now by rememberUpdatedState(position)
    fun fraction(): Float = drag ?: if (durationMs > 0) (now().toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val shownMs by remember(durationMs) { derivedStateOf { (fraction() * durationMs).toLong() / 1000 * 1000 } }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(formatTime(shownMs), style = MaterialTheme.typography.labelLarge.tabular, color = scheme.primary)
        Box(
            Modifier
                .weight(1f)
                .height(28.dp)
                .padding(horizontal = 12.dp)
                .pointerInput(durationMs) {
                    detectTapGestures { o -> if (durationMs > 0) onSeek(((o.x / size.width).coerceIn(0f, 1f) * durationMs).toLong()) }
                }
                .pointerInput(durationMs) {
                    detectHorizontalDragGestures(
                        onDragStart = { o -> drag = (o.x / size.width).coerceIn(0f, 1f) },
                        onDragEnd = { drag?.let { if (durationMs > 0) onSeek((it * durationMs).toLong()) }; drag = null },
                        onDragCancel = { drag = null },
                    ) { change, _ -> drag = (change.position.x / size.width).coerceIn(0f, 1f) }
                }
                .drawBehind {
                    val h = (if (drag != null) 8 else 6).dp.toPx()
                    val top = (size.height - h) / 2f
                    drawRoundRect(scheme.onSurface.copy(alpha = 0.22f), Offset(0f, top), Size(size.width, h), CornerRadius(h / 2f))
                    drawRoundRect(scheme.onSurface.copy(alpha = 0.85f), Offset(0f, top), Size(size.width * fraction(), h), CornerRadius(h / 2f))
                },
        )
        Text("-" + formatTime((durationMs - shownMs).coerceAtLeast(0)), style = MaterialTheme.typography.labelLarge.tabular, color = scheme.primary)
    }
}

@Composable
private fun RoundIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit, tint: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurface) {
    Box(Modifier.size(44.dp).clip(CircleShape).clickable(interactionSource = remember { MutableInteractionSource() }, indication = com.opentune.ui.components.FocusRing(CircleShape), onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, label, Modifier.size(24.dp), tint = tint)
    }
}

@Composable
private fun Tap(label: String, onClick: () -> Unit, enabled: Boolean = true, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier
            .size(64.dp)
            .clip(CircleShape)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = com.opentune.ui.components.FocusRing(CircleShape), enabled = enabled, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** The system's picker for where audio plays, or Bluetooth settings where there's none. */
internal fun openOutputSwitcher(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        if (runCatching { android.media.MediaRouter2.getInstance(context).showSystemOutputSwitcher() }.getOrDefault(false)) return
    }
    val panel = Intent("com.android.settings.panel.action.MEDIA_OUTPUT")
        .putExtra("com.android.settings.panel.extra.PACKAGE_NAME", context.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (runCatching { context.startActivity(panel) }.isSuccess) return
    runCatching { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
