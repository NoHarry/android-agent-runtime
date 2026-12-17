@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.runtime.tools.ProviderConcurrencyLimiter
import cc.noharry.agent.session.AgentSession
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.SessionPage
import cc.noharry.agent.session.SessionQuery
import cc.noharry.agent.session.SubagentHost
import cc.noharry.agent.session.SubagentSpawnOutcome
import cc.noharry.agent.session.SubagentWaitOutcome
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.runtime.session.DefaultAgentSession
import cc.noharry.agent.runtime.session.SessionDirectory
import cc.noharry.agent.runtime.session.TreeCoordinator
import cc.noharry.agent.runtime.session.RecordRedactor
import cc.noharry.agent.runtime.subagent.SubagentCoordinator
import cc.noharry.agent.runtime.subagent.SubagentRunHandle
import cc.noharry.agent.runtime.subagent.SubagentSpawnRequest
import cc.noharry.agent.runtime.subagent.toTurnStatus
import cc.noharry.agent.runtime.tools.ToolDispatcher
import cc.noharry.agent.runtime.turn.PromptAssembler
import cc.noharry.agent.runtime.turn.RepairReport
import cc.noharry.agent.runtime.turn.TurnAdmission
import cc.noharry.agent.runtime.turn.TurnEngine
import cc.noharry.agent.runtime.turn.TurnRepair
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Pure-KMP coroutine-native Ring-1 agent runtime facade over `:agent-store` ([SessionStore]).
 *
 * Zero blocking primitives (`runBlocking`/`Thread`/`CountDownLatch`/`Executors`), zero `java.io.File`,
 * zero SQLite/MCP/VFS/Coding/Board/Memory coupling.
 */
