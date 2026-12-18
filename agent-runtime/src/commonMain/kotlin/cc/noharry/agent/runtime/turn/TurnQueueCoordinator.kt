@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.InputPart
import cc.noharry.agent.SteerResult
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.session.CompactionStrategy
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionSteerOptions
import cc.noharry.agent.session.ToolOutcomeListener
import cc.noharry.agent.session.ToolPolicyEvaluator
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.session.TurnResult
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.SessionRunConflictPolicy
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.runtime.session.SessionDirectory
import cc.noharry.agent.runtime.session.TreeCoordinator
import cc.noharry.agent.runtime.session.TreePin
import cc.noharry.agent.runtime.session.KernelEvent
import cc.noharry.agent.runtime.tools.OperationReconciler
import cc.noharry.agent.runtime.tools.ToolDispatcher
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.OperationId
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class PendingSteerAck(val steer: QueuedSteer, val ack: CompletableDeferred<SteerResult>)

internal class ActiveTurn(
    val turnId: TurnId,
    val idempotencyKey: String?,
    val inputDigest: String,
    val handle: DefaultTurnHandle,
    val steerChannel: Channel<PendingSteerAck>,
    val committedSteers: Channel<QueuedSteer>,
    val interruptSignal: CompletableDeferred<String>,
    val doneSignal: CompletableDeferred<Unit>,
)

internal class QueuedTurn(
    val sessionId: SessionId,
    val treeId: TreeId,
    val pin: TreePin,
    val input: TurnInput,
    val options: TurnOptions,
    val binding: TurnExecutionBinding?,
    val active: ActiveTurn,
    val plan: PersistedAdmissionPlan.Admit,
)

internal class SessionTurnQueue(
    val treeId: TreeId,
    val isChild: Boolean = false,
) {
    var running: ActiveTurn? = null
    val waiting: ArrayDeque<QueuedTurn> = ArrayDeque()

    fun isActive(): Boolean = running != null || waiting.isNotEmpty()

    fun activeTurnIds(): Set<TurnId> = buildSet {
        running?.let { add(it.turnId) }
        waiting.forEach { add(it.active.turnId) }
    }
}

internal sealed interface QueueAdmissionOutcome {
    data class Reused(val handle: DefaultTurnHandle) : QueueAdmissionOutcome
    data class Enqueued(
        val queued: QueuedTurn,
        val superseded: List<QueuedTurn>,
        val startImmediately: Boolean,
    ) : QueueAdmissionOutcome
}

internal class TurnExecCtx(
    val pin: TreePin,
    val active: ActiveTurn,
    val handle: DefaultTurnHandle,
    val prefix: CapturedPrefix,
    val modelClient: ModelClient,
    val modelConcurrency: ProviderConcurrencyDeclaration?,
    val modelRef: ModelRef?,
    val reasoningEffort: String? = null,
    val toolDispatcher: ToolDispatcher,
    val toolPolicyEvaluator: ToolPolicyEvaluator?,
    val compactionStrategy: CompactionStrategy?,
    val completionHooks: List<CompletionHook>,
    val toolOutcomeListeners: List<ToolOutcomeListener>,
    val reconciler: OperationReconciler,
    baseOpSeq: Long,
) {
    private var opSeq: Long = baseOpSeq
    var compactionWatermarkRawCount: Int = 0
    var compactedPrefix: List<ModelMessage>? = null
    fun nextOpSeq(): Long = ++opSeq
}

/** Pure queue, steer-channel, and conflict-policy helpers for [TurnEngine]. */
internal object TurnQueueHelpers {
    fun admitIntoQueue(
        q: SessionTurnQueue,
        sessionId: SessionId,
        treeId: TreeId,
        pin: TreePin,
        input: TurnInput,
        options: TurnOptions,
        binding: TurnExecutionBinding?,
        admit: PersistedAdmissionPlan.Admit,
        scope: CoroutineScope,
    ): QueueAdmissionOutcome {
        findInMemoryDuplicate(q, admit.idempotencyKey, admit.inputDigest)?.let { return QueueAdmissionOutcome.Reused(it) }
        val superseded = applyConflictPolicy(q, sessionId, options.onConflict)
        val queued = buildQueuedTurn(sessionId, treeId, pin, input, options, binding, admit, scope)
        val startNow = q.running == null
        if (startNow) q.running = queued.active else q.waiting.addLast(queued)
        return QueueAdmissionOutcome.Enqueued(queued, superseded, startNow)
    }

    suspend fun enqueueSteer(active: ActiveTurn, input: TurnInput, options: SessionSteerOptions): SteerResult {
        if (active.doneSignal.isCompleted) return SteerResult.NOT_RUNNING
        val text = input.parts.filterIsInstance<InputPart.Text>().joinToString("\n") { it.text }.trim()
        if (text.isBlank()) return SteerResult.EMPTY_INPUT
        val reqId = options.requestId ?: "steer-${randomHex8()}"
        val queued = QueuedSteer(reqId, text, options.answering ?: input.answering, options.shown ?: input.shown)
        val ack = CompletableDeferred<SteerResult>()
        if (active.steerChannel.trySend(PendingSteerAck(queued, ack)).isFailure) return SteerResult.NOT_RUNNING
        return ack.await()
    }

