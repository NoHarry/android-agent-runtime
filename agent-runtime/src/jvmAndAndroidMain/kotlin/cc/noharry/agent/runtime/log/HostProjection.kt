@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionJson
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** A host projection's state on one log: its own state, or why it stopped there ([HostProjection]). */
internal sealed class HostState<S : Any> {
    data class Ready<S : Any>(val state: S) : HostState<S>()

    data class Failed<S : Any>(val seq: Long, val error: String) : HostState<S>()
}

/**
 * A host's [LogProjection] as an isolated reducer (`docs/design/log-as-source-detail.md` 3.1, D8): folded strictly on
 * demand when read, outside the core [ThreadLog.lock], never invoked on append, load, snapshot or close. Each record
 * reaches it as a public [SessionEvent] ([LogEvents.event]); its optional snapshot is kept under [PREFIX] + id,
 * written asynchronously when read on an open log, and never prevents core projections from restoring their own
 * snapshots. Any [Throwable] (including [Error]) from host code stops that projection alone ([HostState.Failed])
 * without affecting core turns, core projections, or log writability.
 */
internal class HostProjection<S : Any>(val delegate: LogProjection<S>) : Projection<HostState<S>> {
    init {
        require(ID.matches(delegate.id)) { "A projection's id is [a-z0-9-]{1,64}: ${delegate.id}" }
    }

    override val id: String = PREFIX + delegate.id
    override val version: Int = delegate.version

    override fun initial(): HostState<S> = try {
        HostState.Ready(delegate.initial())
    } catch (failure: Throwable) {
        HostState.Failed(-1L, failure.toString())
    }

    override fun apply(state: HostState<S>, record: LogRecord, ctx: FoldContext): HostState<S> {
        if (state !is HostState.Ready) return state
        val event = LogEvents.event(ctx.threadId, record, BlobSource { ctx.blob(it) }) { ctx.record(it) }
        return try {
            HostState.Ready(delegate.apply(state.state, event))
        } catch (failure: Throwable) {
            HostState.Failed(record.seq, failure.toString())
        }
    }

    override fun encode(state: HostState<S>): JsonElement = when (state) {
        is HostState.Ready -> JsonPrimitive(checkNotNull(delegate.encode(state.state)) { "${delegate.id} keeps no snapshot." })
        is HostState.Failed -> throw IllegalStateException("${delegate.id} failed at seq ${state.seq}.")
    }

