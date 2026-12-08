package com.opentune.ui.components

import com.opentune.ui.theme.AppShapes

import kotlinx.coroutines.flow.first
import android.os.Build
import android.view.WindowManager
import kotlinx.coroutines.Job
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.foundation.layout.height
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import com.opentune.ui.theme.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import kotlin.math.roundToInt
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measured
import androidx.compose.ui.layout.ParentDataModifier
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.VerticalAlignmentLine
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.SheetStyle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

/** Lets what's inside a [FloatingCard] close it with its exit motion. */
class FloatingCardScope internal constructor(private val closeWith: (after: (() -> Unit)?) -> Unit) {
    /** Plays the card out, then calls [after], or the card's own dismiss without one. */
    fun close(after: (() -> Unit)? = null) = closeWith(after)
}

val LocalFloatingCard = compositionLocalOf<FloatingCardScope?> { null }

/**
 * The app's one sheet, and every popup in the app is built on it: the screen's
 * width up to [SHEET_MAX_WIDTH] and centred past it, flush to the bottom of
 * the screen, rising over
 * the page. Its fill is the reader's choice (see [SheetStyle]): a frosted
 * blur of the screen behind it, or the app's own theme, solid, wearing
 * whatever theme the page under it wears. It has a grab handle, an optional
 * icon and title, and a round close button. Dragging the top of the sheet
 * down, tapping outside or pressing back plays it out the way it came.
 *
 * [content] is laid out in a column that keeps to the screen, so a list
 * inside can scroll. [actions] sit in a row along the bottom.
 */
