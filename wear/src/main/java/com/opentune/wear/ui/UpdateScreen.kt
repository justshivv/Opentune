package com.opentune.wear.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import androidx.compose.foundation.layout.fillMaxWidth
import com.opentune.core.BuildConfig
import com.opentune.data.settings.AppSettings
import com.opentune.ui.theme.AppIcons
import com.opentune.wear.Message
import com.opentune.wear.Place
import com.opentune.wear.WatchSelfUpdate
import com.opentune.wear.WatchSelfUpdate.Reason
import com.opentune.wear.WatchSelfUpdate.State
import kotlin.math.roundToInt

/** The watch app's own updates: what's installed, whether something newer is out, and the button that installs it. */
@Composable
fun UpdateScreen() {
    val state by WatchSelfUpdate.state.collectAsState()
    val ui by AppSettings.ui.collectAsState()
    val context = LocalContext.current
    val list = rememberScalingLazyListState()
    ScreenScaffold(scrollState = list) { padding ->
        ScalingLazyColumn(state = list, contentPadding = padding, modifier = Modifier.fillMaxSize()) {
            item { ListHeader { Text("Updates") } }
            item { Message("NepTune ${BuildConfig.VERSION_NAME}") }
            when (val s = state) {
                is State.Found -> {
                    item { Message(com.opentune.i18n.Tr.f("NepTune {0} is out", s.version)) }
                    item { Place("Update now", AppIcons.SystemUpdate, secondary = "Needs Wi-Fi") { WatchSelfUpdate.install(context) } }
                }
                is State.Downloading -> item {
                    CircularProgressIndicator(progress = { s.fraction }, modifier = Modifier.size(32.dp))
                }
                State.Installing -> item { Message("Confirm the install when the watch asks.") }
                is State.Confirm -> {
                    item { Message("Confirm the install when the watch asks.") }
                    item { Place("Install", AppIcons.SystemUpdate) { WatchSelfUpdate.confirm(context) } }
                }
                State.Checking -> item { CircularProgressIndicator(modifier = Modifier.size(32.dp)) }
                State.UpToDate -> item { Message("NepTune is up to date.") }
                is State.Failed -> {
                    item { Message(UpdateText.reason(s.reason)) }
                    if (s.reason == Reason.NOT_ALLOWED || s.reason == Reason.DOWNLOAD || s.reason == Reason.NO_WIFI || s.reason == Reason.INSTALL) item { Place("Try again", AppIcons.Refresh) { WatchSelfUpdate.install(context) } }
                }
                State.Idle -> Unit
            }
            if (state !is State.Downloading && state !is State.Installing && state !is State.Confirm && state !is State.Checking) {
                item { Place("Check for updates", AppIcons.Refresh) { WatchSelfUpdate.check(context) } }
            }
            item {
                SwitchButton(
                    checked = ui.checkForUpdates,
                    onCheckedChange = { v -> AppSettings.updateUi { it.copy(checkForUpdates = v) } },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Check for updates automatically") }
            }
        }
    }
}

/** The update's state in a few words, for the screens that lead to it. */
object UpdateText {
    fun short(state: State): String? = when (state) {
        is State.Found -> state.version
        is State.Downloading -> "${(state.fraction * 100).roundToInt()}%"
        State.Installing -> "Installing"
        is State.Confirm -> "Install"
        State.Checking -> "Checking"
        State.UpToDate -> "Up to date"
        else -> null
    }

    fun reason(reason: Reason): String = when (reason) {
        Reason.NO_CONNECTION -> "Couldn't check. Check the watch's connection."
        Reason.NO_WIFI -> "The watch isn't on Wi-Fi. Connect it and try again."
        Reason.NO_WATCH_APK -> "The newest release has no watch app yet."
        Reason.NOT_ALLOWED -> "Allow NepTune to install apps, then try again."
        Reason.DOWNLOAD -> "The update didn't download. Try again."
        Reason.INSTALL -> "The update couldn't be installed. Try again."
    }
}
