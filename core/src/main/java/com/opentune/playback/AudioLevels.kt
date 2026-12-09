package com.opentune.playback

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How loud the music is right now, and how hard each part of it — the lows,
 * the mids, the highs — is dancing, for effects that move with the song. The
 * main player's sink measures each slice of sound as it goes by ([measure])
 * and stamps it with the position in the song it belongs to; [at] answers
 * for a position on the song's own clock. When the sound was processed
 * never enters into it, so a song decoded in a burst (a download, a fast
 * cache) reads exactly like one that trickled in, and only the main player
 * measures, so no other player's decoding can poison what the screen reads.
 * Nothing is measured unless something is [listening] and the app is on
 * screen ([measuring]).
 *
 * Positions are kept in microseconds, and a slice's start is carried in
 * floating point: at 44.1 kHz a slice is 23.219… ms, and stamping in whole
 * milliseconds would fall a fifth of a millisecond further behind the song
 * with every slice — a quarter of a second inside a minute, past any honest
 * read window, and the levels would read as silence from then on.
 *
 * The analysis itself is a small spectrum analyzer, the way the big
 * visualizers (CAVA, Monstercat, projectM) do it, because the older way —
 * three leaky filter bands read as raw loudness — could only ever hear the
 * bass: a clap 20 dB under a pad is a hundredth of its power in linear
 * terms, and one global scale must serve the loudest kick and the quietest
 * hat alike. So: two Hann-windowed FFTs per slice (a short one for timing
 * and the top of the spectrum, a long one so the bass notes separate),
 * twelve log-spaced bands read in decibels, and every band measured against
 * its own recent self — a slow average per band, its usual level over the
 * last few seconds. A band sitting at its usual level dances in the middle
 * of its range; a hit jumps it above its average and the dance rises with
 * the jump, and a quiet passage sinks it below. A soft hit in a quiet verse
 * therefore moves the dance nearly as much as the same hit in a loud
 * chorus — each is read against its own surroundings — while steady sound,
 * however loud, settles instead of pinning the dance at the top. And the
 * dance is driven by hits, not by level: an onset is a band's level jumping
 * clear of its own recent peak, so a pad, a voice or steady noise — all
 * sitting at their recent peak — jump nothing and the dance rests, while a
 * kick, a clap or a snare leaves its band's peak behind in a single slice
 * and the jump's size is the hit's strength. The dance itself is an
 * envelope per macro band (lows, mids, highs): a critically damped
 * spring chasing the hit strength — stiff on the rise, so a hit lands
 * the moment it sounds, softer on the fall, and smooth through every
 * change of direction, so a hit arriving while the wave is still
 * falling bends the fall into the rise instead of snapping through it.
 */
object AudioLevels {
    /** Set while an effect that reads the levels is shown; measuring costs nothing otherwise. */
    @Volatile var listening = false

    /**
     * Whether the sink measures now: something [listening], and the app on screen. The player
     * screen stays composed when the app goes to the background or the screen turns off, so its
     * hold stays too; without the second check every sample of every song was still run through
     * the filters on the audio thread for effects nobody could see.
     */
    val measuring: Boolean get() = listening && AppOnScreen.shown.value

    private var holders = 0

    /** For each thing on screen that wants the levels; [release] when it goes. Measuring runs while any hold. */
    @Synchronized
    fun hold() {
        holders++
        listening = true
    }

    @Synchronized
    fun release() {
        holders = (holders - 1).coerceAtLeast(0)
        listening = holders > 0
    }

    /** One measurement per slice this long. */
    private const val SLICE_FRAMES = 1024
    private const val SLOTS = 256
    /** A read with no slice this close is silence: the levels' clock and the
     * song's can sit a little apart (the sink learns one from the other), so
     * the nearest slice answers, within this window. */
    private const val READ_WINDOW_US = 700_000L
    /** A buffer starting further than this from where the gathering slice expects it is a jump, not a continuation. */
    private const val CONTINUITY_US = 25_000.0

