package cc.noharry.agent.runtime.log

import cc.noharry.agent.TurnError
import cc.noharry.agent.kernel.core.loop.ModelImageRequestView
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.BlockKind
import cc.noharry.agent.runtime.log.records.CompactionRange
import cc.noharry.agent.runtime.log.records.ImageViewJson
import cc.noharry.agent.runtime.log.records.ModelRequestCodec
import cc.noharry.agent.runtime.log.records.ModelRetryRecord
import cc.noharry.agent.runtime.log.records.RecordCodecs
import cc.noharry.agent.runtime.log.records.RecordPayload
import cc.noharry.agent.runtime.log.records.RequestHeaderRecord
import cc.noharry.agent.runtime.log.records.RequestToolsRecord
import cc.noharry.agent.runtime.log.records.RequestPurpose
import cc.noharry.agent.runtime.log.records.ResponseStatus
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

/**
 * The requests the loop and the compactors send, as the log records them (`docs/design/log-as-source-detail.md` 2.1,
 * 2.2, 2.4): the client prepares the request, the header it is sent under is logged where it changed, then the
 * `model.request` with the digest of what is sent, and both are durable before the request goes out (F2). The response
 * is logged as it arrives by the [BlockAssembler] of the [SentRequest].
 *
 * A turn's request is built from the log: its messages are P1's history through the image view, and what goes out is
 * the header P1 holds over them once the header records are appended, so it cannot carry anything the log lacks
 * ([turn]). With [debugChecks] on (the runtime's tests), each such request is also rebuilt whole from P1 and compared.
 */
