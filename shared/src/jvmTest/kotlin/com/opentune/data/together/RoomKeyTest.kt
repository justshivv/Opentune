package com.opentune.data.together

import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RoomKeyTest {
    private val tag = RoomCode.generate().tag

    @Test fun aWrappedKeyOpensOnlyForItsGuest() {
        val host = Schnorr.newPrivateKey()
        val guest = Schnorr.newPrivateKey()
        val stranger = Schnorr.newPrivateKey()
        val key = RoomKey.random(tag)
        val wrapped = key.wrapFor(host, Schnorr.publicKey(guest))!!.key
        val opened = RoomKey.unwrap(wrapped, guest, Schnorr.publicKey(host), tag)!!
        assertArrayEquals(key.bytes, opened.bytes)
        // Same message, both keys.
        assertEquals("hello", opened.open(key.seal("hello")))
        // Someone else can't open it, even knowing both public keys.
        assertNull(RoomKey.unwrap(wrapped, stranger, Schnorr.publicKey(host), tag))
    }

    @Test fun bothSidesAgreeOnTheSharedSecret() {
        repeat(10) {
            val a = Schnorr.newPrivateKey()
            val b = Schnorr.newPrivateKey()
            assertArrayEquals(Schnorr.sharedSecret(a, Schnorr.publicKey(b)), Schnorr.sharedSecret(b, Schnorr.publicKey(a)))
        }
    }

    @Test fun withMlKemTheGuestNeedsBothKeys() {
        val host = Schnorr.newPrivateKey()
        val guest = Schnorr.newPrivateKey()
        val kem = AdmitKem.generate()
        val key = RoomKey.random(tag)
        val wrapped = key.wrapFor(host, Schnorr.publicKey(guest), kem.public)!!
        assertNotNull(wrapped.ciphertext)
        val opened = RoomKey.unwrap(wrapped.key, guest, Schnorr.publicKey(host), tag, wrapped.ciphertext, kem)!!
        assertArrayEquals(key.bytes, opened.bytes)
        // The ECDH half alone, or another ML-KEM key, opens nothing.
        assertNull(RoomKey.unwrap(wrapped.key, guest, Schnorr.publicKey(host), tag))
        assertNull(RoomKey.unwrap(wrapped.key, guest, Schnorr.publicKey(host), tag, wrapped.ciphertext, AdmitKem.generate()))
        assertNull(RoomKey.unwrap(wrapped.key, Schnorr.newPrivateKey(), Schnorr.publicKey(host), tag, wrapped.ciphertext, kem))
    }

    @Test fun aGuestWithoutMlKemIsStillLetIn() {
        val host = Schnorr.newPrivateKey()
        val guest = Schnorr.newPrivateKey()
        val key = RoomKey.random(tag)
        val wrapped = key.wrapFor(host, Schnorr.publicKey(guest), null)!!
        assertNull(wrapped.ciphertext)
        // A guest that sent a key still opens a seal from a host that predates ML-KEM.
        assertArrayEquals(key.bytes, RoomKey.unwrap(wrapped.key, guest, Schnorr.publicKey(host), tag, null, AdmitKem.generate())!!.bytes)
    }

    @Test fun opensWhatTheWebPlayerSealed() {
        val v = kotlinx.serialization.json.Json.parseToJsonElement(javaClass.getResource("/together/webAdmit.json")!!.readText()) as kotlinx.serialization.json.JsonObject
        fun text(k: String) = (v[k] as kotlinx.serialization.json.JsonPrimitive).content
        fun bytes(k: String) = Base64.getDecoder().decode(text(k))
        val kem = AdmitKem.fromSeed(bytes("seed"))
        // The same FIPS 203 key from the same seed.
        assertEquals(text("kemPublicSha256"), MessageDigest.getInstance("SHA-256").digest(kem.public).joinToString("") { "%02x".format(it) })
        val opened = RoomKey.unwrap(text("key"), bytes("guest"), Schnorr.publicKey(bytes("host")), text("tag"), text("ct"), kem)!!
        assertEquals("in the room", opened.open(text("sealed")))
    }
}
