package com.opentune.data

import com.opentune.data.podcasts.PodcastFeeds
import com.opentune.data.podcasts.PodcastShow
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.settings.AppSettings
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class DataBackupTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val show = PodcastShow(PodcastFeeds.showId("https://example.org/feed"), "Feed show")

    @Before fun setup() {
        runBlocking { Podcasts.settled() }
        AppSettings.init(context)
        File(context.filesDir, "podcasts.json").delete()
        // Another test class may have left podcasts in the shared object.
        Podcasts.reset()
        Podcasts.init(context)
    }

    @After fun clear() {
        runBlocking { Podcasts.settled() }
        Podcasts.reset()
        // The empty folder a failed-write test leaves; a save may be renaming the file of that name meanwhile.
        File(context.filesDir, "podcasts.json.tmp").takeIf { it.isDirectory }?.delete()
        AppSettings.updateLibrary { it.copy(downloadWifiOnly = true) }
    }

    /** An export whose settings turn "Download on Wi-Fi only" off, with [podcasts] as its podcast section. */
    private fun exportTurningWifiOnlyOff(podcasts: kotlinx.serialization.json.JsonElement?): JsonObject {
        AppSettings.updateLibrary { it.copy(downloadWifiOnly = false) }
        val settings = AppSettings.exportJson()
        AppSettings.updateLibrary { it.copy(downloadWifiOnly = true) }
        return buildJsonObject {
            put("app", "NepTune")
            put("settings", settings)
            if (podcasts != null) put("podcasts", podcasts)
        }
    }

    @Test fun badPodcastDataStopsTheImportBeforeAnythingChanges() = runBlocking {
        // A section that isn't podcast data at all (a single odd row is left out instead; see PodcastBackupTest).
        val doc = exportTurningWifiOnlyOff(Json.parseToJsonElement("""{"shows":"not a list"}"""))
        runCatching { DataBackup.import(doc) }.onSuccess { fail("imported bad podcast data") }
        assertTrue(AppSettings.library.value.downloadWifiOnly)
    }

    @Test fun aFailedPodcastWriteStopsTheImportBeforeAnythingChanges() = runBlocking {
        Podcasts.setSubscribed(PodcastShow("MPSPkept", "Kept"), true)
        // The subscription's own save goes first; then a folder in the temporary file's place makes the write fail.
        Podcasts.settled()
        assertTrue(File(context.filesDir, "podcasts.json.tmp").mkdirs())
        val incoming = buildJsonObject { put("shows", Json.parseToJsonElement("""[{"browseId":"${show.browseId}","title":"Feed show"}]""")) }
        runCatching { DataBackup.import(exportTurningWifiOnlyOff(incoming)) }.onSuccess { fail("import reported success") }
        assertTrue(AppSettings.library.value.downloadWifiOnly)
        assertFalse(Podcasts.isSubscribed(show.browseId))
        assertTrue(Podcasts.isSubscribed("MPSPkept"))
    }

    @Test fun aBadSettingsSectionStopsTheImportBeforePodcastsAreMerged() = runBlocking {
        val incoming = buildJsonObject { put("shows", Json.parseToJsonElement("""[{"browseId":"${show.browseId}","title":"Feed show"}]""")) }
        val doc = buildJsonObject {
            put("settings", "not settings")
            put("podcasts", incoming)
        }
        runCatching { DataBackup.import(doc) }.onSuccess { fail("imported bad settings") }
        assertFalse(Podcasts.isSubscribed(show.browseId))
    }

    @Test fun aNullPodcastSectionIsNoPodcasts() = runBlocking {
        assertFalse(DataBackup.import(exportTurningWifiOnlyOff(JsonNull)))
        assertFalse(AppSettings.library.value.downloadWifiOnly)
    }

    // "Leave them out" used to leave a played episode's id, which holds its audio address, in the history.
    @Test fun leftOutPodcastsLeaveNoFeedLinkInTheOtherSections() {
        val episode = PodcastFeeds.episodeId("https://feeds.example.com/private/ep1.mp3?key=secret")
        val section = Json.parseToJsonElement("""{
            "liked": [{"videoId":"$episode","title":"Ep","artist":"Show"}, {"videoId":"song1","title":"Song","artist":"Artist"}],
            "playlists": [{"id":"p1","name":"Mix","songs":[{"videoId":"$episode","title":"Ep","artist":"Show"}]}],
            "disliked": ["$episode", "song2"],
            "savedLists": [{"browseId":"${show.browseId}","title":"Feed show"}],
            "artistLines": {"$episode":"Show", "song1":"Artist"},
            "listOrders": {"collection:${show.browseId}": "newest", "collection:VLPL1": "oldest"},
            "pinned": {"list": "${show.browseId}"},
            "named": [{"id":"p2","name":"pod: morning","songs":[]}]
        }""")
        val text = DataBackup.withoutFeeds(section).toString()
        assertFalse(text, text.contains(episode) || text.contains(show.browseId))
        assertTrue(text.contains("song1") && text.contains("song2") && text.contains("\"Mix\"") && text.contains("VLPL1"))
        // A title that only starts like a feed id isn't one.
        assertTrue(text, text.contains("pod: morning"))
        assertFalse(DataBackup.holdsFeed("pod: morning"))
        assertTrue(DataBackup.holdsFeed("collection:${show.browseId}"))
        val history = Json.parseToJsonElement("""[{"videoId":"$episode","title":"Ep","artist":"Show","playedAt":1}]""")
        assertEquals("[]", DataBackup.withoutFeeds(history).toString())
    }

    @Test fun podcastsGoInTheExportOnlyWhenAskedFor() {
        Podcasts.setSubscribed(show, true)
        assertTrue(DataBackup.hasPodcasts())
        assertFalse("podcasts" in DataBackup.export(includePodcasts = false))
        assertTrue("podcasts" in DataBackup.export(includePodcasts = true))
    }
}
