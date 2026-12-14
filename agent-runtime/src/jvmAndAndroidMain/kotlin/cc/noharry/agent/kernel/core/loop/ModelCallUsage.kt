package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.kernel.core.trace.NativePublicEventBuffer
import cc.noharry.agent.spi.model.ModelEvent

/**
 * One model call's usage. A provider reports it in several frames (the request's input when the stream opens, output
 * and cache reads when it closes), each a delta of the same call. The session log keeps the frames; hosts get their sum
 * as one event when the call ends, so one usage event is one model request and its cache rate reads correctly.
 */
internal class ModelCallUsage {
    private var total = ModelEvent.UsageDelta()

    fun add(delta: ModelEvent.UsageDelta) {
        total = ModelEvent.UsageDelta(
            inputTokens = total.inputTokens + delta.inputTokens,
            outputTokens = total.outputTokens + delta.outputTokens,
            reasoningTokens = total.reasoningTokens + delta.reasoningTokens,
            cacheReadTokens = total.cacheReadTokens + delta.cacheReadTokens,
            cacheWriteTokens = total.cacheWriteTokens + delta.cacheWriteTokens,
        )
    }

    suspend fun publish(publicEvents: NativePublicEventBuffer) {
        val usage = total
        total = ModelEvent.UsageDelta()
        if (usage != ModelEvent.UsageDelta()) publicEvents.recordUsage(usage)
    }
}