@Composable
fun FloatingCard(
    onDismiss: () -> Unit,
    title: String? = null,
    icon: ImageVector? = null,
    /** A drawable shown in the header tile instead of [icon]: a service's own logo, in its own colours. */
    logo: Int? = null,
    subtitle: String? = null,
    dismissible: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 14.dp),
    actions: (@Composable RowScope.() -> Unit)? = null,
    /** Stays put above [content] and, like the handle, pulls the card up and down. */
    header: (@Composable ColumnScope.() -> Unit)? = null,
    /** Opens at half height; dragging the top, or scrolling the content, takes it up to nearly full. */
    expandable: Boolean = false,
    /** Opens already at full content height (up to 90% of the screen), so nothing needs scrolling to reach. */
    startExpanded: Boolean = false,
    /** How much of the screen an [expandable] card takes pulled all the way up: 1 takes over the page. */
    fullFraction: Float = 0.9f,
    /** How much of the screen an [expandable] card opens at, unless [startExpanded]. */
    openFraction: Float = 0.5f,
    /** False for asynchronously loaded lists: loading and empty states must not cap expansion. */
    fitContent: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation
    val scope = rememberCoroutineScope()
    val dismiss by rememberUpdatedState(onDismiss)
    var open by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    // Written straight from the finger, so a release spring can't be cancelled
    // by a drag step that arrives after it starts.
    var drag by remember { mutableFloatStateOf(0f) }
    // How far an expandable card has been pulled up past its half height, in px.
    var extra by remember { mutableFloatStateOf(0f) }
    var settling by remember { mutableStateOf<Job?>(null) }
    // A finger on the sheet (its top, or its content scrolling it): its full height isn't
    // measured again until it lets go. Plain, not state: only layout reads it.
    val touching = remember { booleanArrayOf(false) }
    val card = remember {
        FloatingCardScope { after ->
            if (!closing) {
                closing = true
                scope.launch {
                    open = false
                    if (!still) delay(EXIT_MS)
                    (after ?: dismiss)()
                    // Still here a moment later: whoever owns the popup kept it
                    // open (a download running, say), so it comes back.
                    delay(KEPT_MS)
                    drag = 0f
                    closing = false
                    open = true
                }
            }
        }
    }

    // Where the card was opened from: in a sheet, the frost behind keeps the sheet in sight.
    val opener = LocalView.current
    Dialog(
        onDismissRequest = { if (dismissible) card.close() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = dismissible,
            dismissOnClickOutside = dismissible,
        ),
    ) {
        // The screen behind frosted by the app itself; the window's blur only where that can't be done.
        // The theme look never frosts: the sheet is the app's own surface, solid,
        // so it starts where a failed frost ends up and skips the wait for one.
        val themed = ui.sheetStyle != SheetStyle.BLUR
        val plain = ui.sheetStyle == SheetStyle.SOLID
        var frost by remember { mutableStateOf(if (ui.reduceBlur || themed) Frost.FAILED else Frost.PENDING) }
        TransparentSheetNavBar()
        val windowFrost = FrostBehind(enabled = !ui.reduceBlur && !themed, standIn = frost != Frost.FAILED)
        val frosted = windowFrost || frost == Frost.READY
        val dark = MaterialTheme.colorScheme.surface.luminance() <= 0.5f
        val shown by animateFloatAsState(
            if (open) 1f else 0f,
            // No bounce: a card that overshoots its place and comes back reads as a shudder.
            if (still) snap() else if (open) spring(dampingRatio = 1f, stiffness = 340f) else tween(EXIT_MS.toInt()),
            label = "card",
        )
        if (frost != Frost.FAILED) {
            val got = ScreenFrost(shown = { shown }, over = opener)
            LaunchedEffect(got) { frost = got }
        }
        // The card rises once the blur behind it is ready (or has failed), and the first frame
        // is laid out: rising while the blur was still being made, its glass changed from nearly
        // solid to clear partway up, and the first frames, busy building the menu, were dropped.
        // An expandable card also waits to know its own height: measured on its first
        // frames, it went from tall to its real size while rising, a jump halfway up.
        var measured by remember { mutableStateOf(!expandable) }
        LaunchedEffect(Unit) {
            androidx.compose.runtime.withFrameNanos { }
            kotlinx.coroutines.withTimeoutOrNull(FROST_WAIT_MS) {
                androidx.compose.runtime.snapshotFlow { frost != Frost.PENDING && measured }.first { it }
            }
            open = true
        }
        // A dialog's content sits outside the app's Surface, so it needs its own text colour.
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface, LocalFloatingCard provides card) {
            BoxWithConstraints(
                Modifier.fillMaxSize().pointerInput(dismissible) { detectTapGestures { if (dismissible) card.close() } },
                contentAlignment = Alignment.BottomCenter,
            ) {
                val maxCard = maxHeight
                val density = LocalDensity.current
                // Pulled up to the whole page, the card runs under the status and navigation bars, edge
                // to edge: the room kept for them outside it goes as it grows, and comes back inside
                // it instead, so nothing of it sits under the clock. Kept outside, it left a hard band
                // of the page above and below a card that was meant to be the page.
                val barsTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
                val barsBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                // The card's own height with everything shown, measured as it lays out;
                // an expandable card never grows past it, so a short menu has no empty foot.
                var naturalPx by remember { mutableFloatStateOf(Float.MAX_VALUE) }
                // What the body reports about itself as it lays out (see SheetBody): its
                // height in the measure just taken, and, while the height block below is
                // probing, its content's true height. Plain, not state: written and read
                // inside the one layout pass, like [touching].
                val bodyMeasure = remember { SheetBodyMeasure() }
                val fullPx = minOf(with(density) { (maxCard * fullFraction).toPx() }, if (fitContent) naturalPx else Float.MAX_VALUE)
                // Start at full height when asked, so the whole menu shows at once; otherwise half.
                val halfPx = if (startExpanded) fullPx else minOf(with(density) { (maxCard * openFraction).toPx() }, fullPx)
                val range = (fullPx - halfPx).coerceAtLeast(0f)
                // Full-screen treatment only for a card that can actually reach the full
                // height: one capped by its content keeps its card shape at its top.
                val fullscreen = expandable && fullFraction >= 1f && fullPx >= with(density) { maxCard.toPx() } - 1f
                // How far the card's square-off has got: 1 while the card's top edge
                // is at or below the status bar's bottom edge, 0 once the edge
                // reaches the top of the window. The edge is the one the pull asks
                // for — the card's height as asked (halfPx + extra) measured down
                // from the top of the page — and the treatment runs while that edge
                // crosses the bar's own height: it starts at the very moment of
                // arrival, never before, in either orientation, whatever the bar's
                // height. The RENDERED top edge cannot drive it: the inset this
                // value sets caps the card's height, so a card waiting on its own
                // rendered top parks a bar's height short of the top and the
                // treatment never starts. Read only from layout and draw code (the
                // insets below, the layer and the rim), never while composing: a
                // pull writes [extra] on every move, and a read here would rebuild
                // the whole card — handle, title, content and all — on every one
                // of them, which is what made dragging a sheet crawl.
                val edgeNow = {
                    if (!fullscreen) 1f
                    else {
                        val barPx = with(density) { barsTop.toPx() }
                        if (barPx <= 0f) 0f
                        else ((with(density) { maxCard.toPx() } - (halfPx + extra)) / barPx).coerceIn(0f, 1f)
                    }
                }
                // The same square-off, coarsened for the layout insets: the insets set the
                // card's width, and a width that creeps a pixel at a time makes the whole
                // content measure itself again on every step of the pull — the dearest
                // thing a content can be asked to do, and a sheet full of chip rows pays
                // it worst. A dozen steps across the pull is more than the eye can catch;
                // the corners and the rim are drawn, not laid out, and keep the smooth one.
                val edgeLayout = {
                    val e = edgeNow()
                    (e * 12f).roundToInt() / 12f
                }
                // The solid card's rim and shadow colours, taken here for the draw code below.
                val rim = MaterialTheme.colorScheme.onSurface
                val scrim = MaterialTheme.colorScheme.scrim
                fun settle(velocity: Float) {
                    settling?.cancel()
                    settling = scope.launch {
                        val target = when {
                            !expandable -> 0f
                            velocity < -FLING -> range
                            velocity > FLING -> 0f
                            else -> if (extra > range / 2) range else 0f
                        }
                        // No bounce, and never past where the card rests: flung up from a pull, the
                        // springs used to carry it on past the bottom of the screen, lifting the
                        // card off it with a gap underneath, then bring it back with a wobble.
                        launch { animate(drag, 0f, if (drag > 0f) velocity else 0f, spring(dampingRatio = 1f, stiffness = 500f)) { v, _ -> drag = v.coerceAtLeast(0f) } }
                        if (expandable) animate(extra, target, -velocity, spring(dampingRatio = 1f, stiffness = 450f)) { v, _ -> extra = v.coerceIn(0f, range) }
                    }
                }
                /** Moves the card by [d] px (down positive): an expandable one grows or shrinks first, then the rest pulls it down. */
                fun pull(d: Float) {
                    var left = d
                    if (expandable) {
                        if (left < 0 && drag <= 0f) {
                            val take = minOf(-left, range - extra)
                            extra += take
                            left += take
                        } else if (left > 0 && extra > 0f && drag <= 0f) {
                            val take = minOf(left, extra)
                            extra -= take
                            left -= take
                        }
                    }
                    // Only ever down: the card sits on the bottom of the screen, and pushed up past
                    // its full height it used to lift off it, leaving a gap below.
                    if (left != 0f) drag = (drag + left).coerceAtLeast(0f)
                }
                // Scrolling the content up grows the card first; pulling it down
                // at the top of the list shrinks it back to half.
                val grow = remember(expandable, range) {
                    object : NestedScrollConnection {
                        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                            if (!expandable || source != NestedScrollSource.UserInput || available.y >= 0 || extra >= range) return Offset.Zero
                            settling?.cancel()
                            touching[0] = true
                            val take = minOf(-available.y, range - extra)
                            extra += take
                            return Offset(0f, -take)
                        }

                        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                            if (!expandable || source != NestedScrollSource.UserInput || available.y <= 0) return Offset.Zero
                            settling?.cancel()
                            if (extra <= 0f) {
                                // Back at half with the list at its top: the pull carries the card down, to close it.
                                if (!dismissible) return Offset.Zero
                                drag += available.y
                                return Offset(0f, available.y)
                            }
                            val take = minOf(available.y, extra)
                            extra -= take
                            return Offset(0f, take)
                        }

                        override suspend fun onPreFling(available: Velocity): Velocity {
                            touching[0] = false
                            if (!expandable) return Velocity.Zero
                            // Carried down from the list: far enough or fast enough closes it, else back up.
                            if (drag > 0f) {
                                if (drag > with(density) { 110.dp.toPx() } || available.y > 1400f) card.close() else settle(available.y)
                                return available
                            }
                            if (extra <= 0f || extra >= range) return Velocity.Zero
                            settle(available.y)
                            return available
                        }

                        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                            // A slow pull let go of: settles the card back or closes it.
                            if (expandable && drag > 0f) {
                                if (drag > with(density) { 110.dp.toPx() }) card.close() else settle(0f)
                            }
                            return Velocity.Zero
                        }
                    }
                }
                Column(
                    Modifier
                        .insetBy {
                            val e = edgeLayout()
                            val bars = if (fullscreen) e else 1f
                            // Full width, flush to the bottom edge, always: the only room
                            // kept is above the sheet, and only while it isn't the whole
                            // page. The navigation bar's room moves inside the sheet
                            // (the inner insets below), so its fill runs to the very
                            // bottom of the screen while its content never sits under
                            // the bar. For a card taking the page the room is the status
                            // bar's share alone, with no margin of the sheet's own on
                            // top of it: a margin here caps the card's height by that
                            // margin through the whole crossing (see [edgeNow]), so
                            // the rendered top edge trails the pull's ask by it and
                            // the square-off runs ahead of the edge it belongs to.
                            // With the bar's share alone the cap IS the ask, the
                            // rendered edge tracks it exactly, and the treatment
                            // moves with the edge itself.
                            InsetsPx(0, (barsTop * bars + if (fullscreen) 0.dp else 12.dp * e).roundToPx(), 0, 0)
                        }
                        .imePadding()
                        .widthIn(max = SHEET_MAX_WIDTH)
                        .fillMaxWidth()
                        .then(
                            if (expandable) {
                                Modifier.layout { measurable, constraints ->
                                    // The content's own height, heard from the body itself: the
                                    // card is laid out once at the height on offer, and inside
                                    // that measure the body reports its content's intrinsic
                                    // height (see SheetBody) — the honest reading a measure of
                                    // the whole card could never give, since a body measured
                                    // as a whole answers with the space it was given whenever
                                    // anything inside it is laid out to fill. The card's
                                    // natural height is the measured height with the body's
                                    // share swapped for its true one. It runs at rest and
                                    // whenever a pull reaches the cap it sets, never on every
                                    // pull, so dragging a sheet costs exactly what it cost
                                    // before. A body that can't be laid out whole (a lazy
                                    // list) reports nothing, and the card just takes the
                                    // height asked for, as before.
                                    val want = (halfPx + extra).roundToInt()
                                    val atRest = extra <= 0f || extra >= range
                                    // Not while a finger is on it: measuring the whole content's height
                                    // on every frame of a pull held at the top was a stutter.
                                    val pressing = fitContent && !touching[0] && want.toFloat() >= naturalPx
                                    val natural = if (fitContent && (atRest || pressing)) {
                                        bodyMeasure.probing = true
                                        val found = runCatching {
                                            val laid = measurable.measure(constraints.copy(minHeight = 0))
                                            bodyMeasure.natural?.let { laid.height - bodyMeasure.measured + it }
                                                ?: laid.height.takeIf { it > 0 && it < constraints.maxHeight }
                                        }.getOrNull()
                                        bodyMeasure.probing = false
                                        found
                                    } else null
                                    if (natural != null && natural.toFloat() != naturalPx) naturalPx = natural.toFloat()
                                    if (atRest || pressing || !fitContent) measured = true
                                    val h = minOf(want, natural ?: want).coerceIn(constraints.minHeight, constraints.maxHeight)
                                    val placeable = measurable.measure(constraints.copy(minHeight = h, maxHeight = h))
                                    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                                }
                            } else {
                                Modifier.heightIn(max = maxCard * 0.9f)
                            },
                        )
                        .graphicsLayer {
                            transformOrigin = TransformOrigin(0.5f, 1f)
                            translationY = (1f - shown) * size.height * 0.5f + drag
                            alpha = shown.coerceIn(0f, 1f)
                            // The sheet's top corners, squared off as it takes the whole
                            // page, are the layer's own shape: set here in the draw phase,
                            // a pull changes them without recomposing the sheet to do it.
                            // The bottom corners are the screen's own: the sheet runs to
                            // its edges, so they are never rounded.
                            shape = RoundedCornerShape(topStart = 32.dp * edgeNow(), topEnd = 32.dp * edgeNow())
                            clip = true
                            // No drop shadow under glass, whichever blur is behind it: Android
                            // draws the shadow under the whole card, a little lower and inset,
                            // and through the glass its edges read as a box inside the card.
                            // Only the solid card, with no blur at all, gets one — cast by the
                            // layer, with the same shape.
                            if (frost == Frost.FAILED && !frosted) {
                                shadowElevation = 32.dp.toPx()
                                ambientShadowColor = scrim
                                spotShadowColor = scrim
                            }
                        }
                        .then(
                            if (frosted) {
                                // Glass: the blurred screen behind the window shows through
                                // a film of the surface, lit a little along the top.
                                Modifier
                                    // Over the app's own frost the blur is certain, so the film can be
                                    // thin glass. Over the window's it stays near solid: some phones say
                                    // they blur behind a window and then don't, and the page would read through.
                                    .background(
                                        MaterialTheme.colorScheme.surfaceContainerHigh.copy(
                                            alpha = if (frost == Frost.READY) (if (dark) 0.62f else 0.72f) else if (dark) 0.88f else 0.9f,
                                        ),
                                    )
                                    .background(Brush.verticalGradient(0f to Color.White.copy(alpha = if (dark) 0.07f else 0.18f), 0.35f to Color.White.copy(alpha = 0f)))
                            } else {
                                Modifier
                                    // Solid, so its shadow never shows through. Plain takes no colour
                                    // from the page: a neutral near-black, or near-white in light mode.
                                    .background(if (plain) (if (dark) PLAIN_DARK else PLAIN_LIGHT) else MaterialTheme.colorScheme.surfaceContainerHigh)
                            },
                        )
                        // The card's rim, drawn over the film: like the corners, its fade as
                        // the card squares off reads the pull in the draw phase.
                        .drawWithContent {
                            drawContent()
                            val e = edgeNow()
                            if (e > 0f) {
                                val stroke = 1.dp.toPx()
                                val outline = RoundedCornerShape(topStart = 32.dp * e, topEnd = 32.dp * e).createOutline(Size(size.width - stroke, size.height - stroke), layoutDirection, this)
                                drawContext.canvas.save()
                                drawContext.canvas.translate(stroke / 2f, stroke / 2f)
                                if (frosted) {
                                    drawOutline(outline, Brush.verticalGradient(listOf(Color.White.copy(alpha = (if (dark) 0.22f else 0.6f) * e), Color.White.copy(alpha = 0.04f * e))), style = Stroke(stroke))
                                } else {
                                    drawOutline(outline, rim.copy(alpha = 0.08f * e), style = Stroke(stroke))
                                }
                                drawContext.canvas.restore()
                            }
                        }
                        // Taps on the card stay on the card.
                        .pointerInput(Unit) { detectTapGestures { } }
                        .insetBy {
                            val insideF = if (fullscreen) 1f - edgeLayout() else 0f
                            // The top room at full height is the status bar's exactly:
                            // the card's own 10dp gives way to it as the sheet becomes
                            // the page, instead of stacking on top of it, so the handle
                            // sits right under the bar. The bottom room is the
                            // navigation bar's exactly, no more: the sheet's fill runs
                            // under the bar and the room is kept below the body for
                            // the sheet's static ends and its actions row — the
                            // body's scroller is measured past it and runs on under
                            // the bar (see SheetBody's bottom bleed).
                            InsetsPx(10.dp.roundToPx(), ((10.dp * (1f - insideF)) + (barsTop * insideF)).roundToPx(), 10.dp.roundToPx(), barsBottom.roundToPx())
                        },
                ) {
                    // The handle and title pull the card down; content below keeps its own gestures.
                    Column(
                        Modifier.fillMaxWidth().draggable(
                            orientation = Orientation.Vertical,
                            enabled = dismissible,
                            state = rememberDraggableState { d -> pull(d) },
                            onDragStarted = { settling?.cancel(); touching[0] = true },
                            onDragStopped = { v ->
                                touching[0] = false
                                // Down hard from half height, or pulled well past it, closes; an
                                // expanded card flung down only drops back to half.
                                if (drag > with(density) { 110.dp.toPx() } || (v > 1400f && extra <= 1f)) card.close()
                                else settle(v)
                            },
                        ),
                    ) {
                        Box(
                            Modifier.fillMaxWidth().height(24.dp)
                                // A tap on the bar expands or collapses the sheet, with no ripple across the strip.
                                .then(if (expandable) Modifier.clickable(
                                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                    indication = null,
                                    onClickLabel = "Expand or collapse sheet",
                                    role = Role.Button,
                                ) { settle(if (extra < range / 2) -FLING - 1 else FLING + 1) } else Modifier)
                                .semantics { contentDescription = "Sheet drag handle" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.size(width = 36.dp, height = 4.dp).clip(CircleShape)
                                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)))
                        }
                        if (title != null) {
                            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (logo != null) {
                                    Box(
                                        Modifier.size(44.dp).clip(AppShapes.medium).background(MaterialTheme.colorScheme.surfaceContainerHigh),
                                        contentAlignment = Alignment.Center,
                                    ) { androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(logo), null, Modifier.size(28.dp)) }
                                    Spacer(Modifier.width(14.dp))
                                } else if (icon != null) {
                                    Box(
                                        Modifier.size(44.dp).clip(AppShapes.medium).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
                                        contentAlignment = Alignment.Center,
                                    ) { Icon(icon, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary) }
                                    Spacer(Modifier.width(14.dp))
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    if (subtitle != null) {
                                        Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                if (dismissible) {
                                    Box(
                                        Modifier.size(40.dp).clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                                            .clickable(onClickLabel = "Close", role = Role.Button) { card.close() },
                                        contentAlignment = Alignment.Center,
                                    ) { Icon(ImageVector.vectorResource(AppIcons.Close), "Close", Modifier.size(20.dp)) }
                                }
                            }
                        } else {
                            Spacer(Modifier.size(4.dp))
                        }
                        if (header != null) header()
                    }
                    // The body rises in just behind the card, on the card's own clock, so the
                    // two never pull against each other. A content-capped card's body is not
                    // force-filled: its height never passes the content's own anyway. The
                    // body is the card's own layout (SheetBody), which is how the height
                    // block above hears the content's true height even when the content is
                    // a scroller laid out to fill — measured as a whole, such a body only
                    // ever answers "as tall as you'll give me", and the cap never engages.
                    SheetBody(
                        Modifier.weight(1f, fill = expandable && !fitContent).fillMaxWidth().nestedScroll(grow).padding(contentPadding).graphicsLayer {
                            val rise = ((shown - 0.2f) / 0.8f).coerceIn(0f, 1f)
                            alpha = rise
                            translationY = (1f - rise) * 16.dp.toPx()
                        },
                        measure = bodyMeasure,
                        bottomBleed = if (actions == null) with(density) { barsBottom.roundToPx() } else 0,
                        content = content,
                    )
                    if (actions != null) {
                        Row(
                            Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 18.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            content = actions,
                        )
                    }
                }
            }
        }
    }
}

