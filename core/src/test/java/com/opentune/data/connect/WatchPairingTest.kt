package com.opentune.data.connect

import com.opentune.data.account.PairingCrypto
import com.opentune.data.account.ShareCrypto
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.RoomTransport
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The watch and the phone pairing through an in-memory relay. */
class WatchPairingTest {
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

    @Test fun theWatchGetsTheGroupAndThePhoneHearsBack() = runBlocking {
        val hub = Hub()
        val key = WatchPairingKey.generate()
        var shown: WatchCode? = null
        val watch = async { WatchPairing.receive(key, "Pixel Watch", { shown = it }, hub.transport(), 5_000) { true } }
        val name = WatchPairing.send(key.code, WatchOffer(group.encoded, "SAPISID=x", "Pixel 9"), hub.transport(), 5_000)
        val offer = watch.await()
        assertEquals(key.code, shown)
        assertEquals("Pixel Watch", name)
        assertEquals(group.encoded, offer?.group)
        assertEquals("SAPISID=x", offer?.cookie)
        assertEquals("Pixel 9", offer?.name)
    }

    @Test fun anotherWatchHearsNothing() = runBlocking {
        val hub = Hub()
        val key = WatchPairingKey.generate()
        val other = WatchPairingKey.generate()
        val watch = async { WatchPairing.receive(key, "Watch", {}, hub.transport(), 2_500) { true } }
        // Sealed for another watch: this one can't open it, and nobody answers.
        assertNull(WatchPairing.send(other.code, WatchOffer(group.encoded, null, "Phone"), hub.transport(), 2_000))
        assertNull(watch.await())
    }

    @Test fun whoeverHasTheCodeCantReadTheOffer() = runBlocking {
        val hub = Hub()
        val key = WatchPairingKey.generate()
        val watch = async { WatchPairing.receive(key, "Watch", {}, hub.transport(), 5_000) { true } }
        WatchPairing.send(key.code, WatchOffer(group.encoded, "SAPISID=secret", "Phone"), hub.transport(), 5_000)
        watch.await()
        // Someone who photographed the code and kept every event: the code is only a public
        // key, and the offer opens for the watch's private key alone.
        val seen = WatchCode.parse(key.code.link)!!
        val onlooker = WatchPairingKey.generate()
        val offers = hub.kept.mapNotNull { WatchPairing.readEnvelope(it.content) }.filter { it.phone != null }
        assertTrue(offers.isNotEmpty())
        for (o in offers) {
            assertFalse(String(o.sealed, Charsets.ISO_8859_1).contains("SAPISID"))
            onlooker.sharedWith(o.phone!!).forEach { k -> assertNull(runCatching { ShareCrypto.open(k, o.sealed, "watch/offer") }.getOrNull()) }
            // The code's own key turned into an AES key opens nothing either.
            assertNull(runCatching { ShareCrypto.open(seen.public.copyOf(32), o.sealed, "watch/offer") }.getOrNull())
        }
        assertFalse(hub.kept.any { "SAPISID" in it.content || group.encoded in it.content })
    }

    @Test fun aNoOnTheWatchUsesNothingAndThePhoneHearsNothing() = runBlocking {
        val hub = Hub()
        val key = WatchPairingKey.generate()
        var asked: WatchOffer? = null
        val watch = async { WatchPairing.receive(key, "Watch", {}, hub.transport(), 5_000) { asked = it; false } }
        assertNull(WatchPairing.send(key.code, WatchOffer(group.encoded, "SAPISID=x", "Someone"), hub.transport(), 2_500))
        assertNull(watch.await())
        assertEquals("Someone", asked?.name)
    }

    @Test fun thePhoneHearsNothingBeforeTheYes() = runBlocking {
        val hub = Hub()
        val key = WatchPairingKey.generate()
        val yes = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val watch = async { WatchPairing.receive(key, "Watch", {}, hub.transport(), 5_000) { yes.await() } }
        val phone = async { WatchPairing.send(key.code, WatchOffer(group.encoded, null, "Phone"), hub.transport(), 5_000) }
        kotlinx.coroutines.delay(1_500)
        assertTrue(phone.isActive)
        yes.complete(true)
        assertEquals("Watch", phone.await())
        assertEquals(group.encoded, watch.await()?.group)
    }

    @Test fun noAccountMeansNoCookie() = runBlocking {
        val hub = Hub()
        val key = WatchPairingKey.generate()
        val watch = async { WatchPairing.receive(key, "Watch", {}, hub.transport(), 5_000) { true } }
        WatchPairing.send(key.code, WatchOffer(group.encoded, null, "Phone"), hub.transport(), 5_000)
        assertNull(watch.await()?.cookie)
    }

    @Test fun theLinkCarriesThePublicKeyAndNothingElseParses() {
        val key = WatchPairingKey.generate()
        assertTrue(key.code.link.matches(Regex("opentune://watch/[A-Za-z0-9_-]{43}#[A-Za-z0-9_-]{87}")))
        assertEquals(key.code, WatchCode.parse(key.code.link))
        assertTrue(WatchCode.parse(key.code.link)!!.secret!!.contentEquals(key.code.secret))
        assertNull(WatchCode.parse(group.appLink))
        assertNull(WatchCode.parse("opentune://watch/#short"))
        // The right length, but not a point on the curve.
        assertNull(WatchCode.parse("opentune://watch/#" + "A".repeat(87)))
        assertNull(WatchCode.parse(null))
    }

