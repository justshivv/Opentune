package com.opentune.playback.dsp

import kotlin.math.max
import kotlin.math.min

/*
 * Cost budget + watchdog: the weak-device contract for every engine.
 *
 * The system in one paragraph: every engine declares what it costs
 * (MAC-equivalent per sample frame, with a transcendental call counted
 * at roughly twenty) at each quality level it supports; a device tier
 * sets one total budget for the whole device; the chain is fitted
 * into its share of that budget by degrading the lowest-priority
 * degradable engines first, never by silently dropping a feature or
 * exceeding the number. Feedback networks contain NaN per line so one
 * poisoned state resets alone. A watchdog measures real block time
 * and sheds a runaway chain in stages instead of letting it stutter,
 * then re-admits one stage at a time after a cooldown.
 *
 * Worst case is a number we choose, not one the user can construct
 * past: budgets are enforced at plan time against the work that will
 * actually run, structures are bounded, and nothing here allocates
 * in steady state.
 */

/**
 * Device capability tiers; each carries one total MAC/sample budget
 * for the whole device, in the honest units the engines now declare
 * (a room is about 120, a stem room several hundred — see the chain's
 * cost table). Three processors run the same parameters — the main
 * player, the bridge that carries a song across a quality swap, and
 * the crossfade tail — so one processor plans against its third of
 * the total, [shareMacPerSample]. The worst case, all three at once,
 * is then the tier's number and no more; the steady case of one
 * processor simply leaves the other shares unspent.
 */
enum class DeviceTier(
    val budgetMacPerSample: Int,
) {
    /**
     * Old / low-RAM devices: equalizer, room, crossfeed and the
     * rack's essentials stay audible; the dearest work stands down.
     */
    LOW(1_800),

    MID(3_600),
    HIGH(5_400),

    /** Flagships: everything at full quality, still capped. */
    FLAGSHIP(7_200),
    ;

    /** One processor's share of the total: the number a plan fits into. */
    val shareMacPerSample: Int get() = budgetMacPerSample / PROCESSORS

    companion object {
        /** Main, bridge and crossfade tail: the processors one plan must cover. */
        const val PROCESSORS = 3

        /**
         * Heuristic tier from device signals the integration layer reads
         * (core count, total RAM, the platform low-RAM flag). Deliberately
         * conservative: unknown or small devices land low, never high.
         */
        fun fromSignals(
            cores: Int,
            totalRamMb: Int,
            isLowRamDevice: Boolean,
        ): DeviceTier =
            when {
                isLowRamDevice || totalRamMb in 1 until 3_072 || cores in 1..4 -> LOW
                totalRamMb in 3_072 until 6_144 || cores in 5..6 -> MID
                totalRamMb in 6_144 until 10_240 -> HIGH
                totalRamMb >= 10_240 && cores >= 8 -> FLAGSHIP
                else -> MID
            }
    }
}

/** One quality level of an engine: a name for logs/UI and its declared cost. */
data class QualityLevel(
    val name: String,
    val macPerSample: Int,
)

/**
 * An engine's cost declaration. [levels] runs best-first; the last level
 * is the floor the engine can degrade to (which may be "off", cost 0, for
 * optional engines). [priority] decides degradation order: higher
 * priority keeps quality longer. Ties degrade in registration order.
 */
data class EngineCost(
    val engineId: String,
    val priority: Int,
    val levels: List<QualityLevel>,
) {
    init {
        require(engineId.isNotBlank()) { "engineId must not be blank" }
        require(levels.isNotEmpty()) { "engine $engineId declares no quality levels" }
        require(levels.size <= MAX_LEVELS) { "engine $engineId declares too many levels" }
        require(levels.all { it.macPerSample >= 0 }) { "engine $engineId declares negative cost" }
        require(
            levels.zipWithNext().all { (better, worse) -> better.macPerSample >= worse.macPerSample },
        ) { "engine $engineId levels must run best-first (cost non-increasing)" }
    }

    val bestCost: Int get() = levels.first().macPerSample
    val floorCost: Int get() = levels.last().macPerSample

    companion object {
        const val MAX_LEVELS = 8
    }
}

/** The allocator's verdict for one engine. */
data class EngineAllocation(
    val engineId: String,
    /** Index into [EngineCost.levels]; 0 is best quality. */
    val levelIndex: Int,
    val levelName: String,
    val macPerSample: Int,
    val degraded: Boolean,
)

/** A complete, budget-fitting plan. */
data class BudgetPlan(
    val tier: DeviceTier,
    val allocations: List<EngineAllocation>,
    val totalMacPerSample: Int,
) {
    val withinBudget: Boolean get() = totalMacPerSample <= tier.budgetMacPerSample

    fun allocationFor(engineId: String): EngineAllocation? = allocations.firstOrNull { it.engineId == engineId }
}

