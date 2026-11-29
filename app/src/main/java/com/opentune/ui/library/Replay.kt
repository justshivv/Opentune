package com.opentune.ui.library

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.core.content.ContextCompat
import com.opentune.data.settings.AppSettings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.opentune.ui.theme.Icon
import androidx.compose.material3.IconButton
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.opentune.data.history.ReplaySummary
import com.opentune.data.history.TopEntry
import com.opentune.data.model.CARD_ART_PX
import com.opentune.data.model.artworkAt
import com.opentune.ui.components.Artwork
import java.util.Calendar
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

/** Which stretch of listening Replay covers: this calendar week, month or year, or all of it. */
internal enum class ReplayRange(val label: String, val word: String, val opening: String) {
    WEEK("Weekly", "week", "This week"),
    MONTH("Monthly", "month", "This month"),
    YEAR("Yearly", "year", "This year"),
    ALL("Lifetime", "time", "Over time");

    fun since(now: Long = System.currentTimeMillis()): Long {
        if (this == ALL) return 0L
        val c = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        when (this) {
            WEEK -> { c.firstDayOfWeek = Calendar.MONDAY; c.set(Calendar.DAY_OF_WEEK, Calendar.MONDAY); if (c.timeInMillis > now) c.add(Calendar.DAY_OF_YEAR, -7) }
            MONTH -> c.set(Calendar.DAY_OF_MONTH, 1)
            else -> c.set(Calendar.DAY_OF_YEAR, 1)
        }
        return c.timeInMillis
    }

    /** Under the page's title, and on the cards: "This week", "October 2026", "2026", "All time". */
    fun heading(now: Long = System.currentTimeMillis()): String {
        val c = Calendar.getInstance().apply { timeInMillis = now }
        return when (this) {
            WEEK -> "This week"
            MONTH -> "${c.getDisplayName(Calendar.MONTH, Calendar.LONG, java.util.Locale.getDefault())} ${c.get(Calendar.YEAR)}"
            YEAR -> "${c.get(Calendar.YEAR)}"
            ALL -> "All time"
        }
    }
}

/** Each card's own colours, top to bottom: listening, top song, top artist, top album. */
private val CardColors = listOf(
    Color(0xFF5E1C5C) to Color(0xFF2E1030),
    Color(0xFF6B2466) to Color(0xFF321234),
    Color(0xFF2F4B49) to Color(0xFF17221F),
    Color(0xFF15558A) to Color(0xFF0B2A47),
)

/** The colour a page behind card [index] takes. */
internal fun replayTint(index: Int): Color = CardColors[index.coerceIn(0, CardColors.lastIndex)].first

/**
 * [summary] with each top artist's own photo in place of a song cover, looked up for the
 * first dozen ([com.opentune.data.history.ArtistFaces]) all at once and swapped in
 * together, so the pages change once. Covers stay where no photo is found.
 */
@Composable
private fun rememberArtistFaces(summary: ReplaySummary): ReplaySummary {
    val faces = remember(summary) {
        androidx.compose.runtime.mutableStateOf(summary.topArtists.mapNotNull { a -> com.opentune.data.history.ArtistFaces.cached(a.title)?.let { a.key to it } }.toMap())
    }
    LaunchedEffect(summary) {
        val wanted = summary.topArtists.take(FACES_LOOKED_UP).filter { it.key !in faces.value }
        if (wanted.isEmpty()) return@LaunchedEffect
        val got = kotlinx.coroutines.coroutineScope {
            wanted.map { a ->
                async {
                    // The song's artist id is theirs only when they're its first-billed artist.
                    val id = a.song?.takeIf { com.opentune.data.history.Wrapped.mainArtist(it.artist).equals(a.title, ignoreCase = true) }?.artistId
                    com.opentune.data.history.ArtistFaces.photoFor(a.title, id)?.let { a.key to it }
                }
            }.mapNotNull { it.await() }
        }
        if (got.isNotEmpty()) faces.value = faces.value + got
    }
    val found = faces.value
    return remember(summary, found) {
        if (found.isEmpty()) summary else summary.copy(topArtists = summary.topArtists.map { it.copy(thumbnailUrl = found[it.key] ?: it.thumbnailUrl) })
    }
}

private const val FACES_LOOKED_UP = 12

private fun minutes(ms: Long) = TimeUnit.MILLISECONDS.toMinutes(ms)
private fun plays(n: Int) = if (n == 1) "1 Play" else com.opentune.i18n.Tr.f("{0} Plays", n)

/** "09/26": the month of the first listen kept on this device. */
internal fun memberSince(firstListen: Long?): String {
    val c = Calendar.getInstance().apply { timeInMillis = firstListen ?: System.currentTimeMillis() }
    return "%02d/%02d".format(c.get(Calendar.MONTH) + 1, c.get(Calendar.YEAR) % 100)
}

private class CardFace(val value: String, val label: String, val detail: String)

/**
 * "Your listening experience": minutes listened, then the top song, artist and album,
 * a card each, swiped through one at a time. [onCard] hears which card is in front.
 */
