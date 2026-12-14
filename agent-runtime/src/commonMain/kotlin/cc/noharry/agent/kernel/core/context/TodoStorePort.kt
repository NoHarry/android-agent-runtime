package cc.noharry.agent.kernel.core.context

import cc.noharry.agent.platform.PlatformReentrantLock

/** Core-owned persistence seam for session Todo state. */
internal interface TodoStorePort {
    suspend fun load(sessionId: String): TodoState?

    suspend fun save(sessionId: String, state: TodoState): Boolean

    suspend fun clear(sessionId: String): Boolean
}

/**
 * Process-local fallback used when the host configures no persistent [TodoStorePort].
 *
 * Keeps `update_todo` and in-loop todo reminders working without writing any
 * host workspace or business VFS state; continuity across process restarts is
 * intentionally not provided (prompts require rewriting todos per turn).
 */
internal class InMemoryTodoStore : TodoStorePort {
    private val lock = PlatformReentrantLock()
    private val statesBySession = hashMapOf<String, TodoState>()

    override suspend fun load(sessionId: String): TodoState? = lock.withLock { statesBySession[sessionId] }

    override suspend fun save(sessionId: String, state: TodoState): Boolean = lock.withLock {
        statesBySession[sessionId] = state
        true
    }

    override suspend fun clear(sessionId: String): Boolean = lock.withLock {
        statesBySession.remove(sessionId)
        true
    }
}
