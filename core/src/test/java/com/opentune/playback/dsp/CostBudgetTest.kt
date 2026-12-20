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
    fun watchdogTripsAfterConsecutiveOverrunsAndRecovers() {
        var now = 0L
        val watchdog =
            CpuWatchdog(
                sampleRate = 48_000,
                maxBlockFraction = 0.5f,
                overrunLimit = 3,
                cooldownBlocks = 5,
                clockNanos = { now },
            )
        // 480 frames at 48 kHz = 10 ms; budget is 5 ms.
        repeat(2) { assertEquals(WatchdogState.RUNNING, watchdog.reportBlock(480, 9_000_000)) }
        assertEquals(WatchdogState.PAUSED, watchdog.reportBlock(480, 9_000_000))
        assertTrue(watchdog.shouldBypass)
        assertEquals(1, watchdog.tripCount)
        repeat(4) { assertEquals(WatchdogState.PAUSED, watchdog.reportBlock(480, 0)) }
        assertEquals(WatchdogState.PROBATION, watchdog.reportBlock(480, 0))
        assertTrue(watchdog.shouldDegrade)
        repeat(50) { watchdog.reportBlock(480, 1_000_000) }
        assertEquals(WatchdogState.RUNNING, watchdog.state)
        now = 1_000_000
        val start = watchdog.startBlock()
        now = 2_000_000
        assertEquals(WatchdogState.RUNNING, watchdog.endBlock(480, start))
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
