package com.opentune.data.amazon

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.Pills
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AmazonMusicUnmatchedTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    @Before fun setup() {
        LibraryStore.init(context)
        AmazonMusicUnmatched.init(context)
        AmazonMusicUnmatched.clear()
    }

    @Test fun matchLeavesPlaylistsKeptInStepWithSpotifyWhole() = runBlocking {
        val name = "Amazon Spotify Test"
        LibraryStore.putSpotifyPlaylist("spotify-followup-test", name, emptyList(), null, null)
        val item = AmazonMusicUnmatched.Item("Missing Song", "Missing Artist", playlists = listOf(name))
        val song = Song("video123456", "Missing Song", "Missing Artist", null)
        val announced = mutableListOf<Pills.Pill>()
        val collector = launch(Dispatchers.Unconfined) { Pills.posted.collect { announced += it } }
        try {
            AmazonMusicUnmatched.match(item, song)
        } finally {
            collector.cancel()
        }
        assertTrue("A Spotify-linked playlist is skipped without asking to edit it there", announced.isEmpty())
        val lists = LibraryStore.playlists.value.filter { it.name == name }
        assertEquals(1, lists.size)
        assertTrue(lists.single().songs.isEmpty())
        assertTrue(AmazonMusicUnmatched.items.value.none { it.key == item.key })
    }

    @Test fun matchStillAddsToAnOrdinaryPlaylist() = runBlocking {
        val name = "Amazon Local Test"
        val id = LibraryStore.createPlaylist(name)
        val item = AmazonMusicUnmatched.Item("Missing Song", "Missing Artist", playlists = listOf(name))
        val song = Song("video123456", "Missing Song", "Missing Artist", null)
        AmazonMusicUnmatched.match(item, song)
        assertEquals(listOf(song.videoId), LibraryStore.playlist(id)!!.songs.map { it.videoId })
        assertTrue(AmazonMusicUnmatched.items.value.none { it.key == item.key })
    }
}
