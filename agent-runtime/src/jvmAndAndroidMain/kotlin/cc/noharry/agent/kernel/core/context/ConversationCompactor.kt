package cc.noharry.agent.kernel.core.context
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.model.ModelTool
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.kernel.core.loop.LoopBudgetTracker
import cc.noharry.agent.kernel.core.loop.modelPromptCacheKey
import cc.noharry.agent.kernel.core.state.SESSION_MODEL_CALL_SOURCE_COMPACTION
import cc.noharry.agent.kernel.core.state.SESSION_MODEL_CALL_STATUS_CANCELLED
import cc.noharry.agent.kernel.core.state.SESSION_MODEL_CALL_STATUS_COMPLETED
import cc.noharry.agent.kernel.core.state.SESSION_MODEL_CALL_STATUS_FAILED
import cc.noharry.agent.kernel.core.state.StoredModelCall
import cc.noharry.agent.kernel.core.tools.MaterializerContext
import cc.noharry.agent.kernel.core.trace.LoopSessionRecorder
import cc.noharry.agent.kernel.core.trace.ModelCallProbe
import cc.noharry.agent.kernel.core.trace.NativePublicEventBuffer
import cc.noharry.agent.runtime.log.CLEARED_RESULT_PREFIX
import cc.noharry.agent.runtime.log.CompactionLog
import cc.noharry.agent.runtime.log.LogFailedException
import cc.noharry.agent.runtime.log.ModelCalls
import cc.noharry.agent.runtime.log.SentRequest
import cc.noharry.agent.runtime.log.offloadedToolSeq
import cc.noharry.agent.runtime.log.asTurnError
import cc.noharry.agent.runtime.log.takeWhole
import cc.noharry.agent.runtime.log.projections.HistoryNode
import cc.noharry.agent.runtime.log.records.MessageOrigin
import cc.noharry.agent.runtime.log.records.ResponseStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Thread-level compaction, after Codex and DeepSeek Harness (dsh). When the latest request comes near the context
 * window, clear stale tool outputs first. Only if still needed, replace the oldest runs with a checkpoint.
 *
 * The summary request repeats the system prompt, the tool list and the surviving prefix of history, then adds one
 * instruction (dsh), so the provider can reuse the prefix from its cache. Runs are kept
 * whole, so a tool call is never separated from its result. An earlier checkpoint in the span is merged, not copied.
 * A failed, empty or oversized summary leaves any successful tool-result edits in place. Summarizing the current
 * run is left to [HistoryCompactor].
 */
