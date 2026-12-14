package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.TurnError
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.spi.model.ModelRef
import kotlinx.serialization.json.JsonElement

// Request and response records (`docs/design/log-as-source-detail.md` 1.12, Requests and Responses; 2.2, 2.3).

internal enum class HeaderReason { INITIAL, CHANGE, FALLBACK }

/** How a request views the history's images (`ModelImageRequestView`'s settings). */
internal data class ImageViewJson(
    val enabled: Boolean,
    val keepNewest: Int,
    val foldStep: Int? = null,
) {
    /** Effective fold step: absent in legacy Format 3 records, which always folded 3 at a time. */
    val effectiveFoldStep: Int get() = foldStep ?: DEFAULT_LEGACY_IMAGE_FOLD_STEP

    companion object : Shape<ImageViewJson>() {
        private const val DEFAULT_LEGACY_IMAGE_FOLD_STEP = 3

        private val enabled = required("enabled", Values.BOOLEAN)
        private val keepNewest = required("keepNewest", Values.INT)
        private val foldStep = optional("foldStep", Values.INT)

        override fun write(value: ImageViewJson, out: FieldWriter) {
            out[enabled] = value.enabled
            out[keepNewest] = value.keepNewest
            out[foldStep] = value.foldStep
        }

        override fun read(fields: FieldReader) = ImageViewJson(fields[enabled], fields[keepNewest], fields[foldStep])
    }
}

/**
 * `request.header`: everything of the next request but its messages, in full (2.2). A system part unchanged from the
 * header in force is [SystemPart.Same]; [wire] is the client's wire profile.
 */
internal data class RequestHeaderRecord(
    val reason: HeaderReason,
    val system: List<SystemPart>,
    val tools: List<LoggedTool>,
    val model: ModelRef? = null,
    val cacheKey: String? = null,
    val toolChoice: String? = null,
    val imageView: ImageViewJson,
    val wire: String,
) : RecordPayload {
    override val type: RecordType get() = RecordType.REQUEST_HEADER

    companion object : RecordCodec<RequestHeaderRecord>(RecordType.REQUEST_HEADER) {
        private val reason = required("reason", Values.enum<HeaderReason>())
        private val system = list("system", SystemPart.asValue)
        private val tools = list("tools", LoggedTool.asValue)
        private val model = optional("model", ModelRefShape.asValue)
        private val cacheKey = optional("cacheKey", Values.STRING)
        private val toolChoice = optional("toolChoice", Values.STRING)
        private val imageView = required("imageView", ImageViewJson.asValue)
        private val wire = required("wire", Values.STRING)

        override fun write(value: RequestHeaderRecord, out: FieldWriter) {
            out[reason] = value.reason
            out[system] = value.system
            out[tools] = value.tools
            out[model] = value.model
            out[cacheKey] = value.cacheKey
            out[toolChoice] = value.toolChoice
            out[imageView] = value.imageView
            out[wire] = value.wire
        }

        override fun read(fields: FieldReader) = RequestHeaderRecord(
            fields[reason], fields[system], fields[tools], fields[model], fields[cacheKey], fields[toolChoice],
            fields[imageView], fields[wire],
        )
    }
}

/**
 * `request.tools`: the header's tools changed and nothing else did (2.2). [order] is empty when the wanted order is the
 * order in force without [removed], then [added].
 */
internal data class RequestToolsRecord(
    val added: List<LoggedTool>,
    val removed: List<String>,
    val order: List<String> = emptyList(),
) : RecordPayload {
    override val type: RecordType get() = RecordType.REQUEST_TOOLS

    companion object : RecordCodec<RequestToolsRecord>(RecordType.REQUEST_TOOLS) {
        private val added = list("added", LoggedTool.asValue)
        private val removed = list("removed", Values.STRING)
        private val order = optionalList("order", Values.STRING)

        override fun write(value: RequestToolsRecord, out: FieldWriter) {
            out[added] = value.added
            out[removed] = value.removed
            out[order] = value.order
        }

        override fun read(fields: FieldReader) = RequestToolsRecord(fields[added], fields[removed], fields[order])
    }
}

