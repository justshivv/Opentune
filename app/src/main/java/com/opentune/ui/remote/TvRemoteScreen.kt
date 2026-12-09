package com.opentune.ui.remote

import com.opentune.ui.theme.AppShapes

import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import com.opentune.ui.theme.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import com.opentune.ui.theme.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.opentune.data.Pills
import com.opentune.data.connect.Connect
import com.opentune.data.connect.Device
import com.opentune.i18n.Tr
import com.opentune.data.remote.PairedTv
import com.opentune.data.remote.RemoteClient
import com.opentune.data.remote.RemoteKey
import com.opentune.data.remote.RemoteMessage
import com.opentune.data.settings.AppSettings
import com.opentune.ui.account.QrScannerDialog
import com.opentune.ui.components.Artwork
import com.opentune.ui.components.PageHeader
import com.opentune.ui.components.rememberHaptics
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

/**
 * The phone as the TV's remote. A TV among your devices takes the buttons and typing through
 * Connect from anywhere; on the same Wi-Fi the phone also reaches it directly, and then it's a
 * trackpad that moves a cursor on the TV's screen too. [deviceId] is the Connect device to open on.
 */
@Composable
fun TvRemoteScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    deviceId: String? = null,
    vm: TvRemoteViewModel = viewModel(),
) {
    val state by vm.state.collectAsState()
    val paired by vm.paired.collectAsState()
    val view by Connect.view.collectAsState()
    val tvs = view?.devices.orEmpty().filter { it.form == "tv" }
    var viaConnect by rememberSaveable { mutableStateOf(deviceId ?: tvs.singleOrNull()?.id) }
    var triedAuto by rememberSaveable { mutableStateOf(false) }
    val connectTv = tvs.firstOrNull { it.id == viaConnect }

    LaunchedEffect(Unit) { vm.look() }
    DisposableEffect(Unit) { onDispose { vm.stopLooking(); vm.send(RemoteMessage.Cursor(false)); vm.disconnect() } }
    // With a TV already paired, try reaching it directly too: the same one as chosen, by name.
    LaunchedEffect(paired.size) {
        if (triedAuto || paired.isEmpty() || state !is RemoteClient.State.Idle) return@LaunchedEffect
        triedAuto = true
        val pick = if (viaConnect == null) paired.first()
        else paired.firstOrNull { it.name == connectTv?.name } ?: paired.singleOrNull()?.takeIf { tvs.size <= 1 }
        pick?.let(vm::connect)
    }

    val mode = when {
        state is RemoteClient.State.Connected -> RemoteMode.DIRECT
        connectTv != null -> RemoteMode.CONNECT
        else -> RemoteMode.PICK
    }
    AnimatedContent(
        targetState = mode,
        transitionSpec = { fadeIn() togetherWith fadeOut() },
        label = "remoteState",
    ) { shown ->
        when (shown) {
            RemoteMode.DIRECT -> {
                val tvName = (state as? RemoteClient.State.Connected)?.tv ?: ""
                val now by vm.now.collectAsState()
                RemotePad(tvName, now, vm::send, contentPadding, onLeave = { vm.disconnect(); viaConnect = null }, keyboard = vm.keyboard)
            }
            RemoteMode.CONNECT -> connectTv?.let { tv ->
                val now = remember(tv.state, tv.receivedAt) { nowOf(tv) }
                RemotePad(tv.name, now, { m -> sendThroughConnect(tv.id, m) }, contentPadding, directHere = false, onLeave = { viaConnect = null })
            }
            RemoteMode.PICK -> TvPicker(vm, tvs, contentPadding, onBack, onConnectTv = { viaConnect = it })
        }
    }
}

private enum class RemoteMode { DIRECT, CONNECT, PICK }

/** Buttons and typing go through Connect; the trackpad's moves and the cursor only work directly. */
private fun sendThroughConnect(deviceId: String, m: RemoteMessage) {
    when (m) {
        is RemoteMessage.Key -> Connect.sendRemoteKey(deviceId, m.key, m.repeat)
        is RemoteMessage.Text -> Connect.sendRemoteText(deviceId, m.text)
        else -> Unit
    }
}