internal class ConversationCompactor(
    private val modelClient: ModelClient?,
    /** Input tokens at which the conversation is compacted: the window times the compaction ratio. */
    private val thresholdTokens: Long,
    /** Recent conversation kept as it was, in tokens; dsh keeps 16% of the window. */
    private val retainTokens: Long,
    private val nowEpochMillis: () -> Long = { System.currentTimeMillis() },
) {
    init {
        require(thresholdTokens > 0 && retainTokens in 0 until thresholdTokens) { "retainTokens must be below thresholdTokens." }
    }

    suspend fun compactIfNeeded(
        log: CompactionLog,
        systemPrompt: String,
        tools: List<ModelTool>,
        latestInputTokens: Long?,
        context: MaterializerContext,
        recorder: LoopSessionRecorder,
        publicEvents: NativePublicEventBuffer? = null,
    ): ConversationCompaction? {
        if (latestInputTokens == null || latestInputTokens < thresholdTokens) return null
        val nodes = log.nodes()
        // Providers report tokens per request, not per message: estimate from the latest request's bytes.
        val requestBytes = systemPrompt.utf8Size() + tools.sumOf { it.name.utf8Size() + it.schemaJson.utf8Size() } +
            nodes.map { it.textMessage() }.messageBytes()
        val tokensPerByte = latestInputTokens.toDouble() / requestBytes.coerceAtLeast(1)
        val cleared = clearStaleResults(log, nodes, tokensPerByte, latestInputTokens)
        if (cleared != null) {
            publicEvents?.record(cleared)
            if (!cleared.stillOverThreshold) return cleared
        }
        if (modelClient == null || log.checkpointed()) return cleared
        val checkpoint = checkpoint(modelClient, log, systemPrompt, tools, tokensPerByte, context, recorder) ?: return cleared
        publicEvents?.record(checkpoint)
        return checkpoint
    }

    private fun clearStaleResults(
        log: CompactionLog,
        nodes: List<HistoryNode>,
        tokensPerByte: Double,
        latestInputTokens: Long,
    ): ConversationCompaction? {
        var savedBytes = 0
        var cleared = 0
        val results = nodes.filter { it.message.role == "tool" }
        for (node in results.dropLast(RETAIN_RECENT_TOOL_RESULTS)) {
            if (node.origin != MessageOrigin.ROUND || node.message.toolName == "update_todo") continue
            val result = node.textMessage()
            if (result.content.startsWith(CLEARED_RESULT_PREFIX)) continue
            val bytes = result.content.utf8Size()
            if (bytes < MIN_TOOL_RESULT_BYTES) continue
            val seq = result.content.offloadedToolSeq() ?: log.originalToolSeq(node) ?: continue
            val pointer = result.pointer(seq, bytes)
            val size = pointer.utf8Size()
            if (size > bytes / 2) continue
            log.clearResult(node, pointer)
            savedBytes += bytes - size
            cleared++
        }
        if (cleared == 0) return null
        val projectedTokens = latestInputTokens - savedBytes * tokensPerByte
        return ConversationCompaction(nodes.size, nodes.size, cleared, summaryBytes = 0, stillOverThreshold = projectedTokens >= thresholdTokens)
    }

    private suspend fun checkpoint(
        client: ModelClient,
        log: CompactionLog,
        systemPrompt: String,
        tools: List<ModelTool>,
        tokensPerByte: Double,
        context: MaterializerContext,
        recorder: LoopSessionRecorder,
    ): ConversationCompaction? {
        // Read the edited nodes again so the range, the replay and the model all see the same pointers.
        val runs = log.earlierRuns()
        val own = log.ownText()
        var keptTokens = own.messageBytes() * tokensPerByte
        var retainedCount = 0
        for (run in runs.asReversed()) {
            val next = keptTokens + run.messages.messageBytes() * tokensPerByte
            if (next > retainTokens) break
            keptTokens = next
            retainedCount += 1
        }
        val span = runs.dropLast(retainedCount)
        if (span.isEmpty() || span.singleOrNull()?.messages?.isCheckpoint() == true) return null
        val spanMessages = span.flatMap { it.messages }
        val earlier = runs.flatMap { it.nodes }
        val summary = summarize(client, systemPrompt, tools, spanMessages, context, recorder) { request ->
            log.checkpoint(client, request, earlier, spanMessages.size)
        } ?: return null
        val checkpoint = checkpointMessage(summary, earlier.take(spanMessages.size), tools.any { it.name == "search_history" })
        if (checkpoint.content.utf8Size() >= spanMessages.messageBytes()) return null
        val retained = runs.takeLast(retainedCount)
        log.replaced(earlier, listOf(checkpoint) + retained.flatMap { it.messages })
        return ConversationCompaction(
            beforeMessageCount = runs.sumOf { it.messages.size } + own.size,
            afterMessageCount = 1 + retained.sumOf { it.messages.size } + own.size,
            compactedMessageCount = spanMessages.size,
            summaryBytes = summary.utf8Size(),
        )
    }

    private suspend fun summarize(
        client: ModelClient,
        systemPrompt: String,
        tools: List<ModelTool>,
        span: List<ModelMessage>,
        context: MaterializerContext,
        recorder: LoopSessionRecorder,
        logged: suspend (ModelRequest) -> SentRequest?,
    ): String? {
        val request = ModelRequest(
            messages = span + ModelMessage(role = "user", content = CONVERSATION_COMPACTION_INSTRUCTION_V2),
            tools = tools,
            system = systemPrompt,
            modelRef = context.modelRef,
            promptCacheKey = modelPromptCacheKey(context.sessionId),
        )
        val startedAt = nowEpochMillis()
        recorder.recordModelRequest(context, request)
        val probe = modelCallProbe(context, recorder, request, startedAt)
        var sent: SentRequest? = null
        return try {
            sent = logged(request) ?: ModelCalls.unlogged(client, request)
            val text = StringBuilder()
            // Only the text is kept; a tool call the model makes anyway is ignored.
            client.complete(sent.request).collect { event ->
                sent.accept(event)
                recorder.recordModelStreamEvent(context, event)
                if (event is ModelEvent.UsageDelta) recorder.recordUsage(context, event)
                probe.recordEvent(event)
                if (event is ModelEvent.TextDelta) text.append(event.text)
            }
            probe.finish(SESSION_MODEL_CALL_STATUS_COMPLETED)
            sent.end(ResponseStatus.COMPLETED)
            text.toString().trim().takeWhole(MAX_CHECKPOINT_CHARS).takeIf { it.isNotEmpty() }
        } catch (failure: LogFailedException) {
            throw failure
        } catch (cancelled: CancellationException) {
            probe.finish(SESSION_MODEL_CALL_STATUS_CANCELLED)
            sent?.end(ResponseStatus.CANCELLED)
            throw cancelled
        } catch (error: Exception) {
            probe.finish(SESSION_MODEL_CALL_STATUS_FAILED, RuntimeErrorCode.MODEL_LOOP_FAILED.wireCode)
            sent?.end(ResponseStatus.FAILED, error.asTurnError())
            null
        }
    }

    private fun modelCallProbe(
        context: MaterializerContext,
        recorder: LoopSessionRecorder,
        request: ModelRequest,
        startedAt: Long,
    ) = ModelCallProbe(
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
            messageCount = request.messages.size,
            toolCount = request.tools.size,
        ),
        nowEpochMillis = nowEpochMillis,
        recorder = recorder,
    )
}

