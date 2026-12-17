package cc.noharry.agent.store

import cc.noharry.agent.session.SessionId

internal data class ObjectKey(val streamId: StreamId, val objectId: ObjectId)

internal class StagedObjectBuffer {
    val chunks: MutableMap<Int, ByteArray> = linkedMapOf()
    fun totalBytes(): Long = chunks.values.sumOf { it.size.toLong() }

    fun assembleIfContiguous(): ByteArray? {
        if (chunks.isEmpty()) return null
        var total = 0L
        for (index in 0 until chunks.size) {
            total += chunks[index]?.size?.toLong() ?: return null
            if (total > StoreLimits.MAX_OBJECT_BYTES) return null
        }
        val out = ByteArray(total.toInt())
        var offset = 0
        for (index in 0 until chunks.size) {
            val part = chunks.getValue(index)
            part.copyInto(out, destinationOffset = offset)
            offset += part.size
        }
        return out
    }
}

internal class PublishedObject(val ref: ObjectRef, val bytes: ByteArray)

internal class MemoryTreeState(
    val treeId: TreeId,
    val rootSessionId: SessionId,
    rootSummary: SessionSummaryRecord,
) {
    var ownerEpoch: Long = 0L
    var leaseActive: Boolean = false
    var holderHint: String? = null
    var treeRevision: Long = 0L
    var deleted: Boolean = false
    val streams: MutableMap<StreamId, MutableList<StoredEvent>> = linkedMapOf()
    val receipts: MutableMap<OperationId, OperationReceipt> = linkedMapOf()
    val stagedObjects: MutableMap<ObjectKey, StagedObjectBuffer> = linkedMapOf()
    val publishedObjects: MutableMap<ObjectKey, PublishedObject> = linkedMapOf()
    val workItems: MutableMap<DeliveryId, WorkItem> = linkedMapOf()
    val summaries: MutableMap<SessionId, SessionSummaryRecord> = linkedMapOf(rootSessionId to rootSummary)

    fun headSeq(streamId: StreamId): Long = streams[streamId]?.size?.toLong() ?: 0L
}

internal data class PreparedObject(val key: ObjectKey, val published: PublishedObject, val clearStaged: Boolean)

internal data class PreparedSummaries(
    val updated: Map<SessionId, SessionSummaryRecord>,
    val newSessions: Set<SessionId>,
    val removedAliases: Set<String>,
    val addedAliases: Map<String, SessionId>,
)

internal sealed interface PlanResult<out T> {
    data class Ok<T>(val value: T) : PlanResult<T>
    data class Failure(val reason: String) : PlanResult<Nothing>
}

internal fun planObjects(tree: MemoryTreeState, objects: List<PendingObject>): PlanResult<List<PreparedObject>> {
    if (objects.isEmpty()) return PlanResult.Ok(emptyList())
    val seen = hashSetOf<ObjectKey>()
    val prepared = ArrayList<PreparedObject>(objects.size)
    for (obj in objects) {
        val key = ObjectKey(obj.streamId, obj.objectId)
        if (!seen.add(key)) return PlanResult.Failure("Duplicate object '${obj.objectId.value}' on stream '${obj.streamId.value}'.")
        if (key in tree.publishedObjects) return PlanResult.Failure("Object '${obj.objectId.value}' is already published.")
        val item = prepareSingleObject(tree, key, obj)
            ?: return PlanResult.Failure("Invalid or incomplete object '${obj.objectId.value}' on stream '${obj.streamId.value}'.")
        prepared += item
    }
    return PlanResult.Ok(prepared)
}

private fun prepareSingleObject(tree: MemoryTreeState, key: ObjectKey, obj: PendingObject): PreparedObject? {
    val bytes = when (obj) {
        is PendingObject.Inline -> obj.bytes.copyOf()
        is PendingObject.Staged -> tree.stagedObjects[key]?.assembleIfContiguous()
            ?.takeIf { it.size.toLong() == obj.totalLength } ?: return null
    }
    if (bytes.size.toLong() > StoreLimits.MAX_OBJECT_BYTES) return null
    val digest = storeSha256Hex(bytes)
    if (obj.expectedSha256 != null && obj.expectedSha256 != digest) return null
    val ref = ObjectRef(obj.objectId, bytes.size.toLong(), digest, obj.mediaType)
    return PreparedObject(key, PublishedObject(ref, bytes), clearStaged = obj is PendingObject.Staged)
}

