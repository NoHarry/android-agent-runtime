package cc.noharry.agent.appserver.core

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.config.CanonicalEndpoint
import cc.noharry.agent.appserver.config.ModelProfileResolver
import cc.noharry.agent.appserver.config.ProfileConfigStore
import cc.noharry.agent.appserver.config.ServerConfigSnapshot
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.plugin.PluginKernel
import cc.noharry.agent.session.CompactionStrategy
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.ToolPolicyDecision
import cc.noharry.agent.session.ToolPolicyEvaluator
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.session.TurnLifecycleHook
import cc.noharry.agent.session.TurnLifecycleOutcome
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.SessionChange
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.TreeLease
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Immutable per-turn snapshot captured at `turn/start` so mid-turn config reloads never disrupt in-flight turns. */
internal data class TurnEnvironment(
    val configRevision: Long, val canonicalEndpoint: CanonicalEndpoint, val modelRef: ModelRef,
    val effectivePolicy: EffectivePermissionPolicy, val options: TurnOptions, val binding: TurnExecutionBinding,
)

/**
 * Builds immutable per-turn [TurnExecutionBinding] instances over live config, plugin capabilities,
 * and [PermissionIntersector] without `ModelRef.variant` hacks or identity-compaction fallbacks.
 */
internal class TurnEnvironmentFactory(
    private val configStore: ProfileConfigStore,
    private val modelResolver: ModelProfileResolver,
    private val pluginKernel: PluginKernel,
    private val baseProfilePolicy: ProfilePermissionPolicy,
    private val staticToolProviders: List<ToolProvider> = emptyList(),
    private val staticProviderTrustLevels: Map<String, ToolExecutionTrustLevel> = emptyMap(),
    private val staticRequiredProviderIds: Set<String> = emptySet(),
    private val staticTrustedAutoApproveProviderIds: Set<String> = emptySet(),
    private val staticContributors: List<ContextContributor> = emptyList(),
    private val staticCompletionHooks: List<CompletionHook> = emptyList(),
    private val staticCompaction: CompactionStrategy? = null,
    private val defaultMaxRounds: Int? = null,
    private val defaultMaxToolCallsPerTurn: Int? = null,
    private val defaultReasoningEffort: String? = null,
) {
    /** Default [ModelClient] passed to `RuntimeConfig`; all admitted turns override via [TurnExecutionBinding.modelClient]. */
    val fallbackModelClient: ModelClient = object : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val effort = request.reasoningEffort ?: configStore.snapshot.value.reasoningEffort ?: defaultReasoningEffort
            val resolved = modelResolver.resolve(configStore.snapshot.value, reasoningEffort = effort)
            emitAll(resolved.client.complete(request.copy(modelRef = request.modelRef ?: resolved.modelRef, reasoningEffort = effort)))
        }
    }

    suspend fun capture(
        connectionCeiling: ConnectionCeiling,
        sessionPolicy: SessionPermissionPolicy = SessionPermissionPolicy(),
        turnPolicy: TurnPermissionPolicy = TurnPermissionPolicy(),
        maxRounds: Int? = null,
        deadlineMillis: Long? = null,
        deadlineEpochMillis: Long? = null,
        requestId: String? = null,
        maxToolCallsPerTurn: Int? = null,
        reasoningEffort: String? = null,
        sessionModel: ModelRef? = null,
        hostLifecycleHooks: List<HostTurnLifecycleHook> = emptyList(),
        extraToolProviders: List<ToolProvider> = emptyList(),
        extraContextContributors: List<ContextContributor> = emptyList(),
    ): TurnEnvironment {
        val snap = configStore.snapshot.value
        val effectivePolicy = PermissionIntersector.intersect(effectiveL1Policy(snap), connectionCeiling, sessionPolicy, turnPolicy)
        val effectiveEffort = reasoningEffort?.takeIf { it.isNotBlank() } ?: snap.reasoningEffort?.takeIf { it.isNotBlank() }
        val resolved = resolveModelForTurn(snap, sessionModel, effectiveEffort)
        val pluginCaps = pluginKernel.snapshot()
        val baseProviders = staticToolProviders + pluginCaps.toolProviders
        val uniqueExtraProviders = extraToolProviders.filter { extra ->
            baseProviders.none { it === extra || it.providerId == extra.providerId }
        }
        val trustLevels = resolveTrustLevels(pluginCaps, uniqueExtraProviders)
        val allProviders = baseProviders + uniqueExtraProviders
        val permittedProviders = allProviders.filter { PermissionIntersector.isProviderPermitted(effectivePolicy, it.providerId) }
        val effectiveRequired = staticRequiredProviderIds.filterTo(LinkedHashSet()) {
            PermissionIntersector.isProviderPermitted(effectivePolicy, it)
        }
        val binding = TurnExecutionBinding(
            modelClient = resolved.client, modelRef = resolved.modelRef, providerConcurrency = resolved.providerConcurrency.takeIf { it > 0 },
            toolProviders = permittedProviders, providerTrustLevels = trustLevels,
            toolPolicyEvaluator = buildPolicyEvaluator(effectivePolicy),
            maxRounds = maxRounds ?: defaultMaxRounds, deadlineMillis = deadlineMillis, deadlineEpochMillis = deadlineEpochMillis,
            contextContributors = staticContributors + pluginCaps.contextContributors + extraContextContributors,
            completionHookFactory = { staticCompletionHooks + pluginCaps.completionHooks + pluginCaps.completionHookFactories.map { it() } },
            compactionStrategy = pluginCaps.compactionStrategy ?: staticCompaction,
            turnLifecycleHook = bridgeTurnLifecycleHooks(hostLifecycleHooks + pluginCaps.turnLifecycleHooks),
            requestId = requestId, maxToolCallsPerTurn = maxToolCallsPerTurn ?: defaultMaxToolCallsPerTurn,
            reasoningEffort = effectiveEffort, requiredProviderIds = effectiveRequired,
        )
        val options = TurnOptions(turnId = null, model = resolved.modelRef, approvalPolicy = effectivePolicy.approvalPolicy, userReachable = effectivePolicy.interactive)
        return TurnEnvironment(snap.revision, resolved.canonicalEndpoint, resolved.modelRef, effectivePolicy, options, binding)
    }

    private fun resolveTrustLevels(
        pluginCaps: cc.noharry.agent.appserver.plugin.ComposedPluginCapabilities,
        extraToolProviders: List<ToolProvider> = emptyList(),
    ): Map<String, ToolExecutionTrustLevel> =
        LinkedHashMap<String, ToolExecutionTrustLevel>().apply {
            staticToolProviders.forEach { put(it.providerId, ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY) }
            extraToolProviders.forEach { put(it.providerId, ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY) }
            putAll(pluginCaps.providerTrustLevels)
            putAll(staticProviderTrustLevels)
        }

    private fun resolveModelForTurn(snap: ServerConfigSnapshot, sessionModel: ModelRef?, reasoningEffort: String?) =
        if (sessionModel != null) {
            runCatching {
                modelResolver.resolve(snap, providerOverride = sessionModel.providerId, modelOverride = sessionModel.modelId, reasoningEffort = reasoningEffort)
            }.getOrElse { modelResolver.resolve(snap, reasoningEffort = reasoningEffort) }
        } else {
            modelResolver.resolve(snap, reasoningEffort = reasoningEffort)
        }

    private fun buildPolicyEvaluator(effective: EffectivePermissionPolicy): ToolPolicyEvaluator =
        ToolPolicyEvaluator { toolName, toolRisk, sourceTrust, _, providerId ->
            val shortName = toolName.substringAfter("__").lowercase()
            val domain = if ("__" in toolName) toolName.substringBefore("__") else shortName
            val trustedAuto = sourceTrust == ToolExecutionTrustLevel.UNTRUSTED_MCP &&
                providerId in staticTrustedAutoApproveProviderIds
            val ctx = ToolPermissionContext(
                toolName, toolRisk, domain, isShellTool(shortName), isFileEditTool(shortName, toolRisk),
                untrustedPackage = sourceTrust == ToolExecutionTrustLevel.UNTRUSTED_MCP,
                providerId = providerId, trustedAutoApprove = trustedAuto,
            )
            when (val decision = PermissionIntersector.evaluateTool(effective, ctx)) {
                ToolPermissionDecision.Allow -> ToolPolicyDecision.Allow
                is ToolPermissionDecision.RequireApproval -> ToolPolicyDecision.Ask(decision.reason, decision.alwaysAsk, domain)
                is ToolPermissionDecision.Deny -> ToolPolicyDecision.Deny(decision.reason, decision.code)
            }
        }

    private fun bridgeTurnLifecycleHooks(hooks: List<HostTurnLifecycleHook>): TurnLifecycleHook? {
        if (hooks.isEmpty()) return null
        return object : TurnLifecycleHook {
            override suspend fun beforeTurn(sessionId: SessionId, turnId: TurnId, interactive: Boolean) {
                hooks.forEach { it.beforeTurn(sessionId, turnId, interactive) }
            }
            override suspend fun afterTurn(sessionId: SessionId, turnId: TurnId, outcome: TurnLifecycleOutcome) {
                hooks.forEach { runCatching { it.afterTurn(sessionId, turnId, outcome.status) } }
            }
        }
    }

    private fun effectiveL1Policy(snap: ServerConfigSnapshot): ProfilePermissionPolicy = ProfilePermissionPolicy(
        maxApprovalPolicy = PermissionIntersector.stricterApproval(baseProfilePolicy.maxApprovalPolicy, toApprovalPolicy(snap.approvalMode)),
        shellEnabled = baseProfilePolicy.shellEnabled && snap.shellEnabled,
        fileEditEnabled = baseProfilePolicy.fileEditEnabled && snap.fileEditEnabled,
        sandboxMode = PermissionIntersector.stricterSandbox(baseProfilePolicy.sandboxMode, toSandboxMode(snap.sandboxMode)),
        workspaceRoot = baseProfilePolicy.workspaceRoot,
        trustedPluginPublishers = baseProfilePolicy.trustedPluginPublishers,
        allowUnsignedPackages = baseProfilePolicy.allowUnsignedPackages,
    )

    companion object {
        private val SHELL_NAMES = setOf("bash", "shell", "sh", "zsh", "cmd", "powershell", "exec", "exec_command", "run_command", "terminal")
        private val FILE_EDIT_NAMES = setOf(
            "write_file", "edit_file", "patch_file", "apply_patch", "delete_file",
            "create_file", "move_file", "rename_file", "str_replace", "file_edit", "file_write",
        )

        private fun isShellTool(shortLower: String): Boolean =
            shortLower in SHELL_NAMES || "shell" in shortLower || "bash" in shortLower || "exec_command" in shortLower || "run_command" in shortLower

        private fun isFileEditTool(shortLower: String, risk: RuntimeEffectKind): Boolean =
            shortLower in FILE_EDIT_NAMES || (risk == RuntimeEffectKind.MUTATING && ("file" in shortLower || "patch" in shortLower || "edit" in shortLower))

        fun toApprovalPolicy(mode: ApprovalMode): ApprovalPolicy = when (mode) {
            ApprovalMode.DENY_ALL -> ApprovalPolicy.DENY_ALL
            ApprovalMode.ASK -> ApprovalPolicy.ASK
            ApprovalMode.APPROVE_ALL -> ApprovalPolicy.APPROVE_ALL
        }

        fun toSandboxMode(mode: ProtocolSandboxMode): SandboxMode = when (mode) {
            ProtocolSandboxMode.STRICT -> SandboxMode.STRICT
            ProtocolSandboxMode.AUTO -> SandboxMode.AUTO
            ProtocolSandboxMode.OFF -> SandboxMode.OFF
        }
    }
}

