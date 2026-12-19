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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Export data and Import data in Settings: settings, history, likes and playlists in one JSON
 * file, and podcasts when the person chooses to include them. Podcast feed links can hold a
 * private or paid feed's key, and anyone with the file could use it.
 */
object DataBackup {

    /**
     * Whether there's anything podcast to ask about: subscriptions or progress, or an RSS feed's
     * show or episode anywhere in the other sections (played, liked, in a playlist, pinned).
     */
    fun hasPodcasts(): Boolean = Podcasts.subscriptions.value.isNotEmpty() || Podcasts.progress.value.isNotEmpty() ||
        sections().any { (_, section) -> withoutFeeds(section) != section }

    private fun sections() = listOf("settings" to AppSettings.exportJson(), "history" to History.exportJson(), "library" to LibraryStore.exportJson())

    fun export(includePodcasts: Boolean): JsonObject = buildJsonObject {
        put("app", "NepTune")
        put("version", 1)
        // Left out, podcasts leave no feed link behind in the other sections either: an episode
        // played is in the history under an id that holds its audio address, and may be liked,
        // in a playlist, or named in a setting.
        for ((name, section) in sections()) put(name, if (includePodcasts) section else withoutFeeds(section))
        if (includePodcasts) put("podcasts", Podcasts.exportJson())
    }

    /**
     * [section] without any RSS feed show or episode: list entries that are one or directly
     * name one, and keys and properties that are or hold one, are left out.
     */
    internal fun withoutFeeds(section: JsonElement): JsonElement = when (section) {
        is JsonArray -> JsonArray(section.filterNot(::namesFeed).map(::withoutFeeds))
        is JsonObject -> JsonObject(section.filter { (k, v) -> !holdsFeed(k) && !namesFeed(v) }.mapValues { (_, v) -> withoutFeeds(v) })
        else -> section
    }

    private fun namesFeed(e: JsonElement): Boolean = isFeedString(e) || (e is JsonObject && e.values.any(::isFeedString))

    private fun isFeedString(e: JsonElement) = e is JsonPrimitive && e.isString && holdsFeed(e.content)

    /**
     * Whether [text] holds an RSS feed's show or episode id, alone or within a longer key
     * ("collection:rss:…"): the prefix followed by a web address, so a title such as
     * "pod: morning" isn't taken for one.
     */
    internal fun holdsFeed(text: String): Boolean {
        val parts = text.split(':')
        return parts.indices.any { i ->
            val prefix = parts[i] + ":"
            i + 1 < parts.size && (prefix == PodcastFeeds.SHOW_PREFIX || prefix == PodcastFeeds.EPISODE_PREFIX) &&
                runCatching { PodcastFeeds.urlOf(PodcastFeeds.EPISODE_PREFIX + parts[i + 1]).toHttpUrlOrNull() != null }.getOrDefault(false)
        }
    }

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
