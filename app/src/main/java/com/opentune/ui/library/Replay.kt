package com.opentune.ui.library

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.opentune.data.history.ReplaySummary
import com.opentune.data.history.TopEntry
import com.opentune.data.model.CARD_ART_PX
import com.opentune.data.model.PLAYER_ART_PX
import com.opentune.data.model.artworkAt
import com.opentune.data.settings.AppSettings
import com.opentune.i18n.Tr
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import com.opentune.ui.wrapped.ArtTile
import com.opentune.ui.wrapped.CoverWall
import com.opentune.ui.wrapped.Ease
import com.opentune.ui.wrapped.NameRow
import com.opentune.ui.wrapped.Overshoot
import com.opentune.ui.wrapped.Palette
import com.opentune.ui.wrapped.Soft
import com.opentune.ui.wrapped.StoryBar
import com.opentune.ui.wrapped.StoryClose
import com.opentune.ui.wrapped.StoryShareButton
import com.opentune.ui.wrapped.burst
import com.opentune.ui.wrapped.paletteFor
import com.opentune.ui.wrapped.rise
import com.opentune.ui.wrapped.step
import com.opentune.ui.wrapped.timeline
import com.opentune.ui.wrapped.type
import com.opentune.ui.wrapped.wash
import java.util.Calendar
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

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

    /** The period in a word or two, set large on the story's first page: "This week", "October", "2026", "All time". */
    fun big(now: Long = System.currentTimeMillis()): String {
        val c = Calendar.getInstance().apply { timeInMillis = now }
        return when (this) {
            WEEK -> Tr.t("This week")
            MONTH -> c.getDisplayName(Calendar.MONTH, Calendar.LONG, java.util.Locale.getDefault()).orEmpty()
            YEAR -> "${c.get(Calendar.YEAR)}"
            ALL -> Tr.t("All time")
        }
    }
}

/**
 * [summary] with each top artist's own photo in place of a song cover, looked up for the
 * first dozen ([com.opentune.data.history.ArtistFaces]) all at once and swapped in
 * together, so the pages change once. Covers stay where no photo is found.
 */