    // The spectrum: two FFTs and twelve log-spaced bands from 35 Hz to
    // 16 kHz (thirteen edges). Bands 0–2 are read from the long FFT, where
    // bass notes are separate bins; band 3 takes the better of the two;
    // the rest come from the short FFT, whose timing is sharp.
    private const val FFT_MAIN = 1024
    private const val FFT_BASS = 4096
    private const val BANDS = 12
    private val EDGES = floatArrayOf(35f, 58f, 97f, 162f, 270f, 450f, 750f, 1250f, 2080f, 3470f, 5780f, 9630f, 16000f)
    /** A gentle spectral tilt in dB, (fHigh of the band / fHigh of band 0)^0.35:
     * music's energy rolls off with frequency, and without the tilt the top
     * bands would sit far under the bass before normalization even starts. */
    private val TILT_DB = FloatArray(BANDS) { b -> (7.0 * log10((EDGES[b + 1] / EDGES[1]).toDouble())).toFloat() }
    /** How far (dB) a band must jump over its recent peak before the jump counts as a hit at all. The low bands wander on their own — the sub most of all — so their knees sit higher; a real kick or snare clears any of them by a wide margin. */
    private val KNEE_DB = floatArrayOf(6f, 4f, 3.5f, 3.5f, 2.5f, 2.5f, 2.5f, 2.5f, 2.5f, 2.5f, 2.5f, 2.5f)
    /** Macro groups: lows (kick, bass), mids (snare, clap, voice), highs (hats, air), and each band's weight inside its group. */
    private val MACRO_W = arrayOf(
        floatArrayOf(1f, 1f, 0.8f, 0.6f),
        floatArrayOf(0.7f, 1f, 1f, 0.9f),
        floatArrayOf(1f, 0.9f, 0.7f, 0.5f),
    )
    /** A slice quieter than this (−50 dBFS) is silence: the band trackers freeze, so they never learn the noise floor as if it were music. */
    private const val SILENCE_RMS = 0.00316f
    /** A band this far under the slice's loudest band, or under −60 dB outright, is leakage, not music: it neither dances nor fires onsets. */
    private const val BAND_SILENCE_DB = -60f
    private const val BAND_RELATIVE_DB = 55f
    /** How many slices back a hit is read against: five slices ≈ 115 ms of the band's own past — short enough that a quick second hit (a double kick, a fast repeat) is read against the quiet between the hits, not against the hit before it. */
    private const val HIST = 5

    private val starts = LongArray(SLOTS)
    private val levels = FloatArray(SLOTS)
    private val basses = FloatArray(SLOTS)
    private val hits = FloatArray(SLOTS)
    private val dances = FloatArray(SLOTS)
    private val lows = FloatArray(SLOTS)
    private val mids = FloatArray(SLOTS)
    private val highs = FloatArray(SLOTS)
    private val tLows = FloatArray(SLOTS)
    private val tMids = FloatArray(SLOTS)
    private val tHighs = FloatArray(SLOTS)
    private val paces = FloatArray(SLOTS)
    private val epochs = IntArray(SLOTS)
    private var head = -1
    private var epoch = 0

    // Running state of the measurement, kept between buffers: the slice
    // being gathered, the ring of recent samples the long FFT reads, and
    // the sample rate the band tables were built for.
    private val sliceBuf = FloatArray(SLICE_FRAMES)
    private val ring = FloatArray(FFT_BASS)
    private var ringPos = 0
    private var ringFill = 0
    private var sum = 0.0
    private var count = 0
    private var rate = 0
    /** Where the slice being gathered starts, in the song, microseconds. */
    private var sliceStartUs = 0.0

