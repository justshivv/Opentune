package com.opentune.playback

import com.opentune.data.podcasts.PodcastEpisode
import com.opentune.data.podcasts.PodcastShow
import com.opentune.data.podcasts.Podcasts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** Where the car's Podcasts tab gets its lists: [Live] in the app, a fixed set in tests. */
internal interface PodcastSource {
    /** The shows followed. */
    fun following(): List<PodcastShow>

    /** Episodes started and not finished, most recent first. */
    fun inProgress(): List<PodcastEpisode>

    /** The newest episode of each show followed. */
    suspend fun latest(previous: List<PodcastEpisode>): List<PodcastEpisode> = coroutineScope {
        val results = following().take(12).map { show ->
            async {
                val id = show.browseId
                try {
                    true to episodesOf(id).take(1).map { it.copy(showBrowseId = id) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false to previous.filter { it.showBrowseId == id }
                }
            }
        }.awaitAll()
        if (results.isNotEmpty() && results.none { it.first }) throw java.io.IOException("Could not refresh episodes")
        results.flatMap { it.second }
    }

    /** Shows to try, for someone following none yet. */
    suspend fun toTry(): List<PodcastShow>

    /** A show's episodes, newest first. */
    suspend fun episodesOf(browseId: String): List<PodcastEpisode>

    object Live : PodcastSource {
        override fun following() = Podcasts.subscriptions.value
        override fun inProgress() = Podcasts.inProgress().map { it.episode }
        override suspend fun toTry() = Podcasts.home().shows
        override suspend fun episodesOf(browseId: String) = Podcasts.show(browseId).episodes
    }
}
