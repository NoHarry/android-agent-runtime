@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop
import cc.noharry.agent.runtime.ToolArguments
import cc.noharry.agent.spi.NarrationCheck
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelResponseMetadata
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.kernel.core.context.TodoState
import cc.noharry.agent.kernel.core.context.TodoStorePort
import cc.noharry.agent.kernel.core.context.preparationElapsedMs
import cc.noharry.agent.kernel.core.state.SESSION_MODEL_CALL_STATUS_CANCELLED
import cc.noharry.agent.kernel.core.state.SESSION_MODEL_CALL_STATUS_COMPLETED
import cc.noharry.agent.kernel.core.state.SESSION_MODEL_CALL_STATUS_FAILED
import cc.noharry.agent.kernel.core.state.StoredModelCall
import cc.noharry.agent.kernel.core.state.hasDuplicateJsonKeys
import cc.noharry.agent.kernel.core.tools.BackendToolClassification
import cc.noharry.agent.kernel.core.tools.CALL_TOOL_NAME
import cc.noharry.agent.kernel.core.tools.DynamicToolRegistry
import cc.noharry.agent.kernel.core.tools.DynamicToolSet
import cc.noharry.agent.kernel.core.tools.DynamicToolSource
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.tools.ToolActivationStore
import cc.noharry.agent.kernel.core.tools.ToolExecutionLimiter
import cc.noharry.agent.kernel.core.tools.cancelledToolResult
import cc.noharry.agent.kernel.core.tools.invalidCallToolResult
import cc.noharry.agent.kernel.core.tools.requiresObligationLedger
import cc.noharry.agent.kernel.core.tools.withWireCalls
import cc.noharry.agent.kernel.core.trace.LoopSessionRecorder
import cc.noharry.agent.kernel.core.trace.ModelCallProbe
import cc.noharry.agent.kernel.core.trace.NativePublicEventBuffer
import cc.noharry.agent.runtime.log.*
import cc.noharry.agent.runtime.log.records.ResponseStatus
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect

