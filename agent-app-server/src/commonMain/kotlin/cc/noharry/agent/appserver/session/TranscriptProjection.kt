@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.session

import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.SessionToolCall
import cc.noharry.agent.appserver.protocol.SessionTurn
import cc.noharry.agent.appserver.protocol.TokenUsageState
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.runtime.asksPerson
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** P11 composes the SDK's P4 with app facts, import rows and record-derived turn/row metadata. */
internal object TranscriptProjection : LogProjection<TranscriptState> {
    override val id = "app-transcript"
    override val version = 1
    override fun initial() = TranscriptState()

    override fun apply(previous: TranscriptState, event: SessionEvent): TranscriptState {
        val state = previous.copy(recordTimes = previous.recordTimes + (event.seq to event.recordedAtEpochMillis))
        return when (val p = event.payload) {
            is SessionEventPayload.ThreadCreated -> state.copy(threadId = event.threadId)
            is SessionEventPayload.RunStarted -> state.started(event, p)
            is SessionEventPayload.UserMessage -> state.user(event, p)
            is SessionEventPayload.RunFinished -> state.finished(event, p)
            is SessionEventPayload.ToolStarted -> state.toolStarted(event, p)
            is SessionEventPayload.ToolCall -> state.copy(
                callItems = state.callItems + (p.callId to "${p.request}.${p.index + 1}"),
                callArguments = state.callArguments + (p.callId to p.arguments),
            )
            is SessionEventPayload.ToolResult -> state.toolResult(event, p)
            is SessionEventPayload.ApprovalAsked -> state.copy(
                approvals = state.approvals + (event.seq.toString() to ApprovalTiming(event.recordedAtEpochMillis, policy = p.policy)),
            )
            is SessionEventPayload.ApprovalDecided -> state.approvalDecided(event, p)
            is SessionEventPayload.ModelRequest -> state.copy(recordTimes = state.recordTimes + (event.seq to event.recordedAtEpochMillis))
            is SessionEventPayload.Fact -> state.fact(event, p)
            is SessionEventPayload.SubagentSpawned -> state.runtimeRow(event, "Subagent ${p.label}: started", p.task)
            is SessionEventPayload.SubagentSettled -> state.runtimeRow(event, "Subagent ${p.child}: ${p.state.lowercase()}", p.result ?: p.error.orEmpty())
            is SessionEventPayload.SubagentDelivered -> state.runtimeRow(event, "Subagent report delivered", p.children.joinToString(", "))
            else -> state
        }
    }
}

/** Immutable states may be held by readers while another runtime appends to the shared log. */
internal data class TranscriptState(
    val threadId: String = "",
    val turns: List<SessionTurn> = emptyList(),
    val tags: Map<String, String> = emptyMap(),
    val starts: Map<String, Long> = emptyMap(),
    val recordTimes: Map<Long, Long> = emptyMap(),
    val tools: Map<String, ToolTiming> = emptyMap(),
    val callItems: Map<String, String> = emptyMap(),
    val callArguments: Map<String, String> = emptyMap(),
    val approvals: Map<String, ApprovalTiming> = emptyMap(),
    val extraRows: List<ConversationItem> = emptyList(),
    val facts: List<SessionEvent> = emptyList(),
    val factSeqs: Map<String, List<Long>> = emptyMap(),
    val unscopedSeqs: List<Long> = emptyList(),
    val metadataFrom: Long = 0,
) {
    val previous: SessionTurn? get() = turns.lastOrNull()
    fun turn(id: String): SessionTurn? = turns.lastOrNull { it.turnId == id }
    fun replace(turn: SessionTurn): TranscriptState = copy(turns = turns.filterNot { it.turnId == turn.turnId } + turn)
}

internal data class ToolTiming(val at: Long, val end: Long? = null)
internal data class ApprovalTiming(val at: Long, val end: Long? = null, val policy: String)

