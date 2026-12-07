package com.opentune.ui.library

import com.opentune.ui.theme.AppShapes

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.opentune.data.model.ROW_ART_PX
import com.opentune.data.model.artworkAt
import com.opentune.data.settings.AppSettings
import com.opentune.i18n.Tr
import com.opentune.ui.components.Artwork
import com.opentune.ui.components.pressable
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text

/** One of Library's shortcuts: what it shows and where a tap on it leads. */
internal class LibraryShortcut(
    val icon: ImageVector,
    val title: String,
    val subtitle: String,
    val onClick: () -> Unit,
)

/** The shortcuts block, for tests to find. */
internal const val LIBRARY_SHORTCUTS_TAG = "library-shortcuts"

/** "1 song", "2 songs". */
internal fun songCount(n: Int): String = if (n == 1) Tr.t("1 song") else Tr.f("{0} songs", n)

/** "1 show", "2 shows". */
internal fun showCount(n: Int): String = if (n == 1) Tr.t("1 show") else Tr.f("{0} shows", n)

/** Liked Music's own colours, as on its cover: a violet that warms to pink. */
private val LIKED_VIOLET = Color(0xFF8C6AF0)
private val LIKED_PINK = Color(0xFFF95AAE)

private val GAP = 8.dp
private val LEAD_HEIGHT = 112.dp
private val LEAD_HEIGHT_WIDE = 76.dp
private val TILE_HEIGHT = 60.dp
private val LEAD_SHAPE: androidx.compose.foundation.shape.CornerBasedShape
    @androidx.compose.runtime.Composable @androidx.compose.runtime.ReadOnlyComposable get() = com.opentune.ui.theme.AppShapes.large
private val TILE_SHAPE: androidx.compose.foundation.shape.CornerBasedShape
    @androidx.compose.runtime.Composable @androidx.compose.runtime.ReadOnlyComposable get() = com.opentune.ui.theme.AppShapes.medium

/**
 * The top of Library: Liked Music and Downloads first, larger, each with the covers of
 * the songs last added to it; under them the rest, quieter, on the page's own surface
 * with the theme's accent on their icons. The rest are spread over even rows, as many
 * across as fit (two on a phone), and a row left short shares its width between the
 * tiles in it, so whichever of them are shown, none is left on its own beside a gap.
 */
@Composable
internal fun LibraryShortcuts(
    liked: LibraryShortcut,
    likedCovers: List<String>,
    downloads: LibraryShortcut,
    downloadCovers: List<String>,
    others: List<LibraryShortcut>,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.testTag(LIBRARY_SHORTCUTS_TAG)) {
        val wide = maxWidth >= 600.dp
        val most = if (!wide) 2 else com.opentune.ui.gridColumns(maxWidth.value, minCellDp = 200f, spacingDp = GAP.value)
        Column(verticalArrangement = Arrangement.spacedBy(GAP)) {
            Row(horizontalArrangement = Arrangement.spacedBy(GAP)) {
                LeadTile(
                    liked, likedCovers, Modifier.weight(1f), wide,
                    badge = Brush.linearGradient(listOf(LIKED_VIOLET, LIKED_PINK)), onBadge = Color.White, wash = LIKED_VIOLET, tone = 0,
                )
                val accent = MaterialTheme.colorScheme.primary
                LeadTile(
                    downloads, downloadCovers, Modifier.weight(1f), wide,
                    badge = Brush.linearGradient(listOf(accent, accent)), onBadge = MaterialTheme.colorScheme.onPrimary, wash = accent, tone = 1,
                )
            }
            evenRows(others.size, most).fold(0) { start, count ->
                Row(horizontalArrangement = Arrangement.spacedBy(GAP)) {
                    for (i in start until start + count) QuietTile(others[i], Modifier.weight(1f))
                }
                start + count
            }
        }
    }
}

/**
 * How many tiles go in each row for [n] tiles at up to [most] across: as few rows as
 * that allows, filled as evenly as they can be, the fuller rows first.
 */
internal fun evenRows(n: Int, most: Int): List<Int> {
    if (n <= 0) return emptyList()
    val rows = (n + most - 1) / most
    val across = (n + rows - 1) / rows
    return List(rows) { r -> minOf(across, n - r * across) }.filter { it > 0 }
}

