package com.opentune.ui.browse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListOpeningOrderTest {
    @Test fun anArtistsTopSongsOpenMostPlayedFirst() {
        // What "Show all" under an artist's Top songs opens.
        assertTrue(hasFixedOrder("VLOLAK5uy_top"))
        assertEquals(ListOrder.DEFAULT, openingOrder("VLOLAK5uy_top", null))
        // Picked before the page stopped offering it: the menu couldn't undo it.
        assertEquals(ListOrder.DEFAULT, openingOrder("VLOLAK5uy_top", ListOrder.RECENT))
        assertEquals(ListOrder.A_TO_Z, openingOrder("VLOLAK5uy_top", ListOrder.A_TO_Z))
        assertEquals(ListOrder.DEFAULT, openingOrder("MPREb_album", null))
    }

    @Test fun aPlaylistOpensInYouTubeMusicsOrderUntilAnotherIsPicked() {
        assertFalse(hasFixedOrder("VLPL123"))
        assertEquals(ListOrder.DEFAULT, openingOrder("VLPL123", null))
        assertEquals(ListOrder.DEFAULT, openingOrder("VLPL123", ListOrder.DEFAULT))
        assertEquals(ListOrder.RECENT, openingOrder("VLPL123", ListOrder.RECENT))
    }

    @Test fun aPlaylistHasOneSavedOrderHoweverItIsOpened() {
        assertEquals("collection:VLPL123", collectionOrderKey("VLPL123"))
        assertEquals("collection:VLPL123", collectionOrderKey("PL123"))
        assertEquals("collection:MPREb_album", collectionOrderKey("MPREb_album"))
    }
}
