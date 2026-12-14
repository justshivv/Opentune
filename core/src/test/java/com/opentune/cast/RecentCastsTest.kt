package com.opentune.cast

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RecentCastsTest {
    private val chromecast = CastTarget("cc-1", "Living Room TV", CastTarget.Kind.CHROMECAST, "192.168.1.30", 8009, "BRAVIA")
    private val dlna = CastTarget(
        "uuid:1234", "Kitchen Speaker", CastTarget.Kind.DLNA, "192.168.1.20",
        dlna = DlnaDevice("Kitchen Speaker", "http://192.168.1.20:1400/avt", null, "uuid:1234"),
    )
    private val musicAssistant = CastTarget(
        "ma:srv1:player1", "Study Speaker", CastTarget.Kind.MUSIC_ASSISTANT, "192.168.1.5",
        ma = MaPlayerRef("ws://192.168.1.5:8095/ws", "srv1", "player1", "player1", null),
    )

    @Test fun keepsEveryKindOfDevice() {
        val back = RecentCasts.fromJson(RecentCasts.toJson(listOf(musicAssistant, chromecast, dlna)))
        assertEquals(listOf(musicAssistant, chromecast, dlna), back)
    }

    @Test fun newestFirstOnceEachAndNoMoreThanThree() {
        listOf(chromecast, dlna, musicAssistant).forEach { RecentCasts.forget(it.id) }
        RecentCasts.remember(chromecast)
        RecentCasts.remember(dlna)
        RecentCasts.remember(chromecast)
        assertEquals(listOf("cc-1", "uuid:1234"), RecentCasts.list.value.map { it.id })
        RecentCasts.remember(musicAssistant)
        RecentCasts.remember(CastTarget("cc-2", "Bedroom", CastTarget.Kind.CHROMECAST, "192.168.1.31"))
        assertEquals(listOf("cc-2", "ma:srv1:player1", "cc-1"), RecentCasts.list.value.map { it.id })
    }

    /** Only what the search running now has found is cast to, at the address it has now; never a kept address. */
    @Test fun onlyWhatTheSearchFoundCanBeCastTo() {
        MaServer.forget()
        val moved = chromecast.copy(host = "192.168.1.44")
        assertEquals(
            listOf(RecentCasts.Shown(moved, found = true), RecentCasts.Shown(dlna, found = false)),
            RecentCasts.shown(devices = listOf(moved), playing = null, saved = listOf(chromecast, dlna)),
        )
        // The one playing has the card above.
        assertEquals(listOf(RecentCasts.Shown(dlna, found = false)), RecentCasts.shown(listOf(moved), playing = "cc-1", saved = listOf(chromecast, dlna)))
        // A speaker of a Music Assistant server that isn't set is left out, found or not.
        assertEquals(emptyList<RecentCasts.Shown>(), RecentCasts.shown(listOf(musicAssistant), playing = null, saved = listOf(musicAssistant)))
    }

    /** A device an earlier search found isn't found: it may be on another network now, and something else at its address. */
    @Test fun aDeviceFromAnEarlierSearchIsntFound() {
        MaServer.forget()
        Cast.newScan()
        Cast.add(chromecast)
        assertEquals(listOf(RecentCasts.Shown(chromecast, found = true)), RecentCasts.shown(Cast.devices.value, playing = null, saved = listOf(chromecast)))
        Cast.newScan()
        assertEquals(listOf(RecentCasts.Shown(chromecast, found = false)), RecentCasts.shown(Cast.devices.value, playing = null, saved = listOf(chromecast)))
    }

    /** Moving to another network forgets what was found on the one before; the same network doesn't. */
    @Test fun anotherNetworkForgetsWhatWasFound() {
        MaServer.forget()
        Cast.newScan()
        Cast.onNetwork(100L)
        Cast.add(chromecast)
        Cast.onNetwork(100L)
        assertEquals(listOf(chromecast), Cast.devices.value)
        Cast.onNetwork(200L)
        assertEquals(emptyList<CastTarget>(), Cast.devices.value)
        assertEquals(listOf(RecentCasts.Shown(chromecast, found = false)), RecentCasts.shown(Cast.devices.value, playing = null, saved = listOf(chromecast)))
    }

    @Test fun leavesOutWhatItCantRead() {
        val text = """[
            {"id":"x","name":"Future thing","kind":"AIRPLAY","host":"h","port":0},
            {"id":"y","name":"DLNA without its details","kind":"DLNA","host":"h","port":0},
            ${RecentCasts.toJson(listOf(chromecast)).removePrefix("[").removeSuffix("]")}
        ]"""
        assertEquals(listOf(chromecast), RecentCasts.fromJson(text))
    }
}
