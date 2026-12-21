package com.opentune.playback.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CostBudgetTest {
    private fun engine(
        id: String,
        priority: Int,
        vararg costs: Int,
    ) = EngineCost(
        engineId = id,
        priority = priority,
        levels = costs.mapIndexed { index, cost -> QualityLevel("level$index", cost) },
    )

    @Test
    fun tierBudgetIsTheWholeDeviceAndTheShareIsOneProcessor() {
        // Three processors run the same parameters, so a plan fits
        // into a third of the tier's total and the worst case of all
        // three at once is the total itself.
        assertEquals(600, DeviceTier.LOW.shareMacPerSample)
        assertEquals(1_200, DeviceTier.MID.shareMacPerSample)
        assertEquals(1_800, DeviceTier.HIGH.shareMacPerSample)
        assertEquals(2_400, DeviceTier.FLAGSHIP.shareMacPerSample)
        for (tier in DeviceTier.entries) {
            assertEquals(
                tier.budgetMacPerSample,
                tier.shareMacPerSample * DeviceTier.PROCESSORS,
            )
        }
    }

    @Test
    fun everythingAtBestQualityWhenBudgetAllows() {
        val plan =
            CostBudgetAllocator.allocate(
                listOf(engine("eq", 10, 200, 100), engine("room", 5, 600, 300, 0)),
                DeviceTier.FLAGSHIP,
            )
        assertTrue(plan.withinBudget)
        assertEquals(800, plan.totalMacPerSample)
        assertFalse(plan.allocations.any { it.degraded })
    }

    @Test
    fun lowestPriorityDegradesFirst() {
        val plan =
            CostBudgetAllocator.allocate(
                listOf(
                    engine("eq", priority = 10, 2_000, 1_000),
                    engine("room", priority = 5, 6_000, 3_000, 1_000),
                    engine("preview", priority = 1, 4_000, 1_000, 0),
                ),
                DeviceTier.MID, // budget 3_600; best total is 12_000
            )
        assertTrue(plan.withinBudget)
        assertTrue(plan.totalMacPerSample <= DeviceTier.MID.budgetMacPerSample)
        // Preview (lowest priority) gives up quality before room or eq.
        assertTrue(plan.allocationFor("preview")!!.degraded)
        assertFalse(plan.allocationFor("eq")!!.degraded)
    }

    @Test
    fun impossibleFloorsAreReportedHonestly() {
        val plan =
            CostBudgetAllocator.allocate(
                listOf(engine("eq", 10, 10_000, 8_000), engine("room", 5, 9_000, 7_000)),
                DeviceTier.LOW, // budget 1_800; floors alone cost 15_000
            )
        assertFalse(plan.withinBudget)
        assertEquals(15_000, plan.totalMacPerSample)
    }

    @Test
    fun tierHeuristicIsConservative() {
        assertEquals(DeviceTier.LOW, DeviceTier.fromSignals(8, 12_288, isLowRamDevice = true))
        assertEquals(DeviceTier.LOW, DeviceTier.fromSignals(4, 8_192, isLowRamDevice = false))
        assertEquals(DeviceTier.MID, DeviceTier.fromSignals(8, 4_096, isLowRamDevice = false))
        assertEquals(DeviceTier.FLAGSHIP, DeviceTier.fromSignals(8, 12_288, isLowRamDevice = false))
    }

    @Test
    fun sanitizeReplacesOnlyNonFiniteSamples() {
        val buffer = floatArrayOf(0.5f, Float.NaN, Float.POSITIVE_INFINITY, -0.25f)
        val replaced = FiniteGuard.sanitize(buffer, 0, buffer.size)
        assertEquals(2, replaced)
        assertEquals(0.5f, buffer[0], 0f)
        assertEquals(0f, buffer[1], 0f)
        assertEquals(0f, buffer[2], 0f)
        assertEquals(-0.25f, buffer[3], 0f)
    }

    @Test
    fun guardedLineNeverStoresPoison() {
        val line = GuardedFeedbackLine(4)
        line.push(0.5f)
        line.push(Float.NaN)
        line.push(Float.POSITIVE_INFINITY)
        assertFalse(line.isPoisoned())
        val network = GuardedFeedbackNetwork(intArrayOf(8, 8, 8))
        network.line(0).push(0.9f)
        // Nothing poisoned: containment resets nothing, state survives.
        assertEquals(0, network.containPoison())
        assertEquals(0, network.line(0).resetCount)
    }

    @Test
    fun watchdogTripsShedsAndProbationReadmits() {
        var now = 0L
        val watchdog =
            CpuWatchdog(
                sampleRate = 48_000,
                maxBlockFraction = 0.5f,
                overrunLimit = 3,
                cooldownMs = 100,
                probationMs = 100,
                sustainedMs = 10,
                clockNanos = { now },
            )
        // 480 frames at 48 kHz = 10 ms; budget is 5 ms.
        repeat(2) { assertEquals(WatchdogState.RUNNING, watchdog.reportBlock(480, 9_000_000)) }
        assertEquals(WatchdogState.PAUSED, watchdog.reportBlock(480, 9_000_000))
        assertTrue(watchdog.shouldBypass)
        assertEquals(1, watchdog.shedLevel)
        assertEquals(1, watchdog.effectiveShedLevel)
        assertEquals(1, watchdog.tripCount)
        // 90 ms of paused audio is not the 100 ms cooldown yet.
        repeat(9) { assertEquals(WatchdogState.PAUSED, watchdog.reportBlock(480, 0)) }
        assertEquals(WatchdogState.PROBATION, watchdog.reportBlock(480, 0))
        assertTrue(watchdog.shouldDegrade)
        // Probation runs one stage re-admitted: the whole chain.
        assertEquals(0, watchdog.effectiveShedLevel)
        repeat(9) { assertEquals(WatchdogState.PROBATION, watchdog.reportBlock(480, 1_000_000)) }
        assertEquals(WatchdogState.RUNNING, watchdog.reportBlock(480, 1_000_000))
        assertEquals(0, watchdog.shedLevel)
        now = 1_000_000
        val start = watchdog.startBlock()
        now = 2_000_000
        assertEquals(WatchdogState.RUNNING, watchdog.endBlock(480, start))
    }

    @Test
    fun cooldownIsAudioTimeNotBufferCount() {
        fun tripped(): CpuWatchdog {
            val watchdog =
                CpuWatchdog(
                    sampleRate = 48_000,
                    overrunLimit = 1,
                    cooldownMs = 100,
                    probationMs = 100,
                    sustainedMs = 10,
                )
            watchdog.reportBlock(480, 9_000_000)
            assertEquals(WatchdogState.PAUSED, watchdog.state)
            return watchdog
        }
        // The same 4,800 frames of paused audio, chunked two ways,
        // ends the same 100 ms cooldown either way.
        val fine = tripped()
        repeat(47) { assertEquals(WatchdogState.PAUSED, fine.reportBlock(100, 0)) }
        assertEquals(WatchdogState.PROBATION, fine.reportBlock(100, 0))
        val coarse = tripped()
        assertEquals(WatchdogState.PROBATION, coarse.reportBlock(4_800, 0))
    }

    @Test
    fun pausedOverrunEscalatesTheShedInsteadOfReadmitting() {
        val watchdog =
            CpuWatchdog(
                sampleRate = 48_000,
                overrunLimit = 2,
                cooldownMs = 100,
                probationMs = 100,
                sustainedMs = 10,
            )
        repeat(2) { watchdog.reportBlock(480, 9_000_000) }
        assertEquals(1, watchdog.effectiveShedLevel)
        // The shed chain still overruns: the source is what still
        // stands, so the next stage sheds at once. Probation is
        // never entered, and nothing toggles back on.
        for (stage in 2..CpuWatchdog.MAX_SHED_LEVEL) {
            repeat(2) {
                assertEquals(WatchdogState.PAUSED, watchdog.reportBlock(480, 9_000_000))
            }
            assertEquals(stage, watchdog.shedLevel)
            assertEquals(stage, watchdog.effectiveShedLevel)
        }
        // At the floor there is nothing left to shed: it latches
        // rather than cycling, however long clean audio runs.
        repeat(2) { watchdog.reportBlock(480, 9_000_000) }
        assertTrue(watchdog.latched)
        repeat(100) { assertEquals(WatchdogState.PAUSED, watchdog.reportBlock(480, 0)) }
        // New parameters are a new chain to prove: one probation
        // after a fresh cooldown, one stage re-admitted.
        watchdog.retryAfterParamsChange()
        assertFalse(watchdog.latched)
        repeat(9) { assertEquals(WatchdogState.PAUSED, watchdog.reportBlock(480, 0)) }
        assertEquals(WatchdogState.PROBATION, watchdog.reportBlock(480, 0))
        assertEquals(CpuWatchdog.MAX_SHED_LEVEL - 1, watchdog.effectiveShedLevel)
    }

    @Test
    fun probationReadmitsOneStageAtATime() {
        val watchdog =
            CpuWatchdog(
                sampleRate = 48_000,
                overrunLimit = 1,
                cooldownMs = 10,
                probationMs = 10,
                sustainedMs = 10,
            )
        // Trip, then escalate twice while paused: shed to stage 3.
        watchdog.reportBlock(480, 9_000_000)
        watchdog.reportBlock(480, 9_000_000)
        watchdog.reportBlock(480, 9_000_000)
        assertEquals(3, watchdog.shedLevel)
        // Each escalation doubled the cooldown (10 -> 20 -> 40 ms):
        // the shed chain itself could not keep time, so re-admission
        // waits longer. 30 ms of clean audio is not enough yet.
        repeat(3) {
            assertEquals(WatchdogState.PAUSED, watchdog.reportBlock(480, 0))
        }
        // Cooldown over; each stage must then prove itself for the
        // full probation before the next one returns.
        assertEquals(WatchdogState.PROBATION, watchdog.reportBlock(480, 0))
        assertEquals(2, watchdog.effectiveShedLevel)
        assertEquals(WatchdogState.PROBATION, watchdog.reportBlock(480, 1_000_000))
        assertEquals(1, watchdog.effectiveShedLevel)
        assertEquals(WatchdogState.PROBATION, watchdog.reportBlock(480, 1_000_000))
        assertEquals(0, watchdog.effectiveShedLevel)
        assertEquals(WatchdogState.RUNNING, watchdog.reportBlock(480, 1_000_000))
        assertEquals(0, watchdog.shedLevel)
    }

    @Test
    fun repeatedProbationFailureLatches() {
        val watchdog =
            CpuWatchdog(
                sampleRate = 48_000,
                overrunLimit = 2,
                cooldownMs = 10,
                probationMs = 10,
                sustainedMs = 10,
            )
        repeat(2) { watchdog.reportBlock(480, 9_000_000) }
        repeat(CpuWatchdog.MAX_FAILED_PROBATIONS) {
            // Cooldown ends (it doubles after each failure, so wait
            // it out in full), probation re-admits, the chain
            // overruns again and returns to the shed stage.
            assertEquals(WatchdogState.PROBATION, watchdog.reportBlock(4_800, 0))
            repeat(2) { watchdog.reportBlock(480, 9_000_000) }
            assertEquals(WatchdogState.PAUSED, watchdog.state)
            assertEquals(1, watchdog.shedLevel)
        }
        // Enough failures: it stays shed instead of toggling the
        // engines on a cycle the device has already answered.
        assertTrue(watchdog.latched)
        repeat(100) { assertEquals(WatchdogState.PAUSED, watchdog.reportBlock(480, 0)) }
        watchdog.reset()
        assertEquals(WatchdogState.RUNNING, watchdog.state)
        assertFalse(watchdog.latched)
    }

    @Test
    fun jitterBurstsNeverTripButSustainedOverrunDoes() {
        // Default sustained window: 200 ms of consecutive overrun
        // audio. Bursts of jitter separated by clean blocks are not
        // evidence, however often they repeat.
        val watchdog = CpuWatchdog(sampleRate = 48_000)
        repeat(10) {
            repeat(3) { watchdog.reportBlock(480, 9_000_000) }
            watchdog.reportBlock(480, 1_000_000)
        }
        assertEquals(WatchdogState.RUNNING, watchdog.state)
        assertEquals(0, watchdog.tripCount)
        // 19 blocks of 10 ms is 190 ms: still not sustained.
        repeat(19) {
            assertEquals(WatchdogState.RUNNING, watchdog.reportBlock(480, 9_000_000))
        }
        // The 20th crosses 200 ms and sheds.
        assertEquals(WatchdogState.PAUSED, watchdog.reportBlock(480, 9_000_000))
        assertEquals(1, watchdog.shedLevel)
    }

    @Test
    fun singleOverrunDoesNotTrip() {
        val watchdog = CpuWatchdog(sampleRate = 48_000, overrunLimit = 4)
        watchdog.reportBlock(480, 9_000_000)
        watchdog.reportBlock(480, 1_000_000)
        watchdog.reportBlock(480, 9_000_000)
        assertEquals(WatchdogState.RUNNING, watchdog.state)
        assertEquals(0, watchdog.tripCount)
    }
}
