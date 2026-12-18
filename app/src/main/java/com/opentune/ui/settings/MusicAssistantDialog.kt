package com.opentune.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.opentune.cast.Cast
import com.opentune.cast.MaClient
import com.opentune.cast.MaServer
import com.opentune.ui.components.FloatingDialog
import com.opentune.ui.components.SheetButton
import com.opentune.ui.theme.Text
import kotlinx.coroutines.launch

/**
 * Connects a Music Assistant server, so its players (and the speakers Home Assistant
 * knows) show in Play on. With none set, the servers found on the Wi-Fi are there to pick
 * from; the access token is made in Music Assistant's settings and kept encrypted on this phone.
 * The saved token stays with its server: another address needs its token typed in.
 */
@Composable
fun MusicAssistantDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val set by MaServer.address.collectAsState()
    val found by MaServer.found.collectAsState()
    val saved by MaServer.hasToken.collectAsState()
    var address by remember { mutableStateOf(MaServer.address.value.orEmpty()) }
    // Only the server the token was saved with keeps it; another address needs its own.
    val tokenKept = saved && MaServer.keepsToken(address)
    val url = MaClient.wsUrlOrNull(address)
    val needsWss = url != null && !MaClient.secureEnough(url)
    var token by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var report by remember(address, token) { mutableStateOf<MaServer.Report?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { if (MaServer.address.value == null) Cast.findServers(context) }

    FloatingDialog(
        onDismissRequest = onDismiss,
        title = { Text("Music Assistant") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Play on the speakers Music Assistant runs, and Home Assistant sees what's playing. " +
                        "Make a long-lived access token in Music Assistant's settings and paste it here.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    address, { address = it; error = null },
                    enabled = !busy,
                    label = { Text("Server") },
                    placeholder = { Text("homeassistant.local:8095") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (set == null && address.isBlank() && found.isNotEmpty()) {
                    Text("Found on your Wi-Fi", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    found.forEach { server -> TextButton(onClick = { address = server.address }) { Text(server.address) } }
                }
                OutlinedTextField(
                    token, { token = it; error = null },
                    enabled = !busy,
                    label = { Text(if (tokenKept) "Access token (saved)" else "Access token") },
                    placeholder = { if (tokenKept) Text("Leave empty to keep the saved one") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (url != null && "://" !in address && !MaClient.cleartext(url) && '.' !in address.substringBefore(':')) {
                    Text(com.opentune.i18n.Tr.t("Short server names now use secure WebSockets. For a local server without TLS, use its .local name or private IP address."),
                        style = MaterialTheme.typography.bodySmall)
                }
                if (needsWss) {
                    Text(MaServer.Problem.NEEDS_WSS.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                } else if (url != null && MaClient.cleartext(url)) {
                    Text(
                        // In Tr.t, so it's found for translating: a text with an address in it isn't otherwise.
                        com.opentune.i18n.Tr.t("Over ws:// the token crosses your Wi-Fi unencrypted. Use a wss:// address if your server has one."),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SheetButton("Test connection", loading = busy, enabled = !busy && !needsWss && address.isNotBlank() && (token.isNotBlank() || tokenKept), onClick = {
                    busy = true
                    error = null
                    report = null
                    scope.launch {
                        MaServer.test(address, token.ifBlank { null })
                            .onSuccess { report = it }
                            .onFailure { error = it.message ?: com.opentune.i18n.Tr.t("Couldn't connect") }
                        busy = false
                    }
                })
                report?.let { r ->
                    val summary = com.opentune.i18n.Tr.f("Music Assistant {0} · {1} players", r.version, r.players) + " · " +
                        com.opentune.i18n.Tr.t(if (r.youTubeMusic) "YouTube Music ready" else "No YouTube Music: songs play through this phone")
                    Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Text(
                    "Test on your home Wi-Fi before saving. The token is stored encrypted.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            SheetButton(
                text = "Save",
                enabled = !busy && report != null,
                onClick = {
                    val verified = report ?: return@SheetButton
                    val problem = MaServer.save(address, token.ifBlank { null }, verified)
                    if (problem == null) onDismiss() else error = com.opentune.i18n.Tr.t(problem.message)
                },
            )
        },
        dismissButton = { SheetButton("Cancel", onClick = onDismiss, closes = true) },
    )
}