/** What a sheet's body reports about itself while it lays out; see [SheetBody]. */
private class SheetBodyMeasure {
    /** Set by the card while it measures the content's natural height: the body probes. */
    var probing = false

    /** The body's height in the measure just taken. */
    var measured = 0

    /** The body's content at its true height, from the last probe; null when it can't be laid out whole. */
    var natural: Int? = null
}

/** The merged parent data of a [SheetBody] child: its weight and alignment, written a field at a time. */
private class SheetChildData(var weight: Float = 0f, var fill: Boolean = true, var align: Alignment.Horizontal? = null)

/** Writes one field of a child's [SheetChildData]: its [ColumnScope.weight], or its alignment. */
private class SheetChildPatch(
    private val weight: Float? = null,
    private val fill: Boolean = true,
    private val align: Alignment.Horizontal? = null,
) : ParentDataModifier {
    override fun Density.modifyParentData(parentData: Any?): SheetChildData {
        val data = parentData as? SheetChildData ?: SheetChildData()
        if (weight != null) {
            data.weight = weight
            data.fill = fill
        }
        if (align != null) data.align = align
        return data
    }
}

/**
 * The [ColumnScope] a sheet's content is composed in, inside [SheetBody]. Weight and
 * alignment become parent data the body reads. Alignment by a baseline is left off at
 * the body's root: it orders children inside a column, and a column inside the body
 * keeps its own.
 */