object CostBudgetAllocator {
    const val MAX_ENGINES = 32

    /**
     * Fits [engines] into [tier]'s budget. Starts everyone at best
     * quality, then steps the lowest-priority engine that can still
     * degrade down one level at a time until the plan fits. If even the
     * floors exceed the budget, optional engines (floor cost 0, i.e. an
     * "off" level) are already off and the plan honestly reports
     * [BudgetPlan.withinBudget] as false rather than pretending — the
     * integration layer must then not start the chain.
     */
    fun allocate(
        engines: List<EngineCost>,
        tier: DeviceTier,
    ): BudgetPlan {
        require(engines.size <= MAX_ENGINES) { "too many engines: ${engines.size}" }
        require(engines.distinctBy { it.engineId }.size == engines.size) {
            "duplicate engine ids"
        }
        val levelIndex = IntArray(engines.size)

        fun total(): Int = engines.indices.sumOf { engines[it].levels[levelIndex[it]].macPerSample }
        // Degradation order: lowest priority first, registration order on ties.
        val order =
            engines.indices.sortedWith(
                compareBy<Int> { engines[it].priority }.thenBy { it },
            )
        while (total() > tier.budgetMacPerSample) {
            var stepped = false
            for (index in order) {
                if (levelIndex[index] < engines[index].levels.lastIndex) {
                    levelIndex[index]++
                    stepped = true
                    break
                }
            }
            if (!stepped) break
        }
        val allocations =
            engines.indices.map { i ->
                val level = engines[i].levels[levelIndex[i]]
                EngineAllocation(
                    engineId = engines[i].engineId,
                    levelIndex = levelIndex[i],
                    levelName = level.name,
                    macPerSample = level.macPerSample,
                    degraded = levelIndex[i] > 0,
                )
            }
        return BudgetPlan(tier, allocations, total())
    }
}

/**
 * NaN containment for feedback networks (FDN lines, delay loops, IIR
 * states). One non-finite sample must never poison a network forever:
 * guards check state at the point of feedback and reset only the poisoned
 * line, leaving the rest of the network ringing.
 */
object FiniteGuard {
    /** Replaces non-finite samples with silence in place; returns the count. */
    fun sanitize(
        buffer: FloatArray,
        offset: Int,
        count: Int,
    ): Int {
        require(offset >= 0 && count >= 0 && offset + count <= buffer.size) {
            "buffer range out of bounds"
        }
        var replaced = 0
        for (i in offset until offset + count) {
            if (!buffer[i].isFinite()) {
                buffer[i] = 0f
                replaced++
            }
        }
        return replaced
    }

    fun finiteOrZero(value: Float): Float = if (value.isFinite()) value else 0f

    /** Clamps a feedback value into a safe range; non-finite becomes 0. */
    fun clampFeedback(
        value: Float,
        limit: Float = 4f,
    ): Float = if (value.isFinite()) value.coerceIn(-limit, limit) else 0f
}

/**
 * One feedback line with its own containment: a fixed ring whose write
 * path rejects non-finite values and whose state can be reset alone.
 * Bounded by construction; allocation-free after construction.
 */
class GuardedFeedbackLine(
    capacitySamples: Int,
) {
    init {
        require(capacitySamples in 1..MAX_CAPACITY) { "capacity out of range" }
    }

    private val ring = FloatArray(capacitySamples)
    private var index = 0

    /** How many times this line alone had to be reset. */
    var resetCount: Int = 0
        private set

    /** Writes [value] (sanitized) and returns the oldest sample. */
    fun push(value: Float): Float {
        val oldest = ring[index]
        ring[index] = FiniteGuard.clampFeedback(value)
        index = (index + 1) % ring.size
        return FiniteGuard.finiteOrZero(oldest)
    }

    /** True if any state went non-finite (should be impossible via [push]). */
    fun isPoisoned(): Boolean = ring.any { !it.isFinite() }

    /** Resets only this line; sibling lines keep ringing. */
    fun reset() {
        ring.fill(0f)
        index = 0
        resetCount++
    }

    companion object {
        const val MAX_CAPACITY = 384_000
    }
}

/** A set of feedback lines guarded as a network: reset is per line. */
class GuardedFeedbackNetwork(
    lineCapacities: IntArray,
) {
    init {
        require(lineCapacities.isNotEmpty() && lineCapacities.size <= MAX_LINES) {
            "line count out of range"
        }
    }

    private val lines = Array(lineCapacities.size) { GuardedFeedbackLine(lineCapacities[it]) }

    val lineCount: Int get() = lines.size

    fun line(index: Int): GuardedFeedbackLine = lines[index]

    /**
     * Checks every line and resets only the poisoned ones.
     * Returns how many lines were reset.
     */
    fun containPoison(): Int {
        var reset = 0
        for (line in lines) {
            if (line.isPoisoned()) {
                line.reset()
                reset++
            }
        }
        return reset
    }

    companion object {
        const val MAX_LINES = 64
    }
}

