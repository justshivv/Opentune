package com.opentune.data.together

/**
 * Numbers modulo secp256k1's prime P = 2^256 - 2^32 - 977, for [Schnorr].
 *
 * A number is ten limbs in a LongArray, 26 bits each (22 in the last), lowest first. Products of
 * limbs then fit a Long with room to add ten of them up, and nothing is allocated on the way:
 * BigInteger made several objects for every step, thousands for each signature.
 *
 * Limbs may run over between steps. A number's *size* is how many times over: [mul], [sqr] and
 * [trim] give size 1, adding two numbers adds their sizes, and multiplying by k multiplies the
 * size by k. The sizes of two factors multiplied together may come to at most 25.
 */
internal object Secp256k1Field {
    private const val M = 0x3FFFFFFL
    private const val TOP = 0x3FFFFFL

    // 2^260 and 2^256 modulo P, as limbs.
    private const val R0 = 0x3D10L
    private const val R1 = 0x400L
    private const val FOLD0 = 0x3D1L
    private const val FOLD1 = 0x40L

    private val P = longArrayOf(0x3FFFC2F, 0x3FFFFBF, M, M, M, M, M, M, M, TOP)

    /** r = a·b; [r] may be either of them. */
    fun mul(r: LongArray, a: LongArray, b: LongArray) {
        val a0 = a[0]; val a1 = a[1]; val a2 = a[2]; val a3 = a[3]; val a4 = a[4]
        val a5 = a[5]; val a6 = a[6]; val a7 = a[7]; val a8 = a[8]; val a9 = a[9]
        val b0 = b[0]; val b1 = b[1]; val b2 = b[2]; val b3 = b[3]; val b4 = b[4]
        val b5 = b[5]; val b6 = b[6]; val b7 = b[7]; val b8 = b[8]; val b9 = b[9]
        // The upper half, limb by limb.
        var c = a1 * b9 + a2 * b8 + a3 * b7 + a4 * b6 + a5 * b5 + a6 * b4 + a7 * b3 + a8 * b2 + a9 * b1
        val h0 = c and M; c = c ushr 26
        c += a2 * b9 + a3 * b8 + a4 * b7 + a5 * b6 + a6 * b5 + a7 * b4 + a8 * b3 + a9 * b2
        val h1 = c and M; c = c ushr 26
        c += a3 * b9 + a4 * b8 + a5 * b7 + a6 * b6 + a7 * b5 + a8 * b4 + a9 * b3
        val h2 = c and M; c = c ushr 26
        c += a4 * b9 + a5 * b8 + a6 * b7 + a7 * b6 + a8 * b5 + a9 * b4
        val h3 = c and M; c = c ushr 26
        c += a5 * b9 + a6 * b8 + a7 * b7 + a8 * b6 + a9 * b5
        val h4 = c and M; c = c ushr 26
        c += a6 * b9 + a7 * b8 + a8 * b7 + a9 * b6
        val h5 = c and M; c = c ushr 26
        c += a7 * b9 + a8 * b8 + a9 * b7
        val h6 = c and M; c = c ushr 26
        c += a8 * b9 + a9 * b8
        val h7 = c and M; c = c ushr 26
        c += a9 * b9
        val h8 = c and M; c = c ushr 26
        val h9 = c
        // The lower half, with the upper one folded in.
        c = a0 * b0 + h0 * R0
        val t0 = c and M; c = c ushr 26
        c += a0 * b1 + a1 * b0 + h1 * R0 + h0 * R1
        val t1 = c and M; c = c ushr 26
        c += a0 * b2 + a1 * b1 + a2 * b0 + h2 * R0 + h1 * R1
        val t2 = c and M; c = c ushr 26
        c += a0 * b3 + a1 * b2 + a2 * b1 + a3 * b0 + h3 * R0 + h2 * R1
        val t3 = c and M; c = c ushr 26
        c += a0 * b4 + a1 * b3 + a2 * b2 + a3 * b1 + a4 * b0 + h4 * R0 + h3 * R1
        val t4 = c and M; c = c ushr 26
        c += a0 * b5 + a1 * b4 + a2 * b3 + a3 * b2 + a4 * b1 + a5 * b0 + h5 * R0 + h4 * R1
        val t5 = c and M; c = c ushr 26
        c += a0 * b6 + a1 * b5 + a2 * b4 + a3 * b3 + a4 * b2 + a5 * b1 + a6 * b0 + h6 * R0 + h5 * R1
        val t6 = c and M; c = c ushr 26
        c += a0 * b7 + a1 * b6 + a2 * b5 + a3 * b4 + a4 * b3 + a5 * b2 + a6 * b1 + a7 * b0 + h7 * R0 + h6 * R1
        val t7 = c and M; c = c ushr 26
        c += a0 * b8 + a1 * b7 + a2 * b6 + a3 * b5 + a4 * b4 + a5 * b3 + a6 * b2 + a7 * b1 + a8 * b0 + h8 * R0 + h7 * R1
        val t8 = c and M; c = c ushr 26
        c += a0 * b9 + a1 * b8 + a2 * b7 + a3 * b6 + a4 * b5 + a5 * b4 + a6 * b3 + a7 * b2 + a8 * b1 + a9 * b0 + h9 * R0 + h8 * R1
        val t9 = c and TOP; c = c ushr 22
        c += (h9 * R1) shl 4
        // What's past 256 bits, folded once more.
        var e = t0 + c * FOLD0; r[0] = e and M
        e = (e ushr 26) + t1 + c * FOLD1; r[1] = e and M
        e = (e ushr 26) + t2; r[2] = e and M
        e = (e ushr 26) + t3; r[3] = e and M
        r[4] = t4 + (e ushr 26)
        r[5] = t5; r[6] = t6; r[7] = t7; r[8] = t8; r[9] = t9
    }

