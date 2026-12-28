package com.opentune.ui.library

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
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
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        val kept = context.getSharedPreferences("download_notice", android.content.Context.MODE_PRIVATE)
        if (NewReleases.canNotify(context) || kept.getBoolean("asked", false)) return@LaunchedEffect
        Downloads.entries.first { all -> all.values.any { !it.smartDownload && (it.state == DownloadState.DOWNLOADING || it.upgrade != null) } }
        // With the app off screen Android shows no question, and it would count as asked.
        lifecycle.withResumed {
            // Allowed meanwhile, for an artist followed.
            if (NewReleases.canNotify(context)) return@withResumed
            runCatching { ask.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
                .onSuccess { kept.edit().putBoolean("asked", true).apply() }
        }
    }
}
