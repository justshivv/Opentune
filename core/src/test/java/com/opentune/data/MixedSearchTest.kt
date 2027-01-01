package com.opentune.data

import com.opentune.data.innertube.InnertubeParser
import com.opentune.data.innertube.InnertubeParser.SearchPage
import com.opentune.data.model.BrowseItem
import com.opentune.data.model.BrowseType
import com.opentune.data.model.SearchResult
import com.opentune.data.model.Song
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Well-known songs a search missed. The two pages are YouTube Music's own answers, trimmed. */
class MixedSearchTest {
    private fun fixture(name: String): JsonObject =
        Json.parseToJsonElement(javaClass.getResourceAsStream("/innertube/$name")!!.bufferedReader().use { it.readText() }).jsonObject

    private fun song(id: String, title: String, artist: String, video: Boolean = false, length: String? = "4:00") =
        Song(id, title, artist, null, durationText = length, isVideo = video)
    private fun track(s: Song) = SearchResult.Track(s)
    private val artist = SearchResult.Browse(BrowseItem("UC1", "Lata Mangeshkar", "Artist", null, BrowseType.ARTIST))
    private fun ids(rows: List<SearchResult>) = rows.map {
        when (it) {
            is SearchResult.TopTrack -> it.song.videoId
            is SearchResult.Track -> it.song.videoId
            is SearchResult.Episode -> it.song.videoId
            is SearchResult.Browse -> it.item.browseId
        }
    }

    private val lata = song("lata", "Rahen Na Rahen", "Lata Mangeshkar", length = null)
    private val cover = song("cover", "Rahe Na Rahe Hum", "Papiya Sood")
    private val salamat = song("salamat", "Salamat", "Arijit Singh")

    @Test fun aSongOnlyTheSuggestionsHaveComesFirst() {
        val page = SearchPage(listOf(track(cover), track(salamat), artist), null)
        val other = song("other", "Raah E Najaf", "Sajad")
        // What's suggested for the words but isn't what they say is left out.
        assertEquals(listOf("lata", "cover", "salamat", "UC1"), ids(MixedSearch.merged("rahe na rahe", page, listOf(lata, other), emptyList())))
    }

    @Test fun theSongsPageFillsTheSongsUpAndNothingIsListedTwice() {
        val page = SearchPage(listOf(SearchResult.TopTrack(cover), track(salamat), artist), null, cards = 1)
        val full = lata.copy(videoId = "lata2", durationText = "3:15")
        val songs = listOf(cover, full, salamat) + (1..12).map { song("s$it", "Rahe $it", "A") }
        val rows = MixedSearch.merged("rahe na rahe", page, listOf(lata, cover), songs)
        // The suggestion is shown as the Songs page has it, with its length.
        assertEquals(listOf("cover", "lata2", "salamat", "s1", "s2", "s3", "s4", "s5", "UC1"), ids(rows))
        assertEquals(ids(rows).distinct(), ids(rows))
    }

    @Test fun aTopVideoIsKeptUnlessItsSongIsThere() {
        val video = song("v", "Kesariya - Brahmāstra (Lyrics) | Pritam | Arijit Singh", "Sony Music India", video = true)
        val more = song("v2", "Something else", "B", video = true)
        val page = SearchPage(listOf(track(salamat), artist), null, videos = listOf(video, more), topVideo = video)
        // No song is it: the page's videos, before the songs that aren't.
        assertEquals(listOf("v", "v2", "salamat", "UC1"), ids(MixedSearch.merged("kesariya", page, emptyList(), emptyList())))
        // Another's song of that name: the video too, after it.
        assertEquals(listOf("salamat", "c", "v", "UC1"), ids(MixedSearch.merged("kesariya", page, emptyList(), listOf(song("c", "Kesariya", "Someone")))))
        // The song itself.
        assertEquals(listOf("salamat", "k", "UC1"), ids(MixedSearch.merged("kesariya", page, emptyList(), listOf(song("k", "Kesariya (From \"Brahmastra\")", "Pritam, Arijit Singh")))))
    }

    @Test fun wordsMatchAsTheyreTyped() {
        assertTrue(MixedSearch.answers(lata, "rahe na rahe"))
        assertTrue(MixedSearch.answers(song("b", "Halo", "Beyoncé"), "beyonce halo"))
        assertTrue(MixedSearch.answers(song("h", "रहें ना रहें हम", "लता"), "रहें ना"))
        assertFalse(MixedSearch.answers(salamat, "rahe na rahe"))
        assertFalse(MixedSearch.answers(lata, " "))
    }

