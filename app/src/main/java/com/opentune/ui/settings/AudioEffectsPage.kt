package com.opentune.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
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
import androidx.compose.runtime.State
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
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
import com.opentune.data.settings.CrossfeedChoice
import com.opentune.data.settings.EffectsQuality
import com.opentune.data.settings.EngineSettings
import com.opentune.data.settings.ReplayGainChoice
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
import com.opentune.playback.dsp.ImpulseMeasure
import com.opentune.playback.dsp.RoomParams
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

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
    // The engines' one handle: every card below reads this
    // snapshot and writes back through the same copy, so a knob
    // never reaches past its own field.
    val eng = pb.engines
    fun updateEngines(change: (EngineSettings) -> EngineSettings) {
        AppSettings.updatePlayback { it.copy(engines = change(it.engines)) }
    }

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
        // The chosen space's decay, measured from the engine's
        // own impulse answer off the composition path, once per
        // level: the figure under the card is the ring as
        // measured, and a level that never falls far enough to
        // measure honestly simply shows no line.
        val reverbDecay by produceState<Float?>(null, sound.reverb) {
            value = null
            val level = sound.reverb
            if (level != ReverbLevel.OFF) {
                value = withContext(Dispatchers.Default) {
                    ImpulseMeasure.measureRoom(
                        RoomParams(
                            size = level.size,
                            wet = level.wet,
                            damping = level.damping,
                            decay = level.decay,
                            tail = level.tail,
                            placed = false,
                        ),
                        48_000,
                        (level.decay * 1.4f + 1f).coerceAtMost(8f),
                    ).wholeSeconds
                }
            }
        }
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
            footer = {
                reverbDecay?.let { decay ->
                    EffectNote(
                        com.opentune.i18n.Tr.f(
                            "Measured decay of this space: {0} s",
                            "%.1f".format(decay),
                        ),
                    )
                }
                if (pb.room.enabled) {
                    EffectNote("The 3D room is on, and its tail is the reverb — this card shapes the space for when the room is off.")
                }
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

        // Crossfeed: plain stereo fed the way speakers feed ears —
        // each side crosses to the far ear delayed and dulled, or
        // both channels stand at speaker angles. The room, the
        // stem room and orbit already place sound around the
        // head, so while any of them stands this card stands
        // down rather than doubling the ear cues, and its footer
        // says so.
        var crossfeedVisible by remember { mutableStateOf(true) }
        val crossfeedOn = eng.crossfeed != CrossfeedChoice.OFF
        var lastCrossfeed by rememberSaveable {
            mutableStateOf(
                if (crossfeedOn) eng.crossfeed.name else CrossfeedChoice.CROSSFEED.name,
            )
        }
        val crossfeedTime = motion.rememberTime(crossfeedOn && crossfeedVisible && !reduced)
        EffectCard(
            title = "Crossfeed",
            summary = "Each ear hears a little of the other side, like speakers in a room — made for headphones",
            icon = ImageVector.vectorResource(AppIcons.Headphones),
            beta = true,
            checked = crossfeedOn,
            onChecked = { on ->
                updateEngines {
                    it.copy(
                        crossfeed = if (on) {
                            CrossfeedChoice.valueOf(lastCrossfeed)
                        } else {
                            CrossfeedChoice.OFF
                        },
                    )
                }
            },
            onVisible = { crossfeedVisible = it },
            preview = {
                CrossfeedPreview(
                    virtual = eng.crossfeed == CrossfeedChoice.VIRTUAL_SPEAKERS,
                    amount = eng.crossfeedAmount,
                    angleDeg = eng.speakerAngleDeg,
                    on = crossfeedOn,
                    time = crossfeedTime,
                    modifier = Modifier.fillMaxWidth().height(EffectStageHeight),
                    reduced = reduced,
                )
            },
            options = {
                PillSegmented(
                    listOf(CrossfeedChoice.CROSSFEED, CrossfeedChoice.VIRTUAL_SPEAKERS),
                    if (crossfeedOn) eng.crossfeed else CrossfeedChoice.valueOf(lastCrossfeed),
                    { it.label },
                    { mode ->
                        lastCrossfeed = mode.name
                        updateEngines { it.copy(crossfeed = mode) }
                    },
                )
                EffectSlider("Amount", percent(eng.crossfeedAmount), eng.crossfeedAmount, 0f..1f) { v ->
                    updateEngines { it.copy(crossfeedAmount = v) }
                }
                EffectSlider("Cutoff", hzLabel(eng.crossfeedCutoffHz), eng.crossfeedCutoffHz, 200f..2000f) { v ->
                    updateEngines { it.copy(crossfeedCutoffHz = v) }
                }
                EffectSlider("Feed", signedDb(eng.crossfeedFeedDb), eng.crossfeedFeedDb, -18f..0f) { v ->
                    updateEngines { it.copy(crossfeedFeedDb = v) }
                }
                if (eng.crossfeed == CrossfeedChoice.VIRTUAL_SPEAKERS) {
                    EffectSlider(
                        "Speaker angle",
                        "${eng.speakerAngleDeg.roundToInt()}°",
                        eng.speakerAngleDeg,
                        10f..60f,
                    ) { v -> updateEngines { it.copy(speakerAngleDeg = v) } }
                }
            },
            footer = if (pb.room.enabled || eng.stemRoom || orbitOn) {
                {
                    EffectNote("Crossfeed stands down while the 3D room, stem room or orbit is on — the ear cues would double.")
                }
            } else {
                null
            },
        )

        // Stem room: the song sorted by place — sub, voice,
        // centre and sides — each part standing in a room whose
        // walls answer. The footer keeps the promise honest:
        // sorting by where a sound sits, not separating it, and
        // a parametric head, not measured ears.
        var stemVisible by remember { mutableStateOf(true) }
        val stemTime = motion.rememberTime(eng.stemRoom && stemVisible && !reduced)
        EffectCard(
            title = "Stem room",
            summary = "The song's parts stand in a room: voice, sides and bass each in their place — made for headphones",
            icon = ImageVector.vectorResource(AppIcons.SpeakerGroup),
            beta = true,
            checked = eng.stemRoom,
            onChecked = { v -> updateEngines { it.copy(stemRoom = v) } },
            onVisible = { stemVisible = it },
            preview = {
                StemRoomPreview(
                    wet = eng.stemWet,
                    size = eng.stemSize,
                    voiceAzimuth = eng.stemVoiceAzimuth,
                    sidesAzimuth = eng.stemSidesAzimuth,
                    on = eng.stemRoom,
                    time = stemTime,
                    modifier = Modifier.fillMaxWidth().height(EffectStageHeight),
                    reduced = reduced,
                )
            },
            options = {
                EffectSlider("Wet", percent(eng.stemWet), eng.stemWet, 0f..1f) { v ->
                    updateEngines { it.copy(stemWet = v) }
                }
                EffectSlider("Size", percent(eng.stemSize), eng.stemSize, 0.4f..2f) { v ->
                    updateEngines { it.copy(stemSize = v) }
                }
                EffectSlider("Absorption", percent(eng.stemAbsorption), eng.stemAbsorption, 0f..1f) { v ->
                    updateEngines { it.copy(stemAbsorption = v) }
                }
                EffectSlider(
                    "Voice position",
                    "${eng.stemVoiceAzimuth.roundToInt()}°",
                    eng.stemVoiceAzimuth,
                    -60f..60f,
                ) { v -> updateEngines { it.copy(stemVoiceAzimuth = v) } }
                EffectSlider(
                    "Sides width",
                    "${eng.stemSidesAzimuth.roundToInt()}°",
                    eng.stemSidesAzimuth,
                    0f..90f,
                ) { v -> updateEngines { it.copy(stemSidesAzimuth = v) } }
            },
            footer = {
                EffectNote("Parts are sorted by where they sit in the mix, not separated — a centred guitar rides with the voice. The ears are a parametric head, not measured ears, so placing is a strong hint, not a promise.")
            },
        )

        // Studio rack: one fixed-order chain of studio units.
        // Each unit is its own switch in the footer, standing
        // whether the rack is on or not; the options hold the
        // main knob of every unit that is on, so the card never
        // shows a slider for a unit that is silent.
        var rackVisible by remember { mutableStateOf(true) }
        val rackTime = motion.rememberTime(eng.studioRack && rackVisible && !reduced)
        EffectCard(
            title = "Studio rack",
            summary = "Studio units in one chain: gate, compressor, saturation, filter, chorus, delay and more",
            icon = ImageVector.vectorResource(AppIcons.Tune),
            beta = true,
            checked = eng.studioRack,
            onChecked = { v -> updateEngines { it.copy(studioRack = v) } },
            onVisible = { rackVisible = it },
            preview = {
                StudioRackPreview(
                    gate = eng.gate,
                    compressor = eng.compressor,
                    transient = eng.transient,
                    saturation = eng.saturation,
                    filter = eng.filter,
                    chorus = eng.chorus,
                    delay = eng.delay,
                    stereo = eng.stereo,
                    mono = eng.mono,
                    on = eng.studioRack,
                    time = rackTime,
                    modifier = Modifier.fillMaxWidth().height(EffectStageHeight),
                    reduced = reduced,
                )
            },
            options = {
                val anyUnit = eng.gate || eng.compressor || eng.transient || eng.saturation ||
                        eng.filter || eng.chorus || eng.delay || eng.stereo
                if (!anyUnit) {
                    Text(
                        tr("Turn a unit on below and its main knob stands here."),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (eng.gate) {
                    EffectSlider(
                        "Gate threshold",
                        signedDb(eng.gateThresholdDb),
                        eng.gateThresholdDb,
                        -60f..0f,
                    ) { v -> updateEngines { it.copy(gateThresholdDb = v) } }
                }
                if (eng.compressor) {
                    EffectSlider(
                        "Compressor amount",
                        percent(eng.compressorAmount),
                        eng.compressorAmount,
                        0f..1f,
                    ) { v -> updateEngines { it.copy(compressorAmount = v) } }
                }
                if (eng.transient) {
                    EffectSlider(
                        "Transient attack",
                        percent(eng.transientAttack),
                        eng.transientAttack,
                        -1f..1f,
                    ) { v -> updateEngines { it.copy(transientAttack = v) } }
                }
                if (eng.saturation) {
                    EffectSlider(
                        "Saturation drive",
                        "%.1f×".format(eng.saturationDrive),
                        eng.saturationDrive,
                        1f..10f,
                    ) { v -> updateEngines { it.copy(saturationDrive = v) } }
                }
                if (eng.filter) {
                    EffectSlider(
                        "Filter cutoff",
                        hzLabel(eng.filterCutoffHz),
                        eng.filterCutoffHz,
                        200f..16000f,
                    ) { v -> updateEngines { it.copy(filterCutoffHz = v) } }
                }
                if (eng.chorus) {
                    EffectSlider("Chorus mix", percent(eng.chorusMix), eng.chorusMix, 0f..1f) { v ->
                        updateEngines { it.copy(chorusMix = v) }
                    }
                }
                if (eng.delay) {
                    EffectSlider("Delay mix", percent(eng.delayMix), eng.delayMix, 0f..1f) { v ->
                        updateEngines { it.copy(delayMix = v) }
                    }
                    EffectSlider(
                        "Delay time",
                        "${eng.delayTimeMs.roundToInt()} ms",
                        eng.delayTimeMs,
                        20f..1000f,
                    ) { v -> updateEngines { it.copy(delayTimeMs = v) } }
                }
                if (eng.stereo) {
                    EffectSlider("Stereo width", percent(eng.stereoWidth), eng.stereoWidth, 0f..2f) { v ->
                        updateEngines { it.copy(stereoWidth = v) }
                    }
                }
            },
            footer = {
                RowDivider()
                ToggleRow(
                    "Gate", eng.gate,
                    { v -> updateEngines { it.copy(gate = v) } },
                    summary = "Silence under the threshold stays silent",
                    icon = ImageVector.vectorResource(AppIcons.BlurOff),
                )
                RowDivider()
                ToggleRow(
                    "Compressor", eng.compressor,
                    { v -> updateEngines { it.copy(compressor = v) } },
                    summary = "Loud parts held, quiet parts lifted",
                    icon = ImageVector.vectorResource(AppIcons.GraphicEq),
                )
                RowDivider()
                ToggleRow(
                    "Transient", eng.transient,
                    { v -> updateEngines { it.copy(transient = v) } },
                    summary = "The attack of each note, sharpened or softened",
                    icon = ImageVector.vectorResource(AppIcons.Flare),
                )
                RowDivider()
                ToggleRow(
                    "Saturation", eng.saturation,
                    { v -> updateEngines { it.copy(saturation = v) } },
                    summary = "Warm drive that thickens as it rises",
                    icon = ImageVector.vectorResource(AppIcons.Gradient),
                )
                RowDivider()
                ToggleRow(
                    "Filter", eng.filter,
                    { v -> updateEngines { it.copy(filter = v) } },
                    summary = "Everything above the cutoff rolls away",
                    icon = ImageVector.vectorResource(AppIcons.FilterAlt),
                )
                RowDivider()
                ToggleRow(
                    "Chorus", eng.chorus,
                    { v -> updateEngines { it.copy(chorus = v) } },
                    summary = "A slow-moving copy thickens the sound",
                    icon = ImageVector.vectorResource(AppIcons.Waves),
                )
                RowDivider()
                ToggleRow(
                    "Delay", eng.delay,
                    { v -> updateEngines { it.copy(delay = v) } },
                    summary = "Echoes that answer each note",
                    icon = ImageVector.vectorResource(AppIcons.Timer),
                )
                RowDivider()
                ToggleRow(
                    "Stereo", eng.stereo,
                    { v -> updateEngines { it.copy(stereo = v) } },
                    summary = "How wide the two sides stand apart",
                    icon = ImageVector.vectorResource(AppIcons.SwapHoriz),
                )
                RowDivider()
                ToggleRow(
                    "Mono", eng.mono,
                    { v -> updateEngines { it.copy(mono = v) } },
                    summary = "Both sides folded into one",
                    icon = ImageVector.vectorResource(AppIcons.Lens),
                )
            },
        )

        // Mixer: the dry sound, the rack and the room as
        // parallel lanes instead of one chain, each lane's
        // level its own slider. A send whose effect is off
        // stays silent, and the footer says so before anyone
        // wonders where the lane went.
        var mixerVisible by remember { mutableStateOf(true) }
        val mixerTime = motion.rememberTime(eng.mixer && mixerVisible && !reduced)
        EffectCard(
            title = "Mixer",
            summary = "Dry sound, studio rack and room as parallel lanes you blend",
            icon = ImageVector.vectorResource(AppIcons.Equalizer),
            beta = true,
            checked = eng.mixer,
            onChecked = { v -> updateEngines { it.copy(mixer = v) } },
            onVisible = { mixerVisible = it },
            preview = {
                MixerPreview(
                    dry = eng.mixerDry,
                    rackSend = eng.mixerRackSend,
                    roomSend = eng.mixerRoomSend,
                    midSide = eng.mixerMidSide,
                    on = eng.mixer,
                    time = mixerTime,
                    modifier = Modifier.fillMaxWidth().height(EffectStageHeight),
                    reduced = reduced,
                )
            },
            options = {
                EffectSlider("Dry", percent(eng.mixerDry), eng.mixerDry, 0f..1.5f) { v ->
                    updateEngines { it.copy(mixerDry = v) }
                }
                EffectSlider("Rack send", percent(eng.mixerRackSend), eng.mixerRackSend, 0f..1.5f) { v ->
                    updateEngines { it.copy(mixerRackSend = v) }
                }
                EffectSlider("Room send", percent(eng.mixerRoomSend), eng.mixerRoomSend, 0f..1.5f) { v ->
                    updateEngines { it.copy(mixerRoomSend = v) }
                }
            },
            footer = {
                RowDivider()
                ToggleRow(
                    "Mid/side lanes", eng.mixerMidSide,
                    { v -> updateEngines { it.copy(mixerMidSide = v) } },
                    summary = "Lanes carry the centre and the sides apart",
                    icon = ImageVector.vectorResource(AppIcons.VerticalSplit),
                )
                EffectNote("With the mixer on, the studio rack and the room become parallel sends instead of standing in the chain. A send whose effect is off stays silent.")
            },
        )

        // ReplayGain & preamp: songs that carry their own
        // loudness tag are evened by it, by track or by album,
        // with a free preamp over everything. No switch — Off
        // in the segmented choice is off — so the card stands
        // open, and its footer says plainly what an untagged
        // song does.
        var replayVisible by remember { mutableStateOf(true) }
        val replayTime = motion.rememberTime(
            eng.replayGain != ReplayGainChoice.OFF && replayVisible && !reduced,
        )
        EffectCard(
            title = "ReplayGain & preamp",
            summary = "Songs carry their own loudness tag; playback evens them by it",
            icon = ImageVector.vectorResource(AppIcons.BarChart),
            beta = true,
            value = eng.replayGain.label,
            expanded = true,
            onVisible = { replayVisible = it },
            preview = {
                ReplayGainPreview(
                    on = eng.replayGain != ReplayGainChoice.OFF,
                    preampDb = eng.loudnessPreampDb,
                    time = replayTime,
                    modifier = Modifier.fillMaxWidth().height(EffectStageHeight),
                    reduced = reduced,
                )
            },
            options = {
                PillSegmented(
                    ReplayGainChoice.entries, eng.replayGain,
                    { it.label },
                    { v -> updateEngines { it.copy(replayGain = v) } },
                )
                EffectSlider(
                    "Preamp",
                    signedDb(eng.loudnessPreampDb),
                    eng.loudnessPreampDb,
                    -15f..15f,
                ) { v -> updateEngines { it.copy(loudnessPreampDb = v) } }
            },
            footer = {
                RowDivider()
                ToggleRow(
                    "Prevent clipping", eng.preventClipping,
                    { v -> updateEngines { it.copy(preventClipping = v) } },
                    summary = "Positive gain stops at the song's tagged peak",
                    icon = ImageVector.vectorResource(AppIcons.VolumeUp),
                )
                EffectNote("A song with no loudness tag plays at its own level, with the preamp over it.")
            },
        )

        // Effects performance: how much of the phone the
        // effects may spend. Quality is a choice, not a
        // switch, so the card stands open; the watchdog in
        // the footer is the promise behind it — on a weak
        // phone the quality steps down, the music never
        // stutters.
        var performanceVisible by remember { mutableStateOf(true) }
        val performanceTime = motion.rememberTime(
            eng.quality == EffectsQuality.AUTO && performanceVisible && !reduced,
        )
        EffectCard(
            title = "Effects performance",
            summary = "How much of the phone the effects may spend",
            icon = ImageVector.vectorResource(AppIcons.Memory),
            beta = true,
            value = eng.quality.label,
            expanded = true,
            onVisible = { performanceVisible = it },
            preview = {
                PerformancePreview(
                    quality = eng.quality,
                    watchdog = eng.watchdog,
                    time = performanceTime,
                    modifier = Modifier.fillMaxWidth().height(EffectStageHeight),
                    reduced = reduced,
                )
            },
            options = {
                PillSegmented(
                    EffectsQuality.entries, eng.quality,
                    { it.label },
                    { v -> updateEngines { it.copy(quality = v) } },
                )
            },
            footer = {
                RowDivider()
                ToggleRow(
                    "CPU watchdog", eng.watchdog,
                    { v -> updateEngines { it.copy(watchdog = v) } },
                    summary = "If effects overrun the phone, sound goes dry for a moment instead of stuttering",
                    icon = ImageVector.vectorResource(AppIcons.Watch),
                )
                EffectNote("On a weak phone the effects step their quality down to fit. The music itself never stutters for a picture or a room.")
            },
        )
        Spacer(Modifier.height(16.dp))
    }
}

/**
 * The engine cards' pictures, in the one picture system every
 * card already stands in: a 132dp stage, one large subject read
 * at a glance, the real values drawn, the off state drawn rather
 * than empty, and every change eased — the switch on a 400ms
 * tween, values on springs — so nothing ever jumps. Glow, core
 * and highlight mark the moving point, dashed lines are the
 * guide, and dots run along the paths the sound takes.
 *
 * Performance is the same contract as the rest of the gallery:
 * the shared clock is read only inside the draw phase, each
 * caller gates it on on + visible + not reduced, paths are
 * remembered and reset rather than allocated, and every picture
 * is a bounded handful of shapes. A stopped clock repaints
 * nothing.
 */

private fun DrawScope.engineGlowDot(at: Offset, radius: Float, color: Color, strength: Float = 1f) {
    drawCircle(color.copy(alpha = 0.16f * strength), radius * 2.4f, at)
    drawCircle(color.copy(alpha = 0.28f * strength), radius * 1.55f, at)
    drawCircle(color.copy(alpha = (0.95f * strength).coerceAtMost(1f)), radius, at)
    drawCircle(
        Color.White.copy(alpha = 0.75f * strength),
        radius * 0.34f,
        Offset(at.x - radius * 0.32f, at.y - radius * 0.32f),
    )
}

private fun DrawScope.engineFlowDot(from: Offset, to: Offset, phase: Float, color: Color, strength: Float) {
    val f = phase - phase.toInt()
    engineGlowDot(
        Offset(from.x + (to.x - from.x) * f, from.y + (to.y - from.y) * f),
        2.6.dp.toPx(),
        color,
        strength * (1f - f * 0.5f),
    )
}

/**
 * Crossfeed as the head it is heard in, at the spatial picture's
 * own numbers: head centre at 0.66 of the stage, radius 17dp,
 * nose up, ears at the rim. Off, each side sits inside its own
 * ear. On, the channels step outside the ears and bleed round
 * the head into the far ear along dashed arcs whose flow runs
 * at 40dp a second, the bleed as strong as the Amount slider.
 * Virtual speakers crossfades in over 500ms: two speaker boxes
 * on a ring of min(0.36w, 0.55h) at the chosen angle, eased on
 * the angle spring, flow lines to both ears — the far ear's
 * line carrying the Amount.
 */
@Composable
private fun CrossfeedPreview(
    virtual: Boolean,
    amount: Float,
    angleDeg: Float,
    on: Boolean,
    time: State<Float>,
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val ink = MaterialTheme.colorScheme.onSurface
    val shown by animateFloatAsState(
        if (on) 1f else 0f,
        tween(if (reduced) 0 else 400),
        label = "crossfeedOn",
    )
    val mode by animateFloatAsState(
        if (virtual) 1f else 0f,
        tween(if (reduced) 0 else 500),
        label = "crossfeedMode",
    )
    val shownAmount by animateFloatAsState(
        amount,
        if (reduced) tween(0) else spring(dampingRatio = 0.9f, stiffness = 110f),
        label = "crossfeedAmount",
    )
    val shownAngle by animateFloatAsState(
        angleDeg,
        if (reduced) tween(0) else spring(dampingRatio = 0.8f, stiffness = 140f),
        label = "speakerAngle",
    )
    val nosePath = remember { Path() }
    val arcPath = remember { Path() }
    Canvas(modifier) {
        val t = time.value
        val head = Offset(size.width / 2f, size.height * 0.66f)
        val r = 17.dp.toPx()
        val earL = Offset(head.x - r, head.y)
        val earR = Offset(head.x + r, head.y)
        drawCircle(ink.copy(alpha = 0.9f), r, head, style = Stroke(1.6.dp.toPx()))
        val nose = nosePath.apply {
            reset()
            moveTo(head.x - 4.dp.toPx(), head.y - r + 1.dp.toPx())
            lineTo(head.x, head.y - r - 6.dp.toPx())
            lineTo(head.x + 4.dp.toPx(), head.y - r + 1.dp.toPx())
        }
        drawPath(nose, ink.copy(alpha = 0.9f), style = Stroke(1.6.dp.toPx()))
        drawCircle(ink, 3.dp.toPx(), earL)
        drawCircle(ink, 3.dp.toPx(), earR)

        val inside = 1f - shown
        if (inside > 0.01f) {
            drawCircle(primary.copy(alpha = 0.7f * inside), 5.dp.toPx(), Offset(head.x - r * 0.45f, head.y))
            drawCircle(tertiary.copy(alpha = 0.7f * inside), 5.dp.toPx(), Offset(head.x + r * 0.45f, head.y))
        }
        if (shown <= 0.01f) return@Canvas

        // Crossfeed mode: dashed arcs round the head.
        val cross = shown * (1f - mode)
        if (cross > 0.01f) {
            val lift = r * 2.4f
            fun leak(from: Offset, to: Offset, color: Color) {
                val path = arcPath.apply {
                    reset()
                    moveTo(from.x, from.y - 4.dp.toPx())
                    cubicTo(from.x, from.y - lift, to.x, to.y - lift, to.x, to.y - 4.dp.toPx())
                }
                drawPath(
                    path,
                    color.copy(alpha = 0.55f * cross * (0.3f + 0.7f * shownAmount)),
                    style = Stroke(
                        1.8.dp.toPx(),
                        cap = StrokeCap.Round,
                        pathEffect = PathEffect.dashPathEffect(
                            floatArrayOf(5.dp.toPx(), 5.dp.toPx()),
                            if (reduced) 0f else -t * 40.dp.toPx(),
                        ),
                    ),
                )
            }
            leak(earL, earR, primary)
            leak(earR, earL, tertiary)
            drawCircle(primary.copy(alpha = 0.8f * cross), 5.dp.toPx(), Offset(earL.x - 10.dp.toPx(), earL.y))
            drawCircle(tertiary.copy(alpha = 0.8f * cross), 5.dp.toPx(), Offset(earR.x + 10.dp.toPx(), earR.y))
        }

        // Virtual speakers: boxes on the ring at the chosen angle.
        val speakers = shown * mode
        if (speakers > 0.01f) {
            val rad = Math.toRadians(shownAngle.toDouble()).toFloat()
            val ring = minOf(size.width * 0.36f, size.height * 0.55f)
            val spkL = Offset(head.x - sin(rad) * ring, head.y - cos(rad) * ring)
            val spkR = Offset(head.x + sin(rad) * ring, head.y - cos(rad) * ring)
            drawCircle(
                ink.copy(alpha = 0.18f * speakers),
                ring,
                head,
                style = Stroke(
                    1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 5.dp.toPx())),
                ),
            )
            fun feed(spk: Offset, near: Offset, far: Offset, color: Color) {
                drawLine(
                    color.copy(alpha = 0.75f * speakers),
                    spk,
                    near,
                    1.8.dp.toPx(),
                    StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(
                        floatArrayOf(5.dp.toPx(), 5.dp.toPx()),
                        if (reduced) 0f else -t * 40.dp.toPx(),
                    ),
                )
                drawLine(
                    color.copy(alpha = (0.15f + 0.5f * shownAmount) * speakers),
                    spk,
                    far,
                    1.2.dp.toPx(),
                    StrokeCap.Round,
                )
                if (!reduced) engineFlowDot(spk, near, t * 0.5f, color, speakers)
                val half = 7.dp.toPx()
                drawRoundRect(
                    color.copy(alpha = 0.9f * speakers),
                    Offset(spk.x - half, spk.y - half),
                    Size(half * 2f, half * 2f),
                    CornerRadius(3.dp.toPx()),
                    style = Stroke(1.6.dp.toPx()),
                )
                engineGlowDot(spk, 3.dp.toPx(), color, speakers)
            }
            feed(spkL, earL, earR, primary)
            feed(spkR, earR, earL, tertiary)
        }
    }
}

