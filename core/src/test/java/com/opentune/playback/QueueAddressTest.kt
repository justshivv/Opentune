package com.opentune.playback

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class QueueAddressTest {
    private val id = "dQw4w9WgXcQ"
    private val file = Uri.parse("file:///data/song.m4a")

    @Test fun aDownloadReadLaterTakesTheStreamsPlace() {
        assertEquals(file, newAddress(id, streamUri(id, upgraded = false)) { file })
        assertEquals(file, newAddress(id, streamUri(id, upgraded = true)) { file })
    }

    @Test fun aSongThatIsRightAsItIsStaysPut() {
        assertNull(newAddress(id, streamUri(id, upgraded = false)) { streamUri(id, upgraded = false) })
        // The kind of stream it was on isn't swapped for the other.
        assertNull(newAddress(id, streamUri(id, upgraded = true)) { streamUri(id, upgraded = false) })
        // Nor one on an address of another kind: a picture, a lossless source.
        assertNull(newAddress(id, videoStreamUri(id)) { file })
        assertNull(newAddress(id, Uri.parse("https://cdn.example/song.flac")) { file })
    }

    @Test fun aSongWithoutAnAddressGetsOneOnceItIsKnown() {
        val station = Uri.parse("https://radio.example/live")
        assertEquals(station, newAddress("radio:x", Uri.EMPTY) { station })
        // One that will never have one isn't waited for.
        assertNull(newAddress("sub:x", Uri.EMPTY) { Uri.EMPTY })
    }

    @Test fun theSamePictureIsKnownByItsItag() {
        assertTrue(samePicture("https://a.example/v?itag=134&sig=1", "https://b.example/v?sig=2&itag=134"))
        assertFalse(samePicture("https://a.example/v?itag=134", "https://a.example/v?itag=136"))
        assertFalse(samePicture(null, "https://a.example/v?itag=136"))
        assertFalse(samePicture("https://a.example/x", "https://a.example/y"))
    }
}
