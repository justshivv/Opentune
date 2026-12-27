package com.opentune.data.spotify

import java.io.IOException
import java.net.UnknownHostException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SpotifySyncRecoveryTest {
    @Test fun dnsFailureIsReadableAndDoesNotSuggestSigningOut() {
        val error = IOException("transport", UnknownHostException("api-partner.spotify.com: No address associated with hostname"))
        assertTrue(spotifyConnectionFailure(error))
        assertEquals("Can't reach Spotify. Check your connection or DNS settings", spotifySyncError(error))
    }

    @Test fun temporaryDnsFailureRetriesReadAndKeepsAccount() = runBlocking {
        var calls = 0
        val delays = mutableListOf<Long>()
        var notices = 0
        val answer = recoverSpotifyRead({ true }, { true }, { notices++ }, { delays += it }) {
            if (calls++ == 0) throw UnknownHostException("spotify")
            "playlists"
        }
        assertEquals("playlists", answer)
        assertEquals(2, calls)
        assertEquals(listOf(5_000L), delays)
        assertEquals(1, notices)
    }

    @Test fun permanentDnsFailuresAreBoundedAndOfflineReadsWaitForConnectivity() = runBlocking {
        for (online in listOf(true, false)) {
            var calls = 0
            val failure = runCatching {
                recoverSpotifyRead({ online }, { true }, {}, {}) { calls++; throw UnknownHostException("spotify") }
            }.exceptionOrNull()
            assertTrue(failure is UnknownHostException)
            assertEquals(if (online) 3 else 1, calls)
        }
    }

    @Test fun permissionErrorsAndAccountChangesAreNotRetried() = runBlocking {
        var calls = 0
        val denied = IOException("Spotify denied this request")
        assertSame(denied, runCatching {
            recoverSpotifyRead({ true }, { true }, {}, { fail("must not wait") }) { calls++; throw denied }
        }.exceptionOrNull())
        assertEquals(1, calls)
        assertTrue(runCatching {
            recoverSpotifyRead({ true }, { false }, {}, {}) { calls++; "unexpected" }
        }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(1, calls)
    }

    @Test fun aSongNotFoundIsNotSearchedForAgainForAWeek() = runBlocking {
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        val before = SpotifySync.search
        var fails = false
        SpotifySync.search = { track ->
            asked += track.title
            if (fails) throw IOException("refused")
            if (track.title.startsWith("Known")) com.opentune.data.model.Song("yt-${track.title}", track.title, "Artist", null) else null
        }
        fun items(vararg titles: String) = titles.map { SpotifyLibrary.Item("spotify:track:miss-$it", Spotify.Track(it, listOf("Artist"), null, 1_000)) }
        try {
            // None found at all may be YouTube Music not answering: asked again.
            assertTrue(SpotifySync.matchAll(items("Alone")).isEmpty())
            SpotifySync.matchAll(items("Alone"))
            assertEquals(listOf("Alone", "Alone"), asked)
            // A search that fails is no answer either.
            asked.clear(); fails = true
            SpotifySync.matchAll(items("Known", "Missing"))
            fails = false
            assertEquals(listOf("yt-Known"), SpotifySync.matchAll(items("Known", "Missing")).map { it.videoId })
            assertEquals(4, asked.size)
            // Answered: neither is searched for again, and a song new to the list is.
            asked.clear()
            assertEquals(listOf("yt-Known", "yt-Known 2"), SpotifySync.matchAll(items("Known", "Missing", "Known 2")).map { it.videoId })
            assertEquals(listOf("Known 2"), asked)
        } finally { SpotifySync.search = before }
        val week = 7 * 24 * 60 * 60_000L
        assertTrue(spotifyMissStands(1_000, 1_000 + week - 1))
        assertFalse(spotifyMissStands(1_000, 1_000 + week))
        assertFalse("the clock moved back", spotifyMissStands(1_000, 0))
        assertFalse(spotifyMissStands(null, 0))
    }
}
