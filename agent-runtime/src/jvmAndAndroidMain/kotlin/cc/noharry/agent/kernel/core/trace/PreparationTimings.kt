package cc.noharry.agent.kernel.core.trace

/** One loop's preparation up to the first durable TURN request, including any checkpoint.
 * Accumulate repeated work in nanoseconds before rounding. Nested phases are inclusive. */
internal class PreparationTimings {
    private val start = System.nanoTime()
    private val nanos = linkedMapOf(
        "retrievalProfileMs" to 0L,
        "localToolNamesMs" to 0L,
        "prefetchJsonMs" to 0L,
        "toolStartedAppendMs" to 0L,
        "prefetchRecordMs" to 0L,
        "providerToolsMs" to 0L,
    )

    inline fun <T> measure(phase: String, action: () -> T): T {
        val before = System.nanoTime()
        return try {
            action()
        } finally {
            add(phase, System.nanoTime() - before)
        }
    }

    @Synchronized
    fun add(phase: String, elapsedNanos: Long) {
        nanos[phase] = (nanos[phase] ?: 0L) + elapsedNanos.coerceAtLeast(0L)
    }

    fun record(timingsMs: Map<String, Long>) {
        timingsMs.forEach { (key, value) -> add(key, value * NANOS_PER_MILLI) }
    }

    /** Offset from run-context preparation to the first actual prefetch start, before its append. */
    @Synchronized
    fun firstPrefetch() {
        nanos.putIfAbsent("firstPrefetchStartedMs", System.nanoTime() - start)
    }

    @Synchronized
    fun finish(reachedRequest: Boolean): Map<String, Long> {
        add(if (reachedRequest) "firstModelRequestMs" else "abortedPreparationMs", System.nanoTime() - start)
        // Keep the aggregate measurements first if the bounded diagnostic has to omit provider detail.
        val millis = nanos.mapValues { it.value / NANOS_PER_MILLI }
        return millis.filterKeys { !it.startsWith("provider.") } + millis.filterKeys { it.startsWith("provider.") }
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
