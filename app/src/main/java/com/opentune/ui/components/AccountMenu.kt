package com.opentune.ui.components

import com.opentune.ui.theme.AppShapes

import androidx.compose.animation.core.MutableTransitionState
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.opentune.ui.theme.AppIcons
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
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
The account button's menu, from the button it was opened from: the card is set down
with its top corner on the button's own, covering it as it grows out of it. Inside:
the accounts on this phone with a tick on the one in use (tap another to switch),
then Add account, Manage accounts and Settings.
 */
@Composable
fun AccountMenu(nav: AccountMenuNav, anchor: androidx.compose.ui.geometry.Rect? = null, onDismiss: () -> Unit) {
    val accounts by AccountStore.accounts.collectAsState()
    val signedIn by AccountStore.signedIn.collectAsState()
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
                    Column(
                        Modifier
                            .then(if (cardTop == null) Modifier.windowInsetsPadding(WindowInsets.statusBars) else Modifier)
                            .padding(start = 16.dp, end = cardEnd ?: 16.dp, top = cardTop ?: 8.dp)
                            .widthIn(max = 420.dp)
                            .fillMaxWidth()
                            .heightIn(max = cardMaxHeight)
                            .shadow(24.dp, AppShapes.extraLarge)
                            .clip(AppShapes.extraLarge)
                            .background(card)
                            // Taps on the card stay on the card.
                            .clickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) {}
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
                                    .clickable { if (!acc.active) AccountStore.switchTo(acc.id); close() }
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
                        MenuLine(ImageVector.vectorResource(AppIcons.Add), if (signedIn) "Add account" else "Sign in") { close(); nav.addAccount() }
                        if (signedIn) MenuLine(ImageVector.vectorResource(AppIcons.ManageAccounts), "Manage accounts") { close(); nav.manageAccounts() }
                        MenuLine(ImageVector.vectorResource(AppIcons.Settings), "Settings") { close(); nav.settings() }
                    }
                }
            }
        }
    }
}

@Composable
private fun MenuLine(icon: ImageVector, label: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 24.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(28.dp)) }
        Text(label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 16.dp))
    }
}
