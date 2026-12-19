package com.opentune.data

import com.opentune.data.history.History
import com.opentune.data.library.LibraryStore
import com.opentune.data.podcasts.PodcastBackup
import com.opentune.data.podcasts.PodcastFeeds
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.settings.AppSettings
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Export data and Import data in Settings: settings, history, likes and playlists in one JSON
 * file, and podcasts when the person chooses to include them. Podcast feed links can hold a
 * private or paid feed's key, and anyone with the file could use it.
 */
object DataBackup {

    /** Whether there are podcasts to ask about. */
    fun hasPodcasts(): Boolean = Podcasts.subscriptions.value.isNotEmpty() || Podcasts.progress.value.isNotEmpty() ||
        Podcasts.topicUse.value.isNotEmpty()

    fun export(includePodcasts: Boolean): JsonObject = buildJsonObject {
        put("app", "NepTune")
        put("version", 1)
        put("settings", AppSettings.exportJson())
        // Left out, podcasts leave no feed link behind in the other sections either: an episode
        // played is in the history under an id that holds its audio address, and may be liked
        // or in a playlist.
        put("history", History.exportJson().let { if (includePodcasts) it else withoutFeeds(it) })
        put("library", LibraryStore.exportJson().let { if (includePodcasts) it else withoutFeeds(it) })
        if (includePodcasts) put("podcasts", Podcasts.exportJson())
    }

    /**
     * [section] with every entry that is, or directly names, an RSS feed show or episode left
     * out of its lists, and every key that is one left out of its maps.
     */
    internal fun withoutFeeds(section: JsonElement): JsonElement = when (section) {
        is JsonArray -> JsonArray(section.filterNot(::namesFeed).map(::withoutFeeds))
        is JsonObject -> JsonObject(section.filterKeys { !isFeed(it) }.mapValues { (_, v) -> withoutFeeds(v) })
        else -> section
    }

    private fun namesFeed(e: JsonElement): Boolean = isFeedString(e) || (e is JsonObject && e.values.any(::isFeedString))

    private fun isFeedString(e: JsonElement) = e is JsonPrimitive && e.isString && isFeed(e.content)

    private fun isFeed(id: String) = PodcastFeeds.isFeedEpisode(id) || PodcastFeeds.isFeedShow(id)

    /**
     * Imports [doc]; true when it held podcasts, which are merged in. Every section is read and
     * checked first, so a bad one stops the import before anything changes. Then the podcasts
     * are written, the one part with a file of its own: if that fails, nothing has changed.
     * The rest is applied after, in memory (each store saves it in its own time), and all of
     * it, even if the screen is left meanwhile. A null podcast section is no podcasts.
     */
    suspend fun import(doc: JsonObject): Boolean {
        val podcasts = doc["podcasts"]?.takeIf { it !is JsonNull }?.let(PodcastBackup::decode)
        val apply = listOfNotNull(
            doc["settings"]?.let(AppSettings::readImport),
            doc["history"]?.let(History::readImport),
            doc["library"]?.let(LibraryStore::readImport),
        )
        withContext(NonCancellable) {
            if (podcasts != null) Podcasts.restore(podcasts)
            apply.forEach { it() }
        }
        return podcasts != null
    }
}
