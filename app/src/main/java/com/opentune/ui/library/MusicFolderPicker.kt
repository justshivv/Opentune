package com.opentune.ui.library

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.opentune.data.local.MusicFolder
import com.opentune.data.settings.AppSettings

/**
 * Opens Android's folder picker; the folder chosen there becomes the only place the phone's
 * songs are read from (with its subfolders), so the app needs no access to every audio file.
 */
@Composable
fun rememberMusicFolderPicker(onPicked: () -> Unit = {}): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) {
            // Kept only once Android lets the app go on reading it; otherwise the folder used
            // before (if any) stays, and the user is told why nothing changed.
            if (MusicFolder.use(context, tree)) onPicked()
            else com.opentune.data.Pills.error(com.opentune.i18n.Tr.t("NepTune couldn't keep access to that folder. Try picking it again, or pick another one."))
        }
    }
    return {
        // Opens where the folder picked last time is, if there is one.
        runCatching { launcher.launch(AppSettings.library.value.localTree?.let(android.net.Uri::parse)) }
            .onFailure { com.opentune.data.Pills.info(com.opentune.i18n.Tr.t("This phone has no folder picker")) }
    }
}
