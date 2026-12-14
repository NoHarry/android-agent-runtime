@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.projections.HistoryNode
import cc.noharry.agent.runtime.log.records.BlobRefs
import cc.noharry.agent.runtime.log.records.BlobSource
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.NodeId
import cc.noharry.agent.runtime.log.records.RecordFormatException
import cc.noharry.agent.runtime.log.records.RefField
import cc.noharry.agent.runtime.log.records.Values
import cc.noharry.agent.runtime.log.records.blobSource
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.io.Reader
import java.io.StringReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

private const val SNIPPET_CHARS = 320
private const val STREAM_CHUNK_CHARS = 16_384
private const val POINTER_PREFIX_MAX_BYTES = 48
internal const val CLEARED_RESULT_PREFIX = """{"clearedToolResult":"""
private val searchableOrigins = setOf(
    MessageOrigin.INPUT, MessageOrigin.ROUND, MessageOrigin.STEER, MessageOrigin.RUN_CONTEXT,
)
private val whitespace = Regex("""\s+""")

private data class HistorySearchArgs(
    val query: String,
    val seq: Long?,
    val role: String,
    val limit: Int,
    val maxChars: Int,
    val offset: Int,
)

private fun parseSearchArgs(arguments: String): Pair<HistorySearchArgs?, String?> {
    val args = runCatching { Json.parseToJsonElement(arguments) }.getOrNull() as? JsonObject
        ?: return null to invalid("Expected an object.")
    val query = (args["query"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty().trim()
    val rawSeq = args["seq"]?.takeUnless { it is JsonNull }
    val parsedSeq = (rawSeq as? JsonPrimitive)?.longOrNull
    if (rawSeq != null && (parsedSeq == null || parsedSeq < 0)) return null to invalid("Expected a non-negative seq.")
    val seq = parsedSeq?.takeUnless { it == 0L && query.isNotEmpty() }
    if (seq == null && query.isEmpty()) return null to invalid("Supply query or seq.")
    val role = (args["role"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: "any"
    if (role !in listOf("any", "user", "assistant", "tool")) return null to invalid("Unknown role.")
    val parsed = HistorySearchArgs(
        query = query,
        seq = seq,
        role = role,
        limit = args.bounded("max_results", 5, 1, 10),
        maxChars = args.bounded("max_chars", 2000, 1, 8000),
        offset = args.bounded("offset", 0, 0, Int.MAX_VALUE),
    )
    return parsed to null
}

/** A tool is bound to its own turn. Neither the arguments nor a workspace can select a different log. */
internal suspend fun TurnLog.searchHistory(arguments: String): String = withContext(Dispatchers.IO) {
    val (parsed, error) = parseSearchArgs(arguments)
    if (error != null || parsed == null) return@withContext error!!
    val terms = if (parsed.query.isEmpty()) emptyList() else parsed.query.split(whitespace)
    val (end, active) = history { state -> log.lastSeq to state.nodeList.mapTo(HashSet()) { it.id } }
    val archivedMatches = ArrayDeque<JsonObject>()
    val activeMatches = ArrayDeque<JsonObject>()
    log.records(parsed.seq ?: 0, minOf(parsed.seq ?: end, end)).use { cursor ->
        while (true) {
            ensureActive()
            val record = cursor.next() ?: break
            val message = log.sourceMessage(record, parsed.role) ?: continue
            val archived = message.id !in active
            if (parsed.seq != null) {
                return@withContext if (parsed.query.isEmpty()) {
                    message.page(parsed.offset, parsed.maxChars, archived).toString()
                } else {
                    message.searchWithin(parsed.query, terms, parsed.offset, parsed.maxChars, parsed.limit, archived).toString()
                }
            }
            val scan = message.content.scanMatches(parsed.query, terms, startOffset = 0, maxMatches = 1)
            val hit = scan.matchOffsets.firstOrNull() ?: continue
            val matches = if (archived) archivedMatches else activeMatches
            if (matches.size == parsed.limit) matches.removeFirst()
            matches.addLast(message.snippet(hit, archived))
        }
    }
    if (parsed.seq != null) {
        return@withContext """{"ok":false,"code":"NOT_FOUND","message":"No matching message at this seq. Omit seq or pass seq=0 to search by query."}"""
    }
    buildJsonObject {
        put("ok", true)
        put("matches", JsonArray(archivedMatches.reversed() + activeMatches.reversed().take(parsed.limit - archivedMatches.size)))
    }.toString()
}

private fun invalid(message: String): String = buildJsonObject {
    put("ok", false)
    put("code", "SCHEMA_VALIDATION_FAILED")
    put("message", message)
}.toString()

private fun JsonObject.bounded(key: String, default: Int, min: Int, max: Int): Int =
    (this[key] as? JsonPrimitive)?.longOrNull?.coerceIn(min.toLong(), max.toLong())?.toInt() ?: default

/** Direct messages and single-message edits (notably a result replacing an approval placeholder).
 * Multi-message compactions carry copies of existing messages, whose original records are searchable. */
private fun ThreadLog.sourceMessage(record: LogRecord, role: String): HistoryText? {
    val data = when (record.recordType) {
        RecordType.MESSAGE -> record.data
        RecordType.HISTORY_EDIT -> (record.data["messages"] as? JsonArray)?.singleOrNull() as? JsonObject ?: return null
        else -> return null
    }
    // Filter before resolving content. Never load image, argument or reasoning blobs for a text search.
    val message = Fields(data)
    val originName = message.strOrNull("origin") ?: return null
    val origin = MessageOrigin.entries.firstOrNull { it.name == originName } ?: return null
    if (origin !in searchableOrigins) return null
    val m = message.obj("m")
    val actualRole = m.str("role")
    if (role != "any" && role != actualRole) return null
    val content = resolveHistoryContent(record, m.element("content"), m.elementOrNull("said"))
    if (actualRole == "tool" && content.isToolResultPointer()) return null
    val id = if (record.recordType == RecordType.MESSAGE) NodeId(record.seq) else NodeId(record.seq, 0)
    fun field(key: String) = m.elementOrNull(key)?.let { Values.readString(it, blobSource) }
    return HistoryText(id, actualRole, field("toolName"), field("toolCallId"), content)
}

private fun ThreadLog.resolveHistoryContent(
    record: LogRecord,
    element: JsonElement,
    saidElement: JsonElement?,
): HistoryContent {
    val refLookup = SessionEventReads.refLookup(this)
    val direct = extractContentSource(record, element, blobSource, refLookup)
    if (direct != null) {
        if (!direct.isEmpty()) return direct
        val said = saidElement?.let { Values.readString(it, blobSource) }.orEmpty()
        return HistoryContent.Inline(said)
    }
    val refs = Refs(record, blobSource, refLookup)
    val resolved = refs.text(RefField.CONTENT, element).value
    val text = resolved.ifEmpty { saidElement?.let { Values.readString(it, blobSource) }.orEmpty() }
    return HistoryContent.Inline(text)
}

private fun extractContentSource(
    record: LogRecord,
    element: JsonElement,
    blobs: BlobSource,
    refLookup: (Long) -> LogRecord?,
): HistoryContent? {
    if (element is JsonPrimitive && element.isString) return HistoryContent.Inline(element.content)
    val obj = element as? JsonObject ?: return null
    if (BlobRefs.isReference(obj)) return HistoryContent.Utf8Bytes(readBlobBytes(obj, blobs))
    if (obj.size != 1) return null
    val refSeq = (obj[LoggedText.REF_KEY] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: return null
    val named = refLookup(refSeq) ?: throw RecordFormatException("the record $refSeq a reference names is missing")
    if (named.seq >= record.seq || named.span != record.span) {
        throw RecordFormatException("a message reference must name an earlier record of its span")
    }
    val target = when (named.recordType) {
        RecordType.TOOL_RESULT -> named.data["content"]
        RecordType.USER_MESSAGE, RecordType.INPUT_RECEIVED -> named.data["text"]
        else -> null
    } ?: return null
    if (target is JsonPrimitive && target.isString) return HistoryContent.Inline(target.content)
    val targetObj = target as? JsonObject ?: return null
    return if (BlobRefs.isReference(targetObj)) HistoryContent.Utf8Bytes(readBlobBytes(targetObj, blobs)) else null
}

private fun readBlobBytes(reference: JsonObject, blobs: BlobSource): ByteArray {
    val sha = (reference[LongStrings.BLOB_KEY] as JsonPrimitive).content
    val size = (reference[LongStrings.BLOB_BYTES_KEY] as JsonPrimitive).content.toInt()
    val bytes = blobs.blob(sha) ?: throw RecordFormatException("blob $sha is missing")
    if (bytes.size != size) throw RecordFormatException("blob $sha has ${bytes.size} bytes, not $size")
    return bytes
}

/** A retained result copied alongside other messages by SurfaceEdits needs its own, unambiguous seq. */
internal fun ThreadLog.originalToolSeq(node: HistoryNode): Long? {
    if (node.id.inserted == null) return node.id.seq
    val edit = SessionEventReads.refLookup(this)(node.id.seq) ?: return null
    if ((edit.data["messages"] as? JsonArray)?.size == 1) return edit.seq
    val text = (node.message.content as? LoggedText.Inline)?.text ?: return null
    records(to = edit.seq - 1).use { cursor ->
        while (true) {
            val record = cursor.next() ?: return null
            val candidate = sourceMessage(record, "tool") ?: continue
            if (candidate.callId == node.message.toolCallId && candidate.toolName == node.message.toolName &&
                candidate.content.equalsString(text)
            ) return record.seq
        }
    }
}

private sealed class HistoryContent {
    abstract fun isEmpty(): Boolean
    abstract fun isToolResultPointer(): Boolean
    abstract fun openReader(): Reader
    abstract fun equalsString(other: String): Boolean

    class Inline(val text: String) : HistoryContent() {
        override fun isEmpty(): Boolean = text.isEmpty()
        override fun isToolResultPointer(): Boolean = text.isToolResultPointer()
        override fun openReader(): Reader = StringReader(text)
        override fun equalsString(other: String): Boolean = text == other
    }

    class Utf8Bytes(val bytes: ByteArray) : HistoryContent() {
        override fun isEmpty(): Boolean = bytes.isEmpty()

        override fun isToolResultPointer(): Boolean {
            if (bytes.isEmpty()) return false
            val prefix = String(bytes, 0, minOf(bytes.size, POINTER_PREFIX_MAX_BYTES), Charsets.UTF_8)
            return prefix.isToolResultPointer()
        }

        override fun openReader(): Reader = InputStreamReader(ByteArrayInputStream(bytes), Charsets.UTF_8)

        override fun equalsString(other: String): Boolean {
            if (bytes.size < other.length) return false
            val buf = CharArray(STREAM_CHUNK_CHARS)
            var offset = 0
            openReader().use { reader ->
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) return offset == other.length
                    if (offset + n > other.length) return false
                    for (i in 0 until n) if (buf[i] != other[offset + i]) return false
                    offset += n
                }
            }
        }
    }

    fun scanMatches(query: String, terms: List<String>, startOffset: Int, maxMatches: Int): ScanResult {
        val overlap = maxOf(query.length, terms.maxOfOrNull { it.length } ?: 0, 1) - 1
        val chunkSize = maxOf(STREAM_CHUNK_CHARS, overlap + 1)
        val buf = CharArray(chunkSize)
        val exactHits = ArrayList<Int>(maxMatches)
        val termFirst = if (terms.size > 1) IntArray(terms.size) { -1 } else null
        var carry = ""
        var totalChars = 0
        var nextAllowed = startOffset
        openReader().use { reader ->
            while (true) {
                val n = reader.read(buf)
                if (n < 0) break
                val window = if (carry.isEmpty()) String(buf, 0, n) else carry + String(buf, 0, n)
                val windowStart = totalChars - carry.length
                nextAllowed = collectExactHits(window, windowStart, query, nextAllowed, maxMatches, exactHits)
                if (termFirst != null && exactHits.isEmpty()) {
                    recordTermHits(window, windowStart, terms, startOffset, termFirst)
                }
                totalChars += n
                carry = if (overlap == 0) "" else window.takeLast(minOf(overlap, window.length))
            }
        }
        val hits = when {
            exactHits.isNotEmpty() -> exactHits
            termFirst != null && termFirst.all { it >= 0 } -> listOf(termFirst.min())
            else -> emptyList()
        }
        return ScanResult(hits, totalChars)
    }

    fun extractSlices(requests: List<SliceRequest>, knownTotal: Int? = null): SlicesResult {
        if (requests.isEmpty()) return SlicesResult(emptyList(), knownTotal ?: countChars())
        val states = requests.map { SliceCollector(it) }
        val needTotal = knownTotal == null
        val maxNeededEnd = states.maxOf { it.req.requestedStart.toLong() + it.req.limit.toLong() + 2L }
        val buf = CharArray(STREAM_CHUNK_CHARS)
        var pos = 0
        var prevChar = '\u0000'
        openReader().use { reader ->
            while (true) {
                val n = reader.read(buf)
                if (n < 0) break
                for (state in states) state.consume(buf, n, pos, prevChar)
                if (n > 0) prevChar = buf[n - 1]
                pos += n
                if (!needTotal && pos.toLong() >= maxNeededEnd && states.all { it.isDone }) break
            }
        }
        val total = knownTotal ?: pos
        return SlicesResult(states.map { it.finish(total) }, total)
    }

    private fun countChars(): Int {
        val buf = CharArray(STREAM_CHUNK_CHARS)
        var total = 0
        openReader().use { reader ->
            while (true) {
                val n = reader.read(buf)
                if (n < 0) return total
                total += n
            }
        }
    }
}

private data class ScanResult(val matchOffsets: List<Int>, val totalChars: Int)
private data class SliceRequest(val requestedStart: Int, val limit: Int)
private data class ExtractedSlice(val start: Int, val text: String)
private data class SlicesResult(val slices: List<ExtractedSlice>, val totalChars: Int)

private class SliceCollector(val req: SliceRequest) {
    private val raw = StringBuilder()
    private val targetLen = req.limit + 1
    private var started = false
    private var actualStart = req.requestedStart
    val isDone: Boolean get() = started && raw.length >= targetLen

    fun consume(buf: CharArray, count: Int, chunkStart: Int, prevChar: Char) {
        if (isDone || count == 0) return
        val chunkEnd = chunkStart + count
        if (!started) {
            if (chunkEnd <= req.requestedStart) return
            val local = req.requestedStart - chunkStart
            if (req.requestedStart > 0 && buf[local].isLowSurrogate()) {
                actualStart = req.requestedStart - 1
                raw.append(if (local > 0) buf[local - 1] else prevChar)
            } else {
                actualStart = req.requestedStart
            }
            started = true
            appendFrom(buf, local, count)
        } else {
            appendFrom(buf, 0, count)
        }
    }

    private fun appendFrom(buf: CharArray, from: Int, count: Int) {
        val need = targetLen - raw.length
        if (need <= 0) return
        val take = minOf(count - from, need)
        if (take > 0) raw.append(buf, from, take)
    }

    fun finish(totalChars: Int): ExtractedSlice {
        if (!started) return ExtractedSlice(minOf(totalChars, req.requestedStart), "")
        val rawStr = raw.toString()
        val size = if (req.limit == 1 && rawStr.getOrNull(0)?.isHighSurrogate() == true) 2 else req.limit
        return ExtractedSlice(actualStart, rawStr.takeWhole(size))
    }
}

private fun collectExactHits(
    window: String,
    windowStart: Int,
    query: String,
    initialNextAllowed: Int,
    maxMatches: Int,
    out: MutableList<Int>,
): Int {
    var nextAllowed = initialNextAllowed
    var searchFrom = (nextAllowed - windowStart).coerceAtLeast(0)
    while (out.size < maxMatches && searchFrom <= window.length - query.length) {
        val local = window.indexOf(query, searchFrom, ignoreCase = true)
        if (local < 0) break
        val global = windowStart + local
        out += global
        nextAllowed = global + query.length
        searchFrom = local + query.length
    }
    return nextAllowed
}

private fun recordTermHits(
    window: String,
    windowStart: Int,
    terms: List<String>,
    startOffset: Int,
    termFirst: IntArray,
) {
    val searchFrom = (startOffset - windowStart).coerceAtLeast(0)
    for (i in terms.indices) {
        if (termFirst[i] >= 0) continue
        val local = window.indexOf(terms[i], searchFrom, ignoreCase = true)
        if (local >= 0) termFirst[i] = windowStart + local
    }
}

private class HistoryText(
    val id: NodeId,
    val role: String,
    val toolName: String?,
    val callId: String?,
    val content: HistoryContent,
) {
    fun page(requested: Int, maxChars: Int, archived: Boolean): JsonObject {
        val extracted = content.extractSlices(listOf(SliceRequest(requested, maxChars)))
        val slice = extracted.slices.single()
        val next = slice.start + slice.text.length
        return buildJsonObject {
            put("ok", true)
            put("seq", id.seq)
            put("role", role)
            put("toolName", toolName)
            put("archived", archived)
            put("content", slice.text)
            put("totalChars", extracted.totalChars)
            put("offset", slice.start)
            put("hasMore", next < extracted.totalChars)
            put("nextOffset", next.takeIf { it < extracted.totalChars })
        }
    }

    fun searchWithin(
        query: String,
        terms: List<String>,
        requestedOffset: Int,
        maxChars: Int,
        limit: Int,
        archived: Boolean,
    ): JsonObject {
        val scan = content.scanMatches(query, terms, requestedOffset, limit)
        val hits = scan.matchOffsets
        if (hits.isEmpty()) {
            val extracted = content.extractSlices(listOf(SliceRequest(requestedOffset, maxChars)), scan.totalChars)
            val slice = extracted.slices.single()
            return buildWithinResult(query, matched = false, matchOffset = null, slice, scan.totalChars, archived, emptyList())
        }
        val firstHit = hits.first()
        val windowStart = (firstHit - maxChars / 4).coerceAtLeast(0)
        val requests = ArrayList<SliceRequest>(1 + hits.size)
        requests += SliceRequest(windowStart, maxChars)
        hits.forEach { hit -> requests += SliceRequest((hit - SNIPPET_CHARS / 4).coerceAtLeast(0), SNIPPET_CHARS) }
        val extracted = content.extractSlices(requests, scan.totalChars)
        val primary = extracted.slices.first()
        val excerpts = hits.mapIndexed { index, hit ->
            val snippet = extracted.slices[index + 1]
            buildJsonObject {
                put("matchOffset", hit)
                put("offset", snippet.start)
                put("snippet", snippet.text)
            }
        }
        return buildWithinResult(query, matched = true, matchOffset = firstHit, primary, scan.totalChars, archived, excerpts)
    }

    private fun buildWithinResult(
        query: String,
        matched: Boolean,
        matchOffset: Int?,
        slice: ExtractedSlice,
        totalChars: Int,
        archived: Boolean,
        excerpts: List<JsonObject>,
    ): JsonObject {
        val next = slice.start + slice.text.length
        return buildJsonObject {
            put("ok", true)
            put("seq", id.seq)
            put("role", role)
            put("toolName", toolName)
            put("archived", archived)
            put("query", query)
            put("matched", matched)
            if (matchOffset != null) put("matchOffset", matchOffset)
            put("content", slice.text)
            put("totalChars", totalChars)
            put("offset", slice.start)
            put("hasMore", next < totalChars)
            put("nextOffset", next.takeIf { it < totalChars })
            put("matches", JsonArray(excerpts))
        }
    }

    fun snippet(hit: Int, archived: Boolean): JsonObject {
        val start = (hit - SNIPPET_CHARS / 4).coerceAtLeast(0)
        val slice = content.extractSlices(listOf(SliceRequest(start, SNIPPET_CHARS)), knownTotal = Int.MAX_VALUE).slices.single()
        return buildJsonObject {
            put("seq", id.seq)
            put("role", role)
            put("toolName", toolName)
            put("archived", archived)
            put("offset", slice.start)
            put("snippet", slice.text)
        }
    }
}

internal fun String.boundary(requested: Int): Int {
    val start = minOf(length, requested)
    return if (start in 1 until length && this[start].isLowSurrogate()) start - 1 else start
}
