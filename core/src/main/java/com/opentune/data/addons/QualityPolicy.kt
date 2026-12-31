package com.opentune.data.addons

/**
 * The listener's quality choice for add-on sources, AerTune first among them.
 *
 * AUTO asks for the best the source has and steps down by itself: hi-res on a
 * free connection, plain lossless on a metered one, so a song never stalls
 * chasing bits the network cannot carry. A fixed choice is respected exactly:
 * the source is asked for that tier and no other, and a fixed HIGH accepts the
 * compressed file the source offers instead of passing the song over.
 */
enum class QualityMode { AUTO, HI_RES, LOSSLESS, HIGH }

object QualityPolicy {
    /** The tier name add-ons are asked at for [mode] on this connection. */
    fun tier(mode: QualityMode, metered: Boolean): String = when (mode) {
        QualityMode.AUTO -> if (metered) "LOSSLESS" else "HI_RES_LOSSLESS"
        QualityMode.HI_RES -> "HI_RES_LOSSLESS"
        QualityMode.LOSSLESS -> "LOSSLESS"
        QualityMode.HIGH -> "HIGH"
    }

    /** Whether a compressed answer may play: only when the listener fixed HIGH. */
    fun acceptsCompressed(mode: QualityMode): Boolean = mode == QualityMode.HIGH

    /** The stored name, read back safely: anything unknown is AUTO. */
    fun parse(raw: String?): QualityMode =
        QualityMode.entries.firstOrNull { it.name == raw } ?: QualityMode.AUTO
}