/** What the TV plays, from what it tells your devices. */
private fun nowOf(d: Device): RemoteMessage.Now? {
    val s = d.state ?: return null
    val track = s.track ?: return null
    return RemoteMessage.Now(track.title, track.artist, track.thumb, s.playing, d.positionAt(System.currentTimeMillis()), lengthMs(track.length))
}

/** "3:45" or "1:02:03" in ms; 0 when it can't be read. */
internal fun lengthMs(text: String?): Long {
    val parts = text?.split(':')?.map { it.trim().toLongOrNull() ?: return 0 } ?: return 0
    if (parts.isEmpty() || parts.size > 3) return 0
    return parts.fold(0L) { acc, p -> acc * 60 + p } * 1000
}

// ---- Choosing a TV ----

@Composable
private fun TvPicker(vm: TvRemoteViewModel, tvs: List<Device>, contentPadding: PaddingValues, onBack: () -> Unit, onConnectTv: (String) -> Unit) {
    val context = LocalContext.current
    val state by vm.state.collectAsState()
    val paired by vm.paired.collectAsState()
    val found by vm.found.collectAsState()
    val pairing by vm.pairing.collectAsState()
    var scanning by remember { mutableStateOf(false) }
    var forgetting by remember { mutableStateOf<PairedTv?>(null) }

    // A code read elsewhere (Link a device, the camera app) for this page.
    val handed by RemoteCodes.pending.collectAsState()
    LaunchedEffect(handed) { handed?.let { RemoteCodes.pending.value = null; vm.pair(it) } }
    if (scanning) QrScannerDialog(onDismiss = { scanning = false }) { text ->
        scanning = false
        when (com.opentune.data.remote.ScannedCode.of(text)) {
            // The TV's sign-in code, scanned here: it goes to signing the TV in, which asks to approve.
            com.opentune.data.remote.ScannedCode.SIGN_IN, com.opentune.data.remote.ScannedCode.WEB_SIGN_IN -> {
                com.opentune.ui.account.PairingLinks.receive(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(text.trim())))
                Pills.info("That was the TV's sign-in code, so it's signing the TV in. To use this phone as a remote, scan the code under the TV's Settings, Pair a phone.", context)
            }
            // The TV's own code adds it to your devices as well; an older remote-only code still pairs.
            else -> if (com.opentune.data.connect.WatchCode.parse(text)?.kind == com.opentune.data.connect.WatchCode.TV) {
                com.opentune.ui.account.PairingLinks.watch.value = com.opentune.data.connect.WatchCode.parse(text)
            } else if (!vm.pair(text)) Pills.error("That isn't a code from NepTune on a TV. On the TV, open Settings, then Pair a phone, and scan the code it shows.", context)
        }
    }
    forgetting?.let { tv ->
        AlertDialog(
            onDismissRequest = { forgetting = null },
            title = { Text(com.opentune.i18n.Tr.f("Forget {0}?", tv.name)) },
            text = { Text("This phone stops being able to control it until you pair again.") },
            confirmButton = { TextButton(onClick = { vm.forget(tv); forgetting = null }) { Text("Forget") } },
            dismissButton = { TextButton(onClick = { forgetting = null }) { Text("Cancel") } },
        )
    }

    LazyColumn(contentPadding = contentPadding, modifier = Modifier.fillMaxSize()) {
        item { PageHeader("Control the TV", onBack = onBack) }
        item {
            Text(
                "Use this phone as the remote for NepTune on your TV, from anywhere. On the same Wi-Fi it's a trackpad too.",
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
            )
        }
        (state as? RemoteClient.State.Failed)?.let { failed ->
            item { Notice(failed.reason, isError = true) }
        }
        (pairing as? TvRemoteViewModel.Pairing.Failed)?.let { failed ->
            item { Notice(failed.reason, isError = true, onDismiss = vm::dismissPairing) }
        }
        if (pairing is TvRemoteViewModel.Pairing.Working) item { Notice("Pairing with the TV…", working = true) }
        if (state is RemoteClient.State.Connecting) item { Notice(com.opentune.i18n.Tr.f("Connecting to {0}…", (state as RemoteClient.State.Connecting).tv), working = true) }

        // One row a TV: one of your devices, paired directly on this Wi-Fi, or both.
        val rows = tvs.map { d -> d.name to (d.id to paired.firstOrNull { it.name == d.name }) } +
            paired.filter { p -> tvs.none { it.name == p.name } }.map { p -> p.name to (null to p) }
        if (rows.isEmpty()) {
            item {
                Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Pair your TV once", style = MaterialTheme.typography.titleMedium)
                    Text("1. On the TV, open NepTune's Settings and choose Pair with your phone.", style = MaterialTheme.typography.bodyMedium)
                    Text("2. Scan the code it shows.", style = MaterialTheme.typography.bodyMedium)
                    Text("After that the TV is one of your devices, and this phone its remote.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else {
            items(rows, key = { (name, ids) -> ids.first ?: ids.second?.tvId ?: name }) { (name, ids) ->
                val (connectId, tv) = ids
                val direct = tv != null && found.any { it.tvId == tv.tvId }
                TvRow(
                    name,
                    when {
                        direct -> Tr.t("On this Wi-Fi · trackpad and buttons")
                        connectId != null -> Tr.t("Online · buttons and typing from anywhere")
                        else -> Tr.t("Not seen now. Open NepTune on the TV")
                    },
                    online = direct || connectId != null,
                    onClick = {
                        if (direct || connectId == null) tv?.let(vm::connect)
                        connectId?.let(onConnectTv)
                    },
                    onForget = tv?.let { { forgetting = it } },
                )
            }
        }
        item {
            Row(Modifier.padding(20.dp)) {
                BigButton(if (rows.isEmpty()) "Scan the code on the TV" else "Pair another TV", ImageVector.vectorResource(AppIcons.QrCodeScanner), onClick = { scanning = true })
            }
        }
    }
}

@Composable
private fun Notice(text: String, isError: Boolean = false, working: Boolean = false, onDismiss: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp).clip(AppShapes.medium)
            .background(if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh)
            // The close button's 40dp hit area reaches into the right padding, so its cross sits where it did.
            .padding(start = 14.dp, top = 14.dp, bottom = 14.dp, end = if (onDismiss != null) 4.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (working) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp).also { Spacer(Modifier.width(12.dp)) }
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface)
        if (onDismiss != null) Icon(ImageVector.vectorResource(AppIcons.Close), "Dismiss", Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onDismiss).padding(10.dp))
    }
}

