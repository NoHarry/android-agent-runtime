package cc.noharry.agent.runtime.log

import cc.noharry.agent.runtime.log.records.EditOp
import cc.noharry.agent.runtime.log.records.EditReason
import cc.noharry.agent.runtime.log.records.HistoryEditRecord
import cc.noharry.agent.runtime.log.records.LoggedText
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.MessageRecord
import cc.noharry.agent.runtime.log.records.NodeId
import cc.noharry.agent.spi.model.ModelMessage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal const val OFFLOADED_RESULT_PREFIX = """{"offloadedToolResult":"""
internal const val MAX_INLINE_TOOL_RESULT_CHARS = 32_768
private const val PREVIEW_END_CHARS = 1024

internal fun String.isToolResultPointer(): Boolean =
    startsWith(CLEARED_RESULT_PREFIX) || startsWith(OFFLOADED_RESULT_PREFIX)

/** The original node is already in the log. Its resolved text has passed redaction, even for a tool.result reference. */
internal fun TurnLog.offloadToolResult(result: ModelMessage, id: NodeId) {
    if (result.role != "tool" || result.toolName == "search_history" ||
        result.content.length <= MAX_INLINE_TOOL_RESULT_CHARS || result.content.isToolResultPointer()
    ) return
    val stored = history { state -> state.nodeList.last { it.id == id }.message }
    val content = (stored.content as? LoggedText.Inline)?.text ?: return
    if (content.length <= MAX_INLINE_TOOL_RESULT_CHARS || content.isToolResultPointer()) return
    val preview = offloadPreview(stored.toolName, id.seq, content)
    val replacement = MessageRecord(MessageOrigin.ROUND, stored.copy(content = LoggedText.Inline(preview)))
    append(HistoryEditRecord(EditOp.REPLACE, id, id, listOf(replacement), EditReason.COMPACTION))
}

private fun offloadPreview(tool: String?, seq: Long, content: String): String {
    val head = content.takeWhole(PREVIEW_END_CHARS)
    val tail = content.substring(content.boundary(content.length - PREVIEW_END_CHARS))
    return buildJsonObject {
        putJsonObject("offloadedToolResult") {
            put("tool", tool)
            put("seq", seq)
            put("totalChars", content.length)
            put("omittedChars", content.length - head.length - tail.length)
            put("head", head)
            put("tail", tail)
            put("recall", "Call search_history(seq=$seq, query=...) to search inside this output, or search_history(seq=$seq, offset=..., max_chars=...) to read any slice.")
        }
    }.toString()
}

/** An offload can itself be retained by a later edit. Its embedded seq still names the full result. */
internal fun String.offloadedToolSeq(): Long? {
    if (!startsWith(OFFLOADED_RESULT_PREFIX)) return null
    val root = runCatching { Json.parseToJsonElement(this) }.getOrNull() as? JsonObject ?: return null
    val pointer = root["offloadedToolResult"] as? JsonObject ?: return null
    return (pointer["seq"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }
}
