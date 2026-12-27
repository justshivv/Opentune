package com.opentune.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opentune.data.settings.AUTOMIX_LENGTHS
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.AutomixPerformance
import com.opentune.data.settings.TRANSPORT_FADE_MAX_MS
import com.opentune.data.settings.TRANSPORT_FADE_MIN_MS
import com.opentune.data.settings.TempoMatch
import com.opentune.ui.components.BetaTag
import com.opentune.ui.components.ChoiceSheet
import com.opentune.ui.components.GroupCard
import com.opentune.ui.components.GroupLabel
import com.opentune.ui.components.NavRow
import com.opentune.ui.components.PillSegmented
import com.opentune.ui.components.RowDivider
import com.opentune.ui.components.SettingRow
import com.opentune.ui.components.ToggleRow
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.AppShapes
import com.opentune.ui.theme.Text
import com.opentune.ui.theme.tr
import kotlin.math.roundToInt

/** How one song becomes the next, as the page's cards offer it. */
private enum class BlendMode { OFF, CROSSFADE, AUTOMIX }

/**
 * Audio Lab's Transition page: how one song becomes the next.
 *
 * A Gapless switch stands first — songs back to back, exactly as
 * recorded. Under it the two blends stand as cards, each with a
 * live picture of what it does: the picked card opens wide under
 * the other and its options live inside it, the unpicked one
 * waits small above. Only one blend ever runs; picking a card is
 * the whole choice, and Gapless is how both are let go.
 *
 * Below the cards, keeping albums gapless, then the pause, play
 * and skip fade with its own picture and length, and skipping
 * silence — everything between songs in one home.
 *
 * Pictures share the one preview clock: they move only while
 * their card is picked and on screen, stand as still first
 * frames until the page has landed, and hold still under
 * Reduce animation and Lite mode.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TransitionContent() {
    val pb by AppSettings.playback.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val reduced = ui.reduceAnimation
    // The pictures stand still until the page has landed, and
    // under Lite mode as under Reduce animation; the page's own
    // folds keep the reduced-motion rule alone.
    val still = reduced || ui.liteMode || !LocalPreviewLive.current
    val motion = rememberPreviewMotion(still)
    var performanceOpen by remember { mutableStateOf(false) }

    val mode = when {
        pb.automix -> BlendMode.AUTOMIX
        pb.crossfadeSeconds > 0 -> BlendMode.CROSSFADE
        else -> BlendMode.OFF
    }

    fun select(next: BlendMode) {
        AppSettings.updatePlayback {
            when (next) {
                BlendMode.OFF -> it.copy(automix = false, crossfadeSeconds = 0)
                // A first pick lands on a plain five-second blend;
                // a length already chosen is kept as it was.
                BlendMode.CROSSFADE -> it.copy(
                    automix = false,
                    crossfadeSeconds = if (it.crossfadeSeconds > 0) it.crossfadeSeconds else 5,
                )
                BlendMode.AUTOMIX -> it.copy(automix = true)
            }
        }
    }

    Column {
        GroupLabel("Between songs")
        GroupCard {
            ToggleRow(
                "Gapless",
                mode == BlendMode.OFF,
                { on -> select(if (on) BlendMode.OFF else BlendMode.CROSSFADE) },
                summary = if (mode == BlendMode.OFF) {
                    "Songs play back to back, exactly as recorded"
                } else {
                    "Off: each song blends into the next, as picked below"
                },
                icon = ImageVector.vectorResource(AppIcons.Animation),
            )
        }
        Spacer(Modifier.height(12.dp))
        BlendModeGrid(mode, still) { cardMode, opened ->
            val selected = cardMode == mode
            when (cardMode) {
                BlendMode.CROSSFADE -> BlendCard(
                    title = "Crossfade",
                    selected = selected,
                    opened = opened,
                    onSelect = { select(BlendMode.CROSSFADE) },
                    picture = {
                        TransitionPreview(
                            motion = motion,
                            automix = false,
                            reduced = still,
                            overlap = 0.08f + 0.42f * (pb.crossfadeSeconds.coerceIn(1, 12) - 1) / 11f,
                            active = selected,
                        )
                    },
                ) {
                    SettingRow(
                        "Blend length",
                        summary = com.opentune.i18n.Tr.f(
                            "Blend each song into the next over {0} s",
                            pb.crossfadeSeconds.coerceIn(1, 12),
                        ),
                        icon = ImageVector.vectorResource(AppIcons.Timer),
                        below = {
                            Slider(
                                value = pb.crossfadeSeconds.coerceIn(1, 12).toFloat(),
                                onValueChange = { v ->
                                    AppSettings.updatePlayback { it.copy(crossfadeSeconds = v.roundToInt()) }
                                },
                                valueRange = 1f..12f,
                                steps = 10,
                            )
                        },
                    )
                }
                else -> BlendCard(
                    title = "Automix",
                    selected = selected,
                    opened = opened,
                    beta = true,
                    onSelect = { select(BlendMode.AUTOMIX) },
                    picture = {
                        TransitionPreview(
                            motion = motion,
                            automix = true,
                            reduced = still,
                            overlap = 0.42f,
                            active = selected,
                        )
                    },
                ) {
                    SettingRow(
                        "Automix length",
                        summary = if (pb.automixSeconds == 0) {
                            "Auto: each blend lasts as long as suits the two songs"
                        } else {
                            com.opentune.i18n.Tr.f("Each blend lasts about {0} s, kept to whole bars", pb.automixSeconds)
                        },
                        icon = ImageVector.vectorResource(AppIcons.Timer),
                        below = {
                            PillSegmented(
                                AUTOMIX_LENGTHS, pb.automixSeconds,
                                { if (it == 0) "Auto" else com.opentune.i18n.Tr.f("{0} s", it) },
                                { v -> AppSettings.updatePlayback { it.copy(automixSeconds = v) } },
                            )
                        },
                    )
                    RowDivider()
                    SettingRow(
                        "Tempo match",
                        summary = pb.tempoMatch.summary,
                        icon = ImageVector.vectorResource(AppIcons.Speed),
                        below = {
                            PillSegmented(
                                TempoMatch.entries, pb.tempoMatch, { it.label },
                                { v -> AppSettings.updatePlayback { it.copy(tempoMatch = v) } },
                            )
                        },
                    )
                    RowDivider()
                    ToggleRow(
                        "Always mix",
                        pb.automixAlwaysMix,
                        { v -> AppSettings.updatePlayback { it.copy(automixAlwaysMix = v) } },
                        summary = if (pb.automixAlwaysMix) {
                            "Blends in full even when the keys clash or the beat isn't clear"
                        } else {
                            "Off: where Automix is unsure of the songs, it keeps the blend short"
                        },
                        icon = ImageVector.vectorResource(AppIcons.AutoAwesome),
                    )
                    RowDivider()
                    NavRow(
                        "Automix performance",
                        { performanceOpen = true },
                        summary = pb.automixPerformance.summary,
                        icon = ImageVector.vectorResource(AppIcons.Speed),
                        value = pb.automixPerformance.label,
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = mode != BlendMode.OFF,
            enter = if (reduced) fadeIn(tween(0)) else expandVertically(tween(220)) + fadeIn(tween(220)),
            exit = if (reduced) fadeOut(tween(0)) else shrinkVertically(tween(180)) + fadeOut(tween(180)),
        ) {
            Column {
                Spacer(Modifier.height(12.dp))
                GroupCard {
                    ToggleRow(
                        "Keep albums gapless",
                        pb.gaplessAlbums,
                        { v -> AppSettings.updatePlayback { it.copy(gaplessAlbums = v) } },
                        summary = if (pb.gaplessAlbums) {
                            "An album played in its order runs on as recorded, never blended"
                        } else {
                            "Off: songs from one album blend like any others"
                        },
                        icon = ImageVector.vectorResource(AppIcons.Album),
                    )
                }
            }
        }

        GroupLabel("Pause, play and skip")
        GroupCard {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = EffectStageInset)
                    .padding(top = EffectStageInset)
                    .height(EffectStageHeight)
                    .clip(AppShapes.large)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                FadeCurvePreview(
                    motion = motion,
                    enabled = pb.transportFade,
                    reduced = still,
                    fraction = (pb.transportFadeMs.coerceIn(TRANSPORT_FADE_MIN_MS, TRANSPORT_FADE_MAX_MS) -
                            TRANSPORT_FADE_MIN_MS).toFloat() / (TRANSPORT_FADE_MAX_MS - TRANSPORT_FADE_MIN_MS),
                )
            }
            Spacer(Modifier.height(10.dp))
            ToggleRow(
                "Fade on pause and skip",
                pb.transportFade,
                { v -> AppSettings.updatePlayback { it.copy(transportFade = v) } },
                summary = when {
                    !pb.transportFade -> "Off: pause, play and skips act at once"
                    mode != BlendMode.OFF -> "Pause and play ease out and in; a skip blends into the next song"
                    else -> "Pause, play and skips ease the sound out and in"
                },
                icon = ImageVector.vectorResource(AppIcons.VolumeUp),
            )
            AnimatedVisibility(
                visible = pb.transportFade,
                enter = if (reduced) fadeIn(tween(0)) else expandVertically(tween(220)) + fadeIn(tween(220)),
                exit = if (reduced) fadeOut(tween(0)) else shrinkVertically(tween(180)) + fadeOut(tween(180)),
            ) {
                Column {
                    RowDivider()
                    val ms = pb.transportFadeMs.coerceIn(TRANSPORT_FADE_MIN_MS, TRANSPORT_FADE_MAX_MS)
                    SettingRow(
                        "Fade length",
                        summary = com.opentune.i18n.Tr.f("Each fade lasts {0} s", "%.1f".format(ms / 1000f)),
                        icon = ImageVector.vectorResource(AppIcons.Timer),
                        below = {
                            Column {
                                Slider(
                                    value = ms.toFloat(),
                                    onValueChange = { v ->
                                        AppSettings.updatePlayback { it.copy(transportFadeMs = (v / 100f).roundToInt() * 100) }
                                    },
                                    valueRange = TRANSPORT_FADE_MIN_MS.toFloat()..TRANSPORT_FADE_MAX_MS.toFloat(),
                                    // 0.1 s steps.
                                    steps = (TRANSPORT_FADE_MAX_MS - TRANSPORT_FADE_MIN_MS) / 100 - 1,
                                )
                                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp)) {
                                    Text(
                                        com.opentune.i18n.Tr.f("{0} s", "%.1f".format(TRANSPORT_FADE_MIN_MS / 1000f)),
                                        modifier = Modifier.weight(1f),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontSize = 11.sp,
                                    )
                                    Text(
                                        com.opentune.i18n.Tr.f("{0} s", "%.1f".format(TRANSPORT_FADE_MAX_MS / 1000f)),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontSize = 11.sp,
                                    )
                                }
                            }
                        },
                    )
                }
            }
            RowDivider()
            ToggleRow(
                "Skip silence",
                pb.skipSilence,
                { v -> AppSettings.updatePlayback { it.copy(skipSilence = v) } },
                summary = "Trims silent gaps of a second or more",
                icon = ImageVector.vectorResource(AppIcons.SpaceBar),
            )
        }
        Spacer(Modifier.height(24.dp))
    }

    if (performanceOpen) {
        ChoiceSheet(
            title = "Automix performance",
            options = AutomixPerformance.entries,
            selected = pb.automixPerformance,
            label = { "${it.label} · ${it.summary}" },
            onSelect = { v -> AppSettings.updatePlayback { it.copy(automixPerformance = v) } },
            onDismiss = { performanceOpen = false },
        )
    }
}

private val CARD_GAP = 10.dp
private val SMALL_CARD_HEIGHT = 136.dp
private val MIN_STAGE_HEIGHT = 48.dp

/**
 * The two blend cards in one animated grid: the picked card
 * opens wide on the row below, the other waits at half width
 * above; with neither picked both wait side by side. Cards
 * travel on springs as one piece — the opening card passes over
 * the closing one — and stand still under Reduce animation.
 *
 * What stands under the cards goes straight to its new place:
 * the grid's height takes in what one card gives up as the other
 * grows, where the lower edge of the two would dip and come back.
 */