@Composable
private fun TvRow(name: String, status: String, online: Boolean, onClick: () -> Unit, onForget: (() -> Unit)?) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(ImageVector.vectorResource(AppIcons.Tv), null, Modifier.size(28.dp), tint = if (online) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.padding(start = 16.dp).weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (onForget != null) TextButton(onClick = onForget) { Text("Forget") }
    }
}

@Composable
private fun BigButton(label: String, icon: ImageVector, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.clip(CircleShape).background(MaterialTheme.colorScheme.primary).clickable(onClick = onClick).padding(horizontal = 22.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onPrimary)
        Spacer(Modifier.width(10.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimary)
    }
}

// ---- The remote ----

@Composable
internal fun RemotePad(
    tvName: String,
    now: RemoteMessage.Now?,
    send: (RemoteMessage) -> Unit,
    contentPadding: PaddingValues,
    onLeave: () -> Unit,
    /** False through Connect: no trackpad, only the buttons and typing. */
    directHere: Boolean = true,
    /** The keyboard for the TV's focused text field; a TV that never says has none open. */
    keyboard: RemoteKeyboard? = null,
) {
    val ui by AppSettings.ui.collectAsState()
    val haptics = rememberHaptics()
    var chosenTrackpad by rememberSaveable { mutableStateOf(ui.remoteStartOnTrackpad) }
    // The trackpad needs the TV directly, on the same Wi-Fi; through Connect it's the buttons.
    val trackpad = chosenTrackpad && directHere
    var typing by remember { mutableStateOf(false) }
    val field by (keyboard?.state ?: remember { kotlinx.coroutines.flow.MutableStateFlow(RemoteKeyboard.State()) }).collectAsState()
    var options by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val volumeKeys by rememberUpdatedState(ui.remoteVolumeKeys)

    // The cursor is there for the trackpad, and out of the way for the buttons.
    LaunchedEffect(trackpad) { send(RemoteMessage.Cursor(trackpad)); if (directHere) AppSettings.updateUi { it.copy(remoteStartOnTrackpad = trackpad) } }
    // On the pad, for the volume keys; back there once the TV's keyboard closes.
    LaunchedEffect(field.open) { if (!field.open) runCatching { focus.requestFocus() } }

    if (typing) TypeToTv(onSend = { text -> send(RemoteMessage.Text(text)); typing = false }, onDismiss = { typing = false })
    if (options) RemoteOptions(onDismiss = { options = false })
    if (help) GestureHelp(onDismiss = { help = false })

    Column(
        Modifier.fillMaxSize().padding(contentPadding).focusRequester(focus).focusable()
            // The phone's own volume buttons turn the TV's volume while the remote is open.
            .onPreviewKeyEvent { e ->
                if (!volumeKeys || e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (e.key) {
                    Key.VolumeUp -> { send(RemoteMessage.Key(RemoteKey.VOLUME_UP)); true }
                    Key.VolumeDown -> { send(RemoteMessage.Key(RemoteKey.VOLUME_DOWN)); true }
                    else -> false
                }
            },
    ) {
        PageHeader(
            tvName, onBack = onLeave,
            actions = {
                Icon(ImageVector.vectorResource(AppIcons.HelpOutline), "Gestures", Modifier.size(44.dp).clip(CircleShape).clickable { help = true }.padding(10.dp))
                Icon(ImageVector.vectorResource(AppIcons.Tune), "Remote settings", Modifier.size(44.dp).clip(CircleShape).clickable { options = true }.padding(10.dp))
            },
        )
        NowStrip(now)
        // The TV's search field has the focus: its text, here, with the keyboard up.
        if (keyboard != null && field.open) LiveTyping(field, onType = keyboard::type, onSubmit = keyboard::submit, onDismiss = keyboard::dismiss)
        if (directHere) ModeSwitch(trackpad, onChange = { chosenTrackpad = it; haptics.tick() })
        else Text(
            "The trackpad works when this phone is on the same Wi-Fi as the TV.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )
        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
            if (trackpad) {
                val config = TrackpadConfig(ui.remotePointerSpeed, ui.remoteNaturalScroll, ui.remoteTapToClick)
                Trackpad(send, config, haptics = { feel ->
                    when (feel) {
                        TrackpadEngine.Feel.GRAB -> haptics.press()
                        else -> haptics.tick()
                    }
                })
            } else ButtonPad(send, haptics = { haptics.tick() })
        }
        // Into the TV's focused field when it has one; else the older way, a search typed whole.
        BottomBar(send, playing = now?.playing == true, onKeyboard = { if (keyboard?.open() != true) typing = true }, tick = { haptics.tick() })
    }
}

@Composable
private fun NowStrip(now: RemoteMessage.Now?) {
    val received = remember(now) { SystemClock.elapsedRealtime() }
    var tick by remember { mutableLongStateOf(received) }
    LaunchedEffect(now?.playing) {
        while (now?.playing == true) { com.opentune.playback.AppOnScreen.awaitShown(); tick = SystemClock.elapsedRealtime(); delay(250) }
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).clip(AppShapes.medium)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Artwork(now?.artworkUrl, Modifier.size(44.dp), AppShapes.extraSmall)
        Column(Modifier.padding(start = 12.dp).weight(1f)) {
            Text(now?.title ?: "Nothing playing", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(now?.artist.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (now != null && now.durationMs > 0) {
                // Moves on between the TV's updates, so it doesn't jerk once a second.
                val position = now.positionMs + if (now.playing) (tick - received).coerceAtLeast(0) else 0
                LinearProgressIndicator(
                    progress = { (position.toFloat() / now.durationMs).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp).height(3.dp),
                )
            }
        }
    }
}

@Composable
private fun ModeSwitch(trackpad: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth().clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(4.dp),
    ) {
        for ((label, isTrackpad) in listOf("Trackpad" to true, "Buttons" to false)) {
            val on = trackpad == isTrackpad
            Box(
                Modifier.weight(1f).clip(CircleShape)
                    .background(if (on) MaterialTheme.colorScheme.primary else Color.Transparent)
                    .clickable { onChange(isTrackpad) }.padding(vertical = 10.dp)
                    .semantics { contentDescription = com.opentune.i18n.Tr.f("{0} mode", label) },
                contentAlignment = Alignment.Center,
            ) {
                Text(label, style = MaterialTheme.typography.labelLarge, color = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

// ---- The trackpad ----

@Composable
private fun Trackpad(send: (RemoteMessage) -> Unit, config: TrackpadConfig, haptics: (TrackpadEngine.Feel) -> Unit) {
    val density = LocalDensity.current.density
    val latestConfig by rememberUpdatedState(config)
    val latestHaptics by rememberUpdatedState(haptics)
    val engine = remember { TrackpadEngine(send, { latestConfig }, { latestHaptics(it) }) }
    // Where each finger is, drawn as a soft dot, so the pad answers the touch.
    val fingers = remember { mutableStateListOf<Offset>() }
    Box(
        Modifier.fillMaxSize().clip(AppShapes.extraLarge)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, AppShapes.extraLarge)
            .semantics { contentDescription = "Trackpad" }
            .pointerInput(engine) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var last = down.uptimeMillis
                    engine.onEvent(SystemClock.uptimeMillis(), 1, 0f, 0f, 8)
                    fingers.clear(); fingers += down.position
                    while (true) {
                        // Wake up in time for a long press even if no finger moves.
                        val wait = engine.nextTickIn(SystemClock.uptimeMillis()) ?: Long.MAX_VALUE
                        val event = withTimeoutOrNull(minOf(wait, 5_000L)) { awaitPointerEvent() }
                        val now = SystemClock.uptimeMillis()
                        if (event == null) { engine.onTick(now); continue }
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        var dx = 0f; var dy = 0f
                        pressed.forEach { dx += it.positionChange().x; dy += it.positionChange().y }
                        val t = event.changes.first().uptimeMillis
                        engine.onEvent(now, pressed.size, dx / pressed.size / density, dy / pressed.size / density, (t - last).coerceAtLeast(1))
                        last = t
                        fingers.clear(); fingers += pressed.map { it.position }
                        event.changes.forEach { it.consume() }
                    }
                    engine.onRelease(SystemClock.uptimeMillis())
                    fingers.clear()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (fingers.isEmpty()) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
                Text("Slide to move the cursor", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(6.dp))
                Text(
                    "Tap to click · hold and slide to drag · two fingers to scroll",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                )
            }
        }
        val dot = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
        androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
            fingers.forEach { p -> drawCircle(dot, radius = 28.dp.toPx(), center = p) }
        }
    }
}

// ---- The buttons ----

@Composable
private fun ButtonPad(send: (RemoteMessage) -> Unit, haptics: () -> Unit) {
    fun key(k: RemoteKey, repeat: Boolean = false) = send(RemoteMessage.Key(k, repeat))
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceEvenly) {
        DPad(
            onKey = { k, repeat -> if (!repeat) haptics(); key(k, repeat) },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            PadButton(ImageVector.vectorResource(AppIcons.SkipPrevious), "Previous") { haptics(); key(RemoteKey.PREVIOUS) }
            PadButton(ImageVector.vectorResource(AppIcons.FastRewind), "Back 10 seconds", repeating = { r -> key(RemoteKey.REWIND, r) }) { }
            PadButton(ImageVector.vectorResource(AppIcons.FastForward), "Forward 10 seconds", repeating = { r -> key(RemoteKey.FORWARD, r) }) { }
            PadButton(ImageVector.vectorResource(AppIcons.SkipNext), "Next") { haptics(); key(RemoteKey.NEXT) }
        }
    }
}

@Composable
private fun DPad(onKey: (RemoteKey, Boolean) -> Unit) {
    val ring = MaterialTheme.colorScheme.surfaceContainerHigh
    Box(Modifier.size(248.dp).clip(CircleShape).background(ring), contentAlignment = Alignment.Center) {
        PadButton(ImageVector.vectorResource(AppIcons.KeyboardArrowUp), "Up", Modifier.align(Alignment.TopCenter).padding(top = 8.dp), plain = true, repeating = { r -> onKey(RemoteKey.UP, r) }) {}
        PadButton(ImageVector.vectorResource(AppIcons.KeyboardArrowDown), "Down", Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp), plain = true, repeating = { r -> onKey(RemoteKey.DOWN, r) }) {}
        PadButton(ImageVector.vectorResource(AppIcons.KeyboardArrowLeft), "Left", Modifier.align(Alignment.CenterStart).padding(start = 8.dp), plain = true, repeating = { r -> onKey(RemoteKey.LEFT, r) }) {}
        PadButton(ImageVector.vectorResource(AppIcons.KeyboardArrowRight), "Right", Modifier.align(Alignment.CenterEnd).padding(end = 8.dp), plain = true, repeating = { r -> onKey(RemoteKey.RIGHT, r) }) {}
        Box(
            Modifier.size(92.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary).clickable { onKey(RemoteKey.OK, false) }
                .semantics { contentDescription = "OK" },
            contentAlignment = Alignment.Center,
        ) { Text("OK", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onPrimary) }
    }
}

