package cc.noharry.agent.runtime.log

import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

/**
 * Template 2 (`CompactionTemplate.RUN_SUMMARY`, `docs/design/log-as-source-detail.md` 2.3): the request the run
 * compactor (`HistoryCompactor`) sent to summarise a run's own messages, frozen. Its rules are copied here, not called,
 * so a change of the compactor cannot change how a logged request rebuilds: a compactor that sends anything else takes a
 * new template, and a test checks this copy against the compactor on messages that reach every rule.
 *
 * The rules: old read-only results (`list_dir`, `read_file`, `grep`, `search_tools`, all but the newest) fold into a
 * preview when that at least halves them; the compressible messages (calls, and results but `list_dir`'s, not the
 * first user message) are listed, each as its role, tool and call id and a one-line preview of its content (a result's
 * structured content first), under the compactor's own prompt, with no tools, model or cache key. Text is cut between
 * code points ([takeWhole]) and sizes are of the text as the log keeps it, as the compactor cuts and counts.
 */
internal object RunSummaryTemplate {
    /** The request that summarises [messages], a run's own messages in history order. */
    fun request(messages: List<ModelMessage>): ModelRequest = ModelRequest(
        messages = listOf(ModelMessage(role = "user", content = source(compressible(folded(messages))))),
        system = PROMPT,
        tools = emptyList(),
    )

    private fun folded(messages: List<ModelMessage>): List<ModelMessage> {
        val readOnly = messages.indices.filter { messages[it].role == "tool" && messages[it].toolName in FOLDABLE }
        val kept = readOnly.takeLast(RECENT_KEPT).toSet()
        return messages.mapIndexed { index, message ->
            val content = if (index in readOnly && index !in kept && !message.content.startsWith(FOLDED_PREFIX)) {
                foldedContent(message).takeIf { it.utf8Size() * 2 <= message.content.utf8Size() }
            } else null
            if (content == null) message else message.copy(content = content)
        }
    }

    private fun compressible(messages: List<ModelMessage>): List<ModelMessage> {
        val firstUser = messages.indexOfFirst { it.role == "user" && it.toolCallId == null }
        return messages.filterIndexed { index, message ->
            when {
                index == firstUser -> false
                message.isCall() -> true
                message.role == "assistant" && message.content.contains("\"response\"") -> false
                message.role == "tool" -> message.toolName != "list_dir"
                else -> false
            }
        }
    }

    private fun source(messages: List<ModelMessage>): String = buildString {
        appendLine("Conversation history to summarize:")
        messages.forEachIndexed { index, message ->
            append(index + 1)
            append(". ")
            append(message.label())
            append(": ")
            append(message.content().preview())
            appendLine()
        }
    }.takeWhole(MAX_SOURCE_CHARS)

    private fun ModelMessage.label(): String = buildString {
        append(role)
        toolName?.takeIf { it.isNotBlank() }?.let { append(" tool=").append(it) }
        toolCallId?.takeIf { it.isNotBlank() }?.let { append(" call=").append(it) }
    }

    private fun ModelMessage.content(): String {
        if (isCall()) return "arguments=${toolArgumentsJson.orEmpty()}\n$content"
        if (role != "tool") return content
        val root = runCatching { Json.parseToJsonElement(content) as? JsonObject }.getOrNull() ?: return content
        if (root["error"] != null && root["error"] != JsonNull) return content
        val result = root["result"] as? JsonObject ?: root
        val structured = result["structuredContent"] as? JsonObject ?: return content
        return buildJsonObject {
            root["ok"]?.let { put("ok", it) }
            root["isError"]?.let { put("providerIsError", it) }
            result["isError"]?.let { put("isError", it) }
            put(
                "structuredContent",
                buildJsonObject {
                    structured["status"]?.let { put("status", it) }
                    structured.forEach { (key, value) -> if (key != "status") put(key, value) }
                },
            )
        }.toString()
    }

    private fun ModelMessage.isCall(): Boolean = role == "assistant" && !toolCallId.isNullOrBlank() && !toolName.isNullOrBlank()

    private fun String.preview(): String =
        lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ").takeWhole(PREVIEW_CHARS)

    private fun foldedContent(message: ModelMessage): String =
        """$FOLDED_PREFIX{"tool":"${message.toolName.orEmpty().escaped()}","originalBytes":${message.content.utf8Size()},""" +
            """"preview":"${message.content.preview().takeWhole(FOLDED_PREVIEW_CHARS).escaped()}"}}"""

    private fun String.escaped(): String = replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

    /** The UTF-8 size of the text as the log keeps it (a lone surrogate as U+FFFD), which the compactor counts too. */
    private fun String.utf8Size(): Int = wellFormed(this).toByteArray(Charsets.UTF_8).size

    private const val MAX_SOURCE_CHARS = 24_000
    private const val PREVIEW_CHARS = 1_500
    private const val RECENT_KEPT = 1
    private const val FOLDED_PREVIEW_CHARS = 200
    private const val FOLDED_PREFIX = """{"foldedToolResult":"""
    private val FOLDABLE = setOf("list_dir", "read_file", "grep", "search_tools")

    private val PROMPT = """
        You are a context compactor. Summarize the following conversation history into a concise retention block. Preserve:
        - The user's original intent and any concrete values (amounts, places, names, settings).
        - Tool calls that succeeded and their key results (not full JSON, just outcomes).
        - Tool calls that failed and the error pattern.
        - Any decisions or constraints established.
        Discard:
        - Verbose tool output (full catalog listings, full file contents, full schemas).
        - Redundant exploration steps.
        Output a single paragraph or short bullet list. Do not add commentary.
    """.trimIndent()
}
