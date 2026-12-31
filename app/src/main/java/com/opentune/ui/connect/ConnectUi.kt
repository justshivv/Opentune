package com.opentune.ui.connect

import com.opentune.ui.theme.AppShapes

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.opentune.data.Pills
import com.opentune.data.connect.Connect
import com.opentune.data.connect.ConnectGroup
import com.opentune.data.connect.Device
import com.opentune.i18n.Tr
import com.opentune.ui.components.FloatingCard
import com.opentune.ui.components.MenuRow
import com.opentune.ui.components.PageHeader
import com.opentune.ui.components.SettingRow
import com.opentune.ui.components.SheetButton
import com.opentune.ui.components.SheetTone
import com.opentune.ui.components.ToggleRow
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import com.opentune.ui.together.QrCode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Asked once, after signing in to YouTube: may Connect keep its key in the
 * account? Until the answer is yes, nothing is created there.
 */
@Composable
fun AccountSyncAsk() {
    val answer by Connect.accountSync.collectAsState()
    val signedIn by com.opentune.data.account.AccountStore.signedIn.collectAsState()
    val enabled by Connect.enabled.collectAsState()
    if (answer != null || !signedIn || !enabled) return
    com.opentune.ui.components.FloatingDialog(
        onDismissRequest = {},
        properties = androidx.compose.ui.window.DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        icon = { Icon(ImageVector.vectorResource(AppIcons.Sync), null) },
        title = { Text("Find your devices through YouTube?") },
        text = { Text("NepTune keeps a private playlist in your YouTube account that holds a key, so your devices find each other.") },
        confirmButton = { com.opentune.ui.components.SheetButton("Turn on", onClick = { Connect.setAccountSync(true) }) },
        dismissButton = { com.opentune.ui.components.SheetButton("Not now", onClick = { Connect.setAccountSync(false) }, closes = true) },
    )
}

/**
 * Asked when this device starts sharing its audio add-ons and its list isn't the one the other
 * devices share: which list to keep. Nothing is shared or taken until the person picks.
 */
