package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.SpanRef
import cc.noharry.agent.runtime.log.ThreadLog
import cc.noharry.agent.runtime.log.ThreadLogs
import cc.noharry.agent.spi.model.ModelImage
import kotlinx.serialization.json.JsonObject

/**
 * The payload of a record of the catalogue (`docs/design/log-as-source-detail.md` 1.12), one class per [RecordType];
 * each class's companion is its [RecordCodec].
 */
internal sealed interface RecordPayload {
    val type: RecordType
}

/** The codec of one record type's payload: its declared fields (the catalogue's entry) and how it is written and read. */
internal abstract class RecordCodec<P : RecordPayload>(val type: RecordType) : Shape<P>() {
    /** The payload of [record], which must be of this type; strings stored as blobs are read from [blobs]. */
    fun decode(record: LogRecord, blobs: BlobSource = BlobSource.NONE): P {
        require(record.type == type.wireName) { "Record ${record.seq} is ${record.type}, not ${type.wireName}." }
        return try {
            decode(record.data, blobs)
        } catch (e: RecordFormatException) {
            throw RecordFormatException("${type.wireName} at seq ${record.seq}: ${e.message}", e.cause)
        }
    }
}

/** Every record type's codec, in the catalogue's order. */
internal object RecordCodecs {
    val all: List<RecordCodec<*>> = listOf(
        ThreadCreatedRecord, ThreadOptionsRecord, ThreadTitleRecord, ThreadVisibilityRecord,
        RunStartedRecord, RunStatusRecord, RunFinishedRecord,
        UserMessageRecord, InputReceivedRecord, InputConsumedRecord, InputDroppedRecord,
        RequestHeaderRecord, RequestToolsRecord, ModelRequestRecord,
        ModelBlockRecord, ToolCallRecord, ModelResponseRecord, ModelRetryRecord, RoundOutcomeRecord,
        MessageRecord, HistoryEditRecord,
        ToolStartedRecord, ToolResultRecord, ToolsActivationRecord,
        QuestionAskedRecord, QuestionClosedRecord, ApprovalAskedRecord, ApprovalDecidedRecord,
        LoopNoticeRecord, ObligationRecord, TodoSetRecord, UsageRecordedRecord,
        SubagentSpawnedRecord, SubagentSettledRecord, SubagentDeliveredRecord,
        FactRecord, DiagRecord, LogRepairedRecord,
        HostCreatedRecord, DeliveryQueuedRecord, DeliveryClaimedRecord, DeliveryDoneRecord,
    )

    private val byType: Map<RecordType, RecordCodec<*>> = all.associateBy { it.type }

    init {
        check(byType.size == all.size && byType.keys == RecordType.entries.toSet()) { "Every record type has one codec." }
    }

    fun codec(type: RecordType): RecordCodec<*> = byType.getValue(type)

    /** [payload] as its record's `data`. */
    @Suppress("UNCHECKED_CAST")
    fun encode(payload: RecordPayload): JsonObject = (codec(payload.type) as RecordCodec<RecordPayload>).encode(payload)

    /** The payload of [record]; null for an ignorable record of a type this build does not know. */
    fun decode(record: LogRecord, blobs: BlobSource = BlobSource.NONE): RecordPayload? =
        record.recordType?.let { codec(it).decode(record, blobs) }
}

/** The payload of this record (see [RecordCodecs.decode]). */
internal fun LogRecord.payload(blobs: BlobSource = BlobSource.NONE): RecordPayload? = RecordCodecs.decode(this, blobs)

/** Appends [payload] as a record of its type (`thread.created` and `host.created` are written by [ThreadLogs]). */
internal fun ThreadLog.append(payload: RecordPayload, span: SpanRef? = null, cause: List<Long> = emptyList()): LogRecord =
    append(payload.type, RecordCodecs.encode(payload), span, cause)

/** This log's blobs, pending or stored, as a [BlobSource]. */
internal val ThreadLog.blobSource: BlobSource get() = BlobSource(::readBlob)

/** Stores [image]'s bytes as a blob of this log, committed no later than the next record appended, and names it. */
internal fun ThreadLog.putImage(image: ModelImage): LoggedImage = LoggedImage.of(image, putBlob(image.bytes, image.mediaType))

/** Creates [threadId]'s log with [created] as record 0 (see [ThreadLogs.create]). */
internal fun ThreadLogs.create(threadId: String, created: ThreadCreatedRecord, syncFull: Boolean = true): ThreadLog {
    require(created.id == threadId) { "Record 0 names the thread it creates." }
    return create(threadId, ThreadCreatedRecord.encode(created), syncFull)
}
