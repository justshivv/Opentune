package com.opentune.data.library

import android.content.Context
import com.opentune.data.Collection
import com.opentune.data.account.AccountStore
import com.opentune.data.innertube.InnertubeParser
import com.opentune.data.model.ShelfItem
import com.opentune.data.settings.AppSettings
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * A playlist or album page as it was last read whole, and when ([savedAt], 0 when it has been
 * changed here since and wants checking).
 */
@Serializable
data class CachedCollection(val collection: Collection, val savedAt: Long)

/** Private, account-scoped snapshots; music files are still managed by Downloads. */
object LibraryCache {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * The last few collections read or saved, kept in memory: opening a
     * playlist again in the same session shows it at once instead of
     * reading and decoding its whole file first. The file stays the
     * record; this only skips the wait.
     */
    private val memory = object : LinkedHashMap<String, CachedCollection>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedCollection>?) = size > 6
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var root: File? = null
    private val _playlists = MutableStateFlow<List<ShelfItem>>(emptyList())
    val playlists = _playlists.asStateFlow()
    private var lastOwner: String? = null
    private var lastSession: String? = null
    private val _owned = MutableStateFlow<Map<String, Boolean>>(emptyMap())

    /**
     * Whether the account made each of its library's playlists, by browse
     * id, for those whose page has been read. The library list itself can't
     * say; see [com.opentune.data.innertube.InnertubeParser.parsePlaylistOwned].
     */
    val owned = _owned.asStateFlow()
    fun owner(): String = ownerFor(AccountStore.account.value?.email, AccountStore.signedIn.value)

    /**
     * Whose copies these are: a hash of the account's email or handle, "guest" signed out, and
     * "unidentified" while a signed-in account's profile isn't known yet, when nothing is read or kept.
     */
    internal fun ownerFor(email: String?, signedIn: Boolean): String =
        email?.takeIf { it.isNotBlank() }?.let(::hash) ?: if (signedIn) "unidentified" else "guest"

    fun init(context: Context) {
        root = File(context.filesDir, "library-cache").apply { mkdirs() }
        com.opentune.data.innertube.Innertube.onPlaylistEdited = { id, removed -> edited(id, removed) }
        scope.launch { movePagesSavedLoose() }
        // Turned off: nothing of a playlist stays on the phone.
        scope.launch {
            AppSettings.library.map { it.cachePlaylists }.distinctUntilChanged().collect { on -> if (!on) clearPlaylists() }
        }
        scope.launch {
            AccountStore.account.collectLatest {
                val key = owner()
                val session = com.opentune.data.innertube.Innertube.cookie
                // The same session whose profile has only just arrived (the cache was "unidentified" until the
                // email was known): what it holds is already this account's, so it stays, and is kept on disk
                // under the account's name from now on, rather than being cleared and read from a file that
                // doesn't exist yet.
                val sameSession = session != null && session == lastSession && lastOwner == "unidentified" && key != "unidentified"
                lastOwner = key
                lastSession = session
                if (sameSession) {
                    val kept = _playlists.value
                    if (kept.isNotEmpty() && owner() == key) {
                        write(file(key, "index"), json.encodeToString(ListSerializer(ShelfItem.serializer()), kept))
                        return@collectLatest
                    }
                }
                _playlists.value = emptyList()
                _owned.value = emptyMap()
                val saved = runCatching {
                    json.decodeFromString(ListSerializer(ShelfItem.serializer()), file(key, "index").readText())
                }.getOrDefault(emptyList())
                val owned = runCatching {
                    json.decodeFromString(OWNED, file(key, "owned").readText())
                }.getOrDefault(emptyMap())
                if (owner() == key) {
                    // Saved before Connect's playlist was left out of the library.
                    _playlists.value = saved.filterNot(com.opentune.data.connect.ConnectAccountSync::isConnectPlaylist)
                    _owned.value = owned
                }
            }
        }
    }

    // ---- Playlist and album pages --------------------------------------------------------
    //
    // Each page read whole is kept in its own file under library-cache/pages, named for the
    // account (a hash of its email or handle; "guest" signed out) and a hash of the page's id,
    // so one account never reads another's private playlists. Only what the page draws is kept:
    // titles, artwork links, durations and ids, never a stream or a cookie. A file's date is when
    // it was last opened or saved; past MAX_PAGES files or MAX_PAGE_BYTES the least recently
    // used go first (see [maxPages], [maxPageBytes]).

    /** Settings › Cache playlists. Off, pages are neither read from nor written to the phone. */
    fun cachingPages(): Boolean = AppSettings.library.value.cachePlaylists

    /** [collection] with when it was read; null when off, the account isn't known yet, or none is kept. */
    fun snapshot(id: String, owner: String = owner()): CachedCollection? {
        if (!cachingPages() || owner == "unidentified") return null
        val key = pageKey(owner, id)
        synchronized(memory) { memory[key] }?.let { return it }
        val f = pageFile(owner, id) ?: return null
        val kept = runCatching { decode(f.readText()) }.getOrNull() ?: return null
        // Opened: the last to be let go.
        f.setLastModified(System.currentTimeMillis())
        synchronized(memory) { memory[key] = kept }
        return kept
    }

    /** Inspect offline availability without promoting a page or extending its freshness. */
    internal fun inspect(id: String, owner: String = owner()): Collection? {
        if (!cachingPages() || owner == "unidentified") return null
        peek(id, owner)?.let { return it.collection }
        val file = pageFile(owner, id) ?: return null
        return runCatching { decode(file.readText())?.collection }.getOrNull()
    }

    fun collection(id: String, owner: String = owner()): Collection? = snapshot(id, owner)?.collection

    /** The in-memory copy of a collection, if this session has one; never reads the file. */
    fun peek(id: String, owner: String = owner()): CachedCollection? =
        if (!cachingPages() || owner == "unidentified") null else synchronized(memory) { memory[pageKey(owner, id)] }

    /** Whether [id]'s page was opened or saved in the last [withinMs]; read from the file's date alone. */
    fun fresh(id: String, owner: String, withinMs: Long = 6 * 60 * 60 * 1000L): Boolean = runCatching {
        if (!cachingPages() || owner == "unidentified") return false
        val f = pageFile(owner, id) ?: return false
        f.isFile && System.currentTimeMillis() - f.lastModified() < withinMs
    }.getOrDefault(false)

    /**
     * How many times a playlist has been changed here, by id without `VL`: a read that began
     * before a change doesn't put the playlist back as it was. See [edited].
     */
    private val edits = ConcurrentHashMap<String, Long>()

    /** What [save] is given back, taken before reading a page, to tell whether it was edited since. */
    fun editMark(id: String): Long = edits[id.removePrefix("VL")] ?: 0L

    /**
     * Keeps [collection] as the account's copy of the page, unless the account changed while it
     * was read, or (with [since] from [editMark]) the playlist was edited here meanwhile.
     */
    @Synchronized
    fun save(collection: Collection, owner: String, since: Long? = null) {
        if (this.owner() != owner || owner == "unidentified") return
        if (since != null && editMark(collection.browseId) != since) return
        if (cachingPages()) {
            pageFile(owner, collection.browseId)?.let { f ->
                val kept = CachedCollection(collection, System.currentTimeMillis())
                if (write(f, json.encodeToString(CachedCollection.serializer(), kept))) trimPages(keep = f)
                synchronized(memory) { memory[pageKey(owner, collection.browseId)] = kept }
            }
            LibraryArtwork.keep(listOf(collection.thumbnailUrl) + collection.songs.map { it.thumbnailUrl }, opened = true)
        }
        val isOwn = collection.owned
        if (isOwn != null && InnertubeParser.isEditablePlaylist(collection.browseId) && _owned.value[collection.browseId] != isOwn) {
            val owned = _owned.value + (collection.browseId to isOwn)
            _owned.value = owned
            write(file(owner, "owned"), json.encodeToString(OWNED, owned))
        }
    }

    /**
     * One of the account's playlists was changed from here. A removal that went through is taken
     * out of the copy kept (its rows matched by set-video-id); anything else drops the copy, so the
     * page is read again rather than shown as it was. Either way it's checked on its next opening.
     */
    @Synchronized
    internal fun edited(playlistId: String, removed: Set<String>?) {
        val raw = playlistId.removePrefix("VL")
        edits.merge(raw, 1L, Long::plus)
        val owner = owner()
        if (owner == "unidentified") return
        for (id in listOf("VL$raw", raw)) {
            val kept = snapshot(id, owner)
            val songs = kept?.collection?.songs
            val trimmed = songs?.filterNot { it.setVideoId != null && it.setVideoId in removed.orEmpty() }
            if (kept != null && removed != null && songs != null && trimmed != null && songs.size - trimmed.size == removed.size) {
                val updated = CachedCollection(kept.collection.copy(songs = trimmed), savedAt = 0L)
                pageFile(owner, id)?.let { write(it, json.encodeToString(CachedCollection.serializer(), updated)) }
                synchronized(memory) { memory[pageKey(owner, id)] = updated }
            } else {
                forgetPage(owner, id)
            }
        }
    }

    private fun forgetPage(owner: String, id: String) {
        synchronized(memory) { memory.remove(pageKey(owner, id)) }
        pageFile(owner, id)?.delete()
    }

    /** Settings › Clear playlist cache: every account's kept pages, from disk and memory. */
    @Synchronized
    fun clearPlaylists() {
        synchronized(memory) { memory.clear() }
        pagesDir()?.listFiles()?.forEach { it.delete() }
    }

    /** The space the kept pages take, in bytes. */
    fun playlistBytes(): Long = pagesDir()?.listFiles()?.sumOf { it.length() } ?: 0L

    private fun trimPages(keep: File) {
        val files = pagesDir()?.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }.orEmpty()
            .sortedBy { it.lastModified() }
        var count = files.size
        var bytes = files.sumOf { it.length() }
        for (f in files) {
            if (count <= maxPages && bytes <= maxPageBytes) break
            if (f == keep) continue
            val size = f.length()
            if (f.delete()) {
                count--
                bytes -= size
                synchronized(memory) { memory.remove(f.name.removeSuffix(".json")) }
            }
        }
    }

    /** Pages kept before they had a folder of their own lay beside the library's index: moved in. */
    private fun movePagesSavedLoose() {
        val base = root ?: return
        val dir = pagesDir() ?: return
        val notPages = listOf("index", "owned").map { "-${hash(it)}.json" }
        base.listFiles()?.forEach { f ->
            if (!f.isFile || !f.name.endsWith(".json") || notPages.any { f.name.endsWith(it) }) return@forEach
            if (!cachingPages() || !f.renameTo(File(dir, f.name))) f.delete()
        }
    }

    /** Pages kept before [CachedCollection] are bare collections, read as wanting a check. */
    private fun decode(text: String): CachedCollection? =
        runCatching { json.decodeFromString(CachedCollection.serializer(), text) }.getOrNull()
            ?: runCatching { CachedCollection(json.decodeFromString(Collection.serializer(), text), 0L) }.getOrNull()

    private fun pageKey(owner: String, id: String) = "$owner-${hash(id)}"
    private fun pagesDir(): File? = root?.let { File(it, "pages").apply { mkdirs() } }
    private fun pageFile(owner: String, id: String): File? = pagesDir()?.let { File(it, pageKey(owner, id) + ".json") }

    /** At most this many pages are kept, across every account on the phone (smaller in tests). */
    @Volatile internal var maxPages = 200

    /** And at most this much space: a thousand-song playlist is about half a megabyte. */
    @Volatile internal var maxPageBytes = 40L * 1024 * 1024

    /** Forgets the copies held in memory, as a restart of the app does; the files stay. */
    internal fun dropMemory() = synchronized(memory) { memory.clear() }

    private val OWNED = MapSerializer(String.serializer(), Boolean.serializer())

    @Synchronized
    fun savePlaylists(items: List<ShelfItem>, owner: String) {
        if (this.owner() != owner) return
        if (owner != "unidentified") write(file(owner, "index"), json.encodeToString(ListSerializer(ShelfItem.serializer()), items))
        _playlists.value = items
        LibraryArtwork.keep(items.map { it.thumbnailUrl })
    }

    private fun file(owner: String, id: String) = File(root ?: error("Library cache not initialized"), "$owner-${hash(id)}.json")
    private fun write(file: File, value: String): Boolean = runCatching {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(value)
        if (!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file))
        }
    }.isSuccess
    private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
