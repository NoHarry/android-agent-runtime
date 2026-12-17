package cc.noharry.agent.store

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Pure-Kotlin, coroutine-safe in-memory semantic reference implementation of [SessionStore].
 * Enforces active-only leases, monotonic epoch fencing, idempotent receipts, optimistic heads, atomic commits,
 * durable work lifecycle, user title precedence, permanent deletion tombstones, stream-scoped objects, and queries.
 */
@ExperimentalAgentRuntimeApi
class MemorySessionStore : SessionStore {
    private val mutex = Mutex()
    private val trees = linkedMapOf<TreeId, MemoryTreeState>()
    private val sessionToTree = linkedMapOf<SessionId, TreeId>()
    private val activeAliases = linkedMapOf<String, SessionId>()
    private var closed = false

    override suspend fun createTree(request: CreateTreeRequest): CreateTreeResult = mutex.withLock {
        ensureOpen()
        trees[request.treeId]?.let { existing ->
            return@withLock if (existing.deleted) CreateTreeResult.Tombstoned(request.treeId)
            else CreateTreeResult.AlreadyExists(request.treeId)
        }
        if (request.rootSessionId in sessionToTree) {
            return@withLock CreateTreeResult.Conflict("Session '${request.rootSessionId.value}' already exists.")
        }
        if (request.alias != null && request.alias in activeAliases) {
            return@withLock CreateTreeResult.Conflict("Alias '${request.alias}' is already active.")
        }
        val summary = SessionSummaryRecord(
            sessionId = request.rootSessionId, treeId = request.treeId, alias = request.alias,
            workspaceId = request.workspaceId, title = request.title, userTitleSet = request.userTitleSet,
            pinned = request.pinned, createdAtEpochMillis = request.createdAtEpochMillis,
            updatedAtEpochMillis = request.createdAtEpochMillis,
        )
        trees[request.treeId] = MemoryTreeState(request.treeId, request.rootSessionId, summary)
        sessionToTree[request.rootSessionId] = request.treeId
        if (request.alias != null) activeAliases[request.alias] = request.rootSessionId
        CreateTreeResult.Created(summary)
    }

    override suspend fun acquire(treeId: TreeId, holderHint: String?): AcquireResult = mutex.withLock {
        ensureOpen()
        val tree = trees[treeId] ?: return@withLock AcquireResult.Corrupt("Unknown tree '${treeId.value}'.")
        if (tree.deleted) return@withLock AcquireResult.Deleted
        if (tree.leaseActive) return@withLock AcquireResult.Busy(tree.holderHint)
        tree.ownerEpoch += 1L
        tree.leaseActive = true
        tree.holderHint = holderHint
        AcquireResult.Acquired(MemoryTreeLease(treeId, tree.ownerEpoch))
    }

    override suspend fun loadEvents(
        treeId: TreeId,
        streamId: StreamId,
        afterSeq: Long,
        turnId: TurnId?,
        limit: Int?,
    ): List<StoredEvent> {
        require(afterSeq >= 0L) { "afterSeq must not be negative." }
        require(limit == null || limit >= 0) { "limit must not be negative." }
        return mutex.withLock {
            ensureOpen()
            val tree = trees[treeId]?.takeIf { !it.deleted } ?: return@withLock emptyList()
            val list = tree.streams[streamId] ?: return@withLock emptyList()
            if (limit == 0 || afterSeq >= list.size.toLong()) return@withLock emptyList()
            val out = mutableListOf<StoredEvent>()
            for (index in afterSeq.toInt() until list.size) {
                val event = list[index]
                if (turnId == null || event.turnId == turnId) {
                    out += event
                    if (limit != null && out.size >= limit) break
                }
            }
            out
        }
    }

