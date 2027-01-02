package com.opentune.data.together

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RelayClockTest {
    @Before fun fresh() = RelayClock.reset()
    @After fun after() = RelayClock.reset()

    private val right = 1_800_000_000_000L
    private val boot = 50_000L

    /** A phone half a minute fast asked for events since its own clock, and relays held back every one. */
    @Test fun listeningDoesntHangOnThisDevicesClock() {
        val f = liveFilter(21420, listOf("a", "b"))
        assertNull(f["since"])
        assertEquals(JsonPrimitive(0), f["limit"])
        assertEquals(listOf("a", "b"), f.getValue("#t").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("21420", f.getValue("kinds").jsonArray.single().jsonPrimitive.content)
    }

    @Test fun aClockSetWrongGoesByTheRelays() {
        val slow = right - 120_000
        assertEquals("nothing known yet", slow, RelayClock.nowMs(slow, boot))
        RelayClock.told("wss://a", right, boot)
        assertEquals(right + 5_000, RelayClock.nowMs(slow + 5_000, boot + 5_000))
    }

    @Test fun aClockThatIsRightIsKept() {
        RelayClock.told("wss://a", right - 900, boot)
        assertEquals(right, RelayClock.nowMs(right, boot))
    }

    @Test fun oneRelayWithTheWrongTimeChangesNothing() {
        RelayClock.told("wss://a", right, boot)
        RelayClock.told("wss://b", right + 400, boot)
        RelayClock.told("wss://c", right + 86_400_000, boot)
        assertEquals(right, RelayClock.nowMs(right, boot))
    }

    @Test fun settingTheClockRightLaterIsFollowed() {
        RelayClock.told("wss://a", right, boot)
        assertEquals(right + 1_000, RelayClock.nowMs(right + 1_000, boot + 1_000))
        assertEquals("before it was set", right + 1_000, RelayClock.nowMs(right - 600_000, boot + 1_000))
    }

    @Test fun eventsAreStampedWithTheRelaysTime() {
        val ahead = System.currentTimeMillis() + 300_000
        RelayClock.told("wss://a", ahead, android.os.SystemClock.elapsedRealtime())
        val e = NostrEvent.signed(Schnorr.newPrivateKey(), 21420, listOf(listOf("t", "x")), "hi")
        assertTrue("stamped ${e.createdAt}", kotlin.math.abs(e.createdAt - ahead / 1000) <= 5)
    }
}