internal enum class RequestPurpose { TURN, COMPACTION }

/**
 * The surface nodes a compaction request summarises: those from [from] to [to] but the nodes in [except] (another run's
 * nodes between a run's own), and the number of the summariser's fixed template (`CompactionTemplate`).
 */
internal data class CompactionRange(val from: NodeId, val to: NodeId, val template: Int, val except: List<NodeId> = emptyList()) {
    companion object : Shape<CompactionRange>() {
        private val from = required("from", Values.NODE)
        private val to = required("to", Values.NODE)
        private val except = optionalList("except", Values.NODE)
        private val template = required("template", Values.INT)

        override fun write(value: CompactionRange, out: FieldWriter) {
            out[from] = value.from
            out[to] = value.to
            out[except] = value.except
            out[template] = value.template
        }

        override fun read(fields: FieldReader) = CompactionRange(fields[from], fields[to], fields[template], fields[except])
    }
}

/**
 * `model.request`: a request about to be sent. [digest] is [ModelRequestCodec.digest] of the request as sent,
 * [messages] its message count and [bytes] the size of its canonical form; [wire] is the client's wire profile for a
 * request not sent under the header in force (a run summary, 2.3).
 */
internal data class ModelRequestRecord(
    val purpose: RequestPurpose,
    val round: Int,
    val attempt: Int,
    val digest: String,
    val messages: Int,
    val bytes: Long,
    val compaction: CompactionRange? = null,
    val wire: String? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.MODEL_REQUEST

    companion object : RecordCodec<ModelRequestRecord>(RecordType.MODEL_REQUEST) {
        private val purpose = required("purpose", Values.enum<RequestPurpose>())
        private val round = required("round", Values.INT)
        private val attempt = required("attempt", Values.INT)
        private val digest = required("digest", Values.STRING)
        private val messages = required("messages", Values.INT)
        private val bytes = required("bytes", Values.LONG)
        private val compaction = optional("compaction", CompactionRange.asValue)
        private val wire = optional("wire", Values.STRING)

        override fun write(value: ModelRequestRecord, out: FieldWriter) {
            out[purpose] = value.purpose
            out[round] = value.round
            out[attempt] = value.attempt
            out[digest] = value.digest
            out[messages] = value.messages
            out[bytes] = value.bytes
            out[compaction] = value.compaction
            out[wire] = value.wire
        }

        override fun read(fields: FieldReader) = ModelRequestRecord(
            fields[purpose], fields[round], fields[attempt], fields[digest], fields[messages], fields[bytes], fields[compaction],
            fields[wire],
        )
    }
}

internal enum class BlockKind { REASONING, TEXT, SEARCH }

/** A server-side search the model ran (`ModelEvent.SearchActivity`). */
internal data class SearchJson(val provider: String, val query: String, val results: Int? = null) {
    companion object : Shape<SearchJson>() {
        private val provider = required("provider", Values.STRING)
        private val query = required("query", Values.STRING)
        private val results = optional("results", Values.INT)

        override fun write(value: SearchJson, out: FieldWriter) {
            out[provider] = value.provider
            out[query] = value.query
            out[results] = value.results
        }

        override fun read(fields: FieldReader) = SearchJson(fields[provider], fields[query], fields[results])
    }
}

