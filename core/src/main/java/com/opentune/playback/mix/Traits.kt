package com.opentune.playback.mix

import com.opentune.data.reco.SongTraits
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * What a stretch of a song says about how it sounds (see [SongTraits]): its tempo where the beat
 * is clear, its key where that is, and its energy, from how often something hits (onsets a second),
 * how often the bass hits, and how loud its body is. Null for a stretch too short or too quiet to say.
 */
fun traitsOf(f: Features, key: Key?): SongTraits? {
    if (f.size * f.hopMs < MIN_READ_MS) return null
    val level = bodyLevel(f)
    if (level < -60f) return null
    val beat = beatGrid(f)
    val seconds = f.size * f.hopMs / 1000.0
    val busy = (onsetsPerSecond(f.onset, f.hopMs) / BUSY_AT).coerceIn(0.0, 1.0)
    // Kicks and bass notes a second: what makes a song push rather than float.
    val punch = if (f.bass === f.onset) busy else (onsetsPerSecond(f.bass, f.hopMs) / PUNCH_AT).coerceIn(0.0, 1.0)
    val loud = ((level - QUIET_DB) / (LOUD_DB - QUIET_DB)).toDouble().coerceIn(0.0, 1.0)
    // Steady beats add a little: a clear pulse feels more driving than the same hits scattered.
    val drive = if (beat != null && beat.sure) 0.1 else 0.0
    // Hits in a quiet song count for less: soft brushes and hats are busy without being energetic.
    val energy = ((0.3 * busy + 0.2 * punch) * (0.5 + 0.5 * loud) + 0.4 * loud + drive).coerceIn(0.0, 1.0)
    if (seconds <= 0) return null
    val sureKey = key?.takeIf { it.confidence >= KEY_SURE }
    return SongTraits(
        bpm = beat?.takeIf { it.sure }?.bpm?.toFloat(),
        camelot = sureKey?.camelotNumber,
        minor = sureKey?.minor,
        energy = energy.toFloat(),
    )
}

/** Clear hits a second: peaks in [onset] standing well above its average, at least 120 ms apart. */
internal fun onsetsPerSecond(onset: FloatArray, hopMs: Double): Double {
    if (onset.size < 3) return 0.0
    var mean = 0.0
    for (v in onset) mean += v
    mean /= onset.size
    var variance = 0.0
    for (v in onset) variance += (v - mean) * (v - mean)
    val line = mean + sqrt(variance / onset.size)
    val gap = max(1, (120.0 / hopMs).roundToInt())
    var count = 0
    var last = -gap
    for (i in 1 until onset.size - 1) {
        val v = onset[i]
        if (v > line && v >= onset[i - 1] && v >= onset[i + 1] && i - last >= gap) {
            count++
            last = i
        }
    }
    return count / (onset.size * hopMs / 1000.0)
}

/** Less than this much of a song says too little. */
private const val MIN_READ_MS = 6_000.0
/** Hits a second that count as fully busy. */
private const val BUSY_AT = 6.0
/** Kicks a second that count as fully driving. */
private const val PUNCH_AT = 3.0
private const val QUIET_DB = -26f
private const val LOUD_DB = -8f
/** As sure of the key as a blend needs to be to match keys. */
private const val KEY_SURE = 0.02f
