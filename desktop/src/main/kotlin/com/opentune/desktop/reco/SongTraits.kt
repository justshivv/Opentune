package com.opentune.desktop.reco

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * How a song sounds: its tempo, its key, and how much is going on in it. [energy] is 0 (sparse
 * and quiet) to 1 (busy and loud). Any part can be unknown; [reads] counts the stretches of the
 * song it was read from. The phone's reading, as it is; the desktop doesn't read songs yet (see
 * [SongTraitStore]), so everything that takes traits works without them.
 */
data class SongTraits(
    /** Beats per minute, when the beat was clear. */
    val bpm: Float? = null,
    /** Position on the Camelot wheel, 1..12, when the key was clear. */
    val camelot: Int? = null,
    val minor: Boolean? = null,
    val energy: Float,
    val reads: Int = 1,
) {
    /** This reading and [other] of the same song taken together. */
    fun merge(other: SongTraits): SongTraits {
        val n = reads + other.reads
        return SongTraits(
            bpm = when {
                bpm == null -> other.bpm
                other.bpm == null -> bpm
                else -> (bpm * reads + other.bpm * other.reads) / n
            },
            camelot = camelot ?: other.camelot,
            minor = minor ?: other.minor,
            energy = (energy * reads + other.energy * other.reads) / n,
            reads = n.coerceAtMost(MAX_READS),
        )
    }

    companion object {
        private const val MAX_READS = 8

        /**
         * 0..1: how far apart two tempos feel. Half and double time count as close (a song at 70
         * and one at 140 share a pulse), and 8 % apart already feels like a change.
         */
        fun tempoGap(a: Float, b: Float): Double {
            if (a <= 0 || b <= 0) return 0.0
            val r = abs(ln(a.toDouble() / b))
            val octave = ln(2.0)
            val folded = min(r, abs(r - octave))
            return (folded / 0.25).coerceIn(0.0, 1.0)
        }

        /** Steps round the Camelot wheel between two keys: 0 the same or relative, 1 a neighbour. */
        fun keySteps(a: Int, aMinor: Boolean, b: Int, bMinor: Boolean): Int {
            val d = abs(a - b).let { min(it, 12 - it) }
            return if (aMinor == bMinor) d else if (d == 0) 0 else d + 1
        }

        /**
         * 0..1: how rough going from [from] to [to] sounds: a tempo jump, a key clash, a drop or
         * jump in energy. Only what's known of both counts; 0 when nothing is.
         */
        fun roughness(from: SongTraits?, to: SongTraits?): Double {
            if (from == null || to == null) return 0.0
            var sum = 0.0
            var weight = 0.0
            if (from.bpm != null && to.bpm != null) { sum += tempoGap(from.bpm, to.bpm) * 0.35; weight += 0.35 }
            if (from.camelot != null && to.camelot != null && from.minor != null && to.minor != null) {
                val steps = keySteps(from.camelot, from.minor, to.camelot, to.minor)
                sum += (max(0, steps - 1) / 3.0).coerceAtMost(1.0) * 0.25; weight += 0.25
            }
            sum += (abs(from.energy - to.energy) / 0.5).coerceAtMost(1.0) * 0.4; weight += 0.4
            return sum / weight
        }
    }
}

/**
 * The listener's taste in sound, from the songs they let play whose traits are known: the tempo
 * and energy they settle on, and how much of it is in minor keys. [fit] says how well a song
 * matches it.
 */
class SoundTaste(heard: List<Pair<SongTraits, Double>>) {
    private val energyMean: Double
    private val energySpread: Double
    private val bpmMean: Double?
    private val minorShare: Double?
    /** How much was heard: under [MIN_WEIGHT] it says nothing. */
    val weight: Double = heard.sumOf { it.second }

    init {
        val w = weight.coerceAtLeast(1e-9)
        energyMean = heard.sumOf { it.first.energy * it.second } / w
        val variance = heard.sumOf { (it.first.energy - energyMean).let { d -> d * d } * it.second } / w
        energySpread = kotlin.math.sqrt(variance).coerceIn(0.08, 0.35)
        val timed = heard.filter { it.first.bpm != null }
        bpmMean = timed.takeIf { it.sumOf { p -> p.second } >= MIN_WEIGHT }?.let { list ->
            // In logs, so 70 and 140 aren't averaged into 105.
            exp(list.sumOf { ln(folded(it.first.bpm!!).toDouble()) * it.second } / list.sumOf { it.second })
        }
        val keyed = heard.filter { it.first.minor != null }
        minorShare = keyed.takeIf { it.sumOf { p -> p.second } >= MIN_WEIGHT }?.let { list ->
            list.filter { it.first.minor == true }.sumOf { it.second } / list.sumOf { it.second }
        }
    }

    /** -1..1: how well [t] matches what the listener plays; 0 when either says too little. */
    fun fit(t: SongTraits?): Double {
        if (t == null || weight < MIN_WEIGHT) return 0.0
        var sum = 0.0
        var parts = 0.0
        val z = abs(t.energy - energyMean) / energySpread
        sum += 1.0 - min(2.0, z); parts += 1.0
        if (bpmMean != null && t.bpm != null) {
            sum += 1.0 - 2 * SongTraits.tempoGap(folded(t.bpm), bpmMean.toFloat()); parts += 0.6
        }
        if (minorShare != null && t.minor != null) {
            val share = if (t.minor) minorShare else 1 - minorShare
            sum += (share - 0.5) * 2 * 0.4; parts += 0.4
        }
        return (sum / parts).coerceIn(-1.0, 1.0)
    }

