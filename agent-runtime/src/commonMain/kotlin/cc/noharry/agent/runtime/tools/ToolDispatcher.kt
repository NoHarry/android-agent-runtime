@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.tools

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ApprovalSource
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.ToolPolicyDecision
import cc.noharry.agent.session.ToolPolicyEvaluator
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.EffectiveToolExecutionPolicy
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolExecutionPolicyResolver
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolProviderStatus
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.model.ModelTool
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One resolved tool entry registered from a generic [ToolProvider]. */
internal data class RegisteredTool(
    val exposedName: String,
    val provider: ToolProvider,
    val descriptor: ToolDescriptor,
    val effectKind: RuntimeEffectKind,
    val completionImpact: CompletionImpact,
    val executionPolicy: EffectiveToolExecutionPolicy,
) {
    val isActing: Boolean get() = effectKind != RuntimeEffectKind.READ_ONLY
    val isRequiredOnCall: Boolean get() = effectKind == RuntimeEffectKind.MUTATING && completionImpact == CompletionImpact.REQUIRED_ON_CALL
}

/** Input passed to [ToolDispatcher.preflight] and [ToolDispatcher.execute]. */
internal data class ToolDispatchRequest(
    val sessionId: SessionId,
    val turnId: TurnId,
    val spanId: String,
    val callId: String,
    val toolName: String,
    val argumentsJson: String,
    val approvalPolicy: ApprovalPolicy,
    val rememberedDomains: Set<String> = emptySet(),
    val deadlineEpochMillis: Long? = null,
    val approvedSnapshot: FrozenApprovedInvocation? = null,
    val approvedBy: ApprovalSource? = null,
    val policyEvaluator: ToolPolicyEvaluator? = null,
)

/** Result of tool policy, schema/duplicate-key, and cryptographic approval-binding preflight. */
internal sealed interface ToolPreflight {
    data class Rejected(val errorCode: String, val resultJson: String) : ToolPreflight
    data class NeedsApproval(
        val tool: RegisteredTool,
        val frozen: FrozenApprovedInvocation,
        val domain: String,
        val reason: String,
        val alwaysAsk: Boolean = false,
    ) : ToolPreflight
    data class Ready(
        val tool: RegisteredTool,
        val canonicalArgs: String,
        val operationId: String,
        val approvedBy: ApprovalSource?,
    ) : ToolPreflight
}

/** Result of executing a preflight-verified tool call under [ProviderConcurrencyLimiter]. */
internal sealed interface ToolExecutionOutcome {
    data class BudgetExpiredBeforeDispatch(val code: String, val message: String) : ToolExecutionOutcome
    data class Completed(
        val output: String,
        val status: ItemStatus,
        val errorCode: String? = null,
        val commitStatus: RuntimeCommitStatus? = null,
    ) : ToolExecutionOutcome
}

