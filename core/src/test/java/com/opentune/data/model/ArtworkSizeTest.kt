package com.opentune.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArtworkSizeTest {
    private val youtube = "https://yt3.googleusercontent.com/abcDEF_123=w544-h544-l90-rj"
    private val apple = "https://is1-ssl.mzstatic.com/image/thumb/Music221/v4/8a/81/9e/cover.jpg/600x600bb.jpg"
    private val deezer = "https://cdn-images.dzcdn.net/images/cover/0123abcd/500x500-000000-80-0-0.jpg"
    private val archive = "https://coverartarchive.org/release/0123/front-500"

    /** Whatever size [artworkAt] writes into an address, [artworkPx] reads back out of it. */
    @Test fun theSizeAskedForIsReadBackFromTheAddress() {
        for (url in listOf(youtube, apple, deezer)) {
            for (px in listOf(ROW_ART_PX, CARD_ART_PX, PLAYER_ART_PX)) {
                assertEquals(url, px, url.artworkAt(px)!!.artworkPx())
            }
        }
        assertEquals(544, youtube.artworkPx())
        assertEquals(600, apple.artworkPx())
        assertEquals(500, deezer.artworkPx())
        assertEquals(500, archive.artworkPx())
        assertEquals(1200, "https://coverartarchive.org/release/0123/front-1200".artworkPx())
    }

    @Test fun anAddressThatNamesNoSizeHasNone() {
        assertNull("https://i.ytimg.com/vi/abcdefghijk/hqdefault.jpg".artworkPx())
        assertNull("https://example.com/cover.jpg".artworkPx())
    }
}
