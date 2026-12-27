package com.opentune.ui.podcasts

import com.opentune.ui.theme.AppShapes

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.IconButton
import androidx.compose.ui.platform.LocalContext
import com.opentune.data.download.DownloadState
import com.opentune.data.download.Downloads
import com.opentune.data.model.Song
import com.opentune.ui.components.DownloadBadge
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.opentune.data.audiobooks.Audiobooks
import com.opentune.data.audiobooks.Audiobooks.toSong
import com.opentune.data.settings.AppSettings
import com.opentune.i18n.Tr
import com.opentune.ui.browse.CollectionHero
import com.opentune.ui.browse.ListHero
import com.opentune.ui.browse.ListPageList
import com.opentune.ui.browse.ListPageTint
import com.opentune.ui.browse.ListPageWash
import com.opentune.ui.browse.SongActions
import com.opentune.ui.browse.collectionHeroHeight
import com.opentune.ui.components.Artwork
import com.opentune.ui.components.ErrorState
import com.opentune.ui.components.GlassPage
import com.opentune.ui.components.PageBackdropScope
import com.opentune.ui.components.Placeholder
import com.opentune.ui.components.PosterRound
import com.opentune.ui.components.SectionHeader
import com.opentune.ui.components.SongRowPlaceholder
import com.opentune.ui.components.pageButtonFace
import com.opentune.ui.components.pageButtonInk
import com.opentune.ui.components.posterLayout
import com.opentune.ui.components.rememberRubberBand
import com.opentune.ui.library.TopNavBar
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Icon
import com.opentune.ui.theme.Text

/**
 * A book's page, given what has loaded ([page] null while it loads, or after [error]), in the
 * album page's shape: the cover's colours washed down the page, the cover with the book's name,
 * author and length, Resume (or Play), what the book is about, then its chapters.
 */
@Composable
internal fun AudiobookPage(
    id: String,
    page: Audiobooks.BookPage?,
    error: String?,
    at: Audiobooks.Progress?,
    contentPadding: PaddingValues,
    actions: SongActions,
    onBack: () -> Unit,
    onRetry: () -> Unit,
) {
    val listState = rememberLazyListState()
    val band = rememberRubberBand()
    // The cover follows from the book's id, so the page takes its colour before the rest loads.
    val coverUrl = page?.book?.coverUrl ?: Audiobooks.Book(id, "", "").coverUrl
    ListPageTint(coverUrl = coverUrl) {
        PageBackdropScope {
            GlassPage(Modifier.fillMaxSize(), overlay = {
                val density = LocalDensity.current
                val heroPx = with(density) { collectionHeroHeight().roundToPx() }
                val barPx = with(density) { 56.dp.roundToPx() }
                val pastHero by remember(listState, heroPx, barPx) {
                    derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > heroPx - barPx }
                }
                TopNavBar(page?.book?.title ?: "Audiobook", pastHero, onBack)
            }) {
                // The cover's colours behind the page, as Settings ask for them on album pages.
                ListPageWash()
                if (page == null && error != null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { ErrorState(error, onRetry = onRetry) }
                } else {
                    BookList(page, coverUrl, at, contentPadding, actions, listState, band)
                }
            }
        }
    }
}

