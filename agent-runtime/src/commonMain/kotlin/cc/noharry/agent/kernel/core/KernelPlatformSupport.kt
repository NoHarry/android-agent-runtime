package cc.noharry.agent.kernel.core

import cc.noharry.agent.platform.PlatformReentrantLock
import kotlinx.coroutines.CoroutineDispatcher

internal expect val KernelIoDispatcher: CoroutineDispatcher

internal expect class KernelApprovalPolicyState

internal expect fun identityHashCodeOf(ref: Any): Int

internal expect fun strictLog(value: Double): Double

internal expect class PlatformWeakRef<T : Any>(value: T) {
    fun get(): T?
}

internal expect fun Throwable.isFatalPlatformError(): Boolean

internal expect fun Throwable.platformClassSimpleName(): String

internal expect fun Any.platformClassName(): String

internal expect fun Any.platformClassSimpleName(): String

internal expect fun Throwable.isFatalLogFailure(): Boolean

internal expect fun interface KernelTraceRedactor {
    fun redact(value: String): String
}

internal expect fun defaultKernelTraceRedactor(): KernelTraceRedactor

internal expect enum class KernelLoopNoticeKind {
    BUDGET_LOW,
    COMPACTION,
    WORKSPACE_CHANGED,
    EMPTY_COMPLETION,
    BLOCKED,
    REPEAT_CALL,
}

internal class ReferenceIdentityKey(private val ref: Any) {
    override fun equals(other: Any?): Boolean = other is ReferenceIdentityKey && ref === other.ref

    override fun hashCode(): Int = identityHashCodeOf(ref)
}

internal class PlatformConcurrentMap<K, V> {
    private val lock = PlatformReentrantLock()
    private val map = HashMap<K, V>()

    val size: Int get() = lock.withLock { map.size }
    val values: List<V> get() = lock.withLock { map.values.toList() }

    operator fun get(key: K): V? = lock.withLock { map[key] }

    operator fun set(key: K, value: V) {
        lock.withLock { map[key] = value }
    }

    fun containsKey(key: K): Boolean = lock.withLock { map.containsKey(key) }

    fun remove(key: K): V? = lock.withLock { map.remove(key) }

    fun remove(key: K, expected: V): Boolean = lock.withLock {
        if (map.containsKey(key) && map[key] == expected) {
            map.remove(key)
            true
        } else {
            false
        }
    }

    fun getOrPut(key: K, defaultValue: () -> V): V = lock.withLock {
        map.getOrPut(key, defaultValue)
    }

    fun compute(key: K, remapping: (K, V?) -> V?): V? = lock.withLock {
        val next = remapping(key, map[key])
        if (next == null) {
            map.remove(key)
        } else {
            map[key] = next
        }
        next
    }

    fun clear() {
        lock.withLock { map.clear() }
    }
}
