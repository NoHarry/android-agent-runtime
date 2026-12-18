package cc.noharry.agent.appserver.core

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.TurnInput
import cc.noharry.agent.appserver.config.CanonicalEndpoint
import cc.noharry.agent.appserver.config.ConfigFilePort
import cc.noharry.agent.appserver.config.EndpointCredentialUnit
import cc.noharry.agent.appserver.config.InMemoryConfigFilePort
import cc.noharry.agent.appserver.config.ModelProfileResolver
import cc.noharry.agent.appserver.config.OfficialEndpointRegistry
import cc.noharry.agent.appserver.config.OfficialEndpointSpec
import cc.noharry.agent.appserver.config.ProfileConfigStore
import cc.noharry.agent.appserver.config.ProfileSecurityCeiling
import cc.noharry.agent.appserver.config.RemoteModelListFetcher
import cc.noharry.agent.appserver.config.ServerConfigSnapshot
import cc.noharry.agent.appserver.delivery.HostDeliveryEnvelope
import cc.noharry.agent.appserver.delivery.HostDeliveryLoop
import cc.noharry.agent.appserver.delivery.HostIngressRequest
import cc.noharry.agent.appserver.delivery.HostIngressService
import cc.noharry.agent.appserver.delivery.InteractionRouter
import cc.noharry.agent.appserver.delivery.TargetDeliveryEffectBuilder
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.HostExtensionBridge
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.plugin.PluginKernel
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConfigChangedNotification
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.SessionListChangedNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.agent.appserver.rpc.DualChannelStreamPump
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.appserver.rpc.ExtensionRpcRouter
import cc.noharry.agent.appserver.rpc.RpcErrorMapper
import cc.noharry.agent.appserver.rpc.SessionRpcRouter
import cc.noharry.agent.kit.subagent.AgentPreset
import cc.noharry.agent.kit.subagent.AgentProfilePolicy
import cc.noharry.agent.kit.swarm.SwarmCoordinator
import cc.noharry.agent.kit.trajectory.MetricsExportV1
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.AgentSession
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SubagentHost
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.session.TurnHandle
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.session.TurnLifecycleHook
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Admitted turn handle bundled with its captured environment and pre-start stream head sequence. */
internal data class AdmittedTurn(val handle: TurnHandle, val env: TurnEnvironment, val preStartHeadSeq: Long)

/**
 * Unified pure-KMP production host collapsing Desktop, Android, and iOS onto one `commonMain` server
 * over Ring-1 [DefaultAgentRuntime] and `:agent-store` [SessionStore].
 */
@OptIn(ExperimentalAtomicApi::class)
@ExperimentalAppServerApi
class AppServer(val config: AppServerConfig) {
    private data class SubagentConstraints(
        val ceiling: ConnectionCeiling,
        val turnPolicy: TurnPermissionPolicy,
        val deadlineEpochMillis: Long?,
    )

    private val serverScope = CoroutineScope(SupervisorJob() + config.dispatcher)
    private val connMutex = Mutex()
    private val connections = LinkedHashMap<String, ServerConnectionSession>()
    private val peers = LinkedHashMap<String, JsonRpcPeer>()
    private val activeHandles = LinkedHashMap<SessionId, ArrayDeque<TurnHandle>>()
    private val turnConstraints = LinkedHashMap<Pair<SessionId, TurnId>, SubagentConstraints>()
    private val inheritedSubagentConstraints = LinkedHashMap<SessionId, SubagentConstraints>()
    private val sessionLifecycleMutexes = LinkedHashMap<SessionId, Mutex>()
    private val extraSecrets = LinkedHashMap<Long, Pair<Boolean, () -> Collection<String>>>()
    private val connSeq = AtomicLong(0L); private val secretSeq = AtomicLong(0L)
    private val acceptingTurns = AtomicBoolean(true); private val inFlightAdmissions = AtomicInt(0)
    private val startMutex = Mutex(); private var started = false
    private var secretHandle: AutoCloseable? = null