private object SheetBodyScope : ColumnScope {
    override fun Modifier.weight(weight: Float, fill: Boolean): Modifier =
        then(SheetChildPatch(weight = weight, fill = fill))

    override fun Modifier.align(alignment: Alignment.Horizontal): Modifier =
        then(SheetChildPatch(align = alignment))

    override fun Modifier.alignBy(alignmentLine: VerticalAlignmentLine): Modifier = this

    override fun Modifier.alignBy(alignmentLineBlock: (Measured) -> Int): Modifier = this
}

/**
 * A sheet's body: the one layout every [FloatingCard] content sits in. It stacks its
 * children top to bottom like the column it replaces, sharing the height left over
 * between the weighted ones, and it is what lets the card learn its content's height.
 * A body measured as a whole can't tell the card how tall its content is — a scroller
 * inside answers with whatever space it was given — so while the card is probing (at
 * rest, see the height block in [FloatingCard]) the body asks each child its
 * intrinsic height instead and reports the sum as the natural height: a question a
 * scroller answers with its whole content, and one that never disturbs the measure
 * already running. A child that can't answer (a lazy list) reports nothing, and the
 * card takes the height it was asked for, as it always has.
 *
 * The last child is measured with [bottomBleed] of extra height past the body's
 * own, and the body still reports its own height without it: a child that fills
 * the space it is given — a scroller — runs on under the navigation bar, whose
 * background the sheet's window clears (see TransparentSheetNavBar), while a
 * child that takes only its own height is measured exactly as before and never
 * notices the offer. The card keeps the bar's room below the body (the inner
 * insets in [FloatingCard]) for the sheet's static ends and its actions row;
 * the bleed is passed as 0 when the sheet has actions, keeping that row's
 * ground clear.
 */
