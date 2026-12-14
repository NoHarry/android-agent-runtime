package cc.noharry.agent.runtime.log.projections

import cc.noharry.agent.kernel.core.loop.ModelImageRequestView
import cc.noharry.agent.runtime.log.FoldContext
import cc.noharry.agent.runtime.log.IMAGE_OMITTED
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.Projection
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.RequestHeader
import cc.noharry.agent.runtime.log.RequestHeaders
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.FieldReader
import cc.noharry.agent.runtime.log.records.FieldWriter
import cc.noharry.agent.runtime.log.records.HistoryEditRecord
import cc.noharry.agent.runtime.log.records.ImageViewJson
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.LoggedTool
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.ModelRefShape
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.NodeId
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.RequestHeaderRecord
import cc.noharry.agent.runtime.log.records.RequestToolsRecord
import cc.noharry.agent.runtime.log.records.RoundOutcomeRecord
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.Shape
import cc.noharry.agent.runtime.log.records.Values
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * A message of the model's history (`docs/design/log-as-source-detail.md` 3.3, P1): [id] names it for edits, [span] is
 * the span it belongs to (that of its `message` record; an edit's messages take the span of the node they replace or
 * follow), [message] is its `m` with every reference resolved and its images named by their blobs.
 */
internal data class HistoryNode(val id: NodeId, val span: String?, val origin: MessageOrigin, val message: LoggedMessage) {
    /** The model message, its images read from [blobs]. */
    fun toModelMessage(blobs: BlobSource): ModelMessage = message.toModelMessage { it.toModelImage(blobs) }

    /** The model message without its images, which are not read: what the loop's checks of its history look at. */
    fun textMessage(): ModelMessage = message.copy(images = emptyList()).toModelMessage { error("A message without images reads none.") }

    /** This node with its [fold] oldest images in text, as [view] folds them; their bytes are then never read. */
    internal fun viewed(fold: Int, view: ModelImageRequestView): HistoryNode {
        if (fold == 0) return this
        val text = (message.content as LoggedText.Inline).text + message.images.take(fold).joinToString("") { view.placeholder(it.sourcePath) }
        return copy(message = message.copy(content = LoggedText.Inline(text), images = message.images.drop(fold)))
    }
}

/**
 * A run of the history: the nodes of a span and of the spans that continue it ([HistoryState.chainOf]), in history
 * order; [span] is the chain's first span. Another run's nodes may lie between them (a recorded turn while the run
 * waited for an answer), so they need not be consecutive.
 */
internal data class HistoryRun(val span: String?, val nodes: List<HistoryNode>)

/**
 * P1's state: the header in force, the history's nodes in order, and the input tokens of the latest round taken
 * ([lastInputTokens], as 0.5's history kept them). Changed in place by
 * [HistoryProjection.apply]; read it under the log's lock (`ThreadLog.read`). What it hands out are copies.
 */
internal class HistoryState {
    var header: RequestHeader? = null
        internal set

    internal val nodeList = ArrayList<HistoryNode>()

    /** The history, oldest first, as it is now. */
    val nodes: List<HistoryNode> get() = nodeList.toList()

    /**
     * The input tokens of the latest round the loop took (`round.outcome`): its last response's, when that reported
     * any; capped at `Int.MAX_VALUE`, as the loop's budget counted them.
     */
    var lastInputTokens: Long? = null
        internal set

    /** The request and input tokens of the latest `model.response`, which a `round.outcome` may take. */
    internal var lastResponse: Long? = null
    internal var lastResponseInput: Long = 0

    /** Span -> the span it continues (`run.started.continues`). */
    internal val continuing = LinkedHashMap<String, String>()

    /** The first spans of the chains that replaced other runs' nodes by a checkpoint (a `COMPACTION` edit). */
    internal val checkpointedChains = LinkedHashSet<String>()

    /** Bumped on every `history.edit` so incremental snapshots detect non-append mutations cleanly (C6). */
    internal var editGeneration: Long = 0L

    /** Span -> the span it continues, as it is now. */
    val continues: Map<String, String> get() = LinkedHashMap(continuing)

