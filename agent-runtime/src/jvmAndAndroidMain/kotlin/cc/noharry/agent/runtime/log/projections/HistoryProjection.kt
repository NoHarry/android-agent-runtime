package cc.noharry.agent.runtime.log.projections

import cc.noharry.agent.kernel.core.loop.ModelImageRequestView
import cc.noharry.agent.runtime.log.FoldContext
import cc.noharry.agent.runtime.log.IMAGE_OMITTED
import cc.noharry.agent.runtime.log.IncrementalEncodeResult
import cc.noharry.agent.runtime.log.IncrementalSnapshotProjection
import cc.noharry.agent.runtime.log.LogRecord
import cc.noharry.agent.runtime.log.RecordType
import cc.noharry.agent.runtime.log.RequestHeader
import cc.noharry.agent.runtime.log.RequestHeaders
import cc.noharry.agent.runtime.log.records.BlobRefs
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.FieldReader
import cc.noharry.agent.runtime.log.records.FieldWriter
import cc.noharry.agent.runtime.log.records.ImageViewJson
import cc.noharry.agent.runtime.log.records.LoggedImage
import cc.noharry.agent.runtime.log.records.LoggedMessage
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.LoggedTool
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.ModelRefShape
import cc.noharry.agent.runtime.log.records.ModelResponseRecord
import cc.noharry.agent.runtime.log.records.NodeId
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.RefField
import cc.noharry.agent.runtime.log.records.RequestHeaderRecord
import cc.noharry.agent.runtime.log.records.RequestToolsRecord
import cc.noharry.agent.runtime.log.records.RoundOutcomeRecord
import cc.noharry.agent.runtime.log.records.RunStartedRecord
import cc.noharry.agent.runtime.log.records.Shape
import cc.noharry.agent.runtime.log.records.Values
import cc.noharry.agent.runtime.log.store.LogSchema
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A message of the model's history (`docs/design/log-as-source-detail.md` 3.3, P1): [id] names it for edits, [span] is
 * the span it belongs to (that of its `message` record; an edit's messages take the span of the node they replace or
 * follow), and [projected] holds its normalized body with large strings kept as compact [ProjectedText.BlobRef]s and
 * images named by their blobs.
 */
internal class HistoryNode(
    val id: NodeId,
    val span: String?,
    val origin: MessageOrigin,
    val projected: ProjectedMessage,
    private val resolveBlob: ((ProjectedText.BlobRef) -> String)? = null,
) {
    /** Materialized [LoggedMessage] with inline text for callers that inspect `node.message`. */
    val message: LoggedMessage get() = projected.toLoggedMessage(::resolveAttached)

    /** The model message, its text refs and images read from [blobs]. */
    fun toModelMessage(blobs: BlobSource): ModelMessage =
        projected.toModelMessage({ resolveWith(it, blobs) }, { it.toModelImage(blobs) })

    /** The model message materialized through [cache] and [blobs] (with optional [overflow] for oversized entries). */
    internal fun toModelMessage(
        blobs: BlobSource,
        cache: ProjectedBodyCache,
        overflow: Map<String, String> = emptyMap(),
    ): ModelMessage = projected.toModelMessage({ cache.resolve(it, blobs, overflow) }, { it.toModelImage(blobs) })

    /** The model message without its images: resolves any [ProjectedText.BlobRef] via the attached [HistoryState]. */
    fun textMessage(): ModelMessage = projected.toTextModelMessage(::resolveAttached)

    /** The model message without its images, resolving any [ProjectedText.BlobRef] via [blobs] and optional [cache]. */
    fun textMessage(
        blobs: BlobSource,
        cache: ProjectedBodyCache? = null,
        overflow: Map<String, String> = emptyMap(),
    ): ModelMessage = projected.toTextModelMessage { ref ->
        cache?.resolve(ref, blobs, overflow) ?: resolveWith(ref, blobs)
    }

    /** Resolves a [ProjectedText] field of this node using the attached resolver. */
    fun resolveText(text: ProjectedText): String = text.resolve(::resolveAttached)

    /** Materializes this node as a [ModelMessage] with its [fold] oldest images folded into text placeholders. */
    internal fun toViewedModelMessage(
        fold: Int,
        view: ModelImageRequestView,
        blobs: BlobSource,
        cache: ProjectedBodyCache,
        overflow: Map<String, String>,
    ): ModelMessage {
        if (fold == 0) return toModelMessage(blobs, cache, overflow)
        val base = projected.content.resolve { cache.resolve(it, blobs, overflow) }
        val folded = base + projected.images.take(fold).joinToString("") { view.placeholder(it.sourcePath) }
        return ModelMessage(
            role = projected.role,
            content = folded,
            images = projected.images.drop(fold).map { it.toModelImage(blobs) },
            toolCallId = projected.toolCallId,
            toolName = projected.toolName,
            toolArgumentsJson = projected.args?.resolve { cache.resolve(it, blobs, overflow) },
            thinkingSignature = projected.signature,
            toolAdditions = projected.additions,
            assistantText = projected.said.orEmpty(),
            reasoningContent = projected.reasoning?.resolve { cache.resolve(it, blobs, overflow) },
        )
    }

    fun copy(
        id: NodeId = this.id,
        span: String? = this.span,
        origin: MessageOrigin = this.origin,
        projected: ProjectedMessage = this.projected,
    ): HistoryNode = HistoryNode(id, span, origin, projected, resolveBlob)

    private fun resolveAttached(ref: ProjectedText.BlobRef): String =
        resolveBlob?.invoke(ref) ?: throw RecordFormatException("blob ${ref.sha256} cannot be resolved without a BlobSource")

    private fun resolveWith(ref: ProjectedText.BlobRef, blobs: BlobSource): String {
        val bytes = blobs.blob(ref.sha256) ?: throw RecordFormatException("blob ${ref.sha256} is missing")
        if (bytes.size != ref.bytes) throw RecordFormatException("blob ${ref.sha256} has ${bytes.size} bytes, not ${ref.bytes}")
        return bytes.decodeToString()
    }

    override fun equals(other: Any?): Boolean = other is HistoryNode &&
        id == other.id && span == other.span && origin == other.origin && projected == other.projected

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + (span?.hashCode() ?: 0)
        result = 31 * result + origin.hashCode()
        result = 31 * result + projected.hashCode()
        return result
    }

    override fun toString(): String = "HistoryNode(id=$id, span=$span, origin=$origin, projected=$projected)"
}

