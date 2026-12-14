package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.projections.HistoryState
import cc.noharry.agent.runtime.log.records.BlobSource
import kotlinx.serialization.json.JsonElement

/**
 * Folds records into the states of a set of projections (`docs/design/log-as-source-detail.md` 3.1): the reducer loop
 * of a log's projections without the log around it, which a test or a reader that folds a range of older records on
 * demand uses too. It keeps the records of the span open now, which [FoldContext.record] serves, and says where a read
 * must start to go on from its current states ([from]).
 *
 * A projection may start from a snapshot instead ([restore]): its state is decoded at once, and the records up to the
 * snapshot's seq only fill the open span. While [tolerant], a projection whose snapshot does not decode, or that throws
 * after it came from a snapshot, stops and is listed by [failed]; otherwise every failure is thrown.
 */
internal class ProjectionFolder(
    val threadId: String?,
    projections: List<Projection<*>>,
    private val blobs: (String) -> ByteArray?,
) {
    private val slots = ArrayList<Slot<*>>()
    private val span = OpenSpan()
    private val context = Context()

    /** Whether a projection that came from a snapshot stops on a failure instead of throwing it. */
    var tolerant = false

    /** The last record folded; null before any. */
    var last: LogRecord? = null
        private set

    init {
        projections.forEach(::add)
    }

    val projections: List<Projection<*>> get() = slots.map { it.projection }

    /** The seq a read must start at to go on from here: the first record of the open span, else the next record. */
    val from: Long get() = span.from(last)

    /** Adds [projection] with its initial state; it sees only the records folded from now on. */
    fun add(projection: Projection<*>) {
        require(ID.matches(projection.id)) { "A projection id is [a-z0-9-]+: ${projection.id}" }
        require(slots.none { it.projection.id == projection.id }) { "Projection ids are unique per log: ${projection.id}" }
        slots += Slot(projection, ::attachState)
    }

    /** Takes over [other]'s projections with their states; [other] has folded the same records as this folder. */
    fun adopt(other: ProjectionFolder) {
        val at = other.last?.seq ?: other.restoredAt()
        val current = last?.seq ?: restoredAt()
        require(at == current) { "Folders at $at and $current do not match." }
        other.slots.forEach { slot ->
            require(slots.none { it.projection.id == slot.projection.id }) { "Projection ${slot.projection.id} is here already." }
            slots += slot
        }
        // A snapshot-only folder has no row in `last`; keep the row replayed for this adoption for later registrations.
        if (last == null) last = other.last
    }

    /** Removes the projection [id]; false when it is not here. */
    fun remove(id: String): Boolean = slots.removeAll { it.projection.id == id }

    /** Folds [record], which follows the last record folded. */
    fun apply(record: LogRecord) = apply(record, BlobFoldContext.EMPTY)

    /** Folds [record], which follows the last record folded, with optional staged blobs from [foldContext]. */
    fun apply(record: LogRecord, foldContext: BlobFoldContext) {
        span.enter(record)
        context.folding = record
        context.foldContext = foldContext
        try {
            slots.forEach { it.offer(record, context, tolerant) }
        } finally {
            context.folding = null
            context.foldContext = BlobFoldContext.EMPTY
        }
        span.leave(record)
        last = record
    }

    /**
     * Starts the projection [id] from a snapshot of its [state] at [seq]: decoded now, then the records after [seq]
     * folded on top. False, and the projection keeps its initial state, when the state does not decode.
     */
    fun restore(id: String, seq: Long, state: JsonElement): Boolean {
        val slot = requireNotNull(slots.firstOrNull { it.projection.id == id }) { "No projection $id." }
        check(last == null) { "A snapshot is restored before the first record." }
        return slot.restore(seq, state)
    }

    /** Starts the projection [id] from raw snapshot [bytes] encoded by [Projection.encodeBytes]. */
    fun restore(id: String, seq: Long, bytes: ByteArray): Boolean {
        val slot = requireNotNull(slots.firstOrNull { it.projection.id == id }) { "No projection $id." }
        check(last == null) { "A snapshot is restored before the first record." }
        return slot.restoreBytes(seq, bytes)
    }

    /** Starts an [IncrementalSnapshotProjection] from its multi-part snapshot; returns its checkpoint or null on failure. */
    fun restoreIncremental(id: String, seq: Long, parts: Map<Int, ByteArray>): Any? {
        val slot = requireNotNull(slots.firstOrNull { it.projection.id == id }) { "No projection $id." }
        check(last == null) { "A snapshot is restored before the first record." }
        return slot.restoreIncremental(seq, parts)
    }

    /** The projections whose state could not be restored, or that threw after a restore, while [tolerant]. */
    fun failed(): Set<String> = slots.filter { it.failed }.mapTo(LinkedHashSet()) { it.projection.id }

    /** The lowest seq a projection's state was restored at; -1 when one was folded from record 0. */
    fun restoredAt(): Long = slots.minOfOrNull { it.restoredAt } ?: -1

    /** [projection]'s state; the projection registered under its id. */
    fun <S : Any> state(projection: Projection<S>): S {
        val slot = requireNotNull(slots.firstOrNull { it.projection.id == projection.id }) {
            "The projection ${projection.id} is not registered here."
        }
        require(slot.projection.version == projection.version) { "${projection.id} is registered at another version." }
        @Suppress("UNCHECKED_CAST")
        val state = slot.current() as S
        return state
    }

    /** [projection]'s state as JSON. */
    fun encode(projection: Projection<*>): JsonElement =
        requireNotNull(slots.firstOrNull { it.projection.id == projection.id }) { "No projection ${projection.id}." }
            .let { it.encode() }

    /** [projection]'s state as raw snapshot bytes. */
    fun encodeBytes(projection: Projection<*>): ByteArray =
        requireNotNull(slots.firstOrNull { it.projection.id == projection.id }) { "No projection ${projection.id}." }
            .let { it.encodeBytes() }

    /** Every projection's state as JSON, but those whose encoding throws: they are not snapshotted. */
    fun encodeAll(): List<Pair<Projection<*>, JsonElement>> = slots.mapNotNull { slot ->
        try {
            slot.projection to slot.encode()
        } catch (_: Exception) {
            null
        }
    }

    /** Every projection's state as snapshot bytes, skipping those whose encoding throws. */
    fun encodeAllBytes(): List<Pair<Projection<*>, ByteArray>> = slots.mapNotNull { slot ->
        try {
            slot.projection to slot.encodeBytes()
        } catch (_: Exception) {
            null
        }
    }

    /** Every projection's snapshot (incremental when supported, else full bytes), skipping those whose encoding throws. */
    fun encodeAllSnapshots(committedCheckpoints: Map<String, Any>): List<EncodedSnapshot> = slots.mapNotNull { slot ->
        try {
            slot.encodeSnapshot(committedCheckpoints[slot.projection.id])
        } catch (_: Exception) {
            null
        }
    }

    private fun attachState(state: Any) {
        if (state is HistoryState) state.attachBlobs(BlobSource(blobs))
    }

    private class Slot<S : Any>(val projection: Projection<S>, private val onState: (Any) -> Unit) {
        private var state: S = projection.initial().also(onState)
        var restoredAt = -1L
        var failed = false

        fun encode(): JsonElement = projection.encode(state)

        fun encodeBytes(): ByteArray = if (projection is BinarySnapshotProjection<S>) {
            projection.encodeBinary(state)
        } else {
            projection.encode(state).toString().toByteArray(Charsets.UTF_8)
        }

        fun encodeSnapshot(committedCheckpoint: Any?): EncodedSnapshot =
            if (projection is IncrementalSnapshotProjection<S>) {
                EncodedSnapshot(projection, incremental = projection.encodeIncremental(state, committedCheckpoint))
            } else {
                EncodedSnapshot(projection, bytes = encodeBytes())
            }

        fun current(): S = state

        fun restore(seq: Long, json: JsonElement): Boolean {
            val restored = try {
                projection.decode(json)
            } catch (_: Exception) {
                failed = true
                return false
            }
            state = restored.also(onState)
            restoredAt = seq
            return true
        }

        fun restoreBytes(seq: Long, bytes: ByteArray): Boolean {
            val restored = try {
                if (projection is BinarySnapshotProjection<S>) {
                    projection.decodeBinary(bytes)
                } else {
                    projection.decode(kotlinx.serialization.json.Json.parseToJsonElement(String(bytes, Charsets.UTF_8)))
                }
            } catch (_: Exception) {
                failed = true
                return false
            }
            state = restored.also(onState)
            restoredAt = seq
            return true
        }

        fun restoreIncremental(seq: Long, parts: Map<Int, ByteArray>): Any? {
            if (projection !is IncrementalSnapshotProjection<S>) {
                failed = true
                return null
            }
            val (restored, checkpoint) = try {
                projection.decodeIncremental(parts)
            } catch (_: Exception) {
                failed = true
                return null
            }
            state = restored.also(onState)
            restoredAt = seq
            return checkpoint
        }

        fun offer(record: LogRecord, ctx: FoldContext, tolerant: Boolean) {
            if (failed || record.seq <= restoredAt) return
            try {
                state = projection.apply(state, record, ctx)
            } catch (e: Exception) {
                if (!tolerant || restoredAt < 0) throw e
                failed = true
            }
        }
    }

    private inner class Context : FoldContext {
        var folding: LogRecord? = null
        var foldContext: BlobFoldContext = BlobFoldContext.EMPTY

        override val threadId: String? get() = this@ProjectionFolder.threadId

        override fun blob(sha256: String): ByteArray =
            foldContext.copyOf(sha256) ?: blobs(sha256) ?: throw BlobMissingException(sha256)

        override fun record(seq: Long): LogRecord {
            val current = folding
            return current?.let { span.find(seq, it) }
                ?: throw IllegalArgumentException("Record $seq is not in the span of record ${current?.seq}.")
        }
    }

    private companion object {
        val ID = Regex("[a-z0-9-]+")
    }
}

