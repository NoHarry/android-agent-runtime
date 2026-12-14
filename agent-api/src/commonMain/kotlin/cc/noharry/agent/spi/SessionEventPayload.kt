package cc.noharry.agent.spi

/**
 * The payload of a [SessionEvent]: one subclass per record type of the session log
 * (`docs/design/log-as-source-detail.md` 1.12), each property named as the record's field, and [Unknown] for an
 * ignorable record of a type this build does not know. Enumerations are their wire values as strings (the catalogue
 * lists them); `json` fields are [SessionJson]; a field the log leaves out is null, an empty list or false.
 *
 * Strings the log keeps as blobs (over 32 KiB) are read back whole. A message field that names an earlier record
 * (`{"$ref":<seq>}`) is a [Text] with that record's value and [Text.ref].
 */
@ExperimentalAgentRuntimeApi
sealed class SessionEventPayload {
    // Values the payloads share.

    /** ModelRefJson. */
    data class ModelId(val provider: String, val model: String, val variant: String? = null)

    /** UsageJson: token counts ([input] is `in`, [output] is `out`). */
    data class Tokens(
        val input: Long = 0,
        val output: Long = 0,
        val reasoning: Long = 0,
        val cacheRead: Long = 0,
        val cacheWrite: Long = 0,
    )

    /** ErrorJson. */
    data class Failure(val code: String, val message: String, val recoverable: Boolean)

    /** An image, its bytes a blob of the log named by [sha256]; [bytes] is their count. */
    data class Image(val sha256: String, val mediaType: String, val bytes: Long, val sourcePath: String, val detail: String)

    /** A tool as a request declares it (ToolJson); [schema] is the raw JSON text. */
    data class Tool(val name: String, val schema: String, val description: String? = null, val deferred: Boolean = false)

    /** A message string: [value], which the log keeps inline or, with [ref], as the field of the record at that seq. */
    data class Text(val value: String, val ref: Long? = null)

    /** A history message (`m`, mirroring `ModelMessage`). */
    data class MessageBody(
        val role: String,
        val content: Text,
        val images: List<Image> = emptyList(),
        val toolCallId: String? = null,
        val toolName: String? = null,
        val args: Text? = null,
        val signature: String? = null,
        val reasoning: Text? = null,
        val said: String? = null,
        val additions: List<String> = emptyList(),
    )

    /** A message a `history.edit` inserts. */
    data class EditMessage(val origin: String, val m: MessageBody)

    /** A thread's options (`thread.created.options`, where [approvalPolicy] is always set, and `thread.options.set`). */
    data class Options(
        val model: ModelId? = null,
        val workspace: String? = null,
        val scene: String? = null,
        val instructions: String? = null,
        val approvalPolicy: String? = null,
    )

    /** A sub-agent thread's parent: the call at seq [seq] of [thread] that made it. */
    data class Parent(val thread: String, val seq: Long, val callId: String, val depth: Int)

    data class Completion(
        val outcome: String,
        val requiredTotal: Int,
        val requiredSucceeded: Int,
        val requiredUnresolved: Int,
        val unresolvedCodes: List<String>,
        val digest: String,
    )

    /** A part of a turn's input: an attachment ([att]), an image ([img]) or [text]. */
    data class InputPart(val att: SessionAttachmentRef? = null, val img: Image? = null, val text: String? = null)

    /** A part of a request header's system prompt: [text], or part [same] of the previous header. */
    data class SystemPart(val text: String? = null, val same: Int? = null)

    data class ImageView(val enabled: Boolean, val keepNewest: Int, val foldStep: Int? = null)

    /** The history range a compaction request summarises; nodes are `"<seq>"` or `"<seq>.<i>"`. */
    data class Compaction(val from: String, val to: String, val except: List<String> = emptyList(), val template: Int)

    data class Search(val provider: String, val query: String, val results: Int? = null)

    data class Network(val domain: String, val decision: String, val status: Int? = null, val truncated: Boolean)

    data class FileChange(val path: String, val added: Int, val removed: Int, val bytes: Long)

    /** A tool a run activated; [schema] names its schema JSON, a blob of the log. */
    data class ActivatedTool(val name: String, val server: String? = null, val source: String, val schema: String)

    data class Todo(val content: String, val status: String)

    data class UsageAbout(val turn: String? = null, val span: String? = null)

    data class FactAbout(
        val thread: String? = null,
        val callId: String? = null,
        val turn: String? = null,
        val span: String? = null,
    )

    data class Closers(val calls: Int, val approvals: Int, val questions: Int, val inputs: Int, val spans: Int)

    // Thread.

    /** `thread.created`: record 0. */
    data class ThreadCreated(
        val id: String,
        val createdAt: Long,
        val origin: String,
        val options: Options,
        val parent: Parent? = null,
    ) : SessionEventPayload()

