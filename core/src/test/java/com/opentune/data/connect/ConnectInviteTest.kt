package com.opentune.data.connect

import com.opentune.data.account.PairingCrypto
import com.opentune.data.account.ShareCrypto
import com.opentune.data.together.AdmitKem
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.RoomTransport
import java.security.KeyPair
import java.security.interfaces.ECPublicKey
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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

    /** A door of [g] at [invite]'s; [decide] answers each knock put to the person (yes by default). */
    private fun door(hub: Hub, invite: ConnectInvite, g: ConnectGroup = group, asked: MutableList<KnockRequest> = mutableListOf(), decide: (KnockRequest) -> Boolean? = { true }) =
        ConnectDoors(hub.transport(), { listOf(invite) }, { g }, { "Pixel 9" }, ask = { _, r -> synchronized(asked) { asked += r }; decide(r)?.let(r::decide) }).start(GlobalScope)

    @Test fun aDeviceTheyLetInJoinsAndBothShowTheSameCode() = runBlocking {
        val hub = Hub()
        val invite = ConnectInvite.generate(group)
        val asked = mutableListOf<KnockRequest>()
        val offers = mutableListOf<KnockOffer>()
        val open = door(hub, invite, asked = asked) { null }
        val joining = async { ConnectDoor.knock(invite, "Laptop", hub.transport(), 10_000) { synchronized(offers) { offers += it } } }
        // Nothing until the person says so.
        repeat(100) { if (synchronized(asked) { asked.isEmpty() } || synchronized(offers) { offers.isEmpty() }) delay(20) }
        val request = synchronized(asked) { asked.single() }
        assertEquals("Laptop", request.name)
        assertEquals(request.code, synchronized(offers) { offers.single() }.code)
        assertEquals("Pixel 9", offers.single().by)
        assertTrue(request.code.matches(Regex("[0-9]{6}")))
        assertFalse(hub.kept.any { "\"a\"" in it.content })
        request.decide(true)
        val joined = joining.await()
        open.cancel()
        assertEquals(group, joined?.group)
        assertEquals("Pixel 9", joined?.by)
    }

    @Test fun aDeviceTheyDontLetInStaysOut() = runBlocking {
        val hub = Hub()
        val invite = ConnectInvite.generate(group)
        val open = door(hub, invite) { false }
        assertNull(ConnectDoor.knock(invite, "Laptop", hub.transport(), 3_000))
        open.cancel()
        assertFalse(hub.kept.any { "\"a\"" in it.content })
    }

    @Test fun anAnswerFromSomeoneElseWithTheInviteIsntTaken() = runBlocking {
        // Someone who saw the link, or the account's playlist, answers first with a group of their own.
        val theirs = ConnectGroup.generate()
        for (invite in listOf(ConnectInvite.generate(group), ConnectInvite.forAccount(group), ConnectInvite.forAccount(group, 2))) {
            val hub = Hub()
            val open = door(hub, invite, g = theirs)
            assertNull(ConnectDoor.knock(invite, "Laptop", hub.transport(), 3_000))
            open.cancel()
            // The answer did come: it's what the device turned down.
            assertTrue(hub.kept.any { "\"a\"" in it.content })
        }
        // The account's invite with the group it was made from: taken.
        val hub = Hub()
        val invite = ConnectInvite.forAccount(group, 2)
        val open = door(hub, invite)
        assertEquals(group, ConnectDoor.knock(invite, "Laptop", hub.transport(), 10_000)?.group)
        open.cancel()
    }

    @Test fun anAnswerWithACodeTheDeviceDidntShowIsntTaken() {
        val invite = ConnectInvite.generate(group)
        val knocking = ConnectDoor.knocking(invite, "Laptop")
        val knock = ConnectDoor.readKnock(invite, knocking.content)!!
        val offer = ConnectDoor.offer(invite, knock, group, "Pixel 9", com.opentune.data.together.Schnorr.newPrivateKey())!!
        val answer = offer.answer()!!
        // The offer never reached the device: its code wasn't shown, so its answer isn't taken.
        assertNull(ConnectDoor.readAnswer(invite, knocking, answer.content))
        assertEquals(offer.code, ConnectDoor.readOffer(invite, knocking, offer.offer.content)?.code)
        assertEquals(group, ConnectDoor.readAnswer(invite, knocking, answer.content)?.group)
    }

    @Test fun knocksAreLimited() = runBlocking {
        val hub = Hub()
        val invite = ConnectInvite.generate(group)
        var now = 1_000_000L
        val asked = mutableListOf<KnockRequest>()
        val doors = ConnectDoors(hub.transport(), { listOf(invite) }, { group }, { "Pixel 9" }, ask = { _, r -> synchronized(asked) { asked += r } }, clock = { now })
        val open = doors.start(GlobalScope)
        val signer = com.opentune.data.together.Schnorr.newPrivateKey()
        fun knock() = hub.transport().publish(ConnectDoor.event(invite, signer, ConnectDoor.knocking(invite, "Someone").content))
        // Many at once: one heard.
        repeat(5) { knock() }
        delay(500)
        assertEquals(1, synchronized(asked) { asked.size })
        // One every few seconds: no more than three waiting for the person.
        repeat(5) { now += ConnectDoors.NEW_EVERY_MS; knock(); delay(150) }
        delay(300)
        assertEquals(ConnectDoors.MAX_WAITING, synchronized(asked) { asked.size })
        open.cancel()
    }

    @Test fun anInviteLinkLetsOneDeviceIn() = runBlocking {
        val hub = Hub()
        val came = mutableListOf<String>()
        val links = InviteLinks({ group }, { "Pixel 9" }, { true }, { came += it.name }, ask = { it.decide(true) })
        links.transportFor = { hub.transport() }
        val invite = links.create()
        assertTrue(invite.leadsTo(group))
        assertEquals(group, ConnectDoor.knock(invite, "First", hub.transport(), 10_000)?.group)
        assertNull(ConnectDoor.knock(invite, "Second", hub.transport(), 4_000))
        assertEquals(listOf("First"), came)
    }

    @Test fun aLinkLetsTheFirstDeviceInEvenAfterARestart() = runBlocking {
        val hub = Hub()
        var saved = ""
        val came = mutableListOf<String>()
        val links = InviteLinks({ group }, { "Pixel 9" }, { true }, { came += it.name }, save = { saved = it }, ask = { it.decide(true) })
        links.transportFor = { hub.transport() }
        val invite = links.create()
        assertEquals(group, ConnectDoor.knock(invite, "First", hub.transport(), 10_000)?.group)
        // Kept over a restart, as used.
        val again = InviteLinks({ group }, { "Pixel 9" }, { true }, { came += it.name }, saved = saved, ask = { it.decide(true) })
        again.transportFor = { hub.transport() }
        again.reopen()
        assertNull(ConnectDoor.knock(invite, "Third", hub.transport(), 4_000))
        assertEquals(listOf("First"), came)
    }

    @Test fun aKnockAtAnotherDoorIsNotAnswered() = runBlocking {
        val hub = Hub()
        val open = door(hub, ConnectInvite.generate(group))
        assertNull(ConnectDoor.knock(ConnectInvite.generate(group), "Laptop", hub.transport(), 3_000))
        open.cancel()
    }

    @Test fun theInviteAndARecordingDontOpenTheSecret() = runBlocking {
        val hub = Hub()
        val invite = ConnectInvite.generate(group)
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
            val c = PairingCrypto.decode(opened["c"]!!.jsonPrimitive.content)
            for (guess in listOf(ByteArray(32), AdmitKem.generate().public.copyOf(32))) {
                val pair = ShareCrypto.keyPair()
                val key = ConnectDoor.groupKey(pair.private, theirs, knock.ecdh, theirs, guess, knock.kem, c, knock.id, invite)
                assertTrue(runCatching { ShareCrypto.open(key, PairingCrypto.decode(opened["s"]!!.jsonPrimitive.content), "connect/group") }.isFailure)
            }
        }
    }

    @Test fun theSameSecretComesFromEitherSideAndBindsTheExchange() {
        val invite = ConnectInvite.generate(group)
        val knocker = ShareCrypto.keyPair()
        val answerer = ShareCrypto.keyPair()
        val k = ShareCrypto.raw(knocker.public as ECPublicKey)
        val a = ShareCrypto.raw(answerer.public as ECPublicKey)
        val kem = ByteArray(32) { 7 }
        val m = ByteArray(AdmitKem.PUBLIC_SIZE) { 1 }
        val c = ByteArray(AdmitKem.CIPHERTEXT_SIZE) { 2 }
        val one = ConnectDoor.groupKey(knocker.private, a, k, a, kem, m, c, "id-0123456789abcdef", invite)
        val two = ConnectDoor.groupKey(answerer.private, k, k, a, kem, m, c, "id-0123456789abcdef", invite)
        assertArrayEquals(one, two)
        // Another invite, ciphertext, ML-KEM key or knock: another key.
        assertFalse(one.contentEquals(ConnectDoor.groupKey(knocker.private, a, k, a, kem, m, c, "id-0123456789abcdef", ConnectInvite.generate(group))))
        assertFalse(one.contentEquals(ConnectDoor.groupKey(knocker.private, a, k, a, kem, m, c.copyOf().also { it[0] = 9 }, "id-0123456789abcdef", invite)))
        assertFalse(one.contentEquals(ConnectDoor.groupKey(knocker.private, a, k, a, kem, m.copyOf().also { it[0] = 9 }, c, "id-0123456789abcdef", invite)))
        assertFalse(one.contentEquals(ConnectDoor.groupKey(knocker.private, a, k, a, kem, m, c, "id-0123456789abcdeX", invite)))
    }

    @Test fun theWebPlayerOpensTheSameKnockAndAnswer() {
        // invite.test.ts in the web player opens this same one with its own code.
        val v = Json.parseToJsonElement(javaClass.getResource("/connect/inviteVector.json")!!.readText()) as JsonObject
        fun s(name: String) = v[name]!!.jsonPrimitive.content
        val invite = ConnectInvite.parse(ConnectInvite.APP_LINK + s("invite"))!!
        val group = ConnectGroup.parse(s("group"))!!
        assertEquals(s("tag"), invite.tag)
        assertTrue(invite.leadsTo(group))
        assertEquals(s("account"), ConnectInvite.forAccount(group).bare)
        assertEquals(s("account3"), ConnectInvite.forAccount(group, 3).bare)
        val pub = PairingCrypto.decode(s("e"))
        val knocking = ConnectDoor.Knocking(
            s("id"), KeyPair(ShareCrypto.publicKey(pub), ShareCrypto.privateKey(PairingCrypto.decode(s("d")))), pub,
            AdmitKem.fromSeed(PairingCrypto.decode(s("kemSeed"))), "",
        )
        assertEquals(KnockOffer(s("by"), s("code")), ConnectDoor.readOffer(invite, knocking, s("offer")))
        val joined = ConnectDoor.readAnswer(invite, knocking, s("answer"))
        assertEquals(group, joined?.group)
        assertEquals(s("by"), joined?.by)
    }

    @Test fun linksAndTheAccountsInvite() {
        val invite = ConnectInvite.generate(group)
        assertEquals(invite, ConnectInvite.parse(invite.appLink))
        assertEquals(invite, ConnectInvite.parse(invite.webLink))
        assertTrue(ConnectInvite.parse(invite.webLink)!!.leadsTo(group))
        assertFalse(invite.leadsTo(ConnectGroup.generate()))
        // A link without its commitment isn't one.
        assertNull(ConnectInvite.parse(ConnectInvite.APP_LINK + invite.bare))
        assertNull(ConnectInvite.parse(group.appLink))
        assertNull(ConnectInvite.parse(group.webLink))
        assertNull(ConnectGroup.parse(invite.appLink))
        assertNull(ConnectGroup.parse(invite.webLink))
        assertNull(ConnectInvite.parse("opentune://connect/invite#short"))
        // The account's invite: the same on every device of the group, another for each epoch, and the secret isn't in it.
        assertEquals(ConnectInvite.forAccount(group), ConnectInvite.forAccount(ConnectGroup(group.secret.copyOf())))
        assertNotEquals(ConnectInvite.forAccount(group), ConnectInvite.forAccount(group, 1))
        assertNotEquals(ConnectInvite.forAccount(group), ConnectInvite.forAccount(ConnectGroup.generate()))
        assertFalse(ConnectInvite.forAccount(group).bare == group.encoded)
        assertNotEquals(group.tag, ConnectInvite.forAccount(group).tag)
    }

    @Test fun theAccountKeepsWhichInviteAndAnOldDeviceDoesntWinIt() {
        val text = ConnectAccountSync.description(group, 4)
        val kept = ConnectAccountSync.keptIn(text) as ConnectAccountSync.Kept.Invite
        assertEquals(ConnectInvite.forAccount(group, 4), kept.invite)
        assertEquals(4, kept.invite.accountEpoch)
        assertEquals(0, (ConnectAccountSync.keptIn(ConnectAccountSync.description(group)) as ConnectAccountSync.Kept.Invite).invite.accountEpoch)
        // What a device from before invites writes back.
        val old = ConnectAccountSync.keptIn("opentune-connect:v1:${group.encoded}") as ConnectAccountSync.Kept.Secret
        assertEquals(group, old.group)
        // This group's own secret: the invite goes back, nothing is joined, and the secret is to change.
        assertEquals(ConnectAccountSync.OldSecret(group, null, true), ConnectAccountSync.afterOldSecret(group, old.group))
        // An old device in another group: this device stays in its own, and its invite goes back.
        val other = ConnectGroup.generate()
        assertEquals(ConnectAccountSync.OldSecret(other, null, false), ConnectAccountSync.afterOldSecret(other, old.group))
        // A device in no group yet joins it, as before invites.
        assertEquals(ConnectAccountSync.OldSecret(group, group, true), ConnectAccountSync.afterOldSecret(null, old.group))
    }

    private fun openAnswer(invite: ConnectInvite, content: String): JsonObject {
        val sealed = (Json.parseToJsonElement(content) as JsonObject)["a"]!!.jsonPrimitive.content
        return Json.parseToJsonElement(String(ShareCrypto.open(invite.doorKey(), PairingCrypto.decode(sealed), "connect/answer"))) as JsonObject
    }
}
