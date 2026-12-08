package com.opentune.ui.components

import com.opentune.ui.theme.AppShapes

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * The OFFICIAL pill beside a source's name, in the same shape as the Admin
 * pill on the sources page. Only ever shown for AerTune itself, which the
 * caller proves by its origin (see FirstPartyAddonAuth.isAerTune) — never
 * for a source that merely calls itself by that name.
 */
@Composable
fun OfficialBadge(modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    Text(
        "OFFICIAL",
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        color = c.primary,
        modifier = modifier.background(c.primary.copy(alpha = 0.16f), AppShapes.extraSmall).padding(horizontal = 6.dp, vertical = 1.dp),
    )
}
