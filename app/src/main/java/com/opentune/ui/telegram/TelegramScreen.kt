package com.opentune.ui.telegram

import com.opentune.ui.theme.AppShapes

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.opentune.data.telegram.Telegram
import com.opentune.data.telegram.TelegramCache
import com.opentune.data.telegram.TelegramCacheSettings
import com.opentune.data.telegram.TelegramProblem
import com.opentune.data.telegram.TelegramState
import com.opentune.data.telegram.TgChat
import com.opentune.data.telegram.TgChatKind
import com.opentune.data.telegram.TgConnection
import com.opentune.i18n.Tr
import com.opentune.ui.components.FloatingDialog
import com.opentune.ui.components.MessageState
import com.opentune.ui.components.NavRow
import com.opentune.ui.components.PageHeader
import com.opentune.ui.components.PillSegmented
import com.opentune.ui.components.SectionHeader
import com.opentune.ui.components.SettingRow
import com.opentune.ui.components.SheetButton
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Telegram's own blue, for its mark. */
internal val TelegramBlue = Color(0xFF2AABEE)

/** Where the API ID and hash are made. */
const val TELEGRAM_APPS_URL = "https://my.telegram.org/apps"

/**
 * Telegram as a music source: connecting it (the listener's own API ID and hash, then Telegram's
 * sign-in), the chats music is read from, and the cache songs stream into.
 */
@Composable
fun TelegramScreen(contentPadding: PaddingValues, onBack: () -> Unit, onPickChats: () -> Unit, onOpenLibrary: () -> Unit) {
    val state by Telegram.state.collectAsState()
    val problem by Telegram.problem.collectAsState()
    val busy by Telegram.busy.collectAsState()
    val connection by Telegram.connection.collectAsState()
    LazyColumn(contentPadding = contentPadding, modifier = Modifier.fillMaxSize()) {
        item { PageHeader("Telegram", onBack = onBack) }
        when (val s = state) {
            TelegramState.Unavailable -> item {
                MessageState(ImageVector.vectorResource(AppIcons.CloudOff), "Telegram isn't available on this device", Modifier.padding(top = 24.dp),
                    message = "This build of NepTune doesn't include the Telegram client for this device's processor.")
            }
            TelegramState.NeedsKeys -> item { KeysStep(problem, busy) }
            TelegramState.Starting -> item { Waiting(if (connection == TgConnection.WAITING_FOR_NETWORK) "Waiting for a connection…" else "Connecting to Telegram…") }
            TelegramState.EnterPhone -> item { PhoneStep(problem, busy, connection) }
            is TelegramState.EnterCode -> item { CodeStep(s, problem, busy) }
            is TelegramState.EnterPassword -> item { PasswordStep(s, problem, busy) }
            is TelegramState.ScanQr -> item { QrStep(s) }
            TelegramState.NoAccount -> item {
                StartOver("This number has no Telegram account", "NepTune doesn't make Telegram accounts. Sign up in the Telegram app, then come back.")
            }
            TelegramState.FinishInTelegram -> item {
                StartOver("Telegram needs one more step", "Telegram is asking for something only its own app can do, like adding an email address. Finish signing in there first, then try again here.")
            }
            TelegramState.SigningOut -> item { Waiting("Signing out and deleting Telegram's data from this phone…") }
            is TelegramState.Ready -> connectedItems(s, onPickChats, onOpenLibrary)
        }
    }
}

@Composable
private fun StepColumn(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
}

@Composable
private fun TelegramMark(size: androidx.compose.ui.unit.Dp = 56.dp) {
    Box(Modifier.size(size).clip(CircleShape).background(TelegramBlue), contentAlignment = Alignment.Center) {
        Icon(ImageVector.vectorResource(AppIcons.Send), null, tint = Color.White, modifier = Modifier.size(size * 0.5f))
    }
}

@Composable
private fun ProblemText(problem: TelegramProblem?) {
    val text = problem?.let { problemText(it) } ?: return
    Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}