internal data class ConversationCompaction(
    val beforeMessageCount: Int,
    val afterMessageCount: Int,
    val compactedMessageCount: Int,
    val summaryBytes: Int,
    val stillOverThreshold: Boolean = false,
)

/** Before a run's first request: the previous request's size tells whether the thread must be compacted first. */
internal suspend fun ConversationCompactor?.compactBeforeRun(
    systemPrompt: suspend () -> String,
    tools: () -> List<ModelTool>,
    context: MaterializerContext,
    recorder: LoopSessionRecorder,
    publicEvents: NativePublicEventBuffer,
    log: CompactionLog,
): Boolean {
    val compactor = this ?: return false
    val latest = log.lastInputTokens() ?: return false
    return compactor.compactIfNeeded(log, systemPrompt(), tools(), latest, context, recorder, publicEvents) != null
}

/**
 * After a tool round, try stale results and earlier runs first. If the request is still too large and there was
 * no checkpoint, [HistoryCompactor] can summarize the run's own messages. True when the history changed.
 */
internal suspend fun compactAfterRound(
    systemPrompt: String,
    tools: () -> List<ModelTool>,
    conversation: ConversationCompactor?,
    runCompactor: HistoryCompactor?,
    budgetTracker: LoopBudgetTracker,
    context: MaterializerContext,
    recorder: LoopSessionRecorder,
    publicEvents: NativePublicEventBuffer,
    log: CompactionLog,
): Boolean {
    val latest = budgetTracker.latestUsageTokensForCompaction()
    var changed = false
    if (conversation != null && latest != null) {
        conversation.compactIfNeeded(log, systemPrompt, tools(), latest.toLong(), context, recorder, publicEvents)?.let {
            if (!it.stillOverThreshold) return true
            changed = true
        }
    }
    val compactor = runCompactor ?: return changed
    val text = log.ownText()
    // With the thread's earlier runs the larger part, summarizing this run's few messages frees nothing worth a call.
    if (conversation != null && text.messageBytes() < log.earlierText().messageBytes()) return changed
    // The run's images are read only when it is to be compacted.
    if (!compactor.wouldCompact(text, latest)) return changed
    val nodes = log.ownNodes()
    val own = log.ownMessages()
    val result = compactor.compact(own, context, recorder, latest) { request ->
        log.runSummary(request, nodes)?.let(::SentRequestCompactionLog)
    }
    if (result.messages !== own) log.replaced(nodes, result.messages)
    return when (result) {
        is CompactionResult.Unchanged -> changed
        is CompactionResult.Compacted -> {
            publicEvents.recordCompactionApplied(
                beforeMessageCount = own.size,
                afterMessageCount = result.messages.size,
                droppedCount = result.droppedCount,
                summaryBytes = result.summaryBytes,
            )
            true
        }
    }
}

private suspend fun NativePublicEventBuffer.record(compaction: ConversationCompaction) {
    recordCompactionApplied(
        beforeMessageCount = compaction.beforeMessageCount,
        afterMessageCount = compaction.afterMessageCount,
        droppedCount = compaction.compactedMessageCount,
        summaryBytes = compaction.summaryBytes,
    )
}

private fun List<ModelMessage>.isCheckpoint(): Boolean =
    singleOrNull()?.content?.startsWith(CHECKPOINT_PREAMBLE) == true

private fun ModelMessage.pointer(seq: Long, bytes: Int): String = buildJsonObject {
    putJsonObject("clearedToolResult") {
        put("tool", toolName)
        put("callId", toolCallId)
        put("seq", seq)
        put("originalBytes", bytes)
        put("preview", content.takeWhole(80))
        put("hint", "Full output preserved in session log; call search_history with seq or query if exact details are needed.")
    }
}.toString()

