package cc.noharry.agent.appserver.rpc

import cc.noharry.agent.SteerResult
import cc.noharry.agent.TurnInput
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondResult
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfigConnectParams
import cc.noharry.agent.appserver.protocol.ConfigFetchModelsParams
import cc.noharry.agent.appserver.protocol.ConfigFetchModelsResult
import cc.noharry.agent.appserver.protocol.ConfigReloadParams
import cc.noharry.agent.appserver.protocol.ConfigSetModelParams
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.PROTOCOL_VERSION
import cc.noharry.agent.appserver.protocol.QuestionAnswerParams
import cc.noharry.agent.appserver.protocol.QuestionAnswerResult
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionDeleteParams
import cc.noharry.agent.appserver.protocol.SessionDeleteResult
import cc.noharry.agent.appserver.protocol.SessionExportMetricsParams
import cc.noharry.agent.appserver.protocol.SessionExportMetricsResult
import cc.noharry.agent.appserver.protocol.SessionForkParams
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.SessionListParams
import cc.noharry.agent.appserver.protocol.SessionOpenParams
import cc.noharry.agent.appserver.protocol.SessionPageDto
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.SessionReadResult
import cc.noharry.agent.appserver.protocol.SessionSubscribeParams
import cc.noharry.agent.appserver.protocol.SessionSubscribeResult
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.SessionUnsubscribeParams
import cc.noharry.agent.appserver.protocol.SessionUpdateMetadataParams
import cc.noharry.agent.appserver.protocol.SteerOutcome
import cc.noharry.agent.appserver.protocol.TurnInterruptParams
import cc.noharry.agent.appserver.protocol.TurnInterruptResult
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStartResult
import cc.noharry.agent.appserver.protocol.TurnSteerParams
import cc.noharry.agent.appserver.protocol.TurnSteerResult
import cc.noharry.agent.appserver.config.ServerConfigSnapshot
import cc.noharry.agent.appserver.core.ConnectionCeiling
import cc.noharry.agent.appserver.core.PermissionIntersector
import cc.noharry.agent.appserver.core.ServerConnectionSession
import cc.noharry.agent.appserver.core.TurnEnvironmentFactory
import cc.noharry.agent.appserver.core.TurnPermissionPolicy
import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.SessionQuery
import cc.noharry.agent.session.SessionSteerOptions
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.SessionChange
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.SummaryPatch
import cc.noharry.agent.store.WriteAuthority
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement

/**
 * Canonical JSON-RPC request router (`PROTOCOL_VERSION = 3`).
 * Enforces uninitialized fail-closed guard, explicit `sessionId`, endpoint pin invalidation,
 * per-connection focus (zero global `activeSessionId`), cursor-aware `session/read`, and broker attestation.
 */
