package com.opentune.playback

/**
 * DSD over PCM: sixteen DSD bits ride in the low half of a 24-bit PCM
 * sample, the top byte alternating the DoP markers 0x05 and 0xFA so a
 * DAC that knows DoP recognises the stream and unwraps it bit-perfect.
 * Pure packing, testable without a DAC; sending it anywhere is the USB
 * driver's job, and only behind the listener's explicit opt-in, because
 * a DAC that does not know DoP plays it as noise.
 */
object DopPacker {

    const val MARKER_A = 0x05
    const val MARKER_B = 0xFA

    /** The PCM carrier rate for a DSD rate: DSD64 rides at 176.4 kHz. */
    fun carrierRateHz(dsdRateHz: Int): Int = dsdRateHz / 16

    /**
     * Packs per-channel DSD bytes into interleaved 24-bit little-endian
     * PCM frames. Channels must carry the same byte count, even.
     */
    fun pack(channels: List<ByteArray>): ByteArray {
        require(channels.isNotEmpty()) { "no channels" }
        val bytes = channels[0].size
        require(bytes % 2 == 0) { "DSD bytes pair into frames" }
        require(channels.all { it.size == bytes }) { "channels must match" }
        val frames = bytes / 2
        val out = ByteArray(frames * channels.size * 3)
        var at = 0
        for (frame in 0 until frames) {
            val marker = if (frame % 2 == 0) MARKER_A else MARKER_B
            for (channel in channels) {
                out[at++] = channel[frame * 2 + 1]
                out[at++] = channel[frame * 2]
                out[at++] = marker.toByte()
            }
        }
        return out
    }

    /**
     * Splits DSF's block-interleaved data (one block per channel in turn)
     * back into per-channel bytes.
     */
    fun deinterleaveDsf(data: ByteArray, channels: Int, blockSize: Int): List<ByteArray> {
        require(channels > 0 && blockSize > 0) { "bad layout" }
        val perChannel = data.size / channels
        val out = List(channels) { ByteArray(perChannel) }
        var read = 0
        val written = IntArray(channels)
        while (read < data.size) {
            for (channel in 0 until channels) {
                val take = minOf(blockSize, data.size - read, perChannel - written[channel])
                if (take <= 0) continue
                data.copyInto(out[channel], written[channel], read, read + take)
                written[channel] += take
                read += take
            }
        }
        return out
    }
}
