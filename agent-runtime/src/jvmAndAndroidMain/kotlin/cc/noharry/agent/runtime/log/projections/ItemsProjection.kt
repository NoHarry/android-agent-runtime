package cc.noharry.agent.runtime.log.projections

import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.log.FoldContext
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.Projection
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.FieldReader
import cc.noharry.agent.runtime.log.records.FieldWriter
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.RunFinishedRecord
import cc.noharry.agent.runtime.log.records.Shape
import cc.noharry.agent.runtime.log.records.Values
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** One span of a turn: its id and its first and last records (`to` is -1 while it is open). */
internal data class TurnSpan(val span: String, val from: Long, val to: Long = -1) {
    companion object : Shape<TurnSpan>() {
        private val span = required("span", Values.STRING)
        private val from = required("from", Values.LONG)
        private val to = required("to", Values.LONG)

        override fun write(value: TurnSpan, out: FieldWriter) {
            out[span] = value.span
            out[from] = value.from
            out[to] = value.to
        }

        override fun read(fields: FieldReader) = TurnSpan(fields[span], fields[from], fields[to])
    }
}

/**
 * A turn of the thread's index (P4): its spans, or the `import.turn` an imported turn is; how its last span ended, and
 * whether repair ended it ([recovered]: a process death cut it, and the host may run it again).
 */
internal class TurnEntry(val turnId: String) {
    internal val spanList = ArrayList<TurnSpan>()
    var status: TurnStatus? = null
        internal set
    var recovered: Boolean = false
        internal set

    val spans: List<TurnSpan> get() = spanList.toList()

    /** The execution of its latest span (a span's id is its run's execution id). */
    val lastSpan: String? get() = spanList.lastOrNull()?.span

    /** Whether its last span ended, and not by repair: a host repeating its id is given its result again (4.2). */
    val finished: Boolean get() = status != null && !recovered && spanList.lastOrNull()?.to?.let { it >= 0 } == true

    companion object : Shape<TurnEntry>() {
        private val turnId = required("turnId", Values.STRING)
        private val spans = optionalList("spans", TurnSpan.asValue)
        private val status = optional("status", Values.enum<TurnStatus>())
        private val recovered = flag("recovered")

        override fun write(value: TurnEntry, out: FieldWriter) {
            out[turnId] = value.turnId
            out[spans] = value.spanList
            out[status] = value.status
            out[recovered] = value.recovered
        }

        override fun read(fields: FieldReader) = TurnEntry(fields[turnId]).apply {
            spanList += fields[this@Companion.spans]
            status = fields[this@Companion.status]
            recovered = fields[this@Companion.recovered]
        }
    }
}

/**
 * P4's state: every turn of the thread in order ([turns], an index), and the items of the newest [ItemsProjection.WINDOW]
 * turns that ran here ([window]); an older turn's items are folded from its spans' records when asked (section 11), and
 * an imported turn's are read from its `import.turn`. [open] is the turn of the open span.
 */
internal class ItemsState {
    internal val turnMap = LinkedHashMap<String, TurnEntry>()
    internal val windowMap = LinkedHashMap<String, TurnItems>()
    internal val turnRevisions = HashMap<String, Long>()
    internal var turnOrderGeneration = 0L
    private var nextRevision = 1L
    var open: String? = null
        internal set

    val turns: List<TurnEntry> get() = turnMap.values.toList()

    fun turn(turnId: String): TurnEntry? = turnMap[turnId]

    /** The items of [turnId] the window keeps, as a copy; null when it keeps none. */
    fun windowCopy(turnId: String): TurnItems? = windowMap[turnId]?.let { TurnItems.decode(TurnItems.encode(it)) }

    internal fun markDirty(turnId: String): Long = (nextRevision++).also { turnRevisions[turnId] = it }
}

/**
 * P4, the items and turns (`docs/design/log-as-source-detail.md` 3.3): what turn snapshots (`.data/turns`) and the
 * runtime's per-turn event projection kept, from the records of each turn's spans ([TurnItems]) and `import.turn`. Read by
 * `AgentThread.items`, a turn's result and its replay, the attempt count of a turn run again, and the diagnostics'
 * lookup of a turn's execution; a running turn's events are its records' changes ([TurnItems.apply]).
 */
