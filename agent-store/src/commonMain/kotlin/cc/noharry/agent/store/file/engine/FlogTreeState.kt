package cc.noharry.agent.store.file.engine

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.NewSessionSummary
import cc.noharry.agent.store.ObjectId
import cc.noharry.agent.store.ObjectRef
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.OperationReceipt
import cc.noharry.agent.store.SessionSummaryRecord
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.SummaryPatch
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WorkChange
import cc.noharry.agent.store.WorkItem
import cc.noharry.agent.store.WorkStatus
import cc.noharry.agent.store.file.codec.CommitPayload
import cc.noharry.agent.store.file.codec.FlogFrameHeader
import cc.noharry.agent.store.file.codec.ObjectManifestEntry
import cc.noharry.agent.store.file.codec.ObjectSliceLocator
import cc.noharry.agent.store.file.codec.TailSummaryWindow

internal data class FlogObjectKey(val streamId: StreamId, val objectId: ObjectId)
internal data class EventLocation(val frameOffset: Long, val relOffset: Int, val byteLen: Int, val treeRevision: Long)
internal data class StagedChunkEntry(val slices: List<ObjectSliceLocator>, val byteCount: Long)
internal data class WindowAccumulator(val firstSeq: Long, var lastSeq: Long, val firstCommitOffset: Long)

/** Coherent in-memory state of one `.flog` tree reconstructed by recovery or updated live on commit. */
internal class FlogTreeState(val treeId: TreeId, var rootSessionId: SessionId) {
    var treeRevision: Long = 0L
    var ownerEpoch: Long = 0L
    var lastFrameOffset: Long = -1L
    var lastCommitFrameOffset: Long = -1L
    var lastSummaryOffset: Long = -1L
    var lastValidEndOffset: Long = 0L
    var lastPublishedEndOffset: Long = 0L
    var visibleRevision: Long = 0L
    var durableRevision: Long = 0L
    var commitsSinceSummary: Int = 0
    var deleted: Boolean = false

    val streamHeads: MutableMap<StreamId, Long> = linkedMapOf()
    val eventIndex: MutableMap<StreamId, MutableList<EventLocation>> = linkedMapOf()
    val receipts: MutableMap<OperationId, OperationReceipt> = linkedMapOf()
    val publishedObjects: MutableMap<FlogObjectKey, ObjectManifestEntry> = linkedMapOf()
    val stagedObjects: MutableMap<FlogObjectKey, MutableMap<Int, StagedChunkEntry>> = linkedMapOf()
    val workItems: MutableMap<DeliveryId, WorkItem> = linkedMapOf()
    val summaries: MutableMap<SessionId, SessionSummaryRecord> = linkedMapOf()
    val windowsSinceSummary: MutableMap<StreamId, WindowAccumulator> = linkedMapOf()

    fun headSeq(streamId: StreamId): Long = streamHeads[streamId] ?: 0L
    fun pendingWorkCount(): Int = workItems.values.count { it.status in PENDING_WORK_STATUSES }
    fun snapshotTailWindows(): List<TailSummaryWindow> =
        windowsSinceSummary.entries.map { (sid, w) -> TailSummaryWindow(sid, w.firstSeq, w.lastSeq, w.firstCommitOffset) }
}

internal sealed interface EnginePlan<out T> {
    data class Ok<T>(val value: T) : EnginePlan<T>
    data class Conflict(val reason: String) : EnginePlan<Nothing>
}

internal fun applyCommitToTreeState(
    state: FlogTreeState,
    frameOffset: Long,
    header: FlogFrameHeader,
    commit: CommitPayload,
) {
    state.treeRevision = header.treeRevision
    if (header.ownerEpoch > state.ownerEpoch) state.ownerEpoch = header.ownerEpoch
    state.lastFrameOffset = frameOffset
    state.lastCommitFrameOffset = frameOffset
    state.lastValidEndOffset = frameOffset + header.frameLen.toLong()
    state.visibleRevision = header.treeRevision
    state.commitsSinceSummary += 1
    val assigned = indexCommitEvents(state, frameOffset, header.treeRevision, commit)
    val publishedRefs = commit.objectManifests.map { m ->
        state.publishedObjects[FlogObjectKey(m.streamId, m.objectId)] = m
        ObjectRef(m.objectId, m.totalLength, m.sha256Hex, m.mediaType)
    }
    commit.workChanges.forEach { ch -> applyFlogWorkChange(state.treeId, state.workItems[ch.deliveryId], ch)?.let { state.workItems[ch.deliveryId] = it } }
    applyCommitSummariesToState(state, header, commit, assigned)
    if (header.isTombstone || commit.markDeleted) applyTombstoneToState(state, commit.committedAtEpochMillis)
    if (header.treeRevision > 0L) {
        state.receipts[commit.operationId] = OperationReceipt(
            commit.operationId, commit.inputDigest, state.treeId, header.treeRevision, assigned, publishedRefs, commit.committedAtEpochMillis,
        )
    }
}

