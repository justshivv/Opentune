package com.opentune.ui.wrapped

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import com.opentune.ui.components.Haptics
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import com.materialkolor.hct.Hct
import com.opentune.ui.components.markPath
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text

/*
 * The pieces Wrapped, the Replay story and the Replay page share, so the three read as
 * one family: the wash behind a page, the name row and page bars at its top, the round
 * buttons, and pictures that fall back to a coloured monogram rather than a grey box.
 */

/** The page's wash: dark at the foot, its colour at the head, with a soft light up and to the right. */
internal fun Modifier.wash(top: Color, glow: Color, bottom: Color): Modifier = drawBehind {
    drawRect(Brush.verticalGradient(0f to top, 0.55f to lerp(top, bottom, 0.55f), 1f to bottom))
    drawRect(Brush.radialGradient(listOf(glow.copy(alpha = 0.75f), glow.copy(alpha = 0f)), Offset(size.width * 0.78f, size.height * 0.3f), size.width * 0.95f))
    drawRect(Brush.radialGradient(listOf(glow.copy(alpha = 0.35f), glow.copy(alpha = 0f)), Offset(size.width * 0.1f, size.height * 0.82f), size.width * 0.8f))
}

internal fun Modifier.wash(look: Palette): Modifier = wash(look.top, look.glow, look.bottom)

/** "Wrapped 26" or "Replay · This week" at the left, the NepTune mark and name at the right. */
@Composable
internal fun NameRow(label: String, modifier: Modifier = Modifier, size: TextUnit = 14.sp) {
    val k = size.value / 14f
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = type(size, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        val mark = remember { markPath() }
        Canvas(Modifier.size(width = 20.dp * k, height = 15.dp * k)) {
            // The mark's own box in the icon's 108-unit square: 27.8 to 80.3 across, 34.9 to 73.1 down.
            val m = this.size.height / (73.1f - 34.9f)
            translate(-27.8f * m, -34.9f * m) { scale(m, m, Offset.Zero) { drawPath(mark, Color.White) } }
        }
        Spacer(Modifier.width(6.dp * k))
        Text("NepTune", style = type(size, FontWeight.SemiBold))
    }
}

/** The page bars: one per page, those gone by full, this one filling as it runs. */
@Composable
internal fun StoryBar(count: Int, index: Int, progress: () -> Float, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(4.dp)) {
        repeat(count) { i ->
            Box(
                Modifier.weight(1f).height(3.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.28f))
                    .drawWithContent {
                        val f = when {
                            i < index -> 1f
                            i == index -> progress()
                            else -> 0f
                        }
                        if (f > 0f) drawRect(Color.White, size = Size(size.width * f, size.height))
                    },
            )
        }
    }
}

/** The story's round button with no ground of its own: Close, at the top right. */
@Composable
internal fun StoryClose(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(40.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .semantics { role = Role.Button; contentDescription = "Close" },
        contentAlignment = Alignment.Center,
    ) { Icon(ImageVector.vectorResource(AppIcons.Close), null, tint = Color.White, modifier = Modifier.size(24.dp)) }
}

/** The story's share button, at the bottom right of every page. */
@Composable
internal fun StoryShareButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.16f))
            .clickable(onClick = onClick)
            .semantics { role = Role.Button; contentDescription = "Share this page" },
        contentAlignment = Alignment.Center,
    ) { Icon(ImageVector.vectorResource(AppIcons.IosShare), null, tint = Color.White, modifier = Modifier.size(22.dp)) }
}

/**
 * A cover or photo; until it's there, or where there's none, a tile in a colour of the
 * name's own with its first letter, never a grey box with a note in it.
 */
@Composable
internal fun ArtTile(url: String?, name: String, modifier: Modifier, shape: Shape) {
    var loaded by remember(url) { mutableStateOf(false) }
    Box(modifier.clip(shape)) {
        if (!loaded) Monogram(name, Modifier.matchParentSize())
        if (url != null) {
            AsyncImage(
                model = url,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
                onState = { loaded = it is AsyncImagePainter.State.Success },
            )
        }
    }
}