internal class SessionRpcRouter(
    private val server: AppServer,
    private val streamPump: DualChannelStreamPump,
    private val extensionRouter: ExtensionRpcRouter,
) {
    private val swarmHandler = SwarmRpcHandler(server)
    suspend fun handle(connection: ServerConnectionSession, request: JsonRpcRequest): JsonElement? = try {
        dispatch(connection, request)
    } catch (t: Throwable) {
        throw RpcErrorMapper.mapThrowable(t)
    }

    private suspend fun dispatch(conn: ServerConnectionSession, req: JsonRpcRequest): JsonElement? {
        if (req.method == ClientRequests.INITIALIZE.name) return handleInitialize(conn, req.params)
        val ceiling = conn.requireInitialized(req.method)
        return when (req.method) {
            ClientRequests.SESSION_CREATE.name -> encode(SessionSummaryDto.serializer(), handleSessionCreate(req.params))
            ClientRequests.SESSION_OPEN.name -> encode(SessionSummaryDto.serializer(), handleSessionOpen(req.params))
            ClientRequests.SESSION_LIST.name -> encode(SessionPageDto.serializer(), handleSessionList(req.params))
            ClientRequests.SESSION_READ.name -> encode(SessionReadResult.serializer(), handleSessionRead(req.params))
            ClientRequests.SESSION_FORK.name -> encode(SessionSummaryDto.serializer(), handleSessionFork(req.params))
            ClientRequests.SESSION_DELETE.name -> encode(SessionDeleteResult.serializer(), handleSessionDelete(req.params))
            ClientRequests.SESSION_UPDATE_METADATA.name -> encode(SessionSummaryDto.serializer(), handleUpdateMetadata(req.params))
            ClientRequests.SESSION_SUBSCRIBE.name -> encode(SessionSubscribeResult.serializer(), handleSubscribe(conn, req.params))
            ClientRequests.SESSION_UNSUBSCRIBE.name -> encode(Empty.serializer(), handleUnsubscribe(conn, req.params))
            ClientRequests.SESSION_EXPORT_METRICS.name -> encode(SessionExportMetricsResult.serializer(), handleExportMetrics(req.params))
            ClientRequests.TURN_START.name -> encode(TurnStartResult.serializer(), handleTurnStart(conn, ceiling, req.params))
            ClientRequests.TURN_STEER.name -> encode(TurnSteerResult.serializer(), handleTurnSteer(conn, req.params))
            ClientRequests.TURN_INTERRUPT.name -> encode(TurnInterruptResult.serializer(), handleTurnInterrupt(req.params))
            ClientRequests.APPROVAL_RESPOND.name -> encode(ApprovalRespondResult.serializer(), handleApprovalRespond(conn, ceiling, req.params))
            ClientRequests.QUESTION_ANSWER.name -> encode(QuestionAnswerResult.serializer(), handleQuestionAnswer(ceiling, req.params))
            else -> dispatchConfigOrExtension(conn, ceiling, req)
        }
    }

    private suspend fun dispatchConfigOrExtension(conn: ServerConnectionSession, ceiling: ConnectionCeiling, req: JsonRpcRequest): JsonElement? =
        when (req.method) {
            ClientRequests.CONFIG_GET.name -> encode(ConfigSnapshotDto.serializer(), server.currentConfig())
            ClientRequests.CONFIG_SET_OPTION.name -> encode(ConfigSnapshotDto.serializer(), handleConfigMutate(ceiling, req.method) {
                server.configStore.setOption(decode(ConfigSetOptionParams.serializer(), req.params))
            })
            ClientRequests.CONFIG_SET_MODEL.name -> encode(ConfigSnapshotDto.serializer(), handleConfigMutate(ceiling, req.method) {
                server.configStore.setModel(decode(ConfigSetModelParams.serializer(), req.params))
            })
            ClientRequests.CONFIG_CONNECT.name -> encode(ConfigSnapshotDto.serializer(), handleConfigMutate(ceiling, req.method) {
                server.configStore.connect(decode(ConfigConnectParams.serializer(), req.params))
            })
            ClientRequests.CONFIG_RELOAD.name -> encode(ConfigSnapshotDto.serializer(), handleConfigReload(req.params))
            ClientRequests.CONFIG_FETCH_MODELS.name -> encode(ConfigFetchModelsResult.serializer(), handleFetchModels(conn, ceiling, req.params))
            else -> {
                val (swarmHandled, swarmResult) = swarmHandler.tryHandle(conn, req)
                if (swarmHandled) return swarmResult
                val ctx = ExtensionRpcContext(conn.connectionId, req.method, ceiling, conn.focusedSession()?.value)
                val (handled, result) = extensionRouter.dispatch(req.method, req.params, ctx)
                if (handled) result else throw RpcErrorMapper.methodNotFound(req.method)
            }
        }

    private suspend fun handleInitialize(conn: ServerConnectionSession, raw: JsonElement?): JsonElement {
        server.start()
        val params = decode(InitializeParams.serializer(), raw)
        val c = params.ceiling
        val ceiling = ConnectionCeiling(
            interactive = c.interactive,
            maxApprovalPolicy = TurnEnvironmentFactory.toApprovalPolicy(c.maxApprovalMode),
            shellEnabled = c.allowShell,
            fileEditEnabled = c.allowFileEdit,
            sandboxMode = TurnEnvironmentFactory.toSandboxMode(c.minSandboxMode),
            pinnedCanonicalEndpoint = c.pinnedEndpoint,
        )
        val hostEnforcedSandbox = server.enforcedSandboxMode()
        PermissionIntersector.validateSandboxCompatibility(hostEnforcedSandbox, ceiling.sandboxMode)?.let { msg ->
            throw RpcErrorMapper.rejected(
                RpcErrorMapper.CODE_INCOMPATIBLE_SANDBOX_MODE,
                msg,
                mapOf("hostSandboxMode" to hostEnforcedSandbox.name, "requestedSandboxMode" to ceiling.sandboxMode.name),
            )
        }
        val cfg = server.currentConfig()
        val bound = conn.bindInitialize(ceiling, cfg.canonicalEndpoint)
        val eff = PermissionIntersector.intersect(server.effectiveProfilePolicy(), bound)
        val result = InitializeResult(
            protocolVersion = PROTOCOL_VERSION,
            serverName = server.config.serverName,
            serverVersion = server.config.serverVersion,
            features = server.pluginFeatures(),
            configRevision = cfg.revision,
            canonicalEndpoint = cfg.canonicalEndpoint,
            profileId = server.config.profileId,
            workspaceRoot = eff.workspaceRoot,
            approvalMode = toApprovalMode(eff.approvalPolicy),
            sandboxMode = toProtocolSandboxMode(hostEnforcedSandbox),
            shellEnabled = eff.shellEnabled,
            fileEditEnabled = eff.fileEditEnabled,
        )
        return encode(InitializeResult.serializer(), result)
    }

    private suspend fun handleSessionCreate(raw: JsonElement?): SessionSummaryDto {
        val p = decode(SessionCreateParams.serializer(), raw)
        val cleanTitle = server.redactMetadataText(p.title)
        val session = server.runtime.createSession(
            SessionOptions(
                sessionId = p.sessionId?.let(::SessionId), alias = p.alias, workspaceId = p.workspaceId,
                scene = p.scene, title = cleanTitle, instructions = p.instructions,
                approvalPolicy = p.approvalMode?.let(TurnEnvironmentFactory::toApprovalPolicy),
            ),
        )
        val summary = session.snapshot().summary
        server.broadcastListChanged("created", session.id.value)
        return DualChannelStreamPump.toSummaryDto(summary)
    }

    private suspend fun handleSessionOpen(raw: JsonElement?): SessionSummaryDto {
        val p = decode(SessionOpenParams.serializer(), raw)
        val sid = p.sessionId
        val session = try {
            if (!sid.isNullOrBlank()) server.runtime.openSession(SessionId(sid)) else server.runtime.openByAlias(p.alias!!)
        } catch (e: NoSuchElementException) {
            throw RpcErrorMapper.rejected(RpcErrorMapper.CODE_SESSION_NOT_FOUND, e.message ?: "Session not found.")
        }
        return DualChannelStreamPump.toSummaryDto(session.snapshot().summary)
    }

    private suspend fun handleSessionList(raw: JsonElement?): SessionPageDto {
        val p = if (raw == null) SessionListParams() else decode(SessionListParams.serializer(), raw)
        val page = server.runtime.listSessions(
            SessionQuery(p.workspaceId, p.parentSessionId?.let(::SessionId), p.includeSubagents, p.includeDeleted, p.pinnedFirst, p.cursor, p.limit),
        )
        return SessionPageDto(page.items.map(DualChannelStreamPump::toSummaryDto), page.nextCursor, page.partial)
    }

    private suspend fun handleSessionRead(raw: JsonElement?): SessionReadResult {
        val p = decode(SessionReadParams.serializer(), raw)
        val sid = SessionId(p.sessionId)
        val snap = openOrReject(sid).snapshot()
        if (p.afterSeq == null && p.beforeSeq == null) {
            val allItems = snap.items.map { server.redactItemDto(DualChannelStreamPump.toItemDto(it)) }
            val limited = if (allItems.size > p.limit) allItems.takeLast(p.limit) else allItems
            return SessionReadResult(DualChannelStreamPump.toSummaryDto(snap.summary), snap.cursor.seq, snap.activeTurnId?.value, limited, allItems.size > limited.size)
        }
        val rec = server.config.store.getSummary(sid, includeDeleted = true)
            ?: throw RpcErrorMapper.rejected(RpcErrorMapper.CODE_SESSION_NOT_FOUND, "Session '${p.sessionId}' not found.")
        val events = server.config.store.loadEvents(rec.treeId, StreamId.forSession(sid))
        val page = SessionReadProjector.projectPage(events, p.afterSeq, p.beforeSeq, p.limit, server::redactText)
        val redactedItems = page.items.map { server.redactItemDto(it) }
        return SessionReadResult(
            summary = DualChannelStreamPump.toSummaryDto(snap.summary),
            cursorSeq = page.cursorSeq,
            activeTurnId = snap.activeTurnId?.value,
            items = redactedItems,
            hasMore = page.hasMore,
        )
    }

    private suspend fun handleSessionFork(raw: JsonElement?): SessionSummaryDto {
        val p = decode(SessionForkParams.serializer(), raw)
        val forked = server.runtime.forkSession(
            SessionId(p.sessionId), p.atTurnId?.let(::TurnId),
            SessionOptions(title = server.redactMetadataText(p.title), alias = p.alias, workspaceId = p.workspaceId),
        )
        server.broadcastListChanged("forked", forked.id.value)
        return DualChannelStreamPump.toSummaryDto(forked.snapshot().summary)
    }

    private suspend fun handleSessionDelete(raw: JsonElement?): SessionDeleteResult {
        val p = decode(SessionDeleteParams.serializer(), raw)
        val deleted = server.deleteSessionSerialized(SessionId(p.sessionId))
        if (deleted) server.broadcastListChanged("deleted", p.sessionId)
        return SessionDeleteResult(p.sessionId, deleted)
    }

    private suspend fun handleUpdateMetadata(raw: JsonElement?): SessionSummaryDto {
        val p = decode(SessionUpdateMetadataParams.serializer(), raw)
        val sid = SessionId(p.sessionId)
        val record = server.config.store.getSummary(sid)
            ?: throw RpcErrorMapper.rejected(RpcErrorMapper.CODE_SESSION_NOT_FOUND, "Session '${p.sessionId}' not found.")
        val now = server.config.nowMillis()
        val cleanTitle = server.redactMetadataText(p.title)
        val patch = SummaryPatch(sid, p.alias, p.workspaceId, cleanTitle, p.titleIsUserSet, p.clearTitle, p.pinned, now)
        val opId = server.nextMetadataOperationId(p.sessionId)
        val digest = hashMetadataPatch(p.sessionId, cleanTitle, p.titleIsUserSet, p.clearTitle, p.alias, p.workspaceId, p.pinned)
        val res = server.leaseAwareStore.commitSummaryPatch(record.treeId, server.config.serverName) { epoch ->
            SessionChange(opId, digest, WriteAuthority.TreeOwner(record.treeId, epoch), DurabilityMode.BARRIER_SYNC, summaryPatch = patch, committedAtEpochMillis = now)
        }
        if (res !is CommitResult.Committed && res !is CommitResult.Duplicate) {
            throw RpcErrorMapper.rejected(RpcErrorMapper.CODE_CONFLICT, "Failed to update metadata: $res")
        }
        val updated = openOrReject(sid).snapshot().summary
        server.broadcastListChanged("updated", p.sessionId)
        return DualChannelStreamPump.toSummaryDto(updated)
    }

    private suspend fun handleSubscribe(conn: ServerConnectionSession, raw: JsonElement?): SessionSubscribeResult {
        val p = decode(SessionSubscribeParams.serializer(), raw)
        val sid = SessionId(p.sessionId)
        val session = openOrReject(sid)
        val snap = session.snapshot()
        if (p.focus) conn.setFocus(sid)
        streamPump.subscribe(conn, session, p.afterSeq)
        server.config.store.getSummary(sid)?.treeId?.let { server.swarmHost.ensureTreeAttached(it) }
        return SessionSubscribeResult(sid.value, snap.cursor.seq, snap.activeTurnId?.value)
    }

    private suspend fun handleUnsubscribe(conn: ServerConnectionSession, raw: JsonElement?): Empty {
        streamPump.unsubscribe(conn, SessionId(decode(SessionUnsubscribeParams.serializer(), raw).sessionId))
        return Empty
    }

    private suspend fun handleExportMetrics(raw: JsonElement?): SessionExportMetricsResult {
        val p = decode(SessionExportMetricsParams.serializer(), raw)
        val sid = SessionId(p.sessionId)
        val record = server.config.store.getSummary(sid, includeDeleted = true)
            ?: throw RpcErrorMapper.rejected(RpcErrorMapper.CODE_SESSION_NOT_FOUND, "Session '${p.sessionId}' not found.")
        return SessionExportMetricsResult(p.sessionId, "metrics-export.v1", server.exportMetricsJson(record.treeId, sid))
    }

    private suspend fun handleTurnStart(conn: ServerConnectionSession, ceiling: ConnectionCeiling, raw: JsonElement?): TurnStartResult {
        val p = decode(TurnStartParams.serializer(), raw)
        conn.requireEndpointUnchanged(server.currentConfig().canonicalEndpoint, ClientRequests.TURN_START.name)
        val sid = SessionId(p.sessionId)
        val session = openOrReject(sid)
        val turnPolicy = TurnPermissionPolicy(p.approvalMode?.let(TurnEnvironmentFactory::toApprovalPolicy), p.interactive ?: ceiling.interactive)
        val admitted = server.startTurnWithEnvironment(
            session, TurnInput.text(p.inputText), ceiling, turnPolicy,
            p.maxRounds, p.deadlineMillis, p.requestId, p.maxToolCallsPerTurn, p.reasoningEffort,
        )
        streamPump.attachTurn(sid, admitted.handle, admitted.preStartHeadSeq, server::findFreshTerminalSeq)
        return TurnStartResult(p.sessionId, admitted.handle.id.value, admitted.env.configRevision)
    }

    private suspend fun handleTurnSteer(conn: ServerConnectionSession, raw: JsonElement?): TurnSteerResult {
        val p = decode(TurnSteerParams.serializer(), raw)
        conn.requireEndpointUnchanged(server.currentConfig().canonicalEndpoint, ClientRequests.TURN_STEER.name)
        val sid = SessionId(p.sessionId)
        val handle = streamPump.activeTurn(sid, p.turnId?.let(::TurnId))
            ?: return TurnSteerResult(p.sessionId, p.turnId, SteerOutcome.NOT_RUNNING, 0L)
        val steer = handle.steer(TurnInput.text(p.text), SessionSteerOptions(p.requestId, p.answering, p.shown))
        val outcome = when (steer) {
            SteerResult.ACCEPTED -> SteerOutcome.ACCEPTED
            SteerResult.NOT_RUNNING -> SteerOutcome.NOT_RUNNING
            else -> SteerOutcome.REJECTED
        }
        return TurnSteerResult(p.sessionId, handle.id.value, outcome, openOrReject(sid).snapshot().cursor.seq)
    }

    private suspend fun handleTurnInterrupt(raw: JsonElement?): TurnInterruptResult {
        val p = decode(TurnInterruptParams.serializer(), raw)
        val handle = streamPump.activeTurn(SessionId(p.sessionId), p.turnId?.let(::TurnId))
            ?: return TurnInterruptResult(p.sessionId, false)
        handle.interrupt()
        return TurnInterruptResult(p.sessionId, true)
    }

    private suspend fun handleApprovalRespond(conn: ServerConnectionSession, ceiling: ConnectionCeiling, raw: JsonElement?): ApprovalRespondResult {
        val p = decode(ApprovalRespondParams.serializer(), raw)
        if (!ceiling.interactive) throw RpcErrorMapper.rejected(RpcErrorMapper.CODE_INTERACTION_UNAVAILABLE, "Non-interactive connection cannot answer approvals.")
        return ApprovalRespondResult(p.sessionId, p.approvalId, streamPump.resolveApproval(SessionId(p.sessionId), p.approvalId, p.decision, conn.connectionId, p.reason))
    }

    private suspend fun handleQuestionAnswer(ceiling: ConnectionCeiling, raw: JsonElement?): QuestionAnswerResult {
        val p = decode(QuestionAnswerParams.serializer(), raw)
        if (!ceiling.interactive) throw RpcErrorMapper.rejected(RpcErrorMapper.CODE_INTERACTION_UNAVAILABLE, "Non-interactive connection cannot answer questions.")
        return QuestionAnswerResult(p.sessionId, p.questionId, server.interactionRouter.answerQuestion(SessionId(p.sessionId), p.questionId, p.answerText))
    }

    private suspend fun handleConfigMutate(ceiling: ConnectionCeiling, method: String, action: suspend () -> ServerConfigSnapshot): ConfigSnapshotDto {
        if (!ceiling.interactive) throw RpcErrorMapper.rejected(RpcErrorMapper.CODE_INTERACTION_UNAVAILABLE, "Non-interactive connection cannot mutate config via '$method'.")
        return action().toProtocolDto().also { server.refreshRegisteredSecrets(); server.broadcastConfigChanged(it) }
    }

    private suspend fun handleConfigReload(raw: JsonElement?): ConfigSnapshotDto {
        if (raw != null) decode(ConfigReloadParams.serializer(), raw)
        return server.configStore.reload().toProtocolDto().also { server.refreshRegisteredSecrets(); server.broadcastConfigChanged(it) }
    }

    private suspend fun handleFetchModels(conn: ServerConnectionSession, ceiling: ConnectionCeiling, raw: JsonElement?): ConfigFetchModelsResult {
        if (!ceiling.interactive) throw RpcErrorMapper.rejected(RpcErrorMapper.CODE_INTERACTION_UNAVAILABLE, "Non-interactive connection cannot call 'config/fetchModels'.")
        conn.requireEndpointUnchanged(server.currentConfig().canonicalEndpoint, ClientRequests.CONFIG_FETCH_MODELS.name)
        val p = if (raw == null) ConfigFetchModelsParams() else decode(ConfigFetchModelsParams.serializer(), raw)
        val (endpoint, models) = server.fetchModels(p.providerId, p.baseUrl)
        return ConfigFetchModelsResult(endpoint.canonicalUrl, models)
    }

    private suspend fun openOrReject(sessionId: SessionId) = try {
        server.runtime.openSession(sessionId)
    } catch (e: NoSuchElementException) {
        throw RpcErrorMapper.rejected(RpcErrorMapper.CODE_SESSION_NOT_FOUND, e.message ?: "Session '${sessionId.value}' not found.")
    }

    private fun hashMetadataPatch(
        sessionId: String, title: String?, titleIsUserSet: Boolean, clearTitle: Boolean,
        alias: String?, workspaceId: String?, pinned: Boolean?,
    ): String {
        var h = -3750763034362895579L
        fun mix(v: String) {
            for (b in v.encodeToByteArray()) h = (h xor (b.toLong() and 0xffL)) * 1099511628211L
            h = (h xor 0xffL) * 1099511628211L
        }
        mix(sessionId); mix(title.orEmpty()); mix(titleIsUserSet.toString()); mix(clearTitle.toString())
        mix(alias.orEmpty()); mix(workspaceId.orEmpty()); mix(pinned.toString())
        return "meta-fnv1a:${h.toULong().toString(16).padStart(16, '0')}"
    }

    private fun toApprovalMode(p: cc.noharry.agent.ApprovalPolicy): ApprovalMode = when (p) {
        cc.noharry.agent.ApprovalPolicy.DENY_ALL -> ApprovalMode.DENY_ALL
        cc.noharry.agent.ApprovalPolicy.ASK, cc.noharry.agent.ApprovalPolicy.REMEMBER -> ApprovalMode.ASK
        cc.noharry.agent.ApprovalPolicy.APPROVE_ALL -> ApprovalMode.APPROVE_ALL
    }

    private fun toProtocolSandboxMode(m: cc.noharry.agent.appserver.core.SandboxMode): ProtocolSandboxMode = when (m) {
        cc.noharry.agent.appserver.core.SandboxMode.STRICT -> ProtocolSandboxMode.STRICT
        cc.noharry.agent.appserver.core.SandboxMode.AUTO -> ProtocolSandboxMode.AUTO
        cc.noharry.agent.appserver.core.SandboxMode.OFF -> ProtocolSandboxMode.OFF
    }

    private fun <T> decode(serializer: KSerializer<T>, raw: JsonElement?): T =
        ProtocolJson.decodeFromJsonElement(serializer, raw ?: throw RpcErrorMapper.invalidParams("Missing JSON-RPC params."))

    private fun <T> encode(serializer: KSerializer<T>, value: T): JsonElement =
        ProtocolJson.encodeToJsonElement(serializer, value)
}
