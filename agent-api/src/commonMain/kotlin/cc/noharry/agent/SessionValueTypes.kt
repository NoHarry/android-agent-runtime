package cc.noharry.agent

/** Outcome of attempting to queue steering input into an active turn. */
enum class SteerResult {
    ACCEPTED,
    NOT_RUNNING,
    EMPTY_INPUT,
    QUEUE_FULL,
    QUESTION_NOT_FOUND,
    REQUEST_ID_CONFLICT,
    TURN_MISMATCH,
}

/** Lifecycle state of a visible session item. */
enum class ItemStatus { IN_PROGRESS, COMPLETED, FAILED, DECLINED }

/** Presentation phase of an assistant message within a turn. */
enum class MessagePhase { COMMENTARY, FINAL }

/** The origin of a granted approval, independent of the session's current approval policy. */
enum class ApprovalSource { USER, REMEMBERED, AUTOMATIC }

/** Categories of informational notices recorded during a turn. */
enum class NoticeKind { RETRY, COMPACTION, BUDGET_LOW, WORKSPACE_CHANGED }

/** Metadata about a network tool call; payloads remain on the tool item. */
data class NetworkActivity(
    val domain: String,
    val decision: String,
    val statusCode: Int?,
    val truncated: Boolean,
)

/** Outcome of responding to a pending approval or question. */
enum class RespondResult { ACCEPTED, NOT_FOUND, EXPIRED, ALREADY_ANSWERED }

/** Lifecycle state of a pending tool approval gate. */
enum class ApprovalState { PENDING, APPROVED, DENIED, EXPIRED, CANCELLED }
