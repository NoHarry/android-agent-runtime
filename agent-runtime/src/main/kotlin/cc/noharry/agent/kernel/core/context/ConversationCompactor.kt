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
import cc.noharry.agent.runtime.log.CompactionLog
import cc.noharry.agent.runtime.log.LogFailedException
import cc.noharry.agent.runtime.log.ModelCalls
import cc.noharry.agent.runtime.log.SentRequest
import cc.noharry.agent.runtime.log.asTurnError
import cc.noharry.agent.runtime.log.takeWhole
import cc.noharry.agent.runtime.log.records.ResponseStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect

/**
 * Thread-level compaction, after Codex and DeepSeek Harness (dsh). When the latest request comes near the context
 * window, the thread's oldest runs become one checkpoint message and the newest runs stay as they were.
 *
 * The summary request repeats the system prompt, the tool list and those oldest runs exactly as the last request sent
 * them, then adds one instruction (dsh), so all but the instruction is read from the provider's cache. Runs are kept
 * whole, so a tool call is never separated from its result. An earlier checkpoint in the span is merged, not copied.
 * Nothing changes when the summary fails, is empty or is not smaller than what it replaces. The run's own messages
 * are left to [HistoryCompactor].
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

    /**
     * Compacts the thread's earlier runs, as its history holds them ([log]), when [latestInputTokens] reach the
     * threshold and the run has not compacted them yet: the oldest become one checkpoint (one `history.edit`).
     */
    suspend fun compactIfNeeded(
        log: CompactionLog,
        systemPrompt: String,
        tools: List<ModelTool>,
        latestInputTokens: Long?,
        context: MaterializerContext,
        recorder: LoopSessionRecorder,
    ): ConversationCompaction? {
        val client = modelClient ?: return null
        if (latestInputTokens == null || latestInputTokens < thresholdTokens || log.checkpointed()) return null
        val runs = log.earlierRuns()
        val own = log.ownText()
        // Providers report tokens per request, not per message: estimate from the latest request's bytes.
        val requestBytes = systemPrompt.utf8Size() + tools.sumOf { it.name.utf8Size() + it.schemaJson.utf8Size() } +
            (runs.flatMap { it.messages } + own).messageBytes()
        val tokensPerByte = latestInputTokens.toDouble() / requestBytes.coerceAtLeast(1)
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
        val checkpoint = checkpointMessage(summary)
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
            messages = span + ModelMessage(role = "user", content = CONVERSATION_COMPACTION_INSTRUCTION),
            tools = tools,
            system = systemPrompt,
            modelRef = context.modelRef,
            promptCacheKey = modelPromptCacheKey(context.sessionId),
        )
        val startedAt = nowEpochMillis()
        recorder.recordModelRequest(context, request)
        val probe = ModelCallProbe(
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
}

internal data class ConversationCompaction(
    val beforeMessageCount: Int,
    val afterMessageCount: Int,
    val compactedMessageCount: Int,
    val summaryBytes: Int,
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
    val compaction = compactor.compactIfNeeded(log, systemPrompt(), tools(), latest, context, recorder) ?: return false
    publicEvents.record(compaction)
    return true
}

/**
 * After a tool round: the thread's oldest runs first, which keeps this run's own work intact; only when that frees
 * nothing does [HistoryCompactor] compact the run's own messages. True when the history changed.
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
    if (conversation != null && latest != null) {
        conversation.compactIfNeeded(log, systemPrompt, tools(), latest.toLong(), context, recorder)?.let {
            publicEvents.record(it)
            return true
        }
    }
    val compactor = runCompactor ?: return false
    val text = log.ownText()
    // With the thread's earlier runs the larger part, summarizing this run's few messages frees nothing worth a call.
    if (conversation != null && text.messageBytes() < log.earlierText().messageBytes()) return false
    // The run's images are read only when it is to be compacted.
    if (!compactor.wouldCompact(text, latest)) return false
    val nodes = log.ownNodes()
    val own = log.ownMessages()
    val result = compactor.compact(own, context, recorder, latest) { request -> log.runSummary(request, nodes) }
    if (result.messages !== own) log.replaced(nodes, result.messages)
    return when (result) {
        is CompactionResult.Unchanged -> false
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

private fun checkpointMessage(summary: String): ModelMessage =
    ModelMessage(role = "user", content = "$CHECKPOINT_PREAMBLE\n\n$CHECKPOINT_OPEN\n$summary\n$CHECKPOINT_CLOSE")

private fun List<ModelMessage>.messageBytes(): Int =
    sumOf { it.content.utf8Size() + it.toolArgumentsJson.orEmpty().utf8Size() }

private fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size

private const val MAX_CHECKPOINT_CHARS = 8_000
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
