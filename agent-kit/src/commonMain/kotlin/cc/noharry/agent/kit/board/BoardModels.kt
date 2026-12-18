package cc.noharry.agent.kit.board

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import kotlinx.serialization.Serializable

/** Namespaces, wire event types, and defaults for the Ring-2 Unified Board, Roster, and Mailbox. */
@ExperimentalAgentRuntimeApi
object BoardNamespaces {
    const val BOARD: String = "board"
    const val MAILBOX: String = "mailbox"
    const val DEFAULT_STREAM: String = "board"
    const val EVENT_TASK_CREATED: String = "task_created"
    const val EVENT_TASK_CLAIMED: String = "task_claimed"
    const val EVENT_TASK_UPDATED: String = "task_updated"
    const val EVENT_MAIL_POSTED: String = "posted"
    const val EVENT_MAIL_ACKED: String = "acked"
    const val EVENT_MESSAGE_POSTED: String = "message.posted"
    const val EVENT_MEMBER_REGISTERED: String = "member.registered"
    const val EVENT_MEMBER_PARKED: String = "member.parked"
    const val EVENT_MEMBER_FAILED: String = "member.failed"
    const val EVENT_MEMBER_CLOSED: String = "member.closed"
    const val EVENT_WAKE_RESERVED: String = "wake.reserved"
    const val EVENT_WAKE_COMPLETED: String = "wake.completed"
    const val MAILBOX_WAKEUP_KIND: String = "mailbox_wakeup"
}

@ExperimentalAgentRuntimeApi
@Serializable
enum class BoardTaskStatus { OPEN, IN_PROGRESS, BLOCKED, DONE, CANCELLED }

/** Durable collaboration lifecycle state of a member registered on a tree's board stream. */
@ExperimentalAgentRuntimeApi
@Serializable
enum class BoardMemberState {
    REGISTERED, READY, RUNNING, PARKING, PARKED, FAILED, BLOCKED, CLOSING, CLOSED,
}

/** Projected state of one shared task on the tree's board stream. */
@ExperimentalAgentRuntimeApi
@Serializable
data class BoardTask(
    val taskId: String, val title: String, val description: String = "",
    val status: BoardTaskStatus = BoardTaskStatus.OPEN, val assignee: String? = null,
    val version: Long = 1L, val createdBy: String, val updatedBy: String,
    val createdAtEpochMillis: Long = 0L, val updatedAtEpochMillis: Long = 0L, val notes: String? = null,
) {
    init {
        require(taskId.isNotBlank()) { "taskId must not be blank." }
        require(title.isNotBlank()) { "title must not be blank." }
        require(version >= 1L) { "version must be >= 1." }
    }
}

/** Projected peer-to-peer or broadcast mailbox message stored on the board stream. */
@ExperimentalAgentRuntimeApi
@Serializable
data class PeerMail(
    val mailId: String, val from: String, val to: String? = null, val topic: String, val body: String,
    val deliveryId: String? = null, val ackedBy: Set<String> = emptySet(), val createdAtEpochMillis: Long = 0L,
) {
    init {
        require(mailId.isNotBlank()) { "mailId must not be blank." }
        require(from.isNotBlank()) { "from must not be blank." }
        require(topic.isNotBlank()) { "topic must not be blank." }
    }
    fun isUnreadBy(recipient: String): Boolean = (to == null || to == recipient) && recipient !in ackedBy
}

/** Durable message posted to the tree's unified `"board"` stream (`ext.board.message.posted`). */
@ExperimentalAgentRuntimeApi
@Serializable
data class BoardMessage(
    val seq: Long,
    val messageId: String,
    val fromMemberId: String,
    val fromName: String = fromMemberId,
    val mentions: List<String> = emptyList(),
    val broadcastAll: Boolean = false,
    val directedTo: String? = null,
    val body: String,
    val recordedAtEpochMillis: Long = 0L,
) {
    init {
        require(seq >= 0L) { "seq must not be negative." }
        require(messageId.isNotBlank()) { "messageId must not be blank." }
        require(fromMemberId.isNotBlank()) { "fromMemberId must not be blank." }
    }

    /** Directed messages are visible strictly to their sender and target member. */
    fun isVisibleTo(memberId: String?): Boolean =
        directedTo == null || (memberId != null && (directedTo == memberId || fromMemberId == memberId))

    /** Evaluates whether this message should wake [memberId] (sender is always excluded). */
    fun matchesWakeupFor(memberId: String, mentionsOnly: Boolean): Boolean {
        if (fromMemberId == memberId) return false
        if (directedTo != null && directedTo != memberId) return false
        return if (mentionsOnly) {
            broadcastAll || directedTo == memberId || memberId in mentions
        } else {
            true
        }
    }
}

