package com.opentune.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.RemixPreset
import com.opentune.ui.components.AppSwitch
import com.opentune.ui.components.BetaTag
import com.opentune.ui.components.ChoiceSheet
import com.opentune.ui.components.GroupCard
import com.opentune.ui.components.RowDivider
import com.opentune.ui.components.ToggleRow
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.AppShapes
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import com.opentune.ui.theme.tr

/**
 * Audio Lab's Audio effects page: a gallery of effect cards, each
 * picture the effect itself, moving only while it is on and on
 * screen. The 3D room's card only shows and switches it; its
 * placing and shaping live on its own page.
 */
@Composable
internal fun AudioEffectsContent(onOpenRoom: () -> Unit = {}) {
    val pb by AppSettings.playback.collectAsState()
    val sound by AppSettings.sound.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val reduced = ui.reduceAnimation
    var remixOpen by remember { mutableStateOf(false) }
    if (remixOpen) {
        ChoiceSheet(
            title = "Remix",
            options = RemixPreset.entries,
            selected = RemixPreset.matching(sound) ?: RemixPreset.NORMAL,
            label = { it.label },
            onSelect = { preset -> AppSettings.updateSound { preset.sound } },
            onDismiss = { remixOpen = false },
        )
    }

    Column {
        // The 3D room: a gallery card — picture, switch, and the way
        // into its own page, where the placing and shaping live.
        var roomVisible by remember { mutableStateOf(true) }
        val roomTime = rememberEffectClock(pb.room.enabled && roomVisible && !reduced)
        EffectCard(
            title = "3D room",
            summary = if (pb.room.enabled) "${pb.room.preset.label} room, placed by hand — made for headphones"
            else "The music stands in a room, heard from where you sit — made for headphones",
            icon = ImageVector.vectorResource(AppIcons.SurroundSound),
            beta = true,
            checked = pb.room.enabled,
            onChecked = { v -> AppSettings.updatePlayback { it.copy(room = it.room.copy(enabled = v)) } },
            onOpen = onOpenRoom,
            onVisible = { roomVisible = it },
            preview = {
                Box(Modifier.fillMaxWidth()) {
                    RoomPreview(
                        room = pb.room,
                        time = roomTime,
                        onMove = { _, _, _ -> },
                        modifier = Modifier.fillMaxWidth().height(190.dp),
                        reducedMotion = reduced,
                        interactive = false,
                    )
                    // The way in lives on the picture itself, the same
                    // StagePill as the room's Reset — bottom
                    // end corner, so it follows the reading direction.
                    // The touch area is the full padded pill, well
                    // past 48dp tall, and it consumes its own tap so
                    // the stage and the switch keep theirs.
                    StagePill(
                        onClick = onOpenRoom,
                        modifier = Modifier.align(Alignment.BottomEnd),
                    ) {
                        Text(
                            tr("Open room"),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(2.dp))
                        Icon(
                            ImageVector.vectorResource(AppIcons.ChevronRight),
                            null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            },
        )

        // Remix: one tap presets, the picture travelling at their speed.
        var remixVisible by remember { mutableStateOf(true) }
        val remixTime = rememberEffectClock(!sound.isDefault && remixVisible && !reduced)
        EffectCard(
            title = "Remix",
            summary = "Slowed + reverb, 8D, 3D, speed and pitch",
            icon = ImageVector.vectorResource(AppIcons.AutoAwesome),
            value = RemixPreset.matching(sound)?.label ?: "Custom",
            onOpen = { remixOpen = true },
            onVisible = { remixVisible = it },
            preview = {
                RemixPreview(sound, remixTime, Modifier.fillMaxWidth().height(132.dp))
            },
        )

        // Clarity: its own curve over the flat line it replaces.
        var clarityVisible by remember { mutableStateOf(true) }
        val clarityTime = rememberEffectClock(pb.clarity && clarityVisible && !reduced)
        EffectCard(
            title = "Clarity",
            summary = "Firmer bass and clearer sound at the same loudness",
            icon = ImageVector.vectorResource(AppIcons.AutoAwesome),
            beta = true,
            checked = pb.clarity,
            onChecked = { v -> AppSettings.updatePlayback { it.copy(clarity = v) } },
            onVisible = { clarityVisible = it },
            preview = {
                ClarityPreview(pb.clarity, clarityTime, Modifier.fillMaxWidth().height(132.dp))
            },
        )

        // Spatial: the field opening out, and the phone's own spatial
        // audio under the same roof.
        var spatialVisible by remember { mutableStateOf(true) }
        val spatialTime = rememberEffectClock(pb.spatialAudio && spatialVisible && !reduced)
        EffectCard(
            title = "Spatial audio",
            summary = "Widens stereo tracks for a more open sound",
            icon = ImageVector.vectorResource(AppIcons.SurroundSound),
            beta = true,
            checked = pb.spatialAudio,
            onChecked = { v -> AppSettings.updatePlayback { it.copy(spatialAudio = v) } },
            onVisible = { spatialVisible = it },
            preview = {
                SpatialPreview(pb.spatialAudio, spatialTime, Modifier.fillMaxWidth().height(132.dp))
            },
            below = {
                RowDivider()
                ToggleRow(
                    "System spatial audio",
                    pb.systemSpatialAudio,
                    { v -> AppSettings.updatePlayback { it.copy(systemSpatialAudio = v) } },
                    summary = "Lets the phone spatialize songs on outputs that support it; applies from the next song",
                    icon = ImageVector.vectorResource(AppIcons.SurroundSound),
                )
            },
        )
        Spacer(Modifier.height(16.dp))
    }
}

/**
 * One effect card in the app's own dress: its moving picture on a
 * stage, then its name, what it does, and its switch — or its value
 * and the way in, for an effect chosen rather than switched.
 */
@Composable
private fun EffectCard(
    title: String,
    summary: String,
    icon: ImageVector,
    beta: Boolean = false,
    checked: Boolean? = null,
    onChecked: ((Boolean) -> Unit)? = null,
    value: String? = null,
    onOpen: (() -> Unit)? = null,
    onVisible: (Boolean) -> Unit,
    preview: @Composable () -> Unit,
    below: (@Composable () -> Unit)? = null,
) {
    GroupCard(Modifier.trackEffectVisible(onVisible).padding(top = 12.dp)) {
        // The stage sits inside the card's own padding on every
        // side, like every other row the card holds — GroupCard
        // brings no vertical padding of its own, so the stage
        // must bring its top inset itself or it sticks to the
        // card's top edge.
        Box(
            Modifier
                .fillMaxWidth()
                .padding(12.dp)
                .clip(AppShapes.large)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier),
        ) {
            preview()
        }
        Row(
            Modifier
                .fillMaxWidth()
                .then(
                    when {
                        onChecked != null && checked != null -> Modifier.clickable { onChecked(!checked) }
                        onOpen != null -> Modifier.clickable(onClick = onOpen)
                        else -> Modifier
                    },
                )
                .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(26.dp))
            Spacer(Modifier.width(26.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        tr(title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (beta) BetaTag(Modifier.padding(start = 8.dp))
                }
                Text(
                    tr(summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            when {
                checked != null && onChecked != null -> AppSwitch(checked, onChecked, true)
                value != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        tr(value),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Icon(
                        ImageVector.vectorResource(AppIcons.ChevronRight),
                        null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp).size(22.dp),
                    )
                }
            }
        }
        below?.invoke()
    }
}
