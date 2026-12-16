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
        progress = (progress + other.progress)
            .sortedWith(compareByDescending<Podcasts.Progress> { it.hasProgress }.thenByDescending { it.updatedAt })
            .distinctBy { it.episode.videoId }.take(Podcasts.MAX_PROGRESS),
        topics = (topics.keys + other.topics.keys).associateWith { maxOf(topics[it] ?: 0, other.topics[it] ?: 0) },
    )

    companion object {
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