/** Projected durable member record on the tree's unified `"board"` stream. */
@ExperimentalAgentRuntimeApi
@Serializable
data class BoardMemberRecord(
    val memberId: String,
    val name: String,
    val preset: String,
    val sessionId: String,
    val workspaceId: String? = null,
    val state: BoardMemberState = BoardMemberState.REGISTERED,
    val parkedSinceSeq: Long? = null,
    val mentionsOnly: Boolean = true,
    val generation: Long = 0L,
    val authorizationJson: String? = null,
    val turnId: String? = null,
    val lastActivityEpochMillis: Long = 0L,
    val closeReason: String? = null,
    val policyJson: String? = null,
    val deliveredThroughSeq: Long = 0L,
    val initialPrompt: String? = null,
) {
    init {
        require(memberId.isNotBlank()) { "memberId must not be blank." }
        require(name.isNotBlank()) { "name must not be blank." }
        require(sessionId.isNotBlank()) { "sessionId must not be blank." }
        require(generation >= 0L) { "generation must not be negative." }
        require(deliveredThroughSeq >= 0L) { "deliveredThroughSeq must not be negative." }
    }
}

/** Idempotent CAS-fenced wake reservation (`ext.board.wake.reserved` / `ext.board.wake.completed`). */
@ExperimentalAgentRuntimeApi
@Serializable
data class BoardWakeReservation(
    val wakeId: String,
    val memberId: String,
    val generation: Long,
    val fromSeq: Long,
    val upToSeq: Long,
    val messageSeqs: List<Long> = emptyList(),
    val completed: Boolean = false,
    val turnId: String? = null,
    val reservedAtEpochMillis: Long = 0L,
    val completedAtEpochMillis: Long? = null,
) {
    init {
        require(wakeId.isNotBlank()) { "wakeId must not be blank." }
        require(memberId.isNotBlank()) { "memberId must not be blank." }
        require(generation >= 0L) { "generation must not be negative." }
    }
}

