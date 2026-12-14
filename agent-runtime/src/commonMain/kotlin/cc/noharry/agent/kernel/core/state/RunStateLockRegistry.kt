package cc.noharry.agent.kernel.core.state

import cc.noharry.agent.platform.PlatformReentrantLock

/** Keeps mutations for one run atomic without serializing unrelated runs. */
internal class RunStateLockRegistry {
    private val mapLock = PlatformReentrantLock()
    private val entries = hashMapOf<String, LockEntry>()

    fun <T> withRunLock(runId: String, block: () -> T): T {
        val entry = retain(runId)
        entry.lock.lock()
        return try {
            block()
        } finally {
            entry.lock.unlock()
            release(runId, entry)
        }
    }

    fun retire(runId: String) {
        mapLock.withLock {
            val current = entries[runId]
            if (current != null && current.references == 0) {
                entries.remove(runId)
            }
        }
    }

    fun cachedLockCount(): Int = mapLock.withLock { entries.size }

    private fun retain(runId: String): LockEntry = mapLock.withLock {
        val entry = entries.getOrPut(runId) { LockEntry() }
        entry.references += 1
        entry
    }

    private fun release(runId: String, retained: LockEntry) {
        mapLock.withLock {
            val current = entries[runId]
            if (current === retained) {
                current.references -= 1
                if (current.references == 0) {
                    entries.remove(runId)
                }
            }
        }
    }
}

private class LockEntry {
    val lock = PlatformReentrantLock()
    var references: Int = 0
}
