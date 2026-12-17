@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.runtime.turn

import cc.noharry.agent.ItemStatus
import cc.noharry.agent.MessagePhase
import cc.noharry.agent.Usage
import cc.noharry.agent.session.ItemId
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.runtime.session.RecordRedactor
import kotlin.time.Clock

/** Accumulated output of one model streaming attempt. */
internal data class StreamedRoundResult(
    val text: String,
    val reasoning: String?,
    val thinkingSignature: String?,
    val toolCalls: List<PendingToolCall>,
    val usage: Usage?,
    val completedCleanly: Boolean,
    val firstEventMillis: Long? = null,
)

/**
 * Translates raw [ModelEvent] deltas into strict `BC-1`-ordered provisional [TurnEvent]s
 * (`ItemStarted -> non-empty ItemDelta -> ItemCompleted`) with rolling-window split-secret redaction,
 * TTFT tracking, and explicit [invalidate] (`OutputInvalidated`) if a stream fails or truncates.
 */
internal class TurnStreamBridge(
    private val turnId: TurnId,
    private val attemptId: String,
    private val redactor: RecordRedactor,
    private val roundStartMillis: Long = 0L,
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val emitEvent: suspend (TurnEvent) -> Unit,
) {
    private val textItemId = ItemId("$attemptId.msg")
    private val reasoningItemId = ItemId("$attemptId.reason")
    private var textStarted = false
    private var reasoningStarted = false
    private val textBuf = StringBuilder()
    private val reasoningBuf = StringBuilder()
    private val textWindow = StreamingRedactionWindow(redactor)
    private val reasoningWindow = StreamingRedactionWindow(redactor)
    private var signature: String? = null
    private val toolCalls = mutableListOf<PendingToolCall>()
    private var usage: Usage? = null
    private var sawCompleted = false
    private var firstEventMillis: Long? = null
    private val provisionalIds = mutableListOf<ItemId>()

    suspend fun onModelEvent(event: ModelEvent) {
        when (event) {
            is ModelEvent.ThinkingDelta -> handleThinking(event)
            is ModelEvent.TextDelta -> handleText(event)
            is ModelEvent.ToolCall -> {
                markFirstEvent()
                toolCalls += PendingToolCall(
                    callId = event.id,
                    toolName = event.name,
                    argumentsJson = event.argumentsJson,
                    assistantText = textBuf.toString(),
                    reasoning = reasoningBuf.toString().takeIf(String::isNotBlank),
                    thinkingSignature = signature,
                )
            }
            is ModelEvent.UsageDelta -> handleUsage(event)
            is ModelEvent.Completed -> { sawCompleted = true }
            else -> Unit
        }
    }

    /**
     * Finalizes the stream attempt. When `ModelEvent.Completed` was NOT observed, provisional
     * `ItemCompleted` events are suppressed so the caller fails closed and calls [invalidate].
     */
    suspend fun finishSuccess(): StreamedRoundResult {
        if (sawCompleted) {
            flushReasoningWindow()
            flushTextWindow()
            if (reasoningStarted) {
                val redacted = redactor.redactHostView(reasoningBuf.toString())
                emitEvent(TurnEvent.ItemCompleted(SessionItem.Reasoning(reasoningItemId, turnId, redacted, ItemStatus.COMPLETED)))
            }
            if (textStarted) {
                val phase = if (toolCalls.isEmpty()) MessagePhase.FINAL else MessagePhase.COMMENTARY
                val redacted = redactor.redactHostView(textBuf.toString())
                emitEvent(TurnEvent.ItemCompleted(SessionItem.AgentMessage(textItemId, turnId, redacted, phase, ItemStatus.COMPLETED)))
            }
        }
        return StreamedRoundResult(
            text = textBuf.toString(),
            reasoning = reasoningBuf.toString().takeIf(String::isNotBlank),
            thinkingSignature = signature,
            toolCalls = toolCalls.toList(),
            usage = usage,
            completedCleanly = sawCompleted,
            firstEventMillis = firstEventMillis,
        )
    }

    suspend fun invalidate(reason: String) {
        if (provisionalIds.isEmpty()) return
        emitEvent(TurnEvent.OutputInvalidated(turnId, attemptId, provisionalIds.toList(), reason))
        provisionalIds.clear()
    }

    private suspend fun handleThinking(event: ModelEvent.ThinkingDelta) {
        event.signature?.takeIf(String::isNotBlank)?.let { signature = it }
        if (event.text.isEmpty()) return
        markFirstEvent()
        reasoningBuf.append(event.text)
        emitSafeReasoning(reasoningWindow.append(event.text))
    }

    private suspend fun handleText(event: ModelEvent.TextDelta) {
        if (event.text.isEmpty()) return
        markFirstEvent()
        textBuf.append(event.text)
        emitSafeText(textWindow.append(event.text))
    }

    private suspend fun flushReasoningWindow() {
        emitSafeReasoning(reasoningWindow.flush())
    }

    private suspend fun flushTextWindow() {
        emitSafeText(textWindow.flush())
    }

    private suspend fun emitSafeReasoning(safeDelta: String) {
        if (safeDelta.isEmpty()) return
        if (!reasoningStarted) {
            reasoningStarted = true
            provisionalIds += reasoningItemId
            emitEvent(TurnEvent.ItemStarted(SessionItem.Reasoning(reasoningItemId, turnId, "", ItemStatus.IN_PROGRESS)))
        }
        emitEvent(TurnEvent.ItemDelta(reasoningItemId, safeDelta, attemptId))
    }

    private suspend fun emitSafeText(safeDelta: String) {
        if (safeDelta.isEmpty()) return
        if (!textStarted) {
            textStarted = true
            provisionalIds += textItemId
            emitEvent(TurnEvent.ItemStarted(SessionItem.AgentMessage(textItemId, turnId, "", MessagePhase.COMMENTARY, ItemStatus.IN_PROGRESS)))
        }
        emitEvent(TurnEvent.ItemDelta(textItemId, safeDelta, attemptId))
    }

    private suspend fun handleUsage(event: ModelEvent.UsageDelta) {
        val delta = Usage(event.inputTokens, event.outputTokens, event.reasoningTokens, event.cacheReadTokens, event.cacheWriteTokens)
        usage = (usage ?: Usage()).plusUsage(delta)
        emitEvent(TurnEvent.UsageUpdated(turnId, requireNotNull(usage)))
    }

    private fun markFirstEvent() {
        if (firstEventMillis == null && roundStartMillis > 0L) {
            firstEventMillis = (nowMillis() - roundStartMillis).coerceAtLeast(0L)
        }
    }
}

