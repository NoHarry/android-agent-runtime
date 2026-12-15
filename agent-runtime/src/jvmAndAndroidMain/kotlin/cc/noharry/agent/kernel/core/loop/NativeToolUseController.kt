@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.ServiceAnswerCheck
import cc.noharry.agent.spi.model.*
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.kernel.core.state.hasDuplicateJsonKeys
import cc.noharry.agent.kernel.core.state.normalizeTransportResult
import cc.noharry.agent.kernel.core.tools.*
import cc.noharry.agent.kernel.core.tools.answers
import cc.noharry.agent.kernel.core.trace.*
import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.PlatformReentrantLock
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

internal class NativeToolUseController(
    private val mcpRegistry: ToolProviderRegistry,
    private val workspace: WorkspacePort?,
    private val networkToolBackend: NetworkToolPort = NetworkToolPort.disabled(),
    private val execEngine: ExecEngine? = null,
    private val hookChain: HookChainPort,
    private val mcpDebugTraceSink: RuntimeMcpDebugTraceSink = RuntimeMcpDebugTraceSink.None,
    private val sessionRecorder: LoopSessionRecorder = LoopSessionRecorder.noop(),
    private val toolExecutionLimiter: ToolExecutionLimiter = ToolExecutionLimiter(),
    private val failureBreaker: ToolCallFailureBreaker = ToolCallFailureBreaker(),
    private val obligationLedger: RuntimeObligationLedger = RuntimeObligationLedger(),
    private val serviceAnswer: ServiceAnswerCheck = ServiceAnswerCheck.NONE,
    /** A call's body is about to run: the log appends its start, durable first when the tool acts (F3); the body's context. */
    private val beforeToolBody: suspend (callId: String, flushBeforeCall: Boolean) -> CoroutineContext =
        { _, _ -> EmptyCoroutineContext },
    /** An approved call is about to run in the form its gate let through: the log starts it with who approved it. */
    private val confirmedStart: (ModelEvent.ToolCall, DynamicToolSource?) -> Unit = { _, _ -> },
    private val activationStore: ToolActivationStore? = null,
    private val searchHistory: suspend (String) -> String = { workspaceMissingResult() },
) {
    private val toolResultImages = ToolResultImageStash()

    suspend fun handleWorkspaceTool(
        event: ModelEvent.ToolCall,
        toolResults: MutableList<ModelMessage>,
        context: MaterializerContext,
        summaryBuilder: NativeLoopSummaryBuilder,
        publicEvents: NativePublicEventBuffer,
        source: DynamicToolSource,
        reasoningContent: String?,
        thinkingSignature: String? = null,
    ): RoundOutcome? {
        val prepareStart = PlatformClock.monotonicNanos()
        return when (val prepared = prepareWorkspaceTool(event, context, source, reasoningContent)) {
            is PreparedToolUse.Denied -> finishDeniedToolUse(
                event = event,
                toolResults = toolResults,
                context = context,
                publicEvents = publicEvents,
                source = source,
                result = prepared.resultJson,
                reasoningContent = reasoningContent,
                thinkingSignature = thinkingSignature,
            )
            is PreparedToolUse.RequiresConfirmation -> prepared.outcome
            is PreparedToolUse.Allowed -> {
                val prepareMs = elapsedMs(prepareStart)
                val executeStart = PlatformClock.monotonicNanos()
                val execution = executeWorkspaceToolWithTelemetry(prepared.toolUse, context)
                val executionTiming = execution.telemetry.copy(
                    prepareDurationMs = prepareMs,
                    executeDurationMs = elapsedMs(executeStart),
                )
                val summaryStart = PlatformClock.monotonicNanos()
                summaryBuilder.recordToolResult(event.name, execution.resultJson)
                val telemetry = executionTiming.copy(summaryDurationMs = elapsedMs(summaryStart))
                finishAllowedToolUse(
                    event,
                    toolResults,
                    context,
                    publicEvents,
                    prepared.toolUse,
                    source,
                    execution.resultJson,
                    reasoningContent,
                    telemetry,
                    thinkingSignature = thinkingSignature,
                )
            }
        }
    }

    suspend fun handleBackendTool(
        event: ModelEvent.ToolCall,
        toolResults: MutableList<ModelMessage>,
        context: MaterializerContext,
        summaryBuilder: NativeLoopSummaryBuilder,
        publicEvents: NativePublicEventBuffer,
        toolSet: DynamicToolSet,
        reasoningContent: String?,
        thinkingSignature: String? = null,
    ): RoundOutcome? {
        return when (val authorization = prepareBackendTool(event, context, toolSet)) {
            is ToolAuthorization.Denied -> finishDeniedToolUse(
                event,
                toolResults,
                context,
                publicEvents,
                DynamicToolSource.BACKEND,
                authorization.resultJson,
                reasoningContent,
                thinkingSignature = thinkingSignature,
                summaryBuilder,
            )
            is ToolAuthorization.RequiresConfirmation -> requiresConfirmation(authorization, reasoningContent)
            is ToolAuthorization.Allowed -> {
                val result = executePreparedBackendTool(authorization, event, context)
                finishAllowedToolUse(
                    event, toolResults, context, publicEvents, authorization.toolUse, DynamicToolSource.BACKEND,
                    result, reasoningContent, thinkingSignature = thinkingSignature, summaryBuilder = summaryBuilder,
                )
            }
        }
    }

    suspend fun handleNetworkTool(
        event: ModelEvent.ToolCall,
        toolResults: MutableList<ModelMessage>,
        context: MaterializerContext,
        summaryBuilder: NativeLoopSummaryBuilder,
        publicEvents: NativePublicEventBuffer,
        reasoningContent: String?,
        thinkingSignature: String? = null,
    ): RoundOutcome? {
        return when (val authorization = authorizeWithDuplicateKeyGuard(event, DynamicToolSource.NETWORK, context)) {
            is ToolAuthorization.Denied -> {
                recordNetworkActivity(event, publicEvents, event.argumentsJson, NETWORK_ACTIVITY_HOOK_DENIED)
                finishDeniedToolUse(
                    event = event,
                    toolResults = toolResults,
                    context = context,
                    publicEvents = publicEvents,
                    source = DynamicToolSource.NETWORK,
                    result = authorization.resultJson,
                    reasoningContent = reasoningContent,
                    thinkingSignature = thinkingSignature,
                )
            }
            is ToolAuthorization.RequiresConfirmation -> {
                recordNetworkActivity(event, publicEvents, event.argumentsJson, NETWORK_ACTIVITY_HOOK_CONFIRMATION)
                requiresConfirmation(authorization, reasoningContent)
            }
            is ToolAuthorization.Allowed -> finishAuthorizedNetworkTool(
                event,
                toolResults,
                context,
                summaryBuilder,
                publicEvents,
                authorization.toolUse,
                reasoningContent,
                thinkingSignature,
            )
        }
    }

    suspend fun handleExecTool(
        event: ModelEvent.ToolCall,
        toolResults: MutableList<ModelMessage>,
        context: MaterializerContext,
        summaryBuilder: NativeLoopSummaryBuilder,
        publicEvents: NativePublicEventBuffer,
        toolSet: DynamicToolSet,
        budgetTracker: LoopBudgetTracker,
        reasoningContent: String?,
        thinkingSignature: String? = null,
    ): RoundOutcome? {
        val authorization = authorizeWithDuplicateKeyGuard(event, DynamicToolSource.EXEC, context)
        return when (authorization) {
            is ToolAuthorization.Denied -> finishDeniedToolUse(
                event,
                toolResults,
                context,
                publicEvents,
                DynamicToolSource.EXEC,
                authorization.resultJson,
                reasoningContent,
                thinkingSignature = thinkingSignature,
                summaryBuilder,
            )
            is ToolAuthorization.RequiresConfirmation -> requiresConfirmation(authorization, reasoningContent)
            is ToolAuthorization.Allowed -> finishAllowedExecTool(
                event,
                toolResults,
                context,
                summaryBuilder,
                publicEvents,
                toolSet,
                budgetTracker,
                authorization.toolUse,
                reasoningContent,
                thinkingSignature,
            )
        }
    }

    private suspend fun finishAllowedExecTool(
        event: ModelEvent.ToolCall,
        toolResults: MutableList<ModelMessage>,
        context: MaterializerContext,
        summaryBuilder: NativeLoopSummaryBuilder,
        publicEvents: NativePublicEventBuffer,
        toolSet: DynamicToolSet,
        budgetTracker: LoopBudgetTracker,
        toolUse: ToolUse,
        reasoningContent: String?,
        thinkingSignature: String?,
    ): RoundOutcome? {
        val engine = execEngine ?: return finishDeniedToolUse(
            event, toolResults, context, publicEvents, DynamicToolSource.EXEC, execEngineNotConfiguredResult(),
            reasoningContent, thinkingSignature, summaryBuilder,
        )
        val request = execRequest(context.runId, toolUse.argumentsJson)
        val bridge = RuntimeExecToolBridge(context, summaryBuilder, publicEvents, toolSet, budgetTracker)
        val resultJson = try {
            val result = toolExecutionLimiter.withPermit {
                engine.withEnginePermit { delegate ->
                    val body = beforeToolBody(event.id, true)
                    publicEvents.inToolContext(body) { delegate.run(request, bridge) }
                }
            }
            if (result.ok) {
                execSucceededResult(result.output)
            } else {
                execFailedResult(result.errorCode ?: RuntimeErrorCode.EXEC_FAILED.wireCode, result.message)
            }
        } catch (pause: ExecBridgePausedException) {
            return pause.outcome
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (!error.isCallFailure()) throw error
            execFailedResult(RuntimeErrorCode.EXEC_FAILED.wireCode, error.callFailureMessage("Exec failed."), retryable = error is Exception)
        }
        summaryBuilder.recordToolResult(event.name, resultJson)
        if (!toolUseResult(resultJson).ok) {
            summaryBuilder.recordBackendToolResult(event.name, resultJson)
        }
        return finishAllowedToolUse(
            event, toolResults, context, publicEvents, toolUse, DynamicToolSource.EXEC, resultJson,
            reasoningContent, thinkingSignature = thinkingSignature,
        )
    }

    private suspend fun finishAuthorizedNetworkTool(
        event: ModelEvent.ToolCall,
        toolResults: MutableList<ModelMessage>,
        context: MaterializerContext,
        summaryBuilder: NativeLoopSummaryBuilder,
        publicEvents: NativePublicEventBuffer,
        toolUse: ToolUse,
        reasoningContent: String?,
        thinkingSignature: String?,
    ): RoundOutcome? =
        when (val networkDecision = networkToolBackend.authorize(context.runId, toolUse.toolName, toolUse.argumentsJson)) {
            NetworkToolPolicyDecision.Allowed -> finishAllowedNetworkTool(
                event,
                toolResults,
                context,
                summaryBuilder,
                publicEvents,
                toolUse,
                reasoningContent,
                thinkingSignature,
            )
            is NetworkToolPolicyDecision.Denied -> {
                recordNetworkActivity(event, publicEvents, toolUse.argumentsJson, NETWORK_ACTIVITY_POLICY_DENIED)
                finishDeniedToolUse(
                    event,
                    toolResults,
                    context,
                    publicEvents,
                    DynamicToolSource.NETWORK,
                    networkDecision.resultJson,
                    reasoningContent,
                    thinkingSignature = thinkingSignature,
                )
            }
            is NetworkToolPolicyDecision.RequiresConfirmation -> {
                recordNetworkActivity(event, publicEvents, toolUse.argumentsJson, NETWORK_ACTIVITY_CONFIRMATION_REQUIRED)
                RoundOutcome.RequiresConfirmation(
                    prompt = networkDecision.prompt,
                    pendingToolUse = PendingNativeToolUse(
                        toolUse = toolUse,
                        context = context,
                        backendToolName = null,
                        toolCallId = event.id,
                        reasoningContent = reasoningContent,
                        approvedInvocation = freezeApprovedInvocation(toolUse, context),
                    ),
                )
            }
        }

    private suspend fun finishAllowedNetworkTool(
        event: ModelEvent.ToolCall,
        toolResults: MutableList<ModelMessage>,
        context: MaterializerContext,
        summaryBuilder: NativeLoopSummaryBuilder,
        publicEvents: NativePublicEventBuffer,
        toolUse: ToolUse,
        reasoningContent: String?,
        thinkingSignature: String?,
    ): RoundOutcome? {
        val execution = executeNetworkToolWithTelemetry(toolUse)
        val activity = networkToolBackend.activityResult(execution.resultJson)
        recordNetworkActivity(
            event = event,
            publicEvents = publicEvents,
            argumentsJson = toolUse.argumentsJson,
            decision = NETWORK_ACTIVITY_ALLOWED,
            statusCode = activity.statusCode,
            truncated = activity.truncated,
        )
        summaryBuilder.recordToolResult(event.name, execution.resultJson)
        return finishAllowedToolUse(
            event = event,
            toolResults = toolResults,
            context = context,
            publicEvents = publicEvents,
            toolUse = toolUse,
            source = DynamicToolSource.NETWORK,
            result = execution.resultJson,
            reasoningContent = reasoningContent,
            telemetry = execution.telemetry,
            thinkingSignature = thinkingSignature,
        )
    }

    suspend fun prepareBackendTool(
        event: ModelEvent.ToolCall,
        context: MaterializerContext,
        toolSet: DynamicToolSet,
    ): ToolAuthorization {
        fun denied(result: String, descriptor: RuntimeActionDescriptor? = toolSet.actionDescriptor(event.name)): ToolAuthorization.Denied {
            recordDeniedBackendObligation(context.runId, toolSet, event, result, descriptor)
            return ToolAuthorization.Denied(result)
        }
        if (!mcpRegistry.isConfigured) return denied(mcpProviderNotConfiguredResult())
        if (hasDuplicateJsonKeys(event.argumentsJson)) {
            return denied(duplicateJsonKeysResult(event.name))
        }
        val arguments = when (val parsed = parseToolArguments(event.name, event.argumentsJson)) {
            is ParsedToolArguments.Invalid -> return denied(parsed.resultJson)
            is ParsedToolArguments.Valid -> parsed.arguments
        }
        val backendToolName = toolSet.backendToolName(event.name) ?: event.name
        val liveRef = mcpRegistry.toolRef(backendToolName, context)
            ?: return denied(unknownBackendToolResult(backendToolName))
        val actionDescriptor = liveRef.actionDescriptor()
        val effectiveSchema = liveRef.descriptor.inputSchemaJson
        when (val validation = validateBackendToolArguments(event.name, arguments, effectiveSchema)) {
            is ToolArgumentValidationResult.Invalid -> return denied(validation.resultJson(), actionDescriptor)
            is ToolArgumentValidationResult.Valid -> Unit
        }
        val activated = toolSet.executionPolicy(event.name)
        val executionPolicy = activated?.takeIf { it.requiresApproval } ?: liveRef.executionPolicy
        val obligationId = obligationLedger.declareRequiredMutating(context.runId, actionDescriptor, event.argumentsJson)?.obligationId
        val authorized = hookChain.authorizeToolUse(
            event = event,
            source = DynamicToolSource.BACKEND,
            context = context,
            backendToolName = backendToolName,
            parsedArguments = arguments,
            schemaJson = effectiveSchema,
            executionPolicy = executionPolicy,
            actionDescriptor = actionDescriptor,
        ).validatedBackendRewrite(event.name, effectiveSchema)
        if (authorized is ToolAuthorization.Denied) return denied(authorized.resultJson, actionDescriptor)
        return finalizeBackendAuthorization(
            authorized, event, context, backendToolName, executionPolicy, liveRef, effectiveSchema,
            actionDescriptor, event.argumentsJson, obligationId,
        )
    }

    suspend fun prepareTerminalTool(
        event: ModelEvent.ToolCall,
        context: MaterializerContext,
    ): ToolAuthorization =
        authorizeWithDuplicateKeyGuard(event, DynamicToolSource.TERMINAL, context)

    suspend fun prepareInteractionTool(event: ModelEvent.ToolCall, context: MaterializerContext): ToolAuthorization =
        authorizeWithDuplicateKeyGuard(event, DynamicToolSource.INTERACTION, context)

    private suspend fun authorizeWithDuplicateKeyGuard(
        event: ModelEvent.ToolCall,
        source: DynamicToolSource,
        context: MaterializerContext,
    ): ToolAuthorization {
        if (hasDuplicateJsonKeys(event.argumentsJson)) {
            return ToolAuthorization.Denied(duplicateJsonKeysResult(event.name))
        }
        return hookChain.authorizeToolUse(event, source, context).rejectDuplicateKeys(event.name)
    }

    suspend fun recordTerminalToolUse(
        toolUse: ToolUse,
        resultJson: String,
        context: MaterializerContext,
    ) {
        hookChain.recordPostToolUse(toolUse, resultJson, context)
    }

    suspend fun executeBackendToolUse(
        toolUse: ToolUse,
        context: MaterializerContext,
        backendToolName: String?,
        permitAlreadyHeld: Boolean = false,
        executionPolicy: EffectiveToolExecutionPolicy? = null,
        resolvedRef: McpToolRef? = null,
        verifyAuthorizedRef: Boolean = false,
    ): String =
        executeBackendToolOutcome(
            toolUse, context, backendToolName, permitAlreadyHeld, executionPolicy,
            resolvedRef = resolvedRef, verifyAuthorizedRef = verifyAuthorizedRef,
        ).json

    suspend fun executeConfirmedToolUse(
        pending: PendingNativeToolUse,
        publicEvents: NativePublicEventBuffer,
        toolSet: DynamicToolSet? = null,
    ): ConfirmedToolUseResult {
        val context = pending.context
        val authorized = authorizeConfirmedToolUse(pending, toolSet)
        if (authorized is ConfirmedAuthorization.Rejected) {
            return confirmedResult(authorized.resultJson, pending.toolUse.source)
        }
        val approved = authorized as ConfirmedAuthorization.Approved
        val confirmedToolUse = approved.toolUse
        val confirmedEvent = pending.toToolCallEvent(confirmedToolUse)
        confirmedStart(confirmedEvent, confirmedToolUse.source.toDynamicToolSource())
        publicEvents.recordStarted(confirmedEvent.id, confirmedEvent.name, confirmedEvent.argumentsJson)
        val execution = executeConfirmedBody(
            pending, confirmedToolUse, approved.descriptor, approved.resolvedRef, approved.canonicalArgumentsJson, toolSet,
        )
        if (confirmedToolUse.source == ToolSource.NETWORK) {
            val activity = networkToolBackend.activityResult(execution.resultJson)
            recordNetworkActivity(
                event = confirmedEvent,
                publicEvents = publicEvents,
                argumentsJson = confirmedToolUse.argumentsJson,
                decision = NETWORK_ACTIVITY_ALLOWED,
                statusCode = activity.statusCode,
                truncated = activity.truncated,
            )
        }
        publicEvents.recordFinished(confirmedEvent.id, confirmedEvent.name, execution.resultJson)
        hookChain.recordPostToolUse(confirmedToolUse, execution.resultJson, context)
        val images = toolResultImages.take(confirmedEvent.id)
        sessionRecorder.recordToolFinishedWithImages(
            context = context,
            event = confirmedEvent,
            source = confirmedToolUse.source.toDynamicToolSource(),
            resultJson = execution.resultJson,
            images = images,
            telemetry = execution.telemetry,
        )
        return confirmedResult(execution.resultJson, confirmedToolUse.source, images)
    }

    private suspend fun authorizeConfirmedToolUse(
        pending: PendingNativeToolUse,
        toolSet: DynamicToolSet?,
    ): ConfirmedAuthorization {
        val context = pending.context
        val descriptor = pending.actionDescriptor ?: toolSet?.actionDescriptor(pending.toolUse.toolName)
        val candidate = when (
            val decision = hookChain.preToolUseOutcome(pending.toolUse, context.toHookContext(approvedConfirmation = true))
        ) {
            is PreToolUseOutcome.Allowed -> decision.toolUse
            is PreToolUseOutcome.RequiresConfirmation -> {
                if (decision.alwaysAsk && !pending.alwaysAsk) {
                    val result = approvalDriftRejectedResult(
                        pending.toolUse.toolName,
                        "Post-confirmation hook escalated approval requirement to alwaysAsk; fresh confirmation required.",
                    )
                    obligationLedger.recordConfirmedDeniedObligation(pending, descriptor, result)
                    return ConfirmedAuthorization.Rejected(result)
                }
                decision.toolUse
            }
            is PreToolUseOutcome.Denied -> {
                val result = hookDeniedResult(decision.code, decision.reason)
                obligationLedger.recordConfirmedDeniedObligation(pending, descriptor, result)
                return ConfirmedAuthorization.Rejected(result)
            }
            is PreToolUseOutcome.BlockedAndContinue -> {
                val result = hookBlockedAndContinueResult(decision.reason, decision.prompt)
                obligationLedger.recordConfirmedDeniedObligation(pending, descriptor, result)
                return ConfirmedAuthorization.Rejected(result)
            }
        }
        return when (val validated = validateConfirmedCandidate(pending, candidate, toolSet, descriptor, mcpRegistry, activationStore)) {
            is ConfirmedCandidateValidation.Rejected -> {
                obligationLedger.recordConfirmedDeniedObligation(pending, descriptor, validated.resultJson)
                ConfirmedAuthorization.Rejected(validated.resultJson)
            }
            is ConfirmedCandidateValidation.Valid -> ConfirmedAuthorization.Approved(
                toolUse = candidate,
                descriptor = descriptor,
                resolvedRef = validated.resolvedRef,
                canonicalArgumentsJson = validated.canonicalArgumentsJson,
            )
        }
    }

    private suspend fun executeConfirmedBody(
        pending: PendingNativeToolUse,
        confirmedToolUse: ToolUse,
        descriptor: RuntimeActionDescriptor?,
        resolvedRef: McpToolRef?,
        canonicalArgumentsJson: String?,
        toolSet: DynamicToolSet?,
    ): WorkspaceExecutionResult {
        val context = pending.context
        return when (confirmedToolUse.source) {
            ToolSource.BACKEND -> {
                val obligationArgs = pending.effectiveObligationArgumentsJson()
                descriptor?.let { obligationLedger.declareRequiredMutating(context.runId, it, obligationArgs) }
                val policy = resolvedRef?.executionPolicy ?: pending.executionPolicy ?: toolSet?.executionPolicy(confirmedToolUse.toolName)
                val dispatchToolUse = canonicalArgumentsJson?.let { confirmedToolUse.copy(argumentsJson = it) } ?: confirmedToolUse
                executeBackendWithObligation(
                    toolUse = dispatchToolUse,
                    context = context,
                    backendToolName = pending.backendToolName ?: confirmedToolUse.toolName,
                    policy = policy,
                    descriptor = descriptor,
                    obligationArgsJson = obligationArgs,
                    explicitObligationId = obligationLedger.resolveConfirmedObligationId(pending, descriptor),
                    resolvedRef = resolvedRef,
                ).let(::WorkspaceExecutionResult)
            }
            ToolSource.NATIVE_READ,
            ToolSource.NATIVE_WRITE,
            -> executeWorkspaceToolWithTelemetry(confirmedToolUse, context)
            ToolSource.NETWORK -> {
                networkToolBackend.rememberConfirmed(context.runId, confirmedToolUse.argumentsJson)
                executeNetworkToolWithTelemetry(confirmedToolUse)
            }
            ToolSource.EXEC -> hookDeniedResult(
                RuntimeErrorCode.UNSUPPORTED_NATIVE_TOOL.wireCode,
                "Confirmed exec tool source is not executable from a nested confirmation.",
            ).let(::WorkspaceExecutionResult)
            else -> hookDeniedResult(
                RuntimeErrorCode.UNSUPPORTED_NATIVE_TOOL.wireCode,
                "Confirmed tool source is not executable.",
            ).let(::WorkspaceExecutionResult)
        }
    }

    suspend fun prepareWorkspaceTool(
        event: ModelEvent.ToolCall,
        context: MaterializerContext,
        source: DynamicToolSource,
        reasoningContent: String?,
    ): PreparedToolUse =
        when (val authorization = authorizeWithDuplicateKeyGuard(event, source, context)) {
            is ToolAuthorization.Denied -> PreparedToolUse.Denied(authorization.resultJson)
            is ToolAuthorization.RequiresConfirmation -> PreparedToolUse.RequiresConfirmation(
                requiresConfirmation(authorization, reasoningContent),
            )
            is ToolAuthorization.Allowed -> PreparedToolUse.Allowed(authorization.toolUse)
        }

    suspend fun executeWorkspaceTool(
        event: ModelEvent.ToolCall,
        context: MaterializerContext,
    ): String =
        executeWorkspaceToolWithTelemetry(event, context).resultJson

    suspend fun executeWorkspaceToolWithTelemetry(
        event: ModelEvent.ToolCall,
        context: MaterializerContext,
    ): WorkspaceExecutionResult =
        executeWorkspaceToolWithTelemetry(
            ToolUse(
                toolName = event.name,
                argumentsJson = event.argumentsJson,
                source = DynamicToolSource.NATIVE_READ.toToolSource(),
                toolCallId = event.id,
            ),
            context,
        )

    suspend fun executeWorkspaceToolWithTelemetry(
        toolUse: ToolUse,
        context: MaterializerContext,
        permitAlreadyHeld: Boolean = false,
    ): WorkspaceExecutionResult {
        val execute = suspend {
            if (toolUse.toolName == "search_history") WorkspaceExecutionResult(searchHistory(toolUse.argumentsJson))
            else workspace?.execute(toolUse.toolName, toolUse.argumentsJson, context.toWorkspaceCallContext())
                ?: WorkspaceExecutionResult(workspaceMissingResult())
        }
        val flushBeforeCall = toolUse.source == ToolSource.NATIVE_WRITE ||
            toolUse.toolName == "spawn_agent" || toolUse.toolName == "cancel_agent"
        val runWithBody = suspend {
            withContext(beforeToolBody(toolUse.toolCallId, flushBeforeCall)) { execute() }
        }
        return if (permitAlreadyHeld) runWithBody() else toolExecutionLimiter.withPermit(runWithBody)
    }

    suspend fun executeNetworkToolWithTelemetry(
        toolUse: ToolUse,
        permitAlreadyHeld: Boolean = false,
    ): WorkspaceExecutionResult {
        val execute = suspend {
            val body = beforeToolBody(toolUse.toolCallId, toolUse.toolName != "web_search")
            withContext(body) { WorkspaceExecutionResult(networkToolBackend.execute(toolUse.toolName, toolUse.argumentsJson)) }
        }
        return if (permitAlreadyHeld) execute() else toolExecutionLimiter.withPermit(execute)
    }

    suspend fun finishAllowedToolUse(
        event: ModelEvent.ToolCall,
        toolResults: MutableList<ModelMessage>,
        context: MaterializerContext,
        publicEvents: NativePublicEventBuffer,
        toolUse: ToolUse,
        source: DynamicToolSource,
        result: String,
        reasoningContent: String?,
        telemetry: WorkspaceExecutionTelemetry = WorkspaceExecutionTelemetry(),
        thinkingSignature: String? = null,
        summaryBuilder: NativeLoopSummaryBuilder? = null,
    ): RoundOutcome? {
        val publicFinishStart = PlatformClock.monotonicNanos()
        val images = toolResultImages.take(event.id)
        publicEvents.recordFinished(event.id, event.name, result)
        sessionRecorder.recordToolFinishedWithImages(
            context = context,
            event = event,
            source = source,
            resultJson = result,
            images = images,
            telemetry = telemetry.copy(publicFinishDurationMs = elapsedMs(publicFinishStart)),
        )
        if (source == DynamicToolSource.BACKEND || source == DynamicToolSource.EXEC) {
            summaryBuilder?.recordBackendToolResult(event.name, result)
        }
        hookChain.recordPostToolUse(toolUse, result, context)
        appendToolResult(toolResults, event, result, reasoningContent, thinkingSignature, images)
        return null
    }

    private suspend fun recordNetworkActivity(
        event: ModelEvent.ToolCall,
        publicEvents: NativePublicEventBuffer,
        argumentsJson: String,
        decision: String,
        statusCode: Int? = null,
        truncated: Boolean = false,
    ) {
        publicEvents.recordNetworkActivity(
            toolCallId = event.id,
            toolName = event.name,
            domain = networkToolBackend.activityDomain(event.name, argumentsJson),
            decision = decision,
            statusCode = statusCode,
            truncated = truncated,
        )
    }

    private fun McpToolRef.actionDescriptor() = RuntimeActionDescriptor(
        providerId = serverId,
        actionName = originalToolName,
        effectKind = executionPolicy.effectKind,
        impact = parseCompletionImpact(descriptor.completionImpact),
    )

    suspend fun executePreparedBackendTool(
        authorization: ToolAuthorization.Allowed,
        event: ModelEvent.ToolCall,
        context: MaterializerContext,
        permitAlreadyHeld: Boolean = false,
    ): String {
        val ref = checkNotNull(authorization.resolvedRef)
        return executeBackendWithObligation(
            toolUse = authorization.toolUse,
            context = context,
            backendToolName = ref.qualifiedName,
            policy = authorization.executionPolicy,
            descriptor = ref.actionDescriptor(),
            obligationArgsJson = event.argumentsJson,
            permitAlreadyHeld = permitAlreadyHeld,
            resolvedRef = ref,
            verifyAuthorizedRef = true,
        )
    }

    private suspend fun executeBackendWithObligation(
        toolUse: ToolUse,
        context: MaterializerContext,
        backendToolName: String,
        policy: EffectiveToolExecutionPolicy?,
        descriptor: RuntimeActionDescriptor?,
        obligationArgsJson: String,
        permitAlreadyHeld: Boolean = false,
        explicitObligationId: String? = null,
        resolvedRef: McpToolRef? = null,
        verifyAuthorizedRef: Boolean = false,
    ): String {
        val obligationId = explicitObligationId ?: obligationLedger.requiredObligationId(context.runId, descriptor, obligationArgsJson)
        val resolvedPolicy = policy ?: resolvedRef?.executionPolicy
            ?: if (mcpRegistry.isConfigured) mcpRegistry.executionPolicy(backendToolName, context) else null
        val allowTransportRetry = resolvedPolicy?.retryableOnTransportLoss == true
        val dispatch = BackendDispatch { obligationId?.let { obligationLedger.markStarted(it) } }
        val outcome = try {
            executeBackendToolOutcome(
                toolUse, context, backendToolName, permitAlreadyHeld, resolvedPolicy, dispatch, resolvedRef, verifyAuthorizedRef,
            )
        } catch (cancelled: CancellationException) {
            obligationLedger.recordBackendCancellation(descriptor, obligationId, toolUse.toolName, dispatch.dispatched)
            throw cancelled
        } catch (failure: RuntimeException) {
            obligationLedger.recordBackendException(descriptor, obligationId, failure, allowTransportRetry, dispatch.dispatched)
            throw failure
        }
        obligationLedger.recordBackendOutcome(descriptor, obligationId, outcome.json, explicitCommitStatus = outcome.commitStatus)
        return outcome.json
    }

    private class BackendDispatch(private val onStart: () -> Unit = {}) {
        var dispatched = false
            private set

        fun start() {
            dispatched = true
            onStart()
        }
    }

    private suspend fun executeBackendToolOutcome(
        toolUse: ToolUse,
        context: MaterializerContext,
        backendToolName: String?,
        permitAlreadyHeld: Boolean = false,
        executionPolicy: EffectiveToolExecutionPolicy? = null,
        dispatch: BackendDispatch = BackendDispatch(),
        resolvedRef: McpToolRef? = null,
        verifyAuthorizedRef: Boolean = false,
    ): BackendOutcome {
        if (!mcpRegistry.isConfigured) return BackendOutcome(mcpProviderNotConfiguredResult())
        val qualifiedName = backendToolName ?: toolUse.toolName
        failureBreaker.trippedFailure(context.runId, qualifiedName, toolUse.argumentsJson)?.let { tripped ->
            return BackendOutcome(backendRepeatedFailureResult(qualifiedName, tripped))
        }
        val policy = executionPolicy ?: resolvedRef?.executionPolicy ?: mcpRegistry.executionPolicy(qualifiedName, context)
        val operationId = nextLogicalOperationId(context.runId, toolUse.toolCallId, qualifiedName)
        sessionRecorder.recordBackendReadOnly(toolUse.toolCallId, policy?.effectKind == RuntimeEffectKind.READ_ONLY)
        var bodyContext: CoroutineContext? = null
        val acquireBody: suspend () -> CoroutineContext = {
            bodyContext ?: beforeToolBody(toolUse.toolCallId, policy?.flushBeforeCall != false).also { bodyContext = it }
        }
        val execute = suspend {
            executeWithTransportLossRetry(
                allowTransportRetry = policy?.retryableOnTransportLoss == true,
                serviceAnswer = serviceAnswer,
                notFound = { BackendOutcome(unknownBackendToolResult(qualifiedName)) },
                onAttemptRouted = { mcpDebugTraceSink.recordRoutedTrace(it, context, toolUse.argumentsJson) },
                onFinalRouted = { toolResultImages.put(toolUse.toolCallId, it.result.images) },
                wasDispatched = { dispatch.dispatched },
                mayMutate = policy?.effectKind != RuntimeEffectKind.READ_ONLY,
                verifyTarget = { mcpRegistry.verifyAuthorizedDispatchTarget(qualifiedName, context, resolvedRef, verifyAuthorizedRef) },
                invoke = { target ->
                    mcpRegistry.dispatchBackendCall(
                        target.ref, qualifiedName, toolUse.argumentsJson, context, operationId, acquireBody, target.snapshotVersion,
                        dispatch::start,
                    )
                },
            )
        }
        val outcome = try {
            if (permitAlreadyHeld) execute() else toolExecutionLimiter.withPermit(execute)
        } catch (cancelled: CancellationException) {
            if (bodyContext != null && !dispatch.dispatched) recordUndispatchedCancellation(context, toolUse)
            throw cancelled
        }
        if (!dispatch.dispatched) return outcome
        failureBreaker.record(context.runId, qualifiedName, toolUse.argumentsJson, backendToolCallResult(outcome.json), outcome.serviceAnswered)
        return outcome
    }

    private fun recordUndispatchedCancellation(context: MaterializerContext, toolUse: ToolUse) {
        val event = ModelEvent.ToolCall(toolUse.toolCallId, toolUse.toolName, toolUse.argumentsJson)
        val result = cancelledToolResult(toolUse.toolName, RuntimeCommitStatus.NOT_COMMITTED.name)
        sessionRecorder.recordToolFinished(context, event, DynamicToolSource.BACKEND, result)
    }

    suspend fun finishDeniedToolUse(
        event: ModelEvent.ToolCall,
        toolResults: MutableList<ModelMessage>,
        context: MaterializerContext,
        publicEvents: NativePublicEventBuffer,
        source: DynamicToolSource,
        result: String,
        reasoningContent: String?,
        thinkingSignature: String? = null,
        summaryBuilder: NativeLoopSummaryBuilder? = null,
    ): RoundOutcome? {
        publicEvents.recordFinished(event.id, event.name, result)
        sessionRecorder.recordToolFinished(context, event, source, result)
        if (source == DynamicToolSource.BACKEND) {
            summaryBuilder?.recordBackendToolResult(event.name, result)
        }
        appendToolResult(toolResults, event, result, reasoningContent, thinkingSignature)
        return null
    }

    fun declareRequiredBackendObligation(
        runId: String,
        toolSet: DynamicToolSet,
        event: ModelEvent.ToolCall,
    ) {
        val descriptor = toolSet.actionDescriptor(event.name) ?: return
        obligationLedger.declareRequiredMutating(runId, descriptor, event.argumentsJson)
    }

    fun recordDeniedBackendObligation(
        runId: String,
        toolSet: DynamicToolSet,
        event: ModelEvent.ToolCall,
        resultJson: String,
        descriptor: RuntimeActionDescriptor? = toolSet.actionDescriptor(event.name),
    ) {
        if (descriptor == null) return
        val obligation = obligationLedger.declareRequiredMutating(runId, descriptor, event.argumentsJson) ?: return
        obligationLedger.recordBackendDenied(descriptor, obligation.obligationId, resultJson, RuntimeActionStatus.DENIED, RuntimeCommitStatus.NOT_COMMITTED)
    }

    fun declarePendingBackendObligation(pending: PendingNativeToolUse, toolSet: DynamicToolSet?) =
        obligationLedger.declarePendingBackendObligation(pending, toolSet)

    fun recordDeniedPendingBackendObligation(pending: PendingNativeToolUse, toolSet: DynamicToolSet?, resultJson: String) {
        if (pending.toolUse.source != ToolSource.BACKEND) return
        val descriptor = pending.actionDescriptor ?: toolSet?.actionDescriptor(pending.toolUse.toolName)
        obligationLedger.recordConfirmedDeniedObligation(pending, descriptor, resultJson)
    }

    private fun requiresConfirmation(
        authorization: ToolAuthorization.RequiresConfirmation,
        reasoningContent: String?,
    ): RoundOutcome =
        RoundOutcome.RequiresConfirmation(
            prompt = authorization.prompt,
            pendingToolUse = authorization.pending.copy(reasoningContent = reasoningContent),
        )

    private fun appendToolResult(
        toolResults: MutableList<ModelMessage>,
        event: ModelEvent.ToolCall,
        result: String,
        reasoningContent: String?,
        thinkingSignature: String? = null,
        images: List<ModelImage> = emptyList(),
    ) {
        toolResults += event.toAssistantToolCallMessage(reasoningContent, thinkingSignature)
        toolResults += event.toToolResultMessage(result, images)
    }

    private inner class RuntimeExecToolBridge(
        private val context: MaterializerContext,
        private val summaryBuilder: NativeLoopSummaryBuilder,
        private val publicEvents: NativePublicEventBuffer,
        private val toolSet: DynamicToolSet,
        private val budgetTracker: LoopBudgetTracker,
    ) : ExecToolBridge {
        override suspend fun callTool(name: String, argumentsJson: String): String {
            budgetTracker.recordToolCall()?.let { failure ->
                summaryBuilder.recordToolCall(name, argumentsJson)
                return execFailedResult(failure.code, failure.message).also { result ->
                    summaryBuilder.recordBackendToolResult(name, result)
                }
            }
            val event = ModelEvent.ToolCall(
                id = "exec-${context.runId}-${nextExecToolId()}",
                name = name,
                argumentsJson = argumentsJson,
            )
            val source = toolSet.sourceFor(name)
            summaryBuilder.recordToolCall(name, argumentsJson)
            sessionRecorder.recordToolStarted(context, event, source)
            publicEvents.recordStarted(event.id, name, argumentsJson)
            return executeExecNestedTool(event, source, context, summaryBuilder, publicEvents, toolSet)
        }

        override suspend fun emitOutput(text: String) {
            publicEvents.recordExecOutput(text)
        }
    }

    private suspend fun executeExecNestedTool(
        event: ModelEvent.ToolCall,
        source: DynamicToolSource?,
        context: MaterializerContext,
        summaryBuilder: NativeLoopSummaryBuilder,
        publicEvents: NativePublicEventBuffer,
        toolSet: DynamicToolSet,
    ): String =
        when (source) {
            DynamicToolSource.NATIVE_READ,
            DynamicToolSource.NATIVE_WRITE,
            -> finishExecNestedAuthorizedTool(event, context, publicEvents, source) {
                executeWorkspaceToolWithTelemetry(it, context, permitAlreadyHeld = true)
            }
            DynamicToolSource.NETWORK -> finishExecNestedAuthorizedTool(event, context, publicEvents, source) {
                executeNetworkToolWithTelemetry(it, permitAlreadyHeld = true)
            }
            DynamicToolSource.BACKEND -> finishExecNestedBackendTool(event, context, publicEvents, toolSet)
            DynamicToolSource.NATIVE_TODO,
            DynamicToolSource.INTERACTION,
            DynamicToolSource.TERMINAL,
            DynamicToolSource.EXEC,
            null,
            -> unsupportedToolResult(event.name).also {
                publicEvents.recordFinished(event.id, event.name, it)
                sessionRecorder.recordToolFinished(context, event, source, it)
            }
        }.also { result ->
            summaryBuilder.recordToolResult(event.name, result)
            if (source == DynamicToolSource.BACKEND || source == null) {
                summaryBuilder.recordBackendToolResult(event.name, result)
            }
        }

    private suspend fun finishExecNestedBackendTool(
        event: ModelEvent.ToolCall,
        context: MaterializerContext,
        publicEvents: NativePublicEventBuffer,
        toolSet: DynamicToolSet,
    ): String {
        return when (val authorization = prepareBackendTool(event, context, toolSet)) {
            is ToolAuthorization.Denied -> {
                finishExecNestedDenied(event, context, publicEvents, DynamicToolSource.BACKEND, authorization.resultJson)
            }
            is ToolAuthorization.RequiresConfirmation -> throw ExecBridgePausedException(requiresConfirmation(authorization, null))
            is ToolAuthorization.Allowed -> {
                val result = executePreparedBackendTool(authorization, event, context, permitAlreadyHeld = true)
                hookChain.recordPostToolUse(authorization.toolUse, result, context)
                publicEvents.recordFinished(event.id, event.name, result)
                // Exec scripts get text only; the EventLog still keeps the images and the stash drains.
                val images = toolResultImages.take(event.id)
                sessionRecorder.recordToolFinishedWithImages(context, event, DynamicToolSource.BACKEND, result, images)
                result
            }
        }
    }

    private suspend fun finishExecNestedAuthorizedTool(
        event: ModelEvent.ToolCall,
        context: MaterializerContext,
        publicEvents: NativePublicEventBuffer,
        source: DynamicToolSource,
        execute: suspend (ToolUse) -> WorkspaceExecutionResult,
    ): String =
        when (val authorization = authorizeWithDuplicateKeyGuard(event, source, context)) {
            is ToolAuthorization.Denied -> finishExecNestedDenied(event, context, publicEvents, source, authorization.resultJson)
            is ToolAuthorization.RequiresConfirmation -> throw ExecBridgePausedException(requiresConfirmation(authorization, null))
            is ToolAuthorization.Allowed -> {
                val execution = execute(authorization.toolUse)
                hookChain.recordPostToolUse(authorization.toolUse, execution.resultJson, context)
                publicEvents.recordFinished(event.id, event.name, execution.resultJson)
                sessionRecorder.recordToolFinished(context, event, source, execution.resultJson, execution.telemetry)
                execution.resultJson
            }
        }

    private suspend fun finishExecNestedDenied(
        event: ModelEvent.ToolCall,
        context: MaterializerContext,
        publicEvents: NativePublicEventBuffer,
        source: DynamicToolSource?,
        resultJson: String,
    ): String {
        publicEvents.recordFinished(event.id, event.name, resultJson)
        sessionRecorder.recordToolFinished(context, event, source, resultJson)
        return resultJson
    }
}
