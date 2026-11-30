package com.opentune.data.amazon

import android.content.Context
import com.opentune.data.DebugLog as Log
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
 * The misses a file holds from before that was true may be searches that never
 * answered at all, so they are asked about once more rather than trusted.
 */
object AmazonMusicMatches {
    /**
     * What a stored file says: the song kept for a track or null when nothing
     * was, and the misses of an older file that may just have been a search that
     * never answered — those are not settled, and are asked about again.
     */
    internal class Stored(val songs: Map<String, Song?>, val unverified: Set<String>)

    /** What lookups have settled: the song found for a track, or null when there was none. */
    class Book {
        private val songs = LinkedHashMap<String, Song?>()
        /** Misses an older import kept without knowing whether its search had answered. */
        private val unverified = HashSet<String>()

        internal fun has(key: String) = songs.containsKey(key)
        internal operator fun get(key: String): Song? = songs[key]
        internal fun put(key: String, song: Song?) {
            songs[key] = song
            // Whatever it is now, this run answered it.
            unverified -= key
        }

        /** The tracks settled on a video: the ones nothing needs to look up again. */
        internal fun found(): Set<String> = songs.filterValues { it != null }.keys.toSet()
        internal fun snapshot(): Map<String, Song?> = songs.toMap()
        /** The misses an older import kept that a failed search may have made. */
        internal fun unverified(): Set<String> = unverified.toSet()

        /** True when last run's answer for [key] can be read instead of searched for again. */
        internal fun settled(key: String): Boolean = songs.containsKey(key) && key !in unverified

        internal fun fill(from: Map<String, Song?>, unverified: Set<String> = emptySet()) {
            songs.clear(); songs.putAll(from)
            this.unverified.clear(); this.unverified += unverified
        }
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

    /**
     * Reads what an earlier import left, once.
     *
     * A file written before a failed search was told apart from a real one is a
     * bare map of answers, with nothing saying how each was reached. Its misses
     * are handed back as unverified, so the next import asks about them once
     * instead of dropping their plays for good.
     */
    fun init(context: Context) {
        if (file != null) return
        val f = File(context.applicationContext.filesDir, FILE)
        file = f
        val stored = runCatching { if (f.exists()) parse(f.readText()) else Stored(emptyMap(), emptySet()) }
            .onFailure { Log.w(TAG, "Couldn't read what earlier imports matched", it) }
            .getOrDefault(Stored(emptyMap(), emptySet()))
        book.fill(stored.songs, stored.unverified)
    }

    /** What [text] says, whether it was written before a miss could be told from a failed search or after. */
    internal fun parse(text: String): Stored {
        // A stamped file comes from a build that keeps only what a search answered, so every miss in it is settled.
        val kept = runCatching { json.decodeFromString(Kept.serializer(), text) }.getOrNull()
        if (kept != null && kept.version >= VERSION) return Stored(kept.songs, emptySet())
        // Anything else is the bare map written before a failed search was told from a real one: a
        // miss in it may be either, so it is asked about once more rather than believed.
        val songs = runCatching { json.decodeFromString(serializer, text) }
            .onFailure { Log.w(TAG, "Couldn't read what earlier imports matched", it) }
            .getOrDefault(emptyMap())
        return Stored(songs, songs.filterValues { it == null }.keys.toSet())
    }

    /**
     * [songs] as the file keeps them: stamped once no miss in it is a guess, and while one still
     * is, written as the bare map it was read from — the file that means "ask about my misses".
     * An import cut short after a save, or a song picked by hand between imports, then leaves the
     * misses unsettled for the next import instead of settling them without ever asking.
     */
    internal fun format(songs: Map<String, Song?>, unverified: Set<String>): String =
        if (unverified.isEmpty()) json.encodeToString(Kept.serializer(), Kept(VERSION, songs))
        else json.encodeToString(serializer, songs)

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
        runCatching { f.writeText(format(book.snapshot(), book.unverified())) }
            .onFailure { Log.w(TAG, "Couldn't save what earlier imports matched", it) }
    }

    /** The file once its misses are settled: a version, and the answers under it. */
    @Serializable
    private class Kept(val version: Int, val songs: Map<String, Song?>)

    private const val TAG = "AmazonMusicMatches"
    private const val FILE = "amazon-matches.json"
    /** The file as written once its misses are settled: every miss in it is one whose search answered. */
    private const val VERSION = 2
}
