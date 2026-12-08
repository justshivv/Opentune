package com.opentune.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import com.opentune.data.addons.AddonClient
import com.opentune.data.addons.AddonManifest
import com.opentune.data.addons.AddonProtocol
import com.opentune.data.addons.AddonStore
import com.opentune.data.addons.FirstPartyAddonAuth
import com.opentune.i18n.Tr
import com.opentune.ui.components.FloatingCard
import com.opentune.ui.components.SheetButton
import com.opentune.ui.components.SheetTone
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Text
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * One-tap install for the first-party AerTune source, offered by an
 * opentune://add-source?url=... link and shown over whatever page is up, in the app.
 * Opening the link installs nothing: the manifest is fetched and shown, and the source
 * is added only after an explicit approval.
 *
 * The link may only ever offer the AerTune source itself. Any other source still goes
 * through the manual paste above, so a web page cannot one-tap an arbitrary source
 * into the app.
 */
@Composable
internal fun AddSourceSheet(link: String, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var phase by remember { mutableStateOf(Phase.Loading) }
    var base by remember { mutableStateOf("") }
    var manifest by remember { mutableStateOf<AddonManifest?>(null) }
    var already by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var failedText by remember { mutableStateOf("") }
    LaunchedEffect(link) {
        val url = link.toHttpUrlOrNull()
        val expected = FirstPartyAddonAuth.AERTUNE_ORIGIN.toHttpUrlOrNull()
        if (url == null || expected == null || !url.isHttps || url.host != expected.host || url.port != expected.port ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null
        ) {
            phase = Phase.Refused
            return@LaunchedEffect
        }
        try {
            val normalized = AddonProtocol.normalize(link)
            val fetched = AddonClient.forBase(normalized).manifest()
            base = normalized
            manifest = fetched
            already = AddonStore.addons.value.any { !it.admin && it.manifest.id == fetched.id }
            phase = Phase.Confirm
        } catch (_: Throwable) {
            failedText = Tr.t("This link could not be read. It may have expired: add links live for 15 minutes. Get a fresh one from the AerTune website.")
            phase = Phase.Failed
        }
    }
    val c = MaterialTheme.colorScheme
    val shown = manifest
    // The verified identity: the gate above has passed and the manifest is
    // in hand, so the header may wear the source's own name, its tagline and
    // its logo. Every other phase keeps the generic title and icon — nothing
    // about the source is asserted before it has been checked.
    val headerName = if (phase == Phase.Confirm || phase == Phase.Added) shown?.name else null
    val identified = headerName != null
    FloatingCard(
        onDismiss = { if (!adding) onClose() },
        title = headerName ?: Tr.t("Add a source"),
        subtitle = if (identified) Tr.t("The official addon for NepTune") else null,
        logo = if (identified) com.opentune.R.drawable.ic_aertune else null,
        icon = if (identified) null else ImageVector.vectorResource(AppIcons.LibraryMusic),
        dismissible = !adding,
        actions = {
            when (phase) {
                Phase.Confirm -> {
                    Box(Modifier.weight(1f)) { SheetButton("Cancel", onClick = onClose, enabled = !adding, tone = SheetTone.Neutral, closes = true) }
                    Box(Modifier.weight(1f)) {
                        SheetButton("Add source", onClick = {
                            val m = shown
                            if (m != null) scope.launch {
                                adding = true
                                try {
                                    AddonStore.add(base, m)
                                    phase = Phase.Added
                                } catch (e: IllegalArgumentException) {
                                    failedText = e.message?.takeIf { it.isNotBlank() && it.length < 120 }
                                        ?: Tr.t("This source could not be added.")
                                    phase = Phase.Failed
                                } catch (_: Throwable) {
                                    failedText = Tr.t("This source could not be added.")
                                    phase = Phase.Failed
                                } finally { adding = false }
                            }
                        }, enabled = !adding, loading = adding, tone = SheetTone.Primary)
                    }
                }
                Phase.Added, Phase.Failed, Phase.Refused -> {
                    Box(Modifier.weight(1f)) { SheetButton("Done", onClick = onClose, tone = SheetTone.Primary, closes = true) }
                }
                Phase.Loading -> {
                    Box(Modifier.weight(1f)) { SheetButton("Cancel", onClick = onClose, tone = SheetTone.Neutral, closes = true) }
                }
            }
        },
    ) {
        Column(Modifier.padding(horizontal = 6.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (phase) {
                Phase.Loading -> Text(Tr.t("Reading the source…"), style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
                Phase.Confirm -> if (shown != null) {
                    // Shown to the listener: the addon's own website. The gate above
                    // still checks the real service origin before anything is fetched.
                    Text("https://aertune.vercel.app", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
                    if (already) Text(Tr.t("This source is already installed. Adding it again refreshes it with this link."), style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
                    Text(Tr.t("Only continue if you started this from the AerTune website."), style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
                }
                Phase.Added -> if (shown != null) {
                    Text(
                        if (already) Tr.f("{0} is already installed, and its details were refreshed.", shown.name)
                        else Tr.f("{0} was added to your audio sources.", shown.name),
                        style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant,
                    )
                }
                Phase.Failed -> Text(failedText, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
                Phase.Refused -> Text(Tr.t("This link is not from the official AerTune website, so nothing was added. To add a source yourself, paste its link in Settings, under Audio sources."), style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
            }
            Spacer(Modifier.height(2.dp))
        }
    }
}

private enum class Phase { Loading, Confirm, Added, Failed, Refused }