    override fun decode(json: JsonElement): HostState<S> {
        val text = (json as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw IllegalArgumentException("not a snapshot text")
        return HostState.Ready(delegate.decode(text))
    }

    /** Safe snapshot encoding that catches any [Throwable] (including [Error]) from plugin code; null when unencoded. */
    fun encodeSafe(state: HostState<S>): ByteArray? {
        if (state !is HostState.Ready) return null
        val text = try {
            delegate.encode(state.state)
        } catch (_: Throwable) {
            return null
        } ?: return null
        return JsonPrimitive(text).toString().toByteArray(Charsets.UTF_8)
    }

    /** Safe snapshot decoding that catches any [Throwable] (including [Error]) from plugin code; null when unreadable. */
    fun decodeSafe(bytes: ByteArray): HostState<S>? = try {
        decode(Json.parseToJsonElement(String(bytes, Charsets.UTF_8)))
    } catch (_: Throwable) {
        null
    }

    /** The host's state; throws [IllegalStateException] when the projection stopped on this log. */
    fun stateOf(state: HostState<S>): S = when (state) {
        is HostState.Ready -> state.state
        is HostState.Failed -> throw IllegalStateException("The projection ${delegate.id} failed at seq ${state.seq}: ${state.error}")
    }

    companion object {
        const val PREFIX = "host-"
        private val ID = Regex("[a-z0-9-]{1,64}")
    }
}

/**
 * Per-[ThreadLog] isolated cache of host [LogProjection] states (C5 / D8). Never acquires [ThreadLog.lock] while
 * invoking any plugin callback (`initial`, `apply`, `encode`, `decode`), and isolates each plugin projection behind its
 * own lock so a slow, blocking, or crashing plugin never delays core turns, core reads, snapshots, or `closeAndJoin`.
 */
internal class HostProjectionCache(
    private val log: ThreadLog,
) {
    private val slots = ConcurrentHashMap<String, Slot>()

    private data class SnapshotHead(
        val slot: Slot,
        val incarnation: Int,
        val generation: Int,
        val targetSeq: Long,
        val durableSeq: Long,
        val writable: Boolean,
        val viewClosers: List<LogRecord>,
    )

    private class Slot {
        val lock = ReentrantLock()
        var incarnation = -1
        var generation = -1
        var version = -1
        var delegateClass: Class<*>? = null
        var foldedSeq = -1L
        var snapshotSeq = -1L
        var withView = false
        var lastRecord: LogRecord? = null
        var openSpan = OpenSpan()
        var state: HostState<Any>? = null
    }

    fun <R> read(projection: HostProjection<Any>, requireRegistered: Boolean, block: (HostState<Any>) -> R): R? {
        val registered = log.store.registeredHost(projection.id, log.threadId)
        if (registered == null) {
            if (!requireRegistered) return null
            throw IllegalArgumentException("The projection ${projection.id} is not registered here.")
        }
        require(registered.version == projection.version) {
            "${projection.id} is registered at another version."
        }
        require(registered.delegate.javaClass == projection.delegate.javaClass) {
            "${projection.id} is registered by ${registered.delegate.javaClass.name}, not ${projection.delegate.javaClass.name}."
        }
        val head = log.lock.withLock {
            val current = log.use()
            SnapshotHead(
                // Attach the slot to this load before eviction can detach it. Never take slot.lock here.
                slot = slots.computeIfAbsent(projection.id) { Slot() },
                incarnation = log.incarnation,
                generation = log.store.generation,
                targetSeq = log.lastSeq,
                durableSeq = log.committedSeq,
                writable = current.writable && log.state == LogState.Open,
                viewClosers = current.viewClosers,
            )
        }
        return readSlot(projection, head, block)
    }

    private fun <R> readSlot(projection: HostProjection<Any>, head: SnapshotHead, block: (HostState<Any>) -> R): R {
        val slot = head.slot
        return slot.lock.withLock {
            val hasView = head.viewClosers.isNotEmpty()
            val needsReset = slot.state == null ||
                slot.incarnation != head.incarnation ||
                slot.generation != head.generation ||
                slot.version != projection.version ||
                slot.delegateClass != projection.delegate.javaClass ||
                slot.foldedSeq > head.targetSeq ||
                slot.withView != hasView
            var readFrom = slot.foldedSeq + 1
            if (needsReset) {
                readFrom = resetSlot(slot, projection, head)
            }
            if (readFrom <= head.targetSeq) {
                foldRange(slot, projection, readFrom, head.targetSeq)
            }
            if (hasView && !slot.withView) {
                for (closer in head.viewClosers) {
                    applyRecord(slot, projection, closer)
                }
                slot.withView = true
            }
            if (head.writable && !hasView && slot.foldedSeq >= 0 && slot.foldedSeq > slot.snapshotSeq) {
                val snapshotDue = slot.snapshotSeq < 0 ||
                    slot.foldedSeq <= ThreadLog.SMALL_LOG_SNAPSHOT_SEQ ||
                    (slot.foldedSeq - slot.snapshotSeq) >= log.store.settings.snapshotRecords
                if (snapshotDue) maybePersistSnapshot(slot, projection, head.incarnation)
            }
            val resultState = slot.state!!
            if (resultState is HostState.Failed) {
                // Do not permanently poison the slot on a transient plugin error; the next read retries cleanly from
                // the last persisted snapshot or initial() (R2 / C5).
                slot.state = null
                slot.foldedSeq = -1L
                slot.withView = false
                slot.lastRecord = null
                slot.openSpan = OpenSpan()
            }
            block(resultState)
        }
    }

    private fun resetSlot(slot: Slot, projection: HostProjection<Any>, head: SnapshotHead): Long {
        slot.incarnation = head.incarnation
        slot.generation = head.generation
        slot.version = projection.version
        slot.delegateClass = projection.delegate.javaClass
        slot.withView = false
        slot.lastRecord = null
        slot.openSpan = OpenSpan()
        val restoreLimit = minOf(head.durableSeq, head.targetSeq)
        if (restoreLimit >= 0) {
            val trusted = runCatching {
                val rows = log.store.storage().snapshots(log.logId)
                SnapshotRows.read(rows, listOf(projection), restoreLimit).trusted.firstOrNull()
            }.getOrNull()
            if (trusted != null) {
                val decoded = projection.decodeSafe(trusted.state)
                if (decoded != null) {
                    slot.state = decoded
                    slot.foldedSeq = trusted.seq
                    slot.snapshotSeq = trusted.seq
                    // If snapshot already reaches target and no view closers need open-span refs, zero reads needed.
                    return if (trusted.seq == head.targetSeq && head.viewClosers.isEmpty()) head.targetSeq + 1 else trusted.fromSeq
                }
            }
        }
        slot.state = projection.initial()
        slot.foldedSeq = -1L
        slot.snapshotSeq = -1L
        return 0L
    }

    private fun foldRange(slot: Slot, projection: HostProjection<Any>, from: Long, to: Long) {
        log.records(from, to).use { cursor ->
            while (true) {
                val record = cursor.next() ?: break
                applyRecord(slot, projection, record)
            }
        }
    }

    private fun applyRecord(slot: Slot, projection: HostProjection<Any>, record: LogRecord) {
        slot.openSpan.enter(record)
        if (record.seq > slot.foldedSeq) {
            val current = slot.state!!
            if (current is HostState.Ready) {
                val ctx = object : FoldContext {
                    override val threadId: String? get() = log.threadId
                    override fun blob(sha256: String): ByteArray = log.readBlob(sha256) ?: throw BlobMissingException(sha256)
                    override fun record(seq: Long): LogRecord =
                        slot.openSpan.find(seq, record)
                            ?: throw IllegalArgumentException("Record $seq is not in the span of record ${record.seq}.")
                }
                slot.state = projection.apply(current, record, ctx)
            }
            slot.foldedSeq = record.seq
        }
        slot.openSpan.leave(record)
        slot.lastRecord = record
    }

    private fun maybePersistSnapshot(slot: Slot, projection: HostProjection<Any>, incarnation: Int) {
        val current = slot.state ?: return
        val bytes = projection.encodeSafe(current) ?: return
        val fromSeq = slot.openSpan.from(slot.lastRecord)
        val capture = SnapshotCapture(slot.foldedSeq, fromSeq, listOf(projection to bytes))
        val rows = SnapshotRows.rows(log.logId, capture)
        if (rows.isEmpty()) return
        runCatching {
            if (log.store.writer.isOpen) {
                log.store.writer.enqueue(
                    WriteItem.Snapshot(
                        log = log,
                        rows = rows,
                        drop = emptyList(),
                        done = null,
                        incarnation = incarnation,
                        key = projection.id,
                    ),
                )
                slot.snapshotSeq = slot.foldedSeq
            }
        }
    }

    fun drop(id: String) {
        slots.remove(id)
    }

    /** Detach only. An in-flight fold may finish on its private slot without blocking eviction. */
    fun clear() {
        slots.clear()
    }
}

/** A host's projection as a runtime registers it: on the thread logs ([threads]), the host stream ([hostStream]) or both. */
internal class HostRegistration(val projection: HostProjection<*>, val threads: Boolean, val hostStream: Boolean) {
    companion object {
        @Suppress("UNCHECKED_CAST")
        fun of(projection: LogProjection<*>, threads: Boolean, hostStream: Boolean) =
            HostRegistration(HostProjection(projection as LogProjection<Any>), threads, hostStream)
    }
}

/** The formal v3 mirror used by host projections, the host stream and its test harness. */
internal object LogEvents {
    fun event(threadId: String?, record: LogRecord, blobs: BlobSource, refs: (Long) -> LogRecord? = { null }): SessionEvent =
        PublicEvents.of(threadId.orEmpty(), record, blobs, refs)
}

/** A [SessionJson] tree to and from the log's JSON; numbers keep their literal text both ways. */
internal object SessionJsons {
    private val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

    fun of(element: JsonElement): SessionJson = when (element) {
        JsonNull -> SessionJson.Null
        is JsonPrimitive -> when {
            element.isString -> SessionJson.Text(element.content)
            element.booleanOrNull != null -> SessionJson.Bool(element.booleanOrNull!!)
            else -> SessionJson.Number(element.content)
        }
        is JsonArray -> SessionJson.Array(element.map(::of))
        is JsonObject -> SessionJson.Object(element.mapValuesTo(LinkedHashMap()) { (_, value) -> of(value) })
    }

    /** [value] as JSON; throws [IllegalArgumentException] for a number that is not a JSON number. */
    fun json(value: SessionJson): JsonElement = when (value) {
        SessionJson.Null -> JsonNull
        is SessionJson.Bool -> JsonPrimitive(value.value)
        is SessionJson.Number -> {
            require(NUMBER.matches(value.literal)) { "Not a JSON number: ${value.literal}" }
            Json.parseToJsonElement(value.literal)
        }
        is SessionJson.Text -> JsonPrimitive(value.value)
        is SessionJson.Array -> JsonArray(value.values.map(::json))
        is SessionJson.Object -> JsonObject(value.values.mapValuesTo(LinkedHashMap()) { (_, child) -> json(child) })
    }
}