internal object ItemsProjection : cc.noharry.agent.runtime.log.IncrementalSnapshotProjection<ItemsState> {
    override val id: String = "items"
    override val version: Int = 10

    private const val MANIFEST_MAGIC = 0x41474938 // "AGI8"
    private const val TURN_CHUNK_MAGIC = 0x41474943 // "AGIC"
    private const val TURN_CHUNK_SIZE = 64

    private data class TurnPartRef(val startPart: Int, val partCount: Int, val revision: Long)
    private data class TurnChunkRef(val startPart: Int, val partCount: Int, val entryCount: Int)
    private data class Checkpoint(
        val turnParts: Map<String, TurnPartRef>,
        val turnChunks: List<TurnChunkRef>,
        val chunkedTurnCount: Int,
        val orderGeneration: Long,
        val nextPart: Int,
    )

    /** The turns whose items the state keeps (section 11). */
    const val WINDOW = 20

    override fun initial(): ItemsState = ItemsState()

    override fun apply(state: ItemsState, record: LogRecord, ctx: FoldContext): ItemsState {
        val type = record.recordType ?: return state
        val blobs = BlobSource { ctx.blob(it) }
        when (type) {
            RecordType.RUN_STARTED -> started(state, record)
            else -> {
                val turnId = state.open ?: return state
                val entry = state.turnMap[turnId] ?: return state
                if (record.span == null || record.span != entry.lastSpan) return state
                state.windowMap[turnId]?.let { items ->
                    items.apply(record, blobs)
                    state.markDirty(turnId)
                }
                if (type == RecordType.RUN_FINISHED) {
                    val finished = RunFinishedRecord.decode(record, blobs)
                    entry.status = finished.status
                    entry.recovered = finished.recovered
                    entry.spanList[entry.spanList.size - 1] = entry.spanList.last().copy(to = record.seq)
                    state.open = null
                }
            }
        }
        return state
    }

    /** A span of a turn starts: the turn moves to the end, and the window keeps its items from this span on. */
    private fun started(state: ItemsState, record: LogRecord) {
        val span = record.span ?: return
        val turnId = record.turn ?: return
        val existing = state.turnMap.remove(turnId)
        if (existing != null && turnId !in state.windowMap) state.turnOrderGeneration++
        val entry = existing ?: TurnEntry(turnId)
        state.turnMap[turnId] = entry
        val items = state.windowMap.remove(turnId) ?: TurnItems(turnId).also { it.firstSpan = entry.spanList.size }
        entry.spanList += TurnSpan(span, record.seq)
        entry.status = null
        entry.recovered = false
        state.windowMap[turnId] = items
        while (state.windowMap.size > WINDOW) {
            val evicted = state.windowMap.keys.first()
            state.windowMap.remove(evicted)
            state.turnRevisions.remove(evicted)
        }
        items.apply(record, BlobSource.NONE)
        state.markDirty(turnId)
        state.open = turnId
    }

    override fun encode(state: ItemsState): JsonElement = StateShape.encode(state)

    override fun decode(json: JsonElement): ItemsState =
        StateShape.decode(json as? JsonObject ?: throw RecordFormatException("an items state is an object"))

