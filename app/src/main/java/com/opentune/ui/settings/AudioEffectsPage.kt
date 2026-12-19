package com.opentune.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.EightD
import com.opentune.data.settings.RemixPreset
import com.opentune.data.settings.ReverbLevel
import com.opentune.data.settings.RoomPreset
import com.opentune.data.settings.RoomWalls
import com.opentune.data.settings.Space3DSpeed
import com.opentune.data.settings.VolumeLevel
import com.opentune.data.LoudnessState
import com.opentune.data.NerdStats
import com.opentune.playback.LoudnessOrigin
import com.opentune.ui.components.AppSwitch
import com.opentune.ui.components.BetaTag
import com.opentune.ui.components.GroupCard
import com.opentune.ui.components.GroupLabel
import com.opentune.ui.components.PillSegmented
import com.opentune.ui.components.ResetRow
import com.opentune.ui.components.RowDivider
import com.opentune.ui.components.ToggleRow
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.AppShapes
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import com.opentune.ui.theme.tr
import kotlin.math.roundToInt

/**
 * Audio Lab's Audio effects page: a gallery of effect cards, each
 * picture the effect itself, moving only while it is on and on
 * screen. Presets stand at the top as one-tap whole sounds; every
 * effect below them is its own card with its controls inside it,
 * folded away while it is off. Only the 3D room opens its own
 * page — its placing and shaping do not fit a card.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun AudioEffectsContent(onOpenRoom: () -> Unit = {}) {
    val pb by AppSettings.playback.collectAsState()
    val sound by AppSettings.sound.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val reduced = ui.reduceAnimation
    val motion = rememberPreviewMotion(reduced)
    // The turntable link is a way of moving the sliders, not part
    // of the sound: it lives here so a preset tap can set it the
    // way the sheet did, and the speed card reads the same state.
    var linked by rememberSaveable { mutableStateOf(sound.speed == sound.pitch) }
    val preset = RemixPreset.matching(sound)

    Column {
        // Presets: a whole sound in one tap, standing above the
        // cards it sets. Tapping the chosen one again lets it go
        // back to Normal; a sound no preset matches is Custom,
        // said plainly beside the title.
        GroupCard(Modifier.padding(top = 12.dp)) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        tr("Presets"),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    if (preset == null) {
                        Text(
                            tr("Custom"),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                FlowRow(
                    Modifier.padding(top = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RemixPreset.entries.forEach { p ->
                        FilterChip(
                            selected = preset == p,
                            onClick = {
                                // Re-tapping the chosen preset
                                // clears it to Normal sound.
                                val next = if (preset == p && p != RemixPreset.NORMAL) {
                                    RemixPreset.NORMAL
                                } else {
                                    p
                                }
                                AppSettings.updateSound { next.sound }
                                linked = next.sound.speed == next.sound.pitch
                            },
                            label = { Text(tr(p.label)) },
                        )
                    }
                }
                Text(
                    tr("A preset sets speed, pitch, reverb, bass and orbit together. It never touches the 3D room."),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
        }

        // The 3D room: a gallery card — picture, switch, and the way
        // into its own page, where the placing and shaping live.
        var roomVisible by remember { mutableStateOf(true) }
        val roomTime = motion.rememberTime(roomVisible)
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
                Box(
                    Modifier.fillMaxWidth()
                        .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onOpenRoom() },
                ) {
                    RoomPreview(
                        room = pb.room,
                        time = roomTime,
                        onMove = { _, _, _ -> },
                        modifier = Modifier.fillMaxWidth().height(EffectStageHeight),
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

        // Speed & pitch: no switch — 1x is off — so the card stands
        // open, its waveform travelling at the chosen speed. The
        // picture is the remix waveform with the other effects
        // taken out, so it shows this card's truth alone.
        var speedVisible by remember { mutableStateOf(true) }
        val speedTime = motion.rememberTime(
            (sound.speed != 1f || sound.pitch != 1f) && speedVisible && !reduced,
        )
        EffectCard(
            title = "Speed & pitch",
            summary = "Slower and deeper, or faster and brighter",
            icon = ImageVector.vectorResource(AppIcons.Speed),
            value = "%.2f×".format(sound.speed),
            expanded = true,
            onVisible = { speedVisible = it },
            preview = {
                SpeedPitchPreview(
                    sound.speed,
                    sound.pitch,
                    speedTime,
                    Modifier.fillMaxWidth().height(EffectStageHeight),
                    reduced = reduced,
                )
            },
            options = {
                EffectSlider("Speed", "%.2f×".format(sound.speed), sound.speed, 0.5f..2f) { v ->
                    val snapped = snapToNormal(v)
                    AppSettings.updateSound {
                        if (linked) it.copy(speed = snapped, pitch = snapped) else it.copy(speed = snapped)
                    }
                }
                EffectSlider("Pitch", semitones(sound.pitch), sound.pitch, 0.5f..2f) { v ->
                    val snapped = snapToNormal(v)
                    AppSettings.updateSound {
                        if (linked) it.copy(speed = snapped, pitch = snapped) else it.copy(pitch = snapped)
                    }
                }
            },
            footer = {
                RowDivider()
                ToggleRow(
                    "Link pitch to speed",
                    linked,
                    { on ->
                        linked = on
                        if (on) AppSettings.updateSound { it.copy(pitch = it.speed) }
                    },
                    summary = "Like a turntable: slower sounds deeper",
                )
            },
        )

        // Reverb: the space the music plays in, on the room's own
        // tail engine. The switch remembers the last level chosen;
        // the amount is how much of that level is heard.
        var reverbVisible by remember { mutableStateOf(true) }
        val reverbTime = motion.rememberTime(
            sound.reverb != ReverbLevel.OFF && reverbVisible && !reduced,
        )
        var lastReverb by rememberSaveable {
            mutableStateOf(
                if (sound.reverb != ReverbLevel.OFF) sound.reverb.name else ReverbLevel.MEDIUM_ROOM.name,
            )
        }
        EffectCard(
            title = "Reverb",
            summary = "The space the music plays in, from a small room to a hall",
            icon = ImageVector.vectorResource(AppIcons.Waves),
            checked = sound.reverb != ReverbLevel.OFF,
            onChecked = { on ->
                AppSettings.updateSound {
                    it.copy(reverb = if (on) ReverbLevel.valueOf(lastReverb) else ReverbLevel.OFF)
                }
            },
            onVisible = { reverbVisible = it },
            preview = {
                ReverbPreview(sound.reverb, sound.reverbAmount, reverbTime, Modifier.fillMaxWidth().height(EffectStageHeight), reduced = reduced)
            },
            options = {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ReverbLevel.entries.filter { it != ReverbLevel.OFF }.forEach { level ->
                        FilterChip(
                            selected = sound.reverb == level,
                            onClick = {
                                lastReverb = level.name
                                AppSettings.updateSound { it.copy(reverb = level) }
                            },
                            label = { Text(tr(level.label)) },
                        )
                    }
                }
                EffectSlider(
                    "Amount",
                    "${(sound.reverbAmount * 100).roundToInt()}%",
                    sound.reverbAmount,
                    0f..1.5f,
                ) { v -> AppSettings.updateSound { it.copy(reverbAmount = v) } }
            },
            footer = if (pb.room.enabled) {
                {
                    EffectNote("The 3D room is on, and its tail is the reverb — this card shapes the space for when the room is off.")
                }
            } else {
                null
            },
        )

        // Orbit: 8D circles flat around the head, 3D goes all the
        // way round, overhead and below. It and the room move the
        // sound around the same head, so they never play together:
        // turning one on turns the other off, in the settings
        // themselves, and the footer says so before it happens.
        var orbitVisible by remember { mutableStateOf(true) }
        val orbitOn = sound.eightD != EightD.OFF || sound.space != Space3DSpeed.OFF
        var orbitMode by rememberSaveable {
            mutableStateOf(if (sound.space != Space3DSpeed.OFF) "3D" else "8D")
        }
        var lastOrbitTier by rememberSaveable {
            mutableStateOf(
                when {
                    sound.eightD != EightD.OFF -> sound.eightD.name
                    sound.space != Space3DSpeed.OFF -> sound.space.name
                    else -> EightD.MEDIUM.name
                },
            )
        }
        val shownMode = when {
            sound.space != Space3DSpeed.OFF -> "3D"
            sound.eightD != EightD.OFF -> "8D"
            else -> orbitMode
        }
        val shownTier = when {
            sound.eightD != EightD.OFF -> sound.eightD.name
            sound.space != Space3DSpeed.OFF -> sound.space.name
            else -> lastOrbitTier
        }
        fun applyOrbit(mode: String, tier: String) {
            orbitMode = mode
            lastOrbitTier = tier
            AppSettings.updateSound {
                if (mode == "3D") {
                    it.copy(space = Space3DSpeed.valueOf(tier), eightD = EightD.OFF)
                } else {
                    it.copy(eightD = EightD.valueOf(tier), space = Space3DSpeed.OFF)
                }
            }
        }
        EffectCard(
            title = "8D / 3D orbit",
            summary = "The sound circles around your head — made for headphones",
            icon = ImageVector.vectorResource(AppIcons.Headphones),
            checked = orbitOn,
            onChecked = { on ->
                if (on) {
                    applyOrbit(orbitMode, lastOrbitTier)
                } else {
                    AppSettings.updateSound { it.copy(eightD = EightD.OFF, space = Space3DSpeed.OFF) }
                }
            },
            onVisible = { orbitVisible = it },
            preview = {
                OrbitPreview(
                    sound.eightD, sound.space,
                    Modifier.fillMaxWidth().height(EffectStageHeight),
                    reduced = reduced,
                    visible = orbitVisible,
                    showSpace = shownMode == "3D",
                )
            },
            options = {
                PillSegmented(
                    listOf("8D", "3D"), shownMode,
                    { it },
                    { mode -> applyOrbit(mode, shownTier) },
                )
                Text(
                    tr(
                        if (shownMode == "3D") {
                            "The music goes all the way round you: in front, overhead, behind and below. Best on headphones."
                        } else {
                            "The sound circles slowly around your head. Best on headphones."
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                PillSegmented(
                    listOf("SLOW", "MEDIUM", "FAST"), shownTier,
                    { tier ->
                        if (shownMode == "3D") Space3DSpeed.valueOf(tier).label
                        else EightD.valueOf(tier).label
                    },
                    { tier -> applyOrbit(shownMode, tier) },
                    Modifier.padding(top = 12.dp),
                )
            },
            footer = when {
                pb.room.enabled -> {
                    {
                        EffectNote("The 3D room is on. Turning orbit on turns the room off — both move the sound around your head.")
                    }
                }
                orbitOn -> {
                    {
                        EffectNote("Orbit is on, so the 3D room stays off — both move the sound around your head.")
                    }
                }
                else -> null
            },
        )

        // Bass boost: the low shelf itself, lifted as far as the
        // slider says. The switch remembers the last amount.
        var bassVisible by remember { mutableStateOf(true) }
        val bassTime = motion.rememberTime(sound.bassBoost > 0 && bassVisible)
        var lastBass by rememberSaveable {
            mutableStateOf(if (sound.bassBoost > 0) sound.bassBoost else 800)
        }
        EffectCard(
            title = "Bass boost",
            summary = "A firmer low end, lifted under everything else",
            icon = ImageVector.vectorResource(AppIcons.Speaker),
            checked = sound.bassBoost > 0,
            onChecked = { on ->
                AppSettings.updateSound { it.copy(bassBoost = if (on) lastBass.coerceAtLeast(1) else 0) }
            },
            onVisible = { bassVisible = it },
            preview = {
                BassPreview(sound.bassBoost, bassTime, Modifier.fillMaxWidth().height(EffectStageHeight), reduced = reduced)
            },
            options = {
                EffectSlider(
                    "Bass boost",
                    "${(sound.bassBoost / 10f).roundToInt()}%",
                    sound.bassBoost / 1000f,
                    0f..1f,
                ) { v ->
                    val boost = (v * 1000).roundToInt()
                    if (boost > 0) lastBass = boost
                    AppSettings.updateSound { it.copy(bassBoost = boost) }
                }
            },
        )

        // Clarity: its own curve over the flat line it replaces.
        var clarityVisible by remember { mutableStateOf(true) }
        val clarityTime = motion.rememberTime(pb.clarity && clarityVisible)
        EffectCard(
            title = "Clarity",
            summary = "Firmer bass and clearer sound at the same loudness",
            icon = ImageVector.vectorResource(AppIcons.AutoAwesome),
            beta = true,
            checked = pb.clarity,
            onChecked = { v -> AppSettings.updatePlayback { it.copy(clarity = v) } },
            onVisible = { clarityVisible = it },
            preview = {
                ClarityPreview(pb.clarity, clarityTime, Modifier.fillMaxWidth().height(EffectStageHeight), reduced = reduced)
            },
        )

        // Spatial: the field opening out, and the phone's own spatial
        // audio under the same roof, in the footer — it is its own
        // switch, so it stands whether widening is on or not.
        var spatialVisible by remember { mutableStateOf(true) }
        val spatialTime = motion.rememberTime(pb.spatialAudio && spatialVisible)
        EffectCard(
            title = "Spatial audio",
            summary = "Widens stereo tracks for a more open sound",
            icon = ImageVector.vectorResource(AppIcons.SurroundSound),
            beta = true,
            checked = pb.spatialAudio,
            onChecked = { v -> AppSettings.updatePlayback { it.copy(spatialAudio = v) } },
            onVisible = { spatialVisible = it },
            preview = {
                SpatialPreview(pb.spatialAudio, spatialTime, Modifier.fillMaxWidth().height(EffectStageHeight), reduced = reduced)
            },
            footer = {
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

        // Loudness: every song at one steady volume. The card is
        // the one home of the three rows that stood in Audio
        // quality; its foot says what levelling is doing to the
        // song playing now, from the same report Signal Path
        // reads, so the figure is the real gain or honestly
        // absent.
        var loudnessVisible by remember { mutableStateOf(true) }
        val loudnessTime = motion.rememberTime(loudnessVisible)
        val loudnessReport by NerdStats.loudness.collectAsState()
        EffectCard(
            title = "Loudness normalization",
            summary = "Keeps every song at one steady volume",
            icon = ImageVector.vectorResource(AppIcons.VolumeUp),
            checked = pb.loudnessNormalization,
            onChecked = { v -> AppSettings.updatePlayback { it.copy(loudnessNormalization = v) } },
            onVisible = { loudnessVisible = it },
            preview = {
                LoudnessPreview(
                    pb.loudnessNormalization,
                    pb.volumeLevel.offsetDb,
                    if (loudnessReport?.state == LoudnessState.APPLIED) -(loudnessReport?.gainDb ?: 0f) else 0f,
                    loudnessTime,
                    Modifier.fillMaxWidth().height(EffectStageHeight),
                    reduced = reduced,
                )
            },
            options = {
                Text(
                    tr("Volume level"),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    tr(pb.volumeLevel.summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp, bottom = 10.dp),
                )
                PillSegmented(VolumeLevel.entries, pb.volumeLevel, { it.label }, { v -> AppSettings.updatePlayback { it.copy(volumeLevel = v) } })
            },
            footer = {
                AnimatedVisibility(
                    visible = pb.loudnessNormalization,
                    enter = if (reduced) fadeIn(tween(0)) else expandVertically(tween(220)) + fadeIn(tween(220)),
                    exit = if (reduced) fadeOut(tween(0)) else shrinkVertically(tween(180)) + fadeOut(tween(180)),
                ) {
                    Column {
                        RowDivider()
                        ToggleRow(
                            "Normalize on the phone speaker",
                            pb.normalizeOnSpeaker,
                            { v -> AppSettings.updatePlayback { it.copy(normalizeOnSpeaker = v) } },
                            summary = if (pb.normalizeOnSpeaker) "Songs are levelled on the speaker too, which turns loud ones down"
                            else "Off: the speaker never turns a song down, only lifts quiet ones; headphones and Bluetooth are fully levelled",
                            icon = ImageVector.vectorResource(AppIcons.Speaker),
                        )
                        EffectNote(
                            when (loudnessReport?.state) {
                                LoudnessState.APPLIED, LoudnessState.SPEAKER_HOLD -> {
                                    val gain = loudnessReport?.gainDb ?: 0f
                                    val origin = when (loudnessReport?.origin) {
                                        LoudnessOrigin.YOUTUBE -> "YouTube's measurement"
                                        LoudnessOrigin.FILE -> "measured from the file"
                                        LoudnessOrigin.DOWNLOAD -> "measured from the download"
                                        null -> "measured"
                                    }
                                    "This song: ${if (gain >= 0) "+" else ""}${"%.1f".format(gain)} dB, $origin"
                                }
                                LoudnessState.WAITING -> "This song: measuring its loudness"
                                LoudnessState.UNAVAILABLE -> "This song: no loudness figure, playing at its own level"
                                LoudnessState.BYPASSED -> "Bit-perfect output: levelling stands aside"
                                LoudnessState.NO_EFFECT -> "This phone would not give its loudness effect; songs play at their own level"
                                LoudnessState.OFF, null -> "Play a song to see its levelling here"
                            },
                        )
                    }
                }
            },
        )
        Spacer(Modifier.height(16.dp))
    }
}

/**
 * One effect card in the app's own dress, the one template every
 * effect stands in: its moving picture on a stage, then its name,
 * what it does, and its switch — or its value, for an effect
 * chosen or always open rather than switched. Its controls live
 * inside the card and fold away while it is off; a footer, when
 * the effect has one, stands under them either way.
 *
 * The card brings the options inset itself, so options hold bare
 * controls only — sliders, segmented choices, chips. A general
 * row (ToggleRow, SettingRow, EffectNote) brings its own inset
 * and stands in the footer, full width, never inside options:
 * nested, the two insets stack and the row sits twice as deep
 * as every other row in the app.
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
    expanded: Boolean = checked == true,
    onVisible: (Boolean) -> Unit,
    preview: @Composable () -> Unit,
    options: (@Composable () -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
) {
    val reduced = AppSettings.ui.collectAsState().value.reduceAnimation
    GroupCard(Modifier.trackEffectVisible(onVisible).padding(top = 12.dp)) {
        // The stage sits inside the card's own padding on every
        // side, like every other row the card holds — GroupCard
        // brings no vertical padding of its own, so the stage
        // must bring its top inset itself or it sticks to the
        // card's top edge.
        Box(
            Modifier
                .fillMaxWidth()
                .padding(EffectStageInset)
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
                    if (onOpen != null) {
                        Icon(
                            ImageVector.vectorResource(AppIcons.ChevronRight),
                            null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 4.dp).size(22.dp),
                        )
                    }
                }
            }
        }
        if (options != null) {
            AnimatedVisibility(
                visible = expanded,
                enter = if (reduced) fadeIn(tween(0)) else expandVertically(tween(220)) + fadeIn(tween(220)),
                exit = if (reduced) fadeOut(tween(0)) else shrinkVertically(tween(180)) + fadeOut(tween(180)),
            ) {
                Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 16.dp)) {
                    options()
                }
            }
        }
        footer?.invoke()
    }
}

/** A quiet line at a card's foot: what another effect means for this one. */
@Composable
private fun EffectNote(text: String) {
    RowDivider()
    Text(
        tr(text),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 14.dp),
    )
}

