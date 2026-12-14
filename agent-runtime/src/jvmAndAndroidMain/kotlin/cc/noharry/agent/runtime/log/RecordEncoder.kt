package cc.noharry.agent.runtime.log

import kotlinx.serialization.json.JsonObject

/**
 * A record as a log keeps it, with the explicit [foldContext] holding the blobs its long strings became: what is
 * folded, kept in memory and committed, so memory and the database are equal.
 */
internal class EncodedRecord(
    val record: LogRecord,
    val data: String,
    val foldContext: BlobFoldContext,
) {
    val blobs: Map<String, ByteArray> get() = foldContext.blobs
}

/**
 * Turns a record into what a log keeps (Format 4): redacted and guarded, its strings over 4096 UTF-8 bytes moved to
 * blobs, then, while it encodes to more than 256 KiB, its longest strings over 1 KiB. A record still over 1 MiB, or
 * with a string over 16 MiB, is refused with [LogFailedException] (`STORAGE_FAILED`) naming the size; a non-finite
 * number with [IllegalArgumentException].
 */
internal class RecordEncoder(val redactor: RecordRedactor) {
    fun encode(record: LogRecord, foldContext: BlobFoldContext = BlobFoldContext()): EncodedRecord {
        var (data, text, size) = encodeInitial(redactor, record, foldContext)
        if (size > SHRINK_TARGET_BYTES) {
            data = LongStrings.shrink(data, size, SHRINK_TARGET_BYTES, foldContext)
            text = data.toString()
            size = utf8ByteLength(text)
        }
        if (size > MAX_RECORD_BYTES) {
            throw LogFailedException(LogErrorCodes.STORAGE_FAILED, "A ${record.type} record of $size bytes is over the limit of $MAX_RECORD_BYTES.")
        }
        val kept = if (data === record.data) record else record.copy(data = data)
        return EncodedRecord(kept, text, foldContext)
    }
}

private fun encodeInitial(
    redactor: RecordRedactor,
    record: LogRecord,
    foldContext: BlobFoldContext,
): Triple<JsonObject, String, Int> {
    if (LongStrings.hasLargeString(record.data)) {
        val data = redactor.redactAndExtractLarge(record.type, record.data, foldContext)
        val text = data.toString()
        val size = if (text.length <= BLOB_STRING_BYTES / 3) text.length else utf8ByteLength(text)
        return Triple(data, text, size)
    }
    var text = record.data.toString()
    var data = redactor.redact(record.type, record.data, text)
    if (data !== record.data) text = data.toString()
    if (text.length <= BLOB_STRING_BYTES / 3) return Triple(data, text, text.length)
    var size = utf8ByteLength(text)
    if (size > BLOB_STRING_BYTES) {
        data = LongStrings.extract(data, foldContext)
        if (!foldContext.isEmpty) {
            text = data.toString()
            size = utf8ByteLength(text)
        }
    }
    return Triple(data, text, size)
}

private fun utf8ByteLength(text: String): Int {
    var bytes = 0
    var index = 0
    while (index < text.length) {
        val c = text[index]
        bytes += when {
            c.code < 0x80 -> 1
            c.code < 0x800 -> 2
            c.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate() -> { index++; 4 }
            else -> 3
        }
        index++
    }
    return bytes
}