    internal val leaseAwareStore = LeaseAwareSessionStore(config.store)
    internal val extensionRouter = ExtensionRpcRouter()
    internal val configStore = createConfigStore()
    internal val modelResolver = ModelProfileResolver(config.clientFactory, config.envLookup, config.httpTransport, officialRegistry = configStore.officialRegistry)
    internal val deliveryLoop = HostDeliveryLoop(leaseAwareStore, holderHint = "${config.serverName}-delivery", nowMillis = config.nowMillis)
    internal val ingressService = HostIngressService(leaseAwareStore, deliveryLoop, nowMillis = config.nowMillis)
    internal val interactionRouter = InteractionRouter()

    private val pluginRuntimeBridge = object : PluginRuntimeBridge {
        override suspend fun contributeExtension(sessionId: SessionId, contribution: ExtensionContribution): CommitResult =
            runtime.contributeExtension(sessionId, contribution)
        override val subagentHost: SubagentHost get() = runtime
        override suspend fun subagentChildBinding(
            parentSessionId: SessionId,
            parentTurnId: TurnId?,
            childSessionId: SessionId,
            childTurnId: TurnId,
        ): TurnExecutionBinding = captureSubagentChildBinding(parentSessionId, parentTurnId, childSessionId, childTurnId)
        override suspend fun subagentChildBindingForPreset(
            parentSessionId: SessionId,
            parentTurnId: TurnId?,
            childSessionId: SessionId,
            childTurnId: TurnId,
            policy: AgentProfilePolicy,
        ): TurnExecutionBinding = captureSubagentChildBinding(parentSessionId, parentTurnId, childSessionId, childTurnId, policy)
    }

    internal val pluginKernel = PluginKernel(extensionRouter, pluginRuntimeBridge)
    internal val extensionBridge = HostExtensionBridge { connMutex.withLock { connections.values.toList() } }
    internal val streamPump = DualChannelStreamPump(serverScope, extensionBridge) { connMutex.withLock { connections.values.toList() } }
    internal val envFactory = TurnEnvironmentFactory(
        configStore, modelResolver, pluginKernel, config.profilePolicy,
        config.toolProviders, config.providerTrustLevels, config.requiredProviderIds,
        config.trustedAutoApproveProviderIds,
        config.contextContributors, config.completionHooks, config.compactionStrategy,
        config.defaultMaxRounds, config.defaultMaxToolCallsPerTurn, config.defaultReasoningEffort,
    )

    private val runtimeDeleteLifecycleHook = object : TurnLifecycleHook {
        override suspend fun beforeDeleteSession(sessionId: SessionId) { allLifecycleHooks().forEach { it.beforeSessionDelete(sessionId) } }
    }

    internal val runtime: DefaultAgentRuntime = DefaultAgentRuntime(
        store = leaseAwareStore,
        config = RuntimeConfig(
            modelClient = envFactory.fallbackModelClient, toolProviders = config.toolProviders,
            systemInstructions = config.systemInstructions,
            defaultApprovalPolicy = config.initialApprovalMode?.let(TurnEnvironmentFactory::toApprovalPolicy) ?: config.profilePolicy.maxApprovalPolicy,
            maxRounds = config.defaultMaxRounds ?: Int.MAX_VALUE,
            maxToolCalls = config.defaultMaxToolCallsPerTurn ?: Int.MAX_VALUE,
            maxHistoryChars = config.maxHistoryChars ?: 120_000,
            completionHooks = emptyList(), contextContributors = emptyList(), compactionStrategy = null,
            turnLifecycleHook = runtimeDeleteLifecycleHook, holderHint = config.serverName,
            dispatcher = config.dispatcher, nowMillis = config.nowMillis,
            maxSubagentDepth = config.maxSubagentDepth, maxConcurrentSubagents = config.maxConcurrentSubagents,
        ),
    )

