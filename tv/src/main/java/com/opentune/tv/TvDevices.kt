package com.opentune.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.opentune.data.connect.CTrack
import com.opentune.data.connect.Connect
import com.opentune.data.connect.Device
import com.opentune.data.connect.WatchOffer
import com.opentune.data.connect.WatchPairing
import com.opentune.data.model.Song
import com.opentune.i18n.Tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay

/*
 * Connect on the TV: the person's phone, computer and watch see what plays here, control it and
 * move music to it and away, as they do with each other. The TV joins their devices by showing a
 * code that the phone scans in Settings, Your devices.
 */

/** The line under a device's name: "Song · Artist", "Paused · …", or what it's doing instead. */
internal fun doing(d: Device): String {
    val s = d.state ?: return Tr.t("Here now")
    val track = s.track ?: return Tr.t(if (s.private) "Playing something of its own" else "Here now")
    val what = listOf(track.title, track.artist).filter { it.isNotBlank() }.joinToString(" · ")
    return if (s.playing) what else Tr.f("Paused · {0}", what)
}

/** Whether [d] has a song that could be moved to this TV. */
internal fun canBringHere(d: Device): Boolean = d.state?.track != null && d.state?.private != true

/** A device's icon by its Connect form. */
internal fun formIcon(form: String): ImageVector = when (form) {
    "tv" -> Icons.Rounded.Tv
    "watch" -> Icons.Rounded.Watch
    "desktop" -> Icons.Rounded.Computer
    "web" -> Icons.Rounded.Language
    else -> Icons.Rounded.Smartphone
}

/** The parts of showing and controlling another device that need no Android, so tests reach them. */
object ConnectTv {
    /** The remote device's song and Up Next as one list, its song (if any) the playing row. */
    fun remoteQueue(remote: Device): Pair<List<Song>, Int> {
        val st = remote.state ?: return emptyList<Song>() to -1
        val rows = listOfNotNull(st.track) + st.queue
        return rows.map(CTrack::toSong) to (if (st.track != null) 0 else -1)
    }

    /** Row [index] of [remoteQueue] as the remote's Up Next: its place there and its track. */
    fun remoteEntry(remote: Device, index: Int): Pair<Int, CTrack>? {
        val st = remote.state ?: return null
        val at = index - (if (st.track != null) 1 else 0)
        return st.queue.getOrNull(at)?.let { at to it }
    }

    /** Connect's repeat word as Media3's mode: "one" 1, "all" 2, anything else off. */
    fun repeatMode(word: String?): Int = when (word) { "one" -> 1; "all" -> 2; else -> 0 }
}

/**
 * Pairing with the phone: one code that the phone scans in Settings, Your devices. Through
 * Connect's relays it sends the person's devices group and, if they tick it, the YouTube Music
 * sign-in, so this works on any connection. When this TV is on a home network the code also
 * holds [remote]'s invite, and the phone becomes the TV's trackpad too. Whatever the phone
 * sends is used only once the person says yes here, on the TV.
 */
@Composable
internal fun PairWithPhonePanel(remote: TvRemote?, onClose: () -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    var link by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("Getting ready…") }
    var state by remember { mutableStateOf(CodeState.Waiting) }
    var asking by remember { mutableStateOf<WatchOffer?>(null) }
    var answer by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    val name by Connect.deviceName.collectAsState()

    LaunchedEffect(attempt) {
        link = null; asking = null; state = CodeState.Waiting; status = "Getting ready…"
        // The trackpad invite exists only on a home network; without one the code still pairs the rest.
        val invite = remote?.let { r -> runCatching { r.invite().link }.getOrNull() }
        var declined = false
        try {
            val offer = WatchPairing.receiveOnTv(name, invite, onCode = { link = it.link; state = CodeState.Ready }) { offer ->
                val yes = CompletableDeferred<Boolean>()
                answer = yes
                asking = offer
                try { yes.await().also { declined = !it } } finally { asking = null; answer = null }
            }
            if (offer == null) {
                state = CodeState.Expired
                status = if (declined) "Not paired. Make a new code to try again." else "The code ran out. Make a new one."
            } else {
                Connect.accept(offer)
                state = CodeState.Done
                val phone = offer.name.ifBlank { Tr.t("your phone") }
                status = if (offer.cookie != null) Tr.f("Paired with {0}. This TV is signed in and one of your devices now.", phone)
                else Tr.f("Paired with {0}. Your devices can see this TV now.", phone)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            state = CodeState.Expired
            status = "Couldn't reach the relays. Check this TV's connection."
        } finally {
            link = null
        }
    }
    DisposableEffect(Unit) { onDispose { remote?.cancelInvite(); answer?.complete(false) } }
    LaunchedEffect(state) { if (state == CodeState.Done) { delay(2_500); onClose() } }

    val offer = asking
    if (offer != null) {
        ConfirmPairing(offer, onAnswer = { answer?.complete(it) })
        return
    }
    PhoneCodePanel(
        title = "Pair with your phone",
        message = if (state == CodeState.Ready) {
            "On your phone, open NepTune, then Settings, Your devices, Scan a code, and scan this one. The phone can sign this TV in to YouTube Music too. It doesn't have to be on the same Wi-Fi."
        } else status,
        link = link,
        state = state,
        onNewCode = { attempt++ },
        onClose = onClose,
    )
}