    @Test fun aRealPageWithNoSongsShowsItsVideosAndItsEpisodesLast() {
        val page = InnertubeParser.parseSearchPage(fixture("search-mixed-rahe-na-rahe.json"))
        assertEquals(page.topVideo, page.videos.first())
        assertTrue(page.topVideo!!.title.contains("Rahen Na Rahen Hum"))
        // Episodes were listed as songs, credited to the day they came out.
        assertTrue(page.rows.none { it is SearchResult.Track })
        val episodes = page.rows.filterIsInstance<SearchResult.Episode>()
        assertEquals(3, episodes.size)
        assertEquals("4ikVtaUW7Vs", episodes[0].song.videoId)
        assertEquals("Sachin Khare", episodes[0].song.artist)
        assertEquals("Oct 31", episodes[0].published)
        assertTrue(episodes[0].showId!!.startsWith("MPSP"))

        val rows = MixedSearch.merged("rahe na rahe", page, listOf(lata), emptyList())
        assertEquals("lata", ids(rows).first { it == "lata" || it == episodes[0].song.videoId })
        assertEquals(episodes, rows.takeLast(3))
        assertEquals(page.topVideo, (MixedSearch.merged("rahe na rahe", page, emptyList(), emptyList()).first() as SearchResult.Track).song)
    }

    @Test fun anArtistsOwnSongFiledAsAnEpisodeIsTheTopSong() {
        val page = InnertubeParser.parseSearchPage(fixture("search-mixed-episode-first.json"))
        assertEquals(1, page.cards)
        assertTrue(page.rows.none { it is SearchResult.Browse && it.item.browseId.startsWith("MPED") })
        val maand = (page.rows.first() as SearchResult.TopTrack).song
        assertEquals("HTeP7ja9UFY", maand.videoId)
        assertEquals("Bayaan", maand.artist)
        assertEquals("UCuFDzYEZaWlCzxz1B6mKduQ", maand.artistId)
        assertEquals(null, maand.albumName)
        assertEquals(setOf("HTeP7ja9UFY"), page.uploads)
        // A podcast's episodes are still episodes, after everything else.
        assertTrue(page.rows.filterIsInstance<SearchResult.Episode>().let { it.isNotEmpty() && it.all { e -> e.showId != null } })
        assertEquals("HTeP7ja9UFY", ids(MixedSearch.merged("maand", page, emptyList(), emptyList())).first())
    }

    /** The card as "rahe na rahe" had it on a phone: "Episode • Jul 24 • Lata Mangeshkar", which opened "0 songs". */
    private fun rahenCard(link: String = "MUSIC_PAGE_TYPE_ARTIST") = InnertubeParser.parseSearchPage(Json.parseToJsonElement("""{"contents":[{"musicCardShelfRenderer":{
        "title":{"runs":[{"text":"Rahen Na Rahen"}]},
        "subtitle":{"runs":[{"text":"Episode"},{"text":" • "},{"text":"Jul 24"},{"text":" • "},{"text":"Lata Mangeshkar","navigationEndpoint":{"browseEndpoint":{"browseId":"UClata","browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"$link"}}}}}]},
        "onTap":{"browseEndpoint":{"browseId":"MPEDrahenVideo1","browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_NON_MUSIC_AUDIO_TRACK_PAGE"}}}}}}]}""").jsonObject)

    @Test fun rahenNaRahenPlaysFromTheTop() {
        val page = rahenCard()
        val alone = MixedSearch.merged("rahe na rahe", page, emptyList(), listOf(cover, salamat))
        val top = (alone.first() as SearchResult.TopTrack).song
        assertEquals(listOf("rahenVideo1", "Rahen Na Rahen", "Lata Mangeshkar"), listOf(top.videoId, top.title, top.artist))
        assertEquals(listOf("rahenVideo1", "cover", "salamat"), ids(alone))
        // The song proper takes its place, once, whether the suggestions or the Songs page have it.
        val full = lata.copy(videoId = "lata2", durationText = "3:15")
        assertEquals(listOf("lata", "cover"), ids(MixedSearch.merged("rahe na rahe", page, listOf(lata), listOf(cover))))
        assertEquals(listOf("lata2", "cover"), ids(MixedSearch.merged("rahe na rahe", page, listOf(lata), listOf(cover, full))))
        // The same title by someone else doesn't.
        val suman = song("suman", "Rahen Na Rahen", "Suman Kalyanpur")
        assertEquals(listOf("rahenVideo1", "suman"), ids(MixedSearch.merged("rahe na rahe", page, listOf(suman), emptyList())))
        // Someone's channel isn't an artist: that one stays an episode, and plays as one.
        assertTrue(rahenCard("MUSIC_PAGE_TYPE_USER_CHANNEL").rows.single() is SearchResult.Episode)
    }

