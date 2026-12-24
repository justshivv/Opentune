package com.opentune.playback.dsp

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/*
 * Mixer graph: buses with sends, solo/mute, mid/side lanes and latency
 * compensation, over interleaved stereo float blocks.
 *
 * Shape of the system:
 * - A graph is built once ([MixerGraphBuilder.build]) and is immutable
 *   afterwards. Building validates everything that can be wrong: bus/send
 *   counts are capped, sends must form a DAG (cycles are rejected, never
 *   "handled" at run time), and the summed declared cost must fit the
 *   budget handed to the builder.
 * - Each bus may carry one processor (the studio rack, a reverb, a plain
 *   gain stage...). A processor declares its latency in samples and its
 *   cost in MAC/sample; the graph inserts compensation delays so every
 *   path from a source bus to the master arrives sample-aligned.
 * - Processing is allocation-free: bus buffers, compensation rings and the
 *   topological order are preallocated at build time for a maximum block.
 * - Graph swaps use a trash-ring hand-off ([MixerGraphSwapper]): the audio
 *   thread only ever reads the current graph; the retired graph is
 *   returned to the caller for disposal off the audio thread.
 *
 * This is the DSP core only. UI, persistence and wiring processors into
 * buses are the integration remainder (see the slice README).
 */

/**
 * One bus processor: processes [frames] interleaved stereo frames in
 * place. A processor holding state of its own — a rack, a room —
 * overrides [reset] so a graph reset clears what it holds too, not
 * only the graph's buffers and compensation lines: otherwise the
 * sound it froze with resurfaces when the graph next runs.
 */
fun interface BusProcessor {
    fun process(
        buffer: FloatArray,
        offset: Int,
        frames: Int,
    )

    /** Clears any state the processor holds; stateless ones need none. */
    fun reset() {}
}

enum class LaneMode {
    /** Processor sees left/right as-is. */
    STEREO,

    /** Processor sees mid on the left channel and side on the right. */
    MID_SIDE,
}

data class BusSpec(
    val id: String,
    val gain: Float = 1f,
    /** -1 (left) .. 1 (right), constant-power. */
    val pan: Float = 0f,
    val muted: Boolean = false,
    val solo: Boolean = false,
    /** Solo-safe buses stay audible while another bus is soloed. */
    val soloSafe: Boolean = false,
    val laneMode: LaneMode = LaneMode.STEREO,
    /** Latency the processor adds, in samples (0 for most units). */
    val latencySamples: Int = 0,
    /** Declared cost of the processor, MAC per sample frame. */
    val costMacPerSample: Int = 0,
    /** True if this bus feeds the master output directly. */
    val toMaster: Boolean = true,
    val processor: BusProcessor? = null,
)

data class SendSpec(
    val fromBus: String,
    val toBus: String,
    val gain: Float = 1f,
    /** Pre-fader sends ignore the source bus gain/mute; post-fader follow it. */
    val preFader: Boolean = false,
)

class MixerGraphException(
    message: String,
) : IllegalArgumentException(message)

