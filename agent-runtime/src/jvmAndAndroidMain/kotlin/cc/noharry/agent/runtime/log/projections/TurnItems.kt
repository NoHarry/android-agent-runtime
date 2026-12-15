package cc.noharry.agent.runtime.log.projections

import cc.noharry.agent.ApprovalState
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.MessagePhase
import cc.noharry.agent.NoticeDetails
import cc.noharry.agent.NoticeKind
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.projections.ItemJson.text
import cc.noharry.agent.runtime.log.records.ApprovalAskedRecord
import cc.noharry.agent.runtime.log.records.ApprovalDecidedRecord
import cc.noharry.agent.runtime.log.records.ApprovalDecision
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.BlockKind
import cc.noharry.agent.runtime.log.records.CompletionJson
import cc.noharry.agent.runtime.log.records.ErrorShape
import cc.noharry.agent.runtime.log.records.FieldReader
import cc.noharry.agent.runtime.log.records.FieldWriter
import cc.noharry.agent.runtime.log.records.InputPart
import cc.noharry.agent.runtime.log.records.InputReceivedRecord
import cc.noharry.agent.runtime.log.records.LoggedUsage
import cc.noharry.agent.runtime.log.records.LoopNoticeKind
import cc.noharry.agent.runtime.log.records.LoopNoticeRecord
import cc.noharry.agent.runtime.log.records.ModelBlockRecord
import cc.noharry.agent.runtime.log.records.ModelRequestRecord
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.ModelRetryRecord
import cc.noharry.agent.runtime.log.records.QuestionAskedRecord
import cc.noharry.agent.runtime.log.records.QuestionClosedBy
import cc.noharry.agent.runtime.log.records.QuestionClosedRecord
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.Shape
import cc.noharry.agent.runtime.log.records.ToolCallRecord
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.runtime.log.records.ToolStartedRecord
import cc.noharry.agent.runtime.log.records.UsageRecordedRecord
import cc.noharry.agent.runtime.log.records.UserMessageRecord
import cc.noharry.agent.runtime.log.records.Values
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** A model call of the open span: its item's id and its name and arguments as written (`tool.call`). */
internal data class CallRef(val itemId: String, val name: String, val arguments: String) {
    companion object : Shape<CallRef>() {
        private val itemId = required("item", Values.STRING)
        private val name = required("name", Values.STRING)
        private val arguments = required("arguments", Values.STRING)

        override fun write(value: CallRef, out: FieldWriter) {
            out[itemId] = value.itemId
            out[name] = value.name
            out[arguments] = value.arguments
        }

        override fun read(fields: FieldReader) = CallRef(fields[itemId], fields[name], fields[arguments])
    }
}

/**
 * One turn's items, as its spans' records give them (P4, `docs/design/log-as-source-detail.md` 3.3), and how its last
 * span ended. [apply] folds one record of the turn's span and names the items it started or changed: the projection
 * keeps the result, and a running turn's events are those changes ([cc.noharry.agent.runtime.thread.LiveTurn]).
 *
 * Ids come from the log: the input `"<seq of user.message>"`, steering `"<seq of input.received>"`, a block or a call of a
 * response `"<seq of model.request>.<index + 1>"`, a call no response made (an exec script's) `"<seq of its first
 * record>"`, a file it changed `"<seq of tool.result>.1"`, approvals, questions and notices the seq of their record (an
 * imported question its old id), and the answer of a turn that ended by a call (`finish`) `"<seq of run.finished>.1"`.
 *
 * A text block is an open message until the next item, request or the span's end, which tells whether it is the final
 * answer; a call's item starts when it reaches its gate (`approval.asked`) or starts or returns, as the thread showed
 * calls before; what is still open when the span ends closes as 0.5 closed it (a call failed, a question or approval
 * declined). Items are in the order they started: a block of text or thinking started with its first delta, which is
 * not logged, so the closed block carries the last record before its first delta. Its item follows earlier steering
 * and the response's previous element. Old blocks without that frontier retain their original request anchor.
 */
