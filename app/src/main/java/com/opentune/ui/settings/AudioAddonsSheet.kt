package com.opentune.ui.settings

import com.opentune.ui.theme.AppShapes

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import com.opentune.ui.theme.Text
import com.opentune.ui.theme.Icon
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.opentune.data.addons.*
import com.opentune.data.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

/**
 * Where a dragged source belongs, given each row's height, where it started and where its
 * top is now. It passes a row above once its top edge is above that row's middle, and a row
 * below once its bottom edge is past that row's middle. Edges, not its centre: the drag
 * stops at the list's top, so a row a little taller than the first one (by a divider, or a
 * status that wraps) could never get its centre above the first row's and stayed second.
 */
internal fun sourceDropIndex(heights: List<Int>, from: Int, top: Float): Int {
    if (from !in heights.indices) return from
    val bottom = top + heights[from]
    var cursor = 0f
    var target = from
    heights.forEachIndexed { position, h ->
        val middle = cursor + h / 2f
        if (position < from && top < middle) target = minOf(target, position)
        if (position > from && bottom > middle) target = maxOf(target, position)
        cursor += h
    }
    return target
}

/** How a source is doing, as a coloured dot beside its status line. */
private enum class Tone { Good, Waiting, Off, Bad }

/**
 * Audio sources, as a settings page of its own: the lossless sources in
 * the order they're tried, then the two that are always there, then
 * adding your own and the community registry. The page around it — its
 * title and back button, the scroll, the move in and out, and search
 * finding its row on Audio quality — is the settings pages' own; this
 * is only its cards, in their groups and rows.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AudioSourcesContent() {
    val addons by AddonStore.addons.collectAsState()
    val playback by AppSettings.playback.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val rowHeights = remember { mutableStateMapOf<String, Int>() }
    var draggingKey by remember { mutableStateOf<String?>(null) }
    var draggedTop by remember { mutableFloatStateOf(0f) }
    val availability by AddonRefresh.availability.collectAsState()
    val health by com.opentune.data.addons.AddonHealthStore.stats.collectAsState()
    val scope = rememberCoroutineScope()
    val haptics = com.opentune.ui.components.rememberHaptics()
    var expanded by remember { mutableStateOf<String?>(null) }
    var checks by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var input by remember { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var addError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(adding) { if (adding) addError = null }
    LaunchedEffect(Unit) { AddonRefresh.refresh() }
    val c = MaterialTheme.colorScheme
    if (adding) AddSourceCard(
        input = input,
        onInput = { input = it.take(2048) },
        working = working,
        onDismiss = { if (!working) adding = false },
        onAdd = { scope.launch {
            working = true
            addError = null
            try {
                val base = AddonProtocol.normalize(input)
                AddonStore.add(base, AddonClient.forBase(base).manifest())
                input = ""
                adding = false
                notice = "Source added"
            } catch (e: CancellationException) { throw e }
            catch (e: AddonHttp.Failure) { addError = com.opentune.i18n.Tr.f("The service answered with HTTP {0}. Check the link, or try again later.", e.status) }
            catch (e: IllegalArgumentException) { addError = e.message?.takeIf { it.isNotBlank() && it.length < 120 } ?: "That link can't be used. It needs HTTPS, or http on this device." }
            catch (_: Exception) { addError = "Couldn't read this source. Check the link and your connection." }
            finally { working = false }
        } },
        error = addError,
    )
    Column {
        Text(
            "Music starts straight away, then NepTune looks for a better copy. Lossless quality checks your sources from the top down.",
            style = MaterialTheme.typography.bodyLarge, color = c.onSurfaceVariant,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp),
        )
        notice?.let {
            Row(
                Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp).fillMaxWidth().clip(AppShapes.medium)
                    .background(c.secondaryContainer).clickable { notice = null }.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(ImageVector.vectorResource(AppIcons.Info), null, tint = c.onSecondaryContainer, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Text(it, style = MaterialTheme.typography.bodyMedium, color = c.onSecondaryContainer, modifier = Modifier.weight(1f))
                Icon(ImageVector.vectorResource(AppIcons.Close), "Dismiss", tint = c.onSecondaryContainer, modifier = Modifier.size(18.dp))
            }
        }

        com.opentune.ui.components.GroupLabel("Lossless, in order")
        com.opentune.ui.components.GroupCard {
            if (addons.isEmpty()) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(ImageVector.vectorResource(AppIcons.Extension), null, tint = c.onSurfaceVariant, modifier = Modifier.size(32.dp))
                    Spacer(Modifier.height(10.dp))
                    Text("No lossless sources yet", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("Add one with its URL. Until then, songs play from the sources below.", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp))
                }
            }
            val cardShape = AppShapes.large
            addons.forEachIndexed { index, addon ->
                key(addon.key) {
                    val top = addons.take(index).sumOf { rowHeights[it.key] ?: 100 }.toFloat()
                    val dragging = draggingKey == addon.key
                    val visualTop by animateFloatAsState(
                        targetValue = if (dragging) draggedTop else top,
                        animationSpec = if (dragging || ui.reduceAnimation) snap() else spring(dampingRatio = 1f, stiffness = 450f),
                        label = "Source position",
                    )
                    val lift by animateFloatAsState(
                        if (dragging) 1f else 0f,
                        animationSpec = if (ui.reduceAnimation) snap() else spring(dampingRatio = 1f),
                        label = "Source lift",
                    )
                    val blocked = addon.manifest.outputRequired && !AddonStore.outputAllowed()
                    val paused = com.opentune.data.addons.AddonResolver.paused(addon.key)
                    val checked = checks[addon.key]
                    val status = when {
                        addon.ownerOff -> "Turned off by the admin for now"
                        availability[addon.key] == false -> "Service unavailable"
                        checked != null -> checked
                        paused -> "Paused by its owner for now"
                        blocked -> "Needs a supported wired, USB or HDMI output"
                        !addon.enabled -> "Off"
                        else -> com.opentune.i18n.Tr.f("Lossless · {0}", if (addon.manifest.downloads) "streaming & downloads" else "streaming only")
                    }
                    val tone = when {
                        addon.ownerOff || availability[addon.key] == false -> Tone.Bad
                        checked != null -> if (checked.startsWith("Available")) Tone.Good else if (checked.startsWith("Checking")) Tone.Off else Tone.Bad
                        paused || blocked -> Tone.Waiting
                        !addon.enabled -> Tone.Off
                        else -> Tone.Good
                    }
                    val on = addon.enabled && !addon.ownerOff
                    // The official add-on, while on, wears its own card: a deep AerTune
                    // gradient with a fine light edge, apart from every other source.
                    val official = on && FirstPartyAddonAuth.isAerTune(addon.base)
                    val officialLight = c.background.luminance() > 0.5f
                    Column(Modifier.fillMaxWidth()
                        .onSizeChanged { rowHeights[addon.key] = it.height }
                        .zIndex(if (dragging) 1f else 0f)
                        .offset { IntOffset(0, ((if (dragging) draggedTop else visualTop) - top).roundToInt()) }
                        .graphicsLayer {
                            shadowElevation = 10.dp.toPx() * lift
                            shape = cardShape
                            clip = false
                        }
                        .then(
                            if (official) Modifier
                                .clip(AppShapes.large)
                                .background(Brush.horizontalGradient(if (officialLight) listOf(Color(0xFFE6E1FF), Color(0xFFDCD4FF), Color(0xFFCFC4FF)) else listOf(Color(0xFF171430), Color(0xFF1E1A40), Color(0xFF241F4A))))
                            else Modifier.background(
                                // Only a row being dragged has a card of its own, lifted off the list. At rest
                                // the rows sit on the group's card (on the page itself in the Poster layout),
                                // so no row shows its own rounded corners against the next.
                                if (dragging || lift > 0f) c.surfaceContainerHighest.copy(alpha = lift.coerceIn(0f, 1f)) else Color.Transparent,
                                AppShapes.large,
                            )
                        )) {
                        if (index > 0 && !official) com.opentune.ui.components.RowDivider()
                        Row(
                            Modifier.fillMaxWidth().clickable { expanded = if (expanded == addon.key) null else addon.key }.padding(start = 20.dp, end = if (addons.size > 1) 4.dp else 20.dp, top = 14.dp, bottom = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // Its place in the order, filled while it's in use.
                            Box(
                                Modifier.size(32.dp).clip(CircleShape).background(if (on && tone != Tone.Bad) c.onSurface else c.surfaceContainerHighest),
                                contentAlignment = Alignment.Center,
                            ) {
                                androidx.compose.material3.Text("${index + 1}", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
                                    color = if (on && tone != Tone.Bad) c.surface else c.onSurfaceVariant)
                            }
                            Spacer(Modifier.width(16.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(addon.manifest.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = if (official && !officialLight) Color.White else c.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                    if (addon.admin) {
                                        Text("Admin", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = c.tertiary,
                                            modifier = Modifier.padding(start = 8.dp).background(c.tertiary.copy(alpha = 0.16f), AppShapes.extraSmall).padding(horizontal = 6.dp, vertical = 1.dp))
                                    }
                                    if (FirstPartyAddonAuth.isAerTune(addon.base)) {
                                        com.opentune.ui.components.OfficialBadge(Modifier.padding(start = 8.dp))
                                    }
                                }
                                Row(Modifier.padding(top = 3.dp), verticalAlignment = Alignment.Top) {
                                    Box(Modifier.padding(top = 6.dp).size(8.dp).clip(CircleShape).background(when (tone) {
                                        Tone.Good -> Color(0xFF2FA35B)
                                        Tone.Waiting -> Color(0xFFE0A030)
                                        Tone.Off -> c.outline
                                        Tone.Bad -> c.error
                                    }))
                                    Spacer(Modifier.width(6.dp))
                                    Text(status, style = MaterialTheme.typography.bodyMedium, color = if (official) (if (officialLight) Color(0xFF4A3FA3) else Color(0xFFCFC8FF)) else c.onSurfaceVariant)
                                }
                                // Came by Connect: where it was added, so one nobody here added is noticed.
                                addon.from?.let { from ->
                                    Text(com.opentune.i18n.Tr.f("Added on {0}", from), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            com.opentune.ui.components.AppSwitch(on, { AddonStore.enable(addon.key, it) }, enabled = !addon.ownerOff)
                            if (addons.size > 1) Icon(ImageVector.vectorResource(AppIcons.DragHandle), null, Modifier.size(48.dp)
                                .semantics {
                                    contentDescription = com.opentune.i18n.Tr.f("Reorder {0}", addon.manifest.name)
                                    customActions = listOf(
                                        CustomAccessibilityAction("Move up") { AddonStore.move(addon.key, -1); true },
                                        CustomAccessibilityAction("Move down") { AddonStore.move(addon.key, 1); true },
                                    )
                                }
                                .pointerInput(addon.key) {
                                    detectVerticalDragGestures(
                                        onDragStart = {
                                            val current = AddonStore.addons.value
                                            draggedTop = current.takeWhile { it.key != addon.key }.sumOf { rowHeights[it.key] ?: 100 }.toFloat()
                                            draggingKey = addon.key
                                            haptics.press()
                                        },
                                        onDragEnd = { draggingKey = null },
                                        onDragCancel = { draggingKey = null },
                                    ) { change, distance ->
                                        change.consume()
                                        val current = AddonStore.addons.value
                                        val from = current.indexOfFirst { it.key == addon.key }
                                        if (from < 0) return@detectVerticalDragGestures
                                        val height = rowHeights[addon.key] ?: 100
                                        val total = current.sumOf { rowHeights[it.key] ?: 100 }
                                        draggedTop = (draggedTop + distance).coerceIn(0f, (total - height).coerceAtLeast(0).toFloat())
                                        val target = sourceDropIndex(current.map { rowHeights[it.key] ?: 100 }, from, draggedTop)
                                        if (target != from) { AddonStore.move(addon.key, target - from); haptics.tick() }
                                    }
                                }.padding(12.dp), tint = c.onSurfaceVariant)
                        }
                        if (expanded == addon.key) Column(Modifier.padding(start = 68.dp, end = 20.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(if (addon.admin) "Added by the admin" else AddonProtocol.url(addon.base).host, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                            Text(
                                health[addon.key]?.takeIf { it.attempts > 0 }?.let {
                                    "Health ${it.score}/100 · ${(it.successRate * 100).toInt()}% answered · ${it.averageLatencyMs} ms average"
                                } ?: "Health: no answers yet",
                                style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                SmallPill("Check now") { scope.launch {
                                    if (!AddonStore.usable(addon)) { checks = checks + (addon.key to "Off, or waiting for a supported output"); return@launch }
                                    checks = checks + (addon.key to "Checking…")
                                    try { AddonStore.refreshed(addon.key, AddonClient.forBase(addon.base).manifest()); checks = checks + (addon.key to "Available · recording support varies") }
                                    catch (e: CancellationException) { throw e }
                                    catch (e: AddonHttp.Failure) { checks = checks + (addon.key to com.opentune.i18n.Tr.f("HTTP {0}", e.status)) }
                                    catch (_: Exception) { checks = checks + (addon.key to "Service unavailable") }
                                } }
                                if (index > 0) SmallPill("Move up") { AddonStore.move(addon.key, -1) }
                                if (index < addons.lastIndex) SmallPill("Move down") { AddonStore.move(addon.key, 1) }
                                if (!addon.admin) SmallPill("Remove", danger = true) { AddonStore.remove(addon.key); expanded = null }
                            }
                        }
                    }
                }
            }
            com.opentune.ui.components.RowDivider()
            com.opentune.ui.components.NavRow(
                "Refresh audio sources",
                { scope.launch { notice = if (AddonRefresh.refresh(force = true)) "Audio sources refreshed" else "Couldn't refresh. Your saved sources are still available." } },
                icon = ImageVector.vectorResource(AppIcons.Refresh),
            )
        }
        Text(
            "Drag to change the order, or tap a source for more. If one has no match or can't be reached, the next is tried.",
            style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant,
            modifier = Modifier.padding(start = 28.dp, end = 28.dp, top = 10.dp),
        )

        com.opentune.ui.components.GroupLabel("Always available")
        com.opentune.ui.components.GroupCard {
            com.opentune.ui.components.ToggleRow(
                "JioSaavn",
                playback.jioSaavnQuality,
                { AppSettings.updatePlayback { p -> p.copy(jioSaavnQuality = it) } },
                summary = "Fast 320 kbps fallback · lossy",
                icon = ImageVector.vectorResource(AppIcons.GraphicEq),
            )
            com.opentune.ui.components.RowDivider()
            com.opentune.ui.components.SettingRow(
                "YouTube Music",
                summary = "Catalog, radio and the last fallback",
                // No icon: the service's own mark.
                leading = { ServiceMark(ServiceKind.YouTubeMusic, 32.dp) },
                trailing = { Text("Always on", style = MaterialTheme.typography.labelLarge, color = c.onSurfaceVariant) },
            )
        }
        Spacer(Modifier.height(12.dp))
        com.opentune.ui.components.GroupCard {
            com.opentune.ui.components.NavRow(
                "Add your own source",
                { adding = true },
                summary = "Paste a service URL. Nothing is installed.",
                icon = ImageVector.vectorResource(AppIcons.Add),
            )
        }
        RegistryStoreSection { notice = it }
        Text(
            "Signal path shows the format that is actually decoded. Bluetooth may still compress the output.",
            style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
            modifier = Modifier.padding(start = 28.dp, end = 28.dp, top = 16.dp, bottom = 28.dp),
        )
    }
}

@Composable
private fun SmallPill(label: String, danger: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(50)).border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(50))
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 7.dp),
    ) { Text(label, style = MaterialTheme.typography.labelLarge, color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface) }
}

/** Adding a source by its link, in the shared link card. */
@Composable
internal fun AddSourceCard(input: String, onInput: (String) -> Unit, working: Boolean, onDismiss: () -> Unit, onAdd: () -> Unit, error: String?) =
    com.opentune.ui.components.LinkEntryCard(
        title = "Add an audio source",
        description = "Paste the link to a source's service or its manifest. NepTune reads what it offers. Nothing is installed.",
        input = input, onInput = onInput, working = working, error = error,
        hint = "HTTPS, or http for a service on this device",
        workingLine = "Reading the source…",
        confirm = "Add source", confirming = "Adding…",
        onConfirm = onAdd, onDismiss = onDismiss,
    )

