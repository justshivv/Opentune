package com.opentune.desktop

import com.opentune.data.connect.CTrack
import com.opentune.data.connect.ConnectMsg
import com.opentune.data.connect.LibrarySync
import com.opentune.data.connect.SyncPart
import org.junit.Test
import org.junit.Assert.assertEquals

class LibrarySyncTest {
    /** The same hashes as the iPhone, or the devices would resend everything forever. */
    @Test fun hashMatchesTheIPhone() {
        assertEquals("6f082deee91de40e", LibrarySync.hash(listOf("mix <3", "Artists", "abcdefghijk", "song0000001")))
        assertEquals("18", LibrarySync.bucket("abcdefghijk"))
    }

    /** As Swift writes it: absent fields left out, songs without an artist. */
    @Test fun readsTheIPhonesMessage() {
        val m = ConnectMsg.decode("""{"type":"library","from":"a","seq":1,"at":2,"to":"b","part":{"id":"X","name":"n","songs":[{"id":"abcdefghijk","title":"t"}]}}""")
        assertEquals("n", (m as ConnectMsg.Library).part?.name)
    }

    @Test fun removalsFromTheOtherDeviceAreTakenAndStayTaken() {
        Library.useFile(java.nio.file.Files.createTempDirectory("librarysync").resolve("desktop.json").toFile())
        val t = CTrack("song0000001", "t")
        Library.merge(SyncPart(id = "A", name = "mix", songs = listOf(t)))
        Library.merge(SyncPart(songs = listOf(t)))
        Library.merge(SyncPart(marks = mapOf("l/${t.id}" to -5L, "s/A/${t.id}" to -5L)))
        Library.merge(SyncPart(songs = listOf(t)))
        Library.merge(SyncPart(id = "A", name = "mix", songs = listOf(t)))
        assertEquals(0, Library.liked.value.size)
        assertEquals(0, Library.playlists.value.single().songs.size)
        // An older removal doesn't undo a later re-add.
        Library.merge(SyncPart(marks = mapOf("l/${t.id}" to 9L)))
        Library.merge(SyncPart(songs = listOf(t)))
        Library.merge(SyncPart(marks = mapOf("l/${t.id}" to -7L)))
        assertEquals(1, Library.liked.value.size)
        Library.merge(SyncPart(marks = mapOf("p/A" to -5L)))
        Library.merge(SyncPart(id = "A", name = "mix", songs = listOf(t)))
        assertEquals(0, Library.playlists.value.size)
    }

    @Test fun mergingAddsWhatIsMissing() {
        Library.useFile(java.nio.file.Files.createTempDirectory("librarysync").resolve("desktop.json").toFile())
        val id = Library.createPlaylist("mix <3")
        fun t(n: Int) = CTrack("song000000$n", "t$n")
        Library.merge(SyncPart(id = "OTHER", name = "Mix <3 ", folder = "Artists", placedAt = 5, songs = listOf(t(1), t(2))))
        Library.merge(SyncPart(id = "OTHER", name = "Mix <3 ", songs = listOf(t(2))))
        Library.merge(SyncPart(songs = listOf(t(3))))
        val p = Library.playlists.value.single()
        assertEquals("Artists", p.folder)
        assertEquals(listOf("song0000001", "song0000002"), p.songs.map { it.id })
        assertEquals(listOf("song0000003"), Library.liked.value.map { it.videoId })
        val mine = Library.index()
        assertEquals(emptyList<SyncPart>(), Library.answer(mine))
        // Matched by name, the smaller id wins on both devices.
        Library.answer(mine.copy(lists = mine.lists.map { it.copy(id = "AAA") }))
        assertEquals("AAA", Library.playlists.value.single().id)
        assertEquals(2, Library.playlists.value.single().songs.size)
        assertEquals(false, id == "AAA")
    }
}