@OptIn(ExperimentalAgentRuntimeApi::class)
internal class ModelCalls(
    val turnLog: TurnLog,
    imageView: ModelImageRequestView,
) {
    private val view = ImageViewJson(imageView.imageInputEnabled, imageView.keepNewest, imageView.foldStep)
    private val requestView = imageView

    /** The seq of the latest `model.request`; -1 before any. */
    @Volatile
    var lastRequest: Long = -1
        private set

    /** The seq of the latest `model.request` of purpose `TURN`, a round's attempt; -1 before any. */
    @Volatile
    var lastTurnRequest: Long = -1
        private set

    /**
     * A request of the turn (2.4): [wanted] gives what is not the history (system prompt, tools, model, cache key, tool
     * choice); its messages are P1's history as the image view shows it. Numbered and its prompt split as [request]
     * says.
     */
    suspend fun turn(client: ModelClient, wanted: ModelRequest, request: RoundRequest): SentRequest {
        val log = turnLog
        val started = System.nanoTime()
        val formed = wanted.copy(messages = log.history { state -> state.viewedMessages(requestView, log.blobs) })
        val prepared = boundary(client, formed)
        val header = RequestHeader.of(prepared, request.systemParts, client.wireProfile(prepared), view)
        log.history { state -> RequestHeaders.changes(state.header, header, request.fallback)?.takeUnless { redactsToNothing(state.header, it) } }
            ?.let { log.append(it) }
        // What goes out is the header in force over the projection's messages: the very list prepare kept, which a
        // client such as the app server's knows its request by.
        val sent = log.history { state -> checkNotNull(state.header) { "No request.header is in force." }.request(prepared.messages) }
        if (debugChecks) check(sent, prepared)
        log.preparation?.add("requestAssemblyMs", System.nanoTime() - started)
        return logged(sent, RequestPurpose.TURN, request.round, request.attempt, compaction = null, wire = null)
    }

    /** The conversation compactor's summary of the history's nodes in [range] (template `CHECKPOINT`). */
    suspend fun checkpoint(client: ModelClient, wanted: ModelRequest, systemParts: List<String>, round: Int, range: CompactionRange): SentRequest {
        val prepared = boundary(client, wanted)
        val header = RequestHeader.of(prepared, systemParts, client.wireProfile(prepared), view)
        turnLog.history { state -> RequestHeaders.changes(state.header, header, fallback = false) }?.let { turnLog.append(it) }
        return logged(prepared, RequestPurpose.COMPACTION, round, 1, range, wire = null)
    }

    /**
     * The run compactor's summary of the run's nodes in [range] (template `RUN_SUMMARY`): no header, not prepared; its
     * record carries [wire], the client's wire profile for it.
     */
    suspend fun runSummary(request: ModelRequest, round: Int, range: CompactionRange, wire: String): SentRequest =
        logged(boundary(null, request), RequestPurpose.COMPACTION, round, 1, range, wire)

    /**
     * Whether [change], redacted as the log would keep it (1.6), leaves [inForce] as it is: the wanted header differs from
     * the one in force only by a secret the log keeps as `[redacted]` (in the system prompt or a tool's schema), and the
     * header logged before already says what goes out.
     */
    private fun redactsToNothing(inForce: RequestHeader?, change: RecordPayload): Boolean {
        if (inForce == null || turnLog.log.store.secrets.current().isEmpty()) return false
        val data = RecordCodecs.encode(change)
        val redacted = turnLog.log.store.encoder.redactor.redact(change.type.wireName, data, data.toString())
        if (redacted === data) return false
        val record = LogRecord(0, 0, change.type.wireName, data = redacted)
        return runCatching {
            when (change) {
                is RequestHeaderRecord -> RequestHeaders.fold(inForce, RequestHeaderRecord.decode(record, BlobSource.NONE))
                is RequestToolsRecord -> RequestHeaders.fold(inForce, RequestToolsRecord.decode(record, BlobSource.NONE))
                else -> null
            }
        }.getOrNull() == inForce
    }

    /**
     * The debug check of 2.4: what goes out equals the request rebuilt whole from P1, and, while no secret is known to
     * the store (redaction would change the header), the request the client prepared.
     */
    private fun check(sent: ModelRequest, prepared: ModelRequest) {
        val rebuilt = turnLog.history { state -> state.turnRequest(turnLog.blobs) }
        val bytes = String(ModelRequestCodec.canonical(sent), Charsets.UTF_8)
        check(bytes == String(ModelRequestCodec.canonical(rebuilt), Charsets.UTF_8)) { "The request sent differs from the one rebuilt from the log." }
        if (turnLog.log.store.secrets.current().isEmpty()) {
            check(bytes == String(ModelRequestCodec.canonical(prepared), Charsets.UTF_8)) { "The request sent differs from the one prepared." }
        }
    }

    /** `model.retry`: the latest request failed; [attempt] is sent after [delayMillis], with [fallbackModel] when set. */
    fun retry(attempt: Int, delayMillis: Long, model: ModelRef?, fallbackModel: ModelRef?, noticeAttempt: Int = attempt) {
        if (lastRequest < 0) return
        turnLog.append(ModelRetryRecord(lastRequest, attempt, delayMillis, model, fallbackModel, noticeAttempt))
    }

    /** Appends the `model.request` of [sent], then F2; the request on its way, its response to be logged. */
    private suspend fun logged(
        sent: ModelRequest,
        purpose: RequestPurpose,
        round: Int,
        attempt: Int,
        compaction: CompactionRange?,
        wire: String?,
    ): SentRequest {
        val log = turnLog
        val request = log.append(RequestRebuild.record(purpose, round, attempt, sent, compaction, wire))
        lastRequest = request.seq
        if (purpose == RequestPurpose.TURN) lastTurnRequest = request.seq
        val attemptId = if (purpose == RequestPurpose.TURN) "r$round-a$attempt" else null
        val streamedItems = LinkedHashSet<String>()
        val streamed: (Int, BlockKind, String) -> Unit =
            if (purpose == RequestPurpose.TURN) {
                { index, kind, text ->
                    if (text.isNotEmpty() && kind != BlockKind.SEARCH) streamedItems += "${request.seq}.${index + 1}"
                    log.delta(request.seq, index, kind, text, attemptId)
                }
            } else { _, _, _ -> }
        val assembler = BlockAssembler(request.seq, { payload -> log.append(payload) }, delta = streamed)
        if (purpose == RequestPurpose.TURN) log.response = assembler
        val flushMs = try {
            log.flush()
        } catch (cancelled: CancellationException) {
            // Cut while it waited to be durable: it was never sent, and it ends CANCELLED as any cut request (2.3).
            log.quietly { assembler.end(ResponseStatus.CANCELLED) }
            throw cancelled
        }
        if (purpose == RequestPurpose.TURN) {
            log.preparation?.record(mapOf("requestFlushMs" to flushMs))
            log.finishPreparation(reachedRequest = true)
        }
        assembler.sent()
        return SentRequest(sent, assembler, flushMs, log, attemptId, streamedItems)
    }

    /** Gives records of a run without a log their seqs, so the assembler works the same. */
    private class Detached {
        private var next = 0L

        fun append(payload: RecordPayload): LogRecord = LogRecord(next++, 0, payload.type.wireName, data = JsonObject(emptyMap()))
    }

    companion object {
        /** Whether each turn request is checked against the one rebuilt from the log (2.4): on in the runtime's tests. */
        @Volatile
        var debugChecks: Boolean = System.getProperty(DEBUG_CHECKS_PROPERTY) == "true"

        /** The system property that turns [debugChecks] on. */
        const val DEBUG_CHECKS_PROPERTY = "cc.noharry.agent.log.debugChecks"

        /** [request] prepared by [client] for a call outside any log ([ModelClient.prepare]). */
        fun unlogged(client: ModelClient, request: ModelRequest): SentRequest =
            SentRequest(boundary(client, request), BlockAssembler(-1, Detached()::append), null, null)

        /**
         * The request that goes out for [wanted] (2.1): prepared by [client] (none: as it is), which must keep its
         * messages list, then made well-formed ([wellFormed]), as the log records it. This is what is logged, digested
         * and passed to `complete`; it is the very object `prepare` returned unless that held a lone surrogate.
         */
        fun boundary(client: ModelClient?, wanted: ModelRequest): ModelRequest {
            val formed = wanted.wellFormed()
            val prepared = client?.prepare(formed) ?: formed
            if (prepared.messages !== formed.messages) {
                throw ModelClientContractException("${client?.javaClass?.name} changed the messages of a request in prepare.")
            }
            return prepared.wellFormed()
        }

        /**
         * The parts of a system prompt (2.2): the resolver's base and the context suffix the loop joined to it, when it
         * did; else the prompt as one part.
         */
        fun systemParts(system: String, suffix: String): List<String> {
            val joined = RequestHeader.PART_SEPARATOR + suffix
            return if (suffix.isNotBlank() && system.endsWith(joined) && system.length > joined.length) {
                listOf(system.dropLast(joined.length), suffix)
            } else {
                listOf(system)
            }
        }
    }
}

