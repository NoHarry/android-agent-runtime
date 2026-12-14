package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.kernel.core.context.TodoStatus
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.spi.RuntimeActionStatus
import cc.noharry.agent.spi.RuntimeCommitStatus
import kotlinx.serialization.json.JsonObject

// Interaction and loop records (`docs/design/log-as-source-detail.md` 1.12, Interaction and Loop).

/**
 * `question.asked`: `ask` or `ask_async`; [expiresAt] in epoch ms. [item] is the item id a question imported from 0.5
 * had (8.2), which its item keeps; absent otherwise.
 */
internal data class QuestionAskedRecord(
    val callId: String? = null,
    val text: String,
    val choices: List<String>,
    val async: Boolean,
    val expiresAt: Long? = null,
    val item: String? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.QUESTION_ASKED

    companion object : RecordCodec<QuestionAskedRecord>(RecordType.QUESTION_ASKED) {
        private val callId = optional("callId", Values.STRING)
        private val text = required("text", Values.STRING)
        private val choices = list("choices", Values.STRING)
        private val async = required("async", Values.BOOLEAN)
        private val expiresAt = optional("expiresAt", Values.LONG)
        private val item = optional("item", Values.STRING)

        override fun write(value: QuestionAskedRecord, out: FieldWriter) {
            out[callId] = value.callId
            out[text] = value.text
            out[choices] = value.choices
            out[async] = value.async
            out[expiresAt] = value.expiresAt
            out[item] = value.item
        }

        override fun read(fields: FieldReader) =
            QuestionAskedRecord(fields[callId], fields[text], fields[choices], fields[async], fields[expiresAt], fields[item])
    }
}

internal enum class QuestionClosedBy { ANSWER, EXPIRED, CANCELLED, PROCESS_ENDED }

/** `question.closed`: the question asked at seq [question] closed; [answer] is the seq of its answer. */
internal data class QuestionClosedRecord(val question: Long, val by: QuestionClosedBy, val answer: Long? = null) : RecordPayload {
    override val type: RecordType get() = RecordType.QUESTION_CLOSED

    companion object : RecordCodec<QuestionClosedRecord>(RecordType.QUESTION_CLOSED) {
        private val question = required("question", Values.LONG)
        private val by = required("by", Values.enum<QuestionClosedBy>())
        private val answer = optional("answer", Values.LONG)

        override fun write(value: QuestionClosedRecord, out: FieldWriter) {
            out[question] = value.question
            out[by] = value.by
            out[answer] = value.answer
        }

        override fun read(fields: FieldReader) = QuestionClosedRecord(fields[question], fields[by], fields[answer])
    }
}

/** `approval.asked`: an approval gate that has to ask; [policy] is the policy in force, [expiresAt] in epoch ms. */
internal data class ApprovalAskedRecord(
    val callId: String,
    val tool: String,
    val arguments: String,
    val domain: String? = null,
    val reason: String,
    val alwaysAsk: Boolean,
    val policy: ApprovalPolicy,
    val expiresAt: Long,
) : RecordPayload {
    override val type: RecordType get() = RecordType.APPROVAL_ASKED

    companion object : RecordCodec<ApprovalAskedRecord>(RecordType.APPROVAL_ASKED) {
        private val callId = required("callId", Values.STRING)
        private val tool = required("tool", Values.STRING)
        private val arguments = required("arguments", Values.STRING)
        private val domain = optional("domain", Values.STRING)
        private val reason = required("reason", Values.STRING)
        private val alwaysAsk = required("alwaysAsk", Values.BOOLEAN)
        private val policy = required("policy", Values.enum<ApprovalPolicy>())
        private val expiresAt = required("expiresAt", Values.LONG)

        override fun write(value: ApprovalAskedRecord, out: FieldWriter) {
            out[callId] = value.callId
            out[tool] = value.tool
            out[arguments] = value.arguments
            out[domain] = value.domain
            out[reason] = value.reason
            out[alwaysAsk] = value.alwaysAsk
            out[policy] = value.policy
            out[expiresAt] = value.expiresAt
        }

        override fun read(fields: FieldReader) = ApprovalAskedRecord(
            fields[callId], fields[tool], fields[arguments], fields[domain], fields[reason], fields[alwaysAsk], fields[policy],
            fields[expiresAt],
        )
    }
}

