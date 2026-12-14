package cc.noharry.agent.kernel.core.context
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.kernel.core.state.SESSION_MODEL_CALL_SOURCE_COMPACTION
import cc.noharry.agent.kernel.core.state.SESSION_MODEL_CALL_STATUS_CANCELLED
import cc.noharry.agent.kernel.core.state.SESSION_MODEL_CALL_STATUS_COMPLETED
import cc.noharry.agent.kernel.core.state.SESSION_MODEL_CALL_STATUS_FAILED
import cc.noharry.agent.kernel.core.state.StoredModelCall
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.isFatalLogFailure
import cc.noharry.agent.kernel.core.trace.CompactionSessionRecorder
import cc.noharry.agent.kernel.core.trace.ModelCallProbe
import cc.noharry.agent.kernel.core.trace.ModelCallRecorder
import cc.noharry.agent.platform.PlatformClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

/**
 * History compactor: an explicit input-token threshold disables legacy byte pressure.
 * Without it, retains the legacy byte/usage budget behavior.
 *
 * Main strategy: LLM summarization. Messages are classified into
 * Critical (never dropped/compressed), Compressible (LLM-summarized), and Droppable
 * (discarded first). When the model client is unavailable or summarization fails,
 * falls back to rule-based compression. A cancelled summary is rethrown as
 * cancellation, never turned into a failure or a fallback.
 */
