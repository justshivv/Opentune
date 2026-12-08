package com.opentune.data.reco

import android.content.Context
import android.content.SharedPreferences
import com.opentune.data.model.Song
import kotlin.math.pow

/**
 * Which playlists and albums the listener plays from, and which artists they let play in each:
 * a playlist they come back to says what they like as plainly as the songs do. Kept on the phone
 * (a few kilobytes), each listen losing half its weight every [HALF_LIFE_MS].
 *
 * [lift] is how much a song's artist belongs to the playlists the listener plays most.
 */
object PlaylistListens {
    /** One playlist: its weight as of [at], and its artists' weights as of the same time. */
    internal class Entry(var weight: Double, var at: Long, val artists: HashMap<String, Double> = HashMap())

    const val HALF_LIFE_MS = 30L * 24 * 60 * 60_000
    private const val MAX_LISTS = 60
    private const val MAX_ARTISTS = 40

    private val lists = HashMap<String, Entry>()
    private var prefs: SharedPreferences? = null
    @Volatile var version = 0
        private set

    fun init(context: Context) {
        val p = context.getSharedPreferences("playlist_listens", Context.MODE_PRIVATE)
        prefs = p
        p.getString("v1", null)?.let { synchronized(lists) { lists.putAll(decode(it)) } }
        version++
    }

    /** Where [song] was queued from, as a key: a playlist on the phone by its id, anything else by its name. */
    fun keyOf(song: Song): String? =
        song.playbackSourceId?.takeIf { it.isNotBlank() }?.let { "id:$it" }
            ?: song.queueSource?.trim()?.takeIf { it.isNotBlank() }?.let { "name:" + it.lowercase() }

    /**
     * A song from a playlist ended. A song let play adds to the playlist and its artist there; a
     * skip adds a little to the playlist (they did choose it) and takes from the artist.
     */
    fun record(song: Song, outcome: ListeningSession.Outcome, now: Long = System.currentTimeMillis()) {
        if (song.queueTier != com.opentune.data.model.QueueTier.CONTEXT) return
        val key = keyOf(song) ?: return
        val artist = ListeningSession.artistKey(song.artist).ifEmpty { return }
        synchronized(lists) {
            val e = lists.getOrPut(key) { Entry(0.0, now) }
            val keep = decay(now - e.at)
            e.weight *= keep
            e.artists.replaceAll { _, v -> v * keep }
            e.at = now
            when (outcome) {
                ListeningSession.Outcome.THROUGH -> { e.weight += 1.0; e.artists.merge(artist, 1.0, Double::plus) }
                ListeningSession.Outcome.PARTIAL -> { e.weight += 0.5; e.artists.merge(artist, 0.4, Double::plus) }
                ListeningSession.Outcome.SKIPPED -> { e.weight += 0.15; e.artists.merge(artist, -0.5, Double::plus) }
            }
            if (e.artists.size > MAX_ARTISTS) {
                e.artists.entries.sortedBy { it.value }.take(e.artists.size - MAX_ARTISTS).forEach { e.artists.remove(it.key) }
            }
            if (lists.size > MAX_LISTS) {
                lists.entries.minByOrNull { it.value.weight * decay(now - it.value.at) }?.let { lists.remove(it.key) }
            }
        }
        version++
        prefs?.edit()?.putString("v1", synchronized(lists) { encode(lists) })?.apply()
    }

    /**
     * 0..1: how much [artist] belongs to the playlists the listener plays most, each playlist
     * counting by how much it's played lately, the artist by its share of what's let play there.
     */
    fun lift(artist: String, now: Long = System.currentTimeMillis()): Double = synchronized(lists) { liftIn(lists, artist, now) }

    /** A copy for reading many songs at once without holding the lock. */
    internal fun snapshot(): Map<String, Entry> = synchronized(lists) {
        lists.mapValues { (_, e) -> Entry(e.weight, e.at, HashMap(e.artists)) }
    }

    internal fun liftIn(lists: Map<String, Entry>, artist: String, now: Long): Double {
        val a = ListeningSession.artistKey(artist)
        if (a.isEmpty() || lists.isEmpty()) return 0.0
        val weights = lists.mapValues { (_, e) -> e.weight * decay(now - e.at) }
        val top = weights.values.maxOrNull()?.takeIf { it > 0 } ?: return 0.0
        var best = 0.0
        for ((key, e) in lists) {
            val share = e.artists[a]?.takeIf { it > 0 } ?: continue
            val total = e.artists.values.filter { it > 0 }.sum().takeIf { it > 0 } ?: continue
            // An artist that is the whole of a playlist counts fully; one of many, a little.
            val within = (share / total * 3).coerceAtMost(1.0)
            best = maxOf(best, (weights.getValue(key) / top) * within)
        }
        return best.coerceIn(0.0, 1.0)
    }

    internal fun clear() = synchronized(lists) { lists.clear() }.also { version++ }

    private fun decay(ms: Long) = 0.5.pow(ms.coerceAtLeast(0).toDouble() / HALF_LIFE_MS)

    // One playlist a line: key, weight, time, then artist=weight pairs; tabs between.
    internal fun encode(lists: Map<String, Entry>): String = lists.entries.joinToString("\n") { (k, e) ->
        (listOf(k.replace('\t', ' ').replace('\n', ' '), "%.4f".format(java.util.Locale.ROOT, e.weight), e.at.toString()) +
            e.artists.map { (a, w) -> a.replace('\t', ' ').replace('=', ' ') + "=" + "%.4f".format(java.util.Locale.ROOT, w) }).joinToString("\t")
    }

    internal fun decode(text: String): Map<String, Entry> = text.lines().mapNotNull { line ->
        val p = line.split('\t')
        if (p.size < 3) return@mapNotNull null
        val e = Entry(p[1].toDoubleOrNull() ?: return@mapNotNull null, p[2].toLongOrNull() ?: return@mapNotNull null)
        for (pair in p.drop(3)) {
            val i = pair.lastIndexOf('=')
            if (i > 0) pair.substring(i + 1).toDoubleOrNull()?.let { e.artists[pair.substring(0, i)] = it }
        }
        p[0] to e
    }.toMap()
}
