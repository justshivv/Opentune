package com.opentune.data.connect

import com.opentune.data.connect.ConnectMsg.Ack
import com.opentune.data.connect.ConnectMsg.Command
import com.opentune.data.connect.ConnectMsg.Leave
import com.opentune.data.connect.ConnectMsg.Ping
import com.opentune.data.connect.ConnectMsg.Pong
import com.opentune.data.connect.ConnectMsg.Presence
import com.opentune.data.connect.ConnectMsg.Settings
import com.opentune.data.connect.ConnectMsg.State
import com.opentune.data.connect.ConnectMsg.Transfer
import com.opentune.data.settings.EqSnapshot
import com.opentune.data.settings.FilterType
import com.opentune.data.settings.HeadphoneEq
import com.opentune.data.settings.LyricsSource
import com.opentune.data.settings.ParametricFilter
import com.opentune.data.settings.SettingsState
import com.opentune.data.settings.ThemeMode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectMessagesTest {
    private val song = CTrack("dQw4w9WgXcQ", "Never Gonna Give You Up", "Rick Astley", "https://i.ytimg.com/x.jpg", "3:33", "Whenever")

    @Test fun everyKindSurvivesTheWire() {
        val all = listOf(
            Presence("a", 1, 2, "POCO X7 Pro", "phone", active = true),
            State("a", 2, 3, song, playing = true, pos = 1234, queue = listOf(song), volume = 0.5f, shuffle = true, repeat = "all"),
            Command("b", 3, 4, to = "a", id = "c1", action = "seek", pos = 5000),
            Command("b", 4, 5, to = "a", id = "c2", action = "addToQueue", tracks = listOf(song)),
            Ack("a", 5, 6, to = "b", id = "c1", ok = false, reason = "unplayable"),
            Transfer("a", 6, 7, to = "b", id = "t1", queue = listOf(song, song), index = 1, pos = 9000, playing = false),
            Leave("a", 7, 8),
            Ping("b", 8, 9, to = "a", c = 100),
            Pong("a", 9, 10, to = "b", c = 100, h = 140),
            Settings("a", 10, 11, to = "b", id = "s1", name = "Pixel 8", settings = SharedSettings.document(SettingsState())),
            Settings("a", 11, 12, to = "b", id = "s2", settings = JsonObject(emptyMap())),
        )
        for (m in all) assertEquals(m, ConnectMsg.decode(ConnectMsg.encode(m)))
    }

    @Test fun aQueuesIdIsTheSameOnTheWeb() {
        // web/app/src/connect/connect.test.ts checks the same values.
        val q = listOf(CTrack("a".repeat(11), "A", "X"), CTrack("b".repeat(11), "B", "X"))
        assertEquals("36bbfb2a", ConnectMsg.queueId(q))
        assertEquals("811c9dc5", ConnectMsg.queueId(emptyList()))
    }

    /** The web player writes these by hand; this pins the format both sides use. */
    @Test fun theWireFormatIsPinned() {
        assertEquals(
            Command("a", 1, 2, to = "b", id = "c", action = "seek", pos = 5000),
            ConnectMsg.decode("""{"type":"command","from":"a","seq":1,"at":2,"to":"b","id":"c","action":"seek","pos":5000}"""),
        )
        assertEquals(
            State("a", 1, 2, CTrack("dQw4w9WgXcQ", "T"), playing = true, pos = 7),
            ConnectMsg.decode("""{"type":"state","from":"a","seq":1,"at":2,"track":{"id":"dQw4w9WgXcQ","title":"T"},"playing":true,"pos":7,"extra":1}"""),
        )
        assertEquals(
            """{"type":"ack","from":"a","seq":1,"at":2,"to":"b","id":"c"}""",
            ConnectMsg.encode(Ack("a", 1, 2, to = "b", id = "c")),
        )
    }

    /** As the web player reads and writes it (web/app/src/connect/messages.ts). */
    @Test fun settingsKeepTheirWireFormat() {
        val text = """{"type":"settings","from":"a","seq":1,"at":2,"to":"b","id":"c","name":"Pixel 8","settings":{"theme":{"mode":"DARK"}}}"""
        val m = ConnectMsg.decode(text) as Settings
        assertEquals("b", m.to)
        assertEquals("c", m.id)
        assertEquals("Pixel 8", m.name)
        assertEquals("DARK", m.settings.jsonObject["theme"]!!.jsonObject["mode"]!!.jsonPrimitive.content)
        assertEquals(text, ConnectMsg.encode(m))
        // Fields this version doesn't know (a newer sender's) are passed over.
        val newer = ConnectMsg.decode("""{"type":"settings","from":"a","seq":1,"at":2,"to":"b","id":"c","settings":{},"extra":[1],"how":"x"}""") as Settings
        assertEquals(Settings("a", 1, 2, to = "b", id = "c", settings = JsonObject(emptyMap())), newer)
        // Not an object: still read, for the device it's for to answer that it can't use it.
        assertEquals(JsonPrimitive("x"), (ConnectMsg.decode("""{"type":"settings","from":"a","seq":1,"at":2,"to":"b","id":"c","settings":"x"}""") as Settings).settings)
        // Without its settings, its receiver or its id it's nothing.
        assertNull(ConnectMsg.decode("""{"type":"settings","from":"a","seq":1,"at":2,"to":"b","id":"c"}"""))
        assertNull(ConnectMsg.decode("""{"type":"settings","from":"a","seq":1,"at":2,"id":"c","settings":{}}"""))
        assertNull(ConnectMsg.decode("""{"type":"settings","from":"a","seq":1,"at":2,"to":"b","settings":{}}"""))
    }

    /**
     * A phone's settings in use for a long while: every song's own lyrics offset and source kept
     * (500 each, as many as AppSettings keeps), an equalizer saved for each of several outputs
     * with headphone corrections, and many pinned playlists. Sealed, the whole of it can pass a
     * relay's limit; what's sent then leaves out those parts, biggest first, and still fits.
     */
    @Test fun settingsFitARelay() {
        val group = ConnectGroup.generate()
        val plain = Settings("a1b2c3d4e5f6", 1_765_000_000_000, 1_765_000_000_000, to = "f6e5d4c3b2a1", id = "0123456789ab", name = "Pixel 9 Pro", settings = SharedSettings.document(SettingsState()))
        val usual = ConnectMsg.fit(plain, group)
        println("settings message, defaults: ${ConnectMsg.encode(plain).length} chars plain, ${usual.length} sealed of ${ConnectMsg.MAX_SEALED}")
        assertEquals(plain, ConnectMsg.decode(group.open(usual)!!))

        val headphone = HeadphoneEq("Sennheiser HD 600", "oratory1990", -6.2f, List(10) { ParametricFilter(FilterType.PEAK, 100f * (it + 1), -2.5f, 1.41f) })
        val outputs = (listOf("speaker", "wired", "usb") + List(8) { "bt:00:1A:7D:DA:71:${10 + it}" }).associateWith { EqSnapshot(true, List(15) { 1.5f }, -3f, 2f, 1f, 0f, headphone) }
        val ids = List(500) { "%011d".format(it).replace('0', 'x') }
        val busy = SettingsState().let { s ->
            s.copy(
                theme = s.theme.copy(mode = ThemeMode.DARK),
                equalizer = s.equalizer.copy(enabled = true, headphone = headphone, perOutput = true, outputs = outputs),
                ui = s.ui.copy(pinnedPlaylists = List(60) { "VLPL" + "x".repeat(32) + it }),
                lyrics = s.lyrics.copy(offsets = ids.associateWith { -350L }, chosen = ids.associateWith { LyricsSource.PAXSENIX }),
            )
        }
        val heavy = plain.copy(settings = SharedSettings.document(busy))
        val whole = group.seal(ConnectMsg.encode(heavy)).length
        val sealed = ConnectMsg.fit(heavy, group)
        println("settings message, long used: $whole sealed whole, ${sealed.length} as sent")
        assertTrue(whole > ConnectMsg.MAX_SEALED)
        assertTrue(sealed.length <= ConnectMsg.MAX_SEALED)
        val sent = (ConnectMsg.decode(group.open(sealed)!!) as Settings).settings.jsonObject
        // The settings themselves all went; only the optional parts were left out.
        assertEquals("DARK", sent["theme"]!!.jsonObject["mode"]!!.jsonPrimitive.content)
        assertFalse("outputs" in sent["equalizer"]!!.jsonObject)
        assertTrue("headphone" in sent["equalizer"]!!.jsonObject)
        assertFalse("recentSearches" in sent)
    }

    @Test fun strangersAreDropped() {
        assertNull(ConnectMsg.decode("""{"type":"dance","from":"a","seq":1,"at":2}"""))
        assertNull(ConnectMsg.decode("not json"))
    }

    @Test fun aLongQueueIsCutToFit() {
        val group = ConnectGroup.generate()
        val long = CTrack("dQw4w9WgXcQ", "x".repeat(300), "y".repeat(300))
        val state = State("a", 1, 2, song, playing = true, queue = List(1000) { long })
        val sealed = ConnectMsg.fit(state, group)
        assertTrue(sealed.length <= ConnectMsg.MAX_SEALED)
        val back = ConnectMsg.decode(group.open(sealed)!!) as State
        assertTrue(back.queue.size in 1..ConnectMsg.MAX_QUEUE)
        assertEquals(song, back.track)

        val transfer = Transfer("a", 1, 2, to = "b", id = "t", queue = List(500) { long } + song, index = 500)
        val moved = ConnectMsg.decode(group.open(ConnectMsg.fit(transfer, group))!!) as Transfer
        assertEquals(song, moved.queue[moved.index])
    }

    @Test fun anExplicitSongSaysSoToTheOtherDevice() {
        val explicit = com.opentune.data.model.Song("dQw4w9WgXcQ", "T", "A", null, isExplicit = true)
        assertEquals(true, CTrack.of(explicit)!!.toSong().isExplicit)
        assertEquals(true, com.opentune.data.together.Track.of(explicit)!!.toSong().isExplicit)
        // Not said otherwise, so messages stay as they were.
        assertEquals(null, CTrack.of(explicit.copy(isExplicit = false))!!.explicit)
    }
}
