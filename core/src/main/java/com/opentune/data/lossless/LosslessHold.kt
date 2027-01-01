package com.opentune.data.lossless

/**
 * Lossless held back because the connection couldn't keep up with it. A song dropped to normal
 * quality used to say nothing about the next, which started on its FLAC and stopped in turn.
 * One slow file may only have had a slow server: that's over as soon as the songs after it have come
 * in fast [QUICK_TIMES] times. A second within [AGAIN_MS] says it's the connection, and then it
 * ends once what the songs are fetched at has been fast for [STEADY_MS]. Either ends on going from
 * mobile data to Wi-Fi or back, or [STALE_MS] after anything last came in slowly: that may
 * have been another Wi-Fi, which can't be told from this one. No speed is measured by itself: only the songs' own downloads count.
 */
internal class LosslessHold(private val clock: () -> Long) {
    private var held = false
    private var heldOnMobile = false
    private var fastSince: Long? = null
    private var slowAt = 0L
    private var needKbps = FAST_KBPS
    private var begunAt: Long? = null
    private var again = false
    private var fastTimes = 0

    /** [kbps] is what the file it couldn't keep up with takes, where known. */
    @Synchronized fun begin(onMobile: Boolean, kbps: Int? = null) {
        again = onMobile == heldOnMobile && begunAt?.let { clock() - it < AGAIN_MS } == true
        begunAt = clock()
        fastTimes = 0
        held = true
        heldOnMobile = onMobile
        needKbps = ((kbps ?: 0) * 3L / 2).coerceIn(FAST_KBPS, FASTEST_KBPS)
        fastSince = null
        slowAt = clock()
    }

    @Synchronized fun end() { held = false }

    @Synchronized fun holds(onMobileData: () -> Boolean): Boolean {
        if (held && (clock() - slowAt >= STALE_MS || onMobileData() != heldOnMobile)) held = false
        return held
    }

    /** Part of a song came in: [bytes] over [ms]. */
    @Synchronized fun fetched(bytes: Long, ms: Long) {
        // A few kilobytes are mostly waiting for an answer, however fast the connection.
        if (!held || ms <= 0 || (bytes < ENOUGH_BYTES && ms < ENOUGH_MS)) return
        if (bytes * 8 / ms < needKbps) { fastSince = null; fastTimes = 0; slowAt = clock(); return }
        if (!again && ++fastTimes >= QUICK_TIMES) { held = false; return }
        val since = fastSince ?: clock().also { fastSince = it }
        if (clock() - since >= STEADY_MS) held = false
    }

    companion object {
        /** About twice what a CD-quality FLAC needs. */
        const val FAST_KBPS = 2_000L
        /** As much as is ever asked for: one hi-res file mustn't keep CD quality away from a connection that's fine for it. */
        const val FASTEST_KBPS = 4_000L
        private const val ENOUGH_BYTES = 256 * 1024L
        private const val ENOUGH_MS = 2_000L
        const val QUICK_TIMES = 2
        const val AGAIN_MS = 10 * 60_000L
        const val STEADY_MS = 3 * 60_000L
        const val STALE_MS = 30 * 60_000L
        val now = LosslessHold(android.os.SystemClock::elapsedRealtime)
    }
}

/** Notices a stream being played faster than it comes in, looked at every second or so, before it runs dry. */
internal class Draining {
    private var stream: String? = null
    private val ahead = ArrayDeque<Long>()

    /** [aheadMs] of [stream] is ready past the place and more is being fetched ([loading]). True when it will soon run out. */
    fun look(stream: String, aheadMs: Long, loading: Boolean): Boolean {
        // Another song, nothing being fetched, or a seek: it fell faster than it could have been played.
        if (stream != this.stream || !loading || (ahead.lastOrNull() ?: 0L) - aheadMs > SEEK_MS) ahead.clear()
        this.stream = stream
        if (!loading) return false
        ahead.addLast(aheadMs)
        if (ahead.size > LOOKS) ahead.removeFirst()
        val runningOut = ahead.size == LOOKS && aheadMs < LOW_MS && ahead.first() - aheadMs >= FALLEN_MS
        // Told once: the same stream tried again later is judged afresh.
        if (runningOut) ahead.clear()
        return runningOut
    }

    companion object {
        const val LOOKS = 8
        const val LOW_MS = 12_000L
        const val FALLEN_MS = 2_000L
        const val SEEK_MS = 3_000L
    }
}
