@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.trace

import cc.noharry.agent.kernel.core.KernelLoopNoticeKind
import cc.noharry.agent.kernel.core.KernelTraceRedactor
import cc.noharry.agent.spi.AgentEvent
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.spi.reliability.OpenConfusion
import cc.noharry.agent.spi.reliability.RuntimeBlocker
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.spi.reliability.RuntimeEvidence
import cc.noharry.agent.spi.reliability.RuntimeHandoff
import cc.noharry.agent.spi.reliability.RuntimeResult
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import cc.noharry.agent.spi.reliability.RuntimeWorkpad
import cc.noharry.agent.kernel.core.loop.LoopBudgetWarning
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

internal class NativePublicEventBuffer(
    private val runId: String,
    private val redactor: KernelTraceRedactor,
    private val emitEvent: suspend (AgentEvent) -> Unit = {},
    /** Hears each notice the run emits (budget, compaction, empty completion), as the run's log records it (`loop.notice`). */
    private val onNotice: (KernelLoopNoticeKind, JsonObject) -> Unit = { _, _ -> },
    /** Hears what a call reached on the network (its id, domain, decision, status, truncation), which its `tool.result` records. */
    private val onNetwork: (String, String, String, Int?, Boolean) -> Unit = { _, _, _, _, _ -> },
) {
    private val events = mutableListOf<AgentEvent>()

    suspend fun recordThinking(text: String) {
        add(
            AgentEvent.ThinkingDelta(
                runId = runId,
                text = redactor.redact(text),
            ),
        )
    }

    /** What the agent says to the user (its answer, its question) goes out as written; a host filters it if it wants. */
    suspend fun recordText(text: String) {
        add(
            AgentEvent.TextDelta(
                runId = runId,
                text = text,
            ),
        )
    }

    suspend fun recordUsage(delta: cc.noharry.agent.spi.model.ModelEvent.UsageDelta) {
        add(
            AgentEvent.TokenUsageDelta(
                runId = runId,
                inputTokens = delta.inputTokens,
                outputTokens = delta.outputTokens,
                reasoningTokens = delta.reasoningTokens,
                cacheReadTokens = delta.cacheReadTokens,
                cacheWriteTokens = delta.cacheWriteTokens,
            ),
        )
    }

    suspend fun recordRetryAttempted(
        attempt: Int,
        delayMillis: Long,
        modelRef: ModelRef?,
        fallbackModelRef: ModelRef?,
    ) {
        add(
            AgentEvent.RetryAttempted(
                runId = runId,
                attempt = attempt,
                delayMillis = delayMillis,
                modelRef = modelRef,
                fallbackModelRef = fallbackModelRef,
            ),
        )
    }

    suspend fun recordBudgetWarning(warning: LoopBudgetWarning) {
        onNotice(
            KernelLoopNoticeKind.BUDGET_LOW,
            buildJsonObject {
                put("roundsRemaining", warning.roundsRemaining)
                put("toolCallsRemaining", warning.toolCallsRemaining)
            },
        )
        add(
            AgentEvent.BudgetWarning(
                runId = runId,
                roundsRemaining = warning.roundsRemaining,
                toolCallsRemaining = warning.toolCallsRemaining,
            ),
        )
    }

    suspend fun recordSearchActivity(activity: cc.noharry.agent.spi.model.ModelEvent.SearchActivity) {
        add(
            AgentEvent.SearchActivity(
                runId = runId,
                provider = activity.provider,
                queryPreview = redactor.redact(activity.queryPreview).steeringPreview(),
                resultCount = activity.resultCount,
            ),
        )
    }

    suspend fun recordCompactionApplied(
        beforeMessageCount: Int,
        afterMessageCount: Int,
        droppedCount: Int,
        summaryBytes: Int,
    ) {
        onNotice(
            KernelLoopNoticeKind.COMPACTION,
            buildJsonObject {
                put("beforeMessageCount", beforeMessageCount)
                put("afterMessageCount", afterMessageCount)
                put("droppedCount", droppedCount)
                put("summaryBytes", summaryBytes)
            },
        )
        add(
            AgentEvent.CompactionApplied(
                runId = runId,
                beforeMessageCount = beforeMessageCount,
                afterMessageCount = afterMessageCount,
                droppedCount = droppedCount,
                summaryBytes = summaryBytes,
            ),
        )
    }

    suspend fun recordEmptyCompletionObserved(
        modelRound: Int,
        kind: String,
        continued: Boolean,
        continueCount: Int,
        textChars: Int,
        thinkingChars: Int,
        hadStateAdvancingWork: Boolean,
        successfulBackendToolCount: Int,
    ) {
        onNotice(
            KernelLoopNoticeKind.EMPTY_COMPLETION,
            buildJsonObject {
                put("modelRound", modelRound)
                put("kind", kind)
                put("continued", continued)
                put("continueCount", continueCount)
                put("textChars", textChars)
                put("thinkingChars", thinkingChars)
            },
        )
        add(
            AgentEvent.EmptyCompletionObserved(
                runId = runId,
                modelRound = modelRound,
                kind = kind,
                continued = continued,
                continueCount = continueCount,
                textChars = textChars,
                thinkingChars = thinkingChars,
                hadStateAdvancingWork = hadStateAdvancingWork,
                successfulBackendToolCount = successfulBackendToolCount,
            ),
        )
    }

    suspend fun recordSteeringAccepted(requestId: String, text: String) {
        add(
            AgentEvent.SteeringAccepted(
                runId = runId,
                requestId = requestId,
                textPreview = redactor.redact(text).steeringPreview(),
            ),
        )
    }

    /** A question card is the agent's words to the user, so its text and options go out as written. */
    suspend fun recordInteraction(fact: cc.noharry.agent.kernel.core.loop.InteractionFact) {
        add(AgentEvent.UserInteraction(runId, fact))
    }

    suspend fun recordStarted(toolCallId: String, toolName: String, argumentsJson: String) {
        add(AgentEvent.NativeToolCallStarted(
            runId = runId,
            toolName = toolName,
            arguments = argumentsJson,
            toolCallId = toolCallId,
        ))
    }

    suspend fun recordFinished(toolCallId: String, toolName: String, resultJson: String) {
        add(AgentEvent.NativeToolCallFinished(
            runId = runId,
            toolName = toolName,
            result = resultJson,
            toolCallId = toolCallId,
        ))
        workspaceFileChangedEvent(toolCallId, toolName, resultJson)?.let { add(it) }
    }

    suspend fun recordNetworkActivity(
        toolCallId: String,
        toolName: String,
        domain: String,
        decision: String,
        statusCode: Int? = null,
        truncated: Boolean = false,
    ) {
        onNetwork(toolCallId, domain, decision, statusCode, truncated)
        add(
            AgentEvent.NetworkToolActivity(
                runId = runId,
                toolName = toolName,
                decision = decision,
                toolCallId = toolCallId,
                domain = redactor.redact(domain),
                statusCode = statusCode,
                truncated = truncated,
            ),
        )
    }

    suspend fun recordExecOutput(text: String) {
        val redacted = redactor.redact(text).take(MAX_EXEC_OUTPUT_DELTA_CHARS)
        if (redacted.isNotBlank()) {
            add(AgentEvent.ExecOutputDelta(runId = runId, text = redacted))
        }
    }

    fun snapshot(): List<AgentEvent> = events.toList()

    /**
     * Runs a tool body in [context], forwarding its public events to this collector's context. The body's tool-call
     * element must reach host facts, while a Flow collector cannot emit with that extra element. Each forwarded event
     * waits for its emission, preserving order, backpressure and cancellation, including nested exec bridge calls.
     */
    suspend fun <T> inToolContext(context: CoroutineContext, body: suspend () -> T): T = coroutineScope {
        val channel = Channel<ForwardedEvent>(Channel.RENDEZVOUS)
        val forwarding = ForwardingEvents(this@NativePublicEventBuffer) { event ->
            val forwarded = ForwardedEvent(event)
            channel.send(forwarded)
            forwarded.delivered.await()
        }
        val result = async(context + forwarding) {
            try { body() } finally { channel.close() }
        }
        for (forwarded in channel) {
            add(forwarded.event)
            forwarded.delivered.complete(Unit)
        }
        result.await()
    }

    private suspend fun add(event: AgentEvent) {
        currentCoroutineContext()[ForwardingEvents]?.takeIf { it.owner === this }?.let { it.emit(event); return }
        events += event
        emitEvent(event)
    }

    private fun workspaceFileChangedEvent(
        toolCallId: String,
        toolName: String,
        resultJson: String,
    ): AgentEvent.WorkspaceFileChanged? {
        if (toolName != WRITE_FILE_TOOL_NAME && toolName != EDIT_FILE_TOOL_NAME) return null
        val root = parseJsonObject(resultJson) ?: return null
        if (root.string("ok") != "true") return null
        val path = root.string("path") ?: return null
        return AgentEvent.WorkspaceFileChanged(
            runId = runId,
            path = redactor.redact(path),
            toolName = toolName,
            toolCallId = toolCallId,
            bytes = root.string("bytes")?.toLongOrNull() ?: 0L,
            replacements = root.string("replacements")?.toIntOrNull(),
            addedLines = root.string("added_lines")?.toIntOrNull() ?: 0,
            removedLines = root.string("removed_lines")?.toIntOrNull() ?: 0,
            diffTimedOut = root.string("diff_timed_out")?.toBooleanStrictOrNull() ?: false,
        )
    }
}