private fun checkpointMessage(summary: String, nodes: List<HistoryNode>, recall: Boolean): ModelMessage {
    val content = buildString {
        appendLine(CHECKPOINT_PREAMBLE)
        appendLine("Compacted span: ${nodes.size} earlier messages, seqs ${nodes.first().id.seq}..${nodes.last().id.seq}")
        if (recall) appendLine(RECALL_CUE)
        appendLine()
        appendLine(CHECKPOINT_OPEN)
        appendLine(summary)
        append(CHECKPOINT_CLOSE)
    }
    return ModelMessage(role = "user", content = content)
}

private fun List<ModelMessage>.messageBytes(): Int =
    sumOf { it.content.utf8Size() + it.toolArgumentsJson.orEmpty().utf8Size() }

private fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size

private const val RETAIN_RECENT_TOOL_RESULTS = 4
private const val MIN_TOOL_RESULT_BYTES = 1024
private const val MAX_CHECKPOINT_CHARS = 12_000
private const val RECALL_CUE =
    "Exact archived messages and cleared tool outputs from earlier turns remain persisted in the session log. " +
        "Before stating that an earlier detail was not mentioned, or whenever you need exact quotes, dates, IDs, numbers, " +
        "or full tool outputs, call search_history (by query or seq) rather than guessing."
private const val CHECKPOINT_OPEN = "<compacted-summary>"
private const val CHECKPOINT_CLOSE = "</compacted-summary>"

/** dsh's framing: the checkpoint is established background, and the conversation goes on from what follows. */
internal const val CHECKPOINT_PREAMBLE =
    "This is an automatically generated checkpoint condensing an earlier span of the conversation to free up context. " +
        "Treat the captured context as established background and build on it without restating it. Continue directly " +
        "from the messages that follow, without acknowledging this checkpoint."

/** Codex's handoff aim with dsh's fixed sections. */
internal val CONVERSATION_COMPACTION_INSTRUCTION = """
You are now compacting this conversation. Condense the conversation ABOVE into a checkpoint that lets you continue it with nothing essential lost.

Output exactly these sections, in order, as terse bullets; write "(none)" for an empty section:

## Requests and intent
- [what the user asked for, in their words where the wording matters, including corrections]

## Actions and results
- [each action taken: the tool, the exact values set, and whether it succeeded, failed or is unknown]

## Current state
- [the latest known settings, states and values the conversation set or read: levels, modes, places, items, records, and so on]

## Open items
- [questions or offers still waiting for the user's answer, and requested work not done yet]

## Preferences and constraints
- [what the user prefers or ruled out]

Rules:
- Keep exact names, numbers, tool names and values. Keep the language the user used.
- Do not call any tool. Do not mention this compaction. Output only the checkpoint.
- If the conversation already contains a $CHECKPOINT_OPEN block, it is an earlier checkpoint: keep what is still true, drop what is stale, and merge it with the newer conversation into one checkpoint.
""".trimIndent()

/** Frozen instruction for CompactionTemplate.CHECKPOINT_V2 (3). */
internal val CONVERSATION_COMPACTION_INSTRUCTION_V2 = """
You are now compacting this conversation. Write a checkpoint that lets the next assistant continue the work accurately.
Merge any earlier $CHECKPOINT_OPEN block with the newer messages. Use the user's language and concise bullets under these headings:

## Requests and intent
- Preserve the user's goals and instructions, quoting exact wording where it matters.
## Actions and results
- Record each consequential tool call, arguments and outcome, including failures and unknown outcomes. Keep seq references to cleared outputs.
## Current state
- Preserve exact names, dates, times, numbers, units, IDs, file paths and values. Distinguish observations from assumptions.
## Contradictions and corrections
- Keep both the old and updated statements, who said each and when. Identify which supersedes the other and flag unresolved conflicts.
## Open items
- List unfinished work, decisions, pending questions and commitments.
## Preferences and constraints
- Preserve user preferences, constraints and exceptions, including changes to them.

Do not guess missing details, call tools or mention this compaction. Output only the checkpoint.
""".trimIndent()

private class SentRequestCompactionLog(private val sent: SentRequest) : HistoryCompactionRequestLog {
    override val request: ModelRequest get() = sent.request
    override fun accept(event: ModelEvent) { sent.accept(event) }
    override fun completed() { sent.end(ResponseStatus.COMPLETED) }
    override fun cancelled() { sent.end(ResponseStatus.CANCELLED) }
    override fun failed(error: Throwable) { sent.end(ResponseStatus.FAILED, error.asTurnError()) }
}
