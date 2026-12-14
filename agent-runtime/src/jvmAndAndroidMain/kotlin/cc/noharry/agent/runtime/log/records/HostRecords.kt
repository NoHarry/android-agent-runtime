package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.runtime.log.RecordType
import kotlinx.serialization.json.JsonObject

// Sub-agent, fact, diagnostic, repair and host stream records (`docs/design/log-as-source-detail.md` 1.12; 6, 7).

/** `subagent.spawned`, in the parent's log: `spawn_agent` started the thread [child]. */
internal data class SubagentSpawnedRecord(
    val child: String,
    val agent: String? = null,
    val label: String,
    val task: String,
    val callId: String,
) : RecordPayload {
    override val type: RecordType get() = RecordType.SUBAGENT_SPAWNED

    companion object : RecordCodec<SubagentSpawnedRecord>(RecordType.SUBAGENT_SPAWNED) {
        private val child = required("child", Values.STRING)
        private val agent = optional("agent", Values.STRING)
        private val label = required("label", Values.STRING)
        private val task = required("task", Values.STRING)
        private val callId = required("callId", Values.STRING)

        override fun write(value: SubagentSpawnedRecord, out: FieldWriter) {
            out[child] = value.child
            out[agent] = value.agent
            out[label] = value.label
            out[task] = value.task
            out[callId] = value.callId
        }

        override fun read(fields: FieldReader) =
            SubagentSpawnedRecord(fields[child], fields[agent], fields[label], fields[task], fields[callId])
    }
}

/**
 * How a sub-agent ended: the states `Subagents` settles a child in, and [INTERRUPTED] for a child a restart found
 * without a finished run.
 */
internal enum class SettledState { COMPLETED, FAILED, CANCELLED, TIMED_OUT, INTERRUPTED }

/** `subagent.settled`: the child ended; [childSeq] is the last seq of its log that this reflects. */
internal data class SubagentSettledRecord(
    val child: String,
    val state: SettledState,
    val result: String? = null,
    val error: String? = null,
    val childSeq: Long? = null,
    val usage: LoggedUsage,
) : RecordPayload {
    override val type: RecordType get() = RecordType.SUBAGENT_SETTLED

    companion object : RecordCodec<SubagentSettledRecord>(RecordType.SUBAGENT_SETTLED) {
        private val child = required("child", Values.STRING)
        private val state = required("state", Values.enum<SettledState>())
        private val result = optional("result", Values.STRING)
        private val error = optional("error", Values.STRING)
        private val childSeq = optional("childSeq", Values.LONG)
        private val usage = required("usage", LoggedUsage.asValue)

        override fun write(value: SubagentSettledRecord, out: FieldWriter) {
            out[child] = value.child
            out[state] = value.state
            out[result] = value.result
            out[error] = value.error
            out[childSeq] = value.childSeq
            out[usage] = value.usage
        }

        override fun read(fields: FieldReader) = SubagentSettledRecord(
            fields[child], fields[state], fields[result], fields[error], fields[childSeq], fields[usage],
        )
    }
}

internal enum class DeliveredVia { WAIT_AGENT, REPORT, DISCARD }

/**
 * `subagent.delivered`: a report received the results, the host discarded them, or a wait claims them. WAIT_AGENT
 * with a call id is confirmed only by that span's successful real `tool.result`, never a repair's unknown result.
 */
internal data class SubagentDeliveredRecord(
    val children: List<String>,
    val via: DeliveredVia,
    val callId: String? = null,
    val turn: String? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.SUBAGENT_DELIVERED

    companion object : RecordCodec<SubagentDeliveredRecord>(RecordType.SUBAGENT_DELIVERED) {
        private val children = list("children", Values.STRING)
        private val via = required("via", Values.enum<DeliveredVia>())
        private val callId = optional("callId", Values.STRING)
        private val turn = optional("turn", Values.STRING)

        override fun write(value: SubagentDeliveredRecord, out: FieldWriter) {
            out[children] = value.children
            out[via] = value.via
            out[callId] = value.callId
            out[turn] = value.turn
        }

        override fun read(fields: FieldReader) = SubagentDeliveredRecord(fields[children], fields[via], fields[callId], fields[turn])
    }
}

/** What a fact is about: a thread, the call that made it, a turn, a span. */
internal data class FactAbout(
    val thread: String? = null,
    val callId: String? = null,
    val turn: String? = null,
    val span: String? = null,
) {
    companion object : Shape<FactAbout>() {
        private val thread = optional("thread", Values.STRING)
        private val callId = optional("callId", Values.STRING)
        private val turn = optional("turn", Values.STRING)
        private val span = optional("span", Values.STRING)

        override fun write(value: FactAbout, out: FieldWriter) {
            out[thread] = value.thread
            out[callId] = value.callId
            out[turn] = value.turn
            out[span] = value.span
        }

        override fun read(fields: FieldReader) = FactAbout(fields[thread], fields[callId], fields[turn], fields[span])
    }
}

