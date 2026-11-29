package com.opentune.widget

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.opentune.ui.components.Artwork
import com.opentune.ui.recognize.ListenOrb
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import com.opentune.ui.theme.songAccents
import kotlinx.coroutines.delay

/** What the card's buttons do. */
internal class RecognizeCardActions(
    val onCancel: () -> Unit = {},
    val onClose: () -> Unit = {},
    val onPlay: () -> Unit = {},
    val onOpen: () -> Unit = {},
    val onLike: () -> Unit = {},
    val onAgain: () -> Unit = {},
    val onOpenApp: () -> Unit = {},
)

private val CardShape = RoundedCornerShape(28.dp)

/**
 * The card over other apps: listening (the app's orb, small, and a level meter), then the song
 * it heard with what can be done with it, or that it heard nothing it knew. Drawn as the app's
 * glass where there's nothing behind to blur: a solid surface washed with the accent colours,
 * light across the top and a lit rim. With [still] (Reduce animation, Lite mode) nothing moves
 * but the meter, and states change without fading.
 */
@Composable
internal fun RecognizeCard(card: RecognizeOverlay.Card, level: () -> Float, still: Boolean, actions: RecognizeCardActions, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.surface.luminance() <= 0.5f
    val (a, b) = songAccents()
    Box(
        modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(scheme.surfaceContainerHigh.copy(alpha = if (dark) 0.96f else 0.97f))
            .drawBehind {
                drawRect(Brush.radialGradient(listOf(a.copy(alpha = if (dark) 0.30f else 0.20f), Color.Transparent), Offset(0f, 0f), size.maxDimension * 0.7f))
                drawRect(Brush.radialGradient(listOf(b.copy(alpha = if (dark) 0.22f else 0.14f), Color.Transparent), Offset(size.width, size.height), size.maxDimension * 0.6f))
                drawRect(Brush.verticalGradient(0f to Color.White.copy(alpha = if (dark) 0.08f else 0.30f), 0.5f to Color.Transparent))
            }
            .border(
                1.dp,
                Brush.linearGradient(
                    0f to Color.White.copy(alpha = if (dark) 0.38f else 0.9f),
                    0.5f to Color.White.copy(alpha = if (dark) 0.08f else 0.35f),
                    1f to Color.White.copy(alpha = if (dark) 0.26f else 0.7f),
                ),
                CardShape,
            )
            .border(0.5.dp, scheme.onSurface.copy(alpha = 0.10f), CardShape),
    ) {
        // No Surface under it out here: the text and icons take the theme's colour from this.
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides scheme.onSurface) {
        AnimatedContent(
            targetState = card,
            contentKey = { it::class },
            transitionSpec = { if (still) fadeIn(snap()) togetherWith fadeOut(snap()) else fadeIn(tween(220, 60)) togetherWith fadeOut(tween(140)) },
            label = "recognizeCard",
        ) { shown ->
            when (shown) {
                is RecognizeOverlay.Card.Listening -> Listening(shown, level, still, actions)
                is RecognizeOverlay.Card.Found -> Found(shown, actions)
                RecognizeOverlay.Card.NoMatch -> Missed("No match", "Couldn't name that one. Try again nearer the music.", openApp = false, actions)
                is RecognizeOverlay.Card.Failed -> Missed("Couldn't listen", shown.reason, shown.openApp, actions)
            }
        }
        }
    }
}

@Composable
private fun Listening(card: RecognizeOverlay.Card.Listening, level: () -> Float, still: Boolean, actions: RecognizeCardActions) {
    Row(Modifier.padding(start = 6.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        ListenOrb(listening = true, level = level, modifier = Modifier.size(76.dp), still = still, onClick = actions.onCancel)
        Spacer(Modifier.width(4.dp))
        Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
            Text("Listening…", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(
                if (card.late) "Still listening… hold the phone closer" else "Hold the phone near the music",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            LevelMeter(level)
        }
        IconButton(onClick = actions.onCancel) {
            Icon(ImageVector.vectorResource(AppIcons.Close), "Stop listening", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** How loud it is, as a row of bars: what the orb's ripple says, kept even with motion reduced. */
@Composable
private fun LevelMeter(level: () -> Float) {
    var now by remember { mutableFloatStateOf(level()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = level()
            delay(100)
        }
    }
    val (a, b) = songAccents()
    val off = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    Canvas(Modifier.width(96.dp).height(14.dp)) {
        val bars = 12
        val gap = 3.dp.toPx()
        val w = (size.width - gap * (bars - 1)) / bars
        val lit = (now.coerceIn(0f, 1f) * 1.4f * bars).toInt().coerceAtMost(bars)
        for (i in 0 until bars) {
            val h = size.height * (0.5f + 0.5f * (i + 1) / bars)
            val color = if (i < lit) androidx.compose.ui.graphics.lerp(a, b, i / (bars - 1f)) else off
            drawRoundRect(color, Offset(i * (w + gap), size.height - h), androidx.compose.ui.geometry.Size(w, h), CornerRadius(w / 2f))
        }
    }
}

@Composable
private fun Found(card: RecognizeOverlay.Card.Found, actions: RecognizeCardActions) {
    val song = card.song
    Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Artwork(song.coverUrl, Modifier.size(60.dp), RoundedCornerShape(14.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(song.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(song.artist, song.album).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = actions.onClose) {
                Icon(ImageVector.vectorResource(AppIcons.Close), "Close", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(onClick = actions.onPlay, enabled = !card.finding, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 12.dp)) {
                Icon(ImageVector.vectorResource(AppIcons.PlayArrow), null, Modifier.size(20.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (card.finding) "Finding it…" else "Play in NepTune", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            FilledTonalButton(onClick = actions.onOpen, contentPadding = PaddingValues(horizontal = 14.dp)) {
                Text("Open", maxLines = 1)
            }
            IconButton(onClick = actions.onLike, modifier = Modifier.size(40.dp)) {
                Icon(
                    ImageVector.vectorResource(if (card.liked) AppIcons.Favorite else AppIcons.FavoriteBorder),
                    if (card.liked) "Remove from Liked Music" else "Add to Liked Music",
                    tint = if (card.liked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = actions.onAgain, modifier = Modifier.size(40.dp)) {
                Icon(ImageVector.vectorResource(AppIcons.Refresh), "Try again", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        card.note?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 6.dp))
        }
    }
}

@Composable
private fun Missed(title: String, line: String, openApp: Boolean, actions: RecognizeCardActions) {
    Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(48.dp).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(ImageVector.vectorResource(AppIcons.MicOff), null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = actions.onClose) {
                Icon(ImageVector.vectorResource(AppIcons.Close), "Close", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = actions.onAgain) {
                Icon(ImageVector.vectorResource(AppIcons.Refresh), null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Try again")
            }
            if (openApp) {
                Button(onClick = actions.onOpenApp) { Text("Open NepTune") }
            }
        }
    }
}
