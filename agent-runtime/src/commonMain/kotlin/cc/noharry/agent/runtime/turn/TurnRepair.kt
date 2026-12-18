@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.ApprovalState
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.session.KernelEvent
import cc.noharry.agent.runtime.session.OpenApprovalState
import cc.noharry.agent.runtime.session.ProjectedSession
import cc.noharry.agent.runtime.session.RecordRedactor
import cc.noharry.agent.runtime.session.SessionEventCodec
import cc.noharry.agent.runtime.session.SessionProjector
import cc.noharry.agent.runtime.session.TreeCommitRequest
import cc.noharry.agent.runtime.session.TreeCoordinator
import cc.noharry.agent.runtime.session.TreePin
import cc.noharry.agent.runtime.subagent.SubagentCoordinator
import cc.noharry.agent.runtime.subagent.SubagentReportStatus
import cc.noharry.agent.runtime.subagent.SubagentSettleRequest
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.SummaryPatch
import cc.noharry.agent.store.TreeId

/** Summary of durable crash-takeover recovery actions performed on a session tree (`BC-2`). */
internal data class RepairReport(
    val repairedTurnId: TurnId? = null,
    val repairedCallIds: List<String> = emptyList(),
    val repairedApprovalIds: List<String> = emptyList(),
    val reconciledChildren: List<SessionId> = emptyList(),
) {
    val didRepair: Boolean
        get() = repairedTurnId != null || repairedCallIds.isNotEmpty() ||
            repairedApprovalIds.isNotEmpty() || reconciledChildren.isNotEmpty()
}

/**
 * Owner-only crash/takeover recovery enforcing `BC-2` & `BC-3`:
 * - Resolves cut approvals as `PROCESS_ENDED`.
 * - Records `TurnRepaired` so open acting tool calls project `TOOL_OUTCOME_UNKNOWN` and `callId`s stay reusable.
 * - Closes open turn spans as `INTERRUPTED` (`PROCESS_ENDED`), restoring `IDLE` with zero pending requests.
 * - Reconciles orphaned unsettled one-shot children WITHOUT cancelling live running child sessions during normal parent turns.
 */
internal object TurnRepair {
    const val REASON_PROCESS_ENDED: String = "PROCESS_ENDED"
    const val REASON_CHILD_LOG_MISSING: String = "CHILD_LOG_MISSING"

    suspend fun repairIfNeeded(
        treeId: TreeId,
        sessionId: SessionId,
        pin: TreePin,
        coordinator: TreeCoordinator,
        subagents: SubagentCoordinator? = null,
        cancelActiveChildren: Boolean = false,
        isSessionActive: suspend (SessionId) -> Boolean = { false },
    ): RepairReport {
        val record = coordinator.store.getSummary(sessionId, includeDeleted = false) ?: return RepairReport()
        val storedEvents = coordinator.store.loadEvents(treeId, StreamId.forSession(sessionId))
        val projected = SessionProjector.project(record, storedEvents, coordinator.redactor)
        val repairedTurn = repairOpenTurn(treeId, sessionId, pin, coordinator, projected)
        val reconciledChildren = if (subagents != null) {
            reconcileUnsettledChildren(
                treeId, sessionId, storedEvents.map(SessionEventCodec::decode),
                coordinator, subagents, cancelActiveChildren, isSessionActive,
            )
        } else emptyList()
        return repairedTurn.copy(reconciledChildren = reconciledChildren)
    }

    private suspend fun repairOpenTurn(
        treeId: TreeId,
        sessionId: SessionId,
        pin: TreePin,
        coordinator: TreeCoordinator,
        projected: ProjectedSession,
    ): RepairReport {
        val activeTurnId = projected.activeTurnId
        val openCalls = projected.openToolCalls.keys.toList()
        val openApprovals = projected.openApprovals.values.toList()
        if (activeTurnId == null && openCalls.isEmpty() && openApprovals.isEmpty()) return RepairReport()
        val turnId = activeTurnId ?: openCalls.firstOrNull()?.let { projected.openToolCalls[it]?.turnId }
            ?: openApprovals.first().turnId
        val spanId = projected.openSpanId ?: "repaired:${turnId.value}"
        val now = coordinator.nowMillis()
        val events = buildRepairEvents(sessionId, turnId, spanId, openCalls, openApprovals, now, coordinator.redactor)
        val req = TreeCommitRequest(
            OperationId("repair:${sessionId.value}:${turnId.value}:$spanId:${projected.cursor.seq}"),
            durability = DurabilityMode.BARRIER_SYNC, events = events,
            summaryPatch = SummaryPatch(sessionId = sessionId, updatedAtEpochMillis = now), epoch = pin.epoch,
        )
        val res = coordinator.commit(treeId, req)
        if (res !is CommitResult.Committed && res !is CommitResult.Duplicate) {
            throw IllegalStateException("TurnRepair commit failed for '${sessionId.value}': $res")
        }
        return RepairReport(turnId, openCalls, openApprovals.map { it.approvalId })
    }