    @Test fun aTvsCodeSaysItsATvAndCarriesItsRemoteInvite() {
        val code = WatchPairingKey.generate().code
        val tv = code.onTv("opentune://remote/#abc_DEF-123")
        assertTrue(tv.link.matches(Regex("opentune://tv/[A-Za-z0-9_-]{43}\\?remote=abc_DEF-123#[A-Za-z0-9_-]{87}")))
        val read = WatchCode.parse(tv.link)
        assertEquals(WatchCode.TV, read?.kind)
        assertEquals("opentune://remote/#abc_DEF-123", read?.remoteInvite)
        // The same key, so the same pairing: only how the phone words it differs.
        assertEquals(code, read)
        assertEquals(code.tag, read?.tag)
        assertEquals(tv.link.substringBefore('?') + "#" + tv.link.substringAfter('#'), code.onTv(null).link)
        // Read as a phone before the secret reads it: the key after '#', the invite after "?remote=".
        assertEquals(PairingCrypto.encode(code.public), tv.link.substringAfter('#'))
        assertEquals("abc_DEF-123", tv.link.substringBefore('#').substringAfter("?remote="))
        assertEquals(WatchCode.WATCH, WatchCode.parse(code.link)?.kind)
    }

    @Test fun onlyATvsCodeCarriesARemoteInviteAndOnlyASafeOne() {
        val key = WatchPairingKey.generate().code.link.substringAfter('#')
        assertNull(WatchCode.parse("opentune://watch/?remote=abc#$key")?.remoteInvite)
        assertNull(WatchCode.parse("opentune://tv/?remote=a b#$key")?.remoteInvite)
        assertNull(WatchCode.parse("opentune://tv/#short"))
        assertNull(WatchCode.parse("opentune://phone/#$key"))
    }

    @Test fun aTvGetsTheGroupTheSameWay() = runBlocking {
        val hub = Hub()
        val key = WatchPairingKey.generate()
        val tvCode = key.code.onTv("opentune://remote/#xyz")
        val tv = async { WatchPairing.receive(key, "Living room TV", {}, hub.transport(), 5_000) { true } }
        // The phone scanned the TV's link: parsed back, it seals for the same key.
        val name = WatchPairing.send(WatchCode.parse(tvCode.link)!!, WatchOffer(group.encoded, null, "Pixel 9"), hub.transport(), 5_000)
        assertEquals("Living room TV", name)
        assertEquals(group.encoded, tv.await()?.group)
    }

    @Test fun aPhoneThatPredatesTheSecretStillPairs() = runBlocking {
        val hub = Hub()
        val key = WatchPairingKey.generate()
        val watch = async { WatchPairing.receive(key, "Watch", {}, hub.transport(), 5_000) { true } }
        // The code as an older phone takes it: the key alone.
        val old = WatchCode.parse("opentune://watch/#" + key.code.link.substringAfter('#'))!!
        assertNull(old.secret)
        assertEquals("Watch", WatchPairing.send(old, WatchOffer(group.encoded, null, "Old phone"), hub.transport(), 5_000))
        assertEquals(group.encoded, watch.await()?.group)
    }

    @Test fun breakingTheKeyExchangeAloneOpensNothing() = runBlocking {
        val hub = Hub()
        val key = WatchPairingKey.generate()
        val watch = async { WatchPairing.receive(key, "Watch", {}, hub.transport(), 5_000) { true } }
        WatchPairing.send(key.code, WatchOffer(group.encoded, null, "Phone"), hub.transport(), 5_000)
        watch.await()
        val offer = hub.kept.mapNotNull { WatchPairing.readEnvelope(it.content) }.first { it.phone != null }
        val (mixed, ecdhOnly) = key.sharedWith(offer.phone!!)
        // What ECDH alone gives (all a recording plus a broken P-256 would) doesn't open it; with the code's secret it does.
        assertNull(runCatching { ShareCrypto.open(ecdhOnly, offer.sealed, "watch/offer") }.getOrNull())
        assertTrue(runCatching { ShareCrypto.open(mixed, offer.sealed, "watch/offer") }.isSuccess)
    }

    @Test fun itsTagIsNeverTheGroups() {
        assertTrue(WatchPairingKey.generate().code.tag != group.tag)
    }

    @Test fun anOfferWithoutAGroupIsRefused() {
        assertNull(WatchPairing.parseOffer("""{"t":"offer","v":2,"group":"nope","name":"x"}"""))
        assertNull(WatchPairing.parseOffer("""{"t":"ack","name":"x"}"""))
        // The first version's offers, sealed with the code itself, aren't taken any more.
        assertNull(WatchPairing.parseOffer("""{"t":"offer","v":1,"group":"${group.encoded}","name":"x"}"""))
        assertEquals(group.encoded, WatchPairing.parseOffer(WatchPairing.offerText(WatchOffer(group.encoded, null, "P")))?.group)
    }
}