internal enum class ApprovalDecision { APPROVED, DENIED, EXPIRED, CANCELLED }

internal enum class DecidedBy { USER, REMEMBERED, AUTOMATIC, POLICY, EXPIRY, PROCESS_ENDED }

internal enum class ApprovalScope { ONCE, THREAD }

/**
 * `approval.decided`: every decision, those made without asking included. [asked] is the seq of the ask; [callId] is
 * absent only for an imported remembered domain; [remember] the domain remembered; [policy] the approval policy in
 * force when it was decided (a turn's policy may change while it waits).
 */
internal data class ApprovalDecidedRecord(
    val asked: Long? = null,
    val callId: String? = null,
    val state: ApprovalDecision,
    val by: DecidedBy,
    val scope: ApprovalScope? = null,
    val remember: String? = null,
    val reason: String? = null,
    val policy: ApprovalPolicy? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.APPROVAL_DECIDED

    companion object : RecordCodec<ApprovalDecidedRecord>(RecordType.APPROVAL_DECIDED) {
        private val asked = optional("asked", Values.LONG)
        private val callId = optional("callId", Values.STRING)
        private val state = required("state", Values.enum<ApprovalDecision>())
        private val by = required("by", Values.enum<DecidedBy>())
        private val scope = optional("scope", Values.enum<ApprovalScope>())
        private val remember = optional("remember", Values.STRING)
        private val reason = optional("reason", Values.STRING)
        private val policy = optional("policy", Values.enum<ApprovalPolicy>())

        override fun write(value: ApprovalDecidedRecord, out: FieldWriter) {
            out[asked] = value.asked
            out[callId] = value.callId
            out[state] = value.state
            out[by] = value.by
            out[scope] = value.scope
            out[remember] = value.remember
            out[reason] = value.reason
            out[policy] = value.policy
        }

        override fun read(fields: FieldReader) = ApprovalDecidedRecord(
            fields[asked], fields[callId], fields[state], fields[by], fields[scope], fields[remember], fields[reason], fields[policy],
        )
    }
}

internal enum class LoopNoticeKind { BUDGET_LOW, COMPACTION, WORKSPACE_CHANGED, EMPTY_COMPLETION, BLOCKED, REPEAT_CALL }

/** `loop.notice`: where the public notice events are emitted. */
internal data class LoopNoticeRecord(val kind: LoopNoticeKind, val details: JsonObject) : RecordPayload {
    override val type: RecordType get() = RecordType.LOOP_NOTICE

    companion object : RecordCodec<LoopNoticeRecord>(RecordType.LOOP_NOTICE) {
        private val kind = required("kind", Values.enum<LoopNoticeKind>())
        private val details = required("details", Values.JSON_OBJECT)

        override fun write(value: LoopNoticeRecord, out: FieldWriter) {
            out[kind] = value.kind
            out[details] = value.details
        }

        override fun read(fields: FieldReader) = LoopNoticeRecord(fields[kind], fields[details])
    }
}

