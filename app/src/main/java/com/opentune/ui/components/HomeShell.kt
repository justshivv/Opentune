package com.opentune.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.ZeroCornerSize
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import com.opentune.ui.theme.AppShapes
import com.opentune.ui.theme.Text
import com.opentune.ui.theme.tr

/*
 * Home's shape before Home exists, in the geometry the real screen lands
 * in: every padding, size, spacing and text style below is the real
 * section's own, so the opening's dive reveals a composed page and the
 * lift to the real page moves nothing that was already known.
 *
 * What is known before the first frame is drawn as itself: the greeting
 * and the account's first name in their real styles, the section titles
 * the configuration names, the dock's labels. What is not known yet — a
 * song's title, a card's name — is a block in the theme's own colours,
 * sized by the words themselves when the saved Home has them (the text
 * is measured, never shown) and by a plain fraction of the line when it
 * does not. The sections and their order come from the settings and the
 * configuration as they stand when the opening starts, passed in by the
 * caller: this file reads no state and collects no flow. Its one
 * motion is a single loading wave masked inside the placeholder
 * elements themselves (see [shellWaveMask]): one shared phase in
 * the shell's own coordinates, read only while drawing, so it
 * recomposes nothing, never crosses the page between elements,
 * and every block brightens in the same pass instead of each
 * placeholder running a wave of its own. The caller
 * turns it on only while the shell is actually on screen after the
 * opening has landed, so it never competes with the reveal, and it
 * stays off in Lite mode and under reduced animation.
 */

/** The switches and titles Home's top is made of, as they stand at the opening. */
internal data class HomeShellConfig(
    val poster: Boolean,
    val materialLook: Boolean,
    val streaks: Boolean,
    val speedDial: Boolean,
    val daylist: Boolean,
    val quickPicks: Boolean,
    val mixes: Boolean,
    val recommendations: Boolean,
    val liteMode: Boolean,
    val podcasts: Boolean,
    val speedDialTitle: String,
    val quickPicksTitle: String,
    val mixesTitle: String,
    /** The dock's tabs wear icons alone, as the setting stands. */
    val hideDockLabels: Boolean = false,
)

/** One section of the shell, in the order Home shows it. Null words are words not known yet. */
internal sealed interface HomeShellSection

/** The streak pills under the greeting; only how many there are is kept. */
internal data class ShellStreaks(val pills: Int) : HomeShellSection

/** Speed dial: [tiles] picks on the first page, [pages] pages of dots under them. */
internal data class ShellSpeedDial(
    val title: String,
    val strapline: String?,
    val tiles: Int,
    val pages: Int,
    /** Which of the first page's tiles are artists, drawn round inside their square. */
    val artistTiles: Set<Int> = emptySet(),
) : HomeShellSection

/** The daylist card; its title and song count when they are known. */
internal data class ShellDaylist(val title: String?, val songs: Int?) : HomeShellSection

/** Quick picks: the rows of the first page, each row's title and subtitle when known. */
internal data class ShellQuickPicks(
    val title: String,
    val rows: List<Pair<String?, String?>>,
) : HomeShellSection

/** One card of a shelf; an artist's cover and words are round and centred. */
internal data class ShellCard(val title: String?, val subtitle: String?, val artist: Boolean = false)

/** A shelf of cards under its header. */
internal data class ShellCards(
    val title: String?,
    val subtitle: String?,
    val cards: List<ShellCard>,
    /** The header carries a round button at its end (the community shelf's dismiss). */
    val action: Boolean = false,
) : HomeShellSection

/** A shelf of wide video cards under its header. */
internal data class ShellVideos(
    val title: String?,
    val subtitle: String?,
    val cards: List<Pair<String?, String?>>,
) : HomeShellSection

/** Today's mixes under their own header; only how many cards show is kept. */
internal data class ShellMixes(val title: String, val line: String, val cards: Int) : HomeShellSection

/**
 * The sections the configuration alone can name, before any saved Home is
 * read: the switched-on sections in Home's order, at their usual sizes.
 * Speed dial is taken as full (three pages of nine, the first page
 * shown), the streaks as two pills and the daylist as present — each is
 * a guess about the account's own rows, which nothing before the first
 * frame can know; the saved Home replaces the shelves it does know.
 */
internal fun homeShellSections(config: HomeShellConfig, firstName: String?): List<HomeShellSection> = buildList {
    if (config.streaks) add(ShellStreaks(pills = 2))
    if (config.speedDial) add(
        ShellSpeedDial(
            title = config.speedDialTitle,
            strapline = firstName,
            tiles = 9,
            pages = 3,
        ),
    )
    if (config.mixes && config.daylist) add(ShellDaylist(title = null, songs = null))
    if (config.quickPicks) add(
        ShellQuickPicks(config.quickPicksTitle, List(4) { null to null }),
    )
    if (config.recommendations) repeat(2) {
        add(
            ShellCards(
                title = null,
                subtitle = null,
                cards = List(4) { ShellCard(title = null, subtitle = null) },
            ),
        )
    }
}