/**
 * A round button. With [repeating], holding it keeps pressing: once at once, then, after a
 * short wait, over and over (marked as a repeat) until the finger lifts.
 */
@Composable
private fun PadButton(
    icon: ImageVector,
    description: String,
    modifier: Modifier = Modifier,
    plain: Boolean = false,
    size: androidx.compose.ui.unit.Dp = if (plain) 64.dp else 58.dp,
    repeating: ((Boolean) -> Unit)? = null,
    onClick: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    Box(
        modifier.size(size).clip(CircleShape)
            .background(if (plain) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerHigh)
            .semantics { contentDescription = description }
            .then(
                if (repeating == null) Modifier.clickable(onClick = onClick)
                else Modifier.pointerInput(repeating) {
                    detectTapGestures(onPress = {
                        repeating(false)
                        val job = scope.launch { delay(HOLD_BEFORE_REPEAT_MS); while (true) { repeating(true); delay(REPEAT_EVERY_MS) } }
                        tryAwaitRelease()
                        job.cancel()
                    })
                },
            ),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, Modifier.size(30.dp)) }
}

private const val HOLD_BEFORE_REPEAT_MS = 380L
private const val REPEAT_EVERY_MS = 110L

// ---- Always there ----

@Composable
private fun BottomBar(send: (RemoteMessage) -> Unit, playing: Boolean, onKeyboard: () -> Unit, tick: () -> Unit) {
    fun key(k: RemoteKey) { tick(); send(RemoteMessage.Key(k)) }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically,
    ) {
        PadButton(ImageVector.vectorResource(AppIcons.ArrowBack), "TV back", size = 50.dp) { key(RemoteKey.BACK) }
        PadButton(ImageVector.vectorResource(AppIcons.Home), "TV home", size = 50.dp) { key(RemoteKey.HOME) }
        PadButton(if (playing) ImageVector.vectorResource(AppIcons.Pause) else ImageVector.vectorResource(AppIcons.PlayArrow), if (playing) "Pause" else "Play", size = 50.dp) { key(RemoteKey.PLAY_PAUSE) }
        PadButton(ImageVector.vectorResource(AppIcons.VolumeDown), "Volume down", size = 50.dp, repeating = { r -> send(RemoteMessage.Key(RemoteKey.VOLUME_DOWN, r)) }) {}
        PadButton(ImageVector.vectorResource(AppIcons.VolumeUp), "Volume up", size = 50.dp, repeating = { r -> send(RemoteMessage.Key(RemoteKey.VOLUME_UP, r)) }) {}
        PadButton(ImageVector.vectorResource(AppIcons.VolumeOff), "Mute", size = 50.dp) { key(RemoteKey.MUTE) }
        PadButton(ImageVector.vectorResource(AppIcons.Keyboard), "Type", size = 50.dp) { tick(); onKeyboard() }
    }
}

