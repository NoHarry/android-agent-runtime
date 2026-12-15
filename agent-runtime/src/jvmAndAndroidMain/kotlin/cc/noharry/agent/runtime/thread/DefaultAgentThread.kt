@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.thread

import cc.noharry.agent.*
import cc.noharry.agent.kernel.core.tools.isCallFailure
import cc.noharry.agent.kernel.core.tools.callFailureMessage
import cc.noharry.agent.spi.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import cc.noharry.agent.runtime.log.LogFailedException
import cc.noharry.agent.runtime.log.LogState
import cc.noharry.agent.runtime.log.SpanRef
import cc.noharry.agent.runtime.log.ThreadLog
import cc.noharry.agent.runtime.log.TurnLog
import cc.noharry.agent.runtime.log.records.ApprovalAskedRecord
import cc.noharry.agent.runtime.log.records.ApprovalDecidedRecord
import cc.noharry.agent.runtime.log.records.ApprovalDecision
import cc.noharry.agent.runtime.log.records.DecidedBy
import cc.noharry.agent.runtime.log.records.ApprovalScope as LoggedApprovalScope

/**
 * A thread's handle. Its state, items and turns come from its log (P3, P4); a running turn's events are its span's
 * records as they apply ([LiveTurn]).
 */
internal class DefaultAgentThread(
    private val runtime: DefaultThreadRuntime,
    private val initial: ThreadRecord,
) : AgentThread {
    override val id = initial.id
    override val generation: Long = initial.generation
    private val execution = runtime.coordination.slot(id)
    private var active: ActiveThreadTurn?
        get() = execution.active?.takeIf { it.generation == generation }
        set(value) { execution.active = value }
    @Volatile private var defaults: ThreadOptions = initial.options

    internal fun isCurrent(): Boolean = runtime.isCurrent(id, generation)
    private fun checkCurrent() { check(isCurrent()) { "Thread was deleted" } }
    internal fun checkHandle() = checkCurrent()
    internal val handleGeneration: Long get() = generation
    internal val currentDefaults: ThreadOptions get() = defaults

    internal fun configure(options: ThreadOptions, explicitPolicy: ApprovalPolicy? = null) {
        defaults = options
        if (explicitPolicy != null) active?.let { turn ->
            turn.approvalState.policy = explicitPolicy
            turn.approval?.let { gate -> gate.applyPolicy(explicitPolicy, gate.domain in runtime.rememberedDomains(id)) }
        }
    }

    override suspend fun run(input: TurnInput, options: TurnOptions): TurnResult {
        var result: TurnResult? = null
        var terminal: TurnResult? = null
        val items = linkedMapOf<String, ThreadItem>()
        var usage: Usage? = null
        runStreamedWithResult(input, options) { terminal = it }.collect { event ->
            when (event) {
                is ThreadEvent.TurnCompleted -> result = event.result
                is ThreadEvent.ItemCompleted -> items[event.item.id] = event.item
                is ThreadEvent.UsageUpdated -> usage = event.usage
                is ThreadEvent.TurnFailed -> result = terminal ?: TurnResult(
                    event.turnId, TurnStatus.FAILED, "", items.values.toList(), usage, error = event.error,
                )
                else -> Unit
            }
        }
        return checkNotNull(result) { "Turn did not produce a result" }
    }

    override fun runStreamed(input: TurnInput, options: TurnOptions): Flow<ThreadEvent> =
        runStreamedWithResult(input, options) {}

    private fun runStreamedWithResult(
        input: TurnInput,
        options: TurnOptions,
        onTerminal: (TurnResult) -> Unit,
    ): Flow<ThreadEvent> {
        runtime.checkOpen()
        checkCurrent()
        val collected = AtomicBoolean()
        return flow {
            check(collected.compareAndSet(false, true)) { "A turn flow can only be collected once" }
            val snapshotInput = input.snapshot()
            val turnId = options.turnId ?: UUID.randomUUID().toString()
            require(turnId.isNotBlank()) { "Turn id must not be blank" }
            runtime.checkOpen()
            checkCurrent()
            emitAll(
                channelFlow {
                    while (true) {
                        val version = synchronized(runtime.coordination.lock) { execution.completionVersion }
                        finished(turnId)?.let {
                            onTerminal(it)
                            replay(it)
                            return@channelFlow
                        }
                        val admitted = runtime.admission.enter(runtime, id, generation, options.onConflict, turnId, observedVersion = version)
                            ?: continue
                        when (admitted) {
                            is ThreadAdmissionResult.Granted -> collectAdmitted(snapshotInput, options, turnId, admitted.ticket, onTerminal)
                            is ThreadAdmissionResult.Rejected -> reject(turnId, admitted)
                        }
                        return@channelFlow
                    }
                },
            )
        }
    }

    /** The turn [turnId]'s result when it ended before (a host repeating its id is given it again, 4.2); else null. */
    private suspend fun finished(turnId: String): TurnResult? {
        // Collection, each admission retry and the IO read can all straddle deletion and id reuse.
        checkCurrent()
        val result = reading {
            withContext(Dispatchers.IO) {
                val log = runtime.threadLogOrNull(id) ?: return@withContext null
                runtime.reads.finished(log, turnId)
            }
        }
        checkCurrent()
        return result
    }

    private suspend fun ProducerScope<ThreadEvent>.collectAdmitted(
        input: TurnInput, options: TurnOptions, turnId: String, ticket: ThreadTicket, onTerminal: (TurnResult) -> Unit,
    ) {
        var activeTurn: ActiveThreadTurn? = null
        val completed = try {
            collectTurn(input, options, turnId, ticket) { activeTurn = it }
        } finally {
            runtime.admission.release(ticket)
            activeTurn?.done?.complete(Unit)
        }
        onTerminal(completed.result)
        if (completed.mailbox == null) replay(completed.result)
        else try {
            withContext(NonCancellable) {
                try { runtime.engine.notifyTurnFinished(completed.result, id, checkNotNull(completed.executionId), completed.origin) } catch (_: CancellationException) { }
            }
            completed.mailbox.emit(completed.result.terminalEvent(), awaitDelivery = false)
        } finally { completed.mailbox.close() }
        currentCoroutineContext().ensureActive()
    }

    private suspend fun ProducerScope<ThreadEvent>.collectTurn(
        input: TurnInput,
        options: TurnOptions,
        turnId: String,
        ticket: ThreadTicket,
        onTurnInstalled: (ActiveThreadTurn) -> Unit,
    ): FinishedThreadTurn {
        stoppedBeforeExecution(turnId)?.let { return it }
        val previous = try { finished(turnId) } catch (error: IllegalStateException) {
            stoppedBeforeExecution(turnId)?.let { return it }
            throw error
        }
        return if (previous != null) FinishedThreadTurn(previous) else execute(input, options, turnId, ticket, onTurnInstalled)
    }

    /** A granted ticket can be invalidated before its continuation installs the active execution. */
    private fun stoppedBeforeExecution(turnId: String): FinishedThreadTurn? {
        val error = when {
            !runtime.isOpen() -> TurnError("RUNTIME_CLOSED", "Runtime is closed.")
            !isCurrent() -> TurnError("THREAD_DELETED", "The thread was deleted.")
            else -> return null
        }
        return FinishedThreadTurn(TurnResult(turnId, TurnStatus.FAILED, "", emptyList(), error = error))
    }

    /** A turn its thread's queue refused: it never reached the log, so it has no items. */
    private suspend fun ProducerScope<ThreadEvent>.reject(turnId: String, rejection: ThreadAdmissionResult.Rejected) {
        send(ThreadEvent.TurnStarted(id, turnId))
        send(ThreadEvent.TurnFailed(turnId, TurnError(rejection.code, rejection.message, rejection.recoverable)))
    }

    private suspend fun ProducerScope<ThreadEvent>.execute(
        input: TurnInput,
        options: TurnOptions,
        turnId: String,
        ticket: ThreadTicket,
        onTurnInstalled: (ActiveThreadTurn) -> Unit,
    ): FinishedThreadTurn {
        val mailbox = ThreadEventMailbox(this)
        val turn = ActiveThreadTurn(turnId, defaults, runtime, generation, input.origin).also {
            it.approvalState.policy = options.approvalPolicy ?: defaults.approvalPolicy ?: ApprovalPolicy.ASK
        }
        val seed = withContext(Dispatchers.IO) {
            try {
                runtime.threadLogOrNull(id)?.let { runtime.reads.turnItems(it, turnId) }
            } catch (_: LogFailedException) {
                null
            }
        }
        turn.live = LiveTurn(turnId, mailbox, runtime.reads, runtime.redactor, { turn.approval }, seed)
        turn.mailbox = mailbox
        val job = launch(ThreadExecutionContext(runtime.coordination, id, turn), start = CoroutineStart.LAZY) { executeTurn(turn, input, options) }
        turn.job = job
        val stopped = synchronized(runtime.coordination.lock) {
            stoppedBeforeExecution(turnId)?.also { mailbox.close() }
                ?: run {
                    active = turn
                    onTurnInstalled(turn)
                    if (ticket.cancelledBeforeStart) turn.cancel()
                    null
                }
        }
        if (stopped != null) {
            job.cancel()
            return stopped
        }
        runtime.enterLog(id)
        try {
            try { job.start(); job.join() } catch (_: CancellationException) { turn.cancel() }
            return withContext(NonCancellable) {
                job.join()
                FinishedThreadTurn(finalizeTurn(turn), mailbox, turn.executionId, turn.effectiveOrigin)
            }
        } catch (failure: Throwable) {
            mailbox.close()
            throw failure
        } finally {
            withContext(NonCancellable) { if (!job.isCompleted) turn.cancel(); job.join() }
            synchronized(runtime.coordination.lock) { if (execution.active === turn) active = null }
            withContext(NonCancellable + Dispatchers.IO) { runtime.leaveLog(id) }
        }
    }

    /**
     * The turn's end: its span closes with it (`run.finished`, F4), durable before the turn's end is told or its lane
     * released, and the turn's result is its items as that record leaves them. An end that cannot be logged fails the
     * turn with the log's code.
     */
    private suspend fun finalizeTurn(turn: ActiveThreadTurn): TurnResult {
        val live = checkNotNull(turn.live)
        turn.finalizing = true
        val end = turn.end ?: turn.cancellation?.let { TurnEnd(if (it.code == "INTERRUPTED") TurnStatus.INTERRUPTED else TurnStatus.FAILED, "", it) }
            ?: TurnEnd(TurnStatus.FAILED, "", TurnError("MISSING_TURN_RESULT", "The model stopped without completing the turn."))
        live.begin(id, opened = turn.log?.spanOpen() == true, handle = turn.handle(id))
        if (!isCurrent()) return live.ended(end).failed(TurnError("THREAD_DELETED", "The thread was deleted."))
        val unlogged = turn.log?.let { log ->
            try {
                log.finish(TurnResult(turn.id, end.status, end.finalResponse, emptyList(), error = end.error, completion = end.completion))
                null
            } catch (failure: LogFailedException) {
                TurnError(failure.code, "The turn could not be logged.", recoverable = true)
            }
        }
        val result = live.ended(end)
        // The list's row; a log whose commit failed is not read here: it loads again, and repairs, on its next use (4.1).
        turn.log?.takeIf { unlogged == null && it.log.state == LogState.Open }?.let { log ->
            withContext(Dispatchers.IO) { runCatching { runtime.logs.index.refresh(log.log) } }
        }
        return when {
            unlogged != null -> result.failed(unlogged)
            isCurrent() -> result
            else -> result.failed(TurnError("THREAD_DELETED", "The thread was deleted."))
        }
    }

    private fun LiveTurn.ended(end: TurnEnd): TurnResult {
        end(end.status, end.finalResponse, end.error, end.completion)
        return result()
    }

    private suspend fun executeTurn(turn: ActiveThreadTurn, input: TurnInput, options: TurnOptions) {
        val live = checkNotNull(turn.live)
        try {
            val log = withContext(Dispatchers.IO) { runtime.threadLog(id, turn.options) }
            live.log = log
            val record = withContext(Dispatchers.IO) { runtime.reads.record(log, generation) }.copy(options = turn.options)
            if (input.answering != null && input.answering != record.pendingQuestion?.id) {
                throw ThreadInputException("QUESTION_NOT_FOUND", "The question is not pending in this thread.")
            }
            val resolved = resolveThreadAttachments(input) { sha -> withContext(Dispatchers.IO) { log.readBlob(sha) } }
            val request = threadRequest(record, resolved, options, turn.id, turn.executionId, turn.approvalState, turn.inputOriginState)
            if (request.inputImages.isNotEmpty() && (!runtime.imageInputEnabled || !runtime.supportsImages(request.modelRef))) {
                turn.ended(TurnStatus.FAILED, TurnError("IMAGE_INPUT_UNSUPPORTED", "The selected model does not accept image input."))
                return
            }
            val span = openSpan(turn, log, record, request, input, resolved, options) ?: return
            // F10: the span and its input are durable before the turn is told started.
            live.begin(id, opened = true, handle = turn.handle(id))
            runtime.engine.runThread(request, span) { pending -> approve(turn, pending) }.collect { event ->
                accept(turn, event)
                // Bounds what the turn queues for a slow collector: the run goes on once its buffer took the events.
                if (!turn.finalizing) turn.mailbox?.awaitDelivered()
            }
            if (turn.end == null) turn.ended(TurnStatus.FAILED, TurnError("MISSING_TURN_RESULT", "The model stopped without completing the turn."))
        } catch (_: CancellationException) {
            turn.approval?.cancel()
            turn.finalizing = true
            val error = turn.cancellation ?: TurnError("INTERRUPTED", "The turn was interrupted.")
            turn.ended(if (error.code == "INTERRUPTED") TurnStatus.INTERRUPTED else TurnStatus.FAILED, error)
        } catch (error: ThreadInputException) {
            turn.ended(TurnStatus.FAILED, TurnError(error.code, error.message ?: "Invalid turn input."))
        } catch (failure: LogFailedException) {
            // The thread's log could not record the turn: the turn stops with the log's code.
            turn.ended(TurnStatus.FAILED, TurnError(failure.code, "The turn could not be logged.", recoverable = true))
        } catch (error: Throwable) {
            if (!error.isCallFailure()) throw error
            val code = if (error is Exception) "TURN_FAILED" else "RUNTIME_ERROR"
            turn.ended(TurnStatus.FAILED, TurnError(code, error.callFailureMessage("The turn failed.")))
        } finally { turn.approval?.cancel() }
    }

    /** How the run ended, as its events tell it; the first end counts. */
    private fun accept(turn: ActiveThreadTurn, event: AgentEvent) {
        when (event) {
            is AgentEvent.ResultAvailable -> event.result.let { result ->
                if (result.status == cc.noharry.agent.spi.reliability.RuntimeRunStatus.COMPLETED) {
                    turn.ended(TurnStatus.COMPLETED, null, result.response, result.completion)
                } else {
                    turn.ended(
                        TurnStatus.FAILED,
                        TurnError(result.errorCode ?: "MODEL_LOOP_FAILED", result.response, result.recoverable),
                        completion = result.completion,
                    )
                }
            }
            is AgentEvent.Failed -> turn.ended(TurnStatus.FAILED, TurnError(event.code, event.message, event.recoverable))
            is AgentEvent.Finished -> turn.ended(TurnStatus.COMPLETED, null, "")
            is AgentEvent.RuntimeBlocked -> if (event.blocker.code == "WAITING_USER_INPUT") {
                turn.ended(TurnStatus.WAITING_FOR_ANSWER, null, event.blocker.message)
            } else {
                turn.ended(TurnStatus.FAILED, TurnError(event.blocker.code, event.blocker.message, true))
            }
            is AgentEvent.ExecOutputDelta -> turn.live?.execOutput(event.text)
            else -> Unit
        }
    }

    private fun ActiveThreadTurn.ended(
        status: TurnStatus,
        error: TurnError?,
        finalResponse: String = "",
        completion: cc.noharry.agent.spi.reliability.RuntimeCompletionSummary? = null,
    ) {
        synchronized(this) { if (end == null) end = TurnEnd(status, finalResponse, error, completion) }
    }

    /**
     * The turn's span of the thread's log, opened with its input (F10); null when the log failed, and the turn failed with
     * its code. The turn holds the span before it opens, so a turn cut while F10 waits closes its own span as cut (F4).
     * A turn run again after a process death is its next attempt (4.2).
     */
    private suspend fun openSpan(
        turn: ActiveThreadTurn, log: ThreadLog, record: ThreadRecord, request: cc.noharry.agent.spi.AgentRequest,
        input: TurnInput, resolved: TurnInput, options: TurnOptions,
    ): TurnLog? = try {
        val span = TurnLog(log, SpanRef(turn.executionId, turn.id))
        span.live = turn.live
        span.steeringShown = { requestId -> turn.steeringShown[requestId] }
        turn.log = span
        val attempt = withContext(Dispatchers.IO) { runtime.reads.attempts(log, turn.id) } + 1
        val question = record.pendingQuestion
        span.start(request, input, resolved, pending = question != null, answers = answersQuestion(resolved.text(), input.answering, question), attempt = attempt, tag = options.tag, historyLimit = runtime.historyLimit)
        span
    } catch (failure: LogFailedException) {
        turn.ended(TurnStatus.FAILED, TurnError(failure.code, "The turn could not be logged.", recoverable = true))
        null
    }

    /**
     * Decides the paused call [pending], asking the person unless a rule decides it. The span records the ask
     * (`approval.asked`, durable before the approval is shown: F5) and every decision (`approval.decided`), those made
     * without asking included (2.3, "A paused round"); the turn's items follow from those records.
     */
    private suspend fun approve(turn: ActiveThreadTurn, pending: PendingConfirmation): ApprovalState {
        val policy = turn.approvalState.policy
        val domain = approvalDomain(pending.toolName.orEmpty(), pending.argumentsJson.orEmpty())
        val callId = pending.idempotencyKey
        automaticApproval(policy, domain, { runtime.rememberedDomains(id) }, turn.approvedThisTurn, pending.alwaysAsk)?.let { auto ->
            turn.decided(callId, auto.state, auto.source?.decidedBy() ?: DecidedBy.POLICY)
            return auto.state
        }
        if (runtime.engine.childApprovalPolicy(id) != null) {
            turn.decided(callId, ApprovalState.DENIED, DecidedBy.POLICY)
            return ApprovalState.DENIED
        }
        return awaitUserApproval(turn, pending, domain, callId)
    }

    private suspend fun awaitUserApproval(
        turn: ActiveThreadTurn,
        pending: PendingConfirmation,
        domain: String?,
        callId: String,
    ): ApprovalState {
        val approval = ThreadApproval(
            pending = pending.copy(runId = turn.id),
            expiresAt = runtime.nowEpochMillis() + runtime.confirmationTimeoutMillis,
            clock = runtime.nowEpochMillis,
            liveOrigin = { turn.effectiveOrigin },
        )
        turn.approval = approval
        var asked: Long? = null
        try {
            approval.applyPolicy(turn.approvalState.policy, domain != null && domain in runtime.rememberedDomains(id))
            if (approval.state != ApprovalState.PENDING) {
                turn.decided(callId, approval.state, approval.decidedBy())
                return approval.state
            }
            asked = recordApprovalAsked(turn, approval, callId, domain)
            val decision = approval.await()
            val remembers = domain != null && decision == ApprovalState.APPROVED && !approval.alwaysAsk
            val remembered = remembers && (turn.approvalState.policy == ApprovalPolicy.REMEMBER || approval.scope == ApprovalScope.THREAD)
            turn.decided(callId, decision, approval.decidedBy(), asked, scope = approval.scope.takeIf { decision == ApprovalState.APPROVED }, remember = domain.takeIf { remembered })
            val byPerson = (approval.approvedBy ?: ApprovalSource.USER) == ApprovalSource.USER
            if (remembers && byPerson && isTurnRememberedArea(domain)) turn.approvedThisTurn += checkNotNull(domain)
            return decision
        } catch (cancelled: CancellationException) {
            if (approval.state == ApprovalState.PENDING || approval.state == ApprovalState.CANCELLED) {
                turn.decided(callId, ApprovalState.CANCELLED, DecidedBy.USER, asked)
            }
            throw cancelled
        } finally { approval.cancel(); turn.approval = null }
    }

    private suspend fun recordApprovalAsked(turn: ActiveThreadTurn, approval: ThreadApproval, callId: String, domain: String?): Long? = try {
        turn.log?.approvalAsked(
            ApprovalAskedRecord(
                callId = callId, tool = approval.tool, arguments = approval.arguments, domain = domain, reason = approval.reason,
                alwaysAsk = approval.alwaysAsk, policy = turn.approvalState.policy, expiresAt = approval.expiresAt,
            ),
        )?.seq?.also(approval::bind)
    } finally {
        turn.live?.release()
    }

    /** `approval.decided` in the turn's span: [state] for [callId], decided [by], after the ask at [asked] if any. */
    private fun ActiveThreadTurn.decided(
        callId: String, state: ApprovalState, by: DecidedBy, asked: Long? = null,
        scope: ApprovalScope? = null, remember: String? = null,
    ) {
        val decision = when (state) {
            ApprovalState.APPROVED -> ApprovalDecision.APPROVED
            ApprovalState.DENIED -> ApprovalDecision.DENIED
            ApprovalState.EXPIRED -> ApprovalDecision.EXPIRED
            ApprovalState.CANCELLED, ApprovalState.PENDING -> ApprovalDecision.CANCELLED
        }
        val loggedScope = when (scope) {
            ApprovalScope.ONCE -> LoggedApprovalScope.ONCE
            ApprovalScope.THREAD -> LoggedApprovalScope.THREAD
            null -> null
        }
        log?.approvalDecided(ApprovalDecidedRecord(asked, callId, decision, by, loggedScope, remember, policy = approvalState.policy))
    }

    override suspend fun steer(text: String, options: SteerOptions): SteerResult {
        checkCurrent()
        if (text.isBlank()) return SteerResult.EMPTY_INPUT
        val answering = options.answering
        val turn = synchronized(runtime.coordination.lock) {
            val current = active ?: return if (answering == null) SteerResult.NOT_RUNNING else SteerResult.QUESTION_NOT_FOUND
            val expectedTurnId = options.expectedTurnId
            val expectedHandle = options.expectedHandle
            if (expectedTurnId != null && current.id != expectedTurnId) return SteerResult.TURN_MISMATCH
            if (expectedHandle != null && !current.matches(id, expectedHandle)) return SteerResult.TURN_MISMATCH
            current
        }
        val question = answering?.let { target -> turn.live?.openQuestion(target) }
        if (answering != null && question == null) return SteerResult.QUESTION_NOT_FOUND
        val questionId = question?.let { turn.log?.questionId(it.id) ?: return SteerResult.QUESTION_NOT_FOUND }
        val requestId = options.requestId ?: UUID.randomUUID().toString()
        options.shown?.let { turn.steeringShown.putIfAbsent(requestId, it) }
        return mapSteerResult(turn.postInput(PostUserInputRequest(turn.executionId, requestId, text, id, questionId, options.origin)))
    }

    private fun mapSteerResult(result: PostUserInputResult): SteerResult = when (result) {
        PostUserInputResult.Accepted, PostUserInputResult.Duplicate -> SteerResult.ACCEPTED
        is PostUserInputResult.Rejected -> when (result.code) {
            "INPUT_LIMIT" -> SteerResult.QUEUE_FULL
            "QUESTION_NOT_FOUND", "QUESTION_ALREADY_ANSWERED" -> SteerResult.QUESTION_NOT_FOUND
            "REQUEST_ID_CONFLICT" -> SteerResult.REQUEST_ID_CONFLICT
            else -> SteerResult.NOT_RUNNING
        }
        else -> SteerResult.NOT_RUNNING
    }

    override suspend fun interrupt() { checkCurrent(); active?.cancel() }

    override suspend fun activeTurnHandle(): TurnHandle? = synchronized(runtime.coordination.lock) {
        if (!runtime.isCurrent(id, generation)) null else active?.handle(id)
    }

    override suspend fun interrupt(handle: TurnHandle): Boolean {
        checkCurrent()
        val target = synchronized(runtime.coordination.lock) {
            active?.takeIf { it.matches(id, handle) }
        } ?: return false
        target.cancel()
        return true
    }

    override suspend fun cancelAndJoin(handle: TurnHandle?): Boolean {
        checkCurrent()
        checkNotInsideOwnTurn()
        val target = synchronized(runtime.coordination.lock) {
            val current = active ?: return@synchronized null
            if (handle == null || current.matches(id, handle)) current else null
        } ?: return false
        target.cancel()
        target.job?.join()
        target.done.await()
        return true
    }

    private suspend fun checkNotInsideOwnTurn() {
        val context = currentCoroutineContext()
        val owns = context[ThreadExecutionContext]?.ownsActiveTurn(runtime.coordination, id) == true
        val call = context[cc.noharry.agent.runtime.log.ToolCallElement]
        val inToolCall = call != null && call.logs === runtime.logs.logs && call.threadId == id
        check(!owns && !inToolCall) {
            "${TurnErrorCodes.THREAD_BUSY}: cannot cancelAndJoin a thread from inside its own active turn."
        }
    }

    internal fun cancel() { active?.takeIf { it.owner === runtime }?.cancel() }
    override suspend fun status(): ThreadStatus {
        val turn = synchronized(runtime.coordination.lock) {
            checkCurrent()
            active
        }
        return when {
            turn?.approval?.bound == true -> ThreadStatus.WAITING_FOR_APPROVAL
            turn != null -> ThreadStatus.RUNNING
            else -> reading {
                val log = withContext(Dispatchers.IO) { runtime.threadLogOrNull(id) }
                log?.let { withContext(Dispatchers.IO) { runtime.reads.record(it).status } } ?: ThreadStatus.IDLE
            }
        }
    }

    /** [block], which reads the thread's log; a log that cannot be read fails it as the API documents, code first. */
    private inline fun <T> reading(block: () -> T): T {
        runtime.checkOpen()
        checkCurrent()
        runtime.enterLog(id)
        try {
            val result = block()
            checkCurrent()
            return result
        } catch (failure: LogFailedException) {
            throw IllegalStateException("${failure.code}: the thread's log could not be read. ${failure.message}", failure)
        } finally { runtime.leaveLog(id) }
    }

    override suspend fun pendingRequests(): List<PendingRequest> {
        val turn = synchronized(runtime.coordination.lock) {
            checkCurrent()
            active
        }
        if (turn != null) return listOfNotNull(turn.approval?.takeIf { it.bound }?.let { PublicApproval(it, runtime.reads::publicText) }) + turn.live?.openQuestions().orEmpty()
        return reading { withContext(Dispatchers.IO) { listOfNotNull(runtime.threadLogOrNull(id)?.let { runtime.reads.record(it).pendingQuestion }) } }
    }

    override suspend fun items(afterTurnId: String?): List<ThreadItem> {
        val items = reading { withContext(Dispatchers.IO) { runtime.threadLogOrNull(id)?.let { runtime.reads.items(it, afterTurnId) }.orEmpty() } }
        val waiting = synchronized(runtime.coordination.lock) {
            checkCurrent()
            active?.approval?.takeIf { it.bound && it.state == ApprovalState.PENDING }
        } ?: return items
        return items.map { if (it is Approval && it.id == waiting.id && it.status == ItemStatus.IN_PROGRESS) PublicApproval(waiting, runtime.reads::publicText) else it }
    }

    override suspend fun record(turn: RecordedTurn): TurnResult = runtime.logAccess.record(this, turn)
    override suspend fun appendFact(fact: FactInput): Long = runtime.logAccess.appendFact(this, fact)
    override suspend fun recordUsage(usage: SideUsage, turnId: String?): Long = runtime.logAccess.recordUsage(this, usage, turnId)
    override suspend fun putBlob(bytes: ByteArray, mediaType: String): SessionAttachmentRef = runtime.logAccess.putBlob(this, bytes, mediaType)
    override suspend fun readBlob(sha256: String): ByteArray? = runtime.logAccess.readBlob(this, sha256)
    override suspend fun <S : Any> read(projection: LogProjection<S>): S = runtime.logAccess.read(this, projection)

    private suspend fun ProducerScope<ThreadEvent>.replay(result: TurnResult) {
        send(ThreadEvent.TurnStarted(id, result.turnId))
        result.items.forEach { send(ThreadEvent.ItemStarted(it)); send(ThreadEvent.ItemCompleted(it)) }
        result.usage?.let { send(ThreadEvent.UsageUpdated(result.turnId, it)) }
        if (result.status == TurnStatus.FAILED) send(ThreadEvent.TurnFailed(result.turnId, checkNotNull(result.error)))
        else send(ThreadEvent.TurnCompleted(result))
    }
}

/** How a turn ended, as its run told it (or its cut, or a failure before it ran). */
internal data class TurnEnd(
    val status: TurnStatus,
    val finalResponse: String,
    val error: TurnError?,
    val completion: cc.noharry.agent.spi.reliability.RuntimeCompletionSummary? = null,
)

private data class FinishedThreadTurn(
    val result: TurnResult,
    val mailbox: ThreadEventMailbox? = null,
    val executionId: String? = null,
    val origin: InputOrigin? = null,
)

private fun TurnResult.failed(error: TurnError): TurnResult = copy(
    status = TurnStatus.FAILED, finalResponse = "", pending = null, error = error,
)

private fun TurnResult.terminalEvent(): ThreadEvent =
    if (status == TurnStatus.FAILED) ThreadEvent.TurnFailed(turnId, checkNotNull(error)) else ThreadEvent.TurnCompleted(this)