    internal val swarmHost: AppServerSwarmHost = AppServerSwarmHost(this, serverScope)
    private val rpcRouter = SessionRpcRouter(this, streamPump, extensionRouter)

    /** Ring-1 [SubagentHost] exposed for first-party plugins and host shells wiring `SubagentToolProvider`. */
    val subagentHost: SubagentHost get() = runtime

    /** Pure-KMP Ring-2 [SwarmCoordinator] wired to this server's runtime, durable board, and Channel A push. */
    @ExperimentalAgentRuntimeApi
    val swarmCoordinator: SwarmCoordinator get() = swarmHost.coordinator

    /** Single shared identity-preserving [ToolProvider] exposing Swarm & Board tools for this server. */
    val swarmToolProvider: ToolProvider get() = swarmHost.toolProvider

    /** Derives a strictly monotonic durable [SwarmAuthorization] for a member spawned by [sessionId]. */
    @ExperimentalAgentRuntimeApi
    suspend fun deriveSwarmAuthorization(
        treeId: TreeId,
        sessionId: SessionId,
        preset: AgentPreset,
        profileConstraint: SwarmProfileConstraint? = null,
        turnId: TurnId? = null,
    ): SwarmAuthorization = swarmHost.deriveAuthorizationForCaller(treeId, sessionId, preset, profileConstraint, turnId)

    /** Re-attaches board observers and runs BC-2 crash recovery for a Swarm tree on `.flog`. */
    suspend fun recoverSwarmTree(treeId: TreeId) = swarmHost.recoverTree(treeId)

    suspend fun start() = startMutex.withLock {
        if (started) return@withLock
        started = true
        configStore.loadPersisted(); refreshRegisteredSecrets()
        config.plugins.forEach { pluginKernel.install(it, config.profilePolicy) }
    }

    internal suspend fun refreshRegisteredSecrets() = connMutex.withLock {
        secretHandle?.close(); secretHandle = runtime.registerSecrets { collectConfigSecrets() }
    }

    /** Attaches one bidirectional JSON-RPC [MessageChannel] as an independent connection session. */
    fun attach(channel: MessageChannel, connectionId: String? = null): String {
        val cid = connectionId?.takeIf { it.isNotBlank() } ?: "conn-${connSeq.fetchAndAdd(1L) + 1L}"
        lateinit var connSession: ServerConnectionSession
        val peer = JsonRpcPeer(
            channel = channel, scope = serverScope,
            onRequest = { req -> rpcRouter.handle(connSession, req) },
            onNotification = {}, onClosed = { serverScope.launch { detach(cid) } },
        )
        connSession = ServerConnectionSession.overPeer(cid, peer, serverScope, config.outboundChannelCapacity, config.durableChannelCapacity)
        serverScope.launch {
            connMutex.withLock { connections[cid] = connSession; peers[cid] = peer }
            peer.start()
        }
        return cid
    }

    suspend fun registerExtensionRoute(route: ExtensionRoute) = extensionRouter.register(route)

    suspend fun registerSecrets(explicitShortLiterals: Boolean = false, supplier: () -> Collection<String>): AutoCloseable {
        val id = secretSeq.fetchAndAdd(1L) + 1L
        connMutex.withLock { extraSecrets[id] = explicitShortLiterals to supplier }
        val inner = runtime.registerSecrets(explicitShortLiterals, supplier)
        return AutoCloseable {
            inner.close()
            serverScope.launch { connMutex.withLock { extraSecrets.remove(id) } }
        }
    }

    suspend fun installPlugin(plugin: AppServerPlugin): Boolean = pluginKernel.install(plugin, config.profilePolicy)
    suspend fun uninstallPlugin(pluginId: String): Boolean = pluginKernel.uninstall(pluginId)
    suspend fun contributeExtension(sessionId: SessionId, contribution: ExtensionContribution): CommitResult = runtime.contributeExtension(sessionId, contribution)