internal class NativeRoundRunner(
    private val toolRegistry: DynamicToolRegistry,
    private val toolUseController: NativeToolUseController,
    private val activationStore: ToolActivationStore,
    private val todoStore: TodoStorePort? = null,
    private val toolExecutionLimiter: ToolExecutionLimiter = ToolExecutionLimiter(),
    private val nowEpochMillis: () -> Long = { System.currentTimeMillis() },
    private val sessionRecorder: LoopSessionRecorder = LoopSessionRecorder.noop(),
    private val steeringQueue: RuntimeSteeringQueue = RuntimeSteeringQueue(),
    /** A subagent's run: its result is what it passes to finish, so a text-only reply is nudged once first. */
    private val textNeedsFinish: Boolean = false,
    /** False in a subagent's run: nobody answers ask or ask_async there, so they return an error instead of waiting. */
    private val userReachable: Boolean = true,
    /** Which final answers only announce what the agent will do ([NarrationCheck]). */
    private val narrationCheck: NarrationCheck = RuntimeNarrationCheck,
    /** What tools receive of the calls the model writes ([takeUp]). */
    private val toolArguments: ToolArguments = ToolArguments.AS_WRITTEN,
    /** The span's request/response log (`docs/design/log-as-source-detail.md` 2.4), questions and todo lists. */
    private val log: NativeLoopLog,
) {
    private val calls: ModelCalls get() = log.calls
    private val userInteraction = NativeUserInteraction(steeringQueue)
    private val readOnlyBatchExecutor = NativeReadOnlyToolBatchExecutor(toolUseController, sessionRecorder)

    /** A completed response has consumed its input before any tool of that response starts executing. */
    private suspend fun consumeSteering(runId: String, events: NativePublicEventBuffer) {
        for (input in steeringQueue.inFlight(runId)) {
            steeringQueue.consumed(input)
            events.recordSteeringAccepted(input.requestId, input.text)
        }
        steeringQueue.projectPublic(runId, events)
    }

    /** One round: a request of the run's history as its span holds it ([ModelCalls.turn]), its response and its calls. */
    suspend fun collect(
        client: ModelClient,
        toolContext: MaterializerContext,
        summaryBuilder: NativeLoopSummaryBuilder,
        publicEvents: NativePublicEventBuffer,
        systemPrompt: String,
        budgetTracker: LoopBudgetTracker,
        modelRef: ModelRef?,
        allowFinishResponseRetry: Boolean = false,
        allowEmptyCompletionContinue: Boolean = false,
        allowObligationCorrection: Boolean = false,
        obligationLedger: RuntimeObligationLedger = RuntimeObligationLedger(),
        /** The request's system prompt parts and numbering (2.2, 2.3). */
        request: RoundRequest = RoundRequest(listOf(systemPrompt), 0),
    ): RoundOutcome {
        summaryBuilder.recordModelRound()
        val thinking = StringBuilder()
        val text = StringBuilder()
        var thinkingSignature: String? = null
        val toolResults = mutableListOf<ModelMessage>()
        val pendingToolCalls = mutableListOf<ModelEvent.ToolCall>()
        var immediateOutcome: RoundOutcome? = null
        val toolSchemaStarted = System.nanoTime()
        val toolSet = toolRegistry.tools(toolContext)
        sessionRecorder.recordPreparationTimings(toolContext, mapOf("toolSchemaAssemblyMs" to preparationElapsedMs(toolSchemaStarted)))
        val wanted = ModelRequest(
            messages = emptyList(),
            tools = toolSet.modelTools,
            system = systemPrompt,
            modelRef = modelRef,
            promptCacheKey = modelPromptCacheKey(toolContext.sessionId),
        )
        summaryBuilder.recordToolRegistrySignals(toolSet)
        calls.turnLog.toolSet = toolSet
        val callUsage = ModelCallUsage()
        val wireCalls = mutableMapOf<String, ModelEvent.ToolCall>()
        val comparedCalls = mutableMapOf<String, ModelEvent.ToolCall>()
        var sending: SentRequest? = null
        var timing: ModelCallProbe? = null
        try {
            // F2: the request is durable before it goes out; a cut while it waits ends it CANCELLED (ModelCalls.turn).
            val sent = calls.turn(client, wanted, request).also { sending = it }
            // The call's time starts once it can go out, so it does not count the wait for durability.
            val modelProbe = modelCallProbe(toolContext, modelRef, sent.request).also { timing = it }
            budgetTracker.beginModelCall()
            sessionRecorder.recordModelRequest(toolContext, sent.request)
            steeringQueue.projectPublic(toolContext.runId, publicEvents)
            client.complete(sent.request)
                .collect roundEvents@{ received ->
                    val event = sent.accept(received) // Logged as it came; a call's id made unique within the response.
                    steeringQueue.projectPublic(toolContext.runId, publicEvents)
                    sessionRecorder.recordModelStreamEvent(toolContext, received)
                    modelProbe.recordEvent(event)
                    if (event == ModelEvent.Completed) {
                        modelProbe.finish(SESSION_MODEL_CALL_STATUS_COMPLETED)
                        consumeSteering(toolContext.runId, publicEvents)
                    }
                    if (event is ModelEvent.ThinkingDelta) {
                        thinking.append(event.text)
                        event.signature?.takeIf { it.isNotBlank() }?.let { thinkingSignature = it }
                        if (event.text.isNotEmpty()) publicEvents.recordThinking(event.text)
                        return@roundEvents
                    }
                    if (event is ModelEvent.ToolCall) {
                        if (immediateOutcome == null) {
                            pendingToolCalls += toolArguments.takeUp(event, toolSet, wireCalls, comparedCalls)
                        }
                        return@roundEvents
                    }
                    immediateOutcome = immediateOutcome ?: flushToolCalls(
                        pendingToolCalls,
                        RoundCollectContext(
                            toolResults,
                            toolContext,
                            summaryBuilder,
                            publicEvents,
                            toolSet,
                            budgetTracker,
                            thinking,
                            visibleText = text.toString(),
                            thinkingSignature = thinkingSignature,
                            allowFinishResponseRetry = allowFinishResponseRetry,
                            allowObligationCorrection = allowObligationCorrection,
                            obligationLedger = obligationLedger,
                            wireCalls = wireCalls,
                        ),
                    )
                    if (immediateOutcome != null) {
                        // The frame that closes the stream (output tokens, cache reads) usually follows a terminal
                        // call such as finish; it is still this call's cost, so it is recorded like any other.
                        if (event is ModelEvent.UsageDelta) recordUsage(event, toolContext, budgetTracker, callUsage)
                        return@roundEvents
                    }
                    immediateOutcome = collectEvent(
                        event,
                        thinking,
                        text,
                        immediateOutcome,
                        callUsage,
                        RoundCollectContext(
                            toolResults,
                            toolContext,
                            summaryBuilder,
                            publicEvents,
                            toolSet,
                            budgetTracker,
                            thinking,
                            visibleText = text.toString(),
                            thinkingSignature = thinkingSignature,
                            allowFinishResponseRetry = allowFinishResponseRetry,
                            allowObligationCorrection = allowObligationCorrection,
                            obligationLedger = obligationLedger,
                            wireCalls = wireCalls,
                        ),
                    )
                }
        } catch (broken: ModelClientContractException) {
            return broken.failed() // Nothing was logged or sent.
        } catch (failure: LogFailedException) {
            throw failure // The log the turn depends on failed: the turn stops (docs/design/log-as-source-detail.md 1.7).
        } catch (error: CancellationException) {
            throw cancelRound(timing, sending, error, toolResults, wireCalls)
        } catch (error: ModelClientException) {
            activeCancellationOrNull()?.let { throw cancelRound(timing, sending, it, toolResults, wireCalls) }
            timing?.finish(SESSION_MODEL_CALL_STATUS_FAILED, error.code.wireCode)
            sending?.end(ResponseStatus.FAILED, error.asTurnError())
            callUsage.publish(publicEvents)
            return RoundOutcome.Failed(
                failure = ToolLoopFailure(error.code.wireCode, error.message, error.recoverable),
                modelFailure = true,
                toolResultsCommitted = toolResults.isNotEmpty(),
                messages = toolResults.withWireCalls(wireCalls).toList(),
                attemptId = sending?.attemptId ?: request.attemptId(),
                provisionalItemIds = sending?.streamedItemIds().orEmpty(),
            )
        } catch (error: RuntimeException) {
            activeCancellationOrNull()?.let { throw cancelRound(timing, sending, it, toolResults, wireCalls) }
            timing?.finish(SESSION_MODEL_CALL_STATUS_FAILED, RuntimeErrorCode.MODEL_LOOP_FAILED.wireCode)
            sending?.end(ResponseStatus.FAILED, error.asTurnError())
            callUsage.publish(publicEvents)
            return RoundOutcome.Failed(
                ToolLoopFailure(
                    RuntimeErrorCode.MODEL_LOOP_FAILED.wireCode,
                    error.message ?: "Model loop failed.",
                ),
                messages = toolResults.withWireCalls(wireCalls).toList(),
            )
        }
        checkNotNull(timing).finish(SESSION_MODEL_CALL_STATUS_COMPLETED)
        checkNotNull(sending).completed() // Also when the calls the stream ended on are then cut: no outcome follows (2.3).
        callUsage.publish(publicEvents)
        // A client may end on its calls without emitting Completed.
        consumeSteering(toolContext.runId, publicEvents)
        // A stream that ended on its calls without Completed runs them here; a cut while they run closes the round as
        // a cut inside the stream does.
        immediateOutcome = immediateOutcome ?: try {
            flushToolCalls(
                pendingToolCalls,
                RoundCollectContext(
                    toolResults,
                    toolContext,
                    summaryBuilder,
                    publicEvents,
                    toolSet,
                    budgetTracker,
                    thinking,
                    visibleText = text.toString(),
                    thinkingSignature = thinkingSignature,
                    allowFinishResponseRetry = allowFinishResponseRetry,
                    allowObligationCorrection = allowObligationCorrection,
                    obligationLedger = obligationLedger,
                    wireCalls = wireCalls,
                ),
            )
        } catch (error: LegalHistoryCancellationException) {
            throw error
        } catch (error: CancellationException) {
            throw roundCut(error, toolResults, wireCalls)
        }
        immediateOutcome?.let { return it.withComparedCalls(comparedCalls) }
        // The calls the round ran before the budget stopped it did happen: the history keeps them (2.3).
        budgetTracker.afterRoundFailure()?.let { return RoundOutcome.Failed(it, messages = toolResults.toList()) }
        return when {
            toolResults.isNotEmpty() -> RoundOutcome.ToolResults(toolResults)
            // A text answer with no tool call ends the run, as in dsh and Codex; finish(response) stays the explicit form.
            // The reply as the user reads it: a stream may open with the line breaks after the model's thinking.
            text.isNotBlank() -> resolveImplicitFinishOutcome(
                text.toString().trim(), textNeedsFinish, allowFinishResponseRetry, allowObligationCorrection,
                obligationLedger, narrationCheck, log.isEchoedData(text.toString().trim()),
            ) { steeringQueue.sealIfIdle(toolContext.runId) }
            // CC/Codex end-turn-no-tools is natural stop; this protocol needs finish/tools.
            // Prefer one budgeted continue nudge over hard-failing empty mid-task completions.
            // Probe always records kind/continued so hosts can root-cause without UI coupling.
            else -> resolveEmptyCompletionOutcome(
                text = text.toString(),
                thinking = thinking.toString(),
                allowEmptyCompletionContinue = allowEmptyCompletionContinue,
                summaryBuilder = summaryBuilder,
                publicEvents = publicEvents,
            )
        }.withComparedCalls(comparedCalls)
    }

    private fun cancelRound(
        timing: ModelCallProbe?, sending: SentRequest?, error: CancellationException,
        toolResults: List<ModelMessage>, wireCalls: Map<String, ModelEvent.ToolCall>,
    ): LegalHistoryCancellationException {
        timing?.finish(SESSION_MODEL_CALL_STATUS_CANCELLED)
        sending?.end(ResponseStatus.CANCELLED)
        return roundCut(error, toolResults, wireCalls)
    }

    /** Times one model call and records it in the session's store, from now. */
    private fun modelCallProbe(toolContext: MaterializerContext, modelRef: ModelRef?, request: ModelRequest) = ModelCallProbe(
        call = StoredModelCall(
            runId = toolContext.runId,
            sessionId = toolContext.sessionId,
            callId = sessionRecorder.nextModelCallId(toolContext.runId),
            status = SESSION_MODEL_CALL_STATUS_COMPLETED,
            modelRef = modelRef?.wireValue().orEmpty(),
            startedAtEpochMillis = nowEpochMillis(),
            finishedAtEpochMillis = 0L,
            durationMs = 0L,
            messageCount = request.messages.size,
            toolCount = request.tools.size,
        ),
        nowEpochMillis = nowEpochMillis,
        recorder = sessionRecorder,
    )

    private fun recordUsage(
        event: ModelEvent.UsageDelta,
        toolContext: MaterializerContext,
        budgetTracker: LoopBudgetTracker,
        callUsage: ModelCallUsage,
    ) {
        sessionRecorder.recordUsage(toolContext, event)
        budgetTracker.recordUsage(event)
        callUsage.add(event)
    }

    private suspend fun resolveEmptyCompletionOutcome(
        text: String,
        thinking: String,
        allowEmptyCompletionContinue: Boolean,
        summaryBuilder: NativeLoopSummaryBuilder,
        publicEvents: NativePublicEventBuffer,
    ): RoundOutcome {
        val kind = classifyEmptyCompletion(text, thinking)
        val continued = allowEmptyCompletionContinue
        summaryBuilder.recordEmptyCompletion(kind, continued = continued)
        publicEvents.recordEmptyCompletionObserved(
            modelRound = summaryBuilder.currentModelRoundCount(),
            kind = kind.name,
            continued = continued,
            continueCount = summaryBuilder.emptyCompletionContinueCount(),
            textChars = text.trim().length,
            thinkingChars = thinking.trim().length,
            hadStateAdvancingWork = summaryBuilder.hasStateAdvancingWork(),
            successfulBackendToolCount = summaryBuilder.successfulBackendToolCount(),
        )
        return if (continued) {
            RoundOutcome.ToolResults(
                messages = emptyCompletionContinueMessages(text),
                usedEmptyCompletionContinue = true,
            )
        } else if (text.isNotBlank()) {
            missingFinish(text)
        } else {
            missingFinish("Model completed without finish(response).")
        }
    }

    private suspend fun collectEvent(
        event: ModelEvent,
        thinking: StringBuilder,
        text: StringBuilder,
        immediateOutcome: RoundOutcome?,
        callUsage: ModelCallUsage,
        context: RoundCollectContext,
    ): RoundOutcome? {
        return when (event) {
            is ModelEvent.ThinkingDelta -> {
                thinking.append(event.text)
                context.publicEvents.recordThinking(event.text)
                immediateOutcome
            }
            is ModelEvent.TextDelta -> {
                text.append(event.text)
                context.publicEvents.recordText(event.text)
                immediateOutcome
            }
            is ModelEvent.UsageDelta -> {
                recordUsage(event, context.toolContext, context.budgetTracker, callUsage)
                immediateOutcome
            }
            is ModelEvent.SearchActivity -> {
                context.publicEvents.recordSearchActivity(event)
                immediateOutcome
            }
            is ModelEvent.ToolCall -> immediateOutcome
            is ModelResponseMetadata -> immediateOutcome
            ModelEvent.Completed -> immediateOutcome
        }
    }

    private suspend fun flushToolCalls(
        pendingToolCalls: MutableList<ModelEvent.ToolCall>,
        context: RoundCollectContext,
    ): RoundOutcome? {
        if (pendingToolCalls.isEmpty()) return null
        val calls = pendingToolCalls.toList()
        pendingToolCalls.clear()
        var outcome = handleToolCalls(calls, context)
        if (context.wireCalls.isNotEmpty()) {
            val restored = context.toolResults.withWireCalls(context.wireCalls)
            context.toolResults.clear()
            context.toolResults += restored
            outcome = outcome?.withWireCalls(context.wireCalls)
        }
        // What the model said before these calls was spoken; the next request shows it to the model.
        val said = context.toolResults.withAssistantText(context.visibleText)
        if (said !== context.toolResults) {
            context.toolResults.clear()
            context.toolResults += said
        }
        // Whatever ends the round, the calls it ran did happen: a pause or a failure shows them too (2.3).
        return outcome?.withRoundResults(context.toolResults)?.withAssistantText(context.visibleText)
            ?.withPausedCallSignature(context.thinkingSignature)
    }

    private suspend fun handleToolCalls(
        calls: List<ModelEvent.ToolCall>,
        context: RoundCollectContext,
    ): RoundOutcome? {
        // Ambiguous arguments must never enter a batch, even when the tool is marked read-only.
        val duplicates = calls.filterTo(hashSetOf()) { hasDuplicateJsonKeys(it.argumentsJson) }
        var index = 0
        while (index < calls.size) {
            val call = calls[index]
            if (call !in duplicates && call.isBatchableReadTool(context.toolSet)) {
                val batch = calls.drop(index).takeWhile { it !in duplicates && it.isBatchableReadTool(context.toolSet) }
                readOnlyBatchExecutor.handle(batch, context)?.let { return it }
                index += batch.size
            } else if (call !in duplicates && call.isBatchableBackendTool(context.toolSet)) {
                val batch = calls.drop(index).takeWhile { it !in duplicates && it.isBatchableBackendTool(context.toolSet) }
                handleBackendToolBatch(batch, context)?.let { return it }
                index += batch.size
            } else {
                handleBudgetedToolCall(call, context, call in duplicates)?.let { return it }
                index += 1
            }
        }
        return null
    }

    private suspend fun handleBudgetedToolCall(
        event: ModelEvent.ToolCall,
        context: RoundCollectContext,
        duplicateKeys: Boolean,
    ): RoundOutcome? {
        // The todo tool is a management tool and does not count against the tool-call budget.
        val source = context.toolSet.sourceFor(event.name)
        if (source != DynamicToolSource.NATIVE_TODO) {
            context.budgetTracker.recordToolCall()?.let { return RoundOutcome.Failed(it) }
        }
        if (duplicateKeys) return context.rejectDuplicateCall(event, source, sessionRecorder, toolUseController)
        return handleToolCall(event, context)
    }

    private suspend fun handleBackendToolBatch(
        calls: List<ModelEvent.ToolCall>,
        context: RoundCollectContext,
    ): RoundOutcome? = coroutineScope {
        val prepared = mutableListOf<PreparedBackendBatchItem>()
        for (event in calls) {
            context.budgetTracker.recordToolCall()?.let { failure ->
                finishPreparedBackendItems(prepared, context)
                return@coroutineScope RoundOutcome.Failed(failure)
            }
            toolUseController.declareRequiredBackendObligation(
                context.toolContext.runId,
                context.toolSet,
                event,
            )
            context.summaryBuilder.recordToolCall(event.name, event.argumentsJson)
            sessionRecorder.recordToolStarted(context.toolContext, event, DynamicToolSource.BACKEND)
            context.publicEvents.recordStarted(event.id, event.name, event.argumentsJson)
            when (
                val authorization = toolUseController.prepareBackendTool(
                    event = event,
                    context = context.toolContext,
                    toolSet = context.toolSet,
                )
            ) {
                is ToolAuthorization.Allowed -> {
                    prepared += PreparedBackendBatchItem.Allowed(
                        event = event,
                        authorization = authorization,
                        backendToolName = context.toolSet.backendToolName(event.name) ?: event.name,
                    )
                }
                is ToolAuthorization.Denied -> {
                    prepared += PreparedBackendBatchItem.Denied(event, authorization.resultJson)
                }
                is ToolAuthorization.RequiresConfirmation -> {
                    finishPreparedBackendItems(prepared, context)
                    return@coroutineScope RoundOutcome.RequiresConfirmation(
                        prompt = authorization.prompt,
                        pendingToolUse = authorization.pending.copy(
                            reasoningContent = context.nextReasoningContentForHistory(),
                        ),
                    )
                }
            }
        }
        finishPreparedBackendItems(prepared, context)
        null
    }

    private suspend fun finishPreparedBackendItems(
        prepared: List<PreparedBackendBatchItem>,
        context: RoundCollectContext,
    ) = coroutineScope {
        val executions = linkedMapOf<ModelEvent.ToolCall, Deferred<String>>()
        for (item in prepared) {
            if (item is PreparedBackendBatchItem.Allowed) {
                executions[item.event] = async(Dispatchers.IO) {
                    toolUseController.executeBackendToolUse(
                        toolUse = item.authorization.toolUse,
                        context = context.toolContext,
                        backendToolName = item.backendToolName,
                        executionPolicy = item.authorization.executionPolicy ?: context.toolSet.executionPolicy(item.event.name),
                        resolvedRef = item.authorization.resolvedRef,
                        verifyAuthorizedRef = true,
                    )
                }
            }
        }
        for (item in prepared) {
            when (item) {
                is PreparedBackendBatchItem.Allowed -> {
                    val result = try {
                        requireNotNull(executions[item.event]).await()
                    } catch (cancelled: CancellationException) {
                        toolUseController.recordDeniedBackendObligation(
                            context.toolContext.runId,
                            context.toolSet,
                            item.event,
                            cancelledToolResult(item.event.name),
                            status = cc.noharry.agent.spi.RuntimeActionStatus.CANCELLED,
                        )
                        throw cancelled
                    }
                    toolUseController.recordBackendObligation(
                        context.toolContext.runId,
                        context.toolSet,
                        item.event,
                        result,
                    )
                    toolUseController.finishAllowedToolUse(
                        event = item.event,
                        toolResults = context.toolResults,
                        context = context.toolContext,
                        publicEvents = context.publicEvents,
                        toolUse = item.authorization.toolUse,
                        source = DynamicToolSource.BACKEND,
                        result = result,
                        reasoningContent = context.nextReasoningContentForHistory(),
                        thinkingSignature = context.thinkingSignature,
                        summaryBuilder = context.summaryBuilder,
                    )
                }
                is PreparedBackendBatchItem.Denied -> {
                    toolUseController.recordDeniedBackendObligation(
                        context.toolContext.runId,
                        context.toolSet,
                        item.event,
                        item.resultJson,
                    )
                    toolUseController.finishDeniedToolUse(
                        event = item.event,
                        toolResults = context.toolResults,
                        context = context.toolContext,
                        publicEvents = context.publicEvents,
                        source = DynamicToolSource.BACKEND,
                        result = item.resultJson,
                        reasoningContent = context.nextReasoningContentForHistory(),
                        thinkingSignature = context.thinkingSignature,
                        summaryBuilder = context.summaryBuilder,
                    )
                }
            }
        }
    }

    private suspend fun handleToolCall(
        event: ModelEvent.ToolCall,
        context: RoundCollectContext,
    ): RoundOutcome? {
        val source = context.toolSet.sourceFor(event.name)
        // Hosted web_search is a provider server tool, not MCP/backend. Emitting
        // NativeToolCallStarted would redact args and fail with UNKNOWN_BACKEND_TOOL. A host's own web_search
        // (NATIVE_SEARCH_TOOLS) is in the tool set and runs like web_fetch.
        if (event.isHostedWebSearchTool() && source == null) {
            return handleHostedWebSearchTool(event, context)
        }
        // A wrapper left as call_tool was malformed, ambiguous, or rejected before unwrapping.
        if (event.name == CALL_TOOL_NAME && context.toolSet.defersBackendTools) {
            context.summaryBuilder.recordToolCall(event.name, event.argumentsJson)
            sessionRecorder.recordToolStarted(context.toolContext, event, source = null)
            val result = context.toolSet.invalidCallToolResult(event)
            sessionRecorder.recordToolFinished(context.toolContext, event, source = null, resultJson = result)
            context.toolResults.appendToolResult(event, result, context.nextReasoningContentForHistory(), context.thinkingSignature)
            return null
        }
        context.summaryBuilder.recordToolCall(event.name, event.argumentsJson)
        sessionRecorder.recordToolStarted(context.toolContext, event, source)
        context.publicEvents.recordStarted(event.id, event.name, event.argumentsJson)
        return when (source) {
            DynamicToolSource.INTERACTION -> interactionToolCall(event, context)
            DynamicToolSource.TERMINAL -> if (event.name == "ask") askToolCall(event, context) else finishToolCall(event, context)
            DynamicToolSource.NATIVE_TODO -> handleTodoTool(event, context)
            DynamicToolSource.NATIVE_READ,
            DynamicToolSource.NATIVE_WRITE,
            -> handleWorkspaceToolCall(event, context)
            DynamicToolSource.NETWORK -> handleNetworkToolCall(event, context)
            DynamicToolSource.EXEC -> handleExecToolCall(event, context)
            DynamicToolSource.BACKEND -> handleBackendToolCall(event, context)
            null -> handleUnsupportedTool(
                event = event,
                toolResults = context.toolResults,
                publicEvents = context.publicEvents,
                reasoningContent = context.nextReasoningContentForHistory(),
                toolContext = context.toolContext,
                sessionRecorder = sessionRecorder,
                summaryBuilder = context.summaryBuilder,
                classification = activationStore.classify(
                    runId = context.toolContext.runId,
                    requestedModelToolName = event.name,
                ),
            )
        }
    }

    /**
     * Client-shaped web_search tool calls (DSML / mis-tagged server tool) are not executable
     * locally. Surface query via [ModelEvent.SearchActivity] and acknowledge to the model so
     * the loop continues without UNKNOWN_BACKEND_TOOL.
     */
    private suspend fun handleHostedWebSearchTool(
        event: ModelEvent.ToolCall,
        context: RoundCollectContext,
    ): RoundOutcome? {
        val query = extractWebSearchQuery(event.argumentsJson)
        context.summaryBuilder.recordToolCall(event.name, event.argumentsJson)
        sessionRecorder.recordToolStarted(context.toolContext, event, source = null)
        context.publicEvents.recordSearchActivity(
            ModelEvent.SearchActivity(
                provider = HOSTED_WEB_SEARCH_PROVIDER,
                queryPreview = query,
            ),
        )
        val result = hostedWebSearchAcknowledgedResult(query)
        sessionRecorder.recordToolFinished(context.toolContext, event, source = null, resultJson = result)
        context.toolResults.appendToolResult(
            event,
            result,
            context.nextReasoningContentForHistory(),
            context.thinkingSignature,
        )
        return null
    }

    private suspend fun handleWorkspaceToolCall(
        event: ModelEvent.ToolCall,
        context: RoundCollectContext,
    ): RoundOutcome? =
        toolUseController.handleWorkspaceTool(
            event,
            context.toolResults,
            context.toolContext,
            context.summaryBuilder,
            context.publicEvents,
            context.toolSet.sourceFor(event.name) ?: DynamicToolSource.NATIVE_READ,
            context.nextReasoningContentForHistory(),
            thinkingSignature = context.thinkingSignature,
        )

    private suspend fun handleNetworkToolCall(
        event: ModelEvent.ToolCall,
        context: RoundCollectContext,
    ): RoundOutcome? =
        toolUseController.handleNetworkTool(
            event,
            context.toolResults,
            context.toolContext,
            context.summaryBuilder,
            context.publicEvents,
            context.nextReasoningContentForHistory(),
            thinkingSignature = context.thinkingSignature,
        )

    private suspend fun handleExecToolCall(
        event: ModelEvent.ToolCall,
        context: RoundCollectContext,
    ): RoundOutcome? =
        toolUseController.handleExecTool(
            event = event,
            toolResults = context.toolResults,
            context = context.toolContext,
            summaryBuilder = context.summaryBuilder,
            publicEvents = context.publicEvents,
            toolSet = context.toolSet,
            budgetTracker = context.budgetTracker,
            reasoningContent = context.nextReasoningContentForHistory(),
            thinkingSignature = context.thinkingSignature,
        )

    private suspend fun handleBackendToolCall(
        event: ModelEvent.ToolCall,
        context: RoundCollectContext,
    ): RoundOutcome? =
        toolUseController.handleBackendTool(
            event,
            context.toolResults,
            context.toolContext,
            context.summaryBuilder,
            context.publicEvents,
            context.toolSet,
            context.nextReasoningContentForHistory(),
            thinkingSignature = context.thinkingSignature,
        )

    private suspend fun handleTodoTool(
        event: ModelEvent.ToolCall,
        context: RoundCollectContext,
    ): RoundOutcome? {
        val sessionId = context.toolContext.sessionId
        val store = todoStore
        val items = parseTodoItems(event.argumentsJson)
        val result = toolExecutionLimiter.withPermit {
            // Todo is a progress/display protocol: the normalized echo (model history) and the
            // public finished event are the source of truth. A configured store only adds
            // persistence; without one (or without a session key) the tool still succeeds.
            // Store I/O failures (returned or thrown) map to the failure result so the
            // started/finished event pair and the model tool result stay intact.
            val persisted = try {
                store == null || sessionId.isBlank() ||
                    store.save(sessionId, TodoState(sessionId, items, nowEpochMillis()))
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                false
            }
            if (persisted) {
                log.todo(items, cc.noharry.agent.runtime.log.records.TodoReason.TOOL)
                todoUpdatedResult(items)
            } else {
                """{"ok":false,"code":"TODO_STORE_WRITE_FAILED","message":"TodoStore write failed."}"""
            }
        }
        context.publicEvents.recordFinished(event.id, event.name, result)
        sessionRecorder.recordToolFinished(context.toolContext, event, DynamicToolSource.NATIVE_TODO, result)
        context.toolResults.appendToolResult(
            event,
            result,
            context.nextReasoningContentForHistory(),
            context.thinkingSignature,
        )
        return null
    }

    private suspend fun askToolCall(event: ModelEvent.ToolCall, context: RoundCollectContext): RoundOutcome {
        if (!userReachable) return blockFinishToolCall(event, userNotReachableResult(), context)
        val authorization = toolUseController.prepareTerminalTool(event, context.toolContext)
        val toolUse = when (authorization) {
            is ToolAuthorization.Allowed -> authorization.toolUse
            is ToolAuthorization.Denied -> return blockFinishToolCall(event, authorization.resultJson, context)
            is ToolAuthorization.RequiresConfirmation -> return blockFinishToolCall(
                event, hookBlockedAndContinueResult("Ask confirmation is unsupported", authorization.prompt), context,
            )
        }
        val args = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(toolUse.argumentsJson) as? kotlinx.serialization.json.JsonObject
        }.getOrNull()
        val question = (args?.get("question") as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeIf { it.isString }?.content
        if (question.isNullOrBlank() || question.length > 4096 || args.keys != setOf("question")) {
            return blockFinishToolCall(event, """{"ok":false,"code":"INVALID_ARGUMENT","message":"ask requires only a nonblank question"}""", context)
        }
        val asked = event.copy(argumentsJson = toolUse.argumentsJson)
        val result = """{"ok":true,"waitingForUser":true}"""
        context.publicEvents.recordFinished(asked.id, asked.name, result)
        sessionRecorder.recordToolFinished(context.toolContext, asked, DynamicToolSource.TERMINAL, result)
        log.asked(asked.id, question)
        toolUseController.recordTerminalToolUse(toolUse, result, context.toolContext)
        context.toolResults.appendToolResult(asked, result, context.nextReasoningContentForHistory(), context.thinkingSignature)
        context.publicEvents.recordText(question)
        return RoundOutcome.NeedsUserInput(question, context.toolResults.toList())
    }

    private suspend fun interactionToolCall(event: ModelEvent.ToolCall, context: RoundCollectContext): RoundOutcome? {
        if (!userReachable) return interactionResult(event, userNotReachableResult(), context)
        val authorization = toolUseController.prepareInteractionTool(event, context.toolContext)
        val toolUse = when (authorization) {
            is ToolAuthorization.Allowed -> authorization.toolUse
            is ToolAuthorization.Denied -> return interactionResult(event, authorization.resultJson, context)
            is ToolAuthorization.RequiresConfirmation -> return interactionResult(event, """{"ok":false,"code":"INTERACTION_REQUIRES_HOST_APPROVAL"}""", context)
        }
        val effective = event.copy(argumentsJson = toolUse.argumentsJson)
        val result = try {
            userInteraction.ask(effective, context.toolContext, context.publicEvents)
        } catch (error: IllegalArgumentException) {
            return interactionResult(effective, interactionFailure("INVALID_INTERACTION_ARGUMENTS", error.message), context)
        } catch (error: IllegalStateException) {
            // Admission-side refusals (run not accepting questions, question limit, reused call id) are not argument errors.
            return interactionResult(effective, interactionFailure("INTERACTION_UNAVAILABLE", error.message), context)
        }
        toolUseController.recordTerminalToolUse(toolUse, result, context.toolContext)
        return interactionResult(effective, result, context)
    }

    private suspend fun interactionResult(event: ModelEvent.ToolCall, result: String, context: RoundCollectContext): RoundOutcome? {
        context.publicEvents.recordFinished(event.id, event.name, result)
        sessionRecorder.recordToolFinished(context.toolContext, event, DynamicToolSource.INTERACTION, result)
        context.toolResults.appendToolResult(event, result, context.nextReasoningContentForHistory(), context.thinkingSignature)
        return null
    }

    private suspend fun finishToolCall(
        event: ModelEvent.ToolCall,
        context: RoundCollectContext,
    ): RoundOutcome {
        if (invalidFinishArguments(event.argumentsJson, narrationCheck)) return rejectInvalidFinish(event, context)
        val authorization = toolUseController.prepareTerminalTool(event, context.toolContext)
        val toolUse = when (authorization) {
            is ToolAuthorization.Allowed -> authorization.toolUse
            is ToolAuthorization.Denied -> return blockFinishToolCall(event, authorization.resultJson, context)
            is ToolAuthorization.RequiresConfirmation -> return blockFinishToolCall(
                event = event,
                result = hookBlockedAndContinueResult(
                    reason = "Finish confirmation is not supported.",
                    prompt = authorization.prompt,
                ),
                context = context,
            )
        }
        val finishEvent = event.copy(argumentsJson = toolUse.argumentsJson)
        if (invalidFinishArguments(finishEvent.argumentsJson, narrationCheck)) return rejectInvalidFinish(finishEvent, context)
        val response = extractFinishResponse(finishEvent.argumentsJson)
        val finishDecision = decideFinish(
            argumentsJson = finishEvent.argumentsJson,
            ledger = context.obligationLedger,
            correctionAlreadyUsed = !context.allowObligationCorrection,
            narration = narrationCheck,
        )
        if (!finishDecision.accept) {
            if (finishDecision.retryable) {
                return blockFinishToolCall(
                    event = finishEvent,
                    result = finishDecision.resultJson ?: unresolvedRequiredActionResult(emptyList()),
                    context = context,
                    usedObligationCorrection = true,
                )
            }
            blockFinishToolCall(finishEvent, finishDecision.resultJson ?: unresolvedRequiredActionResult(emptyList()), context)
            return RoundOutcome.Failed(
                ToolLoopFailure(
                    finishDecision.safeCode ?: REQUIRED_ACTION_UNRESOLVED,
                    "Required mutating actions remain unresolved.",
                    recoverable = false,
                ),
            )
        }
        context.publicEvents.recordFinished(finishEvent.id, finishEvent.name, finishEvent.argumentsJson)
        sessionRecorder.recordToolFinished(
            context.toolContext,
            finishEvent,
            DynamicToolSource.TERMINAL,
            finishEvent.argumentsJson,
        )
        toolUseController.recordTerminalToolUse(toolUse, finishEvent.argumentsJson, context.toolContext)
        // Seal before publishing the final text: a finish withheld for late user input must not be spoken.
        val sealed = steeringQueue.sealIfIdle(context.toolContext.runId)
        if (sealed && response.isNotBlank() && context.visibleText != response) {
            context.publicEvents.recordText(response)
        }
        return RoundOutcome.Finished(
            response, finishDecision.outcome, context.toolResults.toList(), sealed,
            closesChecklist = extractFinishOutcomeToken(finishEvent.argumentsJson) == FINISH_OUTCOME_SUCCESS,
        )
    }

    private suspend fun rejectInvalidFinish(event: ModelEvent.ToolCall, context: RoundCollectContext): RoundOutcome {
        val rejected = blockFinishToolCall(
            event, invalidFinishResponseResult(), context, usedFinishResponseRetry = true,
        )
        return if (context.allowFinishResponseRetry) rejected else RoundOutcome.Failed(
            ToolLoopFailure(INVALID_FINISH_RESPONSE_CODE, INVALID_FINISH_RESPONSE_MESSAGE, recoverable = false),
        )
    }

    private suspend fun blockFinishToolCall(
        event: ModelEvent.ToolCall,
        result: String,
        context: RoundCollectContext,
        usedFinishResponseRetry: Boolean = false,
        usedObligationCorrection: Boolean = false,
    ): RoundOutcome {
        context.publicEvents.recordFinished(event.id, event.name, result)
        sessionRecorder.recordToolFinished(context.toolContext, event, DynamicToolSource.TERMINAL, result)
        context.toolResults.appendToolResult(
            event,
            result,
            context.nextReasoningContentForHistory(),
            context.thinkingSignature,
        )
        return RoundOutcome.ToolResults(
            context.toolResults.toList(),
            usedFinishResponseRetry = usedFinishResponseRetry,
            usedObligationCorrection = usedObligationCorrection,
        )
    }
}