/**
 * The records of the span open now, from its first record: what a reference may name (1.5). A span opens with the
 * first record that names it (its `run.started`, or the first message of an imported span) and closes with its
 * `run.finished` or when a record names another span; records without a span in between belong to no span but are kept,
 * so the records kept are contiguous.
 */
internal class OpenSpan {
    private var id: String? = null
    private var start = 0L
    private var records = ArrayList<LogRecord>()

    fun enter(record: LogRecord) {
        val span = record.span
        if (span != null && span != id) {
            id = span
            start = record.seq
            records = ArrayList()
        }
        if (id != null) records += record
    }

    fun leave(record: LogRecord) {
        if (record.type == RecordType.RUN_FINISHED.wireName && record.span == id) {
            id = null
            records = ArrayList()
        }
    }

    /** The record [seq] of the span [folding] belongs to, before [folding]; null when there is none. */
    fun find(seq: Long, folding: LogRecord): LogRecord? {
        val current = id ?: return null
        if (folding.span != current || seq !in start until folding.seq) return null
        return records.getOrNull((seq - start).toInt())?.takeIf { it.span == current }
    }

    /** Where a read must start to have this span whole: its first record, or the one after [last] when none is open. */
    fun from(last: LogRecord?): Long = if (id != null) start else (last?.seq ?: -1) + 1
}