    suspend fun scheduleHostDelivery(deliveryId: DeliveryId, targetTreeId: TreeId, targetSessionId: SessionId, kind: String, payloadJson: String): CommitResult =
        deliveryLoop.scheduleDelivery(HostDeliveryEnvelope(deliveryId, targetTreeId, targetSessionId, kind, payloadJson))

    suspend fun runHostDeliveryPass(effectBuilder: suspend (DeliveryId, TreeId, SessionId, String, String, Long) -> List<PendingEvent>): Int =
        deliveryLoop.deliverPendingOnce(
            TargetDeliveryEffectBuilder { e, now -> effectBuilder(e.deliveryId, e.targetTreeId, e.targetSessionId, e.kind, e.payloadJson, now) },
        ).deliveredIds.size

    suspend fun submitIngress(operationId: OperationId, deliveryId: DeliveryId, source: String, targetTreeId: TreeId, targetSessionId: SessionId, kind: String, payloadJson: String): CommitResult =
        ingressService.submitIngress(HostIngressRequest(operationId, deliveryId, source, targetTreeId, targetSessionId, kind, payloadJson))

    fun currentConfig(): ConfigSnapshotDto = configStore.snapshot.value.toProtocolDto()

    suspend fun prepareForBackground(timeoutMillis: Long = 5_000L): Boolean {
        acceptingTurns.store(false)
        return withTimeoutOrNull(timeoutMillis.coerceAtLeast(1L)) {
            swarmHost.suspendAll()
            while (true) {
                interruptAllActiveTurns()
                val activeEmpty = connMutex.withLock { activeHandles.isEmpty() }
                if (inFlightAdmissions.load() == 0 && activeEmpty && leaseAwareStore.activeLeaseCount() == 0) return@withTimeoutOrNull true
                delay(10L)
            }
            @Suppress("UNREACHABLE_CODE") true
        } ?: false
    }

    fun resumeFromBackground() {
        acceptingTurns.store(true)
        serverScope.launch { swarmHost.resumeAll() }
    }

    suspend fun interruptAllActiveTurns() {
        val handles = connMutex.withLock { activeHandles.values.flatten() }
        handles.forEach { runCatching { it.interrupt() } }; handles.forEach { runCatching { it.await() } }
        streamPump.interruptAllActiveTurns()
    }

    suspend fun shutdown() {
        acceptingTurns.store(false)
        swarmHost.shutdown()
        withTimeoutOrNull(1_000L) { while (inFlightAdmissions.load() > 0) delay(5L) }
        interruptAllActiveTurns()
        streamPump.shutdown()
        val (conns, activePeers) = connMutex.withLock {
            val c = connections.values.toList(); val p = peers.values.toList()
            connections.clear(); peers.clear(); activeHandles.clear(); turnConstraints.clear(); inheritedSubagentConstraints.clear(); extraSecrets.clear()
            c to p
        }
        conns.forEach { it.close() }; activePeers.forEach { it.close() }
        secretHandle?.close(); secretHandle = null
        runtime.shutdown()
        pluginKernel.shutdown()
        serverScope.cancel()
    }

