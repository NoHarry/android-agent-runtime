package cc.noharry.agent.runtime.log

import kotlinx.serialization.json.JsonElement

/**
 * A reducer over a log (`docs/design/log-as-source-detail.md` 3.1): every reader of the log is one. A projection is a
 * definition without state of its own; its state lives in the [ProjectionHost] of each log it is registered on, which
 * folds every record into it under the log's lock, in seq order, live and on open alike, and snapshots it (3.2).
 */
internal interface Projection<S : Any> {
    /** Names its snapshot rows in the `snapshots` table; `[a-z0-9-]+`, unique per log. */
    val id: String

    /** Raised whenever [apply] or the snapshot encoding changes meaning; a snapshot of another version is rebuilt. */
    val version: Int

    fun initial(): S

    /**
     * Folds one record into [state] and returns the state (the same instance may be returned after changing it in
     * place). Deterministic: no clock, no randomness, no I/O but [ctx]; unknown types and ignorable records it does not
     * read are skipped. A projection that throws makes the log [ReadOnlyReason.CORRUPT] rather than go on with a wrong
     * state.
     */
    fun apply(state: S, record: LogRecord, ctx: FoldContext): S

    /** The state as JSON, a pure function of it: the same state encodes to the same text. */
    fun encode(state: S): JsonElement

    /** The state [encode] gave; throws when [json] is not one, and the snapshot is then rebuilt. */
    fun decode(json: JsonElement): S
}

/**
 * Optional fast binary snapshot codec for large internal projections (`HistoryProjection`, `ItemsProjection`).
 * Separate from [Projection] so Kotlin `by` delegation on JSON-only projections always dispatches to [Projection.decode].
 */
internal interface BinarySnapshotProjection<S : Any> : Projection<S> {
    fun encodeBinary(state: S): ByteArray
    fun decodeBinary(bytes: ByteArray): S
}

/** Encoded delta or full multi-part snapshot emitted by an [IncrementalSnapshotProjection]. */
internal class IncrementalEncodeResult(
    val incremental: Boolean,
    val parts: List<Pair<Int, ByteArray>>,
    val dropParts: List<Int> = emptyList(),
    val checkpoint: Any,
)

/**
 * Multi-part incremental snapshot codec for large growing projections (`HistoryProjection`, `ItemsProjection`) so
 * steady-state snapshots write O(1) delta parts per turn instead of rewriting the full state (C6).
 *
 * Part 0 is the authoritative manifest at the snapshot's `(seq, fromSeq)`; parts > 0 hold immutable/keyed chunks
 * whose `version` matches part 0 and whose `seq <= part0.seq`. Missing or corrupt parts fail [decodeIncremental],
 * causing the loader to fall back to folding from seq 0.
 */
internal interface IncrementalSnapshotProjection<S : Any> : Projection<S> {
    fun encodeIncremental(state: S, committedCheckpoint: Any?): IncrementalEncodeResult
    fun decodeIncremental(parts: Map<Int, ByteArray>): Pair<S, Any>
}

/** What a fold may read besides the record it folds. */
internal interface FoldContext {
    /** The thread the log belongs to; null for the host stream. */
    val threadId: String?

    /** The bytes of a blob of this log. Throws [BlobMissingException] when it is missing: the log is then corrupt. */
    fun blob(sha256: String): ByteArray

    /**
     * A record of the span being folded, to resolve a reference (1.5): only records from the start of that span up to
     * the record being folded. Throws [IllegalArgumentException] for any other seq: the log is then corrupt.
     */
    fun record(seq: Long): LogRecord
}

/** A blob a record names is not in the log's store. */
internal class BlobMissingException(val sha256: String) : RuntimeException("The blob $sha256 is missing.")