/** Snap to two decimals, and onto 1.0 when close, so "normal" is easy to hit. */
private fun snapToNormal(v: Float): Float {
    val rounded = (v * 100).roundToInt() / 100f
    return if (kotlin.math.abs(rounded - 1f) < 0.03f) 1f else rounded
}

/** Pitch read the way musicians count it: semitones from normal. */
private fun semitones(pitch: Float): String {
    val st = 12 * kotlin.math.ln(pitch.toDouble()) / kotlin.math.ln(2.0)
    val r = (st * 10).roundToInt() / 10.0
    return when {
        r > 0 -> com.opentune.i18n.Tr.f("+{0} st", r)
        r < 0 -> com.opentune.i18n.Tr.f("{0} st", r)
        else -> "0 st"
    }
}

/**
 * What the room page's two halves share while it is open: which
 * point the sliders are placing, and whether the stage is on
 * screen for its clock. Held above the page's list, because the
 * stage sticks to the top of that list while the controls scroll
 * under it — the same sticky-preview system the Discord card
 * page uses, with the stage shrinking as it sticks so a tall
 * picture never eats the controls' room.
 */
internal class RoomPageSession {
    var placingMusic by mutableStateOf(true)
    var stageVisible by mutableStateOf(true)
}

/**
 * The top corner a shape is drawn with, in dp, so a card wearing
 * it can melt that corner to square as it sticks. The app's
 * shapes are dp corners in both looks; anything else falls back
 * to the classic card corner.
 */
