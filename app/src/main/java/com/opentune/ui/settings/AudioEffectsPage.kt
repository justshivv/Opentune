package com.opentune.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.opentune.data.settings.RemixPreset
import com.opentune.data.settings.RoomPreset
import com.opentune.data.settings.RoomWalls
import com.opentune.ui.components.AppSwitch
import com.opentune.ui.components.BetaTag
import com.opentune.ui.components.ChoiceSheet
import com.opentune.ui.components.GroupCard
import com.opentune.ui.components.GroupLabel
import com.opentune.ui.components.PillSegmented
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
    val roomTime = rememberEffectClock(room.enabled && session.stageVisible && !reduced)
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
                RoomSlider(
                    "Left to right",
                    when {
                        x < -0.05f -> "${(-x * 2).oneDecimal()} m left"
                        x > 0.05f -> "${(x * 2).oneDecimal()} m right"
                        else -> "Middle"
                    },
                    x, -1f..1f, physical = true,
                ) { v -> move(placingMusic, v, y) }
                RoomSlider(
                    "Back to front",
                    when {
                        y < -0.05f -> "${(-y * 2).oneDecimal()} m to the back"
                        y > 0.05f -> "${(y * 2).oneDecimal()} m to the front"
                        else -> "Middle"
                    },
                    y, -1f..1f, physical = true,
                ) { v -> move(placingMusic, x, v) }
                RoomSlider(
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
                RoomSlider(
                    "Room size",
                    "${(room.heardSize * 4).oneDecimal()} m across",
                    room.sizeScale, 0.6f..1.6f,
                ) { v -> update { it.copy(sizeScale = v) } }
                RoomSlider(
                    "Room sound",
                    "${(room.amount * 100).roundToInt()}%",
                    room.amount, 0f..1f,
                ) { v -> update { it.copy(amount = v) } }
            }
        }

        GroupCard(Modifier.padding(top = 12.dp)) {
            Row(
                Modifier.fillMaxWidth().clickable {
                    update {
                        it.copy(
                            sourceX = 0f, sourceY = 0.45f,
                            listenerX = 0f, listenerY = -0.2f,
                            sourceHeight = 0.42f, listenerHeight = 0.39f,
                            walls = RoomWalls.WOOD, sizeScale = 1f, amount = 1f,
                        )
                    }
                }.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    ImageVector.vectorResource(AppIcons.RestartAlt), null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(26.dp),
                )
                Spacer(Modifier.width(26.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        tr("Reset the room"),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        tr("Placing and height, walls, size and room sound back as designed; the room itself stays chosen"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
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
private fun RoomSlider(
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
