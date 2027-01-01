package com.opentune.ui.library

import com.opentune.ui.theme.AppShapes

import android.os.Build
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.materialkolor.hct.Hct
import com.opentune.data.history.History
import com.opentune.data.history.ReplaySummary
import com.opentune.data.history.TopEntry
import com.opentune.data.model.CARD_ART_PX
import com.opentune.data.model.artworkAt
import com.opentune.data.settings.AppSettings
import com.opentune.i18n.Tr
import com.opentune.ui.browse.SongActions
import com.opentune.ui.components.GlassBackButton
import com.opentune.ui.components.GlassIconButton
import com.opentune.ui.components.LocalSongMenu
import com.opentune.ui.components.SongListItem
import com.opentune.ui.share.ReplayShareSheet
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import com.opentune.ui.wrapped.ArtTile
import com.opentune.ui.wrapped.Ease
import com.opentune.ui.wrapped.Palette
import com.opentune.ui.wrapped.inkFor
import com.opentune.ui.wrapped.paletteFor
import com.opentune.ui.wrapped.type
import com.opentune.ui.wrapped.wash

/** How many top songs show before "Show all". */
private const val SONGS_SHOWN = 5

/**
 * Replay: what you played this week, month or year, or ever, counted from the listens kept on
 * this device. The head takes its colour from the period's top cover; under the numbers, the
 * story to play, then the top songs, artists and albums with their art, and when you listen.
 */
