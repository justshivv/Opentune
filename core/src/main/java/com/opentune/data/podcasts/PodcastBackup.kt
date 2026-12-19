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
        val at = maxOf(after(followedAt[id] ?: 0, now), after(removedAt[key] ?: 0, now))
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

    /**
     * This data with what doesn't check out left out: a show or row (see [decode]), and a date
     * for a show not here. A date more than a day past [now] comes from a clock that ran fast and
     * would win every later merge, and sync couldn't pass it on: its row or date is left out, and
     * a show followed then with it (kept without its date, it would lose its removal later too).
     */
    internal fun checked(now: Long = System.currentTimeMillis()): PodcastBackup {
        val latest = now + DAY_MS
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
     * This device's own data with any date more than a day past [now] brought back to [now]: written
     * while its clock ran fast, each later change would follow on from it, and every other device
     * would leave those changes out (see [checked]) until its clock caught up.
     */
    internal fun datedBy(now: Long): PodcastBackup {
        val latest = now + DAY_MS
        fun Long.capped() = if (this > latest) now else this
        return copy(
            progress = progress.map { if (it.updatedAt > latest) it.copy(updatedAt = now) else it },
            followedAt = followedAt.mapValues { it.value.capped() },
            removedAt = removedAt.mapValues { it.value.capped() },
        )
    }

    companion object {
        private const val DAY_MS = 24 * 60 * 60_000L

        /**
         * The date for a change at [now] to something last changed at [old]: later than that,
         * unless it came from a clock more than a day ahead (set right since), which every other
         * device would hold this change to as well and leave it out (see [checked]).
         */
        internal fun after(old: Long, now: Long) = if (old > now + DAY_MS) now else maxOf(now, old + 1)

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
            // A backup made while a clock ran fast is still the person's own: its dates are
            // brought back, not its shows and rows left out.
            val now = System.currentTimeMillis()
            return data.datedBy(now).checked(now)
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
