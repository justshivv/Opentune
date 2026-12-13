package com.opentune.ui.wrapped

import com.opentune.data.model.Song
import com.opentune.i18n.Tr
import com.opentune.ui.theme.AppShapes

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.animation.togetherWith
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.materialkolor.hct.Hct
import com.opentune.data.history.ArtistFaces
import com.opentune.data.history.History
import com.opentune.data.history.Wrapped
import com.opentune.data.metadata.ArtistGenres
import com.opentune.data.settings.AppSettings
import com.opentune.playback.PlayerConnection
import com.opentune.ui.browse.SongActions
import com.opentune.ui.components.markPath
import com.opentune.ui.components.rememberHaptics
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import java.util.Calendar
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Which stretch of the history the story covers. */
enum class WrappedPeriod(val label: String) { YEAR("This year"), MONTH("Last 30 days"), ALL("All time") }

/**
 * What the story looks up beyond the history while it's being built: each top artist's
 * photo, and the genres of the artists played most. [work] is where the sums are done.
 */
class WrappedLookups(
    val face: suspend (name: String, artistId: String?) -> String?,
    val learnGenres: suspend (artists: List<String>) -> Unit,
    val genreOf: (artist: String) -> String?,
    val work: CoroutineContext = Dispatchers.Default,
) {
    companion object {
        val Live = WrappedLookups(
            face = { name, id -> ArtistFaces.photoFor(name, id) },
            learnGenres = { ArtistGenres.learn(it) },
            genreOf = { ArtistGenres.genreOf(it) },
        )
    }
}

/** The pages of the story, in order, each with how long it stays before the next. */
internal enum class Slide(val ms: Int, val hue: Double) {
    INTRO(6_500, 300.0), MINUTES(6_500, 345.0), DAY(7_000, 145.0), CLOCK(7_000, 175.0), GENRES(6_500, 15.0),
    TOP_ARTIST(9_000, 160.0), ARTISTS(7_000, 115.0), TOP_SONG(9_500, 235.0), SONGS(7_000, 320.0), ALBUMS(7_000, 180.0),
    SUMMARY(0, 290.0),
}

/** Which pages there's enough history for: none without the data to fill it. */
internal fun slidesFor(s: Wrapped.Summary): List<Slide> = buildList {
    add(Slide.INTRO)
    if (s.isEmpty) return@buildList
    if (s.minutes > 0) add(Slide.MINUTES)
    if (s.busiestDayMs != null && s.busiestDayMinutes > 0 && s.days.size >= 2) add(Slide.DAY)
    if (s.minutes > 0) add(Slide.CLOCK)
    if (s.genres.size >= 3) add(Slide.GENRES)
    if (s.topArtists.isNotEmpty()) add(Slide.TOP_ARTIST)
    if (s.topArtists.size >= 3) add(Slide.ARTISTS)
    if (s.topSongs.isNotEmpty()) add(Slide.TOP_SONG)
    if (s.topSongs.size >= 3) add(Slide.SONGS)
    if (s.topAlbums.size >= 3) add(Slide.ALBUMS)
    add(Slide.SUMMARY)
}

/** The picture a page takes its colours from; null for the pages with none of their own. */
private fun artOf(slide: Slide, s: Wrapped.Summary): String? = when (slide) {
    Slide.TOP_ARTIST, Slide.ARTISTS -> s.topArtists.firstOrNull()?.thumbnailUrl
    Slide.TOP_SONG -> s.topSongs.firstOrNull()?.thumbnailUrl
    Slide.SONGS -> s.topSongs.getOrNull(1)?.thumbnailUrl
    Slide.ALBUMS -> s.topAlbums.firstOrNull()?.thumbnailUrl
    else -> null
}

/** A page's colours: a dark wash from [top] to [bottom] with a soft [glow] in it, and an [accent] for words. */
internal data class Palette(val top: Color, val glow: Color, val bottom: Color, val accent: Color)

/**
 * The colours for a page from its picture's [seed] colour, or from [hue] when it has none
 * (or only greys): dark enough under white words, lighter for the [bright] list pages.
 */
internal fun paletteFor(seed: Color?, hue: Double, bright: Boolean = false): Palette {
    val read = seed?.let { Hct.fromInt(it.toArgb()) }?.takeIf { it.chroma >= 10 }
    val h = read?.hue ?: hue
    val chroma = read?.chroma?.coerceIn(26.0, 46.0) ?: 34.0
    val lift = if (bright) 8.0 else 0.0
    fun tone(c: Double, t: Double) = Color(Hct.from(h, c, t).toInt())
    return Palette(
        top = tone(chroma, 25.0 + lift),
        glow = tone(chroma + 6, 36.0 + lift),
        bottom = tone(chroma * 0.7, 9.0 + lift / 2),
        accent = tone(maxOf(chroma, 52.0), 80.0),
    )
}