/** Thrown when a required [ToolProvider] fails `initialize()` or `listTools()` during turn startup. */
internal class RequiredToolProviderException(
    val providerId: String,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** Thrown when tool provider initialization/discovery exceeds the active turn's wall-clock deadline. */
internal class ToolInitTimeoutException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Pure-KMP Ring-1 generic [ToolProvider] dispatcher enforcing approval gating, [FrozenApprovedInvocation]
 * cryptographic binding, [ProviderConcurrencyLimiter], strict pre-dispatch deadline checks, and
 * [OperationReconciler] obligation tracking with zero MCP/VFS/coding assumptions.
 */
internal class ToolDispatcher(
    private val providers: List<ToolProvider>,
    private val limiter: ProviderConcurrencyLimiter = ProviderConcurrencyLimiter(),
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val providerTrustLevels: Map<String, ToolExecutionTrustLevel> = emptyMap(),
    private val defaultTrustLevel: ToolExecutionTrustLevel = ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY,
    private val requiredProviderIds: Set<String> = emptySet(),
) {
    private val initMutex = Mutex()
    private var initialized = false
    private val toolsByName = linkedMapOf<String, RegisteredTool>()
    private val exposedList = mutableListOf<RegisteredTool>()

    suspend fun ensureInitialized(
        sessionId: SessionId,
        turnId: TurnId,
        spanId: String,
        deadlineEpochMillis: Long? = null,
    ) {
        if (initialized) return
        runWithinDeadline(deadlineEpochMillis, "tool provider initialization") {
            initMutex.withLock {
                if (initialized) return@withLock
                val configuredIds = providers.mapTo(hashSetOf()) { it.providerId }
                val missing = requiredProviderIds.firstOrNull { it !in configuredIds }
                if (missing != null) {
                    throw RequiredToolProviderException(missing, "Required tool provider '$missing' is not configured.")
                }
                val initCtx = ToolInitializeContext(sessionId = sessionId.value, runId = spanId, requestId = turnId.value)
                val allEntries = mutableListOf<Pair<ToolProvider, ToolDescriptor>>()
                for (provider in providers) {
                    initializeSingleProvider(provider, initCtx, allEntries, deadlineEpochMillis)
                }
                registerEntries(allEntries)
                initialized = true
            }
        }
    }

    private suspend fun initializeSingleProvider(
        provider: ToolProvider,
        initCtx: ToolInitializeContext,
        allEntries: MutableList<Pair<ToolProvider, ToolDescriptor>>,
        deadlineEpochMillis: Long?,
    ) {
        val required = provider.providerId in requiredProviderIds
        runWithinDeadline(deadlineEpochMillis, "initializing tool provider '${provider.providerId}'") {
            limiter.withPermit(provider) {
                val initResult = runCatching { provider.initialize(initCtx) }.onFailure { err ->
                    if (err is CancellationException) throw err
                    if (required) throw RequiredToolProviderException(provider.providerId, "Required tool provider '${provider.providerId}' failed to initialize: ${err.message ?: err::class.simpleName}", err)
                }.getOrNull()
                if (initResult?.status != ToolProviderStatus.CONNECTED) {
                    if (required) {
                        val detail = initResult?.message?.takeIf(String::isNotBlank) ?: initResult?.status?.name ?: "UNAVAILABLE"
                        throw RequiredToolProviderException(provider.providerId, "Required tool provider '${provider.providerId}' unavailable: $detail")
                    }
                    return@withPermit
                }
                val listed = runCatching { provider.listTools() }.onFailure { err ->
                    if (err is CancellationException) throw err
                    if (required) throw RequiredToolProviderException(provider.providerId, "Required tool provider '${provider.providerId}' failed to list tools: ${err.message ?: err::class.simpleName}", err)
                }.getOrDefault(emptyList())
                listed.forEach { desc -> allEntries += provider to desc }
            }
        }
    }

    private suspend fun <T> runWithinDeadline(deadlineEpochMillis: Long?, label: String, block: suspend () -> T): T {
        if (deadlineEpochMillis == null) return block()
        val remaining = deadlineEpochMillis - nowMillis()
        if (remaining <= 0L) throw ToolInitTimeoutException("Turn deadline expired during $label.")
        return try {
            withTimeout(remaining) { block() }
        } catch (err: TimeoutCancellationException) {
            throw ToolInitTimeoutException("Turn deadline expired during $label.", err)
        }
    }

    private fun registerEntries(allEntries: List<Pair<ToolProvider, ToolDescriptor>>) {
        val nameCounts = allEntries.groupingBy { it.second.name }.eachCount()
        for ((provider, desc) in allEntries) {
            val exposed = if ((nameCounts[desc.name] ?: 0) == 1) desc.name else "${provider.providerId}__${desc.name}"
            val entry = buildRegisteredTool(exposed, provider, desc)
            exposedList += entry
            toolsByName[exposed] = entry
            toolsByName["${provider.providerId}__${desc.name}"] = entry
            if (desc.name !in toolsByName) toolsByName[desc.name] = entry
        }
    }

    fun modelTools(): List<ModelTool> = exposedList.map { t ->
        ModelTool(name = t.exposedName, description = t.descriptor.description, schemaJson = t.descriptor.inputSchemaJson)
    }

    suspend fun preflight(request: ToolDispatchRequest): ToolPreflight {
        val tool = toolsByName[request.toolName]
            ?: return ToolPreflight.Rejected("TOOL_NOT_FOUND", errorJson("TOOL_NOT_FOUND", "Unknown tool '${request.toolName}'."))
        if (hasDuplicateJsonKeys(request.argumentsJson)) {
            return ToolPreflight.Rejected(RuntimeErrorCode.SCHEMA_VALIDATION_FAILED.wireCode, duplicateJsonKeysResult(tool.exposedName))
        }
        val canonicalArgs = canonicalActionArguments(request.argumentsJson)
        val ctx = materializerContext(request)
        val toolUse = ToolUse(toolName = tool.exposedName, argumentsJson = canonicalArgs, source = ToolSource.BACKEND)
        if (request.approvedSnapshot != null) {
            val drift = verifyApprovedInvocation(
                approved = request.approvedSnapshot, candidate = toolUse, context = ctx,
                backendToolName = tool.descriptor.name, providerId = tool.provider.providerId,
                originalToolName = tool.descriptor.name, schemaJson = tool.descriptor.inputSchemaJson,
                executionPolicy = tool.executionPolicy, completionImpact = tool.completionImpact,
            )
            if (drift != null) return ToolPreflight.Rejected("APPROVAL_DRIFT_REJECTED", drift)
            return ToolPreflight.Ready(tool, canonicalArgs, operationId(request), request.approvedBy ?: ApprovalSource.USER)
        }
        val evaluator = request.policyEvaluator
        if (evaluator != null) {
            return evaluateHostPolicy(evaluator, tool, toolUse, canonicalArgs, ctx, request)
        }
        return evaluateApprovalPolicy(tool, toolUse, canonicalArgs, ctx, request)
    }

    suspend fun execute(
        ready: ToolPreflight.Ready,
        request: ToolDispatchRequest,
        reconciler: OperationReconciler,
    ): ToolExecutionOutcome {
        val remaining = remainingBudgetMillis(request.deadlineEpochMillis)
        if (remaining != null && remaining <= 0L) {
            return ToolExecutionOutcome.BudgetExpiredBeforeDispatch(
                RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode, "Turn budget expired before dispatching '${ready.tool.exposedName}'.",
            )
        }
        val tool = ready.tool
        if (tool.isRequiredOnCall) {
            reconciler.declareRequired(ready.operationId, tool.provider.providerId, tool.exposedName)
            reconciler.recordDispatched(ready.operationId)
        }
        val callCtx = ToolCallContext(
            sessionId = request.sessionId.value, runId = request.spanId,
            requestId = request.turnId.value, operationId = ready.operationId,
            origin = null, turnId = request.turnId,
        )
        return invokeProvider(tool, ready, callCtx, remaining, reconciler)
    }

    suspend fun close() { limiter.close() }

    internal fun configuredProviders(): List<ToolProvider> = providers

    private suspend fun evaluateHostPolicy(
        evaluator: ToolPolicyEvaluator,
        tool: RegisteredTool,
        toolUse: ToolUse,
        canonicalArgs: String,
        ctx: ApprovalScopeContext,
        request: ToolDispatchRequest,
    ): ToolPreflight = when (
        val decision = evaluator.evaluate(
            tool.exposedName, tool.effectKind, tool.executionPolicy.trustLevel, canonicalArgs, tool.provider.providerId,
        )
    ) {
        ToolPolicyDecision.Allow -> ToolPreflight.Ready(tool, canonicalArgs, operationId(request), approvedBy = null)
        is ToolPolicyDecision.Deny -> ToolPreflight.Rejected(decision.code, errorJson(decision.code, decision.reason))
        is ToolPolicyDecision.Ask -> {
            val domain = decision.domain ?: resolveApprovalDomain(tool.exposedName, canonicalArgs) ?: "tool:${tool.exposedName}"
            needsApproval(tool, toolUse, ctx, domain, reasonOverride = decision.reason, alwaysAsk = decision.alwaysAsk)
        }
    }

    private fun evaluateApprovalPolicy(
        tool: RegisteredTool,
        toolUse: ToolUse,
        canonicalArgs: String,
        ctx: ApprovalScopeContext,
        request: ToolDispatchRequest,
    ): ToolPreflight {
        if (!tool.executionPolicy.requiresApproval) {
            return ToolPreflight.Ready(tool, canonicalArgs, operationId(request), approvedBy = null)
        }
        val domain = resolveApprovalDomain(tool.exposedName, canonicalArgs) ?: "tool:${tool.exposedName}"
        val alwaysAsk = tool.executionPolicy.trustLevel == ToolExecutionTrustLevel.UNTRUSTED_MCP
        return when (request.approvalPolicy) {
            ApprovalPolicy.DENY_ALL -> ToolPreflight.Rejected(
                "APPROVAL_DENIED", errorJson("APPROVAL_DENIED", "Tool '${tool.exposedName}' denied by policy DENY_ALL."),
            )
            ApprovalPolicy.APPROVE_ALL -> ToolPreflight.Ready(tool, canonicalArgs, operationId(request), ApprovalSource.AUTOMATIC)
            ApprovalPolicy.REMEMBER -> if (!alwaysAsk && domain in request.rememberedDomains) {
                ToolPreflight.Ready(tool, canonicalArgs, operationId(request), ApprovalSource.REMEMBERED)
            } else {
                needsApproval(tool, toolUse, ctx, domain, alwaysAsk = alwaysAsk)
            }
            ApprovalPolicy.ASK -> needsApproval(tool, toolUse, ctx, domain, alwaysAsk = alwaysAsk)
        }
    }

    private fun needsApproval(
        tool: RegisteredTool,
        toolUse: ToolUse,
        ctx: ApprovalScopeContext,
        domain: String,
        reasonOverride: String? = null,
        alwaysAsk: Boolean = false,
    ): ToolPreflight.NeedsApproval {
        val frozen = freezeApprovedInvocation(
            toolUse = toolUse, context = ctx, backendToolName = tool.descriptor.name,
            providerId = tool.provider.providerId, originalToolName = tool.descriptor.name,
            schemaJson = tool.descriptor.inputSchemaJson, executionPolicy = tool.executionPolicy,
            completionImpact = tool.completionImpact,
        )
        val reason = reasonOverride ?: tool.descriptor.description.ifBlank { "Approve execution of '${tool.exposedName}'" }
        return ToolPreflight.NeedsApproval(tool = tool, frozen = frozen, domain = domain, reason = reason, alwaysAsk = alwaysAsk)
    }

    private suspend fun invokeProvider(
        tool: RegisteredTool,
        ready: ToolPreflight.Ready,
        callCtx: ToolCallContext,
        remainingMillis: Long?,
        reconciler: OperationReconciler,
    ): ToolExecutionOutcome {
        var dispatched = false
        return try {
            val runCall: suspend () -> ToolCallResult = {
                limiter.withPermit(tool.provider) {
                    dispatched = true
                    tool.provider.callTool(tool.descriptor.name, ready.canonicalArgs, callCtx)
                }
            }
            val callResult = if (remainingMillis != null) withTimeout(remainingMillis) { runCall() } else runCall()
            settleCallResult(tool, ready.operationId, callResult, reconciler)
        } catch (_: TimeoutCancellationException) {
            if (!dispatched) {
                return ToolExecutionOutcome.BudgetExpiredBeforeDispatch(
                    RuntimeErrorCode.MODEL_LOOP_TIMEOUT.wireCode,
                    "Turn budget expired waiting for tool permit on '${tool.exposedName}'.",
                )
            }
            if (tool.isRequiredOnCall) reconciler.recordTimedOutAfterDispatch(ready.operationId, "TOOL_TIMEOUT")
            ToolExecutionOutcome.Completed(
                output = errorJson("TOOL_TIMEOUT", "Tool '${tool.exposedName}' timed out after dispatch."),
                status = ItemStatus.FAILED, errorCode = "TOOL_TIMEOUT", commitStatus = RuntimeCommitStatus.UNKNOWN,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val commit = if (tool.isActing) RuntimeCommitStatus.UNKNOWN else RuntimeCommitStatus.NOT_COMMITTED
            if (tool.isRequiredOnCall) reconciler.recordOutcome(ready.operationId, tool.provider.providerId, false, commit, "TOOL_EXCEPTION")
            ToolExecutionOutcome.Completed(
                output = errorJson("TOOL_EXCEPTION", error.message ?: error::class.simpleName ?: "Tool failed"),
                status = ItemStatus.FAILED, errorCode = "TOOL_EXCEPTION", commitStatus = commit,
            )
        }
    }

    private fun settleCallResult(
        tool: RegisteredTool,
        operationId: String,
        result: ToolCallResult,
        reconciler: OperationReconciler,
    ): ToolExecutionOutcome.Completed {
        if (result.reconciledOperations.isNotEmpty()) {
            reconciler.applyResolutions(tool.provider.providerId, result.reconciledOperations)
        }
        val commit = result.commitStatus ?: if (result.success) RuntimeCommitStatus.COMMITTED else RuntimeCommitStatus.NOT_COMMITTED
        if (tool.isRequiredOnCall) {
            reconciler.recordOutcome(
                operationId = operationId, providerId = tool.provider.providerId,
                success = result.success, commitStatus = commit,
                errorCode = if (result.success) null else "TOOL_CALL_FAILED",
            )
        }
        return ToolExecutionOutcome.Completed(
            output = result.resultJson,
            status = if (result.success) ItemStatus.COMPLETED else ItemStatus.FAILED,
            errorCode = if (result.success) null else "TOOL_CALL_FAILED",
            commitStatus = commit,
        )
    }

    private fun buildRegisteredTool(exposed: String, provider: ToolProvider, desc: ToolDescriptor): RegisteredTool {
        val trustLevel = providerTrustLevels[provider.providerId] ?: defaultTrustLevel
        val resolved = ToolExecutionPolicyResolver.resolve(desc, trustLevel)
        val impact = runCatching { CompletionImpact.valueOf(desc.completionImpact.uppercase()) }.getOrDefault(CompletionImpact.ADVISORY)
        val acting = resolved.effectKind != RuntimeEffectKind.READ_ONLY || resolved.flushBeforeCall
        val policy = resolved.copy(requiresApproval = resolved.requiresApproval || acting)
        return RegisteredTool(exposed, provider, desc, resolved.effectKind, impact, policy)
    }

    private fun remainingBudgetMillis(deadlineEpochMillis: Long?): Long? =
        deadlineEpochMillis?.let { it - nowMillis() }

    private fun materializerContext(request: ToolDispatchRequest): ApprovalScopeContext =
        ApprovalScopeContext(
            sessionId = request.sessionId.value,
            runId = request.spanId,
            requestId = request.turnId.value,
            approvalPolicy = request.approvalPolicy,
        )

    private fun operationId(request: ToolDispatchRequest): String =
        "${request.spanId}:${request.callId}"

    private fun errorJson(code: String, message: String): String = buildJsonObject {
        put("ok", false); put("code", code); put("message", message)
    }.toString()
}
