package com.opentune.data.download

import com.opentune.i18n.Tr

/**
 * What the one notification says of all the downloads under way: how far they are together, and
 * which of how many. Each job used to show its own song in it, so with three at once it jumped
 * between them, and never said how many were left.
 */
internal object DownloadNotice {
    /** [percent] is null until anything has come in. */
    data class Shown(val title: String, val text: String, val percent: Int?)

    /** The downloads since there were last none: the finished ones still count, or "3 of 20" would never get past 1. */
    private val batch = HashSet<String>()

    @Synchronized
    fun of(entries: Map<String, DownloadEntry>, song: String): Shown {
        val going = entries.filterValues(::underWay)
        if (batch.none(going::containsKey)) batch.clear()
        // Failed or removed ones are no longer waited for.
        batch.removeAll { id -> id !in going && entries[id]?.state != DownloadState.DONE }
        batch += going.keys
        val total = batch.size
        val finished = total - going.size
        val along = finished + going.values.sumOf { (it.upgrade?.progress ?: it.progress).toDouble() }
        val percent = if (total == 0 || along <= 0.0) null else (along * 100 / total).toInt().coerceIn(0, 100)
        return Shown(
            title = percent?.let { Tr.f("Downloading {0}%", it) } ?: Tr.t("Downloading"),
            text = if (total > 1) "${Tr.f("{0} of {1}", minOf(finished + 1, total), total)} · $song" else song,
            percent = percent,
        )
    }

    /** Smart downloads still waiting (for Wi-Fi, say) aren't something being downloaded now. */
    private fun underWay(e: DownloadEntry) = when (e.state) {
        DownloadState.DOWNLOADING -> true
        DownloadState.QUEUED -> !e.smartDownload
        DownloadState.DONE -> e.upgrade != null
        DownloadState.FAILED -> false
    }
}
