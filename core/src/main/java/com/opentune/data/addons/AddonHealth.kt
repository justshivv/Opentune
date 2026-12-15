package com.opentune.data.addons

/**
 * What a source has actually done lately, in numbers: how often it
 * answered, how fast, and a single health score the listener can read
 * at a glance. Bounded by design: counts decay toward a window instead
 * of growing forever, so last month cannot outvote this morning.
 */
object AddonHealth {

    data class Stats(
        val successes: Int = 0,
        val failures: Int = 0,
        val totalLatencyMs: Long = 0,
    ) {
        val attempts: Int get() = successes + failures
        val successRate: Double get() = if (attempts == 0) 1.0 else successes.toDouble() / attempts
        val averageLatencyMs: Long get() = if (successes == 0) 0 else totalLatencyMs / successes

        /** 0..100. Unproven sources sit at a neutral 50, never punished for being new. */
        val score: Int
            get() {
                if (attempts == 0) return 50
                val speed = when {
                    successes == 0 -> 0.0
                    averageLatencyMs <= 500 -> 1.0
                    averageLatencyMs >= 5000 -> 0.0
                    else -> 1.0 - (averageLatencyMs - 500) / 4500.0
                }
                return (successRate * 80 + speed * 20).toInt().coerceIn(0, 100)
            }

        fun record(success: Boolean, latencyMs: Long): Stats {
            // Halve the window once it is full: recent behaviour weighs most.
            val base = if (attempts >= WINDOW) Stats(successes / 2, failures / 2, totalLatencyMs / 2) else this
            return if (success) {
                base.copy(successes = base.successes + 1, totalLatencyMs = base.totalLatencyMs + latencyMs.coerceAtLeast(0))
            } else {
                base.copy(failures = base.failures + 1)
            }
        }
    }

    private const val WINDOW = 100
}

/** The live health of every installed source, keyed by add-on key. */
object AddonHealthStore {
    private val state = kotlinx.coroutines.flow.MutableStateFlow<Map<String, AddonHealth.Stats>>(emptyMap())
    val stats: kotlinx.coroutines.flow.StateFlow<Map<String, AddonHealth.Stats>> =
        state

    @Synchronized
    fun record(key: String, success: Boolean, latencyMs: Long) {
        val current = state.value[key] ?: AddonHealth.Stats()
        state.value = state.value + (key to current.record(success, latencyMs))
    }

    fun score(key: String): Int = state.value[key]?.score ?: 50
}
