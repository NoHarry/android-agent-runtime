@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.core

import cc.noharry.agent.appserver.protocol.BoardMessageDto
import cc.noharry.agent.appserver.protocol.BoardTaskDto
import cc.noharry.agent.appserver.protocol.BoardUpdatedNotification
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SwarmMemberDto
import cc.noharry.agent.appserver.protocol.SwarmMemberStateDto
import cc.noharry.agent.appserver.protocol.SwarmRosterChangedNotification
import cc.noharry.agent.kit.board.BoardMemberRecord
import cc.noharry.agent.kit.board.BoardMemberState
import cc.noharry.agent.kit.board.BoardMessage
import cc.noharry.agent.kit.board.BoardService
import cc.noharry.agent.kit.board.BoardSnapshot
import cc.noharry.agent.kit.board.BoardTask
import cc.noharry.agent.kit.swarm.BoardStreamObserver
import cc.noharry.agent.kit.swarm.SwarmAuthorizationRequest
import cc.noharry.agent.kit.swarm.SwarmConfig
import cc.noharry.agent.kit.swarm.SwarmCoordinator
import cc.noharry.agent.kit.swarm.SwarmEventListener
import cc.noharry.agent.kit.swarm.SwarmMemberStatus
import cc.noharry.agent.kit.swarm.SwarmStatusSnapshot
import cc.noharry.agent.kit.swarm.SwarmToolProvider
import cc.noharry.agent.kit.swarm.SwarmWakeBindingFactory
import cc.noharry.agent.kit.swarm.SwarmWakeContext
import cc.noharry.agent.kit.swarm.SwarmWorkspaceProvisioner
import cc.noharry.agent.kit.subagent.AgentHostProfileCeiling
import cc.noharry.agent.kit.subagent.AgentPreset
import cc.noharry.agent.kit.subagent.AgentProfilePolicy
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.ToolPolicyDecision
import cc.noharry.agent.session.ToolPolicyEvaluator
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.TreeId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Host-level configuration for the pure-KMP Swarm subsystem wired into [AppServer]. */
@ExperimentalAppServerApi
data class SwarmHostConfig(
    val enableTools: Boolean = false,
    val maxActiveMembers: Int = 6,
    val maxDepth: Int = 1,
    val stallTimeoutMillis: Long = 120_000L,
    val defaultLifetimeMillis: Long = SwarmAuthorization.DEFAULT_LIFETIME_MILLIS,
    val defaultPerWakeDeadlineMillis: Long? = SwarmAuthorization.DEFAULT_PER_WAKE_DEADLINE_MILLIS,
    val defaultMaxWakes: Int = SwarmAuthorization.DEFAULT_MAX_WAKES,
    val workspaceProvisioner: SwarmWorkspaceProvisioner? = null,
) {
    init {
        require(maxActiveMembers >= 1) { "maxActiveMembers must be >= 1." }
        require(maxDepth in 0..SwarmAuthorization.HARD_MAX_DEPTH) { "maxDepth must be in 0..${SwarmAuthorization.HARD_MAX_DEPTH}." }
        require(stallTimeoutMillis >= 1L) { "stallTimeoutMillis must be >= 1." }
        require(defaultLifetimeMillis >= 1L) { "defaultLifetimeMillis must be >= 1." }
        require(defaultPerWakeDeadlineMillis == null || defaultPerWakeDeadlineMillis > 0L) { "defaultPerWakeDeadlineMillis must be positive." }
        require(defaultMaxWakes >= 1) { "defaultMaxWakes must be >= 1." }
    }
}

/**
 * Bridges Ring-2 [SwarmCoordinator] + [BoardService] + [SwarmToolProvider] into [AppServer]:
 * - Persists durable [SwarmAuthorization] on `.flog` and reconstructs every wake binding fail-closed.
 * - Preserves unmodified `ToolProvider` identity on every wake/preset binding.
 * - Pushes lossless Channel A `board/updated` and `swarm/rosterChanged` notifications to subscribed clients.
 * - Fences wake admission on `prepareForBackground()` / `shutdown()` BEFORE draining turns & runtime.
 */
