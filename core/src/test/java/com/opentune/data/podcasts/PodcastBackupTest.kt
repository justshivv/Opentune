package com.opentune.data.podcasts

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PodcastBackupTest {
    private val show = PodcastShow(PodcastFeeds.showId("https://example.org/series.xml"), "Series")
    private val episode = PodcastEpisode(PodcastFeeds.episodeId("https://example.org/audio"), "Part 1", show.title, show.browseId)
    private val row = Podcasts.Progress(episode, 50_000, 90_000, 100, finished = true)
    private val data = PodcastBackup(listOf(show), listOf(row), mapOf("Comedy" to 2))

    @Test fun roundTripIncludesFeedsProgressAndTopics() {
        val encoded = Json.encodeToJsonElement(PodcastBackup.serializer(), data)
        assertEquals(data, PodcastBackup.decode(encoded))
        assertEquals(data, PodcastBackup.decode(JsonObject((encoded as JsonObject) + ("future" to JsonPrimitive(true)))))
    }

    @Test fun legacyAndEmptyBackupsLeaveExistingPodcastsAlone() {
        val older = Json.parseToJsonElement("""{"shows":[{"browseId":"MPSP1","title":"Series"}]}""")
        assertEquals("MPSP1", PodcastBackup.decode(older).shows.single().browseId)
        assertEquals(data, data.mergedWith(PodcastBackup.decode(JsonObject(emptyMap()))))
    }

    @Test fun repeatedRestorePreservesLocalSubscriptionsAndNewerRewind() {
        val extra = PodcastShow("MPSP2", "Second show")
        val newer = row.copy(positionMs = 0, updatedAt = 101, finished = false)
        val local = PodcastBackup(listOf(extra), listOf(newer), mapOf("News" to 1, "Comedy" to 3))
        val combined = local.mergedWith(data)
        assertEquals(listOf(extra, show), combined.shows)
        assertEquals(newer, combined.progress.single())
        assertEquals(newer, data.mergedWith(local).progress.single())
        assertEquals(local.topics, combined.topics)
        assertEquals(combined, combined.mergedWith(data))
    }

    @Test fun queuedEpisodesCannotResetProgressButExplicitUnplayedCan() {
        val queued = Podcasts.Progress(episode, 0, 0, 105)
        val incoming = PodcastBackup(progress = listOf(queued))
        assertEquals(row, data.mergedWith(incoming).progress.single())
        assertEquals(row, incoming.mergedWith(data).progress.single())
        val reset = queued.copy(markedUnplayed = true)
        assertEquals(reset, data.mergedWith(PodcastBackup(progress = listOf(reset))).progress.single())
    }

    @Test fun restoreKeepsOnlyTheMostRecentEpisodes() {
        val many = (1L..350L).map { row.copy(episode = episode.copy(videoId = "ep$it"), updatedAt = it) }
        val kept = PodcastBackup().mergedWith(PodcastBackup(progress = many)).progress
        assertEquals(300, kept.size)
        assertEquals(51L, kept.last().updatedAt)
    }

    @Test fun invalidEntriesFailWithoutExposingFeedAddresses() {
        for (invalid in listOf(
            data.copy(shows = listOf(show.copy(browseId = "rss:!"))),
            data.copy(progress = listOf(row.copy(episode = episode.copy(videoId = PodcastFeeds.episodeId("file:///secret"))))),
            data.copy(progress = listOf(row.copy(positionMs = -1))),
            data.copy(topics = mapOf("Comedy" to -1)),
        )) {
            val result = runCatching { PodcastBackup.decode(Json.encodeToJsonElement(PodcastBackup.serializer(), invalid)) }
            assertTrue(result.isFailure)
            assertEquals("Invalid podcast data", result.exceptionOrNull()?.message)
        }
    }
}
