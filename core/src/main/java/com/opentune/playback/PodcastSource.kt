package com.opentune.playback

import com.opentune.data.podcasts.PodcastEpisode
import com.opentune.data.podcasts.PodcastShow
import com.opentune.data.podcasts.Podcasts

/** Where the car's Podcasts tab gets its lists: [Live] in the app, a fixed set in tests. */
internal interface PodcastSource {
    /** The shows followed. */
    fun following(): List<PodcastShow>

    /** Episodes started and not finished, most recent first. */
    fun inProgress(): List<PodcastEpisode>

    /** The newest episode of each show followed. */
    suspend fun latest(): List<PodcastEpisode>

    /** Shows to try, for someone following none yet. */
    suspend fun toTry(): List<PodcastShow>

    /** A show's episodes, newest first. */
    suspend fun episodesOf(browseId: String): List<PodcastEpisode>

    object Live : PodcastSource {
        override fun following() = Podcasts.subscriptions.value
        override fun inProgress() = Podcasts.inProgress().map { it.episode }
        override suspend fun latest() = Podcasts.latestFromSubscriptions(perShow = 1)
        override suspend fun toTry() = Podcasts.home().shows
        override suspend fun episodesOf(browseId: String) = Podcasts.show(browseId).episodes
    }
}