private class ForwardedEvent(val event: AgentEvent) {
    val delivered = CompletableDeferred<Unit>()
}

private class ForwardingEvents(val owner: NativePublicEventBuffer, val emit: suspend (AgentEvent) -> Unit) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ForwardingEvents>
}

/**
 * A completed run's response is the agent's answer to the user and goes out as written; any other run's response is
 * the runtime's own report (a failure, a block), which [redactor] filters.
 */
internal fun RuntimeResult.redactedForPublic(redactor: KernelTraceRedactor): RuntimeResult =
    if (status == RuntimeRunStatus.COMPLETED) this else copy(response = redactor.redact(response))

internal fun RuntimeHandoff.redactedForPublic(redactor: KernelTraceRedactor): RuntimeHandoff =
    copy(
        summary = redactor.redact(summary),
        done = done.map(redactor::redact),
        nextActions = nextActions.map(redactor::redact),
        task = task?.let(redactor::redact),
        decisions = decisions.map(redactor::redact),
        triedAndAbandoned = triedAndAbandoned.map(redactor::redact),
        doNotRepeat = doNotRepeat.map(redactor::redact),
    )

/** The open question is the agent's question to the user and goes out as written. */
@Suppress("UNUSED_PARAMETER")
internal fun OpenConfusion.redactedForPublic(redactor: KernelTraceRedactor): OpenConfusion = this

