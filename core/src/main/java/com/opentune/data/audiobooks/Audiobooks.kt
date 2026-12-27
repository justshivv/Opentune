package com.opentune.data.audiobooks

import android.net.Uri
import com.opentune.data.Http
import com.opentune.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Free audiobooks: LibriVox's recordings of public-domain books, read by
 * volunteers, as kept by the Internet Archive (some 22,000 of them). A book
 * is one Archive item; each chapter is one of its MP3 files, played straight
 * from the Archive. A chapter's id names the book and the file
 * (`book:<item>/<file>`), so where it plays from never needs storing.
 */
object Audiobooks {
    private const val PREFIX = "book:"
    private const val COLLECTION = "librivoxaudio"
    private const val ARCHIVE = "https://archive.org"

    data class Book(val id: String, val title: String, val author: String, val runtime: String? = null) {
        val coverUrl: String get() = "$ARCHIVE/services/img/$id"
    }

    data class Chapter(val id: String, val number: Int, val title: String, val durationMs: Long)

    data class BookPage(val book: Book, val description: String?, val readers: String?, val chapters: List<Chapter>)

    fun isChapter(id: String) = id.startsWith(PREFIX)

    // ---- Where each book is up to ----------------------------------------------

    /** How far into a book: the chapter, the place in it, and the book's name for the shelf. */
    data class Progress(
        val bookId: String,
        val chapterId: String,
        val positionMs: Long,
        val updatedAt: Long,
        val title: String,
        val author: String,
        val lastChapterId: String? = null,
        val finished: Boolean = false,
        val chapterEnded: Boolean = false,
        val chapterDurationMs: Long = 0L,
    ) {
        /** Resume after an end-of-track stop, even if playback never transitioned. */
        fun resumeIndex(ids: List<String>): Int? {
            if (finished) return null
            val index = ids.indexOf(chapterId)
            if (index < 0) return null
            return (if (chapterEnded) index + 1 else index).takeIf { it in ids.indices }
        }

        fun positionFor(chapterId: String, minMs: Long = 0): Long? = positionMs.takeIf {
            this.chapterId == chapterId && !finished && !chapterEnded &&
                it > minMs && (chapterDurationMs <= 0 || it < chapterDurationMs)
        }
    }