@Composable
private fun SheetBody(modifier: Modifier = Modifier, measure: SheetBodyMeasure, bottomBleed: Int = 0, content: @Composable ColumnScope.() -> Unit) {
    Layout(content = { with(SheetBodyScope) { content() } }, modifier = modifier) { measurables, constraints ->
        val width = constraints.maxWidth
        val offered = constraints.maxHeight
        if (measure.probing) {
            // An intrinsic query, never a measure: asking costs the layout nothing
            // and leaves every node as it was, while a scroller answers it with the
            // height of its whole content — the reading the card could never get by
            // measuring the body, which only ever reports the space it was given.
            var sum = 0
            var whole = true
            for (measurable in measurables) {
                val height = runCatching { measurable.maxIntrinsicHeight(width) }.getOrNull()
                if (height == null) {
                    whole = false
                    break
                }
                sum += height
            }
            measure.natural = if (whole) sum else null
        }
        val datas = measurables.map { it.parentData as? SheetChildData }
        val totalWeight = datas.fold(0f) { acc, data -> acc + (data?.weight ?: 0f) }
        val placeables = arrayOfNulls<Placeable>(measurables.size)
        val last = measurables.lastIndex
        var unweighted = 0
        measurables.forEachIndexed { index, measurable ->
            if ((datas[index]?.weight ?: 0f) <= 0f) {
                val laid = measurable.measure(Constraints(maxWidth = width, maxHeight = offered + if (index == last) bottomBleed else 0))
                placeables[index] = laid
                unweighted += laid.height
            }
        }
        val remaining = (offered - unweighted).coerceAtLeast(0)
        measurables.forEachIndexed { index, measurable ->
            val weight = datas[index]?.weight ?: 0f
            if (weight > 0f) {
                val share = if (totalWeight > 0f) (remaining * weight / totalWeight).roundToInt() else 0
                placeables[index] = measurable.measure(
                    Constraints(maxWidth = width, minHeight = if (datas[index]?.fill == true) share else 0, maxHeight = share + if (index == last) bottomBleed else 0),
                )
            }
        }
        val total = placeables.fold(0) { acc, placeable -> acc + (placeable?.height ?: 0) }
        val height = total.coerceIn(constraints.minHeight, offered)
        measure.measured = height
        layout(width, height) {
            var y = 0
            placeables.forEachIndexed { index, placeable ->
                if (placeable != null) {
                    val x = when (datas[index]?.align) {
                        Alignment.CenterHorizontally -> (width - placeable.width) / 2
                        Alignment.End -> width - placeable.width
                        else -> 0
                    }
                    placeable.place(x, y)
                    y += placeable.height
                }
            }
        }
    }
}

