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
        val cacheRead = saturatingAddLong(total.cacheReadTokens, delta.cacheReadTokens)
        val cacheWrite = saturatingAddLong(total.cacheWriteTokens, delta.cacheWriteTokens)
            .coerceAtMost(Int.MAX_VALUE.toLong() - cacheRead)
        val input = maxOf(saturatingAddLong(total.inputTokens, delta.inputTokens), cacheRead + cacheWrite)
        total = ModelEvent.UsageDelta(
            inputTokens = input.toInt(),
            outputTokens = saturatingAddLong(total.outputTokens, delta.outputTokens).toInt(),
            reasoningTokens = saturatingAddLong(total.reasoningTokens, delta.reasoningTokens).toInt(),
            cacheReadTokens = cacheRead.toInt(),
            cacheWriteTokens = cacheWrite.toInt(),
        )
    }

    private fun saturatingAddLong(left: Int, right: Int): Long =
        (left.coerceAtLeast(0).toLong() + right.coerceAtLeast(0).toLong()).coerceAtMost(Int.MAX_VALUE.toLong())

    suspend fun publish(publicEvents: NativePublicEventBuffer) {
        val usage = total
        total = ModelEvent.UsageDelta()
        if (usage != ModelEvent.UsageDelta()) publicEvents.recordUsage(usage)
    }
}
