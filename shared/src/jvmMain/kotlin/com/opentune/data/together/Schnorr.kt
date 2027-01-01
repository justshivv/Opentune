package com.opentune.data.together

import com.opentune.data.together.Secp256k1Field as F
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * BIP-340 Schnorr signatures over secp256k1, which is what Nostr relays
 * check every event against. Written out here rather than pulled in as a
 * native library, so it adds nothing to the APK. Points are worked out on
 * [Secp256k1Field], which allocates nothing; BigInteger is left for the few
 * sums modulo the group's order.
 *
 * Signing only ever multiplies the fixed point G, so that is done from a
 * table of G's multiples built once ([gTable]), and the session's public key
 * is kept: a signature costs about 43 point additions and no doublings.
 */
object Schnorr {
    private val N = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16)
    private val GX = BigInteger("79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798", 16)
    private val GY = BigInteger("483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8", 16)
    private val random = SecureRandom()

    /** A point as x/z², y/z³, each of size 1 (z up to 2); [infinite] is the point at infinity, whatever they hold. */
    private class Point {
        val x = LongArray(10)
        val y = LongArray(10)
        val z = LongArray(10)
        var infinite = true

        fun set(o: Point) {
            o.x.copyInto(x); o.y.copyInto(y); o.z.copyInto(z)
            infinite = o.infinite
        }

        /** The point (x, y) itself. */
        fun set(ax: LongArray, ay: LongArray) {
            ax.copyInto(x); ay.copyInto(y)
            z.fill(0); z[0] = 1
            infinite = false
        }
    }

    /** Point arithmetic, with the numbers on the way kept in one place. Not for two threads at once. */
    private class Calculator {
        private val a = LongArray(10); private val b = LongArray(10); private val c = LongArray(10)
        private val d = LongArray(10); private val e = LongArray(10); private val f = LongArray(10)
        private val t = LongArray(10)
        private val tx = LongArray(10); private val ty = LongArray(10)

        fun double(p: Point) {
            // No point of this curve has y = 0.
            if (p.infinite) return
            val yy = a; val s = b; val m = c
            F.sqr(yy, p.y)
            F.mul(s, p.x, yy); F.scale(s, 4)
            F.sqr(m, p.x); F.scale(m, 3)
            F.mul(p.z, p.y, p.z); F.scale(p.z, 2)
            F.sqr(t, m)
            s.copyInto(p.x); F.scale(p.x, 2)
            F.sub(p.x, t, p.x, 8); F.trim(p.x)
            F.sub(s, s, p.x, 1)
            F.mul(s, m, s)
            F.sqr(yy, yy); F.scale(yy, 8)
            F.sub(p.y, s, yy, 8); F.trim(p.y)
        }

        /** p += (x, y), a point with z = 1 and both of size 1. */
        fun add(p: Point, x: LongArray, y: LongArray) {
            if (p.infinite) { p.set(x, y); return }
            val zz = a; val u = b; val s = c
            F.sqr(zz, p.z)
            F.mul(u, x, zz)
            F.mul(s, y, p.z); F.mul(s, s, zz)
            join(p, u, s)
        }

        /** p += q, or p -= q when [minus]. */
        fun add(p: Point, q: Point, minus: Boolean = false) {
            if (q.infinite) return
            if (p.infinite) {
                p.set(q)
                if (minus) { F.negate(p.y, p.y, 1); F.trim(p.y) }
                return
            }
            val zz = a; val u = b; val s = c; val qq = d
            F.sqr(zz, p.z); F.sqr(qq, q.z)
            F.mul(u, q.x, zz)
            F.mul(s, q.y, p.z); F.mul(s, s, zz)
            if (minus) { F.negate(s, s, 1); F.trim(s) }
            F.mul(p.x, p.x, qq)
            F.mul(p.y, p.y, q.z); F.mul(p.y, p.y, qq)
            F.mul(p.z, p.z, q.z)
            join(p, u, s)
        }

        /** The rest of an addition, once the other point's x and y are in [h] and [r] on p's scale. */
        private fun join(p: Point, h: LongArray, r: LongArray) {
            F.sub(h, h, p.x, 1)
            F.sub(r, r, p.y, 1)
            if (F.isZero(h, t)) {
                // The same point, or its opposite.
                if (F.isZero(r, t)) double(p) else p.infinite = true
                return
            }
            val hh = d; val hhh = e; val v = f
            F.sqr(hh, h)
            F.mul(hhh, h, hh)
            F.mul(v, p.x, hh)
            F.mul(p.z, p.z, h)
            F.mul(t, p.y, hhh)
            F.sqr(p.x, r)
            for (i in 0 until 10) hhh[i] += v[i] shl 1
            F.sub(p.x, p.x, hhh, 3); F.trim(p.x)
            F.sub(v, v, p.x, 1)
            F.mul(v, r, v)
            F.sub(p.y, v, t, 1); F.trim(p.y)
        }

        /** p += k·G from the table: one addition for each six bits of [k], no doublings. */
        fun addTimesG(p: Point, k: ByteArray) {
            val table = gTable
            var carry = 0
            for (row in 0 until ROWS) {
                // Digits from -31 to 32: a minus one takes the opposite point.
                var digit = bits(k, row * DIGIT, DIGIT) + carry
                carry = 0
                if (digit > HALF) { digit -= 2 * HALF; carry = 1 }
                if (digit == 0) continue
                val at = (row * HALF + Math.abs(digit) - 1) * 20
                for (i in 0 until 10) { tx[i] = table[at + i].toLong(); ty[i] = table[at + 10 + i].toLong() }
                if (digit < 0) { F.negate(ty, ty, 1); F.trim(ty) }
                add(p, tx, ty)
            }
        }

        /** k·q: 256 doublings, and about 43 additions of a small odd multiple of [q]. */
        fun times(q: Point, k: ByteArray): Point {
            val twice = Point().also { it.set(q); double(it) }
            val odd = Array(8) { Point() }
            odd[0].set(q)
            for (i in 1 until 8) { odd[i].set(odd[i - 1]); add(odd[i], twice) }
            // k in odd digits from -15 to 15, at least five places apart.
            val digits = IntArray(257)
            var at = 0
            var carry = 0
            while (at < 256) {
                if (bits(k, at, 1) == carry) { at++; continue }
                val n = minOf(5, 256 - at)
                val digit = bits(k, at, n) + carry
                carry = (digit shr 4) and 1
                digits[at] = digit - (carry shl 5)
                at += n
            }
            digits[256] = carry
            val p = Point()
            for (i in 256 downTo 0) {
                double(p)
                val digit = digits[i]
                if (digit != 0) add(p, odd[Math.abs(digit) shr 1], minus = digit < 0)
            }
            return p
        }
    }

    private const val DIGIT = 6
    private const val HALF = 32
    private const val ROWS = 43

    /** j·64^i·G for i in 0..42 and j in 1..32, ten limbs of x and ten of y each. */
    private val gTable: IntArray by lazy {
        val calc = Calculator()
        val p = Point()
        val x = LongArray(10); val y = LongArray(10)
        F.read(x, bytes32(GX)); F.read(y, bytes32(GY))
        p.set(x, y)
        val bases = Array(ROWS) { i ->
            if (i > 0) repeat(DIGIT) { calc.double(p) }
            Point().also { it.set(p) }
        }
        flatten(bases)
        val all = Array(ROWS * HALF) { Point() }
        for (i in 0 until ROWS) {
            val q = Point()
            for (j in 0 until HALF) { calc.add(q, bases[i].x, bases[i].y); all[i * HALF + j].set(q) }
        }
        flatten(all)
        IntArray(all.size * 20) { i -> all[i / 20].let { if (i % 20 < 10) it.x[i % 20] else it.y[i % 20 - 10] }.toInt() }
    }

    /** Brings every one of [points] to z = 1, with one inversion for them all. */
    private fun flatten(points: Array<Point>) {
        val products = Array(points.size) { LongArray(10) }
        points[0].z.copyInto(products[0])
        for (i in 1 until points.size) F.mul(products[i], products[i - 1], points[i].z)
        val inverse = LongArray(10)
        val zi = LongArray(10)
        F.invert(inverse, products.last())
        for (i in points.indices.reversed()) {
            val p = points[i]
            if (i > 0) { F.mul(zi, inverse, products[i - 1]); F.mul(inverse, inverse, p.z) } else inverse.copyInto(zi)
            flatten(p, zi)
        }
    }

    /** Brings [p] to z = 1, given 1/z; its x and y come out settled. */
    private fun flatten(p: Point, zi: LongArray) {
        val zz = LongArray(10)
        F.sqr(zz, zi)
        F.mul(p.x, p.x, zz)
        F.mul(p.y, p.y, zz); F.mul(p.y, p.y, zi)
        F.settle(p.x); F.settle(p.y)
        p.z.fill(0); p.z[0] = 1
    }

    private fun flatten(p: Point): Point {
        val zi = LongArray(10)
        F.invert(zi, p.z)
        flatten(p, zi)
        return p
    }

    /** [count] bits (up to 8) of the 32 bytes [b], from bit [at] up. */
    private fun bits(b: ByteArray, at: Int, count: Int): Int {
        val i = 31 - (at shr 3)
        val low = b[i].toInt() and 0xFF
        val high = if (i > 0) b[i - 1].toInt() and 0xFF else 0
        return (((high shl 8) or low) shr (at and 7)) and ((1 shl count) - 1)
    }

    /** Builds the table ahead of time, so a room's first message isn't the slow one. */
    fun warmUp() {
        gTable.size
    }

    /** A private key with what signing needs of it: [d] is the key or its opposite, whichever has an even y. */
    private class Key(val private: ByteArray, val d: BigInteger, val public: ByteArray)

    // The last key used; a session signs everything with one key.
    @Volatile private var lastKey: Key? = null

    private fun key(private: ByteArray): Key {
        lastKey?.let { if (it.private.contentEquals(private)) return it }
        val d = int(private)
        require(private.size == 32 && inRange(d)) { "bad key" }
        val p = Point()
        Calculator().addTimesG(p, private)
        flatten(p)
        return Key(private.copyOf(), if (F.isOdd(p.y)) N.subtract(d) else d, xOf(p)).also { lastKey = it }
    }

    private fun inRange(d: BigInteger) = d.signum() > 0 && d < N

    private fun xOf(p: Point) = ByteArray(32).also { F.write(p.x, it) }

    /** The point with the x [b] and an even y; null when there's none. */
    private fun liftX(b: ByteArray): Point? {
        val x = LongArray(10); val y = LongArray(10)
        val c = LongArray(10); val t = LongArray(10)
        if (!F.read(x, b)) return null
        F.sqr(c, x); F.mul(c, c, x); c[0] += 7
        F.root(y, c)
        F.sqr(t, y); F.sub(t, t, c, 2)
        if (!F.isZero(t, LongArray(10))) return null
        F.settle(y)
        if (F.isOdd(y)) { F.negate(y, y, 1); F.settle(y) }
        return Point().also { it.set(x, y) }
    }

    private fun bytes32(v: BigInteger): ByteArray {
        val raw = v.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32 - raw.size) + raw
        }
    }

    private fun int(b: ByteArray) = BigInteger(1, b)

    private fun taggedHash(tag: String, vararg parts: ByteArray): ByteArray {
        val t = MessageDigest.getInstance("SHA-256").digest(tag.toByteArray())
        val md = MessageDigest.getInstance("SHA-256")
        md.update(t); md.update(t)
        parts.forEach(md::update)
        return md.digest()
    }

    /** A new private key: 32 random bytes in range. */
    fun newPrivateKey(): ByteArray {
        while (true) {
            val b = ByteArray(32).also(random::nextBytes)
            if (inRange(int(b))) return b
        }
    }

    /** The x-only public key for [privateKey]. */
    fun publicKey(privateKey: ByteArray): ByteArray = key(privateKey).public.copyOf()

    /** Signs the 32-byte [message]; [aux] is fresh randomness, fixed only in tests. */
    fun sign(message: ByteArray, privateKey: ByteArray, aux: ByteArray = ByteArray(32).also(random::nextBytes)): ByteArray {
        require(message.size == 32 && aux.size == 32)
        val key = key(privateKey)
        val t = bytes32(key.d.xor(int(taggedHash("BIP0340/aux", aux))))
        val k0 = int(taggedHash("BIP0340/nonce", t, key.public, message)).mod(N)
        require(k0.signum() != 0)
        val r = Point()
        Calculator().addTimesG(r, bytes32(k0))
        flatten(r)
        val k = if (F.isOdd(r.y)) N.subtract(k0) else k0
        val rx = xOf(r)
        val e = int(taggedHash("BIP0340/challenge", rx, key.public, message)).mod(N)
        return rx + bytes32(k.add(e.multiply(key.d)).mod(N))
    }

    /**
     * The x coordinate of [privateKey] times the point whose x is [publicKey]
     * (ECDH on secp256k1). Both sides of a pair get the same 32 bytes, whichever
     * y each key's point really has: the two choices differ only in sign.
     */
    fun sharedSecret(privateKey: ByteArray, publicKey: ByteArray): ByteArray? {
        if (publicKey.size != 32 || privateKey.size != 32 || !inRange(int(privateKey))) return null
        val q = liftX(publicKey) ?: return null
        return xOf(flatten(Calculator().times(q, privateKey)))
    }

    fun verify(message: ByteArray, publicKey: ByteArray, signature: ByteArray): Boolean {
        if (message.size != 32 || publicKey.size != 32 || signature.size != 64) return false
        val q = liftX(publicKey) ?: return false
        val r = signature.copyOfRange(0, 32)
        val s = signature.copyOfRange(32, 64)
        if (!F.read(LongArray(10), r) || int(s) >= N) return false
        val e = int(taggedHash("BIP0340/challenge", r, publicKey, message)).mod(N)
        // s·G - e·P is the signature's point when it's good.
        val calc = Calculator()
        val sum = calc.times(q, bytes32(N.subtract(e).mod(N)))
        calc.addTimesG(sum, s)
        if (sum.infinite) return false
        flatten(sum)
        return !F.isOdd(sum.y) && xOf(sum).contentEquals(r)
    }
}
