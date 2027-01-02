package com.opentune.data

private val DIGITS = "0123456789abcdef".toCharArray()

/**
 * These bytes in lower-case hex. `"%02x".format` for each byte makes a formatter and several
 * strings every time: naming a big library's covers that way made over 100 MB of garbage.
 */
internal fun ByteArray.toHex(): String {
    val out = CharArray(size * 2)
    for (i in indices) {
        val byte = this[i].toInt()
        out[2 * i] = DIGITS[(byte shr 4) and 15]
        out[2 * i + 1] = DIGITS[byte and 15]
    }
    return String(out)
}
