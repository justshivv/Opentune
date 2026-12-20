package com.opentune.ui.components

import android.widget.Toast
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opentune.data.account.AccountStore
import com.opentune.data.account.SavedAccount
import com.opentune.data.model.ROW_ART_PX
import com.opentune.data.model.artworkAt
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons
import kotlin.math.abs
import kotlinx.coroutines.launch

/**
 * The button at the top of a tab's page that opens Settings: the account's
 * photo when signed in, a cog otherwise, with the dot for an update waiting.
 *
 * With two or more accounts on the phone, a swipe up on the photo moves to the
 * next account and a swipe down to the one before, the photos rolling past
 * under the finger. A short swipe springs back and changes nothing.
 */
@Composable
fun AccountButton(
    onClick: () -> Unit,
    /** Inside a glass pill of its own (with other buttons beside it): no glass of its own. */
    plain: Boolean = false,
) {
    val account by AccountStore.account.collectAsState()
    // In the app shell the button opens the account menu (switch, add, manage, Settings); elsewhere it opens Settings.
    val menu = LocalAccountMenu.current
    val menuOpenState = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var menuOpen by menuOpenState
    // The menu opens from this button: the button's place on the window is kept as
    // it is laid out, and the menu sets its card down on that very spot.
    var anchor by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    val track = Modifier.onGloballyPositioned { anchor = it.boundsInWindow() }
    if (menuOpen && menu != null) AccountMenu(menu, anchor = anchor, onDismiss = { menuOpen = false })
    @Suppress("NAME_SHADOWING")
    val onClick: () -> Unit = if (menu != null) ({ menuOpen = true }) else onClick
    // In the pill the photo keeps a ring of the pill's glass around it: at 40dp it ran into the
    // pill's rounded end, which cut its edge (and the update dot on its corner) off.
    val photoSize = if (plain) 36.dp else 44.dp
    val swipe = rememberAccountSwipe(photoSize)
    val face: @Composable () -> Unit = {
        if (swipe.enabled) swipe.Photos()
        else {
            val photo = account?.thumbnailUrl
            if (photo != null) Artwork(photo.artworkAt(ROW_ART_PX), Modifier.size(photoSize), CircleShape)
            else Icon(ImageVector.vectorResource(AppIcons.Settings), "Settings", Modifier.size(if (plain) 24.dp else 26.dp))
        }
    }
    if (plain) {
        val update = updatePending()
        Box(Modifier.size(44.dp)) {
            // Named for a screen reader whether it shows the account's photo or the cog.
            val said = com.opentune.i18n.Tr.t("Settings")
            val actions = swipe.accessibilityActions()
            Box(
                Modifier.size(44.dp).clip(CircleShape).then(track).then(swipe.modifier)
                    .clickable(onClickLabel = "Settings", role = androidx.compose.ui.semantics.Role.Button, onClick = onClick)
                    .clearAndSetSemantics {
                        contentDescription = said
                        role = androidx.compose.ui.semantics.Role.Button
                        if (actions.isNotEmpty()) customActions = actions
                    },
                contentAlignment = Alignment.Center,
            ) { face() }
            // The update dot sits on the photo's rim, up and to the right, where the pill's
            // rounded end can't cut it: not on the button's square corner.
            androidx.compose.animation.AnimatedVisibility(update,
                Modifier.align(Alignment.TopStart).offset(x = 29.dp, y = 5.dp),
                enter = androidx.compose.animation.scaleIn(), exit = androidx.compose.animation.scaleOut()) {
                UpdateDot(size = 10.dp)
            }
        }
        return
    }
    WithUpdateDot {
        GlassIconButton(ImageVector.vectorResource(AppIcons.Settings), "Settings", onClick, track.then(swipe.modifier)) { face() }
    }
}

/** The swipe between saved accounts on the account button, and the photos it rolls. */
private class AccountSwipe(
    val enabled: Boolean,
    val modifier: Modifier,
    val Photos: @Composable () -> Unit,
    val accessibilityActions: () -> List<CustomAccessibilityAction>,
)

/** How far past which a swipe changes account on release, as a share of the photo's height. */
private const val SWITCH_AT = 0.35f

