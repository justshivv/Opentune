package com.opentune.data

import com.opentune.data.history.History
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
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

    // The feed parser keeps any address that starts with "http", also one OkHttp can't read.
    @Test fun anAddressNoRequestCouldBeMadeToIsStillLeftOut() {
        for (address in listOf("https://feeds.example.com:99999/ep.mp3?key=secret", "https://exa%2Fmple.com/ep.mp3?key=secret", "HTTPS://Example.com/feed?key=secret")) {
            assertTrue(address, DataBackup.holdsFeed(PodcastFeeds.episodeId(address)))
            assertTrue(address, DataBackup.holdsFeed("collection:${PodcastFeeds.showId(address)}|newest"))
        }
        assertTrue(DataBackup.holdsFeed("pod:${show.browseId}"))
        assertFalse(DataBackup.holdsFeed("pod:morning"))
        assertFalse(DataBackup.holdsFeed(PodcastFeeds.EPISODE_PREFIX + "bm90IGFuIGFkZHJlc3M"))
    }

    @Test fun aSettingsGroupThatNamesAFeedLosesOnlyThatProperty() {
        val settings = Json.parseToJsonElement("""{"library":{"downloadWifiOnly":false,"home":"${show.browseId}"},"listOrders":{"VLPL1":"${show.browseId}","VLPL2":"oldest"}}""")
        assertEquals(Json.parseToJsonElement("""{"library":{"downloadWifiOnly":false},"listOrders":{"VLPL2":"oldest"}}"""), DataBackup.withoutFeeds(settings))
    }

    @Test fun aLinkTypedIntoSearchIsNeitherKeptNorExported() {
        val links = listOf(
            "https://example.com/private?key=secret", "example.com/private?key=secret", "listen to feed://example.com/secret",
            "example.com:8443/secret", "192.168.1.10:8080/feed?key=secret", "10.0.0.5/secret", "localhost:4000/secret", "podserver:8080/secret",
            "[fe80::1]:80/secret", "m\u00FCnchen.de/secret", "example.xn--p1ai/secret", "example.com./secret", "(example.com/feed?key=secret)",
            "feed:example.com/feed?key=secret", "name:secret@example.com/feed", "name:secret@example.com",
            "podserver/feed?key=secret", "example. com/feed?key=secret", "https%3A%2F%2Fexample.com%2Ffeed%3Fkey%3Dsecret", "example.com#secret",
            "podserver?key=secret", "secret@podserver/feed", "example.com%2Ffeed%3Fkey%3Dsecret", "https%253A%252F%252Fexample.com%252Fsecret",
            "\u0909\u0926\u093E\u0939\u0930\u0923.\u092D\u093E\u0930\u0924/secret",
        )
        val searches = listOf("daft punk", "AC/DC", "M.I.A./Diplo", "mr. brightside", "what is love?", "4:44", "@handle", "R.E.M.", "24.7/365", "vol.2/3", "Psalm 23:10/11")
        links.forEach { assertTrue(it, AppSettings.holdsLink(it)) }
        (searches + listOf("blink-182", "Re: Stacks", "24/7", "who?/what=")).forEach { assertFalse(it, AppSettings.holdsLink(it)) }
        // The longest text looked through, of the kinds that make the patterns work hardest.
        for (c in listOf("a", "/", "a.", "a:", "?=")) {
            val t0 = System.nanoTime()
            AppSettings.holdsLink(c.repeat(500 / c.length))
            assertTrue("\"$c\" took too long", (System.nanoTime() - t0) / 1_000_000 < 1_000)
        }
        assertTrue(AppSettings.holdsLink("a".repeat(501)))
        val before = AppSettings.exportJson()
        try {
            AppSettings.clearRecentSearches()
            AppSettings.clearRecentAddonSearches()
            (searches + links).forEach { AppSettings.addRecentSearch(it); AppSettings.addRecentAddonSearch(it) }
            assertEquals(searches.reversed(), AppSettings.recentSearches.value)
            assertEquals(searches.reversed(), AppSettings.recentAddonSearches.value)
            // From a backup an earlier version made: the searches come back, the link doesn't.
            val old = JsonObject((AppSettings.exportJson() as JsonObject) + ("recentSearches" to Json.parseToJsonElement("""["${links[0]}","queen"]""")))
            AppSettings.importJson(old)
            assertEquals(listOf("queen"), AppSettings.recentSearches.value)
            for (included in listOf(true, false)) assertFalse("secret" in DataBackup.export(included).toString())
            // Saved by an earlier version: gone once the settings are read, and from what's saved.
            val prefs = context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
            AppSettings.flush()
            val key = prefs.all.entries.single { (it.value as? String)?.contains("queen") == true }.key
            prefs.edit().putString(key, old.toString()).commit()
            AppSettings.init(context)
            assertEquals(listOf("queen"), AppSettings.recentSearches.value)
            // Written back off the main thread: waited for, so it's done before what follows too.
            val until = System.currentTimeMillis() + 5_000
            while ("secret" in prefs.getString(key, null)!! && System.currentTimeMillis() < until) Thread.sleep(10)
            assertFalse("secret" in prefs.getString(key, null)!!)
            // The oldest version's own key for them, before there was one state.
            prefs.edit().remove(key).putString("theme_mode", "DARK").putString("recent_searches", "${links[0]}\u001Fabba").commit()
            AppSettings.init(context)
            assertEquals(listOf("abba"), AppSettings.recentSearches.value)
            assertFalse(prefs.all.values.any { "secret" in it.toString() })
            prefs.edit().remove("theme_mode").remove("recent_searches").commit()
        } finally {
            AppSettings.importJson(before)
            AppSettings.flush()
        }
    }

    // The real stores, end to end: an episode played, liked and named in a setting.
    @Test fun leftOutPodcastsLeaveNothingOfAFeedInTheRealStores() {
        LibraryStore.init(context)
        History.init(context)
        val address = "https://feeds.example.com/private/ep1.mp3?key=secret"
        val episode = Song(PodcastFeeds.episodeId(address), "Private episode", "Feed show", null)
        val song = Song("song1", "A song", "An artist", null)
        val settings = AppSettings.exportJson()
        fun leaves(id: String) = DataBackup.export(includePodcasts = false).toString().let { id !in it && address !in it }
        try {
            // From the history alone, there's something to ask about.
            assertFalse(DataBackup.hasPodcasts())
            History.record(episode, 60_000)
            History.record(song, 60_000)
            assertTrue(DataBackup.hasPodcasts())
            assertTrue(episode.videoId in History.exportJson().toString())
            LibraryStore.setLiked(episode, true)
            LibraryStore.setLiked(song, true)
            AppSettings.setListOrder("collection:${show.browseId}", "newest")
            assertTrue(episode.videoId in LibraryStore.exportJson().toString())
            assertTrue(leaves(episode.videoId) && leaves(show.browseId))
            val kept = DataBackup.export(includePodcasts = false)
            assertTrue("song1" in kept["history"].toString() && "song1" in kept["library"].toString())
            assertTrue(episode.videoId in DataBackup.export(includePodcasts = true).toString())
        } finally {
            History.clear()
            LibraryStore.setLiked(episode, false)
            LibraryStore.setLiked(song, false)
            AppSettings.importJson(settings)
        }
    }

    @Test fun podcastsGoInTheExportOnlyWhenAskedFor() {
        Podcasts.setSubscribed(show, true)
        assertTrue(DataBackup.hasPodcasts())
        assertFalse("podcasts" in DataBackup.export(includePodcasts = false))
        assertTrue("podcasts" in DataBackup.export(includePodcasts = true))
    }
}
