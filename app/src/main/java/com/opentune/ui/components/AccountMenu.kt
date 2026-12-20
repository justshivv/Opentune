package com.opentune.ui.components

import com.opentune.ui.theme.AppShapes

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.CircleShape
import com.opentune.ui.theme.AppIcons
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.focusable
import androidx.compose.ui.semantics.dialog
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.opentune.data.account.AccountStore
import com.opentune.data.settings.AppSettings
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text

/** Where the account menu leads, provided once by the app shell for every page's account button. */
class AccountMenuNav(
    /** Google's sign-in page, to add an account (or sign in). */
    val addAccount: () -> Unit,
    /** Settings, open on its Account & integrations page. */
    val manageAccounts: () -> Unit,
    val settings: () -> Unit,
)

/** Null outside the app shell (a test, a preview): the button then just opens Settings. */
val LocalAccountMenu = staticCompositionLocalOf<AccountMenuNav?> { null }

/**
 * The account pill's morph: one state for the one container. The pill itself
 * grows into the account card and shrinks back into the pill; there is no
 * second card. [progress] is read only in draw and layer phases, so the
 * morph never recomposes or remeasures the card while it moves.
 */
class AccountMorphState {
    var open by mutableStateOf(false)
        private set

    /** The card is composed (opening, open, or shrinking back). */
    var present by mutableStateOf(false)
        internal set

    /** The morph has landed: the card's rows take taps. */
    var settled by mutableStateOf(false)
        internal set

    val progress = Animatable(0f)

    fun show() { open = true }
    fun close() { open = false }
}

/** The morph of the pill this button sits in; null where there is no pill. */
val LocalAccountMorph = staticCompositionLocalOf<AccountMorphState?> { null }

/** The dim behind the grown card, fading with the morph; a tap shrinks it back. */
@Composable
fun AccountMorphScrim(state: AccountMorphState, modifier: Modifier = Modifier) {
    if (!state.present) return
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    Box(
        modifier.fillMaxSize()
            .clearAndSetSemantics {}
            .graphicsLayer { alpha = state.progress.value.coerceIn(0f, 1f) }
            .background(Color.Black.copy(alpha = if (dark) 0.5f else 0.32f))
            .clickable(
                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                indication = null,
            ) { if (state.open) state.close() },
    )
}

/**
 * The one container: [pill] at rest, the account card grown out of it.
 *
 * The card's content is measured once at its final width and revealed by a
 * clip that grows from the pill's own bounds, anchored on the pill's top and
 * end edges; the solid card face grows with the clip while the pill's glass
 * melts away under it, so no blurred backdrop ever grows with the card.
 * That is the whole cost of the morph on a weak phone: one clip, one solid
 * fill and two alphas, all in the draw phase. With motion reduced the card
 * simply stands where the pill was. [ownScrim] is for a pill with no shell
 * over it to dim the page; the shell draws [AccountMorphScrim] itself.
 */
