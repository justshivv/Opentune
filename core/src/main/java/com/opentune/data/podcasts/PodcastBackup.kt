package com.opentune.data.podcasts

import java.security.MessageDigest
import java.util.Base64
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
    // Older files have no dates. An explicit follow or removal wins over those.
    val followedAt: Map<String, Long> = emptyMap(),
    // Keep only a digest of the ID after removal. RSS IDs contain the feed address.
    val removedAt: Map<String, Long> = emptyMap(),
) {
    internal fun subscription(show: PodcastShow, on: Boolean, now: Long): PodcastBackup {
        val id = show.browseId
        val key = digest(id)
        val at = maxOf(now, (followedAt[id] ?: 0) + 1, (removedAt[key] ?: 0) + 1)
        val rest = shows.filterNot { it.browseId == id }
        return copy(
            shows = if (on) listOf(show.copy(description = null)) + rest else rest,
            followedAt = if (on) followedAt + (id to at) else followedAt - id,
            removedAt = if (on) removedAt - key else removedAt + (key to at),
        )
    }

    /** Per-show and per-episode decisions make duplicates, partial deliveries and replays harmless. */
    internal fun mergedWith(other: PodcastBackup): PodcastBackup {
        val removed = latest(removedAt, other.removedAt).toMutableMap()
        val followed = latest(followedAt, other.followedAt).toMutableMap()
        val incoming = other.shows.associateBy { it.browseId }
        val kept = (shows + other.shows).distinctBy { it.browseId }.filter { show ->
            val id = show.browseId
            val key = digest(id)
            val keep = (followed[id] ?: 0L) > (removed[key] ?: -1L)
            if (keep) removed.remove(key) else followed.remove(id)
            keep
        }.map { show ->
            val id = show.browseId
            if ((other.followedAt[id] ?: 0L) > (followedAt[id] ?: 0L)) incoming[id] ?: show else show
        }
        return PodcastBackup(
            shows = kept,
            progress = retainedProgress(progress + other.progress),
            topics = (topics.keys + other.topics.keys).associateWith { maxOf(topics[it] ?: 0, other.topics[it] ?: 0) },
            followedAt = followed,
            removedAt = removed,
        )
    }

    internal fun validate() {
        val latest = System.currentTimeMillis() + 24 * 60 * 60_000L
        val ids = shows.mapTo(hashSetOf()) { it.browseId.also(::checkShow) }
        require(followedAt.all { (id, at) -> id in ids && at in 0..latest })
        require(removedAt.all { (key, at) -> key.length == 43 && at in 0..latest })
        progress.forEach { row ->
            require(row.positionMs >= 0 && row.durationMs >= 0 && row.updatedAt in 0..latest)
            val id = row.episode.videoId
            require(id.isNotBlank())
            if (PodcastFeeds.isFeedEpisode(id)) require(PodcastFeeds.urlOf(id).toHttpUrlOrNull() != null)
            row.episode.showBrowseId?.let(::checkShow)
        }
        require(topics.values.all { it >= 0 })
    }

    companion object {
        private fun digest(id: String) = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(id.toByteArray()))

        private fun latest(a: Map<String, Long>, b: Map<String, Long>) =
            (a.keys + b.keys).associateWith { maxOf(a[it] ?: 0, b[it] ?: 0) }

        // Playback uses queued rows to identify podcasts before their first position is
        // saved. Reserve room for one full feed without evicting any listening history.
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
            json.decodeFromJsonElement(serializer(), value).also { it.validate() }
        }.getOrElse { error("Invalid podcast data") }

        private fun checkShow(id: String) {
            require(id.isNotBlank())
            if (PodcastFeeds.isFeedShow(id)) require(PodcastFeeds.feedUrlOf(id).toHttpUrlOrNull() != null)
        }
    }
}
