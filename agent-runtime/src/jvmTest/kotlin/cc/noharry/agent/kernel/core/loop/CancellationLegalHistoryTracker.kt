package cc.noharry.agent.kernel.core.loop
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelMessage
import cc.noharry.agent.kernel.core.tools.cancelledToolResult

/**
 * How 0.5's loop closed the calls of a round cut while it streamed, kept as the reference `RoundSurface` is checked
 * against (`RoundSurfaceTest`): each call it saw, its reasoning given once a round unless signed, closed as
 * `TOOL_CALL_CANCELLED`, but those the round already answered.
 */
internal class CancellationLegalHistoryTracker {
    private val observedCalls = linkedMapOf<String, ObservedToolCall>()
    private var reasoningConsumed = false

    fun observe(
        event: ModelEvent.ToolCall,
        reasoningContent: String?,
        thinkingSignature: String?,
    ) {
        val key = event.historyKey()
        if (key in observedCalls) return
        observedCalls[key] = ObservedToolCall(
            event = event,
            reasoningContent = reasoningContent.forHistory(thinkingSignature),
            thinkingSignature = thinkingSignature,
        )
    }

    fun roundMessagesForCancellation(
        committedMessages: List<ModelMessage>,
        startedCallIds: Set<String> = emptySet(),
    ): List<ModelMessage> {
        val committedToolResultKeys = committedMessages
            .filter { it.role == TOOL_RESULT_ROLE && !it.toolCallId.isNullOrBlank() }
            .mapTo(linkedSetOf()) { it.toolCallId.orEmpty() }
        return observedCalls.values
            .filterNot { it.event.historyKey() in committedToolResultKeys }
            .flatMap { call ->
                val commitStatus = if (call.event.id in startedCallIds) "UNKNOWN" else null
                listOf(
                    call.event.toAssistantToolCallMessage(call.reasoningContent, call.thinkingSignature),
                    call.event.toToolResultMessage(cancelledToolResult(call.event.name, commitStatus)),
                )
            }
    }

    private fun String?.forHistory(thinkingSignature: String?): String? {
        val content = this?.takeIf { it.isNotBlank() } ?: return null
        if (!thinkingSignature.isNullOrBlank()) return content
        if (reasoningConsumed) return DEDUPED_REASONING_MARKER
        reasoningConsumed = true
        return content
    }
}

private data class ObservedToolCall(
    val event: ModelEvent.ToolCall,
    val reasoningContent: String?,
    val thinkingSignature: String?,
)

private fun ModelEvent.ToolCall.historyKey(): String =
    id.ifBlank { "$name:$argumentsJson" }

private const val TOOL_RESULT_ROLE = "tool"
