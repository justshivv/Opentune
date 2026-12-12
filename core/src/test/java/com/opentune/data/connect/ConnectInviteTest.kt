package com.opentune.data.connect

import com.opentune.data.account.PairingCrypto
import com.opentune.data.account.ShareCrypto
import com.opentune.data.together.AdmitKem
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.RoomTransport
import java.security.interfaces.ECPublicKey
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A device joining by an invite, through an in-memory relay. */
class ConnectInviteTest {
    private class Hub {
        val flow = MutableSharedFlow<NostrEvent>(replay = 256, extraBufferCapacity = 256)
        fun transport() = object : RoomTransport {
            override val events: SharedFlow<NostrEvent> = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 256).also { mine ->
                GlobalScope.launch { flow.collect { mine.emit(it) } }
            }
            override val connected = MutableStateFlow(1)
            override fun start() = Unit
            override fun publish(event: NostrEvent) = flow.tryEmit(event)
            override fun close() = Unit
        }
        /** Everything the relay was given, as an onlooker keeping copies would have it. */
        val kept: List<NostrEvent> get() = flow.replayCache
    }

    private val group = ConnectGroup.generate()

    private fun door(hub: Hub, invite: ConnectInvite, admit: (ConnectInvite, Knock) -> Boolean = { _, _ -> true }) =
        ConnectDoors(hub.transport(), { listOf(invite) }, { group }, { "Pixel 9" }, admit).start(GlobalScope)

    @Test fun aDeviceWithTheInviteIsLetIn() = runBlocking {
        val hub = Hub()
        val invite = ConnectInvite.generate()
        var asked: Knock? = null
        val open = door(hub, invite) { _, k -> asked = k; true }
        val joined = ConnectDoor.knock(invite, "Laptop", hub.transport(), 10_000)
        open.cancel()
        assertEquals(group, joined?.group)
        assertEquals("Pixel 9", joined?.by)
        assertEquals("Laptop", asked?.name)
    }

    @Test fun anInviteLinkLetsOneDeviceIn() = runBlocking {
        val hub = Hub()
        val invite = ConnectInvite.generate()
        var used: String? = null
        val open = door(hub, invite) { _, k -> if (used == null || used == k.id) { used = k.id; true } else false }
        assertEquals(group, ConnectDoor.knock(invite, "First", hub.transport(), 10_000)?.group)
        assertNull(ConnectDoor.knock(invite, "Second", hub.transport(), 4_000))
        open.cancel()
    }

    @Test fun aLinkLetsTheFirstDeviceInEvenAfterARestart() = runBlocking {
        val hub = Hub()
        var saved = ""
        val came = mutableListOf<String>()
        val links = InviteLinks({ group }, { "Pixel 9" }, { true }, { came += it.name }, save = { saved = it })
        links.transportFor = { hub.transport() }
        val invite = links.create()
        assertEquals(group, ConnectDoor.knock(invite, "First", hub.transport(), 10_000)?.group)
        assertNull(ConnectDoor.knock(invite, "Second", hub.transport(), 4_000))
        assertEquals(listOf("First"), came)
        // Kept over a restart, as used.
        val again = InviteLinks({ group }, { "Pixel 9" }, { true }, { came += it.name }, saved = saved)
        again.transportFor = { hub.transport() }
        again.reopen()
        assertNull(ConnectDoor.knock(invite, "Third", hub.transport(), 4_000))
        assertEquals(listOf("First"), came)
    }

    @Test fun aKnockAtAnotherDoorIsNotAnswered() = runBlocking {
        val hub = Hub()
        val open = door(hub, ConnectInvite.generate())
        assertNull(ConnectDoor.knock(ConnectInvite.generate(), "Laptop", hub.transport(), 3_000))
        open.cancel()
    }

    @Test fun theInviteAndARecordingDontOpenTheSecret() = runBlocking {
        val hub = Hub()
        val invite = ConnectInvite.generate()
        val open = door(hub, invite)
        ConnectDoor.knock(invite, "Laptop", hub.transport(), 10_000)
        open.cancel()
        // Someone with the invite (a chat that kept the link) and every event the relays had.
        assertFalse(hub.kept.any { group.encoded in it.content || "Pixel 9" in it.content })
        val answers = hub.kept.filter { "\"a\"" in it.content }
        assertTrue(answers.isNotEmpty())
        val knock = hub.kept.firstNotNullOf { ConnectDoor.readKnock(invite, it.content) }
        val onlooker = ConnectDoor.knocking(invite, "Onlooker")
        for (a in answers) {
            // Their own keys don't fit the answer.
            assertNull(ConnectDoor.readAnswer(invite, onlooker, a.content))
            // Nor does ECDH alone, all a broken P-256 would give: ML-KEM's secret is missing.
            val opened = openAnswer(invite, a.content)
            val theirs = PairingCrypto.decode(opened["e"]!!.jsonPrimitive.content)
            for (guess in listOf(ByteArray(32), AdmitKem.generate().public.copyOf(32))) {
                val pair = ShareCrypto.keyPair()
                val key = ConnectDoor.groupKey(pair.private, theirs, knock.ecdh, theirs, guess, invite)
                assertTrue(runCatching { ShareCrypto.open(key, PairingCrypto.decode(opened["s"]!!.jsonPrimitive.content), "connect/group") }.isFailure)
            }
        }
    }

    @Test fun theSameSecretComesFromEitherSide() {
        val invite = ConnectInvite.generate()
        val knocker = ShareCrypto.keyPair()
        val answerer = ShareCrypto.keyPair()
        val k = ShareCrypto.raw(knocker.public as ECPublicKey)
        val a = ShareCrypto.raw(answerer.public as ECPublicKey)
        val kem = ByteArray(32) { 7 }
        val one = ConnectDoor.groupKey(knocker.private, a, k, a, kem, invite)
        val two = ConnectDoor.groupKey(answerer.private, k, k, a, kem, invite)
        assertArrayEquals(one, two)
        assertFalse(one.contentEquals(ConnectDoor.groupKey(knocker.private, a, k, a, kem, ConnectInvite.generate())))
    }

    @Test fun theWebPlayerDerivesTheSameKeys() {
        // invite.test.ts in the web player opens these with its own WebCrypto code.
        val invite = ConnectInvite(ByteArray(32) { 0x33 })
        val g = ConnectGroup(ByteArray(32) { 0x44 })
        assertEquals("395364973cdf8b2f4cde01a364693227", invite.tag)
        assertEquals("03sN3gQ1upe3CuCw9m2ukEVJAljtCgzq5JGGWMnRXpA", ConnectInvite.forAccount(g).encoded)
        val ext = PairingCrypto.decode("BGv4XV_oRZixDKYZnsCczX013NcZX90dx3N6DGcAbvJRuVLyXuwd7tH8oZGDiZBGY1fTFK37fpdguNmvyPOala0")
        val phone = PairingCrypto.decode("BAObhS22IkCKvlihjA8FZjGmykss_uwZiq4lAXytCdTo4gi2FuDcV3Wl2EB3XTja_UZ22jQQAhXovoV77SukrDA")
        val key = ConnectDoor.groupKey(ShareCrypto.privateKey(ByteArray(32) { 0x2e }), ext, ext, phone, ByteArray(32) { 0x5a }, invite)
        assertArrayEquals(g.secret, ShareCrypto.open(key, PairingCrypto.decode("ePqt1OI0WMMbbxq96ir6Xk1YEddLgAkWsb4-A4DUM34EUApoyo_QtFk-f7wAPAgCbOkZ25AKgX_ep-Va"), "connect/group"))
        assertEquals("{\"id\":\"x\"}", String(ShareCrypto.open(invite.doorKey(), PairingCrypto.decode("uww903vB0Bt2O961EmZS5LGDzRlKYpyNho_TVBfudJUyjNroQZ8"), "connect/knock")))
    }

    @Test fun linksAndTheAccountsInvite() {
        val invite = ConnectInvite.generate()
        assertEquals(invite, ConnectInvite.parse(invite.appLink))
        assertEquals(invite, ConnectInvite.parse(invite.webLink))
        assertNull(ConnectInvite.parse(group.appLink))
        assertNull(ConnectInvite.parse(group.webLink))
        assertNull(ConnectGroup.parse(invite.appLink))
        assertNull(ConnectGroup.parse(invite.webLink))
        assertNull(ConnectInvite.parse("opentune://connect/invite#short"))
        // The account's invite: the same on every device of the group, and the secret isn't in it.
        assertEquals(ConnectInvite.forAccount(group), ConnectInvite.forAccount(ConnectGroup(group.secret.copyOf())))
        assertNotEquals(ConnectInvite.forAccount(group), ConnectInvite.forAccount(ConnectGroup.generate()))
        assertFalse(ConnectInvite.forAccount(group).encoded == group.encoded)
        assertNotEquals(group.tag, ConnectInvite.forAccount(group).tag)
    }

    private fun openAnswer(invite: ConnectInvite, content: String): JsonObject {
        val sealed = (Json.parseToJsonElement(content) as JsonObject)["a"]!!.jsonPrimitive.content
        return Json.parseToJsonElement(String(ShareCrypto.open(invite.doorKey(), PairingCrypto.decode(sealed), "connect/answer"))) as JsonObject
    }
}