    override fun encodeIncremental(state: ItemsState, committedCheckpoint: Any?): cc.noharry.agent.runtime.log.IncrementalEncodeResult {
        val cp = committedCheckpoint as? Checkpoint
        val allTurns = state.turnMap.values.toList()
        val canReuse = cp != null && cp.orderGeneration == state.turnOrderGeneration && allTurns.size >= cp.chunkedTurnCount
        var nextPart = if (canReuse) cp!!.nextPart else 1
        val encodedParts = ArrayList<Pair<Int, ByteArray>>()
        val dropParts = ArrayList<Int>()
        val newTurnChunks = ArrayList<TurnChunkRef>()
        var chunkedTurnCount = 0
        if (canReuse) {
            newTurnChunks += cp!!.turnChunks
            chunkedTurnCount = cp.chunkedTurnCount
            collectEvictedWindowParts(cp, state, dropParts)
        }
        val chunked = packImmutableTurnChunks(allTurns, state, chunkedTurnCount, nextPart, encodedParts, newTurnChunks)
        chunkedTurnCount = chunked.first
        nextPart = chunked.second
        val (newTurnParts, updatedNextPart) = encodeWindowParts(state, if (canReuse) cp else null, nextPart, encodedParts, dropParts)
        val manifest = encodeManifest(newTurnChunks, allTurns.subList(chunkedTurnCount, allTurns.size), newTurnParts, state.open)
        val allParts = ArrayList<Pair<Int, ByteArray>>(1 + encodedParts.size).apply {
            add(0 to manifest)
            addAll(encodedParts)
        }
        return cc.noharry.agent.runtime.log.IncrementalEncodeResult(
            incremental = canReuse,
            parts = allParts,
            dropParts = if (canReuse) dropParts else emptyList(),
            checkpoint = Checkpoint(newTurnParts, newTurnChunks, chunkedTurnCount, state.turnOrderGeneration, updatedNextPart),
        )
    }

    private fun collectEvictedWindowParts(cp: Checkpoint, state: ItemsState, dropParts: MutableList<Int>) {
        for ((oldTurnId, oldRef) in cp.turnParts) {
            if (oldTurnId !in state.windowMap) {
                for (i in 0 until oldRef.partCount) dropParts += oldRef.startPart + i
            }
        }
    }

    private fun packImmutableTurnChunks(
        allTurns: List<TurnEntry>,
        state: ItemsState,
        initialChunked: Int,
        initialNextPart: Int,
        encodedParts: MutableList<Pair<Int, ByteArray>>,
        newTurnChunks: MutableList<TurnChunkRef>,
    ): Pair<Int, Int> {
        var chunkedTurnCount = initialChunked
        var nextPart = initialNextPart
        var immutableEnd = chunkedTurnCount
        while (immutableEnd < allTurns.size) {
            val candidate = allTurns[immutableEnd]
            if (candidate.turnId in state.windowMap || candidate.status == null) break
            immutableEnd++
        }
        while (immutableEnd - chunkedTurnCount >= TURN_CHUNK_SIZE) {
            val sliceTurns = allTurns.subList(chunkedTurnCount, chunkedTurnCount + TURN_CHUNK_SIZE)
            val slices = cc.noharry.agent.runtime.log.store.LogSchema.parts(encodeTurnChunk(sliceTurns))
            slices.forEachIndexed { idx, slice -> encodedParts += (nextPart + idx) to slice }
            newTurnChunks += TurnChunkRef(nextPart, slices.size, sliceTurns.size)
            nextPart += slices.size
            chunkedTurnCount += sliceTurns.size
        }
        return chunkedTurnCount to nextPart
    }

    private fun encodeWindowParts(
        state: ItemsState,
        cp: Checkpoint?,
        initialNextPart: Int,
        encodedParts: MutableList<Pair<Int, ByteArray>>,
        dropParts: MutableList<Int>,
    ): Pair<LinkedHashMap<String, TurnPartRef>, Int> {
        var nextPart = initialNextPart
        val newTurnParts = LinkedHashMap<String, TurnPartRef>(state.windowMap.size)
        for ((turnId, items) in state.windowMap) {
            val rev = state.turnRevisions[turnId] ?: state.markDirty(turnId)
            val prev = cp?.turnParts?.get(turnId)
            if (prev != null && prev.revision == rev) {
                newTurnParts[turnId] = prev
                continue
            }
            val slices = cc.noharry.agent.runtime.log.store.LogSchema.parts(TurnItems.encode(items).toString().toByteArray(Charsets.UTF_8))
            val startPart = if (prev != null && prev.partCount == slices.size) {
                prev.startPart
            } else {
                if (prev != null) for (i in 0 until prev.partCount) dropParts += prev.startPart + i
                nextPart.also { nextPart += slices.size }
            }
            slices.forEachIndexed { idx, slice -> encodedParts += (startPart + idx) to slice }
            newTurnParts[turnId] = TurnPartRef(startPart, slices.size, rev)
        }
        return newTurnParts to nextPart
    }