private fun indexCommitEvents(state: FlogTreeState, frameOffset: Long, rev: Long, commit: CommitPayload): Map<StreamId, Long> {
    val assigned = linkedMapOf<StreamId, Long>()
    for (e in commit.eventDirectory) {
        state.eventIndex.getOrPut(e.streamId) { mutableListOf() } += EventLocation(frameOffset, e.relOffsetInPayload, e.byteLen, rev)
        state.streamHeads[e.streamId] = e.seq
        assigned[e.streamId] = e.seq
        val win = state.windowsSinceSummary[e.streamId]
        if (win == null) state.windowsSinceSummary[e.streamId] = WindowAccumulator(e.seq, e.seq, frameOffset)
        else win.lastSeq = e.seq
    }
    return assigned
}

private fun applyCommitSummariesToState(
    state: FlogTreeState,
    header: FlogFrameHeader,
    commit: CommitPayload,
    assigned: Map<StreamId, Long>,
) {
    val explicitTs = hashSetOf<SessionId>()
    commit.summaryPatch?.let { root ->
        val patches = mutableListOf<SummaryPatch>()
        flattenPatches(root, patches)
        for (p in patches) {
            if (p.updatedAtEpochMillis != null) explicitTs += (p.sessionId ?: state.rootSessionId)
            applySingleSummaryPatchToState(state, p, header.treeRevision)
        }
    }
    val maxTsByStream = commit.events.groupBy { it.streamId }.mapValues { (_, list) -> list.maxOf { it.recordedAtEpochMillis } }
    for ((streamId, newHead) in assigned) {
        val sid = SessionId(streamId.value)
        val cur = state.summaries[sid] ?: continue
        val ts = if (sid in explicitTs) cur.updatedAtEpochMillis else maxOf(cur.updatedAtEpochMillis, maxTsByStream[streamId] ?: 0L, commit.committedAtEpochMillis)
        state.summaries[sid] = cur.copy(headSeq = newHead, treeRevision = header.treeRevision, updatedAtEpochMillis = ts)
    }
}

private fun applySingleSummaryPatchToState(state: FlogTreeState, patch: SummaryPatch, revision: Long) {
    for (c in patch.createdSessions) {
        if (state.summaries.isEmpty()) state.rootSessionId = c.sessionId
        state.summaries[c.sessionId] = newSummaryRecord(state.treeId, c, state.headSeq(StreamId.forSession(c.sessionId)), revision)
    }
    val hasMutation = patch.alias != null || patch.workspaceId != null || patch.title != null ||
        patch.clearTitle || patch.pinned != null || patch.updatedAtEpochMillis != null
    if (!hasMutation) return
    val targetId = patch.sessionId ?: state.rootSessionId
    val current = state.summaries[targetId] ?: return
    state.summaries[targetId] = mergeFlogSummaryPatch(current, patch).copy(treeRevision = revision)
}

private fun applyTombstoneToState(state: FlogTreeState, deletedAtEpochMillis: Long) {
    state.deleted = true
    state.stagedObjects.clear()
    for ((id, rec) in state.summaries.entries.toList()) {
        state.summaries[id] = rec.copy(deleted = true, treeRevision = state.treeRevision, updatedAtEpochMillis = maxOf(rec.updatedAtEpochMillis, deletedAtEpochMillis))
    }
}

internal fun planFlogWork(state: FlogTreeState, changes: List<WorkChange>): EnginePlan<Unit> {
    if (changes.isEmpty()) return EnginePlan.Ok(Unit)
    val overlay = LinkedHashMap(state.workItems)
    for (ch in changes) {
        val next = applyFlogWorkChange(state.treeId, overlay[ch.deliveryId], ch)
            ?: return EnginePlan.Conflict("Invalid work transition for delivery '${ch.deliveryId.value}'.")
        overlay[ch.deliveryId] = next
    }
    return EnginePlan.Ok(Unit)
}

internal fun applyFlogWorkChange(treeId: TreeId, current: WorkItem?, change: WorkChange): WorkItem? = when (change) {
    is WorkChange.Enqueue -> if (current != null) null else WorkItem(
        change.deliveryId, treeId, change.targetStreamId, change.kind, change.payloadJson,
        WorkStatus.PENDING, createdAtEpochMillis = change.recordedAtEpochMillis, updatedAtEpochMillis = change.recordedAtEpochMillis,
    )
    is WorkChange.Claim -> if (current == null || current.status !in PENDING_WORK_STATUSES) null else current.copy(
        status = WorkStatus.CLAIMED, claimToken = change.claimToken, claimedBy = change.claimedBy, updatedAtEpochMillis = change.recordedAtEpochMillis,
    )
    is WorkChange.Consume -> transitionFlogWork(current, PENDING_WORK_STATUSES, WorkStatus.CONSUMED, change.claimToken, change.recordedAtEpochMillis)
    is WorkChange.Complete -> transitionFlogWork(current, COMPLETABLE_WORK_STATUSES, WorkStatus.COMPLETED, change.claimToken, change.recordedAtEpochMillis)
    is WorkChange.Cancel -> if (current == null || current.status in TERMINAL_WORK_STATUSES) null
    else current.copy(status = WorkStatus.CANCELLED, updatedAtEpochMillis = change.recordedAtEpochMillis)
}

