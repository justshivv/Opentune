package com.opentune.ui.cast

import com.opentune.ui.theme.AppShapes

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import com.opentune.ui.theme.Icon
import androidx.compose.material3.MaterialTheme
import com.opentune.ui.theme.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import com.opentune.cast.Cast
import com.opentune.cast.CastTarget
import com.opentune.cast.MaServer
import com.opentune.ui.components.FloatingCard
import com.opentune.ui.components.rememberHaptics
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

/**
 * Picks a device to play on: Music Assistant players, then Chromecasts and DLNA
 * renderers (smart TVs, network speakers, Kodi, VLC) on the same Wi-Fi. While
 * casting, it shows where, the device's volume and a way to stop.
 */
@Composable
fun CastSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val haptics = rememberHaptics()
    val devices by Cast.devices.collectAsState()
    val scanning by Cast.scanning.collectAsState()
    val session by Cast.session.collectAsState()
    val recentSaved by com.opentune.cast.RecentCasts.list.collectAsState()
    val server by MaServer.address.collectAsState()
    val signedIn by MaServer.hasToken.collectAsState()
    LifecycleStartEffect(context) {
        val discovery = Cast.openDiscovery(context)
        onStopOrDispose { discovery.close() }
    }
    // Devices come in after it has opened: its height isn't capped by what was there then.
    FloatingCard(onDismiss = onDismiss, title = "Play on", icon = ImageVector.vectorResource(AppIcons.Cast), expandable = true, fullFraction = 1f, fitContent = false) {
        Column(Modifier.verticalScroll(rememberScrollState()).animateContentSize().padding(bottom = 12.dp)) {
            session?.let { s ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 6.dp)
                        .clip(AppShapes.large)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f))
                        .padding(16.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                            if (s.receiver == null) {
                                CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp)
                            } else {
                                Icon(ImageVector.vectorResource(AppIcons.CastConnected), null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(30.dp))
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(s.target.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                if (s.receiver == null) "Connecting…" else "Playing here",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        FilledTonalButton(onClick = { haptics.press(); Cast.disconnect() }) { Text("Stop") }
                    }
                    val receiver = s.receiver
                    if (receiver != null) {
                        com.opentune.ui.player.VolumeBar(Modifier.padding(top = 8.dp))
                    }
                }
            }
            // The devices last cast to, at once and above the rest. Each can be cast to once the
            // search has found it, at the address it has now; never at the one kept.
            val recent = remember(recentSaved, devices, session, server, signedIn) {
                com.opentune.cast.RecentCasts.shown(devices, session?.target?.id, recentSaved)
            }
            val recentIds = recent.mapTo(HashSet()) { it.target.id }
            val assistant = devices.filter { it.kind == CastTarget.Kind.MUSIC_ASSISTANT && it.id !in recentIds }
            val others = devices.filter { it.kind != CastTarget.Kind.MUSIC_ASSISTANT && it.id !in recentIds }
            if (recent.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(ImageVector.vectorResource(AppIcons.History), null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Recent", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                recent.forEach { (d, found) ->
                    // Not found by a search that has finished: it may be off, or on another network.
                    val note = when {
                        found -> null
                        scanning -> "Looking for it…"
                        else -> "Not found just now"
                    }
                    DeviceRow(d, false, note = note, enabled = found) {
                        haptics.press()
                        Cast.connect(context, d)
                    }
                }
            }
            if (assistant.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(ImageVector.vectorResource(AppIcons.Dns), null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        listOf("Music Assistant", assistant.first().host).filter { it.isNotBlank() }.joinToString(" · "),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                assistant.forEach { d ->
                    DeviceRow(d, session?.target?.id == d.id) {
                        haptics.press()
                        if (session?.target?.id != d.id) Cast.connect(context, d)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (assistant.isEmpty()) "Devices on your Wi-Fi" else "Other devices on your Wi-Fi",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (scanning) {
                    Radar(Modifier.size(28.dp))
                } else {
                    TextButton(onClick = { haptics.tick(); Cast.scan(context) }) {
                        Icon(ImageVector.vectorResource(AppIcons.Refresh), null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Search again")
                    }
                }
            }
            others.forEach { d ->
                DeviceRow(d, session?.target?.id == d.id) {
                    haptics.press()
                    if (session?.target?.id != d.id) Cast.connect(context, d)
                }
            }
            AnimatedVisibility(assistant.isEmpty() && others.isEmpty(), enter = fadeIn(), exit = fadeOut()) {
                Text(
                    if (scanning) "Looking for TVs, speakers and Chromecasts…" else "Nothing found. The device needs to be on and on the same Wi-Fi as this phone.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 14.dp),
                )
            }
        }
    }
}

@Composable
private fun DeviceRow(device: CastTarget, current: Boolean, note: String? = null, enabled: Boolean = true, onClick: () -> Unit) {
    val tv = device.kind == CastTarget.Kind.DLNA && Regex("tv|bravia|samsung|lg|webos|tizen|android", RegexOption.IGNORE_CASE).containsMatchIn(device.name + " " + device.model.orEmpty())
    val icon = when {
        device.kind == CastTarget.Kind.CHROMECAST && device.model?.contains("speaker", true) != true && device.model?.contains("home", true) != true && device.model?.contains("nest audio", true) != true -> ImageVector.vectorResource(AppIcons.Cast)
        tv -> ImageVector.vectorResource(AppIcons.Tv)
        else -> ImageVector.vectorResource(AppIcons.Speaker)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(AppShapes.medium)
            .clickable(enabled = enabled, onClick = onClick)
            .alpha(if (enabled) 1f else 0.5f)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(42.dp).clip(CircleShape).background(
                if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
            ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = if (current) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(device.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull(note, device.model, when (device.kind) {
                    CastTarget.Kind.CHROMECAST -> "Chromecast"
                    CastTarget.Kind.DLNA -> "DLNA"
                    CastTarget.Kind.MUSIC_ASSISTANT -> "Music Assistant"
                }).distinct().joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Rings spreading from a dot while the search runs. */
@Composable
private fun Radar(modifier: Modifier) {
    val t by rememberInfiniteTransition(label = "radar").animateFloat(0f, 1f, infiniteRepeatable(tween(1_600, easing = LinearEasing), RepeatMode.Restart), label = "ring")
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val r = size.minDimension / 2f
        for (k in 0..1) {
            val p = (t + k * 0.5f) % 1f
            drawCircle(color.copy(alpha = (1f - p) * 0.8f), r * (0.25f + 0.75f * p), center, style = Stroke(1.5.dp.toPx()))
        }
        drawCircle(color, r * 0.18f, Offset(center.x, center.y))
    }
}

/** Whether a cast is on, for icons that light up while it is. */
@Composable
fun castingTo(): String? = Cast.session.collectAsState().value?.target?.name
