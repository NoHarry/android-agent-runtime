package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.kernel.core.trace.LoopProbeSink
import cc.noharry.agent.kernel.core.trace.probeArgsDigest
import cc.noharry.agent.kernel.core.trace.probeRoundStatus
import cc.noharry.agent.kernel.core.trace.probeToolExecutionResult
import cc.noharry.agent.kernel.core.trace.probeToolSource
import cc.noharry.agent.kernel.core.trace.probeUrlHost
import cc.noharry.agent.spi.model.ModelMessage

// The loop's observe-only probe emissions: none of them ever throws into the loop.

internal fun LoopProbeSink.emitProbeModelRoundStart(roundIndex: Int) {
    try {
        emitModelRoundStart(roundIndex)
    } catch (_: Exception) {
        // observe-only
    }
}

internal fun LoopProbeSink.emitProbeRoundOutcome(roundIndex: Int, outcome: RoundOutcome) {
    try {
        if (outcome is RoundOutcome.ToolResults) {
            emitProbeToolRound(roundIndex, outcome.comparedMessages())
        }
        emitModelRoundEnd(roundIndex, probeRoundStatus(outcome))
    } catch (_: Exception) {
        // observe-only
    }
}

private fun LoopProbeSink.emitProbeToolRound(roundIndex: Int, roundMessages: List<ModelMessage>) {
    val calls = roundMessages.filter {
        it.role == "assistant" && it.toolName != null && it.toolCallId != null
    }
    if (calls.isEmpty()) return
    emitToolBatchPlan(calls.size, roundIndex)
    val results = roundMessages.filter { it.role == "tool" && it.toolCallId != null }
        .associateBy { it.toolCallId }
    for (call in calls) {
        emitProbeToolCall(roundIndex, call, results[call.toolCallId]?.content)
    }
}

private fun LoopProbeSink.emitProbeToolCall(roundIndex: Int, call: ModelMessage, resultJson: String?) {
    val toolName = call.toolName ?: return
    val callId = call.toolCallId ?: return
    val source = probeToolSource(toolName)
    emitToolPrepare(toolName, callId, source = source, roundIndex = roundIndex)
    emitToolExecuteStart(
        toolName = toolName,
        callId = callId,
        source = source,
        roundIndex = roundIndex,
        argsDigest = probeArgsDigest(call.toolArgumentsJson),
    )
    val parsed = probeToolExecutionResult(toolName, resultJson)
    emitToolExecuteEnd(
        toolName = toolName,
        callId = callId,
        ok = parsed.ok,
        code = parsed.code,
        source = source,
        roundIndex = roundIndex,
    )
    emitProbeNetworkFetch(toolName, call.toolArgumentsJson)
}

internal fun LoopProbeSink.emitProbeConfirmedToolExecution(
    toolName: String,
    callId: String,
    argumentsJson: String,
    ok: Boolean,
    code: String?,
) {
    try {
            val source = probeToolSource(toolName)
        emitToolPrepare(toolName, callId, source = source)
        emitToolExecuteStart(
            toolName = toolName,
            callId = callId,
            source = source,
            argsDigest = probeArgsDigest(argumentsJson),
        )
        emitToolExecuteEnd(toolName, callId, ok = ok, code = code, source = source)
        emitProbeNetworkFetch(toolName, argumentsJson)
    } catch (_: Exception) {
        // observe-only
    }
}

private fun LoopProbeSink.emitProbeNetworkFetch(toolName: String, argumentsJson: String?) {
    if (toolName != "web_fetch") return
    val host = probeUrlHost(argumentsJson) ?: return
    try {
        emitNetworkFetch(host)
    } catch (_: Exception) {
        // observe-only
    }
}