internal fun planWorkChanges(tree: MemoryTreeState, changes: List<WorkChange>): PlanResult<Map<DeliveryId, WorkItem>> {
    if (changes.isEmpty()) return PlanResult.Ok(emptyMap())
    val overlay = LinkedHashMap(tree.workItems)
    val touched = linkedMapOf<DeliveryId, WorkItem>()
    for (change in changes) {
        val next = applyWorkChange(tree.treeId, overlay[change.deliveryId], change)
            ?: return PlanResult.Failure("Invalid work transition for delivery '${change.deliveryId.value}'.")
        overlay[change.deliveryId] = next
        touched[change.deliveryId] = next
    }
    return PlanResult.Ok(touched)
}

private fun applyWorkChange(treeId: TreeId, current: WorkItem?, change: WorkChange): WorkItem? = when (change) {
    is WorkChange.Enqueue -> if (current != null) null else WorkItem(
        change.deliveryId, treeId, change.targetStreamId, change.kind, change.payloadJson,
        WorkStatus.PENDING, createdAtEpochMillis = change.recordedAtEpochMillis, updatedAtEpochMillis = change.recordedAtEpochMillis,
    )
    is WorkChange.Claim -> if (current == null || current.status !in CLAIMABLE) null else current.copy(
        status = WorkStatus.CLAIMED, claimToken = change.claimToken, claimedBy = change.claimedBy,
        updatedAtEpochMillis = change.recordedAtEpochMillis,
    )
    is WorkChange.Consume -> transitionWork(current, CLAIMABLE, WorkStatus.CONSUMED, change.claimToken, change.recordedAtEpochMillis)
    is WorkChange.Complete -> transitionWork(current, COMPLETABLE, WorkStatus.COMPLETED, change.claimToken, change.recordedAtEpochMillis)
    is WorkChange.Cancel -> if (current == null || current.status in TERMINAL) null
    else current.copy(status = WorkStatus.CANCELLED, updatedAtEpochMillis = change.recordedAtEpochMillis)
}

private fun transitionWork(current: WorkItem?, allowed: Set<WorkStatus>, target: WorkStatus, claimToken: String?, ts: Long): WorkItem? {
    if (current == null || current.status !in allowed) return null
    if (current.status == WorkStatus.CLAIMED && claimToken != null && claimToken != current.claimToken) return null
    return current.copy(status = target, updatedAtEpochMillis = ts)
}

private class SummaryPlanState(
    val tree: MemoryTreeState,
    val sessionToTree: Map<SessionId, TreeId>,
    val working: MutableMap<SessionId, SessionSummaryRecord>,
    val aliases: MutableMap<String, SessionId>,
) {
    val newSessions = linkedSetOf<SessionId>()
    val removedAliases = linkedSetOf<String>()
    val addedAliases = linkedMapOf<String, SessionId>()
}

internal fun planSummaries(
    tree: MemoryTreeState,
    patch: SummaryPatch?,
    sessionToTree: Map<SessionId, TreeId>,
    activeAliases: Map<String, SessionId>,
): PlanResult<PreparedSummaries> {
    if (patch == null) return PlanResult.Ok(PreparedSummaries(emptyMap(), emptySet(), emptySet(), emptyMap()))
    val patches = mutableListOf<SummaryPatch>()
    flattenSummaryPatches(patch, patches)
    val state = SummaryPlanState(tree, sessionToTree, LinkedHashMap(tree.summaries), LinkedHashMap(activeAliases))
    for (p in patches) applyPatchToPlan(state, p)?.let { return PlanResult.Failure(it) }
    val changed = state.working.filter { (id, rec) -> tree.summaries[id] != rec }
    return PlanResult.Ok(PreparedSummaries(changed, state.newSessions, state.removedAliases, state.addedAliases))
}