    /** The history as model messages, every image read from [blobs]. */
    fun messages(blobs: BlobSource): List<ModelMessage> = nodeList.map { it.toModelMessage(blobs) }

    /** The nodes from [from] to [to], both included; throws [RecordFormatException] when [to] is before [from]. */
    fun nodesIn(from: NodeId, to: NodeId): List<HistoryNode> = nodesIn(from, to, emptyList())

    /** The nodes from [from] to [to] but those in [except], which lie strictly between them. */
    fun nodesIn(from: NodeId, to: NodeId, except: List<NodeId>): List<HistoryNode> {
        val range = range(from, to, except)
        return range.indices.filter { it !in range.kept }.map { nodeList[it] }
    }

    /** Where [id] is in the history; throws [RecordFormatException] when it is not there. */
    fun indexOf(id: NodeId): Int =
        nodeList.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: throw RecordFormatException("no node $id in the history")

    /** The first span of [span]'s chain: the span it continues, and so on. */
    fun chainOf(span: String): String {
        var current = span
        val seen = HashSet<String>()
        while (seen.add(current)) current = continuing[current] ?: return current
        return current
    }

    /** The run [span] belongs to: every node of its chain, in history order; no nodes when it has none yet. */
    fun run(span: String): HistoryRun {
        val chain = chainOf(span)
        return HistoryRun(chain, nodeList.filter { node -> node.span?.let(::chainOf) == chain })
    }

    /** The history's runs, each a chain's nodes, ordered by their last node: the newest run is the last. */
    fun runs(): List<HistoryRun> {
        val byChain = LinkedHashMap<String?, MutableList<HistoryNode>>()
        nodeList.forEach { node -> byChain.getOrPut(node.span?.let(::chainOf)) { ArrayList() } += node }
        val last = nodeList.withIndex().associate { (index, node) -> node.id to index }
        return byChain.entries.sortedBy { (_, nodes) -> last.getValue(nodes.last().id) }.map { (chain, nodes) -> HistoryRun(chain, nodes) }
    }

    /** Whether the run of [span] replaced other runs' nodes by a checkpoint (one conversation compaction a run). */
    fun checkpointed(span: String): Boolean = chainOf(span) in checkpointedChains

    /**
     * The request a `model.request` of purpose `TURN` sends now (2.4): the history through the header's image view, under
     * the header in force. Only the images the view keeps are read from [blobs].
     */
    fun turnRequest(blobs: BlobSource): ModelRequest {
        val header = checkNotNull(header) { "No request.header is in force." }
        return header.request(viewedMessages(header.imageRequestView(), blobs))
    }

    /**
     * The history as [view] shows it to the model: the oldest images it folds are text, and only the images it keeps are
     * read from [blobs]. What a turn request carries under a header with that view.
     */
    fun viewedMessages(view: ModelImageRequestView, blobs: BlobSource): List<ModelMessage> {
        val folds = view.foldedPerMessage(nodeList.map { it.message.images.size })
        return nodeList.mapIndexed { index, node -> node.viewed(folds[index], view).toModelMessage(blobs) }
    }

    /** The indexes from [from] to [to] and those of the nodes in [except] among them, checked. */
    internal fun range(from: NodeId, to: NodeId, except: List<NodeId>): EditRange {
        val first = indexOf(from)
        val last = indexOf(to)
        if (last < first) throw RecordFormatException("node $to is before node $from")
        val kept = except.mapTo(HashSet()) { id ->
            indexOf(id).takeIf { it in first + 1 until last } ?: throw RecordFormatException("node $id is not strictly between $from and $to")
        }
        if (kept.size != except.size) throw RecordFormatException("a node is excepted twice")
        return EditRange(first..last, kept)
    }

    /** Indexes of the history an edit covers, and those among them it leaves alone. */
    internal class EditRange(val indices: IntRange, val kept: Set<Int>)
}