@Composable
fun AccountMorphContainer(
    nav: AccountMenuNav?,
    state: AccountMorphState = remember { AccountMorphState() },
    modifier: Modifier = Modifier,
    ownScrim: Boolean = false,
    pill: @Composable () -> Unit,
) {
    val calm = AppSettings.ui.collectAsState().value.reduceAnimation || systemAnimationsRemoved()
    LaunchedEffect(state.open, calm) {
        if (state.open) state.present = true
        state.settled = false
        if (calm) {
            state.progress.snapTo(if (state.open) 1f else 0f)
        } else if (state.open) {
            state.progress.animateTo(1f, spring(dampingRatio = 1f, stiffness = 340f))
        } else {
            state.progress.animateTo(0f, tween(220, easing = FastOutSlowInEasing))
        }
        state.settled = state.open
        if (!state.open) state.present = false
    }
    androidx.activity.compose.BackHandler(enabled = state.open) { state.close() }
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val card = colors.surfaceContainerHigh.compositeOver(colors.background)
        .compositeOver(if (dark) Color.Black else Color.White)
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == LayoutDirection.Rtl
    val config = androidx.compose.ui.platform.LocalConfiguration.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    val cardWidth = minOf(420.dp, (config.screenWidthDp - 32).dp).coerceAtLeast(0.dp)
    val cardWidthPx = with(density) { cardWidth.roundToPx() }
    var pillSize by remember { mutableStateOf(IntSize.Zero) }
    var leftPx by remember { mutableFloatStateOf(0f) }
    var topPx by remember { mutableFloatStateOf(0f) }
    val topDp = with(density) { topPx.toDp() }
    val cardMaxHeight = (config.screenHeightDp.dp - topDp - 64.dp).coerceAtLeast(0.dp)
    val cardRadiusPx = with(density) {
        (AppShapes.extraLarge as? androidx.compose.foundation.shape.CornerBasedShape)?.topStart
            ?.toPx(androidx.compose.ui.geometry.Size(cardWidthPx.toFloat(), cardWidthPx.toFloat()), this)
            ?: 32.dp.toPx()
    }
    var cardSize by remember { mutableStateOf(IntSize.Zero) }
    val cardFocus = remember { FocusRequester() }
    LaunchedEffect(state.settled) { if (state.settled) runCatching { cardFocus.requestFocus() } }
    // The container's own size is the pill's, always: the card, its dim and
    // its tap guard are measured loose and placed over the page, so growing
    // the card never moves the pill or the header that keeps its room.
    Layout(
        modifier = modifier
            .onSizeChanged { pillSize = it }
            .onGloballyPositioned { val b = it.boundsInWindow(); leftPx = b.left; topPx = b.top },
        content = {
            if (ownScrim) {
                Box(Modifier.layoutId("scrim").zIndex(-1f)) { AccountMorphScrim(state, Modifier.requiredSize(config.screenWidthDp.dp, config.screenHeightDp.dp).offset { IntOffset(-leftPx.toInt(), -topPx.toInt()) }) }
            }
            CompositionLocalProvider(LocalAccountMorph provides state) {
                Box(
                    Modifier.layoutId("pill")
                        .focusProperties { canFocus = !state.present }
                        .then(if (state.present) Modifier.clearAndSetSemantics {} else Modifier)
                        .graphicsLayer { alpha = 1f - (state.progress.value * 2.2f).coerceIn(0f, 1f) },
                ) { pill() }
            }
            if (state.present && nav != null) {
                Box(
                    Modifier.layoutId("card").testTag("account-card")
                        .semantics { dialog() }
                        .onSizeChanged { cardSize = it }
                        .offset { IntOffset(if (rtl) 0 else pillSize.width - cardWidthPx, 0) }
                        .requiredWidth(cardWidth)
                        .heightIn(max = cardMaxHeight)
                        .graphicsLayer {
                            val p = state.progress.value.coerceIn(0f, 1f)
                            clip = true
                            shape = MorphShape(p, pillSize.width.toFloat(), pillSize.height.toFloat(), rtl, cardRadiusPx)
                            shadowElevation = 24.dp.toPx() * p
                        }
                        .background(card),
                ) {
                    Box(Modifier.graphicsLayer { alpha = ((state.progress.value - 0.2f) / 0.8f).coerceIn(0f, 1f) }) {
                        Box(Modifier.focusRequester(cardFocus).focusable()) {
                            AccountMenuContent(nav, enabled = state.settled) { state.close() }
                        }
                    }
                }
                // While the container is still growing or shrinking, taps on it go
                // nowhere: the rows wake only once it has landed.
                if (!state.settled) {
                    Box(
                        Modifier.layoutId("guard")
                            .clearAndSetSemantics {}
                            .offset {
                                val p = state.progress.value.coerceIn(0f, 1f)
                                val w = (pillSize.width + (cardSize.width - pillSize.width) * p).toInt()
                                IntOffset(if (rtl) 0 else pillSize.width - w, 0)
                            }
                            .layout { measurable, _ ->
                                val p = state.progress.value.coerceIn(0f, 1f)
                                val w = (pillSize.width + (cardSize.width - pillSize.width) * p).toInt().coerceAtLeast(0)
                                val h = (pillSize.height + (cardSize.height - pillSize.height) * p).toInt().coerceAtLeast(0)
                                val placeable = measurable.measure(androidx.compose.ui.unit.Constraints.fixed(w, h))
                                layout(w, h) { placeable.place(0, 0) }
                            }
                            .clickable(
                                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                indication = null,
                            ) {},
                    )
                }
            }
        },
    ) { measurables, constraints ->
        val pillMeasurable = measurables.firstOrNull { it.layoutId == "pill" }
        val loose = constraints.copy(maxWidth = Int.MAX_VALUE, maxHeight = Int.MAX_VALUE)
        val placeables = measurables.map { it to it.measure(if (it === pillMeasurable) constraints else loose) }
        val pillPlaceable = placeables.firstOrNull { it.first === pillMeasurable }?.second
        layout(pillPlaceable?.width ?: 0, pillPlaceable?.height ?: 0) {
            placeables.forEach { (_, placeable) -> placeable.place(0, 0) }
        }
    }
}

