package cc.noharry.agent.appserver.protocol

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Lock-free copy-on-write concurrent map built on Kotlin stdlib [AtomicReference], replacing JVM `ConcurrentHashMap`
 * for small low-contention registries and caches in `commonMain`.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class AtomicMap<K, V> {
    private val ref = AtomicReference<Map<K, V>>(emptyMap())

    operator fun get(key: K): V? = ref.load()[key]

    operator fun set(key: K, value: V) {
        while (true) {
            val current = ref.load()
            if (ref.compareAndSet(current, current + (key to value))) return
        }
    }

    fun remove(key: K): V? {
        while (true) {
            val current = ref.load()
            if (key !in current) return null
            if (ref.compareAndSet(current, current - key)) return current[key]
        }
    }

    fun getOrPut(key: K, compute: () -> V): V {
        ref.load()[key]?.let { return it }
        val created = compute()
        while (true) {
            val current = ref.load()
            current[key]?.let { return it }
            if (ref.compareAndSet(current, current + (key to created))) return created
        }
    }

    val size: Int get() = ref.load().size

    fun drain(): Map<K, V> = ref.exchange(emptyMap())
}