    /** r = a²; [r] may be [a]. */
    fun sqr(r: LongArray, a: LongArray) {
        val a0 = a[0]; val a1 = a[1]; val a2 = a[2]; val a3 = a[3]; val a4 = a[4]
        val a5 = a[5]; val a6 = a[6]; val a7 = a[7]; val a8 = a[8]; val a9 = a[9]
        val d0 = a0 shl 1; val d1 = a1 shl 1; val d2 = a2 shl 1; val d3 = a3 shl 1; val d4 = a4 shl 1
        val d5 = a5 shl 1; val d6 = a6 shl 1; val d7 = a7 shl 1; val d8 = a8 shl 1
        // The upper half, limb by limb.
        var c = d1 * a9 + d2 * a8 + d3 * a7 + d4 * a6 + a5 * a5
        val h0 = c and M; c = c ushr 26
        c += d2 * a9 + d3 * a8 + d4 * a7 + d5 * a6
        val h1 = c and M; c = c ushr 26
        c += d3 * a9 + d4 * a8 + d5 * a7 + a6 * a6
        val h2 = c and M; c = c ushr 26
        c += d4 * a9 + d5 * a8 + d6 * a7
        val h3 = c and M; c = c ushr 26
        c += d5 * a9 + d6 * a8 + a7 * a7
        val h4 = c and M; c = c ushr 26
        c += d6 * a9 + d7 * a8
        val h5 = c and M; c = c ushr 26
        c += d7 * a9 + a8 * a8
        val h6 = c and M; c = c ushr 26
        c += d8 * a9
        val h7 = c and M; c = c ushr 26
        c += a9 * a9
        val h8 = c and M; c = c ushr 26
        val h9 = c
        // The lower half, with the upper one folded in.
        c = a0 * a0 + h0 * R0
        val t0 = c and M; c = c ushr 26
        c += d0 * a1 + h1 * R0 + h0 * R1
        val t1 = c and M; c = c ushr 26
        c += d0 * a2 + a1 * a1 + h2 * R0 + h1 * R1
        val t2 = c and M; c = c ushr 26
        c += d0 * a3 + d1 * a2 + h3 * R0 + h2 * R1
        val t3 = c and M; c = c ushr 26
        c += d0 * a4 + d1 * a3 + a2 * a2 + h4 * R0 + h3 * R1
        val t4 = c and M; c = c ushr 26
        c += d0 * a5 + d1 * a4 + d2 * a3 + h5 * R0 + h4 * R1
        val t5 = c and M; c = c ushr 26
        c += d0 * a6 + d1 * a5 + d2 * a4 + a3 * a3 + h6 * R0 + h5 * R1
        val t6 = c and M; c = c ushr 26
        c += d0 * a7 + d1 * a6 + d2 * a5 + d3 * a4 + h7 * R0 + h6 * R1
        val t7 = c and M; c = c ushr 26
        c += d0 * a8 + d1 * a7 + d2 * a6 + d3 * a5 + a4 * a4 + h8 * R0 + h7 * R1
        val t8 = c and M; c = c ushr 26
        c += d0 * a9 + d1 * a8 + d2 * a7 + d3 * a6 + d4 * a5 + h9 * R0 + h8 * R1
        val t9 = c and TOP; c = c ushr 22
        c += (h9 * R1) shl 4
        // What's past 256 bits, folded once more.
        var e = t0 + c * FOLD0; r[0] = e and M
        e = (e ushr 26) + t1 + c * FOLD1; r[1] = e and M
        e = (e ushr 26) + t2; r[2] = e and M
        e = (e ushr 26) + t3; r[3] = e and M
        r[4] = t4 + (e ushr 26)
        r[5] = t5; r[6] = t6; r[7] = t7; r[8] = t8; r[9] = t9
    }

    /** r = a^(2^times) */
    fun sqr(r: LongArray, a: LongArray, times: Int) {
        sqr(r, a)
        for (i in 1 until times) sqr(r, r)
    }

    /** r = a - b, where [b] is at most [size]; r's size is a's plus 2·(size + 1). */
    fun sub(r: LongArray, a: LongArray, b: LongArray, size: Int) {
        val k = 2L * (size + 1)
        for (i in 0 until 10) r[i] = a[i] + k * P[i] - b[i]
    }