internal class AppServerSwarmHost(
    private val server: AppServer,
    private val scope: CoroutineScope,
) {
    private val hostConfig: SwarmHostConfig = server.config.swarmConfig
    private val stateMutex = Mutex()
    private val attachedTrees = LinkedHashSet<TreeId>()
    private val lastPushedBoardSeq = LinkedHashMap<TreeId, Long>()
    private val lastPushedTasks = LinkedHashMap<TreeId, Map<String, BoardTask>>()
    private val lastPushedRoster = LinkedHashMap<TreeId, Map<String, Pair<BoardMemberState, Long>>>()
    private val lastMemberErrors = LinkedHashMap<Pair<TreeId, String>, String>()

    val board: BoardService = BoardService(
        store = server.leaseAwareStore,
        submitter = BoardService.contributionSubmitter { treeId, contribution ->
            server.runtime.contributeExtension(SessionId(treeId.value), contribution, contribution.expectedHeadSeq)
        },
        clock = server.config.nowMillis,
    )

    private val eventListener = object : SwarmEventListener {
        override suspend fun onBoardUpdated(treeId: TreeId, snapshot: BoardSnapshot) {
            pushBoardUpdate(treeId, snapshot)
        }

        override suspend fun onRosterChanged(treeId: TreeId, status: SwarmStatusSnapshot) {
            pushRosterChanges(treeId, status)
        }
    }

    val coordinator: SwarmCoordinator = SwarmCoordinator(
        runtime = server.runtime,
        subagentHost = server.runtime,
        store = server.leaseAwareStore,
        board = board,
        scope = scope,
        streamObserver = BoardStreamObserver { treeId, streamId, afterSeq ->
            server.runtime.observeStream(treeId, streamId, afterSeq)
        },
        config = SwarmConfig(
            maxActiveMembers = hostConfig.maxActiveMembers,
            maxDepth = minOf(hostConfig.maxDepth, server.config.maxSubagentDepth.coerceIn(0, SwarmAuthorization.HARD_MAX_DEPTH)),
            stallTimeoutMillis = hostConfig.stallTimeoutMillis,
            hostProfileCeiling = buildHostProfileCeiling(),
        ),
        wakeBindingFactory = SwarmWakeBindingFactory { ctx -> buildWakeBinding(ctx) },
        workspaceProvisioner = hostConfig.workspaceProvisioner,
        listener = eventListener,
        clock = server.config.nowMillis,
    )

    val toolProvider: SwarmToolProvider = SwarmToolProvider(
        coordinator = coordinator,
        store = server.leaseAwareStore,
        authorizationProvider = { req -> deriveAuthorizationForRequest(req).encodeJson() },
    )

    private suspend fun deriveAuthorizationForRequest(req: SwarmAuthorizationRequest): SwarmAuthorization {
        val p = req.resolvedPolicy
        val constraint = SwarmProfileConstraint(
            allowShell = p.allowShell, allowFileEdit = p.allowWrite, canSpawn = p.canSpawn,
            allowedTools = p.allowedTools.takeIf { it.isNotEmpty() }, deniedTools = p.deniedTools,
            modelAlias = p.model, workspaceMode = p.workspace.name,
        )
        return deriveAuthorizationForCaller(req.treeId, req.callerSessionId, req.preset, constraint, req.callerTurnId)
    }

    suspend fun ensureTreeAttached(treeId: TreeId) {
        val shouldRecover = stateMutex.withLock {
            if (treeId in attachedTrees) false else { attachedTrees += treeId; true }
        }
        if (shouldRecover) {
            val snap = board.snapshot(treeId)
            if (snap.members.isNotEmpty() || snap.wakeReservations.isNotEmpty()) {
                coordinator.recoverTree(treeId)
            }
        }
    }

    suspend fun recoverTree(treeId: TreeId) {
        stateMutex.withLock { attachedTrees += treeId }
        coordinator.recoverTree(treeId)
    }

    suspend fun deriveAuthorizationForCaller(
        treeId: TreeId,
        callerSessionId: SessionId,
        preset: AgentPreset,
        profileConstraint: SwarmProfileConstraint? = null,
        callerTurnId: TurnId? = null,
    ): SwarmAuthorization {
        stateMutex.withLock { attachedTrees += treeId }
        val snap = board.snapshot(treeId)
        val callerMember = snap.memberBySessionId(callerSessionId.value)
        val parentAuth = if (callerMember != null) {
            SwarmAuthorization.decodeJsonOrNull(callerMember.authorizationJson)
                ?: throw IllegalStateException("${SwarmAuthorization.CODE_AUTH_MISSING_OR_INVALID}: caller '${callerMember.name}' lacks valid authorization.")
        } else {
            null
        }
        if (parentAuth != null && !parentAuth.canSpawn) {
            throw IllegalStateException("SWARM_SPAWN_DENIED: member '${callerMember?.name}' is not permitted to spawn children.")
        }
        val callerPolicies = server.callerPolicyContextForSession(callerSessionId, callerTurnId)
        val baseCeiling = parentAuth?.toConnectionCeiling() ?: callerPolicies.ceiling
        val (effectiveCeiling, mergedConstraint) = SwarmAuthorization.intersectCallerPolicies(
            baseCeiling, callerPolicies.sessionPolicy, callerPolicies.turnPolicy, profileConstraint,
        )
        return SwarmAuthorization.deriveMonotonic(
            profilePolicy = server.effectiveProfilePolicy(), presetName = preset.name, nowMillis = server.config.nowMillis(),
            parentCeiling = effectiveCeiling, parentAuth = parentAuth, profileConstraint = mergedConstraint,
            lifetimeMillis = hostConfig.defaultLifetimeMillis, perWakeDeadlineMillis = hostConfig.defaultPerWakeDeadlineMillis,
            maxWakes = hostConfig.defaultMaxWakes,
            maxDepth = minOf(hostConfig.maxDepth, server.config.maxSubagentDepth.coerceIn(0, SwarmAuthorization.HARD_MAX_DEPTH)),
            maxToolCallsPerWake = server.config.defaultMaxToolCallsPerTurn,
        )
    }

    suspend fun suspendAll() = coordinator.suspendAll()

    suspend fun resumeAll() {
        val trees = stateMutex.withLock { attachedTrees.toList() }
        coordinator.resumeAll(trees)
    }

    suspend fun shutdown() {
        coordinator.shutdown()
        stateMutex.withLock {
            attachedTrees.clear(); lastPushedBoardSeq.clear(); lastPushedTasks.clear()
            lastPushedRoster.clear(); lastMemberErrors.clear()
        }
    }

    private suspend fun buildWakeBinding(ctx: SwarmWakeContext): TurnExecutionBinding {
        val memberKey = ctx.treeId to ctx.member.memberId
        val auth = SwarmAuthorization.decodeJsonOrNull(ctx.authorizationJson)
            ?: return recordAndDenyWake(memberKey, SwarmAuthorization.CODE_AUTH_MISSING_OR_INVALID, "Missing or invalid persisted SwarmAuthorization for '${ctx.member.name}'.")
        val now = server.config.nowMillis()
        val priorWakes = countPriorWakes(ctx)
        val rejection = auth.validateWake(now, priorWakes)
        if (rejection != null) {
            val code = rejection.substringBefore(':', SwarmAuthorization.CODE_AUTH_EXPIRED)
            return recordAndDenyWake(memberKey, code, rejection)
        }
        val deadlineEpoch = auth.computeWakeDeadlineEpochMillis(now)
        if (deadlineEpoch != null && deadlineEpoch <= now) {
            return recordAndDenyWake(memberKey, SwarmAuthorization.CODE_AUTH_EXPIRED, "Swarm member '${ctx.member.name}' wake deadline already expired.")
        }
        stateMutex.withLock { lastMemberErrors.remove(memberKey) }
        val policy = tightenTurnPolicy(auth, ctx.policy)
        val sessionPolicy = SessionPermissionPolicy(
            approvalPolicy = TurnEnvironmentFactory.toApprovalPolicy(auth.maxApprovalMode),
            workspaceId = ctx.member.workspaceId ?: auth.workspaceId,
            allowedDomains = auth.allowedDomains,
            shellEnabled = policy.shellEnabled,
            fileEditEnabled = policy.fileEditEnabled,
        )
        return server.envFactory.capture(
            connectionCeiling = auth.toConnectionCeiling(),
            sessionPolicy = sessionPolicy,
            turnPolicy = policy,
            maxRounds = auth.maxRoundsPerWake,
            deadlineEpochMillis = deadlineEpoch,
            requestId = ctx.reservation?.wakeId,
            maxToolCallsPerTurn = auth.maxToolCallsPerWake,
            sessionModel = auth.modelRefOrNull() ?: parseModelRef(auth.modelAlias) ?: parseModelRef(ctx.policy.model),
            extraToolProviders = listOf(toolProvider),
        ).binding
    }

    private suspend fun countPriorWakes(ctx: SwarmWakeContext): Int {
        val resv = ctx.reservation ?: return 0
        val snap = board.snapshot(ctx.treeId)
        return snap.wakeReservations.values.count { it.memberId == ctx.member.memberId && it.wakeId != resv.wakeId }
    }

    private fun tightenTurnPolicy(auth: SwarmAuthorization, policy: AgentProfilePolicy): TurnPermissionPolicy {
        val base = auth.toTurnPolicy()
        val policyAllow = policy.allowedTools.takeIf { it.isNotEmpty() }
        return base.copy(
            shellEnabled = auth.allowShell && policy.allowShell,
            fileEditEnabled = auth.allowFileEdit && policy.allowWrite,
            allowedTools = PermissionIntersector.intersectToolAllowLists(base.allowedTools, policyAllow),
            deniedTools = PermissionIntersector.unionToolDenyLists(base.deniedTools, policy.deniedTools),
        )
    }

    private suspend fun recordAndDenyWake(memberKey: Pair<TreeId, String>, code: String, message: String): TurnExecutionBinding {
        stateMutex.withLock { lastMemberErrors[memberKey] = message }
        return deniedWakeBinding(code, message)
    }

    private fun deniedWakeBinding(code: String, message: String): TurnExecutionBinding {
        val failModel = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
                throw IllegalStateException("$code: $message")
            }
        }
        val denyAll = ToolPolicyEvaluator { _, _, _, _, _ -> ToolPolicyDecision.Deny(message, code) }
        return TurnExecutionBinding(modelClient = failModel, toolProviders = emptyList(), toolPolicyEvaluator = denyAll, maxRounds = 1, maxToolCallsPerTurn = 0)
    }

    private fun buildHostProfileCeiling(): AgentHostProfileCeiling {
        val p = server.config.profilePolicy
        return AgentHostProfileCeiling(
            allowWrite = p.fileEditEnabled, allowShell = p.shellEnabled,
            allowSpawn = hostConfig.maxDepth > 0 && server.config.maxSubagentDepth > 0,
            maxSpawnDepth = minOf(hostConfig.maxDepth, server.config.maxSubagentDepth.coerceIn(0, SwarmAuthorization.HARD_MAX_DEPTH)),
        )
    }

    private suspend fun pushBoardUpdate(treeId: TreeId, snapshot: BoardSnapshot) {
        val (prevSeq, changedTasks) = stateMutex.withLock {
            attachedTrees += treeId
            val prev = lastPushedBoardSeq[treeId] ?: 0L
            val prevTasks = lastPushedTasks[treeId].orEmpty()
            val deltas = snapshot.tasks.values.filter { prevTasks[it.taskId] != it }
            if (snapshot.headSeq <= prev && deltas.isEmpty()) return
            if (snapshot.headSeq > prev) lastPushedBoardSeq[treeId] = snapshot.headSeq
            if (deltas.isNotEmpty()) lastPushedTasks[treeId] = snapshot.tasks.toMap()
            prev to deltas
        }
        val newMessages = snapshot.messages.filter { it.seq > prevSeq }
        for (msg in newMessages) {
            val targets = resolveVisibleTargetSessions(treeId, snapshot, msg)
            val notice = BoardUpdatedNotification(treeId.value, treeId.value, msg.seq, message = toMessageDto(msg))
            deliverToSessions(targets) { conn -> conn.deliverDurable(ServerNotifications.BOARD_UPDATED, notice) }
        }
        if (changedTasks.isNotEmpty()) {
            val taskTargets = buildSet { add(SessionId(treeId.value)); snapshot.members.values.forEach { add(SessionId(it.sessionId)) } }
            for (task in changedTasks) {
                val notice = BoardUpdatedNotification(treeId.value, treeId.value, snapshot.headSeq, task = toTaskDto(task))
                deliverToSessions(taskTargets) { conn -> conn.deliverDurable(ServerNotifications.BOARD_UPDATED, notice) }
            }
        }
    }

    private suspend fun pushRosterChanges(treeId: TreeId, status: SwarmStatusSnapshot) {
        val changed = stateMutex.withLock {
            val prev = lastPushedRoster[treeId].orEmpty()
            val next = status.members.associate { it.memberId to (it.state to it.generation) }
            lastPushedRoster[treeId] = next
            status.members.filter { m -> prev[m.memberId] != (m.state to m.generation) }
        }
        if (changed.isEmpty()) return
        val targets = buildSet { add(SessionId(treeId.value)); status.members.forEach { add(SessionId(it.sessionId)) } }
        for (member in changed) {
            val dto = toMemberDto(treeId, member)
            val notice = SwarmRosterChangedNotification(treeId.value, treeId.value, status.headSeq, dto, member.state.name.lowercase())
            deliverToSessions(targets) { conn -> conn.deliverDurable(ServerNotifications.SWARM_ROSTER_CHANGED, notice) }
        }
    }

    private fun resolveVisibleTargetSessions(treeId: TreeId, snapshot: BoardSnapshot, msg: BoardMessage): Set<SessionId> {
        val directed = msg.directedTo ?: return buildSet {
            add(SessionId(treeId.value)); snapshot.members.values.forEach { add(SessionId(it.sessionId)) }
        }
        return buildSet {
            resolveParticipantSession(treeId, snapshot, msg.fromMemberId)?.let(::add)
            resolveParticipantSession(treeId, snapshot, directed)?.let(::add)
        }
    }

    private fun resolveParticipantSession(treeId: TreeId, snapshot: BoardSnapshot, idOrName: String): SessionId? = when {
        idOrName == "coordinator" || idOrName == treeId.value -> SessionId(treeId.value)
        else -> snapshot.members[idOrName]?.sessionId?.let(::SessionId)
            ?: snapshot.memberByName(idOrName)?.sessionId?.let(::SessionId)
            ?: SessionId(idOrName)
    }

    private suspend fun deliverToSessions(targets: Set<SessionId>, send: suspend (ServerConnectionSession) -> Boolean) {
        if (targets.isEmpty()) return
        for (conn in server.activeConnectionsSnapshot()) {
            if (conn.isInitialized() && targets.any { conn.isSubscribed(it) }) send(conn)
        }
    }

    internal suspend fun toMemberDto(treeId: TreeId, m: SwarmMemberStatus): SwarmMemberDto {
        val err = if (m.state == BoardMemberState.CLOSED) m.closeReason
        else stateMutex.withLock { lastMemberErrors[treeId to m.memberId] } ?: m.closeReason
        return SwarmMemberDto(
            memberId = m.memberId, name = m.name, preset = m.preset.name, sessionId = m.sessionId,
            workspaceId = m.workspaceId, state = toMemberStateDto(m.state), parkedSinceSeq = m.parkedSinceSeq,
            mentionsOnly = m.mentionsOnly, generation = m.generation,
            lastError = err?.let { server.redactHostText(it) },
        )
    }

    internal suspend fun toMessageDto(m: BoardMessage): BoardMessageDto = BoardMessageDto(
        seq = m.seq, fromMemberId = m.fromMemberId, fromName = m.fromName,
        mentions = m.mentions, broadcastAll = m.broadcastAll, directedTo = m.directedTo,
        body = server.redactHostText(m.body), createdAtEpochMillis = m.recordedAtEpochMillis,
    )

    internal suspend fun toTaskDto(t: BoardTask): BoardTaskDto = BoardTaskDto(
        taskId = t.taskId, title = server.redactHostText(t.title), status = t.status.name,
        ownerMemberId = t.assignee, summary = t.notes?.let { server.redactHostText(it) },
        updatedAtEpochMillis = t.updatedAtEpochMillis,
    )

    private fun toMemberStateDto(s: BoardMemberState): SwarmMemberStateDto = when (s) {
        BoardMemberState.REGISTERED -> SwarmMemberStateDto.REGISTERED; BoardMemberState.READY -> SwarmMemberStateDto.READY
        BoardMemberState.RUNNING -> SwarmMemberStateDto.RUNNING; BoardMemberState.PARKING -> SwarmMemberStateDto.PARKING
        BoardMemberState.PARKED -> SwarmMemberStateDto.PARKED; BoardMemberState.FAILED -> SwarmMemberStateDto.FAILED
        BoardMemberState.BLOCKED -> SwarmMemberStateDto.BLOCKED; BoardMemberState.CLOSING -> SwarmMemberStateDto.CLOSING
        BoardMemberState.CLOSED -> SwarmMemberStateDto.CLOSED
    }

    private fun parseModelRef(raw: String?): ModelRef? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val idx = trimmed.indexOf('/')
        return if (idx in 1 until trimmed.lastIndex) ModelRef(trimmed.substring(0, idx), trimmed.substring(idx + 1)) else null
    }
}
