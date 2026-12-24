package com.opentune.data.amazon

import android.content.Context
import com.opentune.data.DebugLog as Log
import com.opentune.data.SavedFile
import com.opentune.data.history.History
import com.opentune.data.history.PlayRecord
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * The songs an import couldn't find, kept on the phone so they can be matched
 * by hand afterwards instead of being lost. Each keeps what Amazon had it in,
 * so the song picked for it lands where Amazon's would have: Liked, a
 * playlist, the plays it had, or all of them.
 */
object AmazonMusicUnmatched {
    /** A listen of a song that wasn't found: when, and how long it lasted. */
    @Serializable
    data class Play(val playedAt: Long, val listenedMs: Long)

    @Serializable
    data class Item(
        val title: String,
        val artist: String? = null,
        val album: String? = null,
        val durationMs: Long = 0,
        val liked: Boolean = false,
        /** The Amazon playlists it was in, by name. */
        val playlists: List<String> = emptyList(),
        val plays: List<Play> = emptyList(),
    ) {
        /** One song however many lists and plays name it, and as the match book names it. */
        val key: String get() = AmazonMusicMatches.keyOf(title, artist)

        /** Where it came from, for the row's second line. */
        val source: String get() = buildList {
            if (liked) add("Liked")
            if (playlists.isNotEmpty()) add(if (playlists.size == 1) playlists.first() else "${playlists.size} playlists")
            if (plays.isNotEmpty()) add(if (plays.size == 1) "1 play" else "${plays.size} plays")
        }.joinToString(" · ")
    }

    private val json = Json { ignoreUnknownKeys = true }
    private var saved: SavedFile? = null
    private val _items = MutableStateFlow<List<Item>>(emptyList())
    /**
     * The list and its file as one step: an import saving what it couldn't find and a song picked
     * by hand are two threads, and neither may write the list as it stood before the other's
     * change. That is how a song matched by hand came back onto the list: the import had built its
     * copy of the list before the match and saved that copy after it.
     */
    private val lock = Any()
    /** What the last import couldn't find, and what is still waiting to be matched. */
    val items: StateFlow<List<Item>> = _items.asStateFlow()

    /** Reads what an earlier import left, once. */
    fun init(context: Context) {
        // A song matched by hand is remembered for the next import too, from the same place it is read.
        AmazonMusicMatches.init(context)
        synchronized(lock) {
            if (saved != null) return
            val store = SavedFile(File(context.applicationContext.filesDir, FILE), TAG)
            saved = store
            _items.value = store.read(emptyList<Item>()) { json.decodeFromString(ListSerializer(Item.serializer()), it) }
        }
    }

    /**
     * Keeps what an import left to match: what an earlier one left on the list
     * stays, this import's misses are added, and a song a run settled — matched
     * by hand, or found at last — comes off. A re-run that finds fewer songs
     * than the one before it leaves the list alone rather than shrinking it.
     */
    fun merge(context: Context, items: List<Item>, found: Set<String> = emptySet()) {
        init(context)
        synchronized(lock) {
            _items.value = merged(_items.value, items, found)
            write()
        }
    }

    /** [existing] with [fresh] folded in, minus every song in [found]: the list as a run leaves it. */
    internal fun merged(existing: List<Item>, fresh: List<Item>, found: Set<String>): List<Item> {
        val out = LinkedHashMap<String, Item>()
        for (item in existing) if (item.key !in found) out[item.key] = item
        for (item in fresh) {
            if (item.key in found) continue
            val had = out[item.key]
            out[item.key] = if (had == null) item else had.copy(
                liked = had.liked || item.liked,
                playlists = had.playlists + item.playlists.filterNot { it in had.playlists },
                plays = (had.plays + item.plays).distinct(),
            )
        }
        return out.values.toList()
    }

    fun clear() {
        synchronized(lock) {
            _items.value = emptyList()
            write()
        }
    }

    /**
     * Puts [song] where Amazon's song would have gone — liked, in each of its
     * playlists (except one kept in step with Spotify, which is left whole), and
     * as every play it had — then takes the miss off the list. Runs off the main
     * thread, since the waiting list and match book are written here.
     */
    suspend fun match(item: Item, song: Song) = withContext(Dispatchers.IO) {
        if (item.liked) LibraryStore.addLiked(listOf(song))
        for (name in item.playlists) {
            // The same rule the import uses, so a name differing only in spaces finds
            // the playlist it already made rather than making a second one.
            val wanted = name.trim()
            val existing = LibraryStore.playlists.value.firstOrNull { it.name.trim().equals(wanted, ignoreCase = true) }
            // A playlist kept in step with Spotify refuses an import's songs, since every
            // change to it goes to Spotify, so it is left whole as the import leaves it.
            if (existing?.spotifyId != null) continue
            val id = existing?.id ?: LibraryStore.createPlaylist(wanted)
            LibraryStore.addAllToPlaylist(id, listOf(song))
        }
        if (item.plays.isNotEmpty()) {
            History.addImported(item.plays.map { play ->
                PlayRecord(
                    videoId = song.videoId,
                    title = song.title,
                    artist = song.artist,
                    thumbnailUrl = song.thumbnailUrl,
                    durationText = song.durationText,
                    albumName = song.albumName ?: item.album,
                    playedAt = play.playedAt,
                    listenedMs = play.listenedMs,
                    explicit = song.isExplicit,
                    artistId = song.artistId,
                    fromAccount = true,
                )
            })
        }
        synchronized(lock) {
            _items.value = _items.value.filterNot { it.key == item.key }
            write()
        }
        // The next import should read this song rather than search it again.
        AmazonMusicMatches.remember(item.key, song)
    }

    private fun write() {
        synchronized(lock) {
            val store = saved ?: return
            runCatching { store.write(json.encodeToString(ListSerializer(Item.serializer()), _items.value)) }
                .onFailure { Log.w(TAG, "Couldn't save what didn't match", it) }
        }
    }

    private const val TAG = "AmazonMusicUnmatched"
    private const val FILE = "amazon-unmatched.json"
}
