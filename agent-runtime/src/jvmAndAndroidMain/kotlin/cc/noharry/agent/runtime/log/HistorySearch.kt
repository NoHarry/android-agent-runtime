@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.projections.HistoryNode
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.NodeId
import cc.noharry.agent.runtime.log.records.RefField
import cc.noharry.agent.runtime.log.records.Values
import cc.noharry.agent.runtime.log.records.blobSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

private const val SNIPPET_CHARS = 320
internal const val CLEARED_RESULT_PREFIX = """{"clearedToolResult":"""
private val searchableOrigins = setOf(
    MessageOrigin.INPUT, MessageOrigin.ROUND, MessageOrigin.STEER, MessageOrigin.RUN_CONTEXT,
)
private val whitespace = Regex("""\s+""")

/** A tool is bound to its own turn. Neither the arguments nor a workspace can select a different log. */
internal suspend fun TurnLog.searchHistory(arguments: String): String = withContext(Dispatchers.IO) {
    val args = runCatching { Json.parseToJsonElement(arguments) }.getOrNull() as? JsonObject
        ?: return@withContext invalid("Expected an object.")
    val query = (args["query"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty().trim()
    val rawSeq = args["seq"]?.takeUnless { it is JsonNull }
    val parsedSeq = (rawSeq as? JsonPrimitive)?.longOrNull
    if (rawSeq != null && (parsedSeq == null || parsedSeq < 0)) return@withContext invalid("Expected a non-negative seq.")
    val seq = parsedSeq?.takeUnless { it == 0L && query.isNotEmpty() }
    if (seq == null && query.isEmpty()) return@withContext invalid("Supply query or seq.")
    val role = (args["role"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: "any"
    if (role !in listOf("any", "user", "assistant", "tool")) return@withContext invalid("Unknown role.")
    val limit = args.bounded("max_results", 5, 1, 10)
    val maxChars = args.bounded("max_chars", 2000, 1, 8000)
    val offset = args.bounded("offset", 0, 0, Int.MAX_VALUE)
    val terms = query.split(whitespace)
    val (end, active) = history { state -> log.lastSeq to state.nodeList.mapTo(HashSet()) { it.id } }
    val archivedMatches = ArrayDeque<JsonObject>()
    val activeMatches = ArrayDeque<JsonObject>()
    log.records(seq ?: 0, minOf(seq ?: end, end)).use { cursor ->
        while (true) {
            ensureActive()
            val record = cursor.next() ?: break
            val message = log.sourceMessage(record, role) ?: continue
            val archived = message.id !in active
            if (seq != null) return@withContext message.page(offset, maxChars, archived).toString()
            val hit = message.content.matchOffset(query, terms)
            if (hit < 0) continue
            val matches = if (archived) archivedMatches else activeMatches
            if (matches.size == limit) matches.removeFirst()
            matches.addLast(message.snippet(hit, archived))
        }
    }
    if (seq != null) return@withContext """{"ok":false,"code":"NOT_FOUND","message":"No matching message at this seq. Omit seq or pass seq=0 to search by query."}"""
    buildJsonObject {
        put("ok", true)
        put("matches", JsonArray(archivedMatches.reversed() + activeMatches.reversed().take(limit - archivedMatches.size)))
    }.toString()
}

private fun invalid(message: String): String = buildJsonObject {
    put("ok", false)
    put("code", "SCHEMA_VALIDATION_FAILED")
    put("message", message)
}.toString()

private fun JsonObject.bounded(key: String, default: Int, min: Int, max: Int): Int =
    (this[key] as? JsonPrimitive)?.longOrNull?.coerceIn(min.toLong(), max.toLong())?.toInt() ?: default

private fun String.matchOffset(query: String, terms: List<String>): Int {
    val exact = indexOf(query, ignoreCase = true)
    if (exact >= 0 || terms.size == 1) return exact
    var first = length
    for (term in terms) {
        val at = indexOf(term, ignoreCase = true)
        if (at < 0) return -1
        first = minOf(first, at)
    }
    return first
}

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
    val refs = Refs(record, blobSource, SessionEventReads.refLookup(this))
    val content = refs.text(RefField.CONTENT, m.element("content")).value
    if (actualRole == "tool" && content.isToolResultPointer()) return null
    val id = if (record.recordType == RecordType.MESSAGE) NodeId(record.seq) else NodeId(record.seq, 0)
    fun field(key: String) = m.elementOrNull(key)?.let { Values.readString(it, blobSource) }
    return HistoryText(id, actualRole, field("toolName"), field("toolCallId"), content.ifEmpty { field("said").orEmpty() })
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
                candidate.content == text
            ) return record.seq
        }
    }
}

private class HistoryText(val id: NodeId, val role: String, val toolName: String?, val callId: String?, val content: String) {
    fun page(requested: Int, maxChars: Int, archived: Boolean): JsonObject {
        val start = content.boundary(requested)
        val page = content.sliceWhole(start, maxChars)
        val next = start + page.length
        return buildJsonObject {
            put("ok", true)
            put("seq", id.seq)
            put("role", role)
            put("toolName", toolName)
            put("archived", archived)
            put("content", page)
            put("totalChars", content.length)
            put("offset", start)
            put("hasMore", next < content.length)
            put("nextOffset", next.takeIf { it < content.length })
        }
    }

    fun snippet(hit: Int, archived: Boolean): JsonObject {
        val start = content.boundary((hit - SNIPPET_CHARS / 4).coerceAtLeast(0))
        return buildJsonObject {
            put("seq", id.seq)
            put("role", role)
            put("toolName", toolName)
            put("archived", archived)
            put("offset", start)
            put("snippet", content.sliceWhole(start, SNIPPET_CHARS))
        }
    }
}

internal fun String.boundary(requested: Int): Int {
    val start = minOf(length, requested)
    return if (start in 1 until length && this[start].isLowSurrogate()) start - 1 else start
}

private fun String.sliceWhole(start: Int, limit: Int): String {
    // Even a one-unit page at a supplementary character must make progress.
    val size = if (limit == 1 && getOrNull(start)?.isHighSurrogate() == true) 2 else limit
    val available = minOf(length - start, size + 1)
    return substring(start, start + available).takeWhole(size)
}