/**
 * A round's request as the log numbers it (2.3): its system prompt as the parts it joins (2.2), the run's [round] as the
 * budget counts it, the same for every attempt, and the [attempt] counted from 1 across fallback models; [fallback] for
 * the first request on a fallback model.
 */
internal data class RoundRequest(val systemParts: List<String>, val round: Int, val attempt: Int = 1, val fallback: Boolean = false) {
    fun attemptId(): String = "r$round-a$attempt"
}

/**
 * A request on its way: [request] as the client prepared it, to pass to `complete`; [assembler] logs the response's
 * events ([BlockAssembler.accept]) and [end] closes it with `model.response`.
 */
internal class SentRequest(
    val request: ModelRequest,
    val assembler: BlockAssembler,
    private val flushMs: Long?,
    private val log: TurnLog?,
    val attemptId: String? = null,
    private val streamedItems: Set<String> = emptySet(),
) {
    /** Provisional item ids streamed by this attempt in order of first delta. */
    fun streamedItemIds(): List<String> = streamedItems.toList()
    /** Logs [event] and returns it as the loop goes on with it ([BlockAssembler.accept]). */
    fun accept(event: ModelEvent): ModelEvent = assembler.accept(event)

    /** The stream completed: `model.response` `COMPLETED`; then the turn stops if the log failed meanwhile. */
    fun completed() {
        end(ResponseStatus.COMPLETED)
        log?.check()
    }

    /**
     * Ends the response with [status] (`model.response`). A log that failed keeps its failure for the next flush point,
     * so ending a cancelled or failed response never replaces why it ended.
     */
    fun end(status: ResponseStatus, error: TurnError? = null) {
        if (log == null) {
            assembler.end(status, error, flushMs)
            return
        }
        log.quietly { assembler.end(status, error, flushMs) }
    }
}

/** A client's [ModelClient.prepare] changed what it may not: the run fails with [CODE]. */
internal class ModelClientContractException(message: String) : IllegalStateException(message) {
    companion object {
        const val CODE = "MODEL_CLIENT_CONTRACT"
    }
}

/** A failure of a model call as `model.response.error` records it. */
internal fun Throwable.asTurnError(): TurnError = when (this) {
    is ModelClientException -> TurnError(code.wireCode, message, recoverable)
    else -> TurnError(RuntimeErrorCode.MODEL_LOOP_FAILED.wireCode, message ?: javaClass.simpleName, false)
}