private fun transitionFlogWork(cur: WorkItem?, allowed: Set<WorkStatus>, target: WorkStatus, token: String?, ts: Long): WorkItem? {
    if (cur == null || cur.status !in allowed) return null
    if (cur.status == WorkStatus.CLAIMED && token != null && token != cur.claimToken) return null
    return cur.copy(status = target, updatedAtEpochMillis = ts)
}

internal fun planFlogSummaries(
    state: FlogTreeState,
    patch: SummaryPatch?,
    sessionExistsGlobally: (SessionId) -> Boolean,
    aliasHolderGlobally: (String) -> SessionId?,
): EnginePlan<Unit> {
    if (patch == null) return EnginePlan.Ok(Unit)
    val patches = mutableListOf<SummaryPatch>()
    flattenPatches(patch, patches)
    val working = LinkedHashMap(state.summaries)
    val removedAliases = linkedSetOf<String>()
    val addedAliases = linkedMapOf<String, SessionId>()
    for (p in patches) {
        validatePatchStep(state, p, working, removedAliases, addedAliases, sessionExistsGlobally, aliasHolderGlobally)
            ?.let { return EnginePlan.Conflict(it) }
    }
    return EnginePlan.Ok(Unit)
}

private fun validatePatchStep(
    state: FlogTreeState,
    patch: SummaryPatch,
    working: MutableMap<SessionId, SessionSummaryRecord>,
    removedAliases: MutableSet<String>,
    addedAliases: MutableMap<String, SessionId>,
    sessionExistsGlobally: (SessionId) -> Boolean,
    aliasHolderGlobally: (String) -> SessionId?,
): String? {
    for (c in patch.createdSessions) {
        if (c.sessionId in working || sessionExistsGlobally(c.sessionId)) return "Session '${c.sessionId.value}' already exists."
        val cAlias = c.alias
        if (cAlias != null) {
            if (cAlias.isBlank()) return "Alias must not be blank."
            val active = addedAliases[cAlias] ?: aliasHolderGlobally(cAlias)?.takeIf { cAlias !in removedAliases }
            if (active != null) return "Alias '$cAlias' is already active."
            addedAliases[cAlias] = c.sessionId
        }
        working[c.sessionId] = newSummaryRecord(state.treeId, c, 0L, 0L)
    }
    val hasMut = patch.alias != null || patch.workspaceId != null || patch.title != null ||
        patch.clearTitle || patch.pinned != null || patch.updatedAtEpochMillis != null
    if (!hasMut) return null
    val targetId = patch.sessionId ?: state.rootSessionId
    val existing = working[targetId] ?: return "Unknown session '${targetId.value}' in tree '${state.treeId.value}'."
    val pAlias = patch.alias
    if (pAlias != null && pAlias != existing.alias) {
        if (pAlias.isBlank()) return "Alias must not be blank."
        val active = addedAliases[pAlias] ?: aliasHolderGlobally(pAlias)?.takeIf { pAlias !in removedAliases }
        if (active != null && active != targetId) return "Alias '$pAlias' is already active."
        existing.alias?.let { removedAliases += it }
        addedAliases[pAlias] = targetId
    }
    working[targetId] = mergeFlogSummaryPatch(existing, patch)
    return null
}

private fun newSummaryRecord(treeId: TreeId, c: NewSessionSummary, headSeq: Long, rev: Long) = SessionSummaryRecord(
    c.sessionId, treeId, c.parentSessionId, c.alias, c.workspaceId, c.title,
    c.userTitleSet, c.pinned, headSeq, rev, c.createdAtEpochMillis, c.createdAtEpochMillis,
)

internal fun mergeFlogSummaryPatch(cur: SessionSummaryRecord, patch: SummaryPatch): SessionSummaryRecord {
    val (nextTitle, nextUserSet) = when {
        patch.clearTitle && (patch.titleIsUserSet || !cur.userTitleSet) -> null to false
        patch.title != null && patch.titleIsUserSet -> patch.title to true
        patch.title != null && !cur.userTitleSet -> patch.title to false
        else -> cur.title to cur.userTitleSet
    }
    return cur.copy(
        alias = patch.alias ?: cur.alias, workspaceId = patch.workspaceId ?: cur.workspaceId,
        title = nextTitle, userTitleSet = nextUserSet, pinned = patch.pinned ?: cur.pinned,
        updatedAtEpochMillis = patch.updatedAtEpochMillis ?: cur.updatedAtEpochMillis,
    )
}

internal fun flattenPatches(patch: SummaryPatch, out: MutableList<SummaryPatch>) {
    out += patch
    patch.additionalPatches.forEach { flattenPatches(it, out) }
}

internal val PENDING_WORK_STATUSES = setOf(WorkStatus.PENDING, WorkStatus.CLAIMED)
private val COMPLETABLE_WORK_STATUSES = setOf(WorkStatus.PENDING, WorkStatus.CLAIMED, WorkStatus.CONSUMED)
private val TERMINAL_WORK_STATUSES = setOf(WorkStatus.COMPLETED, WorkStatus.CANCELLED)
