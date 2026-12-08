package com.opentune.data.telegram

import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import kotlinx.serialization.Serializable

/** What one source says about a song. Blank text counts as nothing said. */
@Serializable
data class TrackInfo(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val albumArtist: String? = null,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val year: Int? = null,
    val genre: String? = null,
    val durationMs: Long = 0,
)

/** A file's own tags and its embedded picture. */
class EmbeddedTags(val info: TrackInfo, val picture: ByteArray?)

/** A file read by position, as the tag reader asks for it. */
interface RangeMedia {
    val size: Long
    /** Bytes read into [buffer], or -1 at the end. */
    fun readAt(position: Long, buffer: ByteArray, offset: Int, count: Int): Int
}

/** Reads a file's tags; null when it can't. */
fun interface TagReader {
    fun read(media: RangeMedia): EmbeddedTags?
}

/**
 * How a Telegram song is named. What Telegram says comes first (the performer, title and length
 * a music message carries); the file's own tags fill in what it doesn't say, and add what it never
 * says: album, album artist, track and disc number, year and genre. A file with neither is named
 * after its file ("01 - Artist - Title.flac"). Artwork: the picture in the file, then Telegram's
 * album cover thumbnail; with neither, the player's usual cover lookup (AlbumCovers) still runs.
 */
object TelegramMetadata {
    const val UNKNOWN_ARTIST = "Unknown artist"

    fun fromTelegram(media: TgMedia): TrackInfo = TrackInfo(
        title = media.title.clean(),
        artist = media.performer.clean(),
        durationMs = media.durationSeconds.coerceAtLeast(0) * 1000L,
    )

    /** The name a song shows with, from Telegram's word, its tags, and its file name, in that order. */
    fun merge(telegram: TrackInfo, tags: TrackInfo?, fileName: String): TrackInfo {
        val named = fromFileName(fileName)
        return TrackInfo(
            title = telegram.title.clean() ?: tags?.title.clean() ?: named.title ?: fileName.ifBlank { "Untitled" },
            artist = telegram.artist.clean() ?: tags?.artist.clean() ?: tags?.albumArtist.clean() ?: named.artist ?: UNKNOWN_ARTIST,
            album = tags?.album.clean(),
            albumArtist = tags?.albumArtist.clean(),
            trackNumber = tags?.trackNumber?.takeIf { it > 0 } ?: named.trackNumber,
            discNumber = tags?.discNumber?.takeIf { it > 0 },
            year = tags?.year?.takeIf { it in 1000..9999 },
            genre = tags?.genre.clean(),
            durationMs = telegram.durationMs.takeIf { it > 0 } ?: tags?.durationMs?.takeIf { it > 0 } ?: 0,
        )
    }

    /** The picture to show: the file's own, then Telegram's thumbnail. */
    fun art(embedded: String?, thumbnail: String?): String? = embedded ?: thumbnail

    private val LEADING_NUMBER = Regex("""^\s*(\d{1,3})(?:\s*[-._)]\s*|\s+)(?=\S)""")

    /** "01 - Artist - Title.flac", "Artist - Title.mp3", "03. Title.m4a". */
    fun fromFileName(fileName: String): TrackInfo {
        var base = fileName.substringBeforeLast('.').replace('_', ' ').trim()
        if (base.isEmpty()) return TrackInfo()
        var number: Int? = null
        LEADING_NUMBER.find(base)?.let { m ->
            val rest = base.substring(m.range.last + 1)
            if (rest.isNotBlank()) { number = m.groupValues[1].toIntOrNull(); base = rest.trim() }
        }
        val parts = base.split(" - ", " – ", " — ").map { it.trim() }.filter { it.isNotEmpty() }
        return when {
            parts.size >= 2 -> TrackInfo(title = parts.drop(1).joinToString(" - "), artist = parts[0], trackNumber = number)
            else -> TrackInfo(title = base, trackNumber = number)
        }
    }

    /** "3/12" → 3. */
    fun numberOf(text: String?): Int? = text?.trim()?.substringBefore('/')?.trim()?.toIntOrNull()?.takeIf { it > 0 }

    /** "2019-05-01", "2019" → 2019. */
    fun yearOf(text: String?): Int? = text?.let { Regex("""\b(\d{4})\b""").find(it)?.groupValues?.get(1)?.toIntOrNull() }

    private fun String?.clean(): String? = this?.trim()?.takeIf { it.isNotEmpty() && it != "<unknown>" }
}

/**
 * The tag reader the phone's own files are read with ([com.opentune.data.local.MusicFolder]):
 * Android's MediaMetadataRetriever, here over a [RangeMedia] so only the parts of the file it
 * looks at (the head, and the tail for an ID3v1 tag or an MP4 index at the end) are fetched.
 */
object PlatformTagReader : TagReader {
    override fun read(media: RangeMedia): EmbeddedTags? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(object : MediaDataSource() {
                override fun getSize(): Long = media.size
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = media.readAt(position, buffer, offset, size)
                override fun close() {}
            })
            fun key(k: Int) = r.extractMetadata(k)
            EmbeddedTags(
                TrackInfo(
                    title = key(MediaMetadataRetriever.METADATA_KEY_TITLE),
                    artist = key(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                    album = key(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                    albumArtist = key(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                    trackNumber = TelegramMetadata.numberOf(key(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)),
                    discNumber = TelegramMetadata.numberOf(key(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER)),
                    year = TelegramMetadata.yearOf(key(MediaMetadataRetriever.METADATA_KEY_YEAR) ?: key(MediaMetadataRetriever.METADATA_KEY_DATE)),
                    genre = key(MediaMetadataRetriever.METADATA_KEY_GENRE),
                    durationMs = key(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0,
                ),
                runCatching { r.embeddedPicture }.getOrNull(),
            )
        } catch (e: Exception) {
            null
        } finally {
            runCatching { r.release() }
        }
    }
}