/**
 * The stem room as the room it is: walls standing where Size
 * puts them on the room spring, the listener below, and the
 * parts as glowing points at their real azimuths — voice,
 * sides, bass at the centre. On, bounded echo rings leave the
 * voice and die against the walls as strong as Wet; off, the
 * parts sit plain inside the outline and nothing answers.
 */
@Composable
private fun StemRoomPreview(
    wet: Float,
    size: Float,
    voiceAzimuth: Float,
    sidesAzimuth: Float,
    on: Boolean,
    time: State<Float>,
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    val shown by animateFloatAsState(
        if (on) 1f else 0f,
        tween(if (reduced) 0 else 400),
        label = "stemOn",
    )
    val shownSize by animateFloatAsState(
        size,
        if (reduced) tween(0) else spring(dampingRatio = 0.8f, stiffness = 120f),
        label = "stemSize",
    )
    val shownWet by animateFloatAsState(
        wet,
        if (reduced) tween(0) else spring(dampingRatio = 0.9f, stiffness = 110f),
        label = "stemWet",
    )
    val shownVoice by animateFloatAsState(
        voiceAzimuth,
        if (reduced) tween(0) else spring(dampingRatio = 0.85f, stiffness = 120f),
        label = "stemVoice",
    )
    val shownSides by animateFloatAsState(
        sidesAzimuth,
        if (reduced) tween(0) else spring(dampingRatio = 0.85f, stiffness = 120f),
        label = "stemSides",
    )
    Canvas(modifier) {
        val t = time.value
        val cx = this.size.width / 2f
        val cy = this.size.height * 0.52f
        val roomW = this.size.width * (0.42f + 0.16f * (shownSize - 0.4f) / 1.6f)
        val roomH = this.size.height * 0.82f
        drawRoundRect(
            faint.copy(alpha = 0.45f),
            Offset(cx - roomW / 2f, cy - roomH / 2f),
            Size(roomW, roomH),
            CornerRadius(14.dp.toPx()),
            style = Stroke(1.6.dp.toPx()),
        )
        val listener = Offset(cx, cy + roomH * 0.34f)
        fun place(azimuthDeg: Float, depth: Float): Offset {
            val rad = Math.toRadians(azimuthDeg.toDouble()).toFloat()
            return Offset(cx + sin(rad) * roomW * 0.42f, cy - cos(rad) * roomH * depth)
        }
        val voice = place(shownVoice, 0.30f)
        // Echo rings: three fronts at most, derived from the
        // clock, so a stopped clock strands nothing.
        if (shown > 0.01f && !reduced) {
            for (i in 0 until 3) {
                val f = (t * 0.45f + i / 3f) % 1f
                drawCircle(
                    primary.copy(alpha = (1f - f) * 0.35f * shown * (0.3f + shownWet)),
                    roomH * (0.10f + 0.36f * f),
                    voice,
                    style = Stroke(1.4.dp.toPx()),
                )
            }
        }
        fun part(at: Offset, radius: Float, color: Color) {
            drawLine(
                color.copy(alpha = 0.25f * (0.35f + 0.65f * shown)),
                listener,
                at,
                1.dp.toPx(),
                StrokeCap.Round,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.dp.toPx())),
            )
            engineGlowDot(at, radius, color, 0.35f + 0.65f * shown)
        }
        part(place(-shownSides, 0.22f), 4.dp.toPx(), tertiary)
        part(place(shownSides, 0.22f), 4.dp.toPx(), tertiary)
        part(Offset(cx, cy + roomH * 0.04f), 4.5f.dp.toPx(), faint)
        part(voice, 5.dp.toPx(), primary)
        engineGlowDot(listener, 4.dp.toPx(), faint, 0.9f)
    }
}