/**
 * The whole shell: the greeting header, the sections, the tab pill and
 * the dock, each where the real one stands. [dockTabs] are the dock's
 * labels in order, [selectedTab] the open one (Home, at the opening);
 * Search stands beside the dock as its own circle, as it does in the app.
 */
@Composable
internal fun OpeningHomeShell(
    greeting: String,
    firstName: String?,
    config: HomeShellConfig,
    sections: List<HomeShellSection>,
    dockTabs: List<String>,
    selectedTab: Int = 0,
    modifier: Modifier = Modifier,
    wave: Boolean = false,
) {
    val block = MaterialTheme.colorScheme.surfaceContainerHighest
    val waveState = rememberShellWave(wave && !config.liteMode)
    // Proof, counted not logged: one composition on the configuration's
    // shape, at most one more when the saved Home lands (see OpeningTrace).
    SideEffect { com.opentune.data.OpeningTrace.noteShell(sections.size) }
    // The shell stands on the background without the app's Surface under
    // it, so it provides the content colour that Surface would: the real
    // sections' titles name no colour and inherit it, and the shell's
    // copies of those titles must inherit the same ink, not the default
    // black that vanishes on a dark field.
    CompositionLocalProvider(
        LocalShellWave provides waveState,
        LocalContentColor provides MaterialTheme.colorScheme.onBackground,
    ) {
        Box(
            modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .clipToBounds()
                .onSizeChanged { waveState?.diagonal = (it.width + it.height).toFloat() }
                // Nothing here is content: keep it out of accessibility.
                .clearAndSetSemantics {},
        ) {
            // Home's list, measured at its full height and clipped to the
            // screen: a column squeezed into the window would shrink the
            // last sections instead of letting them run under the dock.
            Column(
                Modifier
                    .fillMaxWidth()
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(
                            constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity),
                        )
                        layout(constraints.maxWidth, constraints.maxHeight) {
                            placeable.place(0, 0)
                        }
                    },
            ) {
                ShellHeader(greeting, firstName, config.poster)
                HomeShellSections(sections, config)
            }
            ShellTabPill(
                block,
                Modifier
                    .align(Alignment.TopEnd)
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .padding(top = 8.dp, end = 16.dp),
            )
            ShellDock(
                block,
                dockTabs,
                selectedTab,
                config.hideDockLabels,
                Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(bottom = 12.dp),
            )
        }
    }
}

/** The sections alone, for the bones Home itself holds while the opening does. */
@Composable
internal fun HomeShellSections(sections: List<HomeShellSection>, config: HomeShellConfig) {
    val block = MaterialTheme.colorScheme.surfaceContainerHighest
    // Same ink as the shell above, wherever these bones stand: titles
    // that name no colour inherit the background's content colour.
    CompositionLocalProvider(
        LocalContentColor provides MaterialTheme.colorScheme.onBackground,
    ) {
        Column(Modifier.fillMaxWidth().clearAndSetSemantics {}) {
            sections.forEach { section ->
                when (section) {
                    is ShellStreaks -> StreaksBlock(block, section)
                    is ShellSpeedDial -> SpeedDialBlock(block, section)
                    is ShellDaylist -> DaylistBlock(block, section)
                    is ShellQuickPicks -> QuickPicksBlock(block, section, config.poster)
                    is ShellCards -> CardsBlock(block, section, config.poster)
                    is ShellVideos -> VideosBlock(block, section, config.poster)
                    is ShellMixes -> MixesBlock(block, section, config.materialLook)
                }
            }
        }
    }
}

/**
 * Home's header: the greeting over the name, the tab pill's room kept
 * beside the pair. The words are the real words in the real styles, so
 * this row is not an approximation of the header; it is the header.
 */