    private val fftMain = Fft(FFT_MAIN)
    private val fftBass = Fft(FFT_BASS)
    /** Bin range (lo, hi) of each band in each FFT, rebuilt when the rate changes. */
    private val mainBins = IntArray(BANDS * 2)
    private val bassBins = IntArray(BANDS * 2)
    /** Each band's level in dB over the last [HIST] slices: a hit is read against the highest of them. */
    private val dbHist = Array(BANDS) { FloatArray(HIST) { -100f } }
    private var histIdx = 0

    // Per-band adaptive state: each band's decaying peak and slow floor in
    // dB, its normalized level and onset envelope for this slice.
    private val bandDb = FloatArray(BANDS)
    private val bandN = FloatArray(BANDS)
    private val floorDb = FloatArray(BANDS) { -60f }
    /** Each band's usual level: a slow average in dB (τ ≈ 2.5 s), and whether it has heard the band at all yet. */
    private val avgDb = FloatArray(BANDS)
    private val avgInit = BooleanArray(BANDS)
    private val onsetEnv = FloatArray(BANDS)
    // Per-macro envelope state: each dance is a critically damped spring
    // (a position and a velocity), stepped exactly each slice.
    private val macroOut = FloatArray(3)
    private val springX = FloatArray(3)
    private val springV = FloatArray(3)
    /** Each group's target, gliding: it rises toward a hit's height at
     * τ ≈ 20 ms and falls toward the raw target at τ ≈ 60 ms instead of
     * jumping and dropping with it — see the spring loop in [push]. */
    private val targetSm = FloatArray(3)
    /** CAVA-style global safety gain on the macro dances; rarely moves, since each band is already normalized. */
    private var sens = 1f
    /** How busy the song's hits are, averaged over ~2.5 s: the raw material of [Level.pace]. */
    private var paceSm = 0f

    /**
     * A moment's loudness (0 to about 1), how hard the beat just hit (0 to
     * 1), and the dance of each part of the music: [bass]/[low] the lows,
     * [mid] the mids, [high] the highs, [dance] the strongest of the three.
     * [pace] is how busy the song's hits are (0 for a song with none, 1 for
     * a dense one), averaged over a few seconds — it lets motion elsewhere
     * travel at the song's own speed instead of one fixed speed.
     */
    data class Level(
        val level: Float,
        val bass: Float,
        val hit: Float,
        val dance: Float = 0f,
        val low: Float = 0f,
        val mid: Float = 0f,
        val high: Float = 0f,
        val pace: Float = 0f,
        /** The gliding target each dance is chasing, per group — stored
         * alongside the dances so a reader running at frame rate (the
         * seek bar's waves) can step its own ballistics toward the
         * target instead of re-sampling the slice-rate spring's output:
         * a spring stepped every 23 ms reaches the screen as a
         * staircase, and on dense beats the steps land inside single
         * frames and read as cuts. */
        val tLow: Float = 0f,
        val tMid: Float = 0f,
        val tHigh: Float = 0f,
    )

    /**
     * Measures one buffer of interleaved [channels]-channel samples read by
     * [sample] (index to value in -1..1), [frames] frames at [sampleRate],
     * the buffer starting at [startPositionUs] in the song.
     */
    inline fun measure(startPositionUs: Long, frames: Int, channels: Int, sampleRate: Int, sample: (Int) -> Float) {
        if (!measuring || channels <= 0 || sampleRate <= 0 || frames <= 0) return
        begin(startPositionUs, sampleRate)
        for (f in 0 until frames) {
            var mono = 0f
            for (c in 0 until channels) mono += sample(f * channels + c)
            mono /= channels
            add(mono, sampleRate)
        }
    }

