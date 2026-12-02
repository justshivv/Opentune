package com.opentune.desktop

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.opentune.data.settings.AppSettings
import kotlinx.coroutines.delay

/**
 * The web player's measurements (web/app/src/styles: tokens.css, with opentune.css's overrides,
 * which come later in the same layer and so win), so the desktop's pages read as the web's do.
 */
internal object Web {
    // Artwork and rows: opentune.css's radii, not tokens.css's smaller Apple ones.
    val ArtSmall = 8.dp
    val ArtMedium = 10.dp
    val ArtLarge = 14.dp
    val TrackRow = 8.dp

    /** The space between a shelf's cards. */
    val ShelfGap = 17.dp

    /** The sidebar's width, which the web's breakpoints count as part of the viewport. */
    val Sidebar = 260.dp

    // motion.css's curves.
    /** Material's emphasized decelerate, for things arriving. */
    val Emph = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    /** A quick settle with no overshoot: hovers, presses. */
    val Settle = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
    /** tokens.css's --ease-out-panel. */
    val Panel = CubicBezierEasing(0.215f, 0.61f, 0.355f, 1f)

    /** The content pages' side margin: 20dp at any width, as the reference lays them out. */
    @Suppress("UNUSED_PARAMETER")
    fun gutter(pageWidth: Dp): Dp = PageGutter

    /** A page title's size, clamp(30px, 4vw, 44px) (opentune.css's --header-emphasized). */
    fun headerSize(pageWidth: Dp): Float = ((pageWidth + Sidebar).value * 0.04f).coerceIn(30f, 44f)
}

/** The page's side margin, set by the page around it; pages that don't set it keep the app's own. */
internal val LocalGutter = compositionLocalOf { GUTTER }

/** True while smooth motion is off in Settings: things then appear and change at once. */
@Composable
internal fun stillMotion(): Boolean = AppSettings.ui.collectAsState().value.reduceAnimation

/**
 * The web's type ramp as `font: weight size/line-height`, in the theme's own family and never
 * lighter than the weight Settings asks text to have at least.
 */
@Composable
internal fun webType(size: Float, line: Float, weight: Int = 400, tracking: Float = 0f): TextStyle {
    val base = MaterialTheme.typography.bodyMedium
    val floor = base.fontWeight?.weight ?: 400
    return base.copy(
        fontSize = size.sp, lineHeight = line.sp, fontWeight = FontWeight(maxOf(weight, floor)),
        letterSpacing = if (tracking == 0f) 0.sp else tracking.em,
    )
}

/** The web's names for type, now steps of the one scale (Tokens.kt's [Type]). */
internal object WebType {
    val title2 @Composable get() = Type.title2
    val title3 @Composable get() = Type.body
    val title3Emph @Composable get() = Type.headline
    val largeTitle @Composable get() = Type.title1
    val largeTitleEmph @Composable get() = Type.title1
    val body @Composable get() = Type.callout
    val bodyEmph @Composable get() = Type.calloutEmph
    val bodyTall @Composable get() = Type.callout
    val callout @Composable get() = Type.subhead
    val calloutEmph @Composable get() = Type.subhead
    val subheadEmph @Composable get() = Type.caption

    /** A page's big title: the scale's large title, whatever size was asked. */
    @Suppress("UNUSED_PARAMETER")
    @Composable fun header(size: Float, tracking: Float = 0f) = Type.largeTitle
}

/** The web's names for inks and fills, now the desktop's own (Tokens.kt's [Ink]). */
internal object WebInk {
    private val dark @Composable get() = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val primary @Composable get() = Ink.primary
    val secondary @Composable get() = Ink.secondary
    val tertiary @Composable get() = Ink.tertiary
    /** The faintest fill, a button at rest. */
    val quinary @Composable get() = Ink.control
    /** A button under the pointer, a ring. */
    val quaternary @Composable get() = Ink.controlHover
    val rowHover @Composable get() = Ink.hover
    /** The hairline between rows. */
    val divider @Composable get() = Ink.hairline
    /** A menu's ring and separators. */
    val vibrantDivider @Composable get() = Ink.rim
    /** The shadow under lifted artwork. */
    val radiosity @Composable get() = Color.Black.copy(alpha = if (dark) 0.32f else 0.12f)
    /** Artwork's hairline edge, so a white cover holds its shape on a white page. */
    val artworkStroke @Composable get() = MaterialTheme.colorScheme.onSurface.copy(alpha = if (dark) 0.1f else 0.08f)

    /** The accent as text or a line: lifted on dark, deepened on light. */
    val key: Color @Composable get() = keyColour()

    /** The accent as a fill under its own ink. */
    val keyFill: Color @Composable get() = railAccent()
}

/**
 * Rises a few pixels and fades in once, when first shown: the web's ot-rise and ot-item-in
 * (motion.css). Still with smooth motion off. [since] is when the list holding it first showed:
 * something composed again long after that (scrolled back into view) is simply there.
 */