    override suspend fun readEvent(treeId: TreeId, streamId: StreamId, seq: Long): StoredEvent? = mutex.withLock {
        ensureOpen()
        if (seq < 1L || seq > Int.MAX_VALUE.toLong()) return@withLock null
        val tree = trees[treeId]?.takeIf { !it.deleted } ?: return@withLock null
        tree.streams[streamId]?.getOrNull((seq - 1L).toInt())
    }

    override suspend fun listSessions(query: SessionQuery): SessionPage = mutex.withLock {
        ensureOpen()
        val cursorKey = query.cursor?.let(::decodeCursor)
        val filtered = trees.values
            .flatMap { it.summaries.values }
            .filter { matchesQuery(it, query) }
            .sortedWith(sessionComparator(query.pinnedFirst))
            .filter { cursorKey == null || compareToCursor(it, cursorKey, query.pinnedFirst) > 0 }
        val pageItems = filtered.take(query.limit)
        val nextCursor = if (filtered.size > query.limit) encodeCursor(pageItems.last()) else null
        SessionPage(items = pageItems, nextCursor = nextCursor, partial = false)
    }

    override suspend fun getSummary(sessionId: SessionId, includeDeleted: Boolean): SessionSummaryRecord? = mutex.withLock {
        ensureOpen()
        val treeId = sessionToTree[sessionId] ?: return@withLock null
        if (treeId == TreeId.HOST) return@withLock null
        trees[treeId]?.summaries?.get(sessionId)?.takeIf { includeDeleted || !it.deleted }
    }

    override suspend fun commit(treeId: TreeId, change: SessionChange): CommitResult = mutex.withLock {
        ensureOpen()
        val tree = trees[treeId] ?: return@withLock CommitResult.Conflict("Unknown tree '${treeId.value}'.")
        checkWriteAuthority(tree, change.authority)?.let { return@withLock it }
        checkIdempotency(tree, change)?.let { return@withLock it }
        checkExpectedHeads(tree, change.expectedHeads)?.let { return@withLock it }
        val objects = when (val plan = planObjects(tree, change.objects)) {
            is PlanResult.Failure -> return@withLock CommitResult.Conflict(plan.reason)
            is PlanResult.Ok -> plan.value
        }
        val work = when (val plan = planWorkChanges(tree, change.work)) {
            is PlanResult.Failure -> return@withLock CommitResult.Conflict(plan.reason)
            is PlanResult.Ok -> plan.value
        }
        val summaries = when (val plan = planSummaries(tree, change.summaryPatch, sessionToTree, activeAliases)) {
            is PlanResult.Failure -> return@withLock CommitResult.Conflict(plan.reason)
            is PlanResult.Ok -> plan.value
        }
        applyCommit(tree, change, objects, work, summaries)
    }

    override suspend fun receipt(treeId: TreeId, operationId: OperationId): OperationReceipt? = mutex.withLock {
        ensureOpen()
        trees[treeId]?.receipts?.get(operationId)
    }

    override suspend fun stageObjectChunk(
        treeId: TreeId,
        authority: WriteAuthority,
        streamId: StreamId,
        objectId: ObjectId,
        chunkIndex: Int,
        data: ByteArray,
    ): StageChunkResult = mutex.withLock {
        ensureOpen()
        if (chunkIndex < 0) return@withLock StageChunkResult.Conflict("chunkIndex must not be negative.")
        val tree = trees[treeId] ?: return@withLock StageChunkResult.Conflict("Unknown tree '${treeId.value}'.")
        checkWriteAuthority(tree, authority)?.let { return@withLock toStageResult(it) }
        val key = ObjectKey(streamId, objectId)
        if (key in tree.publishedObjects) return@withLock StageChunkResult.Conflict("Object '${objectId.value}' is already published.")
        val buffer = tree.stagedObjects.getOrPut(key) { StagedObjectBuffer() }
        val nextTotal = buffer.totalBytes() - (buffer.chunks[chunkIndex]?.size?.toLong() ?: 0L) + data.size.toLong()
        if (nextTotal > StoreLimits.MAX_OBJECT_BYTES) {
            return@withLock StageChunkResult.Conflict("Staged object exceeds ${StoreLimits.MAX_OBJECT_BYTES} bytes.")
        }
        buffer.chunks[chunkIndex] = data.copyOf()
        StageChunkResult.Staged(objectId, chunkIndex, data.size)
    }