/** The two colours of [name]'s monogram tile: always the same pair for the same name. */
internal fun monogramColors(name: String): Pair<Color, Color> {
    val hue = ((name.trim().lowercase().hashCode() % 360) + 360) % 360
    return Color(Hct.from(hue.toDouble(), 46.0, 58.0).toInt()) to Color(Hct.from((hue + 40) % 360.0, 40.0, 26.0).toInt())
}

/** A tile in [name]'s colours with its first letter large in the middle. */
@Composable
internal fun Monogram(name: String, modifier: Modifier) {
    val (light, deep) = remember(name) { monogramColors(name) }
    BoxWithConstraints(
        modifier.drawBehind {
            drawRect(Brush.linearGradient(listOf(light, deep), Offset.Zero, Offset(size.width, size.height)))
            drawRect(Brush.radialGradient(listOf(Color.White.copy(alpha = 0.22f), Color.Transparent), Offset(size.width * 0.28f, size.height * 0.22f), size.maxDimension * 0.7f))
        },
        contentAlignment = Alignment.Center,
    ) {
        val letter = name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: ""
        val side: Dp = minOf(maxWidth, maxHeight)
        val fontSize = with(LocalDensity.current) { (side * 0.44f).toSp() }
        if (letter.isNotEmpty()) Text(letter, style = type(fontSize, FontWeight.SemiBold, Color.White.copy(alpha = 0.92f)), maxLines = 1)
    }
}

// ---- The one layout both stories use ----------------------------------------

/**
 * How the story is being shown: [still] with less motion (finished at once, no feels),
 * [held] while a finger's down (the clocks stand still), [feel] to play a page's haptics
 * (none in the shared picture, previews and tests), and [sharing] when the page is being
 * laid out as the shared picture, without the buttons that only work on screen.
 */
internal class StoryMode(
    val still: Boolean = false,
    val held: () -> Boolean = { false },
    val feel: ((Haptics.Cue) -> Unit)? = null,
    val sharing: Boolean = false,
    /** The page has shown what it was keeping back (the song played most), so its music can come in. */
    val onReveal: () -> Unit = {},
    /** Which of the page's moments is up (the top artist page's names from #3 to #1), so its music can follow. */
    val onStage: (Int) -> Unit = {},
)

internal val LocalStoryMode = compositionLocalOf { StoryMode() }

/**
 * How large a page's words, rows and gaps are set for the room it has, measured against a
 * 350dp-wide, 640dp-tall column: under 1 on a small phone, over on a tall one or a tablet.
 * Width rules (a word can't be wider than the page); a tall page gets a little more as well,
 * since it has the room to give.
 */
internal fun storyScale(width: Dp, height: Dp, wide: Boolean = false): Float {
    if (wide) return minOf(height / 380.dp, width / 2 / 350.dp).coerceIn(0.8f, 1.3f)
    val byWidth = width / 350.dp
    val byHeight = height / 640.dp
    return minOf(byWidth * (1f + 0.25f * (byHeight / byWidth - 1f).coerceIn(0f, 1f)), byHeight).coerceIn(0.8f, 1.35f)
}

/** The room a page has, and the scale [k] its words and rows are set at. */
internal class Room(val width: Dp, val height: Dp) {
    val k = storyScale(width, height)
}

/**
 * The page laid out for its whole height, as both stories lay theirs: the [heading] at the
 * top, the [hero] in all the room left between it and the [foot], sizing itself to that room,
 * and the [foot] (the figures and lists that back the hero up) anchored at the bottom.
 */
@Composable
internal fun StoryLayout(
    modifier: Modifier = Modifier,
    heading: @Composable ColumnScope.(Room) -> Unit,
    foot: @Composable ColumnScope.(Room) -> Unit = {},
    hero: @Composable BoxWithConstraintsScope.(Room) -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val room = Room(maxWidth, maxHeight)
        Column(Modifier.fillMaxSize()) {
            heading(room)
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(vertical = 14.dp * room.k), contentAlignment = Alignment.Center) {
                hero(room)
            }
            foot(room)
        }
    }
}

