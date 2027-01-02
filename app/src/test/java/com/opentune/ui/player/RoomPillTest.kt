package com.opentune.ui.player

import com.opentune.data.together.Member
import com.opentune.data.together.RoomCode
import com.opentune.data.together.Together.Phase
import com.opentune.data.together.Together.Room
import org.junit.Assert.assertEquals
import org.junit.Test

/** The player says whether a guest is really in the room, and tells the host that someone waits. */
class RoomPillTest {
    private val code = RoomCode.parse("K7QX-M2PA-9DTE")!!
    private val guest = Room(code, hosting = false, myName = "Ravi", hostName = "Asha", members = listOf(Member("1", "Asha", true), Member("2", "Ravi")))
    private val host = Room(code, hosting = true, myName = "Asha", phase = Phase.Live, members = listOf(Member("1", "Asha", true)))

    @Test fun aGuestNotInYetIsntToldTheyreListening() {
        assertEquals("Looking for the host…", roomPillText(guest.copy(phase = Phase.FindingHost)))
        assertEquals("Waiting to be let in…", roomPillText(guest.copy(phase = Phase.Waiting)))
        assertEquals("Lost touch with the host", roomPillText(guest.copy(phase = Phase.LostHost)))
        assertEquals("With Asha · 2 listening", roomPillText(guest.copy(phase = Phase.Live)))
    }

    @Test fun theHostSeesWhoWaits() {
        assertEquals("Your room · 1 listening", roomPillText(host))
        assertEquals("Ravi wants to join", roomPillText(host.copy(requests = listOf(Member("2", "Ravi")))))
        assertEquals("Asking to join · 2", roomPillText(host.copy(requests = listOf(Member("2", "Ravi"), Member("3", "Mina")))))
    }
}