private fun Shape.topCornerDp(density: Density): Dp =
    (this as? RoundedCornerShape)?.topStart
        ?.toPx(Size(4096f, 4096f), density)
        ?.let { with(density) { it.toDp() } } ?: 32.dp

/**
 * The outer card — the room picture and its hint inside it —
 * never changes: same margins, same corners, same surface, at
 * rest and while scrolling, and the hint scrolls away with it.
 * Only the INNER room card sticks: as the controls scroll up it
 * breaks out of the outer card, widening to the screen's edges,
 * its corners melting to square and its height settling to a
 * compact band whose background runs under the status bar (the
 * page paints that strip in the inner card's own colour). The
 * outer card stays whole throughout: its shell reaches the
 * stage's bottom edge at every moment, joining the hint below
 * with unbroken side walls, until the hint scrolls away under
 * the stuck band. Scrolling back reverses the whole melt,
 * so the inner card settles back into the outer card it came
 * from. [collapse] is the scroll's own progress, 0 at rest and
 * 1 fully stuck, so every part of the melt is the finger's,
 * never a timer's. The points stay draggable and the room
 * turnable at every size.
 */
@Composable
internal fun RoomStage(session: RoomPageSession, collapse: Float) {
    val pb by AppSettings.playback.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val reduced = ui.reduceAnimation
    val room = pb.room
    val motion = rememberPreviewMotion(reduced)
    val roomTime = motion.rememberTime(room.enabled && session.stageVisible)
    fun move(source: Boolean, x: Float, y: Float) =
        AppSettings.updatePlayback {
            it.copy(
                room = if (source) it.room.copy(sourceX = x, sourceY = y)
                else it.room.copy(listenerX = x, listenerY = y),
            )
        }
    fun lift(source: Boolean, height: Float) =
        AppSettings.updatePlayback {
            it.copy(
                room = if (source) it.room.copy(sourceHeight = height)
                else it.room.copy(listenerHeight = height),
            )
        }
    val density = LocalDensity.current
    val cardShape = AppShapes.extraLarge
    val pictureShape = AppShapes.large
    val cardCorner = remember(cardShape, density) { cardShape.topCornerDp(density) }
    val pictureCorner = remember(pictureShape, density) { pictureShape.topCornerDp(density) }
    val poster = ui.pageLayout == com.opentune.data.settings.PageLayout.POSTER
    // Compact, not cramped: 200dp stuck, down from 330 at rest.
    val stageHeight = (330f - 130f * collapse).dp
    // The outer card's geometry is fixed, and its shell always
    // reaches the stage's bottom edge, where the hint joins it:
    // the shell's side walls run unbroken into the hint's, so
    // the outer card reads whole until it scrolls away under
    // the sticking inner card. (Shrinking the shell on its own
    // ended its walls mid-card — the notch at its sides.)
    val outerMargin = if (poster) 8.dp else 16.dp
    val shellHeight = (342f - 154f * collapse).dp
    // The inner card first fills the outer card — its inset
    // melts to the outer card's own margin and top — and only
    // then breaks out to the screen's edges, so its edges cross
    // the outer card's exactly once, together, never stepping
    // past one wall while still inside another.
    val fill = (collapse * 2f).coerceAtMost(1f)
    val breakout = ((collapse - 0.5f) * 2f).coerceIn(0f, 1f)
    val restSide = if (poster) 20f else 28f
    val outerSide = if (poster) 8f else 16f
    val innerSide = ((restSide - (restSide - outerSide) * fill) * (1f - breakout)).dp
    val innerTop = ((24f - 12f * fill) * (1f - breakout)).dp
    // The Reset pill floats at the picture's top corner, and that
    // corner melts to the screen's top as the card sticks — under
    // the status bar. So the pill takes the status bar's inset in
    // step with the same collapse: none at rest, the whole of it
    // fully stuck, where its own 10dp ring is the only gap left
    // below the bar. One continuous value, so it never jumps.
    val resetTopInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() * collapse
    Box(Modifier.trackEffectVisible { session.stageVisible = it }.fillMaxWidth()) {
        // The outer card's shell, unchanged in margin, corner
        // and surface; it only leaves upward behind the inner
        // card. No card at all in the Poster layout.
        Box(
            Modifier.fillMaxWidth()
                .padding(top = 12.dp, start = outerMargin, end = outerMargin)
                .height(shellHeight)
                .clip(RoundedCornerShape(topStart = cardCorner, topEnd = cardCorner))
                .background(
                    if (poster) MaterialTheme.colorScheme.background
                    else MaterialTheme.colorScheme.surfaceContainer,
                ),
        )
        Box(
            Modifier.fillMaxWidth()
                .padding(top = innerTop, start = innerSide, end = innerSide)
                .clip(RoundedCornerShape(pictureCorner * (1f - collapse)))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        ) {
            RoomPreview(
                room = room,
                time = roomTime,
                onMove = { source, x, y -> move(source, x, y) },
                onHeight = { source, height -> lift(source, height) },
                modifier = Modifier.fillMaxWidth().height(stageHeight),
                reducedMotion = reduced,
                // One selection, shared both ways: tapping a
                // point on the stage chooses it here, and the
                // Music/You segmented below chooses it there.
                selectedSource = session.placingMusic,
                onSelect = { session.placingMusic = it },
                resetTopInset = resetTopInset,
            )
        }
    }
}

