package com.opentune.ui.components

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text
import com.opentune.ui.theme.tr

/**
 * The one Reset system, for every place that puts something back as
 * designed: the Discord card, the 3D room, the equalizer, the sheets.
 *
 * The rule is the Discord card's, everywhere: a reset is only alive
 * while there is something to put back. [changed] says whether the
 * thing differs from its designed state; with nothing changed the
 * reset sits dimmed and does not respond, and it wakes the moment
 * a change exists. [enabled] is the page's own gate on top (the
 * Discord card being off, say) — both must hold.
 *
 * Three shapes, one behaviour: [ResetRow] inside a settings group,
 * [ResetTextButton] beside a heading, [ResetSheetButton] in a
 * sheet's actions. A new reset anywhere picks a shape and passes
 * its changed state; it never hand-rolls its own look or rule.
 */

/** A reset as a settings row, the Discord card's shape. */
@Composable
fun ResetRow(
    title: String,
    changed: Boolean,
    onReset: () -> Unit,
    summary: String? = null,
    enabled: Boolean = true,
) {
    SettingRow(
        title,
        summary = summary,
        icon = ImageVector.vectorResource(AppIcons.RestartAlt),
        enabled = enabled && changed,
        onClick = onReset,
    )
}

/** A reset beside a heading: always there, dimmed while nothing changed. */
@Composable
fun ResetTextButton(
    changed: Boolean,
    onReset: () -> Unit,
    label: String = "Reset",
    enabled: Boolean = true,
) {
    TextButton(onClick = onReset, enabled = enabled && changed) {
        Icon(ImageVector.vectorResource(AppIcons.RestartAlt), null, Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(tr(label), style = MaterialTheme.typography.labelLarge)
    }
}

/** A reset in a sheet's actions, wearing the sheet's own button. */
@Composable
fun ResetSheetButton(
    changed: Boolean,
    onReset: () -> Unit,
    label: String = "Reset",
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    SheetButton(
        label,
        onClick = onReset,
        modifier = modifier,
        enabled = enabled && changed,
        icon = ImageVector.vectorResource(AppIcons.RestartAlt),
    )
}