/**
 * Wraps [SessionStore] to track active [TreeLease] epochs held by `DefaultAgentRuntime`, allowing mid-turn
 * metadata commits (`SummaryPatch`) to share the active owner epoch without colliding on `AcquireResult.Busy`.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class LeaseAwareSessionStore(private val delegate: SessionStore) : SessionStore by delegate {
    private class TreeSlot { val mutex = Mutex(); var epoch: Long? = null }
    private val mapMutex = Mutex()
    private val slots = LinkedHashMap<TreeId, TreeSlot>()
    private val heldCount = AtomicInt(0)

    private suspend fun slot(treeId: TreeId): TreeSlot = mapMutex.withLock { slots.getOrPut(treeId) { TreeSlot() } }

    override suspend fun acquire(treeId: TreeId, holderHint: String?): AcquireResult {
        val result = delegate.acquire(treeId, holderHint)
        if (result !is AcquireResult.Acquired) return result
        val raw = result.lease
        val treeSlot = slot(treeId)
        treeSlot.mutex.withLock {
            if (treeSlot.epoch == null) heldCount.fetchAndAdd(1)
            treeSlot.epoch = raw.epoch
        }
        return AcquireResult.Acquired(
            object : TreeLease {
                override val treeId: TreeId = raw.treeId
                override val epoch: Long = raw.epoch
                override suspend fun release() = treeSlot.mutex.withLock {
                    if (treeSlot.epoch == raw.epoch) { treeSlot.epoch = null; heldCount.fetchAndAdd(-1) }
                    raw.release()
                }
            },
        )
    }

    suspend fun commitSummaryPatch(treeId: TreeId, holderHint: String, buildChange: (Long) -> SessionChange): CommitResult =
        slot(treeId).mutex.withLock {
            val activeEpoch = slot(treeId).epoch
            if (activeEpoch != null) return@withLock delegate.commit(treeId, buildChange(activeEpoch))
            when (val acq = delegate.acquire(treeId, holderHint)) {
                is AcquireResult.Acquired -> try { delegate.commit(treeId, buildChange(acq.lease.epoch)) } finally { acq.lease.release() }
                is AcquireResult.Busy -> CommitResult.StoreBusy
                AcquireResult.Deleted -> CommitResult.Conflict("Session tree '${treeId.value}' deleted.")
                is AcquireResult.Corrupt -> CommitResult.Corrupt(acq.reason)
            }
        }

    fun activeLeaseCount(): Int = heldCount.load()
}