/**
 * The studio rack as its chain: nine unit boxes the wave
 * travels through, lit units standing in colour with their
 * lamp on, silent units faint. Each unit eases in on its own
 * 400ms tween as it is switched, the wave is filled against
 * its flat line like every curve picture, and a flow dot runs
 * the chain while the rack is on.
 */
@Composable
private fun StudioRackPreview(
    gate: Boolean,
    compressor: Boolean,
    transient: Boolean,
    saturation: Boolean,
    filter: Boolean,
    chorus: Boolean,
    delay: Boolean,
    stereo: Boolean,
    mono: Boolean,
    on: Boolean,
    time: State<Float>,
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
) {
    val primary = MaterialTheme.colorScheme.primary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    val shown by animateFloatAsState(
        if (on) 1f else 0f,
        tween(if (reduced) 0 else 400),
        label = "rackOn",
    )
    val unitSpec = tween<Float>(if (reduced) 0 else 400)
    val u0 by animateFloatAsState(if (gate) 1f else 0f, unitSpec, label = "gate")
    val u1 by animateFloatAsState(if (compressor) 1f else 0f, unitSpec, label = "compressor")
    val u2 by animateFloatAsState(if (transient) 1f else 0f, unitSpec, label = "transient")
    val u3 by animateFloatAsState(if (saturation) 1f else 0f, unitSpec, label = "saturation")
    val u4 by animateFloatAsState(if (filter) 1f else 0f, unitSpec, label = "filter")
    val u5 by animateFloatAsState(if (chorus) 1f else 0f, unitSpec, label = "chorus")
    val u6 by animateFloatAsState(if (delay) 1f else 0f, unitSpec, label = "delay")
    val u7 by animateFloatAsState(if (stereo) 1f else 0f, unitSpec, label = "stereo")
    val u8 by animateFloatAsState(if (mono) 1f else 0f, unitSpec, label = "mono")
    val wavePath = remember { Path() }
    val fillPath = remember { Path() }
    Canvas(modifier) {
        val t = time.value
        val units = floatArrayOf(u0, u1, u2, u3, u4, u5, u6, u7, u8)
        val left = size.width * 0.07f
        val right = size.width * 0.93f
        val step = (right - left) / units.size
        val top = size.height * 0.22f
        val bottom = size.height * 0.78f
        val midY = size.height / 2f
        for (i in units.indices) {
            val x = left + step * i + step * 0.16f
            val w = step * 0.68f
            val litUnit = units[i] * (0.35f + 0.65f * shown)
            drawRoundRect(
                faint.copy(alpha = 0.14f),
                Offset(x, top),
                Size(w, bottom - top),
                CornerRadius(6.dp.toPx()),
            )
            if (litUnit > 0.01f) {
                drawRoundRect(
                    primary.copy(alpha = 0.30f * litUnit),
                    Offset(x, top),
                    Size(w, bottom - top),
                    CornerRadius(6.dp.toPx()),
                )
                drawRoundRect(
                    primary.copy(alpha = 0.85f * litUnit),
                    Offset(x, top),
                    Size(w, bottom - top),
                    CornerRadius(6.dp.toPx()),
                    style = Stroke(1.4.dp.toPx()),
                )
            }
            engineGlowDot(
                Offset(x + w / 2f, top + 9.dp.toPx()),
                2.6.dp.toPx(),
                if (units[i] > 0.5f) primary else faint,
                0.35f + 0.65f * litUnit,
            )
        }
        val wave = wavePath.apply { reset() }
        val fill = fillPath.apply {
            reset()
            moveTo(left, midY)
        }
        for (i in 0..56) {
            val f = i / 56f
            val x = left + (right - left) * f
            val y = midY + sin(f * 12f + if (reduced) 0f else t * 2.4f) *
                    size.height * 0.13f * (0.35f + 0.65f * shown)
            if (i == 0) wave.moveTo(x, y) else wave.lineTo(x, y)
            fill.lineTo(x, y)
        }
        fill.lineTo(right, midY)
        fill.close()
        drawPath(
            fill,
            Brush.verticalGradient(
                listOf(primary.copy(alpha = 0.18f * (0.35f + 0.65f * shown)), Color.Transparent),
                size.height * 0.12f,
                midY,
            ),
        )
        drawPath(
            wave,
            primary.copy(alpha = 0.35f + 0.55f * shown),
            style = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round),
        )
        if (shown > 0.01f && !reduced) {
            engineFlowDot(Offset(left, midY), Offset(right, midY), t * 0.35f, primary, shown)
        }
    }
}

