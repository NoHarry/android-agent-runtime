package cc.noharry.agent.kit.board

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import kotlinx.serialization.Serializable

/** Namespaces, wire event types, and defaults for the Ring-2 Shared Task Board and Peer Mailbox. */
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
    const val MAILBOX_WAKEUP_KIND: String = "mailbox_wakeup"
}

@ExperimentalAgentRuntimeApi
@Serializable
enum class BoardTaskStatus { OPEN, IN_PROGRESS, BLOCKED, DONE, CANCELLED }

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

/** Consistent projected view of all shared tasks and mailbox items at [headSeq]. */
@ExperimentalAgentRuntimeApi
data class BoardSnapshot(
    val tasks: Map<String, BoardTask> = emptyMap(),
    val mail: List<PeerMail> = emptyList(),
    val headSeq: Long = 0L,
) {
    fun openTasks(): List<BoardTask> = tasks.values.filter { it.status == BoardTaskStatus.OPEN }
    fun activeTasks(): List<BoardTask> =
        tasks.values.filter { it.status == BoardTaskStatus.OPEN || it.status == BoardTaskStatus.IN_PROGRESS || it.status == BoardTaskStatus.BLOCKED }
    fun unreadMailFor(recipient: String): List<PeerMail> = mail.filter { it.isUnreadBy(recipient) }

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

/** Deterministic outcome of a task creation, task update, or mailbox mutation. */
@ExperimentalAgentRuntimeApi
sealed interface BoardMutationResult {
    @ExperimentalAgentRuntimeApi data class Applied(val snapshot: BoardSnapshot, val headSeq: Long, val duplicate: Boolean = false) : BoardMutationResult
    @ExperimentalAgentRuntimeApi data class Rejected(val code: String, val reason: String) : BoardMutationResult
}