@Composable
private fun ShellHeader(greeting: String, firstName: String?, poster: Boolean) {
    Column(
        Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars)
            .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                if (poster) {
                    if (firstName != null) PosterCaps(
                        tr(greeting),
                        style = MaterialTheme.typography.labelLarge,
                        textAlign = TextAlign.Start,
                    )
                    Text(
                        firstName ?: tr(greeting),
                        style = MaterialTheme.typography.displaySmall.copy(
                            fontWeight = FontWeight.Black,
                            letterSpacing = (-0.5).sp,
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = if (firstName != null) 6.dp else 0.dp),
                    )
                } else if (firstName != null) {
                    Text(
                        tr(greeting),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        firstName,
                        style = MaterialTheme.typography.displaySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                } else {
                    Text(tr(greeting), style = MaterialTheme.typography.displaySmall, maxLines = 2)
                }
            }
            // The pill's room in the header, as the real header keeps it:
            // the recogniser's 48 and the account's 44, 2 of inset a side.
            Spacer(Modifier.size(tabPillWidth(buttons = 1), 48.dp))
        }
    }
}

/**
 * The glass pill at the top right, where the shell draws it over the
 * pages: the recogniser's button and the account, in a 48-tall pill.
 * The glass itself is not sampled here; the pill stands in the theme's
 * container colour, as every block does.
 */
@Composable
private fun ShellTabPill(block: Color, modifier: Modifier = Modifier) {
    Row(
        modifier
            .height(48.dp)
            .clip(CircleShape)
            .background(block)
            .shellWaveMask()
            .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            ShellBlock(
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f),
                Modifier.size(24.dp),
                CircleShape,
                wave = false,
            )
        }
        Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
            // The account's photo, or the cog where there is none: either
            // way the mark the button carries is 36 round, or a 24 glyph.
            ShellBlock(
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f),
                Modifier.size(36.dp),
                CircleShape,
                wave = false,
            )
        }
    }
}

/** The streak pills: a row of small capsules under the greeting. */
@Composable
private fun StreaksBlock(block: Color, section: ShellStreaks) {
    // The widths the two usual pills take; a third runs off the edge,
    // as the real row scrolls.
    val widths = listOf(86.dp, 118.dp, 132.dp)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        repeat(section.pills.coerceIn(1, 3)) { i ->
            Row(
                Modifier
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .shellWaveMask()
                    .padding(start = 10.dp, end = 14.dp, top = 7.dp, bottom = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ShellBlock(
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.35f),
                    Modifier.size(18.dp),
                    CircleShape,
                    wave = false,
                )
                Spacer(Modifier.width(6.dp))
                LineBlock(
                    block,
                    text = null,
                    style = MaterialTheme.typography.labelLarge,
                    width = widths[i],
                    wave = false,
                )
            }
        }
    }
}

/**
 * Speed dial: the account's photo and name over the title, three tiles
 * to a row, the pages' dots under them. The tiles are the page's width
 * less the sides and gaps, divided by three, exactly as the real grid
 * divides it.
 */
@Composable
private fun SpeedDialBlock(block: Color, section: ShellSpeedDial) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ShellBlock(block, Modifier.size(48.dp), CircleShape)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                if (!section.strapline.isNullOrBlank()) {
                    Text(
                        tr(section.strapline).uppercase(),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    tr(section.title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            ShellBlock(
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f),
                Modifier.size(28.dp),
                CircleShape,
            )
        }
        BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            val tile = (maxWidth - 16.dp * 2 - 8.dp * 2) / 3
            val shown = section.tiles.coerceIn(1, 9)
            Column(
                Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (row in 0 until (shown + 2) / 3) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (column in 0 until 3) {
                            val index = row * 3 + column
                            if (index < shown) {
                                SpeedDialTileBlock(block, tile, index in section.artistTiles)
                            } else {
                                Spacer(Modifier.size(tile))
                            }
                        }
                    }
                }
            }
        }
        if (section.pages > 1) {
            Row(
                Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.Center,
            ) {
                repeat(section.pages) { i ->
                    Box(
                        Modifier.padding(horizontal = 3.dp).size(8.dp).clip(CircleShape)
                            .background(
                                MaterialTheme.colorScheme.onSurface.copy(
                                    alpha = if (i == 0) 0.9f else 0.3f,
                                ),
                            )
                            .shellWaveMask(),
                    )
                }
            }
        }
    }
}

/** One speed-dial tile: the cover edge to edge, its name over the foot. */
@Composable
private fun SpeedDialTileBlock(block: Color, tile: Dp, artist: Boolean) {
    Box(
        Modifier.size(tile).clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .shellWaveMask(),
    ) {
        if (artist) {
            // An artist's photo stands round inside the square, most of
            // its width, a little down from the top.
            ShellBlock(
                block,
                Modifier
                    .fillMaxSize(0.86f)
                    .align(Alignment.TopCenter)
                    .padding(top = 8.dp)
                    .aspectRatio(1f),
                CircleShape,
                wave = false,
            )
        } else {
            Box(Modifier.fillMaxSize().background(block).shellWaveMask())
        }
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    0.45f to Color.Transparent,
                    1f to Color.Black.copy(alpha = 0.8f),
                ),
            ),
        )
        LineBlock(
            Color.White.copy(alpha = 0.35f),
            text = null,
            style = MaterialTheme.typography.labelLarge,
            fraction = 0.72f,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 10.dp, end = 6.dp, bottom = 8.dp),
            wave = false,
        )
    }
}