// ---- Dialogs ----

@Composable
internal fun TypeToTv(onSend: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Search on the TV") },
        text = {
            OutlinedTextField(
                text, { text = it.take(200) }, singleLine = true, placeholder = { Text("A song, album or artist") },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { TextButton(enabled = text.isNotBlank(), onClick = { onSend(text.trim()) }) { Text("Search") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * Typing into the TV's focused field as it's typed, at the top of the remote: opens with what
 * the field holds and the phone's keyboard up, ready; Enter (or Search) runs it on the TV.
 */
@Composable
internal fun LiveTyping(state: RemoteKeyboard.State, onType: (String) -> Unit, onSubmit: () -> Unit, onDismiss: () -> Unit) {
    var value by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(state.text, androidx.compose.ui.text.TextRange(state.text.length))) }
    // Typed on the TV meanwhile: shown here, the cursor at its end.
    if (state.text != value.text) value = androidx.compose.ui.text.input.TextFieldValue(state.text, androidx.compose.ui.text.TextRange(state.text.length))
    val focus = remember { FocusRequester() }
    val ime = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() }; ime?.show() }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).clip(AppShapes.large)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value, { v -> value = v; onType(v.text) },
            singleLine = true,
            label = { Text("Typing on the TV") },
            placeholder = { Text(state.hint ?: "A song, album or artist") },
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { onSubmit() }, onDone = { onSubmit() }, onGo = { onSubmit() }),
            modifier = Modifier.weight(1f).focusRequester(focus),
        )
        TextButton(onClick = onSubmit) { Text("Search") }
        Icon(ImageVector.vectorResource(AppIcons.Close), "Close the keyboard", Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onDismiss).padding(8.dp))
    }
}

