// The Material look's switch, for the shared interface files (BottomChrome.kt, PlayerButtons.kt).
// The desktop app has no Material look, so it's always off here and the shared files keep their
// usual drawing. See Downloads.kt for why these files sit here rather than under their packages' folders.
package com.opentune.ui.theme

import androidx.compose.runtime.Composable

@Composable
fun expressiveLook(): Boolean = false