    /** A new buffer: takes its start as the gathering slice's, unless the slice runs on from the last buffer. */
    @PublishedApi
    internal fun begin(startPositionUs: Long, sampleRate: Int) {
        if (sampleRate != rate) {
            rate = sampleRate
            buildBins(FFT_MAIN, mainBins)
            buildBins(FFT_BASS, bassBins)
        }
        if (count == 0) {
            sliceStartUs = startPositionUs.toDouble()
            return
        }
        // The gathering slice began in an earlier buffer; this one should
        // continue it. A start that says otherwise (a jump the flush missed)
        // drops the part-gathered slice rather than stamping it wrong — and
        // the long FFT's ring and the flux history with it, since both
        // would mix the sound from either side of the jump.
        val expected = sliceStartUs + count * 1_000_000.0 / sampleRate
        if (abs(startPositionUs - expected) > CONTINUITY_US) {
            sum = 0.0
            count = 0
            ringFill = 0
            for (h in dbHist) h.fill(-100f)
            sliceStartUs = startPositionUs.toDouble()
        }
    }

    /** Each band's first and last bin in an FFT of [nfft] at the current rate: edges in Hz become bins through the rate, so 48 kHz content needs no special case. */
    private fun buildBins(nfft: Int, out: IntArray) {
        val binHz = rate.toFloat() / nfft
        for (b in 0 until BANDS) {
            val lo = Math.round(EDGES[b] / binHz).coerceIn(1, nfft / 2)
            val hi = Math.round(EDGES[b + 1] / binHz).coerceIn(lo, nfft / 2)
            out[b * 2] = lo
            out[b * 2 + 1] = hi
        }
    }

    @PublishedApi
    internal fun add(mono: Float, sampleRate: Int) {
        sliceBuf[count] = mono
        ring[ringPos] = mono
        ringPos = (ringPos + 1) % FFT_BASS
        if (ringFill < FFT_BASS) ringFill++
        sum += mono * mono
        count++
        if (count >= SLICE_FRAMES) {
            push(sliceStartUs.toLong(), sqrt(sum / count).toFloat())
            sliceStartUs += count * 1_000_000.0 / sampleRate
            sum = 0.0
            count = 0
        }
    }

    /** The mean magnitude of [mags] over band [b]'s bins in [bins]. */
    private fun bandMean(mags: FloatArray, bins: IntArray, b: Int): Float {
        val lo = bins[b * 2]
        val hi = bins[b * 2 + 1]
        var s = 0f
        for (k in lo..hi) s += mags[k]
        return s / (hi - lo + 1)
    }