@Composable
fun ReplayScreen(contentPadding: PaddingValues, actions: SongActions, onBack: () -> Unit, onOpenWrapped: () -> Unit = {}) {
    val records by History.records.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation
    var range by rememberSaveable { mutableStateOf(ReplayRange.YEAR) }
    val summary = remember(records, range) { History.replay(records, range.since()) }
    // The artists with their own photos once they're found, as in the story.
    val shown = rememberArtistFaces(summary)
    val topSongs = remember(summary) { summary.topSongs.mapNotNull { it.song } }
    var sharing by rememberSaveable { mutableStateOf(false) }
    var story by rememberSaveable { mutableStateOf(false) }
    var allSongs by rememberSaveable(range) { mutableStateOf(false) }
    if (sharing) ReplayShareSheet(summary, range.heading(), onDismiss = { sharing = false })
    if (story) ReplayStory(summary, range, onDismiss = { story = false })

    val dark = MaterialTheme.colorScheme.background.luminance() < 0.4f
    val cover = summary.topSongs.firstOrNull()?.thumbnailUrl ?: summary.topAlbums.firstOrNull()?.thumbnailUrl
    val seed = com.opentune.ui.theme.rememberArtworkSeed(cover)
    val look = remember(seed) { paletteFor(seed, 300.0) }
    val ink = remember(look, dark) { inkFor(look, dark) }
    val empty = summary.totalPlays == 0
    // The year's covers, for Wrapped's card: the same whichever period is showing.
    val yearCovers by androidx.compose.runtime.produceState(emptyList<String>(), records) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            History.replay(records, ReplayRange.YEAR.since()).topSongs.mapNotNull { it.thumbnailUrl?.artworkAt(CARD_ART_PX) }.distinct().take(12)
        }
    }
    val year = remember { java.util.Calendar.getInstance().get(java.util.Calendar.YEAR) }
    val songMenu = LocalSongMenu.current

    LazyColumn(contentPadding = contentPadding, modifier = Modifier.fillMaxSize()) {
        item(key = "head") {
            Box {
                ArtWash(cover, look, dark, Modifier.matchParentSize())
                Column(Modifier.windowInsetsPadding(WindowInsets.statusBars).padding(top = 8.dp)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        GlassBackButton(onBack)
                        Spacer(Modifier.weight(1f))
                        if (!empty) GlassIconButton(ImageVector.vectorResource(AppIcons.Share), "Share my Replay", { sharing = true })
                    }
                    Text(
                        "Replay",
                        style = type(46.sp, FontWeight.ExtraBold, MaterialTheme.colorScheme.onSurface),
                        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp),
                    )
                    Text(
                        range.heading(),
                        style = type(18.sp, FontWeight.Medium, MaterialTheme.colorScheme.onSurfaceVariant),
                        modifier = Modifier.padding(start = 21.dp, end = 20.dp, top = 2.dp),
                    )
                    Spacer(Modifier.height(20.dp))
                    RangeTabs(range, dark, still, onPick = { range = it }, modifier = Modifier.padding(horizontal = 16.dp))
                    if (!empty) {
                        Spacer(Modifier.height(28.dp))
                        Headline(summary, range, ink, still, Modifier.padding(horizontal = 20.dp))
                    }
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
        if (empty) {
            item(key = "empty") {
                EmptyReplay(
                    look,
                    canWiden = range != ReplayRange.ALL && records.isNotEmpty(),
                    onWiden = { range = ReplayRange.ALL },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        } else {
            item(key = "play") {
                PlayCard(shown, range, look, onClick = { story = true }, modifier = Modifier.padding(horizontal = 16.dp))
            }
        }
        if (summary.topSongs.isNotEmpty()) {
            item(key = "songs-head") { Section("Top songs", if (summary.songCount == 1) Tr.t("1 song played") else Tr.f("{0} songs played", "%,d".format(summary.songCount))) }
            val top = summary.topSongs.first().listenedMs.coerceAtLeast(1L)
            val list = if (allSongs) summary.topSongs else summary.topSongs.take(SONGS_SHOWN)
            itemsIndexed(list, key = { i, entry -> "s:$i:${entry.key}" }) { i, entry ->
                val song = entry.song ?: return@itemsIndexed
                // "Artist • 9 min" under the title; the plays at the end, over a bar of how it compares with the first.
                SongListItem(
                    song.copy(durationText = Tr.f("{0} min", "%,d".format(minutes(entry.listenedMs)))),
                    onClick = { actions.playAll(topSongs, topSongs.indexOf(song).coerceAtLeast(0), false, "Replay") },
                    isCurrent = song.videoId == actions.currentVideoId, isPlaying = actions.isPlaying,
                    leading = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${i + 1}", Modifier.width(30.dp), style = type(17.sp, FontWeight.Bold, if (i == 0) ink else MaterialTheme.colorScheme.onSurfaceVariant))
                            ArtTile(song.thumbnailUrl, song.title, Modifier.size(54.dp), AppShapes.small)
                        }
                    },
                    onPlayNext = { actions.playNext(song) }, onAddToQueue = { actions.addToQueue(song) },
                    trailing = {
                        Column(horizontalAlignment = Alignment.End, modifier = Modifier.padding(start = 8.dp)) {
                            Text(plays(entry.plays), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
                            Spacer(Modifier.height(6.dp))
                            ShareBar(entry.listenedMs.toFloat() / top, ink, Modifier.width(52.dp))
                        }
                    },
                )
            }
            if (summary.topSongs.size > SONGS_SHOWN) item(key = "songs-more") {
                MoreButton(if (allSongs) Tr.t("Show fewer") else Tr.f("Show all {0}", summary.topSongs.size)) { allSongs = !allSongs }
            }
        }
        if (shown.topArtists.isNotEmpty()) {
            item(key = "artists-head") { Section("Top artists", artistsWord(summary.artistCount)) }
            item(key = "artists") {
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    itemsIndexed(shown.topArtists.take(12), key = { _, a -> "a:${a.key}" }) { i, a ->
                        val open = a.song?.let { song -> songMenu?.viewArtistNamed?.let { { it(song, a.title) } } ?: songMenu?.viewArtist?.let { { it(song) } } }
                        ArtistTile(i, a, ink, open)
                    }
                }
            }
        }
        if (summary.topAlbums.isNotEmpty()) {
            item(key = "albums-head") { Section("Top albums", albumsWord(summary.albumCount)) }
            item(key = "albums") {
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    itemsIndexed(summary.topAlbums.take(10), key = { _, a -> "l:${a.key}" }) { i, a ->
                        val open = a.song?.let { song -> songMenu?.viewAlbum?.let { { it(song) } } }
                        AlbumTile(i, a, ink, open)
                    }
                }
            }
        }
        // Charts only with enough listening to say something.
        if (summary.totalPlays >= 5) {
            item(key = "when-head") { Section("When you listen", null) }
            item(key = "when") {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val peakHour = summary.byHour.indices.maxByOrNull { summary.byHour[it] } ?: 0
                    ChartCard(Tr.t("By hour"), Tr.f("Most at {0}", hourName(peakHour)), summary.byHour, listOf("12a", "6a", "12p", "6p"), 6, ink, still)
                    val busiest = summary.byWeekday.indices.maxByOrNull { summary.byWeekday[it] } ?: 0
                    ChartCard(Tr.t("By day"), Tr.f("Busiest on {0}", weekdayName(busiest)), summary.byWeekday, listOf("M", "T", "W", "T", "F", "S", "S"), 1, ink, still)
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        summary.biggestDay?.let { (day, ms) ->
                            val date = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(day))
                            Fact(Tr.t("Biggest day"), date, Tr.f("{0} min", "%,d".format(minutes(ms))), Modifier.weight(1f).fillMaxHeight())
                        }
                        Fact(Tr.t("Days listening"), "%,d".format(summary.activeDays), plays(summary.totalPlays), Modifier.weight(1f).fillMaxHeight())
                    }
                }
            }
        }
        item(key = "wrapped") {
            com.opentune.ui.wrapped.WrappedBanner(
                Tr.f("Your {0} Wrapped", year), Tr.t("Your year in music, told as a story."), onOpenWrapped,
                Modifier.padding(start = 16.dp, end = 16.dp, top = 28.dp, bottom = 16.dp),
                covers = yearCovers,
            )
        }
    }
}

