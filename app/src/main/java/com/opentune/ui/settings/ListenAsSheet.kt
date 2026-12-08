package com.opentune.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.opentune.data.account.AccountStore
import com.opentune.data.account.SavedAccount
import com.opentune.data.model.AccountChannel
import com.opentune.i18n.Tr
import com.opentune.ui.components.Artwork
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Who you listen as. The profile in use sits on top, large. Under it, the profiles the account
 * in use can listen as (its own and any Brand channel it owns, read from YouTube when opened; the
 * one chosen is remembered for the account), then the other Google accounts signed in on this
 * phone, which switch over on a tap. Edit puts a remove button on every account: another one goes
 * at once, the one in use asks first, since removing it signs it out.
 */
@Composable
internal fun ListenAsSheet(onDismiss: () -> Unit, onAddAccount: () -> Unit, onSignOutActive: () -> Unit) {
    val listeningAs by AccountStore.listeningAs.collectAsState()
    val accounts by AccountStore.accounts.collectAsState()
    val active = accounts.firstOrNull { it.active }
    // Read again whenever another account takes over.
    val profiles by produceState<List<AccountChannel>?>(null, active?.id) {
        value = null
        value = withContext(Dispatchers.IO) { AccountStore.profiles() }
    }
    // Signed out of the last account: nothing is left to listen as.
    LaunchedEffect(accounts.isEmpty()) { if (accounts.isEmpty()) onDismiss() }
    com.opentune.ui.components.FloatingCard(
        onDismiss = onDismiss, title = "Listen as", expandable = true, fullFraction = 1f, fitContent = false,
    ) {
        ListenAsContent(
            accounts = accounts,
            listeningAs = listeningAs,
            profiles = profiles,
            onSwitch = { AccountStore.switchTo(it.id) },
            onRemove = { if (it.active) onSignOutActive() else AccountStore.remove(it.id) },
            onListenAs = { p, own -> AccountStore.listenAs(p, own); onDismiss() },
            onAddAccount = onAddAccount,
        )
    }
}