internal class HistoryCompactor(
    private val modelClient: ModelClient?,
    private val budgetBytes: Int = MAX_LOOP_HISTORY_BYTES,
    private val minBatchMessages: Int = 4,
    private val maxSummaryBytes: Int = MAX_SUMMARY_BYTES,
    private val usageBudgetTokens: Int = DEFAULT_COMPACTION_USAGE_BUDGET_TOKENS,
    private val usageThresholdRatio: Double = DEFAULT_COMPACTION_USAGE_THRESHOLD_RATIO,
    private val inputTokenThreshold: Long? = null,
    private val nowEpochMillis: () -> Long = { PlatformClock.currentTimeMillis() },
) {
    private val effectiveByteBudget = if (inputTokenThreshold == null) budgetBytes else Int.MAX_VALUE

    init {
        require(inputTokenThreshold == null || inputTokenThreshold > 0) { "inputTokenThreshold must be positive." }
        require(usageBudgetTokens > 0) { "usageBudgetTokens must be positive." }
        require(usageThresholdRatio > 0.0 && usageThresholdRatio <= 1.0) {
            "usageThresholdRatio must be in (0.0, 1.0]."
        }
    }

    /** Whether [compact] would look at [messages] at all: over the byte budget, or [latestUsageTokens] over the threshold. */
    fun wouldCompact(messages: List<ModelMessage>, latestUsageTokens: Int?): Boolean =
        (inputTokenThreshold == null && encodedSize(messages) > budgetBytes) || latestUsageTokens?.let(::exceedsUsageThreshold) == true

    suspend fun compact(
        messages: List<ModelMessage>,
        context: MaterializerContext? = null,
        recorder: ModelCallRecorder? = null,
        latestUsageTokens: Int? = null,
        /** Logs the summary request ([summaryRequest] of [messages], not prepared) and returns it to send; null logs none. */
        logged: suspend (ModelRequest) -> HistoryCompactionRequestLog? = { null },
    ): CompactionResult {
        val overByteBudget = inputTokenThreshold == null && encodedSize(messages) > budgetBytes
        val overUsageBudget = latestUsageTokens?.let(::exceedsUsageThreshold) == true
        if (!overByteBudget && !overUsageBudget) {
            return CompactionResult.Unchanged(messages)
        }
        val folded = foldOldReadOnlyToolResults(messages)
        if (folded.count > 0 && encodedSize(folded.messages) <= effectiveByteBudget) {
            return CompactionResult.Compacted(
                messages = folded.messages.withoutOrphanToolProtocol(),
                droppedCount = folded.count,
                summaryBytes = 0,
            )
        }
        val (critical, compressible, droppable) = partition(folded.messages)
        val kept = critical + compressible
        if (!overUsageBudget && encodedSize(kept) <= effectiveByteBudget) {
            return CompactionResult.Unchanged(
                folded.messages
                    .filterNot { classifyMessage(it) == MessageRetention.Droppable }
                    .withoutOrphanToolProtocol(),
            )
        }
        if (compressible.size >= minBatchMessages) {
            val summary = summarize(compressible, context, recorder, logged)
            var compacted = critical.withoutToolProtocol() + listOf(summaryMessage(summary))
            while (encodedSize(compacted) > effectiveByteBudget && compacted.size > critical.size + 1) {
                compacted = compacted.drop(1)
            }
            return CompactionResult.Compacted(compacted, droppable.size, summary.encodeToByteArray().size)
        }
        return CompactionResult.Unchanged(kept)
    }

    /**
     * Folds each old read-only result once. An already folded result is left byte-identical: rewriting it
     * would change an early message on every round and invalidate the provider prompt cache for the whole
     * history after it, and it would count as progress when nothing was actually reduced. For the same reason a
     * result is folded only when that at least halves it: a short result folded into a preview of itself saves
     * little, or grows, and still costs the cache after it.
     */
    private fun foldOldReadOnlyToolResults(messages: List<ModelMessage>): FoldedMessages {
        val readOnlyIndexes = messages.indices.filter { index -> messages[index].isReadOnlyToolResult() }
        val keepIndexes = readOnlyIndexes.takeLast(RECENT_READ_ONLY_TOOL_RESULTS_TO_KEEP).toSet()
        var foldedCount = 0
        val folded = messages.mapIndexed { index, message ->
            val content = if (index in readOnlyIndexes && index !in keepIndexes && !message.isFoldedToolResult()) {
                foldedToolResultContent(message).takeIf { it.utf8Size() * 2 <= message.content.utf8Size() }
            } else null
            if (content == null) message else message.copy(content = content).also { foldedCount += 1 }
        }
        return FoldedMessages(folded, foldedCount)
    }

    private fun exceedsUsageThreshold(tokens: Int): Boolean {
        val threshold = inputTokenThreshold ?: kotlin.math.ceil(usageBudgetTokens * usageThresholdRatio).toLong().coerceAtLeast(1)
        return tokens.toLong() >= threshold
    }

    private suspend fun summarize(
        messages: List<ModelMessage>,
        context: MaterializerContext?,
        recorder: ModelCallRecorder?,
        logged: suspend (ModelRequest) -> HistoryCompactionRequestLog?,
    ): String {
        val client = modelClient ?: return ruleBasedFallback(messages)
        val startedAt = nowEpochMillis()
        val request = summaryRequestOf(messages)
        val canonical = recorder as? CompactionSessionRecorder
        if (context != null) canonical?.recordModelRequest(context, request)
        val probe = modelCallProbe(context, recorder, request, startedAt)
        var sent: HistoryCompactionRequestLog? = null
        return try {
            sent = logged(request)
            val result = StringBuilder()
            client.complete(sent?.request ?: request.wellFormedRequest()).collect { event ->
                sent?.accept(event)
                if (context != null) {
                    canonical?.recordModelStreamEvent(context, event)
                    if (event is ModelEvent.UsageDelta) canonical?.recordUsage(context, event)
                }
                probe?.recordEvent(event)
                if (event == ModelEvent.Completed) {
                    probe?.finish(SESSION_MODEL_CALL_STATUS_COMPLETED)
                }
                if (event is ModelEvent.TextDelta) result.append(event.text)
            }
            probe?.finish(SESSION_MODEL_CALL_STATUS_COMPLETED)
            sent?.completed()
            result.toString().takeWholeChars(maxSummaryBytes)
        } catch (cancelled: CancellationException) {
            probe?.finish(SESSION_MODEL_CALL_STATUS_CANCELLED)
            sent?.cancelled()
            throw cancelled
        } catch (error: Exception) {
            if (error.isFatalLogFailure()) throw error
            probe?.finish(SESSION_MODEL_CALL_STATUS_FAILED, RuntimeErrorCode.MODEL_LOOP_FAILED.wireCode)
            sent?.failed(error)
            ruleBasedFallback(messages)
        }
    }

    /** The request that summarizes [compressible]: one message listing them, under the compactor's own prompt. */
    private fun summaryRequestOf(compressible: List<ModelMessage>): ModelRequest = ModelRequest(
        messages = listOf(ModelMessage(role = "user", content = compactionSource(compressible))),
        system = COMPACTION_PROMPT,
        tools = emptyList(),
    )

    private fun modelCallProbe(
        context: MaterializerContext?,
        recorder: ModelCallRecorder?,
        request: ModelRequest?,
        startedAt: Long,
    ): ModelCallProbe? {
        if (context == null || recorder == null) return null
        return ModelCallProbe(
            call = StoredModelCall(
                runId = context.runId,
                sessionId = context.sessionId,
                callId = recorder.nextModelCallId(context.runId),
                status = SESSION_MODEL_CALL_STATUS_COMPLETED,
                source = SESSION_MODEL_CALL_SOURCE_COMPACTION,
                modelRef = context.modelRef?.wireValue().orEmpty(),
                startedAtEpochMillis = startedAt,
                finishedAtEpochMillis = startedAt,
                durationMs = 0L,
                messageCount = request?.messages?.size ?: 0,
                toolCount = request?.tools?.size ?: 0,
            ),
            nowEpochMillis = nowEpochMillis,
            recorder = recorder,
        )
    }

    private fun compactionSource(messages: List<ModelMessage>): String =
        buildString {
            appendLine("Conversation history to summarize:")
            messages.forEachIndexed { index, message ->
                append(index + 1)
                append(". ")
                append(message.compactionLabel())
                append(": ")
                append(message.compactionContent().compactionPreview())
                appendLine()
            }
        }.takeWholeChars(MAX_SUMMARY_SOURCE_CHARS)

    private fun ruleBasedFallback(messages: List<ModelMessage>): String =
        messages.joinToString(separator = "\n") { message ->
            val preview = message.compactionContent().takeWholeChars(RULE_FALLBACK_PREVIEW_CHARS)
            "[${message.compactionLabel()}] $preview"
        }.takeWholeChars(maxSummaryBytes)

    private fun partition(messages: List<ModelMessage>): Triple<List<ModelMessage>, List<ModelMessage>, List<ModelMessage>> {
        val critical = mutableListOf<ModelMessage>()
        val compressible = mutableListOf<ModelMessage>()
        val droppable = mutableListOf<ModelMessage>()
        val firstUserIndex = messages.indexOfFirst { it.role == "user" && it.toolCallId == null }
        messages.forEachIndexed { index, message ->
            when (classifyMessage(message, index, firstUserIndex)) {
                MessageRetention.Critical -> critical.add(message)
                MessageRetention.Compressible -> compressible.add(message)
                MessageRetention.Droppable -> droppable.add(message)
            }
        }
        return Triple(critical, compressible, droppable)
    }

    private fun classifyMessage(message: ModelMessage, index: Int = -1, firstUserIndex: Int = -1): MessageRetention {
        if (index == 0 && firstUserIndex == 0) return MessageRetention.Critical
        if (index >= 0 && index == firstUserIndex) return MessageRetention.Critical
        if (message.isAssistantToolCallMessage()) return MessageRetention.Compressible
        if (message.role == "assistant" && message.content.contains("\"response\"")) return MessageRetention.Critical
        if (message.role == "tool" && message.toolName == "list_dir") return MessageRetention.Droppable
        if (message.role == "tool") return MessageRetention.Compressible
        return MessageRetention.Critical
    }

    private fun encodedSize(messages: List<ModelMessage>): Int =
        messages.joinToString(separator = "\n") { it.content }.encodeToByteArray().size

    internal companion object {
        /**
         * The request [compact] sends to summarize [messages], a run's own messages: their compressible part after old
         * read-only results are folded, which depends on nothing but [messages] (`CompactionRequests` rebuilds it).
         */
        fun summaryRequest(messages: List<ModelMessage>): ModelRequest = with(HistoryCompactor(modelClient = null)) {
            summaryRequestOf(partition(foldOldReadOnlyToolResults(messages).messages).second)
        }
    }
}