/** The grown card's clip at [p]: the pill's bounds easing to the card's, end-anchored. */
private class MorphShape(
    private val p: Float,
    private val pillWidth: Float,
    private val pillHeight: Float,
    private val rtl: Boolean,
    private val cardRadius: Float,
) : Shape {
    override fun createOutline(size: androidx.compose.ui.geometry.Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val w = pillWidth + (size.width - pillWidth) * p
        val h = pillHeight + (size.height - pillHeight) * p
        val left = if (rtl) 0f else size.width - w
        val radius = (pillHeight / 2f + (cardRadius - pillHeight / 2f) * p).coerceAtMost(minOf(w, h) / 2f)
        return Outline.Rounded(RoundRect(left, 0f, left + w, h, CornerRadius(radius)))
    }
}

/** The account card's inside, wherever the container stands. */
@Composable
fun AccountMenuContent(nav: AccountMenuNav, enabled: Boolean, onClose: () -> Unit) {
    val accounts by AccountStore.accounts.collectAsState()
    val signedIn by AccountStore.signedIn.collectAsState()
    Column(
        Modifier
            .clickable(
                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                indication = null,
            ) {}
            .verticalScroll(rememberScrollState())
            .padding(vertical = 16.dp),
    ) {
        val active = accounts.firstOrNull { it.active }
        Text(
            if (signedIn) "Switch account" else "Account",
            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
        if (active != null && active.email.isNotBlank()) {
            Text(
                active.email, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 10.dp, bottom = 4.dp),
            )
        }
        if (signedIn) accounts.forEach { acc ->
            Row(
                Modifier.fillMaxWidth()
                    .clickable(enabled = enabled) { if (!acc.active) AccountStore.switchTo(acc.id); onClose() }
                    .padding(horizontal = 24.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Artwork(acc.thumbnailUrl, Modifier.size(48.dp), CircleShape)
                Column(Modifier.padding(start = 16.dp).weight(1f)) {
                    Text(acc.name.ifBlank { "Signed in" }, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (acc.email.isNotBlank()) Text(
                        acc.email, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                if (acc.active) Icon(ImageVector.vectorResource(AppIcons.Check), "In use", Modifier.size(26.dp))
            }
        }
        MenuLine(ImageVector.vectorResource(AppIcons.Add), if (signedIn) "Add account" else "Sign in", enabled) { onClose(); nav.addAccount() }
        if (signedIn) MenuLine(ImageVector.vectorResource(AppIcons.ManageAccounts), "Manage accounts", enabled) { onClose(); nav.manageAccounts() }
        MenuLine(ImageVector.vectorResource(AppIcons.Settings), "Settings", enabled) { onClose(); nav.settings() }
    }
}


/**
The account button's menu, from the button it was opened from: the card is set down
with its top corner on the button's own, covering it as it grows out of it. Inside:
the accounts on this phone with a tick on the one in use (tap another to switch),
then Add account, Manage accounts and Settings.
 */
@Composable
fun AccountMenu(nav: AccountMenuNav, anchor: androidx.compose.ui.geometry.Rect? = null, onDismiss: () -> Unit) {
    val calm = AppSettings.ui.collectAsState().value.reduceAnimation
    // Grows out of the button's corner, and shrinks back into it.
    val shown = remember { MutableTransitionState(false).apply { targetState = true } }
    val close = { shown.targetState = false }
    if (!shown.targetState && shown.isIdle) {
        androidx.compose.runtime.LaunchedEffect(Unit) { onDismiss() }
    }
    // The theme's surfaces can be see-through (for the glass); the card is made solid from them,
    // so the page never shows through it, light theme or dark.
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val card = colors.surfaceContainerHigh.compositeOver(colors.background).compositeOver(if (dark) Color.Black else Color.White)
    // Right to left (Arabic, Hebrew, Persian, Urdu) the button sits at the screen's left, and the
    // card's end, the edge it hangs from, is its left edge: it grows out of that corner instead.
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    val growFrom = TransformOrigin(if (rtl) 0f else 1f, 0f)
    androidx.compose.ui.window.Dialog(
        onDismissRequest = close,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        // The dialog's own dimming is left to this scrim, which fades with the card.
        val view = androidx.compose.ui.platform.LocalView.current
        androidx.compose.runtime.SideEffect { (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.setDimAmount(0f) }
        Box(Modifier.fillMaxSize()) {
            AnimatedVisibility(shown, enter = fadeIn(tween(180)), exit = fadeOut(tween(160))) {
                Box(
                    Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (dark) 0.5f else 0.32f))
                        .clickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null, onClick = close),
                )
            }
            AnimatedVisibility(
                shown,
                modifier = Modifier.align(Alignment.TopEnd),
                enter = if (calm) fadeIn(tween(120)) else fadeIn(tween(160)) + scaleIn(tween(240), initialScale = 0.86f, transformOrigin = growFrom),
                exit = if (calm) fadeOut(tween(100)) else fadeOut(tween(140)) + scaleOut(tween(160), targetScale = 0.92f, transformOrigin = growFrom),
            ) {
                BoxWithConstraints {
                    // From the button it was opened from: the card's top and its end edge are
                    // the button's own, measured off the screen this dialog fills. The button's
                    // place is in screen terms, left to right, so the card's end is the button's
                    // right edge left to right and its left edge right to left (the padding below
                    // is from the end, whichever side that is). With no button known, the card
                    // keeps the screen's top corner as before.
                    val density = androidx.compose.ui.platform.LocalDensity.current
                    val cardTop = anchor?.let { with(density) { it.top.toDp() } }
                    val cardEnd = anchor?.let {
                        with(density) { if (rtl) it.left.toDp() else maxWidth - it.right.toDp() }.coerceAtLeast(0.dp)
                    }
                    // The card never outgrows the screen: its height is what is left under
                    // its top, with 64.dp kept clear at the bottom — a cap measured from
                    // the screen's top alone let it run past the bottom edge of a short
                    // (landscape) screen and over the phone's navigation area. Its
                    // content scrolls when it does not all fit.
                    val cardMaxHeight = maxHeight - (cardTop ?: 0.dp) - 64.dp
                    Box(
                        Modifier
                            .then(if (cardTop == null) Modifier.windowInsetsPadding(WindowInsets.statusBars) else Modifier)
                            .padding(start = 16.dp, end = cardEnd ?: 16.dp, top = cardTop ?: 8.dp)
                            .widthIn(max = 420.dp)
                            .fillMaxWidth()
                            .heightIn(max = cardMaxHeight)
                            .shadow(24.dp, AppShapes.extraLarge)
                            .clip(AppShapes.extraLarge)
                            .background(card),
                    ) {
                        AccountMenuContent(nav, enabled = true) { close() }
                    }
                }
            }
        }
    }
}

@Composable
private fun MenuLine(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(horizontal = 24.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(28.dp)) }
        Text(label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 16.dp))
    }
}
