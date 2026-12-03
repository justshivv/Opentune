package com.opentune.ui.wrapped

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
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

/** A colour that reads on the app's light or dark page: [look]'s accent, darkened for a light one. */
internal fun inkFor(look: Palette, dark: Boolean): Color {
    if (dark) return look.accent
    val h = Hct.fromInt(look.accent.toArgb())
    return Color(Hct.from(h.hue, h.chroma.coerceAtLeast(40.0), 38.0).toInt())
}
