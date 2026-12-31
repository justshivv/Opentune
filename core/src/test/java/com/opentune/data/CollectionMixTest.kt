package com.opentune.data

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Issue #256: a YouTube Music mix is an endless radio queue, not a finite playlist page. */
class CollectionMixTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun row(id: String) = """
        {"musicResponsiveListItemRenderer": {
          "playlistItemData": {"videoId": "$id"},
          "flexColumns": [
            {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Song $id"}]}}},
            {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Artist"}]}}}
          ]
        }}
    """.trimIndent()

    private fun watchRow(id: String) = """
        {"playlistPanelVideoRenderer": {
          "videoId": "$id",
          "title": {"runs": [{"text": "Song $id"}]},
          "longBylineText": {"runs": [{"text": "Artist"}]},
          "lengthText": {"runs": [{"text": "3:00"}]}
        }}
    """.trimIndent()

    private fun watchQueue(title: String, vararg ids: String) = json(
        """{"playlistPanelRenderer": {
          "title": {"runs": [{"text": "$title"}]},
          "contents": [${ids.joinToString(",") { watchRow(it) }}]
        }}""",
    )

    private fun continuation(token: String?) = token?.let {
        """,{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"$it"}}}}"""
    }.orEmpty()

    private fun shelfPage(songId: String, token: String?) = json(
        """{"contents": {"twoColumnBrowseResultsRenderer": {"secondaryContents": {"sectionListRenderer": {
          "contents": [{"musicPlaylistShelfRenderer": {"contents": [${row(songId)}${continuation(token)}]}}]
        }}}}}""",
    )

    private fun continuationPage(songId: String, token: String?) = json(
        """{"onResponseReceivedActions": [{"appendContinuationItemsAction": {"continuationItems": [
          ${row(songId)}${continuation(token)}
        ]}}]}""",
    )

    @Test fun aMixReadsThePlayerQueueWithoutBrowsingItsEndlessPage() = runBlocking {
        val asked = mutableListOf<String>()
        val pages = mutableListOf<Collection>()
        val result = MusicRepository.loadCollection(
            browseId = "VLRDTMAK5uy_mix1",
            onPage = { pages += it },
            browse = { error("a mix must not be read from its endless playlist page") },
            browseContinuation = { error("a mix must not follow continuations") },
            mixQueue = { id ->
                asked += id
                watchQueue("Mi supermix", "q1", "q2")
            },
        )
        assertEquals(listOf("RDTMAK5uy_mix1"), asked)
        assertEquals("Mi supermix", result.title)
        assertEquals(listOf("q1", "q2"), result.songs.map { it.videoId })
        assertFalse(result.owned == true)
        assertEquals(listOf(result), pages)
    }

    @Test fun aFailedMixQueueFallsBackToTheFirstPageOnly() = runBlocking {
        var pages = 0
        val result = MusicRepository.loadCollection(
            browseId = "VLRDTMAK5uy_mix1",
            onPage = { pages++ },
            browse = { shelfPage("p1", "endless") },
            browseContinuation = { error("a mix page must never be continued") },
            mixQueue = { throw IOException("queue refused") },
        )
        assertEquals(listOf("p1"), result.songs.map { it.videoId })
        assertEquals(1, pages)
    }

    @Test fun anEmptyMixQueueFallsBackToTheFirstPageOnly() = runBlocking {
        val result = MusicRepository.loadCollection(
            browseId = "VLRDTMAK5uy_mix1",
            browse = { shelfPage("p1", "endless") },
            browseContinuation = { error("a mix page must never be continued") },
            mixQueue = { watchQueue("Mi supermix") },
        )
        assertEquals(listOf("p1"), result.songs.map { it.videoId })
    }

    @Test fun everyEndlessMixKindReadsThePlayerQueue() = runBlocking {
        val ids = listOf(
            "VLRDTMAK5uy_mix1" to "RDTMAK5uy_mix1",
            "VLRDAMVMabcdefghijk" to "RDAMVMabcdefghijk",
            "VLRDAMPLPLplaylist" to "RDAMPLPLplaylist",
            "VLRDEMabcdefghijk" to "RDEMabcdefghijk",
            "VLRDabcdefghijk" to "RDabcdefghijk",
        )
        for ((browseId, playlistId) in ids) {
            val asked = mutableListOf<String>()
            MusicRepository.loadCollection(
                browseId = browseId,
                browse = { error("$browseId must not be read from its endless playlist page") },
                browseContinuation = { error("$browseId must not follow continuations") },
                mixQueue = { id ->
                    asked += id
                    watchQueue("Supermix", "q1")
                },
            )
            assertEquals(listOf(playlistId), asked)
        }
    }

    @Test fun aCuratedRdPlaylistStillFollowsItsContinuations() = runBlocking {
        val tokens = mutableListOf<String>()
        var pages = 0
        val result = MusicRepository.loadCollection(
            browseId = "VLRDCLAK5uy_hits",
            onPage = { pages++ },
            browse = { shelfPage("a", "t1") },
            browseContinuation = { token ->
                tokens += token
                when (token) {
                    "t1" -> continuationPage("b", "t2")
                    "t2" -> continuationPage("c", null)
                    else -> error("unexpected token $token")
                }
            },
            mixQueue = { error("a curated playlist is not an endless mix") },
        )
        assertEquals(listOf("a", "b", "c"), result.songs.map { it.videoId })
        assertEquals(listOf("t1", "t2"), tokens)
        assertEquals(3, pages)
    }

    @Test fun unknownRdKindsStayOnThePlaylistPath() = runBlocking {
        for (browseId in listOf("VLRDGMEMabc", "VLRDQMabc", "VLRDAOabc")) {
            val tokens = mutableListOf<String>()
            val result = MusicRepository.loadCollection(
                browseId = browseId,
                browse = { shelfPage("a", "t1") },
                browseContinuation = { token ->
                    tokens += token
                    continuationPage("b", null)
                },
                mixQueue = { error("$browseId is not an endless mix") },
            )
            assertEquals(listOf("a", "b"), result.songs.map { it.videoId })
            assertEquals(listOf("t1"), tokens)
        }
    }

    @Test fun aPlainPlaylistStillFollowsItsContinuations() = runBlocking {
        val tokens = mutableListOf<String>()
        var pages = 0
        val result = MusicRepository.loadCollection(
            browseId = "VLPLplain",
            onPage = { pages++ },
            browse = { shelfPage("a", "t1") },
            browseContinuation = { token ->
                tokens += token
                when (token) {
                    "t1" -> continuationPage("b", "t2")
                    "t2" -> continuationPage("c", null)
                    else -> error("unexpected token $token")
                }
            },
            mixQueue = { error("not a mix") },
        )
        assertEquals(listOf("a", "b", "c"), result.songs.map { it.videoId })
        assertEquals(listOf("t1", "t2"), tokens)
        assertEquals(3, pages)
    }

    /** YouTube handing back the same token: what was read is shown, and said to be only part, so it isn't kept as the whole. */
    @Test fun aPlaylistThatStopsShortIsSaidToBePartOfOne() = runBlocking {
        var incomplete = 0
        val part = MusicRepository.loadCollection(
            browseId = "VLPLplain",
            browse = { shelfPage("a", "t1") },
            browseContinuation = { continuationPage("b", "t1") },
            mixQueue = { error("not a mix") },
            onIncomplete = { incomplete++ },
        )
        assertEquals(listOf("a", "b"), part.songs.map { it.videoId })
        assertEquals(1, incomplete)
        MusicRepository.loadCollection(
            browseId = "VLPLplain",
            browse = { shelfPage("a", "t1") },
            browseContinuation = { continuationPage("b", null) },
            mixQueue = { error("not a mix") },
            onIncomplete = { incomplete++ },
        )
        assertEquals(1, incomplete)
    }
}