    internal suspend fun startTurnWithEnvironment(
        session: AgentSession, input: TurnInput, ceiling: ConnectionCeiling,
        turnPolicy: TurnPermissionPolicy, maxRounds: Int?, deadlineMillis: Long?,
        requestId: String? = null, maxToolCallsPerTurn: Int? = null, reasoningEffort: String? = null,
    ): AdmittedTurn {
        val lock = connMutex.withLock { sessionLifecycleMutexes.getOrPut(session.id) { Mutex() } }
        return lock.withLock {
            inFlightAdmissions.fetchAndAdd(1)
            try {
                if (!acceptingTurns.load()) throw RpcErrorMapper.rejected("SERVER_SUSPENDING", "Server is draining for background suspension.")
                val (sessionPolicy, sessionModel) = resolveDurableSessionPolicy(session)
                val deadlineEpochMillis = deadlineMillis?.let { config.nowMillis() + it }
                val constraints = SubagentConstraints(ceiling, turnPolicy, deadlineEpochMillis)
                val constraintHook = object : HostTurnLifecycleHook {
                    override suspend fun beforeTurn(sessionId: SessionId, turnId: TurnId, interactive: Boolean) {
                        connMutex.withLock { turnConstraints.getOrPut(sessionId to turnId) { constraints } }
                    }
                }
                val env = envFactory.capture(
                    ceiling, sessionPolicy, turnPolicy, maxRounds, deadlineMillis, deadlineEpochMillis,
                    requestId, maxToolCallsPerTurn, reasoningEffort, sessionModel, listOf(constraintHook) + config.turnLifecycleHooks,
                    extraToolProviders = if (config.swarmConfig.enableTools) listOf(swarmHost.toolProvider) else emptyList(),
                )
                if (!acceptingTurns.load()) throw RpcErrorMapper.rejected("SERVER_SUSPENDING", "Server is draining for background suspension.")
                val preHeadSeq = config.store.getSummary(session.id)?.headSeq ?: 0L
                val handle = session.startTurn(input, env.options, env.binding)
                if (!acceptingTurns.load()) {
                    runCatching { handle.interrupt() }; runCatching { handle.await() }
                    throw RpcErrorMapper.rejected("SERVER_SUSPENDING", "Server is draining for background suspension.")
                }
                connMutex.withLock {
                    val queue = activeHandles.getOrPut(session.id) { ArrayDeque() }
                    if (queue.none { it === handle }) queue.addLast(handle)
                    turnConstraints[session.id to handle.id] = constraints
                }
                watchTurnCompletion(session.id, handle)
                AdmittedTurn(handle, env, preHeadSeq)
            } finally {
                inFlightAdmissions.fetchAndAdd(-1)
            }
        }
    }

    private fun watchTurnCompletion(sessionId: SessionId, handle: TurnHandle) {
        serverScope.launch {
            try { handle.await() } finally {
                withContext(NonCancellable) {
                    connMutex.withLock {
                        activeHandles[sessionId]?.let { q ->
                            q.removeAll { it === handle }
                            if (q.isEmpty()) activeHandles.remove(sessionId)
                        }
                        turnConstraints.remove(sessionId to handle.id)
                    }
                }
            }
        }
    }

    /** Serializes `session/delete` against active turns and invokes [HostTurnLifecycleHook.beforeSessionDelete] via Ring-1. */
    internal suspend fun deleteSessionSerialized(sessionId: SessionId): Boolean {
        val lock = connMutex.withLock { sessionLifecycleMutexes.getOrPut(sessionId) { Mutex() } }
        return lock.withLock {
            val active = connMutex.withLock { activeHandles[sessionId]?.toList().orEmpty() }
            active.forEach { runCatching { it.interrupt() } }
            active.forEach { runCatching { it.await() } }
            connMutex.withLock {
                turnConstraints.keys.filter { it.first == sessionId }.forEach(turnConstraints::remove)
                inheritedSubagentConstraints.remove(sessionId)
            }
            runtime.deleteSession(sessionId)
        }
    }

    internal suspend fun findFreshTerminalSeq(sessionId: SessionId, turnId: TurnId, afterSeq: Long): Pair<Boolean, Long> {
        val rec = config.store.getSummary(sessionId, includeDeleted = true) ?: return false to afterSeq
        val events = config.store.loadEvents(rec.treeId, StreamId.forSession(sessionId), afterSeq = afterSeq)
        val fresh = events.any { it.turnId == turnId && it.type == "v2.turn.finished" }
        return fresh to rec.headSeq
    }

    internal suspend fun allLifecycleHooks(): List<HostTurnLifecycleHook> =
        config.turnLifecycleHooks + pluginKernel.snapshot().turnLifecycleHooks