/**
 * P1, the model's history (`docs/design/log-as-source-detail.md` 3.3): the header in force (2.2) and the surface (2.3),
 * folded from `request.header`, `request.tools`, `message`, `history.edit`, `model.response`, `round.outcome`,
 * `run.started` and `thread.imported` (the input tokens an imported thread starts from). What the next request sends is a function of this state alone ([HistoryState.turnRequest],
 * `CompactionRequests`).
 */
internal object HistoryProjection : cc.noharry.agent.runtime.log.IncrementalSnapshotProjection<HistoryState> {
    override val id: String = "history"
    override val version: Int = 7

    private const val MANIFEST_MAGIC = 0x41474837 // "AGH7"
    private const val CHUNK_MAGIC = 0x41474843 // "AGHC"
    private const val TARGET_CHUNK_BYTES = 192 * 1024

    private data class ChunkMeta(val startPart: Int, val partCount: Int, val nodeCount: Int)
    private data class Checkpoint(val persistedNodes: Int, val chunks: List<ChunkMeta>, val nextPart: Int, val editGeneration: Long)

    override fun initial(): HistoryState = HistoryState()

    override fun apply(state: HistoryState, record: LogRecord, ctx: FoldContext): HistoryState {
        val blobs = BlobSource { ctx.blob(it) }
        when (record.recordType) {
            RecordType.REQUEST_HEADER -> state.header = RequestHeaders.fold(state.header, RequestHeaderRecord.decode(record, blobs))
            RecordType.REQUEST_TOOLS -> state.header = RequestHeaders.fold(state.header, RequestToolsRecord.decode(record, blobs))
            RecordType.MESSAGE -> {
                val message = MessageRecord.decode(record, blobs)
                state.nodeList += HistoryNode(NodeId(record.seq), record.span, message.origin, resolved(message.m, ctx, blobs))
            }
            RecordType.HISTORY_EDIT -> edit(state, record, HistoryEditRecord.decode(record, blobs), ctx, blobs)
            RecordType.MODEL_RESPONSE -> ModelResponseRecord.decode(record, blobs).let { response ->
                state.lastResponse = response.request
                state.lastResponseInput = response.usage.input
            }
            RecordType.ROUND_OUTCOME -> taken(state, RoundOutcomeRecord.decode(record, blobs))
            RecordType.RUN_STARTED -> {
                val continued = RunStartedRecord.decode(record, blobs).continues
                if (continued != null && record.span != null) state.continuing[record.span] = continued
            }
            else -> Unit
        }
        return state
    }

    override fun encode(state: HistoryState): JsonElement = StateShape.encode(state)

    override fun decode(json: JsonElement): HistoryState =
        StateShape.decode(json as? JsonObject ?: throw RecordFormatException("a history state is an object"))

    override fun encodeIncremental(state: HistoryState, committedCheckpoint: Any?): cc.noharry.agent.runtime.log.IncrementalEncodeResult {
        val cp = committedCheckpoint as? Checkpoint
        val canAppend = cp != null && cp.editGeneration == state.editGeneration && state.nodeList.size >= cp.persistedNodes
        val baseChunks = if (canAppend) cp!!.chunks else emptyList()
        val startNode = if (canAppend) cp!!.persistedNodes else 0
        var nextPart = if (canAppend) cp!!.nextPart else 1
        val newChunks = ArrayList<ChunkMeta>(baseChunks.size + 2)
        newChunks += baseChunks
        val encodedParts = ArrayList<Pair<Int, ByteArray>>()
        var cursor = startNode
        while (cursor < state.nodeList.size) {
            val chunkStart = cursor
            val body = SnapshotBinaryWriter(4096)
            var count = 0
            while (cursor < state.nodeList.size) {
                writeNode(body, state.nodeList[cursor])
                cursor++
                count++
                if (body.size >= TARGET_CHUNK_BYTES) break
            }
            val bodyBytes = body.toByteArray()
            val wrapped = SnapshotBinaryWriter(8 + bodyBytes.size)
            wrapped.putInt(CHUNK_MAGIC)
            wrapped.putInt(count)
            wrapped.putBytes(bodyBytes)
            val slices = cc.noharry.agent.runtime.log.store.LogSchema.parts(wrapped.toByteArray())
            val startPart = nextPart
            slices.forEachIndexed { idx, slice -> encodedParts += (startPart + idx) to slice }
            newChunks += ChunkMeta(startPart, slices.size, count)
            nextPart += slices.size
        }
        val manifest = encodeManifest(state, newChunks)
        val allParts = ArrayList<Pair<Int, ByteArray>>(1 + encodedParts.size)
        allParts += 0 to manifest
        allParts += encodedParts
        val checkpoint = Checkpoint(state.nodeList.size, newChunks, nextPart, state.editGeneration)
        return cc.noharry.agent.runtime.log.IncrementalEncodeResult(
            incremental = canAppend,
            parts = allParts,
            dropParts = emptyList(),
            checkpoint = checkpoint,
        )
    }