@Composable
internal fun ReplayCards(
    summary: ReplaySummary,
    range: ReplayRange,
    name: String,
    since: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onCard: (Int) -> Unit = {},
) {
    val faces = buildList {
        add(CardFace("${minutes(summary.listenedMs)}", "MINUTES LISTENED", "${plays(summary.totalPlays)} · ${range.heading()}"))
        summary.topSongs.firstOrNull()?.let { add(CardFace(it.title, "TOP SONG", "${it.subtitle} · ${plays(it.plays)}")) }
        summary.topArtists.firstOrNull()?.let { add(CardFace(it.title, "TOP ARTIST", com.opentune.i18n.Tr.f("{0} min · {1}", minutes(it.listenedMs), plays(it.plays)))) }
        summary.topAlbums.firstOrNull()?.let { add(CardFace(it.title, "TOP ALBUM", com.opentune.i18n.Tr.f("{0} · {1} min", it.subtitle, minutes(it.listenedMs)))) }
    }
    val list = rememberLazyListState()
    LaunchedEffect(list) {
        snapshotFlow {
            val info = list.layoutInfo.visibleItemsInfo.firstOrNull() ?: return@snapshotFlow 0
            // The card most in view: the first, until it's more than half gone.
            if (info.offset < -info.size / 2) info.index + 1 else info.index
        }.collect(onCard)
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val width = (maxWidth - 56.dp).coerceAtMost(420.dp)
        LazyRow(
            state = list,
            flingBehavior = rememberSnapFlingBehavior(list),
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            itemsIndexed(faces) { i, face -> ExperienceCard(face, i, name, since, onClick, Modifier.width(width)) }
        }
    }
}

