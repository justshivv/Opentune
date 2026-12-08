package com.opentune.ui.theme

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.opentune.data.settings.AppSettings
import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.toArgb
import com.materialkolor.hct.Hct

/*
 * The Material look, drawn the Material 3 Expressive way: springy motion, rounder shapes, colour
 * carried in the containers, and Expressive's own components where the platform has them. Every
 * piece here is the app's usual look unless Settings › Appearance › Material look is on.
 */

/** Whether the Material look is on: Material 3 Expressive shapes, colour and motion. */
@Composable
fun expressiveLook(): Boolean = AppSettings.ui.collectAsState().value.materialLook

/** The app's own corner scale: soft, but never bubbly. The shapes everywhere unless the Material look is on. */
val ClassicShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

/**
 * Material 3 Expressive's rounder corner scale, a step or two up from [ClassicShapes] at every
 * size, with its three new steps (large increased, extra large increased, extra extra large).
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
val ExpressiveShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(16.dp),
    medium = RoundedCornerShape(22.dp),
    large = RoundedCornerShape(30.dp),
    extraLarge = RoundedCornerShape(40.dp),
    largeIncreased = RoundedCornerShape(34.dp),
    extraLargeIncreased = RoundedCornerShape(48.dp),
    extraExtraLarge = RoundedCornerShape(56.dp),
)

/** The shapes [AppShapes] hands out; [OpenTuneTheme] and [PlayerTheme] provide [ExpressiveShapes] in the Material look. */
val LocalAppShapes = staticCompositionLocalOf { ClassicShapes }

/**
 * The app's corner scale where it's drawn: [ClassicShapes], or [ExpressiveShapes] in the Material
 * look. Read like a constant at every call site (`AppShapes.medium`), so the whole app rounds up
 * with the look without each place having to ask. Where a shape must stay fixed outside
 * composition (a top-level constant), [ClassicShapes] is used instead.
 */
val AppShapes: Shapes
    @Composable @ReadOnlyComposable get() = LocalAppShapes.current

/** The shapes for a theme: Expressive's in the Material look, the app's own otherwise. */
internal fun shapesFor(expressive: Boolean): Shapes = if (expressive) ExpressiveShapes else ClassicShapes

/**
 * Expressive's springy motion in the Material look; Material's standard motion otherwise. Made
 * once each: a theme that fades its colours composes every frame, and a new scheme object each
 * time would have everything reading the motion compose again with it.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun motionFor(expressive: Boolean): MotionScheme = if (expressive) ExpressiveMotion else StandardMotion

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private val ExpressiveMotion: MotionScheme = MotionScheme.expressive()

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private val StandardMotion: MotionScheme = MotionScheme.standard()

/**
 * A coloured container and the colour drawn on it, for the few cards in the Material look that
 * lead a page: the first in the primary container, the second in the tertiary, any after in the
 * secondary. Rows of like cards take [expressiveCard] instead, so colour stays where it means
 * something and a page doesn't turn into a checkerboard.
 */
@Composable
@ReadOnlyComposable
fun tonalContainer(index: Int): Pair<Color, Color> {
    val c = MaterialTheme.colorScheme
    return when (index) {
        0 -> c.primaryContainer to c.onPrimaryContainer
        1 -> c.tertiaryContainer to c.onTertiaryContainer
        else -> c.secondaryContainer to c.onSecondaryContainer
    }
}

/**
 * The Material look's colours, from [seed]'s hue alone:
 *  - surfaces of near-neutral graphite with only a trace of the hue. Material's own schemes tint
 *    every surface, which a warm wallpaper turns brown and a green one khaki;
 *  - a clear primary (more saturated than Material's pastel one) and calmer containers;
 *  - a tertiary a sixth of the wheel round, turned the other way when it would land on the
 *    oranges and yellows that go brown in a dark container.
 * [base] gives what isn't hue-based (error colours, the fixed roles).
 */