internal fun modelPromptCacheKey(sessionId: String): String? =
    sessionId.trim()
        .takeIf { it.isNotBlank() }
        ?.let { id ->
            "$MODEL_PROMPT_CACHE_KEY_PREFIX$id"
                .takeIf { it.length <= MAX_MODEL_PROMPT_CACHE_KEY_LENGTH }
                ?: "$MODEL_PROMPT_CACHE_KEY_PREFIX${id.sha256Hex().take(MODEL_PROMPT_CACHE_HASH_CHARS)}"
        }

private fun String.sha256Hex(): String =
    MessageDigest.getInstance("SHA-256")
        .digest(toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte) }

private const val MODEL_PROMPT_CACHE_KEY_PREFIX = "agent-runtime:"
private const val MODEL_PROMPT_CACHE_HASH_CHARS = 48
private const val MAX_MODEL_PROMPT_CACHE_KEY_LENGTH = 64

private suspend fun handleUnsupportedTool(
    event: ModelEvent.ToolCall,
    toolResults: MutableList<ModelMessage>,
    publicEvents: NativePublicEventBuffer,
    reasoningContent: String?,
    toolContext: MaterializerContext,
    sessionRecorder: LoopSessionRecorder,
    summaryBuilder: NativeLoopSummaryBuilder,
    classification: BackendToolClassification,
): RoundOutcome? {
    val result = when (classification) {
        is BackendToolClassification.KnownInactive -> inactiveBackendToolResult(
            toolName = classification.toolName,
            schemaPath = classification.schemaPath,
        )
        is BackendToolClassification.Unknown -> unknownBackendToolResult(classification.requestedName)
        is BackendToolClassification.Unavailable -> unavailableBackendToolResult(classification.toolName)
        BackendToolClassification.UnsupportedNativeFallback -> unsupportedToolResult(event.name)
    }
    publicEvents.recordFinished(event.id, event.name, result)
    sessionRecorder.recordToolFinished(toolContext, event, null, result)
    if (classification != BackendToolClassification.UnsupportedNativeFallback) {
        summaryBuilder.recordBackendToolResult(event.name, result)
    }
    toolResults.appendToolResult(event, result, reasoningContent)
    return null
}

