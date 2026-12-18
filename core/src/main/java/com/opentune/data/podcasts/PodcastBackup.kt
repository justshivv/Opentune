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

        /** Validate before replacing any other section. Keep private URLs out of error messages. */
        fun decode(value: JsonElement): PodcastBackup = runCatching {
            json.decodeFromJsonElement(serializer(), value).also { data ->
                data.shows.forEach { checkShow(it.browseId) }
                data.progress.forEach { row ->
                    require(row.positionMs >= 0 && row.durationMs >= 0 && row.updatedAt >= 0)
                    val id = row.episode.videoId
                    require(id.isNotBlank())
                    if (PodcastFeeds.isFeedEpisode(id)) require(PodcastFeeds.urlOf(id).toHttpUrlOrNull() != null)
                    row.episode.showBrowseId?.let(::checkShow)
                }
                require(data.topics.values.all { it >= 0 })
            }
        }.getOrElse { error("Invalid podcast data") }

        private fun checkShow(id: String) {
            require(id.isNotBlank())
            if (PodcastFeeds.isFeedShow(id)) require(PodcastFeeds.feedUrlOf(id).toHttpUrlOrNull() != null)
        }
    }
}
