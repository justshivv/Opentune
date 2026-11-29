package com.opentune.ui.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.opentune.data.config.RemoteBanner
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

/**
 * The one banner Home shows of those not closed: the first in the dashboard's order, but an
 * invitation to Discord only once nothing else is waiting, since the welcome pages already
 * offered it.
 */
internal fun homeBanner(banners: List<RemoteBanner>, discord: String): RemoteBanner? =
    banners.firstOrNull { !isDiscord(it.url, discord) } ?: banners.firstOrNull()

internal fun isDiscord(url: String, discord: String): Boolean {
    if (url == discord) return true
    val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase()?.removePrefix("www.") ?: return false
    return host == "discord.gg" || host == "discord.com" || host.endsWith(".discord.com")
}

@Composable
internal fun RemoteBannerCard(banner: RemoteBanner) {
    val links = LocalUriHandler.current
    // Same width and corners as the festival card, which can sit in this place instead.
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), shape = androidx.compose.foundation.shape.RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 20.dp)) {
            androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(banner.title, Modifier.weight(1f).padding(top = 12.dp), style = MaterialTheme.typography.titleLarge)
                // Closed for good; a new banner shows again.
                androidx.compose.material3.IconButton(onClick = { com.opentune.data.config.HomeDismissals.dismissBanner(banner.id) }) {
                    com.opentune.ui.theme.Icon(ImageVector.vectorResource(AppIcons.Close), "Dismiss")
                }
            }
            if (banner.body.isNotBlank()) Text(banner.body, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 8.dp))
            Button(onClick = { runCatching { links.openUri(banner.url) } }, modifier = Modifier.padding(end = 12.dp)) { Text(banner.action) }
        }
    }
}