/** The sheet's content, apart from where its lists come from. */
@Composable
internal fun ColumnScope.ListenAsContent(
    accounts: List<SavedAccount>,
    listeningAs: String?,
    profiles: List<AccountChannel>?,
    onSwitch: (SavedAccount) -> Unit,
    onRemove: (SavedAccount) -> Unit,
    onListenAs: (AccountChannel, own: Boolean) -> Unit,
    onAddAccount: () -> Unit,
) {
    var editing by remember { mutableStateOf(false) }
    val active = accounts.firstOrNull { it.active }
    val others = accounts.filterNot { it.active }
    // The profile listened as: the one named, or the account's own when none is.
    val chosen = profiles?.firstOrNull { if (listeningAs == null) it.pageId == null else it.name == listeningAs }

    if (active != null) {
        InUse(active, chosen, editing, onSignOut = { onRemove(active) })
    }

    if (active != null) {
        GroupHeading(Tr.f("Profiles on {0}", active.name.ifBlank { active.email }))
        when {
            profiles == null -> Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 2.5.dp)
            }
            profiles.isEmpty() -> Text(
                "YouTube didn't list any other profiles for this account.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
            )
            else -> Group {
                profiles.forEach { p ->
                    // The account's own profile is the one that isn't a delegated page.
                    val own = p.pageId == null
                    val selected = p == chosen
                    PickRow(
                        title = p.name,
                        summary = p.subtitle.ifBlank { if (own) "Personal" else "Brand channel" },
                        selected = selected,
                        leading = { Artwork(p.thumbnailUrl, Modifier.size(44.dp), CircleShape) },
                        trailing = { if (selected) Picked() },
                        onClick = if (editing) null else ({ if (!selected) onListenAs(p, own) }),
                    )
                }
            }
        }
    }

    GroupHeading(
        if (others.isEmpty()) "Other accounts" else Tr.f("Other accounts · {0}", others.size),
        action = if (accounts.isEmpty()) null else (if (editing) "Done" else "Edit") to { editing = !editing },
    )
    Group {
        others.forEach { acc ->
            PickRow(
                title = acc.name.ifBlank { Tr.t("Signed in") },
                summary = acc.email.ifBlank { null },
                selected = false,
                leading = { Artwork(acc.thumbnailUrl, Modifier.size(44.dp), CircleShape) },
                trailing = {
                    if (editing) IconButton(onClick = { onRemove(acc) }) {
                        Icon(
                            ImageVector.vectorResource(AppIcons.RemoveCircleOutline),
                            Tr.f("Remove {0}", acc.name.ifBlank { acc.email }),
                            tint = MaterialTheme.colorScheme.error,
                        )
                    } else Icon(
                        ImageVector.vectorResource(AppIcons.ChevronRight), null, Modifier.size(22.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                onClick = if (editing) null else ({ onSwitch(acc) }),
            )
        }
        PickRow(
            title = "Add another account",
            summary = "Sign in with another Google account",
            selected = false,
            leading = {
                Box(
                    Modifier.size(44.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        ImageVector.vectorResource(AppIcons.PersonAdd), null, Modifier.size(22.dp),
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            },
            trailing = {},
            onClick = if (editing) null else onAddAccount,
        )
    }
    Spacer(Modifier.size(20.dp))
}

/** The profile in use, large: its picture, name and the account it's on. */
@Composable
private fun InUse(account: SavedAccount, profile: AccountChannel?, editing: Boolean, onSignOut: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    // A Brand channel shows as itself, with the account it belongs to tucked on its corner.
    val brand = profile != null && profile.pageId != null
    val name = if (brand) profile!!.name else account.name.ifBlank { Tr.t("Signed in") }
    Column(
        Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box {
            Box(
                Modifier.size(104.dp).border(3.dp, colors.primary, CircleShape).padding(6.dp),
            ) {
                Artwork(if (brand) profile!!.thumbnailUrl else account.thumbnailUrl, Modifier.size(92.dp), CircleShape)
            }
            if (brand) Artwork(
                account.thumbnailUrl,
                Modifier.align(Alignment.BottomEnd).offset(x = 2.dp, y = 2.dp).size(36.dp)
                    .border(3.dp, colors.surfaceContainerHigh, CircleShape),
                CircleShape,
            )
        }
        Text(
            name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, color = colors.onSurface,
            maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 14.dp, start = 24.dp, end = 24.dp),
        )
        val line = when {
            brand -> Tr.f("Brand channel on {0}", account.email.ifBlank { account.name })
            else -> account.email.ifBlank { null }
        }
        if (line != null) Text(
            line, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 2.dp, start = 24.dp, end = 24.dp),
        )
        // A plain tag saying this is who YouTube Music hears from.
        Row(
            Modifier.padding(top = 12.dp).clip(CircleShape).background(colors.primaryContainer)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(colors.primary))
            Text("Listening now", style = MaterialTheme.typography.labelLarge, color = colors.onPrimaryContainer)
        }
        AnimatedVisibility(editing) {
            TextButton(onClick = onSignOut, modifier = Modifier.padding(top = 6.dp)) {
                Text("Sign out of this account", style = MaterialTheme.typography.labelLarge, color = colors.error)
            }
        }
    }
}

/** A group's heading, with an optional action at its end. */
@Composable
private fun GroupHeading(text: String, action: Pair<String, () -> Unit>? = null) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = 20.dp, end = 8.dp, top = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        if (action != null) TextButton(onClick = action.second) {
            Text(action.first, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
    }
}

/** Rows in one rounded block, with hairline gaps between them. */
@Composable
private fun Group(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.padding(horizontal = 4.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(GROUP_CORNER)),
        verticalArrangement = Arrangement.spacedBy(3.dp),
        content = content,
    )
}

/** One choice in a [Group]: the one in use is filled with the accent's container colour. */
@Composable
private fun PickRow(
    title: String,
    summary: String?,
    selected: Boolean,
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
    onClick: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val fill by animateColorAsState(if (selected) colors.secondaryContainer else colors.surfaceContainerHighest, label = "fill")
    val ink = if (selected) colors.onSecondaryContainer else colors.onSurface
    Row(
        Modifier.fillMaxWidth().heightIn(min = 72.dp).clip(RoundedCornerShape(if (selected) GROUP_CORNER else 6.dp))
            .background(fill)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(start = 14.dp, end = 10.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading()
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (summary != null) Text(
                summary, style = MaterialTheme.typography.bodyMedium,
                color = if (selected) ink.copy(alpha = 0.75f) else colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Box(Modifier.width(40.dp), contentAlignment = Alignment.Center) { trailing() }
    }
}

/** The tick on the profile in use, in a filled circle. */
@Composable
private fun Picked() {
    Box(
        Modifier.size(28.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary),
        contentAlignment = Alignment.Center,
    ) {
        Icon(ImageVector.vectorResource(AppIcons.Check), "In use", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onPrimary)
    }
}

private val GROUP_CORNER: Dp = 22.dp