    private val chapterOrder = object : LinkedHashMap<String, List<String>>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?): Boolean = size > MAX_BOOKS
    }

    internal fun rememberChapters(bookId: String, chapters: List<Chapter>) = synchronized(chapterOrder) {
        if (chapters.isEmpty()) return@synchronized
        chapterOrder[bookId] = chapters.sortedWith(compareBy<Chapter> { it.number }.thenBy { it.id }).map { it.id }.distinct()
        val order = JSONArray()
        for ((id, ids) in chapterOrder) order.put(JSONObject().put("book", id).put("chapters", JSONArray(ids)))
        orders?.edit()?.putString("chapter-order", order.toString())?.apply()
        Unit
    }

    internal fun savedOrder(bookId: String): List<String> =
        synchronized(chapterOrder) { chapterOrder[bookId] }.orEmpty()

    internal fun nextChapter(progress: Progress): String? {
        if (!progress.chapterEnded || progress.finished) return null
        val ids = synchronized(chapterOrder) { chapterOrder[progress.bookId] } ?: return null
        return progress.resumeIndex(ids)?.let(ids::get)
    }

    internal fun orderChapters(bookId: String, ids: List<String>): List<String> {
        val known = synchronized(chapterOrder) { chapterOrder[bookId] }.orEmpty()
        val available = ids.toSet()
        val ranked = known.filter { it in available }
        // Older downloads may never have opened the book page. Sort the filename
        // naturally in that case, so the tenth chapter follows the ninth.
        val unknown = (available - ranked.toSet()).associateWith { id ->
            filenameParts.findAll(id.substringAfterLast('/').lowercase(java.util.Locale.ROOT)).map { it.value }.toList()
        }
        val remaining = unknown.keys.sortedWith { a, b ->
            val left = unknown.getValue(a)
            val right = unknown.getValue(b)
            var order = 0
            for (index in 0 until minOf(left.size, right.size)) {
                val first = left[index]
                val second = right[index]
                order = if (first.first() in '0'..'9' && second.first() in '0'..'9') {
                    val n = first.trimStart('0')
                    val m = second.trimStart('0')
                    n.length.compareTo(m.length).takeIf { it != 0 } ?: n.compareTo(m)
                } else first.compareTo(second)
                if (order != 0) break
            }
            order.takeIf { it != 0 } ?: left.size.compareTo(right.size).takeIf { it != 0 } ?: a.compareTo(b)
        }
        return ranked + remaining
    }

    private val filenameParts = Regex("[0-9]+|[^0-9]+")

    private var prefs: android.content.SharedPreferences? = null
    /** The books' chapters, in order. */
    private var orders: android.content.SharedPreferences? = null
    private val _progress = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Progress>>(emptyMap())
    val progress: kotlinx.coroutines.flow.StateFlow<Map<String, Progress>> = _progress

    fun init(context: android.content.Context) {
        val p = context.getSharedPreferences("audiobooks", android.content.Context.MODE_PRIVATE)
        prefs = p
        // A file of its own: the progress is saved every few seconds as a book plays, and each save writes its whole file.
        val o = context.getSharedPreferences("audiobook-chapters", android.content.Context.MODE_PRIVATE)
        orders = o
        p.getString("chapter-order", null)?.let { old ->
            if (!o.contains("chapter-order")) o.edit().putString("chapter-order", old).apply()
            p.edit().remove("chapter-order").apply()
        }
        synchronized(chapterOrder) {
            chapterOrder.clear()
            runCatching {
                val saved = JSONArray(o.getString("chapter-order", "[]"))
                for (i in 0 until saved.length()) {
                    val row = saved.getJSONObject(i)
                    val chapters = row.getJSONArray("chapters")
                    chapterOrder[row.getString("book")] = (0 until chapters.length()).map(chapters::getString)
                }
            }
        }
        _progress.value = runCatching {
            val arr = JSONArray(p.getString("progress", "[]"))
            (0 until arr.length()).map { arr.getJSONObject(it) }.associate { o ->
                val book = o.getString("book")
                book to Progress(
                    book, o.getString("chapter"), o.getLong("pos"), o.getLong("at"),
                    o.optString("title"), o.optString("author"),
                    o.optString("lastChapter").takeIf { it.isNotEmpty() }, o.optBoolean("finished"),
                    o.optBoolean("chapterEnded"), o.optLong("chapterDuration"),
                )
            }
        }.getOrDefault(emptyMap())
    }

    /** Remembers where [chapterId] is up to, from the player as it plays. */
    fun save(
        chapterId: String,
        positionMs: Long,
        title: String,
        author: String,
        reachedEnd: Boolean = false,
        durationMs: Long = 0L,
        queueChapters: List<String> = emptyList(),
    ) {
        // A pause during preparation may report zero before any audio has played.
        if (positionMs <= 0 && !reachedEnd) return
        val book = bookOf(chapterId)
        val known = _progress.value[book]
        val previous = known?.takeIf { it.chapterId == chapterId }
        val duration = durationMs.takeIf { it > 0 } ?: previous?.chapterDurationMs ?: 0L
        val ended = reachedEnd || (duration > 0 && positionMs >= duration) ||
            (previous?.chapterEnded == true && positionMs >= previous.positionMs)
        val last = synchronized(chapterOrder) { chapterOrder[book]?.lastOrNull() } ?: known?.lastChapterId
            ?: if (ended) inferredLastChapter(book, chapterId, queueChapters) else null
        val progress = Progress(book, chapterId, positionMs, System.currentTimeMillis(), known?.title ?: title,
            known?.author ?: author, lastChapterId = last, finished = chapterId == last && ended,
            chapterEnded = ended, chapterDurationMs = duration)
        _progress.value = (_progress.value + (book to progress)).values.sortedByDescending { it.updatedAt }
            .take(MAX_BOOKS).associateBy { it.bookId }
        val arr = JSONArray()
        _progress.value.values.forEach { p ->
            arr.put(JSONObject().put("book", p.bookId).put("chapter", p.chapterId).put("pos", p.positionMs)
                .put("at", p.updatedAt).put("title", p.title).put("author", p.author)
                .put("lastChapter", p.lastChapterId).put("finished", p.finished)
                .put("chapterEnded", p.chapterEnded).put("chapterDuration", p.chapterDurationMs))
        }
        prefs?.edit()?.putString("progress", arr.toString())?.apply()
    }

    private fun inferredLastChapter(book: String, current: String, queue: List<String>): String? {
        val chapters = queue.filter { isChapter(it) && bookOf(it) == book }
        val downloaded = com.opentune.data.download.Downloads.entries.value.values.filter {
            it.state == com.opentune.data.download.DownloadState.DONE && isChapter(it.song.videoId) &&
                bookOf(it.song.videoId) == book
        }.map { it.song.videoId }
        // A single queued chapter can be a standalone selection from a longer book, and a queue of
        // downloads only the part of it that was kept: neither says where the book ends.
        return chapters.lastOrNull()?.takeIf { chapters.size > 1 && current in chapters && !downloaded.containsAll(chapters) }
    }

    /** Where to pick [chapterId] up, when it's the chapter its book was left in. */
    fun resumeAt(chapterId: String): Long? =
        _progress.value[bookOf(chapterId)]?.positionFor(chapterId, minMs = RESUME_MIN_MS)

    /** Books started, most recent first. */
    fun inProgress(): List<Progress> = _progress.value.values.sortedByDescending { it.updatedAt }

    private const val MAX_BOOKS = 50
    private const val RESUME_MIN_MS = 15_000L

    /** The book a chapter belongs to. */
    fun bookOf(chapterId: String): String = chapterId.removePrefix(PREFIX).substringBefore('/')

    /** Where a chapter plays from. */
    fun urlOf(chapterId: String): String {
        val rest = chapterId.removePrefix(PREFIX)
        val item = rest.substringBefore('/')
        val file = rest.substringAfter('/')
        return "$ARCHIVE/download/${Uri.encode(item)}/${file.split('/').joinToString("/") { Uri.encode(it) }}"
    }

    /** The most listened-to books, a page at a time. */
    suspend fun popular(page: Int = 1, timeoutMs: Long = 0): List<Book> = search(null, page, timeoutMs)

    /** Books whose title or author matches [query]; with no query, the most popular. */
    suspend fun search(query: String?, page: Int = 1, timeoutMs: Long = 0): List<Book> = withContext(Dispatchers.IO) {
        val q = buildString {
            append("collection:$COLLECTION AND mediatype:audio")
            query?.trim()?.takeIf { it.isNotEmpty() }?.let { text ->
                val clean = text.replace(Regex("""[^\p{L}\p{N}\s'-]"""), " ").trim()
                if (clean.isNotEmpty()) append(" AND (title:($clean) OR creator:($clean))")
            }
        }
        val url = "$ARCHIVE/advancedsearch.php".toHttpUrl().newBuilder()
            .addQueryParameter("q", q)
            .addQueryParameter("fl[]", "identifier").addQueryParameter("fl[]", "title")
            .addQueryParameter("fl[]", "creator").addQueryParameter("fl[]", "runtime")
            .addQueryParameter("sort[]", "downloads desc")
            .addQueryParameter("rows", "$PAGE_SIZE").addQueryParameter("page", "$page")
            .addQueryParameter("output", "json")
            .build()
        val docs = JSONObject(get(url.toString(), timeoutMs)).getJSONObject("response").getJSONArray("docs")
        (0 until docs.length()).mapNotNull { i -> parseBook(docs.getJSONObject(i)) }
    }

    /** A book's details and its chapters, in order. */
    suspend fun book(id: String, timeoutMs: Long = 0): BookPage = withContext(Dispatchers.IO) {
        val root = JSONObject(get("$ARCHIVE/metadata/${Uri.encode(id)}", timeoutMs))
        val meta = root.getJSONObject("metadata")
        val book = Book(id, clean(text(meta, "title")).ifEmpty { id }, cleanAuthor(text(meta, "creator")), text(meta, "runtime").ifEmpty { null })
        val chapters = chapters(id, root.getJSONArray("files"))
        rememberChapters(id, chapters)
        BookPage(book, text(meta, "description").ifEmpty { null }?.let(::stripHtml), null, chapters)
    }

    internal fun chapters(id: String, files: JSONArray): List<Chapter> {
        val all = (0 until files.length()).map { files.getJSONObject(it) }
        // One file per chapter, in the best of the MP3 forms the book has.
        val format = FORMATS.firstOrNull { f -> all.any { it.optString("format") == f } } ?: return emptyList()
        return all.filter { it.optString("format") == format }
            .mapIndexed { i, f ->
                val track = f.optString("track").substringBefore('/').toIntOrNull() ?: (i + 1)
                Chapter(
                    id = "$PREFIX$id/${f.optString("name")}",
                    number = track,
                    title = f.optString("title").ifBlank { com.opentune.i18n.Tr.f("Chapter {0}", track) },
                    durationMs = parseLength(f.optString("length")),
                )
            }
            .sortedWith(compareBy<Chapter> { it.number }.thenBy { it.id })
    }

    /** A chapter as the player takes it: read by the book's author, the book as its album. */
    fun Chapter.toSong(book: Book) = Song(
        videoId = id,
        title = title,
        artist = book.author,
        thumbnailUrl = book.coverUrl,
        durationText = durationMs.takeIf { it > 0 }?.let(::clock),
        albumName = book.title,
    )

    internal fun parseLength(text: String): Long {
        text.toDoubleOrNull()?.let { return (it * 1000).toLong() }
        val parts = text.split(':').mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            3 -> ((parts[0] * 60 + parts[1]) * 60 + parts[2]) * 1000
            2 -> (parts[0] * 60 + parts[1]) * 1000
            else -> 0
        }
    }

    private fun clock(ms: Long): String = com.opentune.data.model.durationTextOf(ms)

    private fun parseBook(doc: JSONObject): Book? {
        val id = doc.optString("identifier").ifBlank { return null }
        val title = clean(text(doc, "title")).ifBlank { return null }
        return Book(id, title, cleanAuthor(text(doc, "creator")), text(doc, "runtime").ifEmpty { null })
    }

    /** A field that may be a string or a list of them. */
    private fun text(o: JSONObject, key: String): String = when (val v = o.opt(key)) {
        is JSONArray -> (0 until v.length()).joinToString(", ") { v.optString(it) }
        null, JSONObject.NULL -> ""
        else -> v.toString()
    }

    /** "Alice's Adventures in Wonderland, by Lewis Carroll": the title alone. */
    private fun clean(title: String) = title.replace(Regex(""",?\s+by\s+[^,]+$""", RegexOption.IGNORE_CASE), "").trim()

    /** "Austen, Jane (1775-1817)" or "Jane Austen": "Jane Austen". */
    internal fun cleanAuthor(raw: String): String {
        val first = raw.split(';').first().replace(Regex("""\s*\(.*?\)"""), "").trim()
        val parts = first.split(',').map { it.trim() }
        return if (parts.size == 2 && !parts[1].contains(' ')) "${parts[1]} ${parts[0]}" else first.ifEmpty { "LibriVox" }
    }

    private fun stripHtml(html: String) = html.replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
        .replace(Regex("<[^>]+>"), "").replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").trim()

    private fun get(url: String, timeoutMs: Long): String {
        val call = Http.client.newCall(Request.Builder().url(url).build())
        if (timeoutMs > 0) call.timeout().timeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        return call.execute().use { r ->
            check(r.isSuccessful) { com.opentune.i18n.Tr.f("The Internet Archive said {0}", r.code) }
            r.body?.string().orEmpty()
        }
    }

    private const val PAGE_SIZE = 30
    /** The MP3 forms an Archive LibriVox item carries, best first. */
    private val FORMATS = listOf("128Kbps MP3", "VBR MP3", "64Kbps MP3")
}
