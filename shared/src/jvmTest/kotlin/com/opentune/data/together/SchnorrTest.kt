package com.opentune.data.together

import java.math.BigInteger
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SchnorrTest {
    @Test fun matchesTheOfficialVectors() {
        VECTORS.forEachIndexed { i, v ->
            if (v.secret.isNotEmpty()) {
                assertArrayEquals("public key $i", v.public.bytes(), Schnorr.publicKey(v.secret.bytes()))
                assertArrayEquals("signature $i", v.signature.bytes(), Schnorr.sign(v.message.bytes(), v.secret.bytes(), v.aux.bytes()))
            }
            assertEquals("verifying $i", v.good, Schnorr.verify(v.message.bytes(), v.public.bytes(), v.signature.bytes()))
        }
    }

    @Test fun refusesKeysOutOfRange() {
        val other = Schnorr.publicKey(bytes(BigInteger.TEN))
        for (k in listOf(BigInteger.ZERO, N, N + BigInteger.ONE, TOP)) {
            assertThrows(IllegalArgumentException::class.java) { Schnorr.sign(ByteArray(32), bytes(k), ByteArray(32)) }
            assertThrows(IllegalArgumentException::class.java) { Schnorr.publicKey(bytes(k)) }
            assertNull(Schnorr.sharedSecret(bytes(k), other))
        }
    }

    @Test fun refusesPointsThatArent() {
        val key = bytes(BigInteger.TEN)
        // Off the curve, the field's size, past it, and the wrong length.
        assertNull(Schnorr.sharedSecret(key, VECTORS[5].public.bytes()))
        assertNull(Schnorr.sharedSecret(key, bytes(P)))
        assertNull(Schnorr.sharedSecret(key, VECTORS[14].public.bytes()))
        assertNull(Schnorr.sharedSecret(key, ByteArray(31)))
        assertFalse(Schnorr.verify(ByteArray(32), ByteArray(31), ByteArray(64)))
        assertFalse(Schnorr.verify(ByteArray(32), ByteArray(32), ByteArray(63)))
    }

    /** Against the schoolbook way of doing it, for the keys most likely to trip a table or a carry. */
    @Test fun agreesWithPlainArithmetic() {
        val r = Random(7)
        val two = BigInteger.TWO
        val keys = (1L..70L).map(BigInteger::valueOf) +
            (1L..70L).map { N - BigInteger.valueOf(it) } +
            (6..255 step 3).flatMap { listOf(two.pow(it) - BigInteger.ONE, two.pow(it), two.pow(it) + BigInteger.ONE) }.filter { it < N } +
            List(60) { BigInteger(256, r).mod(N - BigInteger.ONE) + BigInteger.ONE }
        val q = times(G, BigInteger(250, r))
        for (k in keys) {
            assertEquals("public key of $k", times(G, k)!!.first, BigInteger(1, Schnorr.publicKey(bytes(k))))
            assertEquals("shared secret of $k", times(q!!, k)!!.first, BigInteger(1, Schnorr.sharedSecret(bytes(k), bytes(q.first))!!))
        }
    }

    @Test fun everySignatureVerifiesAndNoOtherDoes() {
        val r = Random(3)
        fun some() = ByteArray(32).also(r::nextBytes)
        repeat(60) {
            val key = bytes(BigInteger(1, some()).mod(N - BigInteger.ONE) + BigInteger.ONE)
            val message = some()
            val public = Schnorr.publicKey(key)
            val signature = Schnorr.sign(message, key, some())
            assertTrue(Schnorr.verify(message, public, signature))
            val bit = r.nextInt(512)
            signature[bit / 8] = (signature[bit / 8].toInt() xor (1 shl (bit % 8))).toByte()
            assertFalse(Schnorr.verify(message, public, signature))
        }
    }

    @Test fun signsFromSeveralThreadsAtOnce() {
        val keys = List(8) { bytes(BigInteger.valueOf(1000L + it)) }
        val want = keys.map { Schnorr.sign(ByteArray(32), it, ByteArray(32)).toList() }
        val wrong = java.util.concurrent.atomic.AtomicInteger()
        keys.indices.map { i ->
            Thread { repeat(50) { if (Schnorr.sign(ByteArray(32), keys[(i + it) % 8], ByteArray(32)).toList() != want[(i + it) % 8]) wrong.incrementAndGet() } }.also { it.start() }
        }.forEach { it.join() }
        assertEquals(0, wrong.get())
    }

    private class Vector(val secret: String, val public: String, val aux: String, val message: String, val signature: String, val good: Boolean)

    private companion object {
        val P = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F", 16)
        val N = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16)
        val TOP = BigInteger.TWO.pow(256) - BigInteger.ONE
        val G = BigInteger("79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798", 16) to
            BigInteger("483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8", 16)

        fun String.bytes() = ByteArray(length / 2) { substring(2 * it, 2 * it + 2).toInt(16).toByte() }
        fun bytes(v: BigInteger) = v.toString(16).padStart(64, '0').bytes()

        /** Two points added as on paper; null is the point at infinity. */
        fun plus(a: Pair<BigInteger, BigInteger>?, b: Pair<BigInteger, BigInteger>?): Pair<BigInteger, BigInteger>? {
            if (a == null) return b
            if (b == null) return a
            if (a.first == b.first && (a.second + b.second).mod(P).signum() == 0) return null
            val slope = if (a == b) BigInteger.valueOf(3) * a.first * a.first * (a.second + a.second).modInverse(P)
            else (b.second - a.second) * (b.first - a.first).mod(P).modInverse(P)
            val x = (slope * slope - a.first - b.first).mod(P)
            return x to (slope * (a.first - x) - a.second).mod(P)
        }

        fun times(p: Pair<BigInteger, BigInteger>, k: BigInteger): Pair<BigInteger, BigInteger>? {
            var r: Pair<BigInteger, BigInteger>? = null
            for (i in k.bitLength() - 1 downTo 0) { r = plus(r, r); if (k.testBit(i)) r = plus(r, p) }
            return r
        }

        // The official BIP-340 test vectors for 32-byte messages:
        // secret key, public key, randomness, message, signature, whether it's good.
        // https://github.com/bitcoin/bips/blob/master/bip-0340/test-vectors.csv
        val VECTORS = listOf(
            // 0: signed
            Vector(
                "0000000000000000000000000000000000000000000000000000000000000003",
                "f9308a019258c31049344f85f89d5229b531c845836f99b08601f113bce036f9",
                "0000000000000000000000000000000000000000000000000000000000000000",
                "0000000000000000000000000000000000000000000000000000000000000000",
                "e907831f80848d1069a5371b402410364bdf1c5f8307b0084c55f1ce2dca821525f66a4a85ea8b71e482a74f382d2ce5ebeee8fdb2172f477df4900d310536c0",
                true,
            ),
            // 1: signed
            Vector(
                "b7e151628aed2a6abf7158809cf4f3c762e7160f38b4da56a784d9045190cfef",
                "dff1d77f2a671c5f36183726db2341be58feae1da2deced843240f7b502ba659",
                "0000000000000000000000000000000000000000000000000000000000000001",
                "243f6a8885a308d313198a2e03707344a4093822299f31d0082efa98ec4e6c89",
                "6896bd60eeae296db48a229ff71dfe071bde413e6d43f917dc8dcf8c78de33418906d11ac976abccb20b091292bff4ea897efcb639ea871cfa95f6de339e4b0a",
                true,
            ),
            // 2: signed
            Vector(
                "c90fdaa22168c234c4c6628b80dc1cd129024e088a67cc74020bbea63b14e5c9",
                "dd308afec5777e13121fa72b9cc1b7cc0139715309b086c960e18fd969774eb8",
                "c87aa53824b4d7ae2eb035a2b5bbbccc080e76cdc6d1692c4b0b62d798e6d906",
                "7e2d58d8b3bcdf1abadec7829054f90dda9805aab56c77333024b9d0a508b75c",
                "5831aaeed7b44bb74e5eab94ba9d4294c49bcf2a60728d8b4c200f50dd313c1bab745879a5ad954a72c45a91c3a51d3c7adea98d82f8481e0e1e03674a6f3fb7",
                true,
            ),
            // 3: test fails if msg is reduced modulo p or n
            Vector(
                "0b432b2677937381aef05bb02a66ecd012773062cf3fa2549e44f58ed2401710",
                "25d1dff95105f5253c4022f628a996ad3a0d95fbf21d468a1b33f8c160d8f517",
                "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
                "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
                "7eb0509757e246f19449885651611cb965ecc1a187dd51b64fda1edc9637d5ec97582b9cb13db3933705b32ba982af5af25fd78881ebb32771fc5922efc66ea3",
                true,
            ),
            // 4: signed
            Vector(
                "",
                "d69c3509bb99e412e68b0fe8544e72837dfa30746d8be2aa65975f29d22dc7b9",
                "",
                "4df3c3f68fcc83b27e9d42c90431a72499f17875c81a599b566c9889b9696703",
                "00000000000000000000003b78ce563f89a0ed9414f5aa28ad0d96d6795f9c6376afb1548af603b3eb45c9f8207dee1060cb71c04e80f593060b07d28308d7f4",
                true,
            ),
            // 5: public key not on the curve
            Vector(
                "",
                "eefdea4cdb677750a420fee807eacf21eb9898ae79b9768766e4faa04a2d4a34",
                "",
                "243f6a8885a308d313198a2e03707344a4093822299f31d0082efa98ec4e6c89",
                "6cff5c3ba86c69ea4b7376f31a9bcb4f74c1976089b2d9963da2e5543e17776969e89b4c5564d00349106b8497785dd7d1d713a8ae82b32fa79d5f7fc407d39b",
                false,
            ),
            // 6: has_even_y(R) is false
            Vector(
                "",
                "dff1d77f2a671c5f36183726db2341be58feae1da2deced843240f7b502ba659",
                "",
                "243f6a8885a308d313198a2e03707344a4093822299f31d0082efa98ec4e6c89",
                "fff97bd5755eeea420453a14355235d382f6472f8568a18b2f057a14602975563cc27944640ac607cd107ae10923d9ef7a73c643e166be5ebeafa34b1ac553e2",
                false,
            ),
            // 7: negated message
            Vector(
                "",
                "dff1d77f2a671c5f36183726db2341be58feae1da2deced843240f7b502ba659",
                "",
                "243f6a8885a308d313198a2e03707344a4093822299f31d0082efa98ec4e6c89",
                "1fa62e331edbc21c394792d2ab1100a7b432b013df3f6ff4f99fcb33e0e1515f28890b3edb6e7189b630448b515ce4f8622a954cfe545735aaea5134fccdb2bd",
                false,
            ),
            // 8: negated s value
            Vector(
                "",
                "dff1d77f2a671c5f36183726db2341be58feae1da2deced843240f7b502ba659",
                "",
                "243f6a8885a308d313198a2e03707344a4093822299f31d0082efa98ec4e6c89",
                "6cff5c3ba86c69ea4b7376f31a9bcb4f74c1976089b2d9963da2e5543e177769961764b3aa9b2ffcb6ef947b6887a226e8d7c93e00c5ed0c1834ff0d0c2e6da6",
                false,
            ),
            // 9: sG - eP is infinite
            Vector(
                "",
                "dff1d77f2a671c5f36183726db2341be58feae1da2deced843240f7b502ba659",
                "",
                "243f6a8885a308d313198a2e03707344a4093822299f31d0082efa98ec4e6c89",
                "0000000000000000000000000000000000000000000000000000000000000000123dda8328af9c23a94c1feecfd123ba4fb73476f0d594dcb65c6425bd186051",
                false,
            ),
            // 10: sG - eP is infinite
            Vector(
                "",
                "dff1d77f2a671c5f36183726db2341be58feae1da2deced843240f7b502ba659",
                "",
                "243f6a8885a308d313198a2e03707344a4093822299f31d0082efa98ec4e6c89",
                "00000000000000000000000000000000000000000000000000000000000000017615fbaf5ae28864013c099742deadb4dba87f11ac6754f93780d5a1837cf197",
                false,
            ),
            // 11: sig[0:32] is not an X coordinate on the curve
            Vector(
                "",
                "dff1d77f2a671c5f36183726db2341be58feae1da2deced843240f7b502ba659",
                "",
                "243f6a8885a308d313198a2e03707344a4093822299f31d0082efa98ec4e6c89",
                "4a298dacae57395a15d0795ddbfd1dcb564da82b0f269bc70a74f8220429ba1d69e89b4c5564d00349106b8497785dd7d1d713a8ae82b32fa79d5f7fc407d39b",
                false,
            ),
            // 12: sig[0:32] is equal to field size
            Vector(
                "",
                "dff1d77f2a671c5f36183726db2341be58feae1da2deced843240f7b502ba659",
                "",
                "243f6a8885a308d313198a2e03707344a4093822299f31d0082efa98ec4e6c89",
                "fffffffffffffffffffffffffffffffffffffffffffffffffffffffefffffc2f69e89b4c5564d00349106b8497785dd7d1d713a8ae82b32fa79d5f7fc407d39b",
                false,
            ),
            // 13: sig[32:64] is equal to curve order
            Vector(
                "",
                "dff1d77f2a671c5f36183726db2341be58feae1da2deced843240f7b502ba659",
                "",
                "243f6a8885a308d313198a2e03707344a4093822299f31d0082efa98ec4e6c89",
                "6cff5c3ba86c69ea4b7376f31a9bcb4f74c1976089b2d9963da2e5543e177769fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141",
                false,
            ),
            // 14: public key is not a valid X coordinate because it exceeds the field size
            Vector(
                "",
                "fffffffffffffffffffffffffffffffffffffffffffffffffffffffefffffc30",
                "",
                "243f6a8885a308d313198a2e03707344a4093822299f31d0082efa98ec4e6c89",
                "6cff5c3ba86c69ea4b7376f31a9bcb4f74c1976089b2d9963da2e5543e17776969e89b4c5564d00349106b8497785dd7d1d713a8ae82b32fa79d5f7fc407d39b",
                false,
            ),
        )
    }
}