    /** `thread.options`. */
    data class ThreadOptions(val set: Options, val reset: List<String>) : SessionEventPayload()

    /** `thread.title`. */
    data class ThreadTitle(val title: String, val source: String) : SessionEventPayload()

    /** `thread.visibility`: external clients' conversations are hidden from the host app's list. */
    data class ThreadVisibility(val hidden: Boolean) : SessionEventPayload()

    // Spans.

    /** `run.started`. */
    data class RunStarted(
        val kind: String,
        val attempt: Int,
        val tag: String? = null,
        val continues: String? = null,
        val model: ModelId? = null,
        val scene: String? = null,
        val workspace: String? = null,
        val approvalPolicy: String,
        val ledgerSalt: String? = null,
        val zoneOffsetMin: Int? = null,
    ) : SessionEventPayload()

    /** `run.status`. */
    data class RunStatus(val status: String) : SessionEventPayload()

    /** `run.finished`. */
    data class RunFinished(
        val status: String,
        val finalResponse: String,
        val error: Failure? = null,
        val completion: Completion? = null,
        val result: SessionJson? = null,
        val rounds: Int,
        val toolCalls: Int,
        val usage: Tokens,
        val recovered: Boolean = false,
    ) : SessionEventPayload()

    // Input.

    /** A report's stable hash key and the terminal child threads whose results are included. */
    data class StartedSubagentReport(val key: String, val children: List<String>)

    /** `user.message`. */
    data class UserMessage(
        val text: String,
        val shown: String? = null,
        val parts: List<InputPart>,
        val origin: String,
        val answering: String? = null,
        val report: StartedSubagentReport? = null,
    ) : SessionEventPayload()

    /** `input.received`. */
    data class InputReceived(val requestId: String, val text: String, val shown: String? = null, val answering: String? = null) :
        SessionEventPayload()

    /** `input.consumed`. */
    data class InputConsumed(val requestId: String, val request: Long) : SessionEventPayload()

    /** `input.dropped`. */
    data class InputDropped(val requestId: String, val reason: String) : SessionEventPayload()

    // Requests.

    /** `request.header`. */
    data class RequestHeader(
        val reason: String,
        val system: List<SystemPart>,
        val tools: List<Tool>,
        val model: ModelId? = null,
        val cacheKey: String? = null,
        val toolChoice: String? = null,
        val imageView: ImageView,
        val wire: String,
    ) : SessionEventPayload()

    /** `request.tools`: an empty [order] is the default order. */
    data class RequestTools(val added: List<Tool>, val removed: List<String>, val order: List<String> = emptyList()) :
        SessionEventPayload()

    /** `model.request`. */
    data class ModelRequest(
        val purpose: String,
        val round: Int,
        val attempt: Int,
        val digest: String,
        val messages: Int,
        val bytes: Long,
        val compaction: Compaction? = null,
        val wire: String? = null,
    ) : SessionEventPayload()

    // Responses.

    /** `model.block`. */
    data class ModelBlock(
        val request: Long,
        val index: Int,
        val kind: String,
        val text: String? = null,
        val signature: String? = null,
        val search: Search? = null,
        /** The last record preceding the first delta, preserving its position against concurrent steering. */
        val startedAfter: Long? = null,
    ) : SessionEventPayload()

    /** `tool.call`. */
    data class ToolCall(
        val request: Long,
        val index: Int,
        val callId: String,
        val writtenId: String? = null,
        val name: String,
        val arguments: String,
    ) : SessionEventPayload()

    /** `model.response`. */
    data class ModelResponse(
        val request: Long,
        val status: String,
        val blocks: Int,
        val finish: String? = null,
        val usage: Tokens,
        val model: String? = null,
        val fingerprint: String? = null,
        val flushMs: Long? = null,
        val firstEventMs: Long? = null,
        val durationMs: Long,
        val error: Failure? = null,
        val replay: SessionJson? = null,
    ) : SessionEventPayload()

    /** `model.retry`. */
    data class ModelRetry(
        val request: Long,
        val attempt: Int,
        val delayMs: Long,
        val model: ModelId? = null,
        val fallback: ModelId? = null,
        val noticeAttempt: Int? = null,
    ) : SessionEventPayload()

    /** `round.outcome`. */
    data class RoundOutcome(
        val request: Long,
        val outcome: String,
        val dropped: List<String> = emptyList(),
        val corrections: List<String> = emptyList(),
    ) : SessionEventPayload()

    // Surface.

    /** `message`: a message of the model's history. */
    data class Message(val origin: String, val m: MessageBody) : SessionEventPayload()

    /** `history.edit`. */
    data class HistoryEdit(
        val op: String,
        val from: String,
        val to: String? = null,
        val except: List<String> = emptyList(),
        val messages: List<EditMessage> = emptyList(),
        val reason: String,
    ) : SessionEventPayload()

    // Tools.

