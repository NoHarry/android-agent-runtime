@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.runtime.TraceRedactor
import cc.noharry.agent.runtime.DefaultTraceRedactor
import cc.noharry.agent.runtime.RuntimeMemorySelection

import cc.noharry.agent.runtime.LoopSettings
import cc.noharry.agent.runtime.ToolArguments
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import cc.noharry.agent.spi.reliability.*
import cc.noharry.agent.kernel.core.context.*
import cc.noharry.agent.kernel.core.memory.*
import cc.noharry.agent.kernel.core.state.*
import cc.noharry.agent.kernel.core.tools.*
import cc.noharry.agent.kernel.core.trace.*
import cc.noharry.agent.runtime.log.LogFailedException
import cc.noharry.agent.runtime.log.searchHistory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
internal class NativeToolLoop(
    private val modelClient: ModelClient?,
    private val mcpRegistry: ToolProviderRegistry,
    private val workspace: WorkspacePort?,
    private val traceRedactor: TraceRedactor = DefaultTraceRedactor,
    private val hookChain: HookChainPort = HookChainPort.empty(),
    private val bootstrapPrompt: BootstrapPrompt = BootstrapPromptProvider.build(),
    private val promptResolver: BootstrapPromptResolver = SimpleBootstrapPromptResolver(bootstrapPrompt),
    private val loopBudget: LoopBudgetConfig = LoopBudgetConfig(),
    private val toolExecutionLimiter: ToolExecutionLimiter = ToolExecutionLimiter(),
    private val nowEpochMillis: () -> Long = { System.currentTimeMillis() },
    private val activationStore: ToolActivationStore = ToolActivationStore(nowEpochMillis = nowEpochMillis),
    private val mcpDebugTraceSink: RuntimeMcpDebugTraceSink = RuntimeMcpDebugTraceSink.None,
    private val todoStore: TodoStorePort? = null,
    private val memoryStore: RuntimeMemoryPort? = null,
    private val historyCompactor: HistoryCompactor? = null,
    private val sessionRecorder: LoopSessionRecorder = LoopSessionRecorder.noop(),
    private val modelRetryConfig: ModelRetryConfig = ModelRetryConfig(),
    private val execEngine: ExecEngine? = null,
    private val networkToolBackend: NetworkToolPort = NetworkToolPort.disabled(),
    private val nativeWebFetchEnabled: Boolean = true,
    private val steeringQueue: RuntimeSteeringQueue = RuntimeSteeringQueue(nowEpochMillis),
    private val probeSink: LoopProbeSink = LoopProbeSink.noop(),
    private val contextProviders: List<RuntimeContextProvider> = emptyList(),
    private val turnObservers: List<RuntimeTurnObserver> = emptyList(),
    /** The runtime instance that owns the runs, passed to context providers and turn observers. */
    private val runtimeInstanceId: String? = null,
    disabledNativeTools: Set<String> = emptySet(),
    /** Per-run host context, sent after the input so the system prompt (and its prompt cache) stays the same. */
    private val runContext: String = "",
    /** Past it, at a run's start, the runs before it lose their images, then the oldest go (`HistoryTrim`). */
    private val historyLimit: Int = DEFAULT_HISTORY_LIMIT_BYTES,
    /** How backend tools reach the model: in the tool list, through call_tool, or deferred and loaded in history. */
    private val backendToolExposure: BackendToolExposure = BackendToolExposure.DIRECT,
    /** Send [runContext] as a system message in history (providers that accept system updates there). */
    private val runContextAsSystem: Boolean = false,
    /** Compacts the session's oldest runs when the conversation nears the context window. */
    private val conversationCompactor: ConversationCompactor? = null,
    /** Offers spawn_agent / wait_agent / cancel_agent, which the workspace port executes. */
    private val subagentTools: Boolean = false,
    /** This run is a subagent's: a text-only reply is nudged once to finish instead of ending the run. */
    private val textNeedsFinish: Boolean = false,
    /** False in a subagent's run: ask and ask_async return an error there, since no user answers them. */
    private val userReachable: Boolean = true,
    /** Offers web_search; the network port runs it with the host's search service. */
    private val nativeWebSearchEnabled: Boolean = false,
    /** The host's kinds of subagent, offered as spawn_agent's `agent`. */
    private val subagentTypes: List<NativeSubagentType> = emptyList(),
    private val loopSettings: LoopSettings = LoopSettings(),
    toolArguments: ToolArguments = ToolArguments.AS_WRITTEN,
    /** The span of the thread's log the run writes, and whose history every request it sends is built from. */
    turnLog: cc.noharry.agent.runtime.log.TurnLog,
) {
    private val log = NativeLoopLog(
        turnLog,
        ModelImageRequestView(
            imageInputEnabled = loopBudget.imageInputEnabled,
            keepNewest = loopSettings.resolvedLimits.newestImages,
            foldStep = loopSettings.resolvedLimits.imageFoldStep,
        ),
    )
    // The run's obligation ids take the salt its span records; every change of the ledger is logged.
    private val obligationLedger = log.newObligationLedger()

    /**
     * Todo state must survive without a host-configured store: `update_todo` is a
     * display/progress protocol (event-stream observability), not workspace storage.
     * Hosts that configure a persistent store additionally get cross-run continuity.
     */
    private val effectiveTodoStore: TodoStorePort = todoStore ?: InMemoryTodoStore()
    private val toolRegistry =
        DynamicToolRegistry(
            activationStore, nativeWebFetchEnabled, execEngine != null, disabledNativeTools, backendToolExposure, subagentTools,
            nativeWebSearchEnabled, subagentTypes,
        )
    private val toolUseController = NativeToolUseController(
        mcpRegistry,
        workspace,
        networkToolBackend,
        execEngine,
        hookChain,
        mcpDebugTraceSink,
        sessionRecorder,
        toolExecutionLimiter = toolExecutionLimiter,
        failureBreaker = ToolCallFailureBreaker(
            loopSettings.resolvedLimits.failuresPerCall,
            loopSettings.resolvedLimits.failuresPerTool,
            loopSettings.serviceAnswer,
        ),
        obligationLedger = obligationLedger,
        serviceAnswer = loopSettings.serviceAnswer,
        beforeToolBody = log::beforeToolBody,
        searchHistory = turnLog::searchHistory,
        confirmedStart = log::confirmed,
        activationStore = activationStore,
    )
    private val roundRunner = NativeRoundRunner(
        toolRegistry,
        toolUseController,
        activationStore,
        effectiveTodoStore,
        toolExecutionLimiter,
        nowEpochMillis,
        sessionRecorder,
        steeringQueue,
        textNeedsFinish = textNeedsFinish,
        userReachable = userReachable,
        narrationCheck = loopSettings.narration,
        toolArguments = toolArguments,
        log = log,
    )
    private val memoryRetriever = loopSettings.memory
    private val finishResponseRetryRuns = mutableSetOf<String>()
    private val emptyCompletionContinueRuns = mutableSetOf<String>()
    private val obligationCorrectionRuns = mutableSetOf<String>()

    private var persistedContextSuffix: String = ""

    suspend fun run(
        request: AgentRequest,
        runId: String,
        emitPublicEvent: suspend (AgentEvent) -> Unit = {},
    ): NativeLoopOutcome {
        // Observe-only: never throw into control path from probe emissions.
        // case.bound is emitted at run start from the real session casePackId (not finish backfill).
        try {
            probeSink.emitRunStart()
            probeSink.emitRequestConfig()
            probeSink.emitSessionIsolate("runtime", "default", "default")
            probeSink.emitCaseBound(probeSink.casePackId)
        } catch (_: Exception) {
            // ignore
        }
        val client = modelClient ?: return emitTerminalProbeEvents(
            NativeLoopOutcome.Terminal(modelClientNotConfiguredResult(runId), NativeLoopSummary()),
        )
        // First-user invariant: single initial user message = exact AgentRequest.input bytes.
        val input = ModelMessage(role = "user", content = request.input, images = request.inputImages)
        val originState = request.inputOriginState ?: InputOriginState(request.inputOrigin)
        val toolContext = MaterializerContext(
            sessionId = request.sessionId,
            runId = runId,
            requestId = request.requestId,
            scene = request.scene,
            modelRef = request.modelRef,
            approvalPolicy = request.approvalPolicy,
            approvalState = request.approvalState,
            inputOrigin = originState.current(),
            inputOriginState = originState,
        )
        sessionRecorder.appendMessage(toolContext, input)
        // The run's requests start with the thread's history from here; its input is the first message of its own.
        log.input(input, historyLimit)
        val timings = PreparationTimings()
        log.calls.turnLog.preparation = timings
        return try {
            endingOutsideRounds { startRun(client, request, runId, toolContext, emitPublicEvent, timings) }
        } finally {
            // An early cancellation or a failing hook may have prevented the first request.
            log.calls.turnLog.finishPreparation(reachedRequest = false)
        }
    }

    /** [run] once its input is in the history: the rest of what it does before and around its rounds. */
    private suspend fun startRun(
        client: ModelClient,
        request: AgentRequest,
        runId: String,
        toolContext: MaterializerContext,
        emitPublicEvent: suspend (AgentEvent) -> Unit,
        timings: PreparationTimings,
    ): NativeLoopOutcome {
        val summaryBuilder = prepareRun(request.input, toolContext, timings)
        timings.measure("toolAnnouncementMs") { restoreAndAnnounceTools(toolContext) }
        val hookContext = toolContext.toHookContext()
        timings.measure("runStartedHooksMs") { hookChain.onRunStarted(hookContext) }
        val snapshot = timings.measure("hostContextMs") { collectHostContext(request, runId) }
        persistedContextSuffix = request.instructions?.takeIf { it.isNotBlank() }.orEmpty()
        val activePromptResolver = promptResolver.withContextSuffix(persistedContextSuffix)
        val publicEvents = NativePublicEventBuffer(runId, traceRedactor, emitPublicEvent, log::loopNotice, log::network)
        val compacted = timings.measure("beforeRunCompactionMs") {
            conversationCompactor.compactBeforeRun(
                { activePromptResolver.resolve(request.scene, request.sessionId).text },
                { toolRegistry.tools(toolContext).modelTools }, toolContext, sessionRecorder, publicEvents,
                log.compaction(0, modelClient) { persistedContextSuffix },
            )
        }
        if (compacted) announceDeferredTools(runId, toolContext)
        timings.measure("hostContextAppendMs") { appendHostContext(toolContext, snapshot) }
        if (compacted) appendTodoReminder(toolContext, "after-compaction")
        val outcome = continueLoop(
            client = client,
            runId = runId,
            toolContext = toolContext,
            hookContext = hookContext,
            summaryBuilder = summaryBuilder,
            publicEvents = publicEvents,
            budgetTracker = LoopBudgetTracker(loopBudget, nowEpochMillis),
            modelRef = request.modelRef,
            promptResolverOverride = activePromptResolver,
        )
        return when (outcome) {
            is NativeLoopOutcome.Terminal -> emitTerminalProbeEvents(outcome)
            else -> outcome // confirmation / user-input: probe finalized on eventual terminal
        }
    }

    private suspend fun prepareRun(
        input: String, context: MaterializerContext, timings: PreparationTimings,
    ): NativeLoopSummaryBuilder = coroutineScope {
        timings.measure("runContextAppendMs") {
            runContextMessage(runContext, runContextAsSystem)?.let {
                sessionRecorder.appendMessage(context, it)
                log.runContext(it)
            }
        }
        timings.measure("steeringOpenMs") { steeringQueue.open(context, sessionRecorder) }
        val summary = NativeLoopSummaryBuilder()
        summary.recordSessionInheritedTools(
            activationStore.activated(context.runId)
                .filter { it.metadata.source == SESSION_INHERITED_ACTIVATION_SOURCE }
                .map { it.toolName },
        )
        val memory = async(Dispatchers.IO) {
            val lessons = timings.measure("memoryLessonsMs") {
                if (memoryRetriever.policy.maxRetrievedLessons > 0) memoryLessonsFor(context.scene) else emptyList()
            }
            timings.measure("memorySelectionMs") {
                if (memoryStore == null) null else memoryRetriever.retrieve(input, lessons, timings)
            }
        }
        val snapshot = timings.measure("toolPreparationMs") {
            timings.measure("catalogSnapshotMs") { mcpRegistry.snapshot(context, timings) }
        }
        val selection = memory.await()
        selection?.let { summary.recordMemorySelection(it.loopMatchSummaries(), it.capabilityQueries) }
        prepareRuntimeTools(input, context, mcpRegistry, activationStore, sessionRecorder, timings, snapshot) { catalog ->
            if (selection != null) activateMemoryHintTools(context, summary, selection, catalog)
        }
        summary
    }

    private suspend fun restoreAndAnnounceTools(toolContext: MaterializerContext) {
        val runId = toolContext.runId
        when (backendToolExposure) {
            BackendToolExposure.NATIVE_DEFERRED -> activationStore.keepLoadedToolsDeclared(runId, log.earlier(), mcpRegistry, toolContext)
            BackendToolExposure.CALL_TOOL -> activationStore.keepShownToolsCallable(runId, log.earlier(), mcpRegistry, toolContext)
            BackendToolExposure.DIRECT -> return
        }
        announceDeferredTools(runId, toolContext)
    }

    private suspend fun collectHostContext(request: AgentRequest, runId: String): ModelMessage? {
        // Explicit mutations precede the data-only snapshot. Approval resumes read it from P1.
        RuntimeContextHooks.notifyTurnInput(
            turnObservers,
            request,
            runId,
            nowEpochMillis(),
            runtimeInstanceId = runtimeInstanceId,
            obligationLedger = obligationLedger,
        )
        val rendered =
            RuntimeContextHooks.collectHostContext(
                contextProviders,
                request,
                runId,
                nowEpochMillis(),
                runtimeInstanceId = runtimeInstanceId,
                timeoutMillis = loopSettings.contextTimeoutMillis,
            )
        val snapshot = rendered.ifEmpty {
            if (log.latestHostContext() == null) return null
            RuntimeContextRenderer.emptySnapshot
        }
        return runContextMessage(snapshot, runContextAsSystem)
    }

    private fun appendHostContext(context: MaterializerContext, snapshot: ModelMessage?) {
        if (snapshot == null || log.hasHostContext(snapshot)) return
        // A checkpoint may have removed a snapshot sent by a different provider.
        val update = snapshot.copy(role = runContextRole(runContextAsSystem))
        sessionRecorder.appendMessage(context, update)
        log.runContext(update)
    }

    /**
     * Terminal probe process events only (empty-completion). The Probe terminal drain/persist
     * is owned solely by DefaultAgentRuntime's unified post-persist coordinator — never here.
     * This method emits at most the empty-completion evidence, then returns the Terminal as-is.
     */
    private suspend fun emitTerminalProbeEvents(
        outcome: NativeLoopOutcome.Terminal,
    ): NativeLoopOutcome.Terminal {
        try {
            if (outcome.summary.emptyCompletionObservedCount > 0) {
                probeSink.emitEmptyCompletion(
                    outcome.summary.lastEmptyCompletionKind ?: "empty",
                )
            }
        } catch (_: Exception) {
            // observe-only
        }
        return outcome
    }

    private suspend fun continueLoop(
        client: ModelClient,
        runId: String,
        toolContext: MaterializerContext,
        hookContext: HookContext,
        summaryBuilder: NativeLoopSummaryBuilder,
        publicEvents: NativePublicEventBuffer,
        budgetTracker: LoopBudgetTracker,
        modelRef: ModelRef?,
        promptResolverOverride: BootstrapPromptResolver = promptResolver,
    ): NativeLoopOutcome {
        var todoStateMayBeStale = hasStateAdvancingToolAfterLastTodoUpdate(log.own())
        val hostContext = log.latestHostContext()
        steeringQueue.open(toolContext, sessionRecorder)
        var activeModelRef = modelRef
        var probeRoundIndex = 0
        val repeatedCalls = RepeatToolCallReminder(loopSettings.resolvedLimits.repeatReminders)
        // A finish accepted while user input was pending; it is the fallback if the continuation cannot run.
        var withheldFinish: RoundOutcome.Finished? = null
        try {
        while (true) {
            budgetTracker.beforeRoundFailure()?.let { failure ->
                withheldFinish?.let { finish ->
                    return withheldFinishOutcome(hookContext, runId, toolContext, finish, failure, summaryBuilder, publicEvents, emptyList())
                }
                // The run ends here: its history keeps what it did, with a notice of why (2.3, "Runs 0.5 never recorded").
                log.failed(emptyList(), failedRunNotice(failure.code))
                return terminalOutcome(
                    toolContext.toHookContext(approvedConfirmation = hookContext.approvedConfirmation),
                    failed(runId, failure),
                    summaryBuilder.build(),
                    publicEvents,
                )
            }
            appendSteeringInputs(toolContext, publicEvents, afterWithheldFinish = withheldFinish != null)
            val promptStarted = System.nanoTime()
            val resolvedPrompt = promptResolverOverride.resolve(toolContext.scene, toolContext.sessionId)
            sessionRecorder.recordPreparationTimings(toolContext, mapOf("promptAssemblyMs" to preparationElapsedMs(promptStarted)))
            val systemPrompt = resolvedPrompt.text
            appendBudgetWarningIfNeeded(toolContext, publicEvents, budgetTracker)
            budgetTracker.recordRoundStarted()
            val own = log.own()
            val allowFinishResponseRetry = synchronized(finishResponseRetryRuns) {
                runId !in finishResponseRetryRuns && !own.hasInvalidFinishResponseRetry()
            }
            val allowObligationCorrection = synchronized(obligationCorrectionRuns) {
                runId !in obligationCorrectionRuns &&
                    !hasRecordedObligationCorrection() &&
                    !own.hasUnresolvedObligationRetry()
            }
            val allowEmptyCompletionContinue = synchronized(emptyCompletionContinueRuns) {
                runId !in emptyCompletionContinueRuns && !own.hasEmptyCompletionContinue()
            }
            probeSink.emitProbeModelRoundStart(probeRoundIndex)
            val retryRound = try {
                collectRoundWithRetry(
                    client = client,
                    toolContext = toolContext,
                    summaryBuilder = summaryBuilder,
                    publicEvents = publicEvents,
                    systemPrompt = systemPrompt,
                    budgetTracker = budgetTracker,
                    modelRef = activeModelRef,
                    allowFinishResponseRetry = allowFinishResponseRetry,
                    allowEmptyCompletionContinue = allowEmptyCompletionContinue,
                    allowObligationCorrection = allowObligationCorrection,
                    request = log.request(systemPrompt, persistedContextSuffix, budgetTracker.roundsStarted),
                )
            } catch (error: LegalHistoryCancellationException) {
                // The round's calls as the log closes them (RoundSurface), which the run's history then shows.
                sessionRecorder.appendMessages(toolContext, log.cut(error, budgetTracker.snapshot()))
                throw error.original
            }
            // The loop takes the round's outcome here, the one place it does, before any branch below acts on it.
            log.taken(retryRound.outcome, budgetTracker.snapshot())
            probeSink.emitProbeRoundOutcome(probeRoundIndex, retryRound.outcome)
            probeRoundIndex += 1
            activeModelRef = retryRound.modelRef
            when (val round = retryRound.outcome) {
                is RoundOutcome.Finished -> {
                    if (!round.sealed) {
                        // Input arrived during the finishing round: keep this round's tool results, remember the
                        // finish as fallback, and let the model see the input before it finishes again.
                        withheldFinish = round
                        val continuation = round.messages + ModelMessage(role = "assistant", content = round.response)
                        sessionRecorder.appendMessages(toolContext, continuation)
                        log.continued(round.messages, continuation.last())
                        continue
                    }
                    clearFinishResponseRetry(runId)
                    clearEmptyCompletionContinue(runId)
                    sessionRecorder.appendMessage(
                        toolContext,
                        ModelMessage(role = "assistant", content = round.response),
                    )
                    val result = completed(runId, round.response, obligationLedger.summarize(round.completionOutcome))
                    if (round.closesChecklist) todoStore.closeChecklistOnSuccess(toolContext.sessionId, result, log.own() + round.messages, ::checklistClosed, nowEpochMillis)
                    log.finished(round.messages, ModelMessage(role = "assistant", content = round.response))
                    return terminalOutcome(
                        toolContext.toHookContext(approvedConfirmation = hookContext.approvedConfirmation),
                        result,
                        summaryBuilder.build(),
                        publicEvents,
                    )
                }
                is RoundOutcome.Failed -> {
                    withheldFinish?.takeIf { !round.toolResultsCommitted }?.let { finish ->
                        return withheldFinishOutcome(hookContext, runId, toolContext, finish, round.failure, summaryBuilder, publicEvents, round.messages)
                    }
                    clearFinishResponseRetry(runId)
                    clearEmptyCompletionContinue(runId)
                    sessionRecorder.appendMessage(
                        toolContext,
                        ModelMessage(role = "assistant", content = round.failure.message),
                    )
                    // The calls the failed round ran did happen; a notice, not the error text as the model's own words, ends it.
                    log.failed(round.messages, failedRunNotice(round.failure.code))
                    return terminalOutcome(
                        toolContext.toHookContext(approvedConfirmation = hookContext.approvedConfirmation),
                        failed(runId, round.failure).copy(
                            completion = obligationLedger.summarize(RuntimeCompletionOutcome.FAILED),
                        ),
                        summaryBuilder.build(),
                        publicEvents,
                    )
                }
                is RoundOutcome.NeedsUserInput -> {
                    withheldFinish = null
                    steeringQueue.pause(runId)
                    sessionRecorder.appendMessages(toolContext, round.messages)
                    log.waiting(round.messages)
                    return NativeLoopOutcome.NeedsUserInput(
                        round.question,
                        summaryBuilder.build(),
                        publicEvents.snapshot(),
                    )
                }
                is RoundOutcome.RequiresConfirmation -> {
                    withheldFinish = null
                    steeringQueue.pause(runId)
                    sessionRecorder.appendMessages(toolContext, round.messages)
                    // The paused loop's budget and context go with it, in memory; its history and ledger are its span's.
                    val pending = round.pendingToolUse?.copy(budgetSnapshot = budgetTracker.snapshot(), contextSuffix = persistedContextSuffix)
                    log.paused(round.messages, pending)
                    return NativeLoopOutcome.RequiresConfirmation(
                        prompt = round.prompt,
                        summary = summaryBuilder.build(),
                        events = publicEvents.snapshot(),
                        pendingToolUse = pending,
                    )
                }
                is RoundOutcome.ToolResults -> {
                    // The model did new work after the withheld finish; that response is no longer a valid fallback.
                    withheldFinish = null
                    if (round.usedFinishResponseRetry) markFinishResponseRetryUsed(runId)
                    if (round.usedObligationCorrection) markObligationCorrectionUsed(runId)
                    if (round.usedEmptyCompletionContinue) markEmptyCompletionContinueUsed(runId)
                    val hadTodoUpdate = round.messages.hasTodoUpdate()
                    val hadStateAdvancingTool = round.messages.hasStateAdvancingTool()
                    val nextTodoStateMayBeStale = if (hadTodoUpdate) {
                        hadStateAdvancingTool
                    } else {
                        todoStateMayBeStale || hadStateAdvancingTool
                    }
                    sessionRecorder.appendMessages(toolContext, round.messages)
                    log.round(round.messages)
                    repeatedCalls.after(round.comparedMessages())?.let { reminder ->
                        log.loopNotice(cc.noharry.agent.runtime.log.records.LoopNoticeKind.REPEAT_CALL, kotlinx.serialization.json.JsonObject(emptyMap()))
                        appendRuntimeNotice(toolContext, reminder)
                    }
                    val compacted = compactAfterRound(systemPrompt, { toolRegistry.tools(toolContext).modelTools }, conversationCompactor,
                        historyCompactor, budgetTracker, toolContext, sessionRecorder, publicEvents,
                        log.compaction(budgetTracker.roundsStarted, modelClient) { persistedContextSuffix })
                    // Tools this round found are loaded (deferred mode) or, if compaction folded their schemas away, re-shown.
                    announceDeferredTools(runId, toolContext)
                    if (compacted) appendHostContext(toolContext, hostContext)
                    if (compacted && !nextTodoStateMayBeStale) {
                        appendTodoReminder(toolContext, "after-compaction")
                    }
                    todoStateMayBeStale = nextTodoStateMayBeStale
                }
            }
        }
        } catch (cancelled: CancellationException) {
            // The next run of the session sees this one and is told it was cut short, as Codex and dsh tell their model.
            // A run whose history already has its end (a hook at its end was cut) keeps it.
            if (!log.ended) log.cancelled(cancelledRunNotice())
            // Record why queued input and open questions ended; the host's later clear() is then a no-op.
            steeringQueue.close(runId, "CANCELLED")
            throw cancelled
        }
    }

    private suspend fun collectRoundWithRetry(
        client: ModelClient,
        toolContext: MaterializerContext,
        summaryBuilder: NativeLoopSummaryBuilder,
        publicEvents: NativePublicEventBuffer,
        systemPrompt: String,
        budgetTracker: LoopBudgetTracker,
        modelRef: ModelRef?,
        allowFinishResponseRetry: Boolean,
        allowEmptyCompletionContinue: Boolean,
        allowObligationCorrection: Boolean,
        request: cc.noharry.agent.runtime.log.RoundRequest = cc.noharry.agent.runtime.log.RoundRequest(listOf(systemPrompt), 0),
    ): ModelRetryRound {
        val candidates = modelRetryConfig.candidates(modelRef)
        val allowRetryAfterVisible = modelRetryConfig.retryAfterVisibleOutput && loopSettings.resolvedLimits.retryAfterVisibleOutput
        var lastFailure: RoundOutcome.Failed? = null
        var sent = 0 // The round's attempts, counted on across fallback models (2.3).
        for ((candidateIndex, candidate) in candidates.withIndex()) {
            for (attempt in 1..modelRetryConfig.maxAttempts) {
                val round = roundRunner.collect(
                    client,
                    toolContext.copy(modelRef = candidate),
                    summaryBuilder,
                    publicEvents,
                    systemPrompt,
                    budgetTracker,
                    candidate,
                    allowFinishResponseRetry = allowFinishResponseRetry,
                    allowEmptyCompletionContinue = allowEmptyCompletionContinue,
                    allowObligationCorrection = allowObligationCorrection,
                    obligationLedger = obligationLedger,
                    request = request.copy(attempt = ++sent, fallback = candidateIndex > 0 && attempt == 1),
                )
                if (round !is RoundOutcome.Failed || !round.isRetryableModelFailure(allowRetryAfterVisible)) {
                    return ModelRetryRound(round, candidate)
                }
                currentCoroutineContext().ensureActive()
                lastFailure = round
                if (attempt < modelRetryConfig.maxAttempts) {
                    invalidateProvisionalOutput(round)
                    val delayMillis = modelRetryConfig.delayMillis(attempt)
                    log.retry(sent + 1, delayMillis, candidate, null, noticeAttempt = attempt + 1)
                    publicEvents.recordRetryAttempted(
                        attempt = attempt + 1,
                        delayMillis = delayMillis,
                        modelRef = candidate,
                        fallbackModelRef = null,
                    )
                    delayIfNeeded(delayMillis)
                    continue
                }
                break
            }
            val fallback = candidates.getOrNull(candidateIndex + 1)
            if (fallback != null && lastFailure != null) {
                currentCoroutineContext().ensureActive()
                invalidateProvisionalOutput(lastFailure)
                val delayMillis = modelRetryConfig.delayMillis(modelRetryConfig.maxAttempts)
                log.retry(sent + 1, delayMillis, candidate, fallback, noticeAttempt = 1)
                publicEvents.recordRetryAttempted(
                    attempt = 1,
                    delayMillis = delayMillis,
                    modelRef = candidate,
                    fallbackModelRef = fallback,
                )
                delayIfNeeded(delayMillis)
                continue
            }
            lastFailure?.let { return ModelRetryRound(it, candidate) }
        }
        return ModelRetryRound(
            lastFailure ?: RoundOutcome.Failed(
                ToolLoopFailure(RuntimeErrorCode.MODEL_LOOP_FAILED.wireCode, "Model loop failed."),
            ),
            candidates.lastOrNull(),
        )
    }

    private fun invalidateProvisionalOutput(round: RoundOutcome.Failed) {
        val attemptId = round.attemptId ?: return
        if (round.provisionalItemIds.isEmpty()) return
        log.invalidateAttempt(attemptId, round.provisionalItemIds, round.failure.code)
    }

    private suspend fun delayIfNeeded(delayMillis: Long) {
        if (delayMillis > 0) delay(delayMillis)
    }

    private fun markFinishResponseRetryUsed(runId: String) {
        synchronized(finishResponseRetryRuns) { finishResponseRetryRuns += runId }
    }

    private fun markObligationCorrectionUsed(runId: String) {
        synchronized(obligationCorrectionRuns) { obligationCorrectionRuns += runId }
    }

    private fun hasRecordedObligationCorrection(): Boolean {
        val runState = log.calls.turnLog.runState()
        if (runState != null) {
            return cc.noharry.agent.runtime.log.records.RoundCorrection.OBLIGATION_CORRECTION in runState.corrections
        }
        return log.calls.turnLog.history { state ->
            state.run(log.calls.turnLog.span.span).nodes.any { node ->
                node.origin == cc.noharry.agent.runtime.log.records.MessageOrigin.CORRECTION &&
                    node.textMessage().content.contains(REQUIRED_ACTION_UNRESOLVED)
            }
        }
    }

    private fun clearFinishResponseRetry(runId: String) {
        synchronized(finishResponseRetryRuns) { finishResponseRetryRuns -= runId }
    }

    private fun markEmptyCompletionContinueUsed(runId: String) {
        synchronized(emptyCompletionContinueRuns) { emptyCompletionContinueRuns += runId }
    }

    private fun clearEmptyCompletionContinue(runId: String) {
        synchronized(emptyCompletionContinueRuns) { emptyCompletionContinueRuns -= runId }
    }

    private suspend fun appendSteeringInputs(
        toolContext: MaterializerContext,
        publicEvents: NativePublicEventBuffer,
        afterWithheldFinish: Boolean,
    ) {
        val inputs = steeringQueue.drain(toolContext.runId)
        steeringQueue.projectPublic(toolContext.runId, publicEvents)
        if (inputs.isEmpty()) return
        inputs.forEach { input -> toolContext.inputOriginState?.merge(input.origin) }
        val framed = if (afterWithheldFinish) listOf(ModelMessage(role = "user", content = WITHHELD_FINISH_NOTE)) else emptyList()
        for ((message, input) in framed.map { it to null } + inputs.map { ModelMessage(role = "user", content = it.toModelMessageContent()) to it }) {
            sessionRecorder.appendMessage(toolContext, message)
            log.steered(message, framing = input == null, requestId = input?.requestId)
        }
    }

    /** The continuation could not run; the finish accepted before the input arrived is the honest result. */
    private suspend fun withheldFinishOutcome(
        hookContext: HookContext,
        runId: String,
        toolContext: MaterializerContext,
        finish: RoundOutcome.Finished,
        failure: ToolLoopFailure,
        summaryBuilder: NativeLoopSummaryBuilder,
        publicEvents: NativePublicEventBuffer,
        round: List<ModelMessage>,
    ): NativeLoopOutcome.Terminal {
        clearFinishResponseRetry(runId)
        clearEmptyCompletionContinue(runId)
        publicEvents.recordText(finish.response)
        sessionRecorder.appendMessage(
            toolContext,
            ModelMessage(role = "assistant", content = "$WITHHELD_FINISH_FALLBACK ${failure.code}"),
        )
        // The run's history keeps the finish it fell back to and what came after it, the failing round's calls included.
        val history = log.own()
        log.fellBack(round, withheldFinishDeliveredNotice(failure.code))
        val result = completed(runId, finish.response, obligationLedger.summarize(finish.completionOutcome))
        if (finish.closesChecklist) todoStore.closeChecklistOnSuccess(toolContext.sessionId, result, history, ::checklistClosed, nowEpochMillis)
        return terminalOutcome(
            toolContext.toHookContext(approvedConfirmation = hookContext.approvedConfirmation),
            result,
            summaryBuilder.build(),
            publicEvents,
            inputReason = failure.code,
        )
    }

    /** The run's checklist closed on its success (`todo.set`, `CLOSED_ON_SUCCESS`). */
    private fun checklistClosed(items: List<TodoItem>) = log.todo(items, cc.noharry.agent.runtime.log.records.TodoReason.CLOSED_ON_SUCCESS)

    private suspend fun appendBudgetWarningIfNeeded(
        toolContext: MaterializerContext,
        publicEvents: NativePublicEventBuffer,
        budgetTracker: LoopBudgetTracker,
    ) {
        val warning = budgetTracker.budgetWarningForRound() ?: return
        publicEvents.recordBudgetWarning(warning)
        val sections = mutableListOf(warning.toPromptJson())
        todoPromptSection(toolContext)?.let { sections += it }
        appendRuntimeNotice(toolContext, sections.joinToString(prefix = "Runtime context:\n", separator = "\n\n"))
    }

    private suspend fun appendTodoReminder(
        toolContext: MaterializerContext,
        reason: String,
    ): Boolean {
        val section = todoPromptSection(toolContext) ?: return false
        appendRuntimeNotice(toolContext, "Runtime todo reminder ($reason):\n$section")
        return true
    }

    private suspend fun todoPromptSection(toolContext: MaterializerContext): String? =
        toolContext.sessionId
            .takeIf { it.isNotBlank() }
            ?.let { effectiveTodoStore.load(it) }
            ?.toPromptSection()

    private fun appendRuntimeNotice(
        toolContext: MaterializerContext,
        content: String,
    ) {
        if (log.last()?.content == content) return
        val message = ModelMessage(role = "user", content = content)
        sessionRecorder.appendMessage(toolContext, message)
        log.notice(message)
    }

    private suspend fun memoryLessonsFor(scene: String?): List<RuntimeLesson> {
        val store = memoryStore ?: return emptyList()
        val sceneLessons = store.lessonsFor(scene)
        if (scene == null) return sceneLessons
        val globalLessons = store.lessonsFor(null)
        return (sceneLessons + globalLessons).distinctBy { runtimeMemoryLessonKey(it.content) }
    }

    private fun activateMemoryHintTools(
        toolContext: MaterializerContext,
        summaryBuilder: NativeLoopSummaryBuilder,
        selection: RuntimeMemorySelection,
        tools: List<McpToolRef>,
    ) {
        if (selection.capabilityQueries.isEmpty() || selection.maxPreactivatedTools <= 0) return
        val activated = linkedSetOf<String>()
        val available = activationStore.activated(toolContext.runId)
            .mapTo(linkedSetOf()) { it.toolName }
        for (query in selection.capabilityQueries) {
            val hits = rankMcpTools(tools, query, maxResults = MEMORY_HINT_ACTIVATION_TOP_K)
                .filter { queryCoverage(it.tool, query) >= MEMORY_HINT_MIN_COVERAGE }
            for (hit in hits) {
                if (activated.size >= selection.maxPreactivatedTools) return
                if (hit.tool.qualifiedName in available) break
                val schemaJson = hit.tool.descriptor.inputSchemaJson
                if (schemaJson.isBlank()) continue
                if (!activated.add(hit.tool.qualifiedName)) continue
                available += hit.tool.qualifiedName
                activationStore.activate(
                    runId = toolContext.runId,
                    tool = hit.tool,
                    schemaJson = schemaJson,
                    metadata = ToolActivationMetadata(source = MEMORY_HINT_ACTIVATION_SOURCE),
                )
                summaryBuilder.recordMemoryHintTool(hit.tool.qualifiedName)
                break
            }
        }
    }

    /**
     * This run's backend tools whose schema the model cannot see, as a tools-ready message after its history. Tools a
     * session carries over are not repeated once compaction has folded away where they were shown: the model finds
     * them again with search_tools, as Codex does, instead of every compaction re-sending dozens of schemas.
     */
    private fun announceDeferredTools(runId: String, toolContext: MaterializerContext) {
        if (backendToolExposure == BackendToolExposure.DIRECT) return
        val tools = activationStore.activated(runId).filter { it.metadata.source != SESSION_INHERITED_ACTIVATION_SOURCE }
        val conversation = log.conversation()
        val message = if (backendToolExposure == BackendToolExposure.NATIVE_DEFERRED) toolAdditionMessage(tools, conversation)
            else deferredToolsMessage(tools, conversation)
        message?.let { sessionRecorder.appendMessage(toolContext, it); log.announced(it) }
    }

    private suspend fun terminalOutcome(
        hookContext: HookContext,
        result: RuntimeResult,
        summary: NativeLoopSummary,
        publicEvents: NativePublicEventBuffer,
        inputReason: String = result.status.name,
    ): NativeLoopOutcome.Terminal {
        steeringQueue.close(result.runId, inputReason)
        steeringQueue.projectPublic(result.runId, publicEvents)
        hookChain.onRunFinished(result, hookContext)
        return NativeLoopOutcome.Terminal(result, summary, publicEvents.snapshot())
    }

    suspend fun resumeConfirmedToolUse(pending: PendingNativeToolUse, emitPublicEvent: suspend (AgentEvent) -> Unit = {}): NativeLoopOutcome =
        resumeAfterApproval(pending, null, emitPublicEvent)

    suspend fun resumeAfterApproval(
        pending: PendingNativeToolUse,
        deniedCode: String?,
        emitPublicEvent: suspend (AgentEvent) -> Unit,
    ): NativeLoopOutcome {
        val client = modelClient
        if (client == null) {
            val outcome = failed(
                pending.context.runId,
                ToolLoopFailure(RuntimeErrorCode.MODEL_LOOP_FAILED.wireCode, MODEL_CLIENT_NOT_CONFIGURED_MESSAGE),
            ).toTerminalOutcome()
            return emitTerminalProbeEvents(outcome)
        }
        val runId = pending.context.runId
        val publicEvents = NativePublicEventBuffer(runId, traceRedactor, emitPublicEvent, log::loopNotice, log::network)
        // The run's ledger as its span records it; its history is its span's, the paused call's placeholder last (4.2).
        obligationLedger.restore(log.obligations())
        persistedContextSuffix = pending.contextSuffix
        val resumedPromptResolver = promptResolver.withContextSuffix(persistedContextSuffix)
        val confirmedEvent = pending.toToolCallEvent()
        val confirmedToolSet = toolRegistry.tools(pending.context)
        log.calls.turnLog.toolSet = confirmedToolSet
        val executed = try {
            toolUseController.declarePendingBackendObligation(pending, confirmedToolSet)
            if (deniedCode == null) toolUseController.executeConfirmedToolUse(pending, publicEvents, confirmedToolSet)
                else declinedToolResult(pending, deniedCode, publicEvents, sessionRecorder)
        } catch (failure: LogFailedException) {
            throw failure
        } catch (cancelled: CancellationException) {
            // Cut while the approved call ran: the call is shown as a cut call, then the run's end (0.5 showed nothing).
            endResumedCall(pending, cancelledRunNotice(), cancelled = true)
            throw cancelled
        } catch (error: Exception) {
            endResumedCall(pending, failedRunNotice(RuntimeErrorCode.MODEL_LOOP_FAILED.wireCode), cancelled = false)
            throw error
        }
        if (deniedCode != null) {
            toolUseController.recordDeniedPendingBackendObligation(pending, confirmedToolSet, executed.resultJson)
        }
        // Observe-only: the confirmed tool executes outside the round runner; record it here.
        if (deniedCode == null) probeSink.emitProbeConfirmedToolExecution(
            toolName = pending.toolUse.toolName,
            callId = pending.toolCallId,
            argumentsJson = pending.toolUse.argumentsJson,
            ok = executed.parsed.ok,
            code = executed.parsed.code,
        )
        val result = pending.toToolCallEvent().toToolResultMessage(executed.resultJson, executed.images)
        // An approved call that fails goes on like any failed call: the model reads the failure and answers for it. The
        // approval was for that call alone; another attempt that needs one asks again.
        log.resumed(pending, result)
        return endingOutsideRounds {
            when (
                val outcome = continueLoop(
                    client = client,
                    runId = runId,
                    toolContext = pending.context,
                    hookContext = pending.context.toHookContext(approvedConfirmation = deniedCode == null),
                    summaryBuilder = NativeLoopSummaryBuilder(),
                    publicEvents = publicEvents,
                    budgetTracker = LoopBudgetTracker(loopBudget, nowEpochMillis, pending.budgetSnapshot),
                    modelRef = pending.context.modelRef,
                    promptResolverOverride = resumedPromptResolver,
                )
            ) {
                // Pause keeps the attachment open; DefaultAgentRuntime finalizes on eventual terminal.
                is NativeLoopOutcome.Terminal -> emitTerminalProbeEvents(outcome)
                else -> outcome
            }
        }
    }

    /**
     * The approved call [pending] was cut ([cancelled]) or failed while it ran, outside any round: the call with what is
     * known of its result in place of its placeholder, then [notice] end the run's history.
     */
    private fun endResumedCall(pending: PendingNativeToolUse, notice: ModelMessage, cancelled: Boolean) {
        log.resumeCut(pending, cancelled)
        if (cancelled) log.cancelled(notice) else log.failed(emptyList(), notice)
    }

    /**
     * Runs [block], the part of a run around its rounds: when it is cut or fails there (a hook, the summary before the
     * run, the loop itself) and the run's history has no end yet, what the run appended ends with a cancellation or
     * failure notice (2.3, "Runs 0.5 never recorded"). A log that failed stops the work as it is.
     */
    private suspend fun endingOutsideRounds(block: suspend () -> NativeLoopOutcome): NativeLoopOutcome = try {
        block()
    } catch (failure: LogFailedException) {
        throw failure
    } catch (cancelled: CancellationException) {
        endOutsideRounds(cancelledRunNotice(), cancelled = true)
        throw cancelled
    } catch (error: Exception) {
        endOutsideRounds(failedRunNotice(RuntimeErrorCode.MODEL_LOOP_FAILED.wireCode), cancelled = false)
        throw error
    }

    private fun endOutsideRounds(notice: ModelMessage, cancelled: Boolean) {
        if (log.ended) return
        if (cancelled) log.cancelled(notice) else log.failed(emptyList(), notice)
    }
}

/** The default byte limit of a thread's history (`AgentRuntimeBuilder.historyLimit`): 0.5's `SessionHistory` default. */
internal const val DEFAULT_HISTORY_LIMIT_BYTES = 4 * 1024 * 1024

/** A remembered capability preactivates a tool only when the tool has every term of it (search scores vary with the catalog). */
private const val MEMORY_HINT_MIN_COVERAGE = 1.0
private const val MEMORY_HINT_ACTIVATION_TOP_K = 3
private fun RuntimeResult.toTerminalOutcome(events: List<AgentEvent> = emptyList()): NativeLoopOutcome.Terminal =
    NativeLoopOutcome.Terminal(this, NativeLoopSummary(), events)