@Composable
private fun RegistryStoreSection(onNotice: (String?) -> Unit) {
    val scope = rememberCoroutineScope()
    var registryUrl by remember { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<AddonRegistry.Entry>>(emptyList()) }
    var working by remember { mutableStateOf(false) }
    var installing by remember { mutableStateOf<String?>(null) }
    val c = MaterialTheme.colorScheme
    com.opentune.ui.components.GroupLabel("Community registry")
    com.opentune.ui.components.GroupCard {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "Paste a registry address to browse community sources. A registry only lists addresses; nothing is installed until you tap Install.",
                style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant,
            )
            // The link field the app's own link cards wear.
            Row(
                Modifier.fillMaxWidth().height(58.dp).clip(AppShapes.medium)
                    .background(c.onSurface.copy(alpha = com.opentune.ui.components.FIELD_TINT))
                    .padding(start = 16.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(ImageVector.vectorResource(AppIcons.Link), null, tint = c.onSurfaceVariant, modifier = Modifier.size(22.dp))
                Box(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    if (registryUrl.isEmpty()) Text("Registry URL", style = MaterialTheme.typography.bodyLarge, color = c.onSurfaceVariant)
                    BasicTextField(
                        registryUrl, { registryUrl = it.take(2048) }, singleLine = true, enabled = !working,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = c.onSurface),
                        cursorBrush = SolidColor(c.primary),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            com.opentune.ui.components.SheetButton(
                if (working) "Reading…" else "Browse registry",
                onClick = {
                    if (!working && registryUrl.isNotBlank()) scope.launch {
                        working = true
                        try {
                            entries = AddonRegistryClient.fetch(registryUrl)
                            if (entries.isEmpty()) onNotice("That registry lists no sources NepTune can read.")
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { onNotice("Couldn't read that registry. Check the address and try again.") }
                        finally { working = false }
                    }
                },
                enabled = registryUrl.isNotBlank() && !working,
                loading = working,
                tone = com.opentune.ui.components.SheetTone.Primary,
            )
            entries.forEach { entry ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(entry.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        if (entry.description.isNotEmpty()) {
                            Text(entry.description, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    SmallPill(if (installing == entry.id) "Installing…" else "Install") {
                        if (installing == null) scope.launch {
                            installing = entry.id
                            try {
                                val name = AddonRegistryClient.install(entry)
                                onNotice("$name was added to your audio sources.")
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { onNotice("Couldn't install ${entry.name}. Its service may be unreachable.") }
                            finally { installing = null }
                        }
                    }
                }
            }
        }
    }
}
