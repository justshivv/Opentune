package com.opentune.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The glass pill at the top right of the tab pages (Home, Radio, Podcasts, Library): the page's
 * own buttons, then the account. The app shell draws it once, above the pages ([TabPillBar]), so
 * it stays where it is as the tabs change and as the page scrolls under it; each tab page only
 * says which buttons go in it ([rememberTabPill]) and keeps the pill's room in its header
 * ([TabPillSlot]). Without a shell (a page on its own) the page draws the pill itself, in place.
 */
class TabPillSpec internal constructor(internal val key: Any, internal val actions: State<@Composable RowScope.() -> Unit>)

/** The buttons each tab page has asked for, by its back stack entry's id. */
class TabPillRegistry {
    internal val specs = mutableStateMapOf<Any, TabPillSpec>()
}

/** The shell's pill, for the tab pages under it; null where a page stands on its own. */
val LocalTabPill = staticCompositionLocalOf<TabPillRegistry?> { null }

/**
 * The buttons this tab page puts before the account in the pill. Called at the top of the page
 * (not in a list item, which can be scrolled out of the composition). [key] names the set: a
 * new key crossfades the buttons, as Library's do between history and sorting.
 */
@Composable
fun rememberTabPill(key: Any = Unit, register: Boolean = true, actions: @Composable RowScope.() -> Unit = {}): TabPillSpec {
    val current = rememberUpdatedState(actions)
    val owner = pageOwner()
    // Keyed by the page as well: two pages' sets are never taken for one, so a change of tab always crossfades.
    val spec = remember(owner, key) { TabPillSpec(owner to key, current) }
    val registry = LocalTabPill.current
    if (registry != null && register) {
        DisposableEffect(registry, owner, spec) {
            registry.specs[owner] = spec
            onDispose { if (registry.specs[owner] === spec) registry.specs.remove(owner) }
        }
    }
    return spec
}

/**
 * The pill's place in the page's header: room kept for the shell's pill, [buttons] of the page's
 * own wide plus the account; or, with no shell, the pill itself.
 */
@Composable
fun TabPillSlot(spec: TabPillSpec, onOpenSettings: () -> Unit, buttons: Int) {
    if (LocalTabPill.current != null) {
        // As tall as the pill too, so the header's row keeps its height.
        Spacer(Modifier.size(tabPillWidth(buttons), PILL_HEIGHT))
        return
    }
    // No shell over this page: the pill still grows into the account card itself.
    AccountMorphContainer(LocalAccountMenu.current, ownScrim = true) {
        GlassPill {
            spec.actions.value(this)
            AccountButton(onOpenSettings, plain = true)
        }
    }
}

/** The pill's width with [buttons] of a page's own (48dp each) beside the account (44dp). */
fun tabPillWidth(buttons: Int): Dp = PILL_INSET * 2 + 48.dp * buttons + 44.dp

/** The shell's key for the page composing here: its back stack entry's id. */
@Composable
private fun pageOwner(): Any {
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    return (owner as? androidx.navigation.NavBackStackEntry)?.id ?: owner
}

/**
 * The shell's pill, top right of the page area and clear of the status bar, over the page
 * [page] (a back stack entry's id) while [visible]: on a tab's root page. It stays put as the
 * tabs change, its width easing and its buttons crossfading to the new page's (snapped with
 * [reduceMotion]); it fades away for a page of its own (an album, Settings) and back.
 */
@Composable
fun TabPillBar(
    registry: TabPillRegistry,
    page: Any?,
    visible: Boolean,
    onOpenSettings: () -> Unit,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier,
    /** Santa looks over the account button; [santaStill] keeps him from waving. */
    santa: Boolean = false,
    santaStill: Boolean = reduceMotion,
    /** Drops of sweat on the account button, still ones with [santaStill]. */
    sweat: Boolean = false,
) {
    // Until the page now showing has said what it wants (a frame after it arrives), the
    // buttons stay as they were, rather than shrinking to nothing and back.
    val last = remember { arrayOfNulls<TabPillSpec>(1) }
    val spec = page?.let { registry.specs[it] } ?: last[0]
    last[0] = spec
    // Drawn over the pages but read first, as it was when it sat at the top of each page.
    // The pill and the account card are one container: tapping the account
    // grows this very pill into the card, over its own dim.
    val morph = remember { AccountMorphState() }
    LaunchedEffect(visible) { if (!visible) morph.close() }
    Box(modifier.fillMaxSize().semantics { isTraversalGroup = true; traversalIndex = -1f }) {
        AccountMorphScrim(morph)
        AnimatedVisibility(
            visible = visible && spec != null,
            modifier = Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.statusBars).padding(top = 8.dp, end = 16.dp),
            enter = if (reduceMotion) EnterTransition.None else fadeIn(tween(220, delayMillis = 60)),
            exit = if (reduceMotion) ExitTransition.None else fadeOut(tween(160)),
        ) {
            AccountMorphContainer(LocalAccountMenu.current, state = morph) {
                GlassPill(Modifier.testTag(TAB_PILL_TAG)) {
                    val shown = spec ?: return@GlassPill
                    if (reduceMotion) {
                        Row(verticalAlignment = Alignment.CenterVertically) { shown.actions.value(this) }
                    } else {
                        AnimatedContent(
                            targetState = shown,
                            contentKey = { it.key },
                            contentAlignment = Alignment.CenterEnd,
                            transitionSpec = {
                                fadeIn(tween(200, delayMillis = 80)) togetherWith fadeOut(tween(120)) using
                                        SizeTransform(clip = false) { _, _ -> tween(320, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)) }
                            },
                            label = "tabPillActions",
                        ) { s ->
                            Row(verticalAlignment = Alignment.CenterVertically) { s.actions.value(this) }
                        }
                    }
                    AccountButton(onOpenSettings, plain = true)
                }
            }
        }
        if (sweat && visible && spec != null) {
            Sweat(
                still = santaStill,
                Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.statusBars)
                    .graphicsLayer { alpha = 1f - (morph.progress.value * 5f).coerceIn(0f, 1f) },
            )
        }
        // Beside the pill, not in it: its rounded glass would cut him off, and so would its fade.
        if (santa && visible && spec != null) {
            Santa(
                still = santaStill,
                Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.statusBars).padding(end = 19.dp)
                    .offset(y = SANTA_LIFT)
                    // He ducks out of the way as the pill grows into the account card.
                    .graphicsLayer { alpha = 1f - (morph.progress.value * 5f).coerceIn(0f, 1f) },
            )
        }
    }
}

/** How far into the status bar's own room Santa's hat reaches. */
private val SANTA_LIFT = (-3).dp

const val TAB_PILL_TAG = "tab-pill"
private val PILL_INSET = 2.dp
private val PILL_HEIGHT = 48.dp
