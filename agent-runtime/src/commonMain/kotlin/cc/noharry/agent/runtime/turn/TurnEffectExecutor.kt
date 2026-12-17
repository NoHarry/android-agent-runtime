@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.ItemStatus
import cc.noharry.agent.NoticeKind
import cc.noharry.agent.runtime.tools.ProviderConcurrencyLimiter
import cc.noharry.agent.session.CompletionCheckContext
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.ItemId
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.ToolOutcomeEvent
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.runtime.session.SessionDirectory
import cc.noharry.agent.runtime.session.TreeCoordinator
import cc.noharry.agent.runtime.session.KernelEvent
import cc.noharry.agent.runtime.subagent.SubagentCoordinator
import cc.noharry.agent.runtime.tools.ToolDispatchRequest
import cc.noharry.agent.runtime.tools.ToolExecutionOutcome
import cc.noharry.agent.runtime.tools.ToolPreflight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Outcome of one interpreted [TurnEffect]: command to commit plus optional event emitted strictly after commit. */
internal data class InterpretResult(
    val command: TurnCommand,
    val postCommitEvent: TurnEvent? = null,
)

/** Side-effect interpreter for [TurnEngine] handling model streaming, tool dispatch, waits, and completion hooks. */
internal class TurnEffectExecutor(
    private val coordinator: TreeCoordinator,
    private val directory: SessionDirectory,
    private val promptAssembler: PromptAssembler,
    private val modelLimiter: ProviderConcurrencyLimiter,
    subagents: SubagentCoordinator?,
    private val commitEvents: suspend (TurnState, List<KernelEvent>, DurabilityMode, TurnExecCtx) -> Long,
    private val emitBoth: suspend (SessionId, DefaultTurnHandle, TurnEvent) -> Unit,
) {
    private val waits = TurnWaitCoordinator(coordinator, subagents, emitBoth)

    suspend fun interpret(state: TurnState, effect: TurnEffect, exec: TurnExecCtx): InterpretResult? = when (effect) {
        is TurnEffect.RunModelRound -> InterpretResult(runModelRound(state, effect.round, exec))
        is TurnEffect.DispatchTool -> dispatchTool(state, effect, exec)
        is TurnEffect.AwaitApproval -> InterpretResult(waits.awaitApproval(state, effect.approval, exec))
        is TurnEffect.AwaitAnswer -> InterpretResult(waits.awaitAnswer(state, effect.questionId, exec))
        is TurnEffect.AwaitSubagent -> InterpretResult(waits.awaitSubagent(state, effect.childSessionId, exec))
        is TurnEffect.EvaluateCompletionHooks -> InterpretResult(evaluateCompletionHooks(state, effect, exec))
        is TurnEffect.Finalize -> null
    }

    private suspend fun runModelRound(state: TurnState, round: Int, exec: TurnExecCtx): TurnCommand {
        val remaining = waits.remainingMillis(state)
        if (remaining != null && remaining <= 0L) {
            return TurnCommand.BudgetExceeded(RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, "Turn wall-clock budget expired before round $round.")
        }
        val projected = directory.project(state.sessionId)
        val rawHistory = projected.modelHistory
        val workingHistory = exec.compactedPrefix?.let { pinned ->
            if (rawHistory.size >= exec.compactionWatermarkRawCount) {
                pinned + rawHistory.subList(exec.compactionWatermarkRawCount, rawHistory.size)
            } else {
                rawHistory
            }
        } ?: rawHistory
        val assembled = promptAssembler.assembleDetailed(
            sessionId = state.sessionId, turnId = state.turnId, prefix = exec.prefix,
            history = workingHistory, challengeHints = state.pendingChallengeHints,
            tools = exec.toolDispatcher.modelTools(), modelRef = exec.modelRef,
            reasoningEffort = exec.reasoningEffort, compactionOverride = exec.compactionStrategy,
        )
        if (assembled.compacted) {
            exec.compactionWatermarkRawCount = rawHistory.size
            exec.compactedPrefix = assembled.compactedHistory
        }
        recordModelRequest(state, round, assembled, exec)
        val roundStartMs = coordinator.nowMillis()
        val bridge = TurnStreamBridge(
            turnId = state.turnId, attemptId = "${state.turnId.value}:r$round",
            redactor = coordinator.redactor, roundStartMillis = roundStartMs, nowMillis = coordinator.nowMillis,
        ) { ev -> emitBoth(state.sessionId, exec.handle, ev) }
        return collectModelAttempt(state, assembled.request, bridge, roundStartMs, exec)
    }

    private suspend fun recordModelRequest(state: TurnState, round: Int, assembled: AssembledPrompt, exec: TurnExecCtx) {
        val reqEvents = buildList<KernelEvent> {
            add(
                KernelEvent.ModelRequestRecorded(
                    turnId = state.turnId, round = round,
                    modelId = assembled.request.modelRef?.modelId, providerId = assembled.request.modelRef?.providerId,
                    headerDigest = assembled.headerDigest, compacted = assembled.compacted,
                    beforeMessages = assembled.beforeMessages, afterMessages = assembled.afterMessages,
                    summaryChars = assembled.summaryChars,
                ),
            )
            if (assembled.compacted) {
                add(
                    KernelEvent.NoticeRecorded(
                        state.turnId, NoticeKind.COMPACTION,
                        "Compacted history ${assembled.beforeMessages} -> ${assembled.afterMessages} messages (summaryChars=${assembled.summaryChars}).",
                    ),
                )
            }
        }
        commitEvents(state, reqEvents, DurabilityMode.NO_SYNC, exec)
    }

    private suspend fun collectModelAttempt(
        state: TurnState,
        request: ModelRequest,
        bridge: TurnStreamBridge,
        roundStartMs: Long,
        exec: TurnExecCtx,
    ): TurnCommand = try {
        val remaining = waits.remainingMillis(state)
        if (remaining != null && remaining <= 0L) {
            return TurnCommand.BudgetExceeded(RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, "Turn deadline expired before model call.")
        }
        val streamed = runInterruptibleModelCall(request, bridge, remaining, exec)
        if (!streamed.completedCleanly) {
            bridge.invalidate("Model stream terminated without ModelEvent.Completed")
            TurnCommand.ModelFailed(
                RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED.wireCode,
                "Model stream ended prematurely without completion marker.",
                recoverable = true,
            )
        } else {
            TurnCommand.ModelProduced(
                text = streamed.text, reasoning = streamed.reasoning, thinkingSignature = streamed.thinkingSignature,
                toolCalls = streamed.toolCalls, usage = streamed.usage,
                durationMillis = (coordinator.nowMillis() - roundStartMs).coerceAtLeast(0L),
                firstEventMillis = streamed.firstEventMillis, modelId = request.modelRef?.modelId,
            )
        }
    } catch (_: TimeoutCancellationException) {
        bridge.invalidate("Model round timed out")
        TurnCommand.BudgetExceeded(RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, "Model round timed out.")
    } catch (cancelled: CancellationException) {
        if (exec.active.interruptSignal.isCompleted) {
            bridge.invalidate("Turn interrupted")
            TurnCommand.InterruptRequested(exec.active.interruptSignal.await())
        } else {
            throw cancelled
        }
    } catch (error: ModelClientException) {
        val msg = error.message.ifBlank { error.code.wireCode }
        bridge.invalidate(msg)
        TurnCommand.ModelFailed(error.code.wireCode, msg, error.recoverable)
    } catch (error: Throwable) {
        bridge.invalidate(error.message ?: "MODEL_ERROR")
        TurnCommand.ModelFailed(RuntimeErrorCode.PROVIDER_TRANSPORT_FAILED.wireCode, error.message ?: "Model error", recoverable = true)
    }

    private suspend fun runInterruptibleModelCall(
        request: ModelRequest,
        bridge: TurnStreamBridge,
        remaining: Long?,
        exec: TurnExecCtx,
    ): StreamedRoundResult = coroutineScope {
        val runner = CompletableDeferred<StreamedRoundResult>()
        val client = exec.modelClient
        val concurrency = exec.modelConcurrency ?: client.providerConcurrency
        val modelJob = launch {
            try {
                val invoke: suspend () -> StreamedRoundResult = {
                    modelLimiter.withPermit(client, concurrency) {
                        val prepared = client.prepare(request)
                        client.complete(prepared).collect { ev -> bridge.onModelEvent(ev) }
                        bridge.finishSuccess()
                    }
                }
                val res = if (remaining != null) withTimeout(remaining) { invoke() } else invoke()
                runner.complete(res)
            } catch (t: Throwable) {
                runner.completeExceptionally(t)
            }
        }
        val watch = launch { exec.active.interruptSignal.await(); modelJob.cancel() }
        try { runner.await() } finally { watch.cancel(); modelJob.cancel() }
    }

    private suspend fun dispatchTool(state: TurnState, effect: TurnEffect.DispatchTool, exec: TurnExecCtx): InterpretResult {
        val call = effect.call
        val req = ToolDispatchRequest(
            sessionId = state.sessionId, turnId = state.turnId, spanId = state.spanId, callId = call.callId,
            toolName = call.toolName, argumentsJson = call.argumentsJson, approvalPolicy = state.approvalPolicy,
            rememberedDomains = state.rememberedDomains, deadlineEpochMillis = state.deadlineEpochMillis,
            approvedSnapshot = effect.approvedSnapshot, approvedBy = effect.approvedBy,
            policyEvaluator = exec.toolPolicyEvaluator,
        )
        return when (val preflight = exec.toolDispatcher.preflight(req)) {
            is ToolPreflight.Rejected -> handleRejectedTool(state, call, preflight, exec)
            is ToolPreflight.NeedsApproval -> InterpretResult(
                TurnCommand.ToolRequiresApproval(
                    PendingApproval("apr-${randomHex8()}", call, preflight.domain, preflight.reason, preflight.frozen, preflight.alwaysAsk),
                ),
            )
            is ToolPreflight.Ready -> executeReadyTool(state, call, preflight, req, exec)
        }
    }

    private suspend fun handleRejectedTool(
        state: TurnState,
        call: PendingToolCall,
        preflight: ToolPreflight.Rejected,
        exec: TurnExecCtx,
    ): InterpretResult {
        notifyToolOutcome(
            exec,
            ToolOutcomeEvent(
                sessionId = state.sessionId, turnId = state.turnId, round = state.round,
                callId = call.callId, toolName = call.toolName, providerId = null, operationId = null,
                argumentsJson = call.argumentsJson, outputJson = preflight.resultJson,
                status = ItemStatus.FAILED, errorCode = preflight.errorCode, recordedAtEpochMillis = coordinator.nowMillis(),
            ),
        )
        return InterpretResult(
            TurnCommand.ToolCompleted(
                call.callId, call.toolName, preflight.resultJson, ItemStatus.FAILED,
                preflight.errorCode, "NOT_COMMITTED", synthesizedStart = call,
            ),
        )
    }

    private suspend fun executeReadyTool(
        state: TurnState,
        call: PendingToolCall,
        ready: ToolPreflight.Ready,
        req: ToolDispatchRequest,
        exec: TurnExecCtx,
    ): InterpretResult {
        val remaining = waits.remainingMillis(state)
        if (remaining != null && remaining <= 0L) {
            return InterpretResult(
                TurnCommand.BudgetExceeded(RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, "Turn budget expired before dispatching '${ready.tool.exposedName}'."),
            )
        }
        val startedItem = commitToolStart(state, call, ready, exec)
        val outcome = try {
            runInterruptibleToolCall(ready, req, exec)
        } catch (cancelled: CancellationException) {
            if (exec.active.interruptSignal.isCompleted) {
                return InterpretResult(TurnCommand.InterruptRequested(exec.active.interruptSignal.await()))
            }
            throw cancelled
        }
        return finishToolOutcome(state, call, ready, startedItem, outcome, exec)
    }

    private suspend fun commitToolStart(
        state: TurnState,
        call: PendingToolCall,
        ready: ToolPreflight.Ready,
        exec: TurnExecCtx,
    ): SessionItem.ToolCall {
        val tool = ready.tool
        val startEv = KernelEvent.ToolStarted(
            turnId = state.turnId, callId = call.callId, tool = tool.exposedName, source = ToolSource.BACKEND,
            server = tool.provider.providerId, argumentsJson = ready.canonicalArgs, acting = tool.isActing,
            providerId = tool.provider.providerId, operationId = ready.operationId, requiredOnCall = tool.isRequiredOnCall,
            assistantText = call.assistantText, reasoning = call.reasoning, thinkingSignature = call.thinkingSignature,
            approvedBy = ready.approvedBy,
        )
        val seq = commitEvents(state, listOf(startEv), if (tool.isActing) DurabilityMode.BARRIER_SYNC else DurabilityMode.NO_SYNC, exec)
        val startedItem = SessionItem.ToolCall(
            id = ItemId(seq.toString()), turnId = state.turnId, tool = tool.exposedName, source = ToolSource.BACKEND,
            server = tool.provider.providerId, arguments = coordinator.redactor.redactHostView(ready.canonicalArgs),
            status = ItemStatus.IN_PROGRESS, approvedBy = ready.approvedBy,
        )
        emitBoth(state.sessionId, exec.handle, TurnEvent.ItemStarted(startedItem))
        return startedItem
    }

    private suspend fun finishToolOutcome(
        state: TurnState,
        call: PendingToolCall,
        ready: ToolPreflight.Ready,
        startedItem: SessionItem.ToolCall,
        outcome: ToolExecutionOutcome,
        exec: TurnExecCtx,
    ): InterpretResult = when (outcome) {
        is ToolExecutionOutcome.BudgetExpiredBeforeDispatch -> InterpretResult(TurnCommand.BudgetExceeded(outcome.code, outcome.message))
        is ToolExecutionOutcome.Completed -> {
            val tool = ready.tool
            notifyToolOutcome(
                exec,
                ToolOutcomeEvent(
                    sessionId = state.sessionId, turnId = state.turnId, round = state.round,
                    callId = call.callId, toolName = tool.exposedName, providerId = tool.provider.providerId,
                    operationId = ready.operationId, argumentsJson = ready.canonicalArgs,
                    outputJson = outcome.output, status = outcome.status, errorCode = outcome.errorCode,
                    recordedAtEpochMillis = coordinator.nowMillis(),
                ),
            )
            val doneItem = startedItem.copy(output = coordinator.redactor.redactHostView(outcome.output), status = outcome.status)
            InterpretResult(
                command = TurnCommand.ToolCompleted(
                    callId = call.callId, toolName = tool.exposedName, output = outcome.output, status = outcome.status,
                    errorCode = outcome.errorCode, commitStatus = outcome.commitStatus?.name,
                    providerId = tool.provider.providerId, operationId = ready.operationId,
                ),
                postCommitEvent = TurnEvent.ItemCompleted(doneItem),
            )
        }
    }

    private suspend fun runInterruptibleToolCall(ready: ToolPreflight.Ready, req: ToolDispatchRequest, exec: TurnExecCtx): ToolExecutionOutcome =
        coroutineScope {
            val result = CompletableDeferred<ToolExecutionOutcome>()
            val toolJob = launch {
                try {
                    result.complete(exec.toolDispatcher.execute(ready, req, exec.reconciler))
                } catch (t: Throwable) {
                    result.completeExceptionally(t)
                }
            }
            val watch = launch { exec.active.interruptSignal.await(); toolJob.cancel() }
            try { result.await() } finally { watch.cancel(); toolJob.cancel() }
        }

    private suspend fun evaluateCompletionHooks(
        state: TurnState,
        effect: TurnEffect.EvaluateCompletionHooks,
        exec: TurnExecCtx,
    ): TurnCommand {
        val remaining = waits.remainingMillis(state)
        val deadlineExpired = remaining != null && remaining <= 0L
        val hasUnresolved = exec.reconciler.hasUnresolvedRequired()
        val ctx = CompletionCheckContext(
            sessionId = state.sessionId, turnId = state.turnId, round = effect.round,
            proposedResponse = effect.proposedResponse, toolCallCount = state.toolCallCount,
            hasUnresolvedObligations = hasUnresolved, remainingBudgetMillis = remaining,
        )
        var verdict: CompletionDecision = CompletionDecision.Allow
        for (hook in exec.completionHooks) {
            val next = try {
                hook.check(ctx)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                CompletionDecision.Reject(t.message ?: "CompletionHook failed")
            }
            if (next !is CompletionDecision.Allow) { verdict = next; break }
        }
        return TurnCommand.CompletionHookEvaluated(verdict, hasUnresolved, exec.reconciler.unresolvedCodes(), deadlineExpired)
    }

    internal suspend fun notifyToolOutcome(exec: TurnExecCtx, event: ToolOutcomeEvent) {
        for (listener in exec.toolOutcomeListeners) {
            try {
                listener.onToolOutcome(event)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                // Ring-2 observer errors never corrupt Ring-1 turn execution.
            }
        }
    }
}
