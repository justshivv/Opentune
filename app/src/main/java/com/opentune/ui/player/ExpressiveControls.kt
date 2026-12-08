package com.opentune.ui.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/*
 * The player's buttons in the Material look, after Material 3 Expressive's media player: one
 * connected group of rounded squares. Play is the big one, filled with the scheme's primary, and
 * its corners spring between a rounder shape while music plays and a squarer one while paused.
 * Previous and next are softer tonal squares either side. A press squares a button's corners off
 * a little and widens it while its neighbours give way, as Expressive's button groups do.
 */

/** How tall the group is: well over the 48 dp a finger needs. */
private val GROUP_HEIGHT = 84.dp

/** Play's corners while music plays (round) and while paused (square-ish), and under a finger. */
private val PLAY_ROUND = 42.dp
private val PLAY_SQUARE = 24.dp
private val PLAY_PRESSED = 16.dp

/** The skips' corners at rest and under a finger. */
private val SKIP_ROUND = 28.dp
private val SKIP_PRESSED = 14.dp

/** The springs: a bouncy one for shapes, as Expressive's spatial motion is, and a quick, calm one for widths. */
private fun <T> shapeSpring() = spring<T>(dampingRatio = 0.55f, stiffness = 420f)
private fun <T> widthSpring() = spring<T>(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow)

@Composable
internal fun ExpressiveTransport(
    isPlaying: Boolean,
    isBuffering: Boolean,
    aheadEnabled: Boolean,
    animate: Boolean,
    previousRolls: Int,
    nextRolls: Int,
    backSeconds: Int?,
    aheadSeconds: Int?,
    onBack: () -> Unit,
    onPlayPause: () -> Unit,
    onAhead: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val backPress = remember { MutableInteractionSource() }
    val playPress = remember { MutableInteractionSource() }
    val aheadPress = remember { MutableInteractionSource() }
    val backDown by backPress.collectIsPressedAsState()
    val playDown by playPress.collectIsPressedAsState()
    val aheadDown by aheadPress.collectIsPressedAsState()
    Box(modifier.fillMaxWidth().height(GROUP_HEIGHT + 8.dp), contentAlignment = Alignment.Center) {
        Row(
            Modifier.widthIn(max = 360.dp).fillMaxWidth().height(GROUP_HEIGHT),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // A pressed button takes a little more of the row; the others give it up.
            val backWeight = groupWeight(1f, backDown, animate)
            val playWeight = groupWeight(1.7f, playDown, animate)
            val aheadWeight = groupWeight(1f, aheadDown, animate)
            ExpressiveSkip(
                forward = false, rolls = previousRolls, enabled = true, animate = animate,
                jumpSeconds = backSeconds, interaction = backPress, weight = backWeight, onClick = onBack,
            )
            ExpressivePlay(isPlaying, isBuffering, animate, playPress, playWeight, onPlayPause)
            ExpressiveSkip(
                forward = true, rolls = nextRolls, enabled = aheadEnabled, animate = animate,
                jumpSeconds = aheadSeconds, interaction = aheadPress, weight = aheadWeight, onClick = onAhead,
            )
        }
    }
}

@Composable
private fun groupWeight(rest: Float, pressed: Boolean, animate: Boolean): State<Float> =
    animateFloatAsState(if (pressed) rest * 1.22f else rest, if (animate) widthSpring() else snap(), label = "groupWeight")