internal fun Modifier.riseIn(
    delayMs: Int = 0,
    durationMs: Int = 280,
    distance: Dp = 8.dp,
    fromScale: Float = 1f,
    since: Long = 0L,
): Modifier = composed {
    val still = stillMotion()
    val fresh = since == 0L || System.nanoTime() - since < 600_000_000L
    val shown = remember { Animatable(if (still || !fresh) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (shown.value < 1f) {
            delay(delayMs.toLong())
            shown.animateTo(1f, tween(durationMs, easing = Timing.EaseOut))
        }
    }
    graphicsLayer {
        val p = shown.value
        alpha = p
        translationY = (1f - p) * distance.toPx()
        val s = fromScale + (1f - fromScale) * p
        scaleX = s
        scaleY = s
    }
}

/** Gives a little when pressed, as the web's .ot-press does: 0.92 in 80ms, back in 160ms. */
internal fun Modifier.pressScale(source: MutableInteractionSource, hoverScale: Float = 1f): Modifier = composed {
    val pressed by source.collectIsPressedAsState()
    val hovered by source.collectIsHoveredAsState()
    val still = stillMotion()
    val target = when {
        still -> 1f
        pressed -> 0.92f
        hovered -> hoverScale
        else -> 1f
    }
    val scale by animateFloatAsState(target, tween(if (pressed) 80 else 160, easing = Web.Settle), label = "press")
    graphicsLayer { scaleX = scale; scaleY = scale }
}

private val explicitPath by lazy {
    PathParser().parsePathString(
        "M2.5 0h7A2.5 2.5 0 0 1 12 2.5v7A2.5 2.5 0 0 1 9.5 12h-7A2.5 2.5 0 0 1 0 9.5v-7A2.5 2.5 0 0 1 2.5 0Z" +
            "M3.9 3v6h4.2V7.75H5.35v-1.15H7.8V5.4H5.35V4.25H8.1V3Z",
    ).toPath().apply { fillType = PathFillType.EvenOdd }
}

/**
 * The boxed "E" after an explicit song's title, 4px after it: one shape with the letter cut out,
 * as the web draws it (ExplicitBadge.tsx), so whatever is behind shows through the letter.
 */
@Composable
internal fun ExplicitBadge(size: Dp = 12.dp, modifier: Modifier = Modifier) {
    val ink = WebInk.secondary
    Canvas(modifier.padding(start = 4.dp).size(size).semantics { contentDescription = "Explicit" }) {
        scale(this.size.width / 12f, pivot = Offset.Zero) { drawPath(explicitPath, ink) }
    }
}

/**
 * The web's round 40px button beside Play (DetailHeader's detailButton.circle): a faint fill with
 * a hairline ring, a stronger fill under the pointer, giving a little when pressed.
 */
@Composable
internal fun CircleButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    size: Dp = 40.dp,
    iconSize: Dp = 18.dp,
    ring: Boolean = true,
    iconModifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val fill by animateColorAsState(if ((hovered || focused) && enabled) WebInk.quaternary else WebInk.quinary, tween(Timing.HOVER), label = "circle fill")
    Box(
        Modifier.pressScale(source).size(size).clip(CircleShape).background(fill)
            .then(if (ring) Modifier.border(0.5.dp, Ink.rim, CircleShape) else Modifier)
            .hoverable(source)
            .clickable(enabled = enabled, interactionSource = source, indication = com.opentune.ui.components.FocusRing(CircleShape), role = androidx.compose.ui.semantics.Role.Button, onClick = onClick)
            .graphicsLayer { alpha = if (enabled) 1f else 0.5f },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = WebInk.primary, modifier = iconModifier.size(iconSize)) }
}

/**
 * The main button on a page (Play): 36dp tall with 8dp corners, filled with the accent and its
 * own ink on it, as a Mac's Music app has Play; a little brighter under the pointer, ringed while
 * it has the keyboard.
 */
@Composable
internal fun PillButton40(label: String, icon: ImageVector, enabled: Boolean = true, minWidth: Dp = 112.dp, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val accent = railAccent()
    val ink = inkOn(accent)
    val fill by animateColorAsState(if (hovered && enabled) lerp(accent, Color.White, 0.1f) else accent, tween(Timing.HOVER), label = "pill fill")
    val shape = Radius.medium
    Row(
        Modifier.pressScale(source).height(36.dp).defaultMinSize(minWidth = minWidth)
            .clip(shape).background(fill.copy(alpha = if (enabled) 1f else 0.4f))
            .hoverable(source)
            .clickable(enabled = enabled, interactionSource = source, indication = com.opentune.ui.components.FocusRing(shape), role = androidx.compose.ui.semantics.Role.Button, onClick = onClick)
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
    ) {
        Icon(icon, null, tint = ink, modifier = Modifier.size(15.dp))
        Text(label, style = Type.headline, color = ink, maxLines = 1, softWrap = false)
    }
}