@Composable
fun AddonSyncAsk() {
    val question by Connect.addonQuestion.collectAsState()
    var hidden by remember { mutableStateOf<com.opentune.data.connect.AddonSyncQuestion?>(null) }
    val q = question ?: return
    if (q == hidden) return
    com.opentune.ui.components.FloatingDialog(
        onDismissRequest = { hidden = q },
        icon = { Icon(ImageVector.vectorResource(AppIcons.Sync), null) },
        title = { Text("Which audio add-ons should your devices use?") },
        text = {
            Column {
                Text(Tr.f("Add-ons on your other devices: {0}. On this one: {1}. From now on, a change on one of them reaches the others.", q.theirs.toString(), q.mine.toString()))
                if (!q.canCombine) {
                    Spacer(Modifier.height(8.dp))
                    Text("Together they'd be more than 20 add-ons, so they can't be combined.")
                }
                Spacer(Modifier.height(16.dp))
                SheetButton("Use my other devices' add-ons", onClick = { Connect.answerAddons(com.opentune.data.connect.AddonSyncChoice.THEIRS) }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                SheetButton("Use this device's add-ons everywhere", onClick = { Connect.answerAddons(com.opentune.data.connect.AddonSyncChoice.MINE) }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            if (q.canCombine) SheetButton("Combine both", onClick = { Connect.answerAddons(com.opentune.data.connect.AddonSyncChoice.BOTH) })
            else SheetButton("Not now", onClick = { hidden = q }, closes = true)
        },
        dismissButton = if (q.canCombine) ({ SheetButton("Not now", onClick = { hidden = q }, closes = true) }) else null,
    )
}

/** Tells the listener when one of their own add-ons comes here from another of their devices. */
@Composable
fun AddonArrivals() {
    val context = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.LaunchedEffect(Unit) {
        Connect.addonArrivals.collect { a ->
            android.widget.Toast.makeText(context, arrivalText(a), android.widget.Toast.LENGTH_LONG).show()
        }
    }
}

/** "New audio add-on from ‹device›: ‹add-on›", the same on the TV. */
fun arrivalText(a: com.opentune.data.connect.AddonArrival): String =
    if (a.from != null) Tr.f("New audio add-on from {0}: {1}", a.from, a.name) else Tr.f("New audio add-on: {0}", a.name)

/** A device's icon by its form: "web", "desktop", "watch", "tv" or "phone" (and the phone's for any other). */
@Composable
internal fun formIcon(form: String): ImageVector =
    ImageVector.vectorResource(when (form) { "web", "desktop" -> AppIcons.Laptop; "watch" -> AppIcons.Watch; "tv" -> AppIcons.Tv; else -> AppIcons.Smartphone })

/** The line a device's song shows under its name: "Song · Artist", or what it's doing instead. */
internal fun doing(d: Device): String? {
    val s = d.state ?: return null
    if (s.track == null) return if (s.private) Tr.t("Playing something of its own") else null
    val what = listOf(s.track!!.title, s.track!!.artist).filter { it.isNotBlank() }.joinToString(" · ")
    return if (s.playing) what else Tr.f("Paused · {0}", what)
}

/** Settings › Your devices: pairing, this device's name, the group, and syncing it through the account. */
@Composable
fun ConnectScreen(contentPadding: PaddingValues, joining: String?, onBack: () -> Unit) {
    val context = LocalContext.current
    val enabled by Connect.enabled.collectAsState()
    val group by Connect.group.collectAsState()
    val name by Connect.deviceName.collectAsState()
    val view by Connect.view.collectAsState()
    val watches by Connect.watches.collectAsState()
    val waiting by Connect.waiting.collectAsState()
    val accountSync by Connect.accountSync.collectAsState()
    val sendPicks by Connect.sendPicks.collectAsState()
    val syncPodcasts by Connect.syncPodcasts.collectAsState()
    val syncPlays by Connect.syncPlays.collectAsState()
    val syncAddons by Connect.syncAddons.collectAsState()
    val keepInBackground by Connect.keepInBackground.collectAsState()
    var editingName by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    val sendingSettings by Connect.sendingSettings.collectAsState()
    var settingsFor by remember { mutableStateOf<Device?>(null) }
    settingsFor?.let { d -> DeviceSheet(d, onDismiss = { settingsFor = null }) }

    fun join(g: ConnectGroup) {
        val already = Connect.group.value == g
        // A code of a group left because its secret got out isn't taken.
        if (!Connect.pair(g)) Pills.error(Tr.t("This link no longer works. Make a new one on your other device."), context)
        else if (!already) Pills.info(Tr.t("This phone is one of your devices now"), context)
    }

    // An invite link: this phone knocks, and one of the other devices lets it in.
    var knocking by remember { mutableStateOf<com.opentune.data.connect.ConnectInvite?>(null) }
    val offers by Connect.offers.collectAsState()
    knocking?.let { invite ->
        LaunchedEffect(invite) {
            val joined = Connect.join(invite)
            knocking = null
            if (joined != null) Pills.info(Tr.t("This phone is one of your devices now"), context)
            else if (Connect.lastLinkOutdated) Pills.error(Tr.t("This link no longer works. Make a new one on your other device."), context)
            else Pills.error(Tr.t("Nobody answered. Open NepTune on the device that made the link."), context)
        }
        // Once a device offers, the code to check takes over (ConnectKnocks).
        if (offers.isEmpty()) AlertDialog(
            onDismissRequest = {},
            title = { Text("Your devices") },
            text = { Text("Waiting for your other device to let this one in…") },
            confirmButton = { TextButton({ knocking = null }) { Text("Cancel") } },
        )
    }
    fun open(text: String?): Boolean {
        ConnectGroup.parse(text)?.let { join(it); return true }
        com.opentune.data.connect.ConnectInvite.parse(text)?.let { knocking = it; return true }
        return false
    }

    // A link from another device: straight in. This phone's other devices come along.
    LaunchedEffect(joining) { joining?.let(::open) }
    if (scanning) com.opentune.ui.account.QrScannerDialog(onDismiss = { scanning = false }) { text ->
        scanning = false
        val watch = com.opentune.data.connect.WatchCode.parse(text)
        if (watch != null) com.opentune.ui.account.PairingLinks.watch.value = watch
        else if (!open(text)) Pills.error(Tr.t("That isn't a devices code"), context)
    }
    if (confirmReset) AlertDialog(
        onDismissRequest = { confirmReset = false },
        title = { Text("Disconnect all devices?") },
        text = { Text("Every other device stops seeing this one until you add it again.") },
        confirmButton = { TextButton({ Connect.disconnectAll(); confirmReset = false }) { Text("Disconnect") } },
        dismissButton = { TextButton({ confirmReset = false }) { Text("Cancel") } },
    )
    if (editingName) {
        var draft by remember { mutableStateOf(name) }
        AlertDialog(
            onDismissRequest = { editingName = false },
            title = { Text("This device's name") },
            text = { OutlinedTextField(draft, { draft = it.take(40) }, singleLine = true) },
            confirmButton = { TextButton({ Connect.setDeviceName(draft); editingName = false }) { Text("Save") } },
            dismissButton = { TextButton({ editingName = false }) { Text("Cancel") } },
        )
    }

    LazyColumn(contentPadding = contentPadding, modifier = Modifier.fillMaxSize()) {
        item { PageHeader("Your devices", onBack = onBack) }
        item {
            Text(
                "See what plays on your computer or watch from this phone and control it, or move the music from one to the other. Only your devices can read what they say to each other.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
            )
        }
        item { ToggleRow("Connect to your devices", enabled, { Connect.setEnabled(it) }, icon = ImageVector.vectorResource(AppIcons.Devices)) }
        item { SettingRow("This device's name", summary = name, icon = ImageVector.vectorResource(AppIcons.Smartphone), onClick = { editingName = true }) }
        item {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text("Add a device", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(
                    "In the web player, open Settings › Your devices and scan its code here, or send it this link. On a watch, choose Pair with phone. On a TV, open Settings › Pair with your phone. Then scan the code it shows.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SheetButton("Scan a code", onClick = {
                        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) scanning = true
                        else Pills.error(Tr.t("This device has no camera"), context)
                    }, tone = SheetTone.Primary, icon = ImageVector.vectorResource(AppIcons.QrCodeScanner), modifier = Modifier.weight(1f))
                    SheetButton("Send link", onClick = { share(context, Connect.newInvite().webLink) }, icon = ImageVector.vectorResource(AppIcons.Share), modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "A link lets one device in, within an hour, while this phone is on to answer.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                group?.let { g ->
                    // Once a group was left because its secret got out, the code is an invite (see Connect.pairsByInvite).
                    val code = remember(g) { if (Connect.pairsByInvite) Connect.codeInvite().appLink else g.appLink }
                    Spacer(Modifier.height(12.dp))
                    Row(
                        Modifier.fillMaxWidth().clip(AppShapes.large).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)).padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Or scan this from another phone", style = MaterialTheme.typography.bodyMedium)
                            Spacer(Modifier.height(8.dp))
                            SheetButton("Copy link", onClick = { copy(context, Connect.newInvite().webLink) }, icon = ImageVector.vectorResource(AppIcons.ContentCopy))
                        }
                        Spacer(Modifier.width(12.dp))
                        Box(Modifier.size(120.dp).clip(AppShapes.large).background(Color.White).padding(10.dp)) {
                            QrCode(code, Modifier.fillMaxSize())
                        }
                    }
                }
            }
        }
        item {
            ToggleRow(
                "Sync through my YouTube account",
                accountSync == true,
                { Connect.setAccountSync(it) },
                summary = "Devices signed in to the same account join by themselves. Keeps a private, empty playlist named NepTune Connect in your library.",
                icon = ImageVector.vectorResource(AppIcons.Sync),
            )
        }
        if (accountSync == true) item {
            SettingRow(
                "Change the account's invite",
                summary = "If someone else may have seen the NepTune Connect playlist. Your devices stay connected; new ones need you to let them in either way.",
                icon = ImageVector.vectorResource(AppIcons.Sync),
                onClick = { Connect.newAccountInvite(); Pills.info(Tr.t("The account has a new invite"), context) },
            )
        }
        item {
            ToggleRow(
                "Play on the device you control",
                sendPicks,
                { Connect.setSendPicks(it) },
                summary = "While this phone controls another device, the songs, albums and playlists you start here play there.",
                icon = ImageVector.vectorResource(AppIcons.Cast),
            )
        }
        item {
            ToggleRow(
                "Share plays between my devices",
                syncPlays,
                { Connect.setSyncPlays(it) },
                summary = "Replay and Wrapped count what you play on your computer too. Plays are encrypted with your devices' key before they reach the relays.",
                icon = ImageVector.vectorResource(AppIcons.History),
            )
        }
        item {
            ToggleRow(
                "Share podcasts between my devices",
                syncPodcasts,
                { Connect.setSyncPodcasts(it) },
                summary = "Your shows, private RSS links and where you are in each episode, on every phone where this is on. Encrypted with your devices' key before they reach the relays.",
                icon = ImageVector.vectorResource(AppIcons.Podcasts),
                // Always to be turned off: that erases what was shared, Connect on or not.
                enabled = syncPodcasts || (enabled && group != null),
                disabledReason = if (!enabled) "Turn on Connect first." else "Pair a device or sync through your YouTube account first.",
            )
        }
        item {
            ToggleRow(
                "Sync audio add-ons",
                syncAddons,
                { Connect.setSyncAddons(it) },
                summary = "Your devices keep the same add-ons, in the same order, turned on and off alike. Their addresses, with any keys in them, are encrypted with your devices' key before they reach the relays.",
                icon = ImageVector.vectorResource(AppIcons.Extension),
            )
        }
        item {
            ToggleRow(
                "Stay reachable with the app closed",
                keepInBackground,
                { Connect.setKeepInBackground(it) },
                summary = "While music plays on this phone, your other devices can still see and control it. Uses a little more battery.",
                icon = ImageVector.vectorResource(AppIcons.Devices),
            )
        }
        val devices = view?.devices.orEmpty()
        if (group != null) {
            item {
                Text(
                    if (devices.isEmpty()) Tr.t("No other device is here right now") else Tr.t("Here now"),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 20.dp, top = 16.dp, bottom = 4.dp),
                )
            }
            items(devices.size) { i ->
                val d = devices[i]
                val sent = waiting[d.id]?.let { Tr.f("{0} sent to download, on the way", it) }
                val asking = d.id in sendingSettings
                val shown = listOfNotNull(if (asking) Tr.t("Settings sent, waiting for an answer") else null, doing(d), sent)
                SettingRow(
                    d.name.ifBlank { Tr.t("Another device") },
                    summary = shown.joinToString(" · ").ifBlank { null },
                    icon = formIcon(d.form),
                    // A computer or the web player can take this phone's settings: a tap offers them.
                    // While it's being asked, the row shows that instead.
                    onClick = if (takesSettings(d) && !asking) ({ settingsFor = d }) else null,
                    trailing = when {
                        asking -> ({ CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) })
                        takesSettings(d) -> ({ Icon(ImageVector.vectorResource(AppIcons.ChevronRight), null, tint = MaterialTheme.colorScheme.onSurfaceVariant) })
                        else -> null
                    },
                )
            }
            // Watches that aren't here now: what's waiting for them to come online.
            val away = watches.filter { w -> devices.none { it.id == w.id } }
            items(away.size) { i ->
                val w = away[i]
                SettingRow(
                    w.name.ifBlank { Tr.t("Watch") },
                    summary = waiting[w.id]?.let { Tr.f("Away · {0} waiting to download once it's online", it) } ?: Tr.t("Away"),
                    icon = formIcon("watch"),
                )
            }
            item {
                SettingRow(
                    "Disconnect all devices",
                    summary = "A new key: the others need adding again.",
                    icon = ImageVector.vectorResource(AppIcons.Logout),
                    onClick = { confirmReset = true },
                )
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

/** Whether [d] can be sent this phone's settings: a computer or the web player. */
internal fun takesSettings(d: Device) = d.form == "desktop" || d.form == "web"

/**
 * One of the person's devices, opened from Your devices: what can be done with it from here.
 * "Send my settings" offers this phone's settings to it; the person there is asked, and the
 * answer comes back as a pill (no answer within a minute is said as that, not as a failure).
 */
@Composable
private fun DeviceSheet(d: Device, onDismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val name = d.name.ifBlank { Tr.t("the other device") }
    FloatingCard(onDismiss = onDismiss, title = d.name.ifBlank { Tr.t("Another device") }, icon = formIcon(d.form), subtitle = doing(d)) {
        Column(Modifier.padding(bottom = 10.dp)) {
            MenuRow(
                ImageVector.vectorResource(AppIcons.Send),
                "Send my settings",
                summary = Tr.f("Theme, sound, playback and lyrics. {0} asks before using them.", name),
            ) {
                onDismiss()
                val sent = Connect.sendSettings(d.id) { answer ->
                    when (answer) {
                        Connect.SettingsAnswer.APPLIED -> Pills.done(Tr.f("Sent to {0}. Applied.", name), context)
                        Connect.SettingsAnswer.DECLINED -> Pills.info(Tr.f("{0} said not now.", name), context)
                        Connect.SettingsAnswer.UNSUPPORTED -> Pills.error(Tr.f("{0} can't use these settings.", name), context)
                        Connect.SettingsAnswer.NO_ANSWER -> Pills.info(Tr.f("No answer from {0} yet.", name), context)
                    }
                }
                // Sent: its row in Your devices shows it waiting until the answer comes.
                if (!sent && d.id !in Connect.sendingSettings.value) Pills.error(Tr.f("Couldn't send to {0}", name), context)
            }
        }
    }
}

private fun share(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    runCatching { context.startActivity(Intent.createChooser(send, Tr.t("Send the link"))) }
}

private fun copy(context: Context, text: String) {
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("NepTune", text))
    Pills.info(Tr.t("Copied"), context)
}