private fun summaryMessage(summary: String): ModelMessage =
    ModelMessage(role = "user", content = "Previous context summary:\n$summary")

private fun ModelMessage.isAssistantToolCallMessage(): Boolean =
    role == "assistant" && !toolCallId.isNullOrBlank() && !toolName.isNullOrBlank()

private fun ModelMessage.isToolResultMessage(): Boolean =
    role == "tool" && !toolCallId.isNullOrBlank()

private fun List<ModelMessage>.withoutToolProtocol(): List<ModelMessage> =
    filterNot { it.isAssistantToolCallMessage() || it.isToolResultMessage() }

private fun List<ModelMessage>.withoutOrphanToolProtocol(): List<ModelMessage> {
    val toolResultIds = filter { it.isToolResultMessage() }.mapNotNull { it.toolCallId }.toSet()
    val assistantIds = filter { it.isAssistantToolCallMessage() }.mapNotNull { it.toolCallId }.toSet()
    return filterNot { message ->
        (message.isAssistantToolCallMessage() && message.toolCallId.orEmpty() !in toolResultIds) ||
            (message.isToolResultMessage() && message.toolCallId.orEmpty() !in assistantIds)
    }
}

private fun ModelMessage.compactionLabel(): String =
    buildString {
        append(role)
        toolName?.takeIf { it.isNotBlank() }?.let { append(" tool=").append(it) }
        toolCallId?.takeIf { it.isNotBlank() }?.let { append(" call=").append(it) }
    }

