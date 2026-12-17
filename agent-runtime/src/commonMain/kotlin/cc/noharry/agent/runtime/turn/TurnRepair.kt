@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.ApprovalState
import cc.noharry.agent.TurnStatus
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
import cc.noharry.agent.runtime.session.SessionEventCodec
import cc.noharry.agent.runtime.session.SessionProjector
import cc.noharry.agent.runtime.session.TreeCommitRequest
import cc.noharry.agent.runtime.session.TreeCoordinator
import cc.noharry.agent.runtime.session.TreePin
import cc.noharry.agent.runtime.session.KernelEvent
import cc.noharry.agent.runtime.subagent.SubagentCoordinator
import cc.noharry.agent.runtime.subagent.SubagentReportStatus
import cc.noharry.agent.runtime.subagent.SubagentSettleRequest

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
 * - Reconciles unsettled spawned children from their own streams WITHOUT ever relaunching them.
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
    ): RepairReport {
        val store = coordinator.store
        val record = store.getSummary(sessionId, includeDeleted = false) ?: return RepairReport()
        val storedEvents = store.loadEvents(treeId, StreamId.forSession(sessionId))
        val projected = SessionProjector.project(record, storedEvents, coordinator.redactor)
        val repairedTurn = repairOpenTurn(treeId, sessionId, pin, coordinator, projected)
        val reconciledChildren = if (subagents != null) {
            reconcileUnsettledChildren(treeId, sessionId, storedEvents.map(SessionEventCodec::decode), coordinator, subagents)
        } else {
            emptyList()
        }
        return repairedTurn.copy(reconciledChildren = reconciledChildren)
    }

    private suspend fun repairOpenTurn(
        treeId: TreeId,
        sessionId: SessionId,
        pin: TreePin,
        coordinator: TreeCoordinator,
        projected: cc.noharry.agent.runtime.session.ProjectedSession,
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
            operationId = OperationId("repair:${sessionId.value}:${turnId.value}:$spanId:${projected.cursor.seq}"),
            durability = DurabilityMode.BARRIER_SYNC,
            events = events,
            summaryPatch = SummaryPatch(sessionId = sessionId, updatedAtEpochMillis = now),
            epoch = pin.epoch,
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
        openApprovals: List<cc.noharry.agent.runtime.session.OpenApprovalState>,
        now: Long,
        redactor: cc.noharry.agent.runtime.session.RecordRedactor,
    ): List<PendingEvent> = buildList {
        val stream = StreamId.forSession(sessionId)
        for (approval in openApprovals) {
            add(
                SessionEventCodec.encode(
                    stream,
                    KernelEvent.ApprovalDecided(
                        turnId = approval.turnId, approvalId = approval.approvalId, state = ApprovalState.DENIED,
                        decidedBy = REASON_PROCESS_ENDED, reason = "Process ended before approval decision.",
                    ),
                    turnId = approval.turnId, spanId = spanId, recordedAtEpochMillis = now, redactor = redactor,
                ),
            )
        }
        add(
            SessionEventCodec.encode(
                stream,
                KernelEvent.TurnRepaired(
                    turnId = turnId, spanId = spanId, reason = REASON_PROCESS_ENDED,
                    repairedCallIds = openCalls, repairedApprovalIds = openApprovals.map { it.approvalId },
                ),
                turnId = turnId, spanId = spanId, recordedAtEpochMillis = now, redactor = redactor,
            ),
        )
        add(
            SessionEventCodec.encode(
                stream,
                KernelEvent.TurnFinished(
                    turnId = turnId, spanId = spanId, status = TurnStatus.INTERRUPTED, finalResponse = "",
                    errorCode = REASON_PROCESS_ENDED, errorMessage = "Turn interrupted by process termination.",
                    recoverable = true, outcome = RuntimeCompletionOutcome.BLOCKED,
                ),
                turnId = turnId, spanId = spanId, recordedAtEpochMillis = now, redactor = redactor,
            ),
        )
    }

    private suspend fun reconcileUnsettledChildren(
        treeId: TreeId,
        parentSessionId: SessionId,
        parentDecoded: List<KernelEvent>,
        coordinator: TreeCoordinator,
        subagents: SubagentCoordinator,
    ): List<SessionId> {
        val spawned = parentDecoded.filterIsInstance<KernelEvent.SubagentSpawned>().map { it.childSessionId }.distinct()
        if (spawned.isEmpty()) return emptyList()
        val settled = parentDecoded.filterIsInstance<KernelEvent.SubagentSettled>().map { it.childSessionId }.toHashSet()
        val reconciled = mutableListOf<SessionId>()
        for (childId in spawned) {
            if (childId in settled) continue
            subagents.cancelAndJoinActiveChild(childId)
            if (subagents.isChildSettled(treeId, parentSessionId, childId)) {
                reconciled += childId
                continue
            }
            val childEvents = coordinator.store.loadEvents(treeId, StreamId.forSession(childId))
            val req = buildChildSettlement(treeId, parentSessionId, childId, childEvents.map(SessionEventCodec::decode))
            subagents.settleChild(req)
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
            return SubagentSettleRequest(
                treeId, parentSessionId, childId, SubagentReportStatus.CANCELLED,
                rawOutput = REASON_CHILD_LOG_MISSING, summaryHint = REASON_CHILD_LOG_MISSING, errorMessage = REASON_CHILD_LOG_MISSING,
            )
        }
        val terminal = childEvents.filterIsInstance<KernelEvent.TurnFinished>().lastOrNull()
        return when (terminal?.status) {
            TurnStatus.COMPLETED -> SubagentSettleRequest(
                treeId, parentSessionId, childId, SubagentReportStatus.COMPLETED,
                rawOutput = terminal.finalResponse, usage = terminal.usage,
            )
            TurnStatus.FAILED -> {
                val msg = listOfNotNull(terminal.errorCode, terminal.errorMessage).joinToString(": ").ifBlank { "FAILED" }
                SubagentSettleRequest(treeId, parentSessionId, childId, SubagentReportStatus.FAILED, rawOutput = msg, errorMessage = msg, usage = terminal.usage)
            }
            TurnStatus.INTERRUPTED -> SubagentSettleRequest(
                treeId, parentSessionId, childId, SubagentReportStatus.CANCELLED,
                rawOutput = terminal.errorMessage ?: REASON_PROCESS_ENDED, errorMessage = terminal.errorMessage ?: REASON_PROCESS_ENDED, usage = terminal.usage,
            )
            else -> SubagentSettleRequest(
                treeId, parentSessionId, childId, SubagentReportStatus.CANCELLED,
                rawOutput = REASON_PROCESS_ENDED, summaryHint = REASON_PROCESS_ENDED, errorMessage = REASON_PROCESS_ENDED,
            )
        }
    }
}
