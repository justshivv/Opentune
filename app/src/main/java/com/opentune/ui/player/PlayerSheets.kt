package com.opentune.ui.player

import com.opentune.ui.theme.tabular
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.opentune.data.settings.AppSettings
import com.opentune.ui.components.FloatingCard
import com.opentune.ui.components.ResetSheetButton
import com.opentune.ui.components.SheetButton
import com.opentune.ui.components.SheetTone
import kotlin.math.roundToInt
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

@Composable
private fun ValueSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    format: (Float) -> String,
    onChange: (Float) -> Unit,
) {
    Column(Modifier.padding(top = 10.dp)) {
        Row {
            Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Text(format(value), style = MaterialTheme.typography.labelLarge.tabular, color = MaterialTheme.colorScheme.primary)
        }
        Slider(value = value.coerceIn(range), onValueChange = { onChange(snap(it)) }, valueRange = range)
    }
}

/** Snap to two decimals, and onto 1.0 when close, so "normal" is easy to hit. */
private fun snap(v: Float): Float {
    val rounded = (v * 100).roundToInt() / 100f
    return if (kotlin.math.abs(rounded - 1f) < 0.03f) 1f else rounded
}

/**
 * Fast playback speed picker for podcasts and spoken audio: one-tap speed
 * presets (0.75x to 2x) and a fine-tune slider. Changes apply live to Media3/ExoPlayer.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PlaybackSpeedSheet(onDismiss: () -> Unit) {
    val sound by AppSettings.sound.collectAsState()
    val presets = listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

    FloatingCard(
        onDismiss = onDismiss,
        title = "Playback speed",
        icon = ImageVector.vectorResource(AppIcons.Speed),
        subtitle = "%.2f×".format(sound.speed),
        actions = {
            ResetSheetButton(changed = sound.speed != 1f, onReset = { AppSettings.updateSound { it.copy(speed = 1f) } }, modifier = Modifier.weight(1f))
            SheetButton("Done", onClick = onDismiss, modifier = Modifier.weight(1f), tone = SheetTone.Primary, closes = true)
        },
    ) {
        Column(
            Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                presets.forEach { s ->
                    val selected = kotlin.math.abs(sound.speed - s) < 0.02f
                    FilterChip(
                        selected = selected,
                        onClick = { AppSettings.updateSound { it.copy(speed = s) } },
                        label = { Text(if (s == 1f) "1× (Normal)" else "${s}×".replace(".0×", "×")) },
                    )
                }
            }

            ValueSlider("Fine tune", sound.speed, 0.5f..2.5f, format = { "%.2f×".format(it) }) { v ->
                AppSettings.updateSound { it.copy(speed = v) }
            }
        }
    }
}