@Composable
private fun RemoteOptions(onDismiss: () -> Unit) {
    val ui by AppSettings.ui.collectAsState()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Remote settings") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Column {
                    Text("Cursor speed", style = MaterialTheme.typography.titleSmall)
                    Slider(
                        value = ui.remotePointerSpeed, onValueChange = { v -> AppSettings.updateUi { it.copy(remotePointerSpeed = v) } },
                        valueRange = 0.5f..2.5f,
                    )
                }
                OptionSwitch("Natural scrolling", "Two fingers drag the page along with them", ui.remoteNaturalScroll) { v -> AppSettings.updateUi { it.copy(remoteNaturalScroll = v) } }
                OptionSwitch("Tap to click", "A quick tap on the trackpad clicks", ui.remoteTapToClick) { v -> AppSettings.updateUi { it.copy(remoteTapToClick = v) } }
                OptionSwitch("Volume buttons", "This phone's volume keys change the TV's volume", ui.remoteVolumeKeys) { v -> AppSettings.updateUi { it.copy(remoteVolumeKeys = v) } }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun OptionSwitch(title: String, detail: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!on) }, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(on, onChange)
    }
}

@Composable
private fun GestureHelp(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Trackpad gestures") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                for ((gesture, does) in listOf(
                    "Slide one finger" to "Moves the cursor. Faster slides go farther.",
                    "Tap" to "Clicks.",
                    "Hold, then slide" to "Drags, for the seek bar or a long list.",
                    "Slide two fingers" to "Scrolls under the cursor.",
                    "Tap with two fingers" to "Back.",
                    "Tap with three fingers" to "Home.",
                )) Column {
                    Text(gesture, style = MaterialTheme.typography.titleSmall)
                    Text(does, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Got it") } },
    )
}
