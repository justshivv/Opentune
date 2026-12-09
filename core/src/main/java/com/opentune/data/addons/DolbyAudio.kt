package com.opentune.data.addons

import java.util.Locale

/**
 * Dolby audio from add-ons: Dolby Digital (AC-3), Dolby Digital Plus (E-AC-3), and Dolby Atmos
 * (E-AC-3 with objects, "JOC", or AC-4). These are lossy formats, so they take their own path
 * beside the lossless one: an add-on is asked for them only when the listener turned Dolby on
 * and this device can play them (see com.opentune.playback.DolbyOutput), and a file is taken
 * only once its first bytes say it is Dolby audio and not encrypted.
 */
object DolbyAudio {
    /** The codec names a Dolby stream carries here, normalised. */
    val CODECS = setOf("ac3", "eac3", "eac3-joc", "ac4")

    fun isDolby(codec: String?): Boolean = codec in CODECS

    /** The codec [value] names (a codec string, a MIME type, an extension or a label), or null when it names no Dolby format. */
    fun codecOf(value: String): String? {
        val v = value.trim().lowercase(Locale.ROOT).substringBefore(';').trim()
            .removePrefix("audio/").removePrefix("x-").replace('_', '-')
        return when (v) {
            "ac3", "ac-3", "dolby digital", "dd" -> "ac3"
            "eac3", "e-ac3", "e-ac-3", "ec-3", "ec3", "dolby digital plus", "ddp", "dd+" -> "eac3"
            "eac3-joc", "e-ac-3-joc", "ec+3", "eac3joc", "ddp-atmos", "ddp atmos", "dolby atmos", "atmos" -> "eac3-joc"
            "ac4", "ac-4", "ac4-ims", "dolby ac-4" -> "ac4"
            else -> null
        }
    }

    /** Words an add-on's quality option uses for its Dolby tier. */
    private val TIER_WORDS = listOf("atmos", "dolby", "spatial", "eac3", "e-ac-3", "ec-3", "ac4", "ac-4", "ddp")

    /** The quality option of an add-on's that asks for Dolby audio, or null when it offers none. */
    fun tier(options: List<String>): String? = options.firstOrNull { option ->
        val o = option.lowercase(Locale.ROOT)
        TIER_WORDS.any { it in o }
    }

    /** What a Dolby file's first bytes say. */
    enum class Header {
        /** Dolby audio: a raw AC-3, E-AC-3 or AC-4 stream, or an MP4 whose sample description is one. */
        DOLBY,
        /** Something else: another codec, or a page of text where the file should be. */
        NOT_DOLBY,
        /** Encrypted (an MP4 with protection boxes): not playable here. */
        PROTECTED,
        /** Not readable from the start alone (an MP4 indexed at its end, Matroska): the decoder says once it plays. */
        UNCHECKED,
    }

    /** Reads [bytes], the start of a file an add-on called Dolby. */
    fun header(bytes: ByteArray): Header {
        if (bytes.isEmpty()) return Header.UNCHECKED
        val start = String(bytes, 0, minOf(bytes.size, 64), Charsets.ISO_8859_1).trimStart()
        if (start.firstOrNull() in setOf('<', '{', '[')) return Header.NOT_DOLBY
        if (bytes.size < 12) return Header.UNCHECKED
        fun u(i: Int) = bytes[i].toInt() and 0xff
        fun ascii(at: Int, length: Int) = if (bytes.size >= at + length) String(bytes, at, length, Charsets.ISO_8859_1) else ""
        return when {
            // AC-3 and E-AC-3 frames open with the sync word 0x0B77.
            u(0) == 0x0b && u(1) == 0x77 -> Header.DOLBY
            // AC-4 frames open with 0xAC40 or 0xAC41.
            u(0) == 0xac && (u(1) == 0x40 || u(1) == 0x41) -> Header.DOLBY
            ascii(4, 4) == "ftyp" -> mp4(bytes)
            // Matroska/WebM: the decoder says which codec once it plays.
            u(0) == 0x1a && u(1) == 0x45 && u(2) == 0xdf && u(3) == 0xa3 -> Header.UNCHECKED
            // MPEG-TS (HLS segments outside a playlist): packets every 188 bytes from 0x47.
            u(0) == 0x47 && (bytes.size < 189 || u(188) == 0x47) -> Header.UNCHECKED
            else -> Header.NOT_DOLBY
        }
    }

    /**
     * An MP4's sample description, where its first bytes hold it: `ac-3`, `ec-3` or `ac-4` is
     * Dolby; protection boxes (`enca`, `sinf`, `tenc`, `pssh`) mean it's encrypted; another
     * codec's entry alone means it isn't Dolby. Where the index comes at the end, unchecked.
     */
    private fun mp4(bytes: ByteArray): Header {
        val text = String(bytes, Charsets.ISO_8859_1)
        return when {
            listOf("enca", "sinf", "tenc", "pssh").any { it in text } -> Header.PROTECTED
            listOf("ac-3", "ec-3", "ac-4", "dac3", "dec3", "dac4").any { it in text } -> Header.DOLBY
            listOf("mp4a", "fLaC", "dfLa", "alac", "Opus").any { it in text } -> Header.NOT_DOLBY
            else -> Header.UNCHECKED
        }
    }

    /** The name a Dolby [codec] goes by, for the pipeline's lines. */
    fun name(codec: String?): String = when (codec) {
        "eac3-joc", "ac4" -> "Dolby Atmos"
        "eac3" -> "Dolby Digital Plus"
        "ac3" -> "Dolby Digital"
        else -> "Dolby"
    }
}
