package cc.noharry.agent.runtime.log.records

import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.RecordType

/**
 * The payload of a record of the catalogue (`docs/design/log-as-source-detail.md` 1.12), one class per [RecordType];
 * each class's companion is its [RecordCodec].
 */
internal interface RecordPayload {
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