@Composable
private fun animatedCorner(target: Dp, animate: Boolean): State<Dp> =
    animateDpAsState(target, if (animate) shapeSpring() else snap(), label = "corner")

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RowScope.ExpressivePlay(
    isPlaying: Boolean,
    isBuffering: Boolean,
    animate: Boolean,
    interaction: MutableInteractionSource,
    weight: State<Float>,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val pressed by interaction.collectIsPressedAsState()
    val corner = animatedCorner(
        when {
            pressed -> PLAY_PRESSED
            isPlaying -> PLAY_ROUND
            else -> PLAY_SQUARE
        },
        animate,
    )
    Box(
        Modifier
            .weight(weight.value)
            .fillMaxHeight()
            .graphicsLayer {
                shape = RoundedCornerShape(corner.value)
                clip = true
            }
            .background(scheme.primary)
            .clickable(
                interactionSource = interaction,
                indication = androidx.compose.material3.ripple(color = scheme.onPrimary),
                onClick = onClick,
            )
            .semantics {
                role = Role.Button
                contentDescription = if (isPlaying) "Pause" else "Play"
                if (isBuffering) stateDescription = "Buffering"
            },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            isBuffering,
            transitionSpec = { (fadeIn(tween(180)) + scaleIn(initialScale = 0.7f)) togetherWith (fadeOut(tween(120)) + scaleOut(targetScale = 0.7f)) },
            label = "playBuffering",
        ) { loading ->
            if (loading) {
                // Expressive's loading indicator, its shapes morphing one into the next, in play's own ink.
                LoadingIndicator(Modifier.size(52.dp), color = scheme.onPrimary)
            } else {
                PlayPauseGlyph(isPlaying, scheme.onPrimary, animate, Modifier.size(38.dp))
            }
        }
    }
}

@Composable
private fun RowScope.ExpressiveSkip(
    forward: Boolean,
    rolls: Int,
    enabled: Boolean,
    animate: Boolean,
    jumpSeconds: Int?,
    interaction: MutableInteractionSource,
    weight: State<Float>,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val pressed by interaction.collectIsPressedAsState()
    val corner = animatedCorner(if (pressed) SKIP_PRESSED else SKIP_ROUND, animate)
    // The primary container, the cover's colour a shade deeper than play's: the secondary one is
    // too grey to read as part of the same group in the player's cover-coloured scheme.
    val ink = scheme.onPrimaryContainer.copy(alpha = if (enabled) 1f else 0.38f)
    val fill by animateColorAsState(
        if (enabled) scheme.primaryContainer else scheme.onSurface.copy(alpha = 0.10f),
        label = "skipFill",
    )
    val label = if (jumpSeconds != null) {
        if (forward) "Forward $jumpSeconds seconds" else "Rewind $jumpSeconds seconds"
    } else {
        if (forward) "Next" else "Previous"
    }
    Box(
        Modifier
            .weight(weight.value)
            .fillMaxHeight()
            .graphicsLayer {
                shape = RoundedCornerShape(corner.value)
                clip = true
            }
            .background(fill)
            .clickable(
                interactionSource = interaction,
                indication = androidx.compose.material3.ripple(color = scheme.onPrimaryContainer),
                enabled = enabled,
                onClick = onClick,
            )
            .semantics {
                role = Role.Button
                contentDescription = label
            },
        contentAlignment = Alignment.Center,
    ) {
        if (jumpSeconds != null) {
            JumpGlyph(forward, jumpSeconds, rolls, ink, animate, Modifier.size(32.dp))
        } else {
            SkipGlyph(forward, rolls, ink, animate, Modifier.size(32.dp))
        }
    }
}

/**
 * A round player button in the Material look (Lyrics, Queue): a tonal circle that, switched on,
 * fills with the secondary container and springs into a rounded square, as Expressive's toggle
 * buttons do.
 */
@Composable
internal fun ExpressiveToggle(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit, size: Dp) {
    val scheme = MaterialTheme.colorScheme
    val press = remember { MutableInteractionSource() }
    val pressed by press.collectIsPressedAsState()
    val corner = animatedCorner(
        when {
            pressed -> size * 0.22f
            selected -> size * 0.3f
            else -> size / 2
        },
        true,
    )
    val fill by animateColorAsState(if (selected) scheme.secondaryContainer else scheme.surfaceContainerHighest, label = "toggleFill")
    val ink by animateColorAsState(if (selected) scheme.onSecondaryContainer else scheme.onSurface, label = "toggleInk")
    Box(
        Modifier
            .size(size)
            .graphicsLayer {
                shape = RoundedCornerShape(corner.value)
                clip = true
            }
            .background(fill)
            .clickable(press, androidx.compose.material3.ripple(), onClick = onClick)
            .semantics { role = Role.Button; this.selected = selected },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, Modifier.size(size * 0.46f), tint = ink)
    }
}

/** The fill behind a lit segment of a player pill in the Material look, and the pill's own. */
@Composable
internal fun expressivePillFills(): Pair<Color, Color> =
    MaterialTheme.colorScheme.surfaceContainerHighest to MaterialTheme.colorScheme.secondaryContainer