/** `model.block`: a closed block of the response to the `model.request` at [request], numbered by [index] from 0. */
internal data class ModelBlockRecord(
    val request: Long,
    val index: Int,
    val kind: BlockKind,
    val text: String? = null,
    val signature: String? = null,
    val search: SearchJson? = null,
    val startedAfter: Long? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.MODEL_BLOCK

    companion object : RecordCodec<ModelBlockRecord>(RecordType.MODEL_BLOCK) {
        private val request = required("request", Values.LONG)
        private val index = required("index", Values.INT)
        private val kind = required("kind", Values.enum<BlockKind>())
        private val text = optional("text", Values.STRING)
        private val signature = optional("signature", Values.STRING)
        private val search = optional("search", SearchJson.asValue)
        private val startedAfter = optional("startedAfter", Values.LONG)

        override fun write(value: ModelBlockRecord, out: FieldWriter) {
            out[request] = value.request
            out[index] = value.index
            out[kind] = value.kind
            out[text] = value.text
            out[signature] = value.signature
            out[search] = value.search
            out[startedAfter] = value.startedAfter
        }

        override fun read(fields: FieldReader) =
            ModelBlockRecord(fields[request], fields[index], fields[kind], fields[text], fields[signature], fields[search], fields[startedAfter])
    }
}

/**
 * `tool.call`: a call as it arrived. [callId] is the id made unique, which later records and the history use;
 * [writtenId] the id the client sent when it differs; [arguments] the raw string as received.
 */
internal data class ToolCallRecord(
    val request: Long,
    val index: Int,
    val callId: String,
    val writtenId: String? = null,
    val name: String,
    val arguments: String,
) : RecordPayload {
    override val type: RecordType get() = RecordType.TOOL_CALL

    companion object : RecordCodec<ToolCallRecord>(RecordType.TOOL_CALL) {
        private val request = required("request", Values.LONG)
        private val index = required("index", Values.INT)
        private val callId = required("callId", Values.STRING)
        private val writtenId = optional("writtenId", Values.STRING)
        private val name = required("name", Values.STRING)
        private val arguments = required("arguments", Values.STRING)

        override fun write(value: ToolCallRecord, out: FieldWriter) {
            out[request] = value.request
            out[index] = value.index
            out[callId] = value.callId
            out[writtenId] = value.writtenId
            out[name] = value.name
            out[arguments] = value.arguments
        }

        override fun read(fields: FieldReader) =
            ToolCallRecord(fields[request], fields[index], fields[callId], fields[writtenId], fields[name], fields[arguments])
    }
}

internal enum class ResponseStatus { COMPLETED, FAILED, CANCELLED }

/**
 * `model.response`: the response to the `model.request` at [request] ended. [blocks] counts its blocks and calls;
 * [model] and [fingerprint] are what the service reported; [flushMs] the wait at F2 before the request.
 */
internal data class ModelResponseRecord(
    val request: Long,
    val status: ResponseStatus,
    val blocks: Int,
    val finish: String? = null,
    val usage: LoggedUsage,
    val model: String? = null,
    val fingerprint: String? = null,
    val flushMs: Long? = null,
    val firstEventMs: Long? = null,
    val durationMs: Long,
    val error: TurnError? = null,
    val replay: JsonElement? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.MODEL_RESPONSE

    companion object : RecordCodec<ModelResponseRecord>(RecordType.MODEL_RESPONSE) {
        private val request = required("request", Values.LONG)
        private val status = required("status", Values.enum<ResponseStatus>())
        private val blocks = required("blocks", Values.INT)
        private val finish = optional("finish", Values.STRING)
        private val usage = required("usage", LoggedUsage.asValue)
        private val model = optional("model", Values.STRING)
        private val fingerprint = optional("fingerprint", Values.STRING)
        private val flushMs = optional("flushMs", Values.LONG)
        private val firstEventMs = optional("firstEventMs", Values.LONG)
        private val durationMs = required("durationMs", Values.LONG)
        private val error = optional("error", ErrorShape.asValue)
        private val replay = optional("replay", Values.JSON)

        override fun write(value: ModelResponseRecord, out: FieldWriter) {
            out[request] = value.request
            out[status] = value.status
            out[blocks] = value.blocks
            out[finish] = value.finish
            out[usage] = value.usage
            out[model] = value.model
            out[fingerprint] = value.fingerprint
            out[flushMs] = value.flushMs
            out[firstEventMs] = value.firstEventMs
            out[durationMs] = value.durationMs
            out[error] = value.error
            out[replay] = value.replay
        }

        override fun read(fields: FieldReader) = ModelResponseRecord(
            fields[request], fields[status], fields[blocks], fields[finish], fields[usage], fields[model], fields[fingerprint],
            fields[flushMs], fields[firstEventMs], fields[durationMs], fields[error], fields[replay],
        )
    }
}

