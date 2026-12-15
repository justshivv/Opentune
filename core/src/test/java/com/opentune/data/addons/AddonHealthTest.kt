package com.opentune.data.addons

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AddonHealthTest {
    @Test
    fun `a new source is neutral, a failing one sinks`() {
        assertEquals(50, AddonHealth.Stats().score)
        var stats = AddonHealth.Stats()
        repeat(10) { stats = stats.record(false, 0) }
        assertTrue(stats.score < 20)
    }

    @Test
    fun `fast and reliable scores high`() {
        var stats = AddonHealth.Stats()
        repeat(20) { stats = stats.record(true, 300) }
        assertTrue(stats.score >= 95)
        assertEquals(300L, stats.averageLatencyMs)
    }

    @Test
    fun `the window decays instead of growing forever`() {
        var stats = AddonHealth.Stats()
        repeat(500) { stats = stats.record(true, 100) }
        assertTrue(stats.attempts <= 101)
    }
}