    internal fun effectiveProfilePolicy(): ProfilePermissionPolicy {
        val snap = configStore.snapshot.value
        val base = config.profilePolicy
        return ProfilePermissionPolicy(
            maxApprovalPolicy = PermissionIntersector.stricterApproval(base.maxApprovalPolicy, TurnEnvironmentFactory.toApprovalPolicy(snap.approvalMode)),
            shellEnabled = base.shellEnabled && snap.shellEnabled,
            fileEditEnabled = base.fileEditEnabled && snap.fileEditEnabled,
            sandboxMode = PermissionIntersector.stricterSandbox(base.sandboxMode, TurnEnvironmentFactory.toSandboxMode(snap.sandboxMode)),
            workspaceRoot = base.workspaceRoot, trustedPluginPublishers = base.trustedPluginPublishers, allowUnsignedPackages = base.allowUnsignedPackages,
        )
    }

    /** Authoritative host-enforced sandbox mode attested in `InitializeResult` (never claims stricter than host enforces). */
    internal fun enforcedSandboxMode(): SandboxMode = config.enforcedSandboxMode ?: effectiveProfilePolicy().sandboxMode

    internal fun redactText(raw: String): String =
        if (raw.isEmpty()) raw else runtime.redactText(raw)

    internal suspend fun redactHostText(raw: String): String {
        if (raw.isEmpty()) return raw
        var out = runtime.redactText(raw)
        for (secret in collectConfigSecrets()) if (secret.length >= 4 && secret in out) out = out.replace(secret, "[redacted]")
        val registered = connMutex.withLock { extraSecrets.values.toList() }
        for ((shortAllowed, supplier) in registered) {
            val minLen = if (shortAllowed) 3 else 4
            for (secret in runCatching { supplier() }.getOrDefault(emptyList())) {
                if (secret.length >= minLen && secret in out) out = out.replace(secret, "[redacted]")
            }
        }
        return out
    }

    internal suspend fun redactItemDto(item: SessionItemDto): SessionItemDto = item.copy(
        text = item.text?.let { redactHostText(it) },
        argumentsJson = item.argumentsJson?.let { redactHostText(it) },
        output = item.output?.let { redactHostText(it) },
        metadata = if (item.metadata.isEmpty()) item.metadata else item.metadata.mapValues { (_, v) -> redactHostText(v) },
    )

    internal suspend fun redactMetadataText(raw: String?): String? = raw?.let { redactHostText(it) }

    internal fun collectConfigSecrets(): Set<String> = modelResolver.collectConfiguredSecrets(configStore.snapshot.value)

    internal fun nextMetadataOperationId(sessionId: String): OperationId = OperationId("meta:$sessionId:${randomHex32()}")

    internal suspend fun resolveDurableSessionPolicy(session: AgentSession): Pair<SessionPermissionPolicy, ModelRef?> {
        val summary = session.snapshot().summary
        return SessionPermissionPolicy(approvalPolicy = summary.approvalPolicy, workspaceId = summary.workspaceId) to summary.model
    }

    internal suspend fun activeConnectionsSnapshot(): List<ServerConnectionSession> =
        connMutex.withLock { connections.values.toList() }

    internal data class CallerPolicyContext(
        val ceiling: ConnectionCeiling?,
        val sessionPolicy: SessionPermissionPolicy,
        val turnPolicy: TurnPermissionPolicy?,
    )

    internal suspend fun callerPolicyContextForSession(sessionId: SessionId, turnId: TurnId? = null): CallerPolicyContext {
        val sessionPolicy = runCatching { resolveDurableSessionPolicy(runtime.openSession(sessionId)).first }
            .getOrDefault(SessionPermissionPolicy())
        val active = connMutex.withLock {
            if (turnId != null) {
                turnConstraints[sessionId to turnId] ?: inheritedSubagentConstraints[sessionId]
            } else {
                activeHandles[sessionId]?.firstOrNull()?.id?.let { turnConstraints[sessionId to it] }
                    ?: inheritedSubagentConstraints[sessionId]
            }
        }
        return CallerPolicyContext(active?.ceiling, sessionPolicy, active?.turnPolicy)
    }