/** Consistent projected view of tasks, mailbox, board messages, roster members, and wake reservations at [headSeq]. */
@ExperimentalAgentRuntimeApi
data class BoardSnapshot(
    val tasks: Map<String, BoardTask> = emptyMap(),
    val mail: List<PeerMail> = emptyList(),
    val headSeq: Long = 0L,
    val messages: List<BoardMessage> = emptyList(),
    val members: Map<String, BoardMemberRecord> = emptyMap(),
    val wakeReservations: Map<String, BoardWakeReservation> = emptyMap(),
) {
    fun openTasks(): List<BoardTask> = tasks.values.filter { it.status == BoardTaskStatus.OPEN }
    fun activeTasks(): List<BoardTask> =
        tasks.values.filter { it.status == BoardTaskStatus.OPEN || it.status == BoardTaskStatus.IN_PROGRESS || it.status == BoardTaskStatus.BLOCKED }
    fun unreadMailFor(recipient: String): List<PeerMail> = mail.filter { it.isUnreadBy(recipient) }

    /** Resolves an active (non-`CLOSED`) member by exact memberId or case-insensitive name. */
    fun activeMemberByName(name: String): BoardMemberRecord? =
        members[name]?.takeIf { it.state != BoardMemberState.CLOSED }
            ?: members.values.firstOrNull { it.state != BoardMemberState.CLOSED && it.name.equals(name, ignoreCase = true) }

    fun memberByName(name: String): BoardMemberRecord? =
        members[name]
            ?: members.values.firstOrNull { it.state != BoardMemberState.CLOSED && it.name.equals(name, ignoreCase = true) }
            ?: members.values.firstOrNull { it.name.equals(name, ignoreCase = true) }

    fun memberBySessionId(sessionId: String): BoardMemberRecord? =
        members.values.firstOrNull { it.sessionId == sessionId }

    fun visibleMessagesFor(memberId: String? = null, afterSeq: Long = 0L, limit: Int = 50): List<BoardMessage> {
        val visible = messages.filter { it.seq > afterSeq && it.isVisibleTo(memberId) }
        return if (afterSeq > 0L) visible.take(limit) else visible.takeLast(limit)
    }

    fun messagesBySeqs(memberId: String? = null, seqs: Collection<Long>): List<BoardMessage> {
        val wanted = seqs.toHashSet()
        return messages.filter { it.seq in wanted && it.isVisibleTo(memberId) }
    }

    fun pendingWakeFor(memberId: String, generation: Long): BoardWakeReservation? =
        wakeReservations.values.firstOrNull { !it.completed && it.memberId == memberId && it.generation == generation }

    fun pendingWakes(): List<BoardWakeReservation> = wakeReservations.values.filter { !it.completed }

    fun unreadWakeMessagesFor(member: BoardMemberRecord): List<BoardMessage> {
        val since = member.parkedSinceSeq ?: return emptyList()
        return messages.filter { it.seq > since && it.matchesWakeupFor(member.memberId, member.mentionsOnly) }
    }

    fun renderPromptSummary(maxTasks: Int = 12, maxUnread: Int = 8, recipient: String? = null): String = buildString {
        val visibleTasks = tasks.values.sortedBy { it.taskId }.take(maxTasks)
        if (visibleTasks.isNotEmpty()) {
            appendLine("Shared task board (headSeq=$headSeq):")
            visibleTasks.forEach { t -> appendLine("  - [${t.status}] ${t.taskId} v${t.version}${t.assignee?.let { " @$it" }.orEmpty()}: ${t.title}") }
        }
        val unread = if (recipient != null) unreadMailFor(recipient) else mail.filter { it.ackedBy.isEmpty() }
        if (unread.isNotEmpty()) {
            appendLine("Unread mailbox messages:")
            unread.takeLast(maxUnread).forEach { m -> appendLine("  - ${m.mailId} (${m.from}${m.to?.let { "->$it" } ?: "->all"}) [${m.topic}]: ${m.body.take(120)}") }
        }
        val recentMsgs = visibleMessagesFor(recipient, afterSeq = 0L, limit = maxUnread)
        if (recentMsgs.isNotEmpty()) {
            appendLine("Recent board messages:")
            recentMsgs.forEach { m -> appendLine("  - #${m.seq} ${m.fromName}: ${m.body.take(120)}") }
        }
    }.trim()
}

/** Deterministic outcome of an optimistic `claimTask` attempt. */
@ExperimentalAgentRuntimeApi
sealed interface BoardClaimResult {
    @ExperimentalAgentRuntimeApi data class Claimed(val task: BoardTask, val headSeq: Long) : BoardClaimResult
    @ExperimentalAgentRuntimeApi data class AlreadyClaimed(val taskId: String, val currentAssignee: String?, val currentVersion: Long, val code: String = CODE_TASK_ALREADY_CLAIMED) : BoardClaimResult
    @ExperimentalAgentRuntimeApi data class VersionConflict(val taskId: String, val expectedVersion: Long, val currentVersion: Long, val code: String = CODE_TASK_VERSION_CONFLICT) : BoardClaimResult
    @ExperimentalAgentRuntimeApi data class NotFound(val taskId: String, val code: String = CODE_TASK_NOT_FOUND) : BoardClaimResult
    @ExperimentalAgentRuntimeApi data class CommitFailed(val reason: String) : BoardClaimResult

    companion object {
        const val CODE_TASK_ALREADY_CLAIMED: String = "TASK_ALREADY_CLAIMED"
        const val CODE_TASK_VERSION_CONFLICT: String = "TASK_VERSION_CONFLICT"
        const val CODE_TASK_NOT_FOUND: String = "TASK_NOT_FOUND"
    }
}

/** Deterministic outcome of a task, mailbox, board message, member, or wake mutation. */
@ExperimentalAgentRuntimeApi
sealed interface BoardMutationResult {
    @ExperimentalAgentRuntimeApi
    data class Applied(
        val snapshot: BoardSnapshot,
        val headSeq: Long,
        val duplicate: Boolean = false,
        val assignedSeq: Long = headSeq,
    ) : BoardMutationResult
    @ExperimentalAgentRuntimeApi data class Rejected(val code: String, val reason: String) : BoardMutationResult
}
