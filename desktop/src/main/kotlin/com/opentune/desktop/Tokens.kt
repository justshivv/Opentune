package com.opentune.desktop

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/*
 * The desktop's design tokens, in one place: one type scale, the inks and fills every surface
 * draws with, the corner radii, and how long things take to move. Everything on screen is meant
 * to be made of these; the older names (PageType, WebType, ChromeInk, PageInk, WebInk) now only
 * hand them on.
 */

/**
 * The type scale, each step with its own weight, tracking and line height, in the theme's
 * family (Outfit unless Serif or Monospace is chosen) and never lighter than the weight
 * Settings asks text to have at least. Large titles are tight and a little lighter than bold;
 * body text is 14 on 20, the quieter lines 13 and 12.
 */
internal object Type {
    /** A page's own title: Home's greeting, Settings, Library. */
    val largeTitle @Composable get() = style(30f, 36f, 650, -0.022f)
    /** A big heading inside a page: a dialog's question, an empty list's title. */
    val title1 @Composable get() = style(24f, 30f, 650, -0.016f)
    /** A section's heading: a shelf on Home, a group of results. */
    val title2 @Composable get() = style(20f, 26f, 600, -0.012f)
    /** A smaller heading: a card's title, a settings pane's group. */
    val title3 @Composable get() = style(17f, 22f, 600, -0.006f)
    /** An emphasised line: a row's name, a button's label. */
    val headline @Composable get() = style(14f, 19f, 600, -0.002f)
    /** Reading text: rows, fields, menus. */
    val body @Composable get() = style(14f, 20f, 400)
    /** Reading text a touch firmer, for the name in a two-line row. */
    val bodyEmph @Composable get() = style(14f, 20f, 500)
    /** The quieter second line: an artist, a setting's description. */
    val callout @Composable get() = style(13f, 18f, 400)
    val calloutEmph @Composable get() = style(13f, 18f, 600)
    /** Small labels: a sidebar group's name, a chip, the quality line. */
    val subhead @Composable get() = style(12f, 16f, 500, 0.004f)
    /** The smallest: times, counts, badges. */
    val caption @Composable get() = style(11f, 14f, 500, 0.01f)

    /** A hero's title, sized with the window: tight, as a large title is. */
    @Composable fun display(size: Float) = style(size, size * 1.12f, 650, -0.024f)

    /**
     * The step of the scale nearest [size] at [weight], for the older helpers that asked for a
     * size outright: so they land on the scale rather than beside it.
     */
    @Composable fun near(size: Int, weight: FontWeight = FontWeight.Normal): TextStyle {
        val strong = weight.weight >= 600
        val medium = weight.weight == 500
        return when {
            size <= 11 -> caption
            size == 12 -> subhead
            size == 13 -> if (strong) calloutEmph else callout
            size <= 15 -> if (strong) headline else if (medium) bodyEmph else body
            size <= 18 -> if (strong) title3 else custom(16f, 21f, if (medium) 500 else 400)
            size <= 21 -> title2
            size <= 26 -> title1
            else -> largeTitle
        }
    }

    /** [size] on [line] at [weight], for the few places drawn at a size of their own (lyrics, the player). */
    @Composable fun custom(size: Float, line: Float, weight: Int = 400, tracking: Float = 0f) = style(size, line, weight, tracking)

    @Composable
    private fun style(size: Float, line: Float, weight: Int, tracking: Float = 0f): TextStyle {
        val base = MaterialTheme.typography.bodyMedium
        val floor = base.fontWeight?.weight ?: 400
        return base.copy(
            fontSize = size.sp, lineHeight = line.sp, fontWeight = FontWeight(maxOf(weight, floor)),
            letterSpacing = if (tracking == 0f) 0.sp else tracking.em,
        )
    }
}

/**
 * The inks and fills, from the theme's own text colour, so light and dark both work: text in
 * three strengths, then fills from the faintest (a row under the pointer) to a control's rest
 * and hover, the hairline between rows, and the sidebar's chosen row. Secondary text keeps at
 * least 4.5:1 against the page in either theme.
 */
