@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log.projections

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.Question
import cc.noharry.agent.ThreadOption
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.ThreadStatus
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.FoldContext
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.Projection
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.records.ApprovalAskedRecord
import cc.noharry.agent.runtime.log.records.ApprovalDecidedRecord
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.FieldReader
import cc.noharry.agent.runtime.log.records.FieldWriter
import cc.noharry.agent.runtime.log.records.ParentRef
import cc.noharry.agent.runtime.log.records.QuestionAskedRecord
import cc.noharry.agent.runtime.log.records.QuestionClosedRecord
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.Shape
import cc.noharry.agent.runtime.log.records.ThreadCreatedRecord
import cc.noharry.agent.runtime.log.records.ThreadOptionsJson
import cc.noharry.agent.runtime.log.records.ThreadOptionsRecord
import cc.noharry.agent.runtime.log.records.ThreadOrigin
import cc.noharry.agent.runtime.log.records.ThreadTitleRecord
import cc.noharry.agent.runtime.log.records.ThreadVisibilityRecord
import cc.noharry.agent.runtime.log.records.Values
import cc.noharry.agent.runtime.log.records.SubagentSpawnedRecord
import cc.noharry.agent.runtime.log.records.SubagentDeliveredRecord
import cc.noharry.agent.runtime.log.records.DeliveredVia
import cc.noharry.agent.runtime.log.records.ToolResultRecord
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * A blocking question the thread waits on, or one asked in the open span: its `question.asked` seq, its item id (the
 * seq, or an imported question's old id), the turn that asked it, and what it asks.
 */
internal data class PendingQuestion(
    val seq: Long,
    val id: String,
    val turnId: String?,
    val text: String,
    val choices: List<String>,
    val expiresAt: Long?,
) {
    /** The question as the thread API shows it. */
    fun toQuestion(): Question = Question(id, turnId.orEmpty(), text, choices, async = false, expiresAt = expiresAt, status = ItemStatus.COMPLETED)

    companion object : Shape<PendingQuestion>() {
        private val seq = required("seq", Values.LONG)
        private val id = required("id", Values.STRING)
        private val turnId = optional("turnId", Values.STRING)
        private val text = required("text", Values.STRING)
        private val choices = list("choices", Values.STRING)
        private val expiresAt = optional("expiresAt", Values.LONG)

        override fun write(value: PendingQuestion, out: FieldWriter) {
            out[seq] = value.seq
            out[id] = value.id
            out[turnId] = value.turnId
            out[text] = value.text
            out[choices] = value.choices
            out[expiresAt] = value.expiresAt
        }

        override fun read(fields: FieldReader) =
            PendingQuestion(fields[seq], fields[id], fields[turnId], fields[text], fields[choices], fields[expiresAt])
    }
}

/** The last turn that ended: its id, its kind ([tag]), its end, and the completion outcome its run recorded. */
internal data class LastTurn(
    val turnId: String,
    val tag: String?,
    val status: TurnStatus,
    val finalResponse: String,
    val outcome: RuntimeCompletionOutcome?,
) {
    companion object : Shape<LastTurn>() {
        private val turnId = required("turnId", Values.STRING)
        private val tag = optional("tag", Values.STRING)
        private val status = required("status", Values.enum<TurnStatus>())
        private val finalResponse = required("finalResponse", Values.STRING)
        private val outcome = optional("outcome", Values.enum<RuntimeCompletionOutcome>())

        override fun write(value: LastTurn, out: FieldWriter) {
            out[turnId] = value.turnId
            out[tag] = value.tag
            out[status] = value.status
            out[finalResponse] = value.finalResponse
            out[outcome] = value.outcome
        }

        override fun read(fields: FieldReader) = LastTurn(fields[turnId], fields[tag], fields[status], fields[finalResponse], fields[outcome])
    }
}

/**
 * P3's state, changed in place and read under the log's lock (`docs/design/log-as-source-detail.md` 3.3): the thread's
 * identity and times, its options (`thread.created`, then each `thread.options`), its title, the open span and the
 * approvals it waits on, its turns, the blocking question it waits on, its remembered areas and its last turn.
 * [updatedAt] is the time of the last record that is not a fact, a diagnostic, an edit of the model's history or
 * repair's own `log.repaired`: an imported thread keeps 0.5's time when repair closes what its history left open.
 */
internal class ThreadState {
    var id: String = ""
        internal set
    var createdAt: Long = 0
        internal set
    var updatedAt: Long = 0
        internal set
    var origin: ThreadOrigin = ThreadOrigin.USER
        internal set
    var hidden: Boolean = false
        internal set
    var parent: ParentRef? = null
        internal set
    var title: String? = null
        internal set
    var options: ThreadOptionsJson = ThreadOptionsJson(approvalPolicy = ApprovalPolicy.ASK)
        internal set

    /** The open span and its turn, while one is open. */
    var openSpan: String? = null
        internal set
    var openTurn: String? = null
        internal set

    /** The open span's tag (`run.started.tag`). */
    internal var openTag: String? = null

    /** The approvals the open span asked and has not decided: `approval.asked` seq to its call. */
    internal val openApprovals = LinkedHashMap<Long, String>()

    /** The thread's turns, in the order they first ran or were imported. */
    internal val turnIdList = ArrayList<String>()
    private val turnIdSet = HashSet<String>()

    /** The blocking question the thread waits on: asked by a turn that ended waiting for it, or imported. */
    var pending: PendingQuestion? = null
        internal set

    /** The blocking question the open span asked; the thread waits on it once the span ends waiting for an answer. */
    internal var spanQuestion: PendingQuestion? = null

    internal val remembered = LinkedHashSet<String>()

    var lastTurn: LastTurn? = null
        internal set

    internal val undeliveredChildren = LinkedHashSet<String>()
    internal val childDeliveryClaims = LinkedHashMap<String, SubagentDeliveryClaim>()
    val pendingChildReports: Int get() = undeliveredChildren.size

    val turnIds: List<String> get() = turnIdList.toList()
    val turnCount: Int get() = turnIdList.size
    val rememberedDomains: Set<String> get() = LinkedHashSet(remembered)

    /** Where the thread stands, as its log says: running while a span is open, else waiting for its question or idle. */
    val status: ThreadStatus
        get() = when {
            openSpan != null && openApprovals.isNotEmpty() -> ThreadStatus.WAITING_FOR_APPROVAL
            openSpan != null -> ThreadStatus.RUNNING
            pending != null -> ThreadStatus.WAITING_FOR_ANSWER
            else -> ThreadStatus.IDLE
        }

    /** The options as the thread API carries them. */
    fun threadOptions(): ThreadOptions = ThreadOptions(
        threadId = id,
        model = options.model,
        workspace = options.workspace,
        scene = options.scene,
        instructions = options.instructions,
        approvalPolicy = options.approvalPolicy,
    )

    internal fun addTurn(turnId: String) {
        if (turnIdSet.add(turnId)) turnIdList += turnId
    }
}

/**
 * P3, the thread's state (`docs/design/log-as-source-detail.md` 3.3): what `*.thread.json` and `*.attempts.json` kept,
 * from `thread.*`, `run.*`, `question.*`, `approval.*` and `import.turn`. Read by the thread API (status, the pending
 * question, remembered areas, options) and, through its index rows (P5, [cc.noharry.agent.runtime.log.ThreadIndex]), by
 * `listThreads`.
 */
internal object ThreadProjection : Projection<ThreadState> {
    override val id: String = "thread"
    override val version: Int = 5

    private val SKIPPED_FOR_TIME = setOf(
        RecordType.FACT,
        RecordType.DIAG,
        RecordType.LOOP_NOTICE,
        RecordType.LOG_REPAIRED,
        RecordType.HISTORY_EDIT,
        RecordType.THREAD_OPTIONS,
        RecordType.THREAD_VISIBILITY,
    )

    override fun initial(): ThreadState = ThreadState()

    override fun apply(state: ThreadState, record: LogRecord, ctx: FoldContext): ThreadState {
        val type = record.recordType ?: return state
        val refresh = record.span == null && type in setOf(RecordType.QUESTION_ASKED, RecordType.QUESTION_CLOSED, RecordType.APPROVAL_DECIDED)
        if (type !in SKIPPED_FOR_TIME && !refresh) state.updatedAt = record.at
        val blobs = BlobSource { ctx.blob(it) }
        when (type) {
            RecordType.LOG_REPAIRED -> cc.noharry.agent.runtime.log.records.LogRepairedRecord.decode(record, blobs).activityAt?.let { state.updatedAt = it }
            RecordType.THREAD_CREATED -> created(state, ThreadCreatedRecord.decode(record, blobs))
            RecordType.THREAD_OPTIONS -> options(state, ThreadOptionsRecord.decode(record, blobs))
            RecordType.THREAD_TITLE -> state.title = ThreadTitleRecord.decode(record, blobs).title
            RecordType.THREAD_VISIBILITY -> state.hidden = ThreadVisibilityRecord.decode(record, blobs).hidden
            RecordType.SUBAGENT_SPAWNED -> state.undeliveredChildren += SubagentSpawnedRecord.decode(record, blobs).child
            RecordType.SUBAGENT_DELIVERED -> childDelivery(state, record, SubagentDeliveredRecord.decode(record, blobs))
            RecordType.TOOL_RESULT -> if (state.childDeliveryClaims.isNotEmpty()) childReceipt(state, record, ToolResultRecord.decode(record, blobs))
            RecordType.RUN_STARTED -> started(state, record, RunStartedRecord.decode(record, blobs))
            RecordType.RUN_FINISHED -> {
                state.childDeliveryClaims.entries.removeAll { it.value.span == record.span }
                if (record.span != null && record.span == state.openSpan) finished(state, RunFinishedRecord.decode(record, blobs))
            }
            RecordType.QUESTION_ASKED -> asked(state, record, QuestionAskedRecord.decode(record, blobs))
            RecordType.QUESTION_CLOSED -> {
                val question = QuestionClosedRecord.decode(record, blobs).question
                if (state.pending?.seq == question) state.pending = null
                if (state.spanQuestion?.seq == question) state.spanQuestion = null
            }
            RecordType.APPROVAL_ASKED -> if (record.span != null && record.span == state.openSpan) {
                state.openApprovals[record.seq] = ApprovalAskedRecord.decode(record, blobs).callId
            }
            RecordType.APPROVAL_DECIDED -> {
                val decided = ApprovalDecidedRecord.decode(record, blobs)
                decided.asked?.let(state.openApprovals::remove)
                decided.remember?.let(state.remembered::add)
            }
            else -> Unit
        }
        return state
    }

    private fun childDelivery(state: ThreadState, record: LogRecord, delivery: SubagentDeliveredRecord) {
        val call = delivery.callId?.takeIf { it.isNotBlank() }
        if (delivery.via == DeliveredVia.WAIT_AGENT && call != null) {
            val claim = SubagentDeliveryClaim(record.span, call, delivery.children)
            state.childDeliveryClaims[claim.key] = claim
        } else state.undeliveredChildren.removeAll(delivery.children.toSet())
    }

    private fun childReceipt(state: ThreadState, record: LogRecord, result: ToolResultRecord) {
        val claim = state.childDeliveryClaims.remove(SubagentDeliveryClaim.key(record.span, result.callId)) ?: return
        if (SubagentDeliveryClaim.isReceipt(result)) state.undeliveredChildren.removeAll(claim.children.toSet())
    }

    private fun created(state: ThreadState, created: ThreadCreatedRecord) {
        state.id = created.id
        state.createdAt = created.createdAt
        state.origin = created.origin
        state.hidden = created.origin == ThreadOrigin.EXTERNAL
        state.parent = created.parent
        state.options = created.options
    }

    private fun options(state: ThreadState, change: ThreadOptionsRecord) {
        val old = state.options
        val set = change.set
        state.options = ThreadOptionsJson(
            model = set.model ?: old.model.takeUnless { ThreadOption.MODEL in change.reset },
            workspace = set.workspace ?: old.workspace.takeUnless { ThreadOption.WORKSPACE in change.reset },
            scene = set.scene ?: old.scene.takeUnless { ThreadOption.SCENE in change.reset },
            instructions = set.instructions ?: old.instructions.takeUnless { ThreadOption.INSTRUCTIONS in change.reset },
            approvalPolicy = set.approvalPolicy ?: old.approvalPolicy,
        )
    }

    private fun started(state: ThreadState, record: LogRecord, started: RunStartedRecord) {
        state.openSpan = record.span ?: return
        state.openTurn = record.turn
        state.openTag = started.tag
        state.openApprovals.clear()
        state.spanQuestion = null
        record.turn?.let(state::addTurn)
    }

    private fun finished(state: ThreadState, finished: RunFinishedRecord) {
        if (finished.status == TurnStatus.WAITING_FOR_ANSWER) state.spanQuestion?.let { state.pending = it }
        state.openTurn?.let { turnId ->
            state.lastTurn = LastTurn(turnId, state.openTag, finished.status, finished.finalResponse, finished.completion?.outcome)
        }
        state.openSpan = null
        state.openTurn = null
        state.openTag = null
        state.openApprovals.clear()
        state.spanQuestion = null
    }

    /** A blocking question: the open span's, or one asked outside any span. */
    private fun asked(state: ThreadState, record: LogRecord, asked: QuestionAskedRecord) {
        if (asked.async) return
        val id = asked.item ?: record.seq.toString()
        if (record.span != null && record.span == state.openSpan) {
            state.spanQuestion = PendingQuestion(record.seq, id, record.turn, asked.text, asked.choices, asked.expiresAt)
        } else if (record.span == null) {
            state.pending = PendingQuestion(record.seq, id, state.lastTurn?.turnId, asked.text, asked.choices, asked.expiresAt)
        }
    }

    override fun encode(state: ThreadState): JsonElement = StateShape.encode(state)

    override fun decode(json: JsonElement): ThreadState =
        StateShape.decode(json as? JsonObject ?: throw RecordFormatException("a thread state is an object"))

    private object ApprovalShape : Shape<Pair<Long, String>>() {
        private val asked = required("asked", Values.LONG)
        private val callId = required("callId", Values.STRING)

        override fun write(value: Pair<Long, String>, out: FieldWriter) {
            out[asked] = value.first
            out[callId] = value.second
        }

        override fun read(fields: FieldReader) = fields[asked] to fields[callId]
    }

    private object StateShape : Shape<ThreadState>() {
        private val id = required("id", Values.STRING)
        private val createdAt = required("createdAt", Values.LONG)
        private val updatedAt = required("updatedAt", Values.LONG)
        private val origin = required("origin", Values.enum<ThreadOrigin>())
        private val hidden = flag("hidden")
        private val parent = optional("parent", ParentRef.asValue)
        private val title = optional("title", Values.STRING)
        private val options = required("options", ThreadOptionsJson.asValue)
        private val openSpan = optional("openSpan", Values.STRING)
        private val openTurn = optional("openTurn", Values.STRING)
        private val openTag = optional("openTag", Values.STRING)
        private val openApprovals = optionalList("openApprovals", ApprovalShape.asValue)
        private val turnIds = optionalList("turnIds", Values.STRING)
        private val pending = optional("pending", PendingQuestion.asValue)
        private val spanQuestion = optional("spanQuestion", PendingQuestion.asValue)
        private val remembered = optionalList("remembered", Values.STRING)
        private val lastTurn = optional("lastTurn", LastTurn.asValue)
        private val undeliveredChildren = optionalList("undeliveredChildren", Values.STRING)
        private val childDeliveryClaims = optionalList("childDeliveryClaims", SubagentDeliveryClaim.asValue)

        override fun write(value: ThreadState, out: FieldWriter) {
            out[id] = value.id
            out[createdAt] = value.createdAt
            out[updatedAt] = value.updatedAt
            out[origin] = value.origin
            out[hidden] = value.hidden
            out[parent] = value.parent
            out[title] = value.title
            out[options] = value.options
            out[openSpan] = value.openSpan
            out[openTurn] = value.openTurn
            out[openTag] = value.openTag
            out[openApprovals] = value.openApprovals.entries.map { it.key to it.value }
            out[turnIds] = value.turnIdList
            out[pending] = value.pending
            out[spanQuestion] = value.spanQuestion
            out[remembered] = value.remembered.toList()
            out[lastTurn] = value.lastTurn
            out[undeliveredChildren] = value.undeliveredChildren.toList()
            out[childDeliveryClaims] = value.childDeliveryClaims.values.toList()
        }

        override fun read(fields: FieldReader) = ThreadState().apply {
            id = fields[this@StateShape.id]
            createdAt = fields[this@StateShape.createdAt]
            updatedAt = fields[this@StateShape.updatedAt]
            origin = fields[this@StateShape.origin]
            hidden = fields[this@StateShape.hidden]
            parent = fields[this@StateShape.parent]
            title = fields[this@StateShape.title]
            options = fields[this@StateShape.options]
            openSpan = fields[this@StateShape.openSpan]
            openTurn = fields[this@StateShape.openTurn]
            openTag = fields[this@StateShape.openTag]
            fields[this@StateShape.openApprovals].forEach { (asked, callId) -> openApprovals[asked] = callId }
            fields[this@StateShape.turnIds].forEach(::addTurn)
            pending = fields[this@StateShape.pending]
            spanQuestion = fields[this@StateShape.spanQuestion]
            remembered += fields[this@StateShape.remembered]
            lastTurn = fields[this@StateShape.lastTurn]
            undeliveredChildren.addAll(fields[this@StateShape.undeliveredChildren])
            fields[this@StateShape.childDeliveryClaims].forEach { childDeliveryClaims[it.key] = it }
        }
    }
}