/** The daylist card: its name and Play beside its covers, in one wide card. */
@Composable
private fun DaylistBlock(block: Color, section: ShellDaylist) {
    Box(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)
            .clip(AppShapes.extraLarge)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .shellWaveMask(),
    ) {
        Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "YOUR DAYLIST",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    letterSpacing = 1.sp,
                )
                if (section.title != null) {
                    Text(
                        section.title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                } else {
                    // The name is two lines of titleLarge more often than
                    // one; the card's height follows the words either way.
                    Column(Modifier.padding(top = 4.dp)) {
                        LineBlock(block, null, MaterialTheme.typography.titleLarge, fraction = 0.92f, wave = false, joinBelow = true)
                        LineBlock(block, null, MaterialTheme.typography.titleLarge, fraction = 0.64f, wave = false, joinAbove = true)
                    }
                }
                if (section.songs != null) {
                    Text(
                        com.opentune.i18n.Tr.f(
                            "{0} songs · changes through the day",
                            section.songs,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                } else {
                    LineBlock(
                        block,
                        null,
                        MaterialTheme.typography.bodySmall,
                        fraction = 0.78f,
                        modifier = Modifier.padding(top = 4.dp),
                        wave = false,
                    )
                }
                Row(
                    Modifier.padding(top = 14.dp).clip(CircleShape).background(block)
                        .shellWaveMask()
                        .padding(start = 12.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ShellBlock(
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f),
                        Modifier.size(20.dp),
                        CircleShape,
                        wave = false,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "Play",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Spacer(Modifier.width(14.dp))
            ShellBlock(block, Modifier.size(112.dp), AppShapes.medium, wave = false)
        }
    }
}

/**
 * Quick picks: the header, then four rows of 64 in a page that leaves
 * the next column's covers peeking at the edge. Each row is the song
 * row's own geometry: 52 of cover, the title and subtitle, the menu.
 */
@Composable
private fun QuickPicksBlock(block: Color, section: ShellQuickPicks, poster: Boolean) {
    Column {
        ShellSectionHeader(
            title = section.title,
            subtitle = null,
            poster = poster,
            rule = false,
            action = true,
        )
        Box(Modifier.fillMaxWidth().height(64.dp * 4).padding(end = 40.dp)) {
            Column(Modifier.fillMaxWidth()) {
                val rows = section.rows.take(4)
                repeat(4) { i ->
                    val row = rows.getOrNull(i)
                    SongRowBlock(block, row?.first, row?.second, poster)
                }
            }
        }
    }
}

/** One song row at 64 tall, as quick picks lays it out. */
@Composable
private fun SongRowBlock(block: Color, title: String?, subtitle: String?, poster: Boolean) {
    val hairline = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.09f)
    Row(
        Modifier
            .fillMaxWidth()
            .height(64.dp)
            .then(
                if (poster) Modifier.drawBehind {
                    val y = size.height - 0.5.dp.toPx()
                    drawLine(
                        hairline,
                        Offset(82.dp.toPx(), y),
                        Offset(size.width - 16.dp.toPx(), y),
                        1.dp.toPx(),
                    )
                } else Modifier,
            )
            .padding(
                start = 16.dp,
                end = 4.dp,
                top = if (poster) 10.dp else 6.dp,
                bottom = if (poster) 10.dp else 6.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // In the Poster layout the row's own padding leaves the cover
        // 44 of the 64 to stand in, and the real cover is cut to it.
        ShellBlock(
            block,
            Modifier.size(width = 52.dp, height = if (poster) 44.dp else 52.dp),
            MaterialTheme.shapes.small,
        )
        Column(Modifier.weight(1f)) {
            LineBlock(
                block,
                title,
                if (poster) MaterialTheme.typography.titleMedium
                else MaterialTheme.typography.bodyLarge,
                fraction = 0.74f,
            )
            LineBlock(block, subtitle, MaterialTheme.typography.bodyMedium, fraction = 0.52f)
        }
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            ShellBlock(
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f),
                Modifier.size(24.dp),
                CircleShape,
            )
        }
    }
}

/**
 * A section's header in the real header's geometry: the strapline over
 * the title, or the Poster layout's hairline and spaced capitals. The
 * title and strapline are the real words when they are known; an
 * unknown title stands as a block where its line will be, and an
 * unknown strapline is left out rather than guessed into the height.
 */
