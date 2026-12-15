package com.opentune.data.library

/**
 * A local file with a bare filename and no tags, matched against the
 * library the listener already has: Mornye fills missing metadata from
 * its catalogues; here the catalogue is the listener's own Liked Music,
 * so a match is a song they already know, never a stranger's guess.
 * Only a confident match is offered, and applying it stays their call.
 */
object MetadataMatch {

    data class Match(val song: SongRef, val confidence: Double)

    /** The best library match for a local file's name, or null below confidence. */
    fun bestFor(fileName: String, library: List<SongRef>): Match? {
        val parsed = parse(fileName)
        if (parsed.title.isBlank()) return null
        var best: Match? = null
        for (song in library) {
            val titleScore = similarity(parsed.title, Duplicates.normalize(song.title))
            if (titleScore < 0.8) continue
            val artistScore = if (parsed.artist.isBlank()) 0.5
                else similarity(parsed.artist, Duplicates.normalize(song.artist))
            val confidence = titleScore * 0.7 + artistScore * 0.3
            if (confidence >= 0.75 && (best == null || confidence > best.confidence)) {
                best = Match(song, confidence)
            }
        }
        return best
    }

    internal data class Parsed(val artist: String, val title: String)

    /** "Artist - Title (Official Audio).mp3" -> artist/title, normalized. */
    internal fun parse(fileName: String): Parsed {
        val stem = fileName.substringBeforeLast('.')
            .replace(Regex("""[\(\[][^)\]]*[\)\]]"""), " ")
            .replace('_', ' ')
            .trim()
        val parts = stem.split(Regex("""\s+-\s+"""), limit = 2)
        return if (parts.size == 2) {
            Parsed(Duplicates.normalize(parts[0]), Duplicates.normalize(parts[1]))
        } else {
            Parsed("", Duplicates.normalize(stem))
        }
    }

    /** Token overlap similarity in 0..1. */
    internal fun similarity(a: String, b: String): Double {
        if (a.isBlank() || b.isBlank()) return 0.0
        if (a == b) return 1.0
        val left = a.split(' ').toSet()
        val right = b.split(' ').toSet()
        val shared = left.intersect(right).size
        return shared.toDouble() / maxOf(left.size, right.size)
    }
}
