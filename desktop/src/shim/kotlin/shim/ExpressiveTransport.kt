// The Material look's player buttons, which PlayerButtons.kt calls only while that look is on.
// The desktop app has no Material look (see ExpressiveLook.kt), so this is never drawn; it is
// here so the shared file builds, with the phone's signature.
package com.opentune.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Suppress("UNUSED_PARAMETER")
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
) = Unit
