package com.opentune.data.connect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LeftGroupsTest {
    private fun tag(n: Int) = n.toString(16).padStart(32, '0')

    @Test fun aFloodOfHeardTagsNeverPushesOutATrustedOne() {
        // The account named the old group; a holder of its secret then names eight made-up ones.
        val trusted = listOf(tag(1))
        val heard = LeftGroups.heard(emptyList(), (100..107).map(::tag), trusted)
        assertEquals(8, heard.size)
        assertTrue(tag(1) in LeftGroups.heed(heard, trusted))
        // A presence says the newest: the trusted ones come last, so they're always said.
        assertEquals(trusted, LeftGroups.heed(heard, trusted).takeLast(1))
    }

    @Test fun aTagNamedAgainIsTheNewest() {
        val heard = (1..8).map(::tag)
        // Named again with a new one: the new one doesn't push it out.
        val again = LeftGroups.heard(heard, listOf(tag(1), tag(9)), emptyList())
        assertEquals((2..8).map(::tag).drop(1) + tag(1) + tag(9), again)
    }

    @Test fun onlyWhatTheDeviceLettingItInNamedComesAlongOnJoining() {
        val joined = tag(5)
        // Tags a holder of the old secret named while this device was there stay behind; the device letting it in names one.
        assertEquals(listOf(tag(7)), LeftGroups.onJoin(listOf(tag(7)), emptyList(), joined))
        // Nothing named: nothing comes along.
        assertEquals(emptyList<String>(), LeftGroups.onJoin(emptyList(), listOf(tag(1)), joined))
        // The group joined isn't one it was told was left, and a trusted one isn't kept as heard too.
        assertEquals(listOf(tag(7)), LeftGroups.onJoin(listOf(joined, tag(1), tag(7)), listOf(tag(1)), joined))
    }

    @Test fun aTrustedTagIsntKeptAsHeardToo() {
        assertEquals(listOf(tag(2)), LeftGroups.heard(emptyList(), listOf(tag(1), tag(2)), listOf(tag(1))))
    }
}
