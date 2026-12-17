package cc.noharry.agent.acp

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Lock-free copy-on-write concurrent map built on Kotlin stdlib [AtomicReference], replacing JVM `ConcurrentHashMap`
 * for small low-contention session and request tables in `commonMain`.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class AcpAtomicMap<K, V> {
    private val ref = AtomicReference<Map<K, V>>(emptyMap())

    operator fun get(key: K): V? = ref.load()[key]

    fun containsKey(key: K): Boolean = key in ref.load()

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

    fun drain(): Map<K, V> = ref.exchange(emptyMap())
}

/** Tracks in-flight prompts and pending cancel notifications per session without platform locks. */
@OptIn(ExperimentalAtomicApi::class)
internal class PromptCancelTracker {
    private data class State(
        val prompts: Map<String, Int> = emptyMap(),
        val cancels: Set<String> = emptySet(),
    )

    private val state = AtomicReference(State())

    fun onPromptAccepted(sessionId: String) {
        update { current ->
            current.copy(prompts = current.prompts + (sessionId to (current.prompts[sessionId] ?: 0) + 1))
        }
    }

    fun onCancelRequested(sessionId: String) {
        update { current ->
            if ((current.prompts[sessionId] ?: 0) > 0) current.copy(cancels = current.cancels + sessionId) else current
        }
    }

    fun consumeCancel(sessionId: String): Boolean {
        while (true) {
            val current = state.load()
            if (sessionId !in current.cancels) return false
            if (state.compareAndSet(current, current.copy(cancels = current.cancels - sessionId))) return true
        }
    }

    fun onPromptFinished(sessionId: String) {
        update { current ->
            val left = (current.prompts[sessionId] ?: 1) - 1
            if (left > 0) {
                current.copy(prompts = current.prompts + (sessionId to left))
            } else {
                State(prompts = current.prompts - sessionId, cancels = current.cancels - sessionId)
            }
        }
    }

    private inline fun update(transform: (State) -> State) {
        while (true) {
            val current = state.load()
            val next = transform(current)
            if (next === current || state.compareAndSet(current, next)) return
        }
    }
}
