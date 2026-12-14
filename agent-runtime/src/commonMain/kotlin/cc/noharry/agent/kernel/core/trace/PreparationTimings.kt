package cc.noharry.agent.kernel.core.trace

import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.PlatformReentrantLock

/** One loop's preparation up to the first durable TURN request, including any checkpoint.
 * Accumulate repeated work in nanoseconds before rounding. Nested phases are inclusive. */
internal class PreparationTimings {
    private val lock = PlatformReentrantLock()
    private val start = PlatformClock.monotonicNanos()
    private val nanos = linkedMapOf(
        "retrievalProfileMs" to 0L,
        "localToolNamesMs" to 0L,
        "prefetchJsonMs" to 0L,
        "toolStartedAppendMs" to 0L,
        "prefetchRecordMs" to 0L,
        "providerToolsMs" to 0L,
    )

    inline fun <T> measure(phase: String, action: () -> T): T {
        val before = PlatformClock.monotonicNanos()
        return try {
            action()
        } finally {
            add(phase, PlatformClock.monotonicNanos() - before)
        }
    }

    fun add(phase: String, elapsedNanos: Long) {
        lock.withLock {
            nanos[phase] = (nanos[phase] ?: 0L) + elapsedNanos.coerceAtLeast(0L)
        }
    }

    fun record(timingsMs: Map<String, Long>) {
        timingsMs.forEach { (key, value) -> add(key, value * NANOS_PER_MILLI) }
    }

    /** Offset from run-context preparation to the first actual prefetch start, before its append. */
    fun firstPrefetch() {
        lock.withLock {
            if ("firstPrefetchStartedMs" !in nanos) {
                nanos["firstPrefetchStartedMs"] = PlatformClock.monotonicNanos() - start
            }
        }
    }

    fun finish(reachedRequest: Boolean): Map<String, Long> = lock.withLock {
        add(if (reachedRequest) "firstModelRequestMs" else "abortedPreparationMs", PlatformClock.monotonicNanos() - start)
        // Keep the aggregate measurements first if the bounded diagnostic has to omit provider detail.
        val millis = nanos.mapValues { it.value / NANOS_PER_MILLI }
        millis.filterKeys { !it.startsWith("provider.") } + millis.filterKeys { it.startsWith("provider.") }
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
