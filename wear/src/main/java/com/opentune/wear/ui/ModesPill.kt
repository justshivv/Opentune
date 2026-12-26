package com.opentune.wear.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.MaterialTheme
import com.opentune.i18n.Tr
import com.opentune.ui.theme.AppIcons
import com.opentune.wear.AppIcon
import com.opentune.playback.ShuffleMode
import com.opentune.wear.RepeatMode
import com.opentune.wear.WatchPlayer

/**
 * Shuffle, repeat and autoplay in one pill, split by hairlines, as in the phone's player: a mode
 * that is on is a lit segment. Each tap moves it on (shuffle: off, on, smart; repeat: off, all,
 * one), here or on the device being controlled.
 */
@Composable
fun ModesPill(player: WatchPlayer, modifier: Modifier = Modifier) {
    val shuffle by player.shuffleMode.collectAsState()
    val repeat by player.repeat.collectAsState()
    val autoplay by player.autoplay.collectAsState()
    Row(
        modifier.fillMaxWidth(0.82f).height(44.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainer),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Segment(
            AppIcons.Shuffle,
            Tr.t(when (shuffle) { ShuffleMode.OFF -> "Shuffle off"; ShuffleMode.ON -> "Shuffle on"; ShuffleMode.SMART -> "Smart shuffle" }),
            shuffle != ShuffleMode.OFF,
            badge = if (shuffle == ShuffleMode.SMART) AppIcons.AutoAwesome else null,
            onClick = player::cycleShuffle,
        )
        Divider()
        Segment(
            if (repeat == RepeatMode.ONE) AppIcons.RepeatOne else AppIcons.Repeat,
            Tr.t(when (repeat) { RepeatMode.OFF -> "Repeat off"; RepeatMode.ALL -> "Repeat all"; RepeatMode.ONE -> "Repeat one" }),
            repeat != RepeatMode.OFF,
            onClick = player::cycleRepeat,
        )
        Divider()
        Segment(AppIcons.AllInclusive, "AutoPlay", autoplay, onClick = player::toggleAutoplay)
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.Segment(icon: Int, label: String, active: Boolean, badge: Int? = null, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val bg by animateColorAsState(if (active) colors.secondaryContainer else Color.Transparent, label = "segment")
    val fg by animateColorAsState(if (active) colors.onSecondaryContainer else colors.onSurfaceVariant, label = "segmentInk")
    Box(
        Modifier.weight(1f).fillMaxHeight().background(bg).clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(icon, label, Modifier.size(22.dp), tint = fg)
        if (badge != null) AppIcon(badge, null, Modifier.align(Alignment.TopEnd).padding(top = 7.dp, end = 10.dp).size(10.dp), tint = fg)
    }
}

@Composable
private fun Divider() {
    Box(Modifier.width(1.dp).height(24.dp).background(Color.White.copy(alpha = 0.18f)))
}
