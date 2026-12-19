package com.opentune.data.podcasts

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Also the existing on-device format. Feed identifiers can contain private URLs. */
@Serializable
@ConsistentCopyVisibility
data class PodcastBackup internal constructor(
    val shows: List<PodcastShow> = emptyList(),
    val progress: List<Podcasts.Progress> = emptyList(),
    val topics: Map<String, Int> = emptyMap(),
) {
    internal fun mergedWith(other: PodcastBackup): PodcastBackup = PodcastBackup(
        shows = (shows + other.shows).distinctBy { it.browseId },
        progress = retainedProgress(progress + other.progress),
        topics = (topics.keys + other.topics.keys).associateWith { maxOf(topics[it] ?: 0, other.topics[it] ?: 0) },
    )

    companion object {
        /**
         * One row per episode, the one with progress first, then the newest. Played history and
         * queued-only rows are capped apart: a full history can't push out the episodes a queue
         * just registered, whose positions then wouldn't be kept.
         */
        internal fun retainedProgress(rows: Collection<Podcasts.Progress>): List<Podcasts.Progress> {
            val (history, queued) = rows.sortedWith(progressOrder)
                .distinctBy { it.episode.videoId }.partition { it.hasProgress }
            return history.take(Podcasts.MAX_PROGRESS) + queued.take(PodcastFeeds.MAX_EPISODES)
        }

        private val progressOrder = compareByDescending<Podcasts.Progress> { it.hasProgress }
            .thenByDescending { it.updatedAt }.thenByDescending { it.markedUnplayed }
            .thenByDescending { it.finished }.thenByDescending { it.positionMs }
            .thenByDescending { it.durationMs }.thenBy { it.episode.videoId }

        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Reads an imported podcast section, before any other section replaces anything. A section
         * that isn't podcast data fails (with no private URL in the message). Single rows that
         * don't check out (a feed address that isn't a web address, a negative position) are left
         * out rather than failing the whole import: the app keeps some such rows itself, and
         * shouldn't refuse its own backup over one.
         */
        fun decode(value: JsonElement): PodcastBackup {
            val data = runCatching { json.decodeFromJsonElement(serializer(), value) }.getOrElse { error("Invalid podcast data") }
            return PodcastBackup(
                shows = data.shows.filter { runCatching { checkShow(it.browseId) }.isSuccess },
                progress = data.progress.filter { row -> runCatching { checkRow(row) }.isSuccess },
                topics = data.topics.filterValues { it >= 0 },
            )
        }

        private fun checkRow(row: Podcasts.Progress) {
            require(row.positionMs >= 0 && row.durationMs >= 0 && row.updatedAt >= 0)
            val id = row.episode.videoId
            require(id.isNotBlank())
            if (PodcastFeeds.isFeedEpisode(id)) require(PodcastFeeds.urlOf(id).toHttpUrlOrNull() != null)
            row.episode.showBrowseId?.let(::checkShow)
        }

        private fun checkShow(id: String) {
            require(id.isNotBlank())
            if (PodcastFeeds.isFeedShow(id)) require(PodcastFeeds.feedUrlOf(id).toHttpUrlOrNull() != null)
        }
    }
}