    override fun decodeIncremental(parts: Map<Int, ByteArray>): Pair<HistoryState, Any> {
        val manifestBytes = parts[0] ?: throw RecordFormatException("missing history manifest part 0")
        val reader = SnapshotBinaryReader(manifestBytes)
        reader.expectMagic(MANIFEST_MAGIC)
        val state = HistoryState()
        state.header = readHeader(reader)
        state.lastInputTokens = reader.takeNullableLong()
        state.lastResponse = reader.takeNullableLong()
        state.lastResponseInput = reader.takeLong()
        repeat(reader.takeCount(8)) { state.continuing[reader.takeString()] = reader.takeString() }
        repeat(reader.takeCount(4)) { state.checkpointedChains += reader.takeString() }
        val totalNodes = reader.takeCount(0)
        val chunkCount = reader.takeCount(12)
        val chunks = ArrayList<ChunkMeta>(chunkCount)
        repeat(chunkCount) {
            val startPart = reader.takeInt()
            val partCount = reader.takeInt()
            val nodeCount = reader.takeInt()
            if (startPart < 1 || partCount < 1 || nodeCount < 1) {
                throw RecordFormatException("invalid history chunk metadata ($startPart, $partCount, $nodeCount)")
            }
            chunks += ChunkMeta(startPart, partCount, nodeCount)
        }
        reader.expectEnd()
        if (chunks.sumOf { it.nodeCount } != totalNodes) {
            throw RecordFormatException("history chunk node count mismatch")
        }
        state.nodeList.ensureCapacity(totalNodes)
        for (chunk in chunks) {
            val slices = (0 until chunk.partCount).map { idx ->
                val slice = parts[chunk.startPart + idx]
                    ?: throw RecordFormatException("missing history chunk part ${chunk.startPart + idx}")
                idx to slice
            }
            val raw = cc.noharry.agent.runtime.log.store.LogSchema.join(slices)
                ?: throw RecordFormatException("incomplete history chunk at part ${chunk.startPart}")
            val chunkReader = SnapshotBinaryReader(raw)
            chunkReader.expectMagic(CHUNK_MAGIC)
            val count = chunkReader.takeInt()
            if (count != chunk.nodeCount) throw RecordFormatException("history chunk count $count != ${chunk.nodeCount}")
            repeat(count) { state.nodeList += readNode(chunkReader) }
            chunkReader.expectEnd()
        }
        val nextPart = chunks.maxOfOrNull { it.startPart + it.partCount } ?: 1
        return state to Checkpoint(state.nodeList.size, chunks, nextPart, state.editGeneration)
    }

    private fun encodeManifest(state: HistoryState, chunks: List<ChunkMeta>): ByteArray {
        val out = SnapshotBinaryWriter(512 + chunks.size * 12)
        out.putInt(MANIFEST_MAGIC)
        writeHeader(out, state.header)
        out.putNullableLong(state.lastInputTokens)
        out.putNullableLong(state.lastResponse)
        out.putLong(state.lastResponseInput)
        out.putInt(state.continuing.size)
        state.continuing.forEach { (k, v) -> out.putString(k); out.putString(v) }
        out.putInt(state.checkpointedChains.size)
        state.checkpointedChains.forEach(out::putString)
        out.putInt(state.nodeList.size)
        out.putInt(chunks.size)
        for (chunk in chunks) {
            out.putInt(chunk.startPart)
            out.putInt(chunk.partCount)
            out.putInt(chunk.nodeCount)
        }
        return out.toByteArray()
    }

