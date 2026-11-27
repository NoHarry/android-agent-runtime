@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent

import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.reliability.*

/**
 * Advanced diagnostic records, separate from the stable conversation API. A turn's run state, result, handoff and trace
 * are its latest execution's. The session log reads are the thread's records as [SessionEvent]s
 * (`docs/design/log-as-source-detail.md` 1.12): [querySessionEvents] selects them, [replaySessionEvents] gives every
 * span of a turn, [subscribeSessionEvents] every record appended to the thread's log from now on (the log made later
 * included), on a thread of the store's own.
 *
 * Execution inspection ([getRunState], [getRuntimeResult], [getRuntimeHandoff], [getRuntimeTraceEvents] and
 * [getRuntimeEvidence]) remains best-effort during and after close: unavailable state is null or empty, while
 * available engine caches or a store shared by another runtime can still supply it. Session-record reads and
 * [logStatus] require an open runtime owner.
 */
@ExperimentalAgentRuntimeApi
interface RuntimeDiagnostics {
    suspend fun getRunState(threadId: String, turnId: String): RuntimeRunSnapshot?
    suspend fun getRuntimeResult(threadId: String, turnId: String): RuntimeResult?
    suspend fun getRuntimeHandoff(threadId: String, turnId: String): RuntimeHandoff?
    suspend fun getRuntimeEvidence(evidenceId: String): RuntimeEvidence?
    suspend fun getRuntimeTraceEvents(threadId: String, turnId: String): List<RuntimeTraceEvent>
    suspend fun querySessionEvents(query: SessionEventQuery): List<SessionEvent>
    suspend fun replaySessionEvents(threadId: String, turnId: String): List<SessionEvent>
    suspend fun logStatus(threadId: String): ThreadLogStatus
    fun subscribeSessionEvents(threadId: String, listener: (SessionEvent) -> Unit): AutoCloseable
    /**
     * Every record appended from now on, including newly created threads and the host stream (empty thread id).
     * Records stay ordered within each log; queued records from before this subscription are excluded.
     */
    fun subscribeAllSessionEvents(listener: (SessionEvent) -> Unit): AutoCloseable =
        throw UnsupportedOperationException("This diagnostics implementation does not support all-log subscriptions.")
}