/**
 * Letting devices in, wherever the app is: a device knocking at one of this phone's doors
 * (a link it made, or the account's) waits for the person here, with the code both screens
 * show; and while this phone knocks itself, the code to check on the device letting it in.
 */
@Composable
fun ConnectKnocks() {
    // The keystore couldn't seal the key that links the devices: kept in the clear only if the person says so.
    val askUnsealed by Connect.askUnsealed.collectAsState()
    if (askUnsealed) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Save your devices' key unencrypted?") },
            text = { Text("This device can't encrypt the key that links your devices. Save it unencrypted, or keep it only until NepTune closes and link your devices again next time.") },
            confirmButton = { TextButton({ Connect.keepUnsealed(true) }) { Text("Save it") } },
            dismissButton = { TextButton({ Connect.keepUnsealed(false) }) { Text("Only until it closes") } },
        )
        return
    }
    val requests by Connect.knockRequests.collectAsState()
    val offers by Connect.offers.collectAsState()
    val request = requests.firstOrNull()
    if (request != null) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(Tr.f("{0} wants to join your devices", request.name.ifBlank { Tr.t("A new device") })) },
            text = {
                Column {
                    Text("Let it in only if it shows this code. If you didn't ask a device to join, don't.")
                    Spacer(Modifier.height(16.dp))
                    KnockCode(request.code)
                }
            },
            confirmButton = { TextButton({ request.decide(true) }) { Text("Let in") } },
            dismissButton = { TextButton({ request.decide(false) }) { Text("Don't let in") } },
        )
        return
    }
    var hidden by remember { mutableStateOf(emptySet<String>()) }
    val shown = offers.filter { it.code !in hidden }
    if (shown.isEmpty()) return
    AlertDialog(
        onDismissRequest = { hidden = hidden + shown.map { it.code } },
        title = { Text("Your devices") },
        text = {
            Column {
                shown.forEach { offer ->
                    Text(Tr.f("To let this device in, check that {0} shows the same code:", offer.by.ifBlank { Tr.t("your other device") }))
                    Spacer(Modifier.height(12.dp))
                    KnockCode(offer.code)
                    Spacer(Modifier.height(16.dp))
                }
            }
        },
        confirmButton = { TextButton({ hidden = hidden + shown.map { it.code } }) { Text("OK") } },
    )
}

@Composable
private fun KnockCode(code: String) {
    Text(
        code.chunked(3).joinToString(" "),
        style = MaterialTheme.typography.headlineMedium,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.fillMaxWidth(),
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
    )
}