    @Synchronized
    private fun push(startUs: Long, level: Float) {
        val dt = SLICE_FRAMES.toFloat() / rate
        fftMain.run(sliceBuf, 0)
        val haveBass = ringFill >= FFT_BASS
        if (haveBass) fftBass.run(ring, ringPos)

        // Each band's level in dB, tilt applied: magnitudes are scaled by
        // 4/N, a Hann window's coherent gain, so a full-scale tone reads
        // near 0 dB in the band it fills.
        var maxDb = Float.NEGATIVE_INFINITY
        for (b in 0 until BANDS) {
            val main = bandMean(fftMain.mags, mainBins, b) * (4f / FFT_MAIN)
            val m = when {
                b <= 2 && haveBass -> bandMean(fftBass.mags, bassBins, b) * (4f / FFT_BASS)
                b == 3 && haveBass -> maxOf(main, bandMean(fftBass.mags, bassBins, b) * (4f / FFT_BASS))
                else -> main
            }
            val db = 20f * log10(m + 1e-7f) + TILT_DB[b]
            bandDb[b] = db
            if (db > maxDb) maxDb = db
        }

        // The trackers: each band's floor (fast down, slow rise — it gates
        // onsets near the noise) and its slow average, the band's usual
        // level. A band's first real sound sets its average outright; after
        // that the average moves at τ ≈ 2.5 s, far too slowly to chase a
        // hit, fast enough to follow a chorus giving way to a verse.
        // Silence teaches the trackers nothing.
        if (level >= SILENCE_RMS) {
            val alpha = 1f - exp(-dt / 2.5f)
            for (b in 0 until BANDS) {
                val db = bandDb[b]
                if (db < BAND_SILENCE_DB) continue
                floorDb[b] = if (db < floorDb[b]) maxOf(db, -78f) else minOf(floorDb[b] + 0.5f * dt, db)
                if (!avgInit[b]) {
                    avgDb[b] = db
                    avgInit[b] = true
                } else {
                    avgDb[b] += (db - avgDb[b]) * alpha
                }
            }
        }

        // Normalized level and onset per band: the level is where the band
        // sits against its own average — at it, the middle of the range;
        // 6.5 dB over it, the top; under it, sinking toward still. The
        // onset is the band's jump over its own recent peak (see above the
        // loop): nothing for sustained sound, the hit's whole strength for
        // a hit. Each band's knee ([KNEE_DB]) sits above its own wander, so
        // only a real hit clears it. A band under the silence gates is
        // leakage or codec noise, not music: it stays still.
        for (b in 0 until BANDS) {
            val db = bandDb[b]
            val silent = db < BAND_SILENCE_DB || db < maxDb - BAND_RELATIVE_DB
            bandN[b] = if (silent || !avgInit[b]) 0f else (0.5f + (db - avgDb[b]) / 13f).coerceIn(0f, 1f)
            var ref = Float.NEGATIVE_INFINITY
            for (h in 0 until HIST) if (dbHist[b][h] > ref) ref = dbHist[b][h]
            val knee = KNEE_DB[b]
            val span = if (b == 0) 9f else 7.5f
            var raw = ((db - ref - knee) / span).coerceIn(0f, 1f)
            if (silent || db < floorDb[b] + 3f) raw = 0f
            val decayed = onsetEnv[b] * exp(-dt / 0.09f)
            onsetEnv[b] = if (raw > decayed) raw else decayed
            dbHist[b][histIdx] = db
        }
        histIdx = (histIdx + 1) % HIST

        // The three macro dances: each group's target joins its bands'
        // normalized levels (the strongest band leads, the weighted mean
        // supports, so one live band is never diluted by three quiet ones)
        // with its strongest onset, and each group's spring then chases
        // its target (below).
        var hit = 0f
        for (b in 0 until BANDS) if (onsetEnv[b] > hit) hit = onsetEnv[b]
        // The pace: the hit strength averaged slowly. One hit a second
        // reads ≈ 0.4, a hit on every beat ≈ 0.75, a dense rush ≈ 1.
        paceSm += (hit - paceSm) * (1f - exp(-dt / 2.5f))
        val pace = (paceSm / 0.30f).coerceIn(0f, 1f)
        val out = macroOut
        for (g in 0 until 3) {
            val base = g * 4
            var mx = 0f
            var vsum = 0f
            var wsum = 0f
            var omx = 0f
            for (i in 0 until 4) {
                val b = base + i
                val w = MACRO_W[g][i]
                if (bandN[b] > mx) mx = bandN[b]
                vsum += bandN[b] * w
                wsum += w
                if (onsetEnv[b] > omx) omx = onsetEnv[b]
            }
            val target = (0.88f * omx + 0.09f * (0.75f * mx + 0.25f * vsum / wsum)).coerceIn(0f, 1f)
            // The spring chases a gliding copy of the target, not the
            // target itself: the copy rises toward a hit's height at
            // τ ≈ 20 ms — nearly full in three slices, landing with
            // the hit but never teleporting to it — and falls toward
            // the raw target at τ ≈ 60 ms. Real music re-fires small
            // onsets almost every slice (a band's level wobbling over
            // its own scrolling peak), and chasing the raw target
            // dragged every one into the dance as a visible tremble,
            // up and down alike; a re-fire under the gliding copy now
            // moves nothing, and only a hit that clears it — a real
            // one — lifts it again. (The glide's first shape attacked
            // instantly under a spring topped at ω = 55: on a real
            // phone that read as a lunge, the dance slamming to full
            // height in a single slice. The soft attack and the lower
            // cap below are the answer to that verdict.)
            if (target > targetSm[g]) targetSm[g] += (target - targetSm[g]) * (1f - exp(-dt / 0.02f))
            else targetSm[g] += (target - targetSm[g]) * (1f - exp(-dt / 0.06f))
            val goal = targetSm[g]
            // The spring, stepped in closed form so it is exact at any
            // slice length. Its stiffness grades with the gap instead
            // of switching: ω = 42 at the top, when the goal is
            // decisively above it (a real hit), easing down through
            // the crossing to ω = 16 as the goal settles at or below
            // it. A hard switch flipped the stiffness slice by slice
            // whenever the target hovered at the dance's own height,
            // kinking the velocity at every flip — the other half of
            // the tremble.
            val omega = 16f + 26f * ((goal - springX[g]) / 0.12f).coerceIn(0f, 1f)
            val a = springX[g] - goal
            val b = springV[g] + omega * a
            val e = exp(-omega * dt)
            springX[g] = goal + (a + b * dt) * e
            springV[g] = (b - omega * (a + b * dt)) * e
            out[g] = springX[g].coerceIn(0f, 1f)
        }
        // The global safety: if a pathological song still pins a dance at
        // the top, the gain eases down; otherwise it creeps back.
        if (maxOf(out[0], out[1], out[2]) > 1f) sens *= 0.98f
        else if (level >= SILENCE_RMS) sens = (sens * 1.001f).coerceIn(0.25f, 4f)
        val low = (out[0] * sens).coerceIn(0f, 1f)
        val mid = (out[1] * sens).coerceIn(0f, 1f)
        val high = (out[2] * sens).coerceIn(0f, 1f)

        head = (head + 1) % SLOTS
        starts[head] = startUs
        levels[head] = level
        basses[head] = low
        hits[head] = hit
        dances[head] = maxOf(low, mid, high)
        lows[head] = low
        mids[head] = mid
        highs[head] = high
        tLows[head] = targetSm[0]
        tMids[head] = targetSm[1]
        tHighs[head] = targetSm[2]
        paces[head] = pace
        epochs[head] = epoch
    }