    companion object {
        /** Songs' worth of listening needed before this says anything. */
        const val MIN_WEIGHT = 5.0

        /** A tempo moved into 80..160, so half and double time land together. */
        fun folded(bpm: Float): Float {
            var b = bpm
            while (b < 80f && b > 0f) b *= 2
            while (b >= 160f) b /= 2
            return b
        }
    }
}

/**
 * How songs sound ([SongTraits]), kept on this computer in one small file for a while only: a
 * song's reading goes [KEEP_MS] after it was last read or played, so what's kept follows what the
 * listener plays now and nothing builds up for good. At most [MAX_SONGS]; the least recently used
 * go first.
 *
 * Nothing on the desktop reads songs yet: its decoders hand the bus sound with the speed and the
 * equalizer already applied, which would read the wrong tempo and energy. The store is here,
 * expiring as on the phone, so a reader can fill it later; until then every song's traits are
 * unknown and the engine ranks without them.
 */
object SongTraitStore {
    /** How long a song's reading is kept after it was last read or played. */
    const val KEEP_MS = 30L * 24 * 60 * 60_000
    private const val MAX_SONGS = 4_000

    private class Kept(val traits: SongTraits, val seenAt: Long)

    private val songs = object : LinkedHashMap<String, Kept>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Kept>?) = size > MAX_SONGS
    }
    @Volatile private var file: File? = null
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "song-traits").apply { isDaemon = true } }
    private val dirty = AtomicBoolean(false)

    /** Bumped on every change, so what's built from the store knows when to build again. */
    @Volatile var version = 0
        private set

    /** Reads what was kept in [folder], dropping what has run out. */
    fun init(folder: File) {
        val f = File(folder, "song_traits.tsv")
        file = f
        writer.execute {
            val now = System.currentTimeMillis()
            val read = runCatching { if (f.isFile) f.readLines() else emptyList() }.getOrDefault(emptyList()).mapNotNull { parse(it, now) }
            synchronized(songs) {
                for ((id, t, at) in read) if (id !in songs && now - at < KEEP_MS) songs[id] = Kept(t, at)
            }
            version++
            // What had run out goes from the file too.
            if (read.any { now - it.third >= KEEP_MS }) save(now)
        }
    }

    /** How [videoId] sounds, if it was read in the last [KEEP_MS]. */
    fun get(videoId: String, now: Long = System.currentTimeMillis()): SongTraits? = synchronized(songs) {
        val kept = songs[videoId] ?: return null
        if (now - kept.seenAt >= KEEP_MS) { songs.remove(videoId); null } else kept.traits
    }

    fun size(): Int = synchronized(songs) { songs.size }

    /** A reading of [videoId], taken together with what was read of it before. */
    fun add(videoId: String, traits: SongTraits, now: Long = System.currentTimeMillis()) {
        synchronized(songs) {
            val before = songs[videoId]?.takeIf { now - it.seenAt < KEEP_MS }?.traits
            songs[videoId] = Kept(before?.merge(traits) ?: traits, now)
        }
        changed()
    }

    /** [videoId] was played again: its reading is kept another [KEEP_MS]. */
    fun touch(videoId: String, now: Long = System.currentTimeMillis()) {
        val moved = synchronized(songs) {
            val kept = songs[videoId]?.takeIf { now - it.seenAt < KEEP_MS } ?: return
            songs[videoId] = Kept(kept.traits, now)
            true
        }
        if (moved) changed(bump = false)
    }

    internal fun clear() = synchronized(songs) { songs.clear() }.also { version++ }

    private fun changed(bump: Boolean = true) {
        if (bump) version++
        if (file != null && dirty.compareAndSet(false, true)) writer.execute {
            // A moment's wait gathers readings that come together.
            Thread.sleep(2_000)
            dirty.set(false)
            save(System.currentTimeMillis())
        }
    }

    private fun save(now: Long) {
        val f = file ?: return
        val lines = synchronized(songs) {
            songs.entries.removeAll { now - it.value.seenAt >= KEEP_MS }
            songs.entries.map { (id, k) -> format(id, k.traits, k.seenAt) }
        }
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(lines.joinToString("\n"))
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }
    }

    internal fun format(id: String, t: SongTraits, seenAt: Long): String =
        listOf(id, t.bpm?.let { "%.1f".format(java.util.Locale.ROOT, it) }.orEmpty(), t.camelot?.toString().orEmpty(),
            t.minor?.let { if (it) "m" else "M" }.orEmpty(), "%.3f".format(java.util.Locale.ROOT, t.energy), t.reads.toString(),
            seenAt.toString()).joinToString("\t")

    /** A line [format] wrote: the song, its reading and when it was last seen ([now] when the line doesn't say). */
    internal fun parse(line: String, now: Long = System.currentTimeMillis()): Triple<String, SongTraits, Long>? {
        val p = line.split('\t')
        if (p.size < 6 || p[0].isBlank()) return null
        val energy = p[4].toFloatOrNull() ?: return null
        return Triple(p[0], SongTraits(
            bpm = p[1].toFloatOrNull(),
            camelot = p[2].toIntOrNull()?.takeIf { it in 1..12 },
            minor = when (p[3]) { "m" -> true; "M" -> false; else -> null },
            energy = energy.coerceIn(0f, 1f),
            reads = p[5].toIntOrNull()?.coerceAtLeast(1) ?: 1,
        ), p.getOrNull(6)?.toLongOrNull() ?: now)
    }
}