/** The phone answered the code: pair only if the person just scanned it with their own phone. */
@Composable
private fun ConfirmPairing(offer: WatchOffer, onAnswer: (Boolean) -> Unit) {
    androidx.activity.compose.BackHandler { onAnswer(false) }
    val phone = offer.name.ifBlank { Tr.t("this phone") }
    Row(Modifier.fillMaxSize().safeSides().padding(bottom = TvSafe.Vertical), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.widthIn(max = 800.dp), verticalArrangement = Arrangement.spacedBy(TvSpace.L)) {
            Text(Tr.f("Pair with {0}?", phone), style = TvType.Headline)
            Text(
                (if (offer.cookie != null) Tr.t("This TV will be signed in to its YouTube Music account too.") + " " else "") +
                    Tr.t("Choose Pair only if you just scanned the code with your own phone."),
                style = TvType.Body, color = TvColors.TextDim,
            )
            Row(Modifier.padding(top = TvSpace.S), horizontalArrangement = Arrangement.spacedBy(TvSpace.M)) {
                TvPillButton("Pair", { onAnswer(true) }, icon = Icons.Rounded.Check, primary = true, entryFocus = true)
                TvPillButton("Cancel", { onAnswer(false) }, icon = Icons.Rounded.Close)
            }
        }
    }
}

/**
 * Where the music plays: this TV and the person's other devices here now. OK on one moves the
 * music there; the one playing says so.
 */
@Composable
internal fun DevicesPane(modifier: Modifier = Modifier) {
    val view by Connect.view.collectAsState()
    val enabled by Connect.enabled.collectAsState()
    val group by Connect.group.collectAsState()
    val v = view
    when {
        !enabled -> { PaneNote("Connect is off. Turn it on in Settings.", modifier); return }
        group == null -> { PaneNote("Pair this TV with your phone in Settings to play on your other devices.", modifier); return }
        v == null || v.relays == 0 -> { PaneNote("Looking for your devices…", modifier); return }
    }
    v!!
    val here = v.activeId == null || v.activeId == v.myId
    LazyColumn(modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(TvSpace.XS)) {
        item { Text("Play on", style = TvType.Label, color = TvColors.Accent, modifier = Modifier.padding(start = TvSpace.L, bottom = TvSpace.S)) }
        item(key = "device:me") {
            TvRowButton(
                Tr.t("This TV"), { Connect.transferTo(v.myId) }, Modifier.fillMaxWidth(),
                subtitle = v.myName, icon = Icons.Rounded.Tv, value = if (here) Tr.t("Playing") else null,
                focusKey = "device:me", entryFocus = here,
            )
        }
        items(v.devices, key = { "device:${it.id}" }) { d ->
            val active = v.activeId == d.id
            TvRowButton(
                d.name.ifBlank { Tr.t("Another device") }, { Connect.transferTo(d.id) }, Modifier.fillMaxWidth(),
                subtitle = doing(d), icon = formIcon(d.form), value = if (active) Tr.t("Playing") else null,
                focusKey = "device:${d.id}", entryFocus = active,
            )
        }
        if (v.devices.isEmpty()) item { PaneNote("None of your other devices is open right now.") }
    }
}

/** A quiet line in the pane, lined up with its rows (a [TvNote] keeps a page's side margins). */
@Composable
private fun PaneNote(text: String, modifier: Modifier = Modifier) {
    Text(text, style = TvType.Body, color = TvColors.TextDim, modifier = modifier.padding(horizontal = TvSpace.L, vertical = TvSpace.M))
}

/**
 * When nothing plays here but another device plays something: what and where, and Play it here,
 * which moves it to this TV.
 */
@Composable
internal fun PlayingElsewhere(modifier: Modifier = Modifier) {
    val view by Connect.view.collectAsState()
    val v = view ?: return
    val other = v.devices.firstOrNull { it.id == v.activeId && canBringHere(it) }
        ?: v.devices.firstOrNull { canBringHere(it) && it.state?.playing == true }
        ?: return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(TvSpace.S)) {
        Text(Tr.f("Playing on {0}", other.name.ifBlank { Tr.t("Another device") }), style = TvType.Label, color = TvColors.Accent)
        Text(doing(other), style = TvType.Body, color = TvColors.TextDim, maxLines = 1)
        TvPillButton("Play it here", { Connect.transferTo(v.myId) }, icon = Icons.Rounded.Tv, modifier = Modifier.padding(top = TvSpace.S))
    }
}

/**
 * Asked once where the keystore can't seal the key that links the devices ([Connect.askUnsealed]):
 * kept unencrypted, or only until NepTune closes. Over whatever screen is open.
 */
@Composable
internal fun TvUnsealedQuestion() {
    val asking by com.opentune.data.connect.Connect.askUnsealed.collectAsState()
    if (!asking) return
    val first = remember { androidx.compose.ui.focus.FocusRequester() }
    androidx.compose.ui.window.Dialog(onDismissRequest = {}) {
        Column(
            Modifier.width(640.dp).background(TvColors.SurfaceHigh, TvShapes.Card).padding(TvSpace.XL),
            verticalArrangement = Arrangement.spacedBy(TvSpace.L),
        ) {
            Text("Save your devices' key unencrypted?", style = TvType.Title, color = TvColors.Text)
            Text(
                "This device can't encrypt the key that links your devices. Save it unencrypted, or keep it only until NepTune closes and link your devices again next time.",
                style = TvType.Body, color = TvColors.TextDim,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(TvSpace.M)) {
                TvPillButton("Save it", { com.opentune.data.connect.Connect.keepUnsealed(true) }, primary = true, focusRequester = first)
                TvPillButton("Only until it closes", { com.opentune.data.connect.Connect.keepUnsealed(false) })
            }
        }
    }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
}
