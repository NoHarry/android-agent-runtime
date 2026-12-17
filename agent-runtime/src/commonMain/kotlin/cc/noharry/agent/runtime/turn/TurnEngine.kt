@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.tools.ProviderConcurrencyLimiter
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.SessionCursor
import cc.noharry.agent.session.SessionEvent
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.ToolOutcomeEvent
import cc.noharry.agent.session.ToolOutcomeListener
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.session.TurnHandle
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.session.TurnLifecycleHook
import cc.noharry.agent.session.TurnLifecycleOutcome
import cc.noharry.agent.session.TurnResult
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.SummaryPatch
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.runtime.session.SessionDirectory
import cc.noharry.agent.runtime.session.SessionEventCodec
import cc.noharry.agent.runtime.session.SessionTurnStarter
import cc.noharry.agent.runtime.session.TreeCommitRequest
import cc.noharry.agent.runtime.session.TreeCoordinator
import cc.noharry.agent.runtime.session.TreePin
import cc.noharry.agent.runtime.session.TreePinResult
import cc.noharry.agent.runtime.session.KernelEvent
import cc.noharry.agent.runtime.subagent.SubagentCoordinator
import cc.noharry.agent.runtime.tools.OperationReconciler
import cc.noharry.agent.runtime.tools.RequiredToolProviderException
import cc.noharry.agent.runtime.tools.ToolDispatcher
import cc.noharry.agent.runtime.tools.ToolInitTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Pure-coroutine Ring-1 turn coordinator scheduling per-session turns over [TreeCoordinator] with
 * atomic admission, FIFO queuing, persistent monotonic IDs, deterministic idempotency receipts,
 * per-turn [TurnExecutionBinding], and `NonCancellable` [TurnLifecycleHook] guarantees.
 */
