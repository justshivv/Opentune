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

    /** [song] is named when nothing in [entries] is under way. */
    @Synchronized
    fun of(entries: Map<String, DownloadEntry>, song: String): Shown {
        val going = entries.filterValues { !it.smartDownload && underWay(it) }
        if (batch.none(going::containsKey)) batch.clear()
        // Failed or removed ones are no longer waited for.
        batch.removeAll { id -> id !in going && entries[id]?.state != DownloadState.DONE }
        batch += going.keys
        // Smart downloads aren't counted: most of them wait, for Wi-Fi or a charge. Alone, the one coming in shows.
        val named = first(going.values) ?: first(entries.values.filter { it.smartDownload && it.state == DownloadState.DOWNLOADING })
        val total = batch.size
        val finished = total - going.size
        val along = if (total == 0) named?.let(::along) ?: 0.0 else (finished + going.values.sumOf(::along)) / total
        val percent = if (along <= 0.0) null else (along * 100).toInt().coerceIn(0, 100)
        val title = named?.song?.title ?: song
        return Shown(
            title = percent?.let { Tr.f("Downloading {0}%", it) } ?: Tr.t("Downloading"),
            text = if (total > 1) "${Tr.f("{0} of {1}", minOf(finished + 1, total), total)} · $title" else title,
            percent = percent,
        )
    }

    fun underWay(e: DownloadEntry) = e.state == DownloadState.DOWNLOADING || e.state == DownloadState.QUEUED || e.upgrade != null

    /** The one asked for first of those coming in, or else of those waiting. */
    private fun first(going: Collection<DownloadEntry>) =
        going.minWithOrNull(compareBy({ it.state != DownloadState.DOWNLOADING && along(it) <= 0.0 }, { it.addedAt }))

    private fun along(e: DownloadEntry): Double = (e.upgrade?.progress ?: e.progress).toDouble()
}
