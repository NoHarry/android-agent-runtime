package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ThreadOption
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import kotlinx.serialization.json.JsonObject

// Thread and span records (`docs/design/log-as-source-detail.md` 1.12, Thread and Spans).

/** How a thread came to be. `EXTERNAL`: a thread the app server opens for another agent (A2A inbound tasks). */
internal enum class ThreadOrigin { USER, SUBAGENT, EXTERNAL }

/** A thread's options as `thread.created` records them; in `thread.options` every key is optional ([OptionsChange]). */
internal data class ThreadOptionsJson(
    val model: ModelRef? = null,
    val workspace: String? = null,
    val scene: String? = null,
    val instructions: String? = null,
    val approvalPolicy: ApprovalPolicy,
) {
    companion object : Shape<ThreadOptionsJson>() {
        private val model = optional("model", ModelRefShape.asValue)
        private val workspace = optional("workspace", Values.STRING)
        private val scene = optional("scene", Values.STRING)
        private val instructions = optional("instructions", Values.STRING)
        private val approvalPolicy = required("approvalPolicy", Values.enum<ApprovalPolicy>())

        override fun write(value: ThreadOptionsJson, out: FieldWriter) {
            out[model] = value.model
            out[workspace] = value.workspace
            out[scene] = value.scene
            out[instructions] = value.instructions
            out[approvalPolicy] = value.approvalPolicy
        }

        override fun read(fields: FieldReader) = ThreadOptionsJson(
            fields[model], fields[workspace], fields[scene], fields[instructions], fields[approvalPolicy],
        )
    }
}

/** The options `thread.options` sets: the keys of [ThreadOptionsJson], each present only when it changed. */
internal data class OptionsChange(
    val model: ModelRef? = null,
    val workspace: String? = null,
    val scene: String? = null,
    val instructions: String? = null,
    val approvalPolicy: ApprovalPolicy? = null,
) {
    companion object : Shape<OptionsChange>() {
        private val model = optional("model", ModelRefShape.asValue)
        private val workspace = optional("workspace", Values.STRING)
        private val scene = optional("scene", Values.STRING)
        private val instructions = optional("instructions", Values.STRING)
        private val approvalPolicy = optional("approvalPolicy", Values.enum<ApprovalPolicy>())

        override fun write(value: OptionsChange, out: FieldWriter) {
            out[model] = value.model
            out[workspace] = value.workspace
            out[scene] = value.scene
            out[instructions] = value.instructions
            out[approvalPolicy] = value.approvalPolicy
        }

        override fun read(fields: FieldReader) =
            OptionsChange(fields[model], fields[workspace], fields[scene], fields[instructions], fields[approvalPolicy])
    }
}

/** A sub-agent's parent: its thread, the seq of its `subagent.spawned`, the call that spawned it, and its depth. */
internal data class ParentRef(val thread: String, val seq: Long, val callId: String, val depth: Int) {
    companion object : Shape<ParentRef>() {
        private val thread = required("thread", Values.STRING)
        private val seq = required("seq", Values.LONG)
        private val callId = required("callId", Values.STRING)
        private val depth = required("depth", Values.INT)

        override fun write(value: ParentRef, out: FieldWriter) {
            out[thread] = value.thread
            out[seq] = value.seq
            out[callId] = value.callId
            out[depth] = value.depth
        }

        override fun read(fields: FieldReader) = ParentRef(fields[thread], fields[seq], fields[callId], fields[depth])
    }
}

/** `thread.created`, record 0 of a thread. */
internal data class ThreadCreatedRecord(
    val id: String,
    val createdAt: Long,
    val origin: ThreadOrigin,
    val options: ThreadOptionsJson,
    val parent: ParentRef? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.THREAD_CREATED

    companion object : RecordCodec<ThreadCreatedRecord>(RecordType.THREAD_CREATED) {
        private val id = required("id", Values.STRING)
        private val createdAt = required("createdAt", Values.LONG)
        private val origin = required("origin", Values.enum<ThreadOrigin>())
        private val options = required("options", ThreadOptionsJson.asValue)
        private val parent = optional("parent", ParentRef.asValue)

        override fun write(value: ThreadCreatedRecord, out: FieldWriter) {
            out[id] = value.id
            out[createdAt] = value.createdAt
            out[origin] = value.origin
            out[options] = value.options
            out[parent] = value.parent
        }

        override fun read(fields: FieldReader) =
            ThreadCreatedRecord(fields[id], fields[createdAt], fields[origin], fields[options], fields[parent])
    }
}