/**
 * The hint is the foot of the stage's own card — same margins,
 * same surface, the card's bottom corners — never a card of its
 * own. It is not carried: it scrolls away under the sticking
 * stage like every control below it, and scrolling back to the
 * top rejoins it to the stage above.
 */
@Composable
internal fun RoomHint() {
    val ui by AppSettings.ui.collectAsState()
    val poster = ui.pageLayout == com.opentune.data.settings.PageLayout.POSTER
    val density = LocalDensity.current
    val cardShape = AppShapes.extraLarge
    val corner = remember(cardShape, density) { cardShape.topCornerDp(density) }
    Box(
        Modifier.fillMaxWidth()
            .padding(horizontal = if (poster) 8.dp else 16.dp)
            .clip(RoundedCornerShape(bottomStart = corner, bottomEnd = corner))
            .background(
                if (poster) MaterialTheme.colorScheme.background
                else MaterialTheme.colorScheme.surfaceContainer,
            ),
    ) {
        Text(
            tr("Tap a point to select it, drag it to move it, two fingers to lift it, drag the room to turn it, double-tap to face it again"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 14.dp),
        )
    }
}

/**
 * Every control that shapes the room, scrolling under its sticky
 * stage, each living here and nowhere else. The gallery card
 * only shows the room and switches it; depth lives on this page.
 */
