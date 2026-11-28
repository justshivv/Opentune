package com.opentune.ui.settings

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.opentune.ui.components.GroupCard
import com.opentune.ui.components.GroupLabel
import com.opentune.ui.components.PageHeader
import com.opentune.ui.components.launchSafely
import com.opentune.ui.theme.Text

/*
 * What Amazon Music's Personal Data backup is, how to ask Amazon for it, and what of it
 * OpenTune would bring over, with the archive picker and a way back to the account page.
 */

/** How to ask Amazon for the archive. Each step: what you do, then what it means. */
private val REQUEST_STEPS = listOf(
    "Sign in:" to "Go to your Amazon account's Request your data page and sign in.",
    "Select your data:" to "Choose the data category you want (such as Amazon Music history) or select the option to request all your data.",
    "Submit:" to "Select Submit Request.",
    "Confirm by email:" to "Open the confirmation email from Amazon and click the validation link to finalize your request.",
    "Download:" to "Wait for Amazon to prepare the archive—which can take anywhere from a couple of hours to several weeks—and download it using the secure link sent to your email.",
)

/** What arrives in it, so nobody starts the wait thinking it's a playlist file. */
private val EXPORT_NOTES = listOf(
    "File format:" to "Your export typically arrives in structured files (often CSVs inside zip archives) and can be large, so make sure you have enough free storage space.",
    "Playback details:" to "Amazon Music exports generally include playback timestamps, track and artist identifiers (ASINs), listen duration, device type, territory, shuffle status, and playback stop reasons.",
)

/** The only things an import reads: never the account, addresses or payment details in the same archive. */
private val IMPORTED = listOf(
    "Listening History",
    "Followed Artists and Accounts",
    "On-Demand Playlists",
    "Playlist Metadata",
    "Playlists",
    "Saved Music",
)

/**
 * Amazon Music's instructions page: how to request the backup from Amazon, what the export
 * holds, what an import would take from it, and the buttons that leave or start it.
 */
@Composable
internal fun AmazonMusicImportScreen(contentPadding: PaddingValues, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    var chosen by remember { mutableStateOf<String?>(null) }
    val archive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        chosen = uri.lastPathSegment?.substringAfterLast('/') ?: uri.toString()
    }
    LazyColumn(contentPadding = contentPadding, modifier = Modifier.fillMaxSize()) {
        item { PageHeader("Amazon Music", onBack = onBack) }
        item {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 4.dp)) {
                ServiceMark(ServiceKind.AmazonMusic, 44.dp)
                Spacer(Modifier.width(16.dp))
                Text(
                    "Import Amazon Music metadata from Personal Data backup",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item { GroupLabel("Steps to Request Your Data") }
        item { GroupCard { NoteColumn { REQUEST_STEPS.forEach { (lead, text) -> Bullet(lead, text) } } } }
        item { GroupLabel("What to Expect in the Export") }
        item { GroupCard { NoteColumn { EXPORT_NOTES.forEach { (lead, text) -> Bullet(lead, text) } } } }
        item { GroupLabel("What's imported") }
        item {
            GroupCard {
                NoteColumn {
                    Text(
                        "Your personal information is not imported. Only these come over:",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    IMPORTED.forEach { Text("•  $it", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp)) }
                }
            }
        }
        item {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(onClick = onBack, modifier = Modifier.weight(1f)) { Text("Back") }
                Button(
                    onClick = { archive.launchSafely(context, arrayOf("application/zip", "application/x-zip-compressed", "*/*")) },
                    modifier = Modifier.weight(1f),
                ) { Text("Import metadata") }
            }
        }
        chosen?.let { name ->
            item {
                Text(
                    "Chosen: $name. Nothing is read from it yet: the import itself isn't built.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                )
            }
        }
    }
}

/** The inside of one card: a column with air around the prose. */
@Composable
private fun NoteColumn(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 18.dp)) { content() }
}

/** One bullet: the step or column in bold, then what it means. */
@Composable
private fun Bullet(lead: String, text: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text("•", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(10.dp))
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(lead) }
                append(" ")
                append(text)
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