    @OptIn(ExperimentalAgentRuntimeApi::class)
    private suspend fun captureSubagentChildBinding(
        parentSessionId: SessionId,
        parentTurnId: TurnId?,
        childSessionId: SessionId,
        childTurnId: TurnId,
        presetPolicy: AgentProfilePolicy? = null,
    ): TurnExecutionBinding {
        val (policy, model) = runCatching { resolveDurableSessionPolicy(runtime.openSession(parentSessionId)) }
            .getOrDefault(SessionPermissionPolicy() to null)
        val parent = connMutex.withLock {
            parentTurnId?.let { turnConstraints[parentSessionId to it] }
                ?: inheritedSubagentConstraints[parentSessionId]
        }
        val childCeiling = PermissionIntersector.intersectSubagentCeiling(parent?.ceiling)
        val parentTurn = parent?.turnPolicy
        val mergedApproval = intersectOptionalApproval(parentTurn?.approvalPolicy, policy.approvalPolicy)
        val presetAllow = presetPolicy?.allowedTools?.takeIf { it.isNotEmpty() }
        val childTurnPolicy = TurnPermissionPolicy(
            approvalPolicy = mergedApproval,
            interactive = false,
            isSubagent = true,
            shellEnabled = intersectOptionalBool(parentTurn?.shellEnabled, presetPolicy?.allowShell),
            fileEditEnabled = intersectOptionalBool(parentTurn?.fileEditEnabled, presetPolicy?.allowWrite),
            allowedDomains = PermissionIntersector.intersectDomains(parentTurn?.allowedDomains, policy.allowedDomains),
            allowedTools = PermissionIntersector.intersectToolAllowLists(parentTurn?.allowedTools, presetAllow),
            deniedTools = PermissionIntersector.unionToolDenyLists(parentTurn?.deniedTools.orEmpty(), presetPolicy?.deniedTools.orEmpty()),
            allowedProviderIds = parentTurn?.allowedProviderIds,
            deniedProviderIds = parentTurn?.deniedProviderIds.orEmpty(),
        )
        val childDeadline = parent?.deadlineEpochMillis
        val childConstraints = SubagentConstraints(childCeiling, childTurnPolicy, childDeadline)
        connMutex.withLock {
            turnConstraints[childSessionId to childTurnId] = childConstraints
            inheritedSubagentConstraints[childSessionId] = childConstraints
        }
        return envFactory.capture(
            connectionCeiling = childCeiling,
            sessionPolicy = policy,
            turnPolicy = childTurnPolicy,
            deadlineEpochMillis = childDeadline,
            sessionModel = model,
        ).binding
    }

    private fun intersectOptionalBool(a: Boolean?, b: Boolean?): Boolean? = when {
        a == null -> b; b == null -> a; else -> a && b
    }

    private fun intersectOptionalApproval(a: ApprovalPolicy?, b: ApprovalPolicy?): ApprovalPolicy? = when {
        a == null -> b; b == null -> a; else -> PermissionIntersector.stricterApproval(a, b)
    }

    internal suspend fun pluginFeatures(): Set<String> = pluginKernel.snapshot().featureFlags
    internal suspend fun connectionMetrics(connectionId: String): ConnectionStreamMetrics? = connMutex.withLock { connections[connectionId]?.metrics() }
    internal suspend fun connectionFocusedSession(connectionId: String): SessionId? = connMutex.withLock { connections[connectionId]?.focusedSession() }

    internal suspend fun broadcastListChanged(reason: String, sessionId: String?) {
        val notice = SessionListChangedNotification(reason, sessionId)
        for (conn in connMutex.withLock { connections.values.toList() }) if (conn.isInitialized()) conn.deliverDurable(ServerNotifications.SESSION_LIST_CHANGED, notice)
    }

    internal suspend fun broadcastConfigChanged(snapshot: ConfigSnapshotDto) {
        val notice = ConfigChangedNotification(snapshot)
        for (conn in connMutex.withLock { connections.values.toList() }) if (conn.isInitialized()) conn.deliverDurable(ServerNotifications.CONFIG_CHANGED, notice)
    }