@Composable
private fun rememberAccountSwipe(photoSize: Dp): AccountSwipe {
    val accounts by AccountStore.accounts.collectAsState()
    val signedIn by AccountStore.signedIn.collectAsState()
    val activeId = accounts.firstOrNull { it.active }?.id
    val enabled = signedIn && accounts.size >= 2 && activeId != null
    val scope = rememberCoroutineScope()
    val haptics = rememberHaptics()
    val context = LocalContext.current
    val travel = with(LocalDensity.current) { photoSize.toPx() }
    val offset = remember { Animatable(0f) }
    // The account the photo shows, which takes the next one's id the moment the roll
    // lands, a frame before the switch itself is published, so nothing flickers back.
    var shown by remember { mutableStateOf(activeId) }
    LaunchedEffect(activeId) { shown = activeId }
    val list by rememberUpdatedState(accounts)
    val current by rememberUpdatedState(shown ?: activeId)

    fun neighbour(step: Int): SavedAccount? {
        val all = list
        if (all.size < 2) return null
        val at = all.indexOfFirst { it.id == current }.takeIf { it >= 0 } ?: return null
        return all[(at + step).mod(all.size)]
    }

    fun switchTo(target: SavedAccount) {
        haptics.press()
        AccountStore.switchTo(target.id)
        val name = target.name.ifBlank { target.email }
        if (name.isNotBlank()) Toast.makeText(context, com.opentune.i18n.Tr.f("Switched to {0}", name), Toast.LENGTH_SHORT).show()
    }

    /** Rolls to the next account (swiped up, [step] 1) or the one before (swiped down, -1). */
    suspend fun roll(step: Int) {
        val target = neighbour(step)
        if (target == null) { offset.animateTo(0f); return }
        offset.animateTo(if (step > 0) -travel else travel, tween(170, easing = FastOutSlowInEasing))
        shown = target.id
        offset.snapTo(0f)
        switchTo(target)
    }

    val gesture = if (!enabled) Modifier else Modifier.pointerInput(travel) {
        var drag = 0f
        var past = false
        detectVerticalDragGestures(
            onDragStart = {
                drag = offset.value
                past = false
                scope.launch { offset.stop() }
            },
            onDragEnd = {
                val v = drag
                scope.launch {
                    when {
                        v <= -travel * SWITCH_AT -> roll(1)
                        v >= travel * SWITCH_AT -> roll(-1)
                        else -> offset.animateTo(0f, spring(dampingRatio = 0.75f, stiffness = Spring.StiffnessMediumLow))
                    }
                }
            },
            onDragCancel = { scope.launch { offset.animateTo(0f, spring(dampingRatio = 0.75f)) } },
        ) { change, dy ->
            change.consume()
            drag = (drag + dy).coerceIn(-travel, travel)
            val target = drag
            scope.launch { offset.snapTo(target) }
            // One light tick as the swipe goes far enough to switch on release, and again if it backs off.
            val over = abs(drag) >= travel * SWITCH_AT
            if (over != past) { past = over; haptics.tick() }
        }
    }

    val photos: @Composable () -> Unit = {
        Box(Modifier.size(photoSize).clip(CircleShape)) {
            val v = offset.value
            val here = list.firstOrNull { it.id == current }
            AccountFace(here, photoSize, Modifier.graphicsLayer {
                translationY = offset.value
                alpha = 1f - 0.45f * (abs(offset.value) / travel).coerceIn(0f, 1f)
            })
            if (v != 0f) {
                val next = neighbour(if (v < 0) 1 else -1)
                if (next != null) AccountFace(next, photoSize, Modifier.graphicsLayer {
                    translationY = offset.value + if (offset.value < 0) travel else -travel
                })
            }
        }
    }

    val actions: () -> List<CustomAccessibilityAction> = {
        if (!enabled) emptyList() else {
            val next = neighbour(1)
            listOfNotNull(next?.let { target ->
                CustomAccessibilityAction(com.opentune.i18n.Tr.f("Switch to {0}", target.name.ifBlank { target.email })) {
                    scope.launch { roll(1) }
                    true
                }
            })
        }
    }
    return AccountSwipe(enabled, gesture, photos, actions)
}

/** An account's photo, or its first letter on the theme's colour when it has none. */
@Composable
private fun AccountFace(account: SavedAccount?, size: Dp, modifier: Modifier = Modifier) {
    val photo = account?.thumbnailUrl
    if (photo != null) {
        Artwork(photo.artworkAt(ROW_ART_PX), modifier.size(size), CircleShape)
        return
    }
    Box(
        modifier.size(size).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        val letter = account?.name?.trim()?.firstOrNull() ?: account?.email?.firstOrNull()
        if (letter != null) Text(letter.uppercase(), color = MaterialTheme.colorScheme.onPrimaryContainer, fontSize = (size.value * 0.42f).sp, fontWeight = FontWeight.SemiBold)
        else Icon(ImageVector.vectorResource(AppIcons.Settings), null, Modifier.size(size * 0.55f))
    }
}