@Composable
private fun ExperienceCard(face: CardFace, index: Int, name: String, since: String, onClick: () -> Unit, modifier: Modifier) {
    val (top, bottom) = CardColors[index.coerceIn(0, CardColors.lastIndex)]
    val shape = RoundedCornerShape(28.dp)
    val lift = Shadow(Color.Black.copy(alpha = 0.45f), blurRadius = 18f)
    Column(
        modifier.height(200.dp).clip(shape)
            .background(Brush.linearGradient(listOf(top, bottom)))
            .clickable(onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("YOUR LISTENING EXPERIENCE", Modifier.weight(1f), color = Color.White.copy(alpha = 0.85f),
                fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.6.sp, maxLines = 1)
            Icon(painterResource(com.opentune.R.drawable.ic_launcher_monochrome), null, Modifier.size(40.dp).offset(x = 8.dp), tint = Color.White)
        }
        Spacer(Modifier.weight(1f))
        Text(face.value, color = Color.White, style = TextStyle(fontSize = if (face.value.length > 14) 26.sp else 34.sp,
            fontWeight = FontWeight.ExtraBold, lineHeight = 32.sp, shadow = lift), maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(face.label, color = Color.White.copy(alpha = 0.75f), fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
        Spacer(Modifier.weight(1f))
        Row(verticalAlignment = Alignment.Bottom) {
            Column(Modifier.weight(1f)) {
                Text(name.uppercase(), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.6.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(face.detail, color = Color.White.copy(alpha = 0.7f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("MEMBER SINCE", color = Color.White.copy(alpha = 0.7f), fontSize = 8.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
                Text(since, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
            }
        }
    }
}


/**
 * One page of the story: its colours, its name in a saved picture's file name, and what's
 * on it: the words at the top, the picture in the middle, which is given all the room left
 * and sizes itself to it, and what sits at the foot.
 */
private class StoryPage(
    val id: String,
    val top: Color,
    val bottom: Color,
    val heading: @Composable () -> Unit,
    val stage: @Composable BoxWithConstraintsScope.() -> Unit,
    val foot: @Composable ColumnScope.() -> Unit = {},
)

/**
 * How a page is drawn in the room it has: [k] scales its words and rows (under 1 on a
 * small phone, over on a tall one or a tablet), [chart] is how tall its bars are.
 */
private class StoryMetrics(val k: Float, val chart: Dp)

private val LocalStory = staticCompositionLocalOf { StoryMetrics(1f, 72.dp) }

/** Words and rows grow with the page, measured against a 640dp-tall, 350dp-wide column. */
internal fun storyScale(width: Dp, height: Dp, wide: Boolean): Float {
    val k = if (wide) minOf(height / 380.dp, width / 2 / 350.dp) else minOf(height / 640.dp, width / 350.dp)
    return k.coerceIn(0.8f, 1.3f)
}

/** A tablet's page keeps to a column about as wide as a large phone's. */
private val MAX_COLUMN = 600.dp

private const val PAGE_MS = 6_000

/** The shared picture: a phone story's size, 9:16, the same on every phone. */
internal const val SHARE_WIDTH = 1080
internal const val SHARE_HEIGHT = 1920

/** The shared picture is laid out as a 412dp-wide phone, at full scale and the standard font size, whatever this one is. */
private val ShareDensity = Density(SHARE_WIDTH / 412f, fontScale = 1f)

/**
 * The saved picture's file name: "NepTune-Replay-2026-top-album-20261129-201502.png", the
 * period ("2026", "2026-11", "2026-W48" or "All-time"), the page and the moment it was saved,
 * so a later save never replaces an earlier one.
 */
internal fun replayFileName(range: ReplayRange, card: String, nowMs: Long): String {
    val c = Calendar.getInstance(java.util.Locale.US).apply { timeInMillis = nowMs; firstDayOfWeek = Calendar.MONDAY; minimalDaysInFirstWeek = 4 }
    val period = when (range) {
        ReplayRange.YEAR -> "${c.get(Calendar.YEAR)}"
        ReplayRange.MONTH -> "%d-%02d".format(java.util.Locale.US, c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1)
        ReplayRange.WEEK -> "%d-W%02d".format(java.util.Locale.US, c.getWeekYear(), c.get(Calendar.WEEK_OF_YEAR))
        ReplayRange.ALL -> "All-time"
    }
    val at = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date(nowMs))
    return "NepTune-Replay-$period-$card-$at.png"
}

/**
 * "Play your Replay": the period told a page at a time, as a story. It moves on by
 * itself; a tap on the right goes on, on the left goes back (the remote's arrows too),
 * and each page can be shared as a picture or saved to the phone's photos.
 */
@Composable
internal fun ReplayStory(summary: ReplaySummary, range: ReplayRange, onDismiss: () -> Unit, startPage: Int = 0) {
    // The artists with their own photos, not the cover of a song of theirs, once they're found.
    val withFaces = rememberArtistFaces(summary)
    val pages = remember(withFaces, range) { storyPages(withFaces, range) }
    var page by remember { mutableIntStateOf(startPage.coerceIn(0, pages.lastIndex)) }
    var progress by remember { mutableFloatStateOf(0f) }
    var held by remember { mutableStateOf(false) }
    // The share menu, and the picture taken as it opened: what Share and Save hand on.
    var menu by remember { mutableStateOf(false) }
    var taken by remember { mutableStateOf<Pair<Bitmap, String>?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val ui by AppSettings.ui.collectAsState()
    val picture = rememberGraphicsLayer()
    val focus = remember { FocusRequester() }
    // Timed by frames rather than an animation, so turning animations off in the
    // system settings doesn't run every page out at once. Holding a finger down, or
    // the share menu being open, pauses.
    LaunchedEffect(page) {
        progress = 0f
        var last = withFrameMillis { it }
        while (progress < 1f) {
            val now = withFrameMillis { it }
            if (!held && !menu) progress = (progress + (now - last) / PAGE_MS.toFloat()).coerceAtMost(1f)
            last = now
        }
        if (page < pages.lastIndex) page++
    }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val go: (Int) -> Unit = { by -> page = (page + by).coerceIn(0, pages.lastIndex) }

    fun save(bitmap: Bitmap, name: String) {
        scope.launch {
            val uri = runCatching { com.opentune.ui.share.ShareCard.saveImage(context, bitmap, name) }
                .onFailure { com.opentune.data.DebugLog.w("ReplayStory", "couldn't save the page", it) }.getOrNull()
            when {
                uri == null -> com.opentune.data.Pills.error("Couldn't save the picture", context)
                // Shown from the gallery's own viewer; a plain file (before Android 10, when the
                // media store didn't take it) can't be handed to another app, so it's just noted.
                uri.scheme == "content" -> com.opentune.data.Pills.withAction(
                    com.opentune.i18n.Tr.t("Saved to Pictures/NepTune"), com.opentune.i18n.Tr.t("Show"),
                ) { showPicture(context, uri) }
                else -> com.opentune.data.Pills.done("Saved to Pictures/NepTune", context)
            }
        }
    }
    val storage = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val (bitmap, name) = taken ?: return@rememberLauncherForActivityResult
        if (granted) save(bitmap, name) else com.opentune.data.Pills.error("Storage access is needed to save the picture", context)
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val p = pages[page]
        BoxWithConstraints(
            Modifier.fillMaxSize().background(Color.Black)
                .focusRequester(focus).focusable()
                .onKeyEvent { e ->
                    if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                    when (e.key) {
                        Key.DirectionRight -> { go(1); true }
                        Key.DirectionLeft -> { go(-1); true }
                        else -> false
                    }
                }
                .pointerInput(pages.size) {
                    detectTapGestures(
                        onPress = { held = true; tryAwaitRelease(); held = false },
                        onLongPress = { },
                        onTap = { at -> go(if (at.x < size.width / 3f) -1 else 1) },
                    )
                },
        ) {
            // What's shared: the page laid out again as a story-sized picture, without the
            // bars and buttons and the room kept for them. Recorded, never drawn here.
            SharePicture(p, range, picture)
            // On its side, the foot goes beside the picture and the buttons keep to the right edge.
            val wide = maxWidth > maxHeight * 1.15f
            StoryFace(
                p, range, wide,
                Modifier.fillMaxSize()
                    .background(Brush.verticalGradient(listOf(p.top, p.bottom)))
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .then(if (wide) Modifier.padding(start = 20.dp, end = 76.dp, top = 40.dp, bottom = 16.dp) else Modifier.padding(start = 20.dp, end = 20.dp, top = 56.dp, bottom = 76.dp)),
            )
            Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 16.dp, vertical = 10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth().padding(end = 48.dp, top = 14.dp)) {
                    pages.indices.forEach { i ->
                        val fill = when { i < page -> 1f; i == page -> progress; else -> 0f }
                        Box(Modifier.weight(1f).height(3.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.3f))) {
                            Box(Modifier.fillMaxWidth(fill).height(3.dp).background(Color.White))
                        }
                    }
                }
            }
            IconButton(onClick = onDismiss, modifier = Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.safeDrawing).padding(4.dp)) {
                Icon(ImageVector.vectorResource(AppIcons.Close), "Close", tint = Color.White)
            }
            Box(Modifier.align(Alignment.BottomEnd).windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp)) {
                IconButton(
                    onClick = {
                        scope.launch {
                            val bitmap = runCatching { picture.toImageBitmap().asAndroidBitmap() }
                                .onFailure { com.opentune.data.DebugLog.w("ReplayStory", "couldn't take the page", it) }.getOrNull()
                            taken = bitmap?.let { it to replayFileName(range, p.id, System.currentTimeMillis()) }
                            menu = true
                        }
                    },
                    modifier = Modifier.size(48.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.16f)),
                ) { Icon(ImageVector.vectorResource(AppIcons.IosShare), "Share this page", tint = Color.White) }
                ShareMenu(
                    open = menu,
                    ready = taken != null,
                    onDismiss = { menu = false },
                    onShare = {
                        menu = false
                        scope.launch { com.opentune.ui.share.ShareCard.sendImage(context, taken?.first, "replay.png", null, "My Replay") }
                    },
                    onSave = {
                        menu = false
                        val (bitmap, name) = taken ?: return@ShareMenu
                        if (com.opentune.ui.share.ShareCard.saveNeedsPermission &&
                            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
                        ) {
                            storage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        } else {
                            save(bitmap, name)
                        }
                    },
                )
            }
            // "Saved", over the story: the app's own notes sit in the window under this one.
            com.opentune.ui.components.PillHost(ui.reduceAnimation, Modifier.align(Alignment.TopCenter))
        }
    }
}