@Composable
internal fun rememberArtistFaces(summary: ReplaySummary): ReplaySummary {
    val faces = remember(summary) {
        mutableStateOf(summary.topArtists.mapNotNull { a -> com.opentune.data.history.ArtistFaces.cached(a.title)?.let { a.key to it } }.toMap())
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

internal fun minutes(ms: Long) = TimeUnit.MILLISECONDS.toMinutes(ms)
private fun plays(n: Int) = if (n == 1) Tr.t("1 play") else Tr.f("{0} plays", n)
internal fun grouped(n: Long) = "%,d".format(n)
internal fun songsWord(n: Int) = if (n == 1) Tr.t("1 song") else Tr.f("{0} songs", grouped(n.toLong()))
internal fun artistsWord(n: Int) = if (n == 1) Tr.t("1 artist") else Tr.f("{0} artists", grouped(n.toLong()))
internal fun albumsWord(n: Int) = if (n == 1) Tr.t("1 album") else Tr.f("{0} albums", grouped(n.toLong()))

/** "11 pm": an hour of the day, said the way people say it. */
internal fun hourName(h: Int): String = when {
    h == 0 -> "12 am"
    h < 12 -> Tr.f("{0} am", h)
    h == 12 -> "12 pm"
    else -> Tr.f("{0} pm", h - 12)
}

/** Monday first, as Replay counts the week: "Wednesday". */
internal fun weekdayName(i: Int): String {
    val day = listOf(Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY, Calendar.SUNDAY)[i.coerceIn(0, 6)]
    return java.text.DateFormatSymbols.getInstance().weekdays[day].orEmpty()
}

/**
 * One page of the story: its name in a saved picture's file name, the picture it takes its
 * colours from (or a [hue] of its own), and what's on it: the words at the top, the picture
 * in the middle, which is given all the room left and sizes itself to it, what sits at the
 * foot, and anything drawn behind the lot.
 */
private class StoryPage(
    val id: String,
    val art: String?,
    val hue: Double,
    val heading: @Composable () -> Unit,
    val stage: @Composable BoxWithConstraintsScope.() -> Unit,
    val foot: @Composable ColumnScope.() -> Unit = {},
    val backdrop: (@Composable BoxWithConstraintsScope.() -> Unit)? = null,
)

/**
 * How a page is drawn in the room it has: [k] scales its words and rows (under 1 on a
 * small phone, over on a tall one or a tablet), [chart] is how tall its bars are, [t] is
 * how long since the page came in, and [look] its colours.
 */
private class StoryMetrics(val k: Float, val chart: Dp, val t: Float, val look: Palette, val still: Boolean)

private val LocalStory = compositionLocalOf { StoryMetrics(1f, 72.dp, STORY_MS.toFloat(), paletteFor(null, 300.0), true) }

/** How long a page's own motion runs once it's in: everything has arrived by then. */
private const val STORY_MS = 2_600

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

/** Each page's colours: a dark wash from its picture's colour, or from its own hue. */
@Composable
private fun rememberLooks(pages: List<StoryPage>): List<Palette> = pages.map { p ->
    key(p.id) {
        val seed = com.opentune.ui.theme.rememberArtworkSeed(p.art)
        remember(seed, p.hue) { paletteFor(seed, p.hue) }
    }
}

/**
 * "Play your Replay": the period told a page at a time, as a story, in Wrapped's colours
 * and type. It moves on by itself; a tap on the right goes on, on the left goes back (the
 * remote's arrows too), and each page can be shared as a picture or saved to the phone's photos.
 */
@Composable
internal fun ReplayStory(summary: ReplaySummary, range: ReplayRange, onDismiss: () -> Unit, startPage: Int = 0) {
    // The artists with their own photos, not the cover of a song of theirs, once they're found.
    val withFaces = rememberArtistFaces(summary)
    val pages = remember(withFaces, range) { storyPages(withFaces, range) }
    val looks = rememberLooks(pages)
    var page by remember { mutableIntStateOf(startPage.coerceIn(0, pages.lastIndex)) }
    if (page > pages.lastIndex) page = pages.lastIndex
    var progress by remember { mutableFloatStateOf(0f) }
    var held by remember { mutableStateOf(false) }
    // The share menu, and the picture taken as it opened: what Share and Save hand on.
    var menu by remember { mutableStateOf(false) }
    var taken by remember { mutableStateOf<Pair<Bitmap, String>?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation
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
                    Tr.t("Saved to Pictures/NepTune"), Tr.t("Show"),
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
        val look = looks[page]
        // The wash eases from one page's colours to the next.
        val wash = tween<Color>(if (still) 0 else 900)
        val top by animateColorAsState(look.top, wash, label = "top")
        val glow by animateColorAsState(look.glow, wash, label = "glow")
        val bottom by animateColorAsState(look.bottom, wash, label = "bottom")
        BoxWithConstraints(
            Modifier.fillMaxSize().background(bottom).wash(top, glow, bottom)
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
            SharePicture(p, look, range, picture)
            // On its side, the foot goes beside the picture and the buttons keep to the right edge.
            val wide = maxWidth > maxHeight * 1.15f
            key(page) {
                StoryFace(
                    p, look, range, wide, still,
                    Modifier.fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .then(if (wide) Modifier.padding(start = 20.dp, end = 76.dp, top = 58.dp, bottom = 16.dp) else Modifier.padding(start = 20.dp, end = 20.dp, top = 58.dp, bottom = 76.dp)),
                )
            }
            // The chrome, placed as Wrapped places it: Close, then the page bars under it.
            StoryBar(pages.size, page, { progress }, Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(start = 20.dp, end = 20.dp, top = 46.dp))
            StoryClose(onDismiss, Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.safeDrawing).padding(top = 4.dp, end = 8.dp))
            Box(Modifier.align(Alignment.BottomEnd).windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp)) {
                StoryShareButton(onClick = {
                    scope.launch {
                        val bitmap = runCatching { picture.toImageBitmap().asAndroidBitmap() }
                            .onFailure { com.opentune.data.DebugLog.w("ReplayStory", "couldn't take the page", it) }.getOrNull()
                        taken = bitmap?.let { it to replayFileName(range, p.id, System.currentTimeMillis()) }
                        menu = true
                    }
                })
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
 * [layer] without being drawn: the same page, finished, on its own wash, filling a story frame
 * edge to edge with even margins, and nothing kept clear for the bars and buttons that aren't on it.
 */
@Composable
private fun SharePicture(page: StoryPage, look: Palette, range: ReplayRange, layer: GraphicsLayer) {
    CompositionLocalProvider(LocalDensity provides ShareDensity) {
        Box(Modifier.size(0.dp).wrapContentSize(Alignment.TopStart, unbounded = true)) {
            val size = with(ShareDensity) { Modifier.requiredSize(SHARE_WIDTH.toDp(), SHARE_HEIGHT.toDp()) }
            StoryFace(
                page, look, range, wide = false, still = true,
                size.clearAndSetSemantics { }
                    .drawWithContent { layer.record { this@drawWithContent.drawContent() } }
                    .background(look.bottom)
                    .wash(look)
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
    val looks = rememberLooks(pages)
    val i = index.coerceIn(0, pages.lastIndex)
    SharePicture(pages[i], looks[i], range, layer)
}

/** How many pages the story has for [summary]. */
internal fun replayPageCount(summary: ReplaySummary, range: ReplayRange): Int = storyPages(summary, range).size

/** The first few pages' names, for the page's preview of the story. */
internal fun replayPageIds(summary: ReplaySummary, range: ReplayRange): List<String> = storyPages(summary, range).map { it.id }

/**
 * A page in the room [modifier] leaves it: the name row and heading at the top, the page's
 * picture as large as the room between them and the foot allows, and the foot at the
 * bottom. [wide] (a phone on its side) puts the foot beside the picture instead. Its motion
 * starts when it's first shown, and is finished at once when [still].
 */
@Composable
private fun StoryFace(page: StoryPage, look: Palette, range: ReplayRange, wide: Boolean, still: Boolean, modifier: Modifier) {
    val t = timeline(STORY_MS, still)
    BoxWithConstraints(modifier) {
        val column = if (wide) maxWidth else minOf(maxWidth, MAX_COLUMN)
        val k = storyScale(column, maxHeight, wide)
        val chart = (maxHeight * if (wide) 0.18f else 0.11f).coerceIn(52.dp, 140.dp)
        CompositionLocalProvider(LocalStory provides StoryMetrics(k, chart, t, look, still)) {
            val label = Tr.f("Replay · {0}", range.heading())
            if (wide) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                    // On its side, what's drawn behind keeps to the left half, clear of the foot.
                    BoxWithConstraints(Modifier.weight(1f).fillMaxHeight().clipToBounds()) {
                        page.backdrop?.invoke(this)
                        Column(Modifier.fillMaxSize()) {
                            NameRow(label, size = 14.sp * k)
                            Spacer(Modifier.height(14.dp * k))
                            page.heading()
                            Stage(page, Modifier.weight(1f))
                        }
                    }
                    Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.Center) { page.foot(this) }
                }
            } else {
                page.backdrop?.invoke(this)
                Column(Modifier.align(Alignment.TopCenter).width(column).fillMaxHeight()) {
                    NameRow(label, size = 14.sp * k)
                    Spacer(Modifier.height(16.dp * k))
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

/** A heading with its key words in the page's accent: "You spent **167 minutes** with music." */
@Composable
private fun Heading(vararg parts: Pair<String, Boolean>) {
    val s = LocalStory.current
    Text(
        buildAnnotatedString {
            parts.forEach { (text, bright) ->
                if (bright) withStyle(SpanStyle(color = s.look.accent, fontWeight = FontWeight.Bold)) { append(text) } else append(text)
            }
        },
        style = type(26.sp * s.k, FontWeight.SemiBold),
        modifier = Modifier.rise(step(s.t, 0, 600)),
    )
}

@Composable
private fun Footnote(text: String, modifier: Modifier = Modifier, delay: Int = 900) {
    val s = LocalStory.current
    Text(text, modifier.rise(step(s.t, delay, 700)), style = type(14.sp * s.k, FontWeight.Normal, Soft).copy(lineHeight = 19.sp * s.k))
}

/**
 * The first of a ranking, as the page's centre: its picture as large as the room allows
 * once its name and figures are under it, with a soft glow (and, for a face, two thin
 * rings) behind it. Where the room is wide and short (a small phone, or one on its side),
 * the name and figures go beside the picture instead, if that makes it clearly larger.
 */
@Composable
private fun Hero(entry: TopEntry, round: Boolean, minutes: Long, plays: Int) {
    val s = LocalStory.current
    val k = s.k
    val shape = if (round) CircleShape else RoundedCornerShape(12.dp * k)
    // How much of the width the picture may take: a circle looks larger than a square.
    val cap = if (round) 0.74f else 0.82f
    val pop = step(s.t, 150, 800, Overshoot)
    val ring = step(s.t, 400, 1_100)
    SubcomposeLayout(Modifier.fillMaxSize()) { constraints ->
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val gap = (18.dp * k).roundToPx()
        val under = subcompose("under") { HeroInfo(entry, round, minutes, plays, beside = false) }.map { it.measure(Constraints(maxWidth = w)) }
        val underH = under.maxOfOrNull { it.height } ?: 0
        val stacked = minOf((w * cap).toInt(), h - underH - gap)
        val besideSide = minOf(h, (w * 0.46f).toInt())
        val beside = besideSide > stacked * 1.15f && besideSide >= 96.dp.roundToPx()
        val side = (if (beside) besideSide else stacked).coerceAtLeast(48.dp.roundToPx())
        val halo = (side * 1.18f).toInt()
        val glow = subcompose("glow") {
            Canvas(Modifier.fillMaxSize()) {
                drawCircle(Brush.radialGradient(listOf(s.look.accent.copy(alpha = 0.3f * ring), Color.Transparent), center, size.minDimension * 0.5f), size.minDimension * 0.5f, center)
                if (round && ring > 0f) {
                    val st = 1.5.dp.toPx()
                    val r = size.minDimension / 2f - st
                    drawArc(Color.White.copy(alpha = 0.5f), -90f, 290f * ring, false, Offset(center.x - r, center.y - r), Size(r * 2, r * 2), style = Stroke(st, cap = StrokeCap.Round))
                    val r2 = r * 0.94f
                    drawArc(s.look.accent.copy(alpha = 0.7f), 60f, 110f * ring, false, Offset(center.x - r2, center.y - r2), Size(r2 * 2, r2 * 2), style = Stroke(st, cap = StrokeCap.Round))
                }
            }
        }.map { it.measure(Constraints.fixed(halo, halo)) }
        val cover = subcompose("cover") {
            ArtTile(
                entry.thumbnailUrl.artworkAt(PLAYER_ART_PX), entry.title,
                Modifier.fillMaxSize()
                    .graphicsLayer {
                        alpha = step(s.t, 150, 300)
                        val z = 0.7f + 0.3f * pop
                        scaleX = z
                        scaleY = z
                    }
                    .then(if (round) Modifier else Modifier.shadow(22.dp, shape)),
                shape,
            )
        }.map { it.measure(Constraints.fixed(side, side)) }
        if (beside) {
            val info = subcompose("beside") { HeroInfo(entry, round, minutes, plays, beside = true) }
                .map { it.measure(Constraints(maxWidth = (w - side - gap).coerceAtLeast(0))) }
            val infoW = info.maxOfOrNull { it.width } ?: 0
            val infoH = info.maxOfOrNull { it.height } ?: 0
            val x = ((w - side - gap - infoW) / 2).coerceAtLeast(0)
            layout(w, h) {
                glow.forEach { it.place(x - (halo - side) / 2, (h - halo) / 2) }
                cover.forEach { it.place(x, (h - side) / 2) }
                info.forEach { it.place(x + side + gap, (h - infoH) / 2) }
            }
        } else {
            val top = ((h - side - gap - underH) / 2).coerceAtLeast(0)
            layout(w, h) {
                glow.forEach { it.place((w - halo) / 2, top - (halo - side) / 2) }
                cover.forEach { it.place((w - side) / 2, top) }
                under.forEach { it.place((w - it.width) / 2, top + side + gap) }
            }
        }
    }
}

@Composable
private fun HeroInfo(entry: TopEntry, round: Boolean, minutes: Long, plays: Int, beside: Boolean) {
    val s = LocalStory.current
    val k = s.k
    val align = if (beside) TextAlign.Start else TextAlign.Center
    Column(horizontalAlignment = if (beside) Alignment.Start else Alignment.CenterHorizontally, modifier = Modifier.rise(step(s.t, 650, 700))) {
        Text(entry.title, style = type(30.sp * k, FontWeight.Bold).copy(textAlign = align),
            maxLines = if (beside) 3 else 2, overflow = TextOverflow.Ellipsis)
        if (!round && entry.subtitle.isNotBlank()) {
            Spacer(Modifier.height(2.dp * k))
            Text(entry.subtitle, style = type(16.sp * k, FontWeight.Medium, s.look.accent).copy(textAlign = align),
                maxLines = if (beside) 2 else 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(6.dp * k))
        Text("${Tr.f("{0} min", grouped(minutes))} · ${plays(plays)}", style = type(15.sp * k, FontWeight.Medium, Soft), maxLines = 1)
    }
}

/** Second to fifth, under the hero: each comes in after the one above. */
@Composable
private fun RunnersUp(list: List<TopEntry>, round: Boolean) {
    val s = LocalStory.current
    val k = s.k
    val rest = list.drop(1).take(4)
    if (rest.isEmpty()) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp * k)) {
        rest.forEachIndexed { i, e ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.graphicsLayer {
                val v = step(s.t, 800 + i * 140, 600)
                alpha = v
                translationX = (1f - v) * 24.dp.toPx()
            }) {
                Text("${i + 2}", style = type(16.sp * k, FontWeight.SemiBold, Soft), modifier = Modifier.width(26.dp * k))
                ArtTile(e.thumbnailUrl.artworkAt(CARD_ART_PX), e.title, Modifier.size(42.dp * k), if (round) CircleShape else RoundedCornerShape(6.dp * k))
                Column(Modifier.weight(1f).padding(horizontal = 12.dp * k)) {
                    Text(e.title, style = type(15.sp * k, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!round && e.subtitle.isNotBlank()) Text(e.subtitle, style = type(12.sp * k, FontWeight.Normal, Soft), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(Tr.f("{0} min", grouped(minutes(e.listenedMs))), style = type(13.sp * k, FontWeight.Medium, Soft), maxLines = 1)
            }
        }
    }
}

/** The text's size to fill [maxWidth] (and [maxHeight] less [below]), measured at 100sp, no larger than [cap]. */
@Composable
private fun fitted(text: String, weight: FontWeight, maxWidth: Dp, maxHeight: Dp, below: Dp, cap: TextUnit, floor: Float = 40f): TextUnit {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val at100 = remember(text, density, weight) {
        measurer.measure(text, type(100.sp, weight), maxLines = 1, softWrap = false).size
    }
    return with(density) {
        val byWidth = maxWidth.toPx() * 0.96f / at100.width.coerceAtLeast(1)
        val byHeight = (maxHeight - below).toPx() / at100.height.coerceAtLeast(1)
        (100f * minOf(byWidth, byHeight)).coerceIn(floor, cap.value).sp
    }
}

/** The minutes as the page's centre, counting up, as large as the room allows, with thin rings turning round them. */
@Composable
private fun BoxWithConstraintsScope.BigMinutes(value: Long) {
    val s = LocalStory.current
    val k = s.k
    val full = grouped(value)
    val numberSize = fitted(full, FontWeight.ExtraBold, maxWidth, maxHeight, 40.dp * k, 150.sp * k)
    val draw = step(s.t, 200, 1_600)
    Canvas(Modifier.matchParentSize()) {
        val c = Offset(size.width * 0.62f, size.height * 0.48f)
        val w = 1.5.dp.toPx()
        val unit = minOf(size.width, size.height)
        listOf(Triple(0.46f, 20f, 260f), Triple(0.36f, 140f, 300f), Triple(0.54f, 250f, 120f)).forEach { (f, start, sweep) ->
            val r = unit * f
            drawArc(s.look.accent.copy(alpha = 0.5f), start, sweep * draw, false, Offset(c.x - r, c.y - r), Size(r * 2, r * 2), style = Stroke(w, cap = StrokeCap.Round))
        }
    }
    val count = (value * step(s.t, 300, 1_800)).toLong()
    Column(Modifier.fillMaxWidth()) {
        Text(grouped(count), style = type(numberSize, FontWeight.ExtraBold).copy(shadow = Shadow(Color.Black.copy(alpha = 0.35f), Offset(0f, 4f), 20f)),
            maxLines = 1, softWrap = false, modifier = Modifier.rise(step(s.t, 150, 600)))
        Text(if (value == 1L) Tr.t("minute") else Tr.t("minutes"), style = type(30.sp * k, FontWeight.SemiBold, s.look.accent),
            modifier = Modifier.offset(y = (-4).dp * k).rise(step(s.t, 400, 600)))
    }
}

/** Three figures side by side, counting up, parted by hairlines. */
@Composable
private fun Figures(vararg items: Pair<Long, String>) {
    val s = LocalStory.current
    val k = s.k
    val count = step(s.t, 500, 1_400)
    Row(Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min).rise(step(s.t, 400, 700))) {
        items.forEachIndexed { i, (value, label) ->
            if (i > 0) Box(Modifier.width(1.dp).fillMaxHeight().padding(vertical = 4.dp).background(Color.White.copy(alpha = 0.16f)))
            Column(Modifier.weight(1f).padding(start = if (i == 0) 0.dp else 14.dp * k)) {
                Text(grouped((value * count).toLong()), style = type(26.sp * k, FontWeight.Bold), maxLines = 1)
                Text(label, style = type(13.sp * k, FontWeight.Medium, Soft), maxLines = 1)
            }
        }
    }
}

/**
 * Bars for when the listening happened, drawn as Wrapped draws its charts: rounded, in the
 * page's accent, the busiest white and named at the top right; they grow in once the page is in.
 */
@Composable
private fun Bars(title: String, values: List<Long>, labels: List<String>, labelEvery: Int = 1, caption: String? = null) {
    val s = LocalStory.current
    val k = s.k
    val top = values.maxOrNull()?.takeIf { it > 0 } ?: 1L
    val peak = values.indexOf(values.maxOrNull())
    val grow = step(s.t, 600, 1_000)
    Column(Modifier.fillMaxWidth().rise(step(s.t, 500, 700))) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = type(14.sp * k, FontWeight.SemiBold, Soft), modifier = Modifier.weight(1f), maxLines = 1)
            if (caption != null) Text(caption, style = type(14.sp * k, FontWeight.SemiBold, s.look.accent), maxLines = 1)
        }
        Canvas(Modifier.fillMaxWidth().padding(top = 10.dp * k).height(s.chart)) {
            val gap = (if (values.size > 12) 3.dp else 8.dp).toPx()
            val bw = (size.width - gap * (values.size - 1)) / values.size
            val r = minOf(bw / 2f, 4.dp.toPx())
            drawLine(Color.White.copy(alpha = 0.14f), Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx())
            values.forEachIndexed { i, v ->
                val f = (v.toFloat() / top)
                val bh = maxOf(size.height * f * grow, r * 2)
                val color = when {
                    i == peak && v > 0 -> Color.White
                    v > 0 -> s.look.accent.copy(alpha = 0.35f + 0.45f * f)
                    else -> Color.White.copy(alpha = 0.12f)
                }
                drawRoundRect(color, Offset(i * (bw + gap), size.height - bh), Size(bw, bh), CornerRadius(r))
            }
        }
        // One label for each group of bars, as wide as the group.
        Row(Modifier.fillMaxWidth().padding(top = 6.dp * k), horizontalArrangement = Arrangement.spacedBy(if (values.size > 12) 3.dp else 8.dp)) {
            labels.chunked(labelEvery).forEach { group ->
                Text(group.first(), Modifier.weight(group.size.toFloat()), style = type(11.sp * k, FontWeight.Medium, Color.White.copy(alpha = 0.55f)), maxLines = 1, softWrap = false)
            }
        }
    }
}

/** The period, large, over the wall of covers, landing with a little burst. */
@Composable
private fun BoxWithConstraintsScope.Period(word: String) {
    val s = LocalStory.current
    val wordSize = fitted(word, FontWeight.ExtraBold, maxWidth, maxHeight, 0.dp, 112.sp * s.k)
    val burstSide = maxWidth * 0.7f
    val land = step(s.t, 500, 900, Overshoot)
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(burstSide)) {
            burst(center, size.minDimension * 0.62f, (s.t - 900f) / 1_400f, listOf(s.look.accent, Color.White, s.look.glow), 3)
        }
        Text(
            word,
            style = type(wordSize, FontWeight.ExtraBold).copy(shadow = Shadow(Color.Black.copy(alpha = 0.55f), Offset(0f, 6f), 28f), textAlign = TextAlign.Center),
            maxLines = 1, softWrap = false,
            modifier = Modifier.graphicsLayer {
                alpha = step(s.t, 500, 500)
                val z = 0.82f + 0.18f * land
                scaleX = z
                scaleY = z
            },
        )
    }
}

private val HOURS = List(24) { h -> when (h) { 0 -> "12a"; 12 -> "12p"; else -> if (h < 12) "${h}a" else "${h - 12}p" } }
private val WEEKDAYS = listOf("M", "T", "W", "T", "F", "S", "S")

/** The covers of what was played most, one each, for the wall. */
private fun covers(s: ReplaySummary): List<String> =
    (s.topSongs.map { it.thumbnailUrl } + s.topAlbums.map { it.thumbnailUrl }).filterNotNull().distinct().take(24)

private fun storyPages(s: ReplaySummary, range: ReplayRange): List<StoryPage> = buildList {
    val word = range.word
    val wall = covers(s)
    // The wall runs past the page's edges, turned, behind everything.
    val wallBackdrop: @Composable BoxWithConstraintsScope.() -> Unit = {
        val st = LocalStory.current
        CoverWall(
            wall.map { it.artworkAt(CARD_ART_PX) ?: it }, still = st.still,
            Modifier.align(Alignment.Center).requiredSize(maxWidth + 120.dp, maxHeight * 0.9f).graphicsLayer {
                val v = step(st.t, 0, 1_400)
                alpha = v
                val z = 1.12f - 0.12f * v
                scaleX = z
                scaleY = z
            },
            tile = (minOf(maxWidth, maxHeight * 0.6f) / 4.4f).coerceIn(60.dp, 120.dp),
        )
    }
    add(StoryPage(
        "intro", s.topSongs.firstOrNull()?.thumbnailUrl, 300.0,
        heading = { Heading("Your " to false, "Replay" to true, " is ready." to false) },
        backdrop = if (s.totalPlays == 0 || wall.isEmpty()) null else wallBackdrop,
        stage = {
            if (s.totalPlays == 0) Footnote("Nothing played yet. Listen for a while and come back.", Modifier.align(Alignment.TopStart), delay = 300)
            else Period(range.big())
        },
        foot = { Footnote("Built privately from your listening history on this device.", Modifier.padding(end = 56.dp)) },
    ))
    if (s.totalPlays == 0) return@buildList
    val listened = minutes(s.listenedMs)
    if (listened > 0) add(StoryPage(
        "minutes", null, 345.0,
        heading = { Heading("You spent " to false, (if (listened == 1L) Tr.t("1 minute") else Tr.f("{0} minutes", grouped(listened))) to true, " with music." to false) },
        stage = { BigMinutes(listened) },
        foot = {
            val k = LocalStory.current.k
            val hours = TimeUnit.MILLISECONDS.toHours(s.listenedMs)
            // Under an hour, the hours say nothing: the plays and days are enough.
            Figures(
                *listOfNotNull(
                    (hours to if (hours == 1L) Tr.t("hour") else Tr.t("hours")).takeIf { hours > 0 },
                    s.totalPlays.toLong() to if (s.totalPlays == 1) Tr.t("play") else Tr.t("plays"),
                    s.activeDays.toLong() to if (s.activeDays == 1) Tr.t("day") else Tr.t("days"),
                ).toTypedArray(),
            )
            Spacer(Modifier.height(18.dp * k))
            val peak = s.byHour.indices.maxByOrNull { s.byHour[it] } ?: 0
            Bars(Tr.t("When you listen"), s.byHour, HOURS, labelEvery = 6, caption = Tr.f("Most at {0}", hourName(peak)))
            s.biggestDay?.let { (day, ms) ->
                Spacer(Modifier.height(14.dp * k))
                val date = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(day))
                Footnote(Tr.f("Your biggest day was {0}, with {1} minutes.", date, grouped(minutes(ms))), Modifier.padding(end = 56.dp), delay = 1_100)
            }
        },
    ))
    s.topArtists.firstOrNull()?.let { a ->
        add(StoryPage(
            "top-artist", a.thumbnailUrl, 160.0,
            heading = { Heading("${range.opening}, " to false, "one artist" to true, " kept coming back." to false) },
            stage = { Hero(a, round = true, minutes = minutes(a.listenedMs), plays = a.plays) },
            foot = { RunnersUp(s.topArtists, round = true) },
        ))
    }
    s.topSongs.firstOrNull()?.let { t ->
        add(StoryPage(
            "top-song", t.thumbnailUrl, 235.0,
            heading = { Heading("In total, " to false, songsWord(s.songCount) to true, Tr.f(" filled your {0}.", word) to false) },
            stage = { Hero(t, round = false, minutes = minutes(t.listenedMs), plays = t.plays) },
            foot = { RunnersUp(s.topSongs, round = false) },
        ))
    }
    s.topAlbums.firstOrNull()?.let { al ->
        add(StoryPage(
            "top-album", al.thumbnailUrl, 180.0,
            heading = { Heading("This time, " to false, "one album" to true, " held your attention." to false) },
            stage = { Hero(al, round = false, minutes = minutes(al.listenedMs), plays = al.plays) },
            foot = { RunnersUp(s.topAlbums, round = false) },
        ))
    }
    // With one artist, the top artist's page has said it all.
    if (s.topArtists.size >= 2) add(StoryPage(
        "explored", s.topArtists.getOrNull(1)?.thumbnailUrl ?: s.topArtists.first().thumbnailUrl, 15.0,
        heading = { Heading("You explored " to false, songsWord(s.songCount) to true, " from " to false, artistsWord(s.artistCount) to true, "." to false) },
        stage = {
            // The artists, as a wall of faces popping in one after another.
            val st = LocalStory.current
            val faces = s.topArtists.distinctBy { it.thumbnailUrl ?: it.key }.take(12)
            val gap = 12.dp * st.k
            // As many to a row (two to four) as makes the faces largest in this room.
            fun sideFor(columns: Int): Dp {
                val rows = (faces.size + columns - 1) / columns
                return minOf((maxWidth - gap * (columns - 1)) / columns, if (rows > 0) (maxHeight - gap * (rows - 1)) / rows else maxHeight)
            }
            val columns = (if (faces.size >= 5) 3..4 else 2..4).filter { it <= maxOf(faces.size, 2) }.maxBy { sideFor(it) }
            val side = sideFor(columns).coerceAtMost(maxWidth * 0.42f)
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                faces.chunked(columns).forEachIndexed { r, row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                        row.forEachIndexed { c, face ->
                            val i = r * columns + c
                            ArtTile(
                                face.thumbnailUrl.artworkAt(CARD_ART_PX), face.title,
                                Modifier.size(side).graphicsLayer {
                                    val v = step(st.t, 150 + i * 90, 600, Overshoot)
                                    alpha = step(st.t, 150 + i * 90, 200)
                                    scaleX = 0.6f + 0.4f * v
                                    scaleY = 0.6f + 0.4f * v
                                },
                                CircleShape,
                            )
                        }
                    }
                }
            }
        },
        foot = {
            val st = LocalStory.current
            Figures(
                s.songCount.toLong() to if (s.songCount == 1) Tr.t("song") else Tr.t("songs"),
                s.artistCount.toLong() to if (s.artistCount == 1) Tr.t("artist") else Tr.t("artists"),
                s.albumCount.toLong() to if (s.albumCount == 1) Tr.t("album") else Tr.t("albums"),
            )
            Spacer(Modifier.height(18.dp * st.k))
            val busiest = s.byWeekday.indices.maxByOrNull { s.byWeekday[it] } ?: 0
            Bars(Tr.t("Your week"), s.byWeekday, WEEKDAYS, caption = Tr.f("Busiest on {0}", weekdayName(busiest)))
        },
    ))
    add(StoryPage(
        "summary", s.topSongs.firstOrNull()?.thumbnailUrl, 290.0,
        heading = { Heading("Your " to false, (if (range == ReplayRange.ALL) "music" else word) to true, " in music." to false) },
        stage = {
            // The top four songs' covers, as a square as large as the room.
            val st = LocalStory.current
            val tops = s.topSongs.distinctBy { it.thumbnailUrl ?: it.key }.take(4)
            val side = minOf(maxWidth, maxHeight)
            val corner = RoundedCornerShape(14.dp * st.k)
            val pop = Modifier.graphicsLayer {
                val v = step(st.t, 150, 800, Ease)
                alpha = v
                scaleX = 0.92f + 0.08f * v
                scaleY = 0.92f + 0.08f * v
            }
            if (tops.size >= 4) {
                Column(pop.size(side).shadow(24.dp, corner).clip(corner)) {
                    tops.chunked(2).forEach { row ->
                        Row(Modifier.weight(1f)) {
                            row.forEach { ArtTile(it.thumbnailUrl.artworkAt(CARD_ART_PX), it.title, Modifier.weight(1f).fillMaxHeight(), RoundedCornerShape(0.dp)) }
                        }
                    }
                }
            } else tops.firstOrNull()?.let { ArtTile(it.thumbnailUrl.artworkAt(PLAYER_ART_PX), it.title, pop.size(side).shadow(24.dp, corner), corner) }
        },
        foot = {
            val st = LocalStory.current
            val k = st.k
            Column(
                Modifier.fillMaxWidth().rise(step(st.t, 500, 700)).clip(RoundedCornerShape(22.dp * k)).background(Color.Black.copy(alpha = 0.28f))
                    .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(22.dp * k)).padding(horizontal = 18.dp * k, vertical = 16.dp * k),
                verticalArrangement = Arrangement.spacedBy(10.dp * k),
            ) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Column(Modifier.weight(1f)) {
                        Text("Minutes", style = type(13.sp * k, FontWeight.Medium, Soft))
                        Text(grouped(listened), style = type(30.sp * k, FontWeight.Bold, st.look.accent), maxLines = 1)
                    }
                    Column(Modifier.weight(1f)) {
                        Text("Plays", style = type(13.sp * k, FontWeight.Medium, Soft))
                        Text(grouped(s.totalPlays.toLong()), style = type(30.sp * k, FontWeight.Bold), maxLines = 1)
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = 0.14f)))
                s.topSongs.firstOrNull()?.let { SummaryLine("Top song", it.title) }
                s.topArtists.firstOrNull()?.let { SummaryLine("Top artist", it.title) }
                s.topAlbums.firstOrNull()?.let { SummaryLine("Top album", it.title) }
            }
        },
    ))
}

@Composable
private fun SummaryLine(label: String, value: String) {
    val k = LocalStory.current.k
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(96.dp * k), style = type(14.sp * k, FontWeight.Medium, Soft), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(value, style = type(16.sp * k, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