/** `obligation`: an entry of the run's `RuntimeObligationLedger` changed (`RuntimeActionOutcome`). */
internal data class ObligationRecord(
    val id: String,
    val action: String,
    val status: RuntimeActionStatus,
    val commit: RuntimeCommitStatus,
    val code: String? = null,
    val retryable: Boolean = false,
) : RecordPayload {
    override val type: RecordType get() = RecordType.OBLIGATION

    companion object : RecordCodec<ObligationRecord>(RecordType.OBLIGATION) {
        private val id = required("id", Values.STRING)
        private val action = required("action", Values.STRING)
        private val status = required("status", Values.enum<RuntimeActionStatus>())
        private val commit = required("commit", Values.enum<RuntimeCommitStatus>())
        private val code = optional("code", Values.STRING)
        private val retryable = flag("retryable")

        override fun write(value: ObligationRecord, out: FieldWriter) {
            out[id] = value.id
            out[action] = value.action
            out[status] = value.status
            out[commit] = value.commit
            out[code] = value.code
            out[retryable] = value.retryable
        }

        override fun read(fields: FieldReader) =
            ObligationRecord(fields[id], fields[action], fields[status], fields[commit], fields[code], fields[retryable])
    }
}

/** An item of the todo list. */
internal data class TodoJson(val content: String, val status: TodoStatus) {
    companion object : Shape<TodoJson>() {
        private val content = required("content", Values.STRING)
        private val status = required("status", Values.enum<TodoStatus>())

        override fun write(value: TodoJson, out: FieldWriter) {
            out[content] = value.content
            out[status] = value.status
        }

        override fun read(fields: FieldReader) = TodoJson(fields[content], fields[status])
    }
}

internal enum class TodoReason { TOOL, CLOSED_ON_SUCCESS }

/** `todo.set`: the whole todo list after `update_todo`, or closed when the run succeeded. */
internal data class TodoSetRecord(val items: List<TodoJson>, val reason: TodoReason) : RecordPayload {
    override val type: RecordType get() = RecordType.TODO_SET

    companion object : RecordCodec<TodoSetRecord>(RecordType.TODO_SET) {
        private val items = list("items", TodoJson.asValue)
        private val reason = required("reason", Values.enum<TodoReason>())

        override fun write(value: TodoSetRecord, out: FieldWriter) {
            out[items] = value.items
            out[reason] = value.reason
        }

        override fun read(fields: FieldReader) = TodoSetRecord(fields[items], fields[reason])
    }
}

/** The turn or span a side call's usage is about. */
internal data class UsageAbout(val turn: String? = null, val span: String? = null) {
    companion object : Shape<UsageAbout>() {
        private val turn = optional("turn", Values.STRING)
        private val span = optional("span", Values.STRING)

        override fun write(value: UsageAbout, out: FieldWriter) {
            out[turn] = value.turn
            out[span] = value.span
        }

        override fun read(fields: FieldReader) = UsageAbout(fields[turn], fields[span])
    }
}

/**
 * `usage.recorded`: the usage of side calls (a thread's or the host stream's), [requests] of them; [zoneOffsetMin] is the
 * device's offset from UTC, in minutes, when it was appended, which places it in its local day (P6).
 */
internal data class UsageRecordedRecord(
    val purpose: String,
    val model: String,
    val usage: LoggedUsage,
    val requests: Int,
    val about: UsageAbout? = null,
    val zoneOffsetMin: Int? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.USAGE_RECORDED

    companion object : RecordCodec<UsageRecordedRecord>(RecordType.USAGE_RECORDED) {
        private val purpose = required("purpose", Values.STRING)
        private val model = required("model", Values.STRING)
        private val usage = required("usage", LoggedUsage.asValue)
        private val requests = required("requests", Values.INT)
        private val about = optional("about", UsageAbout.asValue)
        private val zoneOffsetMin = optional("zoneOffsetMin", Values.INT)

        override fun write(value: UsageRecordedRecord, out: FieldWriter) {
            out[purpose] = value.purpose
            out[model] = value.model
            out[usage] = value.usage
            out[requests] = value.requests
            out[about] = value.about
            out[zoneOffsetMin] = value.zoneOffsetMin
        }

        override fun read(fields: FieldReader) =
            UsageRecordedRecord(fields[purpose], fields[model], fields[usage], fields[requests], fields[about], fields[zoneOffsetMin])
    }
}