/** `thread.options`: options a resumed thread changed ([set]) or cleared ([reset]). */
internal data class ThreadOptionsRecord(
    val set: OptionsChange,
    val reset: List<ThreadOption> = emptyList(),
) : RecordPayload {
    override val type: RecordType get() = RecordType.THREAD_OPTIONS

    companion object : RecordCodec<ThreadOptionsRecord>(RecordType.THREAD_OPTIONS) {
        private val set = required("set", OptionsChange.asValue)
        private val reset = list("reset", Values.enum<ThreadOption>())

        override fun write(value: ThreadOptionsRecord, out: FieldWriter) {
            out[set] = value.set
            out[reset] = value.reset
        }

        override fun read(fields: FieldReader) = ThreadOptionsRecord(fields[set], fields[reset])
    }
}

internal enum class TitleSource { AUTO, USER, HOST }

/** `thread.visibility`: a host keeps an external/debug thread out of its own conversation list. */
internal data class ThreadVisibilityRecord(val hidden: Boolean) : RecordPayload {
    override val type: RecordType get() = RecordType.THREAD_VISIBILITY

    companion object : RecordCodec<ThreadVisibilityRecord>(RecordType.THREAD_VISIBILITY) {
        private val hidden = required("hidden", Values.BOOLEAN)
        override fun write(value: ThreadVisibilityRecord, out: FieldWriter) { out[hidden] = value.hidden }
        override fun read(fields: FieldReader) = ThreadVisibilityRecord(fields[hidden])
    }
}

/** `thread.title`. */
internal data class ThreadTitleRecord(val title: String, val source: TitleSource) : RecordPayload {
    override val type: RecordType get() = RecordType.THREAD_TITLE

    companion object : RecordCodec<ThreadTitleRecord>(RecordType.THREAD_TITLE) {
        private val title = required("title", Values.STRING)
        private val source = required("source", Values.enum<TitleSource>())

        override fun write(value: ThreadTitleRecord, out: FieldWriter) {
            out[title] = value.title
            out[source] = value.source
        }

        override fun read(fields: FieldReader) = ThreadTitleRecord(fields[title], fields[source])
    }
}

internal enum class RunKind { MODEL, RECORDED }

/**
 * `run.started`: a span opens. [zoneOffsetMin] is the device's offset from UTC, in minutes, when it opened: the local
 * day of the span's responses in the usage buckets (P6) is a function of the record, not of the zone when it is read.
 */
internal data class RunStartedRecord(
    val kind: RunKind,
    val attempt: Int,
    val tag: String? = null,
    val continues: String? = null,
    val model: ModelRef? = null,
    val scene: String? = null,
    val workspace: String? = null,
    val approvalPolicy: ApprovalPolicy,
    val ledgerSalt: String? = null,
    val zoneOffsetMin: Int? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.RUN_STARTED

    companion object : RecordCodec<RunStartedRecord>(RecordType.RUN_STARTED) {
        private val kind = required("kind", Values.enum<RunKind>())
        private val attempt = required("attempt", Values.INT)
        private val tag = optional("tag", Values.STRING)
        private val continues = optional("continues", Values.STRING)
        private val model = optional("model", ModelRefShape.asValue)
        private val scene = optional("scene", Values.STRING)
        private val workspace = optional("workspace", Values.STRING)
        private val approvalPolicy = required("approvalPolicy", Values.enum<ApprovalPolicy>())
        private val ledgerSalt = optional("ledgerSalt", Values.STRING)
        private val zoneOffsetMin = optional("zoneOffsetMin", Values.INT)

        override fun write(value: RunStartedRecord, out: FieldWriter) {
            out[kind] = value.kind
            out[attempt] = value.attempt
            out[tag] = value.tag
            out[continues] = value.continues
            out[model] = value.model
            out[scene] = value.scene
            out[workspace] = value.workspace
            out[approvalPolicy] = value.approvalPolicy
            out[ledgerSalt] = value.ledgerSalt
            out[zoneOffsetMin] = value.zoneOffsetMin
        }

        override fun read(fields: FieldReader) = RunStartedRecord(
            fields[kind], fields[attempt], fields[tag], fields[continues], fields[model], fields[scene], fields[workspace],
            fields[approvalPolicy], fields[ledgerSalt], fields[zoneOffsetMin],
        )
    }
}

