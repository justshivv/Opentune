package com.opentune.data.amazon

import android.content.Context
import com.opentune.data.DebugLog as Log
import com.opentune.data.model.Song
import java.io.File
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * The song each Amazon track was found on, kept on the phone between imports.
 *
 * YouTube Music's search doesn't answer the same way twice. Two imports of one
 * archive, minutes apart, found 79 songs the first run had parked on the review
 * list and lost 52 it had already found; the plays behind those 79 were added a
 * second time — 606 of them — while nothing in the archive had changed. Reading
 * the last answer instead of asking again is what makes a repeat import add
 * nothing.
 *
 * A lookup that found nothing is kept too: asking again is what let a song flip
 * in and out between runs, and a flip is either a play added twice or a play
 * that quietly stops coming over.
 */
object AmazonMusicMatches {
    /** What lookups have settled: the song found for a track, or null when there was none. */
    class Book {
        private val songs = LinkedHashMap<String, Song?>()

        internal fun has(key: String) = songs.containsKey(key)
        internal operator fun get(key: String): Song? = songs[key]
        internal fun put(key: String, song: Song?) { songs[key] = song }

        /** The tracks settled on a video: the ones nothing needs to look up again. */
        internal fun found(): Set<String> = songs.filterValues { it != null }.keys.toSet()
        internal fun snapshot(): Map<String, Song?> = songs.toMap()
        internal fun fill(from: Map<String, Song?>) { songs.clear(); songs.putAll(from) }
    }

    /** One song however a run names it — the key the review list and this book share. */
    internal fun keyOf(title: String, artist: String?): String =
        AmazonMusicBackup.key(title) + "|" + AmazonMusicBackup.key(artist.orEmpty())

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = MapSerializer(String.serializer(), Song.serializer().nullable)
    private var file: File? = null
    private val book = Book()

    /** What earlier imports settled, to read instead of searching. */
    internal fun current(): Book = book

    /** Reads what earlier imports left, once. */
    fun init(context: Context) {
        if (file != null) return
        val f = File(context.applicationContext.filesDir, FILE)
        file = f
        book.fill(runCatching {
            if (f.exists()) json.decodeFromString(serializer, f.readText()) else emptyMap()
        }.onFailure { Log.w(TAG, "Couldn't read what earlier imports matched", it) }.getOrDefault(emptyMap()))
    }

    /** Keeps the song picked for [key] by hand, so the next import reads it rather than looking again. */
    fun remember(key: String, song: Song) {
        book.put(key, song)
        write()
    }

    /** Saves what this import settled, so the next one reads it. */
    fun save() = write()

    fun clear() {
        book.fill(emptyMap())
        write()
    }

    private fun write() {
        val f = file ?: return
        runCatching { f.writeText(json.encodeToString(serializer, book.snapshot())) }
            .onFailure { Log.w(TAG, "Couldn't save what earlier imports matched", it) }
    }

    private const val TAG = "AmazonMusicMatches"
    private const val FILE = "amazon-matches.json"
}