    override suspend fun readObject(treeId: TreeId, streamId: StreamId, objectId: ObjectId): ByteArray? = mutex.withLock {
        ensureOpen()
        val tree = trees[treeId]?.takeIf { !it.deleted } ?: return@withLock null
        tree.publishedObjects[ObjectKey(streamId, objectId)]?.bytes?.copyOf()
    }

    override suspend fun listPendingWork(treeId: TreeId, targetStreamId: StreamId?): List<WorkItem> = mutex.withLock {
        ensureOpen()
        val tree = trees[treeId]?.takeIf { !it.deleted } ?: return@withLock emptyList()
        tree.workItems.values.filter { it.status in PENDING_WORK && (targetStreamId == null || it.targetStreamId == targetStreamId) }
    }

    override suspend fun deleteTree(treeId: TreeId, authority: WriteAuthority?, deletedAtEpochMillis: Long): DeleteTreeResult =
        mutex.withLock {
            ensureOpen()
            val tree = trees[treeId] ?: return@withLock DeleteTreeResult.NotFound
            checkDeleteAuthority(tree, authority)?.let { return@withLock it }
            if (!tree.deleted) tombstoneTree(tree, deletedAtEpochMillis)
            DeleteTreeResult.Deleted(treeId)
        }

    override suspend fun close() {
        mutex.withLock {
            if (closed) return
            closed = true
            trees.values.forEach { it.leaseActive = false; it.holderHint = null }
        }
    }

    private fun ensureOpen() = check(!closed) { "SessionStore is closed." }

    private fun checkWriteAuthority(tree: MemoryTreeState, authority: WriteAuthority): CommitResult? {
        if (tree.deleted) return CommitResult.Conflict("Tree '${tree.treeId.value}' is deleted.")
        return when (authority) {
            is WriteAuthority.TreeOwner -> when {
                authority.treeId != tree.treeId -> CommitResult.Conflict("TreeOwner '${authority.treeId.value}' does not match '${tree.treeId.value}'.")
                !tree.leaseActive || tree.ownerEpoch != authority.epoch -> CommitResult.StaleEpoch(tree.ownerEpoch)
                else -> null
            }
            is WriteAuthority.HostOwner -> when {
                tree.treeId != TreeId.HOST -> CommitResult.Conflict("HostOwner cannot mutate non-host tree '${tree.treeId.value}'.")
                !tree.leaseActive || tree.ownerEpoch != authority.epoch -> CommitResult.StaleEpoch(tree.ownerEpoch)
                else -> null
            }
            WriteAuthority.Ingress -> null
        }
    }

    private fun checkDeleteAuthority(tree: MemoryTreeState, authority: WriteAuthority?): DeleteTreeResult? = when (authority) {
        null, WriteAuthority.Ingress -> if (tree.leaseActive) DeleteTreeResult.Busy(tree.holderHint) else null
        is WriteAuthority.TreeOwner ->
            if (authority.treeId != tree.treeId || !tree.leaseActive || tree.ownerEpoch != authority.epoch) DeleteTreeResult.StaleEpoch(tree.ownerEpoch)
            else null
        is WriteAuthority.HostOwner ->
            if (tree.treeId != TreeId.HOST || !tree.leaseActive || tree.ownerEpoch != authority.epoch) DeleteTreeResult.StaleEpoch(tree.ownerEpoch)
            else null
    }

    private fun checkIdempotency(tree: MemoryTreeState, change: SessionChange): CommitResult? {
        val prior = tree.receipts[change.operationId] ?: return null
        return if (prior.inputDigest == change.inputDigest) CommitResult.Duplicate(prior)
        else CommitResult.Conflict("OperationId '${change.operationId.value}' already committed with different digest.")
    }