/** Share or save the page: the app's small menu, opening from the share button. */
@Composable
private fun ShareMenu(open: Boolean, ready: Boolean, onDismiss: () -> Unit, onShare: () -> Unit, onSave: () -> Unit) {
    DropdownMenu(open, onDismiss, shape = RoundedCornerShape(20.dp)) {
        DropdownMenuItem(
            text = { Text("Share") },
            leadingIcon = { Icon(ImageVector.vectorResource(AppIcons.IosShare), null) },
            enabled = ready,
            onClick = onShare,
        )
        DropdownMenuItem(
            text = { Text("Save to Photos") },
            leadingIcon = { Icon(ImageVector.vectorResource(AppIcons.Download), null) },
            enabled = ready,
            onClick = onSave,
        )
    }
}

/** Opens a saved picture in the phone's gallery or photo viewer, if it has one. */
private fun showPicture(context: android.content.Context, uri: android.net.Uri) {
    val view = android.content.Intent(android.content.Intent.ACTION_VIEW)
        .setDataAndType(uri, "image/png")
        .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(view) }
}

/**
 * [page] laid out as the shared picture, [SHARE_WIDTH] by [SHARE_HEIGHT], and recorded into
 * [layer] without being drawn: the same page, filling a story frame edge to edge with even
 * margins, and nothing kept clear for the bars and buttons that aren't on it.
 */
@Composable
private fun SharePicture(page: StoryPage, range: ReplayRange, layer: GraphicsLayer) {
    CompositionLocalProvider(LocalDensity provides ShareDensity) {
        Box(Modifier.size(0.dp).wrapContentSize(Alignment.TopStart, unbounded = true)) {
            val size = with(ShareDensity) { Modifier.requiredSize(SHARE_WIDTH.toDp(), SHARE_HEIGHT.toDp()) }
            StoryFace(
                page, range, wide = false,
                size.clearAndSetSemantics { }
                    .drawWithContent { layer.record { this@drawWithContent.drawContent() } }
                    .background(Brush.verticalGradient(listOf(page.top, page.bottom)))
                    // About 7% of the width all round.
                    .padding(horizontal = 28.dp, vertical = 30.dp),
            )
        }
    }
}

/** Page [index] of the story for [summary], as the shared picture recorded into [layer]. */
@Composable
internal fun ReplaySharePicture(summary: ReplaySummary, range: ReplayRange, index: Int, layer: GraphicsLayer) {
    val pages = remember(summary, range) { storyPages(summary, range) }
    SharePicture(pages[index.coerceIn(0, pages.lastIndex)], range, layer)
}

/** How many pages the story has for [summary]. */
internal fun replayPageCount(summary: ReplaySummary, range: ReplayRange): Int = storyPages(summary, range).size

/**
 * A page in the room [modifier] leaves it: the header and heading at the top, the page's
 * picture as large as the room between them and the foot allows, and the foot at the
 * bottom. [wide] (a phone on its side) puts the foot beside the picture instead.
 */
