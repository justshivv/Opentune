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

    /**
     * The rows other devices get: not the ones only queued, nor those of a feed since unfollowed,
     * as they hold its address, which may be private.
     */
    internal fun sharedProgress(): List<Podcasts.Progress> = progress.filter { row ->
        row.hasProgress && row.episode.showBrowseId?.let { PodcastFeeds.isFeedEpisode(row.episode.videoId) && digest(it) in removedAt } != true
    }

    /** An explicit import is a new follow, even when an earlier unfollow is newer than the file. */
    internal fun asImport(local: PodcastBackup, now: Long): PodcastBackup = copy(
        followedAt = shows.associate { show ->
            val id = show.browseId
            id to maxOf(now, (local.removedAt[digest(id)] ?: 0L) + 1, (local.followedAt[id] ?: 0L) + 1)
        },
        removedAt = emptyMap(),
    )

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

    /**
     * This data with what doesn't check out left out: a show or row (see [decode]), and a date
     * for a show not here. A date later than [latest] is left out with its row, and a show
     * followed then with its date (kept without it, it would lose its removal later too).
     */
    internal fun checked(latest: Long = Long.MAX_VALUE): PodcastBackup {
        val kept = shows.filter { show ->
            runCatching { checkShow(show.browseId) }.isSuccess && followedAt[show.browseId]?.let { it in 0..latest } != false
        }
        val ids = kept.mapTo(hashSetOf()) { it.browseId }
        return PodcastBackup(
            shows = kept,
            progress = progress.filter { row -> runCatching { checkRow(row, latest) }.isSuccess },
            topics = topics.filterValues { it >= 0 },
            followedAt = followedAt.filter { (id, at) -> id in ids && at in 0..latest },
            removedAt = removedAt.filter { (key, at) -> key.length == 43 && at in 0..latest },
        )
    }

    /**
     * Another device's data, [checked] against this device's clock plus a day: a date further
     * ahead comes from a clock running fast, and would win every later merge here. What's left
     * out comes again with that device's next part once the clocks agree. Dates are never moved:
     * which of two clocks is wrong can't be told from here.
     */
    internal fun checkedShared(): PodcastBackup = checked(System.currentTimeMillis() + DAY_MS)

    companion object {
        private const val DAY_MS = 24 * 60 * 60_000L

        private fun digest(id: String) = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(id.toByteArray()))

        private fun latest(a: Map<String, Long>, b: Map<String, Long>) =
            (a.keys + b.keys).associateWith { maxOf(a[it] ?: 0, b[it] ?: 0) }

        /**
         * One row per episode, the one with progress first, then the newest. Played history and
         * queued-only rows are capped apart: a full history can't push out the episodes a queue
         * just registered, whose positions then wouldn't be kept. The row of episode [keep] (just
         * written) stays even if every other is newer, as rows from a clock running ahead can be.
         */
        internal fun retainedProgress(rows: Collection<Podcasts.Progress>, keep: String? = null): List<Podcasts.Progress> {
            val (history, queued) = rows.sortedWith(progressOrder)
                .distinctBy { it.episode.videoId }.partition { it.hasProgress }
            fun List<Podcasts.Progress>.capped(n: Int): List<Podcasts.Progress> {
                val first = take(n)
                if (keep == null || first.any { it.episode.videoId == keep }) return first
                val row = firstOrNull { it.episode.videoId == keep } ?: return first
                return first.take(n - 1) + row
            }
            return history.capped(Podcasts.MAX_PROGRESS) + queued.capped(PodcastFeeds.MAX_EPISODES)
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
            // A backup's dates are taken as they are: made while a clock ran fast, it's still the
            // person's own, and its shows and rows aren't left out.
            return data.checked()
        }

        private fun checkRow(row: Podcasts.Progress, latest: Long) {
            require(row.positionMs >= 0 && row.durationMs >= 0 && row.updatedAt in 0..latest)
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