    private fun checkExpectedHeads(tree: MemoryTreeState, expectedHeads: Map<StreamId, Long>): CommitResult? {
        for ((streamId, expectedSeq) in expectedHeads) {
            val actual = tree.headSeq(streamId)
            if (actual != expectedSeq) return CommitResult.Conflict("Head mismatch for '${streamId.value}': expected $expectedSeq, actual $actual.")
        }
        return null
    }

    private fun applyCommit(
        tree: MemoryTreeState,
        change: SessionChange,
        objects: List<PreparedObject>,
        work: Map<DeliveryId, WorkItem>,
        summaries: PreparedSummaries,
    ): CommitResult.Committed {
        val revision = ++tree.treeRevision
        val assigned = appendEvents(tree, change.events, revision)
        val publishedRefs = objects.map { obj ->
            tree.publishedObjects[obj.key] = obj.published
            if (obj.clearStaged) tree.stagedObjects.remove(obj.key)
            obj.published.ref
        }
        tree.workItems.putAll(work)
        applySummaries(tree, change, revision, assigned, summaries)
        val receipt = OperationReceipt(change.operationId, change.inputDigest, tree.treeId, revision, assigned, publishedRefs, change.committedAtEpochMillis)
        tree.receipts[change.operationId] = receipt
        return CommitResult.Committed(revision, assigned, receipt)
    }

    private fun appendEvents(tree: MemoryTreeState, events: List<PendingEvent>, revision: Long): Map<StreamId, Long> {
        val assigned = linkedMapOf<StreamId, Long>()
        for (p in events) {
            val list = tree.streams.getOrPut(p.streamId) { mutableListOf() }
            val seq = list.size.toLong() + 1L
            list += StoredEvent(p.streamId, seq, revision, p.turnId, p.spanId, p.type, p.recordedAtEpochMillis, p.payloadJson)
            assigned[p.streamId] = seq
        }
        return assigned
    }

    private fun applySummaries(
        tree: MemoryTreeState,
        change: SessionChange,
        revision: Long,
        assigned: Map<StreamId, Long>,
        summaries: PreparedSummaries,
    ) {
        summaries.removedAliases.forEach(activeAliases::remove)
        summaries.addedAliases.forEach { (alias, id) -> activeAliases[alias] = id }
        summaries.newSessions.forEach { sessionToTree[it] = tree.treeId }
        val explicitTs = collectExplicitUpdated(tree.rootSessionId, change.summaryPatch)
        summaries.updated.forEach { (id, rec) -> tree.summaries[id] = rec.copy(treeRevision = revision) }
        val maxTs = change.events.groupBy { it.streamId }.mapValues { (_, list) -> list.maxOf { it.recordedAtEpochMillis } }
        for ((streamId, newHead) in assigned) {
            val id = SessionId(streamId.value)
            val current = tree.summaries[id] ?: continue
            val ts = if (id in explicitTs) current.updatedAtEpochMillis else maxOf(current.updatedAtEpochMillis, maxTs[streamId] ?: 0L, change.committedAtEpochMillis)
            tree.summaries[id] = current.copy(headSeq = newHead, treeRevision = revision, updatedAtEpochMillis = ts)
        }
    }

    private fun collectExplicitUpdated(rootId: SessionId, patch: SummaryPatch?): Set<SessionId> {
        if (patch == null) return emptySet()
        val out = hashSetOf<SessionId>()
        fun visit(p: SummaryPatch) {
            if (p.updatedAtEpochMillis != null) out += (p.sessionId ?: rootId)
            p.additionalPatches.forEach(::visit)
        }
        visit(patch)
        return out
    }

