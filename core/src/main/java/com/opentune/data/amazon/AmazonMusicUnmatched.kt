package com.opentune.data.amazon

import android.content.Context
import com.opentune.data.DebugLog as Log
import com.opentune.data.history.History
import com.opentune.data.history.PlayRecord
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
        /** One song however many lists and plays name it. */
        val key: String get() = title.lowercase() + "|" + artist.orEmpty().lowercase()

        /** Where it came from, for the row's second line. */
        val source: String get() = buildList {
            if (liked) add("Liked")
            if (playlists.isNotEmpty()) add(if (playlists.size == 1) playlists.first() else "${playlists.size} playlists")
            if (plays.isNotEmpty()) add(if (plays.size == 1) "1 play" else "${plays.size} plays")
        }.joinToString(" · ")
    }

    private val json = Json { ignoreUnknownKeys = true }
    private var file: File? = null
    private val _items = MutableStateFlow<List<Item>>(emptyList())
    /** What the last import couldn't find, and what is still waiting to be matched. */
    val items: StateFlow<List<Item>> = _items.asStateFlow()

    /** Reads what an earlier import left, once. */
    fun init(context: Context) {
        if (file != null) return
        val f = File(context.applicationContext.filesDir, FILE)
        file = f
        _items.value = runCatching {
            if (f.exists()) json.decodeFromString(ListSerializer(Item.serializer()), f.readText()) else emptyList()
        }.onFailure { Log.w(TAG, "Couldn't read what didn't match", it) }.getOrDefault(emptyList())
    }

    /** Keeps [items] as what is left to match: a fresh import's misses replace the last one's. */
    fun save(context: Context, items: List<Item>) {
        init(context)
        _items.value = items
        write()
    }

    fun clear() {
        _items.value = emptyList()
        write()
    }

    /**
     * Puts [song] where Amazon's song would have gone — liked, in each of its
     * playlists, and as every play it had — then takes the miss off the list.
     */
    fun match(item: Item, song: Song) {
        if (item.liked) LibraryStore.addLiked(listOf(song))
        item.playlists.forEach { name ->
            val id = LibraryStore.playlists.value.firstOrNull { it.name.equals(name, ignoreCase = true) }?.id
                ?: LibraryStore.createPlaylist(name)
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
        _items.value = _items.value.filterNot { it.key == item.key }
        write()
    }

    private fun write() {
        val f = file ?: return
        runCatching { f.writeText(json.encodeToString(ListSerializer(Item.serializer()), _items.value)) }
            .onFailure { Log.w(TAG, "Couldn't save what didn't match", it) }
    }

    private const val TAG = "AmazonMusicUnmatched"
    private const val FILE = "amazon-unmatched.json"
}
