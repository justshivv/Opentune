package com.opentune.data.library

import com.opentune.data.model.CARD_ART_PX
import com.opentune.data.model.PLAYER_ART_PX
import com.opentune.data.model.ROW_ART_PX
import com.opentune.data.model.artworkAt
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class LibraryArtworkTest {
    private val cover = "https://yt3.googleusercontent.com/abcDEF_123=w544-h544-l90-rj"
    private val other = "https://yt3.googleusercontent.com/zzzZZZ_999=w544-h544-l90-rj"
    private lateinit var dir: File

    @Before fun start() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        LibraryArtwork.init(context)
        dir = File(context.filesDir, "library-artwork")
        dir.listFiles()?.forEach { it.delete() }
    }

    /** A copy on the phone, as the mirror names it: by the picture's address at the size it was kept. */
    private fun keep(url: String, px: Int): File {
        val key = MessageDigest.getInstance("SHA-256").digest(url.artworkAt(px)!!.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, key).apply { writeBytes(ByteArray(64) { 1 }) }
    }

    @Test fun theLibraryKeepsCoversAtTheSizeItDrawsThem() {
        assertEquals(CARD_ART_PX, LibraryArtwork.KEPT_PX)
    }

    @Test fun aKeptCoverAnswersForEveryListSize() {
        val copy = keep(cover, CARD_ART_PX).toURI().toString()
        assertEquals(copy, LibraryArtwork.local(cover.artworkAt(ROW_ART_PX)!!) { true })
        assertEquals(copy, LibraryArtwork.local(cover.artworkAt(CARD_ART_PX)!!) { true })
        assertNull(LibraryArtwork.local(other.artworkAt(ROW_ART_PX)!!) { true })
    }

    /** The player's cover is fetched at its own size, not blown up from the list's. */
    @Test fun aKeptCoverDoesNotStandInForThePlayersOnline() {
        keep(cover, CARD_ART_PX)
        assertNull(LibraryArtwork.local(cover.artworkAt(PLAYER_ART_PX)!!) { true })
        assertNull(LibraryArtwork.local(cover.artworkAt(720)!!) { true })
    }

    @Test fun offlineAKeptCoverIsBetterThanNone() {
        val copy = keep(cover, CARD_ART_PX).toURI().toString()
        assertEquals(copy, LibraryArtwork.local(cover.artworkAt(PLAYER_ART_PX)!!) { false })
    }

    /** Covers an earlier version kept at the player's size go on answering for every size. */
    @Test fun aCoverKeptLargeByAnEarlierVersionStillAnswersForAll() {
        val copy = keep(cover, PLAYER_ART_PX).toURI().toString()
        for (px in listOf(ROW_ART_PX, CARD_ART_PX, 720, PLAYER_ART_PX)) {
            assertEquals(copy, LibraryArtwork.local(cover.artworkAt(px)!!) { true })
        }
        assertNotNull(LibraryArtwork.local(cover) { true })
    }
}