/** `fact`: a host's or plugin's fact in namespace [ns]; unique by ([ns], [kind], [key]) in a log when keyed (6.3). */
internal data class FactRecord(
    val ns: String,
    val kind: String,
    val key: String? = null,
    val body: JsonObject,
    val about: FactAbout? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.FACT

    companion object : RecordCodec<FactRecord>(RecordType.FACT) {
        private val ns = required("ns", Values.STRING)
        private val kind = required("kind", Values.STRING)
        private val key = optional("key", Values.STRING)
        private val body = required("body", Values.JSON_OBJECT)
        private val about = optional("about", FactAbout.asValue)

        override fun write(value: FactRecord, out: FieldWriter) {
            out[ns] = value.ns
            out[kind] = value.kind
            out[key] = value.key
            out[body] = value.body
            out[about] = value.about
        }

        override fun read(fields: FieldReader) = FactRecord(fields[ns], fields[kind], fields[key], fields[body], fields[about])

        /**
         * Validates the fact envelope and extracts `(ns, kind, key)` without resolving `$blob` references inside `body`.
         * Falls back to full [decode] if `ns`, `kind`, or `key` itself was extracted as a blob reference.
         */
        fun decodeKey(record: cc.noharry.agent.runtime.log.LogRecord, blobs: BlobSource): Triple<String, String, String?> {
            if (record.type != RecordType.FACT.wireName) throw RecordFormatException("expected fact, got ${record.type}")
            val obj = record.data
            if (obj["ns"] is JsonObject || obj["kind"] is JsonObject || obj["key"] is JsonObject) {
                val full = decode(record, blobs)
                return Triple(full.ns, full.kind, full.key)
            }
            val nsVal = (obj["ns"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw RecordFormatException("fact missing string ns")
            val kindVal = (obj["kind"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw RecordFormatException("fact missing string kind")
            val keyVal = when (val keyElem = obj["key"]) {
                null -> null
                is kotlinx.serialization.json.JsonPrimitive ->
                    if (keyElem.isString) keyElem.content else throw RecordFormatException("fact key is not a string")
                else -> throw RecordFormatException("fact key is not a string")
            }
            if (obj["body"] !is JsonObject) throw RecordFormatException("fact missing object body")
            obj["about"]?.let { aboutElem ->
                val aboutObj = aboutElem as? JsonObject ?: throw RecordFormatException("fact about is not an object")
                FactAbout.decode(aboutObj, blobs)
            }
            return Triple(nsVal, kindVal, keyVal)
        }
    }
}

internal enum class DiagKind { TRACE, WORKPAD, HANDOFF, CONFUSION, EVIDENCE, TIMING }

/** `diag`: a diagnostic the reliability storage keeps per run, [body] as `ReliabilityJsonCodecs` writes it. */
internal data class DiagRecord(val kind: DiagKind, val body: JsonObject) : RecordPayload {
    override val type: RecordType get() = RecordType.DIAG

    companion object : RecordCodec<DiagRecord>(RecordType.DIAG) {
        private val kind = required("kind", Values.enum<DiagKind>())
        private val body = required("body", Values.JSON_OBJECT)

        override fun write(value: DiagRecord, out: FieldWriter) {
            out[kind] = value.kind
            out[body] = value.body
        }

        override fun read(fields: FieldReader) = DiagRecord(fields[kind], fields[body])
    }
}

/** How much a repair closed. */
internal data class ClosedCounts(val calls: Int, val approvals: Int, val questions: Int, val inputs: Int, val spans: Int) {
    companion object : Shape<ClosedCounts>() {
        private val calls = required("calls", Values.INT)
        private val approvals = required("approvals", Values.INT)
        private val questions = required("questions", Values.INT)
        private val inputs = required("inputs", Values.INT)
        private val spans = required("spans", Values.INT)

        override fun write(value: ClosedCounts, out: FieldWriter) {
            out[calls] = value.calls
            out[approvals] = value.approvals
            out[questions] = value.questions
            out[inputs] = value.inputs
            out[spans] = value.spans
        }

        override fun read(fields: FieldReader) =
            ClosedCounts(fields[calls], fields[approvals], fields[questions], fields[inputs], fields[spans])
    }
}

/**
 * `log.repaired`: what repair closed (4.1), and when the log was salvaged from a corrupt database, the first seq lost
 * ([salvagedFrom], 1.10).
 */
internal data class LogRepairedRecord(val closed: ClosedCounts, val salvagedFrom: Long? = null, val activityAt: Long? = null) : RecordPayload {
    override val type: RecordType get() = RecordType.LOG_REPAIRED

    companion object : RecordCodec<LogRepairedRecord>(RecordType.LOG_REPAIRED) {
        private val closed = required("closed", ClosedCounts.asValue)
        private val salvagedFrom = optional("salvagedFrom", Values.LONG)
        private val activityAt = optional("activityAt", Values.LONG)

        override fun write(value: LogRepairedRecord, out: FieldWriter) {
            out[closed] = value.closed
            out[salvagedFrom] = value.salvagedFrom
            out[activityAt] = value.activityAt
        }

        override fun read(fields: FieldReader) = LogRepairedRecord(fields[closed], fields[salvagedFrom], fields[activityAt])
    }
}

/** `host.created`, record 0 of the host stream. */
internal data class HostCreatedRecord(val createdAt: Long) : RecordPayload {
    override val type: RecordType get() = RecordType.HOST_CREATED

    companion object : RecordCodec<HostCreatedRecord>(RecordType.HOST_CREATED) {
        private val createdAt = required("createdAt", Values.LONG)

        override fun write(value: HostCreatedRecord, out: FieldWriter) {
            out[createdAt] = value.createdAt
        }

        override fun read(fields: FieldReader) = HostCreatedRecord(fields[createdAt])
    }
}

/** `delivery.queued`: a plugin's delivery (6.4), to [thread] when it names one, else to the thread on screen. */
internal data class DeliveryQueuedRecord(
    val key: String,
    val plugin: String,
    val thread: String? = null,
    val shown: String,
    val title: String,
    val forModel: String,
    val said: String? = null,
    val metadata: JsonObject? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.DELIVERY_QUEUED

    companion object : RecordCodec<DeliveryQueuedRecord>(RecordType.DELIVERY_QUEUED) {
        private val key = required("key", Values.STRING)
        private val plugin = required("plugin", Values.STRING)
        private val thread = optional("thread", Values.STRING)
        private val shown = required("shown", Values.STRING)
        private val title = required("title", Values.STRING)
        private val forModel = required("forModel", Values.STRING)
        private val said = optional("said", Values.STRING)
        private val metadata = optional("metadata", Values.JSON_OBJECT)

        override fun write(value: DeliveryQueuedRecord, out: FieldWriter) {
            out[key] = value.key
            out[plugin] = value.plugin
            out[thread] = value.thread
            out[shown] = value.shown
            out[title] = value.title
            out[forModel] = value.forModel
            out[said] = value.said
            out[metadata] = value.metadata
        }

        override fun read(fields: FieldReader) = DeliveryQueuedRecord(
            fields[key], fields[plugin], fields[thread], fields[shown], fields[title], fields[forModel], fields[said],
            fields[metadata],
        )
    }
}

/** `delivery.claimed`: the delivery goes to [thread] as turn [turn] or steering request [requestId]. */
internal data class DeliveryClaimedRecord(
    val key: String,
    val thread: String,
    val turn: String? = null,
    val requestId: String? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.DELIVERY_CLAIMED

    companion object : RecordCodec<DeliveryClaimedRecord>(RecordType.DELIVERY_CLAIMED) {
        private val key = required("key", Values.STRING)
        private val thread = required("thread", Values.STRING)
        private val turn = optional("turn", Values.STRING)
        private val requestId = optional("requestId", Values.STRING)

        override fun write(value: DeliveryClaimedRecord, out: FieldWriter) {
            out[key] = value.key
            out[thread] = value.thread
            out[turn] = value.turn
            out[requestId] = value.requestId
        }

        override fun read(fields: FieldReader) = DeliveryClaimedRecord(fields[key], fields[thread], fields[turn], fields[requestId])
    }
}

internal enum class DeliveryOutcome { TURN, STEERED, RECORDED, DROPPED }

/** `delivery.done`. */
internal data class DeliveryDoneRecord(
    val key: String,
    val thread: String,
    val turn: String? = null,
    val outcome: DeliveryOutcome,
) : RecordPayload {
    override val type: RecordType get() = RecordType.DELIVERY_DONE

    companion object : RecordCodec<DeliveryDoneRecord>(RecordType.DELIVERY_DONE) {
        private val key = required("key", Values.STRING)
        private val thread = required("thread", Values.STRING)
        private val turn = optional("turn", Values.STRING)
        private val outcome = required("outcome", Values.enum<DeliveryOutcome>())

        override fun write(value: DeliveryDoneRecord, out: FieldWriter) {
            out[key] = value.key
            out[thread] = value.thread
            out[turn] = value.turn
            out[outcome] = value.outcome
        }

        override fun read(fields: FieldReader) = DeliveryDoneRecord(fields[key], fields[thread], fields[turn], fields[outcome])
    }
}