private fun flattenSummaryPatches(patch: SummaryPatch, out: MutableList<SummaryPatch>) {
    out += patch
    patch.additionalPatches.forEach { flattenSummaryPatches(it, out) }
}

private fun applyPatchToPlan(state: SummaryPlanState, patch: SummaryPatch): String? {
    for (created in patch.createdSessions) planCreatedSession(state, created)?.let { return it }
    val hasMutation = patch.alias != null || patch.workspaceId != null || patch.title != null ||
        patch.clearTitle || patch.pinned != null || patch.updatedAtEpochMillis != null
    if (!hasMutation) return null
    val targetId = patch.sessionId ?: state.tree.rootSessionId
    val existing = state.working[targetId] ?: return "Unknown session '${targetId.value}' in tree '${state.tree.treeId.value}'."
    validateAliasChange(state, targetId, existing.alias, patch.alias)?.let { return it }
    state.working[targetId] = mergeSummaryPatch(existing, patch)
    return null
}

private fun planCreatedSession(state: SummaryPlanState, created: NewSessionSummary): String? {
    if (created.sessionId in state.working || created.sessionId in state.sessionToTree) {
        return "Session '${created.sessionId.value}' already exists."
    }
    if (created.alias != null) {
        if (created.alias.isBlank()) return "Alias must not be blank."
        if (created.alias in state.aliases) return "Alias '${created.alias}' is already active."
        state.aliases[created.alias] = created.sessionId
        state.addedAliases[created.alias] = created.sessionId
    }
    state.working[created.sessionId] = SessionSummaryRecord(
        sessionId = created.sessionId, treeId = state.tree.treeId, parentSessionId = created.parentSessionId,
        alias = created.alias, workspaceId = created.workspaceId, title = created.title,
        userTitleSet = created.userTitleSet, pinned = created.pinned,
        createdAtEpochMillis = created.createdAtEpochMillis, updatedAtEpochMillis = created.createdAtEpochMillis,
    )
    state.newSessions += created.sessionId
    return null
}

private fun validateAliasChange(state: SummaryPlanState, sessionId: SessionId, oldAlias: String?, newAlias: String?): String? {
    if (newAlias == null || newAlias == oldAlias) return null
    if (newAlias.isBlank()) return "Alias must not be blank."
    val holder = state.aliases[newAlias]
    if (holder != null && holder != sessionId) return "Alias '$newAlias' is already active."
    if (oldAlias != null) { state.aliases.remove(oldAlias); state.removedAliases += oldAlias }
    state.aliases[newAlias] = sessionId
    state.addedAliases[newAlias] = sessionId
    return null
}

private fun mergeSummaryPatch(current: SessionSummaryRecord, patch: SummaryPatch): SessionSummaryRecord {
    val (nextTitle, nextUserTitleSet) = when {
        patch.clearTitle && (patch.titleIsUserSet || !current.userTitleSet) -> null to false
        patch.title != null && patch.titleIsUserSet -> patch.title to true
        patch.title != null && !current.userTitleSet -> patch.title to false
        else -> current.title to current.userTitleSet
    }
    return current.copy(
        alias = patch.alias ?: current.alias,
        workspaceId = patch.workspaceId ?: current.workspaceId,
        title = nextTitle,
        userTitleSet = nextUserTitleSet,
        pinned = patch.pinned ?: current.pinned,
        updatedAtEpochMillis = patch.updatedAtEpochMillis ?: current.updatedAtEpochMillis,
    )
}

private val CLAIMABLE = setOf(WorkStatus.PENDING, WorkStatus.CLAIMED)
private val COMPLETABLE = setOf(WorkStatus.PENDING, WorkStatus.CLAIMED, WorkStatus.CONSUMED)
private val TERMINAL = setOf(WorkStatus.COMPLETED, WorkStatus.CANCELLED)
