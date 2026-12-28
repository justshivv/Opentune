package com.opentune.data.innertube

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadEngineOrderTest {
    private val asked = mutableListOf<String>()

    private fun find(leads: Boolean, innerTubeX: Int?, walk: Int?) = runBlocking {
        StreamResolver.leadingFirst(
            leads = leads,
            innerTubeX = { asked += "innerTubeX"; innerTubeX },
            fits = { it <= 160 },
            walk = { asked += "walk"; walk },
            gaveUp = { asked += "gave up" },
        )
    }

    @Test fun theEngineTheSongsPlayOnIsAskedFirstAndTheClientsAreLeftAlone() {
        assertEquals(151, find(leads = true, innerTubeX = 151, walk = 130))
        assertEquals(listOf("innerTubeX"), asked)
    }

    @Test fun theWalkStillLeadsWhileInnerTubeXDoesNot() {
        assertEquals(130, find(leads = false, innerTubeX = 151, walk = 130))
        assertEquals(listOf("walk"), asked)
    }

    @Test fun aStreamOverTheCeilingGivesWayToOneUnderIt() {
        assertEquals(130, find(leads = true, innerTubeX = 256, walk = 130))
    }

    @Test fun aStreamOverTheCeilingIsKeptWhenTheWalkFindsNothing() {
        assertEquals(256, find(leads = true, innerTubeX = 256, walk = null))
        assertEquals(listOf("innerTubeX", "walk"), asked)
    }

    @Test fun theWalkLeadsFromThenOnWhenInnerTubeXHadNothing() {
        assertEquals(130, find(leads = true, innerTubeX = null, walk = 130))
        assertEquals(listOf("innerTubeX", "walk", "gave up"), asked)
    }

    @Test fun anAddressInnerTubeXDidNotMakeLeavesTheOrderAlone() {
        StreamResolver.onDownloadRefused("https://rr1---sn-test.googlevideo.com/videoplayback?id=other", 403)
        assertEquals(false, StreamResolver.downloadsWalkFirst("another-download-test"))
    }

    @Test fun innerTubeXIsAskedOnceWhenNeitherHasAnything() {
        assertEquals(null, find(leads = true, innerTubeX = null, walk = null))
        assertEquals(listOf("innerTubeX", "walk"), asked)
    }

    @Test fun innerTubeXIsStillAskedAfterAWalkThatLedAndFoundNothing() {
        assertEquals(151, find(leads = false, innerTubeX = 151, walk = null))
        assertEquals(listOf("walk", "innerTubeX"), asked)
    }
}
