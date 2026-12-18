package com.opentune.data

import com.opentune.data.history.History
import com.opentune.data.library.LibraryStore
import com.opentune.data.podcasts.PodcastBackup
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.settings.AppSettings
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Export data and Import data in Settings: settings, history, likes and playlists in one JSON
 * file, and podcasts when the person chooses to include them. Podcast feed links can hold a
 * private or paid feed's key, and anyone with the file could use it.
 */
object DataBackup {

    /** Whether there are podcasts to ask about. */
    fun hasPodcasts(): Boolean = Podcasts.subscriptions.value.isNotEmpty() || Podcasts.progress.value.isNotEmpty()

    fun export(includePodcasts: Boolean): JsonObject = buildJsonObject {
        put("app", "NepTune")
        put("version", 1)
        put("settings", AppSettings.exportJson())
        put("history", History.exportJson())
        put("library", LibraryStore.exportJson())
        if (includePodcasts) put("podcasts", Podcasts.exportJson())
    }

    /**
     * Imports [doc]; true when it held podcasts, which are merged in. The podcasts are checked
     * and written first: a bad section or a failed write stops the import before anything else
     * changes. A null section is no podcasts.
     */
    suspend fun import(doc: JsonObject): Boolean {
        val podcasts = doc["podcasts"]?.takeIf { it !is JsonNull }?.let(PodcastBackup::decode)
        if (podcasts != null) Podcasts.restore(podcasts)
        doc["settings"]?.let(AppSettings::importJson)
        doc["history"]?.let(History::importJson)
        doc["library"]?.let(LibraryStore::importJson)
        return podcasts != null
    }
}
