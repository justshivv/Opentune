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

    @Test fun theGroupFirstFollowedOutOfStaysAmongTheHeardOnesWhenItWasHeededSoALaterJoinKnowsWhereItCameFrom() {
        // Heard left in the group before: it's carried only when the device first followed out of it.
        assertEquals(listOf("f"), LeftGroups.onJoin(emptyList(), emptyList(), "g", origin = "f", heeded = listOf("f", "z")))
        // Not carried when it wasn't heeded (nothing said it was left), or when there is no such group.
        assertEquals(emptyList<String>(), LeftGroups.onJoin(emptyList(), emptyList(), "g", origin = "f", heeded = listOf("z")))
        assertEquals(emptyList<String>(), LeftGroups.onJoin(emptyList(), emptyList(), "g", origin = null, heeded = listOf("f")))
        // After what the device letting it in named, not twice, and never the group joined or an account's.
        assertEquals(listOf("k", "f"), LeftGroups.onJoin(listOf("k", "f"), emptyList(), "g", origin = "f", heeded = listOf("f")))
        assertEquals(emptyList<String>(), LeftGroups.onJoin(emptyList(), listOf("f"), "g", origin = "f", heeded = listOf("f")))
        assertEquals(emptyList<String>(), LeftGroups.onJoin(emptyList(), emptyList(), "f", origin = "f", heeded = listOf("f")))
    }

    @Test fun aFormerGroupNamedAsLeftIsNotKeptOnJoiningAnother() {
        // D came to G1 from F; a device in G1 said F was left, and D (no account) joins G2 with the heard tags dropped.
        // F must not stay a former group, or whoever holds its leaked secret would be told G2's.
        val f = ConnectGroup.generate()
        val other = ConnectGroup.generate()
        val former = listOf(f.encoded, other.encoded)
        val tagOf = { s: String -> ConnectGroup.parse(s)?.tag }
        // Named by what was heard (an invite that names nothing, or a move that follows) or by the device letting it in.
        assertEquals(listOf(other.encoded), LeftGroups.formerKept(former, listOf(f.tag), tagOf))
        assertEquals(listOf(other.encoded), LeftGroups.formerKept(former, emptyList<String>() + f.tag, tagOf))
        // Named by nobody: kept; one that can't be read is kept too (it's told nothing anyway).
        assertEquals(former, LeftGroups.formerKept(former, listOf(tag(1)), tagOf))
        assertEquals(listOf("junk"), LeftGroups.formerKept(listOf("junk"), listOf(f.tag), tagOf))
    }

    @Test fun aTrustedTagIsntKeptAsHeardToo() {
        assertEquals(listOf(tag(2)), LeftGroups.heard(emptyList(), listOf(tag(1), tag(2)), listOf(tag(1))))
    }
}