@Composable
internal fun RoomControls(session: RoomPageSession) {
    val pb by AppSettings.playback.collectAsState()
    val room = pb.room
    var placingMusic by session::placingMusic

    fun update(change: (com.opentune.data.settings.RoomSettings) -> com.opentune.data.settings.RoomSettings) {
        AppSettings.updatePlayback { it.copy(room = change(it.room)) }
    }
    fun move(source: Boolean, x: Float, y: Float) = update {
        if (source) it.copy(sourceX = x, sourceY = y) else it.copy(listenerX = x, listenerY = y)
    }

    Column {
        GroupLabel("Placing")
        GroupCard {
            ToggleRow(
                "3D room", room.enabled,
                { v -> update { it.copy(enabled = v) } },
                summary = if (room.enabled) "${room.preset.label} room is playing" else "Off — the room keeps its placing",
                icon = ImageVector.vectorResource(AppIcons.SurroundSound),
                beta = true,
            )
            RowDivider()
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 16.dp)) {
                PillSegmented(
                    listOf(true, false), placingMusic,
                    { if (it) "Music" else "You" },
                    { placingMusic = it },
                )
                val x = if (placingMusic) room.sourceX else room.listenerX
                val y = if (placingMusic) room.sourceY else room.listenerY
                val height = if (placingMusic) room.sourceHeight else room.listenerHeight
                // The placing sliders are a map of the room above,
                // not magnitudes: the listener's back is to us, so
                // slider-left is the picture's left and the
                // listener's left at once, and front is the deep
                // end. Their direction is physical — it must not
                // mirror with the layout direction, or the thumb
                // would walk the point the wrong way in RTL.
                EffectSlider(
                    "Left to right",
                    when {
                        x < -0.05f -> "${(-x * 2).oneDecimal()} m left"
                        x > 0.05f -> "${(x * 2).oneDecimal()} m right"
                        else -> "Middle"
                    },
                    x, -1f..1f, physical = true,
                ) { v -> move(placingMusic, v, y) }
                EffectSlider(
                    "Back to front",
                    when {
                        y < -0.05f -> "${(-y * 2).oneDecimal()} m to the back"
                        y > 0.05f -> "${(y * 2).oneDecimal()} m to the front"
                        else -> "Middle"
                    },
                    y, -1f..1f, physical = true,
                ) { v -> move(placingMusic, x, v) }
                EffectSlider(
                    "Height",
                    "${(height * room.ceilingMetres).oneDecimal()} m up",
                    height, 0f..1f,
                ) { v ->
                    update {
                        if (placingMusic) it.copy(sourceHeight = v)
                        else it.copy(listenerHeight = v)
                    }
                }
                Text(
                    tr("The music stands ${room.distance.oneDecimal()} m from you"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }

        GroupLabel("Room")
        GroupCard {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 16.dp)) {
                PillSegmented(
                    RoomPreset.entries, room.preset,
                    { it.label },
                    { preset -> update { it.copy(preset = preset) } },
                )
                Text(
                    tr(room.preset.summary),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            RowDivider()
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 16.dp)) {
                Text(
                    tr("Walls"),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(10.dp))
                PillSegmented(
                    RoomWalls.entries, room.walls,
                    { it.label },
                    { walls -> update { it.copy(walls = walls) } },
                )
                EffectSlider(
                    "Room size",
                    "${(room.heardSize * 4).oneDecimal()} m across",
                    room.sizeScale, 0.6f..1.6f,
                ) { v -> update { it.copy(sizeScale = v) } }
                EffectSlider(
                    "Room sound",
                    "${(room.amount * 100).roundToInt()}%",
                    room.amount, 0f..1f,
                ) { v -> update { it.copy(amount = v) } }
            }
        }

        GroupCard(Modifier.padding(top = 12.dp)) {
            ResetRow(
                "Reset the room",
                changed = room.sourceX != 0f || room.sourceY != 0.45f ||
                        room.listenerX != 0f || room.listenerY != -0.2f ||
                        room.sourceHeight != 0.42f || room.listenerHeight != 0.39f ||
                        room.walls != RoomWalls.WOOD || room.sizeScale != 1f || room.amount != 1f,
                onReset = {
                    update {
                        it.copy(
                            sourceX = 0f, sourceY = 0.45f,
                            listenerX = 0f, listenerY = -0.2f,
                            sourceHeight = 0.42f, listenerHeight = 0.39f,
                            walls = RoomWalls.WOOD, sizeScale = 1f, amount = 1f,
                        )
                    }
                },
                summary = "Placing and height, walls, size and room sound back as designed; the room itself stays chosen",
            )
        }
        Text(
            tr("A placement made for headphones, not a measured room. On speakers the ear cues mostly cancel, and bit-perfect output passes it by untouched."),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 28.dp, end = 28.dp, top = 14.dp, bottom = 16.dp),
        )
    }
}

/**
 * One labelled slider with its value read out beside the label.
 * A [physical] slider maps a place in the room picture, so its
 * thumb keeps the picture's own left and right in every layout
 * direction; a plain one is a magnitude and follows the layout.
 */
@Composable
private fun EffectSlider(
    label: String,
    value: String,
    at: Float,
    range: ClosedFloatingPointRange<Float>,
    physical: Boolean = false,
    onChange: (Float) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(top = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            tr(label),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(
            tr(value),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (physical) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Slider(value = at, onValueChange = onChange, valueRange = range)
        }
    } else {
        Slider(value = at, onValueChange = onChange, valueRange = range)
    }
}

private fun Float.oneDecimal(): String =
    ((this * 10).roundToInt() / 10f).toString()
