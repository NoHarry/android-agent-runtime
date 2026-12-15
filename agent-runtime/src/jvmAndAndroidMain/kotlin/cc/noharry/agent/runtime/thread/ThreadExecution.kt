@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.thread

import cc.noharry.agent.InputOrigin
import cc.noharry.agent.TurnError
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.kernel.core.tools.InputOriginState
import cc.noharry.agent.spi.PostUserInputRequest
import cc.noharry.agent.spi.PostUserInputResult
import cc.noharry.agent.runtime.log.ThreadLogs
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Shared by handles and runtime instances that use one durable storage root ([forRoot]): each thread's execution slot
 * (its active turn, its generation, whether it is being deleted) and the admission of turns.
 */
internal class ThreadCoordination {
    val lock = Any()
    private val slots = mutableMapOf<String, ThreadExecutionSlot>()
    val admission = ThreadAdmission(this)
    fun slot(id: String): ThreadExecutionSlot = synchronized(lock) { slots.getOrPut(id) { ThreadExecutionSlot() } }
    fun activeThreads(): Set<String> = synchronized(lock) { slots.filterValues { it.active != null }.keys.toSet() }

    companion object {
        private val roots = ConcurrentHashMap<String, ThreadCoordination>()
        private val memory = java.util.WeakHashMap<ThreadLogs, ThreadCoordination>()

        /** Facades sharing one memory log store share admission and deletion generations too. */
        fun forStore(logs: ThreadLogs): ThreadCoordination = logs.root?.let(::forRoot)
            ?: synchronized(memory) { memory.getOrPut(logs) { ThreadCoordination() } }

        /** The coordination of [root] in this process; one of its own for a runtime without storage. */
        fun forRoot(root: File?): ThreadCoordination = root?.canonicalFile?.path?.let { roots.getOrPut(it) { ThreadCoordination() } } ?: ThreadCoordination()
    }
}

internal class ThreadExecutionSlot {
    val deletionMutex = Mutex()
    /** Incremented under coordination.lock before a released ticket can be replaced. */
    var completionVersion = 0L
    @Volatile var generation = 0L
    @Volatile var deleting = false
    /** Briefly held by idle-empty deletion to pause new turn grants without rejecting them (V3). Under coordination.lock. */
    @Volatile var idleDeletePending = false
    @Volatile var active: ActiveThreadTurn? = null
    /** Diagnostics admitted before deletion finish materializing before their log may be removed. Under coordination.lock. */
    var readers = 0
    var readersDrained = kotlinx.coroutines.CompletableDeferred(Unit)
}

internal class ActiveThreadTurn(
    val id: String,
    val options: ThreadOptions,
    val owner: DefaultThreadRuntime,
    val generation: Long,
    initialOrigin: InputOrigin? = null,
) {
    private val steeringMutex = Mutex()
    private val receivedInputs = linkedMapOf<String, PostUserInputRequest>()
    val executionId: String = java.util.UUID.randomUUID().toString()
    val approvalState = cc.noharry.agent.spi.ApprovalPolicyState(options.approvalPolicy ?: cc.noharry.agent.ApprovalPolicy.ASK)
    val inputOriginState = InputOriginState(initialOrigin)
    val effectiveOrigin: InputOrigin? get() = inputOriginState.current()
    var job: Job? = null
    /** The turn's events as its span's records apply ([LiveTurn]), and their way to the collector. */
    @Volatile var live: LiveTurn? = null
    @Volatile var mailbox: ThreadEventMailbox? = null
    @Volatile var approval: ThreadApproval? = null
    /** The turn's span of the thread's log, once it is open (`docs/design/log-as-source-detail.md` 2.3). */
    @Volatile var log: cc.noharry.agent.runtime.log.TurnLog? = null
    /** Web hosts the person approved in this turn; see [automaticApproval]. */
    val approvedThisTurn: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** How the turn ended, as its run told it; the first end counts. */
    @Volatile var end: TurnEnd? = null
    /** The text each steering input was shown as ([cc.noharry.agent.SteerOptions.shown]), by its request id. */
    val steeringShown: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()
    @Volatile var finalizing = false
    @Volatile var cancellation: TurnError? = null
        private set
    /** Completed after span finalization, active-slot clearing, and admission release. */
    val done = kotlinx.coroutines.CompletableDeferred<Unit>()

    fun handle(threadId: String): cc.noharry.agent.TurnHandle =
        cc.noharry.agent.TurnHandle(threadId, id, executionId, generation)

    fun matches(threadId: String, handle: cc.noharry.agent.TurnHandle): Boolean =
        handle.threadId == threadId &&
            handle.generation == generation &&
            id == handle.turnId &&
            executionId == handle.executionId

    /**
     * Posts steering input to the turn's run. An input the run accepts is durable in the turn's span (`input.received`)
     * before this returns (F6); when the span cannot commit it, the post is refused with `STORAGE_FAILED` and the turn
     * stops at its next flush point.
     */
    suspend fun postInput(request: PostUserInputRequest): PostUserInputResult = steeringMutex.withLock {
        if (finalizing) return@withLock PostUserInputResult.RunNotActive
        val result = owner.engine.postUserInput(request)
        if (result == PostUserInputResult.Accepted || result == PostUserInputResult.Duplicate) {
            receivedInputs.getOrPut(request.requestId) { request }
        }
        if (result == PostUserInputResult.Accepted) {
            try {
                log?.flush()
            } catch (_: cc.noharry.agent.runtime.log.LogFailedException) {
                return@withLock PostUserInputResult.Rejected(STORAGE_FAILED)
            }
        }
        result
    }

    /** Finalization waits for accepted posts to record their receipts before publishing its terminal snapshot. */
    suspend fun acceptedInputs(): List<PostUserInputRequest> = steeringMutex.withLock { receivedInputs.values.toList() }

    fun cancel(error: TurnError = TurnError("INTERRUPTED", "The turn was interrupted.")) {
        synchronized(this) {
            if (cancellation == null || error.code == "THREAD_DELETED") cancellation = error
        }
        approval?.cancel()
        job?.cancel()
    }
}

private const val STORAGE_FAILED = "STORAGE_FAILED"

/** Preserved across hook dispatch and timeout scopes to reject deletion that would await its own admission ticket. */
internal class ThreadExecutionContext(
    private val coordination: ThreadCoordination,
    private val threadId: String,
    private val turn: ActiveThreadTurn,
) : AbstractCoroutineContextElement(Key) {
    fun retainCredentials() = turn.owner.logs.retainCredentials()

    fun ownsActiveTurn(target: ThreadCoordination, targetThreadId: String): Boolean =
        coordination === target && threadId == targetThreadId && target.slot(targetThreadId).active === turn

    fun activeThreadIn(target: ThreadCoordination): String? = threadId.takeIf { ownsActiveTurn(target, it) }

    companion object Key : CoroutineContext.Key<ThreadExecutionContext>
}