    private fun writeHeader(out: SnapshotBinaryWriter, header: RequestHeader?) {
        out.putBoolean(header != null)
        if (header == null) return
        out.putInt(header.systemParts.size)
        header.systemParts.forEach(out::putString)
        out.putInt(header.tools.size)
        header.tools.forEach { tool ->
            out.putString(tool.name)
            out.putString(tool.schemaJson)
            out.putNullableString(tool.description.takeIf { it.isNotEmpty() })
            out.putBoolean(tool.deferred)
        }
        val model = header.model
        out.putBoolean(model != null)
        if (model != null) {
            out.putString(model.providerId)
            out.putString(model.modelId)
            out.putNullableString(model.variant)
        }
        out.putNullableString(header.promptCacheKey)
        out.putNullableString(header.toolChoice)
        out.putBoolean(header.imageView.enabled)
        out.putInt(header.imageView.keepNewest)
        out.putInt(header.imageView.foldStep ?: -1)
        out.putString(header.wire)
    }

    private fun readHeader(reader: SnapshotBinaryReader): RequestHeader? {
        if (!reader.takeBoolean()) return null
        val sysCount = reader.takeCount(4)
        val systemParts = ArrayList<String>(sysCount).also { list -> repeat(sysCount) { list += reader.takeString() } }
        val toolCount = reader.takeCount(12)
        val tools = ArrayList<cc.noharry.agent.spi.model.ModelTool>(toolCount)
        repeat(toolCount) {
            val name = reader.takeString()
            val schema = reader.takeString()
            val description = reader.takeNullableString().orEmpty()
            val deferred = reader.takeBoolean()
            tools += cc.noharry.agent.spi.model.ModelTool(name, schema, deferred, description)
        }
        val model = if (reader.takeBoolean()) {
            cc.noharry.agent.spi.model.ModelRef(reader.takeString(), reader.takeString(), reader.takeNullableString())
        } else null
        val cacheKey = reader.takeNullableString()
        val toolChoice = reader.takeNullableString()
        val imgEnabled = reader.takeBoolean()
        val keepNewest = reader.takeInt()
        val rawFoldStep = reader.takeInt()
        val foldStep = when {
            rawFoldStep == -1 -> null
            rawFoldStep > 0 -> rawFoldStep
            else -> throw RecordFormatException("invalid image view foldStep $rawFoldStep")
        }
        val imgView = ImageViewJson(imgEnabled, keepNewest, foldStep)
        return RequestHeader(systemParts, tools, model, cacheKey, toolChoice, imgView, reader.takeString())
    }

    private fun writeNode(out: SnapshotBinaryWriter, node: HistoryNode) {
        out.putLong(node.id.seq)
        out.putInt(node.id.inserted ?: -1)
        out.putNullableString(node.span)
        out.putString(node.origin.name)
        val m = node.message
        out.putString(m.role)
        out.putString((m.content as? LoggedText.Inline ?: throw RecordFormatException("unresolved content ref")).text)
        out.putInt(m.images.size)
        for (img in m.images) {
            out.putString(img.sha256); out.putString(img.mediaType); out.putLong(img.size)
            out.putString(img.sourcePath); out.putString(img.detail)
        }
        out.putNullableString(m.toolCallId)
        out.putNullableString(m.toolName)
        out.putNullableString(m.args?.let { (it as? LoggedText.Inline ?: throw RecordFormatException("unresolved args ref")).text })
        out.putNullableString(m.signature)
        out.putNullableString(m.reasoning?.let { (it as? LoggedText.Inline ?: throw RecordFormatException("unresolved reasoning ref")).text })
        out.putNullableString(m.said)
        out.putInt(m.additions.size)
        for (add in m.additions) out.putString(add)
    }