/**
 * [FloatingCard] with AlertDialog's slots, so a dialog moves over by
 * changing its name. The text slot reads as body text; the buttons take
 * equal shares of a row, the confirm one filled.
 */
@Composable
fun FloatingDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
) {
    FloatingCard(
        onDismiss = onDismissRequest,
        dismissible = properties.dismissOnClickOutside || properties.dismissOnBackPress,
        actions = {
            if (dismissButton != null) {
                Box(Modifier.weight(1f)) { CompositionLocalProvider(LocalSheetTone provides SheetTone.Neutral) { dismissButton() } }
            }
            Box(Modifier.weight(1f)) { CompositionLocalProvider(LocalSheetTone provides SheetTone.Primary) { confirmButton() } }
        },
    ) {
        Column(modifier.padding(horizontal = 6.dp)) {
            if (icon != null || title != null) {
                Row(Modifier.padding(bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (icon != null) {
                        Box(
                            Modifier.size(44.dp).clip(AppShapes.medium).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center,
                        ) { CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.primary) { icon() } }
                        Spacer(Modifier.width(14.dp))
                    }
                    if (title != null) {
                        ProvideTextStyle(MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold)) { title() }
                    }
                }
            }
            if (text != null) {
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
                    ProvideTextStyle(MaterialTheme.typography.bodyLarge) { text() }
                }
            }
        }
    }
}