/**
 * A run of the history: the nodes of a span and of the spans that continue it ([HistoryState.chainOf]), in history
 * order; [span] is the chain's first span. Another run's nodes may lie between them (a recorded turn while the run
 * waited for an answer), so they need not be consecutive.
 */
internal data class HistoryRun(val span: String?, val nodes: List<HistoryNode>)

/**
 * P1's state: the header in force, the history's nodes in order, and the input tokens of the latest round taken
 * ([lastInputTokens], as 0.5's history kept them). Changed in place by [HistoryProjection.apply]; read it under the
 * log's lock (`ThreadLog.read`). What it hands out are copies.
 */
internal class HistoryState(
    bodyCacheBudgetBytes: Int = ProjectedBodyCache.DEFAULT_MAX_BYTES,
) {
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

    /** Bounded byte-budget LRU cache for immutable CAS text bodies referenced by [ProjectedText.BlobRef]. */
    internal var bodyCache: ProjectedBodyCache = ProjectedBodyCache(bodyCacheBudgetBytes)
        private set

    /** Transient log blob reader attached by [cc.noharry.agent.runtime.log.ProjectionFolder] for zero-arg readers. */
    @Volatile
    internal var attachedBlobs: BlobSource? = null
        private set

    internal fun attachBlobs(blobs: BlobSource) {
        attachedBlobs = blobs
    }

    internal fun configureBodyCache(maxBytes: Int) {
        bodyCache = ProjectedBodyCache(maxBytes)
    }

    internal fun resolveAttachedBlob(ref: ProjectedText.BlobRef): String {
        val source = attachedBlobs
            ?: throw RecordFormatException("blob ${ref.sha256} cannot be resolved without an attached BlobSource")
        return bodyCache.resolve(ref, source)
    }

    /** Span -> the span it continues, as it is now. */
    val continues: Map<String, String> get() = LinkedHashMap(continuing)

    /** The history as model messages, batch-prefetching active window text blobs and reading images from [blobs]. */
    fun messages(blobs: BlobSource): List<ModelMessage> = modelMessages(nodeList, blobs)

    /** Materializes [subset] as model messages after batch-prefetching its [ProjectedText.BlobRef]s. */
    fun modelMessages(subset: List<HistoryNode>, blobs: BlobSource): List<ModelMessage> {
        val overflow = prefetchWindow(subset, blobs)
        return subset.map { it.toModelMessage(blobs, bodyCache, overflow) }
    }

    /** Materializes [subset] as text-only model messages after batch-prefetching its [ProjectedText.BlobRef]s. */
    fun textMessages(subset: List<HistoryNode>, blobs: BlobSource): List<ModelMessage> {
        val overflow = prefetchWindow(subset, blobs)
        return subset.map { it.textMessage(blobs, bodyCache, overflow) }
    }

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
     * the header in force. Active send-window text blobs are batch-prefetched through [bodyCache]; only images kept by
     * the view are read from [blobs].
     */
    fun turnRequest(blobs: BlobSource): ModelRequest {
        val header = checkNotNull(header) { "No request.header is in force." }
        return header.request(viewedMessages(header.imageRequestView(), blobs))
    }

    /**
     * The history as [view] shows it to the model: active window text refs are batch-prefetched via [bodyCache], the
     * oldest images [view] folds become text, and only the images it keeps are read from [blobs].
     */
    fun viewedMessages(view: ModelImageRequestView, blobs: BlobSource): List<ModelMessage> {
        val overflow = prefetchWindow(nodeList, blobs)
        val folds = view.foldedPerMessage(nodeList.map { it.projected.images.size })
        return nodeList.mapIndexed { index, node ->
            node.toViewedModelMessage(folds[index], view, blobs, bodyCache, overflow)
        }
    }

    /** Prefetches all [ProjectedText.BlobRef]s across [window] in a single deduplicated pass. */
    private fun prefetchWindow(window: List<HistoryNode>, blobs: BlobSource): Map<String, String> {
        val refs = ArrayList<ProjectedText.BlobRef>()
        for (node in window) node.projected.collectBlobRefs(refs)
        return bodyCache.prefetch(refs, blobs)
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
 * folded from `request.header`, `request.tools`, `message`, `history.edit`, `model.response`, `round.outcome`, and
 * `run.started`. Large text bodies stay as compact [ProjectedText.BlobRef]s inside `AGH7` snapshots and memory.
 */
internal object HistoryProjection : IncrementalSnapshotProjection<HistoryState> {
    override val id: String = "history"
    override val version: Int = 7

    private const val MANIFEST_MAGIC = 0x41474837 // "AGH7"
    private const val CHUNK_MAGIC = 0x41474843 // "AGHC"
    private const val TARGET_CHUNK_BYTES = 192 * 1024
    private const val TAG_NULL = 0
    private const val TAG_INLINE = 1
    private const val TAG_BLOB_REF = 2
    private const val SHA256_BYTES = 32

    private data class ChunkMeta(val startPart: Int, val partCount: Int, val nodeCount: Int)
    private data class Checkpoint(val persistedNodes: Int, val chunks: List<ChunkMeta>, val nextPart: Int, val editGeneration: Long)
    private data class DecodedEdit(
        val op: EditOp,
        val from: NodeId,
        val to: NodeId?,
        val except: List<NodeId>,
        val messages: List<Pair<MessageOrigin, ProjectedMessage>>,
        val reason: EditReason,
    )

    override fun initial(): HistoryState = HistoryState()

    override fun apply(state: HistoryState, record: LogRecord, ctx: FoldContext): HistoryState {
        val blobs = BlobSource { ctx.blob(it) }
        when (record.recordType) {
            RecordType.REQUEST_HEADER -> state.header = RequestHeaders.fold(state.header, RequestHeaderRecord.decode(record, blobs))
            RecordType.REQUEST_TOOLS -> state.header = RequestHeaders.fold(state.header, RequestToolsRecord.decode(record, blobs))
            RecordType.MESSAGE -> {
                val (origin, projected) = decodeProjectedMessageRecord(record.data, ctx, blobs)
                state.nodeList += HistoryNode(NodeId(record.seq), record.span, origin, projected, state::resolveAttachedBlob)
            }
            RecordType.HISTORY_EDIT -> edit(state, record, decodeProjectedEdit(record.data, ctx, blobs), blobs)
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

    override fun encodeIncremental(state: HistoryState, committedCheckpoint: Any?): IncrementalEncodeResult {
        val cp = committedCheckpoint as? Checkpoint
        val canAppend = cp != null && cp.editGeneration == state.editGeneration && state.nodeList.size >= cp.persistedNodes
        val baseChunks = if (canAppend) cp.chunks else emptyList()
        val startNode = if (canAppend) cp.persistedNodes else 0
        var nextPart = if (canAppend) cp.nextPart else 1
        val newChunks = ArrayList<ChunkMeta>(baseChunks.size + 2).apply { addAll(baseChunks) }
        val encodedParts = ArrayList<Pair<Int, ByteArray>>()
        var cursor = startNode
        while (cursor < state.nodeList.size) {
            val (nextCursor, chunkParts, count) = encodeChunk(state.nodeList, cursor, nextPart)
            encodedParts += chunkParts
            newChunks += ChunkMeta(nextPart, chunkParts.size, count)
            nextPart += chunkParts.size
            cursor = nextCursor
        }
        val allParts = ArrayList<Pair<Int, ByteArray>>(1 + encodedParts.size)
        allParts += 0 to encodeManifest(state, newChunks)
        allParts += encodedParts
        return IncrementalEncodeResult(
            incremental = canAppend,
            parts = allParts,
            dropParts = emptyList(),
            checkpoint = Checkpoint(state.nodeList.size, newChunks, nextPart, state.editGeneration),
        )
    }

    private fun encodeChunk(
        nodes: List<HistoryNode>,
        start: Int,
        startPart: Int,
    ): Triple<Int, List<Pair<Int, ByteArray>>, Int> {
        val body = SnapshotBinaryWriter(4096)
        var cursor = start
        var count = 0
        while (cursor < nodes.size) {
            writeNode(body, nodes[cursor])
            cursor++
            count++
            if (body.size >= TARGET_CHUNK_BYTES) break
        }
        val bodyBytes = body.toByteArray()
        val wrapped = SnapshotBinaryWriter(8 + bodyBytes.size)
        wrapped.putInt(CHUNK_MAGIC)
        wrapped.putInt(count)
        wrapped.putBytes(bodyBytes)
        val slices = LogSchema.parts(wrapped.toByteArray()).mapIndexed { idx, slice -> (startPart + idx) to slice }
        return Triple(cursor, slices, count)
    }

    override fun decodeIncremental(parts: Map<Int, ByteArray>): Pair<HistoryState, Any> {
        val manifestBytes = parts[0] ?: throw RecordFormatException("missing history manifest part 0")
        val (state, chunks) = decodeManifest(manifestBytes)
        for (chunk in chunks) decodeChunk(state, chunk, parts)
        val nextPart = chunks.maxOfOrNull { it.startPart + it.partCount } ?: 1
        return state to Checkpoint(state.nodeList.size, chunks, nextPart, state.editGeneration)
    }

    private fun decodeManifest(manifestBytes: ByteArray): Pair<HistoryState, List<ChunkMeta>> {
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
        if (chunks.sumOf { it.nodeCount } != totalNodes) throw RecordFormatException("history chunk node count mismatch")
        state.nodeList.ensureCapacity(totalNodes)
        return state to chunks
    }

    private fun decodeChunk(state: HistoryState, chunk: ChunkMeta, parts: Map<Int, ByteArray>) {
        val slices = (0 until chunk.partCount).map { idx ->
            val slice = parts[chunk.startPart + idx]
                ?: throw RecordFormatException("missing history chunk part ${chunk.startPart + idx}")
            idx to slice
        }
        val raw = LogSchema.join(slices)
            ?: throw RecordFormatException("incomplete history chunk at part ${chunk.startPart}")
        val chunkReader = SnapshotBinaryReader(raw)
        chunkReader.expectMagic(CHUNK_MAGIC)
        val count = chunkReader.takeInt()
        if (count != chunk.nodeCount) throw RecordFormatException("history chunk count $count != ${chunk.nodeCount}")
        repeat(count) { state.nodeList += readNode(chunkReader, state::resolveAttachedBlob) }
        chunkReader.expectEnd()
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
        val tools = ArrayList<ModelTool>(toolCount)
        repeat(toolCount) {
            val name = reader.takeString()
            val schema = reader.takeString()
            val description = reader.takeNullableString().orEmpty()
            val deferred = reader.takeBoolean()
            tools += ModelTool(name, schema, deferred, description)
        }
        val model = if (reader.takeBoolean()) {
            ModelRef(reader.takeString(), reader.takeString(), reader.takeNullableString())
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
        val m = node.projected
        out.putString(m.role)
        writeProjectedText(out, m.content)
        out.putInt(m.images.size)
        for (img in m.images) {
            out.putString(img.sha256); out.putString(img.mediaType); out.putLong(img.size)
            out.putString(img.sourcePath); out.putString(img.detail)
        }
        out.putNullableString(m.toolCallId)
        out.putNullableString(m.toolName)
        writeNullableProjectedText(out, m.args)
        out.putNullableString(m.signature)
        writeNullableProjectedText(out, m.reasoning)
        out.putNullableString(m.said)
        out.putInt(m.additions.size)
        for (add in m.additions) out.putString(add)
    }

    private fun readNode(reader: SnapshotBinaryReader, resolveBlob: (ProjectedText.BlobRef) -> String): HistoryNode {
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
        val content = readProjectedText(reader)
        val imgCount = reader.takeCount(24)
        val images = if (imgCount == 0) emptyList() else ArrayList<LoggedImage>(imgCount).also { list ->
            repeat(imgCount) {
                list += LoggedImage(
                    reader.takeString(), reader.takeString(), reader.takeLong(), reader.takeString(), reader.takeString(),
                )
            }
        }
        val toolCallId = reader.takeNullableString()
        val toolName = reader.takeNullableString()
        val args = readNullableProjectedText(reader)
        val signature = reader.takeNullableString()
        val reasoning = readNullableProjectedText(reader)
        val said = reader.takeNullableString()
        val addCount = reader.takeCount(4)
        val additions = if (addCount == 0) emptyList() else ArrayList<String>(addCount).also { list ->
            repeat(addCount) { list += reader.takeString() }
        }
        val projected = ProjectedMessage(role, content, images, toolCallId, toolName, args, signature, reasoning, said, additions)
        return HistoryNode(NodeId(seq, part), span, origin, projected, resolveBlob)
    }

    private fun writeProjectedText(out: SnapshotBinaryWriter, text: ProjectedText) {
        when (text) {
            is ProjectedText.Inline -> {
                out.putByte(TAG_INLINE)
                out.putString(text.text)
            }
            is ProjectedText.BlobRef -> {
                out.putByte(TAG_BLOB_REF)
                out.putBytes(LogSchema.shaBytes(text.sha256))
                out.putInt(text.bytes)
            }
        }
    }

    private fun writeNullableProjectedText(out: SnapshotBinaryWriter, text: ProjectedText?) {
        if (text == null) out.putByte(TAG_NULL) else writeProjectedText(out, text)
    }

    private fun readProjectedText(reader: SnapshotBinaryReader): ProjectedText = when (val tag = reader.takeByte()) {
        TAG_INLINE -> ProjectedText.Inline(reader.takeString())
        TAG_BLOB_REF -> readBlobRef(reader)
        else -> throw RecordFormatException("invalid ProjectedText tag $tag")
    }

    private fun readNullableProjectedText(reader: SnapshotBinaryReader): ProjectedText? = when (val tag = reader.takeByte()) {
        TAG_NULL -> null
        TAG_INLINE -> ProjectedText.Inline(reader.takeString())
        TAG_BLOB_REF -> readBlobRef(reader)
        else -> throw RecordFormatException("invalid nullable ProjectedText tag $tag")
    }

    private fun readBlobRef(reader: SnapshotBinaryReader): ProjectedText.BlobRef {
        val sha = LogSchema.hex(reader.takeFixedBytes(SHA256_BYTES))
        val bytes = reader.takeInt()
        if (bytes < 0) throw RecordFormatException("negative ProjectedText.BlobRef byte count $bytes")
        return ProjectedText.BlobRef(sha, bytes)
    }

    private fun decodeProjectedMessageRecord(
        obj: JsonObject,
        ctx: FoldContext,
        blobs: BlobSource,
    ): Pair<MessageOrigin, ProjectedMessage> {
        val origin = enumField(obj, "origin", ORIGIN_CODEC, blobs)
        val mObj = obj["m"] as? JsonObject ?: throw RecordFormatException("m: missing or not an object")
        if (BlobRefs.isReference(mObj)) throw RecordFormatException("m: a blob where an object is expected")
        return origin to decodeProjectedMessage(mObj, ctx, blobs)
    }

    private fun decodeProjectedMessage(obj: JsonObject, ctx: FoldContext, blobs: BlobSource): ProjectedMessage {
        val role = Values.readString(obj["role"] ?: throw RecordFormatException("role: missing"), blobs)
        val contentElem = obj["content"] ?: throw RecordFormatException("content: missing")
        val content = normalizeProjectedText(RefField.CONTENT, contentElem, ctx)
        val images = decodeOptionalList(obj["images"]) { LoggedImage.asValue.read(it, blobs) }
        val toolCallId = obj["toolCallId"]?.let { Values.readString(it, blobs) }
        val toolName = obj["toolName"]?.let { Values.readString(it, blobs) }
        val args = obj["args"]?.let { normalizeProjectedText(RefField.ARGS, it, ctx) }
        val signature = obj["signature"]?.let { Values.readString(it, blobs) }
        val reasoning = obj["reasoning"]?.let { normalizeProjectedText(RefField.REASONING, it, ctx) }
        val said = obj["said"]?.let { Values.readString(it, blobs) }
        val additions = decodeOptionalList(obj["additions"]) { Values.readString(it, blobs) }
        return ProjectedMessage(role, content, images, toolCallId, toolName, args, signature, reasoning, said, additions)
    }

    private fun decodeProjectedEdit(obj: JsonObject, ctx: FoldContext, blobs: BlobSource): DecodedEdit {
        val op = enumField(obj, "op", EDIT_OP_CODEC, blobs)
        val from = Values.NODE.read(obj["from"] ?: throw RecordFormatException("from: missing"), blobs)
        val to = obj["to"]?.let { Values.NODE.read(it, blobs) }
        val except = decodeOptionalList(obj["except"]) { Values.NODE.read(it, blobs) }
        val messages = decodeOptionalList(obj["messages"]) { item ->
            val msgObj = item as? JsonObject ?: throw RecordFormatException("messages: not an object")
            if (BlobRefs.isReference(msgObj)) throw RecordFormatException("messages: a blob where an object is expected")
            decodeProjectedMessageRecord(msgObj, ctx, blobs)
        }
        val reason = enumField(obj, "reason", EDIT_REASON_CODEC, blobs)
        return DecodedEdit(op, from, to, except, messages, reason)
    }

    private fun normalizeProjectedText(field: RefField, element: JsonElement, ctx: FoldContext): ProjectedText {
        if (element is JsonPrimitive && element.isString) return ProjectedText.Inline(element.content)
        val obj = element as? JsonObject ?: throw RecordFormatException("${field.name.lowercase()}: not a string or reference")
        BlobRefs.parse(obj)?.let { (sha, size) -> return ProjectedText.BlobRef(sha, size) }
        if (obj.size == 1 && LoggedText.REF_KEY in obj) {
            val seq = (obj[LoggedText.REF_KEY] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()
            if (seq == null || seq < 0) throw RecordFormatException("not a reference")
            return resolveRefTarget(field, ctx.record(seq))
        }
        throw RecordFormatException("${field.name.lowercase()}: not a string or reference")
    }

    private fun resolveRefTarget(field: RefField, target: LogRecord): ProjectedText {
        val raw = when (field) {
            RefField.CONTENT -> when (target.recordType) {
                RecordType.TOOL_RESULT -> target.data["content"]
                RecordType.USER_MESSAGE, RecordType.INPUT_RECEIVED -> target.data["text"]
                else -> null
            }
            RefField.ARGS -> if (target.recordType == RecordType.TOOL_CALL) target.data["arguments"] else null
            RefField.REASONING -> if (target.recordType == RecordType.MODEL_BLOCK) target.data["text"] else null
        } ?: throw RecordFormatException("a reference of ${field.name.lowercase()} to ${target.type} at ${target.seq}")
        if (raw is JsonPrimitive && raw.isString) return ProjectedText.Inline(raw.content)
        val obj = raw as? JsonObject ?: throw RecordFormatException("referenced ${field.name.lowercase()} at ${target.seq} is not text")
        val parsed = BlobRefs.parse(obj)
            ?: throw RecordFormatException("referenced ${field.name.lowercase()} at ${target.seq} is not a blob reference")
        return ProjectedText.BlobRef(parsed.first, parsed.second)
    }

    private fun <E : Enum<E>> enumField(
        obj: JsonObject,
        name: String,
        codec: cc.noharry.agent.runtime.log.records.ValueCodec<E>,
        blobs: BlobSource,
    ): E = codec.read(obj[name] ?: throw RecordFormatException("$name: missing"), blobs)

    private fun <T> decodeOptionalList(element: JsonElement?, decode: (JsonElement) -> T): List<T> {
        if (element == null) return emptyList()
        val array = element as? JsonArray ?: throw RecordFormatException("not an array")
        return array.map(decode)
    }

    /** Applies [edit]: its messages become nodes `<seq>.<i>`, in the span of the node they replace or follow. */
    private fun edit(state: HistoryState, record: LogRecord, edit: DecodedEdit, blobs: BlobSource) {
        if (edit.op == EditOp.INSERT_AFTER && (edit.to != null || edit.except.isNotEmpty())) {
            throw RecordFormatException("history.edit INSERT_AFTER at ${record.seq} has a to or an except")
        }
        val range = state.range(edit.from, edit.to ?: edit.from, edit.except)
        val span = state.nodeList[range.indices.first].span
        val inserted = edit.messages.mapIndexed { index, (origin, projected) ->
            HistoryNode(NodeId(record.seq, index), span, origin, projected, state::resolveAttachedBlob)
        }
        when (edit.op) {
            EditOp.REPLACE -> {
                if (edit.reason == EditReason.COMPACTION && edit.messages.any { it.first == MessageOrigin.SUMMARY }) {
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
                for (index in range.indices) if (index !in range.kept) state.nodeList[index] = withoutImages(state.nodeList[index], blobs)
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
    private fun withoutImages(node: HistoryNode, blobs: BlobSource): HistoryNode {
        if (node.projected.images.isEmpty()) return node
        val nextContent = when (val content = node.projected.content) {
            is ProjectedText.Inline -> ProjectedText.Inline(content.text.ifBlank { IMAGE_OMITTED })
            is ProjectedText.BlobRef -> {
                if (content.bytes == 0) {
                    ProjectedText.Inline(IMAGE_OMITTED)
                } else {
                    val bytes = blobs.blob(content.sha256)
                        ?: throw RecordFormatException("blob ${content.sha256} is missing")
                    if (bytes.size != content.bytes) {
                        throw RecordFormatException("blob ${content.sha256} has ${bytes.size} bytes, not ${content.bytes}")
                    }
                    if (bytes.decodeToString().isBlank()) ProjectedText.Inline(IMAGE_OMITTED) else content
                }
            }
        }
        return node.copy(projected = node.projected.copy(images = emptyList(), content = nextContent))
    }

    /**
     * The loop took a round: its last response's input tokens become [HistoryState.lastInputTokens] when there are any,
     * as the loop noted them only then; a round cut before it was taken leaves them.
     */
    private fun taken(state: HistoryState, outcome: RoundOutcomeRecord) {
        if (outcome.request != state.lastResponse || state.lastResponseInput <= 0) return
        state.lastInputTokens = state.lastResponseInput.coerceAtMost(Int.MAX_VALUE.toLong())
    }

    private val ORIGIN_CODEC = Values.enum<MessageOrigin>()
    private val EDIT_OP_CODEC = Values.enum<EditOp>()
    private val EDIT_REASON_CODEC = Values.enum<EditReason>()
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

/** A node in a JSON snapshot of P1's state (keeps [ProjectedText.BlobRef] unexpanded). */
private object NodeShape : Shape<HistoryNode>() {
    private val id = required("id", Values.NODE)
    private val span = optional("span", Values.STRING)
    private val origin = required("origin", Values.enum<MessageOrigin>())
    private val m = required("m", ProjectedMessage.asValue)

    override fun write(value: HistoryNode, out: FieldWriter) {
        out[id] = value.id
        out[span] = value.span
        out[origin] = value.origin
        out[m] = value.projected
    }

    override fun read(fields: FieldReader): HistoryNode =
        HistoryNode(fields[id], fields[span], fields[origin], fields[m])
}

/** P1's state as its JSON snapshot holds it. */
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
        fields[this@StateShape.nodes].forEach { node ->
            nodeList += HistoryNode(node.id, node.span, node.origin, node.projected, ::resolveAttachedBlob)
        }
        lastInputTokens = fields[this@StateShape.lastInputTokens]
        lastResponse = fields[this@StateShape.lastResponse]
        lastResponseInput = fields[this@StateShape.lastResponseInput]
        continuing += fields[this@StateShape.continues]
        checkpointedChains += fields[this@StateShape.checkpointed]
    }
}
