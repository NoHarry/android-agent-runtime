@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.subagent

import cc.noharry.agent.TurnStatus
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnHandle
import cc.noharry.agent.session.TurnResult
import cc.noharry.agent.store.TreeId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Handle returned when spawning and launching a live child subagent turn. */
internal data class SubagentRunHandle(
    val spawn: SubagentSpawnResult,
    val turnHandle: TurnHandle,
    private val completion: CompletableDeferred<SubagentReport>,
) {
    suspend fun awaitReport(): SubagentReport = completion.await()
}

/** Tracks live in-process child subagent jobs so awaits, interrupts, and [TurnRepair] join them cleanly. */
internal class SubagentRunTracker {
    private data class ActiveChild(
        val treeId: TreeId,
        val parentSessionId: SessionId,
        val childSessionId: SessionId,
        val turnHandle: TurnHandle,
        val job: Job,
        val completion: CompletableDeferred<SubagentReport>,
    )

    private val mutex = Mutex()
    private val activeByChild = linkedMapOf<SessionId, ActiveChild>()

    suspend fun launchTracked(
        scope: CoroutineScope,
        treeId: TreeId,
        parentSessionId: SessionId,
        spawn: SubagentSpawnResult,
        turnHandle: TurnHandle,
        settle: suspend (SubagentSettleRequest) -> SubagentReport,
    ): SubagentRunHandle {
        val completion = CompletableDeferred<SubagentReport>()
        val childId = spawn.childSessionId
        val job = scope.launch { runAndSettle(treeId, parentSessionId, childId, turnHandle, completion, settle) }
        mutex.withLock { activeByChild[childId] = ActiveChild(treeId, parentSessionId, childId, turnHandle, job, completion) }
        return SubagentRunHandle(spawn, turnHandle, completion)
    }

    suspend fun completionFor(childSessionId: SessionId): CompletableDeferred<SubagentReport>? =
        mutex.withLock { activeByChild[childSessionId]?.completion }

    suspend fun isActive(childSessionId: SessionId): Boolean =
        mutex.withLock { activeByChild[childSessionId]?.job?.isActive == true }

    suspend fun activeChildIdsInTree(treeId: TreeId): Set<SessionId> = mutex.withLock {
        activeByChild.values.filter { it.treeId == treeId && it.job.isActive }.mapTo(hashSetOf()) { it.childSessionId }
    }

    suspend fun cancelAndJoin(childSessionId: SessionId) =
        cancelAndJoinEntries(mutex.withLock { listOfNotNull(activeByChild[childSessionId]) })

    suspend fun cancelAndJoinChildrenOf(parentSessionId: SessionId) =
        cancelAndJoinEntries(mutex.withLock { activeByChild.values.filter { it.parentSessionId == parentSessionId } })

    suspend fun cancelAndJoinAll() =
        cancelAndJoinEntries(mutex.withLock { activeByChild.values.toList() })

    private suspend fun cancelAndJoinEntries(entries: List<ActiveChild>) = withContext(NonCancellable) {
        if (entries.isEmpty()) return@withContext
        entries.forEach { runCatching { it.turnHandle.interrupt() } }
        entries.forEach { runCatching { it.turnHandle.await() } }
        entries.forEach { it.job.cancel() }
        entries.forEach { runCatching { it.job.join() } }
    }

    private suspend fun runAndSettle(
        treeId: TreeId,
        parentSessionId: SessionId,
        childId: SessionId,
        turnHandle: TurnHandle,
        completion: CompletableDeferred<SubagentReport>,
        settle: suspend (SubagentSettleRequest) -> SubagentReport,
    ) {
        val req = try {
            toSettleRequest(treeId, parentSessionId, childId, turnHandle.await())
        } catch (_: CancellationException) {
            SubagentSettleRequest(treeId, parentSessionId, childId, SubagentReportStatus.CANCELLED, "Cancelled", "Cancelled", errorMessage = "Cancelled")
        } catch (t: Throwable) {
            val msg = t.message ?: t::class.simpleName ?: "Subagent failed"
            SubagentSettleRequest(treeId, parentSessionId, childId, SubagentReportStatus.FAILED, msg, msg, errorMessage = msg)
        }
        withContext(NonCancellable) {
            try { completion.complete(settle(req)) } catch (t: Throwable) { completion.completeExceptionally(t) }
            finally { mutex.withLock { activeByChild.remove(childId) } }
        }
    }

    private fun toSettleRequest(treeId: TreeId, parentId: SessionId, childId: SessionId, result: TurnResult): SubagentSettleRequest =
        when (result.status) {
            TurnStatus.COMPLETED -> SubagentSettleRequest(treeId, parentId, childId, SubagentReportStatus.COMPLETED, result.finalResponse, usage = result.usage)
            TurnStatus.INTERRUPTED -> {
                val msg = result.error?.message ?: "Interrupted"
                SubagentSettleRequest(treeId, parentId, childId, SubagentReportStatus.CANCELLED, msg, msg, result.usage, msg)
            }
            TurnStatus.FAILED, TurnStatus.WAITING_FOR_ANSWER -> {
                val msg = listOfNotNull(result.error?.code, result.error?.message).joinToString(": ").ifBlank { result.status.name }
                SubagentSettleRequest(treeId, parentId, childId, SubagentReportStatus.FAILED, msg, msg, result.usage, msg)
            }
        }
}