/** A tap on a tile: the app's press, which settles to a plain tap when motion is reduced. */
@Composable
private fun Modifier.tap(onClick: () -> Unit): Modifier {
    val still = AppSettings.ui.collectAsState().value.reduceAnimation
    return semantics { role = Role.Button }.then(if (still) Modifier.clickable(onClick = onClick) else Modifier.pressable(onClick, 0.97f))
}

/**
 * Liked Music or Downloads (and on the Podcasts tab, the podcast library and Audiobooks):
 * its mark, the covers last added, its name and how many songs.
 * On a phone the name sits under the mark; [wide], where the tile is long and low, beside it.
 */
@Composable
internal fun LeadTile(
    item: LibraryShortcut,
    covers: List<String>,
    modifier: Modifier,
    wide: Boolean,
    badge: Brush,
    onBadge: Color,
    wash: Color,
    /** In the Material look, which coloured container fills the tile (see tonalContainer). */
    tone: Int = 0,
) {
    // The Material look: the whole tile one of the tonal containers, its mark and words in that
    // container's ink, as Material 3 Expressive's colourful cards are.
    val card = if (com.opentune.ui.theme.expressiveLook()) com.opentune.ui.theme.tonalContainer(tone) else null
    val surface = card?.first ?: MaterialTheme.colorScheme.surfaceContainer
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val tile = modifier
        .height(if (wide) LEAD_HEIGHT_WIDE else LEAD_HEIGHT)
        .tap(item.onClick)
        .clip(LEAD_SHAPE)
        .background(surface)
        // The tile's own colour, faint, from its top corner.
        .then(if (card != null) Modifier else Modifier.background(Brush.linearGradient(listOf(wash.copy(alpha = if (dark) 0.2f else 0.14f), wash.copy(alpha = 0f)))))
        .padding(14.dp)
    val mark = @Composable {
        Box(Modifier.size(40.dp).clip(if (card != null) androidx.compose.foundation.shape.CircleShape else AppShapes.small)
            .then(if (card != null) Modifier.background(card.second) else Modifier.background(badge)), Alignment.Center) {
            Icon(item.icon, null, Modifier.size(22.dp), tint = card?.first ?: onBadge)
        }
    }
    val words = @Composable {
        Text(item.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = card?.second ?: Color.Unspecified)
        Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = card?.second?.copy(alpha = 0.78f) ?: MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    if (wide) {
        Row(tile, verticalAlignment = Alignment.CenterVertically) {
            mark()
            Column(Modifier.weight(1f).padding(start = 14.dp, end = 12.dp)) { words() }
            CoverFan(covers, surface, size = 40.dp)
        }
    } else {
        Column(tile) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                mark()
                Spacer(Modifier.weight(1f))
                CoverFan(covers, surface)
            }
            Spacer(Modifier.weight(1f))
            words()
        }
    }
}

/** Up to three covers overlapping, the newest in front, each ringed in the tile's colour so they read apart. */
@Composable
internal fun CoverFan(covers: List<String>, ring: Color, size: Dp = 30.dp) {
    val shown = covers.take(3)
    if (shown.isEmpty()) return
    Row(horizontalArrangement = Arrangement.spacedBy(-(size * 0.4f))) {
        shown.reversed().forEach { url ->
            Artwork(
                url.artworkAt(ROW_ART_PX),
                Modifier.size(size).border(1.5.dp, ring, RoundedCornerShape(size / 4)),
                shape = RoundedCornerShape(size / 4),
            )
        }
    }
}

/** One of the other shortcuts: its icon on a small chip of the accent, its name and a short line. */
@Composable
private fun QuietTile(item: LibraryShortcut, modifier: Modifier) {
    // In the Material look a plain card with its icon on a round chip of the secondary container.
    val card = if (com.opentune.ui.theme.expressiveLook()) com.opentune.ui.theme.expressiveCard() else null
    val chip = if (card != null) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
    val accent = if (card != null) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.primary
    Row(
        modifier
            .height(TILE_HEIGHT)
            .tap(item.onClick)
            .clip(TILE_SHAPE)
            .background(card?.first ?: MaterialTheme.colorScheme.surfaceContainer)
            .padding(start = 12.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(32.dp).clip(if (card != null) androidx.compose.foundation.shape.CircleShape else AppShapes.small).background(chip), Alignment.Center) {
            Icon(item.icon, null, Modifier.size(18.dp), tint = accent)
        }
        Column(Modifier.padding(start = 10.dp)) {
            Text(item.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = card?.second ?: Color.Unspecified)
            Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = card?.second?.copy(alpha = 0.78f) ?: MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