/**
 * Rolling overlap window (`maxSecretLen - 1`) redactor for streaming deltas.
 *
 * Redacts the buffered tail BEFORE slicing off the guaranteed-safe prefix so neither registered secrets
 * nor credential container tokens (`Bearer ...`, `password=...`, `Set-Cookie: ...`) can leak when split
 * across arbitrary chunk boundaries.
 */
internal class StreamingRedactionWindow(private val redactor: RecordRedactor) {
    private val pending = StringBuilder()

    fun append(chunk: String): String {
        if (chunk.isEmpty()) return ""
        pending.append(chunk)
        val raw = pending.toString()
        val tailHold = trailingCredentialHold(raw)
        val stableEnd = (raw.length - tailHold).coerceAtLeast(0)
        val processed = if (tailHold > 0) {
            redactor.redactHostView(raw.substring(0, stableEnd)) + raw.substring(stableEnd)
        } else {
            redactor.redactHostView(raw)
        }
        val hold = maxOf(redactor.streamingHoldWindow(), tailHold)
        if (processed.length <= hold) {
            pending.clear()
            pending.append(processed)
            return ""
        }
        val emitEnd = processed.length - hold
        val safePrefix = processed.substring(0, emitEnd)
        val tail = processed.substring(emitEnd)
        pending.clear()
        pending.append(tail)
        return safePrefix
    }

    fun flush(): String {
        if (pending.isEmpty()) return ""
        val out = redactor.redactHostView(pending.toString())
        pending.clear()
        return out
    }

    private fun trailingCredentialHold(text: String): Int {
        val tail = if (text.length > MAX_PATTERN_LOOKBACK) text.substring(text.length - MAX_PATTERN_LOOKBACK) else text
        val activeMatch = TRAILING_CRED_START.find(tail)
        if (activeMatch != null) return tail.length - activeMatch.range.first
        val lowerTail = tail.lowercase()
        var prefixHold = 0
        for (kw in CRED_PREFIX_KEYWORDS) {
            val maxCheck = minOf(kw.length, lowerTail.length)
            for (len in maxCheck downTo 1) {
                val start = lowerTail.length - len
                val atBoundary = start == 0 || !isWordChar(lowerTail[start - 1])
                if (atBoundary && lowerTail.endsWith(kw.substring(0, len)) && len > prefixHold) {
                    prefixHold = len
                    break
                }
            }
        }
        return prefixHold
    }

    private fun isWordChar(c: Char): Boolean = c in 'a'..'z' || c in '0'..'9' || c == '_'

    companion object {
        private const val MAX_PATTERN_LOOKBACK = 4096
        private val TRAILING_CRED_START = Regex(
            """(?i)(?:\bBearer\s+[A-Za-z0-9._~+/=-]*|\bSet-Cookie\s*:\s*[^\r\n;]*|\b(?:password|passwd|api_key|apikey|token|secret|authorization)\s*[:=]\s*["']?[^\s,"';\r\n]*)$""",
        )
        private val CRED_PREFIX_KEYWORDS = listOf(
            "bearer ", "set-cookie:", "password=", "password:", "passwd=", "api_key=", "apikey=",
            "token=", "secret=", "authorization:", "authorization=",
        )
    }
}