enum class SheetTone { Primary, Neutral, Danger }

/** Which look a [SheetButton] takes when it isn't told: set by the slot it sits in. */
val LocalSheetTone = compositionLocalOf { SheetTone.Neutral }

/**
 * A pill button for popups. Filled in the accent for the main action,
 * a soft fill for the rest, red for [SheetTone.Danger]. With [closes] it
 * plays the popup out first and then runs [onClick]; with [loading] it
 * shows a spinner by its label.
 */
@Composable
fun SheetButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: SheetTone = LocalSheetTone.current,
    closes: Boolean = false,
    icon: ImageVector? = null,
    loading: Boolean = false,
    /** With [loading], the spinner stands in for the text instead of sitting beside it. */
    spinnerOnly: Boolean = false,
) {
    val haptics = rememberHaptics()
    val card = LocalFloatingCard.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val press by animateFloatAsState(if (pressed) 0.95f else 1f, spring(dampingRatio = 0.55f, stiffness = 700f), label = "press")
    val scheme = MaterialTheme.colorScheme
    val (fill, ink) = when (tone) {
        SheetTone.Primary -> scheme.primary to scheme.onPrimary
        SheetTone.Danger -> scheme.error to scheme.onError
        SheetTone.Neutral -> scheme.onSurface.copy(alpha = 0.08f) to scheme.onSurface
    }
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .graphicsLayer {
                scaleX = press
                scaleY = press
                alpha = if (enabled || loading) 1f else 0.4f
            }
            .clip(CircleShape)
            .background(fill)
            .clickable(interactionSource = interaction, indication = FocusRing(CircleShape), enabled = enabled, role = Role.Button) {
                haptics.tick()
                if (closes && card != null) card.close(onClick) else onClick()
            }
            .padding(horizontal = 18.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (loading) {
            CircularProgressIndicator(Modifier.size(18.dp), color = ink, strokeWidth = 2.dp)
            if (!spinnerOnly) Spacer(Modifier.width(10.dp))
        } else if (icon != null) {
            Icon(icon, null, Modifier.size(18.dp), tint = ink)
            Spacer(Modifier.width(8.dp))
        }
        if (!loading || !spinnerOnly) {
            Text(text, color = ink, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * Frosts what's behind the dialog's window where the phone allows it; dims it
 * either way. Returns whether the blur is on right now: the system can turn
 * cross-window blur off (battery saver, some animations off) and back on.
 */
/**
 * The phone's navigation bar shows through the sheet while one is open: the
 * sheet runs edge to edge under the bar, so the bar's own background — the
 * dialog window's, which nothing else sets — is cleared to transparent, and
 * the system's contrast scrim behind the bar's controls with it. The sheet
 * itself shows behind the bar's gesture line, the way the page behind the
 * app shows behind it everywhere else (see SystemBars, which does the same
 * for the activity's window). The window's own values are put back when the
 * sheet goes away.
 */
@Suppress("DEPRECATION")
@Composable
internal fun TransparentSheetNavBar() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.parent as? DialogWindowProvider)?.window
        if (window == null) return@DisposableEffect onDispose { }
        val oldColor = window.navigationBarColor
        val oldContrast = if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced else false
        window.navigationBarColor = Color.Transparent.toArgb()
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        onDispose {
            window.navigationBarColor = oldColor
            if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = oldContrast
        }
    }
}

@Composable
internal fun FrostBehind(
    enabled: Boolean,
    /** True while [ScreenFrost] frosts the screen itself: the window is left alone. */
    standIn: Boolean = false,
): Boolean {
    val view = LocalView.current
    val density = LocalDensity.current
    var blurring by remember { mutableStateOf(false) }
    DisposableEffect(view, enabled, standIn) {
        val window = (view.parent as? DialogWindowProvider)?.window?.takeIf { !standIn }
        var listener: java.util.function.Consumer<Boolean>? = null
        if (standIn) blurring = false
        if (window != null) {
            window.setDimAmount(if (enabled) 0.35f else 0.55f)
            if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val radius = with(density) { 36.dp.roundToPx() }
                val apply = java.util.function.Consumer<Boolean> { on ->
                    blurring = on
                    // Lighter dim over a blur, so the colours behind still come through the card.
                    window.setDimAmount(if (on) 0.22f else 0.35f)
                    if (on) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                        window.attributes = window.attributes.apply { blurBehindRadius = radius }
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                    }
                }
                apply.accept(window.windowManager.isCrossWindowBlurEnabled)
                window.windowManager.addCrossWindowBlurEnabledListener(apply)
                listener = apply
            }
        }
        onDispose {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) listener?.let { window?.windowManager?.removeCrossWindowBlurEnabledListener(it) }
        }
    }
    return blurring
}

