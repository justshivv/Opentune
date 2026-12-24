package com.opentune.ui.settings

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.opentune.data.amazon.AmazonMusicImport
import com.opentune.data.amazon.AmazonMusicMatches
import com.opentune.data.amazon.AmazonMusicUnmatched
import com.opentune.data.history.History
import com.opentune.i18n.Tr
import com.opentune.ui.components.GroupCard
import com.opentune.ui.components.GroupLabel
import com.opentune.ui.components.PageHeader
import com.opentune.ui.components.launchSafely
import com.opentune.ui.theme.Text

/*
 * What Amazon Music's Personal Data backup is, how to ask Amazon for it, and what of it
 * OpenTune brings over, with the archive picker, the import's progress and a way back.
 */

/** Amazon's Request your data page: the form most accounts need, without hunting for it. */
private const val DATA_REQUESTS_URL = "https://www.amazon.com/hz/privacy-central/data-requests/preview.html"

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
 * holds, what an import takes from it, and the buttons that leave or start it. While an
 * import runs, its progress and then its result take the buttons' place.
 */
@Composable
internal fun AmazonMusicImportScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    onOpenMatches: () -> Unit = {},
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    LaunchedEffect(Unit) { AmazonMusicUnmatched.init(context) }
    val progress by AmazonMusicImport.progress.collectAsState()
    // What the last import couldn't find and nobody has matched yet.
    val waiting by AmazonMusicUnmatched.items.collectAsState()
    var confirmForget by remember { mutableStateOf(false) }
    // The two things an import changes beyond the archive, said before it starts.
    var confirmImport by remember { mutableStateOf(false) }
    val archive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        AmazonMusicImport.start(context, uri)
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
        val state = progress
        if (state != null) {
            item { GroupLabel(if (state.finished) "Imported" else "Importing") }
            item { GroupCard { ImportState(state, onCancel = AmazonMusicImport::cancel, onDone = AmazonMusicImport::dismiss, onOpenMatches = onOpenMatches) } }
            if (!state.finished) {
                // The reference below the progress is worth reading while the lookup runs.
                item { GroupLabel("While it runs") }
                item { GroupCard { NoteColumn { Bullet("Each song", "is looked up on YouTube Music by its name, and by its length where Amazon names no artist. Amazon's own identifiers don't exist on YouTube Music, so this takes a few minutes.") } } }
            }
        } else {
            item { GroupLabel("Steps to Request Your Data") }
            item {
                GroupCard {
                    NoteColumn {
                        Text(
                            "Open the page",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            DATA_REQUESTS_URL.removePrefix("https://"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 4.dp).clickable { runCatching { uri.openUri(DATA_REQUESTS_URL) } },
                        )
                        REQUEST_STEPS.forEach { (lead, text) -> Bullet(lead, text) }
                    }
                }
            }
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
                        IMPORTED.forEach { Text("•  ${Tr.t(it)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp)) }
                        Text(
                            Tr.f(
                                "Your listening history keeps its newest {0} plays, so a longer Amazon history can drop older plays, including ones already here.",
                                number(History.MAX_RECORDS),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 10.dp),
                        )
                    }
                }
            }
            if (waiting.isNotEmpty()) {
                item { GroupLabel("Last import") }
                item {
                    GroupCard {
                        NoteColumn {
                            Text(
                                if (waiting.size == 1) Tr.t("1 song wasn't found and is still waiting.")
                                else Tr.f("{0} songs weren't found and are still waiting.", number(waiting.size)),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                "Pick the YouTube Music song for each one, and it goes where Amazon had it.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                            TextButton(
                                onClick = onOpenMatches,
                                contentPadding = PaddingValues(start = 0.dp, top = 10.dp, end = 0.dp, bottom = 0.dp),
                            ) { Text("Review and match") }
                        }
                    }
                }
            }
            // What the two files hold, and a way to let it go: they're only there to save
            // searching again, so nothing the import brought in goes with them.
            item { GroupLabel("Saved on this phone") }
            item {
                GroupCard {
                    NoteColumn {
                        Text(
                            "What earlier imports matched, and the songs still waiting, are kept so a repeat import doesn't search again.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            "Deleting them changes nothing you can hear: your plays, liked songs and playlists stay.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                        if (confirmForget) {
                            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    onClick = {
                                        AmazonMusicMatches.clear()
                                        AmazonMusicUnmatched.clear()
                                        confirmForget = false
                                    },
                                    contentPadding = PaddingValues(start = 0.dp, top = 6.dp, end = 8.dp, bottom = 0.dp),
                                ) { Text("Delete both", color = MaterialTheme.colorScheme.error) }
                                TextButton(
                                    onClick = { confirmForget = false },
                                    contentPadding = PaddingValues(start = 0.dp, top = 6.dp, end = 0.dp, bottom = 0.dp),
                                ) { Text("Keep") }
                            }
                        } else {
                            TextButton(
                                onClick = { confirmForget = true },
                                contentPadding = PaddingValues(start = 0.dp, top = 10.dp, end = 0.dp, bottom = 0.dp),
                            ) { Text("Delete what's kept") }
                        }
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
                        onClick = { confirmImport = true },
                        modifier = Modifier.weight(1f),
                    ) { Text("Import metadata") }
                }
            }
        }
    }
    if (confirmImport) {
        AlertDialog(
            onDismissRequest = { confirmImport = false },
            title = { Text("Before you import") },
            text = {
                Column {
                    Text(
                        "Liked songs are added to your liked songs here and sync to the YouTube Music account you're signed in to.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "A playlist with the same name as one already here is brought up to date rather than made a second time, so its songs end up in one list.",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmImport = false
                    archive.launchSafely(context, arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
                }) { Text("Import") }
            },
            dismissButton = { TextButton(onClick = { confirmImport = false }) { Text("Cancel") } },
        )
    }
}

