package cc.noharry.agent.kit.board

import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.ExtensionDurability
import cc.noharry.agent.session.ExtensionEventRecord
import cc.noharry.agent.session.ExtensionWorkRequest
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.DeliveryId
import cc.noharry.agent.store.DurabilityMode
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.SessionChange
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WorkChange
import cc.noharry.agent.store.WriteAuthority
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Submission seam routing Ring-2 [ExtensionContribution] commits through Ring-1 or [SessionStore]. */
@ExperimentalAgentRuntimeApi
fun interface ExtensionContributionSubmitter {
    suspend fun submit(treeId: TreeId, contribution: ExtensionContribution, expectedHeadSeq: Long?): CommitResult
}

/**
 * Pure-KMP Shared Task Board and Peer Mailbox built over Ring-1 [ExtensionContribution] and [SessionStore].
 * Zero SQLite and zero extra lock files: all claims and mailbox wakeups commit atomically on the tree's `.flog`.
 */
@ExperimentalAgentRuntimeApi
class BoardService(
    private val store: SessionStore,
    private val submitter: ExtensionContributionSubmitter,
    val streamId: String = BoardNamespaces.DEFAULT_STREAM,
    private val clock: () -> Long = { 0L },
) {
    private val boardStreamId = StreamId(streamId)

    suspend fun snapshot(treeId: TreeId): BoardSnapshot =
        BoardProjection.projectStoredEvents(store.loadEvents(treeId, boardStreamId))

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
            is CommitResult.Committed, is CommitResult.Duplicate -> {
                val updated = snapshot(treeId)
                val task = updated.tasks[taskId] ?: return BoardClaimResult.NotFound(taskId)
                if (task.assignee == claimant && task.status == BoardTaskStatus.IN_PROGRESS) {
                    BoardClaimResult.Claimed(task, updated.headSeq)
                } else {
                    BoardClaimResult.AlreadyClaimed(taskId, task.assignee, task.version)
                }
            }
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

    /** Posts a peer mailbox message; directed mail (`to != null`) atomically enqueues a `mailbox_wakeup` work request. */
    suspend fun postMail(
        treeId: TreeId, mailId: String, from: String, to: String? = null, topic: String, body: String,
        targetStream: String? = null, operationId: String = "mailbox:post:$mailId",
    ): BoardMutationResult {
        val deliveryId = to?.let { "mail:$mailId" }
        val payload = buildJsonObject {
            put("mailId", mailId); put("from", from); to?.let { put("to", it) }
            put("topic", topic); put("body", body); deliveryId?.let { put("deliveryId", it) }
            put("createdAtEpochMillis", clock())
        }.toString()
        val work = if (to != null && deliveryId != null) {
            listOf(ExtensionWorkRequest(deliveryId, targetStream?.takeIf { it.isNotBlank() } ?: to, BoardNamespaces.MAILBOX_WAKEUP_KIND, payload))
        } else {
            emptyList()
        }
        val contribution = ExtensionContribution(
            operationId = operationId,
            streamId = streamId,
            events = listOf(ExtensionEventRecord(BoardNamespaces.MAILBOX, BoardNamespaces.EVENT_MAIL_POSTED, payload)),
            work = work,
            durability = ExtensionDurability.BARRIER,
        )
        return commitMutation(treeId, contribution, expectedHeadSeq = null)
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

    private fun singleEvent(
        operationId: String,
        namespace: String,
        eventType: String,
        payloadJson: String,
        expectedHeadSeq: Long? = null,
    ): ExtensionContribution = ExtensionContribution(
        operationId = operationId,
        streamId = streamId,
        events = listOf(ExtensionEventRecord(namespace, eventType, payloadJson)),
        durability = ExtensionDurability.BARRIER,
        expectedHeadSeq = expectedHeadSeq,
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
        val fenced = if (expectedHeadSeq != null && contribution.expectedHeadSeq == null) {
            contribution.copy(expectedHeadSeq = expectedHeadSeq)
        } else {
            contribution
        }
        return when (val res = submitter.submit(treeId, fenced, expectedHeadSeq ?: fenced.expectedHeadSeq)) {
            is CommitResult.Committed -> snapshot(treeId).let { BoardMutationResult.Applied(it, it.headSeq, duplicate = false) }
            is CommitResult.Duplicate -> snapshot(treeId).let { BoardMutationResult.Applied(it, it.headSeq, duplicate = true) }
            is CommitResult.Conflict -> BoardMutationResult.Rejected("BOARD_CONFLICT", res.reason)
            is CommitResult.StaleEpoch -> BoardMutationResult.Rejected("STALE_EPOCH", "Stale tree epoch ${res.currentEpoch}.")
            CommitResult.StoreBusy -> BoardMutationResult.Rejected("STORE_BUSY", "Store is busy.")
            is CommitResult.Corrupt -> BoardMutationResult.Rejected("STORE_CORRUPT", res.reason)
        }
    }

    companion object {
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
            store: SessionStore,
            authorityProvider: suspend (TreeId) -> WriteAuthority,
            clock: () -> Long = { 0L },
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
                    operationId = OperationId(contribution.operationId),
                    inputDigest = stableContributionDigest(contribution),
                    authority = authorityProvider(treeId),
                    durability = durability,
                    expectedHeads = effectiveExpected?.let { mapOf(targetStream to it) }.orEmpty(),
                    events = events,
                    work = work,
                    committedAtEpochMillis = now,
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