internal class TurnItems(
    val turnId: String,
) {
    internal val items = LinkedHashMap<String, JsonObject>()
    var status: TurnStatus? = null
        internal set
    var finalResponse: String = ""
        internal set
    var error: TurnError? = null
        internal set
    var completion: CompletionJson? = null
        internal set
    var usage: LoggedUsage? = null
        internal set

    /** The blocking question of a span that ended waiting for its answer. */
    var pending: String? = null
        internal set

    /** The spans folded into this: an entry of the window may begin after the turn's first span. */
    var firstSpan: Int = 0
        internal set
    var spans: Int = 0
        internal set

    internal var span: String? = null

    /** Where the open response's next block of text or thinking goes among [items]: after its previous element. */
    internal var anchor: Int = -1
    internal var openMessage: String? = null
    internal var question: String? = null
    internal val turnRequests = LinkedHashSet<Long>()
    internal val calls = LinkedHashMap<String, CallRef>()

    /** The items, in the order they started. */
    fun itemList(): List<JsonObject> = items.values.toList()

    /** Folds [record], a record of this turn's span; adds the ids of the items it started or changed to [changed]. */
    fun apply(record: LogRecord, blobs: BlobSource, changed: MutableCollection<String> = ArrayList()) {
        val type = record.recordType ?: return
        val step = Step(record, blobs, changed)
        when (type) {
            RecordType.RUN_STARTED -> started(record)
            RecordType.USER_MESSAGE -> step.userMessage(UserMessageRecord.decode(record, blobs))
            RecordType.INPUT_RECEIVED -> step.steering(InputReceivedRecord.decode(record, blobs))
            RecordType.MODEL_REQUEST -> if (ModelRequestRecord.decode(record, blobs).purpose == RequestPurpose.TURN) {
                step.closeMessage(null, ItemStatus.COMPLETED)
                turnRequests += record.seq
                anchor = items.size
            }
            RecordType.MODEL_BLOCK -> step.block(ModelBlockRecord.decode(record, blobs))
            RecordType.TOOL_CALL -> ToolCallRecord.decode(record, blobs).let { call ->
                if (call.request !in turnRequests) return@let
                calls[call.callId] = CallRef("${call.request}.${call.index + 1}", call.name, call.arguments)
                anchor = items.size
            }
            RecordType.TOOL_STARTED -> step.toolStarted(ToolStartedRecord.decode(record, blobs))
            RecordType.TOOL_RESULT -> step.toolResult(ToolResultRecord.decode(record, blobs))
            RecordType.APPROVAL_ASKED -> step.approvalAsked(ApprovalAskedRecord.decode(record, blobs))
            RecordType.APPROVAL_DECIDED -> step.approvalDecided(ApprovalDecidedRecord.decode(record, blobs))
            RecordType.QUESTION_ASKED -> step.questionAsked(QuestionAskedRecord.decode(record, blobs))
            RecordType.QUESTION_CLOSED -> step.questionClosed(QuestionClosedRecord.decode(record, blobs))
            RecordType.LOOP_NOTICE -> try {
                step.loopNotice(LoopNoticeRecord.decode(record, blobs))
            } catch (e: RuntimeException) {
                // D10: an unreadable ignorable display notice must not fail opening or folding the conversation.
                if (!record.ignorable) throw e
            }
            RecordType.MODEL_RETRY -> ModelRetryRecord.decode(record, blobs).let { retry ->
                step.invalidateRequest(retry.request)
                val attempt = retry.noticeAttempt ?: retry.attempt
                step.add(ItemJson.notice(record.seq.toString(), turnId, NoticeKind.RETRY, "Retry $attempt in ${retry.delayMs} ms",
                    NoticeDetails(attempt = attempt, delayMillis = retry.delayMs)))
            }
            RecordType.MODEL_RESPONSE -> ModelResponseRecord.decode(record, blobs).let { response ->
                if (response.request in turnRequests && response.usage != LoggedUsage()) usage = (usage ?: LoggedUsage()) + response.usage
            }
            // Side calls recorded in the turn's span count with its requests (a recorded turn's, a call's own model calls).
            RecordType.USAGE_RECORDED -> UsageRecordedRecord.decode(record, blobs).usage.let { side ->
                if (side != LoggedUsage()) usage = (usage ?: LoggedUsage()) + side
            }
            RecordType.RUN_FINISHED -> RunFinishedRecord.decode(record, blobs).let {
                step.end(it.status, it.finalResponse, it.error, it.completion, record.seq)
            }
            else -> Unit
        }
    }

    /**
     * Ends the open span as a `run.finished` with [status], [finalResponse] and [error] at [seq] would, for a turn whose
     * end could not be logged; null [seq] adds no answer item.
     */
    fun end(
        status: TurnStatus,
        finalResponse: String,
        error: TurnError?,
        changed: MutableCollection<String> = ArrayList(),
        completion: CompletionJson? = null,
    ) {
        Step(null, BlobSource.NONE, changed).end(status, finalResponse, error, completion, seq = null)
    }

    private fun started(record: LogRecord) {
        // Retrying a turn whose previous span died before any MODEL_REQUEST replaces that empty attempt's items.
        if (spans > 0 && turnRequests.isEmpty()) items.clear()
        spans++
        span = record.span
        status = null
        finalResponse = ""
        error = null
        completion = null
        pending = null
        openMessage = null
        question = null
        anchor = -1
        turnRequests.clear()
        calls.clear()
    }

    /** One record's fold, with what it changed. */
    private inner class Step(
        val record: LogRecord?,
        val blobs: BlobSource,
        val changed: MutableCollection<String>,
    ) {
        val seq: Long get() = checkNotNull(record).seq

        fun add(item: JsonObject) {
            val id = ItemJson.id(item)
            items[id] = item
            changed += id
        }

        /** [item], a block that streamed, at the place its first delta had ([anchor]); the next block goes after it. */
        fun addStreamed(item: JsonObject) {
            val at = anchor.coerceIn(0, items.size)
            val entries = items.entries.map { it.key to it.value }
            items.clear()
            entries.take(at).forEach { (key, value) -> items[key] = value }
            add(item)
            entries.drop(at).forEach { (key, value) -> items[key] = value }
            anchor = at + 1
        }

        fun replace(id: String, vararg changes: Pair<String, kotlinx.serialization.json.JsonElement?>) {
            val item = items[id] ?: return
            items[id] = ItemJson.with(item, *changes)
            changed += id
        }

        /** Discards provisional text/reasoning blocks emitted by a failed [request] before retrying it. */
        fun invalidateRequest(request: Long) {
            val prefix = "$request."
            val removed = items.entries
                .filter { (id, item) -> id.startsWith(prefix) && (ItemJson.kind(item) == "agent" || ItemJson.kind(item) == "reasoning") }
                .map { it.key }
            removed.forEach(items::remove)
            if (openMessage?.startsWith(prefix) == true) openMessage = null
            if (anchor >= 0) anchor = anchor.coerceAtMost(items.size)
        }

        fun userMessage(message: UserMessageRecord) {
            add(ItemJson.user(seq.toString(), turnId, message.inputParts(), steer = false, requestId = null, shown = message.shown))
        }

        fun steering(input: InputReceivedRecord) {
            add(ItemJson.user(seq.toString(), turnId, listOf(InputPart.Text(input.text)), steer = true, requestId = input.requestId, shown = input.shown))
        }

        fun block(block: ModelBlockRecord) {
            if (block.request !in turnRequests) return
            block.startedAfter?.let { before ->
                require(before in block.request until seq) { "A block starts after an earlier record of its response." }
                val received = items.values.indexOfLast { item ->
                    ItemJson.kind(item) == "user" && item["steer"] == JsonPrimitive(true) &&
                        (ItemJson.id(item).toLongOrNull() ?: Long.MAX_VALUE) <= before
                }
                anchor = maxOf(anchor, received + 1)
            }
            val id = "${block.request}.${block.index + 1}"
            when (block.kind) {
                BlockKind.TEXT -> if (!block.text.isNullOrEmpty()) {
                    closeMessage(null, ItemStatus.COMPLETED)
                    addStreamed(ItemJson.agent(id, turnId, block.text, MessagePhase.COMMENTARY, ItemStatus.IN_PROGRESS))
                    openMessage = id
                }
                BlockKind.REASONING -> if (!block.text.isNullOrEmpty()) {
                    closeMessage(null, ItemStatus.COMPLETED)
                    addStreamed(ItemJson.reasoning(id, turnId, block.text))
                }
                BlockKind.SEARCH -> block.search?.let {
                    add(ItemJson.search(id, turnId, it.provider, it.query, it.results))
                    anchor = items.size
                }
            }
        }

        /** The item of call [callId]: started now with [name] and [arguments] when it has none. */
        fun toolItem(callId: String, name: String, arguments: String?): String {
            val ref = calls[callId]
            if (ref != null && ref.itemId in items) return ref.itemId
            closeMessage(null, ItemStatus.COMPLETED)
            val id = ref?.itemId ?: seq.toString()
            add(ItemJson.tool(id, turnId, name, arguments ?: ref?.arguments ?: "{}"))
            if (ref == null) calls[callId] = CallRef(id, name, arguments ?: "{}")
            return id
        }

        fun toolStarted(started: ToolStartedRecord) {
            val id = toolItem(started.callId, started.name, started.arguments)
            val arguments = started.arguments ?: calls[started.callId]?.arguments
            replace(
                id, "tool" to JsonPrimitive(started.name), "source" to JsonPrimitive(ItemJson.toolSource(started.name).name),
                "arguments" to arguments?.let(::JsonPrimitive), "approvedBy" to started.approvedBy?.name?.let(::JsonPrimitive),
            )
        }

        fun toolResult(result: ToolResultRecord) {
            if (result.name == "web_search") {
                val data = runCatching { Json.parseToJsonElement(result.content) as? JsonObject }.getOrNull()
                if (data?.get("hosted") == JsonPrimitive(true)) {
                    val id = calls[result.callId]?.itemId ?: seq.toString()
                    add(ItemJson.search(id, turnId, "hosted", data.text("query").orEmpty(), null))
                    return
                }
            }
            val id = toolItem(result.callId, result.name, null)
            val item = items.getValue(id)
            if (ItemJson.status(item) != ItemStatus.IN_PROGRESS) return
            replace(
                id, "status" to JsonPrimitive(resultStatus(result.content).name), "output" to JsonPrimitive(result.content),
                "network" to result.network?.let(ItemJson::network),
            )
            result.file?.let { add(ItemJson.file("$seq.1", turnId, it.path, it.added, it.removed, result.name)) }
        }

        fun approvalAsked(asked: ApprovalAskedRecord) {
            toolItem(asked.callId, asked.tool, asked.arguments)
            closeMessage(null, ItemStatus.COMPLETED)
            add(ItemJson.approval(seq.toString(), turnId, asked.tool, asked.arguments, asked.domain ?: INVALID_DOMAIN, asked.reason, asked.expiresAt, asked.alwaysAsk))
        }

        fun approvalDecided(decided: ApprovalDecidedRecord) {
            val id = decided.asked?.toString() ?: return
            val item = items[id] ?: return
            if (ItemJson.status(item) != ItemStatus.IN_PROGRESS) return
            val state = when (decided.state) {
                ApprovalDecision.APPROVED -> ApprovalState.APPROVED
                ApprovalDecision.DENIED -> ApprovalState.DENIED
                ApprovalDecision.EXPIRED -> ApprovalState.EXPIRED
                ApprovalDecision.CANCELLED -> ApprovalState.CANCELLED
            }
            val status = if (state == ApprovalState.APPROVED) ItemStatus.COMPLETED else ItemStatus.DECLINED
            replace(id, "status" to JsonPrimitive(status.name), "state" to JsonPrimitive(state.name))
        }

        fun questionAsked(asked: QuestionAskedRecord) {
            val id = asked.item ?: seq.toString()
            if (!asked.async) {
                closeMessage(null, ItemStatus.COMPLETED)
                question = id
                add(ItemJson.agent("$seq.1", turnId, asked.text, MessagePhase.COMMENTARY, ItemStatus.COMPLETED))
            }
            add(ItemJson.question(id, turnId, asked.text, asked.choices, asked.async, asked.expiresAt))
        }

        fun questionClosed(closed: QuestionClosedRecord) {
            val id = closed.question.toString()
            val item = items[id] ?: return
            if (ItemJson.status(item) != ItemStatus.IN_PROGRESS) return
            val status = if (closed.by == QuestionClosedBy.ANSWER) ItemStatus.COMPLETED else ItemStatus.DECLINED
            replace(id, "status" to JsonPrimitive(status.name))
        }

        fun loopNotice(notice: LoopNoticeRecord) {
            val details = notice.details
            val id = seq.toString()
            when (notice.kind) {
                LoopNoticeKind.BUDGET_LOW -> {
                    val rounds = details.long("roundsRemaining")?.toInt()
                    val calls = details.long("toolCallsRemaining")?.toInt()
                    add(ItemJson.notice(id, turnId, NoticeKind.BUDGET_LOW, "$rounds rounds, $calls tool calls remaining",
                        NoticeDetails(roundsRemaining = rounds, toolCallsRemaining = calls)))
                }
                LoopNoticeKind.COMPACTION -> {
                    val before = details.long("beforeMessageCount")?.toInt()
                    val after = details.long("afterMessageCount")?.toInt()
                    add(ItemJson.notice(id, turnId, NoticeKind.COMPACTION, "History compacted from $before to $after messages",
                        NoticeDetails(beforeMessageCount = before, afterMessageCount = after)))
                }
                LoopNoticeKind.WORKSPACE_CHANGED -> {
                    val workspace = details.text("workspaceId").orEmpty()
                    add(ItemJson.notice(id, turnId, NoticeKind.WORKSPACE_CHANGED, workspace, NoticeDetails(workspaceId = workspace)))
                }
                else -> Unit
            }
        }

        /**
         * The open message closes ([status]): when it is the [final] answer (the same text, or no answer text), as the
         * final answer, else as commentary. Nothing for no open message.
         */
        fun closeMessage(final: String?, status: ItemStatus): Boolean {
            val id = openMessage ?: return false
            openMessage = null
            val text = items[id]?.text("text").orEmpty()
            val isFinal = final != null && (text.trim() == final.trim() || final.isEmpty())
            replace(
                id, "text" to JsonPrimitive(if (isFinal && final.isNotEmpty()) final else text),
                "phase" to JsonPrimitive(if (isFinal) MessagePhase.FINAL.name else MessagePhase.COMMENTARY.name),
                "status" to JsonPrimitive(status.name),
            )
            return isFinal
        }

        /** The span ends: the answer, then what is still open closes as 0.5 closed it. */
        fun end(status: TurnStatus, finalResponse: String, error: TurnError?, completion: CompletionJson?, seq: Long?) {
            val failed = status == TurnStatus.FAILED || status == TurnStatus.INTERRUPTED
            if (status == TurnStatus.COMPLETED) {
                val isFinal = closeMessage(finalResponse, ItemStatus.COMPLETED)
                if (!isFinal && finalResponse.isNotEmpty() && seq != null) {
                    add(ItemJson.agent("$seq.1", turnId, finalResponse, MessagePhase.FINAL, ItemStatus.COMPLETED))
                }
            } else {
                closeMessage(null, if (failed) ItemStatus.FAILED else ItemStatus.COMPLETED)
            }
            closeOpen(if (failed) ItemStatus.FAILED else ItemStatus.COMPLETED)
            this@TurnItems.status = status
            this@TurnItems.finalResponse = finalResponse
            this@TurnItems.error = error
            this@TurnItems.completion = completion
            pending = question.takeIf { status == TurnStatus.WAITING_FOR_ANSWER }
            span = null
            question = null
            anchor = -1
            turnRequests.clear()
            calls.clear()
        }

        private fun closeOpen(status: ItemStatus) {
            for ((id, item) in items.entries.toList()) {
                if (ItemJson.status(item) != ItemStatus.IN_PROGRESS) continue
                when (ItemJson.kind(item)) {
                    "tool" -> replace(id, "status" to JsonPrimitive(ItemStatus.FAILED.name))
                    "question" -> replace(id, "status" to JsonPrimitive(ItemStatus.DECLINED.name))
                    "approval" -> replace(
                        id, "status" to JsonPrimitive(ItemStatus.DECLINED.name),
                        "state" to JsonPrimitive(if (item.text("state") == ApprovalState.PENDING.name) ApprovalState.CANCELLED.name else item.text("state")),
                    )
                    else -> replace(id, "status" to JsonPrimitive(status.name))
                }
            }
        }
    }

    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

    companion object : Shape<TurnItems>() {
        /** What an approval of a web fetch with no valid address names as its area, as the live approval does. */
        const val INVALID_DOMAIN = "web_fetch:invalid"

        private val turnId = required("turnId", Values.STRING)
        private val items = optionalList("items", Values.JSON_OBJECT)
        private val status = optional("status", Values.enum<TurnStatus>())
        private val finalResponse = required("finalResponse", Values.STRING)
        private val error = optional("error", ErrorShape.asValue)
        private val completion = optional("completion", CompletionJson.asValue)
        private val usage = optional("usage", LoggedUsage.asValue)
        private val pending = optional("pending", Values.STRING)
        private val firstSpan = required("firstSpan", Values.INT)
        private val spans = required("spans", Values.INT)
        private val span = optional("span", Values.STRING)
        private val anchor = required("anchor", Values.INT)
        private val openMessage = optional("openMessage", Values.STRING)
        private val question = optional("question", Values.STRING)
        private val turnRequests = optionalList("turnRequests", Values.LONG)
        private val calls = optionalMap("calls", CallRef.asValue)

        override fun write(value: TurnItems, out: FieldWriter) {
            out[turnId] = value.turnId
            out[items] = value.items.values.toList()
            out[status] = value.status
            out[finalResponse] = value.finalResponse
            out[error] = value.error
            out[completion] = value.completion
            out[usage] = value.usage
            out[pending] = value.pending
            out[firstSpan] = value.firstSpan
            out[spans] = value.spans
            out[span] = value.span
            out[anchor] = value.anchor
            out[openMessage] = value.openMessage
            out[question] = value.question
            out[turnRequests] = value.turnRequests.toList()
            out[calls] = value.calls
        }

        override fun read(fields: FieldReader) = TurnItems(fields[turnId]).apply {
            fields[this@Companion.items].forEach { items[ItemJson.id(it)] = it }
            status = fields[this@Companion.status]
            finalResponse = fields[this@Companion.finalResponse]
            error = fields[this@Companion.error]
            completion = fields[this@Companion.completion]
            usage = fields[this@Companion.usage]
            pending = fields[this@Companion.pending]
            firstSpan = fields[this@Companion.firstSpan]
            spans = fields[this@Companion.spans]
            span = fields[this@Companion.span]
            anchor = fields[this@Companion.anchor]
            openMessage = fields[this@Companion.openMessage]
            question = fields[this@Companion.question]
            turnRequests += fields[this@Companion.turnRequests]
            calls.putAll(fields[this@Companion.calls])
        }

        /** A turn's items as 0.5 marked a tool's result: declined by a gate or the person, failed, or done. */
        fun resultStatus(output: String): ItemStatus {
            val root = try {
                Json.parseToJsonElement(output) as? JsonObject
            } catch (_: IllegalArgumentException) {
                null
            }
            val code = (root?.get("code") as? JsonPrimitive)?.content
            if (code in DECLINED_CODES) return ItemStatus.DECLINED
            val ok = (root?.get("ok") as? JsonPrimitive)?.content
            return if (ok == "false") ItemStatus.FAILED else ItemStatus.COMPLETED
        }

        private val DECLINED_CODES = setOf("CONFIRMATION_DENIED", "CONFIRMATION_EXPIRED", "POLICY_DENIED", "HOOK_DENIED")
    }
}

internal operator fun LoggedUsage.plus(other: LoggedUsage) = LoggedUsage(
    input + other.input, output + other.output, reasoning + other.reasoning, cacheRead + other.cacheRead, cacheWrite + other.cacheWrite,
)
