package com.opentune.wear

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.LocalContentColor

/**
 * One of the app's icons by its AppIcons entry: the watch's one door into the icon
 * system, so screens name an icon and never load a drawable themselves.
 */
@Composable
internal fun AppIcon(
    iconRes: Int,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
) = Icon(ImageVector.vectorResource(iconRes), contentDescription, modifier, tint)