@Composable
private fun StoryFace(page: StoryPage, range: ReplayRange, wide: Boolean, modifier: Modifier) {
    BoxWithConstraints(modifier) {
        val column = if (wide) maxWidth else minOf(maxWidth, MAX_COLUMN)
        val k = storyScale(column, maxHeight, wide)
        val chart = (maxHeight * if (wide) 0.18f else 0.11f).coerceIn(52.dp, 140.dp)
        CompositionLocalProvider(LocalStory provides StoryMetrics(k, chart)) {
            if (wide) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        StoryHeader(range)
                        Spacer(Modifier.height(10.dp * k))
                        page.heading()
                        Stage(page, Modifier.weight(1f))
                    }
                    Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.Center) { page.foot(this) }
                }
            } else {
                Column(Modifier.align(Alignment.TopCenter).width(column).fillMaxHeight()) {
                    StoryHeader(range)
                    Spacer(Modifier.height(14.dp * k))
                    page.heading()
                    Stage(page, Modifier.weight(1f))
                    page.foot(this)
                }
            }
        }
    }
}

/** The room for the page's picture, with a little air above and below it. */
@Composable
private fun Stage(page: StoryPage, modifier: Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth().padding(vertical = 16.dp * LocalStory.current.k), contentAlignment = Alignment.Center) {
        page.stage(this)
    }
}

@Composable
private fun StoryHeader(range: ReplayRange) {
    val k = LocalStory.current.k
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(com.opentune.i18n.Tr.f("Replay · {0}", range.heading()), Modifier.weight(1f), color = Color.White, fontSize = 13.sp * k, fontWeight = FontWeight.SemiBold)
        Icon(painterResource(com.opentune.R.drawable.ic_launcher_monochrome), null, Modifier.size(30.dp * k), tint = Color.White)
        Text("NepTune", color = Color.White, fontSize = 13.sp * k, fontWeight = FontWeight.SemiBold)
    }
}

/** A heading with its key words bright: "You spent **167 minutes** with music." */
@Composable
private fun Heading(vararg parts: Pair<String, Boolean>) {
    val k = LocalStory.current.k
    Text(
        buildAnnotatedString {
            parts.forEach { (text, bright) ->
                if (bright) withStyle(SpanStyle(color = Color.White, fontWeight = FontWeight.Bold)) { append(text) } else append(text)
            }
        },
        color = Color.White.copy(alpha = 0.72f), fontSize = 26.sp * k, lineHeight = 32.sp * k, fontWeight = FontWeight.Medium,
    )
}

@Composable
private fun Footnote(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp * LocalStory.current.k)
}

/**
 * The first of a ranking, as the page's centre: its picture as large as the room allows
 * once its name and figures are under it. Where the room is wide and short (a small phone,
 * or one on its side), the name and figures go beside the picture instead, if that makes
 * it clearly larger.
 */
@Composable
private fun Hero(entry: TopEntry, round: Boolean, minutes: Long, plays: Int) {
    val k = LocalStory.current.k
    val shape = if (round) CircleShape else RoundedCornerShape(14.dp * k)
    // How much of the width the picture may take: a circle looks larger than a square.
    val cap = if (round) 0.8f else 0.9f
    SubcomposeLayout(Modifier.fillMaxSize()) { constraints ->
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val gap = (16.dp * k).roundToPx()
        val under = subcompose("under") { HeroInfo(entry, round, minutes, plays, beside = false) }.map { it.measure(Constraints(maxWidth = w)) }
        val underH = under.maxOfOrNull { it.height } ?: 0
        val stacked = minOf((w * cap).toInt(), h - underH - gap)
        val besideSide = minOf(h, (w * 0.46f).toInt())
        val beside = besideSide > stacked * 1.15f && besideSide >= 96.dp.roundToPx()
        val side = (if (beside) besideSide else stacked).coerceAtLeast(48.dp.roundToPx())
        val cover = subcompose("cover") {
            Artwork(entry.thumbnailUrl.artworkAt(com.opentune.data.model.PLAYER_ART_PX), Modifier.fillMaxSize(), shape)
        }.map { it.measure(Constraints.fixed(side, side)) }
        if (beside) {
            val info = subcompose("beside") { HeroInfo(entry, round, minutes, plays, beside = true) }
                .map { it.measure(Constraints(maxWidth = (w - side - gap).coerceAtLeast(0))) }
            val infoW = info.maxOfOrNull { it.width } ?: 0
            val infoH = info.maxOfOrNull { it.height } ?: 0
            val x = ((w - side - gap - infoW) / 2).coerceAtLeast(0)
            layout(w, h) {
                cover.forEach { it.place(x, (h - side) / 2) }
                info.forEach { it.place(x + side + gap, (h - infoH) / 2) }
            }
        } else {
            val top = ((h - side - gap - underH) / 2).coerceAtLeast(0)
            layout(w, h) {
                cover.forEach { it.place((w - side) / 2, top) }
                under.forEach { it.place((w - it.width) / 2, top + side + gap) }
            }
        }
    }
}