    private fun readNode(reader: SnapshotBinaryReader): HistoryNode {
        val seq = reader.takeLong()
        val part = reader.takeInt().takeIf { it != -1 }
        val span = reader.takeNullableString()
        val originName = reader.takeString()
        val origin = try {
            MessageOrigin.valueOf(originName)
        } catch (_: IllegalArgumentException) {
            throw RecordFormatException("invalid MessageOrigin '$originName'")
        }
        val role = reader.takeString()
        val content = LoggedText.Inline(reader.takeString())
        val imgCount = reader.takeCount(24)
        val images = if (imgCount == 0) emptyList() else ArrayList<cc.noharry.agent.runtime.log.records.LoggedImage>(imgCount).also { list ->
            repeat(imgCount) {
                list += cc.noharry.agent.runtime.log.records.LoggedImage(
                    reader.takeString(), reader.takeString(), reader.takeLong(), reader.takeString(), reader.takeString(),
                )
            }
        }
        val toolCallId = reader.takeNullableString()
        val toolName = reader.takeNullableString()
        val args = reader.takeNullableString()?.let(LoggedText::Inline)
        val signature = reader.takeNullableString()
        val reasoning = reader.takeNullableString()?.let(LoggedText::Inline)
        val said = reader.takeNullableString()
        val addCount = reader.takeCount(4)
        val additions = if (addCount == 0) emptyList() else ArrayList<String>(addCount).also { list ->
            repeat(addCount) { list += reader.takeString() }
        }
        return HistoryNode(NodeId(seq, part), span, origin,
            LoggedMessage(role, content, images, toolCallId, toolName, args, signature, reasoning, said, additions))
    }

    private fun resolved(m: LoggedMessage, ctx: FoldContext, blobs: BlobSource): LoggedMessage = m.resolve(ctx::record, blobs)

    /** Applies [edit]: its messages become nodes `<seq>.<i>`, in the span of the node they replace or follow. */
    private fun edit(state: HistoryState, record: LogRecord, edit: HistoryEditRecord, ctx: FoldContext, blobs: BlobSource) {
        if (edit.op == EditOp.INSERT_AFTER && (edit.to != null || edit.except.isNotEmpty())) {
            throw RecordFormatException("history.edit INSERT_AFTER at ${record.seq} has a to or an except")
        }
        val range = state.range(edit.from, edit.to ?: edit.from, edit.except)
        val span = state.nodeList[range.indices.first].span
        val inserted = edit.messages.mapIndexed { index, message ->
            HistoryNode(NodeId(record.seq, index), span, message.origin, resolved(message.m, ctx, blobs))
        }
        when (edit.op) {
            EditOp.REPLACE -> {
                if (edit.reason == EditReason.COMPACTION && edit.messages.any { it.origin == MessageOrigin.SUMMARY }) {
                    noteCheckpoint(state, record, range)
                }
                val kept = range.indices.filter { it in range.kept }.map { state.nodeList[it] }
                val covered = state.nodeList.subList(range.indices.first, range.indices.last + 1)
                covered.clear()
                covered.addAll(inserted + kept)
            }
            EditOp.INSERT_AFTER -> state.nodeList.addAll(range.indices.first + 1, inserted)
            EditOp.STRIP_IMAGES -> {
                if (inserted.isNotEmpty()) throw RecordFormatException("history.edit STRIP_IMAGES at ${record.seq} has messages")
                for (index in range.indices) if (index !in range.kept) state.nodeList[index] = withoutImages(state.nodeList[index])
            }
        }
        state.editGeneration++
    }

    /** A compaction in a span that replaces another run's nodes is that run's checkpoint. */
    private fun noteCheckpoint(state: HistoryState, record: LogRecord, range: HistoryState.EditRange) {
        val chain = record.span?.let(state::chainOf) ?: return
        val replaced = range.indices.filter { it !in range.kept }.map { state.nodeList[it] }
        if (replaced.any { node -> node.span?.let(state::chainOf) != chain }) state.checkpointedChains += chain
    }

