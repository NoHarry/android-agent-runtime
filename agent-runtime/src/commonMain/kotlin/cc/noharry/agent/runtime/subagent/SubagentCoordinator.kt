@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.subagent

import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.runtime.session.KernelEvent
import cc.noharry.agent.runtime.session.SessionDirectory
import cc.noharry.agent.runtime.session.SessionEventCodec
import cc.noharry.agent.runtime.session.TreeCommitRequest
import cc.noharry.agent.runtime.session.TreeCoordinator
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.SubagentInfo
import cc.noharry.agent.session.TurnHandle
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.NewSessionSummary
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.SessionQuery as StoreSessionQuery
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.SummaryPatch
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WorkChange
import cc.noharry.agent.store.WorkStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Pure-KMP Ring-1 durable subagent lifecycle coordinator enforcing `BC-3` invariants,
 * persistent child session creation, depth/concurrency guardrails, and lock-free inspection.
 */
internal class SubagentCoordinator(
    private val coordinator: TreeCoordinator,
    private val directory: SessionDirectory,
    private val maxSubagentDepth: Int = RuntimeConfig.DEFAULT_MAX_SUBAGENT_DEPTH,
    private val maxConcurrentSubagents: Int = RuntimeConfig.DEFAULT_MAX_CONCURRENT_SUBAGENTS,
    private val activeTurnChildrenInTree: suspend (TreeId) -> Set<SessionId> = { emptySet() },
) {
    private val spawnMutex = Mutex()
    private val launchingByTree = hashMapOf<TreeId, Int>()
    private val runTracker = SubagentRunTracker()
    private val store get() = coordinator.store
    private val redactor get() = coordinator.redactor

    /** Atomically spawns a one-shot child session AND launches its tracked live turn execution. */
    suspend fun spawnAndLaunch(
        request: SubagentSpawnRequest,
        scope: CoroutineScope,
        startChildTurn: suspend (SessionId, TreeId, TurnInput) -> TurnHandle,
    ): SubagentRunHandle {
        val spawned = reserveAndSpawnChild(request)
        return try {
            val turnHandle = startChildTurn(spawned.childSessionId, request.treeId, TurnInput.text(request.prompt))
            runTracker.launchTracked(scope, request.treeId, request.parentSessionId, spawned, turnHandle) { req ->
                findTerminalReport(req.treeId, req.parentSessionId, req.childSessionId) ?: settleChild(req)
            }
        } finally {
            withContext(NonCancellable) {
                spawnMutex.withLock {
                    val left = (launchingByTree[request.treeId] ?: 1) - 1
                    if (left <= 0) launchingByTree.remove(request.treeId) else launchingByTree[request.treeId] = left
                }
            }
        }
    }

    /** Atomically creates a persistent child session in parent's tree without launching a one-shot turn. */
    suspend fun createPersistentChild(
        parentSessionId: SessionId,
        label: String? = null,
        options: SessionOptions = SessionOptions(),
    ): Pair<SessionId, TreeId> = spawnMutex.withLock {
        options.sessionId?.let(directory::requireUserSessionId)
        options.alias?.let(directory::requireUserAlias)
        val parentRecord = directory.resolveSummaryRecord(parentSessionId)
        enforceDepth(parentSessionId)
        val treeId = parentRecord.treeId
        coordinator.withTree(treeId) { pin ->
            val now = coordinator.nowMillis()
            val localId = "sub-${nextChildOrdinal(treeId, parentSessionId)}"
            val childId = options.sessionId ?: SessionId("${parentSessionId.value}:$localId")
            if (options.sessionId != null && store.getSummary(childId, includeDeleted = true) != null) {
                throw IllegalStateException("Session '${childId.value}' already exists.")
            }
            val title = options.title ?: label ?: localId
            val workspace = options.workspaceId ?: parentRecord.workspaceId
            val genesis = KernelEvent.SessionCreated(
                parentSessionId = parentSessionId, title = title, workspaceId = workspace, scene = options.scene,
                approvalPolicy = options.approvalPolicy, instructions = options.instructions?.let(redactor::redactModelPayload),
                model = options.model,
            )
            val childEv = SessionEventCodec.encode(StreamId.forSession(childId), genesis, recordedAtEpochMillis = now, redactor = redactor)
            val patch = SummaryPatch(
                sessionId = parentSessionId, updatedAtEpochMillis = now,
                createdSessions = listOf(
                    NewSessionSummary(
                        sessionId = childId, parentSessionId = parentSessionId, alias = options.alias,
                        workspaceId = workspace, title = title.let(redactor::redactModelPayload),
                        userTitleSet = options.title != null, createdAtEpochMillis = now,
                    ),
                ),
            )
            val req = TreeCommitRequest(
                operationId = OperationId("create-child:${childId.value}:$now"),
                durability = DurabilityMode.BARRIER_SYNC, events = listOf(childEv), summaryPatch = patch, epoch = pin.epoch,
            )
            requireCommittedRevision(coordinator.commit(treeId, req), "createPersistentChild(${childId.value})")
            childId to treeId
        }
    }

    suspend fun awaitChild(treeId: TreeId, parentSessionId: SessionId, childSessionId: SessionId): SubagentReport? {
        findTerminalReport(treeId, parentSessionId, childSessionId)?.let { return it }
        val pending = runTracker.completionFor(childSessionId) ?: return findTerminalReport(treeId, parentSessionId, childSessionId)
        return pending.await()
    }

    suspend fun cancelAndJoinActiveChild(childSessionId: SessionId) = runTracker.cancelAndJoin(childSessionId)
    suspend fun cancelAndJoinChildrenOf(parentSessionId: SessionId) = runTracker.cancelAndJoinChildrenOf(parentSessionId)
    suspend fun cancelAndJoinAll() = runTracker.cancelAndJoinAll()
    suspend fun isChildJobActive(childSessionId: SessionId): Boolean = runTracker.isActive(childSessionId)
    suspend fun activeChildIdsInTree(treeId: TreeId): Set<SessionId> = runTracker.activeChildIdsInTree(treeId)

    /** Atomically spawns a one-shot child session, links it on parent, creates its summary, and enqueues run work. */
    suspend fun spawnChild(request: SubagentSpawnRequest): SubagentSpawnResult = spawnMutex.withLock {
        spawnChildLocked(request)
    }

    private suspend fun reserveAndSpawnChild(request: SubagentSpawnRequest): SubagentSpawnResult = spawnMutex.withLock {
        val active = runTracker.activeChildIdsInTree(request.treeId) + activeTurnChildrenInTree(request.treeId)
        val inflight = launchingByTree[request.treeId] ?: 0
        if (active.size + inflight >= maxConcurrentSubagents) {
            throw IllegalStateException("Maximum concurrent subagents ($maxConcurrentSubagents) exceeded for tree '${request.treeId.value}'.")
        }
        val spawned = spawnChildLocked(request)
        launchingByTree[request.treeId] = inflight + 1
        spawned
    }

    private suspend fun spawnChildLocked(request: SubagentSpawnRequest): SubagentSpawnResult {
        enforceDepth(request.parentSessionId)
        return coordinator.withTree(request.treeId) { pin ->
            val parentRecord = directory.resolveSummaryRecord(request.parentSessionId)
            val now = coordinator.nowMillis()
            val localId = "sub-${nextChildOrdinal(request.treeId, request.parentSessionId)}"
            val childSessionId = SessionId("${request.parentSessionId.value}:$localId")
            val runDeliveryId = runDeliveryIdFor(childSessionId)
            val label = request.label ?: localId
            val workspace = request.workspaceId ?: parentRecord.workspaceId
            val parentEv = SessionEventCodec.encode(
                StreamId.forSession(request.parentSessionId),
                KernelEvent.SubagentSpawned(childSessionId, request.callId, runDeliveryId, label),
                recordedAtEpochMillis = now, redactor = redactor,
            )
            val childEv = SessionEventCodec.encode(
                StreamId.forSession(childSessionId),
                KernelEvent.SessionCreated(request.parentSessionId, label, workspace, request.scene),
                recordedAtEpochMillis = now, redactor = redactor,
            )
            val runPayload = redactor.redactJson(encodeRunWorkPayload(childSessionId, request.callId, request.prompt, label))
            val patch = SummaryPatch(
                sessionId = request.parentSessionId, updatedAtEpochMillis = now,
                createdSessions = listOf(NewSessionSummary(childSessionId, request.parentSessionId, workspaceId = workspace, title = label.let(redactor::redactModelPayload), createdAtEpochMillis = now)),
            )
            val req = TreeCommitRequest(
                operationId = request.operationId ?: OperationId("spawn:${childSessionId.value}"),
                durability = DurabilityMode.BARRIER_SYNC, events = listOf(parentEv, childEv),
                work = listOf(WorkChange.Enqueue(runDeliveryId, StreamId.forSession(childSessionId), KIND_RUN, runPayload, now)),
                summaryPatch = patch, epoch = pin.epoch,
            )
            SubagentSpawnResult(childSessionId, localId, runDeliveryId, requireCommittedRevision(coordinator.commit(request.treeId, req), "spawnChild(${childSessionId.value})"))
        }
    }

    suspend fun recordChildStall(request: SubagentStallRequest): SubagentReport = coordinator.withTree(request.treeId) { pin ->
        val now = coordinator.nowMillis()
        val reportKey = stallReportKey(request.childSessionId, request.stallIndex)
        val deliveryId = reportDeliveryId(reportKey)
        val report = SubagentReport(
            request.childSessionId, localSubagentId(request.childSessionId), reportKey, deliveryId, SubagentReportStatus.STALLED,
            redactor.redactModelPayload(request.rawOutput), redactor.redactHostView(request.summaryHint ?: request.rawOutput),
        )
        val event = SessionEventCodec.encode(
            StreamId.forSession(request.parentSessionId),
            KernelEvent.SubagentStalled(report.childSessionId, reportKey, report.modelPayload, report.hostSummary, deliveryId),
            recordedAtEpochMillis = now, redactor = redactor,
        )
        val req = TreeCommitRequest(
            operationId = request.operationId ?: OperationId("stall:$reportKey"), durability = DurabilityMode.BARRIER_SYNC, events = listOf(event),
            work = listOf(WorkChange.Enqueue(deliveryId, StreamId.forSession(request.parentSessionId), KIND_REPORT, encodeReportWorkPayload(report), now)),
            summaryPatch = SummaryPatch(sessionId = request.parentSessionId, updatedAtEpochMillis = now), epoch = pin.epoch,
        )
        requireCommittedRevision(coordinator.commit(request.treeId, req), "recordChildStall($reportKey)")
        report
    }

    suspend fun settleChild(request: SubagentSettleRequest): SubagentReport = coordinator.withTree(request.treeId) { pin ->
        val now = coordinator.nowMillis()
        val reportKey = terminalReportKey(request.childSessionId)
        val deliveryId = reportDeliveryId(reportKey)
        val report = SubagentReport(
            request.childSessionId, localSubagentId(request.childSessionId), reportKey, deliveryId, request.status,
            redactor.redactModelPayload(request.rawOutput), redactor.redactHostView(request.summaryHint ?: request.rawOutput),
            request.usage, request.errorMessage?.let(redactor::redactHostView),
        )
        val event = SessionEventCodec.encode(
            StreamId.forSession(request.parentSessionId),
            KernelEvent.SubagentSettled(report.childSessionId, reportKey, report.status.toTurnStatus(), report.modelPayload, report.hostSummary, deliveryId, report.usage, report.errorMessage),
            recordedAtEpochMillis = now, redactor = redactor,
        )
        val req = TreeCommitRequest(
            operationId = request.operationId ?: OperationId("settle:$reportKey"), durability = DurabilityMode.BARRIER_SYNC, events = listOf(event),
            work = buildSettleWorkChanges(request, report, now),
            summaryPatch = SummaryPatch(sessionId = request.parentSessionId, updatedAtEpochMillis = now), epoch = pin.epoch,
        )
        requireCommittedRevision(coordinator.commit(request.treeId, req), "settleChild($reportKey)")
        report
    }

    private suspend fun buildSettleWorkChanges(request: SubagentSettleRequest, report: SubagentReport, now: Long): List<WorkChange> {
        val runDeliveryId = runDeliveryIdFor(request.childSessionId)
        val activeRun = store.listPendingWork(request.treeId, StreamId.forSession(request.childSessionId)).firstOrNull { it.deliveryId == runDeliveryId }
        return buildList {
            if (activeRun != null) {
                add(if (request.status == SubagentReportStatus.CANCELLED) WorkChange.Cancel(runDeliveryId, report.errorMessage, now) else WorkChange.Complete(runDeliveryId, recordedAtEpochMillis = now))
            }
            add(WorkChange.Enqueue(report.deliveryId, StreamId.forSession(request.parentSessionId), KIND_REPORT, encodeReportWorkPayload(report), now))
        }
    }

    suspend fun claimPendingReports(
        treeId: TreeId,
        parentSessionId: SessionId,
        callId: String,
        turnId: TurnId,
        spanId: String,
        claimToken: String = "claim:${turnId.value}:$spanId:$callId",
    ): List<SubagentReport> = coordinator.withTree(treeId) { pin ->
        val reports = inspectPendingReports(treeId, parentSessionId)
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
        val req = TreeCommitRequest(
            operationId = OperationId("claim:${parentSessionId.value}:$claimToken:${reports.joinToString(",") { it.reportKey }}"),
            durability = DurabilityMode.BARRIER_SYNC, events = events, work = reports.map { WorkChange.Claim(it.deliveryId, claimToken, claimedBy, now) }, epoch = pin.epoch,
        )
        requireCommittedRevision(coordinator.commit(treeId, req), "claimPendingReports(${parentSessionId.value})")
        reports
    }

    suspend fun acknowledgeDelivery(
        treeId: TreeId,
        parentSessionId: SessionId,
        reportKey: String,
        callId: String,
        turnId: TurnId,
        spanId: String,
        reportTurnCreated: Boolean,
    ): Boolean {
        if (!reportTurnCreated) throw IllegalStateException("Cannot acknowledge subagent report '$reportKey' before report turn is created.")
        return coordinator.withTree(treeId) { pin ->
            val parentEvents = store.loadEvents(treeId, StreamId.forSession(parentSessionId)).map(SessionEventCodec::decode)
            val delivered = parentEvents.filterIsInstance<KernelEvent.SubagentDelivered>().lastOrNull { it.reportKey == reportKey }
            if (delivered != null) return@withTree delivered.callId == callId && delivered.turnId == turnId && delivered.spanId == spanId
            val claim = parentEvents.filterIsInstance<KernelEvent.SubagentDeliveryClaimed>().lastOrNull { it.reportKey == reportKey } ?: return@withTree false
            if (claim.callId != callId || claim.turnId != turnId || claim.spanId != spanId) return@withTree false
            val now = coordinator.nowMillis()
            val deliveryId = reportDeliveryId(reportKey)
            val event = SessionEventCodec.encode(
                StreamId.forSession(parentSessionId),
                KernelEvent.SubagentDelivered(claim.childSessionId, reportKey, callId, turnId, spanId),
                turnId = turnId, spanId = spanId, recordedAtEpochMillis = now, redactor = redactor,
            )
            val req = TreeCommitRequest(
                operationId = OperationId("deliver:$reportKey:${turnId.value}:$spanId:$callId"), durability = DurabilityMode.BARRIER_SYNC,
                events = listOf(event), work = listOf(WorkChange.Consume(deliveryId, claim.claimToken, now), WorkChange.Complete(deliveryId, claim.claimToken, now)), epoch = pin.epoch,
            )
            requireCommittedRevision(coordinator.commit(treeId, req), "acknowledgeDelivery($reportKey)")
            true
        }
    }

    suspend fun cancelChild(treeId: TreeId, parentSessionId: SessionId, childSessionId: SessionId, reason: String = "Cancelled"): SubagentReport {
        runTracker.cancelAndJoin(childSessionId)
        findTerminalReport(treeId, parentSessionId, childSessionId)?.let { return it }
        return settleChild(SubagentSettleRequest(treeId, parentSessionId, childSessionId, SubagentReportStatus.CANCELLED, reason, reason, errorMessage = reason))
    }

    suspend fun inspectPendingReports(treeId: TreeId, parentSessionId: SessionId): List<SubagentReport> =
        store.listPendingWork(treeId, StreamId.forSession(parentSessionId))
            .filter { it.kind == KIND_REPORT && (it.status == WorkStatus.PENDING || it.status == WorkStatus.CLAIMED) }
            .mapNotNull(::decodeReportWorkPayload)

    suspend fun isChildSettled(treeId: TreeId, parentSessionId: SessionId, childSessionId: SessionId): Boolean =
        findTerminalReport(treeId, parentSessionId, childSessionId) != null

    suspend fun isOneShotSpawned(treeId: TreeId, parentSessionId: SessionId, childSessionId: SessionId): Boolean =
        store.loadEvents(treeId, StreamId.forSession(parentSessionId)).map(SessionEventCodec::decode)
            .any { it is KernelEvent.SubagentSpawned && it.childSessionId == childSessionId }

    suspend fun listDirectChildren(
        treeId: TreeId,
        parentSessionId: SessionId,
        isTurnActive: suspend (SessionId) -> Boolean,
    ): List<SubagentInfo> {
        val children = store.listSessions(StoreSessionQuery(treeId = treeId, parentSessionId = parentSessionId, includeSubagents = true, limit = 1000)).items
        val parentDecoded = store.loadEvents(treeId, StreamId.forSession(parentSessionId)).map(SessionEventCodec::decode)
        val oneShotIds = parentDecoded.filterIsInstance<KernelEvent.SubagentSpawned>().mapTo(hashSetOf()) { it.childSessionId }
        val settledByChild = parentDecoded.filterIsInstance<KernelEvent.SubagentSettled>().associateBy { it.childSessionId }
        return children.map { rec ->
            val cid = rec.sessionId
            val active = isTurnActive(cid) || runTracker.isActive(cid)
            val status = settledByChild[cid]?.status ?: if (!active) lastTurnStatus(treeId, cid) else null
            SubagentInfo(
                childSessionId = cid, parentSessionId = parentSessionId, localId = localSubagentId(cid),
                label = rec.title?.let(redactor::redactHostView), active = active, status = status,
                persistent = cid !in oneShotIds, createdAtEpochMillis = rec.createdAtEpochMillis,
            )
        }
    }

    suspend fun assertCanDelete(targetSessionId: SessionId, callerSessionId: SessionId) {
        directory.assertNotAncestorOrSelf(targetId = targetSessionId, callerId = callerSessionId)
    }

    private suspend fun enforceDepth(parentSessionId: SessionId) {
        val childDepth = directory.depthOf(parentSessionId) + 1
        if (childDepth > maxSubagentDepth) {
            throw IllegalStateException("Subagent depth $childDepth exceeds maxSubagentDepth ($maxSubagentDepth).")
        }
    }

    private suspend fun lastTurnStatus(treeId: TreeId, sessionId: SessionId): TurnStatus? =
        store.loadEvents(treeId, StreamId.forSession(sessionId)).asReversed()
            .firstNotNullOfOrNull { (SessionEventCodec.decode(it) as? KernelEvent.TurnFinished)?.status }

    private suspend fun nextChildOrdinal(treeId: TreeId, parentSessionId: SessionId): Int {
        val prefix = "${parentSessionId.value}:sub-"
        val maxFromEvents = store.loadEvents(treeId, StreamId.forSession(parentSessionId))
            .map(SessionEventCodec::decode).filterIsInstance<KernelEvent.SubagentSpawned>()
            .mapNotNull { it.childSessionId.value.removePrefix(prefix).toIntOrNull() }.maxOrNull() ?: 0
        val maxFromSummaries = store.listSessions(
            StoreSessionQuery(treeId = treeId, parentSessionId = parentSessionId, includeSubagents = true, includeDeleted = true, limit = 1000),
        ).items.mapNotNull { it.sessionId.value.removePrefix(prefix).toIntOrNull() }.maxOrNull() ?: 0
        return maxOf(maxFromEvents, maxFromSummaries) + 1
    }

    private suspend fun findTerminalReport(treeId: TreeId, parentSessionId: SessionId, childSessionId: SessionId): SubagentReport? {
        val settled = store.loadEvents(treeId, StreamId.forSession(parentSessionId))
            .map(SessionEventCodec::decode).filterIsInstance<KernelEvent.SubagentSettled>()
            .lastOrNull { it.childSessionId == childSessionId } ?: return null
        val status = when (settled.status) {
            TurnStatus.COMPLETED -> SubagentReportStatus.COMPLETED
            TurnStatus.FAILED -> SubagentReportStatus.FAILED
            TurnStatus.INTERRUPTED -> SubagentReportStatus.CANCELLED
            TurnStatus.WAITING_FOR_ANSWER -> SubagentReportStatus.STALLED
        }
        return SubagentReport(
            settled.childSessionId, localSubagentId(settled.childSessionId), settled.reportKey, settled.deliveryId,
            status, settled.modelPayload, settled.hostSummary, settled.usage, settled.errorMessage,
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
