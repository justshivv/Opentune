package com.opentune.data.library

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.Collection
import com.opentune.data.innertube.Innertube
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlaylistCacheTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val pages get() = File(app.filesDir, "library-cache/pages")
    private val owner get() = LibraryCache.owner()

    private fun playlist(id: String, vararg songs: String) = Collection(
        id, "Rain walk", "", "https://images.test/cover",
        songs.mapIndexed { i, v -> Song(v, "Song $i", "Mira Solen", null, "3:0$i", setVideoId = "set-$v") },
        owned = true,
    )

    private fun sha(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun fileOf(id: String) = File(pages, "$owner-${sha(id)}.json")

    @Before fun setUp() {
        AppSettings.updateLibrary { it.copy(cachePlaylists = true) }
        LibraryCache.init(app)
        LibraryCache.clearPlaylists()
    }

    @After fun tearDown() {
        LibraryCache.maxPages = 200
        LibraryCache.maxPageBytes = 40L * 1024 * 1024
        AppSettings.updateLibrary { it.copy(cachePlaylists = true) }
        LibraryCache.clearPlaylists()
    }

    @Test fun aPageReadWholeOpensFromDiskAfterARestart() {
        val whole = playlist("VLrain", "a", "b", "c")
        LibraryCache.save(whole, owner)
        LibraryCache.dropMemory()
        val kept = LibraryCache.snapshot("VLrain", owner)
        assertEquals(whole, kept?.collection)
        assertTrue(kept!!.savedAt > 0)
        assertTrue(fileOf("VLrain").isFile)
    }

    @Test fun offNothingIsReadOrWritten() {
        LibraryCache.save(playlist("VLkept", "a"), owner)
        LibraryCache.dropMemory()
        AppSettings.updateLibrary { it.copy(cachePlaylists = false) }
        // What was kept before isn't read.
        assertNull(LibraryCache.snapshot("VLkept", owner))
        assertNull(LibraryCache.peek("VLkept", owner))
        assertFalse(LibraryCache.fresh("VLkept", owner))
        // And nothing new is written.
        LibraryCache.save(playlist("VLnew", "a", "b"), owner)
        assertFalse(fileOf("VLnew").exists())
        // Turning it off clears what was there, a moment later.
        val until = System.currentTimeMillis() + 5_000
        while (fileOf("VLkept").exists() && System.currentTimeMillis() < until) Thread.sleep(20)
        assertFalse(fileOf("VLkept").exists())
    }

    @Test fun eachAccountHasItsOwn() {
        val a = LibraryCache.ownerFor("mira@example.test", signedIn = true)
        val b = LibraryCache.ownerFor("ode@example.test", signedIn = true)
        assertNotEquals(a, b)
        assertEquals("unidentified", LibraryCache.ownerFor(null, signedIn = true))
        assertEquals("unidentified", LibraryCache.ownerFor("", signedIn = true))
        assertEquals("guest", LibraryCache.ownerFor(null, signedIn = false))
        // Signed out here: the copy is the guest's, and no account reads it.
        LibraryCache.save(playlist("VLprivate", "a"), owner)
        assertEquals("guest", owner)
        assertNotNull(LibraryCache.snapshot("VLprivate", "guest"))
        assertNull(LibraryCache.snapshot("VLprivate", a))
        assertNull(LibraryCache.snapshot("VLprivate", "unidentified"))
        // A read that finished under another account than the one now signed in isn't kept.
        LibraryCache.save(playlist("VLother", "a"), b)
        assertNull(LibraryCache.snapshot("VLother", b))
        assertNull(LibraryCache.snapshot("VLother", owner))
        // Nor is anything kept while the account isn't known.
        LibraryCache.save(playlist("VLwho", "a"), "unidentified")
        assertNull(LibraryCache.snapshot("VLwho", "unidentified"))
    }

    @Test fun theLeastRecentlyOpenedGoesFirst() {
        LibraryCache.maxPages = 3
        listOf("VLone", "VLtwo", "VLthree").forEachIndexed { i, id ->
            LibraryCache.save(playlist(id, "a"), owner)
            fileOf(id).setLastModified(System.currentTimeMillis() - (30_000L - i * 10_000L))
        }
        LibraryCache.dropMemory()
        // Opened again: now the most recent, though saved first.
        assertNotNull(LibraryCache.snapshot("VLone", owner))
        LibraryCache.save(playlist("VLfour", "a"), owner)
        assertFalse(fileOf("VLtwo").exists())
        assertTrue(fileOf("VLone").exists())
        assertTrue(fileOf("VLthree").exists())
        assertTrue(fileOf("VLfour").exists())
        assertEquals(3, pages.listFiles()!!.count { it.name.endsWith(".json") })
    }

    @Test fun keptWithinItsSpace() {
        LibraryCache.save(playlist("VLsmall", "a"), owner)
        fileOf("VLsmall").setLastModified(System.currentTimeMillis() - 60_000)
        val big = playlist("VLbig", *Array(200) { "song$it" })
        LibraryCache.maxPageBytes = fileOf("VLsmall").length() + 1
        LibraryCache.save(big, owner)
        // The page just read is never the one let go.
        assertTrue(fileOf("VLbig").exists())
        assertFalse(fileOf("VLsmall").exists())
    }

    @Test fun aRemovalMadeHereIsTakenOutOfTheCopy() {
        LibraryCache.save(playlist("VLmine", "a", "b", "c"), owner)
        Innertube.onPlaylistEdited("mine", setOf("set-b"))
        LibraryCache.dropMemory()
        val kept = LibraryCache.snapshot("VLmine", owner)!!
        assertEquals(listOf("a", "c"), kept.collection.songs.map { it.videoId })
        // And it's checked again when next opened.
        assertEquals(0L, kept.savedAt)
    }

    @Test fun anyOtherChangeDropsTheCopy() {
        LibraryCache.save(playlist("VLmine", "a", "b"), owner)
        Innertube.onPlaylistEdited("mine", null)
        assertNull(LibraryCache.snapshot("VLmine", owner))
        assertFalse(fileOf("VLmine").exists())
        // A removal the copy doesn't match (rows it never had) drops it too.
        LibraryCache.save(playlist("VLmine", "a", "b"), owner)
        Innertube.onPlaylistEdited("mine", setOf("set-zzz"))
        assertNull(LibraryCache.snapshot("VLmine", owner))
    }

    @Test fun aReadStartedBeforeAnEditDoesNotPutTheOldListBack() {
        val before = LibraryCache.editMark("VLmine")
        Innertube.onPlaylistEdited("mine", null)
        LibraryCache.save(playlist("VLmine", "a", "b"), owner, since = before)
        assertNull(LibraryCache.snapshot("VLmine", owner))
        // One started after it is kept.
        LibraryCache.save(playlist("VLmine", "a"), owner, since = LibraryCache.editMark("VLmine"))
        assertNotNull(LibraryCache.snapshot("VLmine", owner))
    }

    @Test fun clearingEmptiesItAndSaysSo() {
        LibraryCache.save(playlist("VLone", "a", "b"), owner)
        LibraryCache.save(playlist("MPREb_album", "c"), owner)
        assertTrue(LibraryCache.playlistBytes() > 0)
        LibraryCache.clearPlaylists()
        assertEquals(0L, LibraryCache.playlistBytes())
        assertNull(LibraryCache.snapshot("VLone", owner))
        assertNull(LibraryCache.snapshot("MPREb_album", owner))
    }

    @Test fun pagesKeptBeforeTheirFolderAreMovedIn() {
        val old = playlist("VLold", "a", "b")
        val loose = File(app.filesDir, "library-cache/$owner-${sha("VLold")}.json")
        loose.writeText(Json.encodeToString(Collection.serializer(), old))
        val index = File(app.filesDir, "library-cache/$owner-${sha("index")}.json").apply { writeText("[]") }
        LibraryCache.init(app)
        val until = System.currentTimeMillis() + 5_000
        while (loose.exists() && System.currentTimeMillis() < until) Thread.sleep(20)
        val kept = LibraryCache.snapshot("VLold", owner)
        assertEquals(old, kept?.collection)
        // Not known when it was read: checked when opened.
        assertEquals(0L, kept?.savedAt)
        assertTrue("the library's own index stays where it is", index.exists())
    }
}
