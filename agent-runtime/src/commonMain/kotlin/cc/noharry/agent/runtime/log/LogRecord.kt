package cc.noharry.agent.runtime.log

import kotlinx.serialization.json.JsonObject

/**
 * One record of a log (`docs/design/log-as-source-detail.md` 1.3): its place in the log ([seq]), the wall clock when it
 * was appended ([at], epoch ms), its type's wire name, the span and public turn it belongs to, the earlier records it
 * answers ([cause]), whether a reader that does not know its type may skip it ([ignorable]), and its payload.
 *
 * A record read from the database equals the record appended: its row is a pure function of the record (`LogCodec.row`)
 * and reading keeps every value as written, numbers' literal text included.
 */
internal data class LogRecord(
    val seq: Long,
    val at: Long,
    val type: String,
    val span: String? = null,
    val turn: String? = null,
    val cause: List<Long> = emptyList(),
    val ignorable: Boolean = false,
    val data: JsonObject,
) {
    /** The type when this build knows it; null for an ignorable record of a newer build. */
    val recordType: RecordType? get() = RecordType.byWireName(type)
}

/** The span a record belongs to ([span]: a run or a recorded turn) and the public turn id of that span. */
internal data class SpanRef(val span: String, val turn: String? = null) {
    init {
        require(span.isNotEmpty()) { "A span id is not empty." }
        require(turn == null || turn.isNotEmpty()) { "A turn id is not empty." }
    }
}

/**
 * Where a log stands (`docs/design/log-as-source-detail.md` 1.7, 1.9): [Open] takes appends; [Failed] loads again on its
 * next use; [ReadOnly] serves what it read; [Deleted] and [Closed] end the log.
 */
internal sealed class LogState {
    data object Open : LogState()

    /** A commit failed: the records after the log's durable seq are lost; the log loads again on its next use. */
    data class Failed(val cause: Throwable) : LogState()

    /** Loaded for reading only, up to the last good record, for [reason]. */
    data class ReadOnly(val reason: ReadOnlyReason, val detail: String, val rejectedAppend: Boolean = false) : LogState()

    /** The thread was deleted. */
    data object Deleted : LogState()

    /** The store was closed. */
    data object Closed : LogState()
}

/** Why a log opened for reading only, with the error code a turn on it fails with. */
internal enum class ReadOnlyReason(val code: String) {
    /** Another process writes the store (`writer.lock`). */
    LOCKED(LogErrorCodes.LOG_LOCKED),

    /** A row is not a record, a seq is out of order, a projection failed, or the database is corrupt. */
    CORRUPT(LogErrorCodes.LOG_CORRUPT),

    /** A record type or a schema this build does not know. */
    NEWER_FORMAT(LogErrorCodes.LOG_NEWER_FORMAT),

    /** The database uses a legacy schema and requires offline migration. */
    NEEDS_MIGRATION(LogErrorCodes.LOG_NEEDS_MIGRATION),

    /** Its repair could not commit; its next use tries again after a while. */
    STORAGE_FAILED(LogErrorCodes.STORAGE_FAILED),
}

/** The codes a [LogFailedException] carries; turns that meet one fail with it. */
internal object LogErrorCodes {
    const val STORAGE_FAILED = "STORAGE_FAILED"
    const val LOG_LOCKED = "LOG_LOCKED"
    const val LOG_CORRUPT = "LOG_CORRUPT"
    const val LOG_NEWER_FORMAT = "LOG_NEWER_FORMAT"
    const val LOG_NEEDS_MIGRATION = "LOG_NEEDS_MIGRATION"
}

/**
 * An append or a flush that did not happen: the log failed to commit ([LogErrorCodes.STORAGE_FAILED]), is deleted or
 * closed, or is loaded for reading only (the [ReadOnlyReason] code). Work that depends on the record stops.
 */
internal open class LogFailedException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