@Composable
private fun BookList(
    page: Audiobooks.BookPage?,
    coverUrl: String,
    at: Audiobooks.Progress?,
    contentPadding: PaddingValues,
    actions: SongActions,
    listState: androidx.compose.foundation.lazy.LazyListState,
    band: com.opentune.ui.components.RubberBandOverscroll,
) {
    val songs = remember(page) { page?.let { p -> p.chapters.map { it.toSong(p.book) } }.orEmpty() }
    val saved = at?.takeUnless { it.finished }
    val resumeIndex = page?.let { saved?.resumeIndex(it.chapters.map(Audiobooks.Chapter::id)) }
    val play: (Int) -> Unit = { i -> if (page != null && songs.isNotEmpty()) actions.playAll(songs, i, false, page.book.title) }
    ListPageList(
        state = listState,
        band = band,
        contentPadding = PaddingValues(bottom = contentPadding.calculateBottomPadding() + 16.dp),
        modifier = Modifier.fillMaxSize(),
        header = {
            if (page == null) {
                // The hero's shape while the book loads: its cover, then its name, counts and button.
                ListHero(cover = { m -> Artwork(coverUrl, m, RectangleShape) }, band = band, listState = listState) {
                    Placeholder(Modifier.width(220.dp).height(28.dp))
                    Placeholder(Modifier.padding(top = 10.dp).width(140.dp).height(16.dp))
                    Placeholder(Modifier.padding(top = 20.dp).fillMaxWidth().height(56.dp), CircleShape)
                    Spacer(Modifier.height(16.dp))
                }
            } else {
                val resume = resumeIndex?.let { i ->
                    val chapter = page.chapters[i]
                    // The player picks a chapter up where it was left only past its first seconds (see Audiobooks.resumeAt).
                    val from = saved?.positionFor(chapter.id, minMs = RESUME_FROM_MS) ?: 0L
                    Resume(i + 1, (chapter.durationMs - from).takeIf { chapter.durationMs > 0 && it > 0 })
                }
                CollectionHero(
                    title = page.book.title,
                    subtitle = page.book.author,
                    explicit = false,
                    meta = bookMeta(page),
                    thumbnailUrl = coverUrl,
                    fallbackCover = null,
                    band = band,
                    listState = listState,
                    // No kind word in the Poster layout's counts, and plain words, not spaced capitals:
                    // "7 chapters · 1 hr 12 min" reads as a fact about the book, on one line.
                    kind = null,
                    countsInCaps = false,
                    buttons = {
                        AudiobookPlayRow(
                            resume = resume,
                            enabled = songs.isNotEmpty(),
                            onPlay = { play(resumeIndex ?: 0) },
                            onRestart = { play(0) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                )
            }
        },
    ) {
        if (page == null) {
            items(6) { SongRowPlaceholder() }
            return@ListPageList
        }
        page.description?.takeIf { it.isNotBlank() }?.let { text -> item(key = "about") { AboutBook(text) } }
        if (songs.isNotEmpty()) item(key = "book-download") {
            val context = LocalContext.current
            val selection by remember(songs) { Downloads.selections(songs) }
                .collectAsState(remember(songs) { Downloads.currentSelection(songs) })
            val count = selection.complete.size
            val active = selection.active.isNotEmpty()
            val complete = count == songs.size
            androidx.compose.material3.TextButton(
                onClick = {
                    if (active) Downloads.cancelAll(context, songs) else Downloads.enqueueAll(context, songs)
                },
                enabled = !complete,
                modifier = Modifier.padding(horizontal = 16.dp),
            ) {
                val label = if (complete) "Downloaded" else if (active) "Cancel downloads" else "Download all"
                Text(Tr.t(label) + " · $count/${songs.size}")
            }
        }
        item(key = "chapters") { ChaptersHeading() }
        val numbered = !chaptersCarryNumbers(page.chapters.map { it.title })
        itemsIndexed(page.chapters, key = { _, c -> c.id }) { i, c ->
            ChapterRow(
                position = i + 1,
                chapter = c,
                song = songs[i],
                numbered = numbered,
                current = actions.currentVideoId == c.id,
                leftAt = saved?.positionFor(c.id),
                onClick = { play(i) },
            )
        }
    }
}

/** Where a book was left: the chapter's place in the book, and how much of it is still to hear (null when its length isn't known). */
private class Resume(val chapter: Int, val leftMs: Long?)

/** Before this far in, a chapter starts again from its beginning (as Audiobooks.resumeAt has it). */
private const val RESUME_FROM_MS = 15_000L

/** "7 chapters • 1h 12m": how many chapters and how long they run, as album pages count their songs. */
internal fun bookMeta(page: Audiobooks.BookPage): String {
    val n = page.chapters.size
    val count = when (n) {
        0 -> null
        1 -> Tr.t("1 chapter")
        else -> Tr.f("{0} chapters", n)
    }
    val total = page.chapters.sumOf { it.durationMs.coerceAtLeast(0) } / 1000
    val length = when {
        total <= 0 -> page.book.runtime
        total >= 3600 -> "${total / 3600}h ${(total % 3600) / 60}m"
        else -> "${(total / 60).coerceAtLeast(1)}m"
    }
    return listOfNotNull(count, length).joinToString(" • ")
}

/**
 * Resume (or Play), and once the book is started a round button to play it from the start.
 * The album page's buttons: a light pill beside round glass in the Classic layout, a glass
 * pill in the Poster layout, or the page's accent where Settings › Page buttons ask for it.
 */
@Composable
private fun AudiobookPlayRow(resume: Resume?, enabled: Boolean, onPlay: () -> Unit, onRestart: () -> Unit, modifier: Modifier = Modifier) {
    val label = if (resume != null) Tr.f("Resume chapter {0}", resume.chapter) else Tr.t("Play")
    val left = resume?.leftMs?.let { Tr.f("{0} left", clock(it)) }
    val restart = ImageVector.vectorResource(AppIcons.RestartAlt)
    if (posterLayout()) {
        Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
            val ink = pageButtonInk()
            Row(
                Modifier.weight(1f, fill = false).height(56.dp).graphicsLayer { alpha = if (enabled) 1f else 0.4f }
                    .pageButtonFace(AppShapes.extraLarge, poster = true)
                    .clickable(enabled = enabled, role = Role.Button, onClick = onPlay)
                    .padding(horizontal = 24.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(ImageVector.vectorResource(AppIcons.PlayArrow), null, Modifier.size(24.dp), tint = ink)
                Spacer(Modifier.width(10.dp))
                PlayLabel(label, left, ink)
            }
            if (resume != null) PosterRound(restart, "Play from the start", enabled = enabled, onClick = onRestart)
        }
        return
    }
    val colors = MaterialTheme.colorScheme
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        if (resume != null) Box(
            Modifier.size(56.dp).pageButtonFace(CircleShape, poster = false)
                .clickable(enabled = enabled, role = Role.Button, onClick = onRestart),
            contentAlignment = Alignment.Center,
        ) { Icon(restart, "Play from the start", tint = pageButtonInk()) }
        Button(
            onClick = onPlay,
            enabled = enabled,
            modifier = Modifier.weight(1f).height(56.dp),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp),
            colors = ButtonDefaults.buttonColors(containerColor = colors.onSurface, contentColor = colors.surface),
        ) {
            Icon(ImageVector.vectorResource(AppIcons.PlayArrow), null)
            Spacer(Modifier.width(8.dp))
            PlayLabel(label, left, LocalContentColor.current)
        }
    }
}

/** "Resume chapter 3" over "6:24 left", or "Play" alone. */
@Composable
private fun PlayLabel(label: String, left: String?, ink: Color) {
    Column(verticalArrangement = Arrangement.Center) {
        Text(label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (left != null) Text(left, style = MaterialTheme.typography.labelMedium, color = ink.copy(alpha = 0.72f), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** What the book is about: three lines, then More for the rest (and Less to fold it again). */
@Composable
private fun AboutBook(text: String) {
    val still = AppSettings.ui.collectAsState().value.reduceAnimation
    var expanded by rememberSaveable { mutableStateOf(false) }
    var clipped by remember { mutableStateOf(false) }
    // Open, a blank line between paragraphs is kept (never more than one in a row). Folded, the
    // lines run on into one another, so the three shown are full ones and the cut falls mid-line,
    // not after a line that already ended.
    val open = remember(text) { text.trim().replace(Regex("""\n{3,}"""), "\n\n") }
    val folded = remember(text) { text.trim().replace(Regex("""\s*\n\s*"""), " ") }
    Column(Modifier.fillMaxWidth().padding(top = 4.dp)) {
        Text(
            if (expanded) open else folded,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = if (expanded) Int.MAX_VALUE else ABOUT_LINES,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (!expanded) clipped = it.hasVisualOverflow },
            modifier = Modifier.padding(horizontal = 20.dp).then(if (still) Modifier else Modifier.animateContentSize()),
        )
        if (clipped || expanded) {
            // In line with the words it opens, in their own ink a weight up: part of the text, not a loose link.
            Text(
                if (expanded) "Less" else "More",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(start = 8.dp).clip(AppShapes.small)
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .heightIn(min = 40.dp).padding(horizontal = 12.dp).wrapContentHeight(Alignment.CenterVertically),
            )
        }
    }
}

private const val ABOUT_LINES = 3

/**
 * "Chapters" over the list: the app's section heading in the Classic layout. In the Poster
 * layout the hero already closes on a hairline, so the heading is set plain, with no second
 * rule and no spaced capitals stacked under the counts.
 */
@Composable
private fun ChaptersHeading() {
    if (!posterLayout()) { SectionHeader("Chapters"); return }
    Text(
        "Chapters",
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 22.dp, bottom = 6.dp),
    )
}

/**
 * One chapter: its place in the book (left out where the chapters' own names carry their
 * numbers, "1 Laying Plans"), its name over up to two lines, how far it was heard when it's the
 * chapter the book was left in, and its length in a column of its own the name never runs into.
 */
@Composable
private fun ChapterRow(position: Int, chapter: Audiobooks.Chapter, song: Song, numbered: Boolean, current: Boolean, leftAt: Long?, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp).heightIn(min = 40.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (numbered) {
            Box(Modifier.width(28.dp), contentAlignment = Alignment.Center) {
                Text("$position", style = MaterialTheme.typography.titleMedium, color = if (current) colors.primary else colors.onSurfaceVariant, maxLines = 1)
            }
            Spacer(Modifier.width(14.dp))
        } else if (current) {
            Icon(ImageVector.vectorResource(AppIcons.GraphicEq), "Now playing", Modifier.padding(end = 12.dp).size(20.dp), tint = colors.primary)
        }
        Column(Modifier.weight(1f)) {
            Text(
                chapter.title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (current) FontWeight.SemiBold else null,
                color = if (current) colors.primary else colors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (leftAt != null) {
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (chapter.durationMs > 0) {
                        // One continuous bar, as episode rows and the player draw how far it got.
                        ListenBar((leftAt.toFloat() / chapter.durationMs).coerceIn(0f, 1f), Modifier.width(64.dp))
                        Spacer(Modifier.width(10.dp))
                    }
                    Text(Tr.f("Left at {0}", clock(leftAt)), style = MaterialTheme.typography.labelMedium, color = colors.primary, maxLines = 1)
                }
            }
        }
        if (chapter.durationMs > 0) {
            Spacer(Modifier.width(16.dp))
            Text(
                clock(chapter.durationMs),
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
            )
        }
        ChapterDownload(song)
    }
}

@Composable
private fun ChapterDownload(song: Song) {
    val context = LocalContext.current
    val id = song.videoId
    val entry by remember(id) { Downloads.entry(id) }.collectAsState(Downloads.entryNow(id))
    val state = entry?.state
    val label = when (state) {
        null -> "Download"
        DownloadState.DONE -> "Remove download"
        DownloadState.FAILED -> "Retry download"
        else -> "Cancel download"
    }
    IconButton(onClick = {
        when (state) {
            null -> Downloads.enqueue(context, song)
            DownloadState.FAILED -> Downloads.retry(context, id)
            else -> Downloads.remove(context, id)
        }
    }, modifier = Modifier.semantics { contentDescription = Tr.t(label) }) {
        if (state == null) Icon(ImageVector.vectorResource(AppIcons.Download), null)
        else DownloadBadge(state, entry?.progress ?: 0f)
    }
}

/**
 * Whether the chapters' own names carry their numbers ("1 Laying Plans - 2 Waging War",
 * "Chapter 3: The Storm", "04 - Fog", "IV. The Mill"): a number of the page's own beside
 * each would then say the same thing twice, or, where one file holds two chapters, contradict it.
 */
internal fun chaptersCarryNumbers(titles: List<String>): Boolean {
    if (titles.isEmpty()) return false
    return titles.count { NUMBERED_TITLE.containsMatchIn(it) } * 2 >= titles.size
}

private val NUMBERED_TITLE = Regex(
    """^\s*(?:(?:chapter|chap\.|ch\.|part|book|section|letter|canto|act)\s*)?(?:\d+(?=[\s.:)\-–—]|$)|[IVXLC]+(?=[.:)]|\s+[-–—]))""",
    RegexOption.IGNORE_CASE,
)

private fun clock(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
