package com.opentune.data.library

import com.opentune.data.model.Song
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class UndoRemoveTest {
    private fun song(id: String) = Song(id, "Song $id", "Artist", null)

    @After fun clear() = LibraryStore.importJson(Json.parseToJsonElement("{}"))

    @Test fun undoPutsTheSongBackWhereItWas() {
        LibraryStore.importJson(Json.parseToJsonElement("{}"))
        val id = LibraryStore.createPlaylist("Mine")
        LibraryStore.addAllToPlaylist(id, listOf(song("a"), song("b"), song("c")))
        val removed = LibraryStore.removeUndoably(id, 1)!!
        assertEquals(listOf("a", "c"), LibraryStore.playlist(id)!!.songs.map { it.videoId })
        LibraryStore.undoRemove(removed)
        assertEquals(listOf("a", "b", "c"), LibraryStore.playlist(id)!!.songs.map { it.videoId })
    }

    @Test fun theLastSongComesBackLast() {
        LibraryStore.importJson(Json.parseToJsonElement("{}"))
        val id = LibraryStore.createPlaylist("Mine")
        LibraryStore.addAllToPlaylist(id, listOf(song("a"), song("b")))
        val removed = LibraryStore.removeUndoably(id, 1)!!
        LibraryStore.removeUndoably(id, 0)
        LibraryStore.undoRemove(removed)
        assertEquals(listOf("b"), LibraryStore.playlist(id)!!.songs.map { it.videoId })
    }

    @Test fun likesTakenOutTogetherComeBackWhereTheyWere() {
        LibraryStore.importJson(Json.parseToJsonElement("{}"))
        listOf("d", "c", "b", "a").forEach { LibraryStore.setLiked(song(it), true) }
        fun liked() = LibraryStore.liked.value.map { it.videoId }
        val before = LibraryStore.liked.value
        val removed = LibraryStore.removeLikesUndoably(setOf("a", "c", "d"))!!
        assertEquals(listOf("b"), liked())
        LibraryStore.undoRemoveLikes(removed)
        assertEquals(before, LibraryStore.liked.value)
        // One liked again by hand before Undo isn't there twice.
        val again = LibraryStore.removeLikesUndoably(setOf("c"))!!
        LibraryStore.setLiked(song("c"), true)
        LibraryStore.undoRemoveLikes(again)
        assertEquals(listOf("c", "a", "b", "d"), liked())
        assertEquals(null, LibraryStore.removeLikesUndoably(setOf("gone")))
    }

    @Test fun aSongInItsUndoTimeIsNotReadBackIn() {
        fun ref(id: String) = """{"videoId":"$id","title":"$id","artist":"Artist"}"""
        val gone = "aaaaaaaaaaa"
        val stays = "bbbbbbbbbbb"
        LibraryStore.importJson(Json.parseToJsonElement("""{"playlists":[{"id":"p","name":"Mine","remoteId":"PLx","privacy":"PRIVATE","songs":[${ref(gone)},${ref(stays)}]}]}"""))
        val onYouTube = com.opentune.data.RemotePlaylist("Mine", null, listOf(song(gone), song(stays)))
        val removed = LibraryStore.removeUndoably("p", 0)!!
        LibraryStore.applyRemote("p", onYouTube)
        assertEquals(listOf(stays), LibraryStore.playlist("p")!!.songs.map { it.videoId })
        LibraryStore.undoRemove(removed)
        assertEquals(listOf(gone, stays), LibraryStore.playlist("p")!!.songs.map { it.videoId })
    }
}
