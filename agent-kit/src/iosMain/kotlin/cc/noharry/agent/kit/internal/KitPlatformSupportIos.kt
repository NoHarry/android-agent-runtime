package cc.noharry.agent.kit.internal

import platform.Foundation.NSRecursiveLock

internal actual class KitReentrantLock actual constructor() {
    private val delegate = NSRecursiveLock()
    actual fun lock() = delegate.lock()
    actual fun unlock() = delegate.unlock()
}