    fun rejectRemainingSteers(active: ActiveTurn) {
        active.steerChannel.close()
        while (true) {
            val next = active.steerChannel.tryReceive().getOrNull() ?: break
            next.ack.complete(SteerResult.NOT_RUNNING)
        }
    }

    suspend fun cancelQueuedTurn(queued: QueuedTurn, reason: String) = withContext(NonCancellable) {
        rejectRemainingSteers(queued.active)
        queued.active.committedSteers.close()
        queued.pin.release()
        val err = TurnError("INTERRUPTED", reason, recoverable = true)
        val result = TurnResult(queued.active.turnId, TurnStatus.INTERRUPTED, "", emptyList(), error = err)
        queued.active.handle.publish(TurnEvent.TurnCompleted(result))
        queued.active.handle.complete(result)
        queued.active.doneSignal.complete(Unit)
    }

    fun launchSteerCommitter(
        scope: CoroutineScope,
        initial: TurnState,
        exec: TurnExecCtx,
        commitOp: suspend (TurnState, List<KernelEvent>, DurabilityMode, TurnExecCtx, OperationId, String?) -> Long,
    ): Job = scope.launch {
        for (pending in exec.active.steerChannel) {
            val steer = pending.steer
            val ev = KernelEvent.SteerReceived(initial.turnId, steer.requestId, steer.text, steer.answering, steer.shown)
            val opId = OperationId("steer:${initial.turnId.value}:${steer.requestId}")
            val committed = try {
                commitOp(initial, listOf(ev), DurabilityMode.BARRIER_SYNC, exec, opId, null)
                true
            } catch (c: CancellationException) {
                pending.ack.complete(SteerResult.NOT_RUNNING)
                throw c
            } catch (_: Throwable) {
                false
            }
            if (committed) {
                exec.active.committedSteers.trySend(steer)
                pending.ack.complete(SteerResult.ACCEPTED)
            } else {
                pending.ack.complete(SteerResult.NOT_RUNNING)
            }
        }
    }

    suspend fun stopSteerCommitter(active: ActiveTurn, committer: Job) {
        active.steerChannel.close()
        committer.join()
        rejectRemainingSteers(active)
    }

    suspend fun finalizeTurnResult(
        state: TurnState,
        exec: TurnExecCtx,
        directory: SessionDirectory,
        coordinator: TreeCoordinator,
        emitBoth: suspend (SessionId, DefaultTurnHandle, TurnEvent) -> Unit,
    ): TurnResult {
        val projected = directory.project(state.sessionId)
        val turnItems = projected.items.filter { it.turnId == state.turnId }
        val status = state.finalStatus ?: TurnStatus.COMPLETED
        val summary = exec.reconciler.completionSummary(interrupted = status == TurnStatus.INTERRUPTED, failed = status == TurnStatus.FAILED)
        val result = TurnResult(
            turnId = state.turnId, status = status, finalResponse = coordinator.redactor.redactHostView(state.proposedFinalText),
            items = turnItems, usage = state.usage, error = state.error, completion = summary,
        )
        val terminalEvent = if (status == TurnStatus.FAILED && state.error != null) TurnEvent.TurnFailed(state.turnId, state.error) else TurnEvent.TurnCompleted(result)
        emitBoth(state.sessionId, exec.handle, terminalEvent)
        return result
    }

    suspend fun failBeforeStart(
        state: TurnState,
        queued: QueuedTurn,
        code: String,
        message: String,
        commitOp: suspend (TurnState, List<KernelEvent>, DurabilityMode, TurnExecCtx, OperationId, String?) -> Long,
        directory: SessionDirectory,
        coordinator: TreeCoordinator,
        emitBoth: suspend (SessionId, DefaultTurnHandle, TurnEvent) -> Unit,
    ): TurnResult {
        val redactedMsg = coordinator.redactor.redactHostView(message)
        val err = TurnError(code, redactedMsg, recoverable = false)
        val inputText = TurnAdmission.extractInputText(queued.input)
        val started = KernelEvent.TurnStarted(state.turnId, state.spanId, inputText, queued.input.shown)
        val finished = KernelEvent.TurnFinished(
            turnId = state.turnId, spanId = state.spanId, status = TurnStatus.FAILED, finalResponse = "",
            errorCode = code, errorMessage = redactedMsg, recoverable = false,
            outcome = cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome.FAILED,
        )
        val opId = if (queued.plan.idempotencyKey != null) {
            OperationId("turn-start:${state.sessionId.value}:${queued.plan.idempotencyKey}")
        } else {
            OperationId("turn:${state.turnId.value}:${state.spanId}:1")
        }
        val stubCtx = TurnExecCtx(
            pin = queued.pin, active = queued.active, handle = queued.active.handle,
            prefix = CapturedPrefix("", emptyList()), modelClient = dummyModelClient, modelConcurrency = null,
            modelRef = null, toolDispatcher = ToolDispatcher(emptyList()), toolPolicyEvaluator = null,
            compactionStrategy = null, completionHooks = emptyList(), toolOutcomeListeners = emptyList(),
            reconciler = OperationReconciler(), baseOpSeq = queued.plan.baseOpSeq,
        )
        commitOp(state, listOf(started, finished), DurabilityMode.BARRIER_SYNC, stubCtx, opId, queued.plan.idempotencyKey?.let { queued.plan.inputDigest })
        emitBoth(state.sessionId, queued.active.handle, TurnEvent.TurnStarted(state.sessionId, state.turnId))
        val result = TurnResult(
            turnId = state.turnId, status = TurnStatus.FAILED, finalResponse = "",
            items = directory.project(state.sessionId).items.filter { it.turnId == state.turnId },
            error = err,
        )
        emitBoth(state.sessionId, queued.active.handle, TurnEvent.TurnFailed(state.turnId, err))
        return result
    }

