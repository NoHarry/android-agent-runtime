@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent

import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi

/**
 * A turn starts with [TurnStarted] and ends with exactly one [TurnCompleted] or [TurnFailed].
 * Each item starts once, has zero or more deltas/updates, and completes once with its complete contents.
 * All started items complete before the terminal event, including on failure.
 * Cancellation of the collecting coroutine interrupts the turn; a cancelled collector cannot receive events.
 * Persisted items remain available through AgentThread.items after cancellation.
 */
sealed interface ThreadEvent {
    data class TurnStarted(
        val threadId: String,
        val turnId: String,
        val handle: TurnHandle? = null,
    ) : ThreadEvent {
        constructor(threadId: String, turnId: String) : this(threadId, turnId, handle = null)
    }
    data class ItemStarted(val item: ThreadItem) : ThreadEvent
    data class ItemDelta(
        val itemId: String,
        val text: String,
        @property:ExperimentalAgentRuntimeApi
        val attemptId: String?,
    ) : ThreadEvent {
        constructor(itemId: String, text: String) : this(itemId, text, attemptId = null)
    }
    data class ItemUpdated(val item: ThreadItem) : ThreadEvent
    data class ItemCompleted(val item: ThreadItem) : ThreadEvent
    /**
     * Provisional streamed items produced by a failed model [attemptId] were discarded before a retry or fallback
     * attempt started; downstream consumers must discard any text accumulated for [itemIds].
     */
    @ExperimentalAgentRuntimeApi
    data class OutputInvalidated(
        val turnId: String,
        val attemptId: String,
        val itemIds: List<String>,
        val reason: String,
    ) : ThreadEvent
    data class UsageUpdated(val turnId: String, val usage: Usage) : ThreadEvent
    data class TurnCompleted(val result: TurnResult) : ThreadEvent
    data class TurnFailed(val turnId: String, val error: TurnError) : ThreadEvent
}