    /** Forgets what's queued, after a seek or a new song, so old sound isn't shown — and relearns the bands from silence, so a new song's quiet start isn't read against the last song's peaks. */
    @Synchronized
    fun flush() {
        epoch++
        head = -1
        sum = 0.0
        count = 0
        ringPos = 0
        ringFill = 0
        for (h in dbHist) h.fill(-100f)
        histIdx = 0
        floorDb.fill(-60f)
        avgDb.fill(0f)
        avgInit.fill(false)
        onsetEnv.fill(0f)
        springX.fill(0f)
        springV.fill(0f)
        targetSm.fill(0f)
        sens = 1f
        paceSm = 0f
    }

    // Where the player jumped to, noted by the service from the player's own
    // thread (the sink's thread may not ask the player anything). The sink
    // pairs it with the next buffer it measures, and the stream's base falls
    // out of the pair.
    @Volatile
    private var pendingPositionUs: Long? = null

    @Volatile
    private var pendingAtNs = 0L

    /** The player jumped: the next stretch starts at [positionUs]. */
    fun notePosition(positionUs: Long) {
        pendingPositionUs = positionUs
        pendingAtNs = System.nanoTime()
    }

    /** The pending jump's position, handed out once — and only while it is
     * fresh: a note no stretch claimed within two seconds belongs to a jump
     * long past, and pairing it with a later stretch would misplace it. */
    fun takePendingPosition(): Long? {
        val p = pendingPositionUs
        pendingPositionUs = null
        return if (p != null && System.nanoTime() - pendingAtNs <= 2_000_000_000L) p else null
    }