internal const val WRAPPED_PLAYLIST = "Your Wrapped"

/**
 * The listening history told as a story, a page at a time: the year over a wall of
 * your covers, the minutes, the biggest day, the hour, the genres, the top artist and
 * song revealed, then the top fives, and a summary to play or share. Each page is a
 * dark wash of colour from its picture. It moves on by itself; a tap on the right goes
 * on, on the left goes back, and holding pauses. Any page can be shared as a picture.
 *
 * With the app's [player] at hand, the songs you played most play behind it, each page
 * with its own (see [WrappedMusic]); without one (previews, tests) the story runs silent.
 */
@Composable
fun WrappedScreen(
    actions: SongActions,
    onBack: () -> Unit,
    nowMs: Long? = null,
    player: PlayerConnection? = null,
    lookups: WrappedLookups = WrappedLookups.Live,
    onCue: ((com.opentune.ui.components.Haptics.Cue) -> Unit)? = null,
) {
    BackHandler(onBack = onBack)
    val records by History.records.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation
    val haptics = rememberHaptics()
    val now = remember(nowMs) { nowMs ?: System.currentTimeMillis() }
    var period by rememberSaveable { mutableStateOf(WrappedPeriod.YEAR) }
    val year = remember(now) { Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.YEAR) }
    val since = remember(period, now) { periodStart(period, now) }
    val title = when (period) {
        WrappedPeriod.YEAR -> "$year"
        WrappedPeriod.MONTH -> "month"
        WrappedPeriod.ALL -> "all-time"
    }

    // ---- Building the year ----
    // Summed off the main thread, with each top artist's photo and the artists' genres
    // looked up alongside (for a few seconds at most), behind a short "gathering" page.
    // Built once per period: a song finishing meanwhile doesn't reshuffle the story.
    var summary by remember { mutableStateOf<Wrapped.Summary?>(null) }
    LaunchedEffect(since, now, records.isEmpty()) {
        summary = null
        val startedAt = withFrameMillis { it }
        val snapshot = History.records.value
        val base = withContext(lookups.work) { Wrapped.summarize(snapshot, since, now) }
        var faces = emptyMap<String, String>()
        coroutineScope {
            val genres = async { withTimeoutOrNull(LOOKUP_MS) { lookups.learnGenres(base.artistNames) } }
            faces = withTimeoutOrNull(LOOKUP_MS) {
                base.topArtists.map { a ->
                    async {
                        // The song's artist id is theirs only when they're its first-billed artist.
                        val id = a.song?.takeIf { Wrapped.mainArtist(it.artist).equals(a.title, ignoreCase = true) }?.artistId
                        runCatching { lookups.face(a.title, id) }.getOrNull()?.let { a.title to it }
                    }
                }.awaitAll().filterNotNull().toMap()
            } ?: base.topArtists.mapNotNull { a -> ArtistFaces.cached(a.title)?.let { a.title to it } }.toMap()
            genres.await()
        }
        val full = withContext(lookups.work) { Wrapped.summarize(snapshot, since, now, genreOf = lookups.genreOf) }
        val built = full.copy(topArtists = full.topArtists.map { a -> faces[a.title]?.let { a.copy(thumbnailUrl = it) } ?: a })
        // Long enough to read, never so long it's a wait.
        val shown = withFrameMillis { it } - startedAt
        if (!still && shown < MIN_GATHER_MS) delay(MIN_GATHER_MS - shown)
        summary = built
    }
    val s = summary
    val slides = remember(s) { s?.let(::slidesFor) ?: emptyList() }

    var index by rememberSaveable { mutableIntStateOf(0) }
    if (slides.isNotEmpty() && index > slides.lastIndex) index = slides.lastIndex
    var held by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    // The page turning out, which way, and how far the turn has got.
    var from by remember { mutableIntStateOf(-1) }
    var forward by remember { mutableStateOf(true) }
    val turn = remember { Animatable(1f) }
    fun go(to: Int) {
        val next = to.coerceIn(0, (slides.size - 1).coerceAtLeast(0))
        if (next == index || slides.isEmpty()) return
        from = index
        forward = next > index
        index = next
    }
    LaunchedEffect(index) {
        if (from < 0 || still) { turn.snapTo(1f); from = -1; return@LaunchedEffect }
        turn.snapTo(0f)
        turn.animateTo(1f, tween(TURN_MS, easing = Ease))
        from = -1
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val inFront = lifecycleState.isAtLeast(Lifecycle.State.STARTED)

    // ---- Music behind the story ----
    val music = remember(player) { player?.let { WrappedMusic(context.applicationContext) } }
    val soundtrack = remember(s, slides) {
        s?.let { WrappedTune.soundtrack(slides, it) { id -> !com.opentune.data.radio.Radio.isRadio(id) && !com.opentune.data.podcasts.Podcasts.isEpisode(id) } }.orEmpty()
    }
    val mainBusy by remember(player) {
        player?.let { p -> combine(p.isPlaying, p.playWhenReady, p.isBuffering) { playing, wants, buffering -> playing || (wants && buffering) } } ?: flowOf(false)
    }.collectAsState(player?.let { it.isPlaying.value || (it.playWhenReady.value && it.isBuffering.value) } ?: false)
    // The app's own player was playing when the story opened, or started
    // since: its music is left alone, and the button offers yours instead.
    var offer by remember { mutableStateOf(mainBusy) }
    // Paused here to play yours; it plays again when you leave.
    var pausedMain by remember { mutableStateOf(false) }
    LaunchedEffect(player) {
        var was = mainBusy
        snapshotFlow { mainBusy }.collect { busy ->
            if (busy && !was) {
                offer = true
                pausedMain = false
            }
            was = busy
        }
    }
    // Never two things at once: nothing while the app's player is going.
    val audible = music != null && ui.wrappedMusic && !offer && !mainBusy && inFront
    // The song played most isn't heard before its card has turned over.
    var revealed by remember(index) { mutableStateOf(false) }
    // The top artist page plays a moment of each name as it goes by.
    var stage by remember(index) { mutableIntStateOf(0) }
    val teasers = remember(s, slides) {
        s?.let { WrappedTune.teasers(slides, it) { id -> !com.opentune.data.radio.Radio.isRadio(id) && !com.opentune.data.podcasts.Podcasts.isEpisode(id) } }.orEmpty()
    }
    if (music != null) {
        LaunchedEffect(soundtrack, teasers) { music.setSoundtrack(soundtrack, teasers) }
        LaunchedEffect(index, revealed, stage) { music.cue(index, hides = slides.getOrNull(index) == Slide.TOP_SONG && !revealed, stage = stage) }
        LaunchedEffect(audible) { music.setAudible(audible) }
        DisposableEffect(music) {
            onDispose { music.close { if (pausedMain) player?.play() } }
        }
    }

    // Each page runs for its time, then the next comes; holding, or the app going to
    // the back (to share, say), pauses it where it is. Timed by frames rather than an
    // animation, so turning animations off in the system settings doesn't run every
    // page out at once.
    LaunchedEffect(index, slides) {
        progress = 0f
        val slide = slides.getOrNull(index) ?: return@LaunchedEffect
        if (index >= slides.lastIndex) { progress = 1f; return@LaunchedEffect }
        var last = withFrameMillis { it }
        while (progress < 1f) {
            val t = withFrameMillis { it }
            if (!held && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) progress = (progress + (t - last) / slide.ms.toFloat()).coerceAtMost(1f)
            last = t
        }
        go(index + 1)
    }

    // Each page's colours, and the wash behind them easing from one page's to the next.
    val palettes = slides.map { slide ->
        key(slide) {
            val seed = com.opentune.ui.theme.rememberArtworkSeed(s?.let { artOf(slide, it) })
            remember(seed) { paletteFor(seed, slide.hue, bright = slide == Slide.ARTISTS || slide == Slide.ALBUMS) }
        }
    }
    val target = palettes.getOrNull(index) ?: paletteFor(null, Slide.INTRO.hue)
    val wash = tween<Color>(if (still) 0 else WASH_MS)
    val top by animateColorAsState(target.top, wash, label = "top")
    val glow by animateColorAsState(target.glow, wash, label = "glow")
    val bottom by animateColorAsState(target.bottom, wash, label = "bottom")

    val topSongs = remember(s) { s?.topSongs?.mapNotNull { it.song }.orEmpty() }
    val label = if (period == WrappedPeriod.YEAR) com.opentune.i18n.Tr.f("Wrapped {0}", "%02d".format(year % 100)) else "Wrapped"
    // What a page shares: the page laid out again off screen as a 9:16 picture, finished,
    // with the name and mark at its top and none of the buttons. Recorded, never drawn here.
    val picture = rememberGraphicsLayer()
    fun share(summaryLine: Boolean) {
        scope.launch {
            val bitmap = runCatching { picture.toImageBitmap().asAndroidBitmap() }
                .onFailure { com.opentune.data.DebugLog.w("Wrapped", "couldn't take the page", it) }.getOrNull()
            WrappedPoster.share(context, bitmap, title, summaryLine)
        }
    }
    // Each page's feels, from the same clock as its motion; none with less motion.
    val mode = StoryMode(still = still, held = { held }, feel = onCue ?: haptics::cue, onReveal = { revealed = true }, onStage = { stage = it })

    val page: @Composable (Int, Boolean, Modifier) -> Unit = { i, frozen, modifier ->
        val slide = slides.getOrNull(i)
        val sum = s
        if (slide != null && sum != null) {
            val calm = still || frozen
            val look = palettes.getOrNull(i) ?: target
            Box(modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(top = CONTENT_TOP, bottom = 76.dp).padding(horizontal = 20.dp)) {
                WrappedSlide(
                    slide, sum, period, year, now, title, look, calm,
                    onPeriod = { p -> if (p != period) { period = p; index = 0; from = -1 } },
                    onPlay = { actions.playAll(topSongs, 0, false, WRAPPED_PLAYLIST) },
                    onShuffle = { actions.playAll(topSongs, 0, true, WRAPPED_PLAYLIST) },
                    onShare = { share(summaryLine = true) },
                    onAgain = { go(0) },
                )
            }
        }
    }

    CompositionLocalProvider(LocalStoryMode provides mode) {
    Box(
        Modifier
            .fillMaxSize()
            .background(bottom)
            .pointerInput(slides.size) {
                detectTapGestures(
                    onPress = {
                        held = true
                        tryAwaitRelease()
                        held = false
                    },
                    onTap = { at -> if (at.x < size.width * 0.3f) go(index - 1) else go(index + 1) },
                )
            },
    ) {
        val shown = slides.getOrNull(index)
        if (s != null && shown != null) {
            WrappedSharePicture(shown, s, period, year, now, title, label, palettes.getOrNull(index) ?: target, picture)
        }
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().wash(top, glow, bottom))
            if (s == null) {
                Gathering(still, Modifier.fillMaxSize())
            } else {
                val t = turn.value
                val shift = if (forward) 1f else -1f
                if (from >= 0 && t < 1f) key(from) {
                    page(from, true, Modifier.graphicsLayer {
                        alpha = (1f - t * 1.7f).coerceIn(0f, 1f)
                        translationX = -shift * t * 56.dp.toPx()
                    })
                }
                key(index) {
                    page(index, false, Modifier.graphicsLayer {
                        alpha = ((t - 0.2f) / 0.8f).coerceIn(0f, 1f)
                        translationX = shift * (1f - t) * 28.dp.toPx()
                    })
                }
            }
            NameRow(label, Modifier.statusBarsPadding().padding(top = 58.dp).padding(horizontal = 20.dp))
        }

        // ---- Chrome: the buttons, then the page bars under them ----
        Row(
            Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(top = 4.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (music != null) {
                MusicButton(
                    offer = offer,
                    songs = soundtrack.any { it != null },
                    on = ui.wrappedMusic,
                    onToggle = { AppSettings.updateUi { it.copy(wrappedMusic = !it.wrappedMusic) } },
                    onOffer = {
                        if (mainBusy) {
                            player?.pause()
                            pausedMain = true
                        }
                        offer = false
                        AppSettings.updateUi { it.copy(wrappedMusic = true) }
                    },
                )
            }
            StoryClose(onBack)
        }
        StoryBar(slides.size.coerceAtLeast(1), index, { if (s == null) 0f else progress }, Modifier.statusBarsPadding().padding(start = 20.dp, end = 20.dp, top = 46.dp))
        // What's playing, at the top in the middle, clear of the buttons.
        NowPlaying(
            music?.playing?.value, still,
            Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 6.dp).padding(horizontal = 104.dp),
        )
        if (s != null) {
            StoryShareButton(
                onClick = { share(summaryLine = shown == Slide.SUMMARY) },
                modifier = Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(end = 16.dp, bottom = 16.dp),
            )
        }
    }
    }
}

