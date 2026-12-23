package com.opentune.data.lyrics

/**
 * Lyrics kept at hand for this launch, by [LyricsRepository]'s key, bounded to the most
 * recently used [maxEntries]. A long queue of downloads used to leave every song's
 * word-synced words here for good; now only the song playing and the few readied ahead
 * stay, and the least lately used are let go. [onEvict] tells the caller which key went,
 * so its lyrics kept on disk can be read again later if it's asked for.
 */
internal class LyricsMemoryCache(
    private val maxEntries: Int,
    private val onEvict: (String) -> Unit = {},
) {
    private val entries = object : LinkedHashMap<String, Lyrics>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Lyrics>?): Boolean {
            if (size <= maxEntries) return false
            eldest?.key?.let(onEvict)
            return true
        }
    }

    @Synchronized operator fun get(key: String): Lyrics? = entries[key]

    @Synchronized operator fun set(key: String, lyrics: Lyrics) { entries[key] = lyrics }

    @Synchronized fun putIfAbsent(key: String, lyrics: Lyrics) {
        if (key !in entries) entries[key] = lyrics
    }

    /** The first kept value whose key matches [predicate], least recently used first. */
    @Synchronized fun firstByKey(predicate: (String) -> Boolean): Lyrics? =
        entries.entries.firstOrNull { predicate(it.key) }?.value

    /** Whether any kept key starts with [prefix]. */
    @Synchronized fun hasKeyStartingWith(prefix: String): Boolean = entries.keys.any { it.startsWith(prefix) }
}