    /** The level at [positionMs] in the song, or null when nothing is measured near then. */
    @Synchronized
    fun at(positionMs: Long): Level? {
        if (head < 0) return null
        val positionUs = positionMs * 1_000L
        var best = -1
        var bestDist = Long.MAX_VALUE
        var i = head
        repeat(SLOTS) {
            if (epochs[i] == epoch) {
                val d = abs(starts[i] - positionUs)
                if (d < bestDist) {
                    bestDist = d
                    best = i
                }
            }
            i = (i - 1 + SLOTS) % SLOTS
        }
        return if (best >= 0 && bestDist <= READ_WINDOW_US) {
            Level(levels[best], basses[best], hits[best], dances[best], lows[best], mids[best], highs[best], paces[best], tLows[best], tMids[best], tHighs[best])
        } else null
    }

    /** The level at [positionMs], gliding between the slices either side of
     * it, so a reader advancing with the song sees one continuous curve
     * instead of a staircase of 21 ms steps. */
    @Synchronized
    fun atSmooth(positionMs: Long): Level? {
        if (head < 0) return null
        val positionUs = positionMs * 1_000L
        var i = head
        var found = -1
        for (n in 0 until SLOTS) {
            if (epochs[i] == epoch && starts[i] <= positionUs) {
                found = i
                break
            }
            i = (i - 1 + SLOTS) % SLOTS
        }
        if (found < 0) return at(positionMs)
        val next = (found + 1) % SLOTS
        if (epochs[next] != epoch) return Level(levels[found], basses[found], hits[found], dances[found], lows[found], mids[found], highs[found], paces[found], tLows[found], tMids[found], tHighs[found])
        val span = starts[next] - starts[found]
        if (span <= 0L || span > 100_000L) return Level(levels[found], basses[found], hits[found], dances[found], lows[found], mids[found], highs[found], paces[found], tLows[found], tMids[found], tHighs[found])
        val t = ((positionUs - starts[found]).toFloat() / span).coerceIn(0f, 1f)
        fun glide(a: FloatArray) = a[found] + (a[next] - a[found]) * t
        return Level(glide(levels), glide(basses), glide(hits), glide(dances), glide(lows), glide(mids), glide(highs), glide(paces), glide(tLows), glide(tMids), glide(tHighs))
    }
}

/**
 * An iterative radix-2 FFT over a Hann window, real input, magnitudes out.
 * Two instances serve the analyzer (1024 and 4096); every table and scratch
 * array is preallocated, so a slice's analysis allocates nothing.
 */
private class Fft(private val size: Int) {
    private val rev = IntArray(size)
    private val win = FloatArray(size)
    private val re = FloatArray(size)
    private val im = FloatArray(size)
    private val cosT = FloatArray(size / 2)
    private val sinT = FloatArray(size / 2)
    val mags = FloatArray(size / 2 + 1)

    init {
        var bits = 0
        var n = size
        while (n > 1) {
            n = n shr 1
            bits++
        }
        for (i in 0 until size) {
            var r = 0
            var x = i
            repeat(bits) {
                r = (r shl 1) or (x and 1)
                x = x shr 1
            }
            rev[i] = r
            win[i] = (0.5 - 0.5 * cos(2.0 * PI * i / (size - 1))).toFloat()
        }
        for (i in 0 until size / 2) {
            val a = -2.0 * PI * i / size
            cosT[i] = cos(a).toFloat()
            sinT[i] = sin(a).toFloat()
        }
    }

    /** The windowed FFT of [size] samples read from [src] starting at [start], wrapping around its end — [src] is either the slice itself or the ring of recent samples, oldest first from [start]. */
    fun run(src: FloatArray, start: Int) {
        for (i in 0 until size) {
            val j = rev[i]
            re[j] = src[(start + i) % size] * win[i]
            im[j] = 0f
        }
        var len = 2
        while (len <= size) {
            val half = len / 2
            val step = size / len
            var base = 0
            while (base < size) {
                var j = 0
                while (j < half) {
                    val wr = cosT[j * step]
                    val wi = sinT[j * step]
                    val a = base + j
                    val b = a + half
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                    j++
                }
                base += len
            }
            len = len shl 1
        }
        for (k in 0..size / 2) mags[k] = sqrt(re[k] * re[k] + im[k] * im[k])
    }
}