    override fun decodeIncremental(parts: Map<Int, ByteArray>): Pair<ItemsState, Any> {
        val manifestBytes = parts[0] ?: throw RecordFormatException("missing items manifest part 0")
        val reader = SnapshotBinaryReader(manifestBytes)
        reader.expectMagic(MANIFEST_MAGIC)
        val state = ItemsState()
        val (turnChunks, chunkedTurnCount, afterChunksNext) = decodeTurnChunks(reader, parts, state)
        repeat(reader.takeCount(10)) {
            val entry = readTurnEntry(reader)
            state.turnMap[entry.turnId] = entry
        }
        val (turnParts, nextPart) = decodeWindowEntries(reader, parts, state, afterChunksNext)
        state.open = reader.takeNullableString()
        reader.expectEnd()
        return state to Checkpoint(turnParts, turnChunks, chunkedTurnCount, state.turnOrderGeneration, nextPart)
    }

    private fun decodeTurnChunks(
        reader: SnapshotBinaryReader,
        parts: Map<Int, ByteArray>,
        state: ItemsState,
    ): Triple<ArrayList<TurnChunkRef>, Int, Int> {
        val chunkCount = reader.takeCount(12)
        val turnChunks = ArrayList<TurnChunkRef>(chunkCount)
        var nextPart = 1
        var chunkedTurnCount = 0
        repeat(chunkCount) {
            val startPart = reader.takeInt()
            val partCount = reader.takeInt()
            val entryCount = reader.takeInt()
            if (startPart < 1 || partCount < 1 || entryCount < 1) {
                throw RecordFormatException("invalid items turn chunk ($startPart, $partCount, $entryCount)")
            }
            val raw = joinParts(parts, startPart, partCount, "items turn chunk")
            for (entry in decodeTurnChunk(raw, entryCount)) state.turnMap[entry.turnId] = entry
            turnChunks += TurnChunkRef(startPart, partCount, entryCount)
            chunkedTurnCount += entryCount
            nextPart = maxOf(nextPart, startPart + partCount)
        }
        return Triple(turnChunks, chunkedTurnCount, nextPart)
    }

    private fun decodeWindowEntries(
        reader: SnapshotBinaryReader,
        parts: Map<Int, ByteArray>,
        state: ItemsState,
        initialNextPart: Int,
    ): Pair<LinkedHashMap<String, TurnPartRef>, Int> {
        val windowCount = reader.takeCount(12)
        val turnParts = LinkedHashMap<String, TurnPartRef>(windowCount)
        var nextPart = initialNextPart
        repeat(windowCount) {
            val turnId = reader.takeString()
            val startPart = reader.takeInt()
            val partCount = reader.takeInt()
            if (startPart < 1 || partCount < 1) throw RecordFormatException("invalid items window part ($startPart, $partCount)")
            val raw = joinParts(parts, startPart, partCount, "items window")
            val parsed = kotlinx.serialization.json.Json.parseToJsonElement(String(raw, Charsets.UTF_8)) as? JsonObject
                ?: throw RecordFormatException("a TurnItems snapshot entry must be a JSON object")
            val item = TurnItems.decode(parsed)
            if (item.turnId != turnId) throw RecordFormatException("items window turnId mismatch: ${item.turnId} != $turnId")
            state.windowMap[turnId] = item
            turnParts[turnId] = TurnPartRef(startPart, partCount, state.markDirty(turnId))
            nextPart = maxOf(nextPart, startPart + partCount)
        }
        return turnParts to nextPart
    }

