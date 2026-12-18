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
}