/** `model.retry`: before waiting [delayMs] to send attempt [attempt]; [model] failed, [fallback] is tried next. */
internal data class ModelRetryRecord(
    val request: Long,
    val attempt: Int,
    val delayMs: Long,
    val model: ModelRef? = null,
    val fallback: ModelRef? = null,
    val noticeAttempt: Int? = null,
) : RecordPayload {
    override val type: RecordType get() = RecordType.MODEL_RETRY

    companion object : RecordCodec<ModelRetryRecord>(RecordType.MODEL_RETRY) {
        private val request = required("request", Values.LONG)
        private val attempt = required("attempt", Values.INT)
        private val delayMs = required("delayMs", Values.LONG)
        private val model = optional("model", ModelRefShape.asValue)
        private val fallback = optional("fallback", ModelRefShape.asValue)
        private val noticeAttempt = optional("noticeAttempt", Values.INT)

        override fun write(value: ModelRetryRecord, out: FieldWriter) {
            out[request] = value.request
            out[attempt] = value.attempt
            out[delayMs] = value.delayMs
            out[model] = value.model
            out[fallback] = value.fallback
            out[noticeAttempt] = value.noticeAttempt
        }

        override fun read(fields: FieldReader) =
            ModelRetryRecord(fields[request], fields[attempt], fields[delayMs], fields[model], fields[fallback], fields[noticeAttempt])
    }
}

/** What the loop made of a round (`RoundOutcome`). */
internal enum class RoundOutcomeKind { TOOL_RESULTS, FINISHED, NEEDS_INPUT, PAUSED, FAILED }

/** A once-a-run correction a round used (the loop's `used...` flags on `RoundOutcome.ToolResults`). */
internal enum class RoundCorrection { FINISH_RETRY, EMPTY_CONTINUE, OBLIGATION_CORRECTION }

/**
 * `round.outcome`: the loop took the outcome of the round whose last request is [request], before it appends the
 * round's messages (`docs/design/log-as-source-detail.md` 2.3). [dropped] are the calls of the round it will not
 * show (written after a call that ended the round's handling: a paused call, an `ask`, a `finish`, a failure), and
 * [corrections] the once-a-run corrections the round used. A round cut before this record was not taken.
 */
internal data class RoundOutcomeRecord(
    val request: Long,
    val outcome: RoundOutcomeKind,
    val dropped: List<String> = emptyList(),
    val corrections: List<RoundCorrection> = emptyList(),
) : RecordPayload {
    override val type: RecordType get() = RecordType.ROUND_OUTCOME

    companion object : RecordCodec<RoundOutcomeRecord>(RecordType.ROUND_OUTCOME) {
        private val request = required("request", Values.LONG)
        private val outcome = required("outcome", Values.enum<RoundOutcomeKind>())
        private val dropped = optionalList("dropped", Values.STRING)
        private val corrections = optionalList("corrections", Values.enum<RoundCorrection>())

        override fun write(value: RoundOutcomeRecord, out: FieldWriter) {
            out[request] = value.request
            out[outcome] = value.outcome
            out[dropped] = value.dropped
            out[corrections] = value.corrections
        }

        override fun read(fields: FieldReader) = RoundOutcomeRecord(fields[request], fields[outcome], fields[dropped], fields[corrections])
    }
}