    private val dummyModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: cc.noharry.agent.spi.model.ModelRequest) = kotlinx.coroutines.flow.emptyFlow<cc.noharry.agent.spi.model.ModelEvent>()
    }

    suspend fun handleUnexpectedFailure(
        sessionId: SessionId,
        turnId: TurnId,
        error: Throwable,
        handle: DefaultTurnHandle,
        coordinator: TreeCoordinator,
        emitBoth: suspend (SessionId, DefaultTurnHandle, TurnEvent) -> Unit,
    ) {
        val err = TurnError("TURN_INTERNAL_ERROR", coordinator.redactor.redactHostView(error.message ?: error::class.simpleName ?: "Error"), false)
        val result = TurnResult(turnId, TurnStatus.FAILED, "", emptyList(), error = err)
        emitBoth(sessionId, handle, TurnEvent.TurnFailed(turnId, err))
        handle.complete(result)
    }

    private fun findInMemoryDuplicate(
        q: SessionTurnQueue,
        idempotencyKey: String?,
        inputDigest: String,
    ): DefaultTurnHandle? {
        if (idempotencyKey == null) return null
        val candidates = buildList {
            q.running?.let(::add)
            q.waiting.forEach { add(it.active) }
        }
        val hit = candidates.firstOrNull { it.idempotencyKey == idempotencyKey } ?: return null
        if (hit.inputDigest != inputDigest) {
            throw IllegalStateException("Idempotency conflict: request '$idempotencyKey' already admitted with different input.")
        }
        return hit.handle
    }

    private fun applyConflictPolicy(
        q: SessionTurnQueue,
        sessionId: SessionId,
        policy: SessionRunConflictPolicy?,
    ): List<QueuedTurn> {
        val active = q.running
        if (active == null && q.waiting.isEmpty()) return emptyList()
        return when (policy) {
            SessionRunConflictPolicy.RESUME_CURRENT ->
                throw IllegalStateException("Session '${sessionId.value}' is busy with active turn '${active?.turnId?.value}'.")
            SessionRunConflictPolicy.CANCEL_AND_REPLACE -> {
                active?.interruptSignal?.complete("Superseded by new turn")
                emptyList()
            }
            SessionRunConflictPolicy.REPLACE_LATEST -> {
                active?.interruptSignal?.complete("Superseded by new turn")
                q.waiting.toList().also { q.waiting.clear() }
            }
            else -> emptyList()
        }
    }

    private fun buildQueuedTurn(
        sessionId: SessionId,
        treeId: TreeId,
        pin: TreePin,
        input: TurnInput,
        options: TurnOptions,
        binding: TurnExecutionBinding?,
        admit: PersistedAdmissionPlan.Admit,
        scope: CoroutineScope,
    ): QueuedTurn {
        val steerCh = Channel<PendingSteerAck>(Channel.UNLIMITED)
        val committedCh = Channel<QueuedSteer>(Channel.UNLIMITED)
        val interrupt = CompletableDeferred<String>()
        val done = CompletableDeferred<Unit>()
        lateinit var active: ActiveTurn
        val handle = DefaultTurnHandle(
            id = admit.turnId,
            observerScope = scope,
            onSteer = { steerInput, steerOpts -> enqueueSteer(active, steerInput, steerOpts) },
            onInterrupt = { interrupt.complete("Interrupted by caller") },
        )
        active = ActiveTurn(admit.turnId, admit.idempotencyKey, admit.inputDigest, handle, steerCh, committedCh, interrupt, done)
        return QueuedTurn(sessionId, treeId, pin, input, options, binding, active, admit)
    }
}

internal fun randomHex8(): String {
    val chars = "0123456789abcdef"
    val bytes = Random.Default.nextBytes(8)
    val out = CharArray(16)
    for (i in bytes.indices) {
        val v = bytes[i].toInt() and 0xFF
        out[i * 2] = chars[v ushr 4]
        out[i * 2 + 1] = chars[v and 0x0F]
    }
    return out.concatToString()
}
