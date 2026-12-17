@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.subagent

import cc.noharry.agent.TurnInput
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnHandle
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.NewSessionSummary
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.SummaryPatch
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WorkChange
import cc.noharry.agent.store.WorkStatus
import cc.noharry.agent.runtime.session.SessionDirectory
import cc.noharry.agent.runtime.session.SessionEventCodec
import cc.noharry.agent.runtime.session.TreeCommitRequest
import cc.noharry.agent.runtime.session.TreeCoordinator
import cc.noharry.agent.runtime.session.KernelEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Pure-KMP Ring-1 durable subagent lifecycle coordinator enforcing all `BC-3` invariants:
 * atomic spawn/settlement, monotonic non-reused child IDs, `Claim != Consume` exact coordinate ack,
 * `STALLED` vs terminal report isolation, host-vs-model redaction split, durable cancellation,
 * lock-free inspection, and ancestor-deletion guard.
 */
internal class SubagentCoordinator(
    private val coordinator: TreeCoordinator,
    private val directory: SessionDirectory,
) {
    private val spawnMutex = Mutex()
    private val runTracker = SubagentRunTracker()
    private val store get() = coordinator.store
    private val redactor get() = coordinator.redactor

    /** Atomically spawns a child session AND launches its live turn execution tracked until settlement. */
    suspend fun spawnAndLaunch(
        request: SubagentSpawnRequest,
        scope: CoroutineScope,
        startChildTurn: suspend (SessionId, TreeId, TurnInput) -> TurnHandle,
    ): SubagentRunHandle {
        val spawned = spawnChild(request)
        val turnHandle = startChildTurn(spawned.childSessionId, request.treeId, TurnInput.text(request.prompt))
        return runTracker.launchTracked(scope, request.treeId, request.parentSessionId, spawned, turnHandle) { req ->
            findTerminalReport(req.treeId, req.parentSessionId, req.childSessionId) ?: settleChild(req)
        }
    }

    /** Awaits an active child run or returns its existing durable terminal report (null if neither active nor settled). */
    suspend fun awaitChild(treeId: TreeId, parentSessionId: SessionId, childSessionId: SessionId): SubagentReport? {
        findTerminalReport(treeId, parentSessionId, childSessionId)?.let { return it }
        val pending = runTracker.completionFor(childSessionId) ?: return findTerminalReport(treeId, parentSessionId, childSessionId)
        return pending.await()
    }

    /** Cancels and joins an active in-process child run BEFORE returning (used by interrupts and [TurnRepair]). */
    suspend fun cancelAndJoinActiveChild(childSessionId: SessionId) = runTracker.cancelAndJoin(childSessionId)

    suspend fun cancelAndJoinChildrenOf(parentSessionId: SessionId) = runTracker.cancelAndJoinChildrenOf(parentSessionId)

    suspend fun cancelAndJoinAll() = runTracker.cancelAndJoinAll()

    suspend fun isChildJobActive(childSessionId: SessionId): Boolean = runTracker.isActive(childSessionId)

    /** Atomically spawns a child session, links it on parent, creates its summary, and enqueues run work. */
    suspend fun spawnChild(request: SubagentSpawnRequest): SubagentSpawnResult = spawnMutex.withLock {
        coordinator.withTree(request.treeId) { pin ->
            val parentRecord = directory.resolveSummaryRecord(request.parentSessionId)
            val now = coordinator.nowMillis()
            val nextOrdinal = nextChildOrdinal(request.treeId, request.parentSessionId)
            val localId = "sub-$nextOrdinal"
            val childSessionId = SessionId("${request.parentSessionId.value}:$localId")
            val runDeliveryId = runDeliveryIdFor(childSessionId)
            val label = request.label ?: localId
            val workspace = request.workspaceId ?: parentRecord.workspaceId
            val parentEvent = SessionEventCodec.encode(
                StreamId.forSession(request.parentSessionId),
                KernelEvent.SubagentSpawned(childSessionId, request.callId, runDeliveryId, label),
                recordedAtEpochMillis = now, redactor = redactor,
            )
            val childEvent = SessionEventCodec.encode(
                StreamId.forSession(childSessionId),
                KernelEvent.SessionCreated(request.parentSessionId, label, workspace, request.scene),
                recordedAtEpochMillis = now, redactor = redactor,
            )
            val runPayload = redactor.redactJson(encodeRunWorkPayload(childSessionId, request.callId, request.prompt, label))
            val patch = SummaryPatch(
                sessionId = request.parentSessionId, updatedAtEpochMillis = now,
                createdSessions = listOf(
                    NewSessionSummary(
                        sessionId = childSessionId, parentSessionId = request.parentSessionId,
                        workspaceId = workspace, title = label.let(redactor::redactModelPayload), createdAtEpochMillis = now,
                    ),
                ),
            )
            val req = TreeCommitRequest(
                operationId = request.operationId ?: OperationId("spawn:${childSessionId.value}"),
                durability = DurabilityMode.BARRIER_SYNC,
                events = listOf(parentEvent, childEvent),
                work = listOf(WorkChange.Enqueue(runDeliveryId, StreamId.forSession(childSessionId), KIND_RUN, runPayload, now)),
                summaryPatch = patch, epoch = pin.epoch,
            )
            val rev = requireCommittedRevision(coordinator.commit(request.treeId, req), "spawnChild(${childSessionId.value})")
            SubagentSpawnResult(childSessionId, localId, runDeliveryId, rev)
        }
    }

    /** Records a non-terminal `STALLED` report with its own isolated `reportKey` and host/model redaction split. */
    suspend fun recordChildStall(request: SubagentStallRequest): SubagentReport = coordinator.withTree(request.treeId) { pin ->
        val now = coordinator.nowMillis()
        val reportKey = stallReportKey(request.childSessionId, request.stallIndex)
        val deliveryId = reportDeliveryId(reportKey)
        val report = SubagentReport(
            childSessionId = request.childSessionId,
            localId = localSubagentId(request.childSessionId),
            reportKey = reportKey,
            deliveryId = deliveryId,
            status = SubagentReportStatus.STALLED,
            modelPayload = redactor.redactModelPayload(request.rawOutput),
            hostSummary = redactor.redactHostView(request.summaryHint ?: request.rawOutput),
        )
        val event = SessionEventCodec.encode(
            StreamId.forSession(request.parentSessionId),
            KernelEvent.SubagentStalled(report.childSessionId, reportKey, report.modelPayload, report.hostSummary, deliveryId),
            recordedAtEpochMillis = now, redactor = redactor,
        )
        val work = WorkChange.Enqueue(deliveryId, StreamId.forSession(request.parentSessionId), KIND_REPORT, encodeReportWorkPayload(report), now)
        val req = TreeCommitRequest(
            operationId = request.operationId ?: OperationId("stall:$reportKey"),
            durability = DurabilityMode.BARRIER_SYNC, events = listOf(event), work = listOf(work),
            summaryPatch = SummaryPatch(sessionId = request.parentSessionId, updatedAtEpochMillis = now), epoch = pin.epoch,
        )
        requireCommittedRevision(coordinator.commit(request.treeId, req), "recordChildStall($reportKey)")
        report
    }

    /** Atomically settles a child, completes its run work if active, and enqueues its terminal parent report. */
    suspend fun settleChild(request: SubagentSettleRequest): SubagentReport = coordinator.withTree(request.treeId) { pin ->
        val now = coordinator.nowMillis()
        val reportKey = terminalReportKey(request.childSessionId)
        val deliveryId = reportDeliveryId(reportKey)
        val report = SubagentReport(
            childSessionId = request.childSessionId, localId = localSubagentId(request.childSessionId),
            reportKey = reportKey, deliveryId = deliveryId, status = request.status,
            modelPayload = redactor.redactModelPayload(request.rawOutput),
            hostSummary = redactor.redactHostView(request.summaryHint ?: request.rawOutput),
            usage = request.usage, errorMessage = request.errorMessage?.let(redactor::redactHostView),
        )
        val workChanges = buildSettleWorkChanges(request, report, now)
        val event = SessionEventCodec.encode(
            StreamId.forSession(request.parentSessionId),
            KernelEvent.SubagentSettled(
                report.childSessionId, reportKey, report.status.toTurnStatus(),
                report.modelPayload, report.hostSummary, deliveryId, report.usage, report.errorMessage,
            ),
            recordedAtEpochMillis = now, redactor = redactor,
        )
        val req = TreeCommitRequest(
            operationId = request.operationId ?: OperationId("settle:$reportKey"),
            durability = DurabilityMode.BARRIER_SYNC, events = listOf(event), work = workChanges,
            summaryPatch = SummaryPatch(sessionId = request.parentSessionId, updatedAtEpochMillis = now), epoch = pin.epoch,
        )
        requireCommittedRevision(coordinator.commit(request.treeId, req), "settleChild($reportKey)")
        report
    }

    private suspend fun buildSettleWorkChanges(request: SubagentSettleRequest, report: SubagentReport, now: Long): List<WorkChange> {
        val runDeliveryId = runDeliveryIdFor(request.childSessionId)
        val activeRun = store.listPendingWork(request.treeId, StreamId.forSession(request.childSessionId))
            .firstOrNull { it.deliveryId == runDeliveryId }
        return buildList {
            if (activeRun != null) {
                add(
                    if (request.status == SubagentReportStatus.CANCELLED) WorkChange.Cancel(runDeliveryId, report.errorMessage, now)
                    else WorkChange.Complete(runDeliveryId, recordedAtEpochMillis = now),
                )
            }
            add(WorkChange.Enqueue(report.deliveryId, StreamId.forSession(request.parentSessionId), KIND_REPORT, encodeReportWorkPayload(report), now))
        }
    }

    /**
     * Claims all undelivered reports for `(callId, turnId, spanId)` WITHOUT consuming them (`Claim != Consume`).
     * Previously claimed-but-unconsumed reports from crashed turns are safely reclaimed.
     */
    suspend fun claimPendingReports(
        treeId: TreeId,
        parentSessionId: SessionId,
        callId: String,
        turnId: TurnId,
        spanId: String,
        claimToken: String = "claim:${turnId.value}:$spanId:$callId",
    ): List<SubagentReport> = coordinator.withTree(treeId) { pin ->
        val items = store.listPendingWork(treeId, StreamId.forSession(parentSessionId))
            .filter { it.kind == KIND_REPORT && (it.status == WorkStatus.PENDING || it.status == WorkStatus.CLAIMED) }
        val reports = items.mapNotNull(::decodeReportWorkPayload)
        if (reports.isEmpty()) return@withTree emptyList()
        val now = coordinator.nowMillis()
        val claimedBy = "${turnId.value}:$spanId:$callId"
        val events = reports.map { r ->
            SessionEventCodec.encode(
                StreamId.forSession(parentSessionId),
                KernelEvent.SubagentDeliveryClaimed(r.childSessionId, r.reportKey, callId, turnId, spanId, claimToken),
                turnId = turnId, spanId = spanId, recordedAtEpochMillis = now, redactor = redactor,
            )
        }
        val work = reports.map { r -> WorkChange.Claim(r.deliveryId, claimToken, claimedBy, now) }
        val req = TreeCommitRequest(
            operationId = OperationId("claim:${parentSessionId.value}:$claimToken:${reports.joinToString(",") { it.reportKey }}"),
            durability = DurabilityMode.BARRIER_SYNC, events = events, work = work, epoch = pin.epoch,
        )
        requireCommittedRevision(coordinator.commit(treeId, req), "claimPendingReports(${parentSessionId.value})")
        reports
    }

    /**
     * Explicitly acknowledges and consumes a claimed report AFTER its report turn is created (`BC-3`).
     * Throws [IllegalStateException] if `reportTurnCreated == false`; returns `false` on mismatched coordinates;
     * idempotently returns `true` if already delivered for the same coordinates.
     */
    suspend fun acknowledgeDelivery(
        treeId: TreeId,
        parentSessionId: SessionId,
        reportKey: String,
        callId: String,
        turnId: TurnId,
        spanId: String,
        reportTurnCreated: Boolean,
    ): Boolean {
        if (!reportTurnCreated) {
            throw IllegalStateException("Cannot acknowledge subagent report '$reportKey' before report turn is created.")
        }
        return coordinator.withTree(treeId) { pin ->
            val parentEvents = store.loadEvents(treeId, StreamId.forSession(parentSessionId)).map(SessionEventCodec::decode)
            val delivered = parentEvents.filterIsInstance<KernelEvent.SubagentDelivered>().lastOrNull { it.reportKey == reportKey }
            if (delivered != null) return@withTree delivered.callId == callId && delivered.turnId == turnId && delivered.spanId == spanId
            val claim = parentEvents.filterIsInstance<KernelEvent.SubagentDeliveryClaimed>().lastOrNull { it.reportKey == reportKey }
                ?: return@withTree false
            if (claim.callId != callId || claim.turnId != turnId || claim.spanId != spanId) return@withTree false
            val now = coordinator.nowMillis()
            val deliveryId = reportDeliveryId(reportKey)
            val event = SessionEventCodec.encode(
                StreamId.forSession(parentSessionId),
                KernelEvent.SubagentDelivered(claim.childSessionId, reportKey, callId, turnId, spanId),
                turnId = turnId, spanId = spanId, recordedAtEpochMillis = now, redactor = redactor,
            )
            val work = listOf(WorkChange.Consume(deliveryId, claim.claimToken, now), WorkChange.Complete(deliveryId, claim.claimToken, now))
            val req = TreeCommitRequest(
                operationId = OperationId("deliver:$reportKey:${turnId.value}:$spanId:$callId"),
                durability = DurabilityMode.BARRIER_SYNC, events = listOf(event), work = work, epoch = pin.epoch,
            )
            requireCommittedRevision(coordinator.commit(treeId, req), "acknowledgeDelivery($reportKey)")
            true
        }
    }

    /** Durably cancels a child subagent across restarts, joining any active child job first. */
    suspend fun cancelChild(
        treeId: TreeId,
        parentSessionId: SessionId,
        childSessionId: SessionId,
        reason: String = "Cancelled",
    ): SubagentReport {
        runTracker.cancelAndJoin(childSessionId)
        val existing = findTerminalReport(treeId, parentSessionId, childSessionId)
        if (existing != null) return existing
        return settleChild(
            SubagentSettleRequest(
                treeId = treeId, parentSessionId = parentSessionId, childSessionId = childSessionId,
                status = SubagentReportStatus.CANCELLED, rawOutput = reason, summaryHint = reason, errorMessage = reason,
            ),
        )
    }

    /** Lock-free, read-only inspection of pending/claimed undelivered reports (never acquires lease or mutates). */
    suspend fun inspectPendingReports(treeId: TreeId, parentSessionId: SessionId): List<SubagentReport> =
        store.listPendingWork(treeId, StreamId.forSession(parentSessionId))
            .filter { it.kind == KIND_REPORT && (it.status == WorkStatus.PENDING || it.status == WorkStatus.CLAIMED) }
            .mapNotNull(::decodeReportWorkPayload)

    /** Lock-free check for whether a child has durably reached a terminal settlement (`COMPLETED`/`FAILED`/`CANCELLED`). */
    suspend fun isChildSettled(treeId: TreeId, parentSessionId: SessionId, childSessionId: SessionId): Boolean =
        findTerminalReport(treeId, parentSessionId, childSessionId) != null

    /** Enforces the `BC-3` ancestor-deletion guard before any deletion requested from a running session. */
    suspend fun assertCanDelete(targetSessionId: SessionId, callerSessionId: SessionId) {
        directory.assertNotAncestorOrSelf(targetId = targetSessionId, callerId = callerSessionId)
    }

    private suspend fun nextChildOrdinal(treeId: TreeId, parentSessionId: SessionId): Int {
        val prefix = "${parentSessionId.value}:sub-"
        val maxFromEvents = store.loadEvents(treeId, StreamId.forSession(parentSessionId))
            .map(SessionEventCodec::decode)
            .filterIsInstance<KernelEvent.SubagentSpawned>()
            .mapNotNull { it.childSessionId.value.removePrefix(prefix).toIntOrNull() }
            .maxOrNull() ?: 0
        return maxFromEvents + 1
    }

    private suspend fun findTerminalReport(treeId: TreeId, parentSessionId: SessionId, childSessionId: SessionId): SubagentReport? {
        val settled = store.loadEvents(treeId, StreamId.forSession(parentSessionId))
            .map(SessionEventCodec::decode)
            .filterIsInstance<KernelEvent.SubagentSettled>()
            .lastOrNull { it.childSessionId == childSessionId } ?: return null
        val reportStatus = when (settled.status) {
            cc.noharry.agent.TurnStatus.COMPLETED -> SubagentReportStatus.COMPLETED
            cc.noharry.agent.TurnStatus.FAILED -> SubagentReportStatus.FAILED
            cc.noharry.agent.TurnStatus.INTERRUPTED -> SubagentReportStatus.CANCELLED
            cc.noharry.agent.TurnStatus.WAITING_FOR_ANSWER -> SubagentReportStatus.STALLED
        }
        return SubagentReport(
            childSessionId = settled.childSessionId, localId = localSubagentId(settled.childSessionId),
            reportKey = settled.reportKey, deliveryId = settled.deliveryId, status = reportStatus,
            modelPayload = settled.modelPayload, hostSummary = settled.hostSummary,
            usage = settled.usage, errorMessage = settled.errorMessage,
        )
    }

    private fun requireCommittedRevision(res: CommitResult, op: String): Long = when (res) {
        is CommitResult.Committed -> res.treeRevision
        is CommitResult.Duplicate -> res.receipt.treeRevision
        else -> throw IllegalStateException("Subagent commit failed for $op: $res")
    }

    companion object {
        const val KIND_RUN: String = "v2.subagent.run"
        const val KIND_REPORT: String = "v2.subagent.report"
        fun runDeliveryIdFor(childSessionId: SessionId): DeliveryId = DeliveryId("run:${childSessionId.value}")
        fun stallReportKey(childSessionId: SessionId, stallIndex: Int): String = "${childSessionId.value}:stalled:$stallIndex"
        fun terminalReportKey(childSessionId: SessionId): String = "${childSessionId.value}:terminal"
        fun reportDeliveryId(reportKey: String): DeliveryId = DeliveryId("report:$reportKey")
    }
}
