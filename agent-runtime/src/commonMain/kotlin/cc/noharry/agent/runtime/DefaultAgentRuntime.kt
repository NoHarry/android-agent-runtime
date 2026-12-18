@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.SteerResult
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.runtime.session.DefaultAgentSession
import cc.noharry.agent.runtime.session.RecordRedactor
import cc.noharry.agent.runtime.session.SessionDirectory
import cc.noharry.agent.runtime.session.TreeCoordinator
import cc.noharry.agent.runtime.subagent.SubagentCoordinator
import cc.noharry.agent.runtime.subagent.SubagentRunHandle
import cc.noharry.agent.runtime.subagent.SubagentSpawnRequest
import cc.noharry.agent.runtime.subagent.toTurnStatus
import cc.noharry.agent.runtime.tools.ProviderConcurrencyLimiter
import cc.noharry.agent.runtime.tools.ToolDispatcher
import cc.noharry.agent.runtime.turn.PromptAssembler
import cc.noharry.agent.runtime.turn.RepairReport
import cc.noharry.agent.runtime.turn.TurnAdmission
import cc.noharry.agent.runtime.turn.TurnEngine
import cc.noharry.agent.runtime.turn.TurnRepair
import cc.noharry.agent.session.AgentSession
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.SessionPage
import cc.noharry.agent.session.SessionQuery
import cc.noharry.agent.session.SubagentHost
import cc.noharry.agent.session.SubagentInfo
import cc.noharry.agent.session.SubagentSpawnOutcome
import cc.noharry.agent.session.SubagentWaitOutcome
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.SessionQuery as StoreSessionQuery
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.StoredEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow

/**
 * Pure-KMP coroutine-native Ring-1 agent runtime facade over `:agent-store` ([SessionStore]).
 *
 * Zero blocking primitives (`runBlocking`/`Thread`/`CountDownLatch`/`Executors`), zero `java.io.File`,
 * zero SQLite/MCP/VFS/Coding/Board/Memory/Swarm coupling.
 */
