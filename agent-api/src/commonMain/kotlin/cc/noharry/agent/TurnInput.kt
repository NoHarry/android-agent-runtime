@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent

import cc.noharry.agent.spi.SessionAttachmentRef
import cc.noharry.agent.spi.SessionRunConflictPolicy
import cc.noharry.agent.spi.model.ModelRef
import kotlin.jvm.JvmStatic

/**
 * A user message, optionally answering a particular pending question. [shown] is the input as the person gave or saw it,
 * when it differs from the text the model gets in [parts] (a voice transcript the host rewrote, a card's label): the
 * session keeps it on the turn's user message item for a host to show.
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

/** Text, an image, or an attachment already stored in this session's store. */
sealed interface InputPart {
    data class Text(val text: String) : InputPart
    /** The runtime snapshots the bytes when a turn is admitted. */
    data class Image(val bytes: ByteArray, val mimeType: String) : InputPart
    /**
     * Resolved from the blobs of this session. UTF-8 text media types and application/json become text;
     * PNG, JPEG, and WebP become model images. Missing, corrupt, and unsupported attachments fail the turn explicitly.
     */
    data class Attachment(val ref: SessionAttachmentRef) : InputPart
}

/** Overrides for one turn. A caller-supplied turn id is the idempotency key. */
data class TurnOptions(
    val turnId: String? = null,
    val model: ModelRef? = null,
    val currentStateKeys: Set<String> = emptySet(),
    /**
     * Null and QUEUE_NEW queue behind the active turn; RESUME_CURRENT fails with busy conflict;
     * CANCEL_AND_REPLACE atomically admits and interrupts the active turn;
     * REPLACE_LATEST atomically supersedes queued turns on the same session and interrupts the active turn.
     */
    val onConflict: SessionRunConflictPolicy? = null,
    val approvalPolicy: ApprovalPolicy? = null,
    /** The host's kind of turn (`"report"`, `"plan"`, `"scheduled"`...), kept with the turn in the session log. */
    val tag: String? = null,
    /** Per-turn override for whether interactive ask/ask_async tools can reach a live user; null uses runtime default. */
    val userReachable: Boolean? = null,
)

/**
 * Applies when a tool's policy or hook requires approval; never overrides a policy denial. A call a hook marks to ask
 * every time ([cc.noharry.agent.spi.HookDecision.RequireConfirmation.alwaysAsk]) asks under ASK, REMEMBER and
 * APPROVE_ALL alike; DENY_ALL refuses it.
 */
enum class ApprovalPolicy { ASK, REMEMBER, APPROVE_ALL, DENY_ALL }

/**
 * SESSION saves the approved area for subsequent turns using REMEMBER. An explicit ASK policy still asks on every
 * approval gate, and DENY_ALL still denies it; the turn's policy takes precedence over stored approvals. For a call
 * that asks every time, SESSION counts as ONCE: nothing is saved.
 */
enum class ApprovalScope { ONCE, SESSION }

enum class TurnStatus { COMPLETED, WAITING_FOR_ANSWER, INTERRUPTED, FAILED }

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