@Composable
private fun BlendModeGrid(
    selected: BlendMode,
    reduced: Boolean,
    card: @Composable (mode: BlendMode, opened: State<Float>) -> Unit,
) {
    val modes = listOf(BlendMode.CROSSFADE, BlendMode.AUTOMIX)
    val spec = if (reduced) tween<Float>(0) else spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 260f)
    // Run out to less than a pixel: by default it stops a hundredth short, a jump of some 9 dp at an open card's height.
    val rest = 0.0005f
    val motions = modes.mapIndexed { index, mode ->
        val wide = mode == selected
        val waiting = selected == BlendMode.OFF
        CardMotion(
            x = animateFloatAsState(
                when {
                    wide -> 0f
                    waiting -> index * 0.5f
                    else -> 0f
                },
                spec, rest, label = "cardX",
            ),
            width = animateFloatAsState(if (wide) 1f else 0.5f, spec, rest, label = "cardWidth"),
            row = animateFloatAsState(if (wide) 1f else 0f, spec, rest, label = "cardRow"),
            opened = animateFloatAsState(if (wide) 1f else 0f, spec, rest, label = "cardOpen"),
        )
    }
    Layout(
        content = { modes.forEachIndexed { i, mode -> card(mode, motions[i].opened) } },
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
    ) { measurables, constraints ->
        val total = constraints.maxWidth
        val gap = CARD_GAP.roundToPx()
        val rowStep = (SMALL_CARD_HEIGHT + CARD_GAP).toPx()
        val placeables = measurables.mapIndexed { i, measurable ->
            val width = (motions[i].width.value * (total + gap) - gap).roundToInt().coerceIn(1, total)
            // The card is the least width; the most is what it opens to, which its options are laid out at.
            measurable.measure(Constraints(minWidth = width, maxWidth = total))
        }
        val tops = motions.map { (it.row.value * rowStep).roundToInt() }
        val closed = placeables.map { it[ClosedHeight] }
        val grown = placeables.indices.sumOf { placeables[it].height - closed[it] }
        val height = maxOf(
            placeables.indices.maxOf { tops[it] + placeables[it].height },
            closed.max() + tops.sum().coerceAtMost(rowStep.roundToInt()) + grown,
        )
        layout(total, height) {
            placeables.forEachIndexed { i, placeable ->
                placeable.place(
                    (motions[i].x.value * (total + gap)).roundToInt(),
                    tops[i],
                    zIndex = if (modes[i] == selected) 1f else 0f,
                )
            }
        }
    }
}

