package cc.noharry.agent.runtime.log

import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** A memory store may outlive a facade while its sub-agents still write its logs. */
internal class MemoryLogLease private constructor(private val logs: ThreadLogs) : AutoCloseable {
    private val released = AtomicBoolean()

    override fun close() {
        if (!released.compareAndSet(false, true)) return
        val last = synchronized(holds) {
            val remaining = checkNotNull(holds[logs]) - 1
            if (remaining == 0) { holds.remove(logs); true }
            else { holds[logs] = remaining; false }
        }
        if (last) logs.close()
    }

    companion object {
        private val holds = IdentityHashMap<ThreadLogs, Int>()

        /** The initial owner of [logs], which closes it only after every retained lease is released. */
        fun own(logs: ThreadLogs): MemoryLogLease = synchronized(holds) {
            check(logs !in holds)
            holds[logs] = 1
            MemoryLogLease(logs)
        }

        /** Another owner of a live memory store managed by [RuntimeLogs]. */
        fun retain(logs: ThreadLogs): MemoryLogLease = synchronized(holds) {
            holds[logs] = checkNotNull(holds[logs]) { "The memory log store has closed." } + 1
            MemoryLogLease(logs)
        }
    }
}