internal fun expressiveScheme(base: ColorScheme, seed: Color, dark: Boolean): ColorScheme {
    val hue = Hct.fromInt(seed.toArgb()).hue
    fun c(h: Double, chroma: Double, tone: Double) = Color(Hct.from(h, chroma, tone).toInt())
    fun n(tone: Double) = c(hue, NEUTRAL_CHROMA, tone)
    fun v(tone: Double) = c(hue, NEUTRAL_VARIANT_CHROMA, tone)
    val third = ((hue + 60) % 360).let { if (it in 45.0..115.0) (hue + 300) % 360 else it }
    // Accent, its text, container, its text: light tones on dark, dark on light.
    val (accent, onAccent, box, onBox) = if (dark) listOf(80.0, 20.0, 30.0, 90.0) else listOf(40.0, 100.0, 90.0, 10.0)
    return base.copy(
        primary = c(hue, PRIMARY_CHROMA, accent), onPrimary = c(hue, PRIMARY_CHROMA, onAccent),
        primaryContainer = c(hue, CONTAINER_CHROMA, box), onPrimaryContainer = c(hue, CONTAINER_CHROMA, onBox),
        inversePrimary = c(hue, PRIMARY_CHROMA, if (dark) 40.0 else 80.0),
        secondary = c(hue, SECONDARY_CHROMA, accent), onSecondary = c(hue, SECONDARY_CHROMA, onAccent),
        secondaryContainer = c(hue, SECONDARY_CHROMA, box), onSecondaryContainer = c(hue, SECONDARY_CHROMA, onBox),
        tertiary = c(third, TERTIARY_CHROMA, accent), onTertiary = c(third, TERTIARY_CHROMA, onAccent),
        tertiaryContainer = c(third, CONTAINER_CHROMA, box), onTertiaryContainer = c(third, CONTAINER_CHROMA, onBox),
        background = n(if (dark) 6.0 else 98.0), onBackground = n(if (dark) 92.0 else 10.0),
        surface = n(if (dark) 6.0 else 98.0), onSurface = n(if (dark) 92.0 else 10.0),
        surfaceDim = n(if (dark) 6.0 else 87.0), surfaceBright = n(if (dark) 24.0 else 98.0),
        surfaceContainerLowest = n(if (dark) 3.0 else 100.0), surfaceContainerLow = n(if (dark) 9.0 else 96.0),
        surfaceContainer = n(if (dark) 12.0 else 94.0), surfaceContainerHigh = n(if (dark) 16.0 else 92.0),
        surfaceContainerHighest = n(if (dark) 21.0 else 89.0),
        surfaceVariant = v(if (dark) 28.0 else 90.0), onSurfaceVariant = v(if (dark) 78.0 else 30.0),
        outline = v(if (dark) 58.0 else 50.0), outlineVariant = v(if (dark) 30.0 else 80.0),
        inverseSurface = n(if (dark) 92.0 else 20.0), inverseOnSurface = n(if (dark) 18.0 else 95.0),
        surfaceTint = c(hue, PRIMARY_CHROMA, accent), scrim = Color.Black,
    )
}

/** How much of the seed's hue the Material look's surfaces carry: under half of Material's usual. */
private const val NEUTRAL_CHROMA = 2.5
private const val NEUTRAL_VARIANT_CHROMA = 5.0
private const val PRIMARY_CHROMA = 60.0
private const val SECONDARY_CHROMA = 18.0
private const val TERTIARY_CHROMA = 48.0
private const val CONTAINER_CHROMA = 36.0

/** A plain card in the Material look, and the colour drawn on it: for rows of like cards (mixes, playlists). */
@Composable
@ReadOnlyComposable
fun expressiveCard(): Pair<Color, Color> {
    val c = MaterialTheme.colorScheme
    return c.surfaceContainer to c.onSurface
}

/**
 * A page or section loading. In the Material look, Expressive's loading indicator: a shape that
 * morphs from one rounded polygon to the next as it turns. Otherwise the usual circular spinner.
 * Not for tiny spinners inside buttons and rows, which stay circular.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppLoading(modifier: Modifier = Modifier, color: Color = Color.Unspecified) {
    if (expressiveLook()) {
        LoadingIndicator(
            modifier.size(56.dp),
            color = if (color == Color.Unspecified) MaterialTheme.colorScheme.primary else color,
        )
    } else if (color == Color.Unspecified) {
        CircularProgressIndicator(modifier)
    } else {
        CircularProgressIndicator(modifier, color = color)
    }
}