/** What went wrong, plainly. */
internal fun problemText(p: TelegramProblem): String = when (p) {
    TelegramProblem.WrongCode -> Tr.t("That code isn't right. Check it and try again.")
    TelegramProblem.CodeExpired -> Tr.t("That code has expired. Ask for a new one.")
    TelegramProblem.WrongPassword -> Tr.t("That password isn't right.")
    TelegramProblem.BadPhoneNumber -> Tr.t("Telegram didn't accept that number. Include the country code, like +44.")
    TelegramProblem.BadKeys -> Tr.t("That API ID and hash weren't accepted. Copy them again from my.telegram.org: the ID is a number, the hash 32 letters and digits.")
    is TelegramProblem.FloodWait -> if (p.seconds > 0) Tr.f("Too many tries. Telegram asks you to wait {0} before trying again.", waitText(p.seconds))
        else Tr.t("Too many tries. Wait a while before trying again.")
    TelegramProblem.Network -> Tr.t("Couldn't reach Telegram. Check your connection and try again.")
    TelegramProblem.CantStoreKeys -> Tr.t("This phone couldn't keep your keys encrypted, so they weren't kept. Try again.")
    is TelegramProblem.Other -> Tr.f("Telegram said: {0}", p.message)
}

internal fun waitText(seconds: Int): String = when {
    seconds < 90 -> Tr.f("{0} seconds", seconds)
    seconds < 90 * 60 -> Tr.f("{0} minutes", (seconds + 59) / 60)
    else -> Tr.f("{0} hours", (seconds + 3599) / 3600)
}

