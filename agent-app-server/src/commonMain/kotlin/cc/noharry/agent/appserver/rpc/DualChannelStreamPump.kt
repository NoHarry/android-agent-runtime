package cc.noharry.agent.appserver.rpc

import cc.noharry.agent.InputPart
import cc.noharry.agent.RespondResult
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.Usage
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalResolvedNotification
import cc.noharry.agent.appserver.protocol.ItemDeltaNotification
import cc.noharry.agent.appserver.protocol.ItemInvalidatedNotification
import cc.noharry.agent.appserver.protocol.ItemNotification
import cc.noharry.agent.appserver.protocol.QuestionAskedNotification
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.ServerRequests
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.SessionStatus as ProtocolSessionStatus
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.SessionSummaryUpdatedNotification
import cc.noharry.agent.appserver.protocol.SubagentEventNotification
import cc.noharry.agent.appserver.protocol.TurnCompletedNotification
import cc.noharry.agent.appserver.protocol.TurnFailedNotification
import cc.noharry.agent.appserver.protocol.TurnStartedNotification
import cc.noharry.agent.appserver.protocol.TurnStatus as ProtocolTurnStatus
import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.agent.appserver.protocol.UsageUpdatedNotification
import cc.noharry.agent.appserver.core.ServerConnectionSession
import cc.noharry.agent.appserver.plugin.HostExtensionBridge
import cc.noharry.agent.session.AgentSession
import cc.noharry.agent.session.SessionApprovalScope
import cc.noharry.agent.session.SessionCursor
import cc.noharry.agent.session.SessionEvent
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.SessionStatus
import cc.noharry.agent.session.SessionSummary
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnHandle
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.session.TurnResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Dual-channel streaming coordinator:
 * - **Channel A (Durable)**: lossless per-connection cursor replay + live durable `SessionEvent` tailing
 *   (advances cursor only after enqueue succeeds; emits `session/resyncRequired` and stops stalled collector on overflow).
 * - **Channel B (Provisional)**: bounded droppable `TurnHandle.events` (`item/delta` with real `turnId`, `item/invalidated`,
 *   `usage/updated`) + interactive-only `approval/request` routing isolated from client disconnects.
 */
