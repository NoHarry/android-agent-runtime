package cc.noharry.agent.runtime.thread

import cc.noharry.agent.TurnErrorCodes
import cc.noharry.agent.kernel.core.state.SessionRunSchedulerConfig
import cc.noharry.agent.spi.SessionRunConflictPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/** One queue accounts for both occupied threads and exhausted runtime capacity. All transitions share the store lock. */
internal class ThreadAdmission(
    private val coordination: ThreadCoordination,
) {
    private val owners = linkedMapOf<DefaultThreadRuntime, SessionRunSchedulerConfig>()
    private val active = linkedMapOf<String, ThreadTicket>()
    private val queued = mutableListOf<ThreadTicket>()
    private val drains = mutableMapOf<String, CompletableDeferred<Unit>>()

    fun register(owner: DefaultThreadRuntime, config: SessionRunSchedulerConfig) = synchronized(coordination.lock) {
        owners[owner] = config
    }

    fun unregister(owner: DefaultThreadRuntime) = synchronized(coordination.lock) {
        owners.remove(owner)
        queued.filter { it.owner === owner }.forEach { rejectQueued(it, TurnErrorCodes.RUNTIME_CLOSED, "Runtime is closed.") }
        drain()
    }

    fun owners(): List<DefaultThreadRuntime> = synchronized(coordination.lock) { owners.keys.toList() }

    /** A null result asks the caller to repeat its finished-turn lookup before preempting anyone. */
    suspend fun enter(
        owner: DefaultThreadRuntime,
        threadId: String,
        generation: Long,
        policy: SessionRunConflictPolicy? = null,
        turnId: String? = null,
        expectedGeneration: Long? = null,
        observedVersion: Long? = null,
    ): ThreadAdmissionResult? {
        val ticket = ThreadTicket(owner, threadId, generation, expectedGeneration, turnId)
        val activeTurnToCancel = synchronized(coordination.lock) {
            val slot = coordination.slot(threadId)
            // Check deletion and generation first. A retry must never look for the id in a replacement thread.
            validatePreconditions(ticket, slot, policy)?.let { return it }
            if (policy == SessionRunConflictPolicy.REPLACE_LATEST || policy == SessionRunConflictPolicy.CANCEL_AND_REPLACE) {
                if (slot.completionVersion != checkNotNull(observedVersion)) return null
            }
            enqueue(ticket, slot, policy)
        }
        activeTurnToCancel?.cancel()
        return try {
            ticket.result.await()
        } catch (cancelled: CancellationException) {
            release(ticket)
            throw cancelled
        }
    }

    private fun enqueue(
        ticket: ThreadTicket,
        slot: ThreadExecutionSlot,
        policy: SessionRunConflictPolicy?,
    ): ActiveThreadTurn? {
        if (isDuplicateActiveTurn(ticket, slot)) {
            enqueueStandard(ticket)
            return null
        }
        return when (policy) {
            SessionRunConflictPolicy.REPLACE_LATEST -> enqueueReplaceLatest(ticket, slot)
            SessionRunConflictPolicy.CANCEL_AND_REPLACE -> enqueueCancelAndReplace(ticket, slot)
            SessionRunConflictPolicy.RESUME_CURRENT,
            SessionRunConflictPolicy.QUEUE_NEW,
            null,
            -> {
                enqueueStandard(ticket)
                null
            }
        }
    }

    private fun validatePreconditions(
        ticket: ThreadTicket,
        slot: ThreadExecutionSlot,
        policy: SessionRunConflictPolicy?,
    ): ThreadAdmissionResult.Rejected? {
        if (ticket.owner !in owners) return rejected(TurnErrorCodes.RUNTIME_CLOSED, "Runtime is closed.")
        val expected = ticket.expectedGeneration
        if (expected != null && (slot.deleting || slot.generation != expected || ticket.generation != expected)) {
            return rejected(
                TurnErrorCodes.GENERATION_MISMATCH,
                "Thread generation $expected does not match current generation.",
                recoverable = false,
            )
        }
        if (slot.deleting || slot.generation != ticket.generation) {
            return rejected(TurnErrorCodes.THREAD_DELETED, "Thread was deleted.")
        }
        if (policy == SessionRunConflictPolicy.RESUME_CURRENT && ticket.threadId in active && !isDuplicateActiveTurn(ticket, slot)) {
            return rejected(
                TurnErrorCodes.THREAD_BUSY,
                "The thread already has an active turn. Use steer or queue another turn.",
            )
        }
        return null
    }

    private fun isDuplicateActiveTurn(ticket: ThreadTicket, slot: ThreadExecutionSlot): Boolean {
        val turnId = ticket.turnId ?: return false
        val activeTicket = active[ticket.threadId] ?: return false
        val activeTurnId = activeTicket.turnId ?: slot.active?.takeIf { it.generation == ticket.generation }?.id
        return activeTicket.generation == ticket.generation && activeTurnId == turnId
    }

    private fun enqueueStandard(ticket: ThreadTicket) {
        when {
            canStart(ticket) -> grant(ticket)
            queued.count { it.threadId == ticket.threadId } >= perThreadLimit() ->
                ticket.result.complete(rejected(TurnErrorCodes.SESSION_QUEUE_FULL, "Thread turn queue is full."))
            queued.size >= globalQueueLimit() ->
                ticket.result.complete(rejected(TurnErrorCodes.RUNTIME_BUSY, "Runtime turn queue is full."))
            else -> queued += ticket
        }
    }

    private fun enqueueCancelAndReplace(ticket: ThreadTicket, slot: ThreadExecutionSlot): ActiveThreadTurn? {
        if (canStart(ticket)) {
            grant(ticket)
            return null
        }
        if (queued.count { it.threadId == ticket.threadId } >= perThreadLimit()) {
            ticket.result.complete(rejected(TurnErrorCodes.SESSION_QUEUE_FULL, "Thread turn queue is full."))
            return null
        }
        if (queued.size >= globalQueueLimit()) {
            ticket.result.complete(rejected(TurnErrorCodes.RUNTIME_BUSY, "Runtime turn queue is full."))
            return null
        }
        queued += ticket
        return cancelActiveFor(ticket, slot)
    }

    private fun enqueueReplaceLatest(ticket: ThreadTicket, slot: ThreadExecutionSlot): ActiveThreadTurn? {
        val evictable = queued.filter { it.threadId == ticket.threadId }
        val firstEvictedIndex = queued.indexOfFirst { it.threadId == ticket.threadId }
        val effectiveGlobalQueued = queued.size - evictable.size
        val canStartNow = canStart(ticket)
        if (!canStartNow) {
            if (perThreadLimit() <= 0) {
                ticket.result.complete(rejected(TurnErrorCodes.SESSION_QUEUE_FULL, "Thread turn queue is full."))
                return null
            }
            if (effectiveGlobalQueued >= globalQueueLimit()) {
                ticket.result.complete(rejected(TurnErrorCodes.RUNTIME_BUSY, "Runtime turn queue is full."))
                return null
            }
        }
        evictable.forEach { old ->
            rejectQueued(old, TurnErrorCodes.TURN_SUPERSEDED, "Turn was superseded by a newer request.", recoverable = false)
        }
        if (canStartNow) {
            grant(ticket)
            return null
        }
        val insertAt = when {
            ticket.threadId in active -> 0
            firstEvictedIndex >= 0 -> firstEvictedIndex.coerceAtMost(queued.size)
            else -> queued.size
        }
        queued.add(insertAt, ticket)
        return cancelActiveFor(ticket, slot)
    }

    private fun cancelActiveFor(ticket: ThreadTicket, slot: ThreadExecutionSlot): ActiveThreadTurn? {
        val activeTicket = active[ticket.threadId] ?: return null
        activeTicket.cancelledBeforeStart = true
        return slot.active?.takeIf { it.generation == ticket.generation }
    }

    fun release(ticket: ThreadTicket) = synchronized(coordination.lock) {
        queued.remove(ticket)
        if (active[ticket.threadId] === ticket) {
            active.remove(ticket.threadId)
            coordination.slot(ticket.threadId).completionVersion++
            drains.remove(ticket.threadId)?.complete(Unit)
        }
        drain()
    }

    fun invalidate(threadId: String): CompletableDeferred<Unit> = synchronized(coordination.lock) {
        queued.filter { it.threadId == threadId }.forEach { ticket ->
            if (ticket.expectedGeneration != null) {
                rejectQueued(
                    ticket,
                    TurnErrorCodes.GENERATION_MISMATCH,
                    "Thread generation ${ticket.expectedGeneration} does not match current generation.",
                    recoverable = false,
                )
            } else {
                rejectQueued(ticket, TurnErrorCodes.THREAD_DELETED, "Thread was deleted.")
            }
        }
        if (threadId !in active) CompletableDeferred(Unit)
        else drains.getOrPut(threadId) { CompletableDeferred() }
    }

    fun queuedCount(threadId: String? = null): Int = synchronized(coordination.lock) {
        if (threadId == null) queued.size else queued.count { it.threadId == threadId }
    }

    /** True iff any runtime on this root has an active or queued turn for [threadId]. */
    fun hasActiveOrQueued(threadId: String): Boolean = synchronized(coordination.lock) {
        threadId in active || queued.any { it.threadId == threadId }
    }

    /** Must be called while holding [ThreadCoordination.lock]. */
    internal fun drainLocked() {
        drain()
    }

    private fun rejectQueued(ticket: ThreadTicket, code: String, message: String, recoverable: Boolean = true) {
        queued.remove(ticket)
        ticket.result.complete(rejected(code, message, recoverable))
    }

    private fun drain() {
        for (ticket in queued.toList()) {
            if (!canStart(ticket)) continue
            queued.remove(ticket)
            grant(ticket)
        }
    }

    private fun canStart(ticket: ThreadTicket): Boolean {
        val slot = coordination.slot(ticket.threadId)
        return ticket.threadId !in active && active.size < activeLimit() && !slot.deleting && !slot.idleDeletePending
    }

    private fun grant(ticket: ThreadTicket) {
        active[ticket.threadId] = ticket
        ticket.result.complete(ThreadAdmissionResult.Granted(ticket))
    }

    private fun activeLimit(): Int = owners.values.minOfOrNull { it.maxActiveSessions } ?: 0
    private fun perThreadLimit(): Int = owners.values.minOf { it.maxQueuedRunsPerSession }
    private fun globalQueueLimit(): Int = owners.values.minOf { it.maxQueuedRunsGlobal }
    private fun rejected(code: String, message: String, recoverable: Boolean = true) =
        ThreadAdmissionResult.Rejected(code, message, recoverable)
}

internal class ThreadTicket(
    val owner: DefaultThreadRuntime,
    val threadId: String,
    val generation: Long,
    val expectedGeneration: Long? = null,
    val turnId: String? = null,
) {
    val result = CompletableDeferred<ThreadAdmissionResult>()
    @Volatile var cancelledBeforeStart: Boolean = false
}

internal sealed interface ThreadAdmissionResult {
    data class Granted(val ticket: ThreadTicket) : ThreadAdmissionResult
    data class Rejected(val code: String, val message: String, val recoverable: Boolean = true) : ThreadAdmissionResult
}
