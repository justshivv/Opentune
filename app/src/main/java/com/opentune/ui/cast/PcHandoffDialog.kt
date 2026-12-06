package com.opentune.ui.cast

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Laptop
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.opentune.data.PcHandoffClient
import com.opentune.data.Pills
import com.opentune.ui.components.FloatingCard
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import kotlinx.coroutines.launch

/**
 * Dialog to discover, pair (IP + 6-digit PIN), and send the current song to OpenTune Desktop on Wi-Fi.
 */
@Composable
fun PcHandoffDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val initial = remember { PcHandoffClient.load(context) }

    var host by remember { mutableStateOf(initial.host) }
    var pin by remember { mutableStateOf(initial.pin) }
    var pcName by remember { mutableStateOf(initial.name) }
    var pauseOnSend by remember { mutableStateOf(initial.pauseOnSend) }
    var scanning by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<List<PcHandoffClient.DiscoveredPc>>(emptyList()) }
    var status by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    fun saveCurrent() {
        PcHandoffClient.save(
            context,
            PcHandoffClient.SavedPc(
                host = host,
                port = PcHandoffClient.DEFAULT_PORT,
                pin = pin,
                name = pcName,
                pauseOnSend = pauseOnSend,
            ),
        )
    }

    fun scanWifi() {
        scope.launch {
            scanning = true
            status = null
            isError = false
            val list = PcHandoffClient.discover()
            found = list
            scanning = false
            if (list.isEmpty()) {
                status = "No PC found automatically. You can type the IP shown in OpenTune Desktop → Settings → Phone Handoff."
                isError = false
            } else if (host.isBlank()) {
                host = list.first().ip
                pcName = list.first().name
                status = "Found PC: ${list.first().name} (${list.first().ip})"
            }
        }
    }

    LaunchedEffect(Unit) {
        if (host.isBlank()) scanWifi()
    }

    FloatingCard(onDismiss = onDismiss, title = "Connect to PC", icon = Icons.Rounded.Laptop) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "Open OpenTune Desktop → Settings → Phone Handoff to view the IP and 6-digit PIN (both devices must be on the same Wi-Fi).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("PCs on your Wi-Fi", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                FilledTonalButton(onClick = ::scanWifi, enabled = !scanning) {
                    if (scanning) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Rounded.Refresh, null, Modifier.size(16.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(if (scanning) "Scanning..." else "Scan Wi-Fi")
                }
            }

            if (found.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    found.forEach { pc ->
                        val selected = pc.ip == host.trim()
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                                )
                                .clickable {
                                    host = pc.ip
                                    pcName = pc.name
                                    status = "Selected: ${pc.name} (${pc.ip})"
                                    isError = false
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.Laptop, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(pc.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                Text("${pc.ip}:${pc.port}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }

            OutlinedTextField(
                value = host,
                onValueChange = { host = it },
                label = { Text("PC IP address (e.g. 192.168.1.25)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = pin,
                onValueChange = { if (it.length <= 6 && it.all(Char::isDigit)) pin = it },
                label = { Text("6-digit PIN") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Pause on phone when sending", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Switch(checked = pauseOnSend, onCheckedChange = { pauseOnSend = it })
            }

            status?.let { msg ->
                Text(
                    msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    enabled = !busy && host.isNotBlank(),
                    onClick = {
                        saveCurrent()
                        scope.launch {
                            busy = true
                            val res = PcHandoffClient.ping(host)
                            busy = false
                            res.onSuccess { info ->
                                pcName = info.name
                                saveCurrent()
                                status = "Connected to ${info.name}"
                                isError = false
                            }.onFailure { err ->
                                status = "No response: ${err.message}"
                                isError = true
                            }
                        }
                    },
                ) {
                    Text("Test")
                }

                Button(
                    modifier = Modifier.weight(1.4f),
                    enabled = !busy && host.isNotBlank() && pin.length == 6,
                    onClick = {
                        saveCurrent()
                        scope.launch {
                            busy = true
                            val res = PcHandoffClient.sendCurrentPlayback(context)
                            busy = false
                            res.onSuccess { msg ->
                                Pills.info(msg, context)
                                onDismiss()
                            }.onFailure { err ->
                                status = err.message ?: "Could not send"
                                isError = true
                            }
                        }
                    },
                ) {
                    Icon(Icons.Rounded.Send, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Send song")
                }
            }

            if (host.isNotBlank() && pin.length == 6) {
                Spacer(Modifier.height(2.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        modifier = Modifier.weight(1f),
                        enabled = !busy,
                        onClick = {
                            saveCurrent()
                            scope.launch { PcHandoffClient.sendControl(context, "previous") }
                        },
                    ) {
                        Icon(Icons.Rounded.SkipPrevious, "Previous on PC", Modifier.size(18.dp))
                    }
                    FilledTonalButton(
                        modifier = Modifier.weight(1f),
                        enabled = !busy,
                        onClick = {
                            saveCurrent()
                            scope.launch { PcHandoffClient.sendControl(context, "play_pause") }
                        },
                    ) {
                        Icon(Icons.Rounded.PlayArrow, "Play/Pause on PC", Modifier.size(18.dp))
                    }
                    FilledTonalButton(
                        modifier = Modifier.weight(1f),
                        enabled = !busy,
                        onClick = {
                            saveCurrent()
                            scope.launch { PcHandoffClient.sendControl(context, "next") }
                        },
                    ) {
                        Icon(Icons.Rounded.SkipNext, "Next on PC", Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}