internal enum class RunStatus { QUEUED, RUNNING, WAITING_FOR_APPROVAL, WAITING_FOR_ANSWER, RESUMED }

/** `run.status`. */
internal data class RunStatusRecord(val status: RunStatus) : RecordPayload {
    override val type: RecordType get() = RecordType.RUN_STATUS

    companion object : RecordCodec<RunStatusRecord>(RecordType.RUN_STATUS) {
        private val status = required("status", Values.enum<RunStatus>())

        override fun write(value: RunStatusRecord, out: FieldWriter) {
            out[status] = value.status
        }

        override fun read(fields: FieldReader) = RunStatusRecord(fields[status])
    }
}

/** A finished run's completion summary (`RuntimeCompletionSummary`); [digest] is its projection digest. */
internal data class CompletionJson(
    val outcome: RuntimeCompletionOutcome,
    val requiredTotal: Int,
    val requiredSucceeded: Int,
    val requiredUnresolved: Int,
    val unresolvedCodes: List<String>,
    val digest: String,
) {
    companion object : Shape<CompletionJson>() {
        private val outcome = required("outcome", Values.enum<RuntimeCompletionOutcome>())
        private val requiredTotal = required("requiredTotal", Values.INT)
        private val requiredSucceeded = required("requiredSucceeded", Values.INT)
        private val requiredUnresolved = required("requiredUnresolved", Values.INT)
        private val unresolvedCodes = list("unresolvedCodes", Values.STRING)
        private val digest = required("digest", Values.STRING)

        override fun write(value: CompletionJson, out: FieldWriter) {
            out[outcome] = value.outcome
            out[requiredTotal] = value.requiredTotal
            out[requiredSucceeded] = value.requiredSucceeded
            out[requiredUnresolved] = value.requiredUnresolved
            out[unresolvedCodes] = value.unresolvedCodes
            out[digest] = value.digest
        }

        override fun read(fields: FieldReader) = CompletionJson(
            fields[outcome], fields[requiredTotal], fields[requiredSucceeded], fields[requiredUnresolved],
            fields[unresolvedCodes], fields[digest],
        )
    }
}

/**
 * `run.finished`: a span closes. [result] is the run's `RuntimeResult` as `ReliabilityJsonCodecs` writes it; a recorded
 * turn has none.
 */
internal data class RunFinishedRecord(
    val status: TurnStatus,
    val finalResponse: String,
    val error: TurnError? = null,
    val completion: CompletionJson? = null,
    val result: JsonObject? = null,
    val rounds: Int,
    val toolCalls: Int,
    val usage: LoggedUsage,
    val recovered: Boolean = false,
) : RecordPayload {
    override val type: RecordType get() = RecordType.RUN_FINISHED

    companion object : RecordCodec<RunFinishedRecord>(RecordType.RUN_FINISHED) {
        private val status = required("status", Values.enum<TurnStatus>())
        private val finalResponse = required("finalResponse", Values.STRING)
        private val error = optional("error", ErrorShape.asValue)
        private val completion = optional("completion", CompletionJson.asValue)
        private val result = optional("result", Values.JSON_OBJECT)
        private val rounds = required("rounds", Values.INT)
        private val toolCalls = required("toolCalls", Values.INT)
        private val usage = required("usage", LoggedUsage.asValue)
        private val recovered = flag("recovered")

        override fun write(value: RunFinishedRecord, out: FieldWriter) {
            out[status] = value.status
            out[finalResponse] = value.finalResponse
            out[error] = value.error
            out[completion] = value.completion
            out[result] = value.result
            out[rounds] = value.rounds
            out[toolCalls] = value.toolCalls
            out[usage] = value.usage
            out[recovered] = value.recovered
        }

        override fun read(fields: FieldReader) = RunFinishedRecord(
            fields[status], fields[finalResponse], fields[error], fields[completion], fields[result], fields[rounds],
            fields[toolCalls], fields[usage], fields[recovered],
        )
    }
}
