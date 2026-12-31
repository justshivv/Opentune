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

    @Test fun songsAreLookedForOneAtATimeWhileTheAppIsOnScreen() = runBlocking {
        val before = SpotifySync.search
        val shown = com.opentune.playback.AppOnScreen.shown
        val wasShown = shown.value
        val now = java.util.concurrent.atomic.AtomicInteger()
        val most = java.util.concurrent.atomic.AtomicInteger()
        SpotifySync.search = { track, _ ->
            most.accumulateAndGet(now.incrementAndGet(), ::maxOf)
            kotlinx.coroutines.delay(30)
            now.decrementAndGet()
            com.opentune.data.model.Song("yt-${track.title}", track.title, "Artist", null)
        }
        suspend fun match(name: String) = SpotifySync.matchAll((1..8).map { SpotifyLibrary.Item("spotify:track:$name-$it", Spotify.Track("$name $it", listOf("Artist"), null, 1_000)) }).size
        try {
            shown.value = true
            assertEquals(8, match("Shown"))
            assertEquals(1, most.getAndSet(0))
            shown.value = false
            assertEquals(8, match("Away"))
            assertTrue("only ${most.get()} at once", most.get() > 1)
        } finally { SpotifySync.search = before; shown.value = wasShown }
    }

    @Test fun aSongNotFoundIsNotSearchedForAgainForAWeek() = runBlocking {
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        val before = SpotifySync.search
        var given = 20
        var fails = false
        SpotifySync.search = { track, answered ->
            asked += track.title
            if (fails && track.title != "Known") throw IOException("refused")
            answered(given)
            if (track.title.startsWith("Known")) com.opentune.data.model.Song("yt-${track.title}", track.title, "Artist", null) else null
        }
        suspend fun match(vararg titles: String): List<String> {
            asked.clear()
            return SpotifySync.matchAll(titles.map { SpotifyLibrary.Item("spotify:track:miss-$it", Spotify.Track(it, listOf("Artist"), null, 1_000)) }).map { it.videoId }
        }
        try {
            // A search that fails, or answers with nothing at all, says nothing of the song.
            fails = true
            assertEquals(listOf("yt-Known"), match("Known", "Missing"))
            fails = false; given = 0
            match("Known", "Missing")
            assertEquals(listOf("Missing"), asked)
            // Songs came back and none was it: not searched for again, while one new to the list is.
            given = 20
            match("Known", "Missing")
            assertEquals(listOf("Missing"), asked)
            assertEquals(listOf("yt-Known", "yt-Known 2"), match("Known", "Missing", "Known 2"))
            assertEquals(listOf("Known 2"), asked)
            // With explicit songs hidden, one of those is missing from any answer.
            val library = com.opentune.data.settings.AppSettings.library.value
            com.opentune.data.settings.AppSettings.updateLibrary { it.copy(hideExplicit = true) }
            try {
                match("Known", "Explicit")
                match("Known", "Explicit")
                assertEquals(listOf("Explicit"), asked)
            } finally { com.opentune.data.settings.AppSettings.updateLibrary { library } }
        } finally { SpotifySync.search = before }
        val week = 7 * 24 * 60 * 60_000L
        assertTrue(spotifyMissStands(1_000, 1_000 + week - 1))
        assertFalse(spotifyMissStands(1_000, 1_000 + week))
        assertFalse("the clock moved back", spotifyMissStands(1_000, 0))
        assertFalse(spotifyMissStands(null, 0))
    }
}
