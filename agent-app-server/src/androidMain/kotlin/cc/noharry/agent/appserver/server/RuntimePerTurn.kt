@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.server

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.AgentThread
import cc.noharry.agent.PendingRequest
import cc.noharry.agent.RuntimeDiagnostics
import cc.noharry.agent.SteerOptions
import cc.noharry.agent.SteerResult
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.ThreadInfo
import cc.noharry.agent.ThreadItem
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.ThreadStatus
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnResult
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/** Process-wide registry of thread ids currently held by open ACP connections so maintenance pruning never deletes them (V3). */
internal object ActiveAcpThreads {
    private val counts = ConcurrentHashMap<String, AtomicInteger>()

    fun retain(threadId: String) {
        counts.compute(threadId) { _, cur -> (cur ?: AtomicInteger()).also { it.incrementAndGet() } }
    }

    fun release(threadId: String) {
        counts.computeIfPresent(threadId) { _, cur -> if (cur.decrementAndGet() <= 0) null else cur }
    }

    fun activeIds(): Set<String> = counts.entries.mapNotNullTo(HashSet()) { (id, count) -> id.takeIf { count.get() > 0 } }
}

/**
 * A runtime that builds a new one ([build]) for each turn, as the app's own turns are built: a turn sees the plugins,
 * tool servers and settings of the moment it starts (a plugin switched off is gone from the next turn, one switched on
 * is there) and keeps its runtime until it ends. Threads are started, listed, read and deleted on one runtime built
 * when first needed, over the same storage, which never runs a turn. While a turn runs, its thread's interrupt, steering,
 * pending requests and a policy given to [resumeThread] go to that turn's runtime.
 */
internal class RuntimePerTurn(private val externalThreads: Boolean = false, private val build: () -> AgentRuntime) : AgentRuntime {
    constructor(build: () -> AgentRuntime) : this(false, build)
    private val managing = lazy(build)
    private val manager: AgentRuntime by managing
    private val turns = ConcurrentHashMap<String, Turn>()
    private val retainedExternal = ConcurrentHashMap.newKeySet<String>()

    private class Turn(val runtime: AgentRuntime, val thread: AgentThread)

    @OptIn(cc.noharry.agent.spi.InternalAgentRuntimeApi::class)
    override fun startThread(options: ThreadOptions): AgentThread {
        val id = if (externalThreads) {
            cc.noharry.agent.runtime.AppServerTranscriptAccess.startHiddenThread(manager, options).id.also(::retainExternal)
        } else {
            manager.startThread(options).id
        }
        return ThreadPerTurn(id)
    }

    override fun resumeThread(threadId: String, options: ThreadOptions): AgentThread {
        if (externalThreads) retainExternal(threadId)
        turns[threadId]?.runtime?.let { resumeOn(it, threadId, options) } ?: resumeOn(manager, threadId, options)
        return ThreadPerTurn(threadId)
    }

    override suspend fun listThreads(): List<ThreadInfo> = manager.listThreads()

    override suspend fun deleteThread(threadId: String) {
        releaseExternal(threadId)
        manager.deleteThread(threadId)
    }

    override val diagnostics: RuntimeDiagnostics get() = manager.diagnostics

    override fun close() {
        retainedExternal.toList().forEach(::releaseExternal)
        turns.values.forEach { runCatching { it.runtime.close() } }
        if (managing.isInitialized()) manager.close()
    }

    private fun retainExternal(threadId: String) {
        if (retainedExternal.add(threadId)) ActiveAcpThreads.retain(threadId)
    }

    private fun releaseExternal(threadId: String) {
        if (retainedExternal.remove(threadId)) ActiveAcpThreads.release(threadId)
    }

    /**
     * When [externalThreads] is true, recreating a missing thread must use `startHiddenThread` (`origin = EXTERNAL`)
     * so an ACP thread never leaks into the user's visible conversation list (V3).
     */
    @OptIn(cc.noharry.agent.spi.InternalAgentRuntimeApi::class)
    private fun resumeOn(rt: AgentRuntime, threadId: String, options: ThreadOptions = ThreadOptions()): AgentThread =
        if (externalThreads) cc.noharry.agent.runtime.AppServerTranscriptAccess.resumeHiddenThread(rt, threadId, options)
        else rt.resumeThread(threadId, options)

    private inner class ThreadPerTurn(override val id: String) : AgentThread {
        private val running: AgentThread? get() = turns[id]?.thread

        override fun runStreamed(input: TurnInput, options: TurnOptions): Flow<ThreadEvent> = flow {
            val snapshotInput = input.copyImages()
            emitAll(
                flow {
                    build().use { runtime ->
                        val turn = Turn(runtime, resumeOn(runtime, id))
                        turns[id] = turn
                        try {
                            emitAll(turn.thread.runStreamed(snapshotInput, options))
                        } finally {
                            turns.remove(id, turn)
                        }
                    }
                }.flowOn(Dispatchers.IO),
            )
        }

        override suspend fun run(input: TurnInput, options: TurnOptions): TurnResult {
            val snapshotInput = input.copyImages()
            return withContext(Dispatchers.IO) {
                build().use { runtime ->
                    val turn = Turn(runtime, resumeOn(runtime, id))
                    turns[id] = turn
                    try {
                        turn.thread.run(snapshotInput, options)
                    } finally {
                        turns.remove(id, turn)
                    }
                }
            }
        }

        private fun TurnInput.copyImages(): TurnInput = copy(
            parts = parts.map { part ->
                if (part is cc.noharry.agent.InputPart.Image) part.copy(bytes = part.bytes.copyOf()) else part
            },
        )

        override suspend fun steer(text: String, options: SteerOptions): SteerResult = running?.steer(text, options) ?: SteerResult.NOT_RUNNING

        override suspend fun interrupt() {
            running?.interrupt()
        }

        override suspend fun status(): ThreadStatus =
            running?.status()
                ?: if (manager.diagnostics.logStatus(id).exists) resumeOn(manager, id).status() else ThreadStatus.IDLE

        override suspend fun pendingRequests(): List<PendingRequest> =
            running?.pendingRequests()
                ?: if (manager.diagnostics.logStatus(id).exists) resumeOn(manager, id).pendingRequests() else emptyList()

        override suspend fun items(afterTurnId: String?): List<ThreadItem> =
            running?.items(afterTurnId)
                ?: if (manager.diagnostics.logStatus(id).exists) resumeOn(manager, id).items(afterTurnId) else emptyList()
    }
}