internal class TurnEngine(
    private val coordinator: TreeCoordinator,
    private val directory: SessionDirectory,
    private val defaultModelClient: ModelClient,
    private val defaultToolDispatcher: ToolDispatcher,
    private val promptAssembler: PromptAssembler,
    private val scope: CoroutineScope,
    private val subagents: SubagentCoordinator? = null,
    private val defaultCompletionHooks: List<CompletionHook> = emptyList(),
    private val defaultApprovalPolicy: ApprovalPolicy = ApprovalPolicy.ASK,
    private val defaultBudget: TurnBudget = TurnBudget(),
    private val modelLimiter: ProviderConcurrencyLimiter = ProviderConcurrencyLimiter(),
    private val defaultLifecycleHook: TurnLifecycleHook? = null,
) : SessionTurnStarter {
    private val turnsMutex = Mutex()
    private val queues = hashMapOf<SessionId, SessionTurnQueue>()
    private val executor = TurnEffectExecutor(
        coordinator = coordinator, directory = directory, promptAssembler = promptAssembler,
        modelLimiter = modelLimiter, subagents = subagents,
        commitEvents = ::commitEvents, emitBoth = ::emitBoth,
    )

    override suspend fun startTurn(
        sessionId: SessionId,
        treeId: TreeId,
        input: TurnInput,
        options: TurnOptions,
        binding: TurnExecutionBinding?,
    ): TurnHandle {
        directory.resolveSummaryRecord(sessionId)
        val pin = acquirePinOrThrow(treeId)
        return try {
            admitWithPin(sessionId, treeId, pin, input, options, binding)
        } catch (t: Throwable) {
            withContext(NonCancellable) { pin.release() }
            throw t
        }
    }

    suspend fun interruptSession(sessionId: SessionId, reason: String = "Session interrupted") {
        val (running, dropped) = turnsMutex.withLock {
            val q = queues[sessionId] ?: return
            val cancelled = q.waiting.toList()
            q.waiting.clear()
            q.running to cancelled
        }
        dropped.forEach { TurnQueueHelpers.cancelQueuedTurn(it, reason) }
        running?.interruptSignal?.complete(reason)
        running?.doneSignal?.await()
    }

    suspend fun interruptAll(reason: String = "Runtime shutdown") {
        val (runningList, dropped) = turnsMutex.withLock {
            val runs = queues.values.mapNotNull { it.running }
            val waits = queues.values.flatMap { q -> q.waiting.toList().also { q.waiting.clear() } }
            runs to waits
        }
        dropped.forEach { TurnQueueHelpers.cancelQueuedTurn(it, reason) }
        runningList.forEach { it.interruptSignal.complete(reason) }
        runningList.forEach { it.doneSignal.await() }
    }

    private suspend fun admitWithPin(
        sessionId: SessionId,
        treeId: TreeId,
        pin: TreePin,
        input: TurnInput,
        options: TurnOptions,
        binding: TurnExecutionBinding?,
    ): TurnHandle {
        val inputText = TurnAdmission.extractInputText(input)
        val inMemoryTurnIds = turnsMutex.withLock { queues[sessionId]?.activeTurnIds().orEmpty() }
        val plan = TurnAdmission.inspectPersisted(
            coordinator, pin, treeId, sessionId, options, binding,
            inputText, input.shown, inMemoryTurnIds, subagents,
        )
        if (plan is PersistedAdmissionPlan.AlreadyCompleted) {
            val projected = directory.project(sessionId)
            withContext(NonCancellable) { pin.release() }
            return TurnAdmission.buildCompletedReplayHandle(scope, sessionId, plan.turnId, projected, plan.finished, coordinator.redactor)
        }
        val admit = plan as PersistedAdmissionPlan.Admit
        val outcome = turnsMutex.withLock {
            val q = queues.getOrPut(sessionId) { SessionTurnQueue() }
            TurnQueueHelpers.admitIntoQueue(q, sessionId, treeId, pin, input, options, binding, admit, scope)
        }
        return when (outcome) {
            is QueueAdmissionOutcome.Reused -> {
                withContext(NonCancellable) { pin.release() }
                outcome.handle
            }
            is QueueAdmissionOutcome.Enqueued -> {
                outcome.superseded.forEach { TurnQueueHelpers.cancelQueuedTurn(it, "Superseded by newer turn") }
                if (outcome.startImmediately) scope.launch { runSessionQueue(sessionId, outcome.queued) }
                outcome.queued.active.handle
            }
        }
    }

    private suspend fun runSessionQueue(sessionId: SessionId, first: QueuedTurn) {
        var current: QueuedTurn? = first
        while (current != null) {
            executeQueuedTurn(current)
            current = withContext(NonCancellable) {
                turnsMutex.withLock {
                    val q = queues[sessionId] ?: return@withLock null
                    val next = q.waiting.removeFirstOrNull()
                    if (next != null) { q.running = next.active; next } else { q.running = null; null }
                }
            }
        }
    }

    private suspend fun executeQueuedTurn(queued: QueuedTurn) {
        var completedResult: TurnResult? = null
        var unexpectedError: Throwable? = null
        try {
            completedResult = executeTurn(queued)
        } catch (error: Throwable) {
            unexpectedError = error
        } finally {
            withContext(NonCancellable) {
                TurnQueueHelpers.rejectRemainingSteers(queued.active)
                queued.active.committedSteers.close()
                queued.pin.release()
                queued.active.doneSignal.complete(Unit)
            }
        }
        if (unexpectedError != null) {
            TurnQueueHelpers.handleUnexpectedFailure(queued.sessionId, queued.active.turnId, unexpectedError, queued.active.handle, coordinator, ::emitBoth)
        } else if (completedResult != null) {
            queued.active.handle.complete(completedResult)
        }
    }

    private suspend fun executeTurn(queued: QueuedTurn): TurnResult {
        val lifecycleHook = queued.binding?.turnLifecycleHook ?: defaultLifecycleHook
        val interactive = queued.options.userReachable ?: true
        val turnId = queued.active.turnId
        var outcome = TurnLifecycleOutcome(TurnStatus.INTERRUPTED)
        lifecycleHook?.beforeTurn(queued.sessionId, turnId, interactive)
        return try {
            val result = runTurnBody(queued)
            outcome = TurnLifecycleOutcome(result.status, result.error, result.completion)
            result
        } catch (cancelled: CancellationException) {
            val err = TurnError("CANCELLED", coordinator.redactor.redactHostView(cancelled.message ?: "Turn cancelled"), true)
            outcome = TurnLifecycleOutcome(TurnStatus.INTERRUPTED, err)
            throw cancelled
        } catch (t: Throwable) {
            val err = TurnError("TURN_INTERNAL_ERROR", coordinator.redactor.redactHostView(t.message ?: t::class.simpleName ?: "Error"), false)
            outcome = TurnLifecycleOutcome(TurnStatus.FAILED, err)
            throw t
        } finally {
            withContext(NonCancellable) {
                runCatching { lifecycleHook?.afterTurn(queued.sessionId, turnId, outcome) }
            }
        }
    }

    private suspend fun runTurnBody(queued: QueuedTurn): TurnResult {
        TurnRepair.repairIfNeeded(queued.treeId, queued.sessionId, queued.pin, coordinator, subagents)
        val genesis = directory.readSessionGenesis(queued.sessionId)
        val budget = defaultBudget.copy(
            maxRounds = queued.binding?.maxRounds ?: defaultBudget.maxRounds,
            maxToolCalls = queued.binding?.maxToolCallsPerTurn ?: defaultBudget.maxToolCalls,
        )
        val deadline = TurnAdmission.resolveEffectiveDeadline(coordinator.nowMillis(), queued.binding, defaultBudget.wallClockTimeoutMillis)
        var state = TurnState(
            sessionId = queued.sessionId, treeId = queued.treeId, turnId = queued.active.turnId, spanId = queued.plan.spanId,
            approvalPolicy = TurnAdmission.resolveEffectiveApprovalPolicy(queued.options.approvalPolicy, genesis?.approvalPolicy, defaultApprovalPolicy),
            budget = budget, deadlineEpochMillis = deadline,
        )
        val exec = try {
            buildExecContext(queued, genesis, deadline)
        } catch (err: RequiredToolProviderException) {
            return TurnQueueHelpers.failBeforeStart(state, queued, "MCP_INIT_FAILED", err.message ?: "Required tool provider unavailable.", ::commitWithOpId, directory, coordinator, ::emitBoth)
        } catch (err: ToolInitTimeoutException) {
            return TurnQueueHelpers.failBeforeStart(state, queued, RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, err.message ?: "Turn deadline expired.", ::commitWithOpId, directory, coordinator, ::emitBoth)
        }
        val inputText = TurnAdmission.extractInputText(queued.input)
        val startDecision = commitStartDecision(state, inputText, queued.input.shown, queued.plan, exec)
        emitBoth(queued.sessionId, queued.active.handle, TurnEvent.TurnStarted(queued.sessionId, queued.active.turnId))
        state = startDecision.nextState
        val steerCommitter = TurnQueueHelpers.launchSteerCommitter(scope, state, exec, ::commitWithOpId)
        return try {
            state = driveEffects(state, ArrayDeque(startDecision.effects), exec)
            TurnQueueHelpers.finalizeTurnResult(state, exec, directory, coordinator, ::emitBoth)
        } finally {
            withContext(NonCancellable) { TurnQueueHelpers.stopSteerCommitter(queued.active, steerCommitter) }
        }
    }

    private suspend fun buildExecContext(
        queued: QueuedTurn,
        genesis: KernelEvent.SessionCreated?,
        deadlineEpochMillis: Long?,
    ): TurnExecCtx {
        val binding = queued.binding
        val dispatcher = resolveToolDispatcher(binding)
        dispatcher.ensureInitialized(queued.sessionId, queued.active.turnId, queued.plan.spanId, deadlineEpochMillis)
        val record = directory.resolveSummaryRecord(queued.sessionId)
        val prefix = promptAssembler.captureTurnStartPrefix(
            queued.sessionId, queued.active.turnId, scene = genesis?.scene, workspaceId = record.workspaceId,
            sessionInstructions = genesis?.instructions, contributorsOverride = binding?.contextContributors,
        )
        val hooks = binding?.completionHookFactory?.invoke() ?: defaultCompletionHooks
        val listeners = hooks.filterIsInstance<ToolOutcomeListener>() + listOfNotNull(binding?.toolOutcomeListener)
        val concurrency = binding?.providerConcurrency?.let { cap ->
            if (cap == 1) ProviderConcurrencyDeclaration.serialized() else ProviderConcurrencyDeclaration.threadSafe(cap)
        }
        return TurnExecCtx(
            pin = queued.pin, active = queued.active, handle = queued.active.handle, prefix = prefix,
            modelClient = binding?.modelClient ?: defaultModelClient, modelConcurrency = concurrency,
            modelRef = binding?.modelRef ?: queued.options.model ?: genesis?.model,
            reasoningEffort = binding?.reasoningEffort, toolDispatcher = dispatcher,
            toolPolicyEvaluator = binding?.toolPolicyEvaluator, compactionStrategy = binding?.compactionStrategy,
            completionHooks = hooks, toolOutcomeListeners = listeners, reconciler = OperationReconciler(),
            baseOpSeq = queued.plan.baseOpSeq,
        )
    }

    private fun resolveToolDispatcher(binding: TurnExecutionBinding?): ToolDispatcher {
        val providers = binding?.toolProviders
        val trusts = binding?.providerTrustLevels.orEmpty()
        val requiredIds = binding?.requiredProviderIds.orEmpty()
        if (providers == null && trusts.isEmpty() && requiredIds.isEmpty()) return defaultToolDispatcher
        val defaultTrust = if (providers != null) ToolExecutionTrustLevel.UNTRUSTED_MCP else ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY
        return ToolDispatcher(
            providers = providers ?: defaultToolDispatcher.configuredProviders(),
            limiter = modelLimiter, nowMillis = coordinator.nowMillis,
            providerTrustLevels = trusts, defaultTrustLevel = defaultTrust, requiredProviderIds = requiredIds,
        )
    }

    private suspend fun commitStartDecision(
        state: TurnState,
        inputText: String,
        shown: String?,
        plan: PersistedAdmissionPlan.Admit,
        exec: TurnExecCtx,
    ): TurnDecision {
        val decision = TurnStateMachine.decide(state, TurnCommand.Start(inputText, shown))
        if (decision.eventsToCommit.isNotEmpty()) {
            val opId = if (plan.idempotencyKey != null) {
                OperationId("turn-start:${state.sessionId.value}:${plan.idempotencyKey}")
            } else {
                OperationId("turn:${state.turnId.value}:${state.spanId}:${exec.nextOpSeq()}")
            }
            val digest = if (plan.idempotencyKey != null) plan.inputDigest else null
            commitWithOpId(state, decision.eventsToCommit, decision.durability, exec, opId, digest)
        }
        return decision
    }

    private suspend fun acquirePinOrThrow(treeId: TreeId): TreePin = when (val res = coordinator.acquirePin(treeId)) {
        is TreePinResult.Acquired -> res.pin
        is TreePinResult.Busy -> throw IllegalStateException("Tree '${treeId.value}' is busy (${res.holderHint}).")
        is TreePinResult.Deleted -> throw NoSuchElementException("Tree '${treeId.value}' was deleted.")
        is TreePinResult.Corrupt -> throw IllegalStateException("Tree '${treeId.value}' is corrupt: ${res.reason}")
    }

    private suspend fun driveEffects(initial: TurnState, effects: ArrayDeque<TurnEffect>, exec: TurnExecCtx): TurnState {
        var state = initial
        while (state.phase != TurnPhase.TERMINAL && effects.isNotEmpty()) {
            state = drainCommittedSteers(state, effects, exec)
            if (effects.isEmpty() || state.phase == TurnPhase.TERMINAL) break
            if (exec.active.interruptSignal.isCompleted) {
                val decision = applyAndCommit(state, TurnCommand.InterruptRequested(exec.active.interruptSignal.await()), exec)
                state = decision.nextState; effects.clear(); effects.addAll(decision.effects); continue
            }
            val deadline = state.deadlineEpochMillis
            if (deadline != null && coordinator.nowMillis() >= deadline) {
                val decision = applyAndCommit(state, TurnCommand.BudgetExceeded(RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, "Turn deadline expired."), exec)
                state = decision.nextState; effects.clear(); effects.addAll(decision.effects); continue
            }
            val step = executor.interpret(state, effects.removeFirst(), exec) ?: continue
            if (step.command !is TurnCommand.SteerQueued) state = drainCommittedSteers(state, effects, exec)
            notifyDeniedApprovalIfNeeded(state, step.command, exec)
            val decision = applyAndCommit(state, step.command, exec)
            step.postCommitEvent?.let { emitBoth(state.sessionId, exec.handle, it) }
            state = decision.nextState
            effects.addAll(decision.effects)
        }
        return state
    }

    private suspend fun notifyDeniedApprovalIfNeeded(state: TurnState, cmd: TurnCommand, exec: TurnExecCtx) {
        if (cmd is TurnCommand.ApprovalResolved && !cmd.approved) {
            val pending = state.activeApproval ?: return
            executor.notifyToolOutcome(
                exec,
                ToolOutcomeEvent(
                    sessionId = state.sessionId, turnId = state.turnId, round = state.round,
                    callId = pending.call.callId, toolName = pending.call.toolName, providerId = null, operationId = null,
                    argumentsJson = pending.call.argumentsJson, outputJson = cmd.reason ?: "Denied by user",
                    status = ItemStatus.FAILED, errorCode = "APPROVAL_DENIED", recordedAtEpochMillis = coordinator.nowMillis(),
                ),
            )
        }
    }

    private suspend fun drainCommittedSteers(initial: TurnState, effects: ArrayDeque<TurnEffect>, exec: TurnExecCtx): TurnState {
        var state = initial
        while (state.phase != TurnPhase.TERMINAL) {
            val steer = exec.active.committedSteers.tryReceive().getOrNull() ?: break
            val cmd = TurnCommand.SteerQueued(steer.requestId, steer.text, steer.answering, steer.shown, alreadyCommitted = true)
            val decision = applyAndCommit(state, cmd, exec)
            state = decision.nextState
            if (decision.effects.isNotEmpty()) {
                effects.removeAll { it is TurnEffect.AwaitAnswer }
                effects.addAll(decision.effects)
            }
        }
        return state
    }

    private suspend fun applyAndCommit(state: TurnState, cmd: TurnCommand, exec: TurnExecCtx): TurnDecision {
        val decision = TurnStateMachine.decide(state, cmd)
        if (decision.eventsToCommit.isNotEmpty()) commitEvents(state, decision.eventsToCommit, decision.durability, exec)
        return decision
    }

    private suspend fun commitEvents(state: TurnState, events: List<KernelEvent>, durability: DurabilityMode, exec: TurnExecCtx): Long =
        commitWithOpId(state, events, durability, exec, OperationId("turn:${state.turnId.value}:${state.spanId}:${exec.nextOpSeq()}"), null)

    private suspend fun commitWithOpId(
        state: TurnState,
        events: List<KernelEvent>,
        durability: DurabilityMode,
        exec: TurnExecCtx,
        opId: OperationId,
        inputDigest: String?,
    ): Long {
        val now = coordinator.nowMillis()
        val stream = StreamId.forSession(state.sessionId)
        val pending = events.map { ev -> SessionEventCodec.encode(stream, ev, state.turnId, state.spanId, now, coordinator.redactor) }
        val req = TreeCommitRequest(
            operationId = opId, inputDigest = inputDigest, durability = durability, events = pending,
            summaryPatch = SummaryPatch(sessionId = state.sessionId, updatedAtEpochMillis = now), epoch = exec.pin.epoch,
        )
        return when (val res = coordinator.commit(state.treeId, req)) {
            is CommitResult.Committed -> res.assignedSeqs[stream] ?: 0L
            is CommitResult.Duplicate -> res.receipt.assignedSeqs[stream] ?: 0L
            else -> throw IllegalStateException("Turn commit failed (${state.turnId.value}): $res")
        }
    }

    private suspend fun emitBoth(sessionId: SessionId, handle: DefaultTurnHandle, event: TurnEvent) {
        handle.publish(event)
        val seq = directory.resolveSummaryRecord(sessionId).headSeq
        coordinator.emitLive(SessionEvent.Turn(sessionId, SessionCursor(seq), coordinator.nowMillis(), event))
    }
}