@ExperimentalAgentRuntimeApi
class DefaultAgentRuntime(
    val store: SessionStore,
    val config: RuntimeConfig,
) : AgentRuntime, SubagentHost {
    private val runtimeScope = CoroutineScope(SupervisorJob() + config.dispatcher)
    private val providerLimiter = ProviderConcurrencyLimiter()
    internal val redactor: RecordRedactor = RecordRedactor()
    internal val coordinator: TreeCoordinator = TreeCoordinator(store, redactor, runtimeScope, config.holderHint, config.nowMillis)
    internal val directory: SessionDirectory = SessionDirectory(coordinator)
    internal val subagents: SubagentCoordinator = SubagentCoordinator(
        coordinator = coordinator,
        directory = directory,
        maxSubagentDepth = config.maxSubagentDepth,
        maxConcurrentSubagents = config.maxConcurrentSubagents,
        activeTurnChildrenInTree = { treeId -> turnEngine.activeChildSessionsInTree(treeId) },
    )
    private val toolDispatcher = ToolDispatcher(config.toolProviders, providerLimiter, config.nowMillis)
    private val promptAssembler = PromptAssembler(
        config.systemInstructions, config.contextContributors, config.compactionStrategy,
        config.maxHistoryChars, config.maxContextContributorChars,
    )
    internal val turnEngine: TurnEngine = TurnEngine(
        coordinator, directory, config.modelClient, toolDispatcher, promptAssembler, runtimeScope, subagents,
        config.completionHooks, config.defaultApprovalPolicy, config.budget, providerLimiter,
        config.turnLifecycleHook, config.maxConcurrentSubagents,
    )

    override val maxSubagentDepth: Int get() = config.maxSubagentDepth
    override val maxConcurrentSubagents: Int get() = config.maxConcurrentSubagents

    override suspend fun createSession(options: SessionOptions): AgentSession {
        val summary = directory.createSession(options)
        val record = directory.resolveSummaryRecord(summary.id)
        return DefaultAgentSession(summary.id, record.treeId, directory, coordinator, turnEngine)
    }

    override suspend fun openSession(id: SessionId): AgentSession {
        val record = directory.resolveSummaryRecord(id)
        return DefaultAgentSession(record.sessionId, record.treeId, directory, coordinator, turnEngine)
    }

    override suspend fun openByAlias(alias: String): AgentSession {
        val summary = directory.openByAlias(alias)
        val record = directory.resolveSummaryRecord(summary.id)
        return DefaultAgentSession(record.sessionId, record.treeId, directory, coordinator, turnEngine)
    }

    override suspend fun listSessions(query: SessionQuery): SessionPage = directory.listSessions(query)

    override suspend fun forkSession(sourceId: SessionId, atTurnId: TurnId?, options: SessionOptions): AgentSession {
        val forked = directory.forkSession(sourceId, atTurnId, options)
        val record = directory.resolveSummaryRecord(forked.id)
        return DefaultAgentSession(record.sessionId, record.treeId, directory, coordinator, turnEngine)
    }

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

    /** Lossless lock-free replay and live observation of committed [StoredEvent]s keyed by `(treeId, streamId)`. */
    fun observeStream(treeId: TreeId, streamId: StreamId, afterSeq: Long = 0L): Flow<StoredEvent> =
        coordinator.observeStream(treeId, streamId, afterSeq)

    /** Atomically creates a durable persistent child session in the parent's `.flog` tree without launching a turn. */
    override suspend fun createChildSession(
        parentSessionId: SessionId,
        label: String?,
        options: SessionOptions,
    ): AgentSession {
        val (childId, treeId) = subagents.createPersistentChild(parentSessionId, label, options)
        return DefaultAgentSession(childId, treeId, directory, coordinator, turnEngine)
    }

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

    override suspend fun awaitSubagent(parentSessionId: SessionId, childSessionId: SessionId): SubagentWaitOutcome? {
        val record = directory.resolveSummaryRecord(parentSessionId)
        val report = subagents.awaitChild(record.treeId, parentSessionId, childSessionId) ?: return null
        return SubagentWaitOutcome(report.childSessionId, report.localId, report.status.toTurnStatus(), report.modelPayload, report.errorMessage)
    }

    override suspend fun steerSubagent(parentSessionId: SessionId, childSessionId: SessionId, message: String): SteerResult {
        directory.resolveSummaryRecord(parentSessionId)
        if (!directory.isDescendantOf(parentSessionId, childSessionId)) return SteerResult.NOT_RUNNING
        return turnEngine.steerSession(childSessionId, TurnInput.text(message))
    }

    override suspend fun closeSubagent(parentSessionId: SessionId, childSessionId: SessionId, reason: String): Boolean {
        val parentRecord = directory.resolveSummaryRecord(parentSessionId)
        if (!directory.isDescendantOf(parentSessionId, childSessionId)) return false
        val childRec = store.getSummary(childSessionId, includeDeleted = false) ?: return false
        val descendants = store.listSessions(StoreSessionQuery(treeId = parentRecord.treeId, includeSubagents = true, limit = 1000))
            .items.filter { it.sessionId != childSessionId && directory.isDescendantOf(childSessionId, it.sessionId) }
        for (desc in descendants) {
            subagents.cancelAndJoinActiveChild(desc.sessionId)
            turnEngine.interruptSession(desc.sessionId, reason)
        }
        subagents.cancelAndJoinActiveChild(childSessionId)
        turnEngine.interruptSession(childSessionId, reason)
        val actualParent = childRec.parentSessionId ?: parentSessionId
        if (subagents.isOneShotSpawned(parentRecord.treeId, actualParent, childSessionId)) {
            subagents.cancelChild(parentRecord.treeId, actualParent, childSessionId, reason)
        }
        return true
    }

    override suspend fun listSubagents(parentSessionId: SessionId): List<SubagentInfo> {
        val record = directory.resolveSummaryRecord(parentSessionId)
        return subagents.listDirectChildren(record.treeId, parentSessionId, turnEngine::isSessionActive)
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
    internal suspend fun repairSession(id: SessionId, cancelActiveChildren: Boolean = true): RepairReport {
        val record = directory.resolveSummaryRecord(id)
        return coordinator.withTree(record.treeId) { pin ->
            TurnRepair.repairIfNeeded(
                record.treeId, record.sessionId, pin, coordinator, subagents,
                cancelActiveChildren = cancelActiveChildren, isSessionActive = turnEngine::isSessionActive,
            )
        }
    }

    override suspend fun registerSecrets(explicitShortLiterals: Boolean, supplier: () -> Collection<String>): AutoCloseable =
        redactor.register(explicitShortLiterals, supplier)

    override fun redactText(text: String): String = redactor.redactHostView(text)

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
