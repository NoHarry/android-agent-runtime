package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.kernel.core.trace.NativePublicEventBuffer
import cc.noharry.agent.spi.model.ModelEvent

/**
 * One model call's usage. A provider reports it in several frames (the request's input when the stream opens, output
 * and cache reads when it closes), each a delta of the same call. The session log keeps the frames; hosts get their sum
 * as one event when the call ends, so one usage event is one model request and its cache rate reads correctly.
 */
internal class ModelCallUsage {
    private var rawInputTokens: Long = 0L
    private var rawOutputTokens: Long = 0L
    private var rawReasoningTokens: Long = 0L
    private var rawCacheReadTokens: Long = 0L
    private var rawCacheWriteTokens: Long = 0L

    fun add(delta: ModelEvent.UsageDelta) {
        rawInputTokens = saturatingAdd(rawInputTokens, delta.inputTokens)
        rawOutputTokens = saturatingAdd(rawOutputTokens, delta.outputTokens)
        rawReasoningTokens = saturatingAdd(rawReasoningTokens, delta.reasoningTokens)
        rawCacheReadTokens = saturatingAdd(rawCacheReadTokens, delta.cacheReadTokens)
        rawCacheWriteTokens = saturatingAdd(rawCacheWriteTokens, delta.cacheWriteTokens)
    }

    suspend fun publish(publicEvents: NativePublicEventBuffer) {
        val usage = snapshotAndReset()
        if (usage != ModelEvent.UsageDelta()) publicEvents.recordUsage(usage)
    }

    private fun snapshotAndReset(): ModelEvent.UsageDelta {
        val cacheRead = rawCacheReadTokens.coerceIn(0L, Int.MAX_VALUE.toLong())
        val cacheWrite = rawCacheWriteTokens.coerceIn(0L, Int.MAX_VALUE.toLong() - cacheRead)
        val input = maxOf(rawInputTokens.coerceIn(0L, Int.MAX_VALUE.toLong()), cacheRead + cacheWrite)
        val usage = ModelEvent.UsageDelta(
            inputTokens = input.toInt(),
            outputTokens = rawOutputTokens.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            reasoningTokens = rawReasoningTokens.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            cacheReadTokens = cacheRead.toInt(),
            cacheWriteTokens = cacheWrite.toInt(),
        )
        reset()
        return usage
    }

    private fun reset() {
        rawInputTokens = 0L
        rawOutputTokens = 0L
        rawReasoningTokens = 0L
        rawCacheReadTokens = 0L
        rawCacheWriteTokens = 0L
    }

    private fun saturatingAdd(accumulated: Long, delta: Int): Long =
        (accumulated + delta.coerceAtLeast(0).toLong()).coerceAtMost(Int.MAX_VALUE.toLong())
}