    /** r = -a, where [a] is at most [size]. */
    fun negate(r: LongArray, a: LongArray, size: Int) {
        val k = 2L * (size + 1)
        for (i in 0 until 10) r[i] = k * P[i] - a[i]
    }

    fun scale(r: LongArray, by: Int) {
        for (i in 0 until 10) r[i] *= by.toLong()
    }

    /** Brings [r] back to size 1. */
    fun trim(r: LongArray) {
        val x = r[9] ushr 22
        r[9] = r[9] and TOP
        var c = r[0] + x * FOLD0; r[0] = c and M
        c = (c ushr 26) + r[1] + x * FOLD1; r[1] = c and M
        for (i in 2 until 9) { c = (c ushr 26) + r[i]; r[i] = c and M }
        r[9] += c ushr 26
    }

    /** Brings [r] to its one true form, from 0 to P - 1. */
    fun settle(r: LongArray) {
        trim(r)
        trim(r)
        // At least P when adding 2^256 - P carries past 256 bits.
        var c = (r[0] + FOLD0) ushr 26
        c = (c + r[1] + FOLD1) ushr 26
        for (i in 2 until 9) c = (c + r[i]) ushr 26
        if ((c + r[9]) ushr 22 == 0L) return
        c = r[0] + FOLD0; r[0] = c and M
        c = (c ushr 26) + r[1] + FOLD1; r[1] = c and M
        for (i in 2 until 9) { c = (c ushr 26) + r[i]; r[i] = c and M }
        r[9] = (r[9] + (c ushr 26)) and TOP
    }

    /** Whether [a] is zero modulo P; [spare] is written over. Only the first limb is nearly always looked at. */
    fun isZero(a: LongArray, spare: LongArray): Boolean {
        a.copyInto(spare)
        trim(spare)
        if (spare[0] != 0L && spare[0] != P[0]) return false
        settle(spare)
        return spare.all { it == 0L }
    }

    /** Whether a settled number is odd. */
    fun isOdd(a: LongArray): Boolean = a[0] and 1L != 0L

    /** Reads 32 bytes, highest first; false when they aren't below P. */
    fun read(r: LongArray, b: ByteArray, from: Int = 0): Boolean {
        r.fill(0)
        for (i in 0 until 32) {
            val v = b[from + 31 - i].toLong() and 0xFF
            val limb = i * 8 / 26
            val shift = i * 8 % 26
            r[limb] = r[limb] or ((v shl shift) and M)
            if (shift > 18 && limb < 9) r[limb + 1] = v ushr (26 - shift)
        }
        for (i in 9 downTo 0) if (r[i] != P[i]) return r[i] < P[i]
        return false
    }

    /** Writes a settled number as 32 bytes, highest first. */
    fun write(a: LongArray, b: ByteArray, from: Int = 0) {
        for (i in 0 until 32) {
            val limb = i * 8 / 26
            val shift = i * 8 % 26
            var v = a[limb] ushr shift
            if (shift > 18 && limb < 9) v = v or (a[limb + 1] shl (26 - shift))
            b[from + 31 - i] = v.toByte()
        }
    }

    /** r = 1/a, as a^(P - 2). */
    fun invert(r: LongArray, a: LongArray) {
        val x2 = LongArray(10); val x22 = LongArray(10); val t = LongArray(10)
        power223(t, a, x2, x22)
        sqr(t, t, 23); mul(t, t, x22)
        sqr(t, t, 5); mul(t, t, a)
        sqr(t, t, 3); mul(t, t, x2)
        sqr(t, t, 2); mul(r, t, a)
    }

    /** r = a^((P + 1) / 4): a's square root, when it has one. */
    fun root(r: LongArray, a: LongArray) {
        val x2 = LongArray(10); val x22 = LongArray(10); val t = LongArray(10)
        power223(t, a, x2, x22)
        sqr(t, t, 23); mul(t, t, x22)
        sqr(t, t, 6); mul(t, t, x2)
        sqr(r, t, 2)
    }

    /** t = a^(2^223 - 1), with a^(2^2 - 1) in [x2] and a^(2^22 - 1) in [x22]: what both powers above start with. */
    private fun power223(t: LongArray, a: LongArray, x2: LongArray, x22: LongArray) {
        val x3 = LongArray(10); val x = LongArray(10); val x44 = LongArray(10); val x88 = LongArray(10)
        sqr(x2, a); mul(x2, x2, a)
        sqr(x3, x2); mul(x3, x3, a)
        sqr(x, x3, 3); mul(x, x, x3)
        sqr(x, x, 3); mul(x, x, x3)
        sqr(x, x, 2); mul(x, x, x2)
        sqr(x22, x, 11); mul(x22, x22, x)
        sqr(x44, x22, 22); mul(x44, x44, x22)
        sqr(x88, x44, 44); mul(x88, x88, x44)
        sqr(t, x88, 88); mul(t, t, x88)
        sqr(t, t, 44); mul(t, t, x44)
        sqr(t, t, 3); mul(t, t, x3)
    }
}
