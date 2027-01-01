package com.opentune.data.together

import com.opentune.data.together.Secp256k1Field as F
import java.math.BigInteger
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Secp256k1FieldTest {
    private val p = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F", 16)
    private val top = BigInteger.TWO.pow(256)

    /** Any 256-bit number as limbs, P and over included. */
    private fun limbs(v: BigInteger) = LongArray(10) { v.shiftRight(26 * it).toLong() and if (it < 9) 0x3FFFFFF else 0x3FFFFF }

    private fun value(a: LongArray) = a.foldRight(BigInteger.ZERO) { limb, sum -> sum.shiftLeft(26) + BigInteger.valueOf(limb) }

    private fun settled(a: LongArray) = value(a.copyOf().also(F::settle))

    /** The ends of the range, numbers full of ones and zeros, and random ones. */
    private val numbers = (0L..3L).flatMap { listOf(BigInteger.valueOf(it), p - BigInteger.valueOf(it), p + BigInteger.valueOf(it), top - BigInteger.valueOf(it + 1)) } +
        (20..250 step 13).flatMap { listOf(BigInteger.TWO.pow(it), BigInteger.TWO.pow(it) - BigInteger.ONE, top - BigInteger.TWO.pow(it)) } +
        Random(5).let { r -> List(60) { BigInteger(256, r) } }

    @Test fun multipliesLikeBigInteger() {
        val r = LongArray(10)
        for (a in numbers) {
            for (b in numbers) { F.mul(r, limbs(a), limbs(b)); assertEquals((a * b).mod(p), settled(r)) }
            F.sqr(r, limbs(a)); assertEquals((a * a).mod(p), settled(r))
        }
    }

    /** The largest sizes the doc allows: 5 by 5, and 3 by 8. */
    @Test fun takesLimbsThatRunOver() {
        val full = LongArray(10) { if (it < 9) 0x3FFFFFF else 0x3FFFFF }
        val r = LongArray(10)
        for ((i, j) in listOf(5 to 5, 3 to 8)) {
            val a = LongArray(10) { full[it] * 2 * i }
            val b = LongArray(10) { full[it] * 2 * j }
            F.mul(r, a, b)
            assertEquals((value(a) * value(b)).mod(p), settled(r))
        }
        val a = LongArray(10) { full[it] * 10 }
        F.sqr(r, a)
        assertEquals((value(a) * value(a)).mod(p), settled(r))
    }

    @Test fun subtractsInvertsAndTakesRoots() {
        val r = LongArray(10)
        for (a in numbers) {
            val b = numbers[(numbers.indexOf(a) * 7 + 3) % numbers.size]
            F.sub(r, limbs(a), limbs(b), 1); assertEquals((a - b).mod(p), settled(r))
            F.negate(r, limbs(a), 1); assertEquals(a.negate().mod(p), settled(r))
            if (a.mod(p).signum() != 0) { F.invert(r, limbs(a)); assertEquals(a.modInverse(p), settled(r)) }
            F.root(r, limbs((a * a).mod(p)))
            assertTrue(settled(r) == a.mod(p) || settled(r) == a.negate().mod(p))
        }
    }

    @Test fun tellsZeroAndReadsAndWritesBytes() {
        val spare = LongArray(10)
        for (a in numbers) {
            assertEquals(a.mod(p).signum() == 0, F.isZero(limbs(a), spare))
            val bytes = a.toString(16).padStart(64, '0').let { h -> ByteArray(32) { h.substring(2 * it, 2 * it + 2).toInt(16).toByte() } }
            val r = LongArray(10)
            assertEquals(a < p, F.read(r, bytes))
            assertEquals(a, value(r))
            val back = ByteArray(32)
            F.write(r, back)
            assertEquals(a, BigInteger(1, back))
        }
        // A difference of equal numbers is a multiple of P, not plain zeros.
        F.sub(spare, limbs(p - BigInteger.ONE), limbs(p - BigInteger.ONE), 1)
        assertTrue(F.isZero(spare, LongArray(10)))
        assertFalse(F.isZero(limbs(BigInteger.ONE), LongArray(10)))
    }
}