    private fun joinParts(parts: Map<Int, ByteArray>, startPart: Int, partCount: Int, label: String): ByteArray {
        val slices = (0 until partCount).map { idx ->
            val slice = parts[startPart + idx] ?: throw RecordFormatException("missing $label part ${startPart + idx}")
            idx to slice
        }
        return cc.noharry.agent.runtime.log.store.LogSchema.join(slices)
            ?: throw RecordFormatException("incomplete $label at part $startPart")
    }

    private fun encodeTurnChunk(entries: List<TurnEntry>): ByteArray {
        val out = SnapshotBinaryWriter(entries.size * 48 + 16)
        out.putInt(TURN_CHUNK_MAGIC)
        out.putInt(entries.size)
        for (entry in entries) writeTurnEntry(out, entry)
        return out.toByteArray()
    }

    private fun decodeTurnChunk(bytes: ByteArray, expectedCount: Int): List<TurnEntry> {
        val reader = SnapshotBinaryReader(bytes)
        reader.expectMagic(TURN_CHUNK_MAGIC)
        val count = reader.takeCount(10)
        if (count != expectedCount) throw RecordFormatException("items turn chunk count mismatch: $count != $expectedCount")
        val entries = ArrayList<TurnEntry>(count)
        repeat(count) { entries += readTurnEntry(reader) }
        reader.expectEnd()
        return entries
    }

    private fun writeTurnEntry(out: SnapshotBinaryWriter, entry: TurnEntry) {
        out.putString(entry.turnId)
        out.putInt(entry.spanList.size)
        for (span in entry.spanList) {
            out.putString(span.span)
            out.putLong(span.from)
            out.putLong(span.to)
        }
        out.putNullableString(entry.status?.name)
        out.putBoolean(entry.recovered)
    }

    private fun readTurnEntry(reader: SnapshotBinaryReader): TurnEntry {
        val entry = TurnEntry(reader.takeString())
        val spanCount = reader.takeCount(20)
        entry.spanList.ensureCapacity(spanCount)
        repeat(spanCount) { entry.spanList += TurnSpan(reader.takeString(), reader.takeLong(), reader.takeLong()) }
        val statusName = reader.takeNullableString()
        entry.status = statusName?.let {
            try {
                TurnStatus.valueOf(it)
            } catch (_: IllegalArgumentException) {
                throw RecordFormatException("invalid TurnStatus '$it'")
            }
        }
        entry.recovered = reader.takeBoolean()
        return entry
    }

    private fun encodeManifest(
        turnChunks: List<TurnChunkRef>,
        tailTurns: List<TurnEntry>,
        windowParts: Map<String, TurnPartRef>,
        open: String?,
    ): ByteArray {
        val out = SnapshotBinaryWriter(256 + turnChunks.size * 12 + tailTurns.size * 48 + windowParts.size * 24)
        out.putInt(MANIFEST_MAGIC)
        out.putInt(turnChunks.size)
        for (chunk in turnChunks) {
            out.putInt(chunk.startPart)
            out.putInt(chunk.partCount)
            out.putInt(chunk.entryCount)
        }
        out.putInt(tailTurns.size)
        for (entry in tailTurns) writeTurnEntry(out, entry)
        out.putInt(windowParts.size)
        for ((turnId, ref) in windowParts) {
            out.putString(turnId)
            out.putInt(ref.startPart)
            out.putInt(ref.partCount)
        }
        out.putNullableString(open)
        return out.toByteArray()
    }

    private object StateShape : Shape<ItemsState>() {
        private val turns = optionalList("turns", TurnEntry.asValue)
        private val window = optionalList("window", TurnItems.asValue)
        private val open = optional("open", Values.STRING)

        override fun write(value: ItemsState, out: FieldWriter) {
            out[turns] = value.turnMap.values.toList()
            out[window] = value.windowMap.values.toList()
            out[open] = value.open
        }

        override fun read(fields: FieldReader) = ItemsState().apply {
            fields[this@StateShape.turns].forEach { turnMap[it.turnId] = it }
            fields[this@StateShape.window].forEach { windowMap[it.turnId] = it }
            open = fields[this@StateShape.open]
        }
    }
}