internal object Ink {
    private val on @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.onSurface
    private val dark @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.background.luminance() < 0.5f

    val primary @Composable @ReadOnlyComposable get() = on
    val secondary @Composable @ReadOnlyComposable get() = on.copy(alpha = if (dark) 0.62f else 0.66f)
    /** Placeholders, chevrons, glyphs that only point: not for words that must be read. */
    val tertiary @Composable @ReadOnlyComposable get() = on.copy(alpha = if (dark) 0.42f else 0.46f)

    /** Under the pointer: a row, a bare icon. */
    val hover @Composable @ReadOnlyComposable get() = on.copy(alpha = if (dark) 0.06f else 0.045f)
    /** A control at rest: a field, a quiet button, a segmented control's track. */
    val control @Composable @ReadOnlyComposable get() = on.copy(alpha = if (dark) 0.08f else 0.055f)
    /** A control under the pointer. */
    val controlHover @Composable @ReadOnlyComposable get() = on.copy(alpha = if (dark) 0.13f else 0.09f)
    /** The chosen row in the sidebar and the Settings list: a soft neutral pill. */
    val selected @Composable @ReadOnlyComposable get() = on.copy(alpha = if (dark) 0.11f else 0.075f)
    /** The hairline between rows, and where a panel meets the page. */
    val hairline @Composable @ReadOnlyComposable get() = on.copy(alpha = if (dark) 0.09f else 0.1f)
    /** A grouped section's card in Settings: barely there, so the hairlines do the work. */
    val group @Composable @ReadOnlyComposable get() = on.copy(alpha = if (dark) 0.045f else 0.028f)
    /** The rim round a raised surface: a menu, a dialog, a popover. */
    val rim @Composable @ReadOnlyComposable get() = on.copy(alpha = if (dark) 0.14f else 0.1f)
    /** The keyboard's focus ring. */
    val focus @Composable get() = keyColour().copy(alpha = 0.7f)
}

/** The accent made to read as text or a line on the page: lifted on dark, deepened on light, until it holds 4.5:1. */
internal fun readableKey(seed: Color, dark: Boolean): Color {
    var c = if (dark) lerp(seed, Color.White, 0.12f) else lerp(seed, Color.Black, 0.08f)
    // Light enough on #1C1C1E, dark enough on white; a light accent (the yellow) is deepened further.
    repeat(12) {
        val l = c.luminance()
        c = when {
            dark && l < 0.2f -> lerp(c, Color.White, 0.08f)
            !dark && l > 0.17f -> lerp(c, Color.Black, 0.08f)
            else -> return c
        }
    }
    return c
}

/** Corner radii: on a 2dp step, smaller than the web's, as a desktop's are. */
internal object Radius {
    /** Badges, a cover in a row. */
    val tiny = RoundedCornerShape(4.dp)
    /** Fields, small buttons, menu rows, artwork in rows. */
    val small = RoundedCornerShape(6.dp)
    /** Sidebar rows, list rows, artwork on cards. */
    val medium = RoundedCornerShape(8.dp)
    /** Grouped sections, panels' cards. */
    val large = RoundedCornerShape(12.dp)
    /** Dialogs, menus, large artwork. */
    val xlarge = RoundedCornerShape(14.dp)
}

/**
 * How long things take, and on what curve: quick and easing out, no bounce. Hovers 120ms, a
 * control changing 180ms, a page arriving 220ms. With smooth motion off, [spec] is a cut.
 */
internal object Timing {
    const val HOVER = 120
    const val CONTROL = 180
    const val PAGE = 220
    const val PANEL = 240

    /** Decelerating, as macOS moves things in: fast at first, settling without overshoot. */
    val EaseOut = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1f)
    /** For what leaves: gathers speed so it doesn't linger. */
    val EaseIn = CubicBezierEasing(0.42f, 0f, 1f, 1f)

    fun <T> spec(ms: Int, still: Boolean): FiniteAnimationSpec<T> = if (still) snap() else tween(ms, easing = EaseOut)
}
