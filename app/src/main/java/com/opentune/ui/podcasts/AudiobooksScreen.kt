package com.opentune.ui.podcasts

import com.opentune.ui.theme.AppShapes

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import com.opentune.ui.theme.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.opentune.ui.theme.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.opentune.data.audiobooks.Audiobooks
import com.opentune.ui.browse.SongActions
import com.opentune.ui.components.Artwork
import com.opentune.ui.components.ErrorState
import com.opentune.ui.components.PageHeader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.opentune.ui.theme.AppIcons

/**
 * The tile on the Podcasts tab that opens Audiobooks, beside the podcast library's: a book's
 * warm colours on its mark, and the covers of the books started.
 */
@Composable
internal fun AudiobooksEntry(started: List<Audiobooks.Progress>, wide: Boolean, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    com.opentune.ui.library.LeadTile(
        com.opentune.ui.library.LibraryShortcut(
            ImageVector.vectorResource(AppIcons.MenuBook),
            "Audiobooks",
            if (started.isEmpty()) com.opentune.i18n.Tr.t("Classics, read aloud") else com.opentune.i18n.Tr.f("{0} started", started.size),
            onOpen,
        ),
        covers = started.map { Audiobooks.Book(it.bookId, it.title, it.author).coverUrl },
        modifier = modifier,
        wide = wide,
        badge = androidx.compose.ui.graphics.Brush.linearGradient(listOf(BOOK_AMBER, BOOK_EMBER)),
        onBadge = Color.White,
        wash = BOOK_AMBER,
    )
}

/** Audiobooks' own colours, as Liked Music has its own: a lamp-lit amber that warms to ember. */
private val BOOK_AMBER = Color(0xFFE39A2D)
private val BOOK_EMBER = Color(0xFFD9583B)

/**
 * Audiobooks: the most listened-to LibriVox books, a search, and the books
 * started, to carry on with.
 */
@Composable
fun AudiobooksScreen(contentPadding: PaddingValues, onBack: () -> Unit, onOpenBook: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var books by remember { mutableStateOf<List<Audiobooks.Book>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    val progress by Audiobooks.progress.collectAsState()
    val started = remember(progress) { Audiobooks.inProgress() }
    LaunchedEffect(query, attempt) {
        books = null; error = null
        if (query.isNotBlank()) delay(350)
        try {
            books = Audiobooks.search(query.ifBlank { null })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "Couldn't reach the Internet Archive"
        }
    }
    LazyColumn(contentPadding = contentPadding, modifier = Modifier.fillMaxSize()) {
        item { PageHeader("Audiobooks", onBack = onBack) }
        item {
            TextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Title or author") },
                leadingIcon = { Icon(ImageVector.vectorResource(AppIcons.Search), null) },
                trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(ImageVector.vectorResource(AppIcons.Close), "Clear") } },
                singleLine = true,
                shape = AppShapes.extraLarge,
                colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        if (query.isBlank() && started.isNotEmpty()) {
            item { SectionTitle("Continue listening") }
            item {
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(started, key = { it.bookId }) { p ->
                        BookCard(Audiobooks.Book(p.bookId, p.title, p.author), Modifier.width(132.dp)) { onOpenBook(p.bookId) }
                    }
                }
            }
        }
        item { SectionTitle(if (query.isBlank()) "Most listened to" else "Books") }
        val list = books
        when {
            error != null -> item { ErrorState(error!!, onRetry = { attempt++ }, modifier = Modifier.padding(top = 24.dp)) }
            list == null -> item { Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { com.opentune.ui.theme.AppLoading() } }
            list.isEmpty() -> item { Text("No books found", Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            else -> items(list, key = { it.id }) { book -> BookRow(book) { onOpenBook(book.id) } }
        }
        item {
            Text(
                "Free public-domain books read by LibriVox volunteers, played from the Internet Archive.",
                Modifier.padding(24.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 8.dp), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
}

@Composable
private fun BookCard(book: Audiobooks.Book, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Column(modifier.clickable(onClick = onClick)) {
        Artwork(book.coverUrl, Modifier.fillMaxWidth().height(132.dp), AppShapes.small)
        Text(book.title, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(book.author, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun BookRow(book: Audiobooks.Book, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Artwork(book.coverUrl, Modifier.size(64.dp), AppShapes.small)
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(book.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(book.author, book.runtime?.let { com.opentune.i18n.Tr.f("{0} long", it) }).joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A book: its cover, what it's about, and its chapters; plays from where it was left. */
@Composable
fun AudiobookScreen(id: String, contentPadding: PaddingValues, actions: SongActions, onBack: () -> Unit) {
    var page by remember { mutableStateOf<Audiobooks.BookPage?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    val progress by Audiobooks.progress.collectAsState()
    LaunchedEffect(id, attempt) {
        error = null
        try {
            page = Audiobooks.book(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "Couldn't reach the Internet Archive"
        }
    }
    AudiobookPage(id, page, error, progress[id], contentPadding, actions, onBack, onRetry = { attempt++ })
}

