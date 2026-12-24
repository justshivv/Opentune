package com.opentune.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opentune.data.discord.DiscordCard
import com.opentune.data.discord.DiscordRpc
import com.opentune.ui.components.ChoiceSheet
import com.opentune.ui.components.GroupCard
import com.opentune.ui.components.GroupLabel
import com.opentune.ui.components.NavRow
import com.opentune.ui.components.ResetRow
import com.opentune.ui.components.RowDivider
import com.opentune.ui.components.ToggleRow
import com.opentune.ui.theme.AppIcons
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.Text

/**
 * The Discord card, designed by its owner: a live example drawn the way
 * Discord draws it, over the words and switches that shape it. The app's
 * mark on the cover's corner is part of the example and of every card;
 * nothing here can take it off.
 *
 * The labelled example at rest, as search shows it. On the card's
 * own page the label is a scrolling row of the page's list and
 * only the example card itself sticks over its controls, melting
 * the way the 3D room's inner card melts as it sticks.
 */
@Composable
internal fun DiscordCardPreview() {
    Column {
        GroupLabel("Live preview")
        DiscordCardExample(0f)
    }
}

/**
 * The example card's own background, in Discord's dress. Fully
 * stuck, the card itself reaches the top of the screen and
 * this background runs behind the transparent status bar,
 * covering it to exactly the card's extent — the same way
 * the 3D room's inner card covers it. Nothing paints the
 * status bar itself.
 */
@Composable
internal fun discordCardBackground(): Color =
    if (MaterialTheme.colorScheme.background.luminance() > 0.5f) Color(0xFFF2F3F5) else Color(0xFF2B2D31)

/**
 * The live example card itself, without its label. [collapse]
 * is the page scroll's own progress, 0 at rest and 1 fully
 * stuck, and the card wears the whole melt itself — there is
 * no container around it to stick or shrink in its place:
 * its side margins melt 16dp to the screen's edges, its top
 * and bottom margins melt 12dp to nothing, and its top
 * corners melt 16dp to square while its bottom corners
 * keep their full 16dp radius, so fully stuck it is a band
 * edge to edge reaching the top of the screen, its
 * background running behind the transparent status bar,
 * still rounded where it meets the page below.
 * Inside, nothing folds away or is cut: the heading, cover,
 * words, progress bar and buttons all stay and adapt to the
 * smaller height, each size read off that one value — no
 * timer, no loop, and at rest every size is the old card's.
 */
