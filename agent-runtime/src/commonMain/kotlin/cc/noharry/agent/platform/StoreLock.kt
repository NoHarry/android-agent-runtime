package cc.noharry.agent.platform

/** Exclusive advisory lock held on a store lock file until [close] is called. */
interface StoreLock : AutoCloseable

/** Acquires non-blocking exclusive advisory locks on lock files across JVM, Android, and iOS. */
expect object PlatformStoreLocks {
    /**
     * Attempts to acquire an exclusive non-blocking lock on [lockFilePath].
     * Returns `null` when the lock is already held by this or another process.
     */
    fun tryAcquire(lockFilePath: String): StoreLock?
}