@Composable
private fun HeroInfo(entry: TopEntry, round: Boolean, minutes: Long, plays: Int, beside: Boolean) {
    val k = LocalStory.current.k
    val align = if (beside) androidx.compose.ui.text.style.TextAlign.Start else androidx.compose.ui.text.style.TextAlign.Center
    Column(horizontalAlignment = if (beside) Alignment.Start else Alignment.CenterHorizontally) {
        Text(entry.title, color = Color.White, fontSize = 26.sp * k, fontWeight = FontWeight.ExtraBold,
            maxLines = if (beside) 3 else 2, overflow = TextOverflow.Ellipsis, lineHeight = 30.sp * k, textAlign = align)
        if (!round && entry.subtitle.isNotBlank()) Text(entry.subtitle, color = Color.White.copy(alpha = 0.8f), fontSize = 15.sp * k,
            maxLines = if (beside) 2 else 1, overflow = TextOverflow.Ellipsis, textAlign = align)
        Row(Modifier.padding(top = 12.dp * k), horizontalArrangement = Arrangement.spacedBy(8.dp * k)) {
            Chip(com.opentune.i18n.Tr.f("{0} min", minutes))
            Chip(plays(plays))
        }
    }
}

@Composable
private fun Chip(text: String) {
    val k = LocalStory.current.k
    Text(text, Modifier.clip(CircleShape).background(Color.White.copy(alpha = 0.16f)).padding(horizontal = 12.dp * k, vertical = 5.dp * k),
        color = Color.White, fontSize = 13.sp * k, fontWeight = FontWeight.SemiBold, maxLines = 1)
}

/** Second to fifth, under the hero. */
@Composable
private fun RunnersUp(list: List<TopEntry>, round: Boolean) {
    val k = LocalStory.current.k
    val rest = list.drop(1).take(4)
    if (rest.isEmpty()) return
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp * k)).background(Color.Black.copy(alpha = 0.18f)).padding(horizontal = 14.dp * k, vertical = 12.dp * k),
        verticalArrangement = Arrangement.spacedBy(10.dp * k),
    ) {
        rest.forEachIndexed { i, e ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${i + 2}", Modifier.width(22.dp * k), color = Color.White.copy(alpha = 0.7f), fontSize = 14.sp * k, fontWeight = FontWeight.Bold)
                Artwork(e.thumbnailUrl.artworkAt(CARD_ART_PX), Modifier.size(40.dp * k), if (round) CircleShape else RoundedCornerShape(8.dp * k))
                Column(Modifier.weight(1f).padding(horizontal = 12.dp * k)) {
                    Text(e.title, color = Color.White, fontSize = 14.sp * k, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!round && e.subtitle.isNotBlank()) Text(e.subtitle, color = Color.White.copy(alpha = 0.65f), fontSize = 12.sp * k, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(com.opentune.i18n.Tr.f("{0} min", minutes(e.listenedMs)), color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp * k)
            }
        }
    }
}

/** A number as the page's centre, as large as its room allows, with what it counts under it. */
@Composable
private fun BoxWithConstraintsScope.BigNumber(value: String, label: String) {
    val k = LocalStory.current.k
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    // The number's size at 100sp, to scale it to the room: the width, and the height left under the label.
    val at100 = remember(value, density) {
        measurer.measure(value, TextStyle(fontSize = 100.sp, fontWeight = FontWeight.Black, lineHeight = 104.sp), maxLines = 1, softWrap = false).size
    }
    val fontSize = with(density) {
        val labelRoom = (18.sp * k).toPx() * 1.6f
        val byWidth = maxWidth.toPx() * 0.96f / at100.width.coerceAtLeast(1)
        val byHeight = (maxHeight.toPx() - labelRoom) / at100.height.coerceAtLeast(1)
        (100f * minOf(byWidth, byHeight)).coerceIn(40f, 200f * k)
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
        Text(value, color = Color.White, fontSize = fontSize.sp, fontWeight = FontWeight.Black,
            lineHeight = (fontSize * 1.04f).sp, maxLines = 1, softWrap = false)
        Text(label, color = Color.White.copy(alpha = 0.8f), fontSize = 18.sp * k, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp)
    }
}

/** Three figures side by side, each in its own tile. */
@Composable
private fun Figures(vararg items: Pair<String, String>) {
    val k = LocalStory.current.k
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp * k)) {
        items.forEach { (value, label) ->
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(16.dp * k)).background(Color.White.copy(alpha = 0.12f)).padding(vertical = 14.dp * k, horizontal = 10.dp * k),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(value, color = Color.White, fontSize = 24.sp * k, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                Text(label, color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp * k, maxLines = 1)
            }
        }
    }
}