/** How tall a blend's card is while it waits, for [BlendModeGrid]. */
private val ClosedHeight = HorizontalAlignmentLine(::maxOf)

private class CardMotion(
    val x: State<Float>,
    val width: State<Float>,
    val row: State<Float>,
    val opened: State<Float>,
)

/**
 * One blend: its name, its live picture, and its options under
 * the picture while it is the picked one. Small, the picture
 * fills what the card has left; open, it grows into the big
 * stage every effect picture stands on.
 *
 * The options are laid out once, at the width the card opens to
 * (its most), and the card uncovers them as it grows. At the
 * width of the moment their text broke anew on every frame and
 * the page below jumped. They are made ready once the page has
 * landed, so the tap itself has nothing to build.
 */
@Composable
private fun BlendCard(
    title: String,
    selected: Boolean,
    opened: State<Float>,
    beta: Boolean = false,
    onSelect: () -> Unit,
    picture: @Composable () -> Unit,
    options: @Composable ColumnScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val ready = LocalPreviewLive.current
    Layout(
        contents = listOf(
            { BlendCardHeader(title, beta, selected, opened) },
            {
                Box(
                    Modifier
                        .fillMaxSize()
                        .clip(AppShapes.large)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                ) { picture() }
            },
            {
                if (selected || ready) Column(
                    // Not there for TalkBack until the card is picked.
                    (if (selected) Modifier else Modifier.clearAndSetSemantics {})
                        .graphicsLayer { alpha = opened.value.coerceIn(0f, 1f) },
                    content = options,
                )
            },
        ),
        modifier = Modifier
            .clip(AppShapes.extraLarge)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .selectable(
                selected = selected,
                interactionSource = interaction,
                indication = null,
                // The selected card stays enabled: a disabled radio
                // reads as unavailable to TalkBack. Tapping it is
                // simply a no-op — it is already the choice.
                role = Role.RadioButton,
                onClick = { if (!selected) onSelect() },
            ),
    ) { (header, stage, extras), constraints ->
        val pad = EffectStageInset.roundToPx()
        val space = 10.dp.roundToPx()
        val width = constraints.minWidth
        val openWidth = constraints.maxWidth
        val inner = (width - pad * 2).coerceAtLeast(0)
        val headerPlaceable = header.first().measure(Constraints(maxWidth = inner))
        val smallStage = (SMALL_CARD_HEIGHT.roundToPx() - pad * 2 - headerPlaceable.height - space)
            .coerceAtLeast(MIN_STAGE_HEIGHT.roundToPx())
        val open = opened.value.coerceIn(0f, 1f)
        val stageHeight = (smallStage + (EffectStageHeight.roundToPx() - smallStage) * open)
            .roundToInt().coerceAtLeast(1)
        val stagePlaceable = stage.first().measure(Constraints.fixed(inner, stageHeight))
        val extrasPlaceable = extras.firstOrNull()?.measure(Constraints(maxWidth = openWidth))
        val stageTop = pad + headerPlaceable.height + space
        val extrasShown = ((extrasPlaceable?.height ?: 0) * open).roundToInt()
        val height = stageTop + stageHeight + extrasShown + pad
        layout(width, height, mapOf(ClosedHeight to stageTop + smallStage + pad)) {
            headerPlaceable.place(pad, pad)
            stagePlaceable.place(pad, stageTop)
            // From the side reading starts on. Closed, they aren't placed at all: nothing to draw or touch.
            if (open > 0f) extrasPlaceable?.place(
                if (layoutDirection == LayoutDirection.Rtl) width - openWidth else 0,
                stageTop + stageHeight,
            )
        }
    }
}

/** The blend's name, with "selected" fading in at the other end as the card opens. */
@Composable
private fun BlendCardHeader(title: String, beta: Boolean, selected: Boolean, opened: State<Float>) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        Row(
            Modifier.align(Alignment.CenterStart),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = tr(title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (beta) BetaTag(Modifier.padding(start = 8.dp))
        }
        Text(
            text = tr("Selected").uppercase(),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                // Faded to nothing is not gone: while unselected the
                // word leaves the semantics tree too, or TalkBack
                // reads "Selected" on every card. The radio itself
                // already announces the chosen one.
                .then(if (selected) Modifier else Modifier.clearAndSetSemantics {})
                .graphicsLayer { alpha = opened.value.coerceIn(0f, 1f) },
        )
    }
}