@ExperimentalAgentRuntimeApi
class DefaultAgentRuntime(
    val store: SessionStore,
    val config: RuntimeConfig,
) : AgentRuntime, SubagentHost {
    private val runtimeScope = CoroutineScope(SupervisorJob() + config.dispatcher)
    private val providerLimiter = ProviderConcurrencyLimiter()
    internal val redactor: RecordRedactor = RecordRedactor()
    internal val coordinator: TreeCoordinator = TreeCoordinator(
        store = store,
        redactor = redactor,
        scope = runtimeScope,
        holderHint = config.holderHint,
        nowMillis = config.nowMillis,
    )
    internal val directory: SessionDirectory = SessionDirectory(coordinator)
    internal val subagents: SubagentCoordinator = SubagentCoordinator(coordinator, directory)
    private val toolDispatcher = ToolDispatcher(config.toolProviders, providerLimiter, config.nowMillis)
    private val promptAssembler = PromptAssembler(
        systemInstructions = config.systemInstructions,
        contextContributors = config.contextContributors,
        compactionStrategy = config.compactionStrategy,
        maxHistoryChars = config.maxHistoryChars,
        maxContextContributorChars = config.maxContextContributorChars,
    )
    internal val turnEngine: TurnEngine = TurnEngine(
        coordinator = coordinator,
        directory = directory,
        defaultModelClient = config.modelClient,
        defaultToolDispatcher = toolDispatcher,
        promptAssembler = promptAssembler,
        scope = runtimeScope,
        subagents = subagents,
        defaultCompletionHooks = config.completionHooks,
        defaultApprovalPolicy = config.defaultApprovalPolicy,
        defaultBudget = config.budget,
        modelLimiter = providerLimiter,
        defaultLifecycleHook = config.turnLifecycleHook,
    )

    override suspend fun createSession(options: SessionOptions): AgentSession {
        val summary = directory.createSession(options)
        val record = directory.resolveSummaryRecord(summary.id)
        return DefaultAgentSession(summary.id, record.treeId, directory, coordinator, turnEngine)
    }

    /** Fail-closed open by ID: never creates a missing or deleted session and never acquires a tree lease. */
    override suspend fun openSession(id: SessionId): AgentSession {
        val record = directory.resolveSummaryRecord(id)
        return DefaultAgentSession(record.sessionId, record.treeId, directory, coordinator, turnEngine)
    }

    /** Fail-closed open by alias (lock-free). */
    override suspend fun openByAlias(alias: String): AgentSession {
        val summary = directory.openByAlias(alias)
        val record = directory.resolveSummaryRecord(summary.id)
        return DefaultAgentSession(record.sessionId, record.treeId, directory, coordinator, turnEngine)
    }

    /** Lock-free paginated session listing preserving `nextCursor` and explicit `partial` coverage flag. */
    override suspend fun listSessions(query: SessionQuery): SessionPage =
        directory.listSessions(query)

    override suspend fun forkSession(
        sourceId: SessionId,
        atTurnId: TurnId?,
        options: SessionOptions,
    ): AgentSession {
        val forked = directory.forkSession(sourceId, atTurnId, options)
        val record = directory.resolveSummaryRecord(forked.id)
        return DefaultAgentSession(record.sessionId, record.treeId, directory, coordinator, turnEngine)
    }

    /** Permanently deletes a session tree, cascading live turn/child cancellation, lifecycle hooks, and ancestor guard. */
    override suspend fun deleteSession(id: SessionId, callerSessionId: SessionId?): Boolean =
        directory.deleteSession(
            id = id,
            callerSessionId = callerSessionId,
            onCascadeCancel = { targetId ->
                subagents.cancelAndJoinChildrenOf(targetId)
                turnEngine.interruptSession(targetId, "Session deleted")
            },
            beforeDelete = { targetId -> config.turnLifecycleHook?.beforeDeleteSession(targetId) },
        )

    /** Atomically commits a Ring-2 [ExtensionContribution] (preserving `expectedHeadSeq` CAS) through the tree actor. */
    suspend fun contributeExtension(
        sessionId: SessionId,
        contribution: ExtensionContribution,
        expectedHeadSeq: Long? = contribution.expectedHeadSeq,
    ): CommitResult {
        val record = directory.resolveSummaryRecord(sessionId)
        return coordinator.contributeExtension(record.treeId, contribution, expectedHeadSeq)
    }

    /** Spawns a durable child subagent session AND launches its live turn execution tracked until settlement. */
    override suspend fun spawnSubagent(
        parentSessionId: SessionId,
        callId: String,
        prompt: String,
        label: String?,
        options: TurnOptions,
        binding: TurnExecutionBinding?,
        parentTurnId: TurnId?,
        bindingFactory: (suspend (
            parentSessionId: SessionId,
            parentTurnId: TurnId?,
            childSessionId: SessionId,
            childTurnId: TurnId,
        ) -> TurnExecutionBinding?)?,
    ): SubagentSpawnOutcome {
        val handle = spawnSubagentRun(parentSessionId, callId, prompt, label, options, binding, parentTurnId, bindingFactory)
        return SubagentSpawnOutcome(handle.spawn.childSessionId, handle.spawn.localId)
    }

    /** Awaits an active child subagent or returns its existing durable terminal outcome. */
    override suspend fun awaitSubagent(
        parentSessionId: SessionId,
        childSessionId: SessionId,
    ): SubagentWaitOutcome? {
        val record = directory.resolveSummaryRecord(parentSessionId)
        val report = subagents.awaitChild(record.treeId, parentSessionId, childSessionId) ?: return null
        return SubagentWaitOutcome(
            childSessionId = report.childSessionId,
            localId = report.localId,
            status = report.status.toTurnStatus(),
            output = report.modelPayload,
            errorMessage = report.errorMessage,
        )
    }

    internal suspend fun spawnSubagentRun(
        parentSessionId: SessionId,
        callId: String,
        prompt: String,
        label: String? = null,
        options: TurnOptions = TurnOptions(),
        binding: TurnExecutionBinding? = null,
        parentTurnId: TurnId? = null,
        bindingFactory: (suspend (
            parentSessionId: SessionId,
            parentTurnId: TurnId?,
            childSessionId: SessionId,
            childTurnId: TurnId,
        ) -> TurnExecutionBinding?)? = null,
    ): SubagentRunHandle {
        val record = directory.resolveSummaryRecord(parentSessionId)
        val req = SubagentSpawnRequest(record.treeId, parentSessionId, callId, prompt, label, record.workspaceId)
        val childTurnId = options.turnId?.takeIf(String::isNotBlank)?.let(::TurnId) ?: TurnAdmission.allocateFreshTurnId(1)
        val childOptions = options.copy(turnId = childTurnId.value, userReachable = false)
        return subagents.spawnAndLaunch(req, runtimeScope) { childId, treeId, input ->
            val effectiveBinding = bindingFactory?.invoke(parentSessionId, parentTurnId, childId, childTurnId) ?: binding
            turnEngine.startTurn(childId, treeId, input, childOptions, effectiveBinding)
        }
    }

    /** Runs owner-only crash takeover repair on [id] (`BC-2`), releasing the tree lease immediately afterward. */
    internal suspend fun repairSession(id: SessionId): RepairReport {
        val record = directory.resolveSummaryRecord(id)
        return coordinator.withTree(record.treeId) { pin ->
            TurnRepair.repairIfNeeded(record.treeId, record.sessionId, pin, coordinator, subagents)
        }
    }

    /** Registers live secrets redacted from persisted records and host views (`BC-1`/`BC-2`). */
    override suspend fun registerSecrets(
        explicitShortLiterals: Boolean,
        supplier: () -> Collection<String>,
    ): AutoCloseable = redactor.register(explicitShortLiterals, supplier)

    /** Redacts registered secrets and credential container patterns for host-visible views (`BC-1`/`BC-3`). */
    override fun redactText(text: String): String = redactor.redactHostView(text)

    /** Interrupts active turns and subagents, quiesces all active tree leases, releases limiters, and cancels coroutines. */
    override suspend fun shutdown() {
        try {
            subagents.cancelAndJoinAll()
            turnEngine.interruptAll("Runtime shutdown")
        } finally {
            coordinator.quiesceAll()
            toolDispatcher.close()
            redactor.clearAll()
            runtimeScope.cancel()
        }
    }
}