    private fun tombstoneTree(tree: MemoryTreeState, deletedAtEpochMillis: Long) {
        tree.deleted = true
        tree.leaseActive = false
        tree.holderHint = null
        tree.ownerEpoch += 1L
        tree.stagedObjects.clear()
        for ((id, summary) in tree.summaries.entries.toList()) {
            if (summary.alias != null && activeAliases[summary.alias] == id) activeAliases.remove(summary.alias)
            tree.summaries[id] = summary.copy(deleted = true, updatedAtEpochMillis = maxOf(summary.updatedAtEpochMillis, deletedAtEpochMillis))
        }
    }

    private inner class MemoryTreeLease(override val treeId: TreeId, override val epoch: Long) : TreeLease {
        override suspend fun release() {
            mutex.withLock {
                val tree = trees[treeId] ?: return
                if (tree.leaseActive && tree.ownerEpoch == epoch) { tree.leaseActive = false; tree.holderHint = null }
            }
        }
    }

    companion object { private val PENDING_WORK = setOf(WorkStatus.PENDING, WorkStatus.CLAIMED) }
}

private data class SessionCursorKey(val pinned: Boolean, val updatedAtEpochMillis: Long, val sessionId: String)

private fun toStageResult(result: CommitResult): StageChunkResult = when (result) {
    is CommitResult.StaleEpoch -> StageChunkResult.StaleEpoch(result.currentEpoch)
    is CommitResult.Conflict -> StageChunkResult.Conflict(result.reason)
    is CommitResult.Corrupt -> StageChunkResult.Corrupt(result.reason)
    else -> StageChunkResult.Conflict("Unexpected staging error.")
}

private fun matchesQuery(r: SessionSummaryRecord, q: SessionQuery): Boolean =
    r.treeId != TreeId.HOST &&
        (q.includeDeleted || !r.deleted) &&
        (q.workspaceId == null || r.workspaceId == q.workspaceId) &&
        (q.treeId == null || r.treeId == q.treeId) &&
        (q.parentSessionId == null || r.parentSessionId == q.parentSessionId) &&
        (q.alias == null || r.alias == q.alias) &&
        (q.includeSubagents || r.parentSessionId == null)

private fun sessionComparator(pinnedFirst: Boolean): Comparator<SessionSummaryRecord> = Comparator { a, b ->
    if (pinnedFirst && a.pinned != b.pinned) return@Comparator if (a.pinned) -1 else 1
    val ts = b.updatedAtEpochMillis.compareTo(a.updatedAtEpochMillis)
    if (ts != 0) ts else a.sessionId.value.compareTo(b.sessionId.value)
}

private fun compareToCursor(r: SessionSummaryRecord, c: SessionCursorKey, pinnedFirst: Boolean): Int {
    if (pinnedFirst && r.pinned != c.pinned) return if (r.pinned) -1 else 1
    val ts = c.updatedAtEpochMillis.compareTo(r.updatedAtEpochMillis)
    return if (ts != 0) ts else r.sessionId.value.compareTo(c.sessionId)
}

private fun encodeCursor(r: SessionSummaryRecord): String = "${if (r.pinned) 1 else 0}|${r.updatedAtEpochMillis}|${r.sessionId.value}"

private fun decodeCursor(cursor: String): SessionCursorKey {
    val first = cursor.indexOf('|')
    val second = if (first >= 0) cursor.indexOf('|', first + 1) else -1
    require(first > 0 && second > first + 1 && second < cursor.lastIndex) { "Invalid SessionQuery cursor." }
    val pinnedFlag = cursor.substring(0, first)
    require(pinnedFlag == "0" || pinnedFlag == "1") { "Invalid SessionQuery cursor." }
    val ts = cursor.substring(first + 1, second).toLongOrNull() ?: throw IllegalArgumentException("Invalid SessionQuery cursor.")
    val id = cursor.substring(second + 1)
    require(id.isNotBlank()) { "Invalid SessionQuery cursor." }
    return SessionCursorKey(pinned = pinnedFlag == "1", updatedAtEpochMillis = ts, sessionId = id)
}