    /** `tool.started`. */
    data class ToolStarted(
        val callId: String,
        val name: String,
        val arguments: String? = null,
        val source: String,
        val server: String? = null,
        val readOnly: Boolean,
        val approvedBy: String? = null,
    ) : SessionEventPayload()

    /** `tool.result`. */
    data class ToolResult(
        val callId: String,
        val name: String,
        val content: String,
        val images: List<Image> = emptyList(),
        val ok: Boolean,
        val code: String? = null,
        val status: String? = null,
        val retryable: Boolean = false,
        val durationMs: Long,
        val network: Network? = null,
        val file: FileChange? = null,
        val output: String? = null,
    ) : SessionEventPayload()

    /** `tools.activation`. */
    data class ToolsActivation(val activated: List<ActivatedTool>, val unavailable: List<String>, val inheritable: Boolean = false) :
        SessionEventPayload()

    // Interaction.

    /** `question.asked`. */
    data class QuestionAsked(
        val callId: String? = null,
        val text: String,
        val choices: List<String>,
        val async: Boolean,
        val expiresAt: Long? = null,
        val item: String? = null,
    ) : SessionEventPayload()

    /** `question.closed`. */
    data class QuestionClosed(val question: Long, val by: String, val answer: Long? = null) : SessionEventPayload()

    /** `approval.asked`. */
    data class ApprovalAsked(
        val callId: String,
        val tool: String,
        val arguments: String,
        val domain: String? = null,
        val reason: String,
        val alwaysAsk: Boolean,
        val policy: String,
        val expiresAt: Long,
    ) : SessionEventPayload()

    /** `approval.decided`. */
    data class ApprovalDecided(
        val asked: Long? = null,
        val callId: String? = null,
        val state: String,
        val by: String,
        val scope: String? = null,
        val remember: String? = null,
        val reason: String? = null,
        val policy: String? = null,
    ) : SessionEventPayload()

    // Loop.

    /** `loop.notice`. */
    data class LoopNotice(val kind: String, val details: SessionJson) : SessionEventPayload()

    /** `obligation`. */
    data class Obligation(
        val id: String,
        val action: String,
        val status: String,
        val commit: String,
        val code: String? = null,
        val retryable: Boolean = false,
    ) : SessionEventPayload()

    /** `todo.set`. */
    data class TodoSet(val items: List<Todo>, val reason: String) : SessionEventPayload()

    /** `usage.recorded`: a side call's usage. */
    data class UsageRecorded(
        val purpose: String,
        val model: String,
        val usage: Tokens,
        val requests: Int,
        val about: UsageAbout? = null,
        val zoneOffsetMin: Int? = null,
    ) : SessionEventPayload()

    // Sub-agents.

    /** `subagent.spawned`. */
    data class SubagentSpawned(val child: String, val agent: String? = null, val label: String, val task: String, val callId: String) :
        SessionEventPayload()

    /** `subagent.settled`. */
    data class SubagentSettled(
        val child: String,
        val state: String,
        val result: String? = null,
        val error: String? = null,
        val childSeq: Long? = null,
        val usage: Tokens,
    ) : SessionEventPayload()

    /** `subagent.delivered`. */
    data class SubagentDelivered(val children: List<String>, val via: String, val callId: String? = null, val turn: String? = null) :
        SessionEventPayload()

    // Facts, diagnostics, repair.

    /** `fact`: a host's or plugin's fact. */
    data class Fact(
        val ns: String,
        val kind: String,
        val key: String? = null,
        val body: SessionJson,
        val about: FactAbout? = null,
    ) : SessionEventPayload()

    /** `diag`: a diagnostic the runtime keeps for a run. */
    data class Diagnostic(val kind: String, val body: SessionJson) : SessionEventPayload()

    /** `log.repaired`. */
    data class LogRepaired(val closed: Closers, val salvagedFrom: Long? = null, val activityAt: Long? = null) : SessionEventPayload()

    // The host stream.

    /** `host.created`. */
    data class HostCreated(val createdAt: Long) : SessionEventPayload()

    /** `delivery.queued`. */
    data class DeliveryQueued(
        val key: String,
        val plugin: String,
        val thread: String? = null,
        val shown: String,
        val title: String,
        val forModel: String,
        val said: String? = null,
        val metadata: SessionJson.Object? = null,
    ) : SessionEventPayload()

    /** `delivery.claimed`. */
    data class DeliveryClaimed(val key: String, val thread: String, val turn: String? = null, val requestId: String? = null) :
        SessionEventPayload()

    /** `delivery.done`. */
    data class DeliveryDone(val key: String, val thread: String, val turn: String? = null, val outcome: String) : SessionEventPayload()

    /** An ignorable record of [type] (its wire name), which this build does not know: its payload as stored. */
    data class Unknown(val type: String, val json: SessionJson) : SessionEventPayload()
}