/**
 * The mixer as its three lanes: dry, rack send, room send,
 * each lane filled to its real level on a spring, its knob a
 * glowing point, flow dots running the lanes while it is on.
 * Mid/side stands as the dashed centre line the lanes split
 * around. Off, the lanes stand faint at their levels.
 */
@Composable
private fun MixerPreview(
    dry: Float,
    rackSend: Float,
    roomSend: Float,
    midSide: Boolean,
    on: Boolean,
    time: State<Float>,
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
) {
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    val shown by animateFloatAsState(
        if (on) 1f else 0f,
        tween(if (reduced) 0 else 400),
        label = "mixerOn",
    )
    val laneSpec = if (reduced) tween<Float>(0) else spring(dampingRatio = 0.9f, stiffness = 110f)
    val shownDry by animateFloatAsState(dry, laneSpec, label = "dry")
    val shownRack by animateFloatAsState(rackSend, laneSpec, label = "rackSend")
    val shownRoom by animateFloatAsState(roomSend, laneSpec, label = "roomSend")
    val shownMidSide by animateFloatAsState(
        if (midSide) 1f else 0f,
        tween(if (reduced) 0 else 400),
        label = "midSide",
    )
    Canvas(modifier) {
        val t = time.value
        val left = size.width * 0.10f
        val right = size.width * 0.90f
        val levels = floatArrayOf(shownDry, shownRack, shownRoom)
        for (i in levels.indices) {
            val y = size.height * (0.28f + 0.22f * i)
            val color = if (i == 1) tertiary else primary
            drawLine(
                faint.copy(alpha = 0.25f),
                Offset(left, y),
                Offset(right, y),
                5.dp.toPx(),
                StrokeCap.Round,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 6.dp.toPx())),
            )
            val fill = (levels[i] / 1.5f).coerceIn(0f, 1f)
            val endX = left + (right - left) * fill
            drawLine(
                color.copy(alpha = (0.30f + 0.60f * fill) * (0.35f + 0.65f * shown)),
                Offset(left, y),
                Offset(endX, y),
                5.dp.toPx(),
                StrokeCap.Round,
            )
            engineGlowDot(Offset(endX, y), 5.dp.toPx(), color, 0.35f + 0.65f * shown)
            if (shown > 0.01f && !reduced && fill > 0.05f) {
                engineFlowDot(Offset(left, y), Offset(endX, y), t * 0.4f + i / 3f, color, shown)
            }
        }
        if (shownMidSide > 0.01f) {
            drawLine(
                faint.copy(alpha = 0.55f * shownMidSide),
                Offset(size.width / 2f, size.height * 0.16f),
                Offset(size.width / 2f, size.height * 0.84f),
                1.2.dp.toPx(),
                StrokeCap.Round,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 5.dp.toPx())),
            )
        }
    }
}