@Composable
internal fun DiscordCardExample(collapse: Float) {
    val card by DiscordRpc.card.collectAsState()
    val light = MaterialTheme.colorScheme.background.luminance() > 0.5f
    val cardBg = discordCardBackground()
    val cardText = if (light) Color(0xFF060607) else Color.White
    val cardSub = if (light) Color(0xFF4E5058) else Color(0xFFB5BAC1)
    val cardBtn = if (light) Color(0xFFE3E5E8) else Color(0xFF4E5058)
    val live by DiscordRpc.now.collectAsState()
    // The example's clock is anchored, never accumulated: each new
    // position the player reports (a seek, a rate change, a pause)
    // re-anchors position and moment together, and the shown spot
    // is derived from that anchor at the current rate. An
    // accumulated tick kept adding on top of a seeked position,
    // counting the jump twice.
    val rate by rememberUpdatedState(live?.rate ?: 1f)
    val anchorAt = remember(live?.videoId, live?.playing, live?.positionMs) {
        System.nanoTime() / 1_000_000
    }
    var nowMs by remember { mutableLongStateOf(anchorAt) }
    androidx.compose.runtime.LaunchedEffect(live?.videoId, live?.playing, live?.positionMs) {
        nowMs = anchorAt
        while (live?.playing == true) {
            kotlinx.coroutines.delay(500)
            nowMs = System.nanoTime() / 1_000_000
        }
    }
    val shownPosition = live?.let {
        if (it.playing) {
            it.positionMs + ((nowMs - anchorAt).coerceAtLeast(0L) * rate).toLong()
        } else {
            it.positionMs
        }
    }
    val sample = (live?.let { it.copy(positionMs = (shownPosition ?: it.positionMs).coerceAtMost(if (it.durationMs > 0) it.durationMs else Long.MAX_VALUE)) }) ?: DiscordRpc.NowPlaying(
        videoId = "", title = "Tell Me Something I Don't Know", artist = "aerluc",
        album = "Single", artworkUrl = "https://i.ytimg.com/vi/4xnka1XfWOk/hqdefault.jpg", durationMs = 140_000, positionMs = 28_000,
        rate = 1f, playing = true, quality = "127 kbps · 48 kHz",
    )
    // The card's own margins and corners are the melt: at rest
    // the card sits in the page as it always did; stuck, its
    // top margin has melted to nothing, so the card itself
    // reaches the top of the screen and its background runs
    // behind the transparent status bar, covering it to
    // exactly the card's extent — the 3D room's inner card
    // does the same, and nothing paints the bar itself. The
    // card's words take the status bar's inset INSIDE the
    // card, in step with the same collapse — none at rest,
    // the whole of it fully stuck. The inset is itself the
    // separation below the bar, so the card's own top
    // padding melts all the way to nothing as it sticks
    // instead of stacking its compact 10dp on top of the
    // inset: that double count is what left the heading
    // sitting far below the bar while the buttons kept
    // only their 10dp above the card's bottom edge. The
    // heading's own line leading is the last of the gap,
    // eased back by its offset below, so the words settle
    // the same distance under the bar as the buttons stand
    // above the bottom. One continuous value, so the words
    // never jump and never sit behind the bar's own icons.
    val statusTopInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() * collapse
    Column(
        Modifier.fillMaxWidth().padding(
            start = (16f - 16f * collapse).dp, end = (16f - 16f * collapse).dp,
            top = (12f - 12f * collapse).dp,
            bottom = (12f - 12f * collapse).dp,
        ),
    ) {
        Column(
            Modifier.fillMaxWidth().clip(
                RoundedCornerShape(
                    topStart = (16f - 16f * collapse).dp,
                    topEnd = (16f - 16f * collapse).dp,
                    bottomEnd = 16.dp,
                    bottomStart = 16.dp,
                ),
            )
                .background(cardBg)
                .padding(
                    start = 16.dp, end = 16.dp,
                    top = (16f - 16f * collapse).dp + statusTopInset,
                    bottom = (16f - 6f * collapse).dp,
                ),
        ) {
            Text(
                "Listening to " + card.fill(card.heading, sample),
                color = cardSub, fontSize = (15f - 2f * collapse).sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                // The line's own leading rides above the glyphs;
                // easing it back as the card sticks is what
                // makes the visible gap under the bar match
                // the buttons' gap above the bottom edge.
                modifier = Modifier.offset(y = (-3f * collapse).dp),
            )
            Spacer(Modifier.height((12f - 5f * collapse).dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box {
                    com.opentune.ui.components.Artwork(
                        sample.artworkUrl, Modifier.size((64f - 20f * collapse).dp),
                        RoundedCornerShape((8f - 2f * collapse).dp),
                    )
                    // The app's mark, badged on the corner. Always.
                    com.opentune.ui.components.Artwork(
                        "https://raw.githubusercontent.com/justshivv/Opentune/main/site/icon-512.png",
                        Modifier.align(Alignment.BottomEnd)
                            .offset(x = (4f - collapse).dp, y = (4f - collapse).dp).size((26f - 8f * collapse).dp), CircleShape,
                    )
                }
                Column(Modifier.padding(start = (12f - 2f * collapse).dp)) {
                    Text(
                        card.fill(card.details, sample),
                        color = cardText, fontSize = (17f - 2f * collapse).sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (sample.playing) card.fill(card.state, sample)
                        else DiscordRpc.pausedState(sample, card.pausedText),
                        color = cardSub, fontSize = (14f - 1.5f * collapse).sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (card.showProgress && sample.playing) {
                Spacer(Modifier.height((14f - 6f * collapse).dp))
                Box(
                    Modifier.fillMaxWidth().height((4f - collapse).dp)
                        .clip(RoundedCornerShape((2f - 0.5f * collapse).dp)).background(cardBtn),
                ) {
                    Box(
                        Modifier.fillMaxWidth(if (sample.durationMs > 0) (sample.positionMs.toFloat() / sample.durationMs).coerceIn(0f, 1f) else 0f)
                            .height((4f - collapse).dp).clip(RoundedCornerShape((2f - 0.5f * collapse).dp))
                            .background(Color(0xFF5865F2)),
                    )
                }
                Row(Modifier.fillMaxWidth().padding(top = (6f - 2f * collapse).dp)) {
                    Text(clockText(sample.positionMs), color = cardSub, fontSize = (13f - 1.5f * collapse).sp, modifier = Modifier.weight(1f))
                    Text(clockText(sample.durationMs), color = cardSub, fontSize = (13f - 1.5f * collapse).sp)
                }
            }
            if (card.showButtons && sample.playing) {
                Spacer(Modifier.height((12f - 4f * collapse).dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy((8f - 2f * collapse).dp)) {
                    listOf("Listen on YouTube Music", "Get NepTune").forEach { label ->
                        Box(
                            Modifier.weight(1f).clip(RoundedCornerShape((8f - 2f * collapse).dp))
                                .background(cardBtn)
                                .padding(horizontal = (12f - 2f * collapse).dp, vertical = (8f - 2f * collapse).dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                label, color = cardText, fontSize = (13f - collapse).sp, maxLines = 1,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DiscordCardEditor() {
    val card by DiscordRpc.card.collectAsState()
    val cardOn by DiscordRpc.enabled.collectAsState()
    var picking by remember { mutableStateOf<String?>(null) }
    Column {
        GroupLabel("Activity content")
        GroupCard {
            NavRow("Activity name", { picking = "heading" }, summary = labelOf(card.heading), icon = ImageVector.vectorResource(AppIcons.FormatSize), enabled = cardOn)
            RowDivider()
            NavRow("Activity details", { picking = "details" }, summary = labelOf(card.details), icon = ImageVector.vectorResource(AppIcons.MusicNote), enabled = cardOn)
            RowDivider()
            NavRow("Activity state", { picking = "state" }, summary = labelOf(card.state), icon = ImageVector.vectorResource(AppIcons.PlayCircle), enabled = cardOn)
            RowDivider()
            NavRow("Paused word", { picking = "paused" }, summary = card.pausedText, icon = ImageVector.vectorResource(AppIcons.Schedule), enabled = cardOn)
        }
        GroupLabel("Image and extras")
        GroupCard {
            ToggleRow("Show quality", card.showQuality, { DiscordRpc.setCard(card.copy(showQuality = it)) }, icon = ImageVector.vectorResource(AppIcons.HighQuality), enabled = cardOn)
            RowDivider()
            ToggleRow("Show album", card.showAlbum, { DiscordRpc.setCard(card.copy(showAlbum = it)) }, icon = ImageVector.vectorResource(AppIcons.Album), enabled = cardOn)
            RowDivider()
            ToggleRow("Show buttons", card.showButtons, { DiscordRpc.setCard(card.copy(showButtons = it)) }, icon = ImageVector.vectorResource(AppIcons.TouchApp), enabled = cardOn)
            RowDivider()
            ToggleRow("Show progress", card.showProgress, { DiscordRpc.setCard(card.copy(showProgress = it)) }, icon = ImageVector.vectorResource(AppIcons.LineWeight), enabled = cardOn)
        }
        GroupLabel("Reset")
        GroupCard {
            ResetRow(
                "Reset card",
                changed = card != DiscordCard.DEFAULT,
                onReset = { DiscordRpc.setCard(DiscordCard.DEFAULT) },
                summary = "Back to the original design. The NepTune mark stays on the cover, always.",
                enabled = cardOn,
            )
        }
    }
    picking?.let { which ->
        val options = when (which) {
            "paused" -> listOf("Paused", "On pause", "Taking a break", "Stopped").map { it to it }
            else -> LINE_OPTIONS
        }
        val current = when (which) {
            "heading" -> card.heading; "details" -> card.details; "state" -> card.state; else -> card.pausedText
        }
        ChoiceSheet(
            title = when (which) { "heading" -> "Activity name"; "details" -> "Activity details"; "state" -> "Activity state"; else -> "Paused word" },
            options = options.map { it.second },
            selected = current,
            label = { value -> options.firstOrNull { it.second == value }?.first ?: value },
            onSelect = { value ->
                DiscordRpc.setCard(when (which) {
                    "heading" -> card.copy(heading = value)
                    "details" -> card.copy(details = value)
                    "state" -> card.copy(state = value)
                    else -> card.copy(pausedText = value)
                })
            },
            onDismiss = { picking = null },
        )
    }
}

private val LINE_OPTIONS = listOf(
    "Song title" to "{title}",
    "Artist name" to "{artist}",
    "Album name" to "{album}",
    "NepTune" to "{app}",
    "NepTune · Song title" to "{app} · {title}",
    "Artist · Quality" to "{artist} · {quality}",
)

private fun labelOf(template: String): String =
    LINE_OPTIONS.firstOrNull { it.second == template }?.first ?: template

private fun clockText(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(total / 60, total % 60)
}

