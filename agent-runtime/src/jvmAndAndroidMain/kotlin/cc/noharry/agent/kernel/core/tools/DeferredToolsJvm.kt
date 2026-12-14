package cc.noharry.agent.kernel.core.tools

import cc.noharry.agent.kernel.core.loop.RoundOutcome
import cc.noharry.agent.spi.model.ModelEvent

internal fun RoundOutcome.withWireCalls(wireCalls: Map<String, ModelEvent.ToolCall>): RoundOutcome = when (this) {
    is RoundOutcome.Finished -> copy(messages = messages.withWireCalls(wireCalls))
    is RoundOutcome.NeedsUserInput -> copy(messages = messages.withWireCalls(wireCalls))
    is RoundOutcome.ToolResults -> copy(messages = messages.withWireCalls(wireCalls))
    // The paused call is not a message yet: it keeps the written form for the messages made of it later.
    is RoundOutcome.RequiresConfirmation -> copy(
        messages = messages.withWireCalls(wireCalls),
        pendingToolUse = pendingToolUse?.let { pending -> wireCalls[pending.toolCallId]?.let { pending.copy(written = it) } ?: pending },
    )
    is RoundOutcome.Failed -> copy(messages = messages.withWireCalls(wireCalls))
}