private val REPLAY_HEIGHTS = floatArrayOf(0.30f, 0.72f, 0.45f, 0.88f, 0.55f, 0.36f, 0.66f, 0.50f)

/**
 * ReplayGain as the songs it evens: bars at their own uneven
 * heights in faint outline, and on, each bar eased over
 * 400ms toward the dashed target line the preamp sets, on
 * the preamp spring. Off, the bars stand uneven — the
 * picture explains the difference while it is off.
 */
@Composable
private fun ReplayGainPreview(
    on: Boolean,
    preampDb: Float,
    time: State<Float>,
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
) {
    val primary = MaterialTheme.colorScheme.primary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    val shown by animateFloatAsState(
        if (on) 1f else 0f,
        tween(if (reduced) 0 else 400),
        label = "replayOn",
    )
    val shownPreamp by animateFloatAsState(
        preampDb,
        if (reduced) tween(0) else spring(dampingRatio = 0.9f, stiffness = 110f),
        label = "preamp",
    )
    Canvas(modifier) {
        val t = time.value
        val left = size.width * 0.09f
        val right = size.width * 0.91f
        val midY = size.height / 2f
        val step = (right - left) / REPLAY_HEIGHTS.size
        val target = 0.55f + shownPreamp / 15f * 0.18f
        for (i in REPLAY_HEIGHTS.indices) {
            val own = REPLAY_HEIGHTS[i]
            val drift = if (shown > 0.01f && !reduced) sin(t * 1.6f + i) * 0.015f * shown else 0f
            val level = own + (own + (target - own) * 0.82f + drift - own) * shown
            val x = left + step * i + step * 0.22f
            val w = step * 0.56f
            drawRoundRect(
                faint.copy(alpha = 0.16f),
                Offset(x, midY - size.height * 0.36f * own),
                Size(w, size.height * 0.72f * own),
                CornerRadius(4.dp.toPx()),
            )
            val h = size.height * 0.36f * level
            drawRoundRect(
                primary.copy(alpha = 0.35f + 0.50f * shown),
                Offset(x, midY - h),
                Size(w, h * 2f),
                CornerRadius(4.dp.toPx()),
            )
        }
        val targetY = midY - size.height * 0.36f * target
        drawLine(
            primary.copy(alpha = 0.25f + 0.45f * shown),
            Offset(left - 6.dp.toPx(), targetY),
            Offset(right + 6.dp.toPx(), targetY),
            1.4.dp.toPx(),
            StrokeCap.Round,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 5.dp.toPx())),
        )
    }
}