class MixerGraphBuilder(
    private val maxBlockFrames: Int,
    /** Total declared MAC/sample the graph may cost; enforced at build. */
    private val costBudgetMacPerSample: Int,
) {
    private val buses = mutableListOf<BusSpec>()
    private val sends = mutableListOf<SendSpec>()

    init {
        require(maxBlockFrames in 1..MAX_BLOCK_FRAMES) { "maxBlockFrames out of range" }
        require(costBudgetMacPerSample >= 0) { "cost budget must not be negative" }
    }

    fun addBus(spec: BusSpec): MixerGraphBuilder = apply { buses += spec }

    fun addSend(spec: SendSpec): MixerGraphBuilder = apply { sends += spec }

    fun build(): MixerGraph {
        validate()
        val order = topologicalOrder()
        val indexById = buses.mapIndexed { index, bus -> bus.id to index }.toMap()
        val delays = compensationDelays(order, indexById)
        return MixerGraph(
            buses = buses.toList(),
            sends = sends.toList(),
            order = order,
            inputDelays = delays.input,
            sendDelays = delays.send,
            masterDelays = delays.master,
            totalLatencySamples = delays.total,
            maxBlockFrames = maxBlockFrames,
        )
    }

    private fun validate() {
        if (buses.isEmpty()) throw MixerGraphException("graph has no buses")
        if (buses.size > MAX_BUSES) throw MixerGraphException("too many buses: ${buses.size} > $MAX_BUSES")
        if (sends.size > MAX_SENDS) throw MixerGraphException("too many sends: ${sends.size} > $MAX_SENDS")
        val ids = HashSet<String>()
        for (bus in buses) {
            if (bus.id.isBlank()) throw MixerGraphException("bus id must not be blank")
            if (!ids.add(bus.id)) throw MixerGraphException("duplicate bus id: ${bus.id}")
            if (!bus.gain.isFinite() || bus.gain < 0f || bus.gain > MAX_GAIN) {
                throw MixerGraphException("bus ${bus.id} gain out of range: ${bus.gain}")
            }
            if (!bus.pan.isFinite() || bus.pan < -1f || bus.pan > 1f) {
                throw MixerGraphException("bus ${bus.id} pan out of range: ${bus.pan}")
            }
            if (bus.latencySamples !in 0..MAX_LATENCY_SAMPLES) {
                throw MixerGraphException("bus ${bus.id} latency out of range: ${bus.latencySamples}")
            }
            if (bus.costMacPerSample < 0) {
                throw MixerGraphException("bus ${bus.id} declares negative cost")
            }
        }
        for (send in sends) {
            if (send.fromBus !in ids) throw MixerGraphException("send from unknown bus: ${send.fromBus}")
            if (send.toBus !in ids) throw MixerGraphException("send to unknown bus: ${send.toBus}")
            if (send.fromBus == send.toBus) throw MixerGraphException("send from ${send.fromBus} to itself")
            if (!send.gain.isFinite() || send.gain < 0f || send.gain > MAX_GAIN) {
                throw MixerGraphException("send gain out of range: ${send.gain}")
            }
        }
        val totalCost = buses.sumOf { it.costMacPerSample }
        if (totalCost > costBudgetMacPerSample) {
            throw MixerGraphException(
                "graph cost $totalCost MAC/sample exceeds budget $costBudgetMacPerSample",
            )
        }
    }

    /** Kahn's algorithm over the send edges; leftover nodes mean a cycle. */
    private fun topologicalOrder(): List<Int> {
        val indexById = buses.mapIndexed { index, bus -> bus.id to index }.toMap()
        val indegree = IntArray(buses.size)
        val outgoing = Array(buses.size) { mutableListOf<Int>() }
        for (send in sends) {
            val from = indexById.getValue(send.fromBus)
            val to = indexById.getValue(send.toBus)
            outgoing[from] += to
            indegree[to]++
        }
        val ready = ArrayDeque<Int>()
        for (i in buses.indices) if (indegree[i] == 0) ready.addLast(i)
        val order = mutableListOf<Int>()
        while (ready.isNotEmpty()) {
            val node = ready.removeFirst()
            order += node
            for (next in outgoing[node]) {
                if (--indegree[next] == 0) ready.addLast(next)
            }
        }
        if (order.size != buses.size) {
            val cyclic = buses.indices.filter { indegree[it] > 0 }.map { buses[it].id }
            throw MixerGraphException("send cycle involving buses: $cyclic")
        }
        return order
    }

    internal class Delays(
        val input: IntArray,
        val send: IntArray,
        val master: IntArray,
        val total: Int,
    )

    /**
     * Per-edge compensation. A bus output's arrival latency is its own
     * processor latency plus the longest incoming path; every shorter path
     * into the same summing point (external input, a send, a master feed)
     * is delayed by the difference, so a dry bus lines up sample-exactly
     * with its own latent send return.
     */
    private fun compensationDelays(
        order: List<Int>,
        indexById: Map<String, Int>,
    ): Delays {
        val arrival = IntArray(buses.size)
        val inputDelays = IntArray(buses.size)
        val sendDelays = IntArray(sends.size)
        for (node in order) {
            var base = 0
            for (send in sends) {
                if (indexById.getValue(send.toBus) == node) {
                    base = max(base, arrival[indexById.getValue(send.fromBus)])
                }
            }
            inputDelays[node] = base
            sends.forEachIndexed { i, send ->
                if (indexById.getValue(send.toBus) == node) {
                    sendDelays[i] = base - arrival[indexById.getValue(send.fromBus)]
                }
            }
            arrival[node] = base + buses[node].latencySamples
        }
        var total = 0
        for (i in buses.indices) if (buses[i].toMaster) total = max(total, arrival[i])
        val masterDelays =
            IntArray(buses.size) { i ->
                if (buses[i].toMaster) total - arrival[i] else 0
            }
        return Delays(inputDelays, sendDelays, masterDelays, total)
    }

    companion object {
        const val MAX_BUSES = 16
        const val MAX_SENDS = 32
        const val MAX_BLOCK_FRAMES = 8_192
        const val MAX_LATENCY_SAMPLES = 48_000
        const val MAX_GAIN = 4f
    }
}