/** Where the import is, then what it brought over. */
@Composable
private fun ImportState(
    state: AmazonMusicImport.Progress,
    onCancel: () -> Unit,
    onDone: () -> Unit,
    onOpenMatches: () -> Unit,
) {
    NoteColumn {
        Text(state.phase, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
        val failure = state.error
        val summary = state.summary
        when {
            failure != null -> Text(failure, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
            summary != null -> ImportSummary(summary, onOpenMatches)
            else -> {
                val fraction = if (state.total > 0) state.done.toFloat() / state.total else null
                if (fraction != null) {
                    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
                }
                Text(
                    if (state.total > 0) Tr.f("{0} of {1} · {2} found", number(state.done), number(state.total), number(state.found)) else "Reading the archive…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (state.finished) {
                Button(onClick = onDone, modifier = Modifier.weight(1f)) { Text("Done") }
            } else {
                OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) { Text("Cancel") }
            }
        }
    }
}

/** What came over, line by line, with what Amazon had that YouTube Music didn't. */
@Composable
private fun ImportSummary(summary: AmazonMusicImport.Summary, onOpenMatches: () -> Unit) {
    var showMissed by remember { mutableStateOf(false) }
    val lines = buildList {
        add(Tr.f("{0} added to liked songs", count(summary.likes, "1 song", "{0} songs")) + missed(summary.likesMissed))
        add(Tr.f("{0} added to {1}", count(summary.playlistSongs, "1 song", "{0} songs"), count(summary.playlists, "1 playlist", "{0} playlists")) + missed(summary.playlistMissed))
        add(count(summary.artists, "1 artist followed", "{0} artists followed") + missed(summary.artistsMissed))
        add(Tr.f("{0} from your listening history", count(summary.plays, "1 play", "{0} plays")) + missed(summary.playsMissed))
    }
    lines.forEachIndexed { i, line ->
        Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = if (i == 0) 10.dp else 6.dp))
    }
    if (summary.playlistsSkipped > 0) {
        Text(
            if (summary.playlistsSkipped == 1) Tr.t("1 playlist kept in step with Spotify was left whole: its songs follow Spotify, not an import.")
            else Tr.f("{0} playlists kept in step with Spotify were left whole: their songs follow Spotify, not an import.", number(summary.playlistsSkipped)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 10.dp),
        )
    }
    if (summary.skipped > 0) {
        Text(
            if (summary.skipped == 1) Tr.t("1 one-word title was left alone: on its own it finds covers, not the song.")
            else Tr.f("{0} one-word titles were left alone: on their own they find covers, not the song.", number(summary.skipped)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 10.dp),
        )
    }
    if (summary.playsTrimmed > 0) {
        Text(
            if (summary.playsTrimmed == 1) Tr.f("1 older play was dropped: your history keeps its newest {0}.", number(History.MAX_RECORDS))
            else Tr.f("{0} older plays were dropped: your history keeps its newest {1}.", number(summary.playsTrimmed), number(History.MAX_RECORDS)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 10.dp),
        )
    }
    if (summary.albums > 0) {
        Text(
            if (summary.albums == 1) Tr.t("The followed album stayed behind: artists can be followed, albums can't.")
            else Tr.f("The {0} followed albums stayed behind: artists can be followed, albums can't.", number(summary.albums)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 10.dp),
        )
    }
    // Which songs stayed behind, so a wrong or missing match can be seen rather than guessed at.
    if (summary.missed.isNotEmpty()) {
        TextButton(onClick = { showMissed = !showMissed }, contentPadding = PaddingValues(start = 0.dp, top = 8.dp, end = 0.dp, bottom = 0.dp)) {
            Text(if (showMissed) Tr.t("Hide what wasn't found") else Tr.f("See the {0} that weren't found", number(summary.missed.size)))
        }
        Row(Modifier.fillMaxWidth()) {
            TextButton(onClick = onOpenMatches, contentPadding = PaddingValues(start = 0.dp, top = 0.dp, end = 0.dp, bottom = 0.dp)) {
                Text("Match them by hand")
            }
        }
        if (showMissed) {
            summary.missed.take(200).forEach {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
            }
            if (summary.missed.size > 200) {
                Text(Tr.f("…and {0} more", number(summary.missed.size - 200)), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
            }
        }
    }
}

private fun number(n: Int): String = java.text.NumberFormat.getIntegerInstance().format(n)

/** [n] as the words for it: the singular where there is one, else the plural template filled in. */
private fun count(n: Int, one: String, many: String): String = if (n == 1) Tr.t(one) else Tr.f(many, number(n))

/** How many of a thing YouTube Music didn't have, said after what did come over. */
private fun missed(n: Int): String = if (n == 0) "" else " " + Tr.f("({0} not found)", number(n))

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
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(Tr.t(lead)) }
                append(" ")
                append(Tr.t(text))
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