private fun plays(n: Int) = if (n == 1) Tr.t("1 play") else Tr.f("{0} plays", "%,d".format(n))

/**
 * Behind the head: the top cover, blurred to a wash of its colours, under a veil of the
 * page's own colour that fades into the page below. Lighter on a light page.
 */
@Composable
private fun ArtWash(url: String?, look: Palette, dark: Boolean, modifier: Modifier) {
    val page = MaterialTheme.colorScheme.background
    val tint = remember(look, dark) {
        if (dark) look.top else Color(Hct.from(Hct.fromInt(look.glow.toArgb()).hue, 30.0, 90.0).toInt())
    }
    val context = LocalContext.current
    Box(modifier.background(page)) {
        if (url != null) {
            AsyncImage(
                model = remember(url) { ImageRequest.Builder(context).data(url.artworkAt(CARD_ART_PX) ?: url).size(64).build() },
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
                    .then(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Modifier.blur(48.dp) else Modifier)
                    .graphicsLayer { alpha = if (dark) 0.6f else 0.45f },
            )
        }
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    0f to tint.copy(alpha = if (dark) 0.55f else 0.6f),
                    0.55f to page.copy(alpha = if (dark) 0.55f else 0.7f),
                    1f to page,
                ),
            ),
        )
    }
}

