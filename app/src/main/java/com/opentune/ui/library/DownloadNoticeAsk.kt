package com.opentune.ui.library

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import com.opentune.data.download.DownloadState
import com.opentune.data.download.Downloads
import com.opentune.data.releases.NewReleases
import kotlinx.coroutines.flow.first

/**
 * The first time something downloads, asks Android to let the app show notifications: without
 * that, how far it is shows nowhere outside the app. Asked once, whatever the answer.
 */
@Composable
fun DownloadNoticeAsk() {
    val context = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        val kept = context.getSharedPreferences("download_notice", android.content.Context.MODE_PRIVATE)
        if (NewReleases.canNotify(context) || kept.getBoolean("asked", false)) return@LaunchedEffect
        Downloads.entries.first { all -> all.values.any { !it.smartDownload && it.state == DownloadState.DOWNLOADING } }
        // Allowed meanwhile, for an artist followed.
        if (NewReleases.canNotify(context)) return@LaunchedEffect
        kept.edit().putBoolean("asked", true).apply()
        runCatching { ask.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
    }
}