    private fun buildRepairEvents(
        sessionId: SessionId,
        turnId: TurnId,
        spanId: String,
        openCalls: List<String>,
        openApprovals: List<OpenApprovalState>,
        now: Long,
        redactor: RecordRedactor,
    ): List<PendingEvent> = buildList {
        val stream = StreamId.forSession(sessionId)
        for (a in openApprovals) {
            add(
                SessionEventCodec.encode(
                    stream, KernelEvent.ApprovalDecided(a.turnId, a.approvalId, ApprovalState.DENIED, decidedBy = REASON_PROCESS_ENDED, reason = "Process ended before approval decision."),
                    a.turnId, spanId, now, redactor,
                ),
            )
        }
        add(SessionEventCodec.encode(stream, KernelEvent.TurnRepaired(turnId, spanId, REASON_PROCESS_ENDED, openCalls, openApprovals.map { it.approvalId }), turnId, spanId, now, redactor))
        add(
            SessionEventCodec.encode(
                stream,
                KernelEvent.TurnFinished(turnId, spanId, TurnStatus.INTERRUPTED, "", REASON_PROCESS_ENDED, "Turn interrupted by process termination.", true, outcome = RuntimeCompletionOutcome.BLOCKED),
                turnId, spanId, now, redactor,
            ),
        )
    }

    private suspend fun reconcileUnsettledChildren(
        treeId: TreeId,
        parentSessionId: SessionId,
        parentDecoded: List<KernelEvent>,
        coordinator: TreeCoordinator,
        subagents: SubagentCoordinator,
        cancelActiveChildren: Boolean,
        isSessionActive: suspend (SessionId) -> Boolean,
    ): List<SessionId> {
        val spawned = parentDecoded.filterIsInstance<KernelEvent.SubagentSpawned>().map { it.childSessionId }.distinct()
        if (spawned.isEmpty()) return emptyList()
        val settled = parentDecoded.filterIsInstance<KernelEvent.SubagentSettled>().mapTo(hashSetOf()) { it.childSessionId }
        val reconciled = mutableListOf<SessionId>()
        for (childId in spawned) {
            if (childId in settled) continue
            val live = subagents.isChildJobActive(childId) || isSessionActive(childId)
            if (live && !cancelActiveChildren) continue
            if (live) subagents.cancelAndJoinActiveChild(childId)
            if (subagents.isChildSettled(treeId, parentSessionId, childId)) {
                reconciled += childId
                continue
            }
            val childEvents = coordinator.store.loadEvents(treeId, StreamId.forSession(childId))
            subagents.settleChild(buildChildSettlement(treeId, parentSessionId, childId, childEvents.map(SessionEventCodec::decode)))
            reconciled += childId
        }
        return reconciled
    }

    private fun buildChildSettlement(
        treeId: TreeId,
        parentSessionId: SessionId,
        childId: SessionId,
        childEvents: List<KernelEvent>,
    ): SubagentSettleRequest {
        if (childEvents.isEmpty()) {
            return SubagentSettleRequest(treeId, parentSessionId, childId, SubagentReportStatus.CANCELLED, REASON_CHILD_LOG_MISSING, REASON_CHILD_LOG_MISSING, errorMessage = REASON_CHILD_LOG_MISSING)
        }
        val terminal = childEvents.filterIsInstance<KernelEvent.TurnFinished>().lastOrNull()
        return when (terminal?.status) {
            TurnStatus.COMPLETED -> SubagentSettleRequest(treeId, parentSessionId, childId, SubagentReportStatus.COMPLETED, terminal.finalResponse, usage = terminal.usage)
            TurnStatus.FAILED -> {
                val msg = listOfNotNull(terminal.errorCode, terminal.errorMessage).joinToString(": ").ifBlank { "FAILED" }
                SubagentSettleRequest(treeId, parentSessionId, childId, SubagentReportStatus.FAILED, msg, errorMessage = msg, usage = terminal.usage)
            }
            TurnStatus.INTERRUPTED -> {
                val msg = terminal.errorMessage ?: REASON_PROCESS_ENDED
                SubagentSettleRequest(treeId, parentSessionId, childId, SubagentReportStatus.CANCELLED, msg, errorMessage = msg, usage = terminal.usage)
            }
            else -> SubagentSettleRequest(treeId, parentSessionId, childId, SubagentReportStatus.CANCELLED, REASON_PROCESS_ENDED, REASON_PROCESS_ENDED, errorMessage = REASON_PROCESS_ENDED)
        }
    }
}
