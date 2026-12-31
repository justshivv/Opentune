package com.opentune.playback

/**
 * A DSF file's header, read plainly: what rate the DSD runs at, how many
 * channels, how long it plays. The first brick of DSD support the way
 * Mornye's direct USB driver needs it, before any DAC is involved.
 */
object DsfFile {

    data class Info(
        val channels: Int,
        val sampleRateHz: Int,
        val bitsPerSample: Int,
        val sampleCount: Long,
        val blockSizePerChannel: Int,
        val dataOffset: Long,
        val dataBytes: Long,
    ) {
        val durationMs: Long get() = if (sampleRateHz > 0) sampleCount * 1000 / sampleRateHz else 0
        /** DSD64, DSD128... by the 44.1 kHz family multiple. */
        val dsdRate: Int get() = sampleRateHz / 44_100
    }

    /** Parses the DSD and fmt chunks at the head of [bytes]; null when not DSF. */
    fun parse(bytes: ByteArray): Info? {
        if (bytes.size < 92) return null
        if (!bytes.regionMatches(0, "DSD ")) return null
        val dsdChunkSize = bytes.le64(4)
        if (dsdChunkSize < 28) return null
        val fmtAt = dsdChunkSize.toInt()
        if (fmtAt + 52 > bytes.size) return null
        if (!bytes.regionMatches(fmtAt, "fmt ")) return null
        val channels = bytes.le32(fmtAt + 24)
        val sampleRate = bytes.le32(fmtAt + 28)
        val bits = bytes.le32(fmtAt + 32)
        val sampleCount = bytes.le64(fmtAt + 36)
        val blockSize = bytes.le32(fmtAt + 44)
        if (channels <= 0 || sampleRate <= 0) return null
        val dataAt = fmtAt + bytes.le64(fmtAt + 4).toInt()
        if (dataAt + 12 > bytes.size || !bytes.regionMatches(dataAt, "data")) return null
        val dataBytes = bytes.le64(dataAt + 4) - 12
        return Info(channels, sampleRate, bits, sampleCount, blockSize, dataAt + 12L, dataBytes)
    }

    private fun ByteArray.regionMatches(at: Int, text: String): Boolean {
        if (at < 0 || at + text.length > size) return false
        for (i in text.indices) if (this[at + i] != text[i].code.toByte()) return false
        return true
    }

    private fun ByteArray.le32(at: Int): Int =
        (this[at].toInt() and 0xFF) or
            ((this[at + 1].toInt() and 0xFF) shl 8) or
            ((this[at + 2].toInt() and 0xFF) shl 16) or
            ((this[at + 3].toInt() and 0xFF) shl 24)

    private fun ByteArray.le64(at: Int): Long =
        (le32(at).toLong() and 0xFFFF_FFFFL) or (le32(at + 4).toLong() shl 32)
}