/** Padding measured in the layout phase: what it returns may read the card's pull, so a drag re-lays the card out without recomposing it. */
private class InsetsPx(val left: Int, val top: Int, val right: Int, val bottom: Int)

private fun Modifier.insetBy(insets: Density.() -> InsetsPx): Modifier = layout { measurable, constraints ->
    val ins = insets()
    val maxW = (constraints.maxWidth - ins.left - ins.right).coerceAtLeast(0)
    val maxH = (constraints.maxHeight - ins.top - ins.bottom).coerceAtLeast(0)
    val placeable = measurable.measure(
        constraints.copy(
            minWidth = constraints.minWidth.coerceAtMost(maxW),
            maxWidth = maxW,
            minHeight = constraints.minHeight.coerceAtMost(maxH),
            maxHeight = maxH,
        ),
    )
    layout(placeable.width + ins.left + ins.right, placeable.height + ins.top + ins.bottom) {
        placeable.place(ins.left, ins.top)
    }
}

/** The widest a sheet gets, however wide the screen is: Material's large-screen cap. */
private val SHEET_MAX_WIDTH = 640.dp

private const val EXIT_MS = 200L
/** The Solid sheet style's fills: neutral, with nothing of the page's colour in them. */
internal val PLAIN_DARK = Color(0xFF161616)
internal val PLAIN_LIGHT = Color(0xFFF7F7F7)
private const val KEPT_MS = 120L
/** The longest a card waits for the blur behind it before rising without it. */
private const val FROST_WAIT_MS = 180L
/** A release faster than this, in px/s, decides an expandable card's height on its own. */
private const val FLING = 800f