/**
 * Effects performance as the budget it is: four steps, the
 * chosen quality filled to its step on a spring. Auto
 * breathes between the middle steps — the phone chooses,
 * and the picture says it is choosing — and its clock runs
 * only for Auto, so a fixed quality repaints nothing. The
 * watchdog stands as a ringed point that pulses while it
 * guards.
 */
@Composable
private fun PerformancePreview(
    quality: EffectsQuality,
    watchdog: Boolean,
    time: State<Float>,
    modifier: Modifier = Modifier,
    reduced: Boolean = false,
) {
    val primary = MaterialTheme.colorScheme.primary
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    val target = when (quality) {
        EffectsQuality.LOW -> 1f
        EffectsQuality.MEDIUM -> 2f
        EffectsQuality.HIGH -> 3f
        EffectsQuality.AUTO -> 2f
    }
    val shownLevel by animateFloatAsState(
        target,
        if (reduced) tween(0) else spring(dampingRatio = 0.85f, stiffness = 120f),
        label = "quality",
    )
    val shownWatchdog by animateFloatAsState(
        if (watchdog) 1f else 0f,
        tween(if (reduced) 0 else 400),
        label = "watchdog",
    )
    Canvas(modifier) {
        val t = time.value
        val left = size.width * 0.14f
        val right = size.width * 0.86f
        val bottom = size.height * 0.80f
        val step = (right - left) / 4f
        val level = if (quality == EffectsQuality.AUTO && !reduced) {
            shownLevel + sin(t * 1.8f) * 0.45f
        } else {
            shownLevel
        }
        for (i in 0 until 4) {
            val h = size.height * (0.20f + 0.15f * i)
            val x = left + step * i + step * 0.18f
            val w = step * 0.64f
            val filled = (level - i).coerceIn(0f, 1f)
            drawRoundRect(
                faint.copy(alpha = 0.16f),
                Offset(x, bottom - h),
                Size(w, h),
                CornerRadius(6.dp.toPx()),
            )
            if (filled > 0f) {
                drawRoundRect(
                    primary.copy(alpha = 0.45f + 0.45f * filled),
                    Offset(x, bottom - h * filled),
                    Size(w, h * filled),
                    CornerRadius(6.dp.toPx()),
                )
                drawRoundRect(
                    primary.copy(alpha = 0.85f * filled),
                    Offset(x, bottom - h * filled),
                    Size(w, h * filled),
                    CornerRadius(6.dp.toPx()),
                    style = Stroke(1.4.dp.toPx()),
                )
            }
        }
        if (shownWatchdog > 0.01f) {
            val at = Offset(right + 14.dp.toPx(), bottom - size.height * 0.55f)
            val pulse = if (reduced) 0f else (sin(t * 2.2f) * 0.5f + 0.5f) * 3.dp.toPx()
            drawCircle(
                primary.copy(alpha = 0.35f * shownWatchdog),
                8.dp.toPx() + pulse,
                at,
                style = Stroke(1.4.dp.toPx()),
            )
            engineGlowDot(at, 4.dp.toPx(), primary, shownWatchdog)
        }
    }
}

/** A knob's share read as a plain percent, over 100 when it can boost. */
private fun percent(v: Float): String = "${(v * 100).roundToInt()}%"

/** A decibel value with its sign, one decimal. */
private fun signedDb(v: Float): String =
    "${if (v >= 0f) "+" else ""}${"%.1f".format(v)} dB"

/** A frequency in Hz, stepping to kHz where Hz stops reading well. */
private fun hzLabel(v: Float): String =
    if (v >= 1000f) "%.1f kHz".format(v / 1000f) else "${v.roundToInt()} Hz"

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