    /**
     * [node] without its images; a message that was only images keeps a word in their place, since providers such as
     * Anthropic refuse empty content.
     */
    private fun withoutImages(node: HistoryNode): HistoryNode {
        if (node.message.images.isEmpty()) return node
        val content = (node.message.content as LoggedText.Inline).text
        return node.copy(message = node.message.copy(images = emptyList(), content = LoggedText.Inline(content.ifBlank { IMAGE_OMITTED })))
    }

    /**
     * The loop took a round: its last response's input tokens become [HistoryState.lastInputTokens] when there are any,
     * as the loop noted them only then; a round cut before it was taken leaves them.
     */
    private fun taken(state: HistoryState, outcome: RoundOutcomeRecord) {
        if (outcome.request != state.lastResponse || state.lastResponseInput <= 0) return
        state.lastInputTokens = state.lastResponseInput.coerceAtMost(Int.MAX_VALUE.toLong())
    }
}

/** A header in a snapshot of P1's state. */
private object HeaderShape : Shape<RequestHeader>() {
    private val system = list("system", Values.STRING)
    private val tools = list("tools", LoggedTool.asValue)
    private val model = optional("model", ModelRefShape.asValue)
    private val cacheKey = optional("cacheKey", Values.STRING)
    private val toolChoice = optional("toolChoice", Values.STRING)
    private val imageView = required("imageView", ImageViewJson.asValue)
    private val wire = required("wire", Values.STRING)

    override fun write(value: RequestHeader, out: FieldWriter) {
        out[system] = value.systemParts
        out[tools] = value.tools.map(LoggedTool::of)
        out[model] = value.model
        out[cacheKey] = value.promptCacheKey
        out[toolChoice] = value.toolChoice
        out[imageView] = value.imageView
        out[wire] = value.wire
    }

    override fun read(fields: FieldReader) = RequestHeader(
        fields[system], fields[tools].map(LoggedTool::toModelTool), fields[model], fields[cacheKey], fields[toolChoice],
        fields[imageView], fields[wire],
    )
}

/** A node in a snapshot of P1's state. */
private object NodeShape : Shape<HistoryNode>() {
    private val id = required("id", Values.NODE)
    private val span = optional("span", Values.STRING)
    private val origin = required("origin", Values.enum<MessageOrigin>())
    private val m = required("m", LoggedMessage.asValue)

    override fun write(value: HistoryNode, out: FieldWriter) {
        out[id] = value.id
        out[span] = value.span
        out[origin] = value.origin
        out[m] = value.message
    }

    override fun read(fields: FieldReader): HistoryNode {
        val message = fields[m]
        if (message.hasRefs) throw RecordFormatException("a snapshot's node holds a reference")
        return HistoryNode(fields[id], fields[span], fields[origin], message)
    }
}

/** P1's state as its snapshot holds it. */
private object StateShape : Shape<HistoryState>() {
    private val header = optional("header", HeaderShape.asValue)
    private val nodes = list("nodes", NodeShape.asValue)
    private val lastInputTokens = optional("lastInputTokens", Values.LONG)
    private val lastResponse = optional("lastResponse", Values.LONG)
    private val lastResponseInput = required("lastResponseInput", Values.LONG)
    private val continues = optionalMap("continues", Values.STRING)
    private val checkpointed = optionalList("checkpointed", Values.STRING)

    override fun write(value: HistoryState, out: FieldWriter) {
        out[header] = value.header
        out[nodes] = value.nodeList
        out[lastInputTokens] = value.lastInputTokens
        out[lastResponse] = value.lastResponse
        out[lastResponseInput] = value.lastResponseInput
        out[continues] = value.continuing
        out[checkpointed] = value.checkpointedChains.toList()
    }

    override fun read(fields: FieldReader) = HistoryState().apply {
        header = fields[this@StateShape.header]
        nodeList += fields[this@StateShape.nodes]
        lastInputTokens = fields[this@StateShape.lastInputTokens]
        lastResponse = fields[this@StateShape.lastResponse]
        lastResponseInput = fields[this@StateShape.lastResponseInput]
        continuing += fields[this@StateShape.continues]
        checkpointedChains += fields[this@StateShape.checkpointed]
    }
}
