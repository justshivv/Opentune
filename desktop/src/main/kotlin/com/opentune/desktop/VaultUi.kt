package com.opentune.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** Whether the no-keyring question was put aside for this run (Escape, or a click outside). */
private val askedThisRun = mutableStateOf(false)

/** Asked once where no keyring answered: keep sign-ins in a plain file, or only until quitting. */
@Composable
internal fun KeyringChoiceDialog() {
    val mode by SecretVault.mode.collectAsState()
    if (mode != SecretVault.Mode.Undecided || askedThisRun.value) return
    KeyringChoice(onDismiss = { askedThisRun.value = true })
}

@Composable
private fun KeyringChoice(onDismiss: () -> Unit) {
    PageDialog(
        "No keyring found",
        onDismiss = onDismiss,
        buttons = {
            PageButton("Keep until I quit") { SecretVault.choose(SecretVault.Mode.SessionOnly); onDismiss() }
            PageButton("Store unencrypted", primary = true) { SecretVault.choose(SecretVault.Mode.Unencrypted); onDismiss() }
        },
    ) {
        Column {
            Text(
                "NepTune keeps your sign-ins (YouTube Music, Last.fm, Subsonic) and your list of add-ons, whose " +
                    "addresses can hold a password, encrypted with a key from your system's keyring, and none " +
                    "answered on this computer.",
                style = PageType.cardLine, color = PageInk.grey,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "You can keep them in files in your home folder that only your user can read, but they won't be " +
                    "encrypted. Or keep them only until you quit NepTune: you'll sign in and add your add-ons " +
                    "again next time.",
                style = PageType.cardLine, color = PageInk.grey,
            )
            if (com.sun.jna.Platform.isLinux()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    "Installing GNOME Keyring or KWallet and starting NepTune again keeps them encrypted.",
                    style = PageType.cardLine, color = PageInk.grey,
                )
            }
        }
    }
}

/** Settings → About: where the sign-ins are kept, and a way to change it when there's no keyring. */
@Composable
internal fun SavedSignInsRow() {
    val mode by SecretVault.mode.collectAsState()
    var asking by remember { mutableStateOf(false) }
    val detail = when (mode) {
        SecretVault.Mode.Keystore -> "Encrypted, with the key kept in ${SecretVault.keptIn}."
        SecretVault.Mode.Unencrypted -> "In files only your user can read, not encrypted: no keyring answered."
        SecretVault.Mode.SessionOnly -> "Kept only until you quit: no keyring answered."
        SecretVault.Mode.Undecided -> "Kept until you quit, until you choose: no keyring answered."
    }
    SettingRow(
        "Saved sign-ins",
        detail = detail,
        leading = { IconTile(Glyph.Key, Color(0xFF8E8E93)) },
        onClick = if (mode != SecretVault.Mode.Keystore) ({ asking = true }) else null,
        role = Role.Button,
    )
    if (asking) KeyringChoice(onDismiss = { asking = false })
}

