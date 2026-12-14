package cc.noharry.agent.platform

import platform.Foundation.NSRecursiveLock

actual class PlatformReentrantLock actual constructor() {
    private val delegate = NSRecursiveLock()

    actual fun lock() {
        delegate.lock()
    }

    actual fun unlock() {
        delegate.unlock()
    }

    actual inline fun <T> withLock(block: () -> T): T {
        lock()
        return try {
            block()
        } finally {
            unlock()
        }
    }
}
