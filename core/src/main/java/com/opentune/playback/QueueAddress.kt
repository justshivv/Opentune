package com.opentune.playback

import android.net.Uri
import com.opentune.data.telegram.Telegram

/**
 * The address a queued song should play from now, when [uri] was made before what it depends on was
 * read: null when it's right as it is, and [Uri.EMPTY] when it still has none but may get one. Only an
 * empty address, or the plain one every YouTube song starts with, is ever changed.
 */
internal fun newAddress(id: String, uri: Uri, now: (String) -> Uri = ::trackUri): Uri? {
    if (uri != Uri.EMPTY && uri != streamUri(id, upgraded = false) && uri != streamUri(id, upgraded = true)) return null
    val fresh = now(id)
    return when {
        fresh == Uri.EMPTY -> fresh.takeIf { Telegram.isTelegram(id) }
        fresh == uri -> null
        // Which YouTube stream it was on is kept: only a file, or an address at last, takes its place.
        uri != Uri.EMPTY && videoIdOf(fresh) != null -> null
        else -> fresh
    }
}

/** Whether two picture addresses are the same picture: YouTube names each size and format by its itag. */
internal fun samePicture(a: String?, b: String?): Boolean {
    if (a == null || b == null) return false
    if (a == b) return true
    fun itag(url: String) = Regex("[?&/]itag[=/](\\d+)").find(url)?.groupValues?.get(1)
    return itag(a)?.let { it == itag(b) } == true
}
