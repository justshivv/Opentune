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
import com.materialkolor.PaletteStyle
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.PaletteStyleOption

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
 * The palette for the Material look: colour in every container. The calm default (Tonal) is
 * swapped for Vibrant, so cards, chips and the dock's pill carry real colour; any other style the
 * person picked is kept, as it already says how colourful they want it.
 */
internal fun expressivePalette(chosen: PaletteStyleOption): PaletteStyle = when (chosen) {
    PaletteStyleOption.TonalSpot -> PaletteStyle.Vibrant
    else -> chosen.toPaletteStyle()
}

/**
 * The [index]th of a rotating set of tonal containers (primary, secondary, tertiary), each with
 * the colour drawn on it, for rows of playful cards in the Material look.
 */
@Composable
@ReadOnlyComposable
fun tonalContainer(index: Int): Pair<Color, Color> {
    val c = MaterialTheme.colorScheme
    return when (Math.floorMod(index, 3)) {
        0 -> c.primaryContainer to c.onPrimaryContainer
        1 -> c.tertiaryContainer to c.onTertiaryContainer
        else -> c.secondaryContainer to c.onSecondaryContainer
    }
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
