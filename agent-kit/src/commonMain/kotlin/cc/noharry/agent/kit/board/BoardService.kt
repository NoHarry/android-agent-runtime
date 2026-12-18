package cc.noharry.agent.kit.board

import cc.noharry.agent.session.*
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.*
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** Submission seam routing Ring-2 [ExtensionContribution] commits through Ring-1 or [SessionStore]. */
@ExperimentalAgentRuntimeApi
fun interface ExtensionContributionSubmitter {
    suspend fun submit(treeId: TreeId, contribution: ExtensionContribution, expectedHeadSeq: Long?): CommitResult
}

/**
 * Pure-KMP Unified Board, Roster, and Mailbox built over Ring-1 [ExtensionContribution] and [SessionStore].
 * Uses an idle-evictable per-tree incremental projection cache (full replay remains the correctness oracle)
 * and unifies wakeups onto durable board events + CAS-fenced wake reservations (zero dangling work items).
 */
@OptIn(ExperimentalAtomicApi::class)
@ExperimentalAgentRuntimeApi
class BoardService(
    private val store: SessionStore,
    private val submitter: ExtensionContributionSubmitter,
    val streamId: String = BoardNamespaces.DEFAULT_STREAM,
    private val clock: () -> Long = { 0L },
    private val maxCachedTrees: Int = DEFAULT_MAX_CACHED_TREES,
) {
    private val boardStreamId = StreamId(streamId)
    private val cacheMutex = Mutex()
    private val cache = LinkedHashMap<TreeId, CachedProjection>()
    private val messageNonce = AtomicLong(0L)

    private data class CachedProjection(val snapshot: BoardSnapshot, val lastAccessMillis: Long)

    /** Returns the latest projected [BoardSnapshot] using incremental `afterSeq` loading. */
    suspend fun snapshot(treeId: TreeId): BoardSnapshot = cacheMutex.withLock {
        val now = clock()
        val cached = cache[treeId]
        val delta = store.loadEvents(treeId, boardStreamId, afterSeq = cached?.snapshot?.headSeq ?: 0L)
        val updated = if (cached == null) {
            BoardProjection.projectStoredEvents(delta)
        } else if (delta.isEmpty()) {
            cached.snapshot
        } else {
            BoardProjection.foldStoredEvents(cached.snapshot, delta)
        }
        cache.remove(treeId)
        cache[treeId] = CachedProjection(updated, now)
        while (cache.size > maxCachedTrees) {
            val eldest = cache.keys.firstOrNull() ?: break
            cache.remove(eldest)
        }
        updated
    }

    /** Full-replay correctness oracle bypassing the incremental cache. */
    suspend fun fullReplaySnapshot(treeId: TreeId): BoardSnapshot =
        BoardProjection.projectStoredEvents(store.loadEvents(treeId, boardStreamId))

    /** Evicts one tree (or all trees when [treeId] is null) from the incremental projection cache. */
    suspend fun evictCache(treeId: TreeId? = null) = cacheMutex.withLock {
        if (treeId == null) cache.clear() else cache.remove(treeId)
    }

    /** Evicts cached projections idle for at least [maxIdleMillis]. */
    suspend fun evictIdleCaches(maxIdleMillis: Long) = cacheMutex.withLock {
        val now = clock()
        val stale = cache.entries.filter { now - it.value.lastAccessMillis >= maxIdleMillis }.map { it.key }
        stale.forEach { cache.remove(it) }
    }

    suspend fun createTask(
        treeId: TreeId, taskId: String, title: String, description: String = "",
        createdBy: String, operationId: String = "board:create:$taskId",
    ): BoardMutationResult {
        val current = snapshot(treeId)
        if (taskId in current.tasks) return BoardMutationResult.Rejected("TASK_ALREADY_EXISTS", "Task '$taskId' already exists.")
        val payload = buildJsonObject {
            put("taskId", taskId); put("title", title)
            if (description.isNotEmpty()) put("description", description)
            put("createdBy", createdBy); put("createdAtEpochMillis", clock())
        }.toString()
        return commitMutation(treeId, singleEvent(operationId, BoardNamespaces.BOARD, BoardNamespaces.EVENT_TASK_CREATED, payload), current.headSeq)
    }

    /** Atomically claims an OPEN task with optimistic [expectedVersion] + storage `expectedHeadSeq` fencing. */
    suspend fun claimTask(
        treeId: TreeId, taskId: String, claimant: String, expectedVersion: Long,
        operationId: String = "board:claim:$taskId:$claimant:$expectedVersion",
    ): BoardClaimResult {
        require(claimant.isNotBlank()) { "claimant must not be blank." }
        val current = snapshot(treeId)
        precheckClaim(current, taskId, claimant, expectedVersion)?.let { return it }
        val payload = buildJsonObject {
            put("taskId", taskId); put("claimant", claimant)
            put("expectedVersion", expectedVersion); put("updatedAtEpochMillis", clock())
        }.toString()
        val contribution = singleEvent(operationId, BoardNamespaces.BOARD, BoardNamespaces.EVENT_TASK_CLAIMED, payload, expectedHeadSeq = current.headSeq)
        return when (val result = submitter.submit(treeId, contribution, current.headSeq)) {
            is CommitResult.Committed, is CommitResult.Duplicate -> verifyClaimOutcome(treeId, taskId, claimant)
            is CommitResult.Conflict -> resolveClaimConflict(treeId, taskId, claimant, expectedVersion)
            is CommitResult.StaleEpoch -> BoardClaimResult.CommitFailed("Stale tree epoch ${result.currentEpoch}.")
            CommitResult.StoreBusy -> BoardClaimResult.CommitFailed("Store is busy.")
            is CommitResult.Corrupt -> BoardClaimResult.CommitFailed("Store corrupt: ${result.reason}")
        }
    }

    suspend fun updateTask(
        treeId: TreeId, taskId: String, actor: String, expectedVersion: Long,
        status: BoardTaskStatus? = null, notes: String? = null, assignee: String? = null,
        clearAssignee: Boolean = false, operationId: String = "board:update:$taskId:$expectedVersion:${status?.name ?: "note"}",
    ): BoardMutationResult {
        val current = snapshot(treeId)
        val task = current.tasks[taskId]
            ?: return BoardMutationResult.Rejected(BoardClaimResult.CODE_TASK_NOT_FOUND, "Task '$taskId' not found.")
        if (task.version != expectedVersion) {
            return BoardMutationResult.Rejected(BoardClaimResult.CODE_TASK_VERSION_CONFLICT, "Expected v$expectedVersion, found v${task.version}.")
        }
        val payload = buildJsonObject {
            put("taskId", taskId); put("updatedBy", actor); put("expectedVersion", expectedVersion)
            status?.let { put("status", it.name) }; notes?.let { put("notes", it) }; assignee?.let { put("assignee", it) }
            if (clearAssignee) put("clearAssignee", true); put("updatedAtEpochMillis", clock())
        }.toString()
        return commitMutation(treeId, singleEvent(operationId, BoardNamespaces.BOARD, BoardNamespaces.EVENT_TASK_UPDATED, payload), current.headSeq)
    }

    /** Posts a peer mailbox message onto the durable board stream (zero dangling `mailbox_wakeup` work items). */
    suspend fun postMail(
        treeId: TreeId, mailId: String, from: String, to: String? = null, topic: String, body: String,
        targetStream: String? = null, operationId: String = "mailbox:post:$mailId",
    ): BoardMutationResult {
        val payload = buildJsonObject {
            put("mailId", mailId); put("from", from); to?.let { put("to", it) }
            targetStream?.takeIf { it.isNotBlank() }?.let { put("targetStream", it) }
            put("topic", topic); put("body", body); put("createdAtEpochMillis", clock())
        }.toString()
        return commitMutation(treeId, singleEvent(operationId, BoardNamespaces.MAILBOX, BoardNamespaces.EVENT_MAIL_POSTED, payload), expectedHeadSeq = null)
    }

    suspend fun ackMail(
        treeId: TreeId, mailId: String, actor: String, operationId: String = "mailbox:ack:$mailId:$actor",
    ): BoardMutationResult {
        if (snapshot(treeId).mail.none { it.mailId == mailId }) {
            return BoardMutationResult.Rejected("MAIL_NOT_FOUND", "Mail '$mailId' not found.")
        }
        val payload = buildJsonObject {
            put("mailId", mailId); put("ackedBy", actor); put("ackedAtEpochMillis", clock())
        }.toString()
        return commitMutation(treeId, singleEvent(operationId, BoardNamespaces.MAILBOX, BoardNamespaces.EVENT_MAIL_ACKED, payload), null)
    }

    /** Posts a durable board message, resolving `@name` and `@all` against current roster members at commit. */
    suspend fun postMessage(
        treeId: TreeId,
        fromMemberId: String,
        body: String,
        fromName: String? = null,
        directedTo: String? = null,
        messageId: String? = null,
        operationId: String? = null,
    ): BoardMutationResult {
        val snap = snapshot(treeId)
        val nonce = messageNonce.fetchAndAdd(1L) + 1L
        val effectiveMsgId = messageId?.takeIf { it.isNotBlank() }
            ?: "msg:$fromMemberId:${snap.headSeq + 1L}:${clock()}:$nonce:${body.hashCode().toUInt().toString(16)}"
        val effectiveOpId = operationId?.takeIf { it.isNotBlank() } ?: "board:msg:$effectiveMsgId"
        val senderName = fromName ?: snap.members[fromMemberId]?.name ?: fromMemberId
        val (resolvedMentions, broadcastAll) = resolveMentions(body, fromMemberId, snap)
        val resolvedDirected = directedTo?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            snap.activeMemberByName(raw)?.memberId ?: raw
        }
        val payload = buildJsonObject {
            put("messageId", effectiveMsgId); put("fromMemberId", fromMemberId); put("fromName", senderName)
            put("mentions", JsonArray(resolvedMentions.map(::JsonPrimitive)))
            put("broadcastAll", broadcastAll)
            resolvedDirected?.let { put("directedTo", it) }
            put("body", body); put("recordedAtEpochMillis", clock())
        }.toString()
        return commitMutation(treeId, singleEvent(effectiveOpId, BoardNamespaces.BOARD, BoardNamespaces.EVENT_MESSAGE_POSTED, payload), expectedHeadSeq = null)
    }

    suspend fun registerMember(
        treeId: TreeId, member: BoardMemberRecord,
        operationId: String = "board:member:reg:${member.memberId}", expectedHeadSeq: Long? = null,
    ): BoardMutationResult {
        val payload = buildJsonObject {
            put("memberId", member.memberId); put("name", member.name); put("preset", member.preset)
            put("sessionId", member.sessionId); member.workspaceId?.let { put("workspaceId", it) }
            put("state", member.state.name); member.parkedSinceSeq?.let { put("parkedSinceSeq", it) }
            put("mentionsOnly", member.mentionsOnly); put("generation", member.generation)
            member.authorizationJson?.let { put("authorizationJson", it) }
            member.policyJson?.let { put("policyJson", it) }
            put("deliveredThroughSeq", member.deliveredThroughSeq)
            member.initialPrompt?.let { put("initialPrompt", it) }
            member.turnId?.let { put("turnId", it) }; put("recordedAtEpochMillis", clock())
        }.toString()
        return commitMutation(treeId, singleEvent(operationId, BoardNamespaces.BOARD, BoardNamespaces.EVENT_MEMBER_REGISTERED, payload, expectedHeadSeq), expectedHeadSeq)
    }

    suspend fun parkMember(
        treeId: TreeId, memberId: String, generation: Long, parkedSinceSeq: Long,
        mentionsOnly: Boolean = true, turnId: String? = null,
        operationId: String = "board:member:park:$memberId:$generation", expectedHeadSeq: Long? = null,
    ): BoardMutationResult {
        val payload = buildJsonObject {
            put("memberId", memberId); put("generation", generation); put("parkedSinceSeq", parkedSinceSeq)
            put("deliveredThroughSeq", parkedSinceSeq); put("mentionsOnly", mentionsOnly)
            turnId?.let { put("turnId", it) }; put("recordedAtEpochMillis", clock())
        }.toString()
        return commitMutation(treeId, singleEvent(operationId, BoardNamespaces.BOARD, BoardNamespaces.EVENT_MEMBER_PARKED, payload, expectedHeadSeq), expectedHeadSeq)
    }

    suspend fun failMember(
        treeId: TreeId, memberId: String, generation: Long, reason: String,
        turnId: String? = null, deliveredThroughSeq: Long? = null,
        operationId: String = "board:member:fail:$memberId:$generation", expectedHeadSeq: Long? = null,
    ): BoardMutationResult {
        val payload = buildJsonObject {
            put("memberId", memberId); put("generation", generation); put("reason", reason)
            turnId?.let { put("turnId", it) }; deliveredThroughSeq?.let { put("deliveredThroughSeq", it) }
            put("recordedAtEpochMillis", clock())
        }.toString()
        return commitMutation(treeId, singleEvent(operationId, BoardNamespaces.BOARD, BoardNamespaces.EVENT_MEMBER_FAILED, payload, expectedHeadSeq), expectedHeadSeq)
    }

    suspend fun closeMember(
        treeId: TreeId,
        memberId: String,
        reason: String = "closed",
        operationId: String = "board:member:close:$memberId",
    ): BoardMutationResult {
        val payload = buildJsonObject {
            put("memberId", memberId); put("reason", reason); put("recordedAtEpochMillis", clock())
        }.toString()
        return commitMutation(treeId, singleEvent(operationId, BoardNamespaces.BOARD, BoardNamespaces.EVENT_MEMBER_CLOSED, payload), expectedHeadSeq = null)
    }

    /** Reserves a single idempotent wake for `(memberId, generation)`, CAS-fenced on [expectedHeadSeq]. */
    suspend fun reserveWake(
        treeId: TreeId, wakeId: String, memberId: String, generation: Long,
        fromSeq: Long, upToSeq: Long, messageSeqs: List<Long>, expectedHeadSeq: Long,
        operationId: String = "board:wake:reserve:$memberId:$generation",
    ): BoardMutationResult {
        val payload = buildJsonObject {
            put("wakeId", wakeId); put("memberId", memberId); put("generation", generation)
            put("fromSeq", fromSeq); put("upToSeq", upToSeq)
            put("messageSeqs", JsonArray(messageSeqs.map(::JsonPrimitive)))
            put("reservedAtEpochMillis", clock())
        }.toString()
        return commitMutation(treeId, singleEvent(operationId, BoardNamespaces.BOARD, BoardNamespaces.EVENT_WAKE_RESERVED, payload, expectedHeadSeq), expectedHeadSeq)
    }

    suspend fun completeWake(
        treeId: TreeId, wakeId: String, memberId: String, generation: Long,
        turnId: String? = null, operationId: String = "board:wake:complete:$wakeId",
    ): BoardMutationResult {
        val payload = buildJsonObject {
            put("wakeId", wakeId); put("memberId", memberId); put("generation", generation)
            turnId?.let { put("turnId", it) }; put("completedAtEpochMillis", clock())
        }.toString()
        return commitMutation(treeId, singleEvent(operationId, BoardNamespaces.BOARD, BoardNamespaces.EVENT_WAKE_COMPLETED, payload), expectedHeadSeq = null)
    }

    private suspend fun verifyClaimOutcome(treeId: TreeId, taskId: String, claimant: String): BoardClaimResult {
        val updated = snapshot(treeId)
        val task = updated.tasks[taskId] ?: return BoardClaimResult.NotFound(taskId)
        return if (task.assignee == claimant && task.status == BoardTaskStatus.IN_PROGRESS) {
            BoardClaimResult.Claimed(task, updated.headSeq)
        } else {
            BoardClaimResult.AlreadyClaimed(taskId, task.assignee, task.version)
        }
    }

    private fun resolveMentions(body: String, fromMemberId: String, snap: BoardSnapshot): Pair<List<String>, Boolean> {
        val resolved = LinkedHashSet<String>()
        var broadcastAll = false
        for (match in MENTION_PATTERN.findAll(body)) {
            val token = match.groupValues[1]
            if (token.equals("all", ignoreCase = true)) {
                broadcastAll = true
                continue
            }
            val member = snap.activeMemberByName(token)
            if (member != null && member.memberId != fromMemberId) resolved += member.memberId
        }
        return resolved.toList() to broadcastAll
    }

    private fun singleEvent(
        operationId: String, namespace: String, eventType: String, payloadJson: String, expectedHeadSeq: Long? = null,
    ): ExtensionContribution = ExtensionContribution(
        operationId = operationId, streamId = streamId,
        events = listOf(ExtensionEventRecord(namespace, eventType, payloadJson)),
        durability = ExtensionDurability.BARRIER, expectedHeadSeq = expectedHeadSeq,
    )

    private fun precheckClaim(snap: BoardSnapshot, taskId: String, claimant: String, expectedVersion: Long): BoardClaimResult? {
        val task = snap.tasks[taskId] ?: return BoardClaimResult.NotFound(taskId)
        if (task.status != BoardTaskStatus.OPEN || (task.assignee != null && task.assignee != claimant)) {
            return BoardClaimResult.AlreadyClaimed(taskId, task.assignee, task.version)
        }
        if (task.version != expectedVersion) return BoardClaimResult.VersionConflict(taskId, expectedVersion, task.version)
        return null
    }

    private suspend fun resolveClaimConflict(treeId: TreeId, taskId: String, claimant: String, expectedVersion: Long): BoardClaimResult {
        val task = snapshot(treeId).tasks[taskId] ?: return BoardClaimResult.NotFound(taskId)
        return when {
            task.status != BoardTaskStatus.OPEN || (task.assignee != null && task.assignee != claimant) ->
                BoardClaimResult.AlreadyClaimed(taskId, task.assignee, task.version)
            task.version != expectedVersion -> BoardClaimResult.VersionConflict(taskId, expectedVersion, task.version)
            else -> BoardClaimResult.CommitFailed("Concurrent board stream update; retry claim.")
        }
    }

    private suspend fun commitMutation(treeId: TreeId, contribution: ExtensionContribution, expectedHeadSeq: Long?): BoardMutationResult {
        val fenced = if (expectedHeadSeq != null && contribution.expectedHeadSeq == null) contribution.copy(expectedHeadSeq = expectedHeadSeq) else contribution
        return when (val res = submitter.submit(treeId, fenced, expectedHeadSeq ?: fenced.expectedHeadSeq)) {
            is CommitResult.Committed -> snapshot(treeId).let { BoardMutationResult.Applied(it, it.headSeq, false, res.assignedSeqs[boardStreamId] ?: it.headSeq) }
            is CommitResult.Duplicate -> snapshot(treeId).let { BoardMutationResult.Applied(it, it.headSeq, true, res.receipt.assignedSeqs[boardStreamId] ?: it.headSeq) }
            is CommitResult.Conflict -> BoardMutationResult.Rejected("BOARD_CONFLICT", res.reason)
            is CommitResult.StaleEpoch -> BoardMutationResult.Rejected("STALE_EPOCH", "Stale tree epoch ${res.currentEpoch}.")
            CommitResult.StoreBusy -> BoardMutationResult.Rejected("STORE_BUSY", "Store is busy.")
            is CommitResult.Corrupt -> BoardMutationResult.Rejected("STORE_CORRUPT", res.reason)
        }
    }

    companion object {
        const val DEFAULT_MAX_CACHED_TREES: Int = 64
        private val MENTION_PATTERN = Regex("""(?:^|[^A-Za-z0-9_.-])@([A-Za-z0-9][A-Za-z0-9_-]{0,31})""")

        /** Adapts a Ring-1 contribution entrypoint while preserving `expectedHeadSeq` CAS fencing. */
        fun contributionSubmitter(
            contribute: suspend (TreeId, ExtensionContribution) -> CommitResult,
        ): ExtensionContributionSubmitter = ExtensionContributionSubmitter { treeId, contribution, expectedHeadSeq ->
            val fenced = if (expectedHeadSeq != null && contribution.expectedHeadSeq == null) {
                contribution.copy(expectedHeadSeq = expectedHeadSeq)
            } else {
                contribution
            }
            contribute(treeId, fenced)
        }

        /** Adapts [ExtensionContribution] directly onto [SessionStore.commit] for standalone or test use. */
        fun directStoreSubmitter(
            store: SessionStore, authorityProvider: suspend (TreeId) -> WriteAuthority, clock: () -> Long = { 0L },
        ): ExtensionContributionSubmitter = ExtensionContributionSubmitter { treeId, contribution, expectedHeadSeq ->
            val now = clock()
            val targetStream = StreamId(contribution.streamId)
            val durability = when (contribution.durability) {
                ExtensionDurability.BUFFERED -> DurabilityMode.NO_SYNC
                ExtensionDurability.BARRIER -> DurabilityMode.BARRIER_SYNC
                ExtensionDurability.STRICT -> DurabilityMode.STRICT_SYNC
            }
            val effectiveExpected = expectedHeadSeq ?: contribution.expectedHeadSeq
            val events = contribution.events.map { PendingEvent(targetStream, "ext.${it.namespace}.${it.eventType}", it.payloadJson, it.turnId, it.spanId, now) }
            val work = contribution.work.map { WorkChange.Enqueue(DeliveryId(it.deliveryId), StreamId(it.targetStream), it.kind, it.payloadJson, now) }
            store.commit(
                treeId = treeId,
                change = SessionChange(
                    operationId = OperationId(contribution.operationId), inputDigest = stableContributionDigest(contribution),
                    authority = authorityProvider(treeId), durability = durability,
                    expectedHeads = effectiveExpected?.let { mapOf(targetStream to it) }.orEmpty(),
                    events = events, work = work, committedAtEpochMillis = now,
                ),
            )
        }

        private fun stableContributionDigest(c: ExtensionContribution): String {
            var h = -3750763034362895579L
            fun mix(s: String) {
                for (b in s.encodeToByteArray()) h = (h xor (b.toLong() and 0xffL)) * 1099511628211L
                h = (h xor 0xffL) * 1099511628211L
            }
            mix(c.streamId)
            c.events.forEach { mix(it.namespace); mix(it.eventType); mix(it.payloadJson) }
            c.work.forEach { mix(it.deliveryId); mix(it.targetStream); mix(it.kind); mix(it.payloadJson) }
            return "fnv1a:${h.toULong().toString(16).padStart(16, '0')}"
        }
    }
}