/** The text's size to fill [maxWidth] (and [maxHeight]), measured at 100sp, between [floor] and [cap]. */
@Composable
internal fun fitted(text: String, weight: FontWeight, maxWidth: Dp, maxHeight: Dp = Dp.Infinity, cap: TextUnit, floor: Float = 24f): TextUnit {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val at100 = remember(text, density, weight) { measurer.measure(text, type(100.sp, weight), maxLines = 1, softWrap = false).size }
    return with(density) {
        val byWidth = maxWidth.toPx() * 0.97f / at100.width.coerceAtLeast(1)
        val byHeight = if (maxHeight == Dp.Infinity) Float.MAX_VALUE else maxHeight.toPx() / at100.height.coerceAtLeast(1)
        (100f * minOf(byWidth, byHeight)).coerceIn(floor, cap.value.coerceAtLeast(floor)).sp
    }
}

/** Figures side by side, counting up as [count] goes 0 to 1, parted by hairlines. */
@Composable
internal fun Figures(items: List<Pair<Long, String>>, k: Float, count: Float, modifier: Modifier = Modifier, accent: Color? = null, unit: String = "") {
    Row(modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
        items.forEachIndexed { i, (value, label) ->
            if (i > 0) Box(Modifier.width(1.dp).fillMaxHeight().padding(vertical = 4.dp).background(Color.White.copy(alpha = 0.16f)))
            Column(Modifier.weight(1f).padding(start = if (i == 0) 0.dp else 14.dp * k)) {
                Text("%,d".format((value * count).toLong()) + unit, style = type(30.sp * k, FontWeight.Bold, if (i == 0 && accent != null) accent else Color.White), maxLines = 1)
                Text(label, style = type(14.sp * k, FontWeight.Medium, Soft), maxLines = 1)
            }
        }
    }
}

// ---- The shared picture ------------------------------------------------------

/** The shared picture: a phone story's size, 9:16, the same on every phone. */
internal const val SHARE_WIDTH = 1080
internal const val SHARE_HEIGHT = 1920

/** The shared picture is laid out as a 412dp-wide phone, at full scale and the standard font size, whatever this one is. */
internal val ShareDensity = Density(SHARE_WIDTH / 412f, fontScale = 1f)

/**
 * [content] laid out as the shared picture, [SHARE_WIDTH] by [SHARE_HEIGHT], and recorded
 * into [layer] without being drawn: the page, finished, on its own wash to every edge, the
 * name row and NepTune mark at the top, and nothing kept clear for the bars and buttons
 * that aren't on it. The content is told it's [StoryMode.sharing], so it leaves its
 * buttons out, and it plays no feels.
 */
@Composable
internal fun StorySharePicture(look: Palette, label: String, layer: GraphicsLayer, content: @Composable BoxScope.() -> Unit) {
    CompositionLocalProvider(LocalDensity provides ShareDensity, LocalStoryMode provides StoryMode(still = true, sharing = true)) {
        Box(Modifier.size(0.dp).wrapContentSize(Alignment.TopStart, unbounded = true)) {
            Column(
                with(ShareDensity) { Modifier.requiredSize(SHARE_WIDTH.toDp(), SHARE_HEIGHT.toDp()) }
                    .clearAndSetSemantics { }
                    .drawWithContent { layer.record { this@drawWithContent.drawContent() } }
                    .background(look.bottom)
                    .wash(look)
                    .padding(start = 24.dp, end = 24.dp, top = 30.dp, bottom = 28.dp),
            ) {
                NameRow(label, size = 15.sp)
                Spacer(Modifier.height(18.dp))
                Box(Modifier.weight(1f).fillMaxWidth(), content = content)
            }
        }
    }
}

/** A colour that reads on the app's light or dark page: [look]'s accent, darkened for a light one. */
internal fun inkFor(look: Palette, dark: Boolean): Color {
    if (dark) return look.accent
    val h = Hct.fromInt(look.accent.toArgb())
    return Color(Hct.from(h.hue, h.chroma.coerceAtLeast(40.0), 38.0).toInt())
}