private fun TranscriptState.started(event: SessionEvent, p: SessionEventPayload.RunStarted): TranscriptState {
    val id = event.turnId ?: return this
    val previous = turn(id)
    val turn = previous?.copy(runId = event.spanId ?: id, finalStatus = "RUNNING") ?: SessionTurn(
        id, id, event.spanId ?: id, event.threadId, p.scene.orEmpty(), "", event.recordedAtEpochMillis,
        event.recordedAtEpochMillis, "RUNNING", "", emptyList(),
    )
    val updated = replace(turn).copy(
        threadId = event.threadId,
        tags = tags + (id to p.tag.orEmpty()),
        starts = starts + (id to (starts[id] ?: event.seq)),
        recordTimes = recordTimes + (event.seq to event.recordedAtEpochMillis),
    )
    return updated.trimMetadata()
}

private fun TranscriptState.user(event: SessionEvent, p: SessionEventPayload.UserMessage): TranscriptState {
    val previous = event.turnId?.let(::turn) ?: return this
    return replace(previous.copy(userText = p.shown ?: p.text))
        .copy(recordTimes = recordTimes + (event.seq to event.recordedAtEpochMillis))
}

private fun TranscriptState.finished(event: SessionEvent, p: SessionEventPayload.RunFinished): TranscriptState {
    val previous = event.turnId?.let(::turn) ?: return this
    val asks = p.status == "COMPLETED" && p.completion?.outcome in setOf("PARTIAL", "BLOCKED") &&
        p.finalResponse.asksPerson()
    val turn = previous.copy(
        completedAtEpochMillis = event.recordedAtEpochMillis,
        finalStatus = if (asks) "WAITING_USER_INPUT" else p.status.hostStatus(),
        finalResponse = p.finalResponse,
        completionOutcome = p.completion?.outcome ?: "UNKNOWN",
        usage = p.usage.hostUsage(),
    )
    val errors = listOfNotNull(event.failedTurnRow())
    val issues = turn.tools.any { it.status != "OK" }
    val result = if (!issues) emptyList() else listOf(
        ConversationItem.RuntimePhaseItem(
            transcriptId(event.seq, 4002),
            "Runtime result ${turn.finalStatus}",
            turn.finalResponse,
            markdown = true,
            turnId = event.turnId,
            at = event.recordedAtEpochMillis,
        ),
    )
    return replace(turn).copy(
        extraRows = extraRows + errors + result,
        recordTimes = recordTimes + (event.seq to event.recordedAtEpochMillis),
    )
}

/** The live transcript and its rebuilt page use the same identity, time and text from run.finished. */
internal fun SessionEvent.failedTurnRow(): ConversationItem.MessageItem? {
    val error = (payload as? SessionEventPayload.RunFinished)?.error ?: return null
    return ConversationItem.MessageItem(
        transcriptId(seq, 4003),
        TranscriptRole.ERROR,
        turnErrorText(error.code, error.message),
        turnId = turnId,
        at = recordedAtEpochMillis,
    )
}

internal fun turnErrorText(code: String, message: String): String =
    "${if (code == "RUNTIME_ERROR") "Runtime" else code}: $message"

private fun TranscriptState.toolStarted(event: SessionEvent, p: SessionEventPayload.ToolStarted): TranscriptState {
    val previous = event.turnId?.let(::turn) ?: return this
    val old = previous.tools.firstOrNull { it.toolCallId == p.callId }
    val limit = if (p.name == "prefetch_tools") MAX_PREFETCH_PREVIEW_CHARS else 65536
    val call = old ?: SessionToolCall(
        previous.tools.size + 1,
        p.name,
        (p.arguments ?: callArguments[p.callId]).orEmpty().takeWhole(limit),
        "",
        "UNKNOWN",
        p.callId,
    )
    val sdkId = callItems[p.callId] ?: event.seq.toString()
    return replace(previous.copy(tools = previous.tools.filterNot { it.toolCallId == p.callId } + call))
        .copy(
            tools = tools + (sdkId to ToolTiming(event.recordedAtEpochMillis)),
            callItems = callItems + (p.callId to sdkId),
            callArguments = callArguments - p.callId,
        )
}