/** Bars for when the listening happened, the busiest one bright; as tall as the page has room for. */
@Composable
private fun Bars(title: String, values: List<Long>, labels: List<String>, labelEvery: Int = 1) {
    val (k, chart) = LocalStory.current.let { it.k to it.chart }
    val top = values.maxOrNull()?.takeIf { it > 0 } ?: 1L
    val peak = values.indexOf(values.maxOrNull())
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp * k)).background(Color.Black.copy(alpha = 0.18f)).padding(14.dp * k)) {
        Text(title, color = Color.White.copy(alpha = 0.8f), fontSize = 13.sp * k, fontWeight = FontWeight.SemiBold)
        Row(Modifier.fillMaxWidth().padding(top = 10.dp * k).height(chart), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.Bottom) {
            values.forEachIndexed { i, v ->
                Box(
                    Modifier.weight(1f).fillMaxHeight((v.toFloat() / top).coerceAtLeast(0.04f))
                        .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
                        .background(Color.White.copy(alpha = if (i == peak) 0.95f else 0.38f)),
                )
            }
        }
        // One label for each group of bars, as wide as the group.
        Row(Modifier.fillMaxWidth().padding(top = 6.dp * k), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            labels.chunked(labelEvery).forEach { group ->
                Text(group.first(), Modifier.weight(group.size.toFloat()), color = Color.White.copy(alpha = 0.6f), fontSize = 10.sp * k, maxLines = 1,
                    softWrap = false)
            }
        }
    }
}

/** The covers of what was played most, scattered and turned a little, filling the room there is. */
@Composable
private fun BoxWithConstraintsScope.Collage(summary: ReplaySummary) {
    val covers = (summary.topSongs.map { it.thumbnailUrl } + summary.topAlbums.map { it.thumbnailUrl } + summary.topArtists.map { it.thumbnailUrl })
        .filterNotNull().distinct().take(7)
    // Where each sits, as fractions of the space, its size as a share of the width, turn and whether it's round.
    val spots = listOf(
        Triple(0.22f to 0.30f, 0.52f, -4f), Triple(0.02f to 0.04f, 0.36f, -8f), Triple(0.60f to 0.02f, 0.30f, 7f),
        Triple(0.66f to 0.40f, 0.30f, 0f), Triple(0.00f to 0.62f, 0.26f, 0f), Triple(0.44f to 0.74f, 0.28f, 0f),
        Triple(0.74f to 0.78f, 0.20f, 5f),
    )
    val unit = minOf(maxWidth, maxHeight * 0.75f)
    val used = spots.take(covers.size)
    if (used.isEmpty()) return
    // With fewer than seven, the ones there are grow and move to fill the room together.
    val left = used.minOf { maxWidth * it.first.first }
    val top = used.minOf { maxHeight * it.first.second }
    val right = used.maxOf { maxWidth * it.first.first + unit * it.second }
    val bottom = used.maxOf { maxHeight * it.first.second + unit * it.second }
    val grow = (minOf(maxWidth / (right - left), maxHeight / (bottom - top)) * 0.96f).coerceIn(1f, 1.8f)
    val x0 = (maxWidth - (right - left) * grow) / 2 - left * grow
    val y0 = (maxHeight - (bottom - top) * grow) / 2 - top * grow
    covers.forEachIndexed { i, url ->
        val (at, share, turn) = spots[i]
        val round = i >= 3
        Artwork(
            url.artworkAt(CARD_ART_PX),
            Modifier.align(Alignment.TopStart).offset(x0 + maxWidth * at.first * grow, y0 + maxHeight * at.second * grow).size(unit * share * grow).rotate(turn),
            if (round) CircleShape else RoundedCornerShape(8.dp),
        )
    }
}

private val HOURS = List(24) { h -> when (h) { 0 -> "12a"; 12 -> "12p"; else -> if (h < 12) "${h}a" else "${h - 12}p" } }
private val WEEKDAYS = listOf("M", "T", "W", "T", "F", "S", "S")