private const val LOOKUP_MS = 4_000L
private const val MIN_GATHER_MS = 1_400L
private const val TURN_MS = 650
private const val WASH_MS = 900
/** Where a page's words start, under the bars and the name row. */
internal val CONTENT_TOP = 92.dp

private fun periodStart(period: WrappedPeriod, now: Long): Long = when (period) {
    WrappedPeriod.YEAR -> Calendar.getInstance().apply {
        timeInMillis = now
        set(Calendar.DAY_OF_YEAR, 1); set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    WrappedPeriod.MONTH -> now - 30L * 24 * 60 * 60 * 1000
    WrappedPeriod.ALL -> 0L
}

// ---- Story chrome ------------------------------------------------------------

/** While the year is being summed up: a ring of arcs turning, and what's happening. */
@Composable
private fun Gathering(still: Boolean, modifier: Modifier) {
    val spin = if (still) 0f else {
        val v by rememberInfiniteTransition(label = "gather").animateFloat(0f, 360f, infiniteRepeatable(tween(1_400, easing = LinearEasing)), label = "spin")
        v
    }
    androidx.compose.foundation.layout.BoxWithConstraints(modifier.padding(horizontal = 28.dp), contentAlignment = Alignment.Center) {
    val k = storyScale(maxWidth, maxHeight)
    val ring = minOf(maxWidth * 0.66f, maxHeight * 0.4f)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Canvas(Modifier.size(ring)) {
            val w = 3.dp.toPx()
            listOf(Triple(1f, 1f, 250f), Triple(0.78f, -1.6f, 200f), Triple(0.56f, 2.2f, 150f)).forEach { (f, speed, sweep) ->
                val r = size.minDimension / 2f * f - w
                drawArc(
                    Color.White.copy(alpha = 0.35f + 0.5f * f), spin * speed, sweep, false,
                    Offset(center.x - r, center.y - r), Size(r * 2, r * 2), style = Stroke(w, cap = StrokeCap.Round),
                )
            }
        }
        Spacer(Modifier.height(40.dp * k))
        Text("Gathering your year…", style = type(28.sp * k, FontWeight.SemiBold))
        Spacer(Modifier.height(10.dp * k))
        Text("Your songs, artists and hours, counted on this phone.", style = type(17.sp * k, FontWeight.Normal, Soft).copy(textAlign = androidx.compose.ui.text.style.TextAlign.Center))
    }
    }
}

