package com.opentune.data.discord

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class DiscordRpcTest {
    private fun now(title: String = "Labon Ko", positionMs: Long = 60_000, rate: Float = 1f) = DiscordRpc.NowPlaying(
        videoId = "dQw4w9WgXcQ", title = title, artist = "Pritam", album = "Bhool Bhulaiyaa",
        artworkUrl = "https://lh3.googleusercontent.com/cover", durationMs = 240_000, positionMs = positionMs, rate = rate, playing = true,
    )

    @Test fun listeningCardWithTheSongAndItsPlace() {
        val before = System.currentTimeMillis()
        val p = DiscordRpc.presence("token", now())
        val a = p.getJSONArray("activities").getJSONObject(0)
        // A Listening activity: the card is headed "Listening to NepTune · Labon Ko" and draws the progress bar.
        assertEquals(2, a.getInt("type"))
        assertEquals("NepTune · Labon Ko", a.getString("name"))
        // The compact status line reads the name, so it leads with the app: "NepTune · Labon Ko".
        assertEquals(0, a.getInt("status_display_type"))
        assertEquals("Labon Ko", a.getString("details"))
        assertEquals("Pritam", a.getString("state"))
        val t = a.getJSONObject("timestamps")
        // Started a minute ago, ends three minutes from now.
        assertTrue(t.getLong("start") in before - 61_000..before - 58_000)
        assertEquals(240_000.0, (t.getLong("end") - t.getLong("start")).toDouble(), 50.0)
        assertEquals("https://music.youtube.com/watch?v=dQw4w9WgXcQ", a.getJSONObject("metadata").getJSONArray("button_urls").getString(0))
    }

    @Test fun artistCarriesTheQuality() {
        val a = DiscordRpc.presence("token", now().copy(quality = "Lossless · 16-bit · 44.1 kHz"))
            .getJSONArray("activities").getJSONObject(0)
        assertEquals("Pritam · Lossless · 16-bit · 44.1 kHz", a.getString("state"))
    }

    @Test fun keepsWithinDiscordsLimits() {
        val a = DiscordRpc.presence("token", now(title = "x".repeat(300))).getJSONArray("activities").getJSONObject(0)
        assertTrue(a.getString("details").length <= 128)
        val buttons = a.getJSONArray("buttons")
        for (i in 0 until buttons.length()) assertTrue(buttons.getString(i).length in 2..32)
    }

    @Test fun aFasterSongEndsSooner() {
        val a = DiscordRpc.presence("token", now(positionMs = 0, rate = 2f)).getJSONArray("activities").getJSONObject(0)
        val t = a.getJSONObject("timestamps")
        assertEquals(120_000.0, (t.getLong("end") - t.getLong("start")).toDouble(), 50.0)
        assertTrue(a.getString("details").endsWith("[2.00x]"))
    }
    @Test fun aPausedSongKeepsItsCardWithoutAClock() {
        val a = DiscordRpc.presence("token", now().copy(playing = false))
            .getJSONArray("activities").getJSONObject(0)
        assertEquals("Labon Ko", a.getString("details"))
        assertTrue(a.isNull("timestamps"))
        // Where it stopped, standing still: Discord's own counter can't be frozen, so the place is in the text.
        assertEquals("Paused · 1:00 / 4:00", a.getString("state"))
    }

    @Test fun aPausedLongChapterShowsHoursAndAnUnknownLengthShowsThePlaceAlone() {
        val long = DiscordRpc.presence("token", now(positionMs = 3_725_000).copy(durationMs = 4_334_000, playing = false))
            .getJSONArray("activities").getJSONObject(0)
        assertEquals("Paused · 1:02:05 / 1:12:14", long.getString("state"))
        val unknown = DiscordRpc.presence("token", now(positionMs = 219_000).copy(durationMs = 0, playing = false))
            .getJSONArray("activities").getJSONObject(0)
        assertEquals("Paused · 3:39", unknown.getString("state"))
    }

    @Test fun resumingStartsTheClockFromWhereItStopped() {
        val before = System.currentTimeMillis()
        val t = DiscordRpc.presence("token", now(positionMs = 219_000)).getJSONArray("activities").getJSONObject(0).getJSONObject("timestamps")
        assertTrue(t.getLong("start") in before - 220_000..before - 218_000)
    }

    /** A gateway that greets, waits for the sign-in and then hangs up with each of [codes] in turn, keeping the socket open as Discord may. */
    private class HangingUp(private val codes: List<Int>) : AutoCloseable {
        private val server = java.net.ServerSocket(0)
        private val open = java.util.concurrent.CopyOnWriteArrayList<java.net.Socket>()
        val connections = java.util.concurrent.atomic.AtomicInteger()
        val url get() = "ws://127.0.0.1:${server.localPort}/"

        init {
            kotlin.concurrent.thread(isDaemon = true) {
                while (!server.isClosed) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    open += s
                    val n = connections.getAndIncrement()
                    kotlin.concurrent.thread(isDaemon = true) { runCatching { serve(s, codes.getOrNull(n)) } }
                }
            }
        }

        private fun serve(s: java.net.Socket, code: Int?) {
            val input = java.io.DataInputStream(s.getInputStream())
            val out = s.getOutputStream()
            var key = ""
            while (true) {
                @Suppress("DEPRECATION") val line = input.readLine()
                if (line.isNullOrEmpty()) break
                if (line.startsWith("Sec-WebSocket-Key:", true)) key = line.substringAfter(':').trim()
            }
            val accept = java.util.Base64.getEncoder().encodeToString(
                java.security.MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
            )
            out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
            val hello = """{"op":10,"d":{"heartbeat_interval":41250}}""".toByteArray()
            out.write(byteArrayOf(0x81.toByte(), hello.size.toByte()) + hello)
            input.readUnsignedByte() // the sign-in
            if (code != null) out.write(byteArrayOf(0x88.toByte(), 2, (code shr 8).toByte(), code.toByte()))
            out.flush()
            while (input.read() >= 0) Unit
        }

        override fun close() { server.close(); open.forEach { runCatching { it.close() } } }
    }

    private fun connectedTo(gateway: HangingUp, check: () -> Unit) {
        val before = DiscordRpc.gatewayUrl
        val probeBefore = DiscordRpc.probeMe
        val field = DiscordRpc::class.java.getDeclaredField("_account").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val account = field.get(DiscordRpc) as kotlinx.coroutines.flow.MutableStateFlow<DiscordRpc.Account?>
        DiscordRpc.gatewayUrl = gateway.url
        account.value = DiscordRpc.Account("token", "1", "Name", "name", null)
        try {
            DiscordRpc.update(now())
            check()
        } finally {
            DiscordRpc.closeSession()
            account.value = null
            DiscordRpc.forgetRefused()
            DiscordRpc.probeMe = probeBefore
            DiscordRpc.gatewayUrl = before
        }
    }

    private fun within(ms: Long, done: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (done()) return true; Thread.sleep(20) }
        return done()
    }

    @Test fun aRefusedSignInIsSaidAtOnce() = HangingUp(listOf(4004)).use { gateway ->
        DiscordRpc.probeMe = { 200 }
        connectedTo(gateway) {
            assertTrue("still ${DiscordRpc.status.value}", within(5_000) { DiscordRpc.status.value == DiscordRpc.Status.Error })
            assertTrue(DiscordRpc.problem.value.orEmpty().startsWith("Discord turned this sign-in away"))
            // Asking again with the same sign-in never helps.
            Thread.sleep(1_500)
            assertEquals(1, gateway.connections.get())
        }
    }

    @Test fun aDeadSignInIsForgottenAfterOneCheck() = HangingUp(listOf(4004)).use { gateway ->
        val probes = java.util.concurrent.atomic.AtomicInteger()
        DiscordRpc.probeMe = { probes.incrementAndGet(); 401 }
        connectedTo(gateway) {
            assertTrue(within(5_000) { DiscordRpc.account.value == null })
            assertTrue(DiscordRpc.problem.value.orEmpty().contains("no longer valid"))
            // The dead sign-in is never asked again, however often songs change.
            DiscordRpc.update(now(title = "Another"))
            Thread.sleep(1_000)
            assertEquals(1, gateway.connections.get())
            assertEquals(1, probes.get())
        }
    }

    @Test fun aLiveAccountRefusedHereKeepsItsNameButNeverReconnects() = HangingUp(listOf(4004)).use { gateway ->
        val probes = java.util.concurrent.atomic.AtomicInteger()
        DiscordRpc.probeMe = { probes.incrementAndGet(); 200 }
        connectedTo(gateway) {
            assertTrue(within(5_000) { probes.get() == 1 })
            assertEquals("Name", DiscordRpc.account.value?.name)
            assertTrue(DiscordRpc.problem.value.orEmpty().startsWith("Discord turned this sign-in away"))
            DiscordRpc.update(now(title = "Another"))
            DiscordRpc.update(now(title = "Third"))
            Thread.sleep(1_500)
            assertEquals(1, gateway.connections.get())
            assertEquals(1, probes.get())
        }
    }

    @Test fun noAnswerFromTheCheckKeepsTheAccountAndStillNeverReconnects() = HangingUp(listOf(4004)).use { gateway ->
        val probes = java.util.concurrent.atomic.AtomicInteger()
        DiscordRpc.probeMe = { probes.incrementAndGet(); null }
        connectedTo(gateway) {
            assertTrue(within(5_000) { probes.get() == 1 })
            assertEquals("Name", DiscordRpc.account.value?.name)
            DiscordRpc.update(now(title = "Another"))
            Thread.sleep(1_500)
            assertEquals(1, gateway.connections.get())
            assertEquals(1, probes.get())
        }
    }

    @Test fun aConnectionDiscordEndsIsOpenedAgain() = HangingUp(listOf(1001, 4000)).use { gateway ->
        connectedTo(gateway) { assertTrue("${gateway.connections.get()} connections", within(8_000) { gateway.connections.get() >= 3 }) }
    }
}
