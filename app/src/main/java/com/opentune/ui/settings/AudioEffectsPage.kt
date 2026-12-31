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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import com.opentune.playback.dsp.CrossfeedParams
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
import com.opentune.ui.components.rememberHaptics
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
 * screen — the speed picture at Normal included, because a
 * record at 1x is still turning. Switching an effect off in
 * view settles its picture smoothly to rest instead of
 * freezing it mid-pose. Presets stand at the top as one-tap
 * whole sounds; every
 * effect below them is its own card with its controls inside it,
 * folded away while it is off. Only the 3D room opens its own
 * page — its placing and shaping do not fit a card.
 *
 * Each card is its own item in the page's list, so opening the
 * page composes only the cards the screen can show; the rest
 * arrive as they are scrolled to, exactly as they stood. Every
 * picture stands as a still first frame until the page has
 * landed — transition settled, whole frames presented — and
 * holds still under Reduce animation and Lite mode alike, so
 * the entrance never competes with a clock or a spring and the
 * settled page is the page it always was.
 */

/**
 * What the gallery keeps between visits, held above the page
 * switch: the one picture clock, the turntable link (a way of
 * moving the sliders, not part of the sound, so a preset tap
 * can set it the way the sheet did), and each reverb level's
 * measured decay, bounded by the levels themselves.
 */
internal class AudioEffectsSession {
    val motion = PreviewMotion()
    var linked by mutableStateOf<Boolean?>(null)
    val reverbDecay = mutableMapOf<ReverbLevel, Float?>()
}

