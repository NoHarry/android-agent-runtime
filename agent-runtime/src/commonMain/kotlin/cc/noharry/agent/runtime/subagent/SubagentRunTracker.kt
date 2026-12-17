@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.subagent

import cc.noharry.agent.TurnStatus
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnHandle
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
        val job = scope.launch {
            runAndSettle(treeId, parentSessionId, childId, turnHandle, completion, settle)
        }
        mutex.withLock {
            activeByChild[childId] = ActiveChild(treeId, parentSessionId, childId, turnHandle, job, completion)
        }
        return SubagentRunHandle(spawn, turnHandle, completion)
    }

    suspend fun completionFor(childSessionId: SessionId): CompletableDeferred<SubagentReport>? =
        mutex.withLock { activeByChild[childSessionId]?.completion }

    suspend fun isActive(childSessionId: SessionId): Boolean =
        mutex.withLock { activeByChild[childSessionId]?.job?.isActive == true }

    /** Interrupts, awaits turn exit, cancels, and joins an active child job before returning (cancellation-safe). */
    suspend fun cancelAndJoin(childSessionId: SessionId) = withContext(NonCancellable) {
        val entry = mutex.withLock { activeByChild[childSessionId] } ?: return@withContext
        runCatching { entry.turnHandle.interrupt() }
        runCatching { entry.turnHandle.await() }
        entry.job.cancel()
        runCatching { entry.job.join() }
    }

    suspend fun cancelAndJoinChildrenOf(parentSessionId: SessionId) = withContext(NonCancellable) {
        val entries = mutex.withLock { activeByChild.values.filter { it.parentSessionId == parentSessionId } }
        entries.forEach { entry -> runCatching { entry.turnHandle.interrupt() } }
        entries.forEach { entry -> runCatching { entry.turnHandle.await() } }
        entries.forEach { entry -> entry.job.cancel() }
        entries.forEach { entry -> runCatching { entry.job.join() } }
    }

    suspend fun cancelAndJoinAll() = withContext(NonCancellable) {
        val entries = mutex.withLock { activeByChild.values.toList() }
        entries.forEach { entry -> runCatching { entry.turnHandle.interrupt() } }
        entries.forEach { entry -> runCatching { entry.turnHandle.await() } }
        entries.forEach { entry -> entry.job.cancel() }
        entries.forEach { entry -> runCatching { entry.job.join() } }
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
            val result = turnHandle.await()
            toSettleRequest(treeId, parentSessionId, childId, result)
        } catch (_: CancellationException) {
            SubagentSettleRequest(
                treeId = treeId, parentSessionId = parentSessionId, childSessionId = childId,
                status = SubagentReportStatus.CANCELLED, rawOutput = "Cancelled", summaryHint = "Cancelled", errorMessage = "Cancelled",
            )
        } catch (t: Throwable) {
            val msg = t.message ?: t::class.simpleName ?: "Subagent failed"
            SubagentSettleRequest(
                treeId = treeId, parentSessionId = parentSessionId, childSessionId = childId,
                status = SubagentReportStatus.FAILED, rawOutput = msg, summaryHint = msg, errorMessage = msg,
            )
        }
        withContext(NonCancellable) {
            try {
                val report = settle(req)
                completion.complete(report)
            } catch (t: Throwable) {
                completion.completeExceptionally(t)
            } finally {
                mutex.withLock { activeByChild.remove(childId) }
            }
        }
    }

    private fun toSettleRequest(
        treeId: TreeId,
        parentSessionId: SessionId,
        childId: SessionId,
        result: cc.noharry.agent.session.TurnResult,
    ): SubagentSettleRequest = when (result.status) {
        TurnStatus.COMPLETED -> SubagentSettleRequest(
            treeId, parentSessionId, childId, SubagentReportStatus.COMPLETED,
            rawOutput = result.finalResponse, usage = result.usage,
        )
        TurnStatus.INTERRUPTED -> {
            val msg = result.error?.message ?: "Interrupted"
            SubagentSettleRequest(
                treeId, parentSessionId, childId, SubagentReportStatus.CANCELLED,
                rawOutput = msg, summaryHint = msg, usage = result.usage, errorMessage = msg,
            )
        }
        TurnStatus.FAILED, TurnStatus.WAITING_FOR_ANSWER -> {
            val msg = listOfNotNull(result.error?.code, result.error?.message).joinToString(": ").ifBlank { result.status.name }
            SubagentSettleRequest(
                treeId, parentSessionId, childId, SubagentReportStatus.FAILED,
                rawOutput = msg, summaryHint = msg, usage = result.usage, errorMessage = msg,
            )
        }
    }
}