    @Test fun suggestedSongsAreReadAndArtistsAndVideosAreNot() {
        fun row(title: String, line: String, nav: String = "", id: String = "", width: Int = 120) = """{"musicResponsiveListItemRenderer":{$nav
            "thumbnail":{"musicThumbnailRenderer":{"thumbnail":{"thumbnails":[{"url":"https://x/y","width":$width,"height":120}]}}},
            "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"$title"}]}}},{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"$line"}]}}}]
            ${if (id.isEmpty()) "" else ""","playlistItemData":{"videoId":"$id"}"""}}}"""
        val response = Json.parseToJsonElement("""{"contents":[{"searchSuggestionsSectionRenderer":{"contents":[{"searchSuggestionRenderer":{"navigationEndpoint":{"searchEndpoint":{"query":"rahe na rahe hum"}}}}]}},
            {"searchSuggestionsSectionRenderer":{"contents":[
            ${row("Lata Mangeshkar", "Artist", """"navigationEndpoint":{"browseEndpoint":{"browseId":"UC1","browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_ARTIST"}}}},""")},
            ${row("Rahen Na Rahen", "Song • Lata Mangeshkar", id = "lata")},
            ${row("Rahen Na Rahen live", "Video • Someone", id = "vid", width = 213)}]}}]}""").jsonObject
        val songs = InnertubeParser.parseSuggestedSongs(response)
        assertEquals(listOf("lata"), songs.map { it.videoId })
        assertEquals("Lata Mangeshkar", songs[0].artist)
        assertEquals(listOf("rahe na rahe hum"), InnertubeParser.parseSearchSuggestions(response))
    }

    /** Signed in, YouTube Music can leave out the very song asked for; signed out it has it. */
    @Test fun theSongNamedIsAddedFromTheSignedOutSearch() {
        val wanted = song("wanted", "Motoliya Botahe", "Zubeen Garg & Mahalakshmi iyer")
        val duet = song("duet", "Motolya (Duet)", "Zubeen Garg & Mahalakshmi")
        val cover = song("cover", "Motoliya Botahe (feat. Gunjan Das)", "Dipankar Kayshap")
        val found = listOf(duet, wanted, cover)
        val query = "motoliya botahe Zubeen Garg"
        assertEquals(listOf(wanted), MixedSearch.leftOut(query, found, listOf(duet, cover)))
        // Still being typed.
        assertEquals(listOf(wanted), MixedSearch.leftOut("motoliya bota zubeen", found, emptyList()))
        // Already there, under this id or another.
        assertEquals(emptyList<Song>(), MixedSearch.leftOut(query, found, listOf(wanted)))
        assertEquals(emptyList<Song>(), MixedSearch.leftOut(query, found, listOf(wanted.copy(videoId = "album"))))
        // A search for the artist names no song: what the account gets stays as it is.
        assertEquals(emptyList<Song>(), MixedSearch.leftOut("zubeen garg", found, emptyList()))
    }

    @Test fun aSongTheAccountAlreadyNamesKeepsItsPlace() {
        val cover = song("cover", "Motoliya Botahe (feat. Gunjan Das)", "Dipankar Kayshap")
        val other = song("other", "Kinu Khuria", "Zubeen Garg")
        val wanted = song("wanted", "Motoliya Botahe", "Zubeen Garg")
        val rows = listOf(track(other), track(cover), track(salamat))
        // Only the title typed: the account's cover stays ahead, the one it lacks follows.
        assertEquals(listOf("other", "cover", "wanted", "salamat"), ids(MixedSearch.placed("motoliya botahe", rows, listOf(wanted))))
        // With the artist typed the cover isn't what's asked for: the left out one goes first.
        assertEquals(listOf("wanted", "other", "cover", "salamat"), ids(MixedSearch.placed("motoliya botahe zubeen", rows, listOf(wanted))))
    }
}
