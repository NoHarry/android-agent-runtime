@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent

import cc.noharry.agent.spi.SessionAttachmentRef
import cc.noharry.agent.spi.SessionRunConflictPolicy
import cc.noharry.agent.spi.model.ModelRef
import kotlin.jvm.JvmStatic

/**
 * A user message, optionally answering a particular pending question. [shown] is the input as the person gave or saw it,
 * when it differs from the text the model gets in [parts] (a voice transcript the host rewrote, a card's label): the
 * thread keeps it on the turn's [ThreadItem.UserMessage.shown] for a host to show.
 */
data class TurnInput(
    val parts: List<InputPart>,
    val answering: String? = null,
    val shown: String? = null,
    @property:cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
    val origin: InputOrigin?,
) {
    constructor(
        parts: List<InputPart>,
        answering: String? = null,
        shown: String? = null,
    ) : this(parts, answering, shown, origin = null)

    init { require(parts.isNotEmpty()) { "Input must contain at least one part" } }

    companion object {
        @JvmStatic fun text(text: String): TurnInput = TurnInput(listOf(InputPart.Text(text)))
        @JvmStatic fun of(vararg parts: InputPart): TurnInput = TurnInput(parts.toList())
    }
}

/** Text, an image, or an attachment already stored in this thread's session log. */
sealed interface InputPart {
    data class Text(val text: String) : InputPart
    /** The runtime snapshots the bytes when a turn is collected. */
    data class Image(val bytes: ByteArray, val mimeType: String) : InputPart
    /**
     * Resolved from the blobs of this thread's session log. UTF-8 text media types and application/json become text;
     * PNG, JPEG, and WebP become model images. Missing, corrupt, and unsupported attachments fail the turn explicitly.
     */
    data class Attachment(val ref: SessionAttachmentRef) : InputPart
}

/**
 * Defaults for a new thread, or a patch when resuming one. Null fields retain saved values on resume; for a new
 * thread they use runtime defaults (ASK for approvals). Use [reset] to clear individual saved overrides explicitly.
 */
data class ThreadOptions(
    val threadId: String? = null,
    val model: ModelRef? = null,
    val workspace: String? = null,
    val scene: String? = null,
    val instructions: String? = null,
    val approvalPolicy: ApprovalPolicy? = null,
    val reset: Set<ThreadOption> = emptySet(),
)

/** Saved overrides that can be cleared independently while resuming a thread. Explicit values take precedence. */
enum class ThreadOption { MODEL, WORKSPACE, SCENE, INSTRUCTIONS }

/** Overrides for one turn. A caller-supplied turn id is the idempotency key. */
data class TurnOptions(
    val turnId: String? = null,
    val model: ModelRef? = null,
    val currentStateKeys: Set<String> = emptySet(),
    /**
     * Null and QUEUE_NEW queue behind the active turn; RESUME_CURRENT fails with THREAD_BUSY;
     * CANCEL_AND_REPLACE atomically admits and interrupts the active turn;
     * REPLACE_LATEST atomically supersedes queued turns on the same thread and interrupts the active turn.
     */
    val onConflict: SessionRunConflictPolicy? = null,
    val approvalPolicy: ApprovalPolicy? = null,
    /** The host's kind of turn (`"report"`, `"plan"`, `"scheduled"`...), kept with the turn in the thread's log. */
    val tag: String? = null,
)

/**
 * Applies when a tool's policy or hook requires approval; never overrides a policy denial. A call a hook marks to ask
 * every time ([cc.noharry.agent.spi.HookDecision.RequireConfirmation.alwaysAsk]) asks under ASK, REMEMBER and
 * APPROVE_ALL alike; DENY_ALL refuses it.
 */
enum class ApprovalPolicy { ASK, REMEMBER, APPROVE_ALL, DENY_ALL }
/**
 * THREAD saves the approved area for subsequent turns using REMEMBER. An explicit ASK policy still asks on every
 * approval gate, and DENY_ALL still denies it; the turn's policy takes precedence over stored approvals. For a call
 * that asks every time ([Approval.alwaysAsk]) THREAD counts as ONCE: nothing is saved.
 */
enum class ApprovalScope { ONCE, THREAD }
enum class ThreadStatus { IDLE, RUNNING, WAITING_FOR_APPROVAL, WAITING_FOR_ANSWER }
enum class TurnStatus { COMPLETED, WAITING_FOR_ANSWER, INTERRUPTED, FAILED }

/**
 * Timestamps are Unix epoch milliseconds. [title] is the conversation's title when a host named it; [parentThreadId] the
 * thread that started this one as a sub-agent; [lastOutcome] the completion outcome the last turn's run recorded (null
 * when it recorded none: a turn the runtime did not run to its end, or one imported from an earlier version).
 */
data class ThreadInfo(
    val id: String,
    val createdAt: Long,
    val updatedAt: Long,
    val status: ThreadStatus,
    val title: String? = null,
    val parentThreadId: String? = null,
    @property:cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
    val lastOutcome: cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome? = null,
    /** Children whose result has not been delivered, running children included. */
    @property:cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
    val pendingChildReports: Int = 0,
)

/** Token totals for the whole turn, including retries and model rounds. */
data class Usage(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val reasoningTokens: Int = 0,
    val cacheReadTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
)

/**
 * Machine-readable [code] with a human-readable explanation. See [TurnErrorCodes] for conversation failures and
 * [cc.noharry.agent.spi.reliability.RuntimeErrorCode] for provider/tool codes; custom providers may add their own.
 */
data class TurnError(val code: String, val message: String, val recoverable: Boolean = false)

/** Complete snapshot of one turn. A waiting turn has a [pending] question. */
data class TurnResult(
    val turnId: String,
    val status: TurnStatus,
    val finalResponse: String,
    val items: List<ThreadItem>,
    val usage: Usage? = null,
    val pending: PendingRequest? = null,
    val error: TurnError? = null,
    @property:cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
    val completion: cc.noharry.agent.spi.reliability.RuntimeCompletionSummary?,
) {
    constructor(
        turnId: String,
        status: TurnStatus,
        finalResponse: String,
        items: List<ThreadItem>,
        usage: Usage? = null,
        pending: PendingRequest? = null,
        error: TurnError? = null,
    ) : this(turnId, status, finalResponse, items, usage, pending, error, completion = null)
}