/** The gallery as items of the settings list, one card each. */
internal fun LazyListScope.audioEffectsItems(
    session: AudioEffectsSession,
    onOpenRoom: () -> Unit,
) {
    item(key = "effect:presets") { PresetsCard(session) }
    item(key = "effect:room") { RoomCard(session, onOpenRoom) }
    item(key = "effect:speed") { SpeedPitchCard(session) }
    item(key = "effect:reverb") { ReverbCard(session) }
    item(key = "effect:orbit") { OrbitCard(session) }
    item(key = "effect:bass") { BassCard(session) }
    item(key = "effect:clarity") { ClarityCard(session) }
    item(key = "effect:spatial") { SpatialCard(session) }
    item(key = "effect:loudness") { LoudnessCard(session) }
    item(key = "effect:crossfeed") { CrossfeedCard(session) }
    item(key = "effect:stem") { StemRoomCard(session) }
    item(key = "effect:rack") { StudioRackCard(session) }
    item(key = "effect:mixer") { MixerCard(session) }
    item(key = "effect:replay") { ReplayGainCard(session) }
    item(key = "effect:performance") { PerformanceCard(session) }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun PresetsCard(session: AudioEffectsSession) {
    val sound by AppSettings.sound.collectAsState()
    val preset = RemixPreset.matching(sound)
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
                            session.linked = next.sound.speed == next.sound.pitch
                        },
                        label = { Text(tr(p.label)) },
                    )
                }
            }
            Text(
                tr("A preset sets speed, pitch, reverb, bass and orbit together. The 8D and 3D presets turn the 3D room off — both move the sound around your head."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 10.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun RoomCard(session: AudioEffectsSession, onOpenRoom: () -> Unit) {
    val pb by AppSettings.playback.collectAsState()
    val engines by NerdStats.engines.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation || ui.liteMode || !LocalPreviewLive.current
    // The 3D room: a gallery card — picture, switch, and the way
    // into its own page, where the placing and shaping live.
    EffectCard(
        motion = session.motion,
        activeWhenVisible = true,
        still = still,
        title = "3D room",
        summary = if (pb.room.enabled) {
            com.opentune.i18n.Tr.f("{0} room, placed by hand — made for headphones", tr(pb.room.preset.label))
        } else {
            "The music stands in a room, heard from where you sit — made for headphones"
        },
        icon = ImageVector.vectorResource(AppIcons.SurroundSound),
        beta = true,
        checked = pb.room.enabled,
        onChecked = { v -> AppSettings.updatePlayback { it.copy(room = it.room.copy(enabled = v)) } },
        onOpen = onOpenRoom,
        preview = { frame ->
            Box(
                Modifier.fillMaxWidth()
                    .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) { onOpenRoom() },
            ) {
                RoomPreview(
                    room = pb.room,
                    time = frame.time,
                    onMove = { _, _, _ -> },
                    modifier = Modifier.fillMaxWidth().height(EffectStageHeight),
                    reducedMotion = frame.still,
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
        footer = {
            // On but stood down is stated where the switch is, with
            // the reason the plan gives — never a silent dry room.
            val report = engines
            if (pb.room.enabled && report != null && report.roomRequested && !report.roomStanding) {
                EffectNote(
                    when {
                        report.channels != 2 ->
                            "The room is on, but this stream is not stereo, so it cannot stand."
                        report.stemStanding ->
                            "The room is on, but the stem room stands instead of it."
                        report.shedLevel >= 2 ->
                            "The room is on, but the CPU watchdog paused it so the music keeps time. It returns on its own."
                        else ->
                            "The room is on, but the quality fitting stood it down to fit this phone. A higher quality lets it stand."
                    },
                )
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun SpeedPitchCard(session: AudioEffectsSession) {
    val sound by AppSettings.sound.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation || ui.liteMode || !LocalPreviewLive.current
    val linked = session.linked ?: (sound.speed == sound.pitch)
    // Speed & pitch: no switch, so the card stands open and
    // its picture always moves while seen — at Normal the
    // record turns and the wave travels at the song's own
    // rate, faster or slower exactly as the sliders say.
    EffectCard(
        motion = session.motion,
        activeWhenVisible = true,
        still = still,
        title = "Speed & pitch",
        summary = "Slower and deeper, or faster and brighter",
        icon = ImageVector.vectorResource(AppIcons.Speed),
        value = "%.2f×".format(sound.speed),
        expanded = true,
        preview = { frame ->
            SpeedPitchPreview(
                sound.speed,
                sound.pitch,
                frame.time,
                Modifier.fillMaxWidth().height(EffectStageHeight),
                reduced = frame.still,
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
                    session.linked = on
                    if (on) AppSettings.updateSound { it.copy(pitch = it.speed) }
                },
                summary = "Like a turntable: slower sounds deeper",
            )
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ReverbCard(session: AudioEffectsSession) {
    val pb by AppSettings.playback.collectAsState()
    val sound by AppSettings.sound.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation || ui.liteMode || !LocalPreviewLive.current
    // Reverb: the space the music plays in, on the room's own
    // tail engine. The switch remembers the last level chosen;
    // the amount is how much of that level is heard.
    // The chosen space's decay, measured from the engine's
    // own impulse answer off the composition path, once per
    // level: the figure under the card is the ring as
    // measured, and a level that never falls far enough to
    // measure honestly simply shows no line.
    // Measured once per level and kept in the session, and
    // never during the page's entrance: the figure waits for
    // the page to land instead of spending its first frames.
    val live = LocalPreviewLive.current
    val reverbDecay by produceState<Float?>(session.reverbDecay[sound.reverb], sound.reverb, live) {
        val level = sound.reverb
        value = session.reverbDecay[level]
        if (live && level != ReverbLevel.OFF && value == null) {
            value = withContext(Dispatchers.Default) {
                ImpulseMeasure.measureRoom(
                    RoomParams(
                        size = level.size,
                        wet = level.wet,
                        damping = level.damping,
                        decay = level.decay,
                        tail = level.tail,
                        preDelayMs = sound.reverbPreDelayMs,
                        placed = false,
                    ),
                    48_000,
                    (level.decay * 1.4f + 1f).coerceAtMost(8f),
                ).wholeSeconds
            }
            session.reverbDecay[level] = value
        }
    }
    var lastReverb by rememberSaveable {
        mutableStateOf(
            if (sound.reverb != ReverbLevel.OFF) sound.reverb.name else ReverbLevel.MEDIUM_ROOM.name,
        )
    }
    EffectCard(
        motion = session.motion,
        activeWhenVisible = true,
        still = still,
        title = "Reverb",
        summary = "The space the music plays in, from a small room to a hall",
        icon = ImageVector.vectorResource(AppIcons.Waves),
        checked = sound.reverb != ReverbLevel.OFF,
        onChecked = { on ->
            // The one that was on, wherever it was picked: a preset or another device may have changed it.
            if (!on && sound.reverb != ReverbLevel.OFF) lastReverb = sound.reverb.name
            AppSettings.updateSound {
                it.copy(reverb = if (on) ReverbLevel.valueOf(lastReverb) else ReverbLevel.OFF)
            }
        },
        preview = { frame ->
            ReverbPreview(
                sound.reverb,
                sound.reverbAmount,
                frame.time,
                Modifier.fillMaxWidth().height(EffectStageHeight),
                reduced = frame.still,
                preDelayMs = sound.reverbPreDelayMs,
            )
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
            EffectSlider(
                "Pre-delay",
                "${sound.reverbPreDelayMs.roundToInt()} ms",
                sound.reverbPreDelayMs,
                0f..100f,
            ) { v -> AppSettings.updateSound { it.copy(reverbPreDelayMs = v) } }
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
                EffectNote("The 3D room is on, and its tail is the reverb — this card shapes the space for when the room is off.", stoodDown = true)
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun OrbitCard(session: AudioEffectsSession) {
    val pb by AppSettings.playback.collectAsState()
    val sound by AppSettings.sound.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation || ui.liteMode || !LocalPreviewLive.current
    // Orbit: 8D circles flat around the head, 3D goes all the
    // way round, overhead and below. It and the room move the
    // sound around the same head, so they never play together:
    // turning one on turns the other off, in the settings
    // themselves, and the footer says so before it happens.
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
        motion = session.motion,
        // Orbit's point is anchored to the heard song position,
        // so its preview carries its own bounded loop and the
        // same settle on switch-off; the shared clock stands
        // aside for this one card.
        activeWhenVisible = false,
        still = still,
        title = "8D / 3D orbit",
        summary = "The sound circles around your head — made for headphones",
        icon = ImageVector.vectorResource(AppIcons.Headphones),
        checked = orbitOn,
        onChecked = { on ->
            if (on) {
                // What the card shows is what comes back on: the
                // remembered mode/tier can lag a change made
                // elsewhere (a preset, say), the shown ones cannot.
                applyOrbit(shownMode, shownTier)
            } else {
                // Seed the memory from what is playing now, so the
                // next switch-on returns to it, not to an older pick.
                orbitMode = shownMode
                lastOrbitTier = shownTier
                AppSettings.updateSound { it.copy(eightD = EightD.OFF, space = Space3DSpeed.OFF) }
            }
        },
        preview = { frame ->
            OrbitPreview(
                sound.eightD, sound.space,
                Modifier.fillMaxWidth().height(EffectStageHeight),
                reduced = frame.still,
                visible = frame.visible,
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
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun BassCard(session: AudioEffectsSession) {
    val sound by AppSettings.sound.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation || ui.liteMode || !LocalPreviewLive.current
    // Bass boost: the low shelf itself, lifted as far as the
    // slider says. The switch remembers the last amount.
    var lastBass by rememberSaveable {
        mutableStateOf(if (sound.bassBoost > 0) sound.bassBoost else 800)
    }
    // The options' open state is remembered, seeded from the switch:
    // dragging the slider to zero turns the switch off, and the card
    // must not fold shut under the finger mid-drag. Only the switch
    // itself folds it; a boost arriving from elsewhere opens it.
    var optionsOpen by rememberSaveable { mutableStateOf(sound.bassBoost > 0) }
    EffectCard(
        motion = session.motion,
        activeWhenVisible = sound.bassBoost > 0,
        still = still,
        title = "Bass boost",
        summary = "A firmer low end, lifted under everything else",
        icon = ImageVector.vectorResource(AppIcons.Speaker),
        checked = sound.bassBoost > 0,
        expanded = optionsOpen || sound.bassBoost > 0,
        onChecked = { on ->
            optionsOpen = on
            if (!on && sound.bassBoost > 0) lastBass = sound.bassBoost
            AppSettings.updateSound { it.copy(bassBoost = if (on) lastBass.coerceAtLeast(1) else 0) }
        },
        preview = { frame ->
            BassPreview(sound.bassBoost, frame.time, Modifier.fillMaxWidth().height(EffectStageHeight), reduced = frame.still)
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
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ClarityCard(session: AudioEffectsSession) {
    val pb by AppSettings.playback.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation || ui.liteMode || !LocalPreviewLive.current
    // Clarity: its own curve over the flat line it replaces.
    EffectCard(
        motion = session.motion,
        activeWhenVisible = pb.clarity,
        still = still,
        title = "Clarity",
        summary = "Firmer bass and clearer sound at the same loudness",
        icon = ImageVector.vectorResource(AppIcons.AutoAwesome),
        beta = true,
        checked = pb.clarity,
        onChecked = { v -> AppSettings.updatePlayback { it.copy(clarity = v) } },
        preview = { frame ->
            ClarityPreview(pb.clarity, frame.time, Modifier.fillMaxWidth().height(EffectStageHeight), reduced = frame.still)
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun SpatialCard(session: AudioEffectsSession) {
    val pb by AppSettings.playback.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation || ui.liteMode || !LocalPreviewLive.current
    // Spatial: the field opening out, and the phone's own spatial
    // audio under the same roof, in the footer — it is its own
    // switch, so it stands whether widening is on or not.
    EffectCard(
        motion = session.motion,
        activeWhenVisible = pb.spatialAudio,
        still = still,
        title = "Spatial audio",
        summary = "Widens stereo tracks for a more open sound",
        icon = ImageVector.vectorResource(AppIcons.SurroundSound),
        beta = true,
        checked = pb.spatialAudio,
        onChecked = { v -> AppSettings.updatePlayback { it.copy(spatialAudio = v) } },
        preview = { frame ->
            SpatialPreview(pb.spatialAudio, frame.time, Modifier.fillMaxWidth().height(EffectStageHeight), reduced = frame.still)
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
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun LoudnessCard(session: AudioEffectsSession) {
    val pb by AppSettings.playback.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation || ui.liteMode || !LocalPreviewLive.current
    // Loudness: every song at one steady volume. The card is
    // the one home of the three rows that stood in Audio
    // quality; its foot says what levelling is doing to the
    // song playing now, from the same report Signal Path
    // reads, so the figure is the real gain or honestly
    // absent.
    val loudnessReport by NerdStats.loudness.collectAsState()
    EffectCard(
        motion = session.motion,
        activeWhenVisible = pb.loudnessNormalization,
        still = still,
        title = "Loudness normalization",
        summary = "Keeps every song at one steady volume",
        icon = ImageVector.vectorResource(AppIcons.VolumeUp),
        checked = pb.loudnessNormalization,
        onChecked = { v -> AppSettings.updatePlayback { it.copy(loudnessNormalization = v) } },
        preview = { frame ->
            LoudnessPreview(
                pb.loudnessNormalization,
                pb.volumeLevel.offsetDb,
                if (loudnessReport?.state == LoudnessState.APPLIED) -(loudnessReport?.gainDb ?: 0f) else 0f,
                frame.time,
                Modifier.fillMaxWidth().height(EffectStageHeight),
                reduced = frame.still,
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
                enter = if (still) fadeIn(tween(0)) else expandVertically(tween(220)) + fadeIn(tween(220)),
                exit = if (still) fadeOut(tween(0)) else shrinkVertically(tween(180)) + fadeOut(tween(180)),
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
                                    LoudnessOrigin.STREAM -> "measured from an earlier play"
                                    else -> "measured"
                                }
                                "This song: ${if (gain >= 0) "+" else ""}${"%.1f".format(gain)} dB, $origin"
                            }
                            LoudnessState.WAITING -> "This song: measuring its loudness"
                            LoudnessState.MEASURING_PLAY -> "Measuring as it plays, levelled next time"
                            LoudnessState.UNAVAILABLE -> "This song: no loudness figure, playing at its own level"
                            LoudnessState.BYPASSED -> "Bit-perfect output: levelling stands aside"
                            LoudnessState.NO_EFFECT -> "This phone would not give its loudness effect; songs play at their own level"
                            LoudnessState.OFF -> "Play a song to see its levelling here"
                            null -> "Play a song to see its levelling here"
                        },
                    )
                }
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun CrossfeedCard(session: AudioEffectsSession) {
    val pb by AppSettings.playback.collectAsState()
    val sound by AppSettings.sound.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation || ui.liteMode || !LocalPreviewLive.current
    val eng = pb.engines
    fun updateEngines(change: (EngineSettings) -> EngineSettings) {
        AppSettings.updatePlayback { it.copy(engines = change(it.engines)) }
    }
    // Crossfeed: plain stereo fed the way speakers feed ears —
    // each side crosses to the far ear delayed and dulled, or
    // both channels stand at speaker angles. The room, the
    // stem room and orbit already place sound around the
    // head, so while any of them stands this card stands
    // down rather than doubling the ear cues, and its footer
    // says so.
    val crossfeedOn = eng.crossfeed != CrossfeedChoice.OFF
    val orbitOn = sound.eightD != EightD.OFF || sound.space != Space3DSpeed.OFF
    var lastCrossfeed by rememberSaveable {
        mutableStateOf(
            if (crossfeedOn) eng.crossfeed.name else CrossfeedChoice.CROSSFEED.name,
        )
    }
    EffectCard(
        motion = session.motion,
        activeWhenVisible = crossfeedOn,
        still = still,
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
        preview = { frame ->
            CrossfeedPreview(
                virtual = eng.crossfeed == CrossfeedChoice.VIRTUAL_SPEAKERS,
                amount = eng.crossfeedAmount,
                angleDeg = eng.speakerAngleDeg,
                on = crossfeedOn,
                time = frame.time,
                modifier = Modifier.fillMaxWidth().height(EffectStageHeight),
                reduced = frame.still,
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
            if (eng.crossfeed == CrossfeedChoice.VIRTUAL_SPEAKERS) {
                // Virtual speakers read only the speaker angle; cutoff
                // and feed belong to the plain crossfeed shape, so they
                // stay off this mode rather than moving nothing.
                EffectSlider(
                    "Speaker angle",
                    "${eng.speakerAngleDeg.roundToInt()}°",
                    eng.speakerAngleDeg,
                    CrossfeedParams.MIN_SPEAKER_ANGLE_DEG..CrossfeedParams.MAX_SPEAKER_ANGLE_DEG,
                ) { v -> updateEngines { it.copy(speakerAngleDeg = v) } }
            } else {
                EffectSlider(
                    "Cutoff",
                    hzLabel(eng.crossfeedCutoffHz),
                    eng.crossfeedCutoffHz,
                    CrossfeedParams.MIN_CUTOFF_HZ..CrossfeedParams.MAX_CUTOFF_HZ,
                ) { v -> updateEngines { it.copy(crossfeedCutoffHz = v) } }
                EffectSlider(
                    "Feed",
                    signedDb(eng.crossfeedFeedDb),
                    eng.crossfeedFeedDb,
                    CrossfeedParams.MIN_FEED_DB..CrossfeedParams.MAX_FEED_DB,
                ) { v -> updateEngines { it.copy(crossfeedFeedDb = v) } }
            }
        },
        footer = if (pb.room.enabled || eng.stemRoom || orbitOn) {
            {
                val standing = when {
                    pb.room.enabled -> "3D room"
                    eng.stemRoom -> "Stem room"
                    else -> "Orbit"
                }
                EffectNote("Crossfeed is stood down while $standing is active — ear cues stand down so they do not double.", stoodDown = true)
            }
        } else {
            null
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun StemRoomCard(session: AudioEffectsSession) {
    val pb by AppSettings.playback.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation || ui.liteMode || !LocalPreviewLive.current
    val eng = pb.engines
    fun updateEngines(change: (EngineSettings) -> EngineSettings) {
        AppSettings.updatePlayback { it.copy(engines = change(it.engines)) }
    }
    // Stem room: the song sorted by place — sub, voice,
    // centre and sides — each part standing in a room whose
    // walls answer. The footer keeps the promise honest:
    // sorting by where a sound sits, not separating it, and
    // a parametric head, not measured ears.
    EffectCard(
        motion = session.motion,
        activeWhenVisible = eng.stemRoom,
        still = still,
        title = "Stem room",
        summary = "The song's parts stand in a room: voice, sides and bass each in their place — made for headphones",
        icon = ImageVector.vectorResource(AppIcons.SpeakerGroup),
        beta = true,
        checked = eng.stemRoom,
        onChecked = { v -> updateEngines { it.copy(stemRoom = v) } },
        preview = { frame ->
            StemRoomPreview(
                wet = eng.stemWet,
                size = eng.stemSize,
                voiceAzimuth = eng.stemVoiceAzimuth,
                sidesAzimuth = eng.stemSidesAzimuth,
                on = eng.stemRoom,
                time = frame.time,
                modifier = Modifier.fillMaxWidth().height(EffectStageHeight),
                reduced = frame.still,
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
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun StudioRackCard(session: AudioEffectsSession) {
    val pb by AppSettings.playback.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation || ui.liteMode || !LocalPreviewLive.current
    val eng = pb.engines
    fun updateEngines(change: (EngineSettings) -> EngineSettings) {
        AppSettings.updatePlayback { it.copy(engines = change(it.engines)) }
    }
    // Studio rack: one fixed-order chain of studio units.
    // Each unit is its own switch in the footer, standing
    // whether the rack is on or not; the options hold the
    // main knob of every unit that is on, so the card never
    // shows a slider for a unit that is silent. The footer
    // folds like the settings groups fold: the first units
    // stand, the rest wait behind the general "See N more"
    // row, its count taken from the units themselves.
    var unitsOpen by rememberSaveable { mutableStateOf(false) }
    EffectCard(
        motion = session.motion,
        activeWhenVisible = eng.studioRack,
        still = still,
        title = "Studio rack",
        summary = "Studio units in one chain: gate, compressor, saturation, filter, chorus, delay and more",
        icon = ImageVector.vectorResource(AppIcons.Tune),
        beta = true,
        checked = eng.studioRack,
        onChecked = { v -> updateEngines { it.copy(studioRack = v) } },
        preview = { frame ->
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
                time = frame.time,
                modifier = Modifier.fillMaxWidth().height(EffectStageHeight),
                reduced = frame.still,
            )
        },
        options = {
            val knobUnit = eng.gate || eng.compressor || eng.transient || eng.saturation ||
                    eng.filter || eng.chorus || eng.delay || eng.stereo
            val anyUnit = knobUnit || eng.mono
            if (!anyUnit) {
                Text(
                    tr("Turn a unit on below and its main knob stands here."),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (!knobUnit) {
                // Mono is a unit with no knob: say so instead of
                // leaving the options standing empty under it.
                Text(
                    tr("Mono has no knob — it folds both sides into one."),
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
            val units: List<@Composable () -> Unit> = listOf(
                {
                    ToggleRow(
                        "Gate", eng.gate,
                        { v -> updateEngines { it.copy(gate = v) } },
                        summary = "Silence under the threshold stays silent",
                        icon = ImageVector.vectorResource(AppIcons.BlurOff),
                    )
                },
                {
                    ToggleRow(
                        "Compressor", eng.compressor,
                        { v -> updateEngines { it.copy(compressor = v) } },
                        summary = "Loud parts held, quiet parts lifted",
                        icon = ImageVector.vectorResource(AppIcons.GraphicEq),
                    )
                },
                {
                    ToggleRow(
                        "Transient", eng.transient,
                        { v -> updateEngines { it.copy(transient = v) } },
                        summary = "The attack of each note, sharpened or softened",
                        icon = ImageVector.vectorResource(AppIcons.Flare),
                    )
                },
                {
                    ToggleRow(
                        "Saturation", eng.saturation,
                        { v -> updateEngines { it.copy(saturation = v) } },
                        summary = "Warm drive that thickens as it rises",
                        icon = ImageVector.vectorResource(AppIcons.Gradient),
                    )
                },
                {
                    ToggleRow(
                        "Filter", eng.filter,
                        { v -> updateEngines { it.copy(filter = v) } },
                        summary = "Everything above the cutoff rolls away",
                        icon = ImageVector.vectorResource(AppIcons.FilterAlt),
                    )
                },
                {
                    ToggleRow(
                        "Chorus", eng.chorus,
                        { v -> updateEngines { it.copy(chorus = v) } },
                        summary = "A slow-moving copy thickens the sound",
                        icon = ImageVector.vectorResource(AppIcons.Waves),
                    )
                },
                {
                    ToggleRow(
                        "Delay", eng.delay,
                        { v -> updateEngines { it.copy(delay = v) } },
                        summary = "Echoes that answer each note",
                        icon = ImageVector.vectorResource(AppIcons.Timer),
                    )
                },
                {
                    ToggleRow(
                        "Stereo", eng.stereo,
                        { v -> updateEngines { it.copy(stereo = v) } },
                        summary = "How wide the two sides stand apart",
                        icon = ImageVector.vectorResource(AppIcons.SwapHoriz),
                    )
                },
                {
                    ToggleRow(
                        "Mono", eng.mono,
                        { v -> updateEngines { it.copy(mono = v) } },
                        summary = "Both sides folded into one",
                        icon = ImageVector.vectorResource(AppIcons.Lens),
                    )
                },
            )
            // The folded head the folded groups keep: three
            // rows stand, the rest are counted, never guessed.
            val shown = minOf(3, units.size)
            val hidden = units.size - shown
            units.take(shown).forEach { unit ->
                RowDivider()
                unit()
            }
            if (hidden > 0) {
                AnimatedVisibility(
                    visible = unitsOpen,
                    enter = if (still) fadeIn(tween(0)) else expandVertically(tween(220)) + fadeIn(tween(220)),
                    exit = if (still) fadeOut(tween(0)) else shrinkVertically(tween(180)) + fadeOut(tween(180)),
                ) {
                    Column {
                        units.drop(shown).forEach { unit ->
                            RowDivider()
                            unit()
                        }
                    }
                }
                RowDivider()
                SeeMoreRow(open = unitsOpen, hidden = hidden) { unitsOpen = !unitsOpen }
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun MixerCard(session: AudioEffectsSession) {
    val pb by AppSettings.playback.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation || ui.liteMode || !LocalPreviewLive.current
    val eng = pb.engines
    fun updateEngines(change: (EngineSettings) -> EngineSettings) {
        AppSettings.updatePlayback { it.copy(engines = change(it.engines)) }
    }
    // Mixer: the dry sound, the rack and the room as
    // parallel lanes instead of one chain, each lane's
    // level its own slider. A send whose effect is off
    // stays silent, and the footer says so before anyone
    // wonders where the lane went.
    EffectCard(
        motion = session.motion,
        activeWhenVisible = eng.mixer,
        still = still,
        title = "Mixer",
        summary = "Dry sound, studio rack and room as parallel lanes you blend",
        icon = ImageVector.vectorResource(AppIcons.Equalizer),
        beta = true,
        checked = eng.mixer,
        onChecked = { v -> updateEngines { it.copy(mixer = v) } },
        preview = { frame ->
            MixerPreview(
                dry = eng.mixerDry,
                rackSend = eng.mixerRackSend,
                roomSend = eng.mixerRoomSend,
                midSide = eng.mixerMidSide,
                on = eng.mixer,
                time = frame.time,
                modifier = Modifier.fillMaxWidth().height(EffectStageHeight),
                reduced = frame.still,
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
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ReplayGainCard(session: AudioEffectsSession) {
    val pb by AppSettings.playback.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation || ui.liteMode || !LocalPreviewLive.current
    val eng = pb.engines
    fun updateEngines(change: (EngineSettings) -> EngineSettings) {
        AppSettings.updatePlayback { it.copy(engines = change(it.engines)) }
    }
    // ReplayGain & preamp: songs that carry their own
    // loudness tag are evened by it, by track or by album,
    // with a free preamp over everything. No switch — Off
    // in the segmented choice is off — so the card stands
    // open, and its footer says plainly what an untagged
    // song does.
    EffectCard(
        motion = session.motion,
        activeWhenVisible = eng.replayGain != ReplayGainChoice.OFF,
        still = still,
        title = "ReplayGain & preamp",
        summary = "Songs carry their own loudness tag; playback evens them by it",
        icon = ImageVector.vectorResource(AppIcons.BarChart),
        beta = true,
        value = eng.replayGain.label,
        expanded = true,
        preview = { frame ->
            ReplayGainPreview(
                on = eng.replayGain != ReplayGainChoice.OFF,
                preampDb = eng.loudnessPreampDb,
                time = frame.time,
                modifier = Modifier.fillMaxWidth().height(EffectStageHeight),
                reduced = frame.still,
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
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun PerformanceCard(session: AudioEffectsSession) {
    val pb by AppSettings.playback.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val still = ui.reduceAnimation || ui.liteMode || !LocalPreviewLive.current
    val eng = pb.engines
    fun updateEngines(change: (EngineSettings) -> EngineSettings) {
        AppSettings.updatePlayback { it.copy(engines = change(it.engines)) }
    }
    // Effects performance: how much of the phone the
    // effects may spend. Quality is a choice, not a
    // switch, so the card stands open; the watchdog in
    // the footer is the promise behind it — on a weak
    // phone the quality steps down, the music never
    // stutters.
    EffectCard(
        motion = session.motion,
        activeWhenVisible = eng.quality == EffectsQuality.AUTO || eng.watchdog,
        still = still,
        title = "Effects performance",
        summary = "How much of the phone the effects may spend",
        icon = ImageVector.vectorResource(AppIcons.Memory),
        beta = true,
        value = eng.quality.label,
        expanded = true,
        preview = { frame ->
            PerformancePreview(
                quality = eng.quality,
                watchdog = eng.watchdog,
                time = frame.time,
                modifier = Modifier.fillMaxWidth().height(EffectStageHeight),
                reduced = frame.still,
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
            drawCircle(primary.copy(alpha = 0.7f * inside), (5f + 2f * PreviewSong.punch.floatValue).dp.toPx(), Offset(head.x - r * 0.45f, head.y))
            drawCircle(tertiary.copy(alpha = 0.7f * inside), (5f + 2f * PreviewSong.punch.floatValue).dp.toPx(), Offset(head.x + r * 0.45f, head.y))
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
            drawCircle(primary.copy(alpha = 0.8f * cross), (5f + 2f * PreviewSong.punch.floatValue).dp.toPx(), Offset(earL.x - 10.dp.toPx(), earL.y))
            drawCircle(tertiary.copy(alpha = 0.8f * cross), (5f + 2f * PreviewSong.punch.floatValue).dp.toPx(), Offset(earR.x + 10.dp.toPx(), earR.y))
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
 * One effect card: its picture on the stage, its name and switch
 * under it, its options folded away while it is off, and its
 * footer standing full width at its foot. The stage owns the
 * card's visibility, so a card scrolling into view recomposes
 * its picture alone — never the page, never its neighbours.
 */
@Composable
private fun EffectCard(
    motion: PreviewMotion,
    activeWhenVisible: Boolean,
    still: Boolean,
    title: String,
    summary: String,
    icon: ImageVector,
    beta: Boolean = false,
    checked: Boolean? = null,
    onChecked: ((Boolean) -> Unit)? = null,
    value: String? = null,
    onOpen: (() -> Unit)? = null,
    expanded: Boolean = checked == true,
    preview: @Composable (PreviewFrame) -> Unit,
    options: (@Composable () -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
) {
    GroupCard(Modifier.padding(top = 12.dp)) {
        EffectStage(motion, activeWhenVisible, still, PreviewKinds.forCard(title), onOpen, preview)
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
                enter = if (still) fadeIn(tween(0)) else expandVertically(tween(220)) + fadeIn(tween(220)),
                exit = if (still) fadeOut(tween(0)) else shrinkVertically(tween(180)) + fadeOut(tween(180)),
            ) {
                Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 16.dp)) {
                    options()
                }
            }
        }
        footer?.invoke()
    }
}

/** What a picture is handed: its place in the shared time, whether its stage is seen, and whether it stands still. */
private class PreviewFrame(
    val time: State<Float>,
    val visible: Boolean,
    val still: Boolean,
)

/**
 * The stage a picture stands on, inside the card's own padding
 * on every side, like every other row the card holds — GroupCard
 * brings no vertical padding of its own, so the stage must bring
 * its top inset itself or it sticks to the card's top edge. It
 * starts unseen: the picture subscribes to the clock only once
 * the stage is truly in the window, and stands as a still first
 * frame until the page has landed.
 */
@Composable
private fun EffectStage(
    motion: PreviewMotion,
    activeWhenVisible: Boolean,
    still: Boolean,
    kind: PreviewKind,
    onOpen: (() -> Unit)?,
    preview: @Composable (PreviewFrame) -> Unit,
) {
    var visible by remember { mutableStateOf(false) }
    val time = motion.rememberTime(activeWhenVisible, visible, still, kind)
    Box(
        Modifier
            .fillMaxWidth()
            .padding(EffectStageInset)
            .clip(AppShapes.large)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier)
            .trackEffectVisible { visible = it },
    ) {
        preview(PreviewFrame(time, visible, still))
    }
}

/** A quiet line at a card's foot: what another effect means for this one. */
@Composable
private fun EffectNote(text: String, stoodDown: Boolean = false) {
    RowDivider()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 14.dp),
    ) {
        if (stoodDown) {
            Icon(
                ImageVector.vectorResource(AppIcons.Info),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.size(16.dp).padding(end = 6.dp),
            )
        }
        Text(
            tr(text),
            style = MaterialTheme.typography.bodySmall,
            color = if (stoodDown) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f, fill = false),
        )
    }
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
    var stageVisible by mutableStateOf(false)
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
 * its top corners melting to square while its bottom corners
 * keep their full radius, and its height settling to a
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
    val still = ui.reduceAnimation || ui.liteMode || !LocalPreviewLive.current
    val room = pb.room
    val motion = rememberPreviewMotion(still)
    val roomTime = motion.rememberTime(room.enabled, session.stageVisible, still, PreviewKind.SETTING_DRIVEN)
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
        // Only the top corners melt, into the screen's top as
        // the card sticks; the bottom corners keep the resting
        // radius at every collapse value, so the stuck band
        // still ends in the card's own rounded foot.
        Box(
            Modifier.fillMaxWidth()
                .padding(top = innerTop, start = innerSide, end = innerSide)
                .clip(
                    RoundedCornerShape(
                        topStart = pictureCorner * (1f - collapse),
                        topEnd = pictureCorner * (1f - collapse),
                        bottomStart = pictureCorner,
                        bottomEnd = pictureCorner,
                    ),
                ).background(MaterialTheme.colorScheme.surfaceContainerHigh),
        ) {
            RoomPreview(
                room = room,
                time = roomTime,
                onMove = { source, x, y -> move(source, x, y) },
                onHeight = { source, height -> lift(source, height) },
                modifier = Modifier.fillMaxWidth().height(stageHeight),
                reducedMotion = still,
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
                summary = if (room.enabled) {
                    com.opentune.i18n.Tr.f("{0} room is playing", tr(room.preset.label))
                } else {
                    "Off — the room keeps its placing"
                },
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
                    com.opentune.i18n.Tr.f("The music stands {0} m from you", room.distance.oneDecimal()),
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
    val haptics = rememberHaptics()
    val mid = (range.start + range.endInclusive) / 2f
    val current by rememberUpdatedState(onChange)
    val lastValue = remember { mutableStateOf(value) }

    val handleChange: (Float) -> Unit = { newValue ->
        val span = range.endInclusive - range.start
        val snappedValue = if (span > 0f && kotlin.math.abs(newValue - mid) < span * 0.02f) mid else newValue
        current(snappedValue)
    }

    LaunchedEffect(value) {
        if (value != lastValue.value) {
            val span = range.endInclusive - range.start
            val isMid = span > 0f && kotlin.math.abs(at - mid) < span * 0.025f
            if (isMid || at == range.start || at == range.endInclusive) {
                haptics.cue(com.opentune.ui.components.Haptics.Cue.CLICK)
            } else {
                haptics.cue(com.opentune.ui.components.Haptics.Cue.SOFT)
            }
            lastValue.value = value
        }
    }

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
            Slider(value = at, onValueChange = handleChange, valueRange = range)
        }
    } else {
        Slider(value = at, onValueChange = handleChange, valueRange = range)
    }
}

private fun Float.oneDecimal(): String =
    ((this * 10).roundToInt() / 10f).toString()