/** Fixed stereo delay line for latency compensation; zero delay is a no-op. */
internal class CompensationDelay(
    private val delaySamples: Int,
) {
    private val ring = if (delaySamples > 0) FloatArray(delaySamples * 2) else FloatArray(0)
    private var index = 0

    /** Delays [frames] in [buffer] in place. */
    fun processInPlace(
        buffer: FloatArray,
        frames: Int,
    ) {
        if (delaySamples == 0) return
        for (frame in 0 until frames) {
            val slot = index * 2
            val left = buffer[frame * 2]
            val right = buffer[frame * 2 + 1]
            buffer[frame * 2] = ring[slot]
            buffer[frame * 2 + 1] = ring[slot + 1]
            ring[slot] = left
            ring[slot + 1] = right
            index = (index + 1) % delaySamples
        }
    }

    fun reset() {
        ring.fill(0f)
        index = 0
    }
}

class MixerGraph internal constructor(
    private val buses: List<BusSpec>,
    private val sends: List<SendSpec>,
    private val order: List<Int>,
    inputDelays: IntArray,
    sendDelays: IntArray,
    masterDelays: IntArray,
    /** Samples from graph input to master output, compensation included. */
    val totalLatencySamples: Int,
    private val maxBlockFrames: Int,
) {
    private val indexById = buses.mapIndexed { index, bus -> bus.id to index }.toMap()
    private val busBuffers = Array(buses.size) { FloatArray(maxBlockFrames * 2) }
    private val sendBuffers = Array(sends.size) { FloatArray(maxBlockFrames * 2) }
    private val masterBuffer = FloatArray(maxBlockFrames * 2)
    private val inputLines = Array(buses.size) { CompensationDelay(inputDelays[it]) }
    private val sendLines = Array(sends.size) { CompensationDelay(sendDelays[it]) }
    private val masterLines = Array(buses.size) { CompensationDelay(masterDelays[it]) }
    private val anySolo = buses.any { it.solo }

    val busCount: Int get() = buses.size
    val totalCostMacPerSample: Int get() = buses.sumOf { it.costMacPerSample }

    /**
     * The preallocated input buffer for [busId]: fill the first
     * `frames * 2` samples before [process], or leave it silent. Buses fed
     * only by sends simply never get written.
     */
    fun inputBuffer(busId: String): FloatArray = busBuffers[indexById[busId] ?: throw MixerGraphException("unknown bus: $busId")]

    fun reset() {
        busBuffers.forEach { it.fill(0f) }
        sendBuffers.forEach { it.fill(0f) }
        masterBuffer.fill(0f)
        inputLines.forEach { it.reset() }
        sendLines.forEach { it.reset() }
        masterLines.forEach { it.reset() }
        for (bus in buses) bus.processor?.reset()
    }

    private fun audible(bus: BusSpec): Boolean = !bus.muted && (!anySolo || bus.solo || bus.soloSafe)

    /**
     * Runs one block: each bus input (plus its incoming sends) through its
     * processor, fader and pan, then sums master feeds into [output].
     * [frames] must not exceed the builder's maximum block. Allocation-free.
     * Input buffers are consumed (zeroed) so a silent next block stays silent.
     */
    fun process(
        output: FloatArray,
        frames: Int,
    ) {
        require(frames in 0..maxBlockFrames) { "frames $frames exceeds max block $maxBlockFrames" }
        require(output.size >= frames * 2) { "output buffer too small" }
        masterBuffer.fill(0f, 0, frames * 2)

        for (node in order) {
            val bus = buses[node]
            val buffer = busBuffers[node]
            inputLines[node].processInPlace(buffer, frames)
            // Sum incoming sends (already filled when their source ran).
            sends.forEachIndexed { sendIndex, send ->
                if (indexById.getValue(send.toBus) == node) {
                    val sendBuffer = sendBuffers[sendIndex]
                    sendLines[sendIndex].processInPlace(sendBuffer, frames)
                    for (i in 0 until frames * 2) buffer[i] += sendBuffer[i]
                }
            }
            // Non-finite samples never propagate past a bus boundary.
            for (i in 0 until frames * 2) {
                if (!buffer[i].isFinite()) buffer[i] = 0f
            }
            if (bus.laneMode == LaneMode.MID_SIDE) encodeMidSide(buffer, frames)
            bus.processor?.process(buffer, 0, frames)
            if (bus.laneMode == LaneMode.MID_SIDE) decodeMidSide(buffer, frames)
            for (i in 0 until frames * 2) {
                if (!buffer[i].isFinite()) buffer[i] = 0f
            }

            // Outgoing sends: pre-fader taps the raw bus, post-fader the
            // audible fader output. Mute/solo silence post-fader sends only.
            val faderGain = if (audible(bus)) bus.gain else 0f
            sends.forEachIndexed { sendIndex, send ->
                if (indexById.getValue(send.fromBus) == node) {
                    val gain = send.gain * if (send.preFader) 1f else faderGain
                    val sendBuffer = sendBuffers[sendIndex]
                    for (i in 0 until frames * 2) sendBuffer[i] = buffer[i] * gain
                }
            }

            if (bus.toMaster && faderGain > 0f) {
                val angle = (bus.pan + 1f) * (Math.PI / 4).toFloat()
                val leftGain = faderGain * cos(angle) * SQRT2
                val rightGain = faderGain * sin(angle) * SQRT2
                // Master feed goes through its compensation line via a
                // scratch reuse of the bus buffer itself.
                for (frame in 0 until frames) {
                    buffer[frame * 2] *= leftGain
                    buffer[frame * 2 + 1] *= rightGain
                }
                masterLines[node].processInPlace(buffer, frames)
                for (i in 0 until frames * 2) masterBuffer[i] += buffer[i]
            } else if (bus.toMaster) {
                // Keep the compensation line fed with silence so timing
                // stays honest when the bus comes back.
                buffer.fill(0f, 0, frames * 2)
                masterLines[node].processInPlace(buffer, frames)
            }
            buffer.fill(0f, 0, frames * 2)
        }
        masterBuffer.copyInto(output, 0, 0, frames * 2)
    }

    private fun encodeMidSide(
        buffer: FloatArray,
        frames: Int,
    ) {
        for (frame in 0 until frames) {
            val left = buffer[frame * 2]
            val right = buffer[frame * 2 + 1]
            buffer[frame * 2] = (left + right) * 0.5f
            buffer[frame * 2 + 1] = (left - right) * 0.5f
        }
    }

    private fun decodeMidSide(
        buffer: FloatArray,
        frames: Int,
    ) {
        for (frame in 0 until frames) {
            val mid = buffer[frame * 2]
            val side = buffer[frame * 2 + 1]
            buffer[frame * 2] = mid + side
            buffer[frame * 2 + 1] = mid - side
        }
    }

    private companion object {
        const val SQRT2 = 1.4142135f
    }
}

/**
 * Trash-ring hand-off for graph swaps. The audio thread reads [current]
 * once per block; [swap] publishes the new graph and returns the retired
 * one so the caller can drop it off the audio thread. No locks, no
 * allocation on the audio path.
 */
class MixerGraphSwapper(
    initial: MixerGraph,
) {
    @Volatile
    var current: MixerGraph = initial
        private set

    /** Publishes [next]; returns the retired graph for off-thread disposal. */
    fun swap(next: MixerGraph): MixerGraph {
        val retired = current
        current = next
        return retired
    }
}