@Composable
private fun ShellSectionHeader(
    title: String?,
    subtitle: String?,
    poster: Boolean,
    rule: Boolean = true,
    action: Boolean = false,
) {
    val block = MaterialTheme.colorScheme.surfaceContainerHighest
    if (poster) {
        Column(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 26.dp, bottom = 10.dp),
        ) {
            if (rule) HorizontalDivider(
                Modifier.padding(end = 4.dp, bottom = 14.dp),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    if (title != null) {
                        PosterCaps(
                            tr(title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Start,
                        )
                    } else {
                        LineBlock(block, null, MaterialTheme.typography.titleSmall, fraction = 0.46f)
                    }
                    if (!subtitle.isNullOrBlank()) Text(
                        tr(subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (action) HeaderActionBlock()
            }
        }
        return
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            if (!subtitle.isNullOrBlank()) {
                Text(
                    tr(subtitle).uppercase(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (title != null) {
                Text(
                    tr(title),
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                LineBlock(block, null, MaterialTheme.typography.titleLarge, fraction = 0.52f)
            }
        }
        if (action) HeaderActionBlock()
    }
}

/** A header's round button: 48 of room, its 22 glyph in the middle. */
@Composable
private fun HeaderActionBlock() {
    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
        ShellBlock(
            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f),
            Modifier.size(22.dp),
            CircleShape,
        )
    }
}

/** A shelf of cards: the header, then the row at its own insets. */
@Composable
private fun CardsBlock(block: Color, section: ShellCards, poster: Boolean) {
    Column {
        ShellSectionHeader(section.title, section.subtitle, poster, action = section.action)
        LazyRow(
            contentPadding = PaddingValues(horizontal = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            userScrollEnabled = false,
        ) {
            items(section.cards) { card -> ItemCardBlock(block, card, poster) }
        }
    }
}

/**
 * One shelf card: 156 wide, its content inset 6, the square cover
 * (round for an artist, resting on its shadow in the Poster layout),
 * the title over the subtitle.
 */
@Composable
private fun ItemCardBlock(block: Color, card: ShellCard, poster: Boolean) {
    val frame = if (card.artist) CircleShape
    else if (poster) AppShapes.medium
    else MaterialTheme.shapes.medium
    Column(Modifier.width(156.dp).padding(6.dp)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .then(
                    if (poster) Modifier.shadow(
                        10.dp,
                        frame,
                        ambientColor = Color.Black.copy(alpha = 0.3f),
                        spotColor = Color.Black.copy(alpha = 0.3f),
                    ) else Modifier,
                )
                .clip(frame)
                .background(block)
                .shellWaveMask(),
        )
        Spacer(Modifier.height(if (poster) 10.dp else 8.dp))
        LineBlock(
            block,
            card.title,
            if (poster) MaterialTheme.typography.titleMedium
            else MaterialTheme.typography.titleSmall,
            fraction = 0.82f,
            maxLines = 2,
            centred = card.artist,
        )
        if (card.subtitle == null || card.subtitle.isNotBlank()) {
            LineBlock(
                block,
                card.subtitle,
                MaterialTheme.typography.bodySmall,
                fraction = 0.58f,
                centred = card.artist,
            )
        }
    }
}

/** A shelf of music videos: wide 16:9 cards, their words over the top. */
@Composable
private fun VideosBlock(block: Color, section: ShellVideos, poster: Boolean) {
    Column {
        ShellSectionHeader(section.title, section.subtitle, poster)
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            userScrollEnabled = false,
        ) {
            items(section.cards) { (title, subtitle) ->
                Box(
                    Modifier.width(300.dp).aspectRatio(16f / 9f)
                        .clip(MaterialTheme.shapes.medium)
                        .background(block)
                        .shellWaveMask(),
                ) {
                    Box(
                        Modifier.fillMaxWidth().fillMaxHeight(0.72f).background(
                            Brush.verticalGradient(
                                0f to Color.Black.copy(alpha = 0.7f),
                                0.45f to Color.Black.copy(alpha = 0.32f),
                                1f to Color.Transparent,
                            ),
                        ),
                    )
                    Column(
                        Modifier.align(Alignment.TopStart)
                            .padding(horizontal = 14.dp, vertical = 12.dp)
                            .fillMaxWidth(0.86f),
                    ) {
                        LineBlock(
                            Color.White.copy(alpha = 0.35f),
                            title,
                            MaterialTheme.typography.titleSmall,
                            fraction = 0.8f,
                            maxLines = 2,
                            wave = false,
                        )
                        if (subtitle == null || subtitle.isNotBlank()) {
                            LineBlock(
                                Color.White.copy(alpha = 0.28f),
                                subtitle,
                                MaterialTheme.typography.bodySmall,
                                fraction = 0.5f,
                                wave = false,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Today's mixes: their own header over a row of four-cover cards. */
@Composable
private fun MixesBlock(block: Color, section: ShellMixes, materialLook: Boolean) {
    Column(Modifier.padding(top = 18.dp)) {
        Text(
            tr(section.title),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        Text(
            tr(section.line),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            userScrollEnabled = false,
        ) {
            items(section.cards) { MixCardBlock(block, materialLook) }
        }
    }
}

/** One mix card: its covers with the name over the foot, the artists under it. */
@Composable
private fun MixCardBlock(block: Color, materialLook: Boolean) {
    val shape = if (materialLook) AppShapes.medium else AppShapes.large
    val art = if (materialLook) 140.dp else 156.dp
    Column(
        Modifier.width(156.dp)
            .clip(if (materialLook) AppShapes.large else AppShapes.small)
            .then(
                if (materialLook) Modifier.background(
                    MaterialTheme.colorScheme.surfaceContainerHigh,
                ) else Modifier,
            )
            .then(if (materialLook) Modifier.padding(8.dp) else Modifier),
    ) {
        Box(Modifier.size(art).clip(shape).background(block).shellWaveMask()) {
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        0.45f to Color.Transparent,
                        1f to Color.Black.copy(alpha = 0.78f),
                    ),
                ),
            )
            Box(
                Modifier.align(Alignment.BottomStart)
                    .padding(start = 12.dp, bottom = 12.dp)
                    .size(width = 28.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
            )
            LineBlock(
                Color.White.copy(alpha = 0.35f),
                null,
                MaterialTheme.typography.titleMedium,
                fraction = 0.7f,
                modifier = Modifier.align(Alignment.BottomStart)
                    .padding(start = 12.dp, end = 12.dp, bottom = 22.dp),
                wave = false,
            )
        }
        Column(Modifier.padding(top = 6.dp, start = 4.dp, end = 4.dp, bottom = 6.dp)) {
            LineBlock(block, null, MaterialTheme.typography.bodySmall, fraction = 0.88f, joinBelow = true)
            LineBlock(block, null, MaterialTheme.typography.bodySmall, fraction = 0.6f, joinAbove = true)
        }
    }
}

/**
 * The dock and Search beside it, where the app's chrome stands: 12 in
 * from the sides, 64 tall, the dock taking what Search's circle and
 * the 10 between them leave. Each tab's slot is the dock's width less
 * its 6 of inset a side, divided by the tabs; the open tab's lens
 * fills its slot inside that inset, its icon and name in the dock's
 * own ink: the open tab full-strength, the rest and Search muted alike.
 */
@Composable
private fun ShellDock(
    block: Color,
    tabs: List<String>,
    selectedTab: Int,
    hideLabels: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val roomy = tabs.size <= 3
    Row(
        modifier.fillMaxWidth().padding(horizontal = 12.dp).height(64.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(percent = 50))
                .background(block)
                .shellWaveMask()
                .border(
                    1.dp,
                    Brush.verticalGradient(
                        listOf(
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f),
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0f),
                        ),
                    ),
                    RoundedCornerShape(percent = 50),
                )
                .padding(6.dp),
        ) {
            tabs.forEachIndexed { i, label ->
                val selected = i == selectedTab
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    if (selected) {
                        Box(
                            Modifier.fillMaxSize().clip(RoundedCornerShape(percent = 50))
                                .background(
                                    Brush.verticalGradient(
                                        listOf(
                                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f),
                                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f),
                                        ),
                                    ),
                                )
                                .border(
                                    1.dp,
                                    Brush.verticalGradient(
                                        listOf(
                                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.28f),
                                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.04f),
                                        ),
                                    ),
                                    RoundedCornerShape(percent = 50),
                                ),
                        )
                    }
                    Column(
                        Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        ShellBlock(
                            if (selected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
                            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                            Modifier.size(
                                (if (roomy) 22.dp else 20.dp) *
                                        (if (selected) 1.06f else 1f) *
                                        (if (hideLabels) 1.04f else 1f)
                            ),
                            CircleShape,
                            wave = false,
                        )
                        if (!hideLabels) {
                            Text(
                                tr(label),
                                style = if (roomy) MaterialTheme.typography.labelMedium
                                else MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = if (selected) MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.width(10.dp))
        Box(
            Modifier.size(64.dp).clip(CircleShape).background(block).shellWaveMask(),
            contentAlignment = Alignment.Center,
        ) {
            // Search's glyph stands the same size as the tabs' in the
            // real dock, so its circle is a tab's circle, hidden names
            // and all.
            ShellBlock(
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                Modifier.size((if (roomy) 22.dp else 20.dp) * (if (hideLabels) 1.04f else 1f)),
                CircleShape,
                wave = false,
            )
        }
    }
}

/**
 * A line of words as a block. When the words are known they are
 * measured in their real style, unseen, so the block takes the line's
 * exact width and height, wraps and all; when they are not, the block
 * takes [fraction] of the room at the style's own line height.
 */
@Composable
private fun LineBlock(
    color: Color,
    text: String?,
    style: TextStyle,
    fraction: Float = 0.7f,
    maxLines: Int = 1,
    centred: Boolean = false,
    width: Dp? = null,
    modifier: Modifier = Modifier,
    wave: Boolean = true,
    joinAbove: Boolean = false,
    joinBelow: Boolean = false,
) {
    // Lines that touch are one piece, not two capsules stacked: the
    // corners on the seam go square so the pair's silhouette is a
    // single stepped block, rounded only where it meets the card.
    // The upper line keeps its exposed bottom-end corner, where the
    // narrower line below steps in.
    val corner = (MaterialTheme.shapes.extraSmall as? RoundedCornerShape)?.topStart
    val shape = if (corner == null || (!joinAbove && !joinBelow)) {
        MaterialTheme.shapes.extraSmall
    } else {
        RoundedCornerShape(
            topStart = if (joinAbove) ZeroCornerSize else corner,
            topEnd = if (joinAbove) ZeroCornerSize else corner,
            bottomEnd = corner,
            bottomStart = if (joinBelow) ZeroCornerSize else corner,
        )
    }
    if (text != null) {
        Box(modifier.fillMaxWidth(), contentAlignment = if (centred) Alignment.Center else Alignment.CenterStart) {
            Text(
                text,
                style = style,
                color = Color.Transparent,
                maxLines = maxLines,
                overflow = TextOverflow.Ellipsis,
                textAlign = if (centred) TextAlign.Center else TextAlign.Start,
                modifier = Modifier.clip(shape).background(color).then(if (wave) Modifier.shellWaveMask() else Modifier),
            )
        }
        return
    }
    val density = LocalDensity.current
    val lineHeight = with(density) {
        val height = if (style.lineHeight.isSpecified) style.lineHeight
        else style.fontSize * 1.25f
        height.toDp()
    }
    Box(
        if (width != null) modifier else modifier.fillMaxWidth(),
        contentAlignment = if (centred) Alignment.Center else Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .then(if (width != null) Modifier.width(width) else Modifier.fillMaxWidth(fraction))
                .height(lineHeight)
                .clip(shape)
                .background(color)
                .then(if (wave) Modifier.shellWaveMask() else Modifier),
        )
    }
}

@Composable
private fun ShellBlock(
    color: Color,
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.small,
    wave: Boolean = true,
) {
    Box(modifier.clip(shape).background(color).then(if (wave) Modifier.shellWaveMask() else Modifier))
}

/**
 * The shell's one loading wave, masked inside the placeholder
 * elements: a single soft band of light travelling diagonally in
 * the shell's own coordinates, drawn only where a placeholder
 * element stands — never over the page between elements, and
 * never over the real words, which sit above their containers.
 *
 * One shared phase for the whole shell, so it is one wave, not a
 * wave per element; each element clips the same band to its own
 * shape. Draw-only by construction: the phase is read only in
 * each element's draw pass, so a frame recomposes nothing, and
 * an element the band is not crossing draws nothing at all — the
 * frame's work is the few elements under the band, each painting
 * one gradient rectangle the size of itself. The phase is read
 * off the frame's own timestamp against the wave's start, never
 * accumulated frame by frame, so the band keeps wall-clock time:
 * a busy main thread (the app mounting under the shell) can drop
 * frames, but the frames that do present show the band where it
 * should be, at full speed, instead of a capped delta slowing it
 * to a crawl exactly while the mount is heaviest. It starts
 * already entering the shell, because the shell may lift
 * within one crossing. The shader is built once
 * and slid by its own matrix, so a frame allocates nothing. Off
 * in Lite mode and reduced animation at the caller, and gone
 * with the shell itself when the real page lifts it.
 */
private class ShellWave(crest: Color, alpha: Float) {
    var phase by mutableFloatStateOf(WAVE_START_PHASE)

    /** The shell's width + height, set by its root; 0 until laid out. */
    var diagonal = 0f
    val paint = ShellWavePaint(crest, alpha)
}

/** The running wave, or null where the shell stands still. */
private val LocalShellWave = compositionLocalOf<ShellWave?> { null }

/** Starts the one wave while [running], and hands it to the elements. */
@Composable
private fun rememberShellWave(running: Boolean): ShellWave? {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val crest = if (dark) Color.White else Color.Black
    val alpha = if (dark) WAVE_ALPHA_DARK else WAVE_ALPHA_LIGHT
    val wave = remember(crest, alpha) { ShellWave(crest, alpha) }
    LaunchedEffect(wave, running) {
        if (!running) return@LaunchedEffect
        // Anchored to the first frame, offset by wherever the phase
        // already stands, so a restart continues instead of jumping
        // back to the start. Every later frame derives its phase
        // from its own timestamp: dropped frames cost smoothness,
        // never speed.
        var start = -1L
        while (true) {
            withFrameNanos { frame ->
                if (start < 0L) {
                    start = frame -
                            ((wave.phase - WAVE_START_PHASE) * WAVE_PERIOD_NANOS).toLong()
                }
                wave.phase =
                    (WAVE_START_PHASE + (frame - start).toFloat() / WAVE_PERIOD_NANOS) % 1f
            }
        }
    }
    return if (running) wave else null
}

/**
 * Masks the one wave inside this element: appended after the
 * element's clip and background, so the band paints over its
 * surface and nowhere else, aligned to the shell by the
 * element's own place in it.
 */
@Composable
private fun Modifier.shellWaveMask(): Modifier {
    val wave = LocalShellWave.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    if (wave == null) return this
    return this
        .onGloballyPositioned { origin = it.positionInRoot() }
        .drawBehind {
            val diagonal = wave.diagonal
            if (diagonal <= 0f) return@drawBehind
            // The crest travels the shell's diagonal (x + y),
            // entering just before the first corner and leaving
            // just past the last. Reading the phase here, in the
            // draw pass, is what keeps the wave out of composition.
            val band = diagonal * WAVE_BAND_SHARE
            val reach = band * 0.7071f
            val crestAt = diagonal * (-0.1f + 1.2f * wave.phase)
            // An element the band is not crossing draws nothing:
            // the frame's work stays the elements under the band.
            val near = origin.x + origin.y
            val far = near + size.width + size.height
            if (far < crestAt - reach || near > crestAt + reach) return@drawBehind
            val offset = (crestAt - reach) / 2f
            wave.paint.draw(this, offset - origin.x, offset - origin.y, band)
        }
}

/** The wave's paint: one gradient shader, repositioned per frame, never rebuilt. */
private class ShellWavePaint(crest: Color, alpha: Float) {
    private val paint = android.graphics.Paint().apply { isDither = true }
    private val matrix = android.graphics.Matrix()
    private val clear = android.graphics.Color.TRANSPARENT
    private val peak = android.graphics.Color.argb(
        (alpha * 255).toInt(),
        (crest.red * 255).toInt(),
        (crest.green * 255).toInt(),
        (crest.blue * 255).toInt(),
    )
    private val shoulder = android.graphics.Color.argb(
        (alpha * 0.45f * 255).toInt(),
        (crest.red * 255).toInt(),
        (crest.green * 255).toInt(),
        (crest.blue * 255).toInt(),
    )
    private var shader: android.graphics.LinearGradient? = null
    private var shaderBand = 0f

    fun draw(scope: androidx.compose.ui.graphics.drawscope.DrawScope, offsetX: Float, offsetY: Float, band: Float) {
        if (shader == null || shaderBand != band) {
            shaderBand = band
            // Along the diagonal, so the band's edges run across it,
            // with a held crest instead of a single bright line.
            val reach = band * 0.7071f
            shader = android.graphics.LinearGradient(
                0f, 0f, reach, reach,
                intArrayOf(clear, shoulder, peak, shoulder, clear),
                floatArrayOf(0f, 0.32f, 0.5f, 0.68f, 1f),
                android.graphics.Shader.TileMode.CLAMP,
            )
            paint.shader = shader
        }
        matrix.setTranslate(offsetX, offsetY)
        shader?.setLocalMatrix(matrix)
        scope.drawContext.canvas.nativeCanvas.drawRect(
            0f, 0f, scope.size.width, scope.size.height, paint,
        )
    }
}

/** One full crossing of the wave. */
private const val WAVE_PERIOD_NANOS = 1_150_000_000f

/** The band starts already entering, so it is seen within a short shell life. */
private const val WAVE_START_PHASE = 0.1f

/** The band's width as a share of the shell's diagonal. */
private const val WAVE_BAND_SHARE = 0.3f

/** The crest's strength per theme: clearly seen inside the blocks. */
private const val WAVE_ALPHA_LIGHT = 0.13f
private const val WAVE_ALPHA_DARK = 0.18f
