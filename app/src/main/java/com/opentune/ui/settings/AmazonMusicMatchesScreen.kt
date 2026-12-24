package com.opentune.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import com.opentune.data.MusicRepository
import com.opentune.data.amazon.AmazonMusicUnmatched
import com.opentune.data.model.SearchFilter
import com.opentune.data.model.SearchResult
import com.opentune.data.model.Song
import com.opentune.i18n.Tr
import com.opentune.ui.components.GroupCard
import com.opentune.ui.components.GroupLabel
import com.opentune.ui.components.PageHeader
import com.opentune.ui.theme.Text
import kotlinx.coroutines.launch

/*
 * The songs an Amazon Music import couldn't find, one per row: tap one, look at what
 * YouTube Music offers for it (or type your own search), and pick the song it is.
 * What you pick is saved where Amazon's song would have gone — Liked, its playlists,
 * and every play it had — and comes off the list.
 */

/** Every song still waiting to be matched, and the way into matching one. */
@Composable
internal fun AmazonMusicMatchesScreen(contentPadding: PaddingValues, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    LaunchedEffect(Unit) { AmazonMusicUnmatched.init(context) }
    val items by AmazonMusicUnmatched.items.collectAsState()
    var picking by remember { mutableStateOf<AmazonMusicUnmatched.Item?>(null) }
    val item = picking
    if (item != null) {
        MatchSong(item, contentPadding, onMatched = { picking = null })
        return
    }
    LazyColumn(contentPadding = contentPadding, modifier = Modifier.fillMaxSize()) {
        item { PageHeader("Songs not found", onBack = onBack) }
        if (items.isEmpty()) {
            item {
                GroupCard {
                    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 18.dp)) {
                        Text("Nothing is waiting to be matched.", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                        Text(
                            "An import's songs land here when YouTube Music has nothing of that name, and they stay until one is picked for them.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
            return@LazyColumn
        }
        item {
            GroupCard {
                Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 18.dp)) {
                    Text(
                        Tr.f("{0} songs to match", items.size),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "Tap one to search YouTube Music for it and pick the song it is. Picking it saves it where Amazon had it.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
        item { GroupLabel("Amazon Music had") }
        items(items, key = { it.key }) { missed ->
            Row(
                Modifier.fillMaxWidth().clickable { picking = missed }.padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        missed.title,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        listOfNotNull(missed.artist, missed.source.takeIf { it.isNotEmpty() }).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** One song: what Amazon called it, a search box, and what YouTube Music answers. */
@Composable
private fun MatchSong(item: AmazonMusicUnmatched.Item, contentPadding: PaddingValues, onMatched: () -> Unit) {
    BackHandler(onBack = onMatched)
    var query by rememberSaveable(item.key) { mutableStateOf(listOfNotNull(item.title, item.artist).joinToString(" ")) }
    var results by remember(item.key) { mutableStateOf<List<Song>>(emptyList()) }
    var searching by remember(item.key) { mutableStateOf(false) }
    var searched by remember(item.key) { mutableStateOf(false) }
    var failure by remember(item.key) { mutableStateOf<String?>(null) }
    var matching by remember(item.key) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    suspend fun search(text: String) {
        searching = true
        failure = null
        results = runCatching { MusicRepository.search(text, SearchFilter.SONGS) }
            .onFailure { failure = it.message ?: "Couldn't search YouTube Music" }
            .getOrDefault(emptyList())
            .mapNotNull { (it as? SearchResult.Track)?.song ?: (it as? SearchResult.TopTrack)?.song }
        searching = false
        searched = true
    }

    LaunchedEffect(item.key) { search(query) }

    LazyColumn(contentPadding = contentPadding, modifier = Modifier.fillMaxSize()) {
        item { PageHeader("Match song", onBack = onMatched) }
        item {
            GroupCard {
                Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 18.dp)) {
                    Text(item.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                    Text(
                        listOfNotNull(item.artist, item.album, item.source.takeIf { it.isNotEmpty() }).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Search YouTube Music") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { scope.launch { search(query) } }),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { scope.launch { search(query) } }, enabled = query.isNotBlank() && !searching) {
                    Text("Search")
                }
            }
        }
        when {
            failure != null -> item {
                Text(
                    failure.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
            }
            searching -> item {
                Row(Modifier.fillMaxWidth().padding(20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    com.opentune.ui.theme.AppLoading(Modifier.padding(4.dp))
                    Text("Looking on YouTube Music…", style = MaterialTheme.typography.bodyMedium)
                }
            }
            searched && results.isEmpty() -> item {
                Text(
                    "Nothing of that name. Try it without the artist, or shorter.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
            }
            else -> {
                item { GroupLabel("YouTube Music found") }
                items(results, key = { it.videoId }) { song ->
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = !matching) {
                            if (matching) return@clickable
                            matching = true
                            scope.launch {
                                AmazonMusicUnmatched.match(item, song)
                                onMatched()
                            }
                        }.padding(horizontal = 20.dp, vertical = 12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(song.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                listOfNotNull(song.artist, song.durationText).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}