private fun storyPages(s: ReplaySummary, range: ReplayRange): List<StoryPage> = buildList {
    val word = range.word
    add(StoryPage(
        "intro", Color(0xFF5E5A26), Color(0xFF2B2913),
        heading = { Heading("Your " to false, "Replay" to true, " is ready." to false) },
        stage = {
            if (s.totalPlays == 0) Footnote("Nothing played yet. Listen for a while and come back.", Modifier.align(Alignment.TopStart))
            else Collage(s)
        },
        foot = { Footnote("Built privately from your listening history on this device.") },
    ))
    if (s.totalPlays == 0) return@buildList
    add(StoryPage(
        "minutes", Color(0xFF6B1F45), Color(0xFF2A0D1C),
        heading = { Heading("You spent " to false, com.opentune.i18n.Tr.f("{0} minutes", minutes(s.listenedMs)) to true, " with music." to false) },
        stage = { BigNumber("${minutes(s.listenedMs)}", "MINUTES") },
        foot = {
            val k = LocalStory.current.k
            val hours = TimeUnit.MILLISECONDS.toHours(s.listenedMs)
            Figures(
                "$hours" to if (hours == 1L) "hour" else "hours",
                "${s.totalPlays}" to "plays",
                "${s.activeDays}" to if (s.activeDays == 1) "day" else "days",
            )
            Spacer(Modifier.height(12.dp * k))
            Bars("When you listen", s.byHour, HOURS, labelEvery = 6)
            s.biggestDay?.let { (day, ms) ->
                Spacer(Modifier.height(12.dp * k))
                val date = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(day))
                Footnote(com.opentune.i18n.Tr.f("Your biggest day was {0}, with {1} minutes.", date, minutes(ms)))
            }
        },
    ))
    s.topArtists.firstOrNull()?.let { a ->
        add(StoryPage(
            "top-artist", Color(0xFF2F6E52), Color(0xFF173528),
            heading = { Heading("${range.opening}, " to false, "one artist" to true, " kept coming back." to false) },
            stage = { Hero(a, round = true, minutes = minutes(a.listenedMs), plays = a.plays) },
            foot = { RunnersUp(s.topArtists, round = true) },
        ))
    }
    s.topSongs.firstOrNull()?.let { t ->
        add(StoryPage(
            "top-song", Color(0xFF3D7146), Color(0xFF1B3520),
            heading = { Heading("In total, " to false, com.opentune.i18n.Tr.f("{0} songs", s.songCount) to true, com.opentune.i18n.Tr.f(" filled your {0}.", word) to false) },
            stage = { Hero(t, round = false, minutes = minutes(t.listenedMs), plays = t.plays) },
            foot = { RunnersUp(s.topSongs, round = false) },
        ))
    }
    s.topAlbums.firstOrNull()?.let { al ->
        add(StoryPage(
            "top-album", Color(0xFF3B2F94), Color(0xFF1A1547),
            heading = { Heading("This time, " to false, "one album" to true, " held your attention." to false) },
            stage = { Hero(al, round = false, minutes = minutes(al.listenedMs), plays = al.plays) },
            foot = { RunnersUp(s.topAlbums, round = false) },
        ))
    }
    add(StoryPage(
        "explored", Color(0xFF7A3A4E), Color(0xFF2E1520),
        heading = { Heading("You explored " to false, com.opentune.i18n.Tr.f("{0} songs", s.songCount) to true, " from " to false, com.opentune.i18n.Tr.f("{0} artists", s.artistCount) to true, "." to false) },
        stage = {
            // The artists, as a wall of faces.
            val faces = s.topArtists.distinctBy { it.thumbnailUrl ?: it.key }.map { it.thumbnailUrl }.take(12)
            val k = LocalStory.current.k
            val gap = 12.dp * k
            // As many to a row (two to four) as makes the faces largest in this room.
            fun sideFor(columns: Int): Dp {
                val rows = (faces.size + columns - 1) / columns
                return minOf((maxWidth - gap * (columns - 1)) / columns, if (rows > 0) (maxHeight - gap * (rows - 1)) / rows else maxHeight)
            }
            val columns = (if (faces.size >= 5) 3..4 else 2..4).filter { it <= maxOf(faces.size, 2) }.maxBy { sideFor(it) }
            val side = sideFor(columns).coerceAtMost(maxWidth * 0.42f)
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                faces.chunked(columns).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                        row.forEach { Artwork(it.artworkAt(CARD_ART_PX), Modifier.size(side), CircleShape) }
                    }
                }
            }
        },
        foot = {
            Figures("${s.songCount}" to "songs", "${s.artistCount}" to "artists", "${s.albumCount}" to "albums")
            Spacer(Modifier.height(12.dp * LocalStory.current.k))
            Bars("Your week", s.byWeekday, WEEKDAYS)
        },
    ))
    add(StoryPage(
        "summary", Color(0xFF6E4630), Color(0xFF2A1A10),
        heading = { Heading("Your " to false, (if (range == ReplayRange.ALL) "music" else word) to true, " in music." to false) },
        stage = {
            // The top four songs' covers, as a square as large as the room.
            val covers = s.topSongs.distinctBy { it.thumbnailUrl ?: it.key }.map { it.thumbnailUrl }.take(4)
            val side = minOf(maxWidth, maxHeight)
            val corner = RoundedCornerShape(16.dp * LocalStory.current.k)
            if (covers.size >= 4) {
                Column(Modifier.size(side).clip(corner)) {
                    covers.chunked(2).forEach { row ->
                        Row(Modifier.weight(1f)) { row.forEach { Artwork(it.artworkAt(CARD_ART_PX), Modifier.weight(1f).fillMaxHeight(), RoundedCornerShape(0.dp)) } }
                    }
                }
            } else covers.firstOrNull()?.let { Artwork(it.artworkAt(com.opentune.data.model.PLAYER_ART_PX), Modifier.size(side), corner) }
        },
        foot = {
            val k = LocalStory.current.k
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp * k)).background(Color.Black.copy(alpha = 0.18f)).padding(16.dp * k),
                verticalArrangement = Arrangement.spacedBy(12.dp * k),
            ) {
                SummaryLine("Minutes", "${minutes(s.listenedMs)}")
                s.topSongs.firstOrNull()?.let { SummaryLine("Top song", it.title) }
                s.topArtists.firstOrNull()?.let { SummaryLine("Top artist", it.title) }
                s.topAlbums.firstOrNull()?.let { SummaryLine("Top album", it.title) }
                SummaryLine("Plays", "${s.totalPlays}")
            }
        },
    ))
}

@Composable
private fun SummaryLine(label: String, value: String) {
    val k = LocalStory.current.k
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(100.dp * k), color = Color.White.copy(alpha = 0.7f), fontSize = 14.sp * k, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(value, color = Color.White, fontSize = 16.sp * k, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