internal class DualChannelStreamPump(
    private val scope: CoroutineScope,
    private val extensionBridge: HostExtensionBridge,
    private val connectionsProvider: suspend () -> List<ServerConnectionSession>,
) {
    private data class SubscriptionKey(val connectionId: String, val sessionId: SessionId)
    private data class ApprovalKey(val sessionId: SessionId, val approvalId: String)

    private val mutex = Mutex()
    private val subscriptionJobs = LinkedHashMap<SubscriptionKey, Job>()
    private val pendingApprovals = LinkedHashMap<ApprovalKey, SessionItem.Approval>()
    private val activeTurns = LinkedHashMap<SessionId, ArrayDeque<TurnHandle>>()

    /** Starts Channel A durable replay + live tail for [connection] on [session]. */
    suspend fun subscribe(connection: ServerConnectionSession, session: AgentSession, afterSeq: Long?) {
        val key = SubscriptionKey(connection.connectionId, session.id)
        connection.subscribe(session.id, SessionCursor(afterSeq ?: 0L))
        val job = scope.launch {
            try {
                session.events(afterSeq?.let(::SessionCursor)).collect { event ->
                    val ok = deliverDurableEvent(connection, event)
                    if (!ok) throw CancellationException("Durable queue overflow; resync emitted.")
                }
            } catch (_: CancellationException) {
                // Unsubscribe, disconnect, or durable overflow cancels only this collector, never active turns.
            } finally {
                withContext(NonCancellable) { mutex.withLock { if (subscriptionJobs[key]?.isCancelled == true) subscriptionJobs.remove(key) } }
            }
        }
        mutex.withLock { subscriptionJobs.put(key, job)?.cancel() }
    }

    suspend fun unsubscribe(connection: ServerConnectionSession, sessionId: SessionId) {
        val key = SubscriptionKey(connection.connectionId, sessionId)
        mutex.withLock { subscriptionJobs.remove(key)?.cancel() }
        connection.unsubscribe(sessionId)
    }

    suspend fun removeConnection(connectionId: String) {
        val toCancel = mutex.withLock {
            subscriptionJobs.keys.filter { it.connectionId == connectionId }.mapNotNull(subscriptionJobs::remove)
        }
        toCancel.forEach { it.cancel() }
    }

    /**
     * Attaches Channel B provisional streaming, approval routing, and replay-terminal delivery
     * to an admitted [TurnHandle] in strict FIFO order per session.
     */
    suspend fun attachTurn(
        sessionId: SessionId,
        handle: TurnHandle,
        preStartHeadSeq: Long = 0L,
        freshTerminalCheck: (suspend (SessionId, TurnId, Long) -> Pair<Boolean, Long>)? = null,
    ) {
        mutex.withLock {
            val queue = activeTurns.getOrPut(sessionId) { ArrayDeque() }
            if (queue.none { it === handle }) queue.addLast(handle)
        }
        scope.launch {
            var observedTerminal: TurnEvent? = null
            try {
                handle.events.collect { event ->
                    if (event is TurnEvent.TurnCompleted || event is TurnEvent.TurnFailed) {
                        observedTerminal = event
                    } else {
                        dispatchProvisional(sessionId, handle.id, event)
                    }
                }
                val result = runCatching { handle.await() }.getOrNull()
                emitReplayTerminalIfNeeded(sessionId, handle.id, preStartHeadSeq, observedTerminal, result, freshTerminalCheck)
            } catch (_: CancellationException) {
                // Server shutdown.
            } finally {
                cleanupFinishedTurn(sessionId, handle)
            }
        }
    }

    suspend fun activeTurn(sessionId: SessionId, turnId: TurnId? = null): TurnHandle? = mutex.withLock {
        val queue = activeTurns[sessionId] ?: return@withLock null
        if (turnId != null) queue.firstOrNull { it.id == turnId } else queue.firstOrNull()
    }

    suspend fun interruptAllActiveTurns() {
        val handles = mutex.withLock { activeTurns.values.flatten() }
        handles.forEach { h -> runCatching { h.interrupt() } }
        handles.forEach { h -> runCatching { h.await() } }
    }

    private suspend fun cleanupFinishedTurn(sessionId: SessionId, handle: TurnHandle) {
        withContext(NonCancellable) {
            mutex.withLock {
                activeTurns[sessionId]?.let { q ->
                    q.removeAll { it === handle }
                    if (q.isEmpty()) activeTurns.remove(sessionId)
                }
                pendingApprovals.entries
                    .filter { it.key.sessionId == sessionId && it.value.turnId == handle.id }
                    .map { it.key }
                    .forEach(pendingApprovals::remove)
            }
        }
    }

    private suspend fun emitReplayTerminalIfNeeded(
        sessionId: SessionId,
        turnId: TurnId,
        preStartHeadSeq: Long,
        observedTerminal: TurnEvent?,
        result: TurnResult?,
        freshTerminalCheck: (suspend (SessionId, TurnId, Long) -> Pair<Boolean, Long>)?,
    ) {
        val (freshPersisted, headSeq) = freshTerminalCheck?.invoke(sessionId, turnId, preStartHeadSeq) ?: return
        if (freshPersisted) return
        when (observedTerminal) {
            is TurnEvent.TurnFailed -> broadcastDurable(sessionId) { conn ->
                conn.deliverDurable(
                    ServerNotifications.TURN_FAILED,
                    TurnFailedNotification(sessionId.value, turnId.value, headSeq, observedTerminal.error.code, observedTerminal.error.message, observedTerminal.error.recoverable),
                    sessionId, headSeq,
                )
            }
            is TurnEvent.TurnCompleted -> broadcastDurable(sessionId) { conn ->
                val r = observedTerminal.result
                conn.deliverDurable(
                    ServerNotifications.TURN_COMPLETED,
                    TurnCompletedNotification(sessionId.value, r.turnId.value, headSeq, toTurnStatus(r.status), r.finalResponse, r.usage?.let(::toUsageDto)),
                    sessionId, headSeq,
                )
            }
            else -> emitTerminalFromResult(sessionId, turnId, headSeq, result)
        }
    }

    private suspend fun emitTerminalFromResult(sessionId: SessionId, turnId: TurnId, headSeq: Long, result: TurnResult?) {
        if (result == null) return
        val err = result.error
        if (result.status == TurnStatus.FAILED && err != null) {
            broadcastDurable(sessionId) { conn ->
                conn.deliverDurable(
                    ServerNotifications.TURN_FAILED,
                    TurnFailedNotification(sessionId.value, turnId.value, headSeq, err.code, err.message, err.recoverable),
                    sessionId, headSeq,
                )
            }
        } else {
            broadcastDurable(sessionId) { conn ->
                conn.deliverDurable(
                    ServerNotifications.TURN_COMPLETED,
                    TurnCompletedNotification(sessionId.value, result.turnId.value, headSeq, toTurnStatus(result.status), result.finalResponse, result.usage?.let(::toUsageDto)),
                    sessionId, headSeq,
                )
            }
        }
    }

    /** Resolves a pending [SessionItem.Approval] from an explicit `approval/respond` RPC. */
    suspend fun resolveApproval(
        sessionId: SessionId,
        approvalId: String,
        decision: ApprovalDecision,
        decidedBy: String,
        reason: String? = null,
    ): Boolean {
        val approval = mutex.withLock { pendingApprovals[ApprovalKey(sessionId, approvalId)] } ?: return false
        val result = when (decision) {
            ApprovalDecision.APPROVE_ONCE -> approval.approve(SessionApprovalScope.ONCE)
            ApprovalDecision.APPROVE_SESSION -> approval.approve(SessionApprovalScope.SESSION)
            ApprovalDecision.DENY -> approval.deny(reason)
        }
        if (result == RespondResult.ACCEPTED) {
            mutex.withLock { pendingApprovals.remove(ApprovalKey(sessionId, approvalId)) }
            broadcastDurable(sessionId) { conn ->
                conn.deliverDurable(
                    ServerNotifications.APPROVAL_RESOLVED,
                    ApprovalResolvedNotification(sessionId.value, approval.turnId.value, approvalId, decision, decidedBy),
                )
            }
            return true
        }
        return false
    }

    suspend fun shutdown() {
        val jobs = mutex.withLock {
            val copy = subscriptionJobs.values.toList()
            subscriptionJobs.clear(); pendingApprovals.clear(); activeTurns.clear()
            copy
        }
        jobs.forEach { it.cancel() }
    }

    private suspend fun deliverDurableEvent(conn: ServerConnectionSession, event: SessionEvent): Boolean = when (event) {
        is SessionEvent.Extension -> extensionBridge.emitToConnection(conn, event)
        is SessionEvent.SummaryUpdated -> conn.deliverDurable(
            ServerNotifications.SESSION_SUMMARY_UPDATED,
            SessionSummaryUpdatedNotification(event.sessionId.value, event.cursor.seq, toSummaryDto(event.summary)),
            event.sessionId, event.cursor.seq,
        )
        is SessionEvent.SubagentSpawned -> conn.deliverDurable(
            ServerNotifications.SESSION_SUBAGENT_EVENT,
            SubagentEventNotification(event.sessionId.value, event.childSessionId.value, event.cursor.seq, "spawned", label = event.label),
            event.sessionId, event.cursor.seq,
        )
        is SessionEvent.SubagentSettled -> conn.deliverDurable(
            ServerNotifications.SESSION_SUBAGENT_EVENT,
            SubagentEventNotification(event.sessionId.value, event.childSessionId.value, event.cursor.seq, "settled", status = toTurnStatus(event.status)),
            event.sessionId, event.cursor.seq,
        )
        is SessionEvent.Turn -> deliverDurableTurnEvent(conn, event.sessionId, event.cursor.seq, event.event)
    }

    private suspend fun deliverDurableTurnEvent(conn: ServerConnectionSession, sid: SessionId, seq: Long, ev: TurnEvent): Boolean = when (ev) {
        is TurnEvent.TurnStarted -> conn.deliverDurable(ServerNotifications.TURN_STARTED, TurnStartedNotification(sid.value, ev.turnId.value, seq), sid, seq)
        is TurnEvent.ItemStarted -> conn.deliverDurable(ServerNotifications.ITEM_STARTED, ItemNotification(sid.value, ev.item.turnId.value, seq, toItemDto(ev.item)), sid, seq)
        is TurnEvent.ItemCompleted -> conn.deliverDurable(ServerNotifications.ITEM_COMPLETED, ItemNotification(sid.value, ev.item.turnId.value, seq, toItemDto(ev.item)), sid, seq)
        is TurnEvent.TurnCompleted -> conn.deliverDurable(
            ServerNotifications.TURN_COMPLETED,
            TurnCompletedNotification(sid.value, ev.result.turnId.value, seq, toTurnStatus(ev.result.status), ev.result.finalResponse, ev.result.usage?.let(::toUsageDto)),
            sid, seq,
        )
        is TurnEvent.TurnFailed -> conn.deliverDurable(
            ServerNotifications.TURN_FAILED,
            TurnFailedNotification(sid.value, ev.turnId.value, seq, ev.error.code, ev.error.message, ev.error.recoverable),
            sid, seq,
        )
        else -> true
    }

    private suspend fun dispatchProvisional(sessionId: SessionId, turnId: TurnId, event: TurnEvent) {
        when (event) {
            is TurnEvent.ItemDelta -> broadcastProvisional(sessionId) { conn ->
                conn.tryNotifyProvisional(ServerNotifications.ITEM_DELTA, ItemDeltaNotification(sessionId.value, turnId.value, event.itemId.value, event.text, event.attemptId))
            }
            is TurnEvent.ItemUpdated -> broadcastProvisional(sessionId) { conn ->
                conn.tryNotifyProvisional(ServerNotifications.ITEM_UPDATED, ItemNotification(sessionId.value, event.item.turnId.value, 0L, toItemDto(event.item)))
            }
            is TurnEvent.OutputInvalidated -> broadcastProvisional(sessionId) { conn ->
                conn.tryNotifyProvisional(ServerNotifications.ITEM_INVALIDATED, ItemInvalidatedNotification(sessionId.value, event.turnId.value, event.attemptId, event.itemIds.map { it.value }, event.reason))
            }
            is TurnEvent.UsageUpdated -> broadcastProvisional(sessionId) { conn ->
                conn.tryNotifyProvisional(ServerNotifications.USAGE_UPDATED, UsageUpdatedNotification(sessionId.value, event.turnId.value, toUsageDto(event.usage)))
            }
            is TurnEvent.ItemStarted -> handleInteractiveItem(sessionId, event.item)
            else -> Unit
        }
    }

    private suspend fun handleInteractiveItem(sessionId: SessionId, item: SessionItem) {
        when (item) {
            is SessionItem.Approval -> routeApprovalToInteractiveSubscribers(sessionId, item)
            is SessionItem.Question -> broadcastDurable(sessionId) { conn ->
                conn.deliverDurable(
                    ServerNotifications.QUESTION_ASKED,
                    QuestionAskedNotification(sessionId.value, item.turnId.value, item.id.value, item.text, item.choices, item.async, item.expiresAtEpochMillis),
                )
            }
            else -> Unit
        }
    }

    private suspend fun routeApprovalToInteractiveSubscribers(sessionId: SessionId, approval: SessionItem.Approval) {
        val approvalId = approval.id.value
        val interactiveTargets = connectionsProvider().filter { it.isInteractiveSubscriber(sessionId) }
        if (interactiveTargets.isEmpty()) {
            approval.deny("INTERACTION_UNAVAILABLE: no interactive subscriber for session '${sessionId.value}'")
            broadcastDurable(sessionId) { conn ->
                conn.deliverDurable(
                    ServerNotifications.APPROVAL_RESOLVED,
                    ApprovalResolvedNotification(sessionId.value, approval.turnId.value, approvalId, ApprovalDecision.DENY, "SYSTEM"),
                )
            }
            return
        }
        mutex.withLock { pendingApprovals[ApprovalKey(sessionId, approvalId)] = approval }
        val req = ApprovalRequestParams(
            sessionId.value, approval.turnId.value, approvalId, approvalId,
            approval.tool, approval.arguments, approval.domain, approval.reason, approval.alwaysAsk, approval.expiresAtEpochMillis,
        )
        for (conn in interactiveTargets) {
            scope.launch {
                val answer = runCatching { conn.requestClient(ServerRequests.APPROVAL_REQUEST, req) }.getOrNull() ?: return@launch
                resolveApproval(sessionId, answer.approvalId, answer.decision, conn.connectionId, answer.reason)
            }
        }
    }

    private suspend fun broadcastProvisional(sessionId: SessionId, send: (ServerConnectionSession) -> Boolean) {
        for (conn in connectionsProvider()) if (conn.isSubscribed(sessionId)) send(conn)
    }

    private suspend fun broadcastDurable(sessionId: SessionId, send: suspend (ServerConnectionSession) -> Boolean) {
        for (conn in connectionsProvider()) if (conn.isSubscribed(sessionId)) send(conn)
    }

    companion object {
        fun toSummaryDto(s: SessionSummary): SessionSummaryDto = SessionSummaryDto(
            s.id.value, s.parentSessionId?.value, s.alias, s.workspaceId, s.title, s.userTitleSet, s.pinned,
            when (s.status) {
                SessionStatus.IDLE -> ProtocolSessionStatus.IDLE
                SessionStatus.RUNNING -> ProtocolSessionStatus.RUNNING
                SessionStatus.WAITING_FOR_APPROVAL -> ProtocolSessionStatus.WAITING_FOR_APPROVAL
                SessionStatus.WAITING_FOR_ANSWER -> ProtocolSessionStatus.WAITING_FOR_ANSWER
            },
            s.headSeq, s.createdAtEpochMillis, s.updatedAtEpochMillis, s.pendingChildReports,
        )

        fun toUsageDto(u: Usage): UsageDto = UsageDto(u.inputTokens, u.outputTokens, u.reasoningTokens, u.cacheReadTokens, u.cacheWriteTokens)

        fun toTurnStatus(s: TurnStatus): ProtocolTurnStatus = when (s) {
            TurnStatus.COMPLETED -> ProtocolTurnStatus.COMPLETED
            TurnStatus.WAITING_FOR_ANSWER -> ProtocolTurnStatus.WAITING_FOR_ANSWER
            TurnStatus.INTERRUPTED -> ProtocolTurnStatus.INTERRUPTED
            TurnStatus.FAILED -> ProtocolTurnStatus.FAILED
        }

        fun toItemDto(item: SessionItem): SessionItemDto = when (item) {
            is SessionItem.UserMessage -> SessionItemDto(item.id.value, item.turnId.value, if (item.steer) "user_steer" else "user_message", item.status.name, text = item.shown ?: item.input.filterIsInstance<InputPart.Text>().joinToString("\n") { it.text })
            is SessionItem.AgentMessage -> SessionItemDto(item.id.value, item.turnId.value, "agent_message", item.status.name, text = item.text)
            is SessionItem.Reasoning -> SessionItemDto(item.id.value, item.turnId.value, "reasoning", item.status.name, text = item.text)
            is SessionItem.ToolCall -> SessionItemDto(item.id.value, item.turnId.value, "tool_call", item.status.name, tool = item.tool, argumentsJson = item.arguments, output = item.output)
            is SessionItem.WebSearch -> SessionItemDto(item.id.value, item.turnId.value, "web_search", item.status.name, text = item.query)
            is SessionItem.FileChange -> SessionItemDto(item.id.value, item.turnId.value, "file_change", item.status.name, text = item.path, tool = item.tool)
            is SessionItem.Notice -> SessionItemDto(item.id.value, item.turnId.value, "notice", item.status.name, text = item.message)
            is SessionItem.Error -> SessionItemDto(item.id.value, item.turnId.value, "error", item.status.name, text = item.message, errorCode = item.code)
            is SessionItem.Approval -> SessionItemDto(item.id.value, item.turnId.value, "approval", item.status.name, text = item.reason, tool = item.tool, argumentsJson = item.arguments)
            is SessionItem.Question -> SessionItemDto(item.id.value, item.turnId.value, "question", item.status.name, text = item.text)
        }
    }
}
