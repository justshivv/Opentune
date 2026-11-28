package com.opentune.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.roundToInt

/**
 * How far the window runs past the page's own box on each side, in pixels: on a wide
 * window, the room the rail takes at the start, the docked player or its strip at the end,
 * and either side of the readable column. The page keeps its content in its box, clear of
 * the rail; what it paints behind that content (its colour, its wash, its header's picture,
 * its top bar's frost) runs on over this room to the window's edges ([pageBleed]), so the
 * rail floats over one continuous page rather than a strip of plain background.
 *
 * Read only while laying out, so the docked player folding in and out moves it without
 * composing anything again.
 */
@Stable
class PageBleed(private val start: () -> Int, private val end: () -> Int) {
    /** The room before the page's start edge (the rail's side). */
    val startPx: Int get() = start()

    /** The room after the page's end edge (the docked player's side). */
    val endPx: Int get() = end()

    companion object {
        /**
         * Where AppRoot's page box sits in a window [windowPx] wide: padded by [startGutterPx]
         * and [endGutterPx], at most [maxWidthPx] wide (null: no limit) and centred in what's
         * left, as `Modifier.align(TopCenter).padding(start, end).widthIn(max)` places it.
         * Returns the room before its start edge and after its end edge.
         */
        fun around(windowPx: Int, startGutterPx: Int, endGutterPx: Int, maxWidthPx: Int?, direction: LayoutDirection): Pair<Int, Int> {
            val room = (windowPx - startGutterPx - endGutterPx).coerceAtLeast(0)
            val inner = maxWidthPx?.let { minOf(room, it) } ?: room
            val padded = startGutterPx + endGutterPx + inner
            // Alignment.TopCenter's own rounding, from the left whatever the direction.
            val left = ((windowPx - padded) / 2f).roundToInt()
            val right = windowPx - padded - left
            return if (direction == LayoutDirection.Ltr) (left + startGutterPx) to (right + endGutterPx)
            else (right + startGutterPx) to (left + endGutterPx)
        }
    }
}

/**
 * The bleed around the page being composed. Null outside AppRoot's pages, and wherever the
 * page fills the window (a phone held upright), where everything below leaves pages as they are.
 */
val LocalPageBleed = staticCompositionLocalOf<PageBleed?> { null }

/**
 * Lays this out wider than it's given by the page's bleed on each side, its own size in the
 * layout unchanged: what it draws runs on past the page's box to the window's edges. For a
 * page's backdrop, never for its content, which would slide under the rail.
 */
@Composable
fun Modifier.pageBleed(): Modifier = pageBleed(LocalPageBleed.current)

/** [pageBleed] with the bleed given. */
fun Modifier.pageBleed(bleed: PageBleed?): Modifier = if (bleed == null) this else this.layout { measurable, constraints ->
    val start = bleed.startPx
    val end = bleed.endPx
    if ((start == 0 && end == 0) || !constraints.hasBoundedWidth) {
        val placeable = measurable.measure(constraints)
        return@layout layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }
    val placeable = measurable.measure(constraints.copy(minWidth = constraints.minWidth + start + end, maxWidth = constraints.maxWidth + start + end))
    layout(placeable.width - start - end, placeable.height) { placeable.placeRelative(-start, 0) }
}

/**
 * The other way: inside something laid out with [pageBleed], puts what's inside back in the
 * page's own room, where it was without the bleed.
 */
@Composable
fun Modifier.pageBleedPadding(): Modifier = pageBleedPadding(LocalPageBleed.current)

/** [pageBleedPadding] with the bleed given. */
fun Modifier.pageBleedPadding(bleed: PageBleed?): Modifier = if (bleed == null) this else this.layout { measurable, constraints ->
    val start = bleed.startPx
    val end = bleed.endPx
    if ((start == 0 && end == 0) || !constraints.hasBoundedWidth) {
        val placeable = measurable.measure(constraints)
        return@layout layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }
    val side = start + end
    val placeable = measurable.measure(
        constraints.copy(
            minWidth = (constraints.minWidth - side).coerceAtLeast(0),
            maxWidth = (constraints.maxWidth - side).coerceAtLeast(0),
        ),
    )
    layout(placeable.width + side, placeable.height) { placeable.placeRelative(start, 0) }
}

/**
 * A list's [base] padding with the page's bleed added at each side, for a list laid out with
 * [pageBleed] so a full-width header in it can run to the window's edges ([pageBleed] again,
 * on the header): its rows stay in the page's own room. [base] itself unchanged without a bleed.
 */
@Composable
fun rememberBleedPadding(base: PaddingValues): PaddingValues {
    val bleed = LocalPageBleed.current ?: return base
    val density = LocalDensity.current
    return remember(base, bleed, density) { BleedPadding(base, bleed, density) }
}

private class BleedPadding(private val base: PaddingValues, private val bleed: PageBleed, private val density: Density) : PaddingValues {
    private fun px(value: Int): Dp = with(density) { value.toDp() }
    override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp =
        base.calculateLeftPadding(layoutDirection) + px(if (layoutDirection == LayoutDirection.Ltr) bleed.startPx else bleed.endPx)
    override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp =
        base.calculateRightPadding(layoutDirection) + px(if (layoutDirection == LayoutDirection.Ltr) bleed.endPx else bleed.startPx)
    override fun calculateTopPadding(): Dp = base.calculateTopPadding()
    override fun calculateBottomPadding(): Dp = base.calculateBottomPadding()
}

/**
 * Inside something laid out with [pageBleed] by [bleed], where the page's own box lies: its
 * left edge and its width, in pixels. Gradients placed by the page's size (a glow from its
 * side) are placed by these, so the page looks as it did and the bleed only carries them on.
 */
fun androidx.compose.ui.graphics.drawscope.DrawScope.pageBox(bleed: PageBleed?): Pair<Float, Float> {
    if (bleed == null) return 0f to size.width
    val start = bleed.startPx.toFloat()
    val end = bleed.endPx.toFloat()
    return (if (layoutDirection == LayoutDirection.Ltr) start else end) to (size.width - start - end).coerceAtLeast(0f)
}