    internal suspend fun fetchModels(providerOverride: String?, baseUrlOverride: String?): Pair<CanonicalEndpoint, List<String>> {
        val fetcherFn = config.remoteModelListFetcher ?: throw RpcErrorMapper.rejected(RpcErrorMapper.CODE_CONFLICT, "No model list fetcher configured.")
        return modelResolver.fetchModels(configStore.snapshot.value, RemoteModelListFetcher { ep, k, h -> fetcherFn(ep.canonicalUrl, k, h) }, providerOverride, baseUrlOverride)
    }

    internal suspend fun exportMetricsJson(treeId: TreeId, sessionId: SessionId): String =
        config.metricsExporter?.invoke(config.store, treeId, sessionId)
            ?: MetricsExportV1.exportSessionJson(config.store, treeId, sessionId)

    private suspend fun detach(connectionId: String) {
        streamPump.removeConnection(connectionId)
        val conn = connMutex.withLock { peers.remove(connectionId); connections.remove(connectionId) }
        conn?.close()
    }

    private fun createConfigStore(): ProfileConfigStore {
        val p = config.profilePolicy
        val ceilingApprovalMode = fromApprovalPolicy(p.maxApprovalPolicy)
        val initialApprovalMode = config.initialApprovalMode ?: ceilingApprovalMode
        val sandboxMode = fromSandboxMode(p.sandboxMode)
        val specs = config.officialEndpoints.map { OfficialEndpointSpec(it.providerId, it.baseUrl, it.wire) }
        val initialOfficial = OfficialEndpointRegistry(specs).isOfficial(config.initialProviderId, config.initialBaseUrl, config.initialWire) ||
            config.initialProviderId.lowercase() in config.officialProviderIds
        val unit = EndpointCredentialUnit(
            config.initialProviderId, config.initialBaseUrl, config.initialWire, config.initialModel,
            config.initialApiKey, config.initialHeaders, initialOfficial,
        )
        val initial = ServerConfigSnapshot(
            1L, unit, approvalMode = initialApprovalMode, sandboxMode = sandboxMode,
            shellEnabled = p.shellEnabled, fileEditEnabled = p.fileEditEnabled,
            reasoningEffort = ProfileConfigStore.normalizeReasoningEffort(config.defaultReasoningEffort),
        )
        val port: ConfigFilePort = if (config.configFileReader != null && config.configFileWriter != null) {
            object : ConfigFilePort {
                override suspend fun readBytes(): ByteArray? = config.configFileReader.invoke()
                override suspend fun writeAtomicBytes(bytes: ByteArray) = config.configFileWriter.invoke(bytes)
            }
        } else InMemoryConfigFilePort()
        return ProfileConfigStore(
            initial, port, ProfileSecurityCeiling(ceilingApprovalMode, sandboxMode, p.shellEnabled, p.fileEditEnabled),
            config.officialProviderIds, specs, { snap -> config.configPublishValidator?.invoke(snap.toProtocolDto()) },
        )
    }

    private fun fromApprovalPolicy(policy: ApprovalPolicy): ApprovalMode = when (policy) {
        ApprovalPolicy.DENY_ALL -> ApprovalMode.DENY_ALL; ApprovalPolicy.APPROVE_ALL -> ApprovalMode.APPROVE_ALL; else -> ApprovalMode.ASK
    }

    private fun fromSandboxMode(mode: SandboxMode): ProtocolSandboxMode = when (mode) {
        SandboxMode.STRICT -> ProtocolSandboxMode.STRICT; SandboxMode.AUTO -> ProtocolSandboxMode.AUTO; SandboxMode.OFF -> ProtocolSandboxMode.OFF
    }

    private fun randomHex32(): String =
        Random.nextLong().toULong().toString(16).padStart(16, '0') +
            Random.nextLong().toULong().toString(16).padStart(16, '0')
}