private fun TranscriptState.toolResult(event: SessionEvent, p: SessionEventPayload.ToolResult): TranscriptState {
    val previous = event.turnId?.let(::turn) ?: return this
    val old = previous.tools.firstOrNull { it.toolCallId == p.callId }
        ?: SessionToolCall(previous.tools.size + 1, p.name, "", "", "UNKNOWN", p.callId)
    val rejected = runCatching { Json.parseToJsonElement(p.content) as? JsonObject }
        .getOrNull()?.get("ok")?.toString() == "false"
    val updated = old.copy(resultPreview = p.content.takeWhole(65536), status = if (p.ok && !rejected) "OK" else "FAILED")
    val sdkId = callItems[p.callId] ?: event.seq.toString()
    return replace(
        previous.copy(
            tools = previous.tools.map { if (it.toolCallId == p.callId) updated else it }
                .let { if (old in previous.tools) it else it + updated },
        ),
    ).copy(
        tools = tools + (sdkId to (tools[sdkId] ?: ToolTiming(event.recordedAtEpochMillis)).copy(end = event.recordedAtEpochMillis)),
    )
}

private fun TranscriptState.approvalDecided(event: SessionEvent, p: SessionEventPayload.ApprovalDecided): TranscriptState {
    val id = p.asked?.toString() ?: return this
    val old = approvals[id] ?: return this
    return copy(approvals = approvals + (id to old.copy(end = event.recordedAtEpochMillis)))
        .note(event, "Confirmation ${p.state.lowercase()}.")
}

private fun TranscriptState.note(event: SessionEvent, text: String): TranscriptState {
    val turn = event.turnId ?: previous?.turnId
    return copy(
        extraRows = (
            extraRows + ConversationItem.MessageItem(
                transcriptId(event.seq),
                TranscriptRole.STATUS,
                text,
                turnId = turn,
                at = event.recordedAtEpochMillis,
            )
            ).takeLast(300),
        unscopedSeqs = if (turn == null) unscopedSeqs + event.seq else unscopedSeqs,
    )
}

private fun TranscriptState.runtimeRow(event: SessionEvent, title: String, body: String): TranscriptState {
    val turn = event.turnId ?: previous?.turnId
    return copy(
        extraRows = (
            extraRows + ConversationItem.RuntimePhaseItem(
                transcriptId(event.seq),
                title,
                body.trimForDisplay(),
                turnId = turn,
                at = event.recordedAtEpochMillis,
            )
            ).takeLast(300),
        unscopedSeqs = if (turn == null) unscopedSeqs + event.seq else unscopedSeqs,
    )
}

internal fun String.hostStatus(): String = when (this) {
    "WAITING_FOR_ANSWER" -> "WAITING_USER_INPUT"
    "INTERRUPTED" -> "CANCELLED"
    else -> this
}

private fun SessionEventPayload.Tokens.hostUsage(): TokenUsageState {
    val cappedInput = input.cap()
    val cappedOutput = output.cap()
    val cappedReasoning = reasoning.cap()
    val cappedCacheRead = cacheRead.cap()
    val cappedCacheWrite = cacheWrite.cap().coerceAtMost(Int.MAX_VALUE - cappedCacheRead)
    return TokenUsageState(
        requestCount = 0,
        inputTokens = cappedInput,
        outputTokens = cappedOutput,
        reasoningTokens = cappedReasoning,
        totalTokens = (cappedInput.toLong() + cappedOutput.toLong() + cappedReasoning.toLong()).cap(),
        cachedInputTokens = cappedCacheRead,
        cacheWriteTokens = cappedCacheWrite,
    )
}

private fun Long.cap() = coerceIn(0, Int.MAX_VALUE.toLong()).toInt()

/** Only summaries/indexes grow with history; row metadata is retained for the newest 50 turns. */
private fun TranscriptState.trimMetadata(): TranscriptState {
    val from = turns.takeLast(50).minOfOrNull { starts[it.turnId] ?: Long.MAX_VALUE } ?: 0
    fun recent(id: String) = (id.substringBefore('.').toLongOrNull() ?: Long.MAX_VALUE) >= from
    return copy(
        metadataFrom = from,
        recordTimes = recordTimes.filterKeys { it >= from },
        tools = tools.filterKeys(::recent),
        approvals = approvals.filterKeys(::recent),
        callItems = callItems.filterValues(::recent),
        callArguments = callArguments.filterKeys { callItems[it]?.let(::recent) == true },
        extraRows = extraRows.takeLast(300),
        facts = facts.takeLast(300),
    )
}

private const val MAX_PREFETCH_PREVIEW_CHARS = 1024
