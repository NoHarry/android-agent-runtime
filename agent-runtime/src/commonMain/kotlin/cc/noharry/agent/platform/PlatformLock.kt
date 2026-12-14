package cc.noharry.agent.platform

/** Reentrant mutual-exclusion lock usable from common multiplatform code. */
expect class PlatformReentrantLock() {
    fun lock()

    fun unlock()

    inline fun <T> withLock(block: () -> T): T
}
