package com.opentune.data.amazon

import android.content.Context
import com.opentune.data.DebugLog as Log
import com.opentune.data.SavedFile
import com.opentune.data.model.Song
import java.io.File
import kotlinx.serialization.Serializable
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
 * that quietly stops coming over. Only a search that answered is kept, though.
 * A file written before that was true doesn't say which of its misses came from
 * a search that never answered, so those are not read at all: they are looked
 * up again, once, and the file then holds only what an answer settled.
 */
object AmazonMusicMatches {
    /**
     * What a stored file says: the song kept for a track or null when nothing was, and the misses
     * of an older file that may just have been a search that never answered — those are asked
     * about again rather than read.
     */
    internal class Stored(val songs: Map<String, Song?>, val reask: Set<String>)

    /** What lookups have settled: the song found for a track, or null when there was none. */
    class Book {
        private val songs = LinkedHashMap<String, Song?>()
        // One lock for the whole book and the file it is kept in: an import filling it and a
        // song picked by hand writing to it are two threads, and neither may see it half
        // changed, nor save it as it stood before the other's change.
        private val lock = Any()

        internal fun has(key: String) = synchronized(lock) { songs.containsKey(key) }
        internal operator fun get(key: String): Song? = synchronized(lock) { songs[key] }
        internal fun put(key: String, song: Song?) = synchronized(lock) { songs[key] = song }

        /** The tracks settled on a video: the ones nothing needs to look up again. */
        internal fun found(): Set<String> = synchronized(lock) { songs.filterValues { it != null }.keys.toSet() }
        internal fun snapshot(): Map<String, Song?> = synchronized(lock) { songs.toMap() }

        internal fun fill(from: Map<String, Song?>) = synchronized(lock) {
            songs.clear(); songs.putAll(from)
        }

        /**
         * Runs [block] with the book held still, for a change that has to be read back and saved
         * as one step with it. A save holds it while the file is written; saves are rare, so
         * nothing waits on it for long.
         */
        internal fun <T> locked(block: () -> T): T = synchronized(lock) { block() }
    }

    /** One song however a run names it — the key the review list and this book share. */
    internal fun keyOf(title: String, artist: String?): String =
        AmazonMusicBackup.key(title) + "|" + AmazonMusicBackup.key(artist.orEmpty())

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = MapSerializer(String.serializer(), Song.serializer().nullable)
    private var saved: SavedFile? = null
    /** The misses an older file kept whose search may never have answered, to ask about once. */
    private var reask: Set<String> = emptySet()
    private val book = Book()

    /** What earlier imports settled, to read instead of searching. */
    internal fun current(): Book = book

    /** The misses of an older file this run asks about again. */
    internal fun reask(): Set<String> = reask

    /**
     * Reads what an earlier import left, once.
     *
     * A file written before a failed search was told apart from a real one is a
     * bare map of answers, with nothing saying how each was reached. Its misses
     * are handed back to be asked about once, so the plays behind them are not
     * dropped for good.
     */
    fun init(context: Context) {
        book.locked {
            if (saved != null) return@locked
            // Written like History and Library: to a temporary file and renamed over, so a
            // save cut short leaves the last good file rather than half of this one.
            val store = SavedFile(File(context.applicationContext.filesDir, FILE), TAG)
            saved = store
            val stored = store.read(Stored(emptyMap(), emptySet())) { parse(it) }
            book.fill(stored.songs)
            reask = stored.reask
        }
    }

    /** What [text] says, whether it was written before a miss could be told from a failed search or after. */
    internal fun parse(text: String): Stored {
        // A stamped file comes from a build that keeps only what a search answered, so every miss in it is settled.
        val kept = runCatching { json.decodeFromString(Kept.serializer(), text) }.getOrNull()
        if (kept != null && kept.version >= VERSION) return Stored(kept.songs, emptySet())
        // Anything else is the bare map written before a failed search was told from a real one: a
        // miss in it may be either, so it is handed back to be asked about rather than believed.
        val songs = runCatching { json.decodeFromString(serializer, text) }
            .onFailure { Log.w(TAG, "Couldn't read what earlier imports matched", it) }
            .getOrDefault(emptyMap())
        return Stored(songs.filterValues { it != null }, songs.filterValues { it == null }.keys.toSet())
    }

    /** [songs] as the file keeps them: a stamp, and the answers under it. */
    internal fun format(songs: Map<String, Song?>): String =
        json.encodeToString(Kept.serializer(), Kept(VERSION, songs))

    /** Keeps the song picked for [key] by hand, so the next import reads it rather than looking again. */
    fun remember(key: String, song: Song) {
        book.locked {
            book.put(key, song)
            write()
        }
    }

    /** Saves what this import settled, so the next one reads it. */
    fun save() = write()

    fun clear() {
        book.locked {
            book.fill(emptyMap())
            reask = emptySet()
            write()
        }
    }

    /**
     * Writes the book as it is now, with the read of it and the save as one step: an import saving
     * while a song is picked by hand would otherwise write the book as it stood before that pick,
     * and the pick would be gone from the file the next import reads.
     */
    private fun write() {
        book.locked {
            val store = saved ?: return@locked
            runCatching { store.write(format(book.snapshot())) }
                .onFailure { Log.w(TAG, "Couldn't save what earlier imports matched", it) }
        }
    }

    /** The file as it is written: a version, and the answers under it. */
    @Serializable
    private class Kept(val version: Int, val songs: Map<String, Song?>)

    private const val TAG = "AmazonMusicMatches"
    private const val FILE = "amazon-matches.json"
    /** The file as written now: every miss in it is one whose search answered. */
    private const val VERSION = 2
}
