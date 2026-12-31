package com.opentune.data.library

/**
 * The same song twice in the library: a single and its album cut, a
 * remaster beside the original, a feat. credit spelled two ways. Mornye
 * hunts these in a local library; here the hunt is over SongRefs, and it
 * only reports groups — removing is the listener's call, never automatic.
 */
object Duplicates {

    data class Group(val key: String, val songs: List<SongRef>) {
        /** The copy worth keeping: the album cut with the fullest label. */
        val keep: SongRef get() = songs.maxByOrNull { score(it) } ?: songs.first()

        /**
         * [kept], the ids of the copies to keep, with [id] kept if it wasn't and let go if it was.
         * One always stays: letting the last one go keeps the best of the others in its place.
         */
        fun toggled(kept: Set<String>, id: String): Set<String> = when {
            id !in kept -> kept + id
            kept.size > 1 -> kept - id
            else -> setOf(songs.filter { it.videoId != id }.maxByOrNull(::score)?.videoId ?: id)
        }

        private fun score(song: SongRef): Int =
            (if (!song.albumName.isNullOrBlank()) 2 else 0) +
                    (if (!song.durationText.isNullOrBlank()) 1 else 0) +
                    (if (!song.thumbnailUrl.isNullOrBlank()) 1 else 0)
    }

    /** Groups of two or more that are the same recording wearing different labels. */
    fun find(songs: List<SongRef>): List<Group> =
        songs.groupBy(::keyOf)
            .filterValues { it.size > 1 }
            .map { (key, group) -> Group(key, group) }
            .sortedByDescending { it.songs.size }

    internal fun keyOf(song: SongRef): String =
        "${normalize(song.title)}|${normalize(song.artist)}|${durationBucket(song.durationText)}"

    private val BRACKETS = Regex("""[\(\[][^)\]]*[\)\]]""")
    private val FEAT = Regex("""\b(feat|ft|featuring|with)\b.*$""")
    private val NOISE = Regex("""\b(remaster(ed)?|deluxe|explicit|clean|single|version|edit|mono|stereo)\b""")
    private val NON_WORD = Regex("""[^\p{L}\p{N}]+""")

    private val SPACES = Regex("""\s+""")

    fun normalize(text: String): String =
        text.lowercase()
            .replace(BRACKETS, " ")
            .replace(FEAT, " ")
            .replace(NOISE, " ")
            .replace(NON_WORD, " ")
            .trim()
            .replace(SPACES, " ")

    /** Durations within three seconds are the same cut; unknown stays its own bucket. */
    internal fun durationBucket(durationText: String?): String {
        val parts = durationText?.split(":")?.mapNotNull { it.trim().toIntOrNull() } ?: return "?"
        if (parts.isEmpty()) return "?"
        val seconds = parts.fold(0) { acc, part -> acc * 60 + part }
        return (seconds / 3).toString()
    }
}