@Composable
private fun KeysStep(problem: TelegramProblem?, busy: Boolean) {
    var apiId by rememberSaveable { mutableStateOf("") }
    var apiHash by rememberSaveable { mutableStateOf("") }
    val links = LocalUriHandler.current
    StepColumn {
        TelegramMark()
        Text("Play music from your Telegram chats", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(
            "Pick chats, such as Saved Messages, and the music in them becomes a library here. Songs stream from Telegram as they play; nothing is downloaded in full first.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "Telegram asks every app that signs in to have its own API ID and hash. Make yours at my.telegram.org: sign in with your number, open API development tools, create an app (any name), and copy the two values here.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(onClick = { runCatching { links.openUri(TELEGRAM_APPS_URL) } }) {
            Icon(ImageVector.vectorResource(AppIcons.OpenInNew), null, Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
            Text("Open my.telegram.org")
        }
        OutlinedTextField(
            apiId, { apiId = it.filter(Char::isDigit) },
            label = { Text("API ID") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            apiHash, { apiHash = it.trim() },
            label = { Text("API hash") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        ProblemText(problem)
        Button(onClick = { Telegram.connect(apiId, apiHash) }, enabled = !busy && apiId.isNotBlank() && apiHash.isNotBlank(), modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text("Continue")
        }
        Text(
            "Your API hash, and the key Telegram's data on this phone is encrypted with, are stored encrypted with a key that never leaves this phone. NepTune only reads the chats you pick: it never sends messages, joins chats or changes anything in your account.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun PhoneStep(problem: TelegramProblem?, busy: Boolean, connection: TgConnection?) {
    var phone by rememberSaveable { mutableStateOf("") }
    StepColumn {
        TelegramMark()
        Text("Your phone number", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text("The one your Telegram account uses, with its country code. Telegram sends you a code to sign in.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(
            phone, { phone = it }, label = { Text("Phone number") }, placeholder = { Text("+44 7700 900123") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), modifier = Modifier.fillMaxWidth(),
        )
        ProblemText(problem)
        if (connection == TgConnection.WAITING_FOR_NETWORK) Text("Waiting for a connection…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick = { Telegram.submitPhone(phone) }, enabled = !busy && phone.isNotBlank(), modifier = Modifier.fillMaxWidth().height(52.dp)) {
            if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Text("Send code")
        }
        TextButton(onClick = { Telegram.useQrCode() }, enabled = !busy) { Text("Sign in with a QR code from another device instead") }
        StartOverButton()
    }
}

@Composable
private fun CodeStep(s: TelegramState.EnterCode, problem: TelegramProblem?, busy: Boolean) {
    var code by rememberSaveable { mutableStateOf("") }
    StepColumn {
        TelegramMark()
        Text("Enter the code", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(
            if (s.viaTelegram) "Telegram sent it as a message to your Telegram app on another device." else "Telegram sent it to your number.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            code, { code = it.filter(Char::isDigit).take(if (s.length > 0) s.length else 8) }, label = { Text("Code") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), modifier = Modifier.fillMaxWidth(),
        )
        ProblemText(problem)
        Button(onClick = { Telegram.submitCode(code) }, enabled = !busy && code.isNotBlank(), modifier = Modifier.fillMaxWidth().height(52.dp)) {
            if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Text("Sign in")
        }
        if (s.canResend) TextButton(onClick = { Telegram.resendCode() }, enabled = !busy) { Text("Send the code another way") }
        StartOverButton()
    }
}

@Composable
private fun PasswordStep(s: TelegramState.EnterPassword, problem: TelegramProblem?, busy: Boolean) {
    var password by remember { mutableStateOf("") }
    StepColumn {
        TelegramMark()
        Text("Two-step verification", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text("Your account has a password as well. It goes only to Telegram; NepTune doesn't keep it.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(
            password, { password = it }, label = { Text("Password") }, singleLine = true,
            supportingText = s.hint.takeIf { it.isNotBlank() }?.let { hint -> { Text(Tr.f("Hint: {0}", hint)) } },
            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        ProblemText(problem)
        Button(onClick = { Telegram.submitPassword(password) }, enabled = !busy && password.isNotEmpty(), modifier = Modifier.fillMaxWidth().height(52.dp)) {
            if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Text("Sign in")
        }
        StartOverButton()
    }
}

@Composable
private fun QrStep(s: TelegramState.ScanQr) {
    StepColumn {
        Text("Scan with Telegram", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text("On another device where Telegram is signed in: Settings › Devices › Link Desktop Device, then scan this code.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Box(Modifier.size(240.dp).clip(AppShapes.medium).background(Color.White).padding(16.dp)) {
                com.opentune.ui.together.QrCode(s.link, Modifier.fillMaxSize())
            }
        }
        StartOverButton()
    }
}

@Composable
private fun Waiting(text: String) {
    Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        com.opentune.ui.theme.AppLoading()
        Text(text, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        StartOverButton()
    }
}

@Composable
private fun StartOver(title: String, message: String) {
    StepColumn {
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        StartOverButton()
    }
}

/** Back to the API ID and hash, deleting what this sign-in left on the phone. */
@Composable
private fun StartOverButton() {
    TextButton(onClick = { Telegram.signOut() }) { Text("Start over", color = MaterialTheme.colorScheme.error) }
}

private fun androidx.compose.foundation.lazy.LazyListScope.connectedItems(s: TelegramState.Ready, onPickChats: () -> Unit, onOpenLibrary: () -> Unit) {
    item(key = "account") {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            TelegramMark(48.dp)
            Column(Modifier.padding(start = 16.dp).weight(1f)) {
                Text(s.name.ifBlank { Tr.t("Signed in") }, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("Connected to Telegram, read-only", style = MaterialTheme.typography.bodyMedium, color = Color(0xFF2FA35B))
            }
        }
    }
    item(key = "sources") { SourcesSection(onPickChats, onOpenLibrary) }
    item(key = "cache") { CacheSection() }
    item(key = "sign-out") {
        var confirm by remember { mutableStateOf(false) }
        SectionHeader("Account")
        NavRow("Sign out of Telegram", { confirm = true }, summary = "Logs this device out and deletes Telegram's data, your Telegram library and the stored keys from this phone",
            icon = ImageVector.vectorResource(AppIcons.Logout))
        if (confirm) FloatingDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Sign out of Telegram?") },
            text = { Text("Your Telegram songs leave the library here. The music stays in your chats.") },
            confirmButton = { SheetButton("Sign out", onClick = { confirm = false; Telegram.signOut() }) },
            dismissButton = { SheetButton("Cancel", onClick = { confirm = false }, closes = true) },
        )
    }
}

@Composable
private fun SourcesSection(onPickChats: () -> Unit, onOpenLibrary: () -> Unit) {
    val library by Telegram.library.collectAsState()
    val syncing by Telegram.syncing.collectAsState()
    val reading by Telegram.reading.collectAsState()
    SectionHeader("Music sources")
    if (library.sources.isEmpty()) {
        Text("Pick the chats to play music from. Only audio files are read: music messages, and files such as FLAC, MP3, M4A, Ogg, Opus and WAV.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp))
    }
    library.sources.forEach { source ->
        val count = library.tracks.count { t -> t.refs.any { it.chatId == source.chatId } }
        val skipped = source.skipped.values.sum()
        val status = listOfNotNull(
            com.opentune.ui.library.songCount(count),
            if (!source.scanned) Tr.t("not read to the end yet") else null,
            if (skipped > 0) Tr.f("{0} skipped ({1}): NepTune can't play these formats", skipped, source.skipped.keys.sorted().joinToString(", ")) else null,
        ).joinToString(" · ")
        SettingRow(source.title, summary = status, icon = ImageVector.vectorResource(chatIcon(source.kind)))
    }
    syncing?.let { p ->
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
            Text(Tr.f("Reading {0}… {1} new songs", p.chat, p.newSongs), style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(progress = { if (p.chats == 0) 0f else p.chatsDone / p.chats.toFloat() }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
        }
    }
    reading?.let { p ->
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
            Text(Tr.f("Reading tags and covers… {0} of {1}", p.done, p.total), style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(progress = { if (p.total == 0) 0f else p.done / p.total.toFloat() }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
        }
    }
    NavRow("Choose chats", onPickChats, summary = "Saved Messages, private chats, groups and channels you're in", icon = ImageVector.vectorResource(AppIcons.Chat))
    if (library.sources.isNotEmpty()) {
        NavRow("Open your Telegram library", onOpenLibrary, summary = com.opentune.ui.library.songCount(library.tracks.size), icon = ImageVector.vectorResource(AppIcons.LibraryMusic))
        NavRow("Sync now", { Telegram.syncInBackground() }, summary = "Looks for music added since the last sync", icon = ImageVector.vectorResource(AppIcons.Sync), busy = syncing != null)
        NavRow("Check every chat again", { Telegram.syncInBackground(full = true) }, summary = "Reads each chat to the end and drops songs no longer there",
            icon = ImageVector.vectorResource(AppIcons.Refresh), busy = syncing != null)
    }
}

internal fun chatIcon(kind: TgChatKind): Int = when (kind) {
    TgChatKind.SAVED -> AppIcons.BookmarkAdd
    TgChatKind.PRIVATE -> AppIcons.Person
    TgChatKind.GROUP -> AppIcons.Groups
    TgChatKind.CHANNEL -> AppIcons.Podcasts
}

/** The cache's limit and auto-clear, and Clear now with the size used. */
@Composable
private fun CacheSection() {
    val context = LocalContext.current
    val library by Telegram.library.collectAsState()
    val settings = library.cache
    val scope = rememberCoroutineScope()
    var used by remember { mutableLongStateOf(-1L) }
    var clearing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { used = withContext(Dispatchers.IO) { Telegram.cacheSize() } ?: -1L }
    SectionHeader("Cache")
    val steps = TelegramCache.LIMITS_MB
    var draft by remember(settings.limitMb) { mutableFloatStateOf(steps.indexOf(settings.limitMb).coerceAtLeast(0).toFloat()) }
    SettingRow(
        "Storage limit",
        summary = "Songs played are kept for instant replays and seeking, up to this size; the least recently played go first",
        icon = ImageVector.vectorResource(AppIcons.Storage),
        trailing = { Text(limitText(steps[draft.toInt().coerceIn(0, steps.lastIndex)]), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Normal) },
        below = {
            Slider(
                value = draft,
                onValueChange = { draft = it },
                onValueChangeFinished = { Telegram.setCache(settings.copy(limitMb = steps[draft.toInt().coerceIn(0, steps.lastIndex)])) },
                valueRange = 0f..steps.lastIndex.toFloat(),
                steps = steps.size - 2,
            )
        },
    )
    SettingRow(
        "Clear songs not played for",
        summary = "Kept until the limit needs the room, or cleared after this long unplayed",
        icon = ImageVector.vectorResource(AppIcons.Schedule),
        below = {
            PillSegmented(TelegramCache.CLEAR_AFTER_DAYS, settings.clearAfterDays, ::clearAfterText, { d -> Telegram.setCache(settings.copy(clearAfterDays = d)) })
        },
    )
    NavRow(
        "Clear cache now",
        {
            clearing = true
            scope.launch {
                used = withContext(Dispatchers.IO) { Telegram.clearCache() } ?: used
                clearing = false
            }
        },
        summary = if (used >= 0) Tr.f("Using {0}. Songs playing or queued are kept.", android.text.format.Formatter.formatShortFileSize(context, used)) else "Songs playing or queued are kept",
        icon = ImageVector.vectorResource(AppIcons.DeleteSweep),
        busy = clearing,
    )
}

internal fun limitText(mb: Int): String = when {
    mb == 0 -> Tr.t("No limit")
    mb >= 1024 -> Tr.f("{0} GB", mb / 1024)
    else -> Tr.f("{0} MB", mb)
}

internal fun clearAfterText(days: Int): String = when (days) {
    0 -> "Never"
    1 -> "1 day"
    else -> Tr.f("{0} days", days)
}

/** Picking the chats music is read from: Saved Messages first, then private chats, groups and channels. */
@Composable
fun TelegramChatPicker(contentPadding: PaddingValues, onBack: () -> Unit) {
    val library by Telegram.library.collectAsState()
    var chats by remember { mutableStateOf<List<TgChat>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf(library.sources.map { it.chatId }.toSet()) }
    var query by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(Unit) {
        val got = runCatching { withContext(Dispatchers.IO) { Telegram.chats() } }
        chats = got.getOrNull()
        failed = got.isFailure
    }
    Column(Modifier.fillMaxSize().padding(contentPadding)) {
        PageHeader("Choose chats", onBack = onBack, actions = {
            Button(onClick = {
                val all = chats.orEmpty()
                // Chats picked before but not listed now (left, or beyond the list) stay picked.
                val known = all.associateBy { it.id }
                val kept = library.sources.filter { it.chatId in picked && it.chatId !in known }.map { TgChat(it.chatId, it.title, it.kind) }
                Telegram.setSources(all.filter { it.id in picked } + kept)
                onBack()
            }, enabled = chats != null) { Text("Save") }
        })
        val list = chats
        when {
            failed -> MessageState(ImageVector.vectorResource(AppIcons.CloudOff), "Couldn't load your chats", message = "Check your connection and try again.")
            list == null -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { com.opentune.ui.theme.AppLoading() }
            else -> {
                com.opentune.ui.browse.ListSearchField(query, { query = it }, { query = "" }, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                val shown = list.filter { query.isBlank() || it.title.contains(query.trim(), ignoreCase = true) }
                LazyColumn(Modifier.fillMaxSize()) {
                    TgChatKind.entries.forEach { kind ->
                        val these = shown.filter { it.kind == kind }
                        if (these.isEmpty()) return@forEach
                        if (kind != TgChatKind.SAVED) item(key = "h-$kind") {
                            SectionHeader(when (kind) { TgChatKind.PRIVATE -> "Private chats"; TgChatKind.GROUP -> "Groups"; else -> "Channels" })
                        }
                        items(these, key = { it.id }) { chat ->
                            val on = chat.id in picked
                            Row(
                                Modifier.fillMaxWidth().clickable { picked = if (on) picked - chat.id else picked + chat.id }.padding(horizontal = 16.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.size(44.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
                                    Icon(ImageVector.vectorResource(chatIcon(chat.kind)), null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(22.dp))
                                }
                                Text(chat.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(horizontal = 14.dp))
                                Checkbox(checked = on, onCheckedChange = { picked = if (it) picked + chat.id else picked - chat.id })
                            }
                        }
                    }
                }
            }
        }
    }
}