/** A newer release, over the top of the window until it's closed for that version; [onOpen] shows it in Settings → About. */
@Composable
internal fun UpdateBanner(modifier: Modifier = Modifier, onOpen: () -> Unit) {
    val found by Updates.found.collectAsState()
    val dismissed by Updates.dismissed.collectAsState()
    val enabled by Updates.enabled.collectAsState()
    val f = found?.takeIf { enabled && it.version != dismissed } ?: return
    androidx.compose.foundation.layout.Row(
        modifier.shadow(12.dp, androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
            .background(androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
    ) {
        Text("NepTune ${f.version} is out", style = PageType.cardLine, color = PageInk.text)
        PageButton("See update", primary = true) { onOpen() }
        androidx.compose.material3.IconButton(onClick = { Updates.dismiss(f.version) }) {
            androidx.compose.material3.Icon(Glyph.Close, "Not now", tint = inkSecondary())
        }
    }
}

/**
 * Settings → About: this version and a check for a newer one; a newer one can be downloaded,
 * checked against its signed checksum list and installed (UpdateInstaller), or else its release
 * page opened. Then the automatic check and the opt-in install count.
 */
@Composable
internal fun UpdateAndUsageRows() {
    val enabled by Updates.enabled.collectAsState()
    val found by Updates.found.collectAsState()
    val checking by Updates.checking.collectAsState()
    val checked by Updates.checked.collectAsState()
    val failed by Updates.failed.collectAsState()
    val counting by DesktopUsage.enabled.collectAsState()
    val current = com.opentune.core.BuildConfig.VERSION_NAME
    val f = found
    val notes = f?.notes?.takeIf { it.isNotBlank() }
    val status = when {
        checking -> "Checking…"
        f != null -> "NepTune ${f.version} is out. You have $current."
        failed -> "Couldn't reach GitHub. You have NepTune $current."
        checked > 0 -> "You have the latest version, $current."
        else -> "You have NepTune $current."
    }
    SettingRow(
        "Updates",
        detail = status,
        leading = { IconTile(Glyph.Download, Color(0xFF34C759)) },
        below = if (notes != null) ({ Text(notes, style = rowDetailStyle(), color = inkTertiary(), maxLines = 2) }) else null,
    ) {
        RowAction("Check for updates", onClick = Updates::checkNow, enabled = !checking)
    }
    if (f != null) UpdateSteps(f)
    ToggleRow(
        "Check automatically",
        "When NepTune starts, at most every 6 hours. Nothing is downloaded until you ask.",
        enabled, Updates::setEnabled,
    )
    ToggleRow(
        "Count this install",
        "Off unless you turn it on. Once a day it sends a random ID made on this computer and the app's version, so the " +
            "project knows how many people use it. No songs, no account, nothing else.",
        counting, DesktopUsage::setEnabled,
        leading = { IconTile(Glyph.Chart, Color(0xFF5E5CE6)) },
    )
}

/** Under the Updates row while a newer release is known: download, then install; or its release page. */
@Composable
private fun UpdateSteps(found: Updates.Found) {
    val links = androidx.compose.ui.platform.LocalUriHandler.current
    val openPage = { runCatching { links.openUri(found.page) }; Unit }
    val blocker = remember { UpdateInstaller.blocker() }
    val step by UpdateInstaller.step.collectAsState()
    // A step from an older release that was found before this one starts over.
    val now = step.takeIf { it.version == found.version } ?: UpdateInstaller.Step.Idle
    if (blocker != null) {
        NoteRow(blocker)
        ButtonsRow { KeyPill("Open release page", openPage) }
        return
    }
    when (now) {
        UpdateInstaller.Step.Idle -> ButtonsRow {
            KeyPill("Download and install", { UpdateInstaller.download(found) })
            QuietPill("Open release page", openPage)
        }
        is UpdateInstaller.Step.Downloading -> {
            val fraction = if (now.total > 0) (now.done.toFloat() / now.total).coerceIn(0f, 1f) else null
            val megabytes = "%.1f MB".format(now.done / 1_048_576.0)
            NoteRow(if (fraction != null) "Downloading… ${(fraction * 100).toInt()}% ($megabytes)" else "Downloading… $megabytes")
            UpdateProgress(fraction)
            ButtonsRow { QuietPill("Cancel", UpdateInstaller::cancel) }
        }
        is UpdateInstaller.Step.Ready -> {
            NoteRow(
                when (now.kind) {
                    UpdateFiles.Kind.WINDOWS_SETUP -> "Downloaded and checked. NepTune closes while the installer runs."
                    UpdateFiles.Kind.APPIMAGE -> "Downloaded and checked. NepTune restarts on the new version."
                    UpdateFiles.Kind.MAC_DMG -> "Downloaded and checked. The disk image opens for you to drag the app into Applications."
                    UpdateFiles.Kind.DEB, UpdateFiles.Kind.RPM -> "Downloaded and checked. It opens in your system's software installer."
                },
            )
            ButtonsRow {
                KeyPill(if (now.kind == UpdateFiles.Kind.APPIMAGE) "Restart to update" else "Install now", UpdateInstaller::install)
            }
        }
        is UpdateInstaller.Step.Opened -> {
            NoteRow(now.message)
            ButtonsRow { QuietPill("Open release page", openPage) }
        }
        is UpdateInstaller.Step.Failed -> {
            NoteRow(now.message, colour = androidx.compose.material3.MaterialTheme.colorScheme.error)
            ButtonsRow {
                KeyPill("Open release page", openPage)
                QuietPill("Try again", { UpdateInstaller.reset(); UpdateInstaller.download(found) })
            }
        }
    }
}

/** A thin bar for the download; [fraction] null while the size isn't known. */
@Composable
private fun UpdateProgress(fraction: Float?) {
    androidx.compose.foundation.layout.Box(
        Modifier.padding(start = TEXT_INSET, end = 14.dp, bottom = 4.dp)
            .fillMaxWidth().height(4.dp)
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(2.dp)).background(fillQuaternary()),
    ) {
        androidx.compose.foundation.layout.Box(
            Modifier.fillMaxWidth(fraction ?: 0.1f).height(4.dp)
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(2.dp)).background(accentKey()),
        )
    }
}
