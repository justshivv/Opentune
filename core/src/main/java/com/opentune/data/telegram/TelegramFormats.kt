package com.opentune.data.telegram

/**
 * Which files in a chat are music, and which of those the player can play.
 *
 * Music is a message sent as audio, or a document whose MIME type is audio or whose name ends
 * in an audio extension. Playable is what Media3's extractors read and Android (or the app's
 * own FFmpeg decoder, for Dolby) decodes: MP3, FLAC, AAC and ALAC in M4A/MP4, Ogg Vorbis and
 * Opus, WAV, Matroska/WebM audio, AMR, AC-3 and E-AC-3. ALAC plays where the phone has a
 * decoder for it. WavPack, Monkey's Audio (APE), WMA, DSD, AIFF and the like are counted as
 * skipped: no extractor for them ships with the player.
 */
object TelegramFormats {
    enum class Verdict { PLAYABLE, UNSUPPORTED, NOT_AUDIO }

    private val PLAYABLE = setOf("mp3", "flac", "m4a", "m4b", "mp4", "aac", "alac", "ogg", "oga", "opus", "wav", "mka", "webm", "weba", "amr", "ac3", "eac3", "ec3")
    /** Extensions that are video when their MIME type doesn't say audio. */
    private val VIDEO_TOO = setOf("mp4", "webm", "mka")
    private val UNSUPPORTED = setOf("wv", "ape", "wma", "dsf", "dff", "aif", "aiff", "aifc", "tta", "mpc", "dts", "tak", "ra", "shn", "mid", "midi")
    /** Audio MIME types that are lists of songs or cue sheets, not songs. */
    private val NOT_SONGS = setOf("audio/x-mpegurl", "audio/mpegurl", "audio/x-scpls", "audio/x-cue")
    private val PLAYABLE_MIME = Regex("""audio/(mpeg|mp3|mpeg3|x-mp3|flac|x-flac|mp4|m4a|x-m4a|aac|x-aac|aacp|alac|ogg|x-ogg|vorbis|opus|wav|x-wav|wave|vnd\.wave|webm|x-matroska|amr|ac3|eac3|vnd\.dolby\.dd-raw)""")

    fun extensionOf(fileName: String): String = fileName.substringAfterLast('.', "").lowercase()

    fun judge(fileName: String, mimeType: String, isAudio: Boolean): Verdict {
        val mime = mimeType.lowercase().substringBefore(';').trim()
        val ext = extensionOf(fileName)
        if (mime in NOT_SONGS || ext in setOf("m3u", "m3u8", "pls", "cue")) return Verdict.NOT_AUDIO
        val audioMime = mime.startsWith("audio/")
        val known = ext in PLAYABLE || ext in UNSUPPORTED
        if (!isAudio && !audioMime && !known) return Verdict.NOT_AUDIO
        if (!isAudio && !audioMime && ext in VIDEO_TOO) return Verdict.NOT_AUDIO
        return when {
            ext in UNSUPPORTED -> Verdict.UNSUPPORTED
            ext in PLAYABLE -> Verdict.PLAYABLE
            PLAYABLE_MIME.matches(mime) -> Verdict.PLAYABLE
            // Telegram's own audio type with no telling name: it plays the common formats.
            isAudio && (mime.isEmpty() || mime == "application/octet-stream") -> Verdict.PLAYABLE
            else -> Verdict.UNSUPPORTED
        }
    }

    /** What [media] is, as music. */
    fun judge(media: TgMedia): Verdict = judge(media.fileName, media.mimeType, media.isAudio)
}
