package com.opentune.data.local

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.source.BundledExtractorsAdapter
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.metadata.id3.BinaryFrame
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import com.opentune.data.DebugLog as Log
import com.opentune.data.lyrics.LrcParser
import com.opentune.data.lyrics.Lyrics
import com.opentune.data.lyrics.LyricsQuality
import com.opentune.i18n.Tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

/** The lyrics in a music file's own tags: ID3's USLT, MP4's ©lyr, and [KEYS] in FLAC and Ogg. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object EmbeddedLyrics {
    private const val SOURCE = "Local file"
    private const val READ_MS = 5_000L
    private val KEYS = setOf("LYRICS", "UNSYNCEDLYRICS", "SYNCEDLYRICS", "USLT")

    @Volatile private var app: Context? = null

    fun init(context: Context) {
        app = context.applicationContext
    }

    /** What the file of [videoId] carries; null for a song that isn't on the phone, or has none. */
    suspend fun of(videoId: String, durationMs: Long): Lyrics? {
        val context = app?.takeIf { LocalMusic.isLocal(videoId) } ?: return null
        return try {
            withTimeoutOrNull(READ_MS) { runInterruptible(Dispatchers.IO) { read(context, LocalMusic.contentUri(videoId)) } }
                ?.let { lyricsOf(it, durationMs) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d("Lyrics", "no tags read for $videoId: ${e.message}")
            null
        }
    }

    /** Reads [uri] as the player would, up to where its tracks (and so its tags) are known. */
    internal fun read(context: Context, uri: Uri): String? {
        val formats = mutableMapOf<Int, Format>()
        val tracks = mutableSetOf<Int>()
        var listed = false
        val output = object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                tracks += id
                return object : TrackOutput by DiscardingTrackOutput() {
                    override fun format(format: Format) { formats[id] = format }
                }
            }
            override fun endTracks() { listed = true }
            override fun seekMap(seekMap: SeekMap) = Unit
        }
        val source = DefaultDataSource.Factory(context).createDataSource()
        val extractor = BundledExtractorsAdapter(DefaultExtractorsFactory())
        try {
            val position = PositionHolder()
            var result = Extractor.RESULT_SEEK
            while (result != Extractor.RESULT_END_OF_INPUT && !(listed && tracks.isNotEmpty() && formats.size == tracks.size)) {
                if (Thread.interrupted()) throw InterruptedException()
                // An MP4's tags can sit after its audio: the extractor asks to be taken there.
                if (result == Extractor.RESULT_SEEK) {
                    source.close()
                    val at = position.position
                    val left = source.open(DataSpec.Builder().setUri(uri).setPosition(at).build())
                    extractor.init(source, uri, source.responseHeaders, at, if (left == C.LENGTH_UNSET.toLong()) left else at + left, output)
                }
                result = extractor.read(position)
            }
        } finally {
            extractor.release()
            source.close()
        }
        return formats.values.firstNotNullOfOrNull { it.metadata?.let(::textIn) }
    }

    internal fun textIn(metadata: Metadata): String? = (0 until metadata.length()).map { metadata[it] }.mapNotNull { entry ->
        when {
            // media3 hands USLT over unread, and MP4's ©lyr as a text frame of the same name.
            entry is BinaryFrame && entry.id == "USLT" -> uslt(entry.data)
            entry is TextInformationFrame && entry.id == "USLT" -> entry.values.joinToString("\n")
            // Where ffmpeg puts an MP3's.
            entry is TextInformationFrame && entry.id == "TXXX" && entry.description?.uppercase() in KEYS -> entry.values.joinToString("\n")
            entry is VorbisComment && entry.key.uppercase() in KEYS -> entry.value
            else -> null
        }?.takeIf { it.isNotBlank() }
        // A file can carry both: the timed ones are wanted.
    }.let { found -> found.firstOrNull { LrcParser.parse(it).isNotEmpty() } ?: found.firstOrNull() }

    /** ID3's USLT: the encoding, a three-letter language, a description ended by a zero, then the words. */
    internal fun uslt(data: ByteArray): String? {
        if (data.size < 5) return null
        val charset = when (data[0].toInt()) {
            0 -> Charsets.ISO_8859_1
            1 -> Charsets.UTF_16
            2 -> Charsets.UTF_16BE
            3 -> Charsets.UTF_8
            else -> return null
        }
        val unit = if (data[0].toInt() in 1..2) 2 else 1
        val end = (4..data.size - unit step unit).firstOrNull { at -> (0 until unit).all { data[at + it] == 0.toByte() } } ?: return null
        return String(data, end + unit, data.size - end - unit, charset).trim('\u0000', '\uFEFF')
    }

    internal fun lyricsOf(text: String, durationMs: Long): Lyrics? {
        val source = Tr.t(SOURCE)
        val synced = Lyrics.Synced(LrcParser.parse(text, durationMs), source)
        val timed = synced.lines.isNotEmpty() && !LyricsQuality.untimed(synced)
        return LyricsQuality.tidy(if (timed) synced else Lyrics.Plain(text, source), durationMs)
            .takeIf { if (it is Lyrics.Synced) it.lines.isNotEmpty() else (it as Lyrics.Plain).text.isNotEmpty() }
    }
}