/** A run waiting for the user carries the agent's question as its message, which goes out as written. */
internal fun RuntimeBlocker.redactedForPublic(redactor: KernelTraceRedactor): RuntimeBlocker =
    copy(
        message = if (code == RuntimeErrorCode.WAITING_USER_INPUT.wireCode) message else redactor.redact(message),
        handoff = handoff?.redactedForPublic(redactor),
    )

internal fun RuntimeWorkpad.redactedForPublic(redactor: KernelTraceRedactor): RuntimeWorkpad =
    copy(
        readPaths = readPaths.map(redactor::redact),
        writeArtifacts = writeArtifacts.map(redactor::redact),
        toolRegistryWarnings = toolRegistryWarnings.map(redactor::redact),
        toolRegistryFailures = toolRegistryFailures.map(redactor::redact),
        planSummaries = planSummaries.map(redactor::redact),
        blockers = blockers.map { it.redactedForPublic(redactor) },
        completionBar = completionBar.map { item -> item.copy(label = redactor.redact(item.label)) },
    )

internal fun RuntimeEvidence.redactedForPublic(redactor: KernelTraceRedactor): RuntimeEvidence =
    copy(summary = redactor.redact(summary))

private fun redactedPublicJson(value: String, redactor: KernelTraceRedactor): String =
    if (redactor.redact(value) == value) REDACTED_PUBLIC_JSON else REDACTED_SENSITIVE_PUBLIC_JSON

private fun parseJsonObject(value: String): JsonObject? =
    try {
        Json.parseToJsonElement(value) as? JsonObject
    } catch (_: RuntimeException) {
        null
    }

private fun JsonObject.string(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull

private fun String.steeringPreview(): String =
    replace(Regex("\\s+"), " ").trim().take(MAX_STEERING_PREVIEW_CHARS)

private const val MAX_STEERING_PREVIEW_CHARS = 120
private const val MAX_EXEC_OUTPUT_DELTA_CHARS = 2_000
private const val WRITE_FILE_TOOL_NAME = "write_file"
private const val EDIT_FILE_TOOL_NAME = "edit_file"
private const val REDACTED_PUBLIC_JSON = """{"redacted":true}"""
private const val REDACTED_SENSITIVE_PUBLIC_JSON = """{"redacted":true,"sensitive":true}"""