/** Prefer protocol facts over verbose raw MCP content only in the derived summary input. */
private fun ModelMessage.compactionContent(): String {
    if (isAssistantToolCallMessage()) return "arguments=${toolArgumentsJson.orEmpty()}\n$content"
    if (role != "tool") return content
    val root = runCatching { Json.parseToJsonElement(content) as? JsonObject }.getOrNull() ?: return content
    if (root["error"] != null && root["error"] != JsonNull) return content
    val result = root["result"] as? JsonObject ?: root
    val structured = result["structuredContent"] as? JsonObject ?: return content
    return buildJsonObject {
        root["ok"]?.let { put("ok", it) }
        root["isError"]?.let { put("providerIsError", it) }
        result["isError"]?.let { put("isError", it) }
        put("structuredContent", buildJsonObject {
            structured["status"]?.let { put("status", it) }
            structured.forEach { (key, value) -> if (key != "status") put(key, value) }
        })
    }.toString()
}

private fun String.compactionPreview(): String =
    lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString(" ")
        .takeWholeChars(SUMMARY_MESSAGE_PREVIEW_CHARS)

private fun ModelMessage.isReadOnlyToolResult(): Boolean =
    role == "tool" && toolName in FOLDABLE_READ_ONLY_TOOL_NAMES

/** The UTF-8 size of the text as the log keeps it (a lone surrogate as U+FFFD), so the frozen template counts the same. */
private fun String.utf8Size(): Int = wellFormedText(this).encodeToByteArray().size

private fun ModelMessage.isFoldedToolResult(): Boolean =
    content.startsWith(FOLDED_TOOL_RESULT_PREFIX)

private fun foldedToolResultContent(message: ModelMessage): String =
    """$FOLDED_TOOL_RESULT_PREFIX{"tool":"${message.toolName.orEmpty().escapeJson()}","originalBytes":${message.content.utf8Size()},"preview":"${message.content.compactionPreview().takeWholeChars(FOLDED_TOOL_RESULT_PREVIEW_CHARS).escapeJson()}"}}"""

private const val FOLDED_TOOL_RESULT_PREFIX = """{"foldedToolResult":"""

private fun String.escapeJson(): String =
    replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

internal sealed interface MessageRetention {
    data object Critical : MessageRetention
    data object Compressible : MessageRetention
    data object Droppable : MessageRetention
}

internal sealed interface CompactionResult {
    /** The run's messages after compaction. */
    val messages: List<ModelMessage>

    data class Unchanged(override val messages: List<ModelMessage>) : CompactionResult
    data class Compacted(override val messages: List<ModelMessage>, val droppedCount: Int, val summaryBytes: Int) : CompactionResult
}

private data class FoldedMessages(val messages: List<ModelMessage>, val count: Int)

private const val MAX_SUMMARY_BYTES = 2048
private const val MAX_SUMMARY_SOURCE_CHARS = 24000
private const val SUMMARY_MESSAGE_PREVIEW_CHARS = 1500
private const val RULE_FALLBACK_PREVIEW_CHARS = 200
private const val DEFAULT_COMPACTION_USAGE_BUDGET_TOKENS = 120_000
private const val DEFAULT_COMPACTION_USAGE_THRESHOLD_RATIO = 0.9
private const val RECENT_READ_ONLY_TOOL_RESULTS_TO_KEEP = 1
private const val FOLDED_TOOL_RESULT_PREVIEW_CHARS = 200

private val FOLDABLE_READ_ONLY_TOOL_NAMES = setOf(
    "list_dir",
    "read_file",
    "grep",
    "search_tools",
)

private val COMPACTION_PROMPT = """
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

internal interface HistoryCompactionRequestLog {
    val request: ModelRequest
    fun accept(event: ModelEvent)
    fun completed()
    fun cancelled()
    fun failed(error: Throwable)
}

private fun ModelRequest.wellFormedRequest(): ModelRequest = copy(
    system = system?.let(::wellFormedText),
    messages = messages.map { message ->
        message.copy(
            role = wellFormedText(message.role),
            content = wellFormedText(message.content),
            toolCallId = message.toolCallId?.let(::wellFormedText),
            toolName = message.toolName?.let(::wellFormedText),
            toolArgumentsJson = message.toolArgumentsJson?.let(::wellFormedText),
            thinkingSignature = message.thinkingSignature?.let(::wellFormedText),
            reasoningContent = message.reasoningContent?.let(::wellFormedText),
        )
    },
)

/** The run compactor's byte budget without a context window: past it, a run's own messages are compacted. */
internal const val MAX_LOOP_HISTORY_BYTES = 512 * 1024