private fun ModelEvent.ToolCall.isBackendTool(toolSet: DynamicToolSet): Boolean =
    toolSet.sourceFor(name) == DynamicToolSource.BACKEND

private fun ModelEvent.ToolCall.isBatchableBackendTool(toolSet: DynamicToolSet): Boolean =
    isBackendTool(toolSet) && toolSet.isParallelReadOnlySafe(name)

/** Provider-hosted search tool name; not present in [DynamicToolSet] as an executable entry. */
private fun ModelEvent.ToolCall.isHostedWebSearchTool(): Boolean =
    name.equals(HOSTED_WEB_SEARCH_TOOL_NAME, ignoreCase = true)

private const val HOSTED_WEB_SEARCH_TOOL_NAME = "web_search"
private const val HOSTED_WEB_SEARCH_PROVIDER = "hosted"

private sealed interface PreparedBackendBatchItem {
    val event: ModelEvent.ToolCall

    data class Allowed(
        override val event: ModelEvent.ToolCall,
        val authorization: ToolAuthorization.Allowed,
        val backendToolName: String,
    ) : PreparedBackendBatchItem

    data class Denied(
        override val event: ModelEvent.ToolCall,
        val resultJson: String,
    ) : PreparedBackendBatchItem
}

/** A client's prepare broke its contract: the run fails. */
private fun ModelClientContractException.failed() =
    RoundOutcome.Failed(ToolLoopFailure(ModelClientContractException.CODE, message ?: "", recoverable = false))

private fun missingFinish(message: String): RoundOutcome.Failed = RoundOutcome.Failed(
    ToolLoopFailure(RuntimeErrorCode.MODEL_FINISHED_WITHOUT_RUNTIME_FINISH.wireCode, message),
)

/** What ask and ask_async return in a subagent's run, where no user can answer. */
private fun userNotReachableResult(): String = interactionFailure(
    "INTERACTION_UNAVAILABLE",
    "A subagent cannot ask the user. Go on with a reasonable assumption and say so in your result, or finish with " +
        "the question for the agent that started you.",
)