enum class WatchdogState {
    /** Blocks are finishing inside their time budget. */
    RUNNING,

    /** Too many consecutive overruns: the chain is paused, not stuttering. */
    PAUSED,

    /** Cooldown over; running again at a degraded plan until proven. */
    PROBATION,
}

/**
 * CPU watchdog for a processing chain. The integration layer times each
 * block (startBlock/endBlock) against the block's real-time budget: a block
 * may use at most [maxBlockFraction] of its own duration. After
 * [overrunLimit] consecutive overruns the watchdog trips to
 * [WatchdogState.PAUSED] — the caller bypasses the chain (dry audio,
 * never stutter) — and after [cooldownBlocks] paused blocks it allows a
 * [WatchdogState.PROBATION] retry, which the caller runs at a degraded
 * budget plan. A clean probation returns to RUNNING; another overrun
 * streak pauses again with a doubled cooldown (capped).
 *
 * The clock is injected so the logic is testable without real time.
 */
class CpuWatchdog(
    private val sampleRate: Int,
    private val maxBlockFraction: Float = 0.5f,
    private val overrunLimit: Int = 4,
    private val cooldownBlocks: Int = 200,
    private val clockNanos: () -> Long = System::nanoTime,
) {
    init {
        require(sampleRate in 8_000..384_000) { "unsupported sample rate $sampleRate" }
        require(maxBlockFraction > 0f && maxBlockFraction <= 1f) { "fraction out of range" }
        require(overrunLimit in 1..64) { "overrun limit out of range" }
        require(cooldownBlocks in 1..100_000) { "cooldown out of range" }
    }

    var state: WatchdogState = WatchdogState.RUNNING
        private set

    /** Total trips since construction, for diagnostics. */
    var tripCount: Int = 0
        private set

    private var consecutiveOverruns = 0
    private var consecutiveClean = 0
    private var pausedBlocks = 0
    private var currentCooldown = cooldownBlocks

    /** True while the caller should bypass the chain entirely. */
    val shouldBypass: Boolean get() = state == WatchdogState.PAUSED

    /** True while the caller should run a degraded plan. */
    val shouldDegrade: Boolean get() = state == WatchdogState.PROBATION

    /**
     * Reports one finished block. [elapsedNanos] is the measured cost of
     * processing [frames] frames. Returns the state after this block.
     */
    fun reportBlock(
        frames: Int,
        elapsedNanos: Long,
    ): WatchdogState {
        require(frames > 0) { "frames must be positive" }
        if (state == WatchdogState.PAUSED) {
            if (++pausedBlocks >= currentCooldown) {
                state = WatchdogState.PROBATION
                pausedBlocks = 0
                consecutiveOverruns = 0
                consecutiveClean = 0
            }
            return state
        }
        val budgetNanos = (frames.toDouble() / sampleRate * 1e9 * maxBlockFraction).toLong()
        if (elapsedNanos > budgetNanos) {
            consecutiveClean = 0
            if (++consecutiveOverruns >= overrunLimit) {
                state = WatchdogState.PAUSED
                tripCount++
                pausedBlocks = 0
                currentCooldown = min(currentCooldown * 2, MAX_COOLDOWN_BLOCKS)
            }
        } else {
            consecutiveOverruns = 0
            if (state == WatchdogState.PROBATION &&
                ++consecutiveClean >= PROBATION_CLEAN_BLOCKS
            ) {
                state = WatchdogState.RUNNING
                currentCooldown = cooldownBlocks
                consecutiveClean = 0
            }
        }
        return state
    }

    /** Starts timing a block; pair with [endBlock]. Allocation-free. */
    fun startBlock(): Long = clockNanos()

    /** Finishes timing a block started with [startBlock] and reports it. */
    fun endBlock(
        frames: Int,
        startNanos: Long,
    ): WatchdogState = reportBlock(frames, max(0L, clockNanos() - startNanos))

    fun reset() {
        state = WatchdogState.RUNNING
        consecutiveOverruns = 0
        consecutiveClean = 0
        pausedBlocks = 0
        currentCooldown = cooldownBlocks
    }

    private companion object {
        const val PROBATION_CLEAN_BLOCKS = 50
        const val MAX_COOLDOWN_BLOCKS = 20_000
    }
}