/**
 * Beside Close: a speaker that mutes and unmutes the music, or, while the
 * app's own player has the floor, an offer to play the story's music instead:
 * your top [songs], or calm music when there are none to play.
 */
/** The song heard now, its title over its artist beside its spinning cover, in a capsule; fades between songs and away in silence. */
@Composable
private fun NowPlaying(song: Song?, still: Boolean, modifier: Modifier = Modifier) {
    androidx.compose.animation.AnimatedContent(
        targetState = song,
        contentKey = { it?.videoId },
        transitionSpec = {
            val ms = if (still) 0 else 450
            androidx.compose.animation.fadeIn(tween(ms)) togetherWith androidx.compose.animation.fadeOut(tween(ms))
        },
        contentAlignment = Alignment.Center,
        modifier = modifier,
        label = "nowPlaying",
    ) { now ->
        if (now == null) {
            Box(Modifier.height(36.dp))
            return@AnimatedContent
        }
        // A see-through capsule, so it reads on every page's colours.
        Row(
            Modifier
                .height(36.dp)
                .clip(RoundedCornerShape(50))
                .background(Color.White.copy(alpha = 0.12f))
                .padding(start = 6.dp, end = 14.dp)
                .semantics(mergeDescendants = true) { contentDescription = "${Tr.t("Now playing")}: ${now.title}, ${now.artist}" },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            SpinningCover(now, still, Modifier.size(26.dp))
            Spacer(Modifier.width(8.dp))
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(now.title, style = type(13.sp, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(now.artist, style = type(11.sp, FontWeight.Medium, Soft), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** The song's cover, small, with an arc going round it while it plays; the arc stands still with less motion. */
@Composable
private fun SpinningCover(song: Song, still: Boolean, modifier: Modifier = Modifier) {
    val turn = if (still) 0.15f else rememberInfiniteTransition(label = "cover").animateFloat(
        0f, 1f, infiniteRepeatable(tween(1_400, easing = LinearEasing)), label = "turn",
    ).value
    Box(modifier, contentAlignment = Alignment.Center) {
        ArtTile(song.thumbnailUrl, song.title, Modifier.fillMaxSize(0.72f), RoundedCornerShape(4.dp))
        Canvas(Modifier.fillMaxSize()) {
            val w = 1.5.dp.toPx()
            val r = size.minDimension / 2f - w / 2f
            val box = Size(r * 2, r * 2)
            val at = Offset(center.x - r, center.y - r)
            drawArc(Color.White, turn * 360f - 90f, 95f, false, at, box, style = Stroke(w, cap = StrokeCap.Round))
            drawArc(Color.White.copy(alpha = 0.5f), turn * 360f + 5f, 70f, false, at, box, style = Stroke(w, cap = StrokeCap.Round))
        }
    }
}

@Composable
private fun MusicButton(offer: Boolean, songs: Boolean, on: Boolean, onToggle: () -> Unit, onOffer: () -> Unit) {
    if (offer) {
        Row(
            Modifier
                .padding(end = 4.dp)
                .height(34.dp)
                .clip(CircleShape)
                .border(1.dp, Color.White.copy(alpha = 0.4f), CircleShape)
                .clickable(role = Role.Button, onClick = onOffer)
                .padding(start = 10.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(ImageVector.vectorResource(AppIcons.PlayArrow), null, tint = Color.White, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
            Text(if (songs) "Play your top songs" else "Play calm music", style = type(13.sp, FontWeight.Medium))
        }
    } else {
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .clickable(onClick = onToggle)
                .semantics { role = Role.Button; contentDescription = if (on) "Mute" else "Unmute" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(if (on) ImageVector.vectorResource(AppIcons.VolumeUp) else ImageVector.vectorResource(AppIcons.VolumeOff), null, tint = Color.White, modifier = Modifier.size(22.dp))
        }
    }
}

/**
 * A card that opens the Wrapped story: a dark wash in the colour of your covers, a tilted
 * wall of them at the right, the title, a line, and a white Watch pill. Drawn still: a card
 * in a list shouldn't move under the reader.
 */
@Composable
fun WrappedBanner(heading: String, line: String, onClick: () -> Unit, modifier: Modifier = Modifier, covers: List<String> = emptyList()) {
    val seed = com.opentune.ui.theme.rememberArtworkSeed(covers.firstOrNull())
    val look = remember(seed) { paletteFor(seed, Slide.INTRO.hue) }
    Box(
        modifier
            .fillMaxWidth()
            .height(184.dp)
            .clip(AppShapes.extraLarge)
            .wash(look.glow, look.top, look.bottom)
            .clickable(onClick = onClick)
            .semantics { role = Role.Button },
    ) {
        if (covers.isNotEmpty()) {
            // The wall, turned, its tiles running off the card's right and bottom edges.
            Box(
                Modifier.align(Alignment.CenterEnd).offset(x = 70.dp).size(width = 300.dp, height = 300.dp)
                    .graphicsLayer { rotationZ = -14f },
            ) {
                val tile = 58.dp
                val gap = 8.dp
                for (row in 0 until 5) for (col in 0 until 5) {
                    val url = covers[(row * 3 + col * 2) % covers.size]
                    ArtTile(
                        hiRes(url), "",
                        Modifier.offset((tile + gap) * col + (tile + gap) * 0.4f * row - 20.dp, (tile + gap) * row - 10.dp).size(tile),
                        AppShapes.extraSmall,
                    )
                }
            }
            // The wall fades out behind the words.
            Box(
                Modifier.matchParentSize().background(
                    Brush.horizontalGradient(0f to look.bottom, 0.45f to look.bottom.copy(alpha = 0.92f), 0.72f to look.bottom.copy(alpha = 0.25f), 1f to Color.Transparent),
                ),
            )
        }
        Column(Modifier.fillMaxHeight().padding(22.dp).widthIn(max = 230.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Column {
                Text("Wrapped", style = type(12.sp, FontWeight.SemiBold, look.accent).copy(letterSpacing = 1.4.sp))
                Spacer(Modifier.height(6.dp))
                Text(heading, style = type(26.sp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Text(line, style = type(14.sp, FontWeight.Normal, Color.White.copy(alpha = 0.75f)).copy(lineHeight = 19.sp), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Row(
                Modifier.clip(CircleShape).background(Color.White).padding(start = 12.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(ImageVector.vectorResource(AppIcons.PlayArrow), null, tint = look.bottom, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("Watch", style = type(14.sp, FontWeight.SemiBold, look.bottom))
            }
        }
    }
}