/** Weekly, Monthly, Yearly, Lifetime: one track, the chosen one on a pill that slides to it. */
@Composable
private fun RangeTabs(range: ReplayRange, dark: Boolean, still: Boolean, onPick: (ReplayRange) -> Unit, modifier: Modifier) {
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = if (dark) 0.10f else 0.07f)
    BoxWithConstraints(modifier.fillMaxWidth().height(46.dp).clip(CircleShape).background(track).padding(4.dp)) {
        val seg = maxWidth / ReplayRange.entries.size
        val x by animateDpAsState(seg * range.ordinal, if (still) snap() else spring(dampingRatio = 0.8f, stiffness = 500f), label = "rangePill")
        Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(x.roundToPx(), 0) }.width(seg).fillMaxHeight().shadow(if (dark) 0.dp else 3.dp, CircleShape).clip(CircleShape).background(Color.White))
        Row(Modifier.fillMaxSize().selectableGroup()) {
            ReplayRange.entries.forEach { r ->
                val chosen = r == range
                Box(
                    Modifier.weight(1f).fillMaxHeight().clip(CircleShape).selectable(chosen, role = Role.Tab) { onPick(r) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        r.label, maxLines = 1,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Medium),
                        color = if (chosen) Color(0xFF111111) else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** A number that counts up from nothing when the period changes; at once with less motion. */
@Composable
private fun countUp(value: Long, key: Any, still: Boolean): Long {
    val a = remember(key) { Animatable(if (still) 1f else 0f) }
    LaunchedEffect(key, value, still) {
        if (still) a.snapTo(1f) else a.animateTo(1f, tween(1_100, easing = Ease))
    }
    return (value * a.value).toLong()
}

/** The minutes, large, counting up, and the plays, songs and artists under them. */
@Composable
private fun Headline(s: ReplaySummary, range: ReplayRange, ink: Color, still: Boolean, modifier: Modifier) {
    val on = MaterialTheme.colorScheme.onSurface
    val soft = MaterialTheme.colorScheme.onSurfaceVariant
    val listened = minutes(s.listenedMs)
    Column(modifier.fillMaxWidth()) {
        Text(Tr.t("Minutes listened"), style = type(14.sp, FontWeight.SemiBold, ink))
        Text(
            "%,d".format(countUp(listened, range, still)),
            style = type(68.sp, FontWeight.ExtraBold, on).copy(fontFeatureSettings = "tnum"),
            maxLines = 1,
        )
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            listOf(
                s.totalPlays to if (s.totalPlays == 1) Tr.t("play") else Tr.t("plays"),
                s.songCount to if (s.songCount == 1) Tr.t("song") else Tr.t("songs"),
                s.artistCount to if (s.artistCount == 1) Tr.t("artist") else Tr.t("artists"),
            ).forEachIndexed { i, (n, label) ->
                if (i > 0) Box(Modifier.padding(vertical = 4.dp).width(1.dp).fillMaxHeight().background(on.copy(alpha = 0.14f)))
                Column(Modifier.weight(1f).padding(start = if (i == 0) 0.dp else 16.dp)) {
                    Text("%,d".format(countUp(n.toLong(), range, still)), style = type(26.sp, FontWeight.Bold, on).copy(fontFeatureSettings = "tnum"), maxLines = 1)
                    Text(label, style = type(14.sp, FontWeight.Medium, soft), maxLines = 1)
                }
            }
        }
    }
}

/**
 * "Play your Replay": a card in the story's own wash, with what it is on the left and a
 * little fan of its first pages on the right, the way it will look.
 */
@Composable
private fun PlayCard(s: ReplaySummary, range: ReplayRange, look: Palette, onClick: () -> Unit, modifier: Modifier) {
    val pages = remember(s, range) { replayPageCount(s, range) }
    Box(
        modifier.fillMaxWidth().height(176.dp).clip(AppShapes.extraLarge)
            .background(look.bottom).wash(look.glow, look.top, look.bottom)
            .border(1.dp, Color.White.copy(alpha = 0.08f), AppShapes.extraLarge)
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        StoryDeck(s, Modifier.align(Alignment.CenterEnd).padding(end = 18.dp))
        Column(Modifier.fillMaxHeight().padding(22.dp).widthIn(max = 172.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Column {
                Text(Tr.f("{0} pages", pages), style = type(13.sp, FontWeight.SemiBold, look.accent))
                Spacer(Modifier.height(4.dp))
                Text("Play your Replay", style = type(25.sp, FontWeight.Bold), maxLines = 2)
            }
            Row(
                Modifier.clip(CircleShape).background(Color.White).padding(start = 12.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(ImageVector.vectorResource(AppIcons.PlayArrow), null, tint = look.bottom, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("Play", style = type(14.sp, FontWeight.SemiBold, look.bottom))
            }
        }
    }
}

/** Three of the story's pages, small and fanned: the top artist and top song behind, the cover wall in front. */
@Composable
private fun StoryDeck(s: ReplaySummary, modifier: Modifier) {
    val artist = s.topArtists.firstOrNull()
    val song = s.topSongs.firstOrNull()
    val walls = (s.topSongs.map { it.thumbnailUrl } + s.topAlbums.map { it.thumbnailUrl }).filterNotNull().distinct()
    val artistLook = paletteFor(com.opentune.ui.theme.rememberArtworkSeed(artist?.thumbnailUrl), 160.0)
    val songLook = paletteFor(com.opentune.ui.theme.rememberArtworkSeed(song?.thumbnailUrl), 235.0)
    val introLook = paletteFor(null, 300.0)
    Box(modifier.size(width = 150.dp, height = 140.dp), contentAlignment = Alignment.Center) {
        MiniPage(artistLook, Modifier.offset(x = (-34).dp, y = 4.dp).rotate(-11f)) {
            if (artist != null) ArtTile(artist.thumbnailUrl.artworkAt(CARD_ART_PX), artist.title, Modifier.size(40.dp), CircleShape)
        }
        MiniPage(songLook, Modifier.offset(x = 34.dp, y = 4.dp).rotate(11f)) {
            if (song != null) ArtTile(song.thumbnailUrl.artworkAt(CARD_ART_PX), song.title, Modifier.size(42.dp).shadow(6.dp, RoundedCornerShape(5.dp)), RoundedCornerShape(5.dp))
        }
        MiniPage(introLook, Modifier) {
            // A little turned grid of covers, as the story opens.
            Column(Modifier.rotate(-13f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (row in 0 until 3) Row(Modifier.offset(x = (row * 7 - 7).dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (col in 0 until 3) {
                        val url = walls.getOrNull((row * 3 + col) % walls.size.coerceAtLeast(1))
                        ArtTile(url?.artworkAt(CARD_ART_PX), "", Modifier.size(20.dp), RoundedCornerShape(3.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun MiniPage(look: Palette, modifier: Modifier, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(11.dp)
    Box(
        modifier.size(width = 70.dp, height = 124.dp).shadow(14.dp, shape).clip(shape).background(look.bottom).wash(look)
            .border(1.dp, Color.White.copy(alpha = 0.14f), shape),
        contentAlignment = Alignment.Center,
    ) {
        Row(Modifier.align(Alignment.TopCenter).padding(top = 7.dp, start = 7.dp, end = 7.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            repeat(4) { i -> Box(Modifier.weight(1f).height(2.dp).clip(CircleShape).background(Color.White.copy(alpha = if (i == 0) 0.9f else 0.3f))) }
        }
        content()
    }
}

/** No listening in this period: a few friendly words, and the way to all of it when there's some. */
@Composable
private fun EmptyReplay(look: Palette, canWiden: Boolean, onWiden: () -> Unit, modifier: Modifier) {
    Column(
        modifier.fillMaxWidth().clip(AppShapes.extraLarge).background(look.bottom).wash(look.glow, look.top, look.bottom).padding(24.dp),
    ) {
        Box(Modifier.size(56.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
            Icon(ImageVector.vectorResource(AppIcons.BarChart), null, tint = Color.White, modifier = Modifier.size(28.dp))
        }
        Spacer(Modifier.height(18.dp))
        Text("Nothing to replay yet", style = type(24.sp, FontWeight.Bold))
        Spacer(Modifier.height(6.dp))
        Text(
            "Listen for a while and your top songs, artists and albums show up here.",
            style = type(15.sp, FontWeight.Normal, Color.White.copy(alpha = 0.75f)).copy(lineHeight = 21.sp),
        )
        if (canWiden) {
            Spacer(Modifier.height(18.dp))
            Text(
                "See all time",
                style = type(14.sp, FontWeight.SemiBold, look.bottom),
                modifier = Modifier.clip(CircleShape).background(Color.White).clickable(role = Role.Button, onClick = onWiden)
                    .padding(horizontal = 16.dp, vertical = 9.dp),
            )
        }
    }
}

/** A section's name, large, with a quiet line at its right. */
@Composable
private fun Section(title: String, line: String?) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 30.dp, bottom = 10.dp), verticalAlignment = Alignment.Bottom) {
        Text(title, style = type(23.sp, FontWeight.Bold, MaterialTheme.colorScheme.onSurface), modifier = Modifier.weight(1f), maxLines = 1)
        if (line != null) Text(line, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

/** How a song's listening compares with the first's: a thin rounded bar. */
@Composable
private fun ShareBar(fraction: Float, ink: Color, modifier: Modifier) {
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)
    Canvas(modifier.height(4.dp)) {
        val r = CornerRadius(size.height / 2f)
        drawRoundRect(track, cornerRadius = r)
        drawRoundRect(ink, size = Size(size.width * fraction.coerceIn(0.06f, 1f), size.height), cornerRadius = r)
    }
}

@Composable
private fun MoreButton(text: String, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.clip(CircleShape).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 18.dp, vertical = 10.dp),
        )
    }
}

/** A top artist: their photo, round, with the rank on it, and their name and minutes under it. */
@Composable
private fun ArtistTile(index: Int, a: TopEntry, ink: Color, onClick: (() -> Unit)?) {
    Column(
        Modifier.width(112.dp).clip(AppShapes.medium).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box {
            ArtTile(a.thumbnailUrl.artworkAt(CARD_ART_PX), a.title, Modifier.size(104.dp), CircleShape)
            Rank(index, ink, Modifier.align(Alignment.BottomStart))
        }
        Spacer(Modifier.height(8.dp))
        Text(a.title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(Tr.f("{0} min", "%,d".format(minutes(a.listenedMs))), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

/** A top album: its cover with the rank on it, its name, artist and minutes under it. */
@Composable
private fun AlbumTile(index: Int, a: TopEntry, ink: Color, onClick: (() -> Unit)?) {
    Column(Modifier.width(144.dp).clip(AppShapes.medium).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(vertical = 4.dp)) {
        Box {
            ArtTile(a.thumbnailUrl.artworkAt(CARD_ART_PX), a.title, Modifier.size(144.dp), AppShapes.medium)
            Rank(index, ink, Modifier.align(Alignment.BottomStart).padding(6.dp))
        }
        Spacer(Modifier.height(8.dp))
        Text(a.title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            listOf(a.subtitle, Tr.f("{0} min", "%,d".format(minutes(a.listenedMs)))).filter { it.isNotBlank() }.joinToString(" · "),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

/** The rank, on a small disc in the page's colour: the first in the accent. */
@Composable
private fun Rank(index: Int, ink: Color, modifier: Modifier) {
    val first = index == 0
    Box(
        modifier.size(28.dp).clip(CircleShape).background(if (first) ink else MaterialTheme.colorScheme.surfaceContainerHighest)
            .border(2.dp, MaterialTheme.colorScheme.background, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "${index + 1}",
            style = type(13.sp, FontWeight.Bold, if (first) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onSurface),
        )
    }
}

/** A chart in a card: its name and what stands out at the top, then the bars, the busiest in full colour. */
@Composable
internal fun ChartCard(title: String, caption: String, values: List<Long>, labels: List<String>, labelEvery: Int, ink: Color, still: Boolean) {
    val top = values.maxOrNull()?.takeIf { it > 0 } ?: 1L
    val peak = values.indexOf(values.maxOrNull())
    val grow = remember { Animatable(if (still) 1f else 0f) }
    LaunchedEffect(values) { if (still) grow.snapTo(1f) else { grow.snapTo(0f); grow.animateTo(1f, tween(900, easing = Ease)) } }
    val empty = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    Column(
        Modifier.fillMaxWidth().clip(AppShapes.large).background(MaterialTheme.colorScheme.surfaceContainer).padding(18.dp)
            .animateContentSize(),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            Text(caption, style = type(15.sp, FontWeight.SemiBold, ink), maxLines = 1)
        }
        Spacer(Modifier.height(14.dp))
        Canvas(Modifier.fillMaxWidth().height(92.dp)) {
            val gap = (if (values.size > 12) 3.dp else 10.dp).toPx()
            val bw = (size.width - gap * (values.size - 1)) / values.size
            val r = minOf(bw / 2f, 5.dp.toPx())
            values.forEachIndexed { i, v ->
                val f = v.toFloat() / top
                val h = maxOf(size.height * f * grow.value, r * 2)
                val color = when {
                    v <= 0 -> empty
                    i == peak -> ink
                    else -> ink.copy(alpha = 0.28f + 0.42f * f)
                }
                drawRoundRect(color, Offset(i * (bw + gap), size.height - h), Size(bw, h), CornerRadius(r))
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (values.size > 12) 3.dp else 10.dp)) {
            labels.forEach { label ->
                Text(label, Modifier.weight(labelEvery.toFloat()), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false)
            }
        }
    }
}

/** One fact in a small card: what it is, the figure, and a quiet line under it. */
@Composable
private fun Fact(label: String, value: String, line: String, modifier: Modifier) {
    Column(modifier.clip(AppShapes.large).background(MaterialTheme.colorScheme.surfaceContainer).padding(18.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        Spacer(Modifier.height(6.dp))
        Text(value, style = type(22.sp, FontWeight.Bold, MaterialTheme.colorScheme.onSurface), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}
